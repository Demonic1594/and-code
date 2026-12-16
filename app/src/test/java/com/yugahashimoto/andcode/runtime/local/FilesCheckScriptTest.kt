package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** `files_check` and `files_lint`: syntax, conflict markers and linters; see [FilesMcpScriptHarness]. */
class FilesCheckScriptTest : FilesMcpScriptHarness() {
    @Test
    fun `check reports syntax errors and conflict markers, and with changed only the changed files`() {
        write("tools/broken.py", "def broken(:", "    pass")
        write("config/bad.json", "{\"a\": 1,}")
        write("app/Merge.kt", "<<<<<<< HEAD", "val a = 1", "=======", "val a = 2", ">>>>>>> theirs")
        write("run.sh", "if true; then", "echo hi")

        val report = tool("files_check", """{"lint": false}""", setup = NO_TYPESCRIPT)
        val lines = report.lines()
        assertTrue(report, lines.first().startsWith("Checked 9 file(s) (2 json, 2 python, 1 shell); 4 problem(s)"))
        assertTrue(report, lines.first().contains("; 1 TypeScript/JSX file(s) not parsed: no TypeScript compiler installed"))
        assertTrue(report, lines.contains("app/Merge.kt: line 1: merge-conflict marker '<<<<<<<'"))
        // The wording of the reason depends on the Python version (3.13 names the trailing comma).
        assertTrue(report, lines.any { it.startsWith("config/bad.json: json syntax: line 1: ") })
        assertTrue(report, lines.any { it.startsWith("tools/broken.py: python syntax: line 1: ") })
        assertTrue(report, lines.any { it.startsWith("run.sh: shell syntax: ") })
        assertEquals(
            "Checked 1 file(s) (1 python); 0 problem(s)",
            tool("files_check", """{"paths": ["tools/report.py"], "lint": false}"""),
        )

        assumeTrue("needs git", starts("git", "--version"))
        git("init", "-q")
        git("add", "-A")
        git("-c", "user.name=t", "-c", "user.email=t@example.invalid", "commit", "-qm", "init")
        write("tools/report.py", "def changed(:")
        val changed = tool("files_check", """{"changed": true, "lint": false}""")
        assertTrue(changed, changed.startsWith("Checked 1 file(s) (1 python); 1 problem(s)\ntools/report.py: python syntax: line 1: "))
    }

    @Test
    fun `check runs the installed linters on files that parse, lint adds the project's own tools, and lists the problems`() {
        val bin = fakeLinters()
        write(".eslintrc.json", "{}")
        write("run.sh", "#!/bin/sh", "echo ${'$'}1")
        write("tools/broken.py", "def broken(:")
        val path = "${bin.absolutePath}:${System.getenv("PATH")}"

        // files_check is read-only: it never runs the project's own eslint or one that loads its config.
        // Nor does it say "0 problem(s)" of a file nothing looked at.
        assertEquals(
            "Nothing checked in 1 file(s) (1 .ts): no syntax checker or linter for them ran; 1 TypeScript/JSX file(s) need a " +
                "TypeScript compiler (npm install -g typescript); only merge-conflict markers were looked for: 0 found\n" +
                "eslint not run: files_check runs nothing that loads the project's own code; use files_lint",
            tool("files_check", """{"paths": ["web/app.ts"], "linters": ["eslint"]}""", path = path, setup = NO_TYPESCRIPT),
        )
        // A file whose name looks like an option still reaches the linter as a file.
        write("--output-file=x.py", "import os")
        val dashed = tool("files_check", """{"paths": ["--output-file=x.py"], "linters": ["ruff"]}""", path = path)
        assertTrue(dashed, dashed.contains("\n--output-file=x.py:1:8: ruff: F401 unused import"))
        File(project, "--output-file=x.py").delete()

        val report = tool("files_lint", """{"linters": ["ruff", "shellcheck", "eslint"]}""", path = path, setup = NO_TYPESCRIPT)

        assertEquals(
            listOf(
                "Checked 7 file(s) (1 json, 2 python, 1 shell); 4 problem(s); 1 TypeScript/JSX file(s) not parsed: no TypeScript " +
                    "compiler installed (npm install -g typescript); linted with ruff (1), shellcheck (1), eslint (1)",
                "tools/broken.py: python syntax: line 1: " + report.lines()[1].substringAfter("python syntax: line 1: "),
                "run.sh:2:6: shellcheck: warning: Double quote to prevent globbing. [SC2086]",
                "tools/report.py:1:8: ruff: F401 unused import",
                "web/app.ts:3:3: eslint: Unexpected var. (no-var)",
            ).joinToString("\n"),
            report,
        )
        assertEquals(
            "Checked 1 file(s) (1 python); 1 problem(s); linted with ruff (1)\n" +
                "… 1 more problem(s); narrow paths or raise max_problems",
            tool("files_check", """{"paths": ["tools/report.py"], "linters": ["ruff"], "max_problems": 0}""", path = path),
        )
        assertEquals(
            "Checked 1 file(s) (1 shell); 0 problem(s)\nno shell linter installed (for example shellcheck)",
            tool("files_check", """{"paths": ["run.sh"], "linters": ["shellcheck"]}""", withoutPrograms = true),
        )
        assertEquals(
            "Checked 1 file(s) (1 python); 0 problem(s)\nruff skipped: out of time; check fewer files",
            tool(
                "files_check",
                """{"paths": ["tools/report.py"], "linters": ["ruff"]}""",
                path = path,
                setup = "m.LINT_BUDGET_S = 0",
            ),
        )
        assertEquals(
            "unknown linter(s) pylint; choose from ruff, flake8, shellcheck, eslint, ktlint, mypy, pyright, tsc",
            toolText("files_check", """{"linters": ["pylint"]}"""),
        )
    }

    @Test
    fun `check parses TypeScript and JSX without a tsconfig, with the TypeScript compiler installed`() {
        val lib = python("print(m._typescript_lib() or '')")
        assumeTrue("needs node and a global TypeScript", lib.isNotEmpty())
        write("web/view.tsx", "export const View = () => <div>{1}</div>;", "function (")
        write("web/broken.mts", "let x = ;")
        write("web/list.jsx", "export const List = () => <ul></ul>;")

        val report = tool("files_check", """{"paths": ["web"], "lint": false}""")

        assertEquals(
            listOf(
                "Checked 4 file(s) (1 jsx, 3 typescript); 2 problem(s)",
                "web/broken.mts: typescript syntax: line 1: Expression expected.",
                "web/view.tsx: typescript syntax: line 2: Identifier expected.",
            ).joinToString("\n"),
            report,
        )
    }

    /** A `bin` folder of ruff, shellcheck and eslint stand-ins, and a project-local eslint. */
    private fun fakeLinters(): File {
        val bin = folder.newFolder("bin")
        // Stand-ins that answer in each linter's machine-readable format, so the test does not
        // depend on what the host has installed.
        fake(
            File(bin, "ruff"),
            "printf '['; sep=''",
            "for f in \"${'$'}@\"; do",
            "  case \"${'$'}f\" in *.py)",
            "    printf '%s{\"filename\": \"%s\", \"code\": \"F401\", ' \"${'$'}sep\" \"${'$'}f\"",
            "    printf '\"message\": \"unused import\", \"location\": {\"row\": 1, \"column\": 8}}'",
            "    sep=',';;",
            "  esac",
            "done",
            "printf ']'",
            "exit 1",
        )
        fake(
            File(bin, "shellcheck"),
            "for f in \"${'$'}@\"; do case \"${'$'}f\" in -*) ;; *)",
            "  echo \"${'$'}f:2:6: warning: Double quote to prevent globbing. [SC2086]\"",
            "  echo \"${'$'}f:2:1: note: only a note [SC2000]\";;",
            "esac; done",
            "exit 1",
        )
        fake(File(bin, "eslint"), "echo 'not the project eslint' >&2", "exit 2")
        fake(
            File(project, "node_modules/.bin/eslint"),
            "printf '[{\"filePath\": \"%s/web/app.ts\", \"messages\": [' \"$(pwd)\"",
            "printf '{\"ruleId\": \"no-var\", \"severity\": 2, \"message\": \"Unexpected var.\", \"line\": 3, \"column\": 3}, '",
            "printf '{\"ruleId\": null, \"severity\": 1, \"message\": \"File ignored because of a matching ignore pattern.\"}]}]'",
            "exit 1",
        )
        return bin
    }
}
