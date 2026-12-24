"""Editing tools for the AndCode files server (stdlib only).

Loaded by andcode-files-mcp.py beside it, which passes its globals to register(). These are the
only tools of the server that write files:

- ``files_edit``: several old-text/new-text edits over one or more files in one call. Each edit
  that does not match exactly is retried with looser matching (trimmed lines, collapsed
  whitespace, shifted indentation, the whole text trimmed, first and last lines as anchors when the
  lines between are old text's own), and the edits are written
  all together or not at all.
- ``files_apply_patch``: a unified diff (as git diff or diff -u write it), placed by its text
  rather than its line numbers, so a hunk whose numbers or counts are off still applies where its
  text is in one place only; or a patch in the ``*** Begin Patch`` format OpenAI's models write, which
  has no line numbers. New and deleted files included; all or nothing.
- ``files_structural_replace``: an ast-grep pattern and rewrite, applied here from ast-grep's
  JSON so the change can be previewed as a diff first.
- ``files_rename_symbol``: a class, function or method renamed at its definition and at the uses
  the call graph (andcode-files-graph.py) ties to it, with doubtful uses listed, not changed.

Every tool returns a unified diff of what it changed (or, with dry_run, would change). Before
writing, each file is checked to be unchanged since it was read, and each is replaced atomically
(a temporary file renamed over it, keeping its mode); if any write fails, the files already
written are put back.

The loose matching in files_edit is adapted from opencode's edit tool
(https://github.com/anomalyco/opencode, packages/opencode/src/tool/edit.ts), itself drawn from
Cline's and gemini-cli's edit evaluations: five of its nine strategies, with the one that knows a
block by its first and last lines tried last instead of third, and taking only a block whose lines
are old text's own; "collapsed whitespace within lines" is this server's own. This is a Python rewrite, not a copy of that code. opencode is MIT licensed:

    Copyright (c) 2025 opencode

    Permission is hereby granted, free of charge, to any person obtaining a copy of this software
    and associated documentation files (the "Software"), to deal in the Software without
    restriction, including without limitation the rights to use, copy, modify, merge, publish,
    distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the
    Software is furnished to do so, subject to the following conditions:

    The above copyright notice and this permission notice shall be included in all copies or
    substantial portions of the Software.

    THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING
    BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND
    NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM,
    DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
    OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
"""

import bisect
import collections
import contextlib
import difflib
import heapq
import itertools
import json
import os
import re
import shutil
import stat
import tempfile
from pathlib import Path

S = None  # the files server's globals, set by register()

DEFAULT_DIFF_CHARS = 12000
MAX_EDIT_BYTES = 4_000_000
MAX_FILES = 300
# Lines shown of a block that starts and ends like old_text but differs inside, when nothing matched.
SHOWN_BLOCK_LINES = 40
# Blocks between two such lines that are looked at to find it: a file of nothing but `{` and `}` has millions.
ALIKE_BLOCKS = 100_000
WRITES = {"readOnlyHint": False, "destructiveHint": True, "idempotentHint": False, "openWorldHint": False}


class _Server:
    """The live globals of the files server, so a patched helper there is seen here too."""

    def __init__(self, namespace):
        self.__dict__["_ns"] = namespace

    def __getattr__(self, name):
        return self._ns[name]


# ----------------------------------------------------------------------------- reading and writing


class Change:
    """One file's content before and after (None for a file that does not exist on that side)."""

    __slots__ = ("after", "before", "had", "mode", "notes", "path", "stamp")

    def __init__(self, path, before, stamp):
        self.path = Path(path)
        self.before = before
        self.after = before
        self.stamp = stamp
        self.notes = []
        # The permissions the file has as it is read: one that is deleted and then put back by a
        # rollback would otherwise come back private, since the file to copy them from is gone.
        try:
            self.had = stat.S_IMODE(os.stat(self.path).st_mode)
        except OSError:
            self.had = None
        # The permissions the patch names for a file it creates ("new file mode 100755"); None leaves
        # an existing file's own mode in place and lets a new one be private.
        self.mode = None


def _differs(change):
    """Whether [change] leaves its file other than it was: its content, whether it exists, or its permissions."""
    return change.after != change.before or None not in (change.mode, change.had) and change.mode != change.had


def _executable(had, mode):
    """[had], a file's permissions, made executable or not as [mode] is, for whoever may read it. That is all git records
    of them: its 100644 for a file only its owner can read must not open it to everyone."""
    return had | (had & 0o444) >> 2 if mode & 0o111 else had & ~0o111


def _stamp(path):
    try:
        st = os.stat(path)
    except (FileNotFoundError, NotADirectoryError):
        return None
    return (st.st_mtime_ns, st.st_size)


def _load(path):
    """(text, stamp) of [path] with its line endings kept, or (None, None) when it does not exist."""
    path = Path(path)
    if not path.exists():
        return None, None
    if path.is_dir():
        raise S.ToolError(f"{S._show(path)} is a directory")
    S.ACCESS.require(path, os.path.realpath(path))
    stamp = _stamp(path)
    if stamp[1] > MAX_EDIT_BYTES:
        raise S.ToolError(f"{S._show(path)} is larger than {MAX_EDIT_BYTES // 1_000_000} MB; edit it with the agent's own tools")
    data = path.read_bytes()
    if b"\0" in data[: S.BINARY_SNIFF_BYTES]:
        raise S.ToolError(f"{S._show(path)} looks binary; it is left alone")
    try:
        return data.decode("utf-8"), stamp
    except UnicodeDecodeError as exc:
        raise S.ToolError(f"{S._show(path)} is not UTF-8 text; it is left alone") from exc


# The end of the name of a file on its way to or from its place. A call that was killed leaves such files behind: the
# app's commits, restore points and checkpoints leave them out.
BESIDE = ".andcode-edit"
# Characters of a file's own name in such a file's: the whole of a long one would make it longer than a name can be.
NAME_KEPT = 50


def _write_beside(path, text, mode_from=None, mode=None):
    """[text] written out in full near [path], in the nearest folder there is, for os.replace to put in its place."""
    folder = next((folder for folder in path.parents if folder.is_dir()), path.parent)
    handle, name = tempfile.mkstemp(prefix=f".{path.name[:NAME_KEPT]}.", suffix=BESIDE, dir=str(folder))
    temp = Path(name)
    try:
        with os.fdopen(handle, "wb") as out:
            out.write(text.encode("utf-8"))
        if mode is not None:
            os.chmod(temp, mode)
        elif mode_from is not None and mode_from.exists():
            shutil.copymode(mode_from, temp)
    except BaseException:
        temp.unlink(missing_ok=True)
        raise
    return temp


# Agent settings, credentials and system folders: an edit there could change what an agent may do or run,
# which the agent's own edit tools would ask about.
NEVER_WRITTEN = (
    "~/.claude",
    "~/.codex",
    "~/.gemini",
    "~/.config",
    "~/.ssh",
    "~/.bashrc",
    "~/.profile",
    "~/.local/bin",
    "/workspace/.and-code",  # the requests the schedule, run and watch servers read from the agent
    "/root/.andcode",  # the Claude permission bridge and the snapshots the app restores from
    "/usr",
    "/etc",
    "/bin",
    "/sbin",
    "/lib",
    "/opt",
)


# Folders and files in a project that say what an agent may do, wherever in it they sit: its hooks
# and skills, and the servers it loads. The app's own edit guard protects the same ones.
AGENT_SETTINGS = (".git", ".claude", ".mcp.json")


def _write_roots():
    """Where these tools may write: the folder the agent works in and the git work tree around it."""
    cwd = Path(os.path.realpath(os.getcwd()))
    top = S._git_root(cwd)
    return [cwd] + ([Path(os.path.realpath(top))] if top is not None else [])


def _write_rules():
    """(roots, denied): where these tools may write and what they never touch, read once for a call (the
    git top level costs a process)."""
    roots = _write_roots()
    denied = [Path(os.path.realpath(os.path.expanduser(item))) for item in NEVER_WRITTEN] + [Path("/usr/local/bin")]
    return roots, denied


def _target(change):
    """The file [change] writes: what a link names, since replacing the link itself would leave its target as it was
    (CLAUDE.md -> AGENTS.md would turn into a copy). One that is deleted goes itself, link or not."""
    path = Path(change.path)
    return Path(os.path.realpath(path.parent)) / path.name if change.after is None else Path(os.path.realpath(path))


def _writable_problem(change, rules):
    """Why a change would be refused (nothing is written then), or None."""
    real = _target(change)
    roots, denied = rules
    if not any(_inside(real, root) for root in roots):
        return (
            f"{S._show(real)} is outside the project ({', '.join(S._show(r) for r in roots)}); nothing was written. "
            "Edit it with your own tools."
        )
    if any(part in AGENT_SETTINGS for part in real.parts) or any(_inside(real, item) for item in denied):
        return f"{S._show(real)} is agent or system configuration; nothing was written. Edit it with your own tools."
    # Replacing a file, or deleting it, needs no permission of the file itself: one the user made read-only on purpose
    # would change all the same. The app's own editor refuses these too. A deleted link goes itself, not its target.
    gone_link = change.after is None and Path(change.path).is_symlink()
    if change.had is not None and not change.had & stat.S_IWUSR and not gone_link:
        return f"{S._show(real)} is read-only; nothing was written. Make it writable first (chmod u+w) if it is meant to change."  # skipcq: PYL-W0212
    return None


def _shared(changes):
    """Why [changes] cannot be told apart on disk, or None: a file and a link to it, each with a change of its own, or two
    files renamed to one."""
    targets = collections.Counter(map(_target, changes))
    twice = next((target for target, count in targets.items() if count > 1), None)
    if twice is None:
        return None
    names = sorted({S._show_entry(change.path) for change in changes if _target(change) == twice})  # skipcq: PYL-W0212
    also = f" ({' and '.join(names)})" if len(names) > 1 else ""
    return f"two changes write the same file, {S._show(twice)}{also}; nothing was written. Make them one change, under one name."  # skipcq: PYL-W0212


class _Writes:
    """
    The changes of one call on their way to disk. All new content is written out beside its place before any file is
    touched, so a full disk is met while nothing has changed. Then new files take their places, then changed ones, and a
    file that is deleted or renamed is only moved aside until the rest is done. A call that is killed on the way leaves
    a file's old content, its new content or both, and one that fails puts everything back.
    """

    def __init__(self, changes):
        self.targets = {change: _target(change) for change in changes}
        written = sorted((change for change in changes if change.after is not None), key=lambda change: change.before is not None)
        # Where a folder of a new file takes the name of a deleted one, that has to make way first.
        folders = {folder for change in written for folder in self.targets[change].parents}
        gone = [change for change in changes if change.after is None]
        self.order = [c for c in gone if self.targets[c] in folders] + written + [c for c in gone if self.targets[c] not in folders]
        self.at = None  # the change being written
        self.ready = {}  # change -> its new content, written out and not in its place yet
        self.placed = []
        self.aside = {}  # change -> where its old file is
        self.made = []  # folders

    def write(self):
        for self.at in self.order:
            if self.at.after is not None:
                self.ready[self.at] = _write_beside(self.targets[self.at], self.at.after, self.at.path, self.at.mode)
        for self.at in self.order:
            if self.at.after is None:
                self._move_aside(self.at)
            else:
                self._place(self.at)
        self._drop(self.aside)

    def _place(self, change):
        target = self.targets[change]
        for folder in reversed([folder for folder in target.parents if not folder.exists()]):
            folder.mkdir()
            self.made.append(folder)
        os.replace(self.ready[change], target)
        del self.ready[change]
        self.placed.append(change)

    def _move_aside(self, change):
        target = self.targets[change]
        # Noted before the move: whatever happens in it, undo finds the file.
        self.aside[change] = target.with_name(f".{target.name[:NAME_KEPT]}.{os.urandom(4).hex()}{BESIDE}")
        os.rename(target, self.aside[change])

    def undo(self):
        """Puts everything back; what could not be, for a message."""
        self._drop(self.ready)
        self._put_back()  # first, while the file an old one was renamed to is still there
        failed = [S._show(change.path) for change in reversed(self.placed) if not self._restore(change)]  # skipcq: PYL-W0212
        for folder in reversed(self.made):
            with contextlib.suppress(OSError):
                folder.rmdir()
        self._put_back()  # and one whose name a folder had taken
        return failed + [f"{S._show(change.path)} (it is in {S._show(aside)})" for change, aside in self.aside.items()]  # skipcq: PYL-W0212

    def _put_back(self):
        for change, aside in list(self.aside.items()):
            with contextlib.suppress(OSError):
                if os.path.lexists(aside):
                    os.rename(aside, self.targets[change])
                del self.aside[change]

    def _restore(self, change):
        """Makes the file [change] wrote what it was; whether that worked."""
        target = self.targets[change]
        old = {}
        try:
            if change.before is None:
                target.unlink()
            else:
                old[change] = _write_beside(target, change.before, mode=change.had)
                os.replace(old[change], target)
        except OSError:
            self._drop(old)
            return False
        return True

    @staticmethod
    def _drop(files):
        """Deletes the temp files in [files]; one that cannot be is in nobody's way."""
        for temp in files.values():
            with contextlib.suppress(OSError):
                temp.unlink()
        files.clear()


def _commit(changes):
    """Writes every change, or none: a file changed since it was read stops it, and a failed write rolls back."""
    # A file whose content is the same is still written when it is created, deleted or given a mode:
    # a rename that changed no line is only that.
    changes = [c for c in changes if _differs(c)]
    if not changes:
        return
    rules = _write_rules()
    problem = next(filter(None, (_writable_problem(change, rules) for change in changes)), None) or _shared(changes)
    if problem:
        raise S.ToolError(problem)
    for change in changes:
        if _stamp(change.path) != change.stamp:
            raise S.ToolError(f"{S._show(change.path)} changed after it was read; nothing was written. Call the tool again.")
    writes = _Writes(changes)
    try:
        writes.write()
    except BaseException as exc:
        count = len(writes.placed) + sum(map(os.path.lexists, writes.aside.values()))
        failed = writes.undo()
        if not isinstance(exc, (OSError, UnicodeEncodeError)):
            raise
        if failed:
            left = f"could not restore {', '.join(failed)}"
        else:
            left = f"the {count} file(s) already written were restored" if count else "nothing was written"
        why = "the new text holds half of a surrogate pair, which is no character" if isinstance(exc, UnicodeEncodeError) else exc
        raise S.ToolError(f"Writing {S._show(writes.at.path)} failed ({why}); {left}") from exc  # skipcq: PYL-W0212


def _label(path):
    return S._show(path).replace(os.sep, "/")


def _diff(change):
    before = [] if change.before is None else change.before.splitlines(keepends=True)
    after = [] if change.after is None else change.after.splitlines(keepends=True)
    name = _label(change.path)
    modes = ""
    if change.before is not None and change.after is not None and change.mode not in (None, change.had):
        modes = f"diff --git a/{name} b/{name}\nold mode 100{change.had:o}\nnew mode 100{change.mode:o}\n"
    lines = list(
        difflib.unified_diff(
            before,
            after,
            "/dev/null" if change.before is None else f"a/{name}",
            "/dev/null" if change.after is None else f"b/{name}",
            n=2,
        )
    )
    return modes + "".join(line if line.endswith("\n") else line + "\n\\ No newline at end of file\n" for line in lines)


# A call's reply: the notes, the refusals, the summary and the diff; the complexity predates the write rules being read once. skipcq: PY-R1000
def _report(header, changes, dry_run, args, extra=()):
    changed = [c for c in changes if _differs(c)]
    max_chars = S._int(args, "max_chars", DEFAULT_DIFF_CHARS, low=500, high=200000)
    lines = [header]
    lines += [line for line in extra if line]
    for change in changed:
        for note in change.notes:
            lines.append(f"{_label(change.path)}: {note}")
    if not changed:
        lines.append("Nothing to change.")
        return "\n".join(lines)
    if dry_run:
        rules = _write_rules()
        problems = [(change, _writable_problem(change, rules)) for change in changed]
        if changed and all(problem for _, problem in problems):
            # It used to end with "call again with dry_run: false to apply" over changes that would all be refused.
            lines.append("Preview only, nothing written: every change would be refused, so there is nothing to apply.")
        else:
            lines.append("Preview only, nothing written. Call again with dry_run: false to apply.")
        for _, problem in problems:
            if problem:
                lines.append(f"Would be refused: {problem}")
        shared = _shared(changed)
        if shared:
            lines.append(f"Would be refused: {shared}")
    added = sum(1 for c in changed if c.before is None)
    deleted = sum(1 for c in changed if c.after is None)
    summary = f"{len(changed)} file(s)" + (f", {added} new" if added else "") + (f", {deleted} deleted" if deleted else "")
    lines.append(("Would change " if dry_run else "Changed ") + summary + ":")
    body = "".join(_diff(c) for c in changed)
    return "\n".join(lines) + "\n" + S._clip(body, max_chars)


def _bool(args, key, default):
    value = args.get(key, default)
    if isinstance(value, str):
        return value.strip().lower() in ("1", "true", "yes")
    return bool(value)


# ----------------------------------------------------------------------------- loose matching


def _line_spans(text):
    """[(start, end)] of each line of [text], end before its line break."""
    spans = []
    pos = 0
    for line in text.splitlines(keepends=True):
        body = line.rstrip("\r\n")
        spans.append((pos, pos + len(body)))
        pos += len(line)
    return spans


def _strip_blank_edges(lines):
    while lines and not lines[0].strip():
        lines = lines[1:]
    while lines and not lines[-1].strip():
        lines = lines[:-1]
    return lines


def _collapse(line):
    return " ".join(line.split())


def _dedent(lines):
    indents = [len(line) - len(line.lstrip()) for line in lines if line.strip()]
    cut = min(indents) if indents else 0
    return [line[cut:].rstrip() if line.strip() else "" for line in lines]


def _similar(a, b):
    """How alike two sequences are (0..1): lists of lines compare line by line."""
    if a == b:
        return 1.0
    return difflib.SequenceMatcher(None, a, b, autojunk=False).ratio()


def _block_matches(text, old, compare):
    """Spans of runs of whole lines in [text] that [compare] says equal the lines of [old]."""
    want = _strip_blank_edges(old.splitlines())
    if not want:
        return []
    spans = _line_spans(text)
    lines = [text[s:e] for s, e in spans]
    size = len(want)
    found = []
    for i in range(len(lines) - size + 1):
        if compare(lines[i : i + size], want):
            found.append((spans[i][0], spans[i + size - 1][1]))
    return found


def _trimmed(text):
    """[text]'s lines trimmed, without blank ones."""
    return [line.strip() for line in text.splitlines() if line.strip()]


def _anchor_matches(text, old):
    """
    Blocks, from a line equal to [old]'s first line to one equal to its last line, whose other lines are
    [old]'s own too (trimmed; blank lines left out): what is left when a match by whole lines fails only
    on blank lines inside the block. A block that holds a line [old] does not list, or lacks one it
    lists, is not taken however alike its middle: replaced, it would lose that line, or get back one
    that has changed since.
    """
    wanted = _trimmed(old)
    if len(_strip_blank_edges(old.splitlines())) < 3:
        return []
    spans = [(start, end) for start, end in _line_spans(text) if text[start:end].strip()]
    lines = [text[start:end].strip() for start, end in spans]
    size = len(wanted)
    starts = (i for i in range(len(lines) - size + 1) if lines[i] == wanted[0] and lines[i : i + size] == wanted)
    return [(spans[i][0], spans[i + size - 1][1]) for i in starts]


def _alike_blocks(text, old):
    """
    The few blocks of [text] most like [old] by the lines they share with it, as (start, end): each from a line equal,
    trimmed, to [old]'s first line to one equal to its last, within about twice [old]'s length. A block may hold its own
    closing line inside (the ``}`` of an inner function), so every such line ends one. Where both lines are common
    there are very many, so their lines are counted, not compared, and of more than about ALIKE_BLOCKS those are looked
    at that are nearest to [old]'s length from each first line on, so that no part of the file is left out.
    """
    want = _strip_blank_edges(old.splitlines())
    if len(want) < 3:
        return []
    first, last = want[0].strip(), want[-1].strip()
    # Not the first and last lines themselves: every block has them, and a longer one many times over.
    listed = [line for line in _trimmed(old) if line not in (first, last)]
    inner = set(listed)
    spans = _line_spans(text)
    lines = [text[start:end].strip() for start, end in spans]
    shared = [0, *itertools.accumulate(line in inner for line in lines)]
    solid = [0, *itertools.accumulate(bool(line) for line in lines)]
    closing = [j for j, line in enumerate(lines) if line == last]
    opening = [i for i, line in enumerate(lines) if line == first]
    opening = opening[:: len(opening) // ALIKE_BLOCKS + 1]  # where a file is hardly anything else, some of them
    most = max(1, ALIKE_BLOCKS // max(1, len(opening)))  # last lines looked at from each first one

    def ends(i):
        low, high = bisect.bisect_right(closing, i), bisect.bisect_right(closing, i + len(want) * 2 + 1)
        if high - low > most:
            as_long = bisect.bisect_left(closing, i + len(want) - 1)
            low = max(low, min(as_long - most // 2, high - most))
        return closing[low : min(high, low + most)]

    def alike(pair):
        i, j = pair[0], pair[1] + 1
        # No more shared lines than old_text has: a longer block may hold one of them many times over.
        return (min(shared[j] - shared[i], len(listed)) + 2) / (solid[j] - solid[i] + len(want))

    best = heapq.nlargest(8, ((i, j) for i in opening for j in ends(i)), key=alike)
    return [(spans[i][0], spans[j][1]) for i, j in best]


def _unlike_block(text, old):
    """Why old_text was not found, when a block starts and ends like it but differs inside: where the
    block most like it is and what it holds, to edit from."""
    candidates = _alike_blocks(text, old)
    if not candidates:
        return ""
    wanted = _trimmed(old)
    start, end = max(candidates, key=lambda span: _similar(_trimmed(text[span[0] : span[1]]), wanted))
    block = [line.rstrip("\r") for line in text[start:end].split("\n")]
    first = _line_no(text, start)
    solid = [at for at, line in enumerate(block) if line.strip()]
    unlike = next((at for at, line in zip(solid, wanted) if block[at].strip() != line), solid[-1])
    # A long block is shown from a little above the first line that differs.
    skipped = 0 if len(block) <= SHOWN_BLOCK_LINES else min(max(unlike - 5, 0), len(block) - SHOWN_BLOCK_LINES)
    rows = list(enumerate(block, first))[skipped : skipped + SHOWN_BLOCK_LINES]
    shown = "".join(f"\n    {number}: {S._shorten(line, 160)}" for number, line in rows)  # skipcq: PYL-W0212
    before = f"\n    ... {skipped} more" if skipped else ""
    left = len(block) - skipped - len(rows)
    after = f"\n    ... {left} more" if left else ""
    where = f", first at line {first + unlike}" if len(block) > SHOWN_BLOCK_LINES else ""
    return f" Lines {first}-{first + len(block) - 1} start and end like old_text but differ inside{where}:{before}{shown}{after}"


def _found(text, piece):
    """
    Where [piece] is in [text] as written; when it is nowhere and holds a line break, where it is with its
    line breaks as the file's other ending (old_text written with plain newlines for a CRLF file, or the
    reverse). The strategies that compare whole lines do not mind line endings; a piece that may start
    partway through a line did.
    """
    found = [(m.start(), m.end()) for m in re.finditer(re.escape(piece), text)] if piece else []
    if not found and "\n" in piece:
        other = piece.replace("\r\n", "\n") if "\r\n" in piece else piece.replace("\n", "\r\n")
        found = [(m.start(), m.end()) for m in re.finditer(re.escape(other), text)]
    if piece.startswith("\n"):
        # A line break is taken whole: from the "\n" of a "\r\n" on, what replaces it would add a "\r" to the one left.
        found = [(start - 1 if text[max(start - 1, 0) : start] == "\r" else start, end) for start, end in found]
    return found


def _spaced_found(text, old):
    """
    Where [old] is in [text] when only the width of its whitespace differs, line by line: the comparison of the
    "collapsed whitespace" strategy for a piece that starts or ends partway through a line, which no comparison of
    whole lines finds. Whitespace stands only where [old] has some.
    """
    gap = r"[^\S\r\n]"
    pattern, breaks = "", 0
    for line in old.strip().splitlines():
        words = f"{gap}+".join(re.escape(word) for word in line.split())
        if words:
            # The blank lines between two others are one repetition: each on its own could share out their whitespace
            # in many ways, and a text that differs further down would be tried with every one of them.
            pattern += (rf"(?:{gap}*\r?\n){{{breaks}}}{gap}*" if breaks else "") + words
            breaks = 0
        breaks += 1
    if not pattern:
        return []
    if old[-1] in " \t":
        pattern += f"{gap}*"  # taken with the rest, as what replaces it ends with whitespace of its own
    return [match.span() for match in re.finditer(pattern, text)]


# The strategies, loosest last; each returns the spans of [text] it takes to be [old].
STRATEGIES = (
    ("exact", _found),
    ("trimmed lines", lambda text, old: _block_matches(text, old, lambda have, want: [h.strip() for h in have] == [w.strip() for w in want])),
    ("collapsed whitespace", lambda text, old: _block_matches(text, old, lambda have, want: [_collapse(h) for h in have] == [_collapse(w) for w in want])),
    ("shifted indentation", lambda text, old: _block_matches(text, old, lambda have, want: _dedent(have) == _dedent(want))),
    ("trimmed text", lambda text, old: _found(text, old.strip()) if old.strip() and old.strip() != old else []),
    ("collapsed whitespace within lines", _spaced_found),
    ("first and last lines", _anchor_matches),
)


def _indent_of(line):
    return line[: len(line) - len(line.lstrip())]


def _shift_indents(text, pairs):
    """
    [text] with each indentation the first of [pairs] holds mapped to the second (the first pair to
    hold it wins), and any other indentation shifted as much as the first pair's was.
    """
    if not pairs:
        return text
    mapping = {}
    for want, have in pairs:
        mapping.setdefault(want, have)
    first_old, first_have = pairs[0]
    if all(k == v for k, v in mapping.items()):
        return text
    out = []
    for line in text.splitlines(keepends=True):
        if not line.strip():
            out.append(line)
            continue
        indent = _indent_of(line)
        if indent in mapping:
            out.append(mapping[indent] + line[len(indent) :])
        elif indent.startswith(first_old):
            out.append(first_have + line[len(first_old) :])
        else:
            out.append(first_have + line.lstrip(" \t"))
    return "".join(out)


def _reindent(new, old, matched, before=""):
    """
    [new] re-indented to fit [matched], the file's text that matched [old]: each indentation [old]
    used maps to the one the file has on the same line, and any other indentation is shifted as much
    as the first line was.

    [before] is the file's text in front of [matched] on its line. When it is not empty, the match
    starts partway through a line, and the whitespace at the start of [old] is not that line's
    indentation. Then [new]'s first line, which goes on after [before], only drops the leading
    whitespace that [matched] left out, and [old]'s later lines say how to indent [new]'s later lines.
    When [old] is one line, starts with whitespace and has only whitespace in front of it, its
    whitespace stands for the line's indentation and maps to the whole of it, unless a later line of
    [new] is indented less than [old].
    """
    old_lines = [line for line in old.splitlines() if line.strip()]
    have_lines = [line for line in matched.splitlines() if line.strip()]
    if not old_lines or not have_lines:
        return new
    pairs = [(_indent_of(want), _indent_of(have)) for want, have in zip(old_lines, have_lines)]
    if not before or not matched.split("\n", 1)[0].strip():
        return _shift_indents(new, pairs)
    return _reindent_mid_line(new, pairs, before)


def _reindent_mid_line(new, pairs, before):
    """[_reindent] for a match that starts after [before], the file's text in front of it on its line."""
    first_old, first_have = pairs[0]
    head, newline, rest = new.partition("\n")
    if not first_old and before and not before.strip() and head.startswith(before) and head.strip():
        # old_text left out the line's indentation and new_text wrote it: [before] stays in the file in
        # front of the match, so new_text's copy of it would indent the line twice.
        head = head[len(before) :]
    elif first_old != first_have and head.strip():
        indent = _indent_of(head)
        head = first_have + (head[len(first_old) :] if indent.startswith(first_old) else head.lstrip(" \t"))
    if len(pairs) > 1:
        rest = _shift_indents(rest, pairs[1:])
    elif first_old and not before.strip():
        rest = _indent_later_lines(rest, first_old, before + first_have)
    return head + newline + rest


def _indent_later_lines(rest, first_old, whole):
    """
    [rest], new_text's lines after its first, with the leading [first_old] of each line replaced by
    [whole], the full indentation of the line old_text starts on.
    """
    lines = rest.splitlines(keepends=True)
    # A later line less indented than old_text (a new top-level definition, a closing brace) shows that new_text
    # was written with the file's own indentation: it is left as written.
    if not all(line.startswith(first_old) for line in lines if line.strip()):
        return rest
    return "".join(whole + line[len(first_old) :] if line.strip() else line for line in lines)


def _line_no(text, pos):
    return text.count("\n", 0, pos) + 1


def _ending_of_line(text, stop):
    """How the file ends the line whose newline is at [stop] ("\r\n" or "\n"). The last line, when it has
    none (stop < 0), is ended as the file ends the line before it."""
    if stop < 0:
        stop = text.rfind("\n")
    return "\r\n" if stop > 0 and text[stop - 1] == "\r" else "\n"


class _Lines:
    """
    Where each match of one edit sits in the file's lines, read forward once: the matches come in order, so
    finding each one's line start and line end costs the text between them, not a whole long line per
    match (a minified file is one line, with every replace_all match on it).
    """

    def __init__(self, text):
        self.text = text
        self.start = 0
        self.scanned = 0
        self.indent_end = -1
        self.indent_of = -1
        self.end = -1
        self.ending = "\n"
        self.has_newline = "\n" in text

    def before(self, at):
        """
        What [_reindent] needs of the file's text in front of [at] on its line: all of it while that is only
        indentation, else the indentation and the one character after it (whether there is more than
        indentation is all that is asked of it then).
        """
        text = self.text
        newline = text.rfind("\n", self.scanned, at)
        if newline >= 0:
            self.start = newline + 1
        self.scanned = max(self.scanned, at)
        if self.indent_of != self.start:
            self.indent_of = self.start
            end = self.start
            # Any whitespace but a newline, as str.strip() counts it: a form feed, a lone CR or a
            # no-break space after the spaces is still "nothing but indentation in front".
            while end < len(text) and text[end] != "\n" and text[end].isspace():
                end += 1
            self.indent_end = end
        if at <= self.indent_end:
            return text[self.start : at]
        return text[self.start : self.indent_end + 1]

    def ending_at(self, at):
        """How the file ends the line that holds [at]."""
        if at > self.end:
            stop = self.text.find("\n", at)
            self.end = stop if stop >= 0 else len(self.text)
            self.ending = _ending_of_line(self.text, stop)
        return self.ending


def _as_file_ends(new, text, at, lines=None):
    """[new] with its line breaks as the file ends the line that holds [at]. A "\r\n" and a bare "\n"
    both take that ending; a file with no newline of its own, or a replacement with none, is left as
    written. [lines] reads the ending once per line for an edit with many matches."""
    if "\n" not in new or not (lines.has_newline if lines is not None else "\n" in text):
        return new
    ending = lines.ending_at(at) if lines is not None else _ending_of_line(text, text.find("\n", at))
    return new.replace("\r\n", "\n").replace("\n", ending)


def _closest(text, old):
    first = next((line.strip() for line in old.splitlines() if line.strip()), "")
    if not first:
        return ""
    lines = [line.strip() for line in text.splitlines()]
    close = difflib.get_close_matches(first, lines, n=1, cutoff=0.6)
    if not close:
        return ""
    number = lines.index(close[0]) + 1
    return f" The closest line is {number}: {S._shorten(close[0], 160)}"


# One edit applied through the strategies, each match re-indented; the complexity predates the block shown for an old_text not found. skipcq: PY-R1000
def apply_edit(change, old, new, replace_all):
    """Applies one old/new edit to [change].after; returns how it matched."""
    text = change.after
    where = _label(change.path)
    if old == new:
        raise S.ToolError(f"{where}: old_text and new_text are the same")
    for name, strategy in STRATEGIES:
        spans = strategy(text, old)
        # The same span can come from overlapping exact hits of repeated text; keep the first of each start.
        spans = sorted(set(spans))
        if not spans:
            continue
        if len(spans) > 1 and not replace_all:
            numbers = ", ".join(str(_line_no(text, s)) for s, _ in spans[:8])
            raise S.ToolError(
                f"{where}: old_text matches {len(spans)} places ({name}; lines {numbers}). Add surrounding lines to make it "
                "unique, or set replace_all."
            )
        kept = []
        for start, end in spans:
            if not kept or start >= kept[-1][1]:
                kept.append((start, end))
        out = []
        last = 0
        shifted = None
        lines = _Lines(text)
        for start, end in kept:
            matched = text[start:end]
            # The file's text in front of the match on its line: not empty when the match starts partway through it.
            before = lines.before(start)
            replacement = new
            if name != "exact":
                if old.endswith("\n") and replacement.endswith("\n") and not matched.endswith("\n"):
                    replacement = replacement[:-2] if replacement.endswith("\r\n") else replacement[:-1]
                replacement = _reindent(replacement, old, matched, before)
            elif before:
                # An exact match after part of a line's indentation: old_text took the rest of it for the whole.
                replacement = _reindent(replacement, old, matched, before)
                if shifted is None and replacement != new:
                    shifted = _line_no(text, start)
            # The lines of the replacement end as the line it replaces ends in the file: one written with
            # plain newlines in a CRLF file leaves no LF lines inside it.
            replacement = _as_file_ends(replacement, text, start, lines)
            out.append(text[last:start])
            out.append(replacement)
            last = end
        out.append(text[last:])
        change.after = "".join(out)
        first_line = _line_no(text, kept[0][0])
        if name != "exact":
            change.notes.append(f"old_text matched by {name} at line {first_line}; check the diff")
        elif shifted:
            change.notes.append(
                f"new_text re-indented to fit line {shifted}, after the indentation in front of old_text; check the diff"
            )
        return name, len(kept), first_line
    raise S.ToolError(
        f"{where}: old_text not found, even ignoring whitespace and indentation.{_unlike_block(text, old) or _closest(text, old)}"
    )


# ----------------------------------------------------------------------------- files_edit


def _abs(raw):
    path = Path(os.path.expanduser(str(raw)))
    return Path(os.path.normpath(str(path if path.is_absolute() else Path.cwd() / path)))


def _changes_for(paths):
    changes = {}
    for raw in paths:
        path = _abs(raw)
        if str(path) in changes:
            continue
        before, stamp = _load(path)
        changes[str(path)] = Change(path, before, stamp)
    return changes


def tool_edit(args):
    edits = args.get("edits")
    if isinstance(edits, dict):
        edits = [edits]
    if not isinstance(edits, list) or not edits:
        raise S.ToolError("edits is required: a list of {path, old_text, new_text}")
    dry_run = _bool(args, "dry_run", False)
    for index, edit in enumerate(edits, start=1):
        if not isinstance(edit, dict) or not edit.get("path") or "new_text" not in edit:
            raise S.ToolError(f"edit {index} needs path, old_text and new_text")
    changes = _changes_for([e["path"] for e in edits])
    if len(changes) > MAX_FILES:
        raise S.ToolError(f"at most {MAX_FILES} files in one call")
    order = []
    for index, edit in enumerate(edits, start=1):
        path = _abs(edit["path"])
        change = changes[str(path)]
        old = edit.get("old_text") or ""
        new = str(edit.get("new_text") or "")
        if change.after is None:
            if old:
                raise S.ToolError(f"edit {index}: {_label(path)} does not exist; to create it, leave old_text empty")
            change.after = new
            change.notes.append("new file")
        elif not old:
            raise S.ToolError(f"edit {index}: old_text is empty but {_label(path)} exists; give the text to replace")
        else:
            try:
                apply_edit(change, str(old), new, _bool(edit, "replace_all", False))
            except S.ToolError as exc:
                raise S.ToolError(f"edit {index} of {len(edits)} failed, nothing was written. {exc}") from exc
        if change not in order:
            order.append(change)
    if not dry_run:
        _commit(order)
    count = len(edits)
    return _report(f"{count} edit(s) {'checked' if dry_run else 'applied'}.", order, dry_run, args)


# ----------------------------------------------------------------------------- files_apply_patch


_HUNK = re.compile(r"^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@")
# A hunk header without line numbers: "@@" alone, or "@@ def render" as some agents and apply_patch formats
# write it. The hunk is placed by its text, after the hunk before it.
_BARE_HUNK = re.compile(r"^@@(?:\s.*)?$")


def _patch_path(raw):
    raw = raw.strip()
    if "\t" in raw:
        raw = raw.split("\t", 1)[0]
    if raw.startswith('"') and raw.endswith('"'):
        raw = raw[1:-1]
    return raw


def _ends_hunk(lines, i):
    """True when the patch line at [i] is no line of a hunk's body: the end of the patch, the header of
    the next hunk or file, a marker, or anything that does not start with a space, "-" or "+"."""
    if i >= len(lines):
        return True
    line = lines[i]
    header = _HUNK.match(line) or _BARE_HUNK.match(line) or line.startswith("diff ")
    file = line.startswith("--- ") and i + 1 < len(lines) and lines[i + 1].startswith("+++ ")
    return bool(header or file or line[:1] not in (" ", "-", "+"))


_BEGIN_PATCH = "*** Begin Patch"
_FILE_MARK = re.compile(r"^\*\*\* (Add|Delete|Update) File: (.+)$")
_MOVE_MARK = "*** Move to: "
_EOF_MARK = "*** End of File"


_MARKS = re.compile(r"(?:^|(?<=\s))@@(?=\s|$)")  # not the ``@@count`` of Ruby
_NO_NUMBERS = re.compile(r"[-+][\w,.]*(?:\s+[-+][\w,.]*)*$")


def _hunk(line=None, after_line=False, header=""):
    """A hunk with no lines yet; see parse_patch. [header] is what a header without line numbers has after its ``@@``."""
    return {
        "line": line,
        "after_line": after_line,
        # The texts of lines above the hunk. One with no word in it ("...") names no line, nor do line numbers that
        # are not written as such ("-x,y +x,y").
        "anchors": [text for text in map(str.strip, _MARKS.split(header)) if re.search(r"\w", text) and not _NO_NUMBERS.match(text)],
        "at_end": False,
        "before": [],
        "after": [],
        "lines": [],
        "eof_after": False,
    }


def _add_line(hunk, tag, text, carried):
    """One line of a hunk: (" ", "-" or "+", text, and whether the patch line ended with a carriage return)."""
    if tag != "+":
        hunk["before"].append(text)
    if tag != "-":
        hunk["after"].append(text)
    hunk["lines"].append((tag, text, carried))


def _marked_file(match):
    """The entry of a "*** Add File: path" line and the like."""
    kind, name = match.group(1), match.group(2).strip()
    entry = {"old": name, "new": name, "hunks": [], "mode": None, "marked": True}
    if kind == "Add":
        entry["old"] = "/dev/null"
        entry["hunks"].append(_hunk(line=1))
    elif kind == "Delete":
        entry["new"] = "/dev/null"
        entry["whole"] = True
    return entry


def _parse_marked(text):
    """
    What parse_patch gives, from the patch format of OpenAI's models: ``*** Begin Patch``, then ``*** Add File: path``
    with "+" lines, ``*** Delete File: path``, or ``*** Update File: path`` (and ``*** Move to: path``) with hunks that
    have no line numbers. ``@@ text`` names a line above the hunk, ``*** End of File`` says it ends the file, and the
    first hunk may leave its ``@@`` out. Lines before the first marker (a shell's here-document) are no part of it.
    """
    lines = [line[:-1] if line.endswith("\r") else line for line in text.split("\n")]
    start = next((i for i, line in enumerate(lines) if line.strip() == _BEGIN_PATCH), 0)
    files = []
    for number, line in enumerate(lines[start + 1 :], start=start + 2):
        if line.strip() == "*** End Patch":
            break
        if not _read_marked(files, line):
            why = "is no line of a hunk (' ', '-' or '+' first), no '@@' and no '***' marker" if files else (
                "comes before any '*** Add/Update/Delete File:' line"
            )
            raise S.ToolError(f"line {number} of the patch {why}: {line}")
    if not files:
        raise S.ToolError("the patch names no file: write '*** Update File: path' (or Add, Delete) after '*** Begin Patch'")
    for entry in files:
        _end_marked(entry)
    return files


def _end_marked(entry):
    """Every line under the file [entry] has been read: hunks that hold none are left out."""
    entry["hunks"] = [hunk for hunk in entry["hunks"] if _closed(hunk) or entry["old"] == "/dev/null"]
    if entry["old"] == entry["new"] and not entry["hunks"]:
        raise S.ToolError(f"*** Update File: {entry['old']} has no changes under it")


def _read_marked(files, line):
    """Read one [line] of the ``*** Begin Patch`` format after the [files] read so far; whether it can stand there."""
    mark = _FILE_MARK.match(line)
    if mark:
        files.append(_marked_file(mark))
        return True
    if not files:
        return not line.strip()
    entry = files[-1]
    if line.startswith(_MOVE_MARK) and not entry["hunks"] and entry["old"] == entry["new"]:
        entry["new"] = line[len(_MOVE_MARK) :].strip()
        return True
    return _marked_line(entry, line)


def _closed(hunk):
    """Whether the [hunk] of a ``*** Update File:`` holds a line, once the blank lines that only part it from what comes
    next are dropped. One that only adds lines and names no line above them adds them at the end of the file."""
    for _ in range(hunk.pop("blank", 0)):
        for part in ("before", "after", "lines"):
            hunk[part].pop()
    if not hunk["before"] and not hunk["anchors"]:
        hunk["at_end"] = True
    return bool(hunk["lines"])


def _opened(line):
    """The hunk that the header [line] opens, by its numbers or by the text after its ``@@``."""
    match = _HUNK.match(line)
    # "-l,0": the hunk removes nothing and comes after old line l (see _Placed._order).
    return _hunk(int(match.group(1)), match.group(2) == "0") if match else _hunk(header=line[2:])


def _only_blank(hunk):
    """Whether [hunk] holds nothing yet, or empty lines alone."""
    return not any(tag != " " or text.strip() for tag, text, _ in hunk["lines"])


def _marked_line(entry, line):
    """Read one [line] under the file [entry] of _parse_marked; whether it is one that can stand there."""
    adds = entry["old"] == "/dev/null"
    if entry.get("whole"):
        return not line.strip()
    if line.strip() == _EOF_MARK:
        if entry["hunks"]:
            entry["hunks"][-1].update(at_end=True, ends=True)
        return bool(entry["hunks"])
    if not adds and _BARE_HUNK.match(line):
        opened = _opened(line) | {"marked": True}
        if entry["hunks"] and _only_blank(entry["hunks"][-1]):
            # "@@ class Page", then "@@ def render": the second is looked for below the first.
            opened["anchors"] = entry["hunks"].pop()["anchors"] + opened["anchors"]
        entry["hunks"].append(opened)
        return True
    if adds and not line.startswith("+"):
        return not line.strip()
    if line[:1] not in ("", " ", "-", "+"):
        return False
    if not entry["hunks"]:
        entry["hunks"].append(_hunk())
    hunk = entry["hunks"][-1]
    hunk["blank"] = 0 if line else hunk.get("blank", 0) + 1
    _add_line(hunk, line[:1] or " ", line[1:], False)
    return True


# A unified diff line by line, with what tools and models leave out of one; the complexity predates the other format.
# skipcq: PY-R1000
def parse_patch(text):
    """
    [{old, new, hunks: [{line, before: [...], after: [...]}]}] from a unified diff, or from the ``*** Begin Patch``
    format (see _parse_marked). A hunk with no line numbers has a line of None, and the text its header carries among
    its anchors.
    """
    if re.search(rf"(?m)^{re.escape(_BEGIN_PATCH)}\s*$", text):
        return _parse_marked(text)
    text = re.sub(r"^```[\w-]*\r?\n|\r?\n```\s*$", "", text.strip("\n")) + "\n"
    files = []
    # The last `diff --git a/x b/y` line and the metadata lines that followed it.
    header = None
    meta = {}
    # Whether the header being read has produced an entry of its own (a ---/+++ block).
    current = None
    # At "\n" only: a line of the patch that holds a form feed or \u2028 is still one line. The newline
    # added above ends the last line and is not a line of its own.
    raw = text.split("\n")
    # A "\r" at the end of a content line is half of a CRLF ending in the file, or of one the patch
    # itself was written with. Which one is decided once the whole patch has been read.
    carried = [line.endswith("\r") for line in raw]
    lines = [line[:-1] if cr else line for line, cr in zip(raw, carried)]
    if lines and lines[-1] == "":
        lines.pop()
        carried.pop()
    # The patch lines inside a hunk, as opposed to its headers.
    content = set()
    i = 0
    while i < len(lines):
        line = lines[i]
        if line.startswith("diff "):
            # "diff --git a/<old> b/<new>": what follows can be only a rename, with no hunks at all.
            _add_bare_header(files, header, meta, current)
            header = _diff_header(line)
            meta = {}
            current = None
            i += 1
            continue
        if line.startswith("rename from "):
            meta["rename_from"] = line[len("rename from ") :].strip()
            i += 1
            continue
        if line.startswith("rename to "):
            meta["rename_to"] = line[len("rename to ") :].strip()
            i += 1
            continue
        mode = _NEW_MODE.match(line)
        if mode:
            meta["mode"] = int(mode.group(2), 8) & 0o777
            meta["new_mode"] = mode.group(1) is None
            i += 1
            continue
        if line.startswith("--- ") and i + 1 < len(lines) and lines[i + 1].startswith("+++ "):
            if current is None and meta.get("rename_from"):
                # A rename header still waiting is an entry of its own when this block is not the one of
                # that rename: a patch put together by hand may leave the next file's `diff` line out.
                old_name, new_name = _patch_path(line[4:]), _patch_path(lines[i + 1][4:])
                if not (old_name.endswith(meta["rename_from"]) and new_name.endswith(meta.get("rename_to", ""))):
                    _add_bare_header(files, header, meta, current)
                    header, meta = None, {}
            current = {"old": _patch_path(line[4:]), "new": _patch_path(lines[i + 1][4:]), "hunks": [], "mode": meta.get("mode")}
            files.append(current)
            # Said of this file: a patch put together by hand may leave the next one's `diff` line out.
            header, meta = None, {}
            i += 2
            continue
        if line.startswith("Binary files ") or line.startswith("GIT binary patch"):
            raise S.ToolError("binary patches can't be applied here")
        match = _HUNK.match(line)
        bare = not match and _BARE_HUNK.match(line)
        if match or bare:
            if current is None:
                if bare and not files:
                    raise S.ToolError(
                        "no file headers found; the patch needs '--- a/path' and '+++ b/path' lines before its hunks"
                        " (or '*** Begin Patch' and '*** Update File: path')"
                    )
                raise S.ToolError(f"hunk before any ---/+++ file header: {line}")
            hunk = _opened(line)
            current["hunks"].append(hunk)
            i += 1
            last = None
            while i < len(lines):
                body = lines[i]
                if body.startswith("\\"):
                    # "\ No newline at end of file" belongs to the line just before it: after the hunk's
                    # last "+" or context line it says the new file ends without a newline.
                    if last in (" ", "+"):
                        hunk["eof_after"] = True
                    i += 1
                    continue
                if not body.strip():
                    # An empty line of the file is a context line only while the hunk goes on: git writes
                    # it as a single space, which a copy or a model drops. Blank lines before the next
                    # file, the next hunk or the end of the patch separate, and are not lines of the file.
                    after = i
                    while after < len(lines) and not lines[after].strip():
                        after += 1
                    if after < len(lines) and lines[after].startswith("\\"):
                        # Blank lines before the marker of the file's end separate too; the marker is the one
                        # of the line before them. git writes no blank line there, but a copy may get one.
                        i = after
                        continue
                    if _ends_hunk(lines, after):
                        break
                    tag, rest = " ", ""
                elif _ends_hunk(lines, i):
                    break
                else:
                    tag, rest = body[:1], body[1:]
                # In the order the patch gives them: a context line stands for a line of the file, which keeps its
                # own line ending, so the file's lines can't be rebuilt from the two lists.
                _add_line(hunk, tag, rest, carried[i])
                content.add(i)
                last = tag
                i += 1
            continue
        i += 1
    _add_bare_header(files, header, meta, current)
    if any(cr for index, cr in enumerate(carried) if index not in content):
        # The patch's own lines end with "\r\n": something it went through writes CRLF. A "\r" on a
        # content line is then that, and not the ending of a line in the file.
        for entry in files:
            for hunk in entry["hunks"]:
                hunk["lines"] = [(tag, rest, False) for tag, rest, _ in hunk["lines"]]
    if not files:
        raise S.ToolError("no file headers found; the patch needs '--- a/path' and '+++ b/path' lines before its hunks")
    return files


_DIFF_HEADER = re.compile(r'^diff \S+ "(?P<qo>[^"]+)" "(?P<qn>[^"]+)"$|^diff \S+ (?P<old>\S+) (?P<new>\S+)$')


# Not a line of a commit's message, which git format-patch writes above the diffs: "new mode for the dark theme".
_NEW_MODE = re.compile(r"^new (file )?mode ([0-7]{3,6})\s*$")


def _diff_header(line):
    """(old, new) as a `diff --git a/old b/new` line names them, or None when it can't be read."""
    match = _DIFF_HEADER.match(line.strip())
    if not match:
        # A name with spaces in it is told only where both are the same: a change of permissions alone.
        names = re.match(r"^diff --git a/(.+) b/\1$", line.strip())
        return (f"a/{names.group(1)}", f"b/{names.group(1)}") if names else None
    if match.group("qo") is not None:
        return match.group("qo"), match.group("qn")
    return match.group("old"), match.group("new")


def _add_bare_header(files,
                    header,
                    meta,
                    current):
    """A rename or a change of permissions that changed no line has no hunks, so no ---/+++ lines either: git writes
    only its header and `rename from` / `rename to`, or `old mode` / `new mode`. Without an entry it was dropped without
    a word. One that did change lines has a ---/+++ block, which is its entry: [current] is then that entry."""
    if current is not None:
        return
    if "rename_from" in meta and "rename_to" in meta:
        old, new = meta["rename_from"], meta["rename_to"]
        if header and header[1].endswith(new) and header[0].endswith(old):
            # Keep the a/ and b/ prefixes the other entries carry, so all are stripped alike.
            old, new = header
        files.append({"old": old, "new": new, "hunks": [], "mode": meta.get("mode"), "rename": True})
    elif header and meta.get("new_mode"):
        files.append({"old": header[0], "new": header[1], "hunks": [], "mode": meta["mode"]})


def _strip_prefix(name, strip):
    if name == "/dev/null":
        return None
    parts = name.split("/")
    return "/".join(parts[strip:]) if strip else name


def _inside(path, base):
    try:
        path.relative_to(base)
        return True
    except ValueError:
        return False


def _places(lines, before, norm=lambda line: line.rstrip("\r"), first=0):
    """The line indexes, from [first] on, where [lines] hold [before], each line compared as [norm] gives it."""
    want = [norm(line) for line in before]
    size = len(want)
    return [
        start
        for start in range(first, len(lines) - size + 1)
        if norm(lines[start]) == want[0] and all(norm(lines[start + k]) == want[k] for k in range(1, size))
    ]


def _loose_places(lines, before, first=0):
    """(the places of [before] in [lines] from [first] on, how it matched): exactly, else ignoring whitespace."""
    for name, places in (("exact", _places(lines, before, first=first)), ("ignoring whitespace", _places(lines, before, _collapse, first))):
        if places:
            return places, name
    return [], None


class _Placed:
    """The hunks of one file placed so far, and what they did to the numbers of its lines."""

    def __init__(self):
        self.gains = []  # (where its header puts the hunk, see _order, the lines it added less those it took out)
        self.edits = []  # (the line index in the file as it was, the lines taken out there, those put in)

    @staticmethod
    def _order(hunk):
        """Where a hunk stands among the others: lines put in before a line come before a change of that line."""
        if hunk["before"]:
            return hunk["line"] - 1, 1  # with a count of 0 too, which its text says is wrong
        return hunk["line"] if hunk["after_line"] else hunk["line"] - 1, 0

    def hint(self, hunk):
        """The line index [hunk]'s header means, now that hunks above it have moved its lines: a patch may have them in any order."""
        order = self._order(hunk)
        return order[0] + sum(gain for other, gain in self.gains if other <= order)

    def was(self, start):
        """The index in the file as it was of the line that is now at [start]: what a message says to correct a header by."""
        moved = 0
        for at, taken, given in sorted(self.edits):
            if start < at + moved:
                break
            if start < at + moved + given:
                return at + min(start - at - moved, max(taken - 1, 0))
            moved += given - taken
        return start - moved

    def now(self, index):
        """Where the line at [index] of the file as it was is now; for one a hunk took out, what stands in its place."""
        moved = 0
        for at, taken, given in sorted(self.edits):
            if index < at:
                break
            if index < at + taken:
                return max(at + moved + min(index - at, max(given - 1, 0)), 0)
            moved += given - taken
        return index + moved

    def _put_in(self, start):
        """Whether the line that is now at [start] is one that a hunk put in."""
        moved = 0
        for at, taken, given in sorted(self.edits):
            if at + moved <= start < at + moved + given:
                return True
            moved += given - taken
        return False

    def lines(self, places):
        """The line numbers, in the file as it was, of the line indexes [places], for a message; the first eight of them."""
        shown = [str(self.was(start) + 1) for start in sorted(places) if not self._put_in(start)]
        more = (["..."] if len(shown) > 8 else []) + (["and what an earlier hunk added"] if len(shown) < len(places) else [])
        return ", ".join(shown[:8] + more)

    def add(self, hunk, runs):
        """[hunk] is in place: [runs] is [(line index, lines taken out there, lines put in), ...] of what it changed, all by
        the numbers from before it."""
        self.edits += [(self.was(at), taken, given) for at, taken, given in runs]
        self.gains.append((self._order(hunk), sum(given - taken for _, taken, given in runs)))


def _unsure(hunk, places, placed, drift, both):
    """What is wrong with a hunk whose text is at several [places], and what to do: the line it names has it and the one
    moved by [drift] too ([both]), or neither has."""
    trouble = (
        f"may be at line {hunk['line']}, or {abs(drift)} line(s) {'below' if drift > 0 else 'above'} it as the hunk before it was"
        if both
        else f"is not at line {hunk['line']}"
    )
    return (
        f"{trouble}, and its text is at {len(places)} places (lines {placed.lines(places)}). "
        f"Correct {'the line numbers' if both else 'its line number'}, or add context lines that only the right place has."
    )


def _place_by_number(where, lines, number, hunk, placed, drift):
    """
    (the line index where hunk [number] of the file [where] goes, how it matched), (None, None) where its text is nowhere:
    the line its header names (see _Placed.hint), or that line moved by as much as the hunk before it was ([drift]: the
    file changed above them both). Anywhere else, and where both lines hold it, its text must be the file's only one:
    `git apply` takes the nearest, which is another function's line when a header written by hand is a little off.
    """
    hint = placed.hint(hunk)
    if not hunk["before"]:
        return min(max(hint + drift, 0), len(lines)), "exact"
    places, how = _loose_places(lines, hunk["before"])
    named = [start for start in dict.fromkeys((hint, hint + drift)) if start in places]
    if len(named) == 1:
        return named[0], how
    if not named and lines and not lines[-1]:
        # The last newline's own empty element is no line: only a header that names it takes it for one.
        places = [start for start in places if start + len(hunk["before"]) < len(lines)] or places
    if len(places) > 1:
        raise S.ToolError(f"{where}: hunk {number} {_unsure(hunk, places, placed, drift, bool(named))}")
    return (places[0], how) if places else (None, None)


def _below_anchors(lines, anchors, first):
    """(the index of the line the last of [anchors] names, each looked for from the one before it and the first from
    [first] on, else from the top; the anchor no line holds, or None). A line is named by all of its text or by how it
    starts: git cuts a long header, and a model leaves the ``{`` or ``:`` off."""
    texts = [_collapse(line) for line in lines]
    at = first
    for anchor in anchors:
        want = _collapse(anchor)
        # A whole word before a part of one: ``def main`` is not the start of ``def main_loop():`` where both are there.
        word = re.compile(re.escape(want) + (r"(?!\w)" if re.search(r"\w$", want) else ""))
        tests = (lambda text, want=want: text == want), word.match, (lambda text, want=want: text.startswith(want))
        spans = [range(at, len(texts))] + ([range(at)] if at == first else [])
        found = next((i for span in spans for test in tests for i in span if test(texts[i])), None)
        if found is None:
            return first, anchor
        at = found
    return at, None


def _place_added(change, lines, number, hunk, start, missing):
    """Where a hunk of added lines alone goes, at the end of the file or by its ``@@`` text; see _place_bare. That text says
    no place in a git diff, where it is the function that the hunk is somewhere in."""
    if hunk["at_end"]:
        change.notes.append(f"hunk {number} only adds lines; added at the end of the file")
        return len(lines) - (1 if lines[-1] == "" else 0), "exact"
    if hunk.get("marked") and hunk["anchors"] and missing is None:
        change.notes.append(f"hunk {number} only adds lines; added after line {start + 1}, which its @@ names; check the diff")
        return start + 1, "exact"
    raise S.ToolError(
        f"{_label(change.path)}: hunk {number} has a bare @@ and no context or removed lines, so there is "
        "nothing to place it by; write its header as @@ -a,b +c,d @@ or add a context line"
    )


def _bare_places(lines, number, hunk, placed, below, named):
    """(the places of a hunk with no line numbers, the one to take first; how its text matched; which that one is; what it
    says of its place that none of them is, or None): the places from the last of the line indexes [below] on, else from
    the first of them, which is the line its ``@@`` names where it is [named], else those before."""
    amiss = None
    last = len(lines) - len(hunk["before"]) - (1 if lines[-1] == "" else 0)
    from_there, after = below
    places, how = _loose_places(lines, hunk["before"], after)
    if not places and after > from_there:
        places, how = _loose_places(lines, hunk["before"], from_there)
        after = from_there
    if not places:
        places, how = _loose_places(lines, hunk["before"])
        places.reverse()  # the nearest before it
        amiss = "its lines are not below the line its @@ names" if named else None
        where = f"the first match before {'the line its @@ names' if named else 'the hunk before it'}, since its text is not after it"
    elif named:
        where = f"the first match {'after the hunk before it, ' * (after > from_there)}from line {placed.was(from_there) + 1} on, which its @@ names"
    else:
        where = "the first match " + ("after the hunk before it" if number > 1 else "from the top of the file")
    if hunk["at_end"] and last in places:
        return [last], how, "the end of the file", None
    return places, how, where, "its lines are not at the end of the file" if hunk.get("ends") else amiss


def _start_below(old, hunk, placed, before):
    """
    ((the index of the line that the ``@@`` of [hunk] names, the one from which its text is looked for), the anchor no line
    holds or None); both where the hunk [before] it ended when none is named. The line is looked for in the [old] file: an
    earlier hunk may have changed it since. [before] is (the first line of the old file that hunk names or changes, where
    it ended, whether it names one). A git diff names the function a hunk is in, which may be the one the hunk before it
    is in: the text is after that hunk then. In the other format it is the next such line, where there is one.
    """
    since, ended, sure = before
    if not hunk["anchors"]:
        return (ended, ended), None
    # The hunk before that names no line may be in the same function, which starts above it.
    at, starts = since, [since if sure else 0]
    if hunk.get("marked"):
        starts.insert(0, placed.was(ended))
    for first in starts:
        at, missing = _below_anchors(old, hunk["anchors"], first)
        if missing is not None:
            return (ended, ended), missing
        if at >= first:
            break
    hunk["named"] = at
    there = placed.now(at)
    return (there, max(there, ended)), None


def _place_bare(change, lines, old, number, hunk, placed, before):
    """
    (the line index where hunk [number] of [change]'s file goes, how it matched) for a hunk with no line numbers: the
    first place of its text below the line its ``@@`` names, else after the hunk [before] it (see _start_below), else the
    nearest before that. One that ends the file goes there. A note of the call says which place was taken and how many
    others hold the text.
    """
    below, missing = _start_below(old, hunk, placed, before)
    if not hunk["before"]:
        return _place_added(change, lines, number, hunk, below[0], missing)
    places, how, where, amiss = _bare_places(lines, number, hunk, placed, below, bool(hunk["anchors"]) and missing is None)
    if missing is not None:
        amiss = f"no line of the file starts with its @@ text '{missing}'"
    if amiss and len(places) > 1:
        raise S.ToolError(
            f"{_label(change.path)}: hunk {number}: {amiss}, and its text is at {len(places)} places (lines {placed.lines(places)}). "
            "Correct what says where it goes, or add context lines that only the right place has."
        )
    if not places:
        first = next((b for b in hunk["before"] if b.strip()), "")
        raise S.ToolError(f"{_label(change.path)}: hunk {number} (a bare @@) does not match the file.{_closest(change.after or '', first)}")
    many = len(_places(lines, hunk["before"]))
    others = f"; its text is also at {many - 1} other place(s)" if many > 1 else ""
    change.notes.append(
        f"hunk {number} has no line numbers; placed by its text at line {placed.was(places[0]) + 1}, {where}"
        f"{others}; check the diff"
    )
    return places[0], how


def _json_stream(text):
    """The JSON values of a stream that holds one per line, read with the JSON decoder rather than by
    splitting lines: a match whose text holds a carriage return, a form feed or U+2028 would otherwise
    cut its line in two, and the match be dropped without a word or written back changed."""
    decoder = json.JSONDecoder()
    found = []
    at = 0
    while at < len(text):
        if text[at] in " \t\r\n":
            at += 1
            continue
        try:
            value, at = decoder.raw_decode(text, at)
        except ValueError:
            # Not JSON from here: the rest is ast-grep's own text, which the caller reports.
            break
        if isinstance(value, dict):
            found.append(value)
    return found


def _ending_of(line):
    """The line ending [line] of a file ends with, as it is held after _split_keep: "\r" or nothing."""
    return "\r" if line.endswith("\r") else ""


def _split_keep(text):
    """The lines of [text] split at "\n" only. Each keeps a trailing "\r", and whatever else the file holds
    between two newlines stays as it is: str.splitlines() would also cut at \r, \f, \v, \x85, \u2028 and
    \u2029, and joining again with one newline would silently rewrite the whole file."""
    return text.split("\n")


# A file's hunks placed and applied line by line, with how each line and the file end; the complexity predates the ways
# a hunk is placed. skipcq: PY-R1000
def _apply_hunks(change, hunks):
    text = change.after or ""
    newline = "\r\n" if "\r\n" in text else "\n"
    # After _split_keep a file ending with "\n" has an empty last element, which is that newline and
    # not a line. Every other element keeps its trailing "\r", half of a CRLF ending.
    lines = _split_keep(text)
    final = bool(lines) and lines[-1] == ""
    count = len(lines) - (1 if final else 0)
    placed = _Placed()
    # How far from its line the last hunk with one was found: the lines the file gained or lost above it.
    drift = 0
    # What a hunk with no line numbers is looked for by: the file as it was, the first line there that the last hunk placed
    # names or changes, where that hunk ended, and whether it names one.
    old = list(lines)
    before = 0, 0, False
    # Bare hunks can be placed out of order, so the last hunk by number need not be the one at the end.
    any_bare = any(hunk["line"] is None for hunk in hunks)
    for number, hunk in enumerate(hunks, start=1):
        if hunk["line"] is None and not hunk["before"] and count == 0:
            # Only added lines, into a new or empty file: they are the whole file, so there is one place.
            hunk["line"] = 1
        bare = hunk["line"] is None
        if bare:
            start, how = _place_bare(change, lines, old, number, hunk, placed, before)
            hunk["line"] = placed.was(start) + 1
        else:
            hint = placed.hint(hunk)
            start, how = _place_by_number(_label(change.path), lines, number, hunk, placed, drift)
            if start is not None and hunk["before"]:
                drift = start - hint
        present = count + sum(gain for _, gain in placed.gains)
        if not hunk["before"] and start is not None:
            # Placed by its line number alone, which may name a line past the end of the file.
            start = min(start, present)
        if start is None:
            first = next((b for b in hunk["before"] if b.strip()), "")
            raise S.ToolError(
                f"{_label(change.path)}: hunk {number} (at line {hunk['line']}) does not match the file.{_closest(text, first)}"
            )
        if how != "exact":
            change.notes.append(f"hunk {number} placed {how} at line {placed.was(start) + 1}")
        elif not bare and not any_bare and start != max(hint, 0) and hunk["before"]:
            change.notes.append(f"hunk {number} found at line {placed.was(start) + 1}, not {hunk['line']}")
        elif not bare and drift and not hunk["before"]:
            change.notes.append(
                f"hunk {number} only adds lines, which nothing but its number places; they went in after line {placed.was(start)}, "
                "moved as the hunk before it was; check the diff"
            )
        # One walk through the hunk as the patch gives it, with `at` on the file line each hunk line is
        # about. A context line is that file line, kept as it was. A "-" line is dropped. A "+" line is
        # new text and takes the ending of the file line it stands for: the one it replaces, else the
        # next one the hunk consumes, else the last one before it, so an edit in a CRLF file leaves no
        # LF lines inside it.
        # Each entry is [text, ending, bare]. The ending is a "\r" or nothing, as after _split_keep; the
        # "\n" comes back when the lines are joined. "bare" marks a line that was the file's last without
        # a newline: its missing "\r" then says nothing about the file's line endings.
        at = start
        block = []
        replaced = None
        # What it changes, for the numbers of the hunks after it: [the line index, lines taken out there, lines put in].
        runs = []
        for tag, body, own_cr in hunk["lines"]:
            if tag != " ":
                if not runs or at != runs[-1][0] + runs[-1][1]:
                    runs.append([at, 0, 0])
                runs[-1][1 if tag == "-" else 2] += 1
            if tag == "+":
                # The "\r" the patch itself ends this line with is an ending of its own: a file with no
                # line ending yet, or none at all, could not supply one.
                following = at if at < len(lines) and lines[at] else at - 1 if at else None
                stands = replaced if replaced is not None else following
                cr = "\r" if own_cr else _ending_of(lines[stands]) if stands is not None else ""
                block.append([body, cr, not own_cr and stands == present - 1 and not final])
                replaced = None
                continue
            if tag == " ":
                kept = lines[at]
                block.append([kept[:-1] if kept.endswith("\r") else kept, _ending_of(kept), at == present - 1 and not final])
                replaced = None
            else:
                replaced = at
            at += 1
        # The last hunk, when it takes in the file's last line, decides how the file ends. A bare line
        # that is no longer last gets the file's whole ending; the new last line has none when the
        # marker says so.
        ends = (number == len(hunks) or any_bare) and at >= present
        for index, entry in enumerate(block):
            body, cr, bare = entry
            if bare and newline == "\r\n":
                cr = "\r"
            if ends and hunk["eof_after"] and index == len(block) - 1:
                cr = ""
            entry[2] = body + cr
        lines[start:at] = [entry[2] for entry in block]
        placed.add(hunk, runs)
        since = placed.was(start)
        before = min(since, hunk.get("named", since)), start + len(block), "named" in hunk
        if ends:
            if at == start and start and not final and block:
                # Only new lines came after the file's last line: it is no longer last.
                lines[start - 1] += "\r" if newline == "\r\n" else ""
            # Without the marker the new last line, new or kept, ends with the file's newline. What can
            # follow the hunk here is only that newline's own empty element, never a line.
            lines[start + len(block) :] = [] if hunk["eof_after"] else [""]
            final = bool(lines) and lines[-1] == ""
    # Put back exactly what was split: nothing outside the replaced lines changes. An entry with no
    # hunk (a rename that changed no line) leaves the file as it is.
    change.after = "\n".join(lines)


# Each entry of a patch: a file added, deleted, renamed or changed; the complexity predates changes of permissions alone.
# skipcq: PY-R1000
def tool_apply_patch(args):
    patch = args.get("patch")
    if not patch or not str(patch).strip():
        raise S.ToolError("patch is required: a unified diff such as `git diff` writes")
    base = S._resolve(args.get("path"))
    base = base if base.is_dir() else base.parent
    dry_run = _bool(args, "dry_run", False)
    files = parse_patch(str(patch))
    names = [n for f in files for n in (f["old"], f["new"]) if n != "/dev/null"]
    marked = any(f.get("marked") for f in files)  # its paths are written as they are
    strip = 1 if names and not marked and all(re.match(r"^[ab]/", n) for n in names) else 0
    root, note = _patch_root(files, strip, base)
    changes = {}
    order = []
    for entry in files:
        old = _strip_prefix(entry["old"], strip)
        new = _strip_prefix(entry["new"], strip)
        if old is None and new is None:
            continue
        targets = []
        for name in (old, new):
            if name is None:
                continue
            path = Path(name)
            path = Path(os.path.normpath(str(path if path.is_absolute() else root / path)))
            if not _inside(path, base):
                raise S.ToolError(f"{name} is outside {S._show(base)}; pass path to the folder the patch is for")
            targets.append(path)
        source = targets[0]
        key = str(source)
        if key not in changes:
            before, stamp = _load(source)
            changes[key] = Change(source, before, stamp)
            order.append(changes[key])
        change = changes[key]
        if old is None:
            if change.after is not None:
                raise S.ToolError(f"{_label(source)} already exists; the patch creates it")
            change.after = ""
            change.mode = entry.get("mode")
            _apply_hunks(change, entry["hunks"])
            change.notes.append("new file")
            continue
        if change.after is None:
            where = "" if root != base or base == Path.cwd() else f" (nor in the current folder {Path.cwd()})"
            raise S.ToolError(f"{_label(source)} does not exist{where}")
        if entry.get("whole"):
            change.after = None
            continue
        _apply_hunks(change, entry["hunks"])
        if entry.get("mode") is not None and change.had is not None:
            change.mode = _executable(change.had, entry["mode"])
        if new is None:
            if change.after.strip():
                raise S.ToolError(f"{_label(source)}: the patch deletes it but lines would be left")
            change.after = None
            continue
        if new != old:
            # A rename: the old path goes, the new one gets the content.
            dest = targets[1]
            if dest.exists():
                raise S.ToolError(f"{_label(dest)} already exists; the patch renames {_label(source)} to it")
            moved = Change(dest, None, None)
            moved.after = change.after
            # The file keeps the permissions it had: a script stays runnable, a private key stays private.
            moved.mode = change.had if change.mode is None else change.mode
            moved.notes.append(f"renamed from {_label(source)}")
            change.after = None
            changes[str(dest)] = moved
            order.append(moved)
    if not dry_run:
        _commit(order)
    hunks = sum(len(f["hunks"]) for f in files)
    return _report(f"Patch with {hunks} hunk(s) in {len(files)} file(s) {'checked' if dry_run else 'applied'}.{note}", order, dry_run, args)


def _patch_root(files, strip, base):
    """
    The folder a patch's relative paths are read from, and a note when it is not [base]: [base] (the
    path argument), or else the current folder, where files_edit and this tool's own replies write paths
    from, when the patch's existing files are all there and not all under [base]. A patch that only
    creates files goes by whose folders exist. Paths are still kept inside [base] either way.
    """
    cwd = Path.cwd()
    if cwd == base:
        return base, ""
    existing, created = [], []
    for entry in files:
        old = _strip_prefix(entry["old"], strip)
        new = _strip_prefix(entry["new"], strip)
        if old is not None and not Path(old).is_absolute():
            existing.append(old)
        elif old is None and new is not None and not Path(new).is_absolute():
            created.append(new)
    if existing:
        fits = [root for root in (base, cwd) if all(Path(root, name).is_file() for name in existing)]
    else:
        fits = [root for root in (base, cwd) if created and all(Path(root, name).parent.is_dir() for name in created)]
    if fits and fits[0] == cwd:
        return cwd, f" Its paths were read from the current folder {cwd}, as files_edit writes them, since they are not under {_label(base)}."
    return base, ""


# ----------------------------------------------------------------------------- files_structural_replace


def tool_structural_replace(args):
    pattern = args.get("pattern")
    rewrite = args.get("rewrite")
    language = str(args.get("language") or "").strip()
    if not pattern or rewrite is None or not language:
        raise S.ToolError("pattern, rewrite and language are required")
    if re.search(r"\$\$\$(?![A-Z_])", str(rewrite)):
        # An unnamed $$$ captures nothing, so ast-grep writes the three dollars out as they are and the
        # file ends up holding `console.info($$$)`. A named one ($$$ARGS) is captured and expanded.
        raise S.ToolError(
            "ast-grep writes an unnamed $$$ into the file as it is. Name it in both pattern and rewrite " +
                "(for example $$$ARGS), or edit the matches with files_edit."
        )
    root = S._resolve(args.get("path"))
    dry_run = _bool(args, "dry_run", True)
    binary = S._which("ast-grep")
    if binary is None:
        raise S.ToolError(
            "ast-grep is not installed in this environment. Install it with `npm install -g @ast-grep/cli` (needs Node.js), "
            "or use files_edit instead."
        )
    base = root if root.is_dir() else root.parent
    cmd = ["--pattern", str(pattern), "--rewrite", str(rewrite), "--lang", language, "--json=stream"]
    for glob in S._globs(args.get("glob")):
        cmd += ["--globs", glob]
    result = S.ast_grep_run(binary, cmd + [str(root)], base)
    if result is None:
        raise S.ToolError("ast-grep could not be started.")
    code, out, err = result
    if code not in (0, 1) and not out.strip():
        raise S.ToolError(err.strip() or f"ast-grep exited with {code}")
    per_file = {}
    for hit in _json_stream(out):
        offsets = hit.get("replacementOffsets") or (hit.get("range") or {}).get("byteOffset") or {}
        if "replacement" not in hit or "start" not in offsets:
            continue
        path = Path(base, hit.get("file", ""))
        per_file.setdefault(str(path.resolve()), []).append((offsets["start"], offsets["end"], hit["replacement"], hit.get("text", "")))
    if not per_file:
        # ast-grep exits 0 on a pattern it cannot parse and only says so on stderr.
        if S._pattern_error(err):
            raise S.ToolError(S._pattern_error(err))
        return f"No matches for the {language} pattern {pattern!r} under {S._show(root)}."
    expected = args.get("expected_count")
    total = sum(len(v) for v in per_file.values())
    if len(per_file) > MAX_FILES:
        raise S.ToolError(f"{total} matches in {len(per_file)} files; narrow path or glob (at most {MAX_FILES} files)")
    changes = []
    skipped = 0
    applied = 0
    for key, hits in sorted(per_file.items()):
        before, stamp = _load(key)
        if before is None:
            continue
        data = before.encode("utf-8")
        hits.sort()
        kept = []
        for start, end, replacement, text in hits:
            if kept and start < kept[-1][1]:
                skipped += 1
                continue
            if text and data[start:end].decode("utf-8", "replace") != text:
                raise S.ToolError(f"{_label(key)} changed while ast-grep read it; nothing was written. Call the tool again.")
            kept.append((start, end, replacement))
        out_bytes = bytearray()
        last = 0
        for start, end, replacement in kept:
            out_bytes += data[last:start]
            out_bytes += replacement.encode("utf-8")
            last = end
        out_bytes += data[last:]
        change = Change(key, before, stamp)
        change.after = out_bytes.decode("utf-8")
        changes.append(change)
        applied += len(kept)
    if expected is not None and int(expected) != applied:
        raise S.ToolError(f"expected {int(expected)} replacement(s) but the pattern matched {applied}; nothing was written")
    if not dry_run:
        _commit(changes)
    extra = []
    if skipped:
        extra.append(f"{skipped} match(es) inside another match were left for a second run.")
    header = f"{applied} replacement(s) of the {language} pattern {pattern!r} in {len(changes)} file(s)."
    return _report(header, changes, dry_run, args, extra)


# ----------------------------------------------------------------------------- files_rename_symbol


_IDENTIFIER = re.compile(r"[A-Za-z_$][\w$]*")
_JVM_IMPORT = re.compile(r"^\s*import\s+(?:static\s+)?([\w.]+)")
_JS_SPEC = re.compile(r"""(?:\bfrom\s+|\brequire\s*\(\s*|^\s*import\s+)['"]([^'"]+)['"]""")
_PY_FROM_LINE = re.compile(r"^\s*from\s+(\.*[\w.]*)\s+import\b")


def _graph():
    graph = S.MODULES.get("andcode_files_graph") if "MODULES" in S._ns else None
    if graph is None:
        raise S.ToolError("files_rename_symbol needs the call graph tools (andcode-files-graph.py), which are not installed")
    return graph


def _import_names_target(graph, model, path, text, target, root):
    """True when the import on [text] brings in [target], False when it names something else."""
    family = graph._family(model["lang"])
    if family == "jvm":
        match = _JVM_IMPORT.match(text)
        if not match:
            return False
        package = graph._TARGET_MODELS.get(target.path, {}).get("pkg", "")
        # A member of a companion object is imported by the object's name and by the class around it:
        # `import demo.Holder.Companion.make` and `import demo.Holder.make` both bring it in.
        names = {".".join([p for p in [package] + scope + [target.name] if p]) for scope in S.scope_variants(target.scope, target.companion)}
        return match.group(1) in names
    if family == "python":
        match = _PY_FROM_LINE.match(text)
        if not match:
            return False
        return graph._py_module_matches(match.group(1), path, graph._parts_without_suffix(target.path, root), root)
    if family == "js":
        match = _JS_SPEC.search(text)
        return bool(match) and graph._js_spec_matches(match.group(1), path, target.path, root)
    return False


def _overrides(graph, model, symbol, target, path):
    """
    True when [symbol] is a method of a class that extends or implements the target method's class, or
    of an object expression written as that class: Kotlin `object : Shape { ... }`, Java `new Shape() { ... }`.
    The methods of those have the enclosing function as their scope, not a class the model knows as a
    subtype, so they used to be skipped without a word: renaming Shape.area then left
    `override fun area()` behind in the object expression, and the file no longer compiled.
    """
    if not target.member or not symbol["sc"]:
        return False
    cls = target.scope.split(".")[-1]
    own = symbol["sc"].split(".")[-1]
    if cls in model.get("sup", {}).get(own, ()):
        return True
    pattern = graph._ANON.get(model.get("lang", ""))
    if not pattern:
        return False
    text = S._read_text(path)
    if text is None:
        return False
    lines = text.split("\n")
    enclosing = next((s for s in model["syms"] if s["n"] == own and s["s"] <= symbol["s"] <= (s["e"] or s["s"])), None)
    start = enclosing["s"] if enclosing else max(1, symbol["s"] - 3)
    written = re.compile(pattern.format(name=re.escape(cls)))
    return any(written.search(lines[number - 1]) for number in range(start, symbol["s"]) if 0 < number <= len(lines))


def _non_source_mentions(root, name):
    rg = S._rg()
    if not rg:
        return _non_source_mentions_slow(root, name)
    cmd = [rg, "-l", "-w", "-F", "--no-messages", "--max-filesize", "1M"]
    for ext in sorted(S.SOURCE_EXTENSIONS):
        cmd += ["-g", f"!*{ext}"]
    result = S._run(cmd + ["-e", name, "--", str(root)], cwd=str(root))
    if result is None or result[0] not in (0, 1):
        return []
    return sorted(line for line in result[1].splitlines() if line.strip())


def _non_source_mentions_slow(root, name, limit=1_000_000):
    """The same search without ripgrep: whole-word matches in files that are not source code."""
    word = re.compile(rf"(?<![\w$]){re.escape(name)}(?![\w$])")
    found = []
    for path in S.list_files(root):
        if path.suffix in S.SOURCE_EXTENSIONS:
            continue
        try:
            if path.stat().st_size > limit:
                continue
            text = path.read_text(encoding="utf-8")
        except (OSError, UnicodeDecodeError):
            continue
        if word.search(text):
            found.append(str(path))
    return found


def tool_rename_symbol(args):
    graph = _graph()
    new_name = str(args.get("new_name") or "").strip()
    if not _IDENTIFIER.fullmatch(new_name):
        raise S.ToolError("new_name must be a plain identifier, like renderReport")
    root = graph._project_root(args)
    targets, hits = graph.resolve_targets(root, args.get("symbol"), args.get("file"), args.get("line"))
    target = targets[0]
    name = target.name
    if target.kind == "file" or name in ("__init__", "constructor", "init"):
        raise S.ToolError("rename the class instead of its constructor")
    if new_name == name:
        raise S.ToolError("new_name is the current name")
    level_name = str(args.get("confidence") or "likely").strip().lower()
    if level_name not in graph.LEVELS:
        raise S.ToolError("confidence must be exact, likely or possible")
    min_level = graph.LEVELS[level_name]
    dry_run = _bool(args, "dry_run", True)

    graph._TARGET_MODELS[target.path] = graph.models_for([target.path]).get(target.path, {})
    defs = graph.definitions_in(hits, [name]).get(name, [])
    same_family = [d for d in defs if graph._family(graph._language(d[0]) or "") == graph._family(target.lang)]
    unique = len(same_family) <= 1
    target_model = graph._TARGET_MODELS[target.path]
    for symbol in target_model.get("syms", []):
        if symbol["n"] == new_name and symbol["sc"] == target.scope:
            raise S.ToolError(f"{_label(target.path)}:{symbol['s']} already defines {new_name} in the same scope")

    models = graph.models_for(sorted(hits))
    picks = {}  # path -> [(line, column, level)]
    doubtful = []
    quiet = []
    for path, lines in sorted(hits.items()):
        model = models.get(path)
        if not model:
            continue
        for number, text, found in lines:
            for word, column in found:
                if word != name:
                    continue
                level = None
                defined_here = [s for s in model["syms"] if s["s"] == number and s["n"] == name]
                if path == target.path and number in target.lines:
                    level = 3
                elif defined_here:
                    if any(_overrides(graph, model, s, target, path) for s in defined_here):
                        level = 2
                    else:
                        continue
                elif graph._IMPORT_LINE.search(text):
                    if _import_names_target(graph, model, path, text, target, root):
                        level = 3
                    else:
                        continue
                else:
                    site = graph.classify(model, path, number, text, name, column)
                    if site is None:
                        quiet.append((path, number, text))
                        continue
                    symbol = graph._enclosing(model, number)
                    caller = graph.Node(path, symbol, model["lang"])
                    if symbol is None:
                        caller.lines = (number,)
                    level = graph.assess(site, target, model, caller, root, unique)
                    if level is None:
                        continue
                if level >= min_level:
                    picks.setdefault(path, []).append((number, column, level))
                else:
                    doubtful.append((path, number, text, level))

    changes = []
    counts = {3: 0, 2: 0, 1: 0}
    for path, spots in sorted(picks.items()):
        before, stamp = _load(path)
        # At "\n" only, as for a patch: splitlines() would also cut at a "\r", a form feed or U+2028
        # inside a line, and the line numbers ripgrep reported would no longer line up.
        lines = _split_keep(before)
        for number, column, level in sorted(spots, key=lambda s: (s[0], -s[1])):
            line = lines[number - 1]
            if line[column : column + len(name)] != name:
                raise S.ToolError(f"{_label(path)}:{number} changed while it was read; nothing was written. Call the tool again.")
            lines[number - 1] = line[:column] + new_name + line[column + len(name) :]
            counts[level] += 1
        change = Change(path, before, stamp)
        # _split_keep took out the "\n" between lines; they go back in, and whatever ended the text
        # (none, or an empty last element standing for a final newline) ends it again.
        change.after = "\n".join(lines)
        changes.append(change)
    if not dry_run:
        _commit(changes)

    label = f"{target.scope}.{name}" if target.scope else name
    total = sum(counts.values())
    header = (
        f"Rename {target.kind} {label} ({_label(target.path)}:{target.line}) to {new_name}: {total} occurrence(s) in "
        f"{len(changes)} file(s) ({counts[3]} exact, {counts[2]} likely" + (f", {counts[1]} possible" if counts[1] else "") + ")."
    )
    extra = []
    if doubtful:
        extra.append(f"Left alone, below the {level_name} confidence (check these by hand, or call again with confidence: possible):")
        # One row per line: two uses on one line read as one place to look, said once.
        per_line = {}
        for path, number, text, _ in doubtful:
            text, uses = per_line.get((path, number), (text, 0))
            per_line[(path, number)] = (text, uses + 1)
        for (path, number), (text, uses) in list(per_line.items())[:20]:
            times = f" ({uses} use(s))" if uses > 1 else ""
            extra.append(f"  {_label(path)}:{number}{times}: {S._shorten(text.strip(), 140)}")
        if len(per_line) > 20:
            extra.append(f"  … and {len(per_line) - 20} more")
    if quiet:
        first = ", ".join(f"{_label(p)}:{n}" for p, n, _ in quiet[:5])
        extra.append(f"{len(quiet)} mention(s) in comments or strings left alone ({first}{', …' if len(quiet) > 5 else ''}).")
    others = _non_source_mentions(root, name)
    if others:
        shown = ", ".join(_label(Path(root, p)) for p in others[:8])
        extra.append(f"Non-source files that mention {name}, not changed: {shown}{', …' if len(others) > 8 else ''}.")
    if target.is_class and Path(target.path).stem == name:
        extra.append(f"The file {_label(target.path)} is named after the class; rename the file yourself if the language needs it (Java does).")
    return _report(header, changes, dry_run, args, extra)


# ----------------------------------------------------------------------------- registration


def _tools():
    path = S.PATH_PROP
    dry_run_on = {"type": "boolean", "description": "Default true: return the diff without writing. Pass false to write."}
    dry_run_off = {"type": "boolean", "description": "Return the diff without writing. Default false."}
    max_chars = {"type": "integer", "description": f"Diff budget in characters. Default {DEFAULT_DIFF_CHARS}."}
    return [
        {
            "name": "files_edit",
            "description": (
                "Use instead of several edit calls: many old_text -> new_text edits across files in one call, all written or none. "
                "Edits to one file apply in order. old_text that misses by whitespace or indentation still matches (new_text is "
                "re-indented; the reply says so). new_text's later lines keep the file's indentation, also when old_text starts "
                "partway through a line. Empty old_text creates a file. Returns the diff."
            ),
            "inputSchema": {
                "type": "object",
                "properties": {
                    "edits": {
                        "type": "array",
                        "description": "The edits, applied in order; all are written or none.",
                        "items": {
                            "type": "object",
                            "properties": {
                                "path": {"type": "string", "description": "File to edit, relative to the project or absolute inside it."},
                                "old_text": {"type": "string", "description": "Text to replace; must match one place unless replace_all. Empty creates the file."},
                                "new_text": {"type": "string", "description": "What replaces old_text; empty deletes it."},
                                "replace_all": {"type": "boolean", "description": "Replace every match. Default false."},
                            },
                            "required": ["path", "old_text", "new_text"],
                        },
                    },
                    "dry_run": dry_run_off,
                    "max_chars": max_chars,
                },
                "required": ["edits"],
            },
            "annotations": {"title": "Edit files", **WRITES},
        },
        {
            "name": "files_apply_patch",
            "description": (
                "Use instead of many edits for a large change: applies a unified diff (git diff format) or a *** Begin Patch one under path, all files or none. "
                "Hunks are placed by their text, so whitespace differences and wrong line numbers or counts don't matter, unless "
                "the text is in several places. Creates, deletes and renames files. Returns the diff as applied."
            ),
            "inputSchema": {
                "type": "object",
                "properties": {
                    "patch": {"type": "string", "description": "A unified diff in git format (--- a/path, +++ b/path, @@ hunks), or *** Begin Patch with *** Update File: path (Add, Delete, Move to) and @@ hunks. Hunks are placed by their text; line numbers need to be right only where that text repeats."},
                    "path": {"type": "string", "description": "Folder the patch's paths are relative to, and the files it may change. Default '.'. Paths as files_edit and replies write them (from the current folder) are taken too when the files are not under path."},
                    "dry_run": dry_run_off,
                    "max_chars": max_chars,
                },
                "required": ["patch"],
            },
            "annotations": {"title": "Apply patch", **WRITES},
        },
        {
            "name": "files_structural_replace",
            "description": (
                "Use instead of edits for the same code change in many places: an ast-grep pattern and rewrite with $VARS, e.g. "
                "'Log.d($TAG, $MSG)' -> 'logger.debug($MSG)'. Comments and strings are left alone. Previews a diff by default; "
                "dry_run: false writes. Needs ast-grep."
            ),
            "inputSchema": {
                "type": "object",
                "properties": {
                    "pattern": {"type": "string", "description": "An ast-grep pattern: $NAME matches one node, $$$ any number, e.g. 'Log.d($TAG, $MSG)'."},
                    "rewrite": {"type": "string", "description": "What replaces each match, reusing the pattern's $NAMES, e.g. 'logger.debug($MSG)'."},
                    "language": {"type": "string", "description": "e.g. kotlin, java, python, typescript, tsx, go, rust."},
                    "path": path,
                    "glob": {"type": "array", "items": {"type": "string"}, "description": "Only files matching these globs (! to exclude)."},
                    "expected_count": {"type": "integer", "description": "Write only if exactly this many replacements match."},
                    "dry_run": dry_run_on,
                    "max_chars": max_chars,
                },
                "required": ["pattern", "rewrite", "language"],
            },
            "annotations": {"title": "Structural replace", **WRITES},
        },
        {
            "name": "files_rename_symbol",
            "description": (
                "Use instead of search and edit to rename a class, function or method: changes its definition and the uses the call "
                "graph ties to it (imports, packages, receiver types), skipping same-named code; doubtful uses, comments, strings and "
                "non-source files are listed, not changed. Previews a diff by default; dry_run: false writes."
            ),
            "inputSchema": {
                "type": "object",
                "properties": {
                    "symbol": {"type": "string", "description": "'render', 'Report.render' or 'tools.report.render'."},
                    "new_name": {"type": "string", "description": "The new name, a plain identifier like renderReport."},
                    "file": {"type": "string", "description": "File that defines the symbol, when the name has several definitions."},
                    "line": {"type": "integer", "description": "A line inside the wanted definition."},
                    "path": path,
                    "confidence": {
                        "type": "string",
                        "enum": ["exact", "likely", "possible"],
                        "description": "Lowest confidence to rename (as in files_impact). Default likely.",
                    },
                    "dry_run": dry_run_on,
                    "max_chars": max_chars,
                },
                "required": ["symbol", "new_name"],
            },
            "annotations": {"title": "Rename symbol", **WRITES},
        },
    ]


def register(namespace):
    """Called by the files server with its globals(); returns (tool definitions, handlers)."""
    global S
    S = _Server(namespace)
    handlers = {
        "files_edit": tool_edit,
        "files_apply_patch": tool_apply_patch,
        "files_structural_replace": tool_structural_replace,
        "files_rename_symbol": tool_rename_symbol,
    }
    return _tools(), handlers
