package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class AgentSkillsTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun skill(
        name: String,
        body: String = "# $name\n\nHow to $name.\n",
    ) = BundledSkill(name, "---\nname: $name\ndescription: About $name.\n---\n\n$body".toByteArray())

    private fun install(
        rootfs: File,
        vararg skills: BundledSkill,
    ) = installAndCodeAgentContext(rootfs, CONTEXT.toByteArray(), skills = skills.toList())

    private fun sidecarPaths(rootfs: File) =
        File(rootfs, SIDECAR).readLines().map { it.substringBefore('\t') }.toSet()

    @Test
    fun `each skill goes into every agent's skills folder and the guides folder`() {
        val rootfs = temporaryFolder.newFolder("rootfs")
        val run = skill("andcode-run")

        install(rootfs, run)

        SKILL_FILES.forEach { folder -> assertArrayEquals(run.text, File(rootfs, "$folder/andcode-run/SKILL.md").readBytes()) }
        assertEquals("# andcode-run\n\nHow to andcode-run.\n", File(rootfs, "$GUIDES/andcode-run.md").readText())
        assertEquals(CONTEXT, File(rootfs, "root/.claude/CLAUDE.md").readText())
        assertTrue(sidecarPaths(rootfs).containsAll(skillTargets(listOf(run)).keys))
    }

    @Test
    fun `user instructions go into the instructions files and never into a skill`() {
        val rootfs = temporaryFolder.newFolder("rootfs-user")
        val run = skill("andcode-run")

        installAndCodeAgentContext(rootfs, CONTEXT.toByteArray(), "My rule.", listOf(run))

        assertTrue(File(rootfs, "root/.codex/AGENTS.md").readText().endsWith("My rule.\n"))
        assertArrayEquals(run.text, File(rootfs, "root/.agents/skills/andcode-run/SKILL.md").readBytes())
    }

    @Test
    fun `an untouched skill is updated and one the user edited is kept`() {
        val rootfs = temporaryFolder.newFolder("rootfs-update")
        install(rootfs, skill("andcode-run"))
        val edited = File(rootfs, "root/.claude/skills/andcode-run/SKILL.md")
        edited.writeText("my own version")

        val updated = skill("andcode-run", body = "# Newer\n")
        install(rootfs, updated)

        assertEquals("my own version", edited.readText())
        assertArrayEquals(updated.text, File(rootfs, "root/.agents/skills/andcode-run/SKILL.md").readBytes())
        assertEquals("# Newer\n", File(rootfs, "$GUIDES/andcode-run.md").readText())
    }

    @Test
    fun `a skill path that is a link is left alone`() {
        val rootfs = temporaryFolder.newFolder("rootfs-link")
        val outside = temporaryFolder.newFile("outside.md")
        outside.writeText("do not touch")
        val linked = File(rootfs, "root/.claude/skills/andcode-run/SKILL.md")
        linked.parentFile.mkdirs()
        Files.createSymbolicLink(linked.toPath(), outside.toPath())

        install(rootfs, skill("andcode-run"))

        assertEquals("do not touch", outside.readText())
        assertTrue(File(rootfs, "root/.agents/skills/andcode-run/SKILL.md").isFile)
    }

    @Test
    fun `a skill no longer shipped is removed with its folder`() {
        val rootfs = temporaryFolder.newFolder("rootfs-removed")
        install(rootfs, skill("andcode-run"), skill("old-guide"))

        install(rootfs, skill("andcode-run"))

        SKILL_FILES.forEach { folder ->
            assertFalse(File(rootfs, "$folder/old-guide").exists())
            assertTrue(File(rootfs, "$folder/andcode-run/SKILL.md").isFile)
        }
        assertFalse(File(rootfs, "$GUIDES/old-guide.md").exists())
        assertTrue(sidecarPaths(rootfs).none { "old-guide" in it })
    }

    @Test
    fun `a skill no longer shipped is kept when the user changed it or added to its folder`() {
        val rootfs = temporaryFolder.newFolder("rootfs-removed-kept")
        install(rootfs, skill("old-guide"))
        File(rootfs, "root/.claude/skills/old-guide/SKILL.md").writeText("mine now")
        File(rootfs, "root/.agents/skills/old-guide/notes.md").writeText("my notes")

        install(rootfs)

        assertEquals("mine now", File(rootfs, "root/.claude/skills/old-guide/SKILL.md").readText())
        assertTrue(File(rootfs, "root/.agents/skills/old-guide/notes.md").isFile)
        assertFalse(File(rootfs, "root/.agents/skills/old-guide/SKILL.md").exists())
        assertFalse(File(rootfs, "root/.gemini/config/skills/old-guide").exists())
        assertTrue("the kept file is no longer tracked", sidecarPaths(rootfs).none { "old-guide" in it })
    }

    @Test
    fun `skills that could not be read leave every installed skill alone`() {
        val rootfs = temporaryFolder.newFolder("rootfs-unreadable")
        install(rootfs, skill("andcode-run"))

        installAndCodeAgentContext(rootfs, CONTEXT.toByteArray(), skills = null)

        SKILL_FILES.forEach { folder -> assertTrue(File(rootfs, "$folder/andcode-run/SKILL.md").isFile) }
        assertTrue(sidecarPaths(rootfs).contains("root/.claude/skills/andcode-run/SKILL.md"))
    }

    @Test
    fun `malformed skill rows in the sidecar are ignored`() {
        val rootfs = temporaryFolder.newFolder("rootfs-malformed")
        val victim = File(rootfs, "root/victim.md")
        victim.parentFile.mkdirs()
        victim.writeText("keep")
        val victimHash = sha256(victim.readBytes())
        val sidecar = File(rootfs, SIDECAR)
        sidecar.parentFile.mkdirs()
        sidecar.writeText(
            listOf(
                "root/.claude/skills/../../victim.md\t$victimHash",
                "root/.claude/skills/x/../../../victim.md\t$victimHash",
                "root/.claude/skills/Bad_Name/SKILL.md\t$victimHash",
                "root/.claude/skills/ok/SKILL.md\tnot-a-hash",
                "$GUIDES/a/b.md\t$victimHash",
            ).joinToString("\n"),
        )

        install(rootfs, skill("andcode-run"))

        assertEquals("keep", victim.readText())
        assertEquals(
            setOf(
                "root/.config/opencode/and-code-context.md",
                "root/.claude/CLAUDE.md",
                "root/.gemini/GEMINI.md",
                "root/.codex/AGENTS.md",
            ) + skillTargets(listOf(skill("andcode-run"))).keys,
            sidecarPaths(rootfs),
        )
    }

    @Test
    fun `at most MAX_SKILL_ROWS skill rows are read back`() {
        val rootfs = temporaryFolder.newFolder("rootfs-many-rows")
        val hash = "0".repeat(64)
        val sidecar = File(rootfs, SIDECAR)
        sidecar.parentFile.mkdirs()
        sidecar.writeText((1..MAX_SKILL_ROWS + 10).joinToString("\n") { "$GUIDES/planted-$it.md\t$hash" })
        val planted = File(rootfs, "$GUIDES/planted-${MAX_SKILL_ROWS + 5}.md")
        planted.parentFile.mkdirs()
        planted.writeText("planted")

        install(rootfs)

        // Rows past the cap are never read, so this file is never even looked at, and every row that
        // was read named a file that is not there, so none is carried over.
        assertEquals("planted", planted.readText())
        assertTrue(sidecarPaths(rootfs).none { "planted" in it })
    }

    @Test
    fun `front matter is cut from the guides only when there is one`() {
        assertEquals("# T\n", String(withoutFrontMatter("---\nname: t\n---\n\n# T\n".toByteArray())))
        assertEquals("# T\n", String(withoutFrontMatter("---\n---\n# T\n".toByteArray())))
        assertEquals("# T\n", String(withoutFrontMatter("# T\n".toByteArray())))
        assertEquals("---\nname: t\n", String(withoutFrontMatter("---\nname: t\n".toByteArray())))
    }

    @Test
    fun `skill names follow the Agent Skills format`() {
        listOf("andcode-run", "a", "a1-b2").forEach { assertTrue(it, isSkillName(it)) }
        listOf("", "Andcode", "-a", "a-", "a--b", "a_b", "a/b", "..", "a".repeat(65)).forEach { assertFalse(it, isSkillName(it)) }
    }

    private fun sha256(bytes: ByteArray) =
        java.security.MessageDigest
            .getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private companion object {
        const val CONTEXT = "You are running inside AndCode."
        const val SIDECAR = "root/.config/and-code/agent-context-written.tsv"
        const val GUIDES = "root/.config/and-code/guides"
        val SKILL_FILES = listOf("root/.claude/skills", "root/.agents/skills", "root/.gemini/config/skills")
    }
}
