package com.yugahashimoto.andcode.runtime.local

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Collections
import java.util.concurrent.TimeUnit

/**
 * The guest's `and-code-deps` MCP server (`andcode-deps-mcp.py`) on npm aliases, `npm:pkg@range`. The version in use
 * is the root project's own lockfile entry, read as the package it really is, and the latest it is held against is
 * that package's: a pnpm workspace shaped like VS Code's, where `typescript` is really `@typescript/typescript6` and
 * another `typescript@4.9.5` sits in the lockfile as a transitive package, answers for the first. Each project is a
 * folder of its own, passed as `path`. Skipped where python3 is missing.
 */
class DepsMcpAliasScriptTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var project: File
    private lateinit var cache: File
    private lateinit var server: MockWebServer
    private val routes = mutableMapOf<String, Pair<Int, String>>()
    private val requests: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val posted: MutableList<JSONObject> = Collections.synchronizedList(mutableListOf())

    @Before
    fun setUp() {
        assumeTrue("needs python3", starts("python3", "-c", "import tomllib"))
        project = folder.newFolder("project")
        cache = folder.newFolder("cache")
        startServer()
    }

    private fun startServer() {
        server = MockWebServer()
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    requests += "${request.method} $path"
                    val (status, body) =
                        if (request.method == "POST") {
                            val json = JSONObject(request.body.readUtf8())
                            posted += json
                            osv(path, json)
                        } else {
                            routes[path] ?: (404 to """{"error":"not found"}""")
                        }
                    return MockResponse().setResponseCode(status).setBody(body)
                }
            }
        server.start()
    }

    @After
    fun tearDown() {
        if (::server.isInitialized) server.shutdown()
    }

    @Test
    fun `an npm alias is read from the pnpm root importer and held against its own package's latest`() {
        writePnpmProject()
        routeRegistries()

        val text = lookup("""{"name": "typescript", "path": "pnpm"}""")

        assertTrue(text, text.startsWith(aliasInUse("typescript", "6.0.2", TARGET, SPEC, "pnpm-lock.yaml")))
        assertTrue(text, text.contains(LATEST_OF_TARGET))
        // osv.dev is asked about the package behind the alias, never about the alias name.
        assertTrue(text, text.contains("Vulnerabilities in @typescript/typescript6 6.0.2 (osv.dev): 1"))
        assertTrue(text, text.contains("- GHSA-alias-ts6 HIGH: Made up for the test. Fixed in 6.0.3."))
        assertEquals(TARGET, posted.single().getJSONObject("package").getString("name"))
        // The alias name's own package has 6.0.2 as its latest here: held against it, 6.0.2 would be "up to date".
        assertEquals(
            listOf("GET /registry.npmjs.org/-/package/@typescript%2Ftypescript6/dist-tags"),
            requests.filter { it.endsWith("/dist-tags") },
        )
    }

    @Test
    fun `a plain dependency of the root importer is still reported from the lockfile`() {
        writePnpmProject()
        routeRegistries()

        val text = lookup("""{"name": "@babel/core", "path": "pnpm"}""")

        assertTrue(text, text.startsWith("@babel/core (npm)\nIn use: 7.24.4 from pnpm-lock.yaml\n"))
        assertTrue(text, text.contains("Vulnerabilities in 7.24.4 (osv.dev): none known"))
    }

    @Test
    fun `asked for the package an alias stands for, the version in use is the one installed under that alias`() {
        writePnpmProject()
        routeRegistries()

        val text = lookup("""{"name": "@typescript/typescript6", "path": "pnpm", "include": ["versions"]}""")

        assertTrue(
            text,
            text.startsWith("@typescript/typescript6 (npm)\nIn use: 6.0.2 as the alias `typescript` (`$SPEC`) from pnpm-lock.yaml\n"),
        )
        assertFalse(text, text.contains("not a direct dependency"))
    }

    @Test
    fun `a package that is only transitive, or another workspace's, is not reported as in use`() {
        writePnpmProject()
        routeRegistries()

        val transitive = lookup("""{"name": "some-build-tool", "path": "pnpm"}""")
        assertTrue(transitive, transitive.contains(notDeclared("some-build-tool", "1.0.0", "pnpm-lock.yaml") + "\n"))
        assertTrue(transitive, transitive.contains("Vulnerabilities in 1.1.0 (osv.dev): none known"))
        val workspace = lookup("""{"name": "marked", "path": "pnpm", "include": ["versions"]}""")
        assertTrue(workspace, workspace.contains(notDeclared("marked", "15.0.0", "pnpm-lock.yaml")))
    }

    @Test
    fun `a package-lock json alias is resolved to the package it stands for`() {
        write(
            "npm/package.json",
            """{"name": "npm-demo", "dependencies": {"ts-alias": "$SPEC", "parent": "1.0.0"}}""",
        )
        write(
            "npm/package-lock.json",
            """{"lockfileVersion": 3, "packages": {
                "": {"dependencies": {"ts-alias": "$SPEC", "parent": "1.0.0"}},
                "node_modules/parent": {"version": "1.0.0", "dependencies": {"hoisted": "^2.0.0"}},
                "node_modules/hoisted": {"version": "2.0.0"},
                "node_modules/ts-alias": {"name": "@typescript/typescript6", "version": "6.0.2",
                    "resolved": "https://registry.npmjs.org/@typescript/typescript6/-/typescript6-6.0.2.tgz"}}}""",
        )
        routeRegistries()
        route("/registry.npmjs.org/-/package/hoisted/dist-tags", """{"latest": "2.1.0"}""")

        val alias = lookup("""{"name": "ts-alias", "path": "npm"}""")
        assertTrue(alias, alias.startsWith(aliasInUse("ts-alias", "6.0.2", TARGET, SPEC, "package-lock.json")))
        assertTrue(alias, alias.contains(LATEST_OF_TARGET))
        val hoisted = lookup("""{"name": "hoisted", "path": "npm", "include": ["versions"]}""")
        assertTrue(hoisted, hoisted.contains(notDeclared("hoisted", "2.0.0", "package-lock.json") + "\n"))

        // The legacy section of a lockfile writes an alias as its npm: spec in "version".
        write(
            "legacy/package.json",
            """{"name": "legacy", "dependencies": {"legacy-alias": "npm:@typescript/typescript6@^6.0.0"}}""",
        )
        write(
            "legacy/package-lock.json",
            """{"lockfileVersion": 1, "dependencies": {"legacy-alias": {"version": "npm:@typescript/typescript6@6.0.2",
                "resolved": "https://registry.npmjs.org/@typescript/typescript6/-/typescript6-6.0.2.tgz"}}}""",
        )
        val legacy = lookup("""{"name": "legacy-alias", "path": "legacy", "include": ["versions"]}""")
        assertTrue(
            legacy,
            legacy.startsWith(aliasInUse("legacy-alias", "6.0.2", TARGET, "npm:@typescript/typescript6@^6.0.0", "package-lock.json")),
        )
    }

    @Test
    fun `a yarn lock alias is resolved to the package it stands for`() {
        write("yarn/package.json", """{"name": "yarn-demo", "devDependencies": {"typescript": "$SPEC", "mocha": "^10.0.0"}}""")
        write(
            "yarn/yarn.lock",
            "# yarn lockfile v1",
            "",
            "typescript@$SPEC:",
            """  version "6.0.2"""",
            """  resolved "https://registry.yarnpkg.com/@typescript/typescript6/-/typescript6-6.0.2.tgz#abc"""",
            "",
            "mocha@^10.0.0:",
            """  version "10.0.0"""",
            "  dependencies:",
            """    typescript "^4.9.5"""",
            "",
            "typescript@^4.9.5:",
            """  version "4.9.5"""",
        )
        routeRegistries()
        route("/registry.npmjs.org/-/package/mocha/dist-tags", """{"latest": "10.4.0"}""")

        val text = lookup("""{"name": "typescript", "path": "yarn"}""")

        assertTrue(text, text.startsWith(aliasInUse("typescript", "6.0.2", TARGET, SPEC, "yarn.lock")))
        assertEquals(TARGET, posted.single().getJSONObject("package").getString("name"))
    }

    @Test
    fun `when the package behind an alias isn't in the registry, nothing is held against the version in use`() {
        writePnpmProject()
        routeRegistries()
        routes.remove("/registry.npmjs.org/-/package/@typescript%2Ftypescript6/dist-tags")

        val text = lookup("""{"name": "typescript", "path": "pnpm", "include": ["versions"]}""")

        assertTrue(text, text.startsWith(aliasInUse("typescript", "6.0.2", TARGET, SPEC, "pnpm-lock.yaml")))
        assertTrue(text, text.contains(LATEST_UNKNOWN))
        assertFalse(text, text.contains("up to date") || text.contains("behind"))
    }

    /** A pnpm workspace like VS Code's: the root aliases `typescript`, `build` is another workspace, the rest is transitive. */
    private fun writePnpmProject() {
        write(
            "pnpm/package.json",
            """{"name": "demo", "dependencies": {"@babel/core": "^7.24.0"}, "devDependencies": {"typescript": "$SPEC"}}""",
        )
        write(
            "pnpm/pnpm-lock.yaml",
            "lockfileVersion: '9.0'",
            "",
            "importers:",
            "",
            "  .:",
            "    dependencies:",
            "      '@babel/core':",
            "        specifier: ^7.24.0",
            "        version: 7.24.4",
            "    devDependencies:",
            "      typescript:",
            "        specifier: $SPEC",
            "        version: '@typescript/typescript6@6.0.2'",
            "",
            "  build:",
            "    dependencies:",
            "      marked:",
            "        specifier: ^15.0.0",
            "        version: 15.0.0",
            "",
            "packages:",
            "",
            "  '@babel/core@7.24.4':",
            "    resolution: {'@babel/core': 7.24.4}",
            "",
            "  '@typescript/typescript6@6.0.2':",
            "    resolution: {'@typescript/typescript6': 6.0.2}",
            "",
            "  marked@15.0.0:",
            "    resolution: {marked: 15.0.0}",
            "",
            "  some-build-tool@1.0.0:",
            "    resolution: {some-build-tool: 1.0.0}",
            "",
            "  typescript@4.9.5:",
            "    resolution: {typescript: 4.9.5}",
            "",
            "  typescript@5.5.4:",
            "    resolution: {typescript: 5.5.4}",
            "",
            "snapshots:",
            "",
            "  some-build-tool@1.0.0:",
            "    dependencies:",
            "      typescript: 4.9.5",
            "",
            "  typescript@4.9.5: {}",
            "",
            "  typescript@5.5.4: {}",
        )
    }

    private fun routeRegistries() {
        // The alias name's own package, with the version in use as its latest: a comparison with it would pass.
        route("/registry.npmjs.org/-/package/typescript/dist-tags", """{"latest": "6.0.2"}""")
        route("/registry.npmjs.org/-/package/@typescript%2Ftypescript6/dist-tags", """{"latest": "7.0.0"}""")
        route("/registry.npmjs.org/@typescript%2Ftypescript6/6.0.2", """{"version": "6.0.2"}""")
        route("/registry.npmjs.org/-/package/@babel%2Fcore/dist-tags", """{"latest": "7.25.0"}""")
        route("/registry.npmjs.org/-/package/marked/dist-tags", """{"latest": "15.0.1"}""")
        route("/registry.npmjs.org/-/package/some-build-tool/dist-tags", """{"latest": "1.1.0"}""")
    }

    /** One made-up advisory, for the package behind the alias only. */
    private fun osv(
        path: String,
        request: JSONObject,
    ): Pair<Int, String> {
        if (path != "/api.osv.dev/v1/query") return 404 to "{}"
        val name = request.getJSONObject("package").getString("name")
        val hit = name == TARGET && request.getString("version") == "6.0.2"
        return 200 to if (hit) """{"vulns": [$VULN]}""" else "{}"
    }

    /** The head of a reply when [alias] is installed as [target] through npm's [spec] in [lockfile]. */
    private fun aliasInUse(
        alias: String,
        version: String,
        target: String,
        spec: String,
        lockfile: String,
    ): String {
        val head = "$alias (npm)"
        return "$head\nIn use: $version as $target (alias `$spec`) from $lockfile\n"
    }

    /** The 'In use' line for a package that only [lockfile] holds: no manifest declares it. */
    private fun notDeclared(
        name: String,
        version: String,
        lockfile: String,
    ): String {
        val where = "$name@$version in $lockfile"
        return "In use: not a direct dependency of this project ($where: a transitive or other-workspace package)"
    }

    private fun route(
        path: String,
        body: String,
    ) {
        routes[path] = 200 to body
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

    private fun lookup(arguments: String): String {
        val reply = call(arguments)
        check(!reply.optBoolean("isError")) { reply.toString() }
        return reply.getJSONArray("content").getJSONObject(0).getString("text")
    }

    private fun call(arguments: String): JSONObject {
        val request = JSONObject().put("name", "deps_lookup").put("arguments", JSONObject(arguments))
        val line = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "tools/call").put("params", request)
        return JSONObject(serve(line.toString()).single()).getJSONObject("result")
    }

    /** Feeds [lines] to the server's stdio loop, with a fresh cache, and returns its reply lines. */
    private fun serve(vararg lines: String): List<String> {
        cache.deleteRecursively()
        val input = folder.newFile().apply { writeText(lines.joinToString("\n", postfix = "\n")) }
        val builder =
            ProcessBuilder("python3", "-I", "-B", script.absolutePath)
                .directory(project)
                .redirectInput(input)
                .redirectErrorStream(true)
        builder.environment()["ANDCODE_DEPS_BASE_URL"] = server.url("").toString().trimEnd('/')
        builder.environment()["XDG_CACHE_HOME"] = cache.absolutePath
        listOf("http_proxy", "https_proxy", "HTTP_PROXY", "HTTPS_PROXY", "all_proxy", "ALL_PROXY").forEach(builder.environment()::remove)
        val process = builder.start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0) { output }
        return output.lines().filter(String::isNotBlank)
    }

    private fun starts(vararg command: String): Boolean =
        runCatching {
            val process = ProcessBuilder(*command).redirectErrorStream(true).start()
            process.inputStream.readBytes()
            process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0
        }.getOrDefault(false)

    private companion object {
        val script: File =
            listOf("src/main/assets/scripts/andcode-deps-mcp.py", "app/src/main/assets/scripts/andcode-deps-mcp.py")
                .map(::File)
                .first { it.isFile }

        const val TARGET = "@typescript/typescript6"
        const val SPEC = "npm:@typescript/typescript6@^6.0.2"
        const val LATEST_OF_TARGET =
            "Latest stable of @typescript/typescript6: 7.0.0 " +
                "(one major version behind: check the migration notes)"
        const val LATEST_UNKNOWN =
            "Latest stable of $TARGET: unknown ($TARGET isn't in the npm registry); not compared with 6.0.2"

        const val VULN =
            """{"id": "GHSA-alias-ts6", "summary": "Made up for the test", "database_specific": {"severity": "HIGH"},
                "affected": [{"package": {"ecosystem": "npm", "name": "@typescript/typescript6"},
                  "ranges": [{"type": "SEMVER", "events": [{"introduced": "0"}, {"fixed": "6.0.3"}]}]}]}"""
    }
}
