"""
Which files of a project import which: what files_project_map puts the files of a large project in order by.

One search gives the lines of all files that import something (LINES). Each is followed to the files it names, by the rules of
its language: a path from the folder of the file, a module below a source folder, a class of a package, a package of a go.mod.
What names something from outside the project, or nothing that can be told, counts for no file. A file is opened only for a list of
names that goes on below such a line; what a JavaScript project calls its own modules is known by andcode-files-packages.py.

andcode-files-mcp.py loads this file; it has no tools of its own.
"""

import json
import os
import re
import sys

# A line that names another file of the project, or what is in it; the last three are a path of Go's import block, the package
# of a file and what it declares outside of any class, by which a class or a function of Java, Kotlin and Scala is found.
LINES = (
    r"^\s*(?:import\b|from\s+\S+\s+import\b|export\b.*\bfrom\b|\}\s*from\b|(?:pub(?:\([^)]*\))?\s+)?(?:use|mod)\s|#\s*include\b"
    r"|(?:part|export)\s+['\"]|require(?:_relative|_once)?\b|.*\b(?:require|import)\()"
    r"|^\s+(?:[\w.]+\s+)?\"[\w.-]+(?:/[\w.-]+)+\"\s*(?://.*)?$|^package\s+[\w.`]+"
    r"|^(?:[a-z@][\w.]*(?:\([^)]*\))?\s+)*(?:class|interface|object|fun|val|var|typealias|trait|enum|record)\s+\S"
)
_SCRIPT = re.compile(r"(?:\bfrom|\brequire\(|\bimport(?:\(|\b))\s*[\"'`]([^\"'`]+)[\"'`]")
_SCRIPT_SUFFIX = re.compile(r"(?:\.d)?\.[cm]?[jt]sx?$")
_PY_FROM = re.compile(r"\s*from\s+(\.*)\s*([\w.]*)\s+import\b\s*\(?([^#)]*)")
_PY_IMPORT = re.compile(r"\s*import\s+([^#;]+)")
_JVM_IMPORT = re.compile(r"\s*import\s+(?:static\s+)?([\w$]+(?:\.[\w$]+)*)(?:\.\{([^}]*)\})?")
_JVM_NAMED = re.compile(  # of ``enum class Mode`` and ``fun interface Listener`` too, which begin like an enum and a function
    r"\b(?:enum\s+|fun\s+)?(?:class|interface)\s+(\w+)|\b(?:object|typealias|trait|enum|record)\s+(\w+)|\b(?:fun|val|var)\s+(?:<.*?>\s*)?(?:[\w<>?,* ]+\.)*(\w+)"
)
_QUOTED = re.compile(r"[\"'<]([^\"'>]+)[\"'>]")
_RUST_MOD = re.compile(r"\s*(?:pub(?:\([^)]*\))?\s+)?mod\s+(\w+)\s*;")
_RUST_USE = re.compile(r"\s*(?:pub(?:\([^)]*\))?\s+)?use\s+(.*)")
_PHP_USE = re.compile(r"\s*use\s+(?:function\s+|const\s+)?([\w\\{].*)")
# The files that say what a project calls its own modules: Go's, Rust's, Dart's and Ruby's.
MANIFESTS = re.compile(r"(?:go\.mod|Cargo\.toml|pubspec\.yaml|composer\.json|[\w.-]+\.gemspec)$")
_CALLED = {
    "go.mod": re.compile(r"^module\s+\"?([^\s\"]+)", re.MULTILINE),
    "Cargo.toml": re.compile(r"^\[package\][^\n]*(?:\n(?!\[)[^\n]*)*?\nname\s*=\s*[\"']([^\"']+)", re.MULTILINE),
    "pubspec.yaml": re.compile(r"^name:\s*[\"']?([\w-]+)", re.MULTILINE),
}
_RUST_LIB = re.compile(r"^\[lib\][^\n]*(?:\n(?!\[)[^\n]*)*?\nname\s*=\s*[\"']([^\"']+)", re.MULTILINE)
# What comes with the language, whatever file of the project has the name.
_PYTHONS_OWN = getattr(sys, "stdlib_module_names", frozenset())
_CS_OWN = {name + ".h" for name in ("assert complex ctype errno fenv float inttypes iso646 limits locale math setjmp signal stdalign stdarg stdatomic "
                                    "stdbool stddef stdint stdio stdlib stdnoreturn string tgmath threads time uchar unistd wchar wctype").split()}


def _nearest(names, folder):
    """Of the files [names] the one whose path has most in common with the [folder], in a list; [] for none."""
    def common(name):
        return len(os.path.commonprefix([name.split("/")[:-1], folder.split("/")]))

    return sorted(names, key=lambda name: (-common(name), name.count("/"), name))[:1]


def _first_words(names):
    """The names among [names], ``a as b, c``, as they are where they come from."""
    return [each.split()[0] for each in names.split(",") if each.strip()]


def _spread(text, dot):
    """The names in [text], a path with others in braces, each in full: ``a::{b, c::{d, e as f}}`` is a::b, a::c::d and a::c::e, where
    [dot] is what stands between two."""
    before, at, names = [""], "", []
    for word in re.findall(r"\bas\s+\w+|[\w*" + re.escape(dot) + r"]+|[{},]", text):
        if word == "{":
            before.append(before[-1] + at)
        elif word in ",}":
            names += [before[-1] + at] if at else []
            before = before[:-1] or [""] if word == "}" else before
        elif not word.startswith("as "):
            at += word
            continue
        else:
            continue
        at = ""
    return [name.strip(dot) for name in [*names, before[-1] + at if at else ""] if name.strip(dot)]


class Imports:
    """The files that import each other among the source files [names] of the project at [root], given by their paths below
    it. [languages] says what language a suffix is, [packages] is a Packages of andcode-files-packages.py or None, [manifests]
    has (path, text) of those files that MANIFESTS takes, and [read] gives the text of one of [names]."""

    def __init__(self, root, names, languages, packages=None, manifests=(), read=lambda name: None):
        self.root, self.names, self.languages, self.packages, self.read = root, set(names), languages, packages, read
        self.homes = {}  # "go.mod" -> [(what the project calls it, the folder it is in)], and so for the others
        self.spaces = {}  # a namespace of PHP, with the last "\\", -> the folders that composer.json gives it
        for path, text in manifests:
            self._manifest(path, text, _joined("", os.path.relpath(os.path.dirname(path), root)))
        self.modules = sorted(self.homes.get("go.mod", ()), key=lambda each: -len(each[0]))
        self.gems = {home for _, home in self.homes.get("gemspec", ())}
        self.exist, self.opened = {}, ("", "", 0)
        self.called, self.stems, self.folders, self.declared = {}, {}, {}, {}
        for name in names:
            folder, _, file = name.rpartition("/")
            language = languages.get(os.path.splitext(name)[1].lower())
            self.folders.setdefault(folder, []).append(name)
            if language in ("javascript", "typescript"):
                self.stems.setdefault(_SCRIPT_SUFFIX.sub("", name), []).append(name)
            # A module of Python by the last part of its name, any other file by its own.
            own = (folder.rpartition("/")[2] if file == "__init__.py" else file[:-3]) if language == "python" else file
            self.called.setdefault(own, []).append(name)

    def _manifest(self, path, text, folder):
        """Notes what the [text] of the file [path] that MANIFESTS takes, in the [folder], calls the project or a part of it."""
        kind = os.path.basename(path) if not path.endswith(".gemspec") else "gemspec"
        if kind == "composer.json":
            self._name_spaces(text, folder)
        called = _RUST_LIB.search(text) if kind == "Cargo.toml" else None
        called = called or _CALLED[kind].search(text) if kind in _CALLED else None
        if called or kind == "gemspec":
            self.homes.setdefault(kind, []).append((called.group(1) if called else "", folder))

    def _name_spaces(self, text, folder):
        """Notes the namespaces that the [text] of a composer.json in the [folder] says the places of."""
        try:
            said = json.loads(text)
            held = [(space, places) for part in ("autoload", "autoload-dev") for space, places in ((said.get(part) or {}).get("psr-4") or {}).items()]
        except (ValueError, AttributeError, RecursionError):  # none, or of another form
            return
        for space, places in held:
            for place in places if isinstance(places, list) else [places]:
                self.spaces.setdefault(space, []).append(_joined(folder, str(place)))

    def language(self, name):
        return self.languages.get(os.path.splitext(name)[1].lower())

    def importers(self, rows):
        """{file: the files that import it}, by the (file, line) [rows] that LINES found."""
        asked = {}  # (language, line, folder) -> the files that have that line, as many files have the same
        package = {}
        for name, line in rows:
            language = self.language(name)
            if name not in self.names:
                continue
            if language in ("java", "kotlin", "scala") and not line.lstrip().startswith("import"):
                self._declare(name, line, package)
                continue
            alike = language in ("java", "kotlin", "scala", "go")  # what is named there is so from every folder
            place = "" if alike else self._place(name, language)
            asked.setdefault((language, self._whole(name, line, language, place).strip(), place), set()).add(name)
        for name in package:
            self._declare(name, "class " + name.rpartition("/")[2].partition(".")[0], package)
        found = {}
        for (language, line, folder), names in asked.items():
            follow = getattr(self, "_" + _FOLLOWED.get(language, "nothing"))
            for target in set(follow(line, folder)):
                found.setdefault(target, set()).update(names - {target})
        return {name: by for name, by in found.items() if by}

    @staticmethod
    def _place(name, language):
        """Where the imports of the file [name] start from: its folder, or in Rust the one that has the modules inside of it."""
        folder, _, file = name.rpartition("/")
        return folder if language != "rust" or file in ("mod.rs", "lib.rs", "main.rs") else name[:-3]

    def _whole(self, name, line, language, folder):
        """The [line] of the file [name], in the [folder] that its imports start from, with those below it that belong to it."""
        if language in ("rust", "php"):
            line = self._until(name, line, ";") if re.match(r"[^;]*\buse\s[^;]*$", line) else line
            # In a module inside of the file, as tests are, ``super`` is that file.
            return re.sub(r"^(\s+use\s+)super\b", r"\1self", line)
        started = _PY_FROM.match(line) if language == "python" and re.search(r"\bimport\s*\([^)]*$", line) else None
        if started is not None:
            last = started.group(2).rpartition(".")[2]
            # What a package has is a module of its own or not; what a module has says nothing more.
            if not last or any(each.rpartition("/")[2] == last for each in self.folders):
                return self._until(name, line, ")")
        return line

    def _until(self, name, line, end):
        """The [line] of the file [name] and what follows up to the next [end]. The lines of a file come in their order."""
        text, at = self.opened[1:] if self.opened[0] == name else (self.read(name) or "", 0)
        start = text.find(line.strip(), at)
        stop, comment = text.find(end, start), "#" if end == ")" else "//"
        while stop >= 0 and comment in text[text.rfind("\n", 0, stop) + 1 : stop]:  # one in a comment is no end
            after = text.find("\n", stop)
            stop = text.find(end, after) if after >= 0 else -1
        if start < 0 or stop < 0:
            return line
        self.opened = name, text, stop
        more = text[start:stop].partition("\n")[2]
        return line.partition(comment)[0] + " " + re.sub(r"(?:#|//)[^\n]*|\s+", " ", more) + end

    def _there(self, path):
        """Whether the project has a file at [path], one of [names] or beside the folder that those are in."""
        if path not in self.exist:
            self.exist[path] = path in self.names or os.path.exists(os.path.join(self.root, path))
        return self.exist[path]

    def _nothing(self, _line, _folder):
        return []

    def _declare(self, name, line, package):
        """Notes what [line] of the file [name] says of the package it is in or of what it declares there."""
        if line.startswith("package"):
            package.setdefault(name, re.sub(r"[`;\s]", "", line[7:]))
            return
        named = None if re.match(r"(?:[^\w\s]?\w+\s+)*?private\s", line) else _JVM_NAMED.search(line)
        if named is not None:
            self.declared.setdefault(f"{package.get(name, '')}.{named.group(named.lastindex)}", {})[name] = True

    def _jvm(self, line, _folder):
        """``import a.b.C.d``: what declares the longest start of it, a class or something outside of one."""
        found = _JVM_IMPORT.match(line.replace("`", ""))
        if found is None:
            return []
        whole, targets = found.group(1).strip("."), []
        for each in [whole] if found.group(2) is None else [f"{whole}.{part.split('=>')[0].strip()}" for part in found.group(2).split(",")]:
            parts = each.split(".")
            targets += next((held for held in (self.declared.get(".".join(parts[:size])) for size in range(len(parts), 1, -1)) if held), ())
        return targets

    def _script(self, line, folder):
        targets = []
        for spec in _SCRIPT.findall(line):
            if spec.startswith("."):
                targets += self._script_file(_joined(folder, spec))
                continue
            inside = self.packages.inside(spec, os.path.join(self.root, folder, "x.ts")) if self.packages is not None else None
            for stem in sorted(inside or ()):
                targets += self._script_file(os.path.relpath(stem, self.root).replace(os.sep, "/"))
        return targets

    def _script_file(self, path):
        """The file that a module at [path] is: that file, one with a suffix more or another one, or the index of that folder."""
        if path in self.names:
            return [path]
        held = self.stems.get(path) or self.stems.get(_SCRIPT_SUFFIX.sub("", path)) or self.stems.get(f"{path}/index" if path else "index") or ()
        return sorted(held, key=lambda name: name.endswith(".d.ts"))[:1]

    def _python(self, line, folder):
        found = _PY_FROM.match(line)
        if found is None:
            named = _PY_IMPORT.match(line)
            return [name for each in _first_words(named.group(1)) for name in self._module(each, folder)] if named else []
        dots, module, names = found.groups()
        start = folder
        for _ in dots[1:]:
            start = start.rpartition("/")[0]

        def files(inner):
            return self._module_at(_joined(start, inner.replace(".", "/"))) if dots else self._module(inner, folder)

        below = [files(f"{module}.{each}".lstrip(".")) for each in _first_words(names)]
        # What is no module below it is something of the module itself.
        return [name for each in below for name in each] + ([] if below and all(below) else files(module))

    def _module_at(self, path):
        return [name for name in (f"{path}/__init__.py".lstrip("/"), f"{path}.py") if name in self.names][:1]

    def _module(self, module, folder):
        """The file of a [module] of Python named in full, from a file in [folder]: below a folder that is no package itself."""
        parts = module.split(".")
        found = []
        for name in self.called.get(parts[-1], ()) if module else ():
            path = re.sub(r"(?:/__init__)?\.py$", "", name)
            above = path[: -len("/".join(parts))]
            if not name.endswith(".py") or path != above + "/".join(parts) or above and (above[-1] != "/" or self._there(above + "__init__.py")):
                continue
            if parts[0] not in _PYTHONS_OWN or above[:-1] in ("", "src", "lib", folder):
                found.append(name)
        return _nearest(found, folder)

    def _go(self, line, _folder):
        """The files of the package that a path names, in a module of the project."""
        targets = []
        for path in re.findall(r"\"([^\"]+)\"", line):
            home = next((each for each in self.modules if path == each[0] or path.startswith(each[0] + "/")), None)
            if home is not None:
                held = self.folders.get(_joined(home[1], path[len(home[0]) + 1 :]), ())
                targets += [name for name in held if name.endswith(".go") and not name.endswith("_test.go")]
        return targets

    def _rust(self, line, folder):
        beside = _RUST_MOD.match(line)
        if beside is not None:
            return self._rust_file(folder, [beside.group(1)])
        used = _RUST_USE.match(line)
        return [name for path in _spread(used.group(1).partition(";")[0], "::") for name in self._rust_path(path.split("::"), folder)] if used else []

    def _rust_path(self, parts, folder):
        """The file of what ``crate::a::b::C``, ``super::a`` or ``another_crate::a`` names, seen from the module with that [folder]."""
        if parts[0] in ("self", "super"):
            up = next((at for at, part in enumerate(parts) if part not in ("self", "super")), len(parts))
            for _ in range(parts[:up].count("super")):
                folder = folder.rpartition("/")[0]
            return self._rust_file(folder, parts[up:])
        if parts[0] == "crate":
            while folder and not any(self._there(f"{folder}/{top}") for top in ("lib.rs", "main.rs")):
                folder = folder.rpartition("/")[0]
            return self._rust_file(folder, parts[1:])
        crates = [_joined(home, "src/lib.rs") for name, home in self.homes.get("Cargo.toml", ()) if name.replace("-", "_") == parts[0]]
        return [found for name in _nearest(crates, folder) for found in self._rust_file(name.rpartition("/")[0], parts[1:])]

    def _rust_file(self, folder, parts):
        """The file of the innermost module of [parts], below [folder]; that of the module there where [parts] name something in it."""
        for size in range(len(parts), 0, -1):
            path = _joined(folder, "/".join(parts[:size]))
            for name in (f"{path}.rs", f"{path}/mod.rs"):
                if name in self.names:
                    return [name]
        return [name for name in (*(_joined(folder, top) for top in ("lib.rs", "main.rs", "mod.rs")), f"{folder}.rs") if name in self.names][:1]

    def _php(self, line, folder):
        used = _PHP_USE.match(line) if "\\" in line else None
        if used is None:
            return self._path(line, folder)
        named = [name.split("\\") for name in _spread(used.group(1).partition(";")[0], "\\")]
        return [name for parts in named if len(parts) > 1 for name in self._of_a_space(parts, folder)]

    def _of_a_space(self, parts, folder):
        """The file of the class of PHP called by all of [parts]: where composer.json puts the longest start of that which has it, or
        by its end where that puts none of them anywhere."""
        known = False
        for size in range(len(parts) - 1, 0, -1):
            places, inner = self.spaces.get("\\".join(parts[:size]) + "\\", ()), "/".join(parts[size:]) + ".php"
            known = known or bool(places)
            found = _nearest([path for path in (_joined(place, inner) for place in places) if path in self.names], folder)
            if found:
                return found
        return [] if known else self._ending("/".join(parts[-2:]) + ".php", folder)

    def _ruby(self, line, folder):
        """What ``require`` names, below one of the folders that Ruby is told to look in, or ``require_relative``, beside the file."""
        found = _QUOTED.search(line)
        if found is None:
            return []
        path = found.group(1) if found.group(1).endswith(".rb") else found.group(1) + ".rb"
        if path.startswith(".") or re.match(r"\s*require_relative\b", line):
            return [name for name in dict.fromkeys((_joined(folder, path), _joined("", path))) if name in self.names][:1]
        return self._below_a_load_folder(path, folder)

    def _below_a_load_folder(self, path, folder):
        """The file at [path] in the lib, test or spec of the innermost folder around [folder] that has it there, or else of a gem."""
        places = []
        for name in self.called.get(path.rpartition("/")[2], ()):
            home, _, top = name[: -len(path) - 1].rpartition("/")
            around = f"{folder}/".startswith(f"{home}/") or not home
            if name.endswith("/" + path) and top in ("lib", "test", "spec") and (around or home in self.gems):
                places.append((not around, -len(home), top, name))
        return [min(places)[3]] if places else []

    def _dart(self, line, folder):
        found = _QUOTED.search(line)
        if found is None or not found.group(1).startswith("package:"):
            beside = _joined(folder, found.group(1)) if found else ""
            return [beside] if beside in self.names else []
        package, _, inner = found.group(1)[8:].partition("/")
        return [path for name, home in self.homes.get("pubspec.yaml", ()) if name == package for path in [_joined(home, f"lib/{inner}")] if path in self.names]

    def _path(self, line, folder):
        """What a path in quotes names, in C, C++ and PHP: from the folder of the file, or below one of those searched."""
        found = _QUOTED.search(line)
        if found is None:
            return []
        path = found.group(1)
        beside = _joined(folder, path.lstrip("/"))
        if beside in self.names and "<" not in line:
            return [beside]
        return [] if path in _CS_OWN else self._ending(re.sub(r"^(?:\.\.?/)+", "", path), folder)

    def _ending(self, path, folder):
        return _nearest([name for name in self.called.get(path.rpartition("/")[2], ()) if name == path or name.endswith("/" + path)], folder)


_FOLLOWED = {
    "java": "jvm", "kotlin": "jvm", "scala": "jvm", "javascript": "script", "typescript": "script", "python": "python", "go": "go",
    "rust": "rust", "c": "path", "cpp": "path", "ruby": "ruby", "php": "php", "dart": "dart",
}


def _joined(folder, path):
    """The [path], as a file in [folder] writes it, below the project's root."""
    whole = os.path.normpath(os.path.join(folder, path)).replace(os.sep, "/")
    return "" if whole == "." else whole
