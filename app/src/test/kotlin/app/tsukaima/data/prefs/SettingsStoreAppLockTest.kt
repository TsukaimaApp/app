package app.tsukaima.data.prefs

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The app lock, offline-send delay and model provider through a real DataStore: a key written under one name and
 * read under another would fall back to the default after a restart (the app lock silently off), which the
 * all-fields round trip in [SettingsStoreTest] cannot see because it leaves these four at their defaults.
 */
class SettingsStoreAppLockTest {
    @get:Rule
    val tempDir = TemporaryFolder()

    private fun TestScope.store(): SettingsStore = SettingsStore(
        PreferenceDataStoreFactory.create(
            scope = backgroundScope,
            produceFile = { File(tempDir.root, "settings.preferences_pb") },
        ),
    )

    @Test
    fun appLockAndOfflineSendDefaultAndRoundTrip() = runTest {
        val store = store()
        val defaults = store.settings.first()
        assertFalse(defaults.appLock)
        assertEquals(60, defaults.appLockAfterSeconds)
        assertEquals(10, defaults.offlineSendMinutes)
        assertNull(defaults.modelProvider)

        store.update { it.copy(appLock = true, appLockAfterSeconds = 300, offlineSendMinutes = 0, model = "m", modelProvider = "anthropic") }
        val s = store.settings.first()
        assertTrue(s.appLock)
        assertEquals(300, s.appLockAfterSeconds)
        assertEquals(0, s.offlineSendMinutes)
        assertEquals("m", s.model)
        assertEquals("anthropic", s.modelProvider)
    }

    @Test
    fun modelProviderClearsWhileTheLockDelayAndOfflineSendStay() = runTest {
        val store = store()
        store.update { it.copy(appLock = true, appLockAfterSeconds = 300, offlineSendMinutes = 0, model = "m", modelProvider = "anthropic") }
        store.update { it.copy(modelProvider = null, appLock = false) }
        val s = store.settings.first()
        assertNull(s.modelProvider)
        assertFalse(s.appLock)
        assertEquals("m", s.model)
        assertEquals(300, s.appLockAfterSeconds)
        assertEquals(0, s.offlineSendMinutes)
    }
}
