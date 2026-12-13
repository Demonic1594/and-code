package com.yugahashimoto.andcode.feature.androidcontrol

import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shared plumbing for the Wireless ADB tools in [AdbPerfTools] and [AdbAppDatabaseTools]: runs one
 * `adb` command through [AndroidControlExecutor.adbToFile] with its output in a workspace file
 * (shell results are otherwise cut to a few thousand characters), and checks the agent's
 * arguments. Every value that reaches a device shell is checked against a strict pattern first, so
 * none needs quoting beyond the fixed quotes written by the callers.
 */
internal class AdbToolRunner(
    private val workspaceDir: File,
    val executor: AndroidControlExecutor,
    val clock: () -> Long,
    val sleep: (Long) -> Unit,
) {
    private val sequence = AtomicInteger()

    /** Runs [remoteCommand] in `adb shell` and returns what it printed; throws when adb does not answer in time. */
    fun shell(
        remoteCommand: String,
        timeoutSeconds: Long,
        label: String,
    ): String {
        val file = tempFile(label)
        try {
            val exitCode = run("shell '$remoteCommand'", file, timeoutSeconds)
            if (exitCode == TIMEOUT_EXIT_CODE) error("adb did not answer within $timeoutSeconds s")
            return if (file.isFile) file.readText() else ""
        } finally {
            file.delete()
        }
    }

    /**
     * Streams [remoteCommand]'s raw bytes (`adb exec-out`, which keeps binary output intact) into
     * [guestPath], a `/workspace` path, and returns the host file.
     */
    fun execOutToFile(
        remoteCommand: String,
        guestPath: String,
        timeoutSeconds: Long,
    ): File {
        require(guestPath.startsWith("/workspace/") && ".." !in guestPath) { "internal error: bad output path" }
        val file = File(workspaceDir, guestPath.removePrefix("/workspace/"))
        val exitCode = run("exec-out '$remoteCommand'", file, timeoutSeconds)
        if (exitCode == TIMEOUT_EXIT_CODE) {
            file.delete()
            error("adb did not answer within $timeoutSeconds s")
        }
        return file
    }

    fun hostFile(guestPath: String): File = File(workspaceDir, guestPath.removePrefix("/workspace/"))

    private fun run(
        adbArgs: String,
        file: File,
        timeoutSeconds: Long,
    ): Int {
        check(adbArgs.count { it == '\'' } == 2) { "internal error: quote in adb command" }
        val guestPath = "/workspace/" + file.relativeTo(workspaceDir).invariantSeparatorsPath
        return executor.adbToFile(adbArgs, guestPath, timeoutSeconds)
    }

    private fun tempFile(label: String): File = File(workspaceDir, "$TMP_DIR/$label-${clock()}-${sequence.incrementAndGet()}.txt")

    /**
     * Checks [value] is a package name, and one these tools may touch: never AndCode itself (its
     * private data holds the user's keys and sign-ins) nor a blocked app such as a password manager.
     */
    fun requireOtherApp(value: String): String {
        require(PACKAGE.matches(value)) { "not a package name: $value" }
        require(value != executor.ownPackageName()) { "AndCode does not inspect itself" }
        require(!AndroidUiTreeSerializer.isPackageBlocked(value)) { "$value is a protected app" }
        return value
    }

    companion object {
        const val TMP_DIR = "${AndroidControlBridge.WORKSPACE_RELATIVE_PATH}/tmp"
        const val SPLIT = "ANDCODE_SPLIT"
        const val TIMEOUT_EXIT_CODE = 124
        const val CHECK_TIMEOUT_SECONDS = 30L
        private const val PACKAGE_PATTERN = "[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+"
        val PACKAGE = Regex(PACKAGE_PATTERN)
        val COMPONENT = Regex("$PACKAGE_PATTERN/\\.?[A-Za-z][A-Za-z0-9_.]*")

        fun ok(data: JSONObject): JSONObject = JSONObject().put("ok", true).put("data", data)

        fun string(
            args: JSONObject,
            key: String,
        ): String? {
            if (!args.has(key) || args.isNull(key)) return null
            val value = args.get(key) as? String ?: throw IllegalArgumentException("$key must be a string")
            return value.trim().ifEmpty { null }
        }

        fun requiredString(
            args: JSONObject,
            key: String,
        ): String = string(args, key) ?: throw IllegalArgumentException("$key is required")

        fun int(
            args: JSONObject,
            key: String,
            default: Int,
        ): Int {
            if (!args.has(key) || args.isNull(key)) return default
            return (args.get(key) as? Number)?.toInt() ?: throw IllegalArgumentException("$key must be a number")
        }

        fun boolean(
            args: JSONObject,
            key: String,
        ): Boolean {
            if (!args.has(key) || args.isNull(key)) return false
            return args.get(key) as? Boolean ?: throw IllegalArgumentException("$key must be true or false")
        }
    }
}
