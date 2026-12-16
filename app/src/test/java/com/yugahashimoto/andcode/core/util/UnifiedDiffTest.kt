package com.yugahashimoto.andcode.core.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UnifiedDiffTest {
    @Test
    fun `a changed line shows with three lines of context`() {
        val before = (1..10).joinToString("\n", postfix = "\n") { "line $it" }
        val after = before.replace("line 5\n", "line five\n")

        assertEquals(
            """
            --- a/f.txt
            +++ b/f.txt
            @@ -2,7 +2,7 @@
             line 2
             line 3
             line 4
            -line 5
            +line five
             line 6
             line 7
             line 8

            """.trimIndent(),
            UnifiedDiff.of("f.txt", before, after),
        )
    }

    @Test
    fun `a new file is all additions from dev null`() {
        assertEquals(
            "--- /dev/null\n+++ b/n.txt\n@@ -0,0 +1,2 @@\n+a\n+b\n",
            UnifiedDiff.of("n.txt", null, "a\nb\n"),
        )
    }

    @Test
    fun `distant changes get separate hunks and an unchanged file gets none`() {
        val before = (1..20).joinToString("\n") { "l$it" }
        val after = before.replace("l2\n", "L2\n").replace("l19\n", "")
        val diff = UnifiedDiff.of("f", before, after)!!
        assertEquals(2, diff.lines().count { it.startsWith("@@") })
        assertEquals(
            listOf("-l2", "+L2", "-l19"),
            diff.lines().filter {
                (it.startsWith("-") || it.startsWith("+")) && !it.startsWith("---") && !it.startsWith("+++")
            },
        )
        assertNull(UnifiedDiff.of("f", before, before))
    }

    @Test
    fun `deleting everything and inserting at the start are numbered as diff -u numbers them`() {
        assertEquals(
            "--- a/f\n+++ b/f\n@@ -1,2 +0,0 @@\n-a\n-b\n",
            UnifiedDiff.of("f", "a\nb\n", ""),
        )
        assertEquals(
            "--- a/f\n+++ b/f\n@@ -1,1 +1,2 @@\n+new\n a\n",
            UnifiedDiff.of("f", "a\n", "new\na\n"),
        )
    }
}
