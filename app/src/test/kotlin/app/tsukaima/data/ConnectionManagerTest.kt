package app.tsukaima.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import app.tsukaima.data.api.HermesApi
import app.tsukaima.data.api.HermesJson
import app.tsukaima.data.api.StatusDto
import app.tsukaima.data.gateway.ConnectionState
import app.tsukaima.data.gateway.GatewayClient
import app.tsukaima.data.prefs.CredentialStore
import app.tsukaima.data.prefs.InMemoryCredentialStore
import app.tsukaima.data.prefs.Settings
import app.tsukaima.data.prefs.SettingsStore
import app.tsukaima.domain.chat.AgentStatus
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class ConnectionManagerTest {
    @get:Rule
    val tempDir = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var scope: CoroutineScope
    private val okHttp = OkHttpClient()
    private val creds = InMemoryCredentialStore()
    private lateinit var settings: MutableStateFlow<Settings?>
    private val managers = mutableListOf<ConnectionManager>()
    private val wsUpgrades = AtomicInteger()
    private val statusPolls = AtomicInteger()

    @Volatile private var statusBody = STATUS_RUNNING

    /** The next this many `/api/status` polls fail with a 502, as from a proxy while the gateway is restarting. */
    private val failStatusPolls = AtomicInteger()

    /** Server side of the chat socket: answers capabilities with ready, then pushes one approval request. */
    @Volatile private var wsListener: WebSocketListener? = null

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/api/status" -> if (failStatusPolls.getAndUpdate { maxOf(0, it - 1) } > 0) {
                    MockResponse.Builder().code(502).build()
                } else MockResponse.Builder().also { statusPolls.incrementAndGet() }
                    .addHeader("Content-Type", "application/json")
                    .body(statusBody)
                    .build()
                "/api/ws" -> {
                    wsUpgrades.incrementAndGet()
                    wsListener?.let { MockResponse.Builder().webSocketUpgrade(it).build() }
                        ?: MockResponse.Builder().code(404).build()
                }
                else -> MockResponse.Builder().code(404).build()
            }
        }
        server.start()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        settings = MutableStateFlow<Settings?>(Settings(serverUrl = serverUrl(), username = "u"))
    }

    @After
    fun tearDown() {
        managers.forEach { it.stop() }
        scope.cancel()
        server.close()
    }

    private fun serverUrl() = server.url("/").toString().trimEnd('/')

    private val clock = AtomicLong(1_000)

    private fun manager(
        pollMs: Long = 20_000,
        credStore: CredentialStore = creds,
        backgroundPollMs: Long = 60_000,
    ): ConnectionManager {
        val api = HermesApi(okHttp, { settings.value?.serverUrl.orEmpty() }, { settings.value ?: Settings() })
        val gateway = GatewayClient(
            client = okHttp,
            baseUrl = { settings.value?.serverUrl.orEmpty() },
            ticket = { "tk" },
            scope = scope,
            backoffMs = listOf(20L),
        )
        return ConnectionManager(
            api, gateway, settings, credStore, scope, pollMs,
            backgroundPollMs = backgroundPollMs,
            now = { clock.incrementAndGet() },
        )
            .also { managers += it }
    }

    private suspend fun <T> await(block: suspend () -> T): T = withTimeout(TIMEOUT_MS) { block() }

    /** Server side of the chat socket that answers the capabilities frame with ready and nothing else. */
    private fun readyListener() = object : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            if (method(text) == "client.capabilities") webSocket.send(READY)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null) // finish the handshake so the server can shut down promptly
        }
    }

    @Test
    fun pollMarksUnreachableOnIoError() = runBlocking<Unit> {
        val cm = manager()
        cm.refreshNow()
        val seen = cm.hermes.value
        assertTrue(seen.reachable)
        val lastSeen = seen.lastSeenAt
        assertNotNull(lastSeen)

        server.close()
        cm.refreshNow()
        val down = cm.hermes.value
        assertFalse(down.reachable)
        assertEquals(lastSeen, down.lastSeenAt)
        assertEquals("1.0", down.status?.version) // last known status kept
        assertEquals(AgentStatus.Offline, down.gatewayStatus())
    }

    @Test
    fun coldStartDoesNotPublishOfflineBeforeSettingsLoad() = runBlocking<Unit> {
        settings.value = null // DataStore not loaded yet
        val cm = manager() // 20 s poll: only the load itself can trigger the first poll in time
        cm.start()
        delay(200)
        assertTrue("no offline flash before settings load", cm.hermes.value.reachable)
        assertNull(cm.hermes.value.gatewayStatus())
        assertEquals("no poll against default settings", 0, server.requestCount)

        settings.value = Settings(serverUrl = serverUrl(), username = "u")
        val loaded = await { cm.hermes.first { it.status != null } }
        assertTrue(loaded.reachable)
    }

    @Test
    fun emptyServerUrlLeavesReachableDefault() = runBlocking<Unit> {
        settings.value = Settings()
        val cm = manager()
        cm.refreshNow()
        assertTrue(cm.hermes.value.reachable)
        assertNull(cm.hermes.value.gatewayStatus())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun urlChangeWakesPollLoop() = runBlocking<Unit> {
        val other = MockWebServer().apply {
            enqueue(
                MockResponse.Builder().addHeader("Content-Type", "application/json")
                    .body("""{"version":"other","gateway_state":"running"}""").build(),
            )
            start()
        }
        try {
            val cm = manager() // 20 s poll: only the URL change can trigger the second poll in time
            cm.start()
            await { cm.hermes.first { it.status?.version == "1.0" } }
            settings.value = Settings(serverUrl = other.url("/").toString().trimEnd('/'))
            await { cm.hermes.first { it.status?.version == "other" } }
        } finally {
            other.close()
        }
    }

    @Test
    fun stopIsNotUndoneByInFlightPoll() = runBlocking<Unit> {
        wsListener = object : WebSocketListener() {}
        val inSync = CountDownLatch(1)
        val release = CountDownLatch(1)
        // password() is first read by syncGateway, after refreshNow: block there to hold an iteration in flight.
        val blocking = object : CredentialStore by InMemoryCredentialStore() {
            private val first = AtomicBoolean(true)
            override fun password(): String {
                if (first.getAndSet(false)) {
                    inSync.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
                return "pw"
            }
        }
        val cm = manager(credStore = blocking)
        cm.start()
        assertTrue(inSync.await(5, TimeUnit.SECONDS))
        cm.stop()
        release.countDown()
        delay(300)
        assertEquals(ConnectionState.Disconnected, cm.hermes.value.connection)
        assertEquals("gateway must not connect after stop()", 0, wsUpgrades.get())
    }

    @Test
    fun pollMarksStoppedGateway() = runBlocking<Unit> {
        statusBody = """{"version":"0.9","gateway_running":false,"gateway_state":"stopped"}"""
        val cm = manager(pollMs = 50)
        cm.start()
        val state = await { cm.hermes.first { it.status != null } }
        assertTrue(state.reachable)
        assertEquals("stopped", state.status!!.gatewayState)
        assertTrue(state.gatewayStatus() is AgentStatus.Stopped)
    }

    @Test
    fun runningGatewayLeavesStatusToChat() = runBlocking<Unit> {
        val cm = manager()
        cm.refreshNow()
        assertNull(cm.hermes.value.gatewayStatus())
    }

    @Test
    fun aDegradedStartingOrDrainingGatewayThatStillRunsLeavesTheStatusLineToTheChat() {
        for (state in listOf("degraded", "starting", "draining", null)) {
            val polled = HermesState(status = StatusDto(gatewayRunning = true, gatewayState = state))
            assertNull("gateway_state $state", polled.gatewayStatus())
        }
    }

    @Test
    fun aGatewayThatIsNotRunningOrFailedToStartShowsStopped() {
        for (status in listOf(
            StatusDto(gatewayRunning = false, gatewayState = "degraded"),
            StatusDto(gatewayRunning = false, gatewayState = null),
            StatusDto(gatewayRunning = true, gatewayState = "startup_failed"),
            StatusDto(gatewayState = "stopped"),
        )) {
            assertEquals(status.toString(), AgentStatus.Stopped, HermesState(status = status).gatewayStatus())
        }
    }

    @Test
    fun aConnectedSocketKeepsTheServerReachableThroughAFailedPoll() = runBlocking<Unit> {
        wsListener = readyListener()
        creds.save("pw", "tok", serverUrl())
        val cm = manager()
        cm.start()
        await { cm.hermes.first { it.connection == ConnectionState.Connected && it.status != null } }

        failStatusPolls.set(1)
        cm.refreshNow()
        assertTrue("the socket is live: not offline", cm.hermes.value.reachable)
        assertNull(cm.hermes.value.gatewayStatus())

        cm.stop() // without the socket the failed poll counts again
        val down = await { cm.hermes.first { it.connection == ConnectionState.Disconnected } }
        assertEquals(AgentStatus.Offline, down.gatewayStatus())
    }

    @Test
    fun aSocketConnectingAfterAFailedPollWakesThePollAtOnce() = runBlocking<Unit> {
        wsListener = readyListener()
        creds.save("pw", "tok", serverUrl())
        failStatusPolls.set(1) // the first poll fails; the socket connects right after it
        val cm = manager() // 20 s poll: only the socket coming up can trigger the second poll in time
        cm.start()
        val polled = await { cm.hermes.first { it.status != null } }
        assertTrue(polled.reachable)
        assertEquals("1.0", polled.status?.version)
        assertNull(polled.gatewayStatus())
    }

    @Test
    fun refreshNowUpdatesImmediately() = runBlocking<Unit> {
        val cm = manager()
        assertNull(cm.hermes.value.status)
        statusBody = """{"version":"1.2.3","gateway_state":"running"}"""
        cm.refreshNow()
        val state = cm.hermes.value
        assertTrue(state.reachable)
        assertEquals("1.2.3", state.status?.version)
        assertNotNull(state.lastSeenAt)
    }

    @Test
    fun simulateOfflineForcesUnreachable() = runBlocking<Unit> {
        val cm = manager()
        cm.refreshNow()
        assertTrue(cm.hermes.value.reachable)

        cm.simulateOffline.value = true
        val offline = await { cm.hermes.first { !it.reachable } }
        assertEquals(AgentStatus.Offline, offline.gatewayStatus())
        cm.refreshNow()
        assertFalse("a successful poll must not override simulateOffline", cm.hermes.value.reachable)

        cm.simulateOffline.value = false
        await { cm.hermes.first { it.reachable } }
    }

    @Test
    fun gatewayNotConnectedWhenNoPasswordStored() = runBlocking<Unit> {
        val cm = manager(pollMs = 50)
        cm.start()
        await { cm.hermes.first { it.status != null } }
        delay(200)
        assertEquals(ConnectionState.Disconnected, cm.hermes.value.connection)
        assertEquals(0, wsUpgrades.get())
    }

    @Test
    fun serverRequestsReplayToLateSubscriber() = runBlocking<Unit> {
        wsListener = object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (method(text) == "client.capabilities") {
                    webSocket.send(READY)
                    webSocket.send(
                        """{"jsonrpc":"2.0","id":"srq-1","method":"approval","params":{"command":"ls"}}""",
                    )
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null) // finish the handshake so the server can shut down promptly
            }
        }
        creds.save("pw", "tok", serverUrl())
        val cm = manager()
        cm.start()
        cm.start() // idempotent: still exactly one collector of the gateway's single-consumer flow
        await { cm.hermes.first { it.connection == ConnectionState.Connected } }
        // Wait until the request has been forwarded, then subscribe for the first time.
        await { while (cm.serverRequests.replayCache.isEmpty()) delay(10) }

        val req = await { cm.serverRequests.first() }
        assertEquals("srq-1", req.id)
        assertEquals("approval", req.method)
        assertEquals(1, cm.serverRequests.replayCache.size)
    }

    @Test
    fun aReofferedPromptIsEmittedOnlyWhenAskableAndNeitherAnsweredNorClosed() {
        val cm = manager()
        fun req(id: String, method: String, params: String = """{"session_id":"live-1"}""") =
            app.tsukaima.data.gateway.Frame.ServerRequest(id, method, HermesJson.parseToJsonElement(params).jsonObject)
        cm.closedRequestIds.add("prompt-closed")
        assertTrue(cm.reoffer(req("prompt-a", "approval"), emptySet()))
        assertFalse("answered", cm.reoffer(req("prompt-b", "approval"), setOf("prompt-b")))
        assertFalse("withdrawn", cm.reoffer(req("prompt-closed", "approval"), emptySet()))
        assertFalse("never routed: the router would answer it", cm.reoffer(req("srq-p", "preview.read"), emptySet()))
        assertFalse("no askable question", cm.reoffer(req("prompt-q0", "clarify"), emptySet()))
        assertTrue(cm.reoffer(req("prompt-q", "clarify", """{"session_id":"live-1","questions":[{"qid":"q","question":"Colour?"}]}"""), emptySet()))
        assertTrue(cm.reoffer(req("srq-s", "secret"), emptySet()))
        assertEquals(listOf("prompt-a", "prompt-q", "srq-s"), cm.serverRequests.replayCache.map { it.id })
    }

    @Test
    fun approvalsClarifyAndMaskedPromptsForwarded() = runBlocking<Unit> {
        val answers = java.util.concurrent.ConcurrentHashMap<String, kotlinx.serialization.json.JsonObject>()
        wsListener = object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = HermesJson.parseToJsonElement(text).jsonObject
                val id = frame["id"]?.jsonPrimitive?.content
                if (id != null && id.startsWith("srq-")) answers[id] = frame
                if (method(text) == "client.capabilities") {
                    webSocket.send(READY)
                    for ((rid, m) in listOf("srq-c" to "clarify", "srq-p" to "preview.read", "srq-s" to "secret", "srq-v" to "vault.code", "srq-a" to "approval")) {
                        val qs = if (m == "clarify") ""","questions":[{"qid":"q1","question":"Colour?"}]""" else ""
                        webSocket.send("""{"jsonrpc":"2.0","id":"$rid","method":"$m","params":{"session_id":"live-1"$qs}}""")
                    }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }
        }
        creds.save("pw", "tok", serverUrl())
        val cm = manager()
        cm.start()
        await { while (answers.isEmpty() || cm.serverRequests.replayCache.size < 4) delay(10) }

        assertEquals(listOf("srq-c", "srq-s", "srq-v", "srq-a"), cm.serverRequests.replayCache.map { it.id })
        assertNull("clarify waits for the user", answers["srq-c"])
        assertNull("a secret waits for the masked card", answers["srq-s"])
        assertEquals("4404", answers["srq-p"]!!["error"]!!.jsonObject["code"]!!.jsonPrimitive.content)
        assertNull("a vault code waits for the card", answers["srq-v"])
        assertNull("approvals wait for the user", answers["srq-a"])
    }

    @Test
    fun backgroundModeKeepsGatewayAndPollsSlower() = runBlocking<Unit> {
        wsListener = object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (method(text) == "client.capabilities") webSocket.send(READY)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null) // finish the handshake so the server can shut down promptly
            }
        }
        creds.save("pw", "tok", serverUrl())
        val cm = manager(pollMs = 50, backgroundPollMs = 60_000)
        cm.startBackground()
        await { cm.hermes.first { it.connection == ConnectionState.Connected } }
        delay(400)
        assertEquals("background polls every 60 s, not every 50 ms", 1, statusPolls.get())

        cm.start() // back to the foreground: same loop, fast interval, refreshed now
        await { while (statusPolls.get() < 4) delay(20) }
        assertEquals(ConnectionState.Connected, cm.hermes.value.connection)
        assertEquals(1, wsUpgrades.get())
        cm.stop()
        await { cm.hermes.first { it.connection == ConnectionState.Disconnected } }
    }

    @Test
    fun handoffToBackgroundKeepsSocket() = runBlocking<Unit> {
        wsListener = object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (method(text) == "client.capabilities") webSocket.send(READY)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }
        }
        creds.save("pw", "tok", serverUrl())
        val cm = manager(pollMs = 50, backgroundPollMs = 60_000)
        cm.start()
        await { cm.hermes.first { it.connection == ConnectionState.Connected } }
        val states = mutableListOf<ConnectionState>()
        val watch = scope.launch { cm.hermes.collect { states += it.connection } }

        cm.startBackground() // ON_STOP hand-off: same loop, same socket
        delay(300)
        cm.start() // ON_START: back to foreground polling, still the same socket
        delay(300)

        watch.cancel()
        assertTrue("never disconnected: $states", states.all { it == ConnectionState.Connected })
        assertEquals(1, wsUpgrades.get())
        cm.stop()
        await { cm.hermes.first { it.connection == ConnectionState.Disconnected } }
    }

    @Test
    fun authRequiredSetOnFailureAndCleared() {
        val cm = manager()
        assertFalse(cm.authRequired.value)
        cm.reportAuthFailure()
        assertTrue(cm.authRequired.value)
        cm.clearAuthRequired()
        assertFalse(cm.authRequired.value)
    }

    @Test
    fun anAuthFailureOfACallStartedBeforeTheSignInDoesNotAskForSignInAgain() {
        val cm = manager()
        val old = cm.authEpoch // a call made with the old credentials starts
        cm.clearAuthRequired() // the sign-in succeeds while it is in flight
        cm.reportAuthFailure(old)
        assertFalse("the old credentials' failure is not the new ones'", cm.authRequired.value)

        cm.reportAuthFailure(cm.authEpoch)
        assertTrue("a failure of the current sign-in still counts", cm.authRequired.value)

        val beforeSignOut = cm.authEpoch
        cm.signOut()
        cm.reportAuthFailure(beforeSignOut)
        assertFalse("nor does one from before a sign-out", cm.authRequired.value)
    }

    @Test
    fun aWakeSentWhileNoLoopRanDoesNotMakeTheNextLoopPollTwice() = runBlocking<Unit> {
        val cm = manager() // 20 s poll: a second poll within the wait can only come from a stale wake
        cm.clearAuthRequired() // a sign-in with no loop running
        cm.start()
        await { while (statusPolls.get() < 1) delay(10) }
        delay(300)
        assertEquals(1, statusPolls.get())
    }

    @Test
    fun aFailedPollAgainstANewServerDoesNotShowTheOldServersStatus() = runBlocking<Unit> {
        val cm = manager()
        cm.refreshNow()
        assertEquals("1.0", cm.hermes.value.status?.version)

        val gone = MockWebServer().apply { start() }
        val goneUrl = gone.url("/").toString().trimEnd('/')
        gone.close()
        settings.value = Settings(serverUrl = goneUrl, username = "u")
        cm.refreshNow()
        val down = cm.hermes.value
        assertFalse(down.reachable)
        assertNull("no status was ever seen from the new server", down.status)
        assertNull(down.lastSeenAt)
    }

    @Test
    fun signOutForgetsTheAssistantsChatAlongWithTheLastSession() = runBlocking<Unit> {
        val store = SettingsStore(
            PreferenceDataStoreFactory.create(scope = scope, produceFile = { File(tempDir.root, "s.preferences_pb") }),
        )
        store.update {
            it.copy(onboarded = true, lastSessionId = "s1", lastChatId = "c1", assistSessionId = "a1", assistSessionAt = 5L)
        }
        val api = HermesApi(okHttp, { settings.value?.serverUrl.orEmpty() }, { settings.value ?: Settings() })
        val repo = HermesRepository(api, store, creds, manager(), loginApi = { url -> HermesApi(okHttp, { url }) })

        assertTrue(repo.signOut().isSuccess)
        val after = store.settings.first()
        assertFalse(after.onboarded)
        assertNull(after.lastSessionId)
        assertNull("the next account must not resume this one's assistant chat", after.assistSessionId)
        assertNull(after.assistSessionAt)
    }

    private companion object {
        const val TIMEOUT_MS = 5_000L
        const val STATUS_RUNNING = """{"version":"1.0","gateway_running":true,"gateway_state":"running"}"""
        const val READY =
            """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","session_id":"","payload":{"replay_epoch":1}}}"""

        fun method(text: String): String? =
            runCatching { HermesJson.parseToJsonElement(text).jsonObject["method"]?.jsonPrimitive?.content }.getOrNull()
    }
}
