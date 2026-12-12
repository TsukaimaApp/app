package app.tsukaima.data.api

import app.tsukaima.data.gateway.GatewayClient
import app.tsukaima.data.prefs.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * Where the app's requests go when the server address has a path (D20: Hermes behind a reverse proxy at a sub-path,
 * `https://host/hermes`): every REST route of [HermesApi], the sign-in, the sign-out, the socket ticket, media and
 * downloads, and the socket itself sit under that path, never at the host's root. The root's own URLs are pinned,
 * unchanged, in [HermesApiRootUrlBaselineTest].
 *
 * Local MockWebServer only. Every request is answered `200 {}`: a route that cannot decode that still made its
 * request, which is all this file looks at.
 */
class HermesApiPathUrlTest {
    private lateinit var server: MockWebServer
    private val seen = CopyOnWriteArrayList<RecordedRequest>()

    @Before
    fun setUp() {
        server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    seen += request
                    return MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body("{}").build()
                }
            }
            start()
        }
    }

    @After
    fun tearDown() {
        server.close()
    }

    /** The address as the app stores it: the sub-path, no trailing slash. */
    private fun base() = server.url("/hermes").toString()

    private fun api(base: String = base(), client: OkHttpClient = OkHttpClient(), plain: OkHttpClient = client) =
        HermesApi(client = client, baseUrl = { base }, settings = { Settings(profile = "work") }, plainClient = plain)

    /** Every public route of [HermesApi], each named for the failure message. */
    private val routes: List<Pair<String, suspend HermesApi.() -> Unit>> = listOf(
        "health" to { health() },
        "status" to { status() },
        "systemStats" to { systemStats() },
        "authProviders" to { authProviders() },
        "me" to { me() },
        "wsTicket" to { wsTicket() },
        "login" to { login("u", "p") },
        "logout" to { logout(base(), "tok") },
        "sessions" to { sessions(limit = 5) },
        "drawerPage" to { drawerPage(5) },
        "renameSession" to { renameSession("s 1", "t") },
        "archiveSession" to { archiveSession("s1", true) },
        "pinSession" to { pinSession("s1", true) },
        "deleteSession" to { deleteSession("s1") },
        "searchSessions" to { searchSessions("q") },
        "sessionArchived" to { sessionArchived("s1") },
        "toolResults" to { toolResults("s1") },
        "modelOptions" to { modelOptions() },
        "workspaces" to { workspaces() },
        "cronJobs" to { cronJobs() },
        "createCronJob" to { createCronJob("n", "* * * * *", "p", "local") },
        "updateCronJob" to { updateCronJob("j1", JsonObject(emptyMap())) },
        "pauseCronJob" to { pauseCronJob("j1") },
        "resumeCronJob" to { resumeCronJob("j1") },
        "triggerCronJob" to { triggerCronJob("j1") },
        "deleteCronJob" to { deleteCronJob("j1") },
        "deliveryTargets" to { deliveryTargets() },
        "pairing" to { pairing() },
        "approvePairing" to { approvePairing("telegram", "r1") },
        "revokePairing" to { revokePairing("telegram", "u1") },
        "skills" to { skills() },
        "toggleSkill" to { toggleSkill("k", true) },
        "toolsets" to { toolsets() },
        "toggleToolset" to { toggleToolset("t", true) },
        "profiles" to { profiles() },
        "activeProfile" to { activeProfile() },
        "logs" to { logs("agent") },
        "usage" to { usage(7) },
        "gatewayStart" to { gatewayStart() },
        "gatewayStop" to { gatewayStop() },
        "gatewayRestart" to { gatewayRestart() },
        "download" to { download("/tmp/a.txt").close() },
        "fetchMediaDataUrl" to { fetchMediaDataUrl("~/a.png") },
        "transcribe" to { transcribe(byteArrayOf(1, 2)) },
        "speak" to { speak("hi") },
        "voiceConfig" to { voiceConfig() },
        "voiceLiveStatus" to { voiceLiveStatus() },
        "voiceLiveSession" to { voiceLiveSession("v=0", JsonArray(emptyList())) },
        "deviceSetup" to { deviceSetup() },
        "registerDevice" to { registerDevice("d1", JsonObject(emptyMap())) },
        "claimDeviceRequests" to { claimDeviceRequests("d1", "t") },
        "completeDeviceRequest" to { completeDeviceRequest("d1", "t", "r1", "l", JsonObject(emptyMap())) },
    )

    @Test
    fun everyRouteOfAnAddressWithAPathGoesUnderThatPath() = runBlocking {
        for (base in listOf(base(), base() + "/")) {
            val api = api(base)
            for ((name, route) in routes) {
                seen.clear()
                runCatching { withTimeout(5_000) { api.route() } }
                assertTrue("$name ($base) made a request", seen.isNotEmpty())
                for (request in seen) {
                    val path = request.url.encodedPath
                    assertTrue(
                        "$name ($base) went to $path",
                        path.startsWith("/hermes/api/") || path.startsWith("/hermes/auth/"),
                    )
                }
            }
        }
    }

    @Test
    fun theSignInSignOutTicketAndManagedRoutesKeepTheirShapeUnderThePath() = runBlocking {
        val api = api()
        runCatching { api.login("u", "p") }
        api.logout(base(), "tok")
        runCatching { api.wsTicket() }
        api.pauseCronJob("a/b")
        runCatching { api.fetchMediaDataUrl("~/x y#1.png") }
        assertEquals(
            listOf(
                "POST /hermes/auth/password-login",
                "POST /hermes/auth/logout",
                "POST /hermes/api/auth/ws-ticket",
                "POST /hermes/api/cron/jobs/a%2Fb/pause?profile=work",
                "GET /hermes/api/media?path=%7E%2Fx%20y%231.png",
            ),
            seen.map { "${it.method} ${it.target}" },
        )
    }

    @Test
    fun anImageUnderThePathGetsTheBearerAndOneAtASiblingPathOnTheSameHostDoesNot() = runBlocking {
        val authed = OkHttpClient.Builder()
            .addInterceptor { chain -> chain.proceed(chain.request().newBuilder().header("Authorization", "Bearer tok").build()) }
            .build()
        val api = api(client = authed, plain = OkHttpClient())
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seen += request
                return MockResponse.Builder().code(200).addHeader("Content-Type", "image/png").body("png").build()
            }
        }
        assertArrayEquals("png".toByteArray(), api.fetchImage(server.url("/hermes/files/pic.png").toString()))
        api.fetchImage(server.url("/other/pic.png").toString())
        assertEquals("Bearer tok", seen[0].headers["Authorization"])
        assertEquals("/other/pic.png", seen[1].url.encodedPath)
        assertNull(seen[1].headers["Authorization"])
    }

    /** Answers the client's close so [MockWebServer.close] is not left waiting on an open socket. */
    private val echoClose = object : WebSocketListener() {
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }
    }

    @Test
    fun theSocketOfAnAddressWithAPathIsApiWsUnderThePathWithOrWithoutATrailingSlash() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val upgrades = CopyOnWriteArrayList<RecordedRequest>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                upgrades += request
                return MockResponse.Builder().webSocketUpgrade(echoClose).build()
            }
        }
        try {
            for (base in listOf(base(), base() + "/")) {
                upgrades.clear()
                val gateway = GatewayClient(
                    client = OkHttpClient(),
                    baseUrl = { base },
                    ticket = { "a b+c/" },
                    scope = scope,
                    cleartextAllowed = { true },
                )
                gateway.connect()
                try {
                    withTimeout(5_000) { while (upgrades.isEmpty()) kotlinx.coroutines.delay(10) }
                    assertEquals(base, "/hermes/api/ws?ticket=a+b%2Bc%2F", upgrades.first().target)
                } finally {
                    gateway.disconnect()
                }
            }
        } finally {
            scope.cancel()
        }
    }
}
