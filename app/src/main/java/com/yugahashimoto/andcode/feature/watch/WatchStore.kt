package com.yugahashimoto.andcode.feature.watch

import org.json.JSONArray
import java.io.File

/** Where watches live between checks and across process restarts. */
interface WatchStore {
    fun all(): List<AgentWatch>

    fun get(id: String): AgentWatch? = all().firstOrNull { it.id == id }

    /** Applies [change] to the stored list under one lock and saves the result. */
    fun update(change: (List<AgentWatch>) -> List<AgentWatch>): List<AgentWatch>
}

/**
 * Keeps watches in one JSON file in the app's private storage (never in the guest-writable
 * workspace), written aside and renamed in so a crash mid-write leaves the previous list.
 *
 * Finished watches are kept for [keepFinishedMillis] so `watch_wait` and `watch_list` can still
 * report how they ended, then dropped.
 */
class JsonWatchStore(
    private val file: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val keepFinishedMillis: Long = KEEP_FINISHED_MILLIS,
) : WatchStore {
    private val lock = Any()
    private var cache: List<AgentWatch>? = null

    override fun all(): List<AgentWatch> = synchronized(lock) { load() }

    override fun update(change: (List<AgentWatch>) -> List<AgentWatch>): List<AgentWatch> =
        synchronized(lock) {
            val now = clock()
            val next = change(load()).filterNot { it.status.isFinal && !it.awaitsDelivery && now - finishedAt(it) > keepFinishedMillis }
            save(next)
            next
        }

    private fun finishedAt(watch: AgentWatch): Long = watch.event?.atMillis ?: watch.lastCheckedAtMillis ?: watch.createdAtMillis

    private fun load(): List<AgentWatch> {
        cache?.let { return it }
        val loaded =
            runCatching {
                if (!file.isFile) return@runCatching emptyList()
                val array = JSONArray(file.readText())
                (0 until array.length()).mapNotNull { index -> array.optJSONObject(index)?.let(AgentWatch::fromJson) }
            }.getOrDefault(emptyList())
        cache = loaded
        return loaded
    }

    private fun save(watches: List<AgentWatch>) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(JSONArray(watches.map(AgentWatch::toJson)).toString())
        if (!tmp.renameTo(file)) {
            file.writeText(tmp.readText())
            tmp.delete()
        }
        cache = watches
    }

    companion object {
        const val KEEP_FINISHED_MILLIS = 24 * 60 * 60_000L
    }
}
