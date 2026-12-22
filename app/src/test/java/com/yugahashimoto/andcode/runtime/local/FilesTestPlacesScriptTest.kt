package com.yugahashimoto.andcode.runtime.local

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * Where `files_run_tests` (`andcode-files-tests.py`) runs a folder's tests, and what working that out costs:
 * a Gradle module asked about by its path ran `gradle` in the module, without the build's wrapper or settings,
 * and each changed file's old version took a git process of its own.
 */
class FilesTestPlacesScriptTest : FilesScriptProject() {
    @Before
    fun writeProjects() {
        write("settings.gradle.kts", "include(\":app\", \":lib:core\")")
        write(WRAPPER, SHELL)
        File(project, WRAPPER).setExecutable(true)
        write("app/build.gradle.kts", JVM)
        write("app/src/main/kotlin/demo/Sums.kt", "class Sums")
        write("app/src/test/kotlin/demo/SumsTest.kt", "class SumsTest")
        write("lib/core/build.gradle.kts", JVM)
        write("lib/core/src/test/kotlin/demo/CoreTest.kt", "class CoreTest")
        write("docs/guide.md", "guide")
        write("web/packages/a/package.json", "{\"devDependencies\": {\"jest\": \"1\"}}")
        write("web/node_modules/.bin/jest", SHELL)
        write("tools/part/check.py", "x = 1")
    }

    @Test
    fun `a module's tests run in its Gradle build, whichever folder of it is asked about`() {
        inGit()

        assertEquals(gradle(":app:test"), run("app"))
        assertEquals(gradle(":lib:core:test"), run("lib"))
        assertEquals(gradle(":app:test --tests SumsTest"), run("app/src/test", "files", "app/src/test/kotlin/demo/SumsTest.kt"))
        assertEquals(
            "ERROR found no Gradle, Python, Node, Go or Cargo project at docs (it is part of the one at .); pass path",
            run("docs"),
        )
    }

    @Test
    fun `a build inside another project is run for itself, through the wrapper above when it has none`() {
        write("build-logic/settings.gradle.kts", "")
        write("build-logic/build.gradle.kts", JVM)
        write("build-logic/src/test/kotlin/demo/LogicTest.kt", "class LogicTest")
        write("web/packages/b/android/settings.gradle.kts", "")
        write("web/packages/b/android/build.gradle.kts", JVM)
        write("web/packages/b/android/src/test/kotlin/demo/ShellTest.kt", "class ShellTest")
        inGit()

        val commands =
            python(
                "tests = m.MODULES['andcode_files_tests']",
                "from pathlib import Path",
                "folder = Path.cwd() / 'build-logic'",
                "for own in (None, '/opt/gradle'):",
                "    m._which = lambda *names, own=own: own",
                "    print(tests._gradle_cmd(folder, Path.cwd()))",
            )

        // The machine's own gradle comes before a wrapper that is another build's.
        assertEquals("['${project.canonicalPath}/gradlew']\n['/opt/gradle']", commands)
        assertTrue(run("build-logic").startsWith("(cd build-logic && "))
        // The Android app of a web project is not the tests of the folder it is in.
        assertTrue(run("web/packages/b").startsWith("ERROR found no Gradle"))
    }

    @Test
    fun `two modules of one build are not run at the same time`() {
        write(WRAPPER, SHELL, "sleep 20")
        File(project, WRAPPER).setExecutable(true)

        val replies =
            python(
                "import json",
                "def call(path):",
                "    params = {'name': 'files_run_tests', 'arguments': {'path': path, 'scope': 'all', 'wait': 0}}",
                "    reply = m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': params})['result']",
                "    return reply['content'][0]['text'].splitlines()[0]",
                "print(call('app').split(' ')[0], '|', call('lib'))",
                environment = GIT,
            )

        assertTrue(replies, replies.substringAfter("| ").startsWith("tests are already running here (job "))
    }

    @Test
    fun `a package's runner is looked for up to the top of the repository`() {
        inGit()

        val command = run("web/packages/a")

        assertTrue(command, command.startsWith("(cd web/packages/a && ${project.canonicalPath}/web/node_modules/.bin/jest --ci"))
    }

    @Test
    fun `outside git the current folder is the top`() {
        assertEquals(gradle(":app:test"), run("app"))
    }

    @Test
    fun `Python tests with nothing that marks a project run from the folder asked about`() {
        val home =
            python(
                "tests = m.MODULES['andcode_files_tests']",
                "root = m._resolve('tools/part')",
                "print(tests._home_of('python', root / 'check.py', root, m._resolve('.')) == root)",
            )

        assertEquals("True", home)
    }

    @Test
    fun `the old versions of all changed files are read through one git process`() {
        val names = listOf("One", "Two", "Três", "Fo ur", "Gone", "Moved")
        for (name in names) write("app/src/main/kotlin/demo/$name.kt", "fun of${name.filter(Char::isLetter)}() = 1")
        for (name in names) {
            write("app/src/test/kotlin/demo/Uses${name.filter(Char::isLetter)}Test.kt", "fun t() = of${name.filter(Char::isLetter)}()")
        }
        inGit()
        for (name in names.take(4)) write("app/src/main/kotlin/demo/$name.kt", "fun of${name.filter(Char::isLetter)}() = 2")
        File(project, "app/src/main/kotlin/demo/Gone.kt").delete()
        File(project, "app/src/main/kotlin/demo/Moved.kt").delete()
        write("app/src/main/kotlin/demo/New.kt", "// moved", "", "fun ofMoved() = 2")

        val seen =
            python(
                "import subprocess",
                "started = []",
                "begin = subprocess.Popen.__init__",
                "def counted(self, command, *args, **more):",
                "    started.append(command)",
                "    begin(self, command, *args, **more)",
                "subprocess.Popen.__init__ = counted",
                "params = {'name': 'files_run_tests', 'arguments': {'dry_run': True}}",
                "reply = m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': params})['result']['content'][0]['text']",
                "import re",
                "print(*sorted(re.findall(r'--tests (\\w+)', reply)))",
                "print(sum('cat-file' in command for command in started), sum('show' in command for command in started))",
                environment = GIT,
            )

        assertEquals("UsesFourTest UsesGoneTest UsesMovedTest UsesOneTest UsesTrêsTest UsesTwoTest\n1 0", seen)
    }

    @Test
    fun `a change is read by its files' names, whatever is in its lines and git's settings`() {
        write("app/src/main/kotlin/demo/Notes.kt", "/*", "-- taken out", "*/", "fun first() = 1", "fun last() = 1")
        write("app/src/test/kotlin/demo/UsesLastTest.kt", "fun t() = last()")
        inGit()
        // The diff has "--- taken out" for the line that goes, as it has "--- a/app/…" for the file.
        write("app/src/main/kotlin/demo/Notes.kt", "/*", "*/", "fun first() = 1", "fun last() = 2")
        write("app/src/main/kotlin/demo/a \"b\".kt", "fun quoted() = 1")
        git("['config', 'diff.noprefix', 'true'], ['config', 'diff.relative', 'true']")

        val files =
            python(
                "from pathlib import Path",
                "top = Path.cwd()",
                "changed = m.MODULES['andcode_files_graph']._diff_files(top, 'HEAD')",
                "print(*(Path(f['new']).name + ' ' + str(f['new_ranges'][-1]) for f in changed), sep='\\n')",
                environment = GIT,
            )

        assertEquals("Notes.kt (4, 4)\na \"b\".kt (1, 1000000000)", files)
        assertTrue(run(".", "changed").contains("--tests UsesLastTest"))
        assertTrue(run("app", "changed").contains("--tests UsesLastTest"))
    }

    /** The command line that `files_run_tests` would start for [path], or its error. */
    private fun run(
        path: String,
        scope: String = "all",
        vararg files: String,
    ): String {
        val arguments = JSONObject().put("path", path).put("scope", scope).put("dry_run", true)
        if (files.isNotEmpty()) arguments.put("files", files.map { File(project, it).path })
        val reply = callTool("files_run_tests", arguments.toString(), GIT)
        return reply.lines().firstOrNull { it.startsWith("  $ ") }?.removePrefix("  $ ") ?: reply
    }

    private fun gradle(tasks: String) = "(cd . && ${project.canonicalPath}/gradlew $tasks --continue --console=plain)"

    private fun inGit() {
        assumeTrue("needs git", starts("git", "--version"))
        git("['init', '-q'], ['add', '-A'], ['commit', '-qm', 'all']")
    }

    /** Runs git in the project with each of [commands], Python lists of arguments. */
    private fun git(commands: String) {
        python(
            "import subprocess",
            "for args in [$commands]:",
            "    subprocess.run(['git', '-c', 'user.name=t', '-c', 'user.email=t@localhost', *args], check=True)",
            environment = GIT,
        )
    }

    private companion object {
        const val WRAPPER = "gradlew"
        const val SHELL = "#!/bin/sh"
        const val JVM = "plugins { kotlin(\"jvm\") }"
        val GIT = mapOf("GIT_CONFIG_GLOBAL" to "/dev/null", "GIT_CONFIG_SYSTEM" to "/dev/null")
    }
}
