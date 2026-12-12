package app.tsukaima.data.api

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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Paths, methods, query strings and DTO field names of the HermesApi routes that the Status screen's gateway
 * buttons and the model and workspace pickers use. Local MockWebServer only; the default [Settings] profile
 * keeps `?profile=` off every managed route, so the targets are exact.
 */
class HermesApiRoutesTest {
    private lateinit var server: MockWebServer
    private val settings = Settings()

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
}
