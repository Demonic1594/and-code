package com.yugahashimoto.andcode.feature.watch

import com.yugahashimoto.andcode.feature.access.AccessCheck
import com.yugahashimoto.andcode.feature.access.NativeAccessGate
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class WatchCheckerTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val http = FakeWatchHttp()
    private var processes = listOf<WatchedProcess>()

    private fun checker(workspace: File = folder.root) = WatchChecker(http, { "ghp_secret" }, workspace, { processes })

    @Test
    fun `a file outside the workspace waits for the user, then is read on this phone and stays allowed`() {
        val sdcard = folder.newFolder("sdcard")
        File(sdcard, "report.txt").writeText("PASSED")
        var answer: AccessCheck = AccessCheck.Pending("asked")
        val asks = mutableListOf<Boolean>()
        val gate =
            NativeAccessGate { _, _, chat, ask ->
                assertEquals("chat-1", chat)
                asks += ask
                answer
            }
        val checker =
            WatchChecker(
                http,
                { null },
                folder.root,
                { processes },
                outside = OutsideFiles(gate) { path -> File(sdcard, path.removePrefix("/sdcard/")) },
            )
        val report =
            watch(
                WatchKind.FILE,
                "contains",
                mapOf("path" to "/sdcard/report.txt", "text" to "PASSED"),
                session = WatchSession("chat-1", "claude-code-local"),
            )

        assertTrue(checker.check(report) is CheckResult.Waiting)
        answer = AccessCheck.Allowed
        val fired = checker.check(report) as CheckResult.Fired
        assertEquals("allowed", fired.memo["access"])

        // An Allow once lasts for the watch: later checks do not ask again.
        answer = AccessCheck.Pending("no rule")
        assertTrue(checker.check(report.copy(memo = fired.memo)) is CheckResult.Fired)
        assertEquals(listOf(true, true, false), asks)

        // A Deny rule saved later still stops it.
        answer = AccessCheck.Denied("a Deny rule covers it")
        assertTrue((checker.check(report.copy(memo = fired.memo)) as CheckResult.Failed).permanent)
    }

    @Test
    fun `a url status watch waits through refused connections and fires on the expected code`() {
        val url = watch(WatchKind.URL, "status", mapOf("url" to "http://127.0.0.1:5173/", "expect" to "200"))
        http.on("http://127.0.0.1:5173/") { throw IOException("Connection refused") }
        assertTrue(checker().check(url) is CheckResult.Waiting)

        http.on("http://127.0.0.1:5173/", code = 503)
        assertTrue(checker().check(url) is CheckResult.Waiting)

        http.on("http://127.0.0.1:5173/", code = 200)
        assertEquals("status_200", (checker().check(url) as CheckResult.Fired).outcome)
        assertTrue("no token on other hosts", http.requests.none { it.headers.containsKey("Authorization") })
    }

    @Test
    fun `a url changes watch sets a baseline first, then fires on a different body`() {
        val url = watch(WatchKind.URL, "changes", mapOf("url" to "https://example.com/status"))
        http.on("https://example.com/status", body = "v1", headers = mapOf("etag" to "\"1\""))
        val baseline = checker().check(url) as CheckResult.Waiting

        http.on("https://example.com/status") { request ->
            assertEquals("\"1\"", request.headers["If-None-Match"])
            HttpReply(304, emptyMap(), "")
        }
        assertTrue(checker().check(url.copy(memo = baseline.memo)) is CheckResult.Waiting)

        http.on("https://example.com/status", body = "v2")
        assertEquals("changed", (checker().check(url.copy(memo = baseline.memo)) as CheckResult.Fired).outcome)
    }

    @Test
    fun `a url contains watch`() {
        val url = watch(WatchKind.URL, "contains", mapOf("url" to "https://example.com/", "text" to "ready"))
        http.on("https://example.com/", body = "starting")
        assertTrue(checker().check(url) is CheckResult.Waiting)
        http.on("https://example.com/", body = "all ready")
        assertTrue(checker().check(url) is CheckResult.Fired)
    }

    @Test
    fun `file watches read only under the workspace`() {
        val log = File(folder.root, "app/out.log")
        val exists = watch(WatchKind.FILE, "exists", mapOf("path" to "/workspace/app/out.log"))
        assertTrue(checker().check(exists) is CheckResult.Waiting)
        log.parentFile!!.mkdirs()
        log.writeText("BUILD SUCCESSFUL")
        assertTrue(checker().check(exists) is CheckResult.Fired)

        val contains = watch(WatchKind.FILE, "contains", mapOf("path" to "/workspace/app/out.log", "text" to "FAILED"))
        assertTrue(checker().check(contains) is CheckResult.Waiting)

        val changes = watch(WatchKind.FILE, "changes", mapOf("path" to "/workspace/app/out.log"))
        val baseline = checker().check(changes) as CheckResult.Waiting
        log.writeText("BUILD FAILED")
        assertTrue(checker().check(changes.copy(memo = baseline.memo)) is CheckResult.Fired)
        assertTrue(checker().check(contains) is CheckResult.Fired)

        val gone = watch(WatchKind.FILE, "gone", mapOf("path" to "/workspace/app/out.log"))
        log.delete()
        assertTrue(checker().check(gone) is CheckResult.Fired)

        val outside = watch(WatchKind.FILE, "exists", mapOf("path" to "/workspace/../etc/passwd"))
        assertTrue((checker().check(outside) as CheckResult.Failed).permanent)
    }

    @Test
    fun `workspace paths refuse anything outside`() {
        assertEquals("a/b.txt", WatchChecker.workspaceRelative("/workspace/a/b.txt"))
        assertNull(WatchChecker.workspaceRelative("/workspace/../x"))
        assertNull(WatchChecker.workspaceRelative("/workspace/"))
        assertNull(WatchChecker.workspaceRelative("/etc/passwd"))
        assertNull(WatchChecker.workspaceRelative("/workspace/a/./b"))
    }

    @Test
    fun `a process watch fires when the process stops being active`() {
        val process = watch(WatchKind.PROCESS, "exits", mapOf("name" to "web"))
        processes = listOf(WatchedProcess("web", active = true, status = "RUNNING", exitCode = null))
        assertTrue(checker().check(process) is CheckResult.Waiting)

        processes = listOf(WatchedProcess("web", active = false, status = "CRASHED", exitCode = 1))
        val fired = checker().check(process) as CheckResult.Fired
        assertEquals("crashed", fired.outcome)
        assertTrue(fired.summary.contains("exit code 1"))

        processes = emptyList()
        assertTrue((checker().check(process) as CheckResult.Failed).permanent)
    }

    @Test
    fun `a watch survives a round trip through JSON, and the agent's view has no memo`() {
        val original =
            watch(
                WatchKind.GITHUB_PR,
                "checks",
                mapOf("repo" to "o/r", "number" to "1"),
                wake = true,
                session = WatchSession("ses_1", "local"),
            )
                .copy(memo = mapOf("etag:pr" to "\"x\""), event = WatchEvent("done", "success", "https://github.com/o/r/pull/1", 5L))

        assertEquals(original, AgentWatch.fromJson(JSONObject(original.toJson().toString())))
        val agent = original.toAgentJson()
        assertTrue(!agent.has("memo") && agent.getBoolean("wakesChat"))
        assertNull(AgentWatch.fromJson(JSONObject().put("kind", "nope")))
    }
}
