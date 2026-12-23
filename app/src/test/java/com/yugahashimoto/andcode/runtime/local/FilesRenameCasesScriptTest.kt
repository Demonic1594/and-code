package com.yugahashimoto.andcode.runtime.local

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
 * `<BOM>` stands for a byte order mark.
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
        val text =
            checkNotNull(
                javaClass.classLoader?.getResource("rename-cases/$group.txt"),
            ) { group }.readText().replace("<BOM>", "\uFEFF")
        return text.split(Regex("(?m)^#### ")).filter(String::isNotBlank).map(::Case)
    }

    /** What is wrong with the outcome of [case], a project of its own at [root], by the reply of the tool. */
    private fun faults(
        case: Case,
        root: File,
        reply: String,
    ): List<String> {
        val other =
            case.files.mapNotNull {
                    (path, text) ->
                File(root, path).readText().takeIf { it != (case.wanted[path] ?: text) }?.let { "$path is now\n$it" }
            }
        val places =
            reply.lines().filter {
                it.startsWith(
                    "  ",
                ) && "  — " in it
            }.map { it.trim().substringBefore(": ").substringBefore(" (") }
        return when {
            case.asked != null && places.sorted() != case.asked.sorted() -> other + "asks about $places"
            case.refusal != null && case.refusal !in reply -> other + "does not say ${case.refusal}"
            else -> other
        }
    }

    private fun check(
        group: String,
        count: Int,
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
                val faults = faults(cases[number], roots[number], reply)
                if (faults.isEmpty()) null else "${cases[number].name}: ${faults.joinToString()}\n$reply"
            }
        assertTrue(wrong.joinToString("\n\n"), wrong.isEmpty())
    }

    @Test
    fun `Python`() = check("python", count = 18)

    @Test
    fun `JavaScript and TypeScript`() = check("javascript", count = 27)

    @Test
    fun `Kotlin and Java`() = check("jvm", count = 22)

    @Test
    fun `Go`() = check("go", count = 1)

    companion object {
        /** Before each part of a case but the first. */
        private val PART = Regex("(?m)^(?=(?:----|\\+\\+\\+\\+|\\?\\?\\?\\?|!!!!) )")
    }
}
