package com.yugahashimoto.andcode.ui

/**
 * Archive and delete from the open chat's ⋮ menu: the same work as the drawer's (see
 * [com.yugahashimoto.andcode.data.repository.ChatLifecycleRepository]), plus leaving the chat, which
 * would otherwise stay on screen after it is gone from the list.
 *
 * The lifecycle calls come in as functions so this can be checked without a runtime.
 */
internal class OpenChatActions(
    /** The runtime that owns a chat, read before the action: an archived chat leaves the list it is read from. */
    private val ownerOf: (String) -> String?,
    /** The chat on screen now, which may have changed while an archive was on its way. */
    private val openChatId: () -> String?,
    /** Moves the screen to a new chat in the same project. */
    private val leaveChat: () -> Unit,
    /** Archives each chat on its runtime and gives back the ones that worked. */
    private val archiveChats: suspend (Map<String, String?>) -> Set<String>,
    /** Hides the chats now and deletes them after the undo window; gives back the ones it scheduled. */
    private val scheduleDelete: (Set<String>) -> Set<String>,
) {
    /**
     * Archives [sessionId] and, only once the runtime has done it, leaves the chat if it is still
     * the one on screen. Gives back the chat with its owner, for Undo to restore, or null when the
     * archive failed (the lifecycle's report says why) and the chat stays open.
     */
    suspend fun archive(sessionId: String): Map<String, String?>? {
        val owners = mapOf(sessionId to ownerOf(sessionId))
        if (sessionId !in archiveChats(owners)) return null
        if (openChatId() == sessionId) leaveChat()
        return owners
    }

    /**
     * Leaves [sessionId] if it is on screen, then schedules its delete. Gives back what was
     * scheduled, for Undo; empty when a delete of this chat was already waiting.
     */
    fun delete(sessionId: String): Set<String> {
        if (openChatId() == sessionId) leaveChat()
        return scheduleDelete(setOf(sessionId))
    }
}
