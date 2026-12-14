package com.yugahashimoto.andcode.feature.agentchat

import com.yugahashimoto.andcode.core.api.PermissionRequest
import com.yugahashimoto.andcode.data.repository.RuntimeSessionRef
import com.yugahashimoto.andcode.data.settings.AgentChatGrant
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.RuntimeRegistry
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.SessionApproval
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lets an agent reach the user's other chats, on any agent on this device: the app side of the
 * built-in `and-code-sessions` MCP server (`andcode-sessions-mcp.py`), which reaches it through
 * [AgentChatBridge].
 *
 * Nothing here trusts the caller. The feature is off until the user turns it on
 * ([AgentChatAccessStore.enabled]); a chat the user blocked is not listed, read or messaged; and
 * each chat asks before it is read or messaged until the user allows that for it, through "Always
 * allow" on an approval or the Tools panel. Starting a new chat always asks.
 *
 * What an agent says of itself (the request's `chat`, and the `caller` word its MCP server makes up)
 * is only that, a claim: it names the sender to the user, decides where the card shows, and tells
 * an agent asking a chat again from one answering back. Nothing is allowed on a claim. The one
 * thing that lets a caller fetch a reply without an allow to read the chat is the ticket the app
 * itself handed out for the message the user approved.
 */
class AgentChatService internal constructor(
    registry: RuntimeRegistry,
    private val catalog: AgentChatCatalog,
    activity: AgentChatActivity,
    private val access: AgentChatAccessStore,
    notifier: AgentChatNotifier,
    private val card: AgentChatCardText,
    private val agentText: AgentChatAgentText,
    scope: CoroutineScope,
    private val timing: AgentChatTiming = AgentChatTiming(),
) : AppApprovals {
    private val chats = AgentChats(registry, catalog, access, activity, agentText, timing.now)
    private val runs = AgentChatRuns(chats, registry, activity, notifier, scope)
    private val approvals = AgentChatApprovals(scope, activity, access, timing)

    /** Answers one request of the guest's `and-code-sessions` server; see the `session_*` tools there. */
    suspend fun handle(request: JSONObject): JSONObject {
        if (!access.enabled) throw AgentChatRefused(OFF_HINT)
        val args = request.optJSONObject("args") ?: JSONObject()
        val claimed = request.textOf("chat").trim().takeIf { it.isNotEmpty() && it.length <= AgentChatLimits.MAX_ID_CHARS }
        val local = chats.localTargets().map { it.id }.toSet()
        val caller = request.textOf("caller").trim().takeIf { it.isNotEmpty() && it.length <= AgentChatLimits.MAX_ID_CHARS }
        val sender = AgentChatSender(catalog.sessions().firstOrNull { ref -> ref.session.id == claimed && ref.runtimeId in local }, caller)
        val deadline = AgentChatDeadline(timing.now() + timing.callBudgetMillis, timing.now)
        return when (request.optString("op", "")) {
            "list" -> list(args)
            "read" -> read(args, sender, deadline)
            "send" -> send(args, sender, deadline)
            "wait" -> wait(args, deadline)
            "create" -> create(args, sender, deadline)
            else -> throw AgentChatRefused("unknown operation")
        }
    }

    override fun owns(permissionId: String): Boolean = approvals.owns(permissionId)

    override suspend fun respond(
        permissionId: String,
        response: PermissionResponse,
        remember: Boolean,
    ): Boolean = approvals.respond(permissionId, response, remember)

    private fun list(args: JSONObject): JSONObject {
        val local = chats.localTargets().map { it.id }.toSet()
        val visible =
            catalog.sessions().filter { ref ->
                ref.runtimeId in local && ref.session.parentId == null && !access.grants(ref.runtimeId, ref.session.id).blocked
            }
        val shown = visible.take(args.optInt("limit", AgentChatLimits.DEFAULT_LIST).coerceIn(1, AgentChatLimits.MAX_LIST))
        return JSONObject()
            .put("sessions", JSONArray().apply { shown.forEach { put(sessionJson(it)) } })
            .put("total", visible.size)
    }

    private fun sessionJson(ref: RuntimeSessionRef): JSONObject =
        JSONObject()
            .put("runtimeId", ref.runtimeId)
            .put("agent", agentText.agentName(ref.agent))
            .put("sessionId", ref.session.id)
            .put("title", chats.chatTitle(ref))
            .put("directory", ref.session.directory ?: JSONObject.NULL)
            .put("running", chats.isRunning(ref.session.id))
            .put("access", access.grants(ref.runtimeId, ref.session.id).access.name.lowercase())

    private suspend fun read(
        args: JSONObject,
        sender: AgentChatSender,
        deadline: AgentChatDeadline,
    ): JSONObject {
        val target = chats.target(required(args, "runtimeId"))
        val ref = chats.chat(target, required(args, "sessionId"))
        chats.refuseBlocked(ref)
        val limit = args.optInt("limit", AgentChatLimits.DEFAULT_READ_LIMIT).coerceIn(1, AgentChatLimits.MAX_READ_LIMIT)
        val read: suspend () -> JSONObject = { transcriptJson(chats.readMessages(target, ref.session.id), limit) }
        if (access.grants(ref.runtimeId, ref.session.id).allows(AgentChatGrant.READ)) return read()
        val anchor = chats.anchorFor(sender, ref, target.id)
        val title = chats.chatTitle(ref)
        val agent = agentText.agentName(ref.agent)
        val from = fromLabel(sender)
        return approvals.approved(
            action = AgentChatAction.READ,
            dedupe = "read|${ref.runtimeId}|${ref.session.id}|$from",
            chat = ref,
            anchor = anchor,
            card = { id ->
                request(
                    approvalId = id,
                    risk = "READ_ONLY",
                    tag = card.read(card.target(title, agent)),
                    details = listOf(from, card.to(card.chatLabel(agent, title))),
                    anchor = anchor,
                    canAlwaysAllow = true,
                )
            },
            deadline = deadline,
            run = read,
        )
    }

    private suspend fun send(
        args: JSONObject,
        sender: AgentChatSender,
        deadline: AgentChatDeadline,
    ): JSONObject {
        val target = chats.target(required(args, "runtimeId"))
        val ref = chats.chat(target, required(args, "sessionId"))
        val text = message(args)
        if (sender.ref?.session?.id == ref.session.id) throw AgentChatRefused("a chat cannot message itself")
        chats.refuseBlocked(ref)
        // Before anything is asked of the user: a chat mid-turn cannot take the message anyway.
        chats.ensureIdle(target, ref)
        val hop = chats.nextHop(target, ref, sender)
        chats.admit(ref)
        val waitForReply = args.optBoolean("waitForReply", false)
        val replyTimeoutMillis = replyTimeoutMillis(args)
        val anchor = chats.anchorFor(sender, ref, target.id)
        val title = chats.chatTitle(ref)
        val agent = agentText.agentName(ref.agent)
        val from = fromLabel(sender)
        val delivered =
            agentMessage(
                hop,
                access.maxHops,
                agentText.deliveryNote(agentNameOf(sender), titleOf(sender)),
                text,
                senderId(sender),
                sender.caller,
            )
        // On the line, the caller's own time is the limit; once it has given up waiting the reply
        // gets the whole allowance.
        val deliver: suspend (AgentChatDeadline?) -> JSONObject = {
            runs.deliver(target, ref, delivered, true, waitForReply, replyTimeoutMillis, it)
        }
        if (access.grants(ref.runtimeId, ref.session.id).allows(AgentChatGrant.SEND)) return deliver(deadline)
        return approvals.approved(
            action = AgentChatAction.SEND,
            dedupe = "send|${ref.runtimeId}|${ref.session.id}|$from|${text.hashCode()}",
            chat = ref,
            anchor = anchor,
            card = { id ->
                request(
                    approvalId = id,
                    risk = "EXECUTING",
                    tag = card.send(card.target(title, agent)),
                    details =
                        listOfNotNull(
                            from,
                            card.to(card.chatLabel(agent, title)),
                            ref.session.directory?.let(card::folder),
                            noAskingWarning(target),
                            card.firstMessage,
                            text,
                        ),
                    anchor = anchor,
                    canAlwaysAllow = true,
                )
            },
            deadline = deadline,
            run = { deliver(null) },
        )
    }

    private suspend fun wait(
        args: JSONObject,
        deadline: AgentChatDeadline,
    ): JSONObject {
        val timeoutMillis = replyTimeoutMillis(args)
        val approvalId = args.textOf("approvalId").trim()
        if (approvalId.isNotEmpty()) return approvals.awaitApproval(approvalId, timeoutMillis, deadline)

        val target = chats.target(required(args, "runtimeId"))
        val ref = chats.chat(target, required(args, "sessionId"))
        chats.refuseBlocked(ref)
        val grants = access.grants(ref.runtimeId, ref.session.id)
        // The answer to a message the user let through goes back to whoever holds the ticket the
        // app gave for it; anything else is a read.
        val ticket = args.textOf("ticket").trim()
        if (!grants.allows(AgentChatGrant.READ) && !grants.allows(AgentChatGrant.SEND) && !chats.holdsTicket(ref.session.id, ticket)) {
            throw AgentChatRefused(WAIT_REFUSED_HINT)
        }
        chats.connect(target)
        val result = runs.awaitChat(target, ref, minOf(timeoutMillis, deadline.remainingMillis()))
        // While the turn runs the ticket keeps waiting with its holder; once it fetched the reply it is spent.
        if (result.getString("status") != "running") chats.useTicket(ref.session.id, ticket)
        return result
    }

    private suspend fun create(
        args: JSONObject,
        sender: AgentChatSender,
        deadline: AgentChatDeadline,
    ): JSONObject {
        val target = chats.target(required(args, "runtimeId"))
        val title = args.textOf("title").trim().takeIf(String::isNotEmpty)
        val text = args.textOf("message").trim().takeIf(String::isNotEmpty)
        if (title != null && title.length > AgentChatLimits.MAX_TITLE_CHARS) {
            throw AgentChatRefused("title is ${title.length} characters; keep it to ${AgentChatLimits.MAX_TITLE_CHARS}")
        }
        if (text != null && text.length > MAX_MESSAGE_CHARS) {
            throw AgentChatRefused("message is ${text.length} characters; keep it to $MAX_MESSAGE_CHARS")
        }
        // Asked of the user only for a chat that can be made, so the agent is ready first.
        chats.connect(target)
        val directory = args.textOf("workspacePath").trim().takeIf(String::isNotEmpty)?.let { resolveWorkspace(target, it) }
        val waitForReply = args.optBoolean("waitForReply", false) && text != null
        val anchor = chats.anchorFor(sender, null, target.id)
        val agent = agentText.agentName(target.agent)
        val from = fromLabel(sender)
        val note = agentText.deliveryNote(agentNameOf(sender), titleOf(sender))
        return approvals.approved(
            action = AgentChatAction.CREATE,
            dedupe = "create|${target.id}|$directory|$title|$text|$from",
            chat = null,
            anchor = anchor,
            card = { id ->
                request(
                    approvalId = id,
                    risk = "EXECUTING",
                    tag = card.create(agent),
                    details =
                        listOfNotNull(
                            from,
                            card.toNew(agent),
                            directory?.let(card::folder),
                            title?.let(card::title),
                            noAskingWarning(target),
                            text?.let { card.firstMessage },
                            text,
                        ),
                    anchor = anchor,
                    // Every new chat asks: there is nothing to remember.
                    canAlwaysAllow = false,
                )
            },
            deadline = deadline,
            run = {
                startChat(target, directory, title, text, note, sender, waitForReply, replyTimeoutMillis(args))
            },
        )
    }

    private suspend fun startChat(
        target: RuntimeTarget,
        directory: String?,
        title: String?,
        text: String?,
        note: String,
        sender: AgentChatSender,
        waitForReply: Boolean,
        replyTimeoutMillis: Long,
    ): JSONObject {
        chats.connect(target)
        val session =
            attempted("the chat could not be created") { target.createSession(title = title, directory = directory) }
        catalog.refresh()
        val ref = RuntimeSessionRef(runtimeId = target.id, agent = target.agent, session = session)
        if (text == null) return runs.resultOf(ref).put("status", "created").put("title", session.title.ifBlank { title.orEmpty() })
        // The user approved this chat together with its first message. From here on the chat asks
        // like any other.
        return runs
            .deliver(
                target,
                ref,
                agentMessage(AgentChatLimits.FIRST_HOP, access.maxHops, note, text, senderId(sender), sender.caller),
                carrySettings = false,
                waitForReply = waitForReply,
                replyTimeoutMillis = replyTimeoutMillis,
                callDeadline = null,
            ).put("created", true)
    }

    /** The folder a new chat runs in: one of the agent's projects, or the call is refused. */
    private suspend fun resolveWorkspace(
        target: RuntimeTarget,
        path: String,
    ): String {
        val wanted = path.trimEnd('/')
        val known =
            try {
                withTimeoutOrNull(AgentChatLimits.READ_TIMEOUT_MILLIS) { target.listWorkspaces() }.orEmpty()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                emptyList()
            }
        val match = known.firstOrNull { it.path.trimEnd('/') == wanted }?.path
        if (match != null) return match
        val projects = known.joinToString(transform = { it.path })
        val advice =
            if (projects.isEmpty()) {
                " Leave workspacePath out for its default."
            } else {
                " Leave it out for the default, or use one of: $projects"
            }
        throw AgentChatRefused("\"$path\" is not one of ${target.displayName}'s projects." + advice)
    }

    /** Shown where a message is going when nothing will ask before running what it is sent. */
    private fun noAskingWarning(target: RuntimeTarget): String? =
        when (target.sessionApproval) {
            SessionApproval.ASKS -> null
            SessionApproval.EDITS_AND_COMMANDS_PREAPPROVED, SessionApproval.NEVER_ASKS -> card.noAsking(target.displayName)
        }

    private fun fromLabel(sender: AgentChatSender): String =
        sender.ref?.let { card.from(card.chatLabel(agentText.agentName(it.agent), chats.chatTitle(it))) } ?: card.fromUnknown

    private fun agentNameOf(sender: AgentChatSender): String? = sender.ref?.let { agentText.agentName(it.agent) }

    private fun titleOf(sender: AgentChatSender): String? = sender.ref?.let(chats::chatTitle)

    /** The sender's chat as the delivered message may name, or null when the app does not know it. */
    private fun senderId(sender: AgentChatSender): String? = markableId(sender.ref?.session?.id)

    private fun request(
        approvalId: String,
        risk: String,
        tag: String,
        details: List<String>,
        anchor: AgentChatAnchor,
        canAlwaysAllow: Boolean,
    ): PermissionRequest = approvals.request(approvalId, risk, tag, details, anchor, canAlwaysAllow)

    private fun message(args: JSONObject): String {
        val text = args.textOf("message").trim()
        if (text.isEmpty()) throw AgentChatRefused("message is required")
        if (text.length > MAX_MESSAGE_CHARS) {
            throw AgentChatRefused("message is ${text.length} characters; keep it to $MAX_MESSAGE_CHARS")
        }
        return text
    }

    private fun required(
        args: JSONObject,
        key: String,
    ): String {
        val value = args.textOf(key).trim()
        if (value.isEmpty()) throw AgentChatRefused("$key is required")
        if (value.length > AgentChatLimits.MAX_ID_CHARS) throw AgentChatRefused("$key is too long")
        return value
    }

    /** How long a call that waits may wait, as the agent asked within the limit. */
    private fun replyTimeoutMillis(args: JSONObject): Long =
        args.optInt("timeoutSeconds", AgentChatLimits.DEFAULT_TIMEOUT_SECONDS)
            .coerceIn(1, AgentChatLimits.MAX_TIMEOUT_SECONDS) * 1000L

    private companion object {
        const val OFF_HINT = "Agent-to-agent messaging is off. The user can turn it on in AndCode under Settings > Agents & runtime."
        const val WAIT_REFUSED_HINT =
            "the chat's reply is not open to agents until the user allows reading it. Your own message's" +
                " answer is yours: pass the replyTicket that session_send or session_create returned, or use" +
                " session_send with waitForReply."
    }
}
