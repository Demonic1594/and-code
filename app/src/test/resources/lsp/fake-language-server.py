#!/usr/bin/env python3
"""A stand-in language server for FilesLspScriptTest: answers from a JSON file instead of parsing code.

FAKE_LSP_ANSWERS names {"references": [[path, line, character], ...], "definition": [[path, line, character]]},
paths relative to the workspace root and positions 0-based, as LSP has them. Every method received is
appended to FAKE_LSP_LOG, one per line. Like real servers it reports indexing with $/progress and asks the
client for its configuration before it is ready.
"""

import json
import os
import sys
from pathlib import Path

LOG = os.environ.get("FAKE_LSP_LOG")
ANSWERS = json.loads(Path(os.environ["FAKE_LSP_ANSWERS"]).read_text())
root = None
next_id = 1000


def log(text):
    if LOG:
        with open(LOG, "a") as handle:
            handle.write(text + "\n")


def send(message):
    body = json.dumps(message).encode()
    sys.stdout.buffer.write(b"Content-Length: %d\r\n\r\n" % len(body) + body)
    sys.stdout.buffer.flush()


def read():
    length = None
    while True:
        line = sys.stdin.buffer.readline()
        if not line:
            return None
        line = line.strip()
        if not line:
            break
        name, _, value = line.decode().partition(":")
        if name.lower() == "content-length":
            length = int(value)
    return json.loads(sys.stdin.buffer.read(length))


def locations(entries):
    return [
        {
            "uri": Path(root, path).resolve().as_uri(),
            "range": {"start": {"line": line, "character": char}, "end": {"line": line, "character": char + 1}},
        }
        for path, line, char in entries
    ]


while True:
    message = read()
    if message is None:
        break
    method = message.get("method")
    log(method or "response:" + json.dumps(message.get("result")))
    if method == "initialize":
        root = Path(message["params"]["rootUri"][len("file://") :])
        send({"jsonrpc": "2.0", "id": message["id"], "result": {"capabilities": {"referencesProvider": True, "definitionProvider": True}}})
    elif method == "initialized":
        next_id += 1
        send({"jsonrpc": "2.0", "id": next_id, "method": "workspace/configuration", "params": {"items": [{"section": "fake"}]}})
        send({"jsonrpc": "2.0", "method": "$/progress", "params": {"token": "index", "value": {"kind": "begin", "title": "Indexing"}}})
        send({"jsonrpc": "2.0", "method": "$/progress", "params": {"token": "index", "value": {"kind": "end"}}})
    elif method == "textDocument/references":
        include = message["params"]["context"]["includeDeclaration"]
        entries = ANSWERS["references"] if include else ANSWERS["references"][1:]
        send({"jsonrpc": "2.0", "id": message["id"], "result": locations(entries)})
    elif method == "textDocument/definition":
        send({"jsonrpc": "2.0", "id": message["id"], "result": locations(ANSWERS["definition"])})
    elif method == "shutdown":
        send({"jsonrpc": "2.0", "id": message["id"], "result": None})
    elif method == "exit":
        break
    elif "id" in message and method:
        send({"jsonrpc": "2.0", "id": message["id"], "error": {"code": -32601, "message": "not supported"}})
