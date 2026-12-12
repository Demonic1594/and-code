package com.yugahashimoto.andcode.feature.watch

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

/** One HTTP answer, headers keyed in lower case. [body] stops at the client's size cap. */
data class HttpReply(
    val code: Int,
    val headers: Map<String, String> = emptyMap(),
    val body: String = "",
    /** True when the body was cut at the cap. */
    val truncated: Boolean = false,
)

/** The only way watch checks reach the network, so tests can answer without one. */
fun interface WatchHttp {
    @Throws(IOException::class)
    fun get(
        url: String,
        headers: Map<String, String>,
    ): HttpReply
}

/**
 * [WatchHttp] over OkHttp, with short timeouts (a check runs in a broadcast's few seconds while the
 * phone sleeps) and a body cap: a watched page is hashed or searched, never kept.
 */
class OkHttpWatchHttp(
    base: OkHttpClient,
    private val maxBodyBytes: Long = MAX_BODY_BYTES,
) : WatchHttp {
    private val client =
        base.newBuilder()
            .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            // A redirect may leave api.github.com; the token must never follow it there.
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

    override fun get(
        url: String,
        headers: Map<String, String>,
    ): HttpReply {
        val request =
            Request.Builder().url(url).get().apply {
                headers.forEach { (name, value) -> header(name, value) }
            }.build()
        client.newCall(request).execute().use { response ->
            val source = response.body?.source()
            val bytes =
                if (source == null) {
                    ByteArray(0)
                } else {
                    source.request(maxBodyBytes + 1)
                    val available = minOf(source.buffer.size, maxBodyBytes + 1)
                    source.buffer.readByteArray(available)
                }
            val truncated = bytes.size > maxBodyBytes
            return HttpReply(
                code = response.code,
                headers = response.headers.associate { (name, value) -> name.lowercase() to value },
                body = String(if (truncated) bytes.copyOf(maxBodyBytes.toInt()) else bytes, Charsets.UTF_8),
                truncated = truncated,
            )
        }
    }

    companion object {
        const val MAX_BODY_BYTES = 1024L * 1024
        private const val TIMEOUT_SECONDS = 15L
        private const val CALL_TIMEOUT_SECONDS = 20L
    }
}
