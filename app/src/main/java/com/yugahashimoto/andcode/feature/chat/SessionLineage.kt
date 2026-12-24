package com.yugahashimoto.andcode.feature.chat

/**
 * Which session started which, learned from the runtime's session events and from subagent tool
 * cards, so progress a subagent makes keeps the open parent chat's stall clock fresh while the
 * parent waits on it.
 */
internal class SessionLineage {
    private val parents = mutableMapOf<String, String>()

    /** Returns true when [childId]'s parent was not known before. */
    fun remember(
        childId: String,
        parentId: String?,
    ): Boolean {
        val child = childId.trim()
        val parent = parentId?.trim().orEmpty()
        if (child.isEmpty() || parent.isEmpty() || child == parent) return false
        return parents.put(child, parent) != parent
    }

    /** Whether [sessionId] was started, directly or through other subagents, by [ancestorId]. */
    fun isDescendantOf(
        sessionId: String,
        ancestorId: String,
    ): Boolean {
        val visited = mutableSetOf<String>()
        var current = parents[sessionId]
        while (current != null && visited.add(current)) {
            if (current == ancestorId) return true
            current = parents[current]
        }
        return false
    }
}
