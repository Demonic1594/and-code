package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.McpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * Codex's MCP server list, managed through its own `codex mcp` subcommand.
 *
 * Servers live in `~/.codex/config.toml` (`[mcp_servers.<name>]`), which also holds the rest of the
 * user's Codex configuration, so this never edits that file directly: `codex mcp add/remove` rewrite
 * it safely and `codex mcp list --json` reads it back. Like Claude Code and Antigravity, a configured
 * server is simply used - there is no separate connect/disconnect - so removal deletes the entry.
 *
 * AndCode's own built-in servers are not written there either. They reach Codex as `-c` overrides
 * on its command line ([builtInConfigArguments]): Codex loads those as its highest-precedence
 * "session flags" layer, never writes them back to `config.toml`, and keeps them when the app-server
 * reloads its configuration. That matches the other agents, whose built-ins the installer re-seeds
 * on every start and which cannot be removed for good.
 */
object CodexMcp {
    /**
     * The `and-code-files` tools a side question's fork may call: the read-only ones. MCP tools run
     * outside Codex's sandbox and the fork never asks, so a tool that writes or runs the project's code
     * (files_lint, the editing tools, files_repo_note and any later one) must stay out. What stays in
     * writes only under the app's own state folder, or a marker file it removes at once: the search
     * tools' marker at the project's top, and files_repo_profile's profile and symbol cache.
     * Language servers, which can run the project's programs, are turned off for the fork
     * (`ANDCODE_LSP=0` in [codexSideForkParams]), so these tools keep to their name-based answers there.
     * FilesMcpScriptTest checks this list against the tools the script marks read-only.
     */
    val SIDE_QUESTION_FILES_TOOLS: List<String> =
        listOf(
            "files_project_map",
            "files_find_symbol",
            "files_find_references",
            "files_search",
            "files_find",
            "files_check",
            "files_structural_search",
            "files_impact",
            "files_callees",
            "files_call_path",
            "files_find_implementations",
            "files_read_symbol",
            "files_read_slices",
            "files_git_diff",
            "files_git_history",
            "files_git_blame",
            "files_repo_profile",
        )

    /** The built-in servers Codex gets; adding or removing one of these through `codex mcp` is refused. */
    val BUILT_IN: Set<String> =
        setOf(
            LocalRuntimeInstaller.FILES_MCP_NAME,
            LocalRuntimeInstaller.CHAT_MCP_NAME,
            LocalRuntimeInstaller.RUN_MCP_NAME,
            LocalRuntimeInstaller.SESSIONS_MCP_NAME,
            LocalRuntimeInstaller.WATCH_MCP_NAME,
        )

    /**
     * `mcp_servers.<name>.<key>=<TOML value>` overrides that register [BUILT_IN] with Codex: the same
     * `and-code-files` script the other agents run (its tools that write or run the project's code are
     * not marked read-only, so Codex asks before them, and a side question cannot call them:
     * [SIDE_QUESTION_FILES_TOOLS]), `and-code-chat`, whose one tool lets the agent message the user
     * mid-turn, `and-code-run`, which reaches the app's kept processes through the run bridge under
     * /root/.local/share/and-code (Codex runs with full access inside PRoot, so it can write there; only
     * run_environment, run_list and run_logs are marked read-only, and a side question gets none of its tools),
     * `and-code-sessions`, through which an agent reaches the user's other chats behind the app's
     * approvals, and
     * `and-code-watch`, which reaches the app through the shared `/workspace` bridge. Codex starts each
     * per thread in the thread's own directory, so relative paths resolve against the chat's project.
     * Each goes through the same lazy starter as for the other agents, so Python starts only on the
     * first tool call. The startup allowance is above Codex's 10 s default because the first start
     * after an update asks Python for the tool list, and Python starts slowly under PRoot; the tool
     * timeouts match the other agents'.
     */
    val BUILT_IN_OVERRIDES: List<String> =
        with(LocalRuntimeInstaller) {
            listOf(
                Triple(FILES_MCP_NAME, FILES_MCP_BIN, FILES_MCP_TIMEOUT_MILLIS),
                Triple(CHAT_MCP_NAME, CHAT_MCP_BIN, CHAT_MCP_TIMEOUT_MILLIS),
                Triple(RUN_MCP_NAME, RUN_MCP_BIN, RUN_MCP_TIMEOUT_MILLIS),
                Triple(SESSIONS_MCP_NAME, SESSIONS_MCP_BIN, SESSIONS_MCP_TIMEOUT_MILLIS),
                Triple(WATCH_MCP_NAME, WATCH_MCP_BIN, WATCH_MCP_TIMEOUT_MILLIS),
            )
        }.flatMap { (name, bin, timeoutMillis) ->
            listOf(
                "mcp_servers.$name.command=${tomlString(LocalRuntimeInstaller.LAZY_MCP_BIN)}",
                "mcp_servers.$name.args=[${tomlString(bin)}]",
                "mcp_servers.$name.startup_timeout_sec=$BUILT_IN_STARTUP_TIMEOUT_SECONDS",
                "mcp_servers.$name.tool_timeout_sec=${timeoutMillis / 1000}",
            )
        }

    /** [BUILT_IN_OVERRIDES] as `codex` arguments, to go before the subcommand (`codex -c k=v app-server`). */
    fun builtInConfigArguments(): List<String> = BUILT_IN_OVERRIDES.flatMap { listOf("-c", it) }

    /**
     * `codex mcp list --json`: a JSON array, `[]` when nothing is configured (verified, 0.142.5).
     * Carries the built-in overrides so the MCP screen lists the servers a turn actually gets.
     */
    val LIST_SCRIPT: String =
        listOf(CodexSandboxLauncher.CODEX_BINARY)
            .plus(builtInConfigArguments().map(::shellQuote))
            .plus("mcp list --json 2>/dev/null")
            .joinToString(" ")

    private const val BUILT_IN_STARTUP_TIMEOUT_SECONDS = 30

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Parses `codex mcp list --json`. Each entry carries `name`, `enabled` and a `transport` of type
     * `stdio` (`command`, `args`) or `streamable_http` (`url`). Output that is not a JSON array - an
     * older binary, or noise on stdout - reads as no servers rather than failing the screen.
     */
    fun parseList(output: String): List<McpServer> {
        val start = output.indexOf('[')
        if (start < 0) return emptyList()
        val root = runCatching { json.parseToJsonElement(output.substring(start)) }.getOrNull() as? JsonArray ?: return emptyList()
        return root.mapNotNull { element ->
            val entry = element as? JsonObject ?: return@mapNotNull null
            val name = entry.text("name")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            val transport = entry["transport"] as? JsonObject
            val url = transport?.text("url")?.takeIf(String::isNotBlank)
            val command =
                transport?.text("command")?.takeIf(String::isNotBlank)?.let { executable ->
                    val args = (transport["args"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                    (listOf(executable) + args).joinToString(" ")
                }
            val enabled = (entry["enabled"] as? JsonPrimitive)?.booleanOrNull != false
            McpServer(
                name = name,
                status = if (enabled) "enabled" else "disabled",
                type = if (url != null) "remote" else "local",
                command = command,
                url = url,
                error = entry.text("disabled_reason")?.takeIf(String::isNotBlank),
            )
        }
    }

    /**
     * The `codex mcp add` invocation for a URL (streamable HTTP) or a local command, or null when
     * neither is given. Everything after `--` is the server's own command line, so - exactly as
     * [ClaudeMcpParser.addScript] does - it is passed through as typed rather than quoted as one
     * argument.
     */
    fun addScript(
        name: String,
        url: String?,
        command: String?,
    ): String? {
        requireNotBuiltIn(name, "replaced")
        val safeName = shellQuote(name)
        return when {
            !url.isNullOrBlank() -> "${CodexSandboxLauncher.CODEX_BINARY} mcp add $safeName --url ${shellQuote(url.trim())} 2>&1"
            !command.isNullOrBlank() -> "${CodexSandboxLauncher.CODEX_BINARY} mcp add $safeName -- ${command.trim()} 2>&1"
            else -> null
        }
    }

    fun removeScript(name: String): String {
        requireNotBuiltIn(name, "removed")
        return "${CodexSandboxLauncher.CODEX_BINARY} mcp remove ${shellQuote(name)} 2>&1"
    }

    /**
     * A built-in comes from the command line, not `config.toml`: `codex mcp remove` would fail with
     * "not found", and a server added under the same name would be hidden by the override.
     */
    private fun requireNotBuiltIn(
        name: String,
        action: String,
    ) {
        require(name.trim() !in BUILT_IN) { "${name.trim()} is a built-in AndCode server and cannot be $action" }
    }

    /** A TOML basic string, for a `-c` value. */
    private fun tomlString(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
}
