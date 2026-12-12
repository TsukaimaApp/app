package app.tsukaima.data.api

import app.tsukaima.data.gateway.GatewayClient
import app.tsukaima.data.prefs.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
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
import java.util.concurrent.TimeUnit

/**
 * Where the app's requests go when the server address is a host's root (`http://host:port`, as
 * [app.tsukaima.data.prefs.ServerUrl.normalize] stores it), which support for addresses with a path (D20: a
 * reverse-proxy sub-path such as `https://host/hermes`) must leave exactly as it is:
 *
 * - every REST route of [HermesApi] sits right under the root (`/api/…`, the sign-in at `/auth/password-login`),
 *   with its own segments percent-encoded and `?profile=` on managed routes only;
 * - `/api/media` and `/api/files/download` name the server-side file in `?path=`;
 * - the socket is `ws(s)://host:port/api/ws?ticket=<url-encoded ticket>`;
 * - an image anywhere on the root's scheme, host and port is the server's own (it gets the bearer), one on another
 *   port is a third party's (it does not);
 * - a trailing slash on the stored root changes none of these.
 *
 * Local MockWebServer only. The routes' own shapes (bodies, DTOs, error mapping) are pinned elsewhere
 * ([HermesApiRoutesTest], [HermesApiTest], [ImageOriginTest]); this file is about the URL each one is built on.
 */
class HermesApiRootUrlBaselineTest {
    private lateinit var server: MockWebServer
    private var settings = Settings()

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        server.close()
    }

    /** The root as the app stores it: no trailing slash. */
    private fun root() = server.url("/").toString().trimEnd('/')

    private fun api(base: String = root(), client: OkHttpClient = OkHttpClient(), plain: OkHttpClient = client) =
        HermesApi(client = client, baseUrl = { base }, settings = { settings }, plainClient = plain)

    private fun json(body: String = "{}") = server.enqueue(
        MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(body).build(),
    )

    private fun next() = server.takeRequest(1, TimeUnit.SECONDS)!!

    private fun nextLine() = next().let { "${it.method} ${it.target}" }

    @Test
    fun everyRestRouteOfARootAddressSitsRightUnderTheRoot() = runBlocking {
        val api = api()
        json("""{"ok":true}""")
        api.health()
        assertEquals("GET /api/health", nextLine())
        json("""{"ticket":"tk"}""")
        assertEquals("tk", api.wsTicket())
        assertEquals("POST /api/auth/ws-ticket", nextLine())
        json()
        api.me()
        assertEquals("GET /api/auth/me", nextLine())
        json()
        api.deviceSetup()
        assertEquals("GET /api/plugins/hermes-mobile-app-connector/setup", nextLine())
        json()
        api.registerDevice("dev 1", JsonObject(emptyMap()))
        assertEquals("PUT /api/plugins/hermes-mobile-app-connector/devices/dev%201", nextLine())
    }

    @Test
    fun theSignInPostsToTheRootsAuthRoute() = runBlocking {
        server.enqueue(
            MockResponse.Builder().code(200)
                .addHeader("Set-Cookie", "hermes_session_at=tok; Path=/; HttpOnly")
                .body("""{"ok":true}""")
                .build(),
        )
        assertEquals("tok", api().login("u", "p"))
        assertEquals("POST /auth/password-login", nextLine())
    }

    @Test
    fun aManagedRouteOnARootAddressEncodesItsSegmentsAndNamesAProfileInTheQueryOnly() = runBlocking {
        settings = settings.copy(profile = "work")
        json()
        api().pauseCronJob("a/b")
        assertEquals("POST /api/cron/jobs/a%2Fb/pause?profile=work", nextLine())
        json()
        api().registerDevice("d", JsonObject(emptyMap()))
        assertEquals("PUT /api/plugins/hermes-mobile-app-connector/devices/d?profile=work", nextLine())
    }

    @Test
    fun mediaAndDownloadsNameTheServersFileInThePathQueryOfTheRootsRoutes() = runBlocking {
        json("""{"data_url":"data:image/png;base64,AAAA"}""")
        assertEquals("data:image/png;base64,AAAA", api().fetchMediaDataUrl("~/x y#1.png"))
        next().let {
            assertEquals("GET", it.method)
            assertEquals("/api/media", it.url.encodedPath)
            assertEquals("~/x y#1.png", it.url.queryParameter("path"))
        }
        server.enqueue(MockResponse.Builder().code(200).addHeader("Content-Type", "text/plain").body("hi").build())
        api().download("/tmp/notes.txt").close()
        next().let {
            assertEquals("GET", it.method)
            assertEquals("/api/files/download", it.url.encodedPath)
            assertEquals("/tmp/notes.txt", it.url.queryParameter("path"))
        }
    }

    @Test
    fun aTrailingSlashOnTheStoredRootChangesNoRoute() = runBlocking {
        val api = api(base = root() + "/")
        json("""{"ok":true}""")
        api.health()
        assertEquals("GET /api/health", nextLine())
        json("""{"ticket":"tk"}""")
        api.wsTicket()
        assertEquals("POST /api/auth/ws-ticket", nextLine())
        json("""{"data_url":"data:image/png;base64,AAAA"}""")
        api.fetchMediaDataUrl("/a.png")
        assertEquals("/api/media", next().url.encodedPath)
    }

    @Test
    fun anImageAnywhereOnTheRootsOriginGetsTheBearerAndOneOnAnotherPortDoesNot() = runBlocking {
        val foreign = MockWebServer().apply { start() }
        try {
            val authed = OkHttpClient.Builder()
                .addInterceptor { chain -> chain.proceed(chain.request().newBuilder().header("Authorization", "Bearer tok").build()) }
                .build()
            val api = api(client = authed, plain = OkHttpClient())
            server.enqueue(MockResponse.Builder().code(200).addHeader("Content-Type", "image/png").body("png").build())
            assertArrayEquals("png".toByteArray(), api.fetchImage(server.url("/elsewhere/pic.png").toString()))
            next().let {
                assertEquals("/elsewhere/pic.png", it.url.encodedPath)
                assertEquals("Bearer tok", it.headers["Authorization"])
            }
            foreign.enqueue(MockResponse.Builder().code(200).addHeader("Content-Type", "image/png").body("png").build())
            api.fetchImage(foreign.url("/pic.png").toString())
            assertNull(foreign.takeRequest(1, TimeUnit.SECONDS)!!.headers["Authorization"])
        } finally {
            foreign.close()
        }
    }

    @Test
    fun theSameOriginRuleOfARootIgnoresPathAndTrailingSlash() {
        val base = "https://hermes.example.com"
        assertTrue(ImageOrigin.sameOrigin("https://hermes.example.com/", base))
        assertTrue(ImageOrigin.sameOrigin("https://hermes.example.com/api/files/a.png", base))
        assertTrue(ImageOrigin.sameOrigin("https://hermes.example.com/other/deep/a.png?x=1", base))
        assertTrue(ImageOrigin.sameOrigin("https://hermes.example.com/a.png", "$base/"))
        assertTrue(ImageOrigin.sameOrigin("http://10.0.0.2:9119/hermes/a.png", "http://10.0.0.2:9119"))
    }

    /** Answers the client's close so [MockWebServer.close] is not left waiting on an open socket. */
    private val echoClose = object : WebSocketListener() {
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }
    }

    @Test
    fun theSocketOfARootAddressIsApiWsWithTheTicketUrlEncodedWithOrWithoutATrailingSlash() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            for (base in listOf(root(), root() + "/")) {
                server.enqueue(MockResponse.Builder().webSocketUpgrade(echoClose).build())
                val gateway = GatewayClient(
                    client = OkHttpClient(),
                    baseUrl = { base },
                    ticket = { "a b+c/" },
                    scope = scope,
                    cleartextAllowed = { true },
                )
                gateway.connect()
                try {
                    val upgrade = server.takeRequest(5, TimeUnit.SECONDS)!!
                    assertEquals(base, "/api/ws?ticket=a+b%2Bc%2F", upgrade.target)
                } finally {
                    gateway.disconnect()
                }
            }
        } finally {
            scope.cancel()
        }
    }
}
