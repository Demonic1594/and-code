#!/usr/bin/env python3
"""AndCode guest Android device control MCP server (stdlib only).

Exposes opt-in Android device control tools to agents running inside the embedded Linux guest:
- Phase 1: Standard Android APIs & Intents (device info, clipboard, app list/launch, URLs, share, local notifications)
- Phase 2: AccessibilityService & NotificationListener (compact UI hierarchy snapshot with password redaction,
  tap, swipe, text input, global navigation, active notification list/reply/dismiss)
- Phase 3: Wireless ADB dev/QA tools (capabilities status, logcat, screenshot capture, debug APK install,
  deep-link launch with a crash check, per-app crash/log reader, instrumentation tests, debug-app data reset,
  uiautomator UI dump, app memory/frame stats and start time, read-only queries of a debug app's SQLite databases)

Every call is routed through `/workspace/.and-code/android-bridge`. The AndCode host app enforces
the user-only `androidDeviceControlEnabled` master toggle (default OFF) before executing anything.
"""

import json
import os
import re
import sys
import time
import uuid
from pathlib import Path

BRIDGE_ROOT = Path("/workspace/.and-code/android-bridge")
PENDING_DIR = BRIDGE_ROOT / "pending"
RESPONSES_DIR = BRIDGE_ROOT / "responses"

# Default bridge wait (keep in step with AndroidControlBridge.REQUEST_EXPIRES_AFTER_MILLIS).
# android_adb_run_tests waits up to TEST_RUN_MAX_TIMEOUT_S + RESPONSE_TIMEOUT_S (990 s), below
# LocalRuntimeInstaller.ANDROID_MCP_TIMEOUT_MILLIS (1,020 s).
RESPONSE_TIMEOUT_S = 90
POLL_INTERVAL_S = 0.3


class BridgeError(RuntimeError):
    pass


def _write_atomic(file: Path, payload: dict) -> None:
    file.parent.mkdir(parents=True, exist_ok=True)
    tmp = file.with_name(file.name + ".tmp")
    tmp.write_text(json.dumps(payload), encoding="utf-8")
    os.replace(tmp, file)


def _call(op: str, args: dict, timeout_s: float = RESPONSE_TIMEOUT_S) -> str:
    """Writes a request for the AndCode app and waits for its reply."""
    PENDING_DIR.mkdir(parents=True, exist_ok=True)
    request_id = uuid.uuid4().hex
    _write_atomic(
        PENDING_DIR / f"{request_id}.json",
        {"op": op, "args": args or {}, "createdAtMs": int(time.time() * 1000)},
    )
    response_file = RESPONSES_DIR / f"{request_id}.json"
    deadline = time.monotonic() + timeout_s
    while time.monotonic() < deadline:
        if response_file.is_file():
            payload = json.loads(response_file.read_text(encoding="utf-8"))
            try:
                response_file.unlink()
            except OSError:
                pass
            if payload.get("ok"):
                return json.dumps(payload.get("data"), ensure_ascii=False, indent=2)
            raise BridgeError(payload.get("error") or "the app rejected the request")
        time.sleep(POLL_INTERVAL_S)
    raise BridgeError(f"no reply from the AndCode app within {int(timeout_s)} s")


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


TOOL_TABLE = {
    "android_capabilities_status": (
        "capabilitiesStatus",
        _tool(
            "android_capabilities_status",
            "Check which Android control capabilities are currently ready (Accessibility Service, "
            "Notification Access, and Wireless Debugging ADB connection).",
            {},
            read_only=True,
        ),
    ),
    "android_device_info": (
        "deviceInfo",
        _tool(
            "android_device_info",
            "Read basic Android device status: OS version, model, battery percentage/charging, "
            "network transport, and screen interactive state.",
            {},
            read_only=True,
        ),
    ),
    "android_clipboard_get": (
        "clipboardGet",
        _tool(
            "android_clipboard_get",
            "Read the current plain-text content from the Android system clipboard.",
            {},
            read_only=True,
        ),
    ),
    "android_clipboard_set": (
        "clipboardSet",
        _tool(
            "android_clipboard_set",
            "Write plain text to the Android system clipboard.",
            {
                "text": {"type": "string", "description": "Text to copy to the clipboard."},
                "label": {"type": "string", "description": "Optional user-visible clipboard label."},
            },
            ["text"],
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
            "Launch an installed Android app by its package name (use android_list_apps to discover package names).",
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
            "Open an http(s) URL on the Android device via ACTION_VIEW.",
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
            "Password fields are redacted and password managers/lock screens are blocked.",
            {
                "maxNodes": {"type": "integer", "description": "Max UI elements to include (default 120, max 300)."},
            },
            read_only=True,
        ),
    ),
    "android_ui_tap": (
        "uiTap",
        _tool(
            "android_ui_tap",
            "Tap a UI element via Accessibility Service by (x, y) coordinates OR by text / contentDescription / resourceId.",
            {
                "x": {"type": "number", "description": "Screen X coordinate in pixels."},
                "y": {"type": "number", "description": "Screen Y coordinate in pixels."},
                "text": {"type": "string", "description": "Case-insensitive text substring to match."},
                "contentDescription": {"type": "string", "description": "Case-insensitive contentDescription substring to match."},
                "resourceId": {"type": "string", "description": "View resource ID suffix to match."},
            },
            destructive=True,
        ),
    ),
    "android_ui_swipe": (
        "uiSwipe",
        _tool(
            "android_ui_swipe",
            "Perform a swipe gesture on screen via Accessibility Service.",
            {
                "startX": {"type": "number", "description": "Start X coordinate in pixels."},
                "startY": {"type": "number", "description": "Start Y coordinate in pixels."},
                "endX": {"type": "number", "description": "End X coordinate in pixels."},
                "endY": {"type": "number", "description": "End Y coordinate in pixels."},
                "durationMs": {"type": "integer", "description": "Gesture duration in milliseconds (default 300)."},
            },
            ["startX", "startY", "endX", "endY"],
            destructive=True,
        ),
    ),
    "android_ui_input_text": (
        "uiInputText",
        _tool(
            "android_ui_input_text",
            "Set text on the currently focused editable field (or one matching resourceId/targetText) via Accessibility Service. "
            "Refuses password fields.",
            {
                "text": {"type": "string", "description": "Text to enter."},
                "resourceId": {"type": "string", "description": "Optional target view resource ID suffix."},
                "targetText": {"type": "string", "description": "Optional target view text/description substring."},
            },
            ["text"],
            destructive=True,
        ),
    ),
    "android_ui_global_action": (
        "uiGlobalAction",
        _tool(
            "android_ui_global_action",
            "Perform an Android global navigation action via Accessibility Service.",
            {
                "action": {
                    "type": "string",
                    "enum": ["back", "home", "recents", "notifications", "quick_settings"],
                    "description": "Global action to trigger.",
                },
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
    "android_notification_reply": (
        "replyNotification",
        _tool(
            "android_notification_reply",
            "Send an inline RemoteInput reply to an active messaging notification by key.",
            {
                "key": {"type": "string", "description": "Notification key from android_notifications_list."},
                "text": {"type": "string", "description": "Reply text to send."},
            },
            ["key", "text"],
            destructive=True,
        ),
    ),
    "android_notification_dismiss": (
        "dismissNotification",
        _tool(
            "android_notification_dismiss",
            "Dismiss an active notification by key.",
            {
                "key": {"type": "string", "description": "Notification key from android_notifications_list."},
            },
            ["key"],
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
            "Capture a PNG screenshot of the Android device over Wireless Debugging ADB into /workspace/.and-code/android-bridge/screenshots/.",
            {},
            read_only=True,
        ),
    ),
    "android_adb_install_apk": (
        "adbInstallApk",
        _tool(
            "android_adb_install_apk",
            "Install a debug APK located under /workspace/ onto this device via Wireless Debugging ADB (adb install -r). "
            "Requires the user to turn on \"Allow APK install\" in AndCode Settings.",
            {
                "apkPath": {"type": "string", "description": "Path to a .apk file under /workspace/."},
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


# --- android_adb_app_db: the app copies the database into the workspace; it is queried here. ---

DB_DEFAULT_ROWS = 50
DB_MAX_ROWS = 500
DB_MAX_CELL_CHARS = 500
DB_MAX_OUTPUT_CHARS = 20_000
DB_MAX_TABLES = 60
DB_SNAPSHOT_ROOT = BRIDGE_ROOT / "databases"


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
}
HANDLERS["android_adb_app_db"] = _app_db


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
                        "serverInfo": {"name": "and-code-android", "version": "1.0.0"},
                    },
                }
            )
        elif method in ("notifications/initialized", "initialized"):
            continue
        elif method == "tools/list":
            respond({"jsonrpc": "2.0", "id": mid, "result": {"tools": TOOLS}})
        elif method == "tools/call":
            params = msg.get("params", {})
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
