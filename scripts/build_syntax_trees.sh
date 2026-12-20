#!/bin/sh
# Builds one of the Python packages the files server reads Kotlin with, for the Linux it runs in: inside
# the official python images of the two guests AndCode sets up (python:3.N-alpine3.22, python:3.N-bookworm),
# which carry Python's headers. Run by .github/workflows/file-tools-deps.yml, which pins every version
# and digest; nothing here picks one.
#
#   build_syntax_trees.sh tree-sitter   the binding, for this image's CPython, into $WORK/syntax-trees/bundle/cpXY
#   build_syntax_trees.sh grammar       the Kotlin grammar, once per Linux, into $WORK/syntax-trees/bundle
#
# Each is built from its sdist on PyPI, fetched from PyPI's own record of the release and checked
# against a digest before anything of it runs, with a setuptools checked the same way. (pip's own
# download would first prepare the sdist's metadata, running its build file with whatever setuptools
# it picked.)
# The tree-sitter binding is C only. The Alpine images carry no compiler, so one is added there; the
# Debian ones do. The images' Pythons are built with their debug information switched on, which each
# binding then inherits: it is stripped again, and is most of what an archive would otherwise hold.
# The grammar's binding is written against two tree-sitter core headers the sdist does not carry and
# the current ones no longer match (ts_builtin_sym_end and TSSymbolMetadata were dropped), so those
# come from tree-sitter v0.22.6, by digest. A wheel built for one CPython loads in no other, so the
# binding is built for each; the grammar's is built against the stable ABI and loads in any CPython
# from 3.9 on, which is checked before it is packed.
set -eu

WORK=${WORK:-/work}
what=${1:-}
SCRATCH=$WORK/syntax-trees
mkdir -p "$SCRATCH/src" "$SCRATCH/bundle"

if ! command -v cc >/dev/null 2>&1 && command -v apk >/dev/null 2>&1; then
    apk add --no-cache gcc musl-dev binutils >/dev/null
fi
printf 'setuptools==%s --hash=sha256:%s\n' "$SETUPTOOLS" "$SETUPTOOLS_SHA256" > "$SCRATCH/requirements"
pip install --quiet --no-deps --require-hashes -r "$SCRATCH/requirements"

# $1 the project on PyPI, $2 its version, $3 the sdist's file name, $4 the sdist's SHA-256: fetched
# once from where PyPI's record of the release names, into a part file that takes the final name only
# once whole (a transfer that stops short leaves nothing to be taken for the sdist next time: the body
# is read in one go, which a short one makes fail), and checked each time.
fetch() {
    [ -f "$SCRATCH/src/$3" ] || python - "$1" "$2" "$SCRATCH/src/$3" <<'PY'
import json
import os
import sys
import urllib.request

name, version, target = sys.argv[1:4]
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

# $1 the sdist's directory name: built from the unpacked sdist, in a fresh folder, with the pinned setuptools.
build() {
    rm -rf "$SCRATCH/build"
    mkdir -p "$SCRATCH/build" "$SCRATCH/wheels"
    tar -xzf "$SCRATCH/src/$1.tar.gz" -C "$SCRATCH/build"
    pip wheel --quiet --no-deps --no-build-isolation --wheel-dir "$SCRATCH/wheels" "$SCRATCH/build/$1"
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
grammar)
    fetch tree-sitter-kotlin "$TREE_SITTER_KOTLIN" "tree_sitter_kotlin-$TREE_SITTER_KOTLIN.tar.gz" "$TREE_SITTER_KOTLIN_SHA256"
    # The two headers, by digest: a changed header could change what the grammar's binding compiles to.
    mkdir -p "$SCRATCH/headers/tree_sitter"
    for header in lib/src/parser.h lib/include/tree_sitter/api.h; do
        # Taken afresh every time, so one that arrived short only fails its checksum and is replaced.
        python - "$TREE_SITTER_HEADERS_URL/$header" "$SCRATCH/headers/tree_sitter/$(basename "$header")" <<'PY'
import sys
import urllib.request

with urllib.request.urlopen(sys.argv[1], timeout=60) as reply:
    body = reply.read()
with open(sys.argv[2], "wb") as out:
    out.write(body)
PY
    done
    printf '%s\n' "$TREE_SITTER_HEADERS_SHA256" | sed '/^[[:space:]]*$/d' > "$SCRATCH/headers/tree_sitter/sha256"
    (cd "$SCRATCH/headers/tree_sitter" && sha256sum -c sha256)
    CFLAGS="-I$SCRATCH/headers" build "tree_sitter_kotlin-$TREE_SITTER_KOTLIN"
    wheel=$(ls "$SCRATCH/wheels/tree_sitter_kotlin-$TREE_SITTER_KOTLIN-"*"-abi3-"*.whl 2>/dev/null) \
        || { echo "the grammar's wheel is not built against the stable ABI: $(ls "$SCRATCH/wheels")" >&2; exit 1; }
    rm -rf "$SCRATCH/bundle/tree_sitter_kotlin" "$SCRATCH/bundle/tree_sitter_kotlin-$TREE_SITTER_KOTLIN.dist-info"
    unpack "$wheel" "$SCRATCH/bundle"
    ;;
*)
    echo "usage: $0 tree-sitter | grammar" >&2
    exit 2
    ;;
esac
