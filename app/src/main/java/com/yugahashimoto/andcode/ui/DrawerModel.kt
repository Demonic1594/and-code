package com.yugahashimoto.andcode.ui

import com.yugahashimoto.andcode.core.api.PullRequestStatus
import com.yugahashimoto.andcode.data.repository.RuntimeSessionRef
import com.yugahashimoto.andcode.runtime.RuntimeState
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.ui.components.SessionStatus

// What the drawer derives from the app's state, kept free of Compose so it can be unit tested.

private object DrawerModelLimits {
    /** How many chats the drawer lists. */
    const val RECENT_CHATS = 25
}

/**
 * The drawer's chat list: every runtime's top-level chats, newest first as the catalog orders them.
 *
 * Every runtime's chats, not just the selected one's: switching agent used to look like the history
 * had been wiped. Each row carries the runtime that owns it so opening one can switch. Subagent
 * chats are carried by the chat that started them ([DrawerRecentSession.subchats]) and do not count
 * towards the cap. Chats waiting out the undo window after a delete already look gone.
 */
internal fun drawerRecentSessions(
    allSessions: List<RuntimeSessionRef>,
    activeSessionIds: Set<String>,
    completedSessionIds: Set<String>,
    pendingDeletion: Set<String>,
    pullRequestStatuses: Map<String, List<PullRequestStatus>> = emptyMap(),
    timeLabel: (epochMillis: Long) -> String,
): List<DrawerRecentSession> {
    val (topLevel, children) =
        allSessions
            .filter { it.session.id !in pendingDeletion }
            .partition { it.session.parentId == null }
    val childrenByParent = children.groupBy { it.runtimeId to it.session.parentId }

    fun row(ref: RuntimeSessionRef): DrawerRecentSession {
        val session = ref.session
        val running = session.id in activeSessionIds
        val unread = session.id in completedSessionIds
        return DrawerRecentSession(
            id = session.id,
            title = session.title.ifBlank { session.slug ?: session.id },
            relativeTime = timeLabel(session.time.updated ?: session.time.created),
            directory = session.directory,
            isRunning = running,
            hasUnread = unread,
            status =
                when {
                    running -> SessionStatus.RUNNING
                    unread -> SessionStatus.COMPLETED_UNREAD
                    else -> SessionStatus.IDLE
                },
            runtimeId = ref.runtimeId,
            agent = ref.agent,
            pullRequest = pullRequestStatuses[session.id]?.firstOrNull(),
        )
    }

    return topLevel
        .take(DrawerModelLimits.RECENT_CHATS)
        .map { ref -> row(ref).copy(subchats = childrenByParent[ref.runtimeId to ref.session.id].orEmpty().map(::row)) }
}

/**
 * The sub-chats to draw under [session]: all of them while the user is in that chat or one of them
 * ([currentSessionId] is the chat itself for both), otherwise only those still running, so finished
 * subagents don't crowd the list.
 */
internal fun visibleSubchats(
    session: DrawerRecentSession,
    currentSessionId: String?,
): List<DrawerRecentSession> = if (session.id == currentSessionId) session.subchats else session.subchats.filter { it.isRunning }

/**
 * The chat the drawer highlights as the one you are in, or null when there is none.
 *
 * Only on the chat screen: elsewhere you are not in a chat. A chat being opened ([openingSessionId],
 * from the drawer, a notification or a link) counts before the chat screen has loaded it, since
 * loading waits for its agent to connect and the old chat's id stays in the chat state until then. A
 * subagent's transcript is listed only under its parent ([parentSessionId]), which stands for it;
 * [drawerCurrentSubchatId] names the sub-chat itself.
 */
internal fun drawerCurrentSessionId(
    onChatScreen: Boolean,
    openingSessionId: String?,
    openSessionId: String?,
    parentSessionId: String?,
): String? {
    if (!onChatScreen) return null
    return openingSessionId ?: parentSessionId ?: openSessionId
}

/** The sub-chat the drawer highlights under [drawerCurrentSessionId]'s chat, or null when none is open. */
internal fun drawerCurrentSubchatId(
    onChatScreen: Boolean,
    openingSessionId: String?,
    openSessionId: String?,
    parentSessionId: String?,
): String? = openSessionId.takeIf { onChatScreen && openingSessionId == null && parentSessionId != null }

/** The launcher shortcuts for the pinned chats among [recentSessions]. */
internal fun pinnedChatShortcuts(
    recentSessions: List<DrawerRecentSession>,
    pinnedSessionIds: Set<String>,
): List<PinnedChatShortcut> =
    recentSessions
        .filter { it.id in pinnedSessionIds }
        .map { PinnedChatShortcut(it.id, it.title, it.runtimeId) }

/**
 * Local agents that are actually provisioned. A target reports Unavailable while its agent is
 * missing, which is exactly the case the switcher must not offer. [states] is the observed state of
 * each target; a target not in it yet falls back to its current value.
 */
internal fun offeredDrawerAgents(
    runtimeTargets: List<RuntimeTarget>,
    states: Map<String, RuntimeState>,
): List<DrawerAgent> =
    runtimeTargets.mapNotNull { target ->
        val agent = target.agent ?: return@mapNotNull null
        val state = states[target.id] ?: target.state.value
        DrawerAgent(target.id, agent).takeIf { state !is RuntimeState.Unavailable }
    }

/** [collapsed] with [section] flipped between collapsed and expanded. */
internal fun toggledSection(
    collapsed: Set<String>,
    section: String,
): Set<String> = if (section in collapsed) collapsed - section else collapsed + section
