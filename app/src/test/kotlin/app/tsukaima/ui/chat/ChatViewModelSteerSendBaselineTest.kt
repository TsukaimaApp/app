package app.tsukaima.ui.chat

import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
import app.tsukaima.data.gateway.GatewayClosedException
import app.tsukaima.data.gateway.RpcException
import app.tsukaima.data.gateway.RpcTransport
import app.tsukaima.data.prefs.Settings
import app.tsukaima.domain.chat.AgentStatus
import app.tsukaima.domain.chat.ChatItem
import app.tsukaima.domain.chat.SessionUsage
import app.tsukaima.domain.chat.running
import app.tsukaima.domain.voice.FakeSpeechInput
import app.tsukaima.domain.voice.FakeSpeechOutput
import app.tsukaima.domain.voice.VoiceLanguage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

/**
 * Baseline for the send paths the 1.0 turn-control fixes touch (TC-7, h:data-loss-7, mc:compact-usage-stale-1-0),
 * pinned as they behave today: a steer the server answers `rejected` is sent as a normal message behind the live
 * turn; a steer call that fails drops its bubble and puts the text back (unless the user typed again); a send the
 * server refuses stays on screen as Not sent and Retry submits it again; a compaction result that carries `usage`
 * replaces the context meter's figures.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelSteerSendBaselineTest {
    private val live = "d4fb0dea"
    private val stored = "20261020_010916_48c967"

    private fun obj(s: String): JsonObject = HermesJson.parseToJsonElement(s).jsonObject

    /** Canned results per method (consumed in order, the last repeats); one-shot failures, optionally gated. */
    private class Transport : RpcTransport {
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val results = mutableMapOf<String, ArrayDeque<JsonObject>>()

        /** One-shot: the next call to the method waits for the gate (if any), then fails with a dropped socket. */
        val dropNext = mutableMapOf<String, CompletableDeferred<Unit>?>()

        /** One-shot: the next call to the method fails with this server error. */
        val rpcErrors = mutableMapOf<String, RpcException>()

        fun on(method: String, vararg result: JsonObject) {
            results[method] = ArrayDeque(result.toList())
        }

        fun count(method: String) = calls.count { it.first == method }
        fun last(method: String) = calls.last { it.first == method }.second

        override suspend fun request(method: String, params: JsonObject): JsonObject {
            calls += method to params
            if (method in dropNext) {
                dropNext.remove(method)?.await()
                throw GatewayClosedException()
            }
            rpcErrors.remove(method)?.let { throw it }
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

    private fun backend(info: String = """{"model":"m-1"}""") = Backend().apply {
        transport.on("session.create", obj("""{"session_id":"$live","stored_session_id":"$stored","info":$info,"messages":[]}"""))
    }

    private fun vm(b: Backend) =
        ChatViewModel(b, null, dispatcher = dispatcher, io = dispatcher, flair = { "flair" }).also { created += it }

    private fun ev(type: String, seq: Long, payload: String = "{}") = Frame.Event(type, live, seq, obj(payload))

    private fun users(vm: ChatViewModel) = vm.state.value.chat.items.filterIsInstance<ChatItem.UserMessage>()

    // ---- Steer now ----------------------------------------------------------------------------------------

    @Test
    fun aSteerTheServerRejectsIsSentAsAMessageQueuedBehindTheLiveTurn() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("prompt.submit", obj("""{"status":"streaming","user_row_id":1}"""), obj("""{"status":"queued"}"""))
            transport.on("session.steer", obj("""{"status":"rejected"}"""))
        }
        val vm = vm(b)
        advanceUntilIdle()
        vm.setInput("run the checks")
        vm.send()
        b.events.emit(ev("message.start", 1))
        advanceUntilIdle()

        vm.setInput("only lint")
        vm.steer()
        advanceUntilIdle()

        assertEquals("only lint", b.transport.last("session.steer")["text"]!!.jsonPrimitive.content)
        assertEquals(2, b.transport.count("prompt.submit"))
        val resent = b.transport.last("prompt.submit")
        assertEquals("only lint", resent["text"]!!.jsonPrimitive.content)
        assertTrue("the client still sees the turn live: the text goes behind it", resent["queued"]!!.jsonPrimitive.boolean)
        assertEquals(listOf("run the checks", "only lint"), users(vm).map { it.text })
        assertTrue("the steer bubble is gone", users(vm).none { it.steer })
        assertEquals("", vm.state.value.input)
        assertTrue(b.toasts.isEmpty())
    }

    @Test
    fun aSteerWhoseCallFailsDropsItsBubbleAndPutsTheTextBack() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("prompt.submit", obj("""{"status":"streaming","user_row_id":1}"""))
            transport.dropNext["session.steer"] = null
        }
        val vm = vm(b)
        advanceUntilIdle()
        vm.setInput("run the checks")
        vm.send()
        b.events.emit(ev("message.start", 1))
        advanceUntilIdle()

        vm.setInput("only lint")
        vm.steer()
        advanceUntilIdle()

        assertEquals("only lint", vm.state.value.input)
        assertEquals(listOf("run the checks"), users(vm).map { it.text })
        assertEquals(listOf("Couldn’t steer: gateway closed"), b.toasts)
        assertEquals("nothing is re-sent as a message", 1, b.transport.count("prompt.submit"))
        assertTrue("the turn keeps running", vm.state.value.chat.status.running)
    }

    @Test
    fun aSteerWhoseCallFailsAfterTheUserTypedAgainKeepsTheNewText() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val b = backend().apply {
            transport.on("prompt.submit", obj("""{"status":"streaming","user_row_id":1}"""))
            transport.dropNext["session.steer"] = gate
        }
        val vm = vm(b)
        advanceUntilIdle()
        vm.setInput("run the checks")
        vm.send()
        b.events.emit(ev("message.start", 1))
        advanceUntilIdle()

        vm.setInput("only lint")
        vm.steer()
        runCurrent()
        val waiting = users(vm).last()
        assertTrue("the steer shows while its call is in flight", waiting.steer && waiting.steerWaiting)
        assertEquals("", vm.state.value.input)

        vm.setInput("and the tests")
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals("what was typed meanwhile is not overwritten", "and the tests", vm.state.value.input)
        assertEquals(listOf("run the checks"), users(vm).map { it.text })
        assertEquals(listOf("Couldn’t steer: gateway closed"), b.toasts)
    }

    // ---- A send the server refused: Not sent, then Retry ---------------------------------------------------

    @Test
    fun aRefusedSendStaysOnScreenAsNotSentAndRetrySubmitsItAgain() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("prompt.submit", obj("""{"status":"streaming","user_row_id":7}"""))
            transport.rpcErrors["prompt.submit"] = RpcException(4000, "refused")
        }
        val vm = vm(b)
        advanceUntilIdle()
        vm.setInput("hello")
        vm.send()
        advanceUntilIdle()

        val failed = users(vm).single()
        assertTrue("the bubble reads Not sent", failed.failed)
        assertEquals("hello", failed.text)
        assertEquals("the text waits on the bubble, not in the composer", "", vm.state.value.input)
        assertEquals(AgentStatus.Idle, vm.state.value.chat.status)
        assertEquals(listOf("Message not sent: refused"), b.toasts)

        vm.retrySend(failed.id)
        assertFalse("Retry clears Not sent at once", users(vm).single().failed)
        assertEquals(AgentStatus.Thinking("flair"), vm.state.value.chat.status)
        advanceUntilIdle()

        assertEquals(2, b.transport.count("prompt.submit"))
        assertEquals("hello", b.transport.last("prompt.submit")["text"]!!.jsonPrimitive.content)
        val sent = users(vm).single()
        assertEquals("the same bubble, not a second one", failed.id, sent.id)
        assertFalse(sent.failed)
        assertEquals(7L, sent.rowId)
        assertEquals("no second toast", 1, b.toasts.size)
    }

    @Test
    fun aRetryThatIsRefusedAgainStaysNotSentAndCanBeRetriedOnceMore() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("prompt.submit", obj("""{"status":"streaming","user_row_id":7}"""))
            transport.rpcErrors["prompt.submit"] = RpcException(4000, "refused")
        }
        val vm = vm(b)
        advanceUntilIdle()
        vm.setInput("hello")
        vm.send()
        advanceUntilIdle()
        val id = users(vm).single().id

        b.transport.rpcErrors["prompt.submit"] = RpcException(4000, "still refused")
        vm.retrySend(id)
        advanceUntilIdle()
        assertTrue(users(vm).single().failed)
        assertEquals("Message not sent: still refused", b.toasts.last())

        vm.retrySend(id)
        advanceUntilIdle()
        assertEquals(3, b.transport.count("prompt.submit"))
        assertFalse(users(vm).single().failed)
    }

    // ---- Compact -------------------------------------------------------------------------------------------

    @Test
    fun aCompactionResultThatCarriesUsageReplacesTheContextMeter() = runTest(dispatcher) {
        val b = backend(info = """{"model":"m-1","usage":{"context_percent":87,"context_used":174000,"context_max":200000,"total":900000}}""").apply {
            transport.on(
                "session.compress",
                obj(
                    """{"status":"compressed","summary":{"noop":false,"headline":"Compressed 40 → 3 messages"},
                       "info":{"usage":{"context_percent":80,"total":1}},
                       "usage":{"context_percent":9,"context_used":18000,"context_max":200000,"total":912000}}""",
                ),
            )
        }
        val vm = vm(b)
        advanceUntilIdle()
        assertEquals(87, vm.state.value.chat.usage?.contextPercent)

        vm.compact()
        advanceUntilIdle()

        assertEquals(
            "the result's own usage (the post-compaction one) wins over its info's",
            SessionUsage(contextPercent = 9, contextUsed = 18000, contextMax = 200000, totalTokens = 912000),
            vm.state.value.chat.usage,
        )
        assertFalse(vm.state.value.compacting)
        assertEquals(listOf("Compressed 40 → 3 messages"), b.toasts)
    }
}
