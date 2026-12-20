# Privacy Policy

_Last updated: 2026-12-16_

This document describes what AndCode stores, what it sends off-device, and to whom. It describes
the app as implemented in this repository, not aspirational behavior — where something is handled
entirely by a third-party official CLI rather than by AndCode, that is called out explicitly.

AndCode is an independent, local-first Android app. **AndCode does not operate a server that your
conversations, prompts, code, or files pass through.** There is no AndCode-owned backend between
you and the AI provider you configure.

## 1. What AndCode stores on your device

- **App preferences** (theme, language, font size, selected model/agent, UI toggles, permission
  mode selection, and similar settings) are stored in local app preferences / `SharedPreferences`.
- **Connection profiles** for remote OpenCode servers (name, URL, username, password, LAN/TLS
  options) and other sensitive settings (provider API keys, GitHub token, TTS provider API keys)
  are stored using `EncryptedSharedPreferences` backed by the Android Keystore
  (`AES256_GCM`/`AES256_SIV`), in `SecureSettingsRepository`. These values never leave the device
  except when they are used to make the specific connection or API call they were entered for
  (e.g., the OpenCode connection password is sent only to the OpenCode server it authenticates to;
  the GitHub token is sent only to GitHub's API).
- **Session/chat history and workspace metadata** are stored locally in the app's own storage
  (SQLite/local catalog) so sessions survive an app restart. Schedule definitions and run history
  are stored separately, in Keystore-backed `EncryptedSharedPreferences`.
- **Claude Code, Codex, and Antigravity credentials stay with their own CLIs.** Each official CLI
  manages its own OAuth/token storage inside the on-device Linux (Alpine) or Debian rootfs it runs
  in, which is part of the app's private storage — for example, Antigravity's guest token lives at
  `root/.gemini/antigravity-cli/antigravity-oauth-token` inside its rootfs, and Claude Code and
  Codex (under `/root/.codex`) keep their own credential stores the same way they would on a desktop
  Linux machine. AndCode does not parse these files, copy their contents into Android app
  preferences, or send them anywhere on its own. It does handle the files in the shared Alpine rootfs
  as files. When it rebuilds the Linux environment (**Settings → Local runtime → Repair and set up
  again**, or an install such as adding Antigravity), it copies that rootfs's whole `/root`
  directory, including the Claude Code and Codex credential files, into the new one and deletes the
  old one. It does the same with the whole `/root` directory of Antigravity's Debian rootfs, which
  holds Antigravity's token, so a rebuild keeps you signed in to Antigravity too. The in-app file
  browser can open and show the Alpine rootfs's files from any workspace (move up to `/`, then into
  `/root`), and file search and editing can reach them when the selected workspace folder contains
  them; Antigravity's token in the Debian rootfs does not appear there. AndCode also checks whether
  Claude Code's sign-in file exists and when it changed. See
  [docs/AUTHENTICATION_AND_DATA_FLOW.md](docs/AUTHENTICATION_AND_DATA_FLOW.md) for the full flow.

## 2. API keys, connection passwords, and GitHub tokens

- Provider API keys (entered through **Settings → Providers**), remote OpenCode connection
  passwords, and the GitHub personal access/OAuth token obtained through GitHub's device-flow login
  are stored with `EncryptedSharedPreferences` as described above.
- **If you use OpenCode's local (on-device) runtime,** a provider API key you enter is stored in two
  places (three with OpenCode 2.x, as described below): `EncryptedSharedPreferences` (as above) and — via `LocalProviderCredentialStore.syncToRuntime()`
  — synced in plaintext into `root/.local/share/opencode/auth.json` inside the on-device Alpine
  rootfs, because that is the file format the local OpenCode process itself reads to authenticate to
  the provider. That file is only as protected as the app's private rootfs directory (not additionally
  encrypted at rest the way `EncryptedSharedPreferences` is). With OpenCode 2.x, which keeps API keys
  in its own database, the API key is also handed to the local OpenCode process over the loopback
  address, and OpenCode stores it in that database inside the same rootfs, protected only by the
  same filesystem permissions.
  See
  [OpenCode credential paths](THIRD_PARTY_SERVICES.md#opencode-credential-paths) in
  THIRD_PARTY_SERVICES.md for all three distinct OpenCode credential paths.
- These values are redacted on a best-effort basis before being written to logs or crash reports
  (see §7 — this is not a guarantee of complete removal in every code path). `toString()` on the
  in-memory connection/credential data classes used in the codebase does not print secret fields in
  plain text.
- There is no separate switch for "GitHub integration": while a GitHub token is stored, it is also
  made available through their environment (`GH_TOKEN`) to the CLI processes of the local runtimes
  (OpenCode, Claude Code, Codex, and Antigravity) and to the processes AndCode starts in a runtime
  for startup commands and Git clones. In addition, each time the local OpenCode runtime starts with
  a token stored, AndCode writes it to the `root/.git-credentials` file in the Alpine rootfs for Git
  compatibility (and installs a small Git credential helper that reads it from the environment).
  AndCode writes that file only when the OpenCode runtime starts, but it sits in the Alpine rootfs
  that Claude Code and Codex also run in, so commands those agents run can read it. Disconnecting
  GitHub clears the stored token and restarts the local runtime, which removes `.git-credentials`
  and starts OpenCode without the token; if that restart does not happen or fails, the file is
  removed the next time the local OpenCode runtime starts. Claude Code, Codex, and Antigravity
  processes that are already running keep the token in their environment until they end. Delete the
  local runtime if immediate removal from all runtime files is required.

## 3. Data sent to AI services you configure

When you send a prompt, the resulting request — including the prompt text, relevant file contents,
and tool output the agent needs — is sent directly from the on-device CLI (or, for remote OpenCode,
from your PC's OpenCode server) to whichever AI provider you have configured (for example,
Anthropic for Claude Code, OpenAI for Codex, Google for Antigravity, or the model provider you
connected inside OpenCode). AndCode does not intercept, log, or relay this traffic through a server it operates.
Each provider's own privacy policy and terms of service apply to that traffic — see
[THIRD_PARTY_SERVICES.md](THIRD_PARTY_SERVICES.md).

Pages an agent opens in the Guest Browser, or in its hidden browser (the same WebView traffic, for
pages only an agent opens, never shown unless you tap **View**), load straight from those sites as
any page you open would; AndCode does not relay them.

## 4. MCP servers and voice services

- **Built-in MCP servers.** AndCode automatically registers eleven Model Context Protocol (MCP)
  servers of its own — `and-code-android`, `and-code-browser`, `and-code-chat`, `and-code-checkpoints`,
  `and-code-deps`, `and-code-files`, `and-code-run`, `and-code-schedule`, `and-code-sessions`,
  `and-code-settings`, and `and-code-watch` — in the
  OpenCode, Claude Code, and Antigravity configurations inside the on-device runtime,
  when it sets up the runtime and when the local runtime starts (Antigravity gets `and-code-settings`
  only at such a start, which a setup without OpenCode may never perform). Codex gets the same eleven
  on its command line each time AndCode starts it, never in its own configuration file. They are programs that run
  inside the sandbox and talk to the AndCode app on your device: through them an agent can open web
  pages in the in-app browser, manage schedules, change app settings, register or remove MCP
  servers, start and stop the processes it keeps running, run shell commands, and ask to be told
  when something happens (§8). A page opened in the browser is loaded
  from its website. The browser server can also operate pages — navigate, click, type, take
  screenshots, and attach files from your device storage to them — but only if you turn on **Let the
  agent control the Guest Browser** (off by default; the settings server cannot change it). The
  Android control server (`and-code-android`) lets an agent read device status or clipboard, launch
  apps, open URLs, share text, post notifications, and — when you also grant Android Accessibility
  Service, Notification Access, or Wireless Debugging ADB — inspect/operate the screen, read/reply
  to notifications, capture screenshots, read `logcat` and app crashes, dump the on-screen UI, open
  deep links, run instrumentation tests, reset debuggable apps' data, read an app's memory use, frame
  stats and start time, copy and query the SQLite databases of debuggable apps (read-only, into the
  workspace), or install workspace APKs; it is disabled by
  default and only runs if you turn on **Let the agent control this Android device** (the settings
  server cannot change it). If you also turn on **Run agent apps in the background** (off by default; the
  settings server cannot change it), AndCode installs a small helper in the device's `/data/local/tmp` over
  Wireless Debugging, and the apps the agent opens run on an invisible display; in that mode the UI tools and
  screenshots read only that display, never your own screen; the only thing read from your screen is the
  name of the app in front, so the agent does not move that app away from you and can tell when a permission
  dialog is waiting. Password fields are redacted and password managers are blocked during UI
  snapshots. The files server (`and-code-files`) only reads files inside the runtime to find, search
  and check them for the agent; it does not talk to the AndCode app or send anything off the device.
  Only when an agent calls `files_lint` does it also run the project's own linters and the code they
  load (for example a copy in `node_modules/.bin` or a virtualenv, or an ESLint configuration file),
  which can do whatever the project's code does.
  In git projects of 5,000 files or more it also runs `tgrep`'s index server inside the runtime, which
  listens only on the device's own loopback address (`127.0.0.1`), keeps its index in the runtime's
  cache folder and stops when the files server stops. Before each indexed search it writes a small
  hidden marker file (`.andcode-index-sync-…`) at the project's top, usually for a few tens of
  milliseconds and for about 1.5 seconds at most, to check that the index has caught up with recent
  edits, and removes it again.
  Its editing tools also write to the project the agent works in when the agent asks: they change,
  create, delete and rename files there, and never outside that project or in an agent's settings.
  At an agent's request its test runner also runs the project's own test command (for example
  Gradle, pytest, Jest or cargo), which can fetch dependencies from the internet as it would in a
  terminal, and keeps the output of the last 10 runs in `~/.cache/andcode/tests` inside the runtime.
  To answer call-graph questions faster it caches each source file's list of definitions, imports
  and comment positions in `~/.cache/andcode/graph` inside the runtime (not in your project); entries
  unused for 30 days are dropped, and uninstalling the app removes it with the rest of the runtime.
  The checkpoint server (`and-code-checkpoints`) lets an agent save copies of the project's files and
  put them back; the copies stay on your device, in the same app-owned history as the restore points
  taken before each message (Antigravity keeps its own, inside its guest), and the newest 30 are kept.
  The dependency server (`and-code-deps`) looks up a library when an agent asks: it sends that
  package's name and version from the device straight to the package's public registry (npm,
  PyPI, Maven Central, Google Maven, crates.io, the Go module proxy, RubyGems, Packagist, NuGet or
  pub.dev), to OSV (`api.osv.dev`) for known vulnerabilities, and to the package's README host
  (jsDelivr or GitHub). With `audit: true` it sends the names and versions of the project's pinned
  dependencies to OSV. No code, prompt, account or token is sent, and answers are cached in the
  runtime for an hour.
- **Agents messaging other chats.** The `and-code-sessions` server is registered with every agent
  on the device (for Codex, on its command line), but does nothing until you turn on **Let agents
  message other chats** (the settings server cannot change it). While it is on, an agent can list
  your chats on this device, read a chat's recent messages (yours and the agent's), send a message
  to a chat (that chat's agent then runs a turn), ask a chat's agent a question beside the chat
  (the chat is copied, the copy is asked on the chat's model and the copy is deleted: nothing is
  added to the chat), and start a new chat. Listing your chats needs no approval. Each chat asks
  before it is read, asked or messaged until you allow that for it (a question beside a chat is
  approved like a read, and its Always allow is the chat's allow to read), and every new chat
  asks; the approval names both chats and shows the message or the question. An agent whose
  message you approved gets a ticket with which it can fetch that message's reply once, without a
  further approval; one whose question you approved gets a ticket that brings the answer for ten
  minutes. Nothing leaves the device through this server; it moves text between the app and the
  agents you already use.
- **Other MCP servers.** If you add an MCP server (local command or remote URL) in **Settings →
  Agents → (agent) → MCP servers**, the agent CLI or OpenCode server it is added to starts or
  contacts it. An agent can also register a server through the built-in settings server, and a CLI
  may load servers from its other configuration — for example ones added in a terminal or declared
  in a project's configuration files. AndCode does not filter those.
- **Not only during a chat.** Each CLI decides when to start or contact its configured servers, and
  that can happen outside a chat session. For example, OpenCode does so when the app loads its slash
  commands after connecting; opening the MCP servers screen for OpenCode or Claude Code makes it
  check the configured servers.
- **Repository profiles.** For a repository an agent asks the files server to profile, it keeps
  that profile, the notes agents save with `files_repo_note` and a cache of the classes and
  functions it found, in the runtime under `~/.local/share/andcode/repos`. Nothing leaves the
  device, and deleting that folder removes them.
- If you enable a non-default text-to-speech provider (OpenAI TTS or ElevenLabs, configured in
  **Settings → Voice**) with your own API key, the text to be spoken is sent to that provider's API.

## 5. Microphone, camera, and speech recognition

- **Wake-word detection** runs fully on-device using bundled TensorFlow Lite models
  (`app/src/main/assets/wakeword/`); no audio leaves the device for this step.
- **Speech-to-text (push-to-talk and voice input)** is implemented with Android's standard
  `SpeechRecognizer.createSpeechRecognizer()` API (`SpeechRecognizerManager`), which delegates
  recognition to **whatever speech-recognition service is set as the device's default** — this is
  commonly a cloud-backed service (e.g. Google's), and audio and/or the recognized text may be sent
  to that service's servers depending on which service is installed and configured, and on that
  service's own settings (an on-device/offline recognizer, if one is installed and selected, would
  not need to). AndCode does not choose or restrict which recognition service handles this, with one
  exception: on Android 12 and later, when the device default is AndCode's own recognition service
  (which happens when AndCode is selected as the default assistant, and which has no recognition
  engine of its own) or no default is set, and an external recognition service is installed,
  AndCode delegates to that external service (Google's, when it is installed) instead. AndCode does not request the platform's "prefer offline"
  recognition flag.
- **Camera (`CAMERA`)** is used only to scan a connection QR code (via the bundled
  ZXing scanner) when adding a remote OpenCode connection. AndCode does not otherwise access or
  store camera images.
- **Text-to-speech (TTS)** reads agent responses aloud. By default this uses the Android system TTS
  engine and whichever voice you or the device has selected for it — some system TTS engines and
  voices are on-device, and others are network-backed (the platform, not AndCode, controls this), so
  the text being read aloud may be sent to that engine/voice provider's servers. If you instead
  configure the OpenAI or ElevenLabs TTS provider in **Settings → Voice**, the text is always sent to
  that provider's API as described above.

## 6. File access

AndCode requests **all-files access** (`MANAGE_EXTERNAL_STORAGE`) so that repositories and folders
anywhere on your device (for example, under `Download` or a folder synced from a PC) can be opened
in place, without copying them into app storage first. Nothing outside AndCode's own storage is
reachable until you grant this permission from system settings.

**Once granted, the boundary is at the OS permission, not at the folder you pick.** `DeviceStorage`
bind-mounts the *entire* shared storage volume (`/sdcard`) and any additional storage volumes (SD
cards, USB drives, as `/storage`) into every local agent's Linux/Debian sandbox as soon as the
permission is held — not only the specific workspace folder you open. The workspace you select in
the folder picker is the agent's default working directory, **not an OS-level access boundary**: a
CLI running with a permission mode that allows arbitrary commands (see the in-app risk warning
before enabling Full Access) could read or write other mounted files reachable from `/sdcard` or
`/storage`, not only the ones under the folder you chose. Revoke all-files access from Android's app
settings to remove these mounts.

## 7. Diagnostics and crash reporting

AndCode uses **Firebase Crashlytics** (a Google service) for crash and non-fatal error reporting in
release builds (`CrashReporter` in `core/diagnostics`). It:

- Is **disabled by default** and shares the "Anonymous usage analytics & crash reports" opt-in in
  Settings. Nothing is collected until the user turns that setting on (in debug builds collection is
  always off regardless of the setting).
- Sends the app version, build type, and OS version as custom keys that `CrashReporter.install()`
  sets explicitly.
- Sends crash stack traces and short diagnostic log lines. Custom log lines and custom-key values
  that AndCode's own code passes through `CrashReporter.log()`/`recordException()` are run through
  redaction (`SecretRedaction`, `CrashReportSanitizer`) that strips *patterns resembling* API keys,
  tokens, `Authorization`/`Cookie` headers, quoted credential fields, URL credentials, and
  passwords before they are attached to a report, and truncates length. **This is a best-effort
  pattern match, not a guarantee that every possible credential shape is caught** — for example,
  some provider key formats not covered by the current patterns, or a key with no recognizable
  label, could slip through if it ever ended up in a log line. Fatal crashes and their exception
  messages/stack traces that Crashlytics' own SDK collects automatically (rather than through
  `CrashReporter`) are **not** run through this redaction, since they are captured by Crashlytics
  itself before AndCode's code runs.
- Does **not** receive a runtime/provider's raw error text. A session failure is reported as a fixed
  category made only of the runtime id and an identifier-shaped error type (for example
  `MessageAbortedError`); the free-form message a provider returns — which can quote prompts, model
  output, file paths and hosts — is shown on-device only.
- The Crashlytics SDK also automatically collects standard device/app/installation diagnostics
  independent of anything AndCode's code sends explicitly — for example, device model, OS version,
  app version, a Firebase installation identifier, and free/total storage and RAM at crash time. See
  Firebase's own documentation for the current complete list, since AndCode's code does not control
  this baseline collection.

Firebase Analytics is available for anonymous app-open/session and runtime outcome metrics, and is
governed by the same **disabled-by-default** opt-in as crash reporting. It does not receive prompts,
source files, model responses, tokens, or workspace paths, and the advertising ID is not collected
(`google_analytics_adid_collection_enabled=false`). As with Crashlytics, the Analytics SDK also
collects some standard device/app data on its own, independent of the events AndCode's code sends
explicitly — for example, device model, OS version, app version, and a Firebase app-instance
identifier. See Firebase's own documentation for the current complete list, since AndCode's code
does not control this baseline collection. The opt-in choice is stored locally and can be withdrawn
in Settings.

Only the `github` build flavor includes Firebase (Crashlytics and Analytics). That is the flavor of
the release APKs on GitHub, which the project's self-hosted F-Droid repository also serves. The
`fdroid` flavor — built for the official F-Droid catalog and also attached to GitHub releases as the
`-fdroid-release.apk` asset — excludes Firebase entirely: its `CrashReporter` and
`AnalyticsReporter` do nothing, so no crash reports or analytics are collected there.

**Send to developer** (Settings → Diagnostics) uploads the diagnostics report built in that sheet,
and nothing else, to this fork's own Supabase project (`myonjgeyvpugwqkegsom.supabase.co`), only when
you tap it. The report holds the app version, build type, device model, Android version, connection
and runtime status, memory and storage figures, and the full last crash record if there is one (the
sheet shows only its first lines; a stack trace can include file paths and error messages). It is
stored with a random identifier created on your device the first time you send a report, which links
your reports to each other but not to you or your accounts. As with any web request, Supabase also
sees your IP address and the time of the request. The app can only add reports; it cannot read them
back. Reports are kept until the fork's maintainer deletes them; to ask for yours to be deleted, open
an issue on the fork with the time you sent it and your device model. Both build flavors include
this button.

Crashlytics and Analytics data is governed by Google's and Firebase's own privacy terms; see
[THIRD_PARTY_SERVICES.md](THIRD_PARTY_SERVICES.md).

## 8. Scheduled tasks and background processing

Scheduled prompts (**Schedules**) run through a foreground service
(`ScheduleExecutionService`) and Android's `AlarmManager`/exact-alarm scheduling so a run can start
even if the app isn't in the foreground. A scheduled run sends the same prompt data to the same
agent/provider a manual chat message would; nothing about scheduling itself changes where data goes
(see §3). Voice/wake-word processing may similarly run as a foreground service
(`FOREGROUND_SERVICE_MICROPHONE`) while wake-word detection is enabled.

**Agent watches.** Through the built-in `and-code-watch` server (Codex gets it on its command line
rather than in its configuration) an agent can ask AndCode to tell it
when something happens: a GitHub pull request's checks finishing, a merge, a new review or comment,
a GitHub Actions run ending, new GitHub notifications, a web address answering or changing, a file
in the workspace changing, or a command started with `andcode-run` ending. The app itself does the
checking, every 30 seconds or so while it is open or an agent is working, and on an inexact
`AlarmManager` alarm otherwise (no foreground service is started for it). For the GitHub sources it
sends requests, with the GitHub token from **Settings → GitHub** when one is stored, to GitHub's API
(`api.github.com`) only; redirects are not followed, so the token goes nowhere else. While the app
is open or an agent is working, it also asks GitHub's Event Streams service (on the same
`api.github.com`, with the same token) to push a watched pull request's check, merge, close and
review events, so it can check at once instead of waiting; this needs Event Streams to be enabled
for your account, it creates a subscription to that pull request that AndCode deletes when it stops
listening, and the events are used only as a cue to check. For a web
address it fetches the address the agent gave, with no token or cookie. Watches are kept in the
app's private storage for a day after they end, with the details the checks need (repository and
number, address or file path, and conditional-request tags), never the token. When a watch ends,
AndCode can post a notification and, if the agent asked, send the chat that set it up a follow-up
message, which goes to that agent's provider like any chat message (§3).

## 9. Deleting your data

- **Sign out** of Claude Code, Codex, or Antigravity from their respective agent settings screens to
  remove their locally stored credentials (this deletes the token file inside that CLI's own rootfs).
- **Disconnect** a provider or GitHub from **Settings → Providers** / **Settings → GitHub** to
  remove the stored API key/token from `EncryptedSharedPreferences`. Disconnecting GitHub also
  restarts the local runtime so it no longer receives the token; see §2 for what can remain in
  processes that are already running and in runtime files.
- **Delete a local runtime** from **Settings → Local runtime** to remove the on-device Linux/Debian
  rootfs and everything installed inside it, including agent credentials and installed packages.
  Symbolic links are removed without being followed, so what a link points to outside the runtime
  (in device storage, for example) is left where it is.
- **Uninstalling the app** removes all app-local storage, including encrypted preferences, cached
  sessions/schedules, and the on-device runtime directories. It does not affect accounts or data
  held by third-party services themselves (e.g., your Anthropic, Google, or GitHub account).

## 10. Third-party services

Any AI provider, MCP server, GitHub, or optional voice provider you connect to AndCode is a
separate service governed by its own privacy policy and terms. See
[THIRD_PARTY_SERVICES.md](THIRD_PARTY_SERVICES.md) for the current list and what each one receives.
One periodic request the app itself makes: a plain, identifier-free download of the models.dev
price list (at most weekly, for the Usage page's list-price estimates). Prompts, chat content,
and tokens never leave the device with it.

## 11. Agent release downloads and update checks

To install an agent CLI and keep it current, AndCode looks up and downloads releases from the public
sources that publish them. These requests are separate from the prompt traffic in §3 and carry none
of it:

- **OpenCode and Antigravity:** AndCode's HTTP client asks GitHub's API (`api.github.com`) for the
  latest release of `anomalyco/opencode` and `google-antigravity/antigravity-cli`, then downloads
  the release asset GitHub names and checks it against the SHA-256 digest GitHub reports. GitHub
  may redirect that download to its own asset-storage hosts (for example
  `release-assets.githubusercontent.com`). OpenCode's first install and reinstall download the
  release pinned in the app from `github.com` without a lookup.
- **Codex:** AndCode's HTTP client asks the npm registry (`registry.npmjs.org`) for the latest
  `@openai/codex` version and that platform's package, then downloads the tarball URL the registry
  reports and checks it against the SHA-512 integrity string the registry records.
- **Claude Code:** the `wget` and `apk` tools inside the on-device sandbox download Anthropic's
  signing key, package index and package from `downloads.claude.ai`; the same `apk update` also
  refreshes the Alpine package repositories (`dl-cdn.alpinelinux.org`) the sandbox is set up with.
- **`cloudflared`** (the tool behind sharing a dev server, §12): AndCode's HTTP client asks GitHub's
  API for the latest release of `cloudflare/cloudflared` and downloads the asset for your device,
  checked against the SHA-256 digest GitHub reports.
- **`ast-grep`** (the code search tool behind the files server, installed with the development
  tools): `npm` inside the on-device sandbox downloads the version of `@ast-grep/cli` pinned in the
  app, and its platform package, from the npm registry (`registry.npmjs.org`).
- **`tgrep`** (the search index behind the files server, installed when the runtime is set up):
  `curl` inside the on-device sandbox downloads the release of `microsoft/tgrep` pinned in the app
  from GitHub (`github.com` and the download host it redirects to) and checks it against the
  SHA-256 digest pinned in the app.
- **`uv`** (the Python package manager, for the Python environments agents create; installed when
  the runtime is set up): `curl` inside the on-device sandbox downloads the release of
  `astral-sh/uv` pinned in the app from GitHub (`github.com` and the download host it redirects to)
  and checks it against the SHA-256 digest pinned in the app.
- **The syntax tree packages** (`tree-sitter` and its Kotlin grammar, behind the files server's
  reading of Kotlin; installed when the runtime is set up): `curl` inside the on-device sandbox
  downloads the release of AndCode's own repository that is pinned in the app
  (`github.com/Demonic1594/and-code` and the download host it redirects to) and checks it against
  the SHA-256 digest pinned in the app.
- **Language servers** (behind the files server's code navigation; downloaded when you choose them in
  **Settings → Local runtime** or the first-run guide, and again whenever the sandbox is rebuilt for
  a runtime that has them): `apk` inside the on-device sandbox
  downloads `gopls`, `rust-analyzer`, `cargo`, `lua-language-server`, `clangd`, `npm` and the Java
  runtime from the Alpine package repositories (`dl-cdn.alpinelinux.org`); `npm` downloads the
  versions of `pyright`, `typescript-language-server` and `typescript` pinned in the app from the npm
  registry (`registry.npmjs.org`); and `curl` downloads the release of `fwcd/kotlin-language-server`
  pinned in the app from GitHub (`github.com` and the download host it redirects to) and checks it
  against the SHA-256 digest pinned in the app.
- **Missing runtime tools:** when the app starts on a network that is not metered, an existing
  runtime that lacks a package or tool this app version installs (for example `fd`,
  universal-ctags, `ast-grep`, `tgrep`, `uv` or the syntax tree packages) gets it in the background: `apk` or `apt-get` inside
  the sandbox download packages from the Alpine or Debian repositories the sandbox is set up with,
  and `ast-grep`, `tgrep`, `uv` and the syntax tree packages come from the sources above. A failed attempt is not repeated
  for a day.

What is sent: unauthenticated HTTPS requests. The lookups AndCode's own HTTP client makes, and the
Codex download, carry `User-Agent: AndCode`; the OpenCode, Antigravity and `cloudflared` downloads
use the HTTP library's default `User-Agent`, and the sandbox tools send their own. No prompt, code, file,
workspace path, account identifier, or credential is included — in particular, the GitHub token you
may have connected in **Settings → GitHub** is not attached. As with any HTTPS request, the
destination's operator sees your IP address, the time of the request, and which release was
requested. None of these requests go to a server AndCode operates. The syntax tree packages come
from a release of AndCode's own repository, which GitHub serves as it serves the other releases;
what AndCode's maintainers can see of it is the download count GitHub shows for the file, never the
request.

When: when you install or update the agent in question, when the local runtime is set up (for
`tgrep`, `uv` and the syntax tree packages) or with the development tools (for `ast-grep`), when you install the language
servers or rebuild a sandbox that has them, at app start while an existing runtime still lacks one
of them (see "Missing runtime tools" above), and the first time you share a dev server (for `cloudflared`, which is not updated after that),
plus — for OpenCode — when you open
**Settings → Agents → OpenCode** (and again each time a runtime install, start, update or rollback
finishes while that screen is open, unless a check is already running) or tap its update check,
and when the app automatically restarts
an out-of-date local runtime (after a crash, a service restore or the watchdog), which can happen
without you opening the screen and then also updates OpenCode to the release it finds. There is no
periodic job that polls for releases. See
[Release and update lookups](docs/AUTHENTICATION_AND_DATA_FLOW.md#release-and-update-lookups) for
the exact destinations and checks, and [THIRD_PARTY_SERVICES.md](THIRD_PARTY_SERVICES.md) for each
service's terms.

## 12. Sharing a dev server

Only when you start it (the share icon beside a server's chip in a workspace terminal, then
**Start sharing**), AndCode runs `cloudflared` in the sandbox to open a Cloudflare quick tunnel to that one
port. No Cloudflare account is used, and AndCode sends Cloudflare no credential or account data.
Cloudflare gives the tunnel a random `trycloudflare.com` address; anyone with that link can reach
what the server on that port serves, through Cloudflare's network, so Cloudflare handles that
traffic, contents included, as it would for any site it serves. Nothing else on the device is
exposed. The share ends when you stop it (**Stop sharing**, or **Stop all** in the notification for
running processes), the server stops answering, the terminal closes, the tunnel exits, or after two
hours. See
[Sharing a dev server](docs/AUTHENTICATION_AND_DATA_FLOW.md#sharing-a-dev-server).

## 13. Contact

This build of AndCode is maintained on GitHub at
[Demonic1594/and-code](https://github.com/Demonic1594/and-code), a fork of
[yuga-hashimoto/and-code](https://github.com/yuga-hashimoto/and-code). Open an issue on the fork with
privacy questions or data-deletion requests related to this repository's code.
