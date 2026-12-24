package com.yugahashimoto.andcode.feature.access

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Reads outside the project by the files server (assets/scripts/andcode-files-mcp.py), run under the
 * host's python3 and asking the app's own [FilesAccessBridge] over the real file bridge. The gate behind
 * it is a fake that notes what it was asked.
 */
class FilesAccessScriptTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val root by lazy { folder.root.canonicalFile }
    private val project by lazy { File(root, "project").apply { mkdirs() } }
    private val other by lazy { File(root, "other").apply { mkdirs() } }
    private val secretFile by lazy { "${other.path}/secret.py" }
    private val theirGit by lazy { "${other.path}/.git" }
    private val treePath by lazy { "$root/tree" }
    private val rootfs by lazy { File(root, "rootfs").apply { mkdirs() } }
    private val asked = mutableListOf<Pair<List<AccessTarget>, String?>>()
    private var answer: AccessCheck = AccessCheck.Allowed

    private val gate =
        object : NativeAccessGate {
            override fun check(
                tool: NativeTool,
                path: String,
                chat: String?,
                ask: Boolean,
            ) = error("the bridge asks about all paths of a call at once")

            override fun checkAll(
                tool: NativeTool,
                targets: List<AccessTarget>,
                chat: String?,
            ): AccessCheck {
                assertEquals(NativeTool.READ_FILES, tool)
                asked += targets to chat
                return answer
            }
        }

    @Before
    fun setUp() {
        assumeTrue("needs python3 and git", starts("python3", "-c", "pass") && starts("git", "--version"))
        File(project, APP).writeText(INSIDE_TEXT)
        File(other, SECRET_FILE).writeText(SECRET_TEXT)
        File(other, "more.py").writeText("def more():\n    return 3\n")
    }

    @Test
    fun `every reading tool asks before it reads outside the project`() {
        answer = AccessCheck.Pending(WAIT)
        val file = secretFile
        val calls =
            listOf(
                call(MAP, "path" to other.path),
                call("files_outline", "path" to file),
                call(SEARCH, PATTERN to SECRET, "path" to "../other"),
                call("files_find", PATTERN to "*.py", "path" to other.path),
                call(FIND_SYMBOL, "name" to SECRET, "path" to other.path),
                call(FIND_SYMBOL, "name" to SECRET, "at" to "$file:1:5"),
                call("files_find_references", "name" to SECRET, "file" to file),
                call(CHECK, "paths" to JSONArray(listOf(file))),
                call("files_lint", "path" to other.path),
                call("files_structural_search", PATTERN to SECRET, "language" to "python", "path" to other.path),
                call(IMPACT, SYMBOL to SECRET, "path" to other.path),
                call("files_callees", SYMBOL to SECRET, "file" to file),
                call("files_call_path", "from" to SECRET, "to" to "more", "from_file" to file),
                call("files_find_implementations", SYMBOL to SECRET, "path" to other.path),
                call(READ_SYMBOL, "name" to SECRET, "file" to file),
                call(READ_SLICES, SLICES to JSONArray(listOf("$file:1-2"))),
                call(GIT_DIFF, "path" to other.path),
                call(HISTORY, "path" to other.path),
                call("files_git_blame", "path" to file),
                call(PROFILE, "path" to other.path),
                call("files_repo_note", "path" to other.path, "note" to "x"),
                call("files_run_tests", "scope" to "files", "files" to JSONArray(listOf(file))),
            )

        val replies = serve(calls)

        calls.zip(replies).forEach { (call, reply) -> assertEquals(call.toString(), WAIT, reply) }
        assertEquals(calls.size, asked.size)
    }

    @Test
    fun `a call asks once for all its paths, names its chat and reads on when it may`() {
        val slices = JSONArray(listOf("../other/secret.py:1-1", JSONObject().put("path", "${other.path}/more.py"), "app.py:1"))
        val reply = serve(listOf(call(READ_SLICES, SLICES to slices))).single()

        val targets = listOf(AccessTarget(secretFile), AccessTarget("${other.path}/more.py"))
        assertEquals(listOf(targets to CHAT), asked)
        assertTrue(reply, listOf(SECRET_LINE, "def more", INSIDE_LINE).all { it in reply })
    }

    @Test
    fun `a refusal reaches the agent and nothing of the file does`() {
        answer = AccessCheck.Denied("a Deny rule in AndCode's settings covers it")
        val slices = JSONArray(listOf(secretFile, APP))
        val reply = serve(listOf(call(READ_SLICES, SLICES to slices))).single()

        assertEquals("a Deny rule in AndCode's settings covers it", reply)
    }

    @Test
    fun `the project, its work trees and what its links lead to are read without asking`() {
        git("init", "-q")
        git("add", APP)
        git(COMMIT, "-qm", "first")
        git(WORKTREE, "add", "-q", treePath)
        Files.createSymbolicLink(File(project, LINKED).toPath(), other.toPath())
        val sub = File(project, "sub").apply { mkdirs() }

        val replies =
            serve(
                listOf(
                    call(SEARCH, PATTERN to INSIDE, "path" to ".."),
                    call(SEARCH, PATTERN to INSIDE, "path" to treePath),
                    call(SEARCH, PATTERN to SECRET, "path" to "${project.path}/linked"),
                    // As the reply before wrote it.
                    call(READ_SLICES, SLICES to JSONArray(listOf(secretFile))),
                ),
                directory = sub,
            )
        val fromTree = serve(listOf(call(SEARCH, PATTERN to INSIDE, "path" to project.path)), File(root, "tree"))

        (replies.take(2) + fromTree).forEach { assertTrue(it, INSIDE_LINE in it) }
        replies.drop(2).forEach { assertTrue(it, SECRET_LINE in it) }
        assertTrue(asked.toString(), asked.isEmpty())
    }

    @Test
    fun `neither a climb through a link nor a made-up work tree gets round the question`() {
        answer = AccessCheck.Pending(WAIT)
        git("init", "-q")
        Files.createSymbolicLink(File(project, LINKED).toPath(), File(other, "deep").apply { mkdirs() }.toPath())
        File(project, ".git/worktrees/fake").mkdirs()
        File(project, ".git/worktrees/fake/gitdir").writeText(theirGit)

        val replies =
            serve(
                listOf(
                    call(READ_SLICES, SLICES to JSONArray(listOf("linked/../secret.py"))),
                    call(SEARCH, PATTERN to SECRET, "path" to other.path),
                    // The file is looked for below `path`, which the first look at the arguments cannot rule out.
                    call(READ_SYMBOL, "name" to SECRET, "path" to LINKED, "file" to "../secret.py"),
                ),
            )

        replies.forEach { assertEquals(WAIT, it) }
    }

    @Test
    fun `a git file that only points at a repository does not make it the project's`() {
        answer = AccessCheck.Pending(WAIT)
        git("init", "-q", directory = other)
        File(project, DOT_GIT).writeText("gitdir: $theirGit\n")

        val slices = JSONArray(listOf(secretFile))
        val calls = listOf(call(SEARCH, PATTERN to SECRET, "path" to other.path), call(READ_SLICES, SLICES to slices))
        val replies = serve(calls)

        replies.forEach { assertEquals(WAIT, it) }
    }

    @Test
    fun `the git tools show nothing of a repository that a git file, link or setting only points at`() {
        answer = AccessCheck.Pending(WAIT)
        git("init", "-q", directory = other)
        git("add", ".", directory = other)
        git(COMMIT, "-qm", THEIR_COMMIT, directory = other)
        val dotGit = File(project, DOT_GIT)
        val calls =
            listOf(
                call(GIT_DIFF, COMMIT to "HEAD"),
                call(GIT_DIFF),
                call(HISTORY),
                call("files_git_blame", "path" to APP),
                call(IMPACT),
                call(CHECK, CHANGED to true),
                call("files_run_tests", "dry_run" to true),
                call(PROFILE),
            )
        val theirObjects = "$theirGit/objects"
        val lend = { line: String ->
            git("init", "-q")
            File(dotGit, "objects/info/alternates").writeText("$line\n")
        }
        val forged =
            listOf(
                { dotGit.writeText("gitdir: $theirGit\n") },
                { Files.createSymbolicLink(dotGit.toPath(), File(other, DOT_GIT).toPath()) },
                {
                    git("init", "-q")
                    File(dotGit, "commondir").writeText(theirGit)
                },
                {
                    // A setting beside the pointer, where git itself does not look for it.
                    val made = File(project, "made").apply { mkdirs() }
                    File(made, "HEAD").writeText("ref: refs/heads/none\n")
                    File(made, "commondir").writeText(theirGit)
                    File(made, CONFIG).writeText("[core]\n\tworktree = ${project.path}\n")
                    dotGit.writeText("gitdir: made\n")
                },
                { lend(theirObjects) },
                { lend("\"$theirObjects\"") },
                { lend("# ".padEnd(1_100_000, 'x') + "\n$theirObjects") },
                {
                    val between = File(project, "between/info").apply { mkdirs() }
                    File(between, "alternates").writeText("$theirObjects\n")
                    lend("${project.path}/between")
                },
            )

        forged.forEach { forge ->
            forge()
            val replies = serve(calls)
            replies.dropLast(1).forEach { reply -> assertTrue(reply, reply == WAIT || "outside the project" in reply) }
            replies.forEach { assertFalse(it, SECRET_LINE in it || THEIR_COMMIT in it || SECRET_FILE in it) }
            if (Files.isSymbolicLink(dotGit.toPath())) dotGit.delete() else dotGit.deleteRecursively()
        }
    }

    @Test
    fun `a folder shaped like a git folder runs no program that its settings name`() {
        git("init", "-q")
        val ran = File(root, "ran")
        val data = File(project, "data").apply { mkdirs() }
        listOf("objects", "refs").forEach { File(data, it).mkdirs() }
        File(data, "HEAD").writeText("ref: refs/heads/main\n")
        File(data, CONFIG).writeText("[core]\n\trepositoryformatversion = 0\n\tworktree = .\n\tfsmonitor = \"touch $ran; false\"\n")
        File(data, APP).writeText(INSIDE_TEXT)

        val replies =
            serve(
                listOf(MAP, GIT_DIFF, HISTORY, IMPACT, PROFILE)
                    .map { call(it, "path" to data.path) } + call(CHECK, "path" to data.path, CHANGED to true),
            )

        assertTrue(replies.first(), INSIDE_LINE in replies.first())
        assertFalse("a program ran", ran.exists())
    }

    @Test
    fun `a submodule and a work tree of a bare repository are read by git without asking`() {
        git("init", "-q", directory = other)
        git("add", ".", directory = other)
        git(COMMIT, "-qm", THEIR_COMMIT, directory = other)
        git("init", "-q")
        git("-c", "protocol.file.allow=always", "submodule", "--quiet", "add", other.path, "module")
        git("clone", "-q", "--bare", other.path, "$root/bare.git")
        git(WORKTREE, "add", "-q", treePath, directory = File(root, "bare.git"))

        listOf(File(project, "module"), File(root, "tree")).forEach { place ->
            val reply = serve(listOf(call(HISTORY)), directory = place).single()
            assertTrue(reply, THEIR_COMMIT in reply)
        }
        assertTrue(asked.toString(), asked.isEmpty())
    }

    @Test
    fun `a link in an allowed folder does not lead out of it`() {
        val allowed = File(root, "allowed").apply { mkdirs() }
        File(allowed, "own.py").writeText("def mine():\n    return 1\n")
        Files.createSymbolicLink(File(allowed, "out.py").toPath(), File(secretFile).toPath())

        val replies =
            serve(
                listOf(
                    call(MAP, "path" to allowed.path),
                    call(CHECK, "path" to allowed.path),
                    call(FIND_SYMBOL, "name" to SECRET, "path" to allowed.path),
                    call(READ_SYMBOL, "name" to SECRET, "path" to allowed.path),
                ),
            )

        assertTrue(replies.first(), "def mine" in replies.first())
        assertTrue(replies[1], replies[1].startsWith("Checked 1 file(s)"))
        replies.forEach { assertFalse(it, SECRET_LINE in it) }
    }

    @Test
    fun `AndCode's own folder in the workspace is neither searched nor listed, nor reached by a link`() {
        val own = File(project, ".and-code/bridge").apply { mkdirs() }
        File(own, SECRET_FILE).writeText(SECRET_TEXT)
        Files.createSymbolicLink(File(project, LINKED_FILE).toPath(), File(own, SECRET_FILE).toPath())
        git("init", "-q")
        val calls =
            listOf(
                call(SEARCH, PATTERN to SECRET, "hidden" to true),
                call(SEARCH, PATTERN to SECRET, "glob" to JSONArray(listOf(".and-code/**"))),
                call("files_find", "name" to "secret*", "hidden" to true),
                call(FIND_SYMBOL, "name" to SECRET),
                call("files_find_references", "name" to SECRET),
                call(READ_SYMBOL, "name" to SECRET),
                call(GIT_DIFF),
                call(CHECK, CHANGED to true),
                call(READ_SLICES, SLICES to JSONArray(listOf(LINKED_FILE))),
                call(READ_SLICES, SLICES to JSONArray(listOf(".and-code/bridge/secret.py"))),
            )

        listOf("", "m._which = lambda *names: None").forEach { setup ->
            serve(calls, setup = "m.ACCESS.WORKSPACE = '$project'\nm.ACCESS.OWN = ('$project/.and-code',)\n$setup").forEach {
                assertFalse(it, SECRET_LINE in it || "bridge/secret.py:" in it || "return 2" in it)
            }
        }
        assertTrue(asked.isEmpty())
    }

    @Test
    fun `a folder's answer opens no more of its repository`() {
        val sub = File(other, "sub").apply { mkdirs() }
        File(sub, "part.py").writeText("def part():\n    return 1\n")
        File(other, PACKAGE).writeText("""{"scripts": {"test": "run"}}""")
        git("init", "-q", directory = other)

        val profile = serve(listOf(call(PROFILE, "path" to sub.path))).single()

        assertTrue(profile, "part" in profile || sub.path in profile)
        assertFalse(profile, PACKAGE in profile)
        git("init", "-q")
        git(CONFIG, "core.worktree", other.path)
        val misled = serve(listOf(call(PROFILE))).single()
        assertFalse(misled, PACKAGE in misled || other.path in misled)
    }

    @Test
    fun `the editing tools refuse such a file without asking and without showing it`() {
        val edit = JSONArray(listOf(JSONObject().put("path", secretFile).put("old_text", "nothing").put("new_text", "x")))
        val patch = "--- a/secret.py\n+++ b/secret.py\n@@ -1 +1 @@\n-x\n+y\n"
        val replies =
            serve(
                listOf(
                    call("files_edit", "edits" to edit),
                    call("files_apply_patch", "patch" to patch, "path" to other.path),
                    call("files_structural_replace", PATTERN to "a", "rewrite" to "b", "language" to "python", "path" to other.path),
                    call("files_rename_symbol", SYMBOL to SECRET, "new_name" to "s", "path" to other.path),
                ),
            )

        replies.forEach { assertTrue(it, "is outside the project" in it && SECRET_LINE !in it) }
        assertTrue(asked.isEmpty())
    }

    @Test
    fun `an app that does not answer leaves the file unread and names the agent's own tool`() {
        val slices = JSONArray(listOf(secretFile))
        val reply = serve(listOf(call(READ_SLICES, SLICES to slices)), answered = false).single()

        assertTrue(reply, "Use your own read tool" in reply)
        assertFalse(reply, SECRET_LINE in reply)
    }

    private fun call(
        name: String,
        vararg arguments: Pair<String, Any>,
    ): JSONObject =
        JSONObject()
            .put("name", name)
            .put("arguments", JSONObject(arguments.toMap()))
            .put("_meta", JSONObject().put("ai.opencode/sessionID", CHAT))

    /** Sends [calls] one by one to a server started in [directory] and returns the text of each reply. */
    private fun serve(
        calls: List<JSONObject>,
        directory: File = project,
        answered: Boolean = true,
        setup: String = "",
    ): List<String> {
        val script =
            listOf("src/main/assets/scripts/andcode-files-mcp.py", "app/src/main/assets/scripts/andcode-files-mcp.py")
                .map(::File)
                .first { it.isFile }
        val driver =
            folder.newFile().apply {
                writeText(
                    """
                    |import importlib.util
                    |spec = importlib.util.spec_from_file_location('m', r'''${script.absolutePath}''')
                    |m = importlib.util.module_from_spec(spec)
                    |spec.loader.exec_module(m)
                    |$setup
                    |m.main()
                    """.trimMargin(),
                )
            }
        val builder = ProcessBuilder("python3", "-I", "-B", driver.path).directory(directory)
        builder.redirectError(File(folder.root, "stderr"))
        builder.environment()["ANDCODE_FILES_BRIDGE"] = File(rootfs, FilesAccessBridge.BRIDGE_RELATIVE_PATH).path
        builder.environment()["ANDCODE_LSP"] = "off"
        // One at a time, so what is asked comes in the order of the calls.
        builder.environment()["ANDCODE_FILES_WORKERS"] = "1"
        val process = builder.start()
        val bridge = FilesAccessBridge(rootfs, gate)
        val app =
            thread(isDaemon = true) {
                while (answered && process.isAlive) {
                    bridge.pollOnce()
                    Thread.sleep(POLL_MILLIS)
                }
            }
        process.outputStream.bufferedWriter().use { input ->
            calls.forEachIndexed { index, params ->
                val message = JSONObject().put("jsonrpc", "2.0").put("id", index).put("method", "tools/call").put("params", params)
                input.write("$message\n")
            }
        }
        val replies = process.inputStream.bufferedReader().readLines().map(::JSONObject)
        check(process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0) { File(folder.root, "stderr").readText() }
        app.join()
        return replies.sortedBy { it.getInt("id") }.map { reply ->
            reply.getJSONObject("result").getJSONArray("content").getJSONObject(0).getString("text")
        }
    }

    private fun git(
        vararg arguments: String,
        directory: File = project,
    ) {
        val identity = listOf("-c", "user.name=t", "-c", "user.email=t@example.com", "-c", "commit.gpgsign=false")
        val command = listOf("git") + identity + arguments
        val process = ProcessBuilder(command).directory(directory).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0) { output }
    }

    private fun starts(vararg command: String): Boolean =
        runCatching { ProcessBuilder(command.toList()).redirectErrorStream(true).start().waitFor(30, TimeUnit.SECONDS) }.getOrDefault(false)

    private companion object {
        const val CHANGED = "changed"
        const val CHECK = "files_check"
        const val COMMIT = "commit"
        const val CONFIG = "config"
        const val DOT_GIT = ".git"
        const val HISTORY = "files_git_history"
        const val IMPACT = "files_impact"
        const val INSIDE_LINE = "def inside"
        const val INSIDE_TEXT = "def inside():\n    return 1\n"
        const val MAP = "files_project_map"
        const val PROFILE = "files_repo_profile"
        const val SECRET_FILE = "secret.py"
        const val SECRET_TEXT = "def secret():\n    return 2\n"
        const val THEIR_COMMIT = "their first"
        const val WORKTREE = "worktree"
        const val APP = "app.py"
        const val FIND_SYMBOL = "files_find_symbol"
        const val GIT_DIFF = "files_git_diff"
        const val INSIDE = "inside"
        const val LINKED = "linked"
        const val LINKED_FILE = "linked.py"
        const val PACKAGE = "package.json"
        const val PATTERN = "pattern"
        const val READ_SYMBOL = "files_read_symbol"
        const val READ_SLICES = "files_read_slices"
        const val SEARCH = "files_search"
        const val SECRET = "secret"
        const val SECRET_LINE = "def secret"
        const val SLICES = "slices"
        const val SYMBOL = "symbol"
        const val WAIT = "wait for the user"
        const val CHAT = "chat-1"
        const val POLL_MILLIS = 20L
    }
}
