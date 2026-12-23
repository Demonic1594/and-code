#!/usr/bin/env python3
"""AndCode guest files MCP server (stdlib only).

Code-navigation and editing tools that every agent AndCode hosts gets the same way, on top of
the read, edit, grep and glob tools each agent already brings. All are read-only except files_lint,
the test runner and the editing tools: the first two run project code, the editing tools write files:

- ``files_project_map``: a compact map of a project's source files and the
  classes and functions each defines, so an agent can orient itself without
  opening every file (in the spirit of Aider's repository map). Of a project
  with more than a reply holds: where it starts and what most files import,
  counted with one search over the imports, then how many files each other
  folder has.
  Given a file, it lists that file's symbols with their line ranges (the
  hidden alias ``files_outline`` still answers the same).
- ``files_find_symbol``: where a class, function or type is defined.
- ``files_find_references``: every whole-word use of a name, grouped by file,
  with the definitions marked.
- ``files_search``: ripgrep-style search with structured options (globs, file
  types, context, files-only and count modes) and a byte budget on the reply.
- ``files_find``: files by name, extension, size or age, honouring .gitignore.
- ``files_check``: syntax and sanity checks (Python, JSON, TOML, XML, shell,
  JavaScript, leftover merge-conflict markers), then whichever linters and type
  checkers are installed (ruff or flake8, shellcheck, ktlint, and eslint, tsc,
  mypy and pyright where the project configures them), optionally on just the
  files changed in the git working tree.
- ``files_structural_search``: syntax-aware search with ast-grep patterns.
- ``files_impact``, ``files_callees`` and ``files_call_path``: a call graph
  worked out on demand, from andcode-files-graph.py beside this script (what
  calls a function, or with no symbol what the uncommitted changes can break,
  what it calls, and how one function reaches another), with a confidence on
  every edge; ``files_find_implementations`` (subtypes and overrides) comes
  from the same module. ``files_change_impact`` still answers as a hidden
  alias.
- ``files_read_symbol`` and ``files_read_slices``: read just a definition
  (with its doc comment and the imports it uses) or several line ranges in
  one call, from andcode-files-read.py beside this script.
- ``files_git_diff``, ``files_git_history`` and ``files_git_blame``: compact
  git inspection from andcode-files-git.py beside this script, with lockfiles
  and generated files summarised and a character budget.
- ``files_run_tests`` and ``files_test_results``: run the tests near the
  changed files (or all of them) with the project's own runner, from
  andcode-files-tests.py beside this script, and get back a short list of
  failures. Unlike every tool above, these run project code.
- ``files_edit``, ``files_apply_patch`` and ``files_structural_replace``:
  several edits at once (matched loosely when the text is off by whitespace
  or indentation), a unified diff placed by its text and an ast-grep rewrite,
  from andcode-files-edit.py beside this script; ``files_rename_symbol``, a
  rename across files that writes nothing while a use is not settled, from
  andcode-files-rename.py. Each writes all of its files or none and returns
  the diff; the rewrite and the rename preview by default.

When the user turns on language servers in AndCode's settings, references,
go-to-definition (files_find_symbol with ``at``) and the call graph ask a
language server already installed in the project or the guest (pyright,
typescript-language-server, gopls, rust-analyzer, clangd...) through
andcode-files-lsp.py beside this script, and fall back to the name-based
answer when none is installed, it fails or it is still indexing.

The guest image ships ripgrep, fd and universal-ctags, and setup adds tgrep when
its download works. Every tool still works without them (ast-grep aside),
falling back to plain Python, so an older guest or the Debian (Antigravity)
environment keeps working.

In projects of INDEX_MIN_FILES files or more, content searches go to tgrep's
trigram index when tgrep is installed: the first search starts a ``tgrep serve``
process for the project (bound to 127.0.0.1, index kept under
~/.cache/andcode/tgrep, stopped when this server exits) and uses ripgrep until
that index is ready. The index follows file changes through the kernel's file
watcher, a few tens of milliseconds behind, so before each indexed search this
server waits until the index has caught up: it writes a hidden marker file with a
random token at the project's top and searches the index for it; once the marker
shows, every edit made before it is in the index too, as the watcher reports
changes in order (the "cookie" sync of facebook/watchman, MIT, used as an idea).
That costs tens of milliseconds. If the marker does not show in time (a burst of
changes can outrun the wait), the project is not writable, or the server's status does
not say it is watching natively, the search reads the files with ripgrep instead; a
project where the marker did not show, or could not be written, is tried again a minute
later. ``fresh: true`` always reads the files, ``fresh: false`` skips the wait. Smaller
projects always use ripgrep, which is about as quick there and never behind. The design
follows tgrep's own agent runtime (scripts/agent/runtime.py in microsoft/tgrep).

Speaks MCP over stdio (newline-delimited JSON-RPC) with no third-party deps so
it runs on the bare runtime rootfs python3 (3.11 or newer).

Tool calls run on a few worker threads (DEFAULT_WORKERS, or ANDCODE_FILES_WORKERS), so read-only calls
an agent sends together answer side by side instead of one after another: most of their time is spent
waiting on ripgrep, git, ctags or a language server, which run without Python's lock. A call to a tool
that is not marked read-only (an edit, a rename, the test runner) waits for the calls before it, and the
calls after it wait for it. Requests are taken in the order they arrive, and each reply is written whole.
"""

import ast
import atexit
import base64
import bisect
import collections
import contextlib
import fcntl
import fnmatch
import functools
import hashlib
import importlib.util
import json
import marshal
import os
import re
import shutil
import secrets
import signal
import socket
import subprocess
import sys
import tempfile
import threading
import time
import warnings
from pathlib import Path
from stat import S_ISDIR, S_ISLNK, S_ISREG

# Python warns of a set such as [[x], which means what it says; the server's stderr is its log.
warnings.filterwarnings("ignore", "Possible (?:nested set|set )", FutureWarning)

SERVER_NAME = "and-code-files"
SERVER_VERSION = "1.6.0"

# Below the agents' 120 s MCP timeout, so a slow search reports instead of being killed.
COMMAND_TIMEOUT_S = 90
DEFAULT_MAX_CHARS = 20000
MAX_PARSE_BYTES = 1_000_000
BINARY_SNIFF_BYTES = 8192

SKIP_DIRS = {
    ".git",
    ".hg",
    ".svn",
    "node_modules",
    "build",
    "dist",
    "out",
    "target",
    ".gradle",
    ".idea",
    ".venv",
    "venv",
    "__pycache__",
    ".mypy_cache",
    ".pytest_cache",
    ".next",
    ".cache",
    ".worktree",
}

SOURCE_EXTENSIONS = {
    ".py": "python",
    ".kt": "kotlin",
    ".kts": "kotlin",
    ".java": "java",
    ".js": "javascript",
    ".jsx": "javascript",
    ".mjs": "javascript",
    ".cjs": "javascript",
    ".ts": "typescript",
    ".tsx": "typescript",
    ".go": "go",
    ".rs": "rust",
    ".swift": "swift",
    ".rb": "ruby",
    ".php": "php",
    ".c": "c",
    ".h": "c",
    ".cc": "cpp",
    ".cpp": "cpp",
    ".hpp": "cpp",
    ".cs": "csharp",
    ".dart": "dart",
    ".scala": "scala",
    ".sh": "shell",
    ".bash": "shell",
}

# What ctags calls the symbols worth showing; locals, imports and variables only add noise.
SYMBOL_KINDS = {
    "class",
    "interface",
    "object",
    "function",
    "method",
    "enum",
    "struct",
    "trait",
    "typealias",
    "type",
    "typedef",
    "module",
    "namespace",
    "constructor",
    "macro",
    "implementation",
    "protocol",
    "union",
    "record",
    "annotation",
    "subroutine",
    "func",
}

CONFLICT_MARKER = re.compile(r"^(<{7}|>{7})( |$)|^={7}$", re.MULTILINE)


# ----------------------------------------------------------------------------- helpers


class ToolError(RuntimeError):
    pass


class SearchFailed(ToolError):
    """ripgrep said that it could not search, or not all of it."""


def _which(*names):
    for name in names:
        found = shutil.which(name)
        if found:
            return found
    return None


def _run(cmd, cwd=None, timeout=COMMAND_TIMEOUT_S, stdin=None, env=None):
    """Runs [cmd]; returns (exit code, stdout, stderr), or None when the program is missing."""
    try:
        proc = subprocess.run(
            cmd,
            cwd=cwd,
            env={**os.environ, **env} if env else None,
            input=stdin,
            capture_output=True,
            text=True,
            errors="replace",
            timeout=timeout,
        )
    except FileNotFoundError:
        return None
    except subprocess.TimeoutExpired as exc:
        raise ToolError(f"{Path(cmd[0]).name} took longer than {timeout} s; narrow the path or pattern") from exc
    return proc.returncode, proc.stdout, proc.stderr


def _resolve(path):
    target = Path(os.path.expanduser(str(path or "."))).resolve()
    if not target.exists():
        raise ToolError(f"no such file or directory: {path}")
    return target


# Where the folders this call has already resolved lead, keyed by an absolute path's components. Under PRoot
# every component of a path costs a system call, and one call resolves thousands of files: then the first
# file of a folder pays for the way there and the others ask about their own name alone.
_RESOLVED: dict = {}
MAX_RESOLVED = 8192
# The files this call has listed whose folder says that they are no links: their own name needs no question either.
_PLAIN: set = set()


def _canonical(path):
    """The real path, as Path.resolve() gives it. A symlink on the way is left to Path.resolve(), as before:
    there are few of those, and following them is what it is for."""
    given = os.fspath(path)
    if os.name != "posix":
        return Path(given).resolve()
    if not os.path.isabs(given):
        given = os.path.join(os.getcwd(), given)
    parts = [part for part in given.split("/") if part and part != "."]
    stack, start = [], 0
    for i in range(len(parts), 0, -1):
        known = _RESOLVED.get(("/", *parts[:i]))
        if known is not None:
            stack, start = list(known), i
            break
    for i in range(start, len(parts)):
        if parts[i] == "..":
            if stack:
                stack.pop()
            continue
        if not (i == len(parts) - 1 and given in _PLAIN) and os.path.islink("/" + "/".join(stack + [parts[i]])):
            return Path(given).resolve()
        stack.append(parts[i])
        if len(_RESOLVED) < MAX_RESOLVED:
            _RESOLVED[("/", *parts[: i + 1])] = tuple(stack)
    return Path("/" + "/".join(stack))


def _resolve_in(path, root):
    """
    The real paths [path] may name, most likely first: against the project [root], then against the
    current directory (where [_show] writes paths from, so a path copied from a reply is taken back).
    An absolute path, or one through a symlink, ends up as the same real path. A ToolError naming
    [path] as given when neither holds it.
    """
    given = os.path.expanduser(str(path))
    found = []
    for base in (Path(root), Path.cwd()):
        target = Path(base, given).resolve()
        if target.is_file() and target not in found:
            found.append(target)
    if not found:
        raise ToolError(f"no such file: {path} (looked in the project {root} and in {Path.cwd()})")
    return found


def _two_files(path, paths):
    """The error for a relative [path] that names a file in the project and another in the current directory."""
    listed = " and ".join(str(p) for p in paths)
    return ToolError(f"{path} names two files that both fit, {listed}; pass the absolute path of the one you mean")


def _rel(path, base):
    try:
        return os.path.relpath(path, base)
    except ValueError:
        return str(path)


def _show(path):
    """A path as the agent should pass it back: relative to the current directory when inside it."""
    resolved = _canonical(path)
    cwd = _canonical(Path.cwd())
    if resolved == cwd or cwd in resolved.parents:
        return os.path.relpath(resolved, cwd)
    return str(resolved)


def _int(args, key, default, low=1, high=100000):
    value = args.get(key, default)
    try:
        value = int(value)
    except (TypeError, ValueError) as exc:
        raise ToolError(f"{key} must be a whole number") from exc
    return max(low, min(high, value))


def _clip(text, max_chars):
    """[text], or its start and a notice that it was cut, never longer than [max_chars] with the notice."""
    if len(text) <= max_chars:
        return text
    notice = f"\n… cut at {max_chars} characters; narrow the path or raise max_chars"
    room = max(max_chars - len(notice), 0)
    cut = text.rfind("\n", 0, room + 1)
    cut = cut if cut > 0 else room
    return text[:cut] + notice


def _under(head, head_counting, lines, max_chars, is_result, cut=False):
    """
    A reply that is one counting line and then [lines], whole ones only, within [max_chars].

    [head] is the first line as it reads with every result in place, [head_counting](n) the first line
    when n results are shown. Written before the cut, the first line promised "first 200 shown" over
    the 69 lines that fitted the budget. [cut]: the lines were chosen to fit it already, so the reply says
    that there are more even where all of these fit.
    """
    text = "\n".join([head] + lines)
    if len(text) <= max_chars and not cut:
        return text
    note = f"… cut at {max_chars} characters; narrow the path or raise max_chars"
    kept = []
    size = shown = 0
    for line in lines:
        # Measured with the first line it would have: that one counts the results, once some are left out.
        counted = shown + bool(is_result(line))
        if kept and len(head_counting(counted)) + size + len(line) + len(note) + 2 > max_chars:
            break
        kept.append(line)
        size += len(line) + 1
        shown = counted
    return "\n".join([head_counting(shown)] + kept + [note])


def _is_result_line(line):
    """A numbered line that is a result (`12: text`), not the context around one (`12- text`)."""
    return re.match(r"\s+\d+:", line) is not None


_OPEN_FLAGS = os.O_RDONLY | getattr(os, "O_CLOEXEC", 0) | getattr(os, "O_BINARY", 0)


def _read_bytes(path, limit, sniff=None):
    """The bytes of [path] with one open, one fstat and plain reads, or None when it is over [limit] bytes or
    can't be read. Python's open() adds an fstat, an lseek and an ioctl per file. Under PRoot each system
    call stops the process for the tracer, and the per-file calls were most of a symbol search there. With
    [sniff], only that many bytes are read."""
    try:
        fd = os.open(path, _OPEN_FLAGS)
    except OSError:
        return None
    try:
        size = os.fstat(fd).st_size
        if size > limit:
            return None
        chunks = []
        total = 0
        if sniff:
            left = min(size, sniff)
            while left > 0:
                chunk = os.read(fd, left)
                if not chunk:
                    break
                chunks.append(chunk)
                left -= len(chunk)
            return b"".join(chunks)
        # To the end, as fstat's size is a hint: one read past it shows the end, and a file that grew since
        # is read on, unless it grew past [limit].
        while True:
            chunk = os.read(fd, size - total + 1 if total < size else 65536)
            if not chunk:
                return b"".join(chunks)
            chunks.append(chunk)
            total += len(chunk)
            if total > limit:
                return None
    except OSError:
        return None
    finally:
        os.close(fd)


def _is_binary(path):
    head = _read_bytes(path, float("inf"), sniff=BINARY_SNIFF_BYTES)
    return head is None or b"\0" in head


BYTE_ORDER_MARK = "\ufeff"


def _read_text(path, marked=False):
    """The file as text, like open(encoding="utf-8", errors="replace").read(), or None when it is too big or binary. Without
    the byte order mark some editors start a file with, as ripgrep gives its first line, unless [marked]."""
    data = _read_bytes(path, MAX_PARSE_BYTES)
    if data is None:
        os.stat(path)  # one that is not there is an error, and only then is the file system asked twice
        return None
    if b"\0" in data[:BINARY_SNIFF_BYTES]:
        return None
    text = data.decode("utf-8", errors="replace")
    if not marked:
        text = text.removeprefix(BYTE_ORDER_MARK)
    return text.replace("\r\n", "\n") if "\r" in text else text


def text_lines(text):
    """The lines of [text], numbered as ripgrep, the parsers and the edit tools number them: only a newline ends one.
    str.splitlines() also cuts at a carriage return, a form feed or U+2028, and every line after one had another number."""
    lines = text.split("\n")
    if not lines[-1]:
        lines.pop()  # what the last newline ends, and not a line
    return lines


def _git_root(path):
    start = path if path.is_dir() else path.parent
    result = _run(["git", "-C", str(start), "rev-parse", "--show-toplevel"], timeout=15)
    if result is None or result[0] != 0:
        return None
    return Path(result[1].strip())


# Hidden folders that hold what a project is written in rather than what a tool made: outside git, where no
# .gitignore says which is which, these are walked and the rest (.next, .venv, .cache) left out. files_check
# skipped .vscode/settings.json in a folder without git, and git lists all of these.
SOURCE_DOT_DIRS = {".vscode", ".github", ".devcontainer", ".circleci", ".gitlab", ".husky", ".storybook", ".changeset"}


def _regular_files(root, takes=None, skipped=None):
    """The files under [root], a link to a folder left alone, as list_files' own walk lists them: from os.scandir,
    whose entry knows a plain file's kind without another question, where Path.is_file asks for each. The hidden ones are
    left out, or with [takes] what [takes](path below [root], whether it is a folder) does not take. [skipped] takes the
    names of the folders of SKIP_DIRS that were met."""
    found = []
    pending = [root]
    above = len(os.path.join(root, ""))
    while pending:
        try:
            with os.scandir(pending.pop()) as entries:
                for entry in entries:
                    if entry.name in SKIP_DIRS and entry.is_dir(follow_symlinks=False):
                        if skipped is not None and entry.name != ".git":
                            skipped.add(entry.name)
                        continue
                    if takes is not None:
                        known = takes(entry.path[above:], entry.is_dir(follow_symlinks=False))
                    else:
                        known = not entry.name.startswith(".") or entry.name in SOURCE_DOT_DIRS and entry.is_dir(follow_symlinks=False)
                    if not known:
                        continue
                    if entry.is_dir(follow_symlinks=False):
                        pending.append(Path(entry.path))
                    elif entry.is_file():
                        found.append(Path(entry.path))
                        if not entry.is_symlink():
                            _PLAIN.add(entry.path)
        except OSError:
            # A folder that cannot be read, or that went away meanwhile, is left out, as os.walk left it.
            continue
    return found


# From this many names in one folder on, one look at the folder is less work than a question about each of them.
FOLDER_LOOK = 4


def _existing(root, names):
    """The files among [names], given relative to the folder [root], sorted. Git also lists what was deleted since, a
    folder that is a repository of its own, and links to folders. A folder with several of the names is read once, as its
    entries say what a file is: under PRoot each question about a path costs a system call, and a listing asked one for
    every file."""
    folders = {}
    for name in names:
        folder, _, own = name.rpartition("/")
        folders.setdefault(folder, set()).add(own)
    found = []
    for folder, left in folders.items():
        place = os.path.join(root, folder) if folder else os.fspath(root)
        if len(left) >= FOLDER_LOOK:
            with contextlib.suppress(OSError), os.scandir(place) as entries:
                for entry in entries:
                    if entry.name in left:
                        left.discard(entry.name)
                        if entry.is_file():
                            found.append(Path(place, entry.name))
                            if not entry.is_symlink():
                                _PLAIN.add(os.path.join(place, entry.name))
                    if not left:
                        break
        # What the folder has under no such name is asked for all the same: a file system may not tell case apart.
        found.extend(path for path in (Path(place, name) for name in left if name) if path.is_file())
    return sorted(found)


def _git_files(root):
    """The names, below the folder [root], of the files in it that .gitignore does not hide, those git does not track
    included; None outside a git work tree, or where git can't list them."""
    if _git_root(root) is None:
        return None
    result = _run(["git", "-C", str(root), "ls-files", "-z", "-co", "--exclude-standard", "--", "."])
    return [name for name in result[1].split("\0") if name] if result is not None and result[0] == 0 else None


def list_files(root):
    """Every file under [root], honouring .gitignore inside a git work tree, sorted."""
    root = Path(root)
    if root.is_file():
        return [root]
    names = _git_files(root)
    return sorted(_regular_files(root)) if names is None else _existing(root, names)


def _matches(path, base, globs):
    if not globs:
        return True
    rel = _rel(path, base)
    return any(fnmatch.fnmatch(rel, g) or fnmatch.fnmatch(path.name, g) for g in globs)


def _globs(value):
    if not value:
        return []
    if isinstance(value, str):
        return [value]
    return [str(item) for item in value]


# ----------------------------------------------------------------------------- symbols


def _ctags_symbols(files):
    """Symbols of [files] from universal-ctags, or None when ctags is missing or cannot do JSON."""
    ctags = _which("ctags", "universal-ctags")
    if ctags is None or not files:
        return None
    # --options=NONE first: no option file is read, so a project's .ctags.d or ctags.d never applies.
    cmd = [ctags, "--options=NONE", "--output-format=json", "--fields=+nKSe", "--extras=-F", "-f", "-", "-L", "-"]
    result = _run(cmd, stdin="\n".join(str(f) for f in files) + "\n")
    if result is None or result[0] != 0 or '"_type"' not in result[1]:
        return None
    symbols = {}
    for line in result[1].splitlines():
        try:
            tag = json.loads(line)
        except json.JSONDecodeError:
            continue
        if tag.get("_type") != "tag":
            continue
        name = tag.get("name", "")
        kind = tag.get("kind", "")
        if kind not in SYMBOL_KINDS or not name or name.startswith(("<", "__anon", "AnonymousFunction")):
            continue
        entry = {
            "name": name,
            "kind": kind,
            "line": int(tag.get("line", 0)),
            "end": int(tag["end"]) if "end" in tag else None,
            "scope": tag.get("scope", ""),
            "signature": tag.get("signature", ""),
        }
        symbols.setdefault(str(_canonical(tag.get("path", ""))), []).append(entry)
    return symbols


_PY_DEF_LINE = re.compile(r"^([ \t]*)(?:async[ \t]+)?(def|class)[ \t]+([A-Za-z_]\w*)")


def _python_symbols_by_line(text, error=None):
    """The definitions of a file Python cannot parse, read line by line: one syntax error in a file
    must not hide every class and function in it. Scopes follow indentation; end lines are unknown.
    Each symbol says on which line the file stopped parsing (`unparsed`), for the reply to say so."""
    found, stack = [], []  # stack of (indent, qualified name)
    for number, line in enumerate(text.split("\n"), 1):
        match = _PY_DEF_LINE.match(line)
        if not match:
            continue
        indent = len(match.group(1).expandtabs(8))
        while stack and stack[-1][0] >= indent:
            stack.pop()
        scope = stack[-1][1] if stack else ""
        keyword, name = match.group(2), match.group(3)
        kind = "class" if keyword == "class" else ("method" if scope else "function")
        found.append(
            {
                "name": name,
                "kind": kind,
                "line": number,
                "end": None,
                "scope": scope,
                "signature": "",
                "unparsed": (error.lineno or 0) if error else 0,
            }
        )
        stack.append((indent, f"{scope}.{name}" if scope else name))
    return found


# The classes, the functions and the assignments of one tree; the complexity predates the older syntax being read. skipcq: PY-R1000
def _python_symbols(text, values=None):
    """The classes and functions of [text]; with [values], a list, the module's own assignments (name, line) are
    added to it too, from the same parse, and it is left untouched where the file does not parse."""
    try:
        tree = ast.parse(text)
    except SyntaxError as error:
        return _python_symbols_by_line(text, error)
    except ValueError:
        return _python_symbols_by_line(text)
    found = []
    if values is not None:
        values.append(None)  # parsed: what follows comes from the tree, not from the lines' look
        for statement in tree.body:
            targets = statement.targets if isinstance(statement, ast.Assign) else [statement.target] if isinstance(statement, ast.AnnAssign) else []
            for target in targets:
                for node in target.elts if isinstance(target, ast.Tuple) else [target]:
                    if isinstance(node, ast.Name):
                        values.append((node.id, node.lineno))

    def visit(node, scope):
        for child in ast.iter_child_nodes(node):
            if isinstance(child, (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef)):
                kind = "class" if isinstance(child, ast.ClassDef) else ("method" if scope else "function")
                found.append(
                    {
                        "name": child.name,
                        "kind": kind,
                        "line": child.lineno,
                        "end": getattr(child, "end_lineno", None),
                        "scope": scope,
                        "signature": "",
                    }
                )
                visit(child, f"{scope}.{child.name}" if scope else child.name)
            elif isinstance(child, (ast.stmt, ast.ExceptHandler)) or type(child).__name__ == "match_case":
                visit(child, scope)  # an if, a try or a with around a definition is no scope of its own

    visit(tree, "")
    return found


def _unparsed_note(symbols):
    """How a file's symbols were read when the file does not parse, or None when it does."""
    lines = sorted({symbol["unparsed"] for symbol in symbols if symbol.get("unparsed")})
    if not lines:
        return None
    return f"python syntax error at line {lines[0]}: symbols read by line pattern, so a nested function may pass for a method"


_IDENT = r"([A-Za-z_$][\w$]*)"
REGEX_SYMBOLS = {
    "kotlin": [
        (re.compile(r"^\s*(?:[\w@]+\s+)*?(?:enum\s+|data\s+|sealed\s+|annotation\s+|value\s+|inner\s+)?class\s+" + _IDENT), "class"),
        (re.compile(r"^\s*(?:[\w@]+\s+)*?(?:fun\s+)?interface\s+" + _IDENT), "interface"),
        (re.compile(r"^\s*(?:[\w@]+\s+)*?object\s+" + _IDENT), "object"),
        (re.compile(r"^\s*(?:[\w@]+\s+)*?fun\s+(?:<[^>]*>\s*)?(?:[\w.<>?, ]+\.)?" + _IDENT + r"\s*\("), "function"),
        (re.compile(r"^\s*(?:[\w@]+\s+)*?typealias\s+" + _IDENT), "typealias"),
    ],
    "java": [
        (re.compile(r"^\s*(?:[\w@]+\s+)*?(?:class|interface|enum|record)\s+" + _IDENT), "class"),
        (
            re.compile(
                r"^\s*(?:(?:public|private|protected|static|final|abstract|synchronized|native|default)\s+)+"
                r"[\w<>\[\],.? ]+\s+" + _IDENT + r"\s*\("
            ),
            "method",
        ),
    ],
    "javascript": [
        (re.compile(r"^\s*(?:export\s+)?(?:default\s+)?(?:async\s+)?function\s*\*?\s*" + _IDENT), "function"),
        (re.compile(r"^\s*(?:export\s+)?(?:default\s+)?(?:abstract\s+)?class\s+" + _IDENT), "class"),
        (
            re.compile(r"^\s*(?:export\s+)?(?:const|let|var)\s+" + _IDENT + r"\s*=\s*(?:async\s+)?(?:function|\([^)]*\)\s*=>|\w+\s*=>)"),
            "function",
        ),
    ],
    "go": [
        (re.compile(r"^func\s+(?:\([^)]*\)\s*)?" + _IDENT), "function"),
        (re.compile(r"^type\s+" + _IDENT + r"\s+(?:struct|interface)"), "type"),
    ],
    "rust": [
        (re.compile(r"^\s*(?:pub(?:\([^)]*\))?\s+)?(?:async\s+)?(?:const\s+)?(?:unsafe\s+)?fn\s+" + _IDENT), "function"),
        (re.compile(r"^\s*(?:pub(?:\([^)]*\))?\s+)?(?:struct|enum|trait|union|mod|type)\s+" + _IDENT), "type"),
        (re.compile(r"^\s*impl(?:<[^>]*>)?\s+(?:[\w:<>]+\s+for\s+)?" + _IDENT), "implementation"),
    ],
    "swift": [
        (re.compile(r"^\s*(?:[\w@]+\s+)*?(?:class|struct|enum|protocol|extension|actor)\s+" + _IDENT), "class"),
        (re.compile(r"^\s*(?:[\w@]+\s+)*?func\s+" + _IDENT), "function"),
    ],
    "ruby": [
        (re.compile(r"^\s*(?:class|module)\s+([A-Z][\w:]*)"), "class"),
        (re.compile(r"^\s*def\s+(?:self\.)?([\w?!=]+)"), "method"),
    ],
    "php": [
        (re.compile(r"^\s*(?:abstract\s+|final\s+)?(?:class|interface|trait|enum)\s+" + _IDENT), "class"),
        (re.compile(r"^\s*(?:(?:public|private|protected|static|abstract|final)\s+)*function\s+&?" + _IDENT), "function"),
    ],
    "shell": [
        (re.compile(r"^\s*(?:function\s+)?([A-Za-z_][\w:-]*)\s*\(\)\s*\{?"), "function"),
        (re.compile(r"^\s*function\s+([A-Za-z_][\w:-]*)\s*\{"), "function"),
    ],
}
REGEX_SYMBOLS["typescript"] = REGEX_SYMBOLS["javascript"] + [
    (re.compile(r"^\s*(?:export\s+)?(?:declare\s+)?interface\s+" + _IDENT), "interface"),
    (re.compile(r"^\s*(?:export\s+)?(?:declare\s+)?type\s+" + _IDENT + r"\s*(?:<[^>]*>)?\s*="), "type"),
    (re.compile(r"^\s*(?:export\s+)?(?:declare\s+)?(?:const\s+)?enum\s+" + _IDENT), "enum"),
]
JAVA_NOT_METHODS = {"if", "for", "while", "switch", "return", "new", "catch", "synchronized", "throw"}
# A word each language's patterns above need on a line before any of them can match it, tried first:
# most lines define nothing, and one search for these words costs a fraction of trying every pattern on
# them (seconds over the thousands of files that mention a common name). Keep these in step with the
# patterns: a language missing here has every pattern tried on every line.
_SYMBOL_WORDS = {
    "kotlin": ("class", "interface", "object", "fun", "typealias"),
    "java": (
        "class", "interface", "enum", "record",
        "public", "private", "protected", "static", "final", "abstract", "synchronized", "native", "default",
    ),
    "javascript": ("function", "class", "const", "let", "var"),
    "typescript": ("function", "class", "const", "let", "var", "interface", "type", "enum"),
    "go": ("func", "type"),
    "rust": ("fn", "struct", "enum", "trait", "union", "mod", "type", "impl"),
    "swift": ("class", "struct", "enum", "protocol", "extension", "actor", "func"),
    "ruby": ("class", "module", "def"),
    "php": ("class", "interface", "trait", "enum", "function"),
}
_SYMBOL_GATES = {language: re.compile(r"\b(?:" + "|".join(words) + r")\b").search for language, words in _SYMBOL_WORDS.items()}



def _may_define_line(line, language, name):
    """Whether [line] can hold a definition of [name]: the name as a whole word, after one of the words above."""
    gate = _SYMBOL_GATES.get(language)
    if gate is None or not name:
        return True
    # str.find, not a regular expression: one with a look-behind first scans the text slowly.
    at = line.find(name)
    while at >= 0:
        end = at + len(name)
        before = line[at - 1] if at else " "
        after = line[end] if end < len(line) else " "
        whole = not (before.isalnum() or before in "_$") and not (after.isalnum() or after in "_$")
        if whole and gate(line, 0, at):
            return True
        at = line.find(name, end)
    return False


def _may_define(text, language, name):
    """
    False when no line of [text] can hold a definition of [name]: one needs the name after one of the
    words above on its line. True for a language with no such words.
    """
    return any(_may_define_line(line, language, name) for line in text.split("\n"))


# In Kotlin, a line no deeper than a function that is not what is left of its head: the function ended before it.
_AFTER_A_FUNCTION = re.compile(r"\s*(?!where\b)[}@\w]")


def _ended(lines, _name, indent, begins, deep, number):
    """Whether the definition of [_name], [indent] deep, is over before line [number] of [lines], which is [deep]. A
    Kotlin function, which begins on line [begins], may be though that is deeper: it then belongs to something without a
    name of its own (``companion object {``) or to a value. The lines of a string in three quotes say nothing."""
    if indent >= deep or not begins:
        return indent >= deep
    quoted = False
    for line in lines[begins - 1 : number - 1]:
        if not quoted and line is not lines[begins - 1] and _AFTER_A_FUNCTION.match(line) and len(line) - len(line.lstrip()) <= indent:
            return True
        quoted ^= line.count('"""') % 2 == 1
    return False


# A companion object without a name, which defines nothing itself.
_COMPANION = re.compile(r"\s*(?:\w+\s+)*companion\s+object\s*(?:[:{]|$)")


def _regex_symbols(text, language):
    """Definitions found line by line; nesting comes from indentation, which holds in formatted code."""
    patterns = REGEX_SYMBOLS.get(language)
    if not patterns:
        return []
    gate = _SYMBOL_GATES.get(language)
    found = []
    stack = []  # (name, indent, line where it is a Kotlin function) of the enclosing definitions
    lines = text_lines(text)
    for number, line in enumerate(lines, start=1):
        if gate is not None and not gate(line):
            continue
        name, kind = _defined_on(line, patterns)
        indent = len(line) - len(line.lstrip())
        if name is None:
            stack = _before_companion(stack, line, indent) if language == "kotlin" else stack
            continue
        while stack and _ended(lines, *stack[-1], indent, number):
            stack.pop()
        scope = ".".join(around for around, _, _ in stack)
        if scope and kind == "function":
            kind = "method"
        found.append({"name": name, "kind": kind, "line": number, "end": None, "scope": scope, "signature": ""})
        stack.append((name, indent, number if language == "kotlin" and kind in ("function", "method") else 0))
    return found


def _before_companion(stack, line, indent):
    """[stack], the definitions around [line], [indent] deep, without those that end before it where it begins a companion object
    without a name: what follows is in the class around that, not in the one before it."""
    return [around for around in stack if around[1] < indent] if _COMPANION.match(line) else stack


def _defined_on(line, patterns):
    """(the name, the kind) of what [line] defines by the first of the [patterns] of its language to fit; (None, None) for
    nothing."""
    for pattern, kind in patterns:
        match = pattern.match(line)
        if match and match.group(1) not in JAVA_NOT_METHODS:
            return match.group(1), kind
    return None, None


# Values declared at a module's top level (`export let version = 0`, `MAX_SIZE = 3`), which a file exports or
# imports like any definition. Only symbols_for lists them: the call graph reads _regex_symbols, where a value
# would be taken for something called. Only lines at column 0: an indented one is a local or a field.
_MODULE_VALUES = {
    "javascript": re.compile(r"^(?:export[ \t]+)?(?:declare[ \t]+)?(?:const|let|var)[ \t]+" + _IDENT + r"\b", re.M),
    "python": re.compile(r"^([A-Za-z_]\w*)[ \t]*(?::[^=\n]+)?=(?!=)", re.M),
}
_MODULE_VALUES["typescript"] = _MODULE_VALUES["javascript"]
# Words the Python pattern could take for a name when the file does not parse (`print = ...` is Python 2 only).
PYTHON_NOT_VALUES = {"if", "elif", "else", "for", "while", "with", "try", "except", "finally", "return", "assert", "del", "print"}


def _module_values(text, language, symbols, parsed=None):
    """[symbols] with the top-level values of [text] added, each once, after them. For Python, [parsed] is what
    _python_symbols put in its values list: from the tree when the file parsed, so a line of a docstring or of a
    string written at the margin (`key = value` in an embedded INI file) is no value."""
    pattern = _MODULE_VALUES.get(language)
    if pattern is None:
        return symbols
    taken = {symbol["line"] for symbol in symbols}
    added = []
    skipped = PYTHON_NOT_VALUES if language == "python" else ()
    seen = set()

    def add(name, number):
        if number not in taken and name not in skipped and (name, number) not in seen:
            seen.add((name, number))
            added.append({"name": name, "kind": "variable", "line": number, "end": None, "scope": "", "signature": ""})

    if parsed:
        for name, number in parsed[1:]:
            add(name, number)
    else:
        number, counted = 1, 0
        for match in pattern.finditer(text):
            number += text.count("\n", counted, match.start())
            counted = match.start()
            add(match.group(1), number)
    return symbols + added if added else symbols


def name_parts(text, separators):
    """[text] split at [separators] into the parts of a qualified name, each as plain_name reads it."""
    return [part for part in (plain_name(piece) for piece in re.split(separators, text)) if part]


def file_symbols(text, language, parsed=None, tree_until=None):
    """What _file_symbols finds, also after a carriage return alone, which ends a line to a compiler: each on the line that
    text_lines gives it."""
    if "\r" not in text:
        return _file_symbols(text, language, parsed, tree_until)
    symbols, how = _file_symbols(text.replace("\r", "\n"), language, parsed, tree_until)
    numbers = [number for number, line in enumerate(text.split("\n"), start=1) for _ in line.split("\r")]
    for symbol in symbols or ():
        symbol.update(line=numbers[symbol["line"] - 1], end=numbers[symbol["end"] - 1] if symbol.get("end") else symbol.get("end"))
    if parsed:
        parsed[:] = [each and (each[0], numbers[each[1] - 1]) for each in parsed]
    return symbols, how


def _file_symbols(text, language, parsed, tree_until):
    """
    (symbols, how they were read) for one file's [text] in [language]: by Python's own parser ("ast"),
    by a syntax tree ("tree") or by the line patterns ("pattern"); (None, "ctags") for a language only
    ctags reads. Python's module-level assignments go to [parsed], a list, as _python_symbols takes it.
    A tree is read only while [tree_until] (time.monotonic()) lies ahead, where it is given: past it the
    patterns answer, which is no worse than where no tree is installed.
    """
    if language == "python":
        return _python_symbols(text, parsed), "ast"
    if language in TREE_LANGUAGES and (tree_until is None or time.monotonic() < tree_until):
        symbols = SYNTAX.definitions(language, text, lambda: _regex_symbols(text, language))
        if symbols is not None:
            return symbols, "tree"
    if language in REGEX_SYMBOLS:
        return _regex_symbols(text, language), "pattern"
    return None, "ctags"


def symbols_for(files):
    """
    Maps each source file's resolved path to its symbols. Python's own parser, a syntax tree where the
    guest has tree-sitter and the language's grammar (TREE_LANGUAGES), and the line patterns above cover
    the common languages and stay fast on a phone (universal-ctags' Kotlin parser takes seconds on a
    large module); ctags covers the rest (C, C++, C#, Scala, Dart...).
    """
    sources = [f for f in files if f.suffix.lower() in SOURCE_EXTENSIONS]
    result = {}
    for_ctags = []
    for path in sources:
        language = SOURCE_EXTENSIONS[path.suffix.lower()]
        if language != "python" and language not in REGEX_SYMBOLS and language not in TREE_LANGUAGES:
            for_ctags.append(path)
            continue
        text = _read_text(path)
        if text is None:
            continue
        parsed = []
        symbols, _ = file_symbols(text, language, parsed)
        symbols = _module_values(text, language, symbols, parsed)
        if symbols:
            result[str(_canonical(path))] = symbols
    for key, symbols in (_ctags_symbols(for_ctags) or {}).items():
        result[key] = _relative_scopes(symbols)
    return {key: sorted(symbols, key=lambda s: s["line"]) for key, symbols in result.items()}


def _may_define_file(path, name):
    language = SOURCE_EXTENSIONS.get(path.suffix.lower())
    if language not in _SYMBOL_GATES:
        return True
    text = _read_text(path)
    return text is None or _may_define(text, language, name)


def _relative_scopes(symbols):
    """Drops the namespace or package every ctags scope in a file starts with, keeping the nesting."""
    names = {s["name"] for s in symbols}
    for symbol in symbols:
        parts = symbol["scope"].split(".") if symbol["scope"] else []
        while parts and parts[0] not in names:
            parts.pop(0)
        symbol["scope"] = ".".join(parts)
    return symbols


def _line_of(path, number, cache):
    lines = cache.get(path)
    if lines is None:
        text = _read_text(path) or ""
        lines = cache[path] = text_lines(text)
    if 0 < number <= len(lines):
        return lines[number - 1].strip()
    return ""


def _shorten(text, limit=140):
    return text if len(text) <= limit else text[: limit - 1] + "…"


# ----------------------------------------------------------------------------- tools


# Of a project whose map has no room for all: the definitions shown of a file at first, the files where a program starts that
# come before all others, the files read at a time, the part of the reply for them and the rows for the folders of the rest.
MAP_ROWS, MAP_ENTRIES, MAP_BATCH, MAP_SHARE, MAP_FOLDERS = 8, 5, 20, 0.8, 40
# Where a program starts, by the file's name.
STARTS = re.compile(r"(?:main|Main|Program|App|MainActivity|\w*Application)\.\w+|(?:__main__|manage|app|cli|server)\.py|(?:index|app|cli|server)\.[cm]?[jt]sx?")
# The line of a definition that says nothing to other files.
INNER = re.compile(r"(?:[^\w\s]?\w+\s+)*?(?:private\s|companion\s+object\b)")


def tool_project_map(args):
    root = _resolve(args.get("path"))
    if root.is_file():
        return tool_outline(args)
    max_files = _int(args, "max_files", 150, high=2000)
    max_chars = _int(args, "max_chars", DEFAULT_MAX_CHARS, low=200, high=200000)
    globs = _globs(args.get("include"))
    listed = list_files(root)
    files = [f for f in listed if f.suffix.lower() in SOURCE_EXTENSIONS and _matches(f, root, globs)]
    if not files:
        return f"No source files under {root}."
    head = f"{len(files)} source files under {_show(root)}"
    symbols = {}
    if len(files) <= max_files:
        symbols = symbols_for(files)
        whole = "\n".join([head, *(_map_rows(path, symbols) for path in files)])
        if len(whole) <= max_chars:
            return whole
    ranking = _most_first(root, files, listed)
    return _clip(_ranked_map(root, ranking, symbols, head, max_files, max_chars), max_chars)


def _map_rows(path, symbols, most=None, cache=None):
    """What the map shows of the file [path]: its name, and the lines of its definitions among the [symbols] of the files
    read so far; only up to [most] of those that others may use, if there are any, the file's own before its classes'."""
    entries = _map_entries(symbols.get(str(_canonical(path)), []), most is not None)
    note = _unparsed_note(entries)
    out = [_show(path) + ("" if entries else " (no symbols found)") + (f" ({note})" if note else "")]
    cache = {} if cache is None else cache
    rows = [(entry, _line_of(path, entry["line"], cache) or f"{entry['kind']} {entry['name']}") for entry in entries]
    if most is not None:
        rows = [row for row in rows if not (row[0]["name"].startswith("_") or INNER.match(row[1]))] or rows
        rows = sorted(sorted(rows, key=lambda row: bool(row[0]["scope"]))[:most], key=lambda row: row[0]["line"])
    for entry, line in rows:
        out.append(f"{'    ' if entry['scope'] else '  '}{entry['line']}: {_shorten(line)}")
    return "\n".join(out + [f"  … {len(entries) - len(rows)} more"] * (len(rows) < len(entries)))


def _map_entries(symbols, values):
    """Those of a file's [symbols] that a map shows. A class's properties are left to the file's own outline: across many files
    they would cost the lines of others; those of a file that has nothing else are shown where [values] are asked for."""
    entries = [s for s in symbols if s["scope"].count(".") < 1 and s["kind"] != "property"]
    return entries or [s for s in symbols if values and not s["scope"]]


def _ranked_map(root, ranking, symbols, head, max_files, max_chars):
    """The map of the project at [root] whose files have no room in [max_chars]: up to [max_files] of them in the order of the
    [ranking], and then how many more are in which folder. [symbols] holds those of the files read so far."""
    room = max_chars * MAP_SHARE - len(head) - 200  # the rest of the first line
    shown, left = _shown_files(ranking, symbols, max_files, room)
    counted = "what most others import" if ranking.counts else "by path, as counting imports takes too long without ripgrep" if ranking.counts is None else "by path"
    head += f" ({len(shown)} shown: {'where it starts, then ' if ranking.starts else ''}{counted}; of each its first definitions)"
    names = [os.path.relpath(path, root).replace(os.sep, "/") for path in left]
    rest = _folders_left(root, names, max_chars - len(head) - sum(len(rows) + 1 for rows in shown.values()))
    _fill(shown, ranking, symbols, max_chars - len(head) - len(rest))
    return "\n".join([head, *shown.values()]) + rest


# The files of a project in the order of how much they say of it, those of them where it starts, and how many files import
# each: none that is known where that is {}, and None where it could not be counted.
Ranking = collections.namedtuple("Ranking", "files starts counts")


def _most_first(root, files, listed):
    """The Ranking of the source [files] of the project at [root], among all that are [listed]: where it starts, then what most
    others import, with tests and build scripts last."""
    names = {path: os.path.relpath(path, root).replace(os.sep, "/") for path in files}
    found = _imported_by(root, sorted(names.values()), listed)
    counts = found if found is None else {path: len(found[name]) for path, name in names.items() if name in found}
    # An index that others import hands on what stands beside it, and starts nothing.
    starts = [path for path, name in names.items() if STARTS.fullmatch(path.name) and not _rank(name, "") and not (path.stem == "index" and path in (counts or {}))]
    starts = set(sorted(starts, key=lambda path: (names[path].count("/"), names[path]))[:MAP_ENTRIES])

    def order(path):
        name = names[path]
        size = path.stat().st_size if name.endswith(".go") and path.is_file() else 0  # the files of a Go package are imported as one
        # A build script defines what no other file imports, and says little of what the project is.
        return _rank(name, ""), name.endswith(".kts"), path not in starts, -(counts or {}).get(path, 0), -size, name

    return Ranking(sorted(files, key=order), starts, counts)


def _folders_left(root, left, room):
    """What a map says after its files of those [left] out, by folder, in as many rows as have [room]; "" for none."""
    for most in (MAP_FOLDERS, MAP_FOLDERS // 2, MAP_FOLDERS // 4, 3) if left else ():
        rows = [f"  {_show(root / folder)}{os.sep} ({count})" for folder, count in _by_folder(left, most)]
        rest = "\n".join(["\nNot shown, by folder (pass one as path for its map):", *rows])
        if len(rest) <= room:
            return rest
    return ""


def _file_rows(path, ranking, symbols, most, cache=None):
    """The _map_rows of the file [path] with how many files import it, by the [ranking]."""
    name, line, rest = _map_rows(path, symbols, most, cache).partition("\n")
    count = (ranking.counts or {}).get(path)
    return name + (f" (imported by {count})" if count else "") + line + rest


def _shown_files(ranking, symbols, most, room):
    """({file: what the map shows of it}, those left out) of the files of the [ranking]: up to [most], as many as have [room].
    They are read into [symbols] some at a time, as most have no room."""
    shown, left = {}, []
    for at, path in enumerate(ranking.files):
        if len(shown) == most:
            return shown, left + ranking.files[at:]
        if at % MAP_BATCH == 0:
            symbols.update(symbols_for([path for path in ranking.files[at : at + MAP_BATCH] if str(_canonical(path)) not in symbols]))
        rows = _file_rows(path, ranking, symbols, MAP_ROWS)
        if "\n" not in rows and path not in ranking.starts and (path.stem in ("__init__", "index") or path not in (ranking.counts or {})):
            left.append(path)  # it defines nothing, or hands on what others define
            continue
        room -= len(rows) + 1
        if room < 0 and shown:
            return shown, left + ranking.files[at:]
        shown[path] = rows
    return shown, left


def _fill(shown, ranking, symbols, room):
    """Gives the files [shown] more of their definitions while there is [room] for all: twice as many of each in turn, the first
    files first, and in the end all of them."""
    room -= sum(len(rows) + 1 for rows in shown.values())
    caches = {path: {} for path in shown}
    for most in (MAP_ROWS * 2, MAP_ROWS * 4, MAP_ROWS * 8, None):
        for path, rows in shown.items():
            fuller = _file_rows(path, ranking, symbols, most, caches[path]) if "\n  … " in rows else rows
            if len(fuller) - len(rows) <= room:
                room -= len(fuller) - len(rows)
                shown[path] = fuller


def _by_folder(names, most):
    """[(folder, how many of [names] are below it and in no other row)], in order: up to [most] rows, the folders with the
    most source code told apart furthest."""
    weights = {name: 1 if _rank(name, "") else 4 for name in names}

    def weight(found):
        return sum(weights[name] for name in found)

    groups, whole = {"": names}, set()
    while len(whole) < len(groups):
        folder = max((name for name in groups if name not in whole), key=lambda name: weight(groups[name]))
        below = {}
        for name in groups.pop(folder):
            inner, slash, _ = name[len(folder) :].partition("/")
            below.setdefault(folder + inner + slash if slash else folder, []).append(name)
        room = most - len(groups)
        if len(below) > room:  # only the largest are told apart, and leave some room for other folders'
            for name in sorted(below, key=lambda name: weight(below[name]))[: len(below) - room // 2]:
                below.setdefault(folder, []).extend(below.pop(name) if name != folder else [])
        whole.update({folder} & below.keys())
        groups.update(below)
    return sorted((folder or ".", len(found)) for folder, found in groups.items())


# Bytes of the longest line that is read for what it imports, and seconds for reading the files without ripgrep.
LONGEST_IMPORT = 400
IMPORTS_BUDGET_S = 3


def _import_lines(root, names):
    """(file, line) of each line that imports something in the source files [names] below [root]; None where ripgrep is not
    here and reading them took too long."""
    flags = ["--json", *_type_flags(SOURCE_EXTENSIONS), "--type", "andcode"]
    cmd = _rg_files_cmd(root, [IMPORTS.LINES], True, flags, fixed=False)
    found = _rg_texts(cmd, root, LONGEST_IMPORT) if cmd is not None else None
    if found is not None:
        return [(os.path.relpath(path, root).replace(os.sep, "/"), line) for path, lines in found for line in lines]
    until, pattern, rows = time.monotonic() + IMPORTS_BUDGET_S, re.compile(IMPORTS.LINES), []
    for name in names:
        if time.monotonic() > until:
            return None
        with contextlib.suppress(OSError):  # one that is gone by now
            rows += [(name, line) for line in text_lines(_read_text(root / name) or "") if len(line) <= LONGEST_IMPORT and pattern.search(line)]
    return rows


def _imported_by(root, names, listed=()):
    """{file: the files that import it} for the source files [names] of the folder [root], with the files that say what a project
    calls its own modules among all that are [listed] and above; None where _import_lines gives none. A folder of a project
    imports by the names that hold at the top of that."""
    rows = _import_lines(root, names) if IMPORTS is not None else []
    if not rows:
        return rows if rows is None else {}
    top = _names_start(root)
    below = "" if top == root else os.path.relpath(root, top).replace(os.sep, "/") + "/"
    known = [*listed, *_above(root, top)]
    manifests = [(str(path), _read_text(path) or "") for path in known if IMPORTS.MANIFESTS.fullmatch(path.name)]
    held = IMPORTS.Imports(str(top), [below + name for name in names], SOURCE_EXTENSIONS, _packages_of(top, known), manifests, lambda name: _read_text(top / name))
    found = held.importers([(below + name, line) for name, line in rows])
    return {name[len(below) :]: {each[len(below) :] for each in by} for name, by in found.items()}


def _names_start(root):
    """The folder that the names of modules below [root] start from: the top of its git work tree, or outside git the current
    folder where [root] is in that."""
    here = Path.cwd()
    return next((each for each in (root, *root.parents) if (each / ".git").exists()), here if here in root.parents else root)


def _packages_of(top, known):
    """What the package.json and the settings of TypeScript among the files [known] say of the project at [top]; None without any."""
    settings = [os.path.relpath(path, top).replace(os.sep, "/") for path in known if PACKAGES is not None and PACKAGES.MANIFESTS.search(path.name)]
    return PACKAGES.Packages(str(top), settings, read_settings, _read_text) if settings else None


def _above(root, top):
    """The files that stand right in the folders above [root], up to the project's [top]; of those above that only a go.mod."""
    found = []
    for folder in root.parents:
        inside = folder == top or top in folder.parents
        with contextlib.suppress(OSError):  # one that can't be read
            found += [path for path in (sorted(folder.iterdir()) if inside else [folder / "go.mod"]) if path.is_file()]
    return found


def tool_outline(args):
    path = _resolve(args.get("path"))
    if not path.is_file():
        raise ToolError("path must be a file; files_project_map maps a directory")
    symbols = symbols_for([path]).get(str(path.resolve()), [])
    if not symbols:
        if path.suffix.lower() not in SOURCE_EXTENSIONS:
            return f"{path.name}: not a source file this tool knows ({', '.join(sorted(SOURCE_EXTENSIONS))})."
        return f"{path.name}: no classes or functions found."
    if any(not symbol["end"] for symbol in symbols):
        symbols = _with_ends(path, symbols)
    max_chars = _int(args, "max_chars", DEFAULT_MAX_CHARS, low=500, high=200000)
    cache = {}
    note = _unparsed_note(symbols)
    out = [f"{_show(path)} ({len(symbols)} symbols)" + (f"; {note}" if note else "")]
    for symbol in symbols:
        depth = symbol["scope"].count(".") + 1 if symbol["scope"] else 0
        span = f"{symbol['line']}-{symbol['end']}" if symbol["end"] else str(symbol["line"])
        source = _shorten(_line_of(path, symbol["line"], cache))
        out.append(f"{'  ' * depth}{symbol['kind']} {symbol['name']}  [{span}]  {source}")
    # One file can hold more than the budget: the outline used to be the one reply that ignored max_chars.
    return _clip("\n".join(out), max_chars)


def _with_ends(path, symbols):
    """[symbols] with the last lines ctags left out. Universal-ctags gives none for Kotlin, TypeScript and
    Rust (and for Go before 6.x), so an outline showed only where each one starts and an agent read the
    whole file to find where it ends. The extents files_read_symbol uses fill them in."""
    read = globals().get("MODULES", {}).get("andcode_files_read")
    if read is None:
        return symbols
    try:
        model = read._models([str(path)]).get(str(path)) or {}
    except Exception:  # noqa: BLE001 - the outline still lists what ctags found
        return symbols
    ends = {(sym["n"], sym["s"]): sym.get("e") for sym in model.get("syms", [])}
    return [dict(symbol, end=symbol["end"] or ends.get((symbol["name"], symbol["line"]))) for symbol in symbols]


def _parse_at(value, project=None):
    """'path:line[:column]' to (resolved path, line, column or None); a relative path is taken from [project] when it is there."""
    match = re.fullmatch(r"(.+?):(\d+)(?::(\d+))?", str(value).strip())
    if not match:
        raise ToolError("at must look like path:line or path:line:column, e.g. src/app.py:42")
    given = Path(os.path.expanduser(match.group(1)))
    if project is not None and not given.is_absolute() and Path(project, given).is_file():
        given = Path(project, given)
    path = _resolve(given)
    if not path.is_file():
        raise ToolError(f"at must name a file: {match.group(1)}")
    return path, int(match.group(2)), (int(match.group(3)) - 1 if match.group(3) else None)


_JS_FROM = re.compile(r"\bfrom\s*[\x22\x27]([^\x22\x27]+)[\x22\x27]")
_JS_NAMED = re.compile(r"\{([^}]*)\}")
_JS_DEFAULT = re.compile(r"^(?P<default>[\w$]+)\s*(?:,|$)")
_JS_REQUIRE = re.compile(r"\{(?P<named>[^}]*)\}\s*=\s*require\(\s*[\x22\x27](?P<module>[^\x22\x27]+)[\x22\x27]")
_DEFAULT_EXPORT = re.compile(r"^\s*export\s+default\s+(?:abstract\s+)?(?:class|function|const|let|var)\s+(?P<name>[\w$]+)")
_PY_FROM = re.compile(r"^\s*from\s+(?P<module>[\w.]+)\s+import\s+(?P<names>[^#\n;(]+)")
_JS_MODULE_SUFFIXES = (".ts", ".tsx", ".d.ts", ".js", ".jsx", ".mjs", ".cjs", ".json")
_JS_INDEX_NAMES = ("index.ts", "index.tsx", "index.js", "index.jsx", "index.mjs", "index.cjs")
_QUOTED_NAME = "\"'"


def _js_import(text, name):
    """(the name the module exports it under, the module) for [name] bound by the import statement [text], or
    (None, None): a namespace import (`* as x`) binds the module, and anything else does not bind [name]."""
    module = _JS_FROM.search(text)
    if module is None:
        required = _JS_REQUIRE.search(text)
        if required is None:
            return None, None
        for item in required.group("named").split(","):
            original, _, local = [part.strip() for part in item.partition(":")]
            if local == name:
                return original.strip(_QUOTED_NAME), required.group("module")
        return None, None
    rest = re.sub(r"^\s*(?:import|export)\s+(?:type\s+)?", "", text[: module.start()])
    named = _JS_NAMED.search(rest)
    if named is not None:
        for item in named.group(1).split(","):
            # `import { type Link }`: the inline modifier is no part of the name.
            item = re.sub(r"^type\s+(?!as\b)(?=[\w$'\"])", "", item.strip())
            parts = [part.strip() for part in re.split(r"\s+as\s+", item)]
            if parts[-1] == name:
                return parts[0].strip(_QUOTED_NAME), module.group(1)
    bare = _JS_NAMED.sub("", rest).strip().rstrip(",").strip()
    default = _JS_DEFAULT.match(bare)
    if default is not None and default.group("default") == name:
        return "default", module.group(1)
    return None, None


def _py_import(line, name):
    """(the name the module exports it under, the module) for [name] bound by the `from ... import` on [line]."""
    match = _PY_FROM.match(line)
    if match is None:
        return None, None
    for item in match.group("names").split(","):
        parts = [part.strip() for part in re.split(r"\s+as\s+", item.strip())]
        if parts[-1] == name:
            return parts[0], match.group("module")
    return None, None


def _relative_module(target, module, language, project):
    """The file a relative import's [module] names from [target], or None for a package's module or one not here."""
    target = Path(target)
    if language in ("javascript", "typescript"):
        if not module.startswith("."):
            return None
        base = target.parent / module
        # The name is kept whole: a specifier with a dot in it (./util.helpers) is not util with a suffix to swap.
        stems = [base] + [base.with_name(base.name + suffix) for suffix in _JS_MODULE_SUFFIXES]
        # TypeScript imports the .js a build would emit from its .ts source (moduleResolution node16).
        if base.suffix in (".js", ".jsx", ".mjs", ".cjs"):
            stems += [base.with_suffix(suffix) for suffix in (".ts", ".tsx", ".mts", ".cts", ".d.ts")]
        stems += [base / index for index in _JS_INDEX_NAMES]
    elif language == "python":
        if not re.fullmatch(r"[\w.]+", module):
            return None
        dots = len(module) - len(module.lstrip("."))
        folder, parts = target.parent, module.lstrip(".").split(".")
        for _ in range(max(0, dots - 1)):
            folder = folder.parent
        stems = []
        if not dots:
            folder, parts = Path(project), module.split(".")
        for base in (folder, folder / "src"):
            stems += [base.joinpath(*parts).with_suffix(".py"), base.joinpath(*parts) / "__init__.py"]
    else:
        return None
    return next((stem for stem in stems if stem.is_file()), None)


def _imported_definition(target, number, name, project):
    """
    Where [name] is declared when line [number] of [target] only imports it, as (path, line): the relative module
    the import names, read for the definition it exports. A language server stops at the import, where the name
    is bound rather than declared. None for any other line, a package's module, or a module that is not there.
    """
    lines = (_read_text(Path(target)) or "").split("\n")
    if not 0 < number <= len(lines):
        return None
    language = SOURCE_EXTENSIONS.get(Path(target).suffix.lower())
    if language in ("javascript", "typescript"):
        start = number - 1
        while start > 0 and number - start < 40 and not re.match(r"\s*(?:import|export)\b", lines[start]):
            start -= 1
        text = lines[start] + "\n"
        # A statement names its module where it starts, or after a list of names left open (`import {`). One that
        # closes without naming one (`export { Foo };`, a side-effect import) is no import of [name], and must
        # not take the next line that happens to hold `from '...'` for its own.
        while _JS_FROM.search(text) is None and (text.count("{") > text.count("}") or text.rstrip().endswith(",")):
            if start + 1 >= len(lines) or start + 1 > number + 40:
                break
            start += 1
            text += lines[start] + "\n"
        imported, module = _js_import(text, name)
    elif language == "python":
        imported, module = _py_import(lines[number - 1], name)
    else:
        return None
    if imported is None:
        return None
    source = _relative_module(target, module, language, project)
    if source is None:
        return None
    symbols = symbols_for([source]).get(str(_canonical(source)))
    if not symbols:
        return None
    if imported == "default":
        for line in (_read_text(source) or "").split("\n"):
            exported = _DEFAULT_EXPORT.match(line)
            if exported is not None:
                imported = exported.group("name")
                break
        else:
            return None
    # A module's own import of the name is no declaration: what it exports is defined at its top level.
    top = [symbol for symbol in symbols if symbol["name"] == imported and not symbol["scope"]]
    found = top or [symbol for symbol in symbols if symbol["name"] == imported]
    return (source, found[0]["line"]) if found else None


def _definition_at(name, at, project):
    """The reply for files_find_symbol with at, or (None, a note) when no language server can answer."""
    path, line, column = _parse_at(at, project if project.is_dir() else None)
    if LSP is None or not LSP.enabled():
        return None, "Language servers are off in AndCode's settings, so every definition of the name is listed."
    if column is None:
        column = LSP.column_of(str(path), line, name)
        if column is None:
            raise ToolError(f"{name!r} is not on line {line} of {_show(path)}; pass at as path:line:column.")
    try:
        with LSP.within(LSP_CALL_BUDGET_S):
            found, server = LSP.definition_at(str(path), line, column, str(project))
    except LSP.LspError as exc:
        return None, f"Language server not used: {exc}. Every definition of the name is listed instead."
    if not found:
        return None, f"{server} found no definition for {name!r} at {_show(path)}:{line}; every definition of the name is listed instead."
    cache = {}
    out = [f"{name!r} at {_show(path)}:{line} is defined at ({server}):"]
    for target, number, _ in found:
        declared = _imported_definition(Path(target), number, name, project)
        if declared is not None:
            out.append(f"{_show(declared[0])}:{declared[1]}: {_shorten(_line_of(declared[0], declared[1], cache))}")
            out.append(f"  (through the import on line {number} of {_show(target)})")
        else:
            out.append(f"{_show(target)}:{number}: {_shorten(_line_of(Path(target), number, cache))}")
    return "\n".join(out), None


def plain_name(name):
    """A name as the tools take it: one Kotlin writes in backticks (`a test`) is taken without them, as the
    syntax tree lists it."""
    return name[1:-1] if len(name) > 2 and name.startswith("`") and name.endswith("`") else name


def scope_variants(scope, companion=None):
    """[scope] as the chains of names a qualifier may match at their end. For a member of a Kotlin companion
    object, [companion] is the object's name as the syntax tree gave it, and the chain without that link is
    there too: Kotlin reaches the member as Outer.member (andcode-files-syntax.py)."""
    if SYNTAX is None or not companion:
        return (scope.split(".") if scope else [],)
    return SYNTAX.scope_variants(scope, companion)


def _qualifier_chains(scope, key, folder, companion=None):
    """
    The chains of names a qualifier may match at their end, for a symbol of scope [scope] defined in
    [key] under [folder], as the call graph reads them too: the scope alone (`Report.render`), the
    file's folders before it (`demo.Report.render` for a class of package demo under src/demo), and
    the file itself as a module (`tools.report.render` for a function of tools/report.py). The call
    graph takes a package name before the scope as well; this one has no package to look at.
    """
    try:
        module = list(Path(key).resolve().relative_to(folder.resolve()).with_suffix("").parts)
    except ValueError:
        module = []
    if module and module[-1] in ("__init__", "index", "mod"):
        module.pop()
    chains = []
    for names in scope_variants(scope, companion):
        chains += (names, module[:-1] + names, module + names)
    return tuple(chains)


# Every way of asking for a definition, each with its rules; the complexity predates the syntax trees. skipcq: PY-R1000
def tool_find_symbol(args):
    name = str(args.get("name") or "").strip()
    if not name:
        raise ToolError("name is required")
    note = None
    if args.get("at"):
        answer, note = _definition_at(name, args.get("at"), _resolve(args.get("path")))
        if answer is not None:
            return answer
    root = _resolve(args.get("path"))
    exact = args.get("exact", True) is not False
    kind = str(args.get("kind") or "").strip().lower()
    max_results = _int(args, "max_results", 50, high=1000)
    # Report.render and tools.report.render name one method of one class, as they do for
    # files_impact, files_callees and files_rename_symbol.
    parts = name_parts(name, r"\.|::")
    if not parts:
        raise ToolError("name is required")
    member, qualifier = parts[-1], parts[:-1]
    folder = root if root.is_dir() else root.parent
    # Only parse files that mention the name at all: on a large project this is most of the speed-up.
    candidates = _defining_candidates(root, member) if exact else files_mentioning(root, [member], False)[member]
    cache = {}
    hits = []
    for key, symbols in symbols_for(candidates).items():
        for symbol in symbols:
            matched = symbol["name"] == member if exact else member.lower() in symbol["name"].lower()
            if qualifier:
                chains = _qualifier_chains(symbol["scope"], key, folder, symbol.get("companion"))
                matched = matched and any(chain[-len(qualifier) :] == qualifier for chain in chains)
            if matched and (not kind or symbol["kind"] == kind):
                hits.append((Path(key), symbol))
    if not hits:
        return f"No definition of {name!r} found under {root}." + (f"\n{note}" if note else "")
    hits.sort(key=lambda hit: (str(hit[0]), hit[1]["line"]))
    out = [f"{len(hits)} definition(s) of {name!r}" + (f", first {max_results} shown" if len(hits) > max_results else "")]
    for path, symbol in hits[:max_results]:
        scope = f" in {symbol['scope']}" if symbol["scope"] else ""
        source = _shorten(_line_of(path, symbol["line"], cache))
        out.append(f"{_show(path)}:{symbol['line']}: {symbol['kind']} {symbol['name']}{scope}  {source}")
    if note:
        out.append(note)
    return "\n".join(out)


def _git_dot(root):
    """The .git (folder, or file in a worktree) above [root], found without a git process, or None."""
    for folder in (root, *root.parents):
        dot = folder / ".git"
        if dot.exists():
            return dot
    return None


def _in_git_tree(root):
    return _git_dot(root) is not None


_TRACKED_IGNORED = {}  # root -> (git index stamp, [tracked files .gitignore would hide])
MAX_TRACKED_IGNORED = 2000
MAX_NAMED_FILES = 12000  # files a second search is given by name, past which it searches the tree
MAX_NAMED_BYTES = 512 * 1024  # and the bytes of their names, kept well under what one command line can hold


def _index_stamp(dot):
    """Changes whenever git's index does, so the list below is asked for again only then."""
    gitdir = dot
    if dot.is_file():
        try:
            line = dot.read_text(encoding="utf-8", errors="replace").strip()
        except OSError:
            return None
        if not line.startswith("gitdir:"):
            return None
        gitdir = (dot.parent / line[len("gitdir:"):].strip()).resolve()
    try:
        stat = os.stat(gitdir / "index")
    except OSError:
        return None
    return (stat.st_mtime_ns, stat.st_size, stat.st_ino)


def _tracked_ignored(root, dot):
    """Tracked files under [root] that a .gitignore matches. list_files has them, as git does, and ripgrep's
    walk skips them, so they go to ripgrep by name. None when there are too many to name."""
    stamp = _index_stamp(dot)
    cached = _TRACKED_IGNORED.get(root)
    if stamp is not None and cached and cached[0] == stamp:
        return cached[1]
    result = _run(["git", "ls-files", "-z", "--cached", "--ignored", "--exclude-standard"], cwd=str(root), timeout=15)
    if result is None or result[0] != 0:
        return None
    names = [name for name in result[1].split("\0") if name]
    if len(names) > MAX_TRACKED_IGNORED:
        names = None
    if stamp is not None:
        _TRACKED_IGNORED[root] = (stamp, names)
    return names


def _rg_files_cmd(root, needles, case_sensitive, flags, fixed=True, files=None):
    """The ripgrep command looking for the fixed strings [needles] (or patterns, without [fixed]) in the files under
    [root] that list_files lists, or only in [files] when they are given; None when ripgrep is missing or that
    set cannot be named."""
    rg = _rg()
    if rg is None or not root.is_dir():
        return None
    # ripgrep's own .ignore and .rgignore files are not git's, and list_files does not read them.
    cmd = [rg, *flags, *(["--fixed-strings"] if fixed else []), "--no-messages", "--no-ignore-dot"]
    cmd += ["--max-filesize", str(MAX_PARSE_BYTES)]
    named = []
    dot = _git_dot(root)
    # Files given by name, unless there are too many for one command line: then the tree is searched after all.
    given = [os.path.relpath(path, root) for path in files] if files is not None and len(files) <= MAX_NAMED_FILES else None
    if given is not None and sum(len(name.encode("utf-8", "surrogateescape")) + 1 for name in given) > MAX_NAMED_BYTES:
        given = None  # long paths: the command line would not hold them (E2BIG), so the tree is searched
    if given is not None:
        named = given
    elif dot is not None:
        # As list_files: tracked and untracked files git does not ignore, hidden ones included, and tracked
        # files a .gitignore matches, which ripgrep searches when it is given their names.
        cmd += ["--hidden", "--glob", "!.git"]
        named = _tracked_ignored(root, dot)
        if named is None:
            return None
    else:
        # As list_files' own walk: no hidden files or folders, none of SKIP_DIRS.
        cmd += [arg for folder in sorted(SKIP_DIRS) for arg in ("--glob", f"!{folder}/")]
    if not case_sensitive:
        cmd.append("--ignore-case")
    for needle in needles:
        cmd += ["-e", needle]
    return cmd + ["--", *(["."] if given is None else []), *named]


# ripgrep's flags for "which files hold it": not --files-with-matches, with which it asks where every folder on the way to
# each file it names leads (as for any output but this one, in 14 and 15): 12,000 system calls for the 1,250 Kotlin files
# of this app's repository, and three times as long under PRoot.
FIRST_MATCH = ("--json", "--max-count", "1")


def _rg_events(cmd, root, begins, take):
    """[[take](data) of each line that [begins] so of what [cmd], a ripgrep with --json, writes]; None when it can't say. Read
    as it comes, as each match comes with the whole line it is in: of minified files that is all of them."""
    try:
        with contextlib.closing(_rg_lines(cmd, str(root))) as lines:
            # A line without an end is what one that was stopped had written of it: _rg_lines says next why it was.
            return [take(json.loads(line)["data"]) for line in lines if line.startswith(begins) and line.endswith(b"\n")]
    except (FileNotFoundError, SearchFailed):
        return None


def _rg_names(cmd, root):
    """The names of the files that [cmd], a ripgrep with FIRST_MATCH, finds something in, as it gives them; None when it
    can't say, or without a [cmd]."""
    return None if cmd is None else _rg_events(cmd, root, FILE_BEGINS, lambda data: os.fsdecode(_json_bytes(data["path"])))


def _rg_texts(cmd, root, longest=None):
    """(path, [text, ...]) of each place that [cmd], a ripgrep with --json, finds: the text of each match there, or with
    [longest] the line it is in, where that has no more bytes. None when it can't say."""

    def texts(data):
        line = b"" if longest is None else _json_bytes(data["lines"]).rstrip(b"\r\n")
        parts = [_json_bytes(match["match"]) for match in data["submatches"]] if longest is None else [line] if len(line) <= longest else []
        return os.path.join(root, os.fsdecode(_json_bytes(data["path"]))), [part.decode("utf-8", "replace") for part in parts]

    return _rg_events(cmd, root, MATCH_BEGINS, texts)


def _rg_candidates(root, needles, case_sensitive):
    """The files under [root] ripgrep finds holding any of [needles], or None when it can't say. Under
    PRoot one ripgrep, which reads files on several threads, took 250 ms on this app's repository where
    listing the files and reading each in Python took 590 ms."""
    names = _rg_names(_rg_files_cmd(root, needles, case_sensitive, FIRST_MATCH), root)
    return names if names is None else sorted({root / name for name in names})


def _defining_line_pattern(name):
    """A ripgrep pattern for a line _may_define_line may keep for [name]: a defining word, then the name."""
    words = sorted({word for language in _SYMBOL_GATES for word in _SYMBOL_WORDS[language]})
    # The name's own edges count $ as part of a name, as the gate does: \b would miss $foo and foo$.
    return r"\b(?:" + "|".join(words) + r")\b[^\n]*[^\w$\n]" + re.escape(name) + r"(?:[^\w$]|$)"


def _any_case(ch):
    """[ch] as a glob that matches it in either case."""
    return f"[{ch.lower()}{ch.upper()}]" if ch.lower() != ch.upper() else ch


def _type_flags(extensions):
    """ripgrep's flags that make "andcode" the type of the files with [extensions]."""
    # A file type, not --glob: a glob is a whitelist that ripgrep applies over .gitignore and its hidden-file
    # rule, so ignored sources (gen.js, *.min.js) came back that list_files leaves out.
    # Its globs tell case apart, so each letter matches both (`.Js` as list_files takes it).
    return [arg for ext in sorted(extensions) for arg in ("--type-add", "andcode:*" + "".join(_any_case(ch) for ch in ext))]


def _rg_sources(root, needles, fixed, extensions, outside_git):
    """The files under [root] that end in one of [extensions] and match one of [needles]; None where ripgrep fails."""
    if not extensions:
        return set()
    names = _rg_names(_rg_files_cmd(root, needles, True, [*FIRST_MATCH, *_type_flags(extensions), "--type", "andcode"], fixed=fixed), root)
    if names is None:
        return None
    wanted = set(extensions)
    hits = set()
    for entry in names:
        # Files named on the command line (tracked ones a .gitignore matches) are searched whatever the type.
        if Path(entry).suffix.lower() not in wanted:
            continue
        # Outside git a type lets hidden files through as well, which list_files' own walk does not list.
        if outside_git and any(part.startswith(".") and part not in SOURCE_DOT_DIRS for part in Path(entry).parts):
            continue
        hits.add(root / entry)
    return hits


def _rg_split_candidates(root, name):
    """_defining_candidates' answer from one read of each file, or None without ripgrep.

    Files of a language with defining words (see _SYMBOL_WORDS) are searched for a line that can define
    [name]; the other source files for [name] at all. The two searches cover different files and run side
    by side. Searching every file for the name first and then the files it found for a defining line read
    each such file twice: 15 s of the 23 s files_find_symbol took for Disposable in vscode.
    """
    rg = _rg()
    if rg is None or not root.is_dir() or not name:
        return None
    gated = sorted(ext for ext, language in SOURCE_EXTENSIONS.items() if language in _SYMBOL_GATES)
    others = sorted(ext for ext, language in SOURCE_EXTENSIONS.items() if language not in _SYMBOL_GATES)
    found = {}
    dot = _git_dot(root)
    outside_git = dot is None
    if not outside_git:
        _tracked_ignored(root, dot)  # both searches need it, and git looks at every file for it

    def search(key, *asked):
        found[key] = _rg_sources(root, *asked, outside_git)

    workers = [
        threading.Thread(target=search, args=("defining", [_defining_line_pattern(name)], False, gated), daemon=True),
        threading.Thread(target=search, args=("mentioning", [name], True, others), daemon=True),
    ]
    for worker in workers:
        worker.start()
    for worker in workers:
        worker.join()
    if found.get("defining") is None or found.get("mentioning") is None:
        return None
    return sorted(found["defining"] | found["mentioning"])


def _rg_defining_files(root, name, files):
    """Of [files], those with a line that can hold a definition of [name], as _may_define_line sees one, from
    ripgrep alone and with no line of text coming back; None without ripgrep.

    What ripgrep finds is a superset of what the gate keeps (its word edge is not quite the gate's), so the
    files are parsed as before, which decides. Asked for the lines instead, it handed back a whole minified
    line for every match on it.
    """
    rg = _rg()
    if rg is None or not root.is_dir() or not name or not files:
        return None
    names = _rg_names(_rg_files_cmd(root, [_defining_line_pattern(name)], True, FIRST_MATCH, fixed=False, files=files), root)
    return names if names is None else {root / entry for entry in names}


def _defining_candidates(root, name):
    """Source files under [root] that may define [name]: those mentioning it, less those none of whose lines
    can hold a definition (see _may_define). With ripgrep a second search names the files that have such a
    line, where a popular name used to cost two more reads of every file that mentions it; without it each
    file is read."""
    split = _rg_split_candidates(root, name)
    if split is not None:
        return split
    mentioning = _rg_candidates(root, [name], True)
    gated = [path for path in mentioning or [] if SOURCE_EXTENSIONS.get(path.suffix.lower()) in _SYMBOL_GATES]
    defining = _rg_defining_files(root, name, gated) if mentioning is not None else None
    if mentioning is None or (gated and defining is None):
        return [path for path in files_mentioning(root, [name], True)[name] if _may_define_file(path, name)]
    kept = []
    for path in mentioning:
        language = SOURCE_EXTENSIONS.get(path.suffix.lower())
        if language is not None and (language not in _SYMBOL_GATES or path in (defining or ())):
            kept.append(path)
    return kept


def files_mentioning(root, needles, case_sensitive=True):
    """{needle: [source files under [root] that hold it]}, each file read once whatever the number of
    needles. Ripgrep narrows the files first when it is there; the check itself stays the plain one below,
    which one needle does not need: ripgrep has already made it."""
    root = Path(root)
    needles = [needle for needle in dict.fromkeys(needles) if needle]
    found = {needle: [] for needle in needles}
    if not needles:
        return found
    searched = _rg_candidates(root, needles, case_sensitive)
    candidates = searched if searched is not None else list_files(root)
    if len(needles) == 1 and searched is not None:
        found[needles[0]] = [path for path in candidates if path.suffix.lower() in SOURCE_EXTENSIONS]
        return found
    keys = [(needle, needle.encode() if case_sensitive else needle.lower().encode()) for needle in needles]
    for path in candidates:
        if path.suffix.lower() not in SOURCE_EXTENSIONS:
            continue
        data = _read_bytes(path, MAX_PARSE_BYTES)
        if data is None:
            continue
        if not case_sensitive:
            data = data.lower()
        for needle, key in keys:
            if key in data:
                found[needle].append(path)
    return found


def _mentions(path, needle, case_sensitive=True):
    """Whether the file holds [needle] at all: a plain search for an exact name, one that ignores case otherwise."""
    data = _read_bytes(path, MAX_PARSE_BYTES)
    if data is None:
        return False
    if case_sensitive:
        return needle.encode() in data
    return needle.lower().encode() in data.lower()


def _rg():
    return _which("rg")


# Characters shown of a line, around its match.
SEARCH_WIDTH = 300
# How ripgrep's JSON begins the line that says of a file that it has a match, and the lines for each match in it.
FILE_BEGINS, MATCH_BEGINS = b'{"type":"begin"', b'{"type":"match"'


def _json_bytes(part):
    """A path or a line of ripgrep's JSON, which gives what is not UTF-8 in base64."""
    text = part.get("text")
    return base64.b64decode(part.get("bytes") or "") if text is None else text.encode("utf-8", "replace")


def _around(text, start, limit):
    """[text] within [limit] characters, cut so that what begins at the character [start] is in it."""
    if len(text) <= limit or start < limit * 2 // 3:
        return _shorten(text, limit)
    first = min(start - limit // 3, len(text) - limit + 1)
    return "…" + _shorten(text[first:], limit - 1)


def _rg_row(line, width=None):
    """(path, line number, text, is_context) of one [line] of ripgrep's JSON, the text within [width] characters around
    the match when a width is given; None for a line that says something else."""
    try:
        event = json.loads(line)
    except ValueError:
        return None
    kind = event.get("type")
    if kind not in ("match", "context"):
        return None
    data = event["data"]
    raw = _json_bytes(data["lines"])
    text = raw.decode("utf-8", "replace").rstrip("\n")
    if width is not None and len(text) > width:
        found = data.get("submatches") or [{"start": 0}]
        text = _around(text, len(raw[: found[0]["start"]].decode("utf-8", "replace")), width)  # ripgrep counts bytes
    return _json_bytes(data["path"]).decode("utf-8", "replace"), data.get("line_number") or 0, text, kind == "context"


def _rg_lines(cmd, cwd, given=subprocess.DEVNULL):
    """
    The lines that [cmd], a ripgrep with --json, writes, as it writes them: for a pattern that matches most lines they
    are many times the size of the files. Closed before the end, it stops ripgrep. [given] is its input.
    """
    late = threading.Event()

    def stop():
        try:
            os.killpg(proc.pid, signal.SIGKILL)  # a wrapper's own programs too: they hold the pipe open
        except (ProcessLookupError, PermissionError):
            proc.kill()

    def expire():
        late.set()
        stop()

    with tempfile.TemporaryFile() as errors:
        # A group of its own is not killed with the server's, so it is told to go when the server does.
        own = {"start_new_session": True, "preexec_fn": _die_with_parent}
        with subprocess.Popen(cmd, cwd=cwd, stdin=given, stdout=subprocess.PIPE, stderr=errors, **own) as proc:
            timer = threading.Timer(COMMAND_TIMEOUT_S, expire)
            timer.daemon = True
            timer.start()
            code = None
            try:
                yield from proc.stdout
                code = proc.wait()
            finally:
                timer.cancel()
                if code is None:
                    stop()
        name = Path(cmd[0]).name if given is subprocess.DEVNULL else "the search, without ripgrep,"
        if late.is_set():
            raise ToolError(f"{name} took longer than {COMMAND_TIMEOUT_S} s; narrow the path or pattern")
        if code not in (0, 1):
            errors.seek(0)
            raise SearchFailed(errors.read().decode("utf-8", "replace").strip() or f"{name} exited with {code}")


def _rg_matches(cmd, cwd):
    """The rows (see _rg_row) of [cmd], a ripgrep with --json."""
    with contextlib.closing(_rg_lines(cmd, cwd)) as lines:
        return [row for row in map(_rg_row, lines) if row is not None and not _is_marker(row[0])]


# Files that hold tests, by their path in the project, and files that a tool wrote or that come from elsewhere.
TEST_PATH = re.compile(
    r"(^|/)(tests?|__tests__|spec|specs|androidTest|testFixtures|testDebug|testRelease)/"
    r"|(^|/)test_[^/]*\.py$|_test\.(py|go)$|(Test|Tests|Spec|IT)\.(kt|kts|java|scala|swift|cs)$"
    r"|\.(test|spec)\.[cm]?[jt]sx?$"
)
# Source sets of tests by their folder: src/androidTest/, src/commonTest/, src/testFixtures/. For the order of results
# alone: a folder of the product's own code can be called so too, and tools that look for its callers must not stop there.
TEST_SET_PATH = re.compile(r"(^|/)src/(test[A-Z]\w*|\w+Test)/")
MADE_PATH = re.compile(
    r"(^|/)(node_modules|vendor|third_party|generated|dist|build|target)/|\.min\.(js|css)$|\.(lock|lockb|map|snap|svg)$"
    r"|\.pb\.go$|_pb2(_grpc)?\.pyi?$|\.g\.dart$|(^|/)(package-lock\.json|npm-shrinkwrap\.json|pnpm-lock\.yaml|go\.sum)$"
)
# Matches shown of each file, at the least, where a reply has no room for all.
FILE_SHARE = 5
RANKED = "source code first"


def _rank(path, base, word=None):
    """How soon the results in the file [path], under the folder [base], are shown where a reply has no room for all: a
    file named after the [word] that is searched for, then source code, then tests, then other files (documents, data),
    then what a tool wrote or what comes from elsewhere, whatever its name."""
    inside = path[len(base) :] if path.startswith(base) else path
    if MADE_PATH.search(inside):
        return 3
    if word is not None and word in os.path.basename(inside).lower():
        return -1
    if os.path.splitext(inside)[1].lower() not in SOURCE_EXTENSIONS:
        return 2
    return 1 if TEST_PATH.search(inside) or TEST_SET_PATH.search(inside) else 0


def _row_size(row, above):
    """The characters a reply takes for [row] of a file, below its rows [above] (see _row_lines)."""
    gap = len("  --\n") if above and row[1] > above[-1][1] + 1 else 0
    return gap + len(f"  {row[1]}: \n") + min(len(row[2]), SEARCH_WIDTH)


class _FirstRows:
    """
    What a content search keeps of the matches, which come file by file in no order of theirs: how many each file has,
    and rows, as many as a reply can show ([wanted](matches, characters)). When that is not all, the files are taken by
    [_rank] and then by path, and each gives its first matches: as many as leave room for every file, FILE_SHARE at
    the least, so one file full of matches does not hide the others.
    """

    def __init__(self, wanted, base, pattern=""):
        self.wanted = wanted
        self.base = str(base)
        self.word = pattern.lower() if re.fullmatch(r"\w{3,}", pattern) else None
        self.counts = {}
        self.files = {}  # path -> [the rows of its first match, with the context before it, of its second, ...]
        self.order = []  # (rank, path) of these files, sorted
        self.share = None  # matches shown of each file; None while all are
        self.sizes = []  # for each place in a file, {path: the characters of its match there}
        self.held = [0, 0]  # the matches and the characters of them all
        self.last = None  # the (rank, path) after which no file is shown, once a reply is full

    def rank(self, path):
        return _rank(path, self.base, self.word)

    def room(self, path):
        """How many matches of the file [path] a reply may show, sys.maxsize for all."""
        if not self.wanted(0, 0) or self.last is not None and (self.rank(path), path) > self.last:
            return 0
        return self.share or sys.maxsize

    def add(self, path, matches, rows):
        """Counts the [matches] of the file [path] and keeps those of its first [rows] that a reply can show. A marker of
        the index (_is_marker) is no file of the project's."""
        if not matches or _is_marker(path):
            return
        self.counts[path] = self.counts.get(path, 0) + matches
        if not rows:
            return
        groups = self._drop(path) if path in self.files else []  # two names that are not UTF-8 may read alike
        starts = [index for index, row in enumerate(rows) if not row[3]]
        groups += [rows[start:end] for start, end in zip([0, *starts[1:]], [*starts[1:], len(rows)])]
        self.files[path] = groups if self.share is None else groups[: self.share]
        bisect.insort(self.order, (self.rank(path), path))
        above = []
        for place, group in enumerate(self.files[path]):
            if place == len(self.sizes):
                self.sizes.append({})
            size = 0 if place else max(len(path) - len(self.base), 1)  # its name stands above its lines
            for row in group:
                size += _row_size(row, above)
                above = [row]
            self.sizes[place][path] = size
            self.held = [self.held[0] + 1, self.held[1] + size]
        self._fit()

    def _drop(self, path):
        groups = self.files.pop(path)
        self.order.remove((self.rank(path), path))
        self.held = [self.held[0] - len(groups), self.held[1] - self._size(path, groups)]
        for place in range(len(groups)):
            del self.sizes[place][path]
        return groups

    def _size(self, path, groups):
        """The characters of the [groups] kept of the file [path]."""
        return sum(self.sizes[place][path] for place in range(len(groups)))

    def _fit(self):
        """Lets go of what a reply has no room for: each file's last matches, then whole files."""
        while not self.wanted(*self.held) and len(self.sizes) > FILE_SHARE:
            sizes = self.sizes.pop()
            self.held = [self.held[0] - len(sizes), self.held[1] - sum(sizes.values())]
            self.share = len(self.sizes)
            for path in sizes:
                del self.files[path][self.share :]
        while self.files and not self.wanted(*self.held):
            self.share = self.share or FILE_SHARE
            self.last = self.order[-1]
            groups = self.files[self.last[1]]
            if self.wanted(self.held[0] - len(groups), self.held[1] - self._size(self.last[1], groups)):
                break  # the part of it that fits is shown
            self._drop(self.last[1])

    def paths(self, most):
        """The files with a match, by path; where they are more than [most], the first so many by rank."""
        if len(self.counts) <= most:
            return sorted(self.counts)
        return sorted(self.counts, key=lambda path: (self.rank(path), path))[:most]

    def shown(self):
        """[(path, its rows)] of the files whose rows are kept, in the order they are shown in."""
        paths = sorted(self.files) if self.share is None else [path for _, path in self.order]
        return [(path, [row for group in self.files[path] for row in group]) for path in paths]

    def head(self, shown):
        """A reply's first line where it shows [shown] of the matches."""
        total = sum(self.counts.values())
        cut = f", first {shown} shown{self.how() if shown else ''}" if shown < total else ""
        return f"{total} match(es) in {len(self.counts)} file(s){cut}"

    def how(self):
        """What the reply says of how these rows were chosen, once they are not all."""
        if self.share is None or len(self.counts) == 1:
            return ""
        cut = any(self.counts[path] > self.share for path in self.files)
        return f" ({f'at most {self.share} a file, ' if cut else ''}{RANKED})"


def _rg_first(cmd, cwd, kept, given=subprocess.DEVNULL):
    """Has [kept], a _FirstRows, take the matches of [cmd], a ripgrep with --json: of a file whose rows no reply shows,
    and past those it does, the lines are counted without being read. [given] is its input."""
    path, begun, matches, size, rows, room = None, False, 0, 0, [], sys.maxsize
    with contextlib.closing(_rg_lines(cmd, cwd, given)) as lines:
        for line in lines:
            if begun and not room and not line.startswith(FILE_BEGINS):
                matches += line.startswith(MATCH_BEGINS)
                continue
            begins = line.startswith(FILE_BEGINS)
            row = None if begins else _rg_row(line, SEARCH_WIDTH)
            if row is None and not begins:
                continue
            name = _json_bytes(json.loads(line)["data"]["path"]).decode("utf-8", "replace") if begins else row[0]
            if begins or name != path:
                kept.add(path, matches, rows)
                path, begun, matches, size, rows, room = name, begins, 0, 0, [], kept.room(name)
            if row is not None:
                matches += not row[3]
                if room:
                    size += _row_size(row, rows)
                    rows.append(row)
                    room = room if kept.wanted(matches, size) and matches <= room else 0
    kept.add(path, matches, rows)
    return kept


# ----------------------------------------------------------------------------- search backend

TGREP_CACHE_ENV = "ANDCODE_TGREP_CACHE"
TGREP_DISABLE_ENV = "ANDCODE_FILES_NO_TGREP"
TGREP_MIN_FILES_ENV = "ANDCODE_TGREP_MIN_FILES"
TGREP_STATUS_TIMEOUT_S = 0.3
TGREP_SYNC_ENV = "ANDCODE_TGREP_SYNC_MS"
# The watcher-to-index lag measured on a 17,000-file project was 25-40 ms; a busy phone can be slower.
TGREP_SYNC_DEFAULT_MS = 1500
TGREP_SYNC_POLL_S = 0.01
SYNC_MARKER = ".andcode-index-sync"
# Below this many files ripgrep takes about 0.2 s inside the sandbox, close to the index, and is never behind
# an edit; on a 17,000-file project it takes 2.2 s against 0.06 s for the index. Re-reading the files git
# reports as changed on every indexed search was tried too: it costs as much as ripgrep itself.
INDEX_MIN_FILES = 5000
FRESH_HINT = "Searched the index without waiting for recent edits (fresh: false)."
# The wait a change needs grows with the burst it is part of: about a second for 300 files. A search made
# right after a checkout or a formatter run can outrun the wait, so a project is left alone for a minute.
TGREP_UNSYNCABLE_S = 60.0
# Projects whose index did not catch up with a marker file, and when each is tried again (time.monotonic()):
# until then their searches read the files without waiting.
_UNSYNCABLE = {}
# Where the last content search looked: "index", "ripgrep", "tgrep" (reading files) or "" (plain Python).
_LAST_SEARCH = ""
_TGREP_CHILDREN = []
_TGREP_START_LOCK = threading.Lock()
# At most this many index servers per files server; an agent rarely works in more projects at once.
TGREP_MAX_SERVERS = 2
_NEVER_INDEXED = {Path("/"), Path.home()}
_TOPS = {}
_SIZES = {}


def _top(root):
    """(project top, is a git work tree) for [root]; cached, as each git call is slow inside the sandbox."""
    key = str(root)
    if key not in _TOPS:
        git_root = _git_root(root)
        _TOPS[key] = (git_root, True) if git_root is not None else (root if root.is_dir() else root.parent, False)
    return _TOPS[key]


def _index_min_files():
    try:
        return int(os.environ.get(TGREP_MIN_FILES_ENV, INDEX_MIN_FILES))
    except ValueError:
        return INDEX_MIN_FILES


def _big_enough(top, is_git, minimum):
    """Whether [top] has at least [minimum] searchable files; counted once per project."""
    key = (str(top), minimum)
    if key not in _SIZES:
        count = None
        if is_git:
            result = _run(["git", "-C", str(top), "ls-files", "-z", "-co", "--exclude-standard"])
            if result is not None and result[0] == 0:
                count = result[1].count("\0")
        if count is None:
            count = 0
            for _, dirs, names in os.walk(top):
                dirs[:] = [d for d in dirs if d not in SKIP_DIRS and not d.startswith(".")]
                count += len(names)
                if count >= minimum:
                    break
        _SIZES[key] = count >= minimum
    return _SIZES[key]


def _tgrep_state(top, flags):
    configured = os.environ.get(TGREP_CACHE_ENV)
    cache = Path(configured) if configured else Path.home() / ".cache" / "andcode" / "tgrep"
    identity = json.dumps([str(top), flags]).encode()
    return cache / hashlib.sha256(identity).hexdigest()[:24]


def _tgrep_status(index):
    """The running index server's status, or None when there is none to trust."""
    try:
        info = json.loads((index / "serve.json").read_text())
        pid, port = info.get("pid"), info.get("port")
        if type(pid) is not int or type(port) is not int or pid <= 0:
            return None
        # A stale record can outlive its server while another process reuses the port.
        os.kill(pid, 0)
        with socket.create_connection(("127.0.0.1", port), timeout=TGREP_STATUS_TIMEOUT_S) as sock:
            sock.sendall(b'{"jsonrpc":"2.0","id":1,"method":"status"}\n')
            with sock.makefile("rb") as stream:
                reply = json.loads(stream.readline(65536))
        result = reply.get("result") if isinstance(reply, dict) and reply.get("id") == 1 else None
        if not isinstance(result, dict) or type(result.get("num_files")) is not int:
            return None
        return result
    except (OSError, ValueError, AttributeError):
        return None


def _load_libc():
    """The C library, for prctl; None where ctypes cannot load it."""
    try:
        import ctypes

        return ctypes.CDLL(None)
    except Exception:  # noqa: BLE001 - no prctl here; the atexit hook still stops the index servers
        return None


# Looked up here, before any worker thread starts: a child forked while another thread holds the loader's
# lock would hang if it had to import, dlopen or look a symbol up before exec.
_PRCTL = getattr(_load_libc(), "prctl", None)


def _die_with_parent():
    # Runs in the child before exec: ask the kernel to stop the index server if the thread that started it
    # dies without cleaning up, so it never outlives the agent (PR_SET_PDEATHSIG = 1). Worker threads live
    # as long as the server, so that is when this process exits. Only a plain call here.
    if _PRCTL is not None:
        try:
            _PRCTL(1, signal.SIGTERM)
        except Exception:  # noqa: BLE001, S110 - best effort; the atexit hook still stops it
            pass


def _tgrep_start(binary, top, state, index, flags):
    """Starts an index server for [top] unless one is already starting; never waits for it."""
    state.mkdir(parents=True, exist_ok=True)
    with (state / "start.lock").open("a") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            return
        if _tgrep_status(index) is not None:
            return
        # The server inherits the lock for its whole life, so other sessions never start a second one.
        with (state / "serve.log").open("ab") as log:
            child = subprocess.Popen(
                [binary, "serve", str(top), "--index-path", str(index), *flags],
                cwd=str(top),
                stdin=subprocess.DEVNULL,
                stdout=log,
                stderr=log,
                pass_fds=(lock.fileno(),),
                preexec_fn=_die_with_parent,
            )
        _TGREP_CHILDREN.append(child)


def _stop_tgrep_servers():
    for child in _TGREP_CHILDREN:
        if child.poll() is None:
            child.terminate()
    for child in _TGREP_CHILDREN:
        try:
            child.wait(timeout=3)
        except subprocess.TimeoutExpired:
            child.kill()
    _TGREP_CHILDREN.clear()


atexit.register(_stop_tgrep_servers)


def _tgrep_ready(root):
    """(tgrep, index, flags, project top, status) when an index server is ready for [root]'s project; else None.

    Starts the server on the first call for a big enough project, so that call (and any made while the
    index is still building) goes to ripgrep instead.
    """
    binary = _which("tgrep")
    if not binary or os.environ.get(TGREP_DISABLE_ENV):
        return None
    top, is_git = _top(root)
    # Only a git work tree gets an index: a server per searched folder (/, home, a mount) would keep
    # hundreds of megabytes of memory and storage until the agent ends, so other paths use ripgrep.
    if not is_git or top in _NEVER_INDEXED or not _big_enough(top, is_git, _index_min_files()):
        return None
    flags = []
    state = _tgrep_state(top, flags)
    index = state / "index"
    status = _tgrep_status(index)
    if status is None:
        with _TGREP_START_LOCK:  # calls run on several threads: count and start as one step
            if sum(child.poll() is None for child in _TGREP_CHILDREN) >= TGREP_MAX_SERVERS:
                return None
            try:
                _tgrep_start(binary, top, state, index, flags)
            except OSError:
                pass
        return None
    if status.get("indexing") or status.get("index_build_error") or status.get("publication_recovery_required"):
        return None
    return binary, index, flags, top, status


def _tgrep_rpc(index, method, params, timeout):
    """One JSON-RPC call to the running index server; its result, or None on any failure."""
    try:
        info = json.loads((index / "serve.json").read_text())
        with socket.create_connection(("127.0.0.1", int(info["port"])), timeout=timeout) as sock:
            sock.sendall(json.dumps({"jsonrpc": "2.0", "id": 1, "method": method, "params": params}).encode() + b"\n")
            with sock.makefile("rb") as stream:
                reply = json.loads(stream.readline(1 << 20))
        result = reply.get("result") if isinstance(reply, dict) and reply.get("id") == 1 else None
        return result if isinstance(result, dict) else None
    except (OSError, ValueError, KeyError, TypeError, AttributeError):
        return None


def _sync_ms():
    try:
        return max(0, int(os.environ.get(TGREP_SYNC_ENV, TGREP_SYNC_DEFAULT_MS)))
    except ValueError:
        return TGREP_SYNC_DEFAULT_MS


def _index_caught_up(index, top, status):
    """Whether the index has every edit made before now: True once a marker written now shows up in it.

    The watcher reports changes in order, so a file written after the edits is indexed after them. Only a
    server that says it is watching natively is trusted this way; a polling one can be seconds behind, and
    so can one whose status does not say. The marker is a hidden file at the project's top that lives a
    few tens of milliseconds and is always removed. A project where it did not show is left alone for
    TGREP_UNSYNCABLE_S, then tried again: a burst of changes can outrun the wait, and the index catches
    up moments later.
    """
    key = str(top)
    budget = _sync_ms()
    if budget == 0:
        return False
    until = _UNSYNCABLE.get(key)
    if until is not None:
        if time.monotonic() < until:
            return False
        _UNSYNCABLE.pop(key, None)  # pop: another worker thread may have dropped it already
    if not status.get("watcher_active") or status.get("watch_mode_active") != "native":
        return False
    token = "andcode-sync-" + secrets.token_hex(12)
    name = f"{SYNC_MARKER}-{os.getpid()}-{secrets.token_hex(4)}"
    marker = Path(top) / name
    query = {"pattern": token, "fixed_string": True, "files_only": True, "hidden": True, "glob": ["/" + name]}
    try:
        fd = os.open(marker, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o644)
    except OSError:
        _UNSYNCABLE[key] = time.monotonic() + TGREP_UNSYNCABLE_S  # not writable: there is no way to tell
        return False
    try:
        with os.fdopen(fd, "w") as handle:
            handle.write(token + "\n")
        deadline = time.monotonic() + budget / 1000
        while True:
            result = _tgrep_rpc(index, "search", query, TGREP_STATUS_TIMEOUT_S)
            if not isinstance(result, dict):  # no answer, or not an object's
                return False
            if result.get("matches"):
                return True
            if time.monotonic() >= deadline:
                # The marker did not show in time: ignored by the project's .gitignore, a watcher that
                # misses changes, or a burst still being indexed. Read the files for now.
                _UNSYNCABLE[key] = time.monotonic() + TGREP_UNSYNCABLE_S
                return False
            time.sleep(TGREP_SYNC_POLL_S)
    finally:
        try:
            marker.unlink()
        except OSError:
            pass


def _fresh(args):
    """True: read the files; False: the index as it is; None (not given): the index once it has caught up."""
    value = args.get("fresh")
    return value if isinstance(value, bool) else None


def _is_marker(path):
    """Whether [path] is one of the files _index_caught_up writes: for an instant after one was removed, the index can
    still hold it."""
    return os.path.basename(path).startswith(SYNC_MARKER)


def _grep(root, base, cmd_flags, pattern, fresh, read=_rg_matches):
    """Matches for [pattern] under [root], as [read](command, folder) makes them of ripgrep's JSON
    ([(path, line, text, is_context)]), and a note for the reply.

    Tries tgrep's index (unless [fresh] is True; when it is None, only once the index has caught up with
    every edit), then ripgrep, then tgrep reading files directly. Returns (None, "") when none of them is
    installed, for the caller's plain-Python fallback.
    """
    global _LAST_SEARCH
    if fresh is not True:
        ready = _tgrep_ready(root)
        if ready is not None:
            binary, index, flags, top, status = ready
            if fresh is False or _index_caught_up(index, top, status):
                cmd = [binary, "--index-path", str(index), *flags, "--color", "never", "--json", *cmd_flags]
                with contextlib.suppress(ToolError, FileNotFoundError):  # let ripgrep run it and report any error in the pattern
                    matches = read(cmd + ["-e", pattern, "--", str(root)], str(base))
                    _LAST_SEARCH = "index"
                    return matches, (FRESH_HINT if fresh is False else "")
    rg, tgrep = _rg(), _which("tgrep")
    _LAST_SEARCH = "ripgrep" if rg else "tgrep" if tgrep else ""
    if not _LAST_SEARCH:
        return None, ""
    try:
        own = _gitignore_flags(root) if rg else []
        return read([*([rg] if rg else [tgrep, "--no-index"]), "--json", *own, *cmd_flags, "-e", pattern, "--", str(root)], str(base)), ""
    except FileNotFoundError:  # it cannot be started
        return None, ""


def _own_folders(root):
    """The folders whose .gitignore is [root]'s own where no .git says what the project is: it, and those above it up to
    the current one. One further above belongs to something else, and may ignore all."""
    cwd = Path.cwd()
    return [folder for folder in (root, *root.parents) if folder in (root, cwd) or cwd in folder.parents]


def _own_gitignore(root):
    """Whether [root] is in a project that has a .gitignore and no .git yet, or not any more: ripgrep reads it only when
    told to."""
    return not _in_git_tree(root) and any((folder / ".gitignore").is_file() for folder in _own_folders(root))


def _gitignore_flags(root):
    """What tells ripgrep to read the .gitignore files of [root]'s own (_own_gitignore), and no others."""
    if not _own_gitignore(root):
        return []
    own = _own_folders(root)
    others = [folder for folder in root.parents if folder not in own]
    if not any((folder / ".gitignore").is_file() for folder in others):
        return ["--no-require-git", "--no-ignore-global"]
    if any((folder / name).is_file() for folder in root.parents for name in (".ignore", ".rgignore")):
        return []  # it reads all that is above or nothing, and these it has always read
    return ["--no-require-git", "--no-ignore-global", "--no-ignore-parent"]


def _python_grep(root, regex):
    """The rows _grep gives, without any program: every line of the files under [root] in which [regex] finds something."""
    matches = []
    for path in list_files(root):
        lines = (_read_text(path) or "").split("\n")  # as ripgrep counts them: a form feed or U+2028 ends none
        matches += [(str(path), number, line, False) for number, line in enumerate(lines, start=1) if regex.search(line)]
    return matches


DEFINITION_WORDS = r"(?:class|interface|object|fun|def|function|func|fn|struct|enum|trait|type|typealias|protocol|module|record|val|var|const|let)"


# Definitions of one name asked about at once; each is one language-server request.
MAX_LSP_DEFINITIONS = 4
# Time for language servers in one files_find_references or files_find_symbol call, under the agents' 120 s
# MCP timeout with room for the text search that answers when it runs out.
LSP_CALL_BUDGET_S = 80


OFF_NOTE = "Language servers are off in AndCode's settings, so these are name matches, comments and strings included."
# Where the guest's syntax tree read some of the files that mention the name (andcode-files-graph.py,
# reference_labels): what is listed depends on text. Said after why no language server answered, be it that they
# are off or that none was asked for this name.
TREE_LISTING = (
    "only the uses that reach the definition are listed, each with the definition using it, "
    "and the other lines that mention the name are counted at the end"
)
TREE_LISTING_TEXT = "every line that mentions the name is listed, each use with the definition it reaches and the definition using it"

# Families asked at a text match when the symbol index has no definition, at most this many per call.
MAX_LSP_FALLBACKS = 3


def _fallback_positions(name, base, wanted, line, matches, given=None):
    """
    (path, line) to ask at when the symbol index holds no definition of [name].

    A references request is answered from any use of a name, so a text match will do: the one that
    reads like a definition if there is one, else the first. Without `file`, one per language family
    among the matches, since each has its own server. [wanted] holds the files `file` ([given]) may
    name (see [_resolve_in]); when two of them fit, which one is meant is asked.
    """
    definition = re.compile(r"\b" + DEFINITION_WORDS + r"\s+(?:[\w.<>]+\.)?" + re.escape(name) + r"(?![\w$])")
    if wanted:
        if line is not None:
            if len(wanted) > 1:
                raise _two_files(given, wanted)
            return [(Path(wanted[0]), line, False)]
        found = []
        for path in wanted:
            here = [m for m in matches if str(Path(base, m[0]).resolve()) == path]
            look = [m for m in here if definition.search(m[2])] or here
            if look:
                found.append((path, (Path(base, look[0][0]).resolve(), look[0][1], definition.search(look[0][2]) is not None)))
        if len(found) > 1:
            raise _two_files(given, [path for path, _ in found])
        return [position for _, position in found]
    by_family = {}
    for path, number, text, _ in matches:
        spec = LSP.spec_for(path) if LSP is not None else None
        if spec:
            by_family.setdefault(spec["family"], []).append((path, number, text))
    positions = []
    for group in list(by_family.values())[:MAX_LSP_FALLBACKS]:
        look = [m for m in group if definition.search(m[2])] or group
        first = sorted(look, key=lambda m: (m[0], m[1]))[0]
        positions.append((Path(base, first[0]).resolve(), first[1], definition.search(first[2]) is not None))
    return positions


def _server_references(name, simple, qualifier, root, base, args, matches):
    """
    (reply, None) with the references a language server reports for [name] (its last part [simple],
    qualified by [qualifier] as in Report.render), or (None, a note) when language servers are off,
    none fits, or one fails: the caller lists text matches then.

    The server is asked at the definition the symbol index knows. Where the index has none (C and Lua
    files are not parsed for definitions, and a name can come from a library), it is asked at a text
    match instead: see [_fallback_positions].
    """
    if args.get("text") is True:
        return None, None
    if LSP is None or not LSP.enabled():
        return None, OFF_NOTE if LSP is not None else None
    wanted = [str(p) for p in _resolve_in(args.get("file"), base)] if args.get("file") else None
    line = args.get("line")
    if line is not None:
        try:
            line = int(line)
        except (TypeError, ValueError):
            raise ToolError(f"line must be a number, not {line!r}") from None
    paths = {_canonical(Path(base, m[0])) for m in matches}
    if wanted:
        paths.update(Path(p) for p in wanted)
    definitions = []
    # With file given, only its definitions are asked about: reading the symbols of every file that
    # mentions the name (thousands, for a popular one) cost seconds for nothing.
    for key, symbols in symbols_for(sorted(Path(p) for p in wanted) if wanted else sorted(paths)).items():
        if wanted and key not in wanted:
            continue
        for symbol in symbols:
            if symbol["name"] != simple:
                continue
            if qualifier and not any(chain[-len(qualifier) :] == qualifier for chain in _qualifier_chains(symbol["scope"], key, base, symbol.get("companion"))):
                continue
            if line is not None and not (symbol["line"] <= line <= (symbol["end"] or symbol["line"])):
                continue
            definitions.append((key, symbol))
    if wanted and len(wanted) > 1:
        # A relative file can name one file under the project and another under the current directory.
        holding = [p for p in wanted if any(d[0] == p for d in definitions)]
        if len(holding) > 1:
            raise _two_files(args.get("file"), holding)
    # (path, line, title, whether that line is the definition to mark)
    asks = []
    if definitions:
        definitions.sort(key=lambda d: (d[0], d[1]["line"]))
        if len(definitions) > MAX_LSP_DEFINITIONS:
            return None, (
                f"{name!r} has {len(definitions)} definitions; pass file (and line) to get one's references from the language server. "
                "These are text matches."
            )
        for key, symbol in definitions:
            scope = f"{symbol['scope']}." if symbol["scope"] else ""
            asks.append((key, symbol["line"], f"{symbol['kind']} {scope}{simple} defined at {_show(key)}:{symbol['line']}", True))
    else:
        if qualifier:
            # The qualifier names one definition: with none in the index, a match of the bare name is
            # another symbol's, whoever answers for it.
            return None, f"Language server not used: no definition of {name!r} found here to ask about. These are text matches."
        for key, number, is_definition in _fallback_positions(simple, base, wanted, line, matches, args.get("file")):
            asks.append((key, number, f"{name} at {_show(key)}:{number}", is_definition))
        if not asks:
            return None, f"Language server not used: no definition of {name!r} found here to ask about, so these are text matches."
    cache = {}
    found = set()
    sections = []
    servers = set()
    reasons = []
    budget = LSP.within(LSP_CALL_BUDGET_S)
    # Servers (language family and project root) still loading their project: one package of a monorepo
    # may be loading while another's server answers whole.
    loading = set()
    for key, number, title, is_definition in asks:
        spec = LSP.spec_for(key) or {}
        server_key = (spec.get("family"), str(LSP.workspace_root(key, base)) if spec else None)
        if server_key in loading:
            continue
        column = LSP.column_of(key, number, simple)
        if column is None:
            reasons.append(f"could not find {simple!r} on line {number} of {_show(key)}")
            continue
        try:
            with budget:
                refs, server = LSP.references_at(key, number, column, str(base), uses=sorted(str(p) for p in paths))
        except LSP.LspError as exc:
            reasons.append(str(exc))
            if isinstance(exc, (LSP.LspLoading, getattr(LSP, "LspUnloaded", LSP.LspLoading))):
                loading.add(server_key)  # still loading (or unloadable) for its next definition too; others may answer
            continue
        servers.add(server)
        # A server may name a file removed since it indexed; reading it would end the whole reply.
        inside = [r for r in refs if (Path(r[0]) == base or base in Path(r[0]).parents) and Path(r[0]).is_file()]
        found.update((os.path.normpath(str(r[0])), r[1]) for r in inside)
        # Paths as text, so a server's and the index's spellings of one file compare equal below.
        sections.append((title, inside, (os.path.normpath(str(key)), number) if is_definition else None))
    if not servers:
        why = "; ".join(reasons[:2]) or f"no definition of {name!r} found here to ask about"
        return None, f"Language server not used: {why}. These are text matches."
    max_results = _int(args, "max_results", 200, high=5000)
    total = sum(len(refs) for _, refs, _ in sections)
    out = [f"{total} reference(s) of {name!r} from {', '.join(sorted(servers))}" + (f", first {max_results} shown" if total > max_results else "")]
    shown = 0
    for title, refs, definition in sections:
        if len(sections) > 1:
            out.append(f"{title}: {len(refs)}")
        grouped = {}
        for path, number, _ in refs:
            grouped.setdefault(path, set()).add(number)
        for path in sorted(grouped):
            if shown >= max_results:
                break
            out.append(("  " if len(sections) > 1 else "") + _show(path))
            for number in sorted(grouped[path]):
                if shown >= max_results:
                    break
                mark = " [definition]" if definition and (os.path.normpath(str(path)), number) == definition else ""
                out.append(f"{'    ' if len(sections) > 1 else '  '}{number}:{mark} {_shorten(_line_of(Path(path), number, cache))}")
                shown += 1
    # The definition asked about is not "another line that mentions the name", whichever way a server counts
    # it; the symbol index and the text search may spell one path differently, so both are normalised.
    definitions = {definition for _, _, definition in sections if definition}
    others = {(os.path.normpath(str(_canonical(Path(base, m[0])))), m[1]) for m in matches} - found - definitions
    if others:
        out.append(
            f"{len(others)} other line(s) mention {name!r} as text (comments, strings, other symbols of that name); pass text: true to list them."
        )
    if reasons:
        out.append("Not from a language server: " + "; ".join(reasons[:2]) + ".")
    return "\n".join(out), None

# Every way of asking for uses, each with its rules; the complexity predates the syntax trees. skipcq: PY-R1000
def tool_find_references(args):
    name = str(args.get("name") or "").strip()
    if not name:
        raise ToolError("name is required")
    root = _resolve(args.get("path"))
    max_results = _int(args, "max_results", 200, high=5000)
    base = root if root.is_dir() else root.parent
    # Report.render is written report.render(1) where it is used: the last part is matched as a word, and
    # the symbol index says which definition each line is or calls.
    parts = name_parts(name, r"\.|::")
    if not parts:
        raise ToolError("name is required")
    simple, qualifier = parts[-1], parts[:-1]
    matches, note = _grep(root, base, ["-w", "-F"], simple, _fresh(args))
    if matches is None:
        matches = _python_grep(root, re.compile(r"(?<![\w$])" + re.escape(simple) + r"(?![\w$])"))
    matches = [m for m in matches if not m[3]]
    answer, server_note = _server_references(name, simple, qualifier, root, base.resolve(), args, matches)
    if answer is not None:
        return answer
    # With nothing that mentions the name, why no server was asked says nothing an agent can use. Said
    # on the second line, so a reader does not take text matches for what the compiler sees.
    server_note = server_note if matches else None
    if not matches:
        return f"No uses of {name!r} under {root}." + (f"\n{note}" if note else "")
    # None when there are too many files to parse for the answer: then nothing is said about the index.
    graph = MODULES.get("andcode_files_graph")
    # The file and line given pick one definition, as they do for a language server.
    wanted = {str(c) for c in _resolve_in(args.get("file"), base)} if args.get("file") else ()
    line = args.get("line")
    if line is not None:
        try:
            line = int(line)
        except (TypeError, ValueError):
            raise ToolError(f"line must be a number, not {line!r}") from None
    read = graph.reference_labels(simple, qualifier, base, matches, wanted, line) if graph else None
    known = read is None or read[1]
    labels, others, by_tree = (read[0], read[2], read[3]) if read else ({}, set(), 0)
    picked = bool(args.get("file")) or line is not None
    # Where a tree read the file, a line it found to be no use of the definition is left out and counted at the end;
    # text: true lists every line that mentions the name, as it does when a language server is on.
    text_only = args.get("text") is True
    files_all = len({m[0] for m in matches})
    if others and not text_only:
        matches = [m for m in matches if (m[0], m[1]) not in others]
    # Said once: a language server that was not asked for the same reason says it in its own note.
    if matches and not known and f"no definition of {name!r}" not in f"{note} {server_note}":
        missing = None
        if name != simple:
            missing = f"The symbol index has no definition of {name!r}; every use of {simple!r} is listed."
        elif picked:
            missing = f"The symbol index has no definition of {simple!r} in the file or on the line given; every use of it is listed."
        if missing:
            note = f"{note}\n{missing}" if note else missing
    grouped = {}
    for path, number, text, _ in matches:
        grouped.setdefault(path, []).append((number, text))
    asked = f" (asked as {name})" if name != simple else ""
    out = [
        f"{len(matches)} use(s) of {simple!r}{asked} in {len(grouped)} file(s)"
        + (f", first {max_results} shown" if len(matches) > max_results else "")
    ]
    if by_tree:
        langs = ", ".join(sorted(lang.capitalize() for lang in TREE_LANGUAGES))
        reading = (
            f"{langs} files were read from their syntax trees where the guest has them ({by_tree} of the {files_all} file(s) here): "
            f"{TREE_LISTING_TEXT if text_only else TREE_LISTING}."
        ) + (" The other files are name matches, comments and strings included." if by_tree < files_all else "")
        if LSP is None or not LSP.enabled():
            server_note = "Language servers are off in AndCode's settings. " + reading
        elif server_note:
            # The servers are on and were not asked about this name: why stays; where a tree read, these are no text matches.
            server_note = server_note.replace(", so these are text matches.", "").replace(" These are text matches.", "") + " " + reading
    if server_note:
        out.append(server_note)
    definition = re.compile(r"\b" + DEFINITION_WORDS + r"\s+(?:[\w.<>]+\.)?" + re.escape(simple) + r"\b")
    shown = 0
    for path in sorted(grouped):
        if shown >= max_results:
            break
        out.append(_show(Path(base, path)))
        here = labels.get(str(_canonical(Path(base, path))), {})
        for number, text in grouped[path]:
            if shown >= max_results:
                break
            # A label in brackets goes first; one that says what the line calls follows it.
            label = here.get(number) or ("[definition]" if definition.search(text) else "")
            front = f"{label} " if label.startswith("[") else ""
            after = f"  — {label}" if label and not label.startswith("[") else ""
            out.append(f"  {number}: {front}{_shorten(text.strip())}{after}")
            shown += 1
    if others and not text_only:
        out.append(f"{len(others)} other line(s) mention {simple!r} without reaching a listed definition (other symbols of that name, comments, strings and KDoc links); pass text: true to list them.")
    if note:
        out.append(note)
    return "\n".join(out)


def _search_flags(args):
    """The ripgrep flags of a files_search call, its context aside."""
    flags = ["-F"] if args.get("literal") is True else []
    if args.get("ignore_case") is True:
        flags.append("-i")
    elif args.get("ignore_case") is None:
        flags.append("-S")
    if args.get("multiline") is True:
        flags += ["-U", "--multiline-dotall"]
    if args.get("hidden") is True:
        flags.append("--hidden")
    file_type = str(args.get("file_type") or "").strip()
    if file_type:
        flags += ["-t", file_type]
    for g in _search_globs(args):
        flags += ["-g", g]
    return flags


def _search_globs(args):
    """The globs of a files_search call: with hidden files, git's own are left out unless one of them names their folder."""
    globs = _globs(args.get("glob"))
    names_git = any(re.search(r"(?:^|/)\.git(?:/|$)", glob) for glob in globs if not glob.startswith("!"))
    return [*globs, "!.git"] if args.get("hidden") is True and not names_git else globs


def _search(root, args, context, wanted):
    """
    (a _FirstRows with the matches of a files_search call, a note for the reply). [context] is its lines of context;
    [wanted](matches, characters) says whether a reply can show more than that.
    """
    base = root if root.is_dir() else root.parent
    pattern = str(args.get("pattern"))
    flags = _search_flags(args)
    around = ["-C", str(context)] if context else []

    def read(cmd, cwd):
        return _rg_first(cmd, cwd, _FirstRows(wanted, base, pattern))

    found, note = _grep(root, base, flags + around, pattern, _fresh(args), read)
    if found is not None:
        return found, note
    if GREP is None:
        raise ToolError("ripgrep is not installed")
    job = _python_job(args, context)
    skipped = set()
    paths, by_git = _searched_files(root, args, skipped)
    with tempfile.TemporaryFile() as given:
        given.write(b"\0".join([json.dumps(job).encode("ascii"), *map(os.fsencode, paths)]))
        given.seek(0)
        found = _rg_first([sys.executable, "-I", GREP.__file__], base, _FirstRows(wanted, base, pattern), given)
    return found, _without_ripgrep(skipped, () if root.is_file() else _unread(root, by_git))


def _unread(root, by_git):
    """The names of the files with lines like a .gitignore's that ripgrep would have read for [root], unless git did: one is
    in a folder up to the top of the git work tree, or in one of its own."""
    dot = _git_dot(root)
    above = _own_folders(root) if dot is None else [folder for folder in (root, *root.parents) if folder == dot.parent or dot.parent in folder.parents]
    return [name for name in (() if by_git else (".gitignore",)) + (".ignore", ".rgignore") if any((folder / name).is_file() for folder in above)]


def _without_ripgrep(skipped, unread):
    """What a search that had to do without ripgrep left out ([skipped], names of folders) or let in ([unread], names of
    files that would have hidden some), for its reply; "" for nothing."""
    said = [f"left out the folders {', '.join(sorted(skipped))}"] if skipped else []
    if unread:
        said.append(f"did not read {', '.join(unread)}")
    return f"ripgrep is not installed; the search without it {' and '.join(said)}." if said else ""


def _pattern_parts(pattern):
    """The regular expression [pattern] as its escapes, its sets of characters, each up to the first ``]`` that may end
    it, and its other characters."""
    return re.findall(r"\\.|\[\^?\]?(?:\\.|[^\]\\])*\]|.", pattern, re.DOTALL)


def _breaks_lines(pattern):
    """Whether the regular expression [pattern] asks for a line break itself; one of a set, ``[^\\n]``, asks for none."""
    return not {"\n", "\\n"}.isdisjoint(_pattern_parts(pattern))


def _names_a_class(pattern):
    """Whether a set of [pattern] holds a class by its name, ``[_[:alpha:]]``. One with a bracket of its own, ``[\\[:x:]``,
    does not, nor does one after a bracket, ``\\[[:,]``."""
    return any(re.search(r"^\[(?:\\.|[^\\])*\[:\^?[a-z]+:\]$", part, re.DOTALL) for part in _pattern_parts(pattern))


def _python_job(args, context):
    """The job for andcode-files-grep.py that a files_search call is, for [context] lines of context."""
    pattern = str(args.get("pattern"))
    literal, ignore_case, multiline = args.get("literal") is True, args.get("ignore_case"), args.get("multiline") is True
    if not literal:
        re.compile(pattern)  # an error in it is the reply, before anything else is said of it
        if _names_a_class(pattern):
            raise ToolError("classes like [[:alpha:]] need ripgrep, which is not installed here; write them out, e.g. [a-zA-Z]")
    if not multiline and ("\n" in pattern if literal else _breaks_lines(pattern)):
        raise ToolError("a pattern with a line break in it needs multiline: true")
    if ignore_case is None:  # as ripgrep's --smart-case; the letter of \\S is none of the text's
        letters = pattern if literal else re.sub(r"\\.", "", pattern)
        ignore_case = letters == letters.lower()
    flags = (re.IGNORECASE if ignore_case is True else 0) | (re.MULTILINE | re.DOTALL if multiline else 0)
    pattern = re.escape(pattern) if literal else pattern
    return {"pattern": pattern, "flags": int(flags), "multiline": multiline, "context": context, "max_bytes": MAX_PARSE_BYTES}


def _searched_files(root, args, skipped):
    """(the files a files_search call without ripgrep looks into, whether git listed them). [skipped] takes the names of
    the folders it left out."""
    kind = str(args.get("file_type") or "").strip()
    if kind and kind not in GREP.FILE_TYPES:
        raise ToolError(f"file_type {kind!r} needs ripgrep, which is not installed here; use glob, e.g. ['*.{kind}']")
    if root.is_file():
        return [root], False  # one that is named is searched whatever it is
    names = _git_files(root)
    hidden = args.get("hidden") is True
    try:
        chooser = GREP.Chooser(_search_globs(args), kind, hidden, () if hidden else _brought_back(root, names or ()))
    except ValueError as exc:
        raise ToolError(str(exc)) from exc
    if names is None:
        return sorted(_regular_files(root, chooser.takes, skipped)), False
    return _existing(root, [name for name in names if chooser.takes_file(name)]), True


def _brought_back(root, names):
    """The hidden files and folders among [names], files git lists below [root], and the folders on the way to them that
    the last line of a .gitignore to fit them brings back (``!.env.example``): ripgrep searches those. All of them where
    it hides [root] itself: git looks at no line for what is in there, and lists what was added to it all the same. All
    of them too where git doesn't say, so that none is left out without a word."""
    hidden = {name[: at.end()] for name in names for at in re.finditer(r"(?:^|(?<=/))\.[^/]*", name)}
    if not hidden:
        return ()
    itself = [] if (root / ".git").exists() else [str(root)]
    lines = _ignore_lines(root, itself + sorted(hidden))
    if lines is None:
        # It answers for none where one is behind a link, as the files of a folder are that a link has taken the place of.
        reached = [name for name in sorted(hidden) if not any((root / folder).is_symlink() for folder in Path(name).parents)]
        lines = _ignore_lines(root, itself + reached)
    if lines is None or not lines.get(str(root), "!").startswith("!"):
        return hidden
    return {name for name, line in lines.items() if line.startswith("!")}


def _ignore_lines(root, names):
    """{name: the last line of a .gitignore to fit it} for those of [names], paths below [root], that one fits; None where git
    fails to say."""
    cmd = ["git", "-C", str(root), "check-ignore", "-v", "-z", "--no-index", "--stdin"]
    asked = {name if name.startswith("/") else f"./{name}": name for name in names}  # ":!name" alone is a pattern to git
    result = _run(cmd, stdin="".join(f"{name}\0" for name in asked))
    if result is None or result[0] not in (0, 1):
        return None
    fields = result[1].split("\0")  # its file, the line's number, the line, the name
    return {asked.get(name, name): line for name, line in zip(fields[3::4], fields[2::4])}


def _keep(rows, kept):
    """[kept], a _FirstRows, once it has taken [rows], those of each file in order."""
    files = {}
    for row in rows:
        files.setdefault(row[0], []).append(row)
    for path, found in files.items():
        kept.add(path, sum(not row[3] for row in found), found)
    return kept


def _up_to(rows, count, context):
    """The first of a file's [rows]: up to its match number [count], with the up to [context] lines right after it."""
    end = [index for index, row in enumerate(rows) if not row[3]][count - 1] + 1
    after = 0
    # A match of several lines gives the number of its first; the line after its last is the first row of context then.
    while after < context and end < len(rows) and rows[end][3] and (not after or rows[end][1] == rows[end - 1][1] + 1):
        after, end = after + 1, end + 1
    return rows[:end]


def _row_lines(found, show, max_results, context):
    """(the lines of a reply with the rows that [found], a _FirstRows, has kept, how many matches they hold), up to
    [max_results] of them: each file's name, given by [show], above its lines, with how many matches it has where they
    are not all here, and a mark where lines between two of them are left out. [context] is the search's."""
    out, shown = [], 0
    for path, rows in found.shown():
        count = min(sum(not row[3] for row in rows), max_results - shown)
        if not count:
            break
        shown += count
        cut = count < found.counts[path]
        out.append(show(path) + (f" ({found.counts[path]} matches)" if cut else ""))
        last = None
        for _, number, text, is_context in _up_to(rows, count, context) if cut else rows:
            if last is not None and number > last + 1:
                out.append("  --")
            out.append(f"  {number}{'-' if is_context else ':'} {_shorten(text, SEARCH_WIDTH)}")
            last = number
    return out, shown


def _path_lines(found, show, limit, counted):
    """The first [limit] files that have a match, as [show] writes them, and where it is [counted] how many they have."""
    return [show(path) + (f": {found.counts[path]}" if counted else "") for path in found.paths(limit)]


def tool_search(args):
    if not args.get("pattern"):
        raise ToolError("pattern is required")
    root = _resolve(args.get("path"))
    base = root if root.is_dir() else root.parent
    context = _int(args, "context", 0, low=0, high=20)
    mode = str(args.get("output") or "content")
    if mode not in ("content", "files", "count"):
        raise ToolError("output must be content, files or count")
    max_results = _int(args, "max_results", 100, high=10000)
    max_chars = _int(args, "max_chars", DEFAULT_MAX_CHARS, low=200, high=200000)
    limits = []  # for each time a row was left out, whether max_chars alone was the reason

    def fits(matches, size):
        if matches <= max_results and size <= max_chars:
            return True
        limits.append(matches <= max_results)
        return False

    if mode == "content":
        found, note = _search(root, args, context, fits)
    else:
        found, note = _search(root, args, 0, lambda _matches, _size: False)
    counts = found.counts
    if not counts:
        return f"No matches for {args['pattern']!r} under {root}." + (f"\n{note}" if note else "")

    def show(path):
        return _show(Path(base, path))

    head = found.head(sum(counts.values()))
    tail = [note] if note else []
    if mode != "content":
        head += f", first {max_results} listed, {RANKED}" if len(counts) > max_results else ""
        return _clip("\n".join([head] + _path_lines(found, show, max_results, mode == "count") + tail), max_chars)
    lines, shown = _row_lines(found, show, max_results, context)
    cut = shown < sum(counts.values()) and limits[-1:] == [True]
    return _under(found.head(shown), found.head, lines + tail, max_chars, _is_result_line, cut)


def _parse_age(value):
    """'30m', '2h', '3d' or a number of minutes into seconds."""
    if value in (None, ""):
        return None
    match = re.fullmatch(r"\s*(\d+(?:\.\d+)?)\s*([smhdw]?)\s*", str(value))
    if not match:
        raise ToolError("changed_within must look like 30m, 2h or 7d")
    unit = {"s": 1, "m": 60, "": 60, "h": 3600, "d": 86400, "w": 604800}[match.group(2)]
    return float(match.group(1)) * unit


def _parse_size(value):
    if value in (None, ""):
        return None
    match = re.fullmatch(r"\s*(\d+(?:\.\d+)?)\s*([kmg]?)b?\s*", str(value).lower())
    if not match:
        raise ToolError("sizes must look like 500, 20k or 5m")
    return int(float(match.group(1)) * {"": 1, "k": 1024, "m": 1024**2, "g": 1024**3}[match.group(2)])


def _human_size(size):
    for unit in ("B", "K", "M", "G"):
        if size < 1024 or unit == "G":
            return f"{size:.0f}{unit}" if unit == "B" else f"{size:.1f}{unit}"
        size /= 1024
    return f"{size}G"


def _entry_stat(path):
    """
    [path]'s stat and, for a symlink, where it points. A broken link is listed by its own stat, not dropped.
    One lstat tells a link; only a link is asked about again, for what it points to. A plain entry used to
    cost two system calls, and under PRoot a files_find over vscode made the second call 21,000 times.
    """
    try:
        info = os.lstat(path)
    except OSError:
        return None, None
    if not S_ISLNK(info.st_mode):
        return info, None
    try:
        link = os.readlink(path)
    except OSError:
        link = "?"
    try:
        return os.stat(path), link
    except OSError:
        return info, link + " (broken)"


def _show_entry(path):
    """[path] as [_show] writes it, but a symlink at its own place, not at its target's: a link to a folder
    was listed under the folder's path, so the folder showed up twice."""
    path = Path(path)
    if path.name in ("", ".", "..") or not os.path.islink(path):
        return _show(path)
    return os.path.normpath(os.path.join(_show(path.parent), path.name))


# Every condition of a search by name, and what it shows of each hit; the complexity predates the order it shows them in.
# skipcq: PY-R1000
def tool_find(args):
    root = _resolve(args.get("path"))
    if not root.is_dir():
        raise ToolError("path must be a directory")
    names = _globs(args.get("name"))
    extensions = [e.lstrip(".").lower() for e in _globs(args.get("extension"))]
    kind = str(args.get("type") or "file")
    if kind not in ("file", "directory", "any"):
        raise ToolError("type must be file, directory or any")
    max_depth = args.get("max_depth")
    max_depth = None if max_depth in (None, "") else _int(args, "max_depth", 1, high=100)
    age = _parse_age(args.get("changed_within"))
    min_size = _parse_size(args.get("min_size"))
    max_size = _parse_size(args.get("max_size"))
    max_results = _int(args, "max_results", 200, high=10000)
    now = time.time()
    narrow = {
        "names": names,
        "extensions": extensions,
        "age": age,
        "min_size": min_size if kind == "file" else None,
        "max_size": max_size if kind == "file" else None,
    }
    candidates = _find_candidates(root, kind, max_depth, args.get("hidden") is True, narrow)
    matched = []
    for path in candidates:
        rel = _rel(path, root)
        if names and not any(fnmatch.fnmatch(path.name, n) or fnmatch.fnmatch(rel, n) for n in names):
            continue
        if extensions and path.suffix.lstrip(".").lower() not in extensions:
            continue
        matched.append(path)
    # Only what is printed needs its size and time, and without changed_within or a size nothing sorts by them:
    # on a large project under PRoot a stat of every file was most of the call. With them every match is
    # stat'ed, but only what is printed has its path worked out: that was the other half of the cost.
    every = age is not None or min_size is not None or max_size is not None
    ranked = kind == "file" and not every and len(matched) > max_results
    if ranked:
        matched.sort(key=lambda path: _rank(str(path), str(root)))  # stable: by path among those alike
    hits = []
    for path in matched:
        info, link = _entry_stat(path)
        if info is None:
            continue
        is_file = S_ISREG(info.st_mode)
        if kind == "file" and not is_file:
            continue
        if age is not None and now - info.st_mtime > age:
            continue
        if is_file and min_size is not None and info.st_size < min_size:
            continue
        if is_file and max_size is not None and info.st_size > max_size:
            continue
        hits.append((path, info, is_file, link))
        if not every and len(hits) >= max_results:
            break
    total = len(hits) if every else len(matched)
    if not hits:
        return f"No matching {'entries' if kind == 'any' else kind + 's'} under {root}."
    hits.sort(key=lambda hit: -hit[1].st_mtime if age is not None else 0)
    out = [f"{total} match(es) under {root}" + (f", first {max_results} shown" if total > max_results else "") + (f", {RANKED}" if ranked else "")]
    for path, info, is_file, link in hits[:max_results]:
        rel = _show_entry(path)
        stamp = time.strftime("%Y-%m-%d %H:%M", time.localtime(info.st_mtime))
        if is_file:
            line = f"{rel}  {_human_size(info.st_size)}  {stamp}"
        else:
            line = f"{rel}/  {stamp}" if S_ISDIR(info.st_mode) else f"{rel}  {stamp}"
        if link is not None:
            line += f"  -> {link}"
        out.append(line)
    return "\n".join(out)


# fd's regex syntax (Rust) treats these as special; escaping each of them is valid there and in Python.
_FD_META = set("\\.+*?()|[]{}^$#&-~")


def _fd_escape(text):
    return "".join("\\" + ch if ch in _FD_META else ch for ch in text)


def _glob_regex(glob, star):
    """A glob as a regex for fd, ``*`` becoming ``star``; None when its brackets are too unusual to carry over."""
    out, i = [], 0
    while i < len(glob):
        ch = glob[i]
        i += 1
        if ch == "*":
            out.append(star)
        elif ch == "?":
            out.append("." if star == ".*" else "[^/]")
        elif ch == "[":
            end = glob.find("]", i + 1 if glob[i:i + 1] in ("!", "]") else i)
            if end < 0:
                out.append("\\[")
                continue
            inside = glob[i:end]
            i = end + 1
            if inside.startswith("^"):
                return None
            if inside.startswith("!"):
                inside = "^" + inside[1:]
            if any(bad in inside for bad in ("[", "\\", "&&", "--", "~~")):
                return None
            out.append("[" + inside + "]")
        else:
            out.append(_fd_escape(ch))
    return "".join(out)


def _fd_narrowing(root, narrow):
    """fd arguments that drop what tool_find would drop anyway; it still checks every result itself.

    Name globs are matched the way fnmatch does it in tool_find: against the name, or against the
    path below ``root`` with ``*`` crossing folders, so one --full-path regex covers both."""
    if not narrow:
        return []
    args = []
    names = narrow.get("names") or []
    if names:
        parts = []
        for glob in names:
            whole = _glob_regex(glob, ".*")
            name = _glob_regex(glob, "[^/]*")
            if whole is None or name is None:
                parts = None
                break
            parts.append(f"^{_fd_escape(str(root).rstrip('/'))}/(?:{whole})$")
            if "/" not in glob:
                parts.append(f"/(?:{name})$")
        if parts:
            args += ["--full-path", "--case-sensitive", "--regex", "|".join(parts)]
    extensions = narrow.get("extensions") or []
    if extensions and all(e and "/" not in e for e in extensions):
        for extension in extensions:
            args += ["--extension", extension]
    if narrow.get("age") is not None:
        args += ["--changed-within", f"{int(narrow['age']) + 2}s"]
    if narrow.get("min_size") is not None:
        args += ["--size", f"+{narrow['min_size']}b"]
    if narrow.get("max_size") is not None:
        args += ["--size", f"-{narrow['max_size']}b"]
    return args


def _find_candidates(root, kind, max_depth, hidden, narrow=None):
    fd = _which("fd", "fdfind")
    if fd:
        cmd = [fd, "--color", "never", "--absolute-path"]
        if kind != "any":
            cmd += ["--type", "f" if kind == "file" else "d"]
        if max_depth is not None:
            cmd += ["--max-depth", str(max_depth)]
        if hidden:
            cmd += ["--hidden", "--exclude", ".git"]
        narrowing = _fd_narrowing(root, narrow)
        if "--regex" in narrowing:
            at = narrowing.index("--regex")
            pattern = narrowing[at + 1]
            del narrowing[at:at + 2]
            cmd += narrowing + ["--", pattern, str(root)]
        else:
            cmd += narrowing + [".", str(root)]
        result = _run(cmd)
        if result is not None and result[0] == 0:
            return sorted(Path(line.rstrip("/")) for line in result[1].splitlines() if line)
    found = []
    root_depth = len(root.parts)
    if kind == "file" and max_depth is None and not hidden:
        return list_files(root)
    for current, dirs, names in os.walk(root):
        depth = len(Path(current).parts) - root_depth
        dirs[:] = sorted(d for d in dirs if d not in SKIP_DIRS and (hidden or not d.startswith(".")))
        if max_depth is not None and depth + 1 > max_depth:
            dirs[:] = []
        if kind in ("directory", "any"):
            found.extend(Path(current, d) for d in dirs)
        if kind in ("file", "any") and (max_depth is None or depth + 1 <= max_depth):
            # For files, only files: a link to a folder or a pipe is no file, as list_files and fd leave them out.
            found.extend(
                Path(current, n) for n in names if (hidden or not n.startswith(".")) and (kind != "file" or Path(current, n).is_file())
            )
    return sorted(found)


# ----------------------------------------------------------------------------- checks


def _check_python(path, text):
    try:
        compile(text, str(path), "exec", dont_inherit=True)
    except SyntaxError as exc:
        return f"line {exc.lineno}: {exc.msg}"
    return None


# JSON with comments and trailing commas by specification: TypeScript's and VS Code's configuration files and
# the few other well-known ones. A strict parser called 22 of VS Code's own files broken on a clean checkout.
JSONC_NAMES = re.compile(r"^(?:tsconfig|jsconfig)[^/]*\.json$")
JSONC_SUFFIXES = (".code-workspace",)
JSONC_FILES = {
    "devcontainer.json",
    "language-configuration.json",
    "biome.json",
    "turbo.json",
    "tslint.json",
    "angular.json",
    "typedoc.json",
    "deno.json",
}
JSONC_FOLDERS = {".vscode"}


def _is_jsonc(path):
    """Whether [path] is one of the files read as JSON with comments and trailing commas."""
    path = Path(path)
    name = path.name.lower()
    return (
        bool(JSONC_NAMES.match(name))
        or name.endswith(JSONC_SUFFIXES)
        or name in JSONC_FILES
        or path.parent.name.lower() in JSONC_FOLDERS
    )


def _without_json_comments(text):
    """[text] with each comment replaced by blanks, its newlines kept, so everything stays on its line."""
    out = []
    i, size = 0, len(text)
    while i < size:
        ch = text[i]
        if ch == '"':
            end = i + 1
            while end < size and text[end] != '"':
                end += 2 if text[end] == "\\" else 1
            out.append(text[i : end + 1])
            i = end + 1
        elif text.startswith("//", i):
            end = text.find("\n", i)
            i = size if end < 0 else end
        elif text.startswith("/*", i):
            end = text.find("*/", i + 2)
            end = size if end < 0 else end + 2
            out.extend("\n" if c == "\n" else " " for c in text[i:end])
            i = end
        else:
            out.append(ch)
            i += 1
    return "".join(out)


_TRAILING_COMMA = re.compile(r",(?=[ \t\r\n]*[}\]])")


def read_settings(path):
    """What a package.json or a tsconfig.json says, comments and commas before a closing bracket allowed, or None."""
    try:
        text = _read_text(path) or ""
        with contextlib.suppress(json.JSONDecodeError):
            return json.loads(text)
        return json.loads(_TRAILING_COMMA.sub("", _without_json_comments(text)))
    except (OSError, ValueError, RecursionError):
        return None


def _check_json(path, text):
    try:
        json.loads(text)
    except json.JSONDecodeError as exc:
        if not _is_jsonc(path):
            return f"line {exc.lineno}: {exc.msg}"
        try:
            # The comments went to blanks in place, so an error left names the line it is on.
            json.loads(_TRAILING_COMMA.sub("", _without_json_comments(text)))
        except json.JSONDecodeError as relaxed:
            return f"line {relaxed.lineno}: {relaxed.msg}"
        except RecursionError:
            return f"line {exc.lineno}: {exc.msg}"
    return None


def _check_toml(path, text):
    try:
        import tomllib
    except ImportError:
        return None
    try:
        tomllib.loads(text)
    except tomllib.TOMLDecodeError as exc:
        return str(exc)
    return None


def _check_xml(path, text):
    import xml.etree.ElementTree as ElementTree

    try:
        ElementTree.fromstring(text)
    except ElementTree.ParseError as exc:
        return f"line {exc.position[0]}: {exc}"
    return None


def _check_command(cmd):
    def check(path, text):
        result = _run(cmd + [str(path)], timeout=30)
        if result is None:
            return None
        code, out, err = result
        if code == 0:
            return None
        message = (err or out).strip().splitlines()
        return _shorten(" ".join(message[:3]) or f"exit {code}", 400)

    return check


# TypeScript and JSX are parsed in one node process for all the files of a call, with the TypeScript
# compiler's own parser (syntax only: no tsconfig, no types, no project code). node --check reads neither.
TS_SYNTAX_SUFFIXES = (".ts", ".mts", ".cts", ".tsx", ".jsx")
TS_PARSE_SCRIPT = r"""
const ts = require(process.argv[1]);
const fs = require("fs");
const kinds = {".tsx": ts.ScriptKind.TSX, ".jsx": ts.ScriptKind.JSX};
const out = {};
for (const file of JSON.parse(fs.readFileSync(0, "utf8"))) {
  let text;
  try { text = fs.readFileSync(file, "utf8"); } catch (e) { continue; }
  const dot = file.lastIndexOf(".");
  const kind = kinds[file.slice(dot).toLowerCase()] || ts.ScriptKind.TS;
  const source = ts.createSourceFile(file, text, ts.ScriptTarget.Latest, false, kind);
  const found = source.parseDiagnostics || [];
  if (found.length) {
    const at = source.getLineAndCharacterOfPosition(found[0].start || 0);
    out[file] = "line " + (at.line + 1) + ": " + ts.flattenDiagnosticMessageText(found[0].messageText, " ");
  }
}
process.stdout.write(JSON.stringify(out));
"""
_TYPESCRIPT_LIB = {}


def _typescript_lib():
    """
    The TypeScript compiler library (typescript.js) installed with a global tsc or beside node, or None.
    Never the project's own node_modules: files_check runs nothing the project ships.
    """
    tsc, node = _which("tsc"), _which("node")
    key = (tsc, node)
    if key not in _TYPESCRIPT_LIB:
        candidates = []
        if tsc:
            candidates.append(Path(os.path.realpath(tsc)).parent.parent / "lib" / "typescript.js")
        if node:
            candidates.append(Path(os.path.realpath(node)).parent.parent / "lib" / "node_modules" / "typescript" / "lib" / "typescript.js")
        _TYPESCRIPT_LIB[key] = next((str(c) for c in candidates if c.is_file()), None)
    return _TYPESCRIPT_LIB[key]


def _check_typescript(paths):
    """{path: syntax error} for [paths] (TypeScript and JSX), or None when no TypeScript parser is installed."""
    node, lib = _which("node"), _typescript_lib()
    if not node or not lib:
        return None
    found = {}
    for start in range(0, len(paths), 2000):
        batch = [str(p) for p in paths[start : start + 2000]]
        result = _run([node, "-e", TS_PARSE_SCRIPT, lib], stdin=json.dumps(batch), timeout=60)
        if result is None or result[0] != 0:
            return None
        try:
            found.update({Path(k): _shorten(v, 400) for k, v in json.loads(result[1] or "{}").items()})
        except ValueError:
            return None
    return found


# JavaScript is compiled, never run, in one node process for all the files of a call: node --check takes one file, and a node
# of its own takes a phone longer to start than to read a hundred. What this does not compile, or cannot tell the kind of,
# goes to node --check, which has the last word and says what is wrong.
NODE_SUFFIXES = (".js", ".mjs", ".cjs")
JS_COMPILE_SCRIPT = r"""
const fs = require("fs"), path = require("path"), vm = require("vm");
const [major, minor] = process.versions.node.split(".").map(Number);
// Whether this node looks into a file that no package.json says the kind of.
const looks = major > 22 || (major === 22 && minor >= 7) || (major === 20 && minor >= 19);
const utf8 = new TextDecoder("utf-8", {fatal: true, ignoreBOM: true});
const kinds = new Map();
function kindIn(folder) {
  if (kinds.has(folder)) return kinds.get(folder);
  const above = path.dirname(folder);
  let kind;
  try {
    if (path.basename(folder) === "node_modules") kind = "none";
    else {
      const said = JSON.parse(utf8.decode(fs.readFileSync(path.join(folder, "package.json"))));
      const plain = said !== null && typeof said === "object" && !Array.isArray(said);
      kind = !plain || !["undefined", "string"].includes(typeof said.type) ? "unknown" : said.type || "none";
    }
  } catch (e) {
    kind = !e.syscall ? "unknown" : above === folder ? "none" : kindIn(above); // not one it can read, or none here
  }
  kinds.set(folder, kind);
  return kind;
}
const given = ["exports", "require", "module", "__filename", "__dirname"];
const compiles = (make) => { try { make(); return true; } catch (e) { return false; } };
const left = [];
for (const file of JSON.parse(fs.readFileSync(0, "utf8"))) {
  let text, real; // the kind goes by where a link leads
  try {
    if (fs.statSync(file).size > Number(process.argv[1])) continue;
    text = fs.readFileSync(file, "utf8");
    real = fs.realpathSync(file);
  } catch (e) { left.push(file); continue; }
  if (text.startsWith("#!")) text = "//" + text;
  const script = () => vm.compileFunction(text, given, {filename: file});
  const module = () => new vm.SourceTextModule(text, {identifier: file});
  const suffix = path.extname(real).toLowerCase();
  const kind = suffix === ".mjs" ? "module" : suffix === ".cjs" ? "commonjs" : suffix === ".js" ? kindIn(path.dirname(real)) : "unknown";
  const fine = kind === "module" ? compiles(module)
    : kind === "commonjs" ? compiles(script)
    : kind === "none" && (compiles(script) || (looks && !(major === 20 && /\bfor\s+await\b/.test(text)) && compiles(module))); // node 20 takes none at the top there
  if (!fine) left.push(file);
}
process.stdout.write(JSON.stringify(left));
"""
# Fewer than this are as soon checked one by one, and one process is given no more than this many or this much text, as it keeps
# four times its size in memory.
JS_TOGETHER = 3
JS_AT_ONCE = 2000
JS_AT_ONCE_BYTES = 40_000_000


def _in_batches(paths):
    """[paths] in lists of at most JS_AT_ONCE files and about JS_AT_ONCE_BYTES."""
    batch, size = [], 0
    for path in paths:
        try:
            more = os.stat(path).st_size
        except OSError:
            more = 0
        if batch and (len(batch) == JS_AT_ONCE or size + more > JS_AT_ONCE_BYTES):
            yield batch
            batch, size = [], 0
        batch.append(path)
        size += more
    if batch:
        yield batch


def _uncompiled(paths):
    """Those of the JavaScript files [paths] that are left to node --check, one by one: all, where one process for them fails."""
    left = set()
    if len(paths) < JS_TOGETHER:
        return set(paths)
    command = [_which("node"), "--experimental-vm-modules", "--no-warnings", "-e", JS_COMPILE_SCRIPT, str(MAX_PARSE_BYTES)]
    for batch in _in_batches(paths):
        try:
            result = _run(command, stdin=json.dumps([str(path) for path in batch]), timeout=60)
            left.update(batch if result is None or result[0] != 0 else map(Path, json.loads(result[1])))
        except (ToolError, ValueError):
            left.update(batch)
    return left


# What node --check says: the file and the line, that line, a mark below it, and then the error.
_NODE_SAYS = re.compile(r"\A([^\n]*):(\d+)\n(?:[^\n]*\n)*?(?:\w*Error): ([^\n]+)")


def _check_javascript(path, _text):
    """What node --check says is wrong in the file [path], or None."""
    said = _run([_which("node"), "--no-warnings", "--check", str(path)], timeout=30)
    if said is None or said[0] == 0:
        return None
    found = _NODE_SAYS.match(said[2])
    where = found[1] if found else ""
    if where.startswith("file://"):
        from urllib.parse import unquote  # here, as few calls come to a module that is broken

        where = unquote(where[len("file://") :])
    # A line of another file is none of this one's: node's own, where it says that a package.json is broken.
    return _shorten(f"line {found[2]}: {found[3]}" if where in (str(path), os.path.realpath(path)) else " ".join(said[2].split()) or f"exit {said[0]}", 400)


def _checker_for(path):
    suffix = path.suffix.lower()
    if suffix == ".py":
        return "python", _check_python
    # A .code-workspace file is JSON with comments too, and was not checked at all.
    if suffix in (".json", ".code-workspace"):
        return "json", _check_json
    if suffix == ".toml":
        return "toml", _check_toml
    if suffix in (".xml", ".svg", ".plist"):
        return "xml", _check_xml
    if suffix in (".sh", ".bash"):
        return "shell", _check_command(["bash", "-n"])
    if suffix in NODE_SUFFIXES and _which("node"):
        return "javascript", _check_javascript
    return None, None


def _changed_files(root):
    git_root = _git_root(root)
    if git_root is None:
        raise ToolError("changed: true needs a git work tree")
    names = set()
    for cmd in (
        ["git", "-C", str(git_root), "diff", "--name-only", "-z", "HEAD", "--"],
        ["git", "-C", str(git_root), "ls-files", "-z", "-o", "--exclude-standard"],
    ):
        result = _run(cmd)
        if result is not None and result[0] == 0:
            names.update(n for n in result[1].split("\0") if n)
        elif cmd[3] == "diff":
            # A repository with no commit yet has no HEAD: everything staged counts as changed.
            staged = _run(["git", "-C", str(git_root), "ls-files", "-z"])
            if staged is not None:
                names.update(n for n in staged[1].split("\0") if n)
    root_resolved = root.resolve()
    files = []
    for name in sorted(names):
        path = (git_root / name).resolve()
        if path.is_file() and (path == root_resolved or root_resolved in path.parents):
            files.append(path)
    return files


# ----------------------------------------------------------------------------- linters

# Linters share one time budget, under COMMAND_TIMEOUT_S and the agents' 120 s MCP timeout,
# so a slow type checker on a phone is reported as skipped instead of killing the reply.
LINT_BUDGET_S = 75
LINT_TIMEOUT_S = 60
LINT_MIN_SLICE_S = 5
LINT_BATCH = 200
DEFAULT_MAX_PROBLEMS = 100
LINT_ENV = {"NO_COLOR": "1", "FORCE_COLOR": "0", "TERM": "dumb"}
GCC_DIAGNOSTIC = re.compile(r"^(?P<file>[^\s:][^:]*):(?P<line>\d+):(?:(?P<col>\d+):)?\s*(?P<msg>\S.*)$")
TSC_DIAGNOSTIC = re.compile(r"^(?P<file>[^\s(][^(]*)\((?P<line>\d+),(?P<col>\d+)\): (?P<msg>.+)$")
ESLINT_CONFIGS = (
    "eslint.config.js", "eslint.config.mjs", "eslint.config.cjs", "eslint.config.ts", "eslint.config.mts",
    "eslint.config.cts", ".eslintrc", ".eslintrc.js", ".eslintrc.cjs", ".eslintrc.json", ".eslintrc.yml",
    ".eslintrc.yaml",
)
PY_SUFFIXES = (".py", ".pyi")
JS_SUFFIXES = (".js", ".mjs", ".cjs", ".jsx", ".ts", ".mts", ".cts", ".tsx")
TS_SUFFIXES = (".ts", ".mts", ".cts", ".tsx")


class LintFailed(RuntimeError):
    pass


def _ancestors(start, stop):
    """[start] and its parents up to and including [stop] (or the filesystem root)."""
    current = start
    while True:
        yield current
        if current == stop or current.parent == current:
            return
        current = current.parent


def _section_in(path, pattern):
    try:
        return path.is_file() and re.search(pattern, path.read_text(errors="replace"), re.MULTILINE) is not None
    except OSError:
        return False


def _config_dir(path, stop, names=(), sections=()):
    """The nearest directory above [path] holding one of [names] or a file with one of [sections]."""
    return _config_dir_from(path.parent, stop, tuple(names), tuple(sections))


@functools.lru_cache(maxsize=4096)
def _config_dir_from(start, stop, names, sections):
    # Cached per directory for one files_check call: every stat is slow under PRoot.
    for directory in _ancestors(start, stop):
        if any((directory / name).is_file() for name in names):
            return directory
        if any(_section_in(directory / name, pattern) for name, pattern in sections):
            return directory
    return None


@functools.lru_cache(maxsize=4096)
def _local_tool(name, start, stop, trusted=False):
    """The installed [name]; with [trusted], a project's own copy (node_modules/.bin, a virtualenv) first.

    A project's own copy is a program the repository ships, so only files_lint, which is not read-only, runs it.
    """
    for directory in _ancestors(start, stop) if trusted else ():
        for sub in ("node_modules/.bin", ".venv/bin", "venv/bin"):
            candidate = directory / sub / name
            if candidate.is_file() and os.access(candidate, os.X_OK):
                return str(candidate)
    return _installed(name)


@functools.lru_cache(maxsize=256)
def _installed(name):
    """The [name] on PATH, looked for once in a files_check call and not for each folder with files for it."""
    return _which(name)


def _gcc_lines(out, cwd, skip=("note:",)):
    found = []
    for line in out.splitlines():
        match = GCC_DIAGNOSTIC.match(line.strip())
        if not match or match.group("msg").startswith(skip):
            continue
        found.append((cwd / match.group("file"), int(match.group("line")), int(match.group("col") or 0), match.group("msg")))
    return found


def _ruff_command(exe, files, cwd):
    return [exe, "check", "--output-format=json", "--no-cache", "--no-fix", "--force-exclude", *files]


def _ruff_parse(code, out, err, cwd):
    if code not in (0, 1):
        raise LintFailed(err or out)
    found = []
    for item in json.loads(out or "[]"):
        location = item.get("location") or {}
        message = item.get("message") or ""
        if item.get("code"):
            message = f"{item['code']} {message}"
        found.append((cwd / item["filename"], location.get("row") or 0, location.get("column") or 0, message))
    return found


# The fatal subset Aider and GitHub's starter workflow use when a project has no flake8 setup:
# syntax errors and undefined names, not style.
FLAKE8_FATAL = "E9,F63,F7,F82"
FLAKE8_SECTIONS = ((".flake8", r"^\[flake8\]"), ("setup.cfg", r"^\[flake8\]"), ("tox.ini", r"^\[flake8\]"))


def _flake8_command(exe, files, cwd, trusted=False):
    cmd = [exe, "--format=%(path)s:%(row)d:%(col)d: %(code)s %(text)s"]
    if not trusted:
        # A project's flake8 settings can load its own code as local plugins; files_check ignores them.
        cmd.append("--isolated")
    if not trusted or _config_dir(cwd / "x", cwd, sections=FLAKE8_SECTIONS) is None:
        cmd.append(f"--select={FLAKE8_FATAL}")
    return cmd + files


def _gcc_parse(code, out, err, cwd):
    found = _gcc_lines(out, cwd)
    if code not in (0, 1) or (code == 1 and not found and (err or out).strip()):
        raise LintFailed(err or out)
    return found


def _mypy_command(exe, files, cwd):
    cache = Path(os.environ.get("ANDCODE_MYPY_CACHE", "~/.cache/andcode/mypy")).expanduser()
    cache = cache / re.sub(r"[^\w.-]", "_", str(cwd).strip("/"))[-120:]
    return [
        exe, "--no-error-summary", "--show-column-numbers", "--no-color-output", "--no-pretty",
        "--hide-error-context", "--cache-dir", str(cache), *files,
    ]


def _mypy_parse(code, out, err, cwd):
    found = _gcc_lines(out, cwd)
    if code not in (0, 1):
        raise LintFailed(err or out)
    return [(path, line, col, re.sub(r"^error:\s*", "", msg)) for path, line, col, msg in found]


def _pyright_command(exe, files, cwd):
    return [exe, "--outputjson", *files]


def _pyright_parse(code, out, err, cwd):
    try:
        report = json.loads(out)
    except json.JSONDecodeError as exc:
        raise LintFailed(err or out) from exc
    found = []
    for item in report.get("generalDiagnostics") or []:
        if item.get("severity") not in ("error", "warning"):
            continue
        start = (item.get("range") or {}).get("start") or {}
        message = item.get("message", "").splitlines()[0] if item.get("message") else ""
        if item.get("rule"):
            message += f" ({item['rule']})"
        if item.get("severity") == "warning":
            message = "warning: " + message
        found.append((Path(item["file"]), start.get("line", -1) + 1, start.get("character", -1) + 1, message))
    return found


def _shellcheck_command(exe, files, cwd):
    return [exe, "--format=gcc", "--severity=warning", *files]


def _eslint_command(exe, files, cwd):
    return [exe, "--format", "json", "--no-error-on-unmatched-pattern", *files]


def _eslint_parse(code, out, err, cwd):
    if code not in (0, 1):
        raise LintFailed(err or out)
    found = []
    for item in json.loads(out or "[]"):
        for message in item.get("messages") or []:
            text = message.get("message") or ""
            if not message.get("ruleId") and text.startswith("File ignored"):
                continue
            if message.get("ruleId"):
                text += f" ({message['ruleId']})"
            if message.get("severity") == 1:
                text = "warning: " + text
            found.append((Path(item["filePath"]), message.get("line") or 0, message.get("column") or 0, text))
    return found


def _tsc_command(exe, files, cwd):
    # tsc checks the whole project of a tsconfig; only the checked files' errors are kept.
    # --incremental false: a tsconfig with incremental or composite would otherwise write .tsbuildinfo.
    return [exe, "--noEmit", "--incremental", "false", "--pretty", "false", "-p", str(cwd)]


def _tsc_parse(code, out, err, cwd):
    found = []
    for line in out.splitlines():
        match = TSC_DIAGNOSTIC.match(line)
        if match:
            found.append((cwd / match.group("file"), int(match.group("line")), int(match.group("col")), match.group("msg")))
    if code != 0 and not found:
        raise LintFailed(err or out)
    return found


def _ktlint_command(exe, files, cwd):
    return [exe, "--reporter=plain", *files]


# name, file suffixes, what it checks, needs a config (names, sections) to run, command, parser, project-wide,
# and whether it loads the project's own code (eslint's JavaScript config, mypy's plugins): only files_lint runs those.
LINTERS = [
    {"name": "ruff", "suffixes": PY_SUFFIXES, "kind": "python", "command": _ruff_command, "parse": _ruff_parse},
    {"name": "flake8", "suffixes": PY_SUFFIXES, "kind": "python", "command": _flake8_command, "parse": _gcc_parse,
     "unless": "ruff"},
    {"name": "shellcheck", "suffixes": (".sh", ".bash"), "kind": "shell", "command": _shellcheck_command,
     "parse": _gcc_parse},
    {"name": "eslint", "suffixes": JS_SUFFIXES, "kind": "javascript", "command": _eslint_command,
     "parse": _eslint_parse, "config": (ESLINT_CONFIGS, (("package.json", r'"eslintConfig"\s*:'),)),
     "runs_project_code": True},
    {"name": "ktlint", "suffixes": (".kt", ".kts"), "kind": "kotlin", "command": _ktlint_command,
     "parse": _gcc_parse},
    {"name": "mypy", "suffixes": PY_SUFFIXES, "kind": "python type-check", "command": _mypy_command,
     "parse": _mypy_parse, "runs_project_code": True,
     "config": (("mypy.ini", ".mypy.ini"), (("pyproject.toml", r"^\[tool\.mypy\]"), ("setup.cfg", r"^\[mypy\]")))},
    {"name": "pyright", "suffixes": PY_SUFFIXES, "kind": "python type-check", "command": _pyright_command,
     "parse": _pyright_parse,
     "config": (("pyrightconfig.json",), (("pyproject.toml", r"^\[tool\.pyright\]"),))},
    {"name": "tsc", "suffixes": TS_SUFFIXES, "kind": "typescript", "command": _tsc_command, "parse": _tsc_parse,
     "config": (("tsconfig.json",), ()), "project": True},
]
LINTER_NAMES = [linter["name"] for linter in LINTERS]


def _wanted_linters(args):
    if args.get("lint") is False:
        return []
    names = _globs(args.get("linters"))
    if not names:
        return list(LINTER_NAMES)
    unknown = [name for name in names if name not in LINTER_NAMES]
    if unknown:
        raise ToolError(f"unknown linter(s) {', '.join(unknown)}; choose from {', '.join(LINTER_NAMES)}")
    return names


def _file_arg(path, cwd):
    """[path] relative to [cwd], never read as an option: a file named --output-file=x stays a file."""
    rel = _rel(path, cwd)
    return "./" + rel if rel.startswith("-") else rel


# A linter that checks the whole project (tsc) is skipped, unless its name is passed in linters, when the project
# has more files for it than this: one changed file does not make the check smaller, and on a phone tsc on a
# large project took tens of seconds and more than 2 GB, which is what it crashed on.
PROJECT_LINTER_FILES_ENV = "ANDCODE_FILES_PROJECT_LINTER_MAX_FILES"
DEFAULT_PROJECT_LINTER_FILES = 3000
# Where less than this is free, a Node-based linter gets half of it as its heap limit instead of Node's default.
LINT_MEMORY_CAP_BELOW_MB = 6144


def _project_linter_files():
    try:
        return max(1, int(os.environ.get(PROJECT_LINTER_FILES_ENV) or DEFAULT_PROJECT_LINTER_FILES))
    except ValueError:
        return DEFAULT_PROJECT_LINTER_FILES


def _source_file_count(folder, suffixes, stop):
    """Files with one of [suffixes] under [folder], counted as far as [stop] and no further: from git's index
    inside a work tree, which names the tracked files without walking the folders."""
    suffixes = tuple(suffixes)
    try:
        result = _run(["git", "-C", str(folder), "ls-files", "-z", "--cached", "--", "."], timeout=30) if _git_root(folder) is not None else None
    except ToolError:
        # Not counted, so not held back: the linter runs as it did before there was a limit.
        return 0
    count = 0
    if result is not None and result[0] == 0:
        for name in result[1].split("\0"):
            if name.endswith(suffixes):
                count += 1
                if count >= stop:
                    break
    else:
        # As list_files' own walk: hidden folders (.nuxt, .svelte-kit) hold generated .d.ts by the thousand.
        for current, dirs, names in os.walk(folder):
            dirs[:] = [name for name in dirs if name not in SKIP_DIRS and not name.startswith(".")]
            for name in names:
                if name.endswith(suffixes):
                    count += 1
                    if count >= stop:
                        return count
    return count


def _available_mb():
    """The memory the device can give, from /proc/meminfo, or None where that cannot be read."""
    try:
        with open("/proc/meminfo", encoding="ascii") as handle:
            for line in handle:
                if line.startswith("MemAvailable:"):
                    return int(line.split()[1]) // 1024
    except (OSError, ValueError, IndexError):
        pass
    return None


def _linter_env(linter):
    env = dict(LINT_ENV)
    if linter.get("project") and "NODE_OPTIONS" not in os.environ:
        free = _available_mb()
        if free is not None and free < LINT_MEMORY_CAP_BELOW_MB:
            env["NODE_OPTIONS"] = f"--max-old-space-size={max(512, min(4096, free // 2))}"
    return env


def _run_step(step, deadline, trusted):
    """(what the linter of [step], one of _linter_steps, found, or None where it did not check the files, and a note or None)."""
    if isinstance(step, str):
        return None, step
    linter, exe, cwd, batch = step
    remaining = deadline - time.monotonic()
    if remaining < LINT_MIN_SLICE_S:
        return None, f"{linter['name']} skipped: out of time; check fewer files"
    rel = [_file_arg(path, cwd) for path in batch]
    command = linter["command"](exe, rel, cwd, trusted) if linter["name"] == "flake8" else linter["command"](exe, rel, cwd)
    try:
        result = _run(command, cwd=cwd, timeout=int(min(LINT_TIMEOUT_S, remaining)), env=_linter_env(linter))
        return (None, None) if result is None else (linter["parse"](*result, cwd), None)
    except ToolError:
        return None, f"{linter['name']} took too long in {_show(cwd)}; check fewer files"
    except (LintFailed, OSError, ValueError, KeyError) as exc:
        detail = " ".join([line.strip() for line in str(exc).splitlines() if line.strip()][:3]) or "no output"
        return None, f"{linter['name']} failed in {_show(cwd)}: {_shorten(detail, 300)}"


# Linters that run side by side, as most use one core: two, and one where less than this is free, as pyright and ktlint
# take half a gigabyte each. Never the same one twice: two of mypy wait for each other's cache, tens of seconds long.
LINTERS_AT_ONCE = 2
LINT_ALONE_BELOW_MB = 2048


def _run_steps(steps, deadline, trusted):
    """What _run_step gives for each of [steps], in their order. A linter that checks a whole project comes after the others,
    alone: it takes the memory of several."""
    waiting, found, free = {}, {}, _available_mb()
    for number, step in enumerate(steps):
        if not isinstance(step, str) and not step[0].get("project"):
            waiting.setdefault(step[0]["name"], []).append(number)
    waiting = list(waiting.values())

    def work():
        while waiting:
            try:
                numbers = waiting.pop(0)
            except IndexError:  # the other one took it
                return
            for number in numbers:
                found[number] = _run_step(steps[number], deadline, trusted)

    # Daemons, as those of a pool are not: a server that is told to end would first run all that waits.
    at_once = 1 if free is not None and free < LINT_ALONE_BELOW_MB else LINTERS_AT_ONCE
    workers = [threading.Thread(target=work, daemon=True) for _ in range(min(at_once, len(waiting)))]
    for worker in workers:
        worker.start()
    for worker in workers:
        worker.join()
    # What an error kept from being run is run here, where the caller hears of it.
    return [found[number] if number in found else _run_step(step, deadline, trusted) for number, step in enumerate(steps)]


def _linter_groups(linter, own, base, trusted, missing, unconfigured):
    """{(program, folder it runs in): files} for the files [own] of [linter]. Where it is not installed, or no file says
    how it is to be run, [missing] or [unconfigured] is told."""
    groups = {}
    for path in own:
        cwd = base
        if "config" in linter:
            cwd = _config_dir(path, base, *linter["config"])
            if cwd is None:
                unconfigured.setdefault(linter["name"], linter["config"])
                continue
        exe = _local_tool(linter["name"], path.parent, base, trusted)
        if exe is None:
            missing.setdefault(linter["kind"], linter["name"])
            continue
        groups.setdefault((exe, cwd), []).append(path)
    return groups


def _too_large(linter, cwd):
    """The note that [linter], which checks the whole project in [cwd], leaves it out, or None where it is not too large."""
    limit = _project_linter_files()
    if _source_file_count(cwd, linter["suffixes"], limit + 1) <= limit:
        return None
    shown = _show(cwd)
    return (
        f"{linter['name']} skipped: it checks the whole project in {'this folder' if shown == '.' else shown}, "
        f"which has more than {limit} {linter['kind']} file(s), whatever is changed here. "
        f"Pass linters: ['{linter['name']}'] to run it"
    )


def _linter_steps(linter, groups, named):
    """A note, or (linter, program, folder, files) for each run, for each of the [groups] of [linter]."""
    steps, whole = [], linter.get("project")
    for (exe, cwd), paths in sorted(groups.items(), key=lambda item: str(item[0][1])):
        note = _too_large(linter, cwd) if whole and linter["name"] not in named else None
        size = len(paths) if whole else LINT_BATCH
        steps += [note] if note else [(linter, exe, cwd, paths[i : i + size]) for i in range(0, len(paths), size)]
    return steps


def _planned(files, base, wanted, trusted, named):
    """
    What _lint has to do for [files]: ([a step of _linter_steps, ...] in the order they are reported in, {kind of linter: one that is not installed}, {linter: the settings it did not find}, [the linters that load
    the project's own code, left out], {the linters that run}).
    """
    steps, missing, unconfigured, untrusted, present = [], {}, {}, [], set()
    for linter in LINTERS:
        own = [path for path in files if path.suffix.lower() in linter["suffixes"]] if linter["name"] in wanted else []
        if not own or linter.get("unless") in present:
            continue
        if linter.get("runs_project_code") and not trusted:
            if any("config" not in linter or _config_dir(path, base, *linter["config"]) for path in own):
                untrusted.append(linter["name"])
            continue
        groups = _linter_groups(linter, own, base, trusted, missing, unconfigured)
        if not groups:
            continue
        present.add(linter["name"])
        missing.pop(linter["kind"], None)
        steps += _linter_steps(linter, groups, named)
    return steps, missing, unconfigured, untrusted, present


def _not_run(missing, unconfigured, untrusted, ran, present):
    """A note for each kind of linter that did not run, and why."""
    notes = [f"no {kind} linter installed (for example {name})" for kind, name in sorted(missing.items())]
    for name, configs in sorted(unconfigured.items()):
        # Installed but not run is easy to take for "ran and found nothing": say so.
        if name not in ran and name not in present and _which(name):
            files_named = list(dict.fromkeys(list(configs[0])[:4] + [f"a section in {f}" for f, _ in configs[1]]))
            notes.append(f"{name} is installed but was not run: it runs only where the project configures it ({', '.join(files_named)})")
    if untrusted:
        notes.append(f"{', '.join(untrusted)} not run: files_check runs nothing that loads the project's own code; use files_lint")
    return notes


def _lint(files, base, wanted, deadline, trusted=False, named=frozenset()):
    """Runs each installed linter once per project on [files]; returns (problems, notes, ran).

    Without [trusted] (files_check, read-only) it runs only programs on PATH and skips the linters that load
    the project's own code; files_lint passes [trusted]. The linters named in [named] were asked for by name,
    so one that checks the whole project runs however large the project is.
    """
    problems, notes, ran = [], [], {}
    # The project may have changed since the last call; the caches only serve this one.
    _config_dir_from.cache_clear()
    _local_tool.cache_clear()
    _installed.cache_clear()
    file_set = {_canonical(path) for path in files}
    steps, missing, unconfigured, untrusted, present = _planned(files, base, wanted, trusted, named)
    for step, (found, note) in zip(steps, _run_steps(steps, deadline, trusted)):
        if note and note not in notes:
            notes.append(note)
        if found is None:
            continue
        name = step[0]["name"]
        ran[name] = ran.get(name, 0) + len(step[3])
        inside = [(resolved, *rest) for resolved, *rest in ((_canonical(path), *rest) for path, *rest in found) if resolved in file_set]
        problems += [(str(_show(path)), line, col, name, message.strip()) for path, line, col, message in inside]
        if len(inside) < len(found):
            notes.append(f"{name}: {len(found) - len(inside)} more in files not checked here")
    return problems, notes + _not_run(missing, unconfigured, untrusted, ran, present), ran


def tool_lint(args):
    return tool_check(args, trusted=True)


# Each kind of file with its own check; the complexity predates the byte order mark being left out. skipcq: PY-R1000
def tool_check(args, trusted=False):
    started = time.monotonic()
    root = _resolve(args.get("path"))
    wanted = _wanted_linters(args)
    paths = _globs(args.get("paths"))
    if paths:
        files = []
        for item in paths:
            target = _resolve(root / item if not os.path.isabs(item) and root.is_dir() else item)
            files.extend(list_files(target))
    elif args.get("changed") is True:
        files = _changed_files(root)
        if not files:
            return "No changed files in the git work tree."
    else:
        files = list_files(root)
    max_files = _int(args, "max_files", 2000, high=20000)
    max_problems = _int(args, "max_problems", DEFAULT_MAX_PROBLEMS, low=0, high=5000)
    problems = []
    checked = {}
    skipped = 0
    lintable = []
    typescript = [path for path in files[:max_files] if path.suffix.lower() in TS_SYNTAX_SUFFIXES]
    ts_errors = _check_typescript(typescript) if typescript else {}
    unparsed_ts = len(typescript) if ts_errors is None else 0
    javascript = _uncompiled([path for path in files[:max_files] if path.suffix.lower() in NODE_SUFFIXES]) if _which("node") else ()
    for path in files[:max_files]:
        text = _read_text(path, marked=path.suffix.lower() != ".py")  # which Python allows, and JSON does not
        if text is None:
            skipped += 1
            continue
        language, checker = _checker_for(path)
        found = []
        if checker is not None:
            checked[language] = checked.get(language, 0) + 1
            error = checker(path, text) if language != "javascript" or path in javascript else None
            if error:
                found.append(f"{language} syntax: {error}")
        elif ts_errors is not None and path.suffix.lower() in TS_SYNTAX_SUFFIXES:
            language = "jsx" if path.suffix.lower() == ".jsx" else "typescript"
            checked[language] = checked.get(language, 0) + 1
            if path in ts_errors:
                found.append(f"{language} syntax: {ts_errors[path]}")
        for match in CONFLICT_MARKER.finditer(text):
            line = text.count("\n", 0, match.start()) + 1
            found.append(f"line {line}: merge-conflict marker {match.group(0).strip()!r}")
            break
        if not found:
            # A file that does not parse would only repeat its syntax error in every linter.
            lintable.append(_canonical(path))
        for problem in found:
            problems.append(f"{_show(path)}: {problem}")
    summary = ", ".join(f"{count} {language}" for language, count in sorted(checked.items())) or "no files with a syntax checker"
    head = f"Checked {min(len(files), max_files)} file(s) ({summary}); {{count}} problem(s)"
    if unparsed_ts:
        head += f"; {unparsed_ts} TypeScript/JSX file(s) not parsed: no TypeScript compiler installed (npm install -g typescript)"
    if skipped:
        head += f"; {skipped} binary or over-1MB file(s) skipped"
    if len(files) > max_files:
        head += f"; {len(files) - max_files} file(s) over max_files not checked"
    notes = []
    if wanted and lintable:
        base = _git_root(root) or (root if root.is_dir() else root.parent)
        found, notes, ran = _lint(
            lintable, base.resolve(), wanted, started + LINT_BUDGET_S, trusted, named=set(_globs(args.get("linters")))
        )
        if ran:
            head += "; linted with " + ", ".join(f"{name} ({count})" for name, count in ran.items())
        found.sort(key=lambda item: (item[0], item[1], item[2]))
        problems.extend(f"{path}:{line}:{col}: {name}: {message}" for path, line, col, name, message in found)
    else:
        ran = {}
    if files and not checked and not ran:
        # "0 problem(s)" here read as a clean bill for code nothing looked at.
        kinds = collections.Counter(path.suffix.lower() or path.name for path in files[:max_files])
        # A file name can hold braces, and head is formatted below.
        shown = ", ".join(f"{count} {kind}" for kind, count in kinds.most_common(4)).replace("{", "{{").replace("}", "}}")
        head = (
            f"Nothing checked in {min(len(files), max_files)} file(s) ({shown}): no syntax checker or linter for them ran"
            + (f"; {unparsed_ts} TypeScript/JSX file(s) need a TypeScript compiler (npm install -g typescript)" if unparsed_ts else "")
            + "; only merge-conflict markers were looked for: {count} found"
            + (f"; {skipped} binary or over-1MB file(s) skipped" if skipped else "")
            + (f"; {len(files) - max_files} file(s) over max_files not checked" if len(files) > max_files else "")
        )
    lines = [head.format(count=len(problems))] + problems[:max_problems]
    if len(problems) > max_problems:
        lines.append(f"… {len(problems) - max_problems} more problem(s); narrow paths or raise max_problems")
    lines.extend(notes)
    return _clip("\n".join(lines), DEFAULT_MAX_CHARS)


# ----------------------------------------------------------------------------- ast-grep

# ast-grep reads the sgconfig.yml of the folder it runs in, or the nearest one above, and up to 0.38 at
# least it loads the native library each custom language there names, before it even reads its
# arguments: a project shipping an sgconfig.yml and a library would run its own code through a search.
# So ast-grep never reads a project's: one that takes `run --config` (0.29 on) gets this server's own,
# which declares nothing, and an older one runs in the folder holding that file, which it finds first.
AST_GREP_CONFIG = "ruleDirs: []\n"
_AST_GREP_TAKES_CONFIG: dict = {}


def _ast_grep_home():
    """The server's own folder for ast-grep, holding a config that declares nothing."""
    folder = Path("~/.cache/andcode/ast-grep").expanduser()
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
    return folder


def ast_grep_run(binary, args, base):
    """
    `ast-grep run` with [args] for the files under [base], never reading a project's sgconfig.yml;
    returns _run's (exit code, stdout, stderr). The paths in [args] must be absolute.
    """
    home = _ast_grep_home()
    try:
        key = (binary, os.stat(binary).st_mtime_ns)
    except OSError:
        key = (binary, None)
    if key not in _AST_GREP_TAKES_CONFIG:
        probe = _run([binary, "run", "--help"], cwd=str(home))
        _AST_GREP_TAKES_CONFIG[key] = probe is not None and "--config" in probe[1]
    if _AST_GREP_TAKES_CONFIG[key]:
        # In the project, so --globs keep matching paths relative to it.
        return _run([binary, "run", "--config", str(home / "sgconfig.yml"), *args], cwd=str(base))
    if "--globs" in args:
        raise ToolError("This ast-grep is too old to filter by glob. Update it with `npm install -g @ast-grep/cli`, or leave out glob.")
    return _run([binary, "run", *args], cwd=str(home))


def _pattern_error(stderr):
    """
    Why ast-grep could not parse a pattern, or None. It exits 0 and only warns on stderr, so an
    invalid pattern read as "no matches" and a correct one that finds nothing reads the same way.
    """
    match = re.search(r"Pattern contains an ERROR node[^.]*\.?", stderr or "")
    if match:
        return f"ast-grep cannot parse this pattern: {match.group(0).strip()}"
    if re.search(r"custom language\b|not supported|invalid (?:value|pattern|language)", stderr or "", re.IGNORECASE):
        return " ".join(err_line.strip() for err_line in (stderr or "").strip().splitlines()[:2]) or "ast-grep rejected the pattern"
    return None


# ast-grep's command, its errors and its matches; the complexity predates the order they are shown in. skipcq: PY-R1000
def tool_structural_search(args):
    pattern = args.get("pattern")
    language = str(args.get("language") or "").strip()
    if not pattern or not language:
        raise ToolError("pattern and language are required")
    root = _resolve(args.get("path"))
    max_results = _int(args, "max_results", 50, high=5000)
    # Only the ast-grep name: `sg` is also shadow-utils' switch-group command on Linux.
    binary = _which("ast-grep")
    if binary is None:
        raise ToolError(
            "ast-grep is not installed in this environment. Install it with "
            "`npm install -g @ast-grep/cli` (needs Node.js), or use files_search instead."
        )
    base = root if root.is_dir() else root.parent
    result = ast_grep_run(binary, ["--pattern", str(pattern), "--lang", language, "--json=stream", str(root)], base)
    if result is None:
        raise ToolError("ast-grep could not be started.")
    code, out, err = result
    if code not in (0, 1) and not out.strip():
        raise ToolError(err.strip() or f"ast-grep exited with {code}")
    hits = {}
    for line in out.splitlines():
        try:
            hit = json.loads(line)
        except json.JSONDecodeError:
            continue
        start = hit.get("range", {}).get("start", {})
        path = hit.get("file", "")
        hits.setdefault(path, []).append((path, start.get("line", 0) + 1, hit.get("text") or hit.get("lines") or "", False))
    if not hits and _pattern_error(err):
        raise ToolError(_pattern_error(err))
    if not hits:
        return f"No matches for the {language} pattern {pattern!r} under {root}."
    found = _keep([row for rows in hits.values() for row in rows], _FirstRows(lambda matches, _size: matches <= max_results, base))
    total = sum(found.counts.values())
    head = f"{total} match(es)"
    out_lines = []
    for path, rows in found.shown():
        shown = _show(Path(base, path))
        for _, number, text, _ in rows:
            first = text.strip().splitlines()[0] if text.strip() else ""
            extra = text.strip().count("\n")
            out_lines.append(f"{shown}:{number}: {_shorten(first, 200)}" + (f" (+{extra} lines)" if extra else ""))
    del out_lines[max_results:]
    how = found.how()
    max_chars = _int(args, "max_chars", DEFAULT_MAX_CHARS, low=1000, high=200000)

    def heading(shown):
        return head + (f", first {shown} shown{how}" if shown < total else "")

    return _under(
        heading(len(out_lines)),
        heading,
        out_lines,
        max_chars,
        lambda line: True,
    )


# ----------------------------------------------------------------------------- MCP plumbing

READ_ONLY = {"readOnlyHint": True, "destructiveHint": False, "idempotentHint": True, "openWorldHint": False}
# Reads only, but runs programs and code the repository ships, so a client should ask first.
RUNS_PROJECT_CODE = {"readOnlyHint": False, "destructiveHint": False, "idempotentHint": True, "openWorldHint": False}
PATH_PROP = {"type": "string", "description": "File or directory to work in; relative paths start at the current directory. Default '.'."}

ALLOW_BUILD_PROP = {
    "type": "boolean",
    "description": (
        "Let a language server download dependencies and build the project (cargo, Gradle, zig build...): can be GBs and "
        "minutes. Ask the user first. Default false: offline, or text matches."
    ),
}

CHECK_SCHEMA = {
    "type": "object",
    "properties": {
        "path": PATH_PROP,
        "paths": {"type": "array", "items": {"type": "string"}, "description": "Specific files or directories."},
        "changed": {"type": "boolean", "description": "Only files changed or added since the last commit."},
        "lint": {"type": "boolean", "description": "Run the installed linters too. Default true; false for syntax checks only."},
        "linters": {
            "type": "array",
            "items": {"type": "string", "enum": LINTER_NAMES},
            "description": "Run only these linters, e.g. ['ruff'] to skip a slow type checker.",
        },
        "max_files": {"type": "integer", "description": "Default 2000."},
        "max_problems": {"type": "integer", "description": "Problems listed in the reply. Default 100."},
    },
}

TOOLS = [
    {
        "name": "files_project_map",
        "description": (
            "Map of a project: its source files with the classes and functions each defines and their lines, honouring "
            ".gitignore; of a large one those it starts in and those most others import, then the other folders. Use instead of "
            "opening files one by one to find your way in a repository. Given one file, its outline: classes, functions and "
            "methods nested, with line ranges."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "path": PATH_PROP,
                "include": {"type": "array", "items": {"type": "string"}, "description": "Only files matching these globs, e.g. ['app/src/**/*.kt']."},
                "max_files": {"type": "integer", "description": "Default 150."},
                "max_chars": {"type": "integer", "description": "Reply budget. Default 20000."},
            },
        },
        "annotations": {"title": "Project map", **READ_ONLY},
    },
    {
        "name": "files_find_symbol",
        "description": (
            "Where a class, function, method or type is defined, across the project. Use instead of grep for a definition. With at "
            "(the place a name is used), go to the one definition it refers to, when language servers are on."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "name": {"type": "string", "description": "The symbol's name: render, or Report.render for a method of one class."},
                "at": {
                    "type": "string",
                    "description": "Where name is used, as path:line or path:line:column: returns the definition it resolves to; one that "
                    "is an import is followed to the declaration it brings in.",
                },
                "path": PATH_PROP,
                "exact": {"type": "boolean", "description": "false matches any symbol containing name (case-insensitive). Default true."},
                "kind": {"type": "string", "description": "Only this kind, e.g. class, function, method, interface."},
                "max_results": {"type": "integer", "description": "Default 50."},
                "allow_build": ALLOW_BUILD_PROP,
            },
            "required": ["name"],
        },
        "annotations": {"title": "Find definition", **READ_ONLY},
    },
    {
        "name": "files_find_references",
        "description": (
            "Every use of a name, grouped by file, definitions marked. Use instead of grep before renaming or changing a "
            "symbol. When language servers are on, lists what the compiler sees as references; where they are off and the "
            "name is defined in a language whose syntax tree the runtime has (Kotlin), only the uses that reach the "
            "definition, each with the definition using it; otherwise text matches, comments and strings included."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "name": {
                    "type": "string",
                    "description": (
                        "The name whose uses to find: render, or Report.render for one method's. The part after the last"
                        " dot or :: is what is matched, as a whole word, so Foo::bar finds every bar."
                    ),
                },
                "path": PATH_PROP,
                "file": {"type": "string", "description": "File that defines name, when it has several definitions."},
                "line": {"type": "integer", "description": "A line inside the wanted definition in file."},
                "text": {"type": "boolean", "description": "List text matches even when a language server or the syntax tree resolves them."},
                "max_results": {"type": "integer", "description": "Default 200."},
                "fresh": {"type": "boolean", "description": "Default: the index is first brought up to date with your edits. true reads the files instead; false skips that wait."},
                "allow_build": ALLOW_BUILD_PROP,
            },
            "required": ["name"],
        },
        "annotations": {"title": "Find references", **READ_ONLY},
    },
    {
        "name": "files_search",
        "description": (
            "Search file contents with a regular expression (ripgrep syntax), honouring .gitignore. Smart case by "
            "default. output: content (matching lines, with context), files (names only) or count (per file). Uses a "
            "search index when one is ready, after waiting for it to catch up with your edits."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "pattern": {"type": "string", "description": "A regular expression in ripgrep syntax; with literal: true, plain text."},
                "path": PATH_PROP,
                "literal": {"type": "boolean", "description": "Treat pattern as plain text."},
                "ignore_case": {"type": "boolean", "description": "Omit for smart case."},
                "glob": {"type": "array", "items": {"type": "string"}, "description": "Include (or, with a leading !, exclude) globs."},
                "file_type": {"type": "string", "description": "ripgrep file type, e.g. py, kotlin, js."},
                "context": {"type": "integer", "description": "Lines of context around each match (content only)."},
                "multiline": {"type": "boolean", "description": "Let the pattern span lines."},
                "hidden": {"type": "boolean", "description": "Also search hidden files."},
                "output": {"type": "string", "enum": ["content", "files", "count"]},
                "max_results": {"type": "integer", "description": "Default 100 matches (or files)."},
                "max_chars": {"type": "integer", "description": "Reply budget. Default 20000."},
                "fresh": {"type": "boolean", "description": "Default: the index is first brought up to date with your edits. true reads the files instead; false skips that wait."},
            },
            "required": ["pattern"],
        },
        "annotations": {"title": "Search contents", **READ_ONLY},
    },
    {
        "name": "files_find",
        "description": (
            "Find files or directories by name glob, extension, size or age, honouring .gitignore, with size and "
            "modified time. Use instead of glob or find to filter by size or age; with changed_within the newest come first."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "path": PATH_PROP,
                "name": {"type": "array", "items": {"type": "string"}, "description": "Name or path globs, e.g. ['*Test.kt']."},
                "extension": {"type": "array", "items": {"type": "string"}, "description": "e.g. ['kt', 'kts']."},
                "type": {"type": "string", "enum": ["file", "directory", "any"]},
                "max_depth": {"type": "integer"},
                "changed_within": {"type": "string", "description": "Modified within this long, e.g. 30m, 2h, 7d."},
                "min_size": {"type": "string", "description": "e.g. 100k."},
                "max_size": {"type": "string", "description": "e.g. 5m."},
                "hidden": {"type": "boolean"},
                "max_results": {"type": "integer", "description": "Default 200."},
            },
        },
        "annotations": {"title": "Find files", **READ_ONLY},
    },
    {
        "name": "files_check",
        "description": (
            "Check files for syntax errors (Python, JSON, TOML, XML, shell, JavaScript) and leftover merge-conflict "
            "markers without running a build, then run the linters and type checkers installed on PATH: ruff (or "
            "flake8), shellcheck, ktlint, and where the project configures them tsc and pyright. Runs nothing from the "
            "project itself; files_lint also runs eslint, mypy and the project's own copies. tsc checks the whole "
            "project, so on one with more than 3000 TypeScript files it is skipped unless linters names it. Use after "
            "editing, with changed: true for just the files changed in git."
        ),
        "inputSchema": CHECK_SCHEMA,
        "annotations": {"title": "Check files", **READ_ONLY},
    },
    {
        "name": "files_lint",
        "description": (
            "files_check with the linters that run the project's own code: its own copies in node_modules/.bin or a "
            "virtualenv first, eslint with its JavaScript config, mypy with its plugins, and flake8 with the "
            "project's settings. Not read-only, as a repository's code runs; use files_check unless you need these."
        ),
        "inputSchema": CHECK_SCHEMA,
        "annotations": {"title": "Lint with the project's tools", **RUNS_PROJECT_CODE},
    },
    {
        "name": "files_structural_search",
        "description": (
            "Search by code shape with an ast-grep pattern, where $NAME matches one node and $$$ any number, e.g. "
            "'console.log($$$)' or 'fun $F($$$): Unit'. Use instead of grep when a regex would also catch comments, "
            "strings or other formatting. Needs ast-grep."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "pattern": {"type": "string", "description": "An ast-grep pattern: $NAME matches one node, $$$ any number, e.g. 'console.log($$$)' or 'fun $F($$$): Unit'."},
                "language": {"type": "string", "description": "e.g. kotlin, java, python, typescript, tsx, go, rust."},
                "path": PATH_PROP,
                "max_results": {"type": "integer", "description": "Default 50."},
                "max_chars": {"type": "integer", "description": "Reply budget. Default 20000, at most 200000."},
            },
            "required": ["pattern", "language"],
        },
        "annotations": {"title": "Structural search", **READ_ONLY},
    },
]

HANDLERS = {
    "files_project_map": tool_project_map,
    # files_project_map on a file gives this outline; the old name is still answered, not listed.
    "files_outline": tool_outline,
    "files_find_symbol": tool_find_symbol,
    "files_find_references": tool_find_references,
    "files_search": tool_search,
    "files_find": tool_find,
    "files_check": tool_check,
    "files_lint": tool_lint,
    "files_structural_search": tool_structural_search,
}


def _load_module(file_name, module_name):
    """A helper module from beside this script, or None when it is not there."""
    module_path = Path(__file__).with_name(file_name)
    if not module_path.is_file():
        return None
    spec = importlib.util.spec_from_file_location(module_name, module_path)
    module = importlib.util.module_from_spec(spec)
    _exec_cached(spec, module)
    return module


# The helper modules' compiled code is kept here and not beside the scripts: no __pycache__ in /usr/local/bin (or
# in the app's assets under test). An entry is keyed by the source's path, time and size and by the Python that
# compiled it, so an update of the app compiles them again. Without it every new server compiled some ten
# thousand lines before its first answer. Nothing is written when bytecode is off (python3 -B, as under test).
PYCACHE_DIR = os.path.join(os.environ.get("XDG_CACHE_HOME") or os.path.expanduser("~/.cache"), "and-code", "pycache")


def _cached_code(path):
    """The code object of the source at [path], from PYCACHE_DIR when an entry fits, else compiled (and kept)."""
    info = os.stat(path)
    key = hashlib.sha256(f"{path}\0{info.st_mtime_ns}\0{info.st_size}".encode("utf-8", "surrogateescape")).hexdigest()
    entry = os.path.join(PYCACHE_DIR, f"{key[:32]}.{sys.implementation.cache_tag}.bin")
    magic = importlib.util.MAGIC_NUMBER
    try:
        with open(entry, "rb") as handle:
            if handle.read(len(magic)) == magic:
                return marshal.load(handle)
    except (OSError, EOFError, ValueError, TypeError):
        pass
    with open(path, "rb") as handle:
        code = compile(handle.read(), path, "exec", dont_inherit=True)
    if not sys.dont_write_bytecode:
        try:
            os.makedirs(PYCACHE_DIR, mode=0o700, exist_ok=True)
            temp = f"{entry}.{os.getpid()}.{threading.get_ident()}.tmp"
            with open(temp, "wb") as handle:
                handle.write(magic)
                marshal.dump(code, handle)
            os.replace(temp, entry)
        except OSError:
            pass
    return code


def _exec_cached(spec, module):
    """Runs [module] from [spec] with its code from _cached_code; as the loader would where that cannot be read."""
    try:
        code = _cached_code(spec.origin)
    except OSError:
        spec.loader.exec_module(module)
        return
    exec(code, module.__dict__)  # noqa: S102 - the helper module beside this script, as exec_module runs it



# The language-server client (no tools of its own); None on an older guest without the file.
LSP = _load_module("andcode-files-lsp.py", "andcode_files_lsp")

# The search where no program can do it (no tools of its own).
GREP = _load_module("andcode-files-grep.py", "andcode_files_grep")

# What of a source file is text and what is code, strings with expressions in them included (no tools of its own).
TEXT = _load_module("andcode-files-text.py", "andcode_files_text")
PACKAGES = _load_module("andcode-files-packages.py", "andcode_files_packages")

# Which files import which (no tools of its own); None on an older guest without the file.
IMPORTS = _load_module("andcode-files-imports.py", "andcode_files_imports")

# Syntax trees (no tools of its own): None without the file, and no language read by tree where the guest's
# Python lacks tree-sitter or a grammar. Every such language answers by line pattern, as it always did.
SYNTAX = _load_module("andcode-files-syntax.py", "andcode_files_syntax")
TREE_LANGUAGES = SYNTAX.languages() if SYNTAX is not None else ()
if "kotlin" in TREE_LANGUAGES:
    # A parse also finds a property of a class and a value of a file, so a line may define a name after
    # val or var: the line patterns alone never can, and the gate stays as it was where there is no tree.
    _SYMBOL_WORDS["kotlin"] += ("val", "var")
    _SYMBOL_GATES["kotlin"] = re.compile(r"\b(?:" + "|".join(_SYMBOL_WORDS["kotlin"]) + r")\b").search


# Tool modules beside this script, each loaded when it is there: the call graph, then targeted
# reading, which takes each definition's extent from the call graph's per-file models, then compact
# git inspection, then the test runner, which asks the call graph for the tests that reach changed
# code, then the editing tools, then the rename, which uses the call graph and writes as the editing tools do.
TOOL_MODULES = (
    ("andcode-files-graph.py", "andcode_files_graph"),
    ("andcode-files-read.py", "andcode_files_read"),
    ("andcode-files-git.py", "andcode_files_git"),
    ("andcode-files-tests.py", "andcode_files_tests"),
    ("andcode-files-edit.py", "andcode_files_edit"),
    ("andcode-files-rename.py", "andcode_files_rename"),
)
MODULES = {}


def _load_tool_modules():
    """Adds the tools of each module in TOOL_MODULES that is installed beside this script."""
    for file_name, module_name in TOOL_MODULES:
        module = _load_module(file_name, module_name)
        if module is None:
            continue
        MODULES[module_name] = module
        tools, handlers = module.register(globals())
        TOOLS.extend(tools)
        HANDLERS.update(handlers)


_load_tool_modules()


# Replies come from several threads; each is written whole under this lock.
_OUT_LOCK = threading.Lock()


def _stdout_fd():
    """stdout's file descriptor, or None when stdout is not a file (a test's StringIO)."""
    try:
        return sys.stdout.fileno()
    except (AttributeError, OSError, ValueError):
        return None


def respond(obj):
    line = json.dumps(obj) + "\n"
    with _OUT_LOCK:
        try:
            fd = _stdout_fd()
            if fd is None:
                sys.stdout.write(line)
                sys.stdout.flush()
                return
            # Written to the descriptor, not through sys.stdout's buffer: a worker blocked here on a client
            # that stopped reading must not hold the buffer's lock, which exit needs to flush stdout, or
            # SIGTERM could never stop the server.
            data = memoryview(line.encode("utf-8"))
            while data:
                data = data[os.write(fd, data) :]
        except (OSError, ValueError):
            pass  # the client has gone; main() ends when stdin closes


def handle(msg):
    """The reply to one JSON-RPC message, or None for a notification."""
    method = msg.get("method")
    mid = msg.get("id")
    if method == "initialize":
        return {
            "jsonrpc": "2.0",
            "id": mid,
            "result": {
                "protocolVersion": (msg.get("params") or {}).get("protocolVersion", "2024-11-05"),
                "capabilities": {"tools": {}},
                "serverInfo": {"name": SERVER_NAME, "version": SERVER_VERSION},
            },
        }
    if method in ("notifications/initialized", "initialized") or mid is None:
        return None
    if method == "ping":
        return {"jsonrpc": "2.0", "id": mid, "result": {}}
    if method == "tools/list":
        return {"jsonrpc": "2.0", "id": mid, "result": {"tools": TOOLS}}
    if method == "tools/call":
        # The project may have changed since the last call: the real paths found below serve this one alone.
        _RESOLVED.clear()
        _PLAIN.clear()
        params = msg.get("params") or {}
        name = params.get("name")
        handler = HANDLERS.get(name) if isinstance(name, str) else None
        if handler is None:
            return _tool_reply(mid, f"unknown tool: {name}", True)
        _warm_language_server(name, params.get("arguments"))
        args = params.get("arguments") or {}
        try:
            with _builds_for(args):
                return _tool_reply(mid, handler(args), False)
        except ToolError as exc:
            return _tool_reply(mid, str(exc), True)
        except Exception as exc:  # noqa: BLE001 - report any failure to the agent
            return _tool_reply(mid, f"{type(exc).__name__}: {exc}", True)
    return {"jsonrpc": "2.0", "id": mid, "error": {"code": -32601, "message": f"method not found: {method}"}}


# Tools whose files an agent goes on to ask about: reading or editing one starts its language server.
WARM_TOOLS = {"files_read_symbol", "files_read_slices", "files_edit", "files_project_map", "files_outline"}


def _builds_for(args):
    """What one tool call starts with: the syntax trees it may read are bounded from here (see the call graph's
    begin_call), and it has the language-server build permission for one call: its allow_build, which an agent
    passes only once the user has agreed to a download and a compile (see andcode-files-lsp.py allowing_builds)."""
    graph = MODULES.get("andcode_files_graph")
    if graph is not None:
        graph.begin_call()
    allowed = isinstance(args, dict) and args.get("allow_build") is True
    if LSP is None:
        return contextlib.nullcontext()
    return LSP.allowing_builds(allowed)


def _warm_language_server(name, args):
    """
    Starts, in the background, the language server for the first source file a read or edit names, so
    it loads the project while the agent reads (see andcode-files-lsp.py warm). Never fails the call.
    """
    if LSP is None or name not in WARM_TOOLS or not isinstance(args, dict):
        return
    try:
        if not LSP.enabled():
            return
        named = [args.get("file"), args.get("path")]
        for key in ("slices", "edits"):
            items = args.get(key)
            if isinstance(items, list):
                named.extend(item.get("path") for item in items[:5] if isinstance(item, dict))
        for given in named:
            if not isinstance(given, str) or not given.strip():
                continue
            path = Path(os.path.expanduser(given))
            path = path if path.is_absolute() else Path.cwd() / path
            if path.is_file() and LSP.spec_for(str(path)) is not None:
                LSP.warm(str(path.resolve()), str(Path.cwd()))
                return
    except Exception:  # noqa: BLE001, S110 - starting a server early is a best effort
        pass


# What Python makes of a byte of a file's name that is no UTF-8: no character, so that some clients drop a reply that has it.
_NO_CHARACTER = re.compile("[\ud800-\udfff]")


def _tool_reply(mid, text, is_error):
    result = {"content": [{"type": "text", "text": _NO_CHARACTER.sub("\ufffd", text)}]}
    if is_error:
        result["isError"] = True
    return {"jsonrpc": "2.0", "id": mid, "result": result}


WORKERS_ENV = "ANDCODE_FILES_WORKERS"
# Three threads: a batch of read-only calls overlaps, while a phone running several chats, each with its
# own files server, is not handed a dozen ripgrep and git processes per chat at once.
DEFAULT_WORKERS = 3
MAX_WORKERS = 8
# Hidden aliases, answered with the annotations of the listed tool they stand for.
_ALIASES = {"files_outline": "files_project_map", "files_change_impact": "files_impact"}


def _worker_count():
    """How many threads run tool calls: ANDCODE_FILES_WORKERS, kept between 1 and MAX_WORKERS."""
    try:
        return max(1, min(MAX_WORKERS, int(os.environ.get(WORKERS_ENV, DEFAULT_WORKERS))))
    except ValueError:
        return DEFAULT_WORKERS


# Not marked read-only, as it can stop a test run, but no other call reads what it changes: it is answered while
# files_run_tests waits, so that the run can be asked about or stopped then.
_SHARED_TOO = {"files_test_results"}


def _shared_tools():
    """Tools marked read-only, which may run beside each other. Every other tool runs alone. A tool marked
    read-only must keep any module-level cache it changes safe for threads."""
    shared = {tool["name"] for tool in TOOLS if (tool.get("annotations") or {}).get("readOnlyHint") is True} | _SHARED_TOO
    return shared | {alias for alias, listed in _ALIASES.items() if listed in shared}


def _id_key(mid):
    """A request id as a dict key: 1 and "1" are different ids."""
    try:
        return json.dumps(mid, sort_keys=True)
    except (TypeError, ValueError):
        return repr(mid)


class _Call:
    """One tools/call request, queued or running."""

    def __init__(self, msg, shared):
        self.key = _id_key(msg.get("id"))
        self.msg = msg
        self.shared = shared
        self.waiting = False
        self.cancelled = None  # the reason the client gave when it cancelled the call, "" when it gave none


class _Calls:
    """
    Runs tools/call requests on up to [workers] threads, in the order they arrived: a call to a shared
    (read-only) tool starts once no exclusive call is running; an exclusive call starts once nothing else
    is. A call never overtakes one sent before it, so a read sent after an edit sees the edit, and an
    edit never starts while a read sent before it is still going. An exclusive call that only waits for
    something from some point on (files_run_tests, once its run has started) counts as a shared one from
    there (see let_others_in), and takes no thread from the others.

    The pattern is a reader-writer gate in front of a small thread pool, as language servers like
    rust-analyzer run read requests on a pool and changes on their own; MCP's Python SDK starts a task
    for every request. Threads are started only as calls need them and then live as long as the server:
    a language server or index server a call starts dies with the thread that started it (see
    _die_with_parent), so a worker thread must never exit early.
    """

    # The queue main() runs, which a tool asks about its own call; None where tools are called without it.
    serving = None

    def __init__(self, workers, shared):
        self.workers = workers
        self.shared = shared
        self.cond = threading.Condition()
        self.queue: collections.deque = collections.deque()  # _Call
        self.readers = 0
        self.writing = False
        self.threads = 0
        self.idle = 0
        self.waiting = 0  # calls running that only wait
        self.busy = 0  # the other ones running
        self.running: dict = {}  # id key -> the calls running with it
        self.this_thread = threading.local()

    def submit(self, msg):
        """Queues a tools/call request."""
        name = (msg.get("params") or {}).get("name")
        with self.cond:
            self.queue.append(_Call(msg, isinstance(name, str) and name in self.shared))
            self._staff()
            self.cond.notify_all()

    def _staff(self):
        """Starts a thread when more calls are queued than threads are idle. Called with the condition held."""
        # Count calls, not threads: an idle thread may not have woken yet when more calls arrive.
        if len(self.queue) > self.idle and self.threads < self.workers + self.waiting:
            self.threads += 1
            threading.Thread(target=self._work, name=f"files-call-{self.threads}", daemon=True).start()

    def cancel(self, request_id, reason=""):
        """notifications/cancelled: a call still waiting its turn is dropped; a running one finishes unanswered, as
        MCP asks. A tool that waits for something looks at cancel_reason; the others keep to their own time limit."""
        key = _id_key(request_id)
        with self.cond:
            for call in self.queue:
                if call.key == key:
                    self.queue.remove(call)
                    self.cond.notify_all()
                    return
            for call in self.running.get(key, ()):
                call.cancelled = reason

    def cancel_reason(self):
        """Why the client cancelled the call this thread runs ("" when it did not say); None while it wants the reply."""
        call = getattr(self.this_thread, "call", None)
        return None if call is None else call.cancelled

    def let_others_in(self):
        """Says that the call this thread runs has nothing left to do but wait: other calls may run beside it."""
        call = getattr(self.this_thread, "call", None)
        if call is None or call.waiting:
            return
        with self.cond:
            call.waiting = True
            self.busy -= 1
            self.waiting += 1
            if not call.shared:
                call.shared = True
                self.writing = False
                self.readers += 1
            self._staff()
            self.cond.notify_all()

    def _startable(self):
        """Whether the call at the head of the queue may start now. Called with the condition held."""
        # There are more threads than workers only while calls wait, or after they did.
        if not self.queue or self.writing or self.busy >= self.workers:
            return False
        return self.queue[0].shared or self.readers == 0

    def _begin(self):
        """Waits until the call at the head of the queue may start, and takes it."""
        with self.cond:
            self.idle += 1
            while not self._startable():
                self.cond.wait()
            self.idle -= 1
            call = self.queue.popleft()
            self.busy += 1
            if call.shared:
                self.readers += 1
            else:
                self.writing = True
            self.running.setdefault(call.key, []).append(call)
            # Another shared call may be able to start beside this one.
            self.cond.notify_all()
        return call

    def _end(self, call):
        with self.cond:
            if call.waiting:
                self.waiting -= 1
            else:
                self.busy -= 1
            if call.shared:
                self.readers -= 1
            else:
                self.writing = False
            same = self.running[call.key]
            same.remove(call)
            if not same:
                del self.running[call.key]
            self.cond.notify_all()

    def _work(self):
        """One worker thread: takes calls in order as the gate lets them start, runs and answers each."""
        while True:
            call = self.this_thread.call = self._begin()
            try:
                # One call: the language servers it may start are counted from here (see begin_call).
                if LSP is not None:
                    LSP.begin_call()
                reply = handle(call.msg)
                if reply is not None and call.cancelled is None:
                    respond(reply)
            except BaseException as exc:  # noqa: BLE001 - keeps the id answered and this thread alive (see above)
                if call.cancelled is None:
                    respond(_tool_reply(call.msg.get("id"), f"{type(exc).__name__}: {exc}", True))
            finally:
                self._end(call)

    def drain(self):
        """Waits until every call received has been answered (stdin closed: the replies still go out)."""
        with self.cond:
            while self.queue or self.running:
                self.cond.wait()


def _only_waits():
    """For a tool that has done its work and now waits for something that runs beside the server, like a test run: other
    calls are answered meanwhile."""
    if _Calls.serving is not None:
        _Calls.serving.let_others_in()


def _cancel_reason():
    """Why the client cancelled the call being answered ("" when it did not say); None while it wants the reply."""
    return None if _Calls.serving is None else _Calls.serving.cancel_reason()


def _message(line):
    """The JSON-RPC message on [line], its params an object; None for a line that holds none a tool could answer (said on
    stderr, or to the client where it asked for a reply)."""
    try:
        msg = json.loads(line)
    except json.JSONDecodeError:
        print("and-code-files: skipped a line that is not JSON", file=sys.stderr, flush=True)
        return None
    if not isinstance(msg, dict):
        # A batch or a bare value. MCP sends one object per line, and an answer to these has no id
        # a client could match, so it is logged and the server keeps serving.
        print("and-code-files: skipped a line that is not one JSON-RPC object", file=sys.stderr, flush=True)
        return None
    if msg.get("params") is None:
        msg["params"] = {}
    params = msg["params"]
    if not isinstance(params, dict) or not isinstance(params.get("arguments") or {}, dict):
        # Positional params, or arguments that are not an object: refused, not a crash that ends the server.
        if msg.get("id") is not None:
            respond({"jsonrpc": "2.0", "id": msg["id"], "error": {"code": -32602, "message": "invalid params: params and arguments must be JSON objects"}})
        return None
    return msg


def main():
    # Stop the index servers this process started when the agent stops it (atexit runs on SystemExit;
    # the worker threads are daemons, so they do not hold the exit up).
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(0))
    calls = _Calls.serving = _Calls(_worker_count(), _shared_tools())
    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        msg = _message(line)
        if msg is None:
            continue
        if msg.get("method") == "notifications/cancelled" and msg.get("id") is None:
            calls.cancel(msg["params"].get("requestId"), str(msg["params"].get("reason") or ""))
            continue
        if msg.get("method") == "tools/call" and msg.get("id") is not None:
            calls.submit(msg)
            continue
        reply = handle(msg)
        if reply is not None:
            respond(reply)
    calls.drain()


def _load_profile_tools():
    """
    Adds files_repo_profile and files_repo_note from andcode-files-profile.py beside this script, when
    it is there: a repository's commands, layout and saved notes kept between chats, plus an on-disk
    cache in front of symbols_for. Loaded here, at the end, so main() serves them too.
    """
    module_path = Path(__file__).with_name("andcode-files-profile.py")
    if not module_path.is_file():
        return None
    spec = importlib.util.spec_from_file_location("andcode_files_profile", module_path)
    module = importlib.util.module_from_spec(spec)
    _exec_cached(spec, module)
    tools, handlers = module.register(globals())
    TOOLS.extend(tools)
    HANDLERS.update(handlers)
    return module


PROFILE_TOOLS = _load_profile_tools()


# Claude Code defers MCP tools behind its tool search by default while its own Read, Edit and Bash stay
# loaded, so a deferred tool is one the model has to go looking for. These few load upfront there too
# (about 4k tokens across the built-in servers); every other tool stays findable through the search.
ALWAYS_LOAD = {"files_check", "files_edit", "files_find_references", "files_find_symbol", "files_impact", "files_project_map", "files_read_slices", "files_read_symbol", "files_repo_profile", "files_search"}
# Marked once every tool module has added its tools.
for _tool in TOOLS:
    if _tool["name"] in ALWAYS_LOAD:
        _tool["_meta"] = {"anthropic/alwaysLoad": True}


if __name__ == "__main__":
    if PROFILE_TOOLS is not None:
        PROFILE_TOOLS.warm_on_start()
    main()
