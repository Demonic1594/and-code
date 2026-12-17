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
   - The client's capabilities carry `_meta: {"opencode/child-session-updates": true}`, so OpenCode sends a subagent's updates as `opencode/session/child_update` under the subagent's own session, with its parent and status. The chat lists the running subagent and opens it, and its text never runs into the parent's reply. An update OpenCode still copies into the parent (marked `_meta["opencode/child-session"]`) is read as the subagent's own. The `subagent` tool call that started it (OpenCode 1.x called it `task`) shows as a subagent card named after its description: its metadata's `sessionID` is the child session, which the card opens, and since the call returns while the child keeps working in the background, the card reads **Started** rather than finished.
   - A text part ends where a new tool call starts. An update of a tool already shown does not end it, so a sentence is not cut by a tool's progress.
   - An edit's `content` may carry `diff` blocks (`path`, `oldText`, `newText`; OpenCode 2.x sends them as the edit completes). Each becomes a unified patch in the tool's metadata, so **Review changes** can show the edit where no git repository or turn snapshot holds it, such as a file in `/tmp`. OpenCode 2.x's `write` tool sends no `diff` block, so the app builds the patch from the write's own path and content: a file the tool says it created shows as all new lines, and an overwrite, whose earlier text the call does not carry, shows the file as written only when the runtime, the snapshots and the file's git repository have no diff of it.
   - `usage_update` (OpenCode 2.x sends one as each turn settles) gives the tokens in the context window, the window's size and the session's cost so far. The composer's meter reads it, and the reply keeps the measured fill, so the meter reads it after a restart too. A reply's cost is the session's total less the total of the report before it (or, with none since the app started, less what the saved replies cost, when each of them says); a turn that failed before the report has no cost. The `session/prompt` answer's `usage` gives the turn's input, output, reasoning (`thoughtTokens`) and cache (`cachedReadTokens`, `cachedWriteTokens`) tokens.
   - The model picker's context limits and thinking levels come, on OpenCode 2.x, from `opencode serve`'s model catalog, since `opencode models --standalone` names models only. Reading it starts the server, so one reading serves every caller for ten minutes, and saving or removing a provider's key reads it again. The chosen thinking level is sent as the `effort` config option.
5. Surface `session/request_permission` server requests through AndCode's existing tool-approval UI and respond with the selected option or cancellation.
6. Support mid-turn interruption via `session/cancel`.

## Next Integration Steps

- Add an `AcpRuntimeTarget : RuntimeTarget` backed by `AcpProtocolCodec` and a PRoot stdio process supervisor (mirroring `CodexTarget`).
- Expose custom ACP agent configuration in **Settings → Agents** so users can register any ACP-compatible binary installed in the local Linux environment.
