---
name: andcode-tools
description: How to run a Python tool or script for one task, and to install a tool for good, in AndCode with uv, so the agents that share one Linux environment, and every chat among them, share one package cache instead of building a private virtual environment under /tmp. Also where the cache, the tools and the Pythons live, and why the cache must not be emptied. Load before installing a Python package or tool, creating a virtual environment, or clearing a cache.
---

# Tools and environments in AndCode: `uv`

OpenCode, Claude Code and Codex work in one Linux environment, and every chat among them shares one
package cache. `uv` and `uvx` are installed in it. (Antigravity has an environment of its own, with a
cache of its own, shared by its chats in the same way.) A virtual environment built for one task
under `/tmp` downloads again what other tasks already have, takes tens or hundreds of megabytes, and
stays there until the temporary folder is cleared.

## Rules

- Do not build a virtual environment under `/tmp` for a one-off task, and do not install into the
  system Python with `pip`.
- Run a tool once with `uvx TOOL ARGS...`: `uvx ruff check .`. When the package is named differently
  from the command, `uvx --from PACKAGE COMMAND`. uv keeps the tool's environment in the shared cache,
  so the next chat that needs the same version starts at once.
- Run a script that needs packages with `uv run --with PACKAGE python script.py`.
- A project with a `pyproject.toml` keeps its own environment in the project: `uv sync`, then
  `uv run python ...` from its folder.
- A project with only a `requirements.txt`: `uv venv`, then `uv pip install -r requirements.txt`, in
  its folder. (`uv sync` needs a `pyproject.toml`.)
- Install a tool for good with `uv tool install TOOL`. Its command goes into `~/.local/bin`, which is
  on the PATH of every agent in that environment, and of the built-in terminal. `uv tool list` says
  what is installed; `uv tool upgrade TOOL` updates one.
- Before installing, check what is there: `which TOOL`, `uv tool list`, `uv python list --only-installed`.
- A Python the system does not have: `uv python install 3.12`. It takes about 80 MB, kept with the
  tools.

## Where things live

| What | Where |
|---|---|
| The package cache, and the environments `uvx` makes | `/root/.cache/uv` |
| Tools installed for good | `/root/.local/share/uv/tools`; their commands are links in `/root/.local/bin` |
| Pythons uv installed | `/root/.local/share/uv/python` |
| What `npx` keeps | `/root/.npm/_cacache` |

These follow the XDG folders AndCode sets for everything it starts in the environment, so they are
the same for every agent in it.

## The cache is not to be emptied

What uv installs is tied into its cache by links, and on this device a link is a pointer, not a second
name for the same data. Removing the cache, or the linked files in it, therefore breaks what was
installed from it:

- `uv cache clean`, and removing `/root/.cache/uv` by hand, left a tool installed with `uv tool
  install` unable to start, until it was installed again with `uv tool install --reinstall TOOL`
  (checked on uv 0.14.0, with one tool). A tool run through `uvx` was only fetched again.
- `uv cache prune` removes little: on the same version it found nothing to remove in a cache that
  held two versions of a tool.

So do not empty uv's cache, and do not offer to. The Storage screen in AndCode's settings measures
this environment's cache with the other caches and leaves it alone. When it is large, tell the user
its size and what cleaning it would cost, and let them decide.

## Examples

```
uvx ruff check .                                      # a tool once, from the shared cache
uv run --with httpx python script.py                  # a script with one package
uv tool install ruff && ruff --version                 # for good, on every agent's PATH in that environment
uv python install 3.12 && uv run --python 3.12 python script.py
```

## When a tool is missing

AndCode replaces the Linux environment on an update and carries `/root` over, so tools installed for
good and their commands survive it; `uv` itself is installed again by the app. When uv was not
installed at all, a later start of the app installs it. If `uv tool list` shows a tool whose command
is not found, `uv tool install --reinstall TOOL` puts it back.
