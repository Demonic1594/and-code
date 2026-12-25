package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the modules of Node, and objects that hold functions, hand on to other files, see [FilesSyntaxTypeScriptTest]. */
class FilesSyntaxNodeScriptTest : FilesSyntaxScriptProject() {
    @Test
    fun `what a module of Node hands on in an object is followed to the function`() {
        val uses = "const store = require('./lib/save');\nfunction go() { store.save(1); }"
        val shapes =
            listOf("module.exports = { save };", "module.exports = { save: save };", "module.exports = save; module.exports.save = save;")
        for (handed in shapes) {
            write(SAVE, "function save(x) { return x; }", handed)
            write("src/lib/other.js", "function save(x) { return x; }", handed)
            write(LEGACY, uses, "function another() { const store = require('./lib/other'); store.save(3); }")
            assertEquals(handed, listOf("2: calls save in go"), uses("save", SAVE, 1)[LEGACY])
            val callers = tool("files_impact", """{"symbol": "save", "file": "$SAVE", "line": 1}""")
            assertTrue(callers, "go" in callers && "another" !in callers)
            assertTrue("$SAVE:1" in tool("files_callees", """{"symbol": "go", "file": "$LEGACY"}"""))
            write(LEGACY, uses)
            rename("save", SAVE, 1, "keep")
            assertEquals(handed, uses.replace(".save(", ".keep("), read(LEGACY).trim())
        }
    }

    @Test
    fun `a use is found in each way in which a module of Node says what it exports`() {
        val sure =
            listOf(
                "exports.save = exports.store = save;",
                "exports.store = exports.save = save;",
                "function lib() {} lib.save = save; module.exports = lib;",
                "class Lib { constructor() { this.save = save; } } module.exports = new Lib();",
                "module.exports = { load() {} }; module.exports.save = save;",
            )
        val likely =
            listOf(
                "if (process) { exports.save = save; }",
                "exports.load = 1; Object.assign(exports, { save });",
                "exports.load = 1; exports['save'] = save;",
                "exports.load = 1; const all = exports; all.save = save;",
            )
        write(LEGACY, "const store = require('./lib/save');", "function go() { return store.save(1); }")
        for (handed in sure + likely) {
            write(SAVE, "function save(x) { return x; }", handed)
            val expected = if (handed in sure) "2: calls save in go" else "2: likely calls save in go"
            assertEquals(handed, listOf(expected), uses("save", SAVE, 1)[LEGACY])
            assertTrue(handed, "$SAVE:1" in tool("files_callees", """{"symbol": "go", "file": "$LEGACY"}"""))
        }
    }

    @Test
    fun `a rename asks where a function has a module of its own by the name`() {
        for (handed in listOf(
            "exports.store = exports.save = save;",
            "if (process) { exports.save = save; }",
            "module.exports = exports = { save };",
        )) {
            write(SAVE, "function save(x) { return x; }", handed)
            write("src/lib/other.js", "function save(x) { return x; }", handed)
            val uses =
                listOf(
                    "function a() { const it = require('./lib/save'); it.save(1); }",
                    "function b() { const it = require('./lib/other'); it.save(2); }",
                )
            write(LEGACY, *uses.toTypedArray())
            val reply = tool("files_rename_symbol", """{"symbol": "save", "file": "$SAVE", "line": 1, "new_name": "keep"}""")
            assertTrue(reply, "  $LEGACY:1: " in reply)
        }
    }

    @Test
    fun `a rename follows an export that is no function itself`() {
        val shapes =
            listOf(
                "exports.save = (x) => save(x);",
                "exports.save = wrapped(save);",
                "const held = { save }; exports.save = held.save;",
                "exports.save = exports.save || save;",
                "module.exports = { save: wrapped(save) };",
            )
        for (handed in shapes) {
            write(SAVE, "function save(x) { return x; }", "const wrapped = (call) => (x) => call(x);", handed)
            write(LEGACY, "const { save } = require('./lib/save');", "function go() { return save(1); }")
            rename("save", SAVE, 1, "keep")
            assertEquals(handed, "const { keep } = require('./lib/save');\nfunction go() { return keep(1); }", read(LEGACY).trim())
        }
    }

    @Test
    fun `a rename of a function leaves the method of a class without a name`() {
        val shapes =
            listOf(
                "module.exports = class { save(x) { return save(x); } };",
                "function Box() {} Box.prototype = { save: function (x) { return save(x); } }; module.exports = Box;",
                "module.exports = (Base) => class extends Base { save(x) { return save(x); } };",
            )
        for (handed in shapes) {
            write(SAVE, "function save(x) { return x; }", handed)
            rename("save", SAVE, 1, "keep")
            assertEquals(handed.replace("return save(x)", "return keep(x)"), read(SAVE).trim().lines().last())
        }
    }

    @Test
    fun `a function is followed through what takes it out of its module or hands it on`() {
        write(SAVE, "function save(x) { return x; }", "module.exports = { save };")
        write(LEGACY, "const save = require('./lib/save').save;", "function go() { return save(1); }")
        assertEquals(listOf("1: uses save", "2: calls save in go"), uses("save", SAVE, 1)[LEGACY])
        for (handed in listOf("exports.save = require('./save').save;", "module.exports = require('./save');")) {
            write("src/lib/again.js", handed)
            write(LEGACY, "const again = require('./lib/again');", "function go() { return again.save(1); }")
            assertEquals(handed, listOf("2: calls save in go"), uses("save", SAVE, 1)[LEGACY])
        }
    }

    @Test
    fun `an entry that wraps or calls a function leads to it`() {
        val wraps = listOf("module.exports = { save: wrapped(save) };", "module.exports = { save: save.bind(null) };")
        val calls = listOf("module.exports = { save: (x) => save(x) };", "module.exports = { save(x) { return save(x); } };")
        write(LEGACY, "const store = require('./lib/save');", "function go() { return store.save(1); }")
        for (handed in wraps + calls) {
            write(SAVE, "function save(x) { return x; }", "const wrapped = (call) => (x) => call(x);", handed)
            val callers = tool("files_impact", """{"symbol": "save", "file": "$SAVE", "line": 1}""")
            assertTrue("$handed $callers", ": go" in callers)
            if (handed in wraps) assertEquals(handed, listOf("2: likely calls save in go"), uses("save", SAVE, 1)[LEGACY])
        }
    }

    @Test
    fun `a rename leaves the entry of an object that no module exports as itself`() {
        for (put in listOf("app.handlers = {", "let made; made = {", "globalThis.app = {", "exports.api = {")) {
            write(SAVE, "function save(x) { return x; }", "const app = {};", put, "  save: (x) => save(x),", "};")
            rename("save", SAVE, 1, "keep")
            assertTrue(read(SAVE), "  save: (x) => keep(x)," in read(SAVE))
        }
    }

    @Test
    fun `a file that takes long to read by tree is read by its lines`() {
        write(SAVE, "function save(x) { return x; }", "module.exports = { save };")
        val deep = "{ a: ".repeat(DEEP) + "1" + " }".repeat(DEEP)
        write(LEGACY, "const store = require('./lib/save');", "const deep = $deep;", "store.save(1);")
        assertTrue("3: calls save" in uses("save", SAVE, 1)[LEGACY].orEmpty())
    }

    @Test
    fun `a rename leaves the entry of what a module exports as its default`() {
        write(SAVE, "function save(x) { return x; }", "exports.default = { save };")
        write(LEGACY, "const { default: it } = require('./lib/save');", "it.save(1);")
        rename("save", SAVE, 1, "keep")
        assertTrue(read(SAVE), "{ save: keep }" in read(SAVE))
        assertTrue(read(LEGACY), "it.save(1);" in read(LEGACY))
    }

    @Test
    fun `a rename leaves the entry of an object that keeps its name`() {
        write(STORE, "export function save(x: number) { return x; }", "export const api = { save };")
        write(APP, "import { api } from './lib/store';", "api.save(1);")
        assertEquals(listOf("2: calls save"), uses("save", STORE, 1)[APP])
        rename("save", STORE, 1, "keep")
        assertTrue(read(STORE), "api = { save: keep };" in read(STORE))
        assertTrue(read(APP), "api.save(1);" in read(APP))
    }

    private companion object {
        const val SAVE = "src/lib/save.js"
        const val DEEP = 3000
        const val STORE = "src/lib/store.ts"
        const val APP = "src/app.tsx"
        const val LEGACY = "src/legacy.js"
    }
}
