package com.yugahashimoto.andcode.feature.watch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WatchEngineTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val clock = FakeClock()
    private val http = FakeWatchHttp()
    private var online = true
    private val checker = WatchChecker(http, { null }, File("/nonexistent"), { emptyList() }, clock::read)
    private val url = "https://example.com/health"

    private fun engine(store: WatchStore) = WatchEngine(store, checker, { online }, clock::read)

    private fun urlWatch(interval: Long = 30_000L) =
        watch(WatchKind.URL, "status", mapOf("url" to url, "expect" to "200"), createdAt = clock.now, interval = interval)

    @Test
    fun `only due watches are checked, and the next check follows the interval`() {
        val store = MemoryWatchStore(listOf(urlWatch()))
        val engine = engine(store)
        http.on(url, code = 503)

        assertTrue(engine.runDue().isEmpty())
        assertEquals(1, http.requests.size)
        assertEquals(clock.now + 30_000, store.get("w_test")!!.nextCheckAtMillis)

        clock.advance(10_000)
        engine.runDue()
        assertEquals("not due yet", 1, http.requests.size)

        clock.advance(20_000)
        http.on(url, code = 200)
        val ended = engine.runDue().single()
        assertEquals(WatchStatus.FIRED, ended.status)
        assertEquals("status_200", ended.event!!.outcome)
        assertEquals(null, engine.nextDueAt())
    }

    @Test
    fun `errors back off, then give up`() {
        val longWatch =
            urlWatch().copy(
                condition = "contains",
                target = mapOf("url" to url, "text" to "x"),
                expiresAtMillis = clock.now + 86_400_000,
            )
        val store = MemoryWatchStore(listOf(longWatch))
        val engine = engine(store)
        http.on(url) { throw java.io.IOException("boom") }

        engine.runDue()
        assertEquals(clock.now + 60_000, store.get("w_test")!!.nextCheckAtMillis)
        clock.advance(60_000)
        engine.runDue()
        assertEquals(clock.now + 120_000, store.get("w_test")!!.nextCheckAtMillis)

        repeat(WatchEngine.MAX_FAILURES) {
            clock.now = store.get("w_test")!!.nextCheckAtMillis
            engine.runDue()
        }
        val failed = store.get("w_test")!!
        assertEquals(WatchStatus.FAILED, failed.status)
        assertTrue(failed.event!!.summary.contains("errors in a row"))
    }

    @Test
    fun `backoff never runs past the watch's end, and the end is reported`() {
        val store = MemoryWatchStore(listOf(urlWatch().copy(expiresAtMillis = clock.now + 45_000)))
        val engine = engine(store)
        http.on(url, code = 503)

        engine.runDue()
        assertEquals(clock.now + 30_000, store.get("w_test")!!.nextCheckAtMillis)
        clock.advance(30_000)
        engine.runDue()
        assertEquals("capped at the end", clock.now + 15_000, store.get("w_test")!!.nextCheckAtMillis)
        clock.advance(15_000)
        val expired = engine.runDue().single()
        assertEquals(WatchStatus.EXPIRED, expired.status)
        assertTrue(expired.event!!.summary.contains("HTTP 503"))
    }

    @Test
    fun `offline network watches wait without counting an error`() {
        online = false
        val store = MemoryWatchStore(listOf(urlWatch()))
        engine(store).runDue()

        val stored = store.get("w_test")!!
        assertEquals(0, http.requests.size)
        assertEquals(0, stored.failures)
        assertEquals(WatchEngine.WAITING_FOR_NETWORK, stored.lastNote)
    }

    @Test
    fun `a source's retry-after stretches the next check`() {
        val notifications = watch(WatchKind.GITHUB_NOTIFICATIONS, target = emptyMap(), createdAt = clock.now)
        val store = MemoryWatchStore(listOf(notifications))
        val tokenChecker = WatchChecker(http, { "t" }, File("/nonexistent"), { emptyList() }, clock::read)
        http.on("${GitHubWatchChecks.API}/notifications", code = 304, headers = mapOf("x-poll-interval" to "90"))

        WatchEngine(store, tokenChecker, { true }, clock::read).runDue()

        assertEquals(clock.now + 90_000, store.get("w_test")!!.nextCheckAtMillis)
    }

    @Test
    fun `a watch cancelled while its check ran stays cancelled`() {
        lateinit var store: MemoryWatchStore
        http.on(url) {
            store.update { list -> list.map { it.copy(status = WatchStatus.CANCELLED) } }
            HttpReply(200, emptyMap(), "")
        }
        store = MemoryWatchStore(listOf(urlWatch()))

        assertTrue(engine(store).runDue().isEmpty())
        assertEquals(WatchStatus.CANCELLED, store.get("w_test")!!.status)
    }

    @Test
    fun `the JSON store keeps watches across instances and drops old finished ones`() {
        val file = File(folder.root, "watches.json")
        val finished = urlWatch().copy(id = "old", status = WatchStatus.FIRED, event = WatchEvent("x", "y", null, clock.now))
        JsonWatchStore(file, clock::read).update { listOf(urlWatch(), finished) }

        assertEquals(2, JsonWatchStore(file, clock::read).all().size)

        clock.advance(JsonWatchStore.KEEP_FINISHED_MILLIS + 1)
        val reloaded = JsonWatchStore(file, clock::read)
        reloaded.update { it }
        assertEquals(listOf("w_test"), reloaded.all().map(AgentWatch::id))
    }
}
