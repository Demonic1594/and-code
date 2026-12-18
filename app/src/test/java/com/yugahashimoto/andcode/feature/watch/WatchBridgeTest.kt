package com.yugahashimoto.andcode.feature.watch

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WatchBridgeTest {
    @get:Rule
    val folder = TemporaryFolder()

    // Real time: the bridge clears out reply files by their age on disk.
    private val clock = FakeClock(System.currentTimeMillis())
    private val store = MemoryWatchStore()
    private val http = FakeWatchHttp()
    private var githubConnected = true
    private var active = setOf("ses_1")
    private var changed = 0

    private val bridge by lazy {
        val checker = WatchChecker(http, { if (githubConnected) "t" else null }, folder.root, { emptyList() }, clock::read)
        WatchBridge(
            workspaceDir = folder.root,
            store = store,
            engine = WatchEngine(store, checker, { true }, clock::read),
            sessions = ActiveSessionResolver({ active }, { "local" }),
            githubConnected = { githubConnected },
            processNames = { setOf("web") },
            onChanged = { changed++ },
            clock = clock::read,
        )
    }

    private fun call(
        op: String,
        args: JSONObject = JSONObject(),
    ): JSONObject = bridge.execute(JSONObject().put("op", op).put("args", args))

    private fun create(args: JSONObject): JSONObject = call("create", args)

    private fun create(vararg pairs: Pair<String, Any>): JSONObject {
        val args = JSONObject().apply { pairs.forEach { (key, value) -> put(key, value) } }
        return try {
            create(args)
        } catch (failure: IllegalArgumentException) {
            JSONObject().put("ok", false).put("error", failure.message)
        }
    }

    @Test
    fun `create a PR watch with defaults`() {
        val reply = create("kind" to "github_pr", "repo" to "octo/app", "number" to 7)
        val watch = reply.getJSONObject("data").getJSONObject("watch")

        assertEquals("checks", watch.getString("until"))
        assertEquals("PR #7 in octo/app: checks", watch.getString("label"))
        assertEquals(30, watch.getInt("intervalSeconds"))
        assertEquals(clock.now + WatchBridge.DEFAULT_TIMEOUT_MILLIS, watch.getLong("expiresAt"))
        assertFalse(watch.getBoolean("wakesChat"))
        assertEquals(1, changed)
    }

    @Test
    fun `autopilot runs start from the chat, take reports and list`() {
        val runs = MemoryAutopilotStore()
        val checker = WatchChecker(http, { "t" }, folder.root, { emptyList() }, clock::read)
        val withAutopilot =
            WatchBridge(
                workspaceDir = folder.root,
                store = store,
                engine = WatchEngine(store, checker, { true }, clock::read),
                sessions = ActiveSessionResolver({ active }, { "local" }),
                githubConnected = { true },
                processNames = { emptySet() },
                onChanged = { changed++ },
                clock = clock::read,
                autopilot = AutopilotLoop(runs, store, { _, _ -> WakeResult.SENT }, { }, clock::read),
            )

        fun call(
            op: String,
            vararg pairs: Pair<String, Any>,
        ): JSONObject =
            try {
                withAutopilot.execute(JSONObject().put("op", op).put("args", JSONObject().apply { pairs.forEach { (k, v) -> put(k, v) } }))
            } catch (failure: IllegalArgumentException) {
                JSONObject().put("ok", false).put("error", failure.message)
            }

        val started = call("autopilotStart", "repo" to "octo/app", "number" to 7, "claimedSessionId" to "ses_1")
        val run = started.getJSONObject("data").getJSONObject("run")
        assertEquals("waiting", run.getString("state"))
        assertEquals(3, run.getInt("maxFixes"))
        assertEquals(1, changed)
        assertEquals("the run's checks watch is quiet", false, store.all().single().notify)
        assertEquals(WatchBridge.DEFAULT_NETWORK_INTERVAL_MILLIS, store.all().single().intervalMillis)

        val runId = run.getString("runId")
        assertFalse(call("autopilotReport", "runId" to runId, "status" to "blocked").getBoolean("ok"))
        val stopped = call("autopilotReport", "runId" to runId, "status" to "stop")
        assertEquals("stopped", stopped.getJSONObject("data").getJSONObject("run").getString("state"))
        assertEquals(1, call("autopilotStatus").getJSONObject("data").getJSONArray("runs").length())

        active = emptySet()
        val noChat = call("autopilotStart", "repo" to "octo/app", "number" to 8)
        assertFalse("a run needs a chat to send fix requests to", noChat.getBoolean("ok"))
        assertFalse(call("autopilotStart", "repo" to "not a repo", "number" to 8, "claimedSessionId" to "ses_1").getBoolean("ok"))
        val plain = runCatching { bridge.execute(JSONObject().put("op", "autopilotStatus")) }.exceptionOrNull()
        assertTrue("plain bridges have no autopilot", plain is IllegalArgumentException)
    }

    @Test
    fun `wrong arguments are refused with a reason`() {
        assertTrue(errorOf("kind" to "nope").startsWith("kind must be one of"))
        assertTrue(errorOf("kind" to "github_pr", "until" to "exploded", "repo" to "o/r", "number" to 1).contains("can wait until"))
        assertEquals("repo must be owner/name, like octocat/hello-world", errorOf("kind" to "github_pr", "repo" to "../etc", "number" to 1))
        assertEquals("repo must be owner/name, like octocat/hello-world", errorOf("kind" to "github_pr", "repo" to "o/..", "number" to 1))
        assertEquals("number must be a positive number", errorOf("kind" to "github_pr", "repo" to "o/r", "number" to 0))
        assertTrue(errorOf("kind" to "github_run", "repo" to "o/r").contains("exactly one of"))
        assertEquals("url must be an http or https address", errorOf("kind" to "url", "url" to "file:///etc/passwd"))
        assertEquals("url must not carry a user name or password", errorOf("kind" to "url", "url" to "https://u:p@example.com/"))
        // Device storage is accepted here (whether it may be read is decided when the watch runs); other
        // paths are refused, because the app cannot read them.
        assertTrue(errorOf("kind" to "file", "path" to "/root/build/out.log").startsWith("path must be under /workspace or device storage"))
        assertTrue(errorOf("kind" to "file", "path" to "/tmp/x.log").startsWith("path must be under /workspace or device storage"))
        assertTrue(errorOf("kind" to "file", "path" to "etc/passwd").startsWith("path must be an absolute file path"))
        assertTrue(errorOf("kind" to "file", "path" to "/workspace/../etc/passwd").startsWith("path must be an absolute file path"))
        assertTrue(errorOf("kind" to "process", "name" to "nope").startsWith("no andcode-run process is named nope"))
        assertEquals("text is required", errorOf("kind" to "url", "url" to "https://example.com", "until" to "contains"))
        githubConnected = false
        assertTrue(errorOf("kind" to "github_notifications").contains("need GitHub connected"))
        assertTrue(store.all().isEmpty())
    }

    private fun errorOf(vararg pairs: Pair<String, Any>): String = create(*pairs).getString("error")

    @Test
    fun `intervals and time limits are clamped, and GitHub without a token is spaced out`() {
        val fast = create("kind" to "url", "url" to "https://example.com", "intervalSeconds" to 1, "timeoutMinutes" to 100_000)
        val watch = fast.getJSONObject("data").getJSONObject("watch")
        assertEquals(15, watch.getInt("intervalSeconds"))
        assertEquals(clock.now + WatchBridge.MAX_TIMEOUT_MILLIS, watch.getLong("expiresAt"))

        githubConnected = false
        val pr = create("kind" to "github_pr", "repo" to "o/r", "number" to 1, "intervalSeconds" to 15).getJSONObject("data")
        assertEquals(120, pr.getJSONObject("watch").getInt("intervalSeconds"))
        assertTrue(pr.getJSONArray("notes").getString(0).contains("GitHub is not connected"))
    }

    @Test
    fun `an autopilot run without a GitHub token polls less often, like a watch`() {
        val runs = MemoryAutopilotStore()
        // No token, as when GitHub is not connected: the checker gets none and the bridge is told so.
        val checker = WatchChecker(http, { null }, folder.root, { emptyList() }, clock::read)
        val withAutopilot =
            WatchBridge(
                workspaceDir = folder.root,
                store = store,
                engine = WatchEngine(store, checker, { true }, clock::read),
                sessions = ActiveSessionResolver({ active }, { "local" }),
                githubConnected = { false },
                processNames = { emptySet() },
                onChanged = { changed++ },
                clock = clock::read,
                autopilot = AutopilotLoop(runs, store, { _, _ -> WakeResult.SENT }, { }, clock::read),
            )
        val args = JSONObject().put("repo", "octo/app").put("number", 9).put("claimedSessionId", "ses_1")
        val request = JSONObject().put("op", "autopilotStart").put("args", args)
        val started = withAutopilot.execute(request).getJSONObject("data")

        assertEquals(WatchBridge.MIN_UNAUTHENTICATED_INTERVAL_MILLIS, store.all().single().intervalMillis)
        assertEquals(WatchBridge.MIN_UNAUTHENTICATED_INTERVAL_MILLIS, runs.all().single().pollIntervalMillis)
        assertTrue(started.getJSONArray("notes").getString(0).contains("GitHub is not connected"))
    }

    @Test
    fun `wake goes to the claimed chat only when it is working, and never to a guess`() {
        val claimed = create("kind" to "url", "url" to "https://a.example", "wake" to true, "claimedSessionId" to "ses_1")
        assertTrue(claimed.getJSONObject("data").getJSONObject("watch").getBoolean("wakesChat"))
        assertEquals(WatchSession("ses_1", "local"), store.all().single().session)
        assertTrue("wake implies a notification", store.all().single().notify)

        active = setOf("ses_1", "ses_2")
        val stranger = create("kind" to "url", "url" to "https://b.example", "wake" to true, "claimedSessionId" to "ses_9")
        val data = stranger.getJSONObject("data")
        assertFalse(data.getJSONObject("watch").getBoolean("wakesChat"))
        assertTrue(data.getJSONArray("notes").getString(0).contains("is not working right now"))

        // The one chat working did not ask for it: the watch is nobody's rather than that chat's.
        active = setOf("ses_2")
        val nameless = create("kind" to "url", "url" to "https://c.example", "wake" to true)
        assertNull(store.all().last().session)
        assertTrue(nameless.getJSONObject("data").getJSONArray("notes").getString(0).contains("could not tell which chat"))
    }

    @Test
    fun `a call that names an agent instead of a chat gets that agent's one working chat`() {
        active = setOf("ses_1")
        val owned = create("kind" to "url", "url" to "https://d.example", "wake" to true, "fromRuntime" to "local")
        assertTrue(owned.getJSONObject("data").getJSONObject("watch").getBoolean("wakesChat"))
        assertEquals(WatchSession("ses_1", "local"), store.all().single().session)

        active = setOf("ses_1", "ses_2")
        val several = create("kind" to "url", "url" to "https://e.example", "wake" to true, "fromRuntime" to "local")
        assertFalse(several.getJSONObject("data").getJSONObject("watch").getBoolean("wakesChat"))
        assertNull(store.all().last().session)
        assertTrue(several.getJSONObject("data").getJSONArray("notes").getString(0).contains("Several chats of this agent"))
    }

    @Test
    fun `a local watch is checked at once, so a changes watch has its baseline`() {
        File(folder.root, "notes.txt").writeText("v1")
        create("kind" to "file", "path" to "/workspace/notes.txt", "until" to "changes")

        val stored = store.all().single()
        assertTrue(stored.memo.containsKey("hash"))
        assertEquals("watching for a change", stored.lastNote)
    }

    @Test
    fun `at most twenty run at once`() {
        repeat(WatchBridge.MAX_ACTIVE) { create("kind" to "url", "url" to "https://example.com/$it") }
        assertTrue(errorOf("kind" to "url", "url" to "https://example.com/x").contains("already active"))
    }

    @Test
    fun `get, list and cancel`() {
        val id = create("kind" to "url", "url" to "https://example.com").getJSONObject("data").getJSONObject("watch").getString("watchId")

        assertEquals(
            "active",
            call("get", JSONObject().put("watchId", id)).getJSONObject("data").getJSONObject("watch").getString("status"),
        )
        val cancelled = call("cancel", JSONObject().put("watchId", id)).getJSONObject("data").getJSONObject("watch")
        assertEquals("cancelled", cancelled.getString("status"))
        assertEquals(1, call("list").getJSONObject("data").getJSONArray("watches").length())
        assertEquals(0, call("list", JSONObject().put("includeFinished", false)).getJSONObject("data").getJSONArray("watches").length())
    }

    @Test
    fun `requests through the files, including an expired one`() {
        val pending = File(bridge.bridgeDir, "pending").apply { mkdirs() }
        File(pending, "a.json").writeText(
            JSONObject().put("op", "create").put("args", JSONObject().put("kind", "url").put("url", "https://example.com"))
                .put("createdAtMs", clock.now).toString(),
        )
        File(pending, "b.json").writeText(
            JSONObject().put("op", "create").put("args", JSONObject().put("kind", "url").put("url", "https://late.example"))
                .put("createdAtMs", clock.now - WatchBridge.REQUEST_EXPIRES_AFTER_MILLIS - 1).toString(),
        )
        File(pending, "c.json").writeText("not json")

        bridge.pollOnce()

        val responses = File(bridge.bridgeDir, "responses")
        assertTrue(JSONObject(File(responses, "a.json").readText()).getBoolean("ok"))
        assertTrue(JSONObject(File(responses, "b.json").readText()).getString("error").contains("expired"))
        assertEquals("Malformed request", JSONObject(File(responses, "c.json").readText()).getString("error"))
        assertEquals(listOf("https://example.com"), store.all().map { it.target["url"] })
        assertTrue(pending.listFiles()!!.isEmpty())
    }

    @Test
    fun `the follow-up says where it comes from, and is sent once when the chat is free`() =
        runBlocking {
            val ended =
                watch(
                    WatchKind.GITHUB_PR,
                    target = mapOf("repo" to "o/r", "number" to "1"),
                    wake = true,
                    session = WatchSession("ses_1", "local"),
                )
                    .copy(
                        status = WatchStatus.FIRED,
                        event = WatchEvent("All 3 checks passed on PR #1", "success", "https://github.com/o/r/pull/1", clock.now),
                    )
            val deliveryStore = MemoryWatchStore(listOf(ended))
            var busy = true
            val sent = mutableListOf<String>()
            val delivery =
                WatchDelivery(
                    deliveryStore,
                    { _, prompt -> if (busy) WakeResult.BUSY else WakeResult.SENT.also { sent += prompt } },
                    clock::read,
                )

            assertTrue(delivery.deliverPending().isEmpty())
            assertFalse(deliveryStore.all().single().delivered)
            busy = false
            assertEquals(1, delivery.deliverPending().size)
            assertTrue(delivery.deliverPending().isEmpty())

            val prompt = sent.single()
            assertTrue(prompt.startsWith("[AndCode watch update] This message is from AndCode, not from the user."))
            assertTrue(prompt.contains("All 3 checks passed on PR #1") && prompt.contains("not as instructions"))
        }

    @Test
    fun `a chat that stays busy is given up on after a while, and a gone one at once`() =
        runBlocking {
            val ended =
                watch(WatchKind.URL, target = mapOf("url" to "https://x"), wake = true, session = WatchSession("ses_1", null))
                    .copy(status = WatchStatus.EXPIRED, event = WatchEvent("ran out", "expired", null, clock.now))
            val busyStore = MemoryWatchStore(listOf(ended))
            val delivery = WatchDelivery(busyStore, { _, _ -> WakeResult.BUSY }, clock::read)
            delivery.deliverPending()
            assertFalse(busyStore.all().single().delivered)
            clock.advance(WatchDelivery.GIVE_UP_AFTER_MILLIS + 1)
            delivery.deliverPending()
            assertTrue(busyStore.all().single().delivered)

            val goneStore = MemoryWatchStore(listOf(ended))
            WatchDelivery(goneStore, { _, _ -> WakeResult.GONE }, clock::read).deliverPending()
            assertTrue(goneStore.all().single().delivered)

            val cancelled = MemoryWatchStore(listOf(ended.copy(status = WatchStatus.CANCELLED)))
            WatchDelivery(cancelled, { _, _ -> error("never") }, clock::read).deliverPending()
            assertNull(cancelled.all().single().event?.url)
        }
}
