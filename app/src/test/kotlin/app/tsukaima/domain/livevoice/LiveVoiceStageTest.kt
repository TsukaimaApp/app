package app.tsukaima.domain.livevoice

import app.tsukaima.domain.chat.ChatItem
import app.tsukaima.domain.chat.ChatState
import app.tsukaima.domain.voice.LiveInfo
import app.tsukaima.domain.voice.VoicePhase
import kotlinx.coroutines.CancellationException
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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [LiveVoiceController] driving the [LiveSession] stage: the sm-b22 mute re-apply, the sm-b23 end of a closing
 * session, a start job that outlives `session.started`, and the end firing once when [LiveVoiceController.stop] or
 * [LiveVoiceController.start] is called again from `onEnded`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LiveVoiceStageTest {
    private val scopes = mutableListOf<CoroutineScope>()

    /** Records every `setMicMuted` call; everything else is the [fake]'s. */
    private class MicTransport(val fake: FakeLiveTransport = FakeLiveTransport()) : LiveTransport by fake {
        val mic = mutableListOf<Boolean>()
        override fun setMicMuted(muted: Boolean) {
            mic += muted
            fake.setMicMuted(muted)
        }
    }

    /** A transport whose event stream completes when the test closes [channel]. */
    private class CompletingTransport(val fake: FakeLiveTransport = FakeLiveTransport()) : LiveTransport by fake {
        val channel = Channel<LiveEvent>(Channel.UNLIMITED)
        override val events: Flow<LiveEvent> = channel.receiveAsFlow()
    }

    /** A transport whose start waits for [gate] and records whether it was cancelled while waiting. */
    private class GatedTransport(val fake: FakeLiveTransport = FakeLiveTransport()) : LiveTransport by fake {
        val gate = CompletableDeferred<Unit>()
        var cancelled = false
        override suspend fun start(history: List<LiveHistoryMessage>) {
            try {
                gate.await()
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            }
        }
    }

    private class Rig(val controller: LiveVoiceController, val fake: FakeLiveTransport, val ended: List<Pair<String, Int>>) {
        val state get() = controller.state.value
    }

    private fun liveTest(body: suspend TestScope.() -> Unit) = runTest {
        try {
            body()
        } finally {
            scopes.forEach { it.cancel() }
        }
    }

    private fun TestScope.rig(
        transport: LiveTransport,
        fake: FakeLiveTransport,
        onEnded: (LiveVoiceController) -> Unit = {},
    ): Rig {
        val ended = mutableListOf<Pair<String, Int>>()
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()).also { scopes += it }
        lateinit var c: LiveVoiceController
        c = LiveVoiceController(
            transport = transport,
            scope = scope,
            chat = MutableStateFlow(ChatState(items = listOf(ChatItem.UserMessage("u0", "earlier")))),
            voiceName = "marin",
            send = { _, _, _ -> true },
            interrupt = {},
            onEnded = { reason, seconds ->
                ended += reason to seconds
                onEnded(c)
            },
            now = { testScheduler.currentTime },
        )
        c.start(emptyList())
        runCurrent()
        return Rig(c, fake, ended)
    }

    private fun TestScope.event(r: Rig, e: LiveEvent) {
        r.fake.emit(e)
        runCurrent()
    }

    private fun TestScope.advance(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    // ---- sm-b22 ----------------------------------------------------------------------------------

    @Test fun aMuteTappedWhileStartingMutesTheTrackAndTellsTheServerAgainOnceTheSessionIsUp() = liveTest {
        val t = MicTransport()
        val r = rig(t, t.fake)
        t.fake.channelOpen = false // the data channel is not open yet while starting
        r.controller.setMuted(true)
        runCurrent()
        assertTrue(t.fake.sent.isEmpty())
        t.fake.channelOpen = true
        event(r, LiveEvent.Started("s1"))
        assertEquals(listOf(true, true), t.mic)
        assertEquals("""{"type":"session.input_audio.mute","event_id":"mute_2"}""", t.fake.sent.single().toString())
        assertEquals(VoicePhase.Muted, r.state.phase)
        assertTrue(r.state.muted)
    }

    @Test fun aSessionThatComesUpUnmutedSendsNoExtraMuteEvent() = liveTest {
        val t = MicTransport()
        val r = rig(t, t.fake)
        event(r, LiveEvent.Started("s1"))
        assertTrue(t.mic.isEmpty())
        assertTrue(t.fake.sent.isEmpty())
        assertEquals(VoicePhase.Listening, r.state.phase)
    }

    @Test fun aMuteTappedAndUndoneWhileStartingIsNotAppliedOnceTheSessionIsUp() = liveTest {
        val t = MicTransport()
        val r = rig(t, t.fake)
        r.controller.setMuted(true)
        r.controller.setMuted(false)
        runCurrent()
        val before = t.fake.sent.size
        event(r, LiveEvent.Started("s1"))
        assertEquals(listOf(true, false), t.mic)
        assertEquals(before, t.fake.sent.size)
    }

    // ---- sm-b23 ----------------------------------------------------------------------------------

    @Test fun aTransportLostWhileAStopWaitsForSessionClosedEndsWithTheStopReasonAndTheMeter() = liveTest {
        val t = FakeLiveTransport()
        val r = rig(t, t)
        event(r, LiveEvent.Started("s1"))
        advance(3_000)
        r.controller.stop("stop_phrase")
        runCurrent()
        event(r, LiveEvent.Lost("connection_lost"))
        assertEquals(listOf("stop_phrase" to 3), r.ended)
        assertEquals(LiveInfo("marin", 3, "stop_phrase"), r.state.live)
        assertTrue(t.closed)
    }

    @Test fun theEventStreamEndingWhileAStopWaitsForSessionClosedEndsWithTheStopReason() = liveTest {
        val t = CompletingTransport()
        val r = rig(t, t.fake)
        t.channel.trySend(LiveEvent.Started("s1"))
        runCurrent()
        advance(2_000)
        r.controller.stop("left_chat")
        runCurrent()
        t.channel.close()
        runCurrent()
        assertEquals(listOf("left_chat" to 2), r.ended)
        assertTrue(t.fake.closed)
    }

    @Test fun theServersSessionClosedWhileAStopWaitsStillBringsItsOwnReasonAndUsage() = liveTest {
        val t = FakeLiveTransport()
        val r = rig(t, t)
        event(r, LiveEvent.Started("s1"))
        advance(3_000)
        r.controller.stop("stop_phrase")
        runCurrent()
        event(r, LiveEvent.Closed("idle_timeout", 5.0))
        assertEquals(listOf("idle_timeout" to 5), r.ended)
    }

    @Test fun aTransportLostWhileUpEndsWithItsOwnReasonAndTheMeter() = liveTest {
        val t = FakeLiveTransport()
        val r = rig(t, t)
        event(r, LiveEvent.Started("s1"))
        advance(4_000)
        event(r, LiveEvent.Lost("audio_focus_lost"))
        assertEquals(listOf("audio_focus_lost" to 4), r.ended)
        assertTrue(t.sent.isEmpty())
    }

    @Test fun aConnectionLostWhileStartingIsAFailedStart() = liveTest {
        val t = FakeLiveTransport().apply { startGate = CompletableDeferred() }
        val r = rig(t, t)
        event(r, LiveEvent.Lost("connection_lost"))
        assertEquals(listOf("start_failed" to 0), r.ended)
    }

    @Test fun anAudioFocusLostWhileStartingEndsWithThatReasonNotAFailedStart() = liveTest {
        // D13: the chat must not fall back to phone voice; the screen names the lost audio instead.
        val t = FakeLiveTransport().apply { startGate = CompletableDeferred() }
        val r = rig(t, t)
        event(r, LiveEvent.Lost("audio_focus_lost"))
        assertEquals(listOf("audio_focus_lost" to 0), r.ended)
        assertEquals(LiveInfo("marin", 0, "audio_focus_lost"), r.state.live)
        assertTrue(t.closed)
    }

    // ---- the start job and the end -------------------------------------------------------------------

    @Test fun aSessionStartedBeforeTransportStartReturnsLeavesTheStartRunningAndTheSessionUp() = liveTest {
        val t = GatedTransport()
        val r = rig(t, t.fake)
        event(r, LiveEvent.Started("s1"))
        assertFalse(t.cancelled)
        assertEquals(VoicePhase.Listening, r.state.phase)
        t.gate.complete(Unit)
        runCurrent()
        advance(LiveVoiceController.START_TIMEOUT_MS + 1)
        assertFalse(t.cancelled)
        assertTrue(r.ended.isEmpty())
        assertFalse(t.fake.closed)
        assertEquals(VoicePhase.Listening, r.state.phase)
    }

    @Test fun aStopOrStartCalledFromOnEndedIsRefusedAndTheEndFiresOnce() = liveTest {
        val t = FakeLiveTransport()
        val r = rig(t, t, onEnded = { c ->
            c.stop("again")
            c.start(emptyList())
        })
        event(r, LiveEvent.Started("s1"))
        t.channelOpen = false
        r.controller.stop("left_chat") // refused close: ends inside the stop, no close timer armed after it
        advance(LiveVoiceController.CLOSE_TIMEOUT_MS + LiveVoiceController.START_TIMEOUT_MS)
        assertEquals(listOf("left_chat" to 0), r.ended)
        assertEquals(LiveInfo("marin", 0, "left_chat"), r.state.live)
    }
}
