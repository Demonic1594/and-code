package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Test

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
                "real = pathlib.Path.stat",
                "count = [0]",
                "",
                "def counting(self, *args, **kwargs):",
                "    count[0] += 1",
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
}
