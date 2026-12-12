package com.yugahashimoto.andcode.feature.watch

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import java.util.concurrent.TimeUnit

/**
 * [EventStreamTransport] over OkHttp and its server-sent events module (already used for the
 * agents' own event streams). Redirects are never followed, so the token cannot leave
 * api.github.com, and a stream that sends nothing, not even GitHub's 15-second heartbeat, for
 * [STREAM_READ_TIMEOUT_SECONDS] counts as dropped.
 */
class OkHttpEventStreamTransport(base: OkHttpClient) : EventStreamTransport {
    private val rest =
        base.newBuilder()
            .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

    private val streaming =
        rest.newBuilder()
            .readTimeout(STREAM_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS)
            .build()

    override fun post(
        url: String,
        headers: Map<String, String>,
        json: String,
    ): HttpReply = execute(request(url, headers).post(json.toRequestBody(JSON_TYPE)).build())

    override fun delete(
        url: String,
        headers: Map<String, String>,
    ): HttpReply = execute(request(url, headers).delete().build())

    override fun events(
        url: String,
        headers: Map<String, String>,
    ): Flow<StreamSignal> =
        callbackFlow {
            val listener =
                object : EventSourceListener() {
                    override fun onOpen(
                        eventSource: EventSource,
                        response: Response,
                    ) {
                        trySend(StreamSignal.Opened)
                    }

                    override fun onEvent(
                        eventSource: EventSource,
                        id: String?,
                        type: String?,
                        data: String,
                    ) {
                        trySend(StreamSignal.Event(type ?: "message", data))
                    }

                    override fun onClosed(eventSource: EventSource) {
                        trySend(StreamSignal.Closed(null))
                        close()
                    }

                    override fun onFailure(
                        eventSource: EventSource,
                        t: Throwable?,
                        response: Response?,
                    ) {
                        val retryAfter = response?.header("Retry-After")?.toLongOrNull()?.times(MILLIS_PER_SECOND)
                        trySend(StreamSignal.Closed(response?.code, retryAfter))
                        close()
                    }
                }
            val source = EventSources.createFactory(streaming).newEventSource(request(url, headers).get().build(), listener)
            awaitClose { source.cancel() }
        }.buffer(Channel.UNLIMITED)

    private fun request(
        url: String,
        headers: Map<String, String>,
    ): Request.Builder = Request.Builder().url(url).apply { headers.forEach { (name, value) -> header(name, value) } }

    private fun execute(request: Request): HttpReply =
        rest.newCall(request).execute().use { response ->
            HttpReply(
                code = response.code,
                headers = response.headers.associate { (name, value) -> name.lowercase() to value },
                body =
                    response.body?.source()?.let { source ->
                        source.request(MAX_BODY_BYTES)
                        source.buffer.readUtf8(minOf(source.buffer.size, MAX_BODY_BYTES))
                    }.orEmpty(),
            )
        }

    private companion object {
        val JSON_TYPE = "application/json".toMediaType()
        const val TIMEOUT_SECONDS = 15L
        const val CALL_TIMEOUT_SECONDS = 20L
        const val STREAM_READ_TIMEOUT_SECONDS = 60L
        const val MAX_BODY_BYTES = 64L * 1024
        const val MILLIS_PER_SECOND = 1_000L
    }
}
