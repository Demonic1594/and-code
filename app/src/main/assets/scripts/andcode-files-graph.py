"""Call graph and impact tools for the and-code-files MCP server (stdlib only).

Loaded by ``andcode-files-mcp.py`` from the same folder. It adds:

- ``files_impact``: what calls a function, method or class, level by level up
  to a depth ("what breaks if I change this"), with the tests that reach it.
- ``files_callees``: what a function calls, resolved to project definitions.
  Without a symbol it covers the functions changed or removed in the git
  working tree (or since a ref) and everything that calls them, with the tests
  to run (``files_change_impact``, which still answers as a hidden alias).
- ``files_call_path``: how one function reaches another through calls.
- ``files_find_implementations``: what implements an interface or extends a
  class, level by level, and which of them override or inherit a method.

Built for a phone, where a long first index and a background watcher are both
costly (Android stops background processes):

- Nothing is indexed up front. Each depth level is one ripgrep pass over every
  name still to look up, and each hit is placed in the function around it, so
  the cost follows the size of the answer, not the size of the project.
- What a file defines, imports and declares is kept per file, keyed by its
  modification time and size, in memory and in ``~/.cache/andcode/graph``
  (SQLite), never in the project. An edit is seen on the next call.
- Where the guest has tree-sitter and a language's grammar, a file's
  definitions come from its syntax tree (andcode-files-syntax.py), so a
  function named in backticks or one declared in a companion object is a node
  like any other. One call reads by tree for at most ``TREE_BUDGET_S``; the
  files past that answer by line pattern, as where no tree is installed, and
  are not kept: a later call that reaches them reads them by tree.
- Every edge is labelled exact, likely or possible from evidence in the
  caller's file: same file or class, imports, package, a receiver whose type
  is declared (a local's, or a field's from its own declaration), and whether
  the name has a single definition. Same-named code in another language, or in
  a package the caller cannot see, is dropped.
- Where the guest has tree-sitter and the grammar, the calls a Kotlin
  definition makes are read from its file's parse (andcode-files-syntax.py,
  ``details``): each with the receiver as the tree sees it, so a call after a
  lambda's arrow or inside a lambda with parameters is no call on the
  parameter; and the tree settles what the patterns could only weigh: a value
  in scope that hides the name, a member of the class around the call, a
  receiver whose type a declaration gives, an extension written for it.
- Replies stay within a character budget.

Without full type resolution, calls through interfaces, overloads and dynamic
dispatch come back as likely or possible rather than exact. When the user turns
on language servers and one is installed for the language, each target's
references come from it instead (andcode-files-lsp.py): the callers it confirms
are exact, same-named code it does not list is dropped, and references name
matching missed (aliased imports) are added.
"""

import ast
import bisect
import functools
import importlib
import json
import os
import re
import subprocess
import sys
import threading
import time
from pathlib import Path

MODEL_VERSION = 16
VALUE_KINDS = {"property", "variable"}  # definitions that are no node of a call graph: nothing calls them
TREE_BUDGET_S = 2.0  # what one tool call spends on files not yet read by tree before the rest answer by line pattern
# What one tool call besides spends on reading the files that define the names it resolves (andcode-files-syntax.py,
# details): they are many for a common name, and they are not to take the budget from the definitions.
CANDIDATE_BUDGET_S = 0.5
# "until": when the tool call on this thread stops reading by tree; "readings": what it read of each file; "kept":
# what the receiver chains found out (_kept)
_TREE_CALL = threading.local()
CHAIN_STEPS = 8  # a receiver chain with more steps than this is left to the line patterns
# What one tool call spends on typing receiver chains, over all of them, before the rest are left to the line patterns. It
# is given back to the two budgets above, which count from a point in time: a chain takes nothing from what they read.
CHAIN_BUDGET_S = 0.5
LEVELS = {"possible": 1, "likely": 2, "exact": 3}
LEVEL_NAMES = {value: key for key, value in LEVELS.items()}
DEFAULT_GRAPH_CHARS = 8000
# Names used more often than this are not traced further: following `get` or `run` drowns the answer.
MAX_HITS_TO_EXPAND = 400
MAX_EXPAND_PER_LEVEL = 40
# Time one walk may spend asking a language server before the rest is matched by name. A walk asks about
# each target it meets, and on a phone one request takes from a tenth of a second on a loaded project to
# several on one still loading. 60 s was half of the agents' 120 s tool timeout, with the name matching
# still to come, and the servers kept growing meanwhile. A server is started only while at least MIN_START_S
# (in andcode-files-lsp.py) is left, so a budget of that much or less starts none, and a walk then matches
# by name alone. Past the budget the rest is matched by name, and the reply says so.
LSP_BUDGET_S = 20
# files_impact stops widening once this many seconds of name matching are spent (a language server's
# time is not counted: it has LSP_BUDGET_S), or once this many callers are found, and says so.
IMPACT_BUDGET_S = 10
MAX_CALLERS = 300
# Within one depth, matching stops once this many times MAX_CALLERS are found: the rest would only make
# the reply slower to build, and it is cut to its budget anyway.
CALLERS_IN_LEVEL_FACTOR = 10
CACHE_ENV = "ANDCODE_GRAPH_CACHE"
CACHE_PRUNE_DAYS = 30

FAMILY = {"kotlin": "jvm", "java": "jvm", "scala": "jvm", "javascript": "js", "typescript": "js", "c": "c", "cpp": "c"}
C_LIKE = {"kotlin", "java", "javascript", "typescript", "go", "rust", "swift", "c", "cpp", "csharp", "dart", "scala", "php"}
# Languages whose comments the token regex tells apart from code with no doubt (no `#` comments, regex
# literals or raw strings it can't read) and whose old version _old_source can parse. Elsewhere a
# comment-only change is not trusted to be one.
COMMENTS_SURE = {"kotlin", "java", "go"}
CHAR_QUOTE = {"kotlin", "java", "rust", "c", "cpp", "csharp", "go", "scala"}
TRAILING_LAMBDA = {"kotlin", "swift", "scala", "groovy"}
# Where backquotes stand around a name, not around a string: ``Mockito.`when`(x)``.
QUOTES_NAMES = {"kotlin", "scala", "swift"}
# Where "->" is for a member; elsewhere what follows it is a branch's or a lambda's: ``is Quote -> render(it)``.
ARROW_MEMBERS = {"c", "cpp", "php"}
CLASS_KINDS = {"class", "interface", "object", "struct", "enum", "trait", "record", "type", "typealias", "protocol", "union"}

KEYWORDS = set(
    """
    if else for while do switch when case catch try finally return throw new delete typeof instanceof in is as
    fun def function func fn class interface object struct enum trait type typealias protocol record module
    val var let const static public private protected internal override open abstract final sealed data
    super this self import package from with yield await async sizeof assert elif except lambda not and or
    print println require init constructor get set where match loop unsafe impl pub use mod go defer select
    """.split()
)

# The words no method of the language can have for a name, where a line that only looks like a method's head may start with
# one: KEYWORDS has those of other languages too, and Java and JavaScript have many a method called open, match or require.
_NO_METHOD = {
    "java": set(
        "abstract assert break case catch class continue default do else enum extends final finally for if implements import instanceof "
        "interface native new package private protected public return static super switch synchronized this throw throws try void volatile while".split()
    ),
    "javascript": set("await break case catch class const constructor continue default do else export extends finally for function if import in new return super switch throw try typeof var void while with".split()),
}
_NO_METHOD["typescript"] = _NO_METHOD["javascript"]
_NAMED_AFTER_A_WORD = {"catch", "finally", "return", "throw"}  # what JavaScript lets a method be called, in the body of a class

_RECEIVER = re.compile(r"([\w$]+)\s*(?:\?\.|!!\.|\.|::|->)\s*$")
_QUALIFIED = re.compile(r"((?:[\w$]+\.)+)\s*$")
_CHAIN = re.compile(r"[)\]>}]\s*(?:\?\.|!!\.|\.)\s*$")
# `Report().render(` and `new Report(x).render(`: the receiver is a fresh instance of that class.
_CTOR_CHAIN = re.compile(r"(?<![\w$.])(?:new\s+)?([A-Z][\w$]*)\s*(?:<[^<>()]*>)?\s*\([^()]*\)\s*(?:\?\.|\.)\s*$")
# `this._store.` and `self._store.`: a field of the class the call is in, which no local can hide.
_OWN_FIELD = re.compile(r"\b(?:this|self)\s*(?:\.|->)\s*#?\s*$")
_IMPORT_LINE = re.compile(
    r"^\s*(?:(?:import|using|use)\b(?!\s*\()|package\b|from\s+\S+\s+import\b|#\s*include\b|export\s+(?:\*|\{[^}]*\})\s+from\b)"
    r"|\brequire\s*\(\s*['\"]"
)
_STRINGS_IN_LINE = re.compile(r'"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'|`(?:\\.|[^`\\])*`')
_CALL_AFTER = re.compile(r"\s*(?:<[^<>()=;]*>)?\s*\(")
_LAMBDA_AFTER = re.compile(r"\s*\{")


class _Server:
    """The live globals of the files server, so a patched helper there is seen here too."""

    def __init__(self, namespace):
        self.__dict__["_ns"] = namespace

    def __getattr__(self, name):
        return self._ns[name]


S = None  # set by register()


# ----------------------------------------------------------------------------- per-file models


def _indent(line):
    return len(line) - len(line.lstrip())


_TOKEN_CACHE = {}


def _token_regex(lang):
    regex = _TOKEN_CACHE.get(lang)
    if regex is not None:
        return regex
    parts = []
    if lang in C_LIKE:
        parts += [r"/\*[\s\S]*?(?:\*/|\Z)", r"//[^\r\n]*"]
    if lang in ("python", "ruby", "shell", "php"):
        parts.append(r"#[^\r\n]*")
    if lang == "python":
        parts += [r'"""[\s\S]*?(?:"""|\Z)', r"'''[\s\S]*?(?:'''|\Z)"]
    if lang in ("kotlin", "java", "swift", "scala", "dart"):
        parts.append(r'"""[\s\S]*?(?:"""|\Z)')
    parts.append(r'"(?:\\.|[^"\\\n])*"')
    if lang in CHAR_QUOTE:
        parts.append(r"'(?:\\.[^'\n]{0,5}|[^'\\\n])'")
    else:
        parts.append(r"'(?:\\.|[^'\\\n])*'")
    if lang in ("javascript", "typescript", "go"):
        parts.append(r"`(?:\\.|[^`\\])*`")
    parts.append(r"[{}]")
    regex = _TOKEN_CACHE[lang] = re.compile("|".join(parts))
    return regex


def _scan(text, lang):
    """
    One pass over [text] with a regex for comments, strings and braces. Returns the line ranges that
    lie wholly inside a comment or string, the brace pairs as {line of `{`: [line of its `}`, ...]},
    and the text with every comment and string blanked out (same length, newlines kept).
    """
    newlines = [m.start() for m in re.finditer("\n", text)]

    def line_of(pos):
        return bisect.bisect_left(newlines, pos) + 1

    def line_start(number):
        return newlines[number - 2] + 1 if number > 1 else 0

    def line_end(number):
        return newlines[number - 1] if number - 1 < len(newlines) else len(text)

    quiet = []
    pairs = {}
    stack = []
    masked = []
    last = 0
    for match in _token_regex(lang).finditer(text):
        token = match.group(0)
        if token == "{":
            stack.append(line_of(match.start()))
            continue
        if token == "}":
            if stack:
                pairs.setdefault(stack.pop(), []).append(line_of(match.start()))
            continue
        start, end = match.start(), match.end()
        masked.append(text[last:start])
        masked.append(re.sub(r"[^\n]", " ", token))
        last = end
        first, final = line_of(start), line_of(max(start, end - 1))
        low = first if not text[line_start(first) : start].strip() else first + 1
        high = final if not text[end : line_end(final)].strip() else final - 1
        if low <= high:
            if quiet and quiet[-1][1] >= low - 1:
                quiet[-1][1] = max(quiet[-1][1], high)
            else:
                quiet.append([low, high])
    masked.append(text[last:])
    return quiet, pairs, "".join(masked)


def without_comments(text, lang):
    """[text] of a language of C_LIKE with its comments blank and its strings as they are, every place where it was."""
    return _token_regex(lang).sub(lambda match: re.sub(r"[^\n]", " ", match.group(0)) if match.group(0)[0] == "/" else match.group(0), text)


def _assign_ends(symbols, lines, pairs, lang):
    """Fills each symbol's last line: its brace block in brace languages, else its indented body."""
    starts, bare = sorted({s["s"] for s in symbols}), None
    for symbol in symbols:
        if symbol.get("e"):
            continue
        start = _after_parameters(lines, symbol["s"]) if lang in C_LIKE else symbol["s"]
        if start != symbol["s"]:
            bare = bare or without_comments("\n".join(lines), lang).split("\n")
            if not _goes_on(bare, start):
                symbol["e"] = start
                continue
        later = starts[bisect.bisect_right(starts, start) :]
        bound = later[0] if later else len(lines) + 1
        end = None
        if lang in C_LIKE:
            for number in range(start, min(start + 8, max(bound, start + 1))):
                if number in pairs:
                    end = max(pairs[number])
                    if _indent(lines[number - 1]) > _indent(lines[start - 1]):  # in a value that the lines below go on
                        end = max(end, _indented_end(lines, start))
                    break
        symbol["e"] = max(_indented_end(lines, start) if end is None else end, start)


def _indented_end(lines, start):
    """The last line of what is indented deeper than line [start], from there on."""
    base = _indent(lines[start - 1]) if start - 1 < len(lines) else 0
    end = start
    for number in range(start + 1, len(lines) + 1):
        line = lines[number - 1]
        if not line.strip():
            continue
        if _indent(line) <= base:
            break
        end = number
    return end


def _after_parameters(lines, start):
    """The line that ends the parameters of what line [start] declares, where they stand on lines of their own after it: a
    block that one of them is given is not the body. [start] where they do not."""
    if start > len(lines) or not lines[start - 1].rstrip().endswith("("):
        return start
    base = _indent(lines[start - 1])
    for number in range(start + 1, len(lines) + 1):
        line = lines[number - 1]
        if line.strip() and _indent(line) <= base:
            return number if line.lstrip().startswith(")") else start
    return start


def _goes_on(lines, number):
    """Whether what line [number] of [lines], which have no comments, ends the parameters of may have a body: one opens there, or
    the line or the next one says more of the declaration, as one that stands further in than that does."""
    line, after = lines[number - 1].rstrip(), next((each for each in lines[number:] if each.strip()), "")
    if "{" in line or line.endswith((*":,=([<|&?", "->", "=>")) or _indent(after) > _indent(line):
        return True
    return re.match(r"\s*(?:[{:=|&?]|->|(?:where|throws|extends|implements)\b)", after) is not None


_KT_PACKAGE = re.compile(r"^\s*package\s+([\w.]+)", re.MULTILINE)
_KT_IMPORT = re.compile(r"^\s*import\s+(?:static\s+)?([\w.]+?)(\.\*)?(?:\s+as\s+(\w+))?\s*;?\s*$", re.MULTILINE)
_GO_PACKAGE = re.compile(r"^package\s+(\w+)", re.MULTILINE)
_GO_IMPORT_ONE = re.compile(r'^\s*import\s+(?:(\w+|\.)\s+)?"([^"]+)"', re.MULTILINE)
_GO_IMPORT_BLOCK = re.compile(r"^\s*import\s*\(([^)]*)\)", re.MULTILINE)
_GO_IMPORT_ITEM = re.compile(r'^\s*(?:(\w+|\.)\s+)?"([^"]+)"', re.MULTILINE)
_PY_IMPORT = re.compile(r"^[ \t]*import[ \t]+([^\n#]+)", re.MULTILINE)
_PY_FROM = re.compile(r"^[ \t]*from[ \t]+(\.*[\w.]*)[ \t]+import[ \t]+(\([^)]*\)|[^\n#]+)", re.MULTILINE)
_JS_IMPORT = re.compile(r"\bimport\s+(?:type\s+)?([\w$*{}\s,]+?)\s+from\s+['\"]([^'\"]+)['\"]")
_JS_REQUIRE = re.compile(r"\b(?:const|let|var)\s+(\{[^}]*\}|[\w$]+)\s*=\s*require\(\s*['\"]([^'\"]+)['\"]\s*\)")


def in_code(pattern, text, masked):
    """The matches of [pattern] in [text] that start in code, by [masked], where comments and strings are blank: an example in
    the comment above a function imports nothing."""
    for match in pattern.finditer(text):
        at = match.start() + len(match.group(0)) - len(match.group(0).lstrip())
        if not masked[at : at + 1].isspace():
            yield match


def _js_imports(text, masked):
    """{name: [module, what it is there]} for each name that a JavaScript file imports or requires; "*" for all of the module."""
    names = {}
    for match in list(in_code(_JS_IMPORT, text, masked)) + list(in_code(_JS_REQUIRE, text, masked)):
        clause, spec = match.group(1).strip(), match.group(2)
        braced = re.search(r"\{([^}]*)\}", clause)
        if braced:
            for item in braced.group(1).split(","):
                bits = item.replace("type ", "").split()
                if bits:
                    names[bits[2] if len(bits) >= 3 and bits[1] == "as" else bits[0].rstrip(":")] = [spec, bits[0].rstrip(":")]
            clause = clause.replace(braced.group(0), "")
        star = re.search(r"\*\s*as\s+([\w$]+)", clause)
        if star:
            names[star.group(1)] = [spec, "*"]
            clause = clause.replace(star.group(0), "")
        default = re.search(r"[\w$]+", clause)
        if default:
            names[default.group(0)] = [spec, "default" if match.re is _JS_IMPORT else "*"]
    return names


def python_brings(text):
    """(name, [module, what it is there]) of each import of a Python file, "" for a module itself and "*" for all of one."""
    for match in _PY_IMPORT.finditer(text):
        for bits in filter(None, map(str.split, match.group(1).split(","))):
            top = bits[0].split(".")[0]
            yield (bits[2], [bits[0], ""]) if len(bits) >= 3 and bits[1] == "as" else (top, [top, ""])
    for match in _PY_FROM.finditer(text):
        for bits in filter(None, map(str.split, match.group(2).strip("() \t\n").replace("\n", ",").split(","))):
            yield bits[2] if len(bits) >= 3 and bits[1] == "as" else bits[0], [match.group(1), bits[0]]


def _python_imports(text):
    """({name: [module, what it is there]}, the modules that all is imported from) of a Python file; "" for a module itself."""
    brings = list(python_brings(text))
    return {name: entry for name, entry in brings if name != "*"}, [entry[0] for name, entry in brings if name == "*"]


def _imports(text, lang, masked):
    model = {}
    family = FAMILY.get(lang, lang)
    if family == "jvm":
        package = _KT_PACKAGE.search(text)
        model["pkg"] = package.group(1) if package else ""
        model["imp"] = [[m.group(1), m.group(3) or "", bool(m.group(2))] for m in _KT_IMPORT.finditer(text)]
    elif lang == "go":
        package = _GO_PACKAGE.search(text)
        model["pkg"] = package.group(1) if package else ""
        items = [[m.group(2), m.group(1) or ""] for m in in_code(_GO_IMPORT_ONE, text, masked)]
        for block in in_code(_GO_IMPORT_BLOCK, text, masked):
            items += [[m.group(2), m.group(1) or ""] for m in _GO_IMPORT_ITEM.finditer(block.group(1))]
        model["imp"] = items
    elif lang == "python":
        model["py"], model["star"] = _python_imports(text)
    elif family == "js":
        model["js"] = _js_imports(text, masked)
    return model


_VAR_PATTERNS = {
    "jvm": [
        re.compile(r"\b([a-z_][\w]*)\s*:\s*([A-Z]\w*)"),
        re.compile(r"\b(?:val|var)\s+([a-z_]\w*)\s*=\s*([A-Z]\w*)\s*[(<{]"),
        re.compile(r"\b([A-Z]\w*)(?:<[^;()=]*?>)?\s+([a-z_]\w*)\s*[=;,)]"),
        re.compile(r"\b([a-z_]\w*)\s*=\s*new\s+([A-Z]\w*)"),
    ],
    "python": [
        re.compile(r"\b(self\.[a-z_]\w*|[a-z_]\w*)\s*(?::\s*[\"']?([A-Z]\w*)[^=\n]*)?=\s*([A-Z]\w*)\("),
        re.compile(r"\b([a-z_]\w*)\s*:\s*[\"']?([A-Z]\w*)"),
    ],
    "js": [
        re.compile(r"\b([a-z_$][\w$]*)\s*\??:\s*([A-Z][\w$]*)"),
        re.compile(r"\b(?:const|let|var)\s+([a-z_$][\w$]*)\s*(?::\s*[\w$<>]+\s*)?=\s*new\s+([A-Z][\w$]*)"),
        re.compile(r"\b(this\.[\w$]+)\s*=\s*new\s+([A-Z][\w$]*)"),
    ],
    "go": [
        re.compile(r"\b([a-z_]\w*)\s*:=\s*&?([A-Z]\w*)\s*\{"),
        re.compile(r"\b([a-z_]\w*)\s*:=\s*(?:\w+\.)?New([A-Z]\w*)\s*\("),
        re.compile(r"[(,]\s*([a-z_]\w*)\s+\*?(?:\w+\.)?([A-Z]\w*)\s*[,)]"),
    ],
}


_KOTLIN_LAMBDA_ALIAS = re.compile(r"\b([a-z_]\w*)\s*\??\.\s*(?:let|also|takeIf|takeUnless)\s*\{\s*([a-z_]\w*)\s*->")


_PY_ELSE = re.compile(r"\s+if\b(?:[^\n\[({]|[\[({][^\[\](){}]*[\])}])*?\belse\s+(?:\w+\.)*([A-Z]\w*)\s*\(")


def _made_or_else(masked, match, made):
    """Whether [made], the class that a Python [match] ends with the bracket of, is one of two that a name may be of:
    ``A() if new else B()``, and not ``A() if given is None else given``, where it is what the name is meant to be of."""
    if not match.group().endswith("("):
        return False
    depth = 0
    for sign in re.compile(r"[()]").finditer(masked, match.end() - 1):
        depth += 1 if sign.group() == "(" else -1
        if not depth:
            other = _PY_ELSE.match(masked, sign.end())
            return other is not None and other.group(1) != made
    return False


def _named_and_typed(masked, match, family):
    """(the name, its class, whether it is sure to be of that) of a [match] of one of _VAR_PATTERNS."""
    groups = match.groups()
    if family == "jvm" and match.re is _VAR_PATTERNS["jvm"][2]:
        return groups[1], groups[0], True
    if family == "python" and len(groups) == 3:
        return groups[0], groups[1] or groups[2], bool(groups[1]) or not _made_or_else(masked, match, groups[2])
    return groups[0], groups[1], True


def _vars(masked, lang):
    """Variable name -> declared or constructed type, file-wide; '' where declarations disagree."""
    family = FAMILY.get(lang, lang)
    found = {}
    for pattern in _VAR_PATTERNS.get(family, []):
        for match in pattern.finditer(masked):
            name, kind, sure = _named_and_typed(masked, match, family)
            if not kind:
                continue
            if not sure or found.get(name, kind) != kind:
                found[name] = ""
            else:
                found[name] = kind
    if family == "jvm":
        # Kotlin scope functions: `config?.let { store -> store.remove(...) }` gives store config's type.
        for match in _KOTLIN_LAMBDA_ALIAS.finditer(masked):
            kind = found.get(match.group(1))
            if kind and found.get(match.group(2), kind) == kind:
                found[match.group(2)] = kind
    return {k: v for k, v in found.items() if v}


# What gives a field of a class its class, per language: (what is looked for, how the rest of its line to the left
# is read, whether it is an assignment to the field through this or self). A pattern that starts with a literal
# lets the regex engine skip the text that cannot match at C speed; with a leading \b or ^ it tries every position,
# thirty to seventy times slower. A declaration in a class body (`private readonly _store = new
# DisposableStore()`, `lateinit var adapter: RecyclerView`, `store: Store`) is found by what follows the field and
# read back from the start of the line, which must hold nothing but its decorators, modifiers and name.
_JS_FIELD = (
    r"[ \t]*(?:@[\w$.]+(?:\([^()\n]*\))?[ \t]+)*"
    r"(?:(?:public|private|protected|readonly|static|abstract|override|declare|accessor)[ \t]+)*"
    r"(?:\*[ \t]*)?#?(?P<name>[A-Za-z_$][\w$]*)[!?]?"
)
_NEW = r"[ \t]*new[ \t]+(?:[\w$]+[ \t]*\.[ \t]*)?(?P<type>[A-Z][\w$]*)"
_JVM_ASSIGNED = r"this[ \t]*\.[ \t]*(?P<name>[a-z_]\w*)[ \t]*=[ \t]*(?:new[ \t]+)?(?P<type>[A-Z]\w*)[ \t]*[(;]"
_TYPED = r":[ \t]*[\"']?(?P<type>[A-Z]\w*)"
_FIELD_FINDERS = {
    "javascript": [
        # Before `= new X(`: the line's field declaration, or the field through this (`this._store = new ...`).
        (
            re.compile("=" + _NEW),
            re.compile(
                r"(?:(?<![^\n])" + _JS_FIELD + r"[ \t]*(?::[ \t]*[^=]*)?"
                r"|[ \t]*(?P<this>this[ \t]*\.[ \t]*)#?(?P<field>[\w$]+))[ \t]*$"
            ),
            False,
        ),
        (re.compile(_TYPED), re.compile(r"(?<![^\n])" + _JS_FIELD + r"[ \t]*$"), False),
    ],
    "kotlin": [
        (re.compile(r"v(?:al|ar)[ \t]+(?P<name>[a-z_]\w*)[ \t]*:[ \t]*(?P<type>[A-Z]\w*)"), None, False),
        (
            re.compile(r"v(?:al|ar)[ \t]+(?P<name>[a-z_]\w*)[ \t]*=[ \t]*(?:new[ \t]+)?(?P<type>[A-Z]\w*)[ \t]*[(<{]"),
            None,
            False,
        ),
        (re.compile(_JVM_ASSIGNED), None, True),
    ],
    "java": [
        (
            re.compile(r"(?P<type>[A-Z][\w$]*)(?:<[^;()=]*?>)?(?:\[\])*[ \t]+(?P<name>[a-z_][\w$]*)[ \t]*[=;,)]"),
            None,
            False,
        ),
        (re.compile(r"this[ \t]*\.[ \t]*(?P<name>[a-z_][\w$]*)[ \t]*=" + _NEW), None, True),
    ],
    "python": [
        (re.compile(_TYPED), re.compile(r"(?<![^\n])[ \t]*(?P<name>[a-z_]\w*)[ \t]*$"), False),
        (
            re.compile(r"self\.(?P<name>[a-z_]\w*)\s*(?::\s*[\"']?[A-Z]\w*[^=\n]*)?=\s*(?P<type>[A-Z]\w*)\("),
            None,
            True,
        ),
        (re.compile(r"self\.(?P<name>[a-z_]\w*)\s*:\s*[\"']?(?P<type>[A-Z]\w*)"), None, True),
    ],
}
_FIELD_FINDERS["typescript"] = _FIELD_FINDERS["javascript"]
_FIELD_FINDERS["scala"] = _FIELD_FINDERS["kotlin"]


def _label(symbol):
    return f"{symbol['sc']}.{symbol['n']}" if symbol["sc"] else symbol["n"]


# How far left of a type or constructor a field's declaration may start on its line. Declarations are short;
# a longer prefix is a minified line, where each match would search it all again.
_FIELD_LEFT_MAX = 400


# A walk over the patterns of a language; the complexity predates what a conditional gives. skipcq: PY-R1000
def _fields(masked, lang, syms):
    """
    {class: {field: [the classes it is declared or constructed as]}} for a file. A field belongs to the class
    whose body declares it; one assigned through this or self, to the innermost class around that method. A file
    that never writes this. or self. cannot look one up, so nothing is read there.
    """
    finders = _FIELD_FINDERS.get(lang)
    if not finders or ("self." if lang == "python" else "this.") not in masked:
        return {}
    classes = {_label(s) for s in syms if s["k"] in CLASS_KINDS}
    if not classes:
        return {}
    where = None  # (the symbols by start line, their start lines, the last line each prefix reaches)
    fields = {}

    def owner(line):
        """The innermost symbol holding [line], as _enclosing finds it, or None. [reach] ends the search as soon
        as no symbol that starts above the line reaches it."""
        nonlocal where
        if where is None:
            order = sorted(syms, key=lambda s: s["s"])
            reach = []
            for symbol in order:
                reach.append(max(symbol["e"], reach[-1] if reach else 0))
            where = order, [s["s"] for s in order], reach
        order, starts, reach = where
        i = bisect.bisect_right(starts, line) - 1
        while i >= 0 and reach[i] >= line:
            if order[i]["e"] >= line:
                return order[i]
            i -= 1
        return None

    for pattern, left, assigned in finders:
        # A pattern that starts with a name (this, self, val) must not match the end of a longer one.
        named = pattern.pattern[0].isalpha()
        # The line of the last match read: matches come in file order, so each is counted from there.
        upto, line = 0, 1
        for match in pattern.finditer(masked):
            at = match.start()
            before = masked[at - 1] if at else " "
            if named and (before.isalnum() or before in "_$"):
                continue
            through = assigned
            if left is None:
                name, kinds = match.group("name"), (match.group("type"),)
            else:
                # The field's name ends what is left of it on the line, so the character before a type does too.
                if pattern.pattern[0] == ":" and not (before.isalnum() or before in "_$!?"):
                    continue
                start = masked.rfind("\n", 0, at) + 1
                if at - start > _FIELD_LEFT_MAX:
                    continue  # a minified line: searching all of it again for each match grows with its square
                declared = left.search(masked[start:at])
                if declared is None:
                    continue
                found = declared.groupdict()
                name = found.get("name") or found.get("field")
                if name in KEYWORDS:
                    continue
                through, kinds = bool(found.get("this")), (match.group("type"),)
            line += masked.count("\n", upto, at)
            upto = at
            symbol = owner(line)
            if symbol is None:
                continue
            if symbol["k"] in CLASS_KINDS:
                cls = _label(symbol)
            elif through:
                parts = symbol["sc"].split(".") if symbol["sc"] else []
                scopes = (".".join(parts[:i]) for i in range(len(parts), 0, -1))
                cls = next((scope for scope in scopes if scope in classes), None)
                if cls is None:
                    continue
            else:
                continue  # inside a function: a local or a parameter
            known = fields.setdefault(cls, {}).setdefault(name, [])
            for kind in kinds if lang != "python" or not _made_or_else(masked, match, kinds[0]) else ():
                if kind not in known:
                    known.append(kind)
    return fields


# Methods the files server's line patterns skip: class methods in JavaScript/TypeScript, and Java
# methods without a modifier. Only taken inside a class, and only from the comment-free text.
_EXTRA_METHODS = {
    "javascript": re.compile(
        r"^[ \t]+(?:(?:public|private|protected|static|async|get|set|override|readonly|abstract)[ \t]+)*\*?[ \t]*"
        r"([A-Za-z_$#][\w$]*)[ \t]*(?:<[^>\n]*>)?[ \t]*\([^;\n]*\)[ \t]*(?::[^={;\n]+)?\{[ \t]*$",
        re.MULTILINE,
    ),
    "java": re.compile(
        r"^[ \t]+(?:@\w+(?:\([^)\n]*\))?[ \t]+)*([\w<>\[\],.?]+)[ \t]+([a-z_]\w*)[ \t]*\([^;\n]*$",
        re.MULTILINE,
    ),
}
_EXTRA_METHODS["typescript"] = _EXTRA_METHODS["javascript"]


def _extra_methods(masked, lang, syms, lines, pairs):
    pattern = _EXTRA_METHODS.get(lang)
    if pattern is None:
        return
    taken = {(s["s"], s["n"]) for s in syms}
    classes = [s for s in syms if s["k"] in CLASS_KINDS]
    added = []
    for match in pattern.finditer(masked):
        name = match.group(match.lastindex)
        if lang == "java" and match.group(1) in KEYWORDS | {"return", "new", "else", "throw"}:
            continue
        if name in _NO_METHOD[lang]:
            continue
        number = masked.count("\n", 0, match.start()) + 1
        owners = [c for c in classes if c["s"] < number <= c["e"]]
        if not owners or (number, name) in taken:
            continue
        owner = max(owners, key=lambda c: c["s"])
        scope = f"{owner['sc']}.{owner['n']}" if owner["sc"] else owner["n"]
        added.append({"n": name, "k": "method", "s": number, "e": None, "sc": scope})
    if added:
        _assign_ends(added, lines, pairs, lang)
        syms.extend(added)
        syms.sort(key=lambda s: s["s"])


# Methods that neither of those finds, for whoever has to know each place a class declares one: without a body, with one on
# their own line, and functions kept in a field. Searched for in a class's body with all that is in braces there blank, which
# may be a hundred thousand spaces: no two parts of a pattern that follow each other may both take them.
_GIVEN = r"\((?:[^()]|\((?:[^()]|\([^()]*\))*\))*\)"  # what a method is given, brackets in brackets included
_BARE_METHODS = {
    "javascript": re.compile(
        r"(?:(?<=[;{},\n])|^)[ \t]*(?:@[\w.]+(?:" + _GIVEN + r")?\s*)*(?:(?:public|private|protected|static|async|get|set|override|readonly|abstract|declare|accessor)[ \t]+)*(?:\*[ \t]*)?"
        r"(?P<name>[A-Za-z_$#][\w$]*)[ \t]*(?:[?!][ \t]*)?(?:(?:<[^();]*>)?" + _GIVEN + r"[ \t]*(?=[:;,{}\n]|$)"
        r"|(?::[^=;\n]*)?=\s*(?:async\b\s*)?(?:function\b|(?:<[^()=;]*>)?" + _GIVEN + r"\s*(?::[^=;]*)?=>|[\w$]+\s*=>)|:\s*(?:<[^()=;]*>)?" + _GIVEN + r"\s*=>)"
    ),
    "java": re.compile(
        r"(?:(?<=[;{}\n])|^)[ \t]*(?:(?:@[\w.]+(?:" + _GIVEN + r")?|public|protected|private|abstract|static|default|final|synchronized|native|strictfp)\s+)*"
        r"(?:<[^()=;]*>\s*)?(?P<type>[A-Za-z_$][\w.$]*(?:\s*<[^()=;]*>)?(?:\s*\[\s*\])*)\s+(?P<name>[A-Za-z_$][\w$]*)\s*" + _GIVEN + r"[^;{}=()]*[;{]"
    ),
}
_BARE_METHODS["typescript"] = _BARE_METHODS["javascript"]


def _own_text(masked, opened):
    """What stands in the braces opened at [opened], at the same places after them, with all that is in braces there blank."""
    kept, depth, last = [], 0, opened + 1
    for brace in re.compile(r"[{}]").finditer(masked, opened):
        depth += 1 if brace.group() == "{" else -1
        if depth == (2 if brace.group() == "{" else 0):
            kept.append(masked[last : brace.end()])
        elif depth == 1 and brace.start() != opened:
            kept.append(re.sub(r"[^\n]", " ", masked[last : brace.start()]) + "}")
        else:
            continue
        last = brace.end()
        if not depth:
            break
    return "".join(kept)


def _blank_in_brackets(text):
    """[text] with all that stands in round or square brackets blank, at the same places: a call in a list is no method."""
    kept, depth, last = [], 0, 0
    for sign in re.finditer(r"[()\[\]]", text):
        opens = sign.group() in "(["
        if opens and not depth:
            kept.append(text[last : sign.end()])
        elif not opens and depth == 1:
            kept.append(re.sub(r"[^\n]", " ", text[last : sign.start()]) + sign.group())
        else:
            depth = max(depth + (1 if opens else -1), 0)
            continue
        depth, last = int(opens), sign.end()
    return "".join([*kept, text[last:]])


def _closing(masked, opened):
    """Where the brace at [opened] is closed, or the end of the text."""
    depth = 0
    for brace in re.compile(r"[{}]").finditer(masked, opened):
        depth += 1 if brace.group() == "{" else -1
        if not depth:
            return brace.start()
    return len(masked)


def _method_end(masked, at):
    """Where a method ends whose name and what it is given end at [at]: with its body, or with what it answers where it has none."""
    depth = 0
    while at < len(masked):
        sign, at = masked[at], at + 1
        if sign == "{":
            at = _closing(masked, at - 1) + 1
            if not depth and masked[at : at + 80].split("\n")[0].strip()[:1] not in ("{", "|", "&", "[", ">", "="):
                return at - 1  # it was no type written in braces: ``size(): { a: number } {``
        elif sign in "([<":
            depth += 1
        elif sign in ")]" or sign == ">" and masked[at - 2] != "=":
            depth -= 1
        elif depth <= 0 and (sign in ";}" or sign == "\n" and re.compile(r"\s*[\w$@#*}]").match(masked, at) and masked[max(0, at - 200) : at].rstrip()[-1:] not in tuple(":=|&,>")):
            return at - 1
    return len(masked)


def _whole_matches(pattern, body):
    """The matches of [pattern] in [body], without those whose first angle bracket is closed before the last one: what follows
    the name in ``Entries<Item<T>, Id>`` is no list of type parameters."""
    match = pattern.search(body)
    while match:
        after, depth = body[match.end("name") : match.end()].lstrip(" \t?!"), 0
        for at, sign in enumerate(after) if after.startswith("<") else ():
            depth += (sign == "<") - (sign == ">" and after[at - 1] != "=")
            if not depth:
                after = after[at + 1 :].lstrip()
                break
        whole = after[:1] not in (",", ">", "[", "|", "&")
        if whole:
            yield match
        match = pattern.search(body, match.end() if whole else match.end("name"))


def _body_at(masked, owner, starts):
    """Where the braces of the class [owner] open, or -1 for a type without a body; [starts] is where each line does."""
    start = starts[min(owner["s"], len(starts)) - 1]
    named = re.compile(rf"(?<![\w$]){re.escape(owner['n'])}(?![\w$])").search(masked, start)
    opened = masked.find("{", named.end() if named else start)
    return opened if opened >= 0 and owner["s"] + masked.count("\n", start, opened) <= owner["e"] else -1


def _is_a_head(match, body, lang):
    """Whether [match] of _BARE_METHODS in [body] is a method, and no part of a value or a statement that looks like one."""
    if lang == "java":
        return match.group("name") not in _NO_METHOD[lang] and match.group("type") not in KEYWORDS
    before = body[: match.start("name")].rstrip()[-1:]
    return match.group("name") not in _NO_METHOD[lang] - _NAMED_AFTER_A_WORD and not (before and before in "=+-?:(&|<.")


def _bare_methods(masked, lang, syms):
    """The methods of the classes in [syms] that [syms] has not, see _BARE_METHODS."""
    pattern = _BARE_METHODS.get(lang)
    owners = [s for s in syms if s["k"] in CLASS_KINDS] if pattern is not None else []
    taken = {(s["s"], s["n"]) for s in syms}
    starts = [0, *(each.end() for each in re.finditer("\n", masked))] if owners else []
    found = []
    for owner in owners:
        opened = _body_at(masked, owner, starts)
        body = _own_text(masked, opened) if opened >= 0 else ""
        for match in _whole_matches(pattern, body if lang == "java" else _blank_in_brackets(body)):
            name = match.group("name")
            if not _is_a_head(match, body, lang):
                continue
            number = bisect.bisect_right(starts, opened + 1 + match.start("name"))
            if (number, name) not in taken:
                taken.add((number, name))
                end = _method_end(masked, opened + 1 + match.end() - (lang == "java"))
                found.append({"n": name, "k": "method", "s": number, "e": number + masked.count("\n", opened + 1 + match.start("name"), end), "sc": _label(owner)})
    return found


_CLASS_HEAD = re.compile(r"\b(?:class|interface|object|struct|trait|enum\s+class|enum(?!\s+class\b)|record)\s+([A-Za-z_$][\w$]*)")
_HEADER_MARK = re.compile(r"[(<)>{;=\n]")  # what may open or end a part of a class's header, or the header itself
MAX_HEADER = 12_000  # characters of a class's header read: a constructor with many parameters is thousands long
_SUPER_NAME = re.compile(r"(?<![\w$])(?:[\w$]+\.)*([_$]*[A-Z][\w$]*)")
_PY_SUPER_NAME = re.compile(r"(?:^|,)\s*(?:\w+\s*\.\s*)*([A-Za-z_]\w*)\s*(?=,|$)")  # any name: a class of Python may be a lower-case one


def _python_bases(header):
    """What stands in the brackets after the name of a Python class, without what is in brackets there: ``Base[T]`` is Base."""
    header, depth = header.strip(), 0
    for at, sign in enumerate(header):
        depth += (sign in "([") - (sign in ")]")
        if not depth and header[0] == "[" and sign == "]":
            return _python_bases(header[at + 1 :])  # ``class Box[T](Base):``
        if not depth:
            inner = header[1:at]
            while True:
                bare = re.sub(r"\[[^\[\]()]*\]|\([^\[\]()]*\)", "", inner)
                if bare == inner:
                    return inner
                inner = bare
    return ""


# Each language's way to write a header; the complexity predates the longer ones being read. skipcq: PY-R1000
def class_headers(masked, lang):
    """(name, header, what of that names the types it extends or implements) of each class of [masked]."""
    family = FAMILY.get(lang, lang)
    for match in _CLASS_HEAD.finditer(masked):
        i = match.end()
        j = stop = min(len(masked), i + MAX_HEADER)
        depth = 0
        # Read up to the body; generic parameters and a Kotlin primary constructor can span lines.
        for mark in _HEADER_MARK.finditer(masked, i, stop):
            ch, at = mark.group(), mark.start()
            if ch in "(<":
                depth += 1
            elif ch == ")" or (ch == ">" and masked[at - 1] != "-"):
                depth -= 1
            elif depth <= 0 and ch in "{;=":
                j = at
                break
            elif depth <= 0 and ch == "\n":
                so_far, rest = masked[i:at].rstrip(), masked[at:stop].lstrip()
                if not so_far.endswith((",", ":", " extends", " implements")) and so_far not in ("extends", "implements") and not rest.startswith((":", ",", "extends", "implements")):
                    j = at
                    break
        header = masked[i:j]
        if family == "python":
            names = _python_bases(header)
        elif family == "js":
            names = " ".join(re.findall(r"\b(?:extends|implements)\s+([^{]+)", header))
        else:
            k = 0
            depth = 0
            while k < len(header):
                if header[k] in "(<":
                    depth += 1
                elif header[k] == ")" or (header[k] == ">" and header[k - 1] != "-"):
                    depth -= 1
                elif depth == 0 and header[k] == ":":
                    break
                k += 1
            names = header[k + 1 :] if k < len(header) else ""
            names += " " + " ".join(re.findall(r"\b(?:extends|implements)\s+([^{]+)", header))
        names = re.sub(r"<[^<>]*>", "", re.sub(r"<[^<>]*>", "", names))
        yield match.group(1), header, re.sub(r"\([^()]*\)", "", names)


def _supers(masked, lang):
    """Class name -> the simple names of the types it extends or implements, read from its header."""
    family = FAMILY.get(lang, lang)
    if family not in ("jvm", "python", "js"):
        return {}
    found = {}
    for name, _, names in class_headers(masked, lang):
        supers = {m.group(1) for m in (_PY_SUPER_NAME if family == "python" else _SUPER_NAME).finditer(names)} - {name, "object"}
        supers -= {"extends", "implements", "by"}
        if supers:
            found.setdefault(name, []).extend(sorted(supers))
    return found


def _build_model(text, lang, symbols):
    lines = S.text_lines(text)
    quiet, pairs, masked = _scan(text, lang)
    flat = masked.replace("\r", "\n")  # for what is read whatever its line: a carriage return ends one to a compiler
    syms, values = [], []
    for s in symbols:
        # A property or a value is kept apart from the symbols the walk takes for code it can call: files_read_symbol lists both.
        compact = {"n": s["name"], "k": s["kind"], "s": s["line"], "e": s.get("end"), "sc": s.get("scope") or ""}
        if s.get("companion"):
            compact["cp"] = s["companion"]  # a member of a Kotlin companion object: reached as Outer.member as well
        (values if s["kind"] in VALUE_KINDS else syms).append(compact)
    _assign_ends(syms, lines, pairs, lang)
    _extra_methods(masked, lang, syms, lines, pairs)
    model = {"v": MODEL_VERSION, "lang": lang, "syms": syms, "quiet": quiet, "vars": _vars(flat, lang), "sup": _supers(flat, lang)}
    if values:
        model["vals"] = values
    bare = _bare_methods(masked, lang, syms)
    if bare:
        model["bare"] = bare  # for a rename, which must know them all; the walk takes them for no code it can call
    model["fields"] = _fields(masked, lang, syms)
    model.update(_imports(flat if lang not in ("javascript", "typescript", "go") else without_comments(text, lang).replace("\r", "\n"), lang, flat))
    return model


class _DiskCache:
    """Per-file models in SQLite under the runtime's cache folder; any failure just turns it off. One
    connection, used by the server's worker threads in turn."""

    def __init__(self):
        self.db = None
        self.lock = threading.Lock()
        setting = os.environ.get(CACHE_ENV, "")
        if setting.lower() in ("off", "0", "false", "none"):
            return
        try:
            import sqlite3

            folder = Path(setting) if setting else Path.home() / ".cache" / "andcode" / "graph"
            folder.mkdir(parents=True, exist_ok=True)
            # A file read by line pattern is not one read by tree: each kind of server keeps models of its own, and one that
            # reads another language by tree since then is another kind.
            read = "".join(f"-{language}" for language in S.TREE_LANGUAGES)
            self.db = sqlite3.connect(str(folder / f"models-v{MODEL_VERSION}{read}.sqlite"), timeout=5, check_same_thread=False)
            self.db.execute("PRAGMA synchronous=OFF")
            self.db.execute("CREATE TABLE IF NOT EXISTS models (path TEXT PRIMARY KEY, mtime INTEGER, size INTEGER, used INTEGER, data TEXT)")
            cutoff = int(time.time()) - CACHE_PRUNE_DAYS * 86400
            self.db.execute("DELETE FROM models WHERE used < ?", (cutoff,))
            self.db.commit()
        except Exception:  # noqa: BLE001 - a cache must never break a tool
            self.db = None

    def get(self, keys):
        """{path: (mtime, size, model)} for the paths in [keys] found in the cache."""
        if self.db is None or not keys:
            return {}
        found = {}
        try:
            keys = list(keys)
            with self.lock:
                for i in range(0, len(keys), 500):
                    chunk = keys[i : i + 500]
                    # Only the question marks are built here; the paths themselves are bound. skipcq: BAN-B608
                    rows = self.db.execute(f"SELECT path, mtime, size, data FROM models WHERE path IN ({','.join('?' * len(chunk))})", chunk)
                    for path, mtime, size, data in rows:
                        found[path] = (mtime, size, json.loads(data))
        except Exception:  # noqa: BLE001
            return {}
        return found

    def put(self, rows):
        if self.db is None or not rows:
            return
        now = int(time.time())
        try:
            values = [(path, mtime, size, now, json.dumps(model, separators=(",", ":"))) for path, (mtime, size, model) in rows.items()]
            with self.lock:
                self.db.executemany("INSERT OR REPLACE INTO models (path, mtime, size, used, data) VALUES (?, ?, ?, ?, ?)", values)
                self.db.commit()
        except Exception:  # noqa: BLE001, S110 - a cache that cannot be written is simply skipped
            pass


_MEMORY = {}
_DISK: list = []  # the one _DiskCache, made on first use
_DISK_LOCK = threading.Lock()


def _disk():
    with _DISK_LOCK:  # one connection, though two worker threads may ask for it first at once
        if not _DISK:
            _DISK.append(_DiskCache())
        return _DISK[0]


def _language(path):
    return S.SOURCE_EXTENSIONS.get(Path(path).suffix.lower())


def begin_call():
    """Marks this thread as running one tool call: the files server calls it where a call starts. Until the
    next call, models_for reads by tree for at most TREE_BUDGET_S, over all its calls in that one."""
    _TREE_CALL.until = False
    _TREE_CALL.patterns = set()
    _TREE_CALL.readings = {}
    _TREE_CALL.candidates = False
    _TREE_CALL.kept = {}
    _TREE_CALL.root = None
    _TREE_CALL.chains = 0.0


def _tree_until():
    """When the tool call on this thread stops reading by tree: TREE_BUDGET_S after the first file it could
    read by tree. None until then, so that one is always read by tree."""
    until = getattr(_TREE_CALL, "until", False)
    if until is False:
        _TREE_CALL.until = time.monotonic() + TREE_BUDGET_S
        return None
    return until


def _answered_by_pattern(key):
    """Whether models_for answered [key] by line pattern in this call, for want of tree budget: whatever is
    compared with that model must be read the same way, or the two disagree on what a file defines."""
    return key in getattr(_TREE_CALL, "patterns", ())


def _by_pattern(key):
    patterns = getattr(_TREE_CALL, "patterns", None)
    if patterns is None:
        patterns = _TREE_CALL.patterns = set()
    patterns.add(key)


# A cache in memory, one on disk and a budget, each with its failure; the complexity predates the syntax trees. skipcq: PY-R1000
def models_for(paths, deadline=None, skipped=None):
    """
    {path: model} for the source files in [paths], parsing only what changed since last seen. Past
    [deadline] (time.monotonic()), files not parsed yet are left out and added to [skipped]. A file
    answered by line pattern for want of tree budget (see begin_call) is in the answer and in no cache.
    """
    result = {}
    stats = {}
    for path in paths:
        key = str(path)
        if key in result or not _language(key):
            continue
        try:
            st = os.stat(key)
        except OSError:
            continue
        stats[key] = (st.st_mtime_ns, st.st_size)
        held = _MEMORY.get(key)
        if held and held[0] == st.st_mtime_ns and held[1] == st.st_size:
            result[key] = held[2]
    missing = [key for key in stats if key not in result]
    for key, (mtime, size, model) in _disk().get(missing).items():
        if (mtime, size) == stats[key] and model.get("v") == MODEL_VERSION:
            result[key] = model
            _MEMORY[key] = (mtime, size, model)
    fresh = {}
    passing = {}  # read by line pattern where a tree would read better: answered from, not kept
    for_ctags = {}
    for key in stats:
        if key in result:
            continue
        if deadline is not None and time.monotonic() > deadline:
            skipped.append(key)
            continue
        lang = _language(key)
        text = S._read_text(key)
        if text is None:
            continue
        symbols, source = S.file_symbols(text, lang, None, _tree_until() if lang in S.TREE_LANGUAGES else None)
        if source == "ctags":
            for_ctags[key] = text
            continue
        model = _build_model(text, lang, symbols)
        if source == "pattern" and lang in S.TREE_LANGUAGES:
            passing[key] = model
            _by_pattern(key)
        else:
            fresh[key] = model
    if for_ctags and deadline is not None and time.monotonic() > deadline:
        skipped.extend(for_ctags)
        for_ctags = {}
    if for_ctags:
        tagged = S.symbols_for([Path(key) for key in for_ctags])
        for key, text in for_ctags.items():
            fresh[key] = _build_model(text, _language(key), tagged.get(str(Path(key).resolve()), []))
    rows = {}
    result.update(passing)
    for key, model in fresh.items():
        result[key] = model
        _MEMORY[key] = (stats[key][0], stats[key][1], model)
        rows[key] = _MEMORY[key]
    _disk().put(rows)
    return result


def _enclosing(model, line):
    """The innermost symbol whose lines hold [line], or None at file level."""
    best = None
    for symbol in model["syms"]:
        if symbol["s"] <= line <= symbol["e"] and (best is None or symbol["s"] >= best["s"]):
            best = symbol
    return best


def _quiet(model, line):
    for low, high in model["quiet"]:
        if low <= line <= high:
            return True
        if low > line:
            break
    return False


# ----------------------------------------------------------------------------- search


def _source_globs():
    globs = []
    for ext in sorted(S.SOURCE_EXTENSIONS):
        globs += ["-g", f"*{ext}"]
    return globs


# One pass over ripgrep's rows or over the files; the complexity predates paths being listed in fewer calls. skipcq: PY-R1000
def grep_names(root, names):
    """{path: [(line, text, [(name, column), ...])]} for every whole-word use of [names] under [root]."""
    names = sorted({n for n in names if n})
    if not names:
        return {}
    hits = {}
    rg = S._rg()
    if rg:
        cmd = [rg, "--json", "-w", "-F", "--no-messages", "--max-columns", "400", "--max-filesize", "1M", *_source_globs()]
        for name in names:
            cmd += ["-e", name]
        result = S._run(cmd + ["--", str(root)], cwd=str(root))
        if result is not None:
            code, out, err = result
            if code not in (0, 1):
                raise S.ToolError(err.strip() or f"ripgrep exited with {code}")
            for raw in out.split("\n"):
                if not raw.startswith('{"type":"match"'):
                    continue
                try:
                    data = json.loads(raw)["data"]
                except (ValueError, KeyError):
                    continue
                text = data.get("lines", {}).get("text")
                path = data.get("path", {}).get("text")
                if text is None or path is None:
                    continue
                text = text.rstrip("\n")
                encoded = text.encode("utf-8", "replace")
                found = []
                for sub in data.get("submatches", []):
                    word = sub.get("match", {}).get("text")
                    if word in names:
                        found.append((word, len(encoded[: sub["start"]].decode("utf-8", "replace"))))
                if found:
                    full = str(Path(root, path)) if not os.path.isabs(path) else path
                    hits.setdefault(full, []).append((data.get("line_number") or 0, text, found))
            return hits
    pattern = re.compile(r"(?<![\w$])(" + "|".join(re.escape(n) for n in names) + r")(?![\w$])")
    for path in S.list_files(root):
        if not _language(path):
            continue
        text = S._read_text(path)
        if text is None:
            continue
        for number, line in enumerate(S.text_lines(text), start=1):
            found = [(m.group(1), m.start()) for m in pattern.finditer(line)]
            if found:
                hits.setdefault(str(path), []).append((number, line, found))
    return hits


_DEF_HINTS = {}


def hits_names(hits):
    """The names that matched anywhere in [hits]."""
    return {name for lines in hits.values() for _, _, found in lines for name, _ in found}


# Languages where every definition the symbol index reads starts with a keyword.
KEYWORD_DEFINED = {"python", "kotlin", "go", "rust", "swift", "ruby"}
_DEF_KEYWORDS = (
    r"\b(?:fun|def|function|func|fn|class|interface|object|struct|enum|trait|type|typealias|protocol|record|module|"
    r"union|impl|extension|actor)\s+(?:\([^)]*\)\s*)?(?:<[^>]*>\s*)?(?:[\w$.<>?,* ]+\.)?"
)


# After a name: no further name character. Unlike \b, this also ends a name that ends in ? or ! (Ruby's
# `def empty?(x)`), where no word boundary follows.
_NAME_END = r"(?![\w$])"


def _definition_hint(name, lang=None):
    """
    A loose test for a line that may define [name]; the file's parsed symbols have the last word. In a
    language whose definitions all start with a keyword (def, fun, func, fn), only such a line counts, so a
    plain call statement (`track(1)`) does not make the file worth parsing.
    """
    if lang in KEYWORD_DEFINED:
        regex = _DEF_HINTS.get((name, "keyword"))
        if regex is None:
            regex = _DEF_HINTS[(name, "keyword")] = re.compile(_DEF_KEYWORDS + re.escape(name) + _NAME_END)
        return regex
    regex = _DEF_HINTS.get(name)
    if regex is None:
        n = re.escape(name)
        regex = _DEF_HINTS[name] = re.compile(
            _DEF_KEYWORDS + n + _NAME_END +
            r"|^\s*(?:@\S+\s+)*(?:(?:public|private|protected|internal|static|final|abstract|synchronized|native|default|"
            r"override|open|virtual|inline|extern|const|unsafe|async|readonly|export|get|set)\s+)*"
            r"(?:(?!return\b|new\b|else\b|throw\b|await\b|yield\b|case\b|delete\b|typeof\b|echo\b|in\b|assert\b|if\b|elif\b|while\b|for\b|not\b|and\b|or\b|is\b|with\b|raise\b)[\w$<>\[\],.?*&]+\s+)?" + n + r"\s*(?:<[^>]*>)?\s*\("
            r"|\b" + n + r"\s*[:=]\s*(?:async\s+)?(?:function\b|\([^)]*\)\s*(?::[^=]+)?=>|[\w$]+\s*=>)"
        )
    return regex


def _may_define(name, lang, text):
    """Whether the line [text] of a [lang] file may define [name]: by the server's own search for a language whose tree finds
    what the words of the hint do not tell (``ImmutablePair<L, R> of(`` of Java, a field), else by the hint."""
    if lang in _server("_DEFINED_BETWEEN", ()):
        return S._may_define_line(text, lang, name)  # skipcq: PYL-W0212 - the gate the server's own search goes by
    return _definition_hint(name, lang).search(text) is not None


def definitions_in(hits, names):
    """{name: [(path, symbol)]} for the definitions of [names] among the files in [hits]."""
    candidates = set()
    for path, lines in hits.items():
        lang = _language(path)
        for _, text, found in lines:
            if text.rstrip().endswith(";") and re.match(r"\s*[\w$]+\s*\(", text):
                # A call statement, `track(1);`: no declaration the symbol index reads starts with the bare
                # name and ends in a semicolon. Revisit if a language with such declarations is indexed.
                continue
            if any(_may_define(name, lang, text) for name, _ in found):
                candidates.add(path)
                break
    defs = {name: [] for name in names}
    for path, model in models_for(sorted(candidates)).items():
        for symbol in model["syms"]:
            if symbol["n"] in defs:
                defs[symbol["n"]].append((path, symbol))
    return defs


# ----------------------------------------------------------------------------- nodes and evidence


class Node:
    """A function, method or class (or a file's top level, where line is 0) in the graph."""

    __slots__ = ("companion", "end", "kind", "lang", "lines", "name", "path", "scope")

    def __init__(self, path, symbol, lang):
        self.path = path
        self.lang = lang
        self.companion = None  # the name of the Kotlin companion object a member is declared straight in
        if symbol is None:
            self.name, self.scope, self.kind, self.lines, self.end = "", "", "file", (0,), 0
        else:
            self.name, self.scope, self.kind = symbol["n"], symbol["sc"], symbol["k"]
            self.lines, self.end = (symbol["s"],), symbol["e"]
            self.companion = symbol.get("cp")

    @property
    def key(self):
        return (self.path, self.scope, self.name, self.lines[0] if self.kind == "file" else 0)

    @property
    def line(self):
        return self.lines[0]

    @property
    def label(self):
        if self.kind == "file":
            return "(top level)"
        return f"{self.scope}.{self.name}" if self.scope else self.name

    @property
    def is_class(self):
        return self.kind in CLASS_KINDS

    @property
    def member(self):
        return bool(self.scope) and not self.is_class

    @property
    def search_name(self):
        if self.name in ("__init__", "constructor") and self.scope:
            return self.scope.split(".")[-1]
        return self.name

    def contains(self, line):
        return self.kind != "file" and min(self.lines) <= line <= self.end


_HOME_IMPORTS = {}


def _start_home(node, root):
    """
    What a test file has to import to use [node]: ("python", its module as dotted path), ("jvm", its
    package), or ("other", its language family), which no test file the runner picks one by one can import.
    None when nothing tells (a JVM file with no package line, or one that the change deletes).
    """
    if node.lang == "python":
        parts = _parts_without_suffix(node.path, root)
        if parts and parts[0] == "src":
            parts = parts[1:]
        if parts and parts[-1] == "__init__":
            parts = parts[:-1]
        return ("python", ".".join(parts)) if parts else None
    if _family(node.lang) == "jvm":
        try:
            text = S._read_text(node.path) or ""  # skipcq: PYL-W0212
        except (FileNotFoundError, NotADirectoryError):
            return None
        match = re.search(r"^\s*package\s+([\w.]+)", text, re.M)
        return ("jvm", match.group(1)) if match else None
    return ("other", _family(node.lang))


def _home_imports(path, home, root):
    """
    The names the file at [path] imports by name from [home] (from _start_home), under their own names:
    `from pkg.core import a, b as c` gives a for pkg/core.py; `import com.app.verify` gives verify. Imports
    from a package above the module (which may or may not re-export the name), from a sibling module and
    relative imports are left out, so the count stays a lower bound. Cached until the file changes.
    """
    try:
        key = (path, home, root, os.stat(path).st_mtime_ns)
    except OSError:
        return set()
    names = _HOME_IMPORTS.get(key)
    if names is None:
        if len(_HOME_IMPORTS) > 20000:
            _HOME_IMPORTS.clear()
        text = S._read_text(path) or ""
        kind, where = home
        place = re.escape(where)
        names = set()
        if kind == "python":
            for match in re.finditer(rf"^[ \t]*from[ \t]+{place}[ \t]+import[ \t]+(\([^)]*\)|[^\n]*)", text, re.M):
                for item in re.sub(r"#[^\n]*", "", match.group(1)).strip("()").split(","):
                    words = item.split()
                    if words and words[0].isidentifier() and (len(words) == 1 or words[1:] == ["as", words[0]]):
                        names.add(words[0])
        elif kind == "jvm":
            names.update(re.findall(rf"^[ \t]*import[ \t]+(?:static[ \t]+)?{place}\.(\w+)\b(?![.\w])", text, re.M))
        _HOME_IMPORTS[key] = names
    return names


def _test_uses_start(path, name, homes, root):
    """
    Whether a test file imports [name] by name from where the start is defined. Only such an import counts:
    a call to a same-named function from elsewhere (`mock.patch(`, `Order.objects.first()`, a static
    `verify`), an attribute or a word in prose can't be told apart by name alone, so it is left to the walk.
    A test in another language than the start never counts, even if it imports a same-named function.
    """
    family = _family(_language(path))
    return any(home[0] == family and name in _home_imports(path, home, root) for home in homes)


def _is_test(path, root):
    return bool(S.TEST_PATH.search(S._rel(path, root).replace(os.sep, "/")))  # skipcq: PYL-W0212


# The test files the runner picks one by one (Gradle, pytest), so its limit on files counts only these;
# Go tests run by package.
_PICKED_TEST_SUFFIXES = (".py", ".kt", ".java", ".scala", ".groovy")


def _picked_test(path, root):
    return str(path).endswith(_PICKED_TEST_SUFFIXES) and _is_test(path, root)


def _family(lang):
    return FAMILY.get(lang, lang)


def _parts_without_suffix(path, root):
    rel = Path(S._rel(path, root))
    parts = list(rel.with_suffix("").parts)
    if parts and parts[-1] in ("__init__", "index", "mod"):
        parts.pop()
    return parts


def _py_module_matches(module, caller_path, target_parts, root, name="", sure=False):
    """Whether [module], of which the Python file [caller_path] asks for [name], is the file of [target_parts], or with [sure]
    whether nothing speaks against it: the module that comes with Python and is called the same."""
    dots = len(module) - len(module.lstrip("."))
    rest = [p for p in module.lstrip(".").split(".") if p]
    if dots:
        base = list(Path(S._rel(caller_path, root)).parent.parts)
        if dots > 1:
            base = base[: len(base) - (dots - 1)] if dots - 1 <= len(base) else []
        rest = base + rest
    if not rest or target_parts[-len(rest) :] != rest:
        return False
    return bool(dots) or not _is_pythons_own(tuple(rest), name) or _stands_before_pythons_own(target_parts[: -len(rest)], caller_path, root, sure)


PYTHONS_OWN = getattr(sys, "stdlib_module_names", frozenset())
_PYTHONS_FOLDER = Path(os.__file__).parent


@functools.lru_cache(maxsize=4096)
def _is_pythons_own(names, asked=""):
    """Whether Python comes with a module called [names], ("os", "path"), that may have what is [asked] of it: one that has nothing
    called ``render`` is not what ``from profile import render`` means."""
    if names[0] not in PYTHONS_OWN:
        return False
    if names == ("os", "path") or not (_PYTHONS_FOLDER / "os.py").is_file():
        return True
    file = _PYTHONS_FOLDER.joinpath(*names)
    texts = [S._read_text(str(each)) for each in (file.with_name(f"{names[-1]}.py"), file / "__init__.py") if each.is_file()]  # skipcq: PYL-W0212
    if not texts:
        return len(names) == 1 and (not asked or _has_in_c(names[0], asked))
    if not asked or file.joinpath(f"{asked}.py").is_file() or file.joinpath(asked).is_dir():
        return True
    return any(text is None or _python_may_have(text, names, asked) for text in texts)


def _python_may_have(text, names, asked):
    """Whether the module of Python called [names], with the [text], may have something [asked] of it at its top."""
    given, stars = at_the_top(text, asked)
    if given or re.search(rf"\b{re.escape(asked)}\b", text) and re.search(r"^def __getattr__\b", text, re.MULTILINE):
        return True
    if re.search(r"^\w+ = globals\(\)|^\w+\._convert_\(", text, re.MULTILINE):  # it makes names as it is loaded
        return hasattr(sys.modules.get(".".join(names), re), asked) or ".".join(names) not in sys.modules
    return any(_is_pythons_own(tuple(module.split(".")), asked) for module in stars if module.strip("."))


def _has_in_c(name, asked):
    """Whether the module of Python called [name], written in C so that no file tells what it has, has something called [asked]."""
    try:
        return hasattr(importlib.import_module(name), asked)
    except ImportError:
        return True


def at_the_top(text, name):
    """(whether the Python file of [text] gives something the [name] at its top, the modules that it takes all of). One that is only
    declared, for who reads the types, or that is taken away again is not there as the program runs."""
    if not re.search(rf"\b{re.escape(name)}\b|\*", text):
        return False, []
    try:
        todo = [ast.parse(text)]
    except (SyntaxError, ValueError, RecursionError):
        return True, []
    given, gone, stars = 0, 0, []  # the last lines that give it and that take it away
    while todo:
        node = todo.pop()
        if _gives_it(node, name):
            given = max(given, node.lineno)
        elif isinstance(node, ast.Name) and node.id == name and isinstance(node.ctx, ast.Del):
            gone = max(gone, node.lineno)
        elif isinstance(node, ast.ImportFrom) and node.names[0].name == "*":
            stars.append("." * node.level + (node.module or ""))
        if not isinstance(node, _OF_THEIR_OWN):
            todo.extend(_as_it_runs(node))
    return given > gone or re.search(rf"^[ \t]+global\b[^\n#]*\b{re.escape(name)}\b", text, re.MULTILINE) is not None, stars


def _as_it_runs(node):
    """What is in the [node] of a Python file, without what stands there for the types alone."""
    if isinstance(node, ast.AnnAssign) and node.value is None:
        return []
    if isinstance(node, ast.If) and getattr(node.test, "attr", getattr(node.test, "id", "")) == "TYPE_CHECKING":
        return node.orelse
    return ast.iter_child_nodes(node)


_OF_THEIR_OWN = (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef, ast.Lambda, ast.ListComp, ast.SetComp, ast.DictComp, ast.GeneratorExp)


def _gives_it(node, name):
    """Whether the [node] of a Python file gives something the [name] where it stands."""
    if isinstance(node, (ast.Import, ast.ImportFrom)):
        return any((each.asname or each.name.partition(".")[0]) == name for each in node.names)
    if isinstance(node, ast.Name):
        return node.id == name and isinstance(node.ctx, ast.Store)
    return getattr(node, "name", None) == name  # a function, a class, what an ``except`` or a ``case`` holds


def _stands_before_pythons_own(folder, caller_path, root, sure=False):
    """Whether a module of the project in [folder], the parts of its path below the project's root, is found before the one of
    that name that comes with Python: ``import json`` is not the ``json.py`` of a package, which is imported by more of its name.
    A folder that is no package may be where the program is started from; whether it is, is not [sure]. Nor is it for a package that
    _is_started_in."""
    if tuple(folder) in ((), ("src",), ("lib",)):
        return True
    if Path(root).joinpath(*folder, "__init__.py").exists():
        below = str(caller_path).startswith(str(Path(root, *folder)) + os.sep)
        return not sure and below and _is_started_in(tuple(folder), root)
    return not sure or tuple(folder) == Path(S._rel(caller_path, root)).parent.parts  # skipcq: PYL-W0212


def _is_started_in(folder, root):
    """Whether a program seems to be started in the package that [folder] is, too: a file below it calls a module that stands in the
    folder by its name alone, ``from api.views import index`` in ``backend/manage.py``, and that has what is asked of it: a library
    may be called the same."""
    held = _kept("python starts")
    if (root, folder) not in held:
        here = Path(root, *folder)
        # By the name of a module that imports the same name itself a library is meant: ``from celery import Celery`` in ``celery.py``.
        beside = [name for name in _only_there(here, root) if not (here / f"{name}.py").is_file() or name not in _tops_brought(here / f"{name}.py", re.escape(name))]
        below = [str(each) for each in S.list_files(root) if beside and str(each).endswith(".py") and str(each).startswith(f"{here}{os.sep}")]
        either = "|".join(map(re.escape, beside))
        held[root, folder] = any(
            module.partition(".")[0] in beside and _has_what_is_asked(here, module, asked) for path in below for module, asked in _brought_in_full(path, either)
        )
    return held[root, folder]


def _tops_brought(path, either):
    return {module.partition(".")[0] for module, _ in _brought_in_full(path, either)}


def _brought_in_full(path, either):
    """[(module, what is asked of it), ...] of the imports by their whole name in the Python file [path], if one
    may be of [either] of some modules, a pattern; what is asked is None where that is all, or where nobody can tell."""
    text = S._read_text(str(path)) or ""  # skipcq: PYL-W0212
    if not re.search(rf"^[ \t]*(?:from[ \t]+|import[ \t]+(?:[^#\n]{{0,300}}?[ \t,])?)(?:{either})\b", text, re.MULTILINE):
        return []
    try:
        nodes = list(ast.walk(ast.parse(text)))
    except (SyntaxError, ValueError, RecursionError):  # such as one of Python 2
        return [(module, None) for module in re.findall(r"^[ \t]*(?:from|import)[ \t]+([\w.]+)", text, re.MULTILINE)]
    found = [(node.module, None if node.names[0].name == "*" else [each.name for each in node.names]) for node in nodes if isinstance(node, ast.ImportFrom) and not node.level]
    whole = [(each.name, each.asname) for node in nodes if isinstance(node, ast.Import) for each in node.names]
    return found + [(name, re.findall(rf"(?<![\w.]){re.escape(alias or name)}\.(\w+)", text)) for name, alias in whole]


def _only_there(here, root):
    """The names of the modules in the folder [here] that nothing at the top of the project, nor of Python, is called."""
    names = {each.stem for each in here.iterdir() if each.suffix == ".py" or each.is_dir() and each.name.isidentifier()} - PYTHONS_OWN - {"__init__"}
    return [name for name in sorted(names) if not any(Path(root, first, f"{name}{end}").exists() for first in ("", "src", "lib") for end in ("", ".py"))]


def _has_what_is_asked(here, module, asked):
    """Whether the [module] in the folder [here] has one of the names that are [asked] of it, or is there where None says which."""
    file = here.joinpath(*module.split("."))
    held = [S._read_text(str(each)) or "" for each in (file.with_suffix(".py"), file / "__init__.py") if each.is_file()]  # skipcq: PYL-W0212
    if asked is None:
        return bool(held)
    return any(at_the_top(each, name)[0] for name in dict.fromkeys(asked) for each in held) or any((file / f"{name}.py").is_file() for name in asked)


def _js_packages(root):
    """What the project calls its own JavaScript modules besides their paths, for this tool call; None without the helper."""
    held = _kept("js packages")
    if root not in held and S.PACKAGES is not None:
        listed = S._git_files(Path(root))  # skipcq: PYL-W0212
        names = listed if listed is not None else (_show_below(path, root) for path in S._regular_files(Path(root)))  # skipcq: PYL-W0212
        held[root] = S.PACKAGES.Packages(str(root), [name for name in names if S.PACKAGES.MANIFESTS.search(name)], S.read_settings, S._read_text)  # skipcq: PYL-W0212
    return held.get(root)


def _show_below(path, root):
    return os.path.relpath(path, root).replace(os.sep, "/")


def _js_spec_matches(spec, caller_path, target_path, root):
    target = Path(target_path).with_suffix("")
    if target.name.endswith(".d"):
        target = target.with_name(target.name[:-2])  # list.d.ts says what list.js has
    targets = {str(target)}
    if target.name == "index":
        targets.add(str(target.parent))
    if spec.startswith("."):
        resolved = os.path.normpath(os.path.join(os.path.dirname(caller_path), spec))
        resolved = re.sub(r"(?:\.d)?\.[cm]?[jt]sx?$", "", resolved)
        return resolved in targets
    packages = _js_packages(root)
    if packages is not None:
        inside = packages.inside(spec, caller_path)
        if inside or inside is None and packages.outside(spec, caller_path):
            return bool(inside) and not targets.isdisjoint(inside)
    parts = [p for p in re.sub(r"^[@~#]/", "", spec).split("/") if p]
    target_parts = _parts_without_suffix(target_path, root)
    return bool(parts) and (target_parts[-len(parts) :] == parts or list(target.parts[-len(parts) :]) == parts)


def _jvm_visibility(model, package, top_name):
    """How a JVM caller file can see [package].[top_name]: explicit, package, wildcard, other (a clash) or None."""
    if model.get("pkg", "") == package:
        seen = "package"
    else:
        seen = None
    wanted = f"{package}.{top_name}" if package else top_name
    for fq, alias, wildcard in model.get("imp", []):
        if wildcard:
            if fq == package and seen is None:
                seen = "wildcard"
            continue
        last = alias or fq.rsplit(".", 1)[-1]
        if fq == wanted or fq.startswith(wanted + "."):
            return "explicit"
        if last == top_name:
            seen = "other"
    return seen


def _is_subtype(name, cls, model, target):
    """Whether class [name] extends or implements [cls], directly or through other known classes."""
    tables = [model.get("sup", {}), _target_models().get(target.path, {}).get("sup", {})]
    # list(): one step, so another worker thread adding a model cannot change the dict mid-loop.
    tables += [m.get("sup", {}) for m in list(_target_models().values())]
    seen, todo = set(), [name]
    while todo:
        current = todo.pop()
        if current in seen:
            continue
        seen.add(current)
        for table in tables:
            parents = table.get(current, ())
            if cls in parents:
                return True
            todo.extend(parents)
    return False


def _owners(target):
    """The names a call gives the type a member is declared in: the type's own and, for a member of a companion
    object, the class around it (`Repo.create()` for what the tree scopes as Repo.Companion.create)."""
    return {chain[-1] for chain in S.scope_variants(target.scope, target.companion) if chain}


def _declared_level(declared, cls, model, target, unique):
    """Confidence of a member call on a receiver the caller's file says is a [declared] class; with no class to
    go by, a single definition of the name makes it likely and several leave it possible."""
    if declared == cls:
        return 3
    if declared and declared in _target_models().get(target.path, {}).get("sup", {}).get(cls, ()):
        # Called through an interface or base class the target's class implements.
        return 2
    if declared and _is_subtype(declared, cls, model, target):
        # Called on a class that extends or implements the target's class: `c.area()` with
        # `val c = Circle(2.0)` reaches Shape.area's override, which a rename changes too, so
        # leaving the call behind broke the build.
        return 2
    if declared:
        return 1
    return 2 if unique else 1


def _field_types(model, receiver, caller):
    """
    The classes a field named [receiver] of the class [caller] is in is declared or constructed as (see
    _fields): from that class and from one it extends in the same file. [] when the receiver is no such field.
    """
    fields = model.get("fields")
    if not fields or caller is None or caller.kind == "file":
        return []
    parts = caller.scope.split(".") if caller.scope else []
    if not caller.member:
        parts.append(caller.name)
    chain = [".".join(parts[:i]) for i in range(len(parts), 0, -1)]  # the innermost class first
    for cls in chain:
        if fields.get(cls, {}).get(receiver):
            return fields[cls][receiver]
    sup = model.get("sup", {})
    todo = [parent for cls in chain for parent in sup.get(cls.rsplit(".", 1)[-1], ())]
    if not todo:
        return []
    named = {}
    for symbol in model["syms"]:
        if symbol["k"] in CLASS_KINDS:
            named.setdefault(symbol["n"], []).append(_label(symbol))
    seen = set(chain)
    while todo:
        # A class of the same file by that name, when the file has only one.
        owners = named.get(todo.pop(), [])
        if len(owners) != 1 or owners[0] in seen:
            continue
        seen.add(owners[0])
        if fields.get(owners[0], {}).get(receiver):
            return fields[owners[0]][receiver]
        todo.extend(sup.get(owners[0].rsplit(".", 1)[-1], ()))
    return []


def _field_level(model, receiver, caller, site, target, root, unique):
    """
    What the caller's class adds to the confidence of a member call on one of its fields, reached through
    this or self (`this._store.dispose()`): the class the field's own declaration or initializer names is the
    target's, exact; one that extends or implements the target's class, likely. Weighed by whether the
    caller's file means the target's class by that name, as _sees_type weighs it for a supertype. 0 changes
    nothing, so a field whose class the file does not say is left as it was.
    """
    kinds = _field_types(model, receiver, caller)
    if not kinds:
        return 0
    target_model = _target_models().get(target.path) or models_for([target.path]).get(target.path, {})
    declaring = next((s for s in target_model.get("syms", ()) if s["k"] in CLASS_KINDS and _label(s) == target.scope), None)
    # How surely the caller's file means the target's class by that name, taken as certain when the model
    # does not list the class.
    seen = 3
    if declaring is not None:
        seen = _sees_type(model, site["path"], Node(target.path, declaring, target.lang), root, target_model) or 1
    return max(min(seen, _declared_level(kind, owner, model, target, unique)) for kind in kinds for owner in _owners(target))


# The confidence of one use, a branch per language family; the complexity predates the syntax trees. skipcq: PY-R1000
def assess(site, target, model, caller, root, unique):
    """
    The confidence (1 possible, 2 likely, 3 exact) that [site] in a file described by [model] uses
    [target], or None when the evidence says it is something else.
    """
    if _family(model["lang"]) != _family(target.lang):
        return None
    kind, receiver, qualified = site["kind"], site["receiver"], site["qualified"]
    same_file = site["path"] == target.path
    lang = model["lang"]
    family = _family(lang)
    caller_scope = []
    if caller is not None and caller.kind != "file":
        caller_scope = (caller.scope.split(".") if caller.scope else []) + [caller.name]
    plain_mention = kind == "use" and not target.is_class

    if target.member:
        owners = _owners(target)
        if receiver is None or receiver in itself(target.lang) or receiver in owners:
            if receiver in owners or (same_file and owners.intersection(caller_scope)):
                level = 3
            elif same_file and receiver is None and family == "jvm":
                level = 2
            elif receiver is None and family in ("python", "js", "go"):
                return None
            else:
                level = 2 if unique else 1
        else:
            if receiver.startswith("<new>:"):
                declared = receiver[6:]
            else:
                declared = model["vars"].get(receiver) or model["vars"].get(f"self.{receiver}") or model["vars"].get(f"this.{receiver}")
            level = max(_declared_level(declared, owner, model, target, unique) for owner in owners)
            # A field of the caller's class, reached through this or self, has its class from the field itself.
            if level < 3 and site["own"]:
                level = max(level, _field_level(model, receiver, caller, site, target, root, unique))
        if plain_mention and family == "jvm":
            level = min(level, 1)
        return level

    # Top-level function, class or object.
    if same_file and receiver in (None, "this", "self"):
        return 3
    if receiver and receiver.startswith("<new>:"):
        return None
    if family == "jvm":
        package = _target_models().get(target.path, {}).get("pkg", "")
        top = target.scope.split(".")[0] if target.scope else target.name
        if qualified and package and qualified.rstrip(".") in (package, f"{package}.{top}"):
            return 3
        if package and receiver == package and receiver not in model["vars"]:
            # `demo.greetAll()`: a one-part package name reads like a receiver.
            return 3
        if receiver and receiver[:1].islower() and receiver not in model["vars"]:
            # `other.greetAll()` names another package's function, not this one.
            packages = {m.get("pkg", "").split(".")[0] for m in list(_target_models().values())}
            packages.update(fq.split(".")[0] for fq, _, _ in model.get("imp", []))
            if receiver in packages - {""}:
                return None
        seen = _jvm_visibility(model, package, top)
        if seen in (None, "other"):
            return None
        if receiver not in (None, "this", "super") and not target.is_class and lang == "java":
            return None
        level = 3 if seen == "explicit" else (3 if unique else 2)
        if plain_mention:
            level = min(level, 1)
        return level
    if family == "python":
        target_parts = _parts_without_suffix(target.path, root)
        imported = model.get("py", {})
        if receiver is None:
            entry = imported.get(target.name)
            if entry:
                return 3 if entry[1] == target.name and _py_module_matches(entry[0], site["path"], target_parts, root, target.name) else None
            if any(_py_module_matches(m, site["path"], target_parts, root, target.name) for m in model.get("star", [])):
                return 2
            return None
        if receiver.startswith("<new>:"):
            return None
        if qualified and _py_module_matches(qualified.rstrip("."), site["path"], target_parts, root, target.name):
            return 3
        entry = imported.get(receiver)
        if entry:
            module = entry[0] + ("" if not entry[1] else ("" if entry[0].endswith(".") else ".") + entry[1])
            return 3 if _py_module_matches(module, site["path"], target_parts, root, target.name) else None
        return 1
    if family == "js":
        imported = model.get("js", {})
        if receiver is None:
            entry = imported.get(target.name)
            if entry:
                return 3 if _js_spec_matches(entry[0], site["path"], target.path, root) else None
            return 1 if not imported else None
        entry = imported.get(receiver)
        if entry:
            return 3 if entry[1] in ("*", "default") and _js_spec_matches(entry[0], site["path"], target.path, root) else None
        return 1
    if lang == "go":
        if os.path.dirname(site["path"]) == os.path.dirname(target.path):
            return 3 if receiver is None else 2
        target_dir = Path(S._rel(os.path.dirname(target.path), root)).parts
        if receiver is None:  # ``import . "path"`` brings in all the names of a package
            return 3 if any(alias == "." and _is_go_package(path, target_dir) for path, alias in model.get("imp", [])) else None
        for path, alias in model.get("imp", []):
            name = alias or path.rsplit("/", 1)[-1]
            if name == receiver:
                return 3 if _is_go_package(path, target_dir) else None
        # A method on a value (Go methods are top-level functions with a receiver).
        return 2 if unique else 1
    # Other languages: name only.
    if os.path.dirname(site["path"]) == os.path.dirname(target.path):
        return 2
    return 2 if unique else 1


def _is_go_package(path, folder):
    """Whether the import [path] of a file of Go is the package in [folder], the parts of its path below the project's root."""
    tail = path.split("/")[-min(3, len(folder)) :] if folder else []
    return bool(tail) and list(folder[-len(tail) :]) == tail


def _target_models():
    """{path: model} of the files that this tool call has read so far for the definitions it asks about. No longer than
    that: a file that is changed between two calls would be answered from what it said before."""
    return _kept("targets")


def itself(lang):
    """What a file of [lang] calls the object, or the class, that a method runs on: elsewhere it may be a variable like another."""
    family = _family(lang)
    return ("self", "cls", "super") if family == "python" else ("this", "super") if family in ("jvm", "js") else ("this", "self", "super", "cls", "static")


def _receiver_before(pre, lang):
    """(what a name is taken from, by the text [pre] before it on its line, None for nothing; whether that is reached through
    this or self)."""
    built = _CTOR_CHAIN.search(pre)
    if built:
        return "<new>:" + built.group(1), False
    match = _RECEIVER.search(pre) if lang in ARROW_MEMBERS or not pre.rstrip().endswith("->") else None
    if match:
        return match.group(1), bool(_OWN_FIELD.search(pre[: match.start(1)]))
    return "<expr>" if _CHAIN.search(pre) else None, False


def _kind_of_use(pre, post, lang):
    """How a line uses a name, by the text before it, [pre], and after it, [post]: a "ref" (``::name``), a "call" or another
    "use"."""
    if pre.rstrip().endswith("::"):
        return "ref"
    called = _CALL_AFTER.match(post) or re.search(r"\bnew\s+$", pre)
    block = lang in TRAILING_LAMBDA and _LAMBDA_AFTER.match(post) and not re.search(r"\b(?:class|object|interface)\b", pre)
    return "call" if called or block else "use"


def _in_text(pre, lang):
    """Whether what follows [pre], the text before it on its line, is in a string or a comment."""
    cleaned = _STRINGS_IN_LINE.sub('""', pre)
    if re.search(r"[\"'`]", cleaned.replace('""', "")):
        return True
    return (lang in C_LIKE and ("//" in cleaned or "/*" in cleaned)) or (lang in ("python", "ruby", "shell") and "#" in cleaned)


def classify(model, path, number, text, name, column):
    """What a whole-word hit is: None (comment, string, import or definition) or a site dict."""
    if _quiet(model, number):
        return None
    pre, post = text[:column], text[column + len(name) :]
    lang = model["lang"]
    if lang in QUOTES_NAMES and pre.endswith("`") and post.startswith("`"):
        pre, post = pre[:-1], post[1:]
    if _in_text(pre, lang) or _IMPORT_LINE.search(text):
        return None
    for symbol in model["syms"]:
        if symbol["s"] == number and symbol["n"] == name:
            return None
    kind = _kind_of_use(pre, post, lang)
    receiver, own = _receiver_before(pre, lang)
    qualified = None
    dotted = _QUALIFIED.search(pre)
    if dotted and dotted.group(1).count(".") > 1:
        qualified = dotted.group(1)
    # own: the receiver is reached through this or self
    return {"path": path, "line": number, "text": text, "kind": kind, "receiver": receiver, "qualified": qualified, "own": own}


# ----------------------------------------------------------------------------- graph walk


class Walk:
    """Callers of a set of nodes, level by level, with the best confidence for each."""

    def __init__(self, root, min_level, expand_level, budget_s=None, max_callers=None, max_tests=None, started=None):
        self.root = root
        self.budget_s = budget_s
        self.max_callers = max_callers
        self.max_tests = max_tests  # stop once more Gradle or pytest test files than this reach the start
        self.started = time.monotonic() if started is None else started  # the tool's start, so the budget covers it all
        self.deadline = self.started + budget_s if budget_s is not None else None
        self.stop = None  # {"depth", "why": time, callers or tests, "partial": a level was cut short, "estimate"}
        self.unread = None  # (depth, files left unread, files that mention the names, names) when the time ran out
        self.tests = set()  # test files among the callers
        self.min_level = min_level
        self.expand_level = expand_level
        self.nodes = {}  # key -> Node
        self.depth = {}  # key -> depth
        self.level = {}  # key -> confidence of the path from the start
        self.via = {}  # key -> (target key, site, edge level)
        self.hidden = 0
        self.too_common = []
        self.not_followed = 0
        self.watch = set()  # keys of removed definitions: a changed start that still uses one is reported
        self.start_uses = []  # (start key, removed key, site)
        self.servers = set()  # language servers that answered
        self.server_note = None  # why a language server was not used, when it was asked
        self.server_time = 0.0
        self.server_dropped = 0  # same-named uses the language server did not list
        self.server_off = False  # the language server was still loading: name matches from then on

    def server_references(self, target, uses=()):
        """
        {(path, line): column} of [target]'s references from a language server, or None to match by name.
        [uses] are the files where its name appears, opened with their current text before asking.
        """
        lsp = getattr(S, "LSP", None) if S is not None else None
        if lsp is None or target.kind == "file" or target.name != target.search_name or not lsp.enabled():
            return None
        # A removed definition has no place in the working tree to ask about: its old line may now hold other code.
        if target.key in self.watch:
            return None
        if self.server_off:
            return None
        if self.server_time > LSP_BUDGET_S:
            self.server_note = f"Language server time budget ({LSP_BUDGET_S} s) used up; later levels matched by name."
            return None
        column = lsp.column_of(target.path, target.line, target.name)
        if column is None:
            return None
        started = time.monotonic()
        try:
            # Every wait inside, starting a server included, ends within what is left of the budget.
            with lsp.within(LSP_BUDGET_S - self.server_time):
                refs, server = lsp.references_at(target.path, target.line, column, str(self.root), include_declaration=False, uses=uses)
        except lsp.LspError as exc:
            self.server_note = f"Language server not used: {exc}. Callers matched by name."
            if isinstance(exc, (lsp.LspLoading, getattr(lsp, "LspUnloaded", lsp.LspLoading))):
                # It will not have loaded by the next target either: the rest of this call matches by name.
                self.server_off = True
            return None
        finally:
            spent = time.monotonic() - started
            self.server_time += spent
            if self.deadline is not None:
                self.deadline += spent  # the language server has a budget of its own
        self.servers.add(server)
        root = Path(self.root)
        return {(path, line): col for path, line, col in refs if root in Path(path).parents}

    def start(self, nodes):
        for node in nodes:
            self.nodes[node.key] = node
            self.depth[node.key] = 0
            self.level[node.key] = 3
            model = models_for([node.path]).get(node.path)
            if model:
                _target_models()[node.path] = model

    # Each hit of the names, placed by the tree where there is one and by the patterns elsewhere, each target weighed both ways; the complexity predates the syntax trees. skipcq: PY-R1000
    def callers(self, frontier, depth, hits=None):
        """Adds the callers of [frontier] at [depth]; returns the keys of the new nodes."""
        names = {}
        for key in frontier:
            node = self.nodes[key]
            names.setdefault(node.search_name, []).append(node)
        for path, model in models_for(sorted({n.path for nodes in names.values() for n in nodes})).items():
            _target_models().setdefault(path, model)
        if hits is None or set(hits_names(hits)) - set(names):
            hits = grep_names(self.root, names)
        defs = definitions_in(hits, list(names))
        families, everyone = {}, {}
        for name, found_defs in defs.items():
            langs = models_for(sorted({d[0] for d in found_defs}))
            for path, model in langs.items():
                _target_models().setdefault(path, model)  # a class that overrides the method says there what it stands on
            for path, _ in found_defs:
                family = _family(langs.get(path, {}).get("lang"))
                families[(name, family)] = families.get((name, family), 0) + 1
            # Every definition of the name, whether the walk asks about it or not: what a use could reach instead.
            everyone[name] = [Node(path, symbol, langs[path]["lang"]) for path, symbol in found_defs if path in langs]
        if self.max_tests is not None and self._too_many_tests_by_name(hits, names, families, depth):
            return []
        counts = {}
        for lines in hits.values():
            for _, _, found in lines:
                for name, _ in found:
                    counts[name] = counts.get(name, 0) + 1
        server_refs = {}
        files_with = {}
        for path, lines in hits.items():
            for _, _, found in lines:
                for name, _ in found:
                    files_with.setdefault(name, set()).add(path)
        for nodes in names.values():
            for target in nodes:
                refs = self.server_references(target, sorted(files_with.get(target.search_name, ())))
                if refs is not None:
                    server_refs[target.key] = refs
        # References only the language server found (an aliased import, say): visited like grep hits.
        extra = {}
        seen = {(path, number) for path, lines in hits.items() for number, _, _ in lines}
        for target_key, refs in server_refs.items():
            for (path, number), column in refs.items():
                if (path, number) not in seen:
                    extra.setdefault(path, {}).setdefault(number, []).append((target_key, column))
        skipped = []
        models = models_for(sorted(set(hits) | set(extra)), self.deadline, skipped)
        if skipped:
            # The files at this depth, not a running sum over depths: deeper levels search other names.
            self.unread = (depth, len(set(skipped)), len(set(hits) | set(extra)), sorted(names))
            self.stop = {"depth": depth, "why": "time", "partial": True}
        rows = [(path, number, text, found, None) for path, lines in hits.items() for number, text, found in lines]
        for path, numbers in extra.items():
            model = models.get(path)
            if model is None:
                continue
            for number, entries in numbers.items():
                lines = S.LSP._lines(path)
                text = lines[number - 1] if 0 < number <= len(lines) else ""
                for target_key, column in entries:
                    word = re.match(r"[\w$]+", text[column:])
                    if word:
                        rows.append((path, number, text, [(word.group(0), column)], target_key))
        found_new = []
        reads = {}  # path -> what the tree read of the file, for the files of this level that have a tree
        # Matching the files already read is cheap next to reading them: it gets half the budget again.
        hard_stop = self.deadline + self.budget_s / 2 if self.deadline is not None else None
        level_cap = self.max_callers * CALLERS_IN_LEVEL_FACTOR if self.max_callers is not None else None
        for count, (path, number, text, found, only) in enumerate(rows):
            if self.stop and self.stop["why"] in ("tests", "callers"):
                break
            if hard_stop is not None and count % 256 == 255 and time.monotonic() > hard_stop:
                self.stop = {"depth": depth, "why": "time", "partial": True}
                break
            model = models.get(path)
            if model is None:
                continue
            if path not in reads:
                reads[path] = _reading(path, model, _tree_until())
            reading, source = reads[path]
            # A use only a language server listed is placed by the line patterns, as before.
            by_tree = reading is not None and not only
            for name, column in found:
                hit = _tree_hit(path, model, reading, source, number, name, column) if by_tree else None
                if hit is not None:
                    site, symbol = hit
                elif by_tree and not reading["err"]:
                    continue  # the tree read the file, and it holds no use of the name there
                else:
                    # The line patterns: no tree read the file, or the grammar misread part of it, where a use the
                    # reading does not hold may still be one.
                    site = classify(model, path, number, text, name, column)
                    if site is None:
                        continue
                    symbol = _enclosing(model, number)
                caller = Node(path, symbol, model["lang"])
                if symbol is None:
                    caller.lines = (number,)
                targets = [self.nodes[only]] if only else names.get(name, [])
                for target in targets:
                    if target.contains(number) and target.path == path:
                        continue
                    if _family(model["lang"]) != _family(target.lang):
                        # Another language's symbol of that name: assess says so, and a server's list must not.
                        continue
                    refs = server_refs.get(target.key)
                    other_symbol = False
                    if refs is not None:
                        # The language server decides: listed means exact. A use it does not list is another
                        # symbol of that name, which min_confidence: possible shows as the name match it is.
                        other_symbol = (path, number) not in refs
                        edge = 1 if other_symbol else 3
                    else:
                        unique = families.get((name, _family(target.lang)), 0) <= 1
                        edge = _tree_edge(site, target, unique, targets, everyone.get(name, ()))
                        if edge is None:
                            edge = assess(site, target, model, caller, self.root, unique)
                    if not edge:  # None: the patterns cannot say; 0: the tree says it is another symbol's
                        continue
                    level = min(edge, self.level[target.key])
                    if level < self.min_level:
                        if other_symbol:
                            self.server_dropped += 1
                        else:
                            self.hidden += 1
                        continue
                    key = caller.key
                    if key in self.depth and self.depth[key] < depth:
                        if self.depth[key] == 0 and target.key in self.watch and key != target.key:
                            self.start_uses.append((key, target.key, site))
                        continue
                    if key not in self.nodes:
                        if level_cap is not None and len(found_new) >= level_cap:
                            self.stop = {"depth": depth, "why": "callers", "partial": True}
                            continue
                        self.nodes[key] = caller
                        self.depth[key] = depth
                        found_new.append(key)
                        if self.max_tests is not None and _picked_test(path, self.root):
                            self.tests.add(path)
                            if len(self.tests) > self.max_tests:
                                self.stop = {"depth": depth, "why": "tests", "partial": True}
                    if level > self.level.get(key, 0):
                        self.level[key] = level
                        self.via[key] = (target.key, site, edge)
        for name, count in counts.items():
            if count > MAX_HITS_TO_EXPAND:
                self.too_common.append((name, count))
        return found_new

    def _too_many_tests_by_name(self, hits, names, families, depth):
        """
        Before reading any file: True (and stops) when more test files than max_tests import by name, from
        where it is defined, a start that is neither a member nor a constructor and whose name is defined once in its
        language. Such an import is a real use, so the count is a safe lower bound found without parsing.
        """
        unique = {
            name: nodes
            for name, nodes in names.items()
            if name not in KEYWORDS
            and not any(n.member or n.name in ("__init__", "constructor") for n in nodes)
            and all(families.get((name, _family(n.lang)), 0) <= 1 for n in nodes)
        }
        homes = {name: {_start_home(n, self.root) for n in nodes} - {None} for name, nodes in unique.items()}
        if not unique:
            return False
        using = set(self.tests)
        own = {n.path for nodes in names.values() for n in nodes}  # where the starts are defined
        for path, lines in hits.items():
            if path in own or path in using or not _picked_test(path, self.root):
                continue
            named = {name for _, _, found in lines for name, _ in found}
            if any(_test_uses_start(path, name, homes[name], self.root) for name in named if homes.get(name)):
                using.add(path)
        if len(using) <= self.max_tests:
            return False
        self.tests = using
        counted = sorted(name for name in unique if homes.get(name))
        self.stop = {"depth": depth, "why": "tests", "partial": True, "estimate": True, "names": counted}
        return True

    def out_of_time(self):
        return self.deadline is not None and time.monotonic() > self.deadline

    def callers_found(self):
        return sum(1 for depth in self.depth.values() if depth > 0)

    def stop_note(self, max_depth, narrow):
        """
        A plain sentence on where and why the walk stopped early, or None when it did not. It opens with
        "Incomplete:" and a reply puts it before its counts, which are only what was found so far.
        """
        if not self.stop:
            return None
        depth = self.stop["depth"]
        took = f"{time.monotonic() - self.started:.1f} s"
        if self.stop["why"] == "callers" and self.stop.get("partial"):
            why = (
                f"Incomplete: more than {self.max_callers * CALLERS_IN_LEVEL_FACTOR} callers were found at depth {depth} of {max_depth}, "
                f"so the rest of that depth and deeper callers were not traced ({took})."
            )
        elif self.stop["why"] == "callers":
            why = (
                f"Incomplete: {self.callers_found()} callers to depth {depth} of {max_depth} passed the limit of {self.max_callers}, "
                f"so deeper callers were not traced ({took})."
            )
        elif self.stop["why"] == "tests":
            why = f"Incomplete: more than {self.max_tests} test files reach it at depth {depth}, so tracing stopped there ({took})."
        elif self.stop.get("partial"):
            unread = ""
            if self.unread:
                _, left, total, names = self.unread
                what = f"'{names[0]}'" if len(names) == 1 else f"the {len(names)} names searched at that depth"
                unread = f", with {left} of the {total} file(s) that mention {what} not read yet"
            why = (
                f"Incomplete: the {self.budget_s} s time budget ran out at depth {depth} of {max_depth}{unread} ({took}). "
                "Files read so far are cached, so calling again gets further."
            )
        else:
            why = (
                f"Incomplete: the {self.budget_s} s time budget ran out after depth {depth} of {max_depth}, so deeper callers were not traced ({took}). "
                "Files read so far are cached, so calling again gets further."
            )
        return f"{why} {narrow}"

    def next_frontier(self, keys):
        common = {name for name, _ in self.too_common}
        ready = []
        for key in keys:
            node = self.nodes[key]
            if node.kind == "file" or _is_test(node.path, self.root) or node.search_name in common or node.search_name in KEYWORDS:
                continue
            if self.level[key] < self.expand_level:
                self.not_followed += 1
                continue
            ready.append(key)
        ready.sort(key=lambda k: (-self.level[k], self.nodes[k].path, self.nodes[k].line))
        if len(ready) > MAX_EXPAND_PER_LEVEL:
            self.not_followed += len(ready) - MAX_EXPAND_PER_LEVEL
            ready = ready[:MAX_EXPAND_PER_LEVEL]
        return ready

    def run(self, starts, max_depth, first_hits=None):
        self.start(starts)
        frontier = [n.key for n in starts]
        for depth in range(1, max_depth + 1):
            if not frontier:
                break
            new = self.callers(frontier, depth, first_hits if depth == 1 else None)
            if self.stop:
                break
            frontier = self.next_frontier(new) if depth < max_depth else []
            if not frontier:
                break
            # Widen only while there is time left and the callers found so far are few enough to read.
            if self.out_of_time():
                self.stop = {"depth": depth, "why": "time"}
            elif self.max_callers is not None and self.callers_found() > self.max_callers:
                self.stop = {"depth": depth, "why": "callers"}
            if self.stop:
                break
        return self


# ----------------------------------------------------------------------------- targets


def _project_root(args):
    root = S._resolve(args.get("path"))
    root = root if root.is_dir() else root.parent
    _TREE_CALL.root = root  # where a chain of receivers looks for the types it names
    return root


def _qualified_like(node, qualifier, root, model):
    """Whether [qualifier] (the parts of a name before its last one) names [node]'s scope: that scope
    alone (`Report.render`), behind the folders of its file (`demo.Report.render`), behind its file as
    a module (`tools.report.render` for tools/report.py), or behind its package."""
    module = _parts_without_suffix(node.path, root)
    chains = []
    for scope in S.scope_variants(node.scope, node.companion):
        chains += [scope, module[:-1] + scope, module + scope, model.get("pkg", "").split(".") + scope]
    return any(chain[-len(qualifier) :] == qualifier for chain in chains)


def _listed(path, root):
    """[path] as the list of definitions prints it: as [S._show] does, or absolute where that relative
    form would also name another file under the project [root], so the form printed picks this one."""
    shown = S._show(path)
    if not os.path.isabs(shown):
        other = Path(root, shown).resolve()
        if other != Path(path).resolve() and other.is_file():
            return str(Path(path).resolve())
    return shown


# Each way of naming a definition, each with its errors; the complexity predates the syntax trees. skipcq: PY-R1000
def resolve_targets(root, symbol, file=None, line=None, file_arg="file", line_arg="line", bare=False):
    """
    (nodes for the definition of [symbol], the grep hits for its name) or a ToolError.

    [file] picks one definition when the name has several. It is taken as the ambiguity list prints it,
    relative to the project [root], relative to the current directory, or absolute, symlinks followed;
    a relative path that fits a defining file in both places is an error that asks for the absolute one.
    [file_arg] and [line_arg] are the arguments the caller reads them from, named in the list of definitions.
    With [bare], methods of an interface or without a body count as definitions in every language (see _bare_methods).
    """
    symbol = str(symbol or "").strip()
    if not symbol:
        raise S.ToolError("symbol is required, like 'render', 'Report.render' or 'tools.report.render'")
    if line in (None, ""):
        line = None
    else:
        try:
            line = int(line)
        except (TypeError, ValueError):
            raise S.ToolError(f"{line_arg} must be a line number, not {line!r}") from None
    parts = S.name_parts(symbol, r"\.|::|#")
    name, qualifier = parts[-1], parts[:-1]
    hits = grep_names(root, [name])

    def definitions(paths):
        found = []
        for path, model in models_for(sorted(paths)).items():
            # The file of a definition is read by tree though the call's tree budget had it answered by line pattern
            # (finding a common name among many files spends it): the nodes are the tree's then, as the reading of
            # their file always is (see _reading), on a cold cache as on a warm one.
            if _answered_by_pattern(path) and any(sym["n"] == name for sym in model["syms"]):
                model = _agreed_model(path, model)
            for sym in [*model["syms"], *(model.get("bare", ()) if bare else ())]:
                if sym["n"] != name:
                    continue
                node = Node(path, sym, model["lang"])
                if qualifier and not _qualified_like(node, qualifier, root, model):
                    continue
                if line and not (sym["s"] <= line <= sym["e"]):
                    continue
                found.append(node)
        return found

    if file:
        # Only the named file is parsed: the definition must be in it. A relative path can name a file
        # under the project and another under the current directory: when both define it, ask which.
        by_file = {str(c): definitions([str(c)]) for c in S._resolve_in(file, root)}
        holding = [path for path, nodes in by_file.items() if nodes]
        if len(holding) > 1:
            raise S._two_files(file, holding)
        found = by_file[holding[0]] if holding else []
        if not found:
            raise S.ToolError(f"No definition of {symbol!r} found in {file}. files_find_symbol lists close matches.")
    else:
        found = definitions(hits)
        if not found:
            raise S.ToolError(f"No definition of {symbol!r} found. files_find_symbol lists close matches.")
    groups = {}
    for node in found:
        groups.setdefault((node.path, node.scope, node.name), []).append(node)
    if len(groups) > 1:
        # With file given, every definition left is in that file: only a line tells them apart.
        pick = line_arg if file else f"{file_arg} (and {line_arg})"
        lines = [f"{symbol!r} has {len(groups)} definitions; pass {pick} or a qualified name like Class.{name} or module.{name}:"]
        for (path, scope, _), nodes in sorted(groups.items())[:15]:
            label = f"{scope}.{name}" if scope else name
            lines.append(f"  {_listed(path, root)}:{nodes[0].line} {nodes[0].kind} {label}")
        raise S.ToolError("\n".join(lines))
    nodes = next(iter(groups.values()))
    merged = nodes[0]
    merged.lines = tuple(sorted(n.line for n in nodes))
    merged.end = max(n.end for n in nodes)
    return [merged], hits


# Files whose matches are parsed to say what each is: past this a name is too common to be worth
# parsing for, and its matches are listed as text.
MAX_REFERENCE_FILES = 200
HOW_SURE = {3: "calls", 2: "likely calls", 1: "may call"}
HOW_SURE_CLASS = {3: "creates", 2: "likely creates", 1: "may create"}
HOW_SURE_USE = {3: "uses", 2: "likely uses", 1: "may use"}


def _how_sure(site, target, edge, by_tree):
    """The label of a use: how surely it reaches a definition, as a call, the making of a class, or (where a tree
    read the use, which the line patterns do not) a use that is no call: a reference to a function, a value read,
    a type named."""
    if by_tree and site["kind"] != "call":
        return HOW_SURE_USE[edge]
    return HOW_SURE_CLASS[edge] if target.is_class else HOW_SURE[edge]


_IMPORTED = re.compile(r"^\s*import\s+((?:`[^`]+`|[\w$]+)(?:\s*\.\s*(?:`[^`]+`|[\w$*]+))*)(?:\s+as\s+(?:`[^`]+`|[\w$]+))?\s*;?\s*(?://.*)?$")


def _importers(text, simple, targets, asked):
    """
    [node] among [targets] that the import line [text] names, a reference as a language server counts one: the name
    imported outright (``import demo.store.flush``), or qualifying what is (``import demo.Report.render`` names
    Report too), each by the path of its package and its scope against the import's; empty where the line is no
    import, names nothing of theirs (a library's of the same name), or none asked about.
    """
    match = _IMPORTED.match(text)
    parts = [part.strip("`") for part in re.split(r"\s*\.\s*", match.group(1))] if match else []
    if simple not in parts:
        return []
    found = []
    for node in targets:
        if node.key not in asked:
            continue
        package = _target_models().get(node.path, {}).get("pkg", "").split(".")
        chains = [[part for part in package + scope + [node.name] if part] for scope in S.scope_variants(node.scope, node.companion)]
        if any(parts[at: at + len(chain)] == chain for chain in chains for at in range(len(parts) - len(chain) + 1)):
            found.append(node)
    return found


def _tree_uses(key, model, reading, source, number, simple, word):
    """[(site, caller)] of the uses of [simple] that the tree read on line [number] of a file, each with the definition
    it sits in; empty where it read none there."""
    start = _line_start(reading, source, number)
    if start is None:
        return []
    line = _line_text(source, start)
    places = [_tree_hit(key, model, reading, source, number, simple, found.start()) for found in word.finditer(line)]
    return [(site, Node(key, symbol, model["lang"])) for site, symbol in (place for place in places if place is not None)]


def _pattern_calls(model, key, number, line, simple, word):
    """[(site, caller)] of the calls of [simple] the line patterns find on line [number], as reference_labels always
    weighed them, for a file no tree read."""
    sites = []
    for found in word.finditer(line):
        site = classify(model, key, number, line, simple, found.start())
        if site is not None and site["kind"] == "call":
            sites.append((site, Node(key, _enclosing(model, number), model["lang"])))
    return sites


def _best_use(sites, targets, families, asked, model, base):
    """
    (rank, target, site, edge, caller, meant) of the use among [sites] that reaches one of [targets] most surely: a
    definition asked about before another of the name, and at one confidence a call before a use that is no call (a
    line may hold both); None where none reaches any. The tree settles what it can (_tree_edge), and the line
    patterns' evidence weighs the rest (assess). [meant] is the definition asked about that the line likely reaches
    where the surest is another: a call through an interface is exactly the interface's, and likely what implements it.
    """
    best, meant = None, None
    for site, caller in sites:
        for target in targets:
            unique = families.get(_family(target.lang), 0) <= 1
            edge = _tree_edge(site, target, unique, targets, targets)
            if edge is None:
                edge = assess(site, target, model, caller, base, unique)
            if not edge:  # None: the patterns cannot say; 0: the tree says it is another symbol's
                continue
            rank = (edge, target.key in asked, site["kind"] == "call")
            if best is None or rank > best[0]:
                best = (rank, target, site, edge, caller)
            if edge > 1 and target.key in asked and (meant is None or edge > meant[0]):
                meant = (edge, target)
    if best is None:
        return None
    return best + (meant[1] if meant is not None and best[1].key not in asked else None,)


# Each way of reading a line that mentions the name, with its rules; the complexity predates the syntax trees. skipcq: PY-R1000
def reference_labels(simple, qualifier, base, matches, wanted=(), on_line=None):
    """
    ({path: {line: what that line is}}, whether the symbol index has the definition asked about, {(path, line)} of the
    lines a tree read and found to be no use of the definition asked about (a path as the match gives it), how many
    files a tree read) for the text matches [matches] ((path, line, text, context) with paths under [base]) of a
    symbol named [simple], qualified by [qualifier], or defined in one of the files [wanted] on line [on_line], for
    the files server's files_find_references; None when there are too many files to parse for it.

    "[definition]" of the one asked about, "[definition of Other.render]" of another that carries the name, or, for a
    call, which definition it reaches and how surely ("calls Report.render", "likely calls", "may call"; "creates" a
    class), by the receiver and the imports, as assess weighs callers. Where the guest read the file's syntax tree,
    the tree says it: every use has its label, one that is no call as well ("uses Report.render in draw"), each with
    the definition it sits in ("calls Report.render in draw", and "(likely Page.render)" after it where the definition
    asked about is another that the call likely reaches), and a line that is no use of the definition asked
    about (a use of another symbol of the name or of a value of that name, a comment, a string) is in the third part,
    for the caller to leave out. A definition and every other line keep no label. In a file the grammar misread in
    part, a line the reading holds no use of is the line patterns', as in a file no tree read.
    """
    try:
        # The server's own way, which asks about a folder once per call; pathlib's where the server has none.
        real_path = getattr(S, "_canonical", Path.resolve)
    except KeyError:
        real_path = Path.resolve
    real = {}

    def key_of(shown):
        # Each file once: a search hands back thousands of lines of a few thousand files, and a path was
        # resolved for every line, which was nearly all of a text-mode references call on a large project.
        if shown not in real:
            real[shown] = str(real_path(Path(base, shown)))
        return real[shown]

    paths = sorted({key_of(m[0]) for m in matches})
    if not paths or len(paths) > MAX_REFERENCE_FILES:
        return None
    _TREE_CALL.root = Path(base)  # as _project_root sets it for the tools of this module
    models = models_for([Path(path) for path in paths])
    if not models:
        return {}, False, set(), 0
    targets, families, asked = [], {}, set()
    for path, model in models.items():
        for symbol in model["syms"]:
            if symbol["n"] != simple:
                continue
            node = Node(path, symbol, model["lang"])
            targets.append(node)
            family = _family(node.lang)
            families[family] = families.get(family, 0) + 1
            if qualifier and not _qualified_like(node, qualifier, base, model):
                continue
            if wanted and str(Path(node.path).resolve()) not in wanted:
                continue
            if on_line is not None and not (node.line <= on_line <= node.end):
                continue
            asked.add(node.key)
    if not targets:
        return {}, False, set(), 0
    for node in targets:
        _target_models()[node.path] = models[node.path]
    word = re.compile(r"(?<![\w$])" + re.escape(simple) + r"(?![\w$])")
    labels, lines_of, reads, others, read = {}, {}, {}, set(), 0
    for path, number, text, _ in matches:
        key = key_of(path)
        model = models.get(key)
        if model is None:
            continue
        if key not in lines_of:
            source = S._read_text(key)  # skipcq: PYL-W0212 - the server's reader, as models_for reads files by it
            lines_of[key] = S.text_lines(source) if source is not None else []
            _target_models().setdefault(key, model)
            reads[key] = _reading(key, model, _tree_until())
            read += reads[key][0] is not None
        raw = lines_of[key]
        # The line as the file holds it: the columns count from its start, not from a trimmed copy.
        line = raw[number - 1] if 0 < number <= len(raw) else text
        here = labels.setdefault(key, {})
        defined = [node for node in targets if node.path == key and number in node.lines]
        reading, source = reads[key]
        if defined:
            here[number] = "[definition]" if any(node.key in asked for node in defined) else f"[definition of {defined[0].label}]"
            continue
        sites = _tree_uses(key, model, reading, source, number, simple, word) if reading is not None else []
        # Where the grammar misread part of the file, a use the reading does not hold may still be one: the line
        # patterns answer for that line, as for a file no tree read.
        by_tree = bool(sites) or (reading is not None and not reading["err"])
        if not by_tree:
            sites = _pattern_calls(model, key, number, line, simple, word)
        imported = _importers(line, simple, targets, asked) if reading is not None else []
        best = _best_use(sites, targets, families, asked, model, base)
        if best is not None:
            _, target, site, edge, caller, meant = best
            where = f" in {caller.label}" if by_tree and caller is not None and caller.kind != "file" else ""
            also = f" (likely {meant.label})" if by_tree and meant is not None else ""
            here[number] = f"{_how_sure(site, target, edge, by_tree)} {target.label}{where}{also}"
        elif imported:
            here[number] = f"imports {imported[0].label}"
        if by_tree and asked and not imported and (best is None or (best[1].key not in asked and best[5] is None)):
            others.add((path, number))  # no use of the definition asked about: another symbol's, or nothing the tree reads as a use
    return labels, bool(asked), others, read


# ----------------------------------------------------------------------------- formatting


def _level_arg(args, key, default):
    value = str(args.get(key) or default).strip().lower()
    if value not in LEVELS:
        raise S.ToolError(f"{key} must be exact, likely or possible")
    return LEVELS[value]


def _describe(node):
    span = f"{node.line}-{node.end}" if node.end and node.end != node.line else str(node.line)
    return f"{node.kind} {node.label} ({S._show(node.path)}:{span})"


def _fit(sections, max_chars, header, footer):
    """Joins sections of lines, shortening the longest lists until the reply fits [max_chars]."""
    for limit in (10**6, 40, 20, 10, 5, 2):
        out = list(header)
        for title, lines in sections:
            if not lines:
                continue
            out.append(title)
            out.extend(lines[:limit])
            if len(lines) > limit:
                out.append(f"  … {len(lines) - limit} more (raise max_chars to see them)")
        out.extend(footer)
        text = "\n".join(out)
        if len(text) <= max_chars:
            return text
    # Leave room for the clip notice, so the reply stays within the budget.
    return S._clip(text, max_chars)


def _walk_report(walk, root, max_depth, starts, skip=()):
    by_depth = {}
    for key, depth in walk.depth.items():
        if depth > 0:
            by_depth.setdefault(depth, []).append(key)
    sections = []
    tests = {}
    for depth in sorted(by_depth):
        # One heading per file, its callers under it: long paths are written once.
        files = {}
        for key in by_depth[depth]:
            if key in skip:
                continue
            files.setdefault(walk.nodes[key].path, []).append(key)
        order = sorted(files, key=lambda p: (-max(walk.level[k] for k in files[p]), p))
        rows = []
        for path in order:
            test = _is_test(path, root)
            entries = []
            for key in sorted(files[path], key=lambda k: (-walk.level[k], walk.via[k][1]["line"])):
                node = walk.nodes[key]
                target_key, site, _ = walk.via[key]
                target = walk.nodes[target_key]
                if test:
                    tests.setdefault(S._show(path), []).append(node.label)
                via = f" → {target.label}" if depth > 1 or len(starts) > 1 else ""
                kind = "" if site["kind"] == "call" else f" ({site['kind']})"
                entries.append(f"    {site['line']} {LEVEL_NAMES[walk.level[key]]}: {node.label}{via}{kind} — {S._shorten(site['text'].strip(), 90)}")
            rows.append(f"  {S._show(path)}{' [test]' if test else ''}\n" + "\n".join(entries))
        title = "Depth 1, direct callers (break if the signature or behaviour changes):" if depth == 1 else f"Depth {depth}, indirect:"
        sections.append((title, rows))
    footer = []
    if tests:
        listed = sorted(tests.items())
        more = f"; and {len(listed) - 12} more file(s)" if len(listed) > 12 else ""
        footer.append("Tests that reach it: " + "; ".join(f"{path} ({', '.join(sorted(set(names))[:3])})" for path, names in listed[:12]) + more)
    if walk.hidden:
        footer.append(f"Left out: {walk.hidden} use(s) below min_confidence.")
    if walk.too_common:
        names = ", ".join(f"{name} ({count} uses)" for name, count in sorted(set(walk.too_common))[:5])
        footer.append(f"Not traced further, too common: {names}.")
    if walk.not_followed:
        footer.append(f"{walk.not_followed} caller(s) not followed further (low confidence or past {MAX_EXPAND_PER_LEVEL} a level).")
    if walk.servers:
        dropped = f"; {walk.server_dropped} same-named use(s) it did not list left out" if walk.server_dropped else ""
        footer.append(f"Checked with {', '.join(sorted(walk.servers))}: its references are exact{dropped}.")
    # walk.server_note goes in the header (see _server_header), not here.
    return sections, footer, tests


def _server_header(walk):
    """Why callers were matched by name and not from a language server, for the second line of a reply:
    in a footer it read as an aside below a list a reader took for exact."""
    return [walk.server_note] if walk.server_note else []


# ----------------------------------------------------------------------------- tools


def tool_impact(args):
    if not str(args.get("symbol") or "").strip():
        return tool_change_impact(args)
    root = _project_root(args)
    max_depth = S._int(args, "depth", 2, high=5)
    min_level = _level_arg(args, "min_confidence", "likely")
    max_chars = S._int(args, "max_chars", DEFAULT_GRAPH_CHARS, low=200, high=100000)
    started = time.monotonic()
    starts, hits = resolve_targets(root, args.get("symbol"), args.get("file"), args.get("line"))
    walk = Walk(root, min_level, max(min_level, 2), IMPACT_BUDGET_S, MAX_CALLERS, started=started).run(starts, max_depth, hits)
    sections, footer, tests = _walk_report(walk, root, max_depth, starts)
    affected = [k for k, d in walk.depth.items() if d > 0]
    files = {walk.nodes[k].path for k in affected}
    reached = walk.stop["depth"] if walk.stop else max_depth
    note = walk.stop_note(max_depth, "To narrow it, pass depth: 1, file and line to pick one definition, or path to a smaller folder.")
    so_far = "Found so far: " if note else ""
    header = [f"Impact of {_describe(starts[0])}, callers to depth {reached}:"] + _server_header(walk)
    # When the walk stopped early, that comes first: the counts below it are a floor, not the impact.
    if note:
        header.append(note)
    if affected:
        header.append(
            f"{so_far}{len(affected)} caller(s) in {len(files)} file(s), {sum(len(v) for v in tests.values())} in tests ({time.monotonic() - started:.1f} s)."
        )
    elif walk.servers and walk.server_dropped:
        # An empty answer is not proof of no callers: a server that could not resolve the code lists nothing.
        header.append(
            f"{so_far}No callers that {', '.join(sorted(walk.servers))} confirmed; {walk.server_dropped} same-named use(s) it did not list "
            "were left out. Pass min_confidence: possible to see them, or check with files_search."
        )
    else:
        header.append(f"{so_far}no callers." if note else "No callers found.")
    return _fit(sections, max_chars, header, footer)


_CALL_SITE = re.compile(r"(?<![\w$])(new\s+)?([A-Za-z_$][\w$]*)\s*(?:<[^<>()=;]*>)?\s*\(")
_LAMBDA_SITE = re.compile(r"(?<![\w$])([a-z_][\w]*)\s*\{")


def _is_itself(candidate, node):
    """Whether [candidate] is the definition [node] itself."""
    return candidate.path == node.path and candidate.label == node.label and candidate.line == node.line


# ----------------------------------------------------------------------------- uses read by tree

_TYPES_READ = ("class", "interface", "object")  # what a definition the tree read may declare
_KINDS = {"c": "call", "m": "call", "f": "ref", "r": "use", "v": "use", "t": "use"}  # the kind classify gives each use the tree reads


def _server(name, default=None):
    """A global of the files server, or [default] where it has none by that name."""
    try:
        return getattr(S, name)
    except KeyError:
        return default


def _candidates_until():
    """When this tool call stops reading the files that define the names it resolves: CANDIDATE_BUDGET_S after the first
    it could read. None until then, so that the first is always read."""
    until = getattr(_TREE_CALL, "candidates", False)
    if until is False:
        _TREE_CALL.candidates = time.monotonic() + CANDIDATE_BUDGET_S
        return None
    return until


def _reading(path, model, until):
    """
    (what the tree said of the file [path] beyond its definitions, as the syntax module's unpacked gives it, the
    file's bytes), or (None, None) where the language has no tree, the file is not one or is gone, or the call's budget [until]
    is spent (see _tree_until, _candidates_until and CHAIN_BUDGET_S; None, no budget). Read once a tool call. What the grammar
    misread is in the reading under "err": no use is taken from there, and what asks whether a name is used lets the
    line patterns answer for a hit the reading does not hold in a file that has any.
    """
    syntax = _server("SYNTAX")
    if syntax is None or model["lang"] not in _server("TREE_LANGUAGES", ()):
        return None, None
    held = getattr(_TREE_CALL, "readings", None)
    if held is None:
        held = _TREE_CALL.readings = {}
    if path not in held or (held[path][0] is None and held[path][2] and (until is None or time.monotonic() < until)):
        try:
            # The server's own reader, as models_for reads files by it: this module is the server's helper, not its client.
            text = S._read_text(path)  # skipcq: PYL-W0212
        except OSError:
            text = None  # gone: what a change took away is known by its old version, as a definition a use may have meant
        extra = syntax.details(model["lang"], text, until) if text is not None else None
        source = text.encode("utf-8", "replace") if text is not None else b""
        # One the budget of this asker refused may still be read for another, which has its own (the last part).
        late = extra is None and until is not None and time.monotonic() >= until
        held[path] = (syntax.unpacked(extra) if extra is not None else None, source, late)
    return held[path][:2]


def _defined(reading, name, line):
    """[(first byte, what the reading says of it), ...] of the definitions called [name] at line [line] of the file
    a [reading] tells of."""
    return [(start, held) for start, held in reading["def"].items() if held[0] == name and held[1] == line]


def _types_around(reading, offset):
    """[first byte, ...] of the types the byte [offset] of a file lies in, the innermost first."""
    return sorted((start for start, held in reading["def"].items() if held[2] in _TYPES_READ and start <= offset <= held[3]), reverse=True)


def _declared_in(reading, start):
    """The first byte of the type the definition at [start] is declared straight in, counting the class around a
    companion object as where its members are declared; None for a top-level definition."""
    if "_in" not in reading:
        parents = {}
        for at in reading["def"]:
            around = [start for start in _types_around(reading, at + 1) if start != at]  # +1: inside the definition at `at`
            parents[at] = around[0] if around else None
        for at, parent in list(parents.items()):
            if parent is not None and "companion" in reading["def"][parent][9].split(","):
                parents[at] = parents.get(parent)
        reading["_in"] = parents
    return reading["_in"].get(start)


def _line_receiver(source, offset):
    """(the receiver, whether it is reached through this) that classify reads for a use at byte [offset] of [source]: as
    the line's text before the use gives it, by the patterns' own rules."""
    start = source.rfind(b"\n", 0, offset) + 1
    before = source[start:offset].decode("utf-8", "replace")
    built = _CTOR_CHAIN.search(before)
    if built:
        return "<new>:" + built.group(1), False
    match = _RECEIVER.search(before)
    if match:
        return match.group(1), bool(_OWN_FIELD.search(before[: match.start(1)]))
    return ("<expr>", False) if _CHAIN.search(before) else (None, False)


def _qualified(source, offset):
    """What classify reads as the qualification of a use at byte [offset] of [source]: the dotted names before it on
    its line, where there is more than one dot in them (``demo.store.flush()``)."""
    start = source.rfind(b"\n", 0, offset) + 1
    dotted = _QUALIFIED.search(source[start:offset].decode("utf-8", "replace"))
    return dotted.group(1) if dotted and dotted.group(1).count(".") > 1 else None


def _receiver_of(steps, source, offset):
    """
    (the receiver, whether it is reached through this) of a use at byte [offset], as the tree reads it where it reads
    one name: None for a call by name; the name before the dot (``store`` of ``store.save()``, the field of
    ``this.store.save()``), ``<new>:Foo`` for a member of a fresh ``Foo()``; and for any longer chain, which the tree
    does not type here, what classify reads from the line, so that the patterns weigh it as they did.
    """
    if not steps:
        return None, False
    own = steps[0] == ("this", "")
    if len(steps) == 1:
        if steps[0][0] == "super":
            return "super", own
        return ((steps[0][1] or steps[0][0]), own) if steps[0][0] in ("name", "this") else ("<expr>", own)
    if len(steps) == 2 and steps[0] == ("this", "") and steps[1][0] == "member":
        return steps[1][1], True
    if len(steps) == 2 and steps[0][0] == "name" and steps[1] == ("call", "") and steps[0][1][:1].isupper():
        return "<new>:" + steps[0][1], False
    return _line_receiver(source, offset)


def _tree_sites(node, model, reading, source):
    """
    [(site, name)] of the calls the definition [node] makes, as the reading of its file tells them; None where the
    reading does not hold [node], which the line patterns found. Each site is what classify gives for a call, with
    the receiver as the tree sees it (the name before the dot, this or super; <expr> for anything longer), and under
    "use" and "reading" what resolves it.
    """
    mine = _defined(reading, node.name, node.line)
    if node.kind == "file" or not mine:
        return None
    low, high = min(start for start, _ in mine), max(held[3] for _, held in mine)
    nested = []
    for symbol in model["syms"]:
        if symbol["s"] > min(node.lines) and symbol["e"] <= node.end and symbol["s"] not in node.lines:
            nested += [(start, held[3]) for start, held in _defined(reading, symbol["n"], symbol["s"])]
    sites = []
    for use in reading["use"]:
        name, offset, kind, _, _ = use
        if kind not in ("c", "m") or not low <= offset <= high or any(start <= offset <= last for start, last in nested):
            continue
        sites.append((_site_of(node.path, source, use, model, reading), name))
    return sites


def _site_of(path, source, use, model, reading):
    """
    What classify gives for a use the tree read: its line and that line's text; the kind classify gives a line of
    that shape (a call for a call or a member called, a reference for a function reference, a use for the rest); the
    receiver as the tree sees it (see _receiver_of); and under "use" and "reading" what resolves it.
    """
    offset, steps = use[1], use[3]
    receiver, own = _receiver_of(steps, source, offset)
    start = source.rfind(b"\n", 0, offset) + 1
    end = source.find(b"\n", offset)
    return {"path": path, "line": source.count(b"\n", 0, offset) + 1, "text": source[start:end if end >= 0 else len(source)].decode("utf-8", "replace"),
            "kind": _KINDS[use[2]], "receiver": receiver, "qualified": _qualified(source, offset), "own": own, "use": use,
            "reading": reading, "model": model}


def _line_start(reading, source, number):
    """The byte where line [number] of [source] starts, lines counted as grep counts them; None past the last."""
    if "_starts" not in reading:
        starts = [0]
        more = source.find(b"\n")
        while more >= 0:
            starts.append(more + 1)
            more = source.find(b"\n", more + 1)
        reading["_starts"] = starts
    starts = reading["_starts"]
    return starts[number - 1] if 0 < number <= len(starts) else None


def _line_text(source, start):
    """The line of [source] that starts at byte [start], as text."""
    end = source.find(b"\n", start)
    return source[start:end if end >= 0 else len(source)].decode("utf-8", "replace")


def _use_at(reading, offset, name):
    """The use of [name] the tree read at byte [offset] of a file, or None where it read none there."""
    if "_at" not in reading:
        at = {}
        for use in reading["use"]:
            at.setdefault(use[1], []).append(use)
        reading["_at"] = at
    return next((use for use in reading["_at"].get(offset, ()) if use[0] == name), None)


def _symbol_of(model, reading, owner):
    """The model's symbol for the definition a reading places a use in ([owner]: the first byte of its declaration);
    None where the reading places it in no definition (-1: the top of a file) and where the index does not list that
    definition (a property)."""
    held = reading["def"].get(owner)
    if held is None:
        return None
    return next((symbol for symbol in model["syms"] if symbol["n"] == held[0] and symbol["s"] == held[1]), None)


def _enclosing_of(model, reading, number, owner):
    """
    The model's symbol of the definition a use on line [number] is in, as the tree places it ([owner]: the first
    byte of that definition's declaration) where the index lists it; otherwise the innermost listed symbol whose
    lines hold the line: none at the top of a file, the class around a property's initializer, which the index does
    not list.
    """
    return _symbol_of(model, reading, owner) or _enclosing(model, number)


def _tree_hit(path, model, reading, source, number, name, column):
    """
    What a whole-word hit is, where the file's tree was read: (the site of the use, the model's symbol of the
    definition it sits in, None at the top of the file), or None where the tree read no use of [name] at column
    [column], counted in characters, of line [number] (the declaration's own name, a comment, a string, an import).
    """
    start = _line_start(reading, source, number)
    if start is None:
        return None
    at = start + len(_line_text(source, start)[:column].encode("utf-8"))
    use = _use_at(reading, at, name) or (_use_at(reading, at - 1, name) if source[at - 1 : at] == b"`" else None)
    if use is None:
        return None
    return _site_of(path, source, use, model, reading), _enclosing_of(model, reading, number, use[4])


def _agreed_model(path, model):
    """
    [model] read by tree instead, where the call's tree budget had it answered by line pattern, and kept in the
    caches in the pattern's stead; [model] where it was read by tree, or where the tree cannot read the file. What is
    compared with a reading of the file (always by tree: see _reading) must be read as it was, or the two disagree on
    what the file defines.
    """
    if not _answered_by_pattern(path):
        return model
    text = S._read_text(path)  # skipcq: PYL-W0212 - the server's reader, as models_for reads files by it
    symbols, how = S.file_symbols(text, model["lang"], None, None) if text is not None else (None, None)
    if not symbols or how != "tree":
        return model
    fresh = _build_model(text, model["lang"], symbols)
    try:
        st = os.stat(path)
    except OSError:
        return fresh
    _MEMORY[path] = (st.st_mtime_ns, st.st_size, fresh)
    _disk().put({path: _MEMORY[path]})
    _TREE_CALL.patterns.discard(path)
    return fresh


def _tree_edge(site, target, unique, candidates, peers=()):
    """
    The confidence the tree gives that the use [site] reaches [target], one of the [candidates] of its name; 0 where
    it says the use is another symbol's. None where the site did not come from a tree or the tree has no say, and
    the line patterns' evidence decides. A use the tree read is a use of the name as the source writes it, never a
    mention in a comment or a string, so a reference to a function weighs as surely as a call of it.
    """
    if "use" not in site:
        return None
    return _tree_level(site, target, unique, _receiver_evidence(site, candidates), peers)


def _declared_type(reading, offset, name):
    """
    The type a declaration gives the value [name] at the byte [offset] of a file: that of the innermost parameter or
    local in scope there (a lambda's parameter hides the function's of the same name), or of a property of a type
    around it; None where none does.
    """
    for local in sorted(reading["loc"], key=lambda row: -row[2]):
        if local[0] == name and local[2] <= offset <= local[3]:
            return local[1] or None
    return _field_type(reading, offset, name)


def _field_type(reading, offset, name):
    """The type of the property [name] that a name alone means at the byte [offset], by what the types and the anonymous
    objects around it declare in the file, the innermost first; None where it says none, and where none has one."""
    outside = False  # of the instances: past a class that is not an inner one
    for start, kind, _ in _scopes(reading, offset):
        if kind not in ("type", "object"):
            continue
        owners = _inside(reading, start, None)
        if not outside or reading["def"].get(start, ("",) * 3)[2] == "object":
            owners = [start, *owners]
        for owner in owners:
            fields = [reading["def"][at] for at in _inside(reading, owner, name) if reading["def"][at][2] in ("property", "param")]
            if fields:
                return fields[0][6] or None
        outside = outside or _stands_alone(reading, start)
    return None


def _declared_around(reading, name, around):
    """Whether a type of [around] ({first byte: name}) declares a definition called [name] straight in it."""
    return any(held[0] == name and _declared_in(reading, start) in around for start, held in reading["def"].items())


def _nested_class_level(site, candidate):
    """
    For a class of another file nested in another one, reached by its name alone: 0 where no import of the file names
    it (Kotlin reaches none such by name alone), None where one does or the class is this file's or top-level, and for
    Java, where a class has the nested ones of what it stands on.
    """
    if not (candidate.scope and candidate.path != site["path"]) or site["model"]["lang"] == "java":
        return None
    return None if _imports_member(site["model"], candidate) else 0


def _member_level(site, candidate):
    """
    For a use by its name alone, or through this: 3 for a member of a class around the use in the file's own reading,
    or of one they stand on where none around declares a member of that name (an inherited one, not an override); 0
    for a member of another class of the same file, and for a nested class of another file that no import names; None
    wherever the tree cannot tell: a function (a local one is scoped by the function around it, not by a class), a
    definition of another file, a member the file imports by name, a use outside every class the tree read.
    """
    reading, offset, path = site["reading"], site["use"][1], site["path"]
    if candidate.is_class:
        return _nested_class_level(site, candidate)
    if candidate.path != path or candidate.kind == "function":
        return None
    mine = _defined(reading, candidate.name, candidate.line)
    around = {start: reading["def"][start][0] for start in _types_around(reading, offset)}
    owners = {reading["def"][parent][0] for parent in (_declared_in(reading, start) for start, _ in mine) if parent is not None}
    if not around or not owners:
        return None
    if owners & set(around.values()):
        return 3
    if any(_inherits(reading, cls, owner, site["model"], candidate) for cls in around.values() for owner in owners):
        return None if _declared_around(reading, candidate.name, around) else 3
    return None if _imports_member(site["model"], candidate) else 0


def _inherits(reading, cls, owner, model, target):
    """
    Whether the class [cls] stands on the class [owner], through whatever is known: the supertypes each class of the
    file's reading declares (what it delegates to included), walked as far as they lead, or the models' tables.
    """
    if _is_subtype(cls, owner, model, target):
        return True
    by_name = {held[0]: held[8] for held in reading["def"].values()}
    seen, todo = set(), [cls]
    while todo:
        current = todo.pop()
        if current == owner:
            return True
        if current not in seen:
            seen.add(current)
            todo += [name for name in by_name.get(current, "").split(",") if name]
    return False


def _imports_member(model, candidate):
    """Whether the file's imports name the member [candidate] by the class it is declared in."""
    return any(fq.rsplit(".", 1)[-1] == candidate.name and fq.rsplit(".", 2)[-2] in _owners(candidate) for fq, _, wildcard in model.get("imp", []) if not wildcard)


def _receiver_type(reading, use):
    """
    The type a declaration gives the receiver of the use [use], where the tree reads the receiver as one name
    (``store`` of ``store.save()``), as a field of the class around (``store`` of ``this.store.save()``), or as a
    fresh instance of a capitalized name (``Foo().m()`` makes a Foo); None for any other receiver and where no
    declaration tells.
    """
    steps = use[3]
    if len(steps) == 1 and steps[0][0] == "name":
        return _declared_type(reading, use[1], steps[0][1])
    if len(steps) == 2 and steps[0] == ("this", "") and steps[1][0] == "member":
        return _field_type(reading, use[1], steps[1][1])
    fresh = len(steps) == 2 and steps[0][0] == "name" and steps[1] == ("call", "") and steps[0][1][:1].isupper()
    return steps[0][1] if fresh else None


def _receiver_evidence(site, candidates):
    """
    (declared, known) of a use whose receiver the tree reads as one name: the type a declaration gives it, and whether
    a class of that name declares a member of the use's name among [candidates] (then a member of any other class is
    out of reach); (None, False) for every other receiver, and where no declaration tells its type. A longer chain is
    typed step by step (see _chain_level).
    """
    declared = _receiver_type(site["reading"], site["use"])
    return declared, declared is not None and any(declared in _owners(each) for each in candidates if each.member)


def _super_level(site, candidate):
    """
    For a use through super: 3 for a member of a type a class around the use stands on, through whatever is known; 0
    for a member of another class, where the classes around declare what they stand on; None where they declare none.
    """
    reading, offset = site["reading"], site["use"][1]
    owners = _owners(candidate)
    around = [reading["def"][start] for start in _types_around(reading, offset)]
    if any(_inherits(reading, held[0], owner, site["model"], candidate) for held in around for owner in owners):
        return 3
    return 0 if owners and around and any(held[8] for held in around) else None


def _shadowed(site):
    """
    0 where a value in scope carries the name of the use [site], by what the use is alone, whatever the classes
    around it and its file's imports say: a call by its name alone calls a value a call can call (a function's type,
    a lambda, a function reference, a lambda's parameter), and a name read alone is the value of that name, whatever
    its type. None where no such value is in scope, and for a use through a receiver or a function reference (``::x``
    refers to no local).
    """
    (name, offset, kind, steps, _), reading = site["use"], site["reading"]
    if steps or kind == "f":
        return None
    in_scope = [local for local in reading["loc"] if local[0] == name and local[2] <= offset <= local[3]]
    if any(local[4] == "f" for local in in_scope):
        return 0
    return 0 if in_scope and site["kind"] != "call" else None


def _written_names(
    steps,
    model,
):
    """
    The names of a dotted qualifier from its first capitalized one on, a lowercase name before it being a package and
    a name the file imports under an alias the class it names; None where no name is capitalized (a value's names).
    """
    aliases = {alias: fq.rsplit(".", 1)[-1] for fq, alias, wildcard in model.get("imp", []) if alias and not wildcard}
    names = [aliases.get(step[1], step[1]) for step in steps]
    first = next((at for at, part in enumerate(names) if part[:1].isupper()), None)
    return None if first is None else names[first:]


def _class_paths(candidate):
    """
    The paths a class is reached by: the package of its file, then the names of its scope as Kotlin reaches it (a
    companion's through its object or its class) and its own name. A file read by line pattern lists a class declared
    in a companion object under the object's name with nothing to tell it was one, so for a candidate whose file was
    so read in this call the path without the object's is taken as well; one read by tree tells, and needs it not.
    """
    package = _target_models().get(candidate.path, {}).get("pkg", "").split(".")
    scopes = S.scope_variants(candidate.scope, candidate.companion)
    paths = [[part for part in package + list(scope) + [candidate.name] if part] for scope in scopes]
    short = [scope for scope in scopes if scope and not candidate.companion] if _answered_by_pattern(candidate.path) else []
    paths += [[part for part in package + list(scope[:-1]) + [candidate.name] if part] for scope in short]
    return paths


def _qualified_into(
    steps,
    name,
    candidate,
    model,
):
    """
    Whether a use [name], written after a dotted qualifier (``Outer.Inner``, the ``State`` of
    ``Coordinator.State.SignedIn``, or the ``State`` alone inside ``Coordinator``), can be [candidate], a class: the
    names written (see _written_names) and the use's own name end one of its paths (see _class_paths). So
    ``Other.Inner`` is not ``Outer.Inner``, whatever a file imports, and neither is a ``State`` of another class,
    nor a fully written one of another package; a use by its name alone, or through a lowercase name (a value), is
    any candidate's, and the other rules weigh it. A qualifier that is a type alias is not followed.
    """
    if not candidate.is_class or any(step[0] not in ("name", "member") for step in steps):
        return True
    written = _written_names(steps, model)
    if written is None:
        return True
    written.append(name)
    return any(len(path) >= len(written) and path[len(path) - len(written):] == written for path in _class_paths(candidate))


def _another_symbol(site, candidate):
    """
    0 where the tree reads the use [site] as another symbol's than [candidate] by what the use is alone (see
    _shadowed; _qualified_into; and by its kind): a type named is a class's, never a function's or a value's; a
    value read is a property's or a variable's, or a class's standing before its member (``Holder.make()``,
    ``Color.RED``, ``Widget::class``), never a function's or a method's. None where the tree does not say so.
    """
    shadowed = _shadowed(site)
    if shadowed is not None:
        return shadowed
    name, _, kind, steps, _ = site["use"]
    if not _qualified_into(steps, name, candidate, site["model"]) and not _is_that_class(site, candidate):
        return 0
    if kind == "t":
        return None if candidate.is_class else 0
    if kind in ("v", "r") and not candidate.is_class and candidate.kind not in VALUE_KINDS:
        return 0
    return None


def _tree_level(site, candidate, unique, evidence, peers=()):
    """
    The confidence (1 to 3) that the use [site], read by tree, reaches [candidate]; 0 where the tree says it reaches
    no definition of the project (see _another_symbol; or the receiver's declared type is a class of the project that
    declares no such member); None where the tree has no say and the line patterns' evidence decides. [peers] are the
    definitions of the name in the project.
    """
    another = _another_symbol(site, candidate)
    if another is not None:
        return another
    if site["model"]["lang"] != "java":
        return _by_its_steps(site, candidate, unique, evidence, peers)
    level = _on_chain_time(_java_level, site, candidate)
    if level is not None:
        return level
    if candidate.is_class or not site["use"][3] or site["use"][3][0][0] in ("this", "super"):
        return None if site["use"][3][:1] == (("super", ""),) else _by_its_steps(site, candidate, unique, evidence, peers)
    return _java_name_level(site, candidate, unique, evidence, peers)


def _by_its_steps(site, candidate, unique, evidence, peers):
    """As _tree_level, by what stands before the dot alone."""
    steps = site["use"][3]
    if not steps or steps == (("this", ""),):
        level = _member_level(site, candidate)
        return _package_level(site, candidate, peers) if level is None and not steps else level
    if steps == (("super", ""),):
        return _super_level(site, candidate)
    declared, known = evidence
    if declared is None:
        return _by_its_chain(site, candidate, unique, peers)
    level = _typed_level(declared, candidate, unique, site)
    return 0 if level == 1 and known else level


def _java_level(site, candidate):
    """
    For a use of Java, by what its names mean there, in whatever file that is declared: 3 for the class or the member
    [candidate] where it is the one; 2 for a member further up than another that may be meant as well, and for one that
    overrides it, or that it overrides; 0 where the use is of another; None where that cannot be told, as of a library's type.
    """
    if candidate.is_class:
        return _java_class_level(site, candidate)
    if "members" not in site:
        site["members"] = _java_members(site)
    found, _, _ = site["members"]
    reading = _read_of(candidate)[0]
    if reading is None or found is None and site["use"][3]:
        return None
    mine = [(start, held) for line in candidate.lines for start, held in _defined(reading, candidate.name, line)]
    if not mine:
        return None
    if not all(_in_a_type(reading, start) for start, _ in mine):
        return 0 if found else None
    return _java_member_level(site, candidate, reading, mine)


def _java_member_level(site, candidate, reading, mine):
    """As _java_level, for the member [candidate], which is [mine] in the [reading] of its file, by what _java_members says of the use."""
    found, typed, on_a_value = site["members"]
    starts = [start for start, _ in mine]
    owners = [_Typed("", candidate.path, _nesting(reading)[start]) for start in starts]
    if not found:
        return _where_none_is_found(typed, owners) if site["use"][3] else _by_static_import(site, candidate, mine, found == [])
    rows = [row for row in found if row[0] == candidate.path and row[1] in starts]
    if rows:
        return 3 if _of_one_type(found) else 2
    if _never_meant(site, [(candidate.path, *each) for each in mine]):
        return 0
    return _java_other_level(owners, typed, on_a_value)


def _never_meant(site, rows):
    """Whether the use [site] can be of none of the methods [rows] whatever a value turns out to be: through super, of static ones,
    and of those that take something else."""
    return site["use"][3][:1] == (("super", ""),) or all("static" in row[2][9].split(",") for row in rows) or not _that_take(site, rows, [])


def _of_one_type(rows):
    """Whether one type declares all of the members [rows]."""
    return all(_declarer(row).same(_declarer(rows[0])) for row in rows[1:])


def _by_static_import(site, candidate, mine, alone):
    """As _java_level, for a name alone that no class around is known to have, by what the file of the use [site] imports of a
    class by that name, or of all that one has: 0 where none of them has [candidate], which is [mine] in its file. None there,
    and never 3, where it is not said that the imports are [alone]: a class of a library that one around stands on may have
    the name first."""
    named, found = _of_the_imports(site, site["use"][0], _calls(site))
    starts = [start for start, _ in mine]
    if any(row[0] == candidate.path and row[1] in starts for rows in found for row in rows or ()):
        return 3 if alone and named else 2
    return 0 if (alone or named) and None not in found else None


def _statics_of(site, typed, name, called):
    """Those of what _java_own gives of the type [typed] that are static; None for no type of Java, or where that cannot be told."""
    rows = _java_own(site, typed, name, called) if typed is not None and _language(typed.path) == "java" else None
    return [row for row in rows if "static" in row[2][9].split(",")] if rows is not None else None


def _of_the_imports(site, name, called, by_given=True):
    """(whether the file of the use [site] imports the [name], of a method where it is [called] and else of a field, from a class;
    [what _java_own gives of it, ...] for each class that it imports it from, or else for each that it imports all of; [] for
    one that is none of the project's). With [by_given], of a method called by the name only what takes what the use gives."""
    model = site["model"]
    named = [fq.rpartition(".")[0] for fq in _imported_as(model, name)]
    found = []
    for owner in named or [fq for fq, _, wildcard in model.get("imp", []) if wildcard]:
        typed = _type_called(owner)
        rows = _statics_of(site, typed, name, called) if typed is None or typed.path is not None else []
        found.append(_that_take(site, rows, rows) if by_given and name == site["use"][0] else rows)
    return bool(named), found


def _where_none_is_found(typed, owners):
    """As _java_level, for a member of the types [owners], where a value of the type [typed], None for one that is not known,
    stands before the dot and no member of the name is known of it."""
    return 0 if typed is not None and all(_related(typed, owner) is False for owner in owners) else None


def _calls(site):
    """Whether the use [site] of Java is of a method, called or referred to: a field may have the name of one."""
    return site["use"][2] in ("c", "m", "f")


def _java_own(site, typed, name, called, above=False):
    """
    The methods called [name], or the field where it is not [called], that the type [typed] of the project declares or has from what
    it stands on, or only [above] it, by the rules of Java, as _members gives them: without those that another of them overrides or
    hides, and that the use [site] cannot get at. [] where it has none, and None where that cannot be told: a library's type, or one that is not read, may have it.
    """
    found, unknown = [], False
    for each in _lineage(typed):
        rows = _of_each(site, typed, each, name, called) if each is not None and not (above and each.same(typed)) else []
        if rows and not called:
            return rows
        if each is None or not rows and _misread(each.path, each.start):
            return found or None
        found += rows
        unknown = unknown or _may_have(each, name)
    return _least_overridden(found) or (None if unknown else [])


def _of_each(site, typed, each, name, called):
    """What _java_own gives of one type [each] that the type [typed] is or stands on."""
    return [row for row in _own(typed, each, _declared_at(each, name)) if _is_asked_for(site, (typed, each), row, called)]


def _is_asked_for(site, types, row, called):
    """Whether [row] is a method, where it is [called], or else a field, that the use [site] can get at; for the [types] see _gets_at."""
    return row[2][2] not in _TYPES_SEEN and called == (row[2][2] in ("function", "method")) and _gets_at(site, *types, row[2][9].split(","))


def _gets_at(site, typed, owner, modifiers):
    """Whether the use [site] may name a member with the [modifiers] that the type [typed] has of the type [owner]: what is private
    only in the same file, and in another package no more than what is public, or protected for a class that stands on the
    owner, and there only of itself where it is no static one."""
    if owner.path == site["path"] or "public" in modifiers or _language(owner.path) != "java":
        return True
    if "private" in modifiers:
        return False
    if _package_of(owner.path) == site["model"].get("pkg", "") or _kind_of(owner) == "interface":
        return True
    mine = [each for each in _types_out(site) if _stands_on(each, owner) is not False]
    of_itself = "static" in modifiers or not site["use"][3] or site["use"][3][0][0] in ("this", "super") and len(site["use"][3]) == 1
    return "protected" in modifiers and any(of_itself or _stands_on(typed, each) is not False for each in mine)


def _least_overridden(rows):
    """Those of the methods [rows] of a type that no other of them overrides or hides: one that takes the same in a type that
    stands on the other's, or in a class where the other is an interface's."""
    if len(rows) < 2:
        return rows
    told = [(row, _declarer(row), _takes_there(row)) for row in rows]
    return [row for row, owner, takes in told
            if not any(other is not row and _fits(theirs, takes) and _goes_before(nearer, owner) for other, nearer, theirs in told)]


def _goes_before(nearer, owner):
    """Whether what the type [nearer] declares goes before the same of the type [owner], where a type stands on both."""
    if nearer.same(owner):
        return False
    return _stands_on(nearer, owner) is True or _kind_of(owner) == "interface" != _kind_of(nearer) and not _stands_on(owner, nearer)


def _java_other_level(owners, typed, on_a_value):
    """As _java_level, for a member of the types [owners] that is none of those that a use on a value of the type [typed] may be:
    where it is called [on_a_value], 2 for one that overrides them, or that they override."""
    if any(owner.same(typed) for owner in owners):
        return 0
    related = [_related(typed, owner) if on_a_value else _stands_on(owner, typed) for owner in owners]
    if on_a_value and True in related:
        return 2
    return None if any(each is not False for each in related) else 0


def _java_members(site, by_given=True):
    """([(path, first byte, what the reading says of it), ...] of the members that the use [site] of Java may be by its name and
    by what it gives, [] or None where that cannot be told; the type that has them; whether a value of it stands before the dot).
    With no [by_given], whatever the use gives."""
    around, typed, above = _java_receivers(site, site["use"][3])
    for each in around:
        found = _java_own(site, each, site["use"][0], _calls(site), above) if each is not None and each.path is not None else None
        if found != []:
            return (_that_take(site, found, found) if by_given else found) if found else None, each, typed is not None
    return [] if around else None, typed, typed is not None


def _java_found(site, by_given):
    """The members that _java_members gives for the use [site], within the call's time for that; None once that is spent."""
    return _on_chain_time(lambda: _java_members(site, by_given)[0])


def _java_brought(site):
    """The members that the static imports of its file give the use [site] of a name alone; [] where something around may have the name."""
    if site["use"][3] or _java_members(site)[0] != []:
        return []
    found = _of_the_imports(site, site["use"][0], _calls(site), by_given=False)[1]
    return [] if None in found else [row for rows in found for row in rows]


def _java_receivers(site, steps):
    """([type, ...] where the member that the use [site] of Java names after the [steps] is looked for, one after the other; the
    type of what stands before the dot, None where nothing does, or this or super; whether to look only above those)."""
    if not steps:
        return _types_out(site), None, False
    if steps[0][0] == "super" and len(steps) == 1:
        return _super_types(site, steps[0][1])
    if steps[0][0] == "this" and len(steps) == 1:
        return _this_types(site, steps[0][1]), None, False
    typed = _java_chain(site, steps)
    typed = _value_of(typed) if typed is not None and typed.path is not None else None
    return [typed] if typed is not None else [], typed, False


def _this_types(site, label):
    """[what ``this`` is] at the use [site]; with a [label], ``Outer.this``, the type around called so. [] where there is none."""
    return [each for each in _types_out(site) if label in ("", _name_of(each))][:1]


def _java_chain(site, steps):
    """The type of what the [steps] before the dot of the use [site] of Java are, a value or a type itself, each by what its
    declaration says; None where one of them does not."""
    if len(steps) > CHAIN_STEPS:
        return None
    if steps[0][0] == "this":
        typed, at = next(iter(_this_types(site, steps[0][1])), None), 1
    elif steps[0][0] == "name":
        typed, at = _java_first(site, steps)
    else:
        return None
    while typed is not None and typed.path is not None and at < len(steps):
        kind, name = steps[at]
        called = at + 1 < len(steps) and steps[at + 1][0] == "call"
        typed = _java_step(site, typed, name, called) if kind == "member" else None
        at += 1 + called
    return typed if at >= len(steps) else None


def _java_first(site, steps):
    """(the type of the first name of the [steps] of the use [site] of Java, how many steps that takes): a value in scope, a
    member of what is around it, or a type, after its package where it is written with one."""
    name, path, offset = steps[0][1], site["path"], site["use"][1]
    called = len(steps) > 1 and steps[1][0] == "call"
    if called and name[:1].isupper():  # what is made, or cast
        return _as(_named_type(name, path, offset), named=False), 2
    local = _local_here(site["reading"], offset, name, called)
    for each in _types_out(site):
        if local is not None and each.start < local[2]:
            break  # the local is nearer
        found, typed = _java_first_in(site, each, name, called)
        if found or found is None and local is None:
            return typed, 1 + called
    if local is not None:
        written = site["reading"]["full"].get(("loc", local[2], name), local[1])
        return (_named_type(written, path, offset) if written else None), 1
    return _java_far_first(site, steps, name, called)


def _java_far_first(site, steps, name, called):
    """As _java_first, for what nothing around has: a member that a static import brings in, or a type."""
    brought = [row for rows in _of_the_imports(site, name, called)[1] for row in rows or ()]
    if called or brought:
        return _given_type(brought, called) if brought else None, 1 + called
    return _java_type_first(site, steps)


def _java_first_in(site, each, name, called):
    """(whether the type [each] has the [name] that a chain starts with, None where that cannot be told; the type it gives)."""
    if not called and _has_constant(each, name):
        return True, each
    found = _java_own(site, each, name, called)
    return found and True, _given_type(found, called) if found else None


def _java_type_first(site, steps):
    """As _java_first, for a type, after its package where it is written with one."""
    long = next((at for at, (kind, part) in enumerate(steps) if kind in ("name", "member") and part[:1].isupper()), 0)
    return _as(_named_type(".".join(part for _, part in steps[:long + 1]), site["path"], site["use"][1]), named=True), long + 1


def _as(typed, named):
    """The type [typed] of the project itself, where it is what is [named], or a value of it; any other as it is."""
    return _Typed(typed.name, typed.path, typed.start, named=named) if typed is not None and typed.path is not None else typed


def _java_step(site, typed, name, called):
    """The type of the member [name] of [typed], a value or a type itself: what a method gives where it is [called], what a field
    holds, a constant of an enum, or a type that stands in it."""
    if typed.named and name[:1].isupper():
        nested = _nested_type(typed, name)
        if nested is not None and nested.path is not None:
            return _as(nested, named=not called)
    value = _value_of(typed)
    if value is None or value.path is None:
        return None
    if not called and _has_constant(value, name):
        return value
    rows = _java_own(site, value, name, called)
    return _given_type(rows, called) if rows else None


def _has_constant(typed, name):
    """Whether [typed] is an enum of Java with the constant [name]."""
    return typed.path is not None and (typed.start, name) in _file_read(typed.path)[1]["const"]


def _types_out(site):
    """The types and the objects without a name that the use [site] stands in, from the inside out."""
    return [_Typed("", site["path"], start) for start, kind, _ in _scopes(site["reading"], site["use"][1]) if kind in ("type", "object")]


def _name_of(typed):
    """The name of the type [typed] of the project; "" for an object without one."""
    return _file_read(typed.path)[1]["def"].get(typed.start, ("",))[0] if typed.path is not None else typed.name.rpartition(".")[2]


def _super_types(site, label):
    """As _java_receivers, for ``super`` at the use [site], or ``Outer.super`` with the [label]: what is above the type around that is
    called so, or else the interface called so itself that the innermost one stands on."""
    named = _this_types(site, label)
    if named:
        return named, None, True
    around = _types_out(site)[:1]
    return [each for one in around for each in _stood_on(one) if each is None or _name_of(each) == label], None, False


def _is_that_class(site, candidate):
    """Whether the names at the use [site] of Java mean the class [candidate], as where one of them only inherits the next."""
    return site["model"]["lang"] == "java" and candidate.is_class and _on_chain_time(_java_class_level, site, candidate) == 3


def _java_class_level(site, candidate):
    """As _java_level, for a class: the one that the names written there mean."""
    name, offset, _, steps, _ = site["use"]
    reading = _read_of(candidate)[0]
    if reading is None or any(kind not in ("name", "member") for kind, _ in steps):
        return None
    typed = _named_type(".".join([*(step for _, step in steps), name]), site["path"], offset)
    if not steps and _hidden(site["reading"], offset, name):
        return 0  # a type parameter's name
    if typed is None or typed.path is None:
        if typed is None or "." not in typed.name.removeprefix("*."):
            return None
        written = ".".join(filter(None, [_package_of(candidate.path), candidate.scope, candidate.name]))
        return 3 if typed.name == written else 0  # else a library's, by its package or its class
    starts = [start for start, _ in _defined(reading, candidate.name, candidate.line)]
    return 3 if typed.path == candidate.path and typed.start in starts else 0


# Java's primitive types, each with the ones it widens to; what each is boxed to, and what else takes that or a text.
_WIDENS = {"byte": "short int long float double", "short": "int long float double", "char": "int long float double", "int": "long float double",
           "long": "float double", "float": "double", "double": "", "boolean": ""}
_WIDENS = {one: frozenset(more.split()) for one, more in _WIDENS.items()}
_BOXED = {"byte": "Byte", "short": "Short", "char": "Character", "int": "Integer", "long": "Long", "float": "Float", "double": "Double", "boolean": "Boolean"}
_ANY_VALUE = frozenset(("Object", "Comparable", "Serializable", "Constable"))
_ANY_TEXT = _ANY_VALUE | {"String", "CharSequence", "ConstantDesc"}
_STRICT, _BOXING, _VARIABLE = 1, 2, 3  # the steps in which Java looks for a method that takes what a call gives


def _that_take(site, rows, otherwise):
    """
    Those of the members [rows] that take what the call [site] gives, or [otherwise] where none does; all of them where it is no
    call. Java takes the methods of the first of its steps that has any, and of those the most specific one; what an
    argument is that the reading does not tell leaves every method that may take it.
    """
    given = site["reading"]["given"].get(site["use"][1])
    if given is None or not rows:
        return rows
    told = [(row, _takes_there(row), "varargs" in row[2][9].split(",")) for row in rows if row[2][2] in ("function", "method")]
    steps = [(row, takes, *_step_for(takes, many, given)) for row, takes, many in told]
    sure = min((step for _, _, step, certain in steps if step and certain), default=_VARIABLE)
    return _most_specific([each for each in steps if each[2] and each[2] <= sure]) or otherwise


def _most_specific(left):
    """The rows of [left], what _that_take has of each method, without those that another one goes before."""
    if all(certain for _, _, _, certain in left):
        left = [each for each in left if not any(_more_specific(other[1], each[1]) for other in left)]
    return [row for row, *_ in left]


def _step_for(takes, many, given):
    """(the step in which a method that [takes] these types, any number of the last one where that stands for [many], takes the
    arguments [given], None for none; whether all of them say so)."""
    fixed = [_argument_step(word, written) for word, written in zip(given, takes)] if len(given) == len(takes) else [None]
    certain = "?" not in given
    if None not in fixed:
        return max(fixed, default=_STRICT), certain
    if not many or len(given) < len(takes) - 1:
        return None, True
    each = [*takes[:-1], *[takes[-1].removesuffix("[]")] * (len(given) - len(takes) + 1)]
    return (None if None in [_argument_step(word, written) for word, written in zip(given, each)] else _VARIABLE), certain


def _argument_step(word, written):
    """The step in which a parameter declared as [written], "" for a type parameter, takes an argument of the type [word], or of one
    that is not told, "?"; None where it takes none such."""
    if word == written or word == "?":
        return _STRICT
    if word in _WIDENS and written in _WIDENS:
        return _STRICT if written in _WIDENS[word] else None
    if word in _WIDENS:
        return _BOXING if written in {"", _BOXED[word], *_ANY_VALUE, *(("Number",) if word not in ("char", "boolean") else ())} else None
    if word.endswith("[]"):
        return _STRICT if written in ("", "Object", "Cloneable", "Serializable", *_arrays_for(word[:-2])) else None
    return _STRICT if written in ("", "Object") or word == "String" and written in _ANY_TEXT else None


def _arrays_for(held):
    """The arrays that one of the type [held] may be given for, but for its own: of a primitive type none, "[]" a type parameter's."""
    return () if held in _WIDENS else ("[]", *(f"{each}[]" for each in (_ANY_TEXT if held == "String" else ("Object",))))


def _more_specific(one, other):
    """Whether a method that takes the types [one] goes before one that takes the [other] ones: each of them is one of the other's."""
    return one != other and len(one) == len(other) and all(_is_a(each, theirs) for each, theirs in zip(one, other))


def _is_a(one, other):
    """Whether Java's own type [one] is one of the type [other], as far as their names say it."""
    if one == other or one in _WIDENS:
        return one == other or other in _WIDENS[one]
    return other == "Object" and one != "" or one == "String" and other in _ANY_TEXT or one in _BOXED.values() and other in {*_ANY_VALUE, "Number"}


def _takes_there(row):
    """The last name of each type that the method of [row], one of those of _members, takes: "" for a type parameter's."""
    path, start, held = row
    own = {each for each, low, high in _file_read(path)[1]["own"] if low <= start <= high}
    return _short_types(own, held)


def _short_types(own, held):
    """The types that the method a reading says [held] of takes, each by its last name; "" for one that is its [own], a type
    parameter's."""
    return [each[len(each.rstrip("[]")):] if each.rstrip("[]") in own else each.rpartition(".")[2] for each in _takes(("", 0, held))]


def _in_a_type(reading, start):
    """Whether what is declared at the first byte [start] stands straight in a type or an anonymous object."""
    around = _nesting(reading)[start]
    return around in reading["anon"] or reading["def"].get(around, ("",) * 3)[2] in _TYPES_READ


def _declarer(row):
    """The type that the member [row], one of those of _members, is declared in."""
    return _Typed("", row[0], _nesting(_file_read(row[0])[1])[row[1]])


def _by_its_chain(site, candidate, unique, peers):
    """As _tree_level, for a use on something whose type the file does not write: what the names before the dot lead to."""
    steps = site["use"][3]
    return _on_chain_time(_chain_level, site, candidate, unique, peers) if len(steps) > 1 or steps[0][0] == "this" else None


def _java_name_level(site, candidate, unique, evidence, peers):
    """As _tree_level, for a use of Java on a value or a class of which _java_level cannot tell more than the names."""
    declared, known = evidence if not _hides_a_local(site) else (None, False)
    if declared is None and len(site["use"][3]) == 1:
        declared = _named_class(site["use"][3][0])
    if declared is None:
        return 0 if site["use"][3][0] in (("name", "java"), ("name", "javax")) else None
    if _another_of_the_name(site, declared, candidate) or _on_chain_time(_is_none_below, site, declared, candidate):
        return 0
    level = _typed_level(declared, candidate, unique, site)
    if level != 1:
        return 0 if level == 2 and _out_of_static_reach(declared, candidate, peers) else level
    return 0 if known or _has_it_itself(declared, peers) or _of_the_library(site, declared) else level


def _has_it_itself(declared, peers):
    """Whether a class called [declared] declares one of the members [peers]."""
    return any(declared in _owners(peer) for peer in peers if peer.member)


def _is_none_below(site, declared, candidate):
    """Whether the use [site] is on a value of a type that the file writes with more than its last name [declared], and the class of
    [candidate] stands on none that may be that one: only on another one that ends alike."""
    typed = _java_chain(site, site["use"][3]) if _written_longer(site["reading"], declared) else None
    reading, mine = _read_of(candidate)
    if typed is None or typed.path is None and not _is_of_a_library(typed) or not mine or _nesting(reading)[mine[0][0]] is None:
        return False
    owner = _Typed("", candidate.path, _nesting(reading)[mine[0][0]])
    lineage = _lineage(owner)
    if typed.path is not None and _stands_on(typed, owner) is not False:
        return False
    return not any(each is None or each.same(typed) or each.path is None and typed.path is None and _alike(each.name, typed.name) for each in lineage)


def _hides_a_local(site):
    """Whether what stands before the dot of the use [site] is the field of a class that a method declares, or an object there, and
    not the value of that method that has the same name: _receiver_evidence would take that one."""
    steps, reading = site["use"][3], site["reading"]
    local = _local_here(reading, site["use"][1], steps[0][1], False) if len(steps) == 1 and steps[0][0] == "name" else None
    return local is not None and any(each.start > local[2] and _inside(reading, each.start, steps[0][1]) for each in _types_out(site))


def _out_of_static_reach(declared, candidate, peers):
    """Whether [candidate] is a static method that no use on the class [declared] is one of, as none is looked for in what a value
    turns out to be: one of a class below it, or one that [declared] hides by its own of the same types, among the [peers]."""
    mine = _signatures(candidate.path, candidate.name, candidate.lines)
    owners = _owners(candidate)
    if declared in owners or not mine or not all("static" in modifiers for _, modifiers in mine.values()):
        return False
    reading, model = _read_of(candidate)[0], _target_models().get(candidate.path)
    if model is not None and any(_inherits(reading, owner, declared, model, candidate) for owner in owners):
        return True
    own = [takes for peer in peers if declared in _owners(peer) for takes, _ in _signatures(peer.path, peer.name, peer.lines).values()]
    return all(takes in own for takes, _ in mine.values())


def _named_class(step):
    """The class of Java that [step], all that stands before a dot, is by how it is written (``Instant`` of ``Instant.now()``), or
    None: a constant has no small letter. Its value was looked for before: no declaration gives it one."""
    return step[1] if step[0] == "name" and step[1][:1].isupper() and not step[1].isupper() else None


# The classes of java.lang that every file of Java has without an import, and Java's own types that are no class.
_JAVA_LANG = frozenset("""Object String StringBuilder StringBuffer CharSequence Class ClassLoader Comparable Iterable Runnable AutoCloseable Cloneable
    Appendable Readable Enum Record Number Boolean Character Byte Short Integer Long Float Double Void Math StrictMath System Runtime Process
    ProcessBuilder ProcessHandle Thread ThreadGroup ThreadLocal InheritableThreadLocal StackTraceElement StackWalker Package Module Throwable Error
    Exception RuntimeException boolean char byte short int long float double void""".split())


def _of_the_library(site, declared):
    """Whether the type called [declared] in the file of [site] is one of Java's own, whose members are none of the project's
    unless a class of the project stands on it: an array, one that comes without an import, or one imported from Java's packages."""
    model = site["model"]
    if model["lang"] != "java" or model.get("pkg", "").split(".")[0] in ("java", "javax", "jdk"):
        return False
    named = _imported_as(model, declared)
    if named or declared.endswith("]"):
        return all(fq.split(".")[0] in ("java", "javax") for fq in named)
    return declared in _JAVA_LANG and not _project_type(declared)


def _another_of_the_name(site, declared, candidate):
    """Whether the type called [declared] in the file of [site] is another class than the one of that name that the member
    [candidate] belongs to, as an import of the file says, or, where none names it, its being nested in a class that the
    file has nothing of. Told for Java alone, where what a file names is reached by these two or by its package."""
    model, owner = site["model"], candidate.scope.split(".")
    if not candidate.member or owner[-1] != declared:
        return False
    if _written_longer(site["reading"], declared):
        return _is_of_a_library(_on_chain_time(_java_chain, site, site["use"][3]))
    if candidate.path == site["path"]:
        return False
    package, named = _package_of(candidate.path), _imported_as(model, declared)
    outer = ".".join(filter(None, [package, *owner[:-1]]))
    if named:
        return f"{outer}.{declared}".lstrip(".") not in named
    around = {held[0] for held in site["reading"]["def"].values() if held[2] in _TYPES_READ}
    if declared in around:
        return True  # the file's own class of that name
    from_all = [fq for fq, _, wildcard in model.get("imp", []) if wildcard]
    if len(owner) == 1:
        return package not in (model.get("pkg", ""), *from_all)
    return outer not in from_all and not any(_inherits(site["reading"], cls, owner[-2], model, candidate) for cls in around)


def _is_of_a_library(typed):
    """Whether the type [typed] is one that the project does not declare, known by its package or by the class around it."""
    return typed is not None and typed.path is None and "." in typed.name.removeprefix("*.")


def _written_longer(reading, declared):
    """Whether the file of the [reading] writes the type [declared] with names before it somewhere, which say more than its last one."""
    return any(written.rpartition(".")[2] in ("", declared) for written in reading["full"].values())


def _imported_as(model, name):
    """The whole names that the file of [model] imports something called [name] by."""
    return [fq for fq, _, wildcard in model.get("imp", []) if not wildcard and fq.rpartition(".")[2] == name]


def _read_of(candidate):
    """
    (the reading of the file [candidate] is defined in, [(first byte, what it says of it), ...] of its definitions
    there); (None, []) where the language has no tree or the call's budget for such files (CANDIDATE_BUDGET_S) is spent.
    """
    model = _target_models().get(candidate.path) or models_for([candidate.path]).get(candidate.path)
    reading = _reading(candidate.path, model, _candidates_until())[0] if model is not None else None
    return reading, _defined(reading, candidate.name, candidate.line) if reading is not None else []


def _project_type(name):
    """Whether a class called [name] is declared in one of the files this call holds a model of."""
    return any(symbol["n"] == name and symbol["k"] in CLASS_KINDS for model in list(_target_models().values()) for symbol in model.get("syms", []))


def _extension_reaches(site, candidate):
    """
    Whether the file of [site] can see the extension [candidate]: it is the file's own; a private one is only that; one
    declared inside a class is that class's, or an import's that names it; a top-level one is seen by its package or by
    an import.
    """
    if candidate.path == site["path"]:
        return True
    if all("private" in held[9].split(",") for _, held in _read_of(candidate)[1]):
        return False
    if candidate.scope:
        return _imports_member(site["model"], candidate)
    package = _target_models().get(candidate.path, {}).get("pkg", "")
    return _jvm_visibility(site["model"], package, candidate.name) in ("explicit", "package", "wildcard")


def _extension_level(declared, site, candidate, mine):
    """
    The confidence of a call in the file of [site] on a receiver declared as [declared], for an extension whose
    definitions in its file's reading are [mine]: 3 where it is written for that type and the file can see it, 2 where
    for a type the declared one is known to stand on; 0 where the file cannot see it, or where it is written for
    another type and both types are classes of the project, so neither reaches the other; None where the tree cannot
    say (a type of a library, a type parameter).
    """
    written = {held[7] for _, held in mine}
    if declared in written:
        return 3 if _extension_reaches(site, candidate) else 0
    if any(_is_subtype(declared, typed, site["model"], candidate) for typed in written):
        return 2 if _extension_reaches(site, candidate) else 0
    if _project_type(declared) and all(_project_type(typed) for typed in written):
        return 0
    return None


def _typed_level(declared, candidate, unique, site):
    """
    The confidence of a call in the file of [site] on a receiver declared as [declared]: for an extension the tree
    read, as _extension_level weighs it; for a member, as assess weighs it; 0 for a top-level function that is no
    extension (a receiver calls none); None where no reading of the candidate's file tells.
    """
    mine = _read_of(candidate)[1]
    if mine and any(held[7] for _, held in mine):
        return _extension_level(declared, site, candidate, mine)
    owners = _owners(candidate)
    if owners:
        return max(_declared_level(declared, owner, _target_models().get(candidate.path, {}), candidate, unique) for owner in owners)
    return 0 if mine else None


def _package_level(site, candidate, peers):
    """
    For a use by its name alone of a top-level definition of another file: 3 where the use can reach no other of that
    name, the same package's one definition: the file declares none of that name and imports none, no other file of the
    package has a top-level one, and nothing that ``this`` may be there can have such a member (_unclaimed); 0 where
    [candidate] is private to its file. None wherever the tree cannot tell: another package's (the imports say), an
    extension (what stands for ``this`` says), a definition that has several (overloads, one per build flavour).
    """
    if candidate.scope or candidate.path == site["path"]:
        return None
    reading, model = site["reading"], site["model"]
    package = _package_of(candidate.path)
    if _jvm_visibility(model, package, candidate.name) != "package":
        return None
    if any(held[0] == candidate.name for held in reading["def"].values()):
        return None
    mine = _read_of(candidate)[1]
    if not mine or any(held[7] for _, held in mine):
        return None
    if all("private" in held[9].split(",") for _, held in mine):
        return 0
    return 3 if not _others_in(package, candidate, peers) and _on_chain_time(_unclaimed, site, candidate.name) else None


def _others_in(package, candidate, peers):
    """The definitions of [candidate]'s name among [peers] that are top-level ones of other lines of its [package]."""
    return [peer for peer in peers if not peer.scope and _package_of(peer.path) == package and _apart(peer, candidate)]


def _apart(one, other):
    return (one.path, one.line) != (other.path, other.line)


# ------------------------------------------------------------------- receivers of several steps, typed by the tree


# `enum class Mode` and the like declare a Mode, not a `class`.
_TYPE_LINE = re.compile(r"\b(?:enum\s+class|class|interface|object|typealias|enum|record)\s+`?((?:[^\W\d]|\$)[\w$]*)")
_TYPES_SEEN = _TYPES_READ + ("typealias",)

# Functions whose lambda has no receiver, whatever they are called on: Kotlin's own, and libraries' by their package.
_PLAIN_LAMBDAS = frozenset("""let also use takeIf takeUnless map mapNotNull mapIndexed flatMap forEach forEachIndexed onEach filter filterNot
    filterNotNull filterIndexed any all none count find first firstOrNull last lastOrNull single singleOrNull indexOfFirst indexOfLast sumOf
    maxBy minBy maxByOrNull minByOrNull sortedBy sortedByDescending groupBy associate associateBy associateWith partition
    joinToString getOrPut getOrElse repeat""".split())
_COROUTINES, _COMPOSE = "kotlinx.coroutines", "androidx.compose.runtime"
_LIBRARY_PLAIN = {"remember": _COMPOSE, "derivedStateOf": _COMPOSE}
# Those whose lambda has a CoroutineScope for its receiver, and what a scope calls something.
_IN_A_SCOPE = {"LaunchedEffect": _COMPOSE, **dict.fromkeys(("launch", "async", "withContext", "runBlocking", "coroutineScope", "supervisorScope",
                                                            "withTimeout", "withTimeoutOrNull"), _COROUTINES)}
_OF_A_SCOPE = frozenset("""coroutineContext isActive cancel ensureActive launch async plus produce actor broadcast newCoroutineContext future
    promise equals hashCode toString""".split())
_KNOWN_LAMBDAS = _PLAIN_LAMBDAS | set(_LIBRARY_PLAIN) | set(_IN_A_SCOPE)
_KNOWN_WORD = r"\b(" + "|".join(sorted(_KNOWN_LAMBDAS)) + r")\b"
# Where a project may call something of its own by one of those names, on one line or on several: a function; a value, a
# type, and without a name an enum, whose values may be (_enum_words); in Java a method, a field, a value of an enum, a part
# of a record and what a getter gives, any of which may be a value that is called. Each is searched for by itself: a match
# for a function or a value may reach over the declarations between, up to the first of the names.
_COMMENT = r"/\*(?:[^*]|\*+[^*/])*\*+/|//[^\n]*\n"
_ANNOTATED = r'@[\w:.]+(?:\((?:[^()"]|"[^"\n]*"|\([^()]*\))*\)|[^(\w:.])'  # what it is given may have any sign in it
_UP_TO_IT = rf"(?:{_COMMENT}|{_ANNOTATED}|[^={{}}/;@])*?"  # what a declaration has before its name
_COMMENTS = rf"(?:(?:{_COMMENT})\s*)*"
_TAKEN_BY_FUNCTION = r"\bfun\b" + _UP_TO_IT + _KNOWN_WORD + r"`?\s*(?:\(|/[*/])"
_TAKEN_BY_VALUE = r"\bva[lr]\s+(?:" + _UP_TO_IT + r"[\s.*/])??`?" + _KNOWN_WORD + r"`?\s*(?:[:=\n/]|by\b|get\b)"
_TAKEN_BY_TYPE = r"\benum\s+" + _COMMENTS + r"class\b|\b(?:class|object|interface|typealias)\s+" + _COMMENTS + r"`?" + _KNOWN_WORD
_TAKEN_IN_KOTLIN = (_TAKEN_BY_FUNCTION, _TAKEN_BY_VALUE, _TAKEN_BY_TYPE)
_TAKEN_IN_JAVA = r"[\w>\]/]\s*" + _KNOWN_WORD + r"\s*(?:\(|/[*/])"
# {what follows ``get`` in the name of a getter: the property it is to Kotlin}: getLast and getLAST are both last.
_GOTTEN = {form: word for word in _KNOWN_LAMBDAS for form in
           (word[0].upper() + word[1:], re.sub(r"^[a-z]+", lambda small: small.group(0).upper(), word))}
_HELD_IN_JAVA = (r"(?:^|[^.\w]|\.\.\.)\s*" + _KNOWN_WORD + r"\s*[;=,)}({/]"
                 r"|\bget(" + "|".join(sorted(_GOTTEN)) + r")\s*(?:\(|/[*/])")
# A function's type with a receiver (`Other.() -> Unit`), and the types of a value that no call calls.
_RECEIVER_TYPE = re.compile(r"[\w>)?`]\s*\.\s*\(")
_NO_FUNCTION = frozenset("Int Long Short Byte Float Double Boolean Char String CharSequence Unit List Set Map IntArray ByteArray".split())
_TYPE_WORD = r"\b(class|interface|object|typealias|enum|record)\s+`?(?:[^\W\d]|\$)"
_TOP_WORD = r"^[^\s/*].*\bfun\s|^fun\s"
# What every class has from Kotlin's Any, and an enum class and a data class besides.
_FROM_KOTLIN = re.compile(r"equals|hashCode|toString|name|ordinal|compareTo|declaringJavaClass|copy|component\d+|entries|values|valueOf")
# An ``invoke`` written for a type, wherever it is declared: with one in sight a value of that type is called like a function.
_EXTENDED_INVOKE = re.compile(r"\bfun\b.*\.\s*`?invoke`?\s*\(")
_TOP_FUNCTION = re.compile(r"^(?:@[\w.]+(?:\([^)]*\))?\s+)*(?:[a-z]+\s+)*fun\s+(<.*>\s*)?(?:([^()=:]*)\.\s*)?`?(\w+)`?\s*\(")
_EXTENDED_VALUE = re.compile(r"\bva[lr]\s+(?:<[^=]*?>\s*)?[^=:]*\.\s*`?(\w+)`?\s*(?::|=|$|by\b|get\b)")


class _Typed:
    """What a step of a receiver chain is known to be: the type declared in the file [path] at the first byte [start] of
    its reading, or the one of the anonymous object there; [named] where the step is the type itself (``Mode`` of
    ``Mode.default()``) and not a value of it. With no [path] a type the project does not declare (a library's), known
    by [name] alone: with its package where the file says it, and "*." before it where a wildcard import may give it."""

    __slots__ = ("name", "named", "path", "start")

    def __init__(self, name, path=None, start=None, named=False):
        self.name, self.path, self.start, self.named = name, path, start, named

    def same(self, other):
        """Whether this and [other] are one type of the project."""
        return self.path is not None and (self.path, self.start) == (other.path, other.start)


def _kept(what):
    """What the chains of this tool call have found out of [what] so far, as a dict: a file changed between two calls is
    read again, and no other rule of the tools sees a file that only a chain asked for."""
    held = getattr(_TREE_CALL, "kept", None)
    if held is None:
        held = _TREE_CALL.kept = {}
    return held.setdefault(what, {})


class _TimeUp(Exception):
    """What a chain asks for takes longer than the tool call has for chains: nothing is said of it, since what was not
    looked at may be what it is (see _on_chain_time)."""


def _in_time():
    """Whether this tool call may still spend time on chains (CHAIN_BUDGET_S)."""
    until = getattr(_TREE_CALL, "chain_until", None)
    return until is None or time.monotonic() < until


def _check_time():
    """Gives up on the chain being told where the tool call's time for them is over."""
    if not _in_time():
        raise _TimeUp


def _declaring():
    """
    ({name: {path, ...}} of the Kotlin and Java files of the project that declare a type called so, {name: {path, ...}} of
    those that declare a function called so at the top of the file, the same of an extension (an ``invoke`` anywhere in
    it), and {name, ...} of the
    values that are written for a type, ``val Other.lid``). One search, made the first time a chain of a tool
    call asks, answers for the rest of the call: the text of the lines says it, and each file has the last word.
    """
    held = _kept("declaring")
    if not held:
        types, functions, extensions, values = {}, {}, {}, set()
        for path, text in _lines_with("|".join((_TYPE_WORD, _TOP_WORD, _EXTENDED_VALUE.pattern, _EXTENDED_INVOKE.pattern))):
            alone = _TOP_FUNCTION.match(text)
            if alone:
                (functions if alone.group(2) is None else extensions).setdefault(alone.group(3), set()).add(path)
            elif _EXTENDED_INVOKE.search(text):
                extensions.setdefault("invoke", set()).add(path)
            values.update(_EXTENDED_VALUE.findall(text))
            for found in _TYPE_LINE.finditer(text):
                types.setdefault(found.group(1), set()).add(path)
        held["all"] = types, functions, extensions, values
    return held["all"]


# Bytes of a line that is read for what it declares. A longer one is a text or was made by a tool, and the patterns take
# time by the square of its length.
LONGEST_DECLARATION = 400


def _lines_with(pattern):
    """(path, line) of each line of a Kotlin or a Java file of the project that has [pattern] in it, none longer than
    LONGEST_DECLARATION, and with no ripgrep of every line of them."""
    root = getattr(_TREE_CALL, "root", None)
    if root is None:
        raise _TimeUp  # no tool that says where to look
    _check_time()
    rg = S._rg()  # skipcq: PYL-W0212 - the server's ripgrep, as grep_names runs it
    if rg:
        cmd = [rg, "--json", "--no-messages", "--max-filesize", "1M", "-g", "*.kt", "-g", "*.kts", "-g", "*.java", "-e", pattern, "--", str(root)]
        try:
            found = S._rg_texts(cmd, root, LONGEST_DECLARATION)  # skipcq: PYL-W0212
        except S.ToolError as exc:  # it took too long
            raise _TimeUp from exc
        if found is not None:
            yield from ((path, text) for path, texts in found for text in texts)
            return
    for path in S.list_files(root):
        _check_time()
        if _language(path) in ("kotlin", "java"):
            for text in S.text_lines(S._read_text(path) or ""):  # skipcq: PYL-W0212
                yield str(path), text


def _taken(name, path):
    """
    Whether [name], one of _KNOWN_LAMBDAS, may be something of the project's own in the file [path] that a function
    written as a value may be given to: the text says where that may be (_TAKEN_IN_KOTLIN), and each file's reading what it is
    there. A local value is not counted: _lambda_claims looks at those in sight.
    """
    names = _kept("taken")
    if "" not in names:
        names[""] = _taken_words()
    if name not in names:
        enums = any(name in _enum_words(at) for at in names[""].get("", ()))
        names[name] = {"*": "anywhere"} if enums else {
            at: _takes_function(at, name) if _language(at) == "kotlin" else "anywhere" for at in sorted(names[""].get(name, ()))
        }
    return any(seen == "anywhere" or at == path and seen for at, seen in names[name].items())


def _taken_words():
    """{one of _KNOWN_LAMBDAS: the files that may declare something so called, "": those that declare an enum}."""
    found = {}
    for patterns, language, globs in ((_TAKEN_IN_KOTLIN, "kotlin", ("*.kt", "*.kts")), ((_TAKEN_IN_JAVA, _HELD_IN_JAVA), "java", ("*.java",))):
        for at, word in (each for pattern in patterns for each in _words_at(pattern, language, *globs)):
            found.setdefault(_GOTTEN.get(word, word), set()).add(at)
    return found


def _enum_words(path):
    """The words among the values of the enums that the Kotlin file [path] declares."""
    words = _kept("enums")
    if path not in words:
        masked = _scan(S._read_text(path) or "", "kotlin")[2]  # skipcq: PYL-W0212
        words[path] = {word for found in re.finditer(r"\benum\s+class\b", masked) for word in _enum_values(masked, found.end())}
    return words[path]


def _enum_values(masked, at):
    """The words among the values of the enum whose name starts at [at] of [masked], a Kotlin file without its comments and
    strings: what stands in its body before the first ``;``, outside of what the values are given and of their bodies."""
    depth, values = 0, None
    for found in re.finditer(r"[(\[{]|[)\]}]|;|[^()\[\]{};]+", masked[at:]):
        sign = found.group(0)
        if sign == "{" and not depth and values is None:
            values = []
        elif sign in "([{":
            depth += 1
        elif not depth and (sign in ";)]}" or values is None and re.search(r"\b(?:class|fun|va[lr]|object|interface)\b", sign)):
            break  # the end of the values, or an enum that has no body
        elif sign in ")]}":
            depth -= 1
        elif not depth and values is not None:
            values += re.findall(r"\w+", sign)
    return values or ()


def _takes_function(path, name):
    """Where something that the file [path] declares as [name] may be given a function with a receiver, "here" for what is
    private, "anywhere", or "" for nowhere: any where the reading does not hold all that the text declares so, any type, a
    function with such a parameter (_plain_parameters) and a value of any type but _NO_FUNCTION."""
    reading = _file_read(path)[1]
    if reading is None or "invoke" in _declaring()[2]:
        return "anywhere"
    text = S._read_text(path) or ""  # skipcq: PYL-W0212
    held = [(start, row) for start, row in reading["def"].items() if row[0] == name]
    if reading["err"] and sum(name in match.groups() for pattern in _TAKEN_IN_KOTLIN for match in re.finditer(pattern, text)) > len(held) + sum(row[0] == name for row in reading["loc"]):
        return "anywhere"
    source, where = text.encode("utf-8"), ""
    for start, row in held:
        function = row[2] in ("function", "method")
        if not (_plain_parameters(source[start : row[3]].decode("utf-8", "replace"), name) if function else row[6] in _no_function()):
            if "private" not in row[9].split(","):
                return "anywhere"
            where = "here"
    return where


def _no_function():
    """The types of _NO_FUNCTION, without those that the project declares one of its own by the name of."""
    return _NO_FUNCTION.difference(_declaring()[0])


def _plain_parameters(text, name):
    """Whether the function [name] declared by [text] has no parameter for a function with a receiver: each type is written
    with the words of _NO_FUNCTION alone, functions of them included."""
    begins = re.search(re.escape(name) + r"`?\s*" + _COMMENTS + r"\(", text)
    if begins is None:
        return False
    depth, end = 1, begins.end()
    for token in re.finditer(r"[()]", text[begins.end() :]):
        depth += 1 if token.group(0) == "(" else -1
        if not depth:
            end += token.start()
            break
    given = re.sub(r"\w+\s*:", "", text[begins.end() : end])
    return not depth and _RECEIVER_TYPE.search(given) is None and _no_function().union(("suspend", "vararg", "noinline", "crossinline")).issuperset(re.findall(r"\w+", given))


def _words_at(pattern, language, *globs):
    """(path, what a group of [pattern] holds, "" where none does) of each place where it matches in a file of the project
    in [language], one that [globs] name."""
    root = getattr(_TREE_CALL, "root", None)
    if root is None:
        raise _TimeUp
    _check_time()
    rg = S._rg()  # skipcq: PYL-W0212
    if rg:
        cmd = [rg, "--json", "-U", "--no-messages", "--max-filesize", "1M", *(part for glob in globs for part in ("-g", glob)), "-e", pattern, "--", str(root)]
        try:
            found = S._rg_texts(cmd, root)  # skipcq: PYL-W0212
        except S.ToolError as exc:  # it took too long
            raise _TimeUp from exc
        if found is not None:
            for path, texts in found:
                for match in filter(None, (re.match(pattern, text) for text in texts)):
                    yield path, "".join(filter(None, match.groups()))
            return
    for path in S.list_files(root):
        _check_time()
        if _language(path) == language:
            for match in re.finditer(pattern, S._read_text(path) or ""):  # skipcq: PYL-W0212
                yield str(path), "".join(filter(None, match.groups()))


def _file_read(path):
    """(the model, the reading) of the file [path] as it is in this tool call; (None, None) for one that cannot be read,
    and (the model, None) for one that no tree reads (a Java file). Raises _TimeUp where time does not allow it."""
    files = _kept("files")
    if path not in files:
        _check_time()
        model = models_for([path]).get(path)
        reading = _reading(path, model, getattr(_TREE_CALL, "chain_until", None))[0] if model is not None else None
        if reading is None:
            _check_time()  # that may be why
        files[path] = model, reading
    return files[path]


def _lambda_claims(path, start, names, name):
    """
    Whether [name] may be a member of the receiver of the function written as a value at the byte [start] of the file
    [path] and given to what is called one of [names] ("." before what follows a dot): of any but one that is given to
    functions known to take one without (_PLAIN_LAMBDAS, _LIBRARY_PLAIN), or with a scope that has no such member
    (_IN_A_SCOPE), where nothing of the project and nothing in sight is called as they are. What a function of the project
    or of another library takes is not asked: a function type with a receiver reaches a lambda in more ways than can be
    followed. With no [name], whether ``this`` may be that receiver.
    """
    written = {each.lstrip(".") for each in names}
    if not written or not all(_is_known(path, start, each) for each in written):
        return True
    return not written.isdisjoint(_IN_A_SCOPE) and (not name or name in _OF_A_SCOPE or _written_for_a_type(path, name))


def _is_known(path, start, name):
    """Whether [name], as the byte [start] of the file [path] calls it, is the one of _KNOWN_LAMBDAS."""
    if name not in _KNOWN_LAMBDAS or _taken(name, path):
        return False
    model, reading = _file_read(path)
    package = _LIBRARY_PLAIN.get(name) or _IN_A_SCOPE.get(name)
    if package and not _imported_from(model, package, name) or not package and _imported_elsewhere(model, name):
        return False
    return not (_renamed(model, name) or _local_here(reading, start, name, False) or _hidden(reading, start, name))


def _imported_from(model, package, name):
    """Whether the imports of the file read as [model] bring in [name] from [package], alone or with all of it."""
    return any(fq == (package if wildcard else f"{package}.{name}") and not alias for fq, alias, wildcard in model.get("imp", []))


def _imported_elsewhere(model, name):
    """Whether the file of [model] imports something called [name] that is not Kotlin's own."""
    return any(not wildcard and fq.rsplit(".", 1)[-1] == name and not fq.startswith("kotlin.") for fq, _, wildcard in model.get("imp", []))


def _renamed(model, name):
    """[the name it has where it is declared, ...] of what the file of [model] imports as [name], under another one."""
    return [fq.rsplit(".", 1)[-1] for fq, alias, _ in model.get("imp", []) if alias == name]


def _written_for_a_type(path, name):
    """Whether what the file [path] calls [name] may be a value that is written for a type, ``val Other.lid``."""
    return not _declaring()[3].isdisjoint([name, *_renamed(_file_read(path)[0], name)])


def _nesting(reading):
    """
    {first byte of a definition, or of an anonymous object: the first byte of the innermost one around it, None at the
    top of the file}, whatever that is: what a function or an anonymous object declares is no member of the class
    around it.
    """
    if "_nesting" not in reading:
        spans = [(start, held[3]) for start, held in reading["def"].items()] + [(start, held[0]) for start, held in reading["anon"].items()]
        nesting, open_ = {}, []
        for start, end in sorted(spans, key=lambda span: (span[0], -span[1])):
            while open_ and open_[-1][1] <= start:
                open_.pop()
            nesting[start] = open_[-1][0] if open_ else None
            open_.append((start, end))
        reading["_nesting"] = nesting
        reading["_inside"] = inside = {}
        for start, held in reading["def"].items():
            inside.setdefault((nesting[start], held[0]), []).append(start)
            if "companion" in held[9].split(","):
                inside.setdefault((nesting[start], None), []).append(start)
    return reading["_nesting"]


def _inside(reading, start, name):
    """[first byte, ...] of the definitions called [name] straight inside the one at [start], or at the top of the file
    for None; of its companion object where [name] is None."""
    _nesting(reading)
    return reading["_inside"].get((start, name), [])


def _scopes(reading, offset):
    """
    [(first byte, kind, given to), ...] of what gives the names at the byte [offset] a meaning besides the locals, the
    innermost first: "lambda", a function written as a value, with what it is given to (see _lambda_claims); "object", an
    anonymous one; "type"; "extension", a function or a property written for a type; "function", any other definition
    around. One that starts at [offset] is not around it: what a class stands on is looked up outside of the class.
    """
    found = [(low, "lambda", names) for low, high, names in reading["lam"] if low < offset < high]
    found += [(low, "object", ()) for low, held in reading["anon"].items() if low < offset < held[0]]
    for low, held in reading["def"].items():
        if low < offset < held[3]:
            found.append((low, "type" if held[2] in _TYPES_READ else "extension" if held[7] else "function", ()))
    return sorted(found, reverse=True)


def _stands_alone(reading, start):
    """Whether the type at [start] is one of another type's that has no instance of that around it: any but an ``inner``
    class. A class that a function declares, and an anonymous object, do have what is around them."""
    held, outer = reading["def"].get(start), reading["def"].get(_nesting(reading).get(start))
    return held is not None and outer is not None and outer[2] in _TYPES_READ and "inner" not in held[9].split(",")


def _claims(path, reading, offset, name):
    """
    What may be meant by [name] alone at the byte [offset] of the file [path] as a member of what is around it, for each
    thing that has it or may have it, the innermost first: the definitions of it as _members gives them, or None where
    that cannot be told: the receiver of a lambda, which the caller gives (_lambda_claims), and one that has been asked what
    it is on the way (``is Loaded``), which makes the names of that type mean its members, and one a value of the name is
    written for (``val Other.lid``). Of the type an extension is
    written for they are the members; of a type or an anonymous object also what stands in it, and that alone where
    there is no instance of it: seen from a class that has none (_stands_alone), or before its body (see "bare" of
    andcode-files-syntax.py, unpacked), where a parameter that is a property has its name as well.
    """
    outside = False
    for start, kind, names in _scopes(reading, offset):
        if kind == "function" or kind == "lambda" and not _lambda_claims(path, start, names, name):
            continue
        typed = _receiver_here(path, reading, start, kind)
        rows = None if typed is None else _claimed_at(typed, reading, start, kind, offset, name, outside)
        if rows == [] and _written_for_a_type(path, name):
            rows = None  # a value written for the type of this one comes before what is further out
        if rows != []:
            yield rows
        outside |= kind == "type" and _stands_alone(reading, start) and _language(path) != "java"


def _claimed_at(typed, reading, start, kind, offset, name, outside):
    """What _claims gives of the type [typed] of ``this`` in the scope of the [kind] at [start], seen from the byte [offset],
    from [outside] of any instance of it or not."""
    bare = _bare_part(reading, start, offset)
    if bare is not None:
        return _before_instance(typed, reading, start, offset, name, bare == start)
    rows = _members(typed, name, "members" if kind == "extension" else "outside" if outside else "all")
    return None if rows == [] and not outside and _checked(reading, start, offset) else rows


def _bare_part(reading, start, offset):
    """Where the part of the type declared at [start] begins that has no instance of it yet and holds [offset], or None."""
    return next((low for low, high, owner in reading["bare"] if owner == start and low <= offset < high), None)


def _before_instance(typed, reading, start, offset, name, header):
    """What _claims gives of the type [typed], declared at the first byte [start], at an [offset] of it where it has no
    instance yet, in its [header] or in what a constructor hands on."""
    if typed.path is None or start not in reading["def"] or _kind_of(typed) == "object":
        found, unknown = _standing_in(typed, name)
        return found or (None if unknown else [])
    given = [row for row in _declared_at(typed, name) if row[1] < offset and _is_bare(reading, row[1], start)]
    return given if given and header else _members(typed, name, "outside")


def _checked(reading, start, offset):
    """Whether ``this`` has been asked what it is before the byte [offset], in the function or the like around it, itself
    in what is declared at [start]."""
    for at in reading["cast"]:
        around = next((low for low, kind, _ in _scopes(reading, at) if kind != "lambda"), None) if start < at < offset else None
        if around is not None and offset < (reading["anon"].get(around) or reading["def"][around][3:])[0]:
            return True
    return False


def _is_bare(reading, offset, start):
    """Whether the byte [offset] stands before the body of the type at [start], as its constructor's parameters do."""
    return any(low == owner == start and low <= offset < high for low, high, owner in reading["bare"])


def _full(reading, start, name):
    """The type [name] as the declaration at [start] writes it, with the names before it; "" where it cannot be told."""
    return reading["full"].get((start, name), name)


def _hidden(reading, offset, name):
    """Whether [name] is a type parameter's, or that of a constructor's parameter that is no property, where the byte
    [offset] stands: the type such a name has is not in the reading."""
    return any(own == name and low <= offset <= high for own, low, high in reading["own"])


def _named_type(written, path, offset):
    """
    The type that [written], at the byte [offset] of the file [path], names, as Kotlin looks it up: its first name as
    _seen_type says, after a package where it has one, and each further one straight in the type before it. A type
    alias is followed to what it names. A library's type (see _Typed) where the project declares none that the file can
    see; None where several could be meant, and where a file that may declare it was not read.
    """
    for _ in range(CHAIN_STEPS):
        parts = written.split(".")
        first = next((at for at, part in enumerate(parts) if part[:1].isupper()), None)
        if first is None:
            return None
        typed = _type_called(".".join(parts[:first + 1])) if first else _seen_type(parts[0], path, offset)
        for part in parts[first + 1:]:
            typed = _nested_type(typed, part)
        if typed is None or typed.path is None:
            return typed
        reading = _file_read(typed.path)[1]
        held = reading["def"][typed.start]
        if held[2] != "typealias":
            return typed
        written, path, offset = _full(reading, typed.start, held[8]), typed.path, typed.start
    return None


def _nested_type(typed, name):
    """The type [name] declared straight in the type [typed]; None where that one is not known or declares none."""
    if typed is None or typed.path is None:
        return _Typed(f"{typed.name}.{name}") if typed is not None else None
    if _language(typed.path) == "java":
        return _nested_in_java(typed, name)
    return _one_type(typed.path, _inside(_file_read(typed.path)[1], typed.start, name))


def _nested_in_java(typed, name):
    """As _nested_type, for a type of Java, which has those of the types it stands on too."""
    for each in _lineage(typed):
        if each is None:
            return None
        rows = [row for row in _own(typed, each, _declared_at(each, name)) if row[2][2] in _TYPES_SEEN]
        if rows:
            return _one_type(each.path, [start for _, start, _ in rows])
    return None


def _one_type(path, starts):
    """The type among the definitions of the file [path] at [starts]; None where there is none, or several."""
    held = _file_read(path)[1]["def"]
    starts = [start for start in starts if held[start][2] in _TYPES_SEEN]
    return _Typed(held[starts[0]][0], path, starts[0]) if len(starts) == 1 else None


def _bound_of(name, path, offset):
    """The type that the type parameter [name] extends at the byte [offset] of the file [path], in Java; None where it says none,
    and for one that is a type parameter as well."""
    reading = _file_read(path)[1]
    bound = next((typed for own, typed, low, high in reading["bound"] if own == name and low <= offset <= high), None)
    return _named_type(bound, path, offset) if bound and not _hidden(reading, offset, bound) else None


def _seen_type(name, path, offset):
    """
    The type that the single name [name] means at the byte [offset] of the file [path] (see _named_type): one declared
    in what is around it, the innermost first, or in a class of the project that this one stands on; else what the
    file's imports and its package say (_type_of_file). A nested type that a library's class hands down to one that
    stands on it is not known.
    """
    reading = _file_read(path)[1]
    if reading is None:
        return None
    if _hidden(reading, offset, name):
        return _bound_of(name, path, offset)
    for start, kind, _ in _scopes(reading, offset):
        lineage = _handing_down(_Typed("", path, start)) if kind in ("type", "object") else [_Typed("", path, start)]
        for each in lineage:
            if each is None:
                return None
            if each.path is None:
                continue
            theirs = _file_read(each.path)[1]
            around = [each.start, *_companions(lineage[0], each)]
            found = [(each.path, at, theirs["def"][at]) for low in around for at in _inside(theirs, low, name)]
            found = [at for _, at, held in _own(lineage[0], each, found) if held[2] in _TYPES_SEEN]
            if found:
                return _one_type(each.path, found)
    return _type_of_file(name, path)


def _type_of_file(name, path):
    """The type called [name] by an import of the file [path], or by its package, for the whole file: what an import
    names goes before the package's, and that before what a package imported whole declares."""
    seen = _kept("types")
    if (name, path) not in seen:
        model = _file_read(path)[0]
        explicit = {fq for fq, alias, wildcard in model.get("imp", []) if not wildcard and (alias or fq.rsplit(".", 1)[-1]) == name}
        if explicit:
            seen[name, path] = _type_called(min(explicit)) if len(explicit) == 1 else None
        else:
            seen[name, path] = _type_by_package(name, model)
    return seen[name, path]


def _type_by_package(name, model):
    """The type called [name] in the file read as [model], which imports none of that name."""
    declared = _types_called(name)
    if declared is None:
        return None
    whole = {fq for fq, _, wildcard in model.get("imp", []) if wildcard}
    found = [each for each, outer, alone in declared if alone and outer == model.get("pkg", "")]
    found = found or [each for each, outer, _ in declared if outer in whole]
    if len(found) > 1:
        return None
    return found[0] if found else _Typed(f"*.{name}" if whole else name)


def _type_called(full):
    """The type of the project that [full], its package and its names, says; a library's where the project has none."""
    outer, _, name = full.rpartition(".")
    declared = _types_called(name)
    found = [each for each, around, _ in declared or () if around == outer]
    if declared is None or len(found) > 1:
        return None
    return found[0] if found else _Typed(full)


def _types_called(name):
    """
    [(the type, the package and the names around it, whether it is a file's own and not another type's), ...] of the
    types of the project called [name], with None for a type of a file that no tree reads (a Java file's, taken as
    top-level); None where a file that may declare one cannot be read. What a function declares is seen in it alone.
    """
    seen = _kept("types called")
    if name not in seen:
        found = []
        for path in sorted(_declaring()[0].get(name, ())):
            model, reading = _file_read(path)
            if model is None:
                found = None
                break
            package = model.get("pkg", "")
            if reading is None:
                found.append((None, package, True))
                continue
            if reading["err"] and _types_misread(path, reading, name):
                found = None
                break
            for start, held in reading["def"].items():
                around = _type_names(reading, start) if held[0] == name and held[2] in _TYPES_SEEN else None
                if around is not None:
                    found.append((_Typed(name, path, start), ".".join(([package] if package else []) + around), not around))
        seen[name] = found
    return seen[name]


def _types_misread(path, reading, name):
    """Whether the text of the Kotlin file [path] declares more types called [name] than the [reading] of it holds: the
    grammar misread one."""
    masked = _scan(S._read_text(path) or "", "kotlin")[2]  # skipcq: PYL-W0212
    return _TYPE_LINE.findall(masked).count(name) > sum(held[0] == name and held[2] in _TYPES_SEEN for held in reading["def"].values())


def _type_names(reading, start):
    """The names of the types around the definition at [start], the outermost first; None where it is declared in a
    function or an anonymous object, out of every other file's sight."""
    names, at = [], _nesting(reading)[start]
    while at is not None:
        held = reading["def"].get(at)
        if held is None or held[2] not in _TYPES_READ:
            return None
        names.insert(0, held[0])
        at = _nesting(reading)[at]
    return names


def _lineage(typed):
    """
    [typed] and the types it stands on, the nearest first, each once, a library's among them (see _Typed); None in the
    place of one that cannot be told: a file no tree reads (a Java file), or several types that could be meant.
    """
    known, key = _kept("lineages"), (typed.path, typed.start)
    if key in known or typed.path is None:
        return known.get(key, [typed])
    known[key] = [None]  # what one that stands on itself gets, while it is looked up
    found, todo = [], [typed]
    while todo:
        current = todo.pop(0)
        if current is not None and any(each is not None and (each.path, each.start, each.name) == (current.path, current.start, current.name)
                                       for each in found):
            continue
        found.append(current)
        if current is not None and current.path is not None:
            todo += _stood_on(current)
    known[key] = found
    return found


def _handing_down(typed):
    """[typed] and those of its lineage (see _lineage) whose companion objects and nested types it has as its own: the
    classes. An interface keeps them to itself, but for a class of Java."""
    lineage = _lineage(typed)
    if typed.path is not None and _language(typed.path) == "java":
        return lineage
    return lineage[:1] + [each for each in lineage[1:] if each is None or each.path is None or _kind_of(each) != "interface"]


def _kind_of(typed):
    """What the type [typed] of the project is, as the reading of its file says it; "" for an anonymous object."""
    return _file_read(typed.path)[1]["def"].get(typed.start, ("",) * 3)[2]


def _stood_on(typed):
    """The types that [typed], one of the project, says it stands on (see _lineage)."""
    reading = _file_read(typed.path)[1]
    if reading is None:
        return [None]
    if typed.start in reading["anon"]:
        written, given = reading["anon"][typed.start][1], []
    else:
        held = reading["def"][typed.start]
        # An enum class has names of its own from Kotlin (name, ordinal), and so does a data class (copy).
        written, given = held[8], [_Typed("Any")] if {"enum", "data"} & set(held[9].split(",")) else []
    return [_named_type(_full(reading, typed.start, name), typed.path, typed.start) for name in written.split(",") if name] + given


def _stands_on(typed, other):
    """Whether [typed] is, or stands on, the type [other] of the project; None where one it stands on cannot be told."""
    lineage = _lineage(typed)
    if any(each is not None and each.same(other) for each in lineage):
        return True
    return None if None in lineage else False


def _related(typed, other):
    """
    Whether a value of the type [typed] may be one of [other], both of the project, where one stands on the other; False
    where no value is both: neither is an interface, or one is and nothing can stand on the other. None where that
    cannot be told (a value may have been checked to be of another interface, too).
    """
    related = [_stands_on(typed, other), _stands_on(other, typed)]
    if True in related or None in related:
        return True if True in related else None
    interface = "interface" in (_kind_of(typed), _kind_of(other))
    return None if interface and not _is_final(typed) and not _is_final(other) else False


def _is_final(typed):
    """Whether nothing can stand on the type [typed] of the project."""
    held = _file_read(typed.path)[1]["def"].get(typed.start)
    return held is None or held[2] != "interface" and not {"open", "abstract", "sealed"} & set(held[9].split(","))


def _members(typed, name, what="members"):
    """
    [(path, first byte, what the reading says of it), ...] of the members called [name] of the nearest type of
    [typed]'s lineage that declares one, with those of functions further up that it does not override (_not_overridden);
    or, for "all" of it, else of what stands in it or in a class it stands on: the companion object's members and the
    nested types (see _claims). What is private in one that [typed] stands on is not its own. [] where none does, and
    None where that cannot be told: one that no tree reads comes before, or none does and a library's class, whose
    members are not known, is among them.
    """
    found, unknown = [], False
    if what != "outside" or _kind_of(typed) == "object":
        found, unknown = _inherited(typed, name)
        if found or unknown is None:
            return found or None
    if what != "members":
        found, more = _standing_in(typed, name)
        unknown = unknown or more
    return found or (None if unknown else [])


def _inherited(typed, name):
    """(the members of _members, whether a library's class may have one besides; None in place of that where one that no
    tree reads comes before the rest)."""
    found, unknown = [], False
    for each in _lineage(typed):
        if each is None:
            return found, None
        rows = [row for row in _own(typed, each, _declared_at(each, name)) if row[2][2] not in _TYPES_SEEN]
        if not rows and _misread(each.path, each.start):
            return found, None
        found += _not_overridden(rows, found) if found else rows
        if found and found[0][2][2] not in ("function", "method"):
            break
        unknown = unknown or _may_have(each, name)
    return found, unknown


def _standing_in(typed, name):
    """(what stands in the nearest class of [typed]'s that has the [name], for _members, whether another may have it)."""
    unknown = False
    for each in _handing_down(typed):
        if each is None:
            return [], True
        rows = [row for row in _own(typed, each, _declared_at(each, name)) if row[2][2] in _TYPES_SEEN]
        if not rows and _misread(each.path, each.start):
            return [], True
        for companion in _companions(typed, each):
            theirs = _members(_Typed("", each.path, companion), name)
            unknown = unknown or theirs is None
            rows += _own(typed, each, theirs or [])
        if rows:
            return rows, unknown
        unknown = unknown or _may_have(each, name)
    return [], unknown


def _may_have(each, name):
    """Whether the type [each] is a library's that may have a member called [name]: any but what each class has of itself."""
    return each.path is None and (each.name != "Any" or bool(_FROM_KOTLIN.fullmatch(name)))


def _own(typed, each, rows):
    """Those of the definitions [rows], from the type [each], that [typed] has of it: what is private in another type that
    it stands on is not; in Java neither is what says nothing of that in a class of another package, nor a static method of
    an interface."""
    if each.same(typed):
        return rows
    kept = [row for row in rows if "private" not in row[2][9].split(",")]
    return kept if not kept or _language(each.path) != "java" else [row for row in kept if _java_hands_down(typed, each, row)]


def _java_hands_down(typed, each, row):
    """Whether the type [typed] has the member [row], no private one, of the type [each] of Java that it stands on."""
    modifiers = set(row[2][9].split(","))
    if _kind_of(each) == "interface":
        return row[2][2] != "method" or "static" not in modifiers
    return bool({"public", "protected"} & modifiers) or _within_a_package(typed, each)


def _within_a_package(typed, each):
    """Whether the type [typed] stands on [each] with none of another package in between: what is a package's own is not handed
    down through one."""
    package, seen, todo = _package_of(each.path), [], [typed]
    while todo:
        current = todo.pop()
        if current is None or current.path is None or _package_of(current.path) != package or any(current.same(one) for one in seen):
            continue
        if current.same(each):
            return True
        seen.append(current)
        todo += _stood_on(current)
    return False


def _companions(typed, each):
    """[first byte, ...] of the companion object of the type [each], where [typed] has what it declares as its own."""
    if each.path is None:
        return []
    reading = _file_read(each.path)[1]
    return [start for _, start, _ in _own(typed, each, [(each.path, at, reading["def"][at]) for at in _inside(reading, each.start, None)])]


def _not_overridden(rows, nearer):
    """Those of the functions [rows], of one type, that none of the [nearer] ones overrides, by the types of what they take;
    or by how many where that is no question: what is a type parameter further up may have a type nearer. In Java what takes
    the same types overrides, or hides a static one, without saying so."""
    said, here = [_takes(row) for row in nearer if "override" in row[2][9].split(",")], [len(_takes(row)) for row in rows]
    counts = {len(each) for each in said if here.count(len(each)) == 1}
    over = said + [_takes(row) for row in nearer if str(row[0]).endswith(".java")]
    return [row for row in rows if row[2][2] in ("function", "method") and _takes(row) not in over and len(_takes(row)) not in counts]


def _takes(row):
    """The types of what the function of [row], one of those of _members, takes."""
    return [part.partition(":")[2] for part in row[2][4].split(",") if part]


def _misread(path, start):
    """Whether the grammar misread part of what is declared at the first byte [start] of the file [path], where one that
    is asked for may be declared: a companion object on one line is such a part."""
    if path is None:
        return False
    reading = _file_read(path)[1]
    end = reading["anon"][start][0] if start in reading["anon"] else reading["def"][start][3]
    return any(low <= end and high >= start for low, high in reading["err"])


def _declared_at(typed, name):
    """The definitions called [name] straight in the type [typed], as _members gives them; [] for a library's type."""
    if typed.path is None:
        return []
    reading = _file_read(typed.path)[1]
    return [(typed.path, start, reading["def"][start]) for start in _inside(reading, typed.start, name)]


def _reached(typed, name):
    """What [name] after a dot is, as _members gives it, where [typed] stands before the dot: for a type itself one that
    it declares, or a member of its companion object (of the object, where it is one)."""
    if not typed.named:
        return _members(typed, name)
    reading = _file_read(typed.path)[1]
    rows = [(typed.path, start, reading["def"][start]) for start in _inside(reading, typed.start, name) if reading["def"][start][2] in _TYPES_READ]
    value = _value_of(typed)
    return rows or (_members(value, name) if value is not None else None)


def _value_of(typed):
    """What a type itself stands for where a member of it is used (``Mode.default()``): its companion object, or the
    object it is; None where it has none. A value is what it is."""
    if not typed.named:
        return typed
    if _language(typed.path) == "java":
        return _Typed(typed.name, typed.path, typed.start)  # its static members are its own
    reading = _file_read(typed.path)[1]
    if reading["def"][typed.start][2] == "object":
        return _Typed(typed.name, typed.path, typed.start)
    companions = _inside(reading, typed.start, None)
    return _Typed("", typed.path, companions[0]) if companions else None


def _given_type(rows, called):
    """
    The type that the declarations [rows], as _members gives them, have where the chain goes on: what a function
    returns where it is [called], what a property holds, the type itself where a type is named or made. None where they
    do not all say one type, or say none (an inferred type, a value that is called).
    """
    types = {}
    for path, start, held in rows:
        if held[2] in _TYPES_READ:
            typed = _made(_Typed(held[0], path, start, named=True), called)
        elif called != (held[2] in ("function", "method")):
            return None
        else:
            written = held[5] if called else held[6]
            typed = _named_type(_full(_file_read(path)[1], start, written), path, start) if written else None
        if typed is None:
            return None
        types[typed.name if typed.path is None else (typed.path, typed.start)] = typed
    return next(iter(types.values()), None) if len(types) == 1 else None


def _made(typed, called):
    """What the type itself [typed] gives where the chain goes on: a value of it where it is [called], for a class that
    can be made so; a function may have the name of an interface or of an abstract class. None where it cannot."""
    if not called:
        return typed
    held = _file_read(typed.path)[1]["def"][typed.start]
    return _Typed(typed.name, typed.path, typed.start) if held[2] == "class" and not {"abstract", "sealed"} & set(held[9].split(",")) else None


def _receiver_here(path, reading, start, kind):
    """The type of ``this`` in the scope at [start] of the file [path], one of _scopes that has one; None where it
    cannot be told, as of a lambda, whose receiver the caller gives."""
    if kind == "lambda":
        return None
    if kind == "extension":
        return _named_type(_full(reading, start, reading["def"][start][7]), path, start)
    return _Typed("", path, start)


def _first_step(site, name, called):
    """
    The type of the first name of a receiver chain, read alone or [called]: a value or a function in scope; a member of
    what ``this`` may be there, the innermost first; what its own file declares at the top; a type, or a fresh one of it
    where it is called. None where no declaration tells, and where a member that is not known may have the name. A call
    goes to the first of them that takes what it is given, which is not looked at: they all have to return one type then.
    """
    path, reading, offset = site["path"], site["reading"], site["use"][1]
    local = _local_here(reading, offset, name, called)
    if local is not None:
        written = reading["full"].get(("loc", local[2], name), local[1])
        return _named_type(written, path, offset) if written and not called else None
    if _hidden(reading, offset, name):
        return None
    inner = _declared_inside(path, reading, offset, name)
    met = inner or (None if _unread_around(path, reading, offset) else _claimed_by(path, reading, offset, name, called))
    if inner or met is None or met and not called:
        return _given_type(met, called) if met else None
    if called and _called_elsewhere(name, path):
        return None
    return _at_the_top(name, path, offset, called, met + _at_top(site, name))


def _unread_around(path, reading, offset):
    """Whether a function around the byte [offset] of the file [path] has a part that the grammar misread."""
    return any(kind in ("extension", "function") and _misread(path, start) for start, kind, _ in _scopes(reading, offset))


def _at_the_top(name, path, offset, called, met):
    """What _first_step gives of the functions and values [met] called [name], or of the type called so."""
    if called and met and name in _declaring()[0]:
        return _made_or_given(name, path, offset, met)
    return _given_type(met, called) if met or not name[:1].isupper() else _type_itself(name, path, offset, called)


def _made_or_given(name, path, offset, met):
    """What a call of [name] gives where a type of the project and the functions [met] are called so: which of them takes
    what it is given is not looked at, so None where the type can be made so and the functions give another one."""
    typed, given = _named_type(name, path, offset), _given_type(met, True)
    if typed is None:
        return None
    made = _made(typed, True) if typed.path is not None else None
    return given if made is None or given is not None and given.same(made) else None


def _called_elsewhere(name, path):
    """Whether a function at the top of another file than [path] is called [name], or an extension anywhere."""
    functions, extensions = _declaring()[1:3]
    return bool(_renamed(_file_read(path)[0], name)) or name in extensions or bool(functions.get(name, set()) - {path})


def _type_itself(name, path, offset, called):
    """The type of the project called [name] at the byte [offset] of the file [path], or a fresh one of it where it is
    [called]; None where it is not one."""
    typed = _named_type(name, path, offset)
    if typed is None or typed.path is None:
        return None
    return _made(_Typed(typed.name, typed.path, typed.start, named=True), called)


def _local_here(reading, offset, name, called):
    """The parameter or value called [name] in scope at the byte [offset], a row of "loc", or None: the innermost, and only
    one that a call calls where the name is [called]."""
    held = [row for row in reading["loc"] if row[0] == name and row[2] <= offset <= row[3] and (row[4] == "f" or not called)]
    return max(held, key=lambda row: row[2], default=None)


def _declared_inside(path, reading, offset, name):
    """What the innermost function around the byte [offset] that declares a [name] in itself declares so, as _members gives it."""
    for start, kind, _ in _scopes(reading, offset):
        inner = _inside(reading, start, name) if kind in ("extension", "function") else []
        if inner:
            return [(path, at, reading["def"][at]) for at in inner]
    return []


def _claimed_by(path, reading, offset, name, called):
    """What _claims gives of a [name] that is read, the first of it, or [called], all of it; None where a member that is
    not known may be meant, but for a name that starts with a capital: a type's, more likely than a member's."""
    met = []
    for rows in _claims(path, reading, offset, name):
        if rows is None and not met and not name[:1].isupper():
            return None
        met += rows or []
        if met and not called:
            break
    return met


def _at_top(site, name):
    """The functions and values called [name] at the top of the file of [site], extensions aside; [] where it imports one."""
    if any(not wildcard and (alias or fq.rsplit(".", 1)[-1]) == name for fq, alias, wildcard in site["model"].get("imp", [])):
        return []
    held = site["reading"]["def"]
    return [(site["path"], at, held[at]) for at in _inside(site["reading"], None, name) if held[at][2] in ("function", "variable") and not held[at][7]]


def _this_type(site):
    """What ``this`` is where the use [site] stands (see _receiver_here); for ``this@Outer``, of the type or the
    extension the label names, None for any other label (a lambda's)."""
    path, reading, steps = site["path"], site["reading"], site["use"][3]
    label = steps[0][1]
    for start, kind, names in _scopes(reading, site["use"][1]):
        named = reading["def"][start][0] if start in reading["def"] else None
        if kind != "function" and label in ("", named) and (kind != "lambda" or _lambda_claims(path, start, names, None)):
            return _receiver_here(path, reading, start, kind)
    return None


def _chain_type(site):
    """
    The type of what stands before the dot of the use [site], a chain of several steps (``state.status`` of
    ``state.status.isBusy()``, ``builder.setX()`` of ``builder.setX().setY()``), each step by what its own declaration
    says; None where one of them does not, and for a chain of more than CHAIN_STEPS. Worked out once a use.
    """
    if "chain" not in site:
        steps, typed, at = site["use"][3], None, 0
        if len(steps) <= CHAIN_STEPS and steps[0][0] in ("name", "this"):
            called = len(steps) > 1 and steps[1][0] == "call"
            typed = _this_type(site) if steps[0][0] == "this" else _first_step(site, steps[0][1], called)
            at = 1 + called
        while typed is not None and at < len(steps):
            kind, name = steps[at]
            called = at + 1 < len(steps) and steps[at + 1][0] == "call"
            rows = _reached(typed, name) if kind == "member" and typed.path is not None else None
            if called and name in _declaring()[2]:
                rows = None  # an extension of the name may be the one that takes what it is given
            typed = _given_type(rows, called) if rows else None
            at += 1 + called
        site["chain"] = typed
    return site["chain"]


def _on_chain_time(weigh, *asked):
    """What [weigh] says of [asked], within CHAIN_BUDGET_S a tool call over all of them, with the time it took given back
    to the call's other budgets; None, so that the line patterns decide, once that is spent, before or on the way."""
    began, spent = time.monotonic(), getattr(_TREE_CALL, "chains", 0.0)
    if spent >= CHAIN_BUDGET_S:
        return None
    _TREE_CALL.chain_until = began + CHAIN_BUDGET_S - spent
    try:
        return weigh(*asked)
    except _TimeUp:
        spent = CHAIN_BUDGET_S  # what is half looked up is not asked for again
        return None
    finally:
        took = time.monotonic() - began
        _TREE_CALL.chains = spent + took
        for budget in ("until", "candidates"):
            if getattr(_TREE_CALL, budget, False):
                setattr(_TREE_CALL, budget, getattr(_TREE_CALL, budget) + took)


def _chain_level(site, candidate, unique, peers):
    """
    The confidence that a use whose receiver is a chain of several steps reaches [candidate], where each step's
    declaration gives the next one's type (_chain_type): 3 for a member that the receiver's type declares, or has from
    the nearest type it stands on that does; 2 for one of another type that it stands on, or that stands on it (an
    override, so where the receiver's type has such a member: else only a cast could reach it), and where one further up
    may be meant as well (another overload); 0 for one of a type that is not the receiver's, and for a top-level function
    that is no extension (a receiver calls none); an extension as _extension_of says. None, so that the line patterns
    decide, where a step does not say its type, and where it is a library's.
    """
    mine = _read_of(candidate)[1] if not candidate.is_class else []
    typed = _chain_type(site) if mine else None
    typed = _value_of(typed) if typed is not None and typed.path is not None else typed
    if typed is None:
        return None
    if any(held[7] for _, held in mine):
        return _extension_of(typed, site, candidate, mine, () if unique else peers)
    reading = _file_read(candidate.path)[1]
    if typed.path is None or reading is None or mine[0][0] not in reading["def"]:
        return None
    if not candidate.scope:
        return 0
    owner = _nesting(reading)[mine[0][0]]
    if owner not in reading["anon"] and reading["def"].get(owner, ("",) * 3)[2] not in _TYPES_READ:
        return None  # a function's own
    return _owned_level(typed, _Typed("", candidate.path, owner), site["use"][0])


def _owned_level(typed, owner, name):
    """How surely a member called [name] of a value of the type [typed] is the one that [owner] declares; see _chain_level."""
    rows = _members(typed, name)
    owners = [owner.same(_Typed("", path, _nesting(_file_read(path)[1])[start])) for path, start, _ in rows or ()]
    if any(owners):
        return 3 if all(owners) else 2
    related = _related(typed, owner)
    if related:
        return 2 if rows != [] else None
    return 0 if related is False or rows else None


def _extension_of(typed, site, candidate, mine, peers):
    """
    The confidence that a use of a member on a receiver of the type [typed] reaches the extension [candidate], whose
    definitions in its file's reading are [mine]: 0 where the file of [site] cannot see it; else by the type it is
    written for (_written_for), at most 2 where another of the definitions of its name, the [peers] if it has any, may be
    meant as well. None where the receiver's type has a member of that name, or may have one, which goes before every
    extension that a call could mean as well, and for an extension declared in a class, which is seen where that is.
    """
    if not _sees_extension(site, candidate, mine):
        return 0
    if candidate.scope or (typed.path is not None and _members(typed, candidate.name) != []):
        return None
    written = _types_written_for(candidate, mine)
    levels = [_written_for(typed, each, not peers) for each in written or [None]]
    if None in levels:
        return None
    return min(max(levels), 2) if max(levels) > 2 and _rivalled(site, candidate, written, peers) else max(levels)


def _sees_extension(site, candidate, mine):
    """Whether the file of [site] sees the extension [candidate], by its package or by an import where it is another
    file's; True for one declared in a class."""
    if candidate.path == site["path"] or candidate.scope:
        return True
    if all("private" in held[9].split(",") for _, held in mine):
        return False
    return _jvm_visibility(site["model"], _package_of(candidate.path), candidate.name) in ("explicit", "package", "wildcard")


def _types_written_for(candidate, mine):
    """The type of each of the definitions [mine] of the extension [candidate], None for one that cannot be told or that
    is no extension; None where no tree reads its file any more."""
    reading = _file_read(candidate.path)[1]
    if reading is None or any(start not in reading["def"] for start, _ in mine):
        return None
    return [_named_type(_full(reading, start, held[7]), candidate.path, start) if held[7] else None for start, held in mine]


def _rivalled(site, candidate, written, peers):
    """
    Whether a use at [site] that is one of the extension [candidate], for the types [written], may be one of another of
    the definitions [peers] of its name as surely: one that the file sees, for a type that is the same but for what the
    readings leave out (``List<Pen>`` and ``List<Brush>``), or for one that stands on it, where the function has asked
    before whether some value is of a type.
    """
    offset, reading = site["use"][1], site["reading"]
    around = max((low for low, kind, _ in _scopes(reading, offset) if kind in ("function", "extension")), default=offset)
    asked = any(around < at < offset for at in reading["is"])
    if all(each.path is not None and not (asked and not _is_final(each)) and not _takes_types(each) for each in written):
        return False
    for peer in peers:
        theirs = _extended_by(site, peer) if _apart(peer, candidate) else []
        if theirs is None or any(_as_surely(one, other, asked) for one in written for other in theirs):
            return True
    return False


def _extended_by(site, peer):
    """The types the definition [peer] is an extension of, as _types_written_for gives them, where the file of [site] sees
    it; [] where it is none, or not seen."""
    mine = _read_of(peer)[1] if not peer.is_class and not peer.scope else []
    return _types_written_for(peer, mine) if any(held[7] for _, held in mine) and _sees_extension(site, peer, mine) else []


def _as_surely(one, other, asked):
    """Whether what an extension for the type [one] is called on may as surely be of the type [other] (see _rivalled), where
    a value has been [asked] whether it is of some type."""
    if other is None or one.path is None or other.path is None:
        return other is None or one.path is other.path and bool(_alike(one.name, other.name))
    return one.same(other) or asked and bool(_stands_on(other, one))


def _takes_types(typed):
    """Whether the type [typed] of the project has type parameters, or may: its declaration has names of its own."""
    return any(low == typed.start for _, low, _ in _file_read(typed.path)[1]["own"])


def _package_of(path):
    """The package of the file [path], kept for the tool call: a use is weighed against every definition of its name."""
    known = _kept("packages")
    if path not in known:
        known[path] = (_target_models().get(path) or models_for([path]).get(path, {})).get("pkg", "")
    return known[path]


def _written_for(typed, written, alone):
    """
    How surely an extension [written] for one type is one of a value of the type [typed]: 3 where they are one type, or
    where [typed] stands on that and the name has no other definition ([alone]), 2 where it has; 0 where no value is of
    both (see _related); None where the two cannot be told apart.
    """
    if written is None:
        return None
    if written.name == "Any" and written.path is None or typed.path is not None and _stands_on(typed, written):
        return 3 if alone or typed.same(written) else 2
    if written.path is not None:
        return 0 if typed.path is not None and _related(typed, written) is False else None
    likeness = max((_alike(each.name, written.name) for each in _libraries_of(typed)), default=0)
    return min(3 if alone or typed.path is None else 2, likeness) or None


def _libraries_of(typed):
    """The types that the project does not declare in [typed]'s lineage."""
    return [each for each in _lineage(typed) if each is not None and each.path is None]


def _alike(one, other):
    """How surely two types of a library, known by name (see _Typed), are one: 3 where the files say the same of them, 2
    where one says no more than the name, 0 for two names or two packages."""
    if one == other:
        return 2 if one.startswith("*.") else 3
    short, long = sorted((one.replace("*.", ""), other.replace("*.", "")), key=len)
    before = long[:-len(short)]
    return 2 if long.endswith(short) and (not before or before.endswith(".") and not any(part[:1].isupper() for part in before.split("."))) else 0


def _unclaimed(site, name):
    """True where no member of what ``this`` may be at the use [site] can have the name [name], so that a use by that
    name alone reaches past them all; None where one has it, or may."""
    return next((None for _ in _claims(site["path"], site["reading"], site["use"][1], name)), True)


# Each depth's calls from the tree or from the patterns, each candidate weighed both ways; the complexity predates the syntax trees. skipcq: PY-R1000
def tool_callees(args):
    root = _project_root(args)
    max_depth = S._int(args, "depth", 1, high=3)
    min_level = _level_arg(args, "min_confidence", "likely")
    max_chars = S._int(args, "max_chars", DEFAULT_GRAPH_CHARS, low=200, high=100000)
    starts, _ = resolve_targets(root, args.get("symbol"), args.get("file"), args.get("line"))
    sections = []
    external = set()
    seen = {starts[0].path + ":" + starts[0].label}
    frontier = starts
    for depth in range(1, max_depth + 1):
        rows, next_frontier = [], []
        sites = []
        for node in frontier:
            model = models_for([node.path]).get(node.path)
            text = S._read_text(node.path)
            if model is None or text is None:
                continue
            _target_models()[node.path] = model
            # The definition asked about is read by tree whatever the call has spent on finding it: on a cold cache,
            # finding its name among many files spends the tree budget before this point.
            reading, source = _reading(node.path, model, None)
            if reading is not None:
                model = _agreed_model(node.path, model)
            read = _tree_sites(node, model, reading, source) if reading is not None else None
            if read is not None:
                sites += [(node, site, name) for site, name in read]
                continue
            _, _, masked = _scan(text, model["lang"])
            lines = S.text_lines(masked)
            raw = S.text_lines(text)
            nested = [s for s in model["syms"] if s["s"] > min(node.lines) and s["e"] <= node.end and not (s["s"] in node.lines)]
            for number in range(min(node.lines), min(node.end, len(lines)) + 1):
                if any(s["s"] <= number <= s["e"] for s in nested):
                    continue
                line = lines[number - 1]
                patterns = [_CALL_SITE] + ([_LAMBDA_SITE] if model["lang"] in TRAILING_LAMBDA else [])
                for pattern in patterns:
                    for match in pattern.finditer(line):
                        name = match.group(match.lastindex)
                        if name in KEYWORDS or (number in node.lines and name == node.name):
                            continue
                        site = classify(model, node.path, number, raw[number - 1], name, match.start(match.lastindex))
                        if site is None:
                            continue
                        sites.append((node, site, name))
        names = sorted({name for _, _, name in sites})
        hits = grep_names(root, names)
        defs = definitions_in(hits, names)
        best = {}
        for node, site, name in sites:
            model = models_for([node.path])[node.path]
            candidates = []
            for path, symbol in defs.get(name, []):
                lang = models_for([path]).get(path, {}).get("lang")
                if lang:
                    candidates.append(Node(path, symbol, lang))
            for candidate in candidates:
                _target_models().setdefault(candidate.path, models_for([candidate.path]).get(candidate.path, {}))
            unique = len([c for c in candidates if _family(c.lang) == _family(model["lang"])]) <= 1
            evidence = _receiver_evidence(site, candidates) if "use" in site else None
            matched = False
            for candidate in candidates:
                level = _tree_level(site, candidate, unique, evidence, candidates) if evidence is not None else None
                if level is None:
                    level = assess(site, candidate, model, node, root, unique)
                if not level:
                    continue
                matched = True
                # `this._store.dispose()` inside dispose is the field's dispose, not a call back into itself: a
                # call on a field is only taken for recursion when its declared type says so.
                if _is_itself(candidate, node) and site["receiver"] not in (None, "this", "self") and level < 3:
                    continue
                key = (candidate.path, candidate.label)
                if level >= min_level and level > best.get(key, (0,))[0]:
                    best[key] = (level, candidate, site, node)
            if not matched:
                external.add(f"{site['receiver']}.{name}" if site["receiver"] and site["receiver"] not in ("this", "self", "<expr>") else name)
        # Surest first, so the exact calls are on top when min_confidence: possible adds a long tail of name matches.
        for key, (level, candidate, site, node) in sorted(best.items(), key=lambda item: (-item[1][0], item[1][2]["line"], item[0])):
            label = f"{S._show(candidate.path)}:{candidate.line} {candidate.kind} {candidate.label}"
            via = f"{node.label} → " if depth > 1 else ""
            rows.append(f"  {LEVEL_NAMES[level]:<8} line {site['line']}: {via}{label}")
            marker = candidate.path + ":" + candidate.label
            if marker not in seen and level >= 2 and not candidate.is_class:
                seen.add(marker)
                next_frontier.append(candidate)
        title = "Calls (resolved in this project):" if depth == 1 else f"Depth {depth}, what those call:"
        sections.append((title, rows))
        frontier = next_frontier[:MAX_EXPAND_PER_LEVEL]
        if not frontier:
            break
    footer = []
    if external:
        footer.append("Also calls (no definition found in this project): " + ", ".join(sorted(external)[:40]))
    header = [f"What {_describe(starts[0])} calls:"]
    if not any(rows for _, rows in sections) and not external:
        header.append("It calls nothing found by name.")
    return _fit(sections, max_chars, header, footer)


_HUNK = re.compile(r"^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@")


def _diff_name(text, top):
    """The path that [text], what follows "--- " or "+++ " in a diff of the project at [top], names; None for /dev/null.
    A name with a quote, a backslash or a tab in it comes in quotes, and one with a space has a tab after it."""
    name = ast.literal_eval(text) if text.startswith('"') else text.removesuffix("\t")
    return None if name == "/dev/null" else str(Path(top, name[2:]))


def _hunk_ranges(match):
    """(old range or None, new range) of a hunk, from its [match] of _HUNK: the lines around it where it only takes out."""
    old_start, old_len, new_start, new_len = (int(part) if part else 1 for part in match.group(1, 2, 3, 4))
    old_range = (old_start, old_start + old_len - 1) if old_len else None
    return old_range, (new_start, new_start + new_len - 1) if new_len else (new_start, new_start + 1)


# Each kind of line of a diff; the complexity predates names with spaces and other letters. skipcq: PY-R1000
def _diff_files(root, base):
    """[(new path or None, old path or None, new ranges, old ranges)] from git diff -U0 against [base]."""
    # Names as they are, below a/ and b/, whatever the settings say of either.
    named = ["-c", "core.quotePath=false", "-c", "diff.relative=false", "diff", "--src-prefix=a/", "--dst-prefix=b/"]
    result = S._run(["git", "-C", str(root), *named, "-U0", "--no-color", "--no-ext-diff", "-M", base, "--", "."])  # skipcq: PYL-W0212
    if result is None:
        raise S.ToolError("git is not installed")
    code, out, err = result
    if code != 0:
        raise S.ToolError(err.strip() or f"git diff exited with {code}")
    top = S._git_root(root)
    files = []
    current = None
    for line in out.split("\n"):
        if line.startswith("diff --git "):
            current = {"new": None, "old": None, "new_ranges": [], "old_ranges": [], "hunks": []}
            files.append(current)
        elif current is None:
            continue
        # After the first hunk these are lines that were taken out or put in: "-- a comment", "++ i".
        elif line.startswith("--- ") and not current["hunks"]:
            current["old"] = _diff_name(line[4:], top)
        elif line.startswith("+++ ") and not current["hunks"]:
            current["new"] = _diff_name(line[4:], top)
        else:
            match = _HUNK.match(line)
            if match:
                old_range, new_range = _hunk_ranges(match)
                if old_range:
                    current["old_ranges"].append(old_range)
                current["new_ranges"].append(new_range)
                current["hunks"].append((old_range, new_range))
    untracked = S._run(["git", "-C", str(root), "ls-files", "-z", "--others", "--exclude-standard", "--", "."])  # skipcq: PYL-W0212
    if untracked and untracked[0] == 0:
        for name in filter(None, untracked[1].split("\0")):
            path = str(Path(root, name))
            files.append({"new": path, "old": None, "new_ranges": [(1, 10**9)], "old_ranges": [], "hunks": [], "untracked": True})
    return [f for f in files if _language(f["new"] or f["old"] or "")]


class _OldFiles:
    """
    The files of [root]'s repository as they were at [base], through one `git cat-file --batch` that is asked for one
    file at a time: under PRoot starting a process takes many times as long as reading a file, and a change of a
    hundred files started two hundred.
    """

    def __init__(self, root, base):
        self.top = S._git_root(root)  # skipcq: PYL-W0212
        self.base = base
        self.proc = None

    def __enter__(self):
        return self

    def __exit__(self, *_):
        if self.proc is not None:
            self.proc.kill()
            self.proc.communicate()

    def text(self, path):
        """[path]'s text at [base], or None when it was not there."""
        name = f"{self.base}:{S._rel(path, self.top)}"  # skipcq: PYL-W0212
        if "\n" in name:
            return None  # git takes a line for a name
        try:
            if self.proc is None:
                command = ["git", *S.GIT_SAFE, "-C", str(self.top), "cat-file", "--batch"]
                self.proc = subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
            # A git that hangs, fetching from a remote that does not answer, must not hold the call for good.
            timer = threading.Timer(S.COMMAND_TIMEOUT_S, self.proc.kill)
            timer.start()
            try:
                kind, data = self._ask(name)
            finally:
                timer.cancel()
        except OSError as exc:
            raise S.ToolError(f"git could not read {S._show(path)} at {self.base}: {exc}") from exc  # skipcq: PYL-W0212
        return data.decode("utf-8", "replace").replace("\r\n", "\n").replace("\r", "\n") if kind == b"blob" else None

    def _ask(self, name):
        """(type, content) of the object called [name], (None, b"") when there is none."""
        self.proc.stdin.write(os.fsencode(name) + b"\n")
        self.proc.stdin.flush()
        answer = self.proc.stdout.readline()
        # "<object id> <type> <size>", or "<name> missing", and the name may hold spaces.
        fields = answer.split()
        if len(fields) == 3 and fields[2].isdigit():
            size = int(fields[2])
            data = self.proc.stdout.read(size + 1)  # a newline follows the content
            if len(data) == size + 1:
                return fields[1], data[:size]
        elif answer:
            return None, b""
        raise OSError("git cat-file ended early")


def _old_source(old, old_path, new_path=None):
    """(text, model) of [old_path] as it was, read through [old] (_OldFiles), or (None, None). Read as the file's new
    version [new_path] was read in this call: by tree, or by line pattern where the call's tree budget had run out
    for it. A deleted file, which has no new version, is read by tree while the call's budget lasts."""
    text = old.text(old_path)
    if text is None:
        return None, None
    # A deadline long past asks for the line patterns (see S.file_symbols).
    if new_path is None:
        until = _tree_until()
    else:
        until = 0 if _answered_by_pattern(new_path) else None
    symbols, _ = S.file_symbols(text, _language(old_path), None, until)
    if symbols is None:
        return None, None
    return text, _build_model(text, _language(old_path), symbols)


# A change that touches only a definition's docstring, comments or blank lines can't change what its
# callers see, so its callers are not traced.


@functools.lru_cache(maxsize=4)
def _python_defs_index(text):
    """
    {(scope, name): [ast.dump of each def or class there, docstrings left out]}, found as _python_symbols
    finds them, or None if [text] doesn't parse. One parse per file version, however many symbols changed.
    """
    try:
        tree = ast.parse(text)
    except (SyntaxError, ValueError, RecursionError):
        return None
    found = {}

    def visit(node, at):
        for child in ast.iter_child_nodes(node):
            if isinstance(child, (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef)):
                found.setdefault((at, child.name), []).append(child)
                visit(child, f"{at}.{child.name}" if at else child.name)

    visit(tree, "")
    _drop_docstrings(tree)
    try:
        return {key: [ast.dump(node) for node in nodes] for key, nodes in found.items()}
    except RecursionError:
        return None  # ast.dump recurses: a very long if/elif chain or sum is too deep for it


def _drop_docstrings(tree):
    """Removes the docstring of every def and class in [tree]: comments and layout are not in the tree anyway."""
    for inner in ast.walk(tree):
        body = getattr(inner, "body", None)
        if (
            isinstance(inner, (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef))
            and body
            and isinstance(body[0], ast.Expr)
            and isinstance(body[0].value, ast.Constant)
            and isinstance(body[0].value.value, str)
        ):
            inner.body = body[1:]


@functools.lru_cache(maxsize=4)
def _text_lines(text):
    """[text]'s lines, split only at newlines, as git and the models count them."""
    return tuple(text.split("\n"))


def _code_only(lines, lang):
    """[lines] without comments and blank lines, each line stripped; strings are kept as they are."""
    text = "\n".join(lines)
    out = []
    last = 0
    for match in _token_regex(lang).finditer(text):
        token = match.group(0)
        if token in ("{", "}"):
            continue
        out.append(text[last : match.start()])
        # A string is code: keep it whole, on one line, so stripping lines can't touch its insides.
        out.append(" " if token.startswith(("/", "#")) else token.replace("\n", "\0"))
        last = match.end()
    out.append(text[last:])
    return [line.strip() for line in "".join(out).split("\n") if line.strip()]


def _same_for_callers(old_text, new_text, old_model, new_model, symbol, hunks):
    """
    True when every hunk that touches [symbol] lies inside it, in the old file and the new, and the
    two versions differ only in docstrings, comments or blank lines.
    """
    if old_text is None or new_text is None:
        return False
    key = (symbol["sc"], symbol["n"])
    olds = [s for s in old_model["syms"] if (s["sc"], s["n"]) == key]
    news = [s for s in new_model["syms"] if (s["sc"], s["n"]) == key]
    if not olds or len(olds) != len(news):
        return False
    for old_range, new_range in hunks:
        if new_range[0] > symbol["e"] or new_range[1] < symbol["s"]:
            continue
        # Each hunk must lie inside one of the same-named definitions (a getter and its setter, two
        # overloads), not merely between the first and the last: code between two of them is no part of either.
        if not any(s["s"] <= new_range[0] and new_range[1] <= s["e"] for s in news):
            return False
        if old_range and not any(s["s"] <= old_range[0] and old_range[1] <= s["e"] for s in olds):
            return False
    lang = new_model["lang"]
    if lang == "python":
        old_index, new_index = _python_defs_index(old_text), _python_defs_index(new_text)
        if old_index is None or new_index is None:
            return False  # one side doesn't parse: indentation may matter, so no text comparison
        old_defs, new_defs = old_index.get(key), new_index.get(key)
        return bool(old_defs) and old_defs == new_defs
    if lang not in COMMENTS_SURE:
        return False
    old_lines, new_lines = _text_lines(old_text), _text_lines(new_text)
    # A string inside a Kotlin template (`"${if (a) "x" else "y"}"`) or a Go raw string ending in `\`
    # can't be told from code by the token regex, so a definition holding either is never comment-only.
    doubt = {"kotlin": "${", "go": "`"}.get(lang)
    if doubt and any(doubt in "\n".join(lines[sym["s"] - 1 : sym["e"]]) for lines, syms in ((old_lines, olds), (new_lines, news)) for sym in syms):
        return False
    return all(
        _code_only(old_lines[a["s"] - 1 : a["e"]], lang) == _code_only(new_lines[b["s"] - 1 : b["e"]], lang)
        for a, b in zip(olds, news, strict=True)
    )


def _innermost_changed(model, ranges):
    changed = {}
    for low, high in ranges:
        for symbol in model["syms"]:
            if symbol["s"] <= high and symbol["e"] >= low:
                inner = [s for s in model["syms"] if s is not symbol and symbol["s"] <= s["s"] and s["e"] <= symbol["e"] and s["s"] <= high and s["e"] >= low]
                if not inner:
                    changed[(symbol["sc"], symbol["n"])] = symbol
    return changed


def _versions(root, base, files):
    """For each of [files], from _diff_files: it, the model of its new version, and the text and model of its old one."""
    with _OldFiles(root, base) as old:
        for entry in files:
            new_model = models_for([entry["new"]]).get(entry["new"]) if entry["new"] else None
            old_text, old_model = _old_source(old, entry["old"], entry["new"]) if entry["old"] else (None, None)
            yield entry, new_model, old_text, old_model


# Each way a file can have changed; the complexity predates its old versions being read through one git. skipcq: PY-R1000
def _changed_definitions(root, base):
    """
    The source files changed against [base], with the definitions changed in them, those the change
    defines (the keys of those nodes in `changed_nodes`), those removed, new files, and the definitions
    whose only changes are to docstrings, comments or blank lines (`unseen`, not in `changed_nodes`), and
    whether any change lies outside every definition (`outside`).
    """
    files = _diff_files(root, base)
    changed_nodes, removed_nodes, added, unseen = [], [], [], []
    outside = False
    added_keys = set()
    summary = []
    for entry, new_model, old_text, old_model in _versions(root, base, files):
        new_keys = {(s["sc"], s["n"]) for s in new_model["syms"]} if new_model else set()
        old_keys = {(s["sc"], s["n"]) for s in old_model["syms"]} if old_model else set()
        new_text = None
        names, new_names, quiet_names = [], [], []
        if not new_model:
            outside = outside or not old_model or not old_model["syms"]
        elif entry.get("untracked"):
            outside = True  # a new file: not traced, and not comment-only either
        else:
            outside = outside or any(not any(sym["s"] <= low and high <= sym["e"] for sym in new_model["syms"]) for low, high in entry["new_ranges"])
        if new_model and not entry.get("untracked"):
            for symbol in _innermost_changed(new_model, entry["new_ranges"]).values():
                node = Node(entry["new"], symbol, new_model["lang"])
                if (symbol["sc"], symbol["n"]) not in old_keys:
                    # Defined by this change, not changed by it: nothing called it before it existed.
                    changed_nodes.append(node)
                    added_keys.add(node.key)
                    new_names.append(node.label)
                    continue
                if new_text is None:
                    new_text = S._read_text(entry["new"])
                if _same_for_callers(old_text, new_text, old_model, new_model, symbol, entry["hunks"]):
                    unseen.append(node)
                    quiet_names.append(node.label)
                else:
                    changed_nodes.append(node)
                    names.append(node.label)
        if entry.get("untracked") and new_model:
            added.append(S._show(entry["new"]))
        removed = []
        if old_model:
            for symbol in old_model["syms"]:
                if (symbol["sc"], symbol["n"]) not in new_keys:
                    node = Node(entry["new"] or entry["old"], symbol, old_model["lang"])
                    node.lines, node.end = (symbol["s"],), 0  # its old lines say nothing about the new file
                    removed_nodes.append(node)
                    removed.append(node.label)
            if entry["new"] is None or not new_model:
                _target_models()[entry["old"]] = old_model
        if names or new_names or removed or quiet_names:
            bits = []
            if names:
                bits.append("changed " + ", ".join(names[:8]) + (f" (+{len(names) - 8})" if len(names) > 8 else ""))
            if quiet_names:
                more = f" (+{len(quiet_names) - 8})" if len(quiet_names) > 8 else ""
                bits.append("only docstrings, comments or blank lines in " + ", ".join(quiet_names[:8]) + more)
            if new_names:
                bits.append("added " + ", ".join(new_names[:8]) + (f" (+{len(new_names) - 8})" if len(new_names) > 8 else ""))
            if removed:
                bits.append("removed " + ", ".join(removed[:8]))
            summary.append(f"  {S._show(entry['new'] or entry['old'])}: " + "; ".join(bits))
    return files, changed_nodes, removed_nodes, added, added_keys, summary, unseen, outside


def tests_for_changes(root, base="HEAD", max_depth=2, min_level=LEVELS["likely"], budget_s=None, max_tests=None, info=None):
    """{test file: [test functions]} that reach what changed against [base], for the test runner.

    Changed definitions inside test files count too. Raises S.ToolError as files_change_impact does.
    With [budget_s] or [max_tests] the walk stops early; then [info] (a dict) gets "stop" (as Walk.stop),
    "seconds", "tests" (how many test files were found, or use the names, past max_tests),
    "over" (True when more than max_tests test files reach the change), "names" (the changed definitions),
    and "search_names" (the names their callers use)."""
    _, changed_nodes, removed_nodes, _, _, _, _, _ = _changed_definitions(root, base)
    starts = changed_nodes + removed_nodes
    tests = {}
    for node in starts:
        if _is_test(node.path, root):
            tests.setdefault(str(node.path), []).append(node.label)
    if not starts:
        return tests
    walk = Walk(root, min_level, max(min_level, 2), budget_s, None, max_tests)
    lsp = getattr(S, "LSP", None)
    if lsp is not None and hasattr(lsp, "running_only"):
        with lsp.running_only():
            walk.run(starts, max_depth)
    else:
        walk.run(starts, max_depth)
    if info is not None and walk.stop:
        found = walk.tests | {path for path in tests if _picked_test(path, root)}
        info.update(
            stop=walk.stop,
            seconds=time.monotonic() - walk.started,
            tests=len(found),
            sample=sorted(found)[:5],
            over=walk.stop["why"] == "tests",
            names=sorted({node.label for node in starts}),
            search_names=sorted({node.search_name for node in starts}),
        )
    for key, depth in walk.depth.items():
        node = walk.nodes[key]
        if depth > 0 and _is_test(node.path, root):
            tests.setdefault(str(node.path), []).append(node.label)
    return tests


# Each part of the reply; the complexity predates the reads outside the project being asked about. skipcq: PY-R1000
def tool_change_impact(args):
    root = _project_root(args)
    base = str(args.get("base") or "HEAD").strip()
    if base.startswith("-"):
        raise S.ToolError("base must be a git ref, like HEAD or main")
    max_depth = S._int(args, "depth", 2, high=4)
    min_level = _level_arg(args, "min_confidence", "likely")
    max_chars = S._int(args, "max_chars", DEFAULT_GRAPH_CHARS, low=200, high=100000)
    if S._asked_git_root(root) is None:  # skipcq: PYL-W0212
        raise S.ToolError(f"{S._show(root)} is not inside a git work tree")
    started = time.monotonic()
    files, changed_nodes, removed_nodes, added, added_keys, summary, unseen, outside = _changed_definitions(root, base)
    if not files:
        return f"No changes to source files against {base}."
    starts = changed_nodes + removed_nodes
    removed_keys = {n.key for n in removed_nodes}
    # Defined by the change is not changed by it: an added function has no caller to break.
    header = [
        f"Changes against {base}: {len(changed_nodes) - len(added_keys)} changed"
        + (f", {len(added_keys)} added" if added_keys else "")
        + f" and {len(removed_nodes)} removed definition(s) in {len(files)} file(s)."
    ]
    header += summary
    if added:
        header.append("New files (not traced): " + ", ".join(added[:10]))
    if not starts:
        if unseen and not outside:
            header.append("No callers affected: the changes touch only docstrings, comments or blank lines.")
        elif unseen:
            header.append(
                "No callers traced: the changes in definitions touch only docstrings, comments or blank lines, "
                "and the rest are outside any definition."
            )
        else:
            header.append("No changed functions or classes found (changes are outside any definition).")
        return S._clip("\n".join(header), max_chars)
    walk = Walk(root, min_level, max(min_level, 2), IMPACT_BUDGET_S, MAX_CALLERS, started=started)
    walk.watch = removed_keys
    walk.run(starts, max_depth)
    breaking = [k for k, d in walk.depth.items() if d == 1 and walk.via.get(k, (None,))[0] in removed_keys]
    sections, footer, tests = _walk_report(walk, root, max_depth, starts, set(breaking))
    uses = [(key, walk.via[key][0], walk.via[key][1]) for key in breaking] + walk.start_uses
    if uses:
        rows, seen = [], set()
        for key, target_key, site in uses:
            node = walk.nodes[key]
            row = f"  {S._show(node.path)}:{site['line']} {node.label} still uses removed {walk.nodes[target_key].label}"
            if row not in seen:
                seen.add(row)
                rows.append(row)
        sections.insert(0, ("Will break (uses a removed definition):", rows))
    affected = [k for k, d in walk.depth.items() if d > 0]
    reached = walk.stop["depth"] if walk.stop else max_depth
    note = walk.stop_note(max_depth, "To narrow it, pass depth: 1, symbol (with file) to trace one definition, or path to a smaller folder.")
    if note:
        # Before the per-file summary, so a long list of changed files cannot push it out of a clipped reply.
        header.insert(1, note)
    for line in reversed(_server_header(walk)):
        header.insert(1, line)
    so_far = "Found so far: " if note else ""
    header.append(f"{so_far}{len(affected)} caller(s) affected to depth {reached} ({time.monotonic() - started:.1f} s).")
    if tests:
        footer.insert(0, "Tests to run: " + ", ".join(sorted(tests)))
    return _fit(sections, max_chars, header, footer)


def _verb(site):
    """What a hop does with the definition it reaches: a use a tree read that is no call (a function reference, a value
    read, a type named) uses it, as the references reply says; everything else calls it."""
    return "uses" if "use" in site and site["kind"] != "call" else "calls"


def tool_call_path(args):
    root = _project_root(args)
    max_depth = S._int(args, "max_depth", 4, high=6)
    min_level = _level_arg(args, "min_confidence", "possible")
    sources, _ = resolve_targets(root, args.get("from"), args.get("from_file"), args.get("from_line"), "from_file", "from_line")
    targets, hits = resolve_targets(root, args.get("to"), args.get("to_file"), args.get("to_line"), "to_file", "to_line")
    source = sources[0]
    walk = Walk(root, min_level, min_level)
    walk.start(targets)
    frontier = [n.key for n in targets]
    found = None
    for depth in range(1, max_depth + 1):
        new = walk.callers(frontier, depth, hits if depth == 1 else None)
        for key in new:
            node = walk.nodes[key]
            if node.path == source.path and node.name == source.name and node.scope == source.scope:
                found = key
                break
        if found or not new:
            break
        frontier = walk.next_frontier(new)
    if found is None:
        return (
            f"No call path from {source.label} to {targets[0].label} within {max_depth} call(s) "
            f"at {LEVEL_NAMES[min_level]} confidence or better. Raise max_depth, or check files_impact on {targets[0].label}."
        )
    hops = []
    key = found
    lowest = 3
    while key in walk.via:
        target_key, site, edge = walk.via[key]
        lowest = min(lowest, edge)
        hops.append(
            f"  {walk.nodes[key].label} {_verb(site)} {walk.nodes[target_key].label} at {S._show(site['path'])}:{site['line']} ({LEVEL_NAMES[edge]}) — {S._shorten(site['text'].strip(), 90)}"  # skipcq: PYL-W0212
        )
        key = target_key
    notes = [f"Checked with {', '.join(sorted(walk.servers))}."] if walk.servers else []
    notes += [walk.server_note] if walk.server_note else []
    return "\n".join([f"{source.label} reaches {targets[0].label} in {len(hops)} call(s), confidence {LEVEL_NAMES[lowest]}:"] + hops + notes)


# ----------------------------------------------------------------------------- implementations

# Anonymous implementations, found on the lines that name the type: Kotlin `object : T`, Java `new T(...) {`.
_ANON = {
    "kotlin": r"\bobject\s*:\s*(?:[\w$]+\.)*{name}\b",
    "java": r"\bnew\s+(?:[\w$]+\.)*{name}\s*(?:<[^<>()]*>)?\s*\([^()]*\)\s*\{{",
    "scala": r"\bnew\s+(?:[\w$]+\.)*{name}\b[^\n{{]*\{{",
}
# The name an anonymous object or literal is bound to: `val fallback = object : Store`, `const square: Shape = {`.
_BOUND_NAME = re.compile(r"\b(?:val|var|let|const)\s+([A-Za-z_$][\w$]*)\s*[:=]")
# TypeScript checks interfaces by shape: an object literal typed as T implements it too.
_TS_LITERAL = r"(?:[:=]\s*{name}(?:<[^<>]*>)?\s*=\s*\{{|\}}\s*(?:satisfies|as)\s+{name}\b|<{name}>\s*\{{)"
MAX_IMPLEMENTATIONS = 400


def _sees_type(model, path, target, root, target_model):
    """
    Confidence (3 exact, 2 likely) that a supertype named like [target] in the file of [model] means
    [target]; None when that file's imports or package point to another type of the same name.
    """
    if path == target.path:
        return 3
    family = _family(model["lang"])
    top = (target.scope.split(".")[0] if target.scope else target.name) or target.name
    if any(sym["n"] == top and sym["k"] in CLASS_KINDS and not sym["sc"] for sym in model["syms"]):
        return None  # the file defines its own type of that name
    if family == "jvm":
        seen = _jvm_visibility(model, target_model.get("pkg", ""), top)
        if seen == "other":
            return None
        # Another package sees the type only through an import (or a qualified name, which the header loses).
        return {"explicit": 3, "package": 3, "wildcard": 2}.get(seen, 1)
    entry = model.get({"js": "js", "python": "py"}.get(family, ""), {}).get(top)
    if entry is None:
        return 2
    if family == "js":
        return 3 if _js_spec_matches(entry[0], path, target.path, root) else None
    return 3 if _py_module_matches(entry[0], path, _parts_without_suffix(target.path, root), root, top) else None


def _class_symbol(model, name, line=None):
    best = None
    for sym in model["syms"]:
        if sym["n"] == name and sym["k"] in CLASS_KINDS and (line is None or sym["s"] <= line <= sym["e"]):
            if best is None or sym["s"] < best["s"]:
                best = sym
    return best


class _Impl:
    """One implementation found: a named subtype, an anonymous object or a typed object literal."""

    __slots__ = ("depth", "end", "kind", "label", "level", "line", "node", "path", "text", "via")

    def __init__(self, path, line, label, kind, depth, level, via, node=None, end=None, text=""):
        self.path, self.line, self.label, self.kind = path, line, label, kind
        self.depth, self.level, self.via, self.node, self.end, self.text = depth, level, via, node, end, text


def _find_subtypes(root, target, target_model, max_depth, limit):
    """Every subtype of [target] (a class Node) up to [max_depth] levels, as [_Impl], plus the search notes."""
    found = []
    seen = {target.key}
    frontier = {target.name: (target, target_model, 3)}
    notes = []
    for depth in range(1, max_depth + 1):
        if not frontier or len(found) >= limit:
            break
        hits = grep_names(root, list(frontier))
        models = models_for(sorted(hits))
        following = {}
        for path in sorted(models):
            model = models[path]
            family = _family(model["lang"])
            for cls, supers in model.get("sup", {}).items():
                for sup in supers:
                    if sup not in frontier:
                        continue
                    parent, parent_model, parent_level = frontier[sup]
                    if family != _family(parent.lang):
                        continue
                    level = _sees_type(model, path, parent, root, parent_model)
                    if level is None:
                        continue
                    sym = _class_symbol(model, cls)
                    if sym is None:
                        continue
                    node = Node(path, sym, model["lang"])
                    if node.key in seen:
                        continue
                    seen.add(node.key)
                    level = min(level, parent_level)
                    found.append(_Impl(path, node.line, node.label, sym["k"], depth, level, parent.label, node, node.end))
                    # Same-named subtypes would merge here; the first one found is followed.
                    following.setdefault(cls, (node, model, level))
            anon = _ANON.get(model["lang"])
            literal = _TS_LITERAL if model["lang"] == "typescript" else None
            if not anon and not literal:
                continue
            for number, text, names in hits.get(path, []):
                if _quiet(model, number):
                    continue
                for name in {n for n, _ in names if n in frontier}:
                    parent, parent_model, parent_level = frontier[name]
                    kind = None
                    if anon and re.search(anon.format(name=re.escape(name)), text):
                        kind = "anonymous object"
                    elif literal and re.search(literal.format(name=re.escape(name)), text):
                        kind = "object literal"
                    if kind is None or family != _family(parent.lang):
                        continue
                    level = _sees_type(model, path, parent, root, parent_model)
                    if level is None:
                        continue
                    owner = _enclosing(model, number)
                    where = (f"{owner['sc']}.{owner['n']}" if owner["sc"] else owner["n"]) if owner else None
                    named = _BOUND_NAME.search(text)
                    label = named.group(1) if named else (f"in {where}" if where else "at top level")
                    found.append(_Impl(path, number, label, kind, depth, min(level, parent_level), parent.label, text=text.strip()))
        if len(found) >= limit:
            notes.append(f"Stopped at {limit} implementations; pass a narrower path.")
        frontier = following
    return found, notes


def _block_end(path, lang, line):
    """The last line of the brace block that opens on [line] or the next two lines (an anonymous body)."""
    text = S._read_text(path)
    if text is None:
        return line
    _, pairs, _ = _scan(text, lang)
    for number in range(line, line + 3):
        if number in pairs:
            return max(pairs[number])
    return line


# A search per kind of implementation; the complexity predates lines being numbered one way. skipcq: PY-R1000
def _overrides(impls, member):
    """{id(impl): [(line, label)]} for the methods named [member] each implementation declares."""
    paths = sorted({impl.path for impl in impls})
    models = models_for(paths)
    result = {}
    for impl in impls:
        model = models.get(impl.path)
        if model is None:
            continue
        rows = []
        if impl.node is not None:
            for sym in model["syms"]:
                if sym["n"] == member and sym["k"] not in CLASS_KINDS and sym["sc"] == impl.node.label:
                    rows.append(sym["s"])
        else:
            end = _block_end(impl.path, model["lang"], impl.line)
            for sym in model["syms"]:
                if sym["n"] == member and sym["k"] not in CLASS_KINDS and impl.line <= sym["s"] <= end:
                    rows.append(sym["s"])
            if not rows:
                # Members of an anonymous body are often not listed as symbols: look for the declaration itself.
                lines = S.text_lines(S._read_text(impl.path) or "")  # skipcq: PYL-W0212
                declare = re.compile(r"\b(?:fun|def|function|override)\b[^\n(]*\b" + re.escape(member) + r"\s*[(<]|^\s*(?:@\w+\s+)*(?:public\s+|protected\s+)?[\w<>\[\],.?]+\s+" + re.escape(member) + r"\s*\(")
                for number in range(impl.line, min(end, len(lines)) + 1):
                    if declare.search(lines[number - 1]) and not _quiet(model, number):
                        rows.append(number)
        result[id(impl)] = sorted(set(rows))
    return result


def _overriding(method, impls, found):
    """
    The lines [found] of _overrides for the [impls], less those of a method of Java that its parameters tell from [method], as
    only a tree reads them. A static or a private one overrides nothing. What no tree read stays.
    """
    if method.lang != "java":
        return found
    model = models_for([method.path])[method.path]
    overloads = [sym["s"] for sym in model["syms"] if sym["n"] == method.name and sym["sc"] == method.scope]
    known = _overridable(method.path, method.name, overloads)
    if not known:
        return found
    asked = [takes for line, takes in known.items() if line in method.lines and takes is not None]
    beside = [takes for line, takes in known.items() if line not in method.lines]
    return {id(impl): _overriding_lines(impl.path, method.name, found.get(id(impl), []), asked, beside) for impl in impls}


def _overriding_lines(path, name, lines, asked, beside):
    """Those of the [lines] of the file [path], each with a method [name], whose method overrides one that takes the types
    [asked] and none that takes those of an overload [beside] it, or that no tree read."""
    told = _overridable(path, name, lines) if path.endswith(".java") else {}
    left = [takes for takes in asked if takes not in told.values()]  # what no line has the very types of
    return [line for line in lines if line not in told or _overrides_one(told[line], asked, left, beside)]


def _overrides_one(takes, asked, left, beside):
    """Whether what [takes] these types, None for what overrides nothing, overrides one that takes the types [asked]: by the very
    same ones, or, unless those are of an overload [beside] it, by what the type parameters of one of [left] may have become."""
    return takes is not None and (takes in asked or (takes not in beside and any(_fits(takes, each) for each in left)))


def _fits(takes, general):
    """Whether the types a method [takes] are the [general] ones, but for a type parameter there, which any class may stand for."""
    return len(takes) == len(general) and all(now == before or _stands_for(before, now) for now, before in zip(takes, general))


def _stands_for(general, now):
    """Whether [general] is a type parameter, or an array of one, that may have become the type [now]: no primitive one."""
    return not general.strip("[]") and now.endswith(general) and now[: len(now) - len(general)] not in _PRIMITIVES


_PRIMITIVES = frozenset("boolean char byte short int long float double".split())


def _overridable(path, name, lines):
    """As _signatures, the types alone; None for a static or a private one, which neither overrides nor is overridden."""
    return {line: None if modifiers & {"static", "private"} else takes for line, (takes, modifiers) in _signatures(path, name, lines).items()}


def _signatures(path, name, lines):
    """{line: ([the last name of each type it takes, "" for a type parameter's, ...], {modifier, ...})} of the methods [name] at
    the [lines] of the file [path], those that a tree read."""
    model = models_for([path]).get(path)
    reading = _reading(path, model, _tree_until())[0] if model is not None else None
    told = {}
    for line in lines if reading is not None else ():
        for start, held in _defined(reading, name, line):
            own = {each for each, low, high in reading["own"] if low <= start <= high}
            told[line] = _short_types(own, held), set(held[9].split(","))
    return told


def tool_implementations(args):
    root = _project_root(args)
    max_depth = S._int(args, "depth", 3, high=6)
    max_chars = S._int(args, "max_chars", DEFAULT_GRAPH_CHARS, low=200, high=100000)
    min_level = _level_arg(args, "min_confidence", "likely")
    targets, _ = resolve_targets(root, args.get("symbol"), args.get("file"), args.get("line"))
    target = targets[0]
    member = None
    if not target.is_class:
        if not target.scope:
            raise S.ToolError(f"{target.label} is a function, not a type or a method: pass an interface or class, or Type.method for its overrides.")
        member = target.name
        owner_name = target.scope.split(".")[-1]
        model = models_for([target.path])[target.path]
        sym = _class_symbol(model, owner_name, target.line)
        if sym is None:
            raise S.ToolError(f"Could not find the class that declares {target.label}.")
        method, target = target, Node(target.path, sym, target.lang)
    if _family(target.lang) not in ("jvm", "js", "python"):
        raise S.ToolError("Implementations are found in Kotlin, Java, Scala, JavaScript/TypeScript and Python. For others, use files_find_references.")
    target_model = models_for([target.path])[target.path]
    impls, notes = _find_subtypes(root, target, target_model, max_depth, MAX_IMPLEMENTATIONS)
    hidden = sum(1 for impl in impls if impl.level < min_level)
    impls = [impl for impl in impls if impl.level >= min_level]
    head_kind = target.kind
    if member:
        head = f"Overrides of {method.label} ({S._show(method.path)}:{method.line})"
    else:
        head = f"Implementations of {head_kind} {target.label} ({S._show(target.path)}:{target.line})"
    if not impls:
        extra = f" {hidden} below min_confidence are left out." if hidden else ""
        return f"{head}: none found within {max_depth} level(s).{extra} files_find_references lists every use of the name."
    overrides = _overriding(method, impls, _overrides(impls, member)) if member else {}
    by_depth = {}
    for impl in impls:
        by_depth.setdefault(impl.depth, []).append(impl)
    sections = []
    total_overrides = 0
    for depth in sorted(by_depth):
        files = {}
        for impl in by_depth[depth]:
            files.setdefault(impl.path, []).append(impl)
        rows = []
        for path in sorted(files, key=lambda p: (_is_test(p, root), p)):
            test = " [test]" if _is_test(path, root) else ""
            entries = []
            for impl in sorted(files[path], key=lambda i: i.line):
                entry = f"    {impl.line} {LEVEL_NAMES[impl.level]}: {impl.kind} {impl.label}" + (f" → {impl.via}" if depth > 1 else "")
                if member:
                    lines = overrides.get(id(impl), [])
                    total_overrides += len(lines)
                    entry += f", overrides {member} at {', '.join(map(str, lines))}" if lines else f", inherits {member}"
                if impl.text:
                    entry += f" — {S._shorten(impl.text, 70)}"
                entries.append(entry)
            rows.append(f"  {S._show(path)}{test}\n" + "\n".join(entries))
        title = "Direct:" if depth == 1 else f"Level {depth} (through a subtype):"
        sections.append((title, rows))
    count = f"{len(impls)} implementation(s)"
    if member:
        count += f", {total_overrides} override(s)"
    footer = list(notes)
    if hidden:
        footer.append(f"Left out: {hidden} below min_confidence (same-named types the file may not see).")
    return _fit(sections, max_chars, [f"{head}: {count}"], footer)


# ----------------------------------------------------------------------------- registration


def _tools():
    read_only = S.READ_ONLY
    path = S.PATH_PROP
    allow_build = getattr(S, "ALLOW_BUILD_PROP", {"type": "boolean", "description": "Let a language server download and build the project. Ask the user first."})
    symbol = {
        "type": "string",
        "description": "Function, method or class: 'render', 'Report.render' (class-qualified) or 'tools.report.render' (module-qualified).",
    }
    file = {
        "type": "string",
        "description": "File that defines the symbol, when the name has several definitions: as the list of them prints it, "
        "relative to the project, or absolute.",
    }
    line = {"type": "integer", "description": "A line inside the wanted definition, to pick one overload or same-named function in that file."}
    confidence = {
        "type": "string",
        "enum": ["exact", "likely", "possible"],
        "description": "Lowest confidence to show: exact (same file or class, an import of it, or a receiver declared as its class), "
        "likely (visible and the only definition of the name), possible (name match only). Default likely.",
    }
    max_chars = {
        "type": "integer",
        "description": f"Reply budget in characters (default {DEFAULT_GRAPH_CHARS}); longer lists are shortened, never cut mid-line.",
    }
    return [
        {
            "name": "files_impact",
            "description": "What breaks if code changes: callers level by level, each with file:line, the calling function, a confidence label "
            "and the call line, plus the tests that reach them. Give symbol for one function, method or class, or leave it out for everything "
            "changed in git against base (callers of removed code marked will-break; a definition whose only changes are to docstrings, "
            "comments or blank lines is not traced; pass symbol to trace it anyway). It stops widening after about "
            f"{IMPACT_BUDGET_S} s or {MAX_CALLERS} callers and says where. Use instead of grep before changing a signature or "
            "finishing a change.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "symbol": {**symbol, "description": symbol["description"] + " Leave out for the uncommitted changes."},
                    "file": file,
                    "line": line,
                    "base": {
                        "type": "string",
                        "description": "Without symbol: git ref to compare the working tree with (default HEAD; e.g. main or HEAD~3).",
                    },
                    "depth": {"type": "integer", "description": "Levels of callers to follow, 1-5 (default 2; 1-4 without symbol)."},
                    "min_confidence": confidence,
                    "max_chars": max_chars,
                    "path": path,
                    "allow_build": allow_build,
                },
            },
            "annotations": {"title": "Impact of a change", **read_only},
        },
        {
            "name": "files_callees",
            "description": "What a function or method calls, resolved to their definitions in this project with confidence labels and the call "
            "line; library calls are listed by name. depth 2 or 3 follows those calls too. Use instead of reading the body and grepping each call.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "symbol": symbol,
                    "file": file,
                    "line": line,
                    "depth": {"type": "integer", "description": "Levels to follow, 1-3 (default 1)."},
                    "min_confidence": confidence,
                    "max_chars": max_chars,
                    "path": path,
                },
                "required": ["symbol"],
            },
            "annotations": {"title": "What a function calls", **read_only},
        },
        {
            "name": "files_call_path",
            "description": "How one function reaches another: the shortest chain of calls from `from` to `to`, each hop with file:line and "
            "confidence. Use to answer 'does this code path run that function?' instead of tracing calls by hand.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "from": {"type": "string", "description": "The calling end, e.g. 'main' or 'MainActivity.onCreate'."},
                    "to": {"type": "string", "description": "The function reached, e.g. 'Repository.save'."},
                    "from_file": {"type": "string", "description": "File that defines `from`, when its name is ambiguous: as listed, relative to the project, or absolute."},
                    "from_line": {"type": "integer", "description": "A line inside the wanted `from`, when one file defines it twice."},
                    "to_file": {"type": "string", "description": "File that defines `to`, when its name is ambiguous: as listed, relative to the project, or absolute."},
                    "to_line": {"type": "integer", "description": "A line inside the wanted `to`, when one file defines it twice."},
                    "max_depth": {"type": "integer", "description": "Longest chain to look for, 1-6 (default 4)."},
                    "min_confidence": {**confidence, "description": "Lowest confidence a hop may have (default possible)."},
                    "path": path,
                    "allow_build": allow_build,
                },
                "required": ["from", "to"],
            },
            "annotations": {"title": "Call path between functions", **read_only},
        },
        {
            "name": "files_find_implementations",
            "description": "Use instead of grep to find what implements an interface, extends a class or overrides a method: every subtype "
            "level by level (named classes, Kotlin `object :`, Java anonymous classes, TypeScript object literals typed as the interface), "
            "each with file:line and a confidence. Pass Type.method for the overrides of one method. Kotlin, Java, Scala, "
            "JavaScript/TypeScript and Python.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "symbol": {"type": "string", "description": "Interface or class ('Store'), or a method ('Store.save') for its overrides."},
                    "file": file,
                    "line": line,
                    "depth": {"type": "integer", "description": "Levels of subtypes to follow, 1-6 (default 3)."},
                    "min_confidence": {
                        "type": "string",
                        "enum": ["exact", "likely", "possible"],
                        "description": "exact: the file imports the type or shares its package; likely (default): the name matches and nothing points elsewhere; possible: name only.",
                    },
                    "max_chars": max_chars,
                    "path": path,
                },
                "required": ["symbol"],
            },
            "annotations": {"title": "Implementations and overrides", **read_only},
        },
    ]


def register(namespace):
    """Called by the files server with its globals(); returns (tool definitions, handlers)."""
    global S
    S = _Server(namespace)
    handlers = {
        "files_impact": tool_impact,
        "files_callees": tool_callees,
        # files_impact without a symbol does this; the old name is still answered, not listed.
        "files_change_impact": tool_change_impact,
        "files_call_path": tool_call_path,
        "files_find_implementations": tool_implementations,
    }
    return _tools(), handlers
