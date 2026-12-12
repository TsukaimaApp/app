package app.tsukaima.data

import app.tsukaima.data.api.HermesApi
import app.tsukaima.data.api.HermesJson
import app.tsukaima.data.api.StatusDto
import app.tsukaima.data.gateway.ConnectionState
import app.tsukaima.data.gateway.GatewayClient
import app.tsukaima.data.prefs.InMemoryCredentialStore
import app.tsukaima.data.prefs.Settings
import app.tsukaima.domain.chat.AgentStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * The server status the chat line shows, pinned before the gateway-state (LER-6) and offline-follows-the-socket
 * (h:network-offline-poll) fixes: a running gateway leaves the line to the chat, a stopped one shows Stopped, a failed
 * poll with no socket shows Offline, and an auth failure holds until it is cleared.
 *
 * Deliberately not pinned: what other gateway states (draining, degraded, starting) map to, and what a failed poll
 * shows while the chat socket is connected. Those are what the fixes change.
 */
class ConnectionManagerBaselineTest {
    private lateinit var server: MockWebServer
    private lateinit var scope: CoroutineScope
    private val okHttp = OkHttpClient()
    private val creds = InMemoryCredentialStore()
    private lateinit var settings: MutableStateFlow<Settings?>
    private val managers = mutableListOf<ConnectionManager>()
    private val wsUpgrades = AtomicInteger()
    private val clock = AtomicLong(1_000)

    @Volatile private var statusCode = 200

    @Volatile private var statusBody = RUNNING

    /** Server side of the chat socket: answers the capabilities frame with ready. */
    private val ready = object : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            val method = runCatching { HermesJson.parseToJsonElement(text).jsonObject["method"]?.jsonPrimitive?.content }.getOrNull()
            if (method == "client.capabilities") webSocket.send(READY)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null) // finish the handshake so the server can shut down promptly
        }
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/api/status" -> MockResponse.Builder().code(statusCode)
                    .addHeader("Content-Type", "application/json")
                    .body(if (statusCode == 200) statusBody else """{"detail":"Unauthorized"}""")
                    .build()
                "/api/ws" -> {
                    wsUpgrades.incrementAndGet()
                    MockResponse.Builder().webSocketUpgrade(ready).build()
                }
                else -> MockResponse.Builder().code(404).build()
            }
        }
        server.start()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        settings = MutableStateFlow<Settings?>(Settings(serverUrl = server.url("/").toString().trimEnd('/'), username = "u"))
    }

    @After
    fun tearDown() {
        managers.forEach { it.stop() }
        scope.cancel()
        server.close()
    }

    private fun manager(pollMs: Long = 20_000): ConnectionManager {
        val api = HermesApi(okHttp, { settings.value?.serverUrl.orEmpty() }, { settings.value ?: Settings() })
        val gateway = GatewayClient(
            client = okHttp,
            baseUrl = { settings.value?.serverUrl.orEmpty() },
            ticket = { "tk" },
            scope = scope,
            backoffMs = listOf(20L),
        )
        return ConnectionManager(api, gateway, settings, creds, scope, pollMs, now = { clock.incrementAndGet() })
            .also { managers += it }
    }

    private suspend fun <T> await(block: suspend () -> T): T = withTimeout(5_000) { block() }

    private fun status(state: String) = StatusDto(version = "1.0", gatewayState = state)

    @Test
    fun aRunningGatewayLeavesTheStatusLineToTheChatWithOrWithoutASocket() {
        for (connection in ConnectionState.entries) {
            assertNull(connection.name, HermesState(reachable = true, status = status("running"), connection = connection).gatewayStatus())
        }
    }

    @Test
    fun aStoppedGatewayShowsStopped() {
        assertEquals(AgentStatus.Stopped, HermesState(reachable = true, status = status("stopped")).gatewayStatus())
    }

    @Test
    fun anUnreachableServerWithNoSocketShowsOfflineWhateverItLastSaid() {
        val gone = HermesState(reachable = false, connection = ConnectionState.Disconnected)
        assertEquals(AgentStatus.Offline, gone.gatewayStatus())
        assertEquals(AgentStatus.Offline, gone.copy(status = status("running"), lastSeenAt = 5L).gatewayStatus())
        assertEquals(AgentStatus.Offline, gone.copy(status = status("stopped"), lastSeenAt = 5L).gatewayStatus())
    }

    @Test
    fun nothingPolledYetShowsNoServerStatus() {
        assertNull(HermesState().gatewayStatus())
    }

    @Test
    fun aPolledRunningGatewayIsReachableAndLeavesTheStatusToTheChat() = runBlocking<Unit> {
        val cm = manager()
        cm.refreshNow()
        val state = cm.hermes.value
        assertTrue(state.reachable)
        assertEquals("running", state.status!!.gatewayState)
        assertNull(state.gatewayStatus())
        assertFalse(cm.authRequired.value)
    }

    @Test
    fun aPolledStoppedGatewayShowsStopped() = runBlocking<Unit> {
        statusBody = """{"version":"1.0","gateway_running":false,"gateway_state":"stopped"}"""
        val cm = manager()
        cm.refreshNow()
        assertTrue(cm.hermes.value.reachable)
        assertEquals(AgentStatus.Stopped, cm.hermes.value.gatewayStatus())
    }

    @Test
    fun aFailedFirstPollWithNoSocketShowsOffline() = runBlocking<Unit> {
        val cm = manager()
        server.close()
        cm.refreshNow()
        val state = cm.hermes.value
        assertFalse(state.reachable)
        assertNull("nothing was ever seen", state.lastSeenAt)
        assertEquals(ConnectionState.Disconnected, state.connection)
        assertEquals(AgentStatus.Offline, state.gatewayStatus())
    }

    @Test
    fun anAuthFailureKeepsAuthRequiredAndTheSocketDownUntilItIsCleared() = runBlocking<Unit> {
        creds.save("pw", "tok", settings.value!!.serverUrl)
        statusCode = 401
        val cm = manager(pollMs = 50)
        cm.start()
        await { cm.authRequired.first { it } }
        // refreshNow() flips authRequired before it publishes the poll, so wait for the state that goes with it.
        val rejected = await { cm.hermes.first { it.reachable && it.lastSeenAt != null } }
        assertTrue("the server answered: not offline", rejected.reachable)
        assertTrue(rejected.lastSeenAt != null)
        assertFalse(rejected.gatewayStatus() == AgentStatus.Offline)

        // The server accepts status polls again, but only signing in clears the failure.
        statusCode = 200
        await { cm.hermes.first { it.status != null } }
        delay(300)
        assertTrue("a good poll does not clear the auth failure", cm.authRequired.value)
        assertEquals("no socket while sign-in is required", 0, wsUpgrades.get())
        assertEquals(ConnectionState.Disconnected, cm.hermes.value.connection)

        cm.clearAuthRequired()
        await { cm.hermes.first { it.connection == ConnectionState.Connected } }
        assertFalse(cm.authRequired.value)
    }

    private companion object {
        const val RUNNING = """{"version":"1.0","gateway_running":true,"gateway_state":"running"}"""
        const val READY =
            """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","session_id":"","payload":{"replay_epoch":1}}}"""
    }
}
