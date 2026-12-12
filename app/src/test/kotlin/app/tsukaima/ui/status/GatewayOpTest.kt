package app.tsukaima.ui.status

import app.tsukaima.data.api.StatusDto
import app.tsukaima.domain.Row
import app.tsukaima.domain.Step
import app.tsukaima.domain.assertCovers
import app.tsukaima.domain.assertTable
import app.tsukaima.ui.status.GatewayKind.Restart
import app.tsukaima.ui.status.GatewayKind.Start
import app.tsukaima.ui.status.GatewayKind.Stop
import app.tsukaima.ui.status.GatewayOpEffect.Call
import app.tsukaima.ui.status.GatewayOpEffect.Poll
import app.tsukaima.ui.status.GatewayOpEvent.Abandoned
import app.tsukaima.ui.status.GatewayOpEvent.Answered
import app.tsukaima.ui.status.GatewayOpEvent.Polled
import app.tsukaima.ui.status.GatewayOpEvent.Tapped
import app.tsukaima.ui.status.GatewayOpState.Calling
import app.tsukaima.ui.status.GatewayOpState.Idle
import app.tsukaima.ui.status.GatewayOpState.Polling
import org.junit.Assert.assertEquals
import org.junit.Test

/** Pins the transition table in [GatewayOp]'s KDoc, row for row, and the sm-b26 / sm-b27 regressions. */
class GatewayOpTest {
    private val max = 10

    private fun status(state: String, pid: Long? = null, updatedAt: String? = null) =
        StatusDto(gatewayState = state, gatewayRunning = state == "running", gatewayPid = pid, gatewayUpdatedAt = updatedAt)

    private fun polled(state: String, pid: Long? = null, updatedAt: String? = null, reachable: Boolean = true) =
        Polled(status(state, pid, updatedAt), reachable)

    private fun polling(kind: GatewayKind, polls: Int = 0, beforePid: Long? = null, sawDown: Boolean = false) =
        Polling(kind, polls, beforePid, sawDown)

    private val rows: List<Row<GatewayOpState, GatewayOpEvent, GatewayOpEffect>> = listOf(
        // Idle --Tapped(kind)--> Calling(kind) [Call(kind)]
        Row(Idle, Tapped(Start), Calling(Start), listOf(Call(Start))),
        Row(Idle, Tapped(Stop), Calling(Stop), listOf(Call(Stop))),
        Row(Idle, Tapped(Restart), Calling(Restart), listOf(Call(Restart))),
        // Calling(kind) --Answered(ok, beforePid)--> Polling(kind, 0, beforePid, no down) [Poll]
        Row(Calling(Start), Answered(true, null), polling(Start), listOf(Poll)),
        Row(Calling(Restart), Answered(true, 41), polling(Restart, beforePid = 41), listOf(Poll)),
        // Calling --Answered(refused)--> Idle
        Row(Calling(Start), Answered(false, null), Idle),
        // Calling --Abandoned--> Idle
        Row(Calling(Restart), Abandoned, Idle),
        // Polling(Start) --Polled(`running`)--> Idle
        Row(polling(Start, polls = 2), polled("running"), Idle),
        // Polling(Stop) --Polled(`stopped`)--> Idle
        Row(polling(Stop, polls = 2), polled("stopped"), Idle),
        // Polling(Restart, down seen) --Polled(`running`)--> Idle; null pids and null updated_at (sm-b27).
        Row(polling(Restart, polls = 2, sawDown = true), polled("running"), Idle),
        // Polling(Restart) --Polled(`running`, pid known and not beforePid, beforePid known)--> Idle, no down seen.
        Row(polling(Restart, polls = 1, beforePid = 41), polled("running", pid = 42), Idle),
        // Polling --Polled(not done), polls + 1 reaches maxPolls--> Idle
        Row(polling(Restart, polls = max - 1, beforePid = 41), polled("running", pid = 41), Idle),
        Row(polling(Stop, polls = max - 1), polled("running"), Idle),
        // Polling --Polled(not done)--> Polling(polls + 1, down seen if reachable and not `running`) [Poll]
        Row(polling(Start, polls = 1), polled("stopped"), polling(Start, polls = 2, sawDown = true), listOf(Poll)),
        Row(polling(Restart, beforePid = 41), polled("stopped", pid = null), polling(Restart, 1, 41, sawDown = true), listOf(Poll)),
        // Stop keeps its exact predicate: `starting`, `degraded` or `startup_failed` are not `stopped`.
        Row(polling(Stop), polled("startup_failed"), polling(Stop, 1, sawDown = true), listOf(Poll)),
        // sm-b26: the heartbeat moved, same pid, never down: not a restart yet.
        Row(
            polling(Restart, polls = 2, beforePid = 41),
            polled("running", pid = 41, updatedAt = "t1"),
            polling(Restart, polls = 3, beforePid = 41),
            listOf(Poll),
        ),
        // A pid unknown before proves nothing without a down.
        Row(polling(Restart, beforePid = null), polled("running", pid = 42), polling(Restart, 1), listOf(Poll)),
        // A pid unknown now proves nothing either.
        Row(polling(Restart, beforePid = 41), polled("running", pid = null), polling(Restart, 1, 41), listOf(Poll)),
        // An unreachable poll keeps the cached status: never a down.
        Row(
            polling(Restart, beforePid = 41),
            polled("stopped", pid = 41, reachable = false),
            polling(Restart, 1, 41, sawDown = false),
            listOf(Poll),
        ),
        // Polling --Abandoned--> Idle
        Row(polling(Restart, polls = 3, sawDown = true), Abandoned, Idle),
        // Refused: Tapped in Calling and Polling (the duplicate tap).
        Row(Calling(Stop), Tapped(Stop), Calling(Stop)),
        Row(Calling(Stop), Tapped(Start), Calling(Stop)),
        Row(polling(Restart, polls = 4), Tapped(Restart), polling(Restart, polls = 4)),
        // Refused: Answered outside Calling.
        Row(Idle, Answered(true, null), Idle),
        Row(polling(Start), Answered(true, null), polling(Start)),
        // Refused: Polled outside Polling.
        Row(Idle, polled("running"), Idle),
        Row(Calling(Restart), polled("stopped"), Calling(Restart)),
        // Refused: Abandoned in Idle.
        Row(Idle, Abandoned, Idle),
    )

    private val next: (GatewayOpState, GatewayOpEvent) -> Step<GatewayOpState, GatewayOpEffect> =
        { s, e -> GatewayOp.next(s, e, max) }

    /** Exhaustive, so a new state does not compile until it has rows. */
    private fun kind(s: GatewayOpState): String = when (s) {
        Idle -> "Idle"
        is Calling -> "Calling"
        is Polling -> "Polling"
    }

    @Test
    fun everyTransitionAndRefusalInTheKDocTableHolds() {
        assertTable(next, rows)
    }

    @Test
    fun theTableListsEveryStateAndEventPair() {
        assertCovers(
            states = listOf(Idle, Calling(Start), polling(Restart)),
            events = listOf(Tapped(Start), Answered(true, null), polled("running"), Abandoned),
            rows = rows,
            stateKind = ::kind,
            eventKind = { it::class },
        )
    }

    private fun play(from: GatewayOpState, vararg events: GatewayOpEvent): GatewayOpState =
        events.fold(from) { state, e -> next(state, e).state }

    @Test
    fun aRestartWhoseHeartbeatMovesUnderTheSamePidRunsOutOfPollsInsteadOfSettling() {
        // sm-b26: gateway_updated_at moves every few seconds while the old gateway still runs.
        val beats = (1..max - 1).map { polled("running", pid = 41, updatedAt = "t$it") }.toTypedArray()
        val state = play(Calling(Restart), Answered(true, 41), *beats)
        assertEquals(polling(Restart, polls = max - 1, beforePid = 41), state)
        assertEquals(Idle, play(state, polled("running", pid = 41, updatedAt = "t$max")))
    }

    @Test
    fun aRestartWithNoPidAndNoUpdatedAtSettlesOnDownThenRunning() {
        // sm-b27: Hermes without a runtime record sends neither field.
        val state = play(Calling(Restart), Answered(true, null), polled("running"), polled("stopped"))
        assertEquals(polling(Restart, polls = 2, sawDown = true), state)
        assertEquals(polling(Restart, polls = 3, sawDown = true), play(state, polled("starting")))
        assertEquals(Idle, play(state, polled("starting"), polled("running")))
    }
}
