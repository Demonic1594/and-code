package com.yugahashimoto.andcode.runtime

import com.yugahashimoto.andcode.core.api.OpenCodeProject
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import org.junit.Assert.assertEquals
import org.junit.Test

class WorkspaceDiscoveryTest {
    @Test
    fun `merges current sessions and project worktrees without global root or duplicates`() {
        val result =
            mergeWorkspaceRefs(
                currentDirectory = "/root",
                sessions =
                    listOf(
                        OpenCodeSession(
                            id = "s1",
                            title = "Root",
                            directory = "/root",
                            time = OpenCodeTime(created = 1),
                        ),
                        OpenCodeSession(
                            id = "s2",
                            title = "App",
                            directory = "/workspace/app",
                            time = OpenCodeTime(created = 2),
                        ),
                    ),
                projects =
                    listOf(
                        OpenCodeProject(id = "global", worktree = "/"),
                        OpenCodeProject(id = "demo", worktree = "/root/demo", name = "Demo project"),
                        OpenCodeProject(id = "duplicate", worktree = "/workspace/app"),
                    ),
            )

        assertEquals(
            listOf(
                WorkspaceRef("/root", "root", "/root"),
                WorkspaceRef("/workspace/app", "app", "/workspace/app"),
                WorkspaceRef("/root/demo", "Demo project", "/root/demo"),
            ),
            result,
        )
    }

    @Test
    fun `a chat in its own worktree lists its project, not a project per chat`() {
        val result =
            mergeWorkspaceRefs(
                currentDirectory = null,
                sessions =
                    listOf(
                        OpenCodeSession(
                            id = "s1",
                            title = "Fix",
                            directory = "/workspace/app/.andcode/worktrees/fix-login-ab12",
                            time = OpenCodeTime(created = 1),
                        ),
                        OpenCodeSession(id = "s2", title = "App", directory = "/workspace/app", time = OpenCodeTime(created = 2)),
                    ),
                projects = emptyList(),
            )

        assertEquals(listOf(WorkspaceRef("/workspace/app", "app", "/workspace/app")), result)
    }

    @Test
    fun `a chat worktree OpenCode reports as a project lists its project instead`() {
        val result =
            mergeWorkspaceRefs(
                currentDirectory = "/workspace/app/.andcode/worktrees/fix-login-ab12",
                sessions = emptyList(),
                projects =
                    listOf(
                        OpenCodeProject(id = "wt", worktree = "/workspace/app/.andcode/worktrees/fix-login-ab12", name = "fix-login-ab12"),
                    ),
            )

        assertEquals(listOf(WorkspaceRef("/workspace/app", "app", "/workspace/app")), result)
    }
}
