package app.tsukaima.ui.settings

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import app.tsukaima.data.ConnectionManager
import app.tsukaima.data.HermesRepository
import app.tsukaima.data.api.HermesApi
import app.tsukaima.data.api.PairingDto
import app.tsukaima.data.api.ProfileDto
import app.tsukaima.data.api.SkillDto
import app.tsukaima.data.api.ToolsetDto
import app.tsukaima.data.gateway.GatewayClient
import app.tsukaima.data.prefs.InMemoryCredentialStore
import app.tsukaima.data.prefs.Settings
import app.tsukaima.data.prefs.SettingsStore
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Baseline for how the Settings sections loaded from Hermes (profiles, models, skills, toolsets, pairing, usage)
 * encode "not loaded", "failed" and "empty" in [SettingsUiState], pinned before the 'Couldn't load.' with Retry and
 * 'Nothing here yet.' states (D8, from r1-states-06 and sm-b61) are added.
 *
 * Today:
 *
 * - not loaded is the [SettingsUiState] default: empty lists, `pairing` and `usage` null;
 * - a load that failed (5xx, 401, or no answer at all) leaves exactly that encoding, nothing marks the failure;
 * - a load that answered empty differs from those two only in `pairing`, which becomes an empty [PairingDto];
 * - a failed reload after a good one keeps the earlier lists (each piece keeps its previous value), while a reload
 *   that answers empty replaces them.
 *
 * [SettingsViewModel.loadRemote] is called directly (it awaits every piece), with no stored password so the
 * ViewModel starts no load of its own.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsRemoteSectionsBaselineTest {
    @get:Rule
    val tempDir = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var scope: CoroutineScope
    private lateinit var store: SettingsStore
    private lateinit var connection: ConnectionManager
    private lateinit var repo: HermesRepository
    private val creds = InMemoryCredentialStore()
    private val okHttp = OkHttpClient()
    private val snapshot = MutableStateFlow(Settings())

    /** "METHOD path" of every request the server saw. */
    private val requests = java.util.concurrent.CopyOnWriteArrayList<String>()

    /** path -> response; unknown paths 404. */
    private val routes = java.util.concurrent.ConcurrentHashMap<String, () -> MockResponse>()

    private val vms = mutableListOf<SettingsViewModel>()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.url.encodedPath
                    requests += "${request.method} $path"
                    return routes[path]?.invoke() ?: MockResponse.Builder().code(404).build()
                }
            }
            start()
        }
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        store = SettingsStore(
            PreferenceDataStoreFactory.create(scope = scope, produceFile = { File(tempDir.root, "s.preferences_pb") }),
        )
        val api = HermesApi(okHttp, { snapshot.value.serverUrl }, { snapshot.value })
        val gateway = GatewayClient(okHttp, { snapshot.value.serverUrl }, { "tk" }, scope)
        connection = ConnectionManager(api, gateway, snapshot, creds, scope)
        repo = HermesRepository(api, store, creds, connection, loginApi = { url -> HermesApi(okHttp, { url }) })
    }

    @After
    fun tearDown() {
        runBlocking { vms.forEach { it.viewModelScope.coroutineContext[Job]?.cancelAndJoin() } }
        Dispatchers.resetMain()
        scope.cancel()
        server.close()
    }

    /** The Hermes-backed part of [SettingsUiState], the part this baseline is about. */
    private data class Remote(
        val profiles: List<ProfileDto>,
        val models: List<Pair<String, String>>,
        val model: String?,
        val skills: List<SkillDto>,
        val toolsets: List<ToolsetDto>,
        val pairing: PairingDto?,
        val pendingPairing: List<PairingEntry>,
        val approvedPairing: List<PairingEntry>,
        val usage: String?,
    )

    private fun SettingsUiState.remote() =
        Remote(profiles, models, model, skills, toolsets, pairing, pendingPairing, approvedPairing, usage)

    private val notLoaded = SettingsUiState().remote()

    private fun json(body: String) = MockResponse.Builder().code(200).body(body).build()

    private fun status(code: Int) = MockResponse.Builder().code(code).build()

    private val paths = listOf(
        "/api/profiles", "/api/model/options", "/api/skills", "/api/tools/toolsets", "/api/pairing", "/api/analytics/usage",
    )

    private fun answerAll(response: () -> MockResponse) = paths.forEach { routes[it] = response }

    private fun answerEmpty() {
        routes["/api/profiles"] = { json("""{"profiles":[]}""") }
        routes["/api/model/options"] = { json("""{"providers":[]}""") }
        routes["/api/skills"] = { json("[]") }
        routes["/api/tools/toolsets"] = { json("[]") }
        routes["/api/pairing"] = { json("""{"pending":[],"approved":[]}""") }
        routes["/api/analytics/usage"] = { json("{}") }
    }

    private fun answerFull() {
        routes["/api/profiles"] = { json("""{"profiles":[{"name":"default","is_default":true}]}""") }
        routes["/api/model/options"] = {
            json("""{"provider":"openrouter","model":"m1","providers":[{"slug":"openrouter","models":["m1","m2"]}]}""")
        }
        routes["/api/skills"] = { json("""[{"name":"airtable","enabled":true}]""") }
        routes["/api/tools/toolsets"] = { json("""[{"name":"todo","enabled":true}]""") }
        routes["/api/pairing"] = {
            json("""{"pending":[],"approved":[{"platform":"telegram","user_id":"42","user_name":"alice"}]}""")
        }
        routes["/api/analytics/usage"] = { json("""{"totals":{"total_sessions":3}}""") }
    }

    /** A ViewModel for a server URL with no stored password: it loads nothing by itself. */
    private suspend fun vm(): SettingsViewModel {
        val url = "http://${server.hostName}:${server.port}"
        store.update { it.copy(serverUrl = url, onboarded = true) }
        snapshot.value = Settings(serverUrl = url)
        val vm = SettingsViewModel(repo, store, creds, connection).also { vms += it }
        withTimeout(30_000) { vm.state.first { it.storedUrl == url } }
        return vm
    }

    @Test
    fun `with no load yet every Hermes-backed section is in the default encoding`() = runBlocking<Unit> {
        val vm = vm()
        kotlinx.coroutines.delay(100)
        assertFalse(vm.state.value.passwordSaved)
        assertTrue("nothing was asked", requests.isEmpty())
        assertEquals(notLoaded, vm.state.value.remote())
        assertTrue(notLoaded.skills.isEmpty() && notLoaded.toolsets.isEmpty() && notLoaded.profiles.isEmpty())
        assertNull(notLoaded.pairing)
        assertNull(notLoaded.usage)
    }

    @Test
    fun `a load the server refuses with 503 looks exactly like no load`() = runBlocking<Unit> {
        answerAll { status(503) }
        val vm = vm()
        vm.loadRemote()
        assertEquals(paths.toSet(), requests.map { it.removePrefix("GET ") }.toSet())
        assertEquals(notLoaded, vm.state.value.remote())
    }

    @Test
    fun `a load refused with 401 looks exactly like no load, and only flags the auth failure on the connection`() = runBlocking<Unit> {
        answerAll { status(401) }
        val vm = vm()
        assertFalse(connection.authRequired.value)
        vm.loadRemote()
        assertEquals(notLoaded, vm.state.value.remote())
        assertTrue(connection.authRequired.value)
    }

    @Test
    fun `a load Hermes never answers looks exactly like no load`() = runBlocking<Unit> {
        val vm = vm()
        server.close()
        vm.loadRemote()
        assertEquals(notLoaded, vm.state.value.remote())
    }

    @Test
    fun `a load that answers empty differs from a failed one only in pairing`() = runBlocking<Unit> {
        answerEmpty()
        val vm = vm()
        vm.loadRemote()
        val empty = vm.state.value.remote()
        assertNotEquals(notLoaded, empty)
        assertEquals(notLoaded.copy(pairing = PairingDto()), empty)
    }

    @Test
    fun `a failed reload keeps the last good sections while an empty one clears them`() = runBlocking<Unit> {
        answerFull()
        val vm = vm()
        vm.loadRemote()
        val good = vm.state.value.remote()
        assertEquals(listOf("airtable"), good.skills.map { it.name })
        assertEquals(listOf("todo"), good.toolsets.map { it.name })
        assertEquals(listOf("openrouter" to "m1", "openrouter" to "m2"), good.models)
        assertEquals(listOf("alice"), good.approvedPairing.map { it.who })
        assertEquals("3 sessions", good.usage)

        answerAll { status(503) }
        vm.loadRemote()
        assertEquals("a failed piece keeps its previous value", good, vm.state.value.remote())

        answerEmpty()
        vm.loadRemote()
        val cleared = vm.state.value.remote()
        assertTrue(cleared.skills.isEmpty())
        assertTrue(cleared.toolsets.isEmpty())
        assertTrue(cleared.profiles.isEmpty())
        assertTrue(cleared.models.isEmpty())
        assertTrue(cleared.approvedPairing.isEmpty())
        assertEquals(PairingDto(), cleared.pairing)
        // Usage with no totals summarises to null, so it clears too; the model alone keeps the earlier pick
        // (`it.model ?: o.model`).
        assertNull(cleared.usage)
        assertEquals("m1", cleared.model)
    }
}
