#!/usr/bin/env python3
"""AndCode guest schedule MCP server (stdlib only).

Bridges the agent to the schedule settings of the AndCode Android app:

- Agents run inside the app's embedded Linux guest, where the schedule store is
  unreachable: it lives in the app's private encrypted preferences.
- This server routes every ``schedule_*`` call through a request/response file
  bridge in a private folder (``/root/.local/share/and-code/schedule-bridge``). The app
  polls the ``pending/`` directory, executes the operation against its real
  schedule repository and alarm manager, and drops the reply into ``responses/``.

The tool surface mirrors what the schedules screen offers: list (one schedule, or
run history), create, edit (turning one on or off too), delete and run-now.

The app runs these without asking the user first, so it tells them afterwards:
a new schedule, a change to what or when one runs, and turning one on each post
an Android notification (with a warning when the runs will not ask for approval)
and mark the schedule in the Schedules screen; deleting posts a quieter notice.
Replies to those calls carry ``userNotified``.

Speaks MCP over stdio (newline-delimited JSON-RPC) with no third-party deps so
it runs on the bare runtime rootfs python3.
"""

import json
import sys
from pathlib import Path

# The shared bridge module is installed next to this script; -I leaves the script's folder off sys.path.
sys.path.insert(0, str(Path(__file__).resolve().parent))
import andcode_bridge  # noqa: E402

BRIDGE_ROOT = andcode_bridge.bridge_dir("schedule")
PENDING_DIR = BRIDGE_ROOT / "pending"
RESPONSES_DIR = BRIDGE_ROOT / "responses"

RESPONSE_TIMEOUT_S = 90
POLL_INTERVAL_S = 0.3


BridgeError = andcode_bridge.BridgeError


def _call(op: str, args: dict) -> str:
    """Writes a request for the AndCode app and waits for its reply."""
    data = andcode_bridge.request(PENDING_DIR, RESPONSES_DIR, op, args, RESPONSE_TIMEOUT_S, POLL_INTERVAL_S)
    return json.dumps(data, ensure_ascii=False, indent=2)


def tool_list(args: dict) -> str:
    """All schedules; one with its run history (scheduleId); or run history alone (runs: true)."""
    schedule_id = args.get("scheduleId")
    if args.get("runs") is True:
        return _call("runs", {"scheduleId": schedule_id} if schedule_id else {})
    if schedule_id:
        return _call("get", {"scheduleId": schedule_id})
    return _call("list", {})


def tool_get(args: dict) -> str:
    return _call("get", args)


def tool_runs(args: dict) -> str:
    return _call("runs", args)


def tool_create(args: dict) -> str:
    return _call("create", args)


def tool_update(args: dict) -> str:
    # Turning a schedule on or off alone keeps the bridge's own operation for it, as schedule_set_enabled did.
    if set(args) == {"scheduleId", "enabled"} and isinstance(args["enabled"], bool):
        return _call("setEnabled", args)
    return _call("update", args)


def tool_delete(args: dict) -> str:
    return _call("delete", args)


def tool_set_enabled(args: dict) -> str:
    return _call("setEnabled", args)


def tool_run_now(args: dict) -> str:
    return _call("runNow", args)


SCHEDULE_PROPERTIES = {
    "name": {"type": "string", "description": "Display name; when blank the prompt's first line is used."},
    "runtimeId": {
        "type": "string",
        "description": "Runtime target (agent) the schedule runs on, e.g. 'local' or a Claude/Antigravity id.",
    },
    "workspacePath": {"type": "string", "description": "Working directory for the session, e.g. /workspace/foo."},
    "providerId": {
        "type": "string",
        "description": "Provider of modelId, matching the target: claude-code, openai (Codex), antigravity, or an OpenCode provider. Omit for the default.",
    },
    "modelId": {"type": "string"},
    "agentId": {"type": "string", "description": "OpenCode sub-agent name (build, plan, ...)."},
    "prompt": {"type": "string", "description": "Prompt the schedule sends to the agent."},
    "cron": {
        "type": "string",
        "description": "Five-field cron (minute hour day-of-month month day-of-week), e.g. '0 9 * * *'. Exactly one of cron/oneTimeAt.",
    },
    "oneTimeAt": {"type": "integer", "description": "Epoch millis for a single run. Exactly one of cron/oneTimeAt."},
    "enabled": {"type": "boolean"},
    "autoAcceptPermissions": {
        "type": "boolean",
        "description": "Leave it out to follow the app's auto-approve setting. true is refused: only the user turns auto-approval on, in the app's Schedules screen. false makes the schedule always ask. A schedule the user set to auto-approve cannot have its prompt, folder, runtime, model or agent changed from here unless the same request sets this to false (null is not enough).",
    },
}

# The app makes these changes without asking the user, so it tells them afterwards; agents must not
# describe a change as unseen.
USER_NOTICE = (
    " The user is told through an Android notification and an \"added/changed by an agent\" marker on the"
    " schedule in the Schedules screen, with a warning when its runs will not ask for approval"
    " (auto-approval, or a runtime in full-access mode) and a softer one when edits and commands run"
    " unasked (accept-edits mode); the reply's userNotified says whether this call told them."
)

TOOLS = [
    {
        "name": "schedule_list",
        "description": (
            "List all schedules with their run settings and next fire time. With scheduleId, that schedule and its "
            "run history; with runs: true, run history alone (of every schedule, or of scheduleId)."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "scheduleId": {"type": "string"},
                "runs": {"type": "boolean", "description": "Return run history instead of schedules."},
            },
        },
    },
    {
        "name": "schedule_create",
        "description": (
            "Create a schedule. Provide exactly one of cron (recurring) or oneTimeAt (single run). "
            "Every new schedule is told to the user." + USER_NOTICE
        ),
        "inputSchema": {
            "type": "object",
            "properties": SCHEDULE_PROPERTIES,
            "required": ["runtimeId", "prompt"],
        },
    },
    {
        "name": "schedule_update",
        "description": (
            "Update fields of an existing schedule, or turn it on or off with just scheduleId and enabled. Omitting a "
            "field keeps its current value; explicit null clears providerId/modelId/agentId but keeps workspacePath. "
            "A change to what runs or when (prompt, runtime, folder, provider, model, agent, cron/oneTimeAt), "
            "turning it on, or leaving its approvals to an app setting that approves them is told to the user;"
            " renaming or turning it off is not." + USER_NOTICE
        ),
        "inputSchema": {
            "type": "object",
            "properties": {"scheduleId": {"type": "string"}, **SCHEDULE_PROPERTIES},
            "required": ["scheduleId"],
        },
    },
    {
        "name": "schedule_delete",
        "description": (
            "Delete a schedule and its run history. The user gets a quiet notification naming it when"
            " notifications are on; the reply's userNotified says whether it was shown."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {"scheduleId": {"type": "string"}},
            "required": ["scheduleId"],
        },
    },
    {
        "name": "schedule_run_now",
        "description": "Run a schedule immediately, outside of its cron timing.",
        "inputSchema": {
            "type": "object",
            "properties": {"scheduleId": {"type": "string"}},
            "required": ["scheduleId"],
        },
    },
]

HANDLERS = {
    "schedule_list": tool_list,
    "schedule_create": tool_create,
    "schedule_update": tool_update,
    "schedule_delete": tool_delete,
    "schedule_run_now": tool_run_now,
    # Earlier names, still answered (not listed) so instructions or habits that use them keep working.
    "schedule_get": tool_get,
    "schedule_runs": tool_runs,
    "schedule_set_enabled": tool_set_enabled,
}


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
            print("and-code-schedule: skipped a line that is not JSON", file=sys.stderr, flush=True)
            continue
        if not isinstance(msg, dict):
            # A batch or a bare value. MCP sends one object per line, and an answer to these has no id
            # a client could match, so it is logged and the server keeps serving.
            print("and-code-schedule: skipped a line that is not one JSON-RPC object", file=sys.stderr, flush=True)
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
                        "serverInfo": {"name": "and-code-schedule", "version": "1.1.0"},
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
