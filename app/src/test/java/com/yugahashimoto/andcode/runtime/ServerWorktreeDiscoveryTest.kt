package com.yugahashimoto.andcode.runtime

import com.yugahashimoto.andcode.core.api.OpenCodeProject
import com.yugahashimoto.andcode.feature.workspace.ChatWorktreePaths
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ServerWorktreeDiscoveryTest {
    @After
    fun forgetWorktrees() = ChatWorktreePaths.clearServerWorktrees()

    @Test
    fun `each project's worktrees are filed under it, and one that fails adds nothing`() =
        runTest {
            val asked = mutableListOf<String>()

            rememberServerWorktrees(
                listOf(
                    OpenCodeProject(id = "global", worktree = "/"),
                    OpenCodeProject(id = "p1", worktree = "/srv/app", sandboxes = listOf("/data/wt/a")),
                    OpenCodeProject(id = "p2", worktree = "/srv/api"),
                ),
            ) { project ->
                asked += project.id
                if (project.id == "p2") error("offline") else project.sandboxes
            }

            assertEquals(setOf("p1", "p2"), asked.toSet())
            assertEquals("/srv/app", ChatWorktreePaths.projectOf("/data/wt/a"))
            assertEquals("/srv/app", ChatWorktreePaths.projectOrSelf("/data/wt/a/"))
            assertNull(ChatWorktreePaths.projectOf("/srv/api"))
        }

    @Test
    fun `a project is never filed as a worktree of itself`() =
        runTest {
            rememberServerWorktrees(listOf(OpenCodeProject(id = "p1", worktree = "/srv/app"))) { listOf("/srv/app", " ") }

            assertNull(ChatWorktreePaths.projectOf("/srv/app"))
        }
}
