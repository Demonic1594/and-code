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
            "app/x/core/Kinds.kt",
            CORE,
            "",
            "enum class Mode { A }",
            "fun interface Listener { fun on() }",
            "fun Text.Companion.big() = 1",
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
        write("app/x/ui/One.kt", UI, "", "import x.core.Mode")
        write("app/x/ui/Two.kt", UI, "", "import x.core.Listener")
        write("app/x/ui/Three.kt", UI, "", "import x.core.big")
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
            app/x/core/Kinds.kt <- app/x/ui/One.kt app/x/ui/Three.kt app/x/ui/Two.kt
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
        write("packages/core/src/utils.ts", SCRIPT)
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
        write(CRATE_TOP, "pub mod a;", "mod net;", "pub(crate) mod util;", "use crate::a::b::Thing;")
        write("src/a.rs", "pub mod b;", "use super::util::go;", "use std::fmt;")
        write("src/a/b.rs", "use crate::{net::Conn, util};")
        write("src/net/mod.rs", "use super::util;", "use serde::Serialize;")
        write("src/util.rs", "")
        write("crates/my-core/Cargo.toml", CRATE, "authors = [\"me\"]", "name = \"my-core\"")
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
    fun `a list of names in Rust goes on over lines, and what a module has itself is of its file`() {
        write("Cargo.toml", CRATE, "name = \"shop\"")
        write(CRATE_TOP, "pub mod cart;", "mod item;", "pub struct Root;")
        write("src/main.rs", "use shop::cart::Cart;")
        write(
            "src/cart.rs",
            "use crate::{",
            "    // what it holds",
            "    item::{",
            "        Item, Kind,",
            "    },",
            "    Root,",
            "};",
            "mod tests {",
            "    use super::*;",
            "}",
        )
        write("src/item.rs", "use super::Root; // and no cart::Cart")
        write("tests/all.rs", "use shop::{cart::Cart, item::Item as It};")

        assertEquals(
            """
            src/cart.rs <- src/lib.rs src/main.rs tests/all.rs
            src/item.rs <- src/cart.rs src/lib.rs tests/all.rs
            src/lib.rs <- src/cart.rs src/item.rs
            """.trimIndent(),
            imported(),
        )
    }

    @Test
    fun `a namespace of PHP is in the folder that composer json gives it`() {
        write(
            "composer.json",
            """{"autoload": {"psr-4": {"Acme\\Http\\": "src/", "Acme\\Data\\": ["db/one", "db/two/"], "Acme\\": "main"}},""",
            """"autoload-dev": []}""",
        )
        write("src/Utils.php", PHP)
        write("src/Log/File.php", PHP, "use Acme\\Http\\Utils;", "use Acme\\Data\\Row;", "use Other\\Utils;")
        write("db/two/Row.php", PHP, "use Acme\\Http\\{Utils, Log\\File as F};", "use Acme\\Data\\Gone;", "use Acme\\Http\\Kernel;")
        write("main/Http/Kernel.php", PHP)
        write("lib/Data/Gone.php", PHP)
        write("other/composer.json", "[]")

        assertEquals(
            """
            db/two/Row.php <- src/Log/File.php
            main/Http/Kernel.php <- db/two/Row.php
            src/Log/File.php <- db/two/Row.php
            src/Utils.php <- db/two/Row.php src/Log/File.php
            """.trimIndent(),
            imported(),
        )
    }

    @Test
    fun `a line that only looks like an import, or a comment in a list of names, takes nothing else away`() {
        write("shop/__init__.py", "")
        write("shop/a.py", "")
        write("shop/b.py", "")
        write(
            "shop/gen.py",
            "GO = \"\"\"",
            "import (",
            "\t\"fmt\"",
            ")",
            "\"\"\"",
            "# from x import(A,",
            "from . import (  # noqa",
            "    a,  # first (see b)",
            "    b,",
            ")",
        )
        write(
            CRATE_TOP,
            "mod x;",
            "mod y;",
            "use crate::{ // ours",
            "    x::A, // first; then",
            "    y::B,",
            "};",
        )
        write("src/x.rs", "")
        write("src/y.rs", "use crate::x::A;")
        write("app/Types.scala", CORE, "case class User(a: Int)", "class Cart")
        write("app/Use.scala", UI, "import x.core.{Cart => C, User}")

        assertEquals(
            """
            app/Types.scala <- app/Use.scala
            shop/a.py <- shop/gen.py
            shop/b.py <- shop/gen.py
            src/x.rs <- src/lib.rs src/y.rs
            src/y.rs <- src/lib.rs
            """.trimIndent(),
            imported(),
        )
    }

    @Test
    fun `what comes with Ruby or in a package of Dart is no file of the project that is called the same`() {
        write("lib/shop.rb", RUBYS_JSON, "require 'logger'", "require 'shop/json'")
        write("lib/shop/json.rb", RUBYS_JSON)
        write("lib/shop/logger.rb", "require 'set'", "require './run'")
        write("lib/shop/vendor/set/lib/set.rb", "")
        write("run.rb", "require 'core'")
        write("core/core.gemspec", "")
        write("core/lib/core.rb", "")
        write("test/helper.rb", "require 'shop'")
        write("test/test_shop.rb", "require 'helper'")
        write("app/pubspec.yaml", "name: app")
        write(
            "app/lib/main.dart",
            "import 'package:flutter/material.dart';",
            "import 'package:http/http.dart';",
            "import 'package:app/http.dart';",
        )
        write("app/lib/material.dart", "import 'http.dart';")
        write("app/lib/http.dart", "")

        assertEquals(
            """
            app/lib/http.dart <- app/lib/main.dart app/lib/material.dart
            core/lib/core.rb <- run.rb
            lib/shop.rb <- test/helper.rb
            lib/shop/json.rb <- lib/shop.rb
            run.rb <- lib/shop/logger.rb
            test/helper.rb <- test/test_shop.rb
            """.trimIndent(),
            imported(),
        )
    }

    @Test
    fun `a folder of a project imports by the names that hold at the top of that`() {
        write("tsconfig.json", """{"compilerOptions": {"paths": {"@/*": ["./app/src/*"]}}}""")
        write("app/src/lib/utils.ts", SCRIPT)
        write("app/src/lib/index.ts", "export const y = 1")
        write("app/src/c/a.ts", "import { x } from '@/lib/utils'")
        write("app/src/c/b.ts", "import { x } from '../lib/utils'", "import { y } from '../../lib'")
        write("app/__init__.py", "")
        write("app/src/__init__.py", "")
        write("app/src/models.py", "")
        write("app/src/views.py", "from app.src.models import A")
        write("app/src/urls.py", "from . import (", "    models,  # and more", "    views as v,", ")")
        write("Cargo.toml", CRATE, "name = \"shop\"")
        write("app/src/net.rs", "use shop::app::A;")
        write("go.mod", "module shop")
        write("app/src/cmd/a.go", "package cmd", "import \"shop/app/src/cmd/x\"")
        write("app/src/cmd/x/x.go", "package x")

        assertEquals(
            """
            cmd/x/x.go <- cmd/a.go
            lib/utils.ts <- c/a.ts c/b.ts
            models.py <- urls.py views.py
            views.py <- urls.py
            """.trimIndent(),
            imported(below = "app/src"),
        )
    }

    @Test
    fun `a path in quotes is one of C, Ruby, PHP and Dart`() {
        write("c/include/lib/api.h", "#include <stdio.h>")
        write("c/src/a.c", "#include \"a.h\"", "#include <lib/api.h>", "#include <string.h>")
        write("c/src/a.h", "#pragma once")
        write("c/src/string.h", "")
        write("c/other/a.h", "")
        write("rb/lib/shop/cart.rb", RUBYS_JSON, "require_relative 'item'")
        write("rb/lib/shop/item.rb", "")
        write("rb/lib/shop.rb", "require 'shop/cart'")
        write("php/src/Model/User.php", PHP)
        write("php/src/Http/Home.php", PHP, "use App\\Model\\{Cart, User as U};", "use Psr\\Log\\LoggerInterface;")
        write("php/public/index.php", PHP, "require __DIR__ . '/../src/boot.php';")
        write("php/src/boot.php", PHP)
        write("shop/pubspec.yaml", "name: shop")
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
        write("packages/a/utils.ts", SCRIPT)
        write("packages/a/use.ts", "import { x } from './utils'")
        write("packages/b/utils.ts", "export const x = 2")
        write("packages/b/use.ts", "import { x } from './utils'", "import { y } from '../a/utils'")

        assertEquals("packages/a/utils.ts <- packages/a/use.ts", imported("packages/a/"))
    }

    /** Each file of those in [folder], or of the map of the folder [below], that another one of them imports, with those that
     * do; the same with ripgrep as without. */
    private fun imported(
        folder: String = "",
        below: String = ".",
    ): String {
        val found =
            python(
                "from pathlib import Path",
                "root = Path('$below').resolve()",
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
        const val SCRIPT = "export const x = 1"
        const val CRATE = "[package]"
        const val CRATE_TOP = "src/lib.rs"
        const val RUBYS_JSON = "require 'json'"
    }
}
