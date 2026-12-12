package app.tsukaima.ui.chat

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import app.tsukaima.domain.device.DevicePrompt
import app.tsukaima.domain.device.DeviceRequest
import app.tsukaima.domain.livevoice.FakeLiveTransport
import app.tsukaima.domain.livevoice.LiveEvent
import app.tsukaima.domain.livevoice.LiveTransport
import app.tsukaima.domain.voice.FakeSpeechInput
import app.tsukaima.domain.voice.FakeSpeechOutput
import app.tsukaima.domain.voice.PhoneVoiceOwner
import app.tsukaima.domain.voice.SpeechInput
import app.tsukaima.domain.voice.SpeechOutput
import app.tsukaima.domain.voice.VoiceMode
import app.tsukaima.domain.voice.WAITING_SAY
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * One live voice session per process (D11): two chats (the in-app voice screen and the assistant sheet) share one
 * live owner, one live service and one phone access card; the newer live open closes the older session through its
 * usual close, and the older one's late end leaves the newer one's service running. Also D10 spoken: an open engine
 * says once per phone access request that it needs an answer on screen. Steps run with `runCurrent` (a live
 * session's meter never idles).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatVoiceLiveOwnerTest {
    private val output = FakeSpeechOutput(instant = true)
    private val phoneVoice = PhoneVoiceOwner()
    private val liveVoice = PhoneVoiceOwner()

    /** What the app keeps once per process: the live service's generations, its flags, the phone access card. */
    private class Shared {
        private var latestService = 0L
        val started = mutableListOf<Long>()
        val stopped = mutableListOf<Long>()
        val liveVoiceOpen = MutableStateFlow(false)
        val liveVoiceSeconds = MutableStateFlow(0)
        val devicePrompt = MutableStateFlow<DevicePrompt?>(null)

        fun start(): Long = (++latestService).also { started += it }

        /** As `AppContainer.stopLiveService`: only the newest session's end stops the service. */
        fun stop(generation: Long): Boolean {
            stopped += generation
            return generation == latestService
        }
    }

    private val shared = Shared()

    /** The voice members [ChatVoice] uses; everything else is unexpected. */
    private class Backend(private val input: SpeechInput, private val output: SpeechOutput, private val shared: Shared) :
        ChatBackend by unexpected() {
        val transports = mutableListOf<FakeLiveTransport>()
        val toasts = mutableListOf<String>()
        override fun speechInput() = input
        override fun speechOutput() = output
        override fun toast(text: String) {
            toasts += text
        }
        override fun liveTransport(): LiveTransport = FakeLiveTransport().also { transports += it }
        override fun startLiveService(): Long? = shared.start()
        override fun stopLiveService(generation: Long) = shared.stop(generation)
        override val liveVoiceOpen get() = shared.liveVoiceOpen
        override val liveVoiceSeconds get() = shared.liveVoiceSeconds
        override val devicePrompt get() = shared.devicePrompt
    }

    /** One chat's voice: its own recogniser, state and transports, the shared output, owners and service. */
    private inner class Chat(scope: TestScope) {
        val input = FakeSpeechInput()
        val backend = Backend(input, output, shared)
        val state = MutableStateFlow(ChatUiState())
        val voice = ChatVoice(
            backend, scope.backgroundScope, state, { _, _ -> true }, MutableStateFlow(ChatHistory.Loaded),
            phoneVoice = phoneVoice, liveVoice = liveVoice,
        )
        val transport get() = backend.transports.last()

        fun open(engine: VoiceEngine, mode: VoiceMode = VoiceMode.InApp, onApprovalNeeded: () -> Unit = {}) =
            voice.open(mode, onApprovalNeeded, engine = engine)
    }

    private val live = VoiceEngine.Live("marin")

    private fun TestScope.openLive(chat: Chat) {
        chat.open(live)
        runCurrent()
        chat.transport.emit(LiveEvent.Started("ls-${chat.backend.transports.size}"))
        runCurrent()
    }

    private fun FakeLiveTransport.says(): List<String> = sent
        .filter { it["type"] == JsonPrimitive("session.commentary.append") }
        .map { (it["content"] as JsonPrimitive).content }

    private fun prompt(id: String, lease: String = "lease-1") = DevicePrompt(
        request = DeviceRequest(id, "health.read", JsonObject(emptyMap()), lease, 0.0),
        title = "Health data", tool = "mobile_health", chips = listOf("Steps"), facts = emptyList(),
        keys = setOf("health.read:steps"),
    )

    // ---- D11 ----------------------------------------------------------------------------------------

    @Test fun aSecondLiveOpenClosesTheFirstAndItsLateEndLeavesTheNewerServiceRunning() = runTest {
        val a = Chat(this)
        val b = Chat(this)
        openLive(a)
        val aFirst = a.transport
        assertTrue(shared.liveVoiceOpen.value)

        openLive(b) // the assistant sheet opens live voice over the in-app session
        assertNull("the older screen closes as leaving it does", a.state.value.voice)
        assertEquals("session.close", aFirst.sentTypes.last())
        assertTrue("it ends gracefully, waiting for session.closed", a.voice.ending)
        assertTrue(b.voice.liveOpen)
        assertNotNull(b.transport.startedWith)
        assertEquals(listOf(1L, 2L), shared.started)

        aFirst.emit(LiveEvent.Closed("close_requested", 3.0))
        runCurrent()
        assertEquals("the older session's service token is stopped", listOf(1L), shared.stopped)
        assertTrue("the newer session's service keeps running", shared.liveVoiceOpen.value)
        assertTrue(b.voice.liveOpen)
        assertNotNull(b.state.value.voice)
        assertFalse(b.transport.closed)

        // The other way round: the first chat opens again and takes the session back.
        openLive(a)
        assertNull(b.state.value.voice)
        assertEquals("session.close", b.transport.sentTypes.last())
        assertTrue(a.voice.liveOpen)
        b.transport.emit(LiveEvent.Closed("close_requested", 5.0))
        runCurrent()
        assertEquals(listOf(1L, 2L), shared.stopped)
        assertTrue(shared.liveVoiceOpen.value)
        assertFalse(a.transport.closed)
        a.voice.dispose()
        b.voice.dispose()
    }

    @Test fun aClosedOrDroppedSessionLetsGoSoTheNextOpenClosesNothing() = runTest {
        val a = Chat(this)
        val b = Chat(this)
        openLive(a)
        a.voice.close()
        runCurrent()
        a.transport.emit(LiveEvent.Closed("close_requested", 1.0))
        runCurrent()
        openLive(b)
        assertTrue(b.voice.liveOpen)

        // b's session drops: its screen rests on the reason line, and a new open elsewhere leaves that screen alone.
        b.transport.emit(LiveEvent.Closed("connection_lost", null))
        runCurrent()
        openLive(a)
        assertNotNull("a dropped session's reason line stays", b.state.value.voice)
        assertEquals("connection_lost", b.state.value.voice?.live?.ended)
        assertTrue(a.voice.liveOpen)
        a.voice.dispose()
        b.voice.dispose()
    }

    @Test fun aPhoneOpenDoesNotDisturbALiveHolderAndALiveOpenDoesNotDisturbAPhoneVoice() = runTest {
        val a = Chat(this)
        val b = Chat(this)
        val c = Chat(this)
        openLive(a)
        b.open(VoiceEngine.Chained)
        runCurrent()
        assertTrue(a.voice.liveOpen)
        assertFalse("session.close" in a.transport.sentTypes)
        assertNotNull(b.state.value.voice)
        assertTrue(b.input.active)

        openLive(c) // the live holder is still a: it closes, the phone voice in b stays
        assertEquals("session.close", a.transport.sentTypes.last())
        assertNotNull(b.state.value.voice)
        assertTrue(b.input.active)
        a.voice.dispose()
        b.voice.dispose()
        c.voice.dispose()
    }

    // ---- D10 spoken ------------------------------------------------------------------------------------

    @Test fun thePhoneEngineSaysOncePerPhoneAccessRequestThatItNeedsAnAnswerOnScreen() = runTest {
        var approvals = 0
        val a = Chat(this)
        a.open(VoiceEngine.Chained, VoiceMode.Assist) { approvals++ }
        runCurrent()
        shared.devicePrompt.value = prompt("r1")
        runCurrent()
        assertEquals(listOf(WAITING_SAY), output.spoken)

        shared.devicePrompt.value = prompt("r1", lease = "lease-2") // the same request claimed again
        runCurrent()
        assertEquals(1, output.spoken.size)

        shared.devicePrompt.value = null
        runCurrent()
        shared.devicePrompt.value = prompt("r2")
        runCurrent()
        assertEquals(listOf(WAITING_SAY, WAITING_SAY), output.spoken)
        assertEquals("the card is in the voice UI: nothing is opened for it", 0, approvals)
        assertFalse("That needs your approval. I’ve opened it in Tsukaima." in output.spoken)

        a.voice.close()
        runCurrent()
        shared.devicePrompt.value = prompt("r3")
        runCurrent()
        assertEquals("closed voice says nothing", 2, output.spoken.size)
    }

    @Test fun thePhoneEngineInAppSaysItToo() = runTest {
        val a = Chat(this)
        a.open(VoiceEngine.Chained)
        runCurrent()
        shared.devicePrompt.value = prompt("r1")
        runCurrent()
        assertEquals(listOf(WAITING_SAY), output.spoken)
        a.voice.close()
    }

    @Test fun theLiveEngineSaysACardAlreadyShowingOnceTheSessionIsUpAndEachNewOneOnce() = runTest {
        shared.devicePrompt.value = prompt("r1") // showing before voice opens
        val a = Chat(this)
        a.open(live)
        runCurrent()
        assertTrue("nothing is said while connecting", a.transport.says().isEmpty())

        a.transport.emit(LiveEvent.Started("ls-1"))
        runCurrent()
        assertEquals(listOf(WAITING_SAY), a.transport.says())
        val say = a.transport.sent.single { it["type"] == JsonPrimitive("session.commentary.append") }
        assertEquals(JsonNull, say["delegation_id"])

        shared.devicePrompt.value = prompt("r1", lease = "lease-2")
        runCurrent()
        assertEquals(1, a.transport.says().size)

        shared.devicePrompt.value = prompt("r2")
        runCurrent()
        assertEquals(listOf(WAITING_SAY, WAITING_SAY), a.transport.says())
        a.voice.dispose()
    }

    private companion object {
        fun unexpected(): ChatBackend =
            Proxy.newProxyInstance(ChatBackend::class.java.classLoader, arrayOf(ChatBackend::class.java)) { _, m, _ ->
                error("unexpected ChatBackend.${m.name}")
            } as ChatBackend
    }
}
