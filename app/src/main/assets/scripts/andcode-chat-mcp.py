#!/usr/bin/env python3
"""AndCode guest chat MCP server (stdlib only).

Gives every agent one tool, ``andcode_message_user``, to tell the user something while it keeps
working: a decision, a blocker, a milestone, a link. Without it an agent can only reach the user by
ending its turn.

The server itself delivers nothing. Every agent AndCode runs (OpenCode, Claude Code, Codex,
Antigravity) streams its tool calls to the app, and the app shows this call's ``message`` in the
chat as the agent's own text, where it was sent, and posts it as a notification while AndCode is in
the background. So the call only has to succeed, and it returns at once: the turn goes on.

Speaks MCP over stdio (newline-delimited JSON-RPC) with no third-party deps so it runs on the bare
runtime rootfs python3.
"""

import json
import sys

TOOL_NAME = "andcode_message_user"
MAX_MESSAGE_CHARS = 4000

TOOLS = [
    {
        "name": TOOL_NAME,
        "description": (
            "Send the user a message now and keep working; your turn does not end. It shows in the"
            " chat where you send it and, while AndCode is in the background, as a phone notification."
            " Use it for what the user would want to hear before the turn ends: a decision you made,"
            " a blocker or a question you will work around for now, a milestone (a PR opened, a"
            " build passing), or a link to look at. Keep it short and specific (file and line, PR"
            " number). Do not use it for filler ('running tests...') or for your final answer, which"
            " stays your last message. The user cannot reply until the turn ends."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "message": {
                    "type": "string",
                    "description": f"What to tell the user, in Markdown. At most {MAX_MESSAGE_CHARS} characters.",
                },
            },
            "required": ["message"],
        },
        # Codex asks before an MCP call unless the tool is read-only; this one changes nothing.
        "annotations": {
            "title": "Message the user",
            "readOnlyHint": True,
            "destructiveHint": False,
            "idempotentHint": False,
            "openWorldHint": False,
        },
    },
]

# Claude Code defers MCP tools behind its tool search by default while its own Read, Edit and Bash stay
# loaded, so a deferred tool is one the model has to go looking for. These few load upfront there too
# (about 4k tokens across the built-in servers); every other tool stays findable through the search.
ALWAYS_LOAD = {"andcode_message_user"}
for _tool in TOOLS:
    if _tool["name"] in ALWAYS_LOAD:
        _tool["_meta"] = {"anthropic/alwaysLoad": True}


def message_user(args: dict) -> str:
    message = args.get("message")
    if not isinstance(message, str) or not message.strip():
        raise ValueError("message must be a non-empty string")
    if len(message) > MAX_MESSAGE_CHARS:
        raise ValueError(f"message is {len(message)} characters; keep it to {MAX_MESSAGE_CHARS}")
    return "Sent. The user sees it in the chat (and as a notification if AndCode is in the background). Carry on with the task."


HANDLERS = {TOOL_NAME: message_user}


def respond(obj: dict) -> None:
    sys.stdout.write(json.dumps(obj) + "\n")
    sys.stdout.flush()


def tool_result(mid, text: str, is_error: bool = False) -> None:
    result = {"content": [{"type": "text", "text": text}]}
    if is_error:
        result["isError"] = True
    respond({"jsonrpc": "2.0", "id": mid, "result": result})


def handle(msg: dict) -> None:
    method = msg.get("method")
    mid = msg.get("id")
    if method == "initialize":
        respond(
            {
                "jsonrpc": "2.0",
                "id": mid,
                "result": {
                    "protocolVersion": (msg.get("params") or {}).get("protocolVersion", "2024-11-05"),
                    "capabilities": {"tools": {}},
                    "serverInfo": {"name": "and-code-chat", "version": "1.0.0"},
                },
            }
        )
    elif method in ("notifications/initialized", "initialized") or mid is None:
        return
    elif method == "ping":
        respond({"jsonrpc": "2.0", "id": mid, "result": {}})
    elif method == "tools/list":
        respond({"jsonrpc": "2.0", "id": mid, "result": {"tools": TOOLS}})
    elif method == "tools/call":
        params = msg.get("params") or {}
        name = params.get("name")
        handler = HANDLERS.get(name)
        if handler is None:
            tool_result(mid, f"unknown tool: {name}", is_error=True)
            return
        try:
            tool_result(mid, handler(params.get("arguments") or {}))
        except Exception as exc:  # noqa: BLE001 - report any failure to the agent
            tool_result(mid, f"{type(exc).__name__}: {exc}", is_error=True)
    else:
        respond({"jsonrpc": "2.0", "id": mid, "error": {"code": -32601, "message": f"method not found: {method}"}})


def main() -> None:
    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        try:
            msg = json.loads(line)
        except json.JSONDecodeError:
            print("and-code-chat: skipped a line that is not JSON", file=sys.stderr, flush=True)
            continue
        if not isinstance(msg, dict):
            # A batch or a bare value. MCP sends one object per line, and an answer to these has no id
            # a client could match, so it is logged and the server keeps serving.
            print("and-code-chat: skipped a line that is not one JSON-RPC object", file=sys.stderr, flush=True)
            continue
        if msg.get("params") is None:
            msg["params"] = {}
        params = msg["params"]
        if not isinstance(params, dict) or not isinstance(params.get("arguments") or {}, dict):
            # Positional params, or arguments that are not an object: refused, not a crash that ends the server.
            if msg.get("id") is not None:
                respond({"jsonrpc": "2.0", "id": msg["id"], "error": {"code": -32602, "message": "invalid params: params and arguments must be JSON objects"}})
            continue
        if isinstance(msg, dict):
            handle(msg)


if __name__ == "__main__":
    main()
