---
name: andcode-run
description: How to start, check, read the logs of and stop dev servers, watchers and other long-running commands in AndCode with andcode-run, and what each of its failures means. Load before starting anything meant to keep running.
---

# Long-running commands in AndCode: `andcode-run`

A process you start in the background from your shell dies when the phone sleeps or Android reclaims
memory, and the user cannot see or stop it. `andcode-run` hands the command to the AndCode app,
which keeps the device awake while it runs, restarts it if it crashes, keeps its log, and shows it
to the user in a notification with Stop all.

## Rules

- Start dev servers, watchers, and anything else meant to keep running with `andcode-run start`.
- Never start them with `nohup`, a trailing `&`, `disown`, `setsid`, `screen` or `tmux`.
- Bind servers to 127.0.0.1 (localhost) unless the user asks for more.
- After starting, verify before telling the user it works: `andcode-run list` shows it `running`;
  for a web server, `curl -sI http://localhost:PORT` answers; for a watcher or other process, its
  log shows it is ready. If it is not running, read `andcode-run logs NAME` and fix the cause.
- If `andcode-run` refuses or fails, tell the user what it said. Do not work around it with the
  commands above.
- Short commands that finish on their own (builds, tests, installs) run normally in your shell.

## Commands

- `andcode-run start NAME [--port PORT] [--dir DIR] [--restart never|on_crash|always] [--max-minutes N] -- COMMAND...`.
  The default directory is the current one, the default restart is `on_crash`, and the process is
  stopped after 240 minutes unless `--max-minutes 0` is given. The port is also passed as `$PORT`.
- `andcode-run list`: every process, its status, URL and uptime.
- `andcode-run logs NAME [--chars N]`: the end of its output.
- `andcode-run stop NAME`, `andcode-run restart NAME`.

## Native tools

If your tool list has the `and-code-run` tools, use them instead of the commands. They control the
same processes:

- `run_start` (and `run_restart`) can wait until the port accepts connections (`wait_for: port`),
  an HTTP path answers (`http`, `http_path`) or the output matches `log_pattern` (`log`). It returns
  early with the exit code and output when the process crashes. `port: 0` picks a free port.
- `run_logs` with the `logCursor` from a start returns only newer output and a new cursor; `filter`
  keeps matching lines, `wait_s` waits for new output.
- `run_list`, `run_stop`: as the commands, as JSON.
- `run_shell` runs a one-off command in a shell that stays open (cd and exported variables carry
  over; `set -e` and other options don't, and `cwd` applies to that one command). Long output comes
  back as its start, its end and the error lines with two lines around each, with the full output
  in the file named by `fullOutput`. A command still running after `timeout_s` (at most 110) keeps
  running as a job: poll it with `run_shell_job` (`wait_s`, `cancel`). `on_timeout: "stop"` stops it
  instead. Use `run_start` for servers and watchers.
- `run_environment` gives the CPU architecture, cores, free memory and disk, whether you run under
  PRoot, the process count and a safe `-j` for builds, with a note when memory, disk or Android's
  limit on child processes is tight. `tools: true` also says which compilers and runtimes start.
  Call it once before a heavy build or test run instead of `uname`, `nproc`, `free` and `df`.

## Examples

```
cd /workspace/my-app
andcode-run start web --port 5173 -- npm run dev -- --host 127.0.0.1 --port 5173
andcode-run list
curl -sI http://localhost:5173 | head -1

andcode-run start site --port 8000 -- python3 -m http.server 8000 --bind 127.0.0.1 --directory dist
andcode-run logs site
andcode-run stop site
```

## Failures and what to do

- "already running": use `andcode-run restart NAME`, or pick another name.
- "Port N is already used by X": stop X, or use another port.
- "processes are already running, the most the app allows": stop one you no longer need, or ask
  the user.
- "did not answer": the app is not reachable. Tell the user; do not fall back to `nohup` or `&`.
- Status `crashed`: read the log, fix the error, then restart it.

A full web application (several files, a build step or a backend) is a server: start it with
`andcode-run` and give the user its http://localhost:PORT URL, which they open in the app's browser.
