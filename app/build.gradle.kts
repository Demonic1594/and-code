import java.io.File
import java.util.zip.ZipFile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("androidx.baselineprofile")
    id("com.google.gms.google-services") apply false
    id("com.google.firebase.crashlytics") apply false
}

// The fdroid flavor's dependencies already exclude Firebase (see the "githubImplementation"
// entries below), but the google-services/crashlytics Gradle plugins process google-services.json
// project-wide regardless of flavor, so they must be skipped outright rather than merely left off
// a flavor's classpath. F-Droid's own build server builds with -Pandcode.fdroidBuild=true (see the
// `gradleprops` field this project's future fdroiddata metadata will declare) to produce a build
// with no Firebase/Google Play services code at all.
val isFdroidBuild = providers.gradleProperty("andcode.fdroidBuild").orNull.toBoolean()
if (!isFdroidBuild) {
    apply(plugin = "com.google.gms.google-services")
    apply(plugin = "com.google.firebase.crashlytics")
}

// When set, the native runtime payload (proot, libtalloc, libandroid-shmem) is built from
// source by scripts/build_android_runtime_native_debs.sh before Gradle runs, and this build
// extracts those .deb files instead of downloading them from the Termux mirror. F-Droid's
// build server and the release workflow set this; local and CI test builds keep the
// pinned-mirror path so they do not need an NDK.
val useSourceNativeLibs = providers.gradleProperty("andcode.sourceNativeLibs").orNull.toBoolean()

// The fork's signed release (see docs/FORK.md): the release build type takes the debug build's
// package ID and runtime port, so it installs as forkApplicationId and never collides with an
// upstream AndCode. Off by default, so upstream's own release build is unchanged. Set with
// -Pandcode.lhRelease=true (named after the fork's former "AndCode LH" label).
val isLhRelease = providers.gradleProperty("andcode.lhRelease").orNull.toBoolean()

// The package ID the fork's own builds install as (see docs/FORK.md). defaultConfig keeps upstream's
// ID, so upstream's release build and its Firebase config stay as they are.
val forkApplicationId = "com.amatsuhara.andcode"

val repoRoot = rootProject.projectDir
val sourceNativeDebsDir = repoRoot.resolve("build/termux-debs")
val githubClientId =
    (
        System.getenv("GITHUB_CLIENT_ID")
            ?: findProperty("GITHUB_CLIENT_ID")?.toString()
            ?: ""
    ).trim()
val generatedRuntimeAssets = rootProject.layout.buildDirectory.dir("generated/runtime-assets")
val generatedRuntimeJni = rootProject.layout.buildDirectory.dir("generated/runtime-jni")

val prepareOpenCodeRuntimeAssets =
    tasks.register<Exec>("prepareOpenCodeRuntimeAssets") {
        inputs.file(repoRoot.resolve("runtime_tools/termux_assets.py"))
        inputs.file(repoRoot.resolve("runtime_tools/termux_assets.lock.json"))
        inputs.file(repoRoot.resolve("scripts/prepare_android_runtime_assets.py"))
        outputs.dir(generatedRuntimeAssets)
        commandLine(
            "python3",
            repoRoot.resolve("scripts/prepare_android_runtime_assets.py").absolutePath,
            "--output-dir",
            generatedRuntimeAssets.get().asFile.absolutePath,
            "--lock-file",
            repoRoot.resolve("runtime_tools/termux_assets.lock.json").absolutePath,
        )
        if (useSourceNativeLibs) {
            inputs.dir(sourceNativeDebsDir)
            args("--local-debs-dir", sourceNativeDebsDir.absolutePath)
        }
    }

val prepareOpenCodeRuntimeNativeLibs =
    tasks.register<Exec>("prepareOpenCodeRuntimeNativeLibs") {
        dependsOn(prepareOpenCodeRuntimeAssets)
        inputs.dir(generatedRuntimeAssets)
        inputs.file(repoRoot.resolve("scripts/prepare_android_runtime_native_libs.py"))
        outputs.dir(generatedRuntimeJni)
        commandLine(
            "python3",
            repoRoot.resolve("scripts/prepare_android_runtime_native_libs.py").absolutePath,
            "--linux-assets-dir",
            generatedRuntimeAssets.get().asFile.absolutePath,
            "--output-dir",
            generatedRuntimeJni.get().asFile.absolutePath,
        )
    }

// The agent display helper (:agentdisplay) is built from source with the app and embedded as
// assets/agent-display/helper.apk. AndCode pushes it to the device when the user turns on background
// agent apps; nothing is downloaded at build or run time. The unsigned release APK is the input:
// app_process does not check signatures.
val generatedAgentDisplayAssets = layout.buildDirectory.dir("generated/agent-display-assets")
val embedAgentDisplayHelper =
    tasks.register<Sync>("embedAgentDisplayHelper") {
        dependsOn(":agentdisplay:assembleRelease")
        from(project(":agentdisplay").layout.buildDirectory.dir("outputs/apk/release")) {
            include("*.apk")
            rename { "helper.apk" }
        }
        into(generatedAgentDisplayAssets.map { it.dir("agent-display") })
    }

val releaseStoreFile =
    (
        System.getenv("AND_CODE_STORE_FILE")
            ?: findProperty("AND_CODE_STORE_FILE")?.toString()
    )
        ?.takeIf { it.isNotBlank() }
val releaseStorePassword =
    (
        System.getenv("AND_CODE_STORE_PASSWORD")
            ?: findProperty("AND_CODE_STORE_PASSWORD")?.toString()
    )
        ?.takeIf { it.isNotBlank() }
val releaseKeyAlias =
    (
        System.getenv("AND_CODE_KEY_ALIAS")
            ?: findProperty("AND_CODE_KEY_ALIAS")?.toString()
    )
        ?.takeIf { it.isNotBlank() }
val releaseKeyPassword =
    (
        System.getenv("AND_CODE_KEY_PASSWORD")
            ?: findProperty("AND_CODE_KEY_PASSWORD")?.toString()
    )
        ?.takeIf { it.isNotBlank() }
val hasReleaseSigning =
    listOf(
        releaseStoreFile,
        releaseStorePassword,
        releaseKeyAlias,
        releaseKeyPassword,
    ).all { !it.isNullOrBlank() } &&
        releaseStoreFile!!.let { path ->
            val resolved =
                if (File(path).isAbsolute) {
                    File(path)
                } else {
                    File(rootProject.projectDir, path)
                }
            resolved.isFile
        }

android {
    namespace = "com.yugahashimoto.andcode"
    compileSdk = 36

    // F-Droid's scanner rejects the encrypted "Dependency metadata" signing block AGP adds.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    defaultConfig {
        applicationId = "com.yugahashimoto.andcode"
        minSdk = 26
        targetSdk = 35
        versionCode = 82
        versionName = "1.2.51"
        buildConfigField("String", "GITHUB_CLIENT_ID", "\"$githubClientId\"")
        // Added to the bundled runtime manifest's port when a runtime is installed. Loopback is
        // shared by every app on the device, so a debug build installed next to a release (see
        // the debug block below) must not start its OpenCode server on the same port.
        buildConfigField("int", "LOCAL_RUNTIME_PORT_OFFSET", "0")
        buildConfigField("boolean", "IS_PLAY_DISTRIBUTION", "false")

        // The on-device runtime (see ANDROID_ABIS in scripts/prepare_android_runtime_native_libs.py)
        // only exists for these two ABIs. Without the filter JNA and Vosk drag in libraries for
        // armeabi, mips, mips64, x86 and armeabi-v7a that nothing can use.
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }
    }

    flavorDimensions += "distribution"
    productFlavors {
        // Distributed via GitHub Releases (and the self-hosted F-Droid repo built from those
        // release APKs). Includes Firebase Analytics/Crashlytics.
        create("github") {
            dimension = "distribution"
        }
        // Built from source by F-Droid's own build server for the official F-Droid catalog.
        // Firebase is excluded entirely; see the isFdroidBuild guard above and the
        // "githubImplementation" dependencies below.
        create("fdroid") {
            dimension = "distribution"
        }
    }

    if (hasReleaseSigning) {
        signingConfigs {
            create("release") {
                val storeFilePath = releaseStoreFile!!
                storeFile =
                    if (File(storeFilePath).isAbsolute) {
                        File(storeFilePath)
                    } else {
                        File(rootProject.projectDir, storeFilePath)
                    }
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
                // Some third-party app store upload verifiers (e.g. APKPure) still read the
                // signer certificate via the legacy JAR (v1) signing block. AGP omits v1 by
                // default once minSdk >= 24, so it must be requested explicitly here.
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        // Fork build: debug installs as forkApplicationId (set in androidComponents below) so it
        // sits next to an upstream release instead of replacing it. The matching placeholder
        // app/src/debug/google-services.json keeps the google-services plugin happy for that
        // package name. See docs/FORK.md before changing either.
        debug {
            buildConfigField("int", "LOCAL_RUNTIME_PORT_OFFSET", "1")
        }
        release {
            if (isLhRelease) {
                buildConfigField("int", "LOCAL_RUNTIME_PORT_OFFSET", "1")
            }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }
    testOptions {
        unitTests {
            // android.util.Log is a stub on the unit test classpath and throws on every call.
            // Returning defaults instead lets tests exercise code that logs on its error paths.
            isReturnDefaultValues = true
            // ReadmeScreenshotsTest renders real screens with Robolectric, which needs the app's resources.
            isIncludeAndroidResources = true
            // ClaudePermissionHookScriptTest runs a guest script from the assets: without this input,
            // Gradle would keep an earlier result after the script changes.
            all { test ->
                test.inputs
                    .dir("src/main/assets/scripts")
                    .withPropertyName("guestScripts")
                    .withPathSensitivity(org.gradle.api.tasks.PathSensitivity.RELATIVE)
                // LegalDisclosureComplianceTest, the license tests and AgentContextAssetTest read these
                // repository files directly: without them as inputs, a README-only (or skill-only)
                // change keeps a cached pass.
                test.inputs
                    .files(
                        rootProject.files("README.md", "README.ja.md", "pages/index.html", "THIRD_PARTY_NOTICES.md"),
                        rootProject.fileTree("THIRD_PARTY_LICENSES"),
                        fileTree("src/main/assets/legal"),
                        fileTree("src/main/assets/wakeword"),
                        fileTree("src/main/assets/agent-skills"),
                        file("src/main/assets/and-code-agent-context.md"),
                    ).withPropertyName("repositoryDocs")
                    .withPathSensitivity(org.gradle.api.tasks.PathSensitivity.RELATIVE)
                // `-Preadme.screenshots=true` renders the README's screenshots into screenshots/.
                val readmeScreenshots = providers.gradleProperty("readme.screenshots").orNull == "true"
                test.systemProperty("readme.screenshots", readmeScreenshots.toString())
                test.systemProperty("readme.screenshots.dir", rootProject.file("screenshots").absolutePath)
                if (readmeScreenshots) test.outputs.upToDateWhen { false }
            }
        }
    }
    lint {
        // The androidx.startup Initializers are deliberately not auto-started: the manifest removes
        // their <meta-data> entries with tools:node="remove" so they cannot run inside
        // InitializationProvider (which fires before Application.onCreate, where the dependencies
        // they need are built). AndCodeApplication initializes them itself instead. Without this,
        // lintVitalRelease fails the check and no release APK can be produced.
        disable += "EnsureInitializerMetadata"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    sourceSets {
        getByName("main").jniLibs.srcDir(generatedRuntimeJni)
        getByName("main").assets.srcDir(generatedAgentDisplayAssets)
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        jniLibs {
            useLegacyPackaging = true
        }
    }
    androidResources {
        noCompress += "tflite"
    }
}

// A build type cannot set a whole package ID, only a suffix, so the fork's ID is set per variant.
androidComponents {
    onVariants { variant ->
        if (variant.buildType == "debug" || (isLhRelease && variant.buildType == "release")) {
            variant.applicationId.set(forkApplicationId)
        }
    }
}

if (isLhRelease) {
    // The fork's release carries the placeholder Firebase config (see docs/FORK.md), so there is no
    // project to upload R8 mappings to; they are published with the release instead.
    tasks.matching { it.name.startsWith("uploadCrashlyticsMappingFile") }.configureEach { enabled = false }
}

tasks.named("preBuild").configure {
    dependsOn(prepareOpenCodeRuntimeNativeLibs)
    dependsOn(embedAgentDisplayHelper)
}

// AGP's ART profile compiler (profgen) produces non-deterministic assets/dexopt/baseline.prof
// binaries across build environments when R8 optimization is enabled, causing F-Droid's
// Reproducible Build verification to fail even when classes*.dex and all other APK entries match
// byte-for-byte. Skip ART profile compilation for the fdroid flavor while keeping it enabled for
// github releases.
tasks.matching { it.name.contains("Fdroid") && it.name.contains("ArtProfile") }.configureEach {
    enabled = false
}

dependencies {
    // Core Android
    implementation("androidx.core:core-ktx:1.15.0")

    // Firebase (github flavor only - the fdroid flavor ships with no Firebase/Google Play
    // services code so it can be built from source by F-Droid's own build server).
    // The last 33.x release. 34.x is a major version (it drops the KTX modules) and is a change of
    // its own.
    "githubImplementation"(platform("com.google.firebase:firebase-bom:33.16.0"))
    "githubImplementation"("com.google.firebase:firebase-analytics")
    "githubImplementation"("com.google.firebase:firebase-crashlytics")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    // LocalLifecycleOwner moved here from compose-ui, which only re-exports it now (deprecated).
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-process:2.8.7")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("androidx.savedstate:savedstate-ktx:1.2.1")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.startup:startup-runtime:1.2.0")
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")

    // Compose
    implementation(platform("androidx.compose:compose-bom:2025.07.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    // Navigation
    implementation("androidx.navigation:navigation-compose:2.8.9")

    // Networking
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:okhttp-sse:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
    implementation("org.apache.commons:commons-compress:1.28.0")
    implementation("org.tukaani:xz:1.12")

    // Markdown parsing for the chat and Markdown previews (CommonMark plus GitHub's extensions).
    // Only the parser: the app renders the result itself. Keep every commonmark artifact on one version.
    implementation("org.commonmark:commonmark:0.32.0")
    implementation("org.commonmark:commonmark-ext-gfm-tables:0.32.0")
    implementation("org.commonmark:commonmark-ext-gfm-strikethrough:0.32.0")
    implementation("org.commonmark:commonmark-ext-task-list-items:0.32.0")
    implementation("org.commonmark:commonmark-ext-footnotes:0.32.0")

    // QR code scanning for connection setup
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")

    // Encrypted SharedPreferences
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("androidx.documentfile:documentfile:1.1.0")

    // Document-start scripts and a message channel for the browser's DevTools.
    implementation("androidx.webkit:webkit:1.18.0")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    // Vosk (wake word detection). The speech model is downloaded on first use rather than
    // packaged: the smallest usable pair is about 90 MB against a 37 MB APK, and it is only
    // needed by people who switch the wake word on.
    implementation("com.alphacephei:vosk-android:0.3.75")

    // DI
    implementation("io.insert-koin:koin-android:4.0.4")
    implementation("io.insert-koin:koin-androidx-compose:4.0.4")

    // Baseline Profiles
    baselineProfile(project(":benchmark"))

    // Testing
    testImplementation("junit:junit:4.13.2")
    // Real org.json implementation for unit tests that exercise the schedule bridge protocol.
    testImplementation("org.json:json:20260814")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    // README screenshots, rendered on the JVM (ReadmeScreenshotsTest; skipped unless asked for).
    testImplementation("org.robolectric:robolectric:4.16")
    testImplementation("io.github.takahirom.roborazzi:roborazzi:1.81.0")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-compose:1.81.0")
    testImplementation(platform("androidx.compose:compose-bom:2025.07.00"))
    testImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    // The live agent tests drive the chat while an agent runs, when Compose never goes idle.
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
    androidTestImplementation(platform("androidx.compose:compose-bom:2025.07.00"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}

// Regenerates THIRD_PARTY_LICENSES/NOTICE-aggregate.txt by extracting embedded NOTICE files
// straight out of the resolved githubReleaseRuntimeClasspath artifacts (the github flavor is the
// fdroid one plus Firebase). AGP's resource merging keeps at most one arbitrarily-chosen copy of
// META-INF/NOTICE(.txt) in the final APK (pickFirst
// deduplication, not a per-artifact preservation guarantee), so the actual NOTICE text an
// artifact ships has to be read from the dependency archive itself, not from the built APK.
tasks.register("generateNoticeAggregate") {
    doLast {
        val noticeEntryNames =
            listOf("META-INF/NOTICE", "META-INF/NOTICE.txt", "META-INF/NOTICE.md", "NOTICE", "NOTICE.txt")
        val outputFile = repoRoot.resolve("THIRD_PARTY_LICENSES/NOTICE-aggregate.txt")
        val artifacts =
            configurations.getByName("githubReleaseRuntimeClasspath").incoming.artifacts.artifacts
                .sortedBy { it.id.componentIdentifier.displayName }

        fun readNoticeFrom(zip: ZipFile): Pair<String, String>? {
            for (name in noticeEntryNames) {
                val entry = zip.getEntry(name) ?: continue
                return name to zip.getInputStream(entry).bufferedReader().use { reader -> reader.readText() }.trim()
            }
            return null
        }

        val sections = mutableListOf<String>()
        artifacts.forEach { artifact ->
            val file = artifact.file
            if (!file.name.endsWith(".jar") && !file.name.endsWith(".aar")) return@forEach
            val found = mutableListOf<Pair<String, String>>()
            ZipFile(file).use { outer ->
                readNoticeFrom(outer)?.let { found += it }
                // AARs nest their compiled classes in classes.jar; NOTICE can live at either level.
                outer.getEntry("classes.jar")?.let { classesEntry ->
                    val tempJar = File.createTempFile("classes", ".jar")
                    try {
                        outer.getInputStream(classesEntry).use { input -> tempJar.outputStream().use { out -> input.copyTo(out) } }
                        ZipFile(tempJar).use { inner -> readNoticeFrom(inner)?.let { found += it } }
                    } finally {
                        tempJar.delete()
                    }
                }
            }
            if (found.isNotEmpty()) {
                val (entryName, text) = found.first()
                sections +=
                    "==== ${artifact.id.componentIdentifier.displayName} ($entryName) ====\n$text\n"
            }
        }

        outputFile.parentFile.mkdirs()
        outputFile.writeText(
            "# Aggregated NOTICE files\n" +
                "# Generated by `./gradlew :app:generateNoticeAggregate` (see scripts/generate_notice_aggregate.sh) " +
                "from the resolved githubReleaseRuntimeClasspath - do not hand-edit.\n" +
                "# Artifacts with no embedded NOTICE file are omitted; that is not a claim they have none.\n\n" +
                sections.joinToString("\n"),
        )
        println("Wrote ${sections.size} embedded NOTICE file(s) out of ${artifacts.size} artifacts to ${outputFile.path}")
    }
}

kotlin {
    // Kotlin 2.4's compiler and Gradle plugin, but 2.0's language and library API, and no newer a
    // standard library than the libraries ask for (2.1 today): lint and R8 in this Android Gradle
    // plugin cannot read Kotlin 2.4's metadata.
    coreLibrariesVersion = "2.0.21"
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        languageVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_0)
        apiVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_0)
        optIn.add("androidx.compose.material3.ExperimentalMaterial3Api")
    }
}
