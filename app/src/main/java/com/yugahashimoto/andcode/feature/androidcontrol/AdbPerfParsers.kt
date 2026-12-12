package com.yugahashimoto.andcode.feature.androidcontrol

import org.json.JSONObject

/**
 * Parsers for the ADB output behind the app performance tools: `dumpsys meminfo <package>`,
 * `dumpsys gfxinfo <package>` and the `Fully drawn` lines that `reportFullyDrawn()` logs.
 *
 * The meminfo `App Summary` and gfxinfo summary parsing is adapted from androidperf
 * (https://github.com/jitinsharma/androidperf, MIT License, Copyright (c) 2026 Jitin Sharma; see
 * THIRD_PARTY_NOTICES.md). AndCode adds the total Rss, the Objects counts, the jank cause counters
 * and the frame window, and reads the first process block only.
 */
object AdbPerfParsers {
    /** `<label>:   <number>`; rows also carry an Rss column further along, which is not read. */
    private val SUMMARY_ROW = Regex("^\\s*([A-Za-z][\\w /.]*?):\\s+([\\d,]+)")
    private val TOTAL_PSS = Regex("TOTAL(?: PSS)?:\\s+([\\d,]+)")
    private val TOTAL_RSS = Regex("TOTAL RSS:\\s+([\\d,]+)")
    private val OBJECT_COUNT = Regex("\\b(Activities|Views|AppContexts|ViewRootImpl):\\s+(\\d+)")
    private val MEMINFO_PID = Regex("\\*\\* MEMINFO in pid (\\d+) \\[([^\\]]+)]")

    private val SUMMARY_FIELDS =
        mapOf(
            "Java Heap" to "javaHeapKb",
            "Native Heap" to "nativeHeapKb",
            "Code" to "codeKb",
            "Stack" to "stackKb",
            "Graphics" to "graphicsKb",
            "Private Other" to "privateOtherKb",
            "System" to "systemKb",
        )
    private val OBJECT_FIELDS =
        mapOf("Activities" to "activities", "Views" to "views", "AppContexts" to "appContexts", "ViewRootImpl" to "windows")

    private val GFX_PID = Regex("\\*\\* Graphics info for pid (\\d+) \\[([^\\]]+)]")
    private val UPTIME = Regex("Uptime:\\s*(\\d+)")
    private val STATS_SINCE = Regex("Stats since:\\s*(\\d+)ns")
    private val TOTAL_FRAMES = Regex("Total frames rendered:\\s*(\\d+)")
    private val JANKY_FRAMES = Regex("^Janky frames:\\s*(\\d+)\\s*\\(([\\d.]+)%\\)", RegexOption.MULTILINE)
    private val PERCENTILE = Regex("^(50|90|95|99)th percentile:\\s*(\\d+)ms", RegexOption.MULTILINE)
    private val CAUSE = Regex("^Number ([A-Za-z ]+):\\s*(\\d+)", RegexOption.MULTILINE)
    private val CAUSE_FIELDS =
        mapOf(
            "Missed Vsync" to "missedVsync",
            "High input latency" to "highInputLatency",
            "Slow UI thread" to "slowUiThread",
            "Slow bitmap uploads" to "slowBitmapUploads",
            "Slow issue draw commands" to "slowDrawCommands",
            "Frame deadline missed" to "frameDeadlineMissed",
        )

    /** `Fully drawn com.example/.MainActivity: +1s234ms` from ActivityTaskManager or ActivityManager. */
    private val FULLY_DRAWN = Regex("Fully drawn ([^/\\s]+)/(\\S+): \\+(?:(\\d+)s)?(\\d+)ms")
    private val EPOCH_PREFIX = Regex("^\\s*(\\d+)\\.(\\d{3})\\s")

    private const val NANOS_PER_MILLI = 1_000_000L
    private const val MILLIS_PER_SECOND = 1_000L

    /** Memory use from `dumpsys meminfo <package>`, in KB as dumpsys reports it; null when no process matched. */
    fun meminfo(output: String): JSONObject? {
        val lines = output.lines()
        val start = lines.indexOfFirst { "App Summary" in it }
        if (start < 0) return null
        // Only the first process block: a package with several processes prints one per process.
        val next = lines.withIndex().indexOfFirst { (i, line) -> i > start && "** MEMINFO in pid" in line }
        val end = if (next < 0) lines.size else next
        val block = lines.subList(start, end)
        val json = JSONObject()
        MEMINFO_PID.find(output)?.let { json.put("pid", it.groupValues[1].toInt()).put("process", it.groupValues[2]) }
        block.forEach { readSummaryRow(it, json) }
        val objects = JSONObject()
        OBJECT_COUNT.findAll(block.joinToString("\n"))
            .forEach { match -> OBJECT_FIELDS[match.groupValues[1]]?.let { objects.put(it, match.groupValues[2].toInt()) } }
        if (objects.length() > 0) json.put("objects", objects)
        return json
    }

    /**
     * Frame statistics from `dumpsys gfxinfo <package>`: frames drawn since the window began (app
     * start or the last `reset`), how many missed their deadline, frame-time percentiles and what
     * made frames late. Null when the app is not running or has drawn nothing through the renderer.
     */
    fun gfxinfo(output: String): JSONObject? {
        val totalFrames = TOTAL_FRAMES.find(output)?.groupValues?.get(1)?.toLong() ?: return null
        // Keep to the first process block, like meminfo.
        val pidMatch = GFX_PID.find(output)
        val nextBlock = pidMatch?.let { first -> GFX_PID.find(output, first.range.last + 1)?.range?.first } ?: output.length
        val block = output.substring(0, nextBlock)
        val json = JSONObject().put("totalFrames", totalFrames)
        pidMatch?.let { json.put("pid", it.groupValues[1].toInt()).put("process", it.groupValues[2]) }
        val uptimeMillis = UPTIME.find(block)?.groupValues?.get(1)?.toLongOrNull()
        val sinceNanos = STATS_SINCE.find(block)?.groupValues?.get(1)?.toLongOrNull()
        if (uptimeMillis != null && sinceNanos != null) {
            val windowMillis = uptimeMillis - sinceNanos / NANOS_PER_MILLI
            if (windowMillis > 0) json.put("windowSeconds", Math.round(windowMillis / 100.0) / 10.0)
        }
        JANKY_FRAMES.find(block)?.let {
            json.put("jankyFrames", it.groupValues[1].toLong()).put("jankyPercent", it.groupValues[2].toDouble())
        }
        // With no frames in the window, every percentile reads as the top histogram bucket; leave them out.
        if (totalFrames > 0) {
            val percentiles = JSONObject()
            PERCENTILE.findAll(block).forEach { percentiles.put("p${it.groupValues[1]}", it.groupValues[2].toInt()) }
            if (percentiles.length() > 0) json.put("frameTimeMs", percentiles)
        }
        val causes = JSONObject()
        CAUSE.findAll(block).forEach { match ->
            val key = CAUSE_FIELDS[match.groupValues[1].trim()] ?: return@forEach
            val count = match.groupValues[2].toLong()
            if (count > 0) causes.put(key, count)
        }
        if (causes.length() > 0) json.put("jankCauses", causes)
        return json
    }

    /**
     * `Fully drawn` times for [packageName] in logcat lines with the epoch modifier, at or after
     * [sinceMillis], oldest first. Apps that call `reportFullyDrawn()` log one per launch.
     */
    fun fullyDrawnMillis(
        logcat: String,
        packageName: String,
        sinceMillis: Long,
    ): List<Long> =
        logcat.lineSequence().mapNotNull { line ->
            val match = FULLY_DRAWN.find(line) ?: return@mapNotNull null
            if (match.groupValues[1] != packageName) return@mapNotNull null
            val time = EPOCH_PREFIX.find(line)?.groupValues?.let { it[1].toLong() * MILLIS_PER_SECOND + it[2].toLong() }
            if (time != null && time < sinceMillis) return@mapNotNull null
            (match.groupValues[3].ifEmpty { "0" }.toLong() * MILLIS_PER_SECOND) + match.groupValues[4].toLong()
        }.toList()

    /** Median, fastest and slowest of [values]; null when empty. */
    fun spread(values: List<Long>): JSONObject? {
        if (values.isEmpty()) return null
        val sorted = values.sorted()
        val mid = sorted.size / 2
        val median = if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2
        return JSONObject().put("medianMs", median).put("minMs", sorted.first()).put("maxMs", sorted.last())
    }

    private fun readSummaryRow(
        line: String,
        into: JSONObject,
    ) {
        if ("TOTAL" in line) {
            TOTAL_PSS.find(line)?.let { into.put("totalPssKb", number(it.groupValues[1])) }
            TOTAL_RSS.find(line)?.let { into.put("totalRssKb", number(it.groupValues[1])) }
            return
        }
        val row = SUMMARY_ROW.find(line) ?: return
        SUMMARY_FIELDS[row.groupValues[1].trim()]?.let { key -> into.put(key, number(row.groupValues[2])) }
    }

    private fun number(text: String): Long = text.replace(",", "").toLong()
}
