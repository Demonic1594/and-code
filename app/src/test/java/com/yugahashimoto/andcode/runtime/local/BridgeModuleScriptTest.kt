package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The guest's shared bridge module (assets/scripts/andcode_bridge.py), run under the host's python3:
 * which chat a tool call names, and the request it writes for the app.
 */
class BridgeModuleScriptTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Before
    fun needsPython() {
        assumeTrue("python3 is not installed", pythonStarts())
    }

    @Test
    fun `each agent's way of naming its chat is read`() {
        val result =
            run(
                """
                print(b.chat_from_meta({'ai.opencode/sessionID': 'ses_1'}))
                print(b.chat_from_meta({'x-codex-turn-metadata': {'session_id': 'thread-2', 'turn_id': 't'}}))
                print(b.chat_from_meta({'x-codex-turn-metadata': json.dumps({'session_id': 'thread-3'})}))
                print(b.chat_from_meta({'x-codex-turn-metadata': {'thread_id': 'thread-4'}}))
                print(b.chat_from_meta({'x-codex-turn-metadata': 'not json'}))
                print(b.chat_from_meta({'ai.opencode/sessionID': 'a' * 201}))
                print(b.chat_from_meta({'ai.opencode/sessionID': 'bad\nid'}))
                print(b.chat_from_meta(None))
                """,
            )
        assertEquals("ses_1\nthread-2\nthread-3\nthread-4\nNone\nNone\nNone\nNone", result)
    }

    @Test
    fun `a call's own chat wins over the process's and the process's fills in`() {
        val result =
            run(
                """
                os.environ['ANDCODE_ANDROID_SESSION_ID'] = 'from-env'
                b.note_call({'name': 'x', '_meta': {'ai.opencode/sessionID': 'from-call'}})
                print(b.current_chat())
                b.note_call({'name': 'x'})
                print(b.current_chat())
                del os.environ['ANDCODE_ANDROID_SESSION_ID']
                print(b.current_chat())
                """,
            )
        assertEquals("from-call\nfrom-env\nNone", result)
    }

    @Test
    fun `a request names its chat, stays private and returns the reply's data`() {
        val bridgeDir = temp.newFolder("run-bridge")
        val result =
            run(
                """
                import pathlib, stat, threading, time
                pending = pathlib.Path(r'${bridgeDir.absolutePath}') / 'pending'
                responses = pathlib.Path(r'${bridgeDir.absolutePath}') / 'responses'
                seen = {}
                def app():
                    while True:
                        for f in (pending.glob('*.json') if pending.exists() else []):
                            seen['request'] = json.loads(f.read_text())
                            seen['modes'] = sorted({oct(stat.S_IMODE(p.stat().st_mode)) for p in (pending, f)})
                            f.unlink()
                            ok = seen['request']['op'] == 'list'
                            reply = {'ok': True, 'data': {'n': 1}} if ok else {'ok': False, 'error': 'nope'}
                            tmp = responses / (f.name + '.tmp')
                            tmp.write_text(json.dumps(reply))
                            os.replace(tmp, responses / f.name)
                            return
                        time.sleep(0.01)
                b.note_call({'_meta': {'ai.opencode/sessionID': 'ses_9'}})
                threading.Thread(target=app, daemon=True).start()
                print(b.request(pending, responses, 'list', {'a': 1}, 10, 0.01))
                print(seen['request']['chat'], seen['request']['args'], seen['modes'])
                threading.Thread(target=app, daemon=True).start()
                try:
                    b.request(pending, responses, 'stop', {}, 10, 0.01)
                except b.BridgeError as error:
                    print('error:', error)
                try:
                    b.request(pending, responses, 'list', {}, 0.05, 0.01, no_reply='gone after {timeout} s')
                except b.BridgeError as error:
                    print('error:', error)
                """,
            )
        assertEquals("{'n': 1}\nses_9 {'a': 1} ['0o600', '0o700']\nerror: nope\nerror: gone after 0.05 s", result)
    }

    @Test
    fun `a reply the app writes at once is read in milliseconds, not after a whole poll`() {
        val bridgeDir = temp.newFolder("fast-bridge")
        val result =
            run(
                """
                import pathlib, threading, time
                pending = pathlib.Path(r'${bridgeDir.absolutePath}') / 'pending'
                responses = pathlib.Path(r'${bridgeDir.absolutePath}') / 'responses'
                def app():
                    while True:
                        for f in (pending.glob('*.json') if pending.exists() else []):
                            f.unlink()
                            b.write_atomic(responses / f.name, {'ok': True, 'data': 'done'})
                            return
                        time.sleep(0.002)
                threading.Thread(target=app, daemon=True).start()
                started = time.monotonic()
                print(b.request(pending, responses, 'list', {}, 10, 1.0))
                print(time.monotonic() - started < 0.5)
                """,
            )
        assertEquals("done\nTrue", result)
    }

    @Test
    fun `calls handled on two threads each send their own chat`() {
        val result =
            run(
                """
                import threading
                seen = {}
                def call(chat):
                    b.note_call({'_meta': {'ai.opencode/sessionID': chat}})
                    started.wait()
                    seen[chat] = b.current_chat()
                started = threading.Event()
                threads = [threading.Thread(target=call, args=(c,)) for c in ('ses_a', 'ses_b')]
                for t in threads: t.start()
                started.set()
                for t in threads: t.join()
                print(seen['ses_a'], seen['ses_b'])
                """,
            )
        assertEquals("ses_a ses_b", result)
    }

    @Test
    fun `an Android tool's own wait reaches the bridge`() {
        val android = File(script.parentFile, "andcode-android-mcp.py")
        val result =
            run(
                """
                spec = importlib.util.spec_from_file_location('a', r'''${android.absolutePath}''')
                a = importlib.util.module_from_spec(spec)
                spec.loader.exec_module(a)
                waits = []
                a.andcode_bridge.request = lambda pending, responses, op, args, timeout_s, poll_s: waits.append(timeout_s) or {}
                a._call('adbRunTests', {}, 990)
                a._call('deviceInfo', {})
                print(waits)
                """,
            )
        assertEquals("[990, 90]", result)
    }

    private fun run(code: String): String {
        val driver =
            temp.newFile("driver.py").apply {
                writeText(
                    "import importlib.util, json, os\n" +
                        "spec = importlib.util.spec_from_file_location('b', r'''${script.absolutePath}''')\n" +
                        "b = importlib.util.module_from_spec(spec)\n" +
                        "spec.loader.exec_module(b)\n" +
                        code.trimIndent() + "\n",
                )
            }
        val out = temp.newFile("out.txt")
        val process =
            ProcessBuilder("python3", "-I", "-B", driver.absolutePath)
                .redirectErrorStream(true)
                .redirectOutput(out)
                .also { it.environment().remove(BridgeChat.SESSION_ENV) }
                .start()
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("python3 timed out")
        }
        val output = out.readText()
        check(process.exitValue() == 0) { output }
        driver.delete()
        out.delete()
        return output.trim()
    }

    private companion object {
        val script: File =
            listOf("src/main/assets/scripts/andcode_bridge.py", "app/src/main/assets/scripts/andcode_bridge.py")
                .map(::File)
                .first { it.isFile }

        fun pythonStarts(): Boolean =
            runCatching { ProcessBuilder("python3", "-c", "pass").start().waitFor(30, TimeUnit.SECONDS) }.getOrDefault(false)
    }
}
