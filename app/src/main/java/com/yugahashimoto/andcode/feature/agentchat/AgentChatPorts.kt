package com.yugahashimoto.andcode.feature.agentchat

import com.yugahashimoto.andcode.core.api.PermissionRequest
import com.yugahashimoto.andcode.core.api.QuestionRequest
import com.yugahashimoto.andcode.core.notification.RuntimeNotificationHelper
import com.yugahashimoto.andcode.data.repository.RuntimeActivityRepository
import com.yugahashimoto.andcode.data.repository.RuntimeCatalogRepository
import com.yugahashimoto.andcode.data.repository.RuntimeSessionRef
import com.yugahashimoto.andcode.data.settings.AgentChatGrant
import com.yugahashimoto.andcode.data.settings.AgentChatGrantCodec
import com.yugahashimoto.andcode.data.settings.AgentChatGrants
import com.yugahashimoto.andcode.data.settings.AppPreferencesRepository

/**
 * What the service needs from the app's record of what runs and what waits for the user. A port so
 * the service's decisions test without Android; [RepositoryAgentChatActivity] is the real one.
 */
interface AgentChatActivity {
    /** Shows an approval the app raised itself: the chat it is anchored to, the inbox, a notification. */
    suspend fun raisePermission(
        request: PermissionRequest,
        title: String?,
        runtimeId: String,
    )

    /** Takes such an approval back, answered or not. */
    fun resolvePermission(permissionId: String)

    fun isRunning(sessionId: String): Boolean

    /**
     * Records a turn the service started, as the chat screen does for one the user started, on
     * [runtimeId]: the chat's own, so the app follows the right agent's stream for its end.
     */
    fun markRunning(
        sessionId: String,
        runtimeId: String?,
    )

    /** Ends that turn: unread when it finished on its own, read when it never began. */
    fun markFinished(
        sessionId: String,
        unread: Boolean,
    )
}

class RepositoryAgentChatActivity(
    private val repository: RuntimeActivityRepository,
) : AgentChatActivity {
    override suspend fun raisePermission(
        request: PermissionRequest,
        title: String?,
        runtimeId: String,
    ) {
        repository.raisePermission(request, title, runtimeId)
    }

    override fun resolvePermission(permissionId: String) {
        repository.resolvePermission(permissionId)
    }

    override fun isRunning(sessionId: String): Boolean = sessionId in repository.state.value.activeSessionIds

    override fun markRunning(
        sessionId: String,
        runtimeId: String?,
    ) {
        repository.markSessionRunning(sessionId, runtimeId)
    }

    override fun markFinished(
        sessionId: String,
        unread: Boolean,
    ) {
        repository.markSessionFinished(sessionId, unread)
    }
}

/** Where the chats of every runtime come from for the service. */
interface AgentChatCatalog {
    fun sessions(): List<RuntimeSessionRef>

    /** The list may be behind (a chat was only just made): ask for a new one; the next call sees it. */
    fun refresh()
}

class RepositoryAgentChatCatalog(
    private val catalog: RuntimeCatalogRepository,
) : AgentChatCatalog {
    override fun sessions(): List<RuntimeSessionRef> = catalog.allSessions.value

    override fun refresh() {
        catalog.refreshSessionsOnly()
    }
}

/** The user's rules: whether agents may reach other chats at all, and what they may do with each. */
interface AgentChatAccessStore {
    val enabled: Boolean

    /**
     * How many messages may pass back and forth between agents answering each other before the next
     * is refused; see [AgentChatLimits.DEFAULT_MAX_HOPS].
     */
    val maxHops: Int

    fun grants(
        runtimeId: String,
        sessionId: String,
    ): AgentChatGrants

    /** Grants one favour for a chat for good, as "Always allow" on an approval does. */
    fun grant(
        runtimeId: String,
        sessionId: String,
        grant: AgentChatGrant,
    )
}

class PreferencesAgentChatAccess(
    private val preferences: AppPreferencesRepository,
) : AgentChatAccessStore {
    override val enabled: Boolean
        get() = preferences.state.value.agentChatEnabled

    override val maxHops: Int
        get() = preferences.state.value.agentChatMaxHops

    override fun grants(
        runtimeId: String,
        sessionId: String,
    ): AgentChatGrants =
        preferences.state.value.agentChatGrants[AgentChatGrantCodec.chatKey(runtimeId, sessionId)]?.let { AgentChatGrants.of(it) }
            ?: AgentChatGrants.ASKING

    override fun grant(
        runtimeId: String,
        sessionId: String,
        grant: AgentChatGrant,
    ) {
        preferences.setAgentChatGrant(runtimeId, sessionId, grant, allowed = true)
    }
}

/**
 * How a run the service started reaches the user while its runtime is not the one on screen: the
 * app's event stream follows only that one, so nobody else would show its approval or say it ended.
 */
interface AgentChatNotifier {
    fun asked(
        request: PermissionRequest,
        title: String?,
        runtimeId: String,
    )

    fun asked(
        request: QuestionRequest,
        title: String?,
        runtimeId: String,
    )

    fun finished(
        sessionId: String,
        title: String?,
        runtimeId: String,
    )

    fun failed(
        sessionId: String,
        message: String?,
        runtimeId: String,
    )
}

class AppAgentChatNotifier(
    private val notifications: RuntimeNotificationHelper,
) : AgentChatNotifier {
    override fun asked(
        request: PermissionRequest,
        title: String?,
        runtimeId: String,
    ) {
        notifications.notifyPermission(request, title, runtimeId)
    }

    override fun asked(
        request: QuestionRequest,
        title: String?,
        runtimeId: String,
    ) {
        notifications.notifyQuestion(request, title, runtimeId)
    }

    override fun finished(
        sessionId: String,
        title: String?,
        runtimeId: String,
    ) {
        notifications.notifySessionComplete(sessionId, title, runtimeId)
    }

    override fun failed(
        sessionId: String,
        message: String?,
        runtimeId: String,
    ) {
        notifications.notifySessionError(sessionId, message, runtimeId)
    }
}
