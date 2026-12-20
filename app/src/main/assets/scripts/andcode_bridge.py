"""Shared request/response file bridge between AndCode's built-in tools and the app (stdlib only).

The run, Android, schedule and settings servers and the `andcode-run` command all talk to the app
the same way: a request is written atomically into ``<bridge>/pending/<id>.json``, the app polls
that folder, does the work, and drops ``<bridge>/responses/<id>.json``. This module is that exchange,
once, so the five callers stop carrying their own copies.

The folders sit under ``/root/.local/share/and-code`` (next to the browser bridge's files), not under
``/workspace``, so a project's own tools, a ``git add -A`` or a search over the workspace never see
them, and they are created owner-only.

Each request also names the chat it comes from, when the caller can tell, so the app never has to
guess when several chats share one server process:

- OpenCode puts its session id in a tool call's ``_meta`` as ``ai.opencode/sessionID``.
- Codex puts ``x-codex-turn-metadata`` (an object, or the same as a JSON string) whose
  ``session_id`` is the thread id AndCode uses as the chat id.
- Claude Code starts one process per chat with ``ANDCODE_ANDROID_SESSION_ID`` set.
- Antigravity passes nothing along: one process serves all its chats. A server AndCode registers
  for it that needs the chat is told which agent it serves by ``ANDCODE_AGENT`` in its environment
  (keep in step with ``AGENT_ENV`` in the app's ``BridgeChat.kt``); it passes that on, and the app
  then takes the one chat of that agent that is working to be the one that asked.
"""

import json
import os
import threading
import time
import uuid
from pathlib import Path

# Keep in step with AgentBridgeRoot.GUEST_ROOT in the app.
ROOT = Path("/root/.local/share/and-code")
SESSION_ENV = "ANDCODE_ANDROID_SESSION_ID"
AGENT_ENV = "ANDCODE_AGENT"
OPENCODE_META_KEY = "ai.opencode/sessionID"
CODEX_META_KEY = "x-codex-turn-metadata"
# Keep in step with BridgeChat.MAX_LENGTH in the app.
MAX_CHAT_LENGTH = 200

# Per thread, so a server that answers calls on several threads sends each request with its own chat.
_calls = threading.local()
# The first wait for a reply. Waits double up to the caller's poll_s, so a reply the app writes at
# once is picked up in milliseconds, not after a whole poll_s, and a slow one costs no more checks.
FIRST_WAIT_S = 0.01


class BridgeError(RuntimeError):
    pass


def bridge_dir(name):
    """The folder of one bridge, such as ``run`` -> ``/root/.local/share/and-code/run-bridge``."""
    return ROOT / f"{name}-bridge"


def _clean_chat(value):
    if not isinstance(value, str):
        return None
    value = value.strip()
    if not value or len(value) > MAX_CHAT_LENGTH or any(ord(ch) < 0x20 for ch in value):
        return None
    return value


def chat_from_meta(meta):
    """The chat id an agent attached to a tools/call, or None when it attached none."""
    if not isinstance(meta, dict):
        return None
    chat = _clean_chat(meta.get(OPENCODE_META_KEY))
    if chat:
        return chat
    codex = meta.get(CODEX_META_KEY)
    if isinstance(codex, str):
        try:
            codex = json.loads(codex)
        except ValueError:
            return None
    if isinstance(codex, dict):
        for key in ("session_id", "thread_id"):
            chat = _clean_chat(codex.get(key))
            if chat:
                return chat
    return None


def note_call(params):
    """Records the chat of the tools/call being handled, for the requests it makes."""
    meta = params.get("_meta") if isinstance(params, dict) else None
    _calls.chat = chat_from_meta(meta)


def current_chat():
    """The chat of the current call: from the call itself, else from this process's environment."""
    return getattr(_calls, "chat", None) or _clean_chat(os.environ.get(SESSION_ENV))


def _private_dir(path):
    path.mkdir(mode=0o700, parents=True, exist_ok=True)
    try:
        os.chmod(path, 0o700)
    except OSError:
        pass


def write_atomic(file, payload):
    """Writes JSON so the app never reads half a file."""
    _private_dir(file.parent)
    tmp = file.with_name(file.name + ".tmp")
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as handle:
        handle.write(json.dumps(payload))
    os.replace(tmp, file)


def request(
    pending,
    responses,
    op,
    args,
    timeout_s,
    poll_s,
    error=BridgeError,
    no_reply="no reply from the AndCode app within {timeout} s",
    refused="the app rejected the request",
):
    """Sends one request and returns the reply's ``data``, or raises ``error``."""
    folders = [pending.parent, pending, responses]
    if ROOT in pending.parents:
        folders.insert(0, ROOT)
    for folder in folders:
        _private_dir(folder)
    request_id = uuid.uuid4().hex
    payload = {"op": op, "args": args or {}, "createdAtMs": int(time.time() * 1000)}
    chat = current_chat()
    if chat:
        payload["chat"] = chat
    write_atomic(pending / f"{request_id}.json", payload)
    response_file = responses / f"{request_id}.json"
    deadline = time.monotonic() + timeout_s
    wait = min(FIRST_WAIT_S, poll_s)
    while time.monotonic() < deadline:
        if response_file.is_file():
            try:
                reply = json.loads(response_file.read_text(encoding="utf-8"))
            except (OSError, ValueError):
                # Not fully there yet (the app replaces the file whole, but be safe): read it again.
                time.sleep(wait)
                continue
            try:
                response_file.unlink()
            except OSError:
                pass
            if reply.get("ok"):
                return reply.get("data")
            raise error(reply.get("error") or refused)
        time.sleep(min(wait, max(0.0, deadline - time.monotonic())))
        wait = min(wait * 2, poll_s)
    raise error(no_reply.format(timeout=timeout_s))
