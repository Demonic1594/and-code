"""What a name of a TypeScript or a JavaScript file reaches, for the call graph of the and-code-files MCP server.

Loaded by ``andcode-files-mcp.py``; ``andcode-files-graph.py`` asks it about each use that a syntax tree read
(andcode-files-syntax-js.py, whose reading of a file this module follows from one file to the next). It has no tools of its own.

- A name alone means what the innermost block around it that declares it says: a local, a definition of the file, or an import, which is
  followed to the module it names and through every ``export { name } from`` and ``export *`` on the way. Types and values
  of one name are kept apart, as TypeScript does; the declarations it merges (an interface and a class, each signature of a
  function) are one.
- A member is looked for in what stands before its dot: a module, a class, an object, or a value whose type is written, or plainly
  made: a parameter's, a field's, what a function says it gives, what the function that a callback is given to says it calls it with.
- What the files do not write (a type that only a type check works out) is not guessed: the line patterns weigh that use, as where no
  tree is read.

Only the files on the way are read, each once a tool call, within the time that call has for this (_on_chain_time of the graph).
"""

import os
import re

S = None  # the files server's globals, set by register()

SUFFIXES = (".ts", ".tsx", ".d.ts", ".js", ".jsx", ".mjs", ".cjs")
LANGUAGES = ("javascript", "typescript")
MAX_DEEP = 14  # steps from one type to the next that are followed
_GLOBAL_OBJECTS = {"window", "globalThis", "self", "global"}  # what is put on one of these every file has by its name alone
_HOLD_MEMBERS = {"class", "function", "interface", "enum", "namespace"}  # what is declared with members of its own
_SPREAD = "..."  # among the entries of an object: where the last thing is spread in it (see andcode-files-syntax-js.py)
_FAR = 1 << 40  # where a name of the whole file ends (see andcode-files-syntax-js.py)
_OUTSIDE = ("outside",)  # something of the language or of a library: none of its members is the project's
# What a list gives back of what it holds, and what gives a list of the same.
_ONE_OF_A_LIST = {"shift", "pop", "at", "find", "findLast"}
_A_LIST_LIKE_IT = {"slice", "filter", "concat", "reverse", "sort", "splice", "toSorted", "toReversed", "values"}
_SEVERAL = ("several",)  # beside values of which one is meant, and nothing says which
_MORE = ("more",)  # beside values that others may be added to: what a list is written with
_CLOSED, _LIBRARY, _OPEN, _ONE_OF, _ADDED = "closed", "library", "open", "one of", "added"  # what is known of the members a type does not say itself
# Names of the language whose functions give nothing that they were given: numbers, texts, lists, what waits.
_GIVES_ITS_OWN = {"BigInt", "Boolean", "Date", "Math", "Number", "Promise", "RegExp", "String", "Symbol", "console", "parseFloat", "parseInt"}
# Types of the language that stand for what they are given, and the one that waits for it.
_SAME_AS = {"Partial", "Required", "Readonly", "NonNullable", "Pick", "Omit", "Extract", "Exclude", "NoInfer"}
_WAITS = {"Promise", "PromiseLike"}


class _Server:
    """The files server's globals, looked up when they are used, so what the server sets up later is seen too."""

    def __init__(self, namespace):
        self._namespace = namespace

    def __getattr__(self, name):
        try:
            return self._namespace[name]
        except KeyError:
            raise AttributeError(name) from None


def register(namespace):
    """Called by andcode-files-mcp.py with its globals."""
    global S  # skipcq: PYL-W0603 - the server it is loaded by, once
    S = _Server(namespace)


def _graph():
    return S.MODULES["andcode_files_graph"]


def _held(what):
    """What this tool call found out so far of [what] (see _kept of the graph)."""
    return _graph()._kept("js " + what)  # skipcq: PYL-W0212


def _asked(weigh, *asked):
    """What [weigh] says of [asked] within the time that the tool call has for this (_on_chain_time of the graph); None once that is spent, and for types that
    lead into each other without an end."""
    try:
        return _graph()._on_chain_time(weigh, *asked)  # skipcq: PYL-W0212
    except RecursionError:
        return None


# ----------------------------------------------------------------------------- the files


def _read(path):
    """What the tree said of the file [path] for this module, or None where no tree reads it."""
    if path not in _held("read"):
        _graph()._check_time()  # skipcq: PYL-W0212
    return _read_anyway(path)


def _read_anyway(path):
    """As _read, whether or not time is left for following names: for what the file itself says, which a rename must know."""
    known = _held("read")
    if path not in known:
        graph = _graph()
        language = graph._language(path)  # skipcq: PYL-W0212
        known[path] = _indexed(graph._reading(path, {"lang": language}, None)[0]) if language in LANGUAGES else None  # skipcq: PYL-W0212
    return known[path]


def _indexed(reading):
    """The part of a [reading] that is this module's, with its rows by name, or None."""
    said = reading and reading["js"]
    if said and "by" not in said:
        by, places, holders = {}, {}, {}
        for row in said["bound"]:
            by.setdefault(row[0], []).append(row)
            if row[4] == "at":
                places[row[5]] = row
        for holder, members in said["has"].items():
            for name, rows in members.items():
                holders.update({at: (holder, name) for at, _ in rows})
        said.update(by=by, places=places, holders=holders, kinds={at: held[2] for at, held in reading["def"].items()}, broken=bool(reading["err"]))
    return said


def _beside(stem):
    """The files of the module [stem], a path without its suffix: its own, or those of the folder's index."""
    known = _held("files")
    if stem not in known:
        inside = os.path.join(stem, "index")
        known[stem] = [stem + suffix for suffix in SUFFIXES if os.path.isfile(stem + suffix)] or [inside + suffix for suffix in SUFFIXES if os.path.isfile(inside + suffix)]
    return known[stem]


def _packages():
    """What the project calls its own modules besides their paths, or None."""
    graph = _graph()
    return graph._js_packages(getattr(graph._TREE_CALL, "root", None) or os.getcwd())  # skipcq: PYL-W0212


def _by_its_path(module, caller):
    """As _modules, for a module that is named by where it is from [caller]; a folder may have a package.json that says what it is."""
    path = os.path.normpath(os.path.join(os.path.dirname(caller), module))
    found, packages = _beside(S.PACKAGES.stem(path)) or _beside(path), _packages()
    if not found and packages is not None:
        found = [file for stem in sorted(packages.of_folder(path)) for file in _beside(stem)]
    return found or ([] if os.path.isfile(path) else None)  # a style sheet, a picture


def _modules(module, caller):
    """The files of the project that [module] is in the file [caller]; none where it is a library's, and None where nothing says which."""
    if module.startswith("."):
        return _by_its_path(module, caller)
    packages = _packages()
    inside = packages.inside(module, caller) if packages is not None else None
    if inside is None:
        return [] if packages is not None and packages.outside(module, caller) else None
    return [path for stem in sorted(inside) for path in _beside(stem)] or None


# ----------------------------------------------------------------------------- names


def _row_of(path, offset, name, space=None):
    """The rows of what [name] is bound to at the byte [offset] of the file [path], the innermost; of a [space], "t" a type or "v" a value, where one is given."""
    said = _read(path)
    rows = [row for row in said["by"].get(name, ()) if row[2] <= offset < row[3] and (space is None or row[1] in (space, "b"))] if said else []
    least = min((row[3] - row[2] for row in rows), default=0)
    return [row for row in rows if row[3] - row[2] == least]


def _of_the_space(targets, space):
    """[targets] without the ones that are only a type where a value is meant ([space] "v"), or only a value where a type is ("t"), if any is left: a module
    may export an interface and a constant of one name."""
    def fits(target):
        row = _read(target[1])["places"].get(target[2]) if target is not None and target[0] == "at" else None
        return row is None or row[1] in (space, "b")

    return [target for target in targets if fits(target)] or targets


def _targets(path, row):
    """What the [row] of a name of the file [path] stands for: [("at", file, place), ("all", file), ("is", file, type), _OUTSIDE or None, ...]."""
    how, where = row[4:]
    if how in ("import", "taken"):
        return _follow(path, *_read(path)["imports"][where])
    return [("at" if how == "at" else "alias" if how == "alias" else "local", path, where)]


def _follow(path, module, what):
    """What the file [path] gets where it takes [what] of [module]."""
    files = _modules(module, path)
    if files is None:
        return [None]
    if not files:
        return [_OUTSIDE]
    found = []
    for file in files:
        found += _whole(file) if what in ("*", "=") else _exported(file, what)
    return found or [None]


def _whole(path):
    """What ``require`` or ``import *`` gives of the file [path]: what it exports as one, with what is put on that (``module.exports.name = …``), else
    all of its exports."""
    found, said = _exported(path, "="), _read(path)
    rows = said["exports"] if said is not None else ()
    whole = {"=", "default"}.union(*(said["has"].get(what[1], ()) for name, how, what in rows if name == "=" and how == "is" and what is not None and what[0] == "lit"))
    return found if found and all(name in whole for name, _, _ in rows) else [*found, ("all", path)]


def _exported(path, name):
    """What the module [path] exports as [name], as _targets gives it; none where it has none of the name."""
    known, asked = _held("exported"), _held("asked for")
    if (path, name) in known:
        return known[path, name]
    _graph()._check_time()  # skipcq: PYL-W0212
    if (path, name) in asked:  # it leads back to itself
        asked["met"] = asked.get("met", 0) + 1
        return []
    asked[path, name] = True
    met = asked.get("met", 0)
    try:
        found = _find_export(path, name)
    finally:
        del asked[path, name]
    if met == asked.get("met", 0) or not asked.keys() - {"met"}:  # else what it leads back to has more to say
        known[path, name] = found
    return found


def _find_export(path, name):
    """As _exported, by the file's own exports, then by those of the modules whose exports it hands on, each looked at once."""
    said = _read(path)
    if said is None:
        return [None]
    found = _own_export(path, said, name)
    if name == "=":
        return found
    if name == "default":
        found = found or _exported(path, "=")
    broken = said["broken"]
    if not found and name != "default":
        found, broken = _handed_on_by_stars(path, said, name)
    found = found or name != "default" and _of_the_whole(path, name)
    return found or ([None] if broken or said["loose"] else [])  # what a module of Node exports is known when it runs


def _handed_on_by_stars(path, said, name):
    """(what the modules whose exports the file [path] hands on export as [name], whether one of them or the file cannot be read in full)."""
    found, seen, todo, broken = [], {path}, _starred(path, said, name), said["broken"]
    while todo:
        file = todo.pop()
        other = _read(file) if file not in seen else None
        seen.add(file)
        if other is not None:
            own = _own_export(file, other, name)
            found += own
            todo += [] if own else _starred(file, other, name)
            broken = broken or other["broken"]
    return found, broken


def _of_the_whole(path, name):
    """What the module [path] has as [name] by what it exports as one: ``module.exports = require("./list")``."""
    whole = [value for target in _exported(path, "=") if target not in (None, _OUTSIDE) for value in _value_at(target, 0)]
    return [("at", *place) for value in whole if _is_known(value) for place in _members(value, name)[0]]


def _own_export(path, said, name):
    """What the file [path] exports as [name] by saying so."""
    return [target for exported, how, what in said["exports"] if exported == name for target in _given(path, how, what)] or _declared_for_all(path, said, name)


def _starred(path, said, name):
    """The files that ``export * from`` in the file [path] names. One whose text has neither the name nor another star is left out, and not parsed."""
    known = _held("starred")
    found = []
    for module in said["stars"]:
        for file in _modules(module, path) or ():
            if file not in known:
                _graph()._check_time()  # skipcq: PYL-W0212
                text = S._read_text(file) or ""  # skipcq: PYL-W0212
                known[file] = text, re.search(r"export\s*\*", text) is not None
            if known[file][1] or name in known[file][0]:
                found.append(file)
    return found


def _declared_for_all(path, said, name):
    """What a ``.d.ts`` file gives as [name] without saying that it exports it."""
    rows = said["by"].get(name, ()) if path.endswith(".d.ts") else ()
    return [target for row in rows if row[3] == _FAR and row[4] == "at" for target in _targets(path, row)]


def _given(path, how, what):
    """What one export of the file [path] gives, by its row (see _Reader of andcode-files-syntax-js.py)."""
    if how == "of":
        return _follow(path, *what)
    if how == "by":
        rows = [row for row in _read(path)["by"].get(what, ()) if row[3] == _FAR]
        return [target for row in rows for target in _targets(path, row)] or [None]
    return [("at", path, what)] if how == "at" else [("is", path, what)]


def _alike(path, at):
    """The places of every declaration that is one with that at [at] of the file [path]: the signatures of a function, an interface and a class of one name."""
    said = _read(path)
    if said is None:
        return {at}
    row = said["places"].get(at)
    if row is not None:
        same = [other for other in said["by"][row[0]] if other[4] == "at" and other[2:4] == row[2:4]]
        both = any(other[1] == "b" for other in same)  # a class is a type and a value, and so one with an interface of its name; a constant is not
        return {other[5] for other in same if both or other[1] == row[1]}
    holder = said["holders"].get(at)
    if holder is None:
        return {at}
    static = {is_static for place, is_static in said["has"][holder[0]][holder[1]] if place == at}
    return {place for place, is_static in said["has"][holder[0]][holder[1]] if is_static in static}


# ----------------------------------------------------------------------------- values and types

# A value is one of: ("one", file, place) an object of the class or the interface declared there, ("class", file, place) that itself, also an
# enum or a namespace, ("object", file, place) an object literal or an object type, ("all", file) a module, ("function", file, type, place or None),
# ("list", file, type of each), ("later", file, type), _OUTSIDE, or None for one that is not known.


def _means(path, typed, deep=0):
    """The values that the type [typed], as written in the file [path], may be of."""
    if typed is None or deep > MAX_DEEP:
        return [None]
    known, key = _held("means"), (path, typed)
    if key not in known:
        _graph()._check_time()  # skipcq: PYL-W0212
        known[key] = [None]  # one that leads back to itself
        known[key] = _MEANT[typed[0]](path, typed, deep + 1) or [None]
    return known[key]


def _is_known(value):
    """Whether [value] is one of the project's, and not one that may be anything, or beside others."""
    return value is not None and value not in (_OUTSIDE, _SEVERAL, _MORE)


def _each(values, take):
    """What [take] gives of each of [values], in one list; what is not known stays so, and what a library makes of something is not known:
    it may be what it was given."""
    found = []
    for value in values:
        found += [None] if value is None or value == _OUTSIDE else [value] if value in (_SEVERAL, _MORE) else take(value)
    return list(dict.fromkeys(found))


def _named_by(targets, take):
    """As _each, for what names stand for: one of a library stays that."""
    return [value for target in targets for value in ([_OUTSIDE] if target == _OUTSIDE else _each([target], take))]


def _by_name(path, typed, deep):
    names, given, at = typed[1].split("."), typed[2], typed[3]
    rows = _row_of(path, at, names[0], "t" if len(names) == 1 else None)
    if not rows and _is_script(path):  # a comment of JavaScript names what a function makes by that function
        return [("one", path, row[5]) for row in _row_of(path, at, names[0], "v") if row[4] == "at"] or [None]
    if not rows:
        return [None] if _read(path)["broken"] else _of_the_language(path, names[-1], given, deep)
    targets = _of_the_space([target for row in rows for target in _targets(path, row)], "t" if len(names) == 1 else "v")
    for name in names[1:]:
        targets = [target for value in _named_by(targets, lambda target: _value_at(target, deep)) for target in _inside(value, name)]
    return _named_by(targets, lambda target: _one_of(target, deep))


def _of_the_language(path, name, given, deep):
    if name in _WAITS:
        return [("later", path, given[0] if given else None)]
    if name == "Awaited" and given:
        return _each(_means(path, given[0], deep), lambda value: _waited(value, deep))
    if name == "InstanceType" and given:
        return _each(_means(path, given[0], deep), lambda value: _made(value, deep))
    if name in _SAME_AS and given:
        return _means(path, given[0], deep)
    if name == "ReturnType" and given:
        return _means(path, ("call", given[0]), deep)
    return [_OUTSIDE]


def _one_of(target, deep):
    """What a value is whose type is what [target] declares."""
    how, path, where = (*target, None)[:3]
    said = _read(path)
    if how in ("local", "alias"):
        value = _means(path, said["types"].get(where), deep)
        return [("one", *each[1:]) if each is not None and each[0] == "class" else each for each in value]
    if how != "at":
        return [None]
    kind = said["kinds"].get(where)
    if kind == "type":
        return _means(path, said["types"].get(where), deep)
    return [("one", path, where)] if kind in ("class", "interface") else [_OUTSIDE] if kind == "enum" else [None]


def _value_at(target, deep):
    """What the value is that [target] names."""
    how, path, where = (*target, None)[:3]
    if how == "all":
        return [target]
    if how == "is":
        return _means(path, where, deep)
    said = _read(path)
    if how == "at" and said["kinds"].get(where) in ("class", "enum", "namespace"):
        return [("class", path, where)]
    values = _means(path, said["types"].get(where), deep)
    if how == "at":
        return [("function", path, each[2], where) if each is not None and each[0] == "function" else each for each in values]
    return values


def _chained(path, typed, deep):
    """What the names of [typed], ("of", names, at), lead to, one after another."""
    names, at = typed[1].split("."), typed[2]
    rows = _row_of(path, at, names[0], "v")
    if not rows:
        # What a library makes of something may be what it was given, and what is on the page's own object may be put there by the project.
        a_list = names[0] == "Array" and names.count("") == 1  # what is taken out of it is of what the list was made of
        unknown = "" in names and names[0] not in _GIVES_ITS_OWN and not a_list or names[0] in _GLOBAL_OBJECTS and len(names) > 1
        return [None] if unknown or names[0] in ("this", "super") or _read(path)["broken"] else [_OUTSIDE]
    targets = _of_the_space([target for row in rows for target in _targets(path, row)], "v")
    values = _named_by(targets, lambda target: _value_at(target, deep))
    for name in names[1:]:
        values = _all_called(values, deep) if name == "" else _each(values, lambda value, name=name: _member_values(value, name, deep))
    return values


def _all_called(values, deep):
    """What calling one of [values] gives. Which of the ways to call a function is meant, where they give different things, only a type check says."""
    given = _each(values, lambda value: _called(value, deep))
    ways = sum(value is not None and value[0] == "function" for value in values)
    return [*given, _SEVERAL] if ways > 1 and len(given) > 1 else given


def _called(value, deep):
    """What calling [value] gives; nothing for a module, beside which stands what it exports as one."""
    if value[0] == "all":
        return []
    if value[0] == "function":
        return _means(value[1], value[2][1], deep)
    if value[0] in ("one", "object"):
        return [each for path, at in _members(value, "()")[0] for each in _means(path, ("call", _read(path)["types"].get(at)), deep)] or [None]
    return [("one", *value[1:])] if value[0] == "class" else [None]


def _call_of(path, typed, deep):
    if typed[1] is None:
        return [None]
    return _all_called(_means(path, typed[1], deep), deep)


def _made(value, deep):
    """What ``new`` makes of [value]; see _called for a module."""
    if value[0] == "all":
        return []
    if value[0] == "class":
        return [("one", *value[1:])]
    if value[0] == "function" and value[3] is not None:
        return [("one", value[1], value[3])]
    if value[0] in ("one", "object"):
        return [each for path, at in _members(value, "new")[0] for each in _means(path, _read(path)["types"].get(at), deep)] or [None]
    return [None]


def _built(value, deep):
    """What the constructor of the class [value] takes, as a function."""
    if value[0] != "class":
        return [None]
    return [each for path, at in _members(("one", *value[1:]), "constructor")[0] for each in _means(path, _read(path)["types"].get(at), deep)] or [None]


def _given_to(path, typed, deep):
    """What stands at one place of what a function takes, ("arg", function, index)."""
    def taken(value):
        if value[0] in ("one", "object"):
            return [each for file, at in _members(value, "()")[0] for held in _means(file, _read(file)["types"].get(at), deep) if held for each in taken(held)] or [None]
        takes = value[2][2] if value[0] == "function" else ()
        if len(takes) <= typed[2] and not (takes and takes[-1] is not None and takes[-1][0] == "each"):  # ``...rest`` takes all that follow
            return [None]
        return _means(value[1], takes[min(typed[2], len(takes) - 1)], deep)

    return _each(_means(path, typed[1], deep), taken)


def _member_values(value, name, deep):
    """What the member [name] of [value] is."""
    if value[0] == "all":
        return _named_by(_exported(value[1], name), lambda target: _value_at(target, deep))
    if value[0] == "list":
        return [_of_a_list(value, name)]
    if value[0] == "class" and name == "prototype":
        return [("one", *value[1:])]
    found, more = _members(value, name)
    if not found and value[0] in ("one", "object"):  # ``{ [name: string]: Session }``
        found = _members(value, "[]")[0]
    if not found:
        return [_OUTSIDE] if more == _LIBRARY else [None]
    held = [each for path, at in found for each in _value_at(("at", path, at), deep)]
    return [*held, _MORE] if more == _ADDED else held


def _of_a_list(value, name):
    """The method [name] of a list, as a function: what it gives, and that it calls what it is given with one of the list."""
    each = value[2]
    more = ("or", (each, _MORE)) if name == "concat" and each is not None else each
    gives = each if name in _ONE_OF_A_LIST else ("array", more) if name in _A_LIST_LIKE_IT else None
    return "function", value[1], ("fn", gives, (("fn", None, (each,)),)), None


def _waited(value, deep):
    return _means(value[1], value[2], deep) if value[0] == "later" else [value]


def _one_each(value, deep):
    return _means(value[1], value[2], deep) if value[0] == "list" else [None]


def _above(path, typed, _):
    """What the class at typed[1] stands on, as ``super`` has it."""
    values = _stands_on(path, typed[1])
    return [("class", *each[1:]) if typed[2] and each is not None and each[0] == "one" else each for each in values]


def _made_by_itself(path, typed, _):
    """What ``this`` is in a function: an object of its own, where the file puts something on its prototype."""
    said = _read(path)
    return [("one", path, row[5]) for row in _row_of(path, typed[2], typed[1], "v") if row[4] == "at" and typed[1] in said["has"]]


def _together(path, typed, deep):
    return list(dict.fromkeys(value for each in typed[1] for value in _means(path, each, deep)))


_MEANT = {
    "none": lambda *_: [_OUTSIDE], "name": _by_name, "of": _chained, "call": _call_of, "arg": _given_to, "super": _above, "made": _made_by_itself,
    "or": _together, "and": _together, "more": lambda *_: [_MORE],
    "new": lambda path, typed, deep: _each(_means(path, ("of", *typed[1:]), deep), lambda value: _made(value, deep)),
    "make": lambda path, typed, deep: _each(_means(path, typed[1], deep), lambda value: _made(value, deep)),
    "built": lambda path, typed, deep: _each(_means(path, typed[1], deep), lambda value: _built(value, deep)),
    "asked": lambda path, typed, deep: _means(path, typed[1], deep), "taken": lambda path, typed, deep: _means(path, typed[1], deep),
    "fn": lambda path, typed, _: [("function", path, typed, None)], "lit": lambda path, typed, _: [("object", path, typed[1])],
    "self": lambda path, typed, _: [("class" if typed[2] else "one", path, typed[1])], "array": lambda path, typed, _: [("list", path, typed[1])],
    "await": lambda path, typed, deep: _each(_means(path, typed[1], deep), lambda value: _waited(value, deep)),
    "each": lambda path, typed, deep: _each(_means(path, typed[1], deep), lambda value: _one_each(value, deep)),
    "get": lambda path, typed, deep: _each(_means(path, typed[1], deep), lambda value: _member_values(value, typed[2], deep)),
    "mod": lambda path, typed, deep: _named_by(_follow(path, typed[1], "="), lambda target: _value_at(target, deep)),
    "own": lambda path, typed, deep: _named_by(_follow(path, typed[1], typed[2]), lambda target: _one_of(target, deep)),
}


# ----------------------------------------------------------------------------- members


def _stands_on(path, at):
    """What the class or the interface at [at] of the file [path] stands on, all of its declarations together."""
    said = _read(path)
    return [value for place in sorted(_alike(path, at)) for typed in said["on"].get(place, ((),))[0] for value in _means(path, typed)]


def _inside(value, name):
    """What [value], a module or a namespace, has as [name], as _targets gives it."""
    if value is None or value == _OUTSIDE:
        return [value]
    if value in (_SEVERAL, _MORE):
        return []
    if value[0] == "all":
        return _exported(value[1], name) or [None]
    return [("at", path, at) for path, at in _members(value, name)[0]] or [None]


def _in_namespace(path, at, name):
    """The places where the namespace at [at] of the file [path] declares [name]."""
    said = _read(path)
    last = _graph()._reading(path, {"lang": _graph()._language(path)}, None)[0]["def"][at][3]  # skipcq: PYL-W0212
    rows = [row for row in said["by"].get(name, ()) if row[4] == "at" and at < row[2] and row[3] <= last]
    widest = max((row[3] - row[2] for row in rows), default=0)
    return [(path, row[5]) for row in rows if row[3] - row[2] == widest]


def _members(value, name, seen=()):
    """([(file, place), ...] of what [value] has as [name], what is known besides: _CLOSED, _LIBRARY where what it stands on is not the
    project's, _OPEN where some of it is not known), from the nearest class that has one."""
    how = value[0]
    _graph()._check_time()  # skipcq: PYL-W0212
    if how == "all":
        return _exported_members(value[1], name)
    if how not in ("one", "class", "object", "function") or how == "function" and value[3] is None:
        return [], _LIBRARY
    path, at = value[1], value[3] if how == "function" else value[2]
    said = _read(path)
    if said is None or (path, at) in seen:
        return [], _CLOSED
    found = _own_members(path, at, name, how)
    if how == "object" and found and _is_spread_behind(said["has"].get(at, {}), found):
        return _spread_over(value, found, name, (*seen, (path, at)))
    if how == "function" and not found:
        return [], _OPEN if _is_script(path) else _CLOSED
    return (found, _CLOSED) if found else _from_above(value, name, (*seen, (path, at)))


def _exported_members(path, name):
    """As _members, for all that the module [path] exports."""
    targets = _of_the_space(_exported(path, name), "v")
    found, more = _told(targets)
    return sorted(found), more if targets else _CLOSED


def _is_spread_behind(entries, found):
    """Whether something is spread in the object with these [entries] behind the one at the places [found]."""
    return any(at > found[-1][1] for at, _ in entries.get(_SPREAD, ()))


def _spread_over(value, found, name, seen):
    """As _members, for an object that has [name] itself, at the places [found], and in which something is spread behind that."""
    over, more, sure = _last_spread(value, name, seen)
    return (over, more) if sure else ([*over, *found], _CLOSED if more == _CLOSED else _ADDED)


def _last_spread(value, name, seen):
    """As _members, for what is spread in the object [value], and whether that has [name] for sure: the last that must have it gives it, or one behind that
    which may."""
    found, more = [], _CLOSED
    for typed in reversed(_read(value[1])["on"].get(value[2], ((), ()))[1]):
        sure = True
        for each in _means(value[1], typed):
            rows, known = _members(each, name, seen) if _is_known(each) else ([], _OPEN)
            found += rows
            more = more if known == _CLOSED else _ADDED
            sure = sure and bool(rows) and not any(at in _read(path)["optional"] for path, at in rows)
        if sure:
            return list(dict.fromkeys(found)), more, True
    return list(dict.fromkeys(found)), more, False


def _own_members(path, at, name, how):
    """The places where what is declared at [at] of the file [path] declares its member [name]; of a class itself its static ones."""
    said, found = _read(path), []
    row = said["places"].get(at)
    for holder in [*sorted(_alike(path, at)), *([row[0]] if row is not None and row[3] == _FAR else [])]:
        found += [(path, place) for place, static in said["has"].get(holder, {}).get(name, ()) if how == "object" or static == (how in ("class", "function"))]
    if not found and how == "class":
        found = [place for each in sorted(_alike(path, at)) if said["kinds"].get(each) == "namespace" for place in _in_namespace(path, each, name)]
    return found


def _is_script(path):
    """Whether the file [path] is one of JavaScript, where anything may be put on an object later."""
    return _graph()._language(path) == "javascript"  # skipcq: PYL-W0212


def _from_above(value, name, seen):
    """As _members, for what the class or the object [value] has from what it stands on, or is said to be."""
    how, path, at = value
    more = _OPEN if _read(path)["broken"] or _is_script(path) else _CLOSED
    if name != "[]" and _own_members(path, at, "[]", how):
        more = _LIBRARY
    found, known, _ = _last_spread(value, name, seen) if how == "object" else ([], more, False)
    if found:
        return found, known
    more = _OPEN if known == _ADDED else more
    return _from_these(_under(value), how, name, more, seen)


def _from_these(values, how, name, more, seen):
    """As _members, for what something is that stands on [values]; [more] is what is known without them."""
    found = []
    for each in values:
        if each in (_SEVERAL, _MORE):
            continue
        if each is None or each == _OUTSIDE:
            more = _OPEN if each is None or more == _OPEN else _LIBRARY
            continue
        rows, known = _members(("class", *each[1:]) if how == "class" and each[0] == "one" else each, name, seen)
        found += rows
        more = known if known != _CLOSED and more != _OPEN else more
    return list(dict.fromkeys(found)), more


def _under(value):
    """What the class or the object [value] stands on, or is said to be."""
    how, path, at = value
    if how != "object":
        return _stands_on(path, at)
    return [each for typed in _read(path)["on"].get(at, ((), ()))[0] for each in _means(path, typed)]


def _holder_of(path, at):
    """("one" or "object", file, place) of what declares the member at [at] of the file [path], or None for what is no member."""
    said = _read(path)
    holder = said["holders"].get(at, (None,))[0] if said else None
    if isinstance(holder, str):
        holder = next((row[5] for row in said["by"].get(holder, ()) if row[4] == "at"), None)
    if holder is None:
        return None
    return ("one" if holder in said["places"] else "object", path, holder)


def _lineage(value):
    """{(file, place), ...} of [value] and of everything it stands on."""
    found, todo = set(), [value]
    while todo:
        each = todo.pop()
        if each is None or each[0] not in ("one", "class", "object") or each[1:3] in found:
            continue
        found |= {(each[1], place) for place in _alike(*each[1:3])} | {each[1:3]}
        todo += _under(each)
    return found


# ----------------------------------------------------------------------------- uses


def _meaning(site):
    """({(file, place), ...} of what the use [site] reaches, what is known besides, as _members says it; "asked" where the name is an entry of an object
    and what that is expected to have, "taken" where it is what a pattern takes or an attribute gives, "short" where it is a value and an entry of an object that nothing says the type of, "hidden" where it is a local value that may be anything,
    else ""). Worked out once a use."""
    if "js" not in site:
        name, at, kind, steps, _ = site["use"]
        path = site["path"]
        before = _read(path)["before"].get(at)
        if not steps:
            site["js"] = _meaning_alone(path, name, at, "t" if kind == "t" else "v", before, site.get("alone"))
        elif kind != "t":
            how = before[0] if before is not None else ""
            site["js"] = (*_through(path, before or _names_before(site), name), how if how in ("asked", "taken") else "")
        else:
            targets = [target for value in _means(path, _names_before(site)) for target in _inside(value, name)]
            site["js"] = (*_told(_of_the_space(targets, "t")), "")
    return site["js"]


def _meaning_alone(path, name, at, space, asked, alone=False):
    """As _meaning, for a [name] without anything before it; [asked] is the type of the object it is an entry of, in ``{ name }``. What a local
    is given does not count where it is for the name [alone]."""
    rows = _row_of(path, at, name, space)
    if not rows and _read(path)["broken"]:
        return set(), _OPEN, ""
    targets = _of_the_space([target for row in rows for target in _targets(path, row)], space)
    locals_ = {target for target in targets if target is not None and target[0] == "local"}
    found, more = _told([target for target in targets if not alone or target not in locals_] or [("own",)] * bool(targets))
    if locals_ and not found and more == _OPEN:
        return found, more, "hidden"  # by a value of that name, of which nothing says what it is
    return _asked_for(path, name, asked, found, more)


def _asked_for(path, name, asked, found, more):
    """As _meaning_alone, with what the type [asked] has as the [name] besides [found]."""
    held, known = _through(path, asked, name) if asked is not None else (set(), _CLOSED)
    return found | held, more, "" if held or known != _OPEN else "short"


def _names_before(site):
    """The type of what stands before the dot of the use [site], by its names."""
    steps = ["this" if step[0] == "this" else step[0] if step[0] == "super" else step[1] for step in site["use"][3]]
    return ("of", ".".join(steps), site["use"][1]) if all(step[0] != "expr" for step in site["use"][3]) else None


def _through(path, typed, name):
    """As _meaning, for the member [name] of a value of the type [typed]."""
    found, more = set(), _CLOSED
    values = _means(path, typed)
    for value in values:
        if value in (_SEVERAL, _MORE):
            continue
        rows, known = ([], _OPEN if value is None else _LIBRARY) if value is None or value == _OUTSIDE else _members(value, name)
        found.update(rows)
        more = known if more == _CLOSED or known in (_OPEN, _ADDED) else more
    if _MORE in values or None in values:
        return found, _ADDED if found else _OPEN
    return found, _ONE_OF if found and _SEVERAL in values else more


def _told(targets):
    """As _meaning, for a name that stands for [targets]. One that an export or a local gives a value is what that names, where it names something."""
    found = {(target[1], target[2]) for target in targets if target is not None and target[0] == "at"}
    unknown = None in targets
    for target in targets:
        if target is not None and target[0] in ("is", "local"):
            named = _named_by_value(target[1], target[2] if target[0] == "is" else _read(target[1])["types"].get(target[2]))
            found |= named or set()
            unknown = unknown or named is None or not named and target[0] == "is"  # ``exports.save = wrapped(save)``
    return found, _OPEN if unknown else _LIBRARY if not targets or _OUTSIDE in targets else _CLOSED


def _named_by_value(path, typed, deep=0):
    """The places that the value [typed] of the file [path] is by a name or by a member, ``require("./list").load``; None where that is not known."""
    if typed is None or typed[0] not in ("of", "get", "or", "more") or deep > MAX_DEEP:
        return set()
    _graph()._check_time()  # skipcq: PYL-W0212
    if typed == _MORE:
        return None
    if typed[0] == "or":
        each = [_named_by_value(path, one, deep + 1) for one in typed[1]]
        return set().union(*filter(None, each)) or (None if None in each else set())
    return _named_by_names(path, typed)


def _named_by_names(path, typed):
    """As _named_by_value, for ("of", names, at) or ("get", what has it, name)."""
    before, _, last = typed[1].rpartition(".") if typed[0] == "of" else (typed[1], "", typed[2])
    if not last:
        return set()
    if not before:
        return {(target[1], target[2]) for row in _row_of(path, typed[2], last, "v") for target in _targets(path, row) if target is not None and target[0] == "at"}
    found, more = _through(path, ("of", before, typed[2]) if typed[0] == "of" else before, last)
    return found or (None if more in (_OPEN, _ADDED) else set())


def level(site, candidate, peers):
    """
    The confidence (1 to 3) that the use [site], read by tree, reaches the definition [candidate], one of [peers]; 0 where it reaches another
    or none of the project's; None where the time for it is spent, or no tree read the candidate, and the line patterns decide.
    """
    return _asked(_level, site, candidate, peers)


def is_brought(site):
    """Whether the use [site] is of a name alone that its file takes from another module. As the other questions of a rename about one file, it takes none
    of the time for following names."""
    _read_anyway(site["path"])
    return _is_brought(site)


def _is_brought(site):
    path, (name, at, kind, steps, _) = site["path"], site["use"]
    rows = [] if steps else _row_of(path, at, name, "t" if kind == "t" else "v")
    return any(row[4] in ("import", "taken") or row[4] in ("local", "at") and _is_of_a_module(_read(path)["types"].get(row[5])) for row in rows)


def _is_of_a_module(typed):
    """Whether the value [typed] is taken out of what ``require`` gives."""
    while typed is not None and typed[0] in ("get", "await"):
        typed = typed[1]
    return typed is not None and typed[0] == "mod"


def stands_alone(node):
    """Whether the definition [node] is one that its name alone means where it is known, in a function or a namespace, and no member; see is_brought."""
    at, said = _place_of(node), _read_anyway(node.path)
    return at is not None and said is not None and at in said["places"] and at not in said["holders"]


def is_of_it(site, node):
    """Whether the use [site] of a name alone means the definition [node], by the blocks of its file: False for a parameter or a local of the name, None
    where the blocks do not say. See is_brought."""
    path, (name, at, _, steps, _) = site["path"], site["use"]
    said = _read_anyway(path)
    if steps or said is None:
        return None
    rows = _row_of(path, at, name)  # a type and a value of one name go together
    if path != node.path:
        return False if any(row[3] != _FAR for row in rows) else None
    mine = said["places"].get(_place_of(node))
    return any(row[4] == "at" and row[2:4] == mine[2:4] for row in rows) if mine is not None else None


def is_put_in(node):
    """Whether the definition [node] is an entry of an object literal."""
    return _is_a_member(node, "object")


def is_put_on(node):
    """Whether the definition [node] is one that is put on a value of its file later, and not on a function or a class: ``client.save = (x) => x``."""
    return _is_a_member(node, "value")


def _is_a_member(node, how):
    """Whether the definition [node] is a member of an "object", or of a "value"; see is_brought."""
    at, said = _place_of(node), _read_anyway(node.path)
    holder = said["holders"].get(at, (None,))[0] if said else None
    if holder is None:
        return False
    if how == "object":
        return not isinstance(holder, str) and holder not in said["places"] and holder not in said["kinds"]
    return isinstance(holder, str) and not any(said["kinds"].get(row[5]) in _HOLD_MEMBERS for row in said["by"].get(holder, ()) if row[4] == "at")


def is_handed_on(path, at, name):
    """Whether the [name] at the byte [at] of the file [path] is what an export of that file hands on of its own names: ``export { load as other }``;
    so too where the time to tell is spent."""
    return _asked(_is_handed_on, path, at, name) is not False


def _is_handed_on(path, at, name):
    said = _read(path)
    return said is not None and any(row[0] == at and row[1] == name and not row[2] for row in said["named"])


def is_settled(site):
    """Whether declarations of the project are found for the use [site], and nothing that it is called on is unknown: what [level] says then is no
    estimate of the line patterns."""
    said = _asked(_meaning, site)
    return said is not None and bool(said[0]) and said[1] == _CLOSED


def is_by_its_own_name(site):
    """Whether the use [site] has its name from the definition: not where a pattern takes that out of a module (``const { load } = await import("./list")``),
    or a module hands it on under this name (``export { default as load } from``). There a rename of the definition leaves it. True where nothing says so."""
    return _asked(_is_by_its_own_name, site) is not False


def _is_by_its_own_name(site):
    name, at, kind, steps, _ = site["use"]
    path = site["path"]
    if _read(path) is None or kind == "t" and steps:
        return True
    if not steps:
        rows = _row_of(path, at, name, "t" if kind == "t" else "v")
        return not rows or any(_row_keeps(path, row, name) for row in rows)
    modules = [value[1] for value in _means(path, _read(path)["before"].get(at) or _names_before(site)) if value is not None and value[0] == "all"]
    return not modules or any(_export_keeps(module, name) for module in modules)


def _row_keeps(path, row, name):
    """Whether what the [row] of [name] binds in the file [path] is called so all the way to its definition."""
    if row[4] != "import":
        return row[4] != "taken"
    module, what = _read(path)["imports"][row[5]]
    return what in ("*", "=") or what == name and any(_export_keeps(file, name) for file in _modules(module, path) or [path])


def _export_keeps(path, name, seen=None):
    """As _row_keeps, for what the module [path] exports as [name]; True where it is not seen to have that. [seen]: the modules asked before."""
    said, seen = _read(path), set() if seen is None else seen
    if said is None or path in seen:
        return said is None
    seen.add(path)
    given = [(how, what) for exported, how, what in said["exports"] if exported == name]
    return not given or any(_handed_on_as(path, how, what, name, seen) for how, what in given)


def _handed_on_as(path, how, what, name, seen):
    """As _export_keeps, for one export of the file [path], by its row."""
    if how == "of":
        return what[1] == name and any(_export_keeps(file, name, seen) for file in _modules(what[0], path) or ())
    if how != "by":
        return how == "at"
    return what == name and any(_row_keeps(path, row, name) for row in _read(path)["by"].get(name, ()) if row[3] == _FAR)


def real_name(site):
    """What the definition is called that the use [site] reaches by a name which an import gives it; else that name."""
    return _asked(_real_name, site) or site["use"][0]


def _real_name(site):
    if site["use"][3] or _read(site["path"]) is None:
        return None
    names = set()
    for path, at in _meaning(site)[0]:
        row = _read(path)["places"].get(at)
        names.add(row[0] if row is not None else None)
    return names.pop() if len(names) == 1 else None


def _place_of(candidate):
    """The first byte of the definition [candidate] in the reading of its file, or None."""
    known, key = _held("places"), (candidate.path, candidate.name, candidate.line)
    if key not in known:
        graph = _graph()
        reading = graph._reading(candidate.path, {"lang": candidate.lang}, None)[0]  # skipcq: PYL-W0212
        rows = graph._defined(reading, candidate.name, candidate.line) if reading else []  # skipcq: PYL-W0212
        known[key] = rows[0][0] if rows else None
    return known[key]


def _named_in(found, name):
    """The places that the members among [found] name: the function ``save`` of the entry in ``module.exports = { save }``, or of ``lib.save = save``; and
    a constant that only hands on what has its [name], ``const save = require("./list").save``."""
    named, todo = set(), [each for each in found if _holder_of(*each) is not None or _hands_on(*each, name)]
    while todo:
        path, at = todo.pop()
        typed = _read(path)["types"].get(at)
        for each in typed[1] if typed is not None and typed[0] == "or" else (typed,):
            more = (_named_by_value(path, each) or set()) - named
            named |= more
            todo += [one for one in more if _holder_of(*one) is not None or _hands_on(*one, name)]
    return named


def _hands_on(path, at, name):
    """Whether the constant at [at] of the file [path] is the member [name] of something: a constant for another name of the file is one of its own."""
    typed = _read(path)["types"].get(at)
    return typed is not None and (typed[0] == "get" and typed[2] == name or typed[0] == "of" and typed[1].endswith(f".{name}"))


def _named_by_entries(site):
    """As _named_in, for what the use [site] is found to reach; worked out once a use."""
    if "named" not in site:
        own = site.get("alone") and not site["use"][3]  # at a rename a constant keeps its name, whatever it is given
        site["named"] = set() if own else _named_in(_meaning(site)[0], site["use"][0])
    return site["named"]


def keeps_its_entry(site):
    """Whether the use [site] names the entry of an object that no module exports as itself: ``api.save()`` of ``const api = { save }``, which keeps its
    name where the function gets another."""
    return bool(_asked(_keeps_its_entry, site))


def _keeps_its_entry(site):
    if _modules_before(site):
        return False  # what a module exports has the name that the export gives it
    for path, at in _meaning(site)[0] if _named_by_entries(site) else ():
        holder = _holder_of(path, at)
        if holder is not None and not (holder[0] == "object" and holder[2] in _read(path)["moved"]):
            return True
    return False


def _level(site, candidate, peers):
    if candidate.lang not in LANGUAGES or _read(site["path"]) is None:
        return None
    at = _place_of(candidate)
    if at is None:
        return _level_of_a_stand_in(site, candidate)
    found, more, how = _meaning(site)
    if any((candidate.path, place) in found for place in _alike(candidate.path, at)):
        return _of_what_is_found(found, more, peers)
    if any((candidate.path, place) in _named_by_entries(site) for place in _alike(candidate.path, at)):
        return _of_what_is_found(found, more, peers)
    perhaps = _may_come_to(site, candidate, at, found, how)
    if perhaps:
        return perhaps
    if found:
        if more == _ADDED and _holder_of(candidate.path, at) is not None:
            return 1  # no more than what is found itself, see _of_what_is_found
        return 0 if how == "asked" else _akin(candidate.path, at, found)  # an entry of an object is one more of what overrides
    return _level_unsaid(site, candidate, at, peers, more, how)


def _may_come_to(site, candidate, at, found, how):
    """How sure the use [site] is of the [candidate] at [at] by what else is known than what it is [found] to reach; 0 where nothing is."""
    if how == "short" and _holder_of(candidate.path, at) is not None or _is_given_more(site, found):
        return 1
    return 2 if _is_wrapped(site, candidate, at, found) else 0


def _is_wrapped(site, candidate, at, found):
    """Whether the use [site] is of an entry of an object, or of what is put on something, that holds what is made of the function [candidate] at [at] of its
    file by a call: ``module.exports = { save: wrapped(save) }``."""
    if not site["use"][3] or candidate.name != site["use"][0] or _holder_of(candidate.path, at) is not None:
        return False
    held = [_read(path)["types"].get(place) for path, place in found if path == candidate.path and _holder_of(path, place) is not None and place not in _read(path)["kinds"]]
    return any(typed is None or typed[0] in ("call", "or") or typed[0] == "of" and typed[1].endswith(".") for typed in held)


def _is_given_more(site, found):
    """Whether the name alone of the use [site] is of a variable, one of [found], that a pattern gives something later: ``({ save } = require("./list"))``."""
    types = [_read(path)["types"].get(at) for path, at in found] if not site["use"][3] and not site.get("alone") else ()
    return any(typed is not None and (typed == _MORE or typed[0] == "or" and _MORE in typed[1]) for typed in types)


def _of_what_is_found(found, more, peers):
    """How sure a use is of each of [found]: less where one of several is meant, and where what is put into a list later may have another of [peers]."""
    if more != _ADDED:
        return 2 if more == _ONE_OF and len(found) > 1 else 3
    places = [(peer.path, _place_of(peer)) for peer in peers]
    return 1 if any(at is not None and (path, at) not in found and _holder_of(path, at) is not None for path, at in places) else 2


def _level_of_a_stand_in(site, candidate):
    """As _level, for a file that a rename counts among the homes of a definition, as it hands that on: [candidate] is where the name is brought from."""
    said = _read(candidate.path)
    if said is None:
        return None
    rows = [row for row in said["by"].get(candidate.name, ()) if row[3] == _FAR]
    mine = _told([*_exported(candidate.path, candidate.name), *(target for row in rows for target in _targets(candidate.path, row))])[0]
    found, more, _ = _meaning(site)
    if not mine or not found and more == _OPEN:
        return None
    return 3 if found & mine else 0


def _level_unsaid(site, candidate, at, peers, more, how):
    """As _level, for a use that no declaration of the project is found for; [more] and [how] are what _meaning says of it."""
    _, offset, kind, steps, _ = site["use"]
    narrowed = more != _OPEN and steps and _may_be_seen_as(site, candidate.path, at)
    everywhere = _is_everywhere(candidate, at)
    if more == _OPEN or narrowed or steps and everywhere:
        weighed = 1 if how else _by_pattern(site, candidate, at, peers, narrowed or kind != "r")
        return _of_a_module(site, candidate, at, weighed) if more == _OPEN and steps else weighed
    if steps or _row_of(site["path"], offset, site["use"][0]):
        return 0
    # A name that nothing in the file declares is a global one: one of the project's, or what a script may have made one.
    return 2 if everywhere else _by_pattern(site, candidate, at, peers, True)


def _modules_before(site):
    """The files of the modules that what stands before the dot of the use [site] is, where it is nothing else."""
    values = _means(site["path"], _read(site["path"])["before"].get(site["use"][1]) or _names_before(site)) if site["use"][3] else ()
    return {value[1] for value in values} if all(value is not None and value[0] == "all" for value in values) else set()


def _of_a_module(site, candidate, at, weighed):
    """What the line patterns [weighed] of a use of the [candidate], declared at [at], by the module that stands before the dot of the use [site]: one of Node
    that does not say in so many words that it exports the name has likely the one of its file; and where a function has a module of its own by the name
    of that, the patterns see only the last."""
    if _holder_of(candidate.path, at) is not None:
        return weighed
    modules = _modules_before(site)
    if modules:
        return 2 if candidate.path in modules else min(weighed, 1)
    first = site["use"][3][0]
    rows = _row_of(site["path"], site["use"][1], first[1], "v") if first[0] == "name" else ()
    return min(weighed, 1) if any(row[3] != _FAR for row in rows) else weighed


def _may_be_seen_as(site, path, at):
    """Whether what stands before the dot of the use [site] may be an object of the class that declares the member at [at] of the file [path], though it is
    said to be of what that stands on: ``if (shape instanceof Circle) shape.radius()``."""
    mine = _holder_of(path, at)
    if mine is None:
        return False
    typed = _read(site["path"])["before"].get(site["use"][1]) or _names_before(site)
    above = _lineage(mine)
    return any(value is not None and value[0] in ("one", "object") and value[1:3] in above for value in _means(site["path"], typed))


def _akin(path, at, found):
    """2 where a member of [found] is what the one at [at] of the file [path] overrides, or is overridden by it; 1 where both override another one's;
    0 for any other."""
    mine = _holder_of(path, at)
    if mine is None:
        return 0
    above, best = _lineage(mine), 0
    for each in filter(None, (_holder_of(*place) for place in found)):
        theirs = _lineage(each)
        best = max(best, 2 if each[1:] in above or mine[1:] in theirs else 1 if above & theirs else 0)
    return best


def _is_everywhere(candidate, at):
    """Whether the definition [candidate], at [at], or what it is a member of, is one that every file has, or that adds to what a library or another module
    declares: at the top of a script that is no module, in ``declare global`` or ``declare module``, or put on the page's own object."""
    said = _read(candidate.path)
    holder = said["holders"].get(at, (at,))[0]
    if holder in _GLOBAL_OBJECTS or any(first <= at <= last for first, last in said["added"]):
        return True
    row = said["places"].get(holder if not isinstance(holder, str) else at)
    alone = not (said["imports"] or said["exports"] or said["stars"])
    return alone and (isinstance(holder, str) or row is not None and (row[3] == _FAR or _is_in_a_namespace(said, row)))


def _is_in_a_namespace(said, row):
    """Whether what the [row] of a name declares stands in a namespace."""
    return any(kind == "namespace" and at < row[5] and said["places"][at][3] == _FAR and row[2] > at for at, kind in said["kinds"].items() if at in said["places"])


def _by_pattern(site, candidate, at, peers, alone):
    """What the line patterns make of the use [site] whose receiver nothing says the type of. That the project has one member of the name says
    something of a call; of what is only read, where [alone] is false, it does not."""
    graph = _graph()
    row = _read(candidate.path)["places"].get(at)
    if site["use"][3] and row is not None and row[3] != _FAR:
        return 0  # a function of a function's own is no member of anything
    bodiless = at in _read(candidate.path)["bodiless"]
    rivals = {(peer.path, peer.scope) for peer in peers if peer.lang in LANGUAGES and (bodiless or not _without_a_body(peer))}
    rivals.discard((candidate.path, candidate.scope))
    model = site["model"]
    caller = graph.Node(site["path"], graph._enclosing_of(model, site["reading"], site["line"], site["use"][4]), model["lang"])  # skipcq: PYL-W0212
    alone = alone and not rivals and not bodiless
    weighed = graph.assess(site, candidate, model, caller, graph._TREE_CALL.root, alone)  # skipcq: PYL-W0212
    return weighed or (1 if site["use"][3] else 0)


def _without_a_body(node):
    at = _place_of(node)
    return at is not None and at in _read(node.path)["bodiless"]


def subtypes(path, frontier):
    """
    [(first byte, kind, parent, confidence), ...] of the classes, the interfaces and the object literals of the file [path] that stand on one of [frontier],
    {name: node}: the literals that are said to be of it (``const square: Shape = { }``, ``{ } satisfies Shape``). None where the time for it is spent, or no
    tree read the file. "likely" is one whose name is that, and nothing says where it is from.
    """
    return _asked(_subtypes, path, frontier)


def _subtypes(path, frontier):
    said = _read(path)
    if said is None or said["broken"]:
        return None
    parents = {(node.path, place): name for name, node in frontier.items() if _place_of(node) is not None for place in _alike(node.path, _place_of(node))}
    found = []
    for at, (above, _) in sorted(said["on"].items()):
        kind = said["kinds"].get(at)
        for typed in above:
            if typed is None or kind is None and typed[0] not in ("name", "make"):
                continue
            meant, sure = _parent_among(path, typed, parents, frontier)
            if meant is not None:
                found.append((at, kind or ("class" if typed[0] == "make" else "object literal"), meant, sure))
    return found


def _parent_among(path, typed, parents, frontier):
    """(the name of the one of [frontier] that the type [typed] is, how sure that is), by its place among [parents], or by its name where nothing says
    where it is from; (None, 0) for none of them."""
    values = _means(path, typed)
    meant = [parents[each[1:3]] for each in values if each is not None and each[0] in ("one", "class") and each[1:3] in parents]
    if meant:
        return meant[0], 3
    named = _last_name(typed)
    return (named, 2) if None in values and named in frontier else (None, 0)


def _last_name(typed):
    """The last name that the type [typed] is written with, or None."""
    while typed is not None and typed[0] == "make":
        typed = typed[1]
    return typed[1].rpartition(".")[2] if typed is not None and typed[0] in ("name", "of") else None


def default_of(node):
    """The word that names the module which gives the definition [node] as its default, so that another file may call it anything; None where none does."""
    return _asked(_default_of, node)


def _default_of(node):
    at = _place_of(node) if node.lang in LANGUAGES else None
    if at is None or not {(node.path, place) for place in _alike(node.path, at)} & {target[1:] for target in _exported(node.path, "default") if target and target[0] == "at"}:
        return None
    stem = S.PACKAGES.stem(node.path)
    return os.path.basename(os.path.dirname(stem) if os.path.basename(stem) == "index" else stem)


def under_other_names(node, paths):
    """[(file, first byte, name), ...] of the uses in the files [paths] of the definition [node] by the name that an import there gives it: ``import { load as get }``,
    or any name where it is the module's default."""
    return _asked(_under_other_names, node, paths) or []


def _under_other_names(node, paths):
    at = _place_of(node) if node.lang in LANGUAGES else None
    if at is None:
        return []
    mine, graph = {("at", node.path, place) for place in _alike(node.path, at)}, _graph()
    return [use for path in paths if graph._language(path) in LANGUAGES for use in _renamed_in(path, node.name, mine)]  # skipcq: PYL-W0212


def _renamed_in(path, called, mine):
    """As _under_other_names, for the file [path] alone, of what is [called] so and is one of the targets [mine]."""
    said, graph, found = _read(path), _graph(), []
    names = {row[1] for row in said["named"] if row[2] and row[1] != called and row[3] in (called, "default")} if said else ()
    for name in sorted(names):
        rows = [row for row in said["by"].get(name, ()) if row[4] == "import" and mine.intersection(_targets(path, row))]
        uses = graph._reading(path, {"lang": graph._language(path)}, None)[0]["use"] if rows else ()  # skipcq: PYL-W0212
        found += [(path, use[1], name) for use in uses if use[0] == name and not use[3] and _row_of(path, use[1], name)[:1] == rows[:1]]
    return found


def named_on(path, start, end, name, targets):
    """
    ([node, ...] among [targets] that an import or an export written between the bytes [start] and [end] of the file [path] names as [name], whether
    it is an import, whether what it names is not known): ([], False, False) where nothing there does; None where the time for it is spent.
    """
    return _asked(_named_on, path, start, end, name, targets)


def _named_on(path, start, end, name, targets):
    said = _read(path)
    rows = [row for row in said["named"] if start <= row[0] <= end and row[1] == name] if said else []
    if not rows:
        return [], False, False
    reached = [target for _, _, module, there in rows for target in (_follow(path, module, there) if module else _given(path, "by", there))]
    found = _told(reached)[0]
    nodes = [node for node in targets if node.lang in LANGUAGES and found & {(node.path, place) for place in _alike(node.path, _place_of(node))}]
    return nodes, rows[0][2] is not None, None in reached
