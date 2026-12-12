package app.tsukaima.ui.chat

import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.viewModelScope
import app.tsukaima.data.ChatStore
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
import app.tsukaima.domain.chat.ChatItem
import app.tsukaima.domain.chat.SavedItem
import app.tsukaima.domain.chat.SavedTranscript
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
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

/**
 * T7: a stored chat whose first `session.resume` fails while Hermes stays connected keeps its saved transcript on
 * screen and resumes again after the reconnector's pauses ([ChatReconnector.RETRY_PAUSES_MS]) before it shows the
 * open error; a chat with no saved copy shows it at once, as before. A `prompt.submit` that Hermes 1.0 refuses because
 * this socket must resume the session first (`permission_denied`, `resume required`) resumes it once; the message
 * stays Not sent.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelOpenRetryTest {
    private val live = "d4fb0dea"
    private val stored = "20261020_010916_48c967"

    private fun obj(s: String): JsonObject = HermesJson.parseToJsonElement(s).jsonObject

    private val resumeJson = """
        {"session_id":"$live","stored_session_id":"$stored","running":false,"messages":[
          {"role":"user","text":"what kernel?","row_id":1},
          {"role":"assistant","text":"6.17.2","row_id":2}
        ]}
    """.trimIndent()

    private class Transport : RpcTransport {
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val results = mutableMapOf<String, JsonObject>()

        /** Every call to the method fails with this server error until it is removed. */
        val refusing = mutableMapOf<String, RpcException>()

        /** One-shot: the next call to the method fails with this server error. */
        val refuseNext = mutableMapOf<String, RpcException>()

        fun count(method: String) = calls.count { it.first == method }

        override suspend fun request(method: String, params: JsonObject): JsonObject {
            calls += method to params
            refusing[method]?.let { throw it }
            refuseNext.remove(method)?.let { throw it }
            return results[method] ?: JsonObject(emptyMap())
        }

        override fun respond(id: String, result: JsonObject) = true
        override fun respondError(id: String, code: Int, message: String) = true
    }

    /** The phone's saved copies, by chat. */
    private class Store : ChatStore {
        val transcripts = mutableMapOf<String, SavedTranscript>()
        override suspend fun transcript(key: String) = transcripts[key]
    }

    private class Backend : ChatBackend {
        override val store = Store()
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
        created.forEach { it.viewModelScope.cancel() }
        dispatcher.scheduler.advanceUntilIdle()
        created.forEach { check(it.viewModelScope.coroutineContext.job.isCompleted) { "VM scope still running" } }
        Dispatchers.resetMain()
    }

    private val storageUnavailable = RpcException(4001, "storage_unavailable")

    /** A backend whose phone kept a copy of the stored chat (unless [saved] is false). */
    private fun backend(saved: Boolean = true) = Backend().apply {
        transport.results["session.resume"] = obj(resumeJson)
        transport.results["session.create"] = obj("""{"session_id":"$live","stored_session_id":"$stored","info":{"model":"m-1"},"messages":[]}""")
        transport.results["session.events.since"] = obj("""{"events":[],"latest_seq":0,"truncated":false,"open_requests":[]}""")
        if (saved) {
            store.transcripts[stored] = SavedTranscript(at = 1_799_999_000_000L, items = listOf(SavedItem("user", "h-1", "from the phone's copy", rowId = 1)))
        }
    }

    private fun vm(b: Backend, id: String? = stored) =
        ChatViewModel(b, id, dispatcher = dispatcher, io = dispatcher, flair = { "flair" }).also { created += it }

    private fun texts(vm: ChatViewModel) = vm.state.value.chat.items.map {
        when (it) {
            is ChatItem.UserMessage -> it.text
            is ChatItem.AssistantMessage -> it.text
            else -> it.id
        }
    }

    @Test
    fun aResumeThatFailsOnceThenSucceedsKeepsTheSavedTranscriptAndShowsNoErrorOrToast() = runTest(dispatcher) {
        val b = backend().apply { transport.refuseNext["session.resume"] = storageUnavailable }
        val vm = vm(b)
        runCurrent()

        val waiting = vm.state.value
        assertEquals(1, b.transport.count("session.resume"))
        assertNull(waiting.openError)
        assertEquals("the saved copy stays on screen", listOf("from the phone's copy"), texts(vm))
        assertEquals(1_799_999_000_000L, waiting.savedAt)
        assertTrue(waiting.loading)
        assertTrue(b.toasts.isEmpty())

        vm.open() // the user's Retry, or a Connected, while the pause runs: no second open
        runCurrent()
        assertEquals(1, b.transport.count("session.resume"))

        advanceUntilIdle()
        val s = vm.state.value
        assertEquals(2, b.transport.count("session.resume"))
        assertNull(s.openError)
        assertNull("Hermes' history replaced the saved copy", s.savedAt)
        assertEquals(listOf("what kernel?", "6.17.2"), texts(vm))
        assertEquals(live, s.chat.liveSessionId)
        assertTrue(b.toasts.isEmpty())
    }

    @Test
    fun whenEveryRetryFailsOneToastAndTheOpenErrorShowAndRetryStillWorks() = runTest(dispatcher) {
        val b = backend().apply { transport.refusing["session.resume"] = storageUnavailable }
        val vm = vm(b)
        advanceUntilIdle()

        assertEquals("one try and one per pause", ChatReconnector.RETRY_PAUSES_MS.size + 1, b.transport.count("session.resume"))
        assertEquals(listOf("Couldn’t open the chat: storage_unavailable"), b.toasts)
        assertEquals("Couldn’t open the chat: storage_unavailable", vm.state.value.openError)
        assertEquals("the saved copy is still there", listOf("from the phone's copy"), texts(vm))

        b.transport.refusing.remove("session.resume")
        vm.open()
        advanceUntilIdle()
        assertNull(vm.state.value.openError)
        assertEquals(listOf("what kernel?", "6.17.2"), texts(vm))
    }

    @Test
    fun aDropDuringTheRetriesShowsNoErrorAndTheChatOpensOnTheNextConnected() = runTest(dispatcher) {
        val b = backend().apply { transport.refuseNext["session.resume"] = storageUnavailable }
        val vm = vm(b)
        runCurrent()
        assertEquals(1, b.transport.count("session.resume"))

        b.connection.value = ConnectionState.Reconnecting
        advanceUntilIdle()
        assertEquals("nothing resumes while the socket is down", 1, b.transport.count("session.resume"))
        assertNull(vm.state.value.openError)
        assertTrue(b.toasts.isEmpty())
        assertEquals(listOf("from the phone's copy"), texts(vm))

        b.connection.value = ConnectionState.Connected
        advanceUntilIdle()
        assertEquals(2, b.transport.count("session.resume"))
        assertNull(vm.state.value.openError)
        assertEquals(listOf("what kernel?", "6.17.2"), texts(vm))
        assertTrue(b.toasts.isEmpty())
    }

    @Test
    fun aStoredChatWithNoSavedCopyShowsTheErrorAtOnceWithoutRetrying() = runTest(dispatcher) {
        val b = backend(saved = false).apply { transport.refusing["session.resume"] = storageUnavailable }
        val vm = vm(b)
        runCurrent()

        assertEquals(1, b.transport.count("session.resume"))
        assertEquals("Couldn’t open the chat: storage_unavailable", vm.state.value.openError)
        assertEquals(listOf("Couldn’t open the chat: storage_unavailable"), b.toasts)
        advanceUntilIdle()
        assertEquals(1, b.transport.count("session.resume"))
    }

    private fun refusal(data: String) = RpcException(4001, "permission_denied", obj(data))

    @Test
    fun aSubmitRefusedBecauseTheSessionMustBeResumedResumesItOnceAndTheMessageStaysNotSent() = runTest(dispatcher) {
        val b = backend(saved = false)
        val vm = vm(b, null)
        advanceUntilIdle()
        assertEquals(0, b.transport.count("session.resume"))
        b.transport.refuseNext["prompt.submit"] = refusal("""{"reason":"permission_denied","field":"subscription","detail":"resume required"}""")

        vm.setInput("hello")
        vm.send()
        advanceUntilIdle()

        assertEquals("one resume", 1, b.transport.count("session.resume"))
        assertEquals("nothing was submitted again", 1, b.transport.count("prompt.submit"))
        val bubble = vm.state.value.chat.items.filterIsInstance<ChatItem.UserMessage>().single()
        assertTrue("the bubble reads Not sent", bubble.failed)
        assertEquals("hello", bubble.text)
        assertNotNull(vm.state.value.chat.liveSessionId)
    }

    @Test
    fun anOrdinaryPermissionDeniedResumesNothing() = runTest(dispatcher) {
        val b = backend(saved = false)
        val vm = vm(b, null)
        advanceUntilIdle()
        b.transport.refuseNext["prompt.submit"] = refusal("""{"reason":"permission_denied","field":"owner"}""")

        vm.setInput("hello")
        vm.send()
        advanceUntilIdle()

        assertEquals(0, b.transport.count("session.resume"))
        assertTrue(vm.state.value.chat.items.filterIsInstance<ChatItem.UserMessage>().single().failed)
    }
}
