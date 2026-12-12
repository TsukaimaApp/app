package app.tsukaima.data.api

import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import app.tsukaima.data.prefs.Settings
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class HermesApiTest {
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

    private fun api() = HermesApi(
        client = OkHttpClient(),
        baseUrl = { server.url("/").toString().trimEnd('/') },
        settings = { settings },
    )

    private fun json(body: String, code: Int = 200) = server.enqueue(
        MockResponse.Builder()
            .code(code)
            .addHeader("Content-Type", "application/json")
            .body(body)
            .build(),
    )

    @Test
    fun deviceRoutesGoToTheMobilePluginWithThePhonesToken() = runBlocking {
        val base = "/api/plugins/hermes-mobile-app-connector"
        server.enqueue(MockResponse.Builder().code(200).body("""{"status":"registered"}""").build())
        server.enqueue(MockResponse.Builder().code(200).body("""{"requests":[{"id":"r1","operation":"health.summary","arguments":{},"lease":"l","expires_at":1.5}]}""").build())
        server.enqueue(MockResponse.Builder().code(200).body("""{"id":"r1","status":"succeeded"}""").build())
        val api = api()
        api.registerDevice("tsukaima-ab12", kotlinx.serialization.json.buildJsonObject { put("name", kotlinx.serialization.json.JsonPrimitive("Phone")) })
        val put = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("PUT $base/devices/tsukaima-ab12", "${put.method} ${put.url.encodedPath}")
        assertEquals("""{"name":"Phone"}""", put.body!!.utf8())
        assertEquals(null, put.headers["X-Hermes-Mobile-Device-Token"])

        val claimed = api.claimDeviceRequests("tsukaima-ab12", "tok-123")
        assertEquals("r1", claimed.single()["id"]!!.jsonPrimitive.content)
        val pending = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("POST $base/devices/tsukaima-ab12/pending", "${pending.method} ${pending.url.encodedPath}")
        assertEquals("tok-123", pending.headers["X-Hermes-Mobile-Device-Token"])

        api.completeDeviceRequest("tsukaima-ab12", "tok-123", "r1", "lease-1", kotlinx.serialization.json.buildJsonObject { put("status", kotlinx.serialization.json.JsonPrimitive("succeeded")) })
        val done = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("POST $base/devices/tsukaima-ab12/results/r1", "${done.method} ${done.url.encodedPath}")
        assertEquals("""{"lease":"lease-1","result":{"status":"succeeded"}}""", done.body!!.utf8())
        assertEquals("tok-123", done.headers["X-Hermes-Mobile-Device-Token"])
    }

    @Test
    fun loginReturnsCookieToken() = runBlocking {
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Set-Cookie", "hermes_session_at=abc; Path=/; HttpOnly")
                .addHeader("Set-Cookie", "hermes_session_rt=zzz; Path=/; HttpOnly")
                .body("""{"ok":true,"next":"/"}""")
                .build(),
        )
        assertEquals("abc", api().login("u", "p"))
        val recorded = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("POST", recorded.method)
        assertEquals("/auth/password-login", recorded.url.encodedPath)
        assertEquals("""{"provider":"basic","username":"u","password":"p"}""", recorded.body!!.utf8())
    }

    @Test
    fun loginAtAGatewaysWebappAddressKeepsItsCookies() = runBlocking {
        // Hermes 1.0, backend moved onto the gateway (recorded 2026-12-09): gateway-scoped names, no bearer from them.
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Set-Cookie", "hermes_session_at_71fa348d27053f79=at.v; Path=/; HttpOnly")
                .addHeader("Set-Cookie", "hermes_session_rt_71fa348d27053f79=rt.v; Path=/; HttpOnly")
                .addHeader("Set-Cookie", "hermes_session_provider_71fa348d27053f79=basic; Path=/")
                .addHeader("Set-Cookie", "hermes_webapp_signin_71fa348d27053f79=abc123; Path=/; HttpOnly")
                .addHeader("Set-Cookie", "unrelated=1; Path=/")
                .body("""{"ok":true,"next":"/"}""")
                .build(),
        )
        assertEquals(
            "cookie:hermes_session_at_71fa348d27053f79=at.v; hermes_session_rt_71fa348d27053f79=rt.v; " +
                "hermes_session_provider_71fa348d27053f79=basic; hermes_webapp_signin_71fa348d27053f79=abc123",
            api().login("u", "p"),
        )
    }

    @Test
    fun logoutPostsTheBearerAsTheSessionCookieAndIgnoresTheRedirect() = runBlocking {
        // Hermes answers POST /auth/logout with a 302 to its login page: not followed, no Authorization, no re-login.
        server.enqueue(MockResponse.Builder().code(302).addHeader("Location", "/login").build())
        val origin = server.url("/").toString().trimEnd('/')
        api().logout(origin, "tok")
        val recorded = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("POST /auth/logout", "${recorded.method} ${recorded.url.encodedPath}")
        assertEquals("hermes_session_at=tok", recorded.headers["Cookie"])
        assertNull(recorded.headers["Authorization"])
        assertEquals("the redirect is not followed", 1, server.requestCount)
    }

    @Test
    fun logoutNamesTheBearerCookieWithTheHostPrefixOverHttpsAndSendsWebappCookiesAsStored() {
        // Over https Hermes reads the session cookie only under its `__Host-` name.
        assertEquals("__Host-hermes_session_at=tok", HermesApi.logoutCookie("https://hermes.example".toHttpUrl(), "tok"))
        assertEquals("hermes_session_at=tok", HermesApi.logoutCookie("http://10.0.0.2:9119".toHttpUrl(), "tok"))
        assertEquals("a=1; b=2", HermesApi.logoutCookie("https://hermes.example".toHttpUrl(), "cookie:a=1; b=2"))
    }

    @Test
    fun logoutGivesUpQuietlyAfterItsTimeout() = runBlocking {
        server.enqueue(MockResponse.Builder().code(302).headersDelay(10, TimeUnit.SECONDS).build())
        val origin = server.url("/").toString().trimEnd('/')
        val started = System.nanoTime()
        api().logout(origin, "tok")
        val waitedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("waited $waitedMs ms", waitedMs in HermesApi.LOGOUT_TIMEOUT_MS..HermesApi.LOGOUT_TIMEOUT_MS + 2_000)
    }

    @Test
    fun loginAcceptsHostPrefixedCookieBehindHttps() = runBlocking {
        // Tailscale Serve / any TLS front: the dashboard names its cookies `__Host-…; Secure`.
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Set-Cookie", "__Host-hermes_session_rt=zzz; Path=/; Secure; HttpOnly")
                .addHeader("Set-Cookie", "__Host-hermes_session_at=abc; Path=/; Secure; HttpOnly")
                .addHeader("Set-Cookie", "__Host-hermes_session_provider=basic; Path=/; Secure")
                .body("""{"ok":true,"next":"/"}""")
                .build(),
        )
        assertEquals("abc", api().login("u", "p"))
    }

    @Test
    fun loginUnquotesAQuotedCookieValue() = runBlocking {
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Set-Cookie", "hermes_session_at=\"abc.def\"; Path=/; HttpOnly")
                .body("""{"ok":true,"next":"/"}""")
                .build(),
        )
        assertEquals("abc.def", api().login("u", "p"))
    }

    @Test
    fun loginRejectsAnEmptyQuotedCookieValue() {
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Set-Cookie", "hermes_session_at=\"\"; Path=/")
                .body("""{"ok":true,"next":"/"}""")
                .build(),
        )
        assertThrows(ApiException::class.java) { runBlocking { api().login("u", "p") } }
    }

    @Test
    fun loginRejectsLookalikeCookieNames() {
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Set-Cookie", "xhermes_session_at=abc; Path=/")
                .addHeader("Set-Cookie", "hermes_session_at_old=abc; Path=/")
                .body("""{"ok":true,"next":"/"}""")
                .build(),
        )
        assertThrows(ApiException::class.java) { runBlocking { api().login("u", "p") } }
    }

    @Test
    fun loginBadCredentialsThrowsAuthException() {
        server.enqueue(MockResponse.Builder().code(401).body("""{"detail":"bad"}""").build())
        assertThrows(AuthException::class.java) { runBlocking { api().login("u", "p") } }
    }

    @Test
    fun statusParsesGatewayState() = runBlocking {
        json(
            """{"version":"0.22.2","gateway_running":true,"gateway_state":"running",
            |"gateway_platforms":{"telegram":{"state":"connected"}},"active_sessions":0,"active_agents":0,
            |"profiles":["default"],"memory":{"pressure":"ok"},
            |"disk":{"total_mb":32768,"free_mb":23161,"used_percent":10.4},"overall":"ok","unknown_key":1}""".trimMargin(),
        )
        val status = api().status()
        assertEquals("running", status.gatewayState)
        assertEquals(10.4, status.disk!!.usedPercent!!, 0.0)
        assertEquals(true, status.gatewayRunning)
        assertEquals("/api/status", server.takeRequest(1, TimeUnit.SECONDS)!!.target)
    }

    @Test
    fun cronJobsParseSchedule() = runBlocking {
        json(
            """[{"id":"j1","name":"Morning","prompt":"hi","schedule":{"kind":"cron","expr":"0 9 * * *","display":"0 9 * * *"},
            |"schedule_display":"0 9 * * *","enabled":true,"state":"scheduled",
            |"next_run_at":"2026-10-20T09:00:00+02:00","last_run_at":null,"last_status":null,"deliver":"local"}]""".trimMargin(),
        )
        val job = api().cronJobs().single()
        assertEquals("0 9 * * *", job.schedule!!.expr)
        assertEquals("2026-10-20T09:00:00+02:00", job.nextRunAt)
        assertNull(job.lastRunAt)
    }

    @Test
    fun profileQueryAppendedWhenNotDefault() = runBlocking {
        settings = Settings(profile = "ops")
        json("[]")
        api().cronJobs()
        assertEquals("/api/cron/jobs?profile=ops", server.takeRequest(1, TimeUnit.SECONDS)!!.target)
    }

    /** Hermes 1.0 lists every profile's cron jobs when `?profile` is missing (its default is `all`). */
    @Test
    fun cronJobsNameTheDefaultProfileToo() = runBlocking {
        json("[]")
        api().cronJobs()
        assertEquals("/api/cron/jobs?profile=default", server.takeRequest(1, TimeUnit.SECONDS)!!.target)
    }

    @Test
    fun profileQueryAppendedWithAmpersandWhenQueryExists() = runBlocking {
        settings = Settings(profile = "ops")
        json("""{"sessions":[]}""")
        api().sessions(limit = 5)
        assertEquals("/api/sessions?limit=5&profile=ops", server.takeRequest(1, TimeUnit.SECONDS)!!.target)
    }

    @Test
    fun profileQueryOmittedForDefaultAndForAuthEndpoints() = runBlocking {
        json("""{"sessions":[]}""")
        api().sessions(limit = 5)
        assertEquals("/api/sessions?limit=5", server.takeRequest(1, TimeUnit.SECONDS)!!.target)

        settings = Settings(profile = "ops")
        json("""{"ok":true,"version":"1","auth_required":true}""")
        api().health()
        assertEquals("/api/health", server.takeRequest(1, TimeUnit.SECONDS)!!.target)
        json("""{"user_id":"u","provider":"basic","expires_at":5}""")
        assertEquals(5L, api().me().expiresAt)
        assertEquals("/api/auth/me", server.takeRequest(1, TimeUnit.SECONDS)!!.target)
    }

    @Test
    fun non2xxThrowsApiException() {
        server.enqueue(MockResponse.Builder().code(500).body("boom").build())
        val e = assertThrows(ApiException::class.java) { runBlocking { api().cronJobs() } }
        assertEquals(500, e.code)
        assertEquals(true, e.message!!.contains("boom"))
    }

    @Test
    fun sessionMutationsUseExpectedMethodsAndBodies() = runBlocking {
        // A server before 0.23: its session row has no runtime_revision, so the edits go out bare.
        val api = api()
        repeat(6) { json("""{"ok":true}""") }
        api.renameSession("s 1", "New")
        api.archiveSession("s 1", true)
        api.deleteSession("s 1")
        fun edit() = List(2) { server.takeRequest(1, TimeUnit.SECONDS)!! }.also { assertEquals("GET", it[0].method) }[1]
        val rename = edit()
        assertEquals("PATCH", rename.method)
        assertEquals("/api/sessions/s%201", rename.target)
        assertEquals("""{"title":"New"}""", rename.body!!.utf8())
        assertEquals("""{"archived":true,"pinned":false}""", edit().body!!.utf8())
        val delete = edit()
        assertEquals("DELETE", delete.method)
        assertEquals("/api/sessions/s%201", delete.target)
    }

    /**
     * Hermes 0.23 answers 409 `client_upgrade_required` to a session edit without `request_id` and
     * `expected_revision` (seen live on v0.23.1, 2026-11-10): each edit reads the row's `runtime_revision` first.
     */
    @Test
    fun sessionEditsCarryARequestIdAndTheRowsRevision() = runBlocking {
        val api = api()
        json("""{"id":"s1","runtime_revision":4,"pinned":0}""")
        json("""{"ok":true,"revision":5}""")
        json("""{"id":"s1","runtime_revision":5,"runtime_generation":2}""")
        json("""{"ok":true}""")
        api.pinSession("s1", true)
        api.deleteSession("s1")
        assertEquals("/api/sessions/s1", server.takeRequest(1, TimeUnit.SECONDS)!!.target)
        val pin = HermesJson.parseToJsonElement(server.takeRequest(1, TimeUnit.SECONDS)!!.body!!.utf8()).jsonObject
        assertEquals(setOf("pinned", "request_id", "expected_revision"), pin.keys)
        assertEquals("4", pin["expected_revision"].toString())
        assertTrue(pin["request_id"]!!.jsonPrimitive.content.length >= 32)
        server.takeRequest(1, TimeUnit.SECONDS)
        val delete = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("DELETE", delete.method)
        assertTrue(delete.target, Regex("""/api/sessions/s1\?request_id=[0-9a-f-]{36}&expected_revision=5&expected_generation=2""").matches(delete.target))
    }

    /** As the desktop does: the server keeps a pin on archive, and other clients list pinned rows even when archived. */
    @Test
    fun archivingAlsoUnpinsButRestoringLeavesThePinAlone() = runBlocking {
        val api = api()
        repeat(4) { json("""{"ok":true}""") }
        api.archiveSession("s1", true)
        api.archiveSession("s1", false)
        val bodies = List(4) { server.takeRequest(1, TimeUnit.SECONDS)!! }.filter { it.method == "PATCH" }.map { it.body!!.utf8() }
        assertEquals(listOf("""{"archived":true,"pinned":false}""", """{"archived":false}"""), bodies)
    }

    /**
     * Another client deleted the row, or an earlier delete committed and its reply was lost: the row read answers
     * 404, and the delete is done. Sent bare instead, it would get 409 `client_upgrade_required`.
     */
    @Test
    fun deletingARowTheServerNoLongerHasSucceedsWithoutSending() = runBlocking {
        val api = api()
        json("""{"detail":"Session not found"}""", code = 404)
        api.deleteSession("s1")
        assertEquals("GET /api/sessions/s1", server.takeRequest(1, TimeUnit.SECONDS)!!.let { "${it.method} ${it.target}" })
        assertEquals(1, server.requestCount)

        // Other edits still go out and report the server's own answer.
        json("""{"detail":"Session not found"}""", code = 404)
        json("""{"detail":"not_found"}""", code = 404)
        val e = assertThrows(ApiException::class.java) { runBlocking { api.renameSession("s1", "New") } }
        assertEquals(404, e.code)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun aRevisionConflictIsRetriedOnceWithTheNewRevision() = runBlocking {
        val api = api()
        json("""{"id":"s1","runtime_revision":1}""")
        server.enqueue(MockResponse.Builder().code(409).body("""{"detail":"revision_conflict"}""").build())
        json("""{"id":"s1","runtime_revision":2}""")
        json("""{"ok":true}""")
        api.renameSession("s1", "New")
        val bodies = List(4) { server.takeRequest(1, TimeUnit.SECONDS)!! }.filter { it.method == "PATCH" }.map { HermesJson.parseToJsonElement(it.body!!.utf8()).jsonObject }
        assertEquals(listOf("1", "2"), bodies.map { it["expected_revision"].toString() })
        assertTrue("a new request id for the new attempt", bodies[0]["request_id"] != bodies[1]["request_id"])
    }

    @Test
    fun cronMutationsUseExpectedPathsAndBodies() = runBlocking {
        val api = api()
        json("""{"id":"j1"}""")
        api.createCronJob("n", "0 9 * * *", "p", "local")
        repeat(5) { json("""{"ok":true}""") }
        api.updateCronJob("j1", kotlinx.serialization.json.buildJsonObject { put("name", kotlinx.serialization.json.JsonPrimitive("x")) })
        api.pauseCronJob("j1")
        api.resumeCronJob("j1")
        api.triggerCronJob("j1")
        api.deleteCronJob("j1")
        val create = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("POST /api/cron/jobs", "${create.method} ${create.target}")
        assertEquals("""{"name":"n","schedule":"0 9 * * *","prompt":"p","deliver":"local"}""", create.body!!.utf8())
        val update = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("PUT /api/cron/jobs/j1", "${update.method} ${update.target}")
        assertEquals("""{"updates":{"name":"x"}}""", update.body!!.utf8())
        assertEquals("POST /api/cron/jobs/j1/pause", server.takeRequest(1, TimeUnit.SECONDS)!!.let { "${it.method} ${it.target}" })
        assertEquals("POST /api/cron/jobs/j1/resume", server.takeRequest(1, TimeUnit.SECONDS)!!.let { "${it.method} ${it.target}" })
        assertEquals("POST /api/cron/jobs/j1/trigger", server.takeRequest(1, TimeUnit.SECONDS)!!.let { "${it.method} ${it.target}" })
        assertEquals("DELETE /api/cron/jobs/j1", server.takeRequest(1, TimeUnit.SECONDS)!!.let { "${it.method} ${it.target}" })
    }

    @Test
    fun simpleResponseShapesParse() = runBlocking {
        val api = api()
        json("""{"providers":[{"name":"basic","display_name":"x"}]}""")
        assertEquals(listOf("basic"), api.authProviders())
        json("""{"ticket":"tk","ttl_seconds":30}""")
        assertEquals("tk", api.wsTicket())
        json("""{"active":"ops"}""")
        assertEquals("ops", api.activeProfile())
        json("""{"targets":[{"id":"local","name":"Local"}]}""")
        assertEquals("local", api.deliveryTargets().single().id)
        json("""{"profiles":[{"name":"default","is_default":true,"gateway_running":true}]}""")
        assertEquals(true, api.profiles().profiles.single().isDefault)
        json("""{"sessions":[{"id":"a","title":"t","started_at":1792451641.5,"message_count":2,"archived":null}]}""")
        val s = api.sessions().single()
        assertEquals(1792451641.5, s.startedAt!!, 0.0)
        assertFalse(s.archived)
        json("""{"file":"agent","lines":["l1"]}""")
        assertEquals(listOf("l1"), api.logs("agent", level = "WARNING").lines)
        assertEquals(
            "/api/logs?file=agent&lines=200&level=WARNING",
            server.takeRequests().last(),
        )
    }

    @Test
    fun sessionsLimitClampedToServerMax() = runBlocking {
        val api = api()
        json("""{"sessions":[]}""")
        api.sessions(limit = 200)
        assertEquals("/api/sessions?limit=100", server.takeRequest(1, TimeUnit.SECONDS)!!.target)
        json("""{"sessions":[]}""")
        api.sessions(limit = -3)
        assertEquals("/api/sessions?limit=0", server.takeRequest(1, TimeUnit.SECONDS)!!.target)
    }

    @Test
    fun olderChatsAreReadInPagesOfTheServersCap() = runBlocking {
        fun rows(from: Int, n: Int) = (from until from + n).joinToString(",") { """{"id":"s$it"}""" }
        server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse {
                val url = request.url
                val body = when {
                    url.queryParameter("source") == "cron" -> """{"sessions":[]}"""
                    url.queryParameter("offset") == null -> """{"sessions":[${rows(0, 100)}]}"""
                    else -> """{"sessions":[${rows(100, 30)}]}"""
                }
                return MockResponse.Builder().code(200).body(body).build()
            }
        }
        val first = api().drawerPage(100)
        assertEquals(100, first.sessions.size)
        assertTrue("a full page: there may be more", first.more)
        val second = api().drawerPage(200)
        assertEquals(130, second.sessions.size)
        assertFalse(second.more)
    }

    @Test
    fun drawerFetchesChatsAndCronRunsAsTwoLists() = runBlocking {
        // Two concurrent requests, each under the server's 100-row cap: chats without cron, and the cron runs.
        json("""{"sessions":[{"id":"s1","title":"chat"}]}""")
        json("""{"sessions":[{"id":"cron_j_1","title":"job · now","source":"cron"}]}""")
        val got = api().drawerSessions()
        assertEquals(setOf("s1", "cron_j_1"), got.map { it.id }.toSet())
        assertTrue(got.single { it.id == "cron_j_1" }.isCron)
        val targets = List(2) { server.takeRequest(1, TimeUnit.SECONDS)!!.target }.toSet()
        assertEquals(
            setOf(
                "/api/sessions?limit=100&archived=include&exclude_sources=cron&order=recent",
                "/api/sessions?limit=100&archived=include&source=cron",
            ),
            targets,
        )
    }

    @Test
    fun patchAndPairingBodiesIncludeProfile() = runBlocking {
        settings = Settings(profile = "ops")
        val api = api()
        repeat(6) { json("""{"ok":true}""") }
        api.renameSession("s1", "New")
        api.archiveSession("s1", true)
        api.approvePairing("telegram", "r1")
        api.revokePairing("telegram", "u1")
        assertEquals("/api/sessions/s1?profile=ops", server.takeRequest(1, TimeUnit.SECONDS)!!.target) // the revision read
        val rename = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/api/sessions/s1?profile=ops", rename.target)
        assertEquals("""{"title":"New","profile":"ops"}""", rename.body!!.utf8())
        server.takeRequest(1, TimeUnit.SECONDS)
        assertEquals("""{"archived":true,"pinned":false,"profile":"ops"}""", server.takeRequest(1, TimeUnit.SECONDS)!!.body!!.utf8())
        assertEquals(
            """{"platform":"telegram","request_id":"r1","profile":"ops"}""",
            server.takeRequest(1, TimeUnit.SECONDS)!!.body!!.utf8(),
        )
        assertEquals(
            """{"platform":"telegram","user_id":"u1","profile":"ops"}""",
            server.takeRequest(1, TimeUnit.SECONDS)!!.body!!.utf8(),
        )

        settings = Settings()
        json("""{"ok":true}""")
        api.approvePairing("telegram", "r1")
        assertEquals("""{"platform":"telegram","request_id":"r1"}""", server.takeRequest(1, TimeUnit.SECONDS)!!.body!!.utf8())
    }

    @Test
    fun transient503DoesNotLatchOrRequireAuth() {
        val creds = app.tsukaima.data.prefs.InMemoryCredentialStore().apply { save("pw", "old", server.url("/").toString().trimEnd('/')) }
        settings = Settings(serverUrl = server.url("/").toString().trimEnd('/'), username = "u")
        lateinit var api: HermesApi
        val client = OkHttpClient.Builder()
            .addInterceptor(AuthInterceptor(creds, { settings }) { _, u, p -> api.loginBlocking(u, p) })
            .build()
        api = HermesApi(client, { server.url("/").toString().trimEnd('/') }, { settings })
        server.enqueue(MockResponse.Builder().code(401).build())
        server.enqueue(MockResponse.Builder().code(503).body("""{"detail":"down"}""").build())
        val e = assertThrows(ApiException::class.java) { runBlocking { api.cronJobs() } }
        assertEquals(503, e.code)
        assertEquals("the server's reason rides along", "down", e.detail)
        // Not latched: the next 401 re-logs in again, and this time succeeds.
        server.enqueue(MockResponse.Builder().code(401).build())
        server.enqueue(MockResponse.Builder().code(200).addHeader("Set-Cookie", "hermes_session_at=new; Path=/").body("{}").build())
        json("[]")
        runBlocking { api.cronJobs() }
        assertEquals("new", creds.accessToken())
        assertEquals(5, server.requestCount)
    }

    @Test
    fun rateLimitedReloginThrowsTransientApiException() {
        val creds = app.tsukaima.data.prefs.InMemoryCredentialStore().apply { save("pw", "old", server.url("/").toString().trimEnd('/')) }
        settings = Settings(serverUrl = server.url("/").toString().trimEnd('/'), username = "u")
        lateinit var api: HermesApi
        val client = OkHttpClient.Builder()
            .addInterceptor(AuthInterceptor(creds, { settings }) { _, u, p -> api.loginBlocking(u, p) })
            .build()
        api = HermesApi(client, { server.url("/").toString().trimEnd('/') }, { settings })
        server.enqueue(MockResponse.Builder().code(401).build())
        server.enqueue(MockResponse.Builder().code(429).body("slow down").build())
        val e = assertThrows(ApiException::class.java) { runBlocking { api.cronJobs() } }
        assertEquals(429, e.code)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun loginRefusalsCarryTheServersReason() {
        json("""{"detail":"Too many login attempts. Try again shortly."}""", code = 429)
        val limited = assertThrows(ApiException::class.java) { api().loginBlocking("u", "p") }
        assertEquals(429, limited.code)
        assertEquals("Too many login attempts. Try again shortly.", limited.userMessage())
        json("""{"detail":"Unknown provider"}""", code = 404)
        assertEquals("Unknown provider", assertThrows(ApiException::class.java) { api().loginBlocking("u", "p") }.userMessage())
        // No detail in the body: the fixed text still says what happened.
        server.enqueue(MockResponse.Builder().code(503).body("busy").build())
        assertEquals("Login unavailable on server (503)", assertThrows(ApiException::class.java) { api().loginBlocking("u", "p") }.userMessage())
    }

    private fun authedApi(): HermesApi {
        val origin = server.url("/").toString().trimEnd('/')
        val creds = app.tsukaima.data.prefs.InMemoryCredentialStore().apply { save("pw", "tok", origin) }
        settings = Settings(serverUrl = origin, username = "u")
        val client = OkHttpClient.Builder()
            .addInterceptor(AuthInterceptor(creds, { settings }) { _, _, _ -> error("no re-login expected") })
            .build()
        return HermesApi(client, { origin }, { settings })
    }

    private fun file(body: String, vararg headers: Pair<String, String>) = server.enqueue(
        MockResponse.Builder().code(200).apply { headers.forEach { (k, v) -> addHeader(k, v) } }.body(body).build(),
    )

    @Test
    fun downloadSendsBearerAndEncodedPathAndStreamsTheBody() = runBlocking {
        file(
            "line 1\nline 2\n",
            "Content-Type" to "text/plain; charset=utf-8",
            "Content-Disposition" to "attachment; filename=\"probe.txt\"",
        )
        val d = authedApi().download("/home/hermes/out dir/#1 probe.txt")
        d.use {
            assertEquals("probe.txt", it.name)
            assertEquals("text/plain", it.mime)
            assertEquals(14L, it.size)
            assertEquals("line 1", it.body.readUtf8Line())
            assertEquals("line 2", it.body.readUtf8Line())
        }
        val recorded = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("GET", recorded.method)
        assertEquals("Bearer tok", recorded.headers["Authorization"])
        assertEquals("/api/files/download", recorded.url.encodedPath)
        assertEquals("/home/hermes/out dir/#1 probe.txt", recorded.url.queryParameter("path"))
        assertEquals("path=%2Fhome%2Fhermes%2Fout%20dir%2F%231%20probe.txt", recorded.url.encodedQuery)
    }

    @Test
    fun downloadReadsExtendedFilenameAndFallsBack() = runBlocking {
        file("x", "Content-Disposition" to "attachment; filename*=utf-8''za%C5%BC%C3%B3%C5%82%C4%87%20plik.pdf", "Content-Type" to "application/pdf")
        authedApi().download("/tmp/whatever.pdf").use {
            assertEquals("zażółć plik.pdf", it.name)
            assertEquals("application/pdf", it.mime)
        }
        file("x")
        authedApi().download("~/out/report.csv").use {
            assertEquals("report.csv", it.name)
            assertEquals("application/octet-stream", it.mime)
        }
    }

    @Test
    fun searchDedupesRowsOfOneSession() = runBlocking {
        json("""{"results":[{"id":"s1","title":"a"},{"id":"s1","title":"a (older hit)"},{"id":"s2","title":"b"}]}""")
        assertEquals(listOf("s1", "s2"), authedApi().searchSessions("a").map { it.id })
    }

    @Test
    fun downloadKeepsQuotedFilenamesIntact() = runBlocking {
        // RFC 6266 quoted-string: `;` and `\"` inside the quotes belong to the name.
        file("x", "Content-Disposition" to "attachment; filename=\"report;final.pdf\"; size=1")
        authedApi().download("/tmp/a.pdf").use { assertEquals("report;final.pdf", it.name) }
        file("x", "Content-Disposition" to "attachment; filename=\"say \\\"hi\\\".txt\"")
        authedApi().download("/tmp/b.txt").use { assertEquals("say \"hi\".txt", it.name) }
        file("x", "Content-Disposition" to "attachment; filename=plain.txt")
        authedApi().download("/tmp/c.txt").use { assertEquals("plain.txt", it.name) }
    }

    @Test
    fun downloadCancellationClosesALateResponse() = runBlocking {
        // The body lands after the caller stopped waiting: the call is cancelled, nothing stays checked out.
        val api = authedApi()
        server.enqueue(MockResponse.Builder().code(200).body("slow").headersDelay(500, TimeUnit.MILLISECONDS).build())
        val job = launch { api.download("/tmp/slow.txt") }
        kotlinx.coroutines.delay(100)
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        val recorded = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/api/files/download", recorded.url.encodedPath)
    }

    @Test
    fun downloadErrorsCarryUserMessages() {
        val api = authedApi()
        fun failure(code: Int, detail: String): ApiException {
            json("""{"detail":"$detail"}""", code)
            return assertThrows(ApiException::class.java) { runBlocking { api.download("/tmp/x.txt").close() } }
        }
        assertEquals("File no longer exists on the server", failure(404, "File not found").userMessage())
        assertEquals("File too large for the server to send", failure(413, "File is too large").userMessage())
        assertEquals("Not a file", failure(400, "Path is not a file").userMessage())
        assertEquals("Server refuses this file", failure(403, "Access to sensitive files is not allowed").userMessage())
        assertEquals("Path must be absolute", failure(400, "Path must be absolute").userMessage())
        assertEquals(409, failure(409, "busy").code)
    }

    private fun MockWebServer.takeRequests(): List<String> =
        generateSequence { takeRequest(100, TimeUnit.MILLISECONDS) }.map { it.target }.toList()

    @Test
    fun malformedTicketAndActiveProfileAreApiExceptions() = runBlocking<Unit> {
        val api = api()
        for (body in listOf("""{"ttl_seconds":30}""", """{"ticket":null}""", """{"ticket":{"x":1}}""")) {
            json(body)
            val e = runCatching { api.wsTicket() }.exceptionOrNull()
            assertTrue("$body -> $e", e is ApiException)
            assertEquals("ws-ticket: ticket missing in response", e!!.message)
        }
        json("""{}""")
        val e = runCatching { api.activeProfile() }.exceptionOrNull()
        assertTrue("$e", e is ApiException)
        assertEquals("profiles/active: active missing in response", e!!.message)
    }

    // ---- v0.5.0 --------------------------------------------------------------------------------------------

    @Test
    fun searchSendsQueryAndLimitAndReadsResults() = runBlocking {
        // Live-probed shape (trimmed): session fields plus the match `snippet`.
        json("""{"results":[{"snippet":">>>Hello<<<","role":"user","session_id":"20261020_074455_bdf032","id":"20261020_074455_bdf032","title":"Hello","started_at":1792475101.38,"archived":false,"profile":"default"}]}""")
        val hits = api().searchSessions("hel lo")
        val r = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/api/sessions/search", r.url.encodedPath)
        assertEquals("hel lo", r.url.queryParameter("q"))
        assertEquals("20", r.url.queryParameter("limit"))
        assertEquals("20261020_074455_bdf032", hits.single().id)
        assertEquals(">>>Hello<<<", hits.single().snippet)
    }

    @Test
    fun toolResultsReadsTheStoredToolRows() = runBlocking {
        json("""{"session_id":"s1","messages":[
            {"id":1,"role":"user","content":"hi"},
            {"id":2,"role":"assistant","content":"","tool_calls":[{"id":"c1"}]},
            {"id":3,"role":"tool","content":"{\"output\": \"Linux\"}","tool_call_id":"c1","tool_name":"terminal"},
            {"id":4,"role":"tool","content":null,"tool_call_id":"c2"},
            {"id":5,"role":"tool","content":"no id"}
        ],"pagination":{"limit":500,"offset":0,"order":"oldest","returned":5}}""")
        val results = api().toolResults("s1")
        assertEquals(listOf("c1", "c2"), results.map { it.first })
        assertEquals("Linux", app.tsukaima.domain.chat.ToolOutput.text(results[0].second))
        val url = server.takeRequest(1, TimeUnit.SECONDS)!!.url
        assertEquals("/api/sessions/s1/messages", url.encodedPath)
        assertEquals("oldest", url.queryParameter("order"))
        assertEquals("500", url.queryParameter("limit"))
        assertEquals("0", url.queryParameter("offset"))
        assertEquals("false", url.queryParameter("inline_images"))
    }

    @Test
    fun sessionArchivedReadsTheDatabaseFlag() = runBlocking {
        json("""{"id":"s1","archived":1,"title":"x"}""")
        json("""{"id":"s1","archived":0}""")
        json("""{"id":"s1","archived":true}""")
        json("""{"id":"s1"}""")
        assertTrue(api().sessionArchived("s1"))
        assertFalse(api().sessionArchived("s1"))
        assertTrue(api().sessionArchived("s1"))
        assertFalse(api().sessionArchived("s1"))
        assertEquals("/api/sessions/s1", server.takeRequest(1, TimeUnit.SECONDS)!!.url.encodedPath)
    }

    @Test
    fun toolsetToggleIsAPutWithTheFlag() = runBlocking {
        json("""{"ok":true,"name":"todo","platform":"cli","enabled":false,"post_setup_started":null}""")
        settings = Settings(profile = "ops")
        api().toggleToolset("todo", false)
        val r = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("PUT", r.method)
        assertEquals("/api/tools/toolsets/todo", r.url.encodedPath)
        assertEquals("ops", r.url.queryParameter("profile"))
        assertEquals("""{"enabled":false}""", r.body!!.utf8())
    }

    @Test
    fun transcribePostsTheWavAsADataUrlWithTheBearer() = runBlocking {
        json("""{"ok":true,"transcript":"Dzień dobry","provider":"openai"}""")
        val wav = byteArrayOf(82, 73, 70, 70, 0, -1)
        val result = authedApi().transcribe(wav)
        assertEquals(TranscriptionDto(ok = true, transcript = "Dzień dobry", provider = "openai"), result)
        val r = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("POST", r.method)
        assertEquals("/api/audio/transcribe", r.url.encodedPath)
        assertNull(r.url.queryParameter("profile"))
        assertEquals("Bearer tok", r.headers["Authorization"])
        val body = HermesJson.parseToJsonElement(r.body!!.utf8()).jsonObject
        val expected = "data:audio/wav;base64," + java.util.Base64.getEncoder().encodeToString(wav)
        assertEquals(expected, body["data_url"]!!.jsonPrimitive.content)
        assertEquals("audio/wav", body["mime_type"]!!.jsonPrimitive.content)
    }

    @Test
    fun transcribeLabelsTheDataUrlWithTheMime() = runBlocking {
        json("""{"ok":true,"transcript":"hi"}""")
        val ogg = byteArrayOf(79, 103, 103, 83)
        api().transcribe(ogg, "audio/ogg")
        val body = HermesJson.parseToJsonElement(server.takeRequest(1, TimeUnit.SECONDS)!!.body!!.utf8()).jsonObject
        val expected = "data:audio/ogg;base64," + java.util.Base64.getEncoder().encodeToString(ogg)
        assertEquals(expected, body["data_url"]!!.jsonPrimitive.content)
        assertEquals("audio/ogg", body["mime_type"]!!.jsonPrimitive.content)
    }

    @Test
    fun transcribeIsCancellable() = runBlocking {
        server.enqueue(MockResponse.Builder().code(200).body("""{"ok":true,"transcript":"x"}""").headersDelay(5, TimeUnit.SECONDS).build())
        val started = System.nanoTime()
        val job = launch { api().transcribe(ByteArray(4)) }
        kotlinx.coroutines.delay(100)
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        assertTrue("cancel took too long", System.nanoTime() - started < 3_000_000_000L)
    }

    @Test
    fun transcribePassesAnEmptyTranscriptThrough() = runBlocking {
        json("""{"ok":true,"transcript":"","provider":"openai"}""")
        val result = api().transcribe(ByteArray(4))
        assertTrue(result.ok)
        assertEquals("", result.transcript)
    }

    @Test
    fun transcribeRefusalKeepsTheServerDetail() {
        json("""{"detail":"Speech-to-text is not available"}""", code = 400)
        val e = assertThrows(ApiException::class.java) { runBlocking { api().transcribe(ByteArray(4)) } }
        assertEquals(400, e.code)
        assertEquals("Speech-to-text is not available", e.detail)
        assertEquals("Speech-to-text is not available", e.userMessage())
    }

    @Test
    fun voiceConfigReadsTheSttProviderAndDropsKeys() = runBlocking {
        json(
            """{"ok":true,"stt":{"mode":"direct","provider":"openai","model":"faster-whisper-large-v3","streaming":false,
               "api_key":"sk-secret","base_url":"https://x"},"tts":{"provider":"edge"}}""",
        )
        val config = api().voiceConfig()
        assertEquals(SttConfigDto(provider = "openai", model = "faster-whisper-large-v3", streaming = false), config.stt)
        assertFalse(config.toString().contains("sk-secret"))
        assertEquals("/api/audio/voice-config", server.takeRequest(1, TimeUnit.SECONDS)!!.url.encodedPath)
    }

    @Test
    fun voiceConfigReadsTheTtsProviderAndDropsKeys() = runBlocking {
        json("""{"ok":true,"tts":{"mode":"direct","provider":"openai","voice":"alloy","api_key":"sk-secret"}}""")
        val config = api().voiceConfig()
        assertEquals(TtsConfigDto(mode = "direct", provider = "openai"), config.tts)
        assertNull(config.stt)
        assertFalse(config.toString().contains("sk-secret"))
    }

    @Test
    fun speakParsesTheDataUrl() = runBlocking {
        json("""{"ok":true,"data_url":"data:audio/mpeg;base64,SUQz","mime_type":"audio/mpeg","provider":"piper"}""")
        val speech = authedApi().speak("Dzień dobry")
        assertEquals(SpeechDto(ok = true, dataUrl = "data:audio/mpeg;base64,SUQz", mimeType = "audio/mpeg", provider = "piper"), speech)
        val r = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("POST", r.method)
        assertEquals("/api/audio/speak", r.url.encodedPath)
        assertNull(r.url.queryParameter("profile"))
        assertEquals("Bearer tok", r.headers["Authorization"])
        assertEquals("""{"text":"Dzień dobry"}""", r.body!!.utf8())
    }

    @Test
    fun speakRefusalKeepsTheServerDetail() {
        json("""{"detail":"No TTS provider configured"}""", code = 400)
        val e = assertThrows(ApiException::class.java) { runBlocking { api().speak("hi") } }
        assertEquals(400, e.code)
        assertEquals("No TTS provider configured", e.detail)
    }

    @Test
    fun speakIsCancellable() = runBlocking {
        server.enqueue(MockResponse.Builder().code(200).body("""{"ok":true,"data_url":"data:audio/mpeg;base64,"}""").headersDelay(5, TimeUnit.SECONDS).build())
        val started = System.nanoTime()
        val job = launch { api().speak("hi") }
        kotlinx.coroutines.delay(100)
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        assertTrue("cancel took too long", System.nanoTime() - started < 3_000_000_000L)
    }

    @Test
    fun sameOriginImageRedirectOffOriginIsNotFollowed() = runBlocking<Unit> {
        val foreign = MockWebServer().apply { start() }
        try {
            // The authed client adds a bearer to everything: a followed redirect would carry it to the other host.
            val authed = OkHttpClient.Builder()
                .addInterceptor { chain -> chain.proceed(chain.request().newBuilder().header("Authorization", "Bearer tok").build()) }
                .build()
            val api = HermesApi(authed, { server.url("/").toString().trimEnd('/') }, plainClient = OkHttpClient())
            server.enqueue(MockResponse.Builder().code(302).addHeader("Location", foreign.url("/steal.png").toString()).build())
            foreign.enqueue(MockResponse.Builder().addHeader("Content-Type", "image/png").body("png").build())

            val e = assertThrows(ApiException::class.java) { runBlocking { api.fetchImage(server.url("/api/files/x.png").toString()) } }
            assertEquals(302, e.code)
            assertEquals("Bearer tok", server.takeRequest(1, TimeUnit.SECONDS)!!.headers["Authorization"])
            assertNull("the redirect is not followed", foreign.takeRequest(200, TimeUnit.MILLISECONDS))
            assertEquals(0, foreign.requestCount)
        } finally {
            foreign.close()
        }
    }

    @Test
    fun mediaReturnsTheDataUrl() = runBlocking {
        json("""{"data_url":"data:image/png;base64,iVBORw0KGgo="}""")
        val api = authedApi()
        settings = settings.copy(profile = "work")
        assertEquals("data:image/png;base64,iVBORw0KGgo=", api.fetchMediaDataUrl("~/.hermes/screenshots/shot #1.png"))
        val r = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("GET", r.method)
        assertEquals("/api/media", r.url.encodedPath)
        assertEquals("~/.hermes/screenshots/shot #1.png", r.url.queryParameter("path"))
        assertNull("the media route takes no profile", r.url.queryParameter("profile"))
        assertEquals("Bearer tok", r.headers["Authorization"])
    }

    @Test
    fun mediaForbiddenIsAnApiException() {
        // The server's verdict on that path (outside the media roots, gone, too big, not an image): final. A 401 is
        // that image's verdict too, never a re-login (authedApi fails the test on one).
        val api = authedApi()
        for (code in listOf(403, 404, 413, 415, 401)) {
            json("""{"detail":"no"}""", code = code)
            val e = assertThrows(ApiException::class.java) { runBlocking { api.fetchMediaDataUrl("/etc/passwd.png") } }
            assertEquals(code, e.code)
        }
        // A 2xx without a data_url is a malformed answer, not a crash.
        json("""{"ok":true}""")
        assertThrows(ApiException::class.java) { runBlocking { api.fetchMediaDataUrl("~/.hermes/images/a.png") } }
    }

    @Test
    fun mediaOverTheBodyCapByContentLengthIsTooLarge() {
        // Refused on the header alone, before any of the body is read.
        server.enqueue(
            MockResponse.Builder()
                .addHeader("Content-Type", "application/json")
                .body("{}")
                .removeHeader("Content-Length")
                .addHeader("Content-Length", (HermesApi.MEDIA_MAX_BODY_BYTES + 1).toString())
                .build(),
        )
        assertThrows(ImageTooLargeException::class.java) { runBlocking { authedApi().fetchMediaDataUrl("~/.hermes/images/a.png") } }
    }

    @Test
    fun mediaOverTheBodyCapWhileStreamingIsTooLarge() {
        // Chunked: no Content-Length, so the cap is enforced as the body arrives.
        val body = "{\"data_url\":\"data:image/png;base64," + "A".repeat(HermesApi.MEDIA_MAX_BODY_BYTES.toInt()) + "\"}"
        server.enqueue(MockResponse.Builder().addHeader("Content-Type", "application/json").chunkedBody(body, 1 shl 20).build())
        assertThrows(ImageTooLargeException::class.java) { runBlocking { authedApi().fetchMediaDataUrl("~/.hermes/images/a.png") } }
    }
}
