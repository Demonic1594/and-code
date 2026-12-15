#!/usr/bin/env python3
"""AndCode guest Android device control MCP server (stdlib only).

Exposes opt-in Android device control tools to agents running inside the embedded Linux guest:
- Phase 1: Standard Android APIs & Intents (device info, clipboard, app list/launch, URLs, share, local notifications)
- Phase 2: AccessibilityService & NotificationListener (compact UI hierarchy snapshot with password redaction,
  tap, swipe, text input, global navigation, active notification list/reply/dismiss)
- Phase 3: Wireless ADB dev/QA tools (capabilities status, logcat, screenshot capture, debug APK install,
  deep-link launch with a crash check, per-app crash/log reader, instrumentation tests, debug-app data reset,
  uiautomator UI dump, app memory/frame stats and start time, read-only queries of a debug app's SQLite databases)

Every call is routed through `/root/.local/share/and-code/android-bridge`. The AndCode host app enforces
the user-only `androidDeviceControlEnabled` master toggle (default OFF) before executing anything.
"""

import json
import re
import time
import sys
from pathlib import Path

# The shared bridge module is installed next to this script; -I leaves the script's folder off sys.path.
sys.path.insert(0, str(Path(__file__).resolve().parent))
import andcode_bridge  # noqa: E402

BRIDGE_ROOT = andcode_bridge.bridge_dir("android")
PENDING_DIR = BRIDGE_ROOT / "pending"
RESPONSES_DIR = BRIDGE_ROOT / "responses"

# Default bridge wait (keep in step with AndroidControlBridge.REQUEST_EXPIRES_AFTER_MILLIS).
# android_adb_run_tests waits up to TEST_RUN_MAX_TIMEOUT_S + RESPONSE_TIMEOUT_S (990 s), below
# LocalRuntimeInstaller.ANDROID_MCP_TIMEOUT_MILLIS (1,020 s).
RESPONSE_TIMEOUT_S = 90
POLL_INTERVAL_S = 0.3


BridgeError = andcode_bridge.BridgeError


def _call(op: str, args: dict, timeout_s: float = RESPONSE_TIMEOUT_S) -> str:
    """Writes a request for the AndCode app and waits for its reply."""
    data = andcode_bridge.request(PENDING_DIR, RESPONSES_DIR, op, args, timeout_s, POLL_INTERVAL_S)
    return json.dumps(data, ensure_ascii=False, indent=2)


def _tool(
    name: str,
    description: str,
    properties: dict,
    required: list = None,
    read_only: bool = False,
    destructive: bool = False,
) -> dict:
    schema = {"type": "object", "properties": properties}
    if required:
        schema["required"] = required
    return {
        "name": name,
        "description": description,
        "inputSchema": schema,
        "annotations": {
            "readOnlyHint": read_only,
            "destructiveHint": destructive,
        },
    }


GLOBAL_ACTIONS = ["back", "home", "recents", "notifications", "quick_settings"]

TOOL_TABLE = {
    "android_status": (
        None,
        _tool(
            "android_status",
            "Which Android control capabilities are ready (Accessibility Service, Notification Access, Wireless "
            "Debugging ADB) and the device's state: OS version, model, battery and charging, network, screen on.",
            {},
            read_only=True,
        ),
    ),
    "android_clipboard": (
        None,
        _tool(
            "android_clipboard",
            "Read the Android system clipboard's plain text, or write text to it when text is given.",
            {
                "text": {"type": "string", "description": "Text to copy to the clipboard; leave out to read it."},
                "label": {"type": "string", "description": "Optional user-visible clipboard label (when writing)."},
            },
        ),
    ),
    "android_list_apps": (
        "listApps",
        _tool(
            "android_list_apps",
            "List launchable apps installed on this Android device, optionally filtered by a search query.",
            {
                "query": {"type": "string", "description": "Optional case-insensitive filter on label or package name."},
                "limit": {"type": "integer", "description": "Max number of apps to return (default 50, max 200)."},
            },
            read_only=True,
        ),
    ),
    "android_launch_app": (
        "launchApp",
        _tool(
            "android_launch_app",
            "Launch an installed Android app by its package name (use android_list_apps to discover package names)."
            " When background mode is on, this acts on the agent's invisible display: the app opens there, and if it is already "
            "open in the background it moves to the agent display. An app that is open on the user's screen is refused.",
            {
                "packageName": {"type": "string", "description": "Android application package name, e.g. com.android.settings."},
            },
            ["packageName"],
        ),
    ),
    "android_open_url": (
        "openUrl",
        _tool(
            "android_open_url",
            "Open an http(s) URL on the Android device via ACTION_VIEW."
            " When background mode is on, this acts on the agent's invisible display.",
            {
                "url": {"type": "string", "description": "URL to open (http:// or https://)."},
            },
            ["url"],
        ),
    ),
    "android_share_text": (
        "shareText",
        _tool(
            "android_share_text",
            "Open the Android system share sheet with plain text and an optional subject.",
            {
                "text": {"type": "string", "description": "Text payload to share."},
                "subject": {"type": "string", "description": "Optional share subject line."},
            },
            ["text"],
        ),
    ),
    "android_post_notification": (
        "postNotification",
        _tool(
            "android_post_notification",
            "Post a local Android notification from AndCode.",
            {
                "title": {"type": "string", "description": "Notification title."},
                "body": {"type": "string", "description": "Notification body text."},
            },
            ["title", "body"],
        ),
    ),
    "android_ui_snapshot": (
        "uiSnapshot",
        _tool(
            "android_ui_snapshot",
            "Capture a compact structured UI hierarchy snapshot of the active screen via Accessibility Service. "
            "Password fields are redacted and password managers/lock screens are blocked."
            " When background mode is on, this acts on the agent's invisible display.",
            {
                "maxNodes": {"type": "integer", "description": "Max UI elements to include (default 120, max 300)."},
            },
            read_only=True,
        ),
    ),
    "android_ui_action": (
        None,
        _tool(
            "android_ui_action",
            "Act on the screen via Accessibility Service. tap: an element by x, y or by text / contentDescription / "
            "resourceId. swipe: startX, startY to endX, endY. type: set text on the focused field (or the one matching "
            "resourceId / targetText); refuses password fields. back, home, recents, notifications, quick_settings: "
            "global navigation. Use android_ui_snapshot first to find elements."
            " When background mode is on, this acts on the agent's invisible display. Only back works there (there is no home screen).",
            {
                "action": {
                    "type": "string",
                    "enum": ["tap", "swipe", "type", *GLOBAL_ACTIONS],
                    "description": "What to do.",
                },
                "x": {"type": "number", "description": "tap: screen X coordinate in pixels."},
                "y": {"type": "number", "description": "tap: screen Y coordinate in pixels."},
                "text": {"type": "string", "description": "tap: case-insensitive text of the element to tap. type: the text to enter."},
                "contentDescription": {"type": "string", "description": "tap: case-insensitive contentDescription substring to match."},
                "resourceId": {"type": "string", "description": "tap or type: view resource ID suffix to match."},
                "targetText": {"type": "string", "description": "type: text or description of the field to fill."},
                "startX": {"type": "number", "description": "swipe: start X in pixels."},
                "startY": {"type": "number", "description": "swipe: start Y in pixels."},
                "endX": {"type": "number", "description": "swipe: end X in pixels."},
                "endY": {"type": "number", "description": "swipe: end Y in pixels."},
                "durationMs": {"type": "integer", "description": "swipe: gesture duration in milliseconds (default 300)."},
            },
            ["action"],
            destructive=True,
        ),
    ),
    "android_notifications_list": (
        "listNotifications",
        _tool(
            "android_notifications_list",
            "List active status bar notifications (requires Notification Access granted in Android Settings). "
            "One-time codes are masked and notifications marked secret are left out.",
            {
                "limit": {"type": "integer", "description": "Max notifications to return (default 30, max 100)."},
            },
            read_only=True,
        ),
    ),
    "android_notification_act": (
        None,
        _tool(
            "android_notification_act",
            "Reply to a messaging notification (action reply, with text, sent as its inline RemoteInput reply) or "
            "dismiss one (action dismiss), by key from android_notifications_list.",
            {
                "key": {"type": "string", "description": "Notification key from android_notifications_list."},
                "action": {"type": "string", "enum": ["reply", "dismiss"]},
                "text": {"type": "string", "description": "reply: the text to send."},
            },
            ["key", "action"],
            destructive=True,
        ),
    ),
    "android_adb_logcat": (
        "adbLogcat",
        _tool(
            "android_adb_logcat",
            "Read recent Android logcat lines over AndCode's paired Wireless Debugging ADB connection.",
            {
                "lines": {"type": "integer", "description": "Number of recent lines (default 100, max 500)."},
                "filter": {"type": "string", "description": "Optional logcat filter spec, e.g. MyTag:D."},
            },
            read_only=True,
        ),
    ),
    "android_adb_screenshot": (
        "adbScreenshot",
        _tool(
            "android_adb_screenshot",
            "Capture a PNG screenshot of the Android device over Wireless Debugging ADB into /workspace/.and-code/android-bridge/screenshots/. When background mode is on, this captures the agent's invisible display.",
            {},
            read_only=True,
        ),
    ),
    "android_adb_install_apk": (
        "adbInstallApk",
        _tool(
            "android_adb_install_apk",
            "Install a debug APK onto this device via Wireless Debugging ADB (adb install -r). "
            "Requires the user to turn on \"Allow APK install\" in AndCode Settings. "
            "A path outside /workspace (such as /sdcard/Download/app.apk) needs the user's approval: "
            "the first call asks them and returns without installing; call again once they answered.",
            {
                "apkPath": {"type": "string", "description": "Absolute path to a .apk file, e.g. /workspace/app/build/outputs/apk/debug/app-debug.apk."},
            },
            ["apkPath"],
            destructive=True,
        ),
    ),
    "android_adb_open_link": (
        "adbOpenLink",
        _tool(
            "android_adb_open_link",
            "Open a deep link or an app screen on this phone over Wireless ADB, wait for it, and report launch "
            "status, time, and whether the app crashed. Use instead of `adb shell am start`.",
            {
                "uri": {"type": "string", "description": "Deep link or URL, e.g. myapp://item/42."},
                "activity": {"type": "string", "description": "Explicit screen, e.g. com.example.app/.DetailActivity."},
                "packageName": {"type": "string", "description": "App that should handle the uri (skips the chooser)."},
                "crashCheckMs": {"type": "integer", "description": "Wait before checking for a crash (default 2000, 0 skips)."},
            },
            destructive=True,
        ),
    ),
    "android_adb_app_logs": (
        "adbAppLogs",
        _tool(
            "android_adb_app_logs",
            "One app's crashes (Java, native), ANRs, and its own logcat lines over Wireless ADB, matched by package "
            "across restarts. Use instead of `adb logcat` to check an app.",
            {
                "packageName": {"type": "string", "description": "App package, e.g. com.example.app."},
                "lines": {"type": "integer", "description": "Log lines (default 200, max 1000)."},
                "minLevel": {"type": "string", "enum": ["V", "D", "I", "W", "E", "F"], "description": "Lowest log level (default V)."},
                "crashesOnly": {"type": "boolean", "description": "Return crashes and ANRs only."},
            },
            ["packageName"],
            read_only=True,
        ),
    ),
    "android_adb_run_tests": (
        "adbRunTests",
        _tool(
            "android_adb_run_tests",
            "Run installed instrumentation (androidTest) tests on this phone over Wireless ADB and get counts and "
            "failing tests with stacks; full output is saved to a file. Use instead of `adb shell am instrument`. "
            "Install the app and test APKs first.",
            {
                "target": {"type": "string", "description": "App or test package, or test-package/runner."},
                "testClass": {"type": "string", "description": "Optional class or Class#method, comma-separated."},
                "testPackage": {"type": "string", "description": "Optional Java package of tests to run."},
                "timeoutSeconds": {"type": "integer", "description": "Default 300, max 900."},
            },
            ["target"],
            destructive=True,
        ),
    ),
    "android_adb_clear_app_data": (
        "adbClearAppData",
        _tool(
            "android_adb_clear_app_data",
            "Stop a debuggable app and wipe its data (pm clear) over Wireless ADB for a clean test run. "
            "Refuses apps that are not debug builds.",
            {
                "packageName": {"type": "string", "description": "Debuggable app package."},
            },
            ["packageName"],
            destructive=True,
        ),
    ),
    "android_adb_ui_dump": (
        "adbUiDump",
        _tool(
            "android_adb_ui_dump",
            "On-screen UI elements (text, ids, bounds) of any app over Wireless ADB via uiautomator, with no "
            "Accessibility Service; optional screenshot in the same call. Use instead of `adb shell uiautomator dump`.",
            {
                "packageName": {"type": "string", "description": "Only this app's windows."},
                "maxNodes": {"type": "integer", "description": "Max elements (default 120, max 300)."},
                "screenshot": {"type": "boolean", "description": "Also save a PNG screenshot."},
            },
            read_only=True,
        ),
    ),
    "android_adb_app_perf": (
        "adbAppPerf",
        _tool(
            "android_adb_app_perf",
            "A running app's memory use (PSS, Java/native heap, graphics, views) and frame stats (janky %, frame-time "
            "percentiles, jank causes) over Wireless ADB. Use instead of `adb shell dumpsys meminfo/gfxinfo`. To measure "
            "one interaction: call with resetFrames, do it, call again.",
            {
                "packageName": {"type": "string", "description": "App package, e.g. com.example.app."},
                "resetFrames": {"type": "boolean", "description": "After reading, restart the frame stats."},
            },
            ["packageName"],
            read_only=True,
        ),
    ),
    "android_adb_app_startup": (
        "adbAppStartup",
        _tool(
            "android_adb_app_startup",
            "Measure an app's start time on this phone over Wireless ADB (am start -W TotalTime, plus reportFullyDrawn "
            "when logged) across several launches. Use instead of timing `am start` by hand. Cold stops the app first.",
            {
                "packageName": {"type": "string", "description": "App package."},
                "activity": {"type": "string", "description": "Screen to start (default: its launcher screen)."},
                "mode": {"type": "string", "enum": ["cold", "hot"], "description": "Default cold."},
                "runs": {"type": "integer", "description": "Launches (default 3, max 10)."},
            },
            ["packageName"],
            destructive=True,
        ),
    ),
    "android_adb_app_db": (
        "adbAppDbList",
        _tool(
            "android_adb_app_db",
            "List and query the SQLite databases in a debug build's private data over Wireless ADB (copied via run-as, "
            "opened read-only). Use instead of `adb shell run-as` and sqlite3. No database: list them; database alone: "
            "tables and row counts; with sql: rows.",
            {
                "packageName": {"type": "string", "description": "Debuggable app package."},
                "database": {"type": "string", "description": "Name from the list, e.g. app.db."},
                "sql": {"type": "string", "description": "One read-only SQL statement."},
                "maxRows": {"type": "integer", "description": "Default 50, max 500."},
                "refresh": {"type": "boolean", "description": "Copy the database again (default true; false reuses the last copy)."},
            },
            ["packageName"],
            read_only=True,
        ),
    ),
}

# The app runs a test run for up to its timeoutSeconds (max 900), so wait that long plus some margin.
TEST_RUN_DEFAULT_TIMEOUT_S = 300
TEST_RUN_MAX_TIMEOUT_S = 900


# MCP clients give up on a call after 120 s, so long device work answers within that.
LONG_CALL_TIMEOUT_S = 115


def _timeout_for(name: str, args: dict) -> float:
    if name in ("android_adb_app_startup", "android_adb_app_db"):
        return LONG_CALL_TIMEOUT_S
    if name != "android_adb_run_tests":
        return RESPONSE_TIMEOUT_S
    try:
        requested = int(args.get("timeoutSeconds") or TEST_RUN_DEFAULT_TIMEOUT_S)
    except (TypeError, ValueError):
        requested = TEST_RUN_DEFAULT_TIMEOUT_S
    return min(max(requested, 10), TEST_RUN_MAX_TIMEOUT_S) + RESPONSE_TIMEOUT_S


GLOBAL_ACTIONS_SET = set(GLOBAL_ACTIONS)


def _only(args: dict, *keys: str) -> dict:
    return {key: args[key] for key in keys if key in args}


def tool_status(args: dict) -> str:
    """capabilitiesStatus and deviceInfo in one reply; a part the app refuses says why instead."""
    parts = {}
    for name, op in (("capabilities", "capabilitiesStatus"), ("device", "deviceInfo")):
        try:
            parts[name] = json.loads(_call(op, {}))
        except BridgeError as exc:
            parts[name] = {"error": str(exc)}
            if str(exc).startswith("no reply from the AndCode app"):
                # The app is not answering: a second wait would only pass the agent's own timeout.
                raise
    if all("error" in part for part in parts.values() if isinstance(part, dict)):
        raise BridgeError(parts["capabilities"]["error"])
    return json.dumps(parts, ensure_ascii=False, indent=2)


def tool_clipboard(args: dict) -> str:
    if "text" in args and args["text"] is not None:
        return _call("clipboardSet", _only(args, "text", "label"))
    return _call("clipboardGet", {})


def tool_ui_action(args: dict) -> str:
    action = str(args.get("action") or "").strip()
    if action == "tap":
        return _call("uiTap", _only(args, "x", "y", "text", "contentDescription", "resourceId"))
    if action == "swipe":
        return _call("uiSwipe", _only(args, "startX", "startY", "endX", "endY", "durationMs"))
    if action == "type":
        if "text" not in args:
            raise ValueError("type needs text, the text to enter")
        return _call("uiInputText", _only(args, "text", "resourceId", "targetText"))
    if action in GLOBAL_ACTIONS_SET:
        return _call("uiGlobalAction", {"action": action})
    raise ValueError(f"action must be one of tap, swipe, type, {', '.join(GLOBAL_ACTIONS)}")


def tool_notification_act(args: dict) -> str:
    action = args.get("action")
    if action == "reply":
        if not args.get("text"):
            raise ValueError("reply needs text")
        return _call("replyNotification", _only(args, "key", "text"))
    if action == "dismiss":
        return _call("dismissNotification", _only(args, "key"))
    raise ValueError("action must be reply or dismiss")


# --- android_adb_app_db: the app copies the database into the workspace; it is queried here. ---

DB_DEFAULT_ROWS = 50
DB_MAX_ROWS = 500
DB_MAX_CELL_CHARS = 500
DB_MAX_OUTPUT_CHARS = 20_000
DB_MAX_TABLES = 60
# The app copies databases into the workspace (AdbAppDatabaseTools.DATABASES_DIR), not the private bridge.
DB_SNAPSHOT_ROOT = Path("/workspace/.and-code/android-bridge/databases")


def _db_open(path: Path):
    import sqlite3  # noqa: PLC0415 - only this tool needs it

    # The file is AndCode's private copy, so opening it normally (which also replays a copied WAL) is
    # safe; query_only and the authorizer keep every statement from writing or reaching other files.
    conn = sqlite3.connect(str(path), timeout=5)
    conn.execute("PRAGMA query_only = ON")

    def authorize(action, *_):
        if action in (sqlite3.SQLITE_ATTACH, sqlite3.SQLITE_DETACH):
            return sqlite3.SQLITE_DENY
        return sqlite3.SQLITE_OK

    conn.set_authorizer(authorize)
    return conn


def _db_cell(value):
    if isinstance(value, (bytes, bytearray, memoryview)):
        data = bytes(value)
        return f"<blob {len(data)} bytes: {data[:16].hex()}{'...' if len(data) > 16 else ''}>"
    if isinstance(value, str) and len(value) > DB_MAX_CELL_CHARS:
        return value[:DB_MAX_CELL_CHARS] + f"... ({len(value)} chars)"
    return value


def _db_overview(conn) -> dict:
    rows = conn.execute(
        "SELECT type, name, sql FROM sqlite_master WHERE name NOT LIKE 'sqlite_%' ORDER BY type, name"
    ).fetchall()
    tables, others = [], []
    for kind, name, sql in rows:
        if kind == "table" and len(tables) < DB_MAX_TABLES:
            quoted = '"' + name.replace('"', '""') + '"'
            try:
                count = conn.execute(f"SELECT count(*) FROM {quoted}").fetchone()[0]
            except Exception as exc:  # noqa: BLE001 - e.g. a virtual table whose module is missing
                count = f"unreadable: {exc}"
            tables.append({"name": name, "rows": count, "sql": sql})
        elif kind != "table":
            others.append({"type": kind, "name": name})
    result = {"tables": tables, "indexesAndViews": others}
    if len(tables) == DB_MAX_TABLES:
        result["note"] = f"first {DB_MAX_TABLES} tables only"
    return result


def _db_query(conn, sql: str, max_rows: int) -> dict:
    cursor = conn.execute(sql)
    columns = [d[0] for d in cursor.description or []]
    fetched = cursor.fetchmany(max_rows + 1)
    rows = [[_db_cell(v) for v in row] for row in fetched[:max_rows]]
    result = {"columns": columns, "rows": rows, "rowCount": len(rows), "truncated": len(fetched) > max_rows}
    while rows and len(json.dumps(result, ensure_ascii=False)) > DB_MAX_OUTPUT_CHARS:
        rows = rows[: max(1, len(rows) // 2)] if len(rows) > 1 else []
        result.update(rows=rows, rowCount=len(rows), truncated=True)
    return result


DB_PACKAGE = re.compile(r"[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+")
DB_PATH = re.compile(r"(databases|files|no_backup)(/[A-Za-z0-9_][A-Za-z0-9_.@+-]*){1,3}")


def _db_snapshot(package: str, database: str) -> Path:
    """Where the app puts its copy of [database]; keep in step with AdbAppDatabaseTools.copy."""
    if "/" in database:
        path = database[2:] if database.startswith("./") else database
    else:
        path = f"databases/{database}"
    if not DB_PACKAGE.fullmatch(package) or not DB_PATH.fullmatch(path):
        raise BridgeError("packageName or database is not valid; use a name from the database list")
    return DB_SNAPSHOT_ROOT / package / path.replace("/", "_")


def _app_db(args: dict) -> str:
    package = str(args.get("packageName") or "").strip()
    database = str(args.get("database") or "").strip()
    sql = str(args.get("sql") or "").strip()
    if not database:
        if sql:
            raise BridgeError("give database together with sql (list the databases first)")
        return _call("adbAppDbList", {"packageName": package}, LONG_CALL_TIMEOUT_S)
    try:
        max_rows = min(max(int(args.get("maxRows") or DB_DEFAULT_ROWS), 1), DB_MAX_ROWS)
    except (TypeError, ValueError):
        raise BridgeError("maxRows must be a number") from None

    snapshot = _db_snapshot(package, database)
    if args.get("refresh", True) is not False or not snapshot.is_file():
        copied = json.loads(_call("adbAppDbCopy", {"packageName": package, "database": database}, LONG_CALL_TIMEOUT_S))
        snapshot = Path(copied["path"])
        copied_at = copied.get("copiedAt")
    else:
        copied_at = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(snapshot.stat().st_mtime))

    try:
        conn = _db_open(snapshot)
    except ImportError:
        raise BridgeError(f"Python's sqlite3 module is missing here; the copy is at {snapshot} for the sqlite3 command") from None
    try:
        result = _db_query(conn, sql, max_rows) if sql else _db_overview(conn)
    except Exception as exc:  # noqa: BLE001 - report SQL errors to the agent as they are
        raise BridgeError(f"{type(exc).__name__}: {exc}") from None
    finally:
        conn.close()
    result = {"package": package, "database": database, "copy": str(snapshot), "copiedAt": copied_at, **result}
    return json.dumps(result, ensure_ascii=False, indent=2, default=str)


TOOLS = [definition for _, definition in TOOL_TABLE.values()]
HANDLERS = {
    name: (lambda args, op=op, name=name: _call(op, args, _timeout_for(name, args)))
    for name, (op, _) in TOOL_TABLE.items()
    if op is not None
}
HANDLERS["android_adb_app_db"] = _app_db
HANDLERS.update(
    {
        "android_status": tool_status,
        "android_clipboard": tool_clipboard,
        "android_ui_action": tool_ui_action,
        "android_notification_act": tool_notification_act,
    }
)
# Earlier names, still answered (not listed) so instructions or habits that use them keep working.
LEGACY_OPS = {
    "android_capabilities_status": "capabilitiesStatus",
    "android_device_info": "deviceInfo",
    "android_clipboard_get": "clipboardGet",
    "android_clipboard_set": "clipboardSet",
    "android_ui_tap": "uiTap",
    "android_ui_swipe": "uiSwipe",
    "android_ui_input_text": "uiInputText",
    "android_ui_global_action": "uiGlobalAction",
    "android_notification_reply": "replyNotification",
    "android_notification_dismiss": "dismissNotification",
}
HANDLERS.update({name: (lambda args, op=op: _call(op, args)) for name, op in LEGACY_OPS.items()})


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
            print("and-code-android: skipped a line that is not JSON", file=sys.stderr, flush=True)
            continue
        if not isinstance(msg, dict):
            # A batch or a bare value. MCP sends one object per line, and an answer to these has no id
            # a client could match, so it is logged and the server keeps serving.
            print("and-code-android: skipped a line that is not one JSON-RPC object", file=sys.stderr, flush=True)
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
                        "serverInfo": {"name": "and-code-android", "version": "1.1.0"},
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
