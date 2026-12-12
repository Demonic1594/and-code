package com.yugahashimoto.andcode.feature.watch

/** A [WatchHttp] that answers from a table of URL prefixes, and records what it was asked. */
class FakeWatchHttp : WatchHttp {
    data class Request(val url: String, val headers: Map<String, String>)

    val requests = mutableListOf<Request>()
    private val answers = mutableListOf<Pair<String, (Request) -> HttpReply>>()

    fun on(
        urlPrefix: String,
        answer: (Request) -> HttpReply,
    ) {
        answers.add(0, urlPrefix to answer)
    }

    fun on(
        urlPrefix: String,
        code: Int = 200,
        body: String = "",
        headers: Map<String, String> = emptyMap(),
    ) = on(urlPrefix) { HttpReply(code, headers, body) }

    override fun get(
        url: String,
        headers: Map<String, String>,
    ): HttpReply {
        val request = Request(url, headers)
        requests += request
        val answer = answers.firstOrNull { url.startsWith(it.first) }?.second ?: error("no answer for $url")
        return answer(request)
    }
}

/** A [WatchStore] in memory. */
class MemoryWatchStore(initial: List<AgentWatch> = emptyList()) : WatchStore {
    private var watches = initial

    override fun all(): List<AgentWatch> = synchronized(this) { watches }

    override fun update(change: (List<AgentWatch>) -> List<AgentWatch>): List<AgentWatch> =
        synchronized(this) {
            watches = change(watches)
            watches
        }
}

/** A clock the test moves by hand. */
class FakeClock(var now: Long = 1_800_000_000_000L) {
    fun read(): Long = now

    fun advance(millis: Long) {
        now += millis
    }
}

fun watch(
    kind: WatchKind,
    condition: String = kind.conditions.first(),
    target: Map<String, String> = emptyMap(),
    createdAt: Long = 1_800_000_000_000L,
    interval: Long = 30_000L,
    timeout: Long = 60 * 60_000L,
    wake: Boolean = false,
    session: WatchSession? = null,
    id: String = "w_test",
) = AgentWatch(
    id = id,
    kind = kind,
    condition = condition,
    target = target,
    label = "test watch",
    createdAtMillis = createdAt,
    expiresAtMillis = createdAt + timeout,
    intervalMillis = interval,
    notify = true,
    wake = wake,
    session = session,
    memo = emptyMap(),
)
