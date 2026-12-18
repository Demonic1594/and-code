# Bundled native language servers, and servers the user adds

Status: **proposed**. A plan, nothing built yet. Where a decision is still open, the text says so.

## Goal

Two changes to code navigation (`files_find_references`, `files_impact`, `files_call_path` and
`files_find_symbol` with `at`):

1. For TypeScript/JavaScript and Go, a language server that ships with the app, starts outside the
   sandbox and costs a fraction of what the installed ones cost.
2. The servers an agent can use stop being the ones the app downloaded. A server the user installs,
   or has the agent install, is used once it is registered, whatever its name.

## What exists today

- **The switch** is **Use installed language servers** (Settings → Agents & runtime), off by default.
  It asks for an optional download of about half a gigabyte into the Alpine sandbox
  (`GuestLanguageServers.kt`): pyright, typescript-language-server and the TypeScript compiler
  through npm, kotlin-language-server from its release, and gopls, rust-analyzer, clangd and
  lua-language-server beside them.
- **They run inside the sandbox**, under PRoot, where every system call is relayed.
  `andcode-files-lsp.py` starts them over stdio, on first use or warmed up by a read.
- **The file server knows eleven families by a fixed table** (`SERVERS`): the extensions each
  serves, the commands tried in order and the files that mark a project. A server is looked for in
  the project's `node_modules/.bin`, `.venv/bin`, `venv/bin` and `.env/bin`, then on `PATH`, then
  in `~/.local/bin`, `~/go/bin`, `~/.cargo/bin`, `~/.npm-global/bin` and `~/.bun/bin`. So a server
  the user installs is used when its program is one of those names and sits in one of those places.
  Nothing else can be used: TypeScript 7's own server, ruff's, a server under another name, or one
  that needs another argument or initialisation option.
- **The settings file** `root/.config/and-code/language-servers.json` holds one key, `enabled`, and
  `LanguageServerConfig.write` writes the whole file each time, so nothing else can be kept in it.
- **Android lets an app run executables only from its native-library directory** (`targetSdk` is
  35). A binary downloaded after install can run only under PRoot, which is why tgrep is
  downloaded into the sandbox and not run natively. The build already extracts native libraries
  (`useLegacyPackaging = true`) and runs PRoot itself from that directory, so the way to run a
  bundled binary is in place; it only needs the binaries at install time.

## Measurements

One phone (Android, 8 cores, 11 GB), one client driving both servers with the same requests on the
same clone, both inside the sandbox, so both paid PRoot's cost. One run each; the earlier attempts
with a faulty client are not counted.

| Project | Current server (Node) | Native server (TypeScript 7.0.2) |
|---|---|---|
| vuejs/core, 486 TypeScript files | start 0.36 s, first answer 1.0 s, 12.6 s of processor time, 664 MB | start 0.02 s, first answer 0.38 s, 0.9 s, 148 MB |
| VS Code, 16,000 TypeScript files, no dependencies installed | 5 references after 1 s of over 3,000, died at 65 s with 2,371 MB (247 s in an earlier run) | no answer in 180 s, over 3,701 MB at 182 s |
| 3,220 small files without a `tsconfig` | 457 MB | 122 MB |

Both gave the same 6 references on vuejs/core. So on a project of the size agents usually work on
the native server needs 4.5 times less memory and 14 times less processor time; on a very large
project neither survives on this phone, and the native one used more memory, not less.

Not measured: what running outside the sandbox adds. Everything measured ran inside it.

## Design

### Bundled servers

1. **Which.** TypeScript 7's own server (`tsc --lsp --stdio`, a Go binary of 23 MB for arm64,
   from `@typescript/typescript-linux-arm64`) for the `js` family, and `gopls` for `go`, which is a
   Go binary already. Both speak LSP directly, with no Node between.
2. **How they ship.** As `libtsgo.so` and `libgopls.so` in `jniLibs/<abi>/`, fetched at build time
   and pinned by version and SHA-256 the way `GuestSearchTools.kt` pins tgrep. With
   `useLegacyPackaging = true` the installer extracts them into the native-library directory, where
   the app may run them.
3. **How they start.** By the app, not by the sandbox: one process per family and workspace, started
   when the switch is on and a chat with a project of that language is open, stopped after the same
   idle time as the sandbox servers (`DEFAULT_IDLE_S`, longer for a slow load).
4. **How they are reached.** The files server gets a second source of servers beside starting one:
   a server the app started, reached through a Unix socket in the directory the app and the sandbox
   share. The client in `andcode-files-lsp.py` stays as it is; only where its pipes go changes.
5. **Paths.** The server runs outside the sandbox and sees the device's paths; the files server
   speaks in the sandbox's. One translation, owned by the app, which knows how the sandbox is
   mounted, applied to every URI in both directions.
6. **Limits.** A bundled server is stopped when it passes a memory cap (open: 1 GB is the
   candidate), when Android reports memory pressure (`onTrimMemory`), and never while a call is
   waiting on it. The tool then answers by name and says so, as it does for a server still loading.
   The limits of #271 stay: past 3,000 TypeScript files a whole-project check is not started, and a
   server that exits on its own is not restarted at once.
7. **Fallback.** When a bundled binary does not start, or stops over its cap, the files server goes
   back to the sandbox servers as today, so nothing that works now stops working.
8. **What stays a download.** pyright, rust-analyzer, clangd, kotlin-language-server and the rest:
   they need a JVM or LLVM, or are heavy for a phone.

### Servers the user adds

1. **A list in the settings file.** `language-servers.json` gains an optional `servers` list. An
   entry names a family, the extensions it serves, the files that mark a project, the command to
   start it with its arguments, and optionally initialisation options. The files server merges the
   entries over its built-in table: an entry with a built-in family's name replaces that family,
   and any other family is added. `LanguageServerConfig.write` then writes `enabled` into the
   existing file instead of replacing it.
2. **Who adds an entry.** The user, in Settings; and an agent, through a new tool of the files
   server, `files_language_server`, which lists the entries and what it finds installed, adds one,
   removes one, and tries one by starting it. So "install this language server for me" becomes:
   the agent installs it as any install, with the user's approval, registers it with the tool, and
   navigation uses it from then on.
3. **Nothing starts unasked.** A program found on `PATH` that no entry names is not started: that
   would run code the user did not choose. A navigation tool's reply names servers it can see
   installed but may not use, with the entry that would allow each.
4. **A project may register a server** in `.andcode/language-servers.json` at its root (open
   decision), under the rule that already holds for a server installed in the project: it starts
   only from the four tools that ask a server, never from a warm-up.
5. **The bundled servers are entries too**, the defaults for `js` and `go`, so an entry can replace
   or disable one of them.

## Tasks

1. Fetch the two binaries at build time, pinned, into `jniLibs/<abi>/` as `libtsgo.so` and
   `libgopls.so`; decide how the two ABIs ship (`abiFilters` has `arm64-v8a` and `x86_64`, so a
   universal APK would carry both).
2. `HostLanguageServers.kt` (new): start, watch and stop a bundled server per family and
   workspace from `nativeLibraryDir`; idle time, memory cap, `onTrimMemory`.
3. The socket the files server connects to, and the path translation.
4. `andcode-files-lsp.py`: the host source for `js` and `go` when the bundled binary is there, the
   fallback to the sandbox servers, and the `servers` list merged over `SERVERS`.
5. `LanguageServerConfig.write`: keep the other keys.
6. The `files_language_server` tool: schema, handlers, the listing of what is installed.
7. Settings: the switch turns on for TypeScript and Go without the download, the download names
   only the optional servers, and the page lists the registered entries; strings in every locale.
8. `docs/FEATURES.md` and `docs/LOCAL_RUNTIME.md`.

## Tests

- `andcode-files-lsp.py`: an entry from the settings file starts a stand-in server under a new
  family; an entry replaces a built-in family; an entry with an invalid command is refused with the
  reason; a program on `PATH` that no entry names is not started; `enabled` off wins over any
  entry.
- `LanguageServerConfigTest`: writing `enabled` keeps a `servers` list that is already there.
- `HostLanguageServers`: a server is started for a family and workspace once, stopped when idle,
  stopped over the cap, and not while a call waits on it; the fallback to the sandbox server.
- The socket bridge and the path translation, each way.
- The `files_language_server` tool: list, add, remove and try, with the stand-in server.

## Confirm on the device after building

- The three rows of the table above, measured again with the bundled servers outside the sandbox.
- The APK's size per ABI.
- VS Code: that the server is stopped at the cap, the tool answers by name, and the app is not
  killed.
- That a server the user installs and registers is used, and one that is only installed is named
  and not started.
- Battery and heat over a session with navigation calls, against the current server.

## Out of scope

- A server loaded into the app's own process: one crash or memory kill would take the app with it.
- Running a binary downloaded after install outside the sandbox: only the native-library
  directory may be executed from, and filling it later is possible through Google Play alone.
- Native replacements for Python, Rust, C/C++ and Kotlin servers.
- Changing what #271 settled for large projects.
