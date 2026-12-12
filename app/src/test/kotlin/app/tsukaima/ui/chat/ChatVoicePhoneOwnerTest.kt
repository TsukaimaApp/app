package app.tsukaima.ui.chat

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import app.tsukaima.domain.chat.ChatItem
import app.tsukaima.domain.device.DevicePrompt
import app.tsukaima.domain.livevoice.FakeLiveTransport
import app.tsukaima.domain.livevoice.LiveTransport
import app.tsukaima.domain.voice.FakeSpeechInput
import app.tsukaima.domain.voice.FakeSpeechOutput
import app.tsukaima.domain.voice.PhoneVoiceOwner
import app.tsukaima.domain.voice.SpeechInput
import app.tsukaima.domain.voice.SpeechOutput
import app.tsukaima.domain.voice.VoiceMode
import app.tsukaima.domain.voice.VoicePhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * One phone voice per process: two chats (the in-app voice screen and the assistant sheet) share one speech output
 * and one [PhoneVoiceOwner]; the newer phone-voice open closes the older one, a live open takes nothing over.
 * Steps run with `runCurrent`, never until idle: virtual time would run out the in-app listen window (and a live
 * session's meter never idles).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatVoicePhoneOwnerTest {
    private val output = FakeSpeechOutput()
    private val phoneVoice = PhoneVoiceOwner()

    /** The voice members [ChatVoice] uses; everything else is unexpected. */
    private class Backend(private val input: SpeechInput, private val output: SpeechOutput) : ChatBackend by unexpected() {
        val live = FakeLiveTransport()
        override fun speechInput() = input
        override fun speechOutput() = output
        override fun toast(text: String) = Unit
        override fun liveTransport(): LiveTransport = live
        override fun startLiveService(): Long? = 1L
        override fun stopLiveService(generation: Long) = true
        override val liveVoiceOpen = MutableStateFlow(false)
        override val liveVoiceSeconds = MutableStateFlow(0)
        override val devicePrompt = MutableStateFlow<DevicePrompt?>(null)
    }

    /** One chat's voice: its own recogniser and state, the shared [output] and [phoneVoice]. */
    private inner class Chat(scope: TestScope, onTakenOver: (() -> Unit)? = null) {
        val input = FakeSpeechInput()
        val backend = Backend(input, output)
        val state = MutableStateFlow(ChatUiState())
        val voice = ChatVoice(
            backend, scope.backgroundScope, state, { _, _ -> true }, MutableStateFlow(ChatHistory.Loaded),
            phoneVoice = phoneVoice, onTakenOver = onTakenOver, liveVoice = PhoneVoiceOwner(),
        )

        fun open(engine: VoiceEngine = VoiceEngine.Chained) = voice.open(VoiceMode.InApp, {}, engine = engine)

        fun reply(id: String, text: String) = state.update {
            it.copy(chat = it.chat.copy(items = it.chat.items + ChatItem.AssistantMessage(id, text, false, null)))
        }
    }

    @Test fun aSingleSessionOpensAndClosesAsBefore() = runTest {
        var takenOver = 0
        val a = Chat(this) { takenOver++ }
        a.open()
        runCurrent()
        assertNotNull(a.state.value.voice)
        assertTrue(a.input.active)
        a.voice.close()
        runCurrent()
        assertNull(a.state.value.voice)
        assertFalse(a.input.active)
        assertEquals(1, output.stopped)

        Chat(this).open() // a's close let go of the claim
        runCurrent()
        assertEquals(0, takenOver)
    }

    @Test fun aSecondPhoneOpenClosesTheFirstAndKeepsItsOwnSpeechHook() = runTest {
        val a = Chat(this)
        val b = Chat(this)
        a.open()
        runCurrent()
        assertTrue(a.input.active)

        b.open()
        runCurrent()
        assertNull(a.state.value.voice) // closed, as leaving its screen does
        assertFalse(a.input.active)
        assertEquals(1, output.stopped) // a's controller stopped and let go of the speech
        assertNotNull(b.state.value.voice)
        assertTrue(b.input.active)

        // b's interruption hook on the shared output is the live one: a's stop() ran before b started.
        b.reply("r1", "Hello there.")
        runCurrent()
        assertEquals(listOf("Hello there."), output.spoken)
        output.loseFocus()
        runCurrent()
        assertEquals(VoicePhase.Idle, b.state.value.voice?.phase) // rests, as a focus loss mid-speech does
        assertFalse(b.input.active)
    }

    @Test fun closingTheTakenOverChatAgainLeavesTheNewerOneOpenAndHolding() = runTest {
        var bTakenOver = 0
        val a = Chat(this)
        val b = Chat(this) { bTakenOver++ }
        a.open()
        b.open()
        runCurrent()
        a.voice.close() // stale: a no longer runs anything
        runCurrent()
        assertNotNull(b.state.value.voice)
        assertTrue(b.input.active)

        a.open() // b still held the claim, so a's new open takes it over
        assertEquals(1, bTakenOver)
    }

    @Test fun aLiveOpenDoesNotTakeOverAPhoneVoice() = runTest {
        val a = Chat(this)
        val b = Chat(this)
        a.open()
        runCurrent()
        b.open(VoiceEngine.Live("alloy"))
        runCurrent()
        assertNotNull(a.state.value.voice)
        assertTrue(a.input.active)
        assertEquals(0, output.stopped)
        assertTrue(b.voice.liveOpen)
        b.voice.dispose()
    }

    private companion object {
        fun unexpected(): ChatBackend =
            Proxy.newProxyInstance(ChatBackend::class.java.classLoader, arrayOf(ChatBackend::class.java)) { _, m, _ ->
                error("unexpected ChatBackend.${m.name}")
            } as ChatBackend
    }
}
