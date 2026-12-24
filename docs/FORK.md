# Fork notes (Demonic1594/and-code)

This repository is a fork of [yuga-hashimoto/and-code](https://github.com/yuga-hashimoto/and-code).
It tracks upstream `main` and carries a small, deliberate set of customizations on top. This
page is the official list of them, so an upstream sync never drops one by accident.

## The fork's build

The debug build type is the build this fork actually installs and uses day to day. It is a
supported variant, not a leftover. It is called AndCode, like upstream's, and is told apart by its
package ID.

| Piece | File | Why |
|-------|------|-----|
| Package ID `com.amatsuhara.andcode` | `app/build.gradle.kts` (`forkApplicationId`, set in `androidComponents.onVariants` for the debug build and the fork's release) | Lives side by side with an upstream install (`com.yugahashimoto.andcode`) and keeps its own data, runtime and sign-ins. Both are labelled AndCode, in the launcher and in system settings such as accessibility, notification access and the default assistant, so tell them apart by package ID before granting either one a permission: Schedules → **Run from other apps** shows the app's own, and some devices show it in App info. `defaultConfig` keeps upstream's ID, so upstream's release build and its Firebase config are unchanged. Builds up to v1.2.29 were "AndCode LH", `com.yugahashimoto.andcode.heap`: a separate app that cannot update to this one; a Tasker task that sends `TRIGGER_SCHEDULE` to it needs the new package ID. |
| Emulator check reads the package | `scripts/ci/emulator_check.sh` (`PACKAGE` read from the APK with `aapt2`) | Upstream's script named `com.yugahashimoto.andcode`, which a build under the fork's package ID is not. It falls back to that ID when the APK cannot be read, so the change is harmless upstream. |
| Placeholder Firebase config | `app/src/debug/google-services.json` | The google-services Gradle plugin needs a client entry for the exact package name. This file carries a placeholder project with no real keys, so debug builds compile and never report to the upstream Firebase project. |
| Upstream publishing skipped | `.github/workflows/release.yml` and `fdroid-repository.yml` (`github.repository != 'Demonic1594/and-code'` in each job's `if:`) | Both publish `com.yugahashimoto.andcode`: upstream's signed release and its F-Droid repository. On 2026-12-13 an upstream sync that bumped `.release-version` made `release.yml` publish such a release here. The fork releases only through `fork-release.yml`. |
| Large heap | `android:largeHeap="true"` in `AndroidManifest.xml` | Upstream adopted this in v1.2.26, so the fork no longer carries its own copy. Listed here so nobody re-adds a duplicate. |
| Support prompt names this fork | `core/ProjectLinks.kt`, `feature/support/GitHubStarSupport.kt`, the `_fork` keys in `data/connection/SecureSettingsRepository.kt` | The **Support AndCode?** prompt of a fresh install, its star count and its check whether you already starred, and the support sheet's repository, issues and license links all lead to `Demonic1594/and-code` instead of upstream. The GitHub API paths are derived from `ProjectLinks.GITHUB_REPOSITORY`, so they cannot name another repository than the links do. The star count, the starred state and the thank-you are kept under keys with a `_fork` suffix: what an earlier build stored about upstream's repository is left there and never shown as this one's. When and whether the prompt appears is unchanged, and the legal pages still credit upstream. |

Build and install it with:

```bash
./gradlew :app:assembleGithubDebug
adb install -r app/build/outputs/apk/github/debug/app-github-debug.apk
```

CI (`.github/workflows/android.yml`) builds `assembleGithubDebug` on every PR. To get an
installable APK of the fork's build attached to a PR, add the `build-apk` label (or run the
`pr-apk-build.yml` workflow by hand); it uploads `and-code-debug-apk` and links it in a comment.

## Releases

The version comes from the upstream release last synced (see [Syncing](#syncing-with-upstream)):
`versionName` and `versionCode` in `app/build.gradle.kts`, `.release-version`, `ReleaseMetadataTest`
and the fork's notes in `fastlane/metadata/android/*/changelogs/<versionCode>.txt`; once that
is on `main`, run **Fork release** from the Actions tab. It creates the release for the tag in
`.release-version` and attaches `andcode-<tag>.apk`, the only APK the fork publishes: the release
build signed with the fork's own key, so every release installs as an update over the one before.
It is built with `-Pandcode.lhRelease=true`, which gives the release build type the debug build's
package ID, and turns off the Crashlytics mapping upload. The job copies
the placeholder `app/src/debug/google-services.json` to `app/src/githubRelease/` in its own
checkout (never committed), so this build never reports to upstream's Firebase project. It checks
the signature and that the package is `com.amatsuhara.andcode` before publishing, and attaches the
R8 mapping
(`andcode-<tag>-mapping.txt`) for reading crash stacks. No debug-signed APK is published any
more: it could not update a signed install, nor be updated by one. For a test build of a pull
request, use the `pr-apk-build.yml` artifact.

Crash and usage reporting in the signed build uses the placeholder Firebase project, so nothing is
sent to upstream's Firebase project. Collection stays off until the user opts in; the debug build
keeps both reporters off.

One-tap GitHub sign-in (**Connect GitHub** in Settings → **GitHub / Git Operations**, and in the
first-run setup) uses GitHub's device flow, which needs an OAuth app's client ID built into the APK.
The release reads it from the repository variable `FORK_GITHUB_CLIENT_ID`. Without it, Settings →
**GitHub / Git Operations** offers only sign-in with a personal access token, the first-run setup's
**Connect GitHub** button stays disabled, and the release run carries a warning. v1.2.50 was built
without it. To add it once:

1. On GitHub, open **Settings → Developer settings → OAuth Apps → New OAuth App**. Use any name (for
   example AndCode), and this repository's URL as both the homepage and the callback URL; the device
   flow never calls the callback.
2. After registering, tick **Enable Device Flow** and save. Copy the **Client ID**. The app needs
   no client secret, so do not create one for it.
3. In this repository, open **Settings → Secrets and variables → Actions → Variables** and add
   `FORK_GITHUB_CLIENT_ID` with that client ID. It is a variable, not a secret: a client ID is
   public, and it ends up inside the APK anyway.

The next release run builds it in.

The APK has a `.sha256` file. Releases up to v1.2.29 were AndCode LH
(`com.yugahashimoto.andcode.heap`), published debug-signed only: a separate app that cannot update
to the signed one.

The release needs four repository secrets; without all four the run fails before building, rather
than publishing an APK that later releases could not update. Create the keystore once, on your own
computer, and keep it out of the repository:

```bash
keytool -genkeypair -v -keystore andcode-release.jks -alias andcode \
  -keyalg RSA -keysize 4096 -validity 36500
```

This makes a PKCS12 keystore, whose key password is the store password: set
`RELEASE_KEY_PASSWORD` to the same value as `RELEASE_KEYSTORE_PASSWORD`, and `RELEASE_KEY_ALIAS`
to `andcode`.

- `RELEASE_KEYSTORE_BASE64`: the `.jks` file in base64. `base64 -w0 <file>` on Linux,
  `base64 -i <file>` on macOS, or
  `[Convert]::ToBase64String([IO.File]::ReadAllBytes("<full path>")) | Set-Clipboard` in PowerShell
  (it needs the full path to the file).
- `RELEASE_KEYSTORE_PASSWORD` and `RELEASE_KEY_ALIAS`: the release step opens the decoded keystore
  with these first, so a wrong one is named in the run log.
- `RELEASE_KEY_PASSWORD`: not checked up front; a wrong key password only fails later, in Gradle.

The log never shows any part of a secret. Set them before the first run for a tag: the release
notes are written once, when the release is created. Back up the keystore, `RELEASE_KEYSTORE_PASSWORD`,
`RELEASE_KEY_PASSWORD` and `RELEASE_KEY_ALIAS` outside the repository: a signed install only accepts
updates signed with the same key. Android does
not let a debug-signed install update to the signed one (or back), so moving between them means
uninstalling first, which removes that install's data.

`release.yml` (upstream's signed flow, which builds `com.yugahashimoto.andcode` with upstream's
Firebase project) never runs on this repository: its job is skipped here by name, whatever variables
are set, so an upstream sync that bumps `.release-version` publishes nothing. Releases of this fork
come only from `fork-release.yml`, as `com.amatsuhara.andcode`. (On other forks it is still skipped
while the `AND_CODE_GITHUB_CLIENT_ID` variable is unset.)

## Syncing with upstream

```bash
git remote add upstream https://github.com/yuga-hashimoto/and-code   # once
git fetch upstream main
git merge --no-ff upstream/main
```

Do it on a branch from `scripts/new-worktree.sh` and open a PR as usual, then **merge that PR with
a merge commit, not a squash**: the merge is what tells git which upstream commits the fork already
has, so a squashed sync makes the next one replay and conflict on everything again. Sync only what
upstream has merged into its `main`; an open upstream PR waits until it lands there.

The fork's version follows upstream's: from v1.2.49 on, a release carries the `versionName` and
`versionCode` of the upstream release it includes, not numbers of its own (1.2.30 to 1.2.48 were
skipped to get there). So when a sync brings in a new upstream release, take upstream's
`.release-version`, `versionCode`, `versionName` and the version in `ReleaseMetadataTest`, and write
the fork's own notes into that version code's `fastlane/metadata/android/*/changelogs/` file in
place of upstream's: list the fork's changes since its last release and name the upstream release
included. Check those files after every sync, not only when they conflict. After the merge, also
check that the fork's build pieces above are still present (the two publishing workflows' `if:`
guards among them) and that `AndroidManifest.xml` declares `largeHeap` exactly once.

One exception, by the owner's choice: the release that includes upstream's v1.2.53 is named v1.2.50
(`versionName` 1.2.50, with v1.2.53's `versionCode` 84, so the next release, with upstream's higher
`versionCode`, still updates it). It is also the first signed release; v1.2.29 and earlier were
AndCode LH, which it cannot update. The next release, the one that includes upstream's v1.2.54 to
v1.2.57, was renamed by the owner from v1.2.51 to v1.2.55 before it went out (`versionName` 1.2.55,
with v1.2.57's `versionCode` 88); no v1.2.51 was ever released. So until the owner says otherwise, a
release takes upstream's `versionCode` and a `versionName` the owner picks. The release after it,
v1.2.56, includes upstream's v1.2.58 (`versionName` 1.2.56, with v1.2.58's `versionCode` 89). v1.2.56.1 is a fork-only fix release with no upstream sync:
`versionName` 1.2.56.1 and `versionCode` 90, one above upstream's, so the next release that syncs
upstream needs a `versionCode` above 90 even if upstream's is not (Fork release accepts a fourth
number, `vX.Y.Z.N`, for such releases). The release after it, v1.2.65, includes upstream's v1.2.59 to
v1.2.75 (`versionName` 1.2.65, with v1.2.75's `versionCode` 106). Upstream has a v1.2.50 tag of its own (versionCode 81). `git fetch upstream main`
brings no tags, but a plain `git fetch upstream` does, and a clone that holds that tag keeps it when
it fetches `origin`; `git fetch origin tag v1.2.50` refuses to replace it. So before listing the
fork's changes since this release, run:

```bash
git tag -d v1.2.50 && git fetch origin tag v1.2.50
```

Upstream's v1.2.55 tag (versionCode 86) clashes with the fork's v1.2.55 the same way; replace it
with `git tag -d v1.2.55 && git fetch origin tag v1.2.55` before listing changes since that release.
Upstream's v1.2.56 tag (versionCode 87) does too: `git tag -d v1.2.56 && git fetch origin tag v1.2.56`,
and so does its v1.2.65 tag: `git tag -d v1.2.65 && git fetch origin tag v1.2.65`.

The fork splits upstream's `ChatViewModel` and `ChatHomeScreen` into smaller files (the stream cache,
the composer, run watch and so on), so upstream's chat changes are ported by hand at each sync.
At the v1.2.54 sync every one was ported except upstream #717 (steering held while a session and
its turn start): the fork keeps its own steering, where a prompt sent before the turn can take it
waits like a queued one. Upstream #755's card answers go out the same way, waiting for a running
turn instead of steering into it.

At the v1.2.56 sync, upstream #774 (continuing a chat on another agent) was ported with three
differences: the carried messages stay ahead of a reload through `mergeReloadedMessages`, which keeps
the `handoff:` messages already on screen in front, instead of upstream's `transcriptPrefix + reloaded`;
the handoff block is stripped where parts are built (`toChatPart`); and `continueFrom`, like the fork's
`newSession`, does not apply the preferred configuration again.

At the v1.2.57 sync, upstream #783 and #784 (a tool still running keeps the turn open) were ported to
`turnFinished` in `ChatSentTurn.kt`; the fork has no `turnIsOver`, since its post-poll settle uses
`turnFinished` too. For upstream #785, the fork's provider-key functions still save the key locally
before calling OpenCode 2.x's server, and skip that call for a provider defined in `opencode.json`.

At the v1.2.58 sync, upstream #780 (elapsed and quiet time in the processing row) was ported across
the fork's chat files: the run clock lives in `ChatRunWatch` (`quietForMs`, `noteRefreshedOutput`),
the kept start times and steered prompts in `ChatViewModel.rememberRunningChat`, the inline subagent id
in `ChatUiState`, and an answered card counts as progress in `ChatPermissions` and `ChatQuestions`.
The fork had dropped upstream's `ChatMessage.steered`; it is back, set by the fork's own
`steerIntoRunningTurn`.

At the v1.2.60 sync, upstream #794 (display equations) was ported onto the fork's CommonMark parser
rather than merged. Upstream's rule for a formula (a `$$` or `\[` line, one line of formula, the
matching `$$` or `\]` two lines below, and the renderer can draw it) is the fork's rule too. Since
CommonMark has no math, each such block is replaced by a stand-in line before the parser sees the
source and swapped for the formula after parsing, wherever the parser put it: a formula stays inside
its list item, and a link reference or a footnote defined across a formula still counts. A stand-in
the parser does not keep as a block of its own (an HTML block open above it takes the line in, and so
does a code fence the look over the lines did not see) is put back as the three lines it replaced,
so nothing of the mechanism can show. Three things differ from upstream's line parser on purpose: an
opening delimiter must stand at the left edge or within three spaces (further in it is code, where
upstream took any indentation); nothing from a code fence to its close is looked at, at any
indentation; and a `$$` that stands where no formula could start is not remembered as an opener.
Upstream's ten tests and six of the fork's are in `MarkdownDisplayMathTest.kt`; upstream keeps its ten in `MarkdownLiteTest.kt`, so a change to
them upstream shows at the next sync in that file. Three of the ten were adapted because CommonMark
reads a formula the renderer cannot draw with its brackets' backslashes gone, and one because a table
cannot begin inside a list item without a blank line before it. Upstream #796 and #797 (a provider's
models fold away in the model picker) merged as they were, with one line of the fork's beside them:
`// skipcq: KT-R1006` at the end of the `fun ModelAndRuntimePickerSheet(` line, and a note on it in
the doc comment. The function's complexity is upstream's, and DeepSource reports it as new on a pull
request that moves its lines; the skip stays when the file merges again. Upstream #781 (each chat keeps its own
reasoning effort) is not in the fork: it is written against upstream's single `ChatViewModel`, and
the fork selects models and sends turns in files of its own (`ChatModelSelection.kt`,
`ChatSentTurn.kt`), so it is ported in a change of its own. That sync brought no release: by the
owner's choice the fork stays at v1.2.56.1. Upstream's notes for its v1.2.60 sit in `91.txt` as
upstream wrote them, to be replaced before a fork release with that version code; upstream's notes
for its v1.2.59 are not in the tree at all, since the fork's own `90.txt` holds that version code.
The fork's notes for its next release name both upstream releases.

At the v1.2.75 sync, where upstream added what the fork already had, the fork's version stayed: the
drawer's deleting and archiving on the chat's own runtime (upstream #812, #817; `ChatLifecycleRepository`
does it here), the storage rows and "Clear download cache" in Diagnostics (#809, #815, part of #847;
Settings → Storage does more), the permission hook's answer format (#855) and sign-in with a GitHub
token (#860). `ContextWindowUsage` (#820) is not in the fork, since `ContextUsage` already carries what
OpenCode reports, and `RuntimeCacheGuard` has no `clear`. Upstream's clean-up of old requests (#855),
attachments, PRoot scratch and half-built environments (#803, #807, #847) is in, deleting through
`GuestFiles` where upstream used plain files. Compacting before a prompt (#820, #835, #848) lives in
`ChatPromptCompaction.kt` and applies to OpenCode only: the other agents compact on their own, so they
are not asked about either. Sub-chats in the drawer (#850) are drawn from `DrawerModel.kt` in the fork's
own rows. Upstream's long-lived guest adb server (#866) is in; `LocalRuntimeCommandRunner`
still resolves the runtime before it takes the read lock, `startBackground` included, since the provider
may take the write lock. Its history replay on the runtime's own scope (#863) is in too, under the fork's
`historyLoadLocks`, which also keep a replay out of a prompt being recorded. Upstream's notes for its
v1.2.61 to v1.2.74 sit in `92.txt` to `105.txt` as upstream wrote them; `106.txt` holds the fork's.

Upstream #791 (the stall watchdog judges only the selected runtime's own sessions) was ported
ahead of its merge upstream, at the owner's request; compare it with upstream's final version at
the next sync. It differed in two points when it was ported: the early return is a `return`
from `onStreamEvent`, which is its own function in the fork, and the port left out the
`@Suppress("LargeClass")` upstream adds, as the class is in the detekt baseline here. Compared at the
v1.2.60 sync: the logic is upstream's, line for line, and its two tests are the fork's already. One
point is left, the `return`: the suppression comes from upstream as well now
(`@Suppress("LongParameterList", "LargeClass")`), beside the baseline's entry.

Upstream #793 (deleting a chat falls back to HTTP when the on-device OpenCode lacks
`session/delete`) was ported ahead of its merge upstream, at the owner's request; compare it with
upstream's final version at the next sync. It is upstream's change with one line fewer, the import
of `OpenCodeApiException`, which the fork already had. Compared at the v1.2.60 sync: nothing differs
in what it does.

The fork maintains only `README.md` and `README.ja.md`. The other translations come from upstream
and follow it, so the "update every translation" rule in [`docs/TRANSLATION.md`](TRANSLATION.md)
does not apply to fork-only README changes. The note after the language links in the two READMEs
says this on purpose; keep it when a sync touches that line.
The fork's two READMEs also keep their own screenshot gallery folded into a `<details>` block,
unlike the always-visible gallery `docs/TRANSLATION.md` asks of upstream's READMEs; keep it folded
when a sync touches that section.

Upstream's app translations do not cover the fork's own strings. Where a language comes from
upstream without them, add them at the end of its `strings.xml` under a comment that says where
they came from; until they are translated, the English text there keeps the i18n check passing.
Persian (`values-fa/`) got them at the v1.2.48 sync, machine-translated, so a Persian speaker's
review is welcome. Keys the fork has removed are dropped from such a file too.

## Fork-only features

Features developed in this fork first are documented in [`docs/FEATURES.md`](FEATURES.md), and
the competitive research that motivated them is in
[`docs/AGENTIC_CODING_LANDSCAPE.md`](AGENTIC_CODING_LANDSCAPE.md).
