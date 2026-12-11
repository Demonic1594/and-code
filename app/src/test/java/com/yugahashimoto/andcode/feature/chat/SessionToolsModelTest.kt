package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.feature.git.GitFileChange
import com.yugahashimoto.andcode.feature.git.GitStatus
import com.yugahashimoto.andcode.runtime.local.SupervisedProcess
import com.yugahashimoto.andcode.runtime.local.SupervisedProcessSpec
import com.yugahashimoto.andcode.runtime.local.SupervisedStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SessionToolsModelTest {
    @Test
    fun `context fill is unknown without a window`() {
        assertNull(SessionContextFill.of(used = 1_000, limit = 0))
    }

    @Test
    fun `context fill levels follow the composer's compact mark`() {
        assertEquals(ContextFillLevel.OK, SessionContextFill.of(10_000, 200_000)!!.level)
        assertEquals(ContextFillLevel.WARN, SessionContextFill.of(140_000, 200_000)!!.level)
        assertEquals(ContextFillLevel.DANGER, SessionContextFill.of(180_000, 200_000)!!.level)
    }

    @Test
    fun `context fill is clamped when an agent reports more than the window`() {
        val fill = SessionContextFill.of(250_000, 200_000)!!
        assertEquals(1f, fill.fraction)
        assertEquals(100, fill.percent)
    }

    @Test
    fun `change kinds read the staged side first`() {
        assertEquals(ChangeKind.ADDED, GitFileChange("a.kt", index = 'A', worktree = ' ').kind())
        assertEquals(ChangeKind.MODIFIED, GitFileChange("a.kt", index = ' ', worktree = 'M').kind())
        assertEquals(ChangeKind.DELETED, GitFileChange("a.kt", index = ' ', worktree = 'D').kind())
        assertEquals(ChangeKind.RENAMED, GitFileChange("b.kt", originalPath = "a.kt", index = 'R', worktree = ' ').kind())
        assertEquals(ChangeKind.UNTRACKED, GitFileChange("a.kt", index = '?', worktree = '?').kind())
        assertEquals(ChangeKind.CONFLICTED, GitFileChange("a.kt", index = 'U', worktree = 'U').kind())
    }

    @Test
    fun `conflicts are listed first and the list is cut`() {
        val changes =
            listOf(
                GitFileChange("one", index = ' ', worktree = 'M'),
                GitFileChange("two", index = ' ', worktree = 'M'),
                GitFileChange("clash", index = 'U', worktree = 'U'),
            )
        assertEquals(listOf("clash", "one"), panelChanges(changes, limit = 2).map { it.path })
    }

    @Test
    fun `processes shown are the live ones and the latest crash`() {
        fun process(
            name: String,
            status: SupervisedStatus,
        ) = SupervisedProcess(SupervisedProcessSpec(name, "true"), status, startedAtMillis = 0)
        val shown =
            panelProcesses(
                listOf(
                    process("old-crash", SupervisedStatus.CRASHED),
                    process("web", SupervisedStatus.RUNNING),
                    process("stopped", SupervisedStatus.STOPPED),
                    process("watch", SupervisedStatus.RESTARTING),
                    process("new-crash", SupervisedStatus.CRASHED),
                ),
                limit = 4,
            )
        assertEquals(listOf("web", "watch", "new-crash"), shown.map { it.spec.name })
    }

    @Test
    fun `paths split into a name and its folder`() {
        assertEquals("Main.kt" to "src/app", splitPath("src/app/Main.kt"))
        assertEquals("README.md" to null, splitPath("README.md"))
        assertEquals("my-app", workspaceName("/workspace/my-app/"))
    }

    @Test
    fun `sync label shows only what is out of step`() {
        val summary =
            SessionGitSummary.of(
                GitStatus("main", "origin/main", ahead = 2, behind = 0, noCommits = false, changes = emptyList()),
            )
        assertEquals("↑2", syncLabel(summary))
        assertEquals("", syncLabel(summary.copy(ahead = 0)))
        assertEquals("↑1 ↓3", syncLabel(summary.copy(ahead = 1, behind = 3)))
    }
}
