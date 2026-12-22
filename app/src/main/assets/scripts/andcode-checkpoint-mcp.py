#!/usr/bin/env python3
"""AndCode guest checkpoint MCP server (stdlib only).

Lets an agent save the project's files before a risky change and put them back afterwards, in one
call each, without touching the project's own git history:

- The checkpoints live in the same shadow history the app keeps its per-turn restore points in
  (``ShadowSnapshots`` on the app side): a separate git directory under the guest's home, one per
  workspace, pointed at the workspace with ``--work-tree``. Agent checkpoints are held by refs
  under ``refs/checkpoints/``, so the app's own pruning of ``refs/snapshots/`` never drops them,
  and the newest ``KEEP_CHECKPOINTS`` are kept.
- What is saved matches the app's snapshots: dependency and build folders, gitignored files and
  nested git repositories are left out, and a restore refuses (changing nothing) rather than
  overwrite an ignored file in its way.
- A folder inside such a nested repository (a clone in the chat's folder) gets a history of its
  own, rooted at that repository and named as the app would name one for it, since its parent's
  history has none of its files.
- Every restore first saves the files as they are, and returns that checkpoint's id, so a restore
  can itself be undone.
- A restore can be limited to some paths, so one bad file goes back without losing the rest.

Speaks MCP over stdio (newline-delimited JSON-RPC) with no third-party deps so it runs on the
bare runtime rootfs python3.
"""

import fcntl
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
from pathlib import Path

# Keep in step with ShadowSnapshots.ROOT on the app side.
ROOT = "/root/.local/share/and-code/snapshots"
# Keep in step with ShadowSnapshots.EXCLUDED: a checkpoint must leave out what the app's do.
EXCLUDED = [
    "node_modules/",
    ".gradle/",
    "build/",
    "dist/",
    "target/",
    ".venv/",
    "venv/",
    "__pycache__/",
    ".next/",
    ".nuxt/",
    ".cache/",
    ".andcode-attachments/",
    # What the app writes in the workspace's .and-code folder: the whole output of what the run tools ran,
    # the request queues of its bridges, and the helper APK it stages there. What a project keeps there
    # itself (actions.json, startup-commands.json) is the project's own, and is kept.
    ".and-code/shell/",
    ".and-code/watch-bridge/",
    ".and-code/sessions-bridge/",
    ".and-code/android-bridge/",
    ".and-code/agent-display/",
    "*.andcode-save",
    "*.andcode-edit",
]
# The file in each history naming its workspace (ShadowSnapshots.WORKSPACE_FILE).
WORKSPACE_FILE = "andcode-workspace"
KEEP_CHECKPOINTS = 30
TURN_SNAPSHOTS_LISTED = 5
SAVE_TIMEOUT_S = 60
COMMAND_TIMEOUT_S = 60
# The checkout itself; a restore cut short here is put back like a refused one.
RESTORE_TIMEOUT_S = 60
ROLLBACK_TIMEOUT_S = 60
# How long one call waits for another agent's checkpoint on the same folder.
LOCK_WAIT_S = 60
MAX_DIFF_CHARS = 30_000
LOCK_RETRIES = 4
HASH = re.compile(r"^[0-9a-f]{40}$")
PREFIX = re.compile(r"^[0-9a-f]{7,40}$")
REFUSED_GIT = (
    "would be overwritten by checkout",
    "would be removed by checkout",
    "would lose untracked files in them",
)


class CheckpointError(RuntimeError):
    pass


def git_dir(root: str, workspace: str) -> str:
    """One history per workspace, named by a hash of its path, exactly as the app names it."""
    return f"{root}/" + hashlib.sha256(workspace.encode("utf-8")).hexdigest()[:16]


def contains_histories(root: str, workspace: str) -> bool:
    folder = workspace.rstrip("/")
    return folder == "" or root == folder or root.startswith(folder + "/")


def _git_base(root: str, workspace: str) -> list:
    return [
        "git",
        f"--git-dir={git_dir(root, workspace)}",
        f"--work-tree={workspace}",
        "-c",
        "core.quotepath=off",
        "-c",
        "core.hooksPath=/dev/null",
        "-c",
        "commit.gpgsign=false",
        "-c",
        "gc.auto=0",
        "-c",
        "user.name=AndCode",
        "-c",
        "user.email=andcode@localhost",
    ]


# Settings that change what git stores for a file: clean filters and line endings.
CONTENT_SETTINGS = r"^(filter\..*\.(clean|process)|core\.(autocrlf|eol|attributesfile|safecrlf))$"


class History:
    """The shadow history of one workspace."""

    def __init__(self, root: str, workspace: str, passed_over: str = ""):
        self.root = root
        self.workspace = workspace
        self.dir = git_dir(root, workspace)
        # The parent folder whose history leaves this one out, as a nested git repository.
        self.passed_over = passed_over

    def git(self, *args, check=True, input_bytes=None, env=None, timeout=None) -> str:
        full_env = dict(os.environ)
        full_env.pop("GIT_DIR", None)
        full_env.pop("GIT_WORK_TREE", None)
        full_env.pop("GIT_INDEX_FILE", None)
        if env:
            full_env.update(env)
        for attempt in range(LOCK_RETRIES):
            result = subprocess.run(
                _git_base(self.root, self.workspace) + list(args),
                cwd=self.workspace,
                input=input_bytes,
                capture_output=True,
                timeout=timeout or COMMAND_TIMEOUT_S,
                env=full_env,
            )
            err = result.stderr.decode("utf-8", "replace")
            # The app may be snapshotting the same folder for another chat: wait for its lock.
            if result.returncode != 0 and "index.lock" in err and attempt < LOCK_RETRIES - 1:
                time.sleep(0.5 * (attempt + 1))
                continue
            break
        out = result.stdout.decode("utf-8", "replace")
        if check and result.returncode != 0:
            raise CheckpointError((err or out).strip() or f"git {args[0]} failed")
        return out if check else (result.returncode, out, err)

    def ensure(self) -> None:
        d = Path(self.dir)
        if not d.is_dir():
            d.mkdir(parents=True, exist_ok=True)
            subprocess.run(["git", "init", "-q", "--bare", self.dir], check=True, capture_output=True)
            subprocess.run(["git", f"--git-dir={self.dir}", "config", "core.bare", "false"], check=True, capture_output=True)
        # A lock left by a command that was killed at its time limit would fail every later one.
        lock = d / "index.lock"
        try:
            if lock.exists() and time.time() - lock.stat().st_mtime > 60:
                lock.unlink()
        except OSError:
            pass
        (d / "info").mkdir(exist_ok=True)
        (d / "info" / "exclude").write_text("\n".join(EXCLUDED + nested_repositories(self.workspace)) + "\n", encoding="utf-8")
        (d / WORKSPACE_FILE).write_text(self.workspace, encoding="utf-8")

    def stage_all(self, env=None) -> str:
        """Stages the workspace as it is now and returns its tree."""
        ignored = self.git("ls-files", "-z", "-ci", "--exclude-standard", env=env)
        if ignored:
            # Files tracked before an ignore rule matched them: never write them back later.
            self.git(
                "rm",
                "-q",
                "-r",
                "--cached",
                "--ignore-unmatch",
                "--pathspec-from-file=-",
                "--pathspec-file-nul",
                input_bytes=ignored.encode("utf-8"),
                env=env,
            )
        self.git("add", "-A", "--", ":/", env=env, timeout=SAVE_TIMEOUT_S)
        return self.git("write-tree", env=env).strip()

    def save(self, label: str, seed: bool = True) -> str:
        self.ensure()
        seeded = seed and self.seed_from_project()
        try:
            tree = self.stage_all()
            commit = self.git("commit-tree", tree, "-m", f"checkpoint: {label}").strip()
            # Named by creation time so pruning keeps the newest even within one second.
            self.git("update-ref", f"refs/checkpoints/{time.time_ns():020d}-{commit}", commit)
            self.git("update-ref", "HEAD", commit)
            if seeded:
                self.own_borrowed_objects()
        except (CheckpointError, subprocess.TimeoutExpired):
            if seeded:
                # Never leave a history that needs the project's objects: start it again without them.
                self.forget_seed()
                return self.save(label, seed=False)
            raise
        self.prune()
        return commit

    def project_git(self) -> str:
        """The workspace's own .git folder when the workspace is the top of a plain git repository."""
        dot = os.path.join(self.workspace, ".git")
        if not os.path.isdir(dot) or not os.path.isfile(os.path.join(dot, "index")) or not os.path.isdir(os.path.join(dot, "objects")):
            return ""
        return dot

    def seed_from_project(self) -> bool:
        """
        The first save of a history whose workspace is a git repository (a clone) starts from that
        repository's index, borrowing its objects: git then hashes only the files changed since the
        repository's last commit or checkout, not every file (31 s for 15,000 files on a phone).
        own_borrowed_objects copies what the history uses before the save returns.
        """
        index = os.path.join(self.dir, "index")
        dot = self.project_git()
        if os.path.exists(index) or not dot:
            return False
        if self.git("rev-parse", "--verify", "-q", "HEAD", check=False)[0] == 0:
            return False  # an earlier history lost its index: stage it the usual way
        # A split or sparse index points at files of the project's own .git; a plain one is self-contained.
        if any(name.startswith("sharedindex.") for name in os.listdir(dot)):
            return False
        flags = subprocess.run(
            ["git", f"--git-dir={dot}", "config", "--get-regexp", r"^(core\.splitindex|index\.sparse|core\.sparsecheckout)$"],
            capture_output=True,
            text=True,
            timeout=COMMAND_TIMEOUT_S,
        )
        if any(line.split()[-1].lower() in ("true", "1", "yes", "on") for line in flags.stdout.splitlines() if line.split()):
            return False
        # The project's index holds what its own clean filters and line-ending settings made of each
        # file (a notebook stripped of its outputs, git-crypt's ciphertext, LF for CRLF), and a file
        # git is told to assume unchanged may differ from it. The history reads neither the project's
        # .git/config nor its info/attributes, so it would keep those blobs for files it never rehashes,
        # and a restore would write them back over the real files: such a project is staged from scratch.
        # Read in every scope with includes followed (include.path, includeIf, config.worktree) and compared
        # with what the history itself reads: a setting only the project sees stops the seed.
        project = subprocess.run(
            ["git", f"--git-dir={dot}", "config", "--get-regexp", CONTENT_SETTINGS],
            cwd=self.workspace,
            capture_output=True,
            text=True,
            timeout=COMMAND_TIMEOUT_S,
        )
        code, own, _ = self.git("config", "--get-regexp", CONTENT_SETTINGS, check=False)
        if project.returncode not in (0, 1) or code not in (0, 1) or project.stdout.strip() != own.strip():
            return False
        if os.path.exists(os.path.join(dot, "info", "attributes")):
            return False
        alternates = os.path.join(self.dir, "objects", "info", "alternates")
        try:
            os.makedirs(os.path.dirname(alternates), exist_ok=True)
            with open(os.path.join(dot, "index"), "rb") as src, open(index + ".seed", "wb") as dst:
                dst.write(src.read())
                written = os.fstat(src.fileno())
            # Its own time kept, as in current_tree: git's racy-entry check depends on it.
            os.utime(index + ".seed", ns=(written.st_atime_ns, written.st_mtime_ns))
            with open(alternates, "w", encoding="utf-8") as f:
                f.write(os.path.abspath(os.path.join(dot, "objects")) + "\n")
            os.replace(index + ".seed", index)
            # Lower-case tags are assumed unchanged, S is skip-worktree: git would not look at those files.
            tags = self.git("ls-files", "-v", "-z")
            if any(entry[:1].islower() or entry[:1] == "S" for entry in tags.split("\0") if entry):
                self.forget_seed()
                return False
            # Submodules are nested repositories, which the history leaves out.
            listed = self.git("ls-files", "-s", "-z")
            links = [line.split("\t", 1)[1] for line in listed.split("\0") if line.startswith("160000 ")]
            if links:
                self.git("rm", "-q", "--cached", "--pathspec-from-file=-", "--pathspec-file-nul", input_bytes="\0".join(links).encode("utf-8"))
        except (OSError, CheckpointError, subprocess.TimeoutExpired):
            self.forget_seed()
            return False
        return True

    def own_borrowed_objects(self) -> None:
        """Copies the objects the history borrowed into a pack of its own, then stops borrowing: the
        project's own gc or a re-clone must never take a checkpoint's files with it."""
        # No delta search (window 0): on a phone it would cost more than the hashing the seed saved.
        self.git("-c", "pack.window=0", "repack", "-a", "-d", "-q", timeout=SAVE_TIMEOUT_S)
        os.remove(os.path.join(self.dir, "objects", "info", "alternates"))
        self.git("fsck", "--connectivity-only", "--no-dangling", "--no-progress", timeout=SAVE_TIMEOUT_S)

    def forget_seed(self) -> None:
        """Drops a seeded index, the history's borrowing and what a save made with them (a seeded
        history is new, so all of its refs), so the next save stages from scratch."""
        for leftover in ("objects/info/alternates", "index", "index.seed"):
            try:
                os.remove(os.path.join(self.dir, leftover))
            except OSError:
                pass
        for ref in self.git("for-each-ref", "--format=%(refname)", "refs/checkpoints", check=False)[1].split():
            self.git("update-ref", "-d", ref, check=False)
        self.git("update-ref", "-d", "HEAD", check=False)

    def prune(self) -> None:
        refs = self.git("for-each-ref", "--sort=-refname", "--format=%(refname)", "refs/checkpoints").split()
        for ref in refs[KEEP_CHECKPOINTS:]:
            self.git("update-ref", "-d", ref)

    def entries(self) -> list:
        """Agent checkpoints and the app's turn-start snapshots, newest first."""
        if not Path(self.dir).is_dir():
            return []
        fmt = "%(objectname)%09%(committerdate:unix)%09%(refname)%09%(contents:subject)"
        # Checkpoint refs are named by creation time, which orders them even within one second.
        mine = self.git("for-each-ref", "--sort=-refname", f"--format={fmt}", "refs/checkpoints")
        app = self.git("for-each-ref", "--sort=-committerdate", f"--format={fmt}", "refs/snapshots")
        lines = sorted((mine + app).splitlines(), key=lambda line: -int(line.split("\t", 2)[1]) if line.count("\t") >= 3 else 0)
        items, turns, seen = [], 0, set()
        for line in lines:
            parts = line.split("\t", 3)
            if len(parts) < 4:
                continue
            commit, when, ref, subject = parts
            if commit in seen:
                # The app adopts a history's HEAD as its first restore point: list it once.
                continue
            seen.add(commit)
            if ref.startswith("refs/checkpoints/"):
                label = subject[len("checkpoint: ") :] if subject.startswith("checkpoint: ") else subject
                items.append({"id": commit, "kind": "checkpoint", "label": label, "time": int(when)})
            else:
                turns += 1
                if turns <= TURN_SNAPSHOTS_LISTED:
                    items.append({"id": commit, "kind": "turn-start", "label": "before a message you were sent", "time": int(when)})
        return items

    def resolve(self, ident: str) -> str:
        ident = (ident or "").strip().lower()
        if not PREFIX.match(ident):
            raise CheckpointError("id must be a checkpoint id from checkpoint_list (7 to 40 hex characters)")
        if not Path(self.dir).is_dir():
            raise CheckpointError("no checkpoints for this folder yet")
        out = self.git("for-each-ref", "--format=%(objectname)", "refs/checkpoints", "refs/snapshots")
        matches = sorted({c for c in out.split() if c.startswith(ident)})
        if not matches:
            raise CheckpointError(f"no checkpoint {ident} for this folder; see checkpoint_list")
        if len(matches) > 1:
            raise CheckpointError(f"{ident} matches more than one checkpoint; give more characters")
        return matches[0]

    def current_tree(self) -> str:
        """The workspace's tree now, staged in a throwaway index so the history is left as it is."""
        self.ensure()
        with tempfile.TemporaryDirectory(prefix="andcode-checkpoint-") as tmp:
            index = os.path.join(tmp, "index")
            source = os.path.join(self.dir, "index")
            if os.path.exists(source):
                with open(source, "rb") as src, open(index, "wb") as dst:
                    dst.write(src.read())
                    written = os.fstat(src.fileno())
                # The copy keeps the index's own time. Git trusts an entry whose size, times and inode
                # match the file, and comparing in whole seconds, it re-reads only those changed in the
                # second the index was written in (its racy-git check). A copy dated now would turn that
                # check off, so a same-size rewrite in that second went unseen by checkpoint_diff.
                os.utime(index, ns=(written.st_atime_ns, written.st_mtime_ns))
            return self.stage_all(env={"GIT_INDEX_FILE": index})

    def ignored_in_way(self, target: str, paths: list) -> str:
        """The first file of [target] that is ignored now and exists: a restore would overwrite it."""
        listed = self.git("ls-tree", "-r", "-z", target, "--", *paths) if paths else self.git("ls-tree", "-r", "-z", target)
        names = [entry.split("\t", 1)[1] for entry in listed.split("\0") if "\t" in entry and not entry.startswith("160000 ")]
        if not names:
            return ""
        code, out, _ = self.git("check-ignore", "--no-index", "--stdin", "-z", input_bytes="\0".join(names).encode("utf-8"), check=False)
        if code not in (0, 1):
            return ""
        for name in out.split("\0"):
            if name and (os.path.lexists(os.path.join(self.workspace, name))):
                return name
        return ""

    def restore(self, target: str, paths: list) -> str:
        before = self.save(f"before restoring {target[:12]}")
        in_way = self.ignored_in_way(target, paths)
        if in_way:
            raise CheckpointError(
                f"nothing was changed: restoring would overwrite {in_way}, which checkpoints don't keep (ignored or excluded). "
                "Move it aside, or restore only other paths."
            )
        try:
            if paths:
                # Restore defaults to no-overlay: files under the paths that the checkpoint lacks are removed.
                code, out, err = self.git(
                    "restore", f"--source={target}", "--staged", "--worktree", "--", *literal(paths), check=False, timeout=RESTORE_TIMEOUT_S
                )
            else:
                code, out, err = self.git("checkout", "-q", "--no-overwrite-ignore", "--detach", target, check=False, timeout=RESTORE_TIMEOUT_S)
        except subprocess.TimeoutExpired:
            code, out, err = -1, "", "timed out: the folder may be too big to restore at once; pass paths"
        if code == 0:
            # The app's next snapshot stages the folder afresh, so whatever the index holds now is fine.
            return before
        # Cut short or refused: put everything back as it was just before.
        if code == -1:
            # Only the killed git's own lock: any other is a live one, the app's included.
            try:
                (Path(self.dir) / "index.lock").unlink()
            except OSError:
                pass
        try:
            back = self.git("reset", "-q", "--hard", before, check=False, timeout=ROLLBACK_TIMEOUT_S)[0] == 0
            if back and code == -1:
                # A checkout killed midway may have written files its index never recorded. "before"
                # holds every file that isn't ignored, so an untracked one there came from that checkout.
                self.git("clean", "-f", "-q", "--", *(literal(paths) or [":/"]), check=False, timeout=ROLLBACK_TIMEOUT_S)
        except subprocess.TimeoutExpired:
            back = False
        if not back:
            raise CheckpointError(
                f"restore failed and putting the files back failed too, so some may have changed: "
                f"checkpoint_restore {before[:12]} puts back what was there"
            )
        message = (err or out).strip()
        named = next((line.strip() for line in message.splitlines() if line.startswith("\t")), "")
        if any(r in message for r in REFUSED_GIT):
            raise CheckpointError(f"nothing was changed: restoring would overwrite {named or 'a file'} that checkpoints don't keep")
        raise CheckpointError(f"restore failed and the files were put back as they were (checkpoint {before[:12]}): {message}")


def literal(paths: list) -> list:
    """Pathspecs taken as written, so a * or : in a path can't reach past the ignored-file check."""
    return [":(literal)" + p for p in paths]


def nested_repositories(workspace: str) -> list:
    """Each git repository inside the workspace, as an exclude pattern: their own git keeps them."""
    pruned = {e.rstrip("/") for e in EXCLUDED if e.endswith("/")}
    found = []
    top = os.path.abspath(workspace)
    for current, dirs, files in os.walk(top):
        if current != top and (".git" in dirs or ".git" in files):
            rel = os.path.relpath(current, top)
            found.append("/" + re.sub(r"([][*?\\!#])", r"\\\1", rel) + "/")
        dirs[:] = [d for d in dirs if d != ".git" and d not in pruned]
    return found


def repository_between(parent: str, folder: str) -> str:
    """The innermost git repository holding [folder] below [parent] ([folder] itself included), or
    "". [parent]'s history leaves every such repository out (nested_repositories), so it has
    nothing of [folder] to save, diff or restore."""
    top = parent.rstrip("/")
    current = folder
    while current.startswith(top + "/"):
        if os.path.lexists(os.path.join(current, ".git")):
            return current
        up = os.path.dirname(current)
        if up == current:
            break
        current = up
    return ""


def _recorded_histories(root: str, folder: str) -> tuple:
    """Every workspace with a history under [root], and those whose history holds [folder], as
    (folder without a trailing slash, workspace as recorded) pairs."""
    recorded, holders = [], []
    try:
        histories = [h for h in os.listdir(root) if os.path.isfile(os.path.join(root, h, WORKSPACE_FILE))]
    except OSError:
        histories = []
    for history in histories:
        try:
            with open(os.path.join(root, history, WORKSPACE_FILE), encoding="utf-8") as f:
                ws = f.read().strip()
        except OSError:
            continue
        candidate = ws.rstrip("/") or "/"
        recorded.append(candidate)
        if (folder == candidate or folder.startswith(candidate + "/")) and git_dir(root, ws) == os.path.join(root, history):
            holders.append((candidate, ws))
    return recorded, holders


def _apart_from(holders: list, closest: tuple, folder: str) -> tuple:
    """The workspace to use for [folder] given the closest history that holds it, and the parent
    whose history leaves it out ("" when none does)."""
    # A repository nested in the closest (a clone inside the chat's folder) gets a history of its
    # own, named as the app names the history of that folder.
    repository = repository_between(closest[1], folder)
    if repository:
        return repository, closest[1]
    # Once made, that history is the closest match: still name the parent it is apart from.
    parents = [ws for c, ws in holders if c != closest[0] and repository_between(c, folder) == closest[0]]
    return closest[1], max(parents, key=len, default="")


def find_workspace(requested: str, root: str = "") -> tuple:
    """The folder whose history holds [requested] (the app's, when it already snapshots a parent of
    it), [requested] itself, normalized, and the parent whose history was passed over because
    [requested] is inside a git repository that history leaves out ("" when none was)."""
    root = root or ROOT
    folder = os.path.normpath(requested or os.getcwd())
    if not os.path.isabs(folder):
        folder = os.path.abspath(folder)
    recorded, holders = _recorded_histories(root, folder)
    closest = max(holders, key=lambda h: len(h[0]), default=("", ""))
    if closest[1]:
        workspace, passed_over = _apart_from(holders, closest, folder)
    else:
        if not requested and any(h.startswith(folder.rstrip("/") + "/") for h in recorded):
            raise CheckpointError(f"{folder} holds other projects' checkpoints; pass dir: the project folder")
        workspace, passed_over = folder, ""
    if contains_histories(root, workspace):
        raise CheckpointError(f"{workspace} holds the checkpoint store itself; pass dir: the project folder")
    if not os.path.isdir(workspace):
        raise CheckpointError(f"{workspace} is not a folder")
    if not os.path.isdir(folder):
        raise CheckpointError(f"{folder} is not a folder")
    return workspace, folder, passed_over


class Locked:
    """One checkpoint operation at a time per workspace, across every agent."""

    def __init__(self, history: History):
        self.path = history.dir + ".agent-lock"
        # Set by a call that removed the history: the lock file goes with it, not left behind beside nothing.
        self.remove = False

    def __enter__(self):
        os.makedirs(os.path.dirname(self.path), exist_ok=True)
        deadline = time.monotonic() + LOCK_WAIT_S
        while True:
            self.file = open(self.path, "w")
            while True:
                try:
                    fcntl.flock(self.file, fcntl.LOCK_EX | fcntl.LOCK_NB)
                    break
                except BlockingIOError:
                    if time.monotonic() > deadline:
                        self.file.close()
                        raise CheckpointError("another checkpoint call on this folder is still running; try again shortly") from None
                    time.sleep(0.2)
            # The holder before may have removed the file it locked: a lock on that one keeps out no one who
            # opens the path anew, so it is taken again on the file the path names now.
            try:
                if os.stat(self.path).st_ino == os.fstat(self.file.fileno()).st_ino:
                    return self
            except FileNotFoundError:
                pass
            self.file.close()

    def __exit__(self, *exc):
        if self.remove:
            try:
                os.unlink(self.path)
            except OSError:
                pass
        fcntl.flock(self.file, fcntl.LOCK_UN)
        self.file.close()


def _history(args: dict) -> tuple:
    """The history to use and the asked-for folder relative to its workspace ("" for the workspace)."""
    workspace, folder, passed_over = find_workspace(str(args.get("dir") or ""))
    sub = os.path.relpath(folder, workspace)
    return History(ROOT, workspace, passed_over), "" if sub == "." else sub


def _folder(history: History) -> dict:
    """The folder a reply names, and why when it is a nested repository's and not its parent's."""
    named = {"folder": history.workspace}
    if history.passed_over:
        named["folder_note"] = (
            f"a git repository inside {history.passed_over}, whose checkpoints leave it out, so it has checkpoints of its own"
        )
    return named


def _paths(args: dict, sub: str = "", workspace: str = "") -> list:
    """The paths asked for, relative to the workspace. In a subfolder of it they are read from that
    subfolder, and with none given the subfolder itself is the limit. An absolute path inside the
    workspace is taken too, as the files tools write them."""
    raw = args.get("paths") or []
    if isinstance(raw, str):
        raw = [raw]
    paths = []
    for p in raw:
        p = str(p).strip()
        if not p:
            continue
        if os.path.isabs(p):
            inside = os.path.relpath(os.path.normpath(p), workspace) if workspace else ".."
            if inside == ".." or inside.startswith("../"):
                raise CheckpointError(f"{p} is not inside the project folder {workspace or ''}".rstrip())
            paths.append(inside)
            continue
        if ".." in Path(p).parts:
            raise CheckpointError(f"paths stay inside the project folder: {p}")
        paths.append(os.path.normpath(os.path.join(sub, p)) if sub else p)
    return paths or ([sub] if sub else [])


def _age(when: int) -> str:
    seconds = max(0, int(time.time()) - when)
    if seconds < 90:
        return f"{seconds}s ago"
    if seconds < 5400:
        return f"{seconds // 60}m ago"
    if seconds < 129600:
        return f"{seconds // 3600}h ago"
    return f"{seconds // 86400}d ago"


def tool_save(args: dict) -> dict:
    history, _ = _history(args)
    label = str(args.get("label") or "").strip()[:120] or "checkpoint"
    with Locked(history):
        commit = history.save(label)
    return {"id": commit[:12], "label": label, **_folder(history)}


def _size(folder: str) -> int:
    """Bytes the files under [folder] take on disk."""
    total = 0
    for current, _, files in os.walk(folder):
        for name in files:
            try:
                total += os.lstat(os.path.join(current, name)).st_blocks * 512
            except OSError:
                pass
    return total


def _bytes(count: int) -> str:
    for unit in ("bytes", "KB", "MB"):
        if count < 1024 or unit == "MB":
            return f"{count:.0f} {unit}" if unit == "bytes" else f"{count:.1f} {unit}"
        count /= 1024
    return ""


def tool_list(args: dict) -> dict:
    history, _ = _history(args)
    with Locked(history):
        items = history.entries()
        size = _size(history.dir) if os.path.isdir(history.dir) else 0
    return {
        **_folder(history),
        "checkpoints": [{"id": i["id"][:12], "kind": i["kind"], "label": i["label"], "age": _age(i["time"])} for i in items],
        "storage": f"{_bytes(size)} in {history.dir}, shared with the app's restore points for this folder" if size else "nothing stored for this folder",
    }


def tool_delete(args: dict) -> dict:
    """Removes agent checkpoints (one by id, or all) and the space only they used; the app's restore
    points stay. Objects under two minutes old stay too, as in the app's own pruning; a history left
    with nothing is removed whole."""
    history, _ = _history(args)
    every = args.get("all") is True
    if not every and not str(args.get("id") or "").strip():
        raise CheckpointError("pass id (from checkpoint_list) or all: true")
    with Locked(history) as lock:
        if not os.path.isdir(history.dir):
            raise CheckpointError("no checkpoints for this folder yet")
        before = _size(history.dir)
        refs = history.git("for-each-ref", "--format=%(objectname) %(refname)", "refs/checkpoints").split("\n")
        refs = [line.split(" ", 1) for line in refs if " " in line]
        if every:
            doomed = [ref for _, ref in refs]
        else:
            target = history.resolve(str(args.get("id")))
            doomed = [ref for commit, ref in refs if commit == target]
            if not doomed:
                raise CheckpointError(f"{target[:12]} is one of the app's restore points, which only the app removes; see checkpoint_list")
        for ref in doomed:
            history.git("update-ref", "-d", ref)
        # Newest first: HEAD must not keep a deleted checkpoint's files alive, and only names the snapshot
        # the app's next one is compared with, so it moves to the newest point that is left.
        left = history.git("for-each-ref", "--sort=-committerdate", "--format=%(objectname)", "refs/checkpoints", "refs/snapshots").split()
        head = history.git("rev-parse", "-q", "--verify", "HEAD", check=False)[1].strip()
        if not left:
            # No checkpoint and no restore point of the app's: the files the history's index holds are
            # all its storage, so the history goes whole, as the app's pruning removes one for a deleted
            # folder. The next save or snapshot starts a new one.
            shutil.rmtree(history.dir, ignore_errors=True)
            lock.remove = True
            after = 0
        else:
            if head not in left:
                history.git("update-ref", "HEAD", left[0], check=False)
            history.git("reflog", "expire", "--expire=now", "--all", check=False)
            # As the app prunes: objects younger than two minutes may belong to a snapshot being written.
            history.git("gc", "-q", "--prune=2.minutes.ago", check=False, timeout=SAVE_TIMEOUT_S)
            after = _size(history.dir)
    return {
        **_folder(history),
        "deleted": len(doomed),
        "freed": _bytes(max(0, before - after)),
        "left": f"{len(left)} checkpoint(s) and restore point(s), {_bytes(after)}" if left else "nothing: the folder's checkpoint store was removed",
    }


def tool_diff(args: dict) -> dict:
    history, sub = _history(args)
    paths = literal(_paths(args, sub, history.workspace))
    with Locked(history):
        target = history.resolve(str(args.get("id") or ""))
        for attempt in range(2):
            try:
                now = history.current_tree()
                stat = history.git("diff", "--stat=120", "-M", target, now, "--", *paths)
                patch = "" if args.get("stat_only") else history.git("diff", "--no-color", "-U3", "-M", target, now, "--", *paths)
                break
            except CheckpointError:
                # The app's gc can drop the objects of the throwaway index mid-diff (it only runs
                # now and then, and holds no lock this server sees): stage them again, once.
                if attempt:
                    raise
    result = {"id": target[:12], **_folder(history), "summary": stat.strip() or "no changes since this checkpoint"}
    if patch:
        result["diff"] = patch if len(patch) <= MAX_DIFF_CHARS else patch[:MAX_DIFF_CHARS] + "\n[cut: pass paths or stat_only]"
    return result


def tool_restore(args: dict) -> dict:
    history, sub = _history(args)
    paths = _paths(args, sub, history.workspace)
    with Locked(history):
        target = history.resolve(str(args.get("id") or ""))
        undo = history.restore(target, paths)
    return {
        "restored": target[:12],
        **_folder(history),
        "paths": paths or "all files",
        "undo": undo[:12],
        "note": "checkpoint_restore with the undo id puts back what this replaced",
    }


DIR_PROP = {"type": "string", "description": "Project folder (default: current folder)"}
ID_PROP = {"type": "string", "description": "Id from checkpoint_list or checkpoint_save"}
PATHS_PROP = {"type": "array", "items": {"type": "string"}, "description": "Only these files or folders, relative to dir"}

TOOLS = [
    {
        "name": "checkpoint_save",
        "description": "Save the project's files before a risky or many-file change, so checkpoint_restore can undo it. "
        "Use instead of git stash, a commit or copying files: it leaves the repo's git untouched and works outside git. "
        "A git repository inside the project (a clone) gets checkpoints of its own: the reply's folder names it.",
        "inputSchema": {
            "type": "object",
            "properties": {"label": {"type": "string", "description": "What you are about to try"}, "dir": DIR_PROP},
        },
    },
    {
        "name": "checkpoint_list",
        "description": "List checkpoints, newest first, including the restore point taken before the user's last messages.",
        "inputSchema": {"type": "object", "properties": {"dir": DIR_PROP}},
    },
    {
        "name": "checkpoint_diff",
        "description": "What changed since a checkpoint, new files included. Use instead of git diff to review your own edits.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "id": ID_PROP,
                "paths": PATHS_PROP,
                "stat_only": {"type": "boolean", "description": "Only the per-file summary"},
                "dir": DIR_PROP,
            },
            "required": ["id"],
        },
    },
    {
        "name": "checkpoint_delete",
        "description": "Delete checkpoints you saved (one by id, or all) to free their space; checkpoint_list shows the size. "
        "The app's own restore points stay. A deleted checkpoint cannot be restored, so ask the user before all: true.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "id": ID_PROP,
                "all": {"type": "boolean", "description": "Every checkpoint saved for this folder, instead of id"},
                "dir": DIR_PROP,
            },
        },
    },
    {
        "name": "checkpoint_restore",
        "description": "Put files back to a checkpoint (all, or only paths); files added since are removed. "
        "Use instead of git checkout/reset to undo your own change. Returns an undo id.",
        "inputSchema": {
            "type": "object",
            "properties": {"id": ID_PROP, "paths": PATHS_PROP, "dir": DIR_PROP},
            "required": ["id"],
        },
    },
]

HANDLERS = {
    "checkpoint_save": tool_save,
    "checkpoint_list": tool_list,
    "checkpoint_diff": tool_diff,
    "checkpoint_restore": tool_restore,
    "checkpoint_delete": tool_delete,
}


def respond(obj: dict) -> None:
    sys.stdout.write(json.dumps(obj) + "\n")
    sys.stdout.flush()


def handle(msg: dict):
    method = msg.get("method")
    mid = msg.get("id")
    if method == "initialize":
        return {
            "protocolVersion": msg.get("params", {}).get("protocolVersion", "2024-11-05"),
            "capabilities": {"tools": {}},
            "serverInfo": {"name": "and-code-checkpoints", "version": "1.0.0"},
        }
    if method == "tools/list":
        return {"tools": TOOLS}
    if method == "tools/call":
        params = msg.get("params", {})
        name = params.get("name")
        handler = HANDLERS.get(name)
        if handler is None:
            return {"content": [{"type": "text", "text": f"unknown tool: {name}"}], "isError": True}
        try:
            text = json.dumps(handler(params.get("arguments", {}) or {}), ensure_ascii=False)
            return {"content": [{"type": "text", "text": text}]}
        except subprocess.TimeoutExpired:
            return {"content": [{"type": "text", "text": "timed out: the folder may be too big to checkpoint"}], "isError": True}
        except Exception as exc:  # noqa: BLE001 - report any failure to the agent
            return {"content": [{"type": "text", "text": str(exc) or type(exc).__name__}], "isError": True}
    if method == "ping":
        return {}
    if mid is not None:
        raise LookupError(method)
    return None


def main() -> None:
    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        try:
            msg = json.loads(line)
        except json.JSONDecodeError:
            print("and-code-checkpoint: skipped a line that is not JSON", file=sys.stderr, flush=True)
            continue
        if not isinstance(msg, dict):
            # A batch or a bare value. MCP sends one object per line, and an answer to these has no id
            # a client could match, so it is logged and the server keeps serving.
            print("and-code-checkpoint: skipped a line that is not one JSON-RPC object", file=sys.stderr, flush=True)
            continue
        if msg.get("params") is None:
            msg["params"] = {}
        params = msg["params"]
        if not isinstance(params, dict) or not isinstance(params.get("arguments") or {}, dict):
            # Positional params, or arguments that are not an object: refused, not a crash that ends the server.
            if msg.get("id") is not None:
                respond({"jsonrpc": "2.0", "id": msg["id"], "error": {"code": -32602, "message": "invalid params: params and arguments must be JSON objects"}})
            continue
        mid = msg.get("id")
        try:
            result = handle(msg)
        except LookupError:
            respond({"jsonrpc": "2.0", "id": mid, "error": {"code": -32601, "message": f"method not found: {msg.get('method')}"}})
            continue
        if mid is not None and result is not None:
            respond({"jsonrpc": "2.0", "id": mid, "result": result})


if __name__ == "__main__":
    main()
