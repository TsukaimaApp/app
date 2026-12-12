package app.tsukaima.device

import android.app.Application
import android.content.Context
import app.tsukaima.domain.device.Capability
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [PrefsDeviceStore] holds the phone's identity with Hermes (device id and token) and the capability switches. A lost
 * id or token would register the phone again as a new device, and a broken migration of the first build's `health`
 * switch would turn phone access off after an update, so these tests pin what is read back from the preferences.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PrefsDeviceStoreTest {
    private val ctx: Application = RuntimeEnvironment.getApplication()
    private val prefs get() = ctx.getSharedPreferences("device_access", Context.MODE_PRIVATE)

    @Before
    fun clear() {
        prefs.edit().clear().commit()
    }

    @Test
    fun `empty preferences give a fresh id and token that are read back unchanged`() {
        val first = PrefsDeviceStore(ctx).load()
        assertTrue(first.deviceId, Regex("^tsukaima-[0-9a-f]{16}$").matches(first.deviceId))
        assertTrue(first.token, Regex("^[0-9a-f]{48}$").matches(first.token))
        assertEquals(emptySet<Capability>(), first.enabled)
        val second = PrefsDeviceStore(ctx).load()
        assertEquals(first.deviceId, second.deviceId)
        assertEquals(first.token, second.token)
    }

    @Test
    fun `a missing token gives a fresh id and token`() {
        prefs.edit().putString("device_id", "d").commit()
        val state = PrefsDeviceStore(ctx).load()
        assertNotEquals("d", state.deviceId)
        assertTrue(Regex("^[0-9a-f]{48}$").matches(state.token))
    }

    @Test
    fun `the first build's health switch becomes the Health capability and is removed on save`() {
        prefs.edit().putString("device_id", "d").putString("token", "t").putBoolean("health", true).commit()
        val store = PrefsDeviceStore(ctx)
        val state = store.load()
        assertEquals("d", state.deviceId)
        assertEquals("t", state.token)
        assertEquals(setOf(Capability.Health), state.enabled)
        store.save(state)
        assertFalse(prefs.contains("health"))
        assertEquals(setOf(Capability.Health), PrefsDeviceStore(ctx).load().enabled)
    }

    @Test
    fun `a saved capability set wins over the first build's health switch`() {
        prefs.edit().putString("device_id", "d").putString("token", "t").putBoolean("health", true)
            .putStringSet("enabled", emptySet()).commit()
        assertEquals(emptySet<Capability>(), PrefsDeviceStore(ctx).load().enabled)
    }

    @Test
    fun `unknown capability names are dropped`() {
        prefs.edit().putString("device_id", "d").putString("token", "t").putStringSet("enabled", setOf("Health", "Bogus")).commit()
        assertEquals(setOf(Capability.Health), PrefsDeviceStore(ctx).load().enabled)
    }

    @Test
    fun `a saved state is read back whole`() {
        val state = DeviceState("d", "t", setOf(Capability.Calendar, Capability.Alarms), setOf("health.read:steps"))
        PrefsDeviceStore(ctx).save(state)
        assertEquals(state, PrefsDeviceStore(ctx).load())
    }
}
