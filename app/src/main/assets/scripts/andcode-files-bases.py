"""
Which class of a project a name of a file is, in the header of a class or before a call, whatever the file calls it: ``class Request(lib.Request)``,
``from lib import Request as Base``, a name that a package's ``__init__`` or an index file passes on, ``typealias Base =
a.Builder``, ``implements a.Builder<One>`` in a class that is called Builder itself.

A name is followed to where each is declared, as a type checker does it (what a file binds the name to, then
what the module that this is from binds it to), with one difference: nothing is run and no library is read. So there are three
answers for a name: the classes of the project it is, with how sure that is; that it is from elsewhere; or that it is the
project's and not seen to be a class, which is for whoever asks to pass on as a question. That it is from elsewhere is said
of what is called like a class of the project only where something shows it: a module of Python or Node, a package that the
project says it takes, a class that every browser has.

andcode-files-mcp.py loads this file; it has no tools of its own.
"""

import bisect
import builtins
import os
import re

EXACT, LIKELY, UNSURE, OTHER = 3, 2, 1, 0
MAX_STEPS = 8  # names that stand for another, one after another, are followed no further
MAX_HEAD = 12_000  # characters of a class's header, as the call graph reads it
MAX_CALLED = 40  # other names that a class goes by in the project

_DOTTED = r"[\w$]+(?:\s*\.\s*[\w$]+)*"
_JVM_NAME = re.compile(r"(?<![\w$.])(?:[\w$]+\s*\.\s*)*[_$]*[A-Z][\w$]*")
_JVM_END = re.compile(r"\b(?:permits|where)\b")
_JS_STANDS = re.compile(r"\b(?:extends|implements)\b")
_BRACKETS = re.compile(r"<[^<>]*>")
_JS_SUFFIX = re.compile(r"(?:\.d)?\.[cm]?[jt]sx?$")
_JS_ITEM = re.compile(r"(?:type\s+)?([\w$]+)(?:\s+as\s+([\w$]+))?$")
_JS_GIVES = re.compile(r"\bexport\s+(?:type\s+)?(?:\{([^{}]*)\}|\*\s*(?:as\s+([\w$]+)\s*)?)(?:\s*from\s*['\"]([^'\"\n]+)['\"])?")
_JS_DEFAULT = re.compile(rf"\bexport\s+default\s+(?:abstract\s+)?(?:class|interface)\s+([\w$]+)|(?:\bexport\s+default|\bmodule\.exports\s*=|\bexport\s*=)\s*({_DOTTED})\s*(?:;|$)", re.MULTILINE)
_GIVES_A_NAME = re.compile(r"=|\bas\s|\bdefault\b")  # what every line has that calls a class something else as well
_KNOWN_ROOTS = {"Any", "Object", "object"}
_JS_GLOBALS = re.compile(
    r"(?:AggregateError|Animation|Array|ArrayBuffer|AsyncGenerator|AsyncIterable|AsyncIterator|Atomics|Attr|Audio|AudioContext|Awaited|BigInt|BigInt64Array|BigUint64Array|"
    r"Blob|Boolean|BroadcastChannel|Buffer|CSSStyleSheet|Cache|CacheStorage|CanvasRenderingContext2D|Clipboard|ClipboardItem|Comment|Crypto|CryptoKey|CustomEvent|"
    r"DOM[A-Z]\w*|DataTransfer|DataView|Date|DateConstructor|Document|DocumentFragment|DragEvent|Element|Error|ErrorEvent|EvalError|Event|EventSource|EventTarget|Exclude|"
    r"Extract|File|FileList|FileReader|FinalizationRegistry|Float32Array|Float64Array|FocusEvent|FontFace|FormData|Function|Generator|Geolocation|HTML\w+|Headers|History|"
    r"IDB[A-Z]\w*|Image|ImageBitmap|ImageData|InputEvent|Int16Array|Int32Array|Int8Array|IntersectionObserver|Iterable|IterableIterator|Iterator|JSON|KeyboardEvent|Location|"
    r"Map|Math|MediaQueryList|MediaRecorder|MediaStream|MessageChannel|MessageEvent|MessagePort|MouseEvent|MutationObserver|Navigator|Node|NodeList|NonNullable|Notification|"
    r"Number|Object|OffscreenCanvas|Omit|Option|Parameters|Partial|Path2D|Performance|PerformanceObserver|Pick|PointerEvent|Promise|PromiseLike|Proxy|RTC[A-Z]\w*|Range|"
    r"RangeError|ReadableStream|Readonly|ReadonlyArray|ReadonlyMap|ReadonlySet|Record|ReferenceError|Reflect|RegExp|Request|Required|ResizeObserver|Response|ReturnType|"
    r"SVG\w+|Screen|Selection|ServiceWorker|Set|ShadowRoot|SharedArrayBuffer|SharedWorker|Storage|StorageEvent|String|StyleSheet|SubmitEvent|Symbol|SyntaxError|Text|"
    r"TextDecoder|TextEncoder|Touch|TouchEvent|TransformStream|TypeError|UIEvent|URIError|URL|URLSearchParams|Uint16Array|Uint32Array|Uint8Array|Uint8ClampedArray|"
    r"WeakMap|WeakRef|WeakSet|WebGL\w+|WebSocket|WheelEvent|Window|Worker|WritableStream|XMLHttpRequest)$"
)  # what is there without an import, in Node, in a browser or in TypeScript
_JS_MODULE = re.compile(r"^\s*(?:import|export)\b|\bmodule\s*\.\s*exports\b|^\s*exports\s*\.", re.MULTILINE)


def parts(text, pairs="()[]{}"):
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


def closing(text, pair):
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
        header = header[closing(header, "[]") + 1 :].strip()
    if not header.startswith("("):
        return []
    found = []
    for part in parts(header[1 : closing(header, "()")]):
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
        for part in filter(None, parts(piece)):
            plain = re.fullmatch(_DOTTED, part)
            found += [(_words(part), True)] if plain else [(_words(name), False) for name in re.findall(_DOTTED, part)]
    return found


class Bases:
    """The classes that stand on each other in the project at [root], by the models of the call graph [graph]; [model_of] gives a file's."""

    def __init__(self, graph, files, root, model_of):
        self.graph, self.files, self.root, self.model_of = graph, files, root, model_of
        self._of, self._classes, self._texts, self._modules, self._named = {}, {}, {}, {}, {}
        self._names = {}
        self._where = {}  # name -> the lines with it, see _look_for
        self._js = self._scripts = None
        self._brought = {}  # the path of a file of Python that may import a name twice -> {a name: {(module, what it is there): True}}
        self._told = {}  # what _bound was asked of a file outside of any class -> what it said
        self._takes = None  # the modules that a Python project says it has from others, see _is_a_librarys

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
        key = node.key, node.line  # a file may have two of one name, each in a function of its own
        if key not in self._names:
            self._names[key] = self._read_names(node)
        return self._names[key]

    def _read_names(self, node):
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
        key = node.key, node.line
        if key not in self._of:
            self._of[key] = {}, set(), set()
            found, unseen, elsewhere = {}, set(), set()
            for words, itself in self.names(node):
                meant, ours = self.meant(node, words)
                for each, sure in meant:
                    if each.key != node.key:
                        found[each.key] = each, max(sure if itself else UNSURE, found.get(each.key, (None, 0))[1])
                if not meant and itself:
                    (unseen if ours else elsewhere).add(".".join(words) if words[-1] == node.name else words[-1])
            self._of[key] = found, unseen, elsewhere - _KNOWN_ROOTS
        return self._of[key]

    def meant(self, node, words, steps=0):
        """([(class, how sure)] that [words] are in the header of the class [node], whether they are the project's)."""
        family = self.graph._family(node.lang)  # skipcq: PYL-W0212
        said = self._jvm(node, words, steps) if family == "jvm" else self._bound(node.path, words, node, steps) if family in ("python", "js") else ([], False)
        return said

    def named(self, path, words, scope=""):
        """[(class, how sure)] that [words] are in the class or the function [scope] of the file [path], or that class of it which a name and
        its line say; [(None, OTHER)] where they are known and none of the project's."""
        key = path, words, scope
        if key not in self._named:
            if isinstance(words[-1], int):
                own = [each for each in self.model_of(path)["syms"] if each["n"] == words[0] and self._is_class(each) and each["s"] <= words[-1] <= each["e"]]
                self._named[key] = [(self._node(path, each), EXACT) for each in own[-1:]]
            else:
                found, ours = self.meant(self.graph.Node(path, {"n": "", "k": "class", "s": 0, "e": 0, "sc": scope}, self.graph._language(path)), words)  # skipcq: PYL-W0212
                self._named[key] = found or ([] if ours else [(None, OTHER)])
        return self._named[key]

    def called(self, full):
        """The classes of Kotlin and Java whose whole name is [full]."""
        return self._whole(full)

    def in_order(self, node, around=()):
        """The class [node] and those it stands on in the order Python asks them for a method, [] where there is none; one that is
        only perhaps among them comes as if it were."""
        if node.key in around:
            return []
        lines = [self.in_order(each, (*around, node.key)) for each, _ in self.of(node)[0].values()]
        lines = [line for line in lines if line]
        after = self._merged([*lines, [line[0] for line in lines]])
        return [] if after is None else [node, *after]

    @staticmethod
    def _merged(lines):
        """The classes of [lines] in one line that keeps the order of each, None where there is none."""
        order = []
        while any(lines):
            later = {each.key for line in lines for each in line[1:]}
            first = next((line[0] for line in lines if line and line[0].key not in later), None)
            if first is None:
                return None
            order.append(first)
            lines = [[each for each in line if each.key != first.key] for line in lines]
        return order

    # -- Kotlin, Java, Scala

    def _package(self, path):
        return self.model_of(path).get("pkg", "")

    def _whole(self, full, but=None):
        """The classes whose name, with the package and the classes around it, is [full]."""
        return [each for each in self.classes(full.rpartition(".")[2], "jvm") if each.key != but and f"{self._package(each.path)}.{each.label}".lstrip(".") == full]

    def _jvm(self, node, words, steps):
        reads = (self._around, self._by_an_import, self._beside, self._by_a_wildcard, self._by_the_name)
        found, sure = next(filter(None, (read(node, words) for read in reads)), ([], OTHER))
        return self._through(found, sure, steps), not found and self._is_in_ours(node, words)

    def _is_in_ours(self, node, words):
        """Whether [words], which are no class that is seen, are something of a class or of a package of the project: ``Api.Companion.Log``."""
        if len(words) > 1 and self.meant(node, words[:-1])[0]:
            return True
        packages = {self._package(each.path) for each in self.classes(words[-1], "jvm")} - {""}
        for fq, alias, wildcard in self.model_of(node.path).get("imp", []):
            if not wildcard and (alias or fq.rpartition(".")[2]) == words[0]:
                around = fq.split(".")[:-1]
                if any(fq.startswith(each + ".") for each in packages) or any(part[:1].isupper() and self._whole(".".join(around[: at + 1])) for at, part in enumerate(around)):
                    return True
        return False

    def _around(self, node, words):
        """(the classes that [words] are in those around the class [node], or in what they stand on, how sure), the innermost first; None
        where they have none."""
        around = node.scope.split(".") if node.scope else []
        for size in range(len(around), 0, -1):
            label = ".".join(around[:size])
            own = self._in_file(node.path, ".".join([label, *words]), node.key)
            found = (own, EXACT) if own else next(filter(None, (self._handed_down(each, words, node.key) for each in self._in_file(node.path, label))), None)
            if found:
                return found
        return None

    def _handed_down(self, outer, words, but):
        """The same by what the class [outer] stands on: ``new Builder()`` in a ``class Report extends Base`` is a ``Base.Builder``."""
        seen, todo, found = {outer.key}, [(outer, EXACT)], []
        while todo:
            each, sure = todo.pop()
            for above, level in self.of(each)[0].values():
                if above.key in seen or above.lang == "kotlin" and above.kind == "interface":
                    continue
                seen.add(above.key)
                own = self._in_file(above.path, ".".join([above.label, *words]), but)
                found += [(inner, min(sure, level)) for inner in own]
                todo += [] if own else [(above, min(sure, level))]
        return ([inner for inner, _ in found], found[0][1] if len(found) == 1 else UNSURE) if found else None

    def _by_an_import(self, node, words):
        """The same by an import of the first of [words], and none where that is no class of the project; None where there is no such import."""
        brought = [fq for fq, alias, wildcard in self.model_of(node.path).get("imp", []) if not wildcard and (alias or fq.rpartition(".")[2]) == words[0]]
        found = [each for fq in brought for each in self._whole(".".join([fq, *words[1:]]), node.key)]
        if not brought or found:
            return (found, EXACT) if found else None
        return [each for fq in brought for each in self._inherited(fq, words[1:], node)], UNSURE

    def _beside(self, node, words):
        """The same by the file of the class [node], or by its package."""
        label = ".".join(words)
        found = self._in_file(node.path, label, node.key) or self._whole(f"{self._package(node.path)}.{label}".lstrip("."), node.key)
        return (found, EXACT) if found else None

    def _by_a_wildcard(self, node, words):
        """The same by what the file imports all of."""
        found = [each for fq, _, wildcard in self.model_of(node.path).get("imp", []) if wildcard for each in self._whole(".".join([fq, *words]), node.key)]
        return (found, LIKELY) if found else None

    def _by_the_name(self, node, words):
        """The same by the whole name, or by the name alone where nothing says which one of the project it is."""
        if len(words) > 1:
            found = self._whole(".".join(words), node.key)
            return (found, EXACT) if found else (self._inherited(f"{self._package(node.path)}.{words[0]}".lstrip("."), words[1:], node), UNSURE)
        named = [each for each in self.classes(words[0], "jvm") if each.key != node.key]
        near = [each for each in named if each.path == node.path]
        return (near, LIKELY) if near else (named, UNSURE)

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
        key = path, tuple(words), steps
        if node is None and key in self._told:
            return self._told[key]
        said = self._read(path, words, node, steps)
        if node is None:
            self._told[key] = said
        return said

    def _read(self, path, words, node, steps):
        """What [_bound] says, read from the files."""
        python = self.graph._family(self.graph._language(path)) == "python"  # skipcq: PYL-W0212
        ways = self._its_own(path, words, node, steps)
        for module, what in self._brings(path, words[0], python):
            ways.append(self._from(path, module, [*filter(None, [what]), *words[1:]], steps + 1))
        given = self._given(path, words[0], python)
        ways += [self._bound(path, (*each, *words[1:]), node, steps + 1) for each in given if each != words[:1]]
        if python and self.model_of(path).get("star"):
            ways += [way for way in self._by_a_star(path, words, steps) if not ways or way[0]]
        return self._either(ways) if ways else ([], self._is_a_value(path, words[0], python) or not python and self._is_a_global_of_ours(path, words))

    def _its_own(self, path, words, node, steps):
        """The way that [words] are a class of the file [path] itself, in the class around [node] first, as a list; what is in a function
        does not see what the class around that has."""
        around, but = (node.scope.split(".") if node.scope else [], node.key) if node is not None else ([], None)
        for size in range(len(around), -1, -1):
            if 0 < size < len(around) and self._in_file(path, ".".join(around[:size])):
                continue
            found = self._in_file(path, ".".join([*around[:size], *words]), but)
            if found:
                return [(self._through(found, EXACT, steps), True)]
        return []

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
        if path not in self._brought:
            masked, names = self.graph._scan(self._text(path), "python")[2], self._brought.setdefault(path, {})  # skipcq: PYL-W0212
            for called, each in self.graph.python_brings(masked):
                names.setdefault(called, {})[tuple(each)] = True
        return list(self._brought[path].get(name, ())) or [tuple(entry)]

    def _given(self, path, name, python):
        """The words of each name that the file [path] gives [name] as another for: ``Base = lib.Request``, ``const Base = Request;``."""
        before = "" if python else r"(?:export\s+)?(?:const|let|var)\s+"
        found = re.findall(rf"^[ \t]*{before}{re.escape(name)}[ \t]*(?::[^=\n]+)?=[ \t]*({_DOTTED})[ \t]*(?:;|#[^\n]*)?[ \t]*$", self._text(path), re.MULTILINE)
        return [each for each in dict.fromkeys(map(_words, found)) if each[-1] not in ("None", "null", "undefined")]

    def _is_a_value(self, path, name, python):
        """Whether [name], which no import and no class of the file [path] binds, is a value there and not a name of the language."""
        text, word = self._text(path), rf"(?<![\w$.]){re.escape(name)}(?![\w$])"
        if python:
            return not hasattr(builtins, name) or re.search(rf"{word}\s*(?::[^=\n]*)?=(?!=)|\b(?:as|for)\s+{word}", text) is not None
        taken = rf"[{{\[,:]\s*{word}\s*(?:=[^{{}}]*)?[,}}\]](?:[^{{}}()=;]|\{{[^{{}}]*\}})*[}}\])]?\s*(?:=(?![=>])|\)|:)"  # out of another: ``const { Log } = lib``
        return re.search(rf"[(,]\s*{word}\s*[:,)=]|\b(?:const|let|var)\s+{word}|{taken}", text) is not None

    def _is_a_global_of_ours(self, path, words):
        """Whether [words], which nothing in the JavaScript file [path] binds, may be a class that another script of the project has for all."""
        if not self._may_be_ours(words[-1], "js"):
            return False
        if len(words) > 1 or not _JS_GLOBALS.match(words[0]):
            return True
        if re.search(rf"/\*\s*globals?\s[^*]*(?<![\w$]){re.escape(words[0])}(?![\w$])", self.files._read_text(path) or ""):  # skipcq: PYL-W0212
            return True
        for each in self.classes(words[0], "js"):
            text = self._text(each.path)
            if _JS_MODULE.search(text) is None or re.search(r"\btypeof\s+(?:module|exports|define)\b", text) and not re.search(r"^\s*(?:import|export)\b", text, re.MULTILINE):
                return True
        gives = re.compile(rf"\b(?:window|globalThis|global|self)\s*(?:\.\s*|\[\s*['\"]){re.escape(words[0])}\b[\s'\"\]]*=(?!=)|^\s*(?:declare\s+)?(?:var|interface)\s+{re.escape(words[0])}\b")
        return any(gives.search(text) for lines in self.lines_with(words[0]).values() for text in lines.values())

    def _may_be_ours(self, name, family):
        """Whether the project has a class [name] in the languages of [family], or gives that name to anything."""
        if self.classes(name, family):
            return True
        gives = re.compile(rf"(?:^|[;,{{]|\b(?:const|let|var|type)\s)\s*{re.escape(name)}\s*(?::[^=\n]*)?=(?![=>])|\bas\s+{re.escape(name)}(?![\w$])")
        return any(gives.search(text) for path, lines in self.lines_with(name).items() if self.graph._family(self.graph._language(path)) == family for text in lines.values())  # skipcq: PYL-W0212

    def _by_a_star(self, path, words, steps):
        """The ways that the modules which the Python file [path] imports all of bind [words]."""
        ways = [self._from(path, module, list(words), steps + 1) for module in self.model_of(path).get("star", [])]
        seen = [way for way in ways if way[0]]
        return seen or ([([], True)] if any(ours for _, ours in ways) and (not hasattr(builtins, words[0]) or self.classes(words[0], "python")) else [])

    def _from(self, path, module, names, steps):
        """What [names] are in [module], as the file [path] imports it: the first of them may still be modules in it."""
        if self.graph._family(self.graph._language(path)) == "js":  # skipcq: PYL-W0212
            return self._from_js(path, module, names, steps)
        for size in range(len(names) - 1, -1, -1):
            whole = module + "".join(("" if at == 0 and module.endswith(".") else ".") + name for at, name in enumerate(names[:size]))
            files = self._files_of(whole, path)
            if files:
                ways = [self._bound(each, tuple(names[size:]), None, steps) for each in files]
                return self._either([way for way in ways if way[0]] or ways)  # one that has none of the name is not the file that is meant
        return [], not self._is_a_librarys(module, names)

    def _is_a_librarys(self, module, names):
        """Whether what Python calls [names] in the [module], which is none that is seen in the project, is surely from elsewhere: from a
        module that comes with Python or that the project says it takes, and not from the project's own copy of that."""
        first, *inner = module.split(".")
        name = names[-1] if names else module.rpartition(".")[2]
        if not first:
            return False
        if first in self.graph.PYTHONS_OWN:
            known = self.graph._is_pythons_own((first, *inner), name)  # skipcq: PYL-W0212
        else:
            known = any(f"{module.lower()}.".startswith(f"{each}.") for each in self._taken())
        if not known:
            return not self._may_be_ours(name, "python")
        parts = {part for each in self.classes(name, "python") for part in (*os.path.dirname(each.path).split(os.sep), os.path.splitext(os.path.basename(each.path))[0])}
        return {word for part in parts for word in (part, *re.split(r"[-_.]", part))}.isdisjoint({first, *inner})

    def _taken(self):
        """The modules that the project says it takes from others, in lower case."""
        if self._takes is None:
            listed = self.files._git_files(self.root)  # skipcq: PYL-W0212
            names = listed if listed is not None else [self.files._rel(str(path), self.root) for path in self.files.list_files(self.root)]  # skipcq: PYL-W0212
            packages = self.files.PACKAGES
            self._takes = packages.python_takes({name: self.files._read_text(os.path.join(self.root, name)) or "" for name in names if packages.PY_MANIFESTS.search(name)}) if packages is not None else set()  # skipcq: PYL-W0212
        return self._takes

    def _files_of(self, module, path):
        """The files of the project that [module] is to the Python file [path], those beside it first; more than one may be called so."""
        key = module, os.path.dirname(path)
        if key not in self._modules:
            if self._scripts is None:
                self._scripts = self._python_files()
            found = [each for each, parts in self._scripts.get(module.rpartition(".")[2], ()) if self.graph._py_module_matches(module, path, parts, self.root)]  # skipcq: PYL-W0212
            self._modules[key] = [each for each in found if not (each.endswith(".pyi") and each[:-1] in found)]
        return self._modules[key]

    def _python_files(self):
        """{the last part of the name of a module: [(its file, all the parts)]}, and all of them for ""."""
        found = {}
        for each in map(str, self.files.list_files(self.root)):
            if each.endswith((".py", ".pyi")):
                parts = self.graph._parts_without_suffix(each, self.root)  # skipcq: PYL-W0212
                for name in {"", *parts[-1:]}:
                    found.setdefault(name, []).append((each, parts))
        return found

    # -- what a module of JavaScript gives others

    def _from_js(self, path, spec, names, steps):
        files = self._js_files(spec, path)
        if not files:
            return self._from_no_file(path, spec, names[-1] if names else "*")
        if names[:1] == ["*"]:
            names = names[1:]
        ways = [self._js_gives(each, names, steps) for each in files] if names else []
        return self._either([way for way in ways if way[0]] or ways) if ways else ([], True)

    def _from_no_file(self, path, spec, name):
        """What [_from_js] says of [name] where [spec] is no file of the project."""
        packages = self.graph._js_packages(self.root)  # skipcq: PYL-W0212
        known = packages is not None and packages.outside(spec, path) and not (self._may_be_ours(name, "js") and self._adds_to(spec))
        return [], not known and (spec.startswith(".") or name in ("*", "default") or self._may_be_ours(name, "js"))

    def _adds_to(self, spec):
        """Whether a file of the project says what is in the module [spec]: ``declare module "lib" {``."""
        declares = re.compile(rf"\bdeclare\s+module\s+['\"]{re.escape(spec)}['\"]")
        return any(declares.search(text) for lines in self.lines_with("module").values() for text in lines.values())

    def _js_files(self, spec, path):
        """The files of the project that [spec] is to the file [path]."""
        key = spec, os.path.dirname(path)
        if key not in self._modules:
            if self._js is None:
                self._js = self._js_modules()
            found = list(dict.fromkeys(self._js_found(spec, path)))
            self._modules[key] = [each for each in found if not (re.search(r"\.d\.[cm]?ts$", each) and len(found) > 1)]
        return self._modules[key]

    def _js_modules(self):
        """{a file of the project without what says that it is one of JavaScript, or a folder with an index file: [such files]}."""
        found = {}
        for each in map(str, self.files.list_files(self.root)):
            if self.graph._family(self.graph._language(each)) == "js":  # skipcq: PYL-W0212
                stem = _JS_SUFFIX.sub("", each)
                found.setdefault(stem, []).append(each)
                if os.path.basename(stem) == "index":
                    found.setdefault(os.path.dirname(stem), []).append(each)
        return found

    def _js_found(self, spec, path):
        """The same as [_js_files], each as often as it is found."""
        if spec.startswith("."):
            return self._js.get(_JS_SUFFIX.sub("", os.path.normpath(os.path.join(os.path.dirname(path), spec))), [])
        packages = self.graph._js_packages(self.root)  # skipcq: PYL-W0212
        inside = packages.inside(spec, path) if packages is not None else None
        if inside is not None or packages is not None and packages.outside(spec, path):
            return [each for stem in inside or () for each in self._js.get(stem, [])]
        return [each for files in self._js.values() for each in files if self.graph._js_spec_matches(spec, path, each, self.root)]  # skipcq: PYL-W0212

    def _js_gives(self, path, names, steps):
        """What the module [path] exports as the first of [names], and the rest of them in that."""
        if steps > MAX_STEPS:
            return [], True
        name, rest, text = names[0], names[1:], self._text(path)
        given = _JS_DEFAULT.search(text) if name == "default" else None
        if given:
            return self._bound(path, (*_words(given.group(1) or given.group(2)), *rest), None, steps + 1)
        listed, stars = self._js_listed(text, name)
        if listed:
            what, spec = listed
            return self._from_js(path, spec, [what, *rest], steps + 1) if spec else self._bound(path, (what, *rest), None, steps + 1)
        own = self._bound(path, tuple(names), None, steps + 1)
        ways = [] if own[0] else [way for way in (self._from_js(path, spec, list(names), steps + 1) for spec in stars) if way[0]]
        return self._either(ways) if ways else (own[0], True)

    @staticmethod
    def _js_listed(text, name):
        """((what the module with the [text] exports as [name], the module that it has that from or ""), None for no such line, and
        the modules that it exports all of)."""
        stars = []
        for listed, whole, spec in _JS_GIVES.findall(text):
            if whole == name:
                return ("*", spec), stars
            for each in filter(None, map(_JS_ITEM.match, map(str.strip, listed.split(",")))):
                if (each.group(2) or each.group(1)) == name:
                    return (each.group(1), spec), stars
            if spec and not listed and not whole:
                stars.append(spec)
        return None, stars

    # -- downwards

    def _look_for(self, names):
        """Finds the lines of the project with each of [names] that was not looked for yet: [_where] has them, {path: {line: its text}}."""
        new = sorted({name for name in names if name not in self._where})
        self._where.update((name, {}) for name in new)
        for path, lines in (self.graph.grep_names(self.root, new) if new else {}).items():
            for number, text, here in lines:
                for name, _ in here:
                    self._where[name].setdefault(path, {})[number] = text

    def lines_with(self, name):
        """{path: {line: its text}} of the lines of the project with [name]."""
        self._look_for([name])
        return self._where[name]

    def times_named(self, name):
        """On how many lines of the project [name] stands, or another name that one of those gives the same class: ``parser=_PlistParser``
        has the search for what is below that class go through each line with ``parser``."""
        lines = [(path, number, text) for path, found in self.lines_with(name).items() for number, text in found.items() if _GIVES_A_NAME.search(text)]
        others = {each for path, number, text in lines for each in self._other_names(path, text, re.escape(name)) if self._goes_by_it(path, number, text, each)} - {name}
        self._look_for(sorted(others))
        return sum(len(found) for each in (name, *others) for found in self._where[each].values())

    def at(self, path, number):
        """(the innermost class around line [number] of the file [path], None for none; whether the line stands right in it, in no function)."""
        around = [each for each in self.model_of(path).get("syms", ()) if each["s"] <= number <= (each["e"] or 0)]
        inner = max(filter(self._is_class, around), key=lambda each: each["s"], default=None)
        return (self._node(path, inner), inner is max(around, key=lambda each: each["s"])) if inner else (None, False)

    def _called(self, names):
        """The [names] with those that a file of the project gives the same class for itself or for others."""
        found, todo = set(names), sorted(names)
        for _ in range(MAX_STEPS):
            new = set()
            self._look_for(todo)
            for name in todo:
                for path, lines in self._where[name].items():
                    for number, text in lines.items():
                        if _GIVES_A_NAME.search(text):
                            new |= {each for each in self._other_names(path, text, re.escape(name)) if self._goes_by_it(path, number, text, each)}
            todo = sorted(new - found)[: max(0, MAX_CALLED - len(found))]
            if not todo:
                break
            found.update(todo)
        return found

    def _goes_by_it(self, path, number, text, name):
        """Whether a class may stand on what line [number] of the file [path] with the [text] calls [name]: what a function of Python calls
        so for itself, ``cls = Report``, is only for one in it."""
        if not text[:1].isspace() or self.graph._language(path) != "python" or re.search(rf"^\s*class\s[^\n]*\b{re.escape(name)}\b", self._text(path), re.MULTILINE):  # skipcq: PYL-W0212
            return True
        around = self.graph._enclosing(self.model_of(path), number)  # skipcq: PYL-W0212
        return around is None or around["k"] in self.graph.CLASS_KINDS

    def _other_names(self, path, text, name):
        """What the line [text] of the file [path] calls the class [name] besides."""
        said = set(re.findall(rf"(?<![\w$]){name}\s+as\s+([\w$]+)", text))
        said.update(re.findall(rf"^\s*(?:(?:export|public|internal|private)\s+)*(?:(?:const|let|var|type|typealias)\s+)?([\w$]+)\s*(?:<[^=]*>)?\s*(?::[^=]+)?=\s*(?:[\w$]+\s*\.\s*)*{name}(?![\w$(.])", text))
        if self.graph._family(self.graph._language(path)) == "js" and ("default" in said or re.search(rf"\bexport\s+default\b.*(?<![\w$]){name}\b|\bmodule\.exports\s*=\s*{name}\b|\bexport\s*=\s*{name}\b", text)):  # skipcq: PYL-W0212
            said |= self._by_default(path)
        return said - {"default", "exports"}

    def _by_default(self, path):
        """The names that other files import what the module [path] gives by default under."""
        stem = _JS_SUFFIX.sub("", path)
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
        found, nameless = [], []
        for path, here in self._lines_with(names):
            if self.graph._family(self.graph._language(path)) in families:  # skipcq: PYL-W0212
                for node in self._standing_on(path, sorted({number for lines in here.values() for number in lines}), names):
                    found += [(node, sure, wanted[key]) for key, (_, sure) in self.of(node)[0].items() if key in wanted]
                nameless += [(path, *each) for each in self._nameless(path, here, wanted)]
        return found, nameless

    def _lines_with(self, names):
        """(a file of the project, {name: {line: its text}}) of each file with one of [names]."""
        self._look_for(names)
        for path in sorted({path for name in names for path in self._where[name]}):
            yield path, {name: self._where[name][path] for name in sorted(names) if path in self._where[name]}

    def _standing_on(self, path, numbers, names):
        """The classes of the file [path] whose header has one of [names], each of which is on one of the lines [numbers]."""
        for symbol in filter(self._is_class, self.model_of(path).get("syms", ())):
            at = bisect.bisect_left(numbers, symbol["s"])
            if at < len(numbers) and numbers[at] <= symbol["s"] + 200:
                node = self._node(path, symbol)
                if any(words[-1] in names for words, _ in self.names(node)):
                    yield node

    def _stand_in(self, path, number):
        """What stands on line [number] of the file [path] without a name, as a class in the one around it."""
        around = [each for each in self.model_of(path).get("syms", ()) if self._is_class(each) and each["s"] <= number <= (each["e"] or 0)]
        scope = self.graph._label(max(around, key=lambda each: each["s"])) if around else ""  # skipcq: PYL-W0212
        return self.graph.Node(path, {"n": "", "k": "object", "s": number, "e": number, "sc": scope}, self.graph._language(path))  # skipcq: PYL-W0212

    def _nameless(self, path, here, wanted):
        """(line, its text, what it is, how sure, the one of [wanted]) of each object without a name in the file [path] that is made of
        one of those: ``object : Shape { ... }``, ``new Shape() { ... }``, ``const square: Shape = { ... }``."""
        lang, model = self.graph._language(path), self.model_of(path)  # skipcq: PYL-W0212
        shapes = [(self.graph._ANON.get(lang), "anonymous object"), (self.graph._TS_LITERAL if lang == "typescript" else None, "object literal")]  # skipcq: PYL-W0212
        for name, lines in here.items():
            for number, text in lines.items():
                kind = next((kind for shape, kind in shapes if shape and re.search(shape.format(name=re.escape(name)), text)), None)
                if kind is None or self.graph._quiet(model, number):  # skipcq: PYL-W0212
                    continue
                written = re.search(rf"(?<![\w$.])(?:[\w$]+\s*\.\s*)*{re.escape(name)}(?![\w$])", text)
                for each, sure in self.meant(self._stand_in(path, number), _words(written.group()))[0] if written else ():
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
