"""What of a source file is text and what is code, for the AndCode files server (stdlib only, no tools of its own).

A regular expression finds the end of a string only while no string holds another: in ``"${if (a) "x" else name(1)}"``
it takes the inner quote for the end, and what is code for text. parts() reads a file from its start instead, a
string's expressions as code that may hold strings again, and the text of JSX between its tags as text. It answers for
the languages of RULES; the others have no expressions in their strings, or none this reads.
"""

import re


class _Rules:
    """How a language writes its strings: [strings], (opening, closing, whether it has expressions, whether ``\\`` escapes)
    with the longer openings first; [opened] and [closed], the marks around an expression; whether ``$name`` is one."""

    def __init__(self, strings, opened=None, closed="}", simple=False, comments="//|/\\*", nested=False, char=False, doubled=False):
        self.strings = {opening: rest for opening, *rest in strings}
        self.opened, self.closed, self.simple, self.nested, self.doubled = opened, closed, simple, nested, doubled
        openings = [re.escape(opening) for opening, *_ in strings]
        characters = [r"'(?:\\.[^'\n]{0,5}|[^'\\\n])'"] if char else []
        names = [] if "`" in self.strings else [r"`[^`\n]*`"]
        self.code = re.compile("|".join([comments, *characters, *openings, *names, "[{}()]"]))
        self.inside = {}
        for opening, closing, expressions, escapes in strings:
            marks = [re.escape(opened * 2)] if expressions and doubled else []
            marks += [re.escape(opened)] if expressions else []
            marks += [r"\$[A-Za-z_]\w*"] if expressions and simple else []
            marks += [r"\\[\s\S]"] if escapes else []
            marks.append('"{3,}' if closing == '"""' else re.escape(closing))
            marks += [] if len(closing) > 1 or closing == "`" else ["\n"]  # a string of one line
            self.inside[opening] = re.compile("|".join(marks))


_JVM = [('"""', '"""', True, False), ('"', '"', True, True)]
_QUOTES = [('"""', '"""', True, True), ("'''", "'''", True, True), ('"', '"', True, True), ("'", "'", True, True)]
_MADE = {}
RULES = {  # each made when a file of the language is read first
    "kotlin": lambda: _Rules(_JVM, "${", simple=True, nested=True, char=True),
    "scala": lambda: _Rules(_JVM, "${", simple=True, nested=True, char=True),
    "groovy": lambda: _Rules([_QUOTES[0], ("'''", "'''", False, True), _QUOTES[2], ("'", "'", False, True)], "${", simple=True),
    "dart": lambda: _Rules([*((f"r{q}", q, False, False) for q in ('"""', "'''", '"', "'")), *_QUOTES], "${", simple=True, nested=True),
    "swift": lambda: _Rules([('"""', '"""', True, True), ('"', '"', True, True)], "\\(", ")", nested=True),
    "ruby": lambda: _Rules([('"', '"', True, True), ("`", "`", True, True), ("'", "'", False, True)], "#{", comments="#"),
    "php": lambda: _Rules([('"', '"', True, True), ("'", "'", False, True)], "{$", comments="//|/\\*|#"),
    "csharp": lambda: _Rules([('$"', '"', True, True), ('"', '"', False, True)], "{", char=True, doubled=True),
    "javascript": lambda: _Rules([("`", "`", True, True), ('"', '"', False, True), ("'", "'", False, True)], "${", comments="//|/\\*|/|<"),
}
RULES["typescript"] = RULES["javascript"]


def _rules(language):
    if language not in _MADE:
        _MADE[language] = RULES[language]() if language in RULES else None
    return _MADE[language]


_REGEX = re.compile(r"/(?![*/])(?:\\.|\[(?:\\.|[^\]\\\n])*\]|[^/\\\[\n])+/[A-Za-z]*")
_OPERAND = re.compile(r"(?:[(\[{,;=:?!&|*%~^<>]|(?<!\+)\+|(?<!-)-|(?<![\w$.])(?:return|typeof|case|in|of|delete|void|throw|new|else|do|yield|await|default))$")  # what a value comes after
_TAG = re.compile(r"<(?:>|[A-Za-z_$][\w$.:-]*(?![\w$.:-])(?!\s*(?:,|extends\b|=)))")  # not ``<T,>(x: T) =>``, a type parameter
_IN_TAG = re.compile(r"\"[^\"]*\"|'[^']*'|//[^\n]*|/\*[\s\S]*?\*/|/>|>|\{|<[^<>{}]*>")
_MARK = re.compile(r"[<{]")  # what ends a text between two tags
_LINE_END = re.compile(r"[\r\n]|\Z")
_NESTED = re.compile(r"/\*|\*/")
_FAR = 200  # nested expressions followed: a file with more is no source anybody wrote


class _Reader:
    def __init__(self, source, rules, script, markup, plain):
        self.source, self.rules, self.script, self.markup, self.plain = source, rules, script, markup, plain
        self.text = []  # (start, end, kind): "comment", "string" or "markup"
        self.code = []  # (start, end) of each expression in a string or in markup
        self.names = []  # (start, end) of what an opening tag has besides its name and what its attributes are given
        self.depth = 0
        self.gaps = {}  # end of a comment -> its start
        first = source.find("\n") if source.startswith("#!") else 0  # the line that names a script's interpreter
        self.read_code(self._put(0, len(source) if first < 0 else first, "comment"), None)

    def _put(self, start, end, kind):
        if end > start:
            self.text.append((start, end, kind))
            if kind == "comment":
                self.gaps[end] = start
        return end

    def _expression(self, at, closed):
        """Reads the expression from [at] on; the place of what closes it, or the end of the file."""
        self.depth += 1
        if self.depth > _FAR:
            raise RecursionError
        end = self.read_code(at, closed)
        self.depth -= 1
        self.code.append((at, end))
        return end

    def read_code(self, at, closed):
        """Reads code from [at] to the mark [closed] that nothing within opened, which it returns the place of."""
        source, opened, depth = self.source, {"}": "{", ")": "("}.get(closed), 0
        while True:
            found = self.rules.code.search(source, at)
            if found is None:
                return len(source)
            sign, at = found.group(), found.start()
            if sign == closed:
                if not depth:
                    return at
                depth -= 1
            depth += sign == opened
            at = self._token(sign, at, found.end())

    def _token(self, sign, at, end):
        """Reads what the mark [sign] at [at] begins; where the code goes on."""
        if sign == "/*":
            return self._put(at, self._comment(end), "comment")
        if sign in ("//", "#"):
            return self._put(at, _LINE_END.search(self.source, at).start(), "comment")
        if sign in self.rules.strings:
            return self._string(at, sign)
        if sign in ("/", "<") and self.script:
            return self._slash(at) if sign == "/" else self._angle(at)
        return self._put(at, end, "string") if sign[0] == "'" else end

    def _comment(self, at):
        depth = 1
        for found in _NESTED.finditer(self.source, at):
            depth += (1 if self.rules.nested else 0) if found.group() == "/*" else -1
            if not depth:
                return found.end()
        return len(self.source)

    def _string(self, at, opening):
        """Reads the string that opens at [at]. One that its line ends first is no string: an apostrophe in a comment of
        another kind, or in a text this takes for code."""
        source, closing = self.source, self.rules.strings[opening][0]
        start, where, held = at, at + len(opening), (len(self.text), len(self.code))
        while True:
            found = self.rules.inside[opening].search(source, where)
            sign = found.group() if found else "\n"
            if sign == "\n":
                if found is None and len(closing) > 1:
                    return self._put(start, len(source), "string")
                del self.text[held[0] :], self.code[held[1] :]
                return at + len(opening)
            if sign == closing or closing == '"""' and sign.startswith('"""'):
                return self._put(start, found.end(), "string")
            where = found.end()
            if sign == self.rules.opened:
                self._put(start, where, "string")
                start = self._expression(where, self.rules.closed)
                where = start + 1
            elif sign[0] == "$" and self.rules.simple:
                self._put(start, found.start() + 1, "string")
                self.code.append((found.start() + 1, where))
                start = where

    # -- JavaScript

    def _is_operand(self, at):
        """Whether a value may stand at [at], going by what is before it, comments left out."""
        while True:
            before = len(self.source[:at].rstrip()) if at < 200 else at - 200 + len(self.source[at - 200 : at].rstrip())
            if before not in self.gaps:
                return not before or _OPERAND.search(self.source, max(0, before - 12), before) is not None or self._is_condition(before)
            at = self.gaps[before]

    def _is_condition(self, end):
        """Whether what ends before [end] is the condition of a statement, in brackets: ``if (a) /b/.test(c)``."""
        depth, at = 0, end - 1
        while at >= max(0, end - 500) and self.source[end - 1] == ")":
            depth += (self.source[at] == ")") - (self.source[at] == "(")
            if not depth:
                return re.search(r"(?<![\w$.])(?:if|while|for|with)\s*$", self.source[max(0, at - 12) : at]) is not None
            at -= 1
        return False

    def _slash(self, at):
        found = _REGEX.match(self.source, at) if self._is_operand(at) else None
        return self._put(at, found.end(), "string") if found else at + 1

    def _angle(self, at):
        opens = self.markup and at not in self.plain and _TAG.match(self.source, at) and self._is_operand(at)
        return self._element(at) if opens else at + 1

    def _element(self, first):
        """Reads the element that opens at [first] with all inside it; where the code goes on. One that the file ends in is
        none: the mark is taken for a plain sign the next time."""
        source, at, open_tags = self.source, first, 0
        while True:
            at, ended = self._tag(at)
            open_tags += not ended
            while open_tags and at < len(source):
                found = _MARK.search(source, at)
                stop = found.start() if found else len(source)
                self._put(at, stop, "markup")
                at = stop
                if found and found.group() == "{":
                    at = self._expression(at + 1, "}") + 1
                elif source.startswith("</", at):
                    at = source.find(">", at) + 1 or len(source)
                    open_tags -= 1
                else:
                    break
            if at >= len(source) and open_tags:
                raise _Plain(first)
            if not open_tags:
                return at

    def _tag(self, at):
        """Reads the opening tag at [at]: (where it ends, whether it is an element without anything inside)."""
        at = _TAG.match(self.source, at).end() if _TAG.match(self.source, at) else at + 1
        if self.source[at - 1] == ">":
            return at, False
        while True:
            found = _IN_TAG.search(self.source, at)
            self.names.append((at, found.start() if found else len(self.source)))
            if found is None:
                return len(self.source), False
            sign, at = found.group(), found.end()
            if sign in ("/>", ">"):
                return at, sign == "/>"
            if sign == "{":
                at = self._expression(at, "}") + 1
            elif sign[0] in "\"'/":
                self._put(found.start(), at, "comment" if sign[0] == "/" else "string")


class _Plain(Exception):
    """A ``<`` that opened no element after all."""


def parts(source, language, markup=False, names=None):
    """
    ([(start, end, kind)], [(start, end)]): the texts of [source], comments, strings and with [markup] the text between the
    tags of JSX, and the expressions inside strings or markup, each in the order it starts. (None, None) for a language this does not read.
    [names], a list, takes in the (start, end) of where the opening tags of JSX have the names of their attributes.
    """
    rules, plain = _rules(language), set()
    while rules is not None and len(plain) < 50:
        try:
            read = _Reader(source, rules, language in ("javascript", "typescript"), markup, plain)
        except _Plain as mark:
            plain.add(mark.args[0])
        except RecursionError:
            break
        else:
            if names is not None:
                names += sorted(read.names)
            return sorted(read.text), sorted(read.code)
    return None, None
