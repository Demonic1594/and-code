#!/usr/bin/env python3
"""AndCode guest run MCP server (stdlib only): `andcode-run` as native agent tools.

The same processes as the `andcode-run` command, through the same request/response file bridge
under /root/.local/share/and-code/run-bridge, so a server started either way shows up in the other, in the
app's Processes screen and in its notification. What the tools add over the command:

- Readiness: run_start (and run_restart) can wait until the server accepts connections, answers
  HTTP, or prints a line matching a pattern, and say why not when it crashes or times out. The
  checks run here in the guest, against 127.0.0.1, so they test the address the agent will use, and
  each bridge request stays short.
- Log cursors: every start returns a cursor, and run_logs returns only the output after a cursor
  plus a new one, so an agent reads a long-running log without re-reading it. A cursor names one
  start of the process, so after a restart it is recognised as stale.
- Structured replies: ports with where they came from, URLs, status and exit codes as JSON.
- run_shell: one-off commands in a shell that stays open for the session (folder and exported
  variables carry over; shell options and a per-command cwd don't), with long output trimmed to its
  start, its end and the error lines between (with the lines around them), the whole output kept in a
  file. A command still running when the wait ends carries on in the background as a job for
  run_shell_job, under a time limit. It runs here, not through the app, because it lasts no longer
  than this server.

Speaks MCP over stdio (newline-delimited JSON-RPC) with no third-party dependencies, so it runs on
the bare runtime rootfs python3.
"""

import json
import os
import re
import select
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import threading
import time
import uuid
from pathlib import Path

# The shared bridge module is installed next to this script; -I leaves the script's folder off sys.path.
sys.path.insert(0, str(Path(__file__).resolve().parent))
import andcode_bridge  # noqa: E402

BRIDGE_ROOT = andcode_bridge.bridge_dir("run")
PENDING_DIR = BRIDGE_ROOT / "pending"
RESPONSES_DIR = BRIDGE_ROOT / "responses"

# Keep in step with RunBridge.REQUEST_EXPIRES_AFTER_MILLIS in the app (35 s).
RESPONSE_TIMEOUT_S = 30
POLL_INTERVAL_S = 0.2

# Readiness and log waits stay under the 120 s the agents give this server's calls.
DEFAULT_READY_TIMEOUT_S = 60
MAX_WAIT_S = 100
CHECK_INTERVAL_S = 0.5
# With nothing to wait for, how long a new process must stay up to count as started.
SETTLE_S = 3
DEFAULT_LOG_BYTES = 8000
MAX_LOG_BYTES = 100000
EXCERPT_BYTES = 1500
FAILURE_EXCERPT_BYTES = 4000
# How much recent output a log pattern is matched against, so a line split across reads still matches.
PATTERN_WINDOW = 65536
ENDED = ("crashed", "exited", "stopped")

NO_REPLY = (
    "The AndCode app did not answer within {timeout} s. It handles requests while it is open or while "
    "an agent is running in it. Tell the user; do not start the server with nohup or & instead."
)


class ToolError(RuntimeError):
    pass


def _call(op, args):
    """Writes a request for the AndCode app and waits for its reply's data."""
    data = andcode_bridge.request(
        PENDING_DIR,
        RESPONSES_DIR,
        op,
        dict(args, client="mcp"),
        RESPONSE_TIMEOUT_S,
        POLL_INTERVAL_S,
        error=ToolError,
        no_reply=NO_REPLY,
        refused="the app refused the request",
    )
    return data or {}


def _dump(value):
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"))


def _name(args):
    name = str(args.get("name") or "").strip()
    if not name:
        raise ToolError("name is required")
    return name


def _bounded(args, key, default, low, high):
    value = args.get(key)
    if value is None:
        return default
    try:
        number = int(value)
    except (TypeError, ValueError):
        raise ToolError(f"{key} must be a whole number") from None
    return max(low, min(high, number))


def free_port():
    """A port nothing listens on now, for a server that may take any."""
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


# A port a command line names outright: `--port 5173`, `--port=5173`, `-p 5173`, `PORT=5173`.
_PORT_OPTION = re.compile(r"(?<![\w-])(?:--port|-p|port|PORT)[ =:]+(\d{1,5})(?![\w.:-])")
# A number given to a server that takes its port as a bare argument: `python3 -m http.server 18765`,
# `php -S 127.0.0.1:8080`, `manage.py runserver 8000`. Any other number (`sleep 3000`, `--timeout 5000`)
# is not a port.
_LONE_NUMBER = re.compile(r"(?:http\.server|SimpleHTTPServer|runserver|php\s+-S)\s+(?:[\w.\[\]:-]*:)?(\d{2,5})(?![\w.:-])")
# A port given as the address to bind, after the option that names it: `gunicorn -b :8000 app`,
# `node server.js --listen 0.0.0.0:8000`. The short -b is read after any command, not gunicorn's
# alone. An address alone (`--bind 127.0.0.1`) names no port, and neither does a `file.py:42`, a
# slice or a URL in a variable set before the command.
_BIND_OPTION = re.compile(r"(?<![\w-])(?:-b|--bind|--listen)[ =]+(?:[A-Za-z0-9.\[\]:-]*:)?(\d{1,5})(?![\w.:-])")


def port_in_command(command):
    """
    The port a command line names, or None.

    A server's port is otherwise read from the first local URL it prints, and many servers print it
    only when their output is flushed: `python3 -m http.server 18765` logs nothing of the kind when it
    is started without -u, so a start without `port` waited its whole timeout for a port that had been
    in the command all along. An explicit option counts first, then what a bind option names, then a
    bare number given to a server that takes its port that way (http.server, runserver, php -S).
    """
    for pattern, low in ((_PORT_OPTION, 1), (_BIND_OPTION, 1), (_LONE_NUMBER, 1)):
        found = pattern.search(command)
        if found and low <= int(found.group(1)) <= 65535:
            return int(found.group(1))
    return None


def accepting_host(port):
    """The loopback address a server on `port` accepts connections on, or None."""
    for family, host in ((socket.AF_INET, "127.0.0.1"), (socket.AF_INET6, "::1")):
        try:
            with socket.socket(family, socket.SOCK_STREAM) as sock:
                sock.settimeout(1)
                sock.connect((host, port))
                return host
        except OSError:
            continue
    return None


# Direct, never through a proxy the agent's environment may set, and never past a redirect: the server
# is on this device, and a request of ours should not leave it. urllib (with http.client and ssl) costs
# about 7 MB and 10 ms to import, and most chats only use run_shell, so it loads on the first HTTP check.
_DIRECT = None


def _direct_opener():
    global _DIRECT
    if _DIRECT is None:
        import urllib.request

        class _NoRedirect(urllib.request.HTTPRedirectHandler):
            """Leaves a 3xx as the answer: where it leads is not this device's server."""

            def redirect_request(self, req, fp, code, msg, headers, newurl):
                return None

        _DIRECT = urllib.request.build_opener(urllib.request.ProxyHandler({}), _NoRedirect())
    return _DIRECT


def http_status(host, port, path):
    """The HTTP status a GET of `path` gets, or None when nothing answers."""
    import urllib.error
    import urllib.request

    netloc = f"[{host}]:{port}" if ":" in host else f"{host}:{port}"
    if not path.startswith("/"):
        path = "/" + path
    try:
        with _direct_opener().open(urllib.request.Request(f"http://{netloc}{path}", method="GET"), timeout=3) as response:
            return response.status
    except urllib.error.HTTPError as error:
        return error.code
    except (urllib.error.URLError, OSError, ValueError):
        return None


def _find(name):
    for process in _call("list", {}).get("processes", []):
        if process.get("name") == name:
            return process
    return None


def _tail_and_cursor(name, max_bytes):
    """The last of a process's output and the cursor that follows it, for run_logs to continue from."""
    try:
        chunk = _call("logs", {"name": name, "maxBytes": max_bytes})
        return chunk.get("log", ""), chunk.get("cursor")
    except ToolError:
        return "", None


def _mode(args, port):
    mode = str(args.get("wait_for") or "auto").lower()
    if mode not in ("auto", "none", "port", "http", "log"):
        raise ToolError("wait_for is one of auto, none, port, http, log")
    if mode == "auto":
        if args.get("log_pattern"):
            return "log"
        if args.get("http_path"):
            return "http"
        return "port" if port else "settle"
    if mode == "log" and not args.get("log_pattern"):
        raise ToolError('wait_for "log" needs log_pattern')
    return mode


def wait_ready(name, started, mode, args, named_port=None):
    """
    Waits until `name` is ready by `mode` and returns what an agent needs to know about it. It
    returns early, not ready, when the process ends; a timeout leaves it running. [named_port] is a
    port taken from the command line rather than from the agent, said in the reply when it is the one.
    """
    timeout = _bounded(args, "timeout_s", DEFAULT_READY_TIMEOUT_S, 1, MAX_WAIT_S)
    pattern = None
    if mode == "log":
        try:
            pattern = re.compile(str(args["log_pattern"]), re.MULTILINE)
        except re.error as error:
            raise ToolError(f"log_pattern is not a valid regular expression: {error}") from None
    http_path = str(args.get("http_path") or "/")
    begun = time.monotonic()
    deadline = begun + (SETTLE_S if mode == "settle" else timeout)
    cursor = started.get("logCursor")
    window = ""
    process = started
    last_status = None
    while True:
        process = _find(name) or process
        status = process.get("status")
        if status in ENDED:
            return _verdict(process, False, f"it {status} before it was ready", begun, FAILURE_EXCERPT_BYTES)
        port = process.get("port") or named_port
        if port and not process.get("port"):
            # The reply names the port the command gave, with its address, as if the agent had passed it.
            process = {**process, "port": port}
        if mode == "log":
            chunk = _call("logs", {"name": name, "cursor": cursor, "maxBytes": MAX_LOG_BYTES})
            cursor = chunk.get("cursor", cursor)
            window = (window + chunk.get("log", ""))[-PATTERN_WINDOW:]
            match = pattern.search(window)
            if match:
                return _verdict(process, True, f"printed {match.group(0)[:200]!r}", begun, EXCERPT_BYTES)
        elif mode in ("port", "http") and port:
            host = accepting_host(port)
            if host and mode == "port":
                where = " (the port the command names)" if named_port == port else ""
                return _verdict(process, True, f"port {port} accepts connections{where}", begun, EXCERPT_BYTES, host)
            if host:
                last_status = http_status(host, port, http_path)
                if last_status is not None and last_status < 500:
                    return _verdict(process, True, f"GET {http_path} answered {last_status}", begun, EXCERPT_BYTES, host)
        if time.monotonic() >= deadline:
            if mode == "settle":
                return _verdict(process, True, f"still running after {SETTLE_S} s", begun, EXCERPT_BYTES)
            return _verdict(process, False, _timeout_reason(mode, port, last_status, timeout), begun, FAILURE_EXCERPT_BYTES)
        time.sleep(CHECK_INTERVAL_S)


def _timeout_reason(mode, port, last_status, timeout):
    if mode == "log":
        return f"log_pattern did not appear within {timeout} s"
    if not port:
        return f"no port was given and it printed no local URL within {timeout} s"
    if mode == "http" and last_status is not None:
        return f"GET answered {last_status} until the {timeout} s timeout"
    return f"nothing accepted connections on port {port} within {timeout} s"


def _verdict(process, ready, reason, begun, excerpt_bytes, host=None):
    result = dict(process)
    result["ready"] = ready
    result["readiness"] = reason
    result["waitedSeconds"] = round(time.monotonic() - begun, 1)
    if result.get("port") and process.get("status") not in ENDED:
        # The address it really answers on: a server bound to 127.0.0.1 alone is not at every "localhost"
        # (a client may try ::1 first), and one bound to ::1 alone is not at 127.0.0.1.
        host = host or accepting_host(result["port"])
        if host:
            result["url"] = f"http://[{host}]:{result['port']}" if ":" in host else f"http://{host}:{result['port']}"
    output, cursor = _tail_and_cursor(process.get("name", ""), excerpt_bytes)
    if output:
        result["recentOutput"] = output
    # The description promises a cursor for run_logs; the reply used to end at the recent output.
    if cursor:
        result["logCursor"] = cursor
    if not ready and process.get("status") not in ENDED:
        result["note"] = "It is still running. Read run_logs to see why, then fix it or stop it with run_stop."
    return result


def tool_start(args):
    name = _name(args)
    command = str(args.get("command") or "").strip()
    if not command:
        raise ToolError("command is required: the shell command line to run, e.g. npm run dev")
    request = {"name": name, "command": command, "directory": str(args.get("cwd") or "/workspace")}
    port = args.get("port")
    if port is not None:
        try:
            port = int(port)
        except (TypeError, ValueError):
            raise ToolError("port must be a number") from None
        if port == 0:
            port = free_port()
        if not 1 <= port <= 65535:
            raise ToolError("port must be between 1 and 65535, or 0 for a free one")
        request["port"] = port
    if args.get("restart"):
        request["restart"] = str(args["restart"])
    if args.get("max_minutes") is not None:
        request["maxMinutes"] = _bounded(args, "max_minutes", 0, 0, 100000)
    named_port = None
    if port is None:
        # Waited on only: sent as the process's port it would become its $PORT, and a guess must not
        # change what the command does.
        named_port = port_in_command(command)
    mode = _mode(args, port or named_port)
    started = _call("start", request)
    if mode == "none":
        return started
    return wait_ready(name, started, mode, args, named_port)


def tool_restart(args):
    name = _name(args)
    known = _find(name)
    mode = _mode(args, (known or {}).get("port"))
    started = _call("restart", {"name": name})
    if mode == "none":
        return started
    return wait_ready(name, started, mode, args)


def tool_list(_args):
    return {"processes": _call("list", {}).get("processes", [])}


def tool_stop(args):
    return _call("stop", {"name": _name(args)})


def tool_logs(args):
    name = _name(args)
    max_bytes = _bounded(args, "max_bytes", DEFAULT_LOG_BYTES, 200, MAX_LOG_BYTES)
    wait = _bounded(args, "wait_s", 0, 0, MAX_WAIT_S)
    cursor = str(args.get("cursor") or "").strip() or None
    pattern = None
    if args.get("filter"):
        try:
            pattern = re.compile(str(args["filter"]))
        except re.error as error:
            raise ToolError(f"filter is not a valid regular expression: {error}") from None
    request = {"name": name, "maxBytes": max_bytes}
    if cursor:
        request["cursor"] = cursor
    deadline = time.monotonic() + wait
    while True:
        chunk = _call("logs", request)
        waiting = cursor and not chunk.get("log") and chunk.get("status") not in ENDED
        if not waiting or time.monotonic() >= deadline:
            break
        time.sleep(CHECK_INTERVAL_S)
    text = chunk.pop("log", "")
    if pattern is not None:
        lines = [line for line in text.splitlines() if pattern.search(line)]
        chunk["matchedLines"] = len(lines)
        text = "\n".join(lines)
    chunk["next"] = "Pass cursor to run_logs to read only what comes after this."
    if chunk.get("more"):
        chunk["next"] = "More output is waiting: call run_logs again with this cursor."
    return _dump(chunk) + "\n--- output ---\n" + text


# --- run_shell: one shell that stays open, with trimmed output and a hard timeout -------------

# Command output, which the agent and the user read: kept in the workspace.
SHELL_DIR = Path(os.environ.get("ANDCODE_RUN_SHELL_DIR") or "/workspace/.and-code/shell")
# The command files and the saved exported variables, which can hold tokens: outside the workspace
# (so not in a repository or a project backup), readable by this user only, and deleted when the
# server stops.
SHELL_STATE_DIR = Path.home() / ".cache" / "and-code" / "shell"
DEFAULT_SHELL_TIMEOUT_S = 60
MAX_SHELL_TIMEOUT_S = 110
# A command still running when the wait ends carries on in the background as a job, up to this long.
DEFAULT_JOB_MINUTES = 30
MAX_JOB_MINUTES = 240
DEFAULT_JOB_WAIT_S = 30
KEEP_JOBS = 10
DEFAULT_SHELL_CHARS = 6000
MAX_SHELL_CHARS = 50000
HEAD_LINES = 30
TAIL_LINES = 60
MAX_ERROR_LINES = 25
# Lines kept before and after each error line from the part left out, as grep -C 2 does.
ERROR_CONTEXT_LINES = 2
MAX_LINE_CHARS = 400
KEEP_SHELL_LOGS = 30
STOP_GRACE_S = 1.0
# A command's whole output is kept in its log file, but no more than this is read back at once: for
# more, the start and the end are read, with a line saying how much was not.
MAX_SHELL_READ_BYTES = 16 * 1024 * 1024
# Escape sequences: colours and cursor moves (CSI), titles and links (OSC), charset switches.
ANSI = re.compile(r"\x1b\[[0-?]*[ -/]*[@-~]|\x1b\][^\x07\x1b]*(?:\x07|\x1b\\)|\x1b[()][A-Za-z0-9]|\x1b[=>]")
# The words count only on their own: not as part of a path, a file name or a flag (src/errors.ts,
# error.log, --fail-fast), which a listing or a grep prints on lines that report no error.
ERROR_LINE = re.compile(
    r"(?<![/\-])(?<!\w\.)\b(error|errors|fail|failed|failure|failing|fatal|exception|traceback|panic|panicked"
    r"|segmentation fault|cannot|could not|not found|no such file|denied|undefined|unresolved|aborted|killed)\b"
    r"(?![/\-]|\.\w)|^E\s|^\s*FAIL",
    re.IGNORECASE,
)
# Settings that keep a command from stopping to wait for a person or a pager, and from colouring output.
QUIET_ENV = {
    "PAGER": "cat",
    "GIT_PAGER": "cat",
    "MANPAGER": "cat",
    "SYSTEMD_PAGER": "",
    "GIT_TERMINAL_PROMPT": "0",
    "GIT_EDITOR": "true",
    "EDITOR": "true",
    "DEBIAN_FRONTEND": "noninteractive",
    "TERM": "dumb",
    "NO_COLOR": "1",
    "CI": "1",
    "PIP_PROGRESS_BAR": "off",
    "npm_config_progress": "false",
    "npm_config_fund": "false",
    "npm_config_audit": "false",
}


def _quote(value):
    return "'" + str(value).replace("'", "'\"'\"'") + "'"


def _write_private(path, text):
    """Writes a file only this user can read, whatever the umask."""
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as handle:
        handle.write(text)
    os.chmod(path, 0o600)


def _private_dir(path):
    path.mkdir(parents=True, exist_ok=True)
    os.chmod(path, 0o700)
    return path


def clean_lines(text):
    """Lines as a person would see them: no escape codes, a progress bar as its last state, repeats folded."""
    text = ANSI.sub("", text).replace("\r\n", "\n")
    lines = []
    for raw in text.split("\n"):
        parts = [p for p in raw.split("\r") if p.strip()]
        line = (parts[-1] if parts else "").rstrip()
        if len(line) > MAX_LINE_CHARS:
            line = line[:MAX_LINE_CHARS] + f" [... {len(line) - MAX_LINE_CHARS} more characters]"
        lines.append(line)
    while lines and not lines[-1]:
        lines.pop()
    folded = []
    for line in lines:
        if folded and folded[-1][0] == line:
            folded[-1][1] += 1
        else:
            folded.append([line, 1])
    return [line if count == 1 else f"{line}  [same line {count} times]" for line, count in folded]


def _error_excerpt(lines, middle, context):
    """The error lines in `middle` (at most MAX_ERROR_LINES, first and last kept) with `context` lines around each."""
    errors = [i for i in middle if ERROR_LINE.search(lines[i])]
    if len(errors) > MAX_ERROR_LINES:
        first = MAX_ERROR_LINES // 3
        errors_kept = errors[:first] + errors[-(MAX_ERROR_LINES - first) :]
    else:
        errors_kept = errors
    shown = set()
    for i in errors_kept:
        shown.update(range(max(middle.start, i - context), min(middle.stop, i + context + 1)))
    parts, previous = [], None
    for i in sorted(shown):
        if previous is not None and i > previous + 1:
            parts.append("--")
        parts.append(lines[i])
        previous = i
    return errors, errors_kept, len(shown), parts


def trim_output(text, max_chars, full_log=None):
    """The start, the end and the error lines between them (with a little context), within max_chars."""
    lines = clean_lines(text)
    total = len(lines)
    body = "\n".join(lines)
    if len(body) <= max_chars and total <= HEAD_LINES + TAIL_LINES + MAX_ERROR_LINES:
        return body, None
    head_n, tail_n, context = HEAD_LINES, TAIL_LINES, ERROR_CONTEXT_LINES
    while True:
        head_n = min(head_n, total)
        tail_n = min(tail_n, total - head_n)
        middle = range(head_n, total - tail_n)
        errors, kept_errors, shown_count, excerpt = _error_excerpt(lines, middle, context)
        omitted = len(middle) - shown_count
        where = f"; all of it is in {full_log}" if full_log else ""
        marker = f"[... {omitted} of {total} lines left out{where} ...]"
        parts = lines[:head_n]
        if excerpt:
            parts += ["[... error lines from the part left out, with the lines around them ...]"]
            parts += excerpt
        parts += [marker] + lines[total - tail_n :]
        out = "\n".join(parts)
        if len(out) <= max_chars:
            break
        if head_n <= 3 and tail_n <= 6:
            if context:
                context = 0
                continue
            break
        head_n, tail_n = max(3, head_n * 2 // 3), max(6, tail_n * 2 // 3)
    if len(out) > max_chars:
        out = out[: max_chars // 3] + f"\n{marker}\n" + out[-(max_chars * 2 // 3) :]
    note = {
        "lines": total,
        "shownFirst": head_n,
        "shownLast": tail_n,
        "errorLinesShown": len(kept_errors),
        "errorLinesInGap": len(errors),
        "contextLines": context,
    }
    return out, note


def _await_marker(proc, token, timeout, buffer=b""):
    """Wait for a command's end marker: ("done", (code, folder), buffer), ("timeout", None, buffer) or ("died", None, buffer)."""
    fd = proc.stdout.fileno()
    deadline = time.monotonic() + timeout
    mark = token.encode()
    while True:
        at = buffer.find(mark)
        if at >= 0:
            end = buffer.find(b"\n", at)
            if end >= 0:
                fields = buffer[at + len(mark) : end].decode(errors="replace").strip().split(" ", 1)
                code = int(fields[0]) if fields and fields[0].lstrip("-").isdigit() else None
                folder = fields[1] if len(fields) > 1 else None
                return "done", (code, folder), buffer[end + 1 :]
        left = deadline - time.monotonic()
        if left <= 0:
            return "timeout", None, buffer
        ready, _, _ = select.select([fd], [], [], min(left, 0.5))
        if not ready:
            if proc.poll() is not None:
                return "died", None, buffer
            continue
        chunk = os.read(fd, 65536)
        if not chunk:
            return "died", None, buffer
        buffer += chunk


def _kill_group(proc):
    """Stops a shell and everything it started, politely first."""
    for sig in (signal.SIGTERM, signal.SIGKILL):
        try:
            os.killpg(proc.pid, sig)
        except (ProcessLookupError, PermissionError):
            break
        try:
            proc.wait(timeout=STOP_GRACE_S)
            break
        except subprocess.TimeoutExpired:
            continue


def _close_streams(proc):
    for stream in (proc.stdin, proc.stdout):
        try:
            stream.close()
        except OSError:
            pass


class ShellJob:
    """A command still running when run_shell stopped waiting. Its shell keeps running it, apart from the
    shell later commands use, until it ends, is cancelled or reaches its time limit."""

    def __init__(self, job_id, proc, token, log, script, env_file, command, began, limit_s, buffer):
        self.id = job_id
        self.proc = proc
        self.token = token
        self.log = log
        self.files = (script, env_file)
        self.command = command
        self.began = began
        self.limit_s = limit_s
        self.state = "running"
        self.code = None
        self.ended = None
        self._buffer = buffer
        self._cancelling = False
        self._lock = threading.Lock()
        self._done = threading.Event()
        self._thread = threading.Thread(target=self._watch, daemon=True)

    def start(self):
        self._thread.start()

    def running(self):
        return not self._done.is_set()

    def _finish(self, state, code):
        with self._lock:
            if self._done.is_set():
                return
            self.state, self.code, self.ended = state, code, time.monotonic()
            self._done.set()
        for path in self.files:
            try:
                path.unlink()
            except OSError:
                pass

    def _watch(self):
        left = self.limit_s - (time.monotonic() - self.began)
        status, ended, _ = _await_marker(self.proc, self.token, max(0.0, left), self._buffer)
        if self._cancelling or not self.running():
            return
        if status == "done":
            _close_streams(self.proc)
            try:
                self.proc.wait(timeout=STOP_GRACE_S)
            except subprocess.TimeoutExpired:
                pass
            self._finish("done", ended[0])
        elif status == "timeout":
            _kill_group(self.proc)
            _close_streams(self.proc)
            self._finish("timedOut", None)
        else:
            code = self.proc.poll()
            _close_streams(self.proc)
            self._finish("ended", code)

    def cancel(self):
        if self.running():
            self._cancelling = True
            _kill_group(self.proc)
            _close_streams(self.proc)
            self._finish("cancelled", None)

    def wait(self, seconds):
        self._done.wait(seconds)

    def summary(self):
        now = self.ended if self.ended is not None else time.monotonic()
        result = {"job": self.id, "state": self.state, "seconds": round(now - self.began, 1)}
        if not self.running():
            result["exitCode"] = self.code
        return result


def _read_log(log):
    """(the command's output, how many bytes of it were not read). Past MAX_SHELL_READ_BYTES only the start
    and the end are read, with a line in between; the file keeps all of it."""
    size = log.stat().st_size
    if size <= MAX_SHELL_READ_BYTES:
        return log.read_bytes().decode(errors="replace"), 0
    first = MAX_SHELL_READ_BYTES // 4
    last = MAX_SHELL_READ_BYTES - first
    with log.open("rb") as handle:
        head = handle.read(first)
        handle.seek(-last, os.SEEK_END)
        tail = handle.read(last)
    middle = size - first - last
    note = f"\n\n[... {middle} bytes of output not read; the log file has them ...]\n\n"
    return head.decode(errors="replace") + note + tail.decode(errors="replace"), middle


class Shell:
    """One bash for the life of this server: cd and exported variables carry over between commands.

    Each command is written to a file and sourced, so its own syntax errors or `return` don't break the
    shell, with stdin from /dev/null so nothing waits for input, and its output going to a log file
    rather than a pipe. After it, the shell restores its options (set -e, set -u, pipefail and the
    rest) and traps, prints a marker with the exit status and folder and saves its exported variables,
    so a shell that has to be replaced (`exit`, a command moved to the background) comes back in the
    same folder with the same variables. The command files and saved variables live in a private
    folder outside the workspace and are deleted when the server stops.
    """

    def __init__(self, directory=None, state_directory=None):
        self.dir = Path(directory) if directory else SHELL_DIR
        if state_directory:
            self.state = Path(state_directory)
        else:
            self.state = SHELL_STATE_DIR if directory is None else self.dir / "private"
        self.proc = None
        self.cwd = None
        self.count = 0
        # Not the PID alone: a later server that gets the same PID must not pick up this one's files.
        self.tag = f"{os.getpid()}-{uuid.uuid4().hex[:8]}"
        self.env_file = self.state / f"{self.tag}.env"
        self.jobs = {}
        self.job_count = 0
        # One command at a time per shell; another chat's shell runs at the same time.
        self.lock = threading.Lock()
        self.cancelled = False
        self.used = time.monotonic()

    def _spawn(self):
        self.dir.mkdir(parents=True, exist_ok=True)
        _private_dir(self.state)
        self._drop_stale_state()
        restored = self.env_file.exists()
        bash = shutil.which("bash")
        argv = [bash, "--noprofile", "--norc"] if bash else ["/bin/sh"]
        cwd = self.cwd if self.cwd and os.path.isdir(self.cwd) else os.getcwd()
        self.proc = subprocess.Popen(
            argv,
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            cwd=cwd,
            env=dict(os.environ, **QUIET_ENV),
            start_new_session=True,
        )
        self.cwd = cwd
        if restored:
            self._send(f". {_quote(self.env_file)} >/dev/null 2>&1\n")
        # The options and traps every command starts with, put back after each one.
        options = "__andcode_opts=\"$(set +o)\""
        if bash:
            options += "; __andcode_opts=\"$__andcode_opts\n$(shopt -p)\""
        self._send(options + "\n")
        return restored

    def _drop_stale_state(self):
        """Removes saved variables and command files left by servers that are no longer running."""
        for path in self.state.iterdir():
            owner = path.name.split("-", 1)[0].split(".", 1)[0]
            if not owner.isdigit() or owner == str(os.getpid()):
                continue
            try:
                os.kill(int(owner), 0)
                continue
            except ProcessLookupError:
                pass
            except OSError:
                continue
            try:
                path.unlink()
            except OSError:
                pass

    def _send(self, text):
        self.proc.stdin.write(text.encode())
        self.proc.stdin.flush()

    def alive(self):
        return self.proc is not None and self.proc.poll() is None

    def stop(self):
        if self.proc is None:
            return
        _kill_group(self.proc)
        _close_streams(self.proc)
        self.proc = None

    def forget(self):
        """A fresh shell: stop this one and drop the saved folder and variables (background jobs go on)."""
        self.stop()
        self.cwd = None
        self.env_file.unlink(missing_ok=True)

    def close(self):
        """The server is stopping: end the shell and every background job, and delete the private files."""
        self.stop()
        for job in list(self.jobs.values()):
            job.cancel()
        if self.state.is_dir():
            for path in self.state.glob(f"{self.tag}[-.]*"):
                path.unlink(missing_ok=True)

    def _prune(self):
        """Keeps the newest logs and the last finished jobs. Other servers prune the same folder, so a log
        may vanish between being listed and being looked at: that is no failure of the command just run."""
        logs = []
        for path in self.dir.glob("*.log"):
            try:
                logs.append((path.stat().st_mtime, path))
            except OSError:
                continue
        # Every chat's shell writes to this folder, so a log is kept while any of them still runs its job.
        running = {job.log for shell in all_shells() for job in list(shell.jobs.values()) if job.running()}
        for _, old in sorted(logs)[:-KEEP_SHELL_LOGS]:
            if old not in running:
                old.unlink(missing_ok=True)
        finished = [job.id for job in self.jobs.values() if not job.running()]
        for job_id in finished[: max(0, len(self.jobs) - KEEP_JOBS)]:
            del self.jobs[job_id]

    def interrupt(self):
        """The client cancelled the command running now: stop it and everything it started."""
        proc = self.proc
        if proc is not None and proc.poll() is None:
            self.cancelled = True
            _kill_group(proc)

    def run(self, command, timeout, cwd=None, background=True, limit_s=DEFAULT_JOB_MINUTES * 60):
        notes = []
        self.cancelled = False
        if not self.alive():
            if self.proc is not None or self.count:
                self.stop()
                restored = self._spawn()
                notes.append(f"Started a new shell in {self.cwd}" + (" with the earlier exported variables." if restored else "."))
            else:
                self._spawn()
        self.count += 1
        name = f"{self.tag}-{self.count}"
        log = self.dir / f"{name}.log"
        script, env_out = self.state / f"{name}.sh", self.state / f"{name}.env"
        prefix = ""
        if cwd:
            # cwd is for this command only: the shell goes back afterwards, unless the command cd'd on.
            prefix = f"cd -- {_quote(cwd)} || return 1\n__andcode_back=$OLDPWD; __andcode_into=$PWD\n"
        ran_file = self.state / f"{name}.ran"
        if cwd:
            # Where the cd landed, written only when it worked: the shell's own answer, symlinks and all.
            prefix += f"printf '%s' \"$PWD\" >{_quote(ran_file)}\n"
        _write_private(script, prefix + command + "\n")
        token = uuid.uuid4().hex
        self._send(
            "__andcode_back=; __andcode_into=;"
            f" . {_quote(script)} </dev/null >{_quote(log)} 2>&1; __andcode_rc=$?;"
            ' eval "$__andcode_opts" 2>/dev/null; trap - ERR DEBUG RETURN 2>/dev/null;'
            ' if [ -n "$__andcode_back" ] && [ "$PWD" = "$__andcode_into" ]; then cd -- "$__andcode_back"; fi;'
            f" (umask 077; export -p >{_quote(env_out)}) 2>/dev/null;"
            f" printf '\\n{token} %s %s\\n' \"$__andcode_rc\" \"$PWD\"\n"
        )
        began = time.monotonic()
        status, ended, rest = _await_marker(self.proc, token, timeout)
        seconds = round(time.monotonic() - began, 1)
        result = {"seconds": seconds}
        job = None
        if status == "done":
            code, folder = ended
            self.cwd = folder or self.cwd
            if env_out.exists():
                os.replace(env_out, self.env_file)
            script.unlink(missing_ok=True)
            result.update(exitCode=code, cwd=self.cwd)
        elif status == "timeout" and background:
            self.job_count += 1
            job = ShellJob(f"s{self.job_count}", self.proc, token, log, script, env_out, command, began, limit_s, rest)
            self.jobs[job.id] = job
            self.proc = None
            job.start()
            result.update(exitCode=None, running=True, job=job.id, cwd=self.cwd)
            notes.append(
                f"Still running after {timeout} s, so it carries on in the background as job {job.id} (stopped after"
                f" {round(limit_s / 60)} min). Call run_shell_job with job \"{job.id}\" to wait for it or read its"
                f" output. The next command runs in a new shell in {self.cwd}. Use run_start for servers and anything"
                " meant to keep running."
            )
        elif status == "timeout":
            self.stop()
            script.unlink(missing_ok=True)
            env_out.unlink(missing_ok=True)
            result.update(exitCode=None, timedOut=True, cwd=self.cwd)
            notes.append(
                f"Still running after {timeout} s, so it was stopped with everything it started. The next command"
                f" starts a new shell in {self.cwd} with the exported variables from before this one."
            )
        else:
            try:
                code = self.proc.wait(timeout=STOP_GRACE_S)
            except subprocess.TimeoutExpired:
                code = None
            self.stop()
            script.unlink(missing_ok=True)
            env_out.unlink(missing_ok=True)
            result.update(exitCode=code, cwd=self.cwd)
            if self.cancelled:
                result["cancelled"] = True
                notes.append(f"Cancelled, with everything it started. The next command starts a new shell in {self.cwd}.")
            else:
                notes.append(f"The command ended the shell (exit or exec). The next command starts a new one in {self.cwd}.")
        try:
            output, unread = _read_log(log)
        except OSError:
            output, unread = "", 0
        if unread:
            result["unreadBytes"] = unread
        try:
            ran_in = ran_file.read_text() if cwd else ""
        except OSError:
            ran_in = ""  # The cd failed, so the command never ran: its output says why.
        ran_file.unlink(missing_ok=True)
        if ran_in and os.path.realpath(ran_in) != os.path.realpath(result.get("cwd") or ran_in):
            # cwd covers this one command, so the shell's folder in "cwd" is not where it ran: say both.
            result["ranIn"] = ran_in
            notes.append(
                f"Started in {ran_in}; the shell is now in {result.get('cwd')}. cwd is for one command: pass it"
                " again, or cd inside a command to move the shell."
            )
        self._prune()
        return result, output, log, notes


SHELL = Shell()
# OpenCode and Codex run one server for all their chats. Each chat they name gets its own shell, so its
# folder, exported variables and background jobs are not another chat's. Calls that name no chat, and
# the chat this process was started for, use SHELL.
_SHELLS = {}
_SHELLS_LOCK = threading.Lock()
# The tools/call each thread is answering, so a cancellation can find the shell running it.
_CALL = threading.local()
_RUNNING = {}


# Bash processes kept running for chats at once. Each is a real process under PRoot, and Android 12 and
# later stop child processes of all apps past 32 together, so a server that serves many chats ends the
# shells used longest ago. Their folder and exported variables are saved, so the chat's next command
# starts a new shell where the last one was; background jobs are processes of their own and go on.
MAX_LIVE_SHELLS = 4


def chat_shell():
    """The shell of the chat the current call comes from."""
    chat = andcode_bridge.current_chat()
    if not chat or chat == andcode_bridge._clean_chat(os.environ.get(andcode_bridge.SESSION_ENV)):
        shell = SHELL
    else:
        with _SHELLS_LOCK:
            shell = _SHELLS.get(chat)
            if shell is None:
                shell = _SHELLS[chat] = Shell(SHELL.dir, SHELL.state)
    shell.used = time.monotonic()
    _end_idle_shells(shell)
    return shell


def _end_idle_shells(keep):
    """Stops the bash of the shells used longest ago, past MAX_LIVE_SHELLS, but never one running a command."""
    live = [shell for shell in all_shells() if shell is not keep and shell.alive()]
    live.sort(key=lambda shell: shell.used, reverse=True)
    for shell in live[MAX_LIVE_SHELLS - 1 :]:
        if shell.lock.acquire(blocking=False):
            try:
                shell.stop()
            finally:
                shell.lock.release()


def all_shells():
    with _SHELLS_LOCK:
        return [SHELL, *_SHELLS.values()]


def tool_shell(args):
    command = args.get("command")
    if not isinstance(command, str) or not command.strip():
        raise ToolError("command is required")
    timeout = _bounded(args, "timeout_s", DEFAULT_SHELL_TIMEOUT_S, 1, MAX_SHELL_TIMEOUT_S)
    max_chars = _bounded(args, "max_chars", DEFAULT_SHELL_CHARS, 500, MAX_SHELL_CHARS)
    on_timeout = str(args.get("on_timeout") or "background")
    if on_timeout not in ("background", "stop"):
        raise ToolError("on_timeout must be background or stop")
    minutes = _bounded(args, "max_minutes", DEFAULT_JOB_MINUTES, 1, MAX_JOB_MINUTES)
    cwd = args.get("cwd") or None
    shell = chat_shell()
    request_id = getattr(_CALL, "id", None)
    with shell.lock:
        if _was_cancelled(request_id):
            # Cancelled while it waited for this chat's earlier command: it never runs.
            raise ToolError("cancelled before it started")
        if request_id is not None:
            _RUNNING[request_id] = shell
        try:
            if args.get("fresh"):
                shell.forget()
            result, output, log, notes = shell.run(
                command, timeout, cwd, background=on_timeout == "background", limit_s=minutes * 60
            )
        finally:
            _RUNNING.pop(request_id, None)
    text, trimmed = trim_output(output, max_chars, full_log=str(log))
    if trimmed:
        result["trimmed"] = trimmed
        result["fullOutput"] = str(log)
    if notes:
        result["note"] = " ".join(notes)
    return _dump(result) + "\n--- output ---\n" + text


def tool_shell_job(args):
    job_id = str(args.get("job") or "").strip()
    shell = chat_shell()
    if not job_id:
        jobs = list(shell.jobs.values())
        if not jobs:
            return "No background commands in this session."
        rows = [_dump(dict(job.summary(), command=job.command[:200])) for job in jobs]
        return "\n".join(rows)
    job = shell.jobs.get(job_id)
    if job is None:
        raise ToolError(f"no background command {job_id} in this session (the run server may have restarted)")
    max_chars = _bounded(args, "max_chars", DEFAULT_SHELL_CHARS, 500, MAX_SHELL_CHARS)
    if args.get("cancel") is True:
        job.cancel()
    else:
        job.wait(_bounded(args, "wait_s", DEFAULT_JOB_WAIT_S, 0, MAX_WAIT_S))
    result = job.summary()
    try:
        output, _ = _read_log(job.log)
    except OSError:
        output = ""
    text, trimmed = trim_output(output, max_chars, full_log=str(job.log))
    if trimmed:
        result["trimmed"] = trimmed
    result["fullOutput"] = str(job.log)
    if job.running():
        result["note"] = f"Still running. Call run_shell_job again with job \"{job.id}\" to keep waiting, or cancel: true to stop it."
    return _dump(result) + "\n--- output ---\n" + text


# ----------------------------------------------------------------------------- run_environment

# Commands an agent reaches for, with the flag that prints a version. Run only when asked (tools: true):
# under PRoot each start costs tens of milliseconds, and the check is there to catch a program that is
# installed but can't start, such as a JVM refused by the device's W^X rule.
TOOLCHAIN = (
    ("python3", "--version"),
    ("node", "--version"),
    ("npm", "--version"),
    ("java", "-version"),
    ("gcc", "--version"),
    ("clang", "--version"),
    ("make", "--version"),
    ("go", "version"),
    ("rustc", "--version"),
    ("git", "--version"),
    ("rg", "--version"),
    ("ctags", "--version"),
    ("ast-grep", "--version"),
)
TOOL_CHECK_TIMEOUT_S = 15
# The files server's ast-grep config, which declares nothing (see _tool_check_folder).
AST_GREP_CONFIG = "ruleDirs: []\n"
# Android 12 and later stop child processes of all apps together past 32 ("phantom processes").
PHANTOM_LIMIT = 32
# Room a parallel compile or test worker needs, for the suggested job count.
MB_PER_JOB = 700


def _meminfo():
    info = {}
    try:
        with open("/proc/meminfo", encoding="ascii", errors="replace") as handle:
            for line in handle:
                key, _, rest = line.partition(":")
                fields = rest.split()
                if fields and fields[0].isdigit():
                    info[key] = int(fields[0]) // 1024  # MB
    except OSError:
        pass
    return info


def _tracer():
    """The name of the program tracing this one (proot, a debugger), or None."""
    try:
        with open("/proc/self/status", encoding="ascii", errors="replace") as handle:
            for line in handle:
                if line.startswith("TracerPid:"):
                    pid = line.split()[1]
                    break
            else:
                return None
    except OSError:
        return None
    if pid == "0":
        return None
    # The program's own file name: the kernel cuts comm to 15 characters, and the app starts PRoot as
    # libopencode_android_proot.so, which comm shows as "libopencode_and".
    try:
        with open(f"/proc/{pid}/cmdline", "rb") as handle:
            argv0 = handle.read().split(b"\0", 1)[0].decode("utf-8", "replace")
        if argv0:
            return os.path.basename(argv0)
    except OSError:
        pass
    try:
        with open(f"/proc/{pid}/comm", encoding="utf-8", errors="replace") as handle:
            return handle.read().strip() or "unknown"
    except OSError:
        return "unknown"


def _is_proot(tracer):
    return bool(tracer) and "proot" in tracer.lower()


def _free_mb(path):
    try:
        stat = os.statvfs(path)
    except OSError:
        return None
    return {"freeMb": stat.f_bavail * stat.f_frsize // (1024 * 1024), "totalMb": stat.f_blocks * stat.f_frsize // (1024 * 1024)}


def _process_count():
    try:
        return sum(1 for name in os.listdir("/proc") if name.isdigit())
    except OSError:
        return None


def _tool_check_folder():
    """
    Where the version checks run: never the project, whose files some programs act on before they print
    a version (ast-grep up to 0.38 loads the native library a project's sgconfig.yml names, `go` fetches
    the toolchain its go.mod asks for, rustup's `rustc` follows rust-toolchain.toml). It is the files
    server's ast-grep folder, holding the same config that declares nothing, so ast-grep's search for a
    config stops there.
    """
    folder = Path("~/.cache/andcode/ast-grep").expanduser()
    try:
        folder.mkdir(parents=True, exist_ok=True)
        config = folder / "sgconfig.yml"
        try:
            current = config.read_text(encoding="utf-8")
        except OSError:
            current = None
        if current != AST_GREP_CONFIG:
            partial = folder / f".sgconfig.{os.getpid()}.{threading.get_ident()}.tmp"
            partial.write_text(AST_GREP_CONFIG, encoding="utf-8")
            os.replace(partial, config)
    except OSError:
        return "/"
    return str(folder)


def _toolchain():
    """{program: its version line, or why it can't start} for each one installed, checked side by side."""
    import concurrent.futures

    installed = [(name, flag, shutil.which(name)) for name, flag in TOOLCHAIN]
    installed = [(name, flag, path) for name, flag, path in installed if path]
    folder = _tool_check_folder()
    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
        answers = list(pool.map(lambda item: _version_of(*item, folder), installed))
    return {name: answer for (name, _, _), answer in zip(installed, answers)}


def _version_of(name, flag, path, folder):
    """Its version line, or why it can't start, asked in [folder]."""
    try:
        proc = subprocess.run(
            [path, flag],
            capture_output=True,
            text=True,
            errors="replace",
            timeout=TOOL_CHECK_TIMEOUT_S,
            stdin=subprocess.DEVNULL,
            cwd=folder,
        )
    except subprocess.TimeoutExpired:
        return f"did not answer {flag} within {TOOL_CHECK_TIMEOUT_S} s"
    except OSError as error:
        return f"can't start: {error.strerror or error}"
    # The JVM names JAVA_TOOL_OPTIONS before its version.
    text = [line for line in (proc.stdout.strip() or proc.stderr.strip()).splitlines() if not line.startswith("Picked up ")]
    first = text[0][:120] if text else ""
    return first if proc.returncode == 0 else f"can't start (exit {proc.returncode}): {' '.join(text[-2:])[:200]}"


def tool_environment(args):
    memory = _meminfo()
    cpus = len(os.sched_getaffinity(0)) if hasattr(os, "sched_getaffinity") else (os.cpu_count() or 1)
    available = memory.get("MemAvailable")
    tracer = _tracer()
    result = {
        "arch": os.uname().machine,
        "kernel": os.uname().release,
        "cpus": cpus,
        "memoryMb": {"total": memory.get("MemTotal"), "available": available, "swapFree": memory.get("SwapFree")},
        "underProot": _is_proot(tracer),
    }
    if tracer and not _is_proot(tracer):
        result["tracedBy"] = tracer
    try:
        result["load1m"] = round(os.getloadavg()[0], 2)
    except OSError:
        pass
    disks = {}
    for label, path in (("workspace", "/workspace"), ("tmp", tempfile.gettempdir()), ("home", str(Path.home()))):
        if os.path.isdir(path):
            disks[label] = dict(path=path, **(_free_mb(path) or {}))
    result["disk"] = disks
    processes = _process_count()
    if processes is not None:
        result["processes"] = processes
    jobs = max(1, min(cpus, available // MB_PER_JOB)) if available else cpus
    result["suggestedJobs"] = jobs
    notes = []
    if available is not None and available < 1500:
        notes.append(f"Only {available} MB of memory is free: build and test with -j{jobs} or fewer, and stop servers you no longer need.")
    if result["underProot"]:
        notes.append(
            "Running under PRoot: every system call is relayed, so many small file operations and process starts are slow."
            " Prefer one batched command or the files_* tools over loops of small shell commands."
        )
    if processes is not None and processes >= PHANTOM_LIMIT - 8:
        notes.append(
            f"{processes} processes are running. Android 12+ may stop child processes past {PHANTOM_LIMIT} across all apps"
            " (\"signal 9\"), so stop what you no longer need."
        )
    for label, disk in disks.items():
        if disk.get("freeMb") is not None and disk["freeMb"] < 1024:
            notes.append(f"{label} ({disk['path']}) has only {disk['freeMb']} MB free.")
    if args.get("tools") is True:
        result["toolchain"] = _toolchain()
        broken = [name for name, line in result["toolchain"].items() if line.startswith(("can't start", "did not answer"))]
        if broken:
            notes.append(f"Installed but not working: {', '.join(broken)}.")
    if notes:
        result["note"] = " ".join(notes)
    return result


PROCESS_NOTE = (
    " The app keeps it running after your turn, keeps the phone awake and shows it to the user;"
    " a shell background job dies when the phone sleeps."
)

WAIT_PROPERTIES = {
    "wait_for": {
        "type": "string",
        "enum": ["auto", "none", "port", "http", "log"],
        "description": (
            "When to return. port: the port accepts connections. http: GET http_path answers below 500. log: the"
            " output matches log_pattern. none: at once. auto (default): log with log_pattern, http with http_path,"
            " port with a port, else after a few seconds still running. Returns early, ready false, if it crashes."
        ),
    },
    "http_path": {"type": "string", "description": "Path for the http check, e.g. /health (default /)."},
    "log_pattern": {"type": "string", "description": "Python regular expression a ready process prints, e.g. 'ready in|Listening'."},
    "timeout_s": {"type": "integer", "description": f"Longest wait, 1-{MAX_WAIT_S} (default {DEFAULT_READY_TIMEOUT_S}). On timeout it keeps running."},
}

# Codex asks before an MCP call unless the tool is read-only, and its side questions get none of these.
READ_ONLY = {"readOnlyHint": True, "destructiveHint": False, "idempotentHint": True, "openWorldHint": False}
STARTS = {"readOnlyHint": False, "destructiveHint": False, "idempotentHint": False, "openWorldHint": False}
STOPS = {"readOnlyHint": False, "destructiveHint": True, "idempotentHint": False, "openWorldHint": False}

TOOLS = [
    {
        "name": "run_start",
        "description": (
            "Use instead of the shell (nohup, &, tmux) or `andcode-run start` for dev servers, watchers and anything"
            " meant to keep running. Waits until it is ready by default, and returns port, URL, readiness, recent"
            " output and a logCursor for run_logs." + PROCESS_NOTE
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "name": {"type": "string", "description": "Short name to refer to it by, e.g. web or api (letters, digits, . _ -)."},
                "command": {"type": "string", "description": "Shell command line, run with sh -lc, e.g. 'npm run dev -- --host 127.0.0.1 --port $PORT'."},
                "cwd": {"type": "string", "description": "Working directory (default /workspace)."},
                "port": {
                    "type": "integer",
                    "description": (
                        "Port it listens on, passed as $PORT. 0 picks a free one. Leave out to read it from the first local URL it"
                        " prints, or from the command when that names one (--port 5173, python3 -m http.server 8000)."
                    ),
                },
                "restart": {"type": "string", "enum": ["never", "on_crash", "always"], "description": "Default on_crash (up to 5 times in a row)."},
                "max_minutes": {"type": "integer", "description": "Stop it after this long; 0 for no limit (default 240)."},
                **WAIT_PROPERTIES,
            },
            "required": ["name", "command"],
        },
        "annotations": {"title": "Start a kept process", **STARTS},
    },
    {
        "name": "run_logs",
        "description": (
            "Use instead of `andcode-run logs` or re-reading a log file: with a cursor (from run_start, run_restart or"
            " the last run_logs) it returns only new output, and filter keeps only matching lines. Without one, the"
            " last max_bytes. Includes status and exit code."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "name": {"type": "string", "description": "The kept process's name."},
                "cursor": {"type": "string", "description": "Read only output after this. A cursor from before a restart reads the new start's output from its beginning (reset true)."},
                "max_bytes": {"type": "integer", "description": f"Most output to return, 200-{MAX_LOG_BYTES} (default {DEFAULT_LOG_BYTES}); more true when there is more after it."},
                "filter": {"type": "string", "description": "Python regular expression: return only matching lines (the cursor still moves past the rest), e.g. 'error|warn'."},
                "wait_s": {"type": "integer", "description": f"With a cursor and nothing new yet, wait up to this many seconds (0-{MAX_WAIT_S}) for new output."},
            },
            "required": ["name"],
        },
        "annotations": {"title": "Read process output", **READ_ONLY},
    },
    {
        "name": "run_environment",
        "description": "Use instead of uname, nproc, free, df, ps | wc and --version checks in the shell: this machine's CPU "
        "architecture, cores, free memory and disk, whether it runs under PRoot, how many processes run, a safe parallel job "
        "count (-j), and warnings that matter here (little memory, Android's limit on child processes). tools: true also "
        "checks which compilers, runtimes and search tools are installed and actually start.",
        "inputSchema": {
            "type": "object",
            "properties": {"tools": {"type": "boolean", "description": "Also check the toolchain (slower: starts each program once)."}},
        },
        "annotations": {"title": "Machine and toolchain", **READ_ONLY},
    },
    {
        "name": "run_list",
        "description": "Use instead of ps or `andcode-run list`: every kept process with status, port (portSource given or detected), URL, uptime, restarts and exit code.",
        "inputSchema": {"type": "object", "properties": {}},
        "annotations": {"title": "List kept processes", **READ_ONLY},
    },
    {
        "name": "run_stop",
        "description": "Use instead of kill or `andcode-run stop`: stops a kept process and everything it started.",
        "inputSchema": {"type": "object", "properties": {"name": {"type": "string", "description": "The kept process's name."}}, "required": ["name"]},
        "annotations": {"title": "Stop a kept process", **STOPS},
    },
    {
        "name": "run_restart",
        "description": "Use instead of stop then start (for example after changing config): restarts with the same settings, waits as run_start does, returns a new logCursor.",
        "inputSchema": {
            "type": "object",
            "properties": {"name": {"type": "string", "description": "The kept process's name."}, **WAIT_PROPERTIES},
            "required": ["name"],
        },
        "annotations": {"title": "Restart a kept process", **STOPS},
    },
    {
        "name": "run_shell",
        "description": (
            "Use instead of the built-in shell when output may be long (builds, tests, installs, git log): you get"
            " the start, the end and the error lines with the lines around them, and the full output is saved to a"
            " file. The shell stays open, so cd and exported variables carry over. A command still running after"
            " timeout_s carries on in the background as a job for run_shell_job; use run_start for servers."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "command": {"type": "string", "description": "Shell command line. Runs with no input; pagers and prompts are turned off."},
                "cwd": {"type": "string", "description": "Run this command in this folder; later commands go back to the shell's folder (a cd inside the command still carries over)."},
                "timeout_s": {"type": "integer", "description": f"How long to wait, 1-{MAX_SHELL_TIMEOUT_S} (default {DEFAULT_SHELL_TIMEOUT_S})."},
                "on_timeout": {"type": "string", "enum": ["background", "stop"], "description": "background (default): keep it running as a job. stop: stop it and everything it started."},
                "max_minutes": {"type": "integer", "description": f"Stop a background job after this long, 1-{MAX_JOB_MINUTES} (default {DEFAULT_JOB_MINUTES})."},
                "max_chars": {"type": "integer", "description": f"Most output to return, 500-{MAX_SHELL_CHARS} (default {DEFAULT_SHELL_CHARS})."},
                "fresh": {"type": "boolean", "description": "Start a new shell first, dropping the folder and variables from earlier commands."},
            },
            "required": ["command"],
        },
        "annotations": {"title": "Run a shell command", **STOPS},
    },
    {
        "name": "run_shell_job",
        "description": (
            "Waits for a run_shell command that moved to the background and returns its exit code and trimmed"
            " output (as run_shell does), or stops it with cancel. Without job, lists them."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "job": {"type": "string", "description": "The job from run_shell, e.g. s1."},
                "wait_s": {"type": "integer", "description": f"Wait up to this long for it to end, 0-{MAX_WAIT_S} (default {DEFAULT_JOB_WAIT_S})."},
                "cancel": {"type": "boolean", "description": "Stop it and everything it started."},
                "max_chars": {"type": "integer", "description": f"Most output to return, 500-{MAX_SHELL_CHARS} (default {DEFAULT_SHELL_CHARS})."},
            },
        },
        "annotations": {"title": "Wait for or stop a shell job", **STOPS},
    },
]

# Claude Code defers MCP tools behind its tool search by default while its own Read, Edit and Bash stay
# loaded, so a deferred tool is one the model has to go looking for. These few load upfront there too
# (about 4k tokens across the built-in servers); every other tool stays findable through the search.
ALWAYS_LOAD = {"run_shell"}
for _tool in TOOLS:
    if _tool["name"] in ALWAYS_LOAD:
        _tool["_meta"] = {"anthropic/alwaysLoad": True}

HANDLERS = {
    "run_shell": tool_shell,
    "run_shell_job": tool_shell_job,
    "run_start": tool_start,
    "run_logs": tool_logs,
    "run_list": tool_list,
    "run_environment": tool_environment,
    "run_stop": tool_stop,
    "run_restart": tool_restart,
}


def handle(name, args):
    """The text reply for one tool call, and whether it is an error."""
    handler = HANDLERS.get(name)
    if handler is None:
        return f"unknown tool: {name}", True
    try:
        result = handler(args or {})
        return (result if isinstance(result, str) else _dump(result)), False
    except ToolError as error:
        return str(error), True
    except Exception as error:  # noqa: BLE001 - report any failure to the agent
        return f"{type(error).__name__}: {error}", True


def serve(stdin, stdout):
    """Answers the JSON-RPC calls that come on [stdin] until it ends."""
    for line in stdin:
        line = line.strip()
        if not line:
            continue
        try:
            msg = json.loads(line)
        except json.JSONDecodeError:
            print("and-code-run: skipped a line that is not JSON", file=sys.stderr, flush=True)
            continue
        if not isinstance(msg, dict):
            # A batch or a bare value. MCP sends one object per line, and an answer to these has no id
            # a client could match, so it is logged and the server keeps serving.
            print("and-code-run: skipped a line that is not one JSON-RPC object", file=sys.stderr, flush=True)
            continue
        if msg.get("params") is None:
            msg["params"] = {}
        params = msg["params"]
        if not isinstance(params, dict) or not isinstance(params.get("arguments") or {}, dict):
            # Positional params, or arguments that are not an object: refused, not a crash that ends the server.
            if msg.get("id") is not None:
                respond(stdout, {"jsonrpc": "2.0", "id": msg["id"], "error": {"code": -32602, "message": "invalid params: params and arguments must be JSON objects"}})
            continue
        method = msg.get("method")
        mid = msg.get("id")
        if method == "initialize":
            respond(
                stdout,
                {
                    "jsonrpc": "2.0",
                    "id": mid,
                    "result": {
                        "protocolVersion": msg.get("params", {}).get("protocolVersion", "2024-11-05"),
                        "capabilities": {"tools": {}},
                        "serverInfo": {"name": "and-code-run", "version": "1.0.0"},
                    },
                },
            )
        elif method in ("notifications/initialized", "initialized"):
            continue
        elif method == "ping":
            respond(stdout, {"jsonrpc": "2.0", "id": mid, "result": {}})
        elif method == "tools/list":
            respond(stdout, {"jsonrpc": "2.0", "id": mid, "result": {"tools": TOOLS}})
        elif method == "tools/call":
            # Each call on its own thread: a long run_shell or a start waiting for its port no longer
            # holds up a run_shell_job, a run_stop or another chat's command behind it.
            call = threading.Thread(target=_answer_call, args=(stdout, mid, msg.get("params", {})), daemon=True)
            with _CALLS_LOCK:
                _CALLS[call] = mid
            call.start()
        elif method == "notifications/cancelled":
            cancel(msg.get("params", {}).get("requestId"))
        elif mid is not None:
            respond(stdout, {"jsonrpc": "2.0", "id": mid, "error": {"code": -32601, "message": f"method not found: {method}"}})
    # Input ended: the calls still running are answered before the server goes.
    with _CALLS_LOCK:
        calls = list(_CALLS)
    for call in calls:
        call.join()


_CALLS = {}  # running call thread -> its request id
_CALLS_LOCK = threading.Lock()
_CANCELLED = set()
_STDOUT_LOCK = threading.Lock()


def _answer_call(stdout, mid, params):
    _CALL.id = mid
    try:
        andcode_bridge.note_call(params)
        text, is_error = handle(params.get("name"), params.get("arguments") or {})
        result = {"content": [{"type": "text", "text": text}]}
        if is_error:
            result["isError"] = True
        with _CALLS_LOCK:
            cancelled = mid in _CANCELLED
            _CANCELLED.discard(mid)
            _CALLS.pop(threading.current_thread(), None)
        # A cancelled request gets no answer, as MCP asks.
        if not cancelled:
            respond(stdout, {"jsonrpc": "2.0", "id": mid, "result": result})
    finally:
        with _CALLS_LOCK:
            _CALLS.pop(threading.current_thread(), None)


def _was_cancelled(request_id):
    with _CALLS_LOCK:
        return request_id is not None and request_id in _CANCELLED


def cancel(request_id):
    """The client gave up on a call: a run_shell command it was waiting on is stopped."""
    with _CALLS_LOCK:
        if request_id is None or request_id not in _CALLS.values():
            return
        _CANCELLED.add(request_id)
    shell = _RUNNING.get(request_id)
    if shell is not None:
        shell.interrupt()


def respond(stream, obj):
    line = json.dumps(obj) + "\n"
    with _STDOUT_LOCK:
        stream.write(line)
        stream.flush()


def main():
    # However this server ends (its input closing, a client's SIGTERM or SIGHUP, a broken pipe), the
    # shell, its background jobs and the private files go with it. A signal exits through SystemExit so
    # that `finally` runs.
    for sig in (signal.SIGTERM, signal.SIGHUP):
        signal.signal(sig, lambda *_: sys.exit(0))
    try:
        serve(sys.stdin, sys.stdout)
    finally:
        for shell in all_shells():
            shell.close()


if __name__ == "__main__":
    main()
