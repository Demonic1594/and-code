package com.yugahashimoto.andcode.feature.agentchat

import com.yugahashimoto.andcode.core.api.PermissionRequest
import com.yugahashimoto.andcode.data.repository.RuntimeSessionRef
import com.yugahashimoto.andcode.data.settings.AgentChatGrant
import com.yugahashimoto.andcode.feature.chat.ToolRisks
import com.yugahashimoto.andcode.runtime.PermissionResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONObject
import java.util.UUID

/**
 * The approvals the app raises itself for agents, and what each does once the user answers. An
 * approval is a `PermissionRequest` like any other, so it shows as a card in the chat it is
 * anchored to, in the inbox and as a notification, and is answered from there through
 * [AppApprovals]; here is what waits for that answer.
 *
 * The call that raised one waits for the action within its own budget. Past that the approval
 * stays open for the user for [AgentChatTiming.approvalTtlMillis]; the action runs when the answer
 * comes, and the agent learns what it did by asking again with the approval's id.
 */
internal class AgentChatApprovals(
    private val scope: CoroutineScope,
    private val activity: AgentChatActivity,
    private val access: AgentChatAccessStore,
    private val timing: AgentChatTiming,
) : AppApprovals {
    private class Approval(
        val id: String,
        val dedupe: String,
        /** Set for the chat when the answer is "Always allow"; null when the call has nothing to remember. */
        val grant: AgentChatGrant?,
        val grantTo: Pair<String, String>?,
        val createdAt: Long,
        val answer: CompletableDeferred<PermissionResponse> = CompletableDeferred(),
        /** Completed with what the call did once the user has answered and it has run. */
        val settled: CompletableDeferred<JSONObject> = CompletableDeferred(),
        var settledAt: Long? = null,
    )

    private val lock = Any()
    private val approvals = LinkedHashMap<String, Approval>()

    /** Until when the user's refusal of a request stands, by what was asked. */
    private val refusedUntil = mutableMapOf<String, Long>()

    /**
     * Asks the user, then runs [run] once the answer is allow. [card] is what the chat, the inbox
     * and the notification show, once its id is known. A request identical to one still waiting is
     * shown once, however often and however close together the agent repeats it.
     */
    suspend fun approved(
        action: AgentChatAction,
        dedupe: String,
        chat: RuntimeSessionRef?,
        anchor: AgentChatAnchor,
        card: (approvalId: String) -> PermissionRequest,
        deadline: AgentChatDeadline,
        run: suspend () -> JSONObject,
    ): JSONObject {
        val grant =
            when (action) {
                AgentChatAction.READ -> AgentChatGrant.READ
                AgentChatAction.SEND -> AgentChatGrant.SEND
                AgentChatAction.CREATE -> null
            }
        val cooldown = cooldownOf(action, anchor, chat)
        var fresh: Approval? = null
        // Found or made under one hold of the lock: two identical requests arriving together get one card.
        val approval =
            synchronized(lock) {
                approvals.values.firstOrNull { it.dedupe == dedupe && it.settledAt == null }
                    ?: newApprovalLocked(dedupe, grant, chat, cooldown).also { fresh = it }
            }
        // Outside the lock: this suspends, and only the request that made the approval does it.
        fresh?.let { start(it, anchor, card, cooldown, run) }
        return withTimeoutOrNull(deadline.remainingMillis()) { approval.settled.await() } ?: pendingResult(approval)
    }

    /**
     * What became of the call an approval was raised for: waited for up to [timeoutMillis], within
     * what is left of the call ([deadline]). Still waiting is said as `pending_approval`.
     */
    suspend fun awaitApproval(
        approvalId: String,
        timeoutMillis: Long,
        deadline: AgentChatDeadline,
    ): JSONObject {
        val approval = synchronized(lock) { approvals[approvalId] }
        if (approval == null || !owns(approvalId)) throw AgentChatRefused(APPROVAL_UNKNOWN_HINT)
        val result =
            withTimeoutOrNull(minOf(timeoutMillis, deadline.remainingMillis())) { approval.settled.await() }
                ?: return JSONObject().put("status", "pending_approval").put("approvalId", approval.id)
        // A read answers with what it read, not with a state; the agent still gets one to go by.
        if (!result.has("status")) result.put("status", "done")
        return result.put("approvalId", approval.id)
    }

    /** Makes and files the approval; refuses when the user just said no to this, or too much is already waiting. */
    private fun newApprovalLocked(
        dedupe: String,
        grant: AgentChatGrant?,
        chat: RuntimeSessionRef?,
        cooldown: String,
    ): Approval {
        val time = timing.now()
        pruneLocked(time)
        refusedUntil[cooldown]?.let { until ->
            if (until > time) throw AgentChatRefused(REFUSED_AGAIN_HINT)
            refusedUntil -= cooldown
        }
        val waiting = approvals.values.count { it.settledAt == null }
        if (waiting >= AgentChatLimits.MAX_PENDING_APPROVALS) {
            throw AgentChatRefused("$waiting requests are already waiting for the user; wait for an answer before asking again.")
        }
        val approval =
            Approval(
                id = AppApprovals.ID_PREFIX + UUID.randomUUID().toString(),
                dedupe = dedupe,
                grant = grant,
                grantTo = chat?.let { it.runtimeId to it.session.id },
                createdAt = time,
            )
        approvals[approval.id] = approval
        return approval
    }

    /** Shows it to the user and watches for the answer, then runs the call and takes the card back. */
    private suspend fun start(
        approval: Approval,
        anchor: AgentChatAnchor,
        card: (approvalId: String) -> PermissionRequest,
        cooldown: String,
        run: suspend () -> JSONObject,
    ) {
        try {
            activity.raisePermission(card(approval.id), anchor.title, anchor.runtimeId)
        } catch (cancellation: CancellationException) {
            forget(approval)
            throw cancellation
        } catch (failure: Exception) {
            // Nothing was shown, so nobody will answer: tell the caller and stop counting it as waiting.
            forget(approval)
            approval.settled.complete(
                JSONObject().put("status", "failed").put("error", "the approval could not be shown: ${described(failure)}"),
            )
            return
        }
        scope.launch {
            val result =
                when (val answer = withTimeoutOrNull(timing.approvalTtlMillis) { approval.answer.await() }) {
                    PermissionResponse.REJECT -> {
                        synchronized(lock) { refusedUntil[cooldown] = timing.now() + AgentChatLimits.REFUSAL_COOLDOWN_MILLIS }
                        JSONObject().put("status", "rejected")
                    }
                    // Not answered in time: the card and the notification go, nothing runs, and a
                    // late answer is not taken.
                    null -> {
                        approval.answer.complete(PermissionResponse.REJECT)
                        JSONObject().put("status", "expired")
                    }
                    PermissionResponse.ONCE -> allowed(run)
                    PermissionResponse.ALWAYS -> {
                        approval.grantTo?.let { (runtimeId, sessionId) -> approval.grant?.let { access.grant(runtimeId, sessionId, it) } }
                        allowed(run)
                    }
                }
            synchronized(lock) { approval.settledAt = timing.now() }
            approval.settled.complete(result)
            activity.resolvePermission(approval.id)
        }
    }

    /** The action once the user said yes, unless they switched the whole feature off while the card waited. */
    private suspend fun allowed(run: suspend () -> JSONObject): JSONObject =
        if (access.enabled) {
            perform(run)
        } else {
            JSONObject().put("status", "failed").put("error", TURNED_OFF_HINT)
        }

    /** The action, with a refusal of the agent turned into a result so it is told rather than left waiting. */
    private suspend fun perform(run: suspend () -> JSONObject): JSONObject =
        try {
            run()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (refused: AgentChatRefused) {
            JSONObject().put("status", "failed").put("error", refused.message)
        } catch (failure: Exception) {
            JSONObject().put("status", "failed").put("error", described(failure))
        }

    private fun pendingResult(approval: Approval): JSONObject =
        JSONObject()
            .put("status", "pending_approval")
            .put("approvalId", approval.id)
            .put("hint", PENDING_HINT.format(timing.approvalTtlMillis / 60_000))

    /**
     * What the chat, the inbox and the notification show. [risk] names a `ToolRisk`, which an
     * approval of the app's has to state itself: there is no tool call to read it off.
     */
    fun request(
        approvalId: String,
        risk: String,
        tag: String,
        details: List<String>,
        anchor: AgentChatAnchor,
        canAlwaysAllow: Boolean,
    ): PermissionRequest =
        PermissionRequest(
            id = approvalId,
            sessionId = anchor.sessionId,
            permission = tag,
            patterns = details,
            metadata = mapOf(ToolRisks.APP_RAISED_RISK to JsonPrimitive(risk)),
            canAlwaysAllow = canAlwaysAllow,
        )

    private fun cooldownOf(
        action: AgentChatAction,
        anchor: AgentChatAnchor,
        chat: RuntimeSessionRef?,
    ): String = "${action.name}|${anchor.sessionId}|${chat?.session?.id.orEmpty()}"

    /** Drops what outlived its time: answered approvals past [AgentChatLimits.RESULT_TTL_MILLIS], and refusals that no longer stand. */
    private fun pruneLocked(time: Long) {
        approvals.entries.removeAll { (_, approval) -> approval.settledAt?.let { time - it > AgentChatLimits.RESULT_TTL_MILLIS } == true }
        refusedUntil.entries.removeAll { (_, until) -> until <= time }
    }

    /** Takes an approval that was never shown out of the waiting ones; its caller is told it failed. */
    private fun forget(approval: Approval) {
        synchronized(lock) {
            approvals.remove(approval.id)
            approval.settledAt = timing.now()
        }
    }

    override fun owns(permissionId: String): Boolean = permissionId.startsWith(AppApprovals.ID_PREFIX)

    override suspend fun respond(
        permissionId: String,
        response: PermissionResponse,
        remember: Boolean,
    ): Boolean = synchronized(lock) { approvals[permissionId] }?.answer?.complete(response) == true

    private companion object {
        const val PENDING_HINT =
            "The user has not answered yet, so nothing has happened. The approval stays open in AndCode for %d minutes:" +
                " call session_wait with this approvalId to wait for it, which returns what the call then did." +
                " Sending the same request again only waits on this same approval."
        const val TURNED_OFF_HINT = "the user switched Agent-to-agent messaging off in AndCode before answering, so nothing was done."
        const val APPROVAL_UNKNOWN_HINT =
            "no approval with that id is known here: it expired, or AndCode restarted. Ask the user in your reply."
        const val REFUSED_AGAIN_HINT =
            "the user refused your last request of this kind for this chat a moment ago, so they were not asked again." +
                " Ask them in your reply instead."
    }
}
