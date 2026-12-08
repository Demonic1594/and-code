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
   whose .deb and tar.xz unpacking no unit test covers). Then run **Fork release**:
   1.2.30 is the first release that can be signed with the fork's own key (`docs/FORK.md`). Its
   changelog should also mention upstream's code block copy button, which came in with the #119
   sync.

2. **Finish splitting `ChatViewModel.kt`** (Planned, first half done).
   Thirteen pieces moved into their own files with no change in behaviour, taking the file from
   3,985 lines to 2,319 (`2026-11-14-chat-viewmodel-split.md`). The plan lists what is left, least
   entangled first: transient recovery, session opening, held prompts, then the stream cache, live
   resume and the send path together. One PR each.

3. **Side questions for Codex** (Planned, no plan file).
   `/btw` shipped for Claude Code. Codex's app-server has the piece Codex's own `/side` uses:
   `thread/fork` with `ephemeral: true`, a read-only sandbox and no approvals, answered on the fork
   while the chat's turn runs. Its events have to be kept out of the chat's. OpenCode has no fork
   that leaves nothing behind, so it waits.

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
- Device-side test runs for the Git and chat fixes, so they stop depending on a manual check.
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
