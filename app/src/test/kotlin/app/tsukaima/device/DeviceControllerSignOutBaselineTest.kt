package app.tsukaima.device

import app.tsukaima.data.api.HermesJson
import app.tsukaima.domain.device.Capability
import app.tsukaima.domain.device.DeviceHandler
import app.tsukaima.domain.device.DevicePrompt
import app.tsukaima.domain.device.DeviceRequest
import app.tsukaima.domain.device.Shared
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Phone access across a sign-out, as it must stay once sign-out also tells the old Hermes that phone access is off
 * (D22: the same registration the switches send when the last one is turned off, best-effort, before the credentials
 * go):
 *
 * - [DeviceController.signedOut] keeps this phone's device id and pairing token, and drops the switches and the
 *   Always grants, saved and shown;
 * - the next account registers and claims under that same device id and token once a switch is turned on again, and
 *   nothing is claimed before that;
 * - turning the last switch off registers the phone with no grants and every scope list empty, under the same device
 *   id and token: the call D22 reuses.
 *
 * Whether sign-out itself calls Hermes is what D22 changes, so no test here counts the registrations a sign-out makes;
 * each only checks that every call went out under the phone's one device id and token.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DeviceControllerSignOutBaselineTest {
    /** The plugin's device routes: records who each call was made as; claims hand out nothing. */
    private class Api : DeviceApi {
        val registrations = mutableListOf<Pair<String, JsonObject>>()
        val claims = mutableListOf<Pair<String, String>>()

        override suspend fun register(deviceId: String, registration: JsonObject) {
            registrations += deviceId to registration
        }

        override suspend fun claim(deviceId: String, token: String): List<JsonObject> {
            claims += deviceId to token
            return emptyList()
        }

        override suspend fun complete(deviceId: String, token: String, requestId: String, lease: String, result: JsonObject) = Unit
    }

    /** Keeps every state saved, in order. */
    private class Store(var state: DeviceState) : DeviceStore {
        val saves = mutableListOf<DeviceState>()
        override fun load() = state
        override fun save(state: DeviceState) {
            saves += state
            this.state = state
        }
    }

    /** A capability that serves every `<prefix>.*` operation and shares `<prefix>.read`. */
    private class Fake(override val capability: Capability, private val prefix: String) : DeviceHandler {
        override fun handles(operation: String) = operation.startsWith("$prefix.")

        override suspend fun shared() = Shared(grants = setOf("$prefix.read"), summary = "everything $prefix")

        override suspend fun prompt(request: DeviceRequest, now: ZonedDateTime) = DevicePrompt(
            request, title = "Hermes wants $prefix", tool = "mobile_$prefix", chips = listOf(prefix), facts = emptyList(),
            keys = setOf("$prefix.read:${request.operation}"), capability = capability,
        )

        override suspend fun run(request: DeviceRequest, now: ZonedDateTime): JsonObject = buildJsonObject { put("answered", request.id) }
    }

    private class Rig(scope: TestScope, state: DeviceState) {
        val api = Api()
        val store = Store(state)
        val controller = DeviceController(
            api = api, store = store,
            handlers = listOf(Fake(Capability.Health, "health"), Fake(Capability.Location, "location")),
            scope = scope.backgroundScope, deviceName = { "Pixel 9" }, active = { true },
            clock = { 1_796_780_000_000L }, zone = { ZoneId.of("Europe/Warsaw") },
        )
    }

    private fun Rig.assertEveryCallWasMadeAsThisPhone() {
        assertTrue(api.registrations.all { (id, body) -> id == ID && body["token"]!!.jsonPrimitive.content == TOKEN })
        assertTrue(api.claims.all { it == ID to TOKEN })
        assertTrue(store.saves.all { it.deviceId == ID && it.token == TOKEN })
    }

    @Test
    fun signingOutKeepsTheDeviceIdAndTokenAndDropsTheSwitchesAndTheAlwaysGrants() = runTest {
        val rig = Rig(
            this,
            DeviceState(ID, TOKEN, enabled = setOf(Capability.Health, Capability.Location), always = setOf("health.read:health.summary")),
        )
        rig.controller.signedOut()
        runCurrent()
        assertEquals(DeviceState(ID, TOKEN), rig.store.state)
        assertEquals(DeviceUiState(), rig.controller.state.value)
        assertTrue(rig.store.saves.isNotEmpty())
        rig.assertEveryCallWasMadeAsThisPhone()
    }

    @Test
    fun signingOutWithPhoneAccessOffKeepsTheDeviceIdAndTokenToo() = runTest {
        val rig = Rig(this, DeviceState(ID, TOKEN))
        rig.controller.signedOut()
        runCurrent()
        assertEquals(DeviceState(ID, TOKEN), rig.store.state)
        rig.assertEveryCallWasMadeAsThisPhone()
    }

    @Test
    fun afterASignOutNothingIsClaimedUntilASwitchIsOnAgainAndThenUnderTheSameDeviceIdAndToken() = runTest {
        val rig = Rig(this, DeviceState(ID, TOKEN, enabled = setOf(Capability.Health)))
        rig.controller.signedOut()
        runCurrent()
        rig.controller.start()
        advanceTimeBy(60_000)
        assertTrue("claimed with every switch off", rig.api.claims.isEmpty())

        assertTrue(rig.controller.setEnabled(Capability.Health, true))
        val registration = rig.api.registrations.last()
        assertEquals(ID, registration.first)
        assertEquals(TOKEN, registration.second["token"]!!.jsonPrimitive.content)
        assertEquals(HermesJson.parseToJsonElement("""["health.read"]"""), registration.second["grants"])
        advanceTimeBy(25_000)
        assertTrue("claims again once a switch is on", rig.api.claims.isNotEmpty())
        assertEquals(DeviceState(ID, TOKEN, enabled = setOf(Capability.Health)), rig.store.state)
        rig.assertEveryCallWasMadeAsThisPhone()
    }

    @Test
    fun turningTheLastSwitchOffRegistersNoGrantsAndEmptyScopesUnderTheSameDeviceIdAndToken() = runTest {
        val rig = Rig(this, DeviceState(ID, TOKEN, enabled = setOf(Capability.Health)))
        assertFalse(rig.controller.setEnabled(Capability.Health, false))
        val (id, body) = rig.api.registrations.single()
        assertEquals(ID, id)
        assertEquals(
            HermesJson.parseToJsonElement(
                """{"name":"Pixel 9","grants":[],"token":"$TOKEN","scope":{"calendar_ids":[],"calendars":[],"health_metrics":[],"health_write_metrics":[],"contact_fields":[]},"features":[]}""",
            ).jsonObject,
            body,
        )
        assertEquals(DeviceState(ID, TOKEN), rig.store.state)
        assertEquals(emptySet<Capability>(), rig.controller.state.value.enabled)
        assertEquals(emptyMap<Capability, String>(), rig.controller.state.value.shared)
    }

    private companion object {
        const val ID = "tsukaima-test"
        val TOKEN = "t".repeat(48)
    }
}
