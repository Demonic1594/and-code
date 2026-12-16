# Agent Client Protocol (ACP) Support

AndCode is adding support for the [Agent Client Protocol (ACP)](https://agentclientprotocol.com/) so any ACP-compliant coding agent CLI can be driven through a single JSON-RPC 2.0 over stdio harness instead of building a bespoke protocol adapter per agent.

## Protocol Layer (`core/acp`)

- **`AcpModels.kt`**: Typed JSON-RPC 2.0 and ACP payloads (`initialize`, `session/new`, `session/prompt`, `session/cancel`, `session/update`, `session/request_permission`).
- **`AcpProtocolCodec.kt`**: Newline-delimited JSON-RPC 2.0 encoder/decoder and `session/update` parser handling `agent_message_chunk`, `agent_thought_chunk`, `tool_call`, `tool_call_update`, `current_mode_update`, and forward-compatible `Unknown` events.
- **`AcpStdioClient.kt`**: Bidirectional JSON-RPC 2.0 over stdio transport with serialized writes, request-ID correlation (`CompletableDeferred`), `session/update` dispatch, `session/request_permission` callbacks, automatic `-32601` fallback for unsupported server requests, and clean EOF failure propagation.
- **`AcpEventTranslator.kt`**: Translates ACP `session/update` notifications and permission requests directly into AndCode's native `OpenCodeEvent` stream (`MessageUpdated`, `MessagePartUpdated`, `PermissionAsked`, `SessionIdle`).
- **`AcpAgentConfig.kt`**: Serializable configuration model for registering arbitrary ACP-compliant CLIs (`fx`, `grok-build`, `kimi`, `gemini`, `goose`, etc.) inside PRoot.

## Lifecycle

1. Launch the ACP agent binary inside the on-device PRoot sandbox with piped `stdin` / `stdout`.
2. Send `initialize` (protocol version `1`, client capabilities, and `and-code` client info).
3. Create a workspace-scoped session with `session/new` (`cwd` + configured MCP servers).
4. Stream user turns via `session/prompt` and consume `session/update` notifications into the chat timeline.
   - A tool part is named by the tool's own `name` (OpenCode sends `bash`, `read`, `task`; other agents get a name from the ACP `kind`) and titled by its `title`, which for a shell tool is the whole command. Its output is the text of `rawOutput` when that is a string or has an `output` string, and otherwise the `content` text, which is where OpenCode 2.x puts it; `rawOutput.metadata` and `rawOutput.error` are kept beside it.
   - The client's capabilities carry `_meta: {"opencode/child-session-updates": true}`, so OpenCode sends a subagent's updates as `opencode/session/child_update` under the subagent's own session, with its parent and status. The chat lists the running subagent and opens it, and its text never runs into the parent's reply. An update OpenCode still copies into the parent (marked `_meta["opencode/child-session"]`) is read as the subagent's own.
   - A text part ends where a new tool call starts. An update of a tool already shown does not end it, so a sentence is not cut by a tool's progress.
5. Surface `session/request_permission` server requests through AndCode's existing tool-approval UI and respond with the selected option or cancellation.
6. Support mid-turn interruption via `session/cancel`.

## Next Integration Steps

- Add an `AcpRuntimeTarget : RuntimeTarget` backed by `AcpProtocolCodec` and a PRoot stdio process supervisor (mirroring `CodexTarget`).
- Expose custom ACP agent configuration in **Settings → Agents** so users can register any ACP-compatible binary installed in the local Linux environment.
