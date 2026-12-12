package com.yugahashimoto.andcode.feature.androidcontrol

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

/** One crash or ANR of an app, read from logcat. */
data class AppCrash(
    /** `java`, `native` or `anr`. */
    val type: String,
    val processName: String,
    val pid: Int,
    /** Epoch milliseconds of the first line, or null when the line carried no epoch time. */
    val timeMillis: Long?,
    val summary: String,
    val details: String,
) {
    fun toJson(): JSONObject =
        JSONObject()
            .put("type", type)
            .put("process", processName)
            .put("pid", pid)
            .put("time", timeMillis?.let { Instant.ofEpochMilli(it).toString() } ?: JSONObject.NULL)
            .put("summary", summary)
            .put("details", details)
}

/**
 * Parsers for the ADB output behind the Android testing tools: crash and ANR reports in logcat
 * (`-v threadtime -v epoch`) and the result of `am start -W`.
 */
object AdbLogParsers {
    private const val MAX_DETAIL_LINES = 30
    private const val MAX_DETAIL_CHARS = 3_000

    /** `1702290000.123  1234  1235 E AndroidRuntime: message` (threadtime with the epoch modifier). */
    private val EPOCH_LINE = Regex("^\\s*(\\d+)\\.(\\d{3})\\s+(\\d+)\\s+(\\d+)\\s+([VDIWEFA])\\s+(.*?)\\s*: ?(.*)$")

    /** `12-11 10:00:00.123  1234  1235 E AndroidRuntime: message` (plain threadtime). */
    private val DATE_LINE = Regex("^\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d\\.\\d{3}\\s+(\\d+)\\s+(\\d+)\\s+([VDIWEFA])\\s+(.*?)\\s*: ?(.*)$")
    private val JAVA_PROCESS = Regex("^Process: ([^,\\s]+), PID: (\\d+)")
    private val NATIVE_PROCESS = Regex(">>> ([^ ]+) <<<")
    private val FATAL_SIGNAL = Regex("^Fatal signal .*\\bpid (\\d+) \\(([^)]+)\\)")
    private val ANR = Regex("^ANR in ([^ ]+)")
    private val PID = Regex("^PID: (\\d+)")
    private val NATIVE_PID = Regex("^pid: (\\d+)")

    private data class LogLine(
        val timeMillis: Long?,
        val pid: Int,
        val tag: String,
        val message: String,
    )

    private fun parseLine(line: String): LogLine? {
        EPOCH_LINE.matchEntire(line)?.groupValues?.let { g ->
            return LogLine(g[1].toLong() * MILLIS_PER_SECOND + g[2].toLong(), g[3].toInt(), g[6], g[7])
        }
        return DATE_LINE.matchEntire(line)?.groupValues?.let { g -> LogLine(null, g[1].toInt(), g[4], g[5]) }
    }

    /**
     * Crashes and ANRs in [logcat] that belong to [packageName] (its main process or one of its
     * `package:name` processes), oldest first. Lines are grouped by process and tag, so the stack of
     * one crash stays together even when another process logs in between.
     */
    fun crashes(
        logcat: String,
        packageName: String,
    ): List<AppCrash> {
        val blocks = linkedMapOf<Pair<Int, String>, MutableList<LogLine>>()
        val found = mutableListOf<AppCrash>()
        for (line in logcat.lineSequence().map { it.trimEnd('\r') }.mapNotNull(::parseLine)) {
            val key = line.pid to line.tag
            val startsReport =
                line.message.startsWith("FATAL EXCEPTION") || line.message.startsWith("*** *** ***") ||
                    ANR.containsMatchIn(line.message)
            if (startsReport) blocks.remove(key)?.let { block -> toCrash(block)?.let(found::add) }
            blocks.getOrPut(key) { mutableListOf() } += line
            FATAL_SIGNAL.find(line.message)?.let { blocks.remove(key)?.let { block -> toCrash(block)?.let(found::add) } }
        }
        blocks.values.mapNotNullTo(found, ::toCrash)
        return found
            .filter { it.processName == packageName || it.processName.startsWith("$packageName:") }
            .sortedBy { it.timeMillis ?: 0L }
    }

    private data class CrashHead(
        val type: String,
        val process: String,
        val pid: Int,
        val summary: String,
    )

    private fun toCrash(block: List<LogLine>): AppCrash? {
        val messages = block.map(LogLine::message)
        val first = block.first()
        val head = javaHead(messages) ?: nativeHead(messages, first.pid) ?: signalHead(messages) ?: anrHead(messages) ?: return null
        val details =
            messages.take(MAX_DETAIL_LINES).joinToString("\n").take(MAX_DETAIL_CHARS) +
                if (messages.size > MAX_DETAIL_LINES) "\n... ${messages.size - MAX_DETAIL_LINES} more lines" else ""
        return AppCrash(head.type, head.process, head.pid, first.timeMillis, head.summary.trim(), details)
    }

    private fun javaHead(messages: List<String>): CrashHead? =
        messages.firstNotNullOfOrNull { JAVA_PROCESS.find(it) }?.groupValues?.let { g ->
            val summary = messages.firstOrNull { !it.startsWith("FATAL EXCEPTION") && !it.startsWith("Process:") }.orEmpty()
            CrashHead("java", g[1], g[2].toInt(), summary)
        }

    private fun nativeHead(
        messages: List<String>,
        fallbackPid: Int,
    ): CrashHead? =
        messages.firstNotNullOfOrNull { NATIVE_PROCESS.find(it) }?.let { match ->
            val pid = messages.firstNotNullOfOrNull { NATIVE_PID.find(it) }?.groupValues?.get(1)?.toInt() ?: fallbackPid
            CrashHead("native", match.groupValues[1], pid, messages.firstOrNull { it.startsWith("signal ") }.orEmpty())
        }

    private fun signalHead(messages: List<String>): CrashHead? =
        messages.firstNotNullOfOrNull { line -> FATAL_SIGNAL.find(line)?.let { line to it } }?.let { (line, match) ->
            CrashHead("native", match.groupValues[2], match.groupValues[1].toInt(), line)
        }

    private fun anrHead(messages: List<String>): CrashHead? =
        messages.firstNotNullOfOrNull { ANR.find(it) }?.let { match ->
            val pid = messages.firstNotNullOfOrNull { PID.find(it) }?.groupValues?.get(1)?.toInt() ?: 0
            CrashHead("anr", match.groupValues[1], pid, messages.firstOrNull { it.startsWith("Reason:") } ?: messages.first())
        }

    /**
     * `am start -W` output as JSON: `status` (`ok`, `timeout`, or `error`), the launched `activity`,
     * `launchState` and `totalTimeMs` when the device printed them, `deliveredToTop` when the
     * intent reached an already-top instance, and any error or warning line.
     */
    fun amStartResult(output: String): JSONObject {
        val fields = mutableMapOf<String, String>()
        val problems = JSONArray()
        var deliveredToTop = false
        var hasFatalError = false
        output.lineSequence().map { it.trim() }.filter(String::isNotEmpty).forEach { line ->
            when {
                line.contains(DELIVERED_TO_TOP_MARKER, ignoreCase = true) -> {
                    deliveredToTop = true
                    problems.put(line)
                }
                line.startsWith("Error") || line.startsWith("Exception") -> {
                    hasFatalError = true
                    problems.put(line)
                }
                line.startsWith("Warning") -> problems.put(line)
                line.contains(": ") -> fields.putIfAbsent(line.substringBefore(": "), line.substringAfter(": "))
            }
        }
        val status =
            when {
                hasFatalError -> "error"
                fields["Status"] != null -> fields.getValue("Status")
                deliveredToTop -> "ok"
                else -> "unknown"
            }
        val json = JSONObject().put("status", status)
        if (deliveredToTop) json.put("deliveredToTop", true)
        fields["Activity"]?.let { json.put("activity", it) }
        fields["LaunchState"]?.let { json.put("launchState", it) }
        (fields["TotalTime"] ?: fields["WaitTime"])?.toLongOrNull()?.let { json.put("totalTimeMs", it) }
        if (problems.length() > 0) json.put("messages", problems)
        if (status == "unknown") json.put("output", output.trim().take(MAX_DETAIL_CHARS))
        return json
    }

    private const val DELIVERED_TO_TOP_MARKER = "delivered to currently running top-most instance"
    private const val MILLIS_PER_SECOND = 1_000L
}
