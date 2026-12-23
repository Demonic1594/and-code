"""
Which classes of a project the header of a class names, whatever it calls them there: ``class Request(lib.Request)``,
``from lib import Request as Base``, a name that a package's ``__init__`` or an index file passes on, ``typealias Base =
a.Builder``, ``implements a.Builder<One>`` in a class that is called Builder itself.

The names of a header are followed to where each is declared, as a type checker does it (what a file binds a name to, then
what the module that this is from binds it to), with one difference: nothing is run and no library is read. So there are three
answers for a name: the classes of the project it is, with how sure that is; that it is from elsewhere; or that it is the
project's and not seen to be a class, which is for whoever asks to pass on as a question.

andcode-files-mcp.py loads this file; it has no tools of its own.
"""

import builtins
import os
import re

EXACT, LIKELY, UNSURE = 3, 2, 1
MAX_STEPS = 8  # names that stand for another, one after another, are followed no further
MAX_HEAD = 12_000  # characters of a class's header, as the call graph reads it
MAX_CALLED = 40  # other names that a class goes by in the project

_DOTTED = r"[\w$]+(?:\s*\.\s*[\w$]+)*"
_JVM_NAME = re.compile(r"(?<![\w$.])(?:[\w$]+\s*\.\s*)*[_$]*[A-Z][\w$]*")
_JVM_END = re.compile(r"\b(?:permits|where)\b")
_JS_STANDS = re.compile(r"\b(?:extends|implements)\b")
_BRACKETS = re.compile(r"<[^<>]*>")
_JS_ITEM = re.compile(r"(?:type\s+)?([\w$]+)(?:\s+as\s+([\w$]+))?$")
_JS_GIVES = re.compile(r"\bexport\s+(?:type\s+)?(?:\{([^{}]*)\}|\*\s*(?:as\s+([\w$]+)\s*)?)(?:\s*from\s*['\"]([^'\"\n]+)['\"])?")
_JS_DEFAULT = re.compile(rf"\bexport\s+default\s+(?:abstract\s+)?(?:class|interface)\s+([\w$]+)|(?:\bexport\s+default|\bmodule\.exports\s*=|\bexport\s*=)\s*({_DOTTED})\s*(?:;|$)", re.MULTILINE)
_KNOWN_ROOTS = {"Any", "Object", "object"}


def _parts(text, pairs="()[]{}"):
    """[text] cut at the commas that stand in no brackets of [pairs]."""
    found, depth, start = [], 0, 0
    for at, sign in enumerate(text):
        where = pairs.find(sign)
        if where >= 0:
            depth += 1 - 2 * (where % 2)
        elif sign == "," and not depth:
            found.append(text[start:at])
            start = at + 1
    return [part.strip() for part in [*found, text[start:]]]


def _words(name):
    return tuple(re.split(r"\s*\.\s*", name.strip()))


def _closing(text, pair):
    """Where the bracket that [text] starts with ends; its length where it does not."""
    depth = 0
    for at, sign in enumerate(text):
        depth += (sign == pair[0]) - (sign == pair[1])
        if not depth:
            return at
    return len(text)


def _python_names(header):
    """[(the words of a name, whether it is a base itself)] of what follows the name of a Python class: ``(Base[T], mix(A))``."""
    header = header.strip()
    if header.startswith("["):  # ``class Box[T](Base):``
        header = header[_closing(header, "[]") + 1 :].strip()
    if not header.startswith("("):
        return []
    found = []
    for part in _parts(header[1 : _closing(header, "()")]):
        if not part or part[0] == "*" or re.match(r"\w+\s*=(?!=)", part):
            continue
        plain = re.fullmatch(rf"({_DOTTED})\s*(?:\[.*\])?", part, re.DOTALL)
        found += [(_words(plain.group(1)), True)] if plain else [(_words(name), False) for name in re.findall(_DOTTED, part)]
    return found


def _js_names(header):
    """The same for a class or an interface of JavaScript: ``extends mix(Base) implements Shape<T>, Named``."""
    bare = header
    while _BRACKETS.search(bare):
        bare = _BRACKETS.sub(" ", bare)
    found = []
    for piece in _JS_STANDS.split(bare)[1:]:
        for part in filter(None, _parts(piece)):
            plain = re.fullmatch(_DOTTED, part)
            found += [(_words(part), True)] if plain else [(_words(name), False) for name in re.findall(_DOTTED, part)]
    return found


class Bases:
    """The classes that stand on each other in the project at [root], by the models of the call graph [graph]; [model_of] gives a file's."""

    def __init__(self, graph, files, root, model_of):
        self.graph, self.files, self.root, self.model_of = graph, files, root, model_of
        self._of, self._classes, self._texts, self._modules, self._js, self._scripts = {}, {}, {}, {}, None, None

    # -- what is read of a file

    def _text(self, path):
        """The text of the file [path] without its comments, where the language has such as C has."""
        if path not in self._texts:
            text = self.files._read_text(path) or ""  # skipcq: PYL-W0212
            lang = self.graph._language(path)  # skipcq: PYL-W0212
            self._texts[path] = self.graph.without_comments(text, lang) if lang in self.graph.C_LIKE else text
        return self._texts[path]

    def _node(self, path, symbol):
        return self.graph.Node(path, symbol, self.graph._language(path))  # skipcq: PYL-W0212

    def _is_class(self, symbol):
        return symbol["k"] in self.graph.CLASS_KINDS

    def _in_file(self, path, label, but=None):
        """The class of the file [path] whose name, with the classes around it, is [label], as a list; not the one of the key [but]."""
        found = [self._node(path, each) for each in self.model_of(path).get("syms", ()) if self._is_class(each) and self.graph._label(each) == label]  # skipcq: PYL-W0212
        return [each for each in found if each.key != but][:1]

    def classes(self, name, family):
        """Every class of the project called [name] in the languages of [family]."""
        if name not in self._classes:
            hits = self.graph.grep_names(self.root, [name])
            self._classes[name] = [self._node(path, symbol) for path, symbol in self.graph.definitions_in(hits, [name])[name] if self._is_class(symbol)]
        return [each for each in self._classes[name] if self.graph._family(each.lang) == family]  # skipcq: PYL-W0212

    def names(self, node):
        """[(the words of a name, whether it is a base itself)] of the header of the class [node]."""
        lines = self.files.text_lines(self.files._read_text(node.path) or "")  # skipcq: PYL-W0212
        text = "\n".join(lines[node.line - 1 : node.line + 200])
        family = self.graph._family(node.lang)  # skipcq: PYL-W0212
        for size in (1_500, MAX_HEAD + 500):
            masked = self.graph._scan(text[:size], node.lang)[2].replace("\r", "\n")  # skipcq: PYL-W0212
            for name, header, bare in self.graph.class_headers(masked, node.lang):
                if name != node.name or len(header) + 200 > size and len(text) > size:
                    continue
                if family == "python":
                    return _python_names(header)
                if family == "js":
                    return _js_names(header)
                return [(_words(each), True) for each in _JVM_NAME.findall(_JVM_END.split(bare)[0])]
        return []

    # -- upwards

    def of(self, node):
        """What the class [node] stands on: ({key: (class, how sure)}, the names that are the project's and not seen to be a
        class, the names of what is from elsewhere)."""
        if node.key not in self._of:
            self._of[node.key] = {}, set(), set()
            found, unseen, elsewhere = {}, set(), set()
            for words, itself in self.names(node):
                meant, ours = self.meant(node, words)
                for each, sure in meant:
                    if each.key != node.key:
                        found[each.key] = each, max(sure if itself else UNSURE, found.get(each.key, (None, 0))[1])
                if not meant and itself:
                    (unseen if ours else elsewhere).add(".".join(words) if words[-1] == node.name else words[-1])
            self._of[node.key] = found, unseen, elsewhere - _KNOWN_ROOTS
        return self._of[node.key]

    def meant(self, node, words, steps=0):
        """([(class, how sure)] that [words] are in the header of the class [node], whether they are the project's)."""
        family = self.graph._family(node.lang)  # skipcq: PYL-W0212
        said = self._jvm(node, words, steps) if family == "jvm" else self._bound(node.path, words, node, steps) if family in ("python", "js") else ([], False)
        return said

    # -- Kotlin, Java, Scala

    def _package(self, path):
        return self.model_of(path).get("pkg", "")

    def _whole(self, full, but=None):
        """The classes whose name, with the package and the classes around it, is [full]."""
        return [each for each in self.classes(full.rpartition(".")[2], "jvm") if each.key != but and f"{self._package(each.path)}.{each.label}".lstrip(".") == full]

    def _jvm(self, node, words, steps):
        brings, written = self.model_of(node.path).get("imp", []), ".".join(words)
        brought = [fq for fq, alias, wildcard in brings if not wildcard and (alias or fq.rpartition(".")[2]) == words[0]]
        if brought:
            found = [each for fq in brought for each in self._whole(".".join([fq, *words[1:]]), node.key)]
            return self._through(found or [each for fq in brought for each in self._inherited(fq, words[1:], node)], EXACT if found else UNSURE, steps), False
        around = node.scope.split(".") if node.scope else []
        package = self._package(node.path)
        for size in range(len(around), -1, -1):
            label = ".".join([*around[:size], written])
            found = self._in_file(node.path, label, node.key) or self._whole(f"{package}.{label}".lstrip("."), node.key)
            if found:
                return self._through(found, EXACT, steps), False
        found = [each for fq, _, wildcard in brings if wildcard for each in self._whole(f"{fq}.{written}", node.key)]
        if found:
            return self._through(found, LIKELY, steps), False
        if len(words) > 1:
            found = self._whole(written, node.key)
            return self._through(found or self._inherited(f"{package}.{words[0]}".lstrip("."), words[1:], node), EXACT if found else UNSURE, steps), False
        named = [each for each in self.classes(words[0], "jvm") if each.key != node.key]
        near = [each for each in named if each.path == node.path]
        return self._through(near or named, LIKELY if near else UNSURE, steps), False

    def _inherited(self, full, rest, node):
        """The classes that [rest] may be of the class [full], where that has them from what it stands on: ``Sub.Builder``."""
        if not rest or not self._whole(full):
            return []
        return [each for each in self.classes(rest[-1], "jvm") if each.scope and each.key != node.key]

    def _through(self, found, sure, steps):
        """[(class, how sure)] of [found], with what an alias among them stands for in its place: ``typealias Base = a.Builder``."""
        said = []
        for each in found:
            meant = [(each, EXACT)]
            if each.kind in ("typealias", "type") and steps < MAX_STEPS:
                line = "\n".join(self._text(each.path).split("\n")[each.line - 1 : each.line + 2])
                given = re.search(rf"\b(?:typealias|type)\s+{re.escape(each.name)}\s*(?:<[^=]*>)?\s*=\s*({_DOTTED})\s*(?:<[^\n]*>)?\s*(?:[;\n]|$)", line)
                meant = (self.meant(each, _words(given.group(1)), steps + 1)[0] if given else []) or meant
            said += [(one, min(sure, level)) for one, level in meant]
        return said

    # -- Python and JavaScript: what a file binds a name to

    def _bound(self, path, words, node, steps):
        """([(class, how sure)], whether they are the project's) of [words] in the file [path]; [node] is the class whose header has
        them, where it is that of this file."""
        if steps > MAX_STEPS:
            return [], True
        python = self.graph._family(self.graph._language(path)) == "python"  # skipcq: PYL-W0212
        around = node.scope.split(".") if node is not None and node.scope else []
        but = node.key if node is not None else None
        ways = [([(each, EXACT)], True) for size in range(len(around), -1, -1) for each in self._in_file(path, ".".join([*around[:size], *words]), but)][:1]
        ways = [(self._through([each for each, _ in found], EXACT, steps), ours) for found, ours in ways]
        for module, what in self._brings(path, words[0], python):
            ways.append(self._from(path, module, [*filter(None, [what]), *words[1:]], steps + 1))
        given = self._given(path, words[0], python)
        ways += [self._bound(path, (*each, *words[1:]), node, steps + 1) for each in given if each != words[:1]]
        if not ways and python:
            ways = self._by_a_star(path, words, steps)
        if not ways:
            return [], self._is_a_value(path, words[0], python)
        return self._either(ways)

    @staticmethod
    def _either(ways):
        """What one of [ways] says, or all where a name is bound in more than one: each is then one that it may be."""
        found = {}
        for each, sure in (one for way, _ in ways for one in way):
            found[each.key] = each, max(sure, found.get(each.key, (None, 0))[1])
        apart = len(found) > 1 or not all(way for way, _ in ways)
        return [(each, UNSURE if apart else sure) for each, sure in found.values()], any(ours for _, ours in ways)

    def _brings(self, path, name, python):
        """[(module, what it is there)] of the imports of the file [path] that bind [name]."""
        model = self.model_of(path)
        entry = model.get("py" if python else "js", {}).get(name)
        if entry is None:
            return []
        if not python or len(re.findall(rf"^(?=[^\n]*\bimport\b|[^\n=(]*,|\s*[\w.]+\s+as\b)[^\n]*\b{re.escape(name)}\b", self._text(path), re.MULTILINE)) < 2:
            return [tuple(entry)]
        masked = self.graph._scan(self._text(path), "python")[2]  # skipcq: PYL-W0212
        return list(dict.fromkeys(tuple(each) for called, each in self.graph.python_brings(masked) if called == name)) or [tuple(entry)]

    def _given(self, path, name, python):
        """The words of each name that the file [path] gives [name] as another for: ``Base = lib.Request``, ``const Base = Request;``."""
        before = "" if python else r"(?:export\s+)?(?:const|let|var)\s+"
        found = re.findall(rf"^[ \t]*{before}{re.escape(name)}[ \t]*(?::[^=\n]+)?=[ \t]*({_DOTTED})[ \t]*(?:;|#[^\n]*)?[ \t]*$", self._text(path), re.MULTILINE)
        return [each for each in dict.fromkeys(map(_words, found)) if each[-1] not in ("None", "null", "undefined")]

    def _is_a_value(self, path, name, python):
        """Whether [name], which no import and no class of the file [path] binds, is a value there and not a name of the language."""
        if python:
            return not hasattr(builtins, name)
        return re.search(rf"[(,]\s*{re.escape(name)}\s*[:,)=]|\b(?:const|let|var)\s+{re.escape(name)}\b", self._text(path)) is not None

    def _by_a_star(self, path, words, steps):
        """The ways that the modules which the Python file [path] imports all of bind [words]."""
        ways = [self._from(path, module, list(words), steps + 1) for module in self.model_of(path).get("star", [])]
        seen = [way for way in ways if way[0]]
        return seen or ([([], True)] if any(ours for _, ours in ways) and not hasattr(builtins, words[0]) else [])

    def _from(self, path, module, names, steps):
        """What [names] are in [module], as the file [path] imports it: the first of them may still be modules in it."""
        if self.graph._family(self.graph._language(path)) == "js":  # skipcq: PYL-W0212
            return self._from_js(path, module, names, steps)
        for size in range(len(names) - 1, -1, -1):
            whole = module + "".join(("" if at == 0 and module.endswith(".") else ".") + name for at, name in enumerate(names[:size]))
            files = self._files_of(whole, path)
            if files:
                return self._either([self._bound(each, tuple(names[size:]), None, steps) for each in files])
        return [], module.startswith(".")

    def _files_of(self, module, path):
        """The files of the project that [module] is to the Python file [path], those beside it first; more than one may be called so."""
        key = module, os.path.dirname(path)
        if key not in self._modules:
            if self._scripts is None:
                self._scripts = [(str(each), self.graph._parts_without_suffix(str(each), self.root)) for each in self.files.list_files(self.root) if str(each).endswith((".py", ".pyi"))]  # skipcq: PYL-W0212
            found = [each for each, parts in self._scripts if self.graph._py_module_matches(module, path, parts, self.root)]  # skipcq: PYL-W0212
            self._modules[key] = [each for each in found if not (each.endswith(".pyi") and each[:-1] in found)]
        return self._modules[key]

    # -- what a module of JavaScript gives others

    def _from_js(self, path, spec, names, steps):
        files = self._js_files(spec, path)
        if not files:
            return [], spec.startswith(".")
        if names[:1] == ["*"]:
            names = names[1:]
        return self._either([self._js_gives(each, names, steps) for each in files]) if names else ([], True)

    def _js_files(self, spec, path):
        """The files of the project that [spec] is to the file [path]."""
        key = spec, os.path.dirname(path)
        if key in self._modules:
            return self._modules[key]
        if self._js is None:
            self._js = {}
            for each in map(str, self.files.list_files(self.root)):
                if self.graph._family(self.graph._language(each)) == "js":  # skipcq: PYL-W0212
                    stem = re.sub(r"(?:\.d)?\.[cm]?[jt]sx?$", "", each)
                    self._js.setdefault(stem, []).append(each)
                    if os.path.basename(stem) == "index":
                        self._js.setdefault(os.path.dirname(stem), []).append(each)
        packages = self.graph._js_packages(self.root)  # skipcq: PYL-W0212
        inside = packages.inside(spec, path) if packages is not None else None
        if spec.startswith("."):
            found = self._js.get(re.sub(r"(?:\.d)?\.[cm]?[jt]sx?$", "", os.path.normpath(os.path.join(os.path.dirname(path), spec))), [])
        elif inside:
            found = [each for stem in inside for each in self._js.get(stem, [])]
        elif inside is not None or packages is not None and packages.outside(spec, path):
            found = []
        else:
            found = [each for files in self._js.values() for each in files if self.graph._js_spec_matches(spec, path, each, self.root)]  # skipcq: PYL-W0212
        found = list(dict.fromkeys(found))
        self._modules[key] = [each for each in found if not (re.search(r"\.d\.[cm]?ts$", each) and len(found) > 1)]
        return self._modules[key]

    def _js_gives(self, path, names, steps):
        """What the module [path] exports as the first of [names], and the rest of them in that."""
        if steps > MAX_STEPS:
            return [], True
        name, rest, text, stars = names[0], names[1:], self._text(path), []
        if name == "default":
            given = _JS_DEFAULT.search(text)
            if given:
                return self._bound(path, (*_words(given.group(1) or given.group(2)), *rest), None, steps + 1)
        for listed, whole, spec in _JS_GIVES.findall(text):
            if whole == name:
                return self._from_js(path, spec, ["*", *rest], steps + 1)
            for each in filter(None, map(_JS_ITEM.match, map(str.strip, listed.split(",")))):
                if (each.group(2) or each.group(1)) == name:
                    return self._from_js(path, spec, [each.group(1), *rest], steps + 1) if spec else self._bound(path, (each.group(1), *rest), None, steps + 1)
            if spec and not listed and not whole:
                stars.append(spec)
        own = self._bound(path, tuple(names), None, steps + 1)
        ways = [] if own[0] else [way for way in (self._from_js(path, spec, list(names), steps + 1) for spec in stars) if way[0]]
        return self._either(ways) if ways else (own[0], True)

    # -- downwards

    def _called(self, names):
        """The [names] with those that a file of the project gives the same class for itself or for others."""
        found, todo = set(names), sorted(names)
        for _ in range(MAX_STEPS):
            new = set()
            for path, lines in self.graph.grep_names(self.root, todo).items():
                for _, text, here in lines:
                    for name in {name for name, _ in here if name in found}:
                        new |= self._other_names(path, text, re.escape(name))
            todo = sorted(new - found)[: max(0, MAX_CALLED - len(found))]
            if not todo:
                break
            found.update(todo)
        return found

    def _other_names(self, path, text, name):
        """What the line [text] of the file [path] calls the class [name] besides."""
        said = set(re.findall(rf"(?<![\w$]){name}\s+as\s+([\w$]+)", text))
        said.update(re.findall(rf"^\s*(?:(?:export|public|internal|private)\s+)*(?:(?:const|let|var|type|typealias)\s+)?([\w$]+)\s*(?:<[^=]*>)?\s*(?::[^=]+)?=\s*(?:[\w$]+\s*\.\s*)*{name}(?![\w$(.])", text))
        if "default" in said or re.search(rf"\bexport\s+default\b.*(?<![\w$]){name}\b|\bmodule\.exports\s*=\s*{name}\b|\bexport\s*=\s*{name}\b", text):
            said |= self._by_default(path)
        return said - {"default", "exports"}

    def _by_default(self, path):
        """The names that other files import what the module [path] gives by default under."""
        stem = re.sub(r"(?:\.d)?\.[cm]?[jt]sx?$", "", path)
        last = os.path.basename(stem) if os.path.basename(stem) != "index" else os.path.basename(os.path.dirname(stem))
        word = re.split(r"[^\w$]", last)[0]
        taken = re.compile(rf"\bimport\s+(?:type\s+)?([\w$]+)\s*(?:,[^'\"]*)?from\s*['\"][^'\"]*\b{re.escape(word)}\b|\b(?:const|let|var)\s+([\w$]+)\s*=\s*require\s*\(\s*['\"][^'\"]*\b{re.escape(word)}\b")
        hits = self.graph.grep_names(self.root, [word]) if word else {}
        return {each.group(1) or each.group(2) for lines in hits.values() for _, text, _ in lines for each in taken.finditer(text)}

    def below(self, nodes):
        """([(class, how sure, the one of [nodes] it stands on)] of the classes of the project whose header names one of [nodes], the
        same of the objects without a name, see _nameless)."""
        wanted = {node.key: node for node in nodes}
        families = {self.graph._family(node.lang) for node in nodes}  # skipcq: PYL-W0212
        names = self._called({node.name for node in nodes})
        hits = self.graph.grep_names(self.root, sorted(names))
        found, nameless = [], []
        for path in sorted(hits):
            if self.graph._family(self.graph._language(path)) not in families:  # skipcq: PYL-W0212
                continue
            numbers = sorted({number for number, _, _ in hits[path]})
            for symbol in filter(self._is_class, self.model_of(path).get("syms", ())):
                if any(symbol["s"] <= number <= symbol["s"] + 200 for number in numbers):
                    node = self._node(path, symbol)
                    found += [(node, sure, wanted[key]) for key, (_, sure) in self.of(node)[0].items() if key in wanted]
            nameless += [(path, *each) for each in self._nameless(path, hits[path], names, wanted)]
        return found, nameless

    def _nameless(self, path, lines, names, wanted):
        """(line, its text, what it is, how sure, the one of [wanted]) of each object without a name in the file [path] that is made of
        one of those: ``object : Shape { ... }``, ``new Shape() { ... }``, ``const square: Shape = { ... }``."""
        lang, model = self.graph._language(path), self.model_of(path)  # skipcq: PYL-W0212
        shapes = [(self.graph._ANON.get(lang), "anonymous object"), (self.graph._TS_LITERAL if lang == "typescript" else None, "object literal")]  # skipcq: PYL-W0212
        for number, text, here in lines:
            for name in {name for name, _ in here if name in names}:
                kind = next((kind for shape, kind in shapes if shape and re.search(shape.format(name=re.escape(name)), text)), None)
                if kind is None or self.graph._quiet(model, number):  # skipcq: PYL-W0212
                    continue
                written = re.search(rf"(?<![\w$.])(?:[\w$]+\s*\.\s*)*{re.escape(name)}(?![\w$])", text)
                around = [each for each in model.get("syms", ()) if self._is_class(each) and each["s"] <= number <= (each["e"] or 0)]
                scope = self.graph._label(max(around, key=lambda each: each["s"])) if around else ""  # skipcq: PYL-W0212
                stand = self.graph.Node(path, {"n": "", "k": "object", "s": number, "e": number, "sc": scope}, lang)
                for each, sure in self.meant(stand, _words(written.group()))[0] if written else ():
                    if each.key in wanted:
                        yield number, text, kind, sure, wanted[each.key]

    def subtypes(self, node, depth, limit):
        """Every class of the project below [node] up to [depth] levels, and every object without a name that is made of one of
        them, as the call graph has implementations, with the notes of what was left out."""
        found, seen, level = [], {node.key}, {node.key: (node, EXACT)}
        for step in range(1, depth + 1):
            if not level or len(found) >= limit:
                break
            classes, nameless = self.below([each for each, _ in level.values()])
            following = {}
            for each, sure, parent in classes:
                sure = min(sure, level[parent.key][1])
                if each.key in following:
                    following[each.key][1].level = max(sure, following[each.key][1].level)
                elif each.key not in seen:
                    seen.add(each.key)
                    following[each.key] = each, self.graph._Impl(each.path, each.line, each.label, each.kind, step, sure, parent.label, each, each.end)  # skipcq: PYL-W0212
            found += [impl for _, impl in following.values()]
            for path, number, text, kind, sure, parent in nameless:
                found.append(self.graph._Impl(path, number, kind, kind, step, min(sure, level[parent.key][1]), parent.label, text=text.strip()))  # skipcq: PYL-W0212
            level = {key: (each, impl.level) for key, (each, impl) in following.items()}
        return found, [f"Stopped at {limit} implementations; pass a narrower path."] if len(found) >= limit else []
