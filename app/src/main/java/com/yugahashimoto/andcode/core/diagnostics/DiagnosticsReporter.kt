package com.yugahashimoto.andcode.core.diagnostics

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.UUID
import java.util.concurrent.TimeUnit

/** What a diagnostics report carries besides its text. */
data class DiagnosticsReport(
    val appVersion: String,
    val buildType: String,
    val deviceModel: String,
    val androidVersion: String,
    val body: String,
)

/**
 * Sends a diagnostics report to the fork's own Supabase project, and only when the user taps
 * **Send to developer**: nothing is sent on its own. The table accepts inserts only, so a report
 * cannot be read back with the key the app holds.
 */
class DiagnosticsReporter(
    private val endpoint: String = ENDPOINT,
    private val apiKey: String = PUBLISHABLE_KEY,
    private val client: OkHttpClient =
        OkHttpClient.Builder()
            .callTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build(),
) {
    /**
     * True once the report is stored. [installId] groups the reports of one install, and nothing
     * else; it is read here, off the main thread, since the first read touches the disk.
     */
    suspend fun send(
        report: DiagnosticsReport,
        installId: () -> String,
    ): Boolean =
        withContext(Dispatchers.IO) {
            val json =
                buildJsonObject {
                    put("kind", "manual")
                    put("install_id", installId())
                    put("app_version", report.appVersion)
                    put("build_type", report.buildType)
                    put("device_model", report.deviceModel)
                    put("android_version", report.androidVersion)
                    put("body", truncate(report.body))
                }
            val request =
                Request.Builder()
                    .url(endpoint)
                    // A publishable key is not a JWT: it goes in apikey alone, not as a bearer token.
                    .header("apikey", apiKey)
                    .header("Prefer", "return=minimal")
                    .post(json.toString().toRequestBody(JSON))
                    .build()
            runCatching { client.newCall(request).execute().use { it.isSuccessful } }.getOrDefault(false)
        }

    companion object {
        private const val ENDPOINT = "https://myonjgeyvpugwqkegsom.supabase.co/rest/v1/diagnostic_reports"

        // Public by design: it can only insert into the reports table (row-level security).
        private const val PUBLISHABLE_KEY = "sb_publishable_oxfbS_GKy5iV_miOZXbd8Q_Dfu0qB5k"
        private const val TIMEOUT_SECONDS = 20L
        private val JSON = "application/json".toMediaType()

        /** The table refuses a body over 64 KB; the start of a report says the most. */
        internal const val MAX_BODY_CHARS = 60_000

        internal fun truncate(body: String): String =
            if (body.length <= MAX_BODY_CHARS) body else body.take(MAX_BODY_CHARS) + "\n…(truncated)"

        private const val PREFS = "diagnostics_reports"
        private const val KEY_INSTALL_ID = "install_id"

        /** A random id made on the first send and kept on the device; it names no account or device. */
        fun installId(context: Context): String {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return prefs.getString(KEY_INSTALL_ID, null) ?: UUID.randomUUID().toString().also {
                prefs.edit().putString(KEY_INSTALL_ID, it).apply()
            }
        }
    }
}
