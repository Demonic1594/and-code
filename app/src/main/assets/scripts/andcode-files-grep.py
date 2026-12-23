#!/usr/bin/env python3
"""
The search files_search does where no search program is installed; andcode-files-mcp.py has no other use for it.

- Loaded by that server, it chooses the files (Chooser): the ``glob``, ``file_type`` and ``hidden`` arguments mean what
  they mean to ripgrep.
- Run as a program, it finds the lines in them and writes what ``rg --json`` writes, so the server reads both alike:
  it ends one that takes too long. In the server's
  own process a slow pattern would hold up every other call, as Python's ``re`` lets no other thread run meanwhile.

    {"pattern": ..., "flags": ..., "multiline": ..., "context": ..., "max_bytes": ...}

is what its input begins with, then the names of the files, a NUL before each. [pattern] and [flags] are those of Python's
``re``. It ends with 2 where it could not search all of them.
"""

import base64
import bisect
import json
import os
import re
import sys
import warnings

# What file_type takes here, with the globs ripgrep 15 has for each (rg --type-list); the rest of its types need it.
_TYPES = r"""
c: *.[chH] *.[chH].in *.cats
cmake: *.cmake CMakeLists.txt
cpp: *.[ChH] *.[ChH].in *.[ch]pp *.[ch]pp.in *.[ch]xx *.[ch]xx.in *.cc *.cc.in *.hh *.hh.in *.inl
cs csharp: *.cs
css: *.css *.scss
dart: *.dart
go: *.go
graphql: *.graphql *.graphqls
groovy: *.gradle *.groovy
html: *.ejs *.htm *.html
java: *.java *.jsp *.jspx *.properties
js: *.cjs *.js *.jsx *.mjs *.vue
json: *.json *.sarif composer.lock
kotlin: *.kt *.kts
lua: *.lua
make: *.mak *.mk Makefile.* [Gg][Nn][Uu]makefile [Gg][Nn][Uu]makefile.am [Gg][Nn][Uu]makefile.in [Mm]akefile
    [Mm]akefile.am [Mm]akefile.in
markdown md: *.markdown *.md *.mdown *.mdwn *.mdx *.mkd *.mkdn
php: *.php *.php3 *.php4 *.php5 *.php7 *.php8 *.pht *.phtml
protobuf: *.proto
py python: *.py *.pyi
ruby: *.gemspec *.rake *.rb *.rbw .irbrc Gemfile Rakefile config.ru
rust: *.rs
scala: *.sbt *.scala
sh: *.bash *.bashrc *.csh *.cshrc *.env *.ksh *.kshrc *.sh *.tcsh *.zsh .bash_login .bash_logout .bash_profile
    .bashrc .cshrc .env .kshrc .login .logout .profile .tcshrc .zlogin .zlogout .zprofile .zshenv .zshrc bash_login bash_logout
    bash_profile bashrc profile zlogin zlogout zprofile zshenv zshrc
sql: *.psql *.sql
swift: *.swift
toml: *.toml Cargo.lock
ts typescript: *.cts *.mts *.ts *.tsx
txt: *.txt
xml: *.dtd *.rng *.sch *.xhtml *.xjb *.xml *.xml.dist *.xsd *.xsl *.xslt
yaml: *.yaml *.yml
"""
FILE_TYPES = {}
for _line in re.sub(r"\n +", " ", _TYPES).strip().split("\n"):
    _names, _, _of_them = _line.partition(": ")
    FILE_TYPES.update(dict.fromkeys(_names.split(), tuple(_of_them.split())))

READ_BYTES = 262144
BINARY_SNIFF_BYTES = 8192
_GLOB_PART = re.compile(r"(?:^|(?<=/))\*\*(?:/|$)|\*+|\?|\[[!^]?\]?[^\]]*\]|\\.|.", re.DOTALL)
_GLOB_SIGNS = {"**/": "(?:.*/)?", "?": "[^/]", "{": "(?:", "}": ")"}


def _glob_regex(glob):
    """The pattern of a path that fits [glob], one of a .gitignore, with ripgrep's {a,b} for alternatives."""
    out = "" if "/" in glob else "(?:.*/)?"
    open_braces = 0
    for match in _GLOB_PART.finditer(glob.removeprefix("/")):
        part = match.group()
        open_braces += {"{": 1, "}": -1}.get(part, 0)
        if part in _GLOB_SIGNS:
            out += _GLOB_SIGNS[part]
        elif part == "**" and match.string[: match.start()][-1:] in ("", "/") and match.end() == len(match.string):
            out += ".+"  # "a/**", or all there is
        elif part[0] == "*":
            out += "[^/]*"
        elif part[0] == "[" and len(part) > 2:
            inside = part[1:-1].replace("\\", "\\\\").replace("[", "\\[")
            out += "(?!/)[" + ("^" + inside[1:] if inside[0] == "!" else inside) + "]"
        else:
            out += "|" if part == "," and open_braces else re.escape(part[-1])
    return out


class Chooser:
    """
    Which files a search with ripgrep's [globs], of the type [kind] ("" for any), takes; the hidden ones too with
    [hidden]. A glob is one of a .gitignore: one without a "/" is of names in any folder, "*" stays within a name, "**"
    does not, "!" excludes, and the last that fits decides, before the type and whether the file is hidden are asked. A
    file of the type is taken hidden or not, and so is what is in [shown]: the hidden ones that a .gitignore has with a
    "!". ValueError for a glob that cannot be read.
    """

    def __init__(self, globs, kind="", hidden=False, shown=()):
        self.rules = []  # (whether it excludes, whether it is of folders only, its pattern), the last first
        for glob in reversed(globs):
            bare = glob.removeprefix("!")
            try:
                self.rules.append((glob != bare, bare.endswith("/"), re.compile(_glob_regex(bare.rstrip("/")))))
            except re.error as exc:
                raise ValueError(f"glob {glob!r} cannot be read: {exc}") from exc
        self.names_some = any(not excludes for excludes, _, _ in self.rules)
        self.kinds = [re.compile(_glob_regex(glob)) for glob in FILE_TYPES[kind]] if kind else []
        self.hidden = hidden
        self.shown = shown

    def takes(self, path, is_folder):
        """Whether the file or the folder at [path] below the searched one, written with "/", is searched where the folder
        it is in is."""
        for excludes, folders, regex in self.rules:
            if (is_folder or not folders) and regex.fullmatch(path):
                return not excludes
        if not is_folder and (self.names_some or self.kinds):
            return not self.names_some and any(regex.fullmatch(path) for regex in self.kinds)
        return self.hidden or not path.rpartition("/")[2].startswith(".") or path in self.shown

    def takes_file(self, path):
        """Whether the file at [path] is searched: the folders on the way to it are, and it is."""
        return all(self.takes(path[: at.start()], True) for at in re.finditer("/", path)) and self.takes(path, False)


def _bytes(path, limit):
    """What the file holds; None for one over [limit] bytes and one that can't be read. As the server's own reading, without
    what Python's open() asks of each file first: under PRoot every system call costs."""
    try:
        source = os.open(path, os.O_RDONLY | os.O_CLOEXEC)
    except OSError:
        return None
    try:
        parts, left = [], limit + 1
        while left > 0:
            part = os.read(source, min(left, READ_BYTES))
            if not part:
                return b"".join(parts)
            parts.append(part)
            left -= len(part)
        return None
    except OSError:
        return None
    finally:
        os.close(source)


def _text(path, limit):
    """The file as text, each line ending a "\\n"; None for one over [limit] bytes, a binary one, and one that can't be read."""
    data = _bytes(path, limit)
    if data is None or b"\0" in data[:BINARY_SNIFF_BYTES]:
        return None
    return data.decode("utf-8", errors="replace").replace("\r\n", "\n").replace("\r", "\n")


def _spans(regex, text, lines):
    """{the number of the first line of a match of [regex] in [text], which has [lines]: (that of its last line, where in
    these lines it begins)}; matches that share a line are one, as ripgrep has them."""
    starts = [0]
    for line in lines[:-1]:
        starts.append(starts[-1] + len(line) + 1)
    found = {}
    first = last = 0
    for match in regex.finditer(text):
        begin = bisect.bisect_right(starts, match.start())
        end = max(begin, bisect.bisect_right(starts, match.end() - 1))
        if match.start() == len(text) and text.endswith("\n"):
            continue  # the empty rest after the last line
        if begin > last:
            first, last = begin, end
            found[first] = (last, match.start() - starts[first - 1])
        else:
            last = max(last, end)
            found[first] = (last, found[first][1])
    return found


def _around(found, context, count):
    """The numbers of the lines within [context] lines of the matches [found], as _spans has them, that are in none; the
    file has [count] lines."""
    inside = {number for first, (last, _) in found.items() for number in range(first, last + 1)}
    near = {number for first, (last, _) in found.items() for number in range(max(1, first - context), min(count, last + context) + 1)}
    return near - inside


def rows(text, regex, multiline=False, context=0):
    """[(line number, text, where its match begins, None for a line of context), ...] of what [regex] finds in [text], line
    by line; with [multiline] a match may span lines."""
    lines = text.split("\n")  # as ripgrep counts them: a form feed or U+2028 ends none
    if not lines[-1]:
        lines.pop()
    if not lines:
        return []
    # The number of a match's first line -> (that of its last, where in the text of these it begins).
    found = _spans(regex, text, lines) if multiline else {
        number: (number, match.start()) for number, line in enumerate(lines, start=1) if (match := regex.search(line))
    }
    out = []
    for number in sorted(found.keys() | _around(found, context, len(lines))):
        last, start = found.get(number, (number, None))
        out.append((number, "\n".join(lines[number - 1 : last]), start))
    return out


def _written(text):
    """[text] as ripgrep's JSON has a path or a line: in base64 where it is not UTF-8."""
    try:
        text.encode("utf-8")
    except UnicodeEncodeError:
        return {"bytes": base64.b64encode(text.encode("utf-8", "surrogateescape")).decode("ascii")}
    return {"text": text}


def _events(path, found):
    """What ``rg --json`` writes of the file [path] with the rows [found]."""
    name = _written(path)
    yield {"type": "begin", "data": {"path": name}}
    for number, text, start in found:
        at = [] if start is None else [{"start": len(text[:start].encode("utf-8", "replace"))}]
        data = {"path": name, "lines": _written(text + "\n"), "line_number": number, "submatches": at}
        yield {"type": "match" if at else "context", "data": data}


def _failed(kind, error, _):
    """Ends the program after [error], of the class [kind], with 2: Python's own 1 is ripgrep's for no match."""
    sys.stderr.write(f"the search, without ripgrep, ended early: {kind.__name__} {error}".rstrip() + "\n")
    sys.stderr.flush()
    os._exit(2)  # skipcq: PYL-W0212


def main():
    """Searches the files named on the input, for the job it begins with."""
    job, *names = sys.stdin.buffer.read().split(b"\0")
    job = json.loads(job)
    # Python warns of a set such as [[x], which means what it says; what is on stderr is taken for the reason of a failure.
    warnings.filterwarnings("ignore", "Possible (?:nested set|set )", FutureWarning)
    regex = re.compile(job["pattern"], job["flags"])
    for name in names:
        path = name.decode("utf-8", "surrogateescape")
        text = _text(name, job["max_bytes"])
        found = rows(text, regex, job["multiline"], job["context"]) if text else ()
        for event in _events(path, found) if found else ():
            sys.stdout.write(json.dumps(event, separators=(",", ":")) + "\n")
        if found:
            sys.stdout.flush()


if __name__ == "__main__":
    sys.excepthook = _failed
    main()
