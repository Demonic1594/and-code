#!/usr/bin/env python3
"""AndCode guest-browser MCP server (stdlib only).

Bridges the agent to the in-app Guest Browser of the AndCode Android app:

- ``browser_show`` asks the app (via a command file in the guest home, never in
  a project, so a cloned repository cannot carry one) for a browser: the Guest
  Browser on the user's screen (mode "visible"), or a hidden one the app owns
  and never shows (mode "hidden"), which leaves the user's screen alone.
  ``browser_preview`` pins a page on this device inside the chat instead, and
  ``browser_handoff`` hands the page on the user's screen to them and waits for
  it back (through a status file beside the command, which only the app
  writes).
- The remaining tools drive the chosen browser's page over CDP. While a browser
  is open with "Let agents control this browser" on, the app enables WebView
  debugging, which exposes ``webview_devtools_remote_<pid>`` as a Linux abstract
  socket; the guest shares the kernel (and the app UID), so it can attach.
- The app writes which browser is active, and the DevTools target of the hidden
  page, to a status file beside the command (STATE_FILE), so the tools act on
  that page only: never on another page the user has open, or the app's other
  WebViews (an artifact preview, say).

Speaks MCP over stdio (newline-delimited JSON-RPC) with no third-party deps so
it runs on the bare runtime rootfs python3.
"""

import base64
import json
import math
import os
import socket
import stat
import struct
import sys
import tempfile
import time
import urllib.parse
from collections.abc import Callable
from pathlib import Path
from urllib.parse import urlparse

# In the guest home, outside every workspace: a command file in the project could come with a cloned
# or pulled repository. The app reads it from here (BROWSER_COMMAND_PATH in BrowserOpenCommand.kt).
COMMAND_FILE = Path("/root/.local/share/and-code/browser-command.json")
# How a handoff stands, written by the app (BROWSER_STATUS_PATH in BrowserOpenCommand.kt).
STATUS_FILE = Path("/root/.local/share/and-code/browser-status.json")
# Written by the app (BROWSER_STATE_PATH, AgentBrowserState.statusJson in the app): the active browser,
# the hidden page's DevTools target, and the last request the app has answered.
STATE_FILE = Path("/root/.local/share/and-code/browser-state.json")
# The blank page a fresh hidden browser opens first, so the app can find its target (HiddenPageMarker).
HIDDEN_MARKER_PREFIX = "about:blank#andcode-hidden-browser-"
MODES = ("visible", "hidden")
# How long browser_show waits for the app to open the hidden browser: it reads requests every second.
HIDDEN_OPEN_TIMEOUT = 20.0
# The same for the visible browser: on screen it answers at once, away from the app it builds a page first.
VISIBLE_OPEN_TIMEOUT = 20.0
# Once the app has opened the Guest Browser on screen, how long browser_show waits for its page to be there.
VISIBLE_READY_TIMEOUT = 5.0
# How often the tools look at what the app wrote while they wait for it: a small file, read locally.
STATE_POLL_S = 0.05
# How long a tool that loads a page waits for it to finish loading before it answers.
LOAD_TIMEOUT = 10.0
LOAD_POLL_S = 0.1
CLOSE_TIMEOUT = 5.0
# Logged to the page console before each action; the app shows "An agent is controlling this page".
AGENT_ACTIVITY_MARKER = "andcode:agent-control"


DEVTOOLS_PREFIX = "webview_devtools_remote_"

NOT_REACHABLE = (
    "The Guest Browser is not reachable: it is closed, or 'Let agents control this browser' is off "
    "in its menu. Call browser_show with a URL to open it."
)
NO_PAGE = (
    "The Guest Browser has no page to drive. If it was showing one, that page stopped responding and the "
    "browser is waiting for the user to tap Reload; otherwise call browser_show with a URL."
)
# Android ended the renderer under the page (to free memory, or the page crashed it). The app takes the
# dead WebView away, which ends every session on it: nothing on that page will answer again.
PAGE_GONE = (
    "The Guest Browser's page stopped responding: Android ended the process that ran it, often to free "
    "memory, so this action did not finish. The browser now offers the user a Reload button; once the "
    "page is back, call browser_read again."
)
PAGE_CLOSED = (
    "The Guest Browser's page went away before answering: it stopped responding, or the browser was "
    "closed. Call browser_status to see what is open now."
)
AMBIGUOUS = (
    "More than one of the app's web pages could be the Guest Browser (another one may be closing). "
    "Wait a moment and retry, or close the other page."
)
VISIBLE_NOT_OPEN = (
    "The Guest Browser is not open on the user's screen. Call browser_show with a URL to open it there (with "
    "the user away from the app, it opens off screen and you can go on working), or with mode \"hidden\" to "
    "browse without taking their screen."
)
# The user is away: the visible browser's page opened off screen (offScreen in the app's status).
OFF_SCREEN = (
    "The user is not in the app right now, so the page opened off screen: the other browser_* tools act on it "
    "now, and it moves onto the user's screen as it is when they come back (they got a notification)."
)
# The app is in front but shows nothing yet (its lock screen, say), and the page waits off screen for it.
OFF_SCREEN_APP_LOCKED = (
    "The app is open but not showing its screens yet (it may be locked), so the page waits off screen: the "
    "other browser_* tools act on it now, and it moves onto the user's screen as it is once the app shows it."
)


def _off_screen_note(state: dict) -> str:
    """Why the visible browser's page is off screen, by whether the user is in the app."""
    return OFF_SCREEN_APP_LOCKED if state.get("appOnScreen") else OFF_SCREEN


HIDDEN_REOPEN = ' Call browser_show with mode "hidden" and a URL to open a new one.'
HIDDEN_STARTING = "The hidden browser is still starting; retry in a moment."
# Android ended the hidden page's renderer; the app tears it down and brings nothing back on its own.
HIDDEN_GONE = (
    "The hidden browser's page stopped responding: Android ended the process that ran it, often to free "
    "memory, so this action did not finish. Nothing reloads on its own." + HIDDEN_REOPEN
)
HIDDEN_ENDED = {
    None: "No hidden browser is open." + HIDDEN_REOPEN,
    "closed_by_agent": "The hidden browser was closed." + HIDDEN_REOPEN,
    "closed_by_user": "The user closed the hidden browser from its notice." + HIDDEN_REOPEN,
    "idle": "The hidden browser was closed after a few minutes without use." + HIDDEN_REOPEN,
    "renderer_gone": HIDDEN_GONE,
    "chat_ended": "The hidden browser was closed when the chat it was opened in ended." + HIDDEN_REOPEN,
    "agent_control_off": (
        "'Let agents control this browser' is off in the Guest Browser's menu, which keeps agents out of the "
        "hidden browser too. Ask the user to turn it on, or work in the visible browser with them."
    ),
    "failed": "The hidden browser could not start: the system WebView failed, or its page could not be found." + HIDDEN_REOPEN,
    # Taken onto the user's screen, but not the page this agent opened last: another agent's, or an earlier one.
    "viewed": "The user took the hidden browser's page onto their screen with View, and it is not the page this agent opened last."
    + HIDDEN_REOPEN,
}
VIEWED = (
    "The user tapped View: the page is on their screen now, in the Guest Browser, as you left it, and counts "
    "as the visible browser. The other browser_* tools still act on it while it stays there."
)
# One hidden browser serves every agent: another agent's browser_show sent it to a page of its own.
HIDDEN_TAKEN = "Another agent has opened a page of its own in the hidden browser since, so this agent's page is gone." + HIDDEN_REOPEN


def socket_names_from_proc_net_unix(text: str) -> list[str]:
    """WebView DevTools socket names listed in /proc/net/unix, in order.

    Linux prints an abstract socket's name as text after an ``@``; hex-encoded names are accepted
    too, as some kernels and tools print them that way.
    """
    names: list[str] = []
    for line in text.splitlines()[1:]:
        parts = line.split()
        if len(parts) < 8:
            continue
        path = parts[-1]
        if path.startswith("@"):
            name = path[1:]
        else:
            try:
                name = bytes.fromhex(path).decode("ascii")
            except (ValueError, UnicodeDecodeError):
                continue
        if name.startswith(DEVTOOLS_PREFIX) and name not in names:
            names.append(name)
    return names


def _can_connect(name: str) -> bool:
    sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    sock.settimeout(1)
    try:
        sock.connect("\0" + name)
        return True
    except OSError:
        return False
    finally:
        sock.close()


def _visible_pids() -> list[str]:
    try:
        return sorted((entry for entry in os.listdir("/proc") if entry.isdigit()), key=int)
    except OSError:
        return []


def _owned_by_me(pid: str) -> bool:
    try:
        return os.stat(f"/proc/{pid}").st_uid == os.getuid()
    except (OSError, ValueError):
        return False


# The socket that answered last: the app keeps the same one while its process lives, so it is tried
# before the search below, which on Android tries every process of the app in turn.
_last_socket: str | None = None


def _find_devtools_socket() -> str | None:
    global _last_socket
    if _last_socket is not None and _can_connect(_last_socket):
        return _last_socket
    found = _search_devtools_socket()
    # Only this app's own socket is kept: another app's could otherwise stay ahead of it once it is there.
    _last_socket = found if found is not None and _owned_by_me(found[len(DEVTOOLS_PREFIX):]) else None
    return found


def _search_devtools_socket() -> str | None:
    try:
        with open("/proc/net/unix", encoding="ascii", errors="replace") as fh:
            listed = socket_names_from_proc_net_unix(fh.read())
    except OSError:
        listed = []
    # Other apps' WebViews may be listed too; this app's own processes come first.
    for name in sorted(listed, key=lambda n: not _owned_by_me(n[len(DEVTOOLS_PREFIX):])):
        if _can_connect(name):
            return name
    # Android hides /proc/net/unix from apps. The socket is named after the app's process id, and
    # an app (this guest included) sees only its own processes in /proc, so try each of those.
    for pid in _visible_pids():
        name = DEVTOOLS_PREFIX + pid
        if name not in listed and _can_connect(name):
            return name
    return None


def choose_target(targets: list[dict]) -> dict | None:
    """The Guest Browser's page among the app's WebView targets.

    The app has other WebViews (an artifact preview, say). DevTools marks the page on screen as
    attached and visible, which is the browser. Two pages on screen at once (one fading out while
    the other opens), or several with none on screen, cannot be told apart: raise rather than drive
    the wrong one, and the agent can retry.
    """
    pages = [t for t in targets if t.get("type") in ("document", "page")]
    if not pages:
        return None
    on_screen = [page for page in pages if _on_screen(page)]
    if len(on_screen) == 1:
        return on_screen[0]
    if not on_screen and len(pages) == 1:
        return pages[0]
    raise CdpError(AMBIGUOUS)


def read_state() -> dict | None:
    """The status the app writes (STATE_FILE), or None before it has written one."""
    try:
        data = json.loads(STATE_FILE.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return None
    return data if isinstance(data, dict) else None


# The browser this server's agent chose last with browser_show: each agent runtime starts its own server.
_last_chosen_mode: str | None = None
# This agent's requests for a hidden page: the app names the one its hidden page last answered.
_hidden_requests: set[str] = set()
# The last of them: only the page it opened, once the user takes it with View, is this agent's visible one.
_last_hidden_request: str | None = None
# The address each of this agent's hidden pages was last seen at, by the request that opened it, so a page
# closed for being unused reopens where it was. By request, not one for the server: a server shared by several
# chats must not reopen one chat's page at another's address, and an open the app answers late has its own.
_hidden_urls: dict[str, str] = {}
_MAX_HIDDEN_URLS = 64
# A reopen the app had not answered when it gave up waiting: once that page opens, the next call that acts on
# the old page is not made, as after a reopen that answered in time.
_late_reopen: str | None = None


def _mine(request_id: object) -> bool:
    return isinstance(request_id, str) and request_id in _hidden_requests


def chosen_mode(state: dict | None) -> str:
    """The browser this server's agent chose last: the visible one until it picks the hidden one.

    Another agent's choice never moves this one's tools, though the app's status is shared. The
    hidden page the user took over with View counts as the visible browser from then on.
    """
    if _last_chosen_mode != "hidden":
        return "visible"
    state = state or {}
    hidden = state.get("hidden")
    if isinstance(hidden, dict) and _mine(hidden.get("requestId")):
        return "hidden"
    viewed = state.get("viewedRequestId")
    return "visible" if viewed is not None and viewed == _last_hidden_request else "hidden"


def _own_hidden_request(state: dict | None) -> str | None:
    """The request this agent's hidden page last answered, while it is open: what a command may act on."""
    hidden = state.get("hidden") if state else None
    request_id = hidden.get("requestId") if isinstance(hidden, dict) else None
    return request_id if _mine(request_id) else None


def _with_own_hidden(command: dict) -> dict:
    """[command], naming this agent's hidden page if one is open, so the app closes or shows only that one."""
    own = _own_hidden_request(read_state())
    return dict(command, hidden=own) if own else command


def own_hidden_page(state: dict | None) -> dict:
    """This agent's hidden page as the app last wrote it, or CdpError saying why there is none to drive."""
    hidden = state.get("hidden") if state else None
    if not isinstance(hidden, dict):
        raise CdpError(ended_message(state))
    if not _mine(hidden.get("requestId")):
        raise CdpError(HIDDEN_TAKEN)
    if not hidden.get("targetId"):
        raise CdpError(HIDDEN_STARTING)
    _remember_hidden_url(hidden.get("requestId"), hidden.get("url"))
    return hidden


def _remember_hidden_url(request_id: object, url: object) -> None:
    if not isinstance(request_id, str) or not is_web_url(url):
        return
    _hidden_urls.pop(request_id, None)
    _hidden_urls[request_id] = str(url).strip()
    while len(_hidden_urls) > _MAX_HIDDEN_URLS:
        del _hidden_urls[next(iter(_hidden_urls))]


def ended_message(state: dict | None) -> str:
    """Why there is no hidden page to drive."""
    reason = state.get("ended") if state else None
    return HIDDEN_ENDED.get(reason, HIDDEN_ENDED[None])


def _is_marker(page: dict) -> bool:
    return str(page.get("url") or "").startswith(HIDDEN_MARKER_PREFIX)


# The virtual host the chat's inline preview serves a static site from (STATIC_PREVIEW_HOST in the app).
STATIC_PREVIEW_HOST = "andcode.preview"


def _is_inline_preview(page: dict) -> bool:
    return (urllib.parse.urlsplit(str(page.get("url") or "")).hostname or "") == STATIC_PREVIEW_HOST


def _visible_not_open(state: dict) -> str:
    """VISIBLE_NOT_OPEN, saying too what became of the hidden browser when the chat that opened it ended: the
    next chat's agent starts on the visible browser, as every agent does, and left its hidden page behind."""
    ended = " The hidden browser the last chat opened was closed when that chat ended."
    return VISIBLE_NOT_OPEN + (ended if state.get("ended") == "chat_ended" else "")


def choose_page(targets: list[dict], state: dict | None) -> dict | None:
    """The page of the browser this agent chose (chosen_mode), or None when it shows none.

    Hidden: the one target the app named for this agent's page, and nothing else; an agent whose
    hidden page is gone is told why, and never falls through to a page the user has open. Visible: the
    page the user took over with View, by its target; otherwise the Guest Browser's page on screen,
    never the hidden page or the chat's inline preview, and only while the app says the Guest Browser
    is open (the chat, and with it the preview, is then off screen). Before the app has written a
    status at all, the page on screen, as before there were modes.
    """
    pages = [t for t in targets if t.get("type") in ("document", "page")]
    if chosen_mode(state) == "hidden":
        target_id = own_hidden_page(state)["targetId"]
        for page in pages:
            if page.get("id") == target_id:
                return page
        # Its WebView is gone and the app has not said so yet: a renderer that died a moment ago.
        raise PageGone(HIDDEN_GONE)
    if state is None:
        return choose_target(pages)
    viewed = state.get("visibleTargetId")
    if viewed:
        for page in pages:
            if page.get("id") == viewed:
                return page
    if not state.get("guestBrowserOpen"):
        raise CdpError(_visible_not_open(state))
    hidden = state.get("hidden") if isinstance(state.get("hidden"), dict) else {}
    others = [p for p in pages if p.get("id") != hidden.get("targetId") and not _is_marker(p) and not _is_inline_preview(p)]
    return choose_target(others)


def _on_screen(page: dict) -> bool:
    try:
        description = json.loads(page.get("description") or "{}")
    except (ValueError, TypeError):
        return False
    return isinstance(description, dict) and bool(description.get("attached") and description.get("visible"))


class CdpError(RuntimeError):
    pass


class PageGone(CdpError):
    """The page went away mid-session: its renderer died, or its WebView was destroyed."""


class _WsClosed(CdpError):
    """The other end closed the WebSocket."""


class _UnixWs:
    """Minimal WebSocket client (text frames) over an AF_UNIX abstract socket."""

    def __init__(self, sock: socket.socket, host: str, path: str):
        self.sock = sock
        key = base64.b64encode(os.urandom(16)).decode()
        req = (
            f"GET {path} HTTP/1.1\r\n"
            f"Host: {host}\r\n"
            "Upgrade: websocket\r\n"
            "Connection: Upgrade\r\n"
            f"Sec-WebSocket-Key: {key}\r\n"
            "Sec-WebSocket-Version: 13\r\n\r\n"
        )
        sock.sendall(req.encode())
        resp = b""
        while b"\r\n\r\n" not in resp:
            chunk = sock.recv(4096)
            if not chunk:
                raise CdpError("socket closed during ws handshake")
            resp += chunk
        if b"101" not in resp.split(b"\r\n")[0]:
            raise CdpError(f"ws handshake failed: {resp[:120]!r}")

    def send_text(self, text: str) -> None:
        payload = text.encode()
        mask = os.urandom(4)
        header = b"\x81"
        n = len(payload)
        if n < 126:
            header += bytes([0x80 | n])
        elif n < 65536:
            header += bytes([0x80 | 126]) + struct.pack(">H", n)
        else:
            header += bytes([0x80 | 127]) + struct.pack(">Q", n)
        masked = bytes(b ^ mask[i % 4] for i, b in enumerate(payload))
        self.sock.sendall(header + mask + masked)

    def _recv_exact(self, n: int) -> bytes:
        buf = b""
        while len(buf) < n:
            chunk = self.sock.recv(n - len(buf))
            if not chunk:
                raise _WsClosed("socket closed")
            buf += chunk
        return buf

    def recv_text(self) -> str:
        while True:
            b1, b2 = self._recv_exact(2)
            opcode = b1 & 0x0F
            masked = b2 & 0x80
            n = b2 & 0x7F
            if n == 126:
                n = struct.unpack(">H", self._recv_exact(2))[0]
            elif n == 127:
                n = struct.unpack(">Q", self._recv_exact(8))[0]
            mask = self._recv_exact(4) if masked else b""
            payload = self._recv_exact(n)
            if mask:
                payload = bytes(b ^ mask[i % 4] for i, b in enumerate(payload))
            if opcode == 0x1:
                return payload.decode()
            if opcode == 0x8:
                raise _WsClosed("server closed ws")
            if opcode == 0x9:
                self._send_pong(payload)

    def _send_pong(self, payload: bytes) -> None:
        mask = os.urandom(4)
        header = b"\x8a" + bytes([0x80 | len(payload)])
        masked = bytes(b ^ mask[i % 4] for i, b in enumerate(payload))
        self.sock.sendall(header + mask + masked)

    def close(self) -> None:
        try:
            self.sock.close()
        except OSError:
            pass


def _read_http_body(sock: socket.socket) -> bytes:
    """Reads one HTTP response's body off [sock], framed by Content-Length.

    The previous reader stopped at a trailing ``]``, but Chrome ends its /json bodies with a
    newline, so the sentinel never arrived and the read blocked on the kept-alive connection
    until the socket timed out - every CDP tool then failed on such WebViews.
    """
    data = b""
    while b"\r\n\r\n" not in data:
        chunk = sock.recv(65536)
        if not chunk:
            return data
        data += chunk
    head, _, body = data.partition(b"\r\n\r\n")
    length = None
    for line in head.split(b"\r\n"):
        if line.lower().startswith(b"content-length:"):
            try:
                length = int(line.split(b":", 1)[1].strip())
            except ValueError:
                pass
    if length is None:
        while True:
            chunk = sock.recv(65536)
            if not chunk:
                break
            body += chunk
        return body
    while len(body) < length:
        chunk = sock.recv(65536)
        if not chunk:
            break
        body += chunk
    return body[:length]


def _dechunk(body: bytes) -> bytes:
    """A chunked response's payload, or [body] unchanged when it is not chunked."""
    if b"\r\n0\r\n\r\n" not in body:
        return body
    chunks = []
    rest = body
    while rest:
        size_end = rest.find(b"\r\n")
        if size_end < 0:
            break
        size = int(rest[:size_end], 16)
        if size == 0:
            break
        chunks.append(rest[size_end + 2 : size_end + 2 + size])
        rest = rest[size_end + 2 + size + 2 :]
    return b"".join(chunks)


class CdpSession:
    def __init__(self, socket_name: str):
        self.socket_name = socket_name

    def _connect(self) -> socket.socket:
        sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        sock.settimeout(10)
        sock.connect("\0" + self.socket_name)
        return sock

    def list_targets(self) -> list[dict]:
        sock = self._connect()
        try:
            sock.sendall(b"GET /json HTTP/1.1\r\nHost: localhost\r\n\r\n")
            body = _read_http_body(sock)
        finally:
            sock.close()
        return json.loads(_dechunk(body))

    def open_page_session(self) -> "_PageSession":
        state = read_state()
        target = choose_page(self.list_targets(), state)
        if target is None:
            raise CdpError(NO_PAGE)
        page = self.open_target(target, HIDDEN_GONE if chosen_mode(state) == "hidden" else PAGE_GONE)
        try:
            page.announce()
        except BaseException:
            # A page gone already, or a broken socket: the tool fails, and the socket is not left open.
            page.close()
            raise
        return page

    def open_target(self, target: dict, gone_message: str) -> "_PageSession":
        """A session on [target], one of list_targets(); nothing is said to the page."""
        ws_url = target.get("webSocketDebuggerUrl")
        if not ws_url:
            raise CdpError("The browser's page is already being inspected; close other DevTools and retry.")
        parsed = urlparse(ws_url)
        ws = _UnixWs(self._connect(), parsed.netloc or "localhost", parsed.path or "/")
        return _PageSession(ws, gone_message)


class _PageSession:
    def __init__(self, ws: _UnixWs, gone_message: str = PAGE_GONE):
        self.ws = ws
        self._next_id = 0
        # What the agent is told when the renderer dies: the hidden page is not offered back to anyone.
        self.gone_message = gone_message

    def call(self, method: str, **params) -> dict:
        # A page whose renderer died never answers: say so at once rather than wait out the timeout.
        try:
            # Each call gets its own id, so a late answer to an earlier call is never taken for this one's.
            self._next_id += 1
            request_id = self._next_id
            self.ws.send_text(json.dumps({"id": request_id, "method": method, "params": params}))
            while True:
                msg = json.loads(self.ws.recv_text())
                if msg.get("method") == "Inspector.targetCrashed":
                    raise PageGone(self.gone_message)
                if msg.get("id") == request_id:
                    if "error" in msg:
                        raise CdpError(f"{method}: {msg['error']}")
                    return msg.get("result", {})
        except (_WsClosed, BrokenPipeError, ConnectionResetError) as closed:
            raise PageGone(PAGE_CLOSED) from closed

    def announce(self) -> None:
        """Tells the Guest Browser an agent is acting on the page, so it can say so on screen."""
        # Only a refusal (no page context mid-navigation, say) is ignored: that reply was read in
        # full. A socket error or timeout leaves the stream mid-reply, so it fails the tool as before,
        # and so does a page that went away, whose next call would otherwise wait for an answer.
        try:
            self.call("Runtime.evaluate", expression=f"console.debug({json.dumps(AGENT_ACTIVITY_MARKER)})")
        except PageGone:
            raise
        except CdpError:
            pass

    def close(self) -> None:
        self.ws.close()


def _session() -> CdpSession:
    # A hidden browser that has gone says why, also when no WebView of the app keeps the socket open.
    state = read_state()
    if chosen_mode(state) == "hidden":
        own_hidden_page(state)
    name = _find_devtools_socket()
    if name is None:
        raise CdpError(NOT_REACHABLE)
    return CdpSession(name)


# Lists what a person could act on, tagging each element with a numeric handle (data-andcode-ref) that
# stays the same across reads while the element stays in the page.
READ_JS = r"""(() => {
  const limit = %d;
  const state = window.__andcodeRefs || (window.__andcodeRefs = { next: 1 });
  const selector = [
    'a[href]', 'button', 'input', 'select', 'textarea', 'summary',
    '[role=button]', '[role=link]', '[role=checkbox]', '[role=radio]', '[role=tab]',
    '[role=menuitem]', '[role=switch]', '[role=option]', '[onclick]', '[contenteditable=""]',
    '[contenteditable=true]'
  ].join(',');
  const shown = (el) => {
    const rect = el.getBoundingClientRect();
    if (rect.width <= 0 || rect.height <= 0) return false;
    const style = getComputedStyle(el);
    return style.visibility !== 'hidden' && style.display !== 'none';
  };
  const clip = (text) => String(text || '').replace(/\s+/g, ' ').trim().slice(0, 80);
  // A field's own value never names it (that is what value= is for, and a password must not leak);
  // only buttons made of an <input> are named by their value.
  const valueNames = (type) => type === 'submit' || type === 'button' || type === 'reset';
  const nameOf = (el, type) =>
    clip(el.getAttribute('aria-label') || el.labels && el.labels[0] && el.labels[0].innerText ||
      el.innerText || el.placeholder || el.alt || el.title || (valueNames(type) ? el.value : ''));
  const out = [];
  const seen = new Set();
  let total = 0;
  for (const el of document.querySelectorAll(selector)) {
    if (!shown(el)) continue;
    total++;
    if (out.length >= limit) continue;
    let ref = el.getAttribute('data-andcode-ref');
    // A cloned element carries its original's handle; give it its own.
    if (!ref || seen.has(ref)) { ref = String(state.next++); el.setAttribute('data-andcode-ref', ref); }
    seen.add(ref);
    const tag = el.tagName.toLowerCase();
    const type = tag === 'input' ? (el.type || 'text') : '';
    const rect = el.getBoundingClientRect();
    out.push({
      ref: Number(ref),
      tag: tag,
      role: el.getAttribute('role') || '',
      type: type,
      name: nameOf(el, type),
      value: type === 'password' ? '' : clip(el.value),
      href: tag === 'a' ? clip(el.getAttribute('href')) : '',
      checked: el.checked === true,
      disabled: el.disabled === true,
      x: Math.round(rect.left + rect.width / 2),
      y: Math.round(rect.top + rect.height / 2)
    });
  }
  const headings = Array.from(document.querySelectorAll('h1,h2,h3')).filter(shown).slice(0, 8).map((h) => clip(h.innerText));
  return JSON.stringify({ url: location.href, title: document.title, headings: headings, total: total, elements: out });
})()"""

READ_LIMIT = 150


def format_outline(data: dict) -> str:
    """One line per element: [ref] kind "name" and what matters for acting on it."""
    lines = [f"{data.get('title', '')} - {data.get('url', '')}"]
    for heading in data.get("headings", []):
        lines.append(f"# {heading}")
    for el in data.get("elements", []):
        kind = el.get("role") or el.get("tag", "")
        if el.get("type"):
            kind += f"({el['type']})"
        line = f"[{el['ref']}] {kind}"
        if el.get("name"):
            line += f' "{el["name"]}"'
        if el.get("value"):
            line += f' value="{el["value"]}"'
        if el.get("href"):
            line += f" -> {el['href']}"
        if el.get("checked"):
            line += " (checked)"
        if el.get("disabled"):
            line += " (disabled)"
        lines.append(line)
    shown = len(data.get("elements", []))
    total = data.get("total", shown)
    if total > shown:
        lines.append(f"... {total - shown} more not shown; scroll or navigate to narrow it down")
    return "\n".join(lines)


BAD_REF = "ref must be the whole-number handle shown in [brackets] by browser_read"


def _handle(ref: object) -> int:
    if isinstance(ref, bool):
        raise ValueError(BAD_REF)
    try:
        number = int(ref)
    except (TypeError, ValueError, OverflowError):
        raise ValueError(BAD_REF) from None
    if isinstance(ref, float) and ref != number:
        raise ValueError(BAD_REF)
    return number


def _evaluate(page: "_PageSession", expression: str) -> object:
    """Runs [expression] in the page and returns its value; a script that threw is an error, not a blank."""
    result = page.call("Runtime.evaluate", expression=expression, returnByValue=True)
    details = result.get("exceptionDetails")
    if details:
        exception = details.get("exception", {})
        reason = exception.get("description") or details.get("text") or "unknown error"
        raise CdpError(f"the page script failed: {reason}")
    return result.get("result", {}).get("value")


def ref_expression(ref: object, action: str) -> str:
    """JavaScript that finds the element with handle [ref] and runs [action] on it (`el`)."""
    number = _handle(ref)
    return (
        "(() => { const el = document.querySelector('[data-andcode-ref=\"%d\"]'); "
        "if (!el) return 'stale'; el.scrollIntoView({block: 'center', inline: 'center'}); %s })()"
    ) % (number, action)


NOT_WEB_URL = "only http:// and https:// addresses can be opened in the Guest Browser"


def is_web_url(url) -> bool:
    """Whether [url] is an http(s) address with a host: never file:, content:, javascript: or data:."""
    if not isinstance(url, str):
        return False
    parts = urllib.parse.urlsplit(url.strip())
    return parts.scheme.lower() in ("http", "https") and bool(parts.hostname)


BAD_MODE = 'mode must be "visible" (the Guest Browser on the user\'s screen) or "hidden"'
HIDDEN_NEEDS_URL = "pass the url to open in the hidden browser"
NOTHING_TO_HAND_OVER = 'pass a url: no hidden page is open to show the user'


def _new_request_id() -> str:
    return base64.urlsafe_b64encode(os.urandom(9)).decode()


def _write_command(command: dict) -> str:
    """Leaves [command] for the app, stamped with the time and a request id; returns the id."""
    request_id = _new_request_id()
    COMMAND_FILE.parent.mkdir(parents=True, exist_ok=True)
    # The app acts only on a command stamped in the last few minutes, so one left from long before the
    # user came back is dropped rather than carried out.
    command = dict(command, requestId=request_id, createdAtMs=int(time.time() * 1000))
    # Written beside it and renamed over it, so the app never reads half a command.
    # One per server: each agent runs its own, and two could ask at once.
    partial = COMMAND_FILE.with_name(f"{COMMAND_FILE.name}.{os.getpid()}.partial")
    partial.write_text(json.dumps(command), encoding="utf-8")
    os.replace(partial, COMMAND_FILE)
    return request_id


def _await_state(test, timeout: float) -> dict | None:
    """The app's status once [test] holds for it, or None if it does not within [timeout] seconds."""
    deadline = time.monotonic() + timeout
    while True:
        state = read_state()
        if state is not None and test(state):
            return state
        if time.monotonic() >= deadline:
            return None
        time.sleep(STATE_POLL_S)


def _await_answer(request_id: str, timeout: float) -> dict | None:
    """The app's status once it has answered [request_id], or None if it has not within [timeout] seconds."""
    return _await_state(lambda state: state.get("lastRequestId") == request_id, timeout)


def _off_screen_page(state: dict | None, request_id: str) -> dict | None:
    """The page the app opened off screen for [request_id], with the user away, or None."""
    page = state.get("offScreen") if state else None
    if isinstance(page, dict) and page.get("requestId") == request_id and page.get("targetId"):
        return page
    return None


def _await_load(target_id: str, timeout: float = 5.0) -> None:
    """Waits a few seconds for a page the app opened to leave the blank page it starts on, then for it to load."""
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            name = _find_devtools_socket()
            pages = CdpSession(name).list_targets() if name else []
        except (OSError, ValueError, CdpError):
            return
        if any(page.get("id") == target_id and not _is_marker(page) for page in pages):
            break
        time.sleep(LOAD_POLL_S)
    else:
        return
    _await_page_load(target_id)


# Where WebView shows a page that could not load (an unknown host, say) in place of the page asked for.
ERROR_PAGE_PREFIX = "chrome-error://"
# Marks the document a navigation leaves, which may report "complete" until the new one replaces it.
MARK_DOCUMENT_JS = "window.__andcodeLeaving = %s"
# "complete" once the document and its resources have loaded, whether it is still the marked one, and where it is.
READY_JS = "[document.readyState, window.__andcodeLeaving === %s, location.href]"


def mark_document(page: "_PageSession") -> str | None:
    """Marks the page's document before a navigation away from it; None when it could not be marked."""
    token = _new_request_id()
    try:
        _evaluate(page, MARK_DOCUMENT_JS % json.dumps(token))
    except PageGone:
        raise
    except CdpError:
        return None
    return token


def wait_for_load(
    page: "_PageSession",
    timeout: float,
    leaving: str | None = None,
    committed: Callable[[str], bool] | None = None,
    same_document_url: str | None = None,
) -> bool:
    """Whether the page finished loading within [timeout] seconds.

    [leaving] is the mark (mark_document) on the document being left: until another document replaces
    it, the page has not loaded, unless it is a move within that same document to [same_document_url]
    (a history entry, say). [committed], given the document's own address, says whether it is the one
    the page is loading: until then the document reporting "complete" is still the one being left.
    """
    deadline = time.monotonic() + timeout
    while True:
        try:
            ready = _evaluate(page, READY_JS % json.dumps(leaving))
        except PageGone:
            raise
        except CdpError:
            # Between documents there is no page context to ask: still loading.
            ready = None
        if isinstance(ready, list) and len(ready) == 3 and ready[0] == "complete":
            left = leaving is None or not ready[1]
            if left and (committed is None or committed(str(ready[2]))):
                return True
            if same_document_url is not None and ready[2] == same_document_url:
                return True
        if time.monotonic() >= deadline:
            return False
        time.sleep(LOAD_POLL_S)


def _target_committed(target_id: str) -> Callable[[str], bool]:
    """Whether a document of the page the app opened is the one it loads now, not the one it starts from.

    The app answers once it has asked the page to load, and DevTools lists the address being loaded from
    then on, while the page still holds the earlier document (its blank first page, or the page before).
    The new document is there once its own address is the listed one (a redirect changes both), or the
    page shows Chromium's error page instead.
    """

    def committed(href: str) -> bool:
        if href.startswith(ERROR_PAGE_PREFIX):
            return True
        name = _find_devtools_socket()
        if not name:
            return False
        listed = next((page for page in CdpSession(name).list_targets() if page.get("id") == target_id), None)
        return listed is not None and not _is_marker(listed) and listed.get("url") == href

    return committed


def _await_page_load(target_id: str) -> None:
    """Waits for the page the app opened to finish loading, quietly: the next tool says what is wrong."""
    try:
        page = _session().open_page_session()
    except (OSError, ValueError, CdpError):
        return
    try:
        wait_for_load(page, LOAD_TIMEOUT, committed=_target_committed(target_id))
    except (OSError, ValueError, CdpError):
        pass
    finally:
        page.close()


def tool_show(args: dict) -> str:
    mode = args.get("mode") or "visible"
    if mode not in MODES:
        return BAD_MODE
    url = args.get("url")
    global _last_chosen_mode, _last_hidden_request
    if url is None or (isinstance(url, str) and not url.strip()):
        if mode == "hidden":
            return HIDDEN_NEEDS_URL
        command = _with_own_hidden({"action": "open", "mode": "visible"})
        if "hidden" not in command:
            return NOTHING_TO_HAND_OVER
        request_id = _write_command(command)
        _last_chosen_mode = "visible"
        answered = _await_answer(request_id, VISIBLE_OPEN_TIMEOUT)
        if _off_screen_page(answered, request_id) is not None:
            return "the hidden page is the visible browser's now, as it is. " + _off_screen_note(answered)
        return (
            "asked the app to show the hidden page to the user in the Guest Browser, as it is: it counts as "
            "the visible browser from then on, and browser_status says when it is on their screen"
        )
    if not is_web_url(url):
        return NOT_WEB_URL
    url = url.strip()
    if mode == "visible":
        # The app closes this agent's hidden page with it (or, with the user away, opens the address in
        # it off screen), and leaves another agent's alone.
        request_id = _write_command(_with_own_hidden({"action": "open", "mode": mode, "url": url}))
        _last_chosen_mode = mode
        return _visible_opened(_await_answer(request_id, VISIBLE_OPEN_TIMEOUT), request_id, url)
    request_id = _write_command({"action": "open", "mode": mode, "url": url})
    _last_chosen_mode = mode
    _hidden_requests.add(request_id)
    _last_hidden_request = request_id
    # Before waiting: the app may open the page after this call has given up on it.
    _remember_hidden_url(request_id, url)
    state = _await_answer(request_id, HIDDEN_OPEN_TIMEOUT)
    if state is None:
        return HIDDEN_NOT_OPENED_YET
    if state.get("viewedRequestId") == request_id:
        return f"the user tapped View as the hidden browser opened, so {url} is on their screen. " + VIEWED
    hidden = state.get("hidden")
    if not isinstance(hidden, dict) or hidden.get("requestId") != request_id or not hidden.get("targetId"):
        return ended_message(state)
    _await_load(hidden["targetId"])
    return (
        f"opened {url} in the hidden browser; the user's screen did not change. They see \"Agent is browsing "
        f"{urlparse(url).hostname}\" with a View button that brings this page onto their screen as it is. "
        "The other browser_* tools act on this page now; call browser_close when you are done."
    )


def _visible_opened(state: dict | None, request_id: str, url: str) -> str:
    """What browser_show tells the agent once the app has answered its visible open, if it has."""
    if state is None:
        return (
            f"asked the app to open {url}; it has not answered yet (it reads requests while it is on screen or an "
            "agent is working). Call browser_status in a moment."
        )
    page = _off_screen_page(state, request_id)
    if page is not None:
        _await_load(page["targetId"])
        return f"opened {url} in the visible browser. " + _off_screen_note(state)
    if state.get("appOnScreen") is False:
        return (
            f"the user is not in the app, and {url} could not be opened off screen ('Let agents control this "
            "browser' is off, or the page did not start); it opens on their screen when they come back. Call "
            "browser_status to see when it is there."
        )
    # The app opens the Guest Browser just after it answers: wait for it, so the next tool finds its page.
    if _await_state(lambda s: bool(s.get("guestBrowserOpen") or s.get("visibleTargetId")), VISIBLE_READY_TIMEOUT) is None:
        return (
            f"the app took the request to open {url}, but the Guest Browser is not open yet (the app may be locked, "
            "or the user just left it); it opens when they are back in the app. Call browser_status to see when it is there."
        )
    return f"opened {url} in the Guest Browser on the user's screen"


NO_OWN_HIDDEN = "no hidden browser of this agent's is open"
# browser_close never closes the Guest Browser: the app cannot tell whether the user is reading, typing or
# signed in there, even on a page the agent opened, so closing it could take away what they are doing.
VISIBLE_IS_USERS = (
    "The Guest Browser on the user's screen is theirs to close: browser_close never closes it, even a page you "
    "opened, since they may be reading, typing or signed in there. Leave it as it is; to go on out of sight, "
    'call browser_show with mode "hidden" and a URL.'
)


def tool_close(args: dict) -> str:
    state = read_state()
    # Another agent's page is that agent's to close.
    if _own_hidden_request(state) is None:
        return _nothing_to_close(state or {})
    request_id = _write_command({"action": "close"})
    if _await_answer(request_id, CLOSE_TIMEOUT) is None:
        return "asked the app to close the hidden browser"
    return "closed the hidden browser"


def _nothing_to_close(state: dict) -> str:
    """What browser_close says with no hidden page of this agent's open: the visible browser is the user's."""
    viewed = state.get("viewedRequestId")
    if viewed is not None and viewed == _last_hidden_request and (state.get("guestBrowserOpen") or state.get("visibleTargetId")):
        return f"{NO_OWN_HIDDEN}: the user took its page onto their screen with View. {VISIBLE_IS_USERS}"
    if isinstance(state.get("offScreen"), dict):
        return (
            f"{NO_OWN_HIDDEN}. The visible browser's page waits off screen and moves onto the user's screen when "
            f"they come back to the app. {VISIBLE_IS_USERS}"
        )
    if state.get("guestBrowserOpen"):
        return f"{NO_OWN_HIDDEN}. {VISIBLE_IS_USERS}"
    return f"{NO_OWN_HIDDEN}, and the Guest Browser is not open: there is nothing to close"


def _describe_page(target: dict) -> str:
    return f"page: {target.get('url', '')} ({target.get('title', '')})"


NOT_LOOPBACK = (
    "only a page on this device (http://localhost:PORT or http://127.0.0.1:PORT) can be previewed in the "
    "chat; open any other page with browser_show"
)


def is_loopback_url(url) -> bool:
    """Whether [url] is an http(s) page served on this device, the only kind the chat previews."""
    if not is_web_url(url):
        return False
    host = (urllib.parse.urlsplit(url.strip()).hostname or "").lower()
    return host in ("localhost", "127.0.0.1", "::1")


def tool_preview(args: dict) -> str:
    url = args.get("url")
    if not is_loopback_url(url):
        return NOT_LOOPBACK
    url = url.strip()
    _write_command({"action": "preview", "url": url})
    return (
        f"requested the app to show {url} as an inline preview in the chat. It is the user's to look at: "
        "browser_navigate, browser_click and the other browser tools never drive it. browser_console, "
        'browser_network, browser_inspect and browser_check read it with target: "preview" once it is pinned '
        "and while the chat is on screen; to work on the page yourself, open it with browser_show."
    )


def _read_status() -> dict | None:
    """The handoff status the app last wrote: its "state" and the "requestId" it answers."""
    try:
        status = json.loads(STATUS_FILE.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return None
    return status if isinstance(status, dict) else None


def _command_waiting(request_id: str) -> bool:
    """Whether the command file still holds [request_id]: the app has not taken it, and no other request replaced it."""
    try:
        return json.loads(COMMAND_FILE.read_text(encoding="utf-8")).get("requestId") == request_id
    except (OSError, ValueError, AttributeError):
        return False


def _wait_for_socket(timeout: float) -> str | None:
    """The app builds the WebView just after browser_show returns, so give it a moment to appear."""
    deadline = time.monotonic() + timeout
    while True:
        name = _find_devtools_socket()
        if name is not None or time.monotonic() >= deadline:
            return name
        time.sleep(0.25)


HANDOFF_BACK = "the user handed the browser back; continue with the page as it is now"
HANDOFF_CANCELLED = "the user cancelled the handoff; do not continue with the page"
HANDOFF_SUPERSEDED = (
    "another handoff took the user's screen before they answered this one; do not continue with the page"
)
HANDOFF_POLL_S = 0.5
HANDOFF_TIMED_OUT = (
    "timed out waiting for the user to hand the browser back; ask them to finish and tap "
    '"Hand back to agent"'
)


def tool_handoff(args: dict) -> str:
    """Hand the open page to the user and block until they hand it back.

    This is the only way the agent can ask for something it must not do itself, signing in above
    all: the user operates the same visible WebView, then taps "Hand back to agent". The app and
    the agent share no memory, so the outcome travels through the status file.
    """
    # Stay below the MCP client's timeout (LocalRuntimeInstaller.BROWSER_MCP_TIMEOUT_MILLIS = 120 s)
    # so this tool's own timeout reply can reach the agent instead of the client killing the call.
    # Measured from here: the wait for the browser counts against it too.
    started = time.monotonic()
    timeout = max(1.0, min(float(args.get("timeout_s") or 90), 110.0))
    if _wait_for_socket(min(10.0, timeout)) is None:
        raise CdpError(NOT_REACHABLE)
    try:
        STATUS_FILE.unlink()
    except FileNotFoundError:
        pass
    except OSError as exc:
        # A leftover "agent" would make the next handoff return immediately, so never ignore this.
        raise CdpError(f"could not clear the previous handoff status: {exc}") from exc
    # The status names the handoff it answers: another agent's server shares the file, and its
    # answer must not end this call.
    # Only this agent's own hidden page is brought on screen for it; otherwise the page on screen is handed over.
    request_id = _write_command(_with_own_hidden({"action": "handoff"}))
    deadline = started + timeout
    shown = False
    while time.monotonic() < deadline:
        # The command file first: a command the app takes between the two reads still counts as
        # waiting, so the status read just after is judged as if the command were still there.
        waiting = _command_waiting(request_id)
        status = _read_status() or {}
        answering = status.get("requestId")
        if answering == request_id:
            shown = True
            if status.get("state") == "agent":
                return HANDOFF_BACK
            if status.get("state") == "dismissed":
                return HANDOFF_CANCELLED
        elif answering and (shown or not waiting):
            # Another request's status once this command has left the file. The app records a
            # handoff's `awaiting_user` before it removes the command, and never answers a replaced
            # handoff over a newer one's status, so a newer handoff took over: the app showed it, or
            # it replaced this command before the app took it. While this command still waits,
            # such a status is an earlier handoff's and is ignored, however long the app takes.
            return HANDOFF_SUPERSEDED
        time.sleep(HANDOFF_POLL_S)
    return HANDOFF_TIMED_OUT


def tool_status(args: dict) -> str:
    state = read_state()
    if chosen_mode(state) == "hidden":
        try:
            own_hidden_page(state)
        except CdpError as error:
            return f"active: hidden browser / {error}"
        label = "active: hidden browser (not on the user's screen)"
    elif state is not None and isinstance(state.get("offScreen"), dict):
        label = "active: visible browser (off screen until the user comes back to the app)"
    else:
        label = "active: visible browser (the Guest Browser on the user's screen)"
    if state is not None and state.get("appOnScreen") is False:
        label += "\nthe user is not in the app right now"
    preview = pinned_preview(state)
    if preview is not None:
        label += f"\npreview pinned in the chat: {preview.get('url', '')} (browser_console, browser_network, browser_inspect and browser_check read it with target=\"preview\")"
    name = _find_devtools_socket()
    if name is None:
        return f"{label}\nnot connected: {NOT_REACHABLE}"
    try:
        target = choose_page(CdpSession(name).list_targets(), state)
    except CdpError as error:
        return f"{label}\nconnected: {name} / {error}"
    if target is None:
        return f"{label}\nconnected: {name} / {NO_PAGE}"
    viewed = state is not None and state.get("ended") == "viewed" and target.get("id") == state.get("visibleTargetId")
    return f"{label}\nconnected: {name} / {_describe_page(target)}" + (f"\n{VIEWED}" if viewed else "")


def tool_navigate(args: dict) -> str:
    action = args.get("action")
    if action is not None:
        if args.get("url") is not None:
            return "pass a url or an action, not both"
        if action not in ("back", "forward", "reload"):
            return BAD_ACTION
        return _navigate_history(action)
    # The page runs inside the app: a file: or content: address could show the agent files the app
    # can read, and a javascript: one would run in whatever page is open.
    if not is_web_url(args.get("url")):
        return NOT_WEB_URL
    url = args["url"].strip()
    page = _session().open_page_session()
    try:
        leaving = mark_document(page)
        result = page.call("Page.navigate", url=url)
        if result.get("errorText"):
            return f"could not open {url}: {result['errorText']}"
        # A link to another part of the same page changes no document: nothing to wait for.
        if not result.get("loaderId"):
            return f"navigated to {url}"
        if wait_for_load(page, LOAD_TIMEOUT, leaving=leaving):
            return f"navigated to {url} (loaded)"
        return f"navigated to {url}; it is still loading after {LOAD_TIMEOUT:g} s, so browser_read may see part of it"
    finally:
        page.close()


STALE_REF = "that handle is gone from the page; call browser_read again for fresh ones"
NO_TARGET = "pass a handle from browser_read, or both x and y"
NOT_EDITABLE = "that element does not take typed text; pass the handle of an enabled text field"
# Focuses `el` only if it takes typed text, and confirms it got focus: otherwise Input.insertText
# would type into whatever field had focus before.
FOCUS_EDITABLE_JS = (
    "const types = ['button', 'submit', 'reset', 'checkbox', 'radio', 'file', 'image', 'hidden', 'range', 'color']; "
    "const editable = el.isContentEditable || el.tagName === 'TEXTAREA' || "
    "(el.tagName === 'INPUT' && !types.includes(el.type)); "
    "if (!editable || el.disabled || el.readOnly) return 'not editable'; "
    "el.focus(); return document.activeElement === el ? 'ok' : 'not editable';"
)


def tool_read(args: dict) -> str:
    page = _session().open_page_session()
    try:
        return format_outline(json.loads(str(_evaluate(page, READ_JS % READ_LIMIT))))
    finally:
        page.close()


# The screen's size in CSS px, as [width, height]: the layout viewport (the root's clientWidth and
# clientHeight; the body's in quirks mode), the space the page lays itself out in and the coordinates
# getBoundingClientRect and browser_click use. Not innerWidth/innerHeight: Chrome and Android WebView
# size those to the page zoomed all the way out, so on a page wider than the screen they come out up to
# 4 times too big (1536 for a 384 px screen).
_LAYOUT_JS = (
    "const root = document.compatMode === 'BackCompat' && document.body ? document.body : document.documentElement; "
    "let w = (root && root.clientWidth) || innerWidth || 0, h = (root && root.clientHeight) || innerHeight || 0; "
)
_LAYOUT_SIZE_JS = "(() => { " + _LAYOUT_JS + "return [Math.round(w), Math.round(h)]; })()"
# What is shown of it: smaller while the user has zoomed in (visualViewport). browser_scroll's default
# step uses this, so a scroll moves most of what is on screen and skips nothing.
_SHOWN_SIZE_JS = (
    "(() => { " + _LAYOUT_JS + "const vv = window.visualViewport; "
    "if (vv && vv.width > 0 && vv.height > 0) { w = Math.min(w, vv.width); h = Math.min(h, vv.height); } "
    "return [Math.round(w), Math.round(h)]; })()"
)

# Reads the CSS viewport and device pixel ratio, so screenshot pixels can be mapped to the CSS
# coordinates browser_click takes (screenshot pixels / devicePixelRatio = CSS pixels).
_VIEWPORT_EXPR = (
    "(() => { const [width, height] = " + _LAYOUT_SIZE_JS + "; "
    "return JSON.stringify({width: width, height: height, "
    "devicePixelRatio: window.devicePixelRatio || 1, scrollX: Math.round(window.scrollX), "
    "scrollY: Math.round(window.scrollY), "
    "scrollHeight: document.documentElement ? document.documentElement.scrollHeight : 0}); })()"
)


def _viewport(page: "_PageSession") -> dict:
    result = page.call("Runtime.evaluate", expression=_VIEWPORT_EXPR, returnByValue=True)
    try:
        info = json.loads(result.get("result", {}).get("value") or "{}")
    except (TypeError, ValueError):
        info = {}
    return info if isinstance(info, dict) else {}


def _viewport_line(info: dict) -> str:
    if not info:
        return "viewport: unknown"
    return (
        f"viewport: {info.get('width')}x{info.get('height')} CSS px, "
        f"devicePixelRatio {info.get('devicePixelRatio')}, "
        f"scroll {info.get('scrollX')},{info.get('scrollY')} of height {info.get('scrollHeight')} "
        "(browser_click takes CSS px: screenshot px / devicePixelRatio)"
    )


# Hit-tests through open shadow roots and clicks the innermost element, so a web component's inner
# control is clicked instead of its host element.
_DEEP_CLICK_EXPR = (
    "(() => { let el = document.elementFromPoint(%f, %f); "
    "while (el && el.shadowRoot) { const inner = el.shadowRoot.elementFromPoint(%f, %f); "
    "if (!inner || inner === el) break; el = inner; } "
    "if (!el) return null; el.click(); "
    "const label = (el.getAttribute('aria-label') || el.innerText || el.value || '').trim().slice(0, 60); "
    "const name = el.tagName + (el.id ? '#' + el.id : '') + (label ? ' \"' + label + '\"' : ''); "
    # Whether anything there takes a click: a point on a page's empty space hits its body or a paragraph.
    "const active = el.closest('a[href], button, input, select, textarea, label, summary, [role=button], [role=link], "
    "[role=checkbox], [role=tab], [role=menuitem], [role=option], [onclick], [contenteditable=\"\"], [contenteditable=true], [tabindex]'); "
    "const listens = active || getComputedStyle(el).cursor === 'pointer'; "
    "return name + (listens ? '' : ' (no link, button or field there; it may not react to a click)'); })()"
)


def tool_history(args: dict) -> str:
    action = str(args.get("action", ""))
    expressions = {
        "back": "history.back()",
        "forward": "history.forward()",
        "reload": "location.reload()",
    }
    expr = expressions.get(action)
    if expr is None:
        return "unsupported action: use back, forward or reload"
    page = _session().open_page_session()
    try:
        page.call("Runtime.evaluate", expression=expr)
        return f"{action} requested; call browser_status to see the page it landed on, or use browser_navigate with action, which waits for the page to load"
    finally:
        page.close()


def tool_click(args: dict) -> str:
    if args.get("ref") is None and (args.get("x") is None or args.get("y") is None):
        return NO_TARGET
    page = _session().open_page_session()
    try:
        if args.get("ref") is not None:
            value = _evaluate(page, ref_expression(args["ref"], "el.click(); return el.tagName;"))
            return STALE_REF if value == "stale" else f"clicked: {value}"
        x = float(args["x"])
        y = float(args["y"])
        info = _viewport(page)
        if args.get("coordinate_space") == "screenshot":
            ratio = float(info.get("devicePixelRatio") or 1)
            x, y = x / ratio, y / ratio
        width = float(info.get("width") or 0)
        height = float(info.get("height") or 0)
        if width and height and not (0 <= x < width and 0 <= y < height):
            return (
                f"no element: ({x:g}, {y:g}) is outside the visible viewport. "
                "Use browser_scroll to bring the target into view. " + _viewport_line(info)
            )
        target = _evaluate(page, _DEEP_CLICK_EXPR % (x, y, x, y))
        if not target:
            return f"no element at ({x:g}, {y:g}). " + _viewport_line(info)
        return f"clicked: {target}"
    finally:
        page.close()


PASSWORD_REFUSED = (
    "refused: that is a password field. Ask the user to type their own password, or call browser_handoff "
    "so they can."
)
# Whether the focused element takes a password: credentials are the user's to type.
FOCUSED_PASSWORD_JS = (
    "(() => { const el = document.activeElement; "
    "return !!el && (el.type === 'password' || "
    "el.autocomplete === 'current-password' || el.autocomplete === 'new-password'); })()"
)


def tool_type(args: dict) -> str:
    page = _session().open_page_session()
    try:
        if args.get("ref") is not None:
            state = _evaluate(page, ref_expression(args["ref"], FOCUS_EDITABLE_JS))
            if state == "stale":
                return STALE_REF
            if state != "ok":
                return NOT_EDITABLE
        else:
            page.call("Runtime.evaluate", expression="document.activeElement && document.activeElement.focus()")
        # A password field means the agent should have handed the page over instead of filling it in.
        if _evaluate(page, FOCUSED_PASSWORD_JS):
            return PASSWORD_REFUSED
        page.call("Input.insertText", text=args["text"])
        return "typed"
    finally:
        page.close()


# The page's visible text, or one element's, with runs of blanks and blank lines folded. Also the text that
# is in the page but not shown (collapsed sections, closed <details>, display: none), read from its text
# nodes, leaving out scripts and styles: given back instead when asked, otherwise only counted, so the
# agent learns how much it is not seeing.
TEXT_JS = r"""(() => {
  const ref = %s, includeHidden = %s;
  const root = ref === null ? document.body : document.querySelector('[data-andcode-ref="' + ref + '"]');
  if (!root) return null;
  const fold = (raw) => String(raw || '')
    .replace(/[ \t ]+/g, ' ').replace(/ *\n */g, '\n').replace(/\n{3,}/g, '\n\n').trim();
  const shown = fold(root.innerText || root.textContent || '');
  const skip = /^(SCRIPT|STYLE|NOSCRIPT|TEMPLATE|TEXTAREA)$/;
  const block = /^(ADDRESS|ARTICLE|ASIDE|BLOCKQUOTE|BR|DD|DETAILS|DIV|DL|DT|FIELDSET|FIGCAPTION|FIGURE|FOOTER|FORM|H[1-6]|HEADER|HR|LI|MAIN|NAV|OL|P|PRE|SECTION|SUMMARY|TABLE|TR|UL)$/;
  const parts = [];
  const walk = (node) => {
    for (let child = node.firstChild; child; child = child.nextSibling) {
      if (child.nodeType === 3) parts.push(child.nodeValue);
      else if (child.nodeType === 1 && !skip.test(String(child.tagName).toUpperCase())) {
        const isBlock = block.test(String(child.tagName).toUpperCase());
        if (isBlock) parts.push('\n');
        walk(child);
        if (isBlock) parts.push('\n');
      }
    }
  };
  if (root.nodeType === 1) walk(root);
  const all = fold(parts.join(''));
  return JSON.stringify({ url: location.href, title: document.title, text: includeHidden ? all : shown,
                          hidden: Math.max(0, all.length - shown.length), total: all.length });
})()"""
TEXT_LIMIT = 6000
TEXT_MAX = 20000
BAD_OFFSET = "offset must be a whole number, 0 or more: the one browser_text gave for the next part"
BAD_MAX_CHARS = "max_chars must be a whole number of characters"


def _whole_number(raw: object, default: int, message: str) -> int:
    if raw is None:
        return default
    if isinstance(raw, bool) or not isinstance(raw, (int, float)) or raw != int(raw):
        raise ValueError(message)
    return int(raw)


# Text not shown is mentioned once it is a fair share of the page, so a page with a few hidden menus says nothing.
HIDDEN_TEXT_MIN = 200
HIDDEN_TEXT_SHARE = 0.2


def tool_text(args: dict) -> str:
    ref = args.get("ref")
    ref_js = "null" if ref is None else str(_handle(ref))
    include_hidden = args.get("include_hidden") is True
    offset = _whole_number(args.get("offset"), 0, BAD_OFFSET)
    if offset < 0:
        return BAD_OFFSET
    limit = min(max(_whole_number(args.get("max_chars"), TEXT_LIMIT, BAD_MAX_CHARS), 200), TEXT_MAX)
    page = _session().open_page_session()
    try:
        raw = _evaluate(page, TEXT_JS % (ref_js, "true" if include_hidden else "false"))
    finally:
        page.close()
    if raw is None:
        return STALE_REF if ref is not None else "the page has nothing to read yet; call browser_wait_for, then try again"
    return "\n".join(_text_lines(json.loads(str(raw)), offset, limit, include_hidden))


def _text_lines(data: dict, offset: int, limit: int, include_hidden: bool) -> list[str]:
    """browser_text's reply: the title line, the part of the text asked for, and notes on what is left."""
    text = data.get("text", "")
    part = text[offset : offset + limit]
    head = f"{data.get('title', '')} - {data.get('url', '')}" + (" (hidden text included)" if include_hidden else "")
    lines = [head, part if text else ("(no text)" if include_hidden else "(no visible text)")]
    rest = len(text) - offset - len(part)
    if rest > 0:
        more = ", include_hidden: true" if include_hidden else ""
        lines.append(f"... {rest} more characters; call browser_text with offset={offset + len(part)}{more} for the next part")
    if not include_hidden and _much_hidden(data.get("hidden") or 0, data.get("total") or 0):
        lines.append(
            f"... {data['hidden']} of the {data['total']} characters of text here are not shown (collapsed sections, "
            "closed <details>, display: none), so they are not above; call browser_text with include_hidden: true to "
            "read them too, or tap what expands them"
        )
    return lines


def _much_hidden(hidden: int, total: int) -> bool:
    """Whether enough of a page's text is not shown to say so: at least 200 characters and a fifth of it."""
    return hidden >= HIDDEN_TEXT_MIN and hidden >= HIDDEN_TEXT_SHARE * total


# Whether each of two texts is on the page now.
WAIT_JS = "(() => { const t = document.body ? document.body.innerText : ''; return [t.includes(%s), t.includes(%s)]; })()"
WAIT_TIMEOUT = 10.0
WAIT_MAX = 60.0
WAIT_POLL_S = 0.25
BAD_WAIT_TEXT = "text and text_gone must be non-empty strings"


def tool_wait_for(args: dict) -> str:
    text = args.get("text")
    gone = args.get("text_gone")
    if any(value is not None and (not isinstance(value, str) or not value) for value in (text, gone)):
        return BAD_WAIT_TEXT
    try:
        asked = args.get("timeout_s")
        timeout = min(max(float(WAIT_TIMEOUT if asked is None else asked), 0.0), WAIT_MAX)
    except (TypeError, ValueError):
        return "timeout_s must be a number of seconds"
    page = _session().open_page_session()
    try:
        if text is None and gone is None:
            if wait_for_load(page, timeout):
                return "the page has loaded"
            return f"the page is still loading after {timeout:g} s"
        deadline = time.monotonic() + timeout
        while True:
            try:
                found = _evaluate(page, WAIT_JS % (json.dumps(text or ""), json.dumps(gone or "")))
            except PageGone:
                raise
            except CdpError:
                # Between documents there is nothing to look at yet.
                found = None
            if isinstance(found, list) and len(found) == 2:
                if (text is None or found[0]) and (gone is None or not found[1]):
                    said = [f'"{text}" is on the page'] if text is not None else []
                    said += [f'"{gone}" is gone from the page'] if gone is not None else []
                    return " and ".join(said)
            if time.monotonic() >= deadline:
                waited = [f'"{text}" to appear'] if text is not None else []
                waited += [f'"{gone}" to go'] if gone is not None else []
                return f"timed out after {timeout:g} s waiting for " + " and ".join(waited)
            time.sleep(WAIT_POLL_S)
    finally:
        page.close()


HISTORY_STEPS = {"back": -1, "forward": 1}
BAD_ACTION = 'action must be "back", "forward" or "reload"; or pass a url instead'


def _navigate_history(action: str) -> str:
    page = _session().open_page_session()
    try:
        leaving = mark_document(page)
        same_document_url = None
        if action == "reload":
            page.call("Page.reload")
        else:
            history = page.call("Page.getNavigationHistory")
            entries = history.get("entries") or []
            now = int(history.get("currentIndex", 0))
            index = now + HISTORY_STEPS[action]
            # The hidden browser's blank start page is not a page of its own.
            if not 0 <= index < len(entries) or str(entries[index].get("url", "")).startswith(HIDDEN_MARKER_PREFIX):
                return f"there is no page to go {action} to"
            entry = entries[index]
            page.call("Page.navigateToHistoryEntry", entryId=entry["id"])
            current = entries[now] if 0 <= now < len(entries) else {}
            # Only an entry at another address tells a move within the document apart from not having moved yet.
            if entry.get("url") != current.get("url"):
                same_document_url = entry.get("url")
        loaded = wait_for_load(page, LOAD_TIMEOUT, leaving=leaving, same_document_url=same_document_url)
        try:
            where = _evaluate(page, "location.href")
        except PageGone:
            raise
        except CdpError:
            where = same_document_url or "the page"
        done = f"reloaded {where}" if action == "reload" else f"went {action} to {where}"
        return done + (" (loaded)" if loaded else f"; it is still loading after {LOAD_TIMEOUT:g} s")
    finally:
        page.close()


# Chooses the <select> option(s) labelled or valued as [wanted], as a person picking them would.
SELECT_JS = (
    "if (el.tagName !== 'SELECT') return {error: 'not a select'}; "
    "if (el.disabled) return {error: 'disabled'}; "
    "const wanted = %s; const label = (o) => (o.label || o.text || '').trim(); "
    "if (!el.multiple && wanted.length > 1) return {error: 'single'}; "
    "const picked = Array.from(el.options).filter((o) => wanted.includes(o.value) || wanted.includes(label(o))); "
    "if (!picked.length) return {error: 'no option', options: Array.from(el.options).slice(0, 40).map((o) => label(o) || o.value), more: Math.max(0, el.options.length - 40)}; "
    "const chosen = el.multiple ? picked : picked.slice(0, 1); "
    "for (const o of el.options) o.selected = chosen.includes(o); "
    "el.dispatchEvent(new Event('input', {bubbles: true})); el.dispatchEvent(new Event('change', {bubbles: true})); "
    "return {picked: chosen.map((o) => label(o) || o.value)};"
)
NOT_A_SELECT = (
    "that element is not a drop-down (<select>); for a list made of other elements, open it with browser_click "
    "and click the option"
)


def _wanted_options(args: dict) -> list[str] | str:
    values = args.get("values")
    if values is None:
        values = [args.get("value")]
    if not isinstance(values, list) or not values or not all(isinstance(v, (str, int, float)) and not isinstance(v, bool) for v in values):
        return "pass value (an option's label or value), or values for a list that takes several"
    return [str(v) for v in values]


def _select(page: "_PageSession", ref: object, wanted: list[str]) -> str:
    result = _evaluate(page, ref_expression(ref, SELECT_JS % json.dumps(wanted)))
    if result == "stale":
        return STALE_REF
    if not isinstance(result, dict):
        return "the drop-down did not answer"
    error = result.get("error")
    if error == "not a select":
        return NOT_A_SELECT
    if error == "disabled":
        return "that drop-down is disabled"
    if error == "single":
        return f"that drop-down takes one option, and {len(wanted)} were given; nothing was chosen. Pass value with the one you want"
    if error == "no option":
        more = result.get("more") or 0
        listed = ", ".join(f'"{o}"' for o in result.get("options", []))
        return "no option matches; it offers: " + listed + (f" ... {more} more not shown" if more else "")
    return "selected: " + ", ".join(f'"{o}"' for o in result.get("picked", []))


def tool_select(args: dict) -> str:
    if args.get("ref") is None:
        return "pass the drop-down's handle from browser_read"
    wanted = _wanted_options(args)
    if isinstance(wanted, str):
        return wanted
    page = _session().open_page_session()
    try:
        return _select(page, args["ref"], wanted)
    finally:
        page.close()


# What kind of field an element is, for browser_fill_form.
FIELD_KIND_JS = (
    "const type = (el.type || '').toLowerCase(); const role = el.getAttribute('role') || ''; "
    "if (type === 'password' || el.autocomplete === 'current-password' || el.autocomplete === 'new-password') return 'password'; "
    "if (el.disabled || el.readOnly || el.getAttribute('aria-disabled') === 'true') return 'disabled'; "
    "if (el.tagName === 'SELECT') return 'select'; "
    "if (['checkbox', 'radio'].includes(type) || ['checkbox', 'radio', 'switch'].includes(role)) return 'check'; "
    "if (el.tagName === 'INPUT' && ['date', 'time', 'datetime-local', 'month', 'week', 'range', 'color'].includes(type)) return 'value'; "
    "const plain = ['button', 'submit', 'reset', 'file', 'image', 'hidden']; "
    "if (el.isContentEditable || el.tagName === 'TEXTAREA' || (el.tagName === 'INPUT' && !plain.includes(type))) return 'text'; "
    "return 'other';"
)
# Ticks or unticks a checkbox, radio button or switch by clicking it, as a person would.
CHECK_JS = (
    "const want = %s; const on = () => (el.type === 'checkbox' || el.type === 'radio') ? el.checked : el.getAttribute('aria-checked') === 'true'; "
    "if (on() !== want) el.click(); return on() === want ? 'ok' : 'unchanged';"
)
# Focuses a text field and selects what is in it, so the text inserted next replaces it.
FOCUS_ALL_JS = (
    "el.focus(); if (document.activeElement !== el && !el.contains(document.activeElement)) return 'not focused'; "
    "if (el.isContentEditable) { const range = document.createRange(); range.selectNodeContents(el); "
    "const selection = getSelection(); selection.removeAllRanges(); selection.addRange(range); } "
    "else if (el.select) { el.select(); } return 'ok';"
)
# Sets a date, time, range or colour field the way its own picker would.
SET_VALUE_JS = (
    "const value = %s; Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set.call(el, value); "
    "el.dispatchEvent(new Event('input', {bubbles: true})); el.dispatchEvent(new Event('change', {bubbles: true})); "
    "return el.value === value ? 'ok' : 'rejected';"
)
FILL_LIMIT = 30
BAD_FIELDS = 'fields must be a list of {"ref": handle, "value": text, or true/false for a checkbox}'


def _fill_one(page: "_PageSession", ref: object, kind: str, value: object) -> str:
    if kind == "check":
        if not isinstance(value, bool):
            return "pass true or false for a checkbox, radio button or switch"
        state = _evaluate(page, ref_expression(ref, CHECK_JS % json.dumps(value)))
        return {"ok": "checked" if value else "unchecked", "stale": STALE_REF}.get(str(state), "it did not change (a radio button is unset by choosing another)")
    if isinstance(value, bool) or not isinstance(value, (str, int, float)):
        return "pass text for this field"
    text = str(value)
    if kind == "select":
        return _select(page, ref, [text])
    if kind == "value":
        state = _evaluate(page, ref_expression(ref, SET_VALUE_JS % json.dumps(text)))
        return {"ok": "set", "stale": STALE_REF}.get(str(state), f'the field did not take "{text}"')
    state = _evaluate(page, ref_expression(ref, FOCUS_ALL_JS))
    if state != "ok":
        return STALE_REF if state == "stale" else NOT_EDITABLE
    # As browser_type: a field may turn into a password field, or pass focus to one, as it is focused.
    if _evaluate(page, FOCUSED_PASSWORD_JS):
        return PASSWORD_REFUSED
    if text:
        page.call("Input.insertText", text=text)
    else:
        page.call("Runtime.evaluate", expression="document.execCommand('delete')")
    return "filled"


def tool_fill_form(args: dict) -> str:
    fields = args.get("fields")
    if not isinstance(fields, list) or not fields or not all(isinstance(f, dict) and "ref" in f and "value" in f for f in fields):
        return BAD_FIELDS
    if len(fields) > FILL_LIMIT:
        return f"at most {FILL_LIMIT} fields at a time"
    refs = [_handle(field["ref"]) for field in fields]
    page = _session().open_page_session()
    try:
        # Every field is looked at before any is touched, so a password field among them stops them all.
        kinds = [_evaluate(page, ref_expression(ref, FIELD_KIND_JS)) for ref in refs]
        if "password" in kinds:
            return PASSWORD_REFUSED
        lines = []
        for ref, kind, field in zip(refs, kinds, fields):
            if kind == "stale":
                outcome = STALE_REF
            elif kind == "disabled":
                outcome = "that field is disabled or read-only"
            elif kind == "other":
                outcome = "that element is not a field; use browser_click for buttons and links"
            else:
                outcome = _fill_one(page, ref, kind, field["value"])
            lines.append(f"[{ref}] {outcome}")
            if outcome == PASSWORD_REFUSED:
                lines.append("the fields after it were not touched")
                break
        return "\n".join(lines)
    finally:
        page.close()


def _find_file_input(page: "_PageSession", selector: str) -> str | None:
    page.call("DOM.enable")
    result = page.call(
        "Runtime.evaluate",
        expression=f"(() => document.querySelector({json.dumps(selector)}))()",
        returnByValue=False,
        objectGroup="upload",
    )
    obj = result.get("result", {})
    if "objectId" not in obj or obj.get("subtype") in ("null", "undefined"):
        return None
    return obj["objectId"]


UPLOAD_ROOTS = ("/sdcard", "/storage")


def upload_path(raw) -> str:
    """The real path of a device-storage file to attach, or a CdpError saying why it is not one."""
    if not isinstance(raw, str) or not raw.strip():
        raise CdpError("pass the path of a file under /sdcard or /storage")
    path = os.path.realpath(os.path.expanduser(raw.strip()))
    if not any(path == root or path.startswith(root + os.sep) for root in UPLOAD_ROOTS):
        raise CdpError("attaching is limited to device storage under /sdcard or /storage")
    if not os.path.isfile(path):
        raise CdpError(f"no such file: {path}")
    return path


def tool_upload(args: dict) -> str:
    """Attach a file from device storage to the page's file input without the Android picker.

    The WebView process reads the file itself, so the path must be one it can open: device storage
    under /sdcard or /storage, which holds no links. Best effort: only an input reachable from
    document.querySelector is found; pass click_selector for a picker the site creates lazily. The
    file chooser dialog is intercepted so clicking such a button does not open the native chooser.
    """
    path = upload_path(args.get("path"))
    selector = args.get("selector") or "input[type=file]"
    click_selector = args.get("click_selector")
    page = _session().open_page_session()
    try:
        try:
            page.call("Page.setInterceptFileChooserDialog", enabled=True)
        except PageGone:
            raise
        except CdpError:
            pass
        object_id = _find_file_input(page, selector)
        if object_id is None and click_selector:
            page.call(
                "Runtime.evaluate",
                expression=(
                    f"(() => {{ const el = document.querySelector({json.dumps(click_selector)}); "
                    "if (el) el.click(); return !!el; })()"
                ),
                returnByValue=True,
                userGesture=True,
            )
            time.sleep(0.5)
            object_id = _find_file_input(page, selector)
        if object_id is None:
            raise CdpError(
                "no file input found: pass the site's button as click_selector, or click the "
                "upload button yourself and retry with a selector that matches the hidden input"
            )
        page.call("DOM.setFileInputFiles", files=[path], objectId=object_id)
        return f"attached {os.path.basename(path)} to {selector}"
    finally:
        # The page is closed whatever the clean-up runs into: an open session holds the WebView's
        # only DevTools connection for this tool.
        try:
            page.call("Page.setInterceptFileChooserDialog", enabled=False)
        except (CdpError, OSError):
            pass
        finally:
            page.close()


# Reads the page agent's log (assets/devtools/andcode-devtools.js): console lines, uncaught errors,
# failed loads and failed requests, after a cursor. The page agent starts again after a navigation,
# so a cursor names the page it came from as well as the position ("<page>:<position>").
CONSOLE_JS = "(() => { const d = window.__andcodeDT; return d && d.agentLog ? d.agentLog(%d, %s) : null; })()"
CONSOLE_LIMIT = 100
CONSOLE_LINE_LIMIT = 400
NO_AGENT_LOG = (
    "this page has no log to read: it is an error page or a file the browser shows itself (a PDF, "
    "an image), or it has not started loading"
)
BAD_SINCE = "since must be the next value from an earlier browser_console reply"


def parse_since(raw: object) -> tuple[str | None, int] | None:
    """(page, position) from a cursor like "k3x9:40", or a bare position; None when it is neither."""
    if raw is None or raw == "":
        return None, 0
    if isinstance(raw, bool):
        return None
    if isinstance(raw, (int, float)):
        if not math.isfinite(raw) or raw != int(raw) or raw < 0:
            return None
        return None, int(raw)
    if isinstance(raw, str):
        page, _, position = raw.strip().rpartition(":")
        if not (position.isascii() and position.isdigit()):
            return None
        return (page or None), int(position)
    return None


def _clip_line(text: str) -> str:
    return text if len(text) <= CONSOLE_LINE_LIMIT else text[:CONSOLE_LINE_LIMIT] + f"... ({len(text)} chars)"


def format_console(data: dict, since: int, limit: int = CONSOLE_LIMIT) -> str:
    """One line per entry, newest last, then the cursor to pass as since next time."""
    entries = data.get("entries") or []
    lines = [str(data.get("url", ""))]
    if data.get("reset"):
        lines.append("the page changed since that cursor (a navigation or reload); this is the new page's log")
    if data.get("dropped"):
        lines.append(f"... {data['dropped']} older entries were dropped to keep the log short")
    hidden = len(entries) - limit
    if hidden > 0:
        lines.append(f"... {hidden} earlier {'entry is' if hidden == 1 else 'entries are'} not shown")
    for entry in entries[-limit:]:
        line = f"[{entry.get('kind', '')}] {entry.get('text', '')}"
        if entry.get("source"):
            line += f" ({entry['source']})"
        lines.append(_clip_line(line))
        stack = [frame.strip() for frame in str(entry.get("stack") or "").splitlines()[1:4] if frame.strip()]
        lines.extend(f"    {_clip_line(frame)}" for frame in stack)
    if not entries:
        fresh = since and not data.get("reset")
        lines.append("no console messages, errors or failed requests" + (" since the last read" if fresh else ""))
    cursor = f"{data.get('doc', '')}:{data.get('next', since)}"
    lines.append(f"next: {cursor} (pass since={cursor} to read only what comes after this)")
    return "\n".join(lines)


def tool_console(args: dict) -> str:
    if bad_target(args):
        return BAD_TARGET
    cursor = parse_since(args.get("since"))
    if cursor is None:
        return BAD_SINCE
    page_id, since = cursor
    page = open_target_session(args)
    try:
        value = _evaluate(page, CONSOLE_JS % (since, json.dumps(page_id)))
    finally:
        page.close()
    if value is None:
        return NO_AGENT_LOG
    data = json.loads(str(value))
    return format_console(data, 0 if data.get("reset") else since)


# ---- The chat's pinned preview ---------------------------------------------------------------
#
# browser_console, browser_network, browser_inspect and browser_check also read the dev server preview
# pinned in the chat (target="preview"), which the other browser tools never drive (browser_check only
# reloads it, as the preview itself does when files change). The app names the preview in
# the state file ("preview": {"id", "url"}) and sets window.__andcodePreviewId in it; the page whose
# id matches is the one read, so a Guest Browser tab on the same localhost URL is never taken for it.
TARGETS = ("browser", "preview")
BAD_TARGET = 'target must be "browser" (the active browser, the default) or "preview" (the dev server preview pinned in the chat)'
NO_PREVIEW = "no preview is pinned in the chat; show one with browser_preview first"
PREVIEW_NOT_SHOWN = (
    "the chat's preview is not on screen (the user is in another screen, or left the app), so it "
    "cannot be read now; try again once the chat shows it"
)
PREVIEW_NOT_REACHABLE = (
    "the chat's preview cannot be read: AndCode is not running, or agent browser control is off in "
    "Settings"
)
PREVIEW_GONE = "the chat's preview went away (the user closed it or left the chat) while it was being read"
PREVIEW_ID_JS = "(() => { try { return window.__andcodePreviewId || null; } catch (e) { return null; } })()"


def pinned_preview(state: dict | None) -> dict | None:
    """The preview the app says is pinned in the chat ({"id", "url"}), or None."""
    preview = state.get("preview") if isinstance(state, dict) else None
    if isinstance(preview, dict) and isinstance(preview.get("id"), str) and preview["id"]:
        return preview
    return None


def preview_candidates(targets: list[dict], preview: dict) -> list[dict]:
    """Pages that could be the preview (served on this device), the one at its URL first."""
    pages = [
        t
        for t in targets
        if t.get("type") in ("document", "page") and (_is_inline_preview(t) or is_loopback_url(t.get("url")))
    ]
    wanted = str(preview.get("url") or "").rstrip("/")
    return sorted(pages, key=lambda t: str(t.get("url") or "").rstrip("/") != wanted)


def open_preview_session() -> "_PageSession":
    preview = pinned_preview(read_state())
    if preview is None:
        raise CdpError(NO_PREVIEW)
    name = _find_devtools_socket()
    if name is None:
        raise CdpError(PREVIEW_NOT_REACHABLE)
    cdp = CdpSession(name)
    for target in preview_candidates(cdp.list_targets(), preview):
        try:
            page = cdp.open_target(target, PREVIEW_GONE)
        except CdpError:
            continue
        try:
            if _evaluate(page, PREVIEW_ID_JS) == preview["id"]:
                return page
        except CdpError:
            pass
        page.close()
    raise CdpError(PREVIEW_NOT_SHOWN)


def bad_target(args: dict) -> str | None:
    return None if (args.get("target") or "browser") in TARGETS else BAD_TARGET


def open_target_session(args: dict) -> "_PageSession":
    """The page a read-only debugging tool reads: the active browser's, or the chat's preview."""
    if bad_target(args):
        raise CdpError(BAD_TARGET)
    if args.get("target") == "preview":
        return open_preview_session()
    return _session().open_page_session()


def _human_size(size: object) -> str:
    # 0 is what the browser reports for a file it took from its cache, not an empty one.
    if not isinstance(size, (int, float)) or isinstance(size, bool) or size <= 0:
        return ""
    if size < 1024:
        return f"{int(size)} B"
    if size < 1024 * 1024:
        return f"{size / 1024:.1f} kB"
    return f"{size / (1024 * 1024):.1f} MB"


def _short_url(url: str, page_url: str) -> str:
    """[url] without the page's own scheme and host, which every same-site request repeats."""
    page = urllib.parse.urlsplit(page_url or "")
    mine = urllib.parse.urlsplit(url or "")
    if page.scheme and mine.scheme == page.scheme and mine.netloc == page.netloc and url.startswith(f"{page.scheme}://{page.netloc}/"):
        return url[len(page.scheme) + 3 + len(page.netloc):]
    return url


# ---- browser_network ----------------------------------------------------------------------------

NETWORK_JS = (
    "(() => { const d = window.__andcodeDT; "
    "return d && d.agentNetwork ? d.agentNetwork(%d, %s, %s) : null; })()"
)
REQUEST_JS = "(() => { const d = window.__andcodeDT; return d && d.agentRequest ? d.agentRequest(%d, %s) : null; })()"
NETWORK_LIMIT = 50
NETWORK_MAX_LIMIT = 200
NETWORK_KINDS = ("fetch", "xhr", "websocket", "beacon", "resource")
DETAIL_CHARS = 6000
DETAIL_MAX_CHARS = 20000
BAD_NETWORK_SINCE = "since must be the next value from an earlier browser_network reply"
BAD_KIND = "type must be one of: " + ", ".join(NETWORK_KINDS)
BAD_REQUEST_ID = "id must be a request number (#N) from a browser_network list"
NO_AGENT_NETWORK = (
    "this page has no request log to read: it is an error page or a file the browser shows itself, "
    "it has not started loading, or AndCode has not been updated in this page since it loaded"
)


def _status_text(entry: dict) -> str:
    state = entry.get("state")
    if state == "pending":
        return "pending"
    if state == "aborted":
        return "aborted"
    if state == "failed":
        return "failed: " + str(entry.get("error") or "no answer")
    if entry.get("kind") == "beacon":
        return "queued (the browser never shows a beacon's answer)"
    status = entry.get("status")
    if entry.get("resource") and not status:
        return "loaded" + (" from cache" if entry.get("cached") else "")
    text = f"{status} {entry.get('statusText') or ''}".strip() if status is not None else "done"
    if state == "closed":
        text = "closed"
    if entry.get("cached"):
        text += " (cache)"
    return text


def format_network_line(entry: dict, page_url: str) -> str:
    kind = entry.get("kind") or ""
    parts = [f"#{entry.get('id')} {kind} {entry.get('method') or 'GET'} {_short_url(str(entry.get('url') or ''), page_url)}"]
    parts.append("-> " + _status_text(entry))
    extra = []
    if isinstance(entry.get("duration"), (int, float)) and entry.get("state") != "pending":
        extra.append(f"{entry['duration']} ms")
    size = _human_size(entry.get("size"))
    if size:
        extra.append(size)
    mime = str(entry.get("mime") or "").split(";")[0].strip()
    if mime:
        extra.append(mime)
    if entry.get("frames"):
        extra.append(f"{entry['frames']} frames")
    line = " ".join(parts) + (f" ({', '.join(extra)})" if extra else "")
    return _clip_line(line)


def format_network(data: dict, since: int, limit: int = NETWORK_LIMIT, filtered: bool = False) -> str:
    """One line per request, oldest first, then the cursor to pass as since next time."""
    entries = data.get("entries") or []
    page_url = str(data.get("url", ""))
    lines = [page_url]
    if data.get("reset"):
        lines.append("the page changed since that cursor (a navigation or reload); these are the new page's requests")
    if data.get("dropped"):
        lines.append(f"... {data['dropped']} older requests were dropped to keep the log short")
    hidden = len(entries) - limit
    if hidden > 0:
        lines.append(f"... {hidden} earlier {'request is' if hidden == 1 else 'requests are'} not shown (raise limit, or narrow with filter or type)")
    lines.extend(format_network_line(entry, page_url) for entry in entries[-limit:])
    if not entries:
        fresh = since and not data.get("reset")
        what = "no requests match" if filtered else "no requests"
        lines.append(what + (" since the last read" if fresh else ""))
    else:
        lines.append("pass id=<number> for one request's headers, body and timing")
    cursor = f"{data.get('doc', '')}:{data.get('next', since)}"
    lines.append(f"next: {cursor} (pass since={cursor} to read only what comes after this)")
    return "\n".join(lines)


def _clip_block(text: str, budget: int) -> tuple[str, bool]:
    if len(text) <= budget:
        return text, False
    return text[:budget], True


def _pretty_body(body: str, mime: str) -> str:
    """A JSON body on one line is re-indented, so a nested field can be read; anything else as sent."""
    stripped = body.strip()
    if ("json" in mime or stripped[:1] in "{[") and len(stripped) < 200_000:
        try:
            return json.dumps(json.loads(stripped), indent=1, ensure_ascii=False)
        except ValueError:
            pass
    return body


def format_request(data: dict, max_chars: int = DETAIL_CHARS) -> str:
    """One request in full: what was asked, what came back, then headers and bodies within max_chars."""
    head = [f"#{data.get('id')} {data.get('kind', '')} {data.get('method') or 'GET'} {data.get('url', '')}"]
    head.append("status: " + _status_text(data))
    timing = []
    if isinstance(data.get("duration"), (int, float)) and data.get("state") != "pending":
        timing.append(f"{data['duration']} ms")
    if _human_size(data.get("size")):
        timing.append(_human_size(data.get("size")))
    if data.get("mime"):
        timing.append(str(data["mime"]))
    if timing:
        head.append("took: " + ", ".join(timing))
    if data.get("finalUrl"):
        head.append(f"{'redirected' if data.get('redirected') else 'answered'} from: {data['finalUrl']}")
    if data.get("resource"):
        head.append("(a file the page loaded: the browser shows its timing only, not its headers or body)")
    budget = max_chars
    cut = False
    sections: list[str] = []

    def add(title: str, text: str) -> None:
        nonlocal budget, cut
        if budget <= 0:
            cut = True
            return
        block, clipped = _clip_block(text, budget)
        budget -= len(block)
        cut = cut or clipped
        sections.append(title + "\n" + "\n".join("  " + line for line in block.splitlines() or [""]))

    def headers(pairs: object) -> str:
        return "\n".join(f"{name}: {value}" for name, value in (pairs or []) if isinstance(name, str))

    if data.get("reqHeaders"):
        add("request headers:", headers(data["reqHeaders"]))
    if data.get("reqBody"):
        add("request body:", _pretty_body(str(data["reqBody"]), ""))
    if data.get("resHeaders"):
        add("response headers:", headers(data["resHeaders"]))
    if data.get("resBody"):
        add("response body:", _pretty_body(str(data["resBody"]), str(data.get("mime") or "")))
    elif data.get("bodyDropped"):
        sections.append("response body: dropped to keep the log within its size limit (repeat the request to see it)")
    frames = data.get("frames")
    if frames:
        count = data.get("frameCount") or len(frames)
        add(
            f"last {len(frames)} of {count} frames (> sent, < received):",
            "\n".join(f"{'>' if f.get('dir') == 'out' else '<'} {f.get('data') or ''}" for f in frames),
        )
    lines = head + sections
    if cut:
        lines.append(f"... cut at {max_chars} characters; pass max_chars (up to {DETAIL_MAX_CHARS}) to read more")
    lines.append("sign-in and session headers, and password, token and secret values, are hidden")
    return "\n".join(lines)


def _limit(raw: object, default: int, most: int, name: str) -> int | str:
    if raw is None:
        return default
    if isinstance(raw, bool) or not isinstance(raw, (int, float)) or raw != int(raw) or raw < 1:
        return f"{name} must be a whole number from 1 to {most}"
    return min(int(raw), most)


def tool_network(args: dict) -> str:
    if bad_target(args):
        return BAD_TARGET
    if args.get("id") is not None:
        try:
            number = _handle(args.get("id"))
        except ValueError:
            number = -1
        if number < 1:
            return BAD_REQUEST_ID
        max_chars = _limit(args.get("max_chars"), DETAIL_CHARS, DETAIL_MAX_CHARS, "max_chars")
        if isinstance(max_chars, str):
            return max_chars
        cursor = parse_since(args.get("since"))
        doc = cursor[0] if cursor else None
        page = open_target_session(args)
        try:
            value = _evaluate(page, REQUEST_JS % (number, json.dumps(doc)))
        finally:
            page.close()
        if value is None:
            return NO_AGENT_NETWORK
        data = json.loads(str(value))
        if data.get("gone") == "page":
            return f"request #{number} was on an earlier page; the page has changed since (a navigation or reload)"
        if data.get("gone"):
            return f"request #{number} is no longer kept (the log keeps the last 250); list again with browser_network"
        return format_request(data, max_chars)
    cursor = parse_since(args.get("since"))
    if cursor is None:
        return BAD_NETWORK_SINCE
    page_id, since = cursor
    limit = _limit(args.get("limit"), NETWORK_LIMIT, NETWORK_MAX_LIMIT, "limit")
    if isinstance(limit, str):
        return limit
    kind = args.get("type")
    if kind is not None and kind not in NETWORK_KINDS:
        return BAD_KIND
    options = {
        "filter": str(args.get("filter") or "")[:200],
        "failed": bool(args.get("failed_only")),
    }
    if kind:
        options["kinds"] = ["resource"] if kind == "resource" else [kind]
    page = open_target_session(args)
    try:
        value = _evaluate(page, NETWORK_JS % (since, json.dumps(page_id), json.dumps(options)))
    finally:
        page.close()
    if value is None:
        return NO_AGENT_NETWORK
    data = json.loads(str(value))
    filtered = bool(options["filter"] or options["failed"] or kind)
    return format_network(data, 0 if data.get("reset") else since, limit, filtered)


# ---- browser_inspect ----------------------------------------------------------------------------

INSPECT_JS = "(() => { const d = window.__andcodeDT; return d && d.agentInspect ? d.agentInspect(%s) : null; })()"
BAD_INSPECT = "pass selector (a CSS selector) or ref (a handle from browser_read)"
BAD_PROPERTIES = 'properties must be a list of CSS property names, or ["all"]'
BAD_PSEUDO = "pseudo must be ::before, ::after, ::marker, ::placeholder, ::selection or ::first-line"
PSEUDOS = ("::before", "::after", "::marker", "::placeholder", "::selection", "::first-line", "::first-letter")
NO_AGENT_INSPECT = NO_AGENT_NETWORK.replace("request log", "element inspector")


def _sides(values: object) -> str:
    if not isinstance(values, list) or len(values) != 4:
        return "?"
    shown = [f"{v:g}" if isinstance(v, (int, float)) else str(v) for v in values]
    if len(set(shown)) == 1:
        return shown[0]
    if shown[0] == shown[2] and shown[1] == shown[3]:
        return f"{shown[0]} {shown[1]}"
    return " ".join(shown)


def format_inspect(data: dict, args: dict) -> str:
    error = data.get("error")
    if error == "selector":
        return f"that selector is not valid CSS: {data.get('message', '')}"
    if error == "none":
        return "no element matches" + (" that handle (read the page again with browser_read)" if args.get("ref") is not None else " that selector")
    if error == "index":
        return f"index is past the end: {data.get('count')} elements match (index 0 to {int(data.get('count') or 1) - 1})"
    if error:
        return f"the element could not be inspected: {data.get('message', error)}"
    lines = [str(data.get("url", ""))]
    title = str(data.get("path") or data.get("tag"))
    if data.get("ref"):
        title += f" [ref {data['ref']}]"
    if args.get("pseudo"):
        title += f" {args['pseudo']}"
    count = int(data.get("count") or 1)
    if count > 1:
        title += f" ({int(data.get('index') or 0) + 1} of {count} matches; pass index for another)"
    lines.append(title)
    box = data.get("box") or {}
    view = data.get("viewport") or {}
    lines.append(
        f"box: {box.get('width')}x{box.get('height')} at ({box.get('x')}, {box.get('y')}); margin {_sides(box.get('margin'))}, "
        f"padding {_sides(box.get('padding'))}, border {_sides(box.get('border'))}"
        f" (viewport {view.get('width')}x{view.get('height')}, scrolled {view.get('scrollY')})"
    )
    lines.append("shown: no, " + data["hidden"] if data.get("hidden") else "shown: yes")
    if data.get("text"):
        lines.append(f"text: {json.dumps(data['text'], ensure_ascii=False)}")
    attrs = [f"{name}={json.dumps(value, ensure_ascii=False)}" for name, value in data.get("attrs") or [] if name != "style"]
    if attrs:
        lines.append(_clip_line("attributes: " + " ".join(attrs)))
    if data.get("inline"):
        lines.append(f"style attribute: {data['inline']}")
    styles = data.get("styles") or []
    usual = data.get("usual") or 0
    heading = "computed styles" + (f" ({usual} more at their usual value not shown; pass properties to see any)" if usual else "") + ":"
    lines.append(heading)
    lines.extend(f"  {name}: {value}" for name, value in styles)
    matched = data.get("matched")
    if isinstance(matched, dict):
        rules = matched.get("rules") or []
        if rules:
            lines.append("CSS rules that match, in stylesheet order (a later rule wins at equal specificity):")
            for rule in rules:
                where = rule.get("source") or ""
                if rule.get("condition"):
                    where += f", inside {rule['condition']}"
                lines.append(_clip_line(f"  {rule.get('selector')} {{ {rule.get('css')} }}  ({where})"))
        more = int(matched.get("total") or 0) - len(rules)
        if more > 0:
            lines.append(f"  ... {more} more matching rules not shown")
        if not rules:
            lines.append("no stylesheet rule matches it")
        if matched.get("unreadable"):
            lines.append(f"  ({matched['unreadable']} stylesheets from other sites could not be read)")
    children = data.get("children") or {}
    if children.get("count"):
        shown = ", ".join(children.get("first") or [])
        more = int(children["count"]) - len(children.get("first") or [])
        lines.append(f"children ({children['count']}): {shown}" + (f", ... {more} more" if more > 0 else ""))
    if data.get("outline"):
        lines.append("outline:")
        lines.extend("  " + line for line in data["outline"])
    if data.get("html"):
        lines.append("html:")
        lines.append(data["html"])
    return "\n".join(lines)


def inspect_options(args: dict) -> dict | str:
    """What agentInspect is asked for, or why [args] cannot be inspected."""
    options: dict = {}
    if args.get("ref") is not None:
        try:
            options["ref"] = _handle(args["ref"])
        except ValueError:
            return BAD_REF
    elif isinstance(args.get("selector"), str) and args["selector"].strip():
        options["selector"] = args["selector"].strip()[:500]
    else:
        return BAD_INSPECT
    index = args.get("index", 0)
    if isinstance(index, bool) or not isinstance(index, (int, float)) or index != int(index) or index < 0:
        return "index must be a whole number from 0"
    options["index"] = int(index)
    properties = args.get("properties")
    if properties is not None:
        if not isinstance(properties, list) or not properties or not all(isinstance(p, str) and p.strip() for p in properties):
            return BAD_PROPERTIES
        options["properties"] = [p.strip().lower() for p in properties[:80]]
    pseudo = args.get("pseudo")
    if pseudo:
        pseudo = str(pseudo).strip().lower()
        if not pseudo.startswith("::"):
            pseudo = "::" + pseudo.lstrip(":")
        if pseudo not in PSEUDOS:
            return BAD_PSEUDO
        options["pseudo"] = pseudo
    depth = args.get("depth", 0)
    if isinstance(depth, bool) or not isinstance(depth, (int, float)) or depth != int(depth) or not 0 <= depth <= 6:
        return "depth must be a whole number from 0 to 6"
    options["depth"] = int(depth)
    html = args.get("html")
    if html is True:
        options["html"] = 3000
    elif isinstance(html, (int, float)) and not isinstance(html, bool) and html > 0:
        options["html"] = min(int(html), 20000)
    if args.get("rules") is False:
        options["rules"] = False
    return options


def tool_inspect(args: dict) -> str:
    if bad_target(args):
        return BAD_TARGET
    options = inspect_options(args)
    if isinstance(options, str):
        return options
    page = open_target_session(args)
    try:
        value = _evaluate(page, INSPECT_JS % json.dumps(options))
    finally:
        page.close()
    if value is None:
        return NO_AGENT_INSPECT
    return format_inspect(json.loads(str(value)), options)


# Keys by the name the tool takes: (DOM key, DOM code, Windows virtual key code, text it types).
NAMED_KEYS = {
    "enter": ("Enter", "Enter", 13, "\r"),
    "tab": ("Tab", "Tab", 9, None),
    "escape": ("Escape", "Escape", 27, None),
    "backspace": ("Backspace", "Backspace", 8, None),
    "delete": ("Delete", "Delete", 46, None),
    "space": (" ", "Space", 32, " "),
    "arrowup": ("ArrowUp", "ArrowUp", 38, None),
    "arrowdown": ("ArrowDown", "ArrowDown", 40, None),
    "arrowleft": ("ArrowLeft", "ArrowLeft", 37, None),
    "arrowright": ("ArrowRight", "ArrowRight", 39, None),
    "home": ("Home", "Home", 36, None),
    "end": ("End", "End", 35, None),
    "pageup": ("PageUp", "PageUp", 33, None),
    "pagedown": ("PageDown", "PageDown", 34, None),
}
# CDP's modifier bits.
MODIFIER_BITS = {"alt": 1, "ctrl": 2, "control": 2, "meta": 4, "cmd": 4, "shift": 8}
BAD_KEY = (
    "key must be a key name (Enter, Tab, Escape, Backspace, Delete, Space, ArrowUp, ArrowDown, "
    "ArrowLeft, ArrowRight, Home, End, PageUp, PageDown) or one letter or digit, optionally after "
    "modifiers joined with +, such as ctrl+a or shift+Tab"
)


def key_event(spec: object) -> dict | None:
    """The Input.dispatchKeyEvent fields for a key like "Enter" or "ctrl+a"; None when it is not one."""
    if not isinstance(spec, str) or not spec.strip():
        return None
    parts = spec.strip().split("+")
    name, modifiers = parts[-1], parts[:-1]
    bits = 0
    for modifier in modifiers:
        bit = MODIFIER_BITS.get(modifier.strip().lower())
        if bit is None:
            return None
        bits |= bit
    if name.lower() in NAMED_KEYS:
        key, code, vk, text = NAMED_KEYS[name.lower()]
    elif len(name) == 1 and name.isascii() and name.isalnum():
        upper = name.upper()
        key = upper if bits & MODIFIER_BITS["shift"] else name.lower()
        code = f"Key{upper}" if name.isalpha() else f"Digit{name}"
        vk, text = ord(upper), key
    else:
        return None
    # A shortcut (ctrl+a) types nothing; only a plain or shifted key does.
    if bits & (MODIFIER_BITS["ctrl"] | MODIFIER_BITS["alt"] | MODIFIER_BITS["meta"]):
        text = None
    event = {"key": key, "code": code, "windowsVirtualKeyCode": vk, "nativeVirtualKeyCode": vk, "modifiers": bits}
    if text is not None:
        event["text"] = text
    return event


FOCUS_ANY_JS = "el.focus(); return document.activeElement === el ? 'ok' : 'not focusable';"
NOT_FOCUSABLE = "that element cannot take keyboard focus; pass the handle of a link, button or field"


def tool_press_key(args: dict) -> str:
    event = key_event(args.get("key"))
    if event is None:
        return BAD_KEY
    page = _session().open_page_session()
    try:
        if args.get("ref") is not None:
            # Only an element that took focus gets the key; otherwise it would go to whatever had focus.
            state = _evaluate(page, ref_expression(args["ref"], FOCUS_ANY_JS))
            if state == "stale":
                return STALE_REF
            if state != "ok":
                return NOT_FOCUSABLE
        page.call("Input.dispatchKeyEvent", type="keyDown" if "text" in event else "rawKeyDown", **event)
        up = {name: value for name, value in event.items() if name != "text"}
        page.call("Input.dispatchKeyEvent", type="keyUp", **up)
        return f"pressed {args['key']}"
    finally:
        page.close()


# Scrolls the window by (dx, dy); when the window cannot move that way, the nearest element under
# the middle of the screen that can (apps that scroll an inner panel). Reports where it ended up.
# Instant, not smooth: a page styled to scroll smoothly would otherwise not have moved yet when the
# position is read back.
SCROLL_JS = r"""(() => {
  const dx = %f, dy = %f;
  const screen = """ + _LAYOUT_SIZE_JS + r""";
  const before = [scrollX, scrollY];
  window.scrollBy({ left: dx, top: dy, behavior: 'instant' });
  let box = null;
  if (scrollX === before[0] && scrollY === before[1]) {
    let el = document.elementFromPoint(screen[0] / 2, screen[1] / 2);
    while (el && el !== document.documentElement) {
      const style = getComputedStyle(el);
      const canY = dy !== 0 && /(auto|scroll)/.test(style.overflowY) && el.scrollHeight > el.clientHeight;
      const canX = dx !== 0 && /(auto|scroll)/.test(style.overflowX) && el.scrollWidth > el.clientWidth;
      if (canY || canX) {
        const start = [el.scrollLeft, el.scrollTop];
        el.scrollBy({ left: dx, top: dy, behavior: 'instant' });
        if (el.scrollLeft !== start[0] || el.scrollTop !== start[1]) { box = el; break; }
      }
      el = el.parentElement;
    }
  }
  const at = box || document.scrollingElement || document.documentElement;
  return JSON.stringify({
    moved: box !== null || scrollX !== before[0] || scrollY !== before[1],
    inner: box !== null,
    x: Math.round(box ? box.scrollLeft : scrollX), y: Math.round(box ? box.scrollTop : scrollY),
    width: at.scrollWidth, height: at.scrollHeight,
    viewWidth: box ? box.clientWidth : screen[0], viewHeight: box ? box.clientHeight : screen[1]
  });
})()"""
SCROLL_DIRECTIONS = {"down": (0, 1), "up": (0, -1), "right": (1, 0), "left": (-1, 0)}
BAD_DIRECTION = "direction must be down, up, left or right"


def describe_scroll(data: dict) -> str:
    if not data.get("moved"):
        return "the page did not move: it is already at that end, or nothing here scrolls that way"
    where = "a scrolling panel" if data.get("inner") else "the page"
    return (
        f"scrolled {where} to x={data['x']}, y={data['y']} of {data['width']}x{data['height']} "
        f"(view {data['viewWidth']}x{data['viewHeight']}); call browser_read for what is now in view"
    )


BAD_AMOUNT = "amount must be a positive number of CSS pixels"


def scroll_request(args: dict) -> tuple[tuple[int, int], float | None] | str:
    """The direction and amount asked for, or what is wrong with them; checked before the browser is reached."""
    direction = SCROLL_DIRECTIONS.get(str(args.get("direction") or "down").lower())
    if direction is None:
        return BAD_DIRECTION
    amount = args.get("amount")
    if amount is None:
        return direction, None
    if isinstance(amount, bool) or not isinstance(amount, (int, float)) or not math.isfinite(amount) or amount <= 0:
        return BAD_AMOUNT
    return direction, float(amount)


def tool_scroll(args: dict) -> str:
    request = None if args.get("ref") is not None else scroll_request(args)
    if isinstance(request, str):
        return request
    page = _session().open_page_session()
    try:
        if request is None:
            state = _evaluate(page, ref_expression(args["ref"], "return 'ok';"))
            return STALE_REF if state == "stale" else "scrolled the element into view"
        direction, amount = request
        if amount is None:
            # Most of a screen, so a line or two stays in view across the jump.
            width, height = json.loads(str(_evaluate(page, "JSON.stringify(" + _SHOWN_SIZE_JS + ")")))
            amount = (width if direction[0] else height) * 0.8
        dx, dy = direction[0] * amount, direction[1] * amount
        return describe_scroll(json.loads(str(_evaluate(page, SCROLL_JS % (dx, dy)))))
    finally:
        page.close()


# The fresh directory taken when the predictable one can't be trusted, kept for this process.
_FALLBACK_SCREENSHOT_DIR: dict[str, Path] = {}


def _screenshot_target(save_path: str | None) -> Path:
    if save_path:
        return Path(save_path)
    # /tmp is world-writable: a fixed filename there lets another process pre-create the path (or a
    # symlink) and read or redirect the screenshot. Default to a per-UID 0700 directory instead;
    # tempfile.gettempdir() still honours TMPDIR.
    uid = os.getuid() if hasattr(os, "getuid") else "user"
    directory = Path(tempfile.gettempdir()) / f"andcode-browser-{uid}"
    try:
        directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    except OSError:
        pass
    # mkdir(exist_ok=True) also accepts a directory (or a symlink to one) that another process made
    # first, so only reuse the name if it is a real directory this user owns that nobody else can
    # enter. Otherwise take a fresh directory that mkdtemp creates 0700 for us.
    if not _is_private_dir(directory):
        # One fresh directory per server process, so later screenshots overwrite one file there
        # rather than leaving a new directory behind on every call.
        fallback = _FALLBACK_SCREENSHOT_DIR.get("dir")
        if fallback is None or not _is_private_dir(fallback):
            fallback = Path(tempfile.mkdtemp(prefix="andcode-browser-"))
            _FALLBACK_SCREENSHOT_DIR["dir"] = fallback
        directory = fallback
    return directory / "screenshot.png"


def _is_private_dir(directory: Path) -> bool:
    try:
        info = os.lstat(directory)
    except OSError:
        return False
    owned = not hasattr(os, "getuid") or info.st_uid == os.getuid()
    return stat.S_ISDIR(info.st_mode) and owned and stat.S_IMODE(info.st_mode) & 0o077 == 0


# A capture waits for the page's next drawn frame, which Android WebView draws only for a page in a
# window on a screen. Pages known to be in none are not tried (_not_drawn); for any other that draws no
# frame, the limit keeps the call from waiting out the socket's timeout with no word on why.
SCREENSHOT_TIMEOUT = 6.0
NO_FRAME = (
    "the page drew no frame to capture within {timeout:g} s; Android draws a page only while it is on a "
    "screen. Check the page with browser_read, browser_inspect and browser_check (screenshot: false)"
)


class NoFrame(CdpError):
    pass


# The hidden browser's page, and the visible browser's page opened while the user was away from the
# app, are laid out in no window, and a device test found that Android WebView then draws no frame at
# all. A capture there is not tried: it would only wait out SCREENSHOT_TIMEOUT for nothing.
HIDDEN_NOT_DRAWN = (
    "the hidden browser's page is not drawn anywhere, so there is no picture of it to take. Read it with "
    "browser_read, browser_text and browser_inspect, or call browser_show with mode \"visible\" to move it "
    "onto the user's screen, where browser_screenshot works"
)
OFF_SCREEN_NOT_DRAWN = (
    "the visible browser's page waits off screen until the user comes back to the app, and it is not drawn "
    "until then, so there is no picture of it to take. Read it with browser_read, browser_text and browser_inspect"
)


def _not_drawn(state: dict | None) -> str | None:
    """Why the active browser's page has no picture to capture, or None when it is on a screen.

    Raises CdpError when this agent's hidden page has gone, as every other tool does.
    """
    if chosen_mode(state) == "hidden":
        own_hidden_page(state)
        return HIDDEN_NOT_DRAWN
    if isinstance((state or {}).get("offScreen"), dict):
        return OFF_SCREEN_NOT_DRAWN
    return None


def _capture(page: "_PageSession", target: Path) -> None:
    """Writes a PNG of [page] to [target], or raises NoFrame when the page draws none in time. The page
    session is no use after a timeout (its reply may still come), so callers close it after this."""
    sock = getattr(getattr(page, "ws", None), "sock", None)
    previous = sock.gettimeout() if sock is not None else None
    if sock is not None:
        sock.settimeout(SCREENSHOT_TIMEOUT)
    try:
        result = page.call("Page.captureScreenshot", format="png")
    except TimeoutError as late:  # socket.timeout is TimeoutError since Python 3.10
        raise NoFrame(NO_FRAME.format(timeout=SCREENSHOT_TIMEOUT)) from late
    finally:
        if sock is not None:
            sock.settimeout(previous)
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_bytes(base64.b64decode(result["data"]))


def tool_screenshot(args: dict) -> str:
    target = _screenshot_target(args.get("save_path"))
    not_drawn = _not_drawn(read_state())
    if not_drawn:
        return "No screenshot: " + not_drawn + "."
    page = _session().open_page_session()
    try:
        # The viewport first: after a capture that timed out, the session cannot be asked anything else.
        viewport = _viewport_line(_viewport(page))
        try:
            _capture(page, target)
        except NoFrame as missing:
            return "No screenshot: " + str(missing) + "."
        # The path stays on the first line; the viewport line maps screenshot pixels to clicks.
        return f"{target}\n{viewport}"
    finally:
        page.close()


# ---- browser_check ------------------------------------------------------------------------------
#
# One call for the check after an edit: reload, let the page settle, then the console's errors and
# warnings, failed and unfinished requests, layout problems on this phone-size screen, and a
# screenshot. Details stay with browser_console, browser_network and browser_inspect.
PAGE_CHECK_JS = "(() => { const d = window.__andcodeDT; return d && d.agentCheck ? d.agentCheck() : null; })()"
CHECK_SETTLE_MS = 1500
CHECK_MAX_SETTLE_MS = 10000
CHECK_SHOWN = 10
CHECK_ERROR_KINDS = ("error", "exception", "uncaught", "promise", "failed load")
NO_CHECK = (
    "this page has no page agent to check: it is an error page or a file the browser shows itself, "
    "or it did not load"
)


def _count(number: int, one: str, many: str) -> str:
    return f"{number} {one if number == 1 else many}"


def _log_lines(entries: list[dict]) -> list[str]:
    lines = []
    for entry in entries[-CHECK_SHOWN:]:
        line = f"  [{entry.get('kind', '')}] {entry.get('text', '')}"
        if entry.get("source"):
            line += f" ({entry['source']})"
        lines.append(_clip_line(line))
    return lines


def format_check(data: dict, opened: str, shot: str | None) -> str:
    log = data.get("log") or {}
    net = data.get("net") or {}
    layout = data.get("layout") or {}
    page_url = str(log.get("url") or net.get("url") or "")
    view = layout.get("viewport") or {}
    head = f"{page_url} ({opened})"
    if view.get("width"):
        head += f", screen {view['width']}x{view.get('height', 0)} CSS px"
    lines = [head]
    problems = 0

    entries = log.get("entries") or []
    errors = [e for e in entries if e.get("kind") in CHECK_ERROR_KINDS]
    warnings = [e for e in entries if e.get("kind") == "warn"]
    if errors or warnings:
        problems += len(errors) + len(warnings)
        lines.append(f"Console: {_count(len(errors), 'error', 'errors')}, {_count(len(warnings), 'warning', 'warnings')}")
        shown_errors = errors[-CHECK_SHOWN:]
        room = CHECK_SHOWN - len(shown_errors)
        lines.extend(_log_lines(shown_errors + (warnings[-room:] if room > 0 else [])))

    requests = net.get("entries") or []
    failed = [r for r in requests if r.get("state") in ("failed", "aborted") or (r.get("status") or 0) >= 400]
    pending = [r for r in requests if r.get("state") == "pending" and r.get("kind") != "websocket"]
    summary = f"Requests: {len(requests)}"
    if failed or pending:
        problems += len(failed) + len(pending)
        summary += f", {len(failed)} failed, {len(pending)} still waiting for an answer"
    lines.append(summary)
    for entry in (failed + pending)[:CHECK_SHOWN]:
        lines.append("  " + format_network_line(entry, page_url))

    if layout.get("error"):
        lines.append(f"Layout: could not be checked ({layout['error']})")
    else:
        found = []
        width = view.get("width") or 0
        if layout.get("empty"):
            found.append("the page shows nothing (no text, images or controls)")
        if width and (layout.get("pageWidth") or 0) > width + 1:
            found.append(f"the page is {layout['pageWidth']} px wide on a {width} px screen, so it scrolls sideways")
            for item in layout.get("wide") or []:
                found.append(f"  {item['path']} reaches {item['left']}..{item['right']} px ({item['width']} px wide)")
        for image in layout.get("images") or []:
            found.append(f"broken image: {image['path']} ({image['src']})")
        if not layout.get("viewportTag"):
            found.append('no <meta name="viewport"> tag, so phones show the page zoomed out')
        if layout.get("tapCount"):
            examples = ", ".join(f"{t['path']} {t['width']}x{t['height']}" for t in layout.get("taps") or [])
            found.append(f"{_count(layout['tapCount'], 'link or button is', 'links or buttons are')} smaller than 24x24 px to tap: {examples}")
        if layout.get("scanned", 0) < layout.get("elements", 0):
            found.append(f"(checked the first {layout['scanned']} of {layout['elements']} elements)")
        if [f for f in found if not f.startswith("(")]:
            problems += 1
            lines.append("Layout:")
            lines.extend("  " + f for f in found)
        else:
            lines.append("Layout: fits the screen, no broken images" + (" " + found[0] if found else ""))

    if shot:
        lines.append(f"Screenshot: {shot}")
    if not problems:
        lines.append("No console errors, failed requests or layout problems found.")
    lines.append(
        f"next: browser_console since={log.get('doc', '')}:{log.get('next', 0)} and "
        f"browser_network since={net.get('doc', '')}:{net.get('next', 0)} read only what comes after this check "
        "(without since, everything this page logged); browser_inspect for one element"
    )
    return "\n".join(lines)


def tool_check(args: dict) -> str:
    if bad_target(args):
        return BAD_TARGET
    settle = _limit(args.get("settle_ms"), CHECK_SETTLE_MS, CHECK_MAX_SETTLE_MS, "settle_ms")
    if isinstance(settle, str):
        return settle
    page = open_target_session(args)
    try:
        opened = "not reloaded"
        if args.get("reload", True) is not False:
            leaving = mark_document(page)
            # Past the cache, as a hard reload is: the check follows an edit, and a script or stylesheet
            # answered from the cache (or with a 304 for it) would be the copy from before the edit.
            page.call("Page.reload", ignoreCache=True)
            loaded = wait_for_load(page, LOAD_TIMEOUT, leaving=leaving)
            opened = "reloaded past the cache" if loaded else f"reloaded past the cache, still loading after {LOAD_TIMEOUT:g} s"
        time.sleep(settle / 1000)
        value = _evaluate(page, PAGE_CHECK_JS)
        if value is None:
            return NO_CHECK
        shot = None
        wants_shot = args.get("screenshot", True) is not False
        not_drawn = _not_drawn(read_state()) if wants_shot and args.get("target") != "preview" else None
        if not_drawn:
            # Said at once, so the check is reported whole without a wait for a picture that cannot come.
            shot = "not taken: " + not_drawn
        elif wants_shot:
            target = _screenshot_target(args.get("save_path"))
            try:
                _capture(page, target)
                shot = str(target)
            except NoFrame as missing:
                # The check itself is done: it is reported, with why there is no picture.
                shot = "not taken: " + str(missing)
    finally:
        page.close()
    return format_check(json.loads(str(value)), opened, shot)


def tool_info(args: dict) -> str:
    page = _session().open_page_session()
    try:
        result = page.call(
            "Runtime.evaluate",
            expression="JSON.stringify({url: location.href, title: document.title})",
            returnByValue=True,
        )
        try:
            info = json.loads(result.get("result", {}).get("value") or "{}")
        except (TypeError, ValueError):
            info = {}
        if not isinstance(info, dict):
            info = {}
        info["viewport"] = _viewport(page)
        return json.dumps(info)
    finally:
        page.close()


# The page browser_console, browser_network, browser_inspect and browser_check read.
TARGET_PROPERTY = {
    "type": "string",
    "enum": list(TARGETS),
    "description": 'browser (default): the active browser. preview: the dev server preview pinned in the chat.',
}

TOOLS = [
    {
        "name": "browser_show",
        "description": (
            "Open a URL in a browser of the AndCode app for the other browser_* tools to drive; call this "
            "before them. Pick the mode: \"hidden\" for pages you only read, check or scrape yourself: an "
            "app-owned browser the user does not see, so their screen does not change; they see \"Agent is "
            "browsing <host>\" with a View button that brings the page onto their screen as you left it, and "
            "it closes after a few minutes unused. \"visible\" (the default) when the user needs to look, sign "
            "in, approve or take over: opens the in-app Guest Browser on the user's screen; with the user away "
            "from the app, it opens off screen, where you can go on working, and moves onto their screen when "
            "they come back. With mode "
            "\"visible\" and no url, the hidden page is handed to the user as it is. The other tools act on the "
            "browser chosen last, never on another page the user has open. Use browser_preview instead when "
            "a page on this device should stay pinned inside the chat."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "url": {"type": "string", "description": "http(s) address; omit only to hand the hidden page to the user."},
                "mode": {
                    "type": "string",
                    "enum": ["visible", "hidden"],
                    "description": "visible (default): on the user's screen. hidden: out of sight, for your own work.",
                },
            },
        },
    },
    {
        "name": "browser_preview",
        "description": (
            "Show a page served on this device (http://localhost:PORT or http://127.0.0.1:PORT) as a live, "
            "interactive preview pinned inside the AndCode chat; it reloads as files change. Any other page "
            "opens with browser_show. Other browser_* tools do not drive the preview; browser_console, "
            "browser_network, browser_inspect and browser_check read it with target=\"preview\"."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {"url": {"type": "string"}},
            "required": ["url"],
        },
    },
    {
        "name": "browser_handoff",
        "description": (
            "Hand the browser's page to the user for a step only they can do (signing in with "
            "their own credentials, approving a prompt, solving a captcha). Returns when the user taps "
            "'Hand back to agent' (continue), taps Cancel (stop), or after timeout_s (call it again if "
            "they are still busy). Call browser_show first. The page is left exactly as it is; a hidden "
            "browser's page is first brought onto the user's screen, as View does, and counts as the "
            "visible browser from then on."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "timeout_s": {
                    "type": "number",
                    "description": "How long to wait for the user, in seconds (default 90, max 110).",
                },
            },
        },
    },
    {
        "name": "browser_close",
        "description": (
            "Close the hidden browser this agent opened when you are done with it. It also closes after five minutes "
            "unused (your next call that acts on the page then reopens it at its last address and says so), when the "
            "chat ends, or "
            "when the user closes it. Never closes the Guest Browser on the user's screen, not even a page you opened "
            "or one they took over with View: they may be using it, so it is theirs to close."
        ),
        "inputSchema": {"type": "object", "properties": {}},
    },
    {
        "name": "browser_status",
        "description": (
            "Report which browser is active (hidden, or visible on the user's screen), its page's URL and title, "
            "and whether the user took the hidden page over with View."
        ),
        "inputSchema": {"type": "object", "properties": {}},
    },
    {
        "name": "browser_navigate",
        "description": (
            "Navigate the active browser's page to a URL, or go back, forward or reload with action. Returns "
            "once the page has loaded (up to 10 s), says when it is still loading, and passes on why a URL "
            "could not open (an unknown host, say)."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "url": {"type": "string", "description": "http(s) address to open."},
                "action": {
                    "type": "string",
                    "enum": ["back", "forward", "reload"],
                    "description": "Instead of a url: a step in the page's history, or a reload.",
                },
            },
        },
    },
    {
        "name": "browser_text",
        "description": (
            "Read the visible text of the active browser's page, or of one element (a handle from browser_read): "
            "headings, paragraphs, prices, messages, tables as text. Use it to read content; browser_read lists "
            "what can be acted on. Long text comes in parts: call again with the offset it gives. Field values "
            "are not part of it. Text the page does not show (collapsed sections, closed <details>, display: none) "
            "is left out, and the reply says how much when it is a fair share; include_hidden: true reads it too."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "ref": {"type": "integer", "description": "Handle from browser_read; otherwise the whole page."},
                "offset": {"type": "integer", "description": "Where to start, from the previous part (default 0)."},
                "max_chars": {"type": "integer", "description": "How much to return (default 6000, at most 20000)."},
                "include_hidden": {
                    "type": "boolean",
                    "description": "Also read the text the page does not show, from its markup (default false).",
                },
            },
        },
    },
    {
        "name": "browser_wait_for",
        "description": (
            "Wait until text appears on the active browser's page (text), or goes from it (text_gone), or, with "
            "neither, until the page has loaded. Use it after an action that loads or changes something, instead "
            "of reading the page again and again. Returns when it happens, or after timeout_s."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "text": {"type": "string", "description": "Text to wait for."},
                "text_gone": {"type": "string", "description": "Text to wait to disappear (a loading message, say)."},
                "timeout_s": {"type": "number", "description": "How long to wait, in seconds (default 10, max 60)."},
            },
        },
    },
    {
        "name": "browser_select",
        "description": (
            "Choose an option in a drop-down (<select>) of the active browser's page, by its handle from "
            "browser_read and the option's visible label or value; values picks several in a list that allows "
            "it. Says which options there are when none matches. For a list made of other elements, click it "
            "open and click the option with browser_click."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "ref": {"type": "integer", "description": "The drop-down's handle from browser_read."},
                "value": {"type": "string", "description": "The option's label or value."},
                "values": {"type": "array", "items": {"type": "string"}, "description": "Several, for a list that takes them."},
            },
            "required": ["ref"],
        },
    },
    {
        "name": "browser_fill_form",
        "description": (
            "Fill several fields of the active browser's page in one call, by their handles from browser_read: "
            "faster than one browser_type per field. Text fields are replaced, not added to; checkboxes, radio "
            "buttons and switches take true or false; drop-downs take an option's label or value; date, time and "
            "colour fields take their value as the field writes it (2026-12-31, 14:30). Says how each field went. "
            "If any of the fields is a password field, none is filled, as browser_type refuses one: use browser_handoff."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "fields": {
                    "type": "array",
                    "items": {
                        "type": "object",
                        "properties": {
                            "ref": {"type": "integer"},
                            "value": {"type": ["string", "boolean", "number"]},
                        },
                        "required": ["ref", "value"],
                    },
                    "description": "At most 30.",
                },
            },
            "required": ["fields"],
        },
    },
    {
        "name": "browser_read",
        "description": (
            "List what can be acted on in the active browser's page: links, buttons, fields and so on, "
            "one per line as [handle] kind \"name\" (at most 150, in page order; password values are "
            "never shown). Pass a handle to browser_click, browser_type, browser_select or browser_fill_form "
            "instead of guessing coordinates; browser_text reads the page's text. Handles stay valid while the "
            "element stays in the page; read again after the page changes or when told a handle is gone."
        ),
        "inputSchema": {"type": "object", "properties": {}},
    },
    {
        "name": "browser_click",
        "description": (
            "Click an element of the active browser's page by its handle from browser_read, or tap "
            "viewport coordinates (x, y) when there is none. Controls inside open shadow roots are "
            "reached; content below the fold needs browser_scroll first."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "ref": {"type": "integer", "description": "Handle from browser_read; used instead of x/y."},
                "x": {"type": "number", "description": "Viewport x in CSS pixels, when there is no handle."},
                "y": {"type": "number", "description": "Viewport y in CSS pixels, when there is no handle."},
                "coordinate_space": {
                    "type": "string",
                    "enum": ["css", "screenshot"],
                    "description": "css (default) or screenshot pixels for x and y.",
                },
            },
        },
    },
    {
        "name": "browser_history",
        "description": "Go back, forward, or reload in the Guest Browser.",
        "inputSchema": {
            "type": "object",
            "properties": {"action": {"type": "string", "enum": ["back", "forward", "reload"]}},
            "required": ["action"],
        },
    },
    {
        "name": "browser_type",
        "description": (
            "Type text into an input of the active browser's page: the one with the given handle from "
            "browser_read, or else the focused one. Text is inserted at the cursor; existing text "
            "is not cleared. A password field is refused (best effort: fields inside iframes or a "
            "shadow root are not inspected); use browser_handoff when credentials are needed."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "text": {"type": "string"},
                "ref": {"type": "integer", "description": "Handle from browser_read; otherwise the focused input."},
            },
            "required": ["text"],
        },
    },
    {
        "name": "browser_console",
        "description": (
            "Read what the page logged: console messages, uncaught exceptions, files that failed to load, "
            "and requests that failed or answered 4xx/5xx, oldest first (at most the last 100, top page "
            "only). Check this first when a page breaks, before a screenshot. Sign-in details, query values "
            "and fragments of URLs are hidden. The reply ends with next: <cursor>; pass since=<cursor> to "
            "read only what came after. After a navigation the old cursor reads the new page's whole log."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "since": {"type": "string", "description": "The next cursor from an earlier reply; omit for everything kept."},
                "target": TARGET_PROPERTY,
            },
        },
    },
    {
        "name": "browser_press_key",
        "description": (
            "Press a key in the active browser's page, e.g. Enter to submit, Tab, Escape, the arrows, or a "
            "page shortcut like ctrl+a (not the phone's own shortcuts). With a handle from browser_read "
            "the element gets focus first; otherwise the key goes to the focused element."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "key": {"type": "string", "description": "Enter, Tab, Escape, ArrowDown, a letter, ctrl+a, shift+Tab ..."},
                "ref": {"type": "integer", "description": "Handle from browser_read to focus first."},
            },
            "required": ["key"],
        },
    },
    {
        "name": "browser_scroll",
        "description": (
            "Scroll the active browser's page (or, when the page itself does not scroll, the panel in the "
            "middle of the screen; not inside iframes) by most of a screen, or by amount CSS pixels, in "
            "a direction; or bring the element with a handle from browser_read into view."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "direction": {"type": "string", "enum": ["down", "up", "left", "right"]},
                "amount": {"type": "number", "description": "CSS pixels; most of a screen when omitted."},
                "ref": {"type": "integer", "description": "Handle from browser_read to bring into view instead."},
            },
        },
    },
    {
        "name": "browser_upload",
        "description": (
            "Attach a file from device storage (/sdcard or /storage) to the Guest Browser page's file input, "
            "bypassing the Android file picker. Best effort: only an input reachable from "
            "document.querySelector is found; pass click_selector to open the site's upload button "
            "when the input is created lazily."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "path": {
                    "type": "string",
                    "description": "Absolute device-storage path, e.g. /sdcard/DCIM/Camera/photo.jpg",
                },
                "selector": {
                    "type": "string",
                    "description": "CSS selector for the file input (default input[type=file]).",
                },
                "click_selector": {
                    "type": "string",
                    "description": "Optional CSS selector for the button that reveals the file input.",
                },
            },
            "required": ["path"],
        },
    },
    {
        "name": "browser_screenshot",
        "description": (
            "Capture the active browser's page as PNG. Returns the saved path, then the CSS viewport "
            "size and devicePixelRatio for mapping screenshot pixels to browser_click. The hidden browser's "
            "page is not drawn anywhere, nor is the visible browser's page while it waits off screen for the user, so "
            "those have no picture: the reply says so at once and how to get one."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "save_path": {
                    "type": "string",
                    "description": "Where to write the PNG (default: a private per-user temp directory).",
                },
            },
        },
    },
    {
        "name": "browser_network",
        "description": (
            "List the page's requests (fetch, XHR, WebSocket, beacons, and the files it loaded) with status, "
            "time and size, oldest first; pass id for one request's headers, bodies and WebSocket frames. "
            "Use this instead of browser_console when an API call returns the wrong data or a slow or "
            "missing file is the problem. Sign-in headers and password or token values are hidden."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "since": {"type": "string", "description": "The next cursor from an earlier reply; omit for all kept (the last 250)."},
                "filter": {"type": "string", "description": "Only requests whose method or URL contains this text."},
                "failed_only": {"type": "boolean", "description": "Only requests that failed, were aborted or answered 4xx/5xx."},
                "type": {"type": "string", "enum": list(NETWORK_KINDS)},
                "limit": {"type": "integer", "description": f"Most lines to show, default {NETWORK_LIMIT}, at most {NETWORK_MAX_LIMIT}."},
                "id": {"type": "integer", "description": "A request number (#N) from the list, for its full detail."},
                "max_chars": {"type": "integer", "description": f"With id: how much of the headers and bodies, default {DETAIL_CHARS}, at most {DETAIL_MAX_CHARS}."},
                "target": TARGET_PROPERTY,
            },
        },
    },
    {
        "name": "browser_inspect",
        "description": (
            "Inspect one element: its box, whether it shows (and if not, which style or ancestor hides it), "
            "computed styles, the CSS rules that match it with their media queries, its children, and "
            "optionally a subtree outline and its HTML. Use this instead of a screenshot to find out why an "
            "element looks wrong, is missing or is in the wrong place."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "selector": {"type": "string", "description": "A CSS selector."},
                "ref": {"type": "integer", "description": "Or a handle from browser_read."},
                "index": {"type": "integer", "description": "Which match of the selector, from 0 (default 0)."},
                "properties": {
                    "type": "array",
                    "items": {"type": "string"},
                    "description": 'Computed styles to show, e.g. ["z-index", "overflow"], or ["all"]. Default: the layout ones not at their usual value.',
                },
                "pseudo": {"type": "string", "description": "A pseudo-element, e.g. ::before."},
                "depth": {"type": "integer", "description": "Outline its subtree this many levels deep (0 to 6, default 0)."},
                "html": {"type": "boolean", "description": "Include its outer HTML (cut at 3,000 characters)."},
                "rules": {"type": "boolean", "description": "false to leave out matching CSS rules."},
                "target": TARGET_PROPERTY,
            },
        },
    },
    {
        "name": "browser_check",
        "description": (
            "After editing a web app, check it in one call: reloads the page, waits for it to settle, then "
            "reports console errors and warnings, failed or unanswered requests, layout problems on this phone "
            "screen (sideways scrolling and the elements causing it, broken images, no viewport tag, tap "
            "targets under 24 px) and saves a screenshot (none of a page that is not drawn, such as the hidden "
            "browser's; the report says so). Use this instead of separate browser_console, browser_network and "
            "browser_screenshot calls; follow up with those or browser_inspect."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "target": TARGET_PROPERTY,
                "reload": {"type": "boolean", "description": "Reload first (default true)."},
                "settle_ms": {"type": "integer", "description": "Wait after loading for late requests, in ms (default 1500, max 10000)."},
                "screenshot": {"type": "boolean", "description": "Save a screenshot (default true)."},
                "save_path": {"type": "string", "description": "Where to save the screenshot (PNG)."},
            },
        },
    },
]

HANDLERS = {
    "browser_show": tool_show,
    "browser_preview": tool_preview,
    "browser_handoff": tool_handoff,
    "browser_close": tool_close,
    "browser_status": tool_status,
    "browser_navigate": tool_navigate,
    "browser_text": tool_text,
    "browser_wait_for": tool_wait_for,
    "browser_select": tool_select,
    "browser_fill_form": tool_fill_form,
    "browser_read": tool_read,
    "browser_click": tool_click,
    "browser_history": tool_history,
    "browser_type": tool_type,
    "browser_upload": tool_upload,
    "browser_console": tool_console,
    "browser_network": tool_network,
    "browser_inspect": tool_inspect,
    "browser_check": tool_check,
    "browser_press_key": tool_press_key,
    "browser_scroll": tool_scroll,
    "browser_screenshot": tool_screenshot,
    # browser_status gives the same URL and title; the old name is still answered, not listed.
    "browser_info": tool_info,
}
# Earlier names that are answered but no longer listed (BrowserMcpModeScriptTest leaves them out of its check).
LEGACY_NAMES = {"browser_info"}

# Tools that open, close or describe a browser themselves: they never reopen a hidden page closed for being unused.
_NO_REOPEN = {"browser_show", "browser_preview", "browser_handoff", "browser_close", "browser_status", "browser_info"}
# Tools that act on what the old page held (a handle, a spot on screen, a field, its history), which a freshly
# loaded page has not: after a reopen they are not run, so nothing is clicked or typed where the agent did not look.
_NEEDS_OLD_PAGE = {
    "browser_click",
    "browser_type",
    "browser_press_key",
    "browser_select",
    "browser_fill_form",
    "browser_upload",
    "browser_history",
}
HIDDEN_NOT_OPENED_YET = (
    "the app has not opened the hidden browser yet (it reads requests while it is on screen or an agent "
    "is working); call browser_status in a moment"
)
REOPENED = (
    "The hidden browser had closed after five minutes without use, so it was opened again at {url}. It loaded "
    "afresh: handles from browser_read, the scroll position and anything typed on the old page are gone."
)


# The idle closes (by the request their page answered) this agent has already tried to reopen.
_reopen_tried: set[str] = set()


def _reopen_after_idle() -> tuple[bool, str] | None:
    """Opens this agent's hidden page again at its last address when the app closed it for being unused.

    Only after an idle close: a page the user closed, that Android ended or that the chat took with it
    stays closed. Returns whether it opened and what to tell the agent, or None when there is nothing to reopen.
    """
    global _late_reopen
    state = read_state()
    if chosen_mode(state) != "hidden" or not state or state.get("ended") != "idle" or state.get("hidden") is not None:
        return None
    # A chat switch ends the hidden browser by setting the app's mode back to visible, but leaves the idle
    # close in place: a server shared by several chats must not reopen the last chat's page in the next one.
    if state.get("mode") != "hidden":
        return None
    # The status is the app's, shared by every agent: only the agent whose page closed opens it again,
    # and only once per close, so an app that does not answer is not asked again on every call.
    closed = state.get("lastRequestId")
    if not isinstance(closed, str) or not _mine(closed) or closed in _reopen_tried:
        return None
    _reopen_tried.add(closed)
    url = _hidden_urls.get(closed)
    if not url:
        return None
    answer = tool_show({"mode": "hidden", "url": url})
    if answer.startswith(f"opened {url} in the hidden browser"):
        return True, REOPENED.format(url=url)
    if answer.startswith(HIDDEN_NOT_OPENED_YET):
        _late_reopen = _last_hidden_request
    return False, (
        f"The hidden browser had closed after five minutes without use, and opening it again at {url} did not work: {answer}"
    )


def run_tool(name: str, args: dict) -> str:
    """Runs the tool [name], first opening this agent's hidden page again if it closed for being unused."""
    handler = HANDLERS[name]
    # A tool reading the chat's preview does not need the hidden page, nor news of it: a reopen that lands
    # meanwhile is told with the next call that does.
    if name in _NO_REOPEN or args.get("target") == "preview":
        return _noting_url(handler, args)
    reopened = _reopen_after_idle()
    if reopened is None:
        late = _late_reopen_landed()
        if late is None:
            return _noting_url(handler, args)
        if _needs_old_page(name, args):
            return late + NOT_MADE
        return late + "\n" + _noting_url(handler, args)
    opened, note = reopened
    if not opened:
        return note
    if _needs_old_page(name, args):
        return note + NOT_MADE
    return note + "\n" + _noting_url(handler, args)


NOT_MADE = " This call was not made: call browser_read, then repeat it if it still makes sense."


def _needs_old_page(name: str, args: dict) -> bool:
    goes_back = name == "browser_navigate" and args.get("action") in ("back", "forward")
    return name in _NEEDS_OLD_PAGE or args.get("ref") is not None or goes_back


def _late_reopen_landed() -> str | None:
    """What to tell the agent when a reopen that was not answered in time has since opened its page."""
    global _late_reopen
    if _late_reopen is None:
        return None
    hidden = (read_state() or {}).get("hidden")
    if not isinstance(hidden, dict) or not hidden.get("targetId"):
        return None
    landed = hidden.get("requestId") == _late_reopen
    _late_reopen = None
    if not landed:
        return None
    return REOPENED.format(url=_hidden_urls.get(hidden["requestId"]) or hidden.get("url") or "its last address")


def _noting_url(handler, args: dict) -> str:
    """Runs [handler], then keeps the address its call left this agent's hidden page at (a click may move it)."""
    answer = handler(args)
    hidden = (read_state() or {}).get("hidden")
    if isinstance(hidden, dict) and _mine(hidden.get("requestId")):
        _remember_hidden_url(hidden.get("requestId"), hidden.get("url"))
    return answer


def respond(obj: dict) -> None:
    sys.stdout.write(json.dumps(obj) + "\n")
    sys.stdout.flush()


def main() -> None:
    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        try:
            msg = json.loads(line)
        except json.JSONDecodeError:
            print("and-code-browser: skipped a line that is not JSON", file=sys.stderr, flush=True)
            continue
        if not isinstance(msg, dict):
            # A batch or a bare value. MCP sends one object per line, and an answer to these has no id
            # a client could match, so it is logged and the server keeps serving.
            print("and-code-browser: skipped a line that is not one JSON-RPC object", file=sys.stderr, flush=True)
            continue
        if msg.get("params") is None:
            msg["params"] = {}
        params = msg["params"]
        if not isinstance(params, dict) or not isinstance(params.get("arguments") or {}, dict):
            # Positional params, or arguments that are not an object: refused, not a crash that ends the server.
            if msg.get("id") is not None:
                respond({"jsonrpc": "2.0", "id": msg["id"], "error": {"code": -32602, "message": "invalid params: params and arguments must be JSON objects"}})
            continue
        method = msg.get("method")
        mid = msg.get("id")
        if method == "initialize":
            respond(
                {
                    "jsonrpc": "2.0",
                    "id": mid,
                    "result": {
                        "protocolVersion": msg.get("params", {}).get("protocolVersion", "2024-11-05"),
                        "capabilities": {"tools": {}},
                        "serverInfo": {"name": "and-code-browser", "version": "1.1.0"},
                    },
                }
            )
        elif method in ("notifications/initialized", "initialized"):
            continue
        elif method == "ping":
            respond({"jsonrpc": "2.0", "id": mid, "result": {}})
        elif method == "tools/list":
            respond({"jsonrpc": "2.0", "id": mid, "result": {"tools": TOOLS}})
        elif method == "tools/call":
            params = msg.get("params", {})
            name = params.get("name")
            args = params.get("arguments", {}) or {}
            handler = HANDLERS.get(name)
            if handler is None:
                respond(
                    {
                        "jsonrpc": "2.0",
                        "id": mid,
                        "result": {
                            "content": [{"type": "text", "text": f"unknown tool: {name}"}],
                            "isError": True,
                        },
                    }
                )
            else:
                try:
                    text = run_tool(name, args)
                    respond(
                        {"jsonrpc": "2.0", "id": mid, "result": {"content": [{"type": "text", "text": text}]}}
                    )
                except Exception as exc:  # noqa: BLE001 - report any failure to the agent
                    respond(
                        {
                            "jsonrpc": "2.0",
                            "id": mid,
                            "result": {
                                "content": [{"type": "text", "text": f"{type(exc).__name__}: {exc}"}],
                                "isError": True,
                            },
                        }
                    )
        elif mid is not None:
            respond(
                {
                    "jsonrpc": "2.0",
                    "id": mid,
                    "error": {"code": -32601, "message": f"method not found: {method}"},
                }
            )


if __name__ == "__main__":
    main()
