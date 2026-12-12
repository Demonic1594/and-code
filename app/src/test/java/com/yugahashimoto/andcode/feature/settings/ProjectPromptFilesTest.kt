package com.yugahashimoto.andcode.feature.settings

import com.yugahashimoto.andcode.data.settings.RepoPrompts
import com.yugahashimoto.andcode.data.settings.SavedPrompt
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ProjectPromptFilesTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `a device prompt is written to the project's prompt folder`() {
        val project = folder.newFolder("it's a project")
        val prompt = SavedPrompt("1", "Review PR", "Review PR \$1.\nIt's 'quoted' and \"double\" and \$HOME stays.")

        assertEquals(0, run(ProjectPromptFiles.copyCommand(project.path, prompt)))

        val file = File(project, RepoPrompts.pathFor(prompt.name))
        assertEquals(RepoPrompts.fileContent(prompt), file.readText())
        assertEquals(prompt.text, RepoPrompts.parse(RepoPrompts.pathFor(prompt.name), file.readText())!!.text)
    }

    @Test
    fun `an existing file is left as it is`() {
        val project = folder.newFolder("project")
        val file = File(project, RepoPrompts.pathFor("review")).apply { parentFile!!.mkdirs() }
        file.writeText("the team's review prompt\n")

        val exit = run(ProjectPromptFiles.copyCommand(project.path, SavedPrompt("1", "review", "mine")))

        assertEquals(ProjectPromptFiles.EXISTS_EXIT_CODE, exit)
        assertEquals("the team's review prompt\n", file.readText())
    }

    private fun run(command: String): Int = ProcessBuilder("sh", "-c", command).start().waitFor()
}
