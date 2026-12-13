#!/usr/bin/env python3
"""AndCode guest run MCP server (stdlib only): `andcode-run` as native agent tools.

The same processes as the `andcode-run` command, through the same request/response file bridge
under /workspace/.and-code/run-bridge, so a server started either way shows up in the other, in the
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
  variables carry over), with long output trimmed to its start, its end and the error lines between,
  the whole output kept in a file, and a hard timeout. It runs here, not through the app, because it
  lasts no longer than the call.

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
import time
import urllib.error
import urllib.request
import uuid
from pathlib import Path

BRIDGE_ROOT = Path("/workspace/.and-code/run-bridge")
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
    PENDING_DIR.mkdir(parents=True, exist_ok=True)
    request_id = uuid.uuid4().hex
    payload = {"op": op, "args": dict(args, client="mcp"), "createdAtMs": int(time.time() * 1000)}
    tmp = PENDING_DIR / f"{request_id}.json.tmp"
    tmp.write_text(json.dumps(payload), encoding="utf-8")
    os.replace(tmp, PENDING_DIR / f"{request_id}.json")
    response_file = RESPONSES_DIR / f"{request_id}.json"
    deadline = time.monotonic() + RESPONSE_TIMEOUT_S
    while time.monotonic() < deadline:
        if response_file.is_file():
            reply = json.loads(response_file.read_text(encoding="utf-8"))
            try:
                response_file.unlink()
            except OSError:
                pass
            if reply.get("ok"):
                return reply.get("data") or {}
            raise ToolError(reply.get("error") or "the app refused the request")
        time.sleep(POLL_INTERVAL_S)
    raise ToolError(NO_REPLY.format(timeout=RESPONSE_TIMEOUT_S))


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


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    """Leaves a 3xx as the answer: where it leads is not this device's server."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


# Direct, never through a proxy the agent's environment may set, and never past a redirect: the server
# is on this device, and a request of ours should not leave it.
_DIRECT = urllib.request.build_opener(urllib.request.ProxyHandler({}), _NoRedirect())


def http_status(host, port, path):
    """The HTTP status a GET of `path` gets, or None when nothing answers."""
    netloc = f"[{host}]:{port}" if ":" in host else f"{host}:{port}"
    if not path.startswith("/"):
        path = "/" + path
    try:
        with _DIRECT.open(urllib.request.Request(f"http://{netloc}{path}", method="GET"), timeout=3) as response:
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


def _tail(name, max_bytes):
    try:
        return _call("logs", {"name": name, "maxBytes": max_bytes}).get("log", "")
    except ToolError:
        return ""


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


def wait_ready(name, started, mode, args):
    """
    Waits until `name` is ready by `mode` and returns what an agent needs to know about it. It
    returns early, not ready, when the process ends; a timeout leaves it running.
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
        port = process.get("port")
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
                return _verdict(process, True, f"port {port} accepts connections", begun, EXCERPT_BYTES, host)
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
    if host == "::1" and result.get("port"):
        result["url"] = f"http://[::1]:{result['port']}"
    output = _tail(process.get("name", ""), excerpt_bytes)
    if output:
        result["recentOutput"] = output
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
    mode = _mode(args, port)
    started = _call("start", request)
    if mode == "none":
        return started
    return wait_ready(name, started, mode, args)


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

SHELL_DIR = Path(os.environ.get("ANDCODE_RUN_SHELL_DIR") or "/workspace/.and-code/shell")
DEFAULT_SHELL_TIMEOUT_S = 60
MAX_SHELL_TIMEOUT_S = 110
DEFAULT_SHELL_CHARS = 6000
MAX_SHELL_CHARS = 50000
HEAD_LINES = 30
TAIL_LINES = 60
MAX_ERROR_LINES = 25
MAX_LINE_CHARS = 400
KEEP_SHELL_LOGS = 30
STOP_GRACE_S = 1.0
# A command's whole output is kept in its log file, but no more than this is read back at once: for
# more, the start and the end are read, with a line saying how much was not.
MAX_SHELL_READ_BYTES = 16 * 1024 * 1024
# Escape sequences: colours and cursor moves (CSI), titles and links (OSC), charset switches.
ANSI = re.compile(r"\x1b\[[0-?]*[ -/]*[@-~]|\x1b\][^\x07\x1b]*(?:\x07|\x1b\\)|\x1b[()][A-Za-z0-9]|\x1b[=>]")
ERROR_LINE = re.compile(
    r"\b(error|errors|fail|failed|failure|failing|fatal|exception|traceback|panic|panicked|segmentation fault"
    r"|cannot|could not|not found|no such file|denied|undefined|unresolved|aborted|killed)\b|^E\s|^\s*FAIL",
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


def trim_output(text, max_chars, full_log=None):
    """The start, the end and the error lines between them, within max_chars, plus what was left out."""
    lines = clean_lines(text)
    total = len(lines)
    body = "\n".join(lines)
    if len(body) <= max_chars and total <= HEAD_LINES + TAIL_LINES + MAX_ERROR_LINES:
        return body, None
    head_n, tail_n = HEAD_LINES, TAIL_LINES
    while True:
        head_n = min(head_n, total)
        tail_n = min(tail_n, total - head_n)
        middle = range(head_n, total - tail_n)
        errors = [i for i in middle if ERROR_LINE.search(lines[i])]
        kept_errors = errors[:MAX_ERROR_LINES] if len(errors) <= MAX_ERROR_LINES else errors[: MAX_ERROR_LINES // 3] + errors[-(MAX_ERROR_LINES - MAX_ERROR_LINES // 3) :]
        omitted = len(middle) - len(kept_errors)
        where = f"; all of it is in {full_log}" if full_log else ""
        marker = f"[... {omitted} of {total} lines left out{where} ...]"
        parts = lines[:head_n]
        if kept_errors:
            parts += ["[... error lines from the part left out ...]"]
            parts += [lines[i] for i in kept_errors]
        parts += [marker] + lines[total - tail_n :]
        out = "\n".join(parts)
        if len(out) <= max_chars or (head_n <= 3 and tail_n <= 6):
            break
        head_n, tail_n = max(3, head_n * 2 // 3), max(6, tail_n * 2 // 3)
    if len(out) > max_chars:
        out = out[: max_chars // 3] + f"\n{marker}\n" + out[-(max_chars * 2 // 3) :]
    note = {"lines": total, "shownFirst": head_n, "shownLast": tail_n, "errorLinesShown": len(kept_errors), "errorLinesInGap": len(errors)}
    return out, note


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
    rather than a pipe. After it, the shell prints a marker with the exit status and folder and saves
    its exported variables, so a shell that has to be replaced (timeout, `exit`) comes back in the same
    folder with the same variables. That file holds this session's environment, so it is removed when
    the server stops ([close]).
    """

    def __init__(self, directory=None):
        self.dir = Path(directory) if directory else SHELL_DIR
        self.proc = None
        self.cwd = None
        self.count = 0
        # Not the PID alone: a later server that gets the same PID must not pick up this one's files.
        self.tag = f"{os.getpid()}-{uuid.uuid4().hex[:8]}"
        self.env_file = None

    def _spawn(self):
        self.dir.mkdir(parents=True, exist_ok=True)
        if self.env_file is None:
            self.env_file = self.dir / f"{self.tag}.env"
        restored = self.env_file.exists()
        if not restored:
            # The shell fills it by redirecting to it, which keeps the mode: only this user may read it,
            # whoever the umask would let.
            os.close(os.open(self.env_file, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600))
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
        return restored

    def _send(self, text):
        self.proc.stdin.write(text.encode())
        self.proc.stdin.flush()

    def alive(self):
        return self.proc is not None and self.proc.poll() is None

    def stop(self):
        if self.proc is None:
            return
        for sig in (signal.SIGTERM, signal.SIGKILL):
            try:
                os.killpg(self.proc.pid, sig)
            except (ProcessLookupError, PermissionError):
                break
            try:
                self.proc.wait(timeout=STOP_GRACE_S)
                break
            except subprocess.TimeoutExpired:
                continue
        for stream in (self.proc.stdin, self.proc.stdout):
            try:
                stream.close()
            except OSError:
                pass
        self.proc = None

    def forget(self):
        """A fresh shell: stop this one and drop the saved folder and variables."""
        self.close()
        self.cwd = None

    def close(self):
        """The server is stopping: stop the shell and drop the file of saved variables."""
        self.stop()
        if self.env_file is not None:
            self.env_file.unlink(missing_ok=True)

    def _prune(self):
        """Keeps the newest logs. Other servers prune the same folder, so a log may vanish between being
        listed and being looked at: that is no failure of the command just run."""
        logs = []
        for path in self.dir.glob("*.log"):
            try:
                logs.append((path.stat().st_mtime, path))
            except OSError:
                continue
        for _, old in sorted(logs)[:-KEEP_SHELL_LOGS]:
            old.unlink(missing_ok=True)
            old.with_suffix(".sh").unlink(missing_ok=True)

    def run(self, command, timeout, cwd=None):
        notes = []
        if not self.alive():
            if self.proc is not None or self.count:
                self.stop()
                restored = self._spawn()
                notes.append(f"Started a new shell in {self.cwd}" + (" with the earlier exported variables." if restored else "."))
            else:
                self._spawn()
        self.count += 1
        stem = self.dir / f"{self.tag}-{self.count}"
        script, log = stem.with_suffix(".sh"), stem.with_suffix(".log")
        prefix = f"cd -- {_quote(cwd)} || return 1\n" if cwd else ""
        script.write_text(prefix + command + "\n")
        token = uuid.uuid4().hex
        self._send(
            f". {_quote(script)} </dev/null >{_quote(log)} 2>&1; __andcode_rc=$?;"
            f" export -p >{_quote(self.env_file)} 2>/dev/null;"
            f" printf '\\n{token} %s %s\\n' \"$__andcode_rc\" \"$PWD\"\n"
        )
        began = time.monotonic()
        status, ended = self._await(token, timeout)
        seconds = round(time.monotonic() - began, 1)
        result = {"seconds": seconds}
        if status == "done":
            code, folder = ended
            self.cwd = folder
            result.update(exitCode=code, cwd=folder)
        elif status == "timeout":
            self.stop()
            result.update(exitCode=None, timedOut=True, cwd=self.cwd)
            notes.append(
                f"Still running after {timeout} s, so it was stopped with everything it started. The next command"
                f" starts a new shell in {self.cwd} with the exported variables from before this one. Use run_start"
                " for anything that runs longer or keeps running."
            )
        else:
            try:
                code = self.proc.wait(timeout=STOP_GRACE_S)
            except subprocess.TimeoutExpired:
                code = None
            self.stop()
            result.update(exitCode=code, cwd=self.cwd)
            notes.append(f"The command ended the shell (exit, exec or set -e). The next command starts a new one in {self.cwd}.")
        try:
            output, unread = _read_log(log)
        except OSError:
            output, unread = "", 0
        if unread:
            result["unreadBytes"] = unread
        self._prune()
        return result, output, log, notes

    def _await(self, token, timeout):
        """Wait for the marker line: ("done", (code, folder)), ("timeout", None) or ("died", None)."""
        fd = self.proc.stdout.fileno()
        deadline = time.monotonic() + timeout
        buffer = b""
        mark = token.encode()
        while True:
            left = deadline - time.monotonic()
            if left <= 0:
                return "timeout", None
            ready, _, _ = select.select([fd], [], [], min(left, 0.5))
            if not ready:
                if self.proc.poll() is not None:
                    return "died", None
                continue
            chunk = os.read(fd, 65536)
            if not chunk:
                return "died", None
            buffer += chunk
            at = buffer.find(mark)
            if at >= 0:
                end = buffer.find(b"\n", at)
                if end < 0:
                    continue
                fields = buffer[at + len(mark) : end].decode(errors="replace").strip().split(" ", 1)
                code = int(fields[0]) if fields and fields[0].lstrip("-").isdigit() else None
                folder = fields[1] if len(fields) > 1 else self.cwd
                return "done", (code, folder)


SHELL = Shell()


def tool_shell(args):
    command = args.get("command")
    if not isinstance(command, str) or not command.strip():
        raise ToolError("command is required")
    timeout = _bounded(args, "timeout_s", DEFAULT_SHELL_TIMEOUT_S, 1, MAX_SHELL_TIMEOUT_S)
    max_chars = _bounded(args, "max_chars", DEFAULT_SHELL_CHARS, 500, MAX_SHELL_CHARS)
    cwd = args.get("cwd") or None
    if args.get("fresh"):
        SHELL.forget()
    result, output, log, notes = SHELL.run(command, timeout, cwd)
    text, trimmed = trim_output(output, max_chars, full_log=str(log))
    if trimmed:
        result["trimmed"] = trimmed
        result["fullOutput"] = str(log)
    if notes:
        result["note"] = " ".join(notes)
    return _dump(result) + "\n--- output ---\n" + text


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
                "port": {"type": "integer", "description": "Port it listens on, passed as $PORT. 0 picks a free one. Leave out to read it from the first local URL it prints."},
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
                "name": {"type": "string"},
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
        "name": "run_list",
        "description": "Use instead of ps or `andcode-run list`: every kept process with status, port (portSource given or detected), URL, uptime, restarts and exit code.",
        "inputSchema": {"type": "object", "properties": {}},
        "annotations": {"title": "List kept processes", **READ_ONLY},
    },
    {
        "name": "run_stop",
        "description": "Use instead of kill or `andcode-run stop`: stops a kept process and everything it started.",
        "inputSchema": {"type": "object", "properties": {"name": {"type": "string"}}, "required": ["name"]},
        "annotations": {"title": "Stop a kept process", **STOPS},
    },
    {
        "name": "run_restart",
        "description": "Use instead of stop then start (for example after changing config): restarts with the same settings, waits as run_start does, returns a new logCursor.",
        "inputSchema": {
            "type": "object",
            "properties": {"name": {"type": "string"}, **WAIT_PROPERTIES},
            "required": ["name"],
        },
        "annotations": {"title": "Restart a kept process", **STOPS},
    },
    {
        "name": "run_shell",
        "description": (
            "Use instead of the built-in shell when output may be long (builds, tests, installs, git log): you get"
            " the start, the end and the error lines, and the full output is saved to a file. The shell stays open,"
            " so cd and exported variables carry over. Stopped and reported after timeout_s; use run_start for"
            " anything longer or that keeps running."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "command": {"type": "string", "description": "Shell command line. Runs with no input; pagers and prompts are turned off."},
                "cwd": {"type": "string", "description": "cd here first; it stays the folder for later commands."},
                "timeout_s": {"type": "integer", "description": f"Stop it after this long, 1-{MAX_SHELL_TIMEOUT_S} (default {DEFAULT_SHELL_TIMEOUT_S})."},
                "max_chars": {"type": "integer", "description": f"Most output to return, 500-{MAX_SHELL_CHARS} (default {DEFAULT_SHELL_CHARS})."},
                "fresh": {"type": "boolean", "description": "Start a new shell first, dropping the folder and variables from earlier commands."},
            },
            "required": ["command"],
        },
        "annotations": {"title": "Run a shell command", **STOPS},
    },
]

HANDLERS = {
    "run_shell": tool_shell,
    "run_start": tool_start,
    "run_logs": tool_logs,
    "run_list": tool_list,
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
        elif method == "tools/list":
            respond(stdout, {"jsonrpc": "2.0", "id": mid, "result": {"tools": TOOLS}})
        elif method == "tools/call":
            params = msg.get("params", {})
            text, is_error = handle(params.get("name"), params.get("arguments") or {})
            result = {"content": [{"type": "text", "text": text}]}
            if is_error:
                result["isError"] = True
            respond(stdout, {"jsonrpc": "2.0", "id": mid, "result": result})
        elif mid is not None:
            respond(stdout, {"jsonrpc": "2.0", "id": mid, "error": {"code": -32601, "message": f"method not found: {method}"}})


def respond(stream, obj):
    stream.write(json.dumps(obj) + "\n")
    stream.flush()


def main():
    # However this server ends (its input closing, a client's SIGTERM, a broken pipe), the shell and
    # the file of saved variables go with it. SIGTERM exits through SystemExit so that `finally` runs.
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(0))
    try:
        serve(sys.stdin, sys.stdout)
    finally:
        SHELL.close()


if __name__ == "__main__":
    main()
