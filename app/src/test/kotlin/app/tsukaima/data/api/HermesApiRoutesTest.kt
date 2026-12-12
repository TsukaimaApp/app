package app.tsukaima.data.api

import app.tsukaima.data.prefs.InMemoryCredentialStore
import app.tsukaima.data.prefs.Settings
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * Paths, methods, query strings and DTO field names of the HermesApi routes that the Status screen's gateway
 * buttons and the model and workspace pickers use. Local MockWebServer only; the default [Settings] profile
 * keeps `?profile=` off every managed route, so the targets are exact (tests that need a profile set one).
 */
class HermesApiRoutesTest {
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

    private fun next() = server.takeRequest(1, TimeUnit.SECONDS)!!

    @Test
    fun theGatewayButtonsPostAnEmptyJsonBodyToStartStopAndRestart() = runBlocking {
        repeat(3) { json("{}") }
        val api = api()
        api.gatewayStart()
        api.gatewayStop()
        api.gatewayRestart()
        for (action in listOf("start", "stop", "restart")) {
            val r = next()
            assertEquals("POST /api/gateway/$action", "${r.method} ${r.target}")
            assertEquals("{}", r.body!!.utf8())
        }
    }

    @Test
    fun usageAsksForTheGivenNumberOfDaysAndDecodesTheTotals() = runBlocking {
        json("""{"daily":[{"day":"2026-12-01"}],"by_model":[{"model":"m"},{"model":"n"}],"totals":{"sessions":3}}""")
        val usage = api().usage(7)
        assertEquals("GET /api/analytics/usage?days=7", next().let { "${it.method} ${it.target}" })
        assertEquals(3, usage.totals!!["sessions"]!!.jsonPrimitive.int)
        assertEquals(1, usage.daily.size)
        assertEquals(2, usage.byModel.size)
    }

    @Test
    fun systemStatsDecodesTheSnakeCaseFields() = runBlocking {
        json("""{"hostname":"box","hermes_version":"1.0.0","cpu_count":8,"memory":{"total":8}}""")
        val stats = api().systemStats()
        assertEquals("/api/system/stats", next().target)
        assertEquals("box", stats.hostname)
        assertEquals("1.0.0", stats.hermesVersion)
        assertEquals(8, stats.cpuCount)
        assertEquals(8, stats.memory!!["total"]!!.jsonPrimitive.int)
    }

    @Test
    fun modelOptionsDecodeWhichProviderIsCurrentAndAuthenticated() = runBlocking {
        json("""{"providers":[{"slug":"a","models":["m"],"is_current":true,"authenticated":false}],"model":"m","provider":"a"}""")
        val options = api().modelOptions()
        assertEquals("/api/model/options", next().target)
        val provider = options.providers.single()
        assertEquals("a", provider.slug)
        assertEquals(listOf("m"), provider.models)
        assertEquals(true, provider.isCurrent)
        assertEquals(false, provider.authenticated)
        assertEquals("m", options.model)
        assertEquals("a", options.provider)
    }

    @Test
    fun workspacesDecodeTheDefaultWorkingDirectory() = runBlocking {
        json("""{"default_cwd":"/w","home":"/home/u","projects":[{}],"repos":[]}""")
        val workspaces = api().workspaces()
        assertEquals("/api/chat/workspaces", next().target)
        assertEquals("/w", workspaces.defaultCwd)
        assertEquals("/home/u", workspaces.home)
        assertEquals(1, workspaces.projects.size)
        assertTrue(workspaces.repos.isEmpty())
    }

    @Test
    fun pairingListsThePendingRequests() = runBlocking {
        json("""{"pending":[{"platform":"telegram"}]}""")
        val pairing = api().pairing()
        assertEquals("GET /api/pairing", next().let { "${it.method} ${it.target}" })
        assertEquals("telegram", pairing.pending.single()["platform"]!!.jsonPrimitive.content)
        assertTrue(pairing.approved.isEmpty())
    }

    @Test
    fun skillsAreReadAndToggledByName() = runBlocking {
        json("""[{"name":"airtable","description":"Bases","enabled":true}]""")
        json("{}")
        val api = api()
        val skill = api.skills().single()
        assertEquals("GET /api/skills", next().let { "${it.method} ${it.target}" })
        assertEquals("airtable", skill.name)
        assertEquals(true, skill.enabled)

        api.toggleSkill("airtable", false)
        val toggle = next()
        assertEquals("PUT /api/skills/toggle", "${toggle.method} ${toggle.target}")
        assertEquals("""{"name":"airtable","enabled":false}""", toggle.body!!.utf8())
        assertFalse(toggle.target.contains("profile"))
    }

    @Test
    fun theStatusPollCarriesTheStoredCredentialAndTheActiveProfileButNeverReLogsIn() {
        // A 1.0 gateway Webapp answers an unverified caller only its signed-out keys; the stop/restart it waits on
        // act on the active profile's gateway.
        val origin = server.url("/").toString().trimEnd('/')
        val cookie = "hermes_session_at_abc123=s; hermes_webapp_signin_abc123=w"
        val creds = InMemoryCredentialStore().apply { save("pw", AuthInterceptor.COOKIE_CREDENTIAL + cookie, origin) }
        settings = Settings(serverUrl = origin, username = "u", profile = "work")
        val client = OkHttpClient.Builder()
            .addInterceptor(AuthInterceptor(creds, { settings }) { _, _, _ -> error("no re-login expected") })
            .build()
        val api = HermesApi(client, { origin }, { settings })

        json("""{"gateway_state":"running","active_sessions":2}""")
        assertEquals(2, runBlocking { api.status() }.activeSessions)
        val status = next()
        assertEquals("GET /api/status?profile=work", "${status.method} ${status.target}")
        assertEquals(cookie, status.headers["Cookie"])

        json("""{"detail":"no"}""", code = 401)
        assertThrows(AuthException::class.java) { runBlocking { api.status() } }
        assertEquals(2, server.requestCount)
        next()

        json("""{"ok":true,"version":"1.0.0"}""")
        runBlocking { api.health() }
        val health = next()
        assertEquals("/api/health", health.target)
        assertNull("the sign-in probe stays unauthenticated", health.headers["Cookie"])
    }

    @Test
    fun drawerPagingMovesTheOffsetByTheRankedRowsNotThePinnedBackFill() = runBlocking {
        // Every page ends with each pinned row that is not on it; counting those would skip as many older chats.
        fun rows(from: Int, n: Int) = (from until from + n).joinToString(",") { """{"id":"s$it"}""" }
        val pins = """{"id":"p1","pinned":true},{"id":"p2","pinned":true}"""
        val pages = CopyOnWriteArrayList<String>()
        server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse {
                val url = request.url
                val body = when {
                    url.queryParameter("source") == "cron" -> """{"sessions":[]}"""
                    else -> {
                        pages += "${url.queryParameter("limit")}@${url.queryParameter("offset") ?: 0}"
                        if (url.queryParameter("offset") == null) """{"sessions":[${rows(0, 100)},$pins]}"""
                        else """{"sessions":[${rows(100, 30)},$pins]}"""
                    }
                }
                return MockResponse.Builder().code(200).body(body).build()
            }
        }
        val got = api().drawerPage(300)
        assertEquals(listOf("100@0", "100@100"), pages.toList())
        assertEquals(132, got.sessions.size)
        assertTrue(got.sessions.any { it.id == "s100" })
        assertFalse("the second page's ranked part came back short", got.more)
    }

    @Test
    fun toolResultsAlsoReadTheRowsACompactionArchived() = runBlocking {
        json("""{"session_id":"s1","messages":[]}""")
        api().toolResults("s1")
        val r = next()
        assertEquals("/api/sessions/s1/messages", r.url.encodedPath)
        assertEquals("true", r.url.queryParameter("include_compacted"))
    }

    @Test
    fun runNowWaitsForTheJobPastTheSharedCallTimeout() = runBlocking {
        // Without the session relay the server answers /trigger only when the job has run.
        val short = OkHttpClient.Builder().callTimeout(300, TimeUnit.MILLISECONDS).build()
        val api = HermesApi(short, { server.url("/").toString().trimEnd('/') }, { settings })
        server.enqueue(MockResponse.Builder().code(200).body("""{"ok":true}""").headersDelay(800, TimeUnit.MILLISECONDS).build())
        api.triggerCronJob("j1")
        val r = next()
        assertEquals("POST /api/cron/jobs/j1/trigger", "${r.method} ${r.target}")
        assertEquals("{}", r.body!!.utf8())
    }

    @Test
    fun runNowRefusalIsAnApiException() {
        json("""{"detail":"already running"}""", code = 409)
        val e = assertThrows(ApiException::class.java) { runBlocking { api().triggerCronJob("j1") } }
        assertEquals(409, e.code)
    }

    @Test
    fun speechRoutesAreScopedToTheActiveProfile() = runBlocking {
        // Each profile has its own STT/TTS providers, voice and keys.
        settings = Settings(profile = "work")
        json("""{"ok":true,"transcript":"hi"}""")
        json("""{"ok":true,"data_url":"data:audio/mpeg;base64,"}""")
        json("""{"ok":true}""")
        val api = api()
        api.transcribe(ByteArray(4))
        api.speak("hi")
        api.voiceConfig()
        for (path in listOf("/api/audio/transcribe", "/api/audio/speak", "/api/audio/voice-config")) {
            val r = next()
            assertEquals(path, r.url.encodedPath)
            assertEquals("work", r.url.queryParameter("profile"))
        }
    }
}
