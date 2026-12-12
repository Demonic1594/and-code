# Roadmap

The order work is planned in. Each item links to its plan under `docs/superpowers/plans/`, or says
that no plan exists yet. Status words: **Planned** (plan merged, not started), **Next** (the one to
start now), **Idea** (not planned), **Done**.

Update this file in the same PR that starts, finishes or drops an item.

## Next

1. **Device check, then release 1.2.49** (Next).
   Nothing merged since v1.2.29 (#107 onwards) has run on a phone. Go through
   `docs/DEVICE_VALIDATION.md` plus the device checks listed in each PR since then (approvals and
   checks, rename, Markdown in your own messages, the context window sheet, held prompts, the code
   block copy button, and the dependency update's Compose 1.8 screens and a local runtime install,
   whose .deb and tar.xz unpacking no unit test covers). Also try what the upstream syncs up to
   v1.2.49 brought in: Android device control (its accessibility service and notification listener,
   both opt-in) and the agent display (Wireless Debugging, Android 11 or later), share, save and
   delete in the Files view, removing an installed agent, Antigravity's live session, Codex question
   cards, and the history load's Try again. Then run **Fork release**:
   the fork's version follows upstream's from here, so this release is 1.2.49 (skipping 1.2.30 to
   1.2.48). It is the first release that can be signed with the fork's own key, and the first under
   the fork's package ID `com.amatsuhara.andcode` named AndCode, so do the device check on a fresh
   install of that build: AndCode LH cannot update to it (`docs/FORK.md`). The
   version, `ReleaseMetadataTest` and the release notes are ready on `main`: versionCode 80, as
   upstream's v1.2.49, notes in `fastlane/metadata/android/*/changelogs/80.txt`.

2. **Agent context: a short summary always, the details on demand** (steps 1 to 3 done:
   `docs/superpowers/plans/2026-12-11-agent-context-on-demand.md`).
   `and-code-agent-context.md`, loaded into every turn, is down to about 3,400 characters (budget
   4,500 in `AgentContextAssetTest`): the hard rules and a line per tool group. The how-to detail is
   in the Agent Skills `andcode-run`, `andcode-artifacts` and `andcode-browser`, installed into
   `~/.claude/skills` (Claude Code, OpenCode), `~/.agents/skills` (Codex, OpenCode) and
   `~/.gemini/config/skills` (Antigravity), with plain guides in `~/.config/and-code/guides` as the
   fallback. Left: the device check in the plan (each agent lists the skills and loads
   `andcode-run` for a dev server; which folder Antigravity's version reads), and step 4, a summary
   line (and a skill where needed) for each of #172 to #182 when they are taken over.

## Before the next release

- **Release notes.** Each release needs `fastlane/metadata/android/*/changelogs/<versionCode>.txt`
  and a matching `ReleaseMetadataTest` value.

## Later ideas (not planned)

- Codex's usage figure and compact action, read from its app-server (harness plan, item 6).
- From the landscape doc: best-of-N attempts, E2E relay pairing and spec-driven templates.
- Extend "approve from notification" beyond the cases it covers today.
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
