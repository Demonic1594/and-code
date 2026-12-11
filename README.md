# AndCode

<p align="center">
  <a href="https://github.com/Demonic1594/and-code/actions/workflows/android.yml"><img src="https://github.com/Demonic1594/and-code/actions/workflows/android.yml/badge.svg" alt="CI" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/github/license/Demonic1594/and-code" alt="License: MIT" /></a>
  <a href="https://github.com/yuga-hashimoto/and-code"><img src="https://img.shields.io/badge/fork%20of-yuga--hashimoto%2Fand--code-blue" alt="Fork of yuga-hashimoto/and-code" /></a>
  <a href="https://github.com/Demonic1594/and-code/releases/latest"><img src="https://img.shields.io/github/v/release/Demonic1594/and-code?label=AndCode%20LH" alt="Fork release" /></a>
  <a href="https://github.com/yuga-hashimoto/and-code/releases/latest"><img src="https://img.shields.io/github/v/release/yuga-hashimoto/and-code?label=upstream%20release" alt="Upstream release" /></a>
</p>

**Run Claude Code, OpenAI Codex, OpenCode, and Google Antigravity locally on Android through a native GUI — no terminal or PC required.**

AndCode brings official AI coding agents to your phone in a touch-first Kotlin/Jetpack Compose app. Run agents directly on-device via an auto-configured PRoot Linux runtime, or connect remotely to an OpenCode server on your PC/Mac/Linux with mid-conversation handoff.

[Fork releases](https://github.com/Demonic1594/and-code/releases/latest) · [Upstream releases](https://github.com/yuga-hashimoto/and-code/releases/latest) · [Fork features](docs/FEATURES.md) · [Fork notes](docs/FORK.md)

[English](README.md) | [日本語](README.ja.md) | [简体中文](README.zh-CN.md) | [Español](README.es.md) | [Français](README.fr.md) | [Português (Brasil)](README.pt-BR.md) | [Русский](README.ru.md) | [العربية](README.ar.md) | [বাংলা](README.bn.md) (the translations other than Japanese are upstream's and do not cover this fork's additions)

## About this fork

This repository is a fork of [yuga-hashimoto/and-code](https://github.com/yuga-hashimoto/and-code). It tracks upstream `main` and adds a deliberate set of features on top (everything below the upstream list is documented in [docs/FEATURES.md](docs/FEATURES.md)):

- **Browser with DevTools** — a redesigned in-app browser for the pages your agent serves, with Console, Network, Elements, Storage, Sources and Performance panels, desktop site, find in page and zoom
- **Code editor** — syntax colours for about 30 file types, a key bar, inline find & replace (regex, whole word), go to line, and a status bar
- **Git panel** — stage, commit, amend, branches, stashes, history and diffs from a full source-control screen
- **Storage manager** — see what uses space, clean caches and install leftovers safely, and browse folders by size
- **Usage page** — tokens and cost across every chat, by day, model and agent
- **Changes review, Inbox and Rewind** — review what an answer changed with line comments, handle approvals and finished chats in one list, and rewind a chat to any of your messages, files included
- **Artifacts** — preview the pages, drawings, documents and pictures the agent made, with a desktop layout and zoom
- **Approvals you can tune** — the risk of each call on its card for every agent that asks, and for Claude Code always-allow rules per project or for a whole MCP server, blocked commands, allowing reading, web or editing by kind, and a history of what was allowed or refused
- **Claude Code controls** — checks it runs after each edit or before it ends a turn, a switch keeping its Write, Edit and NotebookEdit tools inside the project (shell commands, MCP tools and hooks can still write elsewhere), Ultracode, and a view of what fills its context window
- **Servers that stay up** — dev servers the agent starts keep running after the turn, with a Processes screen; servers started in the terminal can be shared by link
- **A new look** — one design language across the app, Material You colours, JetBrains Mono for code, haptics, and a Run settings sheet
- **Privacy and automation** — an app lock behind the phone's fingerprint, face or screen lock, and schedules that Tasker or other apps can run
- **Chat quality of life** — search inside messages, find in chat, pinned and renamed chats, `@` file mentions, prompts held while a reply runs (with Send behavior set to Queue), saved prompts with arguments, restore files to any message, a real delete and an Archive, full Markdown in answers and your own messages (nested lists, task boxes, tables, footnotes), share as Markdown, paste images, and live-run notifications you can reply from

The fork's build installs as **AndCode** with its own package ID (`com.amatsuhara.andcode`) beside an upstream install, with its own data and local runtime port, so the two never collide. Download it from this repository's [Releases](https://github.com/Demonic1594/and-code/releases/latest), build it yourself (see [Building from Source](#building-from-source)), or get one for a pull request with the `build-apk` label or the **PR APK Build** workflow. Features merged since the latest release arrive with the next one. [docs/FORK.md](docs/FORK.md) explains the builds and how releases are made.

<div align="center">

<p align="center">
  <img src="screenshots/demo.gif" width="260" alt="AndCode mobile demo: navigation, model picker, repository chat, image generation, and schedules">
</p>

<details>
<summary><strong>View 15 screenshots</strong> (chat, Inbox, review, rewind, artifacts, browser, editor, Git, Usage, storage and more)</summary>
<br>
<table>
  <tr>
    <td align="center"><img src="screenshots/fork-chat.jpg" width="180" alt="A chat where the agent fixed a bug, with the changes card under its answer"><br><em>Chat &amp; changes card</em></td>
    <td align="center"><img src="screenshots/fork-drawer.jpg" width="180" alt="Navigation drawer with agents, projects, recent chats, Inbox, Archive, Schedules, Usage and Settings"><br><em>Navigation drawer</em></td>
    <td align="center"><img src="screenshots/fork-inbox.jpg" width="180" alt="Inbox with an approval, running chats and finished chats"><br><em>Inbox</em></td>
  </tr>
  <tr>
    <td align="center"><img src="screenshots/fork-review.jpg" width="180" alt="Diff review with line-numbered changes to comment on"><br><em>Review changes</em></td>
    <td align="center"><img src="screenshots/fork-rewind.jpg" width="180" alt="A chat rewound to an earlier message with an Undo banner"><br><em>Rewind</em></td>
    <td align="center"><img src="screenshots/fork-artifacts.jpg" width="180" alt="Artifacts sheet listing a local server, a page, a drawing and a document"><br><em>Artifacts</em></td>
  </tr>
  <tr>
    <td align="center"><img src="screenshots/fork-devtools-console.jpg" width="180" alt="In-app browser with the DevTools Console showing logs, a warning, an error and a JavaScript prompt"><br><em>Browser: Console</em></td>
    <td align="center"><img src="screenshots/fork-devtools-network.jpg" width="180" alt="DevTools Network panel with request status, size and a waterfall"><br><em>Browser: Network</em></td>
    <td align="center"><img src="screenshots/fork-editor.jpg" width="180" alt="Code editor with Kotlin highlighting, line numbers and a key bar"><br><em>Code editor</em></td>
  </tr>
  <tr>
    <td align="center"><img src="screenshots/fork-git.jpg" width="180" alt="Source control screen with ahead/behind counts, a commit box and staged and unstaged files"><br><em>Git panel</em></td>
    <td align="center"><img src="screenshots/fork-usage.jpg" width="180" alt="Usage page with totals, a daily chart, the token mix and breakdowns by model and agent"><br><em>Usage</em></td>
    <td align="center"><img src="screenshots/fork-storage.jpg" width="180" alt="Storage manager with a cleanup card and a breakdown of what uses space"><br><em>Storage manager</em></td>
  </tr>
  <tr>
    <td align="center"><img src="screenshots/fork-model-picker.jpg" width="180" alt="Model and runtime picker with searchable favorite models"><br><em>Model &amp; runtime picker</em></td>
    <td align="center"><img src="screenshots/fork-schedules.jpg" width="180" alt="Scheduled prompts with daily and weekly runs"><br><em>Schedules</em></td>
    <td align="center"><img src="screenshots/fork-settings.jpg" width="180" alt="Settings grouped in cards with icon tiles"><br><em>Settings</em></td>
  </tr>
</table>
</details>

<sub>Rendered from the app's own screens with sample data, so they match the current UI. The page inside the browser is not drawn in these renders.</sub>

</div>

> Independent, local-first MIT client — bring your own account or API key. Not affiliated with OpenCode, Anthropic, Google, or OpenAI. No AndCode backend relays your prompts or tokens. See [Legal & Third-Party Software](#legal--third-party-software).

---

## Table of Contents

- [About this fork](#about-this-fork)
- [Why AndCode?](#why-andcode)
- [Supported Agents](#supported-agents)
- [Features](#features)
- [Antigravity](#antigravity)
- [Codex](#codex)
- [Remote OpenCode](#remote-opencode)
- [Screens](#screens)
- [Quick Start](#quick-start)
- [Security](#security)
- [On-Device Runtime Details](#on-device-runtime-details)
- [Handoff (Runtime Switching Mid-Conversation)](#handoff-runtime-switching-mid-conversation)
- [Connecting to OpenCode Desktop](#connecting-to-opencode-desktop)
- [Building from Source](#building-from-source)
- [Documentation](#documentation)
- [Testing](#testing)
- [Contributing](#contributing)
- [Legal & Third-Party Software](#legal--third-party-software)
- [License](#license)

## Why AndCode?

| Capability | AndCode | Termux / SSH | Mobile Code Editors (e.g. Acode) |
|------------|:-------:|:------------:|:--------------------------------:|
| Touch-first native agent GUI (approvals, diffs, PR badges) | ✓ | — | — |
| One-tap setup for 4 official CLIs (OpenCode, Claude Code, Codex, Antigravity) | ✓ | Manual | Manual |
| Inline live preview card with auto-reload & agent-driven browser | ✓ | — | — |
| Mid-conversation handoff between phone & PC/Mac/Linux | ✓ | — | — |
| Built-in opt-in Android device control MCP (`and-code-android`) | ✓ | — | — |
| Cron scheduled prompts, voice/wake word & home widget | ✓ | Manual | — |

## Supported Agents

| Agent | On-Device | Remote PC | Status |
|-------|:---------:|:---------:|--------|
| [OpenCode](https://github.com/sst/opencode) | ✓ | ✓ | Stable |
| [Claude Code](https://github.com/anthropics/claude-code) | ✓ | — | Beta |
| [Google Antigravity](https://github.com/google-antigravity/antigravity-cli) | ✓ | — | Beta |
| [OpenAI Codex](https://github.com/openai/codex) | ✓ | — | Beta |

On-device agents run inside a Linux environment via PRoot. OpenCode, Claude Code, and Codex use Alpine Linux; Google Antigravity additionally installs a Debian Bookworm rootfs alongside Alpine, since the official `agy` binary links against glibc.

## Features

- **Native Android GUI** — Touch-first interface for coding agents; no CLI or terminal required for day-to-day use
- **On-device runtime** — Alpine Linux, Git, bash, curl, ripgrep, and coding agents auto-installed on your Android device via PRoot
- **Repository & workspace** — Open git repositories on-device, browse the file tree, and view files with syntax highlighting
- **Device files** — Grant all-files access and the whole phone (`/sdcard`, SD cards, USB drives) becomes browsable in the folder picker and reachable by the agent, opened in place instead of copied into the app
- **Git support** — Browse status and review diffs from the GUI (this fork adds a full Git panel, below)
- **Diff viewer** — Review code changes inline before accepting
- **Embedded terminal** — An interactive shell (real PTY) inside the on-device runtime: streamed output, stdin, Ctrl+C, colours, and it opens in the workspace you came from. Dev servers started in it (Vite, `python -m http.server`, …) show up as chips that open the page in the in-app browser. Full-screen programs such as `vim` are not supported yet
- **Inline live preview** — A loopback dev server or a static site from the workspace can be pinned inside the conversation as a live, interactive card (requested by the agent's `browser_preview` tool or a localhost link). It auto-reloads as files change, can be minimized to a floating button or cancelled, and expands to the full-screen Guest Browser. Only pages on the device are previewed in the chat
- **Agent-driven browser** — The agent can open a page in the Guest Browser or preview one in the chat, and, while **Let agents control this browser** is on (in the Guest Browser's ⋮ menu) and the browser is on screen, operate it for you: hand it to you to sign in (`browser_handoff`) and attach a photo from `/sdcard` (`browser_upload`). Password fields are refused
- **Pull request badges** — Pull requests opened in a chat stay pinned above the composer with their diff size and state (draft, open, conflict, merged, closed); tap to open them on GitHub
- **Tool approvals** — Approve or reject dangerous tool operations (this fork adds risk labels, rules and history, below)
- **Session management** — Create, resume, rename, and delete sessions
- **Scheduled tasks** — Run prompts automatically on a one-time or recurring (cron) schedule, with run history
- **Agent-managed settings** — Ask any agent to change AndCode's settings (theme, fonts, model picks, voice, auto-archive, ...) or to register an MCP server with all agents, via the built-in `and-code-settings` MCP server. Security-sensitive switches stay user-only
- **Agent watches** — Agents can wait for a pull request's checks, a merge, a review or comment, an Actions run, GitHub notifications, a URL, a workspace file or an `andcode-run` command through the built-in `and-code-watch` MCP server. AndCode does the checking in the background (pull request events arrive at once over GitHub Event Streams where GitHub has turned it on for the account) and posts a notification when it happens; the agent can ask for a follow-up message in its chat
- **Autopilot for pull requests** — After pushing a draft PR, an agent can hand it to AndCode, which waits for the checks, asks the agent to fix failures (a few times at most) and notifies you only when the PR is green or needs you. It never merges
- **Android device control MCP (opt-in)** — Enable the built-in `and-code-android` MCP server to let agents automate UI interactions (Accessibility), read notifications, or run wireless ADB dev/QA loops directly on-device (off by default)
- **Code navigation tools for every agent** — The built-in `and-code-files` MCP server gives every on-device agent the same read-only tools: a project map of files and their classes and functions, a file outline, find definition, find references, ripgrep search with globs and context, file finding by name, size or age, syntax checks for changed files (Python, JSON, TOML, XML, shell, JavaScript, merge-conflict markers) followed by whichever linters and type checkers are installed (ruff or flake8, shellcheck, ktlint, and tsc and pyright where the project configures them), ast-grep structural search, a call graph that answers what breaks if a function changes (callers by depth with a confidence for each, tests to run, and the same for uncommitted changes), and `files_lint`, which is not read-only, for the linters that run the project's own code (its own copies, eslint, mypy). The runtime ships `fd`, universal-ctags and tgrep, whose index speeds up searches in git projects of 5,000 files or more; ast-grep comes with the full development toolchain
- **Code navigation tools for every agent** — The built-in `and-code-files` MCP server gives every on-device agent the same read-only tools: a project map of files and their classes and functions, a file outline, find definition, find references, ripgrep search with globs and context, file finding by name, size or age, syntax checks for changed files (Python, JSON, TOML, XML, shell, JavaScript, merge-conflict markers), ast-grep structural search, and a call graph that answers what breaks if a function changes (callers by depth with a confidence for each, tests to run, and the same for uncommitted changes), plus a test runner that finds the project's test command (Gradle, pytest, Jest, Vitest, Go, Cargo), runs only the tests near the changed files in the background and returns just the failures with their file and line. Unlike the other tools, the test runner runs project code. The runtime ships `fd`, universal-ctags and tgrep, whose index speeds up searches in git projects of 5,000 files or more; ast-grep comes with the full development toolchain
- **Code navigation tools for every agent** — The built-in `and-code-files` MCP server gives every on-device agent the same tools: a project map of files and their classes and functions, a file outline, find definition, find references, ripgrep search with globs and context, file finding by name, size or age, syntax checks for changed files (Python, JSON, TOML, XML, shell, JavaScript, merge-conflict markers), ast-grep structural search, and a call graph that answers what breaks if a function changes (callers by depth with a confidence for each, tests to run, and the same for uncommitted changes), plus a test runner that finds the project's test command (Gradle, pytest, Jest, Vitest, Go, Cargo), runs only the tests near the changed files in the background and returns just the failures with their file and line. Unlike the other tools, the test runner runs project code. Agents can also edit through it: many edits across files in one call (matched even when whitespace or indentation is off), a unified diff placed by its text rather than its line numbers, an ast-grep rewrite, and a rename that follows the call graph across files; each writes all of its files or none and returns the diff, and the rewrite and rename show a preview first. The runtime ships `fd` and universal-ctags; ast-grep comes with the full development toolchain
- **Code navigation tools for every agent** — The built-in `and-code-files` MCP server gives every on-device agent the same read-only tools: a project map of files and their classes and functions, a file outline, find definition, find references, ripgrep search with globs and context, file finding by name, size or age, syntax checks for changed files (Python, JSON, TOML, XML, shell, JavaScript, merge-conflict markers), ast-grep structural search, and a call graph that answers what breaks if a function changes (callers by depth with a confidence for each, tests to run, and the same for uncommitted changes), and targeted reads of one function or class by name (with its doc comment and the imports it uses) or of many line ranges in one call. The runtime ships `fd`, universal-ctags and tgrep, whose index speeds up searches in git projects of 5,000 files or more; ast-grep comes with the full development toolchain
- **Code navigation tools for every agent** — The built-in `and-code-files` MCP server gives every on-device agent the same read-only tools: a project map of files and their classes and functions, a file outline, find definition, find references, ripgrep search with globs and context, file finding by name, size or age, syntax checks for changed files (Python, JSON, TOML, XML, shell, JavaScript, merge-conflict markers), ast-grep structural search, and a call graph that answers what breaks if a function changes (callers by depth with a confidence for each, tests to run, and the same for uncommitted changes), what implements an interface or overrides a method, and compact git diff, history and blame that cut lockfiles and generated files to one line. The runtime ships `fd`, universal-ctags and tgrep, whose index speeds up searches in git projects of 5,000 files or more; ast-grep comes with the full development toolchain
- **Code navigation tools for every agent** — The built-in `and-code-files` MCP server gives every on-device agent the same read-only tools: a project map of files and their classes and functions, a file outline, find definition, find references, ripgrep search with globs and context, file finding by name, size or age, syntax checks for changed files (Python, JSON, TOML, XML, shell, JavaScript, merge-conflict markers), ast-grep structural search, and a call graph that answers what breaks if a function changes (callers by depth with a confidence for each, tests to run, and the same for uncommitted changes). The runtime ships `fd`, universal-ctags and tgrep, whose index speeds up searches in git projects of 5,000 files or more; ast-grep comes with the full development toolchain
- **Checkpoints and one-tap undo** — The built-in `and-code-checkpoints` MCP server lets agents save the project's files before a risky change, see what changed since, and put all or some files back without touching the project's git; every restore can itself be undone. Under the latest reply that changed files, an Undo arrow puts them back to how they were before your message
- **Dependency and docs lookup for every agent** — The built-in `and-code-deps` MCP server's `deps_lookup` tool tells an agent a library's latest version, the known vulnerabilities (from OSV) in the version the project uses, and the part of that version's README that answers its question. It reads the version from the project's lockfiles and manifests (npm, Python, Gradle and Maven, Cargo, Go, Ruby, PHP, .NET and Dart), and `audit: true` checks all pinned dependencies at once
- **Dynamic models** — Models, providers, and agents fetched live from your connected agent instance
- **Real-time streaming** — SSE-based live responses, tool execution, and approval requests
- **Structured timeline** — Collapsible reasoning, tool calls, and command output
- **Repository profile that carries over between chats** — `files_repo_profile` tells an agent how to work in a repository in one call: languages, layout, instruction files, the build, test, lint and run commands its manifests and CI declare, entry points and notes saved in earlier chats (`files_repo_note`). It is kept on the device, rebuilt only when the repository changes, and keeps the symbol index warm, so a new chat skips re-discovering the project
- **Voice + Wake Word** — Push-to-talk with Android speech recognition + wake word detection
- **Text-to-speech** — Read responses aloud
- **Digital assistant** — Register as Android's default assistant (home gesture / corner swipe)
- **Home screen widget** — Fire off a prompt straight from the launcher without opening the app first
- **Secure storage** — Connection credentials encrypted with Android Keystore
- **Localized UI** — English, Japanese, Chinese (Simplified), Russian, Spanish, French, Portuguese (Brazil), Arabic, and Bengali, switchable from Settings

### Added in this fork

- **Guest Browser and DevTools** — Console (with a JavaScript prompt), Network (headers, payloads, waterfall, copy as cURL), Elements (tap-to-inspect, CSS rules, box model, edit attributes), Storage, Sources and Performance, docked under the page
- **Code editor** — Colours as you type for about 30 file types, line numbers that follow wrapped lines, auto-indent, a key bar above the keyboard, inline find & replace, go to line and text size
- **Git panel** — Branch with ahead/behind, fetch/pull/push, staged and unstaged changes, diffs, commit and amend, history, branches and stashes
- **Storage manager** — Breakdown of what AndCode uses, one-tap cleanup that never touches your projects or a running install, and a size-sorted folder browser
- **Usage** — Tokens and cost across every chat, with a day-by-day chart and breakdowns by model and agent
- **Changes card and review** — See which files an answer edited and leave line comments that go back to the agent as one message
- **Inbox** — Approvals, running chats and unread chats from every agent in one list, with Allow / Reject, Stop and Reply
- **Rewind** — Put an OpenCode chat and the files the agent changed back to how they were at any of your messages
- **Restore files to a message** — For on-device agents without their own checkpoints (Claude Code, Codex, Antigravity, OpenCode on the new API): put the project's files back to how they were before any of your messages, from snapshots the app keeps outside the folder (dependency and build folders, gitignored files and nested Git repositories are not snapshotted and stay as they are)
- **Artifacts** — Full-screen preview of what the agent made, and a list of the local servers it started
- **Servers that stay up** — `andcode-run` keeps the dev servers agents start alive after the turn, restarts a crash, and lists them under Settings → Processes. A server started in the terminal can be shared by link through a Cloudflare quick tunnel
- **Approvals** — A risk chip on each approval, for every agent that asks. For Claude Code: always-allow rules kept per project (or for every tool of one MCP server), blocked commands refused in every mode, reading, web or editing allowed by kind, and a history of decisions
- **Claude Code checks and guards** — A command it runs after each file edit or before finishing a turn, with failures sent back to fix; a switch keeping its Write, Edit and NotebookEdit tools inside the project (shell commands, MCP tools and hooks can still write elsewhere); a context window breakdown from the meter; retries, compaction and model fallback shown in the chat
- **Stays live** — After you have been away for a few seconds, the chat reconnects as soon as you come back and catches up on anything it missed, so you no longer need to reopen the session to see a reply
- **Markdown in messages** — Answers and your own messages render CommonMark with GitHub tables, task lists, strikethrough and footnotes: nested lists, quotes holding lists and code, aligned table columns, reference links
- **Search and organise** — Search inside every chat's messages, find in a chat, pin and rename chats, archive and really delete them
- **Composer** — `@` to mention a project file, a full-screen editor for long messages, and, with Send behavior set to Queue, prompts sent during a reply held with Send now, Edit and Remove
- **Saved prompts** — `/name` commands with `$ARGUMENTS` and `$1`, `$2` placeholders
- **Live run notification** — One ongoing notification with the current step and **Stop**, and **Reply** from the shade
- **Run settings sheet** — Agent or permission mode, thinking level, fast mode and system prompt preset in one place
- **App lock** — Ask for the phone's fingerprint, face or screen lock to open the app, and optionally before each message
- **Run schedules from other apps** — Tasker and other apps can run a schedule with a token you create
- **Usage estimates** — List-price estimates for turns a plan reports as free, from an auto-updating price catalog
- **GitHub token sign-in** — Use a personal access token when the build has no OAuth client ID

## Antigravity

Google Antigravity (`agy`) runs on-device inside the same PRoot environment. Unlike OpenCode and Claude Code which run in Alpine Linux, Antigravity uses a Debian Bookworm rootfs for glibc compatibility with the official CLI binary.

- **OAuth sign-in** — Authenticate via the browser URL + one-time code flow; credentials are stored only in the Linux rootfs (`~/.gemini`), never in Android preferences
- **Model selection** — Live model catalog fetched from the signed-in `agy` instance (Gemini, Claude, GPT-OSS variants)
- **Permission modes** — Three-tier control: Plan, Accept Edits, and Full Access (`--dangerously-skip-permissions`)
- **MCP servers** — Read/write `~/.gemini/config/mcp_config.json` directly, matching the official CLI's config format
- **Sandbox launcher** — PTY-based process with explicit terminal geometry; `AGY_CLI_DISABLE_AUTO_UPDATE=1` keeps updates app-controlled

## Codex

OpenAI's Codex CLI runs on-device inside the same Alpine/PRoot sandbox as OpenCode and Claude Code, talking to the app over its `app-server` JSON-RPC protocol.

- **Sign-in** — ChatGPT account (browser flow) or an OpenAI API key, through the same sign-in dialog as other providers
- **MCP servers** — Managed with the official `codex mcp` subcommand, so the app never edits `~/.codex/config.toml` by hand
- **Image generation** — Images from the built-in `image_gen` tool are shown inline in the chat
- **Setup** — Installable from the setup guide or Settings → Agents → Codex; no separate rootfs, since Codex's musl-linked binary runs directly in the shared Alpine environment

See [docs/CODEX.md](docs/CODEX.md) for implementation details.

## Remote OpenCode

In addition to on-device agents, AndCode can connect to OpenCode running on your PC/Mac/Linux as an additional feature:

- **Remote connection** — Connect over LAN or Tailscale
- **Runtime switching** — Seamlessly switch between local and remote execution, even mid-conversation (handoff)
- **Discovery** — Find PCs via QR code or mDNS (zero-config LAN discovery)

## Screens

| Screen | Description |
|--------|-------------|
| Chat | Home screen and conversation view — recent sessions, collapsible reasoning/tools, voice input, model switching, approvals, handoff |
| Workspaces | Local runtime setup, PC connections, working folders, file browser, code viewer, embedded terminal |
| Inbox | What is waiting on you across every agent: approvals, running chats and chats that finished unread |
| Schedules | Create, edit, enable/disable, and review the run history of one-time or recurring (cron) prompts |
| Usage | Tokens and cost across every chat, by day, model and agent (Drawer → Usage) |
| Git | Source control for a workspace: changes, commits, history, branches and stashes (from the file explorer's top bar) |
| Browser | The pages your agent serves, with DevTools (Settings → Guest Browser, or a local server under Artifacts) |
| Settings | Agents & providers, GitHub, MCP servers, model visibility, voice/TTS, digital assistant, language, and Storage |

## Quick Start

### Option A: On-Device (no PC needed)

1. Install the APK: this fork's from its [Releases](https://github.com/Demonic1594/and-code/releases/latest), or upstream's from [its releases](https://github.com/yuga-hashimoto/and-code/releases/latest)
2. Open the app → tap **Workspaces** → **This Android device** → **Set up on this device**
3. Wait for the runtime to download and install (~2 min on a good connection)
4. Select your coding agent and start chatting

### Option B: Remote PC

1. Start OpenCode on your PC:

```bash
OPENCODE_SERVER_PASSWORD='your-strong-password' \
  opencode serve --hostname 0.0.0.0 --port 4096 --mdns
```

2. Install the APK on your Android device
3. Open the app → **Workspaces** → **Add connection**
4. Enter your PC's IP (or use **LAN search** / **QR code** for auto-discovery)

```text
Name:     Mac mini
URL:      http://192.168.1.10:4096
Username: opencode
Password: your-strong-password
```

> Tailscale works too: `http://100.x.y.z:4096` or `http://your-mac.tailnet-name.ts.net:4096`

### QR Code Setup

Generate a QR code on your PC:

```bash
npx qrcode "opencode://connect?name=Mac%20mini&url=http%3A%2F%2F192.168.1.10%3A4096&username=opencode&password=your-password&insecure=true"
```

Then scan it from **Workspaces** → **Add via QR** in the app.

## Security

- **Never** expose port 4096 directly to the internet
- Use LAN or Tailscale for connectivity
- Use an HTTPS reverse proxy on public networks
- The app never auto-approves dangerous operations
- Plaintext HTTP on LAN requires explicit per-connection opt-in
- PRoot is a compatibility runtime, not a full security sandbox. Full-access / bypass-permissions modes let the official CLI run commands and edit files without asking; the app warns before you turn one on, but you should still back up important files and only point an agent at repositories, prompts, and MCP servers you trust
- QR codes generated for the `opencode://connect` flow can embed a plaintext connection password — only scan codes from a source you trust, and treat a printed/displayed QR code the same as sharing that password

## On-Device Runtime Details

The setup process (triggered from Workspaces):

1. Verifies the native PRoot runner bundled in the APK
2. Downloads Alpine Linux minirootfs from the official CDN
3. Downloads the agent binary from GitHub Releases
4. Validates SHA-256 checksums for both
5. Extracts to a private app directory
6. Installs Git, bash, curl, ripgrep, and CA certificates inside Alpine
7. Starts the agent server on `127.0.0.1:4097` (`4098` in the fork's build, so it does not collide with an upstream install)
8. Switches the app to the local runtime

Pinned versions (updatable via app releases without agent changes; see [`local-runtime-manifest.json`](app/src/main/assets/local-runtime-manifest.json)):

- Alpine Linux 3.24.1
- OpenCode 1.19.6
- Google Antigravity CLI 1.5.27 (Debian Bookworm rootfs)
- Architectures: arm64-v8a, x86_64

## Handoff (Runtime Switching Mid-Conversation)

From the chat header menu → **Continue on another runtime** — the app generates a conversation summary prompt and sends it to the selected runtime, letting you pick up where you left off (e.g., start on-device while commuting, continue on your PC at home).

## Connecting to OpenCode Desktop

Add server config to `~/.config/opencode/opencode.json`:

```json
{
  "server": {
    "port": 4096,
    "hostname": "0.0.0.0",
    "mdns": true
  }
}
```

Restart the desktop app, then discover it from the Android app via **LAN search**.

## Building from Source

Requirements: JDK 17, Android SDK, Python 3, network access (first build only)

```bash
./gradlew detekt spotlessCheck :app:lintGithubDebug :app:testGithubDebugUnitTest :app:assembleGithubDebug :app:assembleGithubRelease
```

Output APKs:

```text
app/build/outputs/apk/github/debug/app-github-debug.apk
app/build/outputs/apk/github/release/app-github-release-unsigned.apk
```

Install to device:

```bash
adb install -r app/build/outputs/apk/github/debug/app-github-debug.apk
```

## Documentation

- [On-Device Runtime Design](docs/LOCAL_RUNTIME.md)
- [Antigravity Local Runtime](docs/ANTIGRAVITY.md)
- [Antigravity Agent Parity Design](docs/superpowers/specs/2026-07-27-antigravity-agent-parity-design.md)
- [Claude Code Local Runtime](docs/CLAUDE_CODE.md)
- [Codex Local Runtime](docs/CODEX.md)
- [CI Guide](docs/CI.md)
- [Release Guide](docs/RELEASE.md)
- [Translation Guide](docs/TRANSLATION.md)
- [Device Validation Matrix](docs/device-matrix.md)
- [Fork Notes (debug build, upstream sync)](docs/FORK.md)
- [Fork Features (what this fork adds, and where to find it)](docs/FEATURES.md)
- [Fork Roadmap (planned work, in order)](docs/ROADMAP.md)
- [Token Efficiency](docs/TOKEN_EFFICIENCY.md)
- [Agentic Coding Landscape (25 tools surveyed)](docs/AGENTIC_CODING_LANDSCAPE.md)

## Testing

This project is tested with BrowserStack.

## Contributing

Contributions are welcome — code, bug reports, device compatibility reports, and translations! Join [GitHub Discussions](https://github.com/yuga-hashimoto/and-code/discussions) to share workflows or ask questions, see [CONTRIBUTING.md](CONTRIBUTING.md) for setup and workflow, and check [docs/TRANSLATION.md](docs/TRANSLATION.md) if you'd like to help translate the app.

## Legal & Third-Party Software

- **Not affiliated.** AndCode is an independent project. It is not affiliated with, endorsed by, sponsored by, or officially supported by OpenCode, Anthropic, Google, or OpenAI.
- **Official CLIs run on-device.** OpenCode, Claude Code, Google Antigravity, and OpenAI Codex are the official, unmodified binaries from their respective projects, downloaded from their official distribution channels and executed inside the PRoot Linux environment on your device (or, for OpenCode, on your own PC/Mac/Linux machine). AndCode does not fork, patch, or re-implement their agent logic.
- **You bring your own account or API access.** AndCode does not sell, resell, or otherwise provide Claude, Antigravity, Codex, OpenCode-model, or GitHub access. You authenticate with your own account or provider configuration, subject to that provider's current terms of service.
- **AndCode does not relay prompts or tokens through its own servers.** There is no AndCode backend that prompts, files, or OAuth tokens pass through. Requests go directly from the on-device CLI (or your PC's OpenCode server) to the provider you configured. See [docs/AUTHENTICATION_AND_DATA_FLOW.md](docs/AUTHENTICATION_AND_DATA_FLOW.md).
- **OAuth tokens are not reused across tools.** Claude Code, Antigravity, and Codex each keep their own OAuth credentials inside the Linux/Debian rootfs the way their official CLI normally would; AndCode never copies them into Android app settings, another agent's credential store, or an external service.
- **See also:** [PRIVACY.md](PRIVACY.md), [TERMS.md](TERMS.md), [THIRD_PARTY_SERVICES.md](THIRD_PARTY_SERVICES.md), [TRADEMARKS.md](TRADEMARKS.md), and [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) (OSS licenses for bundled runtime components and dependencies). All of these are also reachable offline from **Settings → Legal & Privacy** in the app.

Runtime generation reuses generic Termux package resolution/extraction logic redesigned for coding agents, inspired by the MIT-licensed Hermes Agent Android implementation. See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) for the full list of bundled third-party components and their licenses.

## License

The **AndCode source code** in this repository is [MIT licensed](LICENSE). That license covers AndCode's own Kotlin/Android code only — it does **not** extend to the third-party CLIs, runtimes, or packages AndCode installs or launches (Claude Code, Google Antigravity, OpenAI Codex, OpenCode, PRoot, Alpine/Debian packages, and others), each of which is distributed under its own upstream license. See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) and [TRADEMARKS.md](TRADEMARKS.md).
