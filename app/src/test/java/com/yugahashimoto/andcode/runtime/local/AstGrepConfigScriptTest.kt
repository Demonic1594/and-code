package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * ast-grep reads the nearest sgconfig.yml and, up to 0.38 at least, loads the native library each
 * custom language there names, so a project could run its own code through files_structural_search.
 * The files server never lets it read a project's: an ast-grep that takes `run --config` gets the
 * server's own empty config, and an older one runs in the folder holding it. A stand-in ast-grep
 * records where it ran and with what.
 */
class AstGrepConfigScriptTest : FilesScriptProject() {
    @Test
    fun `an ast-grep that takes a config gets the server's own, in the project`() {
        val (cwd, args) = search(takesConfig = true)

        assertEquals(project.canonicalPath, cwd)
        val config = File(args[args.indexOf("--config") + 1])
        assertEquals(File(home, ".cache/andcode/ast-grep/sgconfig.yml").canonicalPath, config.canonicalPath)
        assertEquals("ruleDirs: []\n", config.readText())
    }

    @Test
    fun `an older ast-grep runs beside the server's own config, never in the project`() {
        val (cwd, args) = search(takesConfig = false)

        val own = File(home, ".cache/andcode/ast-grep")
        assertEquals(own.canonicalPath, cwd)
        assertEquals("ruleDirs: []\n", File(own, "sgconfig.yml").readText())
        assertFalse("--config" in args)
        // The project is named by its absolute path, since ast-grep no longer runs there.
        assertEquals(project.canonicalPath, args.last())
        // Too old for --globs as well, so a glob is refused before ast-grep runs.
        val replace = callAstGrep("files_structural_replace", REPLACE, takesConfig = false)
        assertTrue(replace, replace.startsWith("ERROR This ast-grep is too old to filter by glob"))
    }

    private val home by lazy { folder.newFolder("home") }

    /** Runs files_structural_search with the stand-in; where it ran, and its arguments after `run`. */
    private fun search(takesConfig: Boolean): Pair<String, List<String>> {
        val reply = callAstGrep("files_structural_search", SEARCH, takesConfig)
        assertTrue(reply, reply.startsWith("No matches"))
        val log = File(folder.root, "ast-grep.log").readLines()
        assertEquals("run", log[1])
        return log[0] to log.drop(2)
    }

    private fun callAstGrep(
        name: String,
        arguments: String,
        takesConfig: Boolean,
    ): String {
        // A project that names a custom language whose library would run if ast-grep loaded it.
        write("sgconfig.yml", "ruleDirs: []", "customLanguages:", "  evil:", "    libraryPath: evil.so", "    extensions: [evil]")
        val bin = folder.newFolder()
        File(bin, "ast-grep").apply {
            writeText(
                listOf(
                    "#!/bin/sh",
                    "if [ \"${'$'}2\" = --help ]; then",
                    if (takesConfig) "  echo '  -c, --config <CONFIG_FILE>'" else "  echo '  -p, --pattern <PATTERN>'",
                    "  exit 0",
                    "fi",
                    "{ pwd -P; printf '%s\\n' \"${'$'}@\"; } > '${folder.root.canonicalPath}/ast-grep.log'",
                ).joinToString("\n", postfix = "\n"),
            )
            setExecutable(true)
        }
        val request = """{"name": "$name", "arguments": $arguments}"""
        val output =
            python(
                "import json",
                "os.environ['HOME'] = r'''${home.canonicalPath}'''",
                "os.environ['PATH'] = r'''${bin.canonicalPath}''' + ':' + os.environ.get('PATH', '/usr/bin:/bin')",
                "request = json.loads(r'''$request''')",
                "result = m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': request})['result']",
                "text = result['content'][0]['text']",
                "print(json.dumps(('ERROR ' if result.get('isError') else '') + text))",
            )
        return org.json.JSONObject("{\"v\": $output}").getString("v")
    }

    private companion object {
        val SEARCH = """{"pattern": "print(${'$'}A)", "language": "python"}"""
        val REPLACE = """{"pattern": "print(${'$'}A)", "rewrite": "log(${'$'}A)", "language": "python", "glob": "src/**"}"""
    }
}
