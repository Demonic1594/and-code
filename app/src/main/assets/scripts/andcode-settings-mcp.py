#!/usr/bin/env python3
"""AndCode guest settings MCP server (stdlib only).

Lets an agent inspect and change the AndCode app's own settings, and manage the MCP servers
registered with every agent:

- Agents run inside the app's embedded Linux guest, where the app's settings live in private
  encrypted preferences and are unreachable.
- This server routes every call through a request/response file bridge in a private folder
  (``/root/.local/share/and-code/settings-bridge``). The app polls ``pending/``, validates and applies the
  operation against its real settings store, and writes the reply into ``responses/``.

Security-sensitive settings (permission auto-approval, browser control, analytics) and settings
that need an on-device permission flow are listed but read-only: only the user can change them in
the app. Secret values (API keys) are write-only; reads only say whether one is set.

Speaks MCP over stdio (newline-delimited JSON-RPC) with no third-party deps so it runs on the
bare runtime rootfs python3.
"""

import json
import sys
from pathlib import Path

# The shared bridge module is installed next to this script; -I leaves the script's folder off sys.path.
sys.path.insert(0, str(Path(__file__).resolve().parent))
import andcode_bridge  # noqa: E402

BRIDGE_ROOT = andcode_bridge.bridge_dir("settings")
PENDING_DIR = BRIDGE_ROOT / "pending"
RESPONSES_DIR = BRIDGE_ROOT / "responses"

# Keep in step with AgentSettingsBridge.REQUEST_EXPIRES_AFTER_MILLIS on the app side.
RESPONSE_TIMEOUT_S = 90
POLL_INTERVAL_S = 0.3


BridgeError = andcode_bridge.BridgeError


def _call(op: str, args: dict) -> str:
    """Writes a request for the AndCode app and waits for its reply."""
    data = andcode_bridge.request(PENDING_DIR, RESPONSES_DIR, op, args, RESPONSE_TIMEOUT_S, POLL_INTERVAL_S)
    return json.dumps(data, ensure_ascii=False, indent=2)


def _tool(name: str, description: str, properties: dict, required: list = None) -> dict:
    schema = {"type": "object", "properties": properties}
    if required:
        schema["required"] = required
    return {"name": name, "description": description, "inputSchema": schema}


KEY = {"type": "string", "description": "Setting key from settings_list."}
AGENTS = {
    "type": "array",
    "items": {"type": "string", "enum": ["opencode", "claude", "antigravity"]},
    "description": "Agents to apply to. Defaults to all three.",
}

# name -> (bridge op, tool definition)
TOOL_TABLE = {
    "settings_list": (
        "list",
        _tool(
            "settings_list",
            "List the AndCode app settings with type, allowed values, current value and default, or read one with key. "
            "Entries with writable=false can only be changed by the user in the app.",
            {
                "category": {"type": "string", "description": "Optional category filter, e.g. appearance, chat, voice, model."},
                "key": {"type": "string", "description": "Read just this setting."},
            },
        ),
    ),
    "settings_set": (
        "set",
        _tool(
            "settings_set",
            "Change settings. key + value changes one (null clears a nullable one); values changes several at once, "
            "all or nothing; key + reset: true restores its default; key + add/remove edits a list setting "
            "(favoriteModelKeys, hiddenModelKeys, pinnedSessionIds) without replacing it.",
            {
                "key": KEY,
                "value": {"description": "New value; must match the type from settings_list."},
                "values": {"type": "object", "description": "Map of setting key to new value; nothing changes if one is invalid or read-only."},
                "reset": {"type": "boolean", "description": "Restore key to its default."},
                "add": {"type": "array", "items": {"type": "string"}, "description": "Items to add to list setting key."},
                "remove": {"type": "array", "items": {"type": "string"}, "description": "Items to remove from list setting key."},
            },
        ),
    ),
    "mcp_servers_list": (
        "mcpList",
        _tool(
            "mcp_servers_list",
            "List the MCP servers registered with the OpenCode, Claude Code and Antigravity agents, "
            "and which agents each one is registered with. Environment values and headers are not shown.",
            {},
        ),
    ),
    "mcp_server_add": (
        "mcpAdd",
        _tool(
            "mcp_server_add",
            "Register an MCP server with the agents' configs (or replace a user-added one of the same name). "
            "Give command (argv array) for a local server or url for a remote one. "
            "Takes effect the next time each agent starts a session. Built-in and-code-* servers cannot be replaced.",
            {
                "name": {"type": "string", "description": "Letters, digits, - and _ only."},
                "command": {
                    "type": "array",
                    "items": {"type": "string"},
                    "description": 'Local server argv, e.g. ["npx", "-y", "pkg"].',
                },
                "url": {"type": "string", "description": "Remote server http(s) URL."},
                "env": {"type": "object", "description": "Environment variables for a local server."},
                "headers": {"type": "object", "description": "HTTP headers for a remote server."},
                "agents": AGENTS,
            },
            ["name"],
        ),
    ),
    "mcp_server_remove": (
        "mcpRemove",
        _tool(
            "mcp_server_remove",
            "Remove a user-added MCP server from the agents' configs. Built-in and-code-* servers cannot be removed.",
            {"name": {"type": "string"}, "agents": AGENTS},
            ["name"],
        ),
    ),
}


def _settings_list(args: dict) -> str:
    if args.get("key"):
        return _call("get", {"key": args["key"]})
    return _call("list", {k: v for k, v in args.items() if k == "category"})


def _settings_set(args: dict) -> str:
    """Routes to the bridge's set, setMany, reset or updateList operation by the arguments given."""
    if "values" in args:
        if any(k in args for k in ("key", "value", "reset", "add", "remove")):
            raise ValueError("values changes several settings on its own; leave out key, value, reset, add and remove")
        return _call("setMany", {"values": args["values"]})
    if not args.get("key"):
        raise ValueError("key is required (or values, to change several settings at once)")
    key = args["key"]
    if args.get("reset") is True:
        return _call("reset", {"key": key})
    if "add" in args or "remove" in args:
        return _call("updateList", {k: v for k, v in args.items() if k in ("key", "add", "remove")})
    if "value" not in args:
        raise ValueError("value is required with key (null clears a nullable setting); or pass reset: true or add/remove")
    return _call("set", {"key": key, "value": args["value"]})


TOOLS = [definition for _, definition in TOOL_TABLE.values()]
HANDLERS = {name: (lambda args, op=op: _call(op, args)) for name, (op, _) in TOOL_TABLE.items()}
HANDLERS["settings_list"] = _settings_list
HANDLERS["settings_set"] = _settings_set
# Earlier names, still answered (not listed) so instructions or habits that use them keep working.
HANDLERS.update(
    {
        "settings_get": lambda args: _call("get", args),
        "settings_set_many": lambda args: _call("setMany", args),
        "settings_reset": lambda args: _call("reset", args),
        "settings_update_list": lambda args: _call("updateList", args),
    }
)


def respond(obj: dict) -> None:
    sys.stdout.write(json.dumps(obj) + "\n")
    sys.stdout.flush()


def main() -> None:
    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        try:
            msg = json.loads(line)
        except json.JSONDecodeError:
            print("and-code-settings: skipped a line that is not JSON", file=sys.stderr, flush=True)
            continue
        if not isinstance(msg, dict):
            # A batch or a bare value. MCP sends one object per line, and an answer to these has no id
            # a client could match, so it is logged and the server keeps serving.
            print("and-code-settings: skipped a line that is not one JSON-RPC object", file=sys.stderr, flush=True)
            continue
        if msg.get("params") is None:
            msg["params"] = {}
        params = msg["params"]
        if not isinstance(params, dict) or not isinstance(params.get("arguments") or {}, dict):
            # Positional params, or arguments that are not an object: refused, not a crash that ends the server.
            if msg.get("id") is not None:
                respond({"jsonrpc": "2.0", "id": msg["id"], "error": {"code": -32602, "message": "invalid params: params and arguments must be JSON objects"}})
            continue
        method = msg.get("method")
        mid = msg.get("id")
        if method == "initialize":
            respond(
                {
                    "jsonrpc": "2.0",
                    "id": mid,
                    "result": {
                        "protocolVersion": msg.get("params", {}).get("protocolVersion", "2024-11-05"),
                        "capabilities": {"tools": {}},
                        "serverInfo": {"name": "and-code-settings", "version": "1.1.0"},
                    },
                }
            )
        elif method in ("notifications/initialized", "initialized"):
            continue
        elif method == "ping":
            respond({"jsonrpc": "2.0", "id": mid, "result": {}})
        elif method == "tools/list":
            respond({"jsonrpc": "2.0", "id": mid, "result": {"tools": TOOLS}})
        elif method == "tools/call":
            params = msg.get("params", {})
            andcode_bridge.note_call(params)
            name = params.get("name")
            args = params.get("arguments", {}) or {}
            handler = HANDLERS.get(name)
            if handler is None:
                respond(
                    {
                        "jsonrpc": "2.0",
                        "id": mid,
                        "result": {
                            "content": [{"type": "text", "text": f"unknown tool: {name}"}],
                            "isError": True,
                        },
                    }
                )
            else:
                try:
                    text = handler(args)
                    respond(
                        {"jsonrpc": "2.0", "id": mid, "result": {"content": [{"type": "text", "text": text}]}}
                    )
                except Exception as exc:  # noqa: BLE001 - report any failure to the agent
                    respond(
                        {
                            "jsonrpc": "2.0",
                            "id": mid,
                            "result": {
                                "content": [{"type": "text", "text": f"{type(exc).__name__}: {exc}"}],
                                "isError": True,
                            },
                        }
                    )
        elif mid is not None:
            respond(
                {
                    "jsonrpc": "2.0",
                    "id": mid,
                    "error": {"code": -32601, "message": f"method not found: {method}"},
                }
            )


if __name__ == "__main__":
    main()
