package app.tsukaima.domain.livevoice

import app.tsukaima.domain.chat.ChatItem
import app.tsukaima.domain.chat.ChatState
import app.tsukaima.domain.voice.LiveInfo
import app.tsukaima.domain.voice.VoicePhase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The live session lifecycle as [LiveVoiceController] runs it today (Fresh, Starting, Up, Closing, Ended), pinned
 * before the session stage is made an explicit machine (sm-w13): how a start comes up or fails, how a stop closes,
 * how a close the transport reports while up ends the session, and what the seconds meter counts and reports.
 *
 * Deliberately not pinned here, because sm-w13 is meant to change them: a mute tapped while Starting (sm-b22), and a
 * Closed the transport makes itself while Closing (sm-b23). The voice phase during Closing is left out too (the phase
 * projection is part of the same unit).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LiveVoiceLifecycleBaselineTest {
    private val scopes = mutableListOf<CoroutineScope>()

    private val history = listOf(
        LiveHistoryMessage(role = "user", content = listOf(LiveHistoryMessage.Part("input_text", "earlier"))),
    )

    private class Rig(
        val controller: LiveVoiceController,
        val transport: FakeLiveTransport,
        val ended: MutableList<Pair<String, Int>>,
    ) {
        val state get() = controller.state.value
    }

    /**
     * A transport whose event stream completes when the test closes [channel], as the real one's does when it is torn
     * down; everything else is the [fake]'s.
     */
    private class CompletingTransport(val fake: FakeLiveTransport = FakeLiveTransport()) : LiveTransport by fake {
        val channel = Channel<LiveEvent>(Channel.UNLIMITED)
        override val events: Flow<LiveEvent> = channel.receiveAsFlow()
    }

    /** Runs [body] and cancels the controllers' scopes before runTest drains (the meter loops forever). */
    private fun liveTest(body: suspend TestScope.() -> Unit) = runTest {
        try {
            body()
        } finally {
            scopes.forEach { it.cancel() }
        }
    }

    private fun TestScope.rig(
        transport: LiveTransport = FakeLiveTransport(),
        fake: FakeLiveTransport = transport as? FakeLiveTransport ?: (transport as CompletingTransport).fake,
        start: Boolean = true,
        started: Boolean = false,
    ): Rig {
        val chat = MutableStateFlow(ChatState(items = listOf(ChatItem.UserMessage("u0", "earlier"))))
        val ended = mutableListOf<Pair<String, Int>>()
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()).also { scopes += it }
        val c = LiveVoiceController(
            transport = transport,
            scope = scope,
            chat = chat,
            voiceName = "marin",
            send = { _, _, _ -> true },
            interrupt = {},
            onEnded = { reason, seconds -> ended += reason to seconds },
            now = { testScheduler.currentTime },
        )
        if (start) {
            c.start(history)
            runCurrent()
        }
        val r = Rig(c, fake, ended)
        if (started) event(r, LiveEvent.Started("s1"))
        return r
    }

    private fun TestScope.event(r: Rig, e: LiveEvent) {
        r.transport.emit(e)
        runCurrent()
    }

    private fun TestScope.advance(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    // ---- start -----------------------------------------------------------------------------------

    @Test fun aStartShowsConnectingUntilSessionStartedThenTheSessionIsUpAndListening() = liveTest {
        val r = rig()
        assertEquals(history, r.transport.startedWith)
        assertEquals(VoicePhase.Idle, r.state.phase)
        assertEquals("Connecting…", r.state.caption)
        assertEquals(LiveInfo("marin", 0), r.state.live)
        assertEquals(1, r.state.startIndex) // earlier chat items stay out of the voice transcript

        event(r, LiveEvent.Started("s1"))
        assertEquals(VoicePhase.Listening, r.state.phase)
        assertEquals("", r.state.caption)
        assertEquals(LiveInfo("marin", 0), r.state.live)
        assertTrue(r.ended.isEmpty())
        assertFalse(r.transport.closed)
        assertTrue(r.transport.sent.isEmpty()) // coming up sends nothing

        // Once up, the start timeout no longer applies.
        advance(LiveVoiceController.START_TIMEOUT_MS * 2)
        assertTrue(r.ended.isEmpty())
        assertFalse(r.transport.closed)
        assertEquals(VoicePhase.Listening, r.state.phase)
    }

    @Test fun aSessionStartedThatArrivesWhileTransportStartIsStillRunningIsNotMissed() = liveTest {
        val t = FakeLiveTransport().apply { startGate = CompletableDeferred() }
        val r = rig(transport = t)
        event(r, LiveEvent.Started("s1"))
        assertEquals(VoicePhase.Listening, r.state.phase)
        t.startGate?.complete(Unit)
        runCurrent()
        advance(LiveVoiceController.START_TIMEOUT_MS + 1)
        assertTrue(r.ended.isEmpty())
        assertFalse(t.closed)
    }

    @Test fun aStartThatThrowsEndsStartFailedAtOnceWithZeroSeconds() = liveTest {
        val t = FakeLiveTransport().apply { startResult = Result.failure(LiveStartException("mic denied")) }
        val r = rig(transport = t)
        assertEquals(listOf("start_failed" to 0), r.ended)
        assertTrue(t.closed)
        assertTrue(t.sent.isEmpty())
        assertEquals(VoicePhase.Idle, r.state.phase)
        assertEquals("", r.state.caption)
        assertEquals(LiveInfo("marin", 0, "start_failed"), r.state.live)
    }

    @Test fun theStartTimeoutCountsFromWhenTransportStartReturns() = liveTest {
        val t = FakeLiveTransport().apply { startGate = CompletableDeferred() }
        val r = rig(transport = t)
        advance(10_000) // the connect itself takes ten seconds
        assertTrue(r.ended.isEmpty())
        t.startGate?.complete(Unit)
        runCurrent()
        advance(LiveVoiceController.START_TIMEOUT_MS - 1)
        assertTrue(r.ended.isEmpty())
        assertFalse(t.closed)
        advance(1)
        assertEquals(listOf("start_failed" to 0), r.ended)
        assertTrue(t.closed)
        assertEquals(LiveInfo("marin", 0, "start_failed"), r.state.live)
    }

    @Test fun aSecondSessionStartedWhileUpChangesNothingAndDoesNotRestartTheMeter() = liveTest {
        val r = rig(started = true)
        advance(3_000)
        assertEquals(3, r.state.live?.seconds)
        event(r, LiveEvent.Started("s2"))
        advance(1_000)
        assertEquals(4, r.state.live?.seconds)
        assertEquals(VoicePhase.Listening, r.state.phase)
        assertTrue(r.ended.isEmpty())
    }

    @Test fun theEventStreamEndingBeforeSessionStartedIsAStartFailure() = liveTest {
        val t = CompletingTransport()
        val r = rig(transport = t)
        t.channel.close()
        runCurrent()
        assertEquals(listOf("start_failed" to 0), r.ended)
        assertTrue(t.fake.closed)
        advance(LiveVoiceController.START_TIMEOUT_MS + 1)
        assertEquals(1, r.ended.size)
    }

    // ---- the meter -------------------------------------------------------------------------------

    @Test fun theMeterCountsWholeSecondsFromSessionStarted() = liveTest {
        val r = rig()
        advance(500) // seconds count from session.started, not from start()
        event(r, LiveEvent.Started("s1"))
        assertEquals(0, r.state.live?.seconds)
        advance(999)
        assertEquals(0, r.state.live?.seconds)
        advance(1)
        assertEquals(1, r.state.live?.seconds)
        advance(60_000)
        assertEquals(61, r.state.live?.seconds)
    }

    @Test fun theMeterDoesNotRunBeforeSessionStarted() = liveTest {
        val t = FakeLiveTransport().apply { startGate = CompletableDeferred() }
        val r = rig(transport = t)
        advance(5_000)
        assertEquals(LiveInfo("marin", 0), r.state.live)
    }

    @Test fun theMeterKeepsCountingWhileAStopWaitsForSessionClosed() = liveTest {
        val r = rig(started = true)
        advance(2_500)
        assertEquals(2, r.state.live?.seconds)
        r.controller.stop("left_chat")
        runCurrent()
        advance(5_000)
        assertEquals(7, r.state.live?.seconds)
        assertTrue(r.ended.isEmpty())
    }

    @Test fun theMeterStopsAtTheEnd() = liveTest {
        val r = rig(started = true)
        advance(3_000)
        event(r, LiveEvent.Closed("connection_lost", null))
        advance(10_000)
        assertEquals(LiveInfo("marin", 3, "connection_lost"), r.state.live)
    }

    // ---- stop ------------------------------------------------------------------------------------

    @Test fun aStopWhileUpSendsCloseOnceAndEndsOnTheServersClosedWithItsReasonAndUsage() = liveTest {
        val r = rig(started = true)
        advance(4_000)
        r.controller.stop("left_chat")
        r.controller.stop("left_chat") // idempotent while closing
        runCurrent()
        assertEquals("""{"type":"session.close"}""", r.transport.sent.single().toString())
        assertTrue(r.ended.isEmpty()) // waits for session.closed
        assertFalse(r.transport.closed)

        event(r, LiveEvent.Closed("close_requested", 2.6)) // the server's reason and usage win
        assertEquals(listOf("close_requested" to 3), r.ended)
        assertTrue(r.transport.closed)
        assertEquals(VoicePhase.Idle, r.state.phase)
        assertEquals(LiveInfo("marin", 3, "close_requested"), r.state.live)

        advance(LiveVoiceController.CLOSE_TIMEOUT_MS + 1) // the close timeout died with the session
        assertEquals(1, r.ended.size)
        r.controller.stop()
        runCurrent()
        assertEquals(1, r.transport.sent.size)
    }

    @Test fun aSessionClosedWithoutUsageAfterAStopReportsTheMetersSeconds() = liveTest {
        val r = rig(started = true)
        advance(4_000)
        r.controller.stop()
        runCurrent()
        event(r, LiveEvent.Closed("close_requested", null))
        assertEquals(listOf("close_requested" to 4), r.ended)
    }

    @Test fun aStopTheServerNeverAnswersEndsWithTheStopReasonAfterTheCloseTimeout() = liveTest {
        val r = rig(started = true)
        advance(2_500)
        r.controller.stop("left_chat")
        runCurrent()
        advance(LiveVoiceController.CLOSE_TIMEOUT_MS - 1)
        assertTrue(r.ended.isEmpty())
        assertFalse(r.transport.closed)
        advance(1)
        assertEquals("left_chat", r.ended.single().first)
        assertEquals(r.state.live?.seconds, r.ended.single().second) // the meter's value at the end
        assertTrue(r.transport.closed)
        assertEquals("left_chat", r.state.live?.ended)
        assertEquals(VoicePhase.Idle, r.state.phase)
    }

    @Test fun aStopWhileUpOnAChannelThatRefusesTheCloseEndsAtOnceWithTheMetersSeconds() = liveTest {
        val r = rig(started = true)
        advance(4_000)
        r.transport.channelOpen = false
        r.controller.stop("left_chat")
        assertEquals(listOf("left_chat" to 4), r.ended)
        assertTrue(r.transport.closed)
        assertEquals(LiveInfo("marin", 4, "left_chat"), r.state.live)
    }

    @Test fun aStopDuringTheStartWindowOnAClosedChannelEndsAtOnceAndNeverAsStartFailed() = liveTest {
        val t = FakeLiveTransport().apply { startGate = CompletableDeferred(); channelOpen = false }
        val r = rig(transport = t)
        r.controller.stop("left_chat")
        assertEquals(listOf("left_chat" to 0), r.ended)
        assertTrue(t.sent.isEmpty())
        assertTrue(t.closed)
        t.startResult = Result.failure(LiveStartException("502"))
        t.startGate?.complete(Unit)
        runCurrent()
        advance(LiveVoiceController.START_TIMEOUT_MS + 1)
        assertEquals(listOf("left_chat" to 0), r.ended)
    }

    @Test fun aStopBeforeStartEndsAtOnceWithoutSendingCloseAndALaterStartIsIgnored() = liveTest {
        val r = rig(start = false)
        r.controller.stop("left_chat")
        assertEquals(listOf("left_chat" to 0), r.ended)
        assertTrue(r.transport.sent.isEmpty())
        assertTrue(r.transport.closed)
        assertEquals(LiveInfo("marin", 0, "left_chat"), r.state.live)
        r.controller.start(history)
        runCurrent()
        assertNull(r.transport.startedWith)
        assertEquals(1, r.ended.size)
    }

    // ---- the transport closing while up ------------------------------------------------------------

    @Test fun aCloseTheTransportReportsWhileUpEndsWithItsReasonAndTheMetersSeconds() = liveTest {
        for (reason in listOf("connection_lost", "audio_focus_lost")) {
            val r = rig(started = true)
            advance(5_500)
            event(r, LiveEvent.Closed(reason, null))
            assertEquals(listOf(reason to 5), r.ended)
            assertTrue(r.transport.closed)
            assertTrue(r.transport.sent.isEmpty()) // no session.close: the session is already gone
            assertEquals(VoicePhase.Idle, r.state.phase)
            assertEquals("", r.state.heard)
            assertEquals("", r.state.caption)
            assertEquals(LiveInfo("marin", 5, reason), r.state.live)
        }
    }

    @Test fun aServerCloseWhileUpReportsItsUsageRoundedOrTheMeterWhenTheUsageIsNotAFiniteNumber() = liveTest {
        val cases = listOf(
            84.5 to 85,
            84.4 to 84,
            -4.0 to 0,
            Double.NaN to 3,
            Double.POSITIVE_INFINITY to 3,
        )
        for ((usage, expected) in cases) {
            val r = rig(started = true)
            advance(3_000)
            event(r, LiveEvent.Closed("idle_timeout", usage))
            assertEquals("usage $usage", listOf("idle_timeout" to expected), r.ended)
            assertEquals(LiveInfo("marin", expected, "idle_timeout"), r.state.live)
        }
    }

    @Test fun theEventStreamEndingWhileUpIsAConnectionLossWithTheMetersSeconds() = liveTest {
        val t = CompletingTransport()
        val r = rig(transport = t)
        t.channel.trySend(LiveEvent.Started("s1"))
        runCurrent()
        assertEquals(VoicePhase.Listening, r.state.phase)
        advance(2_000)
        t.channel.close()
        runCurrent()
        assertEquals(listOf("connection_lost" to 2), r.ended)
        assertTrue(t.fake.closed)
        assertEquals(LiveInfo("marin", 2, "connection_lost"), r.state.live)
    }

    // ---- after the end -----------------------------------------------------------------------------

    @Test fun afterTheEndOnEndedNeverFiresAgainAndNothingIsSent() = liveTest {
        val r = rig(started = true)
        advance(3_000)
        event(r, LiveEvent.Closed("connection_lost", null))
        r.transport.emit(LiveEvent.Started("s2"))
        r.transport.emit(LiveEvent.Closed("close_requested", 9.0))
        runCurrent()
        r.controller.stop("left_chat")
        r.controller.start(history)
        advance(LiveVoiceController.CLOSE_TIMEOUT_MS + LiveVoiceController.START_TIMEOUT_MS)
        assertEquals(listOf("connection_lost" to 3), r.ended)
        assertTrue(r.transport.sent.isEmpty())
        assertEquals(LiveInfo("marin", 3, "connection_lost"), r.state.live)
        assertEquals(VoicePhase.Idle, r.state.phase)
    }
}
