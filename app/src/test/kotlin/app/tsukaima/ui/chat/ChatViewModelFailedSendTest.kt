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
import app.tsukaima.data.gateway.GatewayClosedException
import app.tsukaima.data.gateway.RpcException
import app.tsukaima.data.gateway.RpcTransport
import app.tsukaima.data.prefs.Settings
import app.tsukaima.domain.chat.ChatItem
import app.tsukaima.domain.chat.SessionUsage
import app.tsukaima.domain.chat.running
import app.tsukaima.domain.voice.FakeSpeechInput
import app.tsukaima.domain.voice.FakeSpeechOutput
import app.tsukaima.domain.voice.VoiceLanguage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

/**
 * The round-6 fixes on the chat's send paths. A typed message a dropped connection failed is kept in the chat's stored
 * draft as well as on its Not sent bubble, so a chat opened again (after the screen or the process went) finds it in
 * the composer (h:data-loss-7). A steer no turn could take (Hermes 1.0 `stale_generation`, Hermes 0.23's 4010 while
 * the turn's agent is being built) goes out as a message instead of bouncing back (TC-7). A committed compaction
 * whose result carries no counters clears the context meter instead of leaving the old figure
 * (mc:compact-usage-stale-1-0).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelFailedSendTest {
    private val live = "d4fb0dea"
    private val stored = "20261020_010916_48c967"

    private fun obj(s: String): JsonObject = HermesJson.parseToJsonElement(s).jsonObject

    /** Canned results per method (consumed in order, the last repeats); one-shot failures, optionally gated. */
    private class Transport : RpcTransport {
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val results = mutableMapOf<String, ArrayDeque<JsonObject>>()

        /** One-shot: the next call to the method fails with a dropped socket. */
        val dropNext = mutableSetOf<String>()

        /** One-shot: the next call to the method waits for the gate (if any), then fails with this server error. */
        val rpcErrors = mutableMapOf<String, Pair<RpcException, CompletableDeferred<Unit>?>>()

        fun on(method: String, vararg result: JsonObject) {
            results[method] = ArrayDeque(result.toList())
        }

        fun count(method: String) = calls.count { it.first == method }
        fun last(method: String) = calls.last { it.first == method }.second

        override suspend fun request(method: String, params: JsonObject): JsonObject {
            calls += method to params
            if (dropNext.remove(method)) throw GatewayClosedException()
            rpcErrors.remove(method)?.let { (error, gate) ->
                gate?.await()
                throw error
            }
            val queue = results[method] ?: return JsonObject(emptyMap())
            return if (queue.size > 1) queue.removeFirst() else queue.first()
        }

        override fun respond(id: String, result: JsonObject) = true
        override fun respondError(id: String, code: Int, message: String) = true
    }

    /** What the phone keeps per chat, in memory: only the drafts are read here. */
    private class MemoryStore : ChatStore {
        val drafts = mutableMapOf<String, String>()
        override suspend fun draft(key: String) = drafts[key]
        override suspend fun saveDraft(key: String, text: String?) {
            if (text.isNullOrBlank()) drafts.remove(key) else drafts[key] = text
        }
        override suspend fun forget(key: String) {
            drafts.remove(key)
        }
    }

    private class Backend(override val store: MemoryStore = MemoryStore()) : ChatBackend {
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

    private fun backend(info: String = """{"model":"m-1"}""", store: MemoryStore = MemoryStore()) = Backend(store).apply {
        transport.on("session.create", obj("""{"session_id":"$live","stored_session_id":"$stored","info":$info,"messages":[]}"""))
        transport.on("session.resume", obj("""{"session_id":"$live","stored_session_id":"$stored","running":false,"messages":[]}"""))
    }

    private fun vm(b: Backend, storedId: String? = null) =
        ChatViewModel(b, storedId, dispatcher = dispatcher, io = dispatcher, flair = { "flair" }).also { created += it }

    private fun ev(type: String, seq: Long, payload: String = "{}") = Frame.Event(type, live, seq, obj(payload))

    private fun users(vm: ChatViewModel) = vm.state.value.chat.items.filterIsInstance<ChatItem.UserMessage>()

    // ---- A send a dropped connection failed (h:data-loss-7) -------------------------------------------------

    @Test
    fun aTypedSendADropFailedIsKeptInTheStoredDraftAboveWhatIsTypedNext() = runTest(dispatcher) {
        val b = backend().apply { transport.dropNext += "prompt.submit" }
        val vm = vm(b)
        advanceUntilIdle()
        vm.setInput("a long message written in the tunnel")
        vm.send()
        advanceUntilIdle()

        val failed = users(vm).single()
        assertTrue("the bubble still reads Not sent", failed.failed)
        assertEquals("the composer is not filled with it as well", "", vm.state.value.input)
        assertEquals(listOf("Message not sent: gateway closed"), b.toasts)
        assertEquals("a long message written in the tunnel", b.store.drafts[stored])

        vm.setInput("and a second thought")
        advanceUntilIdle()
        assertEquals("a long message written in the tunnel\n\nand a second thought", b.store.drafts[stored])
    }

    @Test
    fun aChatOpenedAgainFindsTheSendADropFailedInItsComposerWithoutABubble() = runTest(dispatcher) {
        val store = MemoryStore()
        val first = backend(store = store).apply { transport.dropNext += "prompt.submit" }
        val vm = vm(first)
        advanceUntilIdle()
        vm.setInput("a long message written in the tunnel")
        vm.send()
        advanceUntilIdle()
        // The screen goes (another chat opened from the drawer, or the process killed): the VM with it.
        vm.viewModelScope.cancel()
        advanceUntilIdle()

        val reopened = vm(backend(store = store), stored)
        advanceUntilIdle()
        assertEquals("a long message written in the tunnel", reopened.state.value.input)
        assertTrue("no Not sent bubble comes back with it", users(reopened).isEmpty())
    }

    @Test
    fun retryThatGoesOutTakesTheSendOutOfTheDraft() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("prompt.submit", obj("""{"status":"streaming","user_row_id":7}"""))
            transport.dropNext += "prompt.submit"
        }
        val vm = vm(b)
        advanceUntilIdle()
        vm.setInput("hello")
        vm.send()
        advanceUntilIdle()
        assertEquals("hello", b.store.drafts[stored])

        val id = users(vm).single().id
        vm.retrySend(id)
        advanceUntilIdle()

        assertFalse(users(vm).single().failed)
        assertEquals(2, b.transport.count("prompt.submit"))
        assertNull("nothing is left in the draft", b.store.drafts[stored])
    }

    @Test
    fun dismissPutsTheTextInTheComposerAndTheDraftKeepsItOnce() = runTest(dispatcher) {
        val b = backend().apply { transport.dropNext += "prompt.submit" }
        val vm = vm(b)
        advanceUntilIdle()
        vm.setInput("hello")
        vm.send()
        advanceUntilIdle()

        vm.dismissFailed(users(vm).single().id)
        advanceUntilIdle()

        assertEquals("hello", vm.state.value.input)
        assertEquals("hello", b.store.drafts[stored])
    }

    @Test
    fun aSendTheServerRefusedIsNotKeptInTheDraft() = runTest(dispatcher) {
        val b = backend().apply { transport.rpcErrors["prompt.submit"] = RpcException(4000, "refused") to null }
        val vm = vm(b)
        advanceUntilIdle()
        vm.setInput("hello")
        vm.send()
        advanceUntilIdle()

        assertTrue(users(vm).single().failed)
        assertNull("a refusal reached Hermes: Retry and Dismiss handle it", b.store.drafts[stored])
    }

    // ---- Steer now that no turn took (TC-7) ---------------------------------------------------------------

    private suspend fun kotlinx.coroutines.test.TestScope.runningTurn(b: Backend): ChatViewModel {
        val vm = vm(b)
        advanceUntilIdle()
        vm.setInput("run the checks")
        vm.send()
        b.events.emit(ev("message.start", 1))
        advanceUntilIdle()
        return vm
    }

    @Test
    fun aSteerRefusedAsStaleGenerationIsSentAsAQueuedMessage() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("prompt.submit", obj("""{"status":"streaming","user_row_id":1}"""), obj("""{"status":"queued"}"""))
            transport.rpcErrors["session.steer"] = RpcException(4001, "stale_generation") to null
        }
        val vm = runningTurn(b)

        vm.setInput("only lint")
        vm.steer()
        advanceUntilIdle()

        assertEquals(2, b.transport.count("prompt.submit"))
        val resent = b.transport.last("prompt.submit")
        assertEquals("only lint", resent["text"]!!.jsonPrimitive.content)
        assertTrue("the client still sees the turn live: the text goes behind it", resent["queued"]!!.jsonPrimitive.boolean)
        assertEquals(listOf("run the checks", "only lint"), users(vm).map { it.text })
        assertTrue("the steer bubble is gone", users(vm).none { it.steer })
        assertEquals("", vm.state.value.input)
        assertTrue("no toast with a reason code", b.toasts.isEmpty())
    }

    @Test
    fun aSteerAnswered4010WhileTheTurnRunsIsSentAsAQueuedMessage() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("prompt.submit", obj("""{"status":"streaming","user_row_id":1}"""), obj("""{"status":"queued"}"""))
            transport.rpcErrors["session.steer"] = RpcException(4010, "agent does not support steer") to null
        }
        val vm = runningTurn(b)

        vm.setInput("only lint")
        vm.steer()
        advanceUntilIdle()

        assertEquals(2, b.transport.count("prompt.submit"))
        assertEquals("only lint", b.transport.last("prompt.submit")["text"]!!.jsonPrimitive.content)
        assertEquals(listOf("run the checks", "only lint"), users(vm).map { it.text })
        assertEquals("", vm.state.value.input)
        assertTrue(b.toasts.isEmpty())
        assertTrue("the turn keeps running", vm.state.value.chat.status.running)
    }

    @Test
    fun aSteerAnswered4010AfterTheTurnEndedPutsTheTextBack() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val b = backend().apply {
            transport.on("prompt.submit", obj("""{"status":"streaming","user_row_id":1}"""))
            transport.rpcErrors["session.steer"] = RpcException(4010, "agent does not support steer") to gate
        }
        val vm = runningTurn(b)

        vm.setInput("only lint")
        vm.steer()
        runCurrent()
        b.events.emit(ev("message.complete", 2, """{"text":"done"}"""))
        runCurrent()
        assertFalse(vm.state.value.chat.status.running)
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals("nothing is sent as a message", 1, b.transport.count("prompt.submit"))
        assertEquals("only lint", vm.state.value.input)
        assertEquals(listOf("Couldn’t steer: agent does not support steer"), b.toasts)
    }

    @Test
    fun aSteerRefusedForAnotherReasonStillPutsTheTextBack() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("prompt.submit", obj("""{"status":"streaming","user_row_id":1}"""))
            transport.rpcErrors["session.steer"] = RpcException(4001, "permission_denied") to null
        }
        val vm = runningTurn(b)

        vm.setInput("only lint")
        vm.steer()
        advanceUntilIdle()

        assertEquals(1, b.transport.count("prompt.submit"))
        assertEquals("only lint", vm.state.value.input)
        assertEquals(listOf("Couldn’t steer: permission_denied"), b.toasts)
    }

    // ---- Compact without counters (mc:compact-usage-stale-1-0) ----------------------------------------------

    private val busy = """{"model":"m-1","usage":{"context_percent":90,"context_used":180000,"context_max":200000,"total":900000}}"""

    @Test
    fun aCommittedCompactionWithoutUsageClearsTheContextMeter() = runTest(dispatcher) {
        // Hermes 1.0's compress receipt: fences and a summary, no info and no usage.
        val b = backend(info = busy).apply {
            transport.on(
                "session.compress",
                obj("""{"session_id":"$live","revision":4,"operation":"compress","summary":{"noop":false,"headline":"Compressed 40 → 3 messages"}}"""),
            )
        }
        val vm = vm(b)
        advanceUntilIdle()
        assertEquals(90, vm.state.value.chat.usage?.contextPercent)

        vm.compact()
        advanceUntilIdle()

        assertNull("the pre-compaction figure is not shown as current", vm.state.value.chat.usage)
        assertEquals(listOf("Compressed 40 → 3 messages"), b.toasts)
    }

    @Test
    fun aCompactionTheSummarizerRefusedKeepsTheContextMeter() = runTest(dispatcher) {
        val b = backend(info = busy).apply {
            transport.on("session.compress", obj("""{"status":"compressed","summary":{"noop":true,"headline":"Compression refused: 8 messages preserved"}}"""))
        }
        val vm = vm(b)
        advanceUntilIdle()

        vm.compact()
        advanceUntilIdle()

        assertEquals(SessionUsage(contextPercent = 90, contextUsed = 180000, contextMax = 200000, totalTokens = 900000), vm.state.value.chat.usage)
    }

    @Test
    fun aCompactionHeldElsewhereKeepsTheContextMeter() = runTest(dispatcher) {
        val b = backend(info = busy).apply {
            transport.on("session.compress", obj("""{"compressed":false,"message":"Compaction is already running elsewhere"}"""))
        }
        val vm = vm(b)
        advanceUntilIdle()

        vm.compact()
        advanceUntilIdle()

        assertEquals(90, vm.state.value.chat.usage?.contextPercent)
    }
}
