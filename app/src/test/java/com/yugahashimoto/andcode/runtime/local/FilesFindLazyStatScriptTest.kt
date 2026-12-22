package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * `files_find` asking the file system about a file's size and time only when it needs them
 * (`andcode-files-mcp.py`, `tool_find`): on a large project under PRoot two questions per file were most of
 * the call.
 */
class FilesFindLazyStatScriptTest : FilesMcpScriptHarness() {
    @Test
    fun `find asks about only the files it lists, and about each file once when it must look at all`() {
        repeat(30) { write("gen/File%03d.ts".format(it), "export const v = $it") }
        val asked =
            python(
                "import json",
                "real = m._entry_stat",
                "count = [0]",
                "",
                "def counting(path):",
                "    count[0] += 1",
                "    return real(path)",
                "",
                "m._entry_stat = counting",
                "listed = m.tool_find({'path': r'''${project.canonicalPath}''', 'max_results': 5})",
                "few = count[0]",
                "dated = m.tool_find({'path': r'''${project.canonicalPath}''', 'max_results': 5, 'changed_within': '1h'})",
                "m._entry_stat = real",
                "heads = [reply.splitlines()[0].split(', ', 1)[1] for reply in (listed, dated)]",
                "print(json.dumps([heads[0], few, count[0] - few, heads[1]]))",
            )
        // 35 files match and 5 are listed: 5 are asked for their size and time, where all 35 used to be.
        assertEquals("[\"first 5 shown, source code first\", 5, 35, \"first 5 shown\"]", asked)
    }

    @Test
    fun `a plain entry costs one question of the file system, a link three`() {
        val outside = folder.newFolder("outside")
        runCatching {
            Files.createSymbolicLink(File(project, "link.md").toPath(), File("notes.md").toPath())
            Files.createSymbolicLink(File(project, "folder-link").toPath(), File("../${outside.name}").toPath())
            Files.createSymbolicLink(File(project, "broken").toPath(), File("missing.txt").toPath())
        }.getOrElse { assumeTrue("needs symbolic links", false) }
        val asked =
            python(
                "import json, os, pathlib",
                "real = {name: getattr(os, name) for name in ('lstat', 'stat', 'readlink')}",
                "calls = []",
                "",
                "def counting(name):",
                "    def asked(path, *args, **kwargs):",
                "        calls.append(name)",
                "        return real[name](path, *args, **kwargs)",
                "    return asked",
                "",
                "for name in real:",
                "    setattr(os, name, counting(name))",
                "",
                "def entry(name):",
                "    del calls[:]",
                "    info, link = m._entry_stat(pathlib.Path(r'''${project.canonicalPath}''') / name)",
                "    return [len(calls), info is not None, link]",
                "",
                "names = ('notes.md', 'app', 'missing.txt', 'link.md', 'folder-link', 'broken')",
                "print(json.dumps([entry(name) for name in names[:3]]))",
                "print(json.dumps([entry(name) for name in names[3:]]))",
            ).lines()
        // A broken link is still listed by its own stat. Each of the first three used to cost two questions.
        assertEquals("[[1, true, null], [1, true, null], [1, false, null]]", asked[0])
        assertEquals("[[3, true, \"notes.md\"], [3, true, \"../outside\"], [3, true, \"missing.txt (broken)\"]]", asked[1])
    }

    @Test
    fun `a link to a folder is neither listed nor counted as a file`() {
        val outside =
            folder.newFolder("outside").apply {
                repeat(5) { resolve("f$it.ts").writeText("export const v = $it") }
            }
        runCatching { Files.createSymbolicLink(File(project, "linked").toPath(), outside.toPath()) }
            .getOrElse { assumeTrue("needs symbolic links", false) }
        val found =
            python(
                "import json",
                "reply = m.tool_find({'path': r'''${project.canonicalPath}'''})",
                "print(json.dumps([int(reply.splitlines()[0].split(' match')[0]), reply.count('linked/')]))",
            )
        // The five files of the project, and nothing through the link.
        assertEquals("[5, 0]", found)
    }
}
