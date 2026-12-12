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
 * Baseline of how [VoiceController] marks a spoken turn after a barge-in, which a voice turn claim (a turn sent for the
 * voice from outside the controller, T3) must keep: the first spoken Final after the user cut the reply off goes out
 * with `interrupted = true`, exactly once; [VoiceController.interruptedSinceLastSend] is cleared by that send, the
 * next spoken turn without a barge-in goes out with `false`, and a later barge-in marks the turn after it again.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceControllerSpokenTurnBaselineTest {
    private val scopes = mutableListOf<CoroutineScope>()

    @After fun tearDown() = scopes.forEach { it.cancel() }

    /** Every [VoiceController] send, in order: the text and its `interrupted` flag. */
    private val sends = mutableListOf<Pair<String, Boolean>>()

    private class Rig(val controller: VoiceController, val input: FakeSpeechInput, val output: FakeSpeechOutput, val chat: MutableStateFlow<ChatState>) {
        fun status(s: AgentStatus) = chat.update { it.copy(status = s) }
        fun add(item: ChatItem, status: AgentStatus) = chat.update { it.copy(items = it.items + item, status = status) }
    }

    private fun TestScope.rig(): Rig {
        val chat = MutableStateFlow(ChatState(items = listOf(ChatItem.UserMessage("u0", "earlier"))))
        val input = FakeSpeechInput()
        val output = FakeSpeechOutput()
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()).also { scopes += it }
        val c = VoiceController(input, output, scope, chat, { text, interrupted -> sends += text to interrupted; true }, VoiceMode.InApp, {}, { testScheduler.currentTime })
        c.start()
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

    /** The user taps the indicator while the reply is spoken. */
    private fun TestScope.bargeIn(r: Rig) {
        assertEquals(VoicePhase.Speaking, r.controller.state.value.phase)
        r.controller.tapIndicator()
        advanceUntilIdle()
    }

    @Test
    fun theFirstSpokenFinalAfterABargeInIsSentInterruptedOnceAndThenTheMarkIsCleared() = runTest {
        val r = rig()
        say(r, "tell me a story")
        reply(r, "a1", "Once. Upon. A time.")
        assertFalse(r.controller.interruptedSinceLastSend)

        bargeIn(r)
        assertTrue(r.controller.interruptedSinceLastSend)
        assertEquals(VoicePhase.Listening, r.controller.state.value.phase)

        say(r, "something else")

        assertEquals(listOf("tell me a story" to false, "something else" to true), sends)
        assertFalse("the send cleared the mark", r.controller.interruptedSinceLastSend)
    }

    @Test
    fun theSpokenTurnAfterThatWithoutABargeInIsSentNotInterrupted() = runTest {
        val r = rig()
        say(r, "tell me a story")
        reply(r, "a1", "Once. Upon. A time.")
        bargeIn(r)
        say(r, "something else")

        reply(r, "a2", "Fine.")
        r.output.finishSpeaking()
        advanceUntilIdle()
        assertEquals(VoicePhase.Listening, r.controller.state.value.phase)
        say(r, "thanks")

        assertEquals(listOf("tell me a story" to false, "something else" to true, "thanks" to false), sends)
        assertFalse(r.controller.interruptedSinceLastSend)
    }

    @Test
    fun aLaterBargeInMarksTheTurnAfterItInterruptedAgain() = runTest {
        val r = rig()
        say(r, "tell me a story")
        reply(r, "a1", "Once. Upon. A time.")
        bargeIn(r)
        say(r, "something else")
        reply(r, "a2", "Fine. Here is another. It is long.")
        bargeIn(r)
        assertTrue(r.controller.interruptedSinceLastSend)

        say(r, "stop")

        assertEquals(listOf("tell me a story" to false, "something else" to true, "stop" to true), sends)
        assertFalse(r.controller.interruptedSinceLastSend)
    }
}
