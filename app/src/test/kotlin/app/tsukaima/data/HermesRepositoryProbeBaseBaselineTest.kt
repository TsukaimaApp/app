package app.tsukaima.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import app.tsukaima.data.api.ApiException
import app.tsukaima.data.api.HermesApi
import app.tsukaima.data.gateway.GatewayClient
import app.tsukaima.data.prefs.InMemoryCredentialStore
import app.tsukaima.data.prefs.Settings
import app.tsukaima.data.prefs.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

/**
 * How [HermesRepository] picks the server address for the sign-in form today (its private `probeBase`, reached through
 * [HermesRepository.health] with a URL and [HermesRepository.signIn]), which the L1 follow-up (the root fallback takes
 * only a reply that reads as Hermes's health) must keep:
 *
 * - A root address asks nothing before its own request: the health check is one `GET /api/health`, a sign-in one login.
 * - A sub-path whose health route answers is kept: the health it gave is the answer (not asked twice), and the sign-in
 *   logs in and saves under that path.
 * - A sub-path that gives no reply at all fails with its own error, and the root is never asked.
 * - A sub-path that answers like no Hermes (an error status, 401, the web app's HTML) falls back to the root of the same
 *   scheme, host and port when the root answers with a real Hermes health (`{"ok":true,"version":…,"auth_required":…}`);
 *   when the root fails as well, the path's error is the one reported.
 *
 * Deliberately not pinned: what the root may answer besides a real Hermes health (the L1 follow-up narrows it).
 */
class HermesRepositoryProbeBaseBaselineTest {
    @get:Rule
    val tempDir = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var scope: CoroutineScope
    private lateinit var store: SettingsStore
    private val okHttp = OkHttpClient()
    private val creds = InMemoryCredentialStore()
    private val snapshot = MutableStateFlow(Settings())
    private lateinit var repo: HermesRepository

    /** Paths whose requests get no reply: the sign-in client throws this instead of reaching the server. */
    private val noReply = mutableMapOf<String, SocketTimeoutException>()

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        store = SettingsStore(
            PreferenceDataStoreFactory.create(scope = scope, produceFile = { File(tempDir.root, "s.preferences_pb") }),
        )
        val api = HermesApi(okHttp, { snapshot.value.serverUrl }, { snapshot.value })
        val gateway = GatewayClient(okHttp, { snapshot.value.serverUrl }, { "tk" }, scope)
        val connection = ConnectionManager(api, gateway, snapshot, creds, scope)
        val silent = okHttp.newBuilder().addInterceptor(
            Interceptor { chain ->
                val path = chain.request().url.encodedPath
                noReply.entries.firstOrNull { path.startsWith(it.key) }?.let { throw it.value }
                chain.proceed(chain.request())
            },
        ).build()
        repo = HermesRepository(api, store, creds, connection, loginApi = { url -> HermesApi(silent, { url }) })
    }

    @After
    fun tearDown() {
        scope.cancel()
        server.close()
    }

    private fun serverUrl() = server.url("/").toString().trimEnd('/')

    /** What a real Hermes answers on its public health route (docs/protocol/README.md). */
    private fun hermesHealth(version: String) = MockResponse.Builder().code(200).addHeader("Content-Type", "application/json")
        .body("""{"ok":true,"version":"$version","auth_required":true}""").build()

    private fun loginOk() =
        MockResponse.Builder().code(200).addHeader("Set-Cookie", "hermes_session_at=tok1; Path=/").body("{}").build()

    /** How many of the server's requests [seen] has handed out already. */
    private var taken = 0

    /** The requests the server saw since the last call, in order, as `METHOD /path`. */
    private fun seen(): List<String> = List(server.requestCount - taken) {
        taken++
        server.takeRequest(1, TimeUnit.SECONDS)!!.let { r -> "${r.method} ${r.url.encodedPath}" }
    }

    /** The path's own no-reply error (coroutines may hand over a copy of it, with the same class and message). */
    private fun assertNoReply(error: Throwable?) {
        assertTrue(error.toString(), error is SocketTimeoutException)
        assertEquals(NO_REPLY, error!!.message)
    }

    // ---- a root address -------------------------------------------------------------------------------------

    @Test
    fun aRootAddressHealthCheckIsItsOneRequest() = runBlocking<Unit> {
        server.enqueue(hermesHealth("1.0.0"))
        val health = repo.health(serverUrl() + "/").getOrThrow()
        assertEquals("1.0.0", health.version)
        assertEquals(listOf("GET /api/health"), seen())
    }

    @Test
    fun aRootAddressWithoutSchemeSignsInWithTheLoginAloneAndSavesTheRoot() = runBlocking<Unit> {
        server.enqueue(loginOk())
        val bare = serverUrl().removePrefix("http://") + "/"
        assertTrue(repo.signIn(bare, "alice", "pw").isSuccess)
        assertEquals(listOf("POST /auth/password-login"), seen())
        assertEquals(serverUrl(), store.settings.first().serverUrl)
    }

    // ---- a sub-path that is Hermes --------------------------------------------------------------------------

    @Test
    fun aSubPathWhoseHealthAnswersIsKeptAndItsHealthIsNotAskedTwice() = runBlocking<Unit> {
        server.enqueue(hermesHealth("path"))
        val health = repo.health(serverUrl() + "/hermes/").getOrThrow()
        assertEquals("path", health.version)
        assertEquals(listOf("GET /hermes/api/health"), seen())
    }

    @Test
    fun aSignInAtASubPathWhoseHealthAnswersLogsInAndSavesUnderThePath() = runBlocking<Unit> {
        server.enqueue(hermesHealth("path"))
        server.enqueue(loginOk())
        assertTrue(repo.signIn(serverUrl() + "/proxy/hermes", "alice", "pw").isSuccess)
        assertEquals(listOf("GET /proxy/hermes/api/health", "POST /proxy/hermes/auth/password-login"), seen())
        assertEquals(serverUrl() + "/proxy/hermes", store.settings.first().serverUrl)
        assertEquals(serverUrl() + "/proxy/hermes", creds.origin())
    }

    // ---- a sub-path with no reply ---------------------------------------------------------------------------

    @Test
    fun aSubPathWithNoReplyFailsWithItsOwnErrorAndTheRootIsNeverAsked() = runBlocking<Unit> {
        noReply["/hermes/"] = SocketTimeoutException(NO_REPLY)
        server.enqueue(hermesHealth("root")) // a Hermes at the root that must not be asked

        val error = repo.health(serverUrl() + "/hermes").exceptionOrNull()
        assertNoReply(error)
        assertEquals("the root was not asked", 0, server.requestCount)
    }

    @Test
    fun aSignInAtASubPathWithNoReplyFailsWithItsOwnErrorAndSavesNothing() = runBlocking<Unit> {
        noReply["/hermes/"] = SocketTimeoutException(NO_REPLY)
        server.enqueue(hermesHealth("root"))
        server.enqueue(loginOk())

        val error = repo.signIn(serverUrl() + "/hermes", "alice", "pw").exceptionOrNull()
        assertNoReply(error)
        assertEquals("neither the root's health nor a login was asked", 0, server.requestCount)
        assertNull(creds.password())
        assertEquals("", store.settings.first().serverUrl)
    }

    // ---- a sub-path that is no Hermes: the root fallback ----------------------------------------------------

    @Test
    fun aSubPathThatAnswersLikeNoHermesFallsBackToARootThatAnswersARealHermesHealth() = runBlocking<Unit> {
        val pathReplies = mapOf(
            "404 with JSON" to MockResponse.Builder().code(404).body("""{"detail":"Not Found"}""").build(),
            "401" to MockResponse.Builder().code(401).build(),
            "the web app's HTML" to MockResponse.Builder().code(200).addHeader("Content-Type", "text/html")
                .body("<!doctype html><html></html>").build(),
            "500" to MockResponse.Builder().code(500).body("Internal Server Error").build(),
        )
        for ((name, reply) in pathReplies) {
            server.enqueue(reply)
            server.enqueue(hermesHealth("root"))
            val health = repo.health(serverUrl() + "/sessions").getOrNull()
            assertEquals(name, "root", health?.version)
            assertEquals(name, true, health?.authRequired)
            assertEquals(name, listOf("GET /sessions/api/health", "GET /api/health"), seen())
        }
    }

    @Test
    fun aSignInAtAPastedDashboardPageFallsBackToTheRootAndSavesTheRoot() = runBlocking<Unit> {
        server.enqueue(MockResponse.Builder().code(404).body("""{"detail":"Not Found"}""").build())
        server.enqueue(hermesHealth("1.0.0"))
        server.enqueue(loginOk())
        assertTrue(repo.signIn(serverUrl() + "/sessions/abc", "alice", "pw").isSuccess)
        assertEquals(listOf("GET /sessions/abc/api/health", "GET /api/health", "POST /auth/password-login"), seen())
        assertEquals(serverUrl(), store.settings.first().serverUrl)
        assertEquals(serverUrl(), creds.origin())
        assertEquals("pw", creds.password())
    }

    @Test
    fun whenTheRootFailsTooThePathsErrorIsReported() = runBlocking<Unit> {
        server.enqueue(MockResponse.Builder().code(404).body("""{"detail":"path"}""").build())
        server.enqueue(MockResponse.Builder().code(502).body("""{"detail":"root"}""").build())
        val error = repo.health(serverUrl() + "/hermes").exceptionOrNull()
        assertTrue(error.toString(), error is ApiException)
        assertEquals(404, (error as ApiException).code)
        assertEquals(listOf("GET /hermes/api/health", "GET /api/health"), seen())
    }

    private companion object {
        const val NO_REPLY = "no reply from the path"
    }
}
