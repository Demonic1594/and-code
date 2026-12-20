package com.yugahashimoto.andcode.feature.agentchat

import com.yugahashimoto.andcode.data.repository.RuntimeSessionRef
import com.yugahashimoto.andcode.data.settings.AgentChatGrant
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.RuntimeRegistry
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.SessionApproval
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Lets an agent reach the user's other chats, on any agent on this device: the app side of the
 * built-in `and-code-sessions` MCP server (`andcode-sessions-mcp.py`), which reaches it through
 * [AgentChatBridge].
 *
 * Nothing here trusts the caller. The feature is off until the user turns it on
 * ([AgentChatAccessStore.enabled]); a chat the user blocked is not listed, read, asked or messaged;
 * and each chat asks before it is read, asked or messaged until the user allows that for it, through
 * "Always allow" on an approval or the Tools panel. Starting a new chat always asks.
 *
 * What an agent says of itself (the request's `chat`, and the `caller` word its MCP server makes up)
 * is only that, a claim: it names the sender to the user, decides where the card shows, and tells
 * an agent asking a chat again from one answering back. Nothing is allowed on a claim. The one
 * thing that lets a caller fetch a reply without an allow to read the chat is the ticket the app
 * itself handed out for the message the user approved.
 *
 * A chat that is running a turn is not sent into ([AgentChats.isBusy] is read as busy). What
 * happens to the message then is the sender's `whenBusy`: held by the app until the chat is free,
 * which is the default; steered into the running turn where the agent can take one; or refused.
 * An agent never interrupts a turn.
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
    private val holds = AgentChatHolds(chats, runs, scope, timing)
    private val asks = AgentChatAsks(runs, scope, timing.now)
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
            "ask" -> ask(args, sender, deadline)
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
                approvals.request(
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
        val plan = planForBusy(target, ref, whenBusyOf(args))
        // Before the user is asked: one more than a chat takes would only be refused once approved.
        if (plan.hold && holds.isFull(ref.session.id)) {
            throw AgentChatRefused(holds.fullReason(chats.chatTitle(ref), AgentChatLimits.HELD_PER_CHAT))
        }
        val hop = chats.nextHop(target, ref, sender)
        chats.admit(ref)
        val note = deliveryNoteFor(sender)
        val outgoing =
            Outgoing(
                target,
                ref,
                sender,
                text,
                note,
                agentMessage(hop, access.maxHops, note, text, senderId(sender), sender.caller),
                args.optBoolean("waitForReply", false),
                replyTimeoutMillis(args),
            )
        val anchor = chats.anchorFor(sender, ref, target.id)
        val title = chats.chatTitle(ref)
        val agent = agentText.agentName(ref.agent)
        val from = fromLabel(sender)
        val deliver: suspend (AgentChatDeadline?) -> JSONObject = { callDeadline -> deliverWhenAllowed(plan, outgoing, callDeadline) }
        if (access.grants(ref.runtimeId, ref.session.id).allows(AgentChatGrant.SEND)) return deliver(deadline)
        return approvals.approved(
            action = AgentChatAction.SEND,
            dedupe = "send|${ref.runtimeId}|${ref.session.id}|$from|${text.hashCode()}",
            chat = ref,
            anchor = anchor,
            card = { id ->
                approvals.request(
                    approvalId = id,
                    risk = "EXECUTING",
                    tag = card.send(card.target(title, agent)),
                    details =
                        listOfNotNull(
                            from,
                            card.to(card.chatLabel(agent, title)),
                            ref.session.directory?.let(card::folder),
                            noAskingWarning(target),
                            // The chat is working: the card says so, and that the message will wait for it.
                            if (plan.hold) card.willWait(agent) else null,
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

    /** What a message does about a chat that is running a turn: [hold] keeps it for the chat, or it is steered into the turn. */
    private data class BusyPlan(
        val refuse: Boolean,
        val askedToSteer: Boolean,
        val canSteer: Boolean,
        val hold: Boolean,
    )

    /**
     * From what the sender asked and the agent can do. An agent that would rather try again itself
     * is told at once that the chat is busy, before anything is asked of the user, as it always was.
     */
    private suspend fun planForBusy(
        target: RuntimeTarget,
        ref: RuntimeSessionRef,
        asked: AgentChatWhenBusy,
    ): BusyPlan {
        val busy = chats.isBusy(target, ref)
        if (busy && asked == AgentChatWhenBusy.REFUSE) chats.ensureIdle(target, ref)
        // A steer goes into the running turn where the agent can take one; where it cannot, the message is held.
        val askedToSteer = asked == AgentChatWhenBusy.STEER
        val canSteer = target.capabilities.supportsSteering
        return BusyPlan(
            refuse = asked == AgentChatWhenBusy.REFUSE,
            askedToSteer = askedToSteer,
            canSteer = canSteer,
            hold = busy && !(askedToSteer && canSteer),
        )
    }

    /** A message the user allowed on its way into a chat, and what it was wrapped in. */
    private inner class Outgoing(
        val target: RuntimeTarget,
        val ref: RuntimeSessionRef,
        val sender: AgentChatSender,
        val text: String,
        val note: String,
        val delivered: String,
        val waitForReply: Boolean,
        val replyTimeoutMillis: Long,
    ) {
        /**
         * Into the chat now, with the chat's last settings. On the line, the caller's own time is the
         * limit ([callDeadline]); once it has given up waiting, the reply gets the whole allowance.
         */
        suspend fun now(callDeadline: AgentChatDeadline?): JSONObject =
            runs.deliver(target, ref, delivered, true, waitForReply, replyTimeoutMillis, callDeadline)

        /**
         * Into the chat, read as free a moment ago. Null where a turn began in that moment, the user's
         * own as like as not: nothing went in, and the message is kept for the chat as it would have been.
         */
        suspend fun nowUnlessBusy(callDeadline: AgentChatDeadline?): JSONObject? {
            val sent = runCatching { now(callDeadline) }
            val failure = sent.exceptionOrNull()
            if (failure != null && failure !is AgentChatBusy) throw failure
            return sent.getOrNull()
        }

        /**
         * Keeps the message for the busy chat until it is free ([AgentChatHolds]), and answers at
         * once with the ticket its sender fetches the reply with. The limits are looked at again
         * when the message goes in, since the chat may have got others meanwhile, and the hop it
         * carries is the one it has then.
         */
        fun hold(askedToSteer: Boolean): JSONObject {
            val ticket = UUID.randomUUID().toString()
            holds.hold(
                HeldMessage(
                    ticket,
                    target,
                    ref,
                    timing.now(),
                ) {
                    if (!access.enabled) throw AgentChatRefused(OFF_HINT)
                    chats.refuseBlocked(ref)
                    val hop = chats.nextHop(target, ref, sender)
                    chats.admit(ref)
                    runs.deliver(
                        target,
                        ref,
                        agentMessage(hop, access.maxHops, note, text, senderId(sender), sender.caller),
                        carrySettings = true,
                        waitForReply = false,
                        replyTimeoutMillis = 0,
                        callDeadline = null,
                        heldTicket = ticket,
                    )
                },
            )
            val steerNote =
                if (askedToSteer) {
                    "${target.displayName} could not take the message into its running turn, so this one is held" +
                        " and goes in when the chat is free."
                } else {
                    null
                }
            return heldResult(runs, ref, ticket, steerNote)
        }
    }

    /**
     * Puts the message where it goes, read again at that moment: the chat may have started or ended
     * a turn while the user was asked. Into the chat when it is free, or kept for it where a turn
     * begins in the moment before the message goes in; into its running turn where the agent can
     * take it; else kept for the chat ([AgentChatHolds]).
     */
    private suspend fun deliverWhenAllowed(
        plan: BusyPlan,
        outgoing: Outgoing,
        callDeadline: AgentChatDeadline?,
    ): JSONObject {
        // "refuse" keeps nothing: a turn that began while the user thought about it is refused by the send
        // itself, which reads the chat once more.
        if (plan.refuse) return outgoing.now(callDeadline)
        val busy = chats.isBusy(outgoing.target, outgoing.ref)
        // Into the chat while it is free; kept where a turn begins in the moment before the message goes in.
        val sent = if (busy) null else outgoing.nowUnlessBusy(callDeadline)
        if (sent != null) return sent
        // A running turn that cannot take the message just then, as it ends, leaves it held.
        return if (plan.askedToSteer && plan.canSteer) {
            steerIntoRunningTurn(outgoing.target, outgoing.ref, outgoing.delivered, chats, runs) ?: outgoing.hold(askedToSteer = true)
        } else {
            outgoing.hold(plan.askedToSteer)
        }
    }

    /** What the agent asked be done with a message for a busy chat; held, where it said nothing. */
    private fun whenBusyOf(args: JSONObject): AgentChatWhenBusy {
        val asked = args.textOf("whenBusy").trim()
        if (asked.isEmpty()) return AgentChatWhenBusy.HOLD
        return AgentChatWhenBusy.entries.firstOrNull { it.name.equals(asked, ignoreCase = true) }
            ?: throw AgentChatRefused("whenBusy must be hold, steer or refuse")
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
        // app gave for it; anything else is a read. A message kept for a busy chat has one too, and
        // so has a question asked beside the chat: that one brings its answer, not a turn.
        val ticket = args.textOf("ticket").trim()
        val held = holds.find(ref.session.id, ticket)
        val asked = asks.knows(ref.session.id, ticket)
        val mayRead = grants.allows(AgentChatGrant.READ) || grants.allows(AgentChatGrant.SEND)
        val ownTicket = chats.holdsTicket(ref.session.id, ticket) || held != null || asked
        // A ticket nobody knows is not the same as no right to read: held messages live in memory, and
        // an answer is fetched once. Said plainly, so the agent does not pass the same ticket again.
        if (!mayRead && !ownTicket) throw AgentChatRefused(if (ticket.isEmpty()) WAIT_REFUSED_HINT else UNKNOWN_TICKET_HINT)
        chats.connect(target)
        val waitMillis = minOf(timeoutMillis, deadline.remainingMillis())
        val settled =
            when {
                asked -> asks.await(ref.session.id, ticket, waitMillis) ?: stillComingResult(runs, ref, ticket)
                held != null -> keptMessageOutcome(held, ref, ticket, waitMillis)
                else -> null
            }
        if (settled != null) return settled
        // With what the call has left, as the wait before it did: a kept message can have taken most of
        // the call to go in, and the guest gives up on a call at 75 seconds.
        val result = runs.awaitChat(target, ref, minOf(timeoutMillis, deadline.remainingMillis()))
        // While the turn runs the ticket keeps waiting with its holder; once it fetched the reply it is spent.
        if (result.getString("status") != "running") chats.useTicket(ref.session.id, ticket)
        return result
    }

    /**
     * What `session_wait` answers for a message that was kept for a busy chat ([HeldMessage]): how it
     * stands while it is not in yet, and why it never went in if so. Null once it went in: the turn
     * it started is what is waited for then.
     */
    private suspend fun keptMessageOutcome(
        held: HeldMessage,
        ref: RuntimeSessionRef,
        ticket: String,
        waitMillis: Long,
    ): JSONObject? {
        if (!held.awaitRelease(waitMillis)) return stillHeldResult(runs, ref, ticket)
        val why = held.dropped ?: return null
        holds.told(held)
        return droppedResult(runs, ref, ticket, why)
    }

    /**
     * Asks [ref]'s agent [question] beside the chat, on a copy of it that is deleted after
     * (`askAside`): the chat itself is not touched and need not be free. Approved like a read, since
     * nothing is changed and nothing is added to any chat. The answer comes back within the time
     * the agent asked for; past that the call says it is still coming and the ticket brings it.
     */
    private suspend fun ask(
        args: JSONObject,
        sender: AgentChatSender,
        deadline: AgentChatDeadline,
    ): JSONObject {
        val target = chats.target(required(args, "runtimeId"))
        val ref = chats.chat(target, required(args, "sessionId"))
        val question = message(args, key = "question")
        chats.refuseBlocked(ref)
        if (!answersAside(target)) {
            throw AgentChatRefused(
                "${target.displayName} does not answer questions beside a chat; send it as a message with session_send instead",
            )
        }
        chats.connect(target)
        val timeoutMillis = replyTimeoutMillis(args)
        val anchor = chats.anchorFor(sender, ref, target.id)
        val title = chats.chatTitle(ref)
        val agent = agentText.agentName(ref.agent)
        val from = fromLabel(sender)
        val asked: suspend (Long) -> JSONObject = { waitMillis ->
            val ticket = asks.start(ref) { target.askAside(ref.session.id, question) }
            asks.await(ref.session.id, ticket, waitMillis) ?: stillComingResult(runs, ref, ticket)
        }
        if (access.grants(
                ref.runtimeId,
                ref.session.id,
            ).allows(AgentChatGrant.READ)
        ) {
            return asked(minOf(timeoutMillis, deadline.remainingMillis()))
        }
        return approvals.approved(
            action = AgentChatAction.READ,
            dedupe = "ask|${ref.runtimeId}|${ref.session.id}|$from|${question.hashCode()}",
            chat = ref,
            anchor = anchor,
            card = { id ->
                approvals.request(
                    approvalId = id,
                    risk = "READ_ONLY",
                    tag = card.ask(card.target(title, agent)),
                    details = listOfNotNull(from, card.to(card.chatLabel(agent, title)), question),
                    anchor = anchor,
                    canAlwaysAllow = true,
                )
            },
            deadline = deadline,
            run = { asked(timeoutMillis) },
        )
    }

    /**
     * Whether [target]'s agent answers questions beside a chat. The on-device OpenCode says only
     * once it is up, and nothing else brings it up for a question: a listing does, as the chat
     * screen's does at the start, so one is asked for first where it has not said yet. Where that
     * fails, the agent is reached for as any call reaches one, which says why it could not be; where
     * it does not end in time, the agent is said to be still starting.
     */
    private suspend fun answersAside(target: RuntimeTarget): Boolean {
        val said = target.capabilities.sideQuestions
        // Any other agent says now, once and for all: no listing is spent on one that answers none.
        if (said || target.agent != LocalAgent.OPEN_CODE) return said
        // A failure here is the agent not up, or not there. A cancellation passes on.
        val listed =
            runCatching {
                withTimeoutOrNull(
                    AgentChatLimits.CONNECT_TIMEOUT_MILLIS,
                ) { target.listSessions(null) }
            }
        val failure = listed.exceptionOrNull()
        if (failure is CancellationException) throw failure
        when {
            // Reached for as any call reaches an agent, which says why it could not be.
            failure != null -> chats.connect(target)
            // Not up in the time a listing is given: said so, rather than sent to session_send, which would wait as long.
            listed.getOrNull() == null ->
                throw AgentChatRefused("${target.displayName} is still starting; call session_ask again in a moment")
        }
        return target.capabilities.sideQuestions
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
        val note = deliveryNoteFor(sender)
        return approvals.approved(
            action = AgentChatAction.CREATE,
            dedupe = "create|${target.id}|$directory|$title|$text|$from",
            chat = null,
            anchor = anchor,
            card = { id ->
                approvals.request(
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

    /** The sentence put before a delivered message, naming the sender's chat and agent where the app knows them. */
    private fun deliveryNoteFor(sender: AgentChatSender): String =
        agentText.deliveryNote(sender.ref?.let { agentText.agentName(it.agent) }, sender.ref?.let(chats::chatTitle))

    /** The sender's chat as the delivered message may name, or null when the app does not know it. */
    private fun senderId(sender: AgentChatSender): String? = markableId(sender.ref?.session?.id)

    /** The words an agent sends, under [key]: a message's length is a question's too. */
    private fun message(
        args: JSONObject,
        key: String = "message",
    ): String {
        val text = args.textOf(key).trim()
        if (text.isEmpty()) throw AgentChatRefused("$key is required")
        if (text.length > MAX_MESSAGE_CHARS) {
            throw AgentChatRefused("$key is ${text.length} characters; keep it to $MAX_MESSAGE_CHARS")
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
        const val UNKNOWN_TICKET_HINT =
            "No message of yours is known here by that replyTicket: AndCode restarted, or its answer was already fetched," +
                " or it has expired. Send the message again, or ask the question again with session_ask."
        const val WAIT_REFUSED_HINT =
            "the chat's reply is not open to agents until the user allows reading it. Your own message's" +
                " answer is yours: pass the replyTicket that session_send, session_create or session_ask" +
                " returned, or use session_send with waitForReply."
    }
}
