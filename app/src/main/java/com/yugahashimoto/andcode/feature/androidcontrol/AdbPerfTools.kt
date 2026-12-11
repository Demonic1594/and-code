package com.yugahashimoto.andcode.feature.androidcontrol

import com.yugahashimoto.andcode.feature.androidcontrol.AdbToolRunner.Companion.CHECK_TIMEOUT_SECONDS
import com.yugahashimoto.andcode.feature.androidcontrol.AdbToolRunner.Companion.COMPONENT
import com.yugahashimoto.andcode.feature.androidcontrol.AdbToolRunner.Companion.PACKAGE
import com.yugahashimoto.andcode.feature.androidcontrol.AdbToolRunner.Companion.SPLIT
import com.yugahashimoto.andcode.feature.androidcontrol.AdbToolRunner.Companion.boolean
import com.yugahashimoto.andcode.feature.androidcontrol.AdbToolRunner.Companion.int
import com.yugahashimoto.andcode.feature.androidcontrol.AdbToolRunner.Companion.ok
import com.yugahashimoto.andcode.feature.androidcontrol.AdbToolRunner.Companion.requiredString
import com.yugahashimoto.andcode.feature.androidcontrol.AdbToolRunner.Companion.string
import org.json.JSONArray
import org.json.JSONObject

/**
 * The app performance tools of the `and-code-android` server, run over Wireless ADB: memory use
 * and frame statistics of a running app (`dumpsys meminfo` and `dumpsys gfxinfo`), and its start
 * time over several launches (`am start -W`, the number Android Studio and Macrobenchmark report
 * as TotalTime), with `reportFullyDrawn()` times when the app logs them.
 */
internal class AdbPerfTools(
    private val runner: AdbToolRunner,
) {
    fun execute(
        op: String,
        args: JSONObject,
    ): JSONObject? =
        when (op) {
            "adbAppPerf" -> appPerf(args)
            "adbAppStartup" -> startup(args)
            else -> null
        }

    private fun appPerf(args: JSONObject): JSONObject {
        val packageName = requiredString(args, "packageName")
        require(PACKAGE.matches(packageName)) { "not a package name: $packageName" }
        val resetFrames = boolean(args, "resetFrames")
        val command =
            buildString {
                append("pidof $packageName; echo $SPLIT; dumpsys meminfo $packageName; echo $SPLIT; dumpsys gfxinfo $packageName")
                if (resetFrames) append("; dumpsys gfxinfo $packageName reset >/dev/null")
            }
        val parts = runner.shell(command, CHECK_TIMEOUT_SECONDS, "perf").split(SPLIT)
        val pid = parts.first().trim().substringBefore(' ').toIntOrNull()
        val data = JSONObject().put("package", packageName).put("running", pid != null)
        if (pid == null) {
            return ok(data.put("note", "$packageName is not running. Start it, use it, then call again."))
        }
        data.put("pid", pid)
        data.put("memory", AdbPerfParsers.meminfo(parts.getOrElse(1) { "" }) ?: JSONObject.NULL)
        val frames = AdbPerfParsers.gfxinfo(parts.getOrElse(2) { "" })
        data.put("frames", frames ?: JSONObject.NULL)
        when {
            frames == null ->
                data.put(
                    "note",
                    "No frame stats: the app has drawn nothing through Android's renderer " +
                        "(a SurfaceView or game engine does not show here).",
                )
            resetFrames -> data.put("framesReset", "frame stats restart now; use the app, then call again to measure just that")
        }
        return ok(data)
    }

    private fun startup(args: JSONObject): JSONObject {
        val packageName = runner.requireOtherApp(requiredString(args, "packageName"))
        val mode = (string(args, "mode") ?: "cold").lowercase()
        require(mode in MODES) { "mode must be cold or hot" }
        val runs = int(args, "runs", DEFAULT_RUNS).coerceIn(1, MAX_RUNS)
        val component = string(args, "activity")?.let { requireScreenOf(packageName, it) } ?: launcherActivity(packageName)

        val startedAt = runner.clock()
        if (mode == "hot") launch("am start -W -n $component")
        val results = JSONArray()
        val times = mutableListOf<Long>()
        repeat(runs) {
            val prepare = if (mode == "cold") "am force-stop $packageName" else "input keyevent 3"
            val result = launch("$prepare; sleep 1; am start -W -n $component")
            results.put(result)
            if (result.optString("status") == "ok" && result.has("totalTimeMs")) times += result.getLong("totalTimeMs")
            runner.sleep(SETTLE_MILLIS)
        }
        val data =
            JSONObject()
                .put("package", packageName)
                .put("activity", component)
                .put("mode", mode)
                .put("runs", results)
                .put("totalTime", AdbPerfParsers.spread(times) ?: JSONObject.NULL)
        val drawn = AdbPerfParsers.fullyDrawnMillis(runner.shell(FULLY_DRAWN_LOG, CHECK_TIMEOUT_SECONDS, "drawn"), packageName, startedAt)
        AdbPerfParsers.spread(drawn.takeLast(runs))?.let { data.put("fullyDrawn", it) }
        if (times.isEmpty()) data.put("note", "No run reported a start time; see each run's status and messages.")
        return ok(data)
    }

    private fun launch(command: String): JSONObject {
        val result = AdbLogParsers.amStartResult(runner.shell(command, LAUNCH_TIMEOUT_SECONDS, "start"))
        result.remove("activity")
        return result
    }

    private fun requireScreenOf(
        packageName: String,
        activity: String,
    ): String {
        require(COMPONENT.matches(activity) && activity.substringBefore('/') == packageName) {
            "activity must be one of $packageName's screens, like $packageName/.MainActivity"
        }
        return activity
    }

    private fun launcherActivity(packageName: String): String {
        val output =
            runner.shell(
                "cmd package resolve-activity --brief -c android.intent.category.LAUNCHER $packageName",
                CHECK_TIMEOUT_SECONDS,
                "resolve",
            )
        return output.lineSequence().map(String::trim).lastOrNull { COMPONENT.matches(it) && it.startsWith("$packageName/") }
            ?: throw IllegalArgumentException(
                "$packageName has no launcher screen on this phone (is it installed?). Pass activity, like $packageName/.MainActivity.",
            )
    }

    companion object {
        private val MODES = setOf("cold", "hot")
        private const val DEFAULT_RUNS = 3
        const val MAX_RUNS = 10
        private const val LAUNCH_TIMEOUT_SECONDS = 60L
        private const val SETTLE_MILLIS = 1_500L
        private const val FULLY_DRAWN_LOG =
            "logcat -d -v threadtime -v epoch -t 3000 -s ActivityTaskManager:I ActivityManager:I"
    }
}
