package com.yugahashimoto.andcode.runtime.local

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
 * The guest's `and-code-run` MCP server, run under the host's python3 with the app's side of the
 * bridge replaced by a fake `_call`, so readiness and log handling are checked without a device.
 */
class RunMcpScriptTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Before
    fun needsPython() {
        assumeTrue("python3 is not installed", pythonStarts())
    }

    /** Loads the script as module `m` with fast polling, plus a fake bridge `bridge(op, args)` set by [setup], and runs [code]. */
    private fun run(
        setup: String,
        code: String,
    ): String {
        val driver =
            temp.newFile("driver.py").apply {
                writeText(
                    "import importlib.util, json, socket, threading, http.server, time\n" +
                        "spec = importlib.util.spec_from_file_location('m', r'''${script.absolutePath}''')\n" +
                        "m = importlib.util.module_from_spec(spec)\n" +
                        "spec.loader.exec_module(m)\n" +
                        "m.CHECK_INTERVAL_S = 0.01\n" +
                        "m.SETTLE_S = 0.05\n" +
                        setup.trimIndent() + "\n" +
                        "m._call = bridge\n" +
                        code.trimIndent() + "\n",
                )
            }
        val out = temp.newFile("out.txt")
        val process =
            ProcessBuilder("python3", "-I", "-B", driver.absolutePath)
                .redirectErrorStream(true)
                .redirectOutput(out)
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

    @Test
    fun `the server lists the eight run tools`() {
        val names =
            run(
                "def bridge(op, args): raise AssertionError(op)",
                "print(','.join(sorted(t['name'] for t in m.TOOLS)))",
            )
        assertEquals("run_environment,run_list,run_logs,run_restart,run_shell,run_shell_job,run_start,run_stop", names)
    }

    @Test
    fun `run_environment reports the machine and tells a program that starts from one that is broken`() {
        val result =
            run(
                "def bridge(op, args): raise AssertionError(op)",
                """
                import os, tempfile
                bin_dir = tempfile.mkdtemp()
                for name, body in (('good', 'echo good 1.2.3'), ('bad', 'echo cannot map memory >&2; exit 1')):
                    path = os.path.join(bin_dir, name)
                    with open(path, 'w') as handle:
                        handle.write('#!/bin/sh\n' + body + '\n')
                    os.chmod(path, 0o755)
                os.environ['PATH'] = bin_dir + os.pathsep + os.environ.get('PATH', '')
                m.TOOLCHAIN = (('good', '--version'), ('bad', '--version'), ('missing', '--version'))
                plain = m.tool_environment({})
                keys = ('arch', 'cpus', 'memoryMb', 'underProot', 'disk', 'suggestedJobs')
                print(sorted(k for k in keys if k in plain), 'toolchain' in plain)
                print(plain['suggestedJobs'] >= 1, plain['underProot'])
                full = m.tool_environment({'tools': True})
                print(full['toolchain'])
                print(any('bad' in note for note in [full.get('note', '')]))
                """,
            )
        assertEquals(
            "['arch', 'cpus', 'disk', 'memoryMb', 'suggestedJobs', 'underProot'] False\n" +
                "True False\n" +
                "{'good': 'good 1.2.3', 'bad': \"can't start (exit 1): cannot map memory\"}\n" +
                "True",
            result,
        )
    }

    @Test
    fun `only the tools that read are marked read-only, so Codex asks before the rest`() {
        val readOnly =
            run(
                "def bridge(op, args): raise AssertionError(op)",
                "print(','.join(sorted(t['name'] for t in m.TOOLS if t['annotations']['readOnlyHint'])))",
            )
        assertEquals("run_environment,run_list,run_logs", readOnly)
    }

    @Test
    fun `a start waits until its port accepts connections`() {
        val result =
            run(
                """
                server = socket.socket()
                server.bind(('127.0.0.1', 0))
                server.listen()
                PORT = server.getsockname()[1]
                def bridge(op, args):
                    process = {'name': 'web', 'status': 'running', 'port': PORT}
                    if op == 'start':
                        return dict(process, logCursor='1-0')
                    if op == 'list':
                        return {'processes': [process]}
                    return {'log': 'listening\n', 'cursor': '1-10'}
                """,
                """
                r = m.tool_start({'name': 'web', 'command': 'serve', 'port': PORT})
                print(r['ready'], r['readiness'].startswith('port'), r['recentOutput'].strip())
                """,
            )
        assertEquals("True True listening", result)
    }

    @Test
    fun `a request goes through the bridge files marked as coming from the tools`() {
        val bridgeDir = temp.newFolder("run-bridge")
        val result =
            run(
                """
                import pathlib
                real_call = m._call
                m.PENDING_DIR = pathlib.Path(r'${bridgeDir.absolutePath}') / 'pending'
                m.RESPONSES_DIR = pathlib.Path(r'${bridgeDir.absolutePath}') / 'responses'
                def app():
                    while True:
                        for f in (m.PENDING_DIR.glob('*.json') if m.PENDING_DIR.exists() else []):
                            request = json.loads(f.read_text())
                            f.unlink()
                            m.RESPONSES_DIR.mkdir(parents=True, exist_ok=True)
                            reply = {'ok': True, 'data': {'client': request['args']['client'], 'op': request['op']}}
                            (m.RESPONSES_DIR / f.name).write_text(json.dumps(reply))
                            return
                        time.sleep(0.01)
                threading.Thread(target=app, daemon=True).start()
                bridge = real_call
                """,
                "print(json.dumps(m.tool_stop({'name': 'web'})))",
            )
        assertEquals("""{"client": "mcp", "op": "stop"}""", result)
    }

    @Test
    fun `a crash ends the wait at once with the exit code and output`() {
        val result =
            run(
                """
                def bridge(op, args):
                    if op == 'start':
                        return {'name': 'api', 'status': 'running', 'logCursor': '1-0'}
                    if op == 'list':
                        return {'processes': [{'name': 'api', 'status': 'crashed', 'exitCode': 1}]}
                    return {'log': 'ModuleNotFoundError: flask\n'}
                """,
                """
                started = time.monotonic()
                r = m.tool_start({'name': 'api', 'command': 'python3 app.py', 'port': 5000, 'timeout_s': 30})
                print(r['ready'], r['exitCode'], 'crashed' in r['readiness'], 'flask' in r['recentOutput'], time.monotonic() - started < 5)
                """,
            )
        assertEquals("False 1 True True True", result)
    }

    @Test
    fun `a log pattern is found even when it arrives split across reads`() {
        val result =
            run(
                """
                chunks = ['compiling...\n  VITE ready i', 'n 312 ms\n']
                def bridge(op, args):
                    if op == 'start':
                        return {'name': 'web', 'status': 'running', 'logCursor': '1-0'}
                    if op == 'list':
                        return {'processes': [{'name': 'web', 'status': 'running'}]}
                    if 'cursor' in args and chunks:
                        return {'log': chunks.pop(0), 'cursor': '1-x'}
                    return {'log': '', 'cursor': '1-x'}
                """,
                """
                r = m.tool_start({'name': 'web', 'command': 'npm run dev', 'log_pattern': r'ready in \d+ ms'})
                print(r['ready'], r['readiness'])
                """,
            )
        assertEquals("True printed 'ready in 312 ms'", result)
    }

    @Test
    fun `the http check goes direct, never through a proxy, and takes a 404 as an answer`() {
        val result =
            run(
                """
                import os
                os.environ['http_proxy'] = os.environ['HTTP_PROXY'] = 'http://127.0.0.1:9'
                class Handler(http.server.BaseHTTPRequestHandler):
                    def do_GET(self):
                        self.send_response(404)
                        self.end_headers()
                    def log_message(self, *args):
                        pass
                httpd = http.server.HTTPServer(('127.0.0.1', 0), Handler)
                threading.Thread(target=httpd.serve_forever, daemon=True).start()
                PORT = httpd.server_address[1]
                def bridge(op, args):
                    process = {'name': 'api', 'status': 'running', 'port': PORT}
                    if op == 'list':
                        return {'processes': [process]}
                    if op == 'start':
                        return dict(process, logCursor='1-0')
                    return {'log': ''}
                """,
                """
                r = m.tool_start({'name': 'api', 'command': 'x', 'port': PORT, 'wait_for': 'http', 'http_path': 'health'})
                print(r['ready'], r['readiness'])
                """,
            )
        assertEquals("True GET health answered 404", result)
    }

    @Test
    fun `without a port or pattern a start returns once it has stayed up a moment`() {
        val result =
            run(
                """
                def bridge(op, args):
                    process = {'name': 'w', 'status': 'running'}
                    if op == 'list':
                        return {'processes': [process]}
                    if op == 'start':
                        return dict(process, logCursor='1-0')
                    return {'log': ''}
                """,
                """
                r = m.tool_start({'name': 'w', 'command': 'npm run watch'})
                print(r['ready'], r['readiness'].startswith('still running'))
                """,
            )
        assertEquals("True True", result)
    }

    @Test
    fun `a port the command names is waited on when the agent gives none`() {
        val result =
            run(
                """
                    seen = []
                    def bridge(op, args):
                        seen.append((op, args.get('port')))
                        return {'name': 'web', 'status': 'running', 'logCursor': '1-0'}
                """,
                """
                    named = [m.port_in_command(c) for c in ('python3 -m http.server 18765 --bind 127.0.0.1', 'npm run dev -- --port 5173',
                        'PORT=8000 node server.js', '-p 4000 ./bin', 'sleep 3000 --max-minutes 60', 'node server.js --host 127.0.0.1')]
                    reply = m.tool_start({'name': 'web', 'command': 'python3 -u -m http.server 18765', 'wait_for': 'none'})
                    print(named, seen, reply.get('logCursor'))
                """,
            )

        // `python3 -m http.server` logs no URL when its output is not a terminal: the port was in the command.
        assertEquals("[18765, 5173, 8000, 4000, None, None] [('start', None)] 1-0", result)
    }

    @Test
    fun `a start that is ready hands back the cursor its output was read to`() {
        val result =
            run(
                """
                    server = socket.socket()
                    server.bind(('127.0.0.1', 0))
                    server.listen()
                    PORT = server.getsockname()[1]
                    def bridge(op, args):
                        if op == 'logs':
                            return {'name': 'web', 'status': 'running', 'log': 'serving\n', 'cursor': '7-40'}
                        return dict({'name': 'web', 'status': 'running', 'port': PORT, 'logCursor': '1-0'})
                """,
                """
                    reply = m.tool_start({'name': 'web', 'command': 'x', 'port': PORT})
                    print(reply['ready'], reply['logCursor'], reply['recentOutput'].strip())
                """,
            )

        assertEquals("True 7-40 serving", result)
    }

    @Test
    fun `port 0 asks for a free port and run_logs filters lines but keeps the cursor`() {
        val result =
            run(
                """
                seen = {}
                def bridge(op, args):
                    seen[op] = args
                    if op == 'start':
                        return {'name': 'w', 'status': 'running', 'port': args['port']}
                    return {'name': 'w', 'status': 'running', 'log': 'ok\nERROR one\nok\nerror two\n', 'cursor': '1-40', 'more': False}
                """,
                """
                r = m.tool_start({'name': 'w', 'command': 'x', 'port': 0, 'wait_for': 'none'})
                print(1 <= r['port'] <= 65535)
                text = m.tool_logs({'name': 'w', 'cursor': '1-0', 'filter': '(?i)error'})
                header, output = text.split('\n--- output ---\n')
                h = json.loads(header)
                print(h['matchedLines'], h['cursor'], output.replace('\n', '|'), seen['logs']['cursor'])
                """,
            )
        assertEquals("True\n2 1-40 ERROR one|error two 1-0", result)
    }

    @Test
    fun `a refusal from the app is an error result, not a crash of the server`() {
        val result =
            run(
                """
                def bridge(op, args):
                    raise m.ToolError('Port 5173 is already used by "web".')
                """,
                """
                text, is_error = m.handle('run_start', {'name': 'x', 'command': 'y', 'port': 5173, 'wait_for': 'none'})
                print(is_error, text)
                print(m.handle('run_start', {'name': 'x'})[1], m.handle('nope', {})[1])
                """,
            )
        assertEquals("True Port 5173 is already used by \"web\".\nTrue True", result)
    }

    @Test
    fun `run_shell keeps the folder and variables, and brings them back after a stopping timeout`() {
        val result =
            run(
                SHELL_SETUP,
                """
                import os
                os.umask(0o022)
                def header(text):
                    return json.loads(text.split('\n--- output ---\n')[0])
                def out(text):
                    return text.split('\n--- output ---\n')[1]
                folder = tempfile.mkdtemp()
                m.tool_shell({'command': 'export FOO=bar; cd ' + folder})
                print(out(m.tool_shell({'command': 'printenv FOO; pwd'})) == 'bar\n' + folder)
                slow = header(m.tool_shell({'command': 'sleep 30', 'timeout_s': 1, 'on_timeout': 'stop'}))
                print(slow['timedOut'], slow['exitCode'], slow['seconds'] < 10)
                again = m.tool_shell({'command': 'printenv FOO; pwd'})
                print(out(again) == 'bar\n' + folder, 'new shell' in header(again)['note'])
                print(header(m.tool_shell({'command': 'false'}))['exitCode'])
                print(out(m.tool_shell({'command': 'printenv FOO || echo none', 'fresh': True})))
                saved = m.SHELL.env_file
                print(oct(os.stat(saved).st_mode & 0o777))
                m.SHELL.close()
                print(not os.path.exists(saved))
                """,
            )
        assertEquals("True\nTrue None True\nTrue True\n1\nnone\n0o600\nTrue", result)
    }

    @Test
    fun `run_shell keeps the start, the end and error lines, and saves all of it`() {
        val result =
            run(
                SHELL_SETUP,
                """
                text = m.tool_shell({'command': "seq 1 3000 | sed 's/^/compiling /'; echo 'a.kt:3: error: unresolved reference' >&2; seq 3001 6000 | sed 's/^/compiling /'"})
                head, body = text.split('\n--- output ---\n')
                head = json.loads(head)
                lines = body.split('\n')
                print(lines[0], '|', lines[-1], '|', len(body) <= m.DEFAULT_SHELL_CHARS)
                print('a.kt:3: error: unresolved reference' in lines, head['trimmed']['lines'], head['trimmed']['errorLinesShown'])
                print(open(head['fullOutput']).read().count('\n'))
                """,
            )
        assertEquals("compiling 1 | compiling 6000 | True\nTrue 6001 1\n6001", result)
    }

    @Test
    fun `run_shell cleans colours and progress bars, folds repeats, and survives exit and syntax errors`() {
        val result =
            run(
                SHELL_SETUP,
                """
                def out(text):
                    return text.split('\n--- output ---\n')[1]
                print(repr(out(m.tool_shell({'command': r"printf '\033[31mred\033[0m\n10%%\r50%%\rdone\nx\nx\nx\n'"}))))
                print(m.tool_shell({'command': 'exit 7'}).startswith('{"seconds"'))
                print(json.loads(m.tool_shell({'command': 'if then'}).split('\n')[0])['exitCode'] != 0)
                print(out(m.tool_shell({'command': 'echo still here'})))
                """,
            )
        assertEquals("'red\\ndone\\nx  [same line 3 times]'\nTrue\nTrue\nstill here", result)
    }

    @Test
    fun `run_shell moves a command past its wait to the background, where run_shell_job waits for it or cancels it`() {
        val result =
            run(
                SHELL_SETUP,
                """
                def header(text):
                    return json.loads(text.split('\n--- output ---\n')[0])
                def out(text):
                    return text.split('\n--- output ---\n')[1]
                m.tool_shell({'command': 'export FOO=bar'})
                began = time.monotonic()
                slow = m.tool_shell({'command': 'echo started; sleep 2; echo finished; false', 'timeout_s': 1})
                print(header(slow)['running'], header(slow)['job'], out(slow), time.monotonic() - began < 2)
                print(out(m.tool_shell({'command': 'printenv FOO'})))
                done = m.tool_shell_job({'job': 's1', 'wait_s': 10})
                print(header(done)['state'], header(done)['exitCode'], out(done).split('\n'))
                m.tool_shell({'command': 'sleep 30', 'timeout_s': 1})
                print(header(m.tool_shell_job({'job': 's2', 'cancel': True}))['state'])
                print(m.handle('run_shell_job', {'job': 's9'})[1])
                limited = m.SHELL.run('sleep 30', 1, limit_s=2)[0]
                m.SHELL.jobs[limited['job']].wait(10)
                print(m.SHELL.jobs[limited['job']].state)
                """,
            )
        assertEquals("True s1 started True\nbar\ndone 1 ['started', 'finished']\ncancelled\nTrue\ntimedOut", result)
    }

    @Test
    fun `run_shell puts shell options back after each command and scopes cwd to one command`() {
        val result =
            run(
                SHELL_SETUP,
                """
                def out(text):
                    return text.split('\n--- output ---\n')[1]
                home = tempfile.mkdtemp()
                other = tempfile.mkdtemp()
                m.tool_shell({'command': 'cd ' + home})
                m.tool_shell({'command': 'set -euo pipefail; trap "echo trapped" ERR'})
                print(repr(out(m.tool_shell({'command': 'false | true; false; echo ${'$'}{UNSET_VARIABLE:-unset}; echo still'}))))
                print(out(m.tool_shell({'command': 'pwd', 'cwd': other})) == other)
                print(out(m.tool_shell({'command': 'pwd'})) == home)
                m.tool_shell({'command': 'mkdir -p inner && cd inner', 'cwd': other})
                print(out(m.tool_shell({'command': 'pwd'})) == other + '/inner')
                """,
            )
        assertEquals("'unset\\nstill'\nTrue\nTrue\nTrue", result)
    }

    @Test
    fun `run_shell keeps exported variables and command files out of the workspace, private, and deletes them on close`() {
        val result =
            run(
                SHELL_SETUP,
                """
                import os, stat
                m.tool_shell({'command': 'export API_TOKEN=secret'})
                state = m.SHELL.state
                files = list(state.iterdir())
                print([p.suffix for p in files], oct(stat.S_IMODE(state.stat().st_mode)), {oct(stat.S_IMODE(p.stat().st_mode)) for p in files})
                print(any('secret' in p.read_text() for p in m.SHELL.dir.glob('*.log')))
                stale = state / '999999.env'
                stale.write_text('declare -x OLD=1')
                m.SHELL.forget()
                m.tool_shell({'command': 'true'})
                print(stale.exists())
                m.SHELL.close()
                print(list(state.iterdir()))
                print(str(m.SHELL_STATE_DIR).startswith('/workspace'))
                """,
            )
        assertEquals("['.env'] 0o700 {'0o600'}\nFalse\nFalse\n[]\nFalse", result)
    }

    @Test
    fun `run_shell shows the lines around each error line it pulls out of the middle`() {
        val result =
            run(
                SHELL_SETUP,
                """
                text = m.tool_shell({'command': "seq 1 3000 | sed 's/^/compiling /'; echo 'Main.kt:3: error: unresolved reference'; echo '    at Main.kt:3'; seq 3001 6000 | sed 's/^/compiling /'"})
                head, body = text.split('\n--- output ---\n')
                lines = body.split('\n')
                at = lines.index('Main.kt:3: error: unresolved reference')
                print(lines[at - 2 : at + 3])
                print(json.loads(head)['trimmed']['contextLines'])
                """,
            )
        assertEquals(
            "['compiling 2999', 'compiling 3000', 'Main.kt:3: error: unresolved reference', '    at Main.kt:3', 'compiling 3001']\n2",
            result,
        )
    }

    @Test
    fun `the http check does not follow a redirect off the server`() {
        val result =
            run(
                """
                landed = []
                class Landing(http.server.BaseHTTPRequestHandler):
                    def do_GET(self):
                        landed.append(1)
                        self.send_response(200)
                        self.end_headers()
                    def log_message(self, *args):
                        pass
                other = http.server.HTTPServer(('127.0.0.1', 0), Landing)
                threading.Thread(target=other.serve_forever, daemon=True).start()
                class Handler(http.server.BaseHTTPRequestHandler):
                    def do_GET(self):
                        self.send_response(302)
                        self.send_header('Location', 'http://127.0.0.1:%d/elsewhere' % other.server_address[1])
                        self.send_header('Connection', 'close')
                        self.end_headers()
                    def log_message(self, *args):
                        pass
                httpd = http.server.HTTPServer(('127.0.0.1', 0), Handler)
                threading.Thread(target=httpd.serve_forever, daemon=True).start()
                PORT = httpd.server_address[1]
                def bridge(op, args):
                    process = {'name': 'api', 'status': 'running', 'port': PORT}
                    if op == 'list':
                        return {'processes': [process]}
                    if op == 'start':
                        return dict(process, logCursor='1-0')
                    return {'log': ''}
                """,
                """
                r = m.tool_start({'name': 'api', 'command': 'x', 'port': PORT, 'wait_for': 'http'})
                print(r['ready'], r['readiness'], len(landed))
                """,
            )
        assertEquals("True GET / answered 302 0", result)
    }

    @Test
    fun `run_shell is not failed by another server pruning the shell folder`() {
        val result =
            run(
                SHELL_SETUP +
                    "\nimport pathlib\n" +
                    "real_glob = pathlib.Path.glob\n" +
                    "def racing_glob(self, pattern):\n" +
                    "    found = list(real_glob(self, pattern))\n" +
                    "    if found:\n" +
                    "        found[0].unlink()\n" +
                    "    return iter(found)\n" +
                    "pathlib.Path.glob = racing_glob\n",
                """
                try:
                    text = m.tool_shell({'command': 'echo ok'})
                    print(json.loads(text.split('\n')[0])['exitCode'], text.split('\n--- output ---\n')[1])
                except Exception as error:
                    print('RAISED', type(error).__name__)
                """,
            )
        assertEquals("0 ok", result)
    }

    @Test
    fun `a huge output is read as its start and its end, and the reply says what was not read`() {
        val result =
            run(
                SHELL_SETUP + "\nm.MAX_SHELL_READ_BYTES = 3000",
                """
                text = m.tool_shell({'command': 'seq 1 2000'})
                head, body = text.split('\n--- output ---\n')
                lines = [line for line in body.split('\n') if line]
                print(lines[0], lines[-1], json.loads(head)['unreadBytes'] > 0)
                """,
            )
        assertEquals("1 2000 True", result)
    }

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

    private companion object {
        /** A shell whose logs go to a temporary folder, and a bridge that must not be called. */
        const val SHELL_SETUP = "import tempfile\nm.SHELL = m.Shell(tempfile.mkdtemp())\ndef bridge(op, args): raise AssertionError(op)"

        /** One run_shell call, as a client writes it. */
        const val SHELL_CALL =
            """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"run_shell","arguments":{"command":"export A=1"}}}"""

        val script: File =
            listOf("src/main/assets/scripts/andcode-run-mcp.py", "app/src/main/assets/scripts/andcode-run-mcp.py")
                .map(::File)
                .first { it.isFile }

        fun pythonStarts(): Boolean =
            runCatching { ProcessBuilder("python3", "-c", "pass").start().waitFor(30, TimeUnit.SECONDS) }.getOrDefault(false)
    }
}
