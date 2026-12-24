package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RuntimeCacheGuardTest {
    @Test
    fun `clean-up is refused while an install is running and runs once it ends`() =
        runTest {
            val started = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val install =
                async {
                    RuntimeCacheGuard.whileInstalling {
                        started.complete(Unit)
                        finish.await()
                    }
                }
            started.await()

            assertNull(RuntimeCacheGuard.whenIdle { "cleaned" })

            finish.complete(Unit)
            install.await()
            assertEquals("cleaned", RuntimeCacheGuard.whenIdle { "cleaned" })
        }

    @Test
    fun `an install that fails no longer holds clean-up back`() =
        runTest {
            runCatching { RuntimeCacheGuard.whileInstalling { error("download failed") } }

            assertEquals("cleaned", RuntimeCacheGuard.whenIdle { "cleaned" })
        }
}
