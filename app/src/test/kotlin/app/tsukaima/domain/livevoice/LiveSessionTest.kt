package app.tsukaima.domain.livevoice

import app.tsukaima.domain.Row
import app.tsukaima.domain.Step
import app.tsukaima.domain.assertCovers
import app.tsukaima.domain.assertTable
import app.tsukaima.domain.livevoice.LiveEffect.ArmCloseTimer
import app.tsukaima.domain.livevoice.LiveEffect.CancelWork
import app.tsukaima.domain.livevoice.LiveEffect.Connect
import app.tsukaima.domain.livevoice.LiveEffect.MuteMic
import app.tsukaima.domain.livevoice.LiveEffect.ReapplyMute
import app.tsukaima.domain.livevoice.LiveEffect.SendClose
import app.tsukaima.domain.livevoice.LiveEffect.SendNote
import app.tsukaima.domain.livevoice.LiveEffect.StartMeter
import app.tsukaima.domain.livevoice.LiveEffect.Teardown
import app.tsukaima.domain.livevoice.LiveInput.CloseTimedOut
import app.tsukaima.domain.livevoice.LiveInput.CloseUnsent
import app.tsukaima.domain.livevoice.LiveInput.Launched
import app.tsukaima.domain.livevoice.LiveInput.Noted
import app.tsukaima.domain.livevoice.LiveInput.ServerClosed
import app.tsukaima.domain.livevoice.LiveInput.StartFailed
import app.tsukaima.domain.livevoice.LiveInput.StartTimedOut
import app.tsukaima.domain.livevoice.LiveInput.Started
import app.tsukaima.domain.livevoice.LiveInput.Stop
import app.tsukaima.domain.livevoice.LiveInput.StreamEnded
import app.tsukaima.domain.livevoice.LiveInput.TransportLost
import app.tsukaima.domain.livevoice.LiveStage.Closing
import app.tsukaima.domain.livevoice.LiveStage.Ended
import app.tsukaima.domain.livevoice.LiveStage.Idle
import app.tsukaima.domain.livevoice.LiveStage.Starting
import app.tsukaima.domain.livevoice.LiveStage.Up
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the transition table in [LiveSession]'s KDoc, row for row, and the sm-b22 / sm-b23 regressions. */
class LiveSessionTest {
    private val now = 9_000L
    private val meter = 7

    private val history = listOf(
        LiveHistoryMessage(role = "user", content = listOf(LiveHistoryMessage.Part("input_text", "earlier"))),
    )

    private fun next(state: LiveStage, input: LiveInput): Step<LiveStage, LiveEffect> =
        LiveSession.next(state, input, now, meter)

    private fun ended(reason: String, seconds: Int) = Ended(reason, seconds)
    private fun teardown(reason: String, seconds: Int) = listOf(Teardown(reason, seconds))
    private val closeEffects = listOf(MuteMic, CancelWork, SendClose, ArmCloseTimer)

    private val up = Up(startedAt = 1_000L)
    private val closingUp = Closing("left_chat", wasUp = true)
    private val closingNeverUp = Closing("left_chat", wasUp = false)
    private val done = Ended("connection_lost", 3)

    private val rows: List<Row<LiveStage, LiveInput, LiveEffect>> = listOf(
        // Idle(note) --Launched(history)--> Starting(note) [Connect(history)]
        Row(Idle(), Launched(history), Starting(), listOf(Connect(history))),
        Row(Idle("n"), Launched(history), Starting("n"), listOf(Connect(history))),
        // Idle --Noted(text)--> Idle(text)
        Row(Idle(), Noted("n"), Idle("n")),
        Row(Idle("old"), Noted("n"), Idle("n")),
        // Idle --Stop(reason)--> Ended(reason, 0) [Teardown(reason, 0)]: no session.close.
        Row(Idle(), Stop("left_chat"), ended("left_chat", 0), teardown("left_chat", 0)),
        // Starting --Noted(text)--> Starting(text)
        Row(Starting(), Noted("n"), Starting("n")),
        // Starting(note) --Started(muted)--> Up(now) [SendNote(note) if note, ReapplyMute if muted, StartMeter]
        Row(Starting(), Started(muted = false), Up(now), listOf(StartMeter)),
        Row(Starting("n"), Started(muted = false), Up(now), listOf(SendNote("n"), StartMeter)),
        Row(Starting(), Started(muted = true), Up(now), listOf(ReapplyMute, StartMeter)),
        Row(Starting("n"), Started(muted = true), Up(now), listOf(SendNote("n"), ReapplyMute, StartMeter)),
        // Starting --StartFailed, StartTimedOut, ServerClosed, TransportLost(not audio_focus_lost) or StreamEnded-->
        //   Ended(start_failed, 0)
        Row(Starting(), StartFailed, ended("start_failed", 0), teardown("start_failed", 0)),
        Row(Starting(), StartTimedOut, ended("start_failed", 0), teardown("start_failed", 0)),
        Row(Starting(), ServerClosed("idle_timeout", 4.0), ended("start_failed", 0), teardown("start_failed", 0)),
        Row(Starting(), TransportLost("connection_lost"), ended("start_failed", 0), teardown("start_failed", 0)),
        Row(Starting(), StreamEnded, ended("start_failed", 0), teardown("start_failed", 0)),
        // Starting --TransportLost(audio_focus_lost)--> Ended(audio_focus_lost, 0): no phone-voice fallback (D13).
        Row(
            Starting(), TransportLost("audio_focus_lost"), ended("audio_focus_lost", 0),
            teardown("audio_focus_lost", 0),
        ),
        // Starting --Stop(reason)--> Closing(reason, not up) [MuteMic, CancelWork, SendClose, ArmCloseTimer]
        Row(Starting("n"), Stop("left_chat"), closingNeverUp, closeEffects),
        // Up --Noted(text)--> Up [SendNote(text)]
        Row(up, Noted("n"), up, listOf(SendNote("n"))),
        // Up --StartFailed--> Ended(start_failed, 0) [Teardown(start_failed, 0)]
        Row(up, StartFailed, ended("start_failed", 0), teardown("start_failed", 0)),
        // Up --Stop(reason)--> Closing(reason, up) [MuteMic, CancelWork, SendClose, ArmCloseTimer]
        Row(up, Stop("left_chat"), closingUp, closeEffects),
        // Up --ServerClosed(reason, usage)--> Ended(reason, usage or meter) [Teardown]
        Row(up, ServerClosed("idle_timeout", 84.5), ended("idle_timeout", 85), teardown("idle_timeout", 85)),
        Row(up, ServerClosed("idle_timeout", 84.4), ended("idle_timeout", 84), teardown("idle_timeout", 84)),
        Row(up, ServerClosed("idle_timeout", -4.0), ended("idle_timeout", 0), teardown("idle_timeout", 0)),
        Row(up, ServerClosed("idle_timeout", null), ended("idle_timeout", meter), teardown("idle_timeout", meter)),
        Row(up, ServerClosed("idle_timeout", Double.NaN), ended("idle_timeout", meter), teardown("idle_timeout", meter)),
        Row(
            up,
            ServerClosed("idle_timeout", Double.POSITIVE_INFINITY),
            ended("idle_timeout", meter),
            teardown("idle_timeout", meter),
        ),
        // The server's Closed keeps whatever reason it carries, a transport-like one included.
        Row(up, ServerClosed("connection_lost", null), ended("connection_lost", meter), teardown("connection_lost", meter)),
        // Up --TransportLost(reason)--> Ended(reason, meter) [Teardown]
        Row(up, TransportLost("audio_focus_lost"), ended("audio_focus_lost", meter), teardown("audio_focus_lost", meter)),
        // Up --StreamEnded--> Ended(`connection_lost`, meter) [Teardown]
        Row(up, StreamEnded, ended("connection_lost", meter), teardown("connection_lost", meter)),
        // Closing(reason) --CloseUnsent, CloseTimedOut, TransportLost or StreamEnded--> Ended(reason, meter or 0)
        Row(closingUp, CloseUnsent, ended("left_chat", meter), teardown("left_chat", meter)),
        Row(closingUp, CloseTimedOut, ended("left_chat", meter), teardown("left_chat", meter)),
        Row(closingUp, TransportLost("connection_lost"), ended("left_chat", meter), teardown("left_chat", meter)),
        Row(closingUp, StreamEnded, ended("left_chat", meter), teardown("left_chat", meter)),
        Row(closingNeverUp, CloseUnsent, ended("left_chat", 0), teardown("left_chat", 0)),
        Row(closingNeverUp, CloseTimedOut, ended("left_chat", 0), teardown("left_chat", 0)),
        Row(closingNeverUp, TransportLost("audio_focus_lost"), ended("left_chat", 0), teardown("left_chat", 0)),
        Row(closingNeverUp, StreamEnded, ended("left_chat", 0), teardown("left_chat", 0)),
        // Closing --ServerClosed(server reason, usage)--> Ended(server reason, usage or meter or 0) [Teardown]
        Row(closingUp, ServerClosed("close_requested", 2.6), ended("close_requested", 3), teardown("close_requested", 3)),
        Row(closingUp, ServerClosed("close_requested", null), ended("close_requested", meter), teardown("close_requested", meter)),
        Row(closingUp, ServerClosed("close_requested", Double.NaN), ended("close_requested", meter), teardown("close_requested", meter)),
        Row(closingNeverUp, ServerClosed("close_requested", null), ended("close_requested", 0), teardown("close_requested", 0)),
        Row(closingNeverUp, ServerClosed("close_requested", 1.2), ended("close_requested", 1), teardown("close_requested", 1)),
        // Refused: Launched outside Idle.
        Row(Starting(), Launched(history), Starting()),
        Row(up, Launched(history), up),
        Row(closingUp, Launched(history), closingUp),
        Row(done, Launched(history), done),
        // Refused: Noted in Closing and Ended.
        Row(closingUp, Noted("n"), closingUp),
        Row(done, Noted("n"), done),
        // Refused: Started outside Starting (a second one keeps the meter).
        Row(Idle(), Started(muted = true), Idle()),
        Row(up, Started(muted = true), up),
        Row(closingNeverUp, Started(muted = false), closingNeverUp),
        Row(done, Started(muted = false), done),
        // Refused: StartFailed in Idle, Closing and Ended.
        Row(Idle(), StartFailed, Idle()),
        Row(closingNeverUp, StartFailed, closingNeverUp),
        Row(done, StartFailed, done),
        // Refused: StartTimedOut outside Starting.
        Row(Idle(), StartTimedOut, Idle()),
        Row(up, StartTimedOut, up),
        Row(closingNeverUp, StartTimedOut, closingNeverUp),
        Row(done, StartTimedOut, done),
        // Refused: Stop in Closing (idempotent) and Ended.
        Row(closingUp, Stop("other"), closingUp),
        Row(done, Stop("left_chat"), done),
        // Refused: CloseUnsent and CloseTimedOut outside Closing.
        Row(Idle(), CloseUnsent, Idle()),
        Row(Starting(), CloseUnsent, Starting()),
        Row(up, CloseUnsent, up),
        Row(done, CloseUnsent, done),
        Row(Idle(), CloseTimedOut, Idle()),
        Row(Starting(), CloseTimedOut, Starting()),
        Row(up, CloseTimedOut, up),
        Row(done, CloseTimedOut, done),
        // Refused: ServerClosed, TransportLost and StreamEnded in Idle and Ended.
        Row(Idle(), ServerClosed("closed", 1.0), Idle()),
        Row(Idle(), TransportLost("connection_lost"), Idle()),
        Row(Idle(), StreamEnded, Idle()),
        Row(done, ServerClosed("close_requested", 9.0), done),
        Row(done, TransportLost("connection_lost"), done),
        Row(done, StreamEnded, done),
    )

    @Test fun everyRowOfTheTableHolds() = assertTable(::next, rows)

    @Test fun everyStageAndInputPairHasARow() {
        // Exhaustive: a new stage does not compile until it is listed here, and so needs rows.
        val stages = listOf<LiveStage>(Idle(), Starting(), up, closingUp, done).onEach {
            when (it) {
                is Idle, is Starting, is Up, is Closing, is Ended -> Unit
            }
        }
        val inputs = listOf(
            Launched(history), Noted("n"), Started(muted = false), StartFailed, StartTimedOut, Stop("x"), CloseUnsent,
            CloseTimedOut, ServerClosed("closed", null), TransportLost("connection_lost"), StreamEnded,
        ).onEach {
            when (it) {
                is Launched, is Noted, is Started, StartFailed, StartTimedOut, is Stop, CloseUnsent, CloseTimedOut,
                is ServerClosed, is TransportLost, StreamEnded -> Unit
            }
        }
        assertCovers(stages, inputs, rows, stateKind = { it::class }, eventKind = { it::class })
    }

    @Test fun aRefusalKeepsTheVeryStageInstance() {
        val step = next(up, Started(muted = false))
        assertTrue(step.state === up)
        assertTrue(step.effects.isEmpty())
    }

    @Test fun aMuteTappedBeforeSessionStartedIsAppliedAgainOnceTheSessionIsUp() {
        // sm-b22: neither the mic track nor the data channel existed when the mute was tapped.
        assertEquals(listOf(ReapplyMute, StartMeter), next(Starting(), Started(muted = true)).effects)
        assertFalse(ReapplyMute in next(Starting(), Started(muted = false)).effects)
    }

    @Test fun whileClosingADroppedTransportOrStreamEndsWithTheStopReasonAndOnlyTheServerBringsItsOwn() {
        // sm-b23: the drop that follows session.close is not the reason the session ended.
        assertEquals(Ended("stop_phrase", meter), next(Closing("stop_phrase", true), TransportLost("connection_lost")).state)
        assertEquals(Ended("stop_phrase", meter), next(Closing("stop_phrase", true), StreamEnded).state)
        assertEquals(Ended("idle_timeout", 12), next(Closing("stop_phrase", true), ServerClosed("idle_timeout", 12.0)).state)
    }

    @Test fun closingTurnsTheMicOffBeforeSessionCloseGoesOut() {
        // D14: nothing said after the stop phrase reaches the voice while session.closed is awaited.
        assertEquals(MuteMic, next(up, Stop("stop_phrase")).effects.first())
        assertEquals(MuteMic, next(Starting(), Stop("left_chat")).effects.first())
    }

    @Test fun onlyALostAudioFocusWhileStartingKeepsItsReasonEveryOtherLostStartIsAFailedStart() {
        // D13: another app has the audio, so the phone-voice fallback that follows start_failed would not help.
        val lostFocus = next(Starting("n"), TransportLost(LiveSession.AUDIO_FOCUS_LOST))
        assertEquals(Ended("audio_focus_lost", 0), lostFocus.state)
        assertEquals(Ended("start_failed", 0), next(Starting("n"), TransportLost(LiveSession.CONNECTION_LOST)).state)
        assertEquals(Ended("start_failed", 0), next(Starting(), TransportLost("something_else")).state)
    }

    @Test fun theSessionCountsAsUpOnlyOnceStartedAndUntilTheEnd() {
        assertFalse(Idle().isUp)
        assertFalse(Starting().isUp)
        assertTrue(up.isUp)
        assertTrue(closingUp.isUp)
        assertFalse(closingNeverUp.isUp)
        assertFalse(done.isUp)
    }
}
