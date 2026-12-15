package com.yugahashimoto.andcode.runtime.local

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * How `files_run_tests` (`andcode-files-tests.py`) keeps its default scope fast on a name that very many
 * test files use: it refuses at once when more test files than its limit use what changed, and counts
 * only the files that really do. Run under the host's python3; skipped where python3 or git is missing.
 */
class FilesTestsLimitScriptTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var project: File
    private lateinit var cache: File

    @Before
    fun setUp() {
        assumeTrue("needs python3 and git", starts("python3", "-c", "pass") && starts("git", "--version"))
        project = folder.newFolder("project")
        cache = folder.newFolder("cache")
        git("init", "-q")
    }

    @Test
    fun `the default scope refuses at once when more test files than its limit use what changed`() {
        write("pyproject.toml", "[project]", "name = \"demo\"", "version = \"0\"")
        write("pkg/__init__.py")
        write("pkg/core.py", "def size(x):", "    \"\"\"How big x is.\"\"\"", "    return len(x)")
        write("tests/test_core.py", "from pkg.core import size", "", "", "def test_size():", "    assert size(\"ab\") == 2")
        for (i in 1..205) {
            write("tests/test_use_$i.py", "from pkg.core import size", "", "", "def test_use_$i():", "    assert size(\"a\" * $i) == $i")
        }
        git("add", "-A")
        git("-c", "user.name=t", "-c", "user.email=t@example.com", "commit", "-qm", "python")

        // A docstring edit reaches no caller: only the test named after the module is near it.
        write("pkg/core.py", "def size(x):", "    \"\"\"How long x is.\"\"\"", "    return len(x)")
        val quiet = JSONObject(callTool("files_run_tests", """{"dry_run": true}"""))
        val quietText = quiet.getJSONArray("content").getJSONObject(0).getString("text")
        assertFalse(quiet.toString(), quiet.optBoolean("isError"))
        assertFalse(quietText, quietText.contains("test_use_"))
        if (starts("python3", "-c", "import pytest")) assertTrue(quietText, quietText.contains("tests/test_core.py"))

        // A real change: 206 test files use the name, known from one search, before any of them is read.
        write("pkg/core.py", "def size(x):", "    \"\"\"How long x is.\"\"\"", "    return len(x) + 0")
        val refused = JSONObject(callTool("files_run_tests", """{"dry_run": true}"""))
        val text = refused.getJSONArray("content").getJSONObject(0).getString("text")
        assertTrue(refused.toString(), refused.getBoolean("isError"))
        assertTrue(text, text.startsWith("About 206 test files use the name size, over the limit of 200, so nothing ran."))
        assertTrue(text, text.contains("The tests in the changed files' own folders are tests/test_core.py."))
        assertTrue(text, text.endsWith("Or pass scope: \"all\" to run every test."))

        // Changed test files over the limit are refused the same way, with a few of them named.
        git("checkout", "--", "pkg/core.py")
        for (i in 1..205) {
            write("tests/test_use_$i.py", "from pkg.core import size", "", "", "def test_use_$i():", "    assert size(\"b\" * $i) == $i")
        }
        val changed = JSONObject(callTool("files_run_tests", """{"dry_run": true}"""))
        val changedText = changed.getJSONArray("content").getJSONObject(0).getString("text")
        assertTrue(changed.toString(), changed.getBoolean("isError"))
        assertTrue(changedText, changedText.startsWith("205 test files are near the changes, over the limit of 200, so nothing ran."))
    }

    @Test
    fun `a name used only as an attribute in many test files does not count against the limit`() {
        write("pyproject.toml", "[project]", "name = \"demo\"", "version = \"0\"")
        write("pkg/__init__.py")
        write("pkg/core.py", "def size(x):", "    return len(x)")
        write("tests/test_core.py", "from pkg.core import size", "", "", "def test_size():", "    assert size(\"ab\") == 2")
        for (i in 1..250) {
            write("tests/test_box_$i.py", "class Box:", "    size = 3", "", "", "def test_box_$i():", "    assert Box().size == 3")
        }
        git("add", "-A")
        git("-c", "user.name=t", "-c", "user.email=t@example.com", "commit", "-qm", "python")

        write("pkg/core.py", "def size(x):", "    return len(x) + 0")
        val result = JSONObject(callTool("files_run_tests", """{"dry_run": true}"""))
        val text = result.getJSONArray("content").getJSONObject(0).getString("text")
        assertFalse(result.toString(), result.optBoolean("isError"))
        assertFalse(text, text.contains("test_box_"))
        if (starts("python3", "-c", "import pytest")) assertTrue(text, text.contains("tests/test_core.py"))
    }

    @Test
    fun `a same-named method called on a class imported from where the name lives does not count against the limit`() {
        write("pyproject.toml", "[project]", "name = \"shop\"", "version = \"0\"")
        write("shop/__init__.py")
        write("shop/models.py", "class Order:", "    objects = None")
        write("shop/utils.py", "def first(items):", "    return items[0]")
        write("tests/test_utils.py", "from shop.utils import first", "", "", "def test_first():", "    assert first([1]) == 1")
        for (i in 1..211) {
            write(
                "tests/test_order_$i.py",
                "from shop.models import Order",
                "",
                "",
                "def test_order_$i():",
                "    assert Order.objects is None or Order.objects.first()",
            )
        }
        git("add", "-A")
        git("-c", "user.name=t", "-c", "user.email=t@example.com", "commit", "-qm", "python")

        write("shop/utils.py", "def first(items):", "    return items[0] if items else None")
        val result = JSONObject(callTool("files_run_tests", """{"dry_run": true}"""))
        val text = result.getJSONArray("content").getJSONObject(0).getString("text")
        assertFalse(result.toString(), result.optBoolean("isError"))
        assertFalse(text, text.contains("test_order_"))
        if (starts("python3", "-c", "import pytest")) assertTrue(text, text.contains("tests/test_utils.py"))
    }

    @Test
    fun `a same-named static import from a library does not count against the limit`() {
        write("settings.gradle.kts", "rootProject.name = \"demo\"")
        write("build.gradle.kts", "plugins { kotlin(\"jvm\") }")
        write("gradlew", "#!/bin/sh", "echo \"ran \$*\"")
        File(project, "gradlew").setExecutable(true)
        write("src/main/kotlin/com/app/Check.kt", "package com.app", "", "fun verify(x: Int): Boolean = x > 0")
        write("src/test/kotlin/com/app/CheckTest.kt", "package com.app", "", "class CheckTest {", "    fun ok() = verify(1)", "}")
        for (i in 1..210) {
            write(
                "src/test/kotlin/com/app/Mock${i}Test.kt",
                "package com.app",
                "",
                "import org.mockito.Mockito.verify",
                "",
                "class Mock${i}Test {",
                "    fun m() = verify(Any())",
                "}",
            )
        }
        git("add", "-A")
        git("-c", "user.name=t", "-c", "user.email=t@example.com", "commit", "-qm", "kotlin")

        write("src/main/kotlin/com/app/Check.kt", "package com.app", "", "fun verify(x: Int): Boolean = x >= 1")
        val result = JSONObject(callTool("files_run_tests", """{"dry_run": true}"""))
        val text = result.getJSONArray("content").getJSONObject(0).getString("text")
        assertFalse(result.toString(), result.optBoolean("isError"))
        assertFalse(text, text.contains("over the limit"))
        assertTrue(text, text.contains("com.app.CheckTest"))
    }

    @Test
    fun `a change in another language does not count tests that import a same-named function`() {
        write("pyproject.toml", "[project]", "name = \"demo\"", "version = \"0\"")
        write("app/__init__.py")
        write("app/other.py", "def other(x):", "    return x")
        write("app/utils.py", "def validate(x):", "    return bool(x)")
        write("web/utils.ts", "export function validate(x: string): boolean {", "  return x.length > 0", "}")
        write("tests/test_other.py", "from app.other import other", "", "", "def test_other():", "    assert other(1) == 1")
        for (i in 1..205) {
            write("tests/test_v_$i.py", "from app.utils import validate", "", "", "def test_v_$i():", "    assert validate(\"a\")")
        }
        git("add", "-A")
        git("-c", "user.name=t", "-c", "user.email=t@example.com", "commit", "-qm", "mixed")

        write("app/other.py", "def other(x):", "    return x + 0")
        write("web/utils.ts", "export function validate(x: string): boolean {", "  return x.length >= 1", "}")
        val result = JSONObject(callTool("files_run_tests", """{"dry_run": true}"""))
        val text = result.getJSONArray("content").getJSONObject(0).getString("text")
        assertFalse(result.toString(), result.optBoolean("isError"))
        assertFalse(text, text.contains("test_v_"))
        if (starts("python3", "-c", "import pytest")) assertTrue(text, text.contains("tests/test_other.py"))
    }

    @Test
    fun `a changed constructor does not count tests that only import its class`() {
        write("pyproject.toml", "[project]", "name = \"shop\"", "version = \"0\"")
        write("shop/__init__.py")
        write("shop/models.py", "class Order:", "    objects = None", "", "    def __init__(self, n):", "        self.n = n")
        write("tests/test_models.py", "from shop.models import Order", "", "", "def test_order():", "    assert Order(1).n == 1")
        for (i in 1..211) {
            val body = arrayOf("def test_order_$i():", "    assert Order.objects is None")
            write("tests/test_order_$i.py", "from shop.models import Order", "", "", *body)
        }
        git("add", "-A")
        git("-c", "user.name=t", "-c", "user.email=t@example.com", "commit", "-qm", "python")

        write("shop/models.py", "class Order:", "    objects = None", "", "    def __init__(self, n):", "        self.n = n + 0")
        val result = JSONObject(callTool("files_run_tests", """{"dry_run": true}"""))
        val text = result.getJSONArray("content").getJSONObject(0).getString("text")
        assertFalse(result.toString(), result.optBoolean("isError"))
        assertFalse(text, text.contains("test_order_"))
        if (starts("python3", "-c", "import pytest")) assertTrue(text, text.contains("tests/test_models.py"))
    }

    @Test
    fun `a same-named variable imported from a sibling module does not count against the limit`() {
        write("pyproject.toml", "[project]", "name = \"demo\"", "version = \"0\"")
        write("pkg/__init__.py")
        write("pkg/core.py", "def logger(name):", "    return name")
        write("pkg/log.py", "import logging", "", "logger = logging.getLogger(\"demo\")")
        write("tests/test_core.py", "from pkg.core import logger", "", "", "def test_logger():", "    assert logger(\"a\") == \"a\"")
        for (i in 1..210) {
            write("tests/test_log_$i.py", "from pkg.log import logger", "", "", "def test_log_$i():", "    logger.info(\"x\")")
        }
        git("add", "-A")
        git("-c", "user.name=t", "-c", "user.email=t@example.com", "commit", "-qm", "python")

        write("pkg/core.py", "def logger(name):", "    return name + \"\"")
        val result = JSONObject(callTool("files_run_tests", """{"dry_run": true}"""))
        val text = result.getJSONArray("content").getJSONObject(0).getString("text")
        assertFalse(result.toString(), result.optBoolean("isError"))
        assertFalse(text, text.contains("test_log_"))
        if (starts("python3", "-c", "import pytest")) assertTrue(text, text.contains("tests/test_core.py"))
    }

    @Test
    fun `a same-named name imported from the package above does not count against the limit`() {
        write("pyproject.toml", "[project]", "name = \"demo\"", "version = \"0\"")
        write("pkg/__init__.py", "import logging", "", "logger = logging.getLogger(\"demo\")")
        write("pkg/core.py", "def logger(name):", "    return name")
        write("tests/test_core.py", "from pkg.core import logger", "", "", "def test_logger():", "    assert logger(\"a\") == \"a\"")
        for (i in 1..210) {
            write("tests/test_log_$i.py", "from pkg import logger", "", "", "def test_log_$i():", "    logger.info(\"x\")")
        }
        git("add", "-A")
        git("-c", "user.name=t", "-c", "user.email=t@example.com", "commit", "-qm", "python")

        write("pkg/core.py", "def logger(name):", "    return name + \"\"")
        val result = JSONObject(callTool("files_run_tests", """{"dry_run": true}"""))
        val text = result.getJSONArray("content").getJSONObject(0).getString("text")
        assertFalse(result.toString(), result.optBoolean("isError"))
        assertFalse(text, text.contains("test_log_"))
    }

    @Test
    fun `a refusal counted through a caller names that caller`() {
        write("pyproject.toml", "[project]", "name = \"demo\"", "version = \"0\"")
        write("pkg/__init__.py")
        write("pkg/fmt.py", "def fmt_value(v):", "    return str(v)")
        write("pkg/render.py", "from pkg.fmt import fmt_value", "", "", "def render(v):", "    return \"<\" + fmt_value(v) + \">\"")
        write("tests/test_fmt.py", "from pkg.fmt import fmt_value", "", "", "def test_fmt():", "    assert fmt_value(1) == \"1\"")
        for (i in 1..250) {
            write("tests/test_r_$i.py", "from pkg.render import render", "", "", "def test_r_$i():", "    assert render(1)")
        }
        git("add", "-A")
        git("-c", "user.name=t", "-c", "user.email=t@example.com", "commit", "-qm", "python")

        write("pkg/fmt.py", "def fmt_value(v):", "    return str(v) + \"\"")
        val result = JSONObject(callTool("files_run_tests", """{"dry_run": true}"""))
        val text = result.getJSONArray("content").getJSONObject(0).getString("text")
        assertTrue(result.toString(), result.optBoolean("isError"))
        assertTrue(text, text.contains("test files use the name render, which calls fmt_value, over the limit of 200, so nothing ran."))
        assertTrue(text, text.contains("The tests in the changed files' own folders are tests/test_fmt.py."))
    }

    @Test
    fun `a plain call statement is not read as a possible definition`() {
        val graph = "m.MODULES['andcode_files_graph']"
        val lines =
            listOf(
                "print(bool($graph._definition_hint('track', 'python').search('    track(1)')))",
                "print(bool($graph._definition_hint('track', 'python').search('def track(n):')))",
                "print(bool($graph._definition_hint('track', 'kotlin').search('    track(1)')))",
                "print(bool($graph._definition_hint('track', 'java').search('    void track(int n) {')))",
                "print(bool($graph._definition_hint('track', 'java').search('    assert track(1);')))",
            )
        assertEquals("False\nTrue\nFalse\nTrue\nFalse", python(*lines.toTypedArray()))
    }

    @Test
    fun `a same-named function imported from elsewhere does not count against the limit`() {
        write("pyproject.toml", "[project]", "name = \"demo\"", "version = \"0\"")
        write("pkg/__init__.py")
        write("pkg/http.py", "def patch(url):", "    return url")
        write("pkg/client.py", "class Client:", "    pass")
        write("tests/test_http.py", "from pkg.http import patch", "", "", "def test_patch():", "    assert patch(\"u\") == \"u\"")
        for (i in 1..250) {
            write(
                "tests/test_mock_$i.py",
                "from unittest import mock",
                "from unittest.mock import patch",
                "",
                "from pkg.client import Client",
                "",
                "",
                "@patch(\"os.getcwd\")",
                "def test_mock_$i(cwd):",
                "    assert Client() is not None",
                "",
                "",
                "@mock.patch(\"os.getpid\")",
                "def test_pid_$i(pid):",
                "    assert Client() is not None",
            )
        }
        git("add", "-A")
        git("-c", "user.name=t", "-c", "user.email=t@example.com", "commit", "-qm", "python")

        write("pkg/http.py", "def patch(url):", "    return url + \"\"")
        // With no time to read the files, the call graph stops; the imports still show the test files don't count.
        val noTime = listOf("m.MODULES['andcode_files_tests'].GRAPH_BUDGET_S = 0")
        val hurried = JSONObject(callTool("files_run_tests", """{"dry_run": true}""", setup = noTime))
        val hurriedText = hurried.getJSONArray("content").getJSONObject(0).getString("text")
        assertFalse(hurried.toString(), hurried.optBoolean("isError"))
        assertTrue(hurriedText, hurriedText.contains("The call graph stopped after"))
        assertFalse(hurriedText, hurriedText.contains("test_mock_"))

        val result = JSONObject(callTool("files_run_tests", """{"dry_run": true}"""))
        val text = result.getJSONArray("content").getJSONObject(0).getString("text")
        assertFalse(result.toString(), result.optBoolean("isError"))
        assertFalse(text, text.contains("test_mock_"))
        if (starts("python3", "-c", "import pytest")) assertTrue(text, text.contains("tests/test_http.py"))
    }

    @Test
    fun `go tests do not count against the limit on test files`() {
        write("go.mod", "module example.com/demo", "", "go 1.21")
        val clamp = listOf("package util", "", "func Clamp(v, lo, hi int) int {", "\tif v < lo {", "\t\treturn lo", "\t}")
        write("util/util.go", *(clamp + listOf("\treturn v", "}")).toTypedArray())
        for (p in 1..25) {
            val run = "func Run(v int) int { return util.Clamp(v, 0, 9) }"
            write("svc$p/svc.go", "package svc$p", "", "import \"example.com/demo/util\"", "", run)
            for (t in 1..9) {
                write(
                    "svc$p/c${t}_test.go",
                    "package svc$p",
                    "",
                    "import (",
                    "\t\"testing\"",
                    "",
                    "\t\"example.com/demo/util\"",
                    ")",
                    "",
                    "func TestClamp$t(t *testing.T) {",
                    "\tif util.Clamp($t, 0, 9) != $t {",
                    "\t\tt.Fatal()",
                    "\t}",
                    "}",
                )
            }
        }
        git("add", "-A")
        git("-c", "user.name=t", "-c", "user.email=t@example.com", "commit", "-qm", "go")

        write("util/util.go", *(clamp + listOf("\treturn v + 0", "}")).toTypedArray())
        val result = JSONObject(callTool("files_run_tests", """{"dry_run": true}"""))
        val text = result.getJSONArray("content").getJSONObject(0).getString("text")
        assertFalse(result.toString(), result.optBoolean("isError"))
        if (starts("go", "version")) assertTrue(text, text.contains("./svc25"))
    }


    private fun write(
        path: String,
        vararg lines: String,
    ) {
        File(project, path).apply {
            parentFile?.mkdirs()
            writeText(lines.joinToString("\n", postfix = "\n"))
        }
    }

    private fun git(vararg args: String) {
        val process = ProcessBuilder(listOf("git") + args).directory(project).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0) { output }
    }

    /** [setup] runs after the server is loaded, before the call: lines like `m.MODULES['andcode_files_tests'].GRAPH_BUDGET_S = 0`. */
    private fun callTool(
        name: String,
        arguments: String,
        setup: List<String> = emptyList(),
    ): String {
        val request = JSONObject().put("name", name).put("arguments", JSONObject(arguments))
        return python(
            "import json, os",
            *setup.toTypedArray(),
            "request = json.loads(r'''$request''')",
            "reply = m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': request})",
            "print(json.dumps(reply['result']))",
        )
    }

    /** Loads the files server, which loads the graph and test scripts beside it, as module `m` and runs [lines]. */
    private fun python(vararg lines: String): String {
        val driver =
            folder.newFile().apply {
                writeText(
                    (
                        listOf(
                            "import importlib.util, os",
                            "os.environ['ANDCODE_TEST_CACHE'] = r'''${cache.canonicalPath}'''",
                            "os.environ['ANDCODE_GRAPH_CACHE'] = r'''${cache.parentFile.canonicalPath}/graph'''",
                            "os.chdir(r'''${project.canonicalPath}''')",
                            "spec = importlib.util.spec_from_file_location('m', r'''${script.absolutePath}''')",
                            "m = importlib.util.module_from_spec(spec)",
                            "spec.loader.exec_module(m)",
                        ) + lines
                    ).joinToString("\n", postfix = "\n"),
                )
            }
        // -B: loading the scripts must not leave a __pycache__ beside them in the assets.
        val process = ProcessBuilder("python3", "-I", "-B", driver.absolutePath).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(120, TimeUnit.SECONDS) && process.exitValue() == 0) { output }
        return output.trim()
    }

    private fun starts(vararg command: String): Boolean =
        runCatching {
            val process = ProcessBuilder(*command).redirectErrorStream(true).start()
            process.inputStream.readBytes()
            process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0
        }.getOrDefault(false)

    private companion object {
        val script: File =
            listOf("src/main/assets/scripts/andcode-files-mcp.py", "app/src/main/assets/scripts/andcode-files-mcp.py")
                .map(::File)
                .first { it.isFile }
    }
}
