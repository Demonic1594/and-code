package com.yugahashimoto.andcode.feature.agentchat

import com.yugahashimoto.andcode.data.repository.RuntimeSessionRef
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/** What an agent asked for that cannot be done, with the reason it is told. */
internal open class AgentChatRefused(
    message: String,
) : IllegalArgumentException(message)

/** What an agent asked for that needs the user's yes. Each has its own "Always allow" and its own memory of a refusal. */
internal enum class AgentChatAction {
    READ,
    SEND,
    CREATE,
}

/**
 * What an agent wants done with a message for a chat that is running a turn: the `whenBusy` of
 * `session_send`. An agent never interrupts: stopping a turn is the user's call, from that chat.
 */
internal enum class AgentChatWhenBusy {
    /** Keep the message in the app and send it when the chat is free. The default. */
    HOLD,

    /** Hand it to the running turn, where the agent can take one; keep it where it cannot. */
    STEER,

    /** Answer "busy" and send nothing, for an agent that would rather try later itself. */
    REFUSE,
}

/** The chat an approval shows in, and what names it in the notification. */
internal data class AgentChatAnchor(
    val sessionId: String,
    val runtimeId: String,
    val title: String?,
)

/**
 * What an agent says of itself: the chat it calls from, when that is one the app knows, and a word
 * its MCP server picked at random that stays the same for its calls. Both are only claims (the
 * guest writes them): they name the sender to the user, and tell an agent asking a chat again from
 * one answering back. Nothing is allowed on them; see [AgentChatService].
 */
internal data class AgentChatSender(
    val ref: RuntimeSessionRef?,
    val caller: String?,
)

/** How much of one call's time is left; see [AgentChatLimits.CALL_BUDGET_MILLIS]. */
internal class AgentChatDeadline(
    private val at: Long,
    private val now: () -> Long,
) {
    fun remainingMillis(): Long = (at - now()).coerceAtLeast(0L)
}

/** The limits the service keeps to, and the waits it allows itself. */
internal object AgentChatLimits {
    /** Stands in for a chat when an approval has none to show in. */
    const val NO_CHAT = "agentchat-no-chat"
    const val FIRST_HOP = 1

    /**
     * What one call may take: waiting for the user and, with `waitForReply`, for the answer.
     * The guest's server gives up at 75 s (`RESPONSE_TIMEOUT_S` in andcode-sessions-mcp.py) and
     * answers the agent itself, so this ends first and the call says what is still pending.
     */
    const val CALL_BUDGET_MILLIS = 60_000L

    /** How long an approval the agent stopped waiting for stays open for the user. */
    const val APPROVAL_TTL_MILLIS = 10 * 60_000L

    /** How long an answered approval can still be asked about (`session_wait` with its id). */
    const val RESULT_TTL_MILLIS = 10 * 60_000L

    /** How long a turn the service started is watched after the call that started it returned. */
    const val SUPERVISION_MAX_MILLIS = 30 * 60_000L
    const val TRANSCRIPT_POLL_MILLIS = 15_000L
    const val READ_TIMEOUT_MILLIS = 20_000L
    const val CONNECT_TIMEOUT_MILLIS = 30_000L
    const val BUSY_READ_TIMEOUT_MILLIS = 3_000L
    const val HOP_LOOKUP_MILLIS = 5_000L

    /** The fewest messages one chat takes from agents within the window; see [rateLimitFor]. */
    const val RATE_LIMIT_FLOOR = 4
    const val RATE_LIMIT_WINDOW_MILLIS = 5 * 60_000L

    /**
     * How many messages one chat takes from agents within the window: half the hop limit, rounded
     * up, and never fewer than [RATE_LIMIT_FLOOR]. Two agents answering each other put a message
     * into each chat every other hop, so this lets an exchange run to the hop limit inside one
     * window instead of being cut short by the rate limit. A loop that keeps making new chats is
     * stopped by the approvals.
     */
    fun rateLimitFor(maxHops: Int): Int = maxOf(RATE_LIMIT_FLOOR, (maxHops + 1) / 2)

    /** After a refusal the same request is not put to the user again for this long. */
    const val REFUSAL_COOLDOWN_MILLIS = 5 * 60_000L

    /** How long a chat that got a message keeps letting its reply back out. */
    const val DELIVERY_MEMORY_MILLIS = 30 * 60_000L

    const val MAX_PENDING_APPROVALS = 5

    /** How many messages from agents may wait for one chat; a further one is refused. */
    const val HELD_PER_CHAT = 3

    /** How long a held message waits for its chat. Past it the message is dropped and its sender told. */
    const val HOLD_MAX_MILLIS = 30 * 60_000L

    /**
     * How long a held message waits after its chat's turn ended before it goes in. The chat screen
     * sends what the user queued on that same signal, and theirs goes first.
     */
    const val HOLD_SETTLE_MILLIS = 2_000L

    /**
     * How many messages may pass back and forth between agents answering each other before the next
     * is refused, until the user steps in: the default, and the most the user can set in Settings.
     */
    const val DEFAULT_MAX_HOPS = 15
    const val MAX_HOPS_CEILING = 30
    const val DEFAULT_LIST = 50
    const val MAX_LIST = 200
    const val DEFAULT_READ_LIMIT = 20
    const val MAX_READ_LIMIT = 100
    const val DEFAULT_TIMEOUT_SECONDS = 60
    const val MAX_TIMEOUT_SECONDS = 60
    const val MAX_TITLE_CHARS = 80
    const val MAX_ID_CHARS = 200
}

/** The clock and the two waits a test shrinks; the defaults are what the device runs with. */
internal data class AgentChatTiming(
    val now: () -> Long = System::currentTimeMillis,
    val callBudgetMillis: Long = AgentChatLimits.CALL_BUDGET_MILLIS,
    val approvalTtlMillis: Long = AgentChatLimits.APPROVAL_TTL_MILLIS,
    val holdSettleMillis: Long = AgentChatLimits.HOLD_SETTLE_MILLIS,
)

internal fun described(failure: Throwable): String = failure.message?.takeIf(String::isNotBlank) ?: failure.javaClass.simpleName

/** [JSONObject.optString], with JSON null read as absent rather than as the word "null". */
internal fun JSONObject.textOf(key: String): String = if (isNull(key)) "" else optString(key, "")

/**
 * Runs [block] for the agent: a cancellation passes on, and any other failure comes back as a
 * refusal that says [what] could not be done. Not for a block that refuses by itself, which would
 * have its reason said twice.
 */
internal suspend fun <T> attempted(
    what: String,
    block: suspend () -> T,
): T =
    try {
        block()
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (failure: Exception) {
        throw AgentChatRefused("$what: ${described(failure)}")
    }
