"""Syntax trees for the and-code-files MCP server (the tree-sitter package and a grammar).

Loaded by ``andcode-files-mcp.py`` from the same folder, like the language-server client. It adds
no tools. Where the guest's Python can import the ``tree-sitter`` package and the grammar package
of a language (``tree_sitter_kotlin``, ``tree_sitter_java``), that language's definitions come from a real
parse rather than from the line patterns, and every tool that lists, finds or reads a definition
gets what the parse says:

- what a line pattern cannot see: a test function named in backticks, a ``companion object`` and
  the members declared in it, a property of a class or a value at the top of a file, a function
  declared inside another one;
- where each definition ends, from the parse, not from braces counted in lines of text;
- the nesting as the source has it, not as its indentation suggests. A member of a companion
  object is scoped under the object and marked with its name, for the tools to find it by
  ``Outer.member`` as well, the way Kotlin reaches it.

The call graph tools (andcode-files-graph.py) also ask a file's reading: every use of a name, with
what stands before the dot and the definition it sits in; the parameters and the values declared in
a function, with the bytes they live in; what each definition declares (its parameters, its return
type, the type of a property, the receiver of an extension, supertypes). ``details`` gives it,
``unpacked`` turns it into tuples.

Kept small for a phone:

- Nothing is indexed ahead of time. A file is parsed when a tool first asks for it (about 4 ms for
  10 KB on a phone, with the packages AndCode installs) and what the parse said is kept for the
  server's life, keyed by the file's content, so an edit is seen at once.
- A file the grammar cannot read in whole keeps every definition the line patterns find in
  it; one the parse fails on, or whose line breaks the server and the parse count differently,
  is left to the patterns altogether.
- The reading is taken the first time a tool asks for it, by a parse of the file, and kept for the
  server's life like the definitions: a tool that only lists definitions never pays for it, and one
  call reads as many as its tree budget allows.
- ``ANDCODE_SYNTAX=off`` turns it off.

AndCode installs both packages at setup into ``/usr/local/lib/andcode/syntax``, built by its own
CI for the guest; where the Python has no ``tree_sitter`` of its own, they are read from there
(``ANDCODE_SYNTAX_HOME`` names another folder). Without either package, on a guest set up before
they joined the install or where their download was skipped, nothing changes: the server answers
as it did before, by line patterns.
"""

import collections
import hashlib
import importlib
import marshal
import os
import re
import sys
import threading
import time

SYNTAX_ENV = "ANDCODE_SYNTAX"
CACHE_ENTRIES = 2000  # files whose definitions are kept in memory, the least recently asked for first to go

# The grammar package of each language read by tree, under the name SOURCE_EXTENSIONS gives the language.
GRAMMARS = {"kotlin": "tree_sitter_kotlin"}
SECOND: set = set()  # the grammars that are one more way to read a language
LANGUAGE_OF: dict = {}  # what gives the grammar in a package that has more than one

# One pattern per kind of declaration. ``@decl`` are the definitions; ``@block`` are the places whose own
# declarations are locals (an init block, a secondary constructor); ``@anonymous`` is an object literal,
# whose members are methods of the function around it; ``@loose`` is an annotated expression at the top of
# a file, where only declarations may stand; ``@error`` an error node.
_QUERIES = {
    "kotlin": """
(class_declaration) @decl
(object_declaration) @decl
(companion_object) @decl
(function_declaration) @decl
(type_alias) @decl
(property_declaration) @decl
(class_parameter) @decl
(anonymous_initializer) @block
(secondary_constructor) @block
(object_literal) @anonymous
(source_file (annotated_expression) @loose)
(ERROR) @error
""",
}

# Every identifier of a file: each is a declaration's name, a local's, or a use, as its parent says; each function
# written as a value, whose own receiver may be what a name in it means; and each enum entry with a body.
IDENTIFIERS = {"kotlin": "(identifier) @id (lambda_literal) @lambda (anonymous_function) @function (enum_entry) @entry"
               " (getter) @accessor (setter) @accessor"}

BUNDLE_ENV = "ANDCODE_SYNTAX_HOME"
BUNDLE = "/usr/local/lib/andcode/syntax"  # where AndCode unpacks the packages it builds for the guest

_LOCK = threading.Lock()  # one grammar load at a time, and the cache
_LOADED: dict = {}  # language -> (tree_sitter, Language, Query, Query), or False once found missing or unusable
_CACHE: dict = collections.OrderedDict()  # (language, digest of the file) -> the definitions the parse gave
_READ: dict = collections.OrderedDict()  # (language, digest of the file) -> the reading, or False where the parse failed


def _off():
    return os.environ.get(SYNTAX_ENV, "").strip().lower() in ("off", "0", "false", "none")


def _from_bundle():
    """Puts the packages AndCode installed for this CPython on the path, where Python has no tree_sitter
    of its own: the binding sits under the tag it was built for, the grammar beside it."""
    try:
        importlib.import_module("tree_sitter")
    except ImportError:
        home = os.environ.get(BUNDLE_ENV) or BUNDLE
        for folder in (os.path.join(home, f"cp{sys.version_info[0]}{sys.version_info[1]}"), home):
            if os.path.isdir(folder) and folder not in sys.path:
                sys.path.insert(0, folder)


def _load(language):
    """(tree_sitter, Language, Query of the declarations, Query of the identifiers) for [language], or None where
    the package or its grammar is missing."""
    with _LOCK:
        if language not in _LOADED:
            loaded = False
            try:
                if not _off():
                    _from_bundle()
                    core = importlib.import_module("tree_sitter")
                    grammar = importlib.import_module(GRAMMARS[language])
                    parsed = core.Language(getattr(grammar, LANGUAGE_OF.get(language, "language"))())
                    loaded = (core, parsed, core.Query(parsed, _QUERIES[language]), core.Query(parsed, IDENTIFIERS[language]))
            except Exception:  # noqa: BLE001 - ImportError, or a grammar the installed tree-sitter cannot load
                loaded = False
            _LOADED[language] = loaded
        return _LOADED[language] or None


def languages():
    """The languages whose files this server reads by tree, sorted. A second grammar of one of them is loaded by the first file that needs it."""
    return tuple(sorted(language for language in GRAMMARS if language not in SECOND and _load(language)))


def definitions(language, text, fallback=None):
    """
    The definitions of [text], written in [language], as the server's symbol dicts, or None for a language
    read without a tree. Where the grammar misread part of the file, [fallback] (a function giving the
    line patterns' symbols of the same text) adds what it finds and the parse lacks; where the parse
    itself fails, [fallback] alone answers. Each call gets lists of its own. A member of a companion object carries the object's
    name as "companion": Kotlin reaches it as Outer.member, whatever the object is called.
    """
    loaded = _load(language)
    if loaded is None:
        return None
    source = text.encode("utf-8", "replace")
    key = (language, hashlib.blake2b(source, digest_size=16).digest())
    with _LOCK:
        held = _CACHE.get(key)
        if held is not None:
            _CACHE.move_to_end(key)
    if held is None:
        try:
            held = _READERS[language](loaded, source, fallback)
        except Exception:  # noqa: BLE001 - a parse that fails answers by line pattern, as a file without a tree does
            return _own(fallback)
        with _LOCK:
            _CACHE[key] = held
            _CACHE.move_to_end(key)
            while len(_CACHE) > CACHE_ENTRIES:
                _CACHE.popitem(last=False)
    return [dict(symbol) for symbol in held]


def details(language, text, until=None):
    """
    What a parse says about [text], written in [language], beyond its definitions: taken the first time a tool asks
    for it and kept for the server's life, like the definitions; None where the language has no tree,
    the parse fails, or [until] (time.monotonic()) has passed,
    where a call's tree budget gives one. To be read, never changed: all but "def" are packed rows, a line each and a
    tab between the fields; "def" is what each definition declares, keyed by the first byte of its
    declaration. unpacked turns it into tuples.
    """
    loaded = _load(language)
    if loaded is None:
        return None
    source = text.encode("utf-8", "replace")
    key = (language, hashlib.blake2b(source, digest_size=16).digest())
    with _LOCK:
        held = _READ.get(key)
        if held is not None:
            _READ.move_to_end(key)
    if held is None:
        if until is not None and time.monotonic() >= until:
            return None
        try:
            held = _READINGS[language](loaded, source)
        except Exception:  # noqa: BLE001 - a parse that fails leaves the tool to the line patterns
            held = False
        with _LOCK:
            _READ[key] = held
            _READ.move_to_end(key)
            while len(_READ) > CACHE_ENTRIES:
                _READ.popitem(last=False)
    return held or None


_STEPS = {"": ("call", ""), "?": ("expr", ""), "this": ("this", ""), "super": ("super", "")}


def _step(at, part):
    """The step that [part] of a packed chain stands for, the [at]th from the outermost (see unpacked)."""
    if part.startswith(("this@", "super@")):
        return tuple(part.split("@", 1))
    return _STEPS.get(part, ("name" if at == 0 else "member", part))


def unpacked(extra):
    """
    [extra], what details gives, as tuples. "use": (name, first byte, kind, steps, owner) of each use, where the kind
    is "c" a call, "m" a member called, "r" a member read, "t" a type, "v" a value, "f" a function reference; the steps
    are what stands before the dot, outermost first: ("name", n) a name used on its own, ("member", n) what follows a
    dot, ("call", "") a name called for what it returns, ("this", "") or ("this", label) for ``this@label``,
    ("super", "") or, for ``Outer.super`` of Java, ("super", label), or ("expr", "") what no declaration tells; and the owner is the first byte of the definition the use
    sits in, -1 at the top of a file.
    "loc": (name, type, first byte, last byte, callable) of each parameter and each value declared in a function, the
    callable being "f" where a call calls the value (a function's type, a lambda, a function reference, a lambda's
    parameter) and "" elsewhere. "def": the first byte of each declaration -> (name, line, kind, last byte, parameters,
    return type, type, receiver, supertypes, modifiers), where parameters are "name:Type" joined by commas and an
    absent part is "". "err": (first byte, last byte) of each part the grammar misread, from which no use is taken;
    a file that has none was read whole. "anon": the first byte of each anonymous object, and of each enum entry with a
    body -> (last byte, supertypes).
    "lam": (first byte, last byte, (name, ...)) of each function written as a value that may have a receiver: the names
    are those of what it is given to, "." before one that follows a dot, "?" among them where that is not said, and there are none where it has a receiver for certain (a
    lambda given to apply, run, with, buildList; ``fun Other.() { }``). "own": (name, first byte, last
    byte) of each type parameter, and of each constructor parameter that is no property, in the declaration it belongs
    to. "bare": as _without_this gives them. "cast": the first byte of each place where ``this`` is asked what it is, or
    taken for something else, and "is": where anything is. Every type is its last name alone; where one is written with more,
    "full" has it: (first byte of the declaration or of the anonymous object, last name) -> as written, or "" where the
    same declaration writes two types that end alike; a local's under ("loc", its first byte, its name).
    "given": the first byte of each use that is a call -> what it gives, a word for each argument, for a language whose reading says it.
    "js" is what andcode-files-syntax-js.py says besides of a file of its languages, None for any other.
    """
    uses = [(name, int(offset), kind, _steps(chain), int(owner)) for name, offset, kind, chain, owner in _rows(extra["use"])]
    full = {}
    locals_ = []
    for name, typed, first, last, callable_ in _rows(extra["loc"]):
        if "." in typed:
            full["loc", int(first), name] = typed
        locals_.append((name, typed.rpartition(".")[2], int(first), int(last), callable_))
    defs = {int(start): tuple(values[:4]) + _bare(int(start), values[4:9], full) + tuple(values[9:]) for start, values in extra["def"].items()}
    anonymous = {int(start): (int(end), *_bare(int(start), [supers], full)) for start, end, supers in _rows(extra["anon"])}
    lambdas = [(int(first), int(last), tuple(names.split(",")) if names else ()) for first, last, names in _rows(extra["lam"])]
    own = [(name, int(first), int(last)) for name, first, last in _rows(extra["own"])]
    errors, bare, cast, asked = ([tuple(map(int, row)) for row in _rows(extra[key])] for key in ("err", "bare", "cast", "is"))
    return {"js": _loaded(extra.get("js")), "use": uses, "loc": locals_, "def": defs, "err": errors, "anon": anonymous, "lam": lambdas, "own": own, "full": full,
            "given": {int(at): tuple(each.split(",")) if each else () for at, each in _rows(extra.get("given", ""))}, "bare": bare, "cast": [offset for offset, in cast], "is": [offset for offset, in asked]}


def _loaded(packed):
    """What a reading keeps [packed] as marshal writes it, or None."""
    return marshal.loads(packed) if packed else None


def _rows(packed):
    """The parts of each line of [packed], a list as details packs it."""
    return [line.split("\t") for line in packed.split("\n") if line]


def _steps(chain):
    """The steps before the dot of a use, as unpacked gives them."""
    return tuple(_step(at, part) for at, part in enumerate(chain.split("."))) if chain else ()


def _bare(start, parts, full):
    """[parts], the types a declaration at the byte [start] writes, each as its last name alone; the others go to [full]
    (see unpacked)."""
    if not any("." in part for part in parts):
        return tuple(parts)
    written = [each.rpartition(":")[2] for part in parts for each in part.split(",") if each]
    for each in written:
        last = each.rpartition(".")[2]
        if "." in each or (start, last) in full:
            alike = {other for other in written if other.rpartition(".")[2] == last}
            full[start, last] = each if len(alike) == 1 else ""
    return tuple(re.sub(r"[^,:]*\.", "", part) for part in parts)


def _own(fallback):
    """What [fallback] gives, copied, or nothing where there is no fallback."""
    return [dict(symbol) for symbol in fallback()] if fallback is not None else []


# ----------------------------------------------------------------------------- Kotlin


COMPANION = "Companion"  # what Kotlin calls a companion object that was declared without a name
_TYPES = {"class_declaration", "object_declaration", "companion_object"}
_TYPE_KINDS = {"class", "interface", "object"}
_HOLDS = _TYPES | {"function_declaration", "property_declaration"}  # what has declarations of its own inside
_VALUE_KEYWORDS = {"val", "var"}  # what makes a constructor parameter a property
_TYPE_SYNTAX = {"user_type", "nullable_type", "parenthesized_type", "constructor_invocation"}  # how a type is written
_BLOCKS = {"block", "function_body", "lambda_literal", "control_structure_body", "when_entry", "class_body", "enum_class_body",
           "annotated_lambda", "source_file"}  # what a local declared straight inside lives in, to its last byte
_NOT_USES = {"import", "enum_entry", "package_header", "qualified_identifier", "type_parameter", "label", "labeled_expression",
             "this_expression", "super_expression", "jump_expression", "class_body", "enum_class_body", "source_file",
             "type_constraint", "when_condition"}  # parents of an identifier that is no use of anything
_WORDS = {"null", "true", "false", "it", "field"}  # what the grammar writes as an identifier and no declaration names
_WRAPPERS = ("unary_expression", "parenthesized_expression", "annotated_expression")  # what a call may wrap its callee in
_CALLABLE_TYPES = ("function_type", "receiver_type")  # the types whose values a call calls
_CALLABLE_MADE = ("lambda_literal", "annotated_lambda", "callable_reference")  # the initializers that make a callable value
# `f<T>(x)`: the grammar reads one type argument as a comparison, `f < T > (x)`. This is what follows the name then,
# a bracket or a trailing lambda. No `-` within the brackets, so that a when condition (`count < limit -> {`) is no call.
_TYPED_CALL = re.compile(rb"\s*<[^<>()=;&|-]*>\s*[\({]")
# A bracket or a block right after a name, which only a call has. Beside what the grammar cannot read, it takes such a name for a
# value. Not one is what a string gives the value of, ``"$count (all)"``, a declaration, or what a class hands its work to, ``by store {``.
_CALLED_HERE, _NOT_CALLED = re.compile(rb"[ \t]*[({]"), re.compile(rb"(?:\$|\bby[ \t]+|\b(?:fun|class|interface|object|constructor)\b[^(={]*)$")
_FOREVER = 1 << 40  # where a parameter goes out of scope in a file the tree does not close


def _text(source, node):
    return source[node.start_byte:node.end_byte].decode("utf-8", "replace")


def _unquoted(source, node):
    """The name [node] gives a definition: one written in backticks is taken without them."""
    text = _text(source, node)
    return text[1:-1] if len(text) > 2 and text.startswith("`") and text.endswith("`") else text


def _named(found):
    """[found], the (name, line) a declaration gives or None, as a list of zero or one."""
    return [found] if found else []


def _first_identifier(source, node):
    """(name, line) of the first identifier [node] holds after its modifiers, or None where it holds none:
    a declaration names itself before anything else of its own."""
    for child in node.named_children:
        if child.type == "identifier":
            return _unquoted(source, child), child.start_point.row + 1
        if child.type not in ("modifiers", "type_modifiers", "annotation"):
            return None
    return None


def _declared_values(source, node):
    """[(name, line), ...] of the values a property declaration declares: one, or the parts of a destructuring."""
    values = []
    for declaration in node.named_children:
        if declaration.type == "multi_variable_declaration":
            values.extend(_first_identifier(source, part) for part in declaration.named_children)
        elif declaration.type == "variable_declaration":
            values.append(_first_identifier(source, declaration))
    return [value for value in values if value]


# What the query captures, and whether each is a definition and declares a type.
_CAPTURES = (("decl", True, False), ("block", False, False), ("anonymous", False, True))


def _found(core, query, tree):
    """The declarations the query finds in [tree] as (first byte, last byte, node, is a definition, declares a type),
    the byte ranges of the error nodes, and whether an annotated expression stands at the top of the file."""
    declared, broken, loose = [], [], False
    for _, captures in core.QueryCursor(query).matches(tree.root_node):
        broken += [(node.start_byte, node.end_byte) for node in captures.get("error", [])]
        loose = loose or any(node.named_child_count > 1 for node in captures.get("loose", []))
        for capture, definition, declares_type in _CAPTURES:
            declared += [(node.start_byte, node.end_byte, node, definition, declares_type) for node in captures.get(capture, [])]
    return declared, broken, loose


# What stands at the top of a Kotlin file that is no script: anything else there is a statement.
_AT_THE_TOP = {"package_header", "import", "class_declaration", "object_declaration", "function_declaration", "property_declaration",
               "type_alias", "file_annotation", "shebang", "line_comment", "block_comment"}


def _left_out(tree, source, at_the_top):
    """[(first byte, last byte), ...] of what is misread at the top of a file without an error node of its own: the parts that
    no node holds, as the parser leaves out the rest where it finds no way on after something it misread, and the statements
    beside such a part or an error node, as they are what it made of the declarations there. [at_the_top] is what may stand there."""
    rows, run, wrong, at = [], [], False, 0
    for child in [*tree.root_node.children, None]:
        gap = (at, child.start_byte if child is not None else len(source))
        left = bool(source[slice(*gap)].strip(b"\xef\xbb\xbf \t\r\n\f;"))
        if left:
            rows.append(gap)
            wrong = True
        if child is None or child.type in at_the_top:
            rows += run if wrong else []
            run, wrong = [], left  # what follows the gap is beside it too
        else:
            run.append((child.start_byte, child.end_byte))
            wrong = wrong or child.type == "ERROR"
        at = child.end_byte if child is not None else at
    return rows


def _declarations(core, query, tree, source, at_the_top):
    """
    ([(first byte, last byte, node, is a definition, declares a type), ...], whole, [(first byte, last
    byte), ...]) of one file's declarations in document order, and of the error nodes the grammar left and what it left out.
    [whole] is False when the grammar misread part of the file: an error node, or an annotated expression
    where a declaration should stand. The grammar takes a function that has two annotations of its own and
    a modifier, and more than a comment after it, for an annotated expression:
    `@Preview\n@Composable\nprivate fun CardPreview() { ... }`. One of annotations alone is harmless.
    """
    declared, broken, loose = _found(core, query, tree)
    broken = [*broken, *_left_out(tree, source, at_the_top)]
    # What lies in an error node was not read as written, so its nesting is unknown: the line patterns read it.
    declared = [item for item in declared if not any(low <= item[0] < high for low, high in broken)]
    declared.sort(key=lambda item: item[0])
    return declared, not (loose or broken), sorted(set(broken))


def _kotlin_function(source, node, in_type):
    named = node.child_by_field_name("name")
    if named is None:
        return None, ()
    kind = "method" if in_type else "function"
    return kind, [(_unquoted(source, named), named.start_point.row + 1)]


def _kotlin_type(source, node):
    named = node.child_by_field_name("name")
    if named is None:
        name, line = COMPANION, node.start_point.row + 1
    else:
        name, line = _unquoted(source, named), named.start_point.row + 1
    if node.type != "class_declaration":
        return "object", [(name, line)]
    interface = any(child.type == "interface" for child in node.children)  # a `fun interface` as well
    return ("interface" if interface else "class"), [(name, line)]


def _kotlin_symbol(source, node, in_type, top):
    """
    (kind, [(name, line), ...]) of the declaration [node], or (None, ()) for what is no symbol: a
    constructor parameter that is no property, or a local. [in_type]: declared straight inside a class
    or an object; [top]: declared straight in the file.
    """
    kind = node.type
    if kind == "function_declaration":
        return _kotlin_function(source, node, in_type)
    if kind in _TYPES:
        return _kotlin_type(source, node)
    if kind == "type_alias":
        return "typealias", _named(_first_identifier(source, node))
    if kind == "class_parameter":
        if _VALUE_KEYWORDS.isdisjoint(child.type for child in node.children):
            return None, ()
        return "property", _named(_first_identifier(source, node))
    if in_type:
        return "property", _declared_values(source, node)
    return ("variable", _declared_values(source, node)) if top else (None, ())  # a local is no symbol


def _with_pattern_symbols(symbols, found):
    """[symbols] behind those of [found] the parse lacks: part of the file was not read as it is written."""
    kept = {(symbol["name"], symbol["line"]) for symbol in symbols}
    added = [symbol for symbol in found if (symbol["name"], symbol["line"]) not in kept]
    return sorted(added + symbols, key=lambda symbol: symbol["line"])


def _open(open_by, start):
    """(scope inside, declares a type, name where it is a companion object) of the innermost declaration still
    open where something starts at byte [start]."""
    while open_by and open_by[-1][0] < start:
        open_by.pop()
    top = open_by[-1] if open_by else None
    return (top[1], top[2], top[3]) if top else ("", False, None)


def _inside(scope, node, named):
    """The scope a declaration with declarations of its own gives them: named after itself. A property is no scope
    of its own: what a lambda in its initializer declares is a local."""
    return scope if node.type == "property_declaration" else ".".join(part for part in (scope, named[0][0]) if part)


def _container(end, node, kind, scope, named):
    """What [open_by] keeps for a declaration with declarations of its own until its last byte [end]; None for one
    that holds none. A companion object is marked by its name."""
    if node.type not in _HOLDS:
        return None
    return [end, _inside(scope, node, named), kind in _TYPE_KINDS, named[0][0] if node.type == "companion_object" else None]


def _kotlin_symbols(node, named, kind, scope, companion):
    """The symbol dicts of one declaration, one per name it declares. Declared straight inside a companion object
    named [companion], each carries that name: Kotlin reaches it as Outer.member too."""
    last = node.end_point.row + 1
    symbols = []
    for name, line in named:
        symbol = {"name": name, "kind": kind, "line": line, "end": last, "scope": scope, "signature": ""}
        if companion:
            symbol["companion"] = companion
        symbols.append(symbol)
    return symbols


def _completed(symbols, whole, fallback):
    """[symbols] with what [fallback] finds where the grammar misread part of the file."""
    if not whole and fallback is not None:
        return _with_pattern_symbols(symbols, fallback())
    return symbols


def _declared_values_nodes(node):
    """The variable_declaration nodes a property declaration [node] holds: its own, or one per part of a destructuring."""
    held = [child for child in node.named_children if child.type == "variable_declaration"]
    return held + [part for child in node.named_children if child.type == "multi_variable_declaration" for part in child.children]


def _name_nodes(node):
    """The identifier nodes that name the declaration [node]: the first one for most, those of the values a property
    declaration declares (one, or the parts of a destructuring), and never one of its initializer."""
    if node.type != "property_declaration":
        return [child for child in node.named_children if child.type == "identifier"][:1]
    return [child for declaration in _declared_values_nodes(node) for child in declaration.children if child.type == "identifier"]


def _simple_type(source, node):
    """The name of a type as [node] writes it: `Map<String, Int>?` gives Map, `Coordinator.State` both of its names
    (unpacked parts them); None where it is not written as a name (a function type, a ``*``)."""
    while node is not None and node.type in ("nullable_type", "parenthesized_type", "constructor_invocation"):
        node = node.named_children[0] if node.named_children else None
    if node is None or node.type != "user_type":
        return None
    names = [child for child in node.children if child.type == "identifier"]
    return ".".join(_text(source, name) for name in names) if names else None


def _type_node(node):
    """The node writing the type after the ``:`` that follows [node] among its siblings, or None."""
    colon = node.next_sibling
    if colon is None or colon.type != ":":
        return None
    return colon.next_named_sibling


def _type_after(source, node):
    """The base name of the type written after the ``:`` that follows [node] among its siblings, or None."""
    return _simple_type(source, _type_node(node))


def _callable_type(node):
    """Whether the type [node] is a function's, so that a value of it is called by its name."""
    while node is not None and node.type in ("nullable_type", "parenthesized_type"):
        node = node.named_children[0] if node.named_children else None
    return node is not None and node.type in _CALLABLE_TYPES


def _callable_value(declaration):
    """Whether the initializer of the variable_declaration [declaration] makes a value that is called by its name: a
    lambda, or a function reference."""
    equals = declaration.next_sibling
    made = equals.next_named_sibling if equals is not None and equals.type == "=" else None
    return made is not None and made.type in _CALLABLE_MADE


def _made_type(source, node):
    """The base name of the type an initializer plainly makes, after the ``=`` that follows [node] among its siblings:
    a call of a capitalized name (``Foo(...)``, a constructor as Kotlin names them) makes a Foo, ``x as Foo`` a Foo;
    None where it makes none: the type of ``val x = factory()`` is the factory's to say."""
    equals = node.next_sibling
    if equals is None or equals.type != "=":
        return None
    made = equals.next_named_sibling
    if made is None:
        return None
    if made.type == "call_expression" and made.named_children:
        callee = made.named_children[0]
        name = _text(source, callee) if callee.type == "identifier" else ""
        return name if name[:1].isupper() else None
    if made.type == "as_expression" and len(made.named_children) > 1:
        return _simple_type(source, made.named_children[1])
    return _simple_type(source, made)


def _modifiers(source, node):
    """[modifier, ...] the declaration [node] declares, as the source spells them: override, private, const, ..."""
    found = []
    for child in node.children:
        if child.type in ("modifiers", "type_modifiers"):
            found += [_text(source, modifier) for modifier in child.children if modifier.type.endswith("_modifier")]
    return found


def _kotlin_parameter(source, parameter):
    """``name:Type`` of one function parameter, the base name of the type where one is written."""
    named = next((child for child in parameter.children if child.type == "identifier"), None)
    if named is None:
        return ":"
    return f"{_text(source, named)}:{_type_after(source, named) or ''}"


def _kotlin_supertypes(source, node):
    """
    [base name, ...] of the types the class or object [node] stands on: those after its colon, as a constructor call
    (``Base(1)``), or as what it delegates to (``class Wrapper(val sink: Sink) : Sink by sink``), whose members the
    class has too.
    """
    specs = next((child for child in node.named_children if child.type == "delegation_specifiers"), None)
    names = []
    for spec in specs.named_children if specs is not None else ():
        for each in spec.named_children:
            if each.type == "user_type":
                names.append(_simple_type(source, each))
            elif each.type in ("explicit_delegation", "constructor_invocation") and each.named_children:
                names.append(_simple_type(source, each.named_children[0]))
    return [name for name in names if name]


def _extended_type(source, named):
    """The type an extension is written for, which stands before the dot at the node [named] (``fun Type.name``,
    ``val Type.name``); "" where the declaration is none."""
    before = named.prev_named_sibling if named is not None else None
    if before is not None and before.type in _TYPE_SYNTAX and source[before.end_byte: before.end_byte + 1] == b".":
        return _simple_type(source, before) or ""
    return ""


def _function_detail(source, node, parts):
    """Fills [parts] with what the function [node] declares: its parameters as ``name:Type``, its return type and, for an
    extension, the type it is written for (``fun Type.name``)."""
    parts[3] = _extended_type(source, node.child_by_field_name("name"))
    parameters = next((child for child in node.named_children if child.type == "function_value_parameters"), None)
    if parameters is not None:
        parts[0] = ",".join(_kotlin_parameter(source, each) for each in parameters.named_children if each.type == "parameter")
        parts[1] = _type_after(source, parameters) or ""


def _value_detail(source, node):
    """The base name of the type of the property the declaration [node] makes (a constructor property, or one declared
    with val or var): as written after its name, or as its initializer plainly makes it; "" where neither says."""
    held = node if node.type == "class_parameter" else next((child for child in node.named_children if child.type == "variable_declaration"), None)
    name_node = next((child for child in held.children if child.type == "identifier"), None) if held is not None else None
    if name_node is None:
        return ""
    made = _made_type(source, held) if node.type == "property_declaration" else ""
    return _type_after(source, name_node) or made or ""


def _kotlin_detail(source, node):
    """
    [parameters, return type, type, receiver, supertypes, modifiers] of the declaration [node]: the types as base
    names, "" where none is written or made. Parameters are ``name:Type`` joined by commas. The supertypes of a type
    alias are the one type it names.
    """
    mods = _modifiers(source, node)
    parts = ["", "", "", "", "", ",".join(mods)]
    if node.type == "function_declaration":
        _function_detail(source, node, parts)
    elif node.type in _TYPES:
        parts[4] = ",".join(_kotlin_supertypes(source, node))
        if node.type == "companion_object":
            parts[5] = ",".join(mods + ["companion"])
    elif node.type == "type_alias":
        parts[4] = ",".join([name for name in [_alias_target(source, node)] if name])
    else:
        parts[2] = _value_detail(source, node)
        parts[3] = _extended_type(source, next((child for child in node.named_children if child.type == "variable_declaration"), None))
    return parts


def _alias_target(source, node):
    """The base name of the type a type_alias [node] names (``typealias Ancestor = Grand`` gives Grand), which the
    tools follow as they follow a supertype; None where it is not written as a name."""
    equals = next((child for child in node.children if child.type == "="), None)
    written = equals.next_named_sibling if equals is not None else None
    return _simple_type(source, written)


def _scope_end(node):
    """The last byte of the block, the function body or the lambda around [node]: where a local declared in it goes
    out of scope."""
    block = node.parent
    while block is not None and block.type not in _BLOCKS:
        block = block.parent
    return block.end_byte if block is not None else _FOREVER


def _kotlin_local_values(source, node):
    """[(name, type, first byte, last byte, callable), ...] of the values a property declaration [node] inside a
    function declares: one, or the parts of a destructuring."""
    rows = []
    for declaration in _declared_values_nodes(node):
        name_node = next((child for child in declaration.children if child.type == "identifier"), None)
        rows += _kotlin_local(source, name_node)
    return rows


def _function_end(node):
    """
    The last byte of the function or the constructor [node] is a parameter of: where there is none in the file, the
    file's end; None for a parameter of a function type (the ``name: String`` of ``(name: String) -> T``), which is
    no value of the function around it.
    """
    owner = node.parent
    while owner is not None and owner.type not in ("function_declaration", "anonymous_function", "secondary_constructor", "function_type"):
        owner = owner.parent
    if owner is None:
        return _FOREVER
    return None if owner.type == "function_type" else owner.end_byte


def _kotlin_value(source, node):
    """
    (name, type, first byte, last byte, callable) of a value the variable_declaration around the identifier [node]
    declares, with the type written after it or the one its initializer makes, the scope the construct around it
    gives (the lambda it is a parameter of, the loop it is the variable of, or the block it is declared in), and
    whether a call calls it: a lambda's parameter, a function's type, a lambda or a function reference made. None
    where the construct around it is none of these.
    """
    outer = node.parent.parent
    if outer is None:
        return None
    if outer.type == "multi_variable_declaration" and outer.parent is not None and outer.parent.type == "for_statement":
        outer = outer.parent  # `for ((key, value) in map)`
    scope = _value_scope(node, outer)
    if scope is None:
        return None
    typed = _type_after(source, node) or _made_type(source, node.parent) or ""
    called = outer.type == "lambda_parameters" or _callable_type(_type_node(node)) or _callable_value(node.parent)
    return (_text(source, node), typed, *scope, "f" if called and outer.type != "for_statement" else "")


def _value_scope(node, outer):
    """(first byte, last byte) of where the value of _kotlin_value is in scope, declared in the construct [outer]; None
    where that is none that declares one."""
    if outer.type == "lambda_parameters":
        return node.start_byte, outer.parent.end_byte if outer.parent is not None else _FOREVER
    if outer.type == "for_statement":
        # In scope in what is repeated: `for (item in item.children)` goes through those of an outer item.
        return next((child.end_byte for child in outer.children if child.type == ")"), outer.start_byte), outer.end_byte
    if outer.type == "when_subject":  # `when (val result = load()) { ... }`
        return outer.end_byte, outer.parent.end_byte
    if outer.type in ("property_declaration", "multi_variable_declaration"):
        # A value declared in a function is in scope from the end of its own declaration: `val x = x + 1` reads
        # an outer x, and `val hunks = hunks(lines)` calls the function.
        held = outer if outer.type == "property_declaration" else outer.parent
        return held.end_byte if held is not None else node.start_byte, _scope_end(node.parent)
    return None


def _kotlin_local(source, node):
    """
    [(name, type, first byte, last byte, callable)] of the parameter, the caught value or the declared value the
    identifier [node] names, and where it goes out of scope; [] where it names none. A parameter lives to the end of
    its function, a caught value to the end of its block, and what a setter is given has the property's type.
    """
    if node is None:
        return []
    parent = node.parent
    row = None
    if parent.type == "catch_block":
        row = (_text(source, node), _simple_type(source, node.next_named_sibling) or "", parent.start_byte, parent.end_byte, "")
    elif parent.type == "parameter":
        end = _function_end(parent)
        callable_ = "f" if _callable_type(_type_node(node)) else ""
        row = (_text(source, node), _type_after(source, node) or "", node.start_byte, end, callable_) if end is not None else None
    elif parent.type == "variable_declaration":
        row = _kotlin_value(source, node)
    elif parent.type == "setter" and node == parent.named_children[0]:
        row = (_text(source, node), _type_after(source, node) or _value_detail(source, parent.parent), node.start_byte, parent.end_byte, "")
    return [row] if row else []


_LABELLED = re.compile(r"this@\w+")


def _chain(source, node):
    """
    What stands before the dot of a member use whose base is [node], outermost first, joined by dots: a name, a
    member, ``this`` (with its label: ``this@Outer``), ``super``, nothing after a name that is called for what it
    returns (``foo..bar``), or ``?`` for a receiver no declaration tells.
    """
    steps = []
    while True:
        kind = node.type
        if kind == "identifier":
            steps.append(_text(source, node))
            break
        if kind in ("this_expression", "super_expression"):
            # `this@Outer` keeps its label: it is not the innermost class. A label of odd spelling tells nothing.
            written = _text(source, node)
            labelled = "@" in written and kind == "this_expression"
            steps.append(kind.split("_")[0] if not labelled else written if _LABELLED.fullmatch(written) else "?")
            break
        if kind == "navigation_expression" and node.named_children:
            steps.append(_text(source, node.named_children[-1]).lstrip(":"))
            node = node.named_children[0]
            continue
        if kind == "call_expression" and node.named_children:
            steps.append("")
            node = node.named_children[0]
            continue
        if kind in _WRAPPERS and node.named_children:
            node = node.named_children[0]  # `!a.b()`: the grammar makes `!a` the subject of the navigation
            continue
        steps.append("?")
        break
    return ".".join(reversed(steps))


def _called(node):
    """
    Whether the expression [node] is what a call calls: [node], or a wrapper of it (a negation, brackets, an
    annotation), is the first child of a call_expression. The grammar gives ``!f(x)`` a callee of ``!f``.
    """
    outer = node.parent
    while outer is not None and outer.type in _WRAPPERS:
        node, outer = outer, outer.parent
    return outer is not None and outer.type == "call_expression" and outer.named_children[0] == node


def _kotlin_member(source, parent, name):
    """
    The use a navigation_expression [parent] makes of its last part [name]: None for ``Foo::class``; "f" for a
    function reference bound to what stands before the ``::`` (the grammar writes ``store::save`` and ``this::save``
    as a navigation); else (name, "m" where the member is called and "r" where it is read, what stands before the dot).
    """
    name = name.lstrip(":")
    if name == "class":
        return None
    before = _chain(source, parent.named_children[0])
    if any(child.type == "::" for child in parent.children):
        return name, "f", before
    return name, "m" if _called(parent) else "r", before


def _plain_value(source, node, kind, name):
    """
    Whether the identifier [node], a child of a [kind] of node, is the use of a value: not part of a package, an
    import or a label, not the name of a named argument, not a word the grammar writes as an identifier and no
    declaration names, and not one written right after an ``@``.
    """
    parent = node.parent
    argument = kind == "value_argument" and node == parent.named_children[0] and len(parent.named_children) > 1
    labelled = node.start_byte > 0 and source[node.start_byte - 1: node.start_byte] == b"@"
    return kind not in _NOT_USES and not argument and not labelled and name not in _WORDS


def _kotlin_explicit(source, node, kind, children, name):
    """
    The use of an identifier [node] whose parent, a [kind] of node with the named children [children], says what it is
    outright: a name of a type ("t", with the names written before its dot where there are any, ``Outer.Inner``:
    the last name is the type and one before it is a type of its own, reached through what precedes it); the callee
    of a call ("c"); a function reference ("f", with what is written before its ``::`` where something is,
    ``Holder::make``); None for any other, and for the root of an annotation's qualified type (the ``kotlinx``
    of ``@kotlinx.serialization.Transient``).
    """
    # The grammar writes a qualified type flat (``Outer.Inner``, ``demo.Outer.Inner``): what stands before a name
    # is its qualifier, its type arguments left out.
    names = [child for child in children if child.type in ("identifier", "user_type")]
    before = ".".join(_text(source, child) for child in names if child.start_byte < node.start_byte)
    if kind == "user_type":
        # The root of an annotation's qualified type (``kotlinx`` of ``@kotlinx.serialization.Transient``) is no use;
        # a type of one name (``@Test``) is, as before.
        if len(names) > 1 and node == names[0] and source[node.start_byte - 1: node.start_byte] == b"@":
            return None
        return name, "t", before
    if kind == "call_expression" and node == children[0]:
        return name, "c", ""
    if kind == "callable_reference":
        return name.lstrip(":"), "f", before
    return None


def _typed_call(source, node, use):
    """
    ``f<T>(x)`` and ``f<T> { }``: the grammar reads one type argument as a comparison, so the use reads as a value or
    as a member read. It is a call where a bracket or a lambda follows the type argument, or the name itself.
    """
    if use is None or use[1] not in ("v", "r"):
        return use
    if _TYPED_CALL.match(source, node.end_byte) or _is_called_here(source, node):
        return use[0], "c" if use[1] == "v" else "m", use[2]
    return use


def _is_called_here(source, node):
    """Whether a bracket or a block of a call follows the name [node], which the grammar misses beside what it cannot read."""
    if not _CALLED_HERE.match(source, node.end_byte):
        return False
    before = source[source.rfind(b"\n", 0, node.start_byte) + 1: node.start_byte]
    between = node.parent.type == "infix_expression" and re.search(rb"(?:^|[^\s({\[,=;|&>])\s+$", before)  # ``"a" to (b)``
    return not between and not _NOT_CALLED.search(before)


def _kotlin_use(source, node):
    """
    What the identifier [node] is, where it is no declaration's name: None for what is no use of anything the
    project declares (a package, an import, a label, the name of a named argument, a type's qualifier);
    else (name, kind, what stands before it), the kind being "t" a type, "m" a member called, "r" a member read,
    "c" a call, "f" a function reference, "v" a value.
    """
    parent = node.parent
    kind, children, name = parent.type, parent.named_children, _unquoted(source, node)  # `` `a name`() `` is a name too
    if kind == "navigation_expression" and node == children[-1]:
        use = _kotlin_member(source, parent, name)  # None for `Foo::class`, and no use then
    else:
        use = _kotlin_explicit(source, node, kind, children, name)
        if use is None and kind in _WRAPPERS and _called(node):
            return name, "c", ""  # `!f(x)`, where the grammar wraps the callee in its negation
        if use is None and _plain_value(source, node, kind, name):
            use = name, "v", ""
    return _typed_call(source, node, use)


def _misread(offset, broken):
    """Whether the byte [offset] lies in a part the grammar misread, [(first byte, last byte), ...] of its error nodes."""
    return any(low <= offset < high for low, high in broken)


class _Open:
    """Which definition is the innermost one open around a byte of a file, asked in the file's own order."""

    def __init__(self, spans):
        self.holders = sorted((first, last, first) for first, last in spans)
        self.stack = []  # (first byte, last byte, first byte) of each definition still open
        self.at = 0

    def around(self, offset):
        while self.at < len(self.holders) and self.holders[self.at][0] <= offset:
            self.stack.append(self.holders[self.at])
            self.at += 1
        while self.stack and self.stack[-1][1] <= offset:
            self.stack.pop()
        return self.stack[-1][2] if self.stack else -1


# Kotlin's own functions whose lambda has a receiver, as _callees gives them: a name in it, or `this`, may be that one's.
# (That of `sequence` has nothing but `yield`.)
_RECEIVER_LAMBDAS = {".apply", ".run", ".runCatching", "with", "buildList", "buildMap", "buildSet", "buildString"}


def _callees(source, node):
    """[name, ...] of what the expression [node] names last, "." before one that follows a dot: of a call what it calls,
    of ``f<T>`` (which the grammar reads as a comparison) and of an infix call each of the names."""
    kind = node.type
    if kind == "identifier":
        return [_text(source, node)]
    if kind == "navigation_expression" and node.named_children:
        return ["." + _text(source, node.named_children[-1]).lstrip(":")]
    if kind == "call_expression" or kind in _WRAPPERS:
        return _callees(source, node.named_children[0]) if node.named_children else []
    if kind in ("binary_expression", "infix_expression"):
        return [name for child in node.named_children for name in _callees(source, child)]
    return []


def _called_with(source, call, given):
    """What _callees gives for the [call] that [given] is an argument of, "?" besides where it calls no name but a value
    (``slots.first()({ })``, ``(slots.last()) { }``, ``(one ?: slots.first()) { }``); the lambda after the arguments of a
    call (``slots.first(1) { }``), which the grammar reads as a call of that call, is given to what that one calls."""
    called = call.named_children[0]
    if given.type == "annotated_lambda" and called.type == "call_expression":
        called = called.named_children[0]
    return _callees(source, called) + ([] if called.type in ("identifier", "navigation_expression") else ["?"])


def _given_to(source, made):
    """
    [name, ...] of what the function written as a value [made] is given to, as _callees gives them: the function or the
    constructor it is an argument of. Whatever else it is put in, by an operator, by an assignment, as the value of a
    declaration, as a function's result or as a parameter's default, has a type that no name says: "?" is among them.
    """
    names, node, outer = [], made, made.parent
    while outer is not None and outer.type != "source_file":
        kind = outer.type
        if kind == "call_expression":
            if outer.named_children[0] != node:
                return names + _called_with(source, outer, node)
        elif kind in ("binary_expression", "infix_expression", "assignment"):
            names += ["?", *(name for child in outer.named_children if child.end_byte <= node.start_byte for name in _callees(source, child))]
            if kind == "assignment":
                return names
        elif kind in _HOLDS | {"class_parameter"}:
            return [*names, "?"]
        node, outer = outer, outer.parent
    return names


def _within_lambda(made):
    """Whether the function written as a value [made] is what another one gives back, and no argument of a call in it."""
    node = made.parent
    while node is not None and node.type not in ("value_arguments", "call_expression", "lambda_literal", "anonymous_function", *_HOLDS):
        node = node.parent
    return node is not None and node.type in ("lambda_literal", "anonymous_function")


def _function_values(source, captured, broken):
    """The rows ("lam", see unpacked) of the lambdas and the functions without a name that the query [captured], outside
    of what the grammar misread ([broken])."""
    rows = []
    for made in captured.get("function", []):
        parameters = next((child for child in made.named_children if child.type == "function_value_parameters"), None)
        if _extended_type(source, parameters) and not _misread(made.start_byte, broken):
            rows.append(f"{made.start_byte}\t{made.end_byte}\t")
    for made in captured.get("lambda", []):
        names = _given_to(source, made)
        if not _misread(made.start_byte, broken):
            said = set(names) if _RECEIVER_LAMBDAS.isdisjoint(names) else set()
            if not names or said and _within_lambda(made):  # what the lambda around it is given to says nothing of what it gives back
                said.add("?")
            said = ",".join(sorted(said))
            rows.append(f"{made.start_byte}\t{made.end_byte}\t{said}")
    return rows


# Where ``this`` is asked what it is, or taken for something: what follows may see it as that type (a smart cast).
_THIS_CHECKED = re.compile(rb"\bthis(?:@\w+)?\s*(?:!?\bis\b|\bas\b|[=!]==?)|\bwhen\s*\(\s*(?:val\s+\w+\s*=\s*)?this\b"
                           rb"|=\s*this(?:@\w+)?[ \t]*(?:$|[;})]|//|/\*)", re.M)


_CHECKED = re.compile(rb"\b(?:is|as)\b")  # and where anything is


def _without_this(groups, anonymous, captured):
    """
    [(first byte, last byte, first byte of a type), ...] of the parts of a file in which that type, or that anonymous
    object, has no instance yet, so that a name there is no member of it: what it says before its body (its parameters'
    defaults and what it gives the class it stands on), and for an enum class what its entries are made with.
    """
    held = [node for node, _, _ in groups if node.type in _TYPES] + anonymous
    rows = [(node.start_byte, _body_start(node), node.start_byte) for node in held]
    for node in captured.get("entry", []):
        rows += [(node.start_byte, _body_start(node), start) for start in (_type_around(node), node.start_byte)]
    return rows


def _type_around(node):
    """The first byte of the declaration of the type around [node]; that of the file where there is none."""
    while node.parent is not None and node.type not in _TYPES:
        node = node.parent
    return node.start_byte


def _body_start(node):
    """The first byte of the body of the type or the enum entry [node]; its end where it has none."""
    return next((child.start_byte for child in node.children if child.type in ("class_body", "enum_class_body")), node.end_byte)


def _own_name(source, node):
    """(name, first byte, last byte) where the identifier [node] names a type parameter, or a constructor's parameter
    that is no property, and the declaration it belongs to: a name that means nothing else there; else None."""
    parent = node.parent
    if parent.type == "class_parameter":
        plain = not any(child.type in _VALUE_KEYWORDS for child in parent.children)
        first = next((child for child in parent.children if child.type == "identifier"), node)
        if not plain or first.start_byte != node.start_byte:
            return None
    elif parent.type != "type_parameter":
        return None
    owner = parent.parent
    while owner is not None and owner.type not in _HOLDS | {"type_alias"}:
        owner = owner.parent
    return (_text(source, node), owner.start_byte, owner.end_byte) if owner is not None else None


def _details_of(source, groups):
    """{first byte of its declaration: [name, line, kind, last byte, ...what it declares]} of the definitions [groups]
    ((node, kind, [(name, line), ...])) tells of."""
    return {str(node.start_byte): [values[0][0], values[0][1], kind, node.end_byte] + _kotlin_detail(source, node)
            for node, kind, values in groups}


def _kotlin_uses(loaded, tree, source, held, broken):
    """
    {"use": ..., "loc": ..., "def": ..., "err": ..., "anon": ..., "lam": ..., "own": ..., "bare": ..., "cast": ..., "is": ...} of one file,
    as details gives it: its uses as packed rows; the locals, those [held] ((groups, named, locals, anonymous objects), what _kotlin_declared keeps
    besides the symbols) starts and those the identifiers name; what each definition declares, keyed by the first byte
    of its declaration; the bytes of what the grammar misread ([broken]); and those of what gives a name another
    meaning: the anonymous objects, the functions written as values, and what _own_name, _without_this, _THIS_CHECKED and _CHECKED tell. A use keeps the first byte of the definition it sits in, the innermost as the
    source nests them, and nothing is taken from what the grammar misread: where a file has any, a tool that asks
    whether a name is used there lets the line patterns answer for what the reading does not hold.
    """
    core, _, _, identifiers = loaded
    groups, named, locals_, anonymous = held
    captured = core.QueryCursor(identifiers).captures(tree.root_node)
    caps = sorted(captured.get("id", []), key=lambda node: node.start_byte)
    open_, uses, own = _Open((node.start_byte, node.end_byte) for node, _, _ in groups), [], []
    for node in caps:
        hidden = _own_name(source, node)
        if hidden is not None:
            own.append("\t".join(map(str, hidden)))
        if node.start_byte in named:
            continue
        rows = _kotlin_local(source, node)
        if rows:
            locals_.extend(row for row in rows if not _misread(row[2], broken))  # by where its construct starts
            continue
        use = _kotlin_use(source, node)
        if use is not None and not _misread(node.start_byte, broken):
            uses.append(f"{use[0]}\t{node.start_byte}\t{use[1]}\t{use[2]}\t{open_.around(node.start_byte)}")
    locals_.extend(_kept_values(source, captured, broken))
    locals_.sort(key=lambda row: row[2])  # a function's parameters and the values it declares, as the file orders them
    rows = "\n".join(f"{row[0]}\t{row[1] or ''}\t{row[2]}\t{row[3]}\t{row[4]}" for row in locals_)
    errors = "\n".join(f"{low}\t{high}" for low, high in broken)
    return {"use": "\n".join(uses), "loc": rows, "def": _details_of(source, groups), "err": errors,
            "anon": "\n".join(_anonymous(source, anonymous, captured, broken)),
            "lam": "\n".join(_function_values(source, captured, broken)), "own": "\n".join(own),
            "bare": "\n".join("\t".join(map(str, row)) for row in _without_this(groups, anonymous, captured)),
            "cast": _starts(_THIS_CHECKED, source), "is": _starts(_CHECKED, source)}


def _starts(pattern, source):
    return "\n".join(str(found.start()) for found in pattern.finditer(source))


def _kept_values(source, captured, broken):
    """The rows of `field`, which in what reads or writes a property is what it keeps, for each such accessor of [captured]."""
    return [("field", _value_detail(source, node.parent), node.start_byte, node.end_byte, "")
            for node in captured.get("accessor", []) if not _misread(node.start_byte, broken)]


def _anonymous(source, anonymous, captured, broken):
    """The rows of the [anonymous] objects, and of each entry of an enum class with a body
    (``ON { override fun next() = OFF }``), which is an object of its own that stands on that class."""
    rows = [f"{node.start_byte}\t{node.end_byte}\t{','.join(_kotlin_supertypes(source, node))}" for node in anonymous]
    for entry in captured.get("entry", []):
        if not _misread(entry.start_byte, broken) and entry.children[-1].type == "class_body":
            names = ",".join(_text(source, name) for name in _name_nodes(entry.parent.parent))
            rows.append(f"{entry.start_byte}\t{entry.end_byte}\t{names}")
    return rows


def _kotlin_declared(source, declared):
    """
    (symbols, groups, locals, named, anonymous objects) of one file's declarations [(first byte, last byte, node, is a
    definition, declares a type), ...] in document order: the symbol dicts; (node, kind, [(name, line), ...]) of each
    declaration that gave symbols; (name, type, first byte, last byte) of each value declared in a function; the first
    bytes of the identifiers that name a declaration (a node's id is not its identity: two wrappers of one node
    differ); and the node of each object literal.
    """
    symbols, groups, locals_, named, anonymous = [], [], [], set(), []
    open_by = []  # what _container gives, for each declaration still open
    for start, end, node, definition, declares_type in declared:
        scope, in_type, companion = _open(open_by, start)
        if not definition:
            if node.type == "object_literal":
                anonymous.append(node)
            open_by.append([end, scope, declares_type, None])
            continue
        kind, values = _kotlin_symbol(source, node, in_type, not open_by)
        if kind and values:
            symbols += _kotlin_symbols(node, values, kind, scope, companion if in_type else None)
            groups.append((node, kind, values))
            opened = _container(end, node, kind, scope, values)
            if opened:
                open_by.append(opened)
        elif node.type == "property_declaration":
            locals_.extend(_kotlin_local_values(source, node))  # a value declared in a function is no symbol
        named.update(child.start_byte for child in _name_nodes(node))
    return symbols, groups, locals_, named, anonymous


def _kotlin(loaded, source, fallback):
    core, language, query, _ = loaded
    tree = core.Parser(language).parse(source)
    declared, whole, _ = _declarations(core, query, tree, source, _AT_THE_TOP)
    symbols = _kotlin_declared(source, declared)[0]
    return _completed(symbols, whole, fallback)


def _kotlin_reading(loaded, source):
    """The reading of one file: what _kotlin_uses gives, parsed for it (a tool that lists definitions never asks)."""
    core, language, query, _ = loaded
    tree = core.Parser(language).parse(source)
    declared, _, broken = _declarations(core, query, tree, source, _AT_THE_TOP)
    _, groups, locals_, named, anonymous = _kotlin_declared(source, declared)
    return _kotlin_uses(loaded, tree, source, (groups, named, locals_, anonymous), broken)


_READERS = {"kotlin": _kotlin}
_READINGS = {"kotlin": _kotlin_reading}


# ----------------------------------------------------------------------------- the languages read by a module beside this one


node_text, misread, Open = _text, _misread, _Open  # what those modules take from here
SOURCES = [__file__]  # the scripts that decide what a definition is, for whoever keeps what they said


def add(language, module):
    """Reads [language] with [module], which stands beside this one: it names the grammar's package, has the queries and
    says what the nodes of a file mean."""
    GRAMMARS[language], _QUERIES[language], IDENTIFIERS[language] = module.GRAMMAR, module.DECLARATIONS, module.IDENTIFIERS
    SOURCES.append(module.__file__)

    def definitions_of(loaded, source, fallback):
        core, parsed, query, _ = loaded
        tree = core.Parser(parsed).parse(source)
        declared, whole, _ = _declarations(core, query, tree, source, module.AT_THE_TOP)
        return _completed(module.definitions(source, declared), whole, fallback)

    def reading_of(loaded, source):
        core, parsed, query, identifiers = loaded
        tree = core.Parser(parsed).parse(source)
        declared, _, broken = _declarations(core, query, tree, source, module.AT_THE_TOP)
        return module.reading(source, declared, core.QueryCursor(identifiers).captures(tree.root_node), broken)

    _READERS[language], _READINGS[language] = definitions_of, reading_of


def add_all(module):
    """Reads the languages of [module], one that says itself which of its grammars reads a file best (its parse)."""
    SOURCES.append(module.__file__)
    SECOND.update(module.SECOND)
    for language, grammar in module.LANGUAGES.items():
        GRAMMARS[language], _, LANGUAGE_OF[language] = grammar.partition(":")
        LANGUAGE_OF[language] = LANGUAGE_OF[language] or "language"
        _QUERIES[language], IDENTIFIERS[language] = module.DECLARATIONS[language], module.IDENTIFIERS[language]
        _READERS[language], _READINGS[language] = _by_the_best(language, module)


def _by_the_best(language, module):
    """(what gives the definitions, what gives the reading) of a file of [language] by the grammar that [module] picks."""
    def declared_in(source):
        (core, _, query, identifiers), tree = module.parse(language, source, _load)
        return core.QueryCursor(identifiers), tree, _declarations(core, query, tree, source, module.AT_THE_TOP)

    def definitions_of(_, source, fallback):
        _, _, (declared, whole, _) = declared_in(source)
        return _completed(module.definitions(source, declared), whole, fallback)

    def reading_of(_, source):
        cursor, tree, (declared, _, broken) = declared_in(source)
        return module.reading(source, declared, cursor.captures(tree.root_node), broken, language)

    return definitions_of, reading_of


def scope_variants(scope, companion=None):
    """
    [scope] (names joined by dots) as the chains of names a qualifier may match at their end: the scope
    itself and, for a member of a companion object named [companion], the scope without that last link:
    Kotlin reaches the member as Outer.member, however the object is named.
    """
    parts = scope.split(".") if scope else []
    if companion and len(parts) > 1 and parts[-1] == companion:
        return (parts, parts[:-1])
    return (parts,)
