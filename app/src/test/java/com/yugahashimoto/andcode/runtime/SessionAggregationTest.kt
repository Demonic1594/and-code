package com.yugahashimoto.andcode.runtime

import com.yugahashimoto.andcode.core.api.OpenCodeProject
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SessionAggregationTest {
    @Test
    fun `merges directory scoped sessions by id and newest update first`() {
        val root =
            OpenCodeSession(
                id = "root",
                title = "Root",
                directory = "/root",
                time = OpenCodeTime(created = 10, updated = 15),
            )
        val demoOld =
            OpenCodeSession(
                id = "demo",
                title = "Demo old",
                directory = "/root/demo",
                time = OpenCodeTime(created = 20, updated = 21),
            )
        val demoNew =
            demoOld.copy(
                title = "Demo new",
                time = OpenCodeTime(created = 20, updated = 30),
            )

        val result =
            mergeSessionLists(
                listOf(
                    listOf(root, demoOld),
                    listOf(demoNew),
                ),
            )

        assertEquals(listOf("demo", "root"), result.map { it.id })
        assertEquals("Demo new", result.first().title)
    }

    @Test
    fun `project directories are the server's own plus each real project worktree`() =
        runTest {
            val directories =
                projectDirectories {
                    listOf(
                        OpenCodeProject(id = "global", worktree = "/home/me"),
                        OpenCodeProject(id = "p1", worktree = "/repo"),
                        OpenCodeProject(id = "p2", worktree = "/"),
                        OpenCodeProject(id = "p3", worktree = ""),
                        OpenCodeProject(id = "p4", worktree = "/repo"),
                    )
                }

            assertEquals(listOf(null, "/repo"), directories)
        }

    @Test
    fun `project directories fall back to the server's own when projects cannot be listed`() =
        runTest {
            assertEquals(listOf<String?>(null), projectDirectories { error("offline") })
        }

    @Test
    fun `busy sessions are the union of what each directory reports`() =
        runTest {
            val answers = mapOf<String?, Set<String>>(null to setOf("a"), "/repo" to setOf("b", "a"))

            val busy =
                busyAcrossDirectories(listOf(null, "/repo", "/broken")) { directory ->
                    answers[directory] ?: error("no instance for $directory")
                }

            assertEquals(setOf("a", "b"), busy)
        }

    @Test
    fun `busy sessions are asked of every directory at once and a slow one is skipped`() =
        runTest {
            val busy =
                busyAcrossDirectories(listOf(null, "/repo", "/slow")) { directory ->
                    when (directory) {
                        "/slow" -> {
                            delay(BUSY_READ_TIMEOUT_MILLIS * 10)
                            setOf("never")
                        }
                        else -> {
                            delay(BUSY_READ_TIMEOUT_MILLIS - 1_000L)
                            setOf("ses_$directory")
                        }
                    }
                }

            assertEquals(setOf("ses_null", "ses_/repo"), busy)
            // Asked one after another, this would take twice as long, plus the slow one's wait.
            assertEquals(BUSY_READ_TIMEOUT_MILLIS, testScheduler.currentTime)
        }

    @Test
    fun `busy sessions are unknown when no directory can say`() =
        runTest {
            assertNull(busyAcrossDirectories(listOf(null, "/repo")) { null })
            assertNull(busyAcrossDirectories(listOf(null)) { error("offline") })
        }
}
