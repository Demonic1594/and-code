package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * files_impact on the changes against HEAD: what calls a changed or removed definition, which changes
 * touch only docstrings, comments or blank lines, and how the walk stops on a very popular function.
 * Run against the project of [FilesGraphProject]; skipped where python3 or git is missing.
 */
class FilesImpactScriptTest : FilesGraphProject() {
    @Test
    fun `change impact lists what calls a removed or changed definition and the tests to run`() {
        assumeTrue("needs git", starts("git", "--version"))
        git("init", "-q")
        git("add", "-A")
        git("-c", "user.name=t", "-c", "user.email=t@example.com", "commit", "-qm", "base")
        write(
            "app/src/main/kotlin/demo/Screen.kt",
            "package demo",
            "",
            "class Screen {",
            "    private val greeter: Greeter = Greeter(\"x\")",
            "",
            "    fun refresh() {",
            "        render()",
            "    }",
            "}",
        )
        write("tools/new.py", "def fresh():", "    return 1")

        val change = tool(IMPACT, "{}")
        // The old name, no longer listed, still answers.
        val timing = Regex("""\(\d+\.\d s\)""")
        assertEquals(change.replace(timing, ""), tool("files_change_impact", "{}").replace(timing, ""))
        assertTrue(change, change.contains("Will break"))
        assertTrue(change, change.contains("app/src/main/kotlin/demo/Screen.kt: changed Screen.refresh; removed Screen.render"))
        assertTrue(
            change,
            change.contains(
                "Will break (uses a removed definition):\n" +
                    "  app/src/main/kotlin/demo/Screen.kt:7 Screen.refresh still uses removed Screen.render",
            ),
        )
        assertTrue(change, change.contains("Tests to run: app/src/test/kotlin/demo/ScreenTest.kt"))
        assertTrue(change, change.contains("tools/new.py"))
    }

    @Test
    fun `what uses the definitions of a deleted file is told`() {
        assumeTrue("needs git", starts("git", "--version"))
        write("app/src/main/kotlin/demo/Store.kt", "package demo\n\nclass Store {\n    fun save() = 1\n}")
        write("app/src/main/kotlin/demo/Top.kt", "package demo\n\nfun top() = 1")
        write("app/src/main/kotlin/demo/Kept.kt", "package demo\n\nclass Kept(val store: Store) {\n    fun go() = store.save()\n}")
        write("app/src/main/kotlin/demo/Use.kt", "package demo\n\nfun use() = top()")
        commitAll()
        File(project, "app/src/main/kotlin/demo/Store.kt").delete()
        File(project, "app/src/main/kotlin/demo/Top.kt").delete()

        val change = tool(IMPACT, "{}")

        assertTrue(change, change.contains("app/src/main/kotlin/demo/Kept.kt:4 Kept.go still uses removed Store.save"))
        assertTrue(change, change.contains("app/src/main/kotlin/demo/Use.kt:3 use still uses removed top"))
    }

    @Test
    fun `a call on a class that overrides the method is one of the method above`() {
        write("app/src/main/kotlin/demo/Source.kt", "package demo\n\ninterface Source {\n    fun load(): String\n}")
        write("app/src/main/kotlin/demo/Remote.kt", "package demo\n\nclass Remote : Source {\n    override fun load() = \"a\"\n}")
        write("app/src/main/kotlin/demo/Loader.kt", "package demo\n\nclass Loader(val from: Remote) {\n    fun go() = from.load()\n}")

        val impact = tool(IMPACT, """{"symbol": "Source.load"}""")

        // The only file that says what Remote stands on is the one that overrides the method.
        assertTrue(impact, impact.contains("4 likely: Loader.go — fun go() = from.load()"))
    }

    @Test
    fun `the callers of code in a folder that is only called as one of tests is are looked for`() {
        write("app/net.py", "def measure():", "    return 7")
        write("app/src/loadTest/runner.py", "from app.net import measure", "", "", "def drive():", "    return measure()")
        write("checks/flow.py", "from app.src.loadTest.runner import drive", "", "", "def follow():", "    return drive()")

        val reply = tool(IMPACT, """{"symbol": "measure", "file": "app/net.py", "depth": 2}""")

        assertTrue(reply, reply.contains("app/src/loadTest/runner.py"))
        assertTrue(reply, reply.contains("checks/flow.py"))
    }

    @Test
    fun `a change only to docstrings, comments or blank lines traces no callers`() {
        assumeTrue("needs git", starts("git", "--version"))
        write("tools/run.sh", "run_it() {", "  if [ \$# -gt 0 ]; then echo hi; fi", "}", "", "main() {", "  run_it \"\$@\"", "}")
        write("tools/limits.py", "LIMIT = 10")
        val url = "fun url(secure: Boolean, host: String) = \"\${if (secure) \"https://\" else \"http://\"}\$host\""
        write("app/src/main/kotlin/demo/Url.kt", "package demo", "", url)
        commitAll()
        write(
            "tools/report.py",
            "import json",
            "",
            "",
            "class Report:",
            "    def render(self, rows):",
            "        \"\"\"Turns rows into JSON text.\"\"\"",
            "",
            "        # One line per call.",
            "        return json.dumps(rows)",
            "",
            "",
            "def build_report(rows):",
            "    return Report().render(rows)",
        )
        val greeter = File(project, "app/src/main/kotlin/demo/Greeter.kt")
        val comment = "/* loud() named in a comment\n       is still not a call */"
        greeter.writeText(greeter.readText().replace("// loud() in a comment is not a call", comment))

        val quiet = tool(IMPACT, "{}")
        assertTrue(quiet, quiet.contains("tools/report.py: only docstrings, comments or blank lines in Report.render"))
        assertTrue(quiet, quiet.contains("app/src/main/kotlin/demo/Greeter.kt: only docstrings, comments or blank lines in Greeter.loud"))
        assertTrue(quiet, quiet.contains("No callers affected: the changes touch only docstrings, comments or blank lines."))
        assertFalse(quiet, quiet.contains("Depth 1"))

        // A change outside every definition is not called comment-only.
        File(project, "tools/limits.py").writeText("LIMIT = 99\n")
        val mixed = tool(IMPACT, "{}")
        assertTrue(mixed, mixed.contains("No callers traced: the changes in definitions touch only docstrings, comments or blank lines,"))
        assertFalse(mixed, mixed.contains("No callers affected"))

        // A string is code: changing one is traced.
        greeter.writeText(greeter.readText().replace("\"shout() in a string\"", "\"shout() in a string!\""))
        val string = tool(IMPACT, "{}")
        assertTrue(string, string.contains("app/src/main/kotlin/demo/Greeter.kt: changed Greeter.loud"))
        assertTrue(string, string.contains("Depth 1, direct callers"))

        // In shell, `#` after `$` is code, and in Kotlin `//` inside a string in a template is too: both are traced.
        val script = File(project, "tools/run.sh")
        script.writeText(script.readText().replace("-gt 0", "-gt 1"))
        val urlFile = File(project, "app/src/main/kotlin/demo/Url.kt")
        urlFile.writeText(urlFile.readText().replace("\$host\"", "\$host/api\""))
        val loud = tool(IMPACT, "{}")
        assertTrue(loud, loud.contains("app/src/main/kotlin/demo/Greeter.kt: changed Greeter.loud"))
        assertTrue(loud, loud.contains("tools/run.sh: changed run_it"))
        assertTrue(loud, loud.contains("app/src/main/kotlin/demo/Url.kt: changed url"))
        assertTrue(loud, loud.contains("Depth 1, direct callers"))
    }

    @Test
    fun `code between two same-named definitions is traced even when the same hunk changes a comment in one`() {
        assumeTrue("needs git", starts("git", "--version"))
        val shape = listOf("class C:", "    @property", "    def x(self):", "        return self._x  # c", "    y = 1", "")
        val setter = listOf("    @x.setter", "    def x(self, value):", "        self._x = value")
        write("lib/shape.py", *(shape + setter).toTypedArray())
        commitAll()
        // One hunk runs from the getter's comment into the class attribute after it: that attribute is code.
        val changed = shape.map { it.replace("# c", "# c2").replace("y = 1", "y = 2") }
        write("lib/shape.py", *(changed + setter).toTypedArray())

        val reply = tool(IMPACT, "{}")
        assertTrue(reply, reply.contains("lib/shape.py: changed C.x"))
        assertFalse(reply, reply.contains("only docstrings, comments or blank lines"))
        assertFalse(reply, reply.contains("No callers affected"))
    }

    @Test
    fun `a changed Python file holding an if-elif chain too deep to compare is still traced`() {
        assumeTrue("needs git", starts("git", "--version"))
        val branches = (1..400).flatMap { listOf("    ${if (it == 1) "if" else "elif"} x == $it:", "        return $it") }
        val dispatch = listOf("def dispatch(x):") + branches + listOf("", "")
        write("lib/core.py", *(dispatch + listOf("def f():", "    return \"one\"")).toTypedArray())
        commitAll()
        write("lib/core.py", *(dispatch + listOf("def f():", "    return \"two\"")).toTypedArray())

        val reply = tool(IMPACT, "{}")
        assertTrue(reply, reply.contains("lib/core.py: changed f"))
        assertFalse(reply, reply.contains("RecursionError"))
    }

    @Test
    fun `impact on a very popular function stops at the time budget or the caller limit and says so`() {
        assumeTrue("needs git", starts("git", "--version"))
        writePopular()
        commitAll()
        val graph = "m.MODULES['andcode_files_graph']"

        // First, while no file that calls it has been read (and cached) yet.
        write("lib/core.py", "def popular():", "    return 2")
        val timed = tool(IMPACT, "{}", setup = listOf("$graph.IMPACT_BUDGET_S = 0"))
        assertTrue(timed, timed.contains("lib/core.py: changed popular"))
        assertTrue(
            timed,
            timed.contains(
                "Incomplete: the 0 s time budget ran out at depth 1 of 2, with 30 of the 31 file(s) that mention 'popular' not read yet",
            ),
        )
        assertTrue(timed, timed.contains("Files read so far are cached, so calling again gets further."))
        // The note comes before the count, which is only what was found before the time ran out.
        assertTrue(timed, timed.indexOf("Incomplete:") < timed.indexOf("Found so far: "))
        assertTrue(timed, timed.contains("To narrow it, pass depth: 1, symbol (with file) to trace one definition,"))

        val full = tool(IMPACT, """{"symbol": "popular"}""")
        assertTrue(full, full.contains("31 caller(s) in 31 file(s)"))
        assertTrue(full, full.contains("Depth 2, indirect"))
        assertFalse(full, full.contains("Incomplete"))
        assertFalse(full, full.contains("Found so far"))

        val capped = tool(IMPACT, """{"symbol": "popular"}""", setup = listOf("$graph.MAX_CALLERS = 10"))
        assertTrue(capped, capped.contains("Found so far: 30 caller(s) in 30 file(s)"))
        assertTrue(capped, capped.contains("Incomplete: 30 callers to depth 1 of 2 passed the limit of 10,"))
        assertTrue(capped, capped.contains("so deeper callers were not traced"))
        assertTrue(capped, capped.contains("To narrow it, pass depth: 1, file and line to pick one definition,"))
        assertFalse(capped, capped.contains("Depth 2"))

        // Far more callers at one depth than the limit: matching stops inside that depth too.
        val fewer = listOf("$graph.MAX_CALLERS = 2", "$graph.CALLERS_IN_LEVEL_FACTOR = 5")
        val crowded = tool(IMPACT, """{"symbol": "popular"}""", setup = fewer)
        assertTrue(crowded, crowded.contains("Found so far: 10 caller(s) in 10 file(s)"))
        assertTrue(crowded, crowded.contains("Incomplete: more than 10 callers were found at depth 1 of 2,"))
        assertTrue(crowded, crowded.contains("so the rest of that depth and deeper callers were not traced"))
        assertFalse(crowded, crowded.contains("Depth 2"))
    }

    @Test
    fun `a value made where none is given is of the class made, and one of two that are made is of either`() {
        write("two/models.py", "class Session:", "    def draw_it(self): pass", "", "class Fake:", "    def draw_it(self): pass")
        val given = "Session() if session is None else session"
        write("two/app.py", FROM_MODELS, "", "def go(session=None):", "    held = $given", "    held.draw_it()")
        write("two/other.py", FROM_MODELS, "", "def either(new):", "    held = Session() if new else Fake()", "    held.draw_it()")

        val reply = tool(IMPACT, """{"symbol": "Session.draw_it"}""")

        assertTrue(reply, "    5 exact: go — held.draw_it()" in reply)
        assertFalse(reply, "either" in reply)
    }

    @Test
    fun `a module called as one of Python's own is the project's where that has no such name, or it is below no package`() {
        write("backend/profile/__init__.py")
        write("backend/profile/models.py", "def draw_all(x): pass")
        write("backend/views/a.py", "from profile.models import draw_all", "", "def view():", "    return draw_all(1)")
        write("backend/calendar.py", MONTH)
        write("backend/api/routes.py", "import calendar", "", "def route():", "    return calendar.month(1)")
        write("pack/__init__.py")
        write("pack/calendar.py", MONTH)

        assertTrue("    4 exact: view — return draw_all(1)" in tool(IMPACT, """{"symbol": "draw_all"}"""))
        assertTrue("    4 exact: route — " in tool(IMPACT, """{"symbol": "month", "file": "backend/calendar.py"}"""))
        assertTrue("No callers found" in tool(IMPACT, PACKED_MONTH))
    }

    @Test
    fun `a module in a package called as one of Python's own is meant by what Python's has not, or where a program starts beside it`() {
        write("pack/__init__.py")
        write("pack/statistics.py", "def total(x): pass")
        write("pack/calendar.py", MONTH)
        write(
            "pack/api/routes.py",
            "from statistics import total",
            "import calendar",
            "",
            "def route():",
            "    return total(1), calendar.month(1)",
        )

        // Python's own has the word in its text, as a variable of a function.
        assertTrue("    5 exact: route — " in tool(IMPACT, """{"symbol": "total", "file": "pack/statistics.py"}"""))
        assertTrue("No callers found" in tool(IMPACT, PACKED_MONTH))

        write("pack/manage.py", "from api.routes import route", "", "route()")
        assertTrue("    5 exact: route — " in tool(IMPACT, PACKED_MONTH))
    }

    @Test
    fun `when the time runs out at depth 2 the unread files are counted for the names searched there`() {
        writePopular()
        val graph = "m.MODULES['andcode_files_graph']"
        // Every file is read at depth 1; at depth 2 the time runs out before any is.
        val skipAtDepth2 =
            listOf(
                "_models_for = $graph.models_for",
                "_calls = [0]",
                "def _skipping(paths, deadline=None, skipped=None):",
                "    if skipped is None:",
                "        return _models_for(paths, deadline)",
                "    _calls[0] += 1",
                "    if _calls[0] < 2:",
                "        return _models_for(paths, deadline, skipped)",
                "    skipped.extend(paths)",
                "    return {}",
                "$graph.models_for = _skipping",
            )
        val reply = tool(IMPACT, """{"symbol": "popular", "depth": 2}""", setup = skipAtDepth2)
        assertTrue(reply, reply.contains("Incomplete: the 10 s time budget ran out at depth 2 of 2, with "))
        assertTrue(reply, reply.contains(" not read yet"))
        assertFalse(reply, reply.contains("that mention 'popular'"))
        assertTrue(reply, reply.contains("Found so far: 30 caller(s) in 30 file(s)"))
    }

    /** lib.core.popular, called from 30 files, one of whose callers is called in turn. */
    private fun writePopular() {
        write("lib/__init__.py")
        write("lib/core.py", "def popular():", "    return 1")
        write("app/__init__.py")
        for (i in 0 until 30) {
            write("app/use_$i.py", "from lib.core import popular", "", "", "def use_$i():", "    return popular()")
        }
        write("app/top.py", "from app.use_0 import use_0", "", "", "def top():", "    return use_0()")
    }

    companion object {
        private const val IMPACT = "files_impact"
        private const val MONTH = "def month(x): pass"
        private const val PACKED_MONTH = """{"symbol": "month", "file": "pack/calendar.py"}"""
        private const val FROM_MODELS = "from two.models import Fake, Session"
    }
}
