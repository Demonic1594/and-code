package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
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
import java.util.concurrent.TimeUnit

/**
 * The guest's `and-code-checkpoints` MCP server, run under the host's python3 and git against a
 * temporary workspace, beside the app's own [ShadowSnapshots] on the same history.
 */
class CheckpointMcpScriptTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var workspace: File
    private lateinit var root: File

    private val script: File =
        listOf("src/main/assets/scripts/andcode-checkpoint-mcp.py", "app/src/main/assets/scripts/andcode-checkpoint-mcp.py")
            .map(::File)
            .first { it.isFile }

    private fun starts(vararg command: String): Boolean =
        runCatching { ProcessBuilder(*command).start().waitFor(10, TimeUnit.SECONDS) }.getOrDefault(false)

    @Before
    fun needsPythonAndGit() {
        assumeTrue("python3 is not installed", starts("python3", "--version"))
        assumeTrue("git is not installed", starts("git", "--version"))
        workspace = temp.newFolder("workspace")
        root = temp.newFolder("snapshots")
    }

    /**
     * Calls tool [name] with [arguments] (a Python dict literal) and returns its JSON answer, or the
     * error text. [setup] is Python run on the loaded script `m` first, to change a limit.
     */
    private fun call(
        name: String,
        arguments: String = "{}",
        setup: String = "",
    ): JSONObject {
        val driver =
            temp.newFile().apply {
                writeText(
                    "import importlib.util, json\n" +
                        "spec = importlib.util.spec_from_file_location('m', r'''${script.absolutePath}''')\n" +
                        "m = importlib.util.module_from_spec(spec)\n" +
                        "spec.loader.exec_module(m)\n" +
                        "m.ROOT = r'''${root.path}'''\n" +
                        "$setup\n" +
                        "args = $arguments\n" +
                        "args.setdefault('dir', r'''${workspace.path}''')\n" +
                        "r = m.handle({'method': 'tools/call', 'id': 1, 'params': {'name': '$name', 'arguments': args}})\n" +
                        "text = r['content'][0]['text']\n" +
                        "print(json.dumps({'error': text}) if r.get('isError') else text)\n",
                )
            }
        val process = ProcessBuilder("python3", "-I", "-B", driver.path).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0) { output }
        return JSONObject(output.trim().lines().last())
    }

    private fun appSnapshots(): ShadowSnapshots =
        ShadowSnapshots(
            { command, timeout, _ ->
                val process = ProcessBuilder("sh", "-c", command).redirectErrorStream(true).start()
                val output = process.inputStream.bufferedReader().readText()
                process.waitFor(timeout, TimeUnit.SECONDS)
                LocalRuntimeCommandResult(process.exitValue(), output)
            },
            Dispatchers.Unconfined,
            root = root.path,
        )

    @Test
    fun `the server lists the five checkpoint tools`() {
        val driver = temp.newFile()
        driver.writeText(
            "import importlib.util\n" +
                "spec = importlib.util.spec_from_file_location('m', r'''${script.absolutePath}''')\n" +
                "m = importlib.util.module_from_spec(spec)\n" +
                "spec.loader.exec_module(m)\n" +
                "print(','.join(sorted(t['name'] for t in m.TOOLS)))\n",
        )
        val process = ProcessBuilder("python3", "-I", "-B", driver.path).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText().trim()
        process.waitFor(30, TimeUnit.SECONDS)
        assertEquals("checkpoint_delete,checkpoint_diff,checkpoint_list,checkpoint_restore,checkpoint_save", output)
    }

    @Test
    fun `a checkpoint restores changed and added files, and the restore can be undone`() {
        File(workspace, "a.txt").writeText("one\n")
        val saved = call("checkpoint_save", "{'label': 'before the refactor'}").getString("id")
        File(workspace, "a.txt").writeText("two\n")
        File(workspace, "b.txt").writeText("new\n")

        val diff = call("checkpoint_diff", "{'id': '$saved'}")
        assertTrue(diff.getString("summary"), diff.getString("summary").contains("b.txt"))
        assertTrue(diff.getString("diff").contains("+two"))

        val restored = call("checkpoint_restore", "{'id': '$saved'}")
        assertEquals("one\n", File(workspace, "a.txt").readText())
        assertFalse(File(workspace, "b.txt").exists())
        assertFalse("the workspace stays free of git", File(workspace, ".git").exists())

        call("checkpoint_restore", "{'id': '${restored.getString("undo")}'}")
        assertEquals("two\n", File(workspace, "a.txt").readText())
        assertEquals("new\n", File(workspace, "b.txt").readText())
    }

    @Test
    fun `a same-size rewrite in the second of a checkpoint is seen by diff and restore`() {
        val file = File(workspace, "a.txt")
        // In one second: write, save, rewrite at the same size with the saved file's mtime (tried again
        // if a slow save crossed into the next second). The diff then runs in the next second, when
        // git trusts a stat match unless it re-reads that second.
        val setup =
            """
            import os, time
            p = r'''${file.path}'''
            for attempt in range(3):
                time.sleep(1 - time.time() % 1 + 0.01)
                start = int(time.time())
                open(p, 'w').write('one\n')
                r = m.handle({'method': 'tools/call', 'id': 1, 'params': {'name': 'checkpoint_save', 'arguments': {'dir': r'''${workspace.path}'''}}})
                saved = json.loads(r['content'][0]['text'])['id']
                st = os.stat(p)
                open(p, 'w').write('two\n')
                os.utime(p, ns=(st.st_atime_ns, st.st_mtime_ns))
                if int(time.time()) == start:
                    break
            time.sleep(1 - time.time() % 1 + 0.01)
            """.trimIndent()

        val diff = call("checkpoint_diff", "{'id': saved}", setup = setup)
        assertTrue(diff.toString(), diff.getString("summary").contains("a.txt") && diff.getString("diff").contains("+two"))

        call("checkpoint_restore", "{'id': '${diff.getString("id")}'}")
        assertEquals("one\n", file.readText())
    }

    @Test
    fun `a restore limited to paths leaves the other files as they are`() {
        File(workspace, "keep.txt").writeText("old\n")
        File(workspace, "fix.txt").writeText("old\n")
        val saved = call("checkpoint_save").getString("id")
        File(workspace, "keep.txt").writeText("good change\n")
        File(workspace, "fix.txt").writeText("bad change\n")

        call("checkpoint_restore", "{'id': '$saved', 'paths': ['fix.txt']}")

        assertEquals("old\n", File(workspace, "fix.txt").readText())
        assertEquals("good change\n", File(workspace, "keep.txt").readText())
    }

    @Test
    fun `excluded folders and ignored files are left alone, and a restore refuses to overwrite an ignored file`() {
        File(workspace, ".env").writeText("TOKEN=old\n")
        val saved = call("checkpoint_save").getString("id")
        File(workspace, ".gitignore").writeText(".env\n")
        File(workspace, "node_modules").mkdirs()
        File(workspace, "node_modules/dep.js").writeText("installed\n")
        File(workspace, ".env").writeText("TOKEN=new\n")

        val refused = call("checkpoint_restore", "{'id': '$saved'}")

        assertTrue(refused.toString(), refused.getString("error").contains(".env"))
        assertEquals("TOKEN=new\n", File(workspace, ".env").readText())
        assertEquals("installed\n", File(workspace, "node_modules/dep.js").readText())
    }

    @Test
    fun `the app's turn snapshots are listed and restorable, and the app's prune keeps agent checkpoints`() =
        runBlocking {
            val app = appSnapshots()
            File(workspace, "a.txt").writeText("turn start\n")
            val turnStart = requireNotNull(app.snapshot(workspace.path))
            val checkpoint = call("checkpoint_save", "{'label': 'mine'}").getString("id")
            File(workspace, "a.txt").writeText("later\n")

            val listed = call("checkpoint_list").getJSONArray("checkpoints")
            val kinds = (0 until listed.length()).map { listed.getJSONObject(it).getString("kind") }
            assertEquals(listOf("checkpoint", "turn-start"), kinds)

            call("checkpoint_restore", "{'id': '${turnStart.take(12)}'}")
            assertEquals("turn start\n", File(workspace, "a.txt").readText())

            // The app's own restore still works on a history the agent has written to.
            File(workspace, "a.txt").writeText("again\n")
            assertTrue(app.restore(workspace.path, turnStart) != null)
            assertEquals("turn start\n", File(workspace, "a.txt").readText())

            // Many app snapshots and a prune leave the agent's checkpoint in place.
            val pruning =
                ShadowSnapshots(
                    { command, timeout, _ ->
                        val process = ProcessBuilder("sh", "-c", command).redirectErrorStream(true).start()
                        val output = process.inputStream.bufferedReader().readText()
                        process.waitFor(timeout, TimeUnit.SECONDS)
                        LocalRuntimeCommandResult(process.exitValue(), output)
                    },
                    Dispatchers.Unconfined,
                    root = root.path,
                    keep = 1,
                    pruneSlack = 0,
                    pruneEvery = 0,
                )
            repeat(3) {
                File(workspace, "a.txt").writeText("snapshot $it\n")
                pruning.snapshot(workspace.path)
            }
            call("checkpoint_restore", "{'id': '$checkpoint'}")
            assertEquals("turn start\n", File(workspace, "a.txt").readText())
        }

    @Test
    fun `a subfolder of a workspace the app snapshots uses the app's history, with paths read from the subfolder`() =
        runBlocking {
            val sub = File(workspace, "sub").apply { mkdirs() }
            listOf(File(workspace, "src"), File(sub, "src")).forEach { it.mkdirs() }
            File(workspace, "src/a.txt").writeText("top\n")
            File(sub, "src/a.txt").writeText("sub\n")
            File(sub, "other.txt").writeText("sub other\n")
            requireNotNull(appSnapshots().snapshot(workspace.path))
            val dir = "'dir': r'''${sub.path}'''"

            val saved = call("checkpoint_save", "{$dir}")
            assertEquals(workspace.path, saved.getString(FOLDER))
            assertFalse("a plain subfolder is not kept apart", saved.has(FOLDER_NOTE))
            val id = saved.getString("id")
            File(workspace, "src/a.txt").writeText("top changed\n")
            File(sub, "src/a.txt").writeText("sub changed\n")
            File(sub, "src/added.txt").writeText("added\n")
            File(sub, "other.txt").writeText("sub other changed\n")

            val diff = call("checkpoint_diff", "{'id': '$id', 'paths': ['src'], $dir}").getString("summary")
            assertTrue(diff, diff.contains("sub/src/a.txt") && !diff.contains(" src/a.txt"))

            val restored = call("checkpoint_restore", "{'id': '$id', 'paths': ['src'], $dir}")
            assertEquals(workspace.path, restored.getString(FOLDER))
            assertEquals("sub\n", File(sub, "src/a.txt").readText())
            assertFalse("files added since go", File(sub, "src/added.txt").exists())
            assertEquals("top changed\n", File(workspace, "src/a.txt").readText())
            assertEquals("sub other changed\n", File(sub, "other.txt").readText())

            // With no paths, only the subfolder goes back.
            call("checkpoint_restore", "{'id': '$id', $dir}")
            assertEquals("sub other\n", File(sub, "other.txt").readText())
            assertEquals("top changed\n", File(workspace, "src/a.txt").readText())
        }

    /** `git init` in [folder], as an agent's clone would leave it: a nested repository the app leaves out. */
    private fun gitInit(folder: File) {
        val process = ProcessBuilder("git", "init", "-q", folder.path).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0) { output }
    }

    /** Runs git with [args] in [folder] and returns its output. */
    private fun git(
        folder: File,
        vararg args: String,
    ): String {
        val command = listOf("git", "-c", "user.name=t", "-c", "user.email=t@example.invalid") + args
        val process = ProcessBuilder(command).directory(folder).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0) { output }
        return output.trim()
    }

    /** A clone inside the chat's folder, which the app already snapshots: the device test that found the bug. */
    private fun nestedClone(): File {
        File(workspace, TOP).writeText("top\n")
        val clone = File(workspace, "networkx").apply { mkdirs() }
        gitInit(clone)
        File(clone, "pkg").mkdirs()
        CLONE_FILES.forEach { File(clone, it).writeText("$it old\n") }
        runBlocking { requireNotNull(appSnapshots().snapshot(workspace.path)) }
        return clone
    }

    @Test
    fun `a folder inside a git repository nested in the app's workspace saves, diffs and restores its files`() {
        val clone = nestedClone()
        val dir = "'dir': r'''${clone.path}'''"

        val saved = call("checkpoint_save", "{'label': 'before the edits', $dir}")
        assertEquals(clone.path, saved.getString(FOLDER))
        assertTrue(saved.toString(), saved.getString(FOLDER_NOTE).contains(workspace.path))
        // Named as the app names a history for that folder, so the two share it.
        assertTrue(File(ShadowSnapshots.gitDir(root.path, clone.path)).isDirectory)
        val id = saved.getString("id")
        CLONE_FILES.forEach { File(clone, it).writeText("$it new\n") }
        File(workspace, TOP).writeText("top changed\n")

        val diff = call("checkpoint_diff", "{'id': '$id', 'stat_only': True, $dir}").getString("summary")
        assertTrue(diff, CLONE_FILES.all { diff.contains(it) } && diff.contains("3 files changed"))

        val restored = call("checkpoint_restore", "{'id': '$id', $dir}")
        assertEquals(clone.path, restored.getString(FOLDER))
        CLONE_FILES.forEach { assertEquals("$it old\n", File(clone, it).readText()) }
        assertEquals("the parent folder is left as it is", "top changed\n", File(workspace, TOP).readText())
        assertTrue("the clone's own git stays", File(clone, ".git/HEAD").isFile)

        // The undo, and a restore of one path inside the clone, work on the same history.
        call("checkpoint_restore", "{'id': '${restored.getString("undo")}', $dir}")
        assertEquals("pkg/c.py new\n", File(clone, C_PY).readText())
        call("checkpoint_restore", "{'id': '$id', 'paths': ['pkg/c.py'], $dir}")
        assertEquals("pkg/c.py old\n", File(clone, C_PY).readText())
        assertEquals("a.py new\n", File(clone, A_PY).readText())
        val listed = call("checkpoint_list", "{$dir}")
        assertEquals(clone.path, listed.getString(FOLDER))
        assertTrue(listed.has(FOLDER_NOTE))
    }

    @Test
    fun `with no folder given, a working folder inside a nested git repository gets the same`() {
        val clone = nestedClone()
        val inside = File(clone, "pkg")
        val cwd = "import os; os.chdir(r'''${inside.path}''')"

        val saved = call("checkpoint_save", "{'dir': ''}", setup = cwd)
        assertEquals(clone.path, saved.getString(FOLDER))
        val id = saved.getString("id")
        File(inside, "c.py").writeText("pkg/c.py new\n")
        File(inside, "added.py").writeText("added\n")
        File(clone, A_PY).writeText("a.py new\n")

        val diff = call("checkpoint_diff", "{'id': '$id', 'stat_only': True, 'dir': ''}", setup = cwd).getString("summary")
        assertTrue(diff, diff.contains(C_PY) && diff.contains("pkg/added.py") && !diff.contains(" a.py"))

        // As for any subfolder, only the working folder goes back.
        call("checkpoint_restore", "{'id': '$id', 'dir': ''}", setup = cwd)
        assertEquals("pkg/c.py old\n", File(inside, "c.py").readText())
        assertFalse(File(inside, "added.py").exists())
        assertEquals("a.py new\n", File(clone, A_PY).readText())
    }

    @Test
    fun `a restore that runs out of time puts the files back and names the undo id`() {
        File(workspace, "a.txt").writeText("old\n")
        val saved = call("checkpoint_save").getString("id")
        File(workspace, "a.txt").writeText("new\n")

        val cut = call("checkpoint_restore", "{'id': '$saved'}", setup = "m.RESTORE_TIMEOUT_S = 0.000001").getString("error")

        assertTrue(cut, cut.contains("put back") && Regex("checkpoint [0-9a-f]{12}").containsMatchIn(cut))
        assertEquals("new\n", File(workspace, "a.txt").readText())
        val history = root.listFiles()!!.single { it.isDirectory }
        assertFalse("no lock is left behind", File(history, "index.lock").exists())
        assertTrue(call("checkpoint_save").has("id"))
    }

    @Test
    fun `only the newest checkpoints are kept, and nested repositories are left alone`() {
        val nested = File(workspace, "lib").apply { mkdirs() }
        File(nested, ".git").mkdirs()
        File(nested, "own.txt").writeText("theirs\n")
        listOf("first", "second", "third").forEach { call("checkpoint_save", "{'label': '$it'}", setup = "m.KEEP_CHECKPOINTS = 2") }
        val listed = call("checkpoint_list").getJSONArray("checkpoints")
        assertEquals(listOf("third", "second"), (0 until listed.length()).map { listed.getJSONObject(it).getString("label") })

        File(nested, "own.txt").writeText("theirs, changed\n")
        call("checkpoint_restore", "{'id': '${listed.getJSONObject(0).getString("id")}'}")
        assertEquals("theirs, changed\n", File(nested, "own.txt").readText())
    }

    @Test
    fun `a clone's first checkpoint starts from its own index and then needs nothing of its git`() {
        val clone = File(workspace, "clone").apply { mkdirs() }
        gitInit(clone)
        CLONE_FILES.forEach { File(clone, it).apply { parentFile.mkdirs() }.writeText("$it committed\n") }
        git(clone, "add", "-A")
        git(clone, "commit", "-qm", "init")
        File(clone, A_PY).writeText("a.py changed, not committed\n")
        File(clone, "untracked.txt").writeText("untracked\n")
        val dir = "'dir': r'''${clone.path}'''"

        val id = call("checkpoint_save", "{$dir}").getString("id")

        val history = File(ShadowSnapshots.gitDir(root.path, clone.path))
        assertFalse("borrows no objects once saved", File(history, "objects/info/alternates").exists())
        assertEquals("", git(history, "--git-dir=${history.path}", "fsck", "--connectivity-only", "--no-dangling"))
        // The checkpoint holds every file as it is now: committed, changed or untracked.
        CLONE_FILES.forEach { File(clone, it).writeText("overwritten\n") }
        File(clone, "untracked.txt").delete()
        call("checkpoint_restore", "{'id': '$id', $dir}")
        assertEquals("a.py changed, not committed\n", File(clone, A_PY).readText())
        assertEquals("pkg/c.py committed\n", File(clone, C_PY).readText())
        assertEquals("untracked\n", File(clone, "untracked.txt").readText())
    }

    @Test
    fun `a clone whose own git config filters files is saved from the files themselves`() {
        val clone = File(workspace, "filtered").apply { mkdirs() }
        gitInit(clone)
        // Through include.path, as a repository that ships its own .gitconfig sets it up.
        File(clone, "shared.gitconfig").writeText("[filter \"strip\"]\n\tclean = sed s/secret/XXX/\n")
        git(clone, "config", "include.path", "../shared.gitconfig")
        File(clone, ".gitattributes").writeText("*.txt filter=strip\n")
        File(clone, "notes.txt").writeText("my secret\n")
        // Older than the index, so git trusts the index for it rather than hashing it again.
        File(clone, "notes.txt").setLastModified(System.currentTimeMillis() - 60_000)
        git(clone, "add", "-A")
        git(clone, "commit", "-qm", "init")
        assertEquals("my XXX", git(clone, "show", "HEAD:notes.txt"))
        val dir = "'dir': r'''${clone.path}'''"

        val id = call("checkpoint_save", "{$dir}").getString("id")

        File(clone, "notes.txt").writeText("overwritten\n")
        call("checkpoint_restore", "{'id': '$id', $dir}")
        assertEquals("my secret\n", File(clone, "notes.txt").readText())
    }

    @Test
    fun `checkpoint_delete removes the agent's checkpoints, keeps the app's, and list shows the space used`() =
        runBlocking {
            File(workspace, "a.txt").writeText("one\n")
            requireNotNull(appSnapshots().snapshot(workspace.path))
            val first = call("checkpoint_save", "{'label': 'first'}").getString("id")
            call("checkpoint_save", "{'label': 'second'}")
            assertTrue(call("checkpoint_list").getString("storage").contains(root.path))

            assertEquals(1, call("checkpoint_delete", "{'id': '$first'}").getInt("deleted"))
            assertTrue(call("checkpoint_delete").getString("error").contains("all: true"))
            assertEquals(1, call("checkpoint_delete", "{'all': True}").getInt("deleted"))

            val left = call("checkpoint_list").getJSONArray("checkpoints")
            assertEquals(listOf("turn-start"), (0 until left.length()).map { left.getJSONObject(it).getString("kind") })
            val turnStart = left.getJSONObject(0).getString("id")
            assertTrue(call("checkpoint_delete", "{'id': '$turnStart'}").getString("error").contains("only the app removes"))
        }

    @Test
    fun `deleting the last checkpoint removes the store and its lock file with it`() {
        File(workspace, "a.txt").writeText("one\n")
        call("checkpoint_save", "{'label': 'only'}")
        assertTrue(root.listFiles().orEmpty().any { it.name.endsWith(".agent-lock") })

        assertEquals(1, call("checkpoint_delete", "{'all': True}").getInt("deleted"))

        assertEquals(emptyList<String>(), root.listFiles().orEmpty().map { it.name })
        // The next save starts a new store, under a new lock.
        assertTrue(call("checkpoint_save", "{'label': 'again'}").has("id"))
    }

    @Test
    fun `with no folder given, a folder holding other projects is refused`() =
        runBlocking {
            val project = File(workspace, "project").apply { mkdirs() }
            File(project, "a.txt").writeText("a\n")
            requireNotNull(appSnapshots().snapshot(project.path))

            val refused = call("checkpoint_save", "{'dir': ''}", setup = "import os; os.chdir(r'''${workspace.path}''')")

            assertTrue(refused.toString(), refused.getString("error").contains("other projects"))
        }

    @Test
    fun `ids that are not checkpoints are refused before reaching git`() {
        call("checkpoint_save")
        assertTrue(call("checkpoint_restore", "{'id': 'HEAD~1'}").has("error"))
        assertTrue(call("checkpoint_restore", "{'id': 'deadbeef'}").getString("error").contains("no checkpoint"))
        assertTrue(call("checkpoint_restore", "{'id': 'deadbeef', 'paths': ['../x']}").getString("error").contains("inside"))
    }

    @Test
    fun `what the app writes in the workspace and-code folder is left out of checkpoints, what the project keeps there is not`() {
        File(workspace, "a.txt").writeText("one\n")
        val saved = call("checkpoint_save", "{'label': 'before'}").getString("id")
        listOf("shell", "watch-bridge", "sessions-bridge", "android-bridge", "agent-display").forEach {
            File(workspace, ".and-code/$it/1.log").apply {
                parentFile!!.mkdirs()
                writeText("written by the app\n")
            }
        }
        File(workspace, ".and-code/actions.json").writeText("{\"actions\":[]}\n")
        File(workspace, "a.txt").writeText("edited\n")

        val diff = call("checkpoint_diff", "{'id': '$saved'}")

        assertTrue(diff.getString("summary"), diff.getString("summary").contains("actions.json"))
        assertFalse(diff.getString("summary"), diff.getString("summary").contains("1.log"))
        assertTrue(call("checkpoint_restore", "{'id': '$saved'}").has("undo"))
        assertEquals("one\n", File(workspace, "a.txt").readText())
        assertFalse(File(workspace, ".and-code/actions.json").exists())
        assertEquals("written by the app\n", File(workspace, ".and-code/shell/1.log").readText())
    }

    @Test
    fun `the script leaves out the same folders as the app's snapshots`() {
        val text = script.readText()
        ShadowSnapshots.EXCLUDED.forEach { assertTrue("$it is missing", text.contains("\"$it\",")) }
        assertTrue(text.contains("ROOT = \"${ShadowSnapshots.ROOT}\""))
    }

    private companion object {
        const val FOLDER = "folder"
        const val FOLDER_NOTE = "folder_note"
        const val TOP = "top.txt"
        const val A_PY = "a.py"
        const val C_PY = "pkg/c.py"
        val CLONE_FILES = listOf(A_PY, "b.py", C_PY)
    }
}
