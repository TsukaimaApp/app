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
import java.util.concurrent.TimeUnit

/**
 * The L1 follow-up to [HermesRepository]'s private `probeBase` (reached through [HermesRepository.health] with a URL
 * and [HermesRepository.signIn]): when a pasted sub-path answers like no Hermes, the root of the same scheme, host and
 * port is taken only when its health reply reads as Hermes's health object (`ok` or `version` set). Another web server
 * at the root that answers `/api/health` with an empty or foreign JSON object (or no object at all) is no Hermes: the
 * path's own failure is reported and nothing is saved. A sub-path whose health route answers is kept as before, whatever
 * that reply holds. The rest of the address probing is pinned by [HermesRepositoryProbeBaseBaselineTest].
 */
class HermesRepositoryProbeBaseTest {
    @get:Rule
    val tempDir = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var scope: CoroutineScope
    private lateinit var store: SettingsStore
    private val okHttp = OkHttpClient()
    private val creds = InMemoryCredentialStore()
    private val snapshot = MutableStateFlow(Settings())
    private lateinit var repo: HermesRepository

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
        repo = HermesRepository(api, store, creds, connection, loginApi = { url -> HermesApi(okHttp, { url }) })
    }

    @After
    fun tearDown() {
        scope.cancel()
        server.close()
    }

    private fun serverUrl() = server.url("/").toString().trimEnd('/')

    private fun json(body: String) =
        MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(body).build()

    private fun pathNotFound() = MockResponse.Builder().code(404).body("""{"detail":"Not Found"}""").build()

    private fun loginOk() =
        MockResponse.Builder().code(200).addHeader("Set-Cookie", "hermes_session_at=tok1; Path=/").body("{}").build()

    /** How many of the server's requests [seen] has handed out already. */
    private var taken = 0

    /** The requests the server saw since the last call, in order, as `METHOD /path`. */
    private fun seen(): List<String> = List(server.requestCount - taken) {
        taken++
        server.takeRequest(1, TimeUnit.SECONDS)!!.let { r -> "${r.method} ${r.url.encodedPath}" }
    }

    /** Root health replies from a web server that is no Hermes, each a 200. */
    private val foreignRootReplies = mapOf(
        "an empty object" to """{}""",
        "a foreign JSON object" to """{"status":"up","uptime":12}""",
        "only auth_required" to """{"auth_required":true}""",
        "a JSON array" to """[]""",
    )

    @Test
    fun aRootThatAnswersAnEmptyOrForeignJsonHealthIsNotTakenAndThePathsErrorIsReported() = runBlocking<Unit> {
        for ((name, body) in foreignRootReplies) {
            server.enqueue(pathNotFound())
            server.enqueue(json(body))
            val error = repo.health(serverUrl() + "/sessions").exceptionOrNull()
            assertTrue("$name: $error", error is ApiException)
            assertEquals(name, 404, (error as ApiException).code)
            assertEquals(name, listOf("GET /sessions/api/health", "GET /api/health"), seen())
        }
    }

    @Test
    fun aSignInWhereTheRootAnswersAnEmptyObjectFailsWithThePathsErrorAndSavesNothing() = runBlocking<Unit> {
        server.enqueue(pathNotFound())
        server.enqueue(json("{}"))
        server.enqueue(loginOk()) // a login that must not be asked

        val error = repo.signIn(serverUrl() + "/sessions/abc", "alice", "pw").exceptionOrNull()
        assertTrue(error.toString(), error is ApiException)
        assertEquals(404, (error as ApiException).code)
        assertEquals(listOf("GET /sessions/abc/api/health", "GET /api/health"), seen())
        assertNull(creds.password())
        assertNull(creds.origin())
        assertEquals("", store.settings.first().serverUrl)
    }

    @Test
    fun aRootHealthWithOnlyOkOrOnlyVersionSetIsTakenAsHermes() = runBlocking<Unit> {
        val hermesReplies = mapOf(
            "ok only" to """{"ok":true}""" to null,
            "version only" to """{"version":"1.0.0"}""" to "1.0.0",
        )
        for ((reply, version) in hermesReplies) {
            val (name, body) = reply
            server.enqueue(pathNotFound())
            server.enqueue(json(body))
            val health = repo.health(serverUrl() + "/sessions").getOrNull()
            assertTrue(name, health != null)
            assertEquals(name, version, health!!.version)
            assertEquals(name, listOf("GET /sessions/api/health", "GET /api/health"), seen())
        }
    }

    @Test
    fun aSubPathWhoseHealthRouteAnswersAnEmptyObjectIsStillKept() = runBlocking<Unit> {
        server.enqueue(json("{}"))
        server.enqueue(loginOk())
        assertTrue(repo.signIn(serverUrl() + "/proxy/hermes", "alice", "pw").isSuccess)
        assertEquals(listOf("GET /proxy/hermes/api/health", "POST /proxy/hermes/auth/password-login"), seen())
        assertEquals(serverUrl() + "/proxy/hermes", store.settings.first().serverUrl)
    }
}
