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
 * The test runner tools (`andcode-files-tests.py`) the `and-code-files` MCP server loads, run under
 * the host's python3. A Kotlin project with a stand-in `gradlew` (a shell script that writes the
 * JUnit XML Gradle would) checks how tests are picked near a change, how failures are reported and
 * how a long run goes on in the background; pytest is used for real where it is installed.
 * Skipped where python3, git or sh is missing.
 */
class FilesTestsScriptTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var project: File
    private lateinit var cache: File

    @Before
    fun setUp() {
        assumeTrue("needs python3, git and sh", starts("python3", "-c", "pass") && starts("git", "--version") && starts("sh", "-c", "true"))
        project = folder.newFolder("project")
        cache = folder.newFolder("cache")
        writeGradleProject()
        git("init", "-q")
        git("add", "-A")
        git("-c", "user.name=t", "-c", "user.email=t@example.com", "commit", "-qm", "init")
    }

    /** Two JVM modules (lib, app) and a flavoured Android module (ui), with a stand-in gradlew. */
    private fun writeGradleProject() {
        write("settings.gradle.kts", "include(\":lib\", \":app\", \":ui\")")
        write("lib/build.gradle.kts", "plugins { kotlin(\"jvm\") }")
        write("app/build.gradle.kts", "plugins { kotlin(\"jvm\") }")
        write(
            "ui/build.gradle.kts",
            "plugins { id(\"com.android.library\") }",
            "android {",
            "    flavorDimensions += \"store\"",
            "    productFlavors {",
            "        create(\"play\") { dimension = \"store\" }",
            "        create(\"fdroid\") { dimension = \"store\" }",
            "    }",
            "}",
        )
        write("lib/src/main/kotlin/demo/Calc.kt", "package demo", "", "object Calc {", "    fun add(a: Int, b: Int) = a + b", "}")
        write("lib/src/test/kotlin/demo/CalcTest.kt", "package demo", "", "class CalcTest {", "    fun adds() = Calc.add(1, 2)", "}")
        write(
            "app/src/main/kotlin/demo/Totals.kt",
            "package demo",
            "",
            "object Totals {",
            "    fun sum(xs: List<Int>) = xs.fold(0) { acc, x -> Calc.add(acc, x) }",
            "}",
        )
        write(
            "app/src/test/kotlin/demo/SumsTest.kt",
            "package demo",
            "",
            "class SumsTest {",
            "    fun sums() = Totals.sum(listOf(1, 2))",
            "}",
        )
        write("app/src/test/kotlin/demo/OtherTest.kt", "package demo", "", "class OtherTest {", "    fun other() = 1", "}")
        write("ui/src/main/kotlin/demo/Screen.kt", "package demo", "", "class Screen", "")
        write("ui/src/test/kotlin/demo/ScreenTest.kt", "package demo", "", "class ScreenTest", "")
        write("ui/src/androidTest/kotlin/demo/ScreenUiTest.kt", "package demo", "", "class ScreenUiTest", "")
        // Writes a JUnit report for :app:test as Gradle does: SumsTest fails at line 9, CalcTest passes.
        write(
            "gradlew",
            "#!/bin/sh",
            "[ -n \"\$PIDFILE\" ] && echo \$\$ > \"\$PIDFILE\"",
            "[ -n \"\$BIG\" ] && head -c 10000000 /dev/zero | tr '\\0' x | fold -w 100",
            "[ -n \"\$STUBBORN\" ] && { (trap '' TERM; sleep 60) & echo \$! > \"\$STUBBORN\"; }",
            "[ -n \"\$SLEEP\" ] && sleep \"\$SLEEP\"",
            "mkdir -p app/build/test-results/test",
            "cat > app/build/test-results/test/TEST-demo.SumsTest.xml <<'EOF'",
            "<testsuite name=\"demo.SumsTest\" tests=\"2\" failures=\"1\">",
            "  <testcase name=\"sums\" classname=\"demo.SumsTest\">",
            "    <failure message=\"java.lang.AssertionError: expected:&lt;3&gt; but was:&lt;-1&gt;\">" +
                "java.lang.AssertionError: expected:&lt;3&gt; but was:&lt;-1&gt;",
            "\tat org.junit.Assert.fail(Assert.java:89)",
            "\tat demo.SumsTest.sums(SumsTest.kt:9)",
            "\tat java.base/jdk.internal.reflect.DirectMethodHandleAccessor.invoke(DirectMethodHandleAccessor.java:103)</failure>",
            "  </testcase>",
            "  <testcase name=\"adds\" classname=\"demo.CalcTest\"/>",
            "</testsuite>",
            "EOF",
            "echo \"ran \$*\"",
            "exit 1",
        )
        File(project, "gradlew").setExecutable(true)
    }

    @Test
    fun `tests near a change are picked by name and by the call graph, one Gradle run per build`() {
        val calc = File(project, "lib/src/main/kotlin/demo/Calc.kt")
        calc.writeText(calc.readText().replace("a + b", "a - b"))

        val plan = tool("files_run_tests", """{"dry_run": true}""")

        assertTrue(plan, plan.contains("gradle :app:test :lib:test (2 test class(es))"))
        assertTrue(plan, plan.contains("--tests demo.SumsTest"))
        assertTrue(plan, plan.contains("--tests demo.CalcTest"))
        assertFalse("unrelated tests are left out: $plan", plan.contains("OtherTest"))
        assertTrue(plan, plan.contains("--continue --console=plain"))
        assertFalse("a dry run makes no job folder", cache.listFiles().orEmpty().any { it.isDirectory })
    }

    @Test
    fun `an Android module runs its first flavour's debug unit tests and leaves out instrumented tests`() {
        File(project, "ui/src/main/kotlin/demo/Screen.kt").appendText("val x = 1\n")
        File(project, "ui/src/androidTest/kotlin/demo/ScreenUiTest.kt").appendText("val y = 1\n")

        val plan = tool("files_run_tests", """{"dry_run": true, "name": "renders"}""")

        assertTrue(plan, plan.contains(":ui:testPlayDebugUnitTest --tests demo.ScreenTest.*renders*"))
        assertTrue(plan, plan.contains("Left out 1 instrumented test file(s) under androidTest"))
        assertTrue(
            tool("files_run_tests", """{"dry_run": true, "gradle_task": "testFdroidDebugUnitTest"}""")
                .contains(":ui:testFdroidDebugUnitTest"),
        )
    }

    @Test
    fun `a failing run lists each failure with its file and line and the assertion, not the framework frames`() {
        val result = tool("files_run_tests", """{"files": ["app/src/test/kotlin/demo/SumsTest.kt"]}""")

        assertTrue(result, result.startsWith("FAILED: 1 failed, 1 passed, 0 skipped"))
        assertTrue(result, result.contains("1. SumsTest.sums — app/src/test/kotlin/demo/SumsTest.kt:9"))
        assertTrue(result, result.contains("java.lang.AssertionError: expected:<3> but was:<-1>"))
        assertTrue(result, result.contains("at demo.SumsTest.sums(SumsTest.kt:9)"))
        assertFalse(result, result.contains("org.junit.Assert"))
        assertFalse(result, result.contains("jdk.internal"))
        val log = File(result.substringAfter("Full output: ").trim())
        assertTrue("the full output stays in the runtime cache", log.isFile && log.canonicalPath.startsWith(cache.canonicalPath))
        assertTrue(log.readText(), log.readText().contains("ran :app:test --tests demo.SumsTest"))
        assertFalse("nothing is written into the project but the build's own reports", File(project, ".andcode").exists())
    }

    @Test
    fun `a run past the wait goes on in the background, refuses a second run and can be cancelled`() {
        val replies =
            calls(
                "files_run_tests" to """{"files": ["app/src/test/kotlin/demo/SumsTest.kt"], "wait": 1}""",
                "files_run_tests" to """{"files": ["app/src/test/kotlin/demo/SumsTest.kt"], "wait": 1}""",
                "files_test_results" to """{"job": "t1", "cancel": true, "wait": 20}""",
                "files_test_results" to """{}""",
                environment = mapOf("SLEEP" to "30"),
            )

        assertTrue(replies[0], replies[0].startsWith("Still running after"))
        assertTrue(replies[0], replies[0].contains("files_test_results with job: \"t1\""))
        assertTrue(replies[1], replies[1].startsWith("ERROR tests are already running here (job t1)"))
        assertTrue(replies[2], replies[2].startsWith("CANCELLED"))
        assertTrue(replies[3], replies[3].startsWith("- t1 (.): CANCELLED"))
    }

    @Test
    fun `a run still going when the files server exits is stopped with it`() {
        val pidFile = File(folder.root, "gradlew.pid")
        val replies =
            calls(
                "files_run_tests" to """{"files": ["app/src/test/kotlin/demo/SumsTest.kt"], "wait": 2}""",
                environment = mapOf("SLEEP" to "60", "PIDFILE" to pidFile.canonicalPath),
            )

        assertTrue(replies[0], replies[0].startsWith("Still running after"))
        val pid = pidFile.readText().trim().toLong()
        val deadline = System.currentTimeMillis() + 15_000
        while (alive(pid) && System.currentTimeMillis() < deadline) {
            Thread.sleep(100)
        }
        assertFalse("the test run outlived the server", alive(pid))
    }

    @Test
    fun `cancelling a run ends a process it started that ignores TERM`() {
        val childFile = File(folder.root, "stubborn.pid")
        val replies =
            calls(
                "files_run_tests" to """{"files": ["app/src/test/kotlin/demo/SumsTest.kt"], "wait": 1}""",
                "files_test_results" to """{"job": "t1", "cancel": true, "wait": 20}""",
                environment = mapOf("SLEEP" to "60", "STUBBORN" to childFile.canonicalPath),
            )

        assertTrue(replies[0], replies[0].startsWith("Still running after"))
        assertTrue(replies[1], replies[1].startsWith("CANCELLED"))
        val child = childFile.readText().trim().toLong()
        val deadline = System.currentTimeMillis() + 15_000
        while (alive(child) && System.currentTimeMillis() < deadline) {
            Thread.sleep(100)
        }
        assertFalse("a process that ignores TERM outlived the cancelled run", alive(child))
    }

    @Test
    fun `a huge output is kept to its start and its end`() {
        val result = tool("files_run_tests", """{"files": ["app/src/test/kotlin/demo/SumsTest.kt"]}""", mapOf("BIG" to "1"))

        assertTrue(result, result.startsWith("FAILED: 1 failed, 1 passed"))
        val log = File(result.substringAfter("Full output: ").trim())
        assertTrue("log is ${log.length()} bytes", log.length() < 8_500_000)
        val text = log.readText()
        assertTrue(text.contains("bytes of output left out ...]"))
        assertTrue(text.takeLast(300).contains("ran :app:test --tests demo.SumsTest"))
    }

    @Test
    fun `a test name that would read as an option is refused`() {
        val reply = JSONObject(callTool("files_run_tests", """{"scope": "all", "name": "--help"}"""))

        assertTrue(reply.toString(), reply.getBoolean("isError"))
    }

    @Test
    fun `nothing changed, nothing near the change and no git work tree each say what to do`() {
        assertTrue(tool("files_run_tests", "{}").startsWith("No files changed against HEAD, so there is nothing to test."))
        write("README.md", "changed")
        assertTrue(tool("files_run_tests", "{}").startsWith("Nothing to run for 1 file(s) changed against HEAD."))
        val outside = folder.newFolder("plain")
        val reply = JSONObject(callTool("files_run_tests", """{"path": "${outside.canonicalPath}"}"""))
        assertTrue(reply.getBoolean("isError"))
        val text = reply.getJSONArray("content").getJSONObject(0).getString("text")
        assertTrue(reply.toString(), text.contains("not inside a git work tree"))
    }

    /** "PASSED" over nothing that ran is not a clean run, and scope "all" is not advised to a call that passed it. */
    @Test
    fun `a run where the runner found no test says so, and scope all is not advised to a call that passed it`() {
        // A runner that reports a suite with no test in it, as Gradle does for a class without @Test.
        write(
            "gradlew",
            "#!/bin/sh",
            "mkdir -p app/build/test-results/test",
            "cat > app/build/test-results/test/TEST-demo.OtherTest.xml <<'EOF'",
            "<testsuite name=\"demo.OtherTest\" tests=\"0\" failures=\"0\">",
            "</testsuite>",
            "EOF",
        )
        File(project, "gradlew").setExecutable(true)

        val ranNothing = tool("files_run_tests", """{"scope": "all"}""")

        assertTrue(ranNothing, ranNothing.startsWith("PASSED: 0 failed, 0 passed, 0 skipped in"))
        assertTrue(
            ranNothing,
            ranNothing.contains("No tests ran: the runner found none to run where it looked (no test files there, or none matching name)."),
        )
        assertFalse("scope all was passed: $ranNothing", ranNothing.contains("Pass scope"))

        // An up-to-date Gradle task writes no new report: that is not "no tests found".
        File(project, "app/build").deleteRecursively()
        write("gradlew", "#!/bin/sh", "exit 0")
        val upToDate = tool("files_run_tests", """{"scope": "all"}""")

        assertTrue(upToDate, upToDate.contains("No test results: the runner finished without a report to read"))
        assertFalse(upToDate, upToDate.contains("No tests ran"))

        val noPytest = tool("files_run_tests", """{"scope": "all", "runner": "pytest"}""")

        assertTrue(noPytest, noPytest.contains("No pytest tests found under ., no matter which files changed."))
        assertFalse("scope all was passed: $noPytest", noPytest.contains("Pass scope"))
    }

    @Test
    fun `go test JSON and cargo test output are read into failures`() {
        val go =
            listOf(
                """{"Action":"run","Package":"m/calc","Test":"TestAdd"}""",
                """{"Action":"output","Package":"m/calc","Test":"TestAdd","Output":"=== RUN   TestAdd\n"}""",
                """{"Action":"output","Package":"m/calc","Test":"TestAdd","Output":"    calc_test.go:7: Add(1, 2) = -1, want 3\n"}""",
                """{"Action":"fail","Package":"m/calc","Test":"TestAdd"}""",
                """{"Action":"pass","Package":"m/calc","Test":"TestZero"}""",
                """{"Action":"fail","Package":"m/calc"}""",
            )
        val cargo =
            listOf(
                "test tests::adds ... FAILED",
                "test tests::zero ... ok",
                "",
                "failures:",
                "",
                "---- tests::adds stdout ----",
                "thread 'tests::adds' panicked at src/lib.rs:11:9:",
                "assertion `left == right` failed",
                "",
                "failures:",
                "    tests::adds",
                "",
                "test result: FAILED. 1 passed; 1 failed; 0 ignored; 0 measured; 0 filtered out",
            )
        val printed =
            python(
                "import json",
                "t = m.MODULES['andcode_files_tests']",
                "for parse, lines in ((t._parse_go, json.loads(r'''${org.json.JSONArray(go)}''')), " +
                    "(t._parse_cargo, json.loads(r'''${org.json.JSONArray(cargo)}'''))):",
                "    o = t.Outcome()",
                "    parse(lines, o)",
                "    print(json.dumps([o.passed, o.failed, o.failures]))",
            ).lines()

        assertEquals("""[1, 1, [["calc.TestAdd", "calc_test.go:7", ["    calc_test.go:7: Add(1, 2) = -1, want 3"]]]]""", printed[0])
        val cargoFailure = """["thread 'tests::adds' panicked at src/lib.rs:11:9:", "assertion `left == right` failed"]"""
        assertEquals("""[1, 1, [["tests::adds", "src/lib.rs:11", $cargoFailure]]]""", printed[1])
    }

    @Test
    fun `a Go failure is placed where the test stopped, after its logging`() {
        val go =
            listOf(
                """{"Action":"run","Package":"m/calc","Test":"TestAdd"}""",
                """{"Action":"output","Package":"m/calc","Test":"TestAdd","Output":"    calc_test.go:5: case 0\n"}""",
                """{"Action":"output","Package":"m/calc","Test":"TestAdd","Output":"    calc_test.go:5: case 1\n"}""",
                """{"Action":"output","Package":"m/calc","Test":"TestAdd","Output":"    calc_test.go:9: Add(1, 2) = -1, want 3\n"}""",
                """{"Action":"fail","Package":"m/calc","Test":"TestAdd"}""",
            )
        val printed =
            python(
                "import json",
                "t = m.MODULES['andcode_files_tests']",
                "o = t.Outcome()",
                "t._parse_go(json.loads(r'''${org.json.JSONArray(go)}'''), o)",
                "print(json.dumps(o.failures[0][:2]))",
            )

        // The first line the test wrote was that of a loop's logging, not of the assertion.
        assertEquals("calc_test.go:9", org.json.JSONArray(printed).getString(1))
    }

    @Test
    fun `pytest runs the tests named after a changed module and those the call graph reaches`() {
        assumeTrue("needs pytest", starts("python3", "-c", "import pytest"))
        write("pyproject.toml", "[project]", "name = \"demo\"", "version = \"0\"")
        write("pkg/__init__.py")
        write("pkg/calc.py", "def add(a, b):", "    return a + b")
        write("pkg/other.py", "from pkg.calc import add", "", "", "def total(xs):", "    return add(xs[0], xs[1])")
        write("tests/test_calc.py", "from pkg.calc import add", "", "", "def test_add():", "    assert add(1, 2) == 3")
        write("tests/test_sums.py", "from pkg.other import total", "", "", "def test_total():", "    assert total([1, 2]) == 3")
        write("tests/test_unrelated.py", "def test_nothing():", "    assert True")
        git("add", "-A")
        git("-c", "user.name=t", "-c", "user.email=t@example.com", "commit", "-qm", "python")
        write("pkg/calc.py", "def add(a, b):", "    return a - b")

        val result = tool("files_run_tests", """{"runner": "pytest"}""")

        assertTrue(result, result.startsWith("FAILED: 2 failed, 0 passed"))
        assertTrue(result, result.contains("Picked test files: 0 changed, 1 by name, 1 by call graph."))
        assertTrue(result, result.contains("test_calc.test_add — tests/test_calc.py:5"))
        assertTrue(result, result.contains("test_sums.test_total — tests/test_sums.py:5"))
        assertFalse(result, result.contains("test_unrelated"))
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

    /** Whether [pid] is a live process (not a zombie); unit tests compile against android.jar, which has no ProcessHandle. */
    private fun alive(pid: Long): Boolean {
        val stat = File("/proc/$pid/stat")
        return stat.exists() && !runCatching { stat.readText() }.getOrDefault("").substringAfterLast(')').trimStart().startsWith("Z")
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

    /** A tool's reply text, failing the test if the tool reported an error. */
    private fun tool(
        name: String,
        arguments: String,
        environment: Map<String, String> = emptyMap(),
    ): String {
        val reply = JSONObject(callTool(name, arguments, environment))
        check(!reply.optBoolean("isError")) { reply.toString() }
        return reply.getJSONArray("content").getJSONObject(0).getString("text")
    }

    /** [setup] runs after the server is loaded, before the call: lines like `m.MODULES['andcode_files_tests'].GRAPH_BUDGET_S = 0`. */
    private fun callTool(
        name: String,
        arguments: String,
        environment: Map<String, String> = emptyMap(),
        setup: List<String> = emptyList(),
    ): String {
        val request = JSONObject().put("name", name).put("arguments", JSONObject(arguments))
        return python(
            "import json, os",
            *environment.map { (key, value) -> "os.environ['$key'] = r'''$value'''" }.toTypedArray(),
            *setup.toTypedArray(),
            "request = json.loads(r'''$request''')",
            "reply = m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': request})",
            "print(json.dumps(reply['result']))",
        )
    }

    /** Several calls in one server process, as an agent makes them; an error reply is prefixed with "ERROR ". */
    private fun calls(
        vararg requests: Pair<String, String>,
        environment: Map<String, String> = emptyMap(),
    ): List<String> {
        val lines =
            requests.map { (name, arguments) ->
                val request = JSONObject().put("name", name).put("arguments", JSONObject(arguments))
                "reply(json.loads(r'''$request'''))"
            }
        val output =
            python(
                "import json, os",
                *environment.map { (key, value) -> "os.environ['$key'] = r'''$value'''" }.toTypedArray(),
                "def reply(request):",
                "    result = m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': request})['result']",
                "    text = result['content'][0]['text']",
                "    print(json.dumps(('ERROR ' if result.get('isError') else '') + text))",
                *lines.toTypedArray(),
            )
        return output.lines().map { JSONObject("{\"v\": $it}").getString("v") }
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
