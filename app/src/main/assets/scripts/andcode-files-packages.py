"""
What a JavaScript or TypeScript project calls its own modules: ``import { x } from "@acme/core"`` where a package.json of the
project has that name, ``"@/views/list"`` where a tsconfig.json says what "@/" stands for, ``"#db"`` where a package's own imports do.

The rules are those of Node (exports and imports of a package.json) and of TypeScript (paths of a tsconfig.json; the longest
start before a star wins), with one difference: what is asked for is the source that is edited, not the file that is run. So
every condition of an export counts, and what a build writes to dist/ stands for its source in src/. Nothing of node_modules
is read.

And what a Python project takes from others, by the files where it says so.

andcode-files-mcp.py loads this file; it has no tools of its own.
"""

import os
import re

try:
    import tomllib
except ImportError:  # a Python older than 3.11
    tomllib = None

MANIFESTS = re.compile(r"(?:^|/)(?:(?:package|[jt]sconfig[\w.-]*)\.json|[\w-]+\.config\.[cm]?[jt]s)$")
_LOCAL = re.compile(r"(?:file|link|portal|workspace):(.*)")  # a package that is a folder of this machine, or one of the project's own
_PLACE = re.compile(r"['\"`](?:\.{0,2}/|src\b)|\b(?:resolve|join|URL|__dirname)\b")  # what an alias has for its value where that is a path
_SUFFIX = re.compile(r"(?:\.d)?\.[cm]?[jt]sx?$")
_ENTRIES = ("source", "module", "main", "types", "typings", "browser", "react-native")
_BUILT = {"dist", "lib", "build", "out", "output", "es", "esm", "cjs", "umd", "types", "typings"}
_BUILTINS = set(
    "assert async_hooks buffer child_process cluster console constants crypto dgram diagnostics_channel dns domain events fs http http2 "
    "https inspector module net os path perf_hooks process punycode querystring readline repl stream string_decoder sys timers tls "
    "trace_events tty url util v8 vm wasi worker_threads zlib".split()
)
_IN_BUILTINS = {"promises", "strict", "posix", "win32", "types", "web", "consumers"}  # what those have in them: ``fs/promises``
_SEARCHES = re.compile(r"\b(?:modules|modulePaths|moduleDirectories|root)\b['\"]?\s*:\s*\[")  # where a bundler or a test runner looks for a module by its name
MAX_EXTENDS = 8  # settings that take more from others, one after another, are followed no further
PY_MANIFESTS = re.compile(r"(?:^|/)(?:[\w-]*requirements[\w.-]*\.(?:txt|in)|requirements/[^/]+\.(?:txt|in)|pyproject\.toml|Pipfile|setup\.(?:py|cfg)|tox\.ini)$")
_PY_TAKES = re.compile(r"^[ \t]*(?:install_requires|tests_require|setup_requires|requires|deps)[ \t]*=[ \t]*(?:\[([^\]]*)\]|([^\n]*(?:\n[ \t]+[^\n]*)*))", re.MULTILINE)
_PY_ONE = re.compile(r"\s*([A-Za-z\d][\w.-]*)\s*(?:$|[\[<>=!~;@#(,])")
# what the packages that are not called like their modules have
_PY_MODULES = {
    "attrs": "attr", "beautifulsoup4": "bs4", "djangorestframework": "rest_framework", "opencv_python": "cv2", "pillow": "pil", "pycryptodome": "crypto",
    "pyjwt": "jwt", "python_dateutil": "dateutil", "pyyaml": "yaml", "scikit_learn": "sklearn",
}


def stem(path):
    """[path] without what tells the language of a module: ``list`` for list.ts, list.jsx and list.d.ts."""
    return _SUFFIX.sub("", path)


def _strings(value):
    """Every string in [value], the conditions and the fallbacks of an export as they come."""
    if isinstance(value, str):
        return [value]
    return [text for each in (value.values() if isinstance(value, dict) else value if isinstance(value, list) else ()) for text in _strings(each)]


def _filling(pattern, wanted):
    """What the star of [pattern] stands for in [wanted], "" where it has none and is the same; None where it does not fit."""
    head, star, tail = pattern.partition("*")
    if not star:
        return "" if pattern == wanted else None
    fits = len(wanted) >= len(head) + len(tail) and wanted.startswith(head) and wanted.endswith(tail)
    return wanted[len(head) : len(wanted) - len(tail)] if fits else None


def _meant(table, wanted):
    """What [table], {pattern: target}, gives for [wanted]: by the pattern that is the same, else the one that says most before its star."""
    fits = [(("*" not in pattern, len(pattern.partition("*")[0])), pattern) for pattern in table if _filling(pattern, wanted) is not None]
    if not fits:
        return []
    pattern = max(fits)[1]
    return [target.replace("*", _filling(pattern, wanted)) for target in _strings(table[pattern])]


def _named(spec):
    """(the package, the path in it) of the specifier [spec]."""
    parts = spec.split("/")
    at = 2 if spec.startswith("@") else 1
    return "/".join(parts[:at]), "/".join(parts[at:])


def _exports(manifest):
    """The exports of a package.json by path, also where it writes only what "." is."""
    said = manifest.get("exports")
    if isinstance(said, dict) and any(key.startswith(".") for key in said):
        return said
    return {".": said} if said else {}


def _sources(folder, manifest, path):
    """The modules that [path] of the package in [folder] may be, "" for the package itself, each without its suffix."""
    said = _meant(_exports(manifest), f"./{path}" if path else ".")
    if not path:
        said += [manifest[key] for key in _ENTRIES if isinstance(manifest.get(key), str)]
    found = set()
    for each in [*said, path or "index"]:
        parts = [part for part in stem(os.path.normpath(each).replace(os.sep, "/")).split("/") if part != "."]
        rest = list(parts)
        while rest and rest[0] in _BUILT:
            rest = rest[1:]
        found |= {tuple(parts), tuple(rest), ("src", *rest)}
    return {os.path.normpath(os.path.join(folder, *parts)) for parts in found}


def python_takes(texts):
    """In lower case, the modules of what a Python project says it takes from others in [texts], {the name of a file that
    PY_MANIFESTS takes: its text}, without what is its own."""
    said = [_said_to_take(name.rsplit("/", 1)[-1], text) for name, text in texts.items()]
    found, own = ({each.lower().replace("-", "_") for one in said for each in one[part]} for part in (0, 1))
    return (found - own) | {_PY_MODULES[each] for each in found - own if each in _PY_MODULES}


def _said_to_take(name, text):
    """(the packages that the [text] of a file called [name] says are taken from others, the names it has for what is the project's own)."""
    if name.endswith((".txt", ".in")):
        return _packages(text.split("\n")), []
    if name in ("setup.py", "setup.cfg", "tox.ini"):
        listed = [re.split(r"[\n,]|(?<=['\"])|(?=['\"])", listed) if listed else lines.split("\n") for listed, lines in _PY_TAKES.findall(text)]
        return _packages([each for one in listed for each in one]), re.findall(r"(?:^[ \t]*|[(,]\s*)(?:name|NAME)\s*=\s*['\"]?([\w.-]+)", text, re.MULTILINE)
    said = _toml(text)
    return _packages(_taken(said)), _strings([_table(said, "project").get("name"), _table(said, "tool", "poetry").get("name")])


def _packages(lines):
    """The name of the package that each of [lines] asks for: ``requests[socks]>=2``."""
    return [each.group(1) for each in map(_PY_ONE.match, lines) if each]


def _toml(text):
    try:
        return tomllib.loads(text) if tomllib is not None else {}
    except ValueError:
        return {}


def _table(said, *keys):
    """The table of [keys], one in another, in what a file of TOML says, [said]; an empty one where it has none."""
    for key in keys:
        said = said.get(key) if isinstance(said, dict) else None
    return said if isinstance(said, dict) else {}


def _taken(said):
    """Each package that the pyproject.toml or the Pipfile which says [said] takes from others, as it is written there."""
    groups = [_table(group, "dependencies") for group in _table(said, "tool", "poetry", "group").values()]
    named = [_table(said, "tool", "poetry", key) for key in ("dependencies", "dev-dependencies")] + [*groups, _table(said, "packages"), _table(said, "dev-packages")]
    listed = [_table(said, "project").get("dependencies"), _table(said, "project", "optional-dependencies"), _table(said, "dependency-groups"), _table(said, "build-system").get("requires")]
    return [name for each in named for name in each] + _strings(listed)


def _within(folder, around):
    return folder == around or folder.startswith(around.rstrip(os.sep) + os.sep)


class Packages:
    """The packages and the path settings of a project, by [names], its files below [root] that MANIFESTS takes; [read] gives
    what a JSON file of them says, or None, and [text] the text of another one."""

    def __init__(self, root, names, read, text):
        self.root = os.path.normpath(root)
        self.configs = [os.path.join(root, name) for name in names if not name.endswith(".json")]  # of bundlers and test runners
        self.text = text
        self.packages = {}  # the name of a package -> [(its folder, its package.json)]
        self.takes = []  # (the folder of a package, {the name of a package it depends on: which one it takes})
        self.imports = []  # (the folder of a package, its imports)
        self.settings = {}  # the path of a tsconfig.json -> what it says
        for name in sorted(name for name in names if name.endswith(".json")):
            path = os.path.normpath(os.path.join(root, name))
            said = read(path)
            if isinstance(said, dict):
                self._add(path, said)
        self.paths = sorted((each for each in map(self._paths_of, self.settings) if each), key=lambda each: -len(each[0]))
        self.imports.sort(key=lambda each: -len(each[0]))
        self._known = {}
        self._given = {}  # the name of a module of Node -> whether the settings of a bundler or a test runner may give it to another one

    def _add(self, path, said):
        folder = os.path.dirname(path)
        if not path.endswith("package.json"):
            self.settings[path] = said
            return
        if isinstance(said.get("name"), str):
            self.packages.setdefault(said["name"], []).append((folder, said))
        if isinstance(said.get("imports"), dict):
            self.imports.append((folder, said["imports"]))
        self.takes.append((folder, {name: which for key, value in said.items() if key.lower().endswith("dependencies") and isinstance(value, dict) for name, which in value.items()}))

    def _paths_of(self, path):
        """(the folder that the settings [path] hold for, the folder their paths start from, the paths), their own or those of
        what they extend; None without any."""
        at = path
        for _ in range(MAX_EXTENDS):
            said = self.settings.get(at)
            if said is None:
                return None
            options = said.get("compilerOptions")
            options = options if isinstance(options, dict) else {}
            if isinstance(options.get("paths"), dict):
                base = options.get("baseUrl")
                table = {pattern: target for pattern, target in options["paths"].items() if pattern != "*"}  # "*" is every module there is
                return os.path.dirname(path), os.path.join(os.path.dirname(at), base if isinstance(base, str) else "."), table
            at = next(filter(None, (self._extended(at, each) for each in _strings(said.get("extends")))), "")
        return None

    def _extended(self, path, name):
        """The path of the settings of the project that those of [path] extend as [name], or None."""
        package, inner = _named(name)
        folders = [os.path.dirname(path)] if name.startswith(".") else [folder for folder, _ in self.packages.get(package, ())]
        tries = [os.path.normpath(os.path.join(folder, name if name.startswith(".") else inner)) for folder in folders]
        return next((each + more for each in tries for more in ("", ".json", "/tsconfig.json") if each + more in self.settings), None)

    def inside(self, spec, caller):
        """The modules of the project, each without its suffix, that [spec] may be in the file [caller]; none where it is one of
        the project's but nothing says which; None where it is not known to be one."""
        key = (spec, os.path.dirname(caller))
        if key not in self._known:
            self._known[key] = self._find(*key)
        return self._known[key]

    def _find(self, spec, folder):
        if spec.startswith((".", "/")):
            return None
        set_down = self._set_down(spec, folder)
        if set_down:
            return set_down
        name, inner = _named(spec)
        beside = self._beside(name, inner, folder)
        if beside is not None:
            return beside
        if name in self.packages:
            return {module for package, manifest in self.packages[name] for module in _sources(package, manifest, inner)}
        return set() if re.match(r"[@~#]/", spec) else None

    def _beside(self, name, inner, folder):
        """The modules that [inner] of the package [name] may be, where a package.json around [folder] says that it is a folder of the
        project or another one of its packages; none where an alias of a bundler's gives the name to some file, and None where
        nothing says so."""
        takes = sorted(((around, names[name]) for around, names in self.takes if name in names and _within(folder, around)), key=lambda each: -len(each[0]))
        if not takes:
            return None
        which = takes[0][1]
        local = _LOCAL.match(which) if isinstance(which, str) else None
        if local is None:
            return set() if self._aliased(name) else None
        if which.startswith("workspace:") and not local.group(1).startswith("."):
            real = local.group(1).rpartition("@")[0] or name  # ``workspace:@acme/core@*`` has another name here
            return self._modules_of(self.packages.get(real, ()), inner)
        return self._in_folders([os.path.normpath(os.path.join(around, local.group(1))) for around, _ in takes], inner)

    def _in_folders(self, bases, inner):
        """The modules that [inner] may be of the packages in the folders [bases]; None where none of those is in the project."""
        found = self._modules_of([each for held in self.packages.values() for each in held if each[0] in bases], inner)
        return found or {os.path.join(base, inner or "index") for base in bases if _within(base, self.root)} or None

    def of_folder(self, folder):
        """The modules that the package in [folder] may be, by its package.json, each without its suffix; none where there is no such file."""
        return self._modules_of([each for held in self.packages.values() for each in held if each[0] == folder], "")

    @staticmethod
    def _modules_of(packages, inner):
        """The modules that [inner] may be of any of [packages], each a folder with what its package.json says."""
        return {module for package, manifest in packages for module in _sources(package, manifest, inner)}

    def _aliased(self, name):
        """Whether the settings of a bundler or a test runner give the name of the package [name] to a file of the project."""
        given = re.compile(rf"(?:['\"]\^?{re.escape(name)}\$?['\"]|(?<![\w$.'\"-]){re.escape(name)})\s*(?::|,\s*replacement\s*:)\s*([^\n]*)")
        return any(_PLACE.search(each.group(1)) for path in self.configs for each in given.finditer(self.text(path) or ""))

    def _set_down(self, spec, folder):
        """What the imports of a package.json or the paths of a tsconfig.json around [folder] say that [spec] is; none without any."""
        for around, table in self.imports if spec.startswith("#") else ():
            said = _meant(table, spec) if _within(folder, around) else []
            if said:
                return {module for each in said for module in _sources(around, {}, each.removeprefix("./"))}
        for around, base, table in self.paths:
            said = _meant(table, spec) if _within(folder, around) else []
            if said:
                return {stem(os.path.normpath(os.path.join(base, each))) for each in said}
        return set()

    def outside(self, spec, caller):
        """Whether [spec] is a package from elsewhere in the file [caller]: one of Node, or one that a package.json around it names."""
        (name, inner), folder = _named(spec), os.path.dirname(caller)
        if name in self.packages or self.inside(spec, caller) is not None:
            return False
        if name.startswith("node:"):
            return True
        if name in _BUILTINS and (not inner or inner in _IN_BUILTINS):
            return self._is_nodes(name, folder)
        return any(name in names for around, names in self.takes if _within(folder, around))

    def _is_nodes(self, name, folder):
        """Whether [name], a module of Node, is that in a file in [folder]: nothing in the project may have it mean something else there."""
        if name not in self._given:
            self._given[name] = self._aliased(name) or any(_SEARCHES.search(self.text(path) or "") for path in self.configs)
        if self._given[name]:
            return False
        return not any("baseUrl" in str(said.get("compilerOptions")) for path, said in self.settings.items() if _within(folder, os.path.dirname(path)))

    def words_for(self, module):
        """The last words of the names that the project gives the module [module], a path without its suffix, besides its file's."""
        found = set()
        for name, each in self.packages.items():
            for folder, manifest in each:
                for path in ["", *(key[2:] for key in _exports(manifest) if key.startswith("./") and "*" not in key)]:
                    if _within(module, folder) and self._is(module, _sources(folder, manifest, path)):
                        found.add((path or name).rsplit("/", 1)[-1])
        for _, base, table in self.paths:
            found |= {name.rsplit("/", 1)[-1] for name, said in table.items() if "*" not in name and self._is(module, {stem(os.path.normpath(os.path.join(base, each))) for each in _strings(said)})}
        return found

    @staticmethod
    def _is(module, modules):
        return module in modules or os.path.basename(module) == "index" and os.path.dirname(module) in modules
