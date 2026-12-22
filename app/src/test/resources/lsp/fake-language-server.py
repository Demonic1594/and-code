#!/usr/bin/env python3
"""A stand-in language server for FilesLspScriptTest: answers from a JSON file instead of parsing code.

FAKE_LSP_ANSWERS names {"references": [[path, line, character], ...], "definition": [[path, line, character]]},
paths relative to the workspace root and positions 0-based, as LSP has them. Every method received is
appended to FAKE_LSP_LOG, one per line. Like real servers it reports indexing with $/progress and asks the
client for its configuration before it is ready.

With "load_s" in the answers it acts like typescript-language-server on a big project: the first
references request is answered from the first two references alone, and only then does the server
report that it is loading the project, for load_s seconds; until that ends, references stay partial.
With "hold" as well, it reports the load first and answers the first request only when the load ends.
With "request_progress", it reports each references request's own work under a token of its own just
before answering, as pyright does when the client sends no work-done token. A work-done token the client
sends is logged as "workDoneToken". With "open_loads", the load starts when the first file is opened, as
typescript-language-server's does. With "stuck", the server reports work that begins and never ends.
"by_root" maps a workspace folder's name to answers that replace these for a server started there.
With "log_init", the initializationOptions and CARGO_NET_OFFLINE it was started with are logged as "init:{...}".
With "answer_delay_s", each references answer takes that long to come. With "exit_after" naming a method, the
server exits without a goodbye once it has handled that method. With "hangs_up_after" naming one, it reads nothing
more from then on, logs "hung up", and takes a minute to end.
"""

import json
import os
import sys
import threading
import time
from pathlib import Path

LOG = os.environ.get("FAKE_LSP_LOG")
ANSWERS = json.loads(Path(os.environ["FAKE_LSP_ANSWERS"]).read_text())
root = None
next_id = 1000
OUT = threading.Lock()
loading = {"state": "not started", "held": []}


def log(text):
    if LOG:
        with open(LOG, "a") as handle:
            handle.write(text + "\n")


def send(message):
    body = json.dumps(message).encode()
    with OUT:
        sys.stdout.buffer.write(b"Content-Length: %d\r\n\r\n" % len(body) + body)
        sys.stdout.buffer.flush()


def loaded():
    loading["state"] = "done"
    send({"jsonrpc": "2.0", "method": "$/progress", "params": {"token": "project", "value": {"kind": "end"}}})
    for mid, with_declaration in loading["held"]:
        held = ANSWERS["references"] if with_declaration else ANSWERS["references"][1:]
        send({"jsonrpc": "2.0", "id": mid, "result": locations(held)})


def start_loading():
    loading["state"] = "loading"
    send({"jsonrpc": "2.0", "method": "$/progress", "params": {"token": "project", "value": {"kind": "begin", "title": "Loading"}}})
    timer = threading.Timer(ANSWERS["load_s"], loaded)
    timer.daemon = True
    timer.start()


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
    if isinstance(message.get("params"), dict) and "workDoneToken" in message["params"]:
        log("workDoneToken")
    if method == "initialize":
        root = Path(message["params"]["rootUri"][len("file://") :])
        ANSWERS.update((ANSWERS.get("by_root") or {}).get(root.name, {}))
        if ANSWERS.get("log_init"):
            seen = {"options": message["params"].get("initializationOptions"), "offline": os.environ.get("CARGO_NET_OFFLINE")}
            log("init:" + json.dumps(seen, sort_keys=True))
        send({"jsonrpc": "2.0", "id": message["id"], "result": {"capabilities": {"referencesProvider": True, "definitionProvider": True}}})
    elif method == "initialized":
        next_id += 1
        send({"jsonrpc": "2.0", "id": next_id, "method": "workspace/configuration", "params": {"items": [{"section": "fake"}]}})
        send({"jsonrpc": "2.0", "method": "$/progress", "params": {"token": "index", "value": {"kind": "begin", "title": "Indexing"}}})
        send({"jsonrpc": "2.0", "method": "$/progress", "params": {"token": "index", "value": {"kind": "end"}}})
        if ANSWERS.get("stuck"):
            send({"jsonrpc": "2.0", "method": "$/progress", "params": {"token": "stuck", "value": {"kind": "begin", "title": "Stuck"}}})
    elif method == "textDocument/didOpen":
        if ANSWERS.get("open_loads") and loading["state"] == "not started":
            start_loading()
    elif method == "textDocument/references":
        include = message["params"]["context"]["includeDeclaration"]
        if ANSWERS.get("hold") and loading["state"] != "done":
            if loading["state"] == "not started":
                start_loading()
            loading["held"].append((message["id"], include))
            continue
        entries = ANSWERS["references"]
        if "load_s" in ANSWERS and loading["state"] != "done":
            entries = entries[:2]
        entries = entries if include else entries[1:]
        if ANSWERS.get("request_progress"):
            token = "refs-%d" % message["id"]
            send({"jsonrpc": "2.0", "method": "$/progress", "params": {"token": token, "value": {"kind": "begin", "title": "Finding references"}}})
            send({"jsonrpc": "2.0", "method": "$/progress", "params": {"token": token, "value": {"kind": "end"}}})
        if ANSWERS.get("answer_delay_s"):
            # A server that thinks before it answers, as tsserver does on a project it has to read first.
            time.sleep(ANSWERS["answer_delay_s"])
        send({"jsonrpc": "2.0", "id": message["id"], "result": locations(entries)})
        if "load_s" in ANSWERS and loading["state"] == "not started":
            start_loading()
    elif method == "textDocument/definition":
        send({"jsonrpc": "2.0", "id": message["id"], "result": locations(ANSWERS["definition"])})
    elif method == "shutdown":
        send({"jsonrpc": "2.0", "id": message["id"], "result": None})
    elif method == "exit":
        break
    elif "id" in message and method:
        send({"jsonrpc": "2.0", "id": message["id"], "error": {"code": -32601, "message": "not supported"}})
    if ANSWERS.get("exit_after") and ANSWERS["exit_after"] == method:
        # The way a server goes that runs out of memory: no goodbye, its output just ends.
        os._exit(0)
    if ANSWERS.get("hangs_up_after") and ANSWERS["hangs_up_after"] == method:
        os.close(0)
        log("hung up")
        time.sleep(60)
        os._exit(0)
