package app.tsukaima.ui.chat

import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.viewModelScope
import app.tsukaima.data.HermesState
import app.tsukaima.data.RecentIds
import app.tsukaima.data.api.FileDownload
import app.tsukaima.data.api.HermesJson
import app.tsukaima.data.api.ModelOptionsDto
import app.tsukaima.data.api.TranscriptionDto
import app.tsukaima.data.api.WorkspacesDto
import app.tsukaima.data.files.FileSaver
import app.tsukaima.data.gateway.ConnectionState
import app.tsukaima.data.gateway.Frame
import app.tsukaima.data.gateway.RpcException
import app.tsukaima.data.gateway.RpcTransport
import app.tsukaima.data.prefs.Settings
import app.tsukaima.domain.chat.AgentStatus
import app.tsukaima.domain.chat.ChatItem
import app.tsukaima.domain.voice.FakeSpeechInput
import app.tsukaima.domain.voice.FakeSpeechOutput
import app.tsukaima.domain.voice.VoiceLanguage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

/**
 * What a chat does today when Hermes, reachable and connected, refuses one of its calls, which the round-8 work on the
 * open and send paths (T7's bounded open retry, T8's ambiguous sends, T2's expired attachments) must keep:
 *
 * - A new chat whose `session.create` fails while the gateway is Connected shows why ([ChatUiState.openError], with a
 *   toast of the same text) and has no live session; Retry ([ChatViewModel.open]) asks again and, once Hermes creates
 *   the session, clears the error and binds the chat.
 * - A typed message whose `prompt.submit` is refused with an ordinary [RpcException] (not an expired attachment, not a
 *   resume the session needs) stays as a Not sent bubble, the composer stays empty, the status goes back to Idle and a
 *   toast says why; Retry ([ChatViewModel.retrySend]) submits the same text again and the bubble is sent.
 *
 * Deliberately not pinned: how often a failed create is asked before the error shows (a bounded retry may come), the
 * idempotency and submission keys, and the transcript's own copy of the open error.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelOpenFailureBaselineTest {
    private val live = "d4fb0dea"
    private val stored = "20261020_010916_48c967"

    private fun obj(s: String): JsonObject = HermesJson.parseToJsonElement(s).jsonObject

    /** Canned results per method (consumed in order, the last repeats); refusals that last, or that fire once. */
    private class Transport : RpcTransport {
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val results = mutableMapOf<String, ArrayDeque<JsonObject>>()

        /** Every call to the method fails with this server error until it is removed. */
        val refusing = mutableMapOf<String, RpcException>()

        /** One-shot: the next call to the method fails with this server error. */
        val refuseNext = mutableMapOf<String, RpcException>()

        fun on(method: String, vararg result: JsonObject) {
            results[method] = ArrayDeque(result.toList())
        }

        fun count(method: String) = calls.count { it.first == method }
        fun last(method: String) = calls.last { it.first == method }.second

        override suspend fun request(method: String, params: JsonObject): JsonObject {
            calls += method to params
            refusing[method]?.let { throw it }
            refuseNext.remove(method)?.let { throw it }
            val queue = results[method] ?: return JsonObject(emptyMap())
            return if (queue.size > 1) queue.removeFirst() else queue.first()
        }

        override fun respond(id: String, result: JsonObject) = true
        override fun respondError(id: String, code: Int, message: String) = true
    }

    private class Backend : ChatBackend {
        override val transport = Transport()
        override val events = MutableSharedFlow<Frame.Event>(extraBufferCapacity = 64)
        override val connection = MutableStateFlow(ConnectionState.Connected)
        override val serverRequests = MutableSharedFlow<Frame.ServerRequest>(replay = 16, extraBufferCapacity = 64)
        override val answeredRequestIds: MutableSet<String> = ConcurrentHashMap.newKeySet()
        override val closedRequestIds = RecentIds()
        override val hermes = MutableStateFlow(HermesState())
        override val settings = MutableStateFlow<Settings?>(Settings(workspace = "/srv/work", model = "m-1"))
        override suspend fun updateSettings(block: (Settings) -> Settings) {
            settings.value = block(settings.value ?: Settings())
        }
        override suspend fun bindSession(live: String, stored: String?) = Unit
        override suspend fun modelOptions() = Result.success(ModelOptionsDto(model = "m-1", provider = "p"))
        override suspend fun workspaces() = Result.success(WorkspacesDto(defaultCwd = "/srv/work"))
        override suspend fun renameSession(id: String, title: String) = Result.success(Unit)
        override suspend fun archiveSession(id: String) = Result.success(Unit)
        override suspend fun unarchiveSession(id: String) = Result.success(Unit)
        override suspend fun sessionArchived(id: String) = Result.success(false)
        override suspend fun deleteSession(id: String) = Result.success(Unit)
        override suspend fun download(path: String): Result<FileDownload> = offline()
        override suspend fun fetchImage(url: String): Result<ByteArray> = offline()
        override suspend fun media(path: String): Result<String> = offline()
        private fun <T> offline(): Result<T> = Result.failure(java.io.IOException("offline"))
        override val fileSaver = object : FileSaver {
            override fun save(name: String, mime: String, source: okio.BufferedSource): String = error("unused")
        }
        override fun openFile(uri: String, mime: String) = false
        override fun openUrl(url: String) = false
        override fun decodePreview(bytes: ByteArray): ImageBitmap? = null
        val toasts = mutableListOf<String>()
        override fun toast(text: String) {
            toasts += text
        }
        override suspend fun transcribe(wav: ByteArray): Result<TranscriptionDto> = offline()
        override fun speechInput() = FakeSpeechInput()
        override fun speechOutput() = FakeSpeechOutput(instant = true)
        override fun voiceLanguages() = listOf(VoiceLanguage(null, "System default"))
    }

    private val dispatcher = StandardTestDispatcher()
    private val created = mutableListOf<ChatViewModel>()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() {
        // Cancel and join every VM scope before resetMain: nothing may outlive the test.
        created.forEach { it.viewModelScope.cancel() }
        dispatcher.scheduler.advanceUntilIdle()
        created.forEach { check(it.viewModelScope.coroutineContext.job.isCompleted) { "VM scope still running" } }
        Dispatchers.resetMain()
    }

    private fun backend() = Backend().apply {
        transport.on("session.create", obj("""{"session_id":"$live","stored_session_id":"$stored","info":{"model":"m-1"},"messages":[]}"""))
    }

    private fun vm(b: Backend) =
        ChatViewModel(b, null, dispatcher = dispatcher, io = dispatcher, flair = { "flair" }).also { created += it }

    private fun users(vm: ChatViewModel) = vm.state.value.chat.items.filterIsInstance<ChatItem.UserMessage>()

    // ---- a create Hermes refused while connected ------------------------------------------------------------

    @Test
    fun aCreateRefusedWhileConnectedShowsTheOpenErrorAndNoLiveSession() = runTest(dispatcher) {
        val b = backend().apply { transport.refusing["session.create"] = RpcException(5000, "no model configured") }
        val vm = vm(b)
        advanceUntilIdle()

        val s = vm.state.value
        assertEquals("Couldn’t open the chat: no model configured", s.openError)
        assertTrue(b.toasts.contains("Couldn’t open the chat: no model configured"))
        assertFalse("the chat is not loading any more", s.loading)
        assertNull("no live session was bound", s.chat.liveSessionId)
        assertNull(s.chat.storedSessionId)
        assertEquals(ConnectionState.Connected, b.connection.value)
    }

    @Test
    fun retryAfterARefusedCreateAsksAgainAndOpensTheChat() = runTest(dispatcher) {
        val b = backend().apply { transport.refusing["session.create"] = RpcException(5000, "no model configured") }
        val vm = vm(b)
        advanceUntilIdle()
        assertEquals("Couldn’t open the chat: no model configured", vm.state.value.openError)
        val asked = b.transport.count("session.create")

        b.transport.refusing.remove("session.create")
        vm.open() // the open-failed view's Retry
        advanceUntilIdle()

        val s = vm.state.value
        assertNull("the error is gone", s.openError)
        assertEquals("Retry asked Hermes once more", asked + 1, b.transport.count("session.create"))
        assertEquals(live, s.chat.liveSessionId)
        assertEquals(stored, s.chat.storedSessionId)
        assertFalse(s.loading)
    }

    @Test
    fun aRetryThatIsRefusedAgainShowsTheNewReason() = runTest(dispatcher) {
        val b = backend().apply { transport.refusing["session.create"] = RpcException(5000, "no model configured") }
        val vm = vm(b)
        advanceUntilIdle()

        b.transport.refusing["session.create"] = RpcException(5000, "workspace missing")
        vm.open()
        advanceUntilIdle()

        assertEquals("Couldn’t open the chat: workspace missing", vm.state.value.openError)
        assertNull(vm.state.value.chat.liveSessionId)
    }

    // ---- a message Hermes refused ---------------------------------------------------------------------------

    @Test
    fun aMessageRefusedWithAnOrdinaryRpcErrorStaysNotSentAndTheStatusGoesIdle() = runTest(dispatcher) {
        val b = backend().apply { transport.refuseNext["prompt.submit"] = RpcException(5000, "provider error") }
        val vm = vm(b)
        advanceUntilIdle()
        vm.setInput("hello")
        vm.send()
        advanceUntilIdle()

        val bubble = users(vm).single()
        assertTrue("the bubble reads Not sent", bubble.failed)
        assertEquals("hello", bubble.text)
        assertEquals("the composer is not filled with it", "", vm.state.value.input)
        assertEquals(AgentStatus.Idle, vm.state.value.chat.status)
        assertTrue(b.toasts.contains("Message not sent: provider error"))
        assertEquals(1, b.transport.count("prompt.submit"))
    }

    @Test
    fun retryOnAMessageRefusedWithAnOrdinaryRpcErrorSubmitsTheSameTextAgain() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("prompt.submit", obj("""{"status":"streaming","user_row_id":7}"""))
            transport.refuseNext["prompt.submit"] = RpcException(5000, "provider error")
        }
        val vm = vm(b)
        advanceUntilIdle()
        vm.setInput("hello")
        vm.send()
        advanceUntilIdle()
        assertTrue(users(vm).single().failed)

        vm.retrySend(users(vm).single().id)
        advanceUntilIdle()

        assertEquals(2, b.transport.count("prompt.submit"))
        val again = b.transport.last("prompt.submit")
        assertEquals("hello", again["text"]!!.jsonPrimitive.content)
        assertEquals(live, again["session_id"]!!.jsonPrimitive.content)
        val bubble = users(vm).single()
        assertFalse("the bubble is sent now", bubble.failed)
        assertEquals("hello", bubble.text)
    }
}
