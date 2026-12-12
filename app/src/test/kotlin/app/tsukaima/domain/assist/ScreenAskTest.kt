package app.tsukaima.domain.assist

import app.tsukaima.domain.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScreenAskTest {
    private val frame = Frame(10f, 20f, 200f, 300f)
    private val moved = Frame(10f, 20f, 240f, 300f)

    /** Drives the machine as its holder does: one state, a fresh attempt number for every circle and spoken turn. */
    private inner class Sheet(captured: Boolean, blank: Boolean) {
        var state = ScreenAsk.start(captured, blank)
        var attempts = 0

        private fun dispatch(event: ScreenAskEvent): ScreenAskEffect? {
            val step: Step<ScreenAskState, ScreenAskEffect> = ScreenAsk.next(state, event)
            state = step.state
            return step.effects.singleOrNull()
        }

        fun circled(f: Frame) = dispatch(ScreenAskEvent.Circled(f, ++attempts))
        fun spoke() = dispatch(ScreenAskEvent.Spoke(++attempts))
        fun delivered(attempt: Int = attempts) = dispatch(ScreenAskEvent.Delivered(attempt))
        fun deliveryFailed(attempt: Int = attempts) = dispatch(ScreenAskEvent.DeliveryFailed(attempt))
        fun closed() = dispatch(ScreenAskEvent.Closed)
    }

    @Test
    fun withoutACaptureThereIsNothingToSend() {
        val ask = Sheet(captured = false, blank = false)
        assertEquals(ScreenAskState.None, ask.state)
        assertNull(ask.circled(frame))
        assertNull(ask.spoke())
    }

    @Test
    fun aHeldCaptureSendsNothingUntilTheUserCommits() {
        assertEquals(ScreenAskState.Held, Sheet(captured = true, blank = false).state)
    }

    @Test
    fun aCircleSendsThatPartAtOnce() {
        val ask = Sheet(captured = true, blank = false)
        assertEquals(ScreenAskEffect.SendPart(frame, interruptRunning = false), ask.circled(frame))
        assertEquals(frame, ask.state.circledFrame)
        ask.delivered()
        assertEquals(ScreenAskState.Sent(part = true, frame = frame), ask.state)
    }

    @Test
    fun thePictureCountsAsSentOnlyOnceHermesAcceptedIt() {
        val ask = Sheet(captured = true, blank = false)
        ask.circled(frame)
        assertEquals(ScreenAskState.Sending(part = true, frame = frame, attempt = 1), ask.state)
        ask.delivered()
        assertEquals(ScreenAskState.Sent(part = true, frame = frame), ask.state)
    }

    @Test
    fun speakingAfterACircleSendsNothingMore() {
        val ask = Sheet(captured = true, blank = false)
        ask.circled(frame)
        assertNull(ask.spoke())
        ask.delivered(1)
        assertNull(ask.spoke())
    }

    @Test
    fun speakingWithoutACircleAttachesTheWholeScreenOnce() {
        val ask = Sheet(captured = true, blank = false)
        assertEquals(ScreenAskEffect.AttachWhole, ask.spoke())
        ask.delivered()
        assertEquals(ScreenAskState.Sent(part = false, frame = null), ask.state)
        assertNull(ask.spoke())
    }

    @Test
    fun aCircleAfterTheWholeScreenWentIsIgnored() {
        val ask = Sheet(captured = true, blank = false)
        ask.spoke()
        ask.delivered()
        assertNull(ask.circled(frame))
        assertEquals(ScreenAskState.Sent(part = false, frame = null), ask.state)
    }

    @Test
    fun aCorrectedFrameIsSentAgainAndInterruptsTheReply() {
        val ask = Sheet(captured = true, blank = false)
        ask.circled(frame)
        ask.delivered()
        assertEquals(ScreenAskEffect.SendPart(moved, interruptRunning = true), ask.circled(moved))
        ask.delivered()
        assertEquals(ScreenAskState.Sent(part = true, frame = moved), ask.state)
    }

    @Test
    fun aFrameCorrectedBeforeTheFirstWasAcceptedIsSentAndTheOlderOutcomeIsIgnored() {
        val ask = Sheet(captured = true, blank = false)
        ask.circled(frame)
        assertEquals(ScreenAskEffect.SendPart(moved, interruptRunning = true), ask.circled(moved))
        ask.delivered(1) // the first frame's upload, late
        assertEquals(ScreenAskState.Sending(part = true, frame = moved, attempt = 2), ask.state)
        ask.deliveryFailed(1)
        assertEquals(ScreenAskState.Sending(part = true, frame = moved, attempt = 2), ask.state)
        ask.delivered(2)
        assertEquals(ScreenAskState.Sent(part = true, frame = moved), ask.state)
    }

    @Test
    fun theSameFrameAgainIsNotSentTwice() {
        val ask = Sheet(captured = true, blank = false)
        ask.circled(frame)
        assertNull(ask.circled(frame))
        ask.delivered(1)
        assertNull(ask.circled(frame))
    }

    @Test
    fun aFailedUploadIsNotShownAsSentAndTheSameFrameCanBeSentAgain() {
        val ask = Sheet(captured = true, blank = false)
        ask.circled(frame)
        ask.deliveryFailed()
        assertEquals(ScreenAskState.Failed(part = true, frame = frame), ask.state)
        assertEquals(frame, ask.state.circledFrame)
        assertEquals(ScreenAskEffect.SendPart(frame, interruptRunning = true), ask.circled(frame))
        ask.delivered()
        assertEquals(ScreenAskState.Sent(part = true, frame = frame), ask.state)
    }

    @Test
    fun afterAFailedUploadASpokenTurnTakesTheWholeScreen() {
        val ask = Sheet(captured = true, blank = false)
        ask.spoke()
        ask.deliveryFailed()
        assertEquals(ScreenAskState.Failed(part = false, frame = null), ask.state)
        assertEquals(ScreenAskEffect.AttachWhole, ask.spoke())
        ask.delivered()
        assertEquals(ScreenAskState.Sent(part = false, frame = null), ask.state)
    }

    @Test
    fun anOutcomeArrivingAfterTheSheetClosedChangesNothing() {
        val ask = Sheet(captured = true, blank = false)
        ask.circled(frame)
        ask.closed()
        ask.delivered(1)
        assertEquals(ScreenAskState.None, ask.state)
        // Nor in the next gesture's picture.
        assertEquals(Step<ScreenAskState, ScreenAskEffect>(ScreenAskState.Held), ScreenAsk.next(ScreenAskState.Held, ScreenAskEvent.DeliveryFailed(1)))
    }

    @Test
    fun aBlankCaptureIsNeverSent() {
        val ask = Sheet(captured = true, blank = true)
        assertEquals(ScreenAskState.Unreadable, ask.state)
        assertNull(ask.circled(frame))
        assertNull(ask.spoke())
        assertEquals(ScreenAskState.Unreadable, ask.state)
    }

    @Test
    fun afterTheSheetClosedNothingIsSent() {
        val ask = Sheet(captured = true, blank = false)
        ask.closed()
        assertEquals(ScreenAskState.None, ask.state)
        assertNull(ask.circled(frame))
        assertNull(ask.spoke())
    }
}
