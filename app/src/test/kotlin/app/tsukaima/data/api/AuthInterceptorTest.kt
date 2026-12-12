package app.tsukaima.data.api

import app.tsukaima.data.prefs.CredentialStore
import app.tsukaima.data.prefs.InMemoryCredentialStore
import app.tsukaima.data.prefs.Settings
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class AuthInterceptorTest {
    private lateinit var server: MockWebServer
    private val creds = InMemoryCredentialStore()
    private val loginCalls = AtomicInteger()
    private var expectedPassword = "pw"
    private var loginResult: () -> String = { "new-token" }
    private var configuredUrl: (() -> String)? = null
    /** The address a re-login must be made against; the server's root unless a test stores one with a path. */
    private var loginUrl: (() -> String)? = null
    private var cleartextAllowed = true

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun baseUrl() = server.url("/").toString().trimEnd('/')

    private fun client(): OkHttpClient {
        val settings = { Settings(serverUrl = (configuredUrl ?: ::baseUrl)(), username = "u") }
        val interceptor = AuthInterceptor(creds, settings, { cleartextAllowed }) { url, user, password ->
            loginCalls.incrementAndGet()
            assertEquals((loginUrl ?: ::baseUrl)(), url)
            assertEquals("u", user)
            assertEquals(expectedPassword, password)
            loginResult()
        }
        return OkHttpClient.Builder().addInterceptor(interceptor).build()
    }

    private fun get(client: OkHttpClient, path: String = "/api/sessions", tagged: Boolean = false): Int {
        val builder = Request.Builder().url(baseUrl() + path)
        if (tagged) builder.tag(NoAuth::class.java, NoAuth())
        return client.newCall(builder.build()).execute().use { it.code }
    }

    private fun ok(code: Int = 200) = MockResponse.Builder().code(code).body("{}").build()

    @Test
    fun aCookieCredentialGoesOutAsCookiesNotAsABearer() {
        creds.save("pw", "cookie:hermes_session_at_71fa=at; hermes_webapp_signin_71fa=s", baseUrl())
        server.enqueue(ok())
        assertEquals(200, get(client()))
        val sent = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("hermes_session_at_71fa=at; hermes_webapp_signin_71fa=s", sent.headers["Cookie"])
        assertEquals(null, sent.headers["Authorization"])
    }

    @Test
    fun cookiesTheGatewayRotatesReplaceTheStoredOnesForTheNextRequest() {
        creds.save("pw", "cookie:hermes_session_at_71fa=at; hermes_session_rt_71fa=rt; hermes_webapp_signin_71fa=s", baseUrl())
        server.enqueue(
            MockResponse.Builder().code(200).body("{}")
                .addHeader("Set-Cookie", "hermes_session_at_71fa=at2; HttpOnly; Path=/; Max-Age=43200")
                .addHeader("Set-Cookie", "hermes_session_rt_71fa=rt2; HttpOnly; Path=/")
                .addHeader("Set-Cookie", "unrelated=x; Path=/")
                .build(),
        )
        server.enqueue(ok())
        val client = client()
        assertEquals(200, get(client))
        assertEquals(200, get(client))
        server.takeRequest(1, TimeUnit.SECONDS)!!
        val next = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("hermes_session_at_71fa=at2; hermes_session_rt_71fa=rt2; hermes_webapp_signin_71fa=s", next.headers["Cookie"])
        assertEquals("cookie:hermes_session_at_71fa=at2; hermes_session_rt_71fa=rt2; hermes_webapp_signin_71fa=s", creds.accessToken())
        assertEquals("pw", creds.password())
        assertEquals(baseUrl(), creds.origin())
        assertEquals(0, loginCalls.get())
    }

    @Test
    fun aDeletedOrForeignCookieLeavesTheStoredCookieCredentialAlone() {
        val stored = "cookie:hermes_session_at_71fa=at; hermes_webapp_signin_71fa=s"
        creds.save("pw", stored, baseUrl())
        server.enqueue(
            MockResponse.Builder().code(200).body("{}")
                .addHeader("Set-Cookie", "hermes_session_at_71fa=\"\"; Max-Age=0; Path=/")
                .addHeader("Set-Cookie", "hermes_webapp_signin_71fa=gone; Max-Age=0; Path=/")
                .addHeader("Set-Cookie", "hermes_session_at_99ff=other; Path=/")
                .build(),
        )
        assertEquals(200, get(client()))
        assertEquals(stored, creds.accessToken())
    }

    @Test
    fun aBearerCredentialIgnoresSetCookie() {
        creds.save("pw", "tok", baseUrl())
        server.enqueue(MockResponse.Builder().code(200).body("{}").addHeader("Set-Cookie", "hermes_session_at=at2; Path=/").build())
        assertEquals(200, get(client()))
        assertEquals("tok", creds.accessToken())
    }

    @Test
    fun addsBearerHeader() {
        creds.save("pw", "tok", baseUrl())
        server.enqueue(ok())
        assertEquals(200, get(client()))
        assertEquals("Bearer tok", server.takeRequest(1, TimeUnit.SECONDS)!!.headers["Authorization"])
    }

    @Test
    fun bearerComesFromOneConsistentReadOfOriginAndToken() {
        // A sign-in to another server lands between two separate reads: origin() still says this server, but
        // accessToken() already holds the other server's token. The interceptor must not pair them.
        creds.save("pw", "tok", baseUrl())
        val racing = object : CredentialStore by creds {
            override fun accessToken(): String = "other-server-token"
        }
        val interceptor = AuthInterceptor(racing, { Settings(serverUrl = baseUrl(), username = "u") }) { _, _, _ -> "x" }
        server.enqueue(ok())
        OkHttpClient.Builder().addInterceptor(interceptor).build()
            .newCall(Request.Builder().url(baseUrl() + "/api/sessions").build()).execute().close()
        assertEquals("Bearer tok", server.takeRequest(1, TimeUnit.SECONDS)!!.headers["Authorization"])
    }

    @Test
    fun noHeaderWhenNoToken() {
        server.enqueue(ok())
        get(client())
        assertNull(server.takeRequest(1, TimeUnit.SECONDS)!!.headers["Authorization"])
    }

    @Test
    fun reloginStoresNewTokenAndRetries() {
        creds.save("pw", "old", baseUrl())
        server.enqueue(ok(401))
        server.enqueue(ok())
        assertEquals(200, get(client()))
        assertEquals(1, loginCalls.get())
        assertEquals(2, server.requestCount)
        assertEquals("Bearer old", server.takeRequest(1, TimeUnit.SECONDS)!!.headers["Authorization"])
        assertEquals("Bearer new-token", server.takeRequest(1, TimeUnit.SECONDS)!!.headers["Authorization"])
        assertEquals("new-token", creds.accessToken())
        assertEquals("pw", creds.password())
    }

    @Test
    fun reloginsOnceOn401() {
        // The login lambda performs a real HTTP request (NoAuth-tagged): 401, login, retry = 3 requests.
        creds.save("pw", "old", baseUrl())
        val settings = { Settings(serverUrl = baseUrl(), username = "u") }
        lateinit var client: OkHttpClient
        val interceptor = AuthInterceptor(creds, settings) { url, user, password ->
            val req = Request.Builder().url("$url/auth/password-login").post("$user:$password".toRequestBody()).tag(NoAuth::class.java, NoAuth()).build()
            client.newCall(req).execute().use { r ->
                if (r.code == 401) throw AuthException()
                "relogged"
            }
        }
        client = OkHttpClient.Builder().addInterceptor(interceptor).build()
        server.enqueue(ok(401))
        server.enqueue(ok()) // login
        server.enqueue(ok())
        assertEquals(200, get(client))
        assertEquals(3, server.requestCount)
        assertEquals("Bearer old", server.takeRequest(1, TimeUnit.SECONDS)!!.headers["Authorization"])
        val login = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/auth/password-login", login.url.encodedPath)
        assertNull(login.headers["Authorization"])
        assertEquals("Bearer relogged", server.takeRequest(1, TimeUnit.SECONDS)!!.headers["Authorization"])
    }

    @Test
    fun signOutDuringReloginIsNotWrittenBack() {
        // The user signs out while a re-login is in flight: the fresh token must not resurrect the old credentials.
        creds.save("pw", "old", baseUrl())
        loginResult = { creds.clear(); "new-token" }
        server.enqueue(ok(401))
        assertThrows(AuthException::class.java) { get(client()) }
        assertEquals(1, loginCalls.get())
        assertNull(creds.password())
        assertNull(creds.accessToken())
    }

    @Test
    fun secondFailureThrowsAuthException() {
        creds.save("pw", "old", baseUrl())
        loginResult = { throw AuthException() }
        server.enqueue(ok(401))
        assertThrows(AuthException::class.java) { get(client()) }
        assertEquals(1, loginCalls.get())
    }

    @Test
    fun retryStill401ThrowsAuthException() {
        creds.save("pw", "old", baseUrl())
        server.enqueue(ok(401))
        server.enqueue(ok(401))
        assertThrows(AuthException::class.java) { get(client()) }
        assertEquals(1, loginCalls.get())
        assertEquals(2, server.requestCount)
    }

    @Test
    fun noPasswordThrowsAuthExceptionWithoutLogin() {
        creds.save(null, "old", baseUrl())
        server.enqueue(ok(401))
        assertThrows(AuthException::class.java) { get(client()) }
        assertEquals(0, loginCalls.get())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun noAuthTaggedRequestsSkipBearerAndRetry() {
        creds.save("pw", "tok", baseUrl())
        server.enqueue(ok(401))
        assertEquals(401, get(client(), "/api/status", tagged = true))
        assertEquals(0, loginCalls.get())
        assertEquals(1, server.requestCount)
        assertNull(server.takeRequest(1, TimeUnit.SECONDS)!!.headers["Authorization"])
    }

    @Test
    fun concurrentRequestsShareOneRelogin() {
        creds.save("pw", "old", baseUrl())
        val bothArrived = CountDownLatch(2)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.headers["Authorization"]) {
                    "Bearer old" -> {
                        // Hold both initial requests until both are in flight, then reject them.
                        bothArrived.countDown()
                        bothArrived.await(5, TimeUnit.SECONDS)
                        ok(401)
                    }
                    "Bearer new-token" -> ok()
                    else -> ok(500)
                }
            }
        }
        val client = client()
        val pool = Executors.newFixedThreadPool(2)
        try {
            val a = pool.submit<Int> { get(client, "/api/sessions") }
            val b = pool.submit<Int> { get(client, "/api/cron/jobs") }
            assertEquals(200, a.get(10, TimeUnit.SECONDS))
            assertEquals(200, b.get(10, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }
        assertEquals(1, loginCalls.get())
        assertEquals(4, server.requestCount)
    }

    @Test
    fun failedReloginIsNotRetriedByWaiters() {
        creds.save("pw", "old", baseUrl())
        loginResult = { throw AuthException() }
        val arrived = CountDownLatch(3)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                arrived.countDown()
                arrived.await(5, TimeUnit.SECONDS)
                return ok(401)
            }
        }
        val client = client()
        val pool = Executors.newFixedThreadPool(3)
        try {
            val calls = (1..3).map { pool.submit<Int> { get(client, "/api/p$it") } }
            calls.forEach { f ->
                val e = assertThrows(java.util.concurrent.ExecutionException::class.java) { f.get(10, TimeUnit.SECONDS) }
                assertEquals(AuthException::class.java, e.cause!!.javaClass)
            }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(1, loginCalls.get())
        // A later request also fails fast, without another login.
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = ok(401)
        }
        assertThrows(AuthException::class.java) { get(client) }
        assertEquals(1, loginCalls.get())
    }

    @Test
    fun newPasswordClearsFailureLatch() {
        creds.save("pw", "old", baseUrl())
        loginResult = { throw AuthException() }
        server.enqueue(ok(401))
        val client = client()
        assertThrows(AuthException::class.java) { get(client) }
        assertEquals(1, loginCalls.get())

        loginResult = { "fresh" }
        creds.save("pw", "old", baseUrl()) // identical credentials: still latched
        server.enqueue(ok(401))
        assertThrows(AuthException::class.java) { get(client) }
        assertEquals(1, loginCalls.get())

        expectedPassword = "pw2"
        creds.save("pw2", "old", baseUrl())
        server.enqueue(ok(401))
        server.enqueue(ok())
        assertEquals(200, get(client))
        assertEquals(2, loginCalls.get())
        assertEquals("fresh", creds.accessToken())
    }
    @Test
    fun bearerNotSentToDifferentOrigin() {
        creds.save("pw", "tok", "http://hermes.example:9119")
        server.enqueue(ok())
        assertEquals(200, get(client()))
        assertNull(server.takeRequest(1, TimeUnit.SECONDS)!!.headers["Authorization"])
    }

    @Test
    fun noReloginAgainstDifferentOrigin() {
        creds.save("pw", "tok", "http://hermes.example:9119")
        server.enqueue(ok(401))
        assertEquals(401, get(client()))
        assertEquals(0, loginCalls.get())
        assertEquals("tok", creds.accessToken())
    }

    @Test
    fun noReloginWhileConfiguredServerIsAnotherOrigin() {
        creds.save("pw", "old", baseUrl())
        configuredUrl = { "http://hermes.example:9119" } // settings already point elsewhere (mid-switch)
        server.enqueue(ok(401))
        assertEquals(401, get(client()))
        assertEquals(0, loginCalls.get())
    }

    @Test
    fun noBearerWhenNoOriginStored() {
        creds.save("pw", "tok", null)
        server.enqueue(ok())
        get(client())
        assertNull(server.takeRequest(1, TimeUnit.SECONDS)!!.headers["Authorization"])
    }

    @Test
    fun cleartextReplayDeniedForUntrustedHost() {
        creds.save("pw", "old", baseUrl())
        cleartextAllowed = false
        server.enqueue(ok(401))
        val e = assertThrows(AuthException::class.java) { get(client()) }
        assertEquals("Sign in again — automatic login is disabled over unencrypted http", e.message)
        assertEquals(0, loginCalls.get())
    }

    /** Stores the credential for, and points the settings at, the server address [path] under the mock's root. */
    private fun signedInAt(path: String): String {
        val address = baseUrl() + path
        creds.save("pw", "tok", address)
        configuredUrl = { address }
        loginUrl = { address }
        return address
    }

    @Test
    fun theBearerGoesToRequestsUnderAStoredAddressWithAPath() {
        signedInAt("/hermes")
        server.enqueue(ok())
        assertEquals(200, get(client(), "/hermes/api/sessions"))
        assertEquals("Bearer tok", server.takeRequest(1, TimeUnit.SECONDS)!!.headers["Authorization"])
    }

    @Test
    fun aReloginForAnAddressWithAPathLogsInThereAndRetriesUnderIt() {
        signedInAt("/hermes")
        loginResult = { "fresh" }
        server.enqueue(ok(401))
        server.enqueue(ok())
        assertEquals(200, get(client(), "/hermes/api/sessions"))
        assertEquals(1, loginCalls.get())
        assertEquals("fresh", creds.accessToken())
        assertEquals(baseUrl() + "/hermes", creds.origin())
        server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("Bearer fresh", server.takeRequest(1, TimeUnit.SECONDS)!!.headers["Authorization"])
    }

    @Test
    fun aSiblingPathOnTheSameHostGetsNoBearerAndItsUnauthorizedIsReturnedAsIs() {
        signedInAt("/hermes")
        val client = client()
        for (path in listOf("/other/api/sessions", "/hermes-evil/api/sessions", "/hermesx/api", "/Hermes/api/sessions", "/api/sessions")) {
            server.enqueue(ok(401))
            assertEquals(path, 401, get(client, path))
            val sent = server.takeRequest(1, TimeUnit.SECONDS)!!
            assertNull(path, sent.headers["Authorization"])
            assertNull(path, sent.headers["Cookie"])
        }
        assertEquals(0, loginCalls.get())
        assertEquals("tok", creds.accessToken())
    }

    @Test
    fun aCookieCredentialStaysUnderItsPathToo() {
        signedInAt("/hermes")
        creds.save("pw", "cookie:hermes_session_at=at", baseUrl() + "/hermes")
        server.enqueue(ok())
        server.enqueue(ok())
        val client = client()
        get(client, "/hermes/api/sessions")
        get(client, "/other/api/sessions")
        assertEquals("hermes_session_at=at", server.takeRequest(1, TimeUnit.SECONDS)!!.headers["Cookie"])
        assertNull(server.takeRequest(1, TimeUnit.SECONDS)!!.headers["Cookie"])
    }

    @Test
    fun noReloginWhileTheConfiguredServerIsAnotherPathOnTheSameOrigin() {
        signedInAt("/a")
        for (other in listOf("/b", "", "/a/b")) {
            configuredUrl = { baseUrl() + other }
            server.enqueue(ok(401))
            assertEquals(other, 401, get(client(), "/a/api/sessions"))
        }
        assertEquals(0, loginCalls.get())
        assertEquals("tok", creds.accessToken())
    }

    @Test
    fun aRootAddressStillSendsTheBearerToEveryPathOfItsOrigin() {
        creds.save("pw", "tok", baseUrl())
        server.enqueue(ok())
        assertEquals(200, get(client(), "/elsewhere/deep/x"))
        assertEquals("Bearer tok", server.takeRequest(1, TimeUnit.SECONDS)!!.headers["Authorization"])
    }
}
