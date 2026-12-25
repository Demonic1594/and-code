"""TypeScript, TSX and JavaScript for the syntax trees of the and-code-files MCP server.

Loaded by ``andcode-files-mcp.py`` and handed to ``andcode-files-syntax.py``, which parses, keeps what a parse said and
asks this module what the nodes of a file mean. What a name reaches in other files is asked of ``andcode-files-js.py``,
which reads what this module says of each.

- The definitions: functions (each signature of an overloaded one), classes, interfaces, enums, types and namespaces,
  their methods, fields and properties, functions held in a constant, in a field or in an object that has a name
  (``const api = { get() {} }``, ``createSlice({ reducers: { add(state) {} } })``), and what a script puts on a function
  (``Component.prototype.render = function () {}``) or on its exports. A constructor is none: it belongs to its class.
- The reading: every use of a name and, under "js", what tells where it leads: what each name is bound to and in which part of
  the file, what a class, an interface or an object declares, the type each value is written with or plainly made of,
  and what the file imports and exports.

A type is a tuple; its first part says how it is written: ("name", names, arguments, at) a type by its name, ("of", names, at)
that of a value, ("new", names, at) what a class makes, ("fn", what it gives, (what it takes, ...)) a function, ("lit", at) an
object or an object type, ("self", at, is static) a class, ("super", at, is static) what that stands on, ("array", type),
("or", types), ("await", type), ("call", type) what calling gives, ("make", type) what ``new`` gives, ("get", type, name) a
member's, ("each", type) one of several, ("arg", type, index) what a function is given there, ("mod", module) all of a module,
("own", module, name) a type of a module, ("asked", type) what an object is expected to
be where it stands, ("taken", type) what a pattern takes apart and ("none",) one of the language's own. None is one that nothing in the file says.
"""

import marshal
import re
import time

SYNTAX = None  # andcode-files-syntax.py, which register gives

LANGUAGES = {"javascript": "tree_sitter_javascript", "typescript": "tree_sitter_typescript:language_typescript",
             "tsx": "tree_sitter_typescript:language_tsx"}
SECOND = {"tsx"}  # no language to the server, but another way to read TypeScript


class _Anything:
    """What may stand at the top of a script: every statement but what the grammar could not read."""

    def __contains__(self, kind):
        return kind != "ERROR"


AT_THE_TOP = _Anything()

_FUNCTIONS = ("function_declaration", "generator_function_declaration", "function_expression", "generator_function", "arrow_function", "method_definition")
_SIGNATURES = ("function_signature", "method_signature", "abstract_method_signature")
_DECLARED = """
(function_declaration) @decl
(generator_function_declaration) @decl
(class_declaration) @decl
(variable_declarator) @decl
(method_definition) @decl
(pair) @decl
(expression_statement (assignment_expression) @decl)
(assignment_expression right: (assignment_expression) @decl)
(function_expression name: (identifier)) @decl
(class_static_block) @block
(ERROR) @error
"""
_DECLARED_TYPES = """
(function_signature) @decl
(abstract_class_declaration) @decl
(interface_declaration) @decl
(enum_declaration) @decl
(type_alias_declaration) @decl
(internal_module) @decl
(method_signature) @decl
(abstract_method_signature) @decl
(public_field_definition) @decl
(property_signature) @decl
(required_parameter (accessibility_modifier)) @decl
(required_parameter "readonly") @decl
"""
_NAMES = """
[(identifier) (property_identifier) (private_property_identifier) (shorthand_property_identifier) (shorthand_property_identifier_pattern)] @id
(subscript_expression index: (string (string_fragment) @key))
[(function_declaration) (generator_function_declaration) (function_expression) (generator_function) (arrow_function) (method_definition)] @function
[(class_declaration) (class)] @type
(object) @object
(export_statement) @export
(import_statement) @import
(assignment_expression left: [(identifier) (member_expression object: (this))]) @given
[(assignment_expression) (augmented_assignment_expression) (for_in_statement)] @put
(call_expression function: (member_expression object: (identifier) property: (property_identifier)) arguments: (arguments . (identifier) . (_))) @assigned
(arguments (string (string_fragment) @key))
"""
_NAMES_OF_TYPES = """
[(module) (ambient_declaration (statement_block))] @added
(type_identifier) @id
(literal_type (string (string_fragment) @key))
[(abstract_class_declaration) (interface_declaration) (enum_declaration)] @type
(object_type) @object
(import_alias) @import
"""

DECLARATIONS = {"javascript": _DECLARED + "(field_definition) @decl"}
IDENTIFIERS = {"javascript": _NAMES + "(comment) @comment"}
for _each in ("typescript", "tsx"):
    DECLARATIONS[_each], IDENTIFIERS[_each] = _DECLARED + _DECLARED_TYPES, _NAMES + _NAMES_OF_TYPES


def register(syntax):
    """Called by andcode-files-mcp.py with andcode-files-syntax.py, whose reading of a tree this module shares."""
    global SYNTAX  # skipcq: PYL-W0603 - the module it is given to, once
    SYNTAX = syntax


# ----------------------------------------------------------------------------- the parse

_MARKUP = re.compile(rb"</|/>")
# What the grammar is too old for: ``interface Box<in out T>``, and a signature that starts with its type parameters on a line
# after one that ends in a name (``(a: A): B`` and then ``<T>(b: T): C``), which it takes for that name's arguments. Both are looked for where
# comments are blank, so that each pattern can read a gap in one way only.
_COMMENT = re.compile(rb"""("(?:[^"\\\n]|\\.)*"|'(?:[^'\\\n]|\\.)*'|`(?:[^`\\]|\\.)*(?:`|\Z))|/\*(?:[^*]|\*(?!/))*(?:\*/|\Z)|//[^\n]*""", re.S)
_VARIANCE = re.compile(rb"([<,]\s*)((?:in[ \t]+out|in|out)[ \t]+)(?=[A-Za-z_$][\w$]*\s*(?:extends\b|[=,>]))")
_NEXT_SIGNATURE = re.compile(rb"\n[ \t]*([ \t])(?=<\s*[A-Za-z_$][\w$]*\s*(?:extends\b|[,>]))")
_ENDS_A_TYPE = re.compile(rb"[\w$>\])}'\"]$")
_NOT_THE_END = re.compile(rb"(?:=>|\b(?:extends|keyof|typeof|infer|new|function|return|is))$")


def _parsed(core, loaded, source):
    """(the tree of [source], how many of its bytes the grammar could not read)."""
    tree = core.Parser(loaded[1]).parse(source)
    if not tree.root_node.has_error:
        return tree, 0
    held = core.QueryCursor(loaded[2]).captures(tree.root_node).get("error", [])
    return tree, 1 + sum(node.end_byte - node.start_byte for node in held)


def _blank(found):
    """What stands for a comment, [found]: as many bytes, and as many lines."""
    return found.group() if found.group(1) else re.sub(rb"[^\n]", b" ", found.group())


_USING = re.compile(rb"(?<![\w$.])(?:await[ \t]+)?using(?=[ \t]+[A-Za-z_$][\w$]*\s*(?:[:=](?![=>])|of\b))")


def _mended(source):
    """[source] with what the grammar is too old for in other words of the same length, so that every place stays where it is."""
    plain = _COMMENT.sub(_blank, source)
    changed = bytearray(source)
    for found in _VARIANCE.finditer(plain):
        changed[found.start(2) : found.end(2)] = b" " * len(found.group(2))
    for found in _NEXT_SIGNATURE.finditer(plain):
        last = found.start()
        while last and plain[last - 1 : last].isspace():
            last -= 1
        before = plain[max(0, last - 12) : last]
        if _ENDS_A_TYPE.search(before) and not _NOT_THE_END.search(before):
            changed[found.start(1) : found.end(1)] = b";"
    return bytes(changed)


def _as_const(found):
    """``using file = open()`` as the grammar knows it, in as many bytes; it reads that as a value given to a name that nothing declares."""
    return b"const".ljust(len(found.group()))


def parse(language, source, load):
    """
    (what [load] gives for the grammar that reads [source] best, its tree), for a file of [language]. A .tsx file is TypeScript
    like another to the server, and which of the two grammars reads a file its text says: ``<T>x`` is a type in one and an element in the other.
    """
    order = ("javascript",) if language == "javascript" else ("tsx", "typescript") if _MARKUP.search(source) else ("typescript", "tsx")
    best = None
    source = _USING.sub(_as_const, source)
    for mend in (bytes, _mended):  # as it is, and only where no grammar reads that in full with the newer forms in older words
        text = mend(source)
        for each in order:
            loaded = load(each)
            tree, wrong = _parsed(loaded[0], loaded, text)
            if best is None or wrong < best[2]:
                best = loaded, tree, wrong
            if not best[2]:
                return best[:2]
    return best[:2]


# ----------------------------------------------------------------------------- the definitions

_VALUES = {"function_expression", "generator_function", "arrow_function"}  # a function written as a value
_WRAPPERS = {"parenthesized_expression", "as_expression", "satisfies_expression", "non_null_expression", "type_assertion"}
_TYPES = {"class_declaration": "class", "abstract_class_declaration": "class", "interface_declaration": "interface", "enum_declaration": "enum",
          "type_alias_declaration": "type", "internal_module": "namespace"}
_NAMED_FUNCTIONS = {"function_declaration", "generator_function_declaration", "function_signature"}
_FIELDS = {"public_field_definition", "field_definition", "property_signature", "required_parameter"}
_METHODS = {"method_definition", "method_signature", "abstract_method_signature"}
_PLAIN = {"property_identifier", "private_property_identifier", "identifier", "type_identifier", "nested_identifier"}


def _text(source, node):
    return source[node.start_byte:node.end_byte].decode("utf-8", "replace")


def _name(source, node):
    """What the identifier [node] is called, a private one without its sign."""
    return _text(source, node).lstrip("#")


def _is(node, field, child):
    """Whether [child] is what [node] has as its [field]."""
    held = node.child_by_field_name(field)
    return held is not None and held.start_byte == child.start_byte and held.end_byte == child.end_byte


def _bare(node):
    """The expression [node] without brackets and without what only says its type."""
    while node is not None and node.type in _WRAPPERS and node.named_children:
        node = node.named_children[-1 if node.type == "type_assertion" else 0]
    return node


def _name_node(node):
    """The node that names the declaration [node], or None for one without a plain name."""
    kind = node.type
    if kind == "assignment_expression":
        left = node.child_by_field_name("left")
        held = left.child_by_field_name("property") if left.type == "member_expression" else None
    else:
        held = node.child_by_field_name({"pair": "key", "field_definition": "property", "required_parameter": "pattern"}.get(kind, "name"))
    return held if held is not None and held.type in _PLAIN else None


def _value_of(node):
    """The value the declaration [node] gives what it names, or None."""
    return _bare(node.child_by_field_name("right" if node.type == "assignment_expression" else "value"))


def _holds_function(node):
    """Whether what the declaration [node] names is a function: by its value, or by the type it is written with."""
    value = _value_of(node)
    if value is not None:
        return value.type in _VALUES
    written = node.child_by_field_name("type")
    held = written.named_children[0] if written is not None and written.type == "type_annotation" and written.named_children else None
    while held is not None and held.type == "parenthesized_type":
        held = held.named_children[0]
    return held is not None and held.type == "function_type"


_IN_A_NAMED = {"object", "pair", "arguments", "call_expression", "new_expression", "arrow_function", "statement_block", "return_statement", "function_declaration",
               "function_expression", *_WRAPPERS}


def _at_the_top(node):
    """Whether the statement around [node] stands at the top of its file or of a namespace."""
    around = node.parent
    for _ in range(MAX_AROUND):
        if around is None or around.type not in ("lexical_declaration", "variable_declaration", "export_statement", "ambient_declaration", "expression_statement", "assignment_expression"):
            break
        around = around.parent
    return around is None or around.type == "program" or around.type == "statement_block" and around.parent.type in ("internal_module", "module", "ambient_declaration")


def _has_a_name(node):
    """Whether the object literal [node] is reached by a name: a constant's, a field's, a function's that gives it back, or one of the exports."""
    given, block = False, False
    for _ in range(MAX_AROUND):
        if node.parent is None:
            break
        inner, node = node, node.parent
        if node.type in ("variable_declarator", "assignment_expression", "public_field_definition", "field_definition"):
            return not given or _at_the_top(node)
        if node.type == "export_statement":
            return True
        if node.type not in _IN_A_NAMED or block and inner.type != "return_statement" and node.type == "statement_block":
            return False
        block = node.type != "statement_block" and (block or node.type == "return_statement")
        given = given or node.type == "arguments"
        if node.type == "function_declaration":
            return True
    return False


def _on_what(source, node):
    """
    (names, is on the prototype) of what the assignment [node] puts a member on, for ``Box.prototype.open = ...``, ``Box.open = ...``,
    and ((), False) for ``exports.open`` and ``module.exports.open``; None for anything else.
    """
    held = node.child_by_field_name("left")
    held = held.child_by_field_name("object") if held.type == "member_expression" else None
    if held is None or not _at_the_top(node):
        return None
    names = _text(source, held).split(".")
    if names in (["exports"], ["module", "exports"]):
        return (), False
    prototype = len(names) == 2 and names[1] == "prototype"
    return (tuple(names[:1]), prototype) if names[0].isidentifier() and (prototype or len(names) == 1) and names[0] != "module" else None


def _member_kind(source, node):
    """The kind of the member, or of the entry of an object, that [node] declares, or None for what is no definition."""
    around = node.parent
    if node.type == "required_parameter":
        return "property"
    if around.type == "object":
        return "method" if (node.type == "method_definition" or _holds_function(node)) and _has_a_name(around) else None
    if around.type == "object_type":
        holder = around.parent
        while holder.type in ("intersection_type", "parenthesized_type", "union_type"):
            holder = holder.parent
        if holder.type != "type_alias_declaration":
            return None
    if node.type in _METHODS:
        return None if _text(source, node.child_by_field_name("name")) == "constructor" else "method"
    return "method" if _holds_function(node) else "property"


def _kind(source, node):
    """What the declaration [node] is, as the tools name it, or None for what is no definition: a local, a constructor, an entry of an object without a name."""
    kind = node.type
    if kind in _TYPES:
        return _TYPES[kind]
    if kind in _NAMED_FUNCTIONS:
        return "function"
    if kind == "function_expression":  # what holds it is the definition, where something does
        return "function" if _bare_parent(node).type not in _HOLD_FUNCTIONS else None
    if kind == "variable_declarator":
        return "function" if _holds_function(node) else "variable" if _at_the_top(node) else None
    if kind == "assignment_expression":
        on = _on_what(source, node) if _holds_function(node) else None
        return None if on is None else "method" if on[0] else "function"
    return _member_kind(source, node)


# What a function that is written as a value is known by.
_HOLD_FUNCTIONS = {"variable_declarator", "assignment_expression", "pair", "public_field_definition", "field_definition"}


def _scope_of(source, node, around):
    """The scope of what the declaration [node] declares, [around] being that of what it stands in."""
    on = _on_what(source, node) if node.type == "assignment_expression" else None
    return on[0][0] if on and on[0] else around


def _does_nothing(node):
    """Whether the definition [node] only says that there is one: a signature, or ``const list: () => void`` in a declaration file."""
    return node.type in _SIGNATURES or node.type == "property_signature" or node.type == "variable_declarator" and node.child_by_field_name("value") is None


def _time_for(source):
    """Until when the file [source] may be read, by its length."""
    return time.monotonic() + READ_S + len(source) / READ_PER_S


def _check(until):
    """Ends the reading of a file whose time is spent, so that the line patterns read it: what stands deep in each other takes far more than its length."""
    if time.monotonic() > until:
        raise TimeoutError


def _unnamed(source, node, scope):
    """The scope of the member [node], which stands in what is called [scope], by what holds it where that has no name: ``default`` for
    ``export default class { … }``, ``class`` for another, ``Box`` for ``Box.prototype = { … }`` and ``app.handlers`` for ``app.handlers = { … }``."""
    body = node.parent
    if body is None or body.type not in ("class_body", "object"):
        return scope
    if body.type == "object":
        outer = _bare_parent(body)
        on = _text(source, outer.child_by_field_name("left")) if outer.type == "assignment_expression" else ""
        if on in ("", "module.exports", "exports"):
            return scope
        if re.fullmatch(r"[\w$]+\.prototype", on):
            return on[: -len(".prototype")]
        put = re.sub(r"^(?:module\.)?exports\.", "", on)  # ``app.handlers = { … }``
        return f"{scope}.{put if re.fullmatch(r'[\w$.]+', put) else 'object'}".lstrip(".")
    outer = _bare_parent(body.parent)
    called = body.parent.child_by_field_name("name") is not None or outer.type in _HOLD_FUNCTIONS
    if called and not (outer.type == "assignment_expression" and _text(source, outer.child_by_field_name("left")) == "module.exports"):
        return scope
    return f"{scope}.{'default' if outer.type == 'export_statement' else 'class'}".lstrip(".")


def _is_optional(node):
    """Whether what has the member [node] may be without it: ``{ list?: List }``."""
    return any(child.type == "?" for child in node.children)


def _holds_an_object(node):
    """Whether [node] is the entry of a named object that is an object itself: ``{ list: { load() {} } }``."""
    return node.type == "pair" and _bare(node.child_by_field_name("value")).type == "object" and _has_a_name(node.parent)


def _tell_exports(symbols, groups):
    """Gives ``exports.save = (x) => save(x)``, or an entry of what a file exports, beside a function of that name a scope, as it is another one."""
    apart = ("assignment_expression", "pair", "method_definition")
    put = [node.type in apart and not symbol["scope"] for symbol, (node, _, _) in zip(symbols, groups)]
    tops = {symbol["name"] for symbol, is_put in zip(symbols, put) if not symbol["scope"] and not is_put}
    for symbol, is_put in zip(symbols, put):
        if is_put and symbol["name"] in tops:
            symbol["scope"] = "exports"


def _declared(source, declared, until=float("inf")):
    """
    ([symbol, ...], [(node, kind, name node), ...], first bytes of the names) of a file's declarations [(first byte, last byte, node,
    is a definition, declares a type), ...] in document order.
    """
    symbols, groups, named = [], [], set()
    open_by = []  # (last byte, scope inside) of each declaration still open
    for start, end, node, definition, _ in declared:
        _check(until)
        while open_by and open_by[-1][0] <= start:
            open_by.pop()
        scope = open_by[-1][1] if open_by else ""
        twice = bool(groups) and groups[-1][0] == node  # ``private readonly store: Store`` is found by either word
        name = _name_node(node) if definition and not twice else None
        kind = _kind(source, node) if name is not None else None
        if kind is None:
            if name is not None and _holds_an_object(node):
                open_by.append((end, f"{scope}.{_name(source, name)}".lstrip(".")))
            continue
        scope, called = _unnamed(source, node, _scope_of(source, node, scope)), _name(source, name)
        symbol = {"name": called, "kind": kind, "line": name.start_point.row + 1, "end": node.end_point.row + 1, "scope": scope, "signature": ""}
        symbol["placed"] = True  # in what holds it, which no line has to tell
        if _does_nothing(node):
            symbol["bodiless"] = True
        symbols.append(symbol)
        groups.append((node, kind, name))
        named.add(name.start_byte)
        open_by.append((end, f"{scope}.{called}".lstrip(".")))
    _tell_exports(symbols, groups)
    return symbols, groups, named


def definitions(source, declared):
    """The symbol dicts of the file [source], whose declarations andcode-files-syntax.py found."""
    return _declared(source, declared, _time_for(source))[0]


# ----------------------------------------------------------------------------- types, as they are written

_OWN = ("none",)  # a type of the language's own: a string, a number, what a template makes
_NONE = {"undefined", "null"}
_PLAIN_VALUES = {"string", "template_string", "number", "regex", "true", "false", "unary_expression", "update_expression"}
_COMPARED = {"==", "===", "!=", "!==", "<", ">", "<=", ">=", "+", "-", "*", "/", "%", "in", "instanceof", "&", "|", "^", "<<", ">>", ">>>", "**"}
MAX_PARTS = 6  # types of a union, or of what a value may be, that are kept
MAX_CHAIN = 8
READ_S, READ_PER_S = 1.0, 100_000  # what the reading of one file may take: seconds, and bytes for each more
MAX_AROUND = 40  # nodes around an object literal in which something is looked for that names it


def _any_of(types):
    """One type of [types], None among them where one is not known."""
    kept = list(dict.fromkeys(types))
    return kept[0] if len(kept) == 1 else ("or", tuple(kept)) if 1 < len(kept) <= MAX_PARTS else None


_MORE = ("more",)  # beside what a list is written with: what is put into it later may be of another type
_OF_ANOTHER = {"member_expression", "subscript_expression"}  # what names a member of something
_EXPORTS = re.compile(rb"\b(?:exports|module)\b")  # in a script that says what it exports by what it runs
SPREAD = "..."  # among the entries of an object: where the last thing is spread in it, whose entries come before those that stand above that
_TAKES_ONE = {"at", "every", "find", "findLast", "flatMap", "forEach", "map", "pop", "shift", "some"}  # methods of a list that give no list like it


class _Types:
    """The types and the values that the nodes of one file write."""

    def __init__(self, source, comments=None):
        self.source = source
        self.comments = comments

    def text(self, node):
        return _text(self.source, node)

    def written(self, node):
        """The type that [node], a type or what stands around one after a colon, writes."""
        if node is None:
            return None
        reads = _WRITTEN.get(node.type)
        return reads(self, node) if reads is not None else None

    def _inner(self, node):
        return self.written(node.named_children[0]) if node.named_children else None

    def _by_name(self, node):
        return "name", self.text(node), (), node.start_byte

    def _generic(self, node):
        name = node.child_by_field_name("name")
        given = node.child_by_field_name("type_arguments")
        said = self.text(name)
        arguments = tuple(self.written(each) for each in given.named_children) if given is not None else ()
        if said in ("Array", "ReadonlyArray", "Set", "ReadonlySet", "Iterable", "ArrayLike") and arguments:
            return "array", arguments[0]
        return "name", said, arguments, name.start_byte

    def _union(self, node):
        parts = []
        for each in node.named_children:
            if self.text(each) not in _NONE:
                held = self.written(each)
                parts += held[1] if held is not None and held[0] == "or" else [held]
        return _any_of(parts) if parts else _OWN

    def _function(self, node):
        given = node.child_by_field_name("return_type") or node.child_by_field_name("type")
        return "fn", self.written(given), self.taken(node)

    def taken(self, node):
        """(type, ...) of what the function, the method or the type of one [node] takes, but for ``this``."""
        held = node.child_by_field_name("parameters")
        rows = []
        for each in held.named_children if held is not None else ():
            pattern = each.child_by_field_name("pattern")
            if self.comments is not None and each.type != "comment":
                rows.append(self.said(_documented(node), ("param", self.text(each.child_by_field_name("left") or each))))
            if each.type in ("required_parameter", "optional_parameter") and pattern is not None and pattern.type != "this":
                typed = self.written(each.child_by_field_name("type"))
                rows.append(("each", typed) if pattern.type == "rest_pattern" and typed is not None else typed)
        return tuple(rows)

    def _of_a_value(self, node):
        held = node.named_children[0] if node.named_children else None
        return self.value(held) if held is not None else None

    def _indexed(self, node):
        inner = node.named_children[-1]
        if inner.type != "literal_type" or not inner.named_children or inner.named_children[0].type != "string":
            return "each", self.written(node.named_children[0])
        return "get", self.written(node.named_children[0]), self.text(inner.named_children[0])[1:-1]

    def _of_a_module(self, node):
        """``import("./list").Item``, which the grammar writes as a value's member."""
        module = self.value(node.child_by_field_name("object"))
        return ("own", module[1], self.text(node.child_by_field_name("property"))) if module is not None and module[0] == "mod" else None

    def value(self, node):
        """The type of the value the expression [node] plainly is."""
        if node is None:
            return None
        if node.type in _PLAIN_VALUES:
            return _OWN
        if node.type in _NONE:
            return None  # what it is given later says it
        reads = _MADE.get(node.type)
        if reads is not None:
            return reads(self, node)
        chain = self.chain(node)
        return ("of", chain, node.start_byte) if "?" not in chain.split(".") else None

    def said(self, node, tag):
        """The type that a comment before [node] gives as [tag], in a file of JavaScript."""
        return self.comments.of(node, tag) if self.comments is not None else None

    def _brackets(self, node):
        said = self.said(node, "type") if node.type == "parenthesized_expression" else None
        return said or (self.value(next((child for child in node.named_children if child.type != "comment"), None)))

    def _cast(self, node):
        types = [child for child in node.named_children if child.type not in ("comment",)]
        if node.type == "type_assertion":
            return self.written(types[0].named_children[0]) if types and types[0].named_children else None
        return self.written(types[1]) if len(types) > 1 else self.value(types[0])  # ``x as const`` is x

    def _made_new(self, node):
        made = node.child_by_field_name("constructor")
        chain = self.chain(made)
        return ("new", chain, made.start_byte) if "?" not in chain.split(".") else None

    def _array(self, node):
        held = [each for each in node.named_children if each.type != "comment"]
        parts = [self.value(each) for each in held[: MAX_PARTS - 1] if each.type != "spread_element"]
        if parts and (len(held) > 1 or not self._is_taken_at_once(node)):
            parts.append(_MORE)
        return "array", _any_of(parts) if parts else None

    def _is_taken_at_once(self, node):
        """Whether nothing but what stands around the list [node] has it, so that nothing is put into it: ``for (const each of [client])``."""
        holder = _bare_parent(node)
        if holder is None or holder.type != "member_expression":
            return holder is not None and holder.type in ("subscript_expression", "for_in_statement")
        return self.text(holder.child_by_field_name("property")) in _TAKES_ONE

    def _awaited(self, node):
        held = self.value(node.named_children[0]) if node.named_children else None
        return ("await", held) if held is not None else None

    def _either(self, node):
        if node.type == "ternary_expression":
            sides = [node.child_by_field_name("consequence"), node.child_by_field_name("alternative")]
        else:
            sign = node.child_by_field_name("operator")
            if sign is not None and self.text(sign) in _COMPARED:
                return _OWN
            sides = [node.child_by_field_name("left"), node.child_by_field_name("right")]
        return _any_of([self.value(side) for side in sides if side is not None and side.type not in _NONE])

    def _called(self, node):
        """What a call gives: a module for ``require("./list")`` and ``import("./list")``, else what its function says."""
        called = node.child_by_field_name("function")
        module = self.required(node)
        if module is not None:
            return "mod", module
        chain = self.chain(node)
        if "?" not in chain.split("."):
            return "of", chain, node.start_byte
        held = self.value(called)
        return ("call", held) if held is not None else None

    def _member(self, node):
        chain = self.chain(node)
        if "?" not in chain.split("."):
            return "of", chain, node.start_byte
        held = self.value(node.child_by_field_name("object"))
        return ("get", held, self.text(node.child_by_field_name("property")).lstrip("#")) if held is not None else None

    def _at(self, node):
        held, index = self.value(node.child_by_field_name("object")), node.child_by_field_name("index")
        if held is None or index is None:
            return None
        return ("get", held, self.text(index)[1:-1]) if index.type == "string" else ("each", held)

    def required(self, node):
        """The module that the call [node] loads, or None."""
        called = node.child_by_field_name("function")
        given = node.child_by_field_name("arguments")
        loads = called is not None and (called.type == "import" or called.type == "identifier" and self.text(called) == "require")
        first = given.named_children[0] if loads and given is not None and given.named_children else None
        return self.text(first)[1:-1] if first is not None and first.type == "string" else None

    def function(self, node):
        """The type of the function [node], by what it says it takes and gives, or by the one value it gives back."""
        said = node.child_by_field_name("return_type")
        said = self.written(said) if said is not None else self.said(_documented(node), "return")
        gives = said if said is not None or node.child_by_field_name("return_type") is not None else self._given_back(node)
        if said is None and gives is not None and any(child.type == "async" for child in node.children):
            gives = ("name", "Promise", (gives,), node.start_byte)
        return "fn", gives, self.taken(node)

    def _given_back(self, node):
        body = node.child_by_field_name("body")
        if body is None or any(child.type == "*" for child in node.children) or node.type.startswith("generator"):
            return None
        if body.type != "statement_block":
            return self.value(body)
        given = [each.named_children[0] for each in _returns(body) if each.named_children]
        return _any_of([self.value(each) for each in given]) if 0 < len(given) <= MAX_PARTS else None

    def chain(self, node):
        """What the expression [node] is, a step at a time from the outermost, as unpacked of andcode-files-syntax.py reads it: names, ``this``,
        ``super``, nothing after a name that is called, ``?`` for what no declaration tells."""
        steps = []
        while len(steps) < MAX_CHAIN:
            kind = node.type
            if kind in ("identifier", "this", "super", "type_identifier"):
                steps.append(self.text(node))
                break
            if kind in ("member_expression", "nested_identifier"):
                steps.append(self.text(node.child_by_field_name("property")).lstrip("#"))
                node = node.child_by_field_name("object")
            elif kind == "call_expression" and self.required(node) is None:
                steps.append("")
                node = node.child_by_field_name("function")
            elif kind in ("parenthesized_expression", "non_null_expression", "instantiation_expression") and node.named_children:
                node = node.named_children[0]
            else:
                steps.append("?")
                break
        else:
            steps.append("?")
        return ".".join(reversed(steps))


def _documented(function):
    """The declaration that the comment of [function] stands before: what holds a function that is written as a value, or itself."""
    if function.type not in _VALUES:
        return function
    holder = _bare_parent(function)
    return holder if holder is not None and holder.type in ("variable_declarator", "assignment_expression", "pair", "field_definition", "export_statement") else function


def _returns(body):
    """The return statements of a function's [body], but for those of the functions in it."""
    found, todo = [], [body]
    while todo:
        node = todo.pop()
        if node.type == "return_statement":
            found.append(node)
        elif node.type.endswith(("statement", "block", "clause", "body", "case", "default")):
            todo += node.named_children
    return found


_WRITTEN = {
    "type_annotation": _Types._inner, "parenthesized_type": _Types._inner, "readonly_type": _Types._inner, "constraint": _Types._inner,
    "default_type": _Types._inner, "optional_type": _Types._inner, "type_identifier": _Types._by_name, "nested_type_identifier": _Types._by_name,
    "generic_type": _Types._generic, "union_type": _Types._union, "intersection_type": lambda types, node: ("and", tuple(map(types.written, node.named_children))),
    "function_type": _Types._function, "constructor_type": lambda types, node: ("make", types.written(node.child_by_field_name("type"))),
    "object_type": lambda _, node: ("lit", node.start_byte), "array_type": lambda types, node: ("array", types._inner(node)),
    "tuple_type": lambda *_: ("array", None), "predefined_type": lambda types, node: None if types.text(node) in ("any", "unknown", "object") else _OWN,
    "literal_type": lambda *_: _OWN, "template_literal_type": lambda *_: _OWN, "type_query": _Types._of_a_value, "lookup_type": _Types._indexed,
    "this_type": lambda _, node: ("of", "this", node.start_byte), "member_expression": _Types._of_a_module,
    "index_type_query": lambda *_: _OWN, "type_predicate_annotation": lambda *_: _OWN, "asserts_annotation": lambda *_: _OWN,
}
_MADE = {
    "parenthesized_expression": _Types._brackets, "non_null_expression": _Types._brackets, "as_expression": _Types._cast,
    "satisfies_expression": lambda types, node: types.value(node.named_children[0]), "type_assertion": _Types._cast,
    "new_expression": _Types._made_new, "object": lambda _, node: ("lit", node.start_byte), "array": _Types._array,
    "await_expression": _Types._awaited, "ternary_expression": _Types._either, "binary_expression": _Types._either,
    "call_expression": _Types._called, "member_expression": _Types._member, "subscript_expression": _Types._at,
    "assignment_expression": lambda types, node: types.value(node.child_by_field_name("right")),
    "arrow_function": _Types.function, "function_expression": _Types.function, "generator_function": _Types.function,
    "class": lambda _, node: ("self", node.start_byte, True), "jsx_element": lambda *_: _OWN, "jsx_self_closing_element": lambda *_: _OWN,
}


# ----------------------------------------------------------------------------- types in the comments of JavaScript

_TAG = re.compile(r"@(type|typedef|param|returns?|this)\s*\{")
_TYPE_NAME = re.compile(r"\s*\[?([A-Za-z_$][\w$]*)")
_FROM_A_MODULE = re.compile(r"import\(\s*['\"]([^'\"]+)['\"]\s*\)\.([\w$]+)$")
_IN_ANGLES = re.compile(r"<.*>$", re.S)
_PLAIN_TYPES = {"string", "number", "boolean", "void", "never", "bigint", "symbol", "String", "Number", "Boolean"}


def _in_braces(text, opened):
    """What stands between the brace at [opened] of [text] and the one that closes it."""
    depth = 0
    for at in range(opened, len(text)):
        depth += (text[at] == "{") - (text[at] == "}")
        if not depth:
            return text[opened + 1 : at]
    return ""


def _parts_of(text):
    """The sides of the union [text], ``A<B | C> | D``."""
    parts, depth = [""], 0
    for sign in text:
        depth += (sign in "<({[") - (sign in ">)}]")
        if sign == "|" and not depth:
            parts.append("")
        else:
            parts[-1] += sign
    return [part.strip() for part in parts]


def _said_type(text, at):
    """The type that a comment at the byte [at] writes as [text]; None for one that is more than a name."""
    parts = [part for part in _parts_of(text.strip().lstrip("?!")) if part not in _NONE and part]
    if len(parts) != 1:
        return _any_of([_said_type(part, at) for part in parts]) if parts else _OWN
    said = parts[0].strip("()") if parts[0].startswith("(") and "=>" not in parts[0] else parts[0]
    if said.endswith("[]"):
        return "array", _said_type(said[:-2], at)
    if said.startswith("Array<"):
        return "array", _said_type(said[6:-1], at)
    said = _IN_ANGLES.sub("", said)
    module = _FROM_A_MODULE.match(said)
    if module:
        return "own", module.group(1), module.group(2)
    if said in _PLAIN_TYPES:
        return _OWN
    return ("name", said, (), at) if re.fullmatch(r"[A-Za-z_$][\w$.]*", said) and said not in ("any", "unknown", "object", "Object", "Function") else None


def _comment_before(node):
    """The comment that documents what the declaration [node] declares, or None."""
    while node.parent is not None and node.parent.type in ("variable_declaration", "lexical_declaration", "export_statement", "expression_statement"):
        node = node.parent
    before = node.prev_sibling
    return before if before is not None and before.type == "comment" else None


class _Comments:
    """The types that the comments of a JavaScript file write: ``@type``, ``@param``, ``@returns`` and ``@typedef``."""

    def __init__(self, source):
        self.source = source
        self.known = {}  # the first byte of a comment -> {the tag: a type, ("param", name): a type}

    def of(self, node, tag):
        """The type that the comment before the declaration, or the brackets, [node] gives as [tag]; None without one."""
        comment = _comment_before(node)
        return self.tags(comment).get(tag) if comment is not None else None

    def tags(self, comment):
        at = comment.start_byte
        if at not in self.known:
            said, text = {}, _text(self.source, comment)
            for tag in _TAG.finditer(text) if text.startswith("/**") else ():
                written = _in_braces(text, tag.end() - 1)
                name = _TYPE_NAME.match(text, tag.end() + len(written) + 1)
                key = tag.group(1).rstrip("s") if tag.group(1).startswith("return") else tag.group(1)
                said[(key, name.group(1)) if key in ("param", "typedef") and name else key] = _said_type(written, at)
            self.known[at] = said
        return self.known[at]


# ----------------------------------------------------------------------------- the reading

_BLOCKS = {"statement_block", "program", "for_statement", "for_in_statement", "switch_body", "catch_clause", "class_static_block"}
_WHOLE_FUNCTION = {*_FUNCTIONS, *_SIGNATURES, "function_type", "constructor_type", "call_signature", "construct_signature", "program", "class_static_block"}
_HAS_PARAMETERS = {*_WHOLE_FUNCTION, *_TYPES, "class"} - {"program", "class_static_block"}
_PATTERNS = {"object_pattern", "array_pattern", "pair_pattern", "assignment_pattern", "object_assignment_pattern", "rest_pattern"}
_UNNAMED = {"call_signature": "()", "construct_signature": "new", "index_signature": "[]"}  # what an interface has without a name, and what it is kept as
_VALUE, _TYPE, _BOTH = "v", "t", "b"
_SPACES = {"interface": _TYPE, "type": _TYPE, "class": _BOTH, "enum": _BOTH, "namespace": _BOTH}
_FAR = 1 << 40


def _around(node, kinds):
    """The innermost node of one of [kinds] around [node], or None."""
    node = node.parent
    while node is not None and node.type not in kinds:
        node = node.parent
    return node


class _Reader(_Types):
    """The reading of one file, a table at a time (see reading)."""

    def __init__(self, source, groups, named, comments, until):
        super().__init__(source, comments)
        self.until = until
        self.named = named
        self.uses = []  # (name, first byte, kind, what stands before it)
        self.bound = []  # (name, space, first byte, last byte, what it is, where, or which import)
        self.types = {}  # the first byte of a declaration, of a member's or of a local's name -> its type
        self.has = {}  # the first byte of a class, an interface or an object -> {name: [(where it is declared, is static), ...]}
        self.on = {}  # ... -> (what it stands on, or is expected to be; the objects that are spread in it)
        self.before = {}  # the first byte of a use -> the type of what stands before it, where the names before it do not say it
        self.assigned = []  # (the name, or the member of ``this``, that the file gives a value later, that value)
        self.added = []  # (first byte, last byte) of each ``declare global`` and ``declare module``
        self.imports = []  # (module, what of it), "*" for all and "=" for what it is as a whole
        self.exports = []  # (name, how, what): "at" a place, "by" a name here, "of" (module, name), "is" a type
        self.moved = []  # where an object is written that is all of a module: ``module.exports = { … }``, ``export default { … }``
        self.optional = []  # the first byte of each member that an object may be without
        self.stars = []  # the modules whose exports are handed on
        self.locals = []
        self.definitions = {node.start_byte: kind for node, kind, _ in groups}
        for node, kind, name in groups:
            _check(until)
            self._define(node, kind, name)

    def take_all(self, captured, assigned):
        """Takes each node that the query [captured], and what the file puts on something ([assigned])."""
        for name, take in (("comment", self.take_comment), ("type", self.take_type), ("object", self.take_object), ("function", self.take_function), ("import", self.take_import),
                           ("export", self.take_export), ("id", self.take_name), ("key", self.take_key)):
            for node in captured.get(name, ()):
                _check(self.until)
                take(node)
        for node in assigned:
            _check(self.until)
            self.take_assignment(node)
        for node in captured.get("added", ()):
            self.added.append((node.start_byte, node.end_byte))
        for node in captured.get("given", ()):
            _check(self.until)
            self.take_later_value(node)
        if self.comments is not None:
            self._take_what_is_put(captured.get("put", ()))
        for node in captured.get("assigned", ()):
            self._take_assigned(node)

    # what a declaration makes known

    def _bind(self, name, space, around, what, where):
        first, last = (around.start_byte, around.end_byte) if around is not None and around.type != "program" else (0, _FAR)
        self.bound.append((name, space, first, last, what, where))

    def _define(self, node, kind, name):
        """Takes the definition [node], of the [kind] and with the [name] node, for what it is: a name of its block, or a member."""
        at, called = node.start_byte, _name(self.source, name)
        self.types[at] = self._declared_type(node, kind)
        if node.type == "assignment_expression":
            self._put_on(node, called)
        elif node.type not in _METHODS and node.type not in _FIELDS and node.type != "pair":
            self._bind(called, _SPACES.get(kind, _VALUE), self._home(node), "at", at)

    @staticmethod
    def _home(node):
        """The block that a declaration [node] is known in: ``var`` in all of its function, a function that is a value in itself alone."""
        if node.type == "function_expression":
            return node
        var = node.type == "variable_declarator" and node.parent.type == "variable_declaration"
        return _around(node, _WHOLE_FUNCTION if var else _BLOCKS)

    def _put_on(self, node, called):
        names, prototype = _on_what(self.source, node)
        if names:
            self.has.setdefault(names[0], {}).setdefault(called, []).append((node.start_byte, not prototype))
        else:
            self.exports.append((called, "at", node.start_byte))

    def _declared_type(self, node, kind):
        """The type of what the declaration [node] names: a function's, a value's, or what a type stands for."""
        if node.type == "type_alias_declaration":
            return self.written(node.child_by_field_name("value"))
        if kind in _TYPES.values():
            return "self", node.start_byte, True
        return self.type_of(node)

    def type_of(self, node):
        """The type of the value, the member or the function that [node] declares."""
        if node.type in _FUNCTIONS or node.type in _SIGNATURES:
            made = self.function(node)
            return made[1] if any(child.type == "get" for child in node.children) else made
        said = self.written(node.child_by_field_name("type")) or self.said(node, "type")
        return said if said is not None else self.value(node.child_by_field_name("right" if node.type == "assignment_expression" else "value"))

    # what a type or an object has

    def take_type(self, node):
        """Takes the class, the interface or the enum [node]: its members, what it stands on, and what ``this`` is in it."""
        at, body = node.start_byte, node.child_by_field_name("body")
        members = self.has.setdefault(at, {})
        for each in body.named_children if body is not None else ():
            self._take_member(members, each)
        stands = [self._stood_on(each) for each in _heritage(node)]
        self.on[at] = tuple(stands), ()
        if node.type != "enum_declaration" and body is not None:
            self._bind_this(body, ("self", at, False), ("super", at, False))
        name = node.child_by_field_name("name")
        if node.type == "class" and name is not None:
            self.types[name.start_byte] = "self", at, True
            self._bind(self.text(name), _BOTH, node, "local", name.start_byte)

    def _stood_on(self, node):
        if node.type in ("identifier", "member_expression"):
            return "make", self.value(node)
        return self.written(node) or (self.value(node) and ("make", self.value(node)))

    def _take_member(self, members, node):
        kind = node.type
        if kind in _UNNAMED:
            members.setdefault(_UNNAMED[kind], []).append((node.start_byte, False))
            self.types[node.start_byte] = self._function(node) if kind == "call_signature" else self.written(node.child_by_field_name("type"))
            return
        if kind in ("property_identifier", "enum_assignment"):  # an entry of an enum
            self.types.setdefault(node.start_byte, _OWN)
            members.setdefault(self.text(node.child_by_field_name("name") or node), []).append((node.start_byte, True))
            return
        name = _name_node(node) if kind in _METHODS or kind in _FIELDS or kind == "pair" else None
        if name is None:
            return
        static = any(child.type == "static" for child in node.children)
        self.optional += [node.start_byte] * _is_optional(node)
        self.types.setdefault(node.start_byte, self.type_of(node))
        members.setdefault(_name(self.source, name), []).append((node.start_byte, static))
        if kind == "method_definition" and self.text(name) == "constructor":
            self._take_properties(members, node)
        if static and node.child_by_field_name("body") is not None:
            holder = _around(node, {*_TYPES, "class"}).start_byte
            self._bind_this(node, ("self", holder, True), ("super", holder, True))

    def _take_properties(self, members, constructor):
        """The parameters of a [constructor] that are fields as well: ``constructor(private store: Store)``."""
        for each in constructor.child_by_field_name("parameters").named_children:
            pattern = each.child_by_field_name("pattern")
            if any(child.type in ("accessibility_modifier", "readonly", "override_modifier") for child in each.children) and pattern is not None:
                self.types[each.start_byte] = self.written(each.child_by_field_name("type"))
                members.setdefault(self.text(pattern), []).append((each.start_byte, False))

    def take_object(self, node):
        """Takes the object literal or the object type [node]: its entries, and what it is expected to be."""
        members, spread = self.has.setdefault(node.start_byte, {}), []
        for each in node.named_children:
            if each.type == "shorthand_property_identifier":
                self.types[each.start_byte] = "of", self.text(each), each.start_byte
                members.setdefault(self.text(each), []).append((each.start_byte, False))
            if each.type == "spread_element":
                spread.append(self.value(each.named_children[0]) if each.named_children else None)
                members[SPREAD] = [(each.start_byte, False)]
            self._take_member(members, each)
        expected = self.expected(node) if node.type == "object" else None
        self.on[node.start_byte] = ((expected,) if expected is not None else ()), tuple(spread)
        if node.type == "object":
            self.objects_this(node)

    def objects_this(self, node):
        """What ``this`` is in the functions that the object [node] holds."""
        for each in node.named_children:
            held = each if each.type == "method_definition" else _bare(each.child_by_field_name("value")) if each.type == "pair" else None
            if held is not None and held.type in ("method_definition", "function_expression"):
                self._bind_this(held, ("lit", node.start_byte), None)

    def _bind_this(self, around, this, above):
        """Says what ``this`` and ``super`` are in [around]; a place in it, that no name starts at, stands for each."""
        for name, typed, at in (("this", this, -2 * around.start_byte - 1), ("super", above, -2 * around.start_byte - 2)):
            self.types[at] = typed
            self._bind(name, _VALUE, around, "local", at)

    def take_function(self, node):
        """What ``this`` is in the function [node], where that is one of its own: nothing says it but a parameter called so."""
        if node.type in ("arrow_function", "method_definition"):
            return
        held = _bare_parent(node)
        if held.type in ("pair", "public_field_definition", "field_definition"):
            return
        said = None
        parameters = node.child_by_field_name("parameters")
        for each in parameters.named_children[:1] if parameters is not None else ():
            pattern = each.child_by_field_name("pattern")
            if pattern is not None and pattern.type == "this":
                said = self.written(each.child_by_field_name("type"))
        on = _on_what(self.source, held) if held.type == "assignment_expression" else None
        if said is None and on and on[0]:
            said = ("new" if on[1] else "of"), on[0][0], node.start_byte
        elif said is None and node.type == "function_declaration" and node.child_by_field_name("name") is not None:
            said = "made", self.text(node.child_by_field_name("name")), node.start_byte
        self._bind_this(node, said, None)

    # what a value is expected to be where it stands

    def expected(self, node, deep=0):
        """The type that what stands around the expression [node] asks of it, or None."""
        outer = node.parent
        asks = _EXPECTED.get(outer.type) if outer is not None and deep < MAX_CHAIN else None
        return asks(self, node, outer, deep) if asks is not None else None

    def _asked_around(self, node, outer, deep):
        if outer.type == "binary_expression" and self.text(outer.child_by_field_name("operator")) not in ("||", "??"):
            return None
        return self.expected(outer, deep + 1) if not _is(outer, "condition", node) else None

    def _asked_by_type(self, node, outer, _):
        return (self.written(outer.child_by_field_name("type")) or self.said(outer, "type")) if _is(outer, "value", node) else None

    def _asked_by_cast(self, _, outer, deep):
        return self.written(outer.named_children[1]) if len(outer.named_children) > 1 else self.expected(outer, deep + 1)

    def _asked_by_call(self, node, outer, _):
        call = outer.parent
        called = call.child_by_field_name("function") or call.child_by_field_name("constructor")
        held = self.value(called) if called is not None else None
        if held is None:
            return None
        given = [each for each in outer.named_children if each.type != "comment"]
        return "arg", ("built", held) if call.type == "new_expression" else held, next((at for at, each in enumerate(given) if each == node), 0)

    def _asked_by_entry(self, node, outer, deep):
        name = _name_node(outer)
        held = self.expected(outer.parent, deep + 1) if name is not None and _is(outer, "value", node) else None
        return ("get", held, _name(self.source, name)) if held is not None else None

    def _asked_by_function(self, node, outer, deep):
        function = outer if outer.type == "arrow_function" else _around(outer, _FUNCTIONS)
        if function is None or function.type == "arrow_function" and outer == function and not _is(outer, "body", node):
            return None
        said = function.child_by_field_name("return_type")
        if said is not None:
            return self.written(said)
        held = self.expected(function, deep + 1)
        return ("call", held) if held is not None else None

    def _asked_by_target(self, node, outer, _):
        return self.value(outer.child_by_field_name("left")) if _is(outer, "right", node) else None

    def _asked_by_attribute(self, _, outer, __):
        attribute = outer.parent if outer.type == "jsx_expression" else outer
        return self.attribute(attribute) if attribute.type == "jsx_attribute" else None

    def attribute(self, node):
        """The type of the attribute [node] of an element: what its component says of it."""
        held = self.component(node.parent)
        return ("get", held, self.text(node.named_children[0])) if held is not None else None

    def component(self, element):
        """The type of what the component of [element] is given, or None for an element of the page's own."""
        name = element.child_by_field_name("name")
        held = self.value(name) if name is not None and not _is_plain_element(self.text(name)) else None
        return ("arg", held, 0) if held is not None else None

    # the names

    def take_name(self, node):
        """Takes the identifier [node]: what it declares, or what it is a use of."""
        if node.start_byte in self.named:
            return
        reads = _READ.get(node.type, _Reader._plain)
        reads(self, node, node.parent)

    def use(self, node, kind, before="", typed=None):
        """Adds the use [node], of the [kind], with the names [before] it; [typed] is what stands before it where they do not say it."""
        at = node.start_byte + (node.type == "private_property_identifier")
        self.uses.append((_name(self.source, node), at, kind, before))
        if typed is not None:
            self.before[at] = typed

    def _plain(self, node, outer):
        reads = _PLACES.get(outer.type)
        if reads is None or not reads(self, node, outer):
            self.use(node, "v")

    def _named_value(self, node, outer):
        """A name that the variable_declarator [outer] declares; one that a module is required by is an import."""
        if not _is(outer, "name", node):
            return False
        value = outer.child_by_field_name("value")
        module = self.required(value) if value is not None and value.type == "call_expression" else None
        if module is not None:
            self._import(self.text(node), module, "=", self._home(outer))
        else:
            self._local(node, self._home(outer), self.type_of(outer))
        return True

    def _import(self, name, module, what, around=None, how="import"):
        self.bound.append((name, _BOTH, around.start_byte if around is not None and around.type != "program" else 0,
                           around.end_byte if around is not None and around.type != "program" else _FAR, how, len(self.imports)))
        self.imports.append((module, what))

    def _local(self, node, around, typed, space=_VALUE):
        at = node.start_byte
        self.types[at] = typed
        self._bind(self.text(node), space, around, "local", at)
        if space == _VALUE:
            first, last = self.bound[-1][2:4]
            self.locals.append((self.text(node), _simple(typed), max(first, 0), last, "f" if typed is None or typed[0] in ("fn", "arg") else ""))

    def _in_pattern(self, node, outer):
        """A name in a pattern: what a declaration takes out of a value, or what an assignment puts a part of one in."""
        if outer.type in ("assignment_pattern", "object_assignment_pattern") and _is(outer, "right", node):
            return False
        around, steps = self._path_to(node, outer)
        holder, short = around.parent, node.type == "shorthand_property_identifier_pattern"
        typed = self._pattern_type(around, holder)
        if short:
            self.use(node, "r", "?", ("taken", _down(typed, steps[:-1])))
        if holder.type in ("assignment_expression", "arguments") or holder.type == "for_in_statement" and holder.child_by_field_name("kind") is None:
            if not short:
                self.use(node, "v")
            return True
        home = self._home(holder) if holder.type == "variable_declarator" else self._where(holder)
        module = self._module_of(holder) if len(steps) == 1 and steps[0][0] == "get" else None
        if module is not None:
            awaited = holder.child_by_field_name("value").type == "await_expression"  # ``require`` brings the name in as an import does
            self._import(self.text(node), module, steps[0][1], home, "taken" if awaited else "import")
        else:
            self._local(node, home, _down(typed, steps))
        return True

    def _path_to(self, node, outer):
        """(the whole pattern around [node], which stands in [outer], [the steps from the value it takes apart to the part that is node])."""
        path = [self._step_to(node, outer)] if node is not outer else []
        while outer.parent is not None and outer.parent.type in _PATTERNS:
            path.append(self._step_to(outer, outer.parent))
            outer = outer.parent
        return outer, [step for step in reversed(path) if step is not None]

    def _module_of(self, holder):
        value = holder.child_by_field_name("value") if holder.type == "variable_declarator" else None
        value = value.named_children[0] if value is not None and value.type == "await_expression" and value.named_children else value
        return self.required(value) if value is not None and value.type == "call_expression" else None

    def _step_to(self, node, outer):
        """What part of the value that the pattern [outer] takes [node] is: ("get", name), ("each",) or None for all of it."""
        kind = outer.type
        if kind == "object_pattern":
            return ("get", self.text(node)) if node.type == "shorthand_property_identifier_pattern" else None
        if kind == "pair_pattern":
            key = outer.child_by_field_name("key")
            return ("get", self.text(key)) if key.type == "property_identifier" else ("each",)
        if kind == "object_assignment_pattern":
            return ("get", self.text(node)) if node.type == "shorthand_property_identifier_pattern" else None
        return ("each",) if kind == "array_pattern" else ("rest",) if kind == "rest_pattern" else None

    def _pattern_type(self, pattern, holder):
        """The type of the value that the whole [pattern] of [holder] takes apart."""
        if holder.type == "variable_declarator":
            return self.type_of(holder)
        if holder.type == "for_in_statement":
            return self._each_of(holder)
        if holder.type == "assignment_expression":
            return self.value(holder.child_by_field_name("right"))
        return self._parameter_type(pattern, holder)

    def _each_of(self, loop):
        over = self.value(loop.child_by_field_name("right"))
        if any(child.type == "in" for child in loop.children):
            return _OWN
        return ("each", over) if over is not None else None

    def _where(self, holder):
        """The part of the file that what [holder] declares is known in."""
        if holder.type in ("catch_clause", "for_in_statement", "arrow_function"):
            return holder
        return _around(holder, _HAS_PARAMETERS)

    def _parameter_type(self, node, holder):
        """The type of the parameter that [node] is, or is the pattern of; [holder] is what stands around it."""
        if holder.type == "catch_clause":
            return None
        said = self.written(holder.child_by_field_name("type"))
        if said is not None:
            return said
        made = self._said_of_a_parameter(node, holder) or self.value(holder.child_by_field_name("value"))
        if made is not None or holder.type not in ("required_parameter", "optional_parameter", "formal_parameters", "arrow_function"):
            return made
        function = holder if holder.type == "arrow_function" else _around(holder, _HAS_PARAMETERS) if holder.type != "formal_parameters" else holder.parent
        asked = self.expected(function) if function is not None and function.type in _VALUES else None
        return self._asked_of_a_place(function, asked, node if holder.type == "formal_parameters" else holder) if asked is not None else None

    @staticmethod
    def _asked_of_a_place(function, asked, place):
        """The type of the parameter [place] of the [function], which is given to what wants one of the type [asked]."""
        listed = function.child_by_field_name("parameters")
        given = [each for each in listed.named_children if each.type != "comment"] if listed is not None else []
        return "arg", asked, next((at for at, each in enumerate(given) if each.start_byte == place.start_byte), 0)

    def _said_of_a_parameter(self, node, holder):
        if self.comments is None:
            return None
        function = holder if holder.type == "arrow_function" else holder.parent
        name = node.child_by_field_name("left") if node.type == "assignment_pattern" else node
        return self.said(_documented(function), ("param", self.text(name))) if function is not None and function.type in _FUNCTIONS else None

    def take_comment(self, node):
        """Takes the types that the comment [node] gives a name: ``@typedef {import("./list").Item} Item``."""
        for tag, typed in self.comments.tags(node).items():
            if isinstance(tag, tuple) and tag[0] == "typedef":
                self.types[node.start_byte] = typed
                self._bind(tag[1], _TYPE, None, "alias", node.start_byte)

    def _parameter(self, node, outer):
        if outer.type == "required_parameter" or outer.type == "optional_parameter":
            if not _is(outer, "pattern", node):
                return _is(outer, "name", node)  # one of a tuple: ``[from: number]``
        if outer.type == "arrow_function" and not _is(outer, "parameter", node):
            return False
        self._local(node, self._where(outer), self._parameter_type(node, outer))
        return True

    def _caught(self, node, outer):
        if not _is(outer, "parameter", node):
            return False
        self._local(node, outer, None)
        return True

    def _looped(self, node, outer):
        if not _is(outer, "left", node) or outer.child_by_field_name("kind") is None:
            return False
        self._local(node, outer, self._each_of(outer))
        return True

    def _own_function(self, node, outer):
        """The name of a function written as a value, known in that function alone."""
        if _is(outer, "name", node):
            self._local(node, outer, self.function(outer))
        return _is(outer, "name", node)

    def _called_by_name(self, node, outer):
        if not (_is(outer, "function", node) or _is(outer, "constructor", node) or outer.type == "decorator"):
            return False
        self.use(node, "c")
        return True

    def _element(self, node, outer):
        if not _is_plain_element(self.text(node)):
            self.use(node, "v" if outer.type == "jsx_closing_element" else "c")
        return True

    @staticmethod
    def _nothing(*_):
        return True

    def _property(self, node, outer):
        reads = _MEMBERS.get(outer.type)
        if reads is not None:
            reads(self, node, outer)

    def _member_use(self, node, outer):
        held, around = outer.child_by_field_name("object"), _bare_parent(outer)
        called = around.type in ("call_expression", "new_expression", "decorator") and _around_is(around, outer) or around.type in ("jsx_opening_element", "jsx_self_closing_element")
        before = self.chain(held)
        self.use(node, "m" if called else "r", before, self.value(held) if "?" in before.split(".") else None)

    def _entry(self, node, outer):
        """The key of an entry of an object: a use of what the object is expected to have."""
        if outer.parent.type == "object":
            self.use(node, "r", "?", ("asked", self.expected(outer.parent)))

    def _taken_out(self, node, outer):
        """The key of ``{ key: name }`` where a declaration takes that out of a value."""
        around, steps = self._path_to(outer, outer)
        self.use(node, "r", "?", ("taken", _down(self._pattern_type(around, around.parent), steps)))

    def _attribute(self, node, outer):
        self.use(node, "r", "?", ("taken", self.component(outer.parent)))

    def _short(self, node, outer):
        """``{ name }``: a use of the value called so, and of what the object is expected to have."""
        self.use(node, "v")
        self.before[node.start_byte] = "asked", self.expected(outer)

    def take_key(self, node):
        """Takes the text in ``value["key"]`` or in a type (``Pick<Item, "key">``) for a use of the member it names."""
        around = node.parent.parent
        name = self.text(node)
        if name.isidentifier():
            held = around.child_by_field_name("object") if around.type == "subscript_expression" else None
            self.use(node, "r", "?", ("taken", self.value(held) if held is not None else None))

    def _type_name(self, node, outer):
        """A name of a type: what a type parameter or ``infer`` declares, or a use."""
        kind = outer.type
        if kind in ("type_parameter", "infer_type", "mapped_type_clause") and node == outer.named_children[0]:
            holder = _around(outer, {"type_parameter": _HAS_PARAMETERS, "infer_type": {"conditional_type"}, "mapped_type_clause": {"object_type"}}[kind])
            limit = outer.child_by_field_name("constraint") if kind == "type_parameter" else None
            self._local(node, holder, self.written(limit), _TYPE)
        elif kind == "nested_type_identifier":
            self.use(node, "t", self.chain(outer.child_by_field_name("module")))
        elif kind != "class":
            self.use(node, "t")

    # what the file imports and exports

    def take_import(self, node):
        if node.type == "import_alias":  # ``import Item = Lists.Item``
            name, held = node.named_children[0], node.named_children[1]
            self.types[name.start_byte] = "of", self.chain(held), held.start_byte
            self._bind(self.text(name), _BOTH, _around(node, _BLOCKS), "alias", name.start_byte)
            return
        source = node.child_by_field_name("source")
        for clause in node.named_children:
            if clause.type == "import_require_clause":
                self._import(self.text(clause.named_children[0]), self._module(clause.child_by_field_name("source")), "=")
            elif clause.type == "import_clause" and source is not None:
                self._take_clause(clause, self._module(source))

    def _module(self, node):
        return self.text(node)[1:-1]

    def _take_clause(self, clause, module):
        for each in clause.named_children:
            if each.type == "identifier":
                self._import(self.text(each), module, "default")
            elif each.type == "namespace_import":
                self._import(self.text(each.named_children[0]), module, "*")
            elif each.type == "named_imports":
                for one in each.named_children:
                    self._take_specifier(one, module)

    def _take_specifier(self, one, module):
        name, alias = one.child_by_field_name("name"), one.child_by_field_name("alias")
        if name is not None:
            self._import(self.text(alias or name), module, self.text(name).strip("'\""))

    def take_export(self, node):
        """Takes the export_statement [node], at the top of the file: by name, by a declaration, as the default, or another module's."""
        if node.parent.type != "program":
            return
        source, declared, value = (node.child_by_field_name(field) for field in ("source", "declaration", "value"))
        default = any(child.type == "default" for child in node.children)
        if source is not None:
            self._hand_on(node, self._module(source))
        elif declared is not None:
            self._export_declared(declared, default)
        elif value is not None:
            self.exports.append(("default", *self._exported(value)))
            self.moved.append(_bare(value).start_byte)
        else:
            self._export_named(node)

    def _hand_on(self, node, module):
        named = [child for child in node.named_children if child.type in ("export_clause", "namespace_export")]
        if not named:
            self.stars.append(module)
        for each in named:
            if each.type == "namespace_export":
                self.exports.append((self.text(each.named_children[0]), "of", (module, "*")))
                continue
            for name, alias in _renamed_in(each):
                self.exports.append((self.text(alias or name), "of", (module, self.text(name))))

    def _export_named(self, node):
        for each in node.named_children:
            if each.type == "identifier" and any(child.type == "=" for child in node.children):
                self.exports.append(("=", "by", self.text(each)))
            for name, alias in _renamed_in(each) if each.type == "export_clause" else ():
                self.exports.append((self.text(alias or name), "by", self.text(name)))

    def _export_declared(self, node, default):
        if node.type == "ambient_declaration" and node.named_children:
            node = node.named_children[0]
        held = [child for child in node.named_children if child.type == "variable_declarator"] if node.type in ("lexical_declaration", "variable_declaration") else [node]
        for each in held:
            name = each.child_by_field_name("name")
            if each.start_byte in self.definitions and name is not None:
                self.exports.append(("default" if default else self.text(name), "at", each.start_byte))
            elif default:
                self.exports.append(("default", "is", self.value(each) if each.type not in _TYPES else ("self", each.start_byte, True)))
            elif name is not None:
                self.exports += [(self.text(one), "by", self.text(one)) for one in _names_in(name)]

    def _exported(self, value):
        """(how, what) of the [value] that a file exports as one."""
        value = _bare(value)
        return ("by", self.text(value)) if value.type == "identifier" else ("is", self.value(value))

    def take_assignment(self, node):
        """Takes ``module.exports = ...`` and ``exports.name = ...`` where [node] is one, and what else a script puts on a function."""
        left, right = node.child_by_field_name("left"), _bare(node.child_by_field_name("right"))
        for _ in range(MAX_AROUND):  # ``exports.save = exports.store = save``
            right = _bare(right.child_by_field_name("right")) if right.type == "assignment_expression" else right
        if node.start_byte in self.definitions or left.type != "member_expression" or not _at_the_top(node):
            return
        if self.text(left) == "module.exports":
            self.exports.append(("=", *self._exported(right)))
            self.moved.append(right.start_byte)
            for each in right.named_children if right.type == "object" else ():
                self._export_entry(each)
            return
        on = _on_what(self.source, node)
        if on is None:
            return
        name = self.text(left.child_by_field_name("property"))
        if not on[0]:
            self.exports.append((name, *self._exported(right)))
        else:
            self.types[node.start_byte] = self.value(right)
            self.has.setdefault(on[0][0], {}).setdefault(name, []).append((node.start_byte, not on[1]))

    def _bound_at(self, name, at):
        """The innermost row of what [name] is bound to at the byte [at], or None."""
        rows = [row for row in self.bound if row[0] == name and row[2] <= at < row[3] and row[1] != _TYPE]
        return min(rows, key=lambda row: row[3] - row[2], default=None)

    def take_later_value(self, node):
        """Takes the assignment [node] for one more thing that the value it is given to may be: ``client = new Client()``, ``this.client = new Client()``. Of
        what is said to be of a type it says nothing, nor, but in JavaScript, of what was made of one."""
        left, right = node.child_by_field_name("left"), node.child_by_field_name("right")
        if left.type == "identifier":
            places = self._places_of(left)
        else:
            places = self._own_places(left, node)
        made = self._later_value(right) if places else None
        for place in places if made is not None else ():
            before = self.types.get(place)
            if before is None or self.comments is not None and before != made:
                self.types[place] = _any_of([*(before[1] if before is not None and before[0] == "or" else [before] if before is not None else []), made])

    def _later_value(self, right):
        """What the [right] side of an assignment gives; in JavaScript, where nothing holds it to what was there, that it may be something else."""
        made = self.value(right)
        return _MORE if made is None and self.comments is not None and right.type not in _NONE else made

    def _take_what_is_put(self, nodes):
        """Takes what the assignments and loops [nodes] of a file of JavaScript give something else, by the name of a member (``held.client = other``), or by
        a pattern: nothing says for sure what that is."""
        put = {}  # the name of a member -> where it is given something
        for node in nodes:
            left = node.child_by_field_name("left")
            for each in _given_in(left) if left is not None and node.child_by_field_name("kind") is None else ():
                key, of = each.child_by_field_name("property") or each.child_by_field_name("index"), each.child_by_field_name("object")
                if each == left and node.type == "assignment_expression" and (key is None or of.type == "this"):
                    continue  # that is taken by take_later_value
                if key is not None:
                    put.setdefault(self.text(key).strip("#'\""), set()).add(node.start_byte)
                else:
                    self._may_be_more(self._places_of(each))
        self._may_be_more([place for members in self.has.values() for name in put.keys() & members.keys() for place, _ in members[name] if put[name] - {place}])

    def _places_of(self, name):
        """Where the value is declared that [name], a node, means."""
        row = self._bound_at(self.text(name), name.start_byte)
        return [row[5]] if row is not None and row[4] in ("local", "at") else []

    def _take_assigned(self, node):
        """Takes ``Object.assign(held, other)``, where [node] is one: each entry of the object ``held`` may be one of the other."""
        if self.text(node.child_by_field_name("function")) != "Object.assign":
            return
        for place in self._places_of(node.child_by_field_name("arguments").named_children[0]):
            typed = self.types.get(place)
            if typed is not None and typed[0] == "lit":
                self._may_be_more([at for rows in self.has.get(typed[1], {}).values() for at, _ in rows])

    def _may_be_more(self, places):
        """Adds to what the values at [places] are said to be that it may be something else; not to what a comment says of one."""
        for place in places:
            before = self.types.get(place)
            if before is None:
                self.types[place] = _MORE
            elif before[0] not in ("name", "self"):
                self.types[place] = _any_of([*(before[1] if before[0] == "or" else [before]), _MORE])

    def _own_places(self, left, node):
        """The places of the member that ``this.name``, the [left] side of the assignment [node], is; one of JavaScript is declared by that."""
        row = self._bound_at("this", left.start_byte) if left.child_by_field_name("object").type == "this" else None
        this = self.types.get(row[5]) if row is not None else None
        if this is None or this[0] != "self":
            return []
        members, name = self.has.setdefault(this[1], {}), self.text(left.child_by_field_name("property")).lstrip("#")
        if self.comments is not None and name not in members:
            members[name] = [(node.start_byte, this[2])]
        return [place for place, _ in members.get(name, ()) if place not in self.definitions or self.definitions[place] == "property"]

    def _export_entry(self, node):
        if node.type == "shorthand_property_identifier":
            self.exports.append((self.text(node), "by", self.text(node)))
        elif node.type == "method_definition" or node.type == "pair" and node.start_byte in self.definitions:
            self.exports.append((self.text(_name_node(node)), "at", node.start_byte))
        elif node.type == "pair" and _name_node(node) is not None:
            self.exports.append((self.text(_name_node(node)), *self._exported(node.child_by_field_name("value"))))


def _renamed_in(clause):
    """[(name node, alias node or None), ...] of the specifiers of an export's [clause]."""
    return [(one.child_by_field_name("name"), one.child_by_field_name("alias")) for one in clause.named_children if one.type == "export_specifier"]


def _heritage(node):
    """The nodes of what the class or the interface [node] says it stands on."""
    found = []
    for clause in node.named_children:
        if clause.type == "extends_type_clause":
            found += clause.named_children
        for each in clause.named_children if clause.type == "class_heritage" else ():
            found += [child for child in each.named_children if child.type != "type_arguments"] if each.type in ("extends_clause", "implements_clause") else [each]
    return found


def _names_in(pattern):
    """The identifiers that a declaration's [pattern] declares."""
    if pattern.type in ("identifier", "shorthand_property_identifier_pattern"):
        return [pattern]
    return [name for child in pattern.named_children for name in _names_in(child)] if pattern.type in _PATTERNS else []


def _given_in(left):
    """The names and the members that the [left] side of an assignment, or of a loop, gives something: itself, or each in a pattern."""
    found, todo = [], [left]
    while todo:
        node = todo.pop()
        if node.type in _OF_ANOTHER or node.type in ("identifier", "shorthand_property_identifier_pattern"):
            found.append(node)
        elif node.type == "pair_pattern":
            todo.append(node.child_by_field_name("value"))
        elif node.type in ("assignment_pattern", "object_assignment_pattern"):
            todo.append(node.child_by_field_name("left"))
        elif node.type in ("object_pattern", "array_pattern", "rest_pattern"):
            todo += node.named_children
    return found


def _bare_parent(node):
    """What stands around the expression [node], but for brackets and what only says its type."""
    node = node.parent
    while node.type in _WRAPPERS and node.parent is not None:
        node = node.parent
    return node


def _around_is(call, node):
    """Whether [node] is what the call, or the ``new``, [call] calls."""
    called = call.child_by_field_name("function") or call.child_by_field_name("constructor")
    return call.type == "decorator" or called is not None and called.start_byte <= node.start_byte and node.end_byte <= called.end_byte


def _is_plain_element(name):
    """Whether an element called [name] is one of the page's own, ``div``."""
    return name[:1].islower() and "." not in name


def _down(typed, steps):
    """The type of the part of [typed] that the [steps] of a pattern lead to."""
    for step in steps:
        if typed is None:
            return None
        typed = ("get", typed, step[1]) if step[0] == "get" else ("each", typed) if step[0] == "each" else None
    return typed


def _simple(typed):
    """The name of [typed] as the rows shared with the other languages have it; "" for one without."""
    return typed[1].rpartition(".")[2] if typed is not None and typed[0] in ("name", "new") else ""


_EXPECTED = {
    **dict.fromkeys(("parenthesized_expression", "ternary_expression", "binary_expression", "non_null_expression"), _Reader._asked_around),
    **dict.fromkeys(("variable_declarator", "public_field_definition", "required_parameter", "optional_parameter"), _Reader._asked_by_type),
    **dict.fromkeys(("as_expression", "satisfies_expression"), _Reader._asked_by_cast),
    "arguments": _Reader._asked_by_call, "pair": _Reader._asked_by_entry, "return_statement": _Reader._asked_by_function, "arrow_function": _Reader._asked_by_function,
    "assignment_expression": _Reader._asked_by_target, "jsx_expression": _Reader._asked_by_attribute, "jsx_attribute": _Reader._asked_by_attribute,
}
# How an identifier is read, by its own kind, then by what stands around it.
_READ = {"type_identifier": _Reader._type_name, "property_identifier": _Reader._property, "private_property_identifier": _Reader._property,
         "shorthand_property_identifier": _Reader._short, "shorthand_property_identifier_pattern": _Reader._in_pattern}
_PLACES = {
    "variable_declarator": _Reader._named_value, **dict.fromkeys(_PATTERNS, _Reader._in_pattern),
    **dict.fromkeys(("required_parameter", "optional_parameter", "formal_parameters", "arrow_function"), _Reader._parameter),
    "catch_clause": _Reader._caught, "for_in_statement": _Reader._looped, "function_expression": _Reader._own_function, "generator_function": _Reader._own_function,
    **dict.fromkeys(("call_expression", "new_expression", "decorator"), _Reader._called_by_name),
    **dict.fromkeys(("jsx_opening_element", "jsx_closing_element", "jsx_self_closing_element"), _Reader._element),
    **dict.fromkeys(("import_specifier", "import_clause", "namespace_import", "import_require_clause", "export_specifier", "namespace_export", "index_signature",
                     "jsx_namespace_name", "class", "import_alias"), _Reader._nothing),
}
_MEMBERS = {
    "member_expression": _Reader._member_use, "nested_identifier": _Reader._member_use, "pair": _Reader._entry, "method_definition": _Reader._entry,
    "pair_pattern": _Reader._taken_out, "jsx_attribute": _Reader._attribute,
}


def _specifiers(captured, source):
    """[(first byte of the name, name, module or None, name there)] of each name that an import or an export of the file names, as ``{ name as other }``,
    ``import name from`` or ``export default name``, where it stands."""
    rows = []
    for node in [*captured.get("import", []), *captured.get("export", [])]:
        held = node.child_by_field_name("source")
        module = _text(source, held)[1:-1] if held is not None else None
        for clause in node.named_children:
            rows += _specified(source, clause, module)
        value = node.child_by_field_name("value") if node.type == "export_statement" else None
        if value is not None and value.type == "identifier":
            rows.append((value.start_byte, _text(source, value), None, _text(source, value)))
    return rows


def _specified(source, clause, module):
    """The rows of _specifiers for one [clause] of an import or an export of [module]."""
    rows = [(each.start_byte, _text(source, each), module, "default") for each in clause.named_children if clause.type == "import_clause" and each.type == "identifier"]
    for each in [*clause.named_children, *(one for part in clause.named_children for one in part.named_children)]:
        name = each.child_by_field_name("name") if each.type in ("import_specifier", "export_specifier") else None
        if name is not None:
            there = _text(source, name)
            rows += [(part.start_byte, _text(source, part), module, there) for part in (name, each.child_by_field_name("alias")) if part is not None]
    return rows


def _bodiless(groups):
    """The first bytes of the definitions that do nothing: what an interface asks for, one more way to call a function."""
    return {node.start_byte for node, _, _ in groups if _does_nothing(node)}


def reading(source, declared, captured, broken, language):
    """What details of andcode-files-syntax.py gives for the file [source], whose declarations it found, with the nodes the query
    [captured], and nothing from what the grammar misread ([broken]). A file of the [language] JavaScript has its types in comments. Under "js" is what andcode-files-js.py asks (see _Reader)."""
    captured = {name: [node for node in nodes if not SYNTAX.misread(node.start_byte, broken)] for name, nodes in captured.items()}
    until = _time_for(source)
    _, groups, named = _declared(source, declared, until)
    comments = _Comments(source) if language == "javascript" else None
    reader = _Reader(source, groups, named, comments, until)
    reader.take_all(captured, [node for _, _, node, definition, _ in declared if definition and node.type == "assignment_expression"])
    defined = {str(node.start_byte): [_name(source, name), name.start_point.row + 1, kind, node.end_byte, "", "", "", "", "", ""] for node, kind, name in groups}
    around = SYNTAX.Open((int(first), held[3]) for first, held in defined.items())
    uses = [f"{name}\t{at}\t{kind}\t{before}\t{around.around(at)}" for name, at, kind, before in sorted(reader.uses, key=lambda use: use[1])]
    return {
        "use": "\n".join(uses), "loc": "\n".join("\t".join(map(str, row)) for row in sorted(reader.locals, key=lambda row: row[2])), "def": defined,
        "err": "\n".join(f"{low}\t{high}" for low, high in broken), "anon": "", "lam": "", "own": "", "bare": "", "cast": "", "is": "",
        "js": marshal.dumps({"bound": reader.bound, "types": reader.types, "has": reader.has, "on": reader.on, "before": reader.before, "imports": reader.imports,
               "exports": reader.exports, "stars": reader.stars, "added": reader.added, "named": _specifiers(captured, source), "moved": reader.moved, "optional": reader.optional,
               "loose": language == "javascript" and _EXPORTS.search(source) is not None,
               "bodiless": _bodiless(groups)}),  # packed: as objects it takes ten times what the file does, for as long as the server lives
    }
