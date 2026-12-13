package com.yugahashimoto.andcode.feature.androidcontrol

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * The Android testing tools of the `and-code-android` server, run over Wireless ADB: open a deep
 * link and check the app survived it, read one app's crashes and logs, run instrumentation tests,
 * reset a debug build's data, and dump the on-screen UI tree.
 *
 * Each step runs one `adb` command through [AndroidControlExecutor.adbToFile], which writes the
 * output to a file under the workspace: shell results are otherwise cut to a few thousand
 * characters, too few for a UI dump or a test run. Everything the agent passes in is checked
 * against a strict pattern before it reaches a shell, so no value needs quoting beyond the fixed
 * quotes written here.
 */
@Suppress("TooManyFunctions")
internal class AdbDevTools(
    private val workspaceDir: File,
    private val executor: AndroidControlExecutor,
    private val clock: () -> Long,
    private val sleep: (Long) -> Unit,
) {
    private val sequence = AtomicInteger()

    fun execute(
        op: String,
        args: JSONObject,
    ): JSONObject? =
        when (op) {
            "adbOpenLink" -> openLink(args)
            "adbAppLogs" -> appLogs(args)
            "adbRunTests" -> runTests(args)
            "adbClearAppData" -> clearAppData(args)
            "adbUiDump" -> uiDump(args)
            else -> null
        }

    private fun openLink(args: JSONObject): JSONObject {
        val uri = string(args, "uri")
        val activity = string(args, "activity")
        val packageName = string(args, "packageName")
        require(uri != null || activity != null) { "give uri, activity, or both" }
        uri?.let {
            require(isSafeUri(it)) { "uri must be scheme:..., at most $MAX_URI_LENGTH characters, without spaces, quotes, \$, ` or \\" }
        }
        activity?.let { require(COMPONENT.matches(it)) { "activity must look like com.example.app/.MainActivity" } }
        packageName?.let(::requirePackage)
        val waitMs = int(args, "crashCheckMs", DEFAULT_CRASH_CHECK_MS).coerceIn(0, MAX_CRASH_CHECK_MS)

        val command =
            buildString {
                append("am start -W")
                activity?.let { append(" -n ").append(it) }
                uri?.let { append(" -a android.intent.action.VIEW -d \"").append(it).append('"') }
                if (activity == null && packageName != null) append(' ').append(packageName)
            }
        val startedAt = clock()
        val launch = AdbLogParsers.amStartResult(shell(command, OPEN_LINK_TIMEOUT_SECONDS, "start").output)
        val appPackage =
            packageName ?: activity?.substringBefore('/')
                ?: launch.optString("activity").substringBefore('/').takeIf(PACKAGE::matches)
        if (waitMs > 0 && appPackage != null && launch.optString("status") != "error") {
            sleep(waitMs.toLong())
            val parts = shell("pidof $appPackage; echo $SPLIT; $CRASH_LOG", CHECK_TIMEOUT_SECONDS, "check").output.split(SPLIT)
            val crashes =
                AdbLogParsers.crashes(parts.getOrElse(1) { "" }, appPackage)
                    .filter { (it.timeMillis ?: 0L) >= startedAt - CLOCK_SLACK_MILLIS }
            launch
                .put("package", appPackage)
                .put("running", parts.first().trim().isNotEmpty())
                .put("crashed", crashes.isNotEmpty())
            if (crashes.isNotEmpty()) launch.put("crashes", JSONArray(crashes.map(AppCrash::toJson)))
        }
        return ok(launch)
    }

    private fun appLogs(args: JSONObject): JSONObject {
        val packageName = requirePackage(requiredString(args, "packageName"))
        val lines = int(args, "lines", DEFAULT_LOG_LINES).coerceIn(1, MAX_LOG_LINES)
        val level = (string(args, "minLevel") ?: "V").uppercase()
        require(level in LOG_LEVELS) { "minLevel must be one of V, D, I, W, E, F" }
        val crashesOnly = args.optBoolean("crashesOnly", false)
        val command =
            buildString {
                append("P=\$(pidof $packageName); echo \"\$P\"; echo $SPLIT; $CRASH_LOG; echo $SPLIT; $ANR_LOG")
                if (!crashesOnly) {
                    append("; echo $SPLIT; if [ -n \"\$P\" ]; then logcat -d -v threadtime -t $lines --pid=\${P%% *} \"*:$level\"; ")
                    append("else logcat -d -v threadtime -t $UNFILTERED_SCAN_LINES \"*:$level\" ")
                    append("| grep -F $packageName | tail -n $lines; fi")
                }
            }
        val parts = shell(command, CHECK_TIMEOUT_SECONDS, "logs").output.split(SPLIT)
        val pid = parts.first().trim().substringBefore(' ').toIntOrNull()
        val crashes =
            AdbLogParsers
                .crashes(parts.getOrElse(1) { "" } + "\n" + parts.getOrElse(2) { "" }, packageName)
                .takeLast(MAX_CRASHES)
        val data =
            JSONObject()
                .put("package", packageName)
                .put("running", pid != null)
                .put("pid", pid ?: JSONObject.NULL)
                .put("crashes", JSONArray(crashes.map(AppCrash::toJson)))
        if (!crashesOnly) {
            val log = parts.getOrElse(3) { "" }.trim()
            data.put("log", if (log.length > MAX_LOG_CHARS) "...\n" + log.takeLast(MAX_LOG_CHARS) else log)
            if (pid == null) data.put("note", "$packageName is not running, so the log shows lines that name it")
        }
        return ok(data)
    }

    private fun runTests(args: JSONObject): JSONObject {
        val target = requiredString(args, "target")
        val testClass = string(args, "testClass")
        testClass?.let { require(TEST_CLASS.matches(it)) { "testClass must look like com.example.FooTest or com.example.FooTest#method" } }
        val testPackage = string(args, "testPackage")
        testPackage?.let { require(JAVA_PACKAGE.matches(it)) { "testPackage must be a Java package name" } }
        val timeoutSeconds =
            int(args, "timeoutSeconds", DEFAULT_TEST_TIMEOUT_SECONDS).coerceIn(MIN_TEST_TIMEOUT_SECONDS, MAX_TEST_TIMEOUT_SECONDS)
        val component =
            if ('/' in target) {
                require(COMPONENT.matches(target)) { "target must be a package or package/runner" }
                target
            } else {
                findRunner(requirePackage(target))
            }

        val command =
            buildString {
                append("am instrument -w -r")
                testClass?.let { append(" -e class ").append(it) }
                testPackage?.let { append(" -e package ").append(it) }
                append(' ').append(component)
            }
        val logGuestPath = "/workspace/$TESTS_DIR/run-${clock()}-${sequence.incrementAndGet()}.txt"
        val result = shell(command, timeoutSeconds.toLong(), keepAt = logGuestPath)
        pruneTestLogs()
        val summary = InstrumentationOutputParser.summarize(InstrumentationOutputParser.parse(result.output))
        summary.put("runner", component).put("rawOutput", logGuestPath)
        if (result.exitCode == TIMEOUT_EXIT_CODE) {
            summary.put("timedOut", "stopped after $timeoutSeconds s; raise timeoutSeconds or run fewer tests")
        }
        return ok(summary)
    }

    private fun findRunner(packageName: String): String {
        val runners =
            shell("pm list instrumentation", CHECK_TIMEOUT_SECONDS, "runners").output.lineSequence()
                .mapNotNull { INSTRUMENTATION.find(it)?.destructured }
                .map { (component, targetPackage) -> component to targetPackage }
                .toList()
        val match =
            runners.firstOrNull { it.first.substringBefore('/') == packageName }
                ?: runners.firstOrNull { it.second == packageName }
        return requireNotNull(match?.first) {
            val installed = runners.joinToString { it.first }.ifEmpty { "none" }
            "No instrumentation test APK for $packageName is installed (installed runners: $installed). " +
                "Build the androidTest APK (Gradle: assembleDebugAndroidTest), install it and the app, then run again."
        }
    }

    private fun clearAppData(args: JSONObject): JSONObject {
        val packageName = requirePackage(requiredString(args, "packageName"))
        require(packageName != executor.ownPackageName()) { "AndCode does not clear its own data" }
        require(!AndroidUiTreeSerializer.isPackageBlocked(packageName)) { "$packageName is a protected app" }
        val check =
            shell(
                "pm path $packageName; if run-as $packageName true >/dev/null 2>&1; then echo $DEBUGGABLE; fi; " +
                    "dumpsys package $packageName | grep -m1 pkgFlags=",
                CHECK_TIMEOUT_SECONDS,
                "debuggable",
            ).output
        require("package:" in check) { "$packageName is not installed" }
        require(DEBUGGABLE in check || check.lineSequence().any { "pkgFlags=" in it && "DEBUGGABLE" in it }) {
            "$packageName is not a debuggable build, so its data is left alone. This tool only resets apps you are developing."
        }
        val output = shell("pm clear $packageName", CHECK_TIMEOUT_SECONDS, "clear").output.trim()
        check("Success" in output) { output.ifBlank { "pm clear failed" } }
        return ok(JSONObject().put("cleared", packageName).put("stopped", true))
    }

    private fun uiDump(args: JSONObject): JSONObject {
        check(!executor.isKeyguardLocked()) { "UI access is blocked while the lock screen is active" }
        val packageName = string(args, "packageName")?.let(::requirePackage)
        val maxNodes = int(args, "maxNodes", AndroidUiTreeSerializer.DEFAULT_MAX_NODES).coerceIn(1, AndroidUiTreeSerializer.MAX_NODES_LIMIT)
        val command = "F=/data/local/tmp/andcode-ui-\$\$.xml; uiautomator dump \$F; echo $SPLIT; cat \$F; rm -f \$F"
        var parts = shell(command, UI_DUMP_TIMEOUT_SECONDS, "ui").output.split(SPLIT)
        if ("<node" !in parts.getOrElse(1) { "" }) {
            // "could not get idle state" while something animates; one more try usually gets it.
            sleep(UI_DUMP_RETRY_DELAY_MILLIS)
            parts = shell(command, UI_DUMP_TIMEOUT_SECONDS, "ui").output.split(SPLIT)
        }
        val xml = parts.getOrElse(1) { "" }
        check("<node" in xml) { "uiautomator dump failed: ${parts.first().trim().take(MAX_ERROR_CHARS).ifBlank { "no output" }}" }
        val root = UiAutomatorDumpParser.rootFor(UiAutomatorDumpParser.parse(xml), packageName)
        val data = JSONObject().put("snapshot", AndroidUiTreeSerializer.serialize(root, maxNodes))
        if (args.optBoolean("screenshot", false)) {
            data.put("screenshot", executor.adbScreenshot("/workspace/$SCREENSHOTS_DIR/screen-${clock()}.png"))
        }
        return ok(data)
    }

    private data class ShellResult(
        val exitCode: Int,
        val output: String,
    )

    /**
     * Runs [remoteCommand] in `adb shell` and returns what it printed. The output goes to a
     * temporary file that is read and deleted, or to [keepAt] (a `/workspace` path) when it should
     * stay for the agent to read in full.
     */
    private fun shell(
        remoteCommand: String,
        timeoutSeconds: Long,
        label: String = "run",
        keepAt: String? = null,
    ): ShellResult {
        check('\'' !in remoteCommand) { "internal error: quote in adb command" }
        val guestPath = keepAt ?: "/workspace/$TMP_DIR/$label-${clock()}-${sequence.incrementAndGet()}.txt"
        val hostFile = File(workspaceDir, guestPath.removePrefix("/workspace/"))
        try {
            val exitCode = executor.adbToFile("shell '$remoteCommand'", guestPath, timeoutSeconds)
            val output = if (hostFile.isFile) hostFile.readText() else ""
            if (exitCode == TIMEOUT_EXIT_CODE && keepAt == null) error("adb did not answer within $timeoutSeconds s")
            return ShellResult(exitCode, output)
        } finally {
            if (keepAt == null) hostFile.delete()
        }
    }

    private fun pruneTestLogs() {
        val logs = File(workspaceDir, TESTS_DIR).listFiles { file -> file.name.startsWith("run-") }.orEmpty()
        logs.sortedByDescending(File::lastModified).drop(KEPT_TEST_LOGS).forEach(File::delete)
    }

    private fun requirePackage(value: String): String {
        require(PACKAGE.matches(value)) { "not a package name: $value" }
        return value
    }

    private fun ok(data: JSONObject): JSONObject = JSONObject().put("ok", true).put("data", data)

    private fun string(
        args: JSONObject,
        key: String,
    ): String? {
        if (!args.has(key) || args.isNull(key)) return null
        val value = args.get(key) as? String ?: throw IllegalArgumentException("$key must be a string")
        return value.trim().ifEmpty { null }
    }

    private fun requiredString(
        args: JSONObject,
        key: String,
    ): String = string(args, key) ?: throw IllegalArgumentException("$key is required")

    private fun int(
        args: JSONObject,
        key: String,
        default: Int,
    ): Int {
        if (!args.has(key) || args.isNull(key)) return default
        return (args.get(key) as? Number)?.toInt() ?: throw IllegalArgumentException("$key must be a number")
    }

    companion object {
        const val TMP_DIR = "${AndroidControlBridge.WORKSPACE_RELATIVE_PATH}/tmp"
        const val TESTS_DIR = "${AndroidControlBridge.WORKSPACE_RELATIVE_PATH}/tests"
        const val SCREENSHOTS_DIR = "${AndroidControlBridge.WORKSPACE_RELATIVE_PATH}/screenshots"
        const val MAX_TEST_TIMEOUT_SECONDS = 900
        const val MAX_URI_LENGTH = 2_048

        private const val SPLIT = "ANDCODE_SPLIT"
        private const val DEBUGGABLE = "ANDCODE_DEBUGGABLE"
        private const val CRASH_LOG = "logcat -b crash -d -v threadtime -v epoch -t 500"
        private const val ANR_LOG = "logcat -b system -d -v threadtime -v epoch -t 3000 -s ActivityManager:E"
        private const val TIMEOUT_EXIT_CODE = 124
        private const val OPEN_LINK_TIMEOUT_SECONDS = 60L
        private const val CHECK_TIMEOUT_SECONDS = 30L
        private const val UI_DUMP_TIMEOUT_SECONDS = 45L
        private const val UI_DUMP_RETRY_DELAY_MILLIS = 700L
        private const val DEFAULT_CRASH_CHECK_MS = 2_000
        private const val MAX_CRASH_CHECK_MS = 10_000
        private const val CLOCK_SLACK_MILLIS = 2_000L
        private const val DEFAULT_LOG_LINES = 200
        private const val MAX_LOG_LINES = 1_000
        private const val UNFILTERED_SCAN_LINES = 5_000
        private const val MAX_LOG_CHARS = 12_000
        private const val MAX_CRASHES = 5
        private const val MAX_ERROR_CHARS = 500
        private const val DEFAULT_TEST_TIMEOUT_SECONDS = 300
        private const val MIN_TEST_TIMEOUT_SECONDS = 10
        private const val KEPT_TEST_LOGS = 10
        private val LOG_LEVELS = setOf("V", "D", "I", "W", "E", "F")

        private const val PACKAGE_PATTERN = "[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+"
        private val PACKAGE = Regex(PACKAGE_PATTERN)
        private val COMPONENT = Regex("$PACKAGE_PATTERN/\\.?[A-Za-z][A-Za-z0-9_.]*")
        private val JAVA_PACKAGE = Regex("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)*")
        private const val TEST_CLASS_PATTERN = "[A-Za-z_][A-Za-z0-9_.]*(#[A-Za-z_][A-Za-z0-9_]*)?"
        private val TEST_CLASS = Regex("$TEST_CLASS_PATTERN(,$TEST_CLASS_PATTERN)*")
        private val INSTRUMENTATION = Regex("^instrumentation:(\\S+/\\S+) \\(target=([^)\\s]+)\\)")
        private val URI = Regex("[A-Za-z][A-Za-z0-9+.-]*:[^\\s\\p{Cntrl}'\"`$\\\\]+")

        fun isSafeUri(uri: String): Boolean = uri.length <= MAX_URI_LENGTH && URI.matches(uri)
    }
}
