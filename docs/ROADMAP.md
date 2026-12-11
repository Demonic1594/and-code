# Roadmap

The order work is planned in. Each item links to its plan under `docs/superpowers/plans/`, or says
that no plan exists yet. Status words: **Planned** (plan merged, not started), **Next** (the one to
start now), **Idea** (not planned), **Done**.

Update this file in the same PR that starts, finishes or drops an item.

## Next

1. **Device check, then release 1.2.30** (Next).
   Nothing merged since v1.2.29 (#107 onwards) has run on a phone. Go through
   `docs/DEVICE_VALIDATION.md` plus the device checks listed in each PR since then (approvals and
   checks, rename, Markdown in your own messages, the context window sheet, held prompts, the code
   block copy button, and the dependency update's Compose 1.8 screens and a local runtime install,
   whose .deb and tar.xz unpacking no unit test covers). Also try what the upstream syncs up to
   v1.2.47 brought in: Android device control (its accessibility service and notification listener,
   both opt-in), share, save and delete in the Files view, and removing an installed agent. Then
   run **Fork release**:
   1.2.30 is the first release that can be signed with the fork's own key, and the first under the
   fork's package ID `com.amatsuhara.andcode` named AndCode, so do the device check on a fresh
   install of that build: AndCode LH cannot update to it (`docs/FORK.md`). The
   version, `ReleaseMetadataTest` and the release notes are ready on `main`: versionCode 74 (above
   the 73 that earlier syncs brought in, so it installs over a build of `main`), notes in
   `fastlane/metadata/android/*/changelogs/74.txt`.

2. **Agent context: a short summary always, the details on demand** (Idea, no plan yet; to start
   right after the browser PRs).
   `and-code-agent-context.md` is loaded into every turn and has a 6,500-character budget
   (`AgentContextAssetTest`), and each new tool adds to it: the open files-server, watch and
   message-the-user PRs (#172 to #182) plus the browser ones would take it to about 7,100. Instead,
   keep in it only a line per tool group (what it is for and when to reach for it), and give the
   agent the full guide for a group when a task needs it: for example a tool or files it reads on
   demand, as Claude Code skills load a skill's body only when its one-line description matches.
   Look at how skills, MCP tool descriptions and nested `AGENTS.md` files do this before planning,
   and weigh the trade-offs: what the agent might miss if it never asks, how each agent
   (OpenCode, Claude Code, Codex, Antigravity) can fetch the details, and keeping the summary and
   the details in step. Then move the existing tool sections over, and give the PRs above a summary
   line each instead of their own sections.

## Before the next release

- **Release notes.** Each release needs `fastlane/metadata/android/*/changelogs/<versionCode>.txt`
  and a matching `ReleaseMetadataTest` value.

## Later ideas (not planned)

- Codex's usage figure and compact action, read from its app-server (harness plan, item 6).
- From the landscape doc: saved prompts kept as files in the
  repository, best-of-N attempts, E2E relay pairing and spec-driven templates.
- Worktrees for chats on a remote OpenCode server, through OpenCode's own worktree API (the app has
  no shell there to run git with).
- Extend "approve from notification" beyond the cases it covers today.
- A per-model memory of the thinking level.
- Side questions (`/btw`) for OpenCode. It has no fork that leaves nothing behind: a forked session
  shows in the chat list until it is deleted.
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
- v1.2.29 (#106); signed release setup for 1.2.30 (#107 to #109); upstream syncs (#38, #52, #119,
  #141, #144, #150, #151).
- WebView renderer crashes recovered in the artifact preview and the Guest Browser (#138).
- Worktree per chat for agents on this device.
- Side questions (`/btw`) for Claude Code (#154) and Codex (#155).
- Answering an agent's question from its notification: option buttons and a typed answer (#186).
- `ChatViewModel.kt` split into its pieces with no change in behaviour, from 3,985 lines to 1,719
  (`2026-11-14-chat-viewmodel-split.md`; the first half, then #156, #158 to #162 and #164 to #166).
