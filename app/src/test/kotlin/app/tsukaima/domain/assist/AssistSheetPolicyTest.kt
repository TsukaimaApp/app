package app.tsukaima.domain.assist

import org.junit.Assert.assertEquals
import org.junit.Test

class AssistSheetPolicyTest {
    @Test
    fun aLargePictureIsScaledToTheCapKeepingItsShape() {
        assertEquals(720 to 1600, AssistSheetPolicy.scale(1080, 2400))
        assertEquals(1600 to 720, AssistSheetPolicy.scale(2400, 1080))
    }

    @Test
    fun aSmallPictureIsNeverEnlarged() {
        assertEquals(400 to 300, AssistSheetPolicy.scale(400, 300))
        assertEquals(1600 to 1600, AssistSheetPolicy.scale(1600, 1600))
    }

    @Test
    fun noSideEverBecomesZero() {
        assertEquals(1 to 1600, AssistSheetPolicy.scale(2, 8000))
    }

    @Test
    fun aFrameOnTheSheetMapsToThePicturesPixels() {
        // The layer is 540 × 1200 on screen, the picture 1080 × 2400.
        assertEquals(
            AssistSheetPolicy.Crop(200, 400, 400, 600),
            AssistSheetPolicy.crop(Frame(100f, 200f, 300f, 500f), 540f, 1200f, 1080, 2400),
        )
    }

    @Test
    fun aCropNeverLeavesThePicture() {
        assertEquals(
            AssistSheetPolicy.Crop(1000, 2300, 80, 100),
            AssistSheetPolicy.crop(Frame(500f, 1150f, 600f, 1300f), 540f, 1200f, 1080, 2400),
        )
    }

    @Test
    fun theChipSaysWhatWasSent() {
        assertEquals("Sent to Hermes: the part you circled", AssistSheetPolicy.sentLabel(ScreenAskState.Sent(true, Frame(0f, 0f, 1f, 1f))))
        assertEquals("Sent to Hermes: the whole screen", AssistSheetPolicy.sentLabel(ScreenAskState.Sent(false, null)))
        assertEquals(null, AssistSheetPolicy.sentLabel(ScreenAskState.Held))
    }

    @Test
    fun noChipWhileThePictureIsStillOnItsWayOrAfterItsUploadFailed() {
        val f = Frame(0f, 0f, 1f, 1f)
        assertEquals(null, AssistSheetPolicy.sentLabel(ScreenAskState.Sending(part = true, frame = f, attempt = 1)))
        assertEquals(null, AssistSheetPolicy.sentLabel(ScreenAskState.Sending(part = false, frame = null, attempt = 1)))
        assertEquals(null, AssistSheetPolicy.sentLabel(ScreenAskState.Failed(part = true, frame = f)))
        assertEquals(null, AssistSheetPolicy.sentLabel(ScreenAskState.Failed(part = false, frame = null)))
    }

    @Test
    fun noChipAndTheExactLineOnceATurnedScreenDroppedThePicture() {
        assertEquals(null, AssistSheetPolicy.sentLabel(ScreenAskState.Changed))
        assertEquals("The screen changed. Long-press again to circle.", AssistSheetPolicy.SCREEN_CHANGED)
    }
}
