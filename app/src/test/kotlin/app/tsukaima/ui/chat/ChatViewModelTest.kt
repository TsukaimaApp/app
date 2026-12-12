package app.tsukaima.ui.chat

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageBitmapConfig
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import app.tsukaima.data.HermesState
import app.tsukaima.data.RecentIds
import app.tsukaima.data.api.ApiException
import app.tsukaima.data.api.FileDownload
import app.tsukaima.data.api.HermesJson
import app.tsukaima.data.api.ModelOptionsDto
import app.tsukaima.data.api.TranscriptionDto
import app.tsukaima.data.api.WorkspacesDto
import app.tsukaima.data.files.FileSaver
import app.tsukaima.data.gateway.ApprovalChoice
import app.tsukaima.data.gateway.ConnectionState
import app.tsukaima.data.gateway.Frame
import app.tsukaima.data.gateway.GatewayClosedException
import app.tsukaima.data.gateway.RpcException
import app.tsukaima.data.gateway.RpcTransport
import app.tsukaima.data.prefs.Settings
import app.tsukaima.domain.chat.AgentStatus
import app.tsukaima.domain.chat.ChatItem
import app.tsukaima.domain.chat.ChatReducer
import app.tsukaima.domain.chat.ChatState
import app.tsukaima.domain.chat.ConnectionAnswers
import app.tsukaima.domain.chat.SecretKind
import app.tsukaima.domain.chat.VaultAnswers
import app.tsukaima.domain.chat.SideKind
import app.tsukaima.domain.chat.StatusTone
import app.tsukaima.domain.chat.running
import app.tsukaima.domain.chat.TODOS_ID
import app.tsukaima.domain.chat.TodoEntry
import app.tsukaima.domain.chat.TodoStatus
import app.tsukaima.domain.chat.ToolStatus
import app.tsukaima.domain.voice.FakeSpeechInput
import app.tsukaima.domain.voice.FakeSpeechOutput
import app.tsukaima.domain.voice.VoiceLanguage
import app.tsukaima.domain.voice.VoiceMode
import app.tsukaima.domain.voice.SpeechEvent
import app.tsukaima.domain.voice.VoicePhase
import app.tsukaima.ui.voice.voiceLine
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import okio.Buffer
import okio.BufferedSource
import java.util.concurrent.ConcurrentHashMap

@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelTest {
    private val live = "d4fb0dea"
    private val stored = "20261020_010916_48c967"

    private fun obj(s: String): JsonObject = HermesJson.parseToJsonElement(s).jsonObject

    /** Records every request and answer; [results] maps a method to its canned results, consumed in order (last repeats). */
    private class FakeTransport : RpcTransport {
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val responses = mutableListOf<Pair<String, JsonObject>>()
        val results = mutableMapOf<String, ArrayDeque<JsonObject>>()
        val failing = mutableSetOf<String>()

        /** Methods that fail with a plain error (not "not connected"): not retried. */
        val crashing = mutableSetOf<String>()
        var gate: CompletableDeferred<Unit>? = null

        /** One-shot: the next call to the method waits for the gate (if any), then fails. */
        val failNext = mutableMapOf<String, CompletableDeferred<Unit>?>()

        /** One-shot: the next call to the method waits for the gate, then proceeds normally. */
        val gateNext = mutableMapOf<String, CompletableDeferred<Unit>>()

        /** One-shot: the next call to the method fails with this server error. */
        val rpcErrors = mutableMapOf<String, RpcException>()

        fun on(method: String, vararg result: JsonObject) {
            results[method] = ArrayDeque(result.toList())
        }

        fun methods() = calls.map { it.first }
        fun last(method: String) = calls.last { it.first == method }.second

        override suspend fun request(method: String, params: JsonObject): JsonObject {
            calls += method to params
            if (method in failNext) {
                failNext.remove(method)?.await()
                throw GatewayClosedException()
            }
            gateNext.remove(method)?.await()
            rpcErrors.remove(method)?.let { throw it }
            if (method in crashing) throw IllegalStateException("boom")
            if (method in failing) {
                gate?.await()
                throw GatewayClosedException()
            }
            val queue = results[method] ?: return JsonObject(emptyMap())
            return if (queue.size > 1) queue.removeFirst() else queue.first()
        }

        /** What [respond] reports: false = not enqueued on a live socket. */
        var respondOk = true

        /** True: the connection speaks Hermes 1.0's wire (see [RpcTransport.stopKeepsQueue]). */
        override var stopKeepsQueue = false

        override fun respond(id: String, result: JsonObject): Boolean {
            responses += id to result
            return respondOk
        }
        override fun respondError(id: String, code: Int, message: String): Boolean = true
    }

    private class FakeBackend(settings: Settings) : ChatBackend {
        override val transport = FakeTransport()
        override val events = MutableSharedFlow<Frame.Event>(extraBufferCapacity = 64)
        override val connection = MutableStateFlow(ConnectionState.Connected)
        override val serverRequests = MutableSharedFlow<Frame.ServerRequest>(replay = 16, extraBufferCapacity = 64)
        override val answeredRequestIds: MutableSet<String> = ConcurrentHashMap.newKeySet()
        override val closedRequestIds = RecentIds()
        override val hermes = MutableStateFlow(HermesState())
        override val settings = MutableStateFlow<Settings?>(settings)
        val toasts = mutableListOf<String>()
        val rest = mutableListOf<String>()

        /** Simulates a failing settings write: [updateSettings] changes nothing. */
        var dropSettingsWrites = false
        override suspend fun updateSettings(block: (Settings) -> Settings) {
            if (dropSettingsWrites) return
            settings.value = block(settings.value ?: Settings())
        }
        val bound = mutableListOf<Pair<String, String?>>()
        override suspend fun bindSession(live: String, stored: String?) {
            bound += live to stored
        }
        override suspend fun modelOptions() = Result.success(ModelOptionsDto(model = "m-1", provider = "p"))
        override suspend fun workspaces() = Result.success(WorkspacesDto(defaultCwd = "/home/hermes"))
        /** Titles the REST rename refuses. */
        val refusedRenames = mutableSetOf<String>()
        override suspend fun renameSession(id: String, title: String): Result<Unit> {
            rest += "rename $id $title"
            return if (title in refusedRenames) Result.failure(java.io.IOException("refused")) else Result.success(Unit)
        }
        override suspend fun archiveSession(id: String) = Result.success(Unit).also { rest += "archive $id" }
        var archived = false
        override suspend fun unarchiveSession(id: String) = Result.success(Unit).also {
            rest += "unarchive $id"
            archived = false
        }
        override suspend fun sessionArchived(id: String) = Result.success(archived)
        var toolResults: Result<List<Pair<String, kotlinx.serialization.json.JsonElement?>>> = Result.success(emptyList())
        val toolResultCalls = mutableListOf<String>()
        override suspend fun toolResults(id: String) = toolResults.also { toolResultCalls += id }
        override suspend fun deleteSession(id: String) = Result.success(Unit).also { rest += "delete $id" }

        val downloads = mutableListOf<String>()
        var downloadGate: CompletableDeferred<Unit>? = null
        var downloadResult: (String) -> Result<FileDownload> = { Result.success(FileDownload("probe.txt", "text/plain", 3, Buffer().writeUtf8("abc"))) }
        override suspend fun download(path: String): Result<FileDownload> {
            downloads += path
            downloadGate?.await()
            return downloadResult(path)
        }
        override suspend fun fetchImage(url: String): Result<ByteArray> = Result.failure(java.io.IOException("offline"))
        override suspend fun media(path: String): Result<String> = Result.failure(java.io.IOException("offline"))

        /** name, mime, content of every save. */
        val saved = mutableListOf<Triple<String, String, String>>()
        override val fileSaver = object : FileSaver {
            override fun save(name: String, mime: String, source: BufferedSource): String {
                saved += Triple(name, mime, source.readUtf8())
                return "content://media/external/downloads/${saved.size}"
            }
        }
        val opened = mutableListOf<Pair<String, String>>()
        override fun openFile(uri: String, mime: String) = true.also { opened += uri to mime }
        val openedUrls = mutableListOf<String>()
        override fun openUrl(url: String) = true.also { openedUrls += url }
        var decoded = 0
        override fun decodePreview(bytes: ByteArray): ImageBitmap = FakeBitmap.also { decoded++ }

        /** What the phone keeps per chat, in memory. */
        class MemoryStore : app.tsukaima.data.ChatStore {
            val transcripts = mutableMapOf<String, app.tsukaima.domain.chat.SavedTranscript>()
            val savedDrafts = mutableMapOf<String, String>()
            val outboxes = mutableMapOf<String, List<app.tsukaima.domain.chat.OutboxMessage>>()
            override suspend fun transcript(key: String) = transcripts[key]
            override suspend fun saveTranscript(key: String, transcript: app.tsukaima.domain.chat.SavedTranscript) {
                transcripts[key] = transcript
            }
            override suspend fun draft(key: String) = savedDrafts[key]
            override suspend fun saveDraft(key: String, text: String?) {
                if (text.isNullOrBlank()) savedDrafts.remove(key) else savedDrafts[key] = text
            }
            override suspend fun outbox(key: String) = outboxes[key].orEmpty()

            /** One-shot: the next outbox write waits for this gate, as a write still on its way to the disk does. */
            var nextOutboxGate: CompletableDeferred<Unit>? = null
            override suspend fun saveOutbox(key: String, messages: List<app.tsukaima.domain.chat.OutboxMessage>) {
                nextOutboxGate?.let { gate -> nextOutboxGate = null; gate.await() }
                outboxes[key] = messages
            }
            override suspend fun forget(key: String) {
                transcripts.remove(key); savedDrafts.remove(key); outboxes.remove(key)
            }
        }
        override val store = MemoryStore()

        val drafts = mutableMapOf<String, String>()
        override fun putDraft(storedId: String, text: String) {
            drafts[storedId] = text
        }
        override fun takeDraft(storedId: String) = drafts.remove(storedId)
        override fun toast(text: String) {
            toasts += text
        }

        /** Sizes of the WAVs sent to [transcribe]. */
        val transcribed = mutableListOf<Int>()
        var transcribeResult: Result<TranscriptionDto> = Result.success(TranscriptionDto(ok = true, transcript = "hello"))
        override suspend fun transcribe(wav: ByteArray): Result<TranscriptionDto> = transcribeResult.also { transcribed += wav.size }

        val speech = FakeSpeechInput()
        override fun speechInput() = speech
        val speaker = FakeSpeechOutput(instant = true)
        override fun speechOutput() = speaker
        override fun voiceLanguages() = listOf(VoiceLanguage(null, "System default"), VoiceLanguage("pl-PL", "Polish (Poland)"))
    }

    private object FakeBitmap : ImageBitmap {
        override val width = 1
        override val height = 1
        override val colorSpace get() = error("unused")
        override val hasAlpha = false
        override val config = ImageBitmapConfig.Argb8888
        override fun readPixels(buffer: IntArray, startX: Int, startY: Int, width: Int, height: Int, bufferOffset: Int, stride: Int) = Unit
        override fun prepareToDraw() = Unit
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
        WallClock.now = System::currentTimeMillis
    }

    private fun backend(settings: Settings = Settings(workspace = "/srv/work", model = "m-1")) = FakeBackend(settings).apply {
        transport.on("session.create", obj("""{"session_id":"$live","stored_session_id":"$stored","info":{"model":"m-1"},"messages":[]}"""))
    }

    private fun vm(b: FakeBackend, storedId: String? = null) =
        ChatViewModel(b, storedId, dispatcher = dispatcher, io = dispatcher, flair = { "flair" }).also { created += it }

    private fun ev(type: String, seq: Long?, payload: String = "{}", session: String = live) =
        Frame.Event(type, session, seq, obj(payload))

    private fun approval(id: String, session: String = live) = Frame.ServerRequest(
        id, "approval",
        obj("""{"session_id":"$session","request_id":"req-$id","command":"rm -rf /tmp/x","tool_name":"terminal"}"""),
    )

    private val resumeJson = """
        {"session_id":"$live","stored_session_id":"$stored","running":false,"messages":[
          {"role":"user","text":"what kernel?","row_id":1},
          {"role":"assistant","text":"6.17.2","row_id":2}
        ]}
    """.trimIndent()

    @Test
    fun openNewCreatesSessionWithWorkspace() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()

        val params = b.transport.last("session.create")
        assertEquals("/srv/work", params["cwd"]!!.jsonPrimitive.content)
        assertEquals("m-1", params["model"]!!.jsonPrimitive.content)
        val s = vm.state.value
        assertEquals(live, s.chat.liveSessionId)
        assertEquals(stored, s.chat.storedSessionId)
        assertEquals("/srv/work", s.workspace)
        assertFalse(s.loading)
        assertTrue(s.chat.items.isEmpty())
        assertEquals(1, b.transport.methods().count { it == "session.create" })
    }

    @Test
    fun openExistingResumesAndShowsHistory() = runTest(dispatcher) {
        val b = backend().apply { transport.on("session.resume", obj(resumeJson)) }
        val vm = vm(b, stored)
        assertTrue(vm.state.value.loading)
        advanceUntilIdle()

        assertEquals(stored, b.transport.last("session.resume")["session_id"]!!.jsonPrimitive.content)
        assertFalse("session.create" in b.transport.methods())
        val s = vm.state.value
        assertFalse(s.loading)
        assertEquals(live, s.chat.liveSessionId)
        assertEquals(listOf("what kernel?", "6.17.2"), s.chat.items.map {
            when (it) {
                is ChatItem.UserMessage -> it.text
                is ChatItem.AssistantMessage -> it.text
                else -> it.id
            }
        })
        assertEquals(AgentStatus.Idle, s.status)
    }

    @Test
    fun sendAppendsUserMessageAndSubmits() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()

        vm.setInput("  restart the agent  ")
        vm.send()
        advanceUntilIdle()

        val s = vm.state.value
        assertEquals("", s.input)
        assertEquals("restart the agent", (s.chat.items.single() as ChatItem.UserMessage).text)
        assertEquals(AgentStatus.Thinking("flair"), s.chat.status)
        val params = b.transport.last("prompt.submit")
        assertEquals(live, params["session_id"]!!.jsonPrimitive.content)
        assertEquals("restart the agent", params["text"]!!.jsonPrimitive.content)

        vm.send() // empty input: nothing more is sent
        advanceUntilIdle()
        assertEquals(1, b.transport.methods().count { it == "prompt.submit" })
    }

    @Test
    fun sendWhileRunningIsQueued() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("prompt.submit", obj("""{"status":"streaming","user_row_id":1}"""), obj("""{"status":"queued"}"""))
        }
        val vm = vm(b)
        advanceUntilIdle()
        vm.setInput("write a story")
        vm.send()
        b.events.emit(ev("message.start", 1))
        b.events.emit(ev("message.delta", 2, """{"text":"Once"}"""))
        advanceUntilIdle()
        assertFalse("the first send is a plain turn", "queued" in b.transport.last("prompt.submit"))

        vm.setInput("then summarize it")
        vm.send()
        advanceUntilIdle()

        val params = b.transport.last("prompt.submit")
        assertEquals(true, params["queued"]!!.jsonPrimitive.content.toBooleanStrict())
        assertEquals("then summarize it", params["text"]!!.jsonPrimitive.content)
        val s = vm.state.value
        assertEquals("", s.input)
        val echo = s.chat.items.last() as ChatItem.UserMessage
        assertTrue(echo.queued)
        assertEquals("the live turn keeps streaming", AgentStatus.Replying, s.chat.status)
    }

    @Test
    fun steerGoesIntoTheRunningTurnWithoutANewTurn() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("prompt.submit", obj("""{"status":"streaming","user_row_id":1}"""))
            transport.on("session.steer", obj("""{"status":"queued","text":"only lint"}"""))
        }
        val vm = vm(b)
        advanceUntilIdle()
        vm.setInput("run the checks")
        vm.send()
        b.events.emit(ev("message.start", 1))
        b.events.emit(ev("tool.start", 2, """{"tool_id":"t1","name":"terminal"}"""))
        advanceUntilIdle()
        assertTrue(sendItems(vm.state.value, ChatActions()).isEmpty())

        vm.setInput("only lint")
        assertEquals("Steer now", sendItems(vm.state.value, ChatActions()).first().label)
        vm.steer()
        advanceUntilIdle()

        assertEquals("only lint", b.transport.last("session.steer")["text"]!!.jsonPrimitive.content)
        assertEquals("no second turn was submitted", 1, b.transport.calls.count { it.first == "prompt.submit" })
        val s = vm.state.value
        assertEquals("", s.input)
        val bubble = s.chat.items.last() as ChatItem.UserMessage
        assertTrue(bubble.steer)
        assertEquals("the turn keeps running", AgentStatus.Tool("shell command"), s.chat.status)
    }

    @Test
    fun aSteerThatFindsNoTurnIsSentAsAMessage() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("prompt.submit", obj("""{"status":"streaming","user_row_id":1}"""), obj("""{"status":"streaming","user_row_id":5}"""))
            transport.on("session.steer", obj("""{"status":"rejected","text":"only lint"}"""))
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

        assertEquals("only lint", b.transport.last("prompt.submit")["text"]!!.jsonPrimitive.content)
        val users = vm.state.value.chat.items.filterIsInstance<ChatItem.UserMessage>()
        assertEquals(listOf("run the checks", "only lint"), users.map { it.text })
        assertTrue(users.none { it.steer })
    }

    @Test
    fun theSubagentPageReadsTheTailAndActsOnThatChildOnly() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("subagent.tail", obj("""{"available":true,"text":"14:10:09 tool     | -> terminal(sleep 25)"}"""))
            transport.on("subagent.steer", obj("""{"status":"queued"}"""))
            transport.on("subagent.interrupt", obj("""{"found":true}"""))
        }
        val vm = vm(b)
        advanceUntilIdle()
        b.events.emit(ev("subagent.start", 1, """{"subagent_id":"sa-1","goal":"count files","task_index":0,"task_count":1}"""))
        runCurrent()
        vm.openSubagent("sub-sa-1")
        runCurrent()
        assertEquals("14:10:09 tool     | -> terminal(sleep 25)", vm.state.value.subagent?.tail)
        assertEquals("sa-1", b.transport.last("subagent.tail")["subagent_id"]!!.jsonPrimitive.content)

        advanceTimeBy(ChatSubagents.POLL_MS + 1)
        assertEquals("it is read again while the child runs", 2, b.transport.calls.count { it.first == "subagent.tail" })

        var taken: Boolean? = null
        vm.steerSubagent(" also count folders ") { taken = it }
        vm.stopSubagent()
        runCurrent()
        assertEquals(true, taken)
        assertEquals("also count folders", b.transport.last("subagent.steer")["text"]!!.jsonPrimitive.content)
        assertEquals("sa-1", b.transport.last("subagent.interrupt")["subagent_id"]!!.jsonPrimitive.content)
        assertTrue("the turn itself is not stopped", "session.interrupt" !in b.transport.methods())

        // The child ends: one last read, then no more; the server's empty tail does not wipe what was read.
        b.transport.on("subagent.tail", obj("""{"available":false,"text":""}"""))
        b.events.emit(ev("subagent.complete", 2, """{"subagent_id":"sa-1","status":"interrupted","summary":"stopped"}"""))
        advanceTimeBy(ChatSubagents.POLL_MS * 3)
        val reads = b.transport.calls.count { it.first == "subagent.tail" }
        advanceTimeBy(ChatSubagents.POLL_MS * 3)
        assertEquals(reads, b.transport.calls.count { it.first == "subagent.tail" })
        assertEquals("14:10:09 tool     | -> terminal(sleep 25)", vm.state.value.subagent?.tail)

        vm.closeSubagent()
        assertNull(vm.state.value.subagent)
    }

    private val catalogJson = """{"pairs":[["/goal","Set a standing goal"],["/airtable","Airtable"],["/new","New session"]],
        "canon":{"/goal":"/goal","/new":"/new","/reset":"/new"},"commands":{"/goal":{"desktop":null}},"skills":{"/airtable":{"usage":0}}}"""

    @Test
    fun aKnownSlashCommandIsRunOnTheServerAndItsOutputShown() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("commands.catalog", obj(catalogJson))
            transport.on("slash.exec", obj("""{"output":"No active goal. Set one with /goal <text>."}"""))
        }
        val vm = vm(b)
        advanceUntilIdle()
        vm.setInput("/go")
        advanceUntilIdle()
        assertEquals(listOf("/goal"), vm.state.value.commandMatches.map { it.name })

        vm.setInput("/goal status")
        assertTrue("no suggestions once an argument is typed", vm.state.value.commandMatches.isEmpty())
        vm.send()
        advanceUntilIdle()

        assertEquals("/goal status", b.transport.last("slash.exec")["command"]!!.jsonPrimitive.content)
        assertTrue("nothing went to the model", "prompt.submit" !in b.transport.methods())
        val note = vm.state.value.chat.items.single() as ChatItem.CommandNote
        assertEquals("/goal status", note.command)
        assertEquals("No active goal. Set one with /goal <text>.", note.output)
        assertFalse(note.pending)
        assertEquals("", vm.state.value.input)
        assertEquals(AgentStatus.Idle, vm.state.value.chat.status)
    }

    @Test
    fun aSkillCommandIsDispatchedAndSentAsATurnThatShowsTheCommand() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("commands.catalog", obj(catalogJson))
            transport.rpcErrors["slash.exec"] = RpcException(4018, "skill command: use command.dispatch for /airtable")
            transport.on("command.dispatch", obj("""{"type":"skill","message":"[skill body] cats","name":"airtable","display":"/airtable cats"}"""))
            transport.on("prompt.submit", obj("""{"status":"streaming","user_row_id":1}"""))
        }
        val vm = vm(b)
        advanceUntilIdle()
        vm.setInput("/airtable cats")
        advanceUntilIdle()
        vm.send()
        advanceUntilIdle()

        val dispatch = b.transport.last("command.dispatch")
        assertEquals("airtable", dispatch["name"]!!.jsonPrimitive.content)
        assertEquals("cats", dispatch["arg"]!!.jsonPrimitive.content)
        assertEquals("[skill body] cats", b.transport.last("prompt.submit")["text"]!!.jsonPrimitive.content)
        val bubble = vm.state.value.chat.items.single() as ChatItem.UserMessage
        assertEquals("/airtable cats", bubble.text)
        assertEquals("[skill body] cats", bubble.promptText)
    }

    @Test
    fun slashTextTheServerDoesNotKnowIsAMessage() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("commands.catalog", obj(catalogJson))
            transport.on("prompt.submit", obj("""{"status":"streaming","user_row_id":1}"""))
        }
        val vm = vm(b)
        advanceUntilIdle()
        vm.setInput("/etc/hosts is empty, why?")
        advanceUntilIdle()
        vm.send()
        advanceUntilIdle()
        assertEquals("/etc/hosts is empty, why?", b.transport.last("prompt.submit")["text"]!!.jsonPrimitive.content)
        assertTrue("slash.exec" !in b.transport.methods())

        // A command the app owns is refused with a hint and stays in the composer.
        vm.setInput("/new")
        vm.send()
        advanceUntilIdle()
        assertEquals("/new", vm.state.value.input)
        assertTrue("slash.exec" !in b.transport.methods())
    }

    @Test
    fun aCommandSentBeforeTheCatalogAnsweredWaitsForIt() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val b = backend().apply {
            transport.on("commands.catalog", obj(catalogJson))
            transport.gateNext["commands.catalog"] = gate
            transport.on("slash.exec", obj("""{"output":"No active goal."}"""))
        }
        val vm = vm(b)
        advanceUntilIdle()
        vm.setInput("/goal")
        vm.send()
        advanceUntilIdle()
        assertTrue("held until the catalog says whether it is a command", "prompt.submit" !in b.transport.methods() && "slash.exec" !in b.transport.methods())
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals("/goal", b.transport.last("slash.exec")["command"]!!.jsonPrimitive.content)
        assertTrue("prompt.submit" !in b.transport.methods())
    }

    @Test
    fun aRefusedCommandShowsTheServersReason() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("commands.catalog", obj("""{"pairs":[["/undo","Undo"]],"canon":{"/undo":"/undo"}}"""))
            transport.rpcErrors["slash.exec"] = RpcException(4018, "no user messages to undo")
            transport.rpcErrors["command.dispatch"] = RpcException(4018, "no user messages to undo")
        }
        val vm = vm(b)
        advanceUntilIdle()
        vm.setInput("/undo")
        advanceUntilIdle()
        vm.send()
        advanceUntilIdle()
        val note = vm.state.value.chat.items.single() as ChatItem.CommandNote
        assertTrue(note.failed)
        assertEquals("no user messages to undo", note.output)
    }

    /** As Hermes lists them: `/compact` is an alias of `/compress` and `/fork` one of `/branch`. */
    private val ownCatalogJson = """{"pairs":[["/model","Switch model"],["/compress","Compress the context"],["/branch","Branch the session"]],
        "canon":{"/model":"/model","/compress":"/compress","/compact":"/compress","/branch":"/branch","/fork":"/branch"}}"""

    @Test
    fun onHermesOneABareModelCompactOrForkRunsTheAppsOwnControlInsteadOfTheServer() = runTest(dispatcher) {
        val history = """{"messages":[{"role":"user","text":"one","row_id":1},{"role":"assistant","text":"first","row_id":2}]}"""
        val b = backend().apply {
            transport.stopKeepsQueue = true
            transport.on("commands.catalog", obj(ownCatalogJson))
            transport.on("session.resume", obj("""{"session_id":"live-1","stored_session_id":"stored-1",${history.trim().drop(1)}"""))
            transport.on("session.history", obj(history))
            transport.on("session.compress", obj("""{"status":"compressed","summary":{"headline":"Compressed 2 → 1 messages"}}"""))
            transport.on("session.branch", obj("""{"session_id":"kid-live","stored_session_id":"kid-stored","message_count":2,
                "messages":[{"role":"user","text":"one","row_id":9},{"role":"assistant","text":"first","row_id":10}]}"""))
        }
        val vm = vm(b, "stored-1")
        advanceUntilIdle()
        val opened = mutableListOf<String>()
        val job = launch { vm.branched.collect { opened += it } }
        fun typed(text: String) {
            vm.setInput(text)
            advanceUntilIdle()
            vm.send()
            advanceUntilIdle()
            assertEquals("$text clears the composer", "", vm.state.value.input)
        }

        typed("/model")
        assertEquals("the model picker opens", ChatMenu.Model, vm.state.value.menu)

        typed("/compact")
        assertEquals(1, b.transport.methods().count { it == "session.compress" })
        assertEquals("live-1", b.transport.last("session.compress")["session_id"]!!.jsonPrimitive.content)
        assertEquals(listOf("Compressed 2 → 1 messages"), b.toasts)

        typed("/fork")
        assertEquals("branched through the latest reply", 2L, b.transport.last("session.branch")["through_row_id"]!!.jsonPrimitive.content.toLong())
        assertEquals(listOf("kid-stored"), opened)

        assertTrue("none went to Hermes as a command", "slash.exec" !in b.transport.methods() && "command.dispatch" !in b.transport.methods())
        assertTrue("no command notes", vm.state.value.chat.items.none { it is ChatItem.CommandNote })
        job.cancel()
    }

    @Test
    fun onHermesOneACompactOrForkWithAnArgumentGoesToHermesUnderItsCanonicalName() = runTest(dispatcher) {
        val b = backend().apply {
            transport.stopKeepsQueue = true
            transport.on("commands.catalog", obj(ownCatalogJson))
            transport.on("session.history", obj("""{"messages":[]}"""))
            transport.on("slash.exec", obj("""{"output":"compress: ok"}"""))
        }
        val vm = vm(b)
        advanceUntilIdle()

        // A bare /fork with nothing to branch from says so.
        vm.setInput("/fork")
        advanceUntilIdle()
        vm.send()
        advanceUntilIdle()
        assertEquals(listOf("Nothing to branch from yet"), b.toasts)
        assertTrue("session.branch" !in b.transport.methods() && "slash.exec" !in b.transport.methods())

        vm.setInput("/compact the API design")
        vm.send()
        advanceUntilIdle()
        assertEquals("/compress the API design", b.transport.last("slash.exec")["command"]!!.jsonPrimitive.content)
        assertTrue("not the app's Compact", "session.compress" !in b.transport.methods())
        val note = vm.state.value.chat.items.single() as ChatItem.CommandNote
        assertEquals("the note shows what was typed", "/compact the API design", note.command)
        assertEquals("compress: ok", note.output)
    }

    @Test
    fun branchingFromTheUsersMessageOpensAChildWithThatMessageAsADraft() = runTest(dispatcher) {
        val history = """{"messages":[{"role":"user","text":"one","row_id":1},{"role":"assistant","text":"first","row_id":2},
            {"role":"tool","name":"terminal","tool_call_id":"c1"},{"role":"user","text":"two","row_id":4},{"role":"assistant","text":"second","row_id":5}]}"""
        val b = backend().apply {
            transport.on("session.resume", obj("""{"session_id":"live-1","stored_session_id":"stored-1",${history.trim().drop(1)}"""))
            transport.on("session.history", obj(history))
            transport.on("session.branch", obj("""{"session_id":"kid-live","stored_session_id":"kid-stored","message_count":2,
                "messages":[{"role":"user","text":"one","row_id":9},{"role":"assistant","text":"first","row_id":10}]}"""))
        }
        val vm = vm(b, "stored-1")
        advanceUntilIdle()
        val opened = mutableListOf<String>()
        val job = launch { vm.branched.collect { opened += it } }
        val second = vm.state.value.chat.items.first { it is ChatItem.UserMessage && (it as ChatItem.UserMessage).text == "two" }
        assertTrue(messageItems(vm.state.value.copy(messageMenu = second.id), ChatActions()).any { it.label == "Branch from here" })

        vm.branch(second.id)
        advanceUntilIdle()

        assertEquals(2, b.transport.last("session.branch")["count"]!!.jsonPrimitive.content.toInt())
        assertEquals("the child's live session is left to its own screen", "kid-live", b.transport.last("session.close")["session_id"]!!.jsonPrimitive.content)
        assertEquals(listOf("kid-stored"), opened)
        assertEquals("two", b.takeDraft("kid-stored"))
        assertFalse(vm.state.value.branching)
        job.cancel()
    }

    @Test
    fun aReclaimedLiveSessionIsResumedAtOnce() = runTest(dispatcher) {
        val b = backend().apply { transport.on("session.resume", obj(resumeJson)) }
        val vm = vm(b, stored)
        advanceUntilIdle()
        val resumes = b.transport.calls.count { it.first == "session.resume" }
        // Another session's reclaim is not ours.
        b.events.emit(Frame.Event("session.reclaimed", "", null, obj("""{"session_id":"someone-else","stored_session_id":"x","reason":"lru_evict"}""")))
        advanceUntilIdle()
        assertEquals(resumes, b.transport.calls.count { it.first == "session.resume" })

        b.events.emit(Frame.Event("session.reclaimed", "", null, obj("""{"session_id":"$live","stored_session_id":"$stored","reason":"idle_timeout"}""")))
        advanceUntilIdle()
        assertEquals(resumes + 1, b.transport.calls.count { it.first == "session.resume" })
        assertEquals(stored, b.transport.last("session.resume")["session_id"]!!.jsonPrimitive.content)
    }

    @Test
    fun aReplayGapForTheBoundSessionResumesItAtOnce() = runTest(dispatcher) {
        val b = backend().apply { transport.on("session.resume", obj(resumeJson)) }
        val vm = vm(b, stored)
        advanceUntilIdle()
        val resumes = b.transport.calls.count { it.first == "session.resume" }
        // Another session's gap is not ours.
        b.events.emit(Frame.Event("session.replay_gap", "someone-else", null, obj("""{"replay_epoch":"e1","latest_seq":40}""")))
        advanceUntilIdle()
        assertEquals(resumes, b.transport.calls.count { it.first == "session.resume" })

        // The socket stays up, so only the gap itself can bring the subscription back.
        b.events.emit(Frame.Event("session.replay_gap", live, null, obj("""{"replay_epoch":"e1","latest_seq":40}""")))
        advanceUntilIdle()
        assertEquals(resumes + 1, b.transport.calls.count { it.first == "session.resume" })
        assertEquals(stored, b.transport.last("session.resume")["session_id"]!!.jsonPrimitive.content)
        assertFalse(vm.state.value.offline)
    }

    @Test
    fun openingOnHermesOneStartsTheWatermarkAtTheSnapshotNotTheStreamHead() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("session.resume", obj(resumeJson.replace("\"running\":false", "\"running\":true,\"last_sequence\":14")))
            transport.on("session.events.since", obj("""{"events":[],"latest_seq":30,"truncated":true}"""))
        }
        val vm = vm(b, stored)
        advanceUntilIdle()
        assertEquals(14L, vm.state.value.chat.lastSeq)
        assertFalse("no ring probe: the snapshot already names its seq", "session.events.since" in b.transport.methods())

        // Published after the snapshot, before the ring's later head: still applied.
        b.events.emit(ev("tool.start", 15, """{"tool_id":"t15","name":"terminal"}"""))
        advanceUntilIdle()
        assertTrue(vm.state.value.chat.items.any { it.id == "t15" })
        assertEquals(15L, vm.state.value.chat.lastSeq)
    }

    @Test
    fun aHermesOneReconnectKeepsTheLiveEventsPublishedAfterTheResumeSnapshot() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("session.resume", obj(resumeJson.replace("\"running\":false", "\"running\":true,\"last_sequence\":14")))
        }
        val vm = vm(b, stored)
        advanceUntilIdle()

        // Same live id on reconnect; the snapshot covers up to 20, but events.since answers later, at head 23.
        b.transport.on("session.resume", obj(resumeJson.replace("\"running\":false", "\"running\":true,\"last_sequence\":20")))
        b.transport.on("session.events.since", obj("""{"events":[],"latest_seq":23,"truncated":true}"""))
        val replayGate = CompletableDeferred<Unit>()
        b.transport.gateNext["session.events.since"] = replayGate
        b.connection.value = ConnectionState.Reconnecting
        advanceUntilIdle()
        b.connection.value = ConnectionState.Connected
        advanceUntilIdle()
        assertEquals(14L, b.transport.last("session.events.since")["last_seen"]!!.jsonPrimitive.long)
        // Live, held while the replay is in flight; the turn ends among them.
        b.events.emit(ev("tool.start", 21, """{"tool_id":"t21","name":"terminal"}"""))
        b.events.emit(ev("message.complete", 22, """{"text":"done"}"""))
        advanceUntilIdle()
        replayGate.complete(Unit)
        advanceUntilIdle()

        val s = vm.state.value.chat
        assertTrue("the held tool row past the snapshot applies", s.items.any { it.id == "t21" })
        assertEquals(22L, s.lastSeq)
        assertEquals(AgentStatus.Idle, s.status)
    }

    @Test
    fun queuedBubbleBecomesSentWhenItsTurnStarts() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("prompt.submit", obj("""{"status":"streaming","user_row_id":1}"""), obj("""{"status":"queued"}"""))
        }
        val vm = vm(b)
        advanceUntilIdle()
        vm.setInput("first")
        vm.send()
        b.events.emit(ev("message.start", 1))
        advanceUntilIdle()
        vm.setInput("second")
        vm.send()
        advanceUntilIdle()
        fun echo() = vm.state.value.chat.items.first { it is ChatItem.UserMessage && it.text == "second" } as ChatItem.UserMessage
        assertTrue(echo().queued)

        b.events.emit(ev("message.complete", 2, """{"text":"one","persisted_turn":{"user_row_id":1}}"""))
        advanceUntilIdle()
        assertTrue("still waiting for its turn", echo().queued)
        vm.setInput("third") // idle between turns, but the server is about to run "second": this one queues too
        vm.send()
        advanceUntilIdle()
        assertEquals(true, b.transport.last("prompt.submit")["queued"]!!.jsonPrimitive.content.toBooleanStrict())
        b.events.emit(ev("message.start", 3))
        advanceUntilIdle()
        assertFalse(echo().queued)
        b.events.emit(ev("message.complete", 4, """{"text":"two","persisted_turn":{"user_row_id":5}}"""))
        advanceUntilIdle()
        assertEquals(5L, echo().rowId)
    }

    @Test
    fun sendWhileAnApprovalWaitsIsQueued() = runTest(dispatcher) {
        val b = backend().apply { transport.on("prompt.submit", obj("""{"status":"queued"}""")) }
        val vm = vm(b)
        advanceUntilIdle()
        b.serverRequests.emit(approval("srq-1"))
        advanceUntilIdle()
        assertEquals(AgentStatus.Approval, vm.state.value.chat.status)
        vm.setInput("also check the logs")
        vm.send()
        advanceUntilIdle()
        assertEquals(true, b.transport.last("prompt.submit")["queued"]!!.jsonPrimitive.content.toBooleanStrict())
        assertEquals("the approval still waits", AgentStatus.Approval, vm.state.value.chat.status)
    }

    @Test
    fun sendWhileAQuestionWaitsIsQueued() = runTest(dispatcher) {
        val b = backend().apply { transport.on("prompt.submit", obj("""{"status":"queued"}""")) }
        val vm = vm(b)
        advanceUntilIdle()
        b.serverRequests.emit(clarify("srq-c"))
        advanceUntilIdle()
        vm.setInput("blue, by the way")
        vm.send()
        advanceUntilIdle()
        assertEquals(true, b.transport.last("prompt.submit")["queued"]!!.jsonPrimitive.content.toBooleanStrict())
    }

    @Test
    fun stopTurnsAQueuedSendIntoNotSentAndRetrySendsIt() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on(
                "prompt.submit",
                obj("""{"status":"streaming","user_row_id":1}"""), obj("""{"status":"queued"}"""),
                obj("""{"status":"streaming","user_row_id":4}"""),
            )
        }
        val vm = vm(b)
        advanceUntilIdle()
        vm.setInput("first")
        vm.send()
        b.events.emit(ev("message.start", 1))
        advanceUntilIdle()
        vm.setInput("second")
        vm.send()
        advanceUntilIdle()
        fun echo() = vm.state.value.chat.items.first { it is ChatItem.UserMessage && it.text == "second" } as ChatItem.UserMessage

        b.transport.on("session.interrupt", obj("""{"status":"interrupted"}"""))
        vm.interrupt()
        advanceUntilIdle()
        b.events.emit(ev("message.complete", 2, """{"text":"","status":"interrupted"}"""))
        advanceUntilIdle()
        assertTrue("purged by Stop: Not sent", echo().failed)
        assertFalse(echo().queued)

        vm.retrySend(echo().id)
        advanceUntilIdle()
        assertEquals(3, b.transport.methods().count { it == "prompt.submit" })
        val params = b.transport.last("prompt.submit")
        assertEquals("second", params["text"]!!.jsonPrimitive.content)
        assertFalse("idle now: a plain send", "queued" in params)
        assertFalse(echo().failed)
        assertEquals(4L, echo().rowId)
    }

    @Test
    fun purgedEchoSurvivesARebuild() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("prompt.submit", obj("""{"status":"streaming","user_row_id":1}"""), obj("""{"status":"queued"}"""))
        }
        val vm = vm(b)
        advanceUntilIdle()
        vm.setInput("first")
        vm.send()
        b.events.emit(ev("message.start", 1))
        advanceUntilIdle()
        vm.setInput("second")
        vm.send()
        advanceUntilIdle()
        b.transport.on("session.interrupt", obj("""{"status":"interrupted"}"""))
        vm.interrupt()
        advanceUntilIdle()
        b.events.emit(ev("message.complete", 2, """{"text":"","status":"interrupted"}"""))
        advanceUntilIdle()
        assertTrue((vm.state.value.chat.items.last() as ChatItem.UserMessage).failed)

        // The live session expired: the resume retired the never-drained row, so the history lacks it.
        b.transport.on(
            "session.resume",
            obj(
                """{"session_id":"beef0001","stored_session_id":"$stored","running":false,"messages":[
                  {"role":"user","text":"first","row_id":1}
                ]}""",
            ),
        )
        b.transport.on("session.events.since", obj("""{"events":[],"latest_seq":0,"truncated":false,"open_requests":[]}"""))
        b.connection.value = ConnectionState.Reconnecting
        advanceUntilIdle()
        b.connection.value = ConnectionState.Connected
        advanceUntilIdle()

        val users = vm.state.value.chat.items.filterIsInstance<ChatItem.UserMessage>()
        assertEquals("one bubble per message", listOf("first", "second"), users.map { it.text })
        val notSent = users.last()
        assertTrue("still Not sent after the rebuild", notSent.failed)
        assertFalse(users.first().failed)

        b.transport.on("prompt.submit", obj("""{"status":"streaming","user_row_id":3}"""))
        vm.retrySend(notSent.id)
        advanceUntilIdle()
        val submit = b.transport.last("prompt.submit")
        assertEquals("beef0001", submit["session_id"]!!.jsonPrimitive.content)
        assertEquals("second", submit["text"]!!.jsonPrimitive.content)
        val retried = vm.state.value.chat.items.first { it.id == notSent.id } as ChatItem.UserMessage
        assertFalse(retried.failed)
        assertEquals(3L, retried.rowId)
    }

    @Test
    fun aRunningSameTextMessageStaysSentAfterARebuild() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("prompt.submit", obj("""{"status":"streaming","user_row_id":1}"""), obj("""{"status":"queued"}"""))
        }
        val vm = vm(b)
        advanceUntilIdle()
        vm.setInput("continue")
        vm.send()
        b.events.emit(ev("message.start", 1))
        advanceUntilIdle()
        vm.setInput("continue") // the same text, queued behind it
        vm.send()
        advanceUntilIdle()
        b.transport.on("session.interrupt", obj("""{"status":"interrupted"}"""))
        vm.interrupt()
        advanceUntilIdle()
        b.events.emit(ev("message.complete", 2, """{"text":"","status":"interrupted"}"""))
        advanceUntilIdle()
        val notSent = vm.state.value.chat.items.last() as ChatItem.UserMessage
        assertTrue(notSent.failed)

        // Another "continue" was sent from elsewhere and runs; the purged row was retired by the resume.
        b.transport.on(
            "session.resume",
            obj(
                """{"session_id":"beef0001","stored_session_id":"$stored","running":true,"messages":[
                  {"role":"user","text":"continue","row_id":1},
                  {"role":"user","text":"continue","row_id":5}
                ]}""",
            ),
        )
        b.transport.on("session.events.since", obj("""{"events":[],"latest_seq":0,"truncated":false,"open_requests":[]}"""))
        b.connection.value = ConnectionState.Reconnecting
        advanceUntilIdle()
        b.connection.value = ConnectionState.Connected
        advanceUntilIdle()

        val users = vm.state.value.chat.items.filterIsInstance<ChatItem.UserMessage>()
        // The first message was on screen as its local echo: the rebuild keeps that id (row 1 is its row).
        assertEquals(listOf("u-l1", "h-5", notSent.id), users.map { it.id })
        assertEquals("the running row stays sent", listOf(false, false, true), users.map { it.failed })
    }

    @Test
    fun aStaleStopAckKeepsTheFlagWhileAQueuedTurnIsNext() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("prompt.submit", obj("""{"status":"streaming","user_row_id":1}"""), obj("""{"status":"queued"}"""))
            transport.on("session.interrupt", obj("""{"status":"interrupted"}"""))
        }
        val vm = vm(b)
        advanceUntilIdle()
        vm.setInput("first")
        vm.send()
        b.events.emit(ev("message.start", 1))
        advanceUntilIdle()
        for (text in listOf("b", "c")) {
            vm.setInput(text)
            vm.send()
            advanceUntilIdle()
        }
        // The live turn ends on its own; Stop is tapped (and answered) before B's turn starts.
        b.events.emit(ev("message.complete", 2, """{"text":"one"}"""))
        advanceUntilIdle()
        vm.interrupt()
        advanceUntilIdle()
        assertTrue("B's turn end is still to come", vm.state.value.chat.stopRequested)
        b.events.emit(ev("message.start", 3))
        b.events.emit(ev("message.complete", 4, """{"text":"","status":"interrupted"}"""))
        advanceUntilIdle()
        fun echo(text: String) = vm.state.value.chat.items.first { it is ChatItem.UserMessage && it.text == text } as ChatItem.UserMessage
        assertFalse("B ran", echo("b").failed)
        assertTrue("C was purged", echo("c").failed)
        assertFalse(vm.state.value.chat.stopRequested)
    }

    @Test
    fun aTruncatedSameLiveReconnectKeepsTheStopFlagOnlyWhileTheSessionRuns() = runTest(dispatcher) {
        val b = backend().apply { transport.on("session.interrupt", obj("""{"status":"interrupted"}""")) }
        val vm = vm(b)
        advanceUntilIdle()
        b.events.emit(ev("message.start", 1))
        advanceUntilIdle()
        vm.interrupt()
        advanceUntilIdle()
        assertTrue(vm.state.value.chat.stopRequested)

        // Still running after a truncated replay: the stopped turn's end is still to come.
        b.transport.on("session.resume", obj(resumeJson.replace("\"running\":false", "\"running\":true")))
        b.transport.on("session.events.since", obj("""{"events":[],"latest_seq":7,"truncated":true}"""))
        b.connection.value = ConnectionState.Reconnecting
        advanceUntilIdle()
        b.connection.value = ConnectionState.Connected
        advanceUntilIdle()
        assertEquals(live, vm.state.value.chat.liveSessionId)
        assertTrue("the turn end will still clear it", vm.state.value.chat.stopRequested)

        // The turn ended while offline and the ring lost its end: no turn end will clear the flag, so it goes.
        b.transport.on("session.resume", obj(resumeJson))
        b.transport.on("session.events.since", obj("""{"events":[],"latest_seq":9,"truncated":true}"""))
        b.connection.value = ConnectionState.Reconnecting
        advanceUntilIdle()
        b.connection.value = ConnectionState.Connected
        advanceUntilIdle()
        assertEquals(live, vm.state.value.chat.liveSessionId)
        assertFalse("a later natural turn end must not purge a queued send", vm.state.value.chat.stopRequested)
    }

    @Test
    fun aStopAckForAnOldLiveSessionIsIgnored() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        b.events.emit(ev("message.start", 1))
        advanceUntilIdle()
        val ack = CompletableDeferred<Unit>()
        b.transport.gateNext["session.interrupt"] = ack
        // The gated (first) call reads its answer last: the second Stop's call, not gated, takes "interrupted" first.
        b.transport.on("session.interrupt", obj("""{"status":"interrupted"}"""), obj("""{"status":"not_interrupted"}"""))
        vm.interrupt()
        advanceUntilIdle()
        // The session is replaced meanwhile and a new Stop is pending there.
        b.transport.on("session.resume", obj(resumeJson.replace(live, "beef0001").replace("\"running\":false", "\"running\":true")))
        b.transport.on("session.events.since", obj("""{"events":[],"latest_seq":0,"truncated":false,"open_requests":[]}"""))
        b.connection.value = ConnectionState.Reconnecting
        advanceUntilIdle()
        b.connection.value = ConnectionState.Connected
        advanceUntilIdle()
        assertEquals("beef0001", vm.state.value.chat.liveSessionId)
        vm.interrupt()
        ack.complete(Unit)
        advanceUntilIdle()
        assertTrue("the old session's answer leaves the new Stop alone", vm.state.value.chat.stopRequested)
    }

    @Test
    fun retryOfAFailedSendWhileATurnRunsIsQueued() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("prompt.submit", obj("""{"status":"streaming","user_row_id":1}"""), obj("""{"status":"queued"}"""))
        }
        val vm = vm(b)
        advanceUntilIdle()
        vm.setInput("first")
        vm.send()
        b.events.emit(ev("message.start", 1))
        advanceUntilIdle()
        b.transport.failNext["prompt.submit"] = null
        vm.setInput("second")
        vm.send()
        advanceUntilIdle()
        val failed = vm.state.value.chat.items.last() as ChatItem.UserMessage
        assertTrue(failed.failed)
        assertFalse(failed.queued)
        assertTrue("the live turn goes on", vm.state.value.chat.status is AgentStatus.Thinking)

        vm.retrySend(failed.id)
        advanceUntilIdle()
        assertEquals(true, b.transport.last("prompt.submit")["queued"]!!.jsonPrimitive.content.toBooleanStrict())
        assertTrue((vm.state.value.chat.items.last() as ChatItem.UserMessage).queued)
    }

    @Test
    fun anAttachmentSentWhileATurnRunsIsQueued() = runTest(dispatcher) {
        val b = backend().apply {
            cannedAttach()
            transport.on("prompt.submit", obj("""{"status":"streaming","user_row_id":1}"""), obj("""{"status":"queued"}"""))
        }
        val vm = vm(b)
        advanceUntilIdle()
        vm.setInput("first")
        vm.send()
        b.events.emit(ev("message.start", 1))
        vm.attach(listOf(notes))
        advanceUntilIdle()
        vm.setInput("read this next")
        vm.send()
        advanceUntilIdle()
        val params = b.transport.last("prompt.submit")
        assertEquals(true, params["queued"]!!.jsonPrimitive.content.toBooleanStrict())
        assertEquals("@file:attachments/notes.txt\n\nread this next", params["text"]!!.jsonPrimitive.content)
        assertEquals(listOf("notes.txt"), (vm.state.value.chat.items.last() as ChatItem.UserMessage).attachments)
    }

    /** A queued send carrying an image and a file, purged by Stop (an interrupted turn end): its bubble is Not sent. */
    private suspend fun kotlinx.coroutines.test.TestScope.stoppedQueuedSendWithAnImage(b: FakeBackend, vm: ChatViewModel): String {
        advanceUntilIdle()
        vm.setInput("first")
        vm.send()
        b.events.emit(ev("message.start", 1))
        vm.attach(listOf(png, notes))
        advanceUntilIdle()
        vm.setInput("look")
        vm.send()
        advanceUntilIdle()
        assertTrue(vm.state.value.attachments.isEmpty())
        b.transport.on("session.interrupt", obj("""{"status":"interrupted"}"""))
        vm.interrupt()
        advanceUntilIdle()
        b.events.emit(ev("message.complete", 2, """{"text":"","status":"interrupted"}"""))
        advanceUntilIdle()
        val failed = vm.state.value.chat.items.last() as ChatItem.UserMessage
        assertTrue(failed.failed)
        return failed.id
    }

    @Test
    fun aStoppedQueuedSendDoesNotRestoreItsConsumedImage() = runTest(dispatcher) {
        val queued = """{"status":"queued"}"""
        for (retry in listOf(true, false)) {
            val b = backend().apply {
                cannedAttach()
                transport.on("prompt.submit", obj("""{"status":"streaming","user_row_id":1}"""), obj(queued))
            }
            val vm = vm(b)
            val id = stoppedQueuedSendWithAnImage(b, vm)
            if (retry) vm.retrySend(id) else vm.dismissFailed(id)
            advanceUntilIdle()
            assertEquals("the server took the image with the purged send", listOf(AttachmentKind.File), vm.state.value.attachments.map { it.kind })
            assertEquals("look", vm.state.value.input)
            if (retry) assertEquals("Attach the images again, then send", b.toasts.last())
            assertTrue(vm.state.value.chat.items.none { it.id == id })
        }
    }

    @Test
    fun noRewindWhileAQueuedSendWaitsBetweenTurns() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("prompt.submit", obj("""{"status":"streaming","user_row_id":1}"""), obj("""{"status":"queued"}"""))
        }
        val vm = vm(b)
        advanceUntilIdle()
        vm.setInput("first")
        vm.send()
        b.events.emit(ev("message.start", 1))
        advanceUntilIdle()
        vm.setInput("second")
        vm.send()
        b.events.emit(ev("message.complete", 2, """{"text":"one","persisted_turn":{"user_row_id":1,"final_assistant_row_id":2}}"""))
        advanceUntilIdle()
        assertEquals(AgentStatus.Idle, vm.state.value.chat.status)
        assertFalse(ChatEdits.rewindable(vm.state.value))
    }

    @Test
    fun queuedSendThatRunsAtOnceIsNotMarkedQueued() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("prompt.submit", obj("""{"status":"streaming","user_row_id":1}"""), obj("""{"status":"streaming","user_row_id":3}"""))
        }
        val vm = vm(b)
        advanceUntilIdle()
        vm.setInput("first")
        vm.send()
        b.events.emit(ev("message.start", 1))
        advanceUntilIdle()
        vm.setInput("second")
        vm.send() // the turn ended on the server meanwhile: it ran at once
        advanceUntilIdle()

        assertEquals(true, b.transport.last("prompt.submit")["queued"]!!.jsonPrimitive.content.toBooleanStrict())
        val echo = vm.state.value.chat.items.last { it is ChatItem.UserMessage } as ChatItem.UserMessage
        assertFalse(echo.queued)
        assertEquals(3L, echo.rowId)
    }

    @Test
    fun streamedReplyUpdatesState() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()

        b.events.emit(ev("message.start", 1))
        b.events.emit(ev("message.delta", 2, """{"text":"Hello"}"""))
        b.events.emit(ev("message.delta", 3, """{"text":", world"}"""))
        b.events.emit(ev("message.delta", 4, """{"text":"IGNORED"}""", session = "other123")) // another chat
        advanceUntilIdle()

        val streaming = vm.state.value.chat.items.single() as ChatItem.AssistantMessage
        assertEquals("Hello, world", streaming.text)
        assertTrue(streaming.streaming)
        assertEquals(AgentStatus.Replying, vm.state.value.status)

        b.events.emit(ev("message.complete", 5, """{"text":"Hello, world!"}"""))
        advanceUntilIdle()
        val done = vm.state.value.chat.items.single() as ChatItem.AssistantMessage
        assertEquals("Hello, world!", done.text)
        assertFalse(done.streaming)
        assertEquals(AgentStatus.Idle, vm.state.value.status)
        assertEquals(5L, vm.state.value.chat.lastSeq)
    }

    @Test
    fun approveRespondsOnceAndMarksAnswered() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()

        b.serverRequests.emit(approval("srq-1"))
        advanceUntilIdle()
        assertEquals(AgentStatus.Approval, vm.state.value.status)

        vm.approve("srq-1")
        vm.approve("srq-1") // double tap
        advanceUntilIdle()

        val (id, result) = b.transport.responses.single()
        assertEquals("srq-1", id)
        assertEquals("once", result["choice"]!!.jsonPrimitive.content)
        val card = vm.state.value.chat.items.single() as ChatItem.Approval
        assertTrue(card.answered)
        assertEquals(ApprovalChoice.once, vm.state.value.decisions["srq-1"])
        assertTrue("srq-1" in b.answeredRequestIds)

        b.serverRequests.emit(approval("srq-2"))
        advanceUntilIdle()
        vm.deny("srq-2")
        advanceUntilIdle()
        assertEquals("deny", b.transport.responses.last().second["choice"]!!.jsonPrimitive.content)
        assertEquals(ApprovalChoice.deny, vm.state.value.decisions["srq-2"])
    }

    @Test
    fun answeredApprovalFromReplayIsIgnored() = runTest(dispatcher) {
        val b = backend()
        // Already in ConnectionManager's replay buffer when the screen subscribes, and answered elsewhere.
        b.serverRequests.emit(approval("srq-old"))
        b.serverRequests.emit(approval("srq-open"))
        b.serverRequests.emit(approval("srq-foreign", session = "ffff0000"))
        b.answeredRequestIds += "srq-old"
        val vm = vm(b)
        advanceUntilIdle()

        val cards = vm.state.value.chat.items.filterIsInstance<ChatItem.Approval>()
        assertEquals(listOf("srq-open"), cards.map { it.id })
    }

    @Test
    fun withdrawnApprovalNotReadoptedFromReplay() = runTest(dispatcher) {
        // New chat: a withdrawn request still sits in the 16-entry replay, but the container saw it closed.
        val b = backend()
        b.serverRequests.emit(approval("srq-withdrawn"))
        b.serverRequests.emit(approval("srq-open"))
        b.closedRequestIds.add("srq-withdrawn")
        val vm = vm(b)
        advanceUntilIdle()
        assertEquals(listOf("srq-open"), vm.state.value.chat.items.filterIsInstance<ChatItem.Approval>().map { it.id })

        // Resumed chat: the snapshot's open_requests is authoritative; a replayed id it does not list is dead.
        val r = backend().apply {
            transport.on(
                "session.resume",
                obj(
                    resumeJson.replace(
                        "\"running\":false",
                        "\"running\":true,\"open_requests\":[{\"id\":\"srq-live\",\"method\":\"approval\"," +
                            "\"params\":{\"request_id\":\"req-live\",\"command\":\"ls\"}}]",
                    ),
                ),
            )
        }
        r.serverRequests.emit(approval("srq-stale"))
        r.serverRequests.emit(approval("srq-live"))
        val resumed = vm(r, stored)
        advanceUntilIdle()
        assertEquals(listOf("srq-live"), resumed.state.value.chat.items.filterIsInstance<ChatItem.Approval>().map { it.id })

        // A genuinely new request after the snapshot is still shown.
        r.serverRequests.emit(approval("srq-new"))
        advanceUntilIdle()
        assertEquals(
            listOf("srq-live", "srq-new"),
            resumed.state.value.chat.items.filterIsInstance<ChatItem.Approval>().map { it.id },
        )
    }

    @Test
    fun approveNotSentRevertsCard() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        b.serverRequests.emit(approval("srq-1"))
        advanceUntilIdle()

        b.transport.respondOk = false
        vm.approve("srq-1")
        advanceUntilIdle()
        val card = vm.state.value.chat.items.single() as ChatItem.Approval
        assertFalse("not sent: the user can answer again", card.answered)
        assertFalse("srq-1" in b.answeredRequestIds)
        assertNull(vm.state.value.decisions["srq-1"])
        assertEquals(AgentStatus.Approval, vm.state.value.status)
        assertTrue(b.toasts.any { it.startsWith("Couldn’t send the answer") })

        b.transport.respondOk = true
        vm.approve("srq-1")
        advanceUntilIdle()
        assertTrue((vm.state.value.chat.items.single() as ChatItem.Approval).answered)
        assertTrue("srq-1" in b.answeredRequestIds)
    }

    private fun clarify(id: String, session: String = live) = Frame.ServerRequest(
        id, "clarify",
        obj(
            """{"session_id":"$session","questions":[
                 {"qid":"q1","question":"Which colour?","choices":["red","green","blue"],"multi_select":false},
                 {"qid":"q2","question":"Why?","choices":null,"multi_select":false}]}""",
        ),
    )

    @Test
    fun sendClarifyAnswersEncodesNulls() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        b.serverRequests.emit(clarify("srq-c"))
        advanceUntilIdle()
        assertEquals(AgentStatus.Question, vm.state.value.status)

        vm.answerClarify("srq-c", mapOf("q1" to "red", "q2" to null))
        vm.answerClarify("srq-c", mapOf("q1" to "blue", "q2" to null)) // double tap
        advanceUntilIdle()

        val (id, result) = b.transport.responses.single()
        assertEquals("srq-c", id)
        assertEquals("""{"answers":{"q1":"red","q2":null}}""", result.toString())
        val card = vm.state.value.chat.items.single() as ChatItem.Clarify
        assertTrue(card.answered)
        assertEquals(mapOf("q1" to "red", "q2" to null), card.answers)
        assertTrue("srq-c" in b.answeredRequestIds)
        assertTrue(vm.state.value.status is AgentStatus.Thinking)
    }

    @Test
    fun skipAllSendsNoAnswers() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        b.serverRequests.emit(clarify("srq-c"))
        advanceUntilIdle()

        vm.skipClarify("srq-c")
        advanceUntilIdle()

        // No `answers` key = cancel-all (gateway-contract ClarifyResult; the TUI's Esc sends `{}` too).
        assertEquals(listOf("srq-c" to JsonObject(emptyMap())), b.transport.responses)
        val card = vm.state.value.chat.items.single() as ChatItem.Clarify
        assertTrue(card.answered)
        assertTrue(card.answers.isEmpty())
    }

    @Test
    fun clarifyNotSentReopensCard() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        b.serverRequests.emit(clarify("srq-c"))
        b.serverRequests.emit(clarify("srq-foreign", session = "ffff0000"))
        advanceUntilIdle()
        assertEquals(listOf("srq-c"), vm.state.value.chat.items.map { it.id })

        b.transport.respondOk = false
        vm.answerClarify("srq-c", mapOf("q1" to "red", "q2" to null))
        advanceUntilIdle()
        assertFalse((vm.state.value.chat.items.single() as ChatItem.Clarify).answered)
        assertFalse("srq-c" in b.answeredRequestIds)
        assertEquals(AgentStatus.Question, vm.state.value.status)
        assertTrue(b.toasts.any { it.startsWith("Couldn’t send the answer") })
    }

    @Test
    fun resumeReadoptsOpenClarify() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on(
                "session.resume",
                obj(
                    resumeJson.replace(
                        "\"running\":false",
                        "\"running\":true,\"open_requests\":[{\"id\":\"srq-c\",\"method\":\"clarify\"," +
                            "\"params\":{\"session_id\":\"old\",\"questions\":[{\"qid\":\"q1\",\"question\":\"Colour?\"}]," +
                            "\"answers\":{\"q1\":null}}}]",
                    ),
                ),
            )
        }
        val vm = vm(b, stored)
        advanceUntilIdle()
        val card = vm.state.value.chat.items.last() as ChatItem.Clarify
        assertEquals("srq-c", card.id)
        assertFalse(card.answered)
        assertEquals(AgentStatus.Question, vm.state.value.status)
    }

    private class FakeFile(private val name: String, private val mime: String?, val bytes: ByteArray, private val size: Long? = bytes.size.toLong()) : PickedFile {
        override fun describe() = FileInfo(name, mime, size)
        override fun open() = java.io.ByteArrayInputStream(bytes)
    }

    private val notes = FakeFile("notes.txt", "text/plain", "line one\nline two\nline three\n".toByteArray())
    private val png = FakeFile("shot.png", "image/png", byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3))

    private fun FakeBackend.cannedAttach() {
        transport.on(
            "file.attach",
            obj("""{"attached":true,"name":"notes.txt","path":"/w/attachments/notes.txt","ref_path":"attachments/notes.txt","ref_text":"@file:attachments/notes.txt","uploaded":true}"""),
        )
        transport.on("image.attach_bytes", obj("""{"attached":true,"path":"/h/images/upload_1.png","count":1,"width":1,"height":1}"""))
    }

    @Test
    fun attachFileUploadsAndAppendsRef() = runTest(dispatcher) {
        val b = backend().apply { cannedAttach() }
        val vm = vm(b)
        advanceUntilIdle()

        vm.attach(listOf(notes))
        advanceUntilIdle()

        val params = b.transport.last("file.attach")
        assertEquals(setOf("session_id", "data_url", "name"), params.keys)
        assertEquals(live, params["session_id"]!!.jsonPrimitive.content)
        assertEquals("notes.txt", params["name"]!!.jsonPrimitive.content)
        val dataUrl = params["data_url"]!!.jsonPrimitive.content
        assertTrue(dataUrl, dataUrl.startsWith("data:text/plain;base64,"))
        assertEquals(
            "line one\nline two\nline three\n",
            String(java.util.Base64.getDecoder().decode(dataUrl.substringAfter(","))),
        )
        val chip = vm.state.value.attachments.single()
        assertEquals(AttachmentStatus.Ready, chip.status)
        assertEquals(AttachmentKind.File, chip.kind)
        assertEquals("@file:attachments/notes.txt", chip.refText)

        vm.setInput("hi")
        vm.send()
        advanceUntilIdle()
        // Desktop buildContextText: refs joined by "\n", then a blank line, then the typed text.
        assertEquals("@file:attachments/notes.txt\n\nhi", b.transport.last("prompt.submit")["text"]!!.jsonPrimitive.content)
        assertTrue(vm.state.value.attachments.isEmpty())
        val bubble = vm.state.value.chat.items.single() as ChatItem.UserMessage
        assertEquals("hi", bubble.text)
        assertEquals(listOf("notes.txt"), bubble.attachments)
    }

    @Test
    fun attachImageQueuesNoTextRef() = runTest(dispatcher) {
        val b = backend().apply { cannedAttach() }
        val vm = vm(b)
        advanceUntilIdle()

        vm.attach(listOf(png))
        advanceUntilIdle()
        val params = b.transport.last("image.attach_bytes")
        assertEquals(setOf("session_id", "content_base64", "filename"), params.keys)
        assertEquals(java.util.Base64.getEncoder().encodeToString(png.bytes), params["content_base64"]!!.jsonPrimitive.content)
        assertEquals("shot.png", params["filename"]!!.jsonPrimitive.content)
        val chip = vm.state.value.attachments.single()
        assertEquals(AttachmentKind.Image, chip.kind)
        assertEquals(AttachmentStatus.Ready, chip.status)
        assertEquals("/h/images/upload_1.png", chip.serverPath)
        assertNull(chip.refText)
        assertFalse("file.attach" in b.transport.methods())

        assertTrue(vm.state.value.canSend)
        vm.send() // no text: the image alone goes with a stock prompt, and no @file ref
        advanceUntilIdle()
        assertEquals("See the attached image.", b.transport.last("prompt.submit")["text"]!!.jsonPrimitive.content)
        assertTrue(vm.state.value.attachments.isEmpty())
    }

    @Test
    fun oversizedAttachmentRejected() = runTest(dispatcher) {
        assertFalse(Attachments.tooLarge(Attachments.MAX_BYTES.toLong()))
        assertTrue(Attachments.tooLarge(Attachments.MAX_BYTES + 1L))
        assertFalse("unknown size: checked while reading", Attachments.tooLarge(null))
        // A 12 MB file must still fit OkHttp's 16 MiB WebSocket send queue once base64-encoded in its frame.
        assertTrue((Attachments.MAX_BYTES + 2L) / 3 * 4 + 1024 < 16L * 1024 * 1024)

        val b = backend().apply { cannedAttach() }
        val vm = vm(b)
        advanceUntilIdle()
        val big = ByteArray(Attachments.MAX_BYTES + 1)
        vm.attach(listOf(FakeFile("big.bin", "application/octet-stream", big)))
        vm.attach(listOf(FakeFile("sizeless.bin", null, big, size = null))) // caught while reading
        advanceUntilIdle()
        assertEquals(listOf("File too large (max 12 MB)", "File too large (max 12 MB)"), b.toasts)
        assertTrue(vm.state.value.attachments.isEmpty())
        assertFalse("file.attach" in b.transport.methods())
    }

    @Test
    fun removeImageCallsDetach() = runTest(dispatcher) {
        val b = backend().apply { cannedAttach() }
        val vm = vm(b)
        advanceUntilIdle()
        vm.attach(listOf(png, notes))
        advanceUntilIdle()
        val (image, file) = vm.state.value.attachments

        vm.removeAttachment(image.localId)
        advanceUntilIdle()
        val params = b.transport.last("image.detach")
        assertEquals(setOf("session_id", "path"), params.keys)
        assertEquals(live, params["session_id"]!!.jsonPrimitive.content)
        assertEquals("/h/images/upload_1.png", params["path"]!!.jsonPrimitive.content)

        vm.removeAttachment(file.localId) // a file stays in the workspace: dropped locally only
        advanceUntilIdle()
        assertEquals(1, b.transport.methods().count { it == "image.detach" })
        assertTrue(vm.state.value.attachments.isEmpty())
    }

    @Test
    fun uploadsRunOneAtATime() = runTest(dispatcher) {
        // Two frames queued at once could exceed OkHttp's 16 MiB send queue and close the socket.
        val gate = CompletableDeferred<Unit>()
        val b = backend().apply {
            cannedAttach()
            transport.gateNext["image.attach_bytes"] = gate
        }
        val vm = vm(b)
        advanceUntilIdle()
        vm.attach(listOf(png, notes))
        advanceUntilIdle()
        assertTrue("image.attach_bytes" in b.transport.methods())
        assertFalse("second upload waits for the first", "file.attach" in b.transport.methods())
        assertEquals(listOf(AttachmentStatus.Uploading, AttachmentStatus.Uploading), vm.state.value.attachments.map { it.status })
        gate.complete(Unit)
        advanceUntilIdle()
        assertTrue("file.attach" in b.transport.methods())
        assertEquals(listOf(AttachmentStatus.Ready, AttachmentStatus.Ready), vm.state.value.attachments.map { it.status })
    }

    @Test
    fun newLiveSessionFailsQueuedImagesSoRetryRequeues() = runTest(dispatcher) {
        val b = backend().apply { cannedAttach() }
        val vm = vm(b)
        advanceUntilIdle()
        vm.attach(listOf(png, notes))
        advanceUntilIdle()
        assertEquals(live, vm.state.value.attachments.first().liveSessionId)

        // The server session expired: the resume comes back with a different live id.
        b.transport.on("session.resume", obj(resumeJson.replace(live, "beef0001")))
        b.transport.on("session.events.since", obj("""{"events":[],"latest_seq":0,"truncated":false,"open_requests":[]}"""))
        b.connection.value = ConnectionState.Reconnecting
        advanceUntilIdle()
        b.connection.value = ConnectionState.Connected
        advanceUntilIdle()
        assertEquals("beef0001", vm.state.value.chat.liveSessionId)
        val (image, file) = vm.state.value.attachments
        assertEquals("queued image was left in the old live session", AttachmentStatus.Failed, image.status)
        assertEquals("a file lives in the workspace, still valid", AttachmentStatus.Ready, file.status)

        vm.retryAttachment(image.localId)
        advanceUntilIdle()
        assertEquals("beef0001", b.transport.last("image.attach_bytes")["session_id"]!!.jsonPrimitive.content)
        assertEquals(AttachmentStatus.Ready, vm.state.value.attachments.first().status)
        assertEquals("beef0001", vm.state.value.attachments.first().liveSessionId)
    }

    @Test
    fun sendDisabledWithoutTextOrReadyAttachment() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val b = backend().apply {
            cannedAttach()
            transport.gateNext["file.attach"] = gate
        }
        val vm = vm(b)
        advanceUntilIdle()
        assertFalse(vm.state.value.canSend)
        vm.setInput("   ")
        assertFalse(vm.state.value.canSend)
        vm.send()
        advanceUntilIdle()
        assertFalse("prompt.submit" in b.transport.methods())

        vm.attach(listOf(notes))
        advanceUntilIdle()
        assertEquals(AttachmentStatus.Uploading, vm.state.value.attachments.single().status)
        assertFalse("an upload in flight holds Send", vm.state.value.canSend)
        gate.complete(Unit)
        advanceUntilIdle()
        assertTrue(vm.state.value.canSend)

        vm.setInput("hello")
        assertTrue(vm.state.value.canSend)
        b.hermes.value = HermesState(reachable = false)
        advanceUntilIdle()
        assertFalse(vm.state.value.canSend)
    }

    @Test
    fun failedUploadKeepsChipWithRetry() = runTest(dispatcher) {
        val b = backend().apply {
            cannedAttach()
            transport.failNext["file.attach"] = null
        }
        val vm = vm(b)
        advanceUntilIdle()
        vm.attach(listOf(notes))
        advanceUntilIdle()
        val chip = vm.state.value.attachments.single()
        assertEquals(AttachmentStatus.Failed, chip.status)
        assertTrue(b.toasts.any { it.startsWith("Couldn’t attach notes.txt") })
        assertFalse(vm.state.value.canSend)

        vm.retryAttachment(chip.localId)
        advanceUntilIdle()
        assertEquals(AttachmentStatus.Ready, vm.state.value.attachments.single().status)
        assertEquals(2, b.transport.methods().count { it == "file.attach" })
    }

    @Test
    fun attachWaitsForTheSessionToOpen() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val b = backend().apply {
            cannedAttach()
            transport.gateNext["session.create"] = gate
        }
        val vm = vm(b)
        advanceUntilIdle()
        assertNull(vm.state.value.chat.liveSessionId)

        vm.attach(listOf(notes))
        runCurrent() // not advanceUntilIdle: virtual time would run out the 30 s wait for the session
        assertEquals(AttachmentStatus.Uploading, vm.state.value.attachments.single().status)
        assertFalse("file.attach" in b.transport.methods())

        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("session.create", "file.attach"), b.transport.methods().filter { it == "session.create" || it == "file.attach" })
        assertEquals(live, b.transport.last("file.attach")["session_id"]!!.jsonPrimitive.content)
        assertEquals(AttachmentStatus.Ready, vm.state.value.attachments.single().status)
    }

    @Test
    fun failedSubmitKeepsAttachments() = runTest(dispatcher) {
        val b = backend().apply {
            cannedAttach()
            transport.failNext["prompt.submit"] = null
        }
        val vm = vm(b)
        advanceUntilIdle()
        vm.attach(listOf(notes))
        advanceUntilIdle()
        vm.setInput("hi")
        vm.send()
        advanceUntilIdle()
        val bubble = vm.state.value.chat.items.single() as ChatItem.UserMessage
        assertTrue(bubble.failed)
        assertTrue(vm.state.value.attachments.isEmpty())

        vm.retrySend(bubble.id)
        advanceUntilIdle()
        assertTrue("the retry carries the file ref", b.transport.last("prompt.submit")["text"]!!.jsonPrimitive.content.contains("@file:"))

        b.transport.failNext["prompt.submit"] = null
        vm.attach(listOf(notes))
        advanceUntilIdle()
        vm.setInput("again")
        vm.send()
        advanceUntilIdle()
        vm.dismissFailed(vm.state.value.chat.items.last().id)
        assertEquals("again", vm.state.value.input)
        assertEquals(listOf(AttachmentStatus.Ready), vm.state.value.attachments.map { it.status })
    }

    @Test
    fun reconnectReplaysOnlyNewSeq() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        b.events.emit(ev("message.start", 5))
        b.events.emit(ev("message.delta", 6, """{"text":"Working on it"}"""))
        advanceUntilIdle()
        val before = vm.state.value.chat.items.size

        // The server re-attached the same live session: its seq continues, so only 7 is new.
        b.transport.on("session.resume", obj(resumeJson.replace("\"running\":false", "\"running\":true")))
        b.transport.on(
            "session.events.since",
            obj(
                """{"events":[
                  {"type":"message.start","session_id":"$live","seq":5,"payload":{}},
                  {"type":"message.delta","session_id":"$live","seq":6,"payload":{"text":"Working on it"}},
                  {"type":"tool.start","session_id":"$live","seq":7,"payload":{"tool_id":"t1","name":"terminal","context":"uptime"}}
                ],"latest_seq":7,"truncated":false,"open_requests":[]}""",
            ),
        )
        b.connection.value = ConnectionState.Reconnecting
        advanceUntilIdle()
        assertEquals(AgentStatus.Offline, vm.state.value.status)
        b.connection.value = ConnectionState.Connected
        advanceUntilIdle()

        assertEquals(stored, b.transport.last("session.resume")["session_id"]!!.jsonPrimitive.content)
        assertEquals(6L, b.transport.last("session.events.since")["last_seen"]!!.jsonPrimitive.long)
        val items = vm.state.value.chat.items
        assertEquals(before + 1, items.size)
        assertEquals(ToolStatus.Running, (items.last() as ChatItem.ToolCall).status)
        assertEquals("Working on it", (items.first() as ChatItem.AssistantMessage).text)
        assertEquals(7L, vm.state.value.chat.lastSeq)
        assertFalse(vm.state.value.offline)
    }

    @Test
    fun reconnectBeforeAnyEventAsksForSeqZeroNotTheSentinel() = runTest(dispatcher) {
        // A negative `last_seen` reads as "evicted" on the server and would force a rebuild from history.
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        vm.setInput("hi")
        vm.send()
        advanceUntilIdle()
        b.transport.on("session.resume", obj(resumeJson.replace("\"running\":false", "\"running\":true")))
        b.transport.on("session.events.since", obj("""{"events":[],"latest_seq":0,"truncated":false,"open_requests":[]}"""))
        b.connection.value = ConnectionState.Reconnecting
        advanceUntilIdle()
        b.connection.value = ConnectionState.Connected
        advanceUntilIdle()
        assertEquals(0L, b.transport.last("session.events.since")["last_seen"]!!.jsonPrimitive.long)
        assertTrue("the optimistic bubble survives", vm.state.value.chat.items.any { it is ChatItem.UserMessage })
    }

    @Test
    fun reconnectWithNewLiveIdRebuildsFromHistoryAndReplaysAll() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        b.events.emit(ev("message.start", 40))
        b.events.emit(ev("message.delta", 41, """{"text":"partial"}"""))
        advanceUntilIdle()

        b.transport.on("session.resume", obj(resumeJson.replace(live, "beef0001").replace("\"running\":false", "\"running\":true")))
        b.transport.on(
            "session.events.since",
            obj(
                """{"events":[
                  {"type":"tool.start","session_id":"beef0001","seq":1,"payload":{"tool_id":"t1","name":"terminal"}}
                ],"latest_seq":1,"truncated":false,
                "open_requests":[{"id":"srq-9","method":"approval","params":{"session_id":"beef0001","request_id":"r9","command":"ls","tool_name":"terminal"}}]}""",
            ),
        )
        b.connection.value = ConnectionState.Reconnecting
        advanceUntilIdle()
        b.connection.value = ConnectionState.Connected
        advanceUntilIdle()

        val s = vm.state.value
        assertEquals("beef0001", s.chat.liveSessionId)
        assertEquals(0L, b.transport.last("session.events.since")["last_seen"]!!.jsonPrimitive.long)
        assertEquals(listOf("h-1", "h-2", "t1", "srq-9"), s.chat.items.map { it.id })
        assertEquals(AgentStatus.Approval, s.status)
        assertEquals(1L, s.chat.lastSeq)
        // Live events of the old live id are now foreign.
        b.events.emit(ev("message.delta", 42, """{"text":"stale"}"""))
        advanceUntilIdle()
        assertEquals(4, vm.state.value.chat.items.size)
    }

    @Test
    fun reconnectWhileRunningShowsThinkingNotIdle() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        b.transport.on("session.resume", obj(resumeJson.replace(live, "beef0001").replace("\"running\":false", "\"running\":true")))
        b.transport.on("session.events.since", obj("""{"events":[],"latest_seq":0,"truncated":false,"open_requests":[]}"""))
        b.connection.value = ConnectionState.Reconnecting
        advanceUntilIdle()
        b.connection.value = ConnectionState.Connected
        advanceUntilIdle()
        assertEquals(AgentStatus.Thinking("flair"), vm.state.value.status)
    }

    @Test
    fun resumeAdoptsPendingApproval() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on(
                "session.resume",
                obj(resumeJson.replace("\"running\":false", "\"running\":true,\"pending_approval\":{\"request_id\":\"r5\",\"command\":\"reboot\",\"tool_name\":\"terminal\"}")),
            )
        }
        val vm = vm(b, stored)
        advanceUntilIdle()
        val card = vm.state.value.chat.items.last() as ChatItem.Approval
        assertEquals("reboot", card.command)

        vm.approve(card.id)
        advanceUntilIdle()
        val params = b.transport.last("approval.respond")
        assertEquals(live, params["session_id"]!!.jsonPrimitive.content)
        assertEquals("r5", params["request_id"]!!.jsonPrimitive.content)
        assertEquals("once", params["choice"]!!.jsonPrimitive.content)
        assertTrue(b.transport.responses.isEmpty())
    }

    @Test
    fun offlineDisablesComposerAndShowsOfflineStatus() = runTest(dispatcher) {
        val b = backend().apply { transport.on("session.resume", obj(resumeJson)) }
        val vm = vm(b, stored)
        advanceUntilIdle()
        assertFalse(vm.state.value.offline)

        b.hermes.value = HermesState(reachable = false)
        advanceUntilIdle()
        val s = vm.state.value
        assertTrue(s.offline)
        assertEquals(AgentStatus.Offline, s.status)
        assertEquals(2, s.chat.items.size) // cached history stays visible

        // The composer still takes typing; with offline sending off, Send does nothing and the text stays.
        assertTrue(s.typeable)
        b.settings.value = b.settings.value?.copy(offlineSendMinutes = 0)
        runCurrent()
        vm.setInput("hello?")
        assertFalse(vm.state.value.canSend)
        vm.send()
        runCurrent()
        assertFalse("prompt.submit" in b.transport.methods())
        assertEquals("hello?", vm.state.value.input)
        assertTrue(vm.state.value.outbox.isEmpty())

        // A dropped socket alone also counts as offline.
        b.hermes.value = HermesState()
        b.connection.value = ConnectionState.Reconnecting
        advanceUntilIdle()
        assertTrue(vm.state.value.offline)
    }

    // ---- 0.14: the chat without Hermes ---------------------------------------------------------------

    /** The phone's clock follows the test's virtual time, so an offline message's wait can be walked through. */
    private fun kotlinx.coroutines.test.TestScope.virtualClock(base: Long = 1_800_000_000_000L) {
        WallClock.now = { base + testScheduler.currentTime }
    }

    @Test
    fun aMessageWrittenOfflineWaitsAndGoesOutWhenHermesIsBack() = runTest(dispatcher) {
        virtualClock()
        val b = backend().apply { transport.on("session.resume", obj(resumeJson)) }
        val vm = vm(b, stored)
        runCurrent()
        b.hermes.value = HermesState(reachable = false)
        runCurrent()
        assertTrue(vm.state.value.sendsOffline)

        vm.setInput("Move it to 04:30 then.")
        assertTrue(vm.state.value.canSend)
        vm.send()
        runCurrent()
        assertEquals("", vm.state.value.input)
        assertEquals(listOf("Move it to 04:30 then."), vm.state.value.outbox.map { it.text })
        assertEquals(1, b.store.outboxes[stored]?.size) // survives the app being closed
        assertFalse("prompt.submit" in b.transport.methods())
        assertEquals(2, vm.state.value.chat.items.size) // not a transcript row yet

        advanceTimeBy(60_000) // a minute later, well inside the ten the setting allows
        b.hermes.value = HermesState()
        runCurrent()
        assertTrue(vm.state.value.outbox.isEmpty())
        assertEquals("Move it to 04:30 then.", b.transport.last("prompt.submit")["text"]?.jsonPrimitive?.content)
        assertEquals(emptyList<app.tsukaima.domain.chat.OutboxMessage>(), b.store.outboxes[stored])
        assertTrue(b.toasts.isEmpty())
    }

    @Test
    fun anOfflineMessagePastItsWaitReturnsToTheComposer() = runTest(dispatcher) {
        virtualClock()
        val b = backend().apply { transport.on("session.resume", obj(resumeJson)) }
        val vm = vm(b, stored)
        runCurrent()
        b.hermes.value = HermesState(reachable = false)
        runCurrent()
        vm.setInput("Restart the gateway.")
        vm.send()
        runCurrent()
        vm.setInput("also this")

        advanceTimeBy(9 * 60_000L)
        runCurrent()
        assertEquals(1, vm.state.value.outbox.size)
        advanceTimeBy(61_000L)
        runCurrent()
        assertTrue(vm.state.value.outbox.isEmpty())
        assertEquals("also this\n\nRestart the gateway.", vm.state.value.input)
        assertEquals(listOf("Still offline: your message is back in the composer"), b.toasts)

        // Back online later: nothing goes out by itself.
        b.hermes.value = HermesState()
        runCurrent()
        assertFalse("prompt.submit" in b.transport.methods())
    }

    @Test
    fun cancelTakesAWaitingMessageBackToTheComposer() = runTest(dispatcher) {
        virtualClock()
        val b = backend().apply { transport.on("session.resume", obj(resumeJson)) }
        val vm = vm(b, stored)
        runCurrent()
        b.hermes.value = HermesState(reachable = false)
        runCurrent()
        vm.setInput("Delete the old logs.")
        vm.send()
        runCurrent()
        vm.cancelOffline(vm.state.value.outbox.single().id)
        runCurrent()
        assertTrue(vm.state.value.outbox.isEmpty())
        assertEquals("Delete the old logs.", vm.state.value.input)
        b.hermes.value = HermesState()
        advanceTimeBy(20 * 60_000L)
        runCurrent()
        assertFalse("prompt.submit" in b.transport.methods())
    }

    @Test
    fun aWaitingMessageKeptFromAnEarlierRunIsSentOrReturnedByItsAge() = runTest(dispatcher) {
        virtualClock()
        val now = WallClock.now()
        val b = backend().apply {
            transport.on("session.resume", obj(resumeJson))
            store.outboxes[stored] = listOf(
                app.tsukaima.domain.chat.OutboxMessage("o-old", "written an hour ago", now - 60 * 60_000L),
                app.tsukaima.domain.chat.OutboxMessage("o-new", "written a minute ago", now - 60_000L),
            )
        }
        val vm = vm(b, stored)
        runCurrent()
        assertEquals("written an hour ago", vm.state.value.input)
        assertTrue(vm.state.value.outbox.isEmpty())
        assertEquals("written a minute ago", b.transport.last("prompt.submit")["text"]?.jsonPrimitive?.content)
    }

    @Test
    fun theSavedCopyShowsUntilHermesAnswersAndTheIdleTranscriptIsSaved() = runTest(dispatcher) {
        virtualClock()
        val gate = CompletableDeferred<Unit>()
        val b = backend().apply {
            transport.on("session.resume", obj(resumeJson))
            transport.gateNext["session.resume"] = gate
            store.transcripts[stored] = app.tsukaima.domain.chat.SavedTranscript(
                at = 1_799_999_000_000L,
                items = listOf(app.tsukaima.domain.chat.SavedItem("user", "h-1", "from the phone's copy", rowId = 1)),
            )
        }
        val vm = vm(b, stored)
        runCurrent()
        assertEquals(1_799_999_000_000L, vm.state.value.savedAt)
        assertEquals("from the phone's copy", (vm.state.value.chat.items.single() as ChatItem.UserMessage).text)

        gate.complete(Unit)
        runCurrent()
        assertNull(vm.state.value.savedAt)
        assertEquals(2, vm.state.value.chat.items.size)
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(2, b.store.transcripts[stored]?.items?.size)
    }

    @Test
    fun theComposerTextIsKeptAsTheChatsDraft() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("session.resume", obj(resumeJson))
            store.savedDrafts[stored] = "half a thought"
        }
        val vm = vm(b, stored)
        runCurrent()
        assertEquals("half a thought", vm.state.value.input)
        vm.setInput("half a thought, finished")
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals("half a thought, finished", b.store.savedDrafts[stored])
        vm.send()
        advanceTimeBy(1_000)
        runCurrent()
        assertNull(b.store.savedDrafts[stored])
    }

    @Test
    fun aBranchsMessageWaitingInTheComposerIsKeptEvenIfLeftUnchanged() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("session.resume", obj(resumeJson))
            putDraft(stored, "the message to change") // what [ChatViewModel.branch] leaves for the new chat
        }
        val vm = vm(b, stored)
        advanceUntilIdle()
        assertEquals("the message to change", vm.state.value.input)
        // Leaving the branch before typing must not lose it: the next open reads it from the phone.
        assertEquals("the message to change", b.store.savedDrafts[stored])
    }

    @Test
    fun aMessageSentOfflineInANewChatShowsAsWaitingInsteadOfThePicker() = runTest(dispatcher) {
        virtualClock()
        val b = backend().apply {
            connection.value = ConnectionState.Reconnecting
            hermes.value = HermesState(reachable = false)
            transport.failing += "session.create"
        }
        val vm = vm(b)
        runCurrent()
        assertTrue(vm.state.value.empty)
        assertTrue(vm.state.value.sendsOffline)

        vm.setInput("Book the table for eight.")
        vm.send()
        runCurrent()
        val s = vm.state.value
        assertEquals(1, s.outbox.size)
        assertTrue(s.chat.items.isEmpty())
        assertFalse(s.empty) // the transcript shows the waiting message and its Cancel
    }

    @Test
    fun aNewChatsDraftMovesToItsStoredIdOnceCreated() = runTest(dispatcher) {
        val newChat = app.tsukaima.data.ChatStore.NEW_CHAT
        val b = backend()
        val vm = vm(b)
        runCurrent()
        assertEquals(stored, vm.state.value.chat.storedSessionId)

        vm.setInput("a thought for this chat only")
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals("a thought for this chat only", b.store.savedDrafts[stored])
        assertFalse(newChat in b.store.savedDrafts)
        assertFalse(newChat in b.store.outboxes)
    }

    @Test
    fun aNewChatsOfflineMessageWaitsUnderItsStoredIdNotTheNextNewChats() = runTest(dispatcher) {
        virtualClock()
        val newChat = app.tsukaima.data.ChatStore.NEW_CHAT
        val b = backend().apply { store.savedDrafts[newChat] = "left in the new chat" }
        val vm = vm(b)
        runCurrent()
        assertEquals("left in the new chat", vm.state.value.input) // loaded from "new", then moved
        assertEquals("left in the new chat", b.store.savedDrafts[stored])
        assertFalse(newChat in b.store.savedDrafts)

        b.hermes.value = HermesState(reachable = false)
        runCurrent()
        vm.send()
        runCurrent()
        assertEquals(1, b.store.outboxes[stored]?.size)
        assertFalse(newChat in b.store.outboxes)
    }

    @Test
    fun outboxWritesLandInTheOrderTaken() = runTest(dispatcher) {
        virtualClock()
        val b = backend().apply { transport.on("session.resume", obj(resumeJson)) }
        val vm = vm(b, stored)
        runCurrent()
        b.hermes.value = HermesState(reachable = false)
        runCurrent()

        // The first write is slow; the second, taken later with both messages, must not be overwritten by it.
        val gate = CompletableDeferred<Unit>()
        b.store.nextOutboxGate = gate
        vm.setInput("first")
        vm.send()
        runCurrent()
        vm.setInput("second")
        vm.send()
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf("first", "second"), b.store.outboxes[stored]?.map { it.text })
    }

    @Test
    fun openingWhileHermesIsUnreachableWaitsForTheConnectionWithoutAnError() = runTest(dispatcher) {
        val b = backend().apply {
            connection.value = ConnectionState.Reconnecting
            transport.crashing += "session.create" // stands in for the request's timeout while unreachable
        }
        val vm = vm(b)
        advanceUntilIdle()
        assertNull(vm.state.value.openError)
        assertTrue(b.toasts.isEmpty())
        assertTrue(vm.state.value.empty) // still the new chat's picker, not the open-failed screen

        b.transport.crashing -= "session.create"
        b.connection.value = ConnectionState.Connected
        advanceUntilIdle()
        assertNull(vm.state.value.openError)
        assertEquals(stored, vm.state.value.chat.storedSessionId)
    }

    @Test
    fun gatewayStatusWinsOverChatStatus() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        b.hermes.value = HermesState(status = app.tsukaima.data.api.StatusDto(gatewayState = "stopped"))
        advanceUntilIdle()
        assertEquals(AgentStatus.Stopped, vm.state.value.status)
        assertFalse(vm.state.value.offline)
    }

    /** The sheet's whole-screen source: hands the picture over once, as `AssistScreen.whole` does. */
    private fun oneShot(file: PickedFile, reported: (Boolean) -> Unit = {}): () -> ScreenPicture? {
        var left: ScreenPicture? = ScreenPicture(file, reported)
        return { left.also { left = null } }
    }

    @Test
    fun aCircledPartGoesAsOneVoiceTurnWithThePicture() = runTest(dispatcher) {
        val b = backend().apply { cannedAttach() }
        val vm = vm(b)
        advanceUntilIdle()

        vm.sendScreenPart(ScreenPicture(png), interruptRunning = false)
        // The bubble is in at once, so the voice sees a running turn while the picture uploads.
        val bubble = vm.state.value.chat.items.filterIsInstance<ChatItem.UserMessage>().single()
        assertEquals("Look at this part of my screen.", bubble.text)
        assertEquals(listOf("screen.jpg"), bubble.attachments)
        advanceUntilIdle()

        val calls = b.transport.methods()
        assertEquals(1, calls.count { it == "image.attach_bytes" })
        assertTrue("the picture is queued before its turn", calls.indexOf("image.attach_bytes") < calls.indexOf("prompt.submit"))
        // Hermes runs a `voice_turn` on its voice chat model (auxiliary.voice_chat), which may not read images.
        assertNull("a turn with a picture runs on the chat's own model", b.transport.last("prompt.submit")["voice_turn"])
    }

    @Test
    fun aSpokenTurnWithTheWholeScreenRunsOnTheChatsOwnModelAndTheNextOneIsAVoiceTurnAgain() = runTest(dispatcher) {
        val b = backend().apply { cannedAttach() }
        val vm = vm(b)
        advanceUntilIdle()

        vm.offerScreen(oneShot(png))
        assertTrue(vm.sendText("what is this", voice = true))
        advanceUntilIdle()
        assertNull(b.transport.last("prompt.submit")["voice_turn"])
        assertTrue(vm.sendText("and that", voice = true))
        advanceUntilIdle()
        assertEquals("true", b.transport.last("prompt.submit")["voice_turn"]?.jsonPrimitive?.content)
    }

    @Test
    fun theWholeScreenGoesOnlyWhenASpokenTurnIsSentAndOnlyOnce() = runTest(dispatcher) {
        val b = backend().apply { cannedAttach() }
        val vm = vm(b)
        advanceUntilIdle()

        vm.offerScreen(oneShot(png))
        advanceUntilIdle()
        assertFalse("nothing leaves the phone before the user has said something", "image.attach_bytes" in b.transport.methods())
        assertTrue(vm.sendText("what is this", voice = true))
        advanceUntilIdle()
        assertTrue(vm.sendText("and that", voice = true))
        advanceUntilIdle()

        val bubbles = vm.state.value.chat.items.filterIsInstance<ChatItem.UserMessage>()
        assertEquals(listOf("screen.jpg"), bubbles[0].attachments)
        assertTrue(bubbles[1].attachments.isEmpty())
        assertEquals(1, b.transport.methods().count { it == "image.attach_bytes" })
    }

    @Test
    fun aTypedMessageNeverTakesTheOfferedScreen() = runTest(dispatcher) {
        val b = backend().apply { cannedAttach() }
        val vm = vm(b)
        advanceUntilIdle()
        vm.offerScreen(oneShot(png))
        assertTrue(vm.sendText("typed, not spoken"))
        advanceUntilIdle()
        assertTrue(vm.state.value.chat.items.filterIsInstance<ChatItem.UserMessage>().single().attachments.isEmpty())
        assertFalse("image.attach_bytes" in b.transport.methods())
    }

    @Test
    fun closingVoiceForgetsAPictureNotYetSent() = runTest(dispatcher) {
        val b = backend().apply { cannedAttach() }
        val vm = vm(b)
        advanceUntilIdle()
        vm.offerScreen(oneShot(png))

        vm.closeVoice()
        assertTrue(vm.sendText("later", voice = true))
        advanceUntilIdle()
        assertFalse("image.attach_bytes" in b.transport.methods())
    }

    @Test
    fun aPictureThatWasCommittedIsNeverLeftQueuedWithoutItsTurn() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val b = backend().apply {
            cannedAttach()
            transport.gateNext["image.attach_bytes"] = gate
        }
        val vm = vm(b)
        advanceUntilIdle()
        vm.sendScreenPart(ScreenPicture(png), interruptRunning = false)
        advanceUntilIdle()
        vm.closeVoice() // the sheet closes while the picture uploads
        gate.complete(Unit)
        advanceUntilIdle()
        // The user circled it: the turn they asked for is sent with it, instead of the picture riding a later turn.
        assertTrue("prompt.submit" in b.transport.methods())
    }

    @Test
    fun aPictureThatCannotBeUploadedLeavesANoteAndTheTurnStillGoes() = runTest(dispatcher) {
        val b = backend()
        b.transport.crashing += "image.attach_bytes"
        val vm = vm(b)
        advanceUntilIdle()
        vm.sendScreenPart(ScreenPicture(png), interruptRunning = false)
        advanceUntilIdle()
        assertEquals("Couldn’t send the picture of the screen", vm.state.value.assistNote)
        assertTrue("prompt.submit" in b.transport.methods())
    }

    @Test
    fun aPartCircledBeforeTheSessionIsOpenIsSentOnceItOpens() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val b = backend().apply {
            cannedAttach()
            transport.gateNext["session.create"] = gate
        }
        val vm = vm(b)
        advanceUntilIdle()
        assertNull(vm.state.value.chat.liveSessionId)

        vm.sendScreenPart(ScreenPicture(png), interruptRunning = false)
        runCurrent() // not advanceUntilIdle: virtual time would run out the 30 s wait for the session
        assertEquals("Still connecting to Hermes", vm.state.value.assistNote)
        assertFalse("prompt.submit" in b.transport.methods())

        gate.complete(Unit)
        advanceUntilIdle()
        assertNull(vm.state.value.assistNote)
        assertEquals(1, b.transport.methods().count { it == "prompt.submit" })
        assertEquals(live, b.transport.last("prompt.submit")["session_id"]!!.jsonPrimitive.content)
        assertEquals(listOf("screen.jpg"), vm.state.value.chat.items.filterIsInstance<ChatItem.UserMessage>().single().attachments)
    }

    @Test
    fun theConnectingNoteGoesOnceTheSessionOpensEvenAfterThePartStoppedWaiting() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val b = backend().apply {
            cannedAttach()
            transport.gateNext["session.create"] = gate
        }
        val vm = vm(b)
        runCurrent()
        vm.sendScreenPart(ScreenPicture(png), interruptRunning = false)
        advanceTimeBy(31_000) // the part's wait for the session runs out
        runCurrent()
        assertEquals("Still connecting to Hermes", vm.state.value.assistNote)

        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(live, vm.state.value.chat.liveSessionId)
        assertNull(vm.state.value.assistNote)
    }

    @Test
    fun thePictureNoteGoesOnceALaterPictureIsUploaded() = runTest(dispatcher) {
        val b = backend().apply { cannedAttach() }
        b.transport.crashing += "image.attach_bytes"
        val vm = vm(b)
        advanceUntilIdle()
        vm.sendScreenPart(ScreenPicture(png), interruptRunning = false)
        advanceUntilIdle()
        assertEquals("Couldn’t send the picture of the screen", vm.state.value.assistNote)

        b.transport.crashing -= "image.attach_bytes"
        vm.sendScreenPart(ScreenPicture(png), interruptRunning = false)
        advanceUntilIdle()
        assertNull(vm.state.value.assistNote)
    }

    @Test
    fun aSecondCorrectionWhileTheTurnStopsReplacesTheFirstSoOnlyTheNewestFrameIsAsked() = runTest(dispatcher) {
        val b = backend().apply {
            cannedAttach()
            transport.on("session.interrupt", obj("""{"status":"interrupted"}"""))
        }
        val vm = vm(b)
        advanceUntilIdle()
        vm.sendScreenPart(ScreenPicture(png), interruptRunning = false)
        b.events.emit(ev("message.start", 1))
        advanceUntilIdle()

        val second = FakeFile("two.png", "image/png", byteArrayOf(2, 2))
        val third = FakeFile("three.png", "image/png", byteArrayOf(3, 3, 3))
        vm.sendScreenPart(ScreenPicture(second), interruptRunning = true)
        runCurrent() // not advanceUntilIdle: virtual time would run out the wait for the stopped turn
        vm.sendScreenPart(ScreenPicture(third), interruptRunning = true)
        runCurrent()
        b.events.emit(ev("message.complete", 2, """{"text":"","status":"interrupted"}"""))
        advanceUntilIdle()

        val calls = b.transport.methods()
        assertEquals("one Stop for both corrections", 1, calls.count { it == "session.interrupt" })
        assertEquals("the first frame's turn and the newest one's", 2, calls.count { it == "prompt.submit" })
        assertEquals(2, calls.count { it == "image.attach_bytes" })
        assertEquals(
            java.util.Base64.getEncoder().encodeToString(third.bytes),
            b.transport.last("image.attach_bytes")["content_base64"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun aPictureThatCannotBeUploadedReportsItsDeliveryFailed() = runTest(dispatcher) {
        val b = backend()
        b.transport.crashing += "image.attach_bytes"
        val vm = vm(b)
        advanceUntilIdle()
        val reported = mutableListOf<Boolean>()
        vm.sendScreenPart(ScreenPicture(png) { reported += it }, interruptRunning = false)
        advanceUntilIdle()
        assertEquals(listOf(false), reported)
    }

    @Test
    fun aPictureHermesAcceptedReportsItDelivered() = runTest(dispatcher) {
        val b = backend().apply { cannedAttach() }
        val vm = vm(b)
        advanceUntilIdle()
        val reported = mutableListOf<Boolean>()
        vm.sendScreenPart(ScreenPicture(png) { reported += it }, interruptRunning = false)
        advanceUntilIdle()
        assertEquals(listOf(true), reported)
    }

    @Test
    fun theWholeScreenTakenWithASpokenTurnReportsItsUpload() = runTest(dispatcher) {
        val b = backend()
        b.transport.crashing += "image.attach_bytes"
        val vm = vm(b)
        advanceUntilIdle()
        val reported = mutableListOf<Boolean>()
        vm.offerScreen(oneShot(png) { reported += it })
        assertTrue(vm.sendText("what is this", voice = true))
        advanceUntilIdle()
        assertEquals(listOf(false), reported)
    }

    @Test
    fun aPartThatGaveUpWaitingForTheSessionReportsItsDeliveryFailed() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val b = backend().apply {
            cannedAttach()
            transport.gateNext["session.create"] = gate
        }
        val vm = vm(b)
        runCurrent()
        val reported = mutableListOf<Boolean>()
        vm.sendScreenPart(ScreenPicture(png) { reported += it }, interruptRunning = false)
        runCurrent()
        assertTrue("nothing yet while it waits", reported.isEmpty())
        advanceTimeBy(31_000) // the part's wait for the session runs out
        runCurrent()
        assertEquals(listOf(false), reported)
    }

    @Test
    fun aWaitingPartReplacedByANewerFrameReportsNothing() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val b = backend().apply {
            cannedAttach()
            transport.gateNext["session.create"] = gate
        }
        val vm = vm(b)
        runCurrent()
        val first = mutableListOf<Boolean>()
        val second = mutableListOf<Boolean>()
        vm.sendScreenPart(ScreenPicture(png) { first += it }, interruptRunning = false)
        runCurrent()
        vm.sendScreenPart(ScreenPicture(png) { second += it }, interruptRunning = true)
        runCurrent()

        gate.complete(Unit)
        advanceUntilIdle()
        assertTrue("the replaced part never went", first.isEmpty())
        assertEquals(listOf(true), second)
    }

    @Test
    fun theFirstTurnWaitsForTheAssistantModel() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val b = backend().apply {
            transport.on("config.set", obj("""{"key":"model","value":"fast:syn:small:vision","scope":"session"}"""))
            transport.gateNext["config.set"] = gate
        }
        val vm = vm(b)
        advanceUntilIdle()
        vm.applyAssistModel(typedModel)
        assertTrue(vm.sendText("quick question", voice = true))
        advanceUntilIdle()
        assertFalse("the turn must not run on the old model", "prompt.submit" in b.transport.methods())
        gate.complete(Unit)
        advanceUntilIdle()
        val calls = b.transport.methods()
        assertTrue(calls.indexOf("config.set") < calls.indexOf("prompt.submit"))
        // A `voice_turn` would run on Hermes' voice chat model instead of the one just set.
        assertNull("the assistant's turns run on the assistant model", b.transport.last("prompt.submit")["voice_turn"])
    }

    private val typedModel = app.tsukaima.domain.assist.AssistModel("fast:syn:small:vision", null)

    @Test
    fun theAssistantModelIsSetOnTheSessionOnceAndNeverSaved() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("config.set", obj("""{"key":"model","value":"fast:syn:small:vision","scope":"session"}"""))
        }
        val vm = vm(b)
        advanceUntilIdle()
        val before = b.settings.value?.model

        vm.applyAssistModel(typedModel)
        advanceUntilIdle()
        vm.applyAssistModel(typedModel)
        advanceUntilIdle()

        assertEquals(1, b.transport.methods().count { it == "config.set" })
        assertEquals("fast:syn:small:vision --session", b.transport.last("config.set")["value"]!!.jsonPrimitive.content)
        assertEquals("fast:syn:small:vision", vm.state.value.model)
        assertEquals(before, b.settings.value?.model)
        assertNull(vm.state.value.assistNote)
    }

    @Test
    fun aListedAssistantModelGoesWithItsProvider() = runTest(dispatcher) {
        val b = backend().apply { transport.on("config.set", obj("""{"key":"model","value":"haiku","scope":"session"}""")) }
        val vm = vm(b)
        advanceUntilIdle()
        vm.applyAssistModel(app.tsukaima.domain.assist.AssistModel("haiku", "anthropic"))
        advanceUntilIdle()
        assertEquals("haiku --provider anthropic --session", b.transport.last("config.set")["value"]!!.jsonPrimitive.content)
    }

    @Test
    fun anExpensiveAssistantModelIsConfirmedWithoutADialog() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on(
                "config.set",
                obj("""{"key":"model","value":"","confirm_required":true,"confirm_message":"Expensive."}"""),
                obj("""{"key":"model","value":"fast:syn:small:vision","scope":"session"}"""),
            )
        }
        val vm = vm(b)
        advanceUntilIdle()
        vm.applyAssistModel(typedModel)
        advanceUntilIdle()
        assertEquals(2, b.transport.methods().count { it == "config.set" })
        assertEquals(true, b.transport.last("config.set")["confirm_expensive_model"]!!.jsonPrimitive.boolean)
        assertNull(vm.state.value.dialog)
        assertEquals("fast:syn:small:vision", vm.state.value.model)
    }

    @Test
    fun aRefusedAssistantModelLeavesANoteAndTheChatStillSends() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        val before = vm.state.value.model
        b.transport.rpcErrors["config.set"] = app.tsukaima.data.gateway.RpcException(-32000, "unknown model")

        vm.applyAssistModel(typedModel)
        advanceUntilIdle()

        assertEquals("Couldn’t use fast:syn:small:vision: unknown model", vm.state.value.assistNote)
        assertEquals(before, vm.state.value.model)
        assertTrue(b.toasts.isEmpty())
        assertTrue(vm.sendText("hello", voice = true))
        advanceUntilIdle()
        assertTrue("prompt.submit" in b.transport.methods())
    }

    @Test
    fun pickingModelSwitchesTheLiveSession() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("config.set", obj("""{"key":"model","value":"deepseek-v4","warning":"","confirm_required":false,"confirm_message":"","scope":"session"}"""))
        }
        val vm = vm(b)
        advanceUntilIdle()

        vm.setModel("melious", "deepseek-v4")
        advanceUntilIdle()

        val params = b.transport.last("config.set")
        assertEquals(live, params["session_id"]!!.jsonPrimitive.content)
        assertEquals("model", params["key"]!!.jsonPrimitive.content)
        assertEquals("deepseek-v4 --provider melious --session", params["value"]!!.jsonPrimitive.content)
        assertNull(params["confirm_expensive_model"])
        assertFalse("no re-create any more", "session.close" in b.transport.methods())
        assertEquals(1, b.transport.methods().count { it == "session.create" })
        assertEquals("deepseek-v4", vm.state.value.model)
        assertEquals("melious", vm.state.value.provider)
        assertEquals("deepseek-v4", b.settings.value?.model)
        assertEquals("melious", b.settings.value?.modelProvider)
        assertTrue(b.toasts.isEmpty())
    }

    @Test
    fun modelSwitchWarningAndDeferralAreToasted() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on(
                "config.set",
                obj("""{"key":"model","value":"big","warning":"Context will be compressed first.\nDetails…","confirm_required":false}"""),
                obj("""{"key":"model","value":"big","deferred":true}"""),
            )
        }
        val vm = vm(b)
        advanceUntilIdle()
        vm.setModel("p", "big")
        advanceUntilIdle()
        vm.setModel("p", "big")
        advanceUntilIdle()
        assertEquals(listOf("Context will be compressed first.", "Model switches when this turn ends"), b.toasts)
    }

    @Test
    fun modelThatNeedsConfirmationAsksFirst() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on(
                "config.set",
                obj("""{"key":"model","value":"opus","confirm_required":true,"confirm_message":"opus costs $75/M output tokens."}"""),
                obj("""{"key":"model","value":"opus","confirm_required":false}"""),
            )
        }
        val vm = vm(b)
        advanceUntilIdle()
        vm.setModel("anthropic", "opus")
        advanceUntilIdle()

        assertEquals(ChatDialog.ModelConfirm, vm.state.value.dialog)
        assertEquals(PendingModel("anthropic", "opus", "opus costs $75/M output tokens."), vm.state.value.pendingModel)
        assertEquals("nothing saved before the confirmation", "m-1", b.settings.value?.model)

        vm.confirmModel()
        advanceUntilIdle()
        assertEquals("true", b.transport.last("config.set")["confirm_expensive_model"]!!.jsonPrimitive.content)
        assertNull(vm.state.value.dialog)
        assertEquals("opus", b.settings.value?.model)
        assertEquals("opus", vm.state.value.model)
    }

    @Test
    fun dismissedModelConfirmationSwitchesNothing() = runTest(dispatcher) {
        val b = backend().apply { transport.on("config.set", obj("""{"value":"opus","confirm_required":true,"confirm_message":"why"}""")) }
        val vm = vm(b)
        advanceUntilIdle()
        vm.setModel("anthropic", "opus")
        advanceUntilIdle()
        vm.showDialog(null)
        vm.confirmModel()
        advanceUntilIdle()
        assertEquals(1, b.transport.methods().count { it == "config.set" })
        assertNull(vm.state.value.pendingModel)
    }

    @Test
    fun pickingModelWithoutALiveSessionAppliesToNextChat() = runTest(dispatcher) {
        val b = backend().apply { transport.failing += "session.create" }
        val vm = vm(b)
        advanceUntilIdle()

        vm.setModel("melious", "deepseek-v4")
        advanceUntilIdle()
        assertFalse("config.set" in b.transport.methods())
        assertEquals("deepseek-v4", b.settings.value?.model)
        assertEquals("melious", b.settings.value?.modelProvider)
        assertEquals(listOf("Model applies to the next chat"), b.toasts)
    }

    @Test
    fun failedModelSwitchKeepsTheOldModel() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        b.transport.failNext["config.set"] = null
        vm.setModel("nope", "no-such-model")
        advanceUntilIdle()
        assertEquals("m-1", vm.state.value.model)
        assertEquals("m-1", b.settings.value?.model)
        assertTrue(b.toasts.single().startsWith("Couldn’t switch the model"))
    }

    @Test
    fun reasoningSetsTheSessionScopedEffort() = runTest(dispatcher) {
        val b = backend().apply { transport.on("config.set", obj("""{"key":"reasoning","value":"low"}""")) }
        val vm = vm(b)
        advanceUntilIdle()

        vm.setReasoning("low")
        advanceUntilIdle()
        val params = b.transport.last("config.set")
        assertEquals("reasoning", params["key"]!!.jsonPrimitive.content)
        assertEquals("low", params["value"]!!.jsonPrimitive.content)
        assertEquals(live, params["session_id"]!!.jsonPrimitive.content)
        assertNull("session scope: never the profile default", params["scope"])
        assertEquals("low", vm.state.value.chat.reasoningEffort)
        assertNull(vm.state.value.menu)

        // The server's session.info is the source of truth from then on.
        b.events.emit(ev("session.info", 7, """{"model":"m-1","reasoning_effort":"high"}"""))
        advanceUntilIdle()
        assertEquals("high", vm.state.value.chat.reasoningEffort)
        assertEquals("Reasoning · High", reasoningMenuLabel(vm.state.value.chat.reasoningEffort))
        assertEquals("Reasoning", reasoningMenuLabel(""))
    }

    @Test
    fun compactShowsProgressThenTheHeadline() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val b = backend().apply {
            transport.on(
                "session.compress",
                obj(
                    """{"status":"compressed","removed":6,"before_messages":8,"after_messages":2,
                       "summary":{"noop":false,"headline":"Compressed 8 → 2 messages"},
                       "info":{"stored_session_id":"20261020_030000_bbbbbb","usage":{"total":900,"context_percent":1}}}""",
                ),
            )
            transport.gateNext["session.compress"] = gate
        }
        val vm = vm(b)
        advanceUntilIdle()

        vm.compact()
        advanceUntilIdle()
        assertEquals(AgentStatus.Compacting, vm.state.value.status)
        assertFalse("compaction is not a turn: no Stop", vm.state.value.status.running)
        vm.compact() // ignored while one runs
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(1, b.transport.methods().count { it == "session.compress" })
        assertEquals(live, b.transport.last("session.compress")["session_id"]!!.jsonPrimitive.content)
        assertEquals(AgentStatus.Idle, vm.state.value.status)
        assertEquals(listOf("Compressed 8 → 2 messages"), b.toasts)
        assertEquals("compaction rotated the stored id", "20261020_030000_bbbbbb", vm.state.value.chat.storedSessionId)
        assertEquals(900L, vm.state.value.chat.usage?.totalTokens)
    }

    @Test
    fun compactOutcomesReadTheServerMessage() {
        assertEquals("Compaction is already running elsewhere", ChatSync.compacted(obj("""{"compressed":false,"lock_held":true}""")).message)
        assertEquals("busy", ChatSync.compacted(obj("""{"compressed":false,"message":"busy"}""")).message)
        assertEquals("later", ChatSync.compacted(obj("""{"status":"pending","message":"later"}""")).message)
        assertEquals("Context compacted", ChatSync.compacted(obj("""{"status":"compressed"}""")).message)
        // Live-probed: a refused compression is still `compressed` with noop + a headline saying why.
        val noop = ChatSync.compacted(
            obj("""{"status":"compressed","removed":0,"summary":{"noop":true,"headline":"Compression refused (summary would grow the conversation): 8 messages preserved"},"info":{"stored_session_id":""}}"""),
        )
        assertEquals("Compression refused (summary would grow the conversation): 8 messages preserved", noop.message)
        assertNull(noop.storedId)
    }

    @Test
    fun failedCompactionToastsAndClearsTheStatus() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        b.transport.failNext["session.compress"] = null
        vm.compact()
        advanceUntilIdle()
        assertFalse(vm.state.value.compacting)
        assertEquals(AgentStatus.Idle, vm.state.value.status)
        assertTrue(b.toasts.single().startsWith("Couldn’t compact the context"))
    }

    @Test
    fun archivedSessionIsReadOnlyUntilUnarchived() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("session.resume", obj(resumeJson))
            archived = true
        }
        val vm = vm(b, stored)
        advanceUntilIdle()

        assertTrue(vm.state.value.archived)
        assertFalse(vm.state.value.writable)
        vm.setInput("hello")
        assertFalse(vm.state.value.canSend)
        vm.send()
        advanceUntilIdle()
        assertFalse("prompt.submit" in b.transport.methods())

        vm.unarchive()
        advanceUntilIdle()
        assertEquals(listOf("unarchive $stored"), b.rest)
        assertFalse(vm.state.value.archived)
        assertTrue(vm.state.value.canSend)
        assertEquals(listOf("Unarchived"), b.toasts)
    }

    @Test
    fun aNewChatIsNeverArchived() = runTest(dispatcher) {
        val b = backend().apply { archived = true }
        val vm = vm(b)
        advanceUntilIdle()
        assertFalse(vm.state.value.archived)
    }

    @Test
    fun renameCallsRpcAndRest() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        vm.showDialog(ChatDialog.Rename)
        vm.rename("Kernel check")
        advanceUntilIdle()
        assertEquals("Kernel check", b.transport.last("session.title")["title"]!!.jsonPrimitive.content)
        assertEquals(listOf("rename $stored Kernel check"), b.rest)
        assertEquals("Kernel check", vm.state.value.chat.title)
        assertNull(vm.state.value.dialog)
    }

    @Test
    fun aRenameThatFailsAfterALaterRenameTookKeepsTheLaterTitle() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val b = backend().apply {
            transport.failNext["session.title"] = gate
            refusedRenames += "First"
        }
        val vm = vm(b)
        advanceUntilIdle()

        vm.rename("First") // its gateway leg is held, then fails
        runCurrent()
        assertEquals("First", vm.state.value.chat.title)
        vm.rename("Second")
        advanceUntilIdle()
        assertEquals("Second", vm.state.value.chat.title)

        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("rename $stored Second", "rename $stored First"), b.rest)
        assertEquals("sm-b43: the later title stands, not the one from before First", "Second", vm.state.value.chat.title)
        assertTrue("no failure toast over a title that took", b.toasts.isEmpty())
    }

    @Test
    fun answerLostWithSocketIsOfferedAgainOnReconnect() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        b.serverRequests.emit(approval("srq-1"))
        advanceUntilIdle()
        vm.approve("srq-1") // the socket was already gone: GatewayClient drops the answer
        advanceUntilIdle()

        b.transport.on("session.resume", obj(resumeJson.replace("\"running\":false", "\"running\":true")))
        b.transport.on(
            "session.events.since",
            obj(
                """{"events":[],"latest_seq":0,"truncated":false,
                "open_requests":[{"id":"srq-1","method":"approval","params":{"session_id":"$live","request_id":"req-srq-1","command":"rm -rf /tmp/x","tool_name":"terminal"}}]}""",
            ),
        )
        b.connection.value = ConnectionState.Reconnecting
        advanceUntilIdle()
        b.connection.value = ConnectionState.Connected
        advanceUntilIdle()

        val card = vm.state.value.chat.items.single { it is ChatItem.Approval } as ChatItem.Approval
        assertFalse(card.answered)
        assertNull(vm.state.value.decisions["srq-1"])
        assertEquals(AgentStatus.Approval, vm.state.value.status)
        vm.approve("srq-1")
        advanceUntilIdle()
        assertEquals(2, b.transport.responses.count { it.first == "srq-1" })
    }

    @Test
    fun failedResumeWhileDisconnectedStaysOffline() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        b.transport.failing += "session.resume"
        b.transport.gate = CompletableDeferred()
        b.connection.value = ConnectionState.Reconnecting
        advanceUntilIdle()
        b.connection.value = ConnectionState.Connected
        advanceUntilIdle()
        assertEquals(1, b.transport.methods().count { it == "session.resume" }) // resume in flight
        b.connection.value = ConnectionState.Reconnecting // drops again while resuming
        advanceUntilIdle()
        b.transport.gate!!.complete(Unit)
        advanceUntilIdle()
        assertTrue(vm.state.value.offline)
        assertTrue(b.toasts.isEmpty())
    }

    private fun replayJson(vararg events: String) =
        obj("""{"events":[${events.joinToString(",")}],"latest_seq":0,"truncated":false,"open_requests":[]}""")

    private fun toolStart(seq: Long, id: String) =
        """{"type":"tool.start","session_id":"$live","seq":$seq,"payload":{"tool_id":"$id","name":"terminal"}}"""

    @Test
    fun reconnectFlapCancelsStaleRun() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        b.events.emit(ev("message.start", 5))
        advanceUntilIdle()
        b.transport.on("session.resume", obj(resumeJson.replace("\"running\":false", "\"running\":true")))
        b.transport.on("session.events.since", replayJson(toolStart(6, "t6"), toolStart(7, "t7")))
        val firstResume = CompletableDeferred<Unit>()
        val replayGate = CompletableDeferred<Unit>()
        b.transport.gateNext["session.resume"] = firstResume

        b.connection.value = ConnectionState.Reconnecting
        advanceUntilIdle()
        b.connection.value = ConnectionState.Connected // run 1: resume parked on the gate
        advanceUntilIdle()
        b.connection.value = ConnectionState.Reconnecting // flap: run 1 is cancelled
        advanceUntilIdle()
        b.transport.gateNext["session.events.since"] = replayGate
        b.connection.value = ConnectionState.Connected // run 2: resumes, replay parked on its gate
        advanceUntilIdle()
        b.events.emit(ev("tool.start", 8, """{"tool_id":"t8","name":"terminal"}""")) // live, held by run 2
        advanceUntilIdle()
        firstResume.complete(Unit) // run 1 is gone: nothing happens
        advanceUntilIdle()
        replayGate.complete(Unit)
        advanceUntilIdle()

        assertEquals(2, b.transport.methods().count { it == "session.resume" })
        assertEquals(1, b.transport.methods().count { it == "session.events.since" })
        val s = vm.state.value
        assertEquals(listOf("t6", "t7", "t8"), s.chat.items.map { it.id }) // the empty a-5 bubble is dropped on loss
        assertEquals(8L, s.chat.lastSeq)
        assertTrue(b.toasts.isEmpty())
        assertFalse(s.offline)
    }

    @Test
    fun approvalWithoutAnyIdIsInert() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on(
                "session.resume",
                obj(resumeJson.replace("\"running\":false", "\"running\":true,\"pending_approval\":{\"command\":\"reboot\",\"tool_name\":\"terminal\"}")),
            )
        }
        val vm = vm(b, stored)
        advanceUntilIdle()
        val card = vm.state.value.chat.items.last() as ChatItem.Approval
        assertFalse(ChatSync.answerable(card))

        vm.approve(card.id)
        vm.deny(card.id)
        advanceUntilIdle()
        assertFalse("approval.respond" in b.transport.methods())
        assertTrue(b.transport.responses.isEmpty())
        assertFalse((vm.state.value.chat.items.last() as ChatItem.Approval).answered)
        assertFalse(card.id in b.answeredRequestIds)
    }

    @Test
    fun pendingApprovalFallbackRequiresRequestId() = runTest(dispatcher) {
        fun resumeWith(pending: String) = obj(resumeJson.replace("\"running\":false", "\"running\":true,\"pending_approval\":$pending"))

        val empty = backend().apply { transport.on("session.resume", resumeWith("""{"request_id":"","command":"reboot"}""")) }
        val vmEmpty = vm(empty, stored)
        val bound = backend().apply { transport.on("session.resume", resumeWith("""{"request_id":"r5","command":"reboot"}""")) }
        val vmBound = vm(bound, stored)
        advanceUntilIdle()

        vmEmpty.approve(vmEmpty.state.value.chat.items.last().id)
        vmBound.approve(vmBound.state.value.chat.items.last().id)
        advanceUntilIdle()

        assertFalse("approval.respond" in empty.transport.methods())
        assertEquals("r5", bound.transport.last("approval.respond")["request_id"]!!.jsonPrimitive.content)
        assertTrue(empty.transport.responses.isEmpty() && bound.transport.responses.isEmpty())
    }

    @Test
    fun failedFallbackAnswerCanBeRetried() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("session.resume", obj(resumeJson.replace("\"running\":false", "\"running\":true,\"pending_approval\":{\"request_id\":\"r5\"}")))
            transport.failNext["approval.respond"] = null
        }
        val vm = vm(b, stored)
        advanceUntilIdle()
        vm.approve("pending-r5")
        advanceUntilIdle()
        val card = vm.state.value.chat.items.last() as ChatItem.Approval
        assertFalse(card.answered)
        assertFalse("pending-r5" in b.answeredRequestIds)
        assertEquals(AgentStatus.Approval, vm.state.value.status)

        vm.approve("pending-r5")
        advanceUntilIdle()
        assertEquals(2, b.transport.methods().count { it == "approval.respond" })
        assertTrue((vm.state.value.chat.items.last() as ChatItem.Approval).answered)
    }

    @Test
    fun openRetriesAfterFailedAttemptDuringFlap() = runTest(dispatcher) {
        val b = backend()
        val gate = CompletableDeferred<Unit>()
        b.transport.failNext["session.create"] = gate
        val vm = vm(b)
        advanceUntilIdle() // create parked
        b.connection.value = ConnectionState.Reconnecting
        advanceUntilIdle()
        b.connection.value = ConnectionState.Connected // opening: ignored by the collector
        advanceUntilIdle()
        gate.complete(Unit) // the in-flight attempt fails with the dropped socket
        advanceUntilIdle()

        assertEquals(2, b.transport.methods().count { it == "session.create" })
        assertEquals(live, vm.state.value.chat.liveSessionId)
        assertTrue(b.toasts.isEmpty())
    }

    @Test
    fun sendFailureMarksTheBubbleAndRetryResubmits() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        b.transport.failNext["prompt.submit"] = null
        vm.setInput("hello")
        vm.send()
        advanceUntilIdle()
        val failed = vm.state.value.chat.items.single() as ChatItem.UserMessage
        assertTrue(failed.failed)
        assertEquals("hello", failed.text)
        assertEquals("the text waits on the bubble, not twice in the composer", "", vm.state.value.input)
        assertEquals(AgentStatus.Idle, vm.state.value.chat.status)
        assertTrue(b.toasts.single().startsWith("Message not sent"))

        vm.retrySend(failed.id)
        assertEquals(AgentStatus.Thinking("flair"), vm.state.value.chat.status)
        advanceUntilIdle()
        assertEquals(2, b.transport.methods().count { it == "prompt.submit" })
        assertEquals("hello", b.transport.last("prompt.submit")["text"]!!.jsonPrimitive.content)
        val sent = vm.state.value.chat.items.single() as ChatItem.UserMessage
        assertFalse(sent.failed)
        assertEquals(failed.id, sent.id)

        vm.retrySend(failed.id) // nothing left to retry
        advanceUntilIdle()
        assertEquals(2, b.transport.methods().count { it == "prompt.submit" })
    }

    @Test
    fun aRetryAfterADropKeepsTheMessagesSubmissionIdSoHermesOneZeroRunsItOnce() = runTest(dispatcher) {
        val b = backend()
        b.transport.stopKeepsQueue = true
        val vm = vm(b)
        advanceUntilIdle()
        b.transport.failNext["prompt.submit"] = null // the socket dropped: Hermes may have taken it
        vm.setInput("hello")
        vm.send()
        advanceUntilIdle()
        fun submissionId() = b.transport.last("prompt.submit")["submission_id"]!!.jsonPrimitive.content
        val first = submissionId()

        vm.retrySend(vm.state.value.chat.items.single().id)
        advanceUntilIdle()
        assertEquals("the gateway answers a repeat with the first admission", first, submissionId())

        vm.setInput("next")
        vm.send()
        advanceUntilIdle()
        assertNotEquals("each message has its own", first, submissionId())
    }

    @Test
    fun aRetryAfterARefusalIsANewSubmission() = runTest(dispatcher) {
        val b = backend()
        b.transport.stopKeepsQueue = true
        val vm = vm(b)
        advanceUntilIdle()
        b.transport.rpcErrors["prompt.submit"] = RpcException(4000, "refused")
        vm.setInput("hello")
        vm.send()
        advanceUntilIdle()
        val refused = b.transport.last("prompt.submit")["submission_id"]!!.jsonPrimitive.content

        vm.retrySend(vm.state.value.chat.items.single().id)
        advanceUntilIdle()
        assertNotEquals(refused, b.transport.last("prompt.submit")["submission_id"]!!.jsonPrimitive.content)
    }

    private val pdf = FakeFile("report.pdf", "application/pdf", "%PDF-1.7\n".toByteArray())
    private val pdfAttached = """{"attached":true,"filename":"report.pdf","pages_attached":1,
        "pages":[{"path":"/h/images/pdf_p1.png","page":1,"width":1,"height":1}],"count":1,
        "text":"[User attached PDF: report.pdf (1 page(s))]"}"""

    @Test
    fun aPdfSendCountsAsQueuedImages() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("pdf.attach", obj(pdfAttached))
            transport.on("prompt.submit", obj("""{"status":"streaming","user_row_id":5}"""))
        }
        val vm = vm(b)
        advanceUntilIdle()
        vm.attach(listOf(pdf))
        advanceUntilIdle()
        vm.send()
        advanceUntilIdle()
        assertEquals("See the attached PDF.", b.transport.last("prompt.submit")["text"]!!.jsonPrimitive.content)
        assertTrue((vm.state.value.chat.items.single() as ChatItem.UserMessage).imagesSent)
        b.events.emit(ev("message.start", 1))
        b.events.emit(ev("message.complete", 2, """{"text":"A report."}"""))
        advanceUntilIdle()

        // The server consumed the pages: Regenerate cannot replay them.
        vm.regenerate(vm.state.value.chat.items.last().id)
        advanceUntilIdle()
        assertEquals(1, b.transport.methods().count { it == "prompt.submit" })
    }

    @Test
    fun aFailedPdfSendIsNotRetriedIntoANewLiveSession() = runTest(dispatcher) {
        val b = backend().apply { transport.on("pdf.attach", obj(pdfAttached)) }
        val vm = vm(b)
        advanceUntilIdle()
        vm.attach(listOf(pdf))
        advanceUntilIdle()
        b.transport.failNext["prompt.submit"] = null
        vm.send()
        advanceUntilIdle()
        val failed = vm.state.value.chat.items.single() as ChatItem.UserMessage
        assertTrue(failed.failed)

        b.transport.on("session.resume", obj(resumeJson.replace(live, "beef0001")))
        b.transport.on("session.events.since", obj("""{"events":[],"latest_seq":0,"truncated":false,"open_requests":[]}"""))
        b.connection.value = ConnectionState.Reconnecting
        advanceUntilIdle()
        b.connection.value = ConnectionState.Connected
        advanceUntilIdle()
        assertEquals("beef0001", vm.state.value.chat.liveSessionId)

        vm.retrySend(failed.id)
        advanceUntilIdle()
        assertEquals("the pages were left in the old live session", 1, b.transport.methods().count { it == "prompt.submit" })
        assertEquals("Attach the images again, then send", b.toasts.last())
    }

    @Test
    fun failedSendSurvivesAReconnectThatRebuildsTheTranscript() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        b.transport.failNext["prompt.submit"] = null
        vm.setInput("hello")
        vm.send()
        advanceUntilIdle()
        val failed = vm.state.value.chat.items.single() as ChatItem.UserMessage
        assertTrue(failed.failed)

        // The server session expired: the resume comes back with a new live id and the transcript is rebuilt.
        b.transport.on("session.resume", obj(resumeJson.replace(live, "beef0001")))
        b.transport.on("session.events.since", obj("""{"events":[],"latest_seq":0,"truncated":false,"open_requests":[]}"""))
        b.connection.value = ConnectionState.Reconnecting
        advanceUntilIdle()
        b.connection.value = ConnectionState.Connected
        advanceUntilIdle()
        assertEquals("beef0001", vm.state.value.chat.liveSessionId)
        val kept = vm.state.value.chat.items.last() as ChatItem.UserMessage
        assertEquals(failed.id, kept.id)
        assertTrue("the unsent text is still on its bubble", kept.failed)
        assertEquals("hello", kept.text)

        vm.retrySend(failed.id)
        advanceUntilIdle()
        val submit = b.transport.last("prompt.submit")
        assertEquals("beef0001", submit["session_id"]!!.jsonPrimitive.content)
        assertEquals("hello", submit["text"]!!.jsonPrimitive.content)
    }

    @Test
    fun sendIsHeldWhileCompacting() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val b = backend().apply {
            transport.on("session.compress", obj("""{"status":"compressed","summary":{"headline":"ok"},"usage":{"context_percent":3,"total":40}}"""))
            transport.gateNext["session.compress"] = gate
        }
        val vm = vm(b)
        advanceUntilIdle()
        vm.setInput("hello")
        assertTrue(vm.state.value.canSend)
        vm.compact()
        advanceUntilIdle()
        assertFalse("no prompt may race the compaction", vm.state.value.canSend)
        gate.complete(Unit)
        advanceUntilIdle()
        assertTrue(vm.state.value.canSend)
        assertEquals("the result's own usage drives the meter", 3, vm.state.value.chat.usage?.contextPercent)
    }

    @Test
    fun dismissingAFailedSendPutsItBackInTheComposer() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        b.transport.failNext["prompt.submit"] = null
        vm.setInput("hello")
        vm.send()
        advanceUntilIdle()
        val id = vm.state.value.chat.items.single().id

        vm.dismissFailed(id)
        assertTrue(vm.state.value.chat.items.isEmpty())
        assertEquals("hello", vm.state.value.input)
    }

    @Test
    fun failedSendWhileOfflineKeepsOffline() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        val gate = CompletableDeferred<Unit>()
        b.transport.failNext["prompt.submit"] = gate
        vm.setInput("hello")
        vm.send()
        advanceUntilIdle() // submit parked
        b.connection.value = ConnectionState.Reconnecting // the socket drops: Offline
        advanceUntilIdle()
        gate.complete(Unit) // ...and the pending submit fails because of it
        advanceUntilIdle()

        assertEquals(AgentStatus.Offline, vm.state.value.chat.status)
        assertTrue(vm.state.value.offline)
        assertTrue((vm.state.value.chat.items.single() as ChatItem.UserMessage).failed)
        val toasts = b.toasts.size
        vm.retrySend(vm.state.value.chat.items.single().id)
        assertEquals(listOf("Not connected to Hermes"), b.toasts.drop(toasts))
    }

    @Test
    fun failedFallbackAnswerWhileOfflineKeepsOffline() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val b = backend().apply {
            transport.on("session.resume", obj(resumeJson.replace("\"running\":false", "\"running\":true,\"pending_approval\":{\"request_id\":\"r5\"}")))
            transport.failNext["approval.respond"] = gate
        }
        val vm = vm(b, stored)
        advanceUntilIdle()
        vm.approve("pending-r5")
        advanceUntilIdle() // answer parked
        b.connection.value = ConnectionState.Reconnecting
        advanceUntilIdle()
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(AgentStatus.Offline, vm.state.value.chat.status)
        assertTrue(vm.state.value.offline)
        assertFalse((vm.state.value.chat.items.last() as ChatItem.Approval).answered) // still retryable
    }

    @Test
    fun openRetryIsBoundedPerConnectionState() = runTest(dispatcher) {
        val b = backend()
        b.transport.failing += "session.create" // fails every time, while Connected
        val vm = vm(b)
        advanceUntilIdle()
        assertEquals(2, b.transport.methods().count { it == "session.create" }) // the attempt + one retry
        assertNull(vm.state.value.chat.liveSessionId)

        // A new transition allows the normal reopen again, and a fresh retry budget.
        b.transport.failing.clear()
        b.connection.value = ConnectionState.Reconnecting
        advanceUntilIdle()
        b.connection.value = ConnectionState.Connected
        advanceUntilIdle()
        assertEquals(3, b.transport.methods().count { it == "session.create" })
        assertEquals(live, vm.state.value.chat.liveSessionId)
    }

    // ---- MEDIA: file cards ------------------------------------------------------------------------

    private val probe = "/home/hermes/workspace/output/probe.txt"

    @Test
    fun tappingAMediaCardDownloadsSavesAndOpens() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()

        vm.openMedia(probe)
        assertEquals(MediaStatus.Downloading, vm.state.value.mediaState[probe]?.status)
        runCurrent()
        assertEquals(listOf(probe), b.downloads)
        assertEquals(listOf(Triple("probe.txt", "text/plain", "abc")), b.saved)
        assertEquals(listOf("Saved to Downloads"), b.toasts)
        assertEquals(listOf("content://media/external/downloads/1" to "text/plain"), b.opened)
        assertEquals(MediaStatus.Saved, vm.state.value.mediaState[probe]?.status)

        advanceUntilIdle() // "Saved" goes back to idle
        assertNull(vm.state.value.mediaState[probe])
    }

    @Test
    fun failedDownloadShowsReasonAndRetries() = runTest(dispatcher) {
        val b = backend().apply { downloadResult = { Result.failure(ApiException(404, "File no longer exists on the server")) } }
        val vm = vm(b)
        advanceUntilIdle()

        vm.openMedia(probe)
        advanceUntilIdle()
        assertEquals(MediaState(MediaStatus.Failed, "File no longer exists on the server"), vm.state.value.mediaState[probe])
        assertEquals(listOf("Couldn’t download probe.txt: File no longer exists on the server"), b.toasts)
        assertTrue(b.saved.isEmpty() && b.opened.isEmpty())

        b.downloadResult = { Result.success(FileDownload("probe.txt", "text/plain", 3, Buffer().writeUtf8("abc"))) }
        vm.openMedia(probe) // tap on a failed card retries
        runCurrent()
        assertEquals(2, b.downloads.size)
        assertEquals(MediaStatus.Saved, vm.state.value.mediaState[probe]?.status)
    }

    @Test
    fun tapWhileDownloadingIsIgnored() = runTest(dispatcher) {
        val b = backend().apply { downloadGate = CompletableDeferred() }
        val vm = vm(b)
        advanceUntilIdle()

        vm.openMedia(probe)
        runCurrent()
        vm.openMedia(probe)
        runCurrent()
        assertEquals(1, b.downloads.size)
        b.downloadGate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, b.saved.size)
    }

    @Test
    fun imagePreviewIsFetchedOnceAndCached() = runTest(dispatcher) {
        val png = "/srv/out/chart.png"
        val b = backend().apply {
            downloadResult = { Result.success(FileDownload("chart.png", "image/png", 4, Buffer().write(byteArrayOf(1, 2, 3, 4)))) }
        }
        val vm = vm(b)
        advanceUntilIdle()

        val first = async { vm.preview(png) }
        val second = async { vm.preview(png) } // concurrent: shares the fetch
        advanceUntilIdle()
        assertEquals(FakeBitmap, first.await())
        assertEquals(FakeBitmap, second.await())
        assertEquals(FakeBitmap, vm.preview(png))
        assertEquals(listOf(png), b.downloads)
        assertEquals(1, b.decoded)

        assertNull(vm.preview(probe)) // not an image: no fetch
        assertEquals(1, b.downloads.size)
    }

    @Test
    fun oversizedImageGetsNoPreview() = runTest(dispatcher) {
        val png = "/srv/out/huge.png"
        val b = backend().apply {
            downloadResult = { Result.success(FileDownload("huge.png", "image/png", Media.PREVIEW_MAX_BYTES + 1, Buffer())) }
        }
        val vm = vm(b)
        advanceUntilIdle()
        assertNull(vm.preview(png))
        assertNull(vm.preview(png))
        assertEquals(1, b.downloads.size) // the verdict is cached
        assertEquals(0, b.decoded)
    }

    // --- v0.4.0 -----------------------------------------------------------------------------------

    @Test
    fun stopInterruptsTheLiveSessionAndCompleteEndsTheTurn() = runTest(dispatcher) {
        val b = backend().apply { transport.on("session.interrupt", obj("""{"status":"interrupted"}""")) }
        val vm = vm(b)
        advanceUntilIdle()
        vm.setInput("count to 100")
        vm.send()
        b.events.emit(ev("message.start", 1))
        b.events.emit(ev("message.delta", 2, """{"text":"1, 2"}"""))
        advanceUntilIdle()
        assertTrue(vm.state.value.chat.status.running)

        vm.interrupt()
        advanceUntilIdle()
        assertEquals(live, b.transport.last("session.interrupt")["session_id"]!!.jsonPrimitive.content)
        assertTrue("no toast when it stopped", b.toasts.isEmpty())
        // The server ends the turn itself; the status (and the send button) flip back.
        b.events.emit(ev("message.complete", 3, """{"text":"1, 2","status":"interrupted"}"""))
        advanceUntilIdle()
        assertEquals(AgentStatus.Idle, vm.state.value.chat.status)
        assertFalse(vm.state.value.chat.status.running)
    }

    @Test
    fun stopThenErrorEndsTheTurnToo() = runTest(dispatcher) {
        val b = backend().apply { transport.on("session.interrupt", obj("""{"status":"interrupted"}""")) }
        val vm = vm(b)
        advanceUntilIdle()
        b.events.emit(ev("message.start", 1))
        b.events.emit(ev("tool.start", 2, """{"tool_id":"t1","name":"terminal"}"""))
        advanceUntilIdle()
        assertTrue(vm.state.value.chat.status.running)
        vm.interrupt()
        b.events.emit(ev("error", 3, """{"message":"interrupted"}"""))
        advanceUntilIdle()
        assertEquals(AgentStatus.Idle, vm.state.value.chat.status)
        assertEquals(ToolStatus.Failed, (vm.state.value.chat.items.first { it is ChatItem.ToolCall } as ChatItem.ToolCall).status)
    }

    @Test
    fun lateStopAckDoesNotSetTheFlag() = runTest(dispatcher) {
        val b = backend().apply { transport.on("session.interrupt", obj("""{"status":"interrupted"}""")) }
        val vm = vm(b)
        advanceUntilIdle()
        // The ack comes after the turn end it caused: that end clears the flag and the ack does not set it again.
        b.events.emit(ev("message.start", 1))
        advanceUntilIdle()
        val ack = CompletableDeferred<Unit>()
        b.transport.gateNext["session.interrupt"] = ack
        vm.interrupt()
        advanceUntilIdle()
        assertTrue("set before the call: the turn end may beat the ack", vm.state.value.chat.stopRequested)
        b.events.emit(ev("message.complete", 2, """{"text":"","status":"interrupted"}"""))
        advanceUntilIdle()
        assertFalse(vm.state.value.chat.stopRequested)
        ack.complete(Unit)
        advanceUntilIdle()
        assertFalse(vm.state.value.chat.stopRequested)

        // A Stop tapped as the turn ended (the button was still on screen): the ack lands with no turn live, and
        // no turn end will follow to clear the flag.
        vm.interrupt()
        advanceUntilIdle()
        assertFalse("no turn live when the ack landed", vm.state.value.chat.stopRequested)
    }

    @Test
    fun stopWithNothingRunningToasts() = runTest(dispatcher) {
        val b = backend().apply { transport.on("session.interrupt", obj("""{"status":"not_interrupted"}""")) }
        val vm = vm(b)
        advanceUntilIdle()
        vm.showMenu(ChatMenu.Overflow)
        vm.interrupt()
        advanceUntilIdle()
        assertEquals(listOf("Nothing to stop"), b.toasts)
        assertNull("the overflow sheet closes", vm.state.value.menu)
        assertFalse("no turn end will clear it", vm.state.value.chat.stopRequested)
    }

    @Test
    fun approvalScopeSendsTheChosenWireValue() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        val full = """"choices":["once","session","always","deny"]"""
        b.serverRequests.emit(Frame.ServerRequest("srq-s", "approval", obj("""{"session_id":"$live","request_id":"r1","command":"ls",$full}""")))
        b.serverRequests.emit(Frame.ServerRequest("srq-a", "approval", obj("""{"session_id":"$live","request_id":"r2","command":"ls",$full}""")))
        b.serverRequests.emit(
            Frame.ServerRequest("srq-o", "approval", obj("""{"session_id":"$live","request_id":"r3","command":"ls","choices":["once","deny"]}""")),
        )
        advanceUntilIdle()

        vm.answerApproval("srq-s", ApprovalChoice.session)
        vm.answerApproval("srq-a", ApprovalChoice.always)
        vm.answerApproval("srq-o", ApprovalChoice.always) // not offered: ignored
        advanceUntilIdle()
        assertEquals(
            listOf("srq-s" to "session", "srq-a" to "always"),
            b.transport.responses.map { it.first to it.second["choice"]!!.jsonPrimitive.content },
        )
        assertEquals(ApprovalChoice.session, vm.state.value.decisions["srq-s"])
        assertEquals(ApprovalChoice.always, vm.state.value.decisions["srq-a"])
        assertFalse((vm.state.value.chat.items.last() as ChatItem.Approval).answered)
        assertEquals(AgentStatus.Approval, vm.state.value.chat.status)
    }

    private fun masked(id: String, method: String, params: String) =
        Frame.ServerRequest(id, method, obj("""{"session_id":"$live",$params}"""))

    @Test
    fun maskedPromptAnswersValueAndNeverKeepsIt() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        b.serverRequests.emit(masked("srq-u", "sudo", """"command":"sudo -v""""))
        advanceUntilIdle()
        assertEquals(AgentStatus.Secret(SecretKind.Sudo), vm.state.value.status)

        vm.answerSecret("srq-u", "hunter2")
        vm.answerSecret("srq-u", "hunter2") // double tap
        advanceUntilIdle()
        val (id, result) = b.transport.responses.single()
        assertEquals("srq-u", id)
        assertEquals(obj("""{"value":"hunter2"}"""), result)
        val card = vm.state.value.chat.items.single() as ChatItem.SecretPrompt
        assertEquals(SecretKind.Sudo, card.kind)
        assertTrue(card.answered)
        assertFalse(card.declined)
        assertTrue("srq-u" in b.answeredRequestIds)
        assertFalse("the value is nowhere in the UI state", vm.state.value.toString().contains("hunter2"))
        assertTrue(b.toasts.none { it.contains("hunter2") })
        assertTrue(vm.state.value.status is AgentStatus.Thinking)
    }

    @Test
    fun maskedPromptCancelAnswersEmptyValue() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        b.serverRequests.emit(masked("srq-s", "secret", """"env_var":"API_KEY","prompt":"Key?""""))
        advanceUntilIdle()
        assertEquals("Waiting for a secret", vm.state.value.status.label)

        vm.declineSecret("srq-s")
        advanceUntilIdle()
        assertEquals("srq-s" to obj("""{"value":""}"""), b.transport.responses.single())
        assertTrue((vm.state.value.chat.items.single() as ChatItem.SecretPrompt).declined)
    }

    @Test
    fun vaultSaveLoginAndCodeAnsweredFromTheChat() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        b.serverRequests.emit(masked("srq-l", "vault.save_login", """"origin":"https://x.test","site":"x.test""""))
        advanceUntilIdle()
        assertEquals("Waiting for a login", vm.state.value.status.label)
        vm.answerSecret("srq-l", VaultAnswers.saveLogin("me@x.test", "p\"w"))
        advanceUntilIdle()
        val (id, result) = b.transport.responses.single()
        assertEquals("srq-l", id)
        // The value is a JSON string that itself holds the JSON object.
        assertEquals("""{"identifier":"me@x.test","password":"p\"w"}""", result["value"]!!.jsonPrimitive.content)
        assertFalse(vm.state.value.toString().contains("me@x.test"))

        b.serverRequests.emit(masked("srq-c", "vault.code", """"site":"x.test","hint":"6 digits""""))
        advanceUntilIdle()
        assertEquals("Waiting for a code", vm.state.value.status.label)
        vm.declineSecret("srq-c")
        advanceUntilIdle()
        assertEquals("srq-c" to obj("""{"value":""}"""), b.transport.responses.last())
        assertTrue((vm.state.value.chat.items.last() as ChatItem.SecretPrompt).declined)
    }

    @Test
    fun maskedPromptNotSentReopensTheCard() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        b.serverRequests.emit(masked("srq-v", "vault.unlock_prompt", """"backend":"bw","display_name":"Bitwarden""""))
        advanceUntilIdle()
        b.transport.respondOk = false
        vm.answerSecret("srq-v", "s3cret")
        advanceUntilIdle()
        val card = vm.state.value.chat.items.single() as ChatItem.SecretPrompt
        assertFalse(card.answered)
        assertFalse("srq-v" in b.answeredRequestIds)
        assertEquals(AgentStatus.Secret(SecretKind.VaultUnlock), vm.state.value.status)
        assertEquals(listOf("Couldn’t send the answer: not connected to Hermes"), b.toasts)
        assertFalse(vm.state.value.toString().contains("s3cret"))
    }

    @Test
    fun requestCancelClearsMaskedPromptAndReplayIsNotAdopted() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        b.serverRequests.emit(masked("srq-u", "sudo", """"command":"sudo -v""""))
        advanceUntilIdle()
        b.events.emit(ev("request.cancel", 3, """{"id":"srq-u","method":"sudo","reason":"timeout"}"""))
        b.closedRequestIds.add("srq-u") // what the router records for the same event
        advanceUntilIdle()
        assertTrue(vm.state.value.chat.items.isEmpty())
        assertFalse(vm.state.value.status is AgentStatus.Secret)

        // A later screen for the same chat does not bring the withdrawn prompt back from the replay.
        val again = vm(b)
        advanceUntilIdle()
        assertTrue(again.state.value.chat.items.none { it is ChatItem.SecretPrompt })
    }

    @Test
    fun resumeReadoptsOpenMaskedPrompt() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on(
                "session.resume",
                obj(
                    """{"session_id":"$live","stored_session_id":"$stored","running":true,"messages":[],
                       "open_requests":[{"id":"srq-u","method":"sudo","params":{"session_id":"old","command":"sudo -v"}}]}""",
                ),
            )
        }
        val vm = vm(b, stored)
        advanceUntilIdle()
        val card = vm.state.value.chat.items.single() as ChatItem.SecretPrompt
        assertEquals("srq-u", card.id)
        assertEquals("sudo -v", card.subject)
        assertEquals(AgentStatus.Secret(SecretKind.Sudo), vm.state.value.status)
    }

    @Test
    fun resumeOfARunningTurnShowsThePartialReplyAndContinuesIt() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on(
                "session.resume",
                obj(
                    """{"session_id":"$live","stored_session_id":"$stored","running":true,
                       "messages":[{"role":"user","text":"count to 30","row_id":1}],
                       "inflight":{"assistant":"1\n2\n3\n","streaming":true,"user":"count to 30"}}""",
                ),
            )
            transport.on("session.events.since", obj("""{"events":[],"latest_seq":40,"truncated":false,"open_requests":[]}"""))
        }
        val vm = vm(b, stored)
        advanceUntilIdle()
        val partial = vm.state.value.chat.items.last() as ChatItem.AssistantMessage
        assertEquals("1\n2\n3\n", partial.text)
        assertTrue(partial.streaming)
        assertEquals(40L, vm.state.value.chat.lastSeq)

        b.events.emit(ev("message.delta", 41, """{"text":"4\n"}"""))
        advanceUntilIdle()
        val items = vm.state.value.chat.items
        assertEquals(2, items.size)
        assertEquals("1\n2\n3\n4\n", (items.last() as ChatItem.AssistantMessage).text)

        // Not running: the inflight snapshot (a retained turn) is not shown as a live reply.
        val idle = backend().apply {
            transport.on("session.resume", obj("""{"session_id":"$live","stored_session_id":"$stored","running":false,"messages":[],
                "inflight":{"assistant":"stale","streaming":false}}"""))
        }
        val vm2 = vm(idle, stored)
        advanceUntilIdle()
        assertTrue(vm2.state.value.chat.items.isEmpty())
    }

    @Test
    fun copySessionIdFallsBackToTheLiveIdOnABrandNewChat() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("session.create", obj("""{"session_id":"$live","info":{},"messages":[]}""")) // no stored id yet
        }
        val vm = vm(b)
        advanceUntilIdle()
        var copied: String? = null
        vm.copySessionId { copied = it }
        assertEquals(live, copied)
        assertEquals(listOf("Session ID copied"), b.toasts)
    }

    @Test
    fun copyMessageCopiesTextOrReasoning() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        b.events.emit(ev("message.start", 1))
        b.events.emit(ev("reasoning.delta", 2, """{"text":"think first"}"""))
        b.events.emit(ev("message.delta", 3, """{"text":"the answer"}"""))
        b.events.emit(ev("message.complete", 4, """{"text":"the answer"}"""))
        advanceUntilIdle()
        val id = vm.state.value.chat.items.single().id
        val copied = mutableListOf<String>()

        vm.showMessageMenu(id)
        assertEquals(id, vm.state.value.messageMenu)
        vm.copyMessage(id, reasoning = false) { copied += it }
        assertNull(vm.state.value.messageMenu)
        vm.copyMessage(id, reasoning = true) { copied += it }
        vm.copyMessage("missing", reasoning = false) { copied += it }
        assertEquals(listOf("the answer", "think first"), copied)
        assertEquals(listOf("Message copied", "Reasoning copied"), b.toasts)
    }

    @Test
    fun notificationShowIsToastedOnceNotOnReplay() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        val notice = ev("notification.show", 5, """{"text":"Stayed on m-1: switching needs confirmation.\nmore","level":"warn","kind":"ttl","key":"model_switch.dropped"}""")
        b.events.emit(notice)
        advanceUntilIdle()
        b.events.emit(notice) // replayed after a reconnect: at the watermark
        advanceUntilIdle()
        assertEquals(listOf("Stayed on m-1: switching needs confirmation."), b.toasts)
        assertEquals(5L, vm.state.value.chat.lastSeq)
    }

    @Test
    fun createAndResumeInfoSeedTheMeterAndEffort() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on(
                "session.resume",
                obj(resumeJson.replace("\"running\":false", "\"running\":false,\"info\":{\"reasoning_effort\":\"medium\",\"usage\":{\"total\":3123456,\"context_used\":15754,\"context_max\":1000000,\"context_percent\":2}}")),
            )
        }
        val vm = vm(b, stored)
        advanceUntilIdle()
        assertEquals("medium", vm.state.value.chat.reasoningEffort)
        assertEquals("the cumulative total (3.1M) is not the meter", "15.8k / 1M ctx · 2%", vm.state.value.chat.usage?.meter)
    }

    // ---- voice ------------------------------------------------------------------------------------

    @Test
    fun openVoiceListensAndSendsWhatWasHeard() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()

        vm.openVoice()
        advanceUntilIdle()
        assertEquals(VoicePhase.Listening, vm.state.value.voice?.phase)
        assertTrue(b.speech.active)
        b.speech.emit(SpeechEvent.Final("hello"))
        advanceUntilIdle()

        assertEquals("hello", b.transport.last("prompt.submit")["text"]!!.jsonPrimitive.content)
        assertEquals("hello", (vm.state.value.chat.items.single() as ChatItem.UserMessage).text)
        assertEquals(VoicePhase.Thinking, vm.state.value.voice?.phase)
        assertFalse(b.speech.active)

        vm.openVoice() // already open: nothing restarts
        advanceUntilIdle()
        assertEquals(1, b.speech.listenCount)
    }

    @Test
    fun voiceTurnsCarryTheFlags() = runTest(dispatcher) {
        val b = backend()
        b.speaker.instant = false // replies stay "being spoken" until finished
        val vm = vm(b)
        advanceUntilIdle()
        vm.openVoice()
        advanceUntilIdle()
        fun JsonObject.flag(k: String) = this[k]?.jsonPrimitive?.content
        fun submits() = b.transport.calls.filter { it.first == "prompt.submit" }.map { it.second }

        b.speech.emit(SpeechEvent.Final("tell me a story"))
        advanceUntilIdle()
        assertEquals("true", submits().last().flag("voice_turn"))
        assertNull(submits().last().flag("interrupted"))

        b.events.emit(ev("message.complete", 5, """{"text":"Once. Upon. A time."}"""))
        advanceUntilIdle()
        assertEquals(VoicePhase.Speaking, vm.state.value.voice?.phase)
        vm.tapVoiceIndicator() // barge-in
        advanceUntilIdle()
        b.speech.emit(SpeechEvent.Final("something else"))
        advanceUntilIdle()
        assertEquals("true", submits().last().flag("voice_turn"))
        assertEquals("true", submits().last().flag("interrupted"))

        b.events.emit(ev("message.complete", 6, """{"text":"Sure."}"""))
        advanceUntilIdle()
        b.speaker.finishSpeaking()
        advanceUntilIdle()
        b.speech.emit(SpeechEvent.Final("thanks"))
        advanceUntilIdle()
        assertEquals("true", submits().last().flag("voice_turn"))
        assertNull(submits().last().flag("interrupted"))
        assertEquals(3, submits().size)

        vm.closeVoice()
        vm.setInput("typed")
        vm.send()
        advanceUntilIdle()
        assertNull(submits().last().flag("voice_turn"))
    }

    @Test
    fun assistVoiceOpenedWhileResumingStartsAfterTheHistory() = runTest(dispatcher) {
        val b = backend().apply { transport.on("session.resume", obj(resumeJson)) }
        val gate = CompletableDeferred<Unit>()
        b.transport.gateNext["session.resume"] = gate
        val vm = vm(b, stored)
        advanceUntilIdle()

        vm.openVoice(VoiceMode.Assist)
        advanceUntilIdle()
        assertEquals(VoicePhase.Idle, vm.state.value.voice?.phase) // the sheet's resting look meanwhile
        assertFalse(b.speech.active)

        gate.complete(Unit)
        advanceUntilIdle()
        val s = vm.state.value
        assertEquals(2, s.chat.items.size)
        assertEquals(s.chat.items.size, s.voice?.startIndex)
        assertTrue("nothing from history is spoken", b.speaker.spoken.isEmpty())
        assertEquals(VoicePhase.Listening, s.voice?.phase)
        assertTrue(b.speech.active)
    }

    @Test
    fun assistVoiceWaitsForAResumeRetriedOnConnected() = runTest(dispatcher) {
        val b = backend().apply { transport.on("session.resume", obj(resumeJson)) }
        b.connection.value = ConnectionState.Disconnected
        b.transport.failNext["session.resume"] = null // not connected yet: the first open fails
        val vm = vm(b, stored)
        advanceUntilIdle()
        vm.openVoice(VoiceMode.Assist)
        advanceUntilIdle()
        assertFalse(vm.state.value.loading)
        assertFalse(b.speech.active)

        b.connection.value = ConnectionState.Connected
        advanceUntilIdle()
        val s = vm.state.value
        assertEquals(2, s.chat.items.size)
        assertEquals(2, s.voice?.startIndex)
        assertTrue(b.speaker.spoken.isEmpty())
    }

    @Test
    fun assistVoiceShowsWhyAChatThatFailedToOpenCannotListen() = runTest(dispatcher) {
        val b = backend().apply { transport.crashing += "session.resume" }
        val gate = CompletableDeferred<Unit>()
        b.transport.gateNext["session.resume"] = gate
        val vm = vm(b, stored)
        advanceUntilIdle()
        vm.openVoice(VoiceMode.Assist)
        advanceUntilIdle()
        assertNull(vm.state.value.voice?.error)

        gate.complete(Unit)
        advanceUntilIdle()
        val voice = vm.state.value.voice
        assertEquals("Couldn’t open the chat: boom", voice?.error)
        assertEquals(listOf("Couldn’t open the chat: boom"), b.toasts)
        vm.tapVoiceIndicator()
        advanceUntilIdle()
        assertEquals(0, b.speech.listenCount)
        assertTrue(b.speaker.spoken.isEmpty())
    }

    @Test
    fun voiceWaitingForTheHistoryShowsNoTranscript() = runTest(dispatcher) {
        val b = backend().apply { transport.on("session.resume", obj(resumeJson)) }
        val gate = CompletableDeferred<Unit>()
        b.transport.gateNext["session.resume"] = gate
        val vm = vm(b, stored)
        advanceUntilIdle()
        vm.openVoice(VoiceMode.Assist)
        advanceUntilIdle()
        assertEquals(Int.MAX_VALUE, vm.state.value.voice?.startIndex)
    }

    @Test
    fun voiceOpenedWithoutListeningRestsUntilTapped() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()

        vm.openVoice(VoiceMode.Assist, listen = false)
        advanceUntilIdle()
        assertEquals(VoicePhase.Idle, vm.state.value.voice?.phase)
        assertFalse(b.speech.active)

        vm.tapVoiceIndicator()
        advanceUntilIdle()
        assertEquals(VoicePhase.Listening, vm.state.value.voice?.phase)
        assertTrue(b.speech.active)
    }

    @Test
    fun closeVoiceStopsSpeechAndClearsState() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        vm.openVoice()
        advanceUntilIdle()
        assertTrue(b.speech.active)

        vm.closeVoice()
        advanceUntilIdle()

        assertTrue(b.speaker.stopped > 0)
        assertFalse(b.speech.active)
        assertNull(vm.state.value.voice)
        assertFalse("session.interrupt" in b.transport.methods())
    }

    @Test
    fun sendTextRefusedWhenOffline() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        b.connection.value = ConnectionState.Disconnected
        advanceUntilIdle()

        assertFalse(vm.sendText("x"))
        advanceUntilIdle()
        assertEquals(listOf("Not connected to Hermes"), b.toasts)
        assertFalse("prompt.submit" in b.transport.methods())
        assertTrue(vm.state.value.chat.items.isEmpty())
    }

    @Test
    fun voiceDeniedToasts() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        vm.voiceDenied()
        assertEquals(listOf("Microphone access is needed for voice mode"), b.toasts)
        assertNull(vm.state.value.voice)
    }

    @Test
    fun voiceDoesNotReadARebuiltTranscriptAloud() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        vm.openVoice()
        advanceUntilIdle()
        b.speech.emit(SpeechEvent.Final("what kernel?"))
        advanceUntilIdle()
        b.events.emit(ev("message.start", 1))
        b.events.emit(ev("message.complete", 2, """{"text":"6.17.2"}"""))
        advanceUntilIdle()
        assertEquals(listOf("6.17.2"), b.speaker.spoken)

        // The server session expired: the resume answers with a new live id and the transcript is rebuilt (new ids).
        b.transport.on("session.resume", obj(resumeJson.replace(live, "beef0001")))
        b.transport.on("session.events.since", obj("""{"events":[],"latest_seq":0,"truncated":false,"open_requests":[]}"""))
        b.connection.value = ConnectionState.Reconnecting
        advanceUntilIdle()
        b.connection.value = ConnectionState.Connected
        advanceUntilIdle()

        val s = vm.state.value
        assertEquals(listOf("h-1", "h-2"), s.chat.items.map { it.id })
        assertEquals("nothing is read aloud again", listOf("6.17.2"), b.speaker.spoken)
        assertEquals(0, s.voice?.startIndex)
        assertEquals("6.17.2".length, s.voice?.revealed?.get("h-2"))
        assertEquals(VoicePhase.Listening, s.voice?.phase)
    }

    @Test
    fun voiceWaitsWhileCompactingAndSendTextIsRefused() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val b = backend().apply {
            transport.on("session.compress", obj("""{"status":"compressed","summary":{"headline":"ok"}}"""))
            transport.gateNext["session.compress"] = gate
        }
        val vm = vm(b)
        advanceUntilIdle()
        vm.openVoice()
        advanceUntilIdle()
        assertTrue(b.speech.active)

        vm.compact()
        advanceUntilIdle()
        assertEquals(VoicePhase.Thinking, vm.state.value.voice?.phase)
        assertFalse("the mic is released while compacting", b.speech.active)
        assertFalse(vm.sendText("hello"))
        assertEquals("Compacting the context, try again in a moment", b.toasts.last())
        assertFalse("prompt.submit" in b.transport.methods())

        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(VoicePhase.Listening, vm.state.value.voice?.phase)
        assertTrue(b.speech.active)
    }

    @Test
    fun voiceRestsWhileTheGatewayIsOffline() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        vm.openVoice()
        advanceUntilIdle()
        assertTrue(b.speech.active)

        b.hermes.value = HermesState(reachable = false)
        advanceUntilIdle()
        assertEquals(AgentStatus.Idle, vm.state.value.chat.status) // only the gateway knows
        assertFalse("the mic is released", b.speech.active)
        val s = vm.state.value
        assertEquals(VoicePhase.Idle, s.voice?.phase)
        assertEquals(StatusTone.Red, voiceLine(s.voice!!.phase, s.status, VoiceMode.InApp).tone)

        b.hermes.value = HermesState()
        advanceUntilIdle()
        assertEquals(VoicePhase.Listening, vm.state.value.voice?.phase)
        assertTrue(b.speech.active)
    }

    @Test
    fun voiceStartsWhenALaterOpenSucceedsAfterAFailedOne() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("session.resume", obj(resumeJson))
            transport.crashing += "session.resume"
        }
        val vm = vm(b, stored)
        advanceUntilIdle()
        vm.openVoice()
        advanceUntilIdle()
        assertEquals("Couldn’t open the chat: boom", vm.state.value.voice?.error)
        assertFalse(b.speech.active)

        // The next Connected retries the open, which now succeeds.
        b.transport.crashing -= "session.resume"
        b.connection.value = ConnectionState.Reconnecting
        advanceUntilIdle()
        b.connection.value = ConnectionState.Connected
        advanceUntilIdle()
        val s = vm.state.value
        assertEquals(2, s.chat.items.size)
        assertNull(s.voice?.error)
        assertEquals(2, s.voice?.startIndex)
        assertEquals(VoicePhase.Listening, s.voice?.phase)
        assertTrue(b.speech.active)
        assertTrue(b.speaker.spoken.isEmpty())
    }

    @Test
    fun aChatThatFailedToOpenKeepsWhyUntilARetryOnTheSameConnectionSucceeds() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("session.resume", obj(resumeJson))
            transport.crashing += "session.resume"
        }
        val vm = vm(b, stored)
        advanceUntilIdle()
        assertEquals("Couldn’t open the chat: boom", vm.state.value.openError)
        assertFalse(vm.state.value.loading)
        assertTrue(vm.state.value.chat.items.isEmpty())

        // The socket stays up, so nothing retries by itself: the chat's Retry calls open() again.
        b.transport.crashing -= "session.resume"
        vm.open()
        advanceUntilIdle()
        val s = vm.state.value
        assertNull(s.openError)
        assertEquals(2, s.chat.items.size)
    }

    @Test
    fun clearingTheViewModelClosesVoice() = runTest(dispatcher) {
        val b = backend()
        val store = ViewModelStore()
        val factory = viewModelFactory { initializer { ChatViewModel(b, null, dispatcher = dispatcher, io = dispatcher, flair = { "flair" }) } }
        val vm = ViewModelProvider.create(store, factory)[ChatViewModel::class].also { created += it }
        advanceUntilIdle()
        vm.openVoice()
        advanceUntilIdle()
        assertTrue(b.speech.active)

        store.clear()
        advanceUntilIdle()
        assertNull(vm.state.value.voice)
        assertTrue(b.speaker.stopped > 0)
        assertFalse(b.speech.active)
    }

    @Test
    fun voiceLanguagePickPersistsToastsAndRestartsListening() = runTest(dispatcher) {
        val b = backend(Settings(workspace = "/srv/work", model = "m-1", voiceLanguage = "en-US"))
        val vm = vm(b)
        advanceUntilIdle()
        assertEquals("en-US", vm.state.value.voiceLanguage)
        vm.openVoice()
        advanceUntilIdle()
        assertEquals(1, b.speech.listenCount)

        vm.showMenu(ChatMenu.VoiceLanguage)
        advanceUntilIdle()
        assertEquals(b.voiceLanguages(), vm.state.value.voiceLanguages)

        vm.setVoiceLanguage("pl-PL")
        advanceUntilIdle()
        assertEquals("pl-PL", b.settings.value?.voiceLanguage)
        assertEquals("pl-PL", vm.state.value.voiceLanguage)
        assertNull(vm.state.value.menu)
        assertEquals("Voice language: Polish (Poland)", b.toasts.last())
        assertEquals(2, b.speech.listenCount) // the run in progress was restarted
        assertTrue(b.speech.active)

        vm.setVoiceLanguage(null)
        advanceUntilIdle()
        assertNull(b.settings.value?.voiceLanguage)
        assertEquals("Voice language: System default", b.toasts.last())
    }

    @Test
    fun voiceLanguagePickThatIsNotSavedRevertsAndSaysSo() = runTest(dispatcher) {
        val b = backend(Settings(workspace = "/srv/work", model = "m-1", voiceLanguage = "en-US"))
        val vm = vm(b)
        advanceUntilIdle()
        vm.openVoice()
        advanceUntilIdle()
        b.dropSettingsWrites = true

        vm.setVoiceLanguage("pl-PL")
        advanceUntilIdle() // past the settle timeout (virtual time)
        assertEquals("en-US", vm.state.value.voiceLanguage)
        assertEquals("Couldn’t save the voice language", b.toasts.last())
        assertEquals(1, b.speech.listenCount) // nothing restarted
    }

    @Test
    fun voiceLanguagePickWithoutVoiceOpenOnlyPersists() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        vm.setVoiceLanguage("pl-PL")
        advanceUntilIdle()
        assertEquals("pl-PL", b.settings.value?.voiceLanguage)
        assertEquals(0, b.speech.listenCount)
    }

    // ---- edit and regenerate ----------------------------------------------------------------------

    private val twoTurnsJson = """
        {"session_id":"$live","stored_session_id":"$stored","running":false,"messages":[
          {"role":"user","text":"what kernel?","row_id":1},
          {"role":"assistant","text":"6.17.2","row_id":2},
          {"role":"user","text":"and the distro?","row_id":3},
          {"role":"assistant","text":"Ubuntu 25.04","row_id":4}
        ]}
    """.trimIndent()

    private fun ChatUiState.texts() = chat.items.map {
        when (it) {
            is ChatItem.UserMessage -> it.text
            is ChatItem.AssistantMessage -> it.text
            else -> it.id
        }
    }

    @Test
    fun editRewindsToTheEditedMessageAndSendsTheNewText() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("session.resume", obj(twoTurnsJson))
            transport.on("prompt.submit", obj("""{"status":"streaming","user_row_id":9,"survivor_user_row_ids":[1]}"""))
        }
        val vm = vm(b, stored)
        advanceUntilIdle()

        vm.showMessageMenu("h-3")
        vm.editMessage("h-3")
        assertEquals("and the distro?", vm.state.value.input)
        assertEquals(3L, vm.state.value.pendingEdit)
        assertNull(vm.state.value.messageMenu)

        vm.setInput("and the init system?")
        vm.send()
        advanceUntilIdle()

        val params = b.transport.last("prompt.submit")
        assertEquals("and the init system?", params["text"]!!.jsonPrimitive.content)
        assertEquals(3L, params["truncate_before_row_id"]!!.jsonPrimitive.long)
        assertEquals("true", params["confirm_truncate"]!!.jsonPrimitive.content)
        assertEquals("true", params["confirm_deep_truncate"]!!.jsonPrimitive.content)
        assertEquals("true", params["confirm_empty_truncate"]!!.jsonPrimitive.content)
        val s = vm.state.value
        assertEquals(listOf("what kernel?", "6.17.2", "and the init system?"), s.texts())
        assertEquals(9L, (s.chat.items.last() as ChatItem.UserMessage).rowId)
        assertEquals("", s.input)
        assertNull(s.pendingEdit)
        assertEquals(AgentStatus.Thinking("flair"), s.chat.status)
    }

    @Test
    fun cancellingAnEditClearsTheComposer() = runTest(dispatcher) {
        val b = backend().apply { transport.on("session.resume", obj(twoTurnsJson)) }
        val vm = vm(b, stored)
        advanceUntilIdle()

        vm.editMessage("h-1")
        vm.cancelEdit()
        assertEquals("", vm.state.value.input)
        assertNull(vm.state.value.pendingEdit)

        vm.editMessage("h-2") // an assistant message cannot be edited
        assertNull(vm.state.value.pendingEdit)
    }

    @Test
    fun anEditIsDroppedWhenTheLiveSessionChanges() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("session.resume", obj(twoTurnsJson))
            transport.on("session.events.since", obj("""{"events":[],"latest_seq":0,"truncated":false}"""))
        }
        val vm = vm(b, stored)
        advanceUntilIdle()
        vm.editMessage("h-3")
        assertEquals(3L, vm.state.value.pendingEdit)

        // Same live session: the row is still there to edit.
        b.connection.value = ConnectionState.Reconnecting
        advanceUntilIdle()
        b.connection.value = ConnectionState.Connected
        advanceUntilIdle()
        assertEquals(3L, vm.state.value.pendingEdit)

        // A new live session: the edit can no longer be sent; the text stays as a draft.
        b.transport.on("session.resume", obj(twoTurnsJson.replace(live, "beef0001")))
        b.connection.value = ConnectionState.Reconnecting
        advanceUntilIdle()
        b.connection.value = ConnectionState.Connected
        advanceUntilIdle()
        val s = vm.state.value
        assertEquals("beef0001", s.chat.liveSessionId)
        assertNull(s.pendingEdit)
        assertFalse(s.editDropsAttachments)
        assertEquals("and the distro?", s.input)
    }

    @Test
    fun editFallsBackWhenTheRowIsGone() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("session.resume", obj(twoTurnsJson))
            transport.rpcErrors["prompt.submit"] = RpcException(4018, "target user message is no longer in session history")
        }
        val vm = vm(b, stored)
        advanceUntilIdle()
        val before = vm.state.value.chat.items

        vm.editMessage("h-3")
        vm.setInput("and the init system?")
        vm.send()
        advanceUntilIdle()

        val s = vm.state.value
        assertEquals(before, s.chat.items)
        assertEquals("and the init system?", s.input)
        assertNull("the row is gone: the text can go as a new message", s.pendingEdit)
        assertNull(s.editCaption)
        assertEquals(AgentStatus.Idle, s.chat.status)
        assertEquals("That message is gone — send it as a new message or cancel", b.toasts.last())
    }

    @Test
    fun editRefusedAsBusyKeepsTheEditAndItsAttachments() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("session.resume", obj(twoTurnsJson))
            cannedAttach()
            transport.rpcErrors["prompt.submit"] = RpcException(4009, "session busy")
        }
        val vm = vm(b, stored)
        advanceUntilIdle()
        val before = vm.state.value.chat.items

        vm.editMessage("h-3")
        vm.attach(listOf(notes))
        advanceUntilIdle()
        vm.send()
        advanceUntilIdle()

        val s = vm.state.value
        assertEquals(before, s.chat.items)
        assertEquals("and the distro?", s.input)
        assertEquals(3L, s.pendingEdit)
        assertEquals(listOf("notes.txt"), s.attachments.map { it.name })
        assertEquals(AttachmentStatus.Ready, s.attachments.single().status)
        assertEquals("Wait for the reply to finish", b.toasts.last())
    }

    @Test
    fun storageFailureAfterTheCutReloadsTheHistory() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("session.resume", obj(twoTurnsJson))
            transport.on("session.history", obj("""{"messages":[{"role":"user","text":"what kernel?","row_id":1},{"role":"assistant","text":"6.17.2","row_id":2}]}"""))
            transport.rpcErrors["prompt.submit"] = RpcException(
                5070,
                "Session storage could not be written, so this message was not saved: the disk is full. Free some disk space, then send your message again.",
            )
        }
        val vm = vm(b, stored)
        advanceUntilIdle()

        vm.editMessage("h-3")
        vm.setInput("and the init system?")
        vm.send()
        advanceUntilIdle()

        val s = vm.state.value
        assertEquals(live, b.transport.last("session.history")["session_id"]!!.jsonPrimitive.content)
        assertEquals(listOf("what kernel?", "6.17.2"), s.texts())
        assertEquals("and the init system?", s.input)
        assertNull(s.pendingEdit)
        assertTrue(b.toasts.last().contains("the disk is full"))
    }

    @Test
    fun theTurnsEventsMayArriveBeforeTheSubmitReturns() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val b = backend().apply {
            transport.on("session.resume", obj(twoTurnsJson))
            transport.on("prompt.submit", obj("""{"status":"streaming","user_row_id":11}"""))
            transport.gateNext["prompt.submit"] = gate
        }
        val vm = vm(b, stored)
        advanceUntilIdle()

        vm.regenerate("h-4")
        runCurrent()
        b.events.emit(ev("message.start", 101))
        b.events.emit(ev("message.delta", 102, """{"text":"Ubuntu 25.04 (Plucky)"}"""))
        advanceUntilIdle()
        gate.complete(Unit)
        advanceUntilIdle()

        val s = vm.state.value
        assertEquals(listOf("what kernel?", "6.17.2", "and the distro?", "Ubuntu 25.04 (Plucky)"), s.texts())
        assertEquals(11L, (s.chat.items[2] as ChatItem.UserMessage).rowId)
    }

    @Test
    fun regenerateReplaysTheAttachmentRefsButNotQueuedImages() = runTest(dispatcher) {
        val b = backend().apply {
            cannedAttach()
            transport.on("prompt.submit", obj("""{"status":"streaming","user_row_id":5}"""))
        }
        val vm = vm(b)
        advanceUntilIdle()
        vm.attach(listOf(notes))
        advanceUntilIdle()
        vm.setInput("hi")
        vm.send()
        advanceUntilIdle()
        b.events.emit(ev("message.start", 1))
        b.events.emit(ev("message.complete", 2, """{"text":"Read it."}"""))
        advanceUntilIdle()

        vm.regenerate("a-1")
        advanceUntilIdle()
        assertEquals("@file:attachments/notes.txt\n\nhi", b.transport.last("prompt.submit")["text"]!!.jsonPrimitive.content)
        assertEquals(5L, b.transport.last("prompt.submit")["truncate_before_row_id"]!!.jsonPrimitive.long)

        // Editing it drops the attachments, and the caption says so.
        b.events.emit(ev("message.complete", 3, """{"text":"Read it again."}"""))
        advanceUntilIdle()
        vm.editMessage(vm.state.value.chat.items.first().id)
        assertEquals("Editing — attachments not included — tap to cancel", vm.state.value.editCaption)
        vm.cancelEdit()

        // An image-only send cannot be replayed: the server consumed the image.
        b.transport.on("prompt.submit", obj("""{"status":"streaming","user_row_id":7}"""))
        vm.attach(listOf(png))
        advanceUntilIdle()
        vm.send()
        advanceUntilIdle()
        b.events.emit(ev("message.start", 4))
        b.events.emit(ev("message.complete", 5, """{"text":"A screenshot."}"""))
        advanceUntilIdle()
        val submits = b.transport.methods().count { it == "prompt.submit" }
        vm.regenerate(vm.state.value.chat.items.last().id)
        advanceUntilIdle()
        assertEquals(submits, b.transport.methods().count { it == "prompt.submit" })
    }

    @Test
    fun aFailedSendDroppedByARewindDoesNotComeBack() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("session.resume", obj(twoTurnsJson))
            transport.on("prompt.submit", obj("""{"status":"streaming","user_row_id":11}"""))
            transport.failNext["prompt.submit"] = null
        }
        val vm = vm(b, stored)
        advanceUntilIdle()
        vm.setInput("lost")
        vm.send()
        advanceUntilIdle()
        assertTrue((vm.state.value.chat.items.last() as ChatItem.UserMessage).failed)

        vm.regenerate("h-4")
        advanceUntilIdle()
        assertEquals(listOf("what kernel?", "6.17.2", "and the distro?"), vm.state.value.texts())

        // A reconnect onto a new live id rebuilds the transcript: the dropped bubble is not put back.
        b.transport.on("session.resume", obj(twoTurnsJson.replace(live, "beef0001")))
        b.transport.on("session.events.since", obj("""{"events":[],"latest_seq":0,"truncated":false,"open_requests":[]}"""))
        b.connection.value = ConnectionState.Reconnecting
        advanceUntilIdle()
        b.connection.value = ConnectionState.Connected
        advanceUntilIdle()
        assertEquals("beef0001", vm.state.value.chat.liveSessionId)
        assertTrue(vm.state.value.chat.items.none { it is ChatItem.UserMessage && it.failed })
    }

    @Test
    fun regenerateResubmitsThePrecedingUserMessage() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("session.resume", obj(twoTurnsJson))
            transport.on("prompt.submit", obj("""{"status":"streaming","user_row_id":11}"""))
        }
        val vm = vm(b, stored)
        advanceUntilIdle()

        vm.regenerate("h-4")
        advanceUntilIdle()

        val params = b.transport.last("prompt.submit")
        assertEquals("and the distro?", params["text"]!!.jsonPrimitive.content)
        assertEquals(3L, params["truncate_before_row_id"]!!.jsonPrimitive.long)
        val s = vm.state.value
        assertEquals(listOf("what kernel?", "6.17.2", "and the distro?"), s.texts())
        assertEquals(11L, (s.chat.items.last() as ChatItem.UserMessage).rowId)
        assertEquals("", s.input)

        vm.regenerate("h-2") // a turn is running: ignored
        advanceUntilIdle()
        assertEquals(1, b.transport.methods().count { it == "prompt.submit" })
    }

    @Test
    fun failedRegenerateKeepsTheTranscript() = runTest(dispatcher) {
        val b = backend().apply {
            transport.on("session.resume", obj(twoTurnsJson))
            transport.rpcErrors["prompt.submit"] = RpcException(4029, "truncation parameters require confirm_truncate=true")
        }
        val vm = vm(b, stored)
        advanceUntilIdle()
        val before = vm.state.value.chat.items

        vm.regenerate("h-4")
        advanceUntilIdle()

        assertEquals(before, vm.state.value.chat.items)
        assertEquals("", vm.state.value.input)
        assertNull(vm.state.value.pendingEdit)
        assertEquals(AgentStatus.Idle, vm.state.value.chat.status)
        assertEquals("Couldn’t regenerate the reply: truncation parameters require confirm_truncate=true", b.toasts.last())
    }

    @Test
    fun editFailureKeepsEventsThatArrivedMeanwhile() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val b = backend().apply {
            transport.on("session.resume", obj(twoTurnsJson))
            transport.on("prompt.btw", obj("""{"task_id":"btw_1"}"""))
        }
        val vm = vm(b, stored)
        advanceUntilIdle()
        vm.setInput("what time is it?")
        vm.sendAside(SideKind.Question)
        advanceUntilIdle()
        assertEquals(listOf("h-1", "h-2", "h-3", "h-4", "side-btw_1"), vm.state.value.chat.items.map { it.id })

        b.transport.gateNext["prompt.submit"] = gate
        b.transport.rpcErrors["prompt.submit"] = RpcException(4029, "truncation parameters require confirm_truncate=true")
        vm.editMessage("h-3")
        vm.setInput("and the init system?")
        vm.send()
        advanceUntilIdle()

        // While the rewind is in flight: the pending side note completes and a background task finishes.
        b.events.emit(ev("btw.complete", 1, """{"task_id":"btw_1","text":"Noon."}"""))
        b.events.emit(ev("background.complete", 2, """{"task_id":"bg_2","text":"Backup done."}"""))
        advanceUntilIdle()
        gate.complete(Unit)
        advanceUntilIdle()

        val items = vm.state.value.chat.items
        assertEquals(listOf("h-1", "h-2", "h-3", "h-4", "side-btw_1", "side-bg_2"), items.map { it.id })
        val side = items[4] as ChatItem.SideNote
        assertEquals("Noon.", side.text)
        assertFalse(side.pending)
        assertEquals("Backup done.", (items[5] as ChatItem.SideNote).text)
        assertEquals("and the init system?", vm.state.value.input)
        assertEquals(3L, vm.state.value.pendingEdit)
    }

    @Test
    fun plainSendStoresTheAcceptedRow() = runTest(dispatcher) {
        val b = backend().apply { transport.on("prompt.submit", obj("""{"status":"streaming","user_row_id":5}""")) }
        val vm = vm(b)
        advanceUntilIdle()

        vm.setInput("hi")
        vm.send()
        advanceUntilIdle()

        assertEquals(5L, (vm.state.value.chat.items.single() as ChatItem.UserMessage).rowId)
        assertFalse("truncate_before_row_id" in b.transport.last("prompt.submit"))
    }

    @Test
    fun messageMenuOffersEditAndRegenerateOnlyWhenTheyCanRewind() {
        val items = listOf(
            ChatItem.UserMessage("h-1", "what kernel?", rowId = 1),
            ChatItem.AssistantMessage("h-2", "6.17.2", streaming = false, reasoning = null, rowId = 2),
            ChatItem.UserMessage("u-l1", "not persisted"),
            ChatItem.AssistantMessage("a-1", "reply", streaming = false, reasoning = null),
        )
        val idle = ChatUiState(chat = ChatState(items = items, status = AgentStatus.Idle))
        fun labels(s: ChatUiState, id: String) = messageItems(s.copy(messageMenu = id), ChatActions()).map { it.label }

        assertEquals(listOf("Copy text", "Select text", "Edit"), labels(idle, "h-1"))
        assertEquals(listOf("Copy text", "Select text", "Regenerate", "Branch from here"), labels(idle, "h-2"))
        assertEquals(listOf("Copy text", "Select text"), labels(idle, "u-l1"))
        assertEquals(listOf("Copy text", "Select text"), labels(idle, "a-1"))
        val running = idle.copy(chat = idle.chat.copy(status = AgentStatus.Replying))
        assertEquals(listOf("Copy text", "Select text"), labels(running, "h-1"))
        // A branch copies the stored rows and leaves this chat alone, so it does not wait for the turn.
        assertEquals(listOf("Copy text", "Select text", "Branch from here"), labels(running, "h-2"))
        val offline = idle.copy(chat = idle.chat.copy(status = AgentStatus.Offline))
        assertEquals(listOf("Copy text", "Select text"), labels(offline, "h-2"))
    }

    @Test
    fun selectTextOpensTheMessageAndClosesTheMenu() = runTest(dispatcher) {
        val b = backend().apply { transport.on("session.resume", obj(resumeJson)) }
        val vm = vm(b, stored)
        advanceUntilIdle()
        val reply = vm.state.value.chat.items.last()
        vm.showMessageMenu(reply.id)
        vm.selectText(reply.id)
        assertNull(vm.state.value.messageMenu)
        assertEquals(reply.id, vm.state.value.selecting)
        vm.selectText(null)
        assertNull(vm.state.value.selecting)
    }

    @Test
    fun openingAHistoryToolRowLoadsTheStoredOutputsOnce() = runTest(dispatcher) {
        val withTool = """{"session_id":"$live","stored_session_id":"$stored","messages":[
            {"role":"user","text":"read it","row_id":1},
            {"role":"tool","name":"read_file","context":"hostname","tool_call_id":"call_1"},
            {"role":"assistant","text":"claude","row_id":4}]}"""
        val b = backend().apply { transport.on("session.resume", obj(withTool)) }
        val vm = vm(b, stored)
        advanceUntilIdle()
        fun tool() = vm.state.value.chat.items.filterIsInstance<ChatItem.ToolCall>().single()
        assertTrue(tool().outputPending)
        assertEquals("call_1", tool().id)

        b.toolResults = Result.failure(java.io.IOException("down"))
        vm.loadToolOutputs()
        advanceUntilIdle()
        assertTrue("a failed load leaves the row waiting", tool().outputPending)
        assertEquals("Couldn’t load the tool output", b.toasts.last())

        b.toolResults = Result.success(listOf("call_1" to kotlinx.serialization.json.JsonPrimitive("{\"content\": \"1|claude\", \"total_lines\": 1}")))
        vm.loadToolOutputs()
        advanceUntilIdle()
        assertEquals("1|claude", tool().output)
        assertFalse(tool().outputPending)
        vm.loadToolOutputs()
        advanceUntilIdle()
        assertEquals(listOf(stored, stored), b.toolResultCalls)
    }

    // ---- side questions and background tasks ----------------------------------------------------

    @Test
    fun sideQuestionGoesThroughBtw() = runTest(dispatcher) {
        val b = backend().apply { transport.on("prompt.btw", obj("""{"task_id":"btw_1"}""")) }
        val vm = vm(b)
        advanceUntilIdle()

        vm.setInput("  what time is it?  ")
        vm.sendAside(SideKind.Question)
        advanceUntilIdle()

        assertEquals(obj("""{"session_id":"$live","text":"what time is it?"}"""), b.transport.last("prompt.btw"))
        assertFalse("prompt.submit" in b.transport.methods())
        val s = vm.state.value
        assertEquals("", s.input)
        assertEquals(ChatItem.SideNote("side-btw_1", SideKind.Question, "what time is it?", "", pending = true), s.chat.items.single())
        assertEquals(AgentStatus.Idle, s.chat.status)

        b.events.emit(ev("btw.complete", 1, """{"task_id":"btw_1","text":"Noon.","question":"what time is it?"}"""))
        advanceUntilIdle()
        assertEquals("Noon.", (vm.state.value.chat.items.single() as ChatItem.SideNote).text)
        assertFalse((vm.state.value.chat.items.single() as ChatItem.SideNote).pending)

        vm.sendAside(SideKind.Question) // empty composer: nothing sent
        advanceUntilIdle()
        assertEquals(1, b.transport.methods().count { it == "prompt.btw" })
    }

    @Test
    fun aPendingSideNoteSurvivesARebuildFromHistory() = runTest(dispatcher) {
        val b = backend().apply { transport.on("prompt.btw", obj("""{"task_id":"btw_1"}""")) }
        val vm = vm(b)
        advanceUntilIdle()
        vm.setInput("what time is it?")
        vm.sendAside(SideKind.Question)
        advanceUntilIdle()
        val pending = ChatItem.SideNote("side-btw_1", SideKind.Question, "what time is it?", "", pending = true)

        // The replay ring lost events: the transcript is rebuilt from history, which never holds side notes.
        b.transport.on("session.resume", obj(resumeJson))
        b.transport.on("session.events.since", obj("""{"events":[],"latest_seq":7,"truncated":true}"""))
        b.connection.value = ConnectionState.Reconnecting
        advanceUntilIdle()
        b.connection.value = ConnectionState.Connected
        advanceUntilIdle()
        assertEquals(listOf("h-1", "h-2", "side-btw_1"), vm.state.value.chat.items.map { it.id })
        assertEquals(pending, vm.state.value.chat.items.last())

        // A new live session rebuilds too; the note is still there for its completion.
        b.transport.on("session.resume", obj(resumeJson.replace(live, "beef0001")))
        b.transport.on("session.events.since", obj("""{"events":[],"latest_seq":0,"truncated":false}"""))
        b.connection.value = ConnectionState.Reconnecting
        advanceUntilIdle()
        b.connection.value = ConnectionState.Connected
        advanceUntilIdle()
        assertEquals(listOf("h-1", "h-2", "side-btw_1"), vm.state.value.chat.items.map { it.id })

        b.events.emit(ev("btw.complete", 1, """{"task_id":"btw_1","text":"Noon."}""", session = "beef0001"))
        advanceUntilIdle()
        val done = vm.state.value.chat.items.last() as ChatItem.SideNote
        assertEquals("Noon.", done.text)
        assertEquals("what time is it?", done.question)
        assertFalse(done.pending)
        assertEquals(3, vm.state.value.chat.items.size)
    }

    @Test
    fun backgroundTaskGoesThroughBackgroundAndAFailureKeepsTheText() = runTest(dispatcher) {
        val b = backend().apply { transport.on("prompt.background", obj("""{"task_id":"bg_1"}""")) }
        val vm = vm(b)
        advanceUntilIdle()

        vm.setInput("index the repo")
        vm.sendAside(SideKind.Background)
        advanceUntilIdle()
        assertEquals("index the repo", b.transport.last("prompt.background")["text"]!!.jsonPrimitive.content)
        assertEquals(SideKind.Background, (vm.state.value.chat.items.single() as ChatItem.SideNote).kind)

        b.transport.rpcErrors["prompt.background"] = RpcException(4009, "busy")
        vm.setInput("again")
        vm.sendAside(SideKind.Background)
        advanceUntilIdle()
        assertEquals("again", vm.state.value.input)
        assertEquals(1, vm.state.value.chat.items.size)
        assertEquals("Couldn’t send the background task", b.toasts.last())

        b.transport.rpcErrors["prompt.btw"] = RpcException(4009, "busy")
        vm.sendAside(SideKind.Question)
        advanceUntilIdle()
        assertEquals("Couldn’t send the side question", b.toasts.last())
        assertEquals("again", vm.state.value.input)
    }

    @Test
    fun tailKeyFollowsTheTodoCard() {
        fun card(rev: Int) = ChatItem.Todos(revision = rev, todos = listOf(TodoEntry("1", "x", TodoStatus.Pending)))
        val before = transcriptTailKey(listOf(ChatItem.AssistantMessage("a-1", "Hi", streaming = false, reasoning = null)))
        val appended = transcriptTailKey(listOf(ChatItem.AssistantMessage("a-1", "Hi", streaming = false, reasoning = null), card(1)))
        assertNotEquals(before, appended)
        assertNotEquals("an update in place moves the key", appended, transcriptTailKey(listOf(card(2))))
        assertEquals(transcriptTailKey(listOf(card(2))), transcriptTailKey(listOf(card(2))))
    }

    @Test
    fun aSideNoteCompletingKeepsTheTranscriptTailKey() {
        val streaming = ChatState(liveSessionId = live, items = listOf(ChatItem.AssistantMessage("a-1", "Hel", streaming = true, reasoning = null)))
        val pending = ChatReducer.onSideStarted(streaming, "t-1", SideKind.Question, "side?")
        val key = transcriptTailKey(pending.items)
        val done = pending.items.map { if (it is ChatItem.SideNote) it.copy(text = "A long side answer.", pending = false) else it }
        assertEquals("a side note finishing does not move the transcript", key, transcriptTailKey(done))
        // A new last item, or the streaming reply growing, still does.
        assertNotEquals(transcriptTailKey(streaming.items), key)
        val grown = listOf(ChatItem.AssistantMessage("a-1", "Hello", streaming = true, reasoning = null))
        assertNotEquals(transcriptTailKey(streaming.items), transcriptTailKey(grown))
    }

    @Test
    fun sideEntriesAreHiddenWhileEditing() {
        val typed = ChatUiState(input = "side?", chat = ChatState(liveSessionId = live, status = AgentStatus.Idle))
        assertTrue(ChatSides.available(typed))
        assertFalse(ChatSides.available(typed.copy(pendingEdit = 3L)))
        assertTrue(overflowItems(typed.copy(pendingEdit = 3L), ChatActions()).none { it.label.startsWith("Send as") })
    }

    @Test
    fun sideQuestionLeavesAttachmentsInTheComposer() = runTest(dispatcher) {
        val b = backend().apply {
            cannedAttach()
            transport.on("prompt.btw", obj("""{"task_id":"btw_1"}"""))
        }
        val vm = vm(b)
        advanceUntilIdle()
        vm.attach(listOf(notes))
        advanceUntilIdle()

        vm.setInput("what is in it?")
        vm.sendAside(SideKind.Question)
        advanceUntilIdle()

        assertEquals("Attachments aren’t sent with side questions", b.toasts.last())
        assertEquals("what is in it?", b.transport.last("prompt.btw")["text"]!!.jsonPrimitive.content)
        assertEquals(AttachmentStatus.Ready, vm.state.value.attachments.single().status)
        assertEquals("", vm.state.value.input)
    }

    // ---- v0.9.0: connection requests ---------------------------------------------------------------------------

    private val opId = "a442c3e92e99"

    private fun connectionRequest(seq: Long = 5, linearUrl: String? = null) = ev(
        "connection.request", seq,
        """{"op_id":"$opId","seq":1,"deadline_at":${System.currentTimeMillis() / 1000 + 300},"timeout_seconds":300,
            "targets":[{"name":"linear","kind":"connector","action":"connect","state":"${if (linearUrl != null) "initiated" else "pending"}"
                        ${linearUrl?.let { ",\"connect_url\":\"$it\"" }.orEmpty()}},
                       {"name":"github","kind":"connector","action":"connect","state":"pending"}]}""",
    )

    @Test
    fun skipAllSendsSkippedForEveryTarget() = runTest(dispatcher) {
        val b = backend()
        b.transport.on("connection.respond", obj("""{"status":"ok","settled":true}"""))
        val vm = vm(b)
        advanceUntilIdle()
        b.events.emit(connectionRequest())
        advanceUntilIdle()
        assertEquals(AgentStatus.Connection, vm.state.value.status)

        vm.skipConnection(opId)
        advanceUntilIdle()

        assertEquals(
            obj(
                """{"owner":{"type":"session","session_id":"$live"},"op_id":"$opId",
                    "result":{"targets":[{"name":"linear","status":"skipped"},{"name":"github","status":"skipped"}]}}""",
            ),
            b.transport.last("connection.respond"),
        )
        // The server said the operation settled: the card collapses and the chat stops waiting.
        assertTrue((vm.state.value.chat.items.last() as ChatItem.ConnectionRequest).settled)
        assertTrue(vm.state.value.status is AgentStatus.Thinking)
        // A settled card answers nothing more.
        vm.continueConnection(opId)
        advanceUntilIdle()
        assertEquals(1, b.transport.methods().count { it == "connection.respond" })
    }

    @Test
    fun connectionApproveSendsTheEnvAndContinueSettles() = runTest(dispatcher) {
        val b = backend()
        b.transport.on("connection.respond", obj("""{"status":"ok","settled":false}"""))
        val vm = vm(b)
        advanceUntilIdle()
        b.events.emit(connectionRequest())
        advanceUntilIdle()

        vm.answerConnection(opId, ConnectionAnswers.approve("github", mapOf("GITHUB_TOKEN" to "s3cr3t")))
        advanceUntilIdle() // one answer at a time (cardAnswersAreSentOnce)
        vm.continueConnection(opId)
        advanceUntilIdle()

        val sent = b.transport.calls.filter { it.first == "connection.respond" }.map { it.second["result"] }
        assertEquals(
            listOf(
                obj("""{"targets":[{"name":"github","status":"approved","env":{"GITHUB_TOKEN":"s3cr3t"}}]}"""),
                obj("""{"targets":[],"settled_by":"continue"}"""),
            ),
            sent,
        )
        assertFalse((vm.state.value.chat.items.last() as ChatItem.ConnectionRequest).settled)
        assertFalse("the value is nowhere in the UI state", vm.state.value.toString().contains("s3cr3t"))
        assertTrue(b.toasts.none { it.contains("s3cr3t") })
    }

    @Test
    fun connectionAnswerThatFailsToasts() = runTest(dispatcher) {
        val b = backend()
        b.transport.rpcErrors["connection.respond"] = RpcException(4002, "Connection answer is invalid.")
        val vm = vm(b)
        advanceUntilIdle()
        b.events.emit(connectionRequest())
        advanceUntilIdle()

        vm.skipConnection(opId)
        advanceUntilIdle()

        assertEquals(listOf("Couldn’t send the answer: Connection answer is invalid."), b.toasts)
        assertFalse((vm.state.value.chat.items.last() as ChatItem.ConnectionRequest).settled)
        assertEquals(AgentStatus.Connection, vm.state.value.status)
    }

    @Test
    fun openConnectUrlThenWake() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        b.events.emit(connectionRequest(linearUrl = "https://auth.example.test/linear?state=1"))
        advanceUntilIdle()

        vm.openConnectUrl(opId, "linear")
        advanceUntilIdle()
        assertEquals(listOf("https://auth.example.test/linear?state=1"), b.openedUrls)
        assertFalse("no wake before the browser leg came back", "connectors.operation.wake" in b.transport.methods())

        // Back from the browser: the backend reads the account now, once.
        vm.onScreenResumed()
        vm.onScreenResumed()
        advanceUntilIdle()
        assertEquals(
            listOf(obj("""{"owner":{"type":"session","session_id":"$live"},"op_id":"$opId"}""")),
            b.transport.calls.filter { it.first == "connectors.operation.wake" }.map { it.second },
        )

        // A target without a link, or a link that is not http(s), opens nothing.
        vm.openConnectUrl(opId, "github")
        b.events.emit(
            ev(
                "connection.update", 9,
                """{"op_id":"$opId","seq":2,"deadline_at":1,"settled":false,
                    "targets":[{"name":"linear","kind":"connector","action":"connect","state":"initiated","connect_url":"javascript:alert(1)"}]}""",
            ),
        )
        advanceUntilIdle()
        vm.openConnectUrl(opId, "linear")
        advanceUntilIdle()
        assertEquals(1, b.openedUrls.size)
    }

    @Test
    fun resumeRestoresThePendingConnection() = runTest(dispatcher) {
        val b = backend()
        val pending = connectionRequest().payload.toString()
        b.transport.on("session.resume", obj(resumeJson.replace("\"running\":false", "\"running\":true,\"pending_connection\":$pending")))
        b.transport.on("session.events.since", obj("""{"events":[],"latest_seq":0,"truncated":false,"open_requests":[]}"""))
        val vm = vm(b, stored)
        advanceUntilIdle()

        val card = vm.state.value.chat.items.last() as ChatItem.ConnectionRequest
        assertEquals(opId, card.opId)
        assertEquals(AgentStatus.Connection, vm.state.value.status)
    }

    @Test
    fun cardAnswersAreSentOnce() = runTest(dispatcher) {
        val b = backend()
        b.transport.on("connection.respond", obj("""{"status":"ok","settled":false}"""))
        val vm = vm(b)
        advanceUntilIdle()
        b.events.emit(connectionRequest())
        advanceUntilIdle()
        fun sent() = b.transport.methods().count { it == "connection.respond" }

        val gate = CompletableDeferred<Unit>()
        b.transport.gateNext["connection.respond"] = gate
        vm.answerConnection(opId, ConnectionAnswers.approve("github"))
        advanceUntilIdle()
        assertEquals(setOf(opId), vm.state.value.answeringConnections)
        // A double tap, or any other answer of the card while one is in flight, sends nothing.
        vm.answerConnection(opId, ConnectionAnswers.approve("github"))
        vm.skipConnection(opId)
        vm.continueConnection(opId)
        advanceUntilIdle()
        assertEquals(1, sent())

        // The result (success) frees the card.
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(emptySet<String>(), vm.state.value.answeringConnections)
        vm.answerConnection(opId, ConnectionAnswers.skip("linear"))
        advanceUntilIdle()
        assertEquals(2, sent())

        // So does a failure.
        b.transport.rpcErrors["connection.respond"] = RpcException(4002, "Connection answer is invalid.")
        vm.answerConnection(opId, ConnectionAnswers.skip("linear"))
        advanceUntilIdle()
        assertEquals(3, sent())
        assertEquals(emptySet<String>(), vm.state.value.answeringConnections)

        // And the card settling while the answer is still out.
        val stuck = CompletableDeferred<Unit>()
        b.transport.gateNext["connection.respond"] = stuck
        vm.skipConnection(opId)
        advanceUntilIdle()
        assertEquals(setOf(opId), vm.state.value.answeringConnections)
        b.events.emit(
            ev(
                "connection.update", 9,
                """{"op_id":"$opId","seq":3,"deadline_at":1,"settled":true,"settled_by":"all_resolved",
                    "targets":[{"name":"linear","kind":"connector","action":"connect","state":"skipped"}]}""",
            ),
        )
        advanceUntilIdle()
        assertEquals(emptySet<String>(), vm.state.value.answeringConnections)
        stuck.complete(Unit)
        advanceUntilIdle()
        assertEquals(4, sent())
    }

    @Test
    fun connectSendsEnvBeforeOpeningTheLink() = runTest(dispatcher) {
        fun frame(type: String, seq: Long, opSeq: Int, state: String) = ev(
            type, seq,
            """{"op_id":"$opId","seq":$opSeq,"deadline_at":${System.currentTimeMillis() / 1000 + 300},"settled":false,
                "targets":[{"name":"notion","kind":"mcp","action":"install","state":"$state",
                            "connect_url":"https://auth.example.test/notion",
                            "required_env":[{"name":"NOTION_KEY","required":true,"secret":true}]}]}""",
        )
        fun card(vm: ChatViewModel) = vm.state.value.chat.items.last() as ChatItem.ConnectionRequest
        val b = backend()
        b.transport.on("connection.respond", obj("""{"status":"ok","settled":false}"""))
        val vm = vm(b)
        advanceUntilIdle()
        b.events.emit(frame("connection.request", 5, 1, "pending"))
        advanceUntilIdle()

        // A failed send takes the mark back: Connect stays the action.
        b.transport.rpcErrors["connection.respond"] = RpcException(4002, "Connection answer is invalid.")
        vm.answerConnection(opId, ConnectionAnswers.approve("notion", mapOf("NOTION_KEY" to "k3y")))
        advanceUntilIdle()
        assertEquals(emptyMap<String, Long>(), card(vm).envSentAt)

        vm.answerConnection(opId, ConnectionAnswers.approve("notion", mapOf("NOTION_KEY" to "k3y")))
        advanceUntilIdle()
        assertEquals(
            obj("""{"targets":[{"name":"notion","status":"approved","env":{"NOTION_KEY":"k3y"}}]}"""),
            b.transport.last("connection.respond")["result"],
        )
        // The env went first; no browser opened, and none is offered before the server answered with a frame.
        assertEquals(emptyList<String>(), b.openedUrls)
        assertFalse(card(vm).continuesInBrowser(card(vm).targets.single()))

        // The next frame still wants the browser: the card offers it, and only a tap opens it.
        b.events.emit(frame("connection.update", 6, 2, "initiated"))
        advanceUntilIdle()
        assertTrue(card(vm).continuesInBrowser(card(vm).targets.single()))
        assertEquals(emptyList<String>(), b.openedUrls)
        vm.openConnectUrl(opId, "notion")
        advanceUntilIdle()
        assertEquals(listOf("https://auth.example.test/notion"), b.openedUrls)
        assertFalse("the value is nowhere in the UI state", vm.state.value.toString().contains("k3y"))
    }

    @Test
    fun reconnectRestoresThePendingConnection() = runTest(dispatcher) {
        val b = backend()
        b.transport.on("session.resume", obj(resumeJson.replace("\"running\":false", "\"running\":true")))
        b.transport.on("session.events.since", obj("""{"events":[],"latest_seq":0,"truncated":false,"open_requests":[]}"""))
        val vm = vm(b, stored)
        advanceUntilIdle()
        assertTrue(vm.state.value.chat.items.none { it is ChatItem.ConnectionRequest })

        // The socket drops while the operation opens; the same live session comes back with its snapshot.
        b.connection.value = ConnectionState.Reconnecting
        advanceUntilIdle()
        val pending = connectionRequest().payload.toString()
        b.transport.on("session.resume", obj(resumeJson.replace("\"running\":false", "\"running\":true,\"pending_connection\":$pending")))
        b.connection.value = ConnectionState.Connected
        advanceUntilIdle()

        val card = vm.state.value.chat.items.last() as ChatItem.ConnectionRequest
        assertEquals(opId, card.opId)
        assertFalse(card.settled)
        assertEquals(AgentStatus.Connection, vm.state.value.status)
        // It answers on the live session.
        b.transport.on("connection.respond", obj("""{"status":"ok","settled":true}"""))
        vm.skipConnection(opId)
        advanceUntilIdle()
        assertEquals(
            obj("""{"type":"session","session_id":"$live"}"""),
            b.transport.last("connection.respond")["owner"],
        )
        // A second reconnect with the same snapshot keeps one card.
        b.connection.value = ConnectionState.Reconnecting
        advanceUntilIdle()
        b.connection.value = ConnectionState.Connected
        advanceUntilIdle()
        assertEquals(1, vm.state.value.chat.items.count { it is ChatItem.ConnectionRequest })
    }

    @Test
    fun resumeSeedsTheTodoChecklistAndARebuildKeepsIt() = runTest(dispatcher) {
        val todoState = """{"todos":[{"id":"1","content":"Probe the API","status":"in_progress"}],"revision":2}"""
        val b = backend()
        b.transport.on("session.resume", obj(resumeJson.replace("\"running\":false", "\"running\":false,\"todo_state\":$todoState")))
        b.transport.on("session.events.since", obj("""{"events":[],"latest_seq":0,"truncated":false,"open_requests":[]}"""))
        val vm = vm(b, stored)
        advanceUntilIdle()
        assertEquals(listOf("h-1", "h-2", TODOS_ID), vm.state.value.chat.items.map { it.id })
        assertEquals(2, (vm.state.value.chat.items.last() as ChatItem.Todos).revision)

        // A newer snapshot arrives live; then a new live session rebuilds from history, whose resume has no todo_state.
        b.events.emit(ev("todo.updated", 3, """{"todos":[{"id":"1","content":"Probe the API","status":"completed"}],"revision":3}"""))
        advanceUntilIdle()
        b.transport.on("session.resume", obj(resumeJson.replace(live, "beef0001")))
        b.connection.value = ConnectionState.Reconnecting
        advanceUntilIdle()
        b.connection.value = ConnectionState.Connected
        advanceUntilIdle()
        assertEquals(listOf("h-1", "h-2", TODOS_ID), vm.state.value.chat.items.map { it.id })
        val card = vm.state.value.chat.items.last() as ChatItem.Todos
        assertEquals(3, card.revision)
        assertEquals(TodoStatus.Completed, card.todos.single().status)
    }
}
