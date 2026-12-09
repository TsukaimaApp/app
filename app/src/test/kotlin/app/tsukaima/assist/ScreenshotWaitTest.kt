package app.tsukaima.assist

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenshotWaitTest {
    @Test
    fun theSheetWaitsOnlyWhenReadingIsOnAndAndroidOffersAScreenshot() {
        assertTrue(TsukaimaVoiceSession.waitsForScreenshot(readScreen = true, offered = true))
        assertFalse(TsukaimaVoiceSession.waitsForScreenshot(readScreen = true, offered = false))
        assertFalse(TsukaimaVoiceSession.waitsForScreenshot(readScreen = false, offered = true))
        assertFalse(TsukaimaVoiceSession.waitsForScreenshot(readScreen = false, offered = false))
    }
}
