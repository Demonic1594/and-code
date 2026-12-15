package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.runtime.local.RunMcpScriptDriver.SHELL_CALL
import com.yugahashimoto.andcode.runtime.local.RunMcpScriptDriver.SHELL_SETUP
import com.yugahashimoto.andcode.runtime.local.RunMcpScriptDriver.pythonStarts
import com.yugahashimoto.andcode.runtime.local.RunMcpScriptDriver.script
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.TimeUnit

/** The `and-code-run` server shared by several chats: a shell each, a cap on live shells, calls that don't wait in line. */
class RunMcpChatShellsScriptTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Before
    fun needsPython() {
        assumeTrue("python3 is not installed", pythonStarts())
    }

    private fun run(
        setup: String,
        code: String,
    ): String = RunMcpScriptDriver.run(temp, setup, code)

    @Test
    fun `chats that share one server each have their own shell, folder, variables and jobs`() {
        val result =
            run(
                SHELL_SETUP,
                """
                def as_chat(chat, name, args):
                    m.andcode_bridge.note_call({'_meta': {'ai.opencode/sessionID': chat}})
                    return m.handle(name, args)
                as_chat('chat-a', 'run_shell', {'command': 'cd / && export SECRET=a'})
                job = json.loads(as_chat('chat-a', 'run_shell', {'command': 'sleep 5', 'timeout_s': 1})[0].split('\n')[0])['job']
                answer = as_chat('chat-b', 'run_shell', {'command': 'echo ${'$'}{SECRET:-none} ${'$'}PWD'})[0]
                seen = answer.split('--- output ---')[1].split()
                print(seen[0], seen[1] != '/')
                print(as_chat('chat-b', 'run_shell_job', {})[0])
                print(as_chat('chat-b', 'run_shell_job', {'job': job, 'cancel': True})[1])
                print(as_chat('chat-a', 'run_shell', {'command': 'echo ${'$'}SECRET ${'$'}PWD'})[0].split('--- output ---')[1].split())
                for shell in m.all_shells():
                    shell.close()
                """,
            )
        assertEquals("none True\nNo background commands in this session.\nTrue\n['a', '/']", result)
    }

    @Test
    fun `past four live shells the one used longest ago ends, and its chat comes back where it was`() {
        val result =
            run(
                SHELL_SETUP,
                """
                def as_chat(chat, name, args):
                    m.andcode_bridge.note_call({'_meta': {'ai.opencode/sessionID': chat}})
                    return m.handle(name, args)
                for i in range(6):
                    as_chat('chat-%d' % i, 'run_shell', {'command': 'cd / && export MARK=%d' % i})
                print(sum(1 for shell in m.all_shells() if shell.alive()))
                again = as_chat('chat-0', 'run_shell', {'command': 'echo ${'$'}MARK ${'$'}PWD'})[0]
                print(again.split('--- output ---')[1].split(), 'Started a new shell' in again)
                for shell in m.all_shells():
                    shell.close()
                """,
            )
        assertEquals("4\n['0', '/'] True", result)
    }

    @Test
    fun `run_environment knows the app's PRoot by its file name, which the kernel's short name cuts`() {
        val result =
            run(
                "def bridge(op, args): raise AssertionError(op)",
                """
                for name in ('libopencode_android_proot.so', 'proot', 'gdb', None):
                    m._tracer = lambda name=name: name
                    r = m.tool_environment({})
                    print(r['underProot'], r.get('tracedBy'))
                """,
            )
        assertEquals("True None\nTrue None\nFalse gdb\nFalse None", result)
    }

    @Test
    fun `a long command does not hold up other calls, and a cancelled one is stopped without an answer`() {
        val result =
            run(
                SHELL_SETUP,
                """
                import io, os
                read_end, write_end = os.pipe()
                requests = os.fdopen(write_end, 'w')
                answers = []
                class Out:
                    def write(self, line):
                        answers.append((json.loads(line)['id'], time.monotonic()))
                    def flush(self):
                        pass
                server = threading.Thread(target=m.serve, args=(os.fdopen(read_end), Out()))
                server.start()
                def send(message):
                    requests.write(json.dumps(message) + '\n')
                    requests.flush()
                def call(i, chat, name, args):
                    params = {'name': name, 'arguments': args, '_meta': {'ai.opencode/sessionID': chat}}
                    send({'jsonrpc': '2.0', 'id': i, 'method': 'tools/call', 'params': params})
                call(2, 'chat-a', 'run_shell', {'command': 'sleep 2'})
                call(3, 'chat-b', 'run_shell', {'command': 'echo quick'})
                call(4, 'chat-a', 'run_shell', {'command': 'sleep 60', 'timeout_s': 100})
                time.sleep(3)
                cancelled = time.monotonic()
                send({'jsonrpc': '2.0', 'method': 'notifications/cancelled', 'params': {'requestId': 4}})
                call(5, 'chat-a', 'run_shell', {'command': 'echo after'})
                requests.close()
                server.join(30)
                order = [i for i, _ in answers]
                print(order, dict(answers)[5] - cancelled < 10)
                for shell in m.all_shells():
                    shell.close()
                """,
            )
        assertEquals("[3, 2, 5] True", result)
    }

    @Test
    fun `a server told to stop takes its shell and its saved variables with it`() {
        val shell = temp.newFolder("shell")
        // The saved variables live in the private folder under HOME, not beside the output logs.
        val home = temp.newFolder("home")
        val builder = ProcessBuilder("python3", "-I", "-B", script.absolutePath).redirectErrorStream(true)
        builder.environment()["ANDCODE_RUN_SHELL_DIR"] = shell.absolutePath
        builder.environment()["HOME"] = home.absolutePath
        val process = builder.start()
        try {
            process.outputStream.write((SHELL_CALL + "\n").toByteArray())
            process.outputStream.flush()
            val reply = process.inputStream.bufferedReader().readLine()
            assertTrue(reply, reply.contains("exitCode") && !reply.contains("isError"))
            val saved = home.walk().single { it.extension == "env" }
            assertTrue(saved.path, saved.exists())

            process.destroy()
            check(process.waitFor(30, TimeUnit.SECONDS)) { "the server did not stop on SIGTERM" }
            assertFalse(saved.path, saved.exists())
        } finally {
            process.destroyForcibly()
        }
    }
}
