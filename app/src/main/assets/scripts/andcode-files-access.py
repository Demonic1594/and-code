"""Where the files server's tools may read (no tools of its own; andcode-files-mcp.py loads it).

The chat's project and ``/workspace`` are free, as they always were: the folder the server runs in, the
work tree around it, the repository's other work trees, and what a link inside those leads to (one
elsewhere in ``/workspace`` that leads out of it is asked about as the path it names). Any other path is
the user's to decide, by the rules under Settings, Privacy, Native tool access. The app is asked over a
file bridge (see andcode_bridge.py), and answers that the read may go on, that a rule or the user refuses
it, or that the user is being asked now and the agent should call again once they answered. The rules stay
in the app: an answer says nothing of them but what it means for these paths.

Paths are compared by what they really name, so neither ``..`` nor a link gets round a rule. What the
server finds by itself is never asked about: a link that a listing meets, or a definition that a language
server names, is left out where the call may not read it (see readable), and AndCode's own folders always
are, below `/workspace` too. All paths a
call names go in one question, so an agent that reads ten files of a folder asks once. Where the app
cannot be asked, nothing is read and the agent is sent to its own read tool, which has its own
permissions. The editing tools never ask: they write in the project alone, so they refuse such a path
before they read it.
"""

import functools
import os
import re
import threading
from pathlib import Path

WORKSPACE = "/workspace"
# AndCode's own folders, which no rule opens. Keep in step with NativeAccessPolicy.PROTECTED in the app.
OWN = ("/root/.local/share/and-code", "/root/.andcode", "/root/.and-code", "/workspace/.and-code")
# Where files_run_tests keeps the logs its replies name.
TEST_LOGS = "~/.cache/andcode/tests"
# A server started here was given no project: everything of the user's would count as one.
HOME = "/root"

BRIDGE_ENV = "ANDCODE_FILES_BRIDGE"
# The app looks at the bridge twice a second. Keep below FilesAccessBridge.REQUEST_EXPIRES_AFTER_MILLIS.
TIMEOUT_S = 10.0
POLL_S = 0.2
# Keep in step with FilesAccessBridge.MAX_PATHS.
MAX_PATHS = 200

# The arguments that name files, in any tool.
_KEYS = ("path", "file", "from_file", "to_file", "at", "files", "paths", "slices")
_LINES = re.compile(r":\d[\d:,+-]*$")

S = None  # the files server's globals, set by the server when it loads this module
# Per thread, as calls run side by side: the call's params, whether it writes, and what it may read.
_call = threading.local()
# What links inside the project led to, each with the folder the server ran in then.
_linked: dict = {}


def inside(path, folder):
    """Whether [path] is [folder] or below it; both absolute and clean."""
    return path == folder or path.startswith(folder.rstrip("/") + "/")


def begin(params, writes):
    """Starts the tool call [params]: asks at once about every path outside the project that it names."""
    _call.params, _call.writes, _call.allowed = params, writes, {}
    if writes:
        return
    targets = {}
    for places in _named(params.get("arguments") or {}):
        real = {os.path.realpath(path): path for path in places}
        # Where one of the places a name may mean is free, the tool may well mean that; require() asks if not.
        if not any(_free(path, target) for target, path in real.items()):
            targets.update((target, os.path.isdir(target)) for target in real)
    if targets:
        _ask(targets)


def require(given, real):
    """Raises unless the call may read [real], the real path of [given]. Every tool's paths come through here,
    so a path that begin() did not find among the arguments is asked about too, only later."""
    given, real = str(given), str(real)
    if _free(given, real) or _allowed(real):
        return
    if getattr(_call, "writes", False):
        raise S["ToolError"](f"{real} is outside the project ({os.path.realpath(os.getcwd())}); nothing was written. Edit it with your own tools.")
    _ask({real: os.path.isdir(real)})


def _allowed(real):
    """Whether the app allowed this call to read [real]."""
    return any(real == path or folder and inside(real, path) for path, folder in getattr(_call, "allowed", {}).items())


def readable(path):
    """Whether the call may read [path], which the server found by itself; the app is not asked."""
    real = os.path.realpath(path)
    return _free(str(path), real) or _allowed(real)


def own(path):
    """Whether the absolute [path] is one of AndCode's own folders or in one, as it is written."""
    path = os.fspath(path)
    return any(inside(path, folder) for folder in OWN)


def own_below(folder):
    """AndCode's own folders in [folder], which a search of it leaves out."""
    return [path for path in OWN if inside(path, os.fspath(folder))]


def withheld(path):
    """Whether what is in [path], a file met on the way, is not to be read: one of AndCode's own, or a link that leads
    where the call may not read. A helper thread knows no call: what it is given was listed for one already."""
    if own(path):
        return True
    if not os.path.islink(path):
        return False
    return not readable(path) if hasattr(_call, "allowed") else own(os.path.realpath(path))


def _named(args):
    """For each file or folder the arguments name, the existing places it may mean: from the current folder and,
    but for `path` itself, from `path`."""
    here = os.getcwd()
    base = args.get("path")
    bases = [here] + ([os.path.join(here, os.path.expanduser(base))] if isinstance(base, str) else [])
    for key in _KEYS:
        value = args.get(key)
        for item in value if isinstance(value, list) else [value]:
            item = item.get("path") if isinstance(item, dict) else item
            if isinstance(item, str) and item.strip():
                yield _places(os.path.expanduser(item), bases[:1] if key == "path" else bases)


def _places(text, bases):
    """Where [text], or [text] without the lines after it, exists below [bases]."""
    paths = [os.path.join(base, name) for name in (text, _LINES.sub("", text)) for base in bases]
    return [path for path in dict.fromkeys(paths) if os.path.exists(path)]


def _free(given, real):
    """Whether [real], named as [given], is read without asking."""
    if any(inside(real, own) for own in OWN):
        return False
    if inside(real, WORKSPACE) or inside(real, os.path.realpath(os.path.expanduser(TEST_LOGS))):
        return True
    here = os.path.realpath(os.getcwd())
    if inside(HOME, here):
        return False
    if inside(real, here):
        return True
    roots = [here, *_work_trees(here)]
    if any(inside(real, root) for root in roots):
        return True
    # A link inside the project leads where the project says. With `..` in it the text of a path no longer
    # tells which folders it goes through, and one that holds AndCode's own folders is not the project's to open.
    if any(inside(own, real) for own in OWN):
        return False
    if ".." in given.split("/"):
        return _through_link(real, here)
    written = os.path.normpath(os.path.join(os.getcwd(), given))
    if any(inside(written, root) for root in roots):
        _linked[real] = here
    return _through_link(real, here)


def _through_link(real, here):
    """Whether a link inside the project led to [real] before: a reply writes such a file by its real path,
    which the agent hands back in its next call."""
    return any(folder == here and inside(real, path) for path, folder in list(_linked.items()))


def _work_trees(here):
    """The work tree around [here] and the repository's others, without a git process. A folder counts only
    when it and the repository name each other: a line in .git alone could make any folder a work tree."""
    top = next((folder for folder in (here, *map(str, Path(here).parents)) if os.path.lexists(os.path.join(folder, ".git"))), None)
    if top is None:
        return []
    trees = [top]
    git = _git_dir(top)
    if git is not None:
        shared = _first_line(os.path.join(git, "commondir"))
        common = os.path.realpath(os.path.join(git, shared)) if shared else git
        linked = _linked_trees(common)
        main = os.path.dirname(common)
        holds = _git_dir(main) == common
        # The repository's own folder, or a work tree that it lists: not one whose .git only points there.
        if top in linked or holds and main == os.path.realpath(top):
            trees += linked + ([main] if holds else [])
    return [tree for tree in trees if not inside(HOME, tree)]


def _linked_trees(common):
    """The work trees that the repository [common] lists and that name it in turn."""
    try:
        names = sorted(os.listdir(os.path.join(common, "worktrees")))
    except OSError:
        return []
    trees = []
    for name in names:
        kept = os.path.join(common, "worktrees", name)
        pointer = _first_line(os.path.join(kept, "gitdir"))
        tree = os.path.dirname(os.path.join(kept, pointer))
        if pointer and _git_dir(tree) == os.path.realpath(kept):
            trees.append(os.path.realpath(tree))
    return trees


def outside_repository(start, top, git_dir, common):
    """What of the repository that git finds from [start] lies where the call may not read, or None: its [common] folder,
    or the objects it takes from elsewhere. [top] and [git_dir] are its work tree and git folder. A line in .git can name
    any repository, and git then shows what is committed there, so it has to be free itself, to be the plain .git of the
    folder that is asked about, or to name this work tree in turn."""
    top, git_dir, common, start = (os.path.realpath(path) for path in (top, git_dir, common, start))
    plain = common == git_dir == os.path.join(top, ".git") and inside(start, top)
    if not (plain or readable(common) or top in _linked_trees(common) or _names_as_work_tree(common, top)):
        return common
    objects = os.path.join(common, "objects")
    waiting, seen = [os.path.realpath(objects)], set()
    while waiting:
        path = waiting.pop()
        if not inside(path, common) and not readable(path):
            return path
        seen.add(path)
        lent = {_lender(path, line) for line in _lines(os.path.join(path, "info", "alternates"))}
        waiting.extend(lent - seen)
    return None


def _lender(objects, line):
    """The folder that a [line] of the alternates of [objects] names. One in quotes, which git takes off and reads
    escapes in, is read as all of the file system: no such line is written but by hand, or for an odd name."""
    return "/" if line.startswith(chr(34)) else os.path.realpath(os.path.join(objects, line))


def _names_as_work_tree(common, top):
    """Whether the settings of the repository [common] give [top] as its work tree, as a submodule's do."""
    values = [line.partition("=") for line in _lines(os.path.join(common, "config"))]
    return any(
        key.strip().lower() == "worktree" and os.path.realpath(os.path.join(common, value.strip().strip(chr(34)))) == top
        for key, _, value in values
    )


def _lines(path):
    """The lines of one of git's own small files, without blank ones; none where it cannot be read."""
    try:
        # Far past what git writes there. It is read as a line in quotes, which leads nowhere the call may read.
        if os.path.getsize(path) > 1_000_000:
            return [chr(34)]
        text = Path(path).read_text(encoding="utf-8", errors="surrogateescape")
    except OSError:
        return []
    return [line.strip() for line in text.splitlines() if line.strip()]


def _git_dir(folder):
    """The real git directory that [folder]/.git is or names, or None."""
    dot = os.path.join(folder, ".git")
    if os.path.isdir(dot):
        return os.path.realpath(dot)
    line = _first_line(dot)
    return os.path.realpath(os.path.join(folder, line[7:].strip())) if line.startswith("gitdir:") else None


def _first_line(path):
    return next(iter(_lines(path)), "")


def _ask(targets):
    """Asks the app about [targets] ({real path: whether it is a folder}); returns when all may be read."""
    # A folder's answer holds for what is in it.
    folders = [path for path, folder in targets.items() if folder]
    asked = {path: folder for path, folder in targets.items() if not any(path != other and inside(path, other) for other in folders)}
    if len(asked) > MAX_PATHS:
        raise S["ToolError"](f"{len(asked)} paths outside the project in one call; nothing was read. Name at most {MAX_PATHS}, or their folder.")
    kept = next(filter(own, asked), None)
    if kept is not None:
        raise S["ToolError"](f"{kept} is one of AndCode's own folders, which agents never reach; nothing was read.")
    answer = _answer([{"path": path, "folder": folder} for path, folder in asked.items()])
    if answer.get("access") != "allowed":
        raise S["ToolError"](str(answer.get("message") or _unasked(asked)))
    _call.allowed = {**getattr(_call, "allowed", {}), **asked}


def _unasked(paths):
    return (
        f"{next(iter(paths))} is outside the project, and AndCode could not be asked whether these tools may read it; "
        "nothing was read. Use your own read tool for it."
    )


def _answer(paths):
    """The app's answer about [paths], or an empty one when it gave none."""
    bridge = _bridge()
    if bridge is None:
        return {}
    root = Path(os.environ.get(BRIDGE_ENV) or bridge.bridge_dir("files"))
    # Names the chat the call comes from, for the card.
    bridge.note_call(getattr(_call, "params", None))
    try:
        answer = bridge.request(root / "pending", root / "responses", "read", {"paths": paths}, TIMEOUT_S, POLL_S)
    except (bridge.BridgeError, OSError):
        return {}
    return answer if isinstance(answer, dict) else {}


@functools.lru_cache(maxsize=1)
def _bridge():
    """The module the built-in servers share for asking the app, loaded when it is first needed."""
    return S["_load_module"]("andcode_bridge.py", "andcode_bridge")
