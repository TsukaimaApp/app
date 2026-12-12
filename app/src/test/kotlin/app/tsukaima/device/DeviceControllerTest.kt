package app.tsukaima.device

import app.tsukaima.data.api.HermesJson
import app.tsukaima.domain.device.Capability
import app.tsukaima.domain.device.DeviceChoice
import app.tsukaima.domain.device.HealthAccess
import app.tsukaima.domain.device.HealthHandler
import app.tsukaima.domain.device.LocationFix
import app.tsukaima.domain.device.LocationHandler
import app.tsukaima.domain.device.Locator
import app.tsukaima.domain.device.HealthBucket
import app.tsukaima.domain.device.HealthLogEntry
import app.tsukaima.domain.device.HealthMetric
import app.tsukaima.domain.device.HealthSample
import app.tsukaima.domain.device.HealthSource
import app.tsukaima.domain.device.HealthStat
import app.tsukaima.domain.device.SleepNight
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

/** The phone access flow, with the request shapes recorded from Hermes Mobile 2.0.3 on 2026-12-09. */
@OptIn(ExperimentalCoroutinesApi::class)
class DeviceControllerTest {
    private fun obj(s: String) = HermesJson.parseToJsonElement(s).jsonObject

    private class Api : DeviceApi {
        val registrations = mutableListOf<JsonObject>()
        val queue = ArrayDeque<JsonObject>()
        /** Whole claims, taken before [queue]: one claim can hand out several requests, as the plugin does (up to 4). */
        val batches = ArrayDeque<List<JsonObject>>()
        val completed = mutableListOf<Triple<String, String, JsonObject>>()
        var claims = 0
        var failRegister: Exception? = null
        var failClaim: Exception? = null
        /** How many result posts still fail (a 503 or a dropped link) before they go through. */
        var failComplete = 0
        val failedPosts = mutableListOf<Pair<String, JsonObject>>()
        /** When set, register waits on it: a slow link the caller can be cancelled during. */
        var registerGate: CompletableDeferred<Unit>? = null
        override suspend fun register(deviceId: String, registration: JsonObject) {
            registerGate?.await()
            failRegister?.let { throw it }
            registrations += registration
        }
        override suspend fun claim(deviceId: String, token: String): List<JsonObject> {
            claims++
            failClaim?.let { throw it }
            return batches.removeFirstOrNull() ?: listOfNotNull(queue.removeFirstOrNull())
        }
        override suspend fun complete(deviceId: String, token: String, requestId: String, lease: String, result: JsonObject) {
            if (failComplete > 0) {
                failComplete--
                failedPosts += lease to result
                throw java.io.IOException("HTTP 503")
            }
            completed += Triple(requestId, lease, result)
        }
    }

    private class Store(var state: DeviceState = DeviceState("tsukaima-test", "t".repeat(48))) : DeviceStore {
        override fun load() = state
        override fun save(state: DeviceState) { this.state = state }
    }

    private class Health(var read: Set<HealthMetric> = setOf(HealthMetric.Steps, HealthMetric.Weight), var write: Set<HealthMetric> = setOf(HealthMetric.Weight)) : HealthAccess {
        var logged = 0
        override suspend fun granted() = read to write
        override val source = object : HealthSource {
            override suspend fun totals(metric: HealthMetric, buckets: List<HealthBucket>) = buckets.map { 8123.0 }
            override suspend fun stats(metric: HealthMetric, buckets: List<HealthBucket>) = buckets.map<HealthBucket, HealthStat?> { null }
            override suspend fun latest(metric: HealthMetric, start: Instant, end: Instant): HealthSample? = null
            override suspend fun nights(start: Instant, end: Instant) = emptyList<SleepNight>()
            override suspend fun log(entries: List<HealthLogEntry>, at: ZonedDateTime) { logged += entries.size }
        }
    }

    private fun request(id: String, operation: String, arguments: String, lease: String = "f97fec53be08407e8de651e57e9b1695", expires: Double = 1_796_780_254.5) =
        obj("""{"id":"$id","profile":"default","device_id":"tsukaima-test","operation":"$operation","arguments":$arguments,"status":"running","created_at":1796779954.5,"expires_at":$expires,"result":null,"lease":"$lease"}""")

    private val steps = """{"end":"2026-12-02T00:00:00+01:00","interval":"day","metrics":["steps"],"start":"2026-12-01T00:00:00+01:00"}"""
    private val weight = """{"date":"2026-12-09T02:33:35+01:00","entries":[{"metric":"weight","value":78.4}]}"""

    private class Rig(scope: TestScope, val api: Api = Api(), val store: Store = Store(), val health: Health = Health()) {
        val toasts = mutableListOf<String>()
        val logs = mutableListOf<String>()
        var locationGranted = true
        val locator = object : Locator {
            override suspend fun granted() = locationGranted
            override suspend fun current() = LocationFix(52.2297, 21.0122, 12.34, Instant.parse("2026-12-09T01:33:00Z"))
        }
        var now = 1_796_780_000_000L // 2026-12-09 02:33 in Warsaw
        var active = true
        val controller = DeviceController(
            api, store, listOf(HealthHandler(health), LocationHandler(locator)), scope.backgroundScope, deviceName = { "samsung SM-F971B" }, active = { active },
            toast = { toasts += it }, clock = { now }, zone = { ZoneId.of("Europe/Warsaw") }, logger = { m, _ -> logs += m },
        )
    }

    @Test
    fun turningHealthOnRegistersWhatHealthConnectGrants() = runTest {
        val rig = Rig(this)
        assertTrue(rig.controller.setEnabled(Capability.Health, true))
        val sent = rig.api.registrations.single()
        assertEquals("samsung SM-F971B", sent["name"]!!.jsonPrimitive.content)
        assertEquals(listOf("health.read", "health.write"), sent["grants"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(rig.store.state.token, sent["token"]!!.jsonPrimitive.content)
        val scope = sent["scope"]!!.jsonObject
        assertEquals(listOf("steps", "weight"), scope["health_metrics"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("weight"), scope["health_write_metrics"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(setOf("calendar_ids", "calendars", "health_metrics", "health_write_metrics", "contact_fields"), scope.keys)
        assertTrue(Capability.Health in rig.store.state.enabled && Capability.Health in rig.controller.state.value.enabled)
        assertEquals("Steps, Weight, log weight", rig.controller.state.value.shared[Capability.Health])

        // Off: Hermes is told the phone shares nothing.
        assertFalse(rig.controller.setEnabled(Capability.Health, false))
        assertEquals(0, rig.api.registrations.last()["grants"]!!.jsonArray.size)
        assertTrue(rig.store.state.enabled.isEmpty())
    }

    @Test
    fun healthStaysOffWithNothingGrantedOrNoPlugin() = runTest {
        val none = Rig(this, health = Health(read = emptySet(), write = emptySet()))
        assertFalse(none.controller.setEnabled(Capability.Health, true))
        assertEquals(0, none.api.registrations.size)
        assertEquals(listOf("Health: this phone shares nothing with Tsukaima yet"), none.toasts)

        val noPlugin = Rig(this, api = Api().apply { failRegister = java.io.IOException("HTTP 404") })
        assertFalse(noPlugin.controller.setEnabled(Capability.Health, true))
        assertEquals(listOf("This Hermes has no Hermes Mobile plugin"), noPlugin.toasts)
        assertTrue(noPlugin.store.state.enabled.isEmpty())
    }

    @Test
    fun aRequestWaitsOnACardAndAllowOnceAnswersIt() = runTest {
        val rig = Rig(this, store = Store(DeviceState("tsukaima-test", "t".repeat(48), enabled = setOf(Capability.Health))))
        rig.api.queue += request("r1", "health.summary", steps)
        rig.controller.start()
        runCurrent()
        val prompt = rig.controller.state.value.prompt!!
        assertEquals("Hermes wants your health data", prompt.title)
        assertEquals(listOf("Steps"), prompt.chips)
        assertEquals(0, rig.api.completed.size)
        // While a card is open nothing more is claimed.
        val claims = rig.api.claims
        advanceTimeBy(25_000)
        assertEquals(claims, rig.api.claims)

        rig.controller.answer(DeviceChoice.Once)
        runCurrent()
        assertNull(rig.controller.state.value.prompt)
        val (id, lease, result) = rig.api.completed.single()
        assertEquals("r1" to "f97fec53be08407e8de651e57e9b1695", id to lease)
        assertEquals("succeeded", result["status"]!!.jsonPrimitive.content)
        assertEquals(8123, result["data"]!!.jsonObject["metrics"]!!.jsonObject["steps"]!!.jsonObject["total"]!!.jsonPrimitive.content.toInt())
        assertTrue(result["observed_at"]!!.jsonPrimitive.content.startsWith("2026-12-09T"))

        // Once covers nothing later: the same request asks again.
        rig.api.queue += request("r2", "health.summary", steps)
        advanceTimeBy(3_000)
        assertEquals("r2", rig.controller.state.value.prompt!!.request.id)
    }

    @Test
    fun alwaysIsKeptAndAnswersTheNextRequestUnasked() = runTest {
        val rig = Rig(this, store = Store(DeviceState("tsukaima-test", "t".repeat(48), enabled = setOf(Capability.Health))))
        rig.api.queue += request("r1", "health.log", weight)
        rig.controller.start()
        runCurrent()
        assertEquals("Hermes wants to log health data", rig.controller.state.value.prompt!!.title)
        rig.controller.answer(DeviceChoice.Always)
        runCurrent()
        assertEquals(1, rig.health.logged)
        assertEquals(setOf("health.write:weight"), rig.store.state.always)
        assertEquals(setOf("health.write:weight"), rig.controller.state.value.always)

        rig.api.queue += request("r2", "health.log", weight)
        advanceTimeBy(3_000)
        assertNull("no card", rig.controller.state.value.prompt)
        assertEquals(listOf("r1", "r2"), rig.api.completed.map { it.first })
        assertEquals(2, rig.health.logged)

        // Reading is asked separately, and "Ask again" takes the grant back.
        rig.api.queue += request("r3", "health.summary", steps)
        advanceTimeBy(3_000)
        assertEquals("r3", rig.controller.state.value.prompt!!.request.id)
        rig.controller.answer(DeviceChoice.Deny)
        runCurrent()
        rig.controller.forget("health.write:weight")
        assertTrue(rig.store.state.always.isEmpty())
        rig.api.queue += request("r4", "health.log", weight)
        advanceTimeBy(3_000)
        assertEquals("r4", rig.controller.state.value.prompt!!.request.id)
    }

    @Test
    fun denyAndUnservableRequestsAnswerFailedAndNothingRuns() = runTest {
        val rig = Rig(this, store = Store(DeviceState("tsukaima-test", "t".repeat(48), enabled = setOf(Capability.Health))))
        rig.api.queue += request("r1", "health.log", weight)
        rig.controller.start()
        runCurrent()
        rig.controller.answer(DeviceChoice.Deny)
        runCurrent()
        val denied = rig.api.completed.single().third
        assertEquals("failed", denied["status"]!!.jsonPrimitive.content)
        assertEquals("The user declined this request on the phone.", denied["error"]!!.jsonPrimitive.content)
        assertEquals(0, rig.health.logged)

        // A capability that is switched off, and a category that is not shared: refused without a card.
        rig.api.queue += request("r2", "calendar.events", "{}")
        advanceTimeBy(3_000)
        rig.api.queue += request("r3", "health.summary", """{"start":"2026-12-01T00:00:00+01:00","end":"2026-12-02T00:00:00+01:00","metrics":["sleep"]}""")
        advanceTimeBy(3_000)
        assertNull(rig.controller.state.value.prompt)
        assertEquals(listOf("failed", "failed", "failed"), rig.api.completed.map { it.third["status"]!!.jsonPrimitive.content })
        assertTrue(rig.api.completed[1].third["error"]!!.jsonPrimitive.content.contains("calendar.events"))
    }

    @Test
    fun capabilitiesRegisterTogetherAndEachAnswersItsOwnRequests() = runTest {
        val rig = Rig(this)
        assertTrue(rig.controller.setEnabled(Capability.Health, true))
        assertTrue(rig.controller.setEnabled(Capability.Location, true))
        val sent = rig.api.registrations.last()
        assertEquals(listOf("health.read", "health.write", "location.read"), sent["grants"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(setOf(Capability.Health, Capability.Location), rig.store.state.enabled)

        rig.api.queue += request("r1", "location.current", "{}")
        rig.controller.start()
        runCurrent()
        val prompt = rig.controller.state.value.prompt!!
        assertEquals(Capability.Location, prompt.capability)
        assertEquals("Hermes wants your location", prompt.title)
        rig.controller.answer(DeviceChoice.Session)
        runCurrent()
        val data = rig.api.completed.single().third["data"]!!.jsonObject
        assertEquals("52.2297", data["latitude"]!!.jsonPrimitive.content)
        assertEquals("12.3", data["accuracy_m"]!!.jsonPrimitive.content)
        assertEquals("2026-12-09T02:33:00+01:00", data["timestamp"]!!.jsonPrimitive.content)
        // Allowed for this session: the next one goes through unasked; "session" is not kept on the phone.
        rig.api.queue += request("r2", "location.current", "{}")
        advanceTimeBy(3_000)
        assertNull(rig.controller.state.value.prompt)
        assertEquals(2, rig.api.completed.size)
        assertTrue(rig.store.state.always.isEmpty())

        // Switched off: Hermes is told, and a request still in flight is refused.
        assertFalse(rig.controller.setEnabled(Capability.Location, false))
        assertEquals(listOf("health.read", "health.write"), rig.api.registrations.last()["grants"]!!.jsonArray.map { it.jsonPrimitive.content })
        rig.api.queue += request("r3", "location.current", "{}")
        advanceTimeBy(3_000)
        assertEquals("failed", rig.api.completed.last().third["status"]!!.jsonPrimitive.content)

        // A switch whose Android permission is missing stays off.
        rig.locationGranted = false
        assertFalse(rig.controller.setEnabled(Capability.Location, true))
        assertEquals("Location: this phone shares nothing with Tsukaima yet", rig.toasts.last())
    }

    @Test
    fun aLateAnswerIsPostedUnderAFreshLease() = runTest {
        val rig = Rig(this, store = Store(DeviceState("tsukaima-test", "t".repeat(48), enabled = setOf(Capability.Health))))
        rig.api.queue += request("r1", "health.summary", steps, lease = "a".repeat(32))
        rig.controller.start()
        runCurrent()
        // The user answers a minute later: the 35 s lease is gone, the plugin hands the request out again.
        rig.now += 60_000
        rig.api.queue += request("r1", "health.summary", steps, lease = "b".repeat(32))
        rig.controller.answer(DeviceChoice.Once)
        runCurrent()
        assertEquals("r1" to "b".repeat(32), rig.api.completed.single().let { it.first to it.second })
    }

    @Test
    fun anAnswerPastTheRequestsExpiryIsDroppedWithAToast() = runTest {
        val rig = Rig(this, store = Store(DeviceState("tsukaima-test", "t".repeat(48), enabled = setOf(Capability.Health))))
        rig.api.queue += request("r1", "health.summary", steps)
        rig.controller.start()
        runCurrent()
        assertEquals("r1", rig.controller.state.value.prompt!!.request.id)
        // Past expires_at (1_796_780_254.5) plus the 35 s lease: the plugin no longer hands the request out.
        rig.now = 1_796_780_290_000L
        rig.controller.answer(DeviceChoice.Once)
        runCurrent()
        assertEquals("Hermes stopped waiting for the phone", rig.toasts.last())
        assertTrue(rig.api.completed.isEmpty())
    }

    @Test
    fun aLateAnswersReclaimGivesTheOtherWaitingRequestsTheirNewLeases() = runTest {
        val rig = Rig(this, store = Store(DeviceState("tsukaima-test", "t".repeat(48), enabled = setOf(Capability.Health), always = setOf("health.write:weight"))))
        // One claim hands out a card (r1) and a write the user always allows (r2) behind it.
        rig.api.batches += listOf(request("r1", "health.summary", steps, lease = "a".repeat(32)), request("r2", "health.log", weight, lease = "b".repeat(32)))
        rig.controller.start()
        runCurrent()
        assertEquals("r1", rig.controller.state.value.prompt!!.request.id)
        // Answered 40 s later: both leases lapsed, and the re-claim hands both out anew.
        rig.now += 40_000
        rig.api.batches += listOf(request("r1", "health.summary", steps, lease = "c".repeat(32)), request("r2", "health.log", weight, lease = "d".repeat(32)))
        rig.controller.answer(DeviceChoice.Once)
        runCurrent()
        assertEquals(listOf("r1" to "c".repeat(32), "r2" to "d".repeat(32)), rig.api.completed.map { it.first to it.second })
        assertEquals(1, rig.health.logged)
        assertTrue(rig.toasts.isEmpty())
    }

    @Test
    fun aWriteHermesGaveUpOnDoesNotRunAndItsCardMakesWayForNewRequests() = runTest {
        val rig = Rig(this, store = Store(DeviceState("tsukaima-test", "t".repeat(48), enabled = setOf(Capability.Health))))
        rig.api.queue += request("r1", "health.log", weight)
        rig.controller.start()
        runCurrent()
        // Past expires_at (1_796_780_254.5) with the lease lapsed: tapping Allow writes nothing and posts nothing.
        rig.now = 1_796_780_260_000L
        val claims = rig.api.claims
        rig.controller.answer(DeviceChoice.Once)
        runCurrent()
        assertEquals(0, rig.health.logged)
        assertTrue(rig.api.completed.isEmpty())
        assertEquals(claims, rig.api.claims)
        assertEquals("Hermes stopped waiting for the phone", rig.toasts.last())

        // A card left open past the deadline and the last lease goes by itself, and the next request is claimed.
        rig.api.queue += request("r2", "health.log", weight, expires = 1_796_780_600.0)
        advanceTimeBy(20_000)
        assertEquals("r2", rig.controller.state.value.prompt!!.request.id)
        rig.now = 1_796_780_640_000L
        rig.api.queue += request("r3", "health.summary", steps, expires = 1_796_780_900.0)
        advanceTimeBy(25_000)
        assertEquals("r3", rig.controller.state.value.prompt!!.request.id)
        assertEquals(0, rig.health.logged)
    }

    @Test
    fun aFailedResultPostIsRetriedUnderTheSameLeaseWithTheSameAnswer() = runTest {
        val rig = Rig(this, store = Store(DeviceState("tsukaima-test", "t".repeat(48), enabled = setOf(Capability.Health))))
        rig.api.queue += request("r1", "health.log", weight, lease = "a".repeat(32))
        rig.controller.start()
        runCurrent()
        rig.api.failComplete = 1
        rig.controller.answer(DeviceChoice.Once)
        runCurrent()
        advanceTimeBy(2_500)
        assertEquals(1, rig.health.logged)
        val (id, lease, result) = rig.api.completed.single()
        assertEquals("r1" to "a".repeat(32), id to lease)
        assertEquals(rig.api.failedPosts.single(), lease to result)
        assertTrue(rig.toasts.isEmpty())
    }

    @Test
    fun anAnswerHermesNeverGotIsPostedWhenTheRequestComesBackAndTheWriteDoesNotRunAgain() = runTest {
        val rig = Rig(this, store = Store(DeviceState("tsukaima-test", "t".repeat(48), enabled = setOf(Capability.Health))))
        rig.api.queue += request("r1", "health.log", weight, lease = "a".repeat(32))
        rig.controller.start()
        runCurrent()
        // Every post of this round fails: the weight is logged, Hermes hears nothing.
        rig.api.failComplete = 3
        rig.controller.answer(DeviceChoice.Once)
        runCurrent()
        advanceTimeBy(5_000)
        assertEquals(1, rig.health.logged)
        assertTrue(rig.api.completed.isEmpty())
        assertEquals("Couldn’t send the phone’s answer to Hermes", rig.toasts.last())

        // The lease lapses and the plugin hands the request out again: the kept answer goes, with no card and no rerun.
        rig.now += 40_000
        rig.api.queue += request("r1", "health.log", weight, lease = "b".repeat(32))
        advanceTimeBy(3_000)
        assertNull(rig.controller.state.value.prompt)
        assertEquals(1, rig.health.logged)
        val (id, lease, result) = rig.api.completed.single()
        assertEquals("r1" to "b".repeat(32), id to lease)
        assertEquals(rig.api.failedPosts.first().second, result)
    }

    @Test
    fun aServerOrProfileChangeRegistersAgainOnlyWithPhoneAccessOn() = runTest {
        val on = Rig(this, store = Store(DeviceState("tsukaima-test", "t".repeat(48), enabled = setOf(Capability.Health))))
        on.controller.registerAgain()
        runCurrent()
        assertEquals(listOf("health.read", "health.write"), on.api.registrations.single()["grants"]!!.jsonArray.map { it.jsonPrimitive.content })

        val off = Rig(this)
        off.controller.registerAgain()
        runCurrent()
        assertTrue(off.api.registrations.isEmpty())
    }

    @Test
    fun signingOutClearsTheSwitchesAndEveryGrant() = runTest {
        val rig = Rig(this, store = Store(DeviceState("tsukaima-test", "t".repeat(48), enabled = setOf(Capability.Health), always = setOf("health.write:weight"))))
        rig.api.queue += request("r1", "health.summary", steps)
        rig.controller.start()
        runCurrent()
        rig.controller.answer(DeviceChoice.Session)
        runCurrent()
        assertEquals(1, rig.api.completed.size)

        rig.controller.signedOut()
        runCurrent()
        assertTrue(rig.store.state.enabled.isEmpty() && rig.store.state.always.isEmpty())
        assertEquals("tsukaima-test", rig.store.state.deviceId)
        assertEquals(DeviceUiState(), rig.controller.state.value)

        // Turned on again for the next account: neither the session grant nor Always answers unasked.
        assertTrue(rig.controller.setEnabled(Capability.Health, true))
        rig.api.queue += request("r2", "health.summary", steps)
        advanceTimeBy(3_000)
        assertEquals("r2", rig.controller.state.value.prompt!!.request.id)
        rig.controller.answer(DeviceChoice.Deny)
        rig.api.queue += request("r3", "health.log", weight)
        advanceTimeBy(3_000)
        assertEquals("r3", rig.controller.state.value.prompt!!.request.id)
        assertEquals(0, rig.health.logged)
    }

    @Test
    fun aboutToSignOutTheOldHermesHearsPhoneAccessIsOffAndThePhoneKeepsItsIdentity() = runTest {
        val rig = Rig(this, store = Store(DeviceState("tsukaima-test", "t".repeat(48), enabled = setOf(Capability.Health), always = setOf("health.write:weight"))))
        rig.controller.signingOut()
        // The registration the last switch going off sends: nothing shared, the same token.
        val sent = rig.api.registrations.single()
        assertEquals(0, sent["grants"]!!.jsonArray.size)
        assertEquals("t".repeat(48), sent["token"]!!.jsonPrimitive.content)
        assertEquals(DeviceState("tsukaima-test", "t".repeat(48), enabled = setOf(Capability.Health), always = setOf("health.write:weight")), rig.store.state)

        // Already off: nothing to tell.
        val off = Rig(this)
        off.controller.signingOut()
        assertTrue(off.api.registrations.isEmpty())
    }

    @Test
    fun aFailedClaimIsLoggedAndPollingGoesOn() = runTest {
        val rig = Rig(this, store = Store(DeviceState("tsukaima-test", "t".repeat(48), enabled = setOf(Capability.Health))))
        rig.api.failClaim = java.io.IOException("connection reset")
        rig.controller.start()
        advanceTimeBy(45_000)
        assertTrue(rig.logs.contains("phone access: claim failed"))
        assertTrue("still polling after a failure", rig.api.claims >= 2)
    }

    @Test
    fun aFailedStartUpRegistrationIsLoggedAndClaimingStillRuns() = runTest {
        val rig = Rig(this, store = Store(DeviceState("tsukaima-test", "t".repeat(48), enabled = setOf(Capability.Health))))
        rig.api.failRegister = java.io.IOException("HTTP 502")
        rig.controller.start()
        runCurrent()
        assertTrue(rig.logs.contains("phone access: register failed"))
        assertTrue(rig.api.claims >= 1)
    }

    @Test
    fun switchingOffHoldsWhenSettingsIsLeftDuringTheRegisterCall() = runTest {
        val rig = Rig(this, store = Store(DeviceState("tsukaima-test", "t".repeat(48), enabled = setOf(Capability.Health, Capability.Location))))
        rig.api.registerGate = CompletableDeferred()
        // The Settings screen's scope: the user flips Location off and presses Back before Hermes answers.
        val settings = launch { rig.controller.setEnabled(Capability.Location, false) }
        runCurrent()
        settings.cancel()
        runCurrent()
        assertEquals(setOf(Capability.Health), rig.store.state.enabled)
        assertEquals(setOf(Capability.Health), rig.controller.state.value.enabled)
    }

    @Test
    fun nothingIsClaimedWhileTheAppIsAwayOrHealthIsOff() = runTest {
        val away = Rig(this, store = Store(DeviceState("tsukaima-test", "t".repeat(48), enabled = setOf(Capability.Health))))
        away.active = false
        away.controller.start()
        advanceTimeBy(60_000)
        assertEquals(0, away.api.claims)
        away.active = true
        away.controller.poke()
        runCurrent()
        assertTrue("claimed once the app is back", away.api.claims >= 1)

        val off = Rig(this)
        off.controller.start()
        off.controller.poke()
        advanceTimeBy(60_000)
        assertEquals(0, off.api.claims)
    }
}
