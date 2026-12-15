package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.runtime.local.RunMcpScriptDriver.SHELL_SETUP
import com.yugahashimoto.andcode.runtime.local.RunMcpScriptDriver.pythonStarts
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** What run_shell says about a command: where it ran, and which of its lines report an error. */
class RunMcpShellNotesScriptTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Before
    fun needsPython() {
        assumeTrue("python3 is not installed", pythonStarts())
    }

    private fun run(
        setup: String,
        code: String,
    ): String = RunMcpScriptDriver.run(temp, setup, code)

    @Test
    fun `a command run with cwd says where it ran as well as where the shell stays`() {
        val result =
            run(
                SHELL_SETUP,
                """
                import os
                home = tempfile.mkdtemp()
                other = tempfile.mkdtemp()
                m.tool_shell({'command': 'cd ' + home})
                head = json.loads(m.tool_shell({'command': 'pwd', 'cwd': other}).split('\n')[0])
                print(head['ranIn'] == os.path.realpath(other), head['cwd'] == home, 'the shell is now in' in head['note'])
                plain = json.loads(m.tool_shell({'command': 'pwd'}).split('\n')[0])
                print('ranIn' in plain, 'note' in plain)
                missing = json.loads(m.tool_shell({'command': 'pwd', 'cwd': other + '/missing'}).split('\n')[0])
                print(missing['exitCode'], 'ranIn' in missing, missing['cwd'] == home)
                moved = json.loads(m.tool_shell({'command': 'cd /', 'cwd': other}).split('\n')[0])
                print(moved['ranIn'] == os.path.realpath(other), moved['cwd'], 'the shell is now in /.' in moved['note'])
                """,
            )
        assertEquals("True True True\nFalse False\n1 False True\nTrue / True", result)
    }

    @Test
    fun `error words inside a path, a file name or a flag do not make an error line`() {
        val result =
            run(
                SHELL_SETUP,
                """
                lines = [
                    'src/vs/base/common/errors.ts', 'errors.ts: 3 matches', 'wrote error.log', 'npm test -- --fail-fast',
                    'error TS2304: Cannot find name', 'make: *** [all] Error 2', 'Build failed.', 'FAIL src/a.test.ts',
                    'Compiling...failed',
                ]
                print([bool(m.ERROR_LINE.search(line)) for line in lines])
                """,
            )
        assertEquals("[False, False, False, False, True, True, True, True, True]", result)
    }
}
