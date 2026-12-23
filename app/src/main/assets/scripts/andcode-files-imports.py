"""
Which files of a project import which: what files_project_map puts the files of a large project in order by.

One search gives the lines of all files that import something (LINES). Each is followed to the files it names, by the rules of
its language: a path from the folder of the file, a module below a source folder, a class of a package, a package of a go.mod.
What names something from outside the project, or nothing that can be told, counts for no file. No file is opened for it; what a
JavaScript project calls its own modules is known by andcode-files-packages.py.

andcode-files-mcp.py loads this file; it has no tools of its own.
"""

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
_JVM_IMPORT = re.compile(r"\s*import\s+(?:static\s+)?([\w.$]+)(?:\.\{([^}]*)\})?")
_JVM_NAMED = re.compile(r"\b(?:class|interface|object|typealias|trait|enum|record)\s+(\w+)|\b(?:fun|val|var)\s+(?:<.*?>\s*)?(?:[\w<>?,* ]+\.)?(\w+)")
_QUOTED = re.compile(r"[\"'<]([^\"'>]+)[\"'>]")
_RUST_MOD = re.compile(r"\s*(?:pub(?:\([^)]*\))?\s+)?mod\s+(\w+)\s*;")
_RUST_USE = re.compile(r"\s*(?:pub(?:\([^)]*\))?\s+)?use\s+(?:::)?([\w:]+)(?:\{(.*)\})?")
_PHP_USE = re.compile(r"\s*use\s+(?:function\s+|const\s+)?\\?([\w\\]+)")
# What comes with the language, whatever file of the project has the name.
_PYTHONS_OWN = getattr(sys, "stdlib_module_names", frozenset())
_CS_OWN = {name + ".h" for name in ("assert complex ctype errno fenv float inttypes iso646 limits locale math setjmp signal stdalign stdarg stdatomic "
                                    "stdbool stddef stdint stdio stdlib stdnoreturn string tgmath threads time uchar unistd wchar wctype").split()}


def _nearest(names, folder):
    """Of the files [names] the one whose path has most in common with the [folder], in a list; [] for none."""
    def common(name):
        return len(os.path.commonprefix([name.split("/")[:-1], folder.split("/")]))

    return sorted(names, key=lambda name: (-common(name), name.count("/"), name))[:1]


class Imports:
    """The files that import each other among the source files [names] of the project at [root], given by their paths below
    it. [languages] says what language a suffix is, [packages] is a Packages of andcode-files-packages.py or None, and
    [modules] has each go.mod: (the module's name, the folder it is in)."""

    def __init__(self, root, names, languages, packages=None, modules=()):
        self.root, self.names, self.languages, self.packages = root, set(names), languages, packages
        self.modules = sorted(modules, key=lambda each: -len(each[0]))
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
            asked.setdefault((language, line.strip(), "" if alike else self._place(name, language)), set()).add(name)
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

    def _nothing(self, _line, _folder):
        return []

    def _declare(self, name, line, package):
        """Notes what [line] of the file [name] says of the package it is in or of what it declares there."""
        if line.startswith("package"):
            package.setdefault(name, re.sub(r"[`;\s]", "", line[7:]))
            return
        named = None if re.match(r"(?:\W?\w+\s+)*?private\s", line) else _JVM_NAMED.search(line)
        if named is not None:
            self.declared.setdefault(f"{package.get(name, '')}.{named.group(1) or named.group(2)}", {})[name] = True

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
        held = self.stems.get(path) or self.stems.get(_SCRIPT_SUFFIX.sub("", path)) or self.stems.get(f"{path}/index".lstrip("./")) or ()
        return sorted(held, key=lambda name: name.endswith(".d.ts"))[:1]

    def _python(self, line, folder):
        found, targets = _PY_FROM.match(line), []
        if found is None:
            named = _PY_IMPORT.match(line)
            return [name for each in named.group(1).split(",") for name in self._module(each.split()[0] if each.split() else "", folder)] if named else []
        dots, module, names = found.groups()
        start = folder
        for _ in dots[1:]:
            start = start.rpartition("/")[0]
        whole = False  # something of the module itself, not a module below it
        for each in names.split(",") if names.strip() else [""]:
            inner = ".".join(part for part in (module, each.split()[0] if each.split() else "") if part)
            below = [] if not each.strip() else self._module_at(_joined(start, inner.replace(".", "/"))) if dots else self._module(inner, folder)
            targets += below
            whole |= not below
        if whole:
            targets += self._module_at(_joined(start, module.replace(".", "/"))) if dots else self._module(module, folder)
        return targets

    def _module_at(self, path):
        return [name for name in (f"{path}/__init__.py".lstrip("/"), f"{path}.py") if name in self.names][:1]

    def _module(self, module, folder):
        """The file of a [module] of Python named in full, from a file in [folder]: below a folder that is no package itself."""
        parts = module.split(".")
        found = []
        for name in self.called.get(parts[-1], ()) if module else ():
            path = re.sub(r"(?:/__init__)?\.py$", "", name)
            above = path[: -len("/".join(parts))]
            if not name.endswith(".py") or path != above + "/".join(parts) or above and (above[-1] != "/" or above + "__init__.py" in self.names):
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
                folder = os.path.relpath(os.path.join(home[1], path[len(home[0]) + 1 :]), self.root).replace(os.sep, "/")
                held = self.folders.get("" if folder == "." else folder, ())
                targets += [name for name in held if name.endswith(".go") and not name.endswith("_test.go")]
        return targets

    def _rust(self, line, folder):
        beside = _RUST_MOD.match(line)
        if beside is not None:
            return self._rust_file(folder, [beside.group(1)])
        used = _RUST_USE.match(line)
        if used is None:
            return []
        targets, start = [], used.group(1).strip(":").split("::")
        for inner in re.findall(r"[\w:]+", re.sub(r"\{[^{}]*\}", "", used.group(2))) if used.group(2) else [""]:
            parts = [part for part in [*start, *inner.split("::")] if part]
            targets += self._rust_path(parts, folder)
        return targets

    def _rust_path(self, parts, folder):
        """The file of what ``crate::a::b::C``, ``super::a`` or ``another_crate::a`` names, seen from the module with that [folder]."""
        if parts[0] in ("self", "super"):
            up = parts.count("super")
            for _ in range(up):
                folder = folder.rpartition("/")[0]
            return self._rust_file(folder, parts[parts.count("self") + up :])
        if parts[0] == "crate":
            while folder and not {f"{folder}/lib.rs", f"{folder}/main.rs"} & self.names:
                folder = folder.rpartition("/")[0]
            return self._rust_file(folder, parts[1:])
        roots = [name for name in self.called.get("lib.rs", ()) if name.split("/")[-3:-2] and name.split("/")[-3].replace("-", "_") == parts[0]]
        return [found for name in roots for found in self._rust_file(name.rpartition("/")[0], parts[1:]) or [name]]

    def _rust_file(self, folder, parts):
        """The file of the innermost module of [parts], below [folder]."""
        for size in range(len(parts), 0, -1):
            path = _joined(folder, "/".join(parts[:size]))
            for name in (f"{path}.rs", f"{path}/mod.rs"):
                if name in self.names:
                    return [name]
        return []

    def _path(self, line, folder):
        """What a path in quotes names, in C, C++, Ruby, PHP and Dart: from the folder of the file, or below one of those searched."""
        used = _PHP_USE.match(line) if "\\" in line else None
        if used is not None:
            parts = used.group(1).split("\\")
            return self._ending("/".join(parts[-2:]) + ".php", folder) if len(parts) > 1 else []
        found = _QUOTED.search(line)
        if found is None:
            return []
        path = found.group(1)
        path = path if os.path.splitext(path)[1] else path + ".rb"
        beside = _joined(folder, path.lstrip("/"))
        if beside in self.names and "<" not in line and not (path.endswith(".rb") and re.match(r"\s*require\s", line)):
            return [beside]
        if path in _CS_OWN:
            return []
        if path.startswith("package:"):
            package, _, inner = path[8:].partition("/")
            return [name for name in self.called.get(path.rpartition("/")[2], ()) if name == f"lib/{inner}" or f"/{name}".endswith(f"/{package}/lib/{inner}")]
        return self._ending(re.sub(r"^(?:\.\.?/)+", "", path), folder)

    def _ending(self, path, folder):
        return _nearest([name for name in self.called.get(path.rpartition("/")[2], ()) if name == path or name.endswith("/" + path)], folder)


_FOLLOWED = {
    "java": "jvm", "kotlin": "jvm", "scala": "jvm", "javascript": "script", "typescript": "script", "python": "python", "go": "go",
    "rust": "rust", "c": "path", "cpp": "path", "ruby": "path", "php": "path", "dart": "path",
}


def _joined(folder, path):
    """The [path], as a file in [folder] writes it, below the project's root."""
    whole = os.path.normpath(os.path.join(folder, path)).replace(os.sep, "/")
    return "" if whole == "." else whole


def go_modules(manifests):
    """[(the module's name, the folder), ...] of the go.mod files [manifests]: (path, text) of each."""
    named = [(re.search(r"^module\s+\"?([^\s\"]+)", text, re.MULTILINE), os.path.dirname(path)) for path, text in manifests]
    return [(found.group(1), folder) for found, folder in named if found is not None]
