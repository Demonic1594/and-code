# Third-Party Notices

AndCode includes, depends on, or downloads and runs the third-party software listed below. **This
license inventory covers those third-party components only — it is separate from, and not covered
by, AndCode's own [MIT License](LICENSE), which applies solely to this repository's Kotlin/Android
source code.** See [TRADEMARKS.md](TRADEMARKS.md) for trademark notices.

## Bundled native runtime components (PRoot / Termux-derived)

These binaries reach the APK one of two ways. The **github** flavor downloads them from the official
Termux package mirror at build time (pinned by package version and SHA-256 hash of the compiled
`.deb` in [`runtime_tools/termux_assets.lock.json`](runtime_tools/termux_assets.lock.json)). The
**fdroid** flavor compiles the same three Termux packages from source with the Android NDK, from the
pinned `termux-packages` commit declared by the fdroiddata recipe's `srclibs:` (`TermuxPackages`).
Either way they are packaged into the APK so the on-device Linux runtime can start, and AndCode does
not patch or modify these packages beyond what Termux's own packaging performs. **Full license text
for each of GPL-2.0, GPL-3.0 (which LGPL-3.0 incorporates by reference), LGPL-3.0, and the
BSD-3-Clause text used by `libandroid-shmem` is bundled verbatim, unmodified, in
[`THIRD_PARTY_LICENSES/`](THIRD_PARTY_LICENSES/) in this repository and at
`assets/legal/licenses/*.txt` inside the shipped APK** — not just linked.

| Package | Version | License (verified against upstream source, not guessed) | Copyright | Corresponding source (content-addressed) |
|---|---|---|---|---|
| `proot` | 5.1.107.105 | [GPL-2.0](THIRD_PARTY_LICENSES/GPL-2.0.txt), per [`TERMUX_PKG_LICENSE`](runtime_tools/termux-packaging-recipes/proot.build.sh) | The PRoot contributors | Upstream source archive `v5.1.107.105.zip`, SHA-256 `d41ccba799f2998b19f13b89cf1bcc756cdd1f264f8d74f41fbf6bcf77990971` (from [github.com/termux/proot](https://github.com/termux/proot/archive/v5.1.107.105.zip), tagged release, not `master`) |
| `libandroid-shmem` | 0.7 | [BSD-3-Clause](THIRD_PARTY_LICENSES/BSD-3-Clause-libandroid-shmem.txt), per [`TERMUX_PKG_LICENSE`](runtime_tools/termux-packaging-recipes/libandroid-shmem.build.sh) and the project's own `LICENSE` file | Copyright (c) 2013 Sergii Pylypenko; Copyright (c) 2017 Fredrik Fornwall | Upstream source archive `v0.7.tar.gz`, SHA-256 `1e5ff8459bc0a8c229dd8a94b27d119987e09ef3414331c2b5ebfff20b98e867` (from [github.com/termux/libandroid-shmem](https://github.com/termux/libandroid-shmem/archive/refs/tags/v0.7.tar.gz), tagged release, not `master`) |
| `libtalloc` | 2.6.0 | [LGPL-3.0-or-later](THIRD_PARTY_LICENSES/LGPL-3.0.txt) for the actual runtime library. Termux's own packaging metadata tags the *package* `GPL-3.0` (a coarser, package-level tag), but the shared library source itself (`talloc.c`/`talloc.h`, the only files that become `libtalloc.a`/`libtalloc.so`) carries its own header: *"the following LGPL license applies to the talloc library. This does NOT imply that all of Samba is released under the LGPL"* — version 3 or later. Resolved; no longer `REQUIRES_LICENSE_REVIEW`. | Copyright (C) Andrew Tridgell 2004; Copyright (C) Stefan Metzmacher 2006 | Upstream source archive `talloc-2.6.0.tar.gz`, SHA-256 `26e4cfaaf37ef924b453079fcc08ef5deb612caf6579b11fe29ebedd6f60d93d` (from [samba.org/ftp/talloc](https://www.samba.org/ftp/talloc/talloc-2.6.0.tar.gz), versioned release path, not a mutable branch) |

The fdroid flavor compiles all three from the pinned `TermuxPackages` commit, which can lag the
mirror by a few versions (currently `proot` 5.1.107.94, `libtalloc` 2.4.3, `libandroid-shmem` 0.7).

**Packaging recipes, mirrored (not just linked):** the exact `TERMUX_PKG_*` build recipe used for
each package above — the thing that actually produces the `.deb` pinned by hash in
`termux_assets.lock.json` — is copied verbatim into
[`runtime_tools/termux-packaging-recipes/`](runtime_tools/termux-packaging-recipes/) in this
repository, as retrieved from `termux/termux-packages` (the retrieval date, and for the recipes
refreshed here the exact commit, are recorded in each file's header). This exists specifically so
the corresponding-source reference does not depend on the upstream `termux-packages` repository's
mutable `master` branch continuing to show the same content in the future; the recipe as it existed
at the time these exact binaries were built is preserved here.

**Source availability — what is provided today, and what is `REQUIRES_LICENSE_REVIEW`:**

- *Provided:* the exact, versioned, content-addressed upstream source archive for each package
  (verifiable by the SHA-256 shown, independent of any branch or tag being later force-moved), and
  the exact `TERMUX_PKG_*` recipe file for each package, mirrored as retrieved from
  `termux/termux-packages` (see each file's header).
- *Not yet provided, and not claimed to be complete:* the recipe files above are not self-contained.
  They call into the broader `termux-packages` **build framework** — `termux_step_*` helper
  functions, environment set up by the framework's own scripts, the `termux-chroot` template file
  `proot`'s recipe references, and the cross-compilation toolchain — none of which is vendored into
  this repository. Nor has this project independently confirmed that the `termux-packages` `master`
  commit these recipes were retrieved from is the *exact* commit that produced the
  specific `.deb` binaries pinned by SHA-256 in `termux_assets.lock.json` (Termux does not publish a
  per-package-build commit pin in the `.deb` itself, and this project has not yet cross-referenced
  `termux-packages`' commit history against the pinned hashes to establish that link).

**Because of the gaps above, this project does not assert that the corresponding-source obligation
for `proot`, `libandroid-shmem`, or `libtalloc` under GPLv2 §3(a)/(b) or LGPLv3 is fully satisfied
yet — this is flagged `REQUIRES_LICENSE_REVIEW`, not resolved.** Until it is fully resolved by either
(a) identifying and pinning the exact `termux-packages` commit and vendoring the complete build
framework/toolchain instructions needed to reproduce the pinned binaries, or (b) rebuilding these
three packages from source under this project's own pinned, fully self-contained build process, the
following stands as a GPLv2 §3(b)-style written offer for these three packages specifically: **on
request (open an issue at [Demonic1594/and-code](https://github.com/Demonic1594/and-code/issues)),
for at least three years from the release you obtained, this project will provide, at no more than
the cost of physically performing the distribution, a complete machine-readable copy of the
corresponding source it is able to identify or reconstruct for the pinned `proot`, `libandroid-shmem`,
and `libtalloc` binaries in that release.**

## Coding agent binaries downloaded and run on-device

Not bundled in the APK — downloaded from the official distribution channel at first setup/update
and verified by checksum before use. See
[docs/AUTHENTICATION_AND_DATA_FLOW.md](docs/AUTHENTICATION_AND_DATA_FLOW.md) for how each is
installed and run.

| Component | Source | License | Notes |
|---|---|---|---|
| OpenCode | `github.com/anomalyco/opencode` releases (musl Linux binary; URL/version pinned in [`app/src/main/assets/local-runtime-manifest.json`](app/src/main/assets/local-runtime-manifest.json)) | See [anomalyco/opencode](https://github.com/anomalyco/opencode) for the current license | AndCode integrates OpenCode as an independent third-party coding agent runtime; not affiliated with the OpenCode project |
| Claude Code | `downloads.claude.ai/claude-code/apk/latest` (Anthropic's official Alpine package repository, signature-verified) | Proprietary; governed by Anthropic's own Claude Code terms | Official CLI, unmodified; AndCode does not fork or re-host it |
| Google Antigravity CLI | `github.com/google-antigravity/antigravity-cli` releases (newest release resolved at install time; offline fallback pinned in `AntigravityManifest.kt`, currently 1.5.27) | Proprietary; governed by Google Antigravity's own terms | Official CLI, unmodified; AndCode does not fork or re-host it |

## Base Linux root filesystems

| Component | Source | License | Notes |
|---|---|---|---|
| Alpine Linux minirootfs | `dl-cdn.alpinelinux.org` (version pinned in [`local-runtime-manifest.json`](app/src/main/assets/local-runtime-manifest.json), currently 3.24.1) | Each Alpine package keeps its own upstream license (mix of MIT, BSD, GPL, and others); see [alpinelinux.org](https://alpinelinux.org/) and each package's `APKINDEX`/`.PKGINFO` metadata | Used as the rootfs for OpenCode and Claude Code |
| Debian Bookworm rootfs (bootstrap + packages) | Official Debian mirrors (`deb.debian.org`, `security.debian.org`), fetched via `apt` at setup time — see `DebianRootfsInstaller.kt` | Each Debian package keeps its own upstream license (mix of GPL, LGPL, MIT, BSD, and others); see [debian.org/legal](https://www.debian.org/legal/) | Used only for the Antigravity CLI, which requires glibc |

## Language servers and what they run on (downloaded at runtime, not bundled)

Not part of the APK. The user asks for them — **Local runtime** in Settings, or the first-run guide —
and the tools inside the on-device sandbox fetch them from the sources below; the versions and the
digest are pinned in [`GuestLanguageServers.kt`](app/src/main/java/com/yugahashimoto/andcode/runtime/local/GuestLanguageServers.kt).

| Component | Source | License |
|---|---|---|
| `gopls` | Alpine package | BSD-3-Clause |
| `rust-analyzer` | Alpine package | MIT OR Apache-2.0 |
| `cargo` | Alpine package | MIT OR Apache-2.0, with Unlicense code |
| `rust-src` (the Rust sources rust-analyzer reads a workspace with) | Alpine package | Several, as the package's own metadata records |
| `clangd` (`clang22-extra-tools`, with LLVM) | Alpine package | Apache-2.0 with LLVM exception |
| `lua-language-server` | Alpine package | MIT |
| Node.js and `npm` | Alpine packages | MIT (Node.js); Artistic-2.0 (`npm`) |
| OpenJDK 17 runtime (`openjdk17-jre-headless`) | Alpine package | GPL-2.0 with Classpath exception |
| `pyright` | `pyright@1.1.414` from the npm registry | MIT |
| `typescript-language-server` | `typescript-language-server@6.1.0` from the npm registry | Apache-2.0 |
| TypeScript | `typescript@5.9.2` from the npm registry | Apache-2.0 |
| `kotlin-language-server` | Release 1.3.13 archive from `github.com/fwcd/kotlin-language-server/releases`, checked against the SHA-256 digest pinned in the app | MIT; the server jars in the archive keep their own licenses, listed in its `licenseReport.html` |

The Alpine packages come from `dl-cdn.alpinelinux.org`, as the root filesystem above does.

## Python package manager (downloaded at runtime, not bundled)

Not part of the APK. Installed into the guest at setup, and again by the start-up check for an
environment set up before it joined the install. The version and the digests are pinned in
[`GuestSearchTools.kt`](app/src/main/java/com/yugahashimoto/andcode/runtime/local/GuestSearchTools.kt).

| Component | Source | License |
|---|---|---|
| `uv` and `uvx` | Release 0.14.0 archives from `github.com/astral-sh/uv/releases`: the musl build on Alpine, the glibc build on Debian, each checked against the SHA-256 digest pinned in the app | MIT OR Apache-2.0 |

## Syntax trees for the files server (downloaded at runtime, not bundled)

Not part of the APK. The and-code-files MCP server reads a source file's definitions from its syntax tree with
the Python packages below, one for each language beside `tree-sitter` itself, installed into the guest at setup and
again by the start-up check for an environment that lacks them or has an older set. It reads Kotlin with them so
far; the other grammars come in the same archive. No distribution packages them and PyPI has no musl arm64 build of
several, so this repository's own workflow (`.github/workflows/file-tools-deps.yml`) builds them from their published
sources for each guest and attaches them to a pre-release. The release and each archive's SHA-256 digest are pinned in
[`GuestSearchTools.kt`](app/src/main/java/com/yugahashimoto/andcode/runtime/local/GuestSearchTools.kt).

| Component | Source | License |
|---|---|---|
| `tree-sitter` 0.27.0, the Python binding | `tree-sitter-0.27.0.tar.gz` on PyPI, built for CPython 3.11 to 3.15 into `/usr/local/lib/andcode/syntax` | MIT; the licence travels in each archive as `tree_sitter-0.27.0.dist-info/licenses/LICENSE` |
| `tree-sitter-kotlin` 1.1.0, the Kotlin grammar | `tree_sitter_kotlin-1.1.0.tar.gz` on PyPI with the C sources of the crate `tree-sitter-kotlin-ng` 1.1.0, built once against the stable ABI | MIT; `tree_sitter_kotlin-1.1.0.dist-info/licenses/LICENSE` in the archive |
| `tree-sitter-java` 0.23.5, the Java grammar | `tree_sitter_java-0.23.5.tar.gz` on PyPI with the C sources of the crate `tree-sitter-java` 0.23.5, built the same way | MIT; `tree_sitter_java-0.23.5.dist-info/licenses/LICENSE` in the archive |
| `tree-sitter-python` 0.25.0, the Python grammar | `tree_sitter_python-0.25.0.tar.gz` on PyPI with the C sources of the crate `tree-sitter-python` 0.25.0, built the same way | MIT; `tree_sitter_python-0.25.0.dist-info/licenses/LICENSE` in the archive |
| `tree-sitter-javascript` 0.25.0, the JavaScript grammar | `tree_sitter_javascript-0.25.0.tar.gz` on PyPI with the C sources of the crate `tree-sitter-javascript` 0.25.0, built the same way | MIT; `tree_sitter_javascript-0.25.0.dist-info/licenses/LICENSE` in the archive |
| `tree-sitter-typescript` 0.23.2, the TypeScript grammar | `tree_sitter_typescript-0.23.2.tar.gz` on PyPI with the C sources of the crate `tree-sitter-typescript` 0.23.2, built the same way | MIT; `tree_sitter_typescript-0.23.2.dist-info/licenses/LICENSE` in the archive |
| `tree-sitter-go` 0.25.0, the Go grammar | `tree_sitter_go-0.25.0.tar.gz` on PyPI with the C sources of the crate `tree-sitter-go` 0.25.0, built the same way | MIT; `tree_sitter_go-0.25.0.dist-info/licenses/LICENSE` in the archive |
| `tree-sitter-rust` 0.24.2, the Rust grammar | `tree_sitter_rust-0.24.2.tar.gz` on PyPI with the C sources of the crate `tree-sitter-rust` 0.24.2, built the same way | MIT; `tree_sitter_rust-0.24.2.dist-info/licenses/LICENSE` in the archive |
| `tree-sitter-c` 0.24.2, the C grammar | `tree_sitter_c-0.24.2.tar.gz` on PyPI with the C sources of the crate `tree-sitter-c` 0.24.2, built the same way | MIT; `tree_sitter_c-0.24.2.dist-info/licenses/LICENSE` in the archive |
| `tree-sitter-cpp` 0.23.4, the C++ grammar | `tree_sitter_cpp-0.23.4.tar.gz` on PyPI with the C sources of the crate `tree-sitter-cpp` 0.23.4, built the same way | MIT; `tree_sitter_cpp-0.23.4.dist-info/licenses/LICENSE` in the archive |
| `tree-sitter-c-sharp` 0.23.5, the C# grammar | `tree_sitter_c_sharp-0.23.5.tar.gz` on PyPI with the C sources of the crate `tree-sitter-c-sharp` 0.23.5, built the same way | MIT; `tree_sitter_c_sharp-0.23.5.dist-info/licenses/LICENSE` in the archive |

## Gradle / Android dependencies

The `githubReleaseRuntimeClasspath` Gradle configuration (the github flavor: the fdroid one plus
Firebase) — everything actually resolved into a release
build, direct **and** transitive — has ~190 distinct artifacts as of this writing. Rather than a
hand-maintained table (which drifted from reality before: it previously listed Gson as a direct
dependency, which it isn't, and omitted `org.tukaani:xz`, which is actually resolved), the authoritative, generated list is committed at
[`THIRD_PARTY_LICENSES/release-dependencies-releaseRuntimeClasspath.txt`](THIRD_PARTY_LICENSES/release-dependencies-releaseRuntimeClasspath.txt).
Regenerate it with:

```bash
./scripts/generate_dependency_report.sh
```

and diff the result before releasing if `app/build.gradle.kts` changed. The table below is a
**curated summary of the most relevant/highest-profile entries** from that generated list, not a
claim that it is exhaustive — consult the generated file for the complete set.

| Dependency | Version | License |
|---|---|---|
| AndroidX Core, Lifecycle, Activity Compose, Navigation Compose, Compose BOM, Security Crypto, DocumentFile, WebKit, Startup, Profileinstaller, DataStore | `core-ktx:1.15.0`, `lifecycle:2.8.7`, `activity-compose:1.10.1`, `navigation-compose:2.8.9`, `compose-bom:2025.07.00`, `security-crypto:1.1.0-alpha06`, `documentfile:1.1.0`, `webkit:1.18.0`, `datastore:1.1.3` | Apache License 2.0 — [developer.android.com/jetpack](https://developer.android.com/jetpack) |
| OkHttp / OkHttp-SSE / Okio | `okhttp:4.12.0`, `okio:3.4.0`/`3.6.0` | Apache License 2.0 — [square.github.io/okhttp](https://square.github.io/okhttp/) |
| kotlinx.serialization (JSON) | `1.8.1` | Apache License 2.0 — [github.com/Kotlin/kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization) |
| ZXing (`com.journeyapps:zxing-android-embedded`, `com.google.zxing:core`) | `zxing-android-embedded:4.3.0`, `core:3.4.1` | Apache License 2.0 — [github.com/journeyapps/zxing-android-embedded](https://github.com/journeyapps/zxing-android-embedded), [github.com/zxing/zxing](https://github.com/zxing/zxing) |
| Apache Commons Compress, Commons Codec, Commons IO, Commons Lang3 | `commons-compress:1.28.0`, `commons-codec:1.19.0`, `commons-io:2.20.0`, `commons-lang3:3.18.0` | Apache License 2.0 — [commons.apache.org](https://commons.apache.org/) |
| **`org.tukaani:xz`** (used by `commons-compress` for `.xz` archive support) | `1.12` | 0BSD, a public-domain-style permissive license ("Permission to use, copy, modify, and/or distribute this software for any purpose with or without fee is hereby granted"), per the project's own `COPYING` file — [github.com/tukaani-project/xz-java](https://github.com/tukaani-project/xz-java) |
| commonmark-java (`commonmark`, `commonmark-ext-gfm-tables`, `commonmark-ext-gfm-strikethrough`, `commonmark-ext-task-list-items`, `commonmark-ext-footnotes`), the Markdown parser for the chat and Markdown previews | `0.32.0` | BSD-2-Clause, Copyright (c) 2015, Atlassian Pty Ltd — full text at [`THIRD_PARTY_LICENSES/BSD-2-Clause-commonmark-java.txt`](THIRD_PARTY_LICENSES/BSD-2-Clause-commonmark-java.txt) and `assets/legal/licenses/BSD-2-Clause-commonmark-java.txt` in the APK — [github.com/commonmark/commonmark-java](https://github.com/commonmark/commonmark-java) |
| Kotlin stdlib / Kotlin Gradle plugins | `stdlib 2.1.20`, `plugins 2.4.21` | Apache License 2.0 — [kotlinlang.org](https://kotlinlang.org/) |
| kotlinx.coroutines (Android, core, Play Services interop) | `1.10.2` | Apache License 2.0 — [github.com/Kotlin/kotlinx.coroutines](https://github.com/Kotlin/kotlinx.coroutines) |
| Koin (`koin-android`, `koin-androidx-compose`, `koin-core`) | `4.0.4` | Apache License 2.0 — [insert-koin.io](https://insert-koin.io/) |
| **`com.alphacephei:vosk-android`** (wake-word speech recognition; bundles Kaldi) | `0.3.75` | Apache License 2.0 — [github.com/alphacep/vosk-api](https://github.com/alphacep/vosk-api) |
| Google Play Services (`play-services-basement`, `play-services-tasks`), Firebase Android SDK (BOM + Crashlytics/Installations/DataTransport client libraries), Google Tink, `com.google.android.odml:image`, Guava `listenablefuture`, Gson (transitive via Play Services) | `firebase-bom:33.16.0` and related, `tink-android:1.8.0`, `gson:2.8.9` | Apache License 2.0 for these client SDKs; the **Firebase Crashlytics service** they talk to is a proprietary Google service governed by the [Firebase Terms of Service](https://firebase.google.com/terms) (see [THIRD_PARTY_SERVICES.md](THIRD_PARTY_SERVICES.md)) |
| AndroidX Test / Espresso, JUnit 4, MockWebServer, `kotlinx-coroutines-test` (test only, not shipped in a release APK) | various | Apache License 2.0 (AndroidX Test/Espresso, MockWebServer, coroutines-test) / Eclipse Public License 1.0 (JUnit 4 — [junit.org/junit4](https://junit.org/junit4/)) |

Apache License 2.0's full text is bundled at
[`THIRD_PARTY_LICENSES/Apache-2.0.txt`](THIRD_PARTY_LICENSES/Apache-2.0.txt) and
`assets/legal/licenses/Apache-2.0.txt` inside the APK, covering the dependencies above.

**NOTICE files are not preserved in the built APK and must be aggregated separately.** An earlier
version of this document claimed that Gradle keeps each dependency's `META-INF/NOTICE` file intact
in the final package; that was checked against the actual `and-code-debug` CI artifact and found to
be false. AGP's resource merging deduplicates files that collide under `META-INF/NOTICE*` across
dependencies by keeping a single, arbitrarily-chosen copy (a "pick first" rule, not per-artifact
preservation) — inspecting the built APK showed only `okhttp3/internal/publicsuffix/NOTICE`
survived; the Apache Commons artifacts' own `NOTICE` files did not make it into the APK at all.

The actual NOTICE text for every `githubReleaseRuntimeClasspath` artifact that ships one is aggregated,
straight out of the dependency archives (not the built APK), at
[`THIRD_PARTY_LICENSES/NOTICE-aggregate.txt`](THIRD_PARTY_LICENSES/NOTICE-aggregate.txt) and
`assets/legal/notice_aggregate.md` inside the APK, reachable from the in-app Legal screen. As of
this writing that is `commons-codec`, `commons-io`, `commons-compress`, and `commons-lang3` — all
four are the standard "Copyright The Apache Software Foundation" boilerplate NOTICE, not a notice
of any modification. Regenerate it after any dependency change with:

```bash
./scripts/generate_notice_aggregate.sh
```

and re-copy the result into `app/src/main/assets/legal/notice_aggregate.md` before releasing (a
test enforces the two stay byte-for-byte identical). An artifact absent from the aggregate is not
a claim that it ships no NOTICE file — only that none of the standard `NOTICE`/`NOTICE.txt` entry
names were found at the top level of its jar/aar or its nested `classes.jar`.

## Code adapted into the bundled guest scripts

`app/src/main/assets/scripts/andcode-files-git.py` (the `files_git_*` tools) decides which files
are lockfiles or generated with name patterns adapted from GitHub Linguist's
`lib/linguist/generated.rb` — [github-linguist/linguist](https://github.com/github-linguist/linguist),
MIT License, Copyright (c) 2017 GitHub, Inc. The script carries that copyright and permission
notice in its header.

## Bundled price catalog (models.dev snapshot)

`app/src/main/assets/pricing/models-dev-snapshot.json` is a filtered snapshot of the
[models.dev](https://models.dev) model-price database (provider, model, and per-million-token
prices only, generated from `https://models.dev/api.json`): the seed of the Usage page's
"≈ at list prices" estimates until the first weekly refresh replaces it on the device. The
database and its code are MIT licensed — [anomalyco/models.dev](https://github.com/anomalyco/models.dev)
(LICENSE, Copyright (c) 2025 models.dev). Attribution here satisfies the license; the snapshot
contains no third-party code.

## Code adapted from androidperf (MIT)

The `dumpsys meminfo` App Summary and `dumpsys gfxinfo` summary parsing in
`app/src/main/java/com/yugahashimoto/andcode/feature/androidcontrol/AdbPerfParsers.kt` (behind the
`android_adb_app_perf` agent tool) is adapted from
[jitinsharma/androidperf](https://github.com/jitinsharma/androidperf), under this license:

```
MIT License

Copyright (c) 2026 Jitin Sharma

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

## Dependency lookup server (adapted from RTFD)

`app/src/main/assets/scripts/andcode-deps-mcp.py`, the built-in `and-code-deps` MCP server, is
AndCode's own code. Its table of README sections to show when no question is asked
(`DEFAULT_SECTIONS`) is adapted from the section priority keywords of
[aserper/RTFD](https://github.com/aserper/RTFD), MIT licensed (Copyright (c) Amit Serper, per its
`pyproject.toml`). No other RTFD code is included.
## Loose matching in the file-editing tool (opencode)

`app/src/main/assets/scripts/andcode-files-edit.py` (the `files_edit` tool) finds old text that
has no exact match with strategies adapted from opencode's edit tool: lines with their edge
whitespace trimmed, whitespace collapsed, indentation ignored, the whole text trimmed, and a block
known by its first and last lines. These five of opencode's nine strategies are rewritten in
Python from [anomalyco/opencode](https://github.com/anomalyco/opencode)
(`packages/opencode/src/tool/edit.ts`), which is MIT licensed (LICENSE, Copyright (c) 2025
opencode); the block one is tried last here and third there. The full MIT notice is kept at the
top of the script.

## Bundled fonts

| Font | Version | License |
|---|---|---|
| JetBrains Mono (NL, Regular and Bold), used for code, diffs and the terminal | `2.304` | SIL Open Font License 1.1 — [github.com/JetBrains/JetBrainsMono](https://github.com/JetBrains/JetBrainsMono) |

The font files ship unmodified at `res/font/jetbrains_mono_*.ttf`. The OFL text is bundled at
[`THIRD_PARTY_LICENSES/OFL-1.1-JetBrainsMono.txt`](THIRD_PARTY_LICENSES/OFL-1.1-JetBrainsMono.txt)
and `assets/legal/licenses/OFL-1.1-JetBrainsMono.txt` inside the APK.

## Wake-word speech model (downloaded at runtime, not bundled)

The on-device wake word is recognised with [Vosk](https://github.com/alphacep/vosk-api)
(`com.alphacephei:vosk-android`), which is **Apache License 2.0** — full text bundled at
[`THIRD_PARTY_LICENSES/Apache-2.0.txt`](THIRD_PARTY_LICENSES/Apache-2.0.txt). Vosk in turn builds on
[Kaldi](https://github.com/kaldi-asr/kaldi), also Apache-2.0.

The speech model Vosk loads is **not part of the APK**. It is downloaded from
[alphacephei.com/vosk/models](https://alphacephei.com/vosk/models) the first time the wake word is
switched on, into the app's private storage, and can be removed again from voice settings. The
models offered are:

| Model | Download | License |
|---|---|---|
| `vosk-model-small-en-us-0.15` (English, ~40 MB) | [alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip](https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip) | Apache License 2.0, per the model list published by the Vosk project |
| `vosk-model-small-ja-0.22` (Japanese, ~48 MB) | [alphacephei.com/vosk/models/vosk-model-small-ja-0.22.zip](https://alphacephei.com/vosk/models/vosk-model-small-ja-0.22.zip) | Apache License 2.0, per the model list published by the Vosk project |

No hash is pinned for these files because they are fetched from the vendor at runtime rather than
redistributed by this project; the archive is validated structurally (it must unpack to the
expected model directory) before it is used, and is discarded if it does not.

Because nothing is redistributed and both the library and the models are Apache-2.0, the wake-word
feature carries no `REQUIRES_LICENSE_REVIEW` flag. Downloading is subject to whatever terms the
Vosk project applies to its own hosting.

**This replaces the previous openWakeWord implementation**, whose three bundled `.tflite` model
files were licensed CC BY-NC-SA 4.0 (Attribution-**NonCommercial**-ShareAlike) and were flagged
`REQUIRES_LICENSE_REVIEW` here, because this project could not determine which downstream uses
would qualify as NonCommercial. Those files and the `org.tensorflow:tensorflow-lite` dependency
that ran them have been removed, so that question no longer arises.

## Built-in tool scripts adapted from MIT-licensed projects

| AndCode file | Adapted from | License |
|---|---|---|
| `app/src/main/assets/scripts/andcode-mcp-lazy.sh` (installed as `/usr/local/bin/andcode-mcp-lazy`): starts a built-in MCP server only when a tool is first called | [developit/mcp-later](https://github.com/developit/mcp-later) by Jason Miller | MIT, per the project's `package.json` (the repository has no separate LICENSE file) |

The idea (answer `initialize` and `tools/list` from a cache, start the real server on the first
other request) comes from mcp-later; the script is a rewrite, not a copy. The MIT permission notice:

> Copyright (c) Jason Miller
>
> Permission is hereby granted, free of charge, to any person obtaining a copy of this software and
> associated documentation files (the "Software"), to deal in the Software without restriction,
> including without limitation the rights to use, copy, modify, merge, publish, distribute,
> sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is
> furnished to do so, subject to the following conditions:
>
> The above copyright notice and this permission notice shall be included in all copies or
> substantial portions of the Software.
>
> THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT
> NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND
> NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM,
> DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT
> OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.

## Autopilot fix steps (adapted from OpenHands "iterate")

The steps AndCode's autopilot sends an agent when a pull request's checks fail
(`app/src/main/java/com/yugahashimoto/andcode/feature/watch/AutopilotLoop.kt`, `fixPrompt`) adapt how
the "iterate" skill of [OpenHands/extensions](https://github.com/OpenHands/extensions)
(`skills/iterate/SKILL.md`) tells a failure caused by the branch from a flaky or unrelated one, and
when to re-run instead of fix. The loop itself (waiting, fix budget, re-run budget, notifications)
is AndCode's own code. OpenHands/extensions is MIT licensed:

```
MIT License

Copyright (c) 2025 OpenHands

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

## Generating a full SBOM

For a machine-readable inventory of every resolved Gradle dependency (including transitive ones not
itemized above), see [`scripts/generate_dependency_report.sh`](scripts/generate_dependency_report.sh)
and its committed output at
[`THIRD_PARTY_LICENSES/release-dependencies-releaseRuntimeClasspath.txt`](THIRD_PARTY_LICENSES/release-dependencies-releaseRuntimeClasspath.txt).

Optional: use [Syft](https://github.com/anchore/syft) or the Gradle CycloneDX plugin in CI for
SPDX/CycloneDX output.

## In-app access

This file, along with [PRIVACY.md](PRIVACY.md), [TERMS.md](TERMS.md),
[THIRD_PARTY_SERVICES.md](THIRD_PARTY_SERVICES.md), [TRADEMARKS.md](TRADEMARKS.md), and
[docs/AUTHENTICATION_AND_DATA_FLOW.md](docs/AUTHENTICATION_AND_DATA_FLOW.md), is bundled into the
APK as an asset and reachable offline from **Settings → Legal & Privacy → Open-source Licenses**.
The full GPL-2.0, GPL-3.0, LGPL-3.0, BSD-3-Clause, and OFL-1.1 license texts referenced above are bundled at
`assets/legal/licenses/*.txt` inside the same APK (extractable with e.g. `unzip -p app.apk
assets/legal/licenses/GPL-2.0.txt`), and at [`THIRD_PARTY_LICENSES/`](THIRD_PARTY_LICENSES/) in this
source repository.
