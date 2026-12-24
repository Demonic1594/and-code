package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Keeps clean-up away from an install that is using the runtime's folders.
 *
 * Every install that downloads into or reads from `runtime/cache` runs inside [whileInstalling].
 * [whenIdle] does nothing while one is running, and an install that starts during it waits until it
 * is done, so neither side ever sees the other's half-finished files. The storage screen empties the
 * cache itself; see `feature/storage`.
 */
internal object RuntimeCacheGuard {
    private val lock = Any()
    private var installs = 0

    suspend fun <T> whileInstalling(block: suspend () -> T): T {
        synchronized(lock) { installs++ }
        try {
            return block()
        } finally {
            synchronized(lock) { installs-- }
        }
    }

    /**
     * Runs [block] only while no install is running, and returns null without running it
     * otherwise. An install that starts meanwhile waits for [block] to finish.
     */
    fun <T> whenIdle(block: () -> T): T? = synchronized(lock) { if (installs > 0) null else block() }
}

/**
 * Runs [block] on the IO dispatcher as an install that uses the download cache; see
 * [RuntimeCacheGuard]. The guard is entered on the IO dispatcher too, so waiting for a clear to
 * finish never blocks the caller's thread, which may be the main one.
 */
internal suspend fun <T> whileUsingRuntimeCache(block: suspend CoroutineScope.() -> T): T =
    withContext(Dispatchers.IO) {
        val scope = this
        RuntimeCacheGuard.whileInstalling { scope.block() }
    }
