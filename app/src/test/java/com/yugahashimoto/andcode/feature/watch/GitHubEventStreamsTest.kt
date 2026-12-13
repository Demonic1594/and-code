package com.yugahashimoto.andcode.feature.watch

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.random.Random

@OptIn(ExperimentalCoroutinesApi::class)
class GitHubEventStreamsTest {
    private class FakeTransport : EventStreamTransport {
        val posts = mutableListOf<Pair<String, JSONObject>>()
        val deletes = mutableListOf<String>()
        val streams = mutableListOf<String>()
        val headersSeen = mutableListOf<Pair<String, Map<String, String>>>()
        var postReply: (Int) -> HttpReply = { n -> HttpReply(201, body = """{"id":"sub$n"}""") }

        /** What each stream connection does, in order; the last one repeats. */
        val connections = mutableListOf<Flow<StreamSignal>>()

        override fun post(
            url: String,
            headers: Map<String, String>,
            json: String,
        ): HttpReply {
            headersSeen += url to headers
            posts += url to JSONObject(json)
            return postReply(posts.size)
        }

        override fun delete(
            url: String,
            headers: Map<String, String>,
        ): HttpReply {
            headersSeen += url to headers
            deletes += url
            return HttpReply(204)
        }

        override fun events(
            url: String,
            headers: Map<String, String>,
        ): Flow<StreamSignal> {
            headersSeen += url to headers
            streams += url
            return connections.getOrElse(streams.size - 1) { connections.last() }
        }
    }

    private val clock = FakeClock()
    private val transport = FakeTransport()
    private var token: String? = "ghp_secret"
    private val store = MemoryWatchStore()
    private val changed = mutableListOf<Set<String>>()
    private val active = MutableStateFlow(true)

    private val streams =
        GitHubEventStreams(
            transport = transport,
            token = { token },
            watches = store::all,
            onChange = { changed += it },
            clock = clock::read,
            random = Random(1),
            io = EmptyCoroutineContext,
        )

    private fun pr(
        id: String,
        condition: String,
        number: String = "7",
    ) = watch(WatchKind.GITHUB_PR, condition, mapOf("repo" to "octo/app", "number" to number), id = id)

    private val openForever: Flow<StreamSignal> =
        flow {
            emit(StreamSignal.Opened)
            awaitCancellation()
        }

    private fun TestScope.start() {
        backgroundScope.launch { streams.run(active) }
        runCurrent()
    }

    @Test
    fun `one subscription per pull request, with the events its watches need, and every change asks for a check`() =
        runTest {
            store.update { listOf(pr("a", "checks"), pr("b", "merged"), pr("c", "comment")) }
            transport.connections +=
                flow {
                    emit(StreamSignal.Opened)
                    emit(
                        StreamSignal.Event(
                            "com.github.pull_request.check_suite.status.changed.v1",
                            """{"data":{"conclusion":"success"}}""",
                        ),
                    )
                    awaitCancellation()
                }
            start()

            val (url, body) = transport.posts.single()
            assertEquals("https://api.github.com/event-subscriptions", url)
            assertEquals("https://github.com/octo/app/pull/7", body.getString("resource_url"))
            assertEquals(
                setOf(
                    "com.github.pull_request.check_suite.status.changed.v1",
                    "com.github.pull_request.head.changed.v1",
                    "com.github.pull_request.state.changed.v1",
                ),
                (0 until body.getJSONArray("event_types").length()).map { body.getJSONArray("event_types").getString(it) }.toSet(),
            )
            assertEquals(listOf("https://api.github.com/event-subscriptions/sub1/events"), transport.streams)
            assertEquals("catch-up on open, then the event", listOf(setOf("a", "b"), setOf("a", "b")), changed)
            assertEquals("comment watches keep polling at their pace", setOf("a", "b"), streams.streamedIds())
            assertTrue("the token goes only to the API", transport.headersSeen.all { it.first.startsWith("https://api.github.com/") })
            assertEquals("text/event-stream", transport.headersSeen.first { it.first.endsWith("/events") }.second["Accept"])
        }

    @Test
    fun `when the app goes idle the stream closes and its subscription is deleted`() =
        runTest {
            store.update { listOf(pr("a", "checks")) }
            transport.connections += openForever
            start()
            assertEquals(setOf("a"), streams.streamedIds())

            active.value = false
            runCurrent()

            assertEquals(listOf("https://api.github.com/event-subscriptions/sub1"), transport.deletes)
            assertTrue(streams.streamedIds().isEmpty())
        }

    @Test
    fun `a watch that ends takes its stream with it`() =
        runTest {
            store.update { listOf(pr("a", "review")) }
            transport.connections += openForever
            start()

            store.update { list -> list.map { it.copy(status = WatchStatus.FIRED) } }
            advanceTimeBy(6_000)
            runCurrent()

            assertEquals(1, transport.deletes.size)
            assertEquals(1, transport.posts.size)
        }

    @Test
    fun `an account without Event Streams just polls, and is asked again hours later`() =
        runTest {
            store.update { listOf(pr("a", "checks")) }
            transport.postReply = { HttpReply(403, body = """{"message":"not enabled"}""") }
            start()
            advanceTimeBy(60 * 60_000L)
            runCurrent()

            assertEquals(1, transport.posts.size)
            assertTrue(transport.streams.isEmpty())
            assertTrue(streams.streamedIds().isEmpty())

            clock.advance(GitHubEventStreams.UNAVAILABLE_MILLIS)
            advanceTimeBy(6_000)
            runCurrent()
            assertEquals(2, transport.posts.size)
        }

    @Test
    fun `a stream GitHub ends with reconnect reopens the same subscription, and an ended one is made again`() =
        runTest {
            store.update { listOf(pr("a", "checks")) }
            transport.connections +=
                flow {
                    emit(StreamSignal.Opened)
                    emit(StreamSignal.Event(GitHubEventStreams.STREAM_END, """{"data":{"outcome":"reconnect"}}"""))
                    emit(StreamSignal.Closed(null))
                }
            transport.connections +=
                flow {
                    emit(StreamSignal.Opened)
                    emit(StreamSignal.Event(GitHubEventStreams.STREAM_END, """{"data":{"outcome":"subscription_ended"}}"""))
                    emit(StreamSignal.Closed(null))
                }
            transport.connections += openForever
            start()
            advanceTimeBy(30_000)
            runCurrent()

            assertEquals(
                listOf(
                    "https://api.github.com/event-subscriptions/sub1/events",
                    "https://api.github.com/event-subscriptions/sub1/events",
                    "https://api.github.com/event-subscriptions/sub2/events",
                ),
                transport.streams,
            )
            assertEquals(2, transport.posts.size)
            assertTrue("a dropped stream asks for a check too", changed.size >= 5)
        }

    @Test
    fun `nothing is subscribed without a token, and a bad subscription id is never used in an address`() =
        runTest {
            store.update { listOf(pr("a", "checks")) }
            token = null
            transport.connections += openForever
            start()
            assertTrue(transport.posts.isEmpty())

            token = "t"
            transport.postReply = { HttpReply(201, body = """{"id":"../../user"}""") }
            advanceTimeBy(6_000)
            runCurrent()
            assertTrue(transport.posts.isNotEmpty())
            assertTrue(transport.streams.isEmpty())
        }

    @Test
    fun `the stream end outcome is read from the event's data`() {
        assertEquals("reconnect", GitHubEventStreams.streamEndOutcome("""{"type":"github.stream.end","data":{"outcome":"reconnect"}}"""))
        assertEquals(null, GitHubEventStreams.streamEndOutcome("not json"))
        assertEquals("123", GitHubEventStreams.subscriptionId("""{"id":123}"""))
    }

    @Test
    fun `a watch with an open stream is polled only as a backup`() {
        val store = MemoryWatchStore(listOf(pr("a", "checks").copy(createdAtMillis = clock.now, expiresAtMillis = clock.now + 86_400_000)))
        val http = FakeWatchHttp()
        http.on("https://api.github.com/repos/octo/app/pulls/7", body = """{"state":"open","head":{"sha":"${"a".repeat(40)}"}}""")
        http.on("https://api.github.com/repos/octo/app/commits/", body = """{"total_count":1,"check_runs":[{"status":"in_progress"}]}""")
        val checker = WatchChecker(http, { "t" }, File("/nonexistent"), { emptyList() }, clock::read)

        WatchEngine(store, checker, { true }, clock::read, streamed = { setOf("a") }).runDue()

        assertEquals(clock.now + GitHubEventStreams.BACKUP_INTERVAL_MILLIS, store.get("a")!!.nextCheckAtMillis)
    }
}
