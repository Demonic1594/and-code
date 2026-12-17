package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * files_find_symbol parses only the files with a line that could define the name, and tries the
 * definition patterns only on lines holding one of their words: these check that no definition is
 * lost to either shortcut, in every language read by patterns.
 */
class FilesFindSymbolScriptTest : FilesScriptProject() {
    @Test
    fun `definitions are found in every language read by patterns`() {
        write("defs/a.kt", "package defs", "", "fun <T> List<T>.second(): T = this[1]", "private data class Holder(val x: Int)")
        write(
            "defs/B.java",
            "package defs;",
            "",
            "public class B {",
            "    public static int count(String s) {",
            "        return 1;",
            "    }",
            "}",
        )
        write("defs/c.go", "package defs", "", "type Tree struct {}", "", "func (t *Tree) Walk() {}")
        write("defs/d.rs", "pub struct Store;", "", "impl Clone for Store {", "    fn clone(&self) -> Self { Store }", "}")
        write("defs/e.rb", "module Shop", "  class Cart", "    def self.build", "    end", "  end", "end")
        write("defs/f.php", "<?php", "final class Basket {", "    public static function &items() {}", "}")
        write("defs/g.swift", "actor Counter {", "    func bump() {}", "}")
        write(
            "defs/h.ts",
            "export interface Shape {}",
            "export type Id = string",
            "export const enum Mode { A }",
            "export const handler = async (x: number) => x",
            "function* \$init() {}",
        )
        val names =
            mapOf(
                "second" to "defs/a.kt:3: function second",
                "Holder" to "defs/a.kt:4: class Holder",
                "count" to "defs/B.java:4: method count in B",
                "Walk" to "defs/c.go:5: function Walk",
                "Tree" to "defs/c.go:3: type Tree",
                "clone" to "defs/d.rs:4: method clone in Store",
                "build" to "defs/e.rb:3: method build in Shop.Cart",
                "items" to "defs/f.php:3: method items in Basket",
                "bump" to "defs/g.swift:2: method bump in Counter",
                "Shape" to "defs/h.ts:1: interface Shape",
                "Id" to "defs/h.ts:2: type Id",
                "Mode" to "defs/h.ts:3: enum Mode",
                "handler" to "defs/h.ts:4: function handler",
                "\$init" to "defs/h.ts:5: function \$init",
            )
        for ((name, expected) in names) {
            val reply = tool("files_find_symbol", """{"name": "$name", "path": "defs"}""")
            assertTrue("$name: $reply", reply.startsWith("1 definition(s) of '$name'"))
            assertTrue("$name: $reply", reply.contains(expected))
        }
    }

    @Test
    fun `a word that only starts with a keyword is not read as a definition`() {
        write("ui/view.ts", "export const options = {", "  functionName: 'render',", "  classList: [],", "}")
        assertEquals(
            "No definition of 'Name' found under ${project.canonicalPath}/ui.",
            tool("files_find_symbol", """{"name": "Name", "path": "ui"}"""),
        )
        // The top-level value itself is one, as `export const` makes it.
        val options = tool("files_find_symbol", """{"name": "options", "path": "ui"}""")
        assertTrue(options, options.startsWith("1 definition(s) of 'options'"))
    }
}
