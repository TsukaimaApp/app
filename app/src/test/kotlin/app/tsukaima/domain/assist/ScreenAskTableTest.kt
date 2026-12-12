package app.tsukaima.domain.assist

import app.tsukaima.domain.Row
import app.tsukaima.domain.Step
import app.tsukaima.domain.assertCovers
import app.tsukaima.domain.assertTable
import org.junit.Test

/**
 * Pins the transition table in [ScreenAsk]'s KDoc. ScreenAsk is still a stateful decider (sm-w06 converts it to
 * `next(state, event)`), so [next] drives a fresh instance into the row's state through its public events first.
 */
class ScreenAskTableTest {
    private val f = Frame(10f, 20f, 200f, 300f)
    private val g = Frame(10f, 20f, 240f, 300f)

    private sealed interface Ev {
        data class Circled(val frame: Frame) : Ev
        data object Spoke : Ev
        data object Closed : Ev
    }

    private val held = ScreenAskState.Held
    private val none = ScreenAskState.None
    private val unreadable = ScreenAskState.Unreadable
    private val part = ScreenAskState.Sent(part = true, frame = f)
    private val corrected = ScreenAskState.Sent(part = true, frame = g)
    private val whole = ScreenAskState.Sent(part = false, frame = null)

    private fun reach(s: ScreenAskState): ScreenAsk = when (s) {
        ScreenAskState.None -> ScreenAsk(captured = false, blank = false)
        ScreenAskState.Unreadable -> ScreenAsk(captured = true, blank = true)
        ScreenAskState.Held -> ScreenAsk(captured = true, blank = false)
        is ScreenAskState.Sent -> ScreenAsk(captured = true, blank = false).also {
            if (s.part) it.circled(checkNotNull(s.frame)) else it.spoke()
        }
    }

    private fun next(s: ScreenAskState, e: Ev): Step<ScreenAskState, ScreenAskEffect> {
        val ask = reach(s)
        check(ask.state.value == s) { "could not reach $s" }
        val effect = when (e) {
            is Ev.Circled -> ask.circled(e.frame)
            Ev.Spoke -> ask.spoke()
            Ev.Closed -> {
                ask.closed()
                null
            }
        }
        return Step(ask.state.value, listOfNotNull(effect))
    }

    /** Exhaustive, so a new state does not compile until it has rows; a part sent and the whole sent differ. */
    private fun kind(s: ScreenAskState): String = when (s) {
        ScreenAskState.None -> "None"
        ScreenAskState.Held -> "Held"
        is ScreenAskState.Sent -> if (s.part) "Sent(part)" else "Sent(whole)"
        ScreenAskState.Unreadable -> "Unreadable"
    }

    private val rows: List<Row<ScreenAskState, Ev, ScreenAskEffect>> = listOf(
        Row(held, Ev.Circled(f), part, listOf(ScreenAskEffect.SendPart(f, interruptRunning = false))),
        Row(held, Ev.Spoke, whole, listOf(ScreenAskEffect.AttachWhole)),
        Row(held, Ev.Closed, none),
        Row(part, Ev.Circled(g), corrected, listOf(ScreenAskEffect.SendPart(g, interruptRunning = true))),
        Row(part, Ev.Circled(f), part),
        Row(part, Ev.Spoke, part),
        Row(part, Ev.Closed, none),
        Row(whole, Ev.Circled(f), whole),
        Row(whole, Ev.Spoke, whole),
        Row(whole, Ev.Closed, none),
        Row(none, Ev.Circled(f), none),
        Row(none, Ev.Spoke, none),
        Row(none, Ev.Closed, none),
        Row(unreadable, Ev.Circled(f), unreadable),
        Row(unreadable, Ev.Spoke, unreadable),
        Row(unreadable, Ev.Closed, none),
    )

    @Test
    fun everyTransitionAndRefusalInTheKDocTableHolds() {
        assertTable(::next, rows)
    }

    @Test
    fun theTableListsEveryStateAndEventPair() {
        assertCovers(
            states = listOf(none, held, part, whole, unreadable),
            events = listOf(Ev.Circled(f), Ev.Spoke, Ev.Closed),
            rows = rows,
            stateKind = ::kind,
            eventKind = { it::class },
        )
    }
}
