#!/bin/bash
# andcode-mcp-lazy SERVER.py: run a built-in AndCode MCP server only once a tool is called.
#
# Every agent starts every registered MCP server for every chat, and each built-in server is its own
# python3 interpreter, so a phone pays for about seven interpreters per chat even when most of their
# tools are never used. This stand-in answers the start of the conversation itself, from a cache
# keyed by the checksum of the server's scripts: `initialize`, `tools/list` and `ping`, and the calls
# the servers don't support (`prompts/list`, `resources/list`, `resources/templates/list`, and
# `server/discover`, which OpenCode sends before `initialize`). The first other request (normally the
# first tools/call) replaces this shell with the real server, which gets that request first and then
# reads the client's stdin as usual, so after the hand-off nothing sits between the agent and the
# server.
#
# Adapted from mcp-later by Jason Miller (MIT; https://github.com/developit/mcp-later, see
# THIRD_PARTY_NOTICES.md). Differences: a cache keyed by the scripts' checksum instead of a time to
# live; the client's own protocol version and id put into the cached answer; no awk per message;
# and `exec` into the server instead of a proxy loop of two `cat`s, so nothing stays in between.

set -u

SERVER="${1:-}"
if [ -z "$SERVER" ] || [ ! -f "$SERVER" ]; then
  echo "usage: andcode-mcp-lazy SERVER.py" >&2
  exit 2
fi
PYTHON="${ANDCODE_MCP_PYTHON:-python3}"
CACHE_DIR="${ANDCODE_MCP_LAZY_CACHE:-${HOME:-/root}/.cache/and-code/mcp-lazy}"
INIT_ID='"__andcode_init__"'
TOOLS_ID='"__andcode_tools__"'
PV_MARK='__ANDCODE_PV__'

# Runs the server with `first` (a file holding the request that needs it, or nothing) as its first
# input line, then the client's stdin. runpy keeps __file__ and __main__ as when run directly; -I keeps
# the project folder (and a json.py planted in it) off the server's import path.
REPLAY='import os, runpy, sys
script, first = sys.argv[1], sys.argv[2]
head = []
if first:
    with open(first, encoding="utf-8") as handle:
        head = handle.readlines()
    os.unlink(first)
class Lines:
    def __init__(self, head, rest):
        self.head, self.rest = head, rest
    def __iter__(self):
        while self.head:
            yield self.head.pop(0)
        yield from self.rest
    def readline(self, *args):
        return self.head.pop(0) if self.head else self.rest.readline(*args)
    def __getattr__(self, name):
        return getattr(self.rest, name)
sys.stdin = Lines(head, sys.stdin)
sys.argv = [script]
runpy.run_path(script, run_name="__main__")'

handoff() {
  local first=""
  if [ -n "${1:-}" ]; then
    first="$(mktemp "${TMPDIR:-/tmp}/andcode-mcp-lazy.XXXXXX")" || first=""
    if [ -n "$first" ]; then
      chmod 600 "$first"
      printf '%s\n' "$1" >"$first"
    fi
  fi
  exec "$PYTHON" -I -c "$REPLAY" "$SERVER" "$first"
}

# One key per version of the scripts: a new app version installs new scripts and so a new cache. The
# key covers every andcode-*.py beside the server, since a server can load its tools from modules
# there (and-code-files does), so an update that changes only such a module also asks again.
read -r SUM SIZE _ < <(cat "$SERVER" "${SERVER%/*}"/andcode-*.py 2>/dev/null | cksum) || true
NAME="${SERVER##*/}"
KEY="$CACHE_DIR/${NAME%.py}-${SUM:-0}-${SIZE:-0}"

# Asks the real server once for its initialize and tools/list answers and keeps them.
warm() {
  local probe list out init tools line tmp
  probe='{"jsonrpc":"2.0","id":'"$INIT_ID"',"method":"initialize","params":{"protocolVersion":"'"$PV_MARK"'","capabilities":{},"clientInfo":{"name":"andcode-mcp-lazy","version":"1"}}}'
  list='{"jsonrpc":"2.0","id":'"$TOOLS_ID"',"method":"tools/list","params":{}}'
  if command -v timeout >/dev/null 2>&1; then
    out="$(printf '%s\n%s\n' "$probe" "$list" | timeout 60 "$PYTHON" -I "$SERVER" 2>/dev/null)"
  else
    out="$(printf '%s\n%s\n' "$probe" "$list" | "$PYTHON" -I "$SERVER" 2>/dev/null)"
  fi
  init=""
  tools=""
  while IFS= read -r line; do
    case "$line" in
      *"$INIT_ID"*'"result"'*) init="$line" ;;
      *"$TOOLS_ID"*'"result"'*) tools="$line" ;;
    esac
  done <<<"$out"
  [ -n "$init" ] && [ -n "$tools" ] || return 1
  mkdir -p "$CACHE_DIR" 2>/dev/null || return 1
  tmp="$KEY.$$"
  printf '%s\n' "$init" >"$tmp.init" && mv -f "$tmp.init" "$KEY.init" || return 1
  printf '%s\n' "$tools" >"$tmp.tools" && mv -f "$tmp.tools" "$KEY.tools" || return 1
}

# Prints a cached answer with the client's id (and protocol version) in place of the probe's.
serve() {
  local file="$1" mark="$2" id="$3" pv="${4:-}" answer
  IFS= read -r answer <"$file" || return 1
  answer="${answer/"$mark"/"$id"}"
  [ -n "$pv" ] && answer="${answer/"$PV_MARK"/"$pv"}"
  printf '%s\n' "$answer"
}

ID_RE='"id"[[:space:]]*:[[:space:]]*(-?[0-9]+|"[A-Za-z0-9_.:-]*")'
METHOD_RE='"method"[[:space:]]*:[[:space:]]*"([^"\\]*)"'
PV_RE='"protocolVersion"[[:space:]]*:[[:space:]]*"([A-Za-z0-9._-]+)"'

# How many times $2 occurs in $1.
count() {
  local rest="$1" n=0
  while [[ "$rest" == *"$2"* ]]; do
    rest="${rest#*"$2"}"
    n=$((n + 1))
  done
  echo "$n"
}

while IFS= read -r line || [ -n "$line" ]; do
  [ -z "${line//[[:space:]]/}" ] && continue
  # Anything this can't read with certainty goes to the real server, which knows the protocol.
  [ "$(count "$line" '"method"')" = 1 ] && [[ "$line" =~ $METHOD_RE ]] || handoff "$line"
  method="${BASH_REMATCH[1]}"
  ids="$(count "$line" '"id"')"
  if [ "$ids" = 0 ]; then
    # A notification (initialized, cancelled, ...): nothing to answer before the server runs.
    continue
  fi
  [ "$ids" = 1 ] && [[ "$line" =~ $ID_RE ]] || handoff "$line"
  id="${BASH_REMATCH[1]}"
  case "$method" in
    initialize)
      [[ "$line" =~ $PV_RE ]] || handoff "$line"
      pv="${BASH_REMATCH[1]}"
      if [ ! -s "$KEY.init" ] || [ ! -s "$KEY.tools" ]; then
        warm || handoff "$line"
      fi
      serve "$KEY.init" "$INIT_ID" "$id" "$pv" || handoff "$line"
      ;;
    tools/list)
      [ -s "$KEY.tools" ] || handoff "$line"
      serve "$KEY.tools" "$TOOLS_ID" "$id" || handoff "$line"
      ;;
    ping)
      printf '{"jsonrpc":"2.0","id":%s,"result":{}}\n' "$id"
      ;;
    # server/discover: OpenCode sends it as a probe, the first request of every connection, before
    # initialize, and no built-in server has it. Handed over, it started the server on every
    # connection, which is what this stand-in is here to spare.
    prompts/list | resources/list | resources/templates/list | server/discover)
      printf '{"jsonrpc":"2.0","id":%s,"error":{"code":-32601,"message":"method not found: %s"}}\n' "$id" "$method"
      ;;
    *)
      handoff "$line"
      ;;
  esac
done
exit 0
