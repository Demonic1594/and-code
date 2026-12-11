package com.yugahashimoto.andcode.feature.androidcontrol

import org.json.JSONArray
import org.json.JSONObject

/** Outcome of one test reported by `am instrument -r`. */
data class InstrumentationTestResult(
    val className: String,
    val testName: String,
    /** One of [InstrumentationOutputParser.STATUS_OK] and the other terminal status codes. */
    val statusCode: Int,
    val stack: String?,
)

/** Everything `am instrument -w -r` printed, sorted into tests and the run's own result. */
data class InstrumentationRun(
    val tests: List<InstrumentationTestResult>,
    /** The test that started but never reported an end (the process died during it), if any. */
    val unfinished: Pair<String, String>?,
    val numTests: Int?,
    /** `INSTRUMENTATION_CODE`, or null when the run ended before printing it. */
    val resultCode: Int?,
    val resultBundle: Map<String, String>,
    /** An error the runner reported without a test, such as a runner that is not installed. */
    val runnerError: String?,
    /** Lines outside the protocol, such as `INSTRUMENTATION_FAILED` from `am` itself. */
    val otherLines: List<String>,
)

/**
 * Reads the raw output of `am instrument -w -r` into an [InstrumentationRun], and sums it up for an
 * agent in [summarize].
 *
 * The protocol (`INSTRUMENTATION_STATUS: key=value` lines closed by `INSTRUMENTATION_STATUS_CODE`,
 * values that continue on following lines, then `INSTRUMENTATION_RESULT` and `INSTRUMENTATION_CODE`)
 * follows the same reading as AOSP's ddmlib `InstrumentationResultParser` and Chromium's
 * `instrumentation_parser.py`; this is an independent implementation, written for an agent's
 * summary: counts, the failures with a trimmed stack, and the test that was running when the
 * process died.
 */
object InstrumentationOutputParser {
    const val STATUS_START = 1
    const val STATUS_OK = 0
    const val STATUS_ERROR = -1
    const val STATUS_FAILURE = -2
    const val STATUS_IGNORED = -3
    const val STATUS_ASSUMPTION_FAILURE = -4

    /** `INSTRUMENTATION_CODE` of a run that finished; anything else means it was cut short. */
    const val RESULT_CODE_OK = -1

    private const val MAX_FAILURES = 15
    private const val MAX_STACK_LINES = 20
    private const val MAX_STACK_CHARS = 2_000
    private const val MAX_OTHER_LINES = 10

    private val LINE = Regex("^\\s*INSTRUMENTATION_([A-Z_]+): ?(.*)$")
    private val TIME = Regex("(?m)^Time: ([0-9.,]+)")

    @Suppress("CyclomaticComplexMethod", "NestedBlockDepth")
    fun parse(output: String): InstrumentationRun {
        val tests = mutableListOf<InstrumentationTestResult>()
        val otherLines = mutableListOf<String>()
        var status = linkedMapOf<String, StringBuilder>()
        val result = linkedMapOf<String, StringBuilder>()
        var open: StringBuilder? = null
        var resultCode: Int? = null
        var numTests: Int? = null
        var runnerError: String? = null
        var started: Pair<String, String>? = null

        for (rawLine in output.lineSequence()) {
            val line = rawLine.trimEnd('\r')
            val match = LINE.matchEntire(line)
            if (match == null) {
                if (open != null) {
                    open.append('\n').append(line)
                } else if (line.isNotBlank()) {
                    otherLines += line
                }
                continue
            }
            val (header, value) = match.destructured
            open = null
            when (header) {
                "STATUS", "RESULT" -> {
                    val bundle = if (header == "STATUS") status else result
                    val key = value.substringBefore('=', "")
                    if (key.isNotEmpty() && value.contains('=')) {
                        open = StringBuilder(value.substringAfter('=')).also { bundle[key] = it }
                    }
                }
                "STATUS_CODE" -> {
                    val code = value.trim().toIntOrNull()
                    val values = status.mapValues { it.value.toString() }
                    status = linkedMapOf()
                    values["numtests"]?.trim()?.toIntOrNull()?.let { numTests = it }
                    val className = values["class"]
                    val testName = values["test"]
                    when {
                        code == null -> Unit
                        className == null || testName == null -> {
                            if (code < 0) runnerError = values["Error"] ?: values["stream"]?.trim()?.ifBlank { null }
                        }
                        code == STATUS_START -> started = className to testName
                        code <= STATUS_OK -> {
                            tests += InstrumentationTestResult(className, testName, code, values["stack"]?.trim()?.ifBlank { null })
                            if (started == className to testName) started = null
                        }
                    }
                }
                "CODE" -> resultCode = value.trim().toIntOrNull()
                else -> otherLines += line
            }
        }
        return InstrumentationRun(
            tests = tests,
            unfinished = started,
            numTests = numTests,
            resultCode = resultCode,
            resultBundle = result.mapValues { it.value.toString() },
            runnerError = runnerError,
            otherLines = otherLines,
        )
    }

    /** Short JSON for an agent: outcome, counts, failures with trimmed stacks, and why a run stopped. */
    fun summarize(run: InstrumentationRun): JSONObject {
        val counts = run.tests.groupingBy { it.statusCode }.eachCount()
        val failed = run.tests.filter { it.statusCode == STATUS_FAILURE || it.statusCode == STATUS_ERROR }
        val amFailure = run.otherLines.firstOrNull { "INSTRUMENTATION_FAILED" in it || it.startsWith("Error") }
        val outcome = outcomeOf(run, failed, amFailure)
        val json =
            JSONObject()
                .put("outcome", outcome)
                .put("ran", run.tests.size)
                .put("passed", counts[STATUS_OK] ?: 0)
                .put("failed", failed.size)
                .put("ignored", counts[STATUS_IGNORED] ?: 0)
                .put("assumptionFailures", counts[STATUS_ASSUMPTION_FAILURE] ?: 0)
        run.numTests?.let { json.put("expected", it) }
        TIME.find(run.resultBundle["stream"].orEmpty())?.groupValues?.get(1)?.let { json.put("timeSeconds", it.replace(",", "")) }
        putFailures(json, failed)
        putStopReasons(json, run, outcome == "error" && amFailure != null)
        return json
    }

    private fun shortMsg(run: InstrumentationRun): String? = run.resultBundle["shortMsg"]?.trim()?.ifBlank { null }

    private fun outcomeOf(
        run: InstrumentationRun,
        failed: List<InstrumentationTestResult>,
        amFailure: String?,
    ): String =
        when {
            run.tests.isEmpty() && (run.runnerError != null || amFailure != null) -> "error"
            run.unfinished != null || shortMsg(run) != null || run.resultCode != RESULT_CODE_OK -> "incomplete"
            failed.isNotEmpty() -> "failed"
            run.tests.isEmpty() -> "no_tests"
            else -> "passed"
        }

    private fun putFailures(
        json: JSONObject,
        failed: List<InstrumentationTestResult>,
    ) {
        if (failed.isEmpty()) return
        val failures = JSONArray()
        failed.take(MAX_FAILURES).forEach { test ->
            failures.put(
                JSONObject()
                    .put("test", "${test.className}#${test.testName}")
                    .put("stack", test.stack?.let(::trimStack) ?: JSONObject.NULL),
            )
        }
        json.put("failures", failures)
        if (failed.size > MAX_FAILURES) json.put("moreFailures", failed.size - MAX_FAILURES)
    }

    private fun putStopReasons(
        json: JSONObject,
        run: InstrumentationRun,
        amFailed: Boolean,
    ) {
        run.unfinished?.let { (className, testName) -> json.put("crashedDuring", "$className#$testName") }
        shortMsg(run)?.let { json.put("runStopped", it) }
        run.resultBundle["longMsg"]?.trim()?.ifBlank { null }?.let { json.put("detail", it.take(MAX_STACK_CHARS)) }
        run.runnerError?.let { json.put("error", it.trim().take(MAX_STACK_CHARS)) }
        if (amFailed && run.runnerError == null) {
            json.put("error", run.otherLines.take(MAX_OTHER_LINES).joinToString("\n").take(MAX_STACK_CHARS))
        }
    }

    private fun trimStack(stack: String): String {
        val lines = stack.lines()
        val kept = lines.take(MAX_STACK_LINES).joinToString("\n").take(MAX_STACK_CHARS)
        return if (lines.size > MAX_STACK_LINES) "$kept\n\t... ${lines.size - MAX_STACK_LINES} more lines" else kept
    }
}
