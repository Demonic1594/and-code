package com.yugahashimoto.andcode.feature.chat

/**
 * The text a streamed part gained since it was last seen, for a runtime that sends each text part
 * whole as it grows instead of as deltas (the on-device ACP runtime does). The token-speed meter
 * counts deltas, so without this it never read anything for those chats.
 */
internal class StreamedPartGrowth(
    private val maxParts: Int = MAX_PARTS,
) {
    private val lengths =
        object : LinkedHashMap<String, Int>(INITIAL_CAPACITY, LOAD_FACTOR, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?): Boolean = size > maxParts
        }

    /**
     * The text [partId] gained since the last call, or "" for a part seen for the first time (a
     * reopened chat's history did not stream now) or one that got shorter (a rewrite, not growth).
     */
    fun grown(
        partId: String,
        text: String,
    ): String {
        val previous = lengths.put(partId, text.length) ?: return ""
        return if (text.length > previous) text.substring(previous) else ""
    }

    fun clear() {
        lengths.clear()
    }

    private companion object {
        const val MAX_PARTS = 256
        const val INITIAL_CAPACITY = 16
        const val LOAD_FACTOR = 0.75f
    }
}
