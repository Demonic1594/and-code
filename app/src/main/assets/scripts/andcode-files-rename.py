"""The rename tool of the AndCode files server (stdlib only).

Loaded by andcode-files-mcp.py beside it, after the call graph (andcode-files-graph.py), which says what a use of
a name reaches, and the editing tools (andcode-files-edit.py), which write its changes all together or not at all.

``files_rename_symbol`` renames a class, a function or a method. Three rules keep it from breaking a build in silence:

- a method is renamed with every method it overrides and every one that overrides it, in the classes above and below
  its own and in objects without a name;
- each place the name stands is one of: a use of what is renamed, with how sure that is; a use of something else that
  has the same name; a mention in a comment or a string; or one that nothing in the project settles. The last are all
  listed, each with the reason;
- nothing is written while a place of that last kind is left that the caller has not decided on.

The ideas are those of gopls (every method a type must keep to go on satisfying an interface is renamed with it, and a
rename that would change what another name means is refused), rope (the uses it is not sure of are the caller's to
decide) and Serena (a rename is a tool's one step, not the agent's search and replace). No code of theirs is used.
"""

import ast
import bisect
import copy
import functools
import json
import keyword
import os
import re
import time
from pathlib import Path

S = None  # the files server's globals, set by register()

READ_BUDGET_S = 20.0  # what a call spends reading the files that mention the name by syntax tree before the line patterns answer
MAX_LISTED = 40  # places listed of each kind that needs a decision
MAX_ELSEWHERE = 20  # files named of those where the name is something else
MAX_LINES = 8  # lines named of one file
FAMILY_DEPTH = 12  # levels of subtypes a method is followed through
MAX_SUBTYPES = 1000
WRITES = {"readOnlyHint": False, "destructiveHint": True, "idempotentHint": False, "openWorldHint": False}

EXACT, LIKELY, UNSURE, OTHER = 3, 2, 1, 0
MENTION = None  # in a comment or a string
TYPED = ("jvm", "python", "js")  # the languages whose files say what a class stands on and what a receiver is

# Types of the JDK that objects without a name are often made of, and the methods those have.
_KNOWN_OBJECTS = {"ActionListener", "BiConsumer", "BiFunction", "Callable", "Comparator", "Consumer", "Function", "Iterable", "Iterator", "Predicate", "Runnable", "Supplier"}
_KNOWN_METHODS = set(
    "accept actionPerformed and andThen apply call clone compare compose equals finalize forEach forEachRemaining get getClass hasNext hashCode iterator negate "
    "next notify notifyAll or remove reversed run spliterator test thenComparing toString wait".split()
)
_IDENTIFIER = re.compile(r"[A-Za-z_$][\w$]*")
# Before the name of a function or a class that is a value where it stands, and no declaration.
_EXPRESSED = re.compile(r"(?:[(,=:?\[&|!]|\b(?:return|new|await|typeof|void|yield))\s*(?:async\s+)?(?:function\s*\*?|class)\s+$")
_JS_VALUES = ("exports", "module.exports", "console", "Math", "JSON", "Object", "Array", "Promise", "document", "process")  # no module of the project
_DECLARATIONS = re.compile(r"\.d\.[cm]?ts$")
_DECLARES = re.compile(r"\b(?:val|var|let|const|fun|def|func|fn|function|class|interface|object|struct|enum|trait|type|typealias)\s+$")
_TS_TOP = r"(?:(?:export|default|declare|abstract|async)\s+)*(?:const|let|var|function\s*\*?|class|interface|type|enum|namespace)\s+"
_TS_TYPES = {"any", "bigint", "boolean", "never", "null", "number", "object", "string", "symbol", "undefined", "unknown", "void"}  # a function may have such a name
_JS_WORDS = {"abstract", "as", "async", "declare", "from", "get", "is", "of", "readonly", "satisfies", "set", "static", "type"}  # words of the language that may be names
_JS_WORD_BEFORE = re.compile(r"\s*[\"'`]|[ \t]+(?!(?:in|of|instanceof|as|is|satisfies|extends)\b)[\w$\[#{*]")
_JS_WORD_AFTER = re.compile(r"(?<![\w$])(?!(?:return|typeof|await|yield|case|new|void|delete|in|of|else|do|default)\s)[\w$]+\s+$|[)\]}]\s*$")
_EXTENDS = re.compile(r"`?\s*(?:<[^()=]*>)?\s*\??\s*\.")  # what follows a type that something is declared on: ``fun Event.id()``
_NO_CALL = re.compile(r"`?\s*[^\s({<@/`]")  # what never follows a function's name in Kotlin or Java but where it stands between two values
_JVM_IMPORT = re.compile(r"^\s*import\s+(?:static\s+)?((?:`[^`]+`|[\w$]+)(?:\s*\.\s*(?:`[^`]+`|[\w$]+))*)")
_PY_FROM_LINE = re.compile(r"^\s*from\s+(\.*[\w.]*)\s+import\b")
_JS_IMPORT = re.compile(
    r"\b(?:import|export)\b(?P<names>[\w$*{}\s,]*?)\bfrom\s*['\"](?P<spec>[^'\"\n]+)['\"]"
    r"|\b(?:const|let|var|import)\s+(?P<required>\{[^{}]*\}|[\w$]+)\s*=\s*(?:await\s+)?(?:require|import)\s*\(\s*['\"](?P<from>[^'\"\n]+)['\"]\s*\)"
)
_JS_WHOLE = re.compile(r"\*\s*as\s+([\w$]+)|^\s*(?:type\s+)?([\w$]+)\s*(?:,|$)")  # the names of an import that are the module itself, or its default
_JS_LOADS = re.compile(r"\b(?:require|import)(?:Actual)?\s*\(\s*['\"`]([^'\"`\n]+)['\"`]\s*\)")
_JS_TAKEN_FROM = re.compile(  # what follows a pattern: the type it is given, and what is taken apart where that is a name
    r"\s*(?::\s*(?:Readonly<\s*)?(?P<type>[A-Za-z_$][\w$]*)[^=;,){}]*)?(?:=\s*(?:await\s+)?(?P<name>[A-Za-z_$][\w$]*(?:\s*\.\s*[\w$]+)*)\s*(?=[;,)\n]|$))?"
)
_JS_MOCKED = re.compile(r"[mM]ock(?:Module|\.module)?\s*(?:<[^()]*>\s*)?$")  # before what a test gives a module's place to: ``jest.mock(``
_JS_KEPT = re.compile(r"\s*(?:\?\.|\.|\[|\(|=(?![=>]))")  # after the name of a module: it is asked for something, called, or given its value
_JS_DEFAULT = re.compile(r"\bexport\s+default\s+(?:(\{)|([\w$]+)\s*(?:;|\n|$))|\bmodule\.exports\b|(?<![\w$.])exports\.")
_JS_ASKED = re.compile(r"\b(?:spyOn|mocked|keys|unmock|doMock|mock)\s*\(\s*$")
_JS_MEMBER = re.compile(r"(?:^|[{},;])\s*(?:(?:static|async|get|set|public|private|protected|readonly|abstract|override|declare)\s+|\*\s*)*$")  # before a member's name
_NO_FUNCTION = re.compile(  # after a property's name: a value written out, or a plain type
    r"\s*\??:\s*(?:[-+]?\d[\w.]*|(?:true|false|null|undefined|string|number|boolean|bigint|symbol|Date)\b(?:\[\])*|[\"'`][^\"'`]*[\"'`]|\[[^\]]*\]|new\s[^;,]*|/[^/]+/\w*)\s*(?:[,;}|]|$)|\s*\??:\s*[{\[]"
)
_PY_LOADS = re.compile(r"\bsys\s*\.\s*modules\b|\b(?:import_module|__import__|spec_from_file_location|SourceFileLoader|exec_module|run_path|run_module)\b")
# What a module is given to without being kept: the name asked for stands beside it, or none does.
_PY_ASKED = {"getattr", "hasattr", "setattr", "delattr", "object", "reload", "dir", "vars", "repr", "print", "getsource", "getmembers", "getfile"}
_PY_MAY_IMPORT = re.compile(r"\bimport\b|^[\w\s,()\\]*(?:[#;].*)?$")  # a line of an import, or one of the names between its brackets
_PY_NAMES_ONE = re.compile(r"(?:[^\n]*/)?[\w.:-]*\w")  # a string that may be the name of a module, or of its file
_PY_SHARED = re.compile(r"\b(?:global|nonlocal)[ \t]+\w")
_PY_IN_ITS_PLACE = re.compile(r"\bmodules\s*(?:\[[^\]\n]*\]\s*(?:\.\s*__class__\s*)?=(?!=)|\.\s*(?:setdefault|update)\b)|^__class__\s*=|^\w+\.__class__\s*=", re.MULTILINE)
_PY_CLASS = re.compile(r"[A-Z]\w*[a-z]")  # a name written like that of a class, and not like that of a constant
_PY_WHOLE = re.compile(r"\bglobals\(\)(?!\s*(?:\[|\.))|\bsys\s*\.\s*modules\s*\[\s*__name__\s*\]")
_ENUM_ENTRY = re.compile(r"(?:[{,]|\bcase|@\w+(?:\([^()]*\))?)\s*$")
_ANYTHING = {"Any", "any", "unknown", "object", "Object", "ModuleType"}  # types that say nothing of what a value has
_NO_OPERAND = re.compile(r"\b(?:return|throw|in|is|as|else|if|when|while|val|var|fun|by|do|try|import|package|class|object|interface)$")
_JS_REEXPORT = re.compile(r"\bexport\s+(?:type\s+)?(\*|\{[^{}]*\})\s*from\s*['\"]([^'\"\n]+)['\"]")
_JS_NAMESPACE = re.compile(r"\bexport\s*\*\s*as\s+([\w$]+)\s+from\s*['\"]([^'\"\n]+)['\"]")
_JS_GIVEN = re.compile(r"\bexport\s*\{([^{}]*)\}(?!\s*from\b)")  # what a file exports of what it has a name for
_JS_COMPUTED = re.compile(  # a module loaded by a name that only the program knows, by what is known of its start
    r"(?:\b(?:require|import)\s*\(|\bimport\.meta\.glob\s*(?:<[^()]*>)?\(|\brequire\.context\s*\()\s*(?!(['\"])[^'\"\n*]*\1\s*\))(?:['\"`]([^'\"`\n$*]*))?"
)
_JS_PATH = re.compile(r"(?<![\w$)\]])['\"`]((?:\.{1,2}/|[\w@~#])[^'\"`\s]*/?[^'\"`\s]*)['\"`]")  # a string that may be a module's path or name
_JS_LOADED_BY = re.compile(r"(?:\b(?:from|import)|\b(?:require|import|resolve)(?:Actual)?\s*(?:<[^()]*>\s*)?\(|[mM]ock\w*(?:\.module)?\s*(?:<[^()]*>\s*)?\()\s*$")  # what loads the one after it by name
# The lines of the files that may load a module by such a name, for ripgrep.
_LOADERS = {
    "python": r"\b(import_module|__import__|spec_from_file_location|SourceFileLoader)\s*\(",
    "js": r"\b(require|import)\s*\(\s*([^'\"\s)]|['\"][^'\"]*['\"]\s*\+)|\bimport\.meta\.glob\b|\brequire\.context\b",
}
_JS_EXPORTED = re.compile(r"(?:\bexport\s*(?:default\s*)?|\bmodule\s*\.\s*exports\s*=\s*)\{[^{}]*\}(?!\s*from\b)")
# Classes of Kotlin and what they are besides, for the extensions of the latter.
_ABOVE = {
    "String": {"CharSequence", "Comparable"}, "StringBuilder": {"CharSequence", "Appendable"},
    "List": {"Collection", "Iterable"}, "Set": {"Collection", "Iterable"}, "Collection": {"Iterable"},
    "MutableList": {"List", "MutableCollection", "Collection", "Iterable"}, "ArrayList": {"MutableList", "List", "MutableCollection", "Collection", "Iterable"},
    "MutableSet": {"Set", "MutableCollection", "Collection", "Iterable"}, "MutableMap": {"Map"}, "HashMap": {"MutableMap", "Map"}, "LinkedHashMap": {"MutableMap", "Map"},
    **dict.fromkeys(("Int", "Long", "Short", "Byte", "Float", "Double"), {"Number", "Comparable"}),
    "StateFlow": {"SharedFlow", "Flow"}, "MutableStateFlow": {"StateFlow", "MutableSharedFlow", "SharedFlow", "Flow"}, "SharedFlow": {"Flow"}, "MutableSharedFlow": {"SharedFlow", "Flow"},
}
# A call of Kotlin, or the parameters of a function it declares, from the name on.
_KOTLIN_CALL = re.compile(r"`?[\w$]+`?\s*(?:<[\w\s,.?<>*]*>\s*)?([({])")
# Functions that Kotlin itself declares for its own types and that a project may declare again for another one: ``fun JsonArray?.orEmpty()``.
_KOTLINS_OWN = frozenset(
    "addAll addSuppressed all also any append appendBytes appendElement appendRange appendText appendln apply asCollection asIterable asList asReversed "
    "asSequence associate associateBy associateByTo associateTo associateWith associateWithTo average binarySearch binarySearchBy buffered bufferedReader "
    "bufferedWriter byteInputStream capitalize chunked chunkedSequence clear coerceAtLeast coerceAtMost coerceIn collect collectLatest combine "
    "commonPrefixWith commonSuffixWith compareTo component1 component2 concatToString contains containsAll containsKey containsMatchIn contentEquals "
    "copyInto copyRecursively copyTo count days debounce decapitalize decodeToString deleteRecursively distinct distinctBy distinctUntilChanged downTo drop "
    "dropLast dropLastWhile dropWhile elementAt elementAtOrElse elementAtOrNull encodeToByteArray endsWith fill filter filterIndexed filterIndexedTo "
    "filterIsInstance filterIsInstanceTo filterKeys filterNot filterNotNull filterNotNullTo filterNotTo filterTo filterValues find findAnyOf findLast "
    "findLastAnyOf first firstOrNull flatMap flatMapIndexed flatMapLatest flatMapTo flatten flowOn fold foldIndexed foldRight foldRightIndexed foldTo "
    "forEach forEachIndexed forEachLine format get getOrDefault getOrElse getOrNull getOrPut getValue groupBy groupByTo groupingBy hours ifBlank ifEmpty "
    "indexOf indexOfAny indexOfFirst indexOfLast indices intersect invariantSeparatorsPath invoke isBlank isEmpty isNotBlank isNotEmpty isNullOrBlank "
    "isNullOrEmpty isWhitespace iterator joinTo joinToString last lastIndex lastIndexOf lastIndexOfAny lastOrNull launchIn let lineSequence lines lowercase "
    "map mapIndexed mapIndexedNotNull mapIndexedNotNullTo mapIndexedTo mapKeys mapKeysTo mapNotNull mapNotNullTo mapTo mapValues mapValuesTo matches max "
    "maxBy maxByOrNull maxOrNull maxWith maxWithOrNull microseconds milliseconds min minBy minByOrNull minOrNull minWith minWithOrNull minus minusAssign "
    "minutes nameWithoutExtension nanoseconds none normalize onCompletion onEach onEachIndexed onFailure onStart onSuccess orEmpty padEnd padStart "
    "partition plus plusAssign prependIndent printWriter putAll random randomOrNull rangeTo rangeUntil readBytes readLines readText reader recover reduce "
    "reduceIndexed reduceIndexedOrNull reduceOrNull reduceRight reduceRightIndexed reduceRightIndexedOrNull reduceRightOrNull reduceTo regionMatches "
    "relativeTo relativeToOrNull relativeToOrSelf removeAll removeFirst removeFirstOrNull removeLast removeLastOrNull removePrefix removeRange removeSuffix "
    "removeSurrounding repeat replace replaceAfter replaceAfterLast replaceBefore replaceBeforeLast replaceFirst replaceIndent replaceIndentByMargin "
    "replaceRange requireNoNulls resolve resolveSibling retainAll reverse reversed reversedArray rotateLeft rotateRight run runCatching runningFold "
    "runningFoldIndexed runningReduce runningReduceIndexed scan scanIndexed seconds set setValue shareIn shuffle shuffled single singleOrNull slice "
    "sliceArray sort sortBy sortByDescending sortDescending sortWith sorted sortedArray sortedArrayDescending sortedArrayWith sortedBy sortedByDescending "
    "sortedDescending sortedWith split splitToSequence stackTraceToString startsWith stateIn step subSequence substring substringAfter substringAfterLast "
    "substringBefore substringBeforeLast subtract sum sumBy sumByDouble sumOf take takeIf takeLast takeLastWhile takeUnless takeWhile titlecase to "
    "toBigDecimal toBigDecimalOrNull toBigIntegerOrNull toBoolean toBooleanArray toBooleanStrict toBooleanStrictOrNull toByte toByteArray toByteOrNull "
    "toCharArray toCollection toDouble toDoubleArray toDoubleOrNull toDuration toFloat toFloatArray toFloatOrNull toHashSet toHexString toInt toIntArray "
    "toIntOrNull toList toLong toLongArray toLongOrNull toMap toMutableList toMutableMap toMutableSet toPattern toRegex toSet toShort toShortArray "
    "toShortOrNull toSortedMap toSortedSet toString toTypedArray transform trim trimEnd trimIndent trimMargin trimStart union until unzip uppercase use "
    "useLines walk walkBottomUp walkTopDown windowed windowedSequence withDefault withIndex writeBytes writeText writer zip zipWithNext".split()
)
# Functions of Kotlin that run a block on an object, which has the first word for the block's calls: by what the object is.
_BLOCKS_ON = {
    "buildList": "MutableList", "buildMap": "MutableMap", "buildSet": "MutableSet", "buildString": "StringBuilder",
    **dict.fromkeys(("buildJsonObject", "putJsonObject", "addJsonObject"), "JsonObjectBuilder"), **dict.fromkeys(("buildJsonArray", "putJsonArray", "addJsonArray"), "JsonArrayBuilder"),
    "buildAnnotatedString": "AnnotatedString.Builder", "routing": "Route", "route": "Route", "authenticate": "Route",
    "Canvas": "DrawScope", "drawBehind": "DrawScope", "drawWithContent": "DrawScope",
}
# All that some of those have; the others are known to have more than anybody would list.
_BLOCKS_WITH = {
    "JsonObjectBuilder": {"build", "put", "putAll", "putJsonArray", "putJsonObject"}, "JsonArrayBuilder": {"add", "addAll", "addJsonArray", "addJsonObject", "build"},
    "AnnotatedString.Builder": set("addLink addStringAnnotation addStyle addTtsAnnotation append appendInlineContent appendLine appendRange length pop pushLink pushStringAnnotation "
                                   "pushStyle pushTtsAnnotation toAnnotatedString withAnnotation withLink withStyle".split()),
    "Route": set("accept application attributes authenticate contentType createChild delete environment get handle head header host install intercept localPort method optionalParam options param "
                 "parent patch pluginOrNull port post put resource route sse static staticFiles staticResources webSocket webSocketRaw".split()),
    "DrawScope": set("center clipPath clipRect density drawArc drawCircle drawContent drawContext drawImage drawIntoCanvas drawLayer drawLine drawOutline drawOval drawPath drawPoints drawRect "
                     "drawRoundRect drawText fontScale inset layoutDirection record rotate rotateRad roundToPx scale size toComposeSize toDp toDpSize toIntSize toOffset toPx toSize toSp translate withTransform".split()),
}
# Functions of Kotlin and its libraries that hand a block what it works on, or nothing, besides those that the graph knows.
_PLAIN_BLOCKS = set("catch collect collectLatest execute lazy measureTime measureTimeMillis onClick onCompletion onSuccess onFailure post postDelayed runCatching runOnUiThread submit "
                    "suspendCancellableCoroutine suspendCoroutine synchronized thread use withLock withPermit withReentrantLock".split())
# What the blocks of coroutines, flows and lazy lists of Compose bring in, whatever function they are given to.
_VALUED = "the class has a value of that name that may be called too"
_BROUGHT = "the import may bring in another one of the name"
_BLOCK_METHODS = {"async", "awaitClose", "cancel", "emit", "emitAll", "ensureActive", "item", "items", "itemsIndexed", "launch", "send", "stickyHeader", "trySend", "yield", "yieldAll"}
_LABEL = re.compile(r"\b(this|super|return|break|continue)(?:<[^<>]*>)?@$")
_OVERRIDE = re.compile(r"\boverride\b|@Override\b|@override\b")
# Kotlin calls these by a sign or by a form of the language, not by their name.
_KOTLIN_OPERATORS = re.compile(r"\boperator\b")
_RESERVED = {
    "jvm": set("as break class continue do else false for fun if in interface is null object package return super this throw true try "
               "typealias typeof val var when while abstract case catch default enum extends final finally implements import int long "
               "new private protected public static switch synchronized void".split()),
    "js": set("await break case catch class const continue debugger default delete do else enum export extends false finally for function "
              "if import in instanceof new null return super switch this throw true try typeof var void while with yield let".split()),
    "go": set("break case chan const continue default defer else fallthrough for func go goto if import interface map package range "
              "return select struct switch type var".split()),
}


class _Server:
    """The live globals of the files server, so a patched helper there is seen here too."""

    def __init__(self, namespace):
        self.__dict__["_ns"] = namespace

    def __getattr__(self, name):
        try:
            return self._ns[name]
        except KeyError as missing:
            raise AttributeError(name) from missing


def _module(name, what):
    found = getattr(S, "MODULES", {}).get(name)
    if found is None:
        raise S.ToolError(f"files_rename_symbol needs {what}, which are not installed")
    return found


# ----------------------------------------------------------------------------- the names of a Python file


MAX_STEPS = 8  # names that stand for another, followed one after the other
_FUNCTIONS = (ast.FunctionDef, ast.AsyncFunctionDef, ast.Lambda)
_COMPREHENSIONS = (ast.ListComp, ast.SetComp, ast.DictComp, ast.GeneratorExp)
_THERE = "<there>"  # before (the path of another file, the names of a class as that has them, the class or function of it they stand in)
_PERHAPS = ("?",)  # beside the names of a class: what stands there may be something else, but nothing says so
_ENTERED = "<with>"  # after the names of a class: what a ``with`` statement gives of an object of it


def _one(name):
    return f"{'an' if name[:1] in 'aeiouAEIOU' else 'a'} {name}"


def _own_nodes(node):
    """The nodes of the scope of [node], without what is inside the functions and classes in it (each itself is given)."""
    todo = list(ast.iter_child_nodes(node))
    while todo:
        each = todo.pop()
        yield each
        if not isinstance(each, (*_FUNCTIONS, ast.ClassDef, *_COMPREHENSIONS)):
            todo.extend(ast.iter_child_nodes(each))


@functools.lru_cache(maxsize=64)
def _nodes_of(scope):
    """The same as a list, kept while the names of that scope are asked for."""
    return list(_own_nodes(scope))


def _binds(node, name):
    """Whether the statement or expression [node] gives [name] a value in the scope it stands in, an import aside: what
    one brings in is what the file's imports say it is."""
    if isinstance(node, ast.Name):
        return node.id == name and not isinstance(node.ctx, ast.Load)
    if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef, ast.ExceptHandler)):
        return node.name == name
    if isinstance(node, ast.arg):
        return node.arg == name
    return type(node).__name__ in ("MatchAs", "MatchStar") and node.name == name or type(node).__name__ == "MatchMapping" and node.rest == name


def _brings_in(node, name):
    """Whether the statement [node] imports something as [name]."""
    return isinstance(node, (ast.Import, ast.ImportFrom)) and any((each.asname or each.name) == name for each in node.names)


def _bound(function, name):
    """Whether [name] is a function's own there: a parameter or a local. None where it says nothing of it."""
    return _bound_among(_nodes_of(function), name)


def _bound_among(nodes, name):
    """The same by the [nodes] of the function's scope."""
    shared = next((node for node in nodes if isinstance(node, (ast.Global, ast.Nonlocal)) and name in node.names), None)
    if shared is not None:
        return None if isinstance(shared, ast.Nonlocal) else False
    return True if any(_binds(node, name) for node in nodes) else None


def _given_values(node, names):
    """Those of [names] that the scope of [node] gives a value that may be an object of a class, an import aside: ``log = None``,
    where a library is missing, gives none, but a parameter may be one whatever stands for it where it is not given."""
    own = list(_own_nodes(node)) if names else ()
    return {name for name in names if _gives_among(own, name)}


def _gives_among(nodes, name):
    """The same of one [name], by the [nodes] of the scope."""
    said = [node for node in nodes if isinstance(node, (ast.Assign, ast.AnnAssign)) and isinstance(node.value, (ast.Constant, type(None)))]
    plain = {id(target) for node in said for target in (node.targets if isinstance(node, ast.Assign) else [node.target])}
    return any(_binds(node, name) and id(node) not in plain and not isinstance(getattr(node, "ctx", None), ast.Del) for node in nodes)


def _whose_own(scopes, name):
    """The innermost of [scopes], the functions, the comprehensions and the class body around a place, that has a [name] of its own; None
    where the name is the file's."""
    for each in reversed(scopes):
        if isinstance(each, (*_FUNCTIONS, ast.ClassDef)):
            own = _bound(each, name)
        else:
            own = any(_binds(target, name) for part in each.generators for target in ast.walk(part.target)) or None
        if own is not None:
            return each if own else None
    return None


def _dotted(node):
    """The names of the expression ``a.b.c``, [] for one of another form."""
    names = []
    while isinstance(node, ast.Attribute):
        names.append(node.attr)
        node = node.value
    return [node.id, *reversed(names)] if isinstance(node, ast.Name) else []


def _written_before(node):
    """The names of [node], what a dot follows, as the graph writes a receiver: "super", ``<new>:Report`` for one just made,
    "<text>" for a value written out, "<expr>" for any other that is no name."""
    names = _dotted(node)
    if names:
        return names
    if isinstance(node, ast.Call) and isinstance(node.func, ast.Name) and (node.func.id == "super" or node.func.id[:1].isupper()):
        return ["super" if node.func.id == "super" else f"<new>:{node.func.id}"]
    written = (ast.Constant, ast.JoinedStr, ast.List, ast.Dict, ast.Set, ast.Tuple, ast.ListComp, ast.DictComp, ast.SetComp)
    return ["<text>" if isinstance(node, written) else "<expr>"]


def _type_named(node):
    """The names of the class that the annotation [node] says a value is of, (): ``Report``, ``"lib.Report"``, ``Report | None``."""
    if isinstance(node, ast.Constant) and isinstance(node.value, str) and re.fullmatch(r"\w+(?:\.\w+)*", node.value):
        return tuple(node.value.split("."))
    if isinstance(node, ast.Subscript) and (_dotted(node.value) or [""])[-1] == "Optional":
        return _type_named(node.slice)
    if isinstance(node, ast.BinOp):
        sides = [side for side in (node.left, node.right) if not isinstance(side, ast.Constant) or side.value is not None]
        return _type_named(sides[0]) if len(sides) == 1 else ()
    return tuple(_dotted(node))


def _made_by(node):
    """{the names of what the value [node] is called for, or of the value that it is itself, () for another}: ``Report()``, ``lib.Report``;
    each that it may be, ``Report() if new else old``, and none for None."""
    if isinstance(node, (ast.IfExp, ast.BoolOp)):
        return set().union(*map(_made_by, node.values if isinstance(node, ast.BoolOp) else (node.body, node.orelse)))
    if isinstance(node, ast.Constant) and node.value is None:
        return set()
    return {tuple(_dotted(node.func if isinstance(node, ast.Call) else node))}


def _targets(node):
    """What the assignment [node] gives its value."""
    return node.targets if isinstance(node, ast.Assign) else [node.target]


def _given_by(node):
    """The same as [_made_by] of what the assignment [node] gives, or of what it declares that to be."""
    made = _made_by(node.value) if node.value is not None else set()
    sure = isinstance(node.value, ast.Call) and all(words and words[-1][:1].isupper() for words in made)
    return {_type_named(node.annotation)} if isinstance(node, ast.AnnAssign) and not sure else made


def _said_of_field(owner, name):
    """The same as [_said_of] of the field [name] of the class [owner]: what its body says of it, and what its methods give ``self.name``."""
    said = _said_of(_nodes_of(owner), name)
    for function in (node for node in ast.walk(owner) if isinstance(node, _FUNCTIONS)):
        said |= _given_to_field(_nodes_of(function), name)
    return said - {()} if _declares_field(owner, name) else said


def _declares_field(owner, name):
    """Whether the class [owner] declares what its field [name] is: that holds for what is given to it and says nothing itself."""
    body = [each for each in owner.body if isinstance(each, ast.AnnAssign) and isinstance(each.target, ast.Name) and each.target.id == name]
    own = [each for each in ast.walk(owner) if isinstance(each, ast.AnnAssign) and _is_field(each.target, name)]
    return any(_type_named(each.annotation) for each in [*body, *own])


def _given_to_field(own, name):
    """What a method with the nodes [own] gives the field [name] of its object; () for one that nothing is said of."""
    said, seen = set(), set()
    for node in own:
        targets = [id(each) for each in _targets(node) if _is_field(each, name)] if isinstance(node, (ast.Assign, ast.AnnAssign)) else []
        seen.update(targets)
        for words in _given_by(node) if targets else ():
            said |= _said_of(own, words[0]) if len(words) == 1 and _bound_among(own, words[0]) else {words}
        if isinstance(node, ast.Attribute) and isinstance(node.ctx, ast.Store) and _is_field(node, name) and id(node) not in seen:
            said.add(())
    return said


def _is_field(node, name):
    return _dotted(node) in (["self", name], ["cls", name])


def _said_of(nodes, name):
    """{the names of each class, or of another value, that a scope with the [nodes] says its [name] is of: () for one it says nothing
    of}, a name that the scope imports as it is written there, and a class that it has itself with the line of that."""
    said, seen = set(), set()
    for node in nodes:
        given, places = _said_by(node, name)
        said |= given
        seen.update(places)
        if _brings_in(node, name):
            said.add((name,))
        elif _binds(node, name) and id(node) not in seen and not isinstance(getattr(node, "ctx", None), ast.Del):
            said.add((name, node.lineno) if isinstance(node, ast.ClassDef) else ())
    return said


def _said_by(node, name):
    """({what the statement or the parameters [node] say of [name]}, the places of the name that this is all of)."""
    if isinstance(node, (ast.Assign, ast.AnnAssign, ast.NamedExpr)):
        targets = [id(each) for each in _targets(node) if isinstance(each, ast.Name) and each.id == name]
        return _given_by(node) if targets else set(), targets
    if isinstance(node, ast.withitem):
        return _said_by_with(node) if isinstance(node.optional_vars, ast.Name) and node.optional_vars.id == name else (set(), [])
    if isinstance(node, ast.arguments):
        arg = next((each for each in _parameters(node) if each.arg == name), None)
        return (_said_of_a_parameter(node, arg), [id(arg)]) if arg else (set(), [])
    return set(), []


def _said_by_with(node):
    made = _made_by(node.context_expr) if isinstance(node.context_expr, ast.Call) else {()}
    return {(*words, _ENTERED) if words else () for words in made}, [id(node.optional_vars)]


def _parameters(node):
    return [*node.posonlyargs, *node.args, *node.kwonlyargs, *filter(None, (node.vararg, node.kwarg))]


def _said_of_a_parameter(node, arg):
    """The same of the parameter [arg] of [node]: what it is declared as, or made where none is given."""
    if arg.annotation:
        return {_type_named(arg.annotation)}
    given = [*node.posonlyargs, *node.args]
    stands = next((value for each, value in [*zip(reversed(given), reversed(node.defaults)), *zip(node.kwonlyargs, node.kw_defaults)] if each is arg), None)
    return {*_made_by(stands), ()} if isinstance(stands, ast.Call) else {()}


def _said_in(scope, name):
    return _said_of(_nodes_of(scope), name)


def _is_all_of_it(text, end):
    """Whether what is called at [end] of [text], ``Report(...)`` or ``Report { ... }``, is not only asked for something else: ``Report(...).title``."""
    start = end
    for opens, signs in ((r"\s*(?:<[^()\n]*>)?\s*\(", "()"), (r"[ \t]*(?:<[^(){}\n]*>)?[ \t]*\{", "{}")):  # and what follows the arguments, in Kotlin a function
        opened = re.compile(opens).match(text, end)
        if opened is not None:
            depth, end = 1, opened.end()
            for found in re.compile(f"[{signs}]").finditer(text, end, end + 5_000):
                depth, end = depth + (1 if found.group() == signs[0] else -1), found.end()
                if not depth:
                    break
    if end == start:
        return True
    return re.compile(r"\s*[?!]*\.(?!\s*(?:apply|also)\b)").match(text, end) is None


def _declared_as(lang, text, name):
    """The names of each class that the [text] of Kotlin or Java declares a value [name] as, or gives it an object of."""
    dotted = r"((?:[\w$]+\s*\.\s*)*[A-Z][\w$]*)"
    if lang == "java":
        said = re.findall(rf"(?<![\w$.@]){dotted}\s*(?:<[^;(){{}}]*>)?(?:\s*\.\.\.\s*|\s+)(?:[\w$]+\s*(?:=[^;,]*)?,\s*)*{name}\s*(?=[=;:,)&|]|$)", text, re.MULTILINE)
        made = re.finditer(rf"\bvar\s+{name}\s*=\s*new\s+{dotted}", text)
    else:
        said = re.findall(rf"(?<![\w$.]){name}\s*:\s*{dotted}", text)
        made = re.finditer(rf"\bva[lr]\s+{name}\s*=\s*{dotted}(?=\s*(?:<[^()\n]*>)?\(|[ \t]*\{{)", text)
    said += [found.group(1) for found in made if _is_all_of_it(text, found.end())]
    return {tuple(re.split(r"\s*\.\s*", words)) for words in said}


def _without_what_it_is_given(text, lang):
    """The [text] of a class of Kotlin or Java without the parameters of its constructors that are no values of its objects."""
    if lang == "java":  # a field is in no brackets but those of the class; what a record is given is one
        head, brace, inside = text.partition("{")
        return head + brace + _flat(inside)
    head = re.search(r"\b(?:class|object|interface)\b[^({]*", text)
    if head is None or text[head.end() : head.end() + 1] != "(":
        return text
    depth = 0
    for each in re.finditer(r"[()\[\]{}]", text[head.end() :]):
        depth += 1 if each.group() in "([{" else -1
        if not depth:
            break
    end = head.end() + (each.end() if not depth else 0)
    given = [part for part in re.split(r",(?![^<>]*>)", text[head.end() + 1 : end - 1]) if re.search(r"\bva[lr]\s", part)]
    return f"{text[: head.end()]}({','.join(given)}){text[end:]}"


def _hides(lang, text, name):
    """Whether the [text] of a class or of a file in Kotlin gives a value [name] of its own without saying of which class it is."""
    said = re.finditer(rf"\bva[lr]\s+{name}\b", text) if lang == "kotlin" else ()
    return any(not _says_its_class(text, found.end()) for found in said) or lang == "kotlin" and re.search(rf"\bva[lr]\s*\([^()]*\b{name}\b[^()]*\)", text) is not None


def _says_its_class(text, end):
    """Whether what follows the name of a value of Kotlin or Java at [end] of [text] says of which class it is: ``: Log``, ``= Log()``."""
    said = re.compile(r"\s*(?::\s*(?:[\w$]+\s*\.\s*)*[A-Z]|=\s*(?:new\s+)?((?:[\w$]+\s*\.\s*)*[A-Z][\w$]*)(?=\s*(?:<[^()\n]*>)?\(|[ \t]*\{))").match(text, end)
    return said is not None and (said.group(1) is None or _is_all_of_it(text, said.end()))


# What gives the object itself fields whose names it does not say, by the language.
_FILLS_ITSELF = {
    "python": re.compile(r"\bsetattr(?:__)?\s*\(\s*(?:self|cls)\s*,\s*(?!['\"])|\b(?:self\s*\.\s*__dict__|vars\s*\(\s*self\s*\))\s*(?:\.\s*update\b|\[|\|?=(?!=))"),
    "js": re.compile(r"\bObject\s*\.\s*(?:assign|definePropert\w+)\s*\(\s*this\b|\bthis\s*\[[^\]\n]+\]\s*=(?!=)"),
}
_FILLS_THE_FILE = re.compile(r"\bglobals\s*\(\s*\)\s*(?:\[|\.\s*(?:update|setdefault|__setitem__)\b|\|=)|\bsetattr\s*\(\s*sys\s*\.\s*modules\b")  # the same of a file of Python
_OF_THIS = r"(?<![\w$.#])((?:(?:self|cls|this)\s*\.\s*#?)?[\w$]+)"  # a value by its name, or a field of the object itself
# What asks of which class a value is, by the language: the value, and the class or several of them.
_ASKS_ITS_CLASS = {
    "python": re.compile(rf"\bisinstance\s*\(\s*{_OF_THIS}\s*,\s*([^()\n]+|\([^()]*\))\s*\)|\btype\s*\(\s*{_OF_THIS}\s*\)\s*(?:is|==)\s*([\w.]+)"),
    "js": re.compile(rf"{_OF_THIS}\s+instanceof\s+([\w$.]+)"),
    "kotlin": re.compile(rf"{_OF_THIS}\s+(?:!?is|as)\s+([\w.]+)"),
}
# What asks it once for several answers, and each of those: the names of the class that the value is of there.
_CHOOSES_BY_CLASS = {
    "python": (re.compile(rf"^[ \t]*match\s+{_OF_THIS}\s*:", re.MULTILINE), re.compile(r"^[ \t]*case\b[ \t]*([^\n]*)", re.MULTILINE)),
    "kotlin": (re.compile(rf"\bwhen\s*\(\s*{_OF_THIS}\s*\)\s*\{{"), re.compile(r"(?:^|[{,;}\n])\s*!?is\s+([\w.]+)")),
}
_BLOCKS_OF_A_VALUE = ("apply", "run", "with")


# What gives code of Kotlin another ``this``: ``fun <T : Holder> T.run()``, ``val Holder.size``, ``val run: Holder.() -> Int = {``.
_KOTLIN_ON = re.compile(r"\b(?:fun|va[lr])\s+(?:<([^()=]*)>\s*)?((?:[\w$]+\.)*[\w$]+)(?:<[^()=]*>)?\??\.(?:[\w$]+|`[^`\n]+`|(?=\())\s*(?:[(:=]|(?:get|by)\b|$)")
_KOTLIN_BLOCK_ON = re.compile(r"\bva[lr]\s+\w+\s*:\s*\(*\s*(?:suspend\s+)?((?:[\w$]+\.)*[\w$]+)(?:<[^()=]*>)?\??\s*\.\s*\([^()]*\)\s*->")


_KOTLIN_NONE_ELSE = r"(?:(?!\b(?:fun|va[lr]|init|class)\b)[^=])*"  # the rest of a declaration of Kotlin, up to its block


def _runs_its_code_on(head):
    """The names of the class that the declaration with the line [head] of Kotlin runs its own code on, None for none."""
    found = _KOTLIN_ON.search(head) or _KOTLIN_BLOCK_ON.search(head)
    if found is None:
        return None
    bound = re.search(rf"\b{re.escape(found.group(found.lastindex))}\s*:\s*([\w$.]+)", found.group(1) or "") if found.re is _KOTLIN_ON else None
    return _words_of(bound.group(1) if bound else found.group(found.lastindex))


_CALLED_NEVER = r"(?:kotlin\.)?(?:Int|Long|Short|Byte|Float|Double|Boolean|Char|String|U(?:Int|Long|Short|Byte)|CharSequence|Number|Unit)\b|(?:kotlin\.collections\.)?(?:Mutable)?(?:List|Set|Map|Collection)\s*<"
_CALLED_VALUES = (  # (what a declaration of Kotlin has after the name of its value, whether a call may mean that)
    (re.compile(r"\s*:(?:[^={]|\{[^}]*\})*->"), True),
    (re.compile(rf"\s*:\s*(?:{_CALLED_NEVER})(?:[^={{(]*)(?:=|$|\b[gs]et\b|\bby\b|//|/\*|@)"), False),
    (re.compile(r"\s*=\s*(?:\{|fun\b|[\w.]*::)"), True),
    (re.compile(r"\s*=\s*(?:-?\d[\w.]*|\"(?:[^\"\\\n]|\\.)*\"|'[^'\n]+'|true|false)\s*$"), False),
)


def _is_called_value(text, name):
    """Whether the value [name] that the Kotlin [text] declares is one that is called, ``val save: (Int) -> Int``; None where that is not seen."""
    found = re.search(rf"`?(?<![\w$]){re.escape(name)}(?![\w$])`?", text)
    rest = text[found.end() :] if found else ""
    return next((called for form, called in _CALLED_VALUES if form.match(rest)), None)


def _place_of(file, site):
    """The place of the name of the use [site] in its [file]."""
    return site["offset"] if "offset" in site else file.offset(site["line"], site["at"])


def _objects_at(file, at):
    """[the name of a class, in its parts] of the objects that the place [at] of a file of Kotlin runs on besides those of the classes around
    it: what an extension is of, ``fun Draft.write()``, and what the objects without a name around it stand on."""
    extended = _extended_by(file.heads_around(at))
    return [*([extended] if extended else []), *(words for made in file.kotlin_objects_around(at) for words in made)]


def _count_of_values(file, at):
    """How many values the call of Kotlin whose name begins at [at] gives, a block after its brackets among them; None for no call."""
    called = _KOTLIN_CALL.match(file.masked, at)
    if called is None:
        return None
    if called.group(1) == "{":
        return 1
    opened = called.start(1)
    closed = file.closed_at(opened)
    block = re.compile(r"[ \t]*\{").match(file.masked, closed + 1) is not None
    given = file.text[opened + 1 : closed].rstrip()
    return bool(given) + _flat(re.sub(r"(?<=\w)<[\w\s,.?*<>]*>(?=\()", "", file.masked[opened + 1 : closed])).count(",") - given.endswith(",") + block


def _extended_by(heads):
    """The names of the class that the function of Kotlin with one of the [heads], from the inside out, is an extension of; None for none."""
    for head in heads:
        words = _runs_its_code_on(head)
        if words or re.search(r"\b(?:class|interface)\b|\bobject\s+\w", head):
            return words
    return None


def _asked_classes(file):
    """[(a value, the names of a class, where it is)] of each place of the [file] that asks whether the one is of the other."""
    code, found = file.masked, []
    asks = _ASKS_ITS_CLASS.get(file.lang) or _ASKS_ITS_CLASS["js"]
    for each in asks.finditer(code) if file.lang != "java" else ():
        value, classes = [part for part in each.groups() if part]
        found += [(value, words, each.start()) for words in _classes_in(classes)]
    chooses, answer = _CHOOSES_BY_CLASS.get(file.lang, (None, None))
    starts = list(chooses.finditer(code)) if chooses else []
    for at, start in enumerate(starts):
        end = file.brackets.closes.get(start.end() - 1, len(code)) if file.lang == "kotlin" else starts[at + 1].start() if at + 1 < len(starts) else len(code)
        found += [(start.group(1), words, each.start()) for each in answer.finditer(code, start.end() - 1, end) for words in _classes_in(each.group(1))]
    return [(re.sub(r"[\s#]", "", value), words, place) for value, words, place in found]


def _classes_in(code):
    """The names of each class in [code]: ``(lib.Log, Other)``, ``Log() | Other()``."""
    return [tuple(each.split(".")) for each in re.findall(r"(?<![\w$.])(?:[\w$]+\.)*[A-Z][\w$]*", code)]


def _handed_to(called, before, given):
    """The Kotlin code of the value that the function [called] runs its block on, one of _BLOCKS_OF_A_VALUE."""
    return given.strip() if called == "with" else re.sub(r"\s*\??\.\s*$", "", before)


def _makes_its_own(value):
    """Whether [value], what ``self`` is given in a class of Python, is an object of that: ``cls()``, ``super().__new__(cls)``."""
    if not isinstance(value, ast.Call):
        return False
    made = value.func
    return isinstance(made, ast.Name) and made.id == "cls" or isinstance(made, ast.Attribute) and made.attr in ("__new__", "__class__")


class _PythonNames(ast.NodeVisitor):
    """
    What each place of [name] in a Python file is, by the standard library's parser: (line, byte column) -> (role,
    whether [new] is a local there, the class around it). The roles: "name", the file's or a builtin; "local", a function's
    own; "class", a name that the class body it stands in has given a value by then; "attr", what follows a dot; "from", what a ``from`` line imports;
    "all", a string of ``__all__``; "none", a keyword argument, a module's name or an alias. What it does not hold is no name
    to the parser, or one whose place it does not tell.
    """

    def __init__(self, text, name, new):
        self.name, self.new = name, new
        self.lines = text.split("\n")
        self.at = {}
        self.modules = {}  # (line, column) of a "from" -> the module as written
        self.given_as = {}  # the same place -> the name it is given there: "" for none, and "=" for the place that gives it the same one
        self.mixed = set()  # those of them in a function that has a value of its own under the name as well
        self.brings = {}  # name -> {the function it is imported in, see [within]: [(module, what it is there), ...]}
        self.within = ()  # that function, of what is being read, after those around it; none for the file
        self.shared = {}  # the names it gives to others by ``global`` or ``nonlocal`` -> the function that has them, as in [brings]
        self.handed = set()  # (name, the function as in [brings]) where one inside gives that function's name a value
        self.given_inside = {}  # (name, the id of that function, None for the file) -> [(what is around the one that gives it, what it says of it)]
        self.inside = {}  # (line, column) -> the function that what stands there is read in
        self.before = {}  # (line, column) of an "attr" -> the names before the dot, see _written_before
        self.made = {}  # the same place -> the names called for the object before the dot: ``lib.Report().name``
        self.scopes = {}  # the same place -> the functions and comprehensions around it, and the class body it stands right in, see _is_own
        self.owners = {}  # the same place -> the class around it, None for none
        self.owner = None
        self.methods = set()  # the ids of the functions that stand right in a class
        self.others = set()  # the same places where ``self`` or ``cls`` is what a function that is no method is given
        self.told = {}  # (the scope, a name) -> what it says of it, see _said_of
        self.open_scopes = ()
        self.has_new = False  # whether the file uses [new] for something no function of it has for itself
        self.local = {name: False, new: False}
        self.in_class = False
        self.given = False  # whether the class body being read has given [name] a value so far
        self.around = ()  # the classes and functions around, by name
        either = re.compile(rf"(?<!\w)(?:{re.escape(name)}|{re.escape(new)})(?!\w)")
        # The only lines there is something on, or that give all of the file what a function imports.
        shares = _PY_SHARED.search(text) is not None
        self.rows = [number for number, line in enumerate(self.lines, 1) if either.search(line) or shares and _PY_SHARED.search(line)]
        self.tree = tree = ast.parse(text)
        self.visit(tree)
        # What the file gives a value at its top besides what it imports, of the names that something after a dot is asked of.
        asked = {names[0] for names in self.before.values()}
        self.valued = _given_values(tree, asked) | {name for name, within in self.handed if not within}

    def classes_at(self, place):
        """What may be the class of the object before the dot at [place], each by its names from the first one of the file on:
        that called for it, ``lib.Report().go()``, itself, ``Report.go``, or what the scope of its name says it is; () for one that
        nothing says anything of, and none at all for what is no name."""
        made, around = self.made.get(place), self.scopes.get(place, ())
        words = tuple(made or self.before.get(place) or ("<expr>",))
        if words[0].startswith("<"):
            return set()
        if place in self.others:
            return {()}
        if words[0] in ("self", "cls"):
            return self._told(self.owners[place], words[1], _said_of_field) if len(words) == 2 and not made and self.owners.get(place) else set()
        if len(words) == 1 and not made:
            return self._said_near(around, words[0])
        ways = self._ways(around, words)
        return ways if made or ways != {()} else set()

    def held_at(self, place):
        """("field", its name) for an object that a field of ``self`` holds which nothing declares the type of, ("file", its name) for one
        that a name of the file does, and (None, "")."""
        words, around = self.made.get(place) and () or self.before.get(place) or (), self.scopes.get(place, ())
        if len(words) == 2 and words[0] in ("self", "cls") and self.owners.get(place):
            return (None, "") if _declares_field(self.owners[place], words[1]) else ("field", words[1])
        return ("file", words[0]) if len(words) == 1 and _whose_own(around, words[0]) is None else (None, "")

    def of_field(self, called, first, last, name):
        """(what the class [called] that lines [first] to [last] have says of its field [name], as [classes_at] has it; whether it declares that)."""
        owners = [each for each in ast.walk(self.tree) if isinstance(each, ast.ClassDef) and each.name == called and first <= each.lineno <= last]
        return (self._told(owners[0], name, _said_of_field), _declares_field(owners[0], name)) if owners else ({()}, False)

    def _said_near(self, around, name):
        """What the scope of [name] in the functions [around] says that it is of, by the names of each class as the file has them."""
        found = set()
        for place, each in self._values(_whose_own(around, name), name, around):
            found |= {each} if each[:1] == (name,) else self._ways(place, each)
        return found or {(name,)}

    def _values(self, scope, name, around):
        """(what is around it, its words) of all that is said of the [name] of [scope], one of those [around] or None for the file, there
        and where a function inside gives it a value."""
        said = [(around if scope else (), each) for each in self._told(scope or self.tree, name, _said_in)]
        return said + self.given_inside.get((name, id(scope) if scope else None), [])

    def _ways(self, around, words):
        """[words] of a place in the functions [around] as the file has them, each way that the first of them is another name for."""
        found, todo, seen = set(), [(around, words)], set()
        while todo:
            place, words = todo.pop()
            scope = _whose_own(place, words[0]) if words else None
            if scope is None or any(isinstance(word, int) for word in words) or len(words) > MAX_STEPS:
                found.add(words if len(words) <= MAX_STEPS else ())
                continue
            for inside, each in self._values(scope, words[0], place):
                if each[:1] == words[:1]:  # a class or an import of that scope
                    found.add(each if len(words) == 1 else (*each, *words[1:]) if words[1:] == (_ENTERED,) else () if isinstance(each[-1], int) else words)
                    continue
                state = inside, (*each, *words[1:]) if each else ()
                if (tuple(map(id, inside)), state[1]) not in seen:
                    seen.add((tuple(map(id, inside)), state[1]))
                    todo.append(state)
        return found

    def _told(self, scope, name, reads):
        """What [reads] says of the [name] of [scope], read once."""
        if (id(scope), name) not in self.told:
            self.told[id(scope), name] = reads(scope, name)
        return self.told[id(scope), name]

    def visit(self, node):
        """Reads [node], or of a statement without either name only what it imports, and of a function or a class nothing."""
        if not isinstance(node, ast.stmt) or isinstance(node, (ast.Import, ast.ImportFrom)) or self._has_either(node):
            super().visit(node)
        elif not isinstance(node, (*_FUNCTIONS, ast.ClassDef)) and (hasattr(node, "body") or hasattr(node, "cases")):
            for each in ast.iter_child_nodes(node):
                if not isinstance(each, ast.expr):
                    self.visit(each)

    def _has_either(self, node):
        first = min([node.lineno, *(each.lineno for each in getattr(node, "decorator_list", ()))])
        at = bisect.bisect_left(self.rows, first)
        return at < len(self.rows) and self.rows[at] <= node.end_lineno

    def _put(self, line, column, role):
        self.at[line, column] = (role, self.local[self.new], ".".join(self.around))
        self.inside[line, column] = self.within

    def _role(self, gives=False):
        """What the name is where it stands, or where the class body it stands in [gives] it a value."""
        self.given = self.given or gives
        return "local" if self.local[self.name] else "class" if self.in_class and self.given else "name"

    def _inside(self, nodes, bound, in_class=False):
        before = (dict(self.local), self.in_class, self.given)
        self.local.update({name: value for name, value in bound.items() if value is not None})
        self.in_class, self.given = in_class, self.given and in_class == self.in_class
        for node in nodes:
            self.visit(node)
        self.local, self.in_class, self.given = before

    def _function(self, node):
        outside = [*getattr(node, "decorator_list", ()), *node.args.defaults, *filter(None, node.args.kw_defaults)]
        given = [arg for arg in ast.walk(node.args) if isinstance(arg, ast.arg)]
        for each in outside:
            self.visit(each)
        for each in [*(arg.annotation for arg in given), getattr(node, "returns", None)]:
            self._annotation(each)
        for arg in given:
            if arg.arg == self.name:
                self._put(arg.lineno, arg.col_offset, "local")
        body = node.body if isinstance(node.body, list) else [node.body]
        outer, own = (self.within, self.shared, self.open_scopes), list(_own_nodes(node))
        self.shared = self._shared_by(node, own)
        self.within, self.open_scopes = (*self.within, node), (*self._seen_inside(), node)
        self._within(node, body, {name: _bound_among(own, name) for name in self.local})
        self.within, self.shared, self.open_scopes = outer
        self.given = self.given or getattr(node, "name", "") == self.name

    def _seen_inside(self):
        """The scopes around that a function or a comprehension sees: not the body of the class it stands in."""
        return tuple(each for each in self.open_scopes if not isinstance(each, ast.ClassDef))

    def _shared_by(self, node, own):
        """The names that the function [node] with the nodes [own] shares with one around it or with the file, see [shared]."""
        found = {name: self._whose(name) if isinstance(each, ast.Nonlocal) else () for each in own if isinstance(each, (ast.Global, ast.Nonlocal)) for name in each.names}
        for name, whose in found.items():
            if _gives_among(own, name):
                self.handed.add((name, whose))
                given = self.given_inside.setdefault((name, id(whose[-1]) if whose else None), [])
                given += [((*self._seen_inside(), node), words) for words in _said_of(own, name)]
        return found

    def _within(self, node, body, bound, in_class=False):
        before = self.around
        self.around = (*before, getattr(node, "name", "<lambda>"))
        self._inside(body, bound, in_class)
        self.around = before

    visit_FunctionDef = visit_AsyncFunctionDef = visit_Lambda = _function

    def visit_ClassDef(self, node):
        for each in [*node.decorator_list, *node.bases, *node.keywords]:
            self.visit(each)
        outer, owner, self.owner, scopes = (self.in_class, self.given), self.owner, node, self.open_scopes
        self.methods |= {id(each) for each in _own_nodes(node) if isinstance(each, _FUNCTIONS)}
        self.in_class = False  # so that what this class gives the name is told from what the one around it does
        self.open_scopes = (*self._seen_inside(), node)
        self._within(node, node.body, {}, any(_binds(each, self.name) or _brings_in(each, self.name) for each in _own_nodes(node)))
        self.in_class, self.given, self.owner, self.open_scopes = outer[0], outer[1] or node.name == self.name, owner, scopes

    def _comprehension(self, node):
        targets = [each for part in node.generators for each in ast.walk(part.target)]
        first = node.generators[0]
        self.visit(first.iter)  # what it goes through first is read before any of its names has a value
        outer, self.open_scopes = self.open_scopes, (*self._seen_inside(), node)
        nodes = [each for each in ast.iter_child_nodes(node) if each is not first]
        self._inside([first.target, *first.ifs, *nodes], {name: any(_binds(each, name) for each in targets) or None for name in self.local}, self.in_class)
        self.open_scopes = outer

    visit_ListComp = visit_SetComp = visit_DictComp = visit_GeneratorExp = _comprehension

    def _annotation(self, node):
        """An annotation, with the names in one written as a string."""
        if node is None:
            return
        self.visit(node)
        self._named_in(node)

    def _named_in(self, node):
        """The names in what is written as a string in [node] and names a type."""
        for each in ast.walk(node):
            if isinstance(each, ast.Constant) and isinstance(each.value, str) and each.lineno == each.end_lineno:
                for found in re.finditer(rf"(?<![\w.])((?:\w+\.)*){re.escape(self.name)}(?!\w)", each.value):
                    # One quote before the text, as an annotation is written; one written with more is not found.
                    place = each.lineno, each.col_offset + 1 + len(each.value[: found.end(1)].encode())
                    self._put(*place, "attr" if found.group(1) else self._role())
                    if found.group(1):
                        self.before[place] = found.group(1).split(".")[:-1]

    def visit_Call(self, node):
        """``cast("Name", it)`` and ``TypeVar("T", bound="Name")`` name a type as an annotation does."""
        called = (_dotted(node.func) or [""])[-1]
        for each in node.args[:1] if called == "cast" else [*node.args[1:], *(each.value for each in node.keywords)] if called == "TypeVar" else ():
            self._named_in(each)
        self.generic_visit(node)

    def visit_AnnAssign(self, node):
        self._annotation(node.annotation)
        given = self.given
        for each in filter(None, (node.value, node.target)):
            self.visit(each)
        self.given = self.given if node.value is not None else given  # ``name: int`` gives it none

    def visit_Name(self, node):
        if node.id == self.name:
            self._put(node.lineno, node.col_offset, self._role(not isinstance(node.ctx, ast.Load)))
        self.has_new = self.has_new or node.id == self.new and not self.local[self.new]

    def visit_Attribute(self, node):
        if node.attr == self.name:
            place = node.end_lineno, node.end_col_offset - len(self.name.encode())
            self._put(*place, "attr")
            self.before[place], self.scopes[place] = _written_before(node.value), self.open_scopes
            self.made[place] = _dotted(node.value.func) if isinstance(node.value, ast.Call) else []
            self.owners[place] = self.owner
            first = next(iter(self.made[place] or self.before[place]), "")
            if first in ("self", "cls") and self._is_anothers(first):
                self.others.add(place)
        self.visit(node.value)

    def _is_anothers(self, name):
        """Whether [name], ``self``, is not the object of the class around: ``def fake(self): ...`` in a method, for another class."""
        for function in reversed(self.within):
            own = list(_own_nodes(function))
            gives = [each for each in own if _binds(each, name)]
            if gives:
                given = {id(each) for each in gives if isinstance(each, ast.arg)}
                made = {id(target) for each in own if isinstance(each, ast.Assign) and _makes_its_own(each.value) for target in each.targets}
                return bool(given) and id(function) not in self.methods or any(id(each) not in given | made for each in gives)
        return False

    def visit_keyword(self, node):
        if node.arg == self.name:
            self._put(node.lineno, node.col_offset, "none")
        self.visit(node.value)

    def visit_Import(self, node):
        for alias in node.names:
            before = 0
            for part in alias.name.split("."):
                if part == self.name:
                    self._put(alias.lineno, alias.col_offset + before, "none")
                before += len(part.encode()) + 1
            self._alias(alias)
            top = alias.name.partition(".")[0]
            self._brings(alias.asname or top, alias.name if alias.asname else top, "")

    def _brings(self, name, module, what):
        self.brings.setdefault(name, {}).setdefault(self.shared.get(name, self.within), []).append((module, what))

    def _whose(self, name):
        """The function around the one being entered that has the [name] which that calls ``nonlocal``."""
        owner = _whose_own(self.within, name)
        return self.within[: self.within.index(owner) + 1] if owner else self.within

    def brought(self, name, place):
        """(the function around [place] that imports [name] for itself, None for the file, what it imports it from)."""
        held, around = self.brings.get(name, {}), self.inside.get(place, ())
        within = next((around[:count] for count in range(len(around), 0, -1) if around[:count] in held), ())
        return within[-1] if within else None, list(dict.fromkeys(held.get(within, ())))

    def _alias(self, alias):
        if alias.asname == self.name:
            self._put(alias.end_lineno, alias.end_col_offset - len(self.name.encode()), "none")

    def visit_ImportFrom(self, node):
        module = "." * node.level + (node.module or "")
        for alias in node.names:
            self._alias(alias)
            self._brings(alias.asname or alias.name, module, alias.name)
            self.given = self.given or (alias.asname or alias.name) == self.name
            if alias.name != self.name:
                continue
            places = [(alias.lineno, alias.col_offset)]
            if alias.asname == self.name:  # ``import render as render`` hands the name on: both are its name
                places.append((alias.end_lineno, alias.end_col_offset - len(self.name.encode())))
            for place in places:
                self._put(*place, "from")
                self.modules[place] = module
                self.given_as[place] = "=" if place != places[0] else alias.asname or ""
                if self.local[self.name] or self.in_class:
                    self.mixed.add(place)

    def _scoped(self, node):
        """The names after ``global`` or ``nonlocal``, whose places the parser does not tell."""
        if self.name in node.names:
            line = self.lines[node.lineno - 1]
            found = re.search(rf"(?<!\w){re.escape(self.name)}(?!\w)", line)
            if found:
                self._put(node.lineno, len(line[: found.start()].encode()), self._role())

    visit_Global = visit_Nonlocal = _scoped

    def _assigned(self, node):
        targets = node.targets if isinstance(node, ast.Assign) else [node.target]
        if any(isinstance(each, ast.Name) and each.id == "__all__" for each in targets):
            for each in ast.walk(node.value):
                if isinstance(each, ast.Constant) and each.value == self.name:
                    self._put(each.lineno, each.col_offset + 1, "all")
        for each in (node.value, *targets):  # what is on the right is read before the name has its new value
            self.visit(each)

    visit_Assign = visit_AugAssign = _assigned


# ----------------------------------------------------------------------------- the values in a function of Kotlin or Java


_SAME_AS = "="  # before the name of another value, which one is given: ``val target = backend``
_JVM_WORDS = r"(?:[\w$]+\s*\.\s*)*[A-Z][\w$]*"
_JVM_BEFORE = r"(?:^|[(,;])\s*(?:(?:final|vararg|noinline|crossinline|private|protected|public|internal|override|va[lr])\s+|@[\w.:]+\s*(?:\(\s*\)\s*|\s))*"
_JVM_TYPED = rf"(?:({_JVM_WORDS})(?:<[^;(){{}}]*>)?((?:\s*\[\s*\]|\s*\.\.\.)*)|var|boolean|byte|char|double|float|int|long|short)"  # what is before the name that Java declares
_JVM_OF_TYPES = re.compile(r"<(?:[^<>;={}]|->|<(?:[^<>;={}]|->|<[^<>;={}]*>)*>)*>")
_CONSTANT = re.compile(r"[A-Z][A-Z\d_$]*")
_AN_OBJECT = re.compile(r"\bnew\s+[\w$.]+\s*(?:<[^()]*>)?\s*\(|\bobject\s*[:{]")  # what may start an object without a name in Java or Kotlin
_KOTLIN_MODIFIER = r"(?:@[\w.:]+(?:\([^()\n]*\))?|public|private|protected|internal|open|abstract|final|sealed|data|enum|annotation|inner|value|inline|noinline|crossinline|override|lateinit|const|suspend|operator|infix|tailrec|external|expect|actual|companion|fun)"
_KOTLIN_MARKS = re.compile(rf"\s*(?:{_KOTLIN_MODIFIER}\s*)+")  # a line of nothing but modifiers and annotations
_KOTLIN_DECLARES = re.compile(rf"(?:^|(?<=[;{{}}]))([ \t]*)((?:{_KOTLIN_MODIFIER}\s+)*)(fun|va[lr]|init|constructor|(?:class|interface|typealias)(?=\s+[\w`])|object(?=\s+\w)|(?<=companion )object)\b", re.MULTILINE)
_KOTLIN_TYPES = ("class", "interface", "object")
_KOTLIN_OBJECT = re.compile(rf"\bobject\s*(?::({_KOTLIN_NONE_ELSE}))?$")
_JAVA_OF_TYPES = re.compile(r"<(?:[^<>;={}&|]|<(?:[^<>;={}&|]|<[^<>;={}&|]*>)*>)*>")
_JAVA_SIGNS = re.compile(r"&&|\|\||->|::|[=!<>]=|[?:,;=&|^]")
_JVM_DECLARES = re.compile(r"\b(?:va[lr]|fun|class|object|interface|init|constructor|get|set|typealias|companion|override|abstract|public|private|protected|internal)\b")
_JVM_GOES_ON = r"[.?:&|+*/<=>,)\]-]|else\b|as\b|is\b"  # what a line begins with that goes on with the statement above it


class _JvmValues:
    """What the values that the functions of a Kotlin or Java [file] have for themselves are of, by its text: the names of classes as
    [_PythonNames.classes_at] has them, or (_SAME_AS, the name of another value)."""

    def __init__(self, file):
        self.text, self.brackets, self.kotlin = file.masked, file.brackets, file.lang == "kotlin"
        self.flats = {}  # where a bracket opens -> what is inside, see _flat

    def of(self, name, at, first, has_one):
        """What the innermost block, lambda or function around [at] that has a value [name] says it is of; None where only the class whose
        declaration begins at [first] may have it, or the file for 0. _PERHAPS where an object without a name that is in between may have
        one, by [has_one] of the names of what it stands on."""
        here = at
        while True:
            opened = self.brackets.around(here)
            outer = opened < first or self.brackets.outer.get(opened, -1) < first and first > 0
            said = self._right_in(name, max(opened, -1), here, outer)
            if said is None and not outer and self.text[opened] == "{":
                said = self._of_a_head(name, opened)
                stands = self._stands_on(opened) if said is None else ()
                said = {_PERHAPS} if stands and has_one(stands) else said
            if said is not None or outer or opened < 0:
                return said
            here = opened

    def _inside(self, opened):
        """What the bracket at [opened] holds, or the file for -1, see _flat."""
        if opened not in self.flats:
            self.flats[opened] = _flat(self.text[opened + 1 : self.brackets.closes.get(opened, len(self.text))])
        return self.flats[opened]

    def _before(self, opened):
        """(what stands before the bracket at [opened] in the one around it, see _flat, where that begins in the file)."""
        around = self.brackets.outer.get(opened, -1)
        low = max(around + 1, opened - 3_000)
        return self._inside(around)[low - around - 1 : opened - around - 1], low

    def _has_word(self, name, start, end):
        return re.compile(rf"(?<![\w$.]){name}(?![\w$])").search(self.text, start, end) is not None

    def _right_in(self, name, opened, here, outer):
        """What the code from the bracket at [opened] on says of [name] before [here], what is in the brackets between them left out: a
        value of the block, unless that is the class or the file, an [outer] one; a loop; an expression that a function gives."""
        start, before = opened + 1, self._inside(opened)[: here - opened - 1]
        last = max(before.rfind(";"), before.rfind("}")) + 1
        for sign in reversed(list(re.compile(r"->|\bfor\s*\(\s*\)|\bfun\b(?:(?!\bfun\b)[^;{}=])*=(?!=)").finditer(before, last))):
            said = self._given_by(name, start, sign) if self._goes_on_to(before, sign.end(), here) else None
            if said is not None:
                return said
        if not outer:
            for found in reversed(list(re.finditer(rf"(?<![\w$.]){name}(?![\w$])", before))):
                said = self._declared(name, start + found.start(), before[: found.start()])
                if said is not None:  # in what gives it a value, ``val log = given ?: return log.go()``, it is one of further out
                    return {()} if self.kotlin and self._goes_on_to(before, found.end(), here) else said
            if self.kotlin and any(self._has_word(name, start + each.end(), self.brackets.closes.get(start + each.end() - 1, here)) for each in re.finditer(r"\bva[lr]\s*\(", before)):
                return {()}
        return self._of_an_own_default(name, opened) if self.kotlin else self._of_a_pattern(name, opened, here)

    def _given_by(self, name, start, sign):
        """What [sign], an arrow, a loop or the head of a function that is an expression, in the code that begins at [start], gives [name]."""
        if sign.group() == "->":
            return self._of_an_arrow(name, start + sign.start())
        given = len(sign.group()) - 1 if sign.group().startswith("for") else _given_to_a_function(sign.group()[:-1])
        return self._in_brackets(name, start + sign.start() + given) if given >= 0 else None

    def _goes_on_to(self, before, start, here):
        """Whether the statement that goes on at [start] of [before], the code up to [here], goes on to there, in the same thing of a list."""
        rest = before[start:]
        for types in list(_JVM_OF_TYPES.finditer(rest)) if "," in rest else ():  # the comma in ``mapOf<String, Log>(``
            follows = rest[types.end() :].lstrip()[:1] or self.text[here]
            if follows in "({:" or rest[types.start() - 1 : types.start()] == ".":
                rest = rest[: types.start()] + " " * len(types.group()) + rest[types.end() :]
        if not self.kotlin and _choices(rest)[0] >= 0:
            return False
        for found in re.finditer(r"[;,]|\n", rest):
            if found.group() != "\n" or re.search(r"[\w$)\]}!]\s*$", rest[: found.start()]) and not re.compile(rf"\s*(?:{_JVM_GOES_ON}|$)").match(rest, found.end()):
                return False
        return True

    def _of_an_own_default(self, name, opened):
        """The parameter [name] of the function of Kotlin whose parameters open at [opened], for what one of them is where it is not given:
        ``fun run(log: Log, n: Int = log.size)``."""
        if opened < 0 or self.text[opened] != "(" or not re.search(r"\bfun\b[^;{}=]*[\w`]\s*$|\b(?:constructor|fun)\s*$", self._before(opened)[0][-600:]):
            return None
        return self._in_brackets(name, self.brackets.closes.get(opened, len(self.text)))

    def _of_a_pattern(self, name, opened, here):
        """The same of the patterns of Java in the bracket at [opened]: one goes past its own statement only where that is denied, as in
        ``if (!(it instanceof Log log)) return;``."""
        doubt = None
        for words, at, end in reversed(self._patterns(name, max(opened + 1, here - 3_000), here)):
            ended = re.compile(r"[;{}]").search(self.text, end, here) is not None
            if not self._is_right_in(at, opened):
                continue
            reaches = not ended if self.text.startswith("case", at) else self._reaches(at, end, here, ended)
            if reaches:
                return {words}
            doubt = {()} if reaches is None else doubt
        return doubt

    def _is_right_in(self, at, opened):
        """Whether only round brackets are between the place [at] and the bracket at [opened]."""
        around = self.brackets.around(at)
        while around > opened and self.text[around] == "(":
            around = self.brackets.outer[around]
        return around == opened

    def _reaches(self, at, end, here, ended):
        """Whether what the pattern from [at] to [end] gives a name has it at [here] too, None where that is not told; [ended]: whether
        a statement ends in between."""
        there, holds, head = self._follows(at, end, here)
        if there is not None:
            return there or (False if ended else None)
        if head < 0 or holds is None:
            return False if ended else None
        if not re.search(r"\b(?:if|while)\s*$", self.text[max(0, head - 20) : head]):
            return False if ended else None
        if ended:  # past what is done where the condition holds
            return False if holds else self._leaves(at) or None
        return holds

    def _follows(self, at, end, here):
        """Where the object of the pattern of Java from [at] to [end] has its name: (whether it does at [here], None where that is past the
        condition; past it, whether it has it where that holds, True, or where it does not, False, and None for neither; where the
        brackets of that open, ``if (``, -1 for none)."""
        holds = True
        while True:
            around = self.brackets.around(at)
            flat, close = self._inside(around), self.brackets.closes.get(around, len(self.text))
            lead = re.split(r"[;,{}=?:]|->|\b(?:return|yield)\b", flat[: at - around - 1])[-1]
            there, holds = _along(lead, _JAVA_OF_TYPES.sub(lambda types: " " * len(types.group()), flat[end - around - 1 : min(here, close) - around - 1]), holds)
            if here < close:
                return there, None, -1
            if around < 0 or self.text[around] != "(" or holds is None:
                return None, None, -1
            before = self.text[max(0, around - 200) : around]
            denied = re.search(r"(?:!\s*)*$", before).group().count("!")
            if not denied and re.search(r"[\w$)\]>]\s*$", before) and not re.search(r"\b(?:return|yield|assert)\s*$", before):
                return None, holds, around
            at, end, holds = around, close + 1, holds != bool(denied % 2)

    def _leaves(self, at):
        """Whether what is done where the condition around [at] holds ends with leaving what is around that: ``if (...) return;``."""
        opened = self.brackets.around(at)
        while self.brackets.outer.get(opened, -1) >= 0 and self.text[self.brackets.outer[opened]] == "(":
            opened = self.brackets.outer[opened]
        does = re.compile(r"\s*(\{)?").match(self.text, self.brackets.closes.get(opened, len(self.text)) + 1)
        end = self.brackets.closes.get(does.start(1), len(self.text)) if does.group(1) else self.text.find(";", does.end())
        return re.match(r"\s*(?:return|throw|continue|break)\b", re.split(r"[;{}]", self.text[does.end() : end].rstrip().rstrip(";"))[-1]) is not None

    def _patterns(self, name, start, end):
        """[(the words of the class, where it begins, where it ends)] of the patterns of Java from [start] to [end] that give an object the [name],
        also of one that takes a record apart: ``instanceof Pair(Log log, int n)``."""
        found = []
        for pattern in re.compile(rf"\b(?:instanceof|case)\s+(?:final\s+)?({_JVM_WORDS})(?:<[^<>]*>)?\s*(?:(\()|(?<=\s){name}(?![\w$]))").finditer(self.text, start, end):
            if pattern.group(2) is None:
                found.append((_words_of(pattern.group(1)), pattern.start(), pattern.end()))
                continue
            closed = self.brackets.closes.get(pattern.start(2), end)
            inner = re.search(rf"(?<![\w$.]){_JVM_TYPED}\s+{name}\s*[,)]", self.text[pattern.start(2) : closed + 1])
            found += [(_words_of(inner.group(1)) if inner.group(1) else (), pattern.start(), closed)] if inner else []
        return found

    def _declared(self, name, at, before):
        """The same of the [name] at [at], where that stands after [before], which says that it is declared there; None where not."""
        after = at + len(re.match(name, self.text[at:]).group())
        if self.kotlin:
            return self._given(after) if re.search(r"\bva[lr]\s+$", before[-40:]) else None
        said = re.split(r"[;{}]", before[-600:])[-1]
        found, lead = self._typed_before(said)
        if found is None or re.search(r"\b(?:instanceof|new)\s+$", lead) or not re.compile(r"\s*(?:[=;,:\[]|when\b|->|$)").match(self.text, after):
            return None
        if re.search(r"\bcase\s+$", lead):  # what the arrow of one gives a name is no other's
            return None if re.compile(r"[^;{}:]*?->").match(self.text, after) else {()}
        if found.group(1) is None and re.search(r"\bvar\s+$", said):
            return self._given(after)
        return {_words_of(found.group(1))} if found.group(1) and not found.group(2) and self.text[after : after + 20].lstrip()[:1] != "[" else {()}

    @staticmethod
    def _typed_before(said):
        """(the match of the type that a value of Java is declared with after [said], what the statement has before it); (None, "") for none."""
        found = re.search(rf"(?<![\w$.]){_JVM_TYPED}\s+$", said)
        if found is not None or not said.rstrip().endswith(","):
            return found, said[: found.start()] if found else ""
        start = re.match(r"(?:\s|(?:case\b[^:]*|default\s*):|@[\w.]+(?:\s*\(\s*\))?|final\b)*", said).end()  # one more of the same type: ``Log first, log;``
        return re.compile(rf"{_JVM_TYPED}\s+[\w$]+\s*(?:\[\s*\]\s*)*[=,]").match(said, start), ""

    def _given(self, at):
        """What the declaration of a value that goes on at [at], after its name, says of it."""
        typed = re.compile(rf"\s*:\s*({_JVM_WORDS})(?![\w$])(?!\s*(?:<[^()\n]*>)?\s*\.)").match(self.text, at)
        if typed:
            return {_words_of(typed.group(1))}
        made = re.compile(rf"\s*=\s*{'' if self.kotlin else 'new\\s+'}({_JVM_WORDS})(?=\s*(?:<[^()\n]*>)?\(|[ \t]*\{{)").match(self.text, at)
        if made:
            return {_words_of(made.group(1))} if _is_all_of_it(self.text, made.end()) and not self._or_another(made.end()) else {()}
        called = re.compile(r"\s*=\s*([\w$]+)\s*(\()?").match(self.text, at)
        if called and called.group(2) and _is_all_of_it(self.text, called.end(1)) and not self._or_another(called.end(1)):
            return self._returned(called.group(1))
        plain = re.compile(r"\s*=\s*([a-z_$][\w$]*)[ \t]*(?:$|[;\n]|\?:\s*(?:return|throw|continue|break)\b)", re.MULTILINE).match(self.text, at)
        after = re.compile(rf"\s*(?:{_JVM_GOES_ON})").match(self.text, plain.end(1)) if plain and "?:" not in plain.group() else None
        return {(_SAME_AS, plain.group(1))} if plain and not after and plain.group(1) not in ("null", "this", "if", "when", "try", "switch") else {()}

    def _or_another(self, end):
        """Whether what is called at [end] is only one of the things that a value may be: ``make() ?: Log()``."""
        opened = self.text.find("(", end)
        closed = self.brackets.closes.get(opened, len(self.text))
        return re.compile(r"\s*(?:\{|\?:|as\b|\bto\b)").match(self.text, closed + 1) is not None

    def _returned(self, called):
        """What the functions of the file with the name [called] give back; () where that is not said."""
        said = set()
        for found in re.finditer(rf"\bfun\s+(?:<[^()]*>\s*)?{called}\s*\(" if self.kotlin else rf"({_JVM_WORDS})\s*(?:<[^;(){{}}]*>)?\s+{called}\s*\((?=[^()]*\)\s*(?:throws\b[^;{{}}]*)?\{{)", self.text):
            said |= self._given(self.brackets.closes.get(found.end() - 1, len(self.text)) + 1) if self.kotlin else {_words_of(found.group(1))}
        return {words for words in said if words[:1] != (_SAME_AS,)} | {() for words in said if words[:1] == (_SAME_AS,)} or {()}

    def _of_an_arrow(self, name, at):
        """What the ``->`` at [at] of Java gives [name]: ``(log, n) ->``, ``case Log log ->``."""
        low = max(0, at - 1_000)
        head = self.text[low:at].rstrip()
        if self.kotlin or not head:
            return None
        case = re.search(r"\bcase\b(?!.*\bcase\b)(?:(?!->)[^;{}])*$", head, re.DOTALL)
        patterns = self._patterns(name, low + case.start(), at) if case else ()
        if patterns:
            return {patterns[0][0]}
        if head.endswith(")"):
            return self._in_brackets(name, low + len(head) - 1)
        return {()} if re.search(rf"(?<![\w$.]){name}$", head) else None

    def _of_a_head(self, name, opened):
        """What stands before the block at [opened], or gives a lambda of Kotlin its names, says of [name]."""
        head, low = self._before(opened)
        head = head.rstrip()
        if self.kotlin:
            return self._of_a_lambda(name, opened, head) or self._of_a_kotlin_head(name, head, low)
        if head.endswith("->"):
            return self._of_an_arrow(name, low + len(head) - 2)
        head = re.sub(r"(?<=\))\s*throws\b[\w$.,\s]*$", "", head)
        first = self.brackets.opened.get(low + len(head) - 1, -1) if head.endswith(")") else -1
        before = self.text[max(0, first - 600) : max(0, first)]
        if first < 0 or re.search(r"\bnew\s+[\w$.\s<>,?]*$", before):
            return None
        if re.search(r"\b(?:if|while|switch|synchronized)\s*$", before):
            return self._of_a_condition(name, first, opened)
        return self._in_brackets(name, low + len(head) - 1)

    def _of_a_condition(self, name, first, opened):
        """What the condition of Java in the brackets that open at [first] says of [name] in the block at [opened], which runs where it holds."""
        seen = [(words, *self._follows(at, end, opened)) for words, at, end in self._patterns(name, first, opened)]
        sure = [words for words, _, holds, head in seen if holds and head == first]
        return {sure[-1]} if sure else {()} if any(holds is None or head != first for _, _, holds, head in seen) else None

    def _of_a_lambda(self, name, opened, head):
        """What the names that the lambda of Kotlin at [opened], after [head], gives what it is given say of [name]: ``{ log: Log, n -> ``."""
        given = re.match(r"\s*((?:[^\n=;{}]|(?<=,)[ \t]*\n|\n\s*(?=->))*)->", self._inside(opened))
        return self._in_text(name, self.text[opened + 1 + given.start(1) : opened + 1 + given.end(1)]) if given and not re.search(r"\bwhen\s*(?:\(\s*\))?$", head) else None

    def _of_a_kotlin_head(self, name, head, low):
        """What the [head] of a function, a loop or the like of Kotlin that begins at [low] says of [name]."""
        if re.search(r"\b(?:for|catch|when)\s*\(\s*\)$", head):
            return self._in_brackets(name, low + len(head) - 1)
        starts = [found.start() for found in re.finditer(r"\b(?:fun|constructor|set)\b(?=[^;{}=]*$)", head)]
        given = _given_to_a_function(head[starts[-1] :]) if starts else -1
        return self._in_brackets(name, low + starts[-1] + given) if given >= 0 else None

    def _stands_on(self, opened):
        """The names of what the object without a name whose body opens at [opened] stands on: ``object : Step() {``, ``new Step() {``."""
        head = self._before(opened)[0].rstrip()
        found = re.search(r"\bobject\s*:([^;{}=]*)$" if self.kotlin else rf"\bnew\s+({_JVM_WORDS})\s*(?:<[^;(){{}}]*>)?\s*\(\s*\)$", head)
        return [_words_of(words) for words in re.findall(_JVM_WORDS, _JVM_OF_TYPES.sub("", found.group(1)))] if found else []

    def _in_brackets(self, name, closed):
        return self._in_text(name, self.text[self.brackets.opened.get(closed, -1) + 1 : closed])

    def _in_text(self, name, text):
        """What the parameters in [text], or what a loop has there, say of [name]; None where they have none of it."""
        if not re.search(rf"(?<![\w$.]){name}(?![\w$])", text):
            return None
        bare = _JVM_OF_TYPES.sub("", _flat(text))
        if self.kotlin:
            found = re.search(rf"{_JVM_BEFORE}{name}\s*(?::\s*({_JVM_WORDS})?|(?=,|\)|$|\bin\b|=))", bare)
            apart = re.search(rf"^\s*\([^()]*\b{name}\b[^()]*\)|,\s*\([^()]*\b{name}\b[^()]*\)|(?<![\w$.]){name}\s*:(?!:)", text)
            return ({_words_of(found.group(1))} if found.group(1) else {()}) if found else {()} if apart else None
        found = re.search(rf"{_JVM_BEFORE}(?:({_JVM_WORDS}|[\w$]+)((?:\s*\[\s*\]|\s*\.\.\.)*)\s+)?{name}\s*(?=[,)=:;]|$)", bare)
        if found is None:
            return {()} if re.search(rf"(?<![\w$.]){_JVM_TYPED}\s+{name}\s*(?:[,)=:;]|$)", bare) else None
        return {_words_of(found.group(1))} if found.group(1) and re.fullmatch(_JVM_WORDS, found.group(1)) and not found.group(2) else {()}


def _along(lead, rest, holds):
    """For a condition of Java that gives a name an object where it holds, or where it does not for [holds] False, that stands after
    [lead] and before [rest] in its brackets, see _flat: (whether the name has it at the end of [rest], the same as [holds] for all
    of what is in the brackets, None for neither)."""
    first = re.findall(r"&&|\|\|", lead)
    alone = ("||" if holds else "&&") not in first
    opens = {"&&"} if holds else set() if first[-1:] == ["&&"] else {"||"}  # the signs past which the name has the object
    past = False
    for sign in _JAVA_SIGNS.finditer(rest):
        what = sign.group()
        if what in opens:
            past, opens = True, opens | {"&&"}
        elif what == "?" and alone:
            return _along_a_choice(rest, sign.end(), holds), None
        elif what == "->" and holds and re.search(r"\bwhen\b", lead):
            return True, None
        elif not past or what in ("&&", "||", "?", ":", ",", ";", "->", "="):
            return False, None
    return past, holds if alone else None


def _along_a_choice(rest, start, holds):
    """The first of what [_along] gives for ``it instanceof Log log ? log : other``, whose sides, from [start] of [rest], are told apart by
    the sign between them."""
    choice = 1
    for sign in _JAVA_SIGNS.finditer(rest, start):
        what = sign.group()
        if what in (",", ";", "->"):
            return False
        choice += {"?": 1, ":": -1}.get(what, 0)
        if choice == 0:
            return not holds and not re.search(r"[:,;]|->", rest[sign.end() :].replace("::", ""))
    return holds


def _given_to_a_function(head):
    """Where the brackets close, in the [head] of a function of Kotlin as [_flat] gives it, that have its parameters; -1 for none, and where that
    is the head of another that has no body."""
    bare = _JVM_OF_TYPES.sub(lambda types: " " * len(types.group()), head)
    found = re.search(r"[\w`]\s*\(\s*\)(?!\s*\??\.)", bare)
    return found.end() - 1 if found and not _JVM_DECLARES.search(bare, found.end()) else -1


def _words_of(words):
    return tuple(re.split(r"\s*\.\s*", words))


def _stands_on(made):
    """[the name of each class, in its parts] that the object without a name [made], what _KOTLIN_OBJECT finds, stands on."""
    return [_words_of(words) for words in re.findall(_JVM_WORDS, _JVM_OF_TYPES.sub("", made.group(1) or "")) if words != "by"]


# ----------------------------------------------------------------------------- the values of a JavaScript file


_JS_WORDS = r"[A-Za-z_$][\w$]*(?:\s*\.\s*[\w$]+)*"
_JS_NEW = re.compile(rf"\s*new\s+({_JS_WORDS})")
_JS_NONE = re.compile(r"\s*(?:null|undefined)\b")
_JS_CLASS = re.compile(r"\s*((?:[A-Za-z_$][\w$]*\s*\.\s*)*[A-Z][\w$]*)(?![\w$])")
_JS_GOES_ON = re.compile(r"\s*(?:[.\[?|&!]|as\b|satisfies\b)")
_JS_ASKS = {"if", "while", "switch", "with"}  # what stands before brackets that give no name a value
_JS_LOOPS = ("for", "await")
_JS_PLAIN = {"string", "number", "boolean", "bigint", "symbol"}  # the types of TypeScript that are no class
_ANOTHERS = -2
_JS_NO_TYPE = re.compile(r";|=(?!>)|\b(?:return|const|let|var|case|default|else|try|do|finally)\b")  # what stands in no type
_JS_BROUGHT = re.compile(r"=\s*(?:require\b|await\s+import\b)")


def _flat(text):
    """The [text] of JavaScript with what each of its brackets holds blank."""
    kept, depth, last = [], 0, 0
    for found in re.finditer(r"[(\[{)\]}]", text):
        opens = found.group() in "([{"
        if opens and not depth or not opens and depth == 1:
            part = text[last : found.start()]
            kept += [part if opens else re.sub(r"[^\n]", " ", part), found.group()]
            last = found.end()
        depth = depth + 1 if opens else max(0, depth - 1)
    return "".join([*kept, re.sub(r"[^\n]", " ", text[last:]) if depth else text[last:]])


def _given_at(before):
    """Where the brackets close, in the code [before] a body as [_flat] gives it, that have what the function is given: ``run(    ): () => Log``;
    -1 for none."""
    low = max(0, len(before) - 3_000)
    head = before[low:].rstrip()
    if head.endswith(")"):
        opened = head.rfind("(")  # of ``run(    ): (    )``, whose last brackets are of the type, but for ``a ? run(    ) : (    ) =>``
        typed = re.search(r"\)\s*:\s*$", head[: max(0, opened)])
        chosen = re.split(r"[;,]|(?<![=!<>])=(?![=>])", head[: typed.start()])[-1] if typed else "?"
        return low + (typed.start() if len(re.findall(r"\?\s", chosen)) <= len(re.findall(r":\s", chosen)) and typed else len(head) - 1)
    typed = list(re.finditer(r"\)\s*:\s*(?=\S)", head))
    return low + typed[-1].start() if typed and _JS_NO_TYPE.search(head, typed[-1].end()) is None else -1


def _choices(text):
    """(where the first ``:`` is in [text], see _flat, that belongs to no ``?`` in it, the other side of a choice that was begun before, -1
    for none; how many choices are begun in it whose other side it does not have)."""
    alone, begun = -1, 0
    for sign in re.finditer(r"\?\?|\?\.(?!\d)|::|[?:]", text):
        if sign.group() == ":" and not begun:
            alone = sign.start() if alone < 0 else alone
        else:
            begun += {"?": 1, ":": -1}.get(sign.group(), 0)
    return alone, begun


def _is_left(before, given, start):
    """Whether the function whose parameters end at [given] of [before], and whose arrow at [start], is one side of a choice and the end of that is on
    the other, ``a ? log => 1 : ``; None where it may be, ``a ? log => (b) : (c) => ``."""
    other = _choices(before[start:])[0]
    if other < 0 or not _choices(re.split(r"[;,]", before[:given])[-1])[1]:
        return False
    return None if before[start : start + other].rstrip().endswith(")") and "=>" in before[start + other :] else True


def _ends_at(text, start):
    """Where the statement of JavaScript that goes on at [start] of [text], what [_flat] gives, ends."""
    for found in re.compile(r"[;\n]").finditer(text, start):
        if found.group() == ";" or re.search(r"[\w$)\]}]\s*$", text[start : found.start()]) and not re.compile(r"\s*[.,=?:&|+)\]*/<-]").match(text, found.end()):
            return found.start()
    return len(text)


class _JsValue:
    """
    A value that a scope of a JavaScript file has: [scope], what tells that scope from another, and [region], the (start, end) of it; [at]
    is where the text goes on after the name, None for one that is taken out of another value or is a function; [by] the word that
    declares it: one by "const" gets no other value later. A "given" one is a parameter's.
    """

    def __init__(self, scope, region, at, by="", given=False):
        self.scope, self.region, self.at, self.by, self.given = scope, region, at, by, given


class _JsNames:
    """What the values and the fields of a JavaScript [file] are of, by its text: the names of classes as [_PythonNames.classes_at] has them."""

    def __init__(self, file):
        self.file, self.text = file, file.masked
        self.flats = {}  # where a bracket opens -> (where it closes, what is inside, see _flat)
        self.declared = {}  # (the name, where a bracket opens) -> what is declared right in it, see _declared
        self.brackets = file.brackets
        self.closes, self.outer, self.opened = self.brackets.closes, self.brackets.outer, self.brackets.opened

    def _called(self, opened):
        """(the word before the brackets that stand before the brace at [opened], where those close): ``use(log) {``, ``use(log): () => Log {``;
        None for no brackets."""
        around = self.outer.get(opened, -1)
        before = self._held(around)[1][: opened - around - 1]
        closed = -1 if before.rstrip().endswith("=>") else _given_at(self._typed_by_a_text(before, opened))
        return None if closed < 0 else (self._word_before(self.opened[around + 1 + closed]), around + 1 + closed)

    def _word_before(self, opened):
        return re.search(r"([\w$]*)\s*(?:<[^()]*>)?\s*$", self.text[max(0, opened - 300) : opened]).group(1)

    def _is_a_function(self, opened):
        """Whether the brace at [opened] opens the body of a function."""
        called = self._called(opened)
        return self.text[max(0, opened - 50) : opened].rstrip().endswith("=>") or called is not None and called[0] not in {*_JS_ASKS, *_JS_LOOPS, "catch"}

    # -- the value of a name

    def of_value(self, name, at):
        """What may be the class of the value [name] at [at]; None where the file has none of the name but what it imports."""
        value = self._value(re.escape(name), at)
        return None if value is None else {(name,)} if value.at == "known" else self._said(value, re.escape(name))

    def _said(self, value, name):
        if value.at is None:
            return {()}
        typed = self._typed(value.at)
        if typed is not None:
            return typed
        said, given = set(), re.compile(r"\s*=(?![=>])").match(self.text, value.at)
        if given:
            said = self._made(given.end())
        if value.given:
            return {*said, ()}
        if value.by != "const":
            for found in re.compile(rf"(?<![\w$.]){name}(?![\w$])\s*(?:(?:\|\||&&|\?\?|[-+*/%])?=(?![=>]))?").finditer(self.text, *value.region):
                apart = self._gets_it_apart(found.start(), found.start() + len(re.match(name, found.group()).group()))
                if not apart and not found.group().endswith("=") or found.start() < value.at <= found.end():
                    continue
                other = self._value(name, found.start())
                if other is not None and other.scope == value.scope:
                    said |= {()} if apart else self._made(found.end())
        return said or {()}

    def _gets_it_apart(self, start, end):
        """Whether what stands from [start] to [end] gets its value where another one is taken apart, ``[log] = made``, or from a loop over others,
        ``for (log of logs)``."""
        over = re.compile(r"\s+(?:of|in)\b")
        if over.match(self.text, end) and re.search(r"\bfor\s*(?:await\s*)?\(\s*$", self.text[max(0, start - 40) : start]):
            return True
        if not re.search(r"[\[{,:]\s*(?:\.\.\.)?\s*$", self.text[max(0, start - 60) : start]) or not re.compile(r"\s*[=,}\]]").match(self.text, end):
            return False
        opened = self.brackets.around(start)
        while opened >= 0 and self.text[opened] in "[{":
            closed = self.closes.get(opened, len(self.text)) + 1
            if re.compile(r"\s*=(?![=>])").match(self.text, closed) or over.match(self.text, closed):
                return True
            opened = self.outer[opened]
        return False

    def _typed(self, at):
        """What the type that is declared at [at] says; None for none."""
        found = re.compile(r"\s*[?!]?\s*:").match(self.text, at)
        if found is None:
            return None
        written, depth = self.text[found.end() : found.end() + 2_000], 0
        end = len(written)
        for sign in re.finditer(r"=>|[<(\[{>)\]}=,;\n]", written):
            if sign.group() in "<([{":
                depth += 1
            elif sign.group() in ">)]}" and depth:
                depth -= 1
            elif not depth and sign.group() != "=>" and (sign.group() != "\n" or _ends_a_type(written, sign.start())):
                end = sign.start()
                break
        bare, before = written[:end].replace("=>", "()"), None
        while bare != before:
            bare, before = re.sub(r"<[^<>]*>", "", bare), bare
        said = {part.strip() for part in bare.split("|")} - {"", "null", "undefined"}
        return {tuple(re.split(r"\s*\.\s*", part)) if re.fullmatch(_JS_WORDS, part) else () for part in said} or {()}

    def _made(self, at):
        """What the value written at [at] is: an object, ``new Report()``, or the class itself, ``Report``; none for null."""
        found = _JS_NEW.match(self.text, at)
        if found is None:
            plain = _JS_NONE.match(self.text, at) or _JS_CLASS.match(self.text, at)
            if plain is None or _JS_GOES_ON.match(self.text, plain.end()) or re.compile(r"\s*(?:\(|=>|`)").match(self.text, plain.end()):
                return {()}
            return {tuple(re.split(r"\s*\.\s*", plain.group(1)))} if plain.re is _JS_CLASS else set()
        opened = re.compile(r"\s*(?:<[^()\n]*>)?\s*\(").match(self.text, found.end())
        end = self.closes.get(opened.end() - 1, len(self.text)) + 1 if opened else found.end()
        return {()} if _JS_GOES_ON.match(self.text, end) else {tuple(re.split(r"\s*\.\s*", found.group(1)))}

    # -- the scope that has it

    def _held(self, opened):
        """(where the bracket at [opened] closes, what is inside, see [_flat]), of the whole file for -1."""
        if opened not in self.flats:
            end = self.closes.get(opened, len(self.text))
            self.flats[opened] = end, _flat(self.text[opened + 1 : end])
        return self.flats[opened]

    def _value(self, name, at):
        """The value [name] of the innermost scope around [at] that has one, as [_JsValue]; None where not even the file has."""
        here = at
        while True:
            opened = self.brackets.around(here)
            found = self._of_an_arrow(name, opened, here) or self._of_a_loop(name, opened, here)
            if found is None and opened >= 0 and self.text[opened] == "(":
                found = self._of_own_default(name, opened)
            elif found is None and (opened < 0 or self.text[opened] == "{" and self.file.is_object(opened) == "block"):
                found = self._declared(name, opened) or (self._of_a_head(name, opened) if opened >= 0 else None)
            if found is not None or opened < 0:
                return found
            here = opened

    def _of_an_arrow(self, name, opened, here):
        """The parameter of an arrow function whose body, in the bracket at [opened], has [here]: ``log => log.go()``."""
        before = self._held(opened)[1][: here - opened - 1]
        arrow = before.rfind("=>")
        while arrow >= 0 and self._goes_on_to(before, arrow + 2, here):
            closed = _given_at(self._typed_by_a_text(before[:arrow], opened + 1 + arrow))
            left = _is_left(before, closed if closed >= 0 else arrow, arrow + 2)
            found = None if left else self._given_by(name, opened, before, arrow, closed, here)
            if found is not None:
                return _JsValue(found.scope, found.region, None) if left is None else found
            arrow = before.rfind("=>", 0, arrow)
        return None

    def _given_by(self, name, opened, before, arrow, closed, here):
        """The parameter [name] of the function whose arrow is at [arrow] of [before], what the bracket at [opened] holds up to [here], and
        whose parameters end at [closed]."""
        start = opened + 1
        alone = re.search(r"([\w$]+)\s*$", before[max(0, arrow - 300) : arrow])
        if alone and re.fullmatch(name, alone.group(1)):
            return _JsValue((opened, arrow), (start, here), None)
        return self._parameter(name, start + closed, (opened, arrow), (start + arrow + 2, self._held(opened)[0])) if closed >= 0 else None

    def _typed_by_a_text(self, before, at):
        """The code [before] the place [at], see _flat, with a word for the text that it ends with, which is blank there: ``run(    ): "a"``."""
        return before.rstrip() + " _" if self.file.ends_a_text(at) else before

    def _goes_on_to(self, before, start, here):
        """Whether what begins at [start] of [before], the code up to [here], goes on to there: no comma and no end of a statement is between."""
        rest = before[start:]
        if self.file.lang == "typescript" and "<" in rest:  # the comma in ``new Map<string, Log>(``
            rest = re.sub(r"(?<=[\w$])<(?:[^<>;=]|=>|<[^<>;=]*>)*>(?=\s*\(|\s*$)" if self.text[here] == "(" else r"(?<=[\w$])<(?:[^<>;=]|=>|<[^<>;=]*>)*>(?=\s*\()", lambda found: " " * len(found.group()), rest)
        return not re.search(r"[;,]", rest) and _ends_at(rest, 0) == len(rest)

    def _of_own_default(self, name, opened):
        """The parameter [name] of the function whose parameters open at [opened], for what one of them is where it is not given: ``(log, n = log.go())``."""
        closed, around = self.closes.get(opened, -1), self.outer.get(opened, -1)
        if closed < 0 or self._word_before(opened) in {*_JS_ASKS, *_JS_LOOPS, "catch"}:
            return None
        after = self._held(around)[1][closed - around : closed - around + 1_000]
        return self._parameter(name, closed, ("given", opened), (opened + 1, closed)) if re.match(r"\s*(?::[^;?]*?)?(?:\{|=>)", after) else None

    def _parameter(self, name, closed, scope, region):
        """The one called [name] of the parameters whose bracket closes at [closed]."""
        opened = self.opened.get(closed, -1)
        if opened < 0 or not re.search(rf"(?<![\w$.]){name}(?![\w$])", self.text[opened:closed]):
            return None
        plain = re.compile(rf"(?:^|,)\s*(?:@[\w$.]+\s*(?:\(\s*\))?\s*)*(?:(?:public|private|protected|readonly|override)\s+)*(?:\.\.\.)?({name})(?![\w$])").search(_flat(self.text[opened + 1 : closed]))
        if plain:
            return _JsValue(scope, region, opened + 1 + plain.end(1), given=True)
        inside = re.sub(r"=(?!>)[^,}\]]*", "", self.text[opened + 1 : closed])  # what stands for one that is not given has names of its own
        apart = re.search(rf"[{{\[,:]\s*(?:\.\.\.)?{name}\s*[,}}\]]", inside)
        return _JsValue(scope, region, None) if apart else None

    def _of_a_head(self, name, opened):
        """The value that what stands before the block at [opened] gives [name]: a parameter, what is caught, that of a loop."""
        called = self._called(opened)
        if called is None or called[0] in _JS_ASKS:
            return None
        region = opened, self._held(opened)[0]
        if called[0] in _JS_LOOPS:
            return self._in_a_loop(name, called[1], region)
        found = self._parameter(name, called[1], ("head", opened), region)
        return _JsValue(found.scope, region, None) if found is not None and called[0] == "catch" else found

    def _of_a_loop(self, name, opened, here):
        """The value that a loop without braces gives [name] in what it does at [here]: ``for (const log of logs) log.go()``."""
        before = self._held(opened)[1][: here - opened - 1]
        start = max(before.rfind(";"), before.rfind("}")) + 1
        for loop in re.compile(r"\bfor\s*(?:await\s*)?\(\s*\)").finditer(before, start):
            found = self._in_a_loop(name, opened + loop.end(), (opened + loop.end(), self._held(opened)[0]))
            if found is not None:
                return found
        return None

    def _in_a_loop(self, name, closed, region):
        start = self.opened.get(closed, -1) + 1
        value = self._declared_in(name, start, _flat(self.text[start:closed]), ("loop", closed), region)
        if value is None or value.at is None:
            return value
        return _JsValue(value.scope, region, None) if re.compile(r"\s*(?:of|in)\b").match(self.text, value.at) else value

    def _declared(self, name, opened):
        """The value [name] that is declared right in the block at [opened], or in the file for -1; for a function, also in the blocks in it with
        ``var``."""
        if (name, opened) not in self.declared:
            end, flat = self._held(opened)
            there = re.compile(rf"(?<![\w$.]){name}(?![\w$])").search(self.text, opened + 1, end)
            found = self._declared_in(name, opened + 1, flat, ("block", opened), (opened + 1, end)) if there else None
            if found is not None and found.by == "var" or there and found is None and (opened < 0 or self._is_a_function(opened)):
                found = self._by_a_var(name, self._function_around(opened))
            self.declared[name, opened] = found
        return self.declared[name, opened]

    def _function_around(self, opened):
        """Where the body of the function opens that the bracket at [opened] is in or is itself; -1 for the file."""
        while opened >= 0 and not (self.text[opened] == "{" and self._is_a_function(opened)):
            opened = self.outer[opened]
        return opened

    def _by_a_var(self, name, function):
        """The value [name] that any block of the function whose body opens at [function], or of the file for -1, declares with ``var``."""
        end, found, there = self._held(function)[0], [], re.compile(rf"(?<![\w$.]){name}(?![\w$])")
        for opened in dict.fromkeys(self.brackets.around(word.start()) for word in re.compile(r"\bvar\b").finditer(self.text, function + 1, end)):
            closed, flat = self._held(opened)
            if there.search(self.text, opened + 1, closed) and self._function_around(opened) == function:
                value = self._declared_in(name, opened + 1, flat, ("var", function), (function + 1, end), only="var")
                if value is not None:
                    found.append(_JsValue(value.scope, value.region, None) if opened >= 0 and self.text[opened] == "(" else value)
        return next((value for value in found if value.at is None), found[0]) if found else None

    def _declared_in(self, name, start, flat, scope, region, only=r"const|let|var|using|function\s*\*?|class"):
        """The same of the text [flat] that begins at [start], by any of its declarations, or by those that begin with the word [only]."""
        for word in re.finditer(rf"\b({only})(?![\w$])", flat):
            if word.group(1) not in ("const", "let", "var", "using"):
                if re.compile(rf"\s*{name}(?![\w$])").match(flat, word.end()):
                    return _JsValue(scope, region, "known" if word.group(1) == "class" else None)
                continue
            at, end = word.end(), _ends_at(flat, word.end())
            brought = _JS_BROUGHT.search(flat, at, end) is not None  # the model of the file knows what it has from another
            for each in flat[at:end].split(","):
                plain = re.match(rf"\s*{name}(?![\w$])", each)
                if plain:
                    return _JsValue(scope, region, "known" if brought else start + at + plain.end(), by=word.group(1))
                held = re.match(r"\s*[{\[]", each)
                opened = start + at + held.end() - 1 if held else -1
                if held and re.search(rf"[{{\[,:]\s*(?:\.\.\.)?{name}\s*[=,}}\]]", self.text[opened : self.closes.get(opened, len(self.text)) + 1]):
                    return _JsValue(scope, region, "known" if brought else None, by=word.group(1))
                at += len(each) + 1
        return None

    # -- the field of a name

    def of_field(self, name, at):
        """(what may be the class of the field [name] of the object that ``this`` is at [at], whether its type is declared)."""
        opened = self.class_of_this(at)
        if opened < 0:
            return ({()} if opened == _ANOTHERS else set()), True
        end, flat = self._held(opened)
        name, said = re.escape(name), set()
        if re.search(rf"\b[gs]et\s+#?{name}\s*\(", flat):
            return {()}, False
        typed = re.compile(rf"\b(?:public|private|protected|readonly)\s+(?:override\s+)?{name}(?=\s*\??\s*:)").search(self.text, opened, end)
        own = list(re.finditer(rf"(?:^|[;}}\n])[ \t]*(?:@[\w$.]+[ \t]*(?:\(\s*\))?\s*)*(?:(?:static|public|private|protected|readonly|override|declare|accessor)\s+)*#?{name}(?![\w$])(?=\s*[?!]?\s*[:=;\n}}])", flat))
        if len(own) > 1:  # that of the class and that of an object
            return {()}, False
        for found in [typed] if typed else own:
            place = found.end() if typed else opened + 1 + found.end()
            declared = self._typed(place)
            if declared is not None:
                return declared, True
            given = re.compile(r"\s*=(?![=>])").match(self.text, place)
            said |= self._made(given.end()) if given else set()
        for found in re.compile(rf"\bthis\s*\.\s*#?{name}(?![\w$])").finditer(self.text, opened, end):
            given = re.compile(r"\s*(?:\|\||&&|\?\?)?=(?![=>])").match(self.text, found.end())
            said |= {()} if self._gets_it_apart(found.start(), found.end()) else self._made(given.end()) if given else set()
        return said, False

    def of_field_in(self, start, end, name):
        """The same as [of_field] for the class that is declared at [start] and ends on the line at [end]."""
        opened = self.text.find("{", start)
        while 0 <= opened <= end:
            if self.file.is_object(opened) == "class":
                return self.of_field(name, opened + 1)
            opened = self.text.find("{", opened + 1)
        return {()}, False

    def class_of_this(self, at):
        """Where the body of the class opens that ``this`` at [at] is an object of; -1 for none, and _ANOTHERS where a function around it
        is called on something else."""
        opened, own = self.brackets.around(at), False  # own: whether what it stands in is a function that is called on something
        while opened >= 0:
            if self.text[opened] == "{":
                kind, called = self.file.is_object(opened), self._called(opened)
                if kind == "class":
                    return opened
                if own and kind == "object" or called and re.search(r"\bfunction\b[^(){};]*$", self.text[max(0, self.opened[called[1]] - 300) : self.opened[called[1]]]):
                    if own and kind == "object" or not re.compile(r"\}\s*\)?\s*\.\s*bind\s*\(\s*this\s*[,)]").match(self.text, self.closes.get(opened, len(self.text))):
                        return _ANOTHERS
                    opened, own = self.outer[opened], False
                    continue
                own = called is not None and called[0] not in {*_JS_ASKS, *_JS_LOOPS, "catch"}
                if own and re.compile(r"\(\s*this\s*:").match(self.text, self.opened[called[1]]):  # ``run(this: Log)``
                    return _ANOTHERS
            opened = self.outer[opened]
        return -1


def _ends_a_type(written, at):
    """Whether the type of TypeScript in [written] ends at the end of its line at [at]."""
    return bool(written[:at].strip()) and written[:at].rstrip()[-1:] not in "|&:" and written[at:].lstrip()[:1] not in ("|", "&")


# ----------------------------------------------------------------------------- a module taken for a value


def _python_brought(nodes):
    """{name: module} for what the imports among [nodes] give each name, as if all that is imported were a module."""
    brought = {}
    for node in nodes:
        if isinstance(node, ast.Import):
            brought.update({alias.asname or alias.name.partition(".")[0]: alias.name if alias.asname else alias.name.partition(".")[0] for alias in node.names})
        elif isinstance(node, ast.ImportFrom):
            module = "." * node.level + (node.module + "." if node.module else "")
            brought.update({alias.asname or alias.name: module + alias.name for alias in node.names})
    return brought


def _only_asked_of(nodes):
    """The ids of the [nodes] of Python that are asked for something right away, by a dot or by one of _PY_ASKED."""
    kept = {id(node.value) for node in nodes if isinstance(node, ast.Attribute)}
    return kept | {id(each) for node in nodes if isinstance(node, ast.Call) and (_dotted(node.func) or [""])[-1] in _PY_ASKED for each in node.args}


class _Modules:
    """What a Python file does with modules, read once for all that are asked about: each by the first line it is on."""

    def __init__(self, text):
        nodes = list(ast.walk(ast.parse(text)))
        self.brought = _python_brought(nodes)
        self.loads = _PY_LOADS.search(text) is not None
        self.values = {}  # the whole name of what is taken for a value, where that is imported: a module, or something of one
        self.texts = {}  # a string that may be the name of a module or of a file
        self.computed = {}  # what is known of the start of a name that a module is loaded by
        kept = _only_asked_of(nodes)
        for node in nodes:
            if isinstance(node, (ast.Name, ast.Attribute)):
                if id(node) not in kept and isinstance(node.ctx, ast.Load):
                    first, *rest = _dotted(node) or [""]
                    self._take(self.values, node, ".".join([self.brought[first], *rest]) if first in self.brought else None)
            elif isinstance(node, ast.Constant):
                named = isinstance(node.value, str) and len(node.value) < 200 and _PY_NAMES_ONE.fullmatch(node.value)
                self._take(self.texts, node, node.value if named else None)
            elif self.loads:
                self._take(self.computed, node, _start_of_computed(node))

    @staticmethod
    def _take(held, node, what):
        if what is not None:
            held[what] = min(held.get(what, node.lineno), node.lineno)

    def handed_on(self, is_home, files, may_load, is_named):
        """The first line on which the file takes a module that [is_home] for a value, by a name it gives it or, where it loads
        modules by name, by the name of the module or of its file, one of [files], or by one that it computes, where [may_load]
        says that what is known of its start fits; by a string that [is_named] says is its name to one that loads it elsewhere;
        0 where none does."""
        lines = [line for whole, line in self.values.items() if is_home(whole)]
        if self.loads:
            lines += [line for text, line in self.texts.items() if text.rsplit("/", 1)[-1] in files or re.fullmatch(r"[\w.]*\w", text) and is_home(text)]
            lines += [line for start, line in self.computed.items() if may_load(start)]
        return min([*lines, *(line for text, line in self.texts.items() if is_named(text))], default=0)


def _start_of_computed(node):
    """What is known of the start of the name that [node] loads a module by, where only the program knows all of it; None where it
    loads none, or by a name that stands there."""
    named = _loaded_by(node)
    if named is None or isinstance(named, ast.Constant):
        return None
    first = named.left if isinstance(named, ast.BinOp) else named.values[0] if isinstance(named, ast.JoinedStr) and named.values else named
    of = first.value if isinstance(first, ast.FormattedValue) else first
    if isinstance(of, ast.Name) and of.id in ("__name__", "__package__"):
        return "./" if of is not named else None  # one of those beside it, or itself
    known = of.value if isinstance(of, ast.Constant) and isinstance(of.value, str) else ""
    return known.partition("%")[0] if isinstance(named, ast.BinOp) and isinstance(named.op, ast.Mod) else known


def _loaded_by(node):
    """What gives the name of the module that [node] loads, ``import_module(name)``, ``sys.modules[name]``; None where it loads none."""
    if isinstance(node, ast.Subscript):
        return node.slice if _dotted(node.value)[-1:] == ["modules"] else None
    called = (_dotted(node.func) or [""])[-1] if isinstance(node, ast.Call) and node.args else ""
    if not _PY_LOADS.fullmatch(called):
        return None
    return node.args[-1] if called in ("spec_from_file_location", "SourceFileLoader") else node.args[0]


def _modules_in(graph, path):
    """What the Python file [path] does with modules, see _Modules, read once in a call; None where the parser cannot read it."""
    held = graph._kept("modules of a Python file")  # skipcq: PYL-W0212
    if path not in held:
        try:
            held[path] = _Modules(S._read_text(path) or "")  # skipcq: PYL-W0212
        except (SyntaxError, ValueError, RecursionError):
            held[path] = None
    return held[path]


def _js_modules(text, default=True):
    """{name: module} for each name of a JavaScript file that is a whole module: ``import * as core from "./core"``,
    ``const core = await import("./core")``, with [default], for each that is what one exports by default as well."""
    found = {}
    for each in _JS_IMPORT.finditer(text):
        if each.group("names"):
            found.update({whole.group(1) or whole.group(2): each.group("spec") for whole in _JS_WHOLE.finditer(each.group("names")) if whole.group(1) or default})
        elif (each.group("required") or "{")[0] != "{":
            found[each.group("required")] = each.group("from")
    return found


def _js_names_for_others(text, is_home):
    """The names that a JavaScript file gives a module that [is_home] for whoever imports them from it."""
    found = {each.group(1) for each in _JS_NAMESPACE.finditer(text) if is_home(each.group(2))}
    whole = {name for name, module in _js_modules(text).items() if is_home(module)}
    given = [each.split() for names in _JS_GIVEN.findall(text) for each in names.split(",")] if whole else ()
    return found | {bits[-1] for bits in given if bits and bits[0] in whole}


def _js_gives_an_object(text):
    """Whether what a JavaScript module exports by default may have what it declares under its name: ``export default { name }``."""
    for each in _JS_DEFAULT.finditer(text):
        name = each.group(2)
        if name is None or not re.search(rf"\b(?:function\s*\*?|class)\s+{re.escape(name)}(?![\w$])|\b(?:const|let|var)\s+{re.escape(name)}\s*(?::[^=]*)?=\s*(?:async\b\s*)?(?:function\b|\([^()]*\)\s*(?::[^=]*)?=>)", text):
            return True
    return False


def _is_only_asked(code, each):
    """Whether the name of a module that [each] found in [code] is a key there, or asked for something of the module right away."""
    key = re.match(r"\s*:", code[each.end() : each.end() + 20]) and re.search(r"[{,]\s*$", code[max(0, each.start() - 200) : each.start()])
    return bool(key or _JS_KEPT.match(code, each.end()) or _JS_ASKED.search(code, max(0, each.start() - 40), each.start()))


def _is_alone(code, each):
    """Whether what [each] found in [code] is a statement of its own, whose value nothing takes."""
    before, after = code[max(0, each.start() - 200) : each.start()], code[each.end() :]
    return bool(re.search(r"(?:^|\n|;)[ \t]*$", before) and re.match(r"[ \t]*(?:;|\n|$)", after))


def _js_values(code, names):
    """Where the [code] of a JavaScript file takes one of [names] for a value, and does not just ask it for something."""
    named = [each for name in names for each in re.finditer(rf"(?<![\w$])(?:(?<!\.)|(?<=\.\.\.)){re.escape(name)}(?![\w$])", code)]
    return [each.start() for each in named if not _is_only_asked(code, each)]


def _js_computed(text, code, may_load):
    """Where a JavaScript file loads a module by a name that only the program knows, one that may be meant by [may_load]."""
    found = [(each.start(), each.group(2) or "", text[each.end() : each.end() + 200].partition("\n")[0]) for each in _JS_COMPUTED.finditer(text) if code[each.start()] != " "]
    return [at for at, start, after in found if may_load("./" if not start and "__dirname" in after else start)]


def _js_hands_on(file, is_home, by_default, may_load, is_named, given=()):
    """The same as handed_on of _Modules for a JavaScript [file]: by a name of the module, one of [given] too, or by loading it as a
    value; where [by_default], by a name of what it exports by default as well."""
    text, code = file.plain, file.masked
    brought = [each.span() for each in _JS_IMPORT.finditer(text)]
    places = _js_values(code, [*given, *(name for name, module in _js_modules(text, by_default).items() if is_home(module))])
    places += [each.start() for each in _JS_LOADS.finditer(text) if is_home(each.group(1)) and code[each.start()] != " " and not _is_alone(code, each)]
    places += [each.start() for each in _JS_PATH.finditer(text) if is_named(each.group(1)) and not _JS_LOADED_BY.search(text, max(0, each.start() - 60), each.start())]
    places = [at for at in places if not any(start <= at < end for start, end in brought)] + _js_computed(text, code, may_load)
    return file.text.count("\n", 0, min(places)) + 1 if places else 0


# ----------------------------------------------------------------------------- a file that has the name


_NO_BLOCK_OF = {"catch", "constructor", "do", "else", "finally", "for", "get", "if", "init", "set", "super", "this", "try", "when", "while"}  # what stands before a brace of Kotlin and is no function
_TYPE_BEFORE = re.compile(r"[:<]\s*$|\b(?:is|as\??|new|instanceof|extends|implements|throws|class|interface|object|record)\s+$")
_TYPE_AFTER = re.compile(r"\s*(?:\(|<|::|\.|\[\s*\]|\s\w)")
MARKUP = (".js", ".jsx", ".mjs", ".cjs", ".tsx")  # the files that may have JSX; in a .ts file "<" is never a tag's
_KOTLIN_GOES_ON = re.compile(r"\s*(?:[.?:&|+*/<=>,)}\]{-]|(?:else|as|is|by|where|get|set|(?:private|protected|internal)\s+set)\b)")  # a line that goes on with the declaration above it
_CONTINUES = re.compile(r"\s*(?:\?\.|!!\.|\.|::)?\s*$")  # a line up to a name that goes on from the line before it


class _Brackets:
    """The brackets of the [text] of a file without its comments and strings: where each opens, in order, where it closes, and where the
    one around it opens."""

    def __init__(self, text):
        self.opens, self.closes, self.outer = [], {}, {}
        self.opened = {-1: -1}  # where one closes -> where it opens
        self.length = len(text)
        around = []
        for found in re.finditer(r"[()\[\]{}]", text):
            if found.group() in "([{":
                self.outer[found.start()] = around[-1] if around else -1
                self.opens.append(found.start())
                around.append(found.start())
            elif around:
                self.opened[found.start()] = around[-1]
                self.closes[around.pop()] = found.start()

    def around(self, at):
        """Where the innermost bracket around [at] opens, -1 for none."""
        before = bisect.bisect_left(self.opens, at) - 1
        opened = self.opens[before] if before >= 0 else -1
        while opened >= 0 and self.closes.get(opened, self.length) < at:
            opened = self.outer[opened]
        return opened


class _File:
    """A file with hits of the name: its text by line, what is a comment or a string, its model and, where its language
    has a tree, the reading of it."""

    def __init__(self, graph, path, model, until, names):
        self.graph, self.path, self.lang = graph, path, model["lang"]
        self.family = graph._family(self.lang)  # skipcq: PYL-W0212
        self.text = S._read_text(path) or ""  # skipcq: PYL-W0212
        self.lines = self.text.split("\n")
        self.starts = [0]
        for line in self.lines:
            self.starts.append(self.starts[-1] + len(line) + 1)
        self.reading, self.source = graph._reading(path, model, until)  # skipcq: PYL-W0212
        self.model = graph._agreed_model(path, model) if self.reading is not None else model  # skipcq: PYL-W0212
        self.attributes = []  # (start, end) of where the tags of JSX have the names of what they are given
        read, inside = S.TEXT.parts(self.text, self.lang, path.endswith(MARKUP), self.attributes) if S.TEXT is not None else (None, None)
        self.split = read is not None  # whether strings were read with the expressions in them apart: "inside", by start
        self.inside = inside or []
        self.tokens = [part[:2] for part in read] if self.split else [m.span() for m in graph._token_regex(self.lang).finditer(self.text) if m.group() not in "{}"]  # skipcq: PYL-W0212
        self.python = self._parsed(*names) if self.lang == "python" else None
        self._masked = self._plain = self._brackets = None
        self._declarations = self._classes = None  # see kotlin_declarations, kotlin_classes

    def _parsed(self, name, new):
        held = self.graph._kept("names of a Python file")  # skipcq: PYL-W0212
        key = self.path, name, new
        if key not in held:
            try:
                held[key] = _PythonNames(self.text.replace("\r", "\n"), name, new)
            except (SyntaxError, ValueError, RecursionError):
                held[key] = None
        return held[key]

    def line(self, number):
        return self.lines[number - 1] if 0 < number <= len(self.lines) else ""

    def offset(self, number, column):
        return self.starts[number - 1] + column

    def role(self, number, column):
        """(role, whether the new name is a local there, the class or function around) of a place in a Python file; None where
        the parser has none."""
        return self.python.at.get(self.parsed_at(number, column)) if self.python is not None else None

    def parsed_at(self, number, column):
        """(line, byte column) of a place in a Python file to its parser, which ends a line at a carriage return too."""
        *above, line = self.line(number)[:column].split("\r")
        return number + self.text.count("\r", 0, self.offset(number, 0)) + len(above), len(line.encode())

    def module_of(self, number, column):
        """The module a "from" of a Python file imports from, as written."""
        return self.python.modules[self.parsed_at(number, column)]

    def misread(self, number, column):
        """Whether the grammar misread the part of the file that the place is in."""
        at = self.graph._line_start(self.reading, self.source, number) + len(self.line(number)[:column].encode())  # skipcq: PYL-W0212
        return any(low <= at < high for low, high in self.reading["err"])

    def in_a_name(self, number, column):
        """Whether the place is one word of a longer name between backquotes, as Kotlin's tests have."""
        line = self.line(number)
        if self.lang != "kotlin" or "`" not in line[:column] or self.quoted(self.offset(number, column)) is not None:
            return False
        opened = sum(sign == "`" and self.quoted(self.offset(number, at)) is None for at, sign in enumerate(line[:column])) % 2 == 1
        return opened and not (line[column - 1] == "`" and re.match(r"\w+`", line[column:]))

    def quoted(self, offset):
        """(start, end) of the comment or string that holds [offset], or None."""
        at = bisect.bisect_right(self.tokens, (offset, float("inf"))) - 1
        return self.tokens[at] if at >= 0 and self.tokens[at][0] <= offset < self.tokens[at][1] else None

    def is_attribute(self, offset):
        """Whether the name at [offset] is that of an attribute of JSX: ``<List renderItem={renderItem} />``, the first one."""
        at = bisect.bisect_right(self.attributes, (offset, float("inf"))) - 1
        return at >= 0 and self.attributes[at][0] <= offset < self.attributes[at][1]

    def in_a_value(self, offset, before):
        """Whether the name at [offset], with [before] on its line, goes on a value that the lines above begin: ``size =`` and it below."""
        at = len(self.plain[: offset - len(before)].rstrip()) - 1 if re.fullmatch(r"[\s*]*(?:\w+\s+)*", before) else -1
        return at >= 0 and self.quoted(at) is None and re.search(r"(?:[-=+*/%&|^?:.(\[<!~]|=>)$", self.masked[max(0, at - 1) : at + 1]) is not None

    def in_expression(self, token, offset):
        """Whether [offset] may be inside an expression of the string [token], where those were not read apart: ``f"{name}"``."""
        start, before = token[0], self.text[token[0] : offset]
        if self.split or before[:2] in ("//", "/*") or before[:1] == "#":
            return False
        if self.lang == "python" and not re.search(r"(?i)\b(?:f|rf|fr)$", self.text[max(0, start - 3) : start]):
            return False
        if self.lang != "python" and (S.TEXT is None or self.lang not in S.TEXT.RULES):
            return False
        before = before.replace("{{", "").replace("}}", "")
        return before.count("{") > before.count("}") or self.lang == "swift" and "\\(" in before

    @property
    def masked(self):
        """The text with each comment and string blank, at the same places; the expressions in strings are left."""
        if self._masked is None:
            kept, last = [], 0
            for start, end in self.tokens:
                kept += [self.text[last:start], re.sub(r"[^\n]", " ", self.text[start:end])]
                last = end
            self._masked = "".join([*kept, self.text[last:]])
        return self._masked

    @property
    def brackets(self):
        if self._brackets is None:
            self._brackets = _Brackets(self.masked)
        return self._brackets

    def uses(self, new):
        """Whether the file calls something [new] that it does not declare: a function of the language, or of a class around."""
        if self.python is not None:
            return self.python.has_new
        if self.family not in ("jvm", "js"):
            return False
        return re.search(rf"(?<![\w$.])(?<!fun )(?<!function )(?<!new ){re.escape(new)}\s*\(", self.masked) is not None

    def expression_at(self, offset):
        """Where the innermost expression in a string or in markup that holds [offset] starts; 0 for code in none."""
        at = bisect.bisect_right(self.inside, (offset, float("inf"))) - 1
        while at >= 0 and self.inside[at][1] <= offset:
            at -= 1
        return self.inside[at][0] if at >= 0 else 0

    def readable(self, number, column):
        """(line [number] as code to read the name at [column] by, the name's column there): comments and what strings hold are
        blank, the rest of a string around it too, and a line that goes on from the one before it (``.name()``) stands after that."""
        start = self.offset(number, 0)
        opened, end = max(start, self.expression_at(start + column)), start + len(self.line(number))
        kept = list(" " * (opened - start) + self.masked[opened:end])
        for low, high in self._tokens_in(opened, end):
            if start <= low and high <= end and self.text[low] in "\"'`":  # a whole string, or a part of one: a value like another
                kept[low - start], kept[high - start - 1] = '"', '"'
        first = self.line(number).rfind("\r", 0, column) + 1  # which ends a line to a compiler
        text, at = "".join(kept)[first:].partition("\r")[0], column - first
        while number > 1 and opened == start and _CONTINUES.fullmatch(text[:at]) and text[:at].strip():
            number -= 1
            before = self.masked[self.offset(number, 0) :][: len(self.line(number))].rstrip()
            if before:
                text, at = before + text[:at].strip() + text[at:], len(before) + len(text[:at].strip())
        return text, at

    def _tokens_in(self, start, end):
        at = bisect.bisect_left(self.tokens, (start,))
        while at < len(self.tokens) and self.tokens[at][0] < end:
            yield self.tokens[at]
            at += 1

    def head_of(self, opened):
        """The code before the brace at [opened], back to what ended the statement or the block before it."""
        before = self.masked[max(0, opened - 600) : opened]
        return re.split(r"[;{}]", before)[-1]

    @property
    def plain(self):
        """The text with its comments blank."""
        if self._plain is None:
            self._plain = self.graph.without_comments(self.text, self.lang)
        return self._plain

    def module_added_to(self, offset):
        """The module whose types the place [offset] of a TypeScript file adds to, right in a ``declare module "x" { ... }``; or ""."""
        sign, opened = self.opened_by(offset)
        found = re.search(r"\bdeclare\s+module\s+['\"]([^'\"\n]+)['\"]\s*$", self.text[max(0, opened - 300) : opened]) if sign == "{" else None
        return found.group(1) if found else ""

    def in_a_namespace(self, offset):
        """Whether the place [offset] of a TypeScript file stands right in the braces of a namespace."""
        sign, opened = self.opened_by(offset)
        return sign == "{" and re.search(r"\b(?:namespace|module)\b[^{};()]*$", self.masked[max(0, opened - 200) : opened]) is not None

    def adds_to(self, offset):
        """Whether the place [offset] of a TypeScript file stands in ``declare global``, ``declare module "x"`` or ``declare namespace``."""
        sign, opened = self.opened_by(offset)
        while opened >= 0:
            if sign == "{" and re.search(r"\bdeclare\s+(?:global|module|namespace)\b[^{};]*$", self.masked[max(0, opened - 200) : opened]):
                return True
            sign, opened = self.opened_by(opened)
        return False

    def in_enum(self, offset):
        """Whether a name at [offset] stands where an ``enum`` lists its values."""
        if not _ENUM_ENTRY.search(self.masked, max(0, offset - 200), offset):
            return False
        sign, opened = self.opened_by(offset)
        return sign == "{" and re.search(r"\benum\b", self.head_of(opened)) is not None and ";" not in re.sub(r"\{[^{}]*\}", "", self.masked[opened + 1 : offset])

    def is_object(self, opened):
        """What the brace of a JavaScript file at [opened] opens: "class" (or an interface's members), "object", or "block"."""
        head = self.head_of(opened).rstrip()
        if re.search(r"\b(?:class|interface)\b|\btype\b[^=]*=$", head):
            return "class"
        if self.ends_a_text(opened) or head.endswith(":") and self._is_a_statements(head, opened):
            return "block"
        if head:
            valued = re.search(r"(?:[=(\[,:?&|]|\b(?:return|default|yield|as|satisfies|await|const|let|var))$", head)
        else:
            valued = self.masked[:opened].rstrip()[-1:] == "{" and self.is_object(len(self.masked[:opened].rstrip()) - 1) == "object"
        return "object" if valued else "block"

    def ends_a_text(self, at):
        """Whether a text ends right before the place [at] of a JavaScript file: the type of ``run(log: Log): "a" | "b" {``."""
        return self.plain[max(0, at - 1_000) : at].rstrip()[-1:] in ("'", '"', "`")

    def _is_a_statements(self, head, opened):
        """Whether the ``:`` that the [head] of the brace at [opened] ends with is that of a ``case``, of ``default`` or of a label."""
        first = opened - len(self.head_of(opened))
        if any(self.brackets.closes.get(first + bracket.start(), opened) >= opened for bracket in re.finditer(r"[(\[]", head)):
            return False  # what is in brackets
        flat = _flat(head)
        while 0 <= _choices(flat)[0] < len(flat) - 1:
            flat = flat[_choices(flat)[0] + 1 :]
        if _choices(flat)[0] < 0 or not re.search(r"\bcase\b(?:(?!\b(?:const|let|var)\b).)*:$|(?:^|\n)\s*[\w$]+\s*:$", flat, re.DOTALL):
            return False
        sign, around = self.opened_by(opened)
        return not sign or sign == "{" and self.is_object(around) == "block"

    def objects_around(self, offset, first):
        """(type, place of the brace) of each object without a name that the place [offset] is in, from the inside out, of those
        that are opened after [first]: ``new Style() {``, in a file of Java."""
        while True:
            sign, offset = self.opened_by(offset)
            if offset < first or not sign:
                return
            made = self._java_object(offset, first) if sign == "{" else None
            if made:
                yield made, offset

    def _java_object(self, opened, first=0):
        """The name of the class that the object without a name stands on whose brace is at [opened], or None."""
        before = self.masked[max(first, opened - 2000) : opened].rstrip()
        if not before.endswith(")"):
            return None
        depth, at = 0, len(before) - 1
        while at >= 0:
            depth += (before[at] == ")") - (before[at] == "(")
            if not depth:
                break
            at -= 1
        made = re.search(r"\bnew\s+(?:[\w$]+\s*\.\s*)*([\w$]+)\s*(?:<[^()]*>)?\s*$", before[: max(at, 0)])
        return made.group(1) if made else None

    def object_made_at(self, opened):
        """The names of the classes that the object without a name stands on whose brace is at [opened]; None for the brace of anything else."""
        if self.lang == "java":
            made = self._java_object(opened)
            return [made] if made else None
        head = _flat(re.split(r"[;{}]", self.masked[max(0, opened - 600) : opened])[-1])
        found = _KOTLIN_OBJECT.search(head)
        return [".".join(words) for words in _stands_on(found)] if found and not head[: found.start()].endswith("companion ") else None

    def heads_around(self, offset):
        """The lines that the place [offset] stands in, by how far each of them is set in, from its own one on."""
        number, least = bisect.bisect_right(self.starts, offset), None
        while number > 0 and least != 0:
            line = self.masked[self.starts[number - 1] : self.starts[number]].rstrip("\n")
            deep = len(line) - len(line.lstrip())
            if line.strip() and (least is None or deep < least):
                yield line
                least = deep + 1 if line.lstrip().startswith((")", "}")) else deep  # what ``) {`` goes on from is set in as far
            number -= 1

    def kotlin_objects_around(self, offset):
        """The names of the classes that each object without a name around the place [offset] stands on, ``object : Step() {``, from the
        inside out, up to the body of a class with a name."""
        while True:
            sign, offset = self.opened_by(offset)
            if not sign:
                return
            head = _flat(re.split(r"[;{}]", self.masked[max(0, offset - 600) : offset])[-1]) if sign == "{" else ""
            made = _KOTLIN_OBJECT.search(head)
            if made:
                yield _stands_on(made)
            elif re.search(rf"\b(?:class|interface|object)\s+\w{_KOTLIN_NONE_ELSE}$", head):
                return

    @property
    def kotlin_declarations(self):
        """{where the bracket around it opens: [(place, keyword, modifiers, how far its line is set in)]} of what a file of Kotlin declares."""
        if self._declarations is None:
            self._declarations = {}
            for found in _KOTLIN_DECLARES.finditer(self.masked):
                held = found.start(3), found.group(3), found.group(2), len(found.group(1))
                self._declarations.setdefault(self.brackets.around(found.start(3)), []).append(held)
        return self._declarations

    def kotlin_declaration(self, opened, at):
        """What stands in the bracket at [opened] of a file of Kotlin and declares the thing that the place [at] is in, as in
        [kotlin_declarations]; None where that is in none."""
        declared = self.kotlin_declarations.get(opened, ())
        found = declared[bisect.bisect_left(declared, (at,)) - 1] if declared and declared[0][0] < at else None
        if found is None:
            return None
        *_, last = first, *after = _flat(self.masked[found[0] : at]).split("\n")
        for line in after[:-1] if last is not first and not last.strip() else after:
            if line.strip() and len(line) - len(line.lstrip()) <= found[3] and not _KOTLIN_GOES_ON.match(line):
                return None  # a statement after it
        return found

    def kotlin_body(self, declared):
        """Where the brace of the class opens that is [declared], one of [kotlin_declarations]; -1 where it has none."""
        rest = _flat(self.masked[declared[0] : declared[0] + 5_000])
        head = re.match(r"[^{}]*(?=\{)", rest)
        return declared[0] + head.end() if head and not _KOTLIN_DECLARES.search(head.group(), 1) else -1

    @property
    def kotlin_classes(self):
        """{where its brace opens: (what it is declared as, see [kotlin_declarations], where the bracket around that opens)} of each class with a body."""
        if self._classes is None:
            types = [(each, around) for around, declared in self.kotlin_declarations.items() for each in declared if each[1] in _KOTLIN_TYPES]
            self._classes = {self.kotlin_body(each): (each, around) for each, around in types}
            self._classes.pop(-1, None)
        return self._classes

    def kotlin_class_of(self, node):
        """Where the brace of the class [node] of this file opens, -1 where it has none or is not found."""
        first, last = self.offset(node.line, 0), self.starts[min(max(node.end or 0, node.line), len(self.lines))]
        named = re.compile(rf"\w+\s+`?{re.escape(node.name)}`?(?![\w$])")
        return min((opened for opened, (held, _) in self.kotlin_classes.items() if first <= held[0] < last and named.match(self.masked, held[0])), default=-1)

    def is_companion(self, opened):
        """Whether the brace at [opened] of a file of Kotlin is that of a companion object."""
        held = self.kotlin_classes.get(opened)
        return held is not None and held[0][1] == "object" and re.search(r"\bcompanion\s", held[0][2]) is not None

    def kotlin_scopes(self, at):
        """
        What gives the code of Kotlin at the place [at] an object to run on, from the inside out, up to the top of the file: ("block", where it
        opens, as [blocks_around] says it), ("extension", where it is declared, the names of the class it is one of), ("object", where it opens,
        the names of what one without a name stands on), and ("class", where it opens, "" where there is an object of it, "none" in a class inside
        that is no inner one, "before" where its body has not begun: in its head, in what lists the values of an enum).
        """
        inside, none = "", False  # what was come from, and whether there is no object of the classes further out
        while True:
            opened = self.brackets.around(at)
            declared = self.kotlin_declaration(opened, at)
            in_a_type = declared is not None and declared[1] in _KOTLIN_TYPES
            if in_a_type and inside != "class":
                yield "class", self.kotlin_body(declared), "before"
            none = none or in_a_type and opened in self.kotlin_classes and re.search(r"\binner\s", declared[2]) is None
            words = self._extends_there(declared, at)
            if words:
                yield "extension", declared[0], words
            if opened < 0:
                return
            inside = self._kind_of_brace(opened) if self.masked[opened] == "{" else ""
            if inside:
                yield self._scope_of_brace(inside, opened, "before" if self._is_before_it(opened, declared, at) else "none" if none else "")
            at = opened

    def _extends_there(self, declared, at):
        """The names of the class that the function or the value [declared] around the place [at] is an extension of; None for anything else."""
        return None if declared is None or declared[1] in _KOTLIN_TYPES else _runs_its_code_on(_flat(self.masked[declared[0] : at]))

    def _is_before_it(self, opened, declared, at):
        """Whether the code at the place [at] of what is [declared] in the brace at [opened] comes before there is an object of the class there."""
        if declared is not None:
            return declared[1] == "constructor" and self.masked[at : at + 1] != "{"
        return opened in self.kotlin_classes and self._is_in_the_entries(opened, at)

    def _scope_of_brace(self, kind, opened, how):
        """What [kotlin_scopes] gives of the brace at [opened], which is of the [kind] that _kind_of_brace says, and for a class as it says [how]."""
        if kind == "object":
            return kind, opened, _stands_on(_KOTLIN_OBJECT.search(_flat(self.head_of(opened))))
        if kind == "block":
            return kind, opened, self._block_at(opened)
        return ("class", opened, how) if kind == "class" else ("class", self.brackets.around(opened), "")

    def _kind_of_brace(self, opened):
        """What the brace at [opened] of a file of Kotlin opens: "class", "object" (without a name), "entry" of an enum, "block" or ""."""
        if opened in self.kotlin_classes:
            return "class"
        if self.object_made_at(opened) is not None:
            return "object"
        around = self.brackets.around(opened)
        if around in self.kotlin_classes and self.kotlin_declaration(around, opened) is None and self._is_in_the_entries(around, opened):
            return "entry"
        return "block" if self._block_at(opened) else ""

    def _is_in_the_entries(self, opened, at):
        """Whether the place [at] of a file of Kotlin stands among the values that the enum lists whose brace is at [opened]."""
        enum = re.search(r"\benum\s", self.kotlin_classes[opened][0][2]) is not None
        return enum and ";" not in _flat(self.masked[opened + 1 : at])

    def _block_at(self, opened):
        """The function that is given the block of Kotlin which the brace at [opened] opens, as [blocks_around] says it; None for none."""
        return next(self.blocks_around(opened + 1, True), None)

    def blocks_around(self, offset, one=False):
        """(the function, what stands before its name, what it is given in brackets) for each block of Kotlin that the place [offset]
        is in and that a function is given, ``value.apply {``, from the inside out, up to the body of a function or a class."""
        while True:
            sign, offset = self.opened_by(offset)
            if not sign:
                return
            if sign != "{":
                continue
            head, given = self.masked[max(0, offset - 600) : offset].rstrip(), ""
            head = re.sub(r"\b\w+@$", "", head).rstrip()
            if head.endswith((",", "(", "=")):  # one of the things in the brackets
                sign, opened = self.opened_by(offset)
                head = self.masked[max(0, opened - 600) : opened].rstrip() if sign == "(" else ""
            elif head.endswith(")"):
                opened = self._opened_at(len(self.masked[:offset].rstrip()) - 1 if head == self.masked[max(0, offset - 600) : offset].rstrip() else -1)
                given, head = (self.text[opened + 1 : offset].rstrip()[:-1], self.masked[max(0, opened - 600) : opened].rstrip()) if opened >= 0 else ("", "")
            said = re.split(r"[;{}\n]", head)[-1]
            if re.search(r"\b(?:class|interface|object)\b|\bfun\b(?!.*=)", said) or re.search(r"\b(?:fun|class|constructor)\s+[^{}=]*$", head):
                return
            named = re.search(r"([A-Za-z_]\w*)\s*(?:<[^()]*>)?$", head)
            if named and named.group(1) not in _NO_BLOCK_OF:
                yield named.group(1), head[: named.start()], given
            if one:
                return

    def _opened_at(self, closed):
        """Where the bracket that closes at [closed] is opened, or -1."""
        depth = 0
        for at in range(closed, max(-1, closed - 5000), -1):
            depth += (self.masked[at] in ")]}") - (self.masked[at] in "([{")
            if not depth:
                return at
        return -1

    def names_an_entry(self, offset, name):
        """Whether the place [offset] stands in an ``enum`` that has a value called [name], which comes before a class of that name."""
        while True:
            sign, offset = self.opened_by(offset)
            if not sign:
                return False
            if sign == "{" and re.search(r"\benum\b", self.head_of(offset)):
                inside = self.masked[offset + 1 : self.closed_at(offset)]
                entries = re.sub(r"\{[^{}]*\}|\([^()]*\)", "", inside).partition(";")[0]
                return re.search(rf"(?:^|,)\s*(?:@\w+\s+)*{re.escape(name)}\s*(?:,|$)", entries) is not None

    def object_of(self, number, name):
        """The place of the brace of the innermost object without a name around what line [number] declares as [name], or None."""
        return next((opened for _, opened in self.objects_around(self.offset(number, max(0, self.line(number).find(name))), 0)), None)

    def number(self, offset):
        """The number of the line that the place [offset] is on."""
        return bisect.bisect_right(self.starts, offset)

    def is_pattern(self, opened):
        """Whether what the brace of a JavaScript file at [opened] opens takes an object apart, ``const { name } = it``, ``({ name }) =>``."""
        after = self.masked[self.closed_at(opened) + 1 :][:400]
        if re.match(r"\s*(?::[^;{}()=]*)?=(?![=>])|\s*(?::[^(){}]*)?(?:,[^(){}]*)?\)\s*(?::[^={};]*)?(?:=>|\{)", after) or re.search(r"\b(?:const|let|var)\s*$", self.masked[max(0, opened - 40) : opened]):
            return True
        sign, around = self.opened_by(opened)
        return sign == "{" and self.is_object(around) == "object" and self.is_pattern(around)

    def closed_at(self, opened):
        """Where the bracket at [opened] is closed, or the end of the file."""
        depth = 0
        for found in re.compile(r"[()\[\]{}]").finditer(self.masked, opened):
            depth += 1 if found.group() in "([{" else -1
            if not depth:
                return found.start()
        return len(self.masked)

    def opened_by(self, offset):
        """(the bracket the place [offset] stands in, its place): ("", -1) at the top of the file or of an expression in a string,
        or where it is far."""
        depth = 0
        for at in range(offset - 1, max(self.expression_at(offset), offset - 20_000) - 1, -1):
            sign = self.masked[at]
            if sign in ")]}":
                depth += 1
            elif sign in "([{":
                if not depth:
                    return sign, at
                depth -= 1
        return "", -1


def _whole(graph, model):
    """[model] with the methods among its symbols that the graph keeps apart: those without a body, or on one line; and each
    function of a JavaScript or Java file in the scope of what it stands in: the line patterns go by how deep a line is, and take a
    function in a method for a method, and one after a class for one of it."""
    symbols = sorted([*model.get("syms", ()), *model.get("bare", ())], key=lambda symbol: (symbol["s"], -symbol["e"]))
    if model.get("lang") in ("javascript", "typescript", "java"):
        symbols = _in_what_holds_them(symbols, graph.CLASS_KINDS)
    elif not model.get("bare"):
        return model
    return dict(model, syms=symbols)


def _in_what_holds_them(symbols, classes):
    """[symbols], in the order of their lines, with the scope of each function that of the innermost one around it."""
    found, around = [], []  # around: (last line, first line, label, whether a class)
    for symbol in symbols:
        while around and around[-1][0] < symbol["s"]:
            around.pop()
        holder = next((each for each in reversed(around) if each[1] < symbol["s"] or each[3]), None)
        is_class = symbol["k"] in classes
        if not is_class:
            scope = holder[2] if holder else ""
            symbol = dict(symbol, sc=scope, k="method" if scope and symbol["k"] == "function" else "function" if not scope and symbol["k"] == "method" else symbol["k"])
        found.append(symbol)
        around.append((symbol["e"], symbol["s"], f"{symbol['sc']}.{symbol['n']}" if symbol["sc"] else symbol["n"], is_class))
    return found


def _as_it_stands(target, model):
    """[target] by its file's whole [model]: in the scope it is in and, for a function of TypeScript, with its overloads, which
    are one function."""
    here = [symbol for symbol in model.get("syms", ()) if symbol["n"] == target.name and symbol["s"] in target.lines]
    if target.lang in ("javascript", "typescript", "java") and here:
        target.scope, target.kind = here[0]["sc"], here[0]["k"]
        if target.lang != "java" and target.kind in ("function", "method"):
            same = {symbol["s"] for symbol in model["syms"] if (symbol["n"], symbol["sc"], symbol["k"]) == (target.name, target.scope, target.kind)}
            target.lines = tuple(sorted({*target.lines, *same}))
        if target.lang == "typescript" and not target.scope:  # a type and a value of one name go by one import
            lines = (S._read_text(target.path) or "").split("\n")  # skipcq: PYL-W0212
            merged = re.compile(_TS_TOP + re.escape(target.name) + r"(?![\w$])")
            target.lines = tuple(sorted({*target.lines, *(number for number, line in enumerate(lines, start=1) if merged.match(line))}))
    return target


def _models(graph, paths):
    return {path: _whole(graph, model) for path, model in graph.models_for(paths).items()}


# ----------------------------------------------------------------------------- what is renamed with it


def _holds(node, number):
    """Whether line [number] is one of the class [node]: a file may have two of one name, each in a function of its own."""
    return node.line <= number <= max(node.line, node.end or 0)


class _Family:
    """
    What a rename of [target] renames besides it: for a method, the methods of its name it overrides or that override
    it, through every class of the project above and below; "rows" are their lines, {(path, line): how sure}, "types"
    the classes among which the method is one, {(path, label)}, and "outside" what those stand on that the project does
    not declare.
    """

    def __init__(self, graph, root, target, model):
        self.graph, self.root, self.target = graph, root, target
        self._heads, self._bare, self._files, self._with_companions = {}, {}, {}, {}  # see _head, _in_an_object, _companion_at
        self._objects = {}  # see _object_at
        if len(target.lines) > 1 and target.lang in ("java", "kotlin"):
            around = [self._object_at(target.path, line, model) for line in target.lines]
            target.lines = tuple(line for line, each in zip(target.lines, around) if each == around[0])
        self.rows = {(target.path, line): EXACT for line in target.lines}
        self.nodes = [target]
        self.types = {}
        self.levels = {}  # how sure each of them is one, by the same key
        self.outside = set()
        self.notes = []
        self.overrides = False  # whether a class above declares it
        self.unnamed = False  # whether it is a method of an object without a name
        self.private = self.static = self.all_static = False  # of the method with its overloads: all private, any static, all static
        self.bases = S.BASES.Bases(graph, S, root, self._model)
        self._climbed = set()
        self._searched = set()
        if target.member and graph._family(target.lang) in TYPED:  # skipcq: PYL-W0212
            self._gather(model)

    def _gather(self, model):
        """Counts in what is renamed besides the method [target], whose file's model is [model]: by the class it is one of, or by what the
        object without a name stands on."""
        graph, target = self.graph, self.target
        made = self._made_of(model)
        self.unnamed = made is not None
        if self.unnamed:
            self.outside |= {name for name in made if not self.meant(name, target.path)}
            self._stand_on([each for name in made for each in self.meant(name, target.path)])
            return
        owner = next((s for s in model["syms"] if s["k"] in graph.CLASS_KINDS and graph._label(s) == target.scope), None)  # skipcq: PYL-W0212
        node = graph.Node(target.path, owner, target.lang) if owner is not None else None
        if self._alone(owner):
            self._take_all_of(node)
        elif node is not None and self._nameless(target.path, target.line) is not None:
            self._of_a_companion(node)
        elif node is not None:
            self._grow([(node, EXACT)])
            self.overrides = any(self.handed(each, node) for each, _ in self.above(node)[0])
        else:
            self._stand_on(self._written_as(model))

    def _take_all_of(self, owner):
        """The same for a method of the class [owner] that none overrides; None for no class."""
        if owner is not None:
            self._take_overloads(owner)
            self._hand_down(owner)

    def _of_a_companion(self, owner):
        """The same for a method of a companion without a name that no tree read, which seems to be one of the class [owner] around it."""
        self._take_overloads(owner)
        self._count_in(owner, EXACT)
        above = self.companion_of(*self._companion_at(self.target.path, self.target.line))
        self._stand_on([each for words in above for each in self.meant(".".join(words), self.target.path)])

    def _stand_on(self, written):
        """The same for a method of an object that is made of the classes [written], [(class, how sure)]: one of them that has only what is private to it
        ties nothing to the object, but what that stands on does."""
        from_there = []
        for node, sure in written:
            if self._declared(node) and not self._given_by(node):
                from_there += [(up, min(sure, level)) for up, level in self.above(node)[0] if self.handed(up, node)]
            else:
                from_there.append((node, sure))
        self.overrides = any(self.has_from_above(node) for node, _ in from_there)
        self._grow(from_there)

    def _given_by(self, node):
        """The method's symbols in the class [node] that an object made of it, where the method is, has from there."""
        return [symbol for symbol in self._declared(node) if self.reaches(node, symbol["s"], self.target)]

    def _take_overloads(self, owner):
        """Counts in what else the class [owner] calls so: which of its overloads a call means takes the types of what
        it is given to say, and _take counts them all in for a method that others may override."""
        for symbol in self._declared(owner):
            if (owner.path, symbol["s"]) not in self.rows:
                self.rows[owner.path, symbol["s"]] = EXACT
                self.nodes.append(self.graph.Node(owner.path, symbol, owner.lang))

    def _alone(self, owner):
        """Whether the method is one that none overrides: private, or a static one, with each of its overloads."""
        name = self.target.name
        numbers = {*self.target.lines, *(symbol["s"] for symbol in (self._declared(self.graph.Node(self.target.path, owner, self.target.lang)) if owner is not None else ()))}
        lines = (S._read_text(self.target.path) or "").split("\n")  # skipcq: PYL-W0212
        heads = [lines[number - 1][: max(0, lines[number - 1].find(name))] for number in numbers if number <= len(lines)]
        private = [re.search(r"\bprivate\b", head) is not None for head in heads]
        static = [re.search(r"\bstatic\b", head) is not None for head in heads]
        self.private = all(private)
        self.static = any(static) and not self.private
        self.all_static = all(static)
        return all(map(any, zip(private, static))) or (self.target.lang == "python" and name.startswith("__"))

    def _hand_down(self, owner):
        """Counts in the classes below [owner] that a static method of it can be called by the name of, or alone in: all but
        those with one of their own and what is below them."""
        if not self.static or self._is_an_interface(owner):
            return
        self.types[owner.path, owner.label] = owner
        todo = [owner]
        while todo and len(self.types) < MAX_SUBTYPES:
            node = todo.pop()
            for each in self.bases.subtypes(node, 1, MAX_SUBTYPES)[0]:
                if each.node is not None and (each.path, each.node.label) not in self.types:
                    self._model(each.path)
                    if not self._declared(each.node) and self.reaches(owner, self.target.line, each.node):
                        self.types[each.path, each.node.label] = each.node
                        todo.append(each.node)

    def has_from_above(self, node):
        """Whether the class [node] declares the method or stands on one that does."""
        return bool(self._declared(node)) or any(self.handed(each, node) for each, _ in self.above(node)[0])

    def handed(self, each, node):
        """The method's symbols in the class [each] that the class [node], that one or one that stands on it, has from there."""
        return [symbol for symbol in self._declared(each) if each.key == node.key or self.reaches(each, symbol["s"], node)]

    def reaches(self, owner, number, node):
        """Whether the class [node], which stands on [owner], has what that declares in line [number]: in Java and Kotlin not what is private,
        and in Java neither a static method of an interface nor, in another package, one that does not say who sees it."""
        if self.graph._family(owner.lang) != "jvm":  # skipcq: PYL-W0212
            return True
        head = self._head(owner.path, number)
        if re.search(r"\bprivate\b", head):
            return False
        if owner.lang != "java":
            return True
        if self._is_an_interface(owner):
            return re.search(r"\bstatic\b", head) is None
        return re.search(r"\b(?:public|protected)\b", head) is not None or self._model(owner.path).get("pkg", "") == self._model(node.path).get("pkg", "")

    def _is_an_interface(self, node):
        """Whether the class [node] is an interface of Java: what one declares is public, and a static method of it is its own alone."""
        return node.lang == "java" and re.search(r"\binterface\s*$", self._head(node.path, node.line, node.name)) is not None

    def _head(self, path, number, name=None):
        """What line [number] of [path] and those before it say of what is declared there before its name, the method's or [name]:
        ``private static int``."""
        if (path, number) not in self._heads:
            if path not in self._bare:
                self._bare[path] = self.graph.without_comments(S._read_text(path) or "", self.graph._language(path)).split("\n")  # skipcq: PYL-W0212
            line = "".join(self._bare[path][number - 1 : number])
            named = re.search(rf"(?<![\w$]){re.escape(name or self.target.name)}(?![\w$])", line)
            above = self._bare[path][max(0, number - 4) : number - 1]
            if self.graph._language(path) == "kotlin":  # skipcq: PYL-W0212  # nothing ends the line before there
                above = above[len(above) - next((at for at, each in enumerate(reversed(above)) if not _KOTLIN_MARKS.fullmatch(each)), len(above)) :]
            self._heads[path, number] = re.split(r"[;{}]", "\n".join([*above, line[: named.start()] if named else line]))[-1]
        return self._heads[path, number]

    def _made_of(self, model):
        """The names of what the object without a name stands on whose method the target is, ``new Job() { void go() { } }``; None for
        any other method."""
        if self.target.lang not in ("java", "kotlin"):
            return None
        return self._object_with(self.target.path, self.target.line, model)

    def _object_with(self, path, number, model):
        """The names of what the object without a name stands on that line [number] of the file [path] declares the method for, or None."""
        opened = self._object_at(path, number, model)
        return None if opened is None else self._files[path].object_made_at(opened)

    def _object_at(self, path, number, model):
        """The place of the brace of that object, or None."""
        if (path, number) not in self._objects:
            self._objects[path, number] = self._look_for_object(path, number, model)
        return self._objects[path, number]

    def _look_for_object(self, path, number, model):
        """What _object_at keeps."""
        if path not in self._files:
            self._files[path] = _File(self.graph, path, model, 0, (self.target.name, "")) if _AN_OBJECT.search(S._read_text(path) or "") else None  # skipcq: PYL-W0212
        file = self._files[path]
        if file is None or number > len(file.lines):
            return None
        sign, opened = file.opened_by(file.offset(number, max(0, file.line(number).find(self.target.name))))
        return opened if sign == "{" and file.object_made_at(opened) is not None else None

    def is_private(self, node):
        """Whether the definition [node] of Kotlin or Java is private."""
        return re.search(r"\bprivate\b", self._head(node.path, node.line)) is not None

    def is_of_an_object(self, node):
        """Whether the definition [node] is that of an object without a name in what it is said to stand in."""
        return node.lang in ("java", "kotlin") and self._object_with(node.path, node.line, self._model(node.path)) is not None

    def is_in_a_companion(self, node):
        """Whether the definition [node] of Kotlin is declared straight in a companion object."""
        return node.lang == "kotlin" and self._companion_at(node.path, node.line) is not None

    def _companion_at(self, path, number):
        """(the file, the place of its brace) of the companion object of Kotlin that line [number] of the file [path] declares the method in, or None."""
        if path not in self._with_companions:
            text = S._read_text(path) or ""  # skipcq: PYL-W0212
            self._with_companions[path] = _File(self.graph, path, self._model(path), 0, (self.target.name, "")) if re.search(r"\bcompanion\s", text) else None
        file = self._with_companions[path]
        if file is None or number > len(file.lines):
            return None
        named = re.search(rf"\b{re.escape(self.target.name)}\b", file.line(number))
        opened = file.brackets.around(file.offset(number, named.start() if named else 0))
        return (file, opened) if file.is_companion(opened) else None

    def _nameless(self, path, number):
        """The place of the brace of that companion where it has no name and is no class of the file's model, so that what it has seems to be of the class
        around it; None for any other."""
        at = self._companion_at(path, number) if path.endswith((".kt", ".kts")) else None
        if at is None or _name_at(*at) or any(each["n"] == "Companion" and each["s"] <= number <= (each["e"] or each["s"]) for each in at[0].model["syms"]):
            return None
        return at[1]

    @staticmethod
    def companion_of(file, opened):
        """[the names, in their parts] of what the companion whose brace is at [opened] in [file] stands on."""
        head = re.sub(r"\bobject\s+`?\w+`?", "object", _flat(file.masked[file.kotlin_classes[opened][0][0] : opened]).rstrip())
        made = _KOTLIN_OBJECT.search(head)
        return _stands_on(made) if made else []

    def below_of(self, node):
        """The classes of the project below [node]."""
        return [each.node for each in self.bases.subtypes(node, FAMILY_DEPTH, MAX_SUBTYPES)[0] if each.node is not None]

    def _written_as(self, model):
        """The classes an object without a name is written as, for a method of one: ``object : Shape { ... }``."""
        pattern = self.graph._ANON.get(self.target.lang)  # skipcq: PYL-W0212
        if pattern is None:
            return []
        lines = (S._read_text(self.target.path) or "").split("\n")  # skipcq: PYL-W0212
        enclosing = self.graph._enclosing(model, self.target.line - 1)  # skipcq: PYL-W0212
        written = re.compile(pattern.format(name=r"([A-Z][\w$]*)"))
        for number in range(self.target.line, (enclosing["s"] if enclosing else 1) - 1, -1):
            found = written.search(lines[number - 1])
            if found:
                return self.meant(re.search(rf"(?:[\w$]+\.)*{re.escape(found.group(1))}$", found.group(0)[: found.end(1) - found.start()]).group(0), self.target.path)
        return []

    def meant(self, name, path):
        """[(class, how sure)] that a type called [name] in the file [path] may be."""
        words = tuple(name.split("."))
        return self.bases.meant(self.graph.Node(path, {"n": "", "k": "class", "s": 0, "e": 0, "sc": ""}, self.graph._language(path)), words)[0]  # skipcq: PYL-W0212

    def _model(self, path):
        """The model of the file [path], where the graph's own weighing looks for what a class stands on."""
        known = self.graph._target_models()  # skipcq: PYL-W0212
        if path not in known:
            known[path] = _models(self.graph, [path]).get(path, {})
        return known[path]

    def above(self, node):
        """([(class, how sure)] the class [node] stands on, whatever is between; the names of those the project does not
        declare)."""
        found, outside, seen, todo = [], set(), {node.key}, [(node, EXACT)]
        while todo:
            each, sure = todo.pop()
            parents, unseen, elsewhere = self.bases.of(each)
            outside |= unseen | elsewhere
            for parent, level in parents.values():
                if parent.key not in seen:
                    seen.add(parent.key)
                    found.append((parent, min(level, sure)))
                    todo.append((parent, min(level, sure)))
        return found, outside

    def has_it(self, node):
        """How sure it is that what an object of the class [node] has of the name is the renamed method, OTHER where it is not, by the
        class that comes first of those it stands on; None where none of the project's is seen to have one."""
        if self.static and node.lang == "java" and all(sure != UNSURE for _, sure in self.above(node)[0]):
            return self._of_all(node)
        if self._declared(node):
            return self._its_own(node, node)
        above = self.above(node)[0]
        said = {min(sure, self._its_own(each, node)) for each, sure in above if self.handed(each, node)}
        if len(said) < 2:
            return next(iter(said), None)
        if any(sure == UNSURE for _, sure in above):
            return UNSURE
        first = next((each for each in self.bases.in_order(node)[1:] if self.handed(each, node)), None)
        return None if first is None else self.has_it(first)

    def _its_own(self, each, node):
        """How sure it is that one of those that the class [node] has from the class [each] is the renamed method."""
        return max(self.rows.get((each.path, symbol["s"]), OTHER) for symbol in self.handed(each, node))

    def _of_all(self, node):
        """The same of a static method for the Java class [node], which has those of what it stands on besides its own, but for one that
        its own hides, as that takes the same: UNSURE where not all of them are renamed. None for no class that has any."""
        said = {}
        for each in self.bases.in_order(node):
            for symbol in self.handed(each, node):
                said.setdefault(self._takes(each.path, symbol["s"]), self.rows.get((each.path, symbol["s"]), OTHER))
        return None if not said else UNSURE if OTHER in said.values() and set(said.values()) != {OTHER} else min(said.values())

    def _takes(self, path, line):
        """The types of what the Java method in the [line] of the file [path] takes, as they are written."""
        text = "\n".join((S._read_text(path) or "").split("\n")[line - 1 : line + 20])  # skipcq: PYL-W0212
        found = re.search(rf"(?<![\w$]){re.escape(self.target.name)}\s*(?=\()", text)
        return tuple(re.sub(r"@[\w.]+(?:\([^()]*\))?\s*|\bfinal\s+", "", given).rpartition(" ")[0].strip() for given in _given(text[found.end() :])) if found else None

    def unseen_above(self, node):
        """The names of the project's that the class [node] stands on, whatever is between, and that are not seen to be a class."""
        return {name for each in (node, *(up for up, _ in self.above(node)[0])) for name in self.bases.of(each)[1]}

    def _declared(self, node):
        """The method's symbols in the class [node]."""
        name, model = self.target.name, self._model(node.path)
        found = [s for s in model["syms"] if s["n"] == name and s["sc"] == node.label and s["k"] not in self.graph.CLASS_KINDS]
        if node.lang not in ("java", "kotlin"):
            return found
        found = [s for s in found if _holds(node, s["s"]) and self._object_with(node.path, s["s"], model) is None]
        apart = [s for s in found if self._nameless(node.path, s["s"]) is not None]  # those of a companion are none of an object of its class
        if self._nameless(self.target.path, self.target.line) is None:
            return [s for s in found if s not in apart]
        return apart if (node.path, node.label) == (self.target.path, self.target.scope) else found

    def _count_in(self, node, level):
        self.types[node.path, node.label] = node
        self.levels[node.path, node.label] = max(level, self.levels.get((node.path, node.label), level))

    def is_unsure(self, node):
        """Whether the class [node] is one of those that the method may be of, and not surely."""
        return self.levels.get((node.path, node.label), EXACT) == UNSURE

    def _take(self, node, level):
        """Counts the class [node] in, and the method where it declares it; whether it does."""
        self._count_in(node, level)
        mine = self._declared(node)
        for symbol in mine:
            place = (node.path, symbol["s"])
            if place not in self.rows:
                self.nodes.append(self.graph.Node(node.path, symbol, node.lang))
            self.rows[place] = max(level, self.rows.get(place, level))
        return bool(mine)

    def _grow(self, todo):
        """Follows the classes of [todo] up to what they stand on and, from each that declares the method, down to what
        stands on it, until no class is left that was not looked at."""
        while todo:
            node, level = todo.pop()
            declares = self._take(node, level)  # each time: two ways to a class may be sure of it to different degrees
            if node.key in self._climbed:
                continue
            self._climbed.add(node.key)
            parents, outside = self.above(node)
            self.outside |= outside
            for parent, sure in parents:
                if self.handed(parent, node):
                    todo.append((parent, min(level, sure)))
                elif self._declared(parent):  # its own alone, ``private void close()``
                    continue
                self._count_in(parent, min(level, sure))
            if declares and node.key not in self._searched:
                todo += self._below(node, level)

    def _below(self, node, level):
        """[(class, how sure)] of what stands on the class [node]; the objects without a name among them are taken at once."""
        found, notes = self.bases.subtypes(node, FAMILY_DEPTH, MAX_SUBTYPES)
        found = [each for each in found if each.node is None or self.handed(node, each.node)]
        self.notes += notes
        self._searched.add(node.key)
        lines = self.graph._overrides(found, self.target.name)  # skipcq: PYL-W0212
        for each in found:
            self._model(each.path)
            if each.node is None:
                for number in lines.get(id(each), ()):
                    self.rows.setdefault((each.path, number), min(level, each.level))
            else:
                self._searched.add(each.node.key)
        return [(each.node, min(level, each.level)) for each in found if each.node is not None]


# ----------------------------------------------------------------------------- what a call of Kotlin by the name alone means


_KOTLIN_WHOLE = {"Int", "Long", "Short", "Byte", "UInt", "ULong", "UShort", "UByte"}
_KOTLIN_BROKEN = {"Float", "Double"}
_KOTLIN_NUMBERS = _KOTLIN_WHOLE | _KOTLIN_BROKEN
_KOTLIN_ABOVE = {**{each: {"Number", "Comparable"} for each in _KOTLIN_NUMBERS}, "String": {"CharSequence", "Comparable"}, "Char": {"Comparable"}, "Boolean": {"Comparable"}}
_KOTLIN_HOLDERS = {f"{kind}{each}" for each in ("List", "Set", "Map", "Collection") for kind in ("", "Mutable")} | {"Array", "Sequence", "Iterable"}
_KOTLIN_KNOWN = _KOTLIN_ABOVE.keys() | _KOTLIN_HOLDERS | {"CharSequence", "Number", "Comparable", "Unit"}  # the types that no class of a project is one of
_JAVA_PLAIN = {"int": "Int", "long": "Long", "short": "Short", "byte": "Byte", "float": "Float", "double": "Double", "boolean": "Boolean", "char": "Char", "Integer": "Int", "Character": "Char", "Object": "Any"}
_KOTLIN_GIVEN = r"(?:<[\w\s,.?<>]*>)?\((?:[^()]|\((?:[^()]|\([^()]*\))*\))*\)"  # what a function is given, up to the end
_KOTLIN_WRITTEN = (  # (what a value is written as, its type; "whole" for a number that may be of any type of whole ones)
    (re.compile(r"-?\s*(?:0[xXbB])?\d[\d_a-fA-F]*"), "whole"),
    (re.compile(r"-?\s*(?:0[xXbB])?\d[\d_a-fA-F]*L"), "Long"),
    (re.compile(r"-?\s*[\d_]*\.\d[\d_]*(?:[eE][+-]?\d+)?"), "Double"),
    (re.compile(r"-?\s*[\d_]*\.?\d[\d_]*[fF]"), "Float"),
    (re.compile(r'"(?:[^"\\\n]|\\.)*"(?:\s*\+.*)?|"""(?:(?!""").)*"""', re.DOTALL), "String"),
    (re.compile(r"'(?:[^'\\\n]|\\[^\n]+)'"), "Char"),
    (re.compile(r"true|false"), "Boolean"),
    (re.compile(r"null"), "null"),
    (re.compile(r"\{.*\}?|(?:[\w.]+)?::\w+", re.DOTALL), "->"),
    (re.compile(rf"[a-z]*[aA]rrayOf{_KOTLIN_GIVEN}"), "Array"),
    (re.compile(rf"(?:mutableL|l)istOf{_KOTLIN_GIVEN}|emptyList\(\)"), "List"),
    (re.compile(rf"(?:mutableS|s)etOf{_KOTLIN_GIVEN}|emptySet\(\)"), "Set"),
    (re.compile(rf"(?:mutableM|m)apOf{_KOTLIN_GIVEN}|emptyMap\(\)"), "Map"),
)


def _cut(file, opened):
    """[(first, after the last)] of the places of what stands between the brackets that open at [opened] in a file of Kotlin or Java, cut at
    its commas but for those between the signs of a type, ``Map<String, Int>``."""
    first = opened + 1
    flat, before = _flat(file.masked[first : file.closed_at(opened)]).replace("->", "  "), None
    while flat != before:
        before, flat = flat, re.sub(r"(?<=\w)<[^<>]*>", lambda each: "_" * len(each.group()), flat)
    ends = [found.start() for found in re.finditer(",", flat)] + [len(flat)]
    return [(first + start, first + end) for start, end in zip([0, *(end + 1 for end in ends)], ends) if file.text[first + start : first + end].strip()]


def _values_given(file, at):
    """[(the name it is given by or "", what is given)] of the call of Kotlin whose name begins at [at]; None for no call. A block after the
    brackets comes last, by the name "{"."""
    called = _KOTLIN_CALL.match(file.masked, at)
    if called is None:
        return None
    if called.group(1) == "{":
        return [("{", "{")]
    opened, given = called.start(1), []
    for first, last in _cut(file, opened):
        named = re.match(r"\s*(\w+)\s*=(?!=)", file.masked[first:last])
        given.append((named.group(1) if named else "", file.text[first + (named.end() if named else 0) : last].strip()))
    return given + [("{", "{")] * (re.compile(r"[ \t]*\{").match(file.masked, file.closed_at(opened) + 1) is not None)


def _asked_by(file, at):
    """[(name, type, whether it may be left out, whether it takes any number)] of the function of Kotlin or Java whose name is declared at
    [at]; None where they are not seen."""
    called = _KOTLIN_CALL.match(file.masked, at)
    if called is None or called.group(1) == "{":
        return None
    asked = []
    for first, last in _cut(file, called.start(1)):
        written = re.sub(r"@[\w.:]+(?:\([^()]*\))?\s*|\b(?:final|crossinline|noinline)\s+", "", file.masked[first:last]).strip()
        if file.lang == "java":
            named = re.fullmatch(r"(.*?)(\.\.\.)?\s*\b(\w+)", written, re.DOTALL)
            asked.append((named.group(3), _JAVA_PLAIN.get(named.group(1).strip(), named.group(1).strip()), False, bool(named.group(2))) if named else ("", "", False, False))
            continue
        named = re.match(r"(vararg\s+)?(\w+)\s*:\s*((?:->|[^=])*)(=)?", written)
        asked.append((named.group(2), re.sub(r"\s+", " ", named.group(3)).strip(), bool(named.group(4)), bool(named.group(1))) if named else ("", "", False, False))
    return asked


class _KotlinCalls:
    """
    What a call of Kotlin by the name alone, through ``this`` or through the name of a class means, as Kotlin looks it up: of the functions of the name that are around it,
    from the inside out, the first that can be seen from there and takes what it is given. [rename] is the _Rename that weighs the call.
    """

    def __init__(self, rename):
        self.rename, self.family, self.graph = rename, rename.family, rename.graph
        self._at, self._extending, self._asked = {}, [], {}
        for node in [*self.family.nodes, *rename.rivals]:
            home = self._home(node)
            (self._at.setdefault(home, []) if home[1] is not None else self._extending).append(node)

    def _file(self, node):
        return self.rename._file_at(node.path)  # skipcq: PYL-W0212

    def _place(self, node):
        """The place of the name in the line that declares [node]."""
        return self._file(node).offset(node.line, max(0, self.rename._declared_at(self._file(node), node.line)))  # skipcq: PYL-W0212

    def _home(self, node):
        """(the path, where the bracket opens) of what the definition [node] stands straight in, for one of Java the name of its class instead,
        and None for an extension: that is one of what it extends."""
        if node.lang != "kotlin":
            return node.path, node.scope
        if self.rename._extends(node):  # skipcq: PYL-W0212
            return node.path, None
        return node.path, self._file(node).brackets.around(self._place(node))

    def verdict(self, file, site):
        """(how sure it is that the call [site] is one of what is renamed, why); None where what is around it does not say."""
        at = _place_of(file, site)
        given, around = _values_given(file, at), self._looked_through(file, site, at)
        if given is None:
            return None
        if around is None:
            return (OTHER, "") if self._is_of_another(file, site, at, given) else None
        groups = self._as_far_as_known(around)
        meant, told = self._meant(file, at, given, groups, False)
        if not told or len({self._ours(node) for node, _ in meant}) > 1:
            meant, told = self._meant(file, at, given, groups, True)
        said = {self._ours(node) for node, _ in meant}
        if not told or not said:
            return None
        if len(said) == 1 and UNSURE not in said:
            return said.pop(), ""
        others = [self.rename._at(node) for node, _ in meant if self._ours(node) != EXACT]  # skipcq: PYL-W0212
        return UNSURE, f"it may as well be the one of {others[0]}"

    def _is_of_another(self, file, site, at, given):
        """Whether the call [site] at [at] of [file], which is on a value and is [given] that, surely means none of what is renamed."""
        return self._is_on_an_object(file, at) or self._takes_another(file, at, given) or self._cannot_see_it(file, site, at, given)

    def _takes_another(self, file, at, given):
        """Whether what is [given] to the call at [at] of [file] surely fits none of the functions that are renamed, and does fit another."""
        nodes = [*self.family.nodes, *self.rename.rivals]
        fits = {self._ours(node) != OTHER for node in nodes if self._takes(file, at, given, node, True) != OTHER}
        return fits == {False}

    def _cannot_see_it(self, file, site, at, given):
        """Whether the call [site] at [at] of [file] is on a value of a class on which none of what is renamed can be seen from there, so that it is of an
        extension that takes what is [given] to it."""
        if not any(self._ours(node) == OTHER and self._takes(file, at, given, node, True) != OTHER for node in self._extending):
            return False
        kind = self._type_of(file, at, site["receiver"] or "")
        classes = self.family.meant(kind, file.path) if kind and re.fullmatch(r"\w+", kind) else []
        return len(classes) == 1 and not any(self._is_seen(file, at, node, classes[0][0]) for node in self.family.nodes)

    @staticmethod
    def _as_far_as_known(around):
        """[each] of the things [around] a call up to the first that is not known, None: what is further out counts only where the call is surely of
        one before that."""
        groups = []
        for group in around:
            groups.append(group)
            if group is None:
                break
        return groups

    def _is_on_an_object(self, file, at):
        """Whether the call at the place [at] of [file] is on a value that is declared as the class around the companion which the renamed method is of,
        or on one made there: that has none of what the companion has."""
        target = self.rename.target
        on = re.search(r"(?:(?<![\w$)\]>.?!:])(\w+)|(?<![\w$.])([A-Z]\w*)\s*\((?:[^()]|\([^()]*\))*\))\s*[?!]{0,2}\.\s*$", file.masked[max(0, at - 200) : at])
        if on is None or not all(map(self.family.is_in_a_companion, self.family.nodes)):  # one that is of an interface too can be called on that
            return False
        owner = self._file(target)
        around = owner.kotlin_classes[self._home(target)[1]][1]
        return (on.group(2) or self._declared_as(file, at, on.group(1))) == (_name_at(owner, around) if around >= 0 else "")

    def _looked_through(self, file, site, at):
        """What the call [site] at the place [at] is looked for in, see _around and _of_a_type; None for one on a value."""
        before = file.masked[max(0, at - 200) : at]
        itself = re.search(r"(?<![\w$.])this(@\w+)?\s*\.\s*$", before)
        if itself:
            return self._around(file, site, at, itself.group(1) or "@")
        named = re.search(r"(?<![\w$)\]>.?!:])((?:\w+\s*\.\s*)*[A-Z]\w*)\s*\.\s*$", before)
        if named:
            return self._of_a_type(file, at, _words_of(named.group(1)))
        return self._around(file, site, at, None) if site["receiver"] is None else None

    def _ours(self, node):
        return self.family.rows.get((node.path, node.line), OTHER)

    def _meant(self, file, at, given, groups, typed):
        """([(definition, how sure)] of those of the [groups] that the call at [at] may mean, by how many values are [given] to it, and where it
        is [typed] by their types; whether there is none that is not known)."""
        found, before, named = [], set(), any(name not in ("", "{") for name, _ in given)
        for group in groups:
            if group is None:
                return found, False
            fits = [(node, sure) for node, sure in self._fitting(file, at, given, group, typed) if self._signature(node, named) not in before]
            found += fits
            if any(sure == EXACT for _, sure in fits):
                break
            before |= {self._signature(node, named) for node, _ in fits if (node, EXACT) in group} - {None}
        return found, True

    def _fitting(self, file, at, given, group, typed):
        """Those of the [group] that take what is [given], and how sure it is that it is meant for them."""
        fits = [(node, min(sure, self._takes(file, at, given, node, typed))) for node, sure in group]
        fits = [(node, sure) for node, sure in fits if sure != OTHER]
        if len({self._ours(node) for node, _ in fits}) < 2:
            return fits
        exactly = [(node, sure) for node, sure in fits if len(self._asked_of(node) or ()) == len(given)]
        return exactly if any(sure == EXACT for _, sure in exactly) else fits  # before one that has more, which may be left out

    def _asked_of(self, node):
        """What the function [node] takes, see _asked_by."""
        key = node.path, node.line
        if key not in self._asked:
            self._asked[key] = _asked_by(self._file(node), self._place(node))
        return self._asked[key]

    def _signature(self, node, named):
        """What the function [node] takes, as far as it says whether another takes the same, with the names where the call is [named] by them: None
        where that is not seen."""
        asked = self._asked_of(node)
        if asked is None or any(not kind or self._is_open(kind) for _, kind, _, _ in asked):
            return None
        return tuple((name if named else "", *rest) for name, *rest in asked)

    @staticmethod
    def _is_open(kind):
        """Whether the type written as [kind] may be a parameter of the function or the class, ``T``."""
        return re.search(r"(?<![\w.])[A-Z](?:\d|[A-Z]*)(?![\w.])", kind) is not None

    # -- what stands around a call

    def _of_a_type(self, file, at, words):
        """[(definition, how sure it is that it is there)] of each thing that has what is called on the type which the names [words] are of: an object,
        or the companion of a class; None for one of which it is not known what it has."""
        meant = self.family.meant(".".join(words), file.path)
        if len(meant) != 1 or meant[0][0].lang != "kotlin":
            yield None
            return
        node, sure = meant[0]
        owner = self._file(node)
        opened = owner.kotlin_class_of(node)
        if opened >= 0 and owner.kotlin_classes[opened][0][1] != "object":
            yield self._of_companions(file, at, owner, opened, sure)
        else:
            found = self._of_the_class(file, at, node, sure, True) if opened >= 0 else None
            yield found and found[0]

    def _around(self, file, site, at, label):
        """The same of each thing around the place [at] that can have the name, from the inside out: of all for a use by the name alone, of the first
        that is an object for the [label] "@", ``this.``, and of the class of that name for another, ``this@App.``."""
        if label is None:
            yield from self._within_the_functions(file, at)
        if self._is_asked_what_it_is(file, at):
            yield None
            return
        for kind, where, what in self._scopes(file, site, at, label):
            if kind == "":
                yield None
            elif kind == "class":
                yield from self._of_a_class(file, at, where, what)
            else:
                yield from self._of_an_object(file, at, kind, where, what)
        if label is None:
            yield from self._at_the_top(file, at)

    def _scopes(self, file, site, at, label):
        """What _File.kotlin_scopes gives, as far as the [label] says that it is meant, see _around: for a block, the classes that it runs on, see
        _run_on, none for one that runs on nothing, and what an extension of a type of Kotlin's own gives for one on that; ("", 0, "") where nothing is
        meant."""
        found = False
        for kind, where, what in file.kotlin_scopes(at):
            if label not in (None, "@") and (kind != "class" or where < 0 or _name_at(file, where) != label[1:]):
                continue
            what = self._run_on(file, site, what) if kind == "block" else what
            if kind == "block" and what == ():
                continue
            yield "extension" if kind == "block" and isinstance(what, tuple) else kind, where, what
            found = found or what != "before"
            if found and label is not None:
                return
        if label is not None:
            yield "", 0, ""

    def _within_the_functions(self, file, at):
        """The functions that those around the place [at] have for themselves, before it: they come before all else."""
        opened = file.brackets.around(at)
        while opened >= 0:
            mine = [(node, EXACT) for node in self._at.get((file.path, opened), ()) if opened not in file.kotlin_classes and self._place(node) < at]
            if mine and file.object_made_at(opened) is None:
                yield mine
            opened = file.brackets.around(opened)

    @staticmethod
    def _is_asked_what_it_is(file, at):
        """Whether the function around the place [at] asks before it what ``this`` is, which then has what that has."""
        opened, declared = file.brackets.around(at), None
        while declared is None and opened >= 0:
            declared = file.kotlin_declaration(opened, at)
            at, opened = (at, opened) if declared else (opened, file.brackets.around(opened))
        return declared is not None and re.search(r"\bthis(?:@\w+)?\s*(?:\bas\b|!?\bis\b)|\bwhen\s*\(\s*this\b", file.masked[declared[0] : at]) is not None

    def _of_a_class(self, file, at, opened, how):
        """The same of the class whose brace is at [opened], where the code has an object of it or not, see kotlin_scopes: its own and those of what
        it stands on, then those of its companion and of theirs."""
        if opened < 0:
            return
        (_, keyword, *_), _ = file.kotlin_classes[opened]
        node = self._class_at(file, opened)
        above = self._above(file, opened, node)
        if above is None:
            yield None
            return
        if how == "" or how == "none" and keyword == "object":
            yield self._seen(file, at, self._members(node, (file.path, opened), above))
            yield self._extensions(file, at, {_name_at(file, opened): node, **{each.name: each for each, _ in above}})
        yield self._of_companions(file, at, file, opened, EXACT)
        for up, sure in above:
            if up.lang == "kotlin":
                yield self._of_companions(file, at, self._file(up), self._file(up).kotlin_class_of(up), sure)

    def _of_companions(self, file, at, owner, opened, sure):
        """The functions of the companion of the class whose brace is at [opened] in the file [owner], as they are seen from the place [at] of [file]."""
        found = []
        for inside in [each for each, (_, around) in owner.kotlin_classes.items() if around == opened and owner.is_companion(each)] if opened >= 0 else ():
            above = self._above(owner, inside, self._class_at(owner, inside))
            if above is None:
                return None
            found += [(node, min(sure, there)) for node, there in self._seen(file, at, self._members(None, (owner.path, inside), above))]
        return found

    def _of_an_object(self, file, at, kind, where, what):
        """The same of an object without a name that is made of the classes [what] with its brace at [where], of the class [what] that an extension is
        of, or of the classes [what], as _run_on gives them, that a block runs on."""
        named = {"block": [], "object": what, "extension": [what]}[kind]
        classes = what if kind == "block" else [each for words in named for each in self.family.meant(".".join(words), file.path)]
        own = [(node, EXACT) for node in self._at.get((file.path, where), ())] if kind == "object" else []
        of_each = [self._of_the_class(file, at, node, sure, kind != "object") for node, sure in classes or ()]
        if classes is None or None in of_each:
            yield None
            return
        yield own + [each for members, _ in of_each for each in members]
        yield self._extensions(file, at, {words[-1]: None for words in named} | {name: each for _, names in of_each for name, each in names.items()})

    def _of_the_class(self, file, at, node, sure, outside):
        """([(definition, how sure)] of what the class [node], which is as [sure] the one meant, has of the name and can be seen from the place [at] of
        [file], [outside] of it or not; {name: class} of it and of what it stands on); None where that is not known."""
        opened = self._file(node).kotlin_class_of(node) if node.lang == "kotlin" else node.label
        above = self._above(self._file(node), opened, node)
        members = None if above is None else self._seen(file, at, self._members(node, (node.path, opened), above), node if outside else None)
        return None if members is None else ([(each, min(sure, there)) for each, there in members], {node.name: node, **{up.name: up for up, _ in above}})

    def _run_on(self, file, site, block):
        """[(class, how sure)] of what the [block] of Kotlin runs on, see _File.blocks_around: () for one that runs on nothing, (its name,) for a plain type
        of Kotlin's own that has nothing of the name, None where that is not told or is no class of the project."""
        rename = self.rename
        on = rename._runs_on(file, *block)  # skipcq: PYL-W0212
        if on is None:
            return ()
        if on in _KOTLIN_ABOVE and rename.name not in _KOTLINS_OWN and not self._is_a_class(on):
            return (on,)
        if block[0] in _BLOCKS_OF_A_VALUE:
            caller = rename._around(file, site)  # skipcq: PYL-W0212
            ways = rename._classes_of(file, _handed_to(*block), site, caller)  # skipcq: PYL-W0212
            scope = "" if caller.kind == "file" else caller.label
            found = [self.family.bases.named(*rename._where(file, words, scope)) if words else [] for words in ways]  # skipcq: PYL-W0212
        else:
            found = [self.family.meant(on, file.path)] if on else []
        if len(found) != 1 or not found[0] or any(node is None for node, _ in found[0]):
            return None
        return found[0]

    def _at_the_top(self, file, at):
        """The functions at the top of a file that the place [at] of [file] can mean, and those it imports: by their names, of its package, and with all
        of another."""
        name, brought = self.rename.name, self._brought(file)
        by_name = [self._imported(parts) for parts, wildcard in brought if not wildcard]
        if None in by_name:
            yield None
            return
        yield [each for some in by_name for each in some]
        yield [(node, EXACT) for node in self._beside(file)]
        yield [each for parts, wildcard in brought if wildcard for each in self._imported([*parts, name]) or ()]
        yield self._extensions(file, at, {})

    def _beside(self, file):
        """The functions of the package of [file] at the top of a file, but for those that are another file's own."""
        package, tops = file.model.get("pkg", ""), [node for (_, home), nodes in self._at.items() if home in (-1, "") for node in nodes]
        return [node for node in tops if self.rename._package(node) == package and (node.path == file.path or not self.family.is_private(node))]  # skipcq: PYL-W0212

    def _imported(self, parts):
        """The same of an import of the whole name [parts]; None where it brings in something that is not known."""
        nodes = [node for nodes in self._at.values() for node in nodes]
        known = [node for node in nodes if self.rename._is_the_name(parts, [node])]  # skipcq: PYL-W0212
        if not known and parts[-2:-1] == ["Companion"]:
            known = self.rename._of_the_companion(parts)  # skipcq: PYL-W0212
        return [(node, EXACT) for node in known] or None

    # -- the functions of a class

    def _class_at(self, file, opened):
        """The class of the project whose brace is at [opened] in [file], as a node; None for a companion without a name that no tree read."""
        (place, *_), _ = file.kotlin_classes[opened]
        name, line = _name_at(file, opened) or "Companion", file.number(place)
        near = [each for each in file.model["syms"] if each["n"] == name and each["k"] in self.graph.CLASS_KINDS and each["s"] <= line <= (each["e"] or each["s"])]
        return self.graph.Node(file.path, near[-1], file.lang) if near else None

    def _above(self, file, opened, node):
        """[(class, how sure)] that the class [node] stands on, whose brace is at [opened]; None where one of them is not known."""
        if node is not None:
            return None if self.family.unseen_above(node) else self.family.above(node)[0]
        found = []
        for words in self.family.companion_of(file, opened):
            for each, sure in self.family.meant(".".join(words), file.path):
                found += [(each, sure), *((up, min(sure, level)) for up, level in self.family.above(each)[0])]
        return found

    def _members(self, node, key, above):
        """[(definition, how sure)] of the functions that the class [node], [key] being (its path, where its brace opens), has of the name, with those
        [above] it; None where it is said to have what is renamed and that is not among them."""
        found = [(each, EXACT) for each in self._straight_in(*key)]
        for up, sure in above:
            if up.lang == "kotlin":
                found += [(each, sure) for each in self._straight_in(up.path, self._file(up).kotlin_class_of(up))]
            else:
                found += [(each, sure) for each in self._at.get((up.path, up.label), ()) if _holds(up, each.line)]
        missed = node is not None and self.family.has_it(node) not in (None, OTHER) and not any(self._ours(each) for each, _ in found)
        return None if missed and not self.family.is_in_a_companion(self.rename.target) else found

    def _straight_in(self, path, opened):
        """The functions that stand straight in the class of [path] whose brace is at [opened], none for one without a body."""
        return self._at.get((path, opened), ()) if opened != -1 else ()

    def _seen(self, file, at, members, on=None):
        """Those of the [members] that can be seen from the place [at] of [file], [on] an object of that class or on the one the code runs on; None for
        None."""
        return None if members is None else [(node, sure) for node, sure in members if self._is_seen(file, at, node, on)]

    def _is_seen(self, file, at, node, on):
        """Whether the definition [node] of a class can be seen from the place [at] of [file], see _seen."""
        head = self.family._head(node.path, node.line)  # skipcq: PYL-W0212
        hidden = re.search(r"\b(private|protected)\b", head)
        if hidden is None:
            return True
        if node.lang != "kotlin":
            return hidden.group(1) == "protected"
        within = file.path == node.path and self._holds_it(file, at, self._home(node)[1])
        return within or hidden.group(1) == "protected" and (on is None or self._is_below(file, at, node, on))

    @staticmethod
    def _holds_it(file, at, opened):
        """Whether the place [at] is in the class of [file] whose brace is at [opened], for a companion in the one around that."""
        opened = file.kotlin_classes[opened][1] if file.is_companion(opened) else opened
        first = file.kotlin_classes[opened][0][0] if opened in file.kotlin_classes else opened  # a class can see what is its own in its head too
        return first < at < file.closed_at(opened)

    def _is_below(self, file, at, node, on):
        """Whether the place [at] of [file] is in a class that stands on the one which declares [node], and the class [on] is that class or stands on it: what
        is protected can be called on an object of one's own class, not on any of the one above."""
        own = {(each.path, each.label) for each in (on, *(up for up, _ in self.family.above(on)[0]))}
        around = [self._class_at(file, where) for kind, where, _ in file.kotlin_scopes(at) if kind == "class" and where >= 0]
        around = [each for each in around if each is not None and (each.path, each.label) in own]
        return any((up.path, up.label) == (node.path, node.scope) for each in around for up, _ in self.family.above(each)[0])

    def _extensions(self, file, at, classes):
        """The extensions of the name that are written for one of the [classes], {name: the class, None for one that is not of the project}, or for any, as
        the place [at] of [file] can mean them."""
        found = []
        for node in self._extending:
            place = self._place(node)
            words = _runs_its_code_on(self._file(node).masked[self._file(node).starts[node.line - 1] : place] + self.rename.name + "(")
            if words is not None and words[-1] not in classes and words[-1] != "Any" and not self._is_open(words[-1]):
                continue
            here = self._is_here(file, at, node, place)
            if here or not self.family.is_private(node) and (node.scope or self._is_brought(file, node)):
                exactly = words is not None and words[-1] in classes
                sure = exactly and (here or not node.scope and self._is_the_class(words, node.path, classes[words[-1]]))
                found.append((node, EXACT if sure else UNSURE))
        return found

    def _is_here(self, file, at, node, place):
        """Whether the extension [node], which is declared at [place] in its file, stands at the top of [file] or in a class around [at]."""
        around = self._file(node).brackets.around(place)
        return node.path == file.path and (around < 0 or self._holds_it(file, at, around))

    def _brought(self, file):
        """[(the words of an import of Kotlin that may bring the name into [file], whether it takes all that is there)]."""
        said = file.model.get("imp", [])
        return [(fq.split("."), wildcard) for fq, alias, wildcard in said if wildcard or (alias or fq.rpartition(".")[2]) == self.rename.name]

    def _is_brought(self, file, node):
        """Whether [file] knows what [node] defines at the top of another file by its name alone: it is of the same package, or imported."""
        package = self.rename._package(node)  # skipcq: PYL-W0212
        if package == file.model.get("pkg", ""):
            return True
        return any(".".join(parts if wildcard else parts[:-1]) == package for parts, wildcard in self._brought(file))

    def _is_the_class(self, words, path, node):
        """Whether the type written as [words] in [path] is the class [node] and no other of the name, or for None a type of Kotlin's own."""
        if node is None:
            return words[-1] in _KOTLIN_ABOVE and not self._is_a_class(words[-1])
        meant = self.family.meant(".".join(words), path)
        return [(each.path, each.line) for each, sure in meant if sure == EXACT] == [(node.path, node.line)] and len(meant) == 1

    # -- whether one takes what it is given

    def _takes(self, file, at, given, node, typed):
        """How sure it is that the function [node] takes the values [given] to the call at [at] of [file], where it is [typed] with their types."""
        asked = self._asked_of(node)
        if asked is None:
            return UNSURE
        places = self._places(given, asked, node.lang)
        if places is None or any(where not in places and not left_out and not many for where, (_, _, left_out, many) in enumerate(asked)):
            return OTHER
        if any(value.startswith("*") and not asked[where][3] for where, (_, value) in zip(places, given)):  # ``save(*all)``
            return OTHER
        kinds = [f"Array<{asked[where][1]}>" if asked[where][3] and name not in ("", "{") else asked[where][1] for where, (name, _) in zip(places, given)]
        return min((self._is_of(file, at, value, kind) if typed else UNSURE for kind, (_, value) in zip(kinds, given)), default=EXACT)

    @staticmethod
    def _places(given, asked, lang):
        """Which of what is [asked], see _asked_by, each of the values [given] is for; None where one is for none, or two are for the same."""
        names, places, index = [name for name, *_ in asked], [], 0
        for name, _ in given:
            if name in ("", "{"):
                where = index if not name else len(asked) - 1
            else:
                where = names.index(name) if name in names and lang == "kotlin" else -1
            if not 0 <= where < len(asked) or where in places and not asked[where][3]:
                return None
            places.append(where)
            index += not name and not asked[where][3]
        return places

    def _is_of(self, file, at, value, kind):
        """How sure it is that the code [value] at the place [at] of [file] is one of the type written as [kind]."""
        given = self._type_of(file, at, value)
        kind = re.sub(r"^kotlin\.(?:\w+\.)?(?=[A-Z])", "", kind.strip())
        base = re.match(r"(?:\w+\.)*(\w+)", kind)
        if given is None or not kind or self._is_open(kind):
            return UNSURE
        if "->" in kind or given == "->":
            return EXACT if "->" in kind and given == "->" else UNSURE if base is None or base.group(1) not in _KOTLIN_KNOWN and given == "->" or given not in _KOTLIN_ABOVE.keys() | {"->", "whole"} else OTHER
        if given == "null":
            return EXACT if kind.endswith("?") else OTHER
        return self._is_one(given, base.group(1), "<" in kind) if base is not None else UNSURE

    def _is_one(self, given, asked, bound):
        """How sure it is that a value of the type [given] is one of the type [asked], which is written with others where it is [bound]."""
        if asked == "Any":
            return EXACT
        if given == "whole":
            fits = asked in _KOTLIN_WHOLE or asked in _KOTLIN_ABOVE["Int"]
        elif given == asked:
            return UNSURE if bound else EXACT
        else:
            fits = asked in _KOTLIN_ABOVE.get(given, ())
        if fits:
            return UNSURE if bound else EXACT
        plain = [each == "whole" or each in _KOTLIN_KNOWN or self._is_a_class(each) for each in (given, asked)]
        if not all(plain) or not {given, asked} & (_KOTLIN_ABOVE.keys() | {"whole"}):
            return UNSURE
        return OTHER

    def _is_a_class(self, name):
        """Whether a type called [name] is surely a class of the project."""
        kinds = self.rename._defined(name)  # skipcq: PYL-W0212
        return bool(kinds) and "typealias" not in kinds

    def _type_of(self, file, at, value):
        """The type of the code [value] at the place [at] of [file], "whole" and "null" and "->" for what may be of several; None where it does not say."""
        said = next((kind for written, kind in _KOTLIN_WRITTEN if written.fullmatch(value)), None)
        if said is not None:
            return said
        made = re.fullmatch(r"([A-Z]\w*)\s*\((?:[^()]|\([^()]*\))*\)", value)
        if made:
            return made.group(1) if self._is_a_class(made.group(1)) else None
        if re.fullmatch(r"\w+(?:\.\w+)*\.(?:length|lastIndex)", value):
            return "Int"
        summed = re.fullmatch(r"(\w+)\s*[-+*/%]\s*\d+", value)
        if summed:
            of = self._declared_as(file, at, summed.group(1))
            return of if of in ("Int", "Long", "Float", "Double") or of == "String" and "+" in value else None
        return self._declared_as(file, at, value) if re.fullmatch(r"\w+", value) else None

    @staticmethod
    def _declared_as(file, at, name):
        """The type that the function around the place [at] of [file] writes for its parameter or its value [name]; None where it writes none, or several."""
        first, opened = None, file.brackets.around(at)
        while True:
            declared = file.kotlin_declaration(opened, at)
            if declared is not None and declared[1] not in _KOTLIN_TYPES:
                first = declared[0]
            if opened < 0 or opened in file.kotlin_classes:
                break
            opened = file.brackets.around(opened)
        if first is None:
            return None
        text, end = file.masked[first:at], rf"(?<![\w$.]){name}"
        written = {re.sub(r"\s", "", each) for each in re.findall(rf"{end}\s*:\s*(?!:)([\w.]+(?:<[^<>()]*>)?)\??\s*(?=[,)=\n])", text)}
        others = re.search(rf"\bva[lr]\s+{name}\b(?!\s*:)|{end}\s*->|{end}\s*,[^()\n]*->|\bva[lr]\s*\([^()]*\b{name}\b|\bfor\s*\(\s*{name}\b", text)
        said = written.pop() if len(written) == 1 and not others else ""
        return said.split(".")[-1] if said and "<" not in said else None


def _name_at(file, opened):
    """The name of the class of Kotlin whose brace is at [opened] in [file], "" for a companion without one."""
    (place, *_), _ = file.kotlin_classes[opened]
    named = re.compile(r"\w+[ \t]+`?([\w$]+)").match(file.masked, place)
    return named.group(1) if named else ""


# ----------------------------------------------------------------------------- what each place of the name is


class _Place:
    """One place the name stands: where, how sure it is a use of what is renamed (OTHER, MENTION), and why not surer."""

    __slots__ = ("column", "level", "number", "path", "text", "why")

    def __init__(self, path, number, column, text, verdict):
        self.path, self.number, self.column, self.text = path, number, column, text
        self.level, self.why = verdict


class _Rename:
    """The places of a name in the project, each weighed against the definitions a rename of [target] takes with it."""

    def __init__(self, graph, root, target, hits, new):
        self.graph, self.root, self.target, self.hits, self.new = graph, root, target, hits, new
        self.name = target.name
        self.kin = graph._family(target.lang)  # skipcq: PYL-W0212
        model = _whole(graph, graph._agreed_model(target.path, graph.models_for([target.path]).get(target.path, {})))  # skipcq: PYL-W0212
        graph._target_models()[target.path] = model  # skipcq: PYL-W0212
        self.family = _Family(graph, root, _as_it_stands(target, model), model)
        self.models = _models(graph, sorted(hits))
        self._take_twins()
        self._settle_rivals()
        self.word = re.compile(r"(?<![\w$])" + re.escape(self.name) + r"(?![\w$])")
        self.typed = target.member and self.kin in TYPED
        self.extension = self._extends(target)
        self.method = self._is_a_method(target)
        self.local = self._local_to(model)
        self.private = self._is_private(target) and (self.family.private or not self.typed)
        self.infix = re.search(r"\binfix\b", self._line_of(target).partition(target.name)[0]) is not None
        self.tests_only = self.kin == "jvm" and all(graph._is_test(node.path, root) for node in self.family.nodes)  # skipcq: PYL-W0212
        self.homes = [target]
        self._kotlin_calls = None  # see _as_kotlin_does
        self.keyed = {}  # (path, line, column) of what is an object's key and a value at once, or keeps its old name -> what is written, see _changes
        self.handed = None  # (path, line, class) of a call through super that only a class outside the project can take
        self._modules = None
        self._valued = None  # see _with_a_value
        self._old_name_at = None  # see _keeping
        self._taken_for_values = None  # see _handed_on
        self._loading_any = None  # see _any_loaders
        self._handed_names = None  # see _modules_by_name
        self._embeds = None  # see _embedded
        self._values = None  # see _has_values
        self._named = {}  # see _naming
        self._js_values = {}  # the path of a file of JavaScript -> its _JsNames
        self._values_of = {}  # the path of one of Kotlin or Java -> its _JvmValues
        self._givers = {}  # a name -> what the project gives a field of it, see _given_to
        self._fields_above = {}  # (the key of a class, a name) -> what those above it say of the field of that name, see _from_above
        self._called = {}  # see _called_values
        self._by_owner = None  # see _rivals_of_classes
        self._read_whole = {}  # the path of a file with such a class -> its _File
        self._asked_in = {}  # the path of a file -> see _asked_classes
        self._aboves = {}  # the key of a class -> those of itself and of every one it stands on
        self._belows = {}  # the key of a class -> every one below it
        self._named = {}  # the name of a class -> on how many lines it is named
        self._bodies = {}  # see _body_of
        self._imported = {}  # see _named_in_an_import
        self._ours = {}  # see _is_ours
        self._tops = {}  # see _has_the_name
        self.facade = self._facade()
        self.types = {}  # name -> what the definitions of the project called so are, as asked for
        self.added = set()  # the types added to the module from other files, see _take_added
        self.beside = set()  # the declaration files of the homes, see _declared_beside
        if not target.scope and self.kin in ("python", "js"):
            self._follow_exports()
        else:
            self._declared_beside(target.path)
        self._settle_rivals()
        self._take_added()
        if self.added:
            self._settle_rivals()

    @staticmethod
    def _line_of(node):
        lines = (S._read_text(node.path) or "").split("\n")  # skipcq: PYL-W0212
        return lines[node.line - 1] if node.line <= len(lines) else ""

    def _extends(self, node):
        """Whether the definition [node] is an extension of Kotlin, ``fun String.short()``."""
        return bool(re.search(rf"\bfun\b[^(=]*\.\s*{re.escape(self.name)}\s*[(<]", self._line_of(node)))

    def _is_private(self, node):
        """Whether the definition [node] of Kotlin or Java is one that only its own file can name."""
        return self.kin == "jvm" and re.search(r"\bprivate\b", self._line_of(node).partition(node.name)[0]) is not None

    def _can_name(self, path, node):
        """Whether the file [path] can name the definition [node], another one of the name: not a private one elsewhere."""
        return path == node.path or (node.path, node.line) not in self.shut

    def _needs_a_receiver(self, node):
        """Whether the definition [node] is a method in a language where the name alone never means one: a name that a class
        body of Python has for its own is told apart before (see _PythonNames)."""
        if self.kin not in ("python", "js") or not node.scope:
            return False
        if self.kin == "js" and not re.search(rf"\b(?:function\s*\*?|const|let|var|class)\s+{re.escape(self.name)}(?![\w$])", self._line_of(node)):
            return True
        model = self.graph._target_models().get(node.path) or self.models.get(node.path, {})  # skipcq: PYL-W0212
        return any(s["k"] in self.graph.CLASS_KINDS and self.graph._label(s) == node.scope for s in model.get("syms", ()))  # skipcq: PYL-W0212

    def _local_to(self, model):
        """(first line, last line) of the function that the renamed one is declared in, outside of which nothing can name
        it; None for one that is no function's own: a class's, a file's, an object's without a name."""
        line = self._line_of(self.target)
        if self.kin == "js" and not any(s["k"] in self.graph.CLASS_KINDS and self.graph._label(s) == self.target.scope for s in model["syms"]):  # skipcq: PYL-W0212
            return self._block_of(model)
        around = next((s for s in model["syms"] if s["k"] not in self.graph.CLASS_KINDS and self.graph._label(s) == self.target.scope), None)  # skipcq: PYL-W0212
        if around is None or not re.search(rf"\b(?:fun|def|function\s*\*?|const|let|var)\s+{re.escape(self.name)}\b", line):
            return None
        written = (S._read_text(self.target.path) or "").split("\n")[around["s"] - 1 : self.target.line]  # skipcq: PYL-W0212
        return None if re.search(r"\bobject\s*[:{]", "\n".join(written)) else (around["s"], around["e"])

    def _block_of(self, model):
        """The same for a function or a class of JavaScript, by the braces it is declared in: a function in a longer one, an
        arrow's body or an ``if``; None at the top of a file, or in a namespace or a class."""
        file = _File(self.graph, self.target.path, model, 0, (self.name, self.new))
        line = file.line(self.target.line)
        found = self.word.search(line)
        if found and _EXPRESSED.search(file.masked[max(0, file.offset(self.target.line, found.start()) - 200) : file.offset(self.target.line, found.start())]):
            return self.target.line, max(self.target.end or 0, self.target.line)  # ``wrap(function name() { ... })``: only it knows its name
        sign, opened = file.opened_by(file.offset(self.target.line, found.start())) if found else ("", -1)
        if sign != "{" or file.is_object(opened) != "block" or re.search(r"\b(?:namespace|module|global)\b[^(){}]*$", file.text[max(0, opened - 200) : opened]):
            return None
        return file.number(opened), file.number(file.closed_at(opened))

    def _is_a_method(self, node):
        return self._is_method([""] * (node.line - 1) + [self._line_of(node)], node.kind, node.scope, node.line)

    def _is_method(self, lines, kind, scope, number):
        """Whether what line [number] of [lines] declares is a method, in a language that does not say what a class stands
        on: Go writes what one is for before its name."""
        return bool(re.match(r"\s*func\s*\(", lines[number - 1])) if self.kin == "go" else bool(scope) or kind == "method"

    def _take_twins(self):
        """Counts in each class or member that has the whole name of the renamed one, package and class included, in another
        file: a build takes one of them, by its flavour or its platform (``expect`` and ``actual``)."""
        target = self.target
        if self.kin != "jvm" or not (target.scope or target.is_class):
            return
        package = self._package(target)
        for path, model in self.models.items():
            for symbol in model["syms"] if path != target.path and model.get("pkg", "") == package and self.graph._family(model["lang"]) == "jvm" else ():  # skipcq: PYL-W0212
                if self.graph._label(symbol) == target.label and (symbol["k"] in self.graph.CLASS_KINDS) == target.is_class and (path, symbol["s"]) not in self.family.rows:  # skipcq: PYL-W0212
                    self.family.rows[path, symbol["s"]] = LIKELY
                    self.family.nodes.append(self.graph.Node(path, symbol, model["lang"]))
                    self.graph._target_models().setdefault(path, model)  # skipcq: PYL-W0212

    def _take_added(self):
        """Counts in each type of the name that a file adds to the renamed module: ``declare module "kit" { interface Mods { ... } }``."""
        if self.kin != "js" or not self.target.is_class or self.target.scope:
            return
        for path in {node.path for node in self.rivals}:
            if "declare module" not in (S._read_text(path) or ""):  # skipcq: PYL-W0212
                continue
            file = _File(self.graph, path, self.models[path], 0, (self.name, self.new))
            for node in [node for node in self.rivals if node.path == path and node.is_class]:
                added = file.module_added_to(file.offset(node.line, max(0, file.line(node.line).find(self.name))))
                if added and self._from(added, path) == (EXACT, ""):
                    self.family.rows[path, node.line] = EXACT
                    self.added.add((path, node.line))

    def _settle_rivals(self):
        self.rivals = self._rivals()
        self.alone = not (self.target.member and self.kin in TYPED) and not self.rivals
        self.shut = {(node.path, node.line) for node in self.rivals if self._is_private(node)}

    def _rivals(self):
        """The other definitions of the name in the languages the renamed one can be used from."""
        found = []
        for path, model in self.models.items():
            if self.graph._family(model["lang"]) == self.kin:  # skipcq: PYL-W0212
                found += [self.graph.Node(path, s, model["lang"]) for s in model["syms"] if s["n"] == self.name and not self._renamed(path, s)]
        for node in found:
            self.graph._target_models().setdefault(node.path, self.models[node.path])  # skipcq: PYL-W0212
        return found

    def _renamed(self, path, symbol):
        """Whether the definition [symbol] is renamed: one of the family, or a constructor that has its class's name."""
        if (path, symbol["s"]) in self.family.rows:
            return True
        within = self.target.is_class and path == self.target.path and self.target.contains(symbol["s"])
        return within and symbol["sc"].split(".")[-1] == self.name

    # -- the modules that hand the name on

    def _follow_exports(self):
        """Adds to the homes of a top-level Python or JavaScript name each file that imports it from one of them and so
        hands it on, as a stand-in for the definition: what imports it from there means it too."""
        todo = [self.target.path]
        while todo:
            home = todo.pop()
            todo += self._declared_beside(home)
            for path, model in {**self.models, **self._with_stars(home)}.items():
                if self.graph._family(model["lang"]) == self.kin and all(path != each.path for each in self.homes) and self._hands_on(path, model, home):  # skipcq: PYL-W0212
                    self._stands_in(path, model)
                    todo.append(path)

    def _declared_beside(self, home):
        """Counts in what a declaration file next to the JavaScript module [home] says of it, ``list.d.ts`` next to ``list.js``, or
        the other way round; the paths of those not counted in before."""
        if self.kin != "js" or S.PACKAGES is None:
            return []
        stem, declares = S.PACKAGES.stem(home), _DECLARATIONS.search(home) is not None
        found = [path for path in self.models if path != home and S.PACKAGES.stem(path) == stem and (_DECLARATIONS.search(path) is not None) != declares]
        for path in found:
            for symbol in self.models[path]["syms"]:
                if self.graph._label(symbol) == self.target.label:  # skipcq: PYL-W0212
                    self.family.rows.setdefault((path, symbol["s"]), EXACT)
        if self.target.scope:
            return []
        new = [path for path in found if all(path != each.path for each in self.homes)]
        for path in new:
            self._stands_in(path, self.models[path])
            self.beside.add(path)
        return new

    def _stands_in(self, path, model):
        """Counts the file [path] among the homes of the name: what imports it from there means what is renamed."""
        stand_in = copy.copy(self.target)
        stand_in.path = path
        self.graph._target_models().setdefault(path, model)  # skipcq: PYL-W0212
        self.homes.append(stand_in)

    def _naming(self, home):
        """The lines of the project that have the name of the module [home], as grep_names gives them, of the files in its language."""
        if home in self._named:
            return self._named[home]
        at = Path(home)
        names = [at.parent.name if at.stem in ("__init__", "index", "index.d") else at.stem.removesuffix(".d")]
        if self.kin == "js" and self.graph._js_packages(self.root) is not None:  # skipcq: PYL-W0212
            names += self.graph._js_packages(self.root).words_for(S.PACKAGES.stem(home))  # skipcq: PYL-W0212
        hits = self.graph.grep_names(self.root, names)
        self._named[home] = {path: rows for path, rows in hits.items() if self.graph._family(self.graph._language(path)) == self.kin}  # skipcq: PYL-W0212
        return self._named[home]

    def _with_stars(self, home):
        """The models of the files that may hand on all of the module [home] without a word of the name: ``export * from``."""
        return _models(self.graph, sorted(path for path, rows in self._naming(home).items() if path not in self.models and any("*" in text for _, text, _ in rows)))

    def _handed_on(self):
        """Where a module that has the name is taken for a value, as path:line, so that what nothing tells the type of may be
        it: ``self.core = core``. "" where none is seen to be."""
        if self._taken_for_values is None:
            self._taken_for_values = next(self._handing_on(), "")
        return self._taken_for_values

    def _handing_on(self):
        until = time.monotonic() + READ_BUDGET_S
        for home in self.homes:
            text = S._read_text(home.path) or ""  # skipcq: PYL-W0212
            whole, by_default = _PY_WHOLE.search(text) if self.kin == "python" else None, self.kin == "js" and _js_gives_an_object(text)
            if whole:
                yield f"{_label(home.path)}:{whole.string.count(chr(10), 0, whole.start()) + 1}"
            near = {*self._naming(home.path), *(path for path, model in self.models.items() if self.graph._family(model["lang"]) == self.kin)}  # skipcq: PYL-W0212
            given = {path for givers in self._modules_by_name().values() for giver in givers for path in self._naming(giver)}
            for path in sorted({*near, *given, *self._loaders()}):
                if time.monotonic() > until:
                    yield "a file not read for want of time"
                line = self._line_handing_on(path, home.path, by_default, functools.partial(self._may_be_loaded, path, home.path, path in near))
                if line:
                    yield f"{_label(path)}:{line}"

    def _line_handing_on(self, path, home, by_default, may_load):
        """The first line on which the file [path] takes the module that the file [home] is for a value; 0 where none does."""
        if self.kin == "python":
            at = Path(home)
            files = {at.name, re.sub(r"\W", "_", at.stem)} - {"__init__.py", "__init__"}
            modules = _modules_in(self.graph, path)
            return modules.handed_on(lambda module: self._is_module(module, path, home) or self._is_given(module, path), files, may_load, functools.partial(self._is_named, home, path)) if modules else 0
        model = _models(self.graph, [path]).get(path)
        if not model:
            return 0
        given = [name for name, (module, what) in model.get("js", {}).items() if self._is_given(f"{module}.{what}", path)]
        return _js_hands_on(_File(self.graph, path, model, 0, (self.name, self.new)), lambda spec: self._is_module(spec, path, home), by_default, may_load, functools.partial(self._is_named, home, path), given)

    def _is_given(self, whole, path):
        """Whether [whole], a module and a name of it with a dot between, is to the file [path] a module with what is renamed that
        a file hands on under that name, see _modules_by_name."""
        module, _, name = whole.rpartition(".")
        return any(self._is_module(module or ".", path, giver) for giver in self._modules_by_name().get(name, ()))

    def _loaders(self):
        """The files that load a module by a name that only the program knows, wherever they are. Without ripgrep none: it would
        take reading every file."""
        cmd = S._rg_files_cmd(self.root, [_LOADERS[self.kin]], True, S.FIRST_MATCH, fixed=False)  # skipcq: PYL-W0212
        try:
            found = S._rg_names(cmd, self.root) or []  # skipcq: PYL-W0212
        except S.ToolError:
            return []
        return [path for path in (str(Path(self.root, entry)) for entry in found) if self.graph._family(self.graph._language(path)) == self.kin]  # skipcq: PYL-W0212

    def _any_loaders(self):
        """Those of the _loaders that load a module by a name of which nothing is known there: whoever gives them one names it."""
        if self._loading_any is None:
            self._loading_any = [path for path in self._loaders() if self._loads_any_at_all(path)]
        return self._loading_any

    def _loads_any_at_all(self, path):
        if self.kin == "python":
            modules = _modules_in(self.graph, path)
            return modules is not None and "" in modules.computed
        file = _File(self.graph, path, {"lang": self.graph._language(path)}, 0, (self.name, self.new))  # skipcq: PYL-W0212
        return bool(_js_computed(file.plain, file.masked, lambda start: not start))

    def _is_named(self, home, path, text):
        """Whether the string [text] in the file [path] is the name of the module that the file [home] is to one of _any_loaders,
        which may be given it: ``BACKEND = "backends.disk"``."""
        if "/" not in text if self.kin == "js" else not re.fullmatch(r"[\w./:-]*\w", text):
            return False
        if not self._any_loaders():
            return False
        if self.kin == "js":
            return any(self._is_module(text, each, home) for each in (path, *self._any_loaders()))
        parts = self.graph._parts_without_suffix(home, self.root)  # skipcq: PYL-W0212
        whole = text.strip(".").rpartition(":")[0] or text.strip(".")  # ``backends.disk:save``
        named = re.fullmatch(r"[\w.]*\w", whole) and ("." in whole or len([part for part in parts if part not in ("src", "lib")]) == 1)
        return text.endswith(f"/{Path(home).name}") or bool(named) and self._is_module(whole, path, home)

    def _may_be_loaded(self, path, home, near, start):
        """Whether a module that the file [path] loads by a name of which only the [start] is known may be the one [home] is. Where
        nothing of it is known that counts for a file that is [near], one with the name or with that of the module."""
        if not start:
            return near
        if self.kin == "js":
            if not start.startswith("."):
                return near and start[0] in "@~/#"
            return os.path.splitext(home)[0].startswith(os.path.normpath(os.path.join(os.path.dirname(path), start)) + (os.sep if start.endswith("/") else ""))
        parts = self.graph._parts_without_suffix(home, self.root)  # skipcq: PYL-W0212
        if start == "./":
            return home.startswith(os.path.dirname(path) + os.sep)
        return start.startswith(".") or any(".".join(parts[at:]).startswith(start) for at in range(len(parts)))

    def _python_hands_it_on(self, path, model, home):
        """Whether what imports the name from the Python file [path] means what is renamed: it imports that from the file [home],
        and has the name from nowhere else (see _keeps)."""
        entry, stars = model.get("py", {}).get(self.name), model.get("star", [])
        if entry is None and not stars:
            return False
        _, brought = self._brought_there(_File(self.graph, path, model, 0, (self.name, self.new)), self.name)
        if any(what == self.name and self._is_module(module, path, home) for module, what in brought):
            return not self._keeps(path, None, brought)
        return not brought and any(self._is_module(module, path, home) for module in stars) and not self._by_another_star(path, stars)

    def _brought_there(self, file, name, place=None):
        """(the function of a Python file around [place] that imports [name] for itself or None, all that it imports it from)."""
        if file.python is not None:
            return file.python.brought(name, place)
        return None, list(dict.fromkeys(tuple(entry) for each, entry in self.graph.python_brings(file.text) if each == name))

    def _keeps(self, path, within, brought):
        """Whether the Python file [path], or the function of it that is [within], goes on calling what is renamed by its old name,
        since that has another meaning there as well: ``from fast import dumps`` where that works, ``from json import dumps`` where not.
        [brought] is all that it imports the name from."""
        mine = [what == self.name and any(self._is_module(module, path, home.path) for home in self.homes) for module, what in brought]
        return any(mine) and (not all(mine) or within is None and any(node.path == path and not node.scope for node in self.rivals))

    def _by_another_star(self, path, stars):
        """Whether the Python file [path] imports all of a module that has another definition of the name, among [stars]."""
        return any(self._is_module(module, path, node.path) for module in stars for node in self.rivals if not node.scope)

    def _hands_on(self, path, model, home):
        if self.kin == "python":
            return self._python_hands_it_on(path, model, home)
        entry = model.get("js", {}).get(self.name)
        text = S._read_text(path) or ""  # skipcq: PYL-W0212
        text = self.graph.without_comments(text, model["lang"]) if "export" in text else ""
        if entry and entry[1] == self.name and self._is_module(entry[0], path, home) and self._exports_it(text):
            return True
        handed = _JS_REEXPORT.findall(text)
        given = re.compile(rf"(?:[{{,]|\btype\s)\s*{re.escape(self.name)}\s*(?:\bas\s+{re.escape(self.name)}\s*)?[,}}]")  # under its own name
        return any((names == "*" or given.search(names)) and self._is_module(spec, path, home) for names, spec in handed)

    def _exports_it(self, text):
        """Whether a JavaScript file exports what it imported under the name, and not only an object that has it: ``export { name }``,
        ``module.exports = { name }``, ``exports.name = name``."""
        name = re.escape(self.name)
        given = [each.group(1) for each in _JS_GIVEN.finditer(text)] + [each.group(0).partition("{")[2] for each in _JS_EXPORTED.finditer(text)]
        return any(re.search(rf"(?:^|,)\s*(?:type\s+)?{name}\s*(?:[,}}]|$)", names) for names in given) or re.search(rf"\bexports\s*\.\s*{name}\s*=", text) is not None

    def _is_module(self, module, path, home):
        """Whether [module] is, to the file [path], the module that the file [home] is."""
        if self.kin == "js":
            return self.graph._js_spec_matches(module, path, home, self.root)  # skipcq: PYL-W0212
        return self.graph._py_module_matches(module, path, self.graph._parts_without_suffix(home, self.root), self.root, self.name)  # skipcq: PYL-W0212

    def _from(self, module, path):
        """The verdict on what the file [path] takes from [module] under the name."""
        if any(self._is_module(module, path, home.path) for home in self.homes):
            return self._unless_pythons_own(module, path) or (EXACT, "")
        if not self._is_ours(module, path) or any(self._is_module(module, path, each) for each in {node.path for node in self.rivals} | self._with_a_value() | self._keeping()):
            return OTHER, ""
        return UNSURE, f"'{module}' is in the project and is not seen to define {self.name} or to pass it on"

    def _unless_pythons_own(self, module, path):
        """The verdict that [module] may be, to the Python file [path], the one that comes with Python as well as one of [homes], which is
        called the same; or None."""
        names = tuple(module.split("."))
        if self.kin != "python" or not self.graph._is_pythons_own(names, self.name):  # skipcq: PYL-W0212
            return None
        for home in self.homes:
            parts = self.graph._parts_without_suffix(home.path, self.root)  # skipcq: PYL-W0212
            if tuple(parts[-len(names) :]) == names and self._is_module(module, path, home.path):
                sure = self.graph._py_module_matches(module, path, parts, self.root, self.name, sure=True)  # skipcq: PYL-W0212
                return None if sure else (UNSURE, f"'{module}' may be the module that comes with Python")
        return None

    def _with_a_value(self):
        """The files that give the name to a value of their own at their top, or to something else that they hand on: ``export const
        render = draw``, ``render = draw``, ``export { default as render } from "./draw"``."""
        if self._valued is None:
            name = re.escape(self.name)
            given = rf"^{name}[ \t]*(?::[^=\n]+)?=(?!=)" if self.kin == "python" else rf"^export\s+(?:(?:declare\s+)?(?:const|let|var)\s+|\{{[^{{}}]*(?<![\w$])(?!{name}\s)[\w$]+\s+as\s+){name}(?![\w$])"
            homes, self._valued = {home.path for home in self.homes}, set()
            for path, model in self.models.items():
                text = S._read_text(path) or "" if self.graph._family(model["lang"]) == self.kin and path not in homes else ""  # skipcq: PYL-W0212
                if re.search(given, text, re.MULTILINE) and re.search(given, self.graph._scan(text, model["lang"])[2], re.MULTILINE):  # skipcq: PYL-W0212
                    self._valued.add(path)
        return self._valued

    def _keeping(self):
        """The Python files that give others what is renamed under its old name, see _keeps."""
        if self._old_name_at is None:
            self._old_name_at = set()
            for path, model in self.models.items() if self.kin == "python" else ():
                if self.name in model.get("py", {}):
                    _, brought = self._brought_there(_File(self.graph, path, model, 0, (self.name, self.new)), self.name)
                    if self._keeps(path, None, brought):
                        self._old_name_at.add(path)
        return self._old_name_at

    def _is_ours(self, module, path):
        """Whether [module] is, to the file [path], one of the project's: by its path or, in JavaScript, by a package's name or a path
        setting."""
        key = module, os.path.dirname(path)
        if key not in self._ours:
            self._ours[key] = self._is_one_of_ours(module, path)
        return self._ours[key]

    def _files_of(self, module, path):
        """The files of the project that [module] is to the Python file [path], one or more that are called so."""
        return [each for each, parts in self._python_modules() if self.graph._py_module_matches(module, path, parts, self.root)]  # skipcq: PYL-W0212

    def _is_one_of_ours(self, module, path):
        if self.kin == "python":
            return bool(self._files_of(module, path))
        packages = self.graph._js_packages(self.root)  # skipcq: PYL-W0212
        if packages is not None and packages.inside(module, path) is not None:
            return True
        return module.startswith(".") and any(self._is_module(module, path, str(each)) for each in S.list_files(self.root) if self.graph._language(each))  # skipcq: PYL-W0212

    def _python_modules(self):
        if self._modules is None:
            self._modules = [(str(each), self.graph._parts_without_suffix(str(each), self.root)) for each in S.list_files(self.root) if str(each).endswith((".py", ".pyi"))]  # skipcq: PYL-W0212
        return self._modules

    # -- one place after another

    def places(self):
        """Every place of the name, as [_Place]."""
        until = time.monotonic() + READ_BUDGET_S
        found = []
        for path, lines in sorted(self.hits.items()):
            model = self.models.get(path)
            if not model:
                continue
            file = _File(self.graph, path, model, until, (self.name, self.new))
            if self.kin == "js" and file.family == "js":
                file.model = dict(file.model, js={**{name: [module, "*"] for name, module in _js_modules(file.plain).items()}, **file.model.get("js", {})})
            self.graph._target_models().setdefault(path, file.model)  # skipcq: PYL-W0212
            for number in sorted({number for number, _, _ in lines}):
                text = file.line(number)
                found += [_Place(path, number, each.start(), text, self._verdict(file, number, each.start())) for each in self.word.finditer(text)]
        return found

    def _verdict(self, file, number, column):
        """(how sure, why not surer) of the place at [column] of line [number]."""
        said = self._judged(file, number, column)
        if said[0] == OTHER and "\r" in file.text and file.family == self.kin:
            return UNSURE, "lines of the file end in a carriage return alone, which not all that reads it takes for an end"
        return said

    def _judged(self, file, number, column):
        if self._out_of_reach(file, number, column):
            return OTHER, ""
        for ask in (self._as_declaration, self._as_quoted, self._as_import, self._as_form):
            said = ask(file, number, column)
            if said is not None:
                return said
        return self._as_use(file, number, column)

    def _out_of_reach(self, file, number, column):
        """Whether what is at [column] of line [number] cannot be what is renamed: in a file of another language, a word of
        a longer name between backquotes, a place outside of the function a local one is declared in, or of the file of a
        private one, or what is built without the tests."""
        if file.family != self.kin or file.in_a_name(number, column):
            return True
        if file.path == self.target.path:
            return bool(self.local) and not self.local[0] <= number <= self.local[1]
        return bool(self.local) or self.private or self.tests_only and not self.graph._is_test(file.path, self.root)  # skipcq: PYL-W0212

    def _as_declaration(self, file, number, column):
        level = self.family.rows.get((file.path, number))
        here = [s for s in file.model["syms"] if s["s"] == number and s["n"] == self.name]
        beside = self._as_declared_beside(file, number, column) if level is None and file.path in self.beside else None
        if beside is not None:
            return beside
        if (level is None and not here) or column != self._declared_at(file, number):
            return None
        if level is not None:
            return self._as_renamed(file, number, column, level)
        return (EXACT, "") if any(self._renamed(file.path, symbol) for symbol in here) else self._as_another(file, number)

    def _as_another(self, file, number):
        """The verdict on a definition of the name that is not among those that are renamed."""
        untyped = self.kin not in TYPED and file.family == self.kin
        if untyped and self.method and self._is_method(file.lines, self.target.kind, self.target.scope, number):
            return UNSURE, "a method of that name in another type: both may be of one interface"
        owner = self._owner_of(file, number)
        if owner is not None and self._takes_any(owner):
            return UNSURE, "an interface or a type has a method of that name: what it is given may be of the renamed class"
        unseen = self.family.unseen_above(owner) if owner is not None else ()
        if unseen:
            return UNSURE, f"nothing says which class {', '.join(sorted(unseen))} is that its own class stands on"
        return self._of_a_type(file, next((s["sc"] for s in file.model["syms"] if s["s"] == number and s["n"] == self.name), ""))

    def _owner_of(self, file, number):
        """The class whose method is declared on line [number], where a method of a class is renamed whose files say what a class stands on:
        it may be the one of that; None elsewhere."""
        if not (self.target.member and self.target.scope and file.family == self.kin and self.kin in TYPED):
            return None
        around = next((s["sc"] for s in file.model["syms"] if s["s"] == number and s["n"] == self.name), "")
        owner = next((s for s in file.model["syms"] if s["k"] in self.graph.CLASS_KINDS and self.graph._label(s) == around), None)  # skipcq: PYL-W0212
        return None if owner is None else self.graph.Node(file.path, owner, file.lang)

    @staticmethod
    def _takes_any(node):
        """Whether a value of the type [node] may be of any class that has what it names: an interface of TypeScript, or a type."""
        return node.lang == "typescript" and node.kind in ("interface", "type", "typealias")

    def _of_a_type(self, file, scope):
        """The verdict on what the class at [scope] declares under the name: UNSURE for a type that says what a value has, where the
        module may be one: ``class Backend(Protocol): def name(self): ...``."""
        if self.kin not in ("python", "js") or self.target.scope or not scope or not self._is_open(scope.rpartition(".")[2]):
            return OTHER, ""
        return self._as_a_module(file, set())

    def _as_renamed(self, file, number, column, level):
        """The verdict on a definition that counts among those that are renamed, as surely as [level]."""
        if self.target.is_class and file.family == "js" and (file.path, number) not in self.added and file.adds_to(file.offset(number, column)):
            return UNSURE, "it is declared in what adds to a library's types, which may have one of that name"
        return level, "the class it stands on is not surely the one meant" if level == UNSURE else ""

    @staticmethod
    def _as_declared_beside(file, number, column):
        """The verdict on what the declaration file of the renamed module declares: ``export const list: Component;``."""
        if file.in_a_namespace(file.offset(number, column)):
            return UNSURE, "a namespace of the declaration file beside the renamed module declares it"
        at_the_top = _DECLARES.search(file.line(number)[:column]) and not file.opened_by(file.offset(number, column))[0]
        return (EXACT, "") if at_the_top else None

    def _declared_at(self, file, number):
        """The column of the name that line [number] declares."""
        line = file.line(number)
        found = self.graph._definition_hint(self.name, "python").search(line)  # skipcq: PYL-W0212
        if found:
            return found.end() - len(self.name)
        for each in self.word.finditer(line):
            if file.quoted(file.offset(number, each.start())) is None:
                return each.start()
        return -1

    def _as_quoted(self, file, number, column):
        role = file.role(number, column)
        if role is not None and role[0] == "all":
            return (EXACT, "") if any(file.path == home.path for home in self.homes) and not self.target.scope else (MENTION, "")
        offset = file.offset(number, column)
        token = file.quoted(offset)
        if token is None or role is not None or self._read_at(file, number, column):
            return None
        if file.in_expression(token, offset):
            return UNSURE, "an expression inside a string"
        return MENTION, ""

    def _read_at(self, file, number, column):
        return file.reading is not None and self.graph._tree_hit(file.path, file.model, file.reading, file.source, number, self.name, column) is not None  # skipcq: PYL-W0212

    # -- imports

    def _as_import(self, file, number, column):
        said = {"jvm": self._jvm_import, "python": self._python_import, "js": self._js_import}.get(self.kin, self._other_import)(file, number, column)
        if said is not None and (said[0] or 0) > UNSURE and self.keyed.get((file.path, number, column)) != "as" and self._taken(file):
            return UNSURE, f"{self.new} is already something else in this file"
        return said

    def _jvm_import(self, file, number, column):
        line = file.line(number)
        start = line.rfind("\r", 0, column) + 1  # which ends a line to a compiler
        line, column = line[start:].partition("\r")[0], column - start
        if re.match(r"\s*package\b", line):
            return OTHER, ""
        found = _JVM_IMPORT.match(line)
        if found is None:
            return None
        if column >= found.end(1):
            return OTHER, ""  # an alias
        before = [part.strip("` ") for part in line[found.start(1) : column].split(".")][:-1] + [self.name]
        named = self._named_in_an_import(before)
        if named != EXACT:
            return (OTHER, "") if named == OTHER else (UNSURE, _BROUGHT)
        shared = [each for each in self.rivals if not each.scope and not self.target.scope and self._package(each) == self._package(self.target)]
        if shared:
            return UNSURE, f"it brings in {self.name} of {self._at(shared[0])} as well"
        return (UNSURE, "it brings in a field of that name as well") if self.target.lang == "java" and self._has_a_field() else (EXACT, "")

    def _has_a_field(self):
        """Whether the class of a renamed Java method declares a field of its name too, which an ``import static`` brings in with it."""
        if self.target.is_class:
            return False
        text = self.graph._scan(S._read_text(self.target.path) or "", "java")[2]  # skipcq: PYL-W0212
        lines = text.split("\n")[: self.target.line - 1]
        fields = re.finditer(rf"[\w>\]][ \t]+{re.escape(self.name)}[ \t]*[=;]", text)
        method, *depths = [before.count("{") - before.count("}") for before in ["\n".join(lines), *(text[: each.start()] for each in fields)]]
        return method in depths

    def _facade(self):
        """The class that Java sees a function of a Kotlin file in, ``UtilKt`` for one of Util.kt; "" for what is no such function."""
        if self.target.lang != "kotlin" or self.target.scope or self.target.is_class:
            return ""
        path = Path(self.target.path)
        named = re.search(r"@file\s*:\s*(?:\[[^\]]*?)?JvmName\s*\(\s*\"(\w+)\"", S._read_text(path) or "")  # skipcq: PYL-W0212
        return named.group(1) if named else re.sub(r"\W", "_", path.stem[:1].upper() + path.stem[1:]) + "Kt"

    def _named_in_an_import(self, parts):
        """How sure it is that an import of the whole name [parts] brings in what is renamed: by its own class, or one that has it from that."""
        own = self._full_name(parts)
        if own and not self.family.static:
            return EXACT
        if self.target.is_class or not self.target.scope or len(parts) < 2:
            return OTHER
        key = tuple(parts)
        if key not in self._imported:
            self._imported[key] = self._brought_by(parts, own)
        return self._imported[key]

    def _brought_by(self, parts, own):
        """The same of the class that all but the last of [parts] name, [own] where they are the whole name of what is renamed."""
        classes = self.family.bases.called(".".join(parts[:-1]))
        said = {self.family.has_it(each) for each in classes} - {None}
        if not classes and parts[-2] == "Companion":
            said = {self.family.rows.get((node.path, node.line), OTHER) for node in self._of_the_companion(parts)}
        if not said:
            return EXACT if own else UNSURE if not classes and self._is_of_a_companion(parts) else OTHER
        return EXACT if not said & {OTHER, UNSURE} else UNSURE if said - {OTHER} else OTHER

    def _of_the_companion(self, parts):
        """The definitions of the name that the companion has which [parts] name, where no tree read it, so that they seem to be of the class around it."""
        nodes = [*self.family.nodes, *self.rivals]
        return [node for node in nodes if self.family.is_in_a_companion(node) and self._is_the_name([*parts[:-2], parts[-1]], [node])]

    def _is_of_a_companion(self, parts):
        """Whether the whole name [parts] may be of a companion, which is no class of its own here: its methods may come from a base."""
        return bool(self.family.bases.called(".".join(parts[:-2]))) and not any(self._is_the_name(each, self.rivals) for each in (parts, [*parts[:-2], self.name]))

    def _full_name(self, parts):
        """Whether [parts] are the whole name of something renamed: its package, its classes and its own."""
        if self.facade and parts == [*filter(None, self._package(self.target).split(".")), self.facade, self.name]:
            return True
        return self._is_the_name(parts, self.family.nodes)

    def _is_the_name(self, parts, nodes):
        """Whether [parts] are the whole name of one of [nodes]."""
        return any([part for part in [*self._package(node).split("."), *scope, node.name] if part] == parts for node in nodes for scope in S.scope_variants(node.scope, node.companion))

    def _package(self, node):
        return self.graph._target_models().get(node.path, {}).get("pkg", "")  # skipcq: PYL-W0212

    def _python_import(self, file, number, column):
        role = file.role(number, column)
        if role is not None:
            module = file.module_of(number, column) if role[0] == "from" else None
        else:
            found = _PY_FROM_LINE.match(file.line(number)) if file.python is None else None
            module = found.group(1) if found else None
        if module is None:
            return None
        said = self._method_from(module, file.path) if self.target.scope else self._from(module, file.path)
        place = file.parsed_at(number, column)
        alias = file.python.given_as[place] if role is not None else (re.match(r"\s+as\s+(\w+)", file.line(number)[column + len(self.name) :]) or [""])[-1]
        if said[0] != EXACT or alias not in ("", "="):
            return said
        if not (file.python is not None and place in file.python.mixed) and not self._keeps(file.path, *self._brought_there(file, self.name, place)):
            return said
        if alias:
            return OTHER, ""
        self.keyed[file.path, number, column] = "as"
        return said

    def _method_from(self, module, path):
        """The verdict on what the Python file [path] takes from [module] under the name of what is a method, or inside a function: a
        module that is not seen to have it may give that of an object."""
        asks = self.target.member and self._is_ours(module, path) and self._answers_itself(module, path)
        return (UNSURE, f"'{module}' is not seen to have {_one(self.name)} of its own") if asks else (OTHER, "")

    def _js_import(self, file, number, column):
        offset = file.offset(number, column)
        for found in _JS_IMPORT.finditer(file.plain, max(0, offset - 4000)):
            if found.start() > offset:
                break
            if offset < found.end():
                names = "names" if found.group("spec") else "required"
                before = file.plain[found.start(names) : offset]
                item = re.split(r"[{,]", before)[-1]
                given = re.match(r"\s*(?:type\s+)?([\w$]+)\s*(?:\bas\s|:)", item)  # this file's own name for it follows
                if "{" not in before or given and given.group(1) != self.name or self.target.scope:
                    return OTHER, ""
                if names == "required" and not given and file.model.get("js", {}).get(self.name, [""])[0] != found.group("from"):
                    self.keyed[file.path, number, column] = "key"  # a local, in the function that loads the module
                return self._from(found.group("spec") or found.group("from"), file.path)
        return None

    def _other_import(self, file, number, column):
        if not self.graph._IMPORT_LINE.search(file.line(number)):  # skipcq: PYL-W0212
            return None
        return (LIKELY, "") if self.alone else (UNSURE, "another definition has the name")

    # -- the forms of a language that are neither a call nor a value

    def _as_form(self, file, number, column):
        line = file.line(number)
        before, after = line[:column], line[column + len(self.name) :]
        if _DECLARES.search(before) and not (file.lang == "kotlin" and _EXTENDS.match(after)) or file.python is None and file.in_enum(file.offset(number, column)):
            return OTHER, ""
        if self.target.is_class and file.lang in ("kotlin", "java") and self._is_an_entry(file, number, column, before, after):
            return OTHER, ""
        if file.lang == "kotlin":
            return self._kotlin_label(file, number, before) or self._between(file, number, column)
        if file.family == "go":
            return self._go_form(file, number, column, before, after)
        return self._js_form(file, number, column, before, after) if file.family == "js" else None

    def _is_an_entry(self, file, number, column, before, after):
        """Whether the name of a class stands where it means the value of an ``enum`` that is called so too: in that enum, or after
        the ``case`` of a switch in Java."""
        if file.lang == "java" and re.search(r"\bcase\b[^:>]*$", before) and re.match(r"\s*(?:,|:|->)", after):
            return True
        return not _TYPE_BEFORE.search(before) and not _TYPE_AFTER.match(after) and file.names_an_entry(file.offset(number, column), self.name)

    def _between(self, file, number, column):
        """The verdict on the name of an infix function of Kotlin between two values: ``1 plus 2``."""
        if not self.infix:
            return None
        offset = file.offset(number, column)
        before, after = file.masked[max(0, offset - 200) : offset], file.text[offset + len(self.name) :][:200]
        if not re.search(r"[\w)\]}\"'`]\s+$", file.text[max(0, offset - 200) : offset]) or _NO_OPERAND.search(before.rstrip()) or not re.match(r"[ \t]+[\w(\"'\[{@-]", after):
            return None
        if self.target.scope:
            return UNSURE, "it stands between two values, and nothing says what the first one is"
        seen = self._package(self.target) == file.model.get("pkg", "") or self._imports_it(file)
        rivals = any(self._can_name(file.path, node) for node in self.rivals)
        return (OTHER, "") if not seen else (UNSURE, "another definition has the name") if rivals else (LIKELY, "")

    def _go_form(self, file, number, column, before, after):
        """The verdict on the name of a field, on the key of a value, and on a method that an interface lists."""
        if not re.search(r"(?:^|[{,;])\s*(?:\w+\s*,\s*)*$", before):
            return None
        sign, opened = file.opened_by(file.offset(number, column))
        if sign != "{":
            return None
        head = file.head_of(opened).rstrip()
        if head.endswith("interface") and re.match(r"\s*\(", after):
            return (UNSURE, "a method of an interface") if self.method else (OTHER, "")
        if self._embedded() and re.match(r"\s*:(?!=)", after):
            return self._as_a_field()
        named = head.endswith("struct") and re.match(r"(?:\s*,\s*\w+)*\s+[\w*\[(.<]", after)
        return (OTHER, "") if named or re.match(r"\s*:(?!=)", after) else None

    def _as_a_field(self):
        return UNSURE, f"it may be the field that a struct has at {self._embedded()}, where the type is embedded"

    def _embedded(self):
        """Where a struct of Go embeds the renamed type, as path:line, and so has a field of its name; "" where none does."""
        if self._embeds is None:
            self._embeds = ""
            alone = re.compile(rf"^[ \t]*\*?(?:\w+\.)?{re.escape(self.name)}[ \t]*(?:`[^`\n]*`)?[ \t]*(?://.*)?$")
            for path, rows in sorted(self.hits.items()) if self.kin == "go" and self.target.is_class else ():
                file = None
                for number, text, _ in rows:
                    if self._embeds or not alone.match(text):
                        continue
                    file = file or _File(self.graph, path, self.models[path], 0, (self.name, self.new))
                    sign, opened = file.opened_by(file.offset(number, 0))
                    if sign == "{" and file.head_of(opened).rstrip().endswith("struct"):
                        self._embeds = f"{_label(path)}:{number}"
        return self._embeds

    def _kotlin_label(self, file, number, before):
        found = _LABEL.search(before)
        if found is None:
            return None
        if found.group(1) in ("this", "super"):
            mine = self.target.is_class and file.path == self.target.path and self.target.contains(number)
            return (EXACT, "") if mine else (OTHER, "") if self.target.is_class else (UNSURE, "a label of the function or lambda around it")
        return (OTHER, "") if self.target.is_class else (UNSURE, "a label of the call or function around it")

    def _js_form(self, file, number, column, before, after):
        if re.search(r"\b(?:break|continue)[ \t]+$", before) or re.search(r"(?:^|[;{})])\s*$", before) and re.match(r"\s*:\s*(?:for|while|do|switch)\b", after):
            return OTHER, ""  # a label
        if self.name in _TS_TYPES and file.lang == "typescript" and not self.target.scope and re.search(r"[:<|&,=>]\s*$|\b(?:is|as|extends)\s+$", before) and not re.match(r"\s*\(", after):
            return UNSURE, "a type of the language has the name too"
        if self.name in _JS_WORDS and (_JS_WORD_BEFORE.match(after) or self.name in ("of", "as", "is") and _JS_WORD_AFTER.search(before)):
            return OTHER, ""
        if before.endswith("#"):
            return OTHER, ""  # ``#name`` is a class's own, and no other name of the language
        return self._as_an_attribute() if file.is_attribute(file.offset(number, column)) else self._js_member(file, number, column, before, after)

    def _as_an_attribute(self):
        """The verdict on the name of what an element is given, ``<List name={...} />``: only a type can say that it has that."""
        held = self.family.nodes if self.target.member and not self.local else ()
        typed = {symbol["k"] for node in held for _, symbol in self._definitions_of(node.scope.split(".")[-1])}
        return (UNSURE, "what an element is given under that name") if typed & {"interface", "type", "typealias"} else (OTHER, "")

    def _js_member(self, file, number, column, before, after):
        home = any(file.path == each.path for each in self.homes) and not self.target.scope
        offset = file.offset(number, column)
        if home and (re.search(r"\bexports\s*\.\s*$", before) or any(m.start() < offset < m.end() for m in _JS_EXPORTED.finditer(file.text))):
            return EXACT, ""
        sign, opened = file.opened_by(offset) if _JS_MEMBER.search(before) and not file.in_a_value(offset, before) else ("", -1)
        return self._in_braces(file, number, column, after, opened) if sign == "{" else None

    def _in_braces(self, file, number, column, after, opened):
        """The verdict on the name where a member of the object, pattern or class that opens at [opened] begins; None where it is a use."""
        said = self._as_what_a_module_has(file, number, column, after, opened)
        if said is not None:
            return said
        form, held = file.is_object(opened), self.target.member and not self.local
        if re.match(r"\s*[?!]?:", after):  # an object's own key, or a property
            return (UNSURE, "what an object has under that name") if held and not _NO_FUNCTION.match(after) else self._of_what_opens(file, opened, held)
        if form == "block":
            return None
        if form == "class" and re.match(r"\s*[!?]?\s*(?:=(?![=>])|;)", after):
            return (UNSURE, "a property of that name") if held else self._of_what_opens(file, opened, held)
        if not re.match(r"\s*(?:[,}]|$)", after):
            return self._as_a_method(file, file.offset(number, column), after, opened, form, held)
        if held:
            return UNSURE, "both the value and the key of an object" if form == "object" else "a property of that name"
        return self._as_key_and_value(file, number, column) if form == "object" else (OTHER, "")

    def _as_what_a_module_has(self, file, number, column, after, opened):
        """The verdict on the name in a pattern, or in an object that stands in for a module, see _taken_out and _stood_in_for; None
        for any other. The name is only the key there: ``{ name }`` becomes ``{ new: name }``."""
        kept = re.match(r"\s*(?:[,}=]|$)", after)
        if file.is_pattern(opened):
            said = self._taken_out(file, number, opened) if kept or re.match(r"\s*:", after) else None
        else:
            said = self._stood_in_for(file, opened) if kept or re.match(r"\s*[:(]", after) else None
        if said is not None and kept:
            self.keyed[file.path, number, column] = "key"
        return said

    def _taken_out(self, file, number, opened):
        """The verdict on a name that the pattern at [opened] takes out of an object, by what that is: ``const { name } = it``. What
        the file calls it from there on may stay."""
        closed = file.closed_at(opened) + 1
        found = _JS_TAKEN_FROM.match(file.masked, closed)
        source, typed = (found.group("name") or "", found.group("type")) if found else ("", None)
        caller = self._caller(file, number, self.graph._enclosing(file.model, number))  # skipcq: PYL-W0212
        if self.target.scope:
            if not self.target.member or self.local:
                return OTHER, ""
            if not source and not typed:
                return UNSURE, "a property of that name"
            receiver = source.rpartition(".")[2] or f"<new>:{typed}"
            site = {"path": file.path, "line": number, "text": "", "at": 0, "kind": "call", "receiver": receiver, "qualified": None, "own": source.startswith("this."), "dotted": True}
            return self._weighed(file, site, caller)
        entry = file.model.get("js", {}).get(source)
        said = self._of_a_module(entry, file.path) if entry else None
        return said or self._as_a_module(file, {typed, file.model["vars"].get(source)} - {None})

    def _stood_in_for(self, file, opened):
        """The verdict on a key of the object at [opened] where that stands in for the module in a test, ``mock("./core", () => ({ name:
        fake }))``: that has what the module has. None for any other object."""
        sign = "{"
        for _ in range(4):
            sign, opened = file.opened_by(opened)
            if sign == "{" and file.is_object(opened) != "block" or not sign:
                return None
            found = _JS_MOCKED.search(file.text, max(0, opened - 60), opened) if sign == "(" else None
            spec = re.match(r"\(\s*(?:import\s*\(\s*)?['\"`]([^'\"`\n]+)['\"`]", file.text[opened : opened + 300]) if found else None
            if spec:
                return self._from(spec.group(1), file.path) if not self.target.scope else None
        return None

    def _of_what_opens(self, file, opened, held):
        """The verdict on a member that is no use by itself: UNSURE in a type of TypeScript that the module may be a value of."""
        typed = not held and not self.target.scope and re.search(r"\binterface\b|\btype\b[^=]*=\s*$", file.head_of(opened))
        return self._as_a_module(file, set()) if typed else (OTHER, "")

    def _as_a_method(self, file, offset, after, opened, form, held):
        """The verdict on the name at [offset] where it is the head of a method of an object or a class; None where it is not."""
        given = re.match(r"\s*\??\s*(?:<[^<>]*>)?\s*\(", after)
        if given is None or form == "object" and not re.match(r"\)\s*(?::[^;{}=]*)?\{", file.masked[file.closed_at(offset + len(self.name) + given.end() - 1) :][:400]):
            return None
        return (UNSURE, "a method that an object has under that name") if held else self._of_what_opens(file, opened, held)

    def _as_key_and_value(self, file, number, column):
        """The verdict on the name alone in the braces of an object, ``{ name, other }``: a value under a key called like it, which
        is written as both."""
        entry = file.model.get("js", {}).get(self.name)
        if all(file.path != home.path for home in self.homes):
            said = self._from(entry[0], file.path) if entry else (OTHER, "")
            if (said[0] or 0) <= UNSURE:
                return said
        self.keyed[file.path, number, column] = "value"
        caller = self._caller(file, number, self.graph._enclosing(file.model, number))  # skipcq: PYL-W0212
        return (UNSURE, "a parameter or a local of that name is declared around it") if self._own_value(file, caller) else (LIKELY, "")

    # -- uses

    def _as_use(self, file, number, column):
        said = self._by_its_imports(file, number, column) if file.lang == "python" else None
        return self._as_the_model_says(file, number, column) if said is None else said

    def _by_its_imports(self, file, number, column):
        """The verdict on a name of a Python file, or on what follows the dot after one, where not all of the file imports that from
        one place: each function may for itself, and ``try`` and ``if`` from one of several. None where the file does."""
        before = self._before_in_python(file, number, column)
        if before is None or before == [] and self.target.scope:
            return None
        first = before[0].partition(".")[0].strip() if before else self.name
        within, brought = self._brought_there(file, first, file.parsed_at(number, column))
        said = self._by_where_it_is_from(file, number, column, before, within, brought)
        if said is not None:
            return said
        known = file.model.get("py", {})
        if brought == [tuple(known[first])] if first in known else not brought:
            return self._of_several_stars(file, number, column) if not before and within is None else None
        return self._by_each(first, brought, [self._as_the_model_says(file, number, column, {first: entry}) for entry in brought or [None]])

    def _by_where_it_is_from(self, file, number, column, before, within, brought):
        """The verdict by what the imports [brought] there are of, a module of Python's own, a library or the project; None by none."""
        for module, what in brought:
            said = self._unless_pythons_own(module, file.path) if before or what == self.name else None
            if said is not None:
                return said
        return self._by_the_first_name(file, number, column, before, within, brought) if before else self._by_its_own_import(file, within, brought)

    @staticmethod
    def _by_each(first, brought, said):
        """The verdict on what is imported as [first] from each place of [brought], by those [said] of each: what all of them agree on."""
        if len({level for level, _ in said}) == 1:
            return said[0]
        return next((each for each in said if each[0] == UNSURE), (UNSURE, f"{first} is imported from more than one place: " + ", ".join(f"'{module}'" for module, _ in brought)))

    def _before_in_python(self, file, number, column):
        """The names before the dot of what stands in a Python file, [] for a name alone; None for what is no use, or follows anything
        but a name."""
        role = file.role(number, column)
        if role is None:
            return None if file.python is not None else re.findall(r"(?<![\w.])((?:\w+\s*\.\s*)+)$", file.line(number)[:column])
        if role[0] == "name":
            return []
        return file.python.before.get(file.parsed_at(number, column)) or None if role[0] == "attr" else None

    def _by_the_first_name(self, file, number, column, before, within, brought):
        """The verdict on what follows the names [before], by the first of them: it may be the function's own, whatever the file imports
        as that, or a module, which has nothing of a class of the project, or a value of a library, which may be of one: ``current_user``.
        None where neither is seen."""
        if file.python is None:
            return None
        said = self._by_its_owner(file, number, column, before[0], within, brought)
        if said is not None:
            return said
        if not self.target.member or not brought:
            return None
        if before[0] in file.python.valued:
            return self._value_or_import(file, number, column, before, brought)
        return self._of_what_is_brought(file, number, column, before, brought)

    def _of_what_is_brought(self, file, number, column, before, brought):
        """The verdict on a method that follows the names [before], where the first of them is what is [brought] from somewhere, a
        module or something of one; None where the project has that and says what it is."""
        whole = [((*module.split("."), what, *before[1:]) if what else (*module.split("."), *before[1:]), module, what) for module, what in brought]
        if all(self._is_no_object(names, module, what, file.path) for names, module, what in whole):
            return OTHER, ""
        library = next((module for _, module, _ in whole if not self._is_ours(module, file.path)), None)
        if library is None and any(what or len(names) != module.count(".") + 1 for names, module, what in whole):
            return None
        said, first = self._as_the_model_says(file, number, column), ".".join(before)
        if library is None:  # modules of the project that may have it from an object, whatever else of that name stands in their files
            return (UNSURE, f"{first} may have it from elsewhere than its own file") if said[0] == OTHER else None
        return said if said[0] == OTHER else (UNSURE, f"{first} is a value of '{library}', which may be of a class of the project")

    def _by_its_owner(self, file, number, column, first, within, brought):
        """The verdict on what follows [first] where a function around it has that for its own; None where it is what is [brought]
        by the function [within], or by the file."""
        scopes = file.python.scopes.get(file.parsed_at(number, column), ())
        owner = _whose_own(scopes, first)
        if owner is not None and (within is None or scopes.index(owner) > scopes.index(within)):
            return self._as_the_model_says(file, number, column, {first: None})
        if within is None:
            return None
        if owner is within and any(self._is_ours(module, file.path) for module, _ in brought):
            return UNSURE, f"{first} is a value of its own there as well as an import"
        given = _given_values(within, {first}) or any(name == first and whose and whose[-1] is within for name, whose in file.python.handed)
        return self._value_or_import(file, number, column, [first], brought) if given else None

    def _value_or_import(self, file, number, column, before, brought):
        """The verdict on what follows the names [before], the first of which is given a value as well as [brought] from somewhere: what
        is of no class of the project as the one may be of one as the other. None where both are the project's, which the model of the
        file knows."""
        ours = all(self._is_ours(module, file.path) for module, _ in brought)
        if ours and self._of_what_is_brought(file, number, column, before, brought) != (OTHER, ""):
            return None
        said = self._as_the_model_says(file, number, column, {before[0]: None})
        return said if said[0] == OTHER else (UNSURE, f"{before[0]} is a value of its own there as well as an import")

    def _is_no_object(self, names, module, what, path):
        """Whether what the Python file [path] calls by all of [names], and has by importing [what] of [module], is of no class of the
        project: a module that does not say otherwise itself, something of Python's own, or a class of a library."""
        if self._is_ours(module, path):
            return not what and len(names) == module.count(".") + 1 and not self._answers_itself(module, path)
        if self.graph._is_pythons_own(names):  # skipcq: PYL-W0212
            return True
        beyond = names[module.count(".") + 1 :]
        return not beyond or len(beyond) == 1 and (_PY_CLASS.match(beyond[0]) is not None or names[0] not in ("sys", "builtins") and bool(what) and self.graph._is_pythons_own(names[:-1]))  # skipcq: PYL-W0212

    def _answers_itself(self, module, path):
        """Whether what [module] of the project has under the name may be of an object: one that it puts in its own place, or one that
        it asks for what itself has not, as nothing says what else it has under it."""
        files = self._files_of(module, path)
        files = [each for each in files if each[-1] != "i" or each[:-1] not in files]  # not the types of one that is there itself
        return not self._is_ours(f"{module}{'' if module.endswith('.') else '.'}{self.name}", path) and not any(self._has_the_name(each) for each in files) or any(
            _PY_IN_ITS_PLACE.search(S._read_text(each) or "") for each in files  # skipcq: PYL-W0212
        )

    def _has_the_name(self, path, seen=None):
        """Whether the Python file [path] has something under the name at its top, or takes all of a module of the project that has,
        besides those [seen]."""
        seen = set() if seen is None else seen
        seen.add(path)
        if path not in self._tops:
            text = S._read_text(path) or ""  # skipcq: PYL-W0212
            self._tops[path] = self.graph.at_the_top(text, self.name)
        has_it, stars = self._tops[path]
        return has_it or any(self._has_the_name(each, seen) for module in stars for each in self._files_of(module, path) if each not in seen)

    def _by_its_own_import(self, file, within, brought):
        """The verdict on the name alone, by the imports [brought] of the function [within] around it; None where that has none."""
        if self._keeps(file.path, within, brought):
            return OTHER, ""
        if within is None:
            return None
        said = [self._from(module, file.path) if what == self.name else (OTHER, "") for module, what in brought]
        return next((each for each in said if each[0] == UNSURE), said[0])

    def _of_several_stars(self, file, number, column):
        """The verdict on the name in a Python file that takes all of a module that has it, and may have it from elsewhere; None where not."""
        stars, entry = file.model.get("star", []), file.model.get("py", {}).get(self.name)
        if self.target.scope or not any(self._is_module(module, file.path, home.path) for module in stars for home in self.homes):
            return None
        if entry and self._from(entry[0], file.path)[0] != EXACT or self._by_another_star(file.path, stars):
            return UNSURE, f"more than one of the modules that the file imports it from has {_one(self.name)}"
        return None

    def _as_the_model_says(self, file, number, column, brought=None):
        """The verdict on a use by what the model of its file says of it, with the names [brought] imported from there."""
        if brought is not None:
            whole, names = file.model, {**file.model.get("py", {}), **brought}
            file.model = dict(whole, py={name: list(entry) for name, entry in names.items() if entry})
            try:
                return self._as_the_model_says(file, number, column)
            finally:
                file.model = whole
        role = file.role(number, column)
        said = self._by_role(file, role)
        if said is not None:
            return said
        site, caller = self._site(file, number, column)
        if site is None:
            return caller
        verdict = self._weighed(file, site, caller)
        if (verdict[0] or 0) > UNSURE and site["receiver"] is None and self._hidden(file, number, column, role):
            return UNSURE, f"{self.new} is already something else there"
        return verdict

    def _by_role(self, file, role):
        """The verdict that [role], what the parser says of a name of Python, gives by itself; or None."""
        if role is None:
            return (UNSURE, "the parser does not say what it is") if file.python is not None else None
        if role[0] == "class":
            return (EXACT, "") if (file.path, role[2]) in {*self.family.types, (self.target.path, self.target.scope)} else self._of_a_type(file, role[2])
        nested = self.target.scope and not self._class_scope()
        return (OTHER, "") if role[0] == "none" or (role[0] == "local" and not nested) else None

    def _class_scope(self):
        return any(s["k"] in self.graph.CLASS_KINDS and self.graph._label(s) == self.target.scope for s in self.graph._target_models()[self.target.path]["syms"])  # skipcq: PYL-W0212

    def _site(self, file, number, column):
        """(the site the graph weighs, the definition it is in), or (None, the verdict) where there is none to weigh."""
        graph = self.graph
        if file.reading is not None:
            hit = graph._tree_hit(file.path, file.model, file.reading, file.source, number, self.name, column)  # skipcq: PYL-W0212
            if hit is not None:
                return dict(hit[0], at=column, receiver=self._read_receiver(hit[0])), self._caller(file, number, hit[1])
            called = graph._CALL_AFTER.match(file.line(number), column + len(self.name))  # skipcq: PYL-W0212
            if not file.reading["err"] or not called and not file.misread(number, column):
                return None, (OTHER, "")  # a parameter, a local or an argument of that name
        if self._no_function(file, number, column):
            return None, (OTHER, "")
        if file.python is not None:
            return self._python_site(file, number, column), self._caller(file, number, graph._enclosing(file.model, number))  # skipcq: PYL-W0212
        offset = file.offset(number, column)
        line, column = file.readable(number, column)
        site = graph.classify(dict(file.model, syms=[], quiet=[]), file.path, number, line, self.name, column)
        if site is None:
            return None, (UNSURE, "not readable as a use")
        site["dotted"] = re.search(r"(?:(?<!\.)\.|->)\s*$" if file.lang in graph.ARROW_MEMBERS else r"(?<!\.)\.\s*$", line[:column]) is not None
        if site["receiver"] is None and (site["dotted"] or self.kin == "jvm" and re.search(r"[)\]>\"]\s*::\s*$", line[:column])):
            site["receiver"] = "<expr>"  # as the graph calls what is no name: ``"".name()``, ``make()::name``
        site["at"], site["offset"] = column, offset
        return site, self._caller(file, number, graph._enclosing(file.model, number))  # skipcq: PYL-W0212

    @staticmethod
    def _read_receiver(site):
        """What the use [site], which a tree read, is on: also where that ends in a line before it, as ``make()`` does before a line ``.name()``."""
        return site["receiver"] or ("<expr>" if site["use"][3] else None)

    def _python_site(self, file, number, column):
        """The site of a name in a Python file, by what its parser says stands before it."""
        line = file.line(number)
        names = file.python.before.get(file.parsed_at(number, column), [])
        return {
            "path": file.path, "line": number, "text": line, "at": column, "dotted": bool(names),
            "kind": self.graph._kind_of_use("", line[column + len(self.name) :], "python"),  # skipcq: PYL-W0212
            "receiver": names[-1] if names else None, "qualified": ".".join(names) + "." if len(names) > 1 else None, "own": len(names) > 1 and names[0] == "self",
        }

    def _no_function(self, file, number, column):
        """Whether the name at [column] of line [number] is a value's or a parameter's where a function of Kotlin or Java is renamed:
        one is called, or referred to after ``::``, and only an infix one stands between two values."""
        if not {file.lang, self.target.lang} <= {"kotlin", "java"} or self.target.kind not in ("function", "method") or self.infix:
            return False
        after = file.offset(number, column) + len(self.name)  # what is called may have its lambda on the next line
        return bool(_NO_CALL.match(file.text, after)) and not re.search(r"::\s*`?$", file.line(number)[:column])

    def _around(self, file, site):
        """The definition that the [site] in the [file] is in."""
        return self._caller(file, site["line"], self.graph._enclosing(file.model, site["line"]))  # skipcq: PYL-W0212

    def _caller(self, file, number, symbol):
        caller = self.graph.Node(file.path, symbol, file.lang)
        if symbol is None:
            caller.lines = (number,)
        return caller

    def _weighed(self, file, site, caller):
        nodes = self.family.nodes if self.target.scope else self.homes
        known = (
            self._of_a_nearer_one(file, site, caller) or self._of_another_kind(site, nodes) or self._one_of_both(file, site, caller) or self._brought(file, site, caller)
            or self._on_a_class(file, site, caller) or self._by_receiver(file, site, caller)
        )
        if known is not None:
            return known
        mine = max(self._rate(site, node, file, caller) for node in nodes)
        verdict = self._against_rivals(file, site, caller, mine)
        fits = self.extension and not self.target.scope and site["receiver"] and (verdict[0] or 0) > UNSURE
        return self._of_an_extension(file, site) or verdict if fits else verdict

    def _of_a_nearer_one(self, file, site, caller):
        """The verdict on a use of Kotlin by the name alone that something around it gives, before the classes are asked; None for any other."""
        said = self._of_a_nearer_value(file, site) or self._as_kotlin_does(file, site)
        return said or self._in_a_block(file, site, caller) or self._of_a_class_around(file, site, caller)

    def _as_kotlin_does(self, file, site):
        """The verdict on a call of Kotlin by the name alone, through ``this`` or through the name of a class that the functions around it or of that
        give, see _KotlinCalls; None where they do not, and where a value of the name may be what is called."""
        ours = (self.rivals or site["receiver"] == "this") and not (self.target.is_class or self.local or self.extension)
        if file.lang != "kotlin" or site["kind"] != "call" or not ours:
            return None
        if site["receiver"] is None and any(first <= site["line"] <= last for first, last, _ in self._called_values(file)):
            return None
        if self._kotlin_calls is None:
            self._kotlin_calls = _KotlinCalls(self)
        return self._kotlin_calls.verdict(file, site)

    def _of_a_nearer_value(self, file, site):
        """UNSURE for a call of Kotlin by the name alone where a value of the name around it may be a function, which is called then: the parameter
        of a lambda that says no type, ``map { save -> save(save) }``, or in a file that no tree read one that is written as a function."""
        if file.lang != "kotlin" or site["kind"] != "call" or site["receiver"] is not None or self.local or self.target.is_class:
            return None
        if "use" not in site:
            return self._of_a_called_value(file, site)
        at, name = site["use"][1], self.name.encode()
        held = max((row for row in file.reading["loc"] if row[0] == self.name and row[2] <= at <= row[3] and row[4] == "f"), key=lambda row: row[2], default=None)
        untold = held is not None and re.match(name + rb"\s*(?!\s*:)", file.source[held[2] : held[2] + 200]) is not None
        return (UNSURE, f"the {self.name} of the lambda around it may be a function") if untold else None

    def _of_a_called_value(self, file, site):
        """The same in a file that no tree read."""
        near = [of_a_class for first, last, of_a_class in self._called_values(file) if first <= site["line"] <= last]
        return (UNSURE, _VALUED if all(near) else f"a value called {self.name} is around it, which is a function") if near else None

    def _called_values(self, file):
        """[(first line, last line, whether it is a class)] of what stands around each value of the name in the Kotlin [file] that is written as a function: the function
        that is given it, or that or the class that it is declared in."""
        if file.path not in self._called:
            name, found = re.escape(self.name), []
            for value in re.finditer(rf"(?<![\w$.])`?{name}`?\s*(?::\s*(?:suspend\s+)?\(*[^=,;{{}}]*->|=\s*(?:\{{|(?:[\w.]+)?::))", file.masked):
                number = file.number(value.start())
                around = [each for each in file.model["syms"] if each["s"] <= number <= (each["e"] or each["s"]) and each["n"] != self.name]
                declared = re.search(r"\bva[lr]\s+$|[(,]\s*(?:(?:private|protected|public|internal|override|vararg|crossinline|noinline)\s+)*(?:va[lr]\s+)?$|^\s*$", file.masked[file.starts[number - 1] : value.start()])
                if declared and around:
                    nearest = max(around, key=lambda each: each["s"])
                    found.append((nearest["s"], nearest["e"] or nearest["s"], nearest["k"] in self.graph.CLASS_KINDS))
            self._called[file.path] = found
        return self._called[file.path]

    def _of_a_class_around(self, file, site, caller):
        """The verdict on a call of Kotlin by the name alone, where a function at the top of a file is renamed and the class around the call has
        one of the name, or an object or an extension it stands in: that comes first, as far as it takes what it is given. None for any other."""
        at_the_top = self.kin == "jvm" and not (self.target.scope or self.target.is_class or self.extension or self.local)
        if file.lang != "kotlin" or not at_the_top or site["receiver"] is not None or site["kind"] != "call":
            return None
        valued = self._of_a_value_around(file, site) if "use" in site else None
        return valued or (self._of_a_method_around(file, site, caller) if self.rivals else None)

    def _of_a_method_around(self, file, site, caller):
        """The same by the methods that what is around it has."""
        words, nodes = next(filter(lambda each: each[1], self._nearer_ones(file, site, caller)), ("", ()))
        given = _count_of_values(file, _place_of(file, site)) if nodes else None
        if given is not None and any(self._has_room_for(given, node.path, node.line) for node in nodes):
            return OTHER, ""
        return (UNSURE, f"{_one(words)}, which it stands in, has one of the name") if nodes else None

    def _of_a_value_around(self, file, site):
        """The same of a call in a file read by tree where the first thing around it that has the name has a value of it; None for any other."""
        claims, _, called = self._nearest_in_time(file, site) or (None, (), None)
        if not claims or any(held[2] not in ("property", "variable") for _, _, held in claims):
            return None
        return (OTHER, "") if called else (UNSURE, f"a value called {self.name} is nearer, which may be one that is called")

    def _nearer_ones(self, file, site, caller):
        """(the name of a class, the other definitions of the name that it has) of what the [site] in a file of Kotlin stands in, from the inside
        out: extensions and objects without a name first, then the classes around as far as each of them is one of an object of the next."""
        for words in _objects_at(file, _place_of(file, site)):
            near = [one for one, _ in self.family.meant(".".join(words), file.path)]
            yield words[-1], [node for one in near for each, node in self._of_them(one) if self._is_seen_from(file, site, each, node)]
        for around in self._classes_around(file, caller):
            yield around.name, [node for each, node in self._of_them(around) if each.key == around.key or not self.family.is_private(node)]
            if not re.search(r"\binner\b", self._line_of(around).partition(around.name)[0]):
                return

    def _one_of_both(self, file, site, caller):
        """The verdict on a static method of Java called without a class where the class around has the renamed one and another; None elsewhere."""
        if not self.family.static or file.lang != "java" or site["receiver"] is not None and site["receiver"] not in self.graph.itself("java"):
            return None
        said = next(filter(lambda each: each is not None, map(self.family.has_it, self._classes_around(file, caller))), None)
        return (UNSURE, "the class around it has another one of the name as well") if said == UNSURE else None

    def _on_a_class(self, file, site, caller):
        """The verdict on a method called on a class of the project, or on an object of one, by which class the file means by its name;
        None where nothing says that it is one, or where that has no such method."""
        if not self._is_a_member() or site["receiver"] is None or site["receiver"] in self.graph.itself(file.lang):
            return None
        reads = {"python": self._classes_in_python, "js": self._classes_in_js, "jvm": self._classes_in_jvm}[self.kin]
        ways, held = reads(file, site, caller)
        scope = "" if self.kin == "python" or caller.kind == "file" else caller.label
        doubt = self._doubt(file, site, caller, ways, scope)
        if doubt:
            return UNSURE, doubt
        said = self._by_classes(file, ways, scope)
        if said is None and () in ways | self._not_seen(file, ways, scope, site):
            said = self._called_like_its_class(file, site["receiver"])
            if said is None:
                site["receiver"] = "<expr>"  # another scope of the file may say what its own value of that name is, and not of this one
        elif said is not None and said[0] != UNSURE and held and self._may_hold_another(file, *held, said[0]):
            return UNSURE, "it may be given something else elsewhere"
        return said

    def _is_a_member(self):
        return self.typed and not self.extension if self.kin == "jvm" else self.method and self.kin in TYPED

    def _doubt(self, file, site, caller, ways, scope):
        """Why what is said near the [site] of what the method is called on, [ways], may not hold there; "" where nothing is against it."""
        if self.kin == "jvm" and _PERHAPS in ways:
            return "what stands around it may have another value of that name"
        return "the code before it asks whether that is of another class" if self._is_asked_there(file, site, caller, ways, scope) else ""

    def _is_asked_there(self, file, site, caller, ways, scope):
        """Whether the function around the [site] asks, before that, if what the method is called on is of a class of the project of which
        the method is another one than of those that it is said to be of, [ways]: ``if isinstance(log, Log): log.go()``."""
        on = re.search(rf"{_OF_THIS}\s*[?!]*\.\s*$", site["text"][: site["at"]])
        if on is None:
            return False
        if file.path not in self._asked_in:
            self._asked_in[file.path] = _asked_classes(file)
        at = _place_of(file, site)
        first, name = file.offset(max(1, caller.line), 0), re.sub(r"[\s#]", "", on.group(1))
        asked = {words for value, words, place in self._asked_in[file.path] if value == name and first <= place < at}
        ours = [words for words in asked if any(each is not None for each, _ in self.family.bases.named(file.path, words, scope))]
        said = {level for words in (ways - {_PERHAPS} if ours else ()) for level in self._levels(file, words, scope)}
        return any(not self._levels(file, words, scope) <= said for words in ours)

    def _not_seen(self, file, ways, scope, site):
        """{()} where a scope of Python or JavaScript says what a value is by names [ways] that are no class which is seen: what a function
        gives, ``log = make_log()``. What a library has a class for is told to the [site], as another scope may give the name another one."""
        said = ways - {tuple(filter(None, (site["qualified"] or site["receiver"] or "").rstrip(".").split(".")))}
        if self.kin == "jvm" or not said or () in said:
            return set()
        there = [self._where(file, words, scope) for words in said]
        if not all(self._is_seen(*each) for each in there):
            return {()}
        if len(there) == 1 and all(each is None for each, _ in self.family.bases.named(*there[0])):
            site["receiver"] = f"<new>:{there[0][1][-1]}"
        return set()

    def _is_seen(self, path, words, scope):
        """Whether the names [words] in the [scope] of the file [path] are those of a class that says something of its objects."""
        known = words[-1][:1].isupper() or words[-1] in _JS_PLAIN
        return known and words[-1] not in _ANYTHING and len(words[-1]) != 1 and bool(self.family.bases.named(path, words, scope))

    def _by_classes(self, file, ways, scope=""):
        """The verdict on a method called on an object of one of the classes that the file calls by the names [ways], see
        [_PythonNames.classes_at], in its class or function [scope]; None where they do not say."""
        said = {level for words in ways - {_PERHAPS} for level in self._levels(file, words, scope)}
        if said and None not in said and (len(said) == 1 or OTHER not in said) and not (said == {OTHER} and _PERHAPS in ways):  # more than one: a class that each flavour of an app has its own of
            return self._as_sure_as(min(said))
        return (UNSURE, "it may be of one class or of another") if said - {None} else None

    def _levels(self, file, words, scope=""):
        """{how sure it is that each class that [file] calls [words] has the renamed method, None where that is not known}."""
        if not words or words[0] == _PERHAPS[0]:
            return {None}
        path, words, scope = self._where(file, words, scope)
        found = self.family.bases.named(path, words, scope)
        return {self._of_elsewhere(words) if sure == OTHER else self._not_above(self._has_it_there(each), sure) for each, sure in found} or {None}

    @staticmethod
    def _where(file, words, scope):
        """(the file, the names, the scope) that the names [words] of a class in the [scope] of [file] are to be read in, see _THERE."""
        return words[1:] if words[:1] == (_THERE,) else (file.path, words, scope)

    def _from_above(self, node, name):
        """What the classes that the class [node] stands on say of the field [name] which they give its objects: the names of each class,
        with the file that has them so, () for one that they say nothing of, and none at all where none of the project's gives it one; and
        whether they declare it to be of that."""
        key = node.key, name
        if key not in self._fields_above:
            said = [(up, *self._own_field(up, name)) for up, _ in self.family.above(node)[0]]
            ways = {(_THERE, up.path, words, "" if self.kin == "python" else up.label) if words else () for up, own, _ in said for words in own}
            self._fields_above[key] = ways, bool(ways) and all(declared for _, own, declared in said if own)
        return self._fields_above[key]

    def _file_of(self, node):
        """The file of the class [node], read once."""
        return self._file_at(node.path)

    def _file_at(self, path):
        if path not in self._read_whole:
            self._read_whole[path] = _File(self.graph, path, self.family.bases.model_of(path), 0, (self.name, self.new))
        return self._read_whole[path]

    def _own_field(self, node, name):
        """(what the class [node] itself says of its field [name], by the names its own file has; whether it declares that)."""
        file = self._file_of(node)
        if self.kin == "python":
            return file.python.of_field(node.name, node.line, node.end, name) if file.python is not None else ({()}, False)
        if self.kin == "js":
            return self._names_of(file).of_field_in(file.offset(node.line, 0), file.offset(node.end, 0), name)
        if not self._has_one([node], name):
            return set(), False
        body = self._body_of(file, node)
        private = re.search(rf"\bprivate\b[^\n;={{}}]*\b{name}\b", body) is not None
        return ({()} if private or _hides(node.lang, body, name) else _declared_as(node.lang, body, name) or {()}), True

    def _names_of(self, file):
        """What reads the values of a [file] of JavaScript, made once."""
        if file.path not in self._js_values:
            self._js_values[file.path] = _JsNames(file)
        return self._js_values[file.path]

    @staticmethod
    def _not_above(level, sure):
        """[level] of a class that is meant only as surely as [sure]."""
        return UNSURE if level and sure == UNSURE else level

    def _of_elsewhere(self, words):
        """The same for a class of a library that a file calls [words]: one that is only called like one of the project that has the method
        does not have it, unless that stands on something from elsewhere."""
        if words[-1] not in {each.name for each in self.family.types.values()}:
            return None
        return UNSURE if self.family.outside else OTHER

    def _classes_in_python(self, file, site, caller):
        """(the classes, see [_PythonNames.classes_at], what holds the object where another file may give it another, see [_may_hold_another])."""
        place, ways = file.parsed_at(site["line"], site["at"]), set()
        for words in file.python.classes_at(place):
            gives = self._gives_itself(file, words[:-1]) if words[-1:] == (_ENTERED,) else True
            ways |= {words[:-1] if words[-1:] == (_ENTERED,) else words} if gives is not False else {()}
            ways |= {()} if gives is None else set()
        kind, name = file.python.held_at(place)
        around = self._class_around(file, caller) if kind == "field" else None
        if around is not None and not ways:
            above, declared = self._from_above(around, name)
            ways, around = above or {()}, None if declared else around
        return ways, (around, name) if kind == "file" or around is not None else None

    def _gives_itself(self, file, words):
        """Whether an object of the class that the Python [file] calls [words] gives a ``with`` statement itself; None where that is not seen."""
        said = set()
        for each, _ in self.family.bases.named(file.path, words) if words else ():
            around = [] if each is None else [each, *(up for up, _ in self.family.above(each)[0])]
            said.add(next((gives for gives in map(self._enters, around) if gives is not None), None))
        return said.pop() if len(said) == 1 else None

    @staticmethod
    def _enters(node):
        """Whether what the Python class [node] has for ``__enter__`` gives its own object; None where it has none."""
        body = "\n".join((S._read_text(node.path) or "").split("\n")[node.line - 1 : node.end])  # skipcq: PYL-W0212
        found = re.search(r"^([ \t]*)(?:async\s+)?def\s+__a?enter__\b[^\n]*(?:\n(?:\1[ \t]+[^\n]*|[ \t]*(?=\n)))*", body, re.MULTILINE)
        given = re.findall(r"\breturn\b[ \t]*([^\n#;]*)", found.group()) if found else []
        return None if found is None else bool(given) and all(each.strip() == "self" for each in given)

    def _may_hold_another(self, file, owner, name, level):
        """Whether what the field [name] of an object of the class [owner], or the [name] of [file] itself for None, is said to be of there
        may be something else that the project gives it from elsewhere: with [level], how surely the method of the one is the renamed one."""
        for path, number, receiver, given in self._given_to(name):
            if given != level and self._is_given_there(file, owner, path, number, receiver):
                return True
        if owner is None:
            return self.kin == "python" and _FILLS_THE_FILE.search(file.text) is not None
        around = [owner, *(up for up, _ in self.family.above(owner)[0])]
        return any(_FILLS_ITSELF[self.kin].search("\n".join((S._read_text(each.path) or "").split("\n")[each.line - 1 : each.end])) for each in around)  # skipcq: PYL-W0212

    def _given_to(self, name):
        """[(path, line, what stands before the dot, how sure it is that what is given has the renamed method, None where nothing says)] of
        what gives a field [name] a value: ``job.log = Log()``, ``setattr(job, "log", log)``, and ``log = Log()`` with nothing before it."""
        if name not in self._givers:
            word, found = re.escape(name), []
            gives = re.compile(rf"(?:(?<![\w$])([\w$]+)(?:\([^()]*\))?\s*[?!]?\.\s*#?|^\s*(?:[a-z]+\s+)*#?){word}\s*(?:[?!]?:[^=\n]+)?=(?![=>])\s*([^\n]*)|\bsetattr(?:__)?\s*\(\s*([\w$]+).*['\"]{word}['\"]")
            for path, lines in self.family.bases.lines_with(name).items():
                if self.graph._family(self.graph._language(path)) == self.kin:  # skipcq: PYL-W0212
                    found += [(path, number, each.group(1) or each.group(3) or "", each.group(2)) for number, text in lines.items() for each in gives.finditer(text)]
            self._givers[name] = [(path, number, receiver, self._level_of(path, given)) for path, number, receiver, given in found if (given or "").strip().rstrip(";") not in ("None", "null", "undefined")]
        return self._givers[name]

    def _level_of(self, path, given):
        """How sure it is that the object which the code [given] of the file [path] makes has the renamed method; None where nothing says."""
        made = re.match(rf"\s*{'new ' if self.kin == 'js' else ''}\s*((?:[\w$]+\.)*[A-Z][\w$]*)\s*\(", given or "")
        if made is None or not _is_all_of_it(given, made.end(1)) or re.search(r"\)\s*(?:if|or|and|\|\||\?)(?![\w$])", given):
            return None
        said = {self._not_above(self._has_it_there(each), sure) if each is not None else OTHER for each, sure in self.family.bases.named(path, tuple(made.group(1).split(".")))}
        return said.pop() if len(said) == 1 else None

    def _is_given_there(self, file, owner, path, number, receiver):
        """Whether line [number] of the file [path] may give a value to the field of an object of the class [owner], or to a name of
        [file] for None, by what stands before the dot there, [receiver]."""
        bases = self.family.bases
        if owner is None:
            entry = self.family.bases.model_of(path).get("py", {}).get(receiver)
            return entry is not None and self._is_module(".".join(filter(None, entry)), path, file.path)
        if receiver in (("", "this") if self.kin == "js" else ("", "self", "cls")):
            around, right_in_it = bases.at(path, number)
            return around is not None and around.key != owner.key and (bool(receiver) or right_in_it) and self._may_be_one(owner, around)
        declared = bases.model_of(path).get("vars", {}).get(receiver)
        classes = [each for each, _ in bases.named(path, (declared,)) if each is not None] if declared else []
        return not classes or any(self._may_be_one(owner, each) for each in classes)

    def _may_be_one(self, one, other):
        """Whether an object may be of both classes: one stands on the other, or a third on both."""
        if one.key in self._it_and_above(other) or other.key in self._it_and_above(one):
            return True
        known = one if one.key in self._belows else other if other.key in self._belows else min(one, other, key=self._times_named)
        if known.key not in self._belows:
            self._belows[known.key] = self.family.below_of(known)
        return any((other if known is one else one).key in self._it_and_above(each) for each in self._belows[known.key])

    def _times_named(self, node):
        """On how many lines of the project the class [node] is named: what is below it is found by going through those."""
        if node.name not in self._named:
            self._named[node.name] = self.family.bases.times_named(node.name)
        return self._named[node.name]

    def _it_and_above(self, node):
        """The keys of the class [node] and of those of the project that it stands on."""
        if node.key not in self._aboves:
            self._aboves[node.key] = {node.key, *(up.key for up, _ in self.family.above(node)[0])}
        return self._aboves[node.key]

    def _called_like_its_class(self, file, name):
        """The verdict on a value whose scope says nothing of it, by the class that all others called [name] in the file
        are of, where its name says so too: ``option`` for an Option. None for another."""
        declared = file.model["vars"].get(name)
        if not declared or len(name) < 3 or not declared.lower().endswith(name.lower().replace("_", "")):
            return None
        said = {self._has_it_there(each) for each, _ in self.family.bases.named(file.path, (declared,))}
        return self._as_sure_as(min(LIKELY, *said)) if len(said) == 1 and None not in said else None

    @staticmethod
    def _as_sure_as(level):
        """The verdict on a use of a method that is the renamed one as surely as [level]."""
        return (level, "") if level != UNSURE else (UNSURE, "the class it stands on is not surely the one meant, or has another of the name")

    def _has_it_there(self, node):
        """How sure it is that an object of the class [node] has the renamed method, None where that is not known: for no class, for one that only
        those below it have, and for one that answers for a name it does not have."""
        if node is None:
            return None
        has = self.family.has_it(node)
        if has == OTHER and self._takes_any(node):
            return UNSURE
        if has is not None or (node.path, node.label) in self.family.types:
            return has
        if self.kin == "jvm":  # what else gives it one, an extension or a companion, is asked for by the name of the class
            named = {each.name for each in self.family.types.values()} | self.graph._owners(self.target)  # skipcq: PYL-W0212
            return None if node.name not in named or self._is_an_owner(node) else UNSURE
        return self._has_it_from_outside(node)

    def _has_it_from_outside(self, node):
        """The same of a class [node] for which none of the project's says that it has the method: OTHER where only a library can give it."""
        above, outside = self.family.above(node)
        if not outside or self.family.unseen_above(node):
            return UNSURE
        lines = [line for each in (node, *(up for up, _ in above)) for line in (S._read_text(each.path) or "").split("\n")[each.line - 1 : each.end]]  # skipcq: PYL-W0212
        own = re.compile(rf"\b__getattr|\bProxy\b|^\s*(?:[\w ]*\.)?{re.escape(self.name)}\s*[=:]")
        return UNSURE if any(map(own.search, lines)) else OTHER

    def _is_an_owner(self, node):
        """Whether the class [node] is what Kotlin calls the renamed method of its companion on."""
        return any(node.path == each.path and node.label.split(".") in map(list, S.scope_variants(each.scope, each.companion)) for each in self.family.nodes)

    def _classes_in_js(self, file, site, caller):
        """The same as [_classes_in_python] of a file of JavaScript, whose own text says it."""
        before, at = site["text"][: site["at"]], _place_of(file, site)
        made = re.search(r"\bnew\s+([\w$]+(?:\.[\w$]+)*)\s*(?:\((?:[^()]|\([^()]*\))*\)\s*)?\)?\s*[?!]?\.\s*$", before)
        found = made or re.search(r"(?<![\w$)\].#])([A-Za-z_$][\w$]*(?:\.#?[\w$]+)*)\s*[?!]?\.\s*$", before)
        words = tuple(found.group(1).split(".")) if found else ()
        if made or not words:
            return {words} - {()}, None
        if words[0] == "this":
            return self._of_a_js_field(file, words[1].lstrip("#"), at, caller) if len(words) == 2 else (set(), None)
        said = self._names_of(file).of_value(words[0], at)
        return {words} if said is None or said == {words[:1]} else said if len(words) == 1 else {()}, None

    def _of_a_js_field(self, file, name, at, caller):
        """The same of the field [name] of ``this`` at [at]."""
        said, declared = self._names_of(file).of_field(name, at)
        around = None if declared else self._class_around(file, caller)
        if around is not None and not said:
            above, declared = self._from_above(around, name)
            said, around = above or {()}, None if declared else around
        return said, (around, name) if around is not None else None

    def _classes_in_jvm(self, file, site, caller):
        """The same as [_classes_in_python] of a file of Kotlin or Java."""
        return self._read_in_jvm(file, site, caller), None

    def _read_in_jvm(self, file, site, caller):
        before = site["text"][: site["at"]]
        what = re.sub(r"\s*(?:[?!]*\.|::)\s*$", "", before)
        if what == before:
            return set()
        ways = self._classes_of(file, what, site, caller)
        if any(words[:1] == (_THERE,) for words in ways):
            return ways
        read = self.graph._receiver_type(site["reading"], site["use"]) if "use" in site and _PERHAPS not in ways else None  # skipcq: PYL-W0212
        if read is None or any(words and words[-1] == read for words in ways):
            return {words for words in ways if read is None or words and words[-1] == read}
        return {tuple(words.split(".")) for words in re.findall(rf"(?<![\w$.])(?:[\w$]+\.)*{re.escape(read)}(?![\w$])", file.plain)}

    def _classes_of(self, file, what, site, caller):
        """The same of the value that the Kotlin or Java code [what] before the [site] ends with."""
        dotted = r"((?:[\w$]+\s*\.\s*)*[A-Z][\w$]*)"
        made = re.search(rf"{'' if file.lang == 'kotlin' else 'new +'}(?<![\w$.)\]]){dotted}\s*(?:<[^()]*>)?\s*\((?:[^()]|\((?:[^()]|\([^()]*\))*\))*\)\s*\)?$", what)
        found = made or re.search(rf"(?<![\w$.)\]]){dotted}$", what)
        if found:
            words = _words_of(found.group(1))
            return {words} if made or not _CONSTANT.fullmatch(words[-1]) else self._of_a_constant(file, words, site, caller) or {words}
        named = re.search(r"(?<![\w$.)\]])(this\s*\.\s*)?([\w$]+)$", what)
        return self._declared_near(file, named.group(2), site, caller, field=bool(named.group(1))) if named else set()

    def _of_a_constant(self, file, words, site, caller):
        """The same of what is written like a constant, ``INSTANCE`` or ``Color.RED``; none where that may be a class, or nothing declares it."""
        *owner, name = words
        if self._project_kinds(name):
            return set()
        if owner:
            return self._of_a_field(name, [each for each, _ in self.family.bases.named(file.path, tuple(owner)) if each is not None])
        of_an_enum = next((each for each in self._classes_around(file, caller) if self._is_of_an_enum(each, name)), None)
        if of_an_enum is not None:
            return {tuple(of_an_enum.label.split("."))}
        return self._declared_near(file, name, site, caller, False) or self._brought_as(file, name)

    def _of_a_field(self, name, owners):
        """The same of the constant [name] of one of the classes [owners]."""
        ways = set()
        for node in owners:
            own, declares = ({(node.name,)}, True) if self._is_of_an_enum(node, name) else self._own_field(node, name)
            ways |= {(_THERE, node.path, each, node.label) if each else () for each in own} if declares else self._from_above(node, name)[0]
        return ways

    def _brought_as(self, file, name):
        """The same of a constant that the file imports by its name, ``import static p.Mode.FAST;``: () where nothing is seen of it."""
        whole = [fq for fq, alias, wildcard in file.model.get("imp", []) if not wildcard and (alias or fq.rpartition(".")[2]) == name]
        return {way for fq in whole for way in self._of_a_field(fq.rpartition(".")[2], self.family.bases.called(fq.rpartition(".")[0])) or {()}}

    def _is_of_an_enum(self, node, name):
        """Whether the class [node] is an enum that has the constant [name]."""
        body = self._body_of(self._file_of(node), node)
        said = re.search(rf"\benum\s+(?:class\s+)?{re.escape(node.name)}\b[^{{;]*\{{([^;]*)", body)
        return said is not None and re.search(rf"(?:^|[,\n}}])\s*{re.escape(name)}\s*(?:[(,{{}}\n]|$)", said.group(1)) is not None

    def _declared_near(self, file, name, site, caller, field, steps=0):
        """The names of each class that the nearest scope around the [site] which declares a value [name] says it is of; () for one it
        says nothing of, and none at all where no scope declares one. Of a [field] only the classes around are asked."""
        name = re.escape(name)
        if field:
            return self._declared_around(file, name, caller, True)
        if file.path not in self._values_of:
            self._values_of[file.path] = _JvmValues(file)
        around = self._class_around(file, caller)
        at = _place_of(file, site)
        said = self._values_of[file.path].of(name, at, file.offset(around.line, 0) if around is not None else 0, lambda stands: self._one_has(file, stands, name))
        if said is None:
            nearer = file.lang == "kotlin" and (self._extended_has(file, at, name) or self._a_block_has(file, name, at))
            return {(), _PERHAPS} if nearer else self._declared_around(file, name, caller)
        found = set()
        for words in said:
            as_another = words[:1] == (_SAME_AS,)  # ``val target = backend ?: return``
            found |= {words} if not as_another else {()} if steps > MAX_STEPS else self._declared_near(file, words[1], site, caller, False, steps + 1) or {()}
        return found

    def _one_has(self, file, names, name):
        """Whether one of the classes that [file] calls [names] may have a value [name]: one of the project, or one that is not seen to be from elsewhere."""
        for words in names:
            found = self.family.bases.named(file.path, words)
            nodes = [each for each, _ in found if each is not None]
            if not found or self._has_one(nodes, name) or self._has_one_above(nodes, name):
                return True
        return False

    def _a_block_has(self, file, name, at):
        """Whether a block of Kotlin around the place [at] runs on an object that may have a value [name], which comes before that of the
        class around the block: ``holder.run { log.go() }``."""
        for block in file.blocks_around(at):
            on = self._runs_on(file, *block)
            if on and self._one_has(file, [_words_of(on)], name) or on == "" and self._any_has(name):
                return True
        return False

    def _extended_has(self, file, at, name):
        """Whether a declaration of Kotlin around the place [at] runs its code on something that may have a value [name]: ``fun Holder.run() = log.go()``."""
        on = [words for words in map(_runs_its_code_on, file.heads_around(at)) if words]
        return bool(on) and self._one_has(file, on, name)

    def _any_has(self, name):
        """Whether a class of the project has a value [name] at all."""
        bases, gives = self.family.bases, re.compile(rf"\bva[lr]\s+{name}\b")
        return any(gives.search(text) and bases.at(path, number)[0] is not None for path, lines in bases.lines_with(name).items() for number, text in lines.items())

    def _declared_around(self, file, name, caller, field=False):
        """The same of the classes around the definition [caller], and of the file but for a [field]."""
        past = False
        for around in self._classes_around(file, caller):
            body = self._seen_in(file, around, caller)
            own = {()} if _hides(file.lang, body, name) else _declared_as(file.lang, body, name) or self._from_above(around, name)[0]
            if own:
                return {()} if field and past else own | {_PERHAPS} if () in own and not _hides(file.lang, body, name) else own
            past = True
        return set() if field or file.lang == "java" else _declared_as(file.lang, self._body_of(file, None), name)

    def _seen_in(self, file, around, caller):
        """What of the class [around] of Kotlin or Java tells of the values that the definition [caller] in it sees: not what only its
        constructor is given, ``class Row(log: Log)``, but for what that itself runs."""
        body = self._body_of(file, around)
        key = file.path, around.key, "seen"
        if key not in self._bodies:
            self._bodies[key] = _without_what_it_is_given(body, file.lang)
        return body if file.lang == "kotlin" and caller.key == around.key else self._bodies[key]

    def _has_one_above(self, nodes, name):
        """Whether one of the classes [nodes] has a value [name] from a class of the project that it stands on."""
        return self._has_one({each.key: each for node in nodes for each, _ in self.family.above(node)[0]}.values(), name)

    @staticmethod
    def _has_one(nodes, name):
        """Whether one of the classes [nodes] has a value [name] itself."""
        for up in nodes:
            text = "\n".join((S._read_text(up.path) or "").split("\n")[up.line - 1 : up.end])  # skipcq: PYL-W0212
            if re.search(rf"\bva[lr]\s+{name}\b", text) if up.lang == "kotlin" else _declared_as(up.lang, text, name):
                return True
        return False

    def _body_of(self, file, around):
        """The text of the class [around], or of the file for None, without the functions and the classes in it."""
        key = file.path, around and around.key
        if key not in self._bodies:
            first, last = (around.line, around.end) if around else (1, len(file.lines))
            lines = file.lines[first - 1 : last]
            for symbol in file.model["syms"]:
                inner = symbol["k"] in self.graph.CLASS_KINDS or symbol["k"] in ("function", "method", "constructor")
                if inner and first <= symbol["s"] and (symbol["e"] or 0) <= last and (around is None or symbol["s"] > first):
                    lines[symbol["s"] - first : (symbol["e"] or symbol["s"]) + 1 - first] = [""] * ((symbol["e"] or symbol["s"]) + 1 - symbol["s"])
            self._bodies[key] = "\n".join(lines)
        return self._bodies[key]

    def _of_another_kind(self, site, nodes):
        """OTHER for a value or a type of the name, which none of [nodes] is."""
        return (OTHER, "") if "use" in site and all(self.graph._another_symbol(site, node) == OTHER for node in nodes) else None  # skipcq: PYL-W0212

    def _imports_it(self, file):
        """How a file of Kotlin or Java brings in the name of what is renamed: "alone", "among all" of its class or package, "perhaps", or ""."""
        said = [(self._named_in_an_import(fq.split(".") + ([self.name] if wildcard else [])), wildcard) for fq, alias, wildcard in file.model.get("imp", []) if not alias]
        found = [wildcard for sure, wildcard in said if sure == EXACT]
        return "alone" if False in found else "among all" if found else "perhaps" if any(sure != OTHER for sure, _ in said) else ""

    def _brought(self, file, site, caller):
        """The verdict on the name alone in a file of Kotlin or Java whose imports bring it in: that it is what is renamed, unless
        something nearer has the name, a class around it or, before what is imported among others, its own package."""
        if self.kin != "jvm" or site["receiver"] is not None or not self._may_be_brought(site):
            return None
        how = self._imports_it(file)
        if not how or "use" in site and self.graph._shadowed(site) is not None:  # skipcq: PYL-W0212
            return None
        if how == "perhaps":
            return (OTHER, "") if self._has_a_nearer(file, caller) else (UNSURE, _BROUGHT)
        if not (how == "among all" and self._has_one_beside(file)) and not self._has_a_nearer(file, caller):
            return EXACT, ""
        return (OTHER, "") if self.target.is_class or file.lang == "java" else None

    def _has_one_beside(self, file):
        """Whether the package of the [file] has another definition of the name, which comes before what all of a package is brought in for."""
        return any(not node.scope and self._package(node) == file.model.get("pkg", "") for node in self.rivals)

    def _may_be_brought(self, site):
        """Whether an import of the name can settle the use [site]: not where the same import brings in another one as well."""
        if self.typed and "use" in site or not (self.target.is_class or site["kind"] in ("call", "ref")):
            return False
        return not any(node.scope == self.target.scope and self._package(node) == self._package(self.target) for node in self.rivals)

    def _has_a_nearer(self, file, caller):
        """Whether a class around the use, or one that it stands on, has another definition of the name."""
        near = {key for node in self._classes_around(file, caller) for key in [(node.path, node.label), *((each.path, each.label) for each, _ in self.family.above(node)[0])]}
        return any((node.path, node.scope) in near for node in self.rivals)

    def _against_rivals(self, file, site, caller, mine):
        """The verdict on a use that the graph gives to what is renamed as surely as [mine], by what it gives the others."""
        rivals = self._rivals_there(file, site, caller)
        other, rival = max(((self._rate(site, node, file, caller), at) for at, node in enumerate(rivals)), default=(OTHER, 0))
        if not mine:
            return self._unplaced(file, site)
        if other > mine:
            return OTHER, ""
        if mine == UNSURE:
            return UNSURE, "nothing says what it is called on" if site["receiver"] else "nothing settles which one it is"
        if other == mine:
            return UNSURE, f"it may as well be the one of {self._at(rivals[rival])}"
        if site["receiver"] is None and "use" not in site and self._own_value(file, caller):
            return UNSURE, "a parameter or a local of that name is declared around it"
        return mine, ""

    def _rivals_there(self, file, site, caller):
        """The rivals that the use [site] may be of: what Go finds in a package, by the name of that, is no method."""
        in_a_package = self.kin == "go" and not self.method and site["receiver"] is not None and not self._declares(file, caller, site["receiver"])
        return [node for node in self.rivals if not self._is_a_method(node)] if in_a_package else self.rivals

    def _rate(self, site, node, file, caller):
        """How sure the graph is that the use [site] reaches the definition [node]."""
        if not self._can_name(site["path"], node) or site["receiver"] is None and self._needs_a_receiver(node):
            return OTHER
        everyone = [*self.family.nodes, *self.rivals]
        if self.extension and (site["receiver"] or "").startswith("<new>:"):
            site = dict(site, receiver="<expr>")  # what is made there is a value like another
        edge = self.graph._tree_edge(site, node, self.alone, everyone, everyone)  # skipcq: PYL-W0212
        if edge is None:
            edge = self.graph.assess(site, node, file.model, caller, self.root, self.alone)
        return edge or OTHER

    def _by_receiver(self, file, site, caller):
        """The verdict that what stands before the dot, or the class around a use without one, gives by itself; or None."""
        receiver = site["receiver"]
        if self.local:
            return (EXACT, "") if receiver is None and "use" in site else None if receiver is None else (OTHER, "")
        if site["kind"] == "use" and file.lang == "java" and not self.target.is_class:
            return OTHER, ""  # a method is only ever called there, or referred to after ::
        if self.typed:
            return self._of_a_method(file, site, caller)
        if self.kin not in TYPED and not self.target.is_class:
            return self._untyped(site) or self._of_a_function(file, site, caller)
        return (self._renamed_here(file, site) if receiver is None and not self.facade else self._of_a_function(file, site, caller)) or self._of_a_nested(file, site, caller)

    def _of_a_method(self, file, site, caller):
        """The same for a method, in a language whose files say what a receiver is."""
        receiver = site["receiver"]
        if receiver in self.graph.itself(file.lang) or (receiver is None and self.kin == "jvm"):
            said = self._within(file, site, caller)
            valued = said == (EXACT, "") and receiver != "super" and self._as_a_value(file, self._class_around(file, caller))
            return (UNSURE, _VALUED) if valued else said
        return self._on_a_type(file, site) or self._on_a_value(file, site) or self._extended(file, caller) or (self._typed_elsewhere(site) if "use" in site else None)

    def _on_a_value(self, file, site):
        """The verdict on what a file of Java calls on a value, where the renamed method is a static one: that is called on its class,
        and on a value only where the class has any. None for a value that is declared as one of the classes that have it."""
        receiver = site["receiver"]
        if file.lang != "java" or not self.family.all_static or receiver is None:
            return None
        declared = receiver.removeprefix("<new>:") if receiver.startswith("<new>:") else file.model["vars"].get(receiver)
        near = {node.name for node in self.family.types.values()} | self.graph._owners(self.target)  # skipcq: PYL-W0212
        if declared in near or receiver in near:
            return None
        return (OTHER, "") if declared or not self._has_values(near) else (UNSURE, "nothing says what it is called on")

    def _has_values(self, names):
        """Whether a file of Java or Kotlin may have a value of one of the classes [names]: it says more of one than what a class of
        static methods is named for, to call them."""
        if self._values is None:
            named = re.compile(rf"(?P<made>\bnew\s+)?(?<![\w$.])(?:{'|'.join(map(re.escape, sorted(names)))})(?![\w$])(?!\s*(?:\.|::))(?P<built>\s*\()?")
            self._values = False
            for path in sorted(self.graph.grep_names(self.root, sorted(names))):
                lang = self.graph._language(path)  # skipcq: PYL-W0212
                text = self.graph._scan(S._read_text(path) or "", lang)[2] if self.graph._family(lang) == "jvm" else ""  # skipcq: PYL-W0212
                for each in named.finditer(text):
                    before = text[max(0, each.start() - 80) : each.start()].rpartition("\n")[2]
                    declared = re.search(r"\b(?:class|interface|enum|record|object)\s+$", before) or re.match(r"\s*import\b", before)
                    if not declared and (each.group("made") or not each.group("built") or lang == "kotlin"):
                        self._values = True
                        return True
        return self._values

    def _untyped(self, site):
        """UNSURE where a function and a method share a name, in a language whose files do not say what a receiver is, and
        the use has the form of the other one."""
        if self.kin == "go":
            alone = site["receiver"] is None and self.method
            return (UNSURE, "a method of an interface, or a function of that name") if alone else None
        if site["dotted"] == self.method or not self.rivals:
            return None
        return UNSURE, f"another definition has the name, and this is called {'on a value' if site['dotted'] else 'on nothing'}"

    def _of_a_function(self, file, site, caller):
        """OTHER for a function of a file or a package, or a class of a package, where what stands before the dot is neither: a
        value has methods, and ``Icons.Schedule`` is not the class Schedule. In Python and JavaScript a module is a value too:
        one that is handed on may be anything nothing tells the type of."""
        named = (site["qualified"] or site["receiver"] or "").rstrip(".")
        if self.facade and file.lang == "java":
            return self._on_the_facade(file, named)
        if site["receiver"] is None or self.target.scope or self._is_home(file, site, named):
            return None
        if self.kin == "go" and self._embedded():
            return self._as_a_field()
        if named == "this" and self._is_an_object_of_a_home(file, site, caller):
            return UNSURE, "this may be an object that has the function under its name"
        return self._on_a_module(file, site, named)

    def _on_a_module(self, file, site, named):
        """The verdict on the name after the dot of the value [named], by whether that may be the module, see _as_a_module."""
        known = {*self.graph.itself(file.lang), "<text>", *(_JS_VALUES if self.kin == "js" else ())}
        if self.kin not in ("python", "js") or named in known or site["receiver"].startswith("<new>:"):
            return OTHER, ""
        return self._as_a_module(file, {file.model["vars"].get(f"{before}{site['receiver']}") for before in ("", "self.", "this.")} - {None})

    def _as_a_module(self, file, declared):
        """The verdict on the name after a dot of a value that is [declared] as those types: UNSURE where it may be the module, which
        is handed on as a value somewhere, and none of the types rules that out."""
        if not all(map(self._is_open, declared)) or not self._handed_on():
            return OTHER, ""
        return UNSURE, f"the module is taken for a value at {self._handed_on()}, and nothing says what this is called on"

    def _is_open(self, name):
        """Whether a module may be a value of the type [name]: one that says nothing, or only what its values have."""
        if name in _ANYTHING or len(name) == 1:
            return True
        if self.kin == "js":
            return bool({"interface", "type", "typealias"} & {symbol["k"] for _, symbol in self._definitions_of(name)})
        return any("Protocol" in (S._read_text(path) or "").split("\n")[symbol["s"] - 1] for path, symbol in self._definitions_of(name))  # skipcq: PYL-W0212

    def _is_an_object_of_a_home(self, file, site, caller):
        """Whether ``this`` at [site] of a JavaScript file is that of an object, and one that may have the renamed function."""
        return self.kin == "js" and any(file.path == home.path for home in self.homes) and self._class_around(file, caller) is None and "line" in site

    def _on_the_facade(self, file, named):
        """The verdict on a use in Java of a function of a Kotlin file, a static method of the class that file is to Java."""
        package = self._package(self.target)
        whole = f"{package}.{self.facade}" if package else self.facade
        imported = any((fq == package) if wildcard else (fq == whole) for fq, _, wildcard in file.model.get("imp", []))
        return (EXACT, "") if named == whole or named == self.facade and (imported or file.model.get("pkg", "") == package) else (OTHER, "")

    def _is_home(self, file, site, named):
        """Whether [named], what stands before the dot of the use [site], may be the package or the module of what is renamed."""
        if self.kin == "jvm":
            package = self._package(self.target)
            return self.extension or bool(package) and package.startswith(named)
        if self.kin == "go":
            return self.method or site["receiver"] in {alias or path.rsplit("/", 1)[-1] for path, alias in file.model.get("imp", [])}
        return self.kin not in TYPED or named.split(".")[0] in file.model.get("py" if self.kin == "python" else "js", {})

    def _of_an_extension(self, file, site):
        """The verdict on what may be a call of an extension of a class of the project by what it is called on, None where
        that fits: ``TAG.matches(text)`` is a pattern's where TAG is one. UNSURE where only a line pattern says what it is, and
        where nothing does and others have the name."""
        extended = self._extended_class()
        if extended is None or site["receiver"] == "this":
            return None
        read, declared = self._declared_there(file, site)
        if declared is None or read and any(read == name for name, _, _ in site["reading"]["own"]):
            return (UNSURE, "nothing says what it is called on") if self.rivals or self.name in _KOTLINS_OWN else None
        if self._is_one_of(declared, extended, file):
            return None
        return (OTHER, "") if read and self._defined(extended) and not self._defined(read) else (UNSURE, f"it is called on a {declared}")

    def _declared_there(self, file, site):
        """(the class that the tree reads for what the use [site] is called on, the one that anything says of it), each None where nothing does."""
        read = self.graph._receiver_type(site["reading"], site["use"]) if "use" in site else None  # skipcq: PYL-W0212
        cast = re.search(r"\bas\??\s+(?:\w+\.)*(\w+)(?:<[^()]*>)?\??\s*\)\s*\??\.\s*$", site["text"][: site["at"]])  # ``(it as? Page).size()``
        return read, read or (cast.group(1) if cast else "") or site["receiver"].partition("<new>:")[2] or file.model["vars"].get(site["receiver"])

    def _is_one_of(self, declared, extended, file):
        """Whether a value [declared] so in [file] is one of the class [extended], of the project or of Kotlin itself."""
        return declared == extended or extended in _ABOVE.get(declared, ()) or self.graph._is_subtype(declared, extended, file.model, self.target)  # skipcq: PYL-W0212

    def _extended_class(self):
        """The name of the class that the renamed extension is of; None for one of anything, or of what an alias names."""
        found = re.search(rf"\bfun\s+(?:<(?P<own>[^()]*)>\s*)?(?:\w+\.)*(?P<name>\w+)(?:<[^()]*>)?\??\s*\.\s*`?{re.escape(self.name)}\b", self._line_of(self.target))
        if found is None or found.group("name") == "Any" or re.search(rf"\b{found.group('name')}\b", found.group("own") or ""):
            return None
        return found.group("name") if "typealias" not in self._defined(found.group("name")) else None

    def _defined(self, name):
        """What the types of the project called [name] are: a class, an interface, a typealias."""
        return {symbol["k"] for _, symbol in self._definitions_of(name)} & {*self.graph.CLASS_KINDS, "typealias"}

    def _definitions_of(self, name):
        """[(path, symbol)] of what the project defines as [name] in the languages the renamed one can be used from."""
        if name not in self.types:
            found = self.graph.definitions_in(self.graph.grep_names(self.root, [name]), [name])[name]
            self.types[name] = [(path, symbol) for path, symbol in found if self.graph._family(self.graph._language(path)) == self.kin]  # skipcq: PYL-W0212
        return self.types[name]

    def _renamed_here(self, file, site):
        """OTHER for a name of a JavaScript file that its import gives to something exported under another name."""
        entry = file.model.get("js", {}).get(self.name) if self.kin == "js" else None
        return (OTHER, "") if entry and entry[1] != self.name and site["path"] != self.target.path else None

    def _of_a_nested(self, file, site, caller):
        """OTHER for the name alone of a class nested in another one, in Kotlin or Java and where no tree read the use, unless
        it stands in that other class or one below it, or the file imports it: nothing else reaches it by its name. OTHER too
        for that name after anything but that class's: ``TextToolbarStatus.Hidden``."""
        if self.kin != "jvm" or not self.target.scope or "use" in site:
            return None
        if site["receiver"] is not None:
            return self._on_another(file, site["receiver"])
        owners = self.graph._owners(self.target)  # skipcq: PYL-W0212
        around = [] if caller.kind == "file" else caller.label.split(".")
        inside = any(name in owners or self.graph._is_subtype(name, owner, file.model, self.target) for name in around for owner in owners)  # skipcq: PYL-W0212
        return None if inside else (OTHER, "")

    def _on_another(self, file, name):
        """OTHER for the name of a nested class after [name] where that is none of the class around it: neither its name, nor
        one the file or the project gives it, nor a class of Java below it."""
        owners = self.graph._owners(self.target)  # skipcq: PYL-W0212
        renamed = name in {alias for _, alias, _ in file.model.get("imp", [])} or "typealias" in self._project_kinds(name)
        if name in owners or renamed or any(self.graph._is_subtype(name, each, file.model, self.target) for each in owners):  # skipcq: PYL-W0212
            return None
        return OTHER, ""

    def _within(self, file, site, caller):
        """The verdict on a use through this, or by the name alone where that may mean it, by the class it stands in."""
        named = self._names_its_class(file, site)
        if named:
            return self._within_the_named(file, site, caller, named)
        around = self._class_around(file, caller)
        said = self._before_the_class(file, site, caller, around)
        return said if said is not None or around is None else self._in_the_class(file, site, caller, around)

    def _within_the_named(self, file, site, caller, named):
        """The same of a use that says itself which class around it is meant, the one called [named]."""
        around = next((each for each in self._classes_around(file, caller) if each.name == named), None)
        if around is not None:
            return self._in_the_class(file, site, caller, around)
        said = self._by_classes(file, {(named,)}, "" if caller.kind == "file" else caller.label)  # ``Job.super.run()`` of an interface
        return said or (UNSURE, f"it is not known what {named} is")

    def _in_the_class(self, file, site, caller, around):
        """The same by what the class [around] has."""
        if site["receiver"] == "super" and self._has_it(around) and self._above_is_outside(around):
            self.handed = self.handed or (file.path, site["line"], around.label)
            return OTHER, ""
        if not self._has_it(around):
            return self._in_one_without_it(file, site, around)
        if file.lang == "java" and site["kind"] == "call" and self._means_an_inherited_one(file, site, around):
            return OTHER, ""
        if site["receiver"] is None and file.lang == "kotlin" and self._means_one_further_out(file, site, caller):
            return UNSURE, "the nearest one of the name does not take as much as it is given there"
        return self._in_one_that_has_it(around)

    @staticmethod
    def _names_its_class(file, site):
        """The class around it that a use says itself to be of, ``App.this.save()``, ``App.super::save``, ``super@App.save()``; None where it says none."""
        if site["receiver"] not in ("this", "super"):
            return None
        at = _place_of(file, site)
        said = {"java": r"([\w$]+)\s*\.\s*(?:this|super)\s*(?:\.|::)\s*(?:<[^()]*>\s*)?$", "kotlin": r"\bsuper(?:<[^()]*>)?@(\w+)\s*\.\s*$"}.get(file.lang)
        named = re.search(said, file.masked[max(0, at - 200) : at]) if said else None
        return named.group(1) if named else None

    def _means_an_inherited_one(self, file, site, around):
        """Whether a call of Java by the name alone or through ``this`` is of another method that the class [around] has from above, of the project or not, as
        none of those that are renamed takes as many values as it gives."""
        given = _count_of_values(file, _place_of(file, site))
        above, outside = self.family.above(around)
        has = [(each.path, symbol["s"]) for each in (around, *(up for up, _ in above)) for symbol in self.family.handed(each, around)]
        ours = [place for place in has if place in self.family.rows]
        if given is None or not ours or any(self._has_room_for(given, *place) for place in ours):
            return False
        return bool(outside) or any(self._has_room_for(given, *place) for place in has if place not in self.family.rows)

    def _means_one_further_out(self, file, site, caller):
        """Whether a call of Kotlin by the name alone may be of another one, of a class further out or of none, as those of what is renamed have
        not as many parameters as it gives values."""
        outer = {(each.path, each.label) for each in [*self._classes_around(file, caller)][1:]}
        if not any(not node.scope or (node.path, node.scope) in outer or self._is_in_a_companion(node, file, caller) for node in self.rivals):
            return False
        given = _count_of_values(file, _place_of(file, site))
        return given is not None and not any(self._has_room_for(given, *place) for place in self.family.rows)

    def _is_in_a_companion(self, node, file, caller):
        """Whether the definition [node] is one of the companion of a class around the [caller] in a Kotlin [file]: called there by its name alone too."""
        if node.path != file.path or not node.scope:
            return False
        labels = {each.label for each in self._classes_around(file, caller)}
        owner = next((each for each in file.model["syms"] if each["k"] in self.graph.CLASS_KINDS and self.graph._label(each) == node.scope), None)  # skipcq: PYL-W0212
        of_one = owner is not None and re.search(r"\bcompanion\s+object\b", file.line(owner["s"])) is not None
        return node.scope in labels and bool(node.companion) or of_one and node.scope.rpartition(".")[0] in labels

    def _has_room_for(self, given, path, number):
        """Whether the function of Kotlin or Java that line [number] of [path] declares takes as many values as are [given]; True where that is not
        seen."""
        file = self._file_at(path)
        asked = _asked_by(file, file.offset(number, max(0, self._declared_at(file, number)))) if file.family == "jvm" and number <= len(file.lines) else None
        if asked is None:
            return True
        needed = sum(not left_out and not many for _, _, left_out, many in asked)
        return needed <= given and (given <= len(asked) or any(many for *_, many in asked))

    def _in_one_without_it(self, file, site, around):
        """The verdict on such a use in the class [around] of the [file], which has none of the family's."""
        above, outside = self.family.above(around)
        said = self._of_one_above(file, site, around, [each for each, _ in above]) if self.kin == "jvm" else None
        if said is not None or outside or "." in around.label or site["receiver"] is None and self.target.lang != "java":
            return said
        if site["receiver"] is None or self._gives_it(file, around, [each for each, _ in above]):
            return OTHER, ""
        return UNSURE, f"nothing says what gives {_one(around.name)} the name"

    def _before_the_class(self, file, site, caller, around):
        """What says of a use through this, or by the name alone, before the class [around] it does."""
        said = self._nearer_than_the_class(file, site, around)
        if said is not None or around is None:
            return said
        if site["receiver"] == "super" and file.lang == "kotlin":
            return self._above_an_object(file, site, caller)
        if site["receiver"] is not None:
            return self._on_another_object(file, site, caller)
        return self._on_a_nearer_one(file, site, around) if file.lang == "kotlin" and "use" not in site else None

    def _above_an_object(self, file, site, caller):
        """The verdict on a use through ``super`` in an object of Kotlin without a name, by what that stands on; None outside of one."""
        at = _place_of(file, site)
        made = next(file.kotlin_objects_around(at), None)
        if made is None:
            return None
        said = self._by_classes(file, set(made), "" if caller.kind == "file" else caller.label) if made else None
        return said or (UNSURE, "it stands in an object of something that is not known")

    def _on_a_nearer_one(self, file, site, around):
        """The verdict on a use of Kotlin by the name alone in ``fun Draft.write() = save(2)`` or ``object : Draft() {`` in the class [around],
        where Draft has something of the name: it is of that, as far as it takes what it is given, before it is of the class around."""
        having = self._having_it(file, site)
        if not having:
            return None
        if len(having) > 1 or self._has_it(around) or (around.path, around.label) in self._rivals_of_classes():
            return UNSURE, f"{_one([*having][0][-1])}, whose object it stands in, has one of the name, and is not the only one"
        return self._by_classes(file, set(having)) if any(having.values()) else (OTHER, "")

    def _having_it(self, file, site):
        """{the names of a class: whether what it has is what is renamed} of those that the use [site] in a file of Kotlin stands in an object
        without a name or an extension of, as far as they have something of the name that can be meant there."""
        having = {}
        for words in _objects_at(file, file.offset(site["line"], site["at"])):
            near = [one for one, _ in self.family.meant(".".join(words), file.path)]
            ours = any(self.family.has_it(one) not in (None, OTHER) for one in near)
            if ours or any(self._is_seen_from(file, site, each, node) for one in near for each, node in self._of_them(one)):
                having[words] = ours
        return having

    def _of_one_above(self, file, site, around, above):
        """The verdict on such a use in a file of Java or Kotlin where the class [around], or one of those [above] it, has another one of the
        name, which comes before those of the classes around it; None where none has."""
        if not self._has_another(around, above):
            return None
        if site["receiver"] is not None:
            return OTHER, ""
        if file.lang == "kotlin" and self._is_further_out(around):
            return UNSURE, f"both {_one(around.name)} and a class around it have one of the name"
        return OTHER, ""

    def _has_another(self, around, above):
        """Whether the class [around] has another definition of the name, its own or one of those [above] it that it has from there."""
        rivals = self._rivals_of_classes()
        having = [(each, node) for each in (around, *above) for node in rivals.get((each.path, each.label), ()) if _holds(each, node.line)]
        return self._is_a_component(around) or any((each.key == around.key or self.family.reaches(each, node.line, around)) and not self.family.is_of_an_object(node) for each, node in having)

    def _is_a_component(self, around):
        """Whether the class [around] is a record of Java with a component of the name, which it has a method for: ``record Row(int save)``."""
        if around.lang != "java":
            return False
        file = self._file_of(around)
        given = re.match(rf"[^(;{{]*\brecord\s+{re.escape(around.name)}\s*(?:<[^()]*>)?\s*\(([^{{}}]*)\)", file.masked[file.offset(around.line, 0) :][:2000])
        return given is not None and re.search(rf"[\w>\]]\s+{re.escape(self.name)}\s*(?:,|$)", given.group(1)) is not None

    def _rivals_of_classes(self):
        """{(path, the name of what it stands in): [the other definitions of the name there]}."""
        if self._by_owner is None:
            self._by_owner = {}
            for node in self.rivals:
                self._by_owner.setdefault((node.path, node.scope), []).append(node)
        return self._by_owner

    def _is_further_out(self, around):
        """Whether a class around the class [around] has the renamed method."""
        parts = around.label.split(".")
        return any(path == around.path and label == ".".join(parts[:n]) for n in range(1, len(parts)) for path, label in (*self.family.types, (self.target.path, self.target.scope)))

    def _gives_it(self, file, around, above):
        """Whether the class [around] of the [file], or one of those [above] it, is seen to have something else of the name."""
        near = {(each.path, each.label) for each in (around, *above)}
        if self.kin == "jvm" and file.lang == "java" or any((node.path, node.scope) in near for node in self.rivals):
            return True
        name = re.escape(self.name)
        for each in (around, *above):
            said = self._file_of(each)
            text = said.masked[said.offset(each.line, 0) : said.offset(each.end, len(said.lines[each.end - 1]))]
            deep = re.search(r"\n([ \t]*)\S", text)
            own = rf"|^{deep.group(1)}(?:(?:override|static|declare)\s+)*#?{name}\s*[?!]?\s*[:=]" if deep else ""
            if re.search(rf"\b(?:self|cls|this)\s*\.\s*#?{name}\s*(?::[^=\n]*)?=(?!=)|\b(?:va[lr]|public|private|protected|readonly)\s+#?{name}\b{own}", text, re.MULTILINE):
                return True
        return False

    def _on_another_object(self, file, site, caller):
        """The verdict on a use through ``this`` or ``self`` where that is not an object of the class around: of what an extension or a block of
        Kotlin runs on, of whatever a function of JavaScript is called on, or of what a function in a method of Python is given."""
        at = _place_of(file, site)
        if self.kin == "python":
            others = file.python is not None and file.parsed_at(site["line"], site["at"]) in file.python.others
            return (UNSURE, "the function it stands in is given another object") if others else None
        if self.kin == "js":
            return (UNSURE, "the function it stands in may be called on another object") if self._names_of(file).class_of_this(at) == _ANOTHERS else None
        if file.lang != "kotlin" or site["receiver"] != "this":
            return None
        ways = self._runs_here_on(file, site, caller, at)
        return None if ways is None else self._by_classes(file, ways, "" if caller.kind == "file" else caller.label) or (UNSURE, "the code it stands in runs on another object")

    def _runs_here_on(self, file, site, caller, at):
        """The names of each class, () for one that is not told, of what the code of Kotlin at the place [at] runs on; None for the class around."""
        for block in file.blocks_around(at):
            on = self._runs_on(file, *block)
            if on is not None:
                told = self._classes_of(file, _handed_to(*block), site, caller) if block[0] in _BLOCKS_OF_A_VALUE else ()
                return told or {_words_of(on) if on else ()}
        for head in file.heads_around(at):
            words = _runs_its_code_on(head)
            if words:
                return {words}
            alone = re.search(r"\bobject\s*(?::\s*([\w$.]+)\s*(?:<[^()]*>)?\s*(?:\([^()]*\))?\s*)?(\{|$|,)", head)
            if alone:  # an object without a name is one of what it stands on, where that is one class
                return {_words_of(alone.group(1)) if alone.group(1) and alone.group(2) == "{" else ()}
            if re.search(r"\b(?:class|interface|object)\b", head):
                return None
        return None

    def _in_one_that_has_it(self, around):
        """The verdict on a use through this in the class [around] of the family, as sure as it is one."""
        said = (EXACT, "") if self.kin == "jvm" or self.family.has_from_above(around) else self._of_a_mixin(around)
        return self._as_sure_as(UNSURE) if self.family.is_unsure(around) and said[0] else said

    def _in_a_block(self, file, site, caller):
        """The verdict on the name alone in a block of Kotlin that runs on an object, ``JSONObject().apply { put(name, it) }``: that
        has the first word on what it means there. None outside of one, and where the tree tells what each block runs on."""
        if file.lang != "kotlin" or site["receiver"] is not None or self.target.is_class or self.local:
            return None
        if "use" in site and self._is_claimed(file, site):
            return None
        near = {node.name for node in self.family.types.values()} | (self.graph._owners(self.target) if self.target.scope else set())  # skipcq: PYL-W0212
        at = _place_of(file, site)
        said = (self._in_block(file, block, site, caller, near) for block in file.blocks_around(at))
        return next(filter(None, said), (None,))[0]

    def _in_block(self, file, block, site, caller, near):
        """(the verdict on it in the one [block], or None where that leaves it to what stands around all of them,), and None where the
        block says nothing; the classes called [near] have what is renamed."""
        on = self._runs_on(file, *block)
        if on is None:
            return None
        by_class = on and self.typed and block[0] in _BLOCKS_OF_A_VALUE
        ways, scope = self._classes_of(file, _handed_to(*block), site, caller) if by_class else set(), "" if caller.kind == "file" else caller.label
        said = self._by_classes(file, ways, scope) if by_class else None
        if said == (OTHER, "") and self._is_shut_there(file, site, ways, scope):
            return None
        if said is None and on in near:
            return ((EXACT, "") if self.target.member else None,)
        said = said or self._has_first(on)
        return None if said is None else (said,)

    def _is_shut_there(self, file, site, ways, scope):
        """Whether all that the classes which the file calls by the names [ways] have of the name is private, and the use [site] in none of them."""
        nodes = [each for words in ways for each, _ in self.family.bases.named(*self._where(file, words, scope))]
        return bool(nodes) and not any(self._is_seen_from(file, site, each, node) for around in nodes for each, node in self._of_them(around))

    def _of_them(self, around):
        """[(class, definition)] of the other definitions of the name in the class [around] and those it stands on."""
        rivals = self._rivals_of_classes()
        classes = (around, *(up for up, _ in self.family.above(around)[0]))
        return [(each, node) for each in classes for node in rivals.get((each.path, each.label), ()) if _holds(each, node.line) and not self._extends(node)]

    def _is_seen_from(self, file, site, each, node):
        """Whether the use [site] can mean the definition [node] of the class [each] of Kotlin on an object of it: not one that is private there."""
        return (file.path == each.path and each.line <= site["line"] <= each.end) or not self.family.is_private(node)

    def _is_claimed(self, file, site):
        """Whether the tree tells what each block around the [site] runs on."""
        return self.graph._on_chain_time(lambda: next(iter(self.graph._claims(file.path, file.reading, site["use"][1], self.name)), ())) is not None  # skipcq: PYL-W0212

    def _has_first(self, name):
        """The verdict on the name in a block that runs on a class [name] without what is renamed; None where that has nothing of the name."""
        kinds = self._defined(name)
        if not kinds or "typealias" in kinds or any(self.family.above(self.graph.Node(path, symbol, "kotlin"))[1] for path, symbol in self._definitions_of(name)):
            return UNSURE, f"it stands in a block on {_one(name) if name else 'something else'}, which may have {_one(self.name)} too"
        return (OTHER, "") if any(node.scope.split(".")[-1] == name for node in self.rivals) else None

    def _runs_on(self, file, called, before, given):
        """The class of what the block given to the function [called] runs on, by what stands [before] its name and in its brackets,
        [given]; "" where nothing tells, and None where it runs on nothing."""
        if called in _BLOCKS_OF_A_VALUE:
            what = _handed_to(called, before, given)
            if called == "run" and what == before or re.search(r"(?:^|[^\w.])this$", what):
                return None  # ``run { ... }``: there is nothing it would run on but what is around it
            return self._class_of(file, what)
        if called not in _BLOCKS_ON or self._definitions_of(called):
            return self._given_a_block_on(file, called)
        on = _BLOCKS_ON[called]
        return None if on in _BLOCKS_WITH and self.name not in _BLOCKS_WITH[on] and not self._imports_another(file) else on

    @staticmethod
    def _class_of(file, what):
        """The class of the value that the Kotlin code [what] ends with, ``JSONObject()`` or a name that has a type; "" for any other."""
        made = re.search(r"(?<![\w.])([A-Z]\w*)(?:<[^()]*>)?\s*\((?:[^()]|\([^()]*\))*\)$", what)
        named = re.search(r"(?<![\w.)\]])(\w+)$", what)
        return made.group(1) if made else file.model["vars"].get(named.group(1), "") if named else ""

    def _given_a_block_on(self, file, called):
        """The class that the function [called] runs a block on by its parameter, ``block: Scope.() -> Unit``, see _runs_on."""
        ours = [self._line_of(self.graph.Node(path, symbol, "kotlin")) for path, symbol in self._definitions_of(called) if symbol["k"] in ("function", "method")]
        typed = [found.group(1) for found in (re.search(r":\s*\(?\s*(?:suspend\s+)?([A-Za-z_]\w*)(?:<[^()]*>)?\s*\.\s*\(", line) for line in ours) if found]
        if typed:
            return typed[0] if len(typed[0]) > 1 else ""
        if ours:
            return None
        return "" if self.name in _BLOCK_METHODS or re.match(r"build[A-Z]", called) or self._imports_another(file) and called not in self.graph._KNOWN_LAMBDAS | _PLAIN_BLOCKS else None  # skipcq: PYL-W0212

    def _imports_another(self, file):
        """Whether the Kotlin file has the name from elsewhere as well, by itself: ``import kotlinx.serialization.json.put``. Compose's
        for a modifier, ``Modifier.size(20.dp)``, is not meant: no block runs on one."""
        elsewhere = [fq for fq, alias, wildcard in file.model.get("imp", []) if not wildcard and (alias or fq.rpartition(".")[2]) == self.name and self._named_in_an_import(fq.split(".")) == OTHER]
        on_modifier = re.compile(rf"\b[mM]odifier\b(?:[^\n;{{}}]|\n\s*(?=\.))*?\.\s*{re.escape(self.name)}\s*\(")
        return any(not (fq.startswith("androidx.compose.") and on_modifier.search(file.plain)) for fq in elsewhere)

    def _nearer_than_the_class(self, file, site, around):
        """The verdict that something between the use and the class [around] it gives: what claims the name there, or an object."""
        if file.lang == "kotlin" and site["receiver"] is None and self._has_a_local(file, site):
            return UNSURE, f"a function in the one around it is called {self.name} too"
        said = self._claimed(file, site) if "use" in site and site["receiver"] is None else None
        if said is None and file.lang == "java" and "offset" in site:
            said = self._in_an_object(file, site, around)
        return said

    def _has_a_local(self, file, site):
        """Whether a function around the [site] in a file of Kotlin has one of its own of the name before it: that is what is called
        there, unless it does not take what it is given."""
        at = _place_of(file, site)
        functions = {self.graph._label(each) for each in file.model["syms"] if each["k"] not in self.graph.CLASS_KINDS}  # skipcq: PYL-W0212
        for each in file.model["syms"]:
            if each["n"] == self.name and each["sc"] in functions and each["s"] <= site["line"]:
                declared = file.offset(each["s"], self._declared_at(file, each["s"]))
                sign, opened = file.opened_by(declared)
                if sign == "{" and declared < at < file.closed_at(opened):
                    return True
        return False

    def _above_is_outside(self, around):
        """Whether only a class outside the project can have the method that the class [around] calls through super."""
        above, outside = self.family.above(around)
        return bool(outside) and not any(self.family._declared(each) for each, _ in above)  # skipcq: PYL-W0212

    def _in_an_object(self, file, site, around):
        """The verdict on a use in the body of an object without a name in a file of Java, ``new Style() { ... }``: that object is
        what ``this`` and ``super`` are, and what has the name first. None outside of one, or where none of those around has it."""
        offset = site["offset"]
        for name, opened in file.objects_around(offset, file.offset(around.line, 0) if around is not None else 0):
            meant = [node for node, _ in self.family.meant(name, file.path)]
            if self._declared_in(file, opened, self.family.rows):
                return EXACT, ""
            has = {min(sure, level) for node, level in self.family.meant(name, file.path) for sure in (self.family.has_it(node),) if sure not in (None, OTHER)}
            if has:
                return self._as_sure_as(min(has))
            if site["receiver"] is not None or self._has_a_rival(file, opened, meant):
                return OTHER, ""
            if not meant and not (name in _KNOWN_OBJECTS and self.name not in _KNOWN_METHODS):
                return UNSURE, f"it stands in an object of {name}, which may have a method of that name"
        return None

    def _has_a_rival(self, file, opened, meant):
        """Whether the object that opens at [opened], or a class of [meant] that it is made of, has another definition of the name."""
        if self._declared_in(file, opened, [(node.path, node.line) for node in self.rivals]):
            return True
        rivals = self._rivals_of_classes()
        classes = [up for each in meant for up in (each, *(up for up, _ in self.family.above(each)[0]))]
        return any(self.family.reaches(up, node.line, file) and not self.family.is_of_an_object(node) for up in classes for node in rivals.get((up.path, up.label), ()))

    def _declared_in(self, file, opened, places):
        """Whether one of the definitions at [places], (path, line), stands right in the object that opens at [opened]."""
        return any(path == file.path and file.object_of(line, self.name) == opened for path, line in places)

    def _of_a_mixin(self, around):
        """The verdict on a use through self in the class [around] that has no such method itself: it is that of the classes
        below, each of which may have another one."""
        others = {(node.path, node.scope) for node in self.rivals}
        below = [{(each.path, each.label), *((up.path, up.label) for up, _ in self.family.above(each)[0])} for each in self.family.below_of(around)]
        mine = [keys for keys in below if any(self.family.rows.get((node.path, node.line)) and (node.path, node.scope) in keys for node in self.family.nodes)]
        other = [keys for keys in below if keys & others]
        if mine and other:
            return UNSURE, f"{around.name} has no {self.name}: classes below it have this one and another"
        return (LIKELY, "") if mine else (OTHER, "")

    def _as_a_value(self, file, around):
        """Whether the Kotlin class [around] has a property of the name that is a function: ``capture(1)`` may call that."""
        if around is None or file.lang != "kotlin":
            return False
        value = re.compile(rf"\b(?:val|var)\s+`?{re.escape(self.name)}`?\s*(?::[^=]*->|(?::[^=]*)?=\s*(?:\{{|[\w.]*::))")
        return any(map(value.search, file.lines[around.line - 1 : around.end]))

    def _has_it(self, node):
        """Whether the class [node] is one that has the renamed method: its own, or one above or below that."""
        if (node.path, node.label) == (self.target.path, self.target.scope) and not self.family.unnamed:
            return True
        return (node.path, node.label) in self.family.types and (self.kin != "jvm" or self.family.has_from_above(node))

    def _claimed(self, file, site):
        """The verdict on a name used alone in a file read by tree, by what the scopes around it have of the name."""
        nearest = self._nearest_in_time(file, site)
        if nearest is None:  # the line patterns decide
            return None
        claims, further, called = nearest
        if claims is None:
            return (UNSURE, "a receiver whose type is not known is around it") if self.rivals else None
        ours = self._are_ours(claims)
        if called is None and not ours and self._is_among(further):
            return UNSURE, f"a value called {self.name} is nearer, which may be one that is called"
        if not claims:  # nothing around it has the name: what the file imports may
            how = self._imports_it(file) if self.target.scope else ""
            return None if not how else (UNSURE, _BROUGHT) if how == "perhaps" else (EXACT, "")
        if not self._takes_what_is_given(file, site, claims) and self._is_further_on(file, site, ours):
            return UNSURE, "the nearest one of the name does not take as much as it is given there"
        return (EXACT, "") if ours else (OTHER, "")

    def _nearest_in_time(self, file, site):
        """What _nearest_claims says; None once the time for such looking up is spent."""
        return self.graph._on_chain_time(lambda: self._nearest_claims(file, site))  # skipcq: PYL-W0212

    def _nearest_claims(self, file, site):
        """(the definitions of the first thing around the use [site] that has the name, as the graph's _claims gives them, without those values
        that a call cannot mean; the rest of them where it is a value of which that is not seen; whether it is seen, None where not)."""
        found = self.graph._claims(file.path, file.reading, site["use"][1], self.name)  # skipcq: PYL-W0212
        for claims in found:
            if claims is None or site["kind"] != "call":
                return claims, (), True
            called = self._can_be_called(claims)
            if called is not False:
                return claims, () if called else list(found), called
        return (), (), True

    def _can_be_called(self, claims):
        """Whether one of the functions and values of Kotlin that the [claims] are of can be called, ``val save: (Int) -> Int``; None where none is
        seen to be one that can and one may."""
        said = set()
        for path, start, held in claims:
            if held[2] not in ("property", "variable"):
                return True
            source = self.graph._reading(path, self.graph._file_read(path)[0], None)[1]  # skipcq: PYL-W0212
            text = source[start : held[3]].decode("utf-8", "replace")
            said.add(_is_called_value(text, self.name))
        return True if True in said else None if None in said else False

    def _is_among(self, further):
        """Whether what is renamed may be one of those [further] out: any where it is a function at the top."""
        return not self.target.scope or any(each is None or self._are_ours(each) for each in further)

    def _are_ours(self, claims):
        return any((path, held[1]) in self.family.rows for path, _, held in claims)

    def _is_further_on(self, file, site, ours):
        """Whether something besides the nearest has the name where the use [site] stands: what is renamed where that is not [ours], another where it is."""
        if any(not node.scope for node in self.rivals) if ours else not self.target.scope:
            return True
        found = self.graph._on_chain_time(lambda: list(self.graph._claims(file.path, file.reading, site["use"][1], self.name)))  # skipcq: PYL-W0212
        if found is None or any(claims is None or self._are_ours(claims) != ours for claims in found[1:]):
            return True
        return ours and any(self._is_in_a_companion(node, file, self._around(file, site)) for node in self.rivals)

    def _takes_what_is_given(self, file, site, claims):
        """Whether one of the functions of Kotlin that the [claims] are of takes as many values as the call [site] gives; True for no call."""
        given = _count_of_values(file, file.offset(site["line"], site["at"]))
        kinds = {held[2] for _, _, held in claims}
        return given is None or not kinds <= {"function", "method"} or any(self._has_room_for(given, path, held[1]) for path, _, held in claims)

    def _class_around(self, file, caller):
        """The innermost class around the definition [caller], as a node; None where there is none."""
        return next(self._classes_around(file, caller), None)

    def _classes_around(self, file, caller):
        """Every class around the definition [caller], as a node, from the inside out."""
        parts = [] if caller.kind == "file" else caller.label.split(".")
        for size in range(len(parts), 0, -1):
            label = ".".join(parts[:size])
            called = [each for each in file.model["syms"] if each["k"] in self.graph.CLASS_KINDS and self.graph._label(each) == label]  # skipcq: PYL-W0212
            if called:  # two functions may each have a class of one name
                around = [each for each in called if each["s"] <= caller.line <= (each["e"] or each["s"])]
                yield self.graph.Node(file.path, (around or called)[0], file.lang)

    def _has_it_in_a_companion(self, file, name):
        """Whether what is renamed is of a companion object with a name, and the type [name] is the class around that."""
        around, dot, _ = self.target.scope.rpartition(".")
        if not dot or around.rpartition(".")[2] != name or not self.family.is_in_a_companion(self.target):
            return False
        meant = self.family.meant(name, file.path)
        return bool(meant) and all(sure == EXACT and (each.path, each.label) == (self.target.path, around) for each, sure in meant)

    def _on_a_type(self, file, site):
        """OTHER for a call on a type named before the dot, one of the project or one the file imports, that is none of
        those that have the renamed method: ``URLDecoder.decode(...)``."""
        found = re.search(r"(?<![\w$)\]>.])(?:[a-z]\w*\.)*([A-Z]\w*)\s*(?:\.|::)\s*$", site["text"][: site["at"]]) if self.kin == "jvm" else None
        if found is None:
            return None
        name = found.group(1)
        if self._has_it_in_a_companion(file, name):
            return EXACT, ""
        near = {node.name for node in self.family.types.values()} | self.graph._owners(self.target)  # skipcq: PYL-W0212
        if self.family.static and name in near and not any(node.scope.split(".")[-1] == name for node in self.rivals):
            return EXACT, ""
        if name in near or not self._is_a_type(file, name) or "typealias" in self._project_kinds(name):
            return None
        return None if any(self.graph._is_subtype(name, each, file.model, self.target) for each in near) else (OTHER, "")  # skipcq: PYL-W0212

    def _is_a_type(self, file, name):
        """Whether [name] is one in the file: it imports it, the project has it, or it is written like one of Java and no value is."""
        imported = any(not wildcard and not alias and fq.rsplit(".", 1)[-1] == name for fq, alias, wildcard in file.model.get("imp", []))
        written = file.lang == "java" and name not in file.model["vars"] and not re.fullmatch(r"[A-Z][A-Z\d_$]+", name)
        return imported or written or bool(self._project_kinds(name))

    def _extended(self, file, caller):
        """LIKELY for a call on anything of an extension that a class has for itself, ``private fun String.short()``, inside
        that class: nothing but a member of what it is called on, by the same name, would come before it."""
        rivals = [node for node in self.rivals if self._can_name(file.path, node)] if self.extension else ()
        around = self._class_around(file, caller) if self.extension and not rivals else None
        return (LIKELY, "") if around is not None and self._has_it(around) else None

    def _project_kinds(self, name):
        """What the types called [name] are, of those in the files the call read."""
        return {s["k"] for m in list(self.graph._target_models().values()) for s in m.get("syms", ()) if s["n"] == name and s["k"] in self.graph.CLASS_KINDS}  # skipcq: PYL-W0212

    def _typed_elsewhere(self, site):
        """OTHER for a receiver declared as a class that has nothing to do with those of the family; None where it may."""
        declared = self.graph._receiver_type(site["reading"], site["use"])  # skipcq: PYL-W0212
        if declared is None or self.family.outside or any(declared == name for name, _, _ in site["reading"]["own"]):
            return None
        near = {node.name for node in self.family.types.values()} | self.graph._owners(self.target)  # skipcq: PYL-W0212
        kinds = self._project_kinds(declared)
        if declared in near or "typealias" in kinds or not kinds:
            return None
        return None if any(self.graph._is_subtype(declared, name, site["model"], self.target) for name in near) else (OTHER, "")  # skipcq: PYL-W0212

    def _unplaced(self, file, site):
        """The verdict on a use the graph ties to none of the definitions renamed: that it is another's, unless it comes
        from a module of the project that is not seen to have the name."""
        if self.kin not in ("python", "js") or self.target.scope:
            return OTHER, ""
        names = file.model.get("py" if self.kin == "python" else "js", {})
        first, *rest = (site["qualified"] or site["receiver"] or self.name).rstrip(".").split(".")
        entry = names.get(first if self.kin == "python" else site["receiver"] or self.name)
        if entry is None:
            return OTHER, ""
        if site["receiver"]:
            said = self._of_a_module([entry[0], ".".join(filter(None, [entry[1], *rest]))] if self.kin == "python" else entry, file.path)
            return said or self._as_a_module(file, set())
        verdict = self._from(entry[0], file.path)
        return verdict if verdict[0] == UNSURE else (OTHER, "")

    def _of_a_module(self, entry, path):
        """The verdict on the name after what the file [path] imports as [entry], (the module, what it is there), where that is a
        module itself or something from elsewhere; None where it is a value of a module of the project."""
        module, name = entry
        if self.kin == "python":
            whole = module + ("" if module.endswith(".") or not name else ".") + name
            if not name or self._is_ours(whole, path):
                return self._from(whole, path)
            before, _, name = whole.rpartition(".")
            module = before or "."
        elif name in ("*", "default"):
            return self._from(module, path)
        if not self._is_ours(module, path):
            return OTHER, ""
        handed = self._modules_by_name().get(name, ())
        if any(self._is_module(module, path, where) for where in handed):
            return EXACT, ""
        return (UNSURE, f"'{name}' may be the module that {_label(min(handed))} hands on") if handed else None

    def _names_for_others(self, path, is_home):
        """The names that the file [path] gives a module that [is_home] for whoever imports them from it."""
        if self.kin != "python":
            return _js_names_for_others(S._read_text(path) or "", is_home)  # skipcq: PYL-W0212
        modules = _modules_in(self.graph, path)
        return {name for name, module in modules.brought.items() if is_home(module)} if modules else set()

    def _modules_by_name(self):
        """{name: the files that give a module with the renamed name to others as a name of their own}: ``export * as core from
        "./core"``, ``from . import core as api``."""
        if self._handed_names is None:
            self._handed_names = {}
            for home in list(self.homes):
                for path in self._naming(home.path):
                    if self.kin == "python" and not any(_PY_MAY_IMPORT.search(text) for _, text, _ in self._naming(home.path)[path]):
                        continue
                    for name in self._names_for_others(path, functools.partial(self._is_module, path=path, home=home.path)):
                        self._handed_names.setdefault(name, set()).add(path)
        return self._handed_names

    def _own_value(self, file, caller):
        """Whether the function around a use, in a file no tree read, declares a parameter or a local of the name."""
        if file.python is not None or self.target.is_class:
            return False
        return self._declares(file, caller, self.name)

    def _declares(self, file, caller, name):
        """Whether the text of the function [caller] in [file] declares a parameter or a local [name]."""
        if caller.kind == "file" or caller.is_class:
            return False
        name = re.escape(name)
        lines = ["" if (file.path, number) in self.family.rows else file.lines[number - 1] for number in range(caller.line, min(caller.end, len(file.lines)) + 1)]
        head, body = "\n".join(lines[:6]).split("{")[0], "\n".join(lines)
        if re.search(rf"[(,]\s*(?:[\w$<>\[\].?]+\s+)?{name}\s*[,):=?]", head) or re.search(rf"\b(?:val|var|let|const)\s+{name}\b|\b{name}\s*:=", body):
            return True
        if file.family == "go":
            return re.search(rf"[(,]\s*{name}\s+[*\[\w]", head) is not None or re.search(rf"\b{name}\s*,[^=\n]*:=", body) is not None
        # Taken out of an object: ``const { name } = it``, ``({ name }) =>``.
        apart = rf"\{{(?:[^{{}}]*[\s,:])?{name}\s*(?:[,=][^{{}}]*)?\}}\s*(?:=(?![=>])|(?::[^(){{}}]*)?(?:,[^(){{}}]*)?\)\s*(?::[^={{}};]*)?(?:=>|\{{))"
        return file.family == "js" and re.search(apart, body) is not None

    # -- the new name

    def _taken(self, file):
        """Whether the file already has the new name at its top: imported, or defined there."""
        model = file.model
        if any(self.new in model.get(key, {}) for key in ("py", "js")):
            return True
        if self.kin == "jvm" and any(not wildcard and (alias or fq.rsplit(".", 1)[-1]) == self.new for fq, alias, wildcard in model.get("imp", [])):
            return True
        return file.uses(self.new) or any(s["n"] == self.new and not s["sc"] for s in model["syms"])

    def _hidden(self, file, number, column, role):
        """Whether the new name, written alone at a place, would mean something else: a local, or a name of the file."""
        if role is not None and role[1]:
            return True
        if file.reading is not None:
            at = self.graph._line_start(file.reading, file.source, number) + len(file.line(number)[:column].encode())  # skipcq: PYL-W0212
            if any(local[0] == self.new and local[2] <= at <= local[3] for local in file.reading["loc"]):
                return True
        return self._taken(file)

    def nearest(self, places):
        """[places] with those first whose file names one of the classes that have the renamed method: a use in any other
        is less likely one of it."""
        names = {node.name for node in self.family.types.values()}
        named = {path: any(re.search(rf"\b{re.escape(name)}\b", S._read_text(path) or "") for name in names) for path in {place.path for place in places}}  # skipcq: PYL-W0212
        return sorted(places, key=lambda place: not named[place.path])

    def refuse_handed(self):
        """Raises where a call through super shows that the method overrides one of a class outside the project."""
        if self.handed is None:
            return
        path, line, label = self.handed
        outside = ", ".join(sorted(self.family.outside)[:6]) or "a class it stands on"
        raise S.ToolError(
            f"{self.target.label} overrides a method of a class outside the project ({outside}): {label} calls that one through super at "
            f"{_label(path)}:{line}. Renamed, it would override nothing"
        )

    def refuse_hidden(self, places):
        """Raises where Go would no longer let one of [places] see what is renamed: a name of a package that starts with a
        small letter is only for that package."""
        if self.target.lang != "go" or not self.name[:1].isupper() or self.new[:1].isupper():
            return
        models = _models(self.graph, sorted({self.target.path, *(place.path for place in places)}))
        packages = {path: (os.path.dirname(path), model.get("pkg", "")) for path, model in models.items()}
        for place in sorted(places, key=lambda each: (each.path, each.number)):
            if packages.get(place.path) != packages.get(self.target.path):
                raise S.ToolError(
                    f"{_label(place.path)}:{place.number} uses {self.name} from another package: named {self.new}, with a small letter "
                    "first, only its own package could use it"
                )

    def refuse_taken(self):
        """Raises where a scope the renamed definitions stand in already has the new name."""
        scopes = {(self.target.path, self.target.scope): None, **{key: None for key in self.family.types}}
        for path, scope in sorted(scopes, key=lambda key: (key != (self.target.path, self.target.scope), key)):
            model = self.graph._target_models().get(path) or _models(self.graph, [path]).get(path, {})  # skipcq: PYL-W0212
            for symbol in model.get("syms", []):
                if symbol["n"] == self.new and symbol["sc"] == scope:
                    where = "in the same scope" if (path, scope) == (self.target.path, self.target.scope) else f"in {scope}, a class that has {self.name} too"
                    raise S.ToolError(f"{_label(path)}:{symbol['s']} already defines {self.new} {where}")
        if not self.target.scope and (self.kin == "jvm" or self.target.lang == "go"):
            self._refuse_in_package()

    def _refuse_in_package(self):
        found = self.graph.definitions_in(self.graph.grep_names(self.root, [self.new]), [self.new])[self.new]
        for path, symbol in found:
            if symbol["sc"] or self.graph._family(self.graph._language(path)) != self.kin or (symbol["k"] in self.graph.CLASS_KINDS) != self.target.is_class:  # skipcq: PYL-W0212
                continue
            if self.target.lang == "go":
                same = os.path.dirname(path) == os.path.dirname(self.target.path) and symbol["k"] == self.target.kind != "method"
            else:
                same = _models(self.graph, [path]).get(path, {}).get("pkg", "") == self._package(self.target)
            if same:
                raise S.ToolError(f"{_label(path)}:{symbol['s']} already defines {self.new} in the same package")

    def _at(self, node):
        return f"{_label(node.path)}:{node.line}"


# ----------------------------------------------------------------------------- the tool


def _label(path):
    return S._show(path).replace(os.sep, "/")  # skipcq: PYL-W0212


def _modifiers(target):
    """What stands before the name where [target] is declared, the annotations on the lines above it included."""
    lines = (S._read_text(target.path) or "").split("\n")  # skipcq: PYL-W0212
    line = lines[target.line - 1]
    before, above = line[: line.find(target.name)], target.line - 2
    while above >= 0 and lines[above].strip().startswith("@"):
        before += " " + lines[above].strip()
        above -= 1
    return before


def _refuse_override(rename):
    """Raises where the renamed method says that it overrides one, and that is not one that is renamed with it."""
    target = rename.target
    if target.lang == "kotlin" and not target.member:
        raise S.ToolError(
            f"{target.label} ({_label(target.path)}:{target.line}) overrides a method of what the object without a name around it stands on. "
            "Rename that method, which takes this one along, where a class of the project declares it; where none does, it has to keep its name"
        )
    if target.member and rename.kin in TYPED and not rename.family.overrides:
        stands = ", ".join(sorted(rename.family.outside)) or "a class outside the project"
        raise S.ToolError(
            f"{target.label} ({_label(target.path)}:{target.line}) overrides a method that no class of the project declares ({stands}): "
            "renamed, it would override nothing"
        )


def _refuse_name(graph, rename):
    """Raises where the name cannot be renamed, or the new one cannot be one, whatever its uses are."""
    target, new = rename.target, rename.new
    if (target.lang == "python" and keyword.iskeyword(new)) or new in _RESERVED.get(graph._family(target.lang), ()):  # skipcq: PYL-W0212
        raise S.ToolError(f"{new} is a reserved word of {target.lang}")
    if target.lang == "python" and re.fullmatch(r"__\w+__", target.name):
        raise S.ToolError(f"Python itself calls {target.name}; it cannot have another name")
    before = _modifiers(target)
    if target.lang == "kotlin" and _KOTLIN_OPERATORS.search(before):
        raise S.ToolError(f"{target.name} is an operator: Kotlin calls it by a sign or a form of the language, not only by its name")
    if _OVERRIDE.search(before):
        _refuse_override(rename)


def _also(args):
    """The places [args] asks to rename besides, as {(path's end, line)}."""
    given = args.get("also") or []
    if isinstance(given, str):
        try:
            given = json.loads(given)
        except ValueError:
            given = [part for part in re.split(r"[\s,]+", given) if part]
    found = []
    for each in given if isinstance(given, list) else [given]:
        path, _, line = str(each).rpartition(":")
        if not path or not line.isdigit():
            raise S.ToolError(f"also takes places as path:line, not {each!r}")
        found.append((path.replace(os.sep, "/"), int(line)))
    return found


def _chosen(places, wanted):
    """The places of [places] on the lines [wanted] names; raises for a line that has none."""
    found = set()
    for path, number in wanted:
        here = [place for place in places if place.number == number and _named(place.path, path)]
        if not here:
            raise S.ToolError(f"also: the name is not at {path}:{number}")
        found.update(here)
    return found


def _named(path, given):
    label = _label(path)
    given = given.removeprefix("./")
    return label == given or str(path) == given or label.endswith("/" + given)


def _rows(places, limit=MAX_LISTED):
    """A row for each line of [places], with why it is not settled; two on one line are one row."""
    lines = {}
    for place in places:
        lines.setdefault((place.path, place.number), []).append(place)
    rows = []
    for (path, number), here in list(lines.items())[:limit]:
        times = f" ({len(here)} use(s))" if len(here) > 1 else ""
        why = "; ".join(dict.fromkeys(place.why for place in here if place.why))
        rows.append(f"  {_label(path)}:{number}{times}: {S._shorten(here[0].text.strip(), 140)}" + (f"  — {why}" if why else ""))  # skipcq: PYL-W0212
    if len(lines) > limit:
        rows.append(f"  … and {len(lines) - limit} more")
    return rows


def _where(places, limit=6):
    """The lines of [places] by file, of the first [limit] files: ``app.py:3, 9; core.py:1``."""
    lines = {}
    for place in places:
        lines.setdefault(place.path, {})[place.number] = None
    shown = [f"{_label(path)}:{', '.join(map(str, list(numbers)[:MAX_LINES]))}{', …' if len(numbers) > MAX_LINES else ''}" for path, numbers in list(lines.items())[:limit]]
    return "; ".join(shown) + (f"; … and {len(lines) - limit} more file(s)" if len(lines) > limit else "")


def _changes(edit, picked, name, new, keyed):
    """The changes that write [new] at the places [picked]: where [keyed] says that the name there is an object's key and a value
    at once, only for the "value" or only for the "key", and where what is imported keeps its name, "as" that."""
    by_path = {}
    for place in picked:
        by_path.setdefault(place.path, []).append(place)
    changes = []
    for path, places in sorted(by_path.items()):
        before, stamp = edit._load(path)  # skipcq: PYL-W0212
        # At "\n" only: splitlines() would also cut at a "\r", a form feed or U+2028 inside a line, and the
        # line numbers of the search would no longer line up.
        lines = edit._split_keep(before or "")  # skipcq: PYL-W0212
        marked = (before or "").startswith(S.BYTE_ORDER_MARK)  # which the reader leaves out
        for place in sorted(places, key=lambda each: (each.number, -each.column)):
            line = lines[place.number - 1] if place.number <= len(lines) else ""
            at = place.column + (marked and place.number == 1)
            if line[at : at + len(name)] != name:
                raise S.ToolError(f"{_label(path)}:{place.number} changed while it was read; nothing was written. Call the tool again.")
            written = {"value": f"{name}: {new}", "key": f"{new}: {name}", "as": f"{new} as {name}"}.get(keyed.get((place.path, place.number, place.column)), new)
            lines[place.number - 1] = line[:at] + written + line[at + len(name) :]
        change = edit.Change(Path(path), before, stamp)
        change.after = "\n".join(lines)
        changes.append(change)
    return changes


def _non_source_mentions(root, name):
    rg = S._rg()  # skipcq: PYL-W0212
    if not rg:
        return _non_source_mentions_slow(root, name)
    cmd = [rg, *S.FIRST_MATCH, "-w", "-F", "--no-messages", "--max-filesize", "1M"]
    for ext in sorted(S.SOURCE_EXTENSIONS):
        cmd += ["-g", f"!*{ext}"]
    return sorted(S._rg_names([*cmd, "-e", name, "--", str(root)], root) or [])  # skipcq: PYL-W0212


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


def _asked(args, graph):
    """(root, target, hits, new name, lowest confidence) of a call, each checked by itself."""
    new_name = str(args.get("new_name") or "").strip()
    if not _IDENTIFIER.fullmatch(new_name):
        raise S.ToolError("new_name must be a plain identifier, like renderReport")
    level_name = str(args.get("confidence") or "likely").strip().lower()
    if level_name not in graph.LEVELS:
        raise S.ToolError("confidence must be exact, likely or possible")
    root = graph._project_root(args)  # skipcq: PYL-W0212
    targets, hits = graph.resolve_targets(root, args.get("symbol"), args.get("file"), args.get("line"), bare=True)
    target = targets[0]
    if target.kind == "file" or target.name in ("__init__", "constructor", "init"):
        raise S.ToolError("rename the class instead of its constructor")
    if new_name == target.name:
        raise S.ToolError("new_name is the current name")
    return root, target, hits, new_name, level_name


def _undecided(left, level_name, dry_run):
    """The rows of the uses [left] that nothing settles, and what the caller can do about them."""
    rows = [f"{len(left)} use(s) not settled as {level_name}, not renamed:", *_rows(left)]
    how = 'also: ["path:line", …] renames those that are uses, confidence: possible all of them, leave_unsure: true leaves them as they are'
    rows.append(f"dry_run: false is refused while these are open: {how}." if dry_run else f"Decide on each: {how}.")
    return rows


def _mentioned_in(rename):
    """[the row that names the files besides source code that mention the name], where there are any."""
    files = _non_source_mentions(rename.root, rename.name)
    shown = ", ".join(_label(Path(rename.root, path)) for path in files[:8])
    return [f"Non-source files that mention {rename.name}, not changed: {shown}{', …' if len(files) > 8 else ''}."] if files else []


def _header(target, new_name, picked):
    """The first row of a reply: what is renamed, and how sure each of the places [picked] is."""
    counts = {level: sum(place.level == level for place in picked) for level in (EXACT, LIKELY)}
    rest = len(picked) - sum(counts.values())
    return (
        f"Rename {target.kind} {target.label} ({_label(target.path)}:{target.line}) to {new_name}: {len(picked)} occurrence(s) in "
        f"{len({place.path for place in picked})} file(s) ({counts[EXACT]} exact, {counts[LIKELY]} likely" + (f", {rest} possible" if rest else "") + ")."
    )


def _given(text):
    """What stands between the brackets that [text] starts with, cut at its commas."""
    given = S.BASES.parts(text[1 : S.BASES.closing(text, "()")], "()<>[]{}")
    return [each for each in given if each]


def _overloads(rename):
    """[the row that says which others of its class are renamed because they share its name], where there are any."""
    target = rename.target
    lines = sorted(node.line for node in rename.family.nodes if (node.path, node.scope) == (target.path, target.scope) and node.line != target.line)
    return [f"Every {target.name} of {target.scope} is renamed, those of line {', '.join(map(str, lines))} too."] if lines and target.scope else []


def _remarks(rename, places, picked):
    """What a reply says of the places that are not renamed and need no decision, and of what no place shows."""
    target, name = rename.target, rename.name
    rows = _overloads(rename)
    mentions = [place for place in places if place.level is MENTION and place not in picked]
    if mentions:
        rows.append(f"{len(mentions)} mention(s) in comments or strings left alone ({_where(mentions)}).")
    others = [place for place in places if place.level == OTHER and place not in picked]
    if others:
        rows.append(f"{len(others)} place(s) where {name} is something else left alone ({_where(others, MAX_ELSEWHERE)}).")
    if rename.family.outside and target.member:
        outside = ", ".join(sorted(rename.family.outside)[:6])
        rows.append(f"The classes that have {name} stand on types outside the project ({outside}): if one of those declares {name}, do not rename it.")
    rows += [*rename.family.notes, *_mentioned_in(rename)]
    if target.is_class and Path(target.path).stem == name:
        rows.append(f"The file {_label(target.path)} is named after the class; rename the file yourself if the language needs it (Java does).")
    return rows


def tool_rename_symbol(args):
    graph = _module("andcode_files_graph", "the call graph tools (andcode-files-graph.py)")
    edit = _module("andcode_files_edit", "the editing tools (andcode-files-edit.py)")
    root, target, hits, new_name, level_name = _asked(args, graph)
    dry_run, leave = edit._bool(args, "dry_run", True), edit._bool(args, "leave_unsure", False)  # skipcq: PYL-W0212
    rename = _Rename(graph, root, target, hits, new_name)
    _refuse_name(graph, rename)
    rename.refuse_taken()

    places = rename.places()
    rename.refuse_handed()
    picked = {place for place in places if (place.level or 0) >= graph.LEVELS[level_name]} | _chosen(places, _also(args))
    rename.refuse_hidden(picked)
    left = rename.nearest([place for place in places if place.level and place not in picked])
    header = _header(target, new_name, picked)
    undecided = _undecided(left, level_name, dry_run) if left and not leave else []
    if undecided and not dry_run:
        raise S.ToolError("\n".join(["Nothing was written. " + header, *undecided]))
    changes = _changes(edit, picked, target.name, new_name, rename.keyed)
    if not dry_run:
        edit._commit(changes)  # skipcq: PYL-W0212
    if left and leave:
        undecided = [f"{len(left)} use(s) not settled, left as they are:", *_rows(left)]
    return edit._report(header, changes, dry_run, args, [*undecided, *_remarks(rename, places, picked)])  # skipcq: PYL-W0212


# ----------------------------------------------------------------------------- registration


def _tools():
    return [
        {
            "name": "files_rename_symbol",
            "description": (
                "Use instead of search and edit to rename a class, function or method: changes its definition, its class's other methods "
                "of the name, those it overrides or that override it, imports and the uses the call graph ties to it. Uses it cannot settle are listed with the reason, "
                "and nothing is written until you decide on them; comments, strings and non-source files are listed, not changed. "
                "Previews a diff by default; dry_run: false writes."
            ),
            "inputSchema": {
                "type": "object",
                "properties": {
                    "symbol": {"type": "string", "description": "'render', 'Report.render' or 'tools.report.render'."},
                    "new_name": {"type": "string", "description": "The new name, a plain identifier like renderReport."},
                    "file": {"type": "string", "description": "File that defines the symbol, when the name has several definitions."},
                    "line": {"type": "integer", "description": "A line inside the wanted definition."},
                    "path": S.PATH_PROP,
                    "confidence": {
                        "type": "string",
                        "enum": ["exact", "likely", "possible"],
                        "description": "Lowest confidence to rename (as in files_impact). Default likely.",
                    },
                    "also": {
                        "type": "array",
                        "items": {"type": "string"},
                        "description": "Places to rename besides, as path:line: listed uses you checked, or a comment or string.",
                    },
                    "leave_unsure": {"type": "boolean", "description": "Write though uses are left that are not settled; they stay as they are."},
                    "dry_run": {"type": "boolean", "description": "Default true: return the diff without writing. Pass false to write."},
                    "max_chars": {"type": "integer", "description": "Diff budget in characters. Default 12000."},
                },
                "required": ["symbol", "new_name"],
            },
            "annotations": {"title": "Rename symbol", **WRITES},
        },
    ]


def register(namespace):
    """Called by the files server with its globals(); returns (tool definitions, handlers)."""
    global S  # skipcq: PYL-W0603 - as every tool module of the server takes it
    S = _Server(namespace)
    return _tools(), {"files_rename_symbol": tool_rename_symbol}
