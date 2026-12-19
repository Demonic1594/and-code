package com.yugahashimoto.andcode.feature.agentchat

import android.content.Context
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.locale.AppLanguage
import com.yugahashimoto.andcode.runtime.LocalAgent

/**
 * The wording of an approval the app raises itself, as the chat card, the inbox and the
 * notification show it. [English] is for tests and callers without a [Context];
 * [AndroidAgentChatCardText] reads the string resources in the app's language. One function per
 * line of the card, which is what the size is: a text catalog, not logic.
 */
@Suppress("TooManyFunctions")
interface AgentChatCardText {
    /** `“Fix login” (Claude Code)`: a chat with the agent that owns it. */
    fun target(
        title: String,
        agentName: String,
    ): String

    /** The card's tag, and the line the notification shows: what the call would do. */
    fun read(target: String): String

    fun ask(target: String): String

    fun send(target: String): String

    fun create(agentName: String): String

    /** `Claude Code · “Fix login”`, for the From and To lines. */
    fun chatLabel(
        agentName: String,
        title: String,
    ): String

    fun from(label: String): String

    fun to(label: String): String

    fun toNew(agentName: String): String

    fun folder(path: String): String

    fun title(title: String): String

    /** Said under a message's destination when nothing will ask before running what it is sent. */
    fun noAsking(agentName: String): String

    /** Said on the card of a message for a chat that is working, so the user knows it will not go in at once. */
    fun willWait(agentName: String): String

    val fromUnknown: String

    val firstMessage: String

    companion object {
        val English: AgentChatCardText = EnglishAgentChatCardText
    }
}

/**
 * What goes to an agent rather than to the user: the note put before a message delivered to a
 * chat, which says where it came from, and an agent's name. The note is a prompt, so it stays
 * English in every language, like every other prompt the app sends.
 */
interface AgentChatAgentText {
    /** The name shown for a chat that has none. */
    val newChat: String

    /** The sentence put before a delivered message, naming [agentName]'s chat [title] as the sender, or nobody identified. */
    fun deliveryNote(
        agentName: String?,
        title: String?,
    ): String

    /** The name an agent goes by in the app; all four on this device have one. */
    fun agentName(agent: LocalAgent?): String

    companion object {
        val English: AgentChatAgentText = EnglishAgentChatAgentText
    }
}

private const val SENDER_UNKNOWN = "an agent whose chat is not identified"

private object EnglishAgentChatCardText : AgentChatCardText {
    override fun target(
        title: String,
        agentName: String,
    ): String = "“$title” ($agentName)"

    override fun read(target: String): String = "Read chat $target"

    override fun ask(target: String): String = "Ask chat $target"

    override fun send(target: String): String = "Message chat $target"

    override fun create(agentName: String): String = "New chat on $agentName"

    override fun chatLabel(
        agentName: String,
        title: String,
    ): String = "$agentName · “$title”"

    override fun from(label: String): String = "From: $label"

    override fun to(label: String): String = "To: $label"

    override fun toNew(agentName: String): String = "To: a new chat on $agentName"

    override fun folder(path: String): String = "Folder: $path"

    override fun title(title: String): String = "Title: $title"

    override fun noAsking(agentName: String): String = "$agentName may run what it is sent without asking for approval."

    override fun willWait(agentName: String): String =
        "$agentName is working on a turn, so the message will wait and go in when the chat is free."

    override val fromUnknown: String = "From: $SENDER_UNKNOWN"

    override val firstMessage: String = "First message:"
}

private object EnglishAgentChatAgentText : AgentChatAgentText {
    override val newChat: String = "New chat"

    override fun deliveryNote(
        agentName: String?,
        title: String?,
    ): String =
        "A message from another agent, which the user approved. From: ${sender(agentName, title)}." +
            " Answer here as you would to the user; the sender reads your reply."

    private fun sender(
        agentName: String?,
        title: String?,
    ): String = agentName?.let { "$it chat “$title”" } ?: SENDER_UNKNOWN

    override fun agentName(agent: LocalAgent?): String =
        when (agent) {
            LocalAgent.OPEN_CODE -> "OpenCode"
            LocalAgent.CLAUDE_CODE -> "Claude Code"
            LocalAgent.ANTIGRAVITY -> "Antigravity"
            LocalAgent.CODEX -> "Codex"
            null -> "the agent"
        }
}

/** [AgentChatCardText] from the string resources, in the language the app is set to when each is read. */
class AndroidAgentChatCardText(
    private val context: Context,
) : AgentChatCardText {
    private val text: Context get() = AppLanguage.current(context)

    override fun target(
        title: String,
        agentName: String,
    ): String = text.getString(R.string.agent_chat_approval_target, title, agentName)

    override fun read(target: String): String = text.getString(R.string.agent_chat_approval_read, target)

    override fun ask(target: String): String = text.getString(R.string.agent_chat_approval_ask, target)

    override fun send(target: String): String = text.getString(R.string.agent_chat_approval_send, target)

    override fun create(agentName: String): String = text.getString(R.string.agent_chat_approval_create, agentName)

    override fun chatLabel(
        agentName: String,
        title: String,
    ): String = text.getString(R.string.agent_chat_chat_label, agentName, title)

    override fun from(label: String): String = text.getString(R.string.agent_chat_approval_from, label)

    override fun to(label: String): String = text.getString(R.string.agent_chat_approval_to, label)

    override fun toNew(agentName: String): String = text.getString(R.string.agent_chat_approval_to_new, agentName)

    override fun folder(path: String): String = text.getString(R.string.agent_chat_approval_folder, path)

    override fun title(title: String): String = text.getString(R.string.agent_chat_approval_title, title)

    override fun noAsking(agentName: String): String = text.getString(R.string.agent_chat_approval_no_asking, agentName)

    override fun willWait(agentName: String): String = text.getString(R.string.agent_chat_approval_will_wait, agentName)

    override val fromUnknown: String get() = text.getString(R.string.agent_chat_approval_from_unknown)

    override val firstMessage: String get() = text.getString(R.string.agent_chat_approval_first_message)
}

/** [AgentChatAgentText], with the note English as every prompt the app sends is. */
class AndroidAgentChatAgentText(
    private val context: Context,
) : AgentChatAgentText {
    private val text: Context get() = AppLanguage.current(context)

    override val newChat: String get() = text.getString(R.string.new_chat)

    override fun deliveryNote(
        agentName: String?,
        title: String?,
    ): String =
        text.getString(
            R.string.agent_chat_delivery_note,
            agentName?.let { text.getString(R.string.agent_chat_sender, it, title) }
                ?: text.getString(R.string.agent_chat_sender_unknown),
        )

    override fun agentName(agent: LocalAgent?): String = agent?.let { text.getString(it.displayNameRes) }.orEmpty()
}
