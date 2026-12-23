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
    open_by = []  # [last byte, scope inside] of each declaration still open
    for start, end, node, definition, _ in declared:
        while open_by and open_by[-1][0] <= start:
            open_by.pop()
        scope = open_by[-1][1] if open_by else ""
        if not definition:
            if node.type == "class_body":
                anonymous.append(node)
            open_by.append([end, scope])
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
            open_by.append([end, f"{scope}.{names[0][0]}" if scope else names[0][0]])
    return symbols, groups, named, anonymous


def definitions(source, declared):
    """The symbol dicts of the file [source], whose declarations andcode-files-syntax.py found."""
    return _declared(source, declared)[0]
