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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

/**
 * T2: Hermes 1.0 refuses a `prompt.submit` whose staged image its cache no longer holds with a bare `invalid_params`.
 * The failed bubble's caption then says the image expired and to attach it again; Retry submits nothing, puts the text
 * and the attachments still valid back in the composer and says to attach the file again; Dismiss does the same
 * without the toast; and the caption survives a rebuilt transcript. An `invalid_params` on a send without a staged
 * file stays an ordinary refusal.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelExpiredAttachmentTest {
    private val live = "d4fb0dea"
    private val stored = "20261020_010916_48c967"

    private fun obj(s: String): JsonObject = HermesJson.parseToJsonElement(s).jsonObject

    private class Transport : RpcTransport {
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val results = mutableMapOf<String, JsonObject>()

        /** One-shot: the next call to the method fails with this server error. */
        val refuseNext = mutableMapOf<String, RpcException>()

        fun count(method: String) = calls.count { it.first == method }

        override suspend fun request(method: String, params: JsonObject): JsonObject {
            calls += method to params
            refuseNext.remove(method)?.let { throw it }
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

    private class FakeFile(private val name: String, private val mime: String, private val bytes: ByteArray) : PickedFile {
        override fun describe() = FileInfo(name, mime, bytes.size.toLong())
        override fun open() = java.io.ByteArrayInputStream(bytes)
    }

    private val png = FakeFile("shot.png", "image/png", byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3))
    private val notes = FakeFile("notes.txt", "text/plain", "line one\n".toByteArray())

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

    private fun backend() = Backend().apply {
        transport.results["session.create"] = obj("""{"session_id":"$live","stored_session_id":"$stored","info":{"model":"m-1"},"messages":[]}""")
        transport.results["image.attach_bytes"] = obj("""{"attached":true,"path":"/h/images/upload_1.png","count":1,"width":1,"height":1}""")
        transport.results["file.attach"] = obj(
            """{"attached":true,"name":"notes.txt","path":"/w/attachments/notes.txt","ref_path":"attachments/notes.txt","ref_text":"@file:attachments/notes.txt","uploaded":true}""",
        )
        transport.results["prompt.submit"] = obj("""{"status":"streaming","user_row_id":7}""")
        transport.results["session.events.since"] = obj("""{"events":[],"latest_seq":0,"truncated":false,"open_requests":[]}""")
    }

    private fun vm(b: Backend) =
        ChatViewModel(b, null, dispatcher = dispatcher, io = dispatcher, flair = { "flair" }).also { created += it }

    private fun users(vm: ChatViewModel) = vm.state.value.chat.items.filterIsInstance<ChatItem.UserMessage>()

    /** Hermes 1.0's refusal of a staged file that is gone: the bare reason, no field, no detail. */
    private val expiredRefusal = RpcException(4001, "invalid_params", HermesJson.parseToJsonElement("""{"reason":"invalid_params"}"""))

    /** Attaches [files], types "look" and sends; Hermes refuses the submit with [refusal]. */
    private fun TestScope.sendRefused(b: Backend, vm: ChatViewModel, refusal: RpcException, vararg files: PickedFile) {
        vm.attach(files.toList())
        advanceUntilIdle()
        assertEquals(files.size, vm.state.value.attachments.count { it.status == AttachmentStatus.Ready })
        b.transport.refuseNext["prompt.submit"] = refusal
        vm.setInput("look")
        vm.send()
        advanceUntilIdle()
        assertTrue(users(vm).single().failed)
    }

    @Test
    fun anExpiredImageIsNamedOnTheFailedBubbleAndRetrySubmitsNothing() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        sendRefused(b, vm, expiredRefusal, png, notes)

        val bubble = users(vm).single()
        assertEquals(listOf("shot.png expired. Attach it again.", "notes.txt"), bubble.attachments)

        vm.retrySend(bubble.id)
        advanceUntilIdle()

        assertEquals("nothing was submitted again", 1, b.transport.count("prompt.submit"))
        assertEquals("Attach the file again, then send", b.toasts.last())
        assertTrue("the bubble went back to the composer", users(vm).isEmpty())
    }

    @Test
    fun retryAndDismissPutTheTextAndOnlyTheValidAttachmentsBackInTheComposer() = runTest(dispatcher) {
        for (retry in listOf(true, false)) {
            val b = backend()
            val vm = vm(b)
            advanceUntilIdle()
            sendRefused(b, vm, expiredRefusal, png, notes)
            val id = users(vm).single().id

            if (retry) vm.retrySend(id) else vm.dismissFailed(id)
            advanceUntilIdle()

            val s = vm.state.value
            assertEquals("look", s.input)
            assertEquals(listOf("notes.txt"), s.attachments.map { it.name })
            assertEquals(AttachmentStatus.Ready, s.attachments.single().status)
            assertEquals(
                "the expired image no longer rides along with the next turn",
                "/h/images/upload_1.png", b.transport.calls.last { it.first == "image.detach" }.second["path"]!!.jsonPrimitive.content,
            )
            assertEquals(1, b.transport.count("prompt.submit"))
        }
    }

    @Test
    fun anInvalidParamsOnASendWithoutAStagedFileIsAnOrdinaryRefusal() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        sendRefused(b, vm, expiredRefusal, notes)

        val bubble = users(vm).single()
        assertEquals(listOf("notes.txt"), bubble.attachments)
        assertTrue(b.toasts.contains("Message not sent: invalid_params"))

        vm.retrySend(bubble.id)
        advanceUntilIdle()
        assertEquals("Retry submits it again", 2, b.transport.count("prompt.submit"))
        assertFalse(users(vm).single().failed)
    }

    @Test
    fun anInvalidParamsThatNamesAFieldIsAnOrdinaryRefusalEvenWithAStagedImage() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        val named = RpcException(4001, "invalid_params", HermesJson.parseToJsonElement("""{"reason":"invalid_params","field":"text"}"""))
        sendRefused(b, vm, named, png)

        assertEquals(listOf("shot.png"), users(vm).single().attachments)
        vm.retrySend(users(vm).single().id)
        advanceUntilIdle()
        assertEquals(2, b.transport.count("prompt.submit"))
    }

    @Test
    fun theExpiredCaptionSurvivesARebuiltTranscript() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        sendRefused(b, vm, expiredRefusal, png, notes)

        // The socket drops; the resume answers a new live id, so the transcript is rebuilt from history.
        b.transport.results["session.resume"] = obj("""{"session_id":"beef0001","stored_session_id":"$stored","running":false,"messages":[]}""")
        b.connection.value = ConnectionState.Reconnecting
        advanceUntilIdle()
        b.connection.value = ConnectionState.Connected
        advanceUntilIdle()
        assertEquals("beef0001", vm.state.value.chat.liveSessionId)

        val bubble = users(vm).single()
        assertTrue(bubble.failed)
        assertEquals(listOf("shot.png expired. Attach it again.", "notes.txt"), bubble.attachments)
        vm.retrySend(bubble.id)
        advanceUntilIdle()
        assertEquals(1, b.transport.count("prompt.submit"))
        assertEquals("Attach the file again, then send", b.toasts.last())
    }
}
