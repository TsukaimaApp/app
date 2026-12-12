package app.tsukaima.device

import app.tsukaima.data.api.HermesJson
import app.tsukaima.domain.device.Capability
import app.tsukaima.domain.device.DeviceChoice
import app.tsukaima.domain.device.DeviceHandler
import app.tsukaima.domain.device.DevicePrompt
import app.tsukaima.domain.device.DeviceRefusal
import app.tsukaima.domain.device.DeviceRequest
import app.tsukaima.domain.device.Shared
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * The phone access paths that must keep working while the claim lease, expiry and re-registration fixes (pa:1, pa:2,
 * pa:4) land: one claimed request waits on a card and a quick answer is posted under the lease it was claimed with, a
 * refusal is posted rather than dropped, and switching a capability off holds even when Hermes cannot be told.
 *
 * Every answer here comes well inside both the 35 s lease and the request's five minutes, so none of these tests
 * depends on how stale leases or expired cards are handled.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DeviceControllerBaselineTest {
    /** The plugin's device routes: each claim hands out the next queued batch, or nothing. */
    private class Api : DeviceApi {
        val registrations = mutableListOf<JsonObject>()
        val batches = ArrayDeque<List<JsonObject>>()
        val completed = mutableListOf<Triple<String, String, JsonObject>>()
        var claims = 0
        var failRegister: Exception? = null

        override suspend fun register(deviceId: String, registration: JsonObject) {
            failRegister?.let { throw it }
            registrations += registration
        }

        override suspend fun claim(deviceId: String, token: String): List<JsonObject> {
            claims++
            return batches.removeFirstOrNull().orEmpty()
        }

        override suspend fun complete(deviceId: String, token: String, requestId: String, lease: String, result: JsonObject) {
            completed += Triple(requestId, lease, result)
        }
    }

    private class Store(var state: DeviceState) : DeviceStore {
        override fun load() = state
        override fun save(state: DeviceState) { this.state = state }
    }

    /**
     * A capability that serves every `<prefix>.*` operation: its card asks for one key per operation, and it records
     * what it ran. With [refuse] set it refuses every request before a card is shown.
     */
    private class Fake(override val capability: Capability, private val prefix: String) : DeviceHandler {
        val runs = mutableListOf<String>()
        var refuse: String? = null

        override fun handles(operation: String) = operation.startsWith("$prefix.")

        override suspend fun shared() = Shared(grants = setOf("$prefix.read"), summary = "everything $prefix")

        override suspend fun prompt(request: DeviceRequest, now: ZonedDateTime): DevicePrompt {
            refuse?.let { throw DeviceRefusal(it) }
            return DevicePrompt(
                request, title = "Hermes wants $prefix", tool = "mobile_$prefix", chips = listOf(prefix), facts = emptyList(),
                keys = setOf("$prefix.read:${request.operation}"), capability = capability,
            )
        }

        override suspend fun run(request: DeviceRequest, now: ZonedDateTime): JsonObject {
            runs += request.id
            return buildJsonObject { put("answered", request.id) }
        }
    }

    private class Rig(scope: TestScope, enabled: Set<Capability>) {
        val api = Api()
        val store = Store(DeviceState("tsukaima-test", "t".repeat(48), enabled = enabled))
        val health = Fake(Capability.Health, "health")
        val location = Fake(Capability.Location, "location")
        val toasts = mutableListOf<String>()

        /** 2026-12-09 02:33:20 UTC; every request below expires at 02:37:34.5, a good four minutes later. */
        var now = 1_796_780_000_000L
        val controller = DeviceController(
            api = api, store = store, handlers = listOf(health, location), scope = scope.backgroundScope,
            deviceName = { "Pixel 9" }, active = { true }, toast = { toasts += it }, clock = { now },
            zone = { ZoneId.of("Europe/Warsaw") },
        )
    }

    private fun request(id: String, operation: String, lease: String) = HermesJson.parseToJsonElement(
        """{"id":"$id","profile":"default","device_id":"tsukaima-test","operation":"$operation","arguments":{},"status":"running","created_at":1796779954.5,"expires_at":1796780254.5,"result":null,"lease":"$lease"}""",
    ).jsonObject

    private val Triple<String, String, JsonObject>.status get() = third["status"]!!.jsonPrimitive.content
    private val Triple<String, String, JsonObject>.error get() = third["error"]!!.jsonPrimitive.content

    @Test
    fun aSingleClaimedRequestWaitsOnACardAndOnceIsPostedUnderTheLeaseItWasClaimedWith() = runTest {
        val rig = Rig(this, enabled = setOf(Capability.Health))
        rig.api.batches += listOf(request("r1", "health.read", lease = "a".repeat(32)))
        rig.controller.start()
        runCurrent()

        val prompt = rig.controller.state.value.prompt!!
        assertEquals("r1", prompt.request.id)
        assertEquals(Capability.Health, prompt.capability)
        assertEquals(1, rig.api.claims)
        assertTrue("nothing is posted or run before the user answers", rig.api.completed.isEmpty() && rig.health.runs.isEmpty())

        // The user answers ten seconds later: well inside the 35 s lease, so the request is not claimed again.
        rig.now += 10_000
        rig.controller.answer(DeviceChoice.Once)
        runCurrent()

        assertNull(rig.controller.state.value.prompt)
        assertEquals(listOf("r1"), rig.health.runs)
        val posted = rig.api.completed.single()
        assertEquals("r1" to "a".repeat(32), posted.first to posted.second)
        assertEquals("succeeded", posted.status)
        assertEquals("r1", posted.third["data"]!!.jsonObject["answered"]!!.jsonPrimitive.content)
        assertEquals("no reclaim for an answer inside the lease", 1, rig.api.claims)
        assertTrue(rig.toasts.isEmpty())

        // Once covers only that request: the next one of the same kind asks again.
        rig.api.batches += listOf(request("r2", "health.read", lease = "b".repeat(32)))
        advanceTimeBy(3_000)
        assertEquals("r2", rig.controller.state.value.prompt!!.request.id)
        assertEquals(1, rig.api.completed.size)
    }

    @Test
    fun aRequestTheHandlerRefusesIsPostedAsFailedUnderItsLeaseWithoutACard() = runTest {
        val rig = Rig(this, enabled = setOf(Capability.Health))
        rig.health.refuse = "this phone keeps no such data"
        rig.api.batches += listOf(request("r1", "health.read", lease = "c".repeat(32)))
        rig.controller.start()
        runCurrent()

        assertNull("a refusal never shows a card", rig.controller.state.value.prompt)
        assertTrue(rig.health.runs.isEmpty())
        val posted = rig.api.completed.single()
        assertEquals("r1" to "c".repeat(32), posted.first to posted.second)
        assertEquals("failed", posted.status)
        assertEquals("this phone keeps no such data", posted.error)
    }

    @Test
    fun aRequestForACapabilityThatIsOffIsRefusedWithoutACard() = runTest {
        val rig = Rig(this, enabled = setOf(Capability.Health))
        rig.api.batches += listOf(request("r1", "location.current", lease = "d".repeat(32)))
        rig.controller.start()
        runCurrent()

        assertNull(rig.controller.state.value.prompt)
        assertTrue(rig.location.runs.isEmpty())
        val posted = rig.api.completed.single()
        assertEquals("r1" to "d".repeat(32), posted.first to posted.second)
        assertEquals("failed", posted.status)
        assertTrue(posted.error, posted.error.contains("location.current"))
    }

    @Test
    fun denyPostsTheDeclineUnderTheRequestsLeaseAndRunsNothing() = runTest {
        val rig = Rig(this, enabled = setOf(Capability.Health))
        rig.api.batches += listOf(request("r1", "health.write", lease = "e".repeat(32)))
        rig.controller.start()
        runCurrent()
        assertEquals("r1", rig.controller.state.value.prompt!!.request.id)

        rig.now += 5_000
        rig.controller.answer(DeviceChoice.Deny)
        runCurrent()

        assertNull(rig.controller.state.value.prompt)
        assertTrue(rig.health.runs.isEmpty())
        val posted = rig.api.completed.single()
        assertEquals("r1" to "e".repeat(32), posted.first to posted.second)
        assertEquals("failed", posted.status)
        assertEquals("The user declined this request on the phone.", posted.error)
    }

    @Test
    fun switchingOffStaysAppliedWhenHermesCannotBeToldAndNothingIsClaimedAfterwards() = runTest {
        val rig = Rig(this, enabled = setOf(Capability.Health))
        rig.api.failRegister = java.io.IOException("HTTP 502")

        assertFalse(rig.controller.setEnabled(Capability.Health, false))
        assertTrue(rig.store.state.enabled.isEmpty())
        assertTrue(rig.controller.state.value.enabled.isEmpty())

        rig.api.batches += listOf(request("r1", "health.read", lease = "f".repeat(32)))
        rig.controller.start()
        advanceTimeBy(60_000)
        assertEquals("nothing is switched on, so nothing is claimed", 0, rig.api.claims)
        assertTrue(rig.api.completed.isEmpty() && rig.health.runs.isEmpty())
    }

    @Test
    fun switchingOffClosesItsOpenCardAndLaterRequestsForItAreRefused() = runTest {
        val rig = Rig(this, enabled = setOf(Capability.Health, Capability.Location))
        rig.api.batches += listOf(request("r1", "location.current", lease = "g".repeat(32)))
        rig.controller.start()
        runCurrent()
        assertEquals(Capability.Location, rig.controller.state.value.prompt!!.capability)

        assertFalse(rig.controller.setEnabled(Capability.Location, false))
        runCurrent()
        assertNull("the card of a capability switched off goes away", rig.controller.state.value.prompt)
        assertEquals(setOf(Capability.Health), rig.store.state.enabled)
        assertEquals(setOf(Capability.Health), rig.controller.state.value.enabled)
        assertEquals(listOf("health.read"), rig.api.registrations.last()["grants"]!!.jsonArray.map { it.jsonPrimitive.content })

        // An answer arriving after the card closed does nothing, and the location request never runs.
        rig.controller.answer(DeviceChoice.Once)
        runCurrent()
        assertTrue(rig.location.runs.isEmpty())

        // Off holds for what Hermes still queues: refused without a card.
        rig.api.batches += listOf(request("r2", "location.current", lease = "h".repeat(32)))
        advanceTimeBy(3_000)
        assertNull(rig.controller.state.value.prompt)
        assertTrue(rig.location.runs.isEmpty())
        val posted = rig.api.completed.last()
        assertEquals("r2" to "h".repeat(32), posted.first to posted.second)
        assertEquals("failed", posted.status)
    }
}
