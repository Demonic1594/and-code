#!/bin/sh
# Builds the Python packages the files server reads source code with, for the Linux it runs in: inside
# the official python images of the two guests AndCode sets up (python:3.N-alpine3.22, python:3.N-bookworm),
# which carry Python's headers. Run by .github/workflows/file-tools-deps.yml, which pins every version
# and digest; nothing here picks one.
#
#   build_syntax_trees.sh tree-sitter   the binding, for this image's CPython, into $WORK/syntax-trees/bundle/cpXY
#   build_syntax_trees.sh grammars      each grammar of $GRAMMARS, once per Linux, into $WORK/syntax-trees/bundle
#   build_syntax_trees.sh check         reads a line with every grammar built, in this image's CPython
#
# $GRAMMARS has a line for each: the name after tree-sitter-, the version, the SHA-256 of its sdist on
# PyPI, its crate's name on crates.io and that crate's SHA-256.
#
# Each is built from its sdist on PyPI, a grammar with its C from the crate of the same release. Both are
# fetched from the registry's own record of the release and checked against a digest before anything of
# them runs, with a setuptools checked the same way. (pip's own download would first prepare the sdist's
# metadata, running its build file with whatever setuptools it picked.)
# The tree-sitter binding is C only. The Alpine images carry no compiler, so one is added there; the
# Debian ones do. The images' Pythons are built with their debug information switched on, which each
# binding then inherits: it is stripped again, and is most of what an archive would otherwise hold.
# The grammars' sdists leave things out: the headers in five of the ten, the scanner in two, a file
# shared by both of TypeScript's languages. The crates of the same releases are whole, so a grammar's
# Python binding comes from its sdist and its C from its crate, and the parser, which both carry, has to
# be the same in both. A wheel built for one CPython loads in no other, so the tree-sitter binding is
# built for each; a grammar's is built against the stable ABI and loads in any CPython from 3.11 on,
# which `check` tries in each before anything is packed.
set -eu

WORK=${WORK:-/work}
what=${1:-}
SCRATCH=$WORK/syntax-trees
mkdir -p "$SCRATCH/src" "$SCRATCH/bundle"

if [ "$what" != check ] && ! command -v cc >/dev/null 2>&1 && command -v apk >/dev/null 2>&1; then
    apk add --no-cache gcc musl-dev binutils >/dev/null
fi
if [ "$what" != check ]; then
    printf 'setuptools==%s --hash=sha256:%s\n' "$SETUPTOOLS" "$SETUPTOOLS_SHA256" > "$SCRATCH/requirements"
    pip install --quiet --no-deps --require-hashes -r "$SCRATCH/requirements"
fi

# $1 the project, $2 its version, $3 the file's name, $4 the file's SHA-256: fetched once, a .crate from
# crates.io and an sdist from where PyPI's record of the release names, into a part file that takes the
# final name only once whole (a transfer that stops short leaves nothing to be taken for the file next
# time: the body is read in one go, which a short one makes fail), and checked each time.
fetch() {
    [ -f "$SCRATCH/src/$3" ] || python - "$1" "$2" "$SCRATCH/src/$3" <<'PY'
import json
import os
import sys
import urllib.request

name, version, target = sys.argv[1:4]
if target.endswith(".crate"):
    url = f"https://static.crates.io/crates/{name}/{name}-{version}.crate"
else:
    with urllib.request.urlopen(f"https://pypi.org/pypi/{name}/{version}/json", timeout=60) as reply:
        release = json.load(reply)
    url = next(item["url"] for item in release["urls"] if item["packagetype"] == "sdist")
with urllib.request.urlopen(url, timeout=60) as reply:
    body = reply.read()
with open(target + ".part", "wb") as out:
    out.write(body)
os.replace(target + ".part", target)
PY
    echo "$4  $SCRATCH/src/$3" | sha256sum -c -
}

# $1 the sdist's directory name, $2 a crate's when its C is to come from there: built from the unpacked
# sdist, in a fresh folder, with the pinned setuptools.
build() {
    rm -rf "$SCRATCH/build"
    mkdir -p "$SCRATCH/build" "$SCRATCH/wheels"
    tar -xzf "$SCRATCH/src/$1.tar.gz" -C "$SCRATCH/build"
    if [ -n "${2:-}" ]; then
        tar -xzf "$SCRATCH/src/$2.crate" -C "$SCRATCH/build"
        (cd "$SCRATCH/build/$1" && find . -name parser.c) > "$SCRATCH/parsers"
        [ -s "$SCRATCH/parsers" ] || { echo "$1 has no parser" >&2; exit 1; }
        while read -r parser; do
            cmp "$SCRATCH/build/$1/$parser" "$SCRATCH/build/$2/$parser"
        done < "$SCRATCH/parsers"
        for part in src common typescript tsx; do
            [ ! -d "$SCRATCH/build/$2/$part" ] || cp -R "$SCRATCH/build/$2/$part" "$SCRATCH/build/$1/"
        done
    fi
    pip wheel --quiet --no-deps --no-build-isolation --wheel-dir "$SCRATCH/wheels" "$SCRATCH/build/$1" </dev/null
}

# $1 a wheel, $2 where it goes: unpacked, and what it holds of debug information stripped.
unpack() {
    python -m zipfile -e "$1" "$2"
    find "$2" -name '*.so' -exec strip --strip-unneeded '{}' +
}

case "$what" in
tree-sitter)
    fetch tree-sitter "$TREE_SITTER" "tree_sitter-$TREE_SITTER.tar.gz" "$TREE_SITTER_SHA256"
    build "tree_sitter-$TREE_SITTER"
    tag="cp$(python -c 'import sys; print("%d%d" % sys.version_info[:2])')"
    rm -rf "$SCRATCH/bundle/$tag"
    unpack "$SCRATCH/wheels/tree_sitter-$TREE_SITTER-$tag-"*.whl "$SCRATCH/bundle/$tag"
    ;;
grammars)
    # From a file, not a pipe: a grammar that fails must end the script, and a pipe's loop is a shell of its own.
    printf '%s\n' "$GRAMMARS" | sed '/^[[:space:]]*$/d' > "$SCRATCH/grammars"
    while read -r name version digest crate crate_digest; do
        package="tree_sitter_$(echo "$name" | tr - _)"
        fetch "tree-sitter-$name" "$version" "$package-$version.tar.gz" "$digest"
        fetch "$crate" "$version" "$crate-$version.crate" "$crate_digest"
        build "$package-$version" "$crate-$version"
        wheel=$(ls "$SCRATCH/wheels/$package-$version-"*"-abi3-"*.whl 2>/dev/null) \
            || { echo "$package is not built against the stable ABI: $(ls "$SCRATCH/wheels")" >&2; exit 1; }
        rm -rf "$SCRATCH/bundle/$package" "$SCRATCH/bundle/$package-"*.dist-info
        unpack "$wheel" "$SCRATCH/bundle"
        [ -n "$(find "$SCRATCH/bundle/$package-$version.dist-info" -name 'LICENSE*')" ] \
            || { echo "$package carries no licence" >&2; exit 1; }
    done < "$SCRATCH/grammars"
    ;;
check)
    # A grammar the binding does not take, or one built for a later Python, shows here and not on a phone.
    # The names come from $GRAMMARS, so one that is missing from the bundle fails as well.
    python -I - "$SCRATCH/bundle" $(printf '%s\n' "$GRAMMARS" | sed '/^[[:space:]]*$/d; s/ .*//') <<'PY'
import importlib
import pathlib
import sys

bundle = pathlib.Path(sys.argv[1])
sys.path[:0] = [str(bundle / f"cp{sys.version_info[0]}{sys.version_info[1]}"), str(bundle)]
import tree_sitter  # noqa: E402

if not sys.argv[2:]:
    sys.exit("no grammar is named")
for name in [f"tree_sitter_{each.replace('-', '_')}" for each in sys.argv[2:]]:
    module = importlib.import_module(name)
    # TypeScript's package holds two languages, and names them.
    languages = [each for each in dir(module) if each == "language" or each.startswith("language_")]
    if not languages:
        sys.exit(f"{name} names no language")
    for language in languages:
        parser = tree_sitter.Parser(tree_sitter.Language(getattr(module, language)()))
        if parser.parse(b"x\n").root_node.end_byte == 0:
            sys.exit(f"{name}.{language} reads nothing")
        print(f"{name}.{language}")
PY
    ;;
*)
    echo "usage: $0 tree-sitter | grammars | check" >&2
    exit 2
    ;;
esac
