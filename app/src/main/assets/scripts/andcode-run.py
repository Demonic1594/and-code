#!/usr/bin/env python3
"""andcode-run: keep dev servers and other long-running commands alive under the AndCode app.

A process started with nohup, & or setsid from an agent's shell dies when the phone sleeps and
nobody can see or stop it. andcode-run hands the command to the AndCode app instead, which keeps
the device awake while it runs, restarts it if it crashes, keeps its log, and shows it to the user
with a Stop button.

Talks to the app through a request/response file bridge under /workspace/.and-code/run-bridge
(stdlib only, so it runs on the bare runtime python3).
"""

import argparse
import json
import os
import re
import shlex
import socket
import sys
import time
import uuid
from pathlib import Path

BRIDGE_ROOT = Path("/workspace/.and-code/run-bridge")
PENDING_DIR = BRIDGE_ROOT / "pending"
RESPONSES_DIR = BRIDGE_ROOT / "responses"

# Keep in step with RunBridge.REQUEST_EXPIRES_AFTER_MILLIS in the app.
RESPONSE_TIMEOUT_S = 30
POLL_INTERVAL_S = 0.2

NO_REPLY = (
    "The AndCode app did not answer within {timeout} s. It handles requests while it is open or while "
    "an agent is running in it. Tell the user; do not start the server with nohup or & instead."
)


class BridgeError(RuntimeError):
    pass


def call(op, args):
    PENDING_DIR.mkdir(parents=True, exist_ok=True)
    request_id = uuid.uuid4().hex
    tmp = PENDING_DIR / f"{request_id}.json.tmp"
    tmp.write_text(json.dumps({"op": op, "args": args, "createdAtMs": int(time.time() * 1000)}), encoding="utf-8")
    os.replace(tmp, PENDING_DIR / f"{request_id}.json")
    response_file = RESPONSES_DIR / f"{request_id}.json"
    deadline = time.monotonic() + RESPONSE_TIMEOUT_S
    while time.monotonic() < deadline:
        if response_file.is_file():
            payload = json.loads(response_file.read_text(encoding="utf-8"))
            try:
                response_file.unlink()
            except OSError:
                pass
            if payload.get("ok"):
                return payload.get("data") or {}
            raise BridgeError(payload.get("error") or "the app refused the request")
        time.sleep(POLL_INTERVAL_S)
    raise BridgeError(NO_REPLY.format(timeout=RESPONSE_TIMEOUT_S))


def describe(process):
    parts = [f"{process['name']}: {process['status']}"]
    if process.get("url"):
        parts.append(process["url"])
    if process.get("status") == "running":
        parts.append(f"up {process.get('uptimeSeconds', 0)} s")
    if process.get("exitCode") is not None:
        parts.append(f"exit code {process['exitCode']}")
    if process.get("restarts"):
        parts.append(f"{process['restarts']} restarts")
    return ", ".join(parts) + f"\n  $ {process['command']}  (in {process['directory']})"


# How a process looks once it will not come up by itself: wait gives up at once and shows why.
FINISHED = ("crashed", "exited", "stopped")
WAIT_POLL_S = 1.0
# With neither a port nor a log line to watch, a process that stays up this long counts as started.
SETTLE_S = 3
FAILURE_LOG_CHARS = 2000
# The whole log the app keeps for a process, searched by logs --grep.
GREP_CHARS = 100_000


def port_open(port, timeout=1.0):
    """Whether something accepts connections on [port] on this device (IPv4 or IPv6 loopback)."""
    for host in ("127.0.0.1", "::1"):
        try:
            with socket.create_connection((host, port), timeout=timeout):
                return True
        except OSError:
            continue
    return False


def find_process(name):
    for process in call("list", {}).get("processes", []):
        if process.get("name") == name:
            return process
    return None


def log_tail(name, characters):
    try:
        return call("logs", {"name": name, "characters": characters}).get("log", "")
    except BridgeError:
        return ""


def wait_ready(name, port=None, log_text=None, timeout=60.0, clock=time.monotonic, sleep=time.sleep):
    """Waits until [name] is running and ready; returns (ready, message)."""
    start = clock()
    while True:
        process = find_process(name)
        if process is None:
            return False, f"no process named {name}; see `andcode-run list`"
        status = process.get("status")
        if status in FINISHED:
            tail = log_tail(name, FAILURE_LOG_CHARS).rstrip()
            return False, f"{describe(process)}\nlast output:\n{tail or '(no output)'}"
        if status == "running":
            want_port = port or process.get("port")
            checks = []
            if want_port:
                checks.append(port_open(want_port))
            if log_text is not None:
                checks.append(log_text in log_tail(name, GREP_CHARS))
            if not checks:
                checks.append((process.get("uptimeSeconds") or 0) >= SETTLE_S)
            if all(checks):
                return True, "Ready: " + describe(process)
        if clock() - start >= timeout:
            waited_for = []
            if port or process.get("port"):
                waited_for.append(f"port {port or process.get('port')}")
            if log_text is not None:
                waited_for.append(f'"{log_text}" in its output')
            what = " and ".join(waited_for) or "it to stay up"
            tail = log_tail(name, FAILURE_LOG_CHARS).rstrip()
            return False, (
                f"timed out after {timeout:g} s waiting for {what}\n{describe(process)}\n"
                f"last output:\n{tail or '(no output)'}"
            )
        sleep(WAIT_POLL_S)


def grep_lines(log, pattern):
    """The lines of [log] that [pattern] finds, or a line saying none did."""
    matched = [line for line in log.splitlines() if pattern.search(line)]
    if not matched:
        return f"no lines match {pattern.pattern!r}"
    return "\n".join(matched)


def main(argv):
    parser = argparse.ArgumentParser(
        prog="andcode-run",
        description="Run long-lived commands (dev servers, watchers) under the AndCode app instead of nohup or &.",
        epilog="Example: andcode-run start web --port 5173 -- npm run dev -- --host 127.0.0.1 --port 5173",
    )
    parser.add_argument("--json", action="store_true", help="print the app's reply as JSON")
    sub = parser.add_subparsers(dest="op", required=True)

    start = sub.add_parser("start", help="start a command and keep it running")
    start.add_argument("name", help="a short name to refer to it by, e.g. web or api")
    start.add_argument("--port", type=int, help="the port it listens on (also passed as $PORT)")
    start.add_argument("--dir", help="working directory (default: the current one)")
    start.add_argument("--restart", choices=["never", "on_crash", "always"], default="on_crash")
    start.add_argument("--max-minutes", type=int, help="stop it after this long; 0 for no limit (default 240)")

    sub.add_parser("list", help="show every process and its status")
    for name in ("stop", "restart"):
        sub.add_parser(name, help=f"{name} a process").add_argument("name")
    logs = sub.add_parser("logs", help="print the end of a process's output")
    logs.add_argument("name")
    logs.add_argument("--chars", type=int, help="how much of the end to print (default 4000)")
    logs.add_argument("--grep", metavar="REGEX", help="print only the lines this regular expression finds")
    wait = sub.add_parser(
        "wait",
        help="wait until a process is up: its port accepts connections and/or its output shows some text",
    )
    wait.add_argument("name")
    wait.add_argument("--port", type=int, help="the port to wait for (default: the one it was started with)")
    wait.add_argument("--log", metavar="TEXT", help="wait for this text in its output, e.g. 'ready in'")
    wait.add_argument("--timeout", type=float, default=60, help="seconds to wait (default 60)")

    # Everything after the first `--` is the command, untouched: its own flags must not be read
    # as andcode-run's.
    command = []
    if "--" in argv:
        split = argv.index("--")
        argv, command = argv[:split], argv[split + 1 :]
    options = parser.parse_args(argv)
    try:
        if options.op == "start":
            if options.port is not None and not 1 <= options.port <= 65535:
                parser.error("--port must be between 1 and 65535")
            if not command:
                parser.error("give the command after --, e.g. andcode-run start web -- npm run dev")
            args = {
                "name": options.name,
                "command": shlex.join(command) if len(command) > 1 else command[0],
                "directory": options.dir or os.getcwd(),
                "restart": options.restart,
            }
            if options.port:
                args["port"] = options.port
            if options.max_minutes is not None:
                args["maxMinutes"] = options.max_minutes
            data = call("start", args)
            print(json.dumps(data) if options.json else "Started " + describe(data))
            if not options.json:
                print(f"Wait for it with `andcode-run wait {options.name}`, then check the URL before telling the user it works.")
        elif options.op == "list":
            data = call("list", {})
            processes = data.get("processes", [])
            if options.json:
                print(json.dumps(processes))
            elif not processes:
                print("No processes. Start one with: andcode-run start NAME -- COMMAND")
            else:
                print("\n".join(describe(p) for p in processes))
        elif options.op == "logs":
            pattern = None
            if options.grep is not None:
                try:
                    pattern = re.compile(options.grep)
                except re.error as error:
                    parser.error(f"--grep is not a valid regular expression: {error}")
            characters = options.chars or (GREP_CHARS if pattern else 4000)
            data = call("logs", {"name": options.name, "characters": characters})
            if pattern is not None:
                data["log"] = grep_lines(data.get("log", ""), pattern)
            print(json.dumps(data) if options.json else data.get("log", ""))
        elif options.op == "wait":
            if options.port is not None and not 1 <= options.port <= 65535:
                parser.error("--port must be between 1 and 65535")
            if not 0 < options.timeout <= 600:
                parser.error("--timeout must be more than 0 and at most 600 seconds")
            ready, message = wait_ready(options.name, options.port, options.log, options.timeout)
            if options.json:
                print(json.dumps({"ready": ready, "message": message}))
            else:
                print(message, file=sys.stdout if ready else sys.stderr)
            return 0 if ready else 1
        else:
            data = call(options.op, {"name": options.name})
            if options.json:
                print(json.dumps(data))
            elif options.op == "stop":
                print(f"Stopped {options.name}.")
            else:
                print("Restarted " + describe(data))
    except BridgeError as error:
        print(f"andcode-run: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
