"""Targeted reading tools for the and-code-files MCP server (stdlib only).

Loaded by ``andcode-files-mcp.py`` from the same folder. It adds:

- ``files_read_symbol``: the source of a function, method or class by name
  (``render``, ``Report.render``, ``/Report/render``, ``render[1]``), or of
  whatever encloses a file and line, with its doc comment and annotations, the
  imports the body uses and, when it is too long, a list of its members.
  Several names in one call.
- ``files_read_slices``: several line ranges, from one or many files, in one
  call (``src/a.kt:120-180``, ``src/a.kt:120``, ``src/a.kt:-40``,
  ``src/a.kt#L10-L20`` or ``{path, start, end}``).

Both answer what an agent would otherwise get by reading whole files one call
at a time, at a fraction of the tokens and turns:

- No index of its own. Definitions and where each one ends come from the call
  graph's per-file models (cached in the runtime, reused until a file changes)
  when andcode-files-graph.py is installed, else from the server's own symbol
  finder; where the guest has tree-sitter and the language's grammar, both
  read the file's syntax tree.
- One reply budget (max_chars) is shared fairly: a short piece keeps all of
  itself, and what it leaves goes to the long ones. A piece that is cut says
  which lines are left and how to ask for them.
- Overlapping or touching ranges of a file are merged, a bad path or range
  reports its own error without failing the rest, and long lines are shortened.
"""

import json
import os
import re
from pathlib import Path

DEFAULT_READ_CHARS = 20000
MAX_ITEMS = 50
MAX_NAMES = 20
MAX_LINE_CHARS = 2000
MAX_LEADING_LINES = 40
MAX_IMPORT_LINES = 40
MAX_MEMBERS = 40
DEFAULT_MAX_MATCHES = 3
CUT_NOTE_RESERVE = 200

C_LIKE = {"kotlin", "java", "javascript", "typescript", "go", "rust", "swift", "c", "cpp", "csharp", "dart", "scala", "php"}
COMMENT_LEADS = ("//", "/*", "*", "*/", "#", "--", "@", "#[", "'''", '"""')

_IMPORT_START = re.compile(
    r"^\s*(?:import\b|from\s+\S+\s+import\b|using\b|#\s*include\b|use\b|export\s+(?:\*|\{[^}]*\})\s+from\b)"
    r"|^\s*(?:const|let|var)\s+[^=]+=\s*require\s*\(\s*['\"]"
)
_PACKAGE_LINE = re.compile(r"^\s*(?:package|namespace)\s+[\w.\\]+")
_QUOTED = re.compile(r"'[^']*'|\"[^\"]*\"|`[^`]*`")
_WORD = re.compile(r"[A-Za-z_$][\w$]*")
_SLICE_TEXT = re.compile(r"^(?P<path>.+?)(?::(?P<start>\d*)(?:-(?P<end>\d*|\$))?)?$")
_SLICE_ANCHOR = re.compile(r"^(?P<path>.+?)#L(?P<start>\d+)(?:-L?(?P<end>\d+))?$")
_NAME_INDEX = re.compile(r"\[(\d+)\]\s*$")


class _Server:
    """The live globals of the files server, so a patched helper there is seen here too."""

    def __init__(self, namespace):
        self.__dict__["_ns"] = namespace

    def __getattr__(self, name):
        return self._ns[name]


S = None  # set by register()


# ----------------------------------------------------------------------------- shared output


def _cell(text):
    """One source line as shown: tabs kept, a very long line (minified code) shortened."""
    text = text.rstrip("\r\n")
    if len(text) > MAX_LINE_CHARS:
        return text[:MAX_LINE_CHARS] + f" … [{len(text) - MAX_LINE_CHARS} more characters]"
    return text


class Piece:
    """
    One block of the reply: header lines that are always shown, then numbered rows (line number and
    text, or None for a gap), then footer lines. [render] fits it into a character limit, cutting
    rows from the end and saying which lines are left; [cut_foot] is shown only when it cuts and
    there is room. [ranges] are the line ranges asked for, when the rows may stop short of them.
    """

    def __init__(self, path, head, rows, foot=(), numbers=True, ranges=None):
        self.path = path
        self.head = list(head)
        self.rows = list(rows)
        self.foot = list(foot)
        self.cut_foot = []
        self.numbers = numbers
        self.ranges = [list(r) for r in ranges] if ranges else None
        last = max([n for n, _ in self.rows if n] + [r[1] for r in self.ranges or []] + [0])
        self.width = len(str(last)) if last else 1

    def _row(self, number, text):
        if number is None:
            return " " * self.width + "\t⋮" if self.numbers else "⋮"
        return f"{number:>{self.width}}\t{text}" if self.numbers else text

    def full_size(self):
        size = sum(len(line) + 1 for line in self.head + self.foot) + sum(len(self._row(n, t)) + 1 for n, t in self.rows)
        return size + (CUT_NOTE_RESERVE if self._left(len(self.rows)) else 0)

    def _left(self, kept):
        """The line ranges asked for but not among the first [kept] rows, as [[first, last]]."""
        shown = [n for n, _ in self.rows[:kept] if n]
        if self.ranges is not None:
            top = shown[-1] if shown else 0
            return [[max(low, top + 1), high] for low, high in self.ranges if high > top]
        runs = []
        for number, _ in self.rows[kept:]:
            if number is None:
                continue
            if runs and number == runs[-1][1] + 1:
                runs[-1][1] = number
            else:
                runs.append([number, number])
        return runs

    def _note(self, runs, short):
        if not runs:
            return "… cut at the reply budget; raise max_chars"
        spans = ", ".join(f"{a}-{b}" if a != b else str(a) for a, b in runs[:4]) + (", …" if len(runs) > 4 else "")
        if short:
            return f"… lines {spans} not shown"
        shown = S._show(self.path)
        asks = ", ".join(f"'{shown}:{a}-{b}'" for a, b in runs[:2])
        return f"… lines {spans} not shown (reply budget); read them with files_read_slices [{asks}] or raise max_chars"

    def render(self, limit):
        lines = list(self.head)
        rows = [self._row(n, t) for n, t in self.rows]
        size = sum(len(line) + 1 for line in lines + rows + self.foot)
        if size <= limit and not self._left(len(rows)):
            return "\n".join(lines + rows + self.foot)
        fixed = sum(len(line) + 1 for line in lines + self.foot)
        extra = sum(len(line) + 1 for line in self.cut_foot)
        foot = self.foot + (self.cut_foot if fixed + extra + CUT_NOTE_RESERVE < limit else [])
        short = fixed + CUT_NOTE_RESERVE > limit
        budget = limit - sum(len(line) + 1 for line in lines + foot) - (60 if short else CUT_NOTE_RESERVE)
        kept = 0
        used = 0
        while kept < len(rows) and used + len(rows[kept]) + 1 <= budget:
            used += len(rows[kept]) + 1
            kept += 1
        while kept and self.rows[kept - 1][0] is None:
            kept -= 1
        return "\n".join(lines + rows[:kept] + [self._note(self._left(kept), short)] + foot)


def _fair_shares(sizes, budget):
    """Splits [budget] so each piece gets what it needs or an equal share of what is left, whichever is less."""
    shares = [0] * len(sizes)
    remaining = budget
    order = sorted(range(len(sizes)), key=lambda i: sizes[i])
    for done, index in enumerate(order):
        fair = remaining // (len(sizes) - done)
        shares[index] = min(sizes[index], fair)
        remaining -= shares[index]
    return shares


def _assemble(head, pieces, max_chars):
    """[head] lines, then every piece within its fair share of [max_chars], separated by blank lines."""
    head_text = "\n".join(head)
    budget = max(0, max_chars - len(head_text) - 2 * len(pieces) - 1)
    shares = _fair_shares([p.full_size() if isinstance(p, Piece) else len(p) for p in pieces], budget)
    out = [head_text] if head_text else []
    for piece, share in zip(pieces, shares, strict=True):
        out.append(piece.render(share) if isinstance(piece, Piece) else S._clip(piece, max(share, 80)))
    # Headers of many tiny shares can still add up past the budget: a hard cut, note included, is the last word.
    text = "\n\n".join(out)
    if len(text) <= max_chars:
        return text
    note = "\n… cut at the reply budget; raise max_chars"
    room = max(0, max_chars - len(note))
    cut = text.rfind("\n", 0, room)
    return text[: cut if cut > 0 else room] + note


# ----------------------------------------------------------------------------- symbols


def _graph():
    modules = S._ns.get("MODULES") or {}
    return modules.get("andcode_files_graph")


def _models(paths):
    """{str(path): {"lang", "syms": [{n, k, s, e, sc}]}} with every symbol's last line filled in."""
    graph = _graph()
    if graph is not None:
        try:
            # The graph keeps properties and values apart from what it walks; a reader looks for both.
            return {path: dict(model, syms=model["syms"] + model.get("vals", [])) for path, model in graph.models_for(paths).items()}
        except Exception:  # noqa: BLE001 - fall back to the server's own symbol finder
            pass
    tagged = S.symbols_for([Path(p) for p in paths])
    models = {}
    for path in paths:
        symbols = tagged.get(str(Path(path).resolve()))
        text = S._read_text(path)
        if not symbols or text is None:
            continue
        lang = S.SOURCE_EXTENSIONS.get(Path(path).suffix.lower(), "")
        syms = [{"n": s["name"], "k": s["kind"], "s": s["line"], "e": s.get("end"), "sc": s.get("scope") or "", "cp": s.get("companion")} for s in symbols]
        _fill_ends(syms, S.text_lines(text), lang)
        models[str(path)] = {"lang": lang, "syms": syms}
    return models


def _indent(line):
    return len(line) - len(line.lstrip())


def _fill_ends(syms, lines, lang):
    """Each symbol's last line, without the call graph: its brace block in brace languages, else its indented body."""
    for symbol in syms:
        if symbol.get("e"):
            continue
        start = symbol["s"]
        end = None
        if lang in C_LIKE:
            depth = 0
            opened = False
            for number in range(start, len(lines) + 1):
                code = re.sub(r"//.*$", "", _QUOTED.sub('""', lines[number - 1]))
                for char in code:
                    if char == "{":
                        depth += 1
                        opened = True
                    elif char == "}":
                        depth -= 1
                if opened and depth <= 0:
                    end = number
                    break
                if not opened and number - start >= 8:
                    break
        if end is None:
            base = _indent(lines[start - 1]) if start - 1 < len(lines) else 0
            end = start
            for number in range(start + 1, len(lines) + 1):
                line = lines[number - 1]
                if not line.strip():
                    continue
                if _indent(line) > base:
                    end = number
                else:
                    break
        symbol["e"] = max(end, start)


def _parse_name(text):
    """'Report.render', 'Report/render', 'Report::render', 'Report#render', '/Report/render', 'render[1]'."""
    text = str(text).strip()
    index = None
    match = _NAME_INDEX.search(text)
    if match:
        index = int(match.group(1))
        text = text[: match.start()].strip()
    absolute = text.startswith("/")
    parts = S.name_parts(text, r"::|[./#\\]")
    return parts, absolute, index


def _chain(symbol):
    return (symbol["sc"].split(".") if symbol["sc"] else []) + [symbol["n"]]


def _matches_name(symbol, path, parts, absolute):
    chains = []
    for scope in S.scope_variants(symbol["sc"], symbol.get("cp")):
        chain = scope + [symbol["n"]]
        chains.append(chain)
        # A file's own name may lead the path, as in Python's module.function: greeter.main.
        chains.append([Path(path).stem] + chain)
    for chain in chains:
        if absolute and chain == parts:
            return True
        if not absolute and len(parts) <= len(chain) and chain[-len(parts) :] == parts:
            return True
    return False


def _qualified(symbol):
    return ".".join(_chain(symbol))


def _innermost(model, line):
    best = None
    for symbol in model["syms"]:
        if symbol["s"] <= line <= symbol["e"] and (best is None or symbol["s"] >= best["s"]):
            best = symbol
    return best


def _leading(lines, start):
    """First line of the doc comment, annotations and decorators right above line [start]."""
    if start - 1 > len(lines) or start < 2:
        return start
    base = _indent(lines[start - 1])
    first = start
    in_block = False
    for number in range(start - 1, max(0, start - 1 - MAX_LEADING_LINES), -1):
        line = lines[number - 1]
        stripped = line.strip()
        if not stripped:
            break
        indent = _indent(line)
        if stripped.endswith("*/") and not stripped.startswith("/*"):
            in_block = True
        if in_block or (stripped.startswith(COMMENT_LEADS) and indent in (base, base + 1)):
            if stripped.startswith("/*"):
                in_block = False
            first = number
            continue
        break
    return first


def _import_statements(lines, model):
    """[(first line, last line, text)] of the file's top-level import statements, and its package line."""
    inside = sorted((s["s"], s["e"]) for s in model["syms"])
    statements = []
    package = None
    number = 1
    span = 0
    while number <= len(lines):
        while span < len(inside) and inside[span][1] < number:
            span += 1
        if span < len(inside) and inside[span][0] <= number <= inside[span][1]:
            number = inside[span][1] + 1
            continue
        line = lines[number - 1]
        if package is None and _PACKAGE_LINE.match(line):
            package = (number, number, line)
        if _IMPORT_START.match(line):
            first = number
            text = line
            balance = text.count("(") + text.count("{") - text.count(")") - text.count("}")
            while balance > 0 and number < len(lines) and number - first < 60:
                number += 1
                text += "\n" + lines[number - 1]
                balance += lines[number - 1].count("(") + lines[number - 1].count("{")
                balance -= lines[number - 1].count(")") + lines[number - 1].count("}")
            statements.append((first, number, text))
        number += 1
    return package, statements


def _last_segment(item):
    item = item.strip().strip(";").strip()
    item = re.sub(r"^(?:type|static|func|const|function)\s+", "", item)
    alias = re.search(r"\bas\s+([A-Za-z_$][\w$]*)\s*$", item)
    if alias:
        return alias.group(1)
    words = [w for w in re.split(r"::|[.\\/\s]", item) if w]
    return words[-1] if words else None


def _without_comments(text, lang):
    """[text], an import statement on one line, without its comments. Only outside the quoted parts: a
    name must not be taken from one (`import json  # noqa`, `import x.Foo // the foo`)."""
    parts = re.split(r"(" + _QUOTED.pattern + r")", text)
    marker = "//" if lang in C_LIKE else "#"
    for index in range(0, len(parts), 2):
        parts[index] = re.sub(r"/\*.*?\*/", " ", parts[index])
        parts[index] = re.sub(re.escape(marker) + r".*", "", parts[index])
    return "".join(parts)


def _imported_names(text, lang):
    """The names an import statement brings in, or None when that cannot be told (wildcards, includes)."""
    flat = _without_comments(" ".join(text.split()), lang)
    # C includes bring in what the header declares, and C# usings open whole namespaces.
    if re.match(r"\s*#\s*include", flat) or lang == "csharp":
        return None
    star_alias = re.search(r"\*\s+as\s+([A-Za-z_$][\w$]*)", flat)
    if star_alias:
        return {star_alias.group(1)}
    if lang == "go":
        names = set()
        # `import "fmt"` on one line: the keyword itself is no alias.
        for alias, module in re.findall(r"(?:(\w+|\.)\s+)?\"([^\"]+)\"", re.sub(r"^\s*import\s+", "", flat)):
            if alias in (".", "_"):
                return None
            names.add(alias or module.rsplit("/", 1)[-1])
        return names or None
    if "*" in _QUOTED.sub("", flat):
        return None
    if lang == "python":
        from_import = re.match(r"\s*from\s+\S+\s+import\s+(.*)$", flat)
        if from_import:
            items = from_import.group(1).strip().strip("()").split(",")
            return {name for name in (_last_segment(i) for i in items) if name}
        names = set()
        for item in re.sub(r"^\s*import\s+", "", flat).split(","):
            alias = re.search(r"\bas\s+(\w+)\s*$", item)
            names.add(alias.group(1) if alias else item.strip().split(".")[0])
        return {n for n in names if n}
    required = re.match(r"\s*(?:const|let|var)\s+(.+?)\s*=\s*require", flat)
    if required:
        target = required.group(1)
        if target.startswith("{"):
            return {_last_segment(i.replace(":", " as ")) for i in target.strip("{} ").split(",") if i.strip()} - {None}
        return {target.strip()}
    body = _QUOTED.sub("", flat)
    body = re.sub(r"^\s*(?:import|use|using|export)\s+(?:static\s+|type\s+)?", "", body)
    body = re.sub(r"\s+from\s*;?\s*$", "", body)
    if not body.strip():
        return None  # import 'side-effect'
    names = set()
    braces = re.search(r"\{([^}]*)\}", body)
    if braces:
        names.update(_last_segment(i) for i in braces.group(1).split(",") if i.strip())
        before = body[: braces.start()].strip().rstrip(",").strip()
        if before and not before.endswith(("::", ".", "\\")):
            names.add(_last_segment(before))
    else:
        names.add(_last_segment(body))
    return {n for n in names if n and n != "self"} or None


def _imports_for(lines, model, body_text, mode):
    """Header and rows of the import lines to show with a body: none, all, or those whose names it uses."""
    if mode == "none":
        return "", []
    package, statements = _import_statements(lines, model)
    if not statements and package is None:
        return "", []
    words = set(_WORD.findall(body_text))
    kept = []
    for first, final, text in statements:
        names = _imported_names(text, model.get("lang", ""))
        if mode == "all" or names is None or names & words:
            kept.append((first, final))
    rows = []
    if package is not None:
        rows.append((package[0], _cell(lines[package[0] - 1])))
    count = 0
    for first, final in kept:
        for number in range(first, final + 1):
            if count >= MAX_IMPORT_LINES:
                break
            if rows and rows[-1][0] is not None and rows[-1][0] + 1 < number:
                rows.append((None, ""))
            rows.append((number, _cell(lines[number - 1])))
            count += 1
    label = f"imports: {len(kept)} of {len(statements)}" + (" (those the body uses)" if mode == "used" and len(kept) < len(statements) else "")
    if count >= MAX_IMPORT_LINES and sum(f - s + 1 for s, f in kept) > count:
        label += f", first {MAX_IMPORT_LINES} lines shown"
    return label, rows


def _members(model, symbol):
    """The definitions directly inside [symbol], as short lines."""
    inner_scope = _qualified(symbol)
    inside = [s for s in model["syms"] if symbol["s"] < s["s"] <= symbol["e"]]
    direct = [s for s in inside if s["sc"] == inner_scope] or inside
    shown = []
    for member in direct[:MAX_MEMBERS]:
        span = f"{member['s']}-{member['e']}" if member["e"] and member["e"] != member["s"] else str(member["s"])
        shown.append(f"  {span} {member['k']} {member['n']}")
    if len(direct) > MAX_MEMBERS:
        shown.append(f"  … {len(direct) - MAX_MEMBERS} more")
    return shown


def _extent(lines, symbol):
    """(first line with its doc comment and annotations, definition line, last line) of [symbol]."""
    start, end = symbol["s"], min(symbol["e"] or symbol["s"], len(lines))
    return _leading(lines, start), start, end


def _symbol_piece(path, model, symbol, lines, imports, body, import_text):
    """One definition. [import_text] is the code whose imports to show, or None when shown above."""
    first, start, end = _extent(lines, symbol)
    body_rows = [(n, _cell(lines[n - 1])) for n in range(first, end + 1)]
    shown = S._show(path)
    head = [f"== {shown}:{start}-{end} {symbol['k']} {_qualified(symbol)} ({end - start + 1} lines)"]
    rows = []
    if imports != "none" and import_text is not None:
        label, import_rows = _imports_for(lines, model, import_text, imports)
        if import_rows:
            head.append(label)
            rows.extend(import_rows)
            if import_rows[-1][0] is not None and import_rows[-1][0] + 1 < first:
                rows.append((None, ""))
    elif imports != "none":
        head.append("imports: shown with the first definition from this file above")
    members = _members(model, symbol)
    foot = []
    if not body:
        signature_end = first
        for number in range(start, min(end, start + 6) + 1):
            signature_end = number
            if "{" in lines[number - 1] or lines[number - 1].rstrip().endswith((":", "=")):
                break
        rows.extend(body_rows[: signature_end - first + 1])
        if end > signature_end:
            rows.append((None, ""))
        foot = (["members:"] + members) if members else []
        return Piece(path, head, rows, foot)
    rows.extend(body_rows)
    piece = Piece(path, head, rows, foot)
    if members:
        # When a long class or object is cut, its member list still tells what is left and where.
        piece.cut_foot = ["members:"] + members
    return piece


def _the_file(file_arg, root=None):
    """The file an argument names, which has to be one. A relative file is taken from the current directory, as
    every path is, and then from [root] when one is given: an agent that passed a folder in path hands back a
    file it sees inside it, and `no such file or directory` for a file that is there reads as a tool fault."""
    given = str(file_arg)
    try:
        target = S._resolve(given)
    except S.ToolError:
        target = None
    if (target is None or not target.is_file()) and root is not None and not os.path.isabs(given):
        under = Path(root, given)
        if under.is_file():
            return S._resolve(under)  # skipcq: PYL-W0212
    if target is None or not target.is_file():
        raise S.ToolError("file must be a file")
    return target


def _files_mentioning(root, needles):
    """{needle: [source files under [root] that contain it]}. Every file is read once, whatever the
    number of needles: with twenty names that is twenty times fewer reads."""
    shared = S._ns.get("files_mentioning")
    if shared is not None:
        return shared(root, needles)
    found = {needle: [] for needle in needles}
    for path in S.list_files(root):
        if path.suffix.lower() not in S.SOURCE_EXTENSIONS:
            continue
        data = S._read_bytes(path, S.MAX_PARSE_BYTES)
        if data is None:
            continue
        for needle in needles:
            if needle.encode() in data:
                found[needle].append(path)
    return found


def _names_arg(raw):
    """
    [raw], the name argument, with a list that came as its JSON text read back into a list. The schema
    takes a string or a list, and some clients send a list for such a field as one string:
    '["Report", "render"]' was looked up as a single name and never found.
    """
    if isinstance(raw, str) and raw.strip().startswith("[") and raw.strip().endswith("]"):
        try:
            parsed = json.loads(raw)
        except ValueError:
            return raw
        if isinstance(parsed, list) and all(isinstance(name, str) for name in parsed):
            return parsed
    return raw


# Names, a line or both, each with its own answer; the complexity predates lines being split as the graph splits them. skipcq: PY-R1000
def tool_read_symbol(args):
    raw = _names_arg(args.get("name"))
    names = [raw] if isinstance(raw, str) else list(raw or [])
    names = [str(n).strip() for n in names if str(n).strip()][:MAX_NAMES]
    file_arg = args.get("file")
    line = args.get("line")
    line = None if line in (None, "") else S._int(args, "line", 1, high=10**9)
    if not names and not (file_arg and line):
        raise S.ToolError("give name (one or a list), or file and line for the definition around that line")
    root = S._resolve(args.get("path"))
    kind = str(args.get("kind") or "").strip().lower()
    imports = str(args.get("imports") or "used").strip().lower()
    if imports not in ("used", "all", "none"):
        raise S.ToolError("imports must be used, all or none")
    body = args.get("body", True) is not False
    max_matches = S._int(args, "max_results", DEFAULT_MAX_MATCHES, high=50)
    max_chars = S._int(args, "max_chars", DEFAULT_READ_CHARS, low=500, high=200000)
    texts = {}

    def lines_of(path):
        if path not in texts:
            texts[path] = S.text_lines(S._read_text(path) or "")  # skipcq: PYL-W0212
        return texts[path]

    chosen = []
    notes = []
    # Without a file, the names are looked for in every source file under the root.
    needles = {parts[-1] for parts in (_parse_name(name)[0] for name in names) if parts}
    candidates = _files_mentioning(root, needles) if needles and not file_arg else None
    if not names:
        path = _the_file(file_arg, root)
        model = _models([path]).get(str(path))
        symbol = _innermost(model, line) if model else None
        if symbol is None:
            return f"{S._show(path)}:{line} is not inside a function, method or class this tool can find."
        chosen.append((str(path), model, symbol))
    for name in names:
        parts, absolute, index = _parse_name(name)
        if not parts:
            notes.append(f"{name!r}: not a name")
            continue
        if file_arg:
            files = [_the_file(file_arg, root)]
        else:
            files = candidates[parts[-1]]
        models = _models(files)
        hits = []
        for key in sorted(models):
            model = models[key]
            for symbol in model["syms"]:
                if symbol["n"] == parts[-1] and _matches_name(symbol, key, parts, absolute) and (not kind or symbol["k"] == kind):
                    hits.append((key, model, symbol))
        hits.sort(key=lambda hit: (hit[0], hit[2]["s"]))
        if line is not None and hits:
            # The definition around (or else nearest to) a line, e.g. one from a stack trace or a search hit.
            hits.sort(key=lambda hit: (not (hit[2]["s"] <= line <= hit[2]["e"]), abs(hit[2]["s"] - line)))
            hits = hits[:1]
        if index is not None:
            if index >= len(hits):
                notes.append(f"{name!r}: only {len(hits)} definition(s), numbered from 0")
                continue
            hits = [hits[index]]
        if not hits:
            where = S._show(file_arg) if file_arg else S._show(root)
            notes.append(f"{name!r}: no definition found under {where}; files_find_symbol with exact: false finds partial names")
            continue
        chosen.extend(hits[:max_matches])
        if len(hits) > max_matches:
            rest = [f"{S._show(key)}:{symbol['s']} {symbol['k']} {_qualified(symbol)}" for key, _, symbol in hits[max_matches:]]
            more = f"{name!r}: {len(hits)} definitions, first {max_matches} shown; pick one with name[i] (from 0), file, line or a qualified name. Others:"
            notes.append("\n".join([more] + [f"  {r}" for r in rest[:30]] + ([f"  … {len(rest) - 30} more"] if len(rest) > 30 else [])))
    if not chosen:
        return "\n".join(notes)
    # One import list per file, first with its first definition, covering what all of them use.
    unique = []
    seen = set()
    used = {}
    for key, model, symbol in chosen:
        if (key, symbol["s"], symbol["n"]) in seen:
            continue
        seen.add((key, symbol["s"], symbol["n"]))
        unique.append((key, model, symbol))
        first, _, end = _extent(lines_of(key), symbol)
        used.setdefault(key, []).extend(lines_of(key)[first - 1 : end])
    pieces = []
    for key, model, symbol in unique:
        import_text = "\n".join(used.pop(key)) if key in used else None
        pieces.append(_symbol_piece(Path(key), model, symbol, lines_of(key), imports, body, import_text))
    return _assemble([], pieces + notes, max_chars)


# ----------------------------------------------------------------------------- slices


def _parse_slice(item, context):
    """(path, start, end, context) from 'a.kt:10-40', 'a.kt:10', 'a.kt:10-', 'a.kt:-40', 'a.kt#L10-L40', 'a.kt' or a dict."""
    if isinstance(item, dict):
        path = item.get("path") or item.get("file")
        if not path:
            raise S.ToolError("each slice needs a path")
        start = item.get("start", item.get("start_line"))
        end = item.get("end", item.get("end_line"))
        own = item.get("context")
        start = None if start in (None, "") else int(start)
        end = None if end in (None, "", "$") else int(end)
        if end is not None and end < 0:
            end = None
        if start is not None and end is None and "end" not in item and "end_line" not in item:
            end = start
        return str(path), start, end, context if own is None else max(0, min(200, int(own)))
    text = str(item).strip()
    match = _SLICE_ANCHOR.match(text)
    if match:
        start = int(match.group("start"))
        return match.group("path"), start, int(match.group("end") or start), context
    match = _SLICE_TEXT.match(text)
    if not match:
        raise S.ToolError("not a slice: path, path:START-END, path:LINE, path#LSTART-LEND, or {path, start, end}")
    path, start, end = match.group("path"), match.group("start"), match.group("end")
    if start is None and end is None:
        return path, None, None, context
    if end is None:
        return path, int(start) if start else None, int(start) if start else None, context
    return path, int(start) if start else 1, int(end) if end not in ("", "$") else None, context


def _range_order(bounds):
    """Ranges by where they start, one with no end after the closed ones that start there."""
    return (bounds[0], bounds[1] if bounds[1] is not None else float("inf"))


def _read_ranges(path, ranges, keep_chars):
    """(total lines, {line: text}) for the lines [ranges] ask for, keeping at most about [keep_chars] of text."""
    wanted = {}
    total = 0
    kept = 0
    bounds = sorted(ranges, key=_range_order)
    with open(path, encoding="utf-8", errors="replace") as handle:
        for number, line in enumerate(handle, start=1):
            total = number
            if kept > keep_chars:
                continue
            if any(low <= number <= (high or number) for low, high in bounds):
                wanted[number] = _cell(line)
                kept += len(wanted[number]) + 8
    return total, wanted


def _merge(ranges):
    """[(low, high)] with overlapping and neighbouring ranges joined; one with no end takes in all after it."""
    merged = []
    for low, high in sorted(ranges, key=_range_order):
        if merged and (merged[-1][1] is None or low <= merged[-1][1] + 1):
            merged[-1][1] = None if high is None or merged[-1][1] is None else max(merged[-1][1], high)
        else:
            merged.append([low, high])
    return merged


def tool_read_slices(args):
    items = args.get("slices")
    if isinstance(items, (str, dict)):
        items = [items]
    if not items:
        raise S.ToolError("slices is required: e.g. ['src/app.kt:120-180', {'path': 'README.md', 'start': 1, 'end': 40}]")
    max_chars = S._int(args, "max_chars", DEFAULT_READ_CHARS, low=500, high=200000)
    context = S._int(args, "context", 0, low=0, high=200)
    numbers = args.get("line_numbers", True) is not False
    notes = []
    if len(items) > MAX_ITEMS:
        notes.append(f"Only the first {MAX_ITEMS} of {len(items)} slices were read.")
        items = items[:MAX_ITEMS]
    files = {}  # resolved path -> {"shown", "ranges": [(low, high or None)], "errors"}
    order = []
    for item in items:
        try:
            raw, start, end, around = _parse_slice(item, context)
        except (S.ToolError, TypeError, ValueError) as exc:
            notes.append(f"{item!r}: {exc}")
            continue
        try:
            target = S._resolve(raw)
        except S.ToolError as exc:
            notes.append(f"{raw}: {exc}")
            continue
        if target.is_dir():
            notes.append(f"{raw}: is a directory; use files_project_map or files_find")
            continue
        key = str(target)
        if key not in files:
            files[key] = {"ranges": [], "whole": False}
            order.append(key)
        if start is None and end is None:
            files[key]["whole"] = True
            files[key]["ranges"].append((1, None))
            continue
        low = max(1, (start or 1) - around)
        high = None if end is None else end + around
        if high is not None and high < low:
            notes.append(f"{raw}: the range ends before it starts")
            continue
        files[key]["ranges"].append((low, high))
    pieces = []
    for key in order:
        entry = files[key]
        path = Path(key)
        if not entry["ranges"]:
            continue
        if S._is_binary(path):
            notes.append(f"{S._show(path)}: binary file, not shown")
            continue
        try:
            total, text = _read_ranges(path, entry["ranges"], max_chars * 2)
        except OSError as exc:
            notes.append(f"{S._show(path)}: {exc.strerror or exc}")
            continue
        ranges = []
        for low, high in entry["ranges"]:
            if low > total:
                notes.append(f"{S._show(path)}:{low}: past the end, the file has {total} line(s)")
                continue
            ranges.append((low, min(high or total, total)))
        if not ranges:
            continue
        merged = _merge(ranges)
        rows = []
        read_up_to = max(text, default=0)
        for low, high in merged:
            if low > read_up_to:
                break
            if rows:
                rows.append((None, ""))
            rows.extend((n, text.get(n, "")) for n in range(low, min(high, read_up_to) + 1))
        spans = ", ".join(f"{low}-{high}" if high != low else str(low) for low, high in merged)
        shown = S._show(path)
        head = [f"== {shown} ({total} lines)" + ("" if entry["whole"] and merged == [[1, total]] else f": {spans}")]
        pieces.append(Piece(path, head, rows, numbers=numbers, ranges=merged))
    if not pieces:
        # Next to slices that were read, a refused slice is a note in the reply. Alone, it is all the
        # reply says, and then it is an error result, as every other tool's refusal is.
        raise S.ToolError("\n".join(notes) or "Nothing to read.")
    return _assemble([], pieces + (["\n".join(notes)] if notes else []), max_chars)


# ----------------------------------------------------------------------------- registration

READ_HINTS = {"readOnlyHint": True, "destructiveHint": False, "idempotentHint": True, "openWorldHint": False}

TOOLS = [
    {
        "name": "files_read_symbol",
        "description": (
            "Use instead of reading a whole file when you need one function, method or class: returns its body "
            "with line numbers, doc comment and the imports it uses. name: plain, Class.method, /Class/method "
            "(exact) or name[i]; several in one call. file+line reads what encloses that line. body:false gives "
            "signature and members only."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "name": {
                    "anyOf": [{"type": "string"}, {"type": "array", "items": {"type": "string"}}],
                    "description": "Name or names to read (up to 20).",
                },
                "path": {"type": "string", "description": "Directory to search; relative paths start at the current directory. Default '.'."},
                "file": {
                    "type": "string",
                    "description": "Only this file, from the current directory or, when it is under path, from there.",
                },
                "line": {"type": "integer", "description": "With file: the definition around this line. With name: the match nearest it."},
                "kind": {"type": "string", "description": "Only this kind, e.g. class, function, method, interface."},
                "body": {"type": "boolean", "description": "false: signature, doc and member list only. Default true."},
                "imports": {"type": "string", "enum": ["used", "all", "none"], "description": "Import lines to include. Default used."},
                "max_results": {"type": "integer", "description": "Definitions shown per name when it has several. Default 3."},
                "max_chars": {"type": "integer", "description": "Reply budget, shared fairly between the definitions. Default 20000."},
            },
        },
        "annotations": {"title": "Read symbol", **READ_HINTS},
    },
    {
        "name": "files_read_slices",
        "description": (
            "Use instead of one read per range: several line ranges from one or many files in one call. Slices "
            "like 'path:120-180', 'path:120', 'path:120-', 'path#L10-L40', 'path' or {path, start, end}; "
            "overlaps merge, a cut slice names the lines left."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "slices": {
                    "type": "array",
                    "items": {
                        "anyOf": [
                            {"type": "string"},
                            {
                                "type": "object",
                                "properties": {
                                    "path": {"type": "string"},
                                    "start": {"type": "integer"},
                                    "end": {"type": "integer", "description": "Last line; -1 for the end of the file."},
                                    "context": {"type": "integer"},
                                },
                                "required": ["path"],
                            },
                        ]
                    },
                    "description": "Up to 50 slices.",
                },
                "context": {"type": "integer", "description": "Extra lines before and after every slice. Default 0."},
                "line_numbers": {"type": "boolean", "description": "Default true (number, tab, line)."},
                "max_chars": {"type": "integer", "description": "Reply budget, shared fairly between the files. Default 20000."},
            },
            "required": ["slices"],
        },
        "annotations": {"title": "Read line ranges", **READ_HINTS},
    },
]

HANDLERS = {"files_read_symbol": tool_read_symbol, "files_read_slices": tool_read_slices}


def register(namespace):
    """Called by the files server with its globals; returns the tools and handlers this module adds."""
    global S
    S = _Server(namespace)
    return TOOLS, HANDLERS
