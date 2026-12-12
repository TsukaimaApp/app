package app.tsukaima.domain.voice

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import app.tsukaima.domain.chat.AgentStatus
import app.tsukaima.domain.chat.ChatItem
import app.tsukaima.domain.chat.ChatState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [VoiceController.claimTurn] (T3): a spoken turn the chat sends for the voice without a Final (the assistant sheet's
 * circled part of the screen) takes the next spoken turn's place. It carries the barge-in that came before it, so the
 * Final after it goes out not interrupted; it closes a mic that is open and sends nothing that mic heard; the loop
 * listens again only once the claimed turn ran and its reply was spoken; and before the controller started it does
 * nothing.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceControllerClaimTurnTest {
    private val scopes = mutableListOf<CoroutineScope>()

    @After fun tearDown() = scopes.forEach { it.cancel() }

    /** Every [VoiceController] send, in order: the text and its `interrupted` flag. */
    private val sends = mutableListOf<Pair<String, Boolean>>()

    private class Rig(val controller: VoiceController, val input: FakeSpeechInput, val output: FakeSpeechOutput, val chat: MutableStateFlow<ChatState>) {
        fun status(s: AgentStatus) = chat.update { it.copy(status = s) }
        fun add(item: ChatItem, status: AgentStatus) = chat.update { it.copy(items = it.items + item, status = status) }
    }

    private fun TestScope.rig(start: Boolean = true): Rig {
        val chat = MutableStateFlow(ChatState(items = listOf(ChatItem.UserMessage("u0", "earlier"))))
        val input = FakeSpeechInput()
        val output = FakeSpeechOutput()
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()).also { scopes += it }
        val c = VoiceController(input, output, scope, chat, { text, interrupted -> sends += text to interrupted; true }, VoiceMode.InApp, {}, { testScheduler.currentTime })
        if (start) c.start()
        advanceUntilIdle()
        return Rig(c, input, output, chat)
    }

    /** The user says [text]; the chat starts the turn as ChatViewModel.sendText would. */
    private fun TestScope.say(r: Rig, text: String) {
        r.input.emit(SpeechEvent.Final(text))
        advanceUntilIdle()
        r.status(AgentStatus.Thinking("flair"))
        advanceUntilIdle()
    }

    /** The turn's whole reply arrives and the chat goes Idle; the first sentence starts playing. */
    private fun TestScope.reply(r: Rig, id: String, text: String) {
        r.add(ChatItem.AssistantMessage(id, text, streaming = false, reasoning = null), AgentStatus.Idle)
        advanceUntilIdle()
    }

    /** The chat sends the claimed turn (ChatViewModel.sendScreenPart's startTurn): the status turns Thinking. */
    private fun TestScope.claimedTurnRuns(r: Rig) {
        r.status(AgentStatus.Thinking("flair"))
        advanceUntilIdle()
    }

    /** A reply is being spoken and the user taps the indicator (as sendScreenPart does for a reply read aloud). */
    private fun TestScope.bargeIn(r: Rig) {
        assertEquals(VoicePhase.Speaking, r.controller.state.value.phase)
        r.controller.tapIndicator()
        advanceUntilIdle()
    }

    @Test
    fun aClaimAfterABargeInReturnsTrueOnceAndTheNextSpokenFinalGoesOutNotInterrupted() = runTest {
        val r = rig()
        say(r, "tell me a story")
        reply(r, "a1", "Once. Upon. A time.")
        bargeIn(r)
        assertTrue(r.controller.interruptedSinceLastSend)

        assertTrue("the claimed turn carries the barge-in", r.controller.claimTurn())
        assertFalse(r.controller.interruptedSinceLastSend)
        assertFalse("only once", r.controller.claimTurn())
        advanceUntilIdle()

        claimedTurnRuns(r)
        reply(r, "a2", "That is a chart.")
        r.output.finishSpeaking()
        advanceUntilIdle()
        assertEquals(VoicePhase.Listening, r.controller.state.value.phase)
        say(r, "thanks")

        assertEquals(listOf("tell me a story" to false, "thanks" to false), sends)
    }

    @Test
    fun aClaimWithoutABargeInReturnsFalse() = runTest {
        val r = rig()
        say(r, "hello")
        reply(r, "a1", "Hi.")
        r.output.finishSpeaking()
        advanceUntilIdle()
        assertEquals(VoicePhase.Listening, r.controller.state.value.phase)

        assertFalse(r.controller.claimTurn())
        assertFalse(r.controller.interruptedSinceLastSend)
    }

    @Test
    fun aClaimWhileListeningClosesTheMicAndSendsNothingItHeard() = runTest {
        val r = rig()
        assertTrue(r.input.active)
        r.input.emit(SpeechEvent.Partial("what is"))
        advanceUntilIdle()
        val runs = r.input.listenCount

        r.controller.claimTurn()
        advanceUntilIdle()

        assertFalse("the mic is closed", r.input.active)
        assertEquals("", r.controller.state.value.heard)
        assertEquals(VoicePhase.Thinking, r.controller.state.value.phase)
        claimedTurnRuns(r)
        assertFalse("no new listen while the claimed turn runs", r.input.active)
        assertEquals(runs, r.input.listenCount)
        assertTrue("nothing that listen heard was sent", sends.isEmpty())
    }

    @Test
    fun afterTheClaimedTurnRanAndEndedListeningStartsAgain() = runTest {
        val r = rig()
        r.controller.claimTurn()
        advanceUntilIdle()
        claimedTurnRuns(r)
        assertFalse(r.input.active)

        reply(r, "a1", "A chart of sales.")
        assertEquals(VoicePhase.Speaking, r.controller.state.value.phase)
        assertFalse("not while the reply is spoken", r.input.active)
        r.output.finishSpeaking()
        advanceUntilIdle()

        assertEquals(VoicePhase.Listening, r.controller.state.value.phase)
        assertTrue(r.input.active)
        say(r, "and last year?")
        assertEquals(listOf("and last year?" to false), sends)
    }

    @Test
    fun aClaimOnAControllerThatIsNotStartedDoesNothing() = runTest {
        val r = rig(start = false)

        assertFalse(r.controller.claimTurn())
        advanceUntilIdle()
        assertFalse(r.input.active)
        assertEquals(0, r.input.listenCount)

        r.controller.start()
        advanceUntilIdle()
        assertEquals("the claim left nothing behind", VoicePhase.Listening, r.controller.state.value.phase)
        assertTrue(r.input.active)
    }
}
