package com.yugahashimoto.andcode.feature.androidcontrol

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * `android_ui_find` and `android_ui_wait_for` in the guest's Android MCP script (`andcode-android-mcp.py`),
 * built on the app's UI snapshot, run under the host's python3 against a fake bridge. Skipped without python3.
 */
class AndroidMcpFindToolsTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Before
    fun needsPython() {
        // Only whether python3 starts: a broken script must fail the tests, not skip them.
        val starts =
            runCatching { ProcessBuilder("python3", "-c", "pass").start().waitFor(30, TimeUnit.SECONDS) }.getOrDefault(false)
        assumeTrue("needs python3", starts)
    }

    @Test
    fun `elements are found by every criterion given, and a password field never by its text`() {
        val answers =
            run(
                """
                print(m.tool_ui_find({"text": "SIGN"}))
                for args in ({"resourceId": "SPINNER"}, {"text": "redacted"}, {"text": "sign", "clickable": False},
                             {"text": "sign", "resourceId": "sign_in"}, {"text": "sign", "resourceId": "spinner"},
                             {"contentDescription": "load"}):
                    found = json.loads(m.tool_ui_find(args))
                    print(found["total"], [e["ref"] for e in found["matches"]])
                screens[0]["elements"].append({"ref": "@4", "center": [10, 70], "text": "Sign up", "clickable": True})
                found = json.loads(m.tool_ui_find({"text": "sign", "limit": 1}))
                print(found["total"], [e["ref"] for e in found["matches"]])
                print(calls[0])
                """.trimIndent(),
            )

        assertEquals(
            listOf(
                "{",
                "  \"packageName\": \"com.example\",",
                "  \"total\": 1,",
                "  \"matches\": [",
                "    {",
                "      \"ref\": \"@1\",",
                "      \"center\": [",
                "        10,",
                "        10",
                "      ],",
                "      \"text\": \"Sign in\",",
                "      \"id\": \"com.example:id/sign_in\",",
                "      \"clickable\": true",
                "    }",
                "  ]",
                "}",
                "1 ['@3']",
                "0 []",
                "0 []",
                "1 ['@1']",
                "0 []",
                "1 ['@3']",
                "2 ['@1']",
                "('uiSnapshot', {'maxNodes': 300}, 90)",
            ),
            answers.lines(),
        )
    }

    @Test
    fun `a search that asks for nothing or too much is refused before the app is asked`() {
        val answers =
            run(
                """
                for args in ({}, {"clickable": True}, {"text": ""}, {"text": 5}, {"text": "a", "limit": 0},
                             {"text": "a", "limit": 101}, {"text": "a", "limit": float("inf")}, {"text": "a", "limit": 2.5}):
                    try:
                        print(m.tool_ui_find(args))
                    except ValueError as error:
                        print(error)
                print(len(calls))
                """.trimIndent(),
            )

        assertEquals(
            listOf(
                "pass at least one of text, contentDescription or resourceId",
                "pass at least one of text, contentDescription or resourceId",
                "text, contentDescription and resourceId must be non-empty strings",
                "text, contentDescription and resourceId must be non-empty strings",
                "limit must be a whole number from 1 to 100",
                "limit must be a whole number from 1 to 100",
                "limit must be a whole number from 1 to 100",
                "limit must be a whole number from 1 to 100",
                "0",
            ),
            answers.lines(),
        )
    }

    @Test
    fun `a full screen says the rest is out of sight`() {
        val note =
            run(
                """
                screens[0]["truncated"] = True
                print(json.loads(m.tool_ui_find({"text": "sign"}))["note"])
                """.trimIndent(),
            )

        assertEquals("the screen has more than 300 elements; scroll to reach the rest", note)
    }

    @Test
    fun `waiting polls the screen until the element shows or goes, and fails on timeout`() {
        val answers =
            run(
                """
                screens[:] = [screens[0], screens[0], {"packageName": "com.example", "elements": [screens[0]["elements"][0]]}]
                found = json.loads(m.tool_ui_wait_for({"contentDescription": "loading", "gone": True}))
                print(found["total"], found["waitedSeconds"], len(calls))
                # Each snapshot may take only as long as the wait has left, and a little more.
                print([round(timeout, 1) for _, _, timeout in calls])
                calls.clear()
                found = json.loads(m.tool_ui_wait_for({"text": "sign in"}))
                print(found["total"], len(calls))
                calls.clear()
                try:
                    m.tool_ui_wait_for({"text": "Welcome", "timeoutSeconds": 2})
                except m.BridgeError as error:
                    print(error)
                for args in ({"text": "a", "timeoutSeconds": 0}, {"text": "a", "timeoutSeconds": 61},
                             {"text": "a", "timeoutSeconds": "5"}, {"timeoutSeconds": 5}):
                    try:
                        m.tool_ui_wait_for(args)
                    except ValueError as error:
                        print(error)
                """.trimIndent(),
            )

        assertEquals(
            listOf(
                "0 3.0 3",
                "[19.5, 18.5, 17.5]",
                "1 1",
                "timed out after 2 s waiting for the element to appear on com.example; " +
                    "android_ui_snapshot shows the screen as it is now",
                "timeoutSeconds must be a positive number, at most 60",
                "timeoutSeconds must be a positive number, at most 60",
                "timeoutSeconds must be a positive number, at most 60",
                "pass at least one of text, contentDescription or resourceId",
            ),
            answers.lines(),
        )
    }

    @Test
    fun `the new tools are listed, only read, and reach their own handlers`() {
        val answers =
            run(
                """
                tools = {t["name"]: t for t in m.TOOLS}
                print(len(tools) == len(m.TOOLS), set(tools) == set(m.HANDLERS))
                for name in ("android_ui_find", "android_ui_wait_for"):
                    print(name, tools[name]["annotations"]["readOnlyHint"], m.HANDLERS[name] is not None)
                print(m.HANDLERS["android_ui_snapshot"]({"maxNodes": 5}).startswith("{"), calls[-1][:2])
                """.trimIndent(),
            )

        assertEquals(
            listOf(
                "True True",
                "android_ui_find True True",
                "android_ui_wait_for True True",
                "True ('uiSnapshot', {'maxNodes': 5})",
            ),
            answers.lines(),
        )
    }

    /** Loads the script as module `m`, with a fake app bridge and clock, and runs [code], returning what it printed. */
    private fun run(code: String): String {
        val driver =
            folder.newFile().apply {
                writeText(
                    "import importlib.util\n" +
                        "spec = importlib.util.spec_from_file_location('m', r'''${script.absolutePath}''')\n" +
                        "m = importlib.util.module_from_spec(spec)\n" +
                        "spec.loader.exec_module(m)\n" +
                        FAKE_BRIDGE + "\n" +
                        code + "\n",
                )
            }
        val out = folder.newFile()
        // -B: loading the script must not leave a __pycache__ beside it in the assets.
        val process = ProcessBuilder("python3", "-I", "-B", driver.absolutePath).redirectErrorStream(true).redirectOutput(out).start()
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("python3 timed out")
        }
        val output = out.readText()
        check(process.exitValue() == 0) { output }
        return output.trim()
    }

    private companion object {
        val script: File =
            listOf("src/main/assets/scripts/andcode-android-mcp.py", "app/src/main/assets/scripts/andcode-android-mcp.py")
                .map(::File)
                .first { it.isFile }

        // The app answers every request with the next screen (the last one again once they run out);
        // the clock moves half a second per look and never sleeps.
        val FAKE_BRIDGE =
            """
            import json
            m.time.sleep = lambda seconds: None
            clock = [0.0]
            def tick():
                clock[0] += 0.5
                return clock[0]
            m.time.monotonic = tick
            screens = [{"packageName": "com.example", "count": 3, "truncated": False, "elements": [
                {"ref": "@1", "center": [10, 10], "text": "Sign in", "id": "com.example:id/sign_in", "clickable": True},
                {"ref": "@2", "center": [10, 30], "text": "[REDACTED]", "password": True, "editable": True},
                {"ref": "@3", "center": [10, 50], "desc": "Loading", "id": "com.example:id/spinner"},
            ]}]
            calls = []
            def fake_request(op, args, timeout=m.RESPONSE_TIMEOUT_S):
                calls.append((op, args, timeout))
                return screens[min(len(calls) - 1, len(screens) - 1)]
            m._request = fake_request
            """.trimIndent()
    }
}
