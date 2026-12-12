package app.tsukaima.ui.chat

import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.viewModelScope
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
import app.tsukaima.data.gateway.GatewaySession
import app.tsukaima.data.gateway.RpcException
import app.tsukaima.data.gateway.RpcTransport
import app.tsukaima.data.prefs.Settings
import app.tsukaima.domain.chat.ChatItem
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
 * Baseline for how a typed slash command is routed today ([ChatCommands] behind [ChatViewModel.send]), on Hermes 0.23
 * and on Hermes 1.0's gateway ([RpcTransport.stopKeepsQueue] is what tells the two wires apart here), pinned before
 * D15 changes it.
 *
 * Today the app never handles a typed command itself: any first word the server's catalog knows goes to the server
 * with `slash.exec` (the [GatewaySession.slash] deadline: [GatewaySession.COMPRESS_TIMEOUT_MS] for `/compress` and
 * `/compact`, [GatewaySession.SLASH_TIMEOUT_MS] for the rest), whatever the wire. A bare `/model` does not open the
 * model picker, `/compact` does not run the app's Compact (`session.compress`), and `/fork` does not run Branch
 * (`session.branch`); a 1.0 gateway that refuses them (code 4001, `unsupported_command`) leaves a failed command
 * note that shows the bare reason. Only the commands the app owns ([app.tsukaima.domain.chat.Slash.NATIVE]) are
 * answered locally, with a toast, and their text stays in the composer.
 *
 * D15 (user decision, 2026-12-12) changed the 1.0 rows, and the 1.0 tests for those three commands now pin it: on
 * Hermes 1.0 a bare `/model` opens the model picker, a bare `/compact` runs the app's Compact and a bare `/fork` runs
 * Branch, with no `slash.exec` and no command note, so the gateway's `unsupported_command` refusal never arises for
 * them. Every other command still goes to Hermes, and 0.23 is unchanged.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatCommandsLocalBaselineTest {
    private val live = "c0ffee01"
    private val stored = "20261212_101500_abc123"

    private fun obj(s: String): JsonObject = HermesJson.parseToJsonElement(s).jsonObject

    /**
     * Canned results per method (the last one repeats), one-shot server errors, and the deadline each slow call was
     * made with. [wire10] stands for Hermes 1.0's gateway: the only thing the chat reads to tell the wires apart.
     */
    private class Transport(private val wire10: Boolean) : RpcTransport {
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val results = mutableMapOf<String, ArrayDeque<JsonObject>>()
        val rpcErrors = mutableMapOf<String, RpcException>()

        /** Method → the deadline of its last [requestSlow]. */
        val timeouts = mutableMapOf<String, Long>()

        override val stopKeepsQueue: Boolean get() = wire10

        fun on(method: String, vararg result: JsonObject) {
            results[method] = ArrayDeque(result.toList())
        }

        fun count(method: String) = calls.count { it.first == method }
        fun last(method: String) = calls.last { it.first == method }.second

        override suspend fun request(method: String, params: JsonObject): JsonObject {
            calls += method to params
            rpcErrors.remove(method)?.let { throw it }
            val queue = results[method] ?: return JsonObject(emptyMap())
            return if (queue.size > 1) queue.removeFirst() else queue.first()
        }

        override suspend fun requestSlow(method: String, params: JsonObject, timeoutMs: Long): JsonObject {
            timeouts[method] = timeoutMs
            return request(method, params)
        }

        override fun respond(id: String, result: JsonObject) = true
        override fun respondError(id: String, code: Int, message: String) = true
    }

    private class Backend(wire10: Boolean) : ChatBackend {
        override val transport = Transport(wire10)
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

    /**
     * A catalog as Hermes lists these commands: `/compact` is an alias of `/compress` and `/fork` one of `/branch`
     * (`canon`); `/new` and its alias `/reset` are commands the app owns, known but never offered.
     */
    private val catalogJson = """{"pairs":[["/goal","Set a standing goal"],["/model","Switch model"],["/compress","Compress the context"],
        ["/branch","Branch the session"],["/new","New session"]],
        "canon":{"/goal":"/goal","/model":"/model","/compress":"/compress","/compact":"/compress","/branch":"/branch","/fork":"/branch",
        "/new":"/new","/reset":"/new"}}"""

    private fun backend(wire10: Boolean, setup: Transport.() -> Unit = {}) = Backend(wire10).apply {
        transport.on("session.create", obj("""{"session_id":"$live","stored_session_id":"$stored","info":{"model":"m-1"},"messages":[]}"""))
        transport.on("commands.catalog", obj(catalogJson))
        transport.on("session.history", obj("""{"messages":[]}"""))
        transport.setup()
    }

    private fun vm(b: Backend) =
        ChatViewModel(b, null, dispatcher = dispatcher, io = dispatcher, flair = { "flair" }).also { created += it }

    /** Opens a new chat on [b], types [text] (which reads the catalog) and sends it. */
    private fun TestScope.typed(b: Backend, text: String): ChatViewModel {
        val vm = vm(b)
        advanceUntilIdle()
        vm.setInput(text)
        advanceUntilIdle()
        assertTrue("the catalog is loaded before the send", vm.state.value.commands != null)
        vm.send()
        advanceUntilIdle()
        return vm
    }

    private fun note(vm: ChatViewModel) = vm.state.value.chat.items.single() as ChatItem.CommandNote

    /** What went to the server: one `slash.exec` of this session carrying the command as typed, under [deadline]. */
    private fun assertRanOnServer(b: Backend, command: String, deadline: Long) {
        assertEquals(1, b.transport.count("slash.exec"))
        val exec = b.transport.last("slash.exec")
        assertEquals(live, exec["session_id"]!!.jsonPrimitive.content)
        assertEquals(command, exec["command"]!!.jsonPrimitive.content)
        assertEquals(deadline, b.transport.timeouts["slash.exec"])
        assertEquals("nothing went to the model", 0, b.transport.count("prompt.submit"))
    }

    /** None of the app's own actions ran: no model picker, no Compact, no Branch, no model switch. */
    private fun assertNothingRanLocally(b: Backend, vm: ChatViewModel) {
        val s = vm.state.value
        assertNull("the model picker is not opened", s.menu)
        assertFalse("Compact is not running", s.compacting)
        assertFalse("Branch is not running", s.branching)
        assertEquals("not the app's Compact", 0, b.transport.count("session.compress"))
        assertEquals("not the app's Branch", 0, b.transport.count("session.branch"))
        assertEquals("no model switch", 0, b.transport.count("config.set"))
        assertTrue(b.toasts.isEmpty())
        assertEquals("the composer is cleared", "", s.input)
    }

    // ---- bare /model ---------------------------------------------------------------------------------------

    @Test
    fun aBareModelTypedOnHermes023RunsOnTheServerAndShowsItsOutput() = runTest(dispatcher) {
        val b = backend(wire10 = false) { on("slash.exec", obj("""{"output":"Current model: m-1"}""")) }
        val vm = typed(b, "/model")

        assertRanOnServer(b, "/model", GatewaySession.SLASH_TIMEOUT_MS)
        assertNothingRanLocally(b, vm)
        assertEquals("/model", note(vm).command)
        assertEquals("Current model: m-1", note(vm).output)
        assertFalse(note(vm).failed)
    }

    /** Nothing went to Hermes as a command and no command note was left: the app's own control ran (D15). */
    private fun assertNothingRanOnServer(b: Backend, vm: ChatViewModel) {
        assertEquals(0, b.transport.count("slash.exec"))
        assertEquals(0, b.transport.count("command.dispatch"))
        assertEquals("nothing went to the model", 0, b.transport.count("prompt.submit"))
        assertTrue("no command note", vm.state.value.chat.items.none { it is ChatItem.CommandNote })
        assertEquals("the composer is cleared", "", vm.state.value.input)
    }

    @Test
    fun aBareModelTypedOnHermes10OpensTheModelPickerInsteadOfAskingTheServer() = runTest(dispatcher) {
        val b = backend(wire10 = true) { on("slash.exec", obj("""{"output":"Current model: m-1"}""")) }
        val vm = typed(b, "/model")

        assertNothingRanOnServer(b, vm)
        assertEquals("the model picker opens", ChatMenu.Model, vm.state.value.menu)
        assertEquals("no model switch yet", 0, b.transport.count("config.set"))
        assertTrue(b.toasts.isEmpty())
    }

    @Test
    fun aBareModelOnHermes10NeverReachesTheGatewaysRefusal() = runTest(dispatcher) {
        val b = backend(wire10 = true) { rpcErrors["slash.exec"] = RpcException(4001, "unsupported_command") }
        val vm = typed(b, "/model")

        assertNothingRanOnServer(b, vm)
        assertEquals(ChatMenu.Model, vm.state.value.menu)
        assertTrue("no refusal is shown", b.toasts.isEmpty())
    }

    @Test
    fun aModelWithAnArgumentRunsOnTheServerOnBothWires() = runTest(dispatcher) {
        for (wire10 in listOf(false, true)) {
            val b = backend(wire10) { on("slash.exec", obj("""{"output":"Switched to m-2"}""")) }
            val vm = typed(b, "/model m-2 --provider p")

            assertRanOnServer(b, "/model m-2 --provider p", GatewaySession.SLASH_TIMEOUT_MS)
            assertNothingRanLocally(b, vm)
            assertEquals("wire10=$wire10", "Switched to m-2", note(vm).output)
        }
    }

    // ---- /compact --------------------------------------------------------------------------------------------

    @Test
    fun aCompactTypedOnHermes023RunsOnTheServerUnderTheCompressDeadlineAndReadsTheChatAgain() = runTest(dispatcher) {
        val b = backend(wire10 = false) { on("slash.exec", obj("""{"output":"Compressed: 12 messages into 1"}""")) }
        val vm = typed(b, "/compact")

        assertRanOnServer(b, "/compact", GatewaySession.COMPRESS_TIMEOUT_MS)
        assertNothingRanLocally(b, vm)
        assertEquals("a transcript-rewriting command reads the history again", 1, b.transport.count("session.history"))
        assertEquals(live, b.transport.last("session.history")["session_id"]!!.jsonPrimitive.content)
        assertEquals("the note survives the reload", "/compact", note(vm).command)
        assertEquals("Compressed: 12 messages into 1", note(vm).output)
    }

    @Test
    fun aCompactTypedOnHermes10RunsTheAppsCompact() = runTest(dispatcher) {
        val b = backend(wire10 = true) {
            on("session.compress", obj("""{"status":"compressed","summary":{"headline":"Compressed 12 → 1 messages"}}"""))
        }
        val vm = typed(b, "/compact")

        assertNothingRanOnServer(b, vm)
        assertEquals(1, b.transport.count("session.compress"))
        assertEquals(live, b.transport.last("session.compress")["session_id"]!!.jsonPrimitive.content)
        assertFalse("Compact has finished", vm.state.value.compacting)
        assertEquals(listOf("Compressed 12 → 1 messages"), b.toasts)
    }

    @Test
    fun aCompactOnHermes10ThatFailsSaysSoAsTheAppsCompactDoes() = runTest(dispatcher) {
        val b = backend(wire10 = true) { rpcErrors["session.compress"] = RpcException(4001, "unsupported_command") }
        val vm = typed(b, "/compact")

        assertNothingRanOnServer(b, vm)
        assertEquals(1, b.transport.count("session.compress"))
        assertFalse(vm.state.value.compacting)
        assertEquals(1, b.toasts.size)
        assertTrue(b.toasts.single(), b.toasts.single().startsWith("Couldn’t compact the context"))
    }

    // ---- /fork -----------------------------------------------------------------------------------------------

    @Test
    fun aForkTypedOnHermes023RunsOnTheServerAndShowsItsOutput() = runTest(dispatcher) {
        val b = backend(wire10 = false) { on("slash.exec", obj("""{"output":"Branched into a new session"}""")) }
        val vm = typed(b, "/fork")

        assertRanOnServer(b, "/fork", GatewaySession.SLASH_TIMEOUT_MS)
        assertNothingRanLocally(b, vm)
        assertEquals("/fork does not rewrite this chat's transcript", 0, b.transport.count("session.history"))
        assertEquals("/fork", note(vm).command)
        assertEquals("Branched into a new session", note(vm).output)
    }

    @Test
    fun aForkTypedOnHermes10OnAnEmptyChatSaysThereIsNothingToBranchFrom() = runTest(dispatcher) {
        val b = backend(wire10 = true) { rpcErrors["slash.exec"] = RpcException(4001, "unsupported_command") }
        val vm = typed(b, "/fork")

        assertNothingRanOnServer(b, vm)
        assertEquals("the app's Branch has nothing to branch from", 0, b.transport.count("session.branch"))
        assertFalse(vm.state.value.branching)
        assertEquals(listOf("Nothing to branch from yet"), b.toasts)
    }

    // ---- every other command, and the ones the app owns --------------------------------------------------------

    @Test
    fun anotherKnownCommandRunsOnTheServerOnBothWires() = runTest(dispatcher) {
        for (wire10 in listOf(false, true)) {
            val b = backend(wire10) { on("slash.exec", obj("""{"output":"No active goal."}""")) }
            val vm = typed(b, "/goal status")

            assertRanOnServer(b, "/goal status", GatewaySession.SLASH_TIMEOUT_MS)
            assertNothingRanLocally(b, vm)
            assertEquals("wire10=$wire10", "/goal status", note(vm).command)
            assertEquals("wire10=$wire10", "No active goal.", note(vm).output)
            assertFalse(note(vm).pending)
        }
    }

    @Test
    fun aCommandTheAppOwnsIsAnsweredWithAToastAndStaysInTheComposerOnBothWires() = runTest(dispatcher) {
        for (wire10 in listOf(false, true)) {
            for (command in listOf("/new", "/reset")) {
                val b = backend(wire10)
                val vm = typed(b, command)

                assertEquals("wire10=$wire10 $command", listOf("$command works from the app’s own menus"), b.toasts)
                assertEquals(0, b.transport.count("slash.exec"))
                assertEquals(0, b.transport.count("command.dispatch"))
                assertEquals(0, b.transport.count("prompt.submit"))
                assertEquals("the text stays in the composer", command, vm.state.value.input)
                assertTrue("no command note", vm.state.value.chat.items.none { it is ChatItem.CommandNote })
            }
        }
    }
}
