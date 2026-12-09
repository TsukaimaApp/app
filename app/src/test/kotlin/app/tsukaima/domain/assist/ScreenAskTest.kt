package app.tsukaima.domain.assist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScreenAskTest {
    private val frame = Frame(10f, 20f, 200f, 300f)
    private val moved = Frame(10f, 20f, 240f, 300f)

    @Test
    fun withoutACaptureThereIsNothingToSend() {
        val ask = ScreenAsk(captured = false, blank = false)
        assertEquals(ScreenAskState.None, ask.state.value)
        assertNull(ask.circled(frame))
        assertNull(ask.speechStarted())
    }

    @Test
    fun aHeldCaptureSendsNothingUntilTheUserCommits() {
        assertEquals(ScreenAskState.Held, ScreenAsk(captured = true, blank = false).state.value)
    }

    @Test
    fun aCircleSendsThatPartAtOnce() {
        val ask = ScreenAsk(captured = true, blank = false)
        assertEquals(ScreenAskEffect.SendPart(frame, interruptRunning = false), ask.circled(frame))
        assertEquals(ScreenAskState.Sent(part = true, frame = frame), ask.state.value)
    }

    @Test
    fun speakingAfterACircleSendsNothingMore() {
        val ask = ScreenAsk(captured = true, blank = false)
        ask.circled(frame)
        assertNull(ask.speechStarted())
    }

    @Test
    fun speakingWithoutACircleAttachesTheWholeScreenOnce() {
        val ask = ScreenAsk(captured = true, blank = false)
        assertEquals(ScreenAskEffect.AttachWhole, ask.speechStarted())
        assertEquals(ScreenAskState.Sent(part = false, frame = null), ask.state.value)
        assertNull(ask.speechStarted())
    }

    @Test
    fun aCircleAfterTheWholeScreenWentIsIgnored() {
        val ask = ScreenAsk(captured = true, blank = false)
        ask.speechStarted()
        assertNull(ask.circled(frame))
        assertEquals(ScreenAskState.Sent(part = false, frame = null), ask.state.value)
    }

    @Test
    fun aCorrectedFrameIsSentAgainAndInterruptsTheReply() {
        val ask = ScreenAsk(captured = true, blank = false)
        ask.circled(frame)
        assertEquals(ScreenAskEffect.SendPart(moved, interruptRunning = true), ask.circled(moved))
        assertEquals(ScreenAskState.Sent(part = true, frame = moved), ask.state.value)
    }

    @Test
    fun theSameFrameAgainIsNotSentTwice() {
        val ask = ScreenAsk(captured = true, blank = false)
        ask.circled(frame)
        assertNull(ask.circled(frame))
    }

    @Test
    fun aBlankCaptureIsNeverSent() {
        val ask = ScreenAsk(captured = true, blank = true)
        assertEquals(ScreenAskState.Unreadable, ask.state.value)
        assertNull(ask.circled(frame))
        assertNull(ask.speechStarted())
        assertEquals(ScreenAskState.Unreadable, ask.state.value)
    }

    @Test
    fun afterTheSheetClosedNothingIsSent() {
        val ask = ScreenAsk(captured = true, blank = false)
        ask.closed()
        assertEquals(ScreenAskState.None, ask.state.value)
        assertNull(ask.circled(frame))
        assertNull(ask.speechStarted())
    }
}
