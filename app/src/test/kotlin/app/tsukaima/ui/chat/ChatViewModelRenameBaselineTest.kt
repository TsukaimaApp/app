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
import app.tsukaima.domain.voice.FakeSpeechInput
import app.tsukaima.domain.voice.FakeSpeechOutput
import app.tsukaima.domain.voice.VoiceLanguage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

/**
 * Baseline for [ChatViewModel.rename] as it behaves today, pinned before the ChatViewModel group (sm-b43, in the
 * sm-w26 work item) changes it.
 *
 * A rename is optimistic: the trimmed title shows at once and the Rename dialog closes, then it is sent on two legs,
 * the gateway (`session.title` on the live session) and REST (`renameSession` on the stored id). One leg that takes
 * is enough; only when both fail does the title go back to what it was when this rename started, with the toast
 * "Couldn’t rename the chat". A blank title only closes the dialog.
 *
 * sm-b43: that rollback is unconditional. When a first rename fails after a later one already took, the title goes
 * back to the one from before the first rename, over the later title the server now holds.
 * [aFailedRenameThatEndsAfterALaterRenameTookRollsBackOverIt] pins that bug as it is; the sm-b43 fix (roll back
 * only while the title on screen is still this rename's) is expected to flip that test to keep the later title.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelRenameBaselineTest {
    private val live = "5e55a011"
    private val stored = "20261212_120000_def456"

    private fun obj(s: String): JsonObject = HermesJson.parseToJsonElement(s).jsonObject

    /**
     * Canned results per method; a `session.title` whose title is in [refuseTitles] is refused by the server, and the
     * next call to a method in [gateNext] waits for its gate first (so a call can be held in flight).
     */
    private class Transport : RpcTransport {
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val results = mutableMapOf<String, JsonObject>()
        val gateNext = mutableMapOf<String, CompletableDeferred<Unit>>()
        val refuseTitles = mutableSetOf<String>()

        /** `session.title` drops with the socket instead of being refused. */
        var dropTitles = false

        fun titles() = calls.filter { it.first == "session.title" }.map { it.second }

        override suspend fun request(method: String, params: JsonObject): JsonObject {
            calls += method to params
            gateNext.remove(method)?.await()
            if (method == "session.title") {
                if (dropTitles) throw GatewayClosedException()
                val title = params["title"]?.jsonPrimitive?.content
                if (title != null && title in refuseTitles) throw RpcException(4001, "invalid_params")
            }
            return results[method] ?: JsonObject(emptyMap())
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

        /** Every REST rename, as "<id> <title>". */
        val renames = mutableListOf<String>()

        /** Titles the REST rename fails for. */
        val restRefuses = mutableSetOf<String>()
        override suspend fun renameSession(id: String, title: String): Result<Unit> {
            renames += "$id $title"
            return if (title in restRefuses) Result.failure(java.io.IOException("HTTP 500")) else Result.success(Unit)
        }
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

    /** A new chat whose session Hermes already titled "Old name" (the create's `info`). */
    private fun backend() = Backend().apply {
        transport.results["session.create"] =
            obj("""{"session_id":"$live","stored_session_id":"$stored","info":{"model":"m-1","title":"Old name"},"messages":[]}""")
    }

    private fun vm(b: Backend) =
        ChatViewModel(b, null, dispatcher = dispatcher, io = dispatcher, flair = { "flair" }).also { created += it }

    private fun title(vm: ChatViewModel) = vm.state.value.chat.title

    private val failed = "Couldn’t rename the chat"

    @Test
    fun aRenameShowsTheTrimmedTitleAtOnceClosesTheDialogAndSendsItOnBothLegs() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        assertEquals("Old name", title(vm))
        vm.showDialog(ChatDialog.Rename)

        vm.rename("  Kernel check  ")
        assertEquals("optimistic: shown before either leg answers", "Kernel check", title(vm))
        assertNull(vm.state.value.dialog)
        advanceUntilIdle()

        val sent = b.transport.titles().single()
        assertEquals(live, sent["session_id"]!!.jsonPrimitive.content)
        assertEquals("Kernel check", sent["title"]!!.jsonPrimitive.content)
        assertEquals(listOf("$stored Kernel check"), b.renames)
        assertEquals("Kernel check", title(vm))
        assertTrue(b.toasts.isEmpty())
    }

    @Test
    fun aBlankRenameOnlyClosesTheDialog() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        vm.showDialog(ChatDialog.Rename)

        vm.rename("   ")
        advanceUntilIdle()

        assertNull(vm.state.value.dialog)
        assertEquals("Old name", title(vm))
        assertTrue(b.transport.titles().isEmpty())
        assertTrue(b.renames.isEmpty())
        assertTrue(b.toasts.isEmpty())
    }

    @Test
    fun aRenameTheGatewayRefusesButRestTakesKeepsTheNewTitleWithoutAToast() = runTest(dispatcher) {
        val b = backend().apply { transport.refuseTitles += "Kernel check" }
        val vm = vm(b)
        advanceUntilIdle()

        vm.rename("Kernel check")
        advanceUntilIdle()

        assertEquals(1, b.transport.titles().size)
        assertEquals(listOf("$stored Kernel check"), b.renames)
        assertEquals("Kernel check", title(vm))
        assertTrue("the gateway leg fails silently", b.toasts.isEmpty())
    }

    @Test
    fun aRenameRestRefusesButTheGatewayTakesKeepsTheNewTitleWithoutAToast() = runTest(dispatcher) {
        val b = backend().apply { restRefuses += "Kernel check" }
        val vm = vm(b)
        advanceUntilIdle()

        vm.rename("Kernel check")
        advanceUntilIdle()

        assertEquals(1, b.transport.titles().size)
        assertEquals(listOf("$stored Kernel check"), b.renames)
        assertEquals("Kernel check", title(vm))
        assertTrue(b.toasts.isEmpty())
    }

    @Test
    fun aRenameBothLegsRefuseGoesBackToThePreviousTitleAndSaysSo() = runTest(dispatcher) {
        val b = backend().apply {
            transport.refuseTitles += "Kernel check"
            restRefuses += "Kernel check"
        }
        val vm = vm(b)
        advanceUntilIdle()

        vm.rename("Kernel check")
        assertEquals("Kernel check", title(vm))
        advanceUntilIdle()

        assertEquals("Old name", title(vm))
        assertEquals(listOf(failed), b.toasts)
    }

    @Test
    fun aRenameWhoseGatewayLegDropsWithTheSocketAndRestRefusesGoesBack() = runTest(dispatcher) {
        val b = backend().apply {
            transport.dropTitles = true
            restRefuses += "Kernel check"
        }
        val vm = vm(b)
        advanceUntilIdle()

        vm.rename("Kernel check")
        advanceUntilIdle()

        assertEquals("Old name", title(vm))
        assertEquals("one toast, not one per leg", listOf(failed), b.toasts)
    }

    @Test
    fun aFailedRenameThatEndsAfterALaterRenameTookRollsBackOverIt() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val b = backend().apply {
            transport.gateNext["session.title"] = gate
            transport.refuseTitles += "First"
            restRefuses += "First"
        }
        val vm = vm(b)
        advanceUntilIdle()

        // The first rename's gateway leg is held in flight.
        vm.rename("First")
        runCurrent()
        assertEquals("First", title(vm))
        assertEquals(1, b.transport.titles().size)

        // A second rename takes on both legs meanwhile.
        vm.rename("Second")
        advanceUntilIdle()
        assertEquals("Second", title(vm))
        assertEquals(listOf("First", "Second"), b.transport.titles().map { it["title"]!!.jsonPrimitive.content })
        assertEquals(listOf("$stored Second"), b.renames)

        // Then the first one fails on both legs.
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf("$stored Second", "$stored First"), b.renames)
        // sm-b43, today: the rollback restores the title from before "First", over "Second", which the server holds.
        assertEquals("Old name", title(vm))
        assertEquals(listOf(failed), b.toasts)
    }
}
