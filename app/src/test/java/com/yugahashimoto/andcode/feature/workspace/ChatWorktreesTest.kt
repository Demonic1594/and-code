package com.yugahashimoto.andcode.feature.workspace

import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeCommandResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Runs the worktree scripts through a real `/bin/sh` and git, as the guest does, against a scratch
 * repository: the scripts are shell and git plumbing, which only running them can check.
 */
class ChatWorktreesTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var repo: File
    private val commands = mutableListOf<String>()

    private val worktrees =
        ChatWorktrees(Dispatchers.Unconfined) { command, _ ->
            commands += command
            sh(command)
        }

    @Before
    fun setUp() {
        assumeTrue("needs sh and git", sh("command -v git").exitCode == 0)
        repo = folder.newFolder("app").canonicalFile
        git("init -q -b main")
        File(repo, "README.md").writeText("hello\n")
        File(repo, ".gitignore").writeText(".env\nbuild/\n")
        git("add README.md .gitignore")
        git("commit -q -m init")
    }

    @Test
    fun `a new worktree gets its own branch and folder under the project, hidden from the main checkout`() =
        runBlocking {
            val worktree = worktrees.create(repo.path, "fix-login-ab12").getOrThrow()

            assertEquals("${repo.path}/.andcode/worktrees/fix-login-ab12", worktree.path)
            assertEquals("andcode/fix-login-ab12", worktree.branch)
            assertEquals("andcode/fix-login-ab12", git("branch --show-current", File(worktree.path)).output.trim())
            assertTrue(File(worktree.path, "README.md").isFile)
            // The main checkout does not see the worktree as untracked files.
            assertEquals("", git("status --porcelain").output.trim())
        }

    @Test
    fun `the exclude line is written once however many worktrees there are`() =
        runBlocking {
            worktrees.create(repo.path, "one-aaaa").getOrThrow()
            worktrees.create(repo.path, "two-bbbb").getOrThrow()

            val exclude = File(repo, ".git/info/exclude").readLines()
            assertEquals(1, exclude.count { it == "/.andcode/worktrees/" })
        }

    @Test
    fun `a worktree asked for from inside another one is made beside it, not inside`() =
        runBlocking {
            val first = worktrees.create(repo.path, "one-aaaa").getOrThrow()

            val second = worktrees.create(first.path, "two-bbbb").getOrThrow()

            assertEquals("${repo.path}/.andcode/worktrees/two-bbbb", second.path)
        }

    @Test
    fun `gitignored files listed in worktreeinclude are copied, nothing else`() =
        runBlocking {
            File(repo, ".env").writeText("SECRET=1\n")
            File(repo, "build").mkdirs()
            File(repo, "build/out.txt").writeText("built\n")
            File(repo, "notes.txt").writeText("untracked but not ignored\n")
            File(repo, ".worktreeinclude").writeText(".env\nnotes.txt\n")

            val worktree = worktrees.create(repo.path, "env-cccc").getOrThrow()

            assertEquals("SECRET=1\n", File(worktree.path, ".env").readText())
            // Untracked but not ignored: Claude Code's rule copies only files that are both.
            assertFalse(File(worktree.path, "notes.txt").exists())
            assertFalse(File(worktree.path, "build/out.txt").exists())
        }

    @Test
    fun `another worktree's copy of an included file is not copied again`() =
        runBlocking {
            File(repo, ".env").writeText("SECRET=1\n")
            File(repo, ".worktreeinclude").writeText(".env\n")
            worktrees.create(repo.path, "one-aaaa").getOrThrow()

            val second = worktrees.create(repo.path, "two-bbbb").getOrThrow()

            assertFalse(File(second.path, ".andcode").exists())
        }

    @Test
    fun `a branch that already exists fails with git's reason`() =
        runBlocking {
            git("branch andcode/taken-dddd")

            val result = worktrees.create(repo.path, "taken-dddd")

            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("already exists"))
        }

    @Test
    fun `only a repository with a commit can have worktrees`() =
        runBlocking {
            val empty = folder.newFolder("empty")
            sh("git -C '${empty.path}' init -q")
            val plain = folder.newFolder("plain")

            assertTrue(worktrees.isRepository(repo.path))
            assertFalse(worktrees.isRepository(empty.path))
            assertFalse(worktrees.isRepository(plain.path))
        }

    @Test
    fun `deleting a chat removes its clean worktree and its merged branch`() =
        runBlocking {
            val worktree = worktrees.create(repo.path, "clean-eeee").getOrThrow()

            assertEquals(ChatWorktreeRemoval.REMOVED, worktrees.removeIfClean(worktree.path))

            assertFalse(File(worktree.path).exists())
            assertEquals("", git("branch --list andcode/clean-eeee").output.trim())
        }

    @Test
    fun `a worktree with commits nobody merged loses its folder but keeps its branch`() =
        runBlocking {
            val worktree = worktrees.create(repo.path, "work-ffff").getOrThrow()
            File(worktree.path, "feature.txt").writeText("new\n")
            git("add feature.txt", File(worktree.path))
            git("commit -q -m feature", File(worktree.path))

            assertEquals(ChatWorktreeRemoval.REMOVED, worktrees.removeIfClean(worktree.path))

            assertFalse(File(worktree.path).exists())
            assertEquals("andcode/work-ffff", git("branch --list andcode/work-ffff '--format=%(refname:short)'").output.trim())
        }

    @Test
    fun `a worktree with uncommitted or untracked files is kept`() =
        runBlocking {
            val edited = worktrees.create(repo.path, "edited-gggg").getOrThrow()
            File(edited.path, "README.md").appendText("more\n")
            val untracked = worktrees.create(repo.path, "untracked-hhhh").getOrThrow()
            File(untracked.path, "new.txt").writeText("new\n")

            assertEquals(ChatWorktreeRemoval.KEPT_CHANGES, worktrees.removeIfClean(edited.path))
            assertEquals(ChatWorktreeRemoval.KEPT_CHANGES, worktrees.removeIfClean(untracked.path))

            assertTrue(File(edited.path, "README.md").readText().endsWith("more\n"))
            assertTrue(File(untracked.path, "new.txt").exists())
        }

    @Test
    fun `the app's own attachment and save files do not keep a worktree`() =
        runBlocking {
            val worktree = worktrees.create(repo.path, "attach-kkkk").getOrThrow()
            File(worktree.path, ".andcode-attachments").mkdirs()
            File(worktree.path, ".andcode-attachments/report.pdf").writeText("pdf\n")
            File(worktree.path, "README.md.andcode-save").writeText("half\n")
            File(worktree.path, ".README.md.x1y2z3.andcode-edit").writeText("half\n")

            assertEquals(ChatWorktreeRemoval.REMOVED, worktrees.removeIfClean(worktree.path))
            assertFalse(File(worktree.path).exists())
        }

    @Test
    fun `a real file beside the app's own files still keeps a worktree`() =
        runBlocking {
            val worktree = worktrees.create(repo.path, "mixed-mmmm").getOrThrow()
            File(worktree.path, "src/.andcode-attachments").mkdirs()
            File(worktree.path, "src/.andcode-attachments/report.pdf").writeText("pdf\n")
            File(worktree.path, "src/new.txt").writeText("new\n")

            assertEquals(ChatWorktreeRemoval.KEPT_CHANGES, worktrees.removeIfClean(worktree.path))
            assertTrue(File(worktree.path, "src/new.txt").exists())
        }

    @Test
    fun `a deleted chat's worktree goes when its runtime lists no other chat there`() =
        runBlocking {
            val worktree = worktrees.create(repo.path, "alone-nnnn").getOrThrow()
            val chats = listOf(chat("deleted", worktree.path), chat("other", repo.path), chat("archived", "${repo.path}/sub"))

            assertEquals(ChatWorktreeRemoval.REMOVED, worktrees.removeUnlessShared("deleted", worktree.path) { chats })
            assertFalse(File(worktree.path).exists())
        }

    @Test
    fun `a worktree another chat of the runtime still works in stays`() =
        runBlocking {
            val worktree = worktrees.create(repo.path, "forked-pppp").getOrThrow()
            // A fork works in its parent's folder; the runtime may report it with a trailing slash.
            val chats = listOf(chat("fork", worktree.path + "/"))

            assertEquals(ChatWorktreeRemoval.IN_USE, worktrees.removeUnlessShared("parent", worktree.path) { chats })
            assertTrue(File(worktree.path).isDirectory)
        }

    @Test
    fun `a worktree stays when its runtime cannot list its chats`() =
        runBlocking {
            val worktree = worktrees.create(repo.path, "unknown-qqqq").getOrThrow()

            assertEquals(
                ChatWorktreeRemoval.IN_USE,
                worktrees.removeUnlessShared("deleted", worktree.path) { error("not running") },
            )
            assertTrue(File(worktree.path).isDirectory)
        }

    @Test
    fun `a folder that is no chat worktree is not even asked about`() =
        runBlocking {
            var asked = false

            val removal =
                worktrees.removeUnlessShared("deleted", repo.path) {
                    asked = true
                    emptyList()
                }

            assertEquals(ChatWorktreeRemoval.NOT_REMOVED, removal)
            assertFalse(asked)
            assertTrue(commands.isEmpty())
        }

    @Test
    fun `nothing outside a project's chat worktrees is ever removed`() =
        runBlocking {
            assertEquals(ChatWorktreeRemoval.NOT_REMOVED, worktrees.removeIfClean(repo.path))
            assertTrue(commands.isEmpty())
            assertTrue(File(repo, "README.md").exists())
        }

    @Test
    fun `a folder that only looks like a chat worktree of this project is not removed`() =
        runBlocking {
            // Another repository's worktree placed where this project's would be: git names a
            // different main checkout, so the script refuses.
            val other = folder.newFolder("other").canonicalFile
            sh("cd '${other.path}' && git init -q -b main && git -c user.name=t -c user.email=t@t commit -q --allow-empty -m init")
            val impostor = File(repo, ".andcode/worktrees/impostor-iiii")
            sh("git -C '${other.path}' worktree add -q -b side '${impostor.path}'")

            assertEquals(ChatWorktreeRemoval.NOT_REMOVED, worktrees.removeIfClean(impostor.path))
            assertTrue(impostor.isDirectory)
        }

    private fun chat(
        id: String,
        directory: String,
    ) = OpenCodeSession(id = id, directory = directory)

    private fun git(
        arguments: String,
        directory: File = repo,
    ): LocalRuntimeCommandResult = sh("git -C '${directory.path}' -c user.name=Test -c user.email=test@example.com $arguments")

    private fun sh(command: String): LocalRuntimeCommandResult {
        val process =
            ProcessBuilder("/bin/sh", "-c", command)
                .redirectErrorStream(true)
                .apply { environment()["GIT_CONFIG_NOSYSTEM"] = "1" }
                .start()
        val output = process.inputStream.bufferedReader().readText()
        process.waitFor(30, TimeUnit.SECONDS)
        return LocalRuntimeCommandResult(exitCode = process.exitValue(), output = output)
    }
}
