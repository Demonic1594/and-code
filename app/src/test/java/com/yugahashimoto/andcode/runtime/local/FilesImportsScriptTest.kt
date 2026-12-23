package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * Which files of a project import which (`andcode-files-imports.py`), by the rules of each language, with ripgrep and
 * without: what files_project_map puts a large project in order by. Skipped where python3 or ripgrep is missing.
 */
class FilesImportsScriptTest : FilesScriptProject() {
    @Before
    fun `an empty project`() {
        File(project, "src").deleteRecursively()
        assumeTrue("needs ripgrep", starts("rg", "--version"))
    }

    @Test
    fun `a class or a function of Java and Kotlin is found by its package, whatever its file is called`() {
        write(
            "app/x/core/Models.kt",
            CORE,
            "",
            "data class Session(val a: Int)",
            "private fun hidden() = 1",
            "fun <T> List<T>.short(): T = first()",
        )
        write(
            "app/x/ui/Home.kt",
            UI,
            "",
            "import x.core.Session",
            "import x.core.short as s",
            "import x.core.hidden",
            "import x.util.Util.join",
        )
        write("app/x/ui/Text.kt", UI, "", "import androidx.compose.material3.Text", "import x.util.*", "fun text() = 1")
        write("app/x/util/Util.java", "package x.util;", "", "public class Util { static class In {} }")
        write(
            "app/x/util/Use.java",
            "package x.util;",
            "import static x.util.Util.join;",
            "import x.util.Util.In;",
            "import java.util.List;",
        )

        assertEquals(
            """
            app/x/core/Models.kt <- app/x/ui/Home.kt
            app/x/util/Util.java <- app/x/ui/Home.kt app/x/util/Use.java
            """.trimIndent(),
            imported(),
        )
    }

    @Test
    fun `a path in JavaScript and TypeScript starts at the file, or is a name of the project's own`() {
        write("package.json", """{"name": "app", "workspaces": ["packages/*"]}""")
        write("tsconfig.json", """{"compilerOptions": {"paths": {"@/*": ["./src/*"]}}}""")
        write("packages/core/package.json", """{"name": "@acme/core", "main": "src/index.ts"}""")
        write("packages/core/src/index.ts", "export * from './from'", "export { x } from './utils.js'")
        write("packages/core/src/from.ts", "import fs from 'fs'")
        write("packages/core/src/utils.ts", "export const x = 1")
        write("packages/core/src/utils/index.ts", "export const x = 2")
        write("src/a.ts", "import { x } from '@acme/core'", "const B = lazy(() => import('@/b'))")
        write("src/b.tsx", "import {", "  a,", "} from './a'", "const u = require('./c.helpers')", "import { from } from 'rxjs'")
        write("src/c.helpers.js", "module.exports = 1")

        assertEquals(
            """
            packages/core/src/from.ts <- packages/core/src/index.ts
            packages/core/src/index.ts <- src/a.ts
            packages/core/src/utils.ts <- packages/core/src/index.ts
            src/a.ts <- src/b.tsx
            src/b.tsx <- src/a.ts
            src/c.helpers.js <- src/b.tsx
            """.trimIndent(),
            imported(),
        )
    }

    @Test
    fun `a module of Python is below a folder that is no package, and Python's own is no file of the project`() {
        write("src/shop/__init__.py", "from .cart import Cart")
        write("src/shop/cart.py", "import typing", "from . import item", "from .item import (", "    A,", ")")
        write("src/shop/item.py", "from typing import Any", "import json, os.path")
        write("src/shop/typing.py", "")
        write("src/shop/json.py", "")
        write("tools/a.py", "import b", "from shop import cart as c, item", "from shop.missing import x")
        write("tools/b.py", "import shop.item as i")

        assertEquals(
            """
            src/shop/cart.py <- src/shop/__init__.py tools/a.py
            src/shop/item.py <- src/shop/cart.py tools/a.py tools/b.py
            tools/b.py <- tools/a.py
            """.trimIndent(),
            imported(),
        )
    }

    @Test
    fun `a package of Go is one of a module of the project, not one of Go's own of the same name`() {
        write("go.mod", "module shop", "", "go 1.22")
        write(
            "cmd/shop/main.go",
            "package main",
            "",
            "import (",
            "\t\"net/http\"",
            "\tjs \"encoding/json\"",
            "\t\"shop/internal/http\" // ours",
            ")",
        )
        write("internal/http/a.go", PACKAGE_HTTP, "", "import \"shop/internal/json\"")
        write("internal/http/b.go", PACKAGE_HTTP)
        write("internal/http/a_test.go", PACKAGE_HTTP)
        write("internal/json/b.go", "package json", "import \"encoding/json\"")
        write("tool/go.mod", "module example.com/tool/v2")
        write("tool/x/x.go", "package x")
        write("tool/y/y.go", "package y", "import . \"example.com/tool/v2/x\"")

        assertEquals(
            """
            internal/http/a.go <- cmd/shop/main.go
            internal/http/b.go <- cmd/shop/main.go
            internal/json/b.go <- internal/http/a.go
            tool/x/x.go <- tool/y/y.go
            """.trimIndent(),
            imported(),
        )
    }

    @Test
    fun `a module of Rust is found from its crate, from the module around it or in another crate`() {
        write("src/lib.rs", "pub mod a;", "mod net;", "pub(crate) mod util;", "use crate::a::b::Thing;")
        write("src/a.rs", "pub mod b;", "use super::util::go;", "use std::fmt;")
        write("src/a/b.rs", "use crate::{net::Conn, util};")
        write("src/net/mod.rs", "use super::util;", "use serde::Serialize;")
        write("src/util.rs", "")
        write("crates/my-core/src/lib.rs", "pub mod x;")
        write("crates/my-core/src/x.rs", "")
        write("crates/app/src/main.rs", "use my_core::x::Y;", "use my_core::Z;")

        assertEquals(
            """
            crates/my-core/src/lib.rs <- crates/app/src/main.rs
            crates/my-core/src/x.rs <- crates/app/src/main.rs crates/my-core/src/lib.rs
            src/a.rs <- src/lib.rs
            src/a/b.rs <- src/a.rs src/lib.rs
            src/net/mod.rs <- src/a/b.rs src/lib.rs
            src/util.rs <- src/a.rs src/a/b.rs src/lib.rs src/net/mod.rs
            """.trimIndent(),
            imported(),
        )
    }

    @Test
    fun `a path in quotes is one of C, Ruby, PHP and Dart`() {
        write("c/include/lib/api.h", "#include <stdio.h>")
        write("c/src/a.c", "#include \"a.h\"", "#include <lib/api.h>", "#include <string.h>")
        write("c/src/a.h", "#pragma once")
        write("c/src/string.h", "")
        write("c/other/a.h", "")
        write("rb/lib/shop/cart.rb", "require 'json'", "require_relative 'item'")
        write("rb/lib/shop/item.rb", "")
        write("rb/lib/shop.rb", "require 'shop/cart'")
        write("php/src/Model/User.php", PHP)
        write("php/src/Http/Home.php", PHP, "use App\\Model\\User;", "use Psr\\Log\\LoggerInterface;")
        write("php/public/index.php", PHP, "require __DIR__ . '/../src/boot.php';")
        write("php/src/boot.php", PHP)
        write("shop/lib/main.dart", "import 'package:shop/src/cart.dart';", "import 'package:flutter/material.dart';")
        write("shop/lib/src/cart.dart", "export 'item.dart';")
        write("shop/lib/src/item.dart", "")

        assertEquals(
            """
            c/include/lib/api.h <- c/src/a.c
            c/src/a.h <- c/src/a.c
            php/src/Model/User.php <- php/src/Http/Home.php
            php/src/boot.php <- php/public/index.php
            rb/lib/shop/cart.rb <- rb/lib/shop.rb
            rb/lib/shop/item.rb <- rb/lib/shop/cart.rb
            shop/lib/src/cart.dart <- shop/lib/main.dart
            shop/lib/src/item.dart <- shop/lib/src/cart.dart
            """.trimIndent(),
            imported(),
        )
    }

    @Test
    fun `only the files asked for count`() {
        write("packages/a/utils.ts", "export const x = 1")
        write("packages/a/use.ts", "import { x } from './utils'")
        write("packages/b/utils.ts", "export const x = 2")
        write("packages/b/use.ts", "import { x } from './utils'", "import { y } from '../a/utils'")

        assertEquals("packages/a/utils.ts <- packages/a/use.ts", imported("packages/a/"))
    }

    /** Each file below [folder] that another one there imports, with those that do; the same with ripgrep as without. */
    private fun imported(folder: String = ""): String {
        val found =
            python(
                "from pathlib import Path",
                "root = Path.cwd()",
                "listed = m.list_files(root)",
                "names = sorted(str(path.relative_to(root)) for path in listed if path.suffix in m.SOURCE_EXTENSIONS)",
                "names = [name for name in names if name.startswith('$folder')]",
                "for _ in range(2):",
                "    for name, by in sorted(m._imported_by(root, names, listed).items()):",
                "        print(name, '<-', *sorted(by))",
                "    print('---')",
                "    m._rg = lambda: None",
            ).split("---").map { it.trim() }
        assertEquals(found[0], found[1])
        return found[0]
    }

    private companion object {
        const val CORE = "package x.core"
        const val UI = "package x.ui"
        const val PACKAGE_HTTP = "package http"
        const val PHP = "<?php"
    }
}
