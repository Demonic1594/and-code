# A short agent context, with the details on demand (2026-12-11)

Status: steps 1 to 4 **done** (#172 to #182 merged; the context is 4,496 of the 4,500 budget); the device check is left.

`and-code-agent-context.md` goes into every turn of every agent: AndCode writes it to OpenCode's
instructions file, `~/.claude/CLAUDE.md`, `~/.codex/AGENTS.md` and `~/.gemini/GEMINI.md`
(`AndCodeAgentContext.kt`). It has a 6,500-character budget (`AgentContextAssetTest`) and is at
6,484 after the browser PRs (#171 and #184 added to it). The open PRs #172 to #182 (files server, watch,
messaging the user, and others) each add a section, which would take it to about 7,100.

Most of the file is how-to detail an agent needs only for some tasks: the `andcode-run` commands
and what each failure means, the artifact examples, the browser hand-off. This plan keeps a short
summary in every turn and lets the agent load the full guide for a tool group when a task needs it.

## What the agents already support

All four agents AndCode runs read [Agent Skills](https://agentskills.io): a folder with a
`SKILL.md` whose YAML front matter has a `name` and a `description`. Only the name and description
are in context from the start; the agent reads the body when a task matches the description.

| Agent | User-level skills folder | Loading |
|-------|--------------------------|---------|
| OpenCode | `~/.config/opencode/skills/<name>/SKILL.md`; also reads `~/.claude/skills` and `~/.agents/skills` | its `skill` tool, on its own |
| Claude Code | `~/.claude/skills/<name>/SKILL.md` | its `Skill` tool, on its own |
| Codex | `~/.agents/skills/<name>/SKILL.md`; `$CODEX_HOME/skills` (`~/.codex/skills`) still read, but its source calls it deprecated | on its own |
| Antigravity | `~/.gemini/config/skills/<name>/` (current docs; older versions used `~/.gemini/antigravity/skills`, and 2.0 pages mention `~/.gemini/antigravity-cli/skills`) | on its own |

Sources: [OpenCode](https://opencode.ai/docs/skills), [Codex](https://developers.openai.com/codex/skills),
[Antigravity](https://antigravity.google/docs/skills). Gemini CLI also reads skills but asks the user
before loading each one; AndCode does not run Gemini CLI, so that does not apply.

## Approaches weighed

1. **Skills, one per tool group.** The agents' own mechanism, made for exactly this. Costs: an
   agent that never loads a skill misses what is in it; four install locations; skill support
   varies by agent version.
2. **Drop what the tools say themselves.** The browser tools are MCP tools whose descriptions reach
   the agent with the tool list, and the browser section repeats much of them. Free, but only the
   browser group has MCP tools.
3. **A guide command** (`andcode-guide browser`). Works in any agent with a shell, but it is a
   format of our own, the agent has to remember it, and each run may need an approval.
4. **Nested `AGENTS.md` files.** Loaded by directory, not by task: no fit.

Chosen: 2 and 1 together, with plain files as the fallback for 1 (below).

## Design

### What stays in every turn

The file keeps what costs most when missed, and stays a summary:

- The runtime facts (PRoot, `/workspace`, `/sdcard`, no systemd) and the last-message rule.
- The hard rules, each rule line word for word, so an agent that never loads a skill still keeps
  them:
  start long-running commands with `andcode-run start`, never with `nohup`, `&`, `disown`,
  `setsid`, `screen` or `tmux`; bind to 127.0.0.1; verify before saying it works; an artifact is a
  single self-contained file and the user gets its path; never ask for or type credentials.
- One line per tool group: what it is for and when to reach for it, and the skill that has the rest.
- A pointer for agents without skills: the same guides as plain files under
  `/root/.config/and-code/guides/`.

The `andcode-run` hard rules stay a section of their own under a `## ` heading that names
`andcode-run`: `runSectionOf` cuts that section out of the bundled file, and
`GuestRunInstructions.add` (`RunInstructions.kt`) appends it to an instructions file the user has
taken over. It keeps working, and appends the shorter section, which names the `andcode-run`
skill in its opening line.

What the parts kept word for word measure today: the runtime facts about 1,050 characters, the
`andcode-run` rules 1,100, the artifact rules 900, the closing sentence 140; about 3,200 before the
group lines. Those parts get tightened too (the rule lines stay word for word; the "Why:"
explanations and examples move to the skills), aiming at about 3,500 in all. The budget becomes
4,500, so a new feature adds a line rather than a section. The open PRs #172 to #182 are up to 11
lines (about 150 characters each, some 1,650 in all), more than that room: step 4 merges lines that
belong to one group, and looks at the budget again then.

### The skills

Bundled under `app/src/main/assets/agent-skills/<name>/SKILL.md`:

- `andcode-run`: the commands with their flags, the examples, and what each failure means.
- `andcode-artifacts`: which file types preview, the right and wrong example, artifact or server.
- `andcode-browser`: choosing the visible or hidden browser, hand-off and upload, agent control.
  Only what the MCP tool descriptions do not already say.

Each description says when to load it ("Load before starting a dev server, watcher or any command
meant to keep running"), since the description is all the agent sees until then.

### Installing them

`installAndCodeAgentContext` already writes four files without ever overwriting one the user has
edited (a hash of what AndCode last wrote, in `agent-context-written.tsv`), through `GuestFiles`,
which never follows a link. The skills reuse that rule, so a user who edits a skill keeps their
edit, and a later app version updates only the files still as AndCode wrote them. Two changes make
it fit:

- **Content per path.** Today the same composed text (the bundled file plus the user's own
  instructions) goes to all four paths. Each managed path gets its own content instead: the
  composed text for the instructions files, the skill as bundled for a `SKILL.md` (no user
  instructions), and the skill without its front matter for a guide.
- **Remembering skills no longer shipped.** `readWrittenHashes` drops the rows for paths it does
  not manage, so a skill a later version stops shipping would lose its recorded hash, and the next
  write of the sidecar would forget it. Rows under the managed skill and guide folders are kept
  even when the path is no longer bundled; such a file is deleted (`GuestFiles.delete`) only while
  its hash still matches, its row goes with it, and an empty `<name>/` folder is removed.
  The sidecar is in the guest, which an agent can write to, so a kept row must have exactly the
  shape `<skills folder>/<name>/SKILL.md` or `guides/<name>.md`, with `<name>` following the skill
  name rule (lowercase letters, digits and hyphens, at most 64 characters), and only so many are
  kept (say 64). Anything else is ignored: `GuestFiles` refuses `..` with an
  `IllegalArgumentException`, which the install's `IOException` catch would let through and stop
  the runtime from starting.

Both rootfs get them: `ensureAndCodeAgentContext` also runs for Antigravity's own
`antigravity-rootfs` (`LocalRuntimeInstaller`). Paths:

- `root/.claude/skills/<name>/SKILL.md` (Claude Code; OpenCode reads it too)
- `root/.agents/skills/<name>/SKILL.md` (Codex; OpenCode reads it too)
- `root/.gemini/config/skills/<name>/SKILL.md`
- `root/.config/and-code/guides/<name>.md`, the fallback, with the front matter left out

Not `~/.config/opencode/skills`: OpenCode reads `~/.claude/skills` as well (the app does not set
`OPENCODE_DISABLE_CLAUDE_CODE*`), so a third copy would add nothing.

Checked in step 2: Codex's source (`codex-rs/ext/skills/src/host_roots.rs`) reads
`$CODEX_HOME/skills` only as a "deprecated user skills location, kept for backward compatibility",
next to `~/.agents/skills`, so Codex gets the latter. OpenCode registers `~/.claude/skills` and then
`~/.agents/skills`, and a later skill of the same name overrides the earlier one (its skills docs),
so the two copies are not listed twice. Which Antigravity folder its downloaded version reads is
left for the device check.

A skill AndCode no longer ships is removed only while it is still as AndCode wrote it.

## Steps

1. **This plan** (docs only).
2. **Install skills.** Assets, the managed paths above, tests: each bundled skill has front matter
   whose `name` matches its folder (lowercase, digits and hyphens, at most 64 characters) and a
   description of at most 1,024 characters; install, update, user edit kept, link refused, removed
   skill cleaned up, and a malformed or oversized sidecar ignored without stopping the start.
   Confirm in the OpenCode, Codex and Antigravity sources bundled with the app
   that they read the folders above, and fall back to each agent's own folder where one does not.
3. **Move the content.** Rewrite `and-code-agent-context.md` to the summary, move the detail into
   the three skills, and lower the budget to 4,500. `AgentContextAssetTest`'s hard-rule checks stay
   on the always-loaded file, except `andcode-run stop`, which moves to a check on the
   `andcode-run` skill (the summary keeps `list` and `logs` in its verify rule).
   `RunInstructionsTest` needs no change: the shorter run section still starts with its heading
   and ends before the artifacts one. A new test checks that every skill named in the summary is
   bundled.
4. **The open PRs.** When #172 to #182 are taken over, each gets a summary line, plus a skill of its
   own where it has more to say than a line. Lines that belong to one group are merged, and the
   budget is looked at again then.

## Checks on a device

For each agent: it lists the three skills, loads `andcode-run` when asked to start a dev server,
and still refuses `nohup` with the skill not loaded. For Antigravity, which folder its version
reads, in its own rootfs, and whether it also reads `~/.agents/skills` there (it would then list
each skill twice). A user edit to a skill survives an app update, and so does a user's
instructions file with the run section appended. The app's own skill lists (Claude Code's command
catalog, OpenCode's skills) now show the three `andcode-*` skills: expected, but visible to the
user.

## Not doing

- Moving the hard rules into skills: an agent that never loads one would break them.
- A guide command of our own: the plain-file fallback covers agents without skills.
- Project-level skills in `/workspace`: those are the user's repositories.
