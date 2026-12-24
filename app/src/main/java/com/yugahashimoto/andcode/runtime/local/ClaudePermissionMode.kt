package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.runtime.SessionApproval

/**
 * How Claude Code handles tool permissions for a session.
 *
 * When AndCode's PermissionRequest hook bridge is installed, [ASK] routes unmatched tools to the
 * Android approval UI. Without the bridge, prefer [ACCEPT_EDITS] (pre-approves Bash) so the CLI
 * does not hang waiting for a prompt nobody can answer.
 */
enum class ClaudePermissionMode(
    val cliValue: String,
    val labelRes: Int,
    val descriptionRes: Int,
    /**
     * Tools pre-approved for the session, passed as `--allowedTools`.
     *
     * Used when the mode auto-approves a subset and still needs a prompt channel for the rest.
     * [ASK] leaves this empty so every unmatched call reaches the PermissionRequest hook, where the
     * user can allow reading, AndCode's reading tools included, as a kind ([ToolClassRules]).
     */
    val allowedTools: List<String> = emptyList(),
    /** True when this mode expects the AndCode permission bridge to answer prompts. */
    val requiresBridge: Boolean = false,
) {
    PLAN(
        "plan",
        R.string.claude_permission_plan,
        R.string.claude_permission_plan_desc,
        // AndCode's reading tools, as Claude Code's own Read and Grep need none inside the project
        // (outside it AndCode asks for these itself; see AndCodeReadTools); not the ones that can start a language server
        // from the project, which would run its code.
        allowedTools = AndCodeReadTools.CLAUDE_TOOL_NAMES_WITHOUT_LANGUAGE_SERVERS,
    ),
    ASK(
        "default",
        R.string.claude_permission_ask,
        R.string.claude_permission_ask_desc,
        requiresBridge = true,
    ),
    ACCEPT_EDITS(
        "acceptEdits",
        R.string.claude_permission_accept_edits,
        R.string.claude_permission_accept_edits_desc,
        // Commands stay auto-approved so Accept edits remains useful without prompting every Bash.
        // File edits are covered by acceptEdits itself; other tools may still hit the bridge.
        // AndCode's reading tools run nothing Bash could not, so they need no prompt either.
        allowedTools = listOf("Bash") + AndCodeReadTools.CLAUDE_TOOL_NAMES,
    ),
    FULL_ACCESS("bypassPermissions", R.string.claude_permission_full_access, R.string.claude_permission_full_access_desc),
    ;

    /**
     * What a session in this mode asks before using tools. [bridgeReady] is whether the
     * PermissionRequest hook is installed: without it ClaudeCodeRuntime runs [ASK] as [ACCEPT_EDITS].
     */
    fun sessionApproval(bridgeReady: Boolean): SessionApproval =
        when (this) {
            FULL_ACCESS -> SessionApproval.NEVER_ASKS
            ACCEPT_EDITS -> SessionApproval.EDITS_AND_COMMANDS_PREAPPROVED
            ASK -> if (bridgeReady) SessionApproval.ASKS else SessionApproval.EDITS_AND_COMMANDS_PREAPPROVED
            // Plan never edits or runs commands, so there is nothing to approve.
            PLAN -> SessionApproval.ASKS
        }

    /**
     * `--allowedTools` for a session in this mode: [allowedTools], AndCode's own mid-turn message
     * tool, which only shows text to the user and so never needs a prompt in any mode (Plan
     * included), and the tools that reach the user's other chats. Those are not pre-approved because
     * they are harmless: AndCode asks the user itself for each chat, with the message and both chats
     * on the card, so a second prompt from Claude Code would only be answered before that one.
     * Plan is handed only the ones that change nothing: a session that only plans does not start a
     * turn in another chat.
     */
    val sessionAllowedTools: List<String>
        get() = allowedTools + AgentMessages.CLAUDE_TOOL_NAME + sessionAgentChatTools

    private val sessionAgentChatTools: List<String>
        get() = if (this == PLAN) AgentChatTools.CLAUDE_READ_ONLY_TOOL_NAMES else AgentChatTools.CLAUDE_TOOL_NAMES

    companion object {
        /** Safe default until the user opts into [ASK] after the bridge is ready. */
        val DEFAULT = ACCEPT_EDITS

        fun fromCliValue(value: String?): ClaudePermissionMode = entries.firstOrNull { it.cliValue == value } ?: DEFAULT
    }
}
