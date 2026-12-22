#!/usr/bin/env python3
"""Language-server passthrough for the AndCode files server (stdlib only, opt-in).

When the user turns on "Use installed language servers" in AndCode's settings, the
files server asks a language server that is already installed in the project or the
guest (pyright, typescript-language-server, gopls, rust-analyzer, clangd and a few
more) instead of relying on name matching alone:

- ``files_find_references`` lists the references the compiler sees, so a same-named
  function elsewhere, a comment or a string is no longer counted.
- ``files_find_symbol`` with ``at`` jumps to the definition of a name used at one
  place (go-to-definition), which follows imports, aliases, overloads and generics.
- ``files_impact`` and ``files_call_path`` keep only the callers the server confirms
  and add the ones name matching missed (dependency injection, aliased imports).

Nothing is downloaded or installed here, and a lookup does not make a server download or build either:
rust-analyzer starts with Cargo kept offline and without build scripts, proc macros or check-on-save,
gopls with the module proxy and toolchain downloads off, typescript-language-server without its own fetching
of type packages, and the servers that run the project's build as
they load it (kotlin-language-server's Gradle, ruby-lsp's Bundler, zls's build.zig, sourcekit-lsp's
SwiftPM) do not start at all, until a call passes allow_build (see allowing_builds), which an agent
does only once the user has agreed, or ANDCODE_LSP_BUILD=1 is set. Off by default: the app writes
/root/.config/and-code/language-servers.json ({"enabled": true}) when the user turns
it on, and ANDCODE_LSP=1 or 0 overrides that file. A server starts on its first use,
for one project root, and stops after IDLE seconds without a request (5 minutes by
default, longer for a server that was slow to load its project), when the files server
exits, or when a third one would start, so it costs no memory unless it is used. One tool
call starts at most MAX_STARTS_PER_CALL servers: a call that would need one for each of
many folders (a call graph through every package of a monorepo) would spend its time
starting and stopping them, so the folders past that are matched by name; and once all of
them together hold more memory than the cap (MEMORY_CAP_MB, for one files server and so for
one chat), the largest is stopped and not started again at once. Reading
or editing a file starts its server in the background when that server only parses the
project (see warm), so a project that takes a minute to load has usually loaded by the time an agent
asks for references. Every answer falls back to the name-based one when no
server is installed for the language, it fails, or it is still indexing.

The JSON-RPC framing, the server-to-client replies (workspace/configuration and
friends) and addressing a symbol by name rather than by position follow the same
ideas as isaacphi/mcp-language-server and bug-ops/mcpls; the code is our own.
"""

import atexit
import json
import os
import re
import shutil
import signal
import subprocess
import threading
import time
import urllib.parse
from collections import OrderedDict, deque
from pathlib import Path

CONFIG_PATH = Path("/root/.config/and-code/language-servers.json")
CONFIG_PATH_ENV = "ANDCODE_LSP_CONFIG"
ENABLED_ENV = "ANDCODE_LSP"
# Lets servers download dependencies and run the project's build as they load it (see builds_allowed).
BUILD_ENV = "ANDCODE_LSP_BUILD"
IDLE_ENV = "ANDCODE_LSP_IDLE_S"
DEFAULT_IDLE_S = 300
# A server that took long to load its project is kept this many times its load time without a request
# (at most MAX_IDLE_S), so a minute's load is not paid again after every five quiet minutes. ANDCODE_LSP_IDLE_S,
# when set, is used as it is.
LOAD_IDLE_FACTOR = 20
MAX_IDLE_S = 1800
# The largest server is stopped once all of them together hold more resident memory than this, children
# included (ANDCODE_LSP_MEMORY_MB overrides it; 0 turns it off). A project of the size agents usually work
# on loads in well under it. One too big for the phone is stopped before the system kills the app over it,
# and the tool answers by name and says so. Checked every MEMORY_POLL_S seconds.
MEMORY_ENV = "ANDCODE_LSP_MEMORY_MB"
MEMORY_CAP_MB = 1536
MEMORY_POLL_S = 2.0
# A progress report that has had no update for this long is taken as ended: a server that sends "begin"
# and never "end" would otherwise read as loading until it stopped, and no answer of it would be used.
PROGRESS_STALE_S = 600
# Under the agents' 120 s MCP timeout with room for the name-based fallback: starting (30 s), waiting for
# indexing (20 s) and the first request (30 s) together stay under 80 s.
FIRST_REQUEST_TIMEOUT_S = 30
REQUEST_TIMEOUT_S = 20
# Waiting for a server to finish indexing (work-done progress) before asking it.
QUIET_WAIT_S = 20
# A server that reports no progress at all is asked after START_GRACE_S; one that does, SETTLE_S after its last report.
START_GRACE_S = 2.0
SETTLE_S = 0.6
# For this long after start, an empty answer is asked again (see Client.ask).
FRESH_S = 30
# A fresh server's empty answer is asked again for this long, counting what that answer took to come: one that
# came back empty after a long think was computed against the project the server had already read, and asking
# again does not change it. It is a budget for the server, not for each call: the first call spends it.
THIN_WAIT_S = 10.0
# A server that exits on its own, as tsserver does on a phone short of memory, is not started again at once:
# each start costs the call its whole wait and the device the memory. Longer each time in a row.
DEAD_WAIT_S = (60, 120, 300)
# How long a call waits for a server that no longer reads to be gone.
EXIT_WAIT_S = 1.0
# Some servers (typescript-language-server) answer the first request from the one file it names and only
# then start loading the project, reporting that a moment after the answer. Until a server's answer has
# been a whole one, Client.ask waits this long after an answer for such a report.
PROGRESS_AFTER_S = 1.0
# How long one call waits for a server that is loading its project before giving up on it; the server
# goes on loading, so a later call gets the whole answer, and this one falls back to matching by name.
LOAD_WAIT_S = 10
# A later call, while the load an earlier one saw goes on, waits only this long before falling back.
LOAD_RECHECK_S = 3
MAX_SERVERS = 2
# The most servers one tool call starts (see begin_call): the two slots, filled once. A call that would
# start a third has no slot for it without stopping one it just started, only to start that again later.
MAX_STARTS_PER_CALL = MAX_SERVERS
# The work-done token this client sends with each of its own requests begins with this. A server then
# reports that request's own work (pyright's "Finding references") under it, apart from loading the project.
OWN_PROGRESS = "andcode/"
MAX_OPEN_DOCS = 64
MAX_DOC_BYTES = 1_000_000

# Language id (for didOpen) by file extension.
LANGUAGE_IDS = {
    ".py": "python",
    ".pyi": "python",
    ".ts": "typescript",
    ".mts": "typescript",
    ".cts": "typescript",
    ".tsx": "typescriptreact",
    ".js": "javascript",
    ".mjs": "javascript",
    ".cjs": "javascript",
    ".jsx": "javascriptreact",
    ".go": "go",
    ".rs": "rust",
    ".c": "c",
    ".h": "c",
    ".cc": "cpp",
    ".cpp": "cpp",
    ".cxx": "cpp",
    ".hpp": "cpp",
    ".hh": "cpp",
    ".kt": "kotlin",
    ".kts": "kotlin",
    ".rb": "ruby",
    ".lua": "lua",
    ".swift": "swift",
    ".dart": "dart",
    ".zig": "zig",
}

# One entry per server family: the extensions it serves, the commands tried in order (the first
# one installed wins) and the files that mark a project root for it.
SERVERS = [
    {
        "family": "python",
        "ext": {".py", ".pyi"},
        "commands": [
            ["pyright-langserver", "--stdio"],
            ["basedpyright-langserver", "--stdio"],
            ["pylsp"],
            ["jedi-language-server"],
        ],
        "markers": ["pyproject.toml", "setup.py", "setup.cfg", "pyrightconfig.json", "requirements.txt"],
    },
    {
        "family": "js",
        "ext": {".ts", ".mts", ".cts", ".tsx", ".js", ".mjs", ".cjs", ".jsx"},
        "commands": [["typescript-language-server", "--stdio"], ["vtsls", "--stdio"]],
        "markers": ["tsconfig.json", "jsconfig.json", "package.json"],
    },
    {"family": "go", "ext": {".go"}, "commands": [["gopls"]], "markers": ["go.work", "go.mod"]},
    {"family": "rust", "ext": {".rs"}, "commands": [["rust-analyzer"]], "markers": ["Cargo.toml"]},
    {
        "family": "c",
        "ext": {".c", ".h", ".cc", ".cpp", ".cxx", ".hpp", ".hh"},
        "commands": [["clangd"]],
        "markers": ["compile_commands.json", "compile_flags.txt", "CMakeLists.txt"],
    },
    {
        "family": "kotlin",
        "ext": {".kt", ".kts"},
        "commands": [["kotlin-language-server"]],
        "markers": ["settings.gradle.kts", "settings.gradle", "build.gradle.kts", "build.gradle"],
    },
    {"family": "ruby", "ext": {".rb"}, "commands": [["solargraph", "stdio"], ["ruby-lsp"]], "markers": ["Gemfile"]},
    {"family": "lua", "ext": {".lua"}, "commands": [["lua-language-server"]], "markers": [".luarc.json"]},
    {"family": "swift", "ext": {".swift"}, "commands": [["sourcekit-lsp"]], "markers": ["Package.swift"]},
    {"family": "dart", "ext": {".dart"}, "commands": [["dart", "language-server"]], "markers": ["pubspec.yaml"]},
    {"family": "zig", "ext": {".zig"}, "commands": [["zls"]], "markers": ["build.zig"]},
]

# Where a project or the guest keeps installed servers, besides PATH.
PROJECT_BIN_DIRS = ["node_modules/.bin", ".venv/bin", "venv/bin", ".env/bin"]
HOME_BIN_DIRS = [".local/bin", "go/bin", ".cargo/bin", ".npm-global/bin", ".bun/bin"]


class LspError(RuntimeError):
    pass


class LspLoading(LspError):
    """The server is still loading the project, so its answer would leave out what it has not read yet."""


class LspUnresolved(LspError):
    """The server answered, but from a project it could not load or with nothing where the text has uses."""


class LspUnloaded(LspUnresolved):
    """The server could not load the project at all: none of its answers for it is complete."""


# A deadline for the current thread's waits on servers (see within), so one tool call stays inside the
# agents' MCP timeout however many servers it starts or asks.
_BUDGET = threading.local()
# Starting a server needs at least this long; with less left in the budget it is not started.
MIN_START_S = 15


class within:
    """
    Context manager: waits on language servers inside it end [seconds] after it was made (nested, the sooner
    wins). One made once and entered around several requests shares its time among them.
    """

    def __init__(self, seconds):
        self.until = time.monotonic() + max(0.0, seconds)

    def __enter__(self):
        self.saved = getattr(_BUDGET, "until", None)
        _BUDGET.until = self.until if self.saved is None else min(self.until, self.saved)
        return self

    def __exit__(self, *exc):
        _BUDGET.until = self.saved
        return False


_NO_START = threading.local()


class running_only:
    """
    Context manager: inside it no language server is started, and one already running is asked as before.
    Picking tests for a change uses it: a server started for that alone stayed loaded, gopls with 360 MB,
    until it had been idle for minutes, and the names in the change pick the tests well enough.
    """

    def __enter__(self):
        self.saved = getattr(_NO_START, "on", False)
        _NO_START.on = True
        return self

    def __exit__(self, *exc):
        _NO_START.on = self.saved
        return False


def _time_left():
    """Seconds left in the current budget, or None without one."""
    until = getattr(_BUDGET, "until", None)
    return None if until is None else until - time.monotonic()


def _capped(limit):
    """[limit], shortened to the time left in the budget; raises LspError once less than a second is left."""
    left = _time_left()
    if left is None:
        return limit
    if left < 1:
        raise LspError("the time for language servers in this call is used up")
    return min(limit, left)


# ----------------------------------------------------------------------------- settings


_CONFIG_CACHE = {"key": None, "data": {}}


def _config():
    """The app's language-servers.json as a dict ({} when it is missing or unreadable)."""
    path = Path(os.environ.get(CONFIG_PATH_ENV) or CONFIG_PATH)
    try:
        stat = path.stat()
    except OSError:
        return {}
    key = (str(path), stat.st_mtime_ns, stat.st_size)
    if _CONFIG_CACHE["key"] != key:
        try:
            data = json.loads(path.read_text(encoding="utf-8")) if stat.st_size <= 4096 else {}
        except (OSError, ValueError):
            data = {}
        _CONFIG_CACHE.update(key=key, data=data if isinstance(data, dict) else {})
    return _CONFIG_CACHE["data"]


def _forced(name):
    """True or False when the environment variable [name] says so, else None."""
    forced = os.environ.get(name, "").strip().lower()
    if forced in ("1", "true", "on", "yes"):
        return True
    if forced in ("0", "false", "off", "no"):
        return False
    return None


def enabled():
    """Whether the user turned language servers on (ANDCODE_LSP overrides the app's file)."""
    forced = _forced(ENABLED_ENV)
    if forced is not None:
        return forced
    return _config().get("enabled") is True


# Whether the tool call on this thread passed allow_build (see allowing_builds), and how many language
# servers the call has started (see begin_call).
_CALL = threading.local()


def begin_call():
    """Marks this thread as running one tool call: the servers it starts are counted from here, against
    MAX_STARTS_PER_CALL. The files server calls it where a call starts, on the call's own thread; code that
    asks for a server outside a call (a warm-up, a test) starts as many as the slots allow."""
    _CALL.starts = 0


class allowing_builds:
    """
    Context manager around one tool call: with [allowed], a server this call starts may download the
    project's dependencies and run its build as it loads it (see builds_allowed). An agent passes
    allow_build only once the user has agreed: on a big Rust workspace that was over 2 GB and a compile
    that kept a phone busy for many minutes.
    """

    def __init__(self, allowed):
        self.allowed = allowed is True

    def __enter__(self):
        self.saved = getattr(_CALL, "build", False)
        _CALL.build = self.allowed or self.saved
        return self

    def __exit__(self, *exc):
        _CALL.build = self.saved
        return False


def builds_allowed():
    """Whether a server may download dependencies and run the project's build: this call's allow_build,
    else ANDCODE_LSP_BUILD. Off by default. (Not a key in the app's file: the app rewrites that file.)"""
    if getattr(_CALL, "build", False):
        return True
    return _forced(BUILD_ENV) is True


def _idle_seconds():
    try:
        return max(1, int(os.environ.get(IDLE_ENV, DEFAULT_IDLE_S)))
    except ValueError:
        return DEFAULT_IDLE_S


# ----------------------------------------------------------------------------- lookup


def spec_for(path):
    suffix = Path(path).suffix.lower()
    for spec in SERVERS:
        if suffix in spec["ext"]:
            return spec
    return None


def _find_binary(name, root):
    for folder in PROJECT_BIN_DIRS:
        candidate = Path(root, folder, name)
        if candidate.is_file() and os.access(candidate, os.X_OK):
            return str(candidate)
    found = shutil.which(name)
    if found:
        return found
    home = Path.home()
    for folder in HOME_BIN_DIRS:
        candidate = home / folder / name
        if candidate.is_file() and os.access(candidate, os.X_OK):
            return str(candidate)
    return None


def _command(spec, root):
    for argv in spec["commands"]:
        binary = _find_binary(argv[0], root)
        if binary:
            return [binary, *argv[1:]]
    return None


def workspace_root(path, project_root):
    """
    The folder a server for [path] should index: the nearest one above it with one of its family's marker
    files (package.json, go.mod, Cargo.toml...), else [project_root] when it holds [path], else [path]'s folder.
    The search goes past [project_root], up to the home folder: agents often pass a subfolder of the project
    (src/, one package of a monorepo) as the root, and the server needs the project's own configuration.
    """
    spec = spec_for(path)
    top = Path(project_root).resolve()
    folder = Path(path).resolve().parent
    stop = {Path("/"), Path.home().resolve()}
    if spec is not None:
        current = folder
        while current not in stop and current.parent != current:
            if any((current / marker).exists() for marker in spec["markers"]):
                return current
            current = current.parent
    if top.is_file():
        top = top.parent
    return top if (folder == top or top in folder.parents) else folder


# ----------------------------------------------------------------------------- positions


def _uri(path):
    return Path(path).resolve().as_uri()


def _path(uri):
    parsed = urllib.parse.urlparse(uri)
    if parsed.scheme != "file":
        return None
    # Resolved, like the files server's own paths, so a symlinked project folder compares equal.
    return str(Path(urllib.parse.unquote(parsed.path)).resolve())


_LINES = {}


def _lines(path):
    path = str(path)
    try:
        stat = os.stat(path)
    except OSError:
        return []
    key = (stat.st_mtime_ns, stat.st_size)
    cached = _LINES.get(path)
    if cached and cached[0] == key:
        return cached[1]
    try:
        with open(path, encoding="utf-8", errors="replace") as handle:
            lines = handle.read().split("\n")
    except OSError:
        lines = []
    if len(_LINES) > 256:
        _LINES.clear()
    _LINES[path] = (key, lines)
    return lines


def _utf16(text):
    return len(text.encode("utf-16-le")) // 2


def to_lsp(path, line, column):
    """A 1-based line and a 0-based character column to an LSP position (UTF-16 units)."""
    lines = _lines(path)
    text = lines[line - 1] if 0 < line <= len(lines) else ""
    return {"line": max(line - 1, 0), "character": _utf16(text[:column])}


def from_lsp(path, position):
    """An LSP position to (1-based line, 0-based character column)."""
    number = int(position.get("line", 0))
    units = int(position.get("character", 0))
    lines = _lines(path)
    text = lines[number] if 0 <= number < len(lines) else ""
    count = 0
    for index, char in enumerate(text):
        if count >= units:
            return number + 1, index
        count += 2 if ord(char) > 0xFFFF else 1
    return number + 1, len(text)


# The last answer _locations read on this thread, with what it found: one answer is read several times
# (checked, then its files noted), and with thousands of references each read costs seconds.
_LAST_LOCATIONS = threading.local()


def _location_of(item):
    """(path, line, column) of one Location or LocationLink, or None when it names no file or range."""
    if not isinstance(item, dict):
        return None
    uri = item.get("uri") or item.get("targetUri")
    span = item.get("range") or item.get("targetSelectionRange") or item.get("targetRange")
    path = _path(uri) if isinstance(uri, str) else None
    if path is None or not isinstance(span, dict):
        return None
    line, column = from_lsp(path, span.get("start") or {})
    return (path, line, column)


def _locations(result):
    """[(path, line, column)] from a Location, Location[], LocationLink[] or null."""
    if result is None:
        return []
    last = getattr(_LAST_LOCATIONS, "pair", None)
    if last is not None and last[0] is result:
        return list(last[1])
    items = [result] if isinstance(result, dict) else result
    found = (_location_of(item) for item in items)
    unique = list(dict.fromkeys(entry for entry in found if entry is not None))
    _LAST_LOCATIONS.pair = (result, unique)
    return list(unique)


# ----------------------------------------------------------------------------- client


def _load_libc():
    try:
        import ctypes

        return ctypes.CDLL(None, use_errno=True)
    except Exception:  # noqa: BLE001 - no prctl here; the atexit hook still stops servers
        return None


# Looked up here, before any thread starts: a forked child must not import, dlopen or look a symbol up
# (see _die_with_parent).
_PRCTL = getattr(_load_libc(), "prctl", None)


def _die_with_parent():
    # Runs in the child before exec: the kernel stops the server if the files server dies without
    # cleaning up (PR_SET_PDEATHSIG = 1), so it never outlives the agent. Only a plain call here.
    if _PRCTL is not None:
        try:
            _PRCTL(1, signal.SIGTERM)
        except Exception:  # noqa: BLE001 - best effort
            pass


# Servers that run the project's build as they load it, downloading what it needs: started only when builds
# are allowed (see builds_allowed). rust-analyzer and gopls are started either way, kept offline without it.
BUILDING_SERVERS = {
    "kotlin-language-server": "runs the project's Gradle build",
    "ruby-lsp": "runs Bundler to install the project's gems",
    "zls": "runs the project's build.zig",
    "sourcekit-lsp": "resolves and builds the Swift package",
}
# Families whose server is started differently when builds are allowed, so a running one is restarted.
OFFLINE_FAMILIES = {"rust", "go"}

# rust-analyzer without builds: Cargo offline (no crates fetched, no registry index updated), and nothing
# compiled: no build scripts or proc macros (both run `cargo check` on the whole workspace) and no check
# on save. The workspace still loads where its dependencies are already in Cargo's cache.
RUST_OFFLINE_SETTINGS = {
    "cargo": {"buildScripts": {"enable": False}, "extraEnv": {"CARGO_NET_OFFLINE": "true"}},
    "procMacro": {"enable": False},
    "checkOnSave": False,
}


def _server_env(family, builds):
    """The environment a server starts with: without [builds], one that keeps its tools from downloading."""
    env = dict(os.environ)
    if builds:
        return env
    if family == "rust":
        # Also covers the `cargo metadata` it runs first. A rust-toolchain.toml would otherwise have rustup
        # download a whole toolchain on the first cargo call.
        env.update({"CARGO_NET_OFFLINE": "true", "RUSTUP_AUTO_INSTALL": "0"})
    elif family == "go":
        # No module fetched from the proxy, and no toolchain a go.mod asks for.
        env.update({"GOPROXY": "off", "GOTOOLCHAIN": "local"})
    return env


def _settings(family, builds):
    """The settings a server gets at start and when it asks for its configuration, or None."""
    if family == "rust" and not builds:
        return RUST_OFFLINE_SETTINGS
    return None


def _initialization_options(family, argv, root, builds=False):
    """Server-specific initializationOptions, or None."""
    if family == "rust":
        return _settings(family, builds)
    if family == "js" and Path(argv[0]).name == "typescript-language-server":
        # Left to itself it fetches @types packages for imports it cannot resolve, with npm: a download on a
        # tool call, and memory to load them. A project without node_modules leaves many; one with it needs none.
        options = {"disableAutomaticTypingAcquisition": True}
        # It needs TypeScript itself: the project's own, else one installed beside the server (npm i -g puts both there).
        if Path(root, "node_modules/typescript/lib/tsserver.js").is_file():
            return options
        for folder in Path(argv[0]).resolve().parents:
            tsserver = folder / "node_modules/typescript/lib/tsserver.js"
            if folder.name == "node_modules":
                tsserver = folder / "typescript/lib/tsserver.js"
            if tsserver.is_file():
                return dict(options, tsserver={"path": str(tsserver)})
        return options
    return None


class Client:
    """One language server process for one (family, root), spoken to over stdio."""

    # It no longer reads, and its process did not end within EXIT_WAIT_S of that.
    lingers = False

    def __init__(self, family, root, argv, builds=False):
        self.family = family
        self.root = Path(root)
        self.argv = argv
        self.name = Path(argv[0]).name
        # Whether it may download dependencies and run the project's build (see builds_allowed).
        self.builds = builds
        self.write_lock = threading.Lock()
        self.state_lock = threading.Condition()
        # Held around one tool call's open-sync-ask-remember steps (see _position_request): the files server
        # answers calls on several threads, and two of them opening the same document at once would send it
        # twice or with the wrong version. Requests to one server wait their turn; other work goes on.
        self.use_lock = threading.RLock()
        self.pending = {}
        self.next_id = 0
        self.progress = {}  # token -> when it last reported, for each work in progress
        self.progress_seen = False
        self.progress_changed = time.monotonic()
        self.quiescent = None  # rust-analyzer's experimental/serverStatus, when it sends one
        # Its health and message there: "error" once it could not load the project (cargo metadata failed).
        self.health = None
        self.health_message = ""
        self.started = time.monotonic()
        # Files changed on disk after this may hold text the server read before the change (see fresh_paths).
        self.born_ns = time.time_ns()
        self.docs = OrderedDict()  # path -> (version, mtime_ns, size)
        self.seen = {}  # path -> (mtime_ns, size) of files in answers that are not open, to report later edits
        self.capabilities = {}
        self.last_used = time.monotonic()
        # Calls handed this client by client_for and not yet done with it; only an unused one is stopped.
        self.users = 0
        self.key = None  # (family, root) it is kept under, set by client_for
        self.answered = False
        self.loaded = False  # a non-empty answer came back, so the project has loaded
        self.load_s = None  # how long the project took to load, once it has
        self.thin_wait_s = 0.0  # spent waiting for a fresh server's empty answer to fill out
        self.dead = None
        self.proc = subprocess.Popen(
            argv,
            cwd=str(self.root),
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            env=_server_env(family, builds),
            preexec_fn=_die_with_parent,
        )
        threading.Thread(target=self._read_loop, name=f"lsp-{self.name}", daemon=True).start()
        try:
            self._initialize()
        except BaseException:
            # Not handed out, so nothing else would ever stop it.
            self.stop()
            raise

    # -- wire

    def _send(self, message):
        body = json.dumps(message, ensure_ascii=False).encode("utf-8")
        with self.write_lock:
            if self.proc.poll() is not None:
                raise LspError(f"{self.name} has exited")
            try:
                self.proc.stdin.write(b"Content-Length: %d\r\n\r\n" % len(body) + body)
                self.proc.stdin.flush()
            except (BrokenPipeError, OSError, ValueError) as exc:
                # A server that goes closes its end a moment before its process ends. Without the wait it would still
                # look alive: this exit would not be counted (see DEAD_WAIT_S), and the next call would try it again.
                # Once: one call can send it many files, and each of them would wait.
                if not self.lingers:
                    try:
                        self.proc.wait(timeout=EXIT_WAIT_S)
                    except subprocess.TimeoutExpired:
                        self.lingers = True
                raise LspError(f"{self.name} stopped reading: {exc}") from exc

    def _read_loop(self):
        stream = self.proc.stdout
        try:
            while True:
                length = None
                while True:
                    header = stream.readline()
                    if not header:
                        raise EOFError
                    header = header.strip()
                    if not header:
                        break
                    name, _, value = header.decode("ascii", "replace").partition(":")
                    if name.strip().lower() == "content-length":
                        length = int(value.strip())
                if length is None:
                    continue
                body = stream.read(length)
                if len(body) < length:
                    raise EOFError
                try:
                    message = json.loads(body.decode("utf-8", "replace"))
                except ValueError:
                    continue
                if isinstance(message, dict):
                    self._dispatch(message)
        except (EOFError, OSError, ValueError):
            pass
        with self.state_lock:
            self.dead = self.dead or f"{self.name} exited"
            for slot in self.pending.values():
                slot["done"] = True
            self.state_lock.notify_all()

    def _dispatch(self, message):
        if "method" in message and "id" in message:
            self._answer(message)
            return
        if "id" in message:
            with self.state_lock:
                slot = self.pending.get(message["id"])
                if slot is not None:
                    slot.update(done=True, result=message.get("result"), error=message.get("error"))
                    self.state_lock.notify_all()
            return
        if message.get("method") == "$/progress":
            params = message.get("params") or {}
            if str(params.get("token")).startswith(OWN_PROGRESS):
                return  # the work of one of this client's requests, not the server loading its project
            token = json.dumps(params.get("token"))
            kind = (params.get("value") or {}).get("kind")
            with self.state_lock:
                now = time.monotonic()
                if kind == "begin":
                    self.progress[token] = now
                    self.progress_seen = True
                elif kind == "end":
                    self.progress.pop(token, None)
                elif token in self.progress:
                    self.progress[token] = now
                self.progress_changed = now
                self.state_lock.notify_all()
        elif message.get("method") == "experimental/serverStatus":
            params = message.get("params") or {}
            with self.state_lock:
                self.quiescent = params.get("quiescent") is True
                self.health = params.get("health")
                self.health_message = str(params.get("message") or "").strip()
                self.progress_changed = time.monotonic()
                self.state_lock.notify_all()

    def _answer(self, message):
        method = message.get("method")
        params = message.get("params") or {}
        result = None
        if method == "workspace/configuration":
            # The same settings as at start: rust-analyzer takes what it is sent here over its initializationOptions.
            settings = _settings(self.family, self.builds)
            result = [
                settings if settings is not None and (item or {}).get("section") in (None, "", "rust-analyzer") else None
                for item in params.get("items") or []
            ]
        elif method == "workspace/workspaceFolders":
            result = [{"uri": _uri(self.root), "name": self.root.name or "root"}]
        try:
            self._send({"jsonrpc": "2.0", "id": message["id"], "result": result})
        except LspError:
            pass

    def notify(self, method, params):
        self._send({"jsonrpc": "2.0", "method": method, "params": params})

    def request(self, method, params, timeout, loading_until=None):
        """
        The answer to one request. With [loading_until] (a monotonic time), a server that reports that it
        is loading its project while the answer is awaited is given only until then (LspLoading after).
        """
        with self.state_lock:
            self.next_id += 1
            mid = self.next_id
            slot = {"done": False}
            self.pending[mid] = slot
        self.last_used = time.monotonic()
        if isinstance(params, dict) and method.startswith("textDocument/"):
            params = dict(params, workDoneToken=f"{OWN_PROGRESS}{mid}")
        try:
            timeout = _capped(timeout)
            self._send({"jsonrpc": "2.0", "id": mid, "method": method, "params": params})
            deadline = time.monotonic() + timeout
            loading = False
            with self.state_lock:
                while not slot["done"]:
                    now = time.monotonic()
                    if loading_until is not None and self._in_progress() and now >= loading_until:
                        loading = True
                        break
                    left = deadline - now
                    if left <= 0:
                        break
                    self.state_lock.wait(min(left, 0.25) if loading_until is not None else left)
        finally:
            with self.state_lock:
                self.pending.pop(mid, None)
        if not slot["done"]:
            try:
                self.notify("$/cancelRequest", {"id": mid})
            except LspError:
                pass
            if loading:
                raise self._still_loading()
            raise LspError(f"{self.name} did not answer {method} within {timeout} s (still indexing?)")
        if self.dead and "result" not in slot:
            raise LspError(self.dead)
        if slot.get("error"):
            message = str(slot["error"].get("message", slot["error"])).strip().rstrip(".")
            raise LspError(f"{self.name}: {message}")
        self.last_used = time.monotonic()
        return slot.get("result")

    # -- lifecycle

    def _initialize(self):
        root_uri = _uri(self.root)
        capabilities = {
            "general": {"positionEncodings": ["utf-16"]},
            "experimental": {"serverStatusNotification": True},
            "window": {"workDoneProgress": True},
            "workspace": {
                "configuration": True,
                "workspaceFolders": True,
                "applyEdit": False,
                "didChangeWatchedFiles": {"dynamicRegistration": False},
            },
            "textDocument": {
                "synchronization": {"didSave": False, "dynamicRegistration": False},
                "definition": {"linkSupport": True},
                "declaration": {"linkSupport": True},
                "implementation": {"linkSupport": True},
                "references": {},
                "rename": {"prepareSupport": False},
                "documentSymbol": {"hierarchicalDocumentSymbolSupport": True},
                "publishDiagnostics": {},
            },
        }
        result = self.request(
            "initialize",
            {
                "processId": os.getpid(),
                "clientInfo": {"name": "and-code-files"},
                "rootUri": root_uri,
                "rootPath": str(self.root),
                "workspaceFolders": [{"uri": root_uri, "name": self.root.name or "root"}],
                "capabilities": capabilities,
                "initializationOptions": _initialization_options(self.family, self.argv, self.root, self.builds),
            },
            FIRST_REQUEST_TIMEOUT_S,
        )
        self.capabilities = (result or {}).get("capabilities") or {}
        self.notify("initialized", {})

    def alive(self):
        return self.dead is None and self.proc.poll() is None

    def stop(self):
        if self.proc.poll() is None:
            try:
                self.request("shutdown", None, 2)
                self.notify("exit", None)
            except LspError:
                pass
            try:
                self.proc.wait(timeout=2)
            except subprocess.TimeoutExpired:
                self.proc.terminate()
                try:
                    self.proc.wait(timeout=2)
                except subprocess.TimeoutExpired:
                    self.proc.kill()
        self.dead = self.dead or "stopped"

    # -- documents

    def refresh(self):
        """
        Brings the server up to date with the disk before a request: open documents edited since are sent
        again (gone ones closed), and edits to files it named in earlier answers are reported as file changes.
        """
        for path, (_, mtime, size) in list(self.docs.items()):
            try:
                stat = os.stat(path)
            except OSError:
                self.docs.pop(path, None)
                self.notify("textDocument/didClose", {"textDocument": {"uri": _uri(path)}})
                continue
            if (stat.st_mtime_ns, stat.st_size) != (mtime, size):
                self.sync(path, touch=False)
        changes = []
        for path, known in list(self.seen.items()):
            try:
                stat = os.stat(path)
                now = (stat.st_mtime_ns, stat.st_size)
            except OSError:
                now = None
            if now != known:
                changes.append({"uri": _uri(path), "type": 2 if now else 3})
                if now:
                    self.seen[path] = now
                else:
                    self.seen.pop(path)
        if changes:
            self.notify("workspace/didChangeWatchedFiles", {"changes": changes})

    def remember(self, paths):
        """Notes the files an answer named, so that a later edit to one is reported (see refresh)."""
        for path in paths:
            if path in self.docs or path in self.seen or len(self.seen) >= 2000:
                continue
            try:
                stat = os.stat(path)
            except OSError:
                continue
            self.seen[path] = (stat.st_mtime_ns, stat.st_size)

    def fresh_paths(self, paths, limit=16):
        """
        Of [paths] (files an answer named), those neither open nor noted yet that changed on disk after the
        server started: it may have loaded them itself, through an import, before the change, and no one
        told it of the change since.
        """
        fresh = []
        for path in dict.fromkeys(paths):
            if path in self.docs or path in self.seen:
                continue
            try:
                if os.stat(path).st_mtime_ns > self.born_ns:
                    fresh.append(path)
            except OSError:
                continue
            if len(fresh) >= limit:
                break
        return fresh

    def sync(self, path, touch=True):
        """Opens [path] in the server, or sends its new text when it changed on disk since."""
        path = str(Path(path).resolve())
        try:
            stat = os.stat(path)
        except OSError as exc:
            raise LspError(f"cannot read {path}: {exc}") from exc
        if stat.st_size > MAX_DOC_BYTES:
            raise LspError(f"{path} is too big for the language server ({stat.st_size} bytes)")
        known = self.docs.get(path)
        if known and known[1:] == (stat.st_mtime_ns, stat.st_size):
            if touch:
                self.docs.move_to_end(path)
            return
        with open(path, encoding="utf-8", errors="replace") as handle:
            text = handle.read()
        uri = _uri(path)
        if known:
            version = known[0] + 1
            self.notify("textDocument/didChange", {"textDocument": {"uri": uri, "version": version}, "contentChanges": [{"text": text}]})
        else:
            version = 1
            language = LANGUAGE_IDS.get(Path(path).suffix.lower(), "plaintext")
            self.notify("textDocument/didOpen", {"textDocument": {"uri": uri, "languageId": language, "version": version, "text": text}})
        self.docs[path] = (version, stat.st_mtime_ns, stat.st_size)
        self.seen.pop(path, None)
        if touch:
            self.docs.move_to_end(path)
        while len(self.docs) > MAX_OPEN_DOCS:
            old, (_, mtime, size) = self.docs.popitem(last=False)
            self.notify("textDocument/didClose", {"textDocument": {"uri": _uri(old)}})
            # Closed, the server reads it from disk again; later edits are reported as file changes.
            self.seen[old] = (mtime, size)

    def _in_progress(self):
        """Whether some work is in progress (called with state_lock held); reports gone stale are dropped."""
        now = time.monotonic()
        for token, at in list(self.progress.items()):
            if now - at > PROGRESS_STALE_S:
                del self.progress[token]
        return bool(self.progress)

    def _mark_loaded(self):
        if not self.loaded and self.progress_seen:
            # The last progress report is when the load ended; an answer may come much later. A server that
            # reports no progress gives no load time: its first answer may come long after a warm-up started it.
            self.load_s = max(0.0, self.progress_changed - self.started)
        self.loaded = True
        # It answered with the project behind it: whatever became of an earlier server of this project is past.
        with _LOCK:
            _DEAD.pop(getattr(self, "key", None), None)

    def idle_limit(self):
        """Seconds this server is kept without a request: longer when its project was slow to load."""
        base = _idle_seconds()
        if os.environ.get(IDLE_ENV) or not self.load_s:
            return base
        return max(base, min(MAX_IDLE_S, LOAD_IDLE_FACTOR * self.load_s))

    def busy(self):
        """Whether the server says it is still loading or indexing (or has only just started)."""
        now = time.monotonic()
        if self.dead is not None:
            return False
        if self._in_progress() or self.quiescent is False:
            return True
        # Servers report the indexing they start a moment after `initialized`, and one task often follows
        # another, so ask only once nothing has been reported for a short while.
        if not self.progress_seen and self.quiescent is None and now - self.started < START_GRACE_S:
            return True
        return now - self.progress_changed < SETTLE_S

    def wait_ready(self, limit, loading_until=None):
        """
        Waits (up to [limit] s) until the server reports no work in progress; False if it is still busy.
        Once it reports progress, the wait ends at [loading_until] (a monotonic time) if that is sooner.
        """
        left = _time_left()
        if left is not None:
            limit = min(limit, max(0.0, left - 5))
        deadline = time.monotonic() + limit
        with self.state_lock:
            while self.busy():
                if loading_until is not None and self.progress_seen:
                    deadline = min(deadline, loading_until)
                left = deadline - time.monotonic()
                if left <= 0:
                    return False
                self.state_lock.wait(min(left, 0.25))
        return True

    def unresolved(self):
        """LspUnloaded when the server says it could not load the project, else None."""
        with self.state_lock:
            health, message = self.health, self.health_message
        if health != "error":
            return None
        detail = _shorten_message(message) or "it reported an error loading it"
        if self.family == "rust" and not self.builds:
            return LspUnloaded(
                f"{self.name} could not load the Cargo workspace while kept offline ({detail}); its dependencies are "
                "probably not downloaded. With the user's go-ahead, allow_build: true lets it fetch crates and run "
                "build scripts: on a big workspace that can be gigabytes and a long compile"
            )
        return LspUnloaded(f"{self.name} could not load the project ({detail}), so its answer is not complete")

    def _still_loading(self):
        return LspLoading(
            f"{self.name} is still loading the project ({round(time.monotonic() - self.started)} s since it started),"
            " so its answer would be partial; ask again in a little while for its whole answer"
        )

    def _loading(self, wait=True):
        """
        Whether the server is loading its project: then an answer it has just given is partial. With [wait],
        it is given PROGRESS_AFTER_S to say so. Only work still in progress counts: some servers report each
        request's own work under a token of their own (pyright, when a client sends none), and that work has
        ended by the time its answer arrives.
        """
        limit = PROGRESS_AFTER_S if wait else 0.0
        left = _time_left()
        if left is not None:
            limit = min(limit, max(0.0, left - 1))
        deadline = time.monotonic() + limit
        with self.state_lock:
            while not self._in_progress() and self.quiescent is not False:
                left = deadline - time.monotonic()
                if left <= 0:
                    return False
                self.state_lock.wait(min(left, 0.1))
        return True

    def ask(self, method, params, thin=None):
        """
        A request once the server is ready. Until one answer has had something in it, an answer for which
        [thin] is true (no references yet, say) is asked again a few times, since some servers answer before
        their project has loaded without saying that they are loading.
        """
        timeout = REQUEST_TIMEOUT_S if self.answered else FIRST_REQUEST_TIMEOUT_S
        # All this call waits for a server that says it is loading its project, before and after asking.
        # This also shortens the first call's wait for a server's start-up indexing (gopls, rust-analyzer,
        # clangd) from QUIET_WAIT_S to LOAD_WAIT_S once it reports progress: the caller then gets name
        # matches and a note to ask again, rather than an agent's whole tool timeout spent waiting.
        load_until = time.monotonic() + (LOAD_WAIT_S if not self.answered else LOAD_RECHECK_S)
        self._wait_to_ask(load_until)
        # A server that starts loading the project before it answers may not answer until the load ends.
        asked_at = time.monotonic()
        try:
            result = self.request(method, params, timeout, loading_until=None if self.loaded else load_until)
        except LspLoading:
            self.answered = True  # it has been seen loading: a later call waits LOAD_RECHECK_S
            raise
        if not self.loaded and self._loading():
            return self._ask_after_load(method, params, timeout, load_until)
        result = self._ask_while_thin(method, params, timeout, thin, result, THIN_WAIT_S - (time.monotonic() - asked_at))
        self.answered = True
        if thin is not None and not thin(result):
            self._mark_loaded()
        return result

    def _wait_to_ask(self, load_until):
        """Waits for the server to be ready; raises LspLoading when it says it is still loading the project."""
        if self.loaded:
            self.wait_ready(5)
        elif not self.wait_ready(QUIET_WAIT_S if not self.answered else 5, loading_until=load_until):
            if self._loading(wait=False):
                # It says it is still loading the project: no answer before the load ends is whole.
                self.answered = True
                raise self._still_loading()

    def _ask_after_load(self, method, params, timeout, load_until):
        """
        The answer came from what the server had read before it started loading the project: a few
        references in one file where there are thousands. Wait for the load, within this call's time,
        and ask again; past that, the caller falls back to name matches while the server loads on.
        """
        self.answered = True
        if not self.wait_ready(load_until - time.monotonic()):
            raise self._still_loading()
        result = self.request(method, params, timeout, loading_until=load_until)
        if self._loading(wait=False):
            raise self._still_loading()
        self._mark_loaded()
        return result

    def _ask_while_thin(self, method, params, timeout, thin, result, budget):
        """Asks again, a few times while the server is fresh, while [thin] says the answer is still empty: within
        [budget] seconds for this call and THIN_WAIT_S in all for the server, so that the calls after the first
        do not each wait the same few seconds for an answer that has not changed."""
        if thin is None:
            return result
        tries = 0
        while (
            not self.loaded
            and thin(result)
            and tries < 4
            and time.monotonic() - self.started < FRESH_S
            and budget >= 1.0
            and self.thin_wait_s < THIN_WAIT_S
        ):
            tries += 1
            waited = time.monotonic()
            time.sleep(1.0 * tries)
            self.wait_ready(5)
            result = self.request(method, params, timeout)
            waited = time.monotonic() - waited
            budget -= waited
            self.thin_wait_s += waited
        return result


# ----------------------------------------------------------------------------- servers


_CLIENTS = OrderedDict()  # (family, root) -> Client
_FAILED = {}  # (family, root) -> (time, reason): not retried for a minute
_DEAD: dict = {}  # (family, root) -> (time, exits in a row[, reason]): not started again for a while after each
_LOCK = threading.RLock()
# Guards each Client.users count alone: a call that has its answer gives its server back without
# waiting while _LOCK is held to start or stop a server.
_USERS_LOCK = threading.Lock()
_REAPER = {"thread": None}


def _shorten_message(text, limit=160):
    """The first lines of a server's status message, on one line."""
    lines = [line.strip() for line in str(text or "").splitlines() if line.strip()]
    joined = " ".join(lines[:2])
    return joined if len(joined) <= limit else joined[: limit - 1] + "…"


def _reap_idle():
    while True:
        time.sleep(min(30, max(1, _idle_seconds() / 4)))
        # Turned off in the settings: stop the servers now rather than after the idle time.
        off = not enabled()
        with _LOCK:
            stale = []
            for key, client in _CLIENTS.items():
                if not client.alive() or (client.users == 0 and (off or time.monotonic() - client.last_used > client.idle_limit())):
                    stale.append(key)
                    # One that went on its own is remembered, so that it is not started again at once (DEAD_WAIT_S).
                    if not client.alive() and client.dead != "stopped" and client.users == 0:
                        _DEAD[key] = (time.monotonic(), (_DEAD.get(key) or (0, 0))[1] + 1)
            for key in stale:
                _CLIENTS.pop(key).stop()


_WATCHDOG = {"thread": None}
_PAGE_SIZE = os.sysconf("SC_PAGE_SIZE")


def _memory_cap_mb():
    """The memory cap for all the language servers together, in MB; 0 for none (see MEMORY_ENV)."""
    try:
        return max(0, int(os.environ.get(MEMORY_ENV, MEMORY_CAP_MB)))
    except ValueError:
        return MEMORY_CAP_MB


def _process_parents():
    """
    {pid: parent pid} of every process, from /proc; empty where it cannot be read, and then the watchdog
    stops nothing, as a memory it cannot measure is no reason to stop a server.
    """
    parents = {}
    try:
        entries = os.listdir("/proc")
    except OSError:
        return parents
    for entry in entries:
        if not entry.isdigit():
            continue
        try:
            with open(f"/proc/{entry}/stat") as handle:
                fields = handle.read().rpartition(")")[2].split()
            parents[int(entry)] = int(fields[1])
        except (OSError, IndexError, ValueError):
            continue
    return parents


def _tree_pids(pid, parents=None):
    """[pid] and the pid of every process below it: a server keeps most of its memory in children
    (typescript-language-server in tsserver, pyright in node). [parents] is _process_parents() when the caller
    read it already, so that one reading of /proc serves every server."""
    parents = _process_parents() if parents is None else parents
    tree = {pid}
    while True:
        below = {child for child, parent in parents.items() if parent in tree} - tree
        if not below:
            return list(tree)
        tree |= below


def _tree_mb(pid, parents=None):
    """Resident memory of process [pid] and all below it, in MB."""
    total = 0
    for member in _tree_pids(pid, parents):
        try:
            with open(f"/proc/{member}/statm") as handle:
                total += int(handle.read().split()[1]) * _PAGE_SIZE
        except (OSError, IndexError, ValueError):
            continue
    return total // 1048576


def _watch_memory():
    """
    Stops a language server once all of them together hold more resident memory than the cap (see
    _memory_cap_mb): the largest one no call is using, or else the largest, since the system kills the whole
    app over memory and not just a server. A call waiting on it gets its exit and answers by name, and the
    server is not started again for a while (DEAD_WAIT_S), with the reason in place of "exited on its own".
    """
    while True:
        time.sleep(MEMORY_POLL_S)
        cap = _memory_cap_mb()
        if cap <= 0:
            continue
        if not _CLIENTS:
            continue  # nothing runs: /proc is not read, as a full scan of it costs under PRoot
        parents = _process_parents()  # one reading of /proc for every server, and for the stop
        with _LOCK:
            alive = [(key, client, _tree_mb(client.proc.pid, parents)) for key, client in _CLIENTS.items() if client.alive()]
            held = sum(mb for _, _, mb in alive)
            if held <= cap:
                continue
            key, victim, _ = max(alive, key=lambda item: (item[1].users == 0, item[2]))
            _CLIENTS.pop(key)
            reason = f"{victim.name} was stopped over the memory cap ({held} MB of {cap} MB in language servers)"
            victim.dead = reason
            for member in _tree_pids(victim.proc.pid, parents):
                try:
                    os.kill(member, signal.SIGKILL)
                except OSError:
                    pass
            try:
                # Reaped here and now, not when a later server start happens to collect it.
                victim.proc.wait(timeout=2)
            except subprocess.TimeoutExpired:
                pass
            _DEAD[key] = (time.monotonic(), (_DEAD.get(key) or (0, 0))[1] + 1, reason)


def stop_all():
    with _LOCK:
        while _CLIENTS:
            _, client = _CLIENTS.popitem()
            client.stop()


atexit.register(stop_all)


def running():
    """[(server name, root)] of the servers running now."""
    with _LOCK:
        return [(client.name, str(client.root)) for client in _CLIENTS.values() if client.alive()]


def client_for(path, project_root, evict=True, may_start=None):
    """
    (Client, None) for [path]'s language, or (None, why not) when there is none to ask. A client handed out
    counts as in use until [release]: it is not stopped to make room for another server meanwhile. With
    [evict] false, no idle server is stopped to make room: none is started when every slot is taken. With
    [may_start], a server is started only when may_start(argv, root) is true for the command chosen now.
    A call that began with begin_call starts at most MAX_STARTS_PER_CALL servers: past that it gets (None,
    why not), and no server is stopped for it.
    """
    if not enabled():
        return None, None
    spec = spec_for(path)
    if spec is None:
        return None, f"no language server is known for {Path(path).suffix or 'these'} files"
    root = workspace_root(path, project_root)
    key = (spec["family"], str(root))
    with _LOCK:
        # Counted from here, so that a call past its count stops no server to make room for one it may not start.
        starts = getattr(_CALL, "starts", None)
        at_count = starts is not None and starts >= MAX_STARTS_PER_CALL
        builds = builds_allowed()
        client = _CLIENTS.get(key)
        if client is not None and client.alive() and builds and not client.builds and spec["family"] in OFFLINE_FAMILIES:
            # Started offline by an earlier call; this one may build, so it starts again with its downloads on.
            with _USERS_LOCK:
                unused = client.users == 0
            # Not when this call may start no more: the offline one serves it, and a later call starts it afresh.
            if unused and not at_count:
                _CLIENTS.pop(key).stop()
                _FAILED.pop(key, None)
                client = None
        if client is not None and client.alive():
            _CLIENTS.move_to_end(key)
            client.last_used = time.monotonic()
            with _USERS_LOCK:
                client.users += 1
            return client, None
        if client is not None:
            _CLIENTS.pop(key, None)
            with _USERS_LOCK:
                unused = client.users == 0
            if client.dead != "stopped" and unused:
                # It went on its own between calls (see DEAD_WAIT_S); one a call is still using tells of it itself.
                _DEAD[key] = (time.monotonic(), (_DEAD.get(key) or (0, 0))[1] + 1)
        if getattr(_NO_START, "on", False):
            return None, "none is running for this project, and this call does not start one"
        failed = _FAILED.get(key)
        if failed and time.monotonic() - failed[0] < 60:
            return None, failed[1]
        argv = _command(spec, root)
        if argv is None:
            names = ", ".join(command[0] for command in spec["commands"])
            return None, f"no language server installed for {spec['family']} files (looked for {names})"
        dead = _DEAD.get(key)
        if dead is not None:
            # The count stays until a server of this project answers with the project behind it (_mark_loaded),
            # so each exit in a row waits longer than the one before.
            wait = DEAD_WAIT_S[min(len(DEAD_WAIT_S), dead[1]) - 1]
            left = wait - (time.monotonic() - dead[0])
            if left > 0:
                # One stopped over the memory cap says so in place of this; it is counted like an exit.
                why = dead[2] if len(dead) > 2 else f"{Path(argv[0]).name} exited on its own {dead[1]} time(s) in a row"
                return None, f"{why}, so it is not started again for {round(left)} s"
        if may_start is not None and not may_start(argv, root):
            return None, f"{Path(argv[0]).name} is not started from here"
        what = BUILDING_SERVERS.get(Path(argv[0]).name)
        if what and not builds:
            return None, (
                f"{Path(argv[0]).name} was not started: it {what}, which can download and compile; "
                "with the user's go-ahead, allow_build: true starts it"
            )
        left = _time_left()
        if left is not None and left < MIN_START_S:
            return None, f"not enough time left in this call to start {Path(argv[0]).name}"
        if not evict and len(_CLIENTS) >= MAX_SERVERS:
            return None, f"the {MAX_SERVERS} language servers that can run at once are running"
        if at_count:
            return None, (
                f"this call already started {MAX_STARTS_PER_CALL} language server(s), the most for one answer, "
                f"so {Path(argv[0]).name} is not started for {root}"
            )
        while len(_CLIENTS) >= MAX_SERVERS:
            # The least recently used server that no call is using; stopping one in use would cut that
            # call's answer short. With every one busy, this call answers by name like any other refusal.
            idle_key = next((k for k, c in _CLIENTS.items() if c.users == 0), None)
            if idle_key is None:
                return None, f"the {MAX_SERVERS} language servers that can run at once are busy with other calls"
            _CLIENTS.pop(idle_key).stop()
        try:
            client = Client(spec["family"], root, argv, builds)
        except (OSError, LspError) as exc:
            reason = f"{Path(argv[0]).name} did not start: {exc}"
            # Cut short by this call's time budget, it may start fine next time; otherwise wait a minute.
            if left is None or left >= FIRST_REQUEST_TIMEOUT_S + 5:
                _FAILED[key] = (time.monotonic(), reason)
            return None, reason
        with _USERS_LOCK:
            client.users += 1
        _CLIENTS[key] = client
        client.key = key
        if starts is not None:
            _CALL.starts = starts + 1
        if _WATCHDOG["thread"] is None:
            _WATCHDOG["thread"] = threading.Thread(target=_watch_memory, name="lsp-memory", daemon=True)
            _WATCHDOG["thread"].start()
        if _REAPER["thread"] is None:
            _REAPER["thread"] = threading.Thread(target=_reap_idle, name="lsp-reaper", daemon=True)
            _REAPER["thread"].start()
        return client, None


def release(client):
    """Ends one call's use of [client], from client_for."""
    with _USERS_LOCK:
        client.users = max(0, client.users - 1)


# The servers a read may start: they only parse the project. Others run its build code as they load it
# (rust-analyzer build scripts and proc macros, kotlin-language-server Gradle, ruby-lsp Bundler, zls
# build.zig, sourcekit-lsp Package.swift, gopls a toolchain go.mod asks for, pylsp mypy plugins), so they
# start only from the tools that ask a server questions (see AndCodeReadTools.LANGUAGE_SERVER_TOOLS).
WARM_SERVERS = {"pyright-langserver", "basedpyright-langserver", "typescript-language-server", "vtsls", "clangd"}
_WARMING = set()  # (family, root) of servers being started by warm
_WARM_QUEUE = deque()  # (path, project root, key) waiting for the warm-up thread
_WARMER = {"thread": None}
_WARM_READY = threading.Condition()


def warm(path, project_root):
    """
    Starts the server for [path] in the background and opens [path] in it, so it loads the project while
    the agent reads: typescript-language-server loads a project only once a file of it is open, which on a
    big repository took the whole of the first call's wait. A server already running for [path] counts the
    read as use, so it is not stopped for being idle while the agent works in its project.

    Does nothing when servers are off, the file is not a source file, no server is installed for it, one
    is starting or stopping, no slot is free, or the server could run the project's code: a read must
    never do that (see AndCodeReadTools.LANGUAGE_SERVER_TOOLS), so only WARM_SERVERS are started, and
    not from node_modules/.bin or a virtualenv, nor typescript-language-server or vtsls where the project
    has its own TypeScript.
    """
    if not enabled():
        return False
    spec = spec_for(path)
    if spec is None or not Path(path).is_file():
        return False
    root = workspace_root(path, project_root)
    key = (spec["family"], str(root))
    argv = _command(spec, root)
    if argv is None or not _may_warm(argv, spec["family"], root, project_root):
        return False
    # Never wait here: the lock is held while a server starts, and this runs before every read and edit.
    if not _LOCK.acquire(blocking=False):
        return False
    try:
        client = _CLIENTS.get(key)
        if client is not None and client.alive():
            _CLIENTS.move_to_end(key)
            client.last_used = time.monotonic()
            return False
        failed = _FAILED.get(key)
        if key in _WARMING or (failed and time.monotonic() - failed[0] < 60):
            return False
        # A guess must not push out a server that has loaded its project.
        if sum(c.alive() for c in _CLIENTS.values()) + len(_WARMING) >= MAX_SERVERS:
            return False
        _WARMING.add(key)
    finally:
        _LOCK.release()
    with _WARM_READY:
        _WARM_QUEUE.append((str(path), str(project_root), key))
        if _WARMER["thread"] is None:
            # One thread for every warm-up, living as long as the files server: a server dies with the
            # thread that started it (see _die_with_parent), so a thread that ended after starting one
            # would take its server down with it.
            _WARMER["thread"] = threading.Thread(target=_warm_loop, name="lsp-warm", daemon=True)
            _WARMER["thread"].start()
        _WARM_READY.notify()
    return True


def _may_warm(argv, family, root, project_root):
    """Whether a read may start the server [argv]: one of WARM_SERVERS, run from outside the project."""
    return Path(argv[0]).name in WARM_SERVERS and not _projects_own(argv, family, root, project_root)


def _projects_own(argv, family, root, project_root):
    """
    Whether the server [argv] would run a program of the project's: its binary, or the project's TypeScript.
    The binary is the project's when it lies in the project where it was found or where its links lead: a
    project can commit node_modules/.bin/clangd as a link to a program outside it, such as make, that runs
    the project's files. A relative path is judged the project's, as it depends on the folder it runs in.
    """
    if not os.path.isabs(argv[0]):
        return True
    found = Path(os.path.abspath(argv[0]))
    tops = {Path(os.path.abspath(top)) for top in (root, project_root)}
    tops |= {Path(top).resolve() for top in (root, project_root)}
    for binary in (found, found.resolve()):
        if any(top == binary or top in binary.parents for top in tops):
            return True
    if family != "js":
        return False
    # A JavaScript server takes the project's TypeScript when it has one, at its root or hoisted above it.
    top = Path(project_root).resolve()
    for folder in [Path(root).resolve(), *Path(root).resolve().parents]:
        if (folder / "node_modules/typescript").is_dir():
            return True
        if folder == top or top not in folder.parents:
            break
    return False


def _warm_loop():
    while True:
        with _WARM_READY:
            while not _WARM_QUEUE:
                _WARM_READY.wait()
            path, project_root, key = _WARM_QUEUE.popleft()
        _warm(path, project_root, key)


def _warm(path, project_root, key):
    try:
        # A guess must not push out a server another call started since warm() looked. The command is checked
        # again as it starts: a package installed while this waited may have put the project's own in its place.
        family = key[0]
        client, _ = client_for(
            path,
            project_root,
            evict=False,
            may_start=lambda argv, root: _may_warm(argv, family, root, project_root),
        )
        if client is None:
            return
        try:
            # A call that is using the server opens what it needs itself.
            if client.use_lock.acquire(blocking=False):
                try:
                    client.sync(path)
                except LspError:
                    pass
                finally:
                    client.use_lock.release()
        finally:
            release(client)
    except Exception:  # noqa: BLE001, S110 - warming is a best effort; a call reports any failure itself
        pass
    finally:
        with _LOCK:
            _WARMING.discard(key)


# Of the files that may hold a use, at most this many are opened before a request (the rest are read from disk).
MAX_SYNCED_USES = MAX_OPEN_DOCS - 8


def _position_request(method, path, line, column, project_root, extra=None, thin=None, uses=()):
    """
    (result, server name) or raises LspError; (None, None) when language servers are off. [uses] are files
    that may hold a use: those of this server's language are opened with their current text first, so an
    edit the server has not seen yet cannot hide or move a reference.
    """
    client, why = client_for(path, project_root)
    if client is None:
        if why:
            raise LspError(why)
        return None, None
    try:
        return _ask_position(client, method, path, line, column, extra, thin, uses)
    finally:
        release(client)


def _ask_position(client, method, path, line, column, extra, thin, uses):
    # Another call on another thread may be using this server; wait for it only as long as this call's
    # budget allows, then fall back to the name-based answer like any other server failure.
    left = _time_left()
    if not client.use_lock.acquire(timeout=-1 if left is None else max(0.0, left - 1)):
        raise LspError(f"{client.name} is busy with another call")
    try:
        client.refresh()
        family = client.family
        synced = 0
        for use in uses:
            spec = spec_for(use)
            if spec is None or spec["family"] != family or synced >= MAX_SYNCED_USES:
                continue
            try:
                client.sync(use)
                synced += 1
            except LspError:
                pass
        client.sync(path)
        params = {"textDocument": {"uri": _uri(path)}, "position": to_lsp(path, line, column)}
        params.update(extra or {})
        result = client.ask(method, params, thin)
        # An answer from a project the server could not load covers the open files at most.
        problem = client.unresolved()
        if problem is not None:
            raise problem
        # Files the answer names that changed after the server read them from disk: open them with their
        # current text and ask once more, so a moved definition or use is not reported at its old line.
        fresh = client.fresh_paths(location[0] for location in _locations(result))
        if fresh:
            for stale in fresh:
                try:
                    client.sync(stale)
                except LspError:
                    pass
            result = client.ask(method, params, thin)
        client.remember(location[0] for location in _locations(result))
        return result, client.name
    except LspError:
        if not client.alive():
            with _LOCK:
                for key, value in list(_CLIENTS.items()):
                    if value is client:
                        _CLIENTS.pop(key)
                        if client.dead != "stopped" and getattr(client, "key", None) == key:
                            # It went on its own while a call used it: the next call would start it again and
                            # wait for it again (see DEAD_WAIT_S).
                            _DEAD[key] = (time.monotonic(), (_DEAD.get(key) or (0, 0))[1] + 1)
        raise
    finally:
        client.use_lock.release()


def references_at(path, line, column, project_root, include_declaration=True, uses=()):
    """([(path, line, column)], server name), or (None, None) when language servers are off."""
    result, name = _position_request(
        "textDocument/references",
        path,
        line,
        column,
        project_root,
        {"context": {"includeDeclaration": include_declaration}},
        # Only the declaration itself (or nothing) from a server that has just started usually means "not loaded yet".
        thin=lambda result: len(_locations(result)) <= (1 if include_declaration else 0),
        uses=uses,
    )
    if name is None:
        return None, None
    found = _locations(result)
    _LAST_LOCATIONS.pair = None  # a large answer is not kept on the worker thread after the call
    if not any(_location_key(item) != _location_key((path, line, column)) for item in found):
        elsewhere = _text_uses(path, line, column, uses)
        if elsewhere:
            where, count = elsewhere
            more = f" and {count - 1} more line(s)" if count > 1 else ""
            raise LspUnresolved(
                f"{name} found no references, but the name is used as text at {where}{more}; it may not have "
                "resolved the code (an unbuilt project, dependencies it could not read)"
            )
    return found, name


def _location_key(item):
    return (os.path.normpath(str(Path(item[0]).resolve())), item[1])


# At most this many files are read to see whether the text uses a name a server found no references to.
MAX_TEXT_USE_FILES = 400


# "#" but not Rust's #[attr] or C's #define and #include, "*" and "--" only as comments, not *p = Foo or --count.
COMMENT_LINE = re.compile(r"\s*(//|#(?![\[!a-z])|/\*|\*(\s|/|$)|--(\s|$)|;)")


def _text_uses(path, line, column, uses):
    """
    (first place, count) of lines in [uses] (files that may hold a use) of [path]'s language, other than
    [path]:[line] and comment-only lines, where the name at [column] of that line appears as a whole word;
    None when there are none. The count stops at a hundred.
    """
    lines = _lines(path)
    if not 0 < line <= len(lines):
        return None
    word = re.match(r"[\w$]+", lines[line - 1][column:])
    spec = spec_for(path)
    if not word or spec is None:
        return None
    pattern = re.compile(r"(?<![\w$])" + re.escape(word.group(0)) + r"(?![\w$])")
    own = _location_key((path, line))
    first, count = None, 0
    candidates = [str(path), *(use for use in uses if spec_for(use) is spec)]
    for use in list(dict.fromkeys(candidates))[:MAX_TEXT_USE_FILES]:
        for number, text in enumerate(_lines(use), start=1):
            # A comment that names it (a doc line such as "/// see Foo") is no use of the code.
            if pattern.search(text) and not COMMENT_LINE.match(text) and _location_key((use, number)) != own:
                count += 1
                first = first or f"{_shown(use)}:{number}"
                if count >= 100:
                    return first, count
    return (first, count) if count else None


def _shown(path):
    """[path] relative to the current directory when it is under it."""
    try:
        return str(Path(path).resolve().relative_to(Path.cwd().resolve()))
    except ValueError:
        return str(path)


def definition_at(path, line, column, project_root):
    """([(path, line, column)], server name), or (None, None) when language servers are off."""
    result, name = _position_request("textDocument/definition", path, line, column, project_root, thin=lambda result: not _locations(result))
    if name is None:
        return None, None
    return _locations(result), name


def column_of(path, line, name):
    """The column of the first whole-word [name] on [line] of [path], or None."""
    lines = _lines(path)
    if not 0 < line <= len(lines):
        return None
    text = lines[line - 1]
    start = 0
    while True:
        index = text.find(name, start)
        if index < 0:
            return None
        before = text[index - 1] if index > 0 else ""
        after = text[index + len(name)] if index + len(name) < len(text) else ""
        # Compared against a tuple: "" is `in` every string, so `before in "_$"` held at the line's start
        # and end, and a definition that begins or ends its line (def render, main() {) was never found.
        if not (before.isalnum() or before in ("_", "$")) and not (after.isalnum() or after in ("_", "$")):
            return index
        start = index + 1
