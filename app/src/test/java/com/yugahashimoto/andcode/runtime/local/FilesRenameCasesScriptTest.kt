package com.yugahashimoto.andcode.runtime.local

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Small projects with one rename each, kept as text in `resources/rename-cases`, one file for each group of languages. What a
 * case is made of stands after these marks, each at the start of a line:
 *
 * - `#### name`, then `$ arguments` of the call; the new name is `zzNew` and the rename is written, unless these say otherwise.
 * - `---- path`: a file of the project.
 * - `++++ path`: that file after the rename. A file without one stays as it is.
 * - `???? asks about`: the places, one per line, that the reply asks about; nothing is written.
 * - `!!!! refuses`: what the reply says; nothing is written.
 *
 * `<BOM>` stands for a byte order mark, and `<CR>` for a carriage return.
 */
class FilesRenameCasesScriptTest : FilesScriptProject() {
    private class Case(text: String) {
        private val parts = text.split(PART).filter(String::isNotBlank)
        val name = parts.first().substringBefore("\n").trim()
        val arguments = JSONObject(parts.first().substringAfter("$ "))
        val files = blocks("---- ")
        val wanted = blocks("++++ ")
        val asked = blocks("???? ").values.firstOrNull()?.lines()?.filter(String::isNotBlank)
        val refusal = blocks("!!!! ").values.firstOrNull()?.trim()

        private fun blocks(mark: String) =
            parts.filter { it.startsWith(mark) }.associate {
                it.substringBefore("\n").removePrefix(mark).trim() to it.substringAfter("\n").trimEnd('\n') + "\n"
            }
    }

    private fun cases(group: String): List<Case> {
        val resource = checkNotNull(javaClass.classLoader?.getResource("rename-cases/$group.txt")) { group }
        val text = resource.readText().replace("<BOM>", "\uFEFF").replace("<CR>", "\r")
        return text.split(Regex("(?m)^#### ")).filter(String::isNotBlank).map(::Case)
    }

    /** What is wrong with the outcome of [case], a project of its own at [root], by the reply of the tool. */
    private fun faults(
        case: Case,
        root: File,
        reply: String,
    ): List<String> {
        val other =
            case.files.keys.filter { path -> File(root, path).readText() != (case.wanted[path] ?: case.files[path]) }
                .map { path -> "$path is now\n${File(root, path).readText()}" }
        val asked = reply.lines().filter { it.startsWith("  ") && "  — " in it }.map { it.trim() }
        val places = asked.map { it.substringBefore(": ").substringBefore(" (") }
        return when {
            case.asked != null && places.sorted() != case.asked.sorted() -> other + "asks about $places"
            case.refusal != null && case.refusal !in reply -> other + "does not say ${case.refusal}"
            else -> other
        }
    }

    /**
     * Runs each case of [group], of which there are [count]. With no [time] for looking up what is around a name, the tool
     * may ask about any of them, with nothing written, and has to be right about the others.
     */
    private fun check(
        group: String,
        count: Int,
        time: Boolean = true,
    ) {
        val cases = cases(group)
        assertEquals("the cases of $group", count, cases.size)
        val roots = cases.mapIndexed { number, _ -> folder.newFolder("$group$number").canonicalFile }
        val calls =
            cases.zip(roots) { case, root ->
                case.files.forEach { (path, text) -> File(root, path).apply { parentFile?.mkdirs() }.writeText(text) }
                val arguments = JSONObject().put("new_name", "zzNew").put("dry_run", false).put("path", root.path)
                case.arguments.keys().forEach { arguments.put(it, case.arguments.get(it)) }
                JSONObject().put("name", "files_rename_symbol").put("arguments", arguments)
            }
        val requests = folder.newFile().apply { writeText(JSONArray(calls).toString()) }

        val replies =
            JSONArray(
                python(
                    "import json",
                    "calls = json.load(open(r'''${requests.canonicalPath}''', encoding='utf-8'))",
                    if (time) "" else "m.MODULES['andcode_files_graph'].CHAIN_BUDGET_S = 0",
                    "def reply(call):",
                    "    os.chdir(call['arguments']['path'])",
                    "    said = m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': call})",
                    "    return said['result']['content'][0]['text']",
                    "print(json.dumps([reply(call) for call in calls]))",
                ),
            )

        val wrong =
            cases.indices.mapNotNull { number ->
                val reply = replies.getString(number)
                val asksOnly = !time && reply.startsWith("Nothing was written")
                val faults = if (asksOnly) emptyList() else faults(cases[number], roots[number], reply)
                if (faults.isEmpty()) null else "${cases[number].name}: ${faults.joinToString()}\n$reply"
            }
        assertTrue(wrong.joinToString("\n\n"), wrong.isEmpty())
    }

    @Test
    fun `Python`() = check("python", count = 137)

    @Test
    fun `JavaScript and TypeScript`() = check("javascript", count = 96)

    @Test
    fun `Kotlin and Java`() = check("jvm", count = 150)

    @Test
    fun `Kotlin and Java where there is no time to look up what is around a name`() = check("jvm", count = 150, time = false)

    @Test
    fun `Go`() = check("go", count = 7)

    @Test
    fun `a module that is loaded by a name from another file`() {
        // The files that load modules by a name they are given are looked for all over the project: without ripgrep that takes too long.
        assumeTrue("needs ripgrep", python("print(m._rg() is not None)") == "True")
        check("loaded", count = 5)
    }

    companion object {
        /** Before each part of a case but the first. */
        private val PART = Regex("(?m)^(?=(?:----|\\+\\+\\+\\+|\\?\\?\\?\\?|!!!!) )")
    }
}
