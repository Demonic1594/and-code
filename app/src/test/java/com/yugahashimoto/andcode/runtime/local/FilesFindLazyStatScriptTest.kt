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
                "import json, pathlib",
                "root = pathlib.Path(r'''${project.canonicalPath}''')",
                "real = pathlib.Path.stat",
                "count = [0]",
                "",
                "def counting(self, *args, **kwargs):",
                // Only the questions about a file: whether Path.exists and Path.is_dir ask through Path.stat
                // depends on the Python version, and they ask about the folder, not about a file.
                "    if self != root and '.git' not in self.parts:",
                "        count[0] += 1",
                "    return real(self, *args, **kwargs)",
                "",
                "pathlib.Path.stat = counting",
                "listed = m.tool_find({'path': r'''${project.canonicalPath}''', 'max_results': 5})",
                "few = count[0]",
                "dated = m.tool_find({'path': r'''${project.canonicalPath}''', 'max_results': 5, 'changed_within': '1h'})",
                "pathlib.Path.stat = real",
                "print(json.dumps([listed.splitlines()[0][-15:], few, count[0] - few, dated.splitlines()[0][-15:]]))",
            )
        // 35 files match and 5 are listed: 5 are asked about, where every one of the 35 cost two questions before.
        assertEquals("[\", first 5 shown\", 5, 35, \", first 5 shown\"]", asked)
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
