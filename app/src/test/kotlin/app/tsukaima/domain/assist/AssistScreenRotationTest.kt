package app.tsukaima.domain.assist

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D9: whether the window after a configuration change still fits the picture taken at the gesture
 * ([AssistSheetPolicy.screenChanged]). A rotation or another shape drops the picture; a recreation that keeps the size
 * (night mode, font scale, locale) keeps it; with no picture there is nothing to drop.
 */
class AssistScreenRotationTest {
    @Test
    fun theSameSizeIsNoChange() {
        assertFalse(AssistSheetPolicy.screenChanged(1080, 2400, 1080, 2400))
        assertFalse(AssistSheetPolicy.screenChanged(2400, 1080, 2400, 1080))
    }

    @Test
    fun aWindowWithoutTheNavigationBarStillFitsThePictureOfTheWholeDisplay() {
        // Before Android 11 the app's display size leaves the navigation bar out: a few per cent shorter.
        assertFalse(AssistSheetPolicy.screenChanged(1080, 2400, 1080, 2274))
    }

    @Test
    fun aRotatedWindowIsAChange() {
        assertTrue(AssistSheetPolicy.screenChanged(1080, 2400, 2400, 1080))
        assertTrue(AssistSheetPolicy.screenChanged(2400, 1080, 1080, 2400))
    }

    @Test
    fun anotherShapeInTheSameOrientationIsAChange() {
        // Unfolded (nearly square) or a split screen: the picture no longer lies over what is under the sheet.
        assertTrue(AssistSheetPolicy.screenChanged(1080, 2400, 1812, 2176))
        assertTrue(AssistSheetPolicy.screenChanged(1080, 2400, 1080, 1180))
    }

    @Test
    fun aNightModeRecreationKeepsTheSizeAndSoThePicture() {
        // The activity is recreated with the same window: the size check is all that runs, and it says no.
        val picture = 1080 to 2400
        val before = 1080 to 2400
        val afterNightMode = before
        assertFalse(AssistSheetPolicy.screenChanged(picture.first, picture.second, afterNightMode.first, afterNightMode.second))
    }

    @Test
    fun withNoPictureNothingChanges() {
        assertFalse(AssistSheetPolicy.screenChanged(0, 0, 2400, 1080))
        assertFalse(AssistSheetPolicy.screenChanged(1080, 2400, 0, 0))
    }

    @Test
    fun aGestureWithoutAPictureNeverBecomesChanged() {
        // None and Unreadable refuse ScreenChanged: there is no picture to drop.
        assertTrue(ScreenAsk.next(ScreenAskState.None, ScreenAskEvent.ScreenChanged).state == ScreenAskState.None)
        assertTrue(ScreenAsk.next(ScreenAskState.Unreadable, ScreenAskEvent.ScreenChanged).state == ScreenAskState.Unreadable)
    }
}
