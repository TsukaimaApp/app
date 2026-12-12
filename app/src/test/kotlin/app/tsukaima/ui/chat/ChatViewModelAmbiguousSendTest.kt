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
import kotlinx.coroutines.test.TestScope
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
 * T8: a message whose `prompt.submit` failed without a refusal (a timeout, a drop) may have reached Hermes 1.0 all the
 * same. When a later rebuild reads a history that holds a user row under the message's `submission_id` (kept in the
 * row's `display_metadata`), the row is the message: its Not sent copy goes, with its place in the draft. A history
 * without the id keeps the copy, whose Retry sends the same id; a send Hermes refused is never taken for delivered.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelAmbiguousSendTest {
    private val live = "d4fb0dea"
    private val stored = "20261020_010916_48c967"

    private fun obj(s: String): JsonObject = HermesJson.parseToJsonElement(s).jsonObject

    /** Hermes 1.0 (it takes `submission_id`); canned results per method (consumed in order, the last repeats). */
    private class Transport : RpcTransport {
        override val stopKeepsQueue = true
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val results = mutableMapOf<String, ArrayDeque<JsonObject>>()

        /** One-shot: the next call to the method fails with this error. */
        val failNext = mutableMapOf<String, Exception>()

        fun on(method: String, vararg result: JsonObject) {
            results[method] = ArrayDeque(result.toList())
        }

        fun count(method: String) = calls.count { it.first == method }
        fun submits() = calls.filter { it.first == "prompt.submit" }.map { it.second }

        override suspend fun request(method: String, params: JsonObject): JsonObject {
            calls += method to params
            failNext.remove(method)?.let { throw it }
            val queue = results[method] ?: return JsonObject(emptyMap())
            return if (queue.size > 1) queue.removeFirst() else queue.first()
        }

        override fun respond(id: String, result: JsonObject) = true
        override fun respondError(id: String, code: Int, message: String) = true
    }

    /** What the phone keeps per chat: only the drafts are read here. */
    private class Store : ChatStore {
        val drafts = mutableMapOf<String, String>()
        override suspend fun draft(key: String) = drafts[key]
        override suspend fun saveDraft(key: String, text: String?) {
            if (text.isNullOrBlank()) drafts.remove(key) else drafts[key] = text
        }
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
        override fun toast(text: String) = Unit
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

    private val earlier = """{"role":"user","text":"what kernel?","row_id":1},{"role":"assistant","text":"6.17.2","row_id":2}"""

    /** A history row for "hello" as Hermes 1.0 stores it, under [submission]. */
    private fun helloRow(submission: String) =
        """{"role":"user","text":"hello","row_id":3,"display_metadata":{"gateway_input_owner":"46032621","submission_id":"$submission"}}"""

    private fun resume(liveId: String, rows: String) =
        obj("""{"session_id":"$liveId","stored_session_id":"$stored","running":false,"messages":[$rows]}""")

    private fun backend() = Backend().apply {
        transport.on("session.resume", resume(live, earlier))
        transport.on("session.events.since", obj("""{"events":[],"latest_seq":0,"truncated":false,"open_requests":[]}"""))
        transport.on("prompt.submit", obj("""{"status":"streaming","user_row_id":3}"""))
    }

    private fun vm(b: Backend) =
        ChatViewModel(b, stored, dispatcher = dispatcher, io = dispatcher, flair = { "flair" }).also { created += it }

    private fun users(vm: ChatViewModel) = vm.state.value.chat.items.filterIsInstance<ChatItem.UserMessage>()

    /** Sends "hello", whose `prompt.submit` fails with [error]; returns the `submission_id` it went out with. */
    private fun TestScope.sendFailing(b: Backend, vm: ChatViewModel, error: Exception): String {
        b.transport.failNext["prompt.submit"] = error
        vm.setInput("hello")
        vm.send()
        advanceUntilIdle()
        assertTrue(users(vm).last().failed)
        return b.transport.submits().last()["submission_id"]!!.jsonPrimitive.content
    }

    /** The socket drops and comes back; the resume answers [rows] under a new live id, so the transcript is rebuilt. */
    private fun TestScope.reconnectInto(b: Backend, rows: String) {
        b.transport.on("session.resume", resume("beef0001", rows))
        b.connection.value = ConnectionState.Reconnecting
        advanceUntilIdle()
        b.connection.value = ConnectionState.Connected
        advanceUntilIdle()
    }

    private val timeout = java.io.IOException("request timed out")

    @Test
    fun aTimedOutSendThatTheRebuiltHistoryHoldsLeavesNoNotSentCopyAndLeavesTheDraft() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        val submission = sendFailing(b, vm, timeout)
        assertEquals("the draft keeps the text a drop failed", "hello", b.store.drafts[stored])

        reconnectInto(b, "$earlier,${helloRow(submission)}")

        assertEquals(listOf("what kernel?", "hello"), users(vm).map { it.text })
        assertTrue("no Not sent copy", users(vm).none { it.failed })
        assertNull("the draft no longer keeps it", b.store.drafts[stored])
        assertEquals(1, b.transport.count("prompt.submit"))
    }

    @Test
    fun aHistoryWithoutTheIdKeepsTheNotSentCopyAndRetrySendsTheSameId() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        val submission = sendFailing(b, vm, timeout)

        reconnectInto(b, "$earlier,${helloRow("someone-elses-id")}")

        val copy = users(vm).single { it.failed }
        assertEquals("hello", copy.text)
        vm.retrySend(copy.id)
        advanceUntilIdle()
        assertEquals(2, b.transport.count("prompt.submit"))
        assertEquals(submission, b.transport.submits().last()["submission_id"]!!.jsonPrimitive.content)
    }

    @Test
    fun aSendHermesRefusedIsNeverTakenForDelivered() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        val submission = sendFailing(b, vm, RpcException(4001, "session_busy"))

        // Even a history that names the refused call's id: the refusal ran nothing, and Retry goes under a new id.
        reconnectInto(b, "$earlier,${helloRow(submission)}")

        assertEquals("hello", users(vm).single { it.failed }.text)
    }

    @Test
    fun aReloadedHistoryThatHoldsTheIdAlsoDropsTheNotSentCopy() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("commands.catalog", obj("""{"pairs":[["/retry","Retry"]],"canon":{"/retry":"/retry"}}"""))
            transport.on("slash.exec", obj("""{"output":"Retrying"}"""))
            transport.on("command.dispatch", obj("""{"type":"exec","output":"Retrying"}"""))
        }
        val vm = vm(b)
        advanceUntilIdle()
        val submission = sendFailing(b, vm, timeout)
        b.transport.on("session.history", obj("""{"messages":[$earlier,${helloRow(submission)}]}"""))

        vm.setInput("/retry") // rewrites the history: the chat reloads it
        advanceUntilIdle()
        vm.send()
        advanceUntilIdle()

        assertEquals(1, b.transport.count("session.history"))
        assertFalse("no Not sent copy", users(vm).any { it.failed })
        assertEquals(listOf("what kernel?", "hello"), users(vm).map { it.text })
        assertNull(b.store.drafts[stored])
    }
}
