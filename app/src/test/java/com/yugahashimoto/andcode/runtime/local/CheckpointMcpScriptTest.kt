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
    fun `the server lists the four checkpoint tools`() {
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
        assertEquals("checkpoint_diff,checkpoint_list,checkpoint_restore,checkpoint_save", output)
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
            assertEquals(workspace.path, saved.getString("folder"))
            val id = saved.getString("id")
            File(workspace, "src/a.txt").writeText("top changed\n")
            File(sub, "src/a.txt").writeText("sub changed\n")
            File(sub, "src/added.txt").writeText("added\n")
            File(sub, "other.txt").writeText("sub other changed\n")

            val diff = call("checkpoint_diff", "{'id': '$id', 'paths': ['src'], $dir}").getString("summary")
            assertTrue(diff, diff.contains("sub/src/a.txt") && !diff.contains(" src/a.txt"))

            val restored = call("checkpoint_restore", "{'id': '$id', 'paths': ['src'], $dir}")
            assertEquals(workspace.path, restored.getString("folder"))
            assertEquals("sub\n", File(sub, "src/a.txt").readText())
            assertFalse("files added since go", File(sub, "src/added.txt").exists())
            assertEquals("top changed\n", File(workspace, "src/a.txt").readText())
            assertEquals("sub other changed\n", File(sub, "other.txt").readText())

            // With no paths, only the subfolder goes back.
            call("checkpoint_restore", "{'id': '$id', $dir}")
            assertEquals("sub other\n", File(sub, "other.txt").readText())
            assertEquals("top changed\n", File(workspace, "src/a.txt").readText())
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
    fun `the script leaves out the same folders as the app's snapshots`() {
        val text = script.readText()
        ShadowSnapshots.EXCLUDED.forEach { assertTrue("$it is missing", text.contains("\"$it\",")) }
        assertTrue(text.contains("ROOT = \"${ShadowSnapshots.ROOT}\""))
    }
}
