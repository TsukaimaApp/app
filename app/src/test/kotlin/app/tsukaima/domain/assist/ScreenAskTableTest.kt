package app.tsukaima.domain.assist

import app.tsukaima.domain.Row
import app.tsukaima.domain.assertCovers
import app.tsukaima.domain.assertTable
import org.junit.Assert.assertEquals
import org.junit.Test

/** Pins the transition table in [ScreenAsk]'s KDoc, row by row, over every state and event pair. */
class ScreenAskTableTest {
    private val f = Frame(10f, 20f, 200f, 300f)
    private val g = Frame(10f, 20f, 240f, 300f)

    // Attempts: the try in flight is 2, an older (stale) one 1, the next one the holder issues 3.
    private val stale = 1
    private val current = 2
    private val fresh = 3

    private val none = ScreenAskState.None
    private val held = ScreenAskState.Held
    private val unreadable = ScreenAskState.Unreadable
    private val sendingPart = ScreenAskState.Sending(part = true, frame = f, attempt = current)
    private val sendingWhole = ScreenAskState.Sending(part = false, frame = null, attempt = current)
    private val sentPart = ScreenAskState.Sent(part = true, frame = f)
    private val sentWhole = ScreenAskState.Sent(part = false, frame = null)
    private val failedPart = ScreenAskState.Failed(part = true, frame = f)
    private val failedWhole = ScreenAskState.Failed(part = false, frame = null)
    private val changed = ScreenAskState.Changed

    private fun circled(frame: Frame, attempt: Int = fresh) = ScreenAskEvent.Circled(frame, attempt)
    private val spoke = ScreenAskEvent.Spoke(fresh)
    private fun delivered(attempt: Int) = ScreenAskEvent.Delivered(attempt)
    private fun deliveryFailed(attempt: Int) = ScreenAskEvent.DeliveryFailed(attempt)
    private val closed = ScreenAskEvent.Closed
    private val screenChanged = ScreenAskEvent.ScreenChanged

    private fun sendingPart(frame: Frame) = ScreenAskState.Sending(part = true, frame = frame, attempt = fresh)
    private val sendingWholeFresh = ScreenAskState.Sending(part = false, frame = null, attempt = fresh)
    private fun sendPart(frame: Frame, interrupt: Boolean) = listOf(ScreenAskEffect.SendPart(frame, interruptRunning = interrupt))
    private val attachWhole = listOf(ScreenAskEffect.AttachWhole)

    /** Exhaustive, so a new state does not compile until it has rows; a part and the whole screen differ. */
    private fun kind(s: ScreenAskState): String = when (s) {
        ScreenAskState.None -> "None"
        ScreenAskState.Held -> "Held"
        is ScreenAskState.Sending -> if (s.part) "Sending(part)" else "Sending(whole)"
        is ScreenAskState.Sent -> if (s.part) "Sent(part)" else "Sent(whole)"
        is ScreenAskState.Failed -> if (s.part) "Failed(part)" else "Failed(whole)"
        ScreenAskState.Unreadable -> "Unreadable"
        ScreenAskState.Changed -> "Changed"
    }

    private val rows: List<Row<ScreenAskState, ScreenAskEvent, ScreenAskEffect>> = listOf(
        Row(held, circled(f), sendingPart(f), sendPart(f, interrupt = false)),
        Row(held, spoke, sendingWholeFresh, attachWhole),
        Row(held, delivered(current), held),
        Row(held, deliveryFailed(current), held),
        Row(held, closed, none),
        Row(held, screenChanged, changed),

        Row(sendingPart, circled(g), sendingPart(g), sendPart(g, interrupt = true)),
        Row(sendingPart, circled(f), sendingPart),
        Row(sendingPart, spoke, sendingPart),
        Row(sendingPart, delivered(current), sentPart),
        Row(sendingPart, deliveryFailed(current), failedPart),
        Row(sendingPart, delivered(stale), sendingPart),
        Row(sendingPart, deliveryFailed(stale), sendingPart),
        Row(sendingPart, closed, none),
        Row(sendingPart, screenChanged, changed),

        Row(sendingWhole, circled(f), sendingWhole),
        Row(sendingWhole, spoke, sendingWhole),
        Row(sendingWhole, delivered(current), sentWhole),
        Row(sendingWhole, deliveryFailed(current), failedWhole),
        Row(sendingWhole, delivered(stale), sendingWhole),
        Row(sendingWhole, deliveryFailed(stale), sendingWhole),
        Row(sendingWhole, closed, none),
        Row(sendingWhole, screenChanged, changed),

        Row(sentPart, circled(g), sendingPart(g), sendPart(g, interrupt = true)),
        Row(sentPart, circled(f), sentPart),
        Row(sentPart, spoke, sentPart),
        Row(sentPart, delivered(current), sentPart),
        Row(sentPart, deliveryFailed(current), sentPart),
        Row(sentPart, closed, none),
        Row(sentPart, screenChanged, changed),

        Row(sentWhole, circled(f), sentWhole),
        Row(sentWhole, spoke, sentWhole),
        Row(sentWhole, delivered(current), sentWhole),
        Row(sentWhole, deliveryFailed(current), sentWhole),
        Row(sentWhole, closed, none),
        Row(sentWhole, screenChanged, changed),

        Row(failedPart, circled(f), sendingPart(f), sendPart(f, interrupt = true)),
        Row(failedPart, circled(g), sendingPart(g), sendPart(g, interrupt = true)),
        Row(failedPart, spoke, sendingWholeFresh, attachWhole),
        Row(failedPart, delivered(current), failedPart),
        Row(failedPart, deliveryFailed(current), failedPart),
        Row(failedPart, closed, none),
        Row(failedPart, screenChanged, changed),

        Row(failedWhole, circled(f), sendingPart(f), sendPart(f, interrupt = true)),
        Row(failedWhole, spoke, sendingWholeFresh, attachWhole),
        Row(failedWhole, delivered(current), failedWhole),
        Row(failedWhole, deliveryFailed(current), failedWhole),
        Row(failedWhole, closed, none),
        Row(failedWhole, screenChanged, changed),

        Row(none, circled(f), none),
        Row(none, spoke, none),
        Row(none, delivered(current), none),
        Row(none, deliveryFailed(current), none),
        Row(none, closed, none),
        Row(none, screenChanged, none),

        Row(unreadable, circled(f), unreadable),
        Row(unreadable, spoke, unreadable),
        Row(unreadable, delivered(current), unreadable),
        Row(unreadable, deliveryFailed(current), unreadable),
        Row(unreadable, closed, none),
        Row(unreadable, screenChanged, unreadable),

        // A turned screen dropped the picture (D9): nothing is circled or sent, a late outcome is stale.
        Row(changed, circled(f), changed),
        Row(changed, spoke, changed),
        Row(changed, delivered(current), changed),
        Row(changed, deliveryFailed(current), changed),
        Row(changed, screenChanged, changed),
        Row(changed, closed, none),
    )

    @Test
    fun theStartRowsFollowWhatWasCaptured() {
        assertEquals(none, ScreenAsk.start(captured = false, blank = false))
        assertEquals(unreadable, ScreenAsk.start(captured = true, blank = true))
        assertEquals(held, ScreenAsk.start(captured = true, blank = false))
    }

    @Test
    fun theStartEntryLeavesChangedWithTheNextGesturesPicture() {
        // Changed has no rows out but Closed: the holder's next hold() publishes the start entry instead.
        assertEquals(held, ScreenAsk.start(captured = true, blank = false))
        assertEquals(null, changed.circledFrame)
    }

    @Test
    fun everyTransitionAndRefusalInTheKDocTableHolds() {
        assertTable(ScreenAsk::next, rows)
    }

    @Test
    fun theTableListsEveryStateAndEventPair() {
        assertCovers(
            states = listOf(none, held, sendingPart, sendingWhole, sentPart, sentWhole, failedPart, failedWhole, unreadable, changed),
            events = listOf(circled(f), spoke, delivered(current), deliveryFailed(current), closed, screenChanged),
            rows = rows,
            stateKind = ::kind,
            eventKind = { it::class },
        )
    }
}
