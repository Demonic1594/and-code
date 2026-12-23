---
name: andcode-files
description: How AndCode's file tools (files_search, files_find_references, files_impact, files_edit, files_run_tests and the rest) fit together - which one answers a question about code, what its confidence labels and "Incomplete" mean, what a language server adds, how edits and patches are matched, and how tests are picked. Load before a refactor, a rename, a large edit, or when one of these tools gives an answer you did not expect.
---

# AndCode's file tools

The `and-code-files` tools read and edit a project. Each tool's own description says what it takes;
this is how they fit together and what their answers mean.

## Which tool

| You want | Use |
|---|---|
| To start in a repository | `files_repo_profile`, then `files_project_map` |
| One function or class, without the rest of its file | `files_read_symbol` |
| Several parts of files in one call | `files_read_slices` |
| Where a name is defined | `files_find_symbol` |
| Who uses it | `files_find_references` |
| What breaks when it changes, and which tests reach it | `files_impact` |
| What it calls | `files_callees` |
| Whether one function ever runs another | `files_call_path` |
| What implements an interface or overrides a method | `files_find_implementations` |
| Text, whatever it is | `files_search` |
| Files by their name | `files_find` |
| A shape of code, not its text | `files_structural_search` |
| To know that an edit is sound | `files_check` with `changed: true`, then `files_run_tests` |
| What changed, when, and by whom | `files_git_diff`, `files_git_history`, `files_git_blame` |

The map of a large project shows the files it starts in and those most others import, then how many
files each other folder has: pass one of those folders as `path` for its own map.

Relative paths start at the current directory. Everything honours `.gitignore`. A reply that had to
leave something out says so and says how to get it: a larger `max_chars`, a narrower `path`, a `file`.

## How sure an answer is

The tools that follow calls work from the source, without a build. Each result carries a label:

- **exact**: the same file or class, an import of it, or a receiver whose declaration names its class.
- **likely**: the definition is visible there and is the only one of that name, or the call is on its
  interface or base class and may reach it.
- **possible**: only the name matches. Read the line before relying on it.

For `files_find_implementations`, exact means that the file imports the type or shares its package, and
likely that the name matches and nothing points elsewhere.

`min_confidence` hides what is below it. Kotlin is read from its syntax tree where the runtime has
the parser, other languages by line patterns. Without a tree and a language server,
`files_find_references` lists text matches, comments and strings included.

What no label can tell you: a type the compiler infers, a member of a library, an overload chosen by
the types of its arguments, reflection, and generated code. Read the code for those.

`files_impact` stops widening after about 10 seconds or 300 callers. A line of the reply
that starts with "Incomplete:" says where it stopped: narrow `path`, or lower `depth`, and ask again. A
definition whose only changes are to its docstring, comments or blank lines is not traced; pass `symbol`
to trace it.

## Language servers

They are off unless the user turned on **Use installed language servers** (Settings → Agents &
runtime). Then references, impact, call paths and `files_find_symbol` with `at` ask one for its answer.
The first answer can take a while on a large project; the reply says when a server is still loading and
the matches are by name, so ask again a little later.

`allow_build: true` lets a server download dependencies and build the project (Cargo, Gradle, Zig...).
That can be gigabytes and minutes on a phone, so ask the user first.

## Searching a large project

In a git project of 5,000 files or more, `files_search` and `files_find_references` use an index. They
wait until it has your latest edits. `fresh: true` reads the files instead, and `fresh: false` skips
the wait.

## Checking

`files_check` runs nothing that the project ships. `files_lint` also runs what loads the project's own
code: its copies in `node_modules/.bin` or a virtualenv, eslint, mypy, and flake8 with the project's
settings. tsc always checks the whole project, so in one with more than 3,000 TypeScript files it is
skipped unless `linters` names it.

## Editing

- `files_edit` takes many edits across files and writes all of them or none. Edits to one file apply in
  order. When old text is not there exactly, it is looked for with other whitespace and indentation, and
  the reply says so. A block that only starts and ends like it is never taken: the reply shows that
  block, so copy it from there.
- `files_apply_patch` takes a git diff or the `*** Begin Patch` format. A hunk is placed by its text,
  so wrong line numbers and counts do no harm, unless the same text is in several places. A git diff is
  then refused: give more context or the right line. A `*** Begin Patch` hunk takes the first place and
  the reply says so: name the place in its `@@` line (`@@ def load():`).
- `files_structural_replace` makes one change of shape in many places, and leaves comments and strings
  alone.
- `files_rename_symbol` renames a definition, for a method also those it overrides and those that
  override it, and the uses that belong to them. While it cannot settle some use, `dry_run: false` writes
  nothing and the reply lists those places with the reason. Read them, then pass the ones that belong to
  it as `also` (`path:line`) and `leave_unsure: true` for the rest, or `confidence: "possible"` to take
  them all. Strings and comments in source files (`build.gradle.kts` is one) are listed by line and not
  changed: name in `also` those that need the new name. Of documents, XML, JSON and `build.gradle` only
  the file names are listed, and `also` refuses places in them: change those with `files_edit`.
- The replace and the rename show a diff first and write with `dry_run: false`.

## Running tests

`files_run_tests` takes the changed files (against `base`, default `HEAD`) and picks changed test files,
tests named after a changed file, and tests that reach the changed code by calls. It returns only the
failures. For Jest and Vitest their own related-tests mode picks; for Go and Rust, the changed packages
and crates.

- It waits up to `wait` seconds and the run goes on after that: get it with `files_test_results`. The
  last ten runs can be asked for later, also after a restart.
- When more than 200 test files are near the change, nothing runs and the reply names some to pass as
  `files`.
- Following the calls gets about 3 seconds. When the reply says it stopped early, tests may be missing:
  call it again, which gets further, name them in `files`, or pass `scope: "all"`.
- Android's instrumented tests (`androidTest`) are left out, because they need a device.

## Notes for later chats

`files_repo_note` keeps one line for every later chat in this repository: a command that works, a
setting that is needed, a quirk you had to find out. Not a secret, and not the task at hand.
