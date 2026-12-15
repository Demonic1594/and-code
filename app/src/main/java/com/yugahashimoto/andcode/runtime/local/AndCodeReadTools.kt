package com.yugahashimoto.andcode.runtime.local

/**
 * AndCode's built-in tools that only read, by the names Claude Code gives them
 * (`mcp__<server>__<tool>`): the files server's read-only tools and the run server's three that report
 * on the app's kept processes and the device. Each is marked read-only by its script
 * (FilesMcpScriptTest and RunMcpScriptTest check the lists against those marks).
 *
 * Claude Code needs no approval for its own Read, Grep and Glob, but asks before an MCP tool nothing
 * allows, so an agent that reached for `files_search` or `files_read_symbol` instead would wait on a
 * prompt the built-in tool never shows. [ClaudePermissionMode] pre-approves these where commands
 * already run without asking ([ClaudePermissionMode.ACCEPT_EDITS]) and, apart from
 * [LANGUAGE_SERVER_TOOLS], in Plan; [ToolClassRules.Kind.READING] lets the user allow them with
 * Claude Code's own reading tools. Unlike Read, which asks before a file outside the project, they
 * take any path, so in Plan one can read such a file unasked: it reaches only the model, as anything
 * Accept edits' Bash reads does, and nothing pre-approved in Plan sends it anywhere else.
 * files_structural_search runs ast-grep with a config of the server's own, never a project's, whose
 * custom languages would load native libraries; symbol reads start ctags with `--options=NONE`, so no
 * `.ctags.d` or `ctags.d` of the project's applies; and run_environment asks each program its version in
 * AndCode's own folder, never the project.
 */
internal object AndCodeReadTools {
    /** The run server's read-only tools. */
    val RUN: List<String> = listOf("run_environment", "run_list", "run_logs")

    /**
     * Files tools that ask a language server when the user has turned them on (Settings, off by
     * default). A server installed in the project (`node_modules/.bin`, a virtualenv) is the project's
     * own program, so these can run the project's code and are never allowed as plain reading.
     */
    val LANGUAGE_SERVER_TOOLS: Set<String> =
        setOf("files_find_symbol", "files_find_references", "files_impact", "files_call_path")

    /** Every one of them as Claude Code names it, for `--allowedTools`. */
    val CLAUDE_TOOL_NAMES: List<String> =
        CodexMcp.SIDE_QUESTION_FILES_TOOLS.map { claudeName(LocalRuntimeInstaller.FILES_MCP_NAME, it) } +
            RUN.map { claudeName(LocalRuntimeInstaller.RUN_MCP_NAME, it) }

    /** [CLAUDE_TOOL_NAMES] without [LANGUAGE_SERVER_TOOLS]: the ones that never run a program of the project's. */
    val CLAUDE_TOOL_NAMES_WITHOUT_LANGUAGE_SERVERS: List<String> =
        CLAUDE_TOOL_NAMES - LANGUAGE_SERVER_TOOLS.map { claudeName(LocalRuntimeInstaller.FILES_MCP_NAME, it) }.toSet()

    private fun claudeName(
        server: String,
        tool: String,
    ): String = "mcp__${server}__$tool"
}
