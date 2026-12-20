"""Syntax trees for the and-code-files MCP server (the tree-sitter package and a grammar).

Loaded by ``andcode-files-mcp.py`` from the same folder, like the language-server client. It adds
no tools. Where the guest's Python can import the ``tree-sitter`` package and the grammar package
of a language (``tree_sitter_kotlin`` reads Kotlin), that language's definitions come from a real
parse rather than from the line patterns, and every tool that lists, finds or reads a definition
gets what the parse says:

- what a line pattern cannot see: a test function named in backticks, a ``companion object`` and
  the members declared in it, a property of a class or a value at the top of a file, a function
  declared inside another one;
- where each definition ends, from the parse, not from braces counted in lines of text;
- the nesting as the source has it, not as its indentation suggests. A member of a companion
  object is scoped under the object and marked with its name, for the tools to find it by
  ``Outer.member`` as well, the way Kotlin reaches it.

Kept small for a phone:

- Nothing is indexed ahead of time. A file is parsed when a tool first asks for it (about 13 ms
  for 10 KB on a phone) and what the parse said is kept for the server's life, keyed by the file's
  content, so an edit is seen at once.
- A file the grammar cannot read in whole keeps every definition the line patterns find in
  it; one the parse fails on, or whose line breaks the server and the parse count differently,
  is left to the patterns altogether.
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
import os
import re
import sys
import threading

SYNTAX_ENV = "ANDCODE_SYNTAX"
# Line breaks str.splitlines() honours besides \n, by which the server numbers a file's lines; the parse
# counts \n alone, so a file holding one is left to the line patterns.
_ODD_BREAKS = re.compile("[\r\x0b\x0c\x1c\x1d\x1e\x85\u2028\u2029]")
CACHE_ENTRIES = 2000  # files whose definitions are kept in memory, the least recently asked for first to go

# The grammar package of each language read by tree, under the name SOURCE_EXTENSIONS gives the language.
GRAMMARS = {"kotlin": "tree_sitter_kotlin"}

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

BUNDLE_ENV = "ANDCODE_SYNTAX_HOME"
BUNDLE = "/usr/local/lib/andcode/syntax"  # where AndCode unpacks the packages it builds for the guest

_LOCK = threading.Lock()  # one grammar load at a time, and the cache
_LOADED: dict = {}  # language -> (tree_sitter, Language, Query), or False once found missing or unusable
_CACHE: dict = collections.OrderedDict()  # (language, digest of the file) -> the definitions the parse gave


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
    """(tree_sitter, Language, Query) for [language], or None where the package or its grammar is missing."""
    with _LOCK:
        if language not in _LOADED:
            loaded = False
            try:
                if not _off():
                    _from_bundle()
                    core = importlib.import_module("tree_sitter")
                    grammar = importlib.import_module(GRAMMARS[language])
                    parsed = core.Language(grammar.language())
                    loaded = (core, parsed, core.Query(parsed, _QUERIES[language]))
            except Exception:  # noqa: BLE001 - ImportError, or a grammar the installed tree-sitter cannot load
                loaded = False
            _LOADED[language] = loaded
        return _LOADED[language] or None


def languages():
    """The languages whose files this server reads by tree, sorted."""
    return tuple(sorted(language for language in GRAMMARS if _load(language)))


def definitions(language, text, fallback=None):
    """
    The definitions of [text], written in [language], as the server's symbol dicts, or None for a language
    read without a tree. Where the grammar misread part of the file, [fallback] (a function giving the
    line patterns' symbols of the same text) adds what it finds and the parse lacks; where the parse
    itself fails, or the file has a line break the parse and the server count differently, [fallback]
    alone answers. Each call gets lists of its own. A member of a companion object carries the object's
    name as "companion": Kotlin reaches it as Outer.member, whatever the object is called.
    """
    loaded = _load(language)
    if loaded is None:
        return None
    if _ODD_BREAKS.search(text):
        return _own(fallback)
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


def _own(fallback):
    """What [fallback] gives, copied, or nothing where there is no fallback."""
    return [dict(symbol) for symbol in fallback()] if fallback is not None else []


# ----------------------------------------------------------------------------- Kotlin


COMPANION = "Companion"  # what Kotlin calls a companion object that was declared without a name
_TYPES = {"class_declaration", "object_declaration", "companion_object"}
_TYPE_KINDS = {"class", "interface", "object"}
_HOLDS = _TYPES | {"function_declaration", "property_declaration"}  # what has declarations of its own inside
_VALUE_KEYWORDS = {"val", "var"}  # what makes a constructor parameter a property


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


def _declarations(core, query, tree):
    """
    ([(first byte, last byte, node, is a definition, declares a type), ...], whole) of one file's
    declarations in document order. [whole] is False when the grammar misread part of the file: an error
    node, or an annotated expression where a declaration should stand. The grammar takes a function that
    has two annotations of its own and a modifier, and more than a comment after it, for an annotated
    expression: `@Preview\n@Composable\nprivate fun CardPreview() { ... }`. One of annotations alone
    is harmless.
    """
    declared, broken, loose = _found(core, query, tree)
    # What lies in an error node was not read as written, so its nesting is unknown: the line patterns read it.
    declared = [item for item in declared if not any(low <= item[0] < high for low, high in broken)]
    declared.sort(key=lambda item: item[0])
    return declared, not (loose or broken)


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


def _kotlin(loaded, source, fallback):
    core, language, query = loaded
    tree = core.Parser(language).parse(source)
    symbols = []
    open_by = []  # what _container gives, for each declaration still open
    declared, whole = _declarations(core, query, tree)
    for start, end, node, definition, declares_type in declared:
        scope, in_type, companion = _open(open_by, start)
        if not definition:
            open_by.append([end, scope, declares_type, None])
            continue
        kind, named = _kotlin_symbol(source, node, in_type, not open_by)
        if kind and named:
            symbols += _kotlin_symbols(node, named, kind, scope, companion if in_type else None)
            opened = _container(end, node, kind, scope, named)
            if opened:
                open_by.append(opened)
    return _completed(symbols, whole, fallback)


_READERS = {"kotlin": _kotlin}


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
