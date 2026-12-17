package com.yugahashimoto.andcode.feature.settings

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.UnknownHostException

/** Attempts before [retryOnUnknownHost] gives up and lets the [UnknownHostException] through. */
private const val DNS_RETRY_ATTEMPTS = 3
private const val DNS_RETRY_DELAY_MS = 800L

/** Network failures in a row, with the app on screen, before the device flow gives up waiting for GitHub. */
private const val POLL_NETWORK_FAILURE_LIMIT = 5

/**
 * Retries [block] when it fails with [UnknownHostException] - a transient DNS resolution blip.
 *
 * Confirmed on a real device: connecting GitHub failed with "Unable to resolve host github.com:
 * No address associated with hostname" on the first attempt, then succeeded moments later with no
 * other change - a DNS lookup that failed once but would have worked if retried. Without this, a
 * user had to notice the failure and tap "Connect" again themselves; this absorbs that blip
 * automatically instead. Retrying is only safe for this specific exception: an HTTP error (checked
 * separately via `response.isSuccessful`) or any other failure is a real problem and must not be
 * retried.
 */
internal suspend fun <T> retryOnUnknownHost(
    attempts: Int = DNS_RETRY_ATTEMPTS,
    delayMillis: Long = DNS_RETRY_DELAY_MS,
    block: () -> T,
): T {
    repeat(attempts - 1) {
        try {
            return block()
        } catch (_: UnknownHostException) {
            delay(delayMillis)
        }
    }
    return block()
}

@Serializable
data class GitHubDeviceCode(
    @SerialName("device_code") val deviceCode: String,
    @SerialName("user_code") val userCode: String,
    @SerialName("verification_uri") val verificationUri: String,
    @SerialName("verification_uri_complete") val verificationUriComplete: String? = null,
    @SerialName("interval") val intervalSeconds: Long = 5L,
    @SerialName("expires_in") val expiresInSeconds: Long = 900L,
)

@Serializable
data class GitHubAccount(val login: String, val name: String? = null)

@Serializable
data class GitHubRepo(
    val name: String,
    @SerialName("full_name") val fullName: String,
    @SerialName("clone_url") val cloneUrl: String,
    @SerialName("private") val isPrivate: Boolean = false,
    @SerialName("updated_at") val updatedAt: String? = null,
)

/** Where the GitHub account the app signed in with is kept. */
interface GitHubAccountStore {
    var githubToken: String?
    var githubLogin: String?
    var githubStarredCache: Boolean?
    var githubStarStatusCheckedAt: Long
}

class GitHubAuthRepository(
    private val settings: GitHubAccountStore,
    private val client: OkHttpClient = OkHttpClient(),
    private val json: Json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
        },
    private val clientId: String,
    /**
     * Suspends until the app is on screen again; returns at once when it already is.
     *
     * The device flow waits for the user to approve the code in their browser, so AndCode is in the
     * background the whole time. From Android 15, a few seconds after an app leaves the screen the
     * system cuts its network, and every request fails with "Unable to resolve host github.com:
     * No address associated with hostname" - which ended sign-in before the user could come back.
     * [pollToken] asks GitHub only while the app is on screen, so the answer is read as soon as
     * the user returns. GitHub keeps the code valid for its whole lifetime, so no time is lost.
     */
    private val awaitForeground: suspend () -> Unit = {},
    /** Where requests and the waits between polls run; replaced by tests to skip the waits. */
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    val isConfigured: Boolean get() = clientId.isNotBlank()
    val token: String? get() = settings.githubToken
    val accountLogin: String? get() = settings.githubLogin

    suspend fun requestDeviceCode(): GitHubDeviceCode =
        withContext(ioDispatcher) {
            require(isConfigured) { "GitHub client ID is not configured" }
            // repo: git push, PR creation, private repos. workflow: push/modify .github/workflows.
            // read:org: org repo visibility. gist: log/output sharing. notifications: PR updates.
            val body =
                FormBody.Builder().add(
                    "client_id",
                    clientId,
                ).add("scope", "read:user read:org repo workflow gist notifications").build()
            executeJson("https://github.com/login/device/code", body)
        }

    suspend fun pollToken(
        deviceCode: String,
        intervalSeconds: Long,
        expiresInSeconds: Long,
    ): String =
        withContext(ioDispatcher) {
            require(isConfigured) { "GitHub client ID is not configured" }
            val body =
                FormBody.Builder()
                    .add("client_id", clientId)
                    .add("device_code", deviceCode)
                    .add("grant_type", "urn:ietf:params:oauth:grant-type:device_code")
                    .build()
            var delaySeconds = intervalSeconds.coerceAtLeast(1L)
            val deadline = System.currentTimeMillis() + expiresInSeconds.coerceAtLeast(1L) * 1000L
            var networkFailures = 0
            while (System.currentTimeMillis() < deadline) {
                awaitForeground()
                val request =
                    Request.Builder().url(
                        "https://github.com/login/oauth/access_token",
                    ).post(body).header("Accept", "application/json").build()
                val responseBody =
                    try {
                        retryOnUnknownHost { client.newCall(request).execute() }.use { response ->
                            check(response.isSuccessful) { "GitHub request failed: ${response.code}" }
                            response.body?.string().orEmpty()
                        }
                    } catch (failure: IOException) {
                        // The app can leave the screen between the check above and the request, and
                        // the first lookup after a blocked one can still fail. Ask again next round;
                        // only a run of failures with the app on screen means GitHub is unreachable.
                        networkFailures++
                        if (networkFailures >= POLL_NETWORK_FAILURE_LIMIT) throw failure
                        delay(delaySeconds * 1000L)
                        continue
                    }
                networkFailures = 0
                val responseJson = json.parseToJsonElement(responseBody).jsonObject
                val accessToken = responseJson["access_token"]?.jsonPrimitive?.content
                if (!accessToken.isNullOrBlank()) {
                    return@withContext accessToken
                }
                when (responseJson["error"]?.jsonPrimitive?.content) {
                    null, "authorization_pending" -> Unit
                    "slow_down" -> delaySeconds += 5L
                    "access_denied" -> error("GitHub authorization was denied")
                    "expired_token" -> error("GitHub authorization expired")
                    else -> error("GitHub authorization failed")
                }
                delaySeconds =
                    (responseJson["interval"]?.jsonPrimitive?.content?.toLongOrNull() ?: delaySeconds)
                        .coerceAtLeast(1L)
                delay(delaySeconds * 1000L)
            }
            error("GitHub authorization timed out")
        }

    suspend fun listRepos(): List<GitHubRepo> =
        withContext(ioDispatcher) {
            val accessToken = token ?: return@withContext emptyList()
            val request =
                Request.Builder()
                    .url("https://api.github.com/user/repos?sort=updated&per_page=100&affiliation=owner,collaborator,organization_member")
                    .header("Authorization", "Bearer $accessToken")
                    .header("Accept", "application/vnd.github+json")
                    .build()
            retryOnUnknownHost { client.newCall(request).execute() }.use { response ->
                if (!response.isSuccessful) return@withContext emptyList()
                json.decodeFromString<List<GitHubRepo>>(response.body?.string().orEmpty())
            }
        }

    /**
     * Keeps [accessToken] as the signed-in account once GitHub confirms it is a working token -
     * from the device flow or pasted by the user. The token is checked first and nothing is
     * written for one GitHub refuses; then the token and the login are written together, so the
     * app never shows an account it holds no token for.
     */
    suspend fun signIn(accessToken: String): GitHubAccount {
        val trimmed = accessToken.trim()
        require(trimmed.isNotEmpty()) { "No token to sign in with" }
        val account = verifyAccount(trimmed) ?: throw GitHubTokenRejectedException()
        saveToken(trimmed)
        settings.githubLogin = account.login
        return account
    }

    /** The account [accessToken] belongs to, or null when GitHub refuses it (401). Writes nothing. */
    suspend fun verifyAccount(accessToken: String): GitHubAccount? =
        withContext(ioDispatcher) {
            val request =
                Request.Builder()
                    .url("https://api.github.com/user")
                    .header("Authorization", "Bearer $accessToken")
                    .header("Accept", "application/vnd.github+json")
                    .build()
            retryOnUnknownHost { client.newCall(request).execute() }.use { response ->
                // Only 401 says the token itself is wrong; a rate limit, an SSO gate or an outage
                // is GitHub being unavailable, not the user's mistake.
                if (response.code == 401) return@withContext null
                if (!response.isSuccessful) throw IOException("GitHub answered ${response.code}")
                json.decodeFromString<GitHubAccount>(response.body?.string().orEmpty())
            }
        }

    fun saveToken(value: String) {
        val normalized = value.trim().takeIf { it.isNotEmpty() }
        if (normalized != settings.githubToken) invalidateStarVerification()
        settings.githubToken = normalized
    }

    fun disconnect() {
        settings.githubToken = null
        settings.githubLogin = null
        invalidateStarVerification()
    }

    private fun invalidateStarVerification() {
        settings.githubStarredCache = null
        settings.githubStarStatusCheckedAt = 0L
    }

    private suspend inline fun <reified T> executeJson(
        url: String,
        body: FormBody,
    ): T {
        val request = Request.Builder().url(url).post(body).header("Accept", "application/json").build()
        retryOnUnknownHost { client.newCall(request).execute() }.use { response ->
            check(response.isSuccessful) { "GitHub request failed: ${response.code}" }
            return json.decodeFromString<T>(response.body?.string().orEmpty())
        }
    }
}

/** GitHub refused a token: wrong, expired, or revoked. */
class GitHubTokenRejectedException : IllegalStateException("GitHub did not accept that token")
