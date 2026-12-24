"""Test runner tools for the AndCode files MCP server (stdlib only).

Loaded by andcode-files-mcp.py beside it, which passes its globals to [register]:

- ``files_run_tests``: works out the project's test runner (Gradle, pytest, Jest, Vitest,
  go test, cargo test), picks the tests near what changed in the git work tree (or runs them
  all, or the files given), runs them and returns a short list of failures with file:line.
- ``files_test_results``: the result of a run that outlasted the wait or of an earlier one, or cancels a run.

Picking tests: Jest and Vitest pick for themselves from the import graph (``--findRelatedTests``,
``vitest related``). Go runs the changed packages and cargo the changed crates. For Gradle
(Kotlin, Java) and pytest the tests are the changed test files, the tests named after a changed
file (``FooTest.kt`` for ``Foo.kt``, ``test_foo.py`` for ``foo.py``) and the tests that the call
graph in andcode-files-graph.py finds reaching the changed functions.

Unlike the other files tools these run project code. A phone is slow, so a run that is still
going when the wait ends keeps going in the background, under an overall time limit, and its
result is fetched with files_test_results. The full output stays in the runtime's
``~/.cache/andcode/tests`` (never in the project); the reply carries only the failures.

Each run has a folder there, named by its id, with a ``job.json`` that says what the run is and, once it
has ended, its result: a files server started later (the app was closed, the agent restarted it) can still
answer for it. A run ends with the server that started it: a build that nobody waits for would only drain
the battery. One cut off that way is reported as interrupted.
"""

import atexit
import contextlib
import json
import os
import re
import shutil
import signal
import subprocess
import threading
import time
import xml.etree.ElementTree as ET
from pathlib import Path

S = None  # the files server's globals, set by register()

# The device's shared storage as the runtime sees it (see DeviceStorage.GUEST_SHARED_ROOT).
SHARED_STORAGE = ("/sdcard", "/storage")

CACHE_ENV = "ANDCODE_TEST_CACHE"
# Under the agents' 120 s MCP timeout: past it the run carries on in the background.
DEFAULT_WAIT_S = 85
MAX_WAIT_S = 100
DEFAULT_TIMEOUT_S = 900
MAX_TIMEOUT_S = 3600
DEFAULT_MAX_FAILURES = 10
DEFAULT_CHARS = 6000
KEEP_JOBS = 10
# A run's folder: t1, or as versions before job.json named it, 20261222-101500-t1.
JOB_DIR = re.compile(r"(\d{8}-\d{6}-)?t(\d+)")
JOB_FILE = "job.json"
JOB_FIELDS = {
    "root": str,
    "scope": str,
    "runs": list,
    "started": (int, float),
    "timeout": int,
    "pid": int,
    "server": (str, type(None)),
    "ended": (int, float, type(None)),
    "text": (str, type(None)),
}
# How often a call that waits looks whether its client has cancelled it.
WAIT_STEP_S = 0.5
# What MCP's SDKs give as the reason when a call takes longer than the client allows: "Request timed out" (TypeScript),
# "request timeout" (Rust), "context deadline exceeded" (Go). The run is still wanted then.
TOO_SLOW = re.compile(r"time[d\s-]*out|deadline", re.IGNORECASE)
LOG_TAIL_LINES = 30
# Each run's output on disk: its start as it comes, then only its end once it passes LOG_HEAD_BYTES.
LOG_HEAD_BYTES = 6 * 1024 * 1024
LOG_TAIL_BYTES = 2 * 1024 * 1024
MESSAGE_LINES = 8
MAX_GRAPH_FILES = 200
MAX_SELECTED_FILES = 200
# The call graph that picks the tests near a change stops after this many seconds of name matching
# (a language server's time aside), or as soon as it finds more than MAX_SELECTED_FILES test files.
GRAPH_BUDGET_S = 3
MAX_SUGGESTED = 8

# Wider than the server's own TEST_PATH, which stops a search for callers: here it only says which changed files are tests.
TEST_PATH = re.compile(
    r"(^|/)(tests?|__tests__|spec|specs|testFixtures|test[A-Z]\w*)/"
    r"|(^|/)test_[^/]*\.py$|_test\.(py|go)$|(Test|Tests|Spec|IT)\.(kt|kts|java|scala|groovy)$"
    r"|\.(test|spec)\.[cm]?[jt]sx?$"
)
JVM_EXTENSIONS = {".kt", ".kts", ".java", ".scala", ".groovy"}
JS_EXTENSIONS = {".js", ".jsx", ".mjs", ".cjs", ".ts", ".tsx", ".mts", ".cts", ".vue", ".svelte"}
GRADLE_BUILD_FILES = ("build.gradle.kts", "build.gradle")
GRADLE_SETTINGS = ("settings.gradle.kts", "settings.gradle")
PYTHON_MARKERS = ("pyproject.toml", "setup.cfg", "setup.py", "pytest.ini", "tox.ini")
ANDROID_PLUGIN = re.compile(r"com\.android\.(application|library|dynamic-feature|test)\b|plugins\.android\.(application|library)\b")
JVM_PACKAGE = re.compile(r"^\s*package\s+([\w.]+)", re.MULTILINE)
JVM_CLASS = re.compile(r"^\s*(?:(?:public|internal|private|abstract|open|final|data)\s+)*class\s+(\w+)", re.MULTILINE)
CARGO_NAME = re.compile(r'^\s*name\s*=\s*"([^"]+)"', re.MULTILINE)

# Stack lines that only say how the test framework called the test.
FRAMEWORK_FRAME = re.compile(
    r"^\s*(at\s+)?(org\.junit|jdk\.proxy|junit\.|org\.gradle|java\.base/|jdk\.internal|sun\.reflect|java\.lang\.reflect|java\.util\.concurrent"
    r"|kotlin\.coroutines|kotlinx\.coroutines\.(test|internal)|org\.robolectric\.internal|worker\.org\.gradle|io\.kotest\.engine"
    r"|.*\(<anonymous>\)|=== (RUN|PAUSE|CONT) |--- (FAIL|PASS): |.*node_modules/|.*\(node:internal|.*_pytest/|.*site-packages/pluggy|.*/testing/testing\.go|runtime/panic\.go|.*rustc/[0-9a-f]+/)"
)
CARGO_TEST_LINE = re.compile(r"^test (\S+) \.\.\. (ok|FAILED|ignored)")
CARGO_SUMMARY = re.compile(r"^test result: \w+\. (\d+) passed; (\d+) failed; (\d+) ignored")
ERROR_LINE = re.compile(
    r"^(e: |error(\[\w+\])?: |ERROR:? |E\s{3}|FAILURE: |\* What went wrong|.*: error: |.*error TS\d+|SyntaxError|ModuleNotFoundError|ImportError|"
    r"# [\w./-]+$|.*\.go:\d+:\d+: )"
)

_JOBS = {}
_JOBS_LOCK = threading.Lock()
_NEXT_JOB = [0]


# ----------------------------------------------------------------------------- picking tests


def _project_root(args):
    root = S._resolve(args.get("path"))
    return root if root.is_dir() else root.parent


def _project_top(root):
    """How far up from [root], the folder asked about, its runners are looked for: to the top of its git work tree, or
    outside git to the current folder. A Gradle module's settings and wrapper lie above it, and a package's node_modules."""
    here = Path.cwd()
    top = _up_to(root, Path(root.anchor), (".git",)) or (here if here in root.parents else root)
    return top if S.ACCESS.readable(top) else root


def _is_test(path, root):
    return bool(TEST_PATH.search(S._rel(path, root).replace(os.sep, "/")))


# Each way git is asked for what changed; the complexity predates the reads outside the project being asked about. skipcq: PY-R1000
def _changed(root, base):
    """Files changed against [base] in [root]'s git work tree, untracked ones included; deleted ones left out."""
    top = S._asked_git_root(root)  # skipcq: PYL-W0212
    if top is None:
        raise S.ToolError(f"{S._show(root)} is not inside a git work tree; pass scope: \"all\" or files")
    if ".." in base:
        return _changed_against_range(root, top, base)
    shas = ["HEAD", "HEAD"]
    if base != "HEAD":
        # Before the walk, so a bad base fails at once. A base that names no single commit (HEAD^!, a tree)
        # or a work tree with no commit yet takes git diff's own path, which reads them as it always did.
        commits = S._run(["git", "-C", str(root), "rev-parse", f"{base}^{{commit}}", "HEAD^{commit}", "--"])
        if commits is None:
            raise S.ToolError("git is not installed")
        if commits[0] != 0:
            return _changed_against_range(root, top, base)
        shas = commits[1].split()[:2]
    names = set()
    inside = Path(os.path.relpath(Path(root).resolve(), Path(top).resolve())).as_posix()
    prefix = "" if inside == "." else inside + "/"
    # The work tree against HEAD and the untracked files in one walk: under PRoot every stat is slow, and a
    # diff then an ls-files walked the tree twice. A folder below the top is asked about alone, so only its
    # files are looked at. For the whole work tree, git's untracked cache, which it keeps in the index, lets
    # later calls skip the folders that have not changed; git uses it only with no pathspec. A folder's call
    # gains nothing from saving the index, so it takes no lock on it, like the git tools (GIT_OPTIONAL_LOCKS).
    command = ["git", "-C", str(root)]
    if prefix:
        command.insert(1, "--no-optional-locks")
        scope = ["--", "."]
    else:
        scope = []
        if _untracked_cache_fits(top):
            command += ["-c", "core.untrackedCache=true"]
    status = S._run(
        command
        + ["status", "--porcelain=v1", "-z", "--no-renames", "--untracked-files=normal", "--ignore-submodules=all"]
        + scope
    )
    if status is None:
        raise S.ToolError("git is not installed")
    if status[0] != 0:
        raise S.ToolError(status[2].strip() or "git status failed")
    new_dirs = set()
    for entry in status[1].split("\0"):
        if len(entry) < 4:
            continue
        name = entry[3:]
        if entry.startswith("??") and name.endswith("/"):
            if name.startswith(prefix):
                new_dirs.add(name)
            elif prefix.startswith(name):
                # [root] itself is inside a directory git does not track yet.
                new_dirs.add(prefix)
        elif name.startswith(prefix):
            names.add(name)
    if new_dirs:
        # Only a new directory's name is listed; list what is in it.
        listed = S._run(
            [
                "git", "--literal-pathspecs", "-C", str(top), "ls-files", "-z", "--others", "--exclude-standard",
                "--", *sorted(new_dirs),
            ]
        )
        if listed is not None and listed[0] == 0:
            names.update(n for n in listed[1].split("\0") if n)
    if shas[0] != shas[1]:
        # Commits since [base]: their trees are compared, so no file is read again.
        diff = S._run(["git", "-C", str(root), "diff", "--name-only", "-z", "--no-renames", "--no-ext-diff", base, "HEAD", "--", "."])
        if diff is None or diff[0] != 0:
            raise S.ToolError((diff[2].strip() if diff else "") or f"git diff against {base} failed")
        names.update(n for n in diff[1].split("\0") if n)
    return _existing(top, names)


def _changed_against_range(root, top, base):
    """
    Files changed against [base] plus the work tree's untracked ones, as git diff gives them: for a range
    (main...HEAD), a base that names no single commit (HEAD^!, a tree), or a work tree with no commit yet.
    """
    names = set()
    diff = S._run(["git", "-C", str(root), "diff", "--name-only", "-z", "--no-ext-diff", base, "--", "."])
    if diff is None:
        raise S.ToolError("git is not installed")
    if diff[0] != 0:
        raise S.ToolError(diff[2].strip() or f"git diff against {base} failed")
    names.update(n for n in diff[1].split("\0") if n)
    untracked = S._run(["git", "-C", str(root), "ls-files", "-z", "--others", "--exclude-standard", "--", "."])
    if untracked is not None and untracked[0] == 0:
        names.update(str(Path(S._rel(root / n, top))) for n in untracked[1].split("\0") if n)
    return _existing(top, names)


def _existing(top, names):
    files = []
    for name in sorted(names):
        path = (top / name).resolve()
        if path.is_file():
            files.append(path)
    return files


def _untracked_cache_fits(top):
    """
    Whether git may keep its untracked cache in [top]'s index: only where the user left it unset or on, not on
    the device's shared storage, which other apps reach by another path (/storage/emulated/0) where a plain
    git status would then warn that the cache is for another location, and whose folder times are not known
    to change reliably.
    """
    resolved = Path(top).resolve().as_posix()
    if any(resolved == shared or resolved.startswith(shared + "/") for shared in SHARED_STORAGE):
        return False
    setting = S._run(["git", "-C", str(top), "config", "--get", "core.untrackedCache"])
    # Unset, or true: "keep" means use a cache that is there but never add one.
    return setting is not None and (setting[0] != 0 or setting[1].strip().lower() in {"true", "yes", "on", "1"})


def _up_to(path, root, names):
    """The nearest directory from [path] up to [root] that holds one of [names], or None."""
    current = path if path.is_dir() else path.parent
    root = root.resolve()
    while True:
        if any((current / name).exists() for name in names):
            return current
        if current == root or root not in current.parents:
            return None
        current = current.parent


def _kind(path):
    suffix = path.suffix.lower()
    if suffix in JVM_EXTENSIONS:
        return "gradle"
    if suffix == ".py":
        return "python"
    if suffix in JS_EXTENSIONS:
        return "js"
    if suffix == ".go":
        return "go"
    if suffix == ".rs":
        return "cargo"
    return None


def _home_of(kind, path, root, top):
    """The directory a file's runner works from: its Gradle module, package.json, go.mod or crate, looked for up to
    [top], or its Python project, up to [root]: with no file to mark it, the folder asked about is where its imports start."""
    if kind == "gradle":
        return _up_to(path, top, GRADLE_BUILD_FILES)
    if kind == "js":
        return _up_to(path, top, ("package.json",))
    if kind == "go":
        return _up_to(path, top, ("go.mod",))
    if kind == "cargo":
        return _up_to(path, top, ("Cargo.toml",))
    if kind == "python":
        return _up_to(path, root, PYTHON_MARKERS) or root
    return None


class Plan:
    """What one call will run: a list of runs, each one command in one directory."""

    def __init__(self):
        self.runs = []
        self.notes = []
        # Notes on how the call graph picked tests, also in [notes]: a finished run prints them beside the
        # count of picked files, where they explain it, rather than after the failures, where a clip cuts them.
        self.graph_notes = []
        self.picked = {"changed": 0, "name": 0, "graph": 0}
        self.tests = set()  # the test files picked, to turn a stack's bare file name into a path


class Run:
    def __init__(self, label, cmd, cwd, parser, report=None, collect=None, selected=0):
        self.label = label
        self.cmd = cmd
        self.cwd = cwd
        self.parser = parser
        self.report = report
        self.collect = collect  # directories whose JUnit XML written during the run count
        self.selected = selected


def _named_tests(source, candidates, kind):
    stem = source.stem
    if kind == "python":
        wanted = {f"test_{stem}.py", f"{stem}_test.py", f"tests_{stem}.py"}
    else:
        wanted = {f"{stem}{suffix}{ext}" for suffix in ("Test", "Tests", "Spec", "IT") for ext in JVM_EXTENSIONS}
    return [path for path in candidates if path.name in wanted]


def _graph_tests(root, base, changed, plan, info):
    """{test file: [test functions]} the call graph finds; [info] tells when it stopped early (see tests_for_changes)."""
    graph = S.MODULES.get("andcode_files_graph")
    if graph is None or not hasattr(graph, "tests_for_changes"):
        return {}
    if len(changed) > MAX_GRAPH_FILES:
        _graph_note(plan, f"Call graph skipped: over {MAX_GRAPH_FILES} changed files.")
        return {}
    try:
        tests = graph.tests_for_changes(root, base, budget_s=GRAPH_BUDGET_S, max_tests=MAX_SELECTED_FILES, info=info)
    except Exception as exc:  # noqa: BLE001 - the graph only adds tests; name matching still works
        _graph_note(plan, f"Call graph not used: {exc}")
        return {}
    stop = info.get("stop")
    if stop and stop["why"] == "time":
        _graph_note(
            plan,
            f"The call graph stopped after {info['seconds']:.1f} s at depth {stop['depth']}, so it may have missed tests; "
            "it keeps what it read, so the next call finds more. Pass files to name the tests yourself.",
        )
    return tests


def _graph_note(plan, note):
    plan.notes.append(note)
    plan.graph_notes.append(note)


_TEST_NAME = re.compile(r"^(?:test_.*\.py|.*_test\.py|.*(?:Test|Tests|Spec|IT)\.\w+)$")


def _beside(root, files, listing):
    """
    The test files named after a changed file, then the others in the changed files' own folders (the same
    folder, its tests/ or test/, or src/test for src/main). Helpers in a test folder are left out.
    """
    folders = set()
    named = []
    for path in files:
        kind = _kind(path)
        if kind not in ("gradle", "python"):
            continue
        if _is_test(path, root):
            folders.add(path.parent)
            continue
        named += _named_tests(path, listing, kind)
        folder = path.parent
        folders.update({folder, folder / "tests", folder / "test"})
        parts = folder.parts
        if "main" in parts:
            index = len(parts) - 1 - parts[::-1].index("main")
            folders.add(Path(*parts[:index], "test", *parts[index + 1 :]))
    others = sorted(p for p in listing if p.parent in folders and _TEST_NAME.match(p.name) and _kind(p) in ("gradle", "python"))
    return list(dict.fromkeys(sorted(named) + others))


def _too_many(root, files, count, how, names, sample):
    """The refusal when the tests near a change are over MAX_SELECTED_FILES, with tests to pass instead."""
    listing = [p for p in S.list_files(root) if _is_test(p, root)]
    beside = _beside(root, files, listing)
    what = ", ".join(names[:3]) + (f" and {len(names) - 3} more" if len(names) > 3 else "") if names else "what changed"
    text = f"{how(count, what)}, so nothing ran."
    if beside:
        shown = ", ".join(S._show(p) for p in beside[:MAX_SUGGESTED])
        more = f" and {len(beside) - MAX_SUGGESTED} more" if len(beside) > MAX_SUGGESTED else ""
        text += f" The tests in the changed files' own folders are {shown}{more}. Pass some as files to run just those."
    elif sample:
        text += f" Pass some as files to run just those, like {', '.join(S._show(p) for p in sample)}."
    else:
        text += " Pass files to run some of them."
    return text + ' Or pass scope: "all" to run every test.'


def _select(root, top, files, kinds, graph, plan):
    """{(kind, home): set of test files} for the changed or given files of the kinds that pick by test file: tests under
    [root], run from their homes in the project at [top]."""
    listing = None
    selected = {}

    def add(kind, path, how):
        home = _home_of(kind, path, root, top)
        if home is None:
            return
        bucket = selected.setdefault((kind, home), set())
        if path not in bucket:
            bucket.add(path)
            plan.tests.add(path)
            plan.picked[how] += 1

    for path in files:
        kind = _kind(path)
        if kind not in kinds:
            continue
        if _is_test(path, root):
            add(kind, path, "changed")
            continue
        if listing is None:
            listing = [p for p in S.list_files(root) if _is_test(p, root)]
        home = _home_of(kind, path, root, top)
        for test in _named_tests(path, listing, kind):
            if home is None or _home_of(kind, test, root, top) == home:
                add(kind, test, "name")
    for test in graph:
        path = Path(test).resolve()
        kind = _kind(path)
        if kind in kinds and path.is_file():
            add(kind, path, "graph")
    return selected


# ----------------------------------------------------------------------------- runners


def _gradle_root(module, top):
    return _up_to(module, top, GRADLE_SETTINGS + ("gradlew",)) or module


def _gradle_cmd(gradle_root, top):
    """The build's own wrapper, else the installed gradle, else the wrapper of the build around it, up to [top]: an
    included build (build-logic/) has none of its own."""
    found = None if (gradle_root / "gradlew").is_file() else S._which("gradle")  # skipcq: PYL-W0212
    above = None if found else _up_to(gradle_root, top, ("gradlew",))
    if above:
        wrapper = above / "gradlew"
        # A wrapper checked out without its executable bit still runs through sh.
        return [str(wrapper)] if os.access(wrapper, os.X_OK) else ["sh", str(wrapper)]
    if found is None:
        raise S.ToolError(f"no gradlew in {S._show(gradle_root)} and gradle is not installed")
    return [found]


def _gradle_path(module, gradle_root):
    rel = S._rel(module, gradle_root)
    return "" if rel == "." else ":" + rel.replace(os.sep, ":")


def _block(text, keyword):
    """The text inside the braces after [keyword], or ""."""
    start = text.find(keyword)
    if start < 0:
        return ""
    open_at = text.find("{", start)
    if open_at < 0:
        return ""
    depth = 0
    for index in range(open_at, len(text)):
        depth += {"{": 1, "}": -1}.get(text[index], 0)
        if depth == 0:
            return text[open_at + 1 : index]
    return ""


def _gradle_task(module, override):
    """The unit test task of one module: the first flavour's debug variant for Android, test otherwise."""
    if override:
        return override
    for name in GRADLE_BUILD_FILES:
        build = module / name
        if build.is_file():
            text = S._read_text(build) or ""
            if not ANDROID_PLUGIN.search(text):
                return "test"
            flavors = _block(text, "productFlavors")
            if not flavors:
                return "testDebugUnitTest"
            declared = re.search(r"flavorDimensions[^\n]*", text)
            dimensions = re.findall(r"[\"']([\w-]+)[\"']", declared.group(0)) if declared else []
            names = re.findall(r"(?:create|register|maybeCreate)\(\s*[\"'](\w+)[\"']|^\s*(\w+)\s*\{", flavors, re.MULTILINE)
            names = [a or b for a, b in names]
            if len(dimensions) > 1 or not names:
                return "test"  # every variant: slower, but no flavour combination to guess
            return f"test{names[0][0].upper()}{names[0][1:]}DebugUnitTest"
    return "test"


def _jvm_class(path):
    text = S._read_text(path) or ""
    package = JVM_PACKAGE.search(text)
    names = JVM_CLASS.findall(text)
    name = path.stem if (path.stem in names or not names) else names[0]
    return f"{package.group(1)}.{name}" if package else name


def _arg_path(path, home):
    """[path] relative to [home], never read as an option."""
    rel = S._rel(path, home)
    return "./" + rel if rel.startswith("-") else rel


# Each build's modules with their tasks and filters; the complexity predates a build above the folder asked about.
# skipcq: PY-R1000
def _plan_gradle(plan, modules, top, args, everything):
    """[modules]: {module dir: set of test files, or None for all its tests}."""
    by_root = {}
    for module, tests in modules.items():
        by_root.setdefault(_gradle_root(module, top), []).append((module, tests))
    name = (args.get("name") or "").strip()
    for gradle_root, entries in sorted(by_root.items()):
        cmd = _gradle_cmd(gradle_root, top)
        tasks, filters, collect, count, device = [], [], [], 0, 0
        for module, tests in sorted(entries, key=lambda e: str(e[0])):
            task = _gradle_task(module, (args.get("gradle_task") or "").strip())
            path = _gradle_path(module, gradle_root)
            if tests is None:
                tasks.append(f"{path}:{task}")
            else:
                unit = [t for t in sorted(tests) if "androidTest" not in t.parts]
                device += len(tests) - len(unit)
                if not unit:
                    continue
                tasks.append(f"{path}:{task}")
                for test in unit:
                    pattern = _jvm_class(test)
                    filters += ["--tests", f"{pattern}.*{name}*" if name else pattern]
                count += len(unit)
            collect.append(module / "build" / "test-results")
        if device:
            plan.notes.append(f"Left out {device} instrumented test file(s) under androidTest; they need a device or emulator.")
        if not tasks:
            continue
        if name and everything:
            filters += ["--tests", f"*{name}*"]
        label = "gradle " + " ".join(tasks) + (f" ({count} test class(es))" if count else "")
        # --continue: one failing module does not hide the others' results.
        plan.runs.append(Run(label, cmd + [*tasks, *filters, "--continue", "--console=plain"], gradle_root, "junit", collect=collect, selected=count))


def _python_for(home):
    for venv in (".venv", "venv", "env"):
        candidate = home / venv / "bin" / "python"
        if candidate.is_file():
            return str(candidate)
    return S._which("python3", "python")


def _plan_python(plan, homes, args, job_dir):
    for index, (home, tests) in enumerate(sorted(homes.items(), key=lambda e: str(e[0]))):
        python = _python_for(home)
        check = S._run([python, "-c", "import pytest"], cwd=str(home), timeout=30) if python else None
        if check is None or check[0] != 0:
            plan.notes.append(f"pytest is not installed for {S._show(home)} (pip install pytest, or the project's venv); its tests were not run.")
            continue
        report = job_dir / f"pytest-{index}.xml"
        cmd = [python, "-m", "pytest", "-q", "--tb=short", "-rfE", f"--junitxml={report}"]
        if args.get("name"):
            cmd += [f"-k{args['name']}"]
        if tests is not None:
            cmd += [_arg_path(t, home) for t in sorted(tests)]
        label = "pytest" + (f" ({len(tests)} file(s))" if tests is not None else "") + (f" in {S._show(home)}" if len(homes) > 1 else "")
        plan.runs.append(Run(label, cmd, home, "junit", report=report, selected=len(tests or ())))


def _js_runner(home, top):
    try:
        package = json.loads((home / "package.json").read_text(encoding="utf-8"))
    except (OSError, ValueError):
        package = {}
    deps = {**package.get("dependencies", {}), **package.get("devDependencies", {})}
    script = str(package.get("scripts", {}).get("test", ""))
    for runner in ("vitest", "jest"):
        if runner in deps or re.search(rf"\b{runner}\b", script):
            current = home
            while True:
                binary = current / "node_modules" / ".bin" / runner
                if binary.exists():
                    return runner, [str(binary)]
                if current == top or top not in current.parents:
                    break
                current = current.parent
            npx = S._which("npx")
            if npx:
                return runner, [npx, "--no-install", runner]
            return runner, None
    return None, None


def _plan_js(plan, homes, top, args, job_dir, everything):
    for index, (home, sources) in enumerate(sorted(homes.items(), key=lambda e: str(e[0]))):
        runner, base_cmd = _js_runner(home, top)
        where = S._show(home)
        if runner is None:
            plan.notes.append(f"{where}: no Jest or Vitest in package.json, so its tests were not picked; run its test script with scope: \"all\" through your shell.")
            continue
        if base_cmd is None:
            plan.notes.append(f"{where}: {runner} is not installed (run the package manager's install first).")
            continue
        files = [_arg_path(s, home) for s in sorted(sources or ())]
        name = args.get("name")
        if runner == "jest":
            report = job_dir / f"jest-{index}.json"
            cmd = base_cmd + ["--ci", "--json", f"--outputFile={report}", "--passWithNoTests"]
            if not everything:
                cmd += ["--findRelatedTests", *files]
            if name:
                cmd += [f"--testNamePattern={name}"]
            parser = "jest"
        else:
            report = job_dir / f"vitest-{index}.xml"
            cmd = base_cmd + (["run"] if everything else ["related", "--run", *files])
            cmd += ["--passWithNoTests", "--reporter=default", "--reporter=junit", f"--outputFile.junit={report}"]
            if name:
                cmd += [f"--testNamePattern={name}"]
            parser = "junit"
        label = f"{runner} " + ("(all)" if everything else f"related to {len(files)} file(s)") + (f" in {where}" if len(homes) > 1 else "")
        plan.runs.append(Run(label, cmd, home, parser, report=report))


def _plan_go(plan, homes, args):
    go = S._which("go")
    if go is None:
        if homes:
            plan.notes.append("go is not installed; Go tests were not run.")
        return
    for home, dirs in sorted(homes.items(), key=lambda e: str(e[0])):
        packages = ["./..."] if dirs is None else sorted({"./" + S._rel(d, home).replace(os.sep, "/") if S._rel(d, home) != "." else "." for d in dirs})
        cmd = [go, "test", "-json", *packages]
        if args.get("name"):
            cmd += [f"-run={args['name']}"]
        plan.runs.append(Run(f"go test {' '.join(packages[:6])}{' …' if len(packages) > 6 else ''}", cmd, home, "go"))


def _plan_cargo(plan, homes, args):
    cargo = S._which("cargo")
    if cargo is None:
        if homes:
            plan.notes.append("cargo is not installed; Rust tests were not run.")
        return
    for home in sorted(homes, key=str):
        cmd = [cargo, "test", "--manifest-path", str(home / "Cargo.toml"), "--color", "never"]
        if args.get("name"):
            cmd.append(str(args["name"]))  # checked not to start with "-" in tool_run_tests
        text = S._read_text(home / "Cargo.toml") or ""
        crate = CARGO_NAME.search(text)
        plan.runs.append(Run(f"cargo test {crate.group(1) if crate else S._show(home)}", cmd, home, "cargo"))


def _gradle_modules(root, top):
    """The modules with tests under [root] of the Gradle build it is or lies in, looked for up to [top]; [root] itself for
    a build or a module that has none, so that Gradle says what there is; [] outside a build."""
    if not _up_to(root, top, GRADLE_SETTINGS + GRADLE_BUILD_FILES):
        return []
    builds = [build.parent for build in S.list_files(root) if build.name in GRADLE_BUILD_FILES]
    modules = sorted({module for module in builds if (module / "src" / "test").is_dir()})
    if any((root / name).is_file() for name in GRADLE_SETTINGS + GRADLE_BUILD_FILES):
        return modules or [root]
    # A folder of the build around it (lib/ of :lib:core): a build of its own further down is another project.
    return [module for module in modules if _gradle_root(module, top) in root.parents]


def _whole_project(root, top):
    """{kind: [homes]} for running every test of the project at [root], a folder of the one at [top]."""
    homes = {}
    modules = _gradle_modules(root, top)
    if modules:
        homes["gradle"] = modules
    if (root / "package.json").is_file():
        homes["js"] = [root]
    if any((root / n).is_file() for n in PYTHON_MARKERS + ("conftest.py",)) or (root / "tests").is_dir() and any((root / "tests").glob("test_*.py")):
        homes["python"] = [root]
    if (root / "go.mod").is_file():
        homes["go"] = [root]
    if (root / "Cargo.toml").is_file():
        homes["cargo"] = [root]
    return homes


def _no_project(root, top):
    """The refusal of scope all for a folder that holds no project, with the one it lies in."""
    around = _up_to(root, top, GRADLE_SETTINGS + GRADLE_BUILD_FILES + PYTHON_MARKERS + ("package.json", "go.mod", "Cargo.toml"))
    hint = f" (it is part of the one at {S._show(around)})" if around else ""  # skipcq: PYL-W0212
    return f"found no Gradle, Python, Node, Go or Cargo project at {S._show(root)}{hint}; pass path"  # skipcq: PYL-W0212


# Every scope and every runner, each with its files; the complexity predates a build above the folder asked about.
# skipcq: PY-R1000
def make_plan(root, args, job_dir):
    plan = Plan()
    scope = str(args.get("scope") or ("files" if args.get("files") else "changed")).strip()
    if scope not in ("changed", "all", "files"):
        raise S.ToolError('scope must be "changed", "all" or "files"')
    base = str(args.get("base") or "HEAD").strip()
    if base.startswith("-"):
        raise S.ToolError("base must be a git ref, like HEAD or main")
    runner = str(args.get("runner") or "").strip() or None
    if runner and runner not in ("gradle", "pytest", "jest", "vitest", "go", "cargo"):
        raise S.ToolError("runner must be one of gradle, pytest, jest, vitest, go, cargo")
    kinds = {"gradle", "python", "js", "go", "cargo"}
    if runner:
        kinds = {{"pytest": "python", "jest": "js", "vitest": "js"}.get(runner, runner)}

    top = _project_top(root)
    if scope == "all":
        homes = _whole_project(root, top)
        if not homes:
            raise S.ToolError(_no_project(root, top))
        homes = {k: v for k, v in homes.items() if k in kinds}
        if "gradle" in homes:
            _plan_gradle(plan, {m: None for m in homes["gradle"]}, top, args, True)
        if "python" in homes:
            _plan_python(plan, {h: None for h in homes["python"]}, args, job_dir)
        if "js" in homes:
            _plan_js(plan, {h: None for h in homes["js"]}, top, args, job_dir, True)
        if "go" in homes:
            _plan_go(plan, {h: None for h in homes["go"]}, args)
        if "cargo" in homes:
            _plan_cargo(plan, homes["cargo"], args)
        plan.scope = "all tests"
        return plan

    if scope == "files":
        files = []
        for item in S._globs(args.get("files")):
            target = S._resolve(root / item if not os.path.isabs(item) else item)
            files.extend(S.list_files(target) if target.is_dir() else [target])
        if not files:
            raise S.ToolError("files is empty")
        plan.scope = f"{len(files)} given file(s)"
    else:
        files = _changed(root, base)
        plan.scope = f"{len(files)} file(s) changed against {base}"
        if not files:
            return plan
    files = files[:2000]

    # Kinds where the runner itself finds the related tests, or runs by package or crate.
    js, go, cargo = {}, {}, set()
    for path in files:
        kind = _kind(path)
        if kind not in kinds:
            continue
        home = _home_of(kind, path, root, top)
        if home is None:
            continue
        if kind == "js":
            js.setdefault(home, set()).add(path)
        elif kind == "go":
            go.setdefault(home, set()).add(path.parent)
        elif kind == "cargo":
            cargo.add(home)
    # Kinds where the tests are picked here: changed tests, tests named after a changed file, and the call graph.
    needs_graph = scope == "changed" and (kinds & {"gradle", "python"} or go)
    info = {}
    graph = _graph_tests(root, base, files, plan, info) if needs_graph else {}
    if info.get("over"):
        # Known before reading most of the project: say so now, not after the slow part.
        stop = info["stop"]
        if stop.get("estimate") and stop["depth"] > 1:
            # Counted by the name of a caller found on the way, not by what changed.
            changed = info.get("names", [])
            reached = (", ".join(changed[:3]) + (f" and {len(changed) - 3} more" if len(changed) > 3 else "")) or "what changed"

            def how(count, what):
                return f"About {count} test files use the name {what}, which calls {reached}, over the limit of {MAX_SELECTED_FILES}"
        elif stop.get("estimate"):

            def how(count, what):
                return f"About {count} test files use the name {what}, over the limit of {MAX_SELECTED_FILES}"
        else:

            def how(count, what):
                return f"More than {MAX_SELECTED_FILES} test files reach {what}, the limit"

        names = (stop.get("names") or info.get("search_names")) if stop.get("estimate") else info.get("names")
        raise S.ToolError(_too_many(root, files, info["tests"], how, names or [], [Path(p) for p in info.get("sample", [])]))
    picked = _select(root, top, files, kinds & {"gradle", "python"}, graph, plan)
    gradle = {home: tests for (kind, home), tests in picked.items() if kind == "gradle"}
    python = {home: tests for (kind, home), tests in picked.items() if kind == "python"}
    for test in graph:
        path = Path(test)
        home = _home_of("go", path, root, top) if path.suffix == ".go" and "go" in kinds else None
        if home is not None and path.parent not in go.get(home, ()):
            go.setdefault(home, set()).add(path.parent)
            plan.picked["graph"] += 1
    total = sum(len(t) for t in gradle.values()) + sum(len(t) for t in python.values())
    if total > MAX_SELECTED_FILES:

        def near(count, what):
            return f"{count} test files are near the changes, over the limit of {MAX_SELECTED_FILES}"

        sample = sorted(set().union(*gradle.values(), *python.values()))[:5]
        raise S.ToolError(_too_many(root, files, total, near, [], sample))
    _plan_gradle(plan, gradle, top, args, False)
    _plan_python(plan, python, args, job_dir)
    _plan_js(plan, js, top, args, job_dir, False)
    _plan_go(plan, go, args)
    _plan_cargo(plan, cargo, args)
    return plan


# ----------------------------------------------------------------------------- results


class Outcome:
    def __init__(self):
        self.passed = 0
        self.failed = 0
        self.skipped = 0
        self.failures = []  # (name, location, message lines)
        self.parsed = False


def _trim(text):
    lines = []
    for line in (text or "").splitlines():
        if not line.strip() or FRAMEWORK_FRAME.match(line):
            continue
        lines.append(S._shorten(line.rstrip(), 200))
        if len(lines) >= MESSAGE_LINES:
            break
    return lines


def _location(text, hint):
    """file:line of the first stack line that names [hint]'s file, else of any project-looking file."""
    stem = re.escape(hint) if hint else r"[\w-]+"
    for pattern in (
        rf"\(({stem}(?:\.\w+)+):(\d+)\)",
        rf"((?:[\w./-]*/)?{stem}(?:\.\w+)+):(\d+)",
        r"\(([\w$.-]+\.(?:kt|java|scala)):(\d+)\)",
    ):
        match = re.search(pattern, text or "")
        if match:
            path = match.group(1)
            return f"{S._show(path) if os.path.isabs(path) else path}:{match.group(2)}"
    return ""


def _parse_junit(paths, outcome):
    for path in paths:
        try:
            tree = ET.parse(path)
        except (ET.ParseError, OSError):
            continue
        outcome.parsed = True
        for case in tree.iter("testcase"):
            problem = case.find("failure")
            if problem is None:
                problem = case.find("error")
            if problem is not None:
                outcome.failed += 1
                classname = case.get("classname") or ""
                if "/" in classname or os.sep in classname:
                    # Vitest names the file, not a class.
                    name, hint = f"{classname} > {case.get('name')}", Path(classname).name.split(".")[0]
                else:
                    name = f"{classname.rsplit('.', 1)[-1]}.{case.get('name')}" if classname else case.get("name")
                    hint = classname.rsplit(".", 1)[-1] if classname else ""
                message, body = problem.get("message") or "", problem.text or ""
                text = body if message.strip() and message.strip().splitlines()[0] in body else "\n".join(filter(None, [message, body]))
                where = case.get("file") or ""
                if where and case.get("line"):
                    where = f"{where}:{case.get('line')}"
                outcome.failures.append((name, where or _location(text, hint), _trim(text)))
            elif case.find("skipped") is not None:
                outcome.skipped += 1
            else:
                outcome.passed += 1


def _parse_jest(path, outcome, cwd):
    if path is None:
        return
    try:
        data = json.loads(Path(path).read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return
    outcome.parsed = True
    for suite in data.get("testResults", []):
        results = suite.get("assertionResults") or []
        for result in results:
            status = result.get("status")
            if status == "passed":
                outcome.passed += 1
            elif status in ("pending", "skipped", "todo", "disabled"):
                outcome.skipped += 1
            elif status == "failed":
                outcome.failed += 1
                text = "\n".join(result.get("failureMessages") or [])
                stem = Path(suite.get("name", "")).name.split(".")[0]
                outcome.failures.append((result.get("fullName") or result.get("title"), _location(text, stem), _trim(text)))
        if not results and suite.get("status") == "failed":
            # A suite that failed to load (a syntax error, a missing import) has no tests.
            outcome.failed += 1
            text = suite.get("message") or suite.get("failureMessage") or ""
            outcome.failures.append((S._rel(suite.get("name", ""), cwd), "", _trim(text)))


def _go_location(text):
    """
    file:line of the failure in a Go test's output: the last place the test wrote from. What ends a
    failing test, t.Fatalf or t.Error at the assertion, comes after any t.Logf lines above it, and the
    first line was that of a loop's logging rather than of the assertion.
    """
    written = re.findall(r"(\S+_test\.go):(\d+):", text or "")
    return f"{written[-1][0]}:{written[-1][1]}" if written else _location(text, "")


def _parse_go(lines, outcome):
    output, failed_packages = {}, []
    for line in lines:
        try:
            event = json.loads(line)
        except ValueError:
            continue
        if not isinstance(event, dict):
            continue
        outcome.parsed = True
        key = (event.get("Package"), event.get("Test"))
        action = event.get("Action")
        if action == "output":
            output.setdefault(key, []).append(event.get("Output", ""))
        elif action == "build-output":
            output.setdefault((event.get("ImportPath"), None), []).append(event.get("Output", ""))
        elif event.get("Test") and action in ("pass", "fail", "skip"):
            if action == "pass":
                outcome.passed += 1
            elif action == "skip":
                outcome.skipped += 1
            else:
                outcome.failed += 1
                text = "".join(output.get(key, []))
                outcome.failures.append((f"{key[0].rsplit('/', 1)[-1]}.{key[1]}", _go_location(text), _trim(text)))
        elif action == "fail" and not event.get("Test"):
            failed_packages.append(key)
    named = {name.split(".")[0] for name, _, _ in outcome.failures}
    for key in failed_packages:
        if key[0] and key[0].rsplit("/", 1)[-1] not in named:
            text = "".join(output.get(key, []))
            outcome.failed += 1
            outcome.failures.append((f"package {key[0]}", _location(text, ""), _trim(text) or ["failed to build or run; see the log"]))


def _parse_cargo(lines, outcome):
    blocks, current = {}, None
    for line in lines:
        match = CARGO_TEST_LINE.match(line)
        if match:
            outcome.parsed = True
            name, status = match.groups()
            if status == "ok":
                outcome.passed += 1
            elif status == "ignored":
                outcome.skipped += 1
            else:
                outcome.failed += 1
                blocks.setdefault(name, [])
            continue
        header = re.match(r"^---- (\S+) stdout ----$", line)
        if header:
            current = header.group(1)
            blocks.setdefault(current, [])
        elif current is not None:
            if line.startswith(("failures:", "test result:")):
                current = None
            else:
                blocks[current].append(line)
    for name, text_lines in blocks.items():
        text = "\n".join(text_lines)
        outcome.failures.append((name, _location(text, ""), _trim(text)))


def _error_lines(lines):
    found = [S._shorten(line.rstrip(), 200) for line in lines if ERROR_LINE.match(line)]
    return found[:12]


# ----------------------------------------------------------------------------- jobs


def _cache_dir():
    base = Path(os.environ.get(CACHE_ENV) or Path.home() / ".cache" / "andcode" / "tests")
    base.mkdir(parents=True, exist_ok=True)
    return base


def _number(directory):
    """The number in the id of the run whose folder this is, 0 for another folder."""
    named = JOB_DIR.fullmatch(directory.name)
    return int(named.group(2)) if named else 0


def _runs_kept(base):
    """The folders of the runs kept on disk, oldest first."""

    def age(directory):
        named = JOB_DIR.fullmatch(directory.name)
        return (0, directory.name) if named is None or named.group(1) else (1, _number(directory))

    return sorted((p for p in base.iterdir() if p.is_dir()), key=age)


def _prune(base):
    for old in _runs_kept(base)[:-KEEP_JOBS]:
        if not _going(_stored(old)):
            shutil.rmtree(old, ignore_errors=True)


def _reserve(base):
    """
    A new run's id and folder. Numbers go on from the runs on disk, so an id an agent was given before a restart, or by
    another chat's server, never comes to mean a new run. Called with _JOBS_LOCK held.
    """
    number = max([_NEXT_JOB[0], *map(_number, _runs_kept(base))])
    while True:
        number += 1
        directory = base / f"t{number}"
        try:
            directory.mkdir()
        except FileExistsError:
            continue  # another server took it just now
        _NEXT_JOB[0] = number
        return directory.name, directory


def _started_at(pid):
    """What tells the process [pid] from a later one with the same number: when it started, as /proc has it ("" where
    /proc can't be read). None once it is gone."""
    try:
        os.kill(pid, 0)
    except PermissionError:
        pass
    except (OSError, OverflowError):
        return None
    try:
        return Path(f"/proc/{pid}/stat").read_text(encoding="utf-8", errors="replace").rsplit(")", 1)[1].split()[19]
    except (OSError, IndexError):
        return ""


def _stored(directory):
    """What a run's job.json says (see Job.save), or None where there is none, or one that no server wrote like that."""
    try:
        run = json.loads((directory / JOB_FILE).read_text(encoding="utf-8"))
        kept = {key: run[key] for key in JOB_FIELDS}
    except (OSError, ValueError, TypeError, KeyError):
        return None
    fits = all(isinstance(kept[key], kinds) for key, kinds in JOB_FIELDS.items()) and all(isinstance(label, str) for label in kept["runs"])
    # A result comes with its time, and has a first line.
    if not fits or (kept["text"] is None) != (kept["ended"] is None) or kept["text"] == "" or not re.fullmatch(r"t\d+", directory.name):
        return None
    return {**kept, "id": directory.name, "root": Path(kept["root"]), "log": directory / "output.log"}


def _going(run):
    """Whether [run], from _stored, is still going: it has no result yet, and the server that started it lives."""
    return run is not None and run["text"] is None and _started_at(run["pid"]) == run["server"]


def _load_libc():
    """The C library, for prctl; None where ctypes cannot load it."""
    try:
        import ctypes

        return ctypes.CDLL(None)
    except Exception:  # noqa: BLE001 - no prctl here; the atexit hook still stops a run
        return None


# Looked up with the module, before the files server's worker threads start: a child forked while another
# thread holds the loader's lock would hang if it had to import, dlopen or look a symbol up before exec.
_PRCTL = getattr(_load_libc(), "prctl", None)


def _die_with_parent():
    # Runs in the child before exec: the kernel sends it SIGTERM when the thread that started it dies
    # (PR_SET_PDEATHSIG = 1), so a run never outlives a files server that was killed outright. Only a
    # plain call here.
    if _PRCTL is not None:
        try:
            _PRCTL(1, signal.SIGTERM)
        except Exception:  # noqa: BLE001, S110 - best effort; the atexit hook still stops it
            pass


def _copy_capped(stream, log):
    """Copies a run's output to [log]: the first LOG_HEAD_BYTES as they come, then only the last LOG_TAIL_BYTES."""
    written, dropped, tail = 0, 0, bytearray()
    try:
        while True:
            chunk = stream.read1(65536)
            if not chunk:
                break
            room = LOG_HEAD_BYTES - written
            if room > 0:
                log.write(chunk[:room])
                log.flush()
                written += min(room, len(chunk))
                chunk = chunk[room:]
            if chunk:
                tail += chunk
                if len(tail) > LOG_TAIL_BYTES:
                    dropped += len(tail) - LOG_TAIL_BYTES
                    del tail[: len(tail) - LOG_TAIL_BYTES]
    except (OSError, ValueError):
        pass
    finally:
        # The worker closes the log once it stops waiting for this thread, so these can come too late.
        try:
            if dropped:
                # Start the kept end on a whole line.
                cut = tail.find(b"\n") + 1
                dropped += cut
                del tail[:cut]
                log.write(f"\n[... {dropped} bytes of output left out ...]\n".encode())
            log.write(bytes(tail))
            log.flush()
        except (OSError, ValueError):
            pass
        stream.close()


def _stop_all_jobs():
    """Stops every run still going when the files server exits (stdin closed, or SIGTERM)."""
    with _JOBS_LOCK:
        jobs = [job for job in _JOBS.values() if job.running()]
    for job in jobs:
        job.interrupted = job.cancelled = True
        job._stop(grace=2)
    for job in jobs:
        job.thread.join(timeout=1)  # it writes down what had run until then


atexit.register(_stop_all_jobs)


class Job:
    def __init__(self, job_id, root, plan, job_dir, timeout, max_failures, max_chars):
        self.id = job_id
        self.root = root
        self.plan = plan
        self.dir = job_dir
        self.log = job_dir / "output.log"
        self.timeout = timeout
        self.max_failures = max_failures
        self.max_chars = max_chars
        self.started = time.time()
        self.finished = None
        self.proc = None
        self.cancelled = False
        self.interrupted = False
        self.timed_out = False
        self.results = []  # (run, exit code, Outcome, error lines)
        self.text = None
        self.thread = threading.Thread(target=self._work, daemon=True)

    def save(self):
        """Writes job.json, from which a later server answers for this run. A full disk must not end the run."""
        pid = os.getpid()
        run = {
            "root": str(self.root),
            "scope": self.plan.scope,
            "runs": [run.label for run in self.plan.runs],
            "started": self.started,
            "timeout": self.timeout,
            "pid": pid,
            "server": _started_at(pid),
            "ended": None if self.text is None else time.time(),
            "text": self.text,
        }
        part = self.dir / f"{JOB_FILE}.part"
        try:
            part.write_text(json.dumps(run), encoding="utf-8")
            os.replace(part, self.dir / JOB_FILE)
        except OSError:
            pass

    def _env(self):
        env = dict(os.environ)
        env.update({"CI": "true", "NO_COLOR": "1", "FORCE_COLOR": "0", "TERM": "dumb", "PYTHONUNBUFFERED": "1", "RUST_BACKTRACE": "0"})
        return env

    def _work(self):
        try:
            with open(self.log, "wb") as log:
                for run in self.plan.runs:
                    if self.cancelled or self.timed_out:
                        break
                    log.write(f"$ (cd {run.cwd} && {' '.join(run.cmd)})\n".encode())
                    log.flush()
                    run_started = time.time()
                    start = log.tell()
                    code = self._execute(run, log)
                    log.flush()
                    self.results.append((run, code, *self._outcome(run, start, run_started)))
        except Exception as exc:  # noqa: BLE001 - reported to the agent with the result
            self.plan.notes.append(f"The runner stopped: {type(exc).__name__}: {exc}")
        finally:
            # The report first: whoever sees `finished` set reads `text` right after.
            try:
                self.text = self._report()
            except Exception as exc:  # noqa: BLE001 - the agent is told, and the job must not look running
                self.text = f"The runner stopped while reporting: {type(exc).__name__}: {exc}"
            self.save()
            self.finished = time.time()

    def _execute(self, run, log):
        try:
            # Its own process group, so a stop reaches everything it started; and the kernel stops it if
            # the files server dies without cleaning up (the atexit hook below covers a normal exit).
            self.proc = subprocess.Popen(
                run.cmd, cwd=str(run.cwd), stdout=subprocess.PIPE, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL,
                env=self._env(), start_new_session=True, preexec_fn=_die_with_parent,  # noqa: PLW1509 - it only calls prctl
            )
        except OSError as exc:
            log.write(f"could not start {run.cmd[0]}: {exc}\n".encode())
            return 127
        pump = threading.Thread(target=_copy_capped, args=(self.proc.stdout, log), daemon=True)
        pump.start()
        code = None
        while code is None:
            left = self.started + self.timeout - time.time()
            if self.cancelled or left <= 0:
                self.timed_out = not self.cancelled
                self._stop()
                code = self.proc.wait()
                break
            with contextlib.suppress(subprocess.TimeoutExpired):
                code = self.proc.wait(timeout=max(0.1, min(1.0, left)))
        # A process the run left behind (a daemon) may hold the pipe open; don't wait on it for long.
        pump.join(timeout=10)
        return code

    def _stop(self, grace=5):
        proc = self.proc
        if proc is None or proc.poll() is not None:
            return
        for sig in (signal.SIGTERM, signal.SIGKILL):
            try:
                os.killpg(proc.pid, sig)
            except (ProcessLookupError, PermissionError):
                return
            try:
                proc.wait(timeout=grace)
                break
            except subprocess.TimeoutExpired:
                continue
        # The leader is gone, but a process it started may still be in the group and may ignore TERM.
        try:
            os.killpg(proc.pid, signal.SIGKILL)
        except (ProcessLookupError, PermissionError):
            pass

    def _outcome(self, run, start, run_started):
        outcome = Outcome()
        with open(self.log, "rb") as log:
            log.seek(start)
            lines = log.read().decode("utf-8", errors="replace").splitlines()
        if run.parser == "junit":
            paths = []
            if run.report is not None and run.report.is_file():
                paths.append(run.report)
            for directory in run.collect or ():
                if directory.is_dir():
                    paths += [p for p in directory.glob("*/TEST-*.xml") if p.stat().st_mtime >= run_started - 1]
            _parse_junit(sorted(paths), outcome)
        elif run.parser == "jest":
            _parse_jest(run.report, outcome, run.cwd)
        elif run.parser == "go":
            _parse_go(lines, outcome)
        elif run.parser == "cargo":
            _parse_cargo(lines, outcome)
        errors = _error_lines(lines)
        if not errors:
            errors = [S._shorten(line.rstrip(), 200) for line in lines[-LOG_TAIL_LINES:] if line.strip()]
        return outcome, errors

    def running(self):
        return self.finished is None

    def _verdict(self, failed):
        if self.interrupted:
            return "INTERRUPTED, as the files server stopped"
        if self.cancelled:
            return "CANCELLED"
        if self.timed_out:
            return f"TIMED OUT after {self.timeout} s"
        return "FAILED" if failed else "PASSED"

    # Each part of a run's report, said only where there is something to say; the complexity predates runs being kept on
    # disk. skipcq: PY-R1000
    def _report(self):
        took = (self.finished or time.time()) - self.started
        passed = sum(o.passed for _, _, o, _ in self.results)
        failed = sum(o.failed for _, _, o, _ in self.results)
        skipped = sum(o.skipped for _, _, o, _ in self.results)
        stopped = self.cancelled or self.timed_out
        broken = [(run, code, errors) for run, code, o, errors in self.results if code != 0 and o.failed == 0 and not stopped]
        head = [f"{self._verdict(failed or broken)}: {failed} failed, {passed} passed, {skipped} skipped in {took:.0f} s ({self.plan.scope})."]
        if not stopped and not broken and not (passed or failed or skipped):
            # "PASSED" alone read as a clean run where the runner had found no test to run. A run that broke
            # says so below: there the runner may well have had tests. Only a report that was read says the
            # runner found none: with no report (Gradle skips a test task that is up to date) nothing is known.
            if all(o.parsed for _, _, o, _ in self.results):
                head.append("No tests ran: the runner found none to run where it looked (no test files there, or none matching name).")
            else:
                head.append(
                    "No test results: the runner finished without a report to read (Gradle skips a test task that is "
                    "up to date; change a file or pass the runner's rerun option to run it again)."
                )
        picked = self.plan.picked
        if any(picked.values()):
            given = "given" if self.plan.scope.endswith("given file(s)") else "changed"
            head.append(f"Picked test files: {picked['changed']} {given}, {picked['name']} by name, {picked['graph']} by call graph.")
        head.extend(self.plan.graph_notes)
        lines = list(head)
        for run, code, outcome, _ in self.results:
            state = "ok" if code == 0 else f"exit {code}"
            counts = f"{outcome.failed} failed, {outcome.passed} passed" if outcome.parsed else "no test report"
            lines.append(f"- {run.label}: {state}, {counts}")
        for run in self.plan.runs[len(self.results):]:
            lines.append(f"- {run.label}: not run")
        failures = [f for _, _, o, _ in self.results for f in o.failures]
        if failures:
            lines.append("Failures:")
            by_name = {}
            for path in self.plan.tests:
                by_name.setdefault(path.name, []).append(path)
            for number, (name, where, message) in enumerate(failures[: self.max_failures], 1):
                file_name, _, line = where.partition(":")
                if "/" not in file_name and len(by_name.get(file_name, ())) == 1:
                    where = f"{S._show(by_name[file_name][0])}:{line}"
                lines.append(f"{number}. {name}" + (f" — {where}" if where else ""))
                lines.extend(f"   {line}" for line in message)
            if len(failures) > self.max_failures:
                lines.append(f"… and {len(failures) - self.max_failures} more (raise max_failures, or read the log)")
        for run, code, errors in broken:
            lines.append(f"{run.label} exited {code} without a failing test" + (":" if errors else "; see the log."))
            lines.extend(f"   {line}" for line in errors)
        lines.extend(note for note in self.plan.notes if note not in self.plan.graph_notes)
        lines.append(f"Full output: {self.log}")
        return S._clip("\n".join(lines), self.max_chars)


def _wait_while(going, wait):
    """Waits up to [wait] seconds while [going](seconds), which itself waits up to so many, says that a run goes on; not
    after the client has cancelled the call. The server answers other calls meanwhile."""
    S._only_waits()  # skipcq: PYL-W0212
    until = time.monotonic() + wait
    while S._cancel_reason() is None:  # skipcq: PYL-W0212
        left = until - time.monotonic()
        if left <= 0 or not going(min(left, WAIT_STEP_S)):
            return


def _still_running(run_id, started, timeout, labels, log, where=""):
    return (
        f"Still running after {time.time() - started:.0f} s{where} (job {run_id}, limit {timeout} s): "
        + "; ".join(labels)
        + f". Call files_test_results with job: \"{run_id}\" for the result. Output so far: {log}"
    )


def _wait_for(job, wait):
    def going(seconds):
        job.thread.join(timeout=seconds)
        return job.running()

    _wait_while(going, wait)
    if job.running() and _not_wanted():
        _cancel(job)
    if job.running():
        return _still_running(job.id, job.started, job.timeout, [run.label for run in job.plan.runs], job.log)
    return job.text


def _not_wanted():
    """Whether the client cancelled this call because its user stopped it, not because it took too long."""
    reason = S._cancel_reason()  # skipcq: PYL-W0212
    return reason is not None and not TOO_SLOW.search(reason)


def _near(one, other):
    """Whether one of two folders is, or is in, the other."""
    return one == other or one in other.parents or other in one.parents


def _builds(plan):
    """The folders of the Gradle builds that [plan] runs."""
    return {run.cwd for run in plan.runs if run.collect is not None}


def _refuse_second(matches):
    """An error when a job that [matches] is still running: a project's tests run once at a time."""
    for job in _JOBS.values():
        if job.running() and matches(job):
            raise S.ToolError(f"tests are already running here (job {job.id}); call files_test_results with that job, or cancel it")


# A run from its arguments to its report, each way there is nothing to run told apart; the complexity predates runs
# being kept on disk. skipcq: PY-R1000
def tool_run_tests(args):
    root = _project_root(args)
    wait = S._int(args, "wait", DEFAULT_WAIT_S, low=0, high=MAX_WAIT_S)
    timeout = S._int(args, "timeout", DEFAULT_TIMEOUT_S, low=10, high=MAX_TIMEOUT_S)
    max_failures = S._int(args, "max_failures", DEFAULT_MAX_FAILURES, high=100)
    max_chars = S._int(args, "max_chars", DEFAULT_CHARS, low=500, high=100000)
    if str(args.get("name") or "").strip().startswith("-"):
        raise S.ToolError("name can't start with '-' (it would be read as an option)")
    with _JOBS_LOCK:
        _refuse_second(lambda job: _near(job.root, root))
        cache = _cache_dir()
        job_id, job_dir = _reserve(cache)
    job = None
    try:
        plan = make_plan(root, args, job_dir)
        if plan.runs and args.get("dry_run") is not True and not _not_wanted():
            # Two modules asked about by their paths are runs of one Gradle build.
            builds = _builds(plan)
            with _JOBS_LOCK:
                _refuse_second(lambda job: not builds.isdisjoint(_builds(job.plan)))
            job = Job(job_id, root, plan, job_dir, timeout, max_failures, max_chars)
    finally:
        if job is None:
            shutil.rmtree(job_dir, ignore_errors=True)
    if not plan.runs:
        if plan.scope.startswith("0 file(s) changed"):
            return f"No files changed against {args.get('base') or 'HEAD'}, so there is nothing to test. Pass scope: \"all\" to run every test."
        if args.get("scope") == "all":
            # Advice to pass scope "all" would only repeat the call: say what was missing instead.
            wanted = str(args.get("runner") or "").strip()
            reasons = plan.notes or [
                f"No {wanted} tests found under {S._show(root)}, no matter which files changed."
                if wanted
                else "No test runner was found for this folder (pytest, jest, vitest, go, cargo or Gradle)."
            ]
            hint = " Pass path to the project's folder, or runner for the one its tests use." if not args.get("runner") else ""
            return f"Nothing to run for {plan.scope}. " + " ".join(reasons) + hint
        reasons = plan.notes or ["No tests are near these files: no test file changed, none is named after a changed file, and the call graph found none."]
        return f"Nothing to run for {plan.scope}. " + " ".join(reasons) + ' Pass scope: "all" to run every test.'
    if args.get("dry_run") is True:
        lines = [f"Would run ({plan.scope}):"]
        lines += [f"- {run.label}\n  $ (cd {S._show(run.cwd)} && {' '.join(run.cmd)})" for run in plan.runs]
        lines += plan.notes
        return S._clip("\n".join(lines), max_chars)
    if job is None:
        return "Cancelled before the tests started."
    job.save()
    _prune(cache)
    with _JOBS_LOCK:
        _JOBS[job_id] = job
    job.thread.start()
    return _wait_for(job, wait)


def _cancel(job):
    job.cancelled = True
    job.thread.join(timeout=15)


def _ago(seconds):
    for size, unit in ((86400, "d"), (3600, "h"), (60, "min")):
        if seconds >= size:
            return f"{seconds // size:.0f} {unit} ago"
    return "just now"


def _earlier_state(run):
    """The first line of what is known of [run], a run of another files server."""
    if run["text"] is not None:
        return f"{run['text'].splitlines()[0]} ({_ago(time.time() - run['ended'])})"
    if _going(run):
        return "running, started by another session"
    return "INTERRUPTED: the files server stopped while the tests were running, so there is no result; run them again."


def _earlier_result(job_id, args):
    """files_test_results for a run that this server did not start: one before a restart, or another chat's."""
    directory = _cache_dir() / job_id
    run = _stored(directory) if JOB_DIR.fullmatch(job_id) else None
    if run is None:
        raise S.ToolError(f"no test run {job_id}; the last {KEEP_JOBS} are kept, and files_test_results without job lists this project's")
    if args.get("cancel") is True and _going(run):
        raise S.ToolError(f"test run {job_id} was started by another session, which alone can cancel it")

    def going(seconds):
        nonlocal run
        if _going(run):
            time.sleep(seconds)
            run = _stored(directory) or run
        return _going(run)

    _wait_while(going, S._int(args, "wait", DEFAULT_WAIT_S, low=0, high=MAX_WAIT_S))  # skipcq: PYL-W0212
    if run["text"] is not None:
        where = "" if _near(run["root"], _project_root({})) else f" of {S._show(run['root'])}, another project,"  # skipcq: PYL-W0212
        return f"{run['text']}\nThis run{where} ended {_ago(time.time() - run['ended'])}, in another session or before a restart."
    if _going(run):
        return _still_running(job_id, run["started"], run["timeout"], run["runs"], run["log"], " in another session")
    return f"{_earlier_state(run)} It was to run {'; '.join(run['runs'])} ({run['scope']}). Output until then: {run['log']}"


def tool_test_results(args):
    job_id = str(args.get("job") or "").strip()
    if not job_id:
        with _JOBS_LOCK:
            jobs = dict(_JOBS)
        here = _project_root({})
        earlier = filter(None, (_stored(directory) for directory in _runs_kept(_cache_dir()) if directory.name not in jobs))
        rows = {run["id"]: (run["root"], _earlier_state(run)) for run in earlier if _near(run["root"], here)}
        rows.update((job.id, (job.root, "running" if job.running() else job.text.splitlines()[0])) for job in jobs.values())
        # The newest last, whichever server started them.
        latest = sorted(rows, key=lambda name: int(name[1:]))[-KEEP_JOBS:]
        return "\n".join(f"- {name} ({S._show(rows[name][0])}): {rows[name][1]}" for name in latest) or "No test runs here yet."  # skipcq: PYL-W0212
    job = _JOBS.get(job_id)
    if job is None:
        return _earlier_result(job_id, args)
    if args.get("cancel") is True and job.running():
        _cancel(job)
    return _wait_for(job, S._int(args, "wait", DEFAULT_WAIT_S, low=0, high=MAX_WAIT_S))


# ----------------------------------------------------------------------------- registration


def _tools():
    runs_code = {"readOnlyHint": False, "destructiveHint": False, "idempotentHint": False, "openWorldHint": True}
    path_prop = {"type": "string", "description": "Project directory (default: the current directory)."}
    return [
        {
            "name": "files_run_tests",
            "description": (
                "Runs the tests near what changed (default: the git work tree against HEAD) with the project's own "
                "runner, and returns a short list of failures with file:line and the assertion, not the whole log. "
                "Finds the runner: Gradle (Android unit tests via testDebugUnitTest, JVM via test), pytest, Jest, "
                "Vitest, go test, cargo test. Picks tests by changed test files, tests named after a changed file and "
                "the call graph (Gradle, pytest), the runner's own related-tests mode (Jest, Vitest), or the changed "
                f"packages and crates (Go, Rust). Over {MAX_SELECTED_FILES} test files near the change, it says so at once and names the "
                f"tests in the changed files' own folders to pass as files. The call graph gets about {GRAPH_BUDGET_S} s and says when "
                "it stopped early. Use after edits, before saying you are done. This runs project code. "
                "A run longer than `wait` keeps going in the background: fetch it with files_test_results. "
                "dry_run: true shows the commands without running them."
            ),
            "inputSchema": {
                "type": "object",
                "properties": {
                    "path": path_prop,
                    "scope": {"type": "string", "enum": ["changed", "all", "files"], "description": "changed (default), all, or files."},
                    "files": {"type": "array", "items": {"type": "string"}, "description": "Test or source files to run the tests of (scope files)."},
                    "base": {"type": "string", "description": "Git ref the changes are measured against (default HEAD; e.g. main for a branch)."},
                    "name": {"type": "string", "description": "Only tests whose name matches (pytest -k, Gradle --tests, jest/vitest -t, go -run, cargo filter)."},
                    "runner": {"type": "string", "enum": ["gradle", "pytest", "jest", "vitest", "go", "cargo"], "description": "Only this runner."},
                    "gradle_task": {"type": "string", "description": "Gradle test task, e.g. testFreeDebugUnitTest for a flavoured app (default: testDebugUnitTest or test)."},
                    "wait": {"type": "integer", "description": f"Seconds to wait for the result (default {DEFAULT_WAIT_S}, max {MAX_WAIT_S})."},
                    "timeout": {"type": "integer", "description": f"Seconds before the run is stopped (default {DEFAULT_TIMEOUT_S}, max {MAX_TIMEOUT_S})."},
                    "max_failures": {"type": "integer", "description": f"Failures listed (default {DEFAULT_MAX_FAILURES})."},
                    "max_chars": {"type": "integer", "description": f"Reply budget (default {DEFAULT_CHARS})."},
                    "dry_run": {"type": "boolean", "description": "Show what would run, without running it."},
                },
            },
            "annotations": {"title": "Run tests", **runs_code},
        },
        {
            "name": "files_test_results",
            "description": (
                "The result of a files_run_tests run that was still going, or of an earlier one: waits up to `wait` seconds. "
                "Without job, lists the project's last runs. cancel: true stops the run."
            ),
            "inputSchema": {
                "type": "object",
                "properties": {
                    "job": {"type": "string", "description": "The job id files_run_tests gave, like t1."},
                    "wait": {"type": "integer", "description": f"Seconds to wait (default {DEFAULT_WAIT_S}, max {MAX_WAIT_S})."},
                    "cancel": {"type": "boolean", "description": "Stop the run."},
                },
            },
            "annotations": {"title": "Test results", **runs_code, "openWorldHint": False},
        },
    ]


def register(namespace):
    """Called by the files server with its globals(); returns (tool definitions, handlers)."""
    global S
    S = _Server(namespace)
    return _tools(), {"files_run_tests": tool_run_tests, "files_test_results": tool_test_results}


class _Server:
    """The live globals of the files server, so a patched helper there is seen here too."""

    def __init__(self, namespace):
        self.__dict__["_ns"] = namespace

    def __getattr__(self, name):
        return self._ns[name]
