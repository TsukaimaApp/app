package app.tsukaima.domain

import org.junit.Assert.assertThrows
import org.junit.Test

/** The table helpers on a toy turnstile: they must pass a right table and fail a wrong or incomplete one. */
class TransitionTableTest {
    private sealed interface Gate {
        data object Locked : Gate
        data class Open(val paid: Int) : Gate
    }

    private enum class Input { Coin, Push }
    private enum class Latch { Release, Close }

    private fun next(s: Gate, e: Input): Step<Gate, Latch> = when (s) {
        Gate.Locked -> if (e == Input.Coin) Step(Gate.Open(1), listOf(Latch.Release)) else Step(s)
        is Gate.Open -> if (e == Input.Coin) Step(Gate.Open(s.paid + 1)) else Step(Gate.Locked, listOf(Latch.Close))
    }

    private val rows: List<Row<Gate, Input, Latch>> = listOf(
        Row(Gate.Locked, Input.Coin, Gate.Open(1), listOf(Latch.Release)),
        Row(Gate.Locked, Input.Push, Gate.Locked),
        Row(Gate.Open(1), Input.Coin, Gate.Open(2)),
        Row(Gate.Open(1), Input.Push, Gate.Locked, listOf(Latch.Close)),
    )

    private fun row(from: Gate, e: Input, to: Gate, effects: List<Latch> = emptyList()) = Row(from, e, to, effects)

    private val states: List<Gate> = listOf(Gate.Locked, Gate.Open(3))

    @Test
    fun aTableThatMatchesTheMachinePasses() {
        assertTable(::next, rows)
        assertCovers(states, Input.entries, rows, stateKind = { it::class })
    }

    @Test
    fun aRowWithTheWrongTargetStateFails() {
        val wrong = rows + row(Gate.Open(2), Input.Coin, Gate.Open(2))
        assertThrows(AssertionError::class.java) { assertTable(::next, wrong) }
    }

    @Test
    fun aRowWithTheWrongEffectsFails() {
        val wrong = rows + row(Gate.Open(2), Input.Push, Gate.Locked, listOf(Latch.Release))
        assertThrows(AssertionError::class.java) { assertTable(::next, wrong) }
    }

    @Test
    fun aStateAndEventPairWithNoRowFailsTheCoverage() {
        val missingRefusal = rows.filterNot { it.from == Gate.Locked && it.event == Input.Push }
        assertThrows(AssertionError::class.java) {
            assertCovers(states, Input.entries, missingRefusal, stateKind = { it::class })
        }
    }

    @Test
    fun withoutAKindDataClassStatesAreComparedByValue() {
        assertThrows(AssertionError::class.java) { assertCovers(states, Input.entries, rows) }
    }
}
