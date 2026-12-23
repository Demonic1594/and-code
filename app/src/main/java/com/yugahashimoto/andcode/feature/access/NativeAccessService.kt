package com.yugahashimoto.andcode.feature.access

import com.yugahashimoto.andcode.core.api.PermissionRequest
import com.yugahashimoto.andcode.feature.agentchat.AgentChatActivity
import com.yugahashimoto.andcode.feature.agentchat.AgentChatCatalog
import com.yugahashimoto.andcode.feature.agentchat.AppApprovals
import com.yugahashimoto.andcode.feature.chat.ToolRisks
import com.yugahashimoto.andcode.runtime.PermissionResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import java.util.UUID

/** What a tool may do with a path now. Each message is written for the agent that called it. */
sealed interface AccessCheck {
    data object Allowed : AccessCheck

    data class Denied(val message: String) : AccessCheck

    /** The user was asked (or already is): nothing was done, and the agent should call again once they answered. */
    data class Pending(val message: String) : AccessCheck
}

/** The words on an approval card, in the user's language. */
interface NativeAccessCardText {
    /** The card's tag: what the tool wants to do ("Install an APK"). */
    fun tag(tool: NativeTool): String

    /** The lines under it: the path, and what "Always" and "Deny always" will cover. */
    fun details(
        path: String,
        alwaysPattern: String,
    ): List<String>
}

/**
 * Lets AndCode's own tools reach paths outside `/workspace`, the way the runtimes' own permissions
 * do: [NativeAccessPolicy] answers what the user's rules already decide, and anything else becomes
 * an approval card in the calling chat, the inbox and a notification, with four answers.
 *
 * - Allow once: the next use of that path by that tool, within [GRANT_TTL_MILLIS].
 * - Allow always: an Allow rule for the folder the path is in ([NativeAccessPolicy.alwaysPattern]).
 * - Deny: that tool is refused that path for [REFUSAL_MILLIS], without asking again.
 * - Deny always: a Deny rule for the same folder.
 *
 * Nothing waits for the answer: the bridges answer within their own short time, so the call that
 * asked returns [AccessCheck.Pending] at once and the agent calls again after the user answered.
 * The rules can be changed in Settings; agents can neither read nor write them.
 */
class NativeAccessService(
    val rules: NativeAccessRules,
    private val activity: AgentChatActivity,
    private val catalog: AgentChatCatalog,
    private val text: NativeAccessCardText,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
) : AppApprovals, NativeAccessGate {
    private class Asked(
        val id: String,
        val tool: NativeTool,
        val target: AccessTarget,
    ) {
        val path: String get() = target.path
        val key: String get() = keyOf(tool, target)
    }

    private val lock = Any()
    private val asked = LinkedHashMap<String, Asked>()
    private val grantedUntil = mutableMapOf<String, Long>()
    private val refusedUntil = mutableMapOf<String, Long>()

    /**
     * Whether [tool] may use [path] now, for the chat [chat] (the bridge request's own claim; only
     * used to show the card there). An Allow-once grant is used up by the call that is told
     * [AccessCheck.Allowed]. With [ask] false, nothing is shown or used up: an undecided path is
     * only reported as [AccessCheck.Pending].
     */
    override fun check(
        tool: NativeTool,
        path: String,
        chat: String?,
        ask: Boolean,
    ): AccessCheck =
        when (val verdict = NativeAccessPolicy.decide(tool, path, rules.rules.value)) {
            AccessVerdict.Allow -> AccessCheck.Allowed
            is AccessVerdict.Deny -> AccessCheck.Denied(verdict.reason)
            AccessVerdict.Ask ->
                if (ask) ask(tool, clean(AccessTarget(path)), chat) else AccessCheck.Pending(UNDECIDED)
        }

    /**
     * Whether [tool] may use all of [targets] in one call. One that is refused refuses the call. Those
     * that no rule decides are asked about together, with one card: for the path itself when it is
     * one, else for the folder that holds them all.
     */
    override fun checkAll(
        tool: NativeTool,
        targets: List<AccessTarget>,
        chat: String?,
    ): AccessCheck {
        val rules = rules.rules.value
        val undecided = mutableListOf<AccessTarget>()
        targets.forEach { target ->
            when (val verdict = NativeAccessPolicy.decide(tool, target, rules)) {
                AccessVerdict.Allow -> Unit
                is AccessVerdict.Deny -> return AccessCheck.Denied(verdict.reason)
                AccessVerdict.Ask -> undecided += clean(target)
            }
        }
        val wanted = undecided.distinct()
        if (wanted.isEmpty()) return AccessCheck.Allowed
        wanted.singleOrNull()?.let { return ask(tool, it, chat) }
        val shared = AccessTarget(NativeAccessPolicy.commonFolder(wanted), folder = true)
        // Asked about as a folder, so what holds for a folder holds here: some of them can lie side by side with
        // what is never opened, or in no folder but the root.
        return when (val verdict = NativeAccessPolicy.decide(tool, shared, rules)) {
            is AccessVerdict.Deny -> AccessCheck.Denied(ONE_FOLDER.format(verdict.reason))
            else -> ask(tool, shared, chat)
        }
    }

    private fun clean(target: AccessTarget): AccessTarget = target.copy(path = requireNotNull(NativeAccessPolicy.canonical(target.path)))

    private fun ask(
        tool: NativeTool,
        target: AccessTarget,
        chat: String?,
    ): AccessCheck {
        val path = target.path
        val key = keyOf(tool, target)
        val now = clock()
        val session = chat?.let { id -> catalog.sessions().firstOrNull { it.session.id == id } }
        val request = Asked(ID_PREFIX + UUID.randomUUID().toString(), tool, target)
        // One lock for the check and the insert, so two calls for the same path raise one card.
        val settled =
            synchronized(lock) {
                grantedUntil.entries.removeAll { it.value <= now }
                refusedUntil.entries.removeAll { it.value <= now }
                when {
                    grantedUntil.remove(key) != null -> AccessCheck.Allowed
                    key in refusedUntil -> AccessCheck.Denied(REFUSED.format(path))
                    asked.values.any { it.key == key } -> AccessCheck.Pending(WAITING.format(path))
                    // Without a chat there is nowhere to show the card that would belong to it.
                    session == null -> AccessCheck.Denied(NO_CHAT.format(path) + if (tool == NativeTool.READ_FILES) OWN_READ_TOOL else "")
                    else -> {
                        asked[request.id] = request
                        null
                    }
                }
            }
        if (settled != null) {
            if (session == null && settled is AccessCheck.Denied) catalog.refresh()
            return settled
        }
        requireNotNull(session)
        scope.launch {
            try {
                activity.raisePermission(card(request, session.session.id), session.session.title.ifBlank { null }, session.runtimeId)
            } catch (cancellation: CancellationException) {
                synchronized(lock) { asked.remove(request.id) }
                throw cancellation
            } catch (_: Exception) {
                synchronized(lock) { asked.remove(request.id) }
                return@launch
            }
            delay(ASK_TTL_MILLIS)
            // Unanswered: the card goes, and the next call asks again.
            if (synchronized(lock) { asked.remove(request.id) } != null) activity.resolvePermission(request.id)
        }
        return AccessCheck.Pending(WAITING.format(path))
    }

    private fun card(
        request: Asked,
        sessionId: String,
    ): PermissionRequest {
        val pattern = NativeAccessPolicy.alwaysPattern(request.target)
        val risk =
            when (request.tool) {
                NativeTool.ANDROID_INSTALL_APK -> RISK_EXECUTING
                NativeTool.WATCH_FILE, NativeTool.READ_FILES -> RISK_READ_ONLY
            }
        return PermissionRequest(
            id = request.id,
            sessionId = sessionId,
            permission = text.tag(request.tool),
            patterns = text.details(request.path, pattern),
            metadata = mapOf(ToolRisks.APP_RAISED_RISK to JsonPrimitive(risk)),
            canAlwaysAllow = true,
            canDenyAlways = true,
        )
    }

    override fun owns(permissionId: String): Boolean = permissionId.startsWith(ID_PREFIX)

    override suspend fun respond(
        permissionId: String,
        response: PermissionResponse,
        remember: Boolean,
    ): Boolean {
        val request = synchronized(lock) { asked.remove(permissionId) } ?: return false
        val pattern = NativeAccessPolicy.alwaysPattern(request.target)
        val now = clock()
        when (response) {
            PermissionResponse.ONCE -> synchronized(lock) { grantedUntil[request.key] = now + GRANT_TTL_MILLIS }
            PermissionResponse.ALWAYS -> rules.save(AccessRule(request.tool.id, pattern, AccessEffect.ALLOW))
            PermissionResponse.REJECT ->
                if (remember) {
                    rules.save(AccessRule(request.tool.id, pattern, AccessEffect.DENY))
                } else {
                    synchronized(lock) { refusedUntil[request.key] = now + REFUSAL_MILLIS }
                }
        }
        activity.resolvePermission(permissionId)
        return true
    }

    companion object {
        /** Every one of these approvals' ids starts with this. */
        const val ID_PREFIX = AppApprovals.NATIVE_ACCESS_ID_PREFIX
        const val GRANT_TTL_MILLIS = 10 * 60_000L
        const val REFUSAL_MILLIS = 10 * 60_000L
        const val ASK_TTL_MILLIS = 30 * 60_000L

        // ToolRisk names, as an approval of the app's states them (see ToolRisks.APP_RAISED_RISK).
        private const val RISK_EXECUTING = "EXECUTING"
        private const val RISK_READ_ONLY = "READ_ONLY"

        private const val WAITING =
            "%s is outside /workspace, so AndCode asked the user whether this tool may use it. Nothing was done yet:" +
                " tell the user, and call this tool again once they answered."
        private const val UNDECIDED = "no rule decides this path yet"
        private const val REFUSED =
            "the user refused access to %s a moment ago. Do not retry; ask them in your reply, or use a path under /workspace."
        private const val NO_CHAT =
            "%s is outside /workspace and AndCode could not tell which chat is asking, so it could not ask the user." +
                " Use a path under /workspace, or ask the user to allow it in AndCode's settings (Native tool access)."

        private const val OWN_READ_TOOL = " Or read it with your own read tool, which has its own permissions."
        private const val ONE_FOLDER =
            "these paths have only a folder in common that cannot be asked about (%s)." +
                " Name one of them per call, or the paths of one folder."

        // A folder's key ends in a slash: an answer for a file is none for a folder that takes its name.
        private fun keyOf(
            tool: NativeTool,
            target: AccessTarget,
        ): String = "${tool.id}|${target.path}${if (target.folder) "/" else ""}"
    }
}

/** What a bridge asks before one of AndCode's own tools uses a path; [NativeAccessService] in the app. */
fun interface NativeAccessGate {
    /** See [NativeAccessService.check]. */
    fun check(
        tool: NativeTool,
        path: String,
        chat: String?,
        ask: Boolean,
    ): AccessCheck

    fun check(
        tool: NativeTool,
        path: String,
        chat: String?,
    ): AccessCheck = check(tool, path, chat, ask = true)

    /** See [NativeAccessService.checkAll]; without rules of its own, each path as [check] says. */
    fun checkAll(
        tool: NativeTool,
        targets: List<AccessTarget>,
        chat: String?,
    ): AccessCheck = targets.map { check(tool, it.path, chat) }.firstOrNull { it != AccessCheck.Allowed } ?: AccessCheck.Allowed

    companion object {
        /** The workspace only, as before there were rules: anything else is refused without asking. */
        val WORKSPACE_ONLY =
            NativeAccessGate { tool, path, _, _ ->
                when (val verdict = NativeAccessPolicy.decide(tool, path, emptyList())) {
                    AccessVerdict.Allow -> AccessCheck.Allowed
                    is AccessVerdict.Deny -> AccessCheck.Denied(verdict.reason)
                    AccessVerdict.Ask -> AccessCheck.Denied("$path is outside /workspace")
                }
            }
    }
}
