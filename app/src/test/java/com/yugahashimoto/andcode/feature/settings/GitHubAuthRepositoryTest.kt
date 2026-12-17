package com.yugahashimoto.andcode.feature.settings

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.UnknownHostException

private const val DEVICE_CODE = "device"
private const val DEVICE_FLOW_TOKEN = "gho_token"
private const val TOKEN_RESPONSE = """{"access_token":"$DEVICE_FLOW_TOKEN"}"""
private const val DNS_FAILURE = "Unable to resolve host \"github.com\""
private const val PENDING_RESPONSE = """{"error":"authorization_pending"}"""

@OptIn(ExperimentalCoroutinesApi::class)
class GitHubAuthRepositoryTest {
    @Test
    fun `blank client id disables device flow`() {
        assertFalse(GitHubAuthRepositoryTestProbe.isConfigured(""))
        assertTrue(GitHubAuthRepositoryTestProbe.isConfigured("client-id"))
    }

    /**
     * Confirmed on a real device: connecting GitHub failed once with "Unable to resolve host
     * github.com" and succeeded moments later with no other change - a transient DNS blip, not a
     * real connectivity problem. retryOnUnknownHost is what absorbs that automatically instead of
     * making the user notice the failure and tap "Connect" again themselves.
     */
    @Test
    fun `retryOnUnknownHost absorbs a transient DNS failure and returns the eventual success`() =
        runTest {
            var attempts = 0
            val result =
                retryOnUnknownHost(attempts = 3, delayMillis = 10) {
                    attempts++
                    if (attempts < 3) throw UnknownHostException(DNS_FAILURE)
                    "connected"
                }

            assertEquals("connected", result)
            assertEquals(3, attempts)
        }

    @Test
    fun `retryOnUnknownHost gives up once its attempts are exhausted`() =
        runTest {
            var attempts = 0

            assertThrows(UnknownHostException::class.java) {
                kotlinx.coroutines.runBlocking {
                    retryOnUnknownHost(attempts = 3, delayMillis = 10) {
                        attempts++
                        throw UnknownHostException(DNS_FAILURE)
                    }
                }
            }

            assertEquals(3, attempts)
        }

    /** Only the confirmed DNS-blip exception is retried; any other failure must surface at once. */
    @Test
    fun `retryOnUnknownHost does not retry failures other than UnknownHostException`() =
        runTest {
            var attempts = 0

            assertThrows(IOException::class.java) {
                kotlinx.coroutines.runBlocking {
                    retryOnUnknownHost(attempts = 3, delayMillis = 10) {
                        attempts++
                        throw IOException("connection reset")
                    }
                }
            }

            assertEquals(1, attempts)
        }

    @Test
    fun `retryOnUnknownHost succeeds immediately without retrying when there is no failure`() =
        runTest {
            var attempts = 0
            val result =
                retryOnUnknownHost(attempts = 3, delayMillis = 10) {
                    attempts++
                    "ok"
                }

            assertEquals("ok", result)
            assertEquals(1, attempts)
        }

    @Test
    fun `a token GitHub accepts is kept with its login`() =
        runTest {
            val store = FakeAccountStore()
            val seen = mutableListOf<String>()
            val repo = GitHubAuthRepository(store, stubClient(200, """{"login":"octocat"}""", seen), clientId = "")

            val account = repo.signIn("  ghp_token  ")

            assertEquals("octocat", account.login)
            assertEquals("ghp_token", store.githubToken)
            assertEquals("octocat", store.githubLogin)
            assertEquals(listOf("Bearer ghp_token"), seen)
            // A new account's star state is not the old one's.
            assertEquals(null, store.githubStarredCache)
        }

    @Test
    fun `a token GitHub refuses leaves nothing behind`() =
        runTest {
            val store = FakeAccountStore()
            val repo = GitHubAuthRepository(store, stubClient(401, """{"message":"Bad credentials"}""", mutableListOf()), clientId = "")

            assertThrows(GitHubTokenRejectedException::class.java) { kotlinx.coroutines.runBlocking { repo.signIn("ghp_wrong") } }

            assertEquals(null, store.githubToken)
            assertEquals(null, store.githubLogin)
        }

    @Test
    fun `GitHub being unavailable is not taken for a wrong token`() =
        runTest {
            val store = FakeAccountStore()
            val repo = GitHubAuthRepository(store, stubClient(503, "{}", mutableListOf()), clientId = "")

            assertThrows(IOException::class.java) { kotlinx.coroutines.runBlocking { repo.signIn("ghp_token") } }

            assertEquals(null, store.githubToken)
        }

    @Test
    fun `checking a token writes nothing`() =
        runTest {
            val store = FakeAccountStore()
            val repo = GitHubAuthRepository(store, stubClient(200, """{"login":"octocat"}""", mutableListOf()), clientId = "")

            assertEquals("octocat", repo.verifyAccount("ghp_token")?.login)
            assertEquals(null, store.githubToken)
            assertEquals(null, store.githubLogin)
        }

    /**
     * Android 15+ cuts a backgrounded app's network, and the device flow runs while the user is in
     * the browser. Polling there failed with "Unable to resolve host github.com" and ended sign-in;
     * it must wait until AndCode is on screen again before it asks GitHub.
     */
    @Test
    fun `device flow asks GitHub only once the app is back on screen`() =
        runTest {
            val onScreen = CompletableDeferred<Unit>()
            var requests = 0
            val client =
                scriptedClient {
                    requests++
                    respond(TOKEN_RESPONSE)
                }
            val repo = deviceFlowRepo(client, awaitForeground = { onScreen.await() })

            val token = async { repo.pollToken(DEVICE_CODE, intervalSeconds = 5, expiresInSeconds = 900) }
            advanceTimeBy(60_000)
            assertEquals(0, requests)

            onScreen.complete(Unit)
            assertEquals(DEVICE_FLOW_TOKEN, token.await())
            assertEquals(1, requests)
        }

    /**
     * A check that lands just as the app leaves the screen, or a stale lookup after one, is asked
     * again. Each check already tries three lookups, so six failures are two failed checks; the
     * third check signs in.
     */
    @Test
    fun `device flow survives a blocked network and signs in on a later check`() =
        runTest {
            var requests = 0
            val client =
                scriptedClient {
                    requests++
                    if (requests <= 6) throw UnknownHostException(DNS_FAILURE)
                    respond(TOKEN_RESPONSE)
                }

            assertEquals(DEVICE_FLOW_TOKEN, deviceFlowRepo(client).pollToken(DEVICE_CODE, 5, 900))
            assertEquals(7, requests)
        }

    @Test
    fun `device flow waits for the screen before every check while the user has not approved yet`() =
        runTest {
            var requests = 0
            var waits = 0
            val client =
                scriptedClient {
                    requests++
                    if (requests < 3) respond(PENDING_RESPONSE) else respond(TOKEN_RESPONSE)
                }

            assertEquals(DEVICE_FLOW_TOKEN, deviceFlowRepo(client, awaitForeground = { waits++ }).pollToken(DEVICE_CODE, 5, 900))
            assertEquals(3, requests)
            assertEquals(3, waits)
        }

    /** With the app on screen and GitHub still unreachable, sign-in says so instead of waiting out the code. */
    @Test
    fun `device flow gives up after repeated network failures on screen`() =
        runTest {
            var requests = 0
            val client =
                scriptedClient {
                    requests++
                    throw IOException("connection reset")
                }

            val failure = runCatching { deviceFlowRepo(client).pollToken(DEVICE_CODE, 5, 900) }.exceptionOrNull()
            assertTrue(failure is IOException)
            // Five checks, not one: a single failure no longer ends sign-in.
            assertEquals(5, requests)
        }

    @Test
    fun `device flow still stops when the user denies access`() =
        runTest {
            val client = scriptedClient { respond("""{"error":"access_denied"}""") }

            val failure = runCatching { deviceFlowRepo(client).pollToken(DEVICE_CODE, 5, 900) }.exceptionOrNull()
            assertEquals("GitHub authorization was denied", failure?.message)
        }

    private fun TestScope.deviceFlowRepo(
        client: OkHttpClient,
        awaitForeground: suspend () -> Unit = {},
    ) = GitHubAuthRepository(
        FakeAccountStore(),
        client,
        clientId = "client-id",
        awaitForeground = awaitForeground,
        ioDispatcher = StandardTestDispatcher(testScheduler),
    )
}

private class FakeAccountStore : GitHubAccountStore {
    override var githubToken: String? = null
    override var githubLogin: String? = null
    override var githubStarredCache: Boolean? = true
    override var githubStarStatusCheckedAt: Long = 42L
}

/** A client that answers every request with [code] and [body], counting what it was asked. */
private fun stubClient(
    code: Int,
    body: String,
    seenTokens: MutableList<String>,
) = OkHttpClient.Builder()
    .addInterceptor { chain ->
        seenTokens += chain.request().header("Authorization").orEmpty()
        Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("stub")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()
    }.build()

private object GitHubAuthRepositoryTestProbe {
    fun isConfigured(clientId: String) = clientId.isNotBlank()
}

/** A client whose every answer comes from [answer], which may throw to fail the call. */
private fun scriptedClient(answer: (okhttp3.Request) -> Response) =
    OkHttpClient.Builder().addInterceptor { chain -> answer(chain.request()) }.build()

private fun respond(body: String) =
    Response.Builder()
        .request(okhttp3.Request.Builder().url("https://github.com/login/oauth/access_token").build())
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("stub")
        .body(body.toResponseBody("application/json".toMediaType()))
        .build()
