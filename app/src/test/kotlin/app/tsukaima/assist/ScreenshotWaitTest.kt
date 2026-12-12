package app.tsukaima.assist

import app.tsukaima.data.prefs.Settings
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ScreenshotWaitTest {
    @Test
    fun theSheetWaitsOnlyWhenReadingIsOnAndAndroidOffersAScreenshot() {
        assertTrue(TsukaimaVoiceSession.waitsForScreenshot(readScreen = true, offered = true))
        assertFalse(TsukaimaVoiceSession.waitsForScreenshot(readScreen = true, offered = false))
        assertFalse(TsukaimaVoiceSession.waitsForScreenshot(readScreen = false, offered = true))
        assertFalse(TsukaimaVoiceSession.waitsForScreenshot(readScreen = false, offered = false))
    }

    @Test
    fun settingsNotLoadedYetOnAColdProcessStillWaitForAnOfferedScreenshot() {
        assertTrue(TsukaimaVoiceSession.waitsForScreenshot(readScreen = null, offered = true))
        assertFalse(TsukaimaVoiceSession.waitsForScreenshot(readScreen = null, offered = false))
    }

    @Test
    fun aScreenshotThatArrivesBeforeTheSettingsWaitsForThemAndFollowsReadTheScreen() = runTest {
        val settings = MutableStateFlow<Settings?>(null)
        val on = async { TsukaimaVoiceSession.awaitReadScreen(settings) }
        runCurrent()
        assertFalse(on.isCompleted)
        settings.value = Settings(readScreen = true)
        assertTrue(on.await())

        val off = MutableStateFlow<Settings?>(null)
        val answer = async { TsukaimaVoiceSession.awaitReadScreen(off) }
        runCurrent()
        off.value = Settings(readScreen = false)
        assertFalse(answer.await())
    }
}
