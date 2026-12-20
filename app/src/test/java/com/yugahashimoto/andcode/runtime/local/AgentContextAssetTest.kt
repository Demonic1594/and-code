package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The bundled instructions keep every hard rule an agent must follow and stay within budget, and
 * the skills they point to are bundled and well formed.
 */
class AgentContextAssetTest {
    private val assets: File by lazy {
        listOf("src/main/assets", "app/src/main/assets").map(::File).first { File(it, AND_CODE_AGENT_CONTEXT_ASSET).isFile }
    }

    private val text: String by lazy { File(assets, AND_CODE_AGENT_CONTEXT_ASSET).readText() }

    private fun skillText(name: String) = File(assets, "$AGENT_SKILLS_ASSET_DIR/$name/SKILL.md").readText()

    private val bundledSkills: List<String> by lazy {
        File(assets, AGENT_SKILLS_ASSET_DIR).listFiles().orEmpty().filter { File(it, "SKILL.md").isFile }.map { it.name }.sorted()
    }

    @Test
    fun `the supervisor rules are all there`() {
        listOf(
            "ALWAYS start dev servers",
            "NEVER start them with `nohup`",
            "andcode-run start",
            "andcode-run list",
            "andcode-run logs",
            "VERIFY before telling the user",
            "127.0.0.1",
        ).forEach { rule -> assertTrue("missing: $rule", text.contains(rule)) }
    }

    @Test
    fun `the artifact rules are all there`() {
        listOf("SINGLE self-contained file", "NEVER reference `./style.css`", "give the user its path").forEach { rule ->
            assertTrue("missing: $rule", text.contains(rule))
        }
    }

    @Test
    fun `a run ends with a message that can be read on its own`() {
        assertTrue(text.contains("End a run with a message that stands on its own"))
    }

    @Test
    fun `the file tools are named`() {
        listOf("and-code-files", "files_project_map", "files_check", "and-code-deps", "deps_lookup").forEach { tool ->
            assertTrue("missing: $tool", text.contains(tool))
        }
    }

    @Test
    fun `the repository profile tools are named`() {
        listOf("files_repo_profile", "files_repo_note").forEach { tool ->
            assertTrue("missing: $tool", text.contains(tool))
        }
    }

    @Test
    fun `the andcode-run skill holds the commands the summary leaves out`() {
        listOf("andcode-run stop", "andcode-run restart", "--restart never|on_crash|always", "--max-minutes", "already running").forEach {
            assertTrue("missing: $it", skillText("andcode-run").contains(it))
        }
    }

    @Test
    fun `the browser skill covers handing a page to the user`() {
        listOf("browser_handoff", "mode: \"hidden\"", "Never ask for or type credentials").forEach {
            assertTrue("missing: $it", skillText("andcode-browser").contains(it))
        }
    }

    @Test
    fun `every skill the summary names is bundled, and every bundled one is named`() {
        val named = Regex("`(andcode-[a-z-]+)`").findAll(text.substringBefore("\n## ")).map { it.groupValues[1] }.toSortedSet()
        assertEquals(named.toList(), bundledSkills)
        assertTrue("guides folder must be named", text.contains("/root/.config/and-code/guides/"))
    }

    @Test
    fun `each skill has front matter an agent accepts`() {
        bundledSkills.forEach { name ->
            val lines = skillText(name).lines()
            assertEquals("$name: front matter must start the file", "---", lines.first())
            val frontMatter = lines.drop(1).takeWhile { it != "---" }
            assertEquals("$name: name must match its folder", "name: $name", frontMatter.first { it.startsWith("name: ") })
            assertTrue("$name: not a valid skill name", isSkillName(name))
            val description = frontMatter.first { it.startsWith("description: ") }.removePrefix("description: ")
            assertTrue("$name: description is ${description.length} characters", description.length in 1..MAX_DESCRIPTION)
            val body = lines.drop(frontMatter.size + 2).dropWhile(String::isEmpty).joinToString("\n")
            val guide = String(withoutFrontMatter(skillText(name).toByteArray()))
            assertEquals("$name: the guide is what follows the front matter", body, guide)
        }
    }

    @Test
    fun `the tool rules are all there`() {
        listOf(
            "Do not build a virtual environment under `/tmp`",
            "`uvx TOOL`",
            "`uv run --with PACKAGE python`",
            "`uv tool install TOOL`",
            "`uv tool list`",
        ).forEach { wanted ->
            assertTrue("missing: $wanted", text.contains(wanted))
        }
    }

    @Test
    fun `the tools skill says where things live and why the cache stays`() {
        listOf(
            "/root/.cache/uv",
            "/root/.local/share/uv/tools",
            "/root/.local/bin",
            "uv tool install --reinstall",
            "uv cache clean",
            "The Storage screen",
            "/root/.gradle/caches",
            "/root/.cargo/registry",
            "android-build-setup --accept-licenses",
        ).forEach { wanted ->
            assertTrue("missing: $wanted", skillText("andcode-tools").contains(wanted))
        }
    }

    @Test
    fun `the sidecar has room for every bundled skill`() {
        assertTrue(bundledSkills.size * PATHS_PER_SKILL <= MAX_SKILL_ROWS)
    }

    @Test
    fun `the mid-turn message tool is named`() {
        listOf("andcode_message_user", "and-code-chat").forEach { tool ->
            assertTrue("missing: $tool", text.contains(tool))
        }
    }

    @Test
    fun `the tools that reach other chats are named`() {
        listOf(
            "and-code-sessions",
            "sessions_list",
            "session_read",
            "session_send",
            "session_wait",
            "session_create",
            "session_ask",
        ).forEach {
                tool ->
            assertTrue("missing: $tool", text.contains(tool))
        }
    }

    @Test
    fun `the text stays within its length budget`() {
        // About 1,250 tokens at four characters a token; the details live in the skills. Growing past
        // this is a decision, not an accident: the last one was the rules on tools, which every agent
        // needs before its first install.
        assertTrue("agent context is ${text.length} characters", text.length <= MAX_CHARACTERS)
    }

    private companion object {
        const val MAX_CHARACTERS = 5_000

        /** The most the Agent Skills format allows. */
        const val MAX_DESCRIPTION = 1_024
    }
}
