package app.tsukaima.domain.device

import app.tsukaima.data.api.HermesJson
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

/** The health request and answer shapes; the request arguments are the ones recorded from Hermes Mobile 2.0.3. */
class HealthTest {
    private val zone = ZoneId.of("Europe/Warsaw")
    private val now = ZonedDateTime.of(2026, 12, 9, 2, 40, 0, 0, zone)
    private fun obj(s: String) = HermesJson.parseToJsonElement(s).jsonObject

    private class Source : HealthSource {
        var logged: Pair<List<HealthLogEntry>, ZonedDateTime>? = null
        override suspend fun totals(metric: HealthMetric, buckets: List<HealthBucket>) = buckets.mapIndexed { i, _ -> if (i == 1) null else 1000.0 * (i + 1) }
        override suspend fun stats(metric: HealthMetric, buckets: List<HealthBucket>) =
            buckets.mapIndexed { i, _ -> if (i == 0) HealthStat(78.4, 78.2, 78.6) else if (i == 2) HealthStat(78.0, 78.0, 78.0) else null }
        override suspend fun latest(metric: HealthMetric, start: Instant, end: Instant) = HealthSample(78.0, Instant.parse("2026-12-03T06:12:00Z"))
        override suspend fun nights(start: Instant, end: Instant) =
            listOf(SleepNight(Instant.parse("2026-12-01T22:30:00Z"), Instant.parse("2026-12-02T05:45:00Z"), 6.755, mapOf("deep" to 1.25)))
        override suspend fun log(entries: List<HealthLogEntry>, at: ZonedDateTime) { logged = entries to at }
    }

    private val recorded = obj("""{"end":"2026-12-04T00:00:00+01:00","interval":"day","metrics":["steps","weight","sleep","blood_glucose"],"start":"2026-12-01T00:00:00+01:00"}""")
    private val shared = setOf(HealthMetric.Steps, HealthMetric.Weight, HealthMetric.Sleep)

    @Test
    fun aQueryKeepsOnlySharedCategoriesAndSlicesByDay() {
        val q = HealthQuery.parse(recorded, shared, zone)
        assertEquals(listOf(HealthMetric.Steps, HealthMetric.Weight, HealthMetric.Sleep), q.metrics)
        assertEquals(3, q.buckets.size)
        assertEquals("2026-12-02T00:00+01:00[Europe/Warsaw]", q.buckets[1].start.toString())
        // No metrics asked: every shared one. No interval: day up to 92 days, else week.
        val all = HealthQuery.parse(obj("""{"start":"2026-01-01T00:00:00+01:00","end":"2026-06-01T00:00:00+02:00"}"""), shared, zone)
        assertEquals(shared, all.metrics.toSet())
        assertEquals("week", all.interval)
        assertTrue(all.buckets.last().end == all.end)
    }

    @Test
    fun aRangeTheIntervalDoesNotAllowIsRefused() {
        for (bad in listOf(
            """{"start":"2026-12-01T00:00:00+01:00","end":"2026-12-09T00:00:00+01:00","interval":"hour"}""",
            """{"start":"2026-12-09T00:00:00+01:00","end":"2026-12-01T00:00:00+01:00"}""",
            """{"start":"yesterday","end":"2026-12-01T00:00:00+01:00"}""",
            """{"start":"2026-12-01T00:00:00+01:00","end":"2026-12-02T00:00:00+01:00","interval":"year"}""",
        )) {
            try {
                HealthQuery.parse(obj(bad), shared, zone)
                fail("accepted $bad")
            } catch (e: DeviceRefusal) {
                assertTrue(e.message!!.isNotBlank())
            }
        }
    }

    @Test
    fun theSummaryHasTheShapeThePluginPromisesTheAgent() = runBlocking {
        val answer = HealthAnswers.summary(HealthQuery.parse(recorded, shared, zone), Source())
        assertEquals(
            obj(
                """{"interval":"day","time_zone":"Europe/Warsaw",
                "buckets":[{"start":"2026-12-01T00:00:00+01:00","end":"2026-12-02T00:00:00+01:00"},{"start":"2026-12-02T00:00:00+01:00","end":"2026-12-03T00:00:00+01:00"},{"start":"2026-12-03T00:00:00+01:00","end":"2026-12-04T00:00:00+01:00"}],
                "metrics":{
                 "steps":{"unit":"count","total":4000,"series":[1000,null,3000]},
                 "weight":{"unit":"kg","average":78.2,"minimum":78,"maximum":78.6,"latest":{"value":78,"date":"2026-12-03T07:12:00+01:00"},"series":[78.4,null,78]},
                 "sleep":{"unit":"h","asleep_hours":6.76,"series":[null,6.76,null],
                  "nights":[{"start":"2026-12-01T23:30:00+01:00","end":"2026-12-02T06:45:00+01:00","asleep_hours":6.76,"stages":{"deep":1.25}}]}
                }}""",
            ),
            answer,
        )
    }

    @Test
    fun aLogSavesOnlyWhatMayBeLogged() = runBlocking {
        val source = Source()
        val writable = setOf(HealthMetric.Weight, HealthMetric.Water)
        val answer = HealthAnswers.log(obj("""{"date":"2026-12-09T02:33:35+01:00","entries":[{"metric":"weight","value":78.4}]}"""), writable, source, now)
        assertEquals(obj("""{"date":"2026-12-09T02:33:35+01:00","logged":[{"metric":"weight","value":78.4,"unit":"kg"}]}"""), answer)
        assertEquals(listOf(HealthLogEntry(HealthMetric.Weight, 78.4)), source.logged!!.first)
        // No date: now.
        HealthAnswers.log(obj("""{"entries":[{"metric":"water","value":250}]}"""), writable, source, now)
        assertEquals(now, source.logged!!.second)
        source.logged = null
        for (bad in listOf(
            """{"entries":[{"metric":"body_fat","value":21.5}]}""", // not shared for logging
            """{"entries":[{"metric":"steps","value":10}]}""", // never loggable
            """{"entries":[{"metric":"weight","value":0}]}""",
            """{"entries":[]}""",
            """{"entries":[{"metric":"weight","value":78}],"date":"2027-01-01T00:00:00+01:00"}""",
            """{"entries":[{"metric":"weight","value":78}],"date":"2025-01-01T00:00:00+01:00"}""",
        )) {
            try {
                HealthAnswers.log(obj(bad), writable, source, now)
                fail("accepted $bad")
            } catch (e: DeviceRefusal) {
                assertEquals("nothing is saved on a refusal", null, source.logged)
            }
        }
    }

    private fun request(operation: String, arguments: String) =
        DeviceRequest.parse(obj("""{"id":"r1","profile":"default","device_id":"d","operation":"$operation","arguments":$arguments,"status":"running","created_at":1796779954.5,"expires_at":1796780254.5,"result":null,"lease":"f97fec53be08407e8de651e57e9b1695"}"""))!!

    @Test
    fun theCardSaysWhatIsAskedAndWhatAlwaysWouldCover() {
        val read = DevicePrompts.of(request("health.summary", recorded.toString()), shared, emptySet(), zone, now)
        assertEquals("Hermes wants your health data", read.title)
        assertEquals("Health Connect · read", read.tool)
        assertEquals(listOf("Steps", "Weight", "Sleep"), read.chips)
        assertEquals("Period: 1 Dec 2026 to 3 Dec 2026, by day", read.facts.first())
        assertEquals(setOf("health.read:steps", "health.read:weight", "health.read:sleep"), read.keys)

        val log = DevicePrompts.of(request("health.log", """{"date":"2026-12-09T02:33:35+01:00","entries":[{"metric":"weight","value":78.4}]}"""), shared, setOf(HealthMetric.Weight), zone, now)
        assertEquals("Hermes wants to log health data", log.title)
        assertEquals(listOf("Weight 78.4 kg"), log.chips)
        assertEquals("When: 9 Dec 2026, 02:33", log.facts.first())
        assertEquals(setOf("health.write:weight"), log.keys)
        assertEquals("Health: log weight", DevicePrompts.grantLabel("health.write:weight"))
        assertEquals("Health: read steps", DevicePrompts.grantLabel("health.read:steps"))
    }

    @Test
    fun whatThePhoneCannotServeIsRefusedUnasked() {
        for ((operation, arguments) in listOf(
            "calendar.events" to "{}",
            "health.summary" to """{"start":"2026-12-01T00:00:00+01:00","end":"2026-12-02T00:00:00+01:00","metrics":["blood_glucose"]}""",
        )) {
            try {
                DevicePrompts.of(request(operation, arguments), shared, emptySet(), zone, now)
                fail("offered $operation")
            } catch (e: DeviceRefusal) {
                assertTrue(e.message!!.isNotBlank())
            }
        }
    }

    @Test
    fun grantsCoverOnlyWhatWasAllowed() {
        val keys = setOf("health.read:steps", "health.read:sleep")
        var grants = DeviceGrants()
        assertFalse(grants.cover(keys))
        grants = grants.with(DeviceChoice.Once, keys)
        assertFalse("once allows nothing later", grants.cover(keys))
        grants = grants.with(DeviceChoice.Session, setOf("health.read:steps"))
        assertFalse("every category must be covered", grants.cover(keys))
        grants = grants.with(DeviceChoice.Always, setOf("health.read:sleep"))
        assertTrue(grants.cover(keys))
        assertEquals(setOf("health.read:sleep"), grants.always)
        assertFalse(grants.cover(emptySet()))
        assertFalse(grants.cover(setOf("health.write:weight")))
    }
}
