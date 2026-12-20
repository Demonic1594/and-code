<div align="center">

<img src="fastlane/metadata/android/en-US/images/icon.png" width="96" alt="AndCode app icon">

# AndCode

**AI coding agents on your Android phone.**

Run Claude Code, OpenAI Codex, OpenCode and Google Antigravity on the phone itself, through a native,
touch-first app. No computer and no terminal needed.

<p>
  <a href="https://github.com/Demonic1594/and-code/releases/latest"><img src="https://img.shields.io/github/v/release/Demonic1594/and-code?label=release" alt="Latest release" /></a>
  <a href="https://github.com/Demonic1594/and-code/actions/workflows/android.yml"><img src="https://github.com/Demonic1594/and-code/actions/workflows/android.yml/badge.svg" alt="CI" /></a>
  <img src="https://img.shields.io/badge/Android-8.0%2B-3DDC84?logo=android&amp;logoColor=white" alt="Android 8.0 or later" />
  <a href="LICENSE"><img src="https://img.shields.io/github/license/Demonic1594/and-code" alt="License: MIT" /></a>
  <a href="https://github.com/yuga-hashimoto/and-code"><img src="https://img.shields.io/badge/fork%20of-yuga--hashimoto%2Fand--code-blue" alt="Fork of yuga-hashimoto/and-code" /></a>
  <a href="https://snyk.io/test/github/Demonic1594/and-code"><img src="https://snyk.io/test/github/Demonic1594/and-code/badge.svg" alt="Known vulnerabilities" /></a>
</p>

[**Download**](https://github.com/Demonic1594/and-code/releases/latest) ·
[Features](#features) ·
[Getting started](#getting-started) ·
[Documentation](#documentation) ·
[Report a problem](https://github.com/Demonic1594/and-code/issues)

[English](README.md) | [日本語](README.ja.md) | [简体中文](README.zh-CN.md) | [Español](README.es.md) | [Français](README.fr.md) | [Português (Brasil)](README.pt-BR.md) | [Русский](README.ru.md) | [العربية](README.ar.md) | [বাংলা](README.bn.md) | [فارسی](README.fa.md) | [Türkçe](README.tr.md)

<sub>The translations other than Japanese come from upstream and do not cover this fork's additions.</sub>

<br>

<table>
  <tr>
    <td align="center"><img src="screenshots/fork-chat.jpg" width="170" alt="A chat where the agent fixed a bug, with the changes card under its answer"><br><sub>Chat</sub></td>
    <td align="center"><img src="screenshots/fork-review.jpg" width="170" alt="Diff review with line-numbered changes to comment on"><br><sub>Review changes</sub></td>
    <td align="center"><img src="screenshots/fork-devtools-console.jpg" width="170" alt="In-app browser with the DevTools Console showing logs, a warning, an error and a JavaScript prompt"><br><sub>Browser and DevTools</sub></td>
    <td align="center"><img src="screenshots/fork-git.jpg" width="170" alt="Source control screen with ahead/behind counts, a commit box and staged and unstaged files"><br><sub>Git</sub></td>
  </tr>
</table>

</div>

> [!NOTE]
> AndCode is an independent, local-first MIT client. You use your own account or API key, and no
> AndCode server relays your prompts, files or tokens. It is not affiliated with Anthropic, OpenAI,
> Google or OpenCode. See [Legal and third-party software](#legal-and-third-party-software).

## Contents

- [Overview](#overview)
- [Supported agents](#supported-agents)
- [Features](#features)
- [Screenshots](#screenshots)
- [Getting started](#getting-started)
- [Agent notes](#agent-notes)
- [How the on-device runtime works](#how-the-on-device-runtime-works)
- [Security and privacy](#security-and-privacy)
- [Building from source](#building-from-source)
- [Documentation](#documentation)
- [About this fork](#about-this-fork)
- [Contributing](#contributing)
- [Legal and third-party software](#legal-and-third-party-software)
- [License](#license)

## Overview

AndCode turns an Android phone into a complete workstation for AI coding agents. It installs a small
Linux environment on the device (Alpine Linux run through PRoot, plus Debian for Antigravity),
downloads the official agent CLIs from their own release channels, and wraps them in a native Kotlin
and Jetpack Compose interface built for touch: chats, approvals, diffs, files, Git, a browser for the
pages your agent builds, and a set of tools that help agents work well on a phone.

It can also connect to OpenCode running on your computer, over your local network or Tailscale, and
move a conversation between the phone and the computer.

| | AndCode | Termux / SSH | Mobile code editors (e.g. Acode) |
|---|:---:|:---:|:---:|
| Touch-first agent interface (approvals, diffs, PR badges) | ✓ | — | — |
| One-tap setup for four official agent CLIs | ✓ | Manual | Manual |
| Live preview card and an agent-driven browser | ✓ | — | — |
| Move a conversation between phone and computer | ✓ | — | — |
| Built-in tools for agents (code navigation, tests, browser, checkpoints) | ✓ | — | — |
| Scheduled agent prompts, voice input, a wake word and a home screen widget | ✓ | Manual | — |

## Supported agents

| Agent | On the phone | On a computer | Sign-in | Status |
|-------|:------------:|:-------------:|---------|--------|
| [OpenCode](https://github.com/sst/opencode) | ✓ | ✓ | Your providers and API keys, local models through Ollama or LM Studio | Stable |
| [Claude Code](https://github.com/anthropics/claude-code) | ✓ | — | Claude account (browser sign-in) | Beta |
| [OpenAI Codex](https://github.com/openai/codex) | ✓ | — | ChatGPT account or OpenAI API key | Beta |
| [Google Antigravity](https://github.com/google-antigravity/antigravity-cli) | ✓ | — | Google account (browser sign-in) | Beta |

Every agent is the official, unmodified CLI. OpenCode, Claude Code and Codex share the Alpine
environment; Antigravity runs in a Debian environment beside it, because its binary needs glibc.

## Features

A short tour of what AndCode does. [docs/FEATURES.md](docs/FEATURES.md) describes each of this fork's
features in full: where to find it and exactly how it behaves.

### Chat

- **Live, structured replies.** Answers stream in with collapsible reasoning, tool calls and command
  output. Long chats open on their newest turns and load older ones as you scroll.
- **Talk to a running turn.** Steer it with a new message (Claude Code, Codex, OpenCode on its newer
  protocol), hold prompts until it ends with **Send now**, **Edit** and **Remove**, or ask a `/btw`
  side question that does not interrupt it (Claude Code, Codex, the on-device OpenCode).
- **Share the tools.** `uv` and `uvx` are installed in the Linux environment and its agents share one
  package cache: a tool installed for good is on every agent's PATH there, and agents run a one-off
  with `uvx` rather than build a private virtual environment under `/tmp`.
- **Act on any reply.** An action row under each answer copies, retries, reads aloud, shares, quotes
  or shows details; the same actions open from the text selection toolbar. Edit and resend a
  message, or delete it and everything after it.
- **Write prompts faster.** `@` to mention a project file, saved prompts as `/commands` with
  arguments (kept on the phone or as files in the project), a full-screen editor, voice input,
  pasted or picked images and files, and a GitHub issue link that becomes the task.
- **Full Markdown.** Answers and your own messages render tables, task lists, footnotes, nested
  lists and code blocks with a copy button.
- **Organise and find.** Rename, pin, archive or really delete chats, see them grouped by project,
  search the messages of every chat, and find text inside one.
- **Share the whole chat.** Share or copy a chat as Markdown, let the agent read its own transcript,
  or attach it to a message. You can edit the copy that gets shared without changing the chat.
- **Run settings in one sheet.** Model and runtime picker with favourites, a thinking level
  each chat keeps for itself and that is remembered per model, permission mode, fast mode,
  Ultracode and system prompt presets.
- **Inbox.** Approvals, running chats and unread replies from every agent in one list, with Allow,
  Reject, Stop and Reply.

### Review, undo and approvals

- **See what changed.** A changes card under each answer that edited files opens a full diff review;
  comments you leave on lines go back to the agent as one message.
- **Undo safely.** One tap undoes the latest reply's file changes. Files can go back to how they were
  before any of your messages, chats with OpenCode on a computer can rewind, and agents can save and
  restore their own checkpoints, all without touching the project's git history.
- **Approvals you can tune.** Every approval shows the call's risk. For Claude Code: always-allow
  rules per project or per MCP server, blocked commands, allowing reading, web or editing by kind, a
  history of decisions, a switch keeping file edits inside the project, and checks it runs after each
  edit or before it finishes.
- **Paths outside the workspace.** AndCode's own tools reach paths outside `/workspace` only when you
  allow the call, or under allow and deny rules you set.
- **Know the context.** A breakdown of what fills the context window (Claude Code, Codex), with
  **Compact now** for Codex, and retries, compaction and model fallback shown in the chat.

### Code and projects

- **Workspaces.** Open folders in the on-device environment or, with all-files access, anywhere on
  the phone's storage, SD cards and USB drives included.
- **Code editor.** Syntax colours for about 30 file types, a key bar above the keyboard, find and
  replace with regular expressions, go to line and a status bar.
- **Git panel.** Stage, discard, commit (Claude Code can write the message for you), amend, pull,
  push, branches, stashes, history and diffs.
- **GitHub account.** Connect it with a personal access token, or in one tap in builds that include
  a GitHub OAuth app ([docs/FORK.md](docs/FORK.md)); git, pull requests, issue links and the agents'
  pull request watches then use it.
- **Terminal.** An interactive shell in the on-device environment; servers started in it appear as
  chips that open in the browser, and can be shared by link through a Cloudflare quick tunnel.
- **Worktree per chat.** Start a chat in its own git worktree, so several chats can work on one
  project at once, on the phone or on a remote OpenCode server.
- **Tools panel.** Branch and ahead/behind, uncommitted changes, running servers and processes,
  context use and cost for the open chat, in one side panel.
- **Servers that stay up.** Dev servers an agent starts keep running after the turn, restart after a
  crash, and are managed from the **Processes** screen.
- **Pull request badges.** Pull requests opened in a chat stay above the composer with their state
  and diff size.

### Browser and previews

- **Guest Browser with DevTools.** Console with a JavaScript prompt, Network with headers, payloads
  and a waterfall, Elements with tap-to-inspect, Storage, Sources and Performance, plus desktop
  mode, find in page and zoom.
- **Inline live preview.** A local dev server can be pinned inside the chat as a live card that
  reloads as files change.
- **Artifacts.** Pages, drawings, documents and pictures the agent made open in a full-screen preview,
  next to the local servers it started.
- **A browser agents can drive.** Agents open pages in the visible browser or in a hidden one that
  never takes your screen, then read, click, type, fill forms and inspect requests and elements; one
  call checks a page for errors. They hand the page to you when you need to sign in, and
  password fields are always refused.

### Built-in tools for every agent

Every agent on the phone gets the same eleven built-in MCP servers, each named `and-code-<name>`.
Claude Code loads the most-used tools from the start and does not ask before the ones that only read.

| Server | What it gives agents |
|--------|----------------------|
| `files` | Project map, outlines, find definition and references, fast indexed search, call graph and impact analysis, targeted reads, compact git diff, history and blame, syntax checks and linters, a test runner that returns only failures, multi-file edits, patches, structural rewrites and renames, and a repository profile that carries over between chats. Language servers are an optional extra. |
| `run` | Long-running processes with readiness checks and logs, a shell per chat that keeps its folder and variables, and an environment check |
| `browser` | The browser tools described above |
| `checkpoints` | Save, compare and restore the project's files without touching its git history |
| `deps` | A dependency's latest version, known vulnerabilities (OSV) and the README for the version in use |
| `watch` | Wait for pull request checks, merges, reviews, Actions runs, URLs or files, and keep working on a draft pull request in the background until its checks pass (it never merges) |
| `chat` | Send you a message mid-turn without ending the turn |
| `sessions` | List, read and message your other chats (opt-in, with approval per chat) |
| `schedule` | Create and change scheduled prompts (you are notified) |
| `settings` | Change AndCode's settings and register MCP servers for every agent |
| `android` | Android device control (opt-in): UI automation, notifications, and over Wireless Debugging, app install, launch, logs, tests, performance, startup time and debug-app databases |

### Automation and notifications

- **Scheduled prompts.** One-time or recurring (cron) runs, with templates and run history. Tasker
  and other apps can start a schedule with a token you create.
- **Act from the notification shade.** A live notification shows the running step with **Stop**;
  reply to a finished chat, approve a tool call or answer an agent's question without opening the app.
- **Agent watches and autopilot.** Agents can wait for events in the background and pick the work
  up again when they happen.
- **Floating todo card** (opt-in). Keeps the running chat's task list over other apps.

### Phone integration

- **Voice.** Push-to-talk, a wake word, and replies read aloud.
- **Everywhere on the phone.** Default digital assistant, a home screen widget, a Quick Settings tile
  and app shortcuts for pinned chats.
- **Android device control** (opt-in). Agents automate apps through Accessibility, read the phone's
  notifications, and use Wireless Debugging, which has its own pairing screen. On Android 11 and later,
  the apps an agent opens can run on an invisible display while you keep using yours.

### The app

- **Usage.** Tokens and cost across every chat, by day, model and agent, with list-price estimates
  for plans that report a turn's cost as zero.
- **Storage manager.** What AndCode uses, one-tap cleanup that never touches your projects, and a
  folder browser sorted by size.
- **Privacy.** An app lock behind the phone's fingerprint, face or screen lock, and credentials kept
  in Android Keystore.
- **Settings in clear sections**, with a diagnostics sheet that sends a report to the developer only
  when you tap **Send to developer**, and the legal documents, licenses and dependency list
  available offline.
- **Look and feel.** Material You colours, JetBrains Mono for code, haptic feedback, and ten
  languages: English, Japanese, Simplified Chinese, Spanish, French, Brazilian Portuguese, Russian,
  Arabic, Bengali and Persian.

## Screenshots

<details>
<summary><strong>View all 15 screenshots</strong></summary>
<br>
<table>
  <tr>
    <td align="center"><img src="screenshots/fork-chat.jpg" width="180" alt="A chat where the agent fixed a bug, with the changes card under its answer"><br><em>Chat and changes card</em></td>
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
    <td align="center"><img src="screenshots/fork-model-picker.jpg" width="180" alt="Model and runtime picker with searchable favorite models"><br><em>Model and runtime picker</em></td>
    <td align="center"><img src="screenshots/fork-schedules.jpg" width="180" alt="Scheduled prompts with daily and weekly runs"><br><em>Schedules</em></td>
    <td align="center"><img src="screenshots/fork-settings.jpg" width="180" alt="Settings grouped in cards with icon tiles"><br><em>Settings</em></td>
  </tr>
</table>

<sub>Rendered from the app's own screens with sample data, so they match the current interface. The
page inside the browser is not drawn in these renders.</sub>
</details>

## Getting started

### Requirements

- Android 8.0 (API 26) or later, on a 64-bit ARM (`arm64-v8a`) or `x86_64` device
- Free storage for the Linux environment and the agents you install. The optional language servers
  add about 0.8 GB (1.4 GB without the development toolchain), and Antigravity adds a Debian
  environment of its own.
- An internet connection for setup, and an account or API key for the agent you want to use

### Install

1. Download `andcode-<tag>.apk` (for example `andcode-v1.2.50.apk`) from the
   [latest release](https://github.com/Demonic1594/and-code/releases/latest).
   Its `.sha256` file lets you check the download.
2. Open the APK on the phone and allow installing from that source when Android asks.

> [!IMPORTANT]
> Releases from v1.2.50 on are signed with this fork's own key and install as
> `com.amatsuhara.andcode`. They do not update **AndCode LH** (v1.2.29 and earlier), which is a
> separate app, and Android refuses to install over a debug build of the same package until that
> build is uninstalled, which removes its data. See [docs/FORK.md](docs/FORK.md).

### Run agents on the phone

1. Open AndCode and tap **Start setup on Android**.
2. AndCode downloads and checks the Linux environment and the agent (about two minutes on a good
   connection). You can also include the complete development toolchain.
3. Connect a provider or sign in to the agent, then start a chat.

More agents, the language servers and the development tools can be added later from
**Settings → Local runtime**.

### Connect to OpenCode on a computer

1. Start OpenCode on your computer:

   ```bash
   OPENCODE_SERVER_PASSWORD='<choose-a-password>' \
     opencode serve --hostname 0.0.0.0 --port 4096 --mdns
   ```

2. In AndCode, tap **Connect to a PC or Mac**, or **Workspaces → Add connection** later on.
3. Tap **Discover on LAN**, enter the address yourself, or scan a QR code, then enter the password.
   For example:

   ```text
   Name:     Mac mini
   URL:      http://192.168.1.10:4096
   Username: opencode
   Password: <the password you chose>
   ```

Tailscale addresses work too, such as `http://100.x.y.z:4096` or
`http://your-mac.tailnet-name.ts.net:4096`.

<details>
<summary>Connect with a QR code</summary>

Generate a code on the computer:

```bash
npx qrcode "opencode://connect?name=Mac%20mini&url=http%3A%2F%2F192.168.1.10%3A4096&username=opencode&password=<your-password>&insecure=true"
```

Then scan it from **Workspaces → Add via QR**. The code holds the password in plain text, so treat
it like the password itself.
</details>

<details>
<summary>Use the OpenCode desktop app</summary>

Add the server settings to `~/.config/opencode/opencode.json` and restart the app:

```json
{
  "server": {
    "port": 4096,
    "hostname": "0.0.0.0",
    "mdns": true
  }
}
```

It then shows up under **Discover on LAN**.
</details>

### Move a conversation between phone and computer

Pick another agent in the model and runtime picker during a chat. The screen stays on the same
conversation, and your next message carries its transcript to the agent you picked, so you can start
on the phone and carry on at your desk, or the other way round. Error cards for rate limits, region
locks and sign-in failures offer the same switch, and the carried transcript is kept when you reopen
the chat from the drawer.

## Agent notes

<details>
<summary><strong>Claude Code</strong></summary>

- Signs in through the browser; its credentials stay in Claude Code's own store inside the Linux
  environment.
- Gets the most of AndCode's approval controls: per-project rules, blocked commands, allowing by kind,
  history, checks after edits and a switch keeping file edits inside the project.
- Ultracode, the context window breakdown, side questions (`/btw`), steering and pictures returned by
  tools are supported.

See [docs/CLAUDE_CODE.md](docs/CLAUDE_CODE.md).
</details>

<details>
<summary><strong>OpenAI Codex</strong></summary>

- Runs in the shared Alpine environment and talks to the app over its `app-server` JSON-RPC protocol.
- Signs in with a ChatGPT account (browser flow) or an OpenAI API key.
- MCP servers are managed with the official `codex mcp` command, so `~/.codex/config.toml` is never
  edited by hand.
- Images from its `image_gen` tool show in the chat; its context meter, **Compact now**, `/btw` and
  question cards are supported.

See [docs/CODEX.md](docs/CODEX.md).
</details>

<details>
<summary><strong>Google Antigravity</strong></summary>

- Runs in a Debian Bookworm environment beside Alpine, because the official `agy` binary needs glibc.
- Signs in through the browser with a one-time code; credentials stay in the Linux environment
  (`~/.gemini`), never in Android settings.
- Live model catalogue, three permission modes (Plan only, Accept edits, Full access), and MCP servers in
  the official `~/.gemini/config/mcp_config.json` format.

See [docs/ANTIGRAVITY.md](docs/ANTIGRAVITY.md).
</details>

<details>
<summary><strong>OpenCode</strong></summary>

- On the phone it runs over the Agent Client Protocol (ACP): AndCode starts it when needed and talks
  to it directly, with no server kept running. A short-lived `opencode serve` starts only for provider
  sign-in and a few other operations. Rewinding a chat and steering a running turn are not available
  on ACP yet. A `/btw` side question is answered on a fork of the chat, deleted after.
- On a computer it runs as `opencode serve`, reached over your local network or Tailscale.
- Any provider OpenCode supports, with presets for local models in Ollama and LM Studio.

See [docs/LOCAL_RUNTIME.md](docs/LOCAL_RUNTIME.md) and [docs/ACP.md](docs/ACP.md).
</details>

## How the on-device runtime works

Setup, started from the first-run guide or **Settings → Local runtime**:

1. Verifies the PRoot runner bundled in the APK.
2. Downloads the Alpine Linux minirootfs and the agent from their official sources, and checks their
   SHA-256 checksums.
3. Extracts them into the app's private storage.
4. Installs Git, bash, curl, ripgrep, fd, universal-ctags and CA certificates inside Alpine, adds
   tgrep, uv and the syntax tree packages, and installs the complete development toolchain if you chose it.
5. Starts agents on demand, each talking to the app over its own protocol, and switches the app to the
   local runtime.

Pinned versions, updated with app releases (see
[`local-runtime-manifest.json`](app/src/main/assets/local-runtime-manifest.json) and
[`AntigravityManifest.kt`](app/src/main/java/com/yugahashimoto/andcode/runtime/local/AntigravityManifest.kt)):

| Component | Version |
|-----------|---------|
| Alpine Linux | 3.24.1 |
| OpenCode | 1.19.6 |
| Google Antigravity CLI | 1.5.27 (Debian Bookworm) |
| Architectures | arm64-v8a, x86_64 |

PRoot is a compatibility layer, not a security sandbox: the agents run as AndCode's own Android user
and can reach what the app can. Details are in [docs/LOCAL_RUNTIME.md](docs/LOCAL_RUNTIME.md).

## Security and privacy

- No AndCode server relays your prompts, files or tokens. Requests go straight from the agent to the
  provider you configured, and each agent keeps its own sign-in inside the Linux environment.
- Connection credentials are encrypted with Android Keystore.
- The app never approves risky operations on its own. Full-access modes let an agent run commands
  and edit files without asking, and the app warns before you turn one on.
- Point agents only at repositories, prompts and MCP servers you trust, and keep backups of important
  files.
- Never expose an OpenCode server's port to the internet. Use your local network or Tailscale, and an
  HTTPS reverse proxy on public networks; plain HTTP on a LAN needs an explicit opt-in per connection.
- Diagnostics are sent only when you tap **Send to developer**. Anonymous usage analytics and crash
  reports stay off unless you turn them on in **Settings → Privacy**.

To report a vulnerability, see [SECURITY.md](SECURITY.md).

## Building from source

Requirements: JDK 17, the Android SDK, Python 3, and network access for the first build.

```bash
./gradlew detekt spotlessCheck :app:lintGithubDebug :app:testGithubDebugUnitTest :app:assembleGithubDebug
adb install -r app/build/outputs/apk/github/debug/app-github-debug.apk
```

The debug build installs as `com.amatsuhara.andcode` and is signed with your debug key. Signed
releases are built by the **Fork release** workflow; [docs/FORK.md](docs/FORK.md) explains how.

## Documentation

| Topic | Document |
|-------|----------|
| Every fork feature, where to find it and how it behaves | [docs/FEATURES.md](docs/FEATURES.md) |
| On-device runtime design | [docs/LOCAL_RUNTIME.md](docs/LOCAL_RUNTIME.md) |
| Claude Code, Codex, Antigravity | [docs/CLAUDE_CODE.md](docs/CLAUDE_CODE.md) · [docs/CODEX.md](docs/CODEX.md) · [docs/ANTIGRAVITY.md](docs/ANTIGRAVITY.md) |
| Agent Client Protocol support | [docs/ACP.md](docs/ACP.md) |
| Agent display for apps an agent opens | [docs/AGENT_DISPLAY.md](docs/AGENT_DISPLAY.md) |
| Authentication and data flow | [docs/AUTHENTICATION_AND_DATA_FLOW.md](docs/AUTHENTICATION_AND_DATA_FLOW.md) |
| Token efficiency | [docs/TOKEN_EFFICIENCY.md](docs/TOKEN_EFFICIENCY.md) |
| Fork notes: builds, releases and upstream syncs | [docs/FORK.md](docs/FORK.md) |
| Roadmap | [docs/ROADMAP.md](docs/ROADMAP.md) |
| CI, releases and device validation | [docs/CI.md](docs/CI.md) · [docs/RELEASE.md](docs/RELEASE.md) · [docs/device-matrix.md](docs/device-matrix.md) |
| Translating the app | [docs/TRANSLATION.md](docs/TRANSLATION.md) |
| Survey of 25 agentic coding tools | [docs/AGENTIC_CODING_LANDSCAPE.md](docs/AGENTIC_CODING_LANDSCAPE.md) |

## About this fork

This repository is a fork of [yuga-hashimoto/and-code](https://github.com/yuga-hashimoto/and-code).
It follows upstream's `main` and adds its own features on top, among them the browser with DevTools,
the code editor, the Git panel, review, undo and checkpoints, the approval controls, the Inbox, Usage
and Storage screens, and most of the built-in agent tools. [docs/FEATURES.md](docs/FEATURES.md)
lists every one.

- **Separate app.** The fork installs as **AndCode** (`com.amatsuhara.andcode`) beside an upstream
  install, with its own data, so the two never collide.
- **Versions follow upstream.** Each release normally carries the version of the upstream release it
  includes. v1.2.50 is the one exception: it includes upstream v1.2.53 ([docs/FORK.md](docs/FORK.md)).
- **Builds.** Get the signed APK from [Releases](https://github.com/Demonic1594/and-code/releases/latest),
  build it yourself, or get a test build for a pull request with the `build-apk` label or the
  **PR APK Build** workflow. Features merged since the latest release arrive with the next one.

## Contributing

Code, bug reports, device compatibility reports and translations are all welcome. Open an issue in
[this fork's tracker](https://github.com/Demonic1594/and-code/issues), and see
[CONTRIBUTING.md](CONTRIBUTING.md) for setup and workflow and [docs/TRANSLATION.md](docs/TRANSLATION.md)
to help translate the app.

The project is tested with BrowserStack, and security scanning is provided by [Snyk](https://snyk.io/).

## Legal and third-party software

- **Not affiliated.** AndCode is an independent project. It is not affiliated with, endorsed by,
  sponsored by or officially supported by OpenCode, Anthropic, Google or OpenAI.
- **Official CLIs.** OpenCode, Claude Code, Google Antigravity and OpenAI Codex are the official,
  unmodified binaries from their projects, downloaded from their official channels and run in the
  Linux environment on your phone (or, for OpenCode, on your own computer). AndCode does not fork,
  patch or re-implement their agent logic.
- **Your own access.** AndCode does not sell, resell or provide access to Claude, Antigravity, Codex,
  OpenCode models or GitHub. You sign in with your own account or provider configuration, under that
  provider's terms.
- **No relay.** Your prompts, files and OAuth tokens never pass through an AndCode server. See
  [docs/AUTHENTICATION_AND_DATA_FLOW.md](docs/AUTHENTICATION_AND_DATA_FLOW.md).
- **Separate credentials.** Claude Code, Antigravity and Codex each keep their own OAuth credentials
  in the Linux environment, as their CLIs normally do. AndCode never copies them into Android
  settings, another agent's store or an outside service.
- **More:** [PRIVACY.md](PRIVACY.md), [TERMS.md](TERMS.md),
  [THIRD_PARTY_SERVICES.md](THIRD_PARTY_SERVICES.md), [TRADEMARKS.md](TRADEMARKS.md) and
  [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md), all also available offline under
  **Settings → Legal & Privacy**.

The runtime reuses generic Termux package resolution and extraction logic, redesigned for coding
agents and inspired by the MIT-licensed Hermes Agent Android implementation.

## License

AndCode's source code is [MIT licensed](LICENSE). The license covers AndCode's own code only, not the
third-party CLIs, runtimes and packages it installs or launches (Claude Code, Google Antigravity,
OpenAI Codex, OpenCode, PRoot, Alpine and Debian packages and others), each of which keeps its own
license. See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) and [TRADEMARKS.md](TRADEMARKS.md).
