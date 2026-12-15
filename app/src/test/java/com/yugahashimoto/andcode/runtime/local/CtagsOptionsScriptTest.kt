package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * Universal-ctags reads option files from the folder it runs in (.ctags.d, ctags.d) before its own
 * arguments, so a project's would steer the files server's symbol reads, which agents may call
 * without asking. The server passes --options=NONE first, so none is read. A stand-in ctags records
 * its arguments.
 */
class CtagsOptionsScriptTest : FilesScriptProject() {
    @Test
    fun `ctags is told to read no option file, the project's included`() {
        write(".ctags.d/project.ctags", "--exclude=*")
        val log = File(folder.root, "ctags.log")
        val bin = folder.newFolder()
        File(bin, "ctags").apply {
            writeText(
                listOf(
                    "#!/bin/sh",
                    "printf '%s\\n' \"${'$'}@\" > '${log.canonicalPath}'",
                    "echo '{\"_type\": \"ptag\", \"name\": \"JSON_OUTPUT_VERSION\"}'",
                ).joinToString("\n", postfix = "\n"),
            )
            setExecutable(true)
        }

        val found =
            python(
                "from pathlib import Path",
                "os.environ['PATH'] = r'''${bin.canonicalPath}''' + ':' + os.environ.get('PATH', '/usr/bin:/bin')",
                "print(m._ctags_symbols([Path('src/demo/Report.kt').resolve()]))",
            )

        assertEquals("{}", found)
        assertEquals("--options=NONE", log.readLines().first())
    }
}
