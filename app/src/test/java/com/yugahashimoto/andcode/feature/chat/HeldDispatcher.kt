package com.yugahashimoto.andcode.feature.chat

import kotlinx.coroutines.CoroutineDispatcher
import kotlin.coroutines.CoroutineContext

/**
 * A dispatcher that holds what it is given until [runHeld], in place of one with a thread of its
 * own: a test's clock runs nothing queued here, and what ran here comes back to its caller only
 * when the caller's own dispatcher runs. A `runTest` refuses a second test scheduler, so a
 * `StandardTestDispatcher()` would not do.
 */
internal class HeldDispatcher : CoroutineDispatcher() {
    private val held = ArrayDeque<Runnable>()

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        held.addLast(block)
    }

    /** Runs what was held, in the order it came. */
    fun runHeld() {
        while (held.isNotEmpty()) held.removeFirst().run()
    }
}
