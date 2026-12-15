# Roadmap

The order work is planned in. Each item links to its plan under `docs/superpowers/plans/`, or says
that no plan exists yet. Status words: **Planned** (plan merged, not started), **Next** (the one to
start now), **Idea** (not planned), **Done**.

Update this file in the same PR that starts, finishes or drops an item.

## Next

1. **Release 1.2.50, then the device check** (Next).
   Nothing merged since v1.2.29 (#107 onwards) has run on a phone. Go through
   `docs/DEVICE_VALIDATION.md` plus the device checks listed in each PR since then, on a fresh
   install of the fork's package ID `com.amatsuhara.andcode` (AndCode LH cannot update to it;
   `docs/FORK.md`). Also try what the upstream syncs up to v1.2.53 brought in: Android device
   control and the agent display, on-device OpenCode over ACP (no background server; rewind and
   steering are not available for it yet), deleting from a message onward, and the wireless
   debugging screen. **Fork release** is run before the check this time, by the owner's choice:
   this release is 1.2.50 (versionCode 84, as upstream's v1.2.53, named 1.2.50 by the owner;
   see `docs/FORK.md`; notes in `fastlane/metadata/android/*/changelogs/84.txt`). It needs the
   signing key and its four secrets (`RELEASE_KEYSTORE_BASE64`, `RELEASE_KEYSTORE_PASSWORD`,
   `RELEASE_KEY_ALIAS`, `RELEASE_KEY_PASSWORD`).

2. **Agent context: a short summary always, the details on demand** (steps 1 to 4 done:
   `docs/superpowers/plans/2026-12-11-agent-context-on-demand.md`).
   `and-code-agent-context.md`, loaded into every turn, keeps the hard rules and a line per tool
   group; the how-to detail is in the Agent Skills `andcode-run`, `andcode-artifacts` and
   `andcode-browser`. #172 to #182 each have their line. It is at about 4,500 characters, the whole
   budget in `AgentContextAssetTest`, so the next tool group merges a line or raises the budget.
   Left: the device check in the plan (each agent lists the skills and loads `andcode-run` for a
   dev server; which folder Antigravity's version reads).

## Before the next release

- **Release notes.** Each release needs `fastlane/metadata/android/*/changelogs/<versionCode>.txt`
  and a matching `ReleaseMetadataTest` value.

## Later ideas (not planned)

- Codex's usage figure and compact action, read from its app-server (harness plan, item 6).
- From the landscape doc: best-of-N attempts, E2E relay pairing and spec-driven templates.
- Extend "approve from notification" beyond approvals and questions (#186).
- Side questions (`/btw`) for OpenCode. It had no fork that leaves nothing behind; look again now
  that on-device OpenCode runs over ACP.
- Rewind and steering for on-device OpenCode over ACP (dropped by the v1.2.53 sync).
- From the toolset audit: warn once about Android 12+'s limit of 32 child processes, answer the
  tool bridge on a file event instead of a 500 to 800 ms poll, and register fewer built-in servers
  per chat.
- Device-side test runs for the Git and chat fixes, so they stop depending on a manual check.
- A Guest Browser that keeps your place (no plan yet; look at how open-source WebView browsers
  such as Lightning Browser and FOSS Browser keep and restore tabs first, and weigh the trade-offs
  before building). In this order: the last page back after a restart; recent history (address,
  title, time) offered as you type in the address field, with a way to clear it; then tabs, with
  the agent's visible page in a tab of its own, so it never takes over the page you have open. One
  WebView stays live at a time (as now, beside the agent's page); other tabs keep their address,
  title and a thumbnail, and load again when you switch to them. The agent's tools drive only the
  agent's tab. Left out: bookmarks, downloads, private mode, sync and extensions; the ⋮ menu's
  "open in the phone's browser" covers the rest.
- The Android Gradle plugin and Kotlin language level step (no plan yet). AGP 8.5.2 holds back
  core-ktx 1.16+, Compose 1.9+, Material3 1.4, Lifecycle and SavedState 2.9/1.3+ and
  navigation-compose 2.9+ (they need AGP 8.6+, some compileSdk 36), and the Kotlin 2.0 language
  level holds back coroutines 1.11+, serialization 1.9+ and Koin 4.2+ (kotlin-stdlib 2.2+). See
  "Left on purpose" in `2026-11-09-app-checkup.md`.

## Done

- Chat live-resume after returning to the app (#25); Git stash regex crash (#26).
- Docs, README and screenshots (#27); release setup and v1.2.28 (#28, #29).
- Git output cap (#42), thinking levels on one scale (#56), the process supervisor and agent prompt
  (#59, #93, #97, #98), restore files to a message (#58).
- Server sharing by link (#61), app lock (#60), Ultracode (#68), Tasker triggers (#82).
- Approvals: safe always-allow (#66), the hook's answer shape (#73), blocked commands (#74),
  per-project rules (#87), risk on the card (#89), allow by kind (#90), history (#115), every tool
  of an MCP server and keeping edits in the project (#117), checks (#118).
- Chat: `@` mentions (#91), full-screen composer (#72), Markdown via commonmark-java (#102) and in
  your own messages (#121), Claude Code pictures (#101), retries and compaction (#111), held
  prompts (#114), context window sheet (#116), rename (#120).
- Browser: agent control in release builds (#71), the controlling indicator (#79), page handles
  (#85), console, keys and scroll (#113).
- v1.2.29 (#106); signed release setup for the next release (#107 to #109); upstream syncs (#38, #52, #119,
  #141, #144, #150, #151).
- WebView renderer crashes recovered in the artifact preview and the Guest Browser (#138).
- The thinking level remembered per model (#185).
- Worktree per chat for agents on this device.
- Worktree per chat on a remote OpenCode server, through the server's own worktree API.
- Side questions (`/btw`) for Claude Code (#154) and Codex (#155).
- Answering an agent's question from its notification: option buttons and a typed answer (#186).
- `ChatViewModel.kt` split into its pieces with no change in behaviour, from 3,985 lines to 1,719
  (`2026-11-14-chat-viewmodel-split.md`; the first half, then #156, #158 to #162 and #164 to #166).
- Saved prompts as files in the repository (#187); own worktree on a remote OpenCode server (#190).
- Agent tools: the `and-code-files` editing, targeted-read, implementation and git tools (#194 to
  #196, #199, #203), native run tools (#197, #209), browser inspection (#198), on-device test,
  performance and database tools (#200, #205), the dependency lookup (#206), opt-in language
  servers (#211, #218), messaging other chats (#215), private file bridges (#210), and reliable
  answers from the files, run and browser tools (#230).
- PR autopilot (#201); one-tap undo and checkpoints (#204); the redesigned Tools panel (#202);
  paged long transcripts (#207).
- Fork identity: the fork's links (#213, #223), only the signed `com.amatsuhara.andcode` APK
  published (#217, #229).
- Settings: legal documents and license list (#221), diagnostics sheet (#222), clearer sections
  (#225); path access rules for AndCode's tools (#227).
- Chat: changes card for writing tools (#219), Preview chip (#226), steering a running turn (#228),
  the minimized preview (#231), the full transcript with a user-only editor (#232).
- Upstream syncs to v1.2.51 (#216) and v1.2.53 (#234).
