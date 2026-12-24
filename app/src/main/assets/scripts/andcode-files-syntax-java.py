"""Java for the syntax trees of the and-code-files MCP server (tree-sitter-java).

Loaded by ``andcode-files-mcp.py`` and handed to ``andcode-files-syntax.py``, which parses, keeps what a parse said and
asks this module what the nodes of a Java file mean. It says the same of Java as that module does of Kotlin:

- the definitions: types (nested ones and those declared in a method as well), methods with or without a modifier or a
  body, fields, constants, a record's components and an annotation's elements. The line patterns see a method only where
  a modifier stands before it, and no field. A constructor is none, as it bears its class's name: it belongs to the
  class. An enum's constants are none either, as in Kotlin.
"""

SYNTAX = None  # andcode-files-syntax.py, which register gives

GRAMMAR = "tree_sitter_java"

# As the queries of andcode-files-syntax.py: ``@decl`` are the definitions, ``@block`` what has only locals of its own,
# ``@anonymous`` the body of an object made with one, or of an enum's constant.
DECLARATIONS = """
(class_declaration) @decl
(interface_declaration) @decl
(enum_declaration) @decl
(record_declaration) @decl
(annotation_type_declaration) @decl
(method_declaration) @decl
(annotation_type_element_declaration) @decl
(field_declaration) @decl
(constant_declaration) @decl
(record_declaration parameters: (formal_parameters [(formal_parameter) (spread_parameter)] @decl))
(constructor_declaration) @block
(compact_constructor_declaration) @block
(static_initializer) @block
(class_body (block) @block)
(enum_body_declarations (block) @block)
(object_creation_expression (class_body) @anonymous)
(enum_constant body: (class_body) @anonymous)
(ERROR) @error
"""

IDENTIFIERS = "(identifier) @id (type_identifier) @id"

# What stands at the top of a file: anything else there is what the grammar made of something it misread.
AT_THE_TOP = {"package_declaration", "import_declaration", "module_declaration", "class_declaration", "interface_declaration", "enum_declaration",
              "record_declaration", "annotation_type_declaration", "line_comment", "block_comment"}

_TYPES = {"class_declaration": "class", "enum_declaration": "class", "record_declaration": "class", "interface_declaration": "interface",
          "annotation_type_declaration": "interface"}
_METHODS = {"method_declaration", "annotation_type_element_declaration"}
_FIELDS = {"field_declaration", "constant_declaration"}


def register(syntax):
    """Called by andcode-files-mcp.py with andcode-files-syntax.py, whose reading of a tree this module shares."""
    global SYNTAX  # skipcq: PYL-W0603 - the module it is given to, once
    SYNTAX = syntax


def _name_nodes(node):
    """The identifiers that name what the declaration [node] declares: one, or one per variable of a field."""
    if node.type in _FIELDS or node.type == "spread_parameter":
        held = [child.child_by_field_name("name") for child in node.named_children if child.type == "variable_declarator"]
    else:
        held = [node.child_by_field_name("name")]
    return [name for name in held if name is not None and name.type == "identifier"]


def _kind(node):
    """What the declaration [node] is, as the tools name it."""
    if node.type in _TYPES:
        return _TYPES[node.type]
    return "method" if node.type in _METHODS else "property"


def _declared(source, declared):
    """
    (symbols, groups, named, anonymous) of a file's declarations [(first byte, last byte, node, is a definition, declares
    a type), ...] in document order: the symbol dicts; (node, kind, [(name, line), ...]) of each declaration that gave
    symbols; the first bytes of the identifiers that name one; and the body of each anonymous class.
    """
    symbols, groups, named, anonymous = [], [], set(), []
    open_by = []  # [last byte, scope inside, whether a method is the innermost one that has a name] of each declaration still open
    for start, end, node, definition, _ in declared:
        while open_by and open_by[-1][0] <= start:
            open_by.pop()
        _, scope, in_method = open_by[-1] if open_by else (0, "", False)
        if not definition:
            if node.type == "class_body":
                anonymous.append(node)
                if not in_method:
                    scope = f"{scope}.{_made_for(source, node)}"
            open_by.append([end, scope, in_method])
            continue
        names = [(SYNTAX.node_text(source, name), name.start_point.row + 1) for name in _name_nodes(node)]
        if not names:
            continue
        kind, last = _kind(node), node.end_point.row + 1
        ends = [name.parent.end_point.row + 1 for name in _name_nodes(node)[:-1]] + [last]  # each of several fields where it is written
        symbols += [{"name": name, "kind": kind, "line": line, "end": end, "scope": scope, "signature": ""} for (name, line), end in zip(names, ends)]
        groups.append((node, kind, names))
        named.update(name.start_byte for name in _name_nodes(node))
        if kind != "property":
            open_by.append([end, f"{scope}.{names[0][0]}" if scope else names[0][0], kind == "method"])
    return symbols, groups, named, anonymous


def _made_for(source, body):
    """What the methods of an anonymous class with the [body] that stands in no method are told from those of the class around
    by: the field or the constant that holds it, or else the type it is made of."""
    at = body.parent
    while at is not None and at.type not in ("variable_declarator", "enum_constant", "block", "constructor_body", "class_body"):
        at = at.parent
    named = at.child_by_field_name("name") if at is not None else None
    return SYNTAX.node_text(source, named) if named is not None else _made_with_a_body(source, body).rpartition(".")[2]


def definitions(source, declared):
    """The symbol dicts of the file [source], whose declarations andcode-files-syntax.py found."""
    return _declared(source, declared)[0]


# ----------------------------------------------------------------------------- the reading


# What a local declared straight inside lives in, to its last byte.
_BLOCKS = {"block", "constructor_body", "switch_block", "switch_rule", "for_statement", "lambda_expression", "class_body", "program", "try_with_resources_statement"}
# What a parameter belongs to; one of a record is a definition, and no local of its methods.
_CALLED = {"method_declaration", "constructor_declaration", "compact_constructor_declaration", "lambda_expression", "record_declaration", "catch_clause"}
_NAMED_TYPES = {"type_identifier", "scoped_type_identifier", "generic_type", "annotated_type"}
# Parents of an identifier that is no use of anything: a package, an import, a label, the name of a module.
_NOT_USES = {"package_declaration", "import_declaration", "scoped_identifier", "labeled_statement", "break_statement", "continue_statement",
             "module_declaration", "requires_module_directive", "exports_module_directive", "opens_module_directive"}
_ANNOTATIONS = {"marker_annotation", "annotation"}
_CONSTRUCTORS = {"constructor_declaration", "compact_constructor_declaration"}
_WRAPPERS = {"parenthesized_expression"}
# The expressions whose type is plain: the one they name, or this.
_MADE = {"object_creation_expression": "", "cast_expression": "", "string_literal": "String", "class_literal": "Class"}


def _written_type(source, node):
    """The type [node] writes: `Map<String, Integer>` gives Map, `Map.Entry<K, V>` both of its names, `String[]` its name with
    the brackets, which is no class of the project's; "" for `var`, whose type the value makes."""
    if node is None:
        return ""
    if node.type in ("generic_type", "annotated_type"):
        held = [child for child in node.named_children if child.type in _NAMED_TYPES]
        return _written_type(source, held[0]) if held else ""
    if node.type == "scoped_type_identifier":
        return ".".join(name for name in (_written_type(source, child) for child in node.named_children if child.type in _NAMED_TYPES) if name)
    if node.type == "array_type":
        return _written_type(source, node.child_by_field_name("element")) + "[]"
    text = SYNTAX.node_text(source, node)
    return "" if text == "var" else text


def _type_of(source, node):
    """The type of the value or the method the declaration [node] makes, as written; brackets after the name count."""
    written = node.child_by_field_name("type")
    if written is None and node.type in ("spread_parameter", "record_pattern_component", "type_pattern"):
        written = next((child for child in node.named_children if child.type not in ("modifiers", "marker_annotation", "annotation")), None)
    return _written_type(source, written) + ("[]" if node.type == "spread_parameter" or node.child_by_field_name("dimensions") is not None else "")


def _made(source, node):
    """The type of what the expression [node] plainly makes: `new Foo(...)`, `(Foo) x`; "" for any other."""
    while node is not None and node.type in _WRAPPERS and node.named_children:
        node = node.named_children[0]
    return _written_type(source, node.child_by_field_name("type")) if node is not None and node.type in ("object_creation_expression", "cast_expression") else ""


def _parameters(source, node):
    """``name:Type,...`` of what the method or the record [node] takes."""
    held = node.child_by_field_name("parameters")
    rows = []
    for each in held.named_children if held is not None else ():
        if each.type in ("formal_parameter", "spread_parameter"):
            rows += [f"{SYNTAX.node_text(source, name)}:{_type_of(source, each)}" for name in _name_nodes(each)]
    return ",".join(rows)


def _supertypes(source, node):
    """[type, ...] that the type [node] extends or implements."""
    found = []
    for clause in node.named_children:
        if clause.type in ("superclass", "super_interfaces", "extends_interfaces"):
            for each in clause.named_children:
                found += each.named_children if each.type == "type_list" else [each]
    return [name for name in (_written_type(source, each) for each in found if each.type in _NAMED_TYPES) if name]


def _modifiers(source, node):
    """[modifier, ...] of the declaration [node], "override" for one with that annotation, "varargs" for one that takes any number of arguments, and "static" for what is so
    without the word: a constant of an interface, a type nested in one, an enum, a record."""
    found = []
    for child in node.children:
        if child.type == "modifiers":
            for each in child.children:
                text = SYNTAX.node_text(source, each)
                found.append("override" if text == "@Override" else text if each.type not in _ANNOTATIONS else "")
    within = node.parent.type if node.parent is not None else ""
    taken = node.child_by_field_name("parameters")
    if taken is not None and any(child.type == "spread_parameter" for child in taken.named_children):
        found.append("varargs")
    if node.type in ("constant_declaration", "enum_declaration", "record_declaration") or (node.type in _TYPES and within in ("interface_body", "annotation_type_body")):
        found.append("static")
    return [each for each in dict.fromkeys(found) if each]


def _details(source, node, name, kind):
    """[parameters, return type, type, receiver, supertypes, modifiers] of what the declaration [node] declares as [name]."""
    parts = ["", "", "", "", "", ",".join(_modifiers(source, node))]
    if kind == "method":
        parts[0], parts[1] = _parameters(source, node), _type_of(source, node)
    elif kind == "property":
        more = "[]" if node.type in _FIELDS and name.parent.child_by_field_name("dimensions") is not None else ""
        parts[2] = _type_of(source, node) + more
    else:
        parts[4] = ",".join(_supertypes(source, node))
    return parts


def _chain(source, node):
    """What stands before the dot of a use whose base is the expression [node], as unpacked of andcode-files-syntax.py reads
    it: names, ``this`` (``this@Outer``), ``super`` (``super@Outer``), nothing after a name that is called, ``?`` for what no declaration tells."""
    steps = []
    while node is not None:
        found, node = _step(source, node)
        steps += found
    return ".".join(reversed(steps))


def _step(source, node):
    """(the last names of the chain that the expression [node] is, from its end, the expression before them or None)."""
    kind = node.type
    if kind == "field_access":
        return _field_step(source, node)
    if kind == "method_invocation":
        named = ["", SYNTAX.node_text(source, node.child_by_field_name("name"))]
        return ([*named, _super_of(source, node)], None) if _through_super(node) else (named, node.child_by_field_name("object"))
    if kind in _WRAPPERS and node.named_children:
        return [], node.named_children[0]
    if kind in ("identifier", "type_identifier", "this", "super"):
        return [SYNTAX.node_text(source, node)], None
    if kind in ("scoped_type_identifier", "generic_type"):
        names = _written_type(source, node).split(".")
        # The grammar reads the `Outer.super` of `Outer.super::m` as a type of that name.
        return (["super@" + names[-2]] if names[-1] == "super" and len(names) > 1 else names[::-1]), None
    if kind in _MADE and not any(child.type == "class_body" for child in node.children):
        # `((Foo) x)`, `"text"` and `Foo.class` are typed as `new Foo()` is.
        return ["", *(_MADE[kind] or _written_type(source, node.child_by_field_name("type"))).split(".")[::-1]], None
    return ["?"], None


def _field_step(source, node):
    """As _step, for ``a.b``, ``Outer.this`` and ``Outer.super.b``."""
    field, before = node.child_by_field_name("field"), node.child_by_field_name("object")
    if field.type == "this":
        return ["this@" + SYNTAX.node_text(source, before).rpartition(".")[2]], None
    named = SYNTAX.node_text(source, field)
    return ([named, _super_of(source, node)], None) if _through_super(node) else ([named], before)


def _through_super(node):
    """Whether what is called or read in [node] is asked of ``Outer.super``."""
    return any(child.type == "super" for child in node.children[1:])


def _super_of(source, node):
    """``super`` as a chain has it, for what is asked of it in [node]: with the last name of what stands before it, ``Outer.super``."""
    before = node.child_by_field_name("object")
    return "super" if before is None or before.type == "super" else "super@" + SYNTAX.node_text(source, before).rpartition(".")[2]


def _type_use(source, node):
    """The use of the type the type_identifier [node] names: (name, kind, what stands before it); "c" for one that is made."""
    before, outer = _within_a_name(source, node)
    while outer.type in ("generic_type", "annotated_type") and outer.named_children[0].end_byte >= node.end_byte:
        outer = outer.parent
    held = outer.child_by_field_name("type") if outer.type == "object_creation_expression" else None
    made = held is not None and held.start_byte <= node.start_byte and _last_name(held).start_byte == node.start_byte
    return SYNTAX.node_text(source, node), ("m" if before else "c") if made else "t", before


def _within_a_name(source, node):
    """(what stands before the type_identifier [node] in a name of several, ``Map`` in ``Map.Entry``, the node around that name)."""
    before, outer = "", node.parent
    if outer.type == "scoped_type_identifier":
        named = [child for child in outer.named_children if child.type in _NAMED_TYPES]
        before = _written_type(source, named[0]) if named[0].start_byte != node.start_byte else ""
    while outer.type == "scoped_type_identifier" and outer.end_byte == node.end_byte:
        outer = outer.parent
    return before, outer


def _last_name(node):
    """The type_identifier that the type [node] ends in, without what stands in its angle brackets."""
    while node.type != "type_identifier":
        held = [child for child in node.named_children if child.type in _NAMED_TYPES]
        if not held:
            return node
        node = held[-1] if node.type == "scoped_type_identifier" else held[0]
    return node


def _call_use(source, node, parent):
    """What stands before the dot of the method_invocation [parent] that calls [node]: None where nothing does."""
    if any(child.type == "super" for child in parent.children if child.end_byte <= node.start_byte):
        return _super_of(source, parent)
    before = parent.child_by_field_name("object")
    return _chain(source, before) if before is not None else None


def _use(source, node):
    """
    What the identifier [node] is, where it declares nothing: None for no use of anything a project declares; else
    (name, kind, what stands before it), the kinds being those of andcode-files-syntax.py: "t" a type, "c" a call or a
    type made, "m" a member called, "r" a member read, "f" a method reference, "v" a value, or a type before its member.
    """
    if node.type == "type_identifier":
        return None if SYNTAX.node_text(source, node) in ("var", "super") else _type_use(source, node)
    parent, name = node.parent, SYNTAX.node_text(source, node)
    kind = parent.type
    told = _member_use(source, node, parent, name)
    if told is not None:
        return told
    if kind == "scoped_identifier":
        return _annotation_use(source, node, parent)
    if kind in _ANNOTATIONS or kind in _CONSTRUCTORS or kind == "record_pattern":
        return name, "t", ""  # a constructor has the name of its class, and is no definition here
    if kind == "element_value_pair" and _is(parent, "key", node):
        return name, "m", _annotated(source, parent)
    if kind == "switch_label":
        return name, "r", "?"  # a constant of the enum it switches on, or one in scope: the type of what is switched on tells
    return None if kind in _NOT_USES else (name, "v", "")


def _member_use(source, node, parent, name):
    """As _use, for the [name] of what is called, read or referred to in [parent]; None for any other."""
    kind = parent.type
    if kind == "method_invocation" and _is(parent, "name", node):
        before = _call_use(source, node, parent)
        return (name, "c", "") if before is None else (name, "m", before)
    if kind == "field_access" and _is(parent, "field", node):
        return name, "r", _super_of(source, parent) if _through_super(parent) else _chain(source, parent.child_by_field_name("object"))
    if kind == "method_reference":
        first, last = parent.children[0], parent.children[-1]
        if last.type == "new" and first == node:
            return name, "f", ""  # `Foo::new`
        if last == node:
            return name, "f", _chain(source, first)
    return None


# The type of an argument that is written out.
_PLAIN = {"string_literal": "String", "character_literal": "char", "true": "boolean", "false": "boolean"}
_PLAIN_TYPES = {"String", "Object", "char", "boolean", "byte", "short", "int", "long", "float", "double"}


def _given(source, node, locals_):
    """What the call that names [node] gives, the type of each argument that is plainly of one of _PLAIN_TYPES or an array of those, else "?", joined by commas; None for any other
    use. Of the values declared in a method, [locals_] has those before the call."""
    call = node.parent
    held = call.child_by_field_name("arguments") if call.type == "method_invocation" and _is(call, "name", node) else None
    if held is None:
        return None
    return ",".join(_plainly(source, each, locals_) for each in held.named_children if not each.type.endswith("comment"))


def _number(text, whole):
    """The type of the number written as [text], a [whole] one or not."""
    last = text[-1].lower()
    return ("long" if last == "l" else "int") if whole else "float" if last == "f" else "double"


def _plainly(source, node, locals_):
    """What _given says of the argument [node]: one written out, a fresh Object, or a parameter or a local that is declared as such."""
    if node.type.endswith(("integer_literal", "point_literal")):
        return _number(SYNTAX.node_text(source, node), node.type.endswith("integer_literal"))
    if node.type == "object_creation_expression":
        return "Object" if _made(source, node) == "Object" else "?"
    if node.type != "identifier":
        return _PLAIN.get(node.type, "?")
    name, at = SYNTAX.node_text(source, node), node.start_byte
    held = max((row for row in locals_ if row[0] == name and row[2] <= at <= row[3]), key=lambda row: row[2], default=None)
    within = _around(node, ("class_body", "enum_body", "interface_body"))
    if held is None or within is not None and within.start_byte > held[2]:
        return "?"  # one that a class in between may have a field for
    return held[1] if held[1] and held[1].removesuffix("[]") in _PLAIN_TYPES else "?"


def _is(parent, field, node):
    """Whether [node] is what [parent] has as its [field]."""
    held = parent.child_by_field_name(field)
    return held is not None and held.start_byte == node.start_byte and held.type == node.type


def _annotation_use(source, node, parent):
    """The use of the last name of an annotation written with more (``@Outer.Inner``); None for any other scoped name."""
    if parent.parent is None or parent.parent.type not in _ANNOTATIONS or parent.child_by_field_name("name") != node:
        return None
    return SYNTAX.node_text(source, node), "t", SYNTAX.node_text(source, parent.child_by_field_name("scope"))


def _annotated(source, node):
    """The name of the annotation around the element_value_pair [node]."""
    while node is not None and node.type not in _ANNOTATIONS:
        node = node.parent
    return SYNTAX.node_text(source, node.child_by_field_name("name")) if node is not None else "?"


def _around(node, kinds):
    """The innermost node of one of [kinds] around [node], or None."""
    node = node.parent
    while node is not None and node.type not in kinds:
        node = node.parent
    return node


def _local(source, node):
    """
    (name, type, first byte, last byte) of the value the identifier [node] declares in a method, and where it is in scope;
    None where it declares none. A parameter lives in its method, a caught value in its clause, a loop's variable in what
    is repeated, a resource in what is tried, one of a pattern (``x instanceof Foo foo``) as _in_scope says, and any
    other to the end of its block.
    """
    declares = _LOCALS.get(node.parent.type)
    return declares(source, node, node.parent, SYNTAX.node_text(source, node)) if declares is not None else None


def _variable(source, node, parent, name):
    """As _local, for the variable_declarator [parent] of a local declaration or of what takes any number of arguments."""
    outer = parent.parent
    if not _is(parent, "name", node):
        return None
    if outer.type == "spread_parameter":
        return _parameter(source, outer, node.start_byte, name, _type_of(source, outer))
    if outer.type != "local_variable_declaration":
        return None
    more = "[]" if parent.child_by_field_name("dimensions") is not None else ""
    written = (_type_of(source, outer) + more) or _made(source, parent.child_by_field_name("value"))
    return name, written, node.start_byte, _block_end(outer)


def _parameter(source, node, first, name, written):
    """As _local, for the parameter [node], which is called [name] at the byte [first] and is of the type [written]."""
    owner = _around(node, _CALLED)
    return (name, written, first, owner.end_byte) if owner is not None and owner.type != "record_declaration" else None


def _formal(source, node, parent, name):
    return _parameter(source, parent, node.start_byte, name, _type_of(source, parent)) if _is(parent, "name", node) else None


def _caught(source, node, parent, name):
    if not _is(parent, "name", node):
        return None
    caught = [each for held in parent.named_children if held.type == "catch_type" for each in held.named_children]
    return _parameter(source, parent, node.start_byte, name, _written_type(source, caught[0]) if len(caught) == 1 else "")


def _each(source, node, parent, name):
    body = parent.child_by_field_name("body")
    return (name, _type_of(source, parent), body.start_byte if body is not None else node.start_byte, parent.end_byte) if _is(parent, "name", node) else None


def _resource(source, node, parent, name):
    if not _is(parent, "name", node):
        return None
    tried = _around(parent, ("try_with_resources_statement",))
    end = tried.child_by_field_name("body").end_byte if tried is not None else parent.end_byte
    return name, _type_of(source, parent) or _made(source, parent.child_by_field_name("value")), node.start_byte, end


def _of_a_lambda(_, node, parent, name):
    owner = parent if parent.type == "lambda_expression" else parent.parent
    return (name, "", node.start_byte, owner.end_byte) if parent != owner or _is(parent, "parameters", node) else None


def _matched(source, node, parent, name):
    if parent.type == "instanceof_expression":
        written = _written_type(source, parent.child_by_field_name("right")) if _is(parent, "name", node) else None
    else:
        written = _type_of(source, parent) if parent.named_children[-1] == node and len(parent.named_children) > 1 else None
    return (name, written, node.start_byte, node.end_byte) if written is not None else None


def _locals(source, node):
    """The rows as _local gives them for the identifier [node]: one, but for the value of a pattern, one for each part that has it in
    scope, of no type where that is not certain."""
    row = _local(source, node)
    if row is None or _LOCALS[node.parent.type] is not _matched:
        return [row] if row is not None else []
    return [(row[0], row[1] if certain else "", max(low, row[2]), high) for low, high, certain in _in_scope(node.parent)]


# What a pattern may stand in, up to the condition that it is a part of.
_IN_A_PATTERN = {"parenthesized_expression", "record_pattern", "record_pattern_body", "record_pattern_component", "pattern", "type_pattern",
                 "instanceof_expression", "switch_label"}


def _in_scope(node):
    """[(first byte, last byte, whether that is certain), ...] of what has the value that the pattern [node] declares in scope: what is
    only reached where it matched, by the operators and the statement around it."""
    at, denied = node, False
    while at.parent is not None:
        outer = at.parent
        if outer.type == "unary_expression":
            denied = denied != (outer.children[0].type == "!")
        elif outer.type == "binary_expression":
            if outer.child_by_field_name("operator").type != ("||" if denied else "&&"):
                break
        elif outer.type not in _IN_A_PATTERN:
            break
        at = outer
    return [(node.start_byte, at.end_byte, True), *_beyond(at, denied)]


def _beyond(at, denied):
    """As _in_scope, for what follows the condition [at], where the pattern matched if that holds, or if it does not where it is [denied]."""
    outer = at.parent
    kind = outer.type if outer is not None else ""
    if kind in ("switch_rule", "switch_block_statement_group"):
        return [(at.end_byte, outer.end_byte, True)]
    if kind not in ("if_statement", "while_statement", "ternary_expression", "for_statement") or outer.child_by_field_name("condition") != at:
        return []
    if kind == "for_statement":
        return [] if denied else [(at.end_byte, outer.end_byte, True)]
    then, other = outer.child_by_field_name("consequence") or outer.child_by_field_name("body"), outer.child_by_field_name("alternative")
    return _branches(outer, *((other, then) if denied else (then, other)), denied)


def _branches(outer, taken, passed, denied):
    """As _beyond, for the statement or the choice [outer], which goes on in the branch [taken] where the pattern matched, and in the
    one that is [passed] elsewhere: what follows a statement has the value only where that one leaves."""
    rows = [(taken.start_byte, taken.end_byte, True)] if taken is not None else []
    if outer.type == "ternary_expression" or outer.type == "while_statement" and not denied:
        return rows
    leaves = True if outer.type == "while_statement" else _leaves(passed) if passed is not None else False
    return rows if leaves is False else [*rows, (outer.end_byte, _block_end(outer), leaves is True)]


# The statements behind which it goes on, whatever is in them.
_GO_ON = {"expression_statement", "local_variable_declaration", "enhanced_for_statement", "for_statement", "class_declaration", "record_declaration",
          "interface_declaration", "enum_declaration", "assert_statement", ";"}


def _leaves(node):
    """Whether nothing goes on behind the statement [node], as one that returns; None where that is not looked into."""
    if node.type in ("return_statement", "throw_statement", "break_statement", "continue_statement", "yield_statement"):
        return True
    if node.type == "block":
        held = [child for child in node.named_children if not child.type.endswith("comment")]
        return _leaves(held[-1]) if held else False
    if node.type == "if_statement":
        other = node.child_by_field_name("alternative")
        either = [_leaves(node.child_by_field_name("consequence")), _leaves(other) if other is not None else False]
        return False if False in either else None if None in either else True
    if node.type == "for_statement" and node.child_by_field_name("condition") is None:
        return None
    return False if node.type in _GO_ON else None


def _block_end(node):
    """The last byte of the block around [node]."""
    block = _around(node, _BLOCKS)
    return block.end_byte if block is not None else node.end_byte


# What declares a value in a method, by the node its name stands in; each is asked as _local is, with that node and the name.
_LOCALS = {
    "variable_declarator": _variable, "formal_parameter": _formal, "catch_formal_parameter": _caught, "enhanced_for_statement": _each,
    "resource": _resource, "inferred_parameters": _of_a_lambda, "lambda_expression": _of_a_lambda, "instanceof_expression": _matched,
    "type_pattern": _matched, "record_pattern_component": _matched,
}


def _own_name(source, node):
    """(name, first byte, last byte) where [node] names a type parameter, and of the declaration it belongs to; else None."""
    if node.parent.type != "type_parameter" or node != next((child for child in node.parent.named_children if child.type == "type_identifier"), None):
        return None
    owner = _around(node.parent, {*_TYPES, *_METHODS, "constructor_declaration"})
    return (SYNTAX.node_text(source, node), owner.start_byte, owner.end_byte) if owner is not None else None


def _made_with_a_body(source, body):
    """The type an anonymous class with the [body] stands on: what is made, or the enum whose constant it is."""
    outer = body.parent
    if outer.type == "enum_constant":
        named = _around(outer, ("enum_declaration",))
        return SYNTAX.node_text(source, named.child_by_field_name("name")) if named is not None else ""
    return _written_type(source, outer.child_by_field_name("type"))


def reading(source, declared, captured, broken):
    """What details of andcode-files-syntax.py gives for the file [source], whose declarations it found, with the identifiers
    the query [captured], and nothing from what the grammar misread ([broken])."""
    _, groups, named, anonymous = _declared(source, declared)
    defined = _defined(source, groups)
    around, uses, locals_, own = SYNTAX.Open((int(first), held[3]) for first, held in defined.items()), [], [], []
    given, constants, bounds = [], [], []
    for node in sorted(captured.get("id", []), key=lambda each: each.start_byte):
        at = node.start_byte
        if SYNTAX.misread(at, broken):
            continue
        hidden = _own_name(source, node)
        if hidden is not None:
            own.append("\t".join(map(str, hidden)))
            bounds += _bound(source, node, hidden)
            continue
        rows = _locals(source, node)
        locals_ += rows
        constants += _constant(source, node)
        use = _use(source, node) if not rows and at not in named and node.parent.type != "enum_constant" else None
        if use is not None:
            uses.append(f"{use[0]}\t{at}\t{use[1]}\t{use[2]}\t{around.around(at)}")
            taken = _given(source, node, locals_)
            given += [f"{at}\t{taken}"] if taken is not None else []
    return {
        "use": "\n".join(uses), "loc": "\n".join("\t".join(map(str, row)) + "\t" for row in sorted(locals_, key=lambda row: row[2])), "def": defined,
        "err": "\n".join(f"{low}\t{high}" for low, high in broken),
        "anon": "\n".join(f"{body.start_byte}\t{body.end_byte}\t{_made_with_a_body(source, body)}" for body in anonymous),
        "lam": "", "own": "\n".join(own), "bare": "", "cast": "", "is": "", "given": "\n".join(given),
        "const": "\n".join(constants), "bound": "\n".join(bounds),
    }


def _bound(source, node, hidden):
    """[the row] of "bound" for the type parameter that [node] names, of which _own_name says [hidden], where it extends one type; of
    several, any may be what has a member."""
    held = [each for child in node.parent.named_children if child.type == "type_bound" for each in child.named_children if each.type in _NAMED_TYPES]
    return [f"{hidden[0]}\t{_written_type(source, held[0])}\t{hidden[1]}\t{hidden[2]}"] if len(held) == 1 else []


def _constant(source, node):
    """[the row] of "const" (see unpacked of andcode-files-syntax.py) for the identifier [node], where it names a constant of an enum."""
    if node.parent.type != "enum_constant" or not _is(node.parent, "name", node):
        return []
    return [f"{_around(node, ('enum_declaration',)).start_byte}\t{SYNTAX.node_text(source, node)}"]


def _defined(source, groups):
    """{first byte: [name, line, kind, last byte, its details]} of the definitions [groups] of _declared."""
    defined = {}
    for node, kind, names in groups:
        for name, (text, line) in zip(_name_nodes(node), names):
            first = str(node.start_byte if str(node.start_byte) not in defined else name.start_byte)  # each of several fields
            last = node.end_byte if name is not None and text == names[-1][0] else name.parent.end_byte
            defined[first] = [text, line, kind, last, *_details(source, node, name, kind)]
    return defined
