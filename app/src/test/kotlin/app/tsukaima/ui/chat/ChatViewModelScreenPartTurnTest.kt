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
import app.tsukaima.data.gateway.RpcTransport
import app.tsukaima.data.prefs.Settings
import app.tsukaima.domain.voice.FakeSpeechInput
import app.tsukaima.domain.voice.FakeSpeechOutput
import app.tsukaima.domain.voice.SpeechEvent
import app.tsukaima.domain.voice.VoiceLanguage
import app.tsukaima.domain.voice.VoicePhase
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
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

/**
 * A part of the screen circled while the phone voice reads a reply aloud (T3): the sheet cuts the reply off and the
 * part's turn is claimed from the voice ([ChatViewModel.sendScreenPart], [ChatVoice.claimTurn]), so that turn goes to
 * Hermes with `interrupted: true` and the next spoken turn, which follows no barge-in, goes without it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelScreenPartTurnTest {
    private val live = "d4fb0dea"
    private val stored = "20261020_010916_48c967"

    private fun obj(s: String): JsonObject = HermesJson.parseToJsonElement(s).jsonObject

    private class Transport : RpcTransport {
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val results = mutableMapOf<String, JsonObject>()

        fun submits() = calls.filter { it.first == "prompt.submit" }.map { it.second }

        override suspend fun request(method: String, params: JsonObject): JsonObject {
            calls += method to params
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
        override fun toast(text: String) = Unit
        override suspend fun transcribe(wav: ByteArray): Result<TranscriptionDto> = offline()
        val speech = FakeSpeechInput()
        val speaker = FakeSpeechOutput()
        override fun speechInput() = speech
        override fun speechOutput() = speaker
        override fun voiceLanguages() = listOf(VoiceLanguage(null, "System default"))
    }

    private class Png : PickedFile {
        override fun describe() = FileInfo("shot.png", "image/png", 7)
        override fun open() = java.io.ByteArrayInputStream(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3))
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

    private fun backend() = Backend().apply {
        transport.results["session.create"] = obj("""{"session_id":"$live","stored_session_id":"$stored","info":{"model":"m-1"},"messages":[]}""")
        transport.results["image.attach_bytes"] = obj("""{"attached":true,"path":"/h/images/upload_1.png","count":1,"width":1,"height":1}""")
    }

    private fun vm(b: Backend) =
        ChatViewModel(b, null, dispatcher = dispatcher, io = dispatcher, flair = { "flair" }).also { created += it }

    private fun TestScope.reply(b: Backend, seq: Long, text: String) {
        b.events.tryEmit(Frame.Event("message.start", live, seq, JsonObject(emptyMap())))
        b.events.tryEmit(Frame.Event("message.complete", live, seq + 1, obj("""{"text":"$text"}""")))
        advanceUntilIdle()
    }

    private fun JsonObject.interrupted() = this["interrupted"]?.jsonPrimitive?.content

    @Test
    fun aPartCircledWhileAReplyIsSpokenIsSubmittedInterruptedAndTheNextSpokenTurnIsNot() = runTest(dispatcher) {
        val b = backend()
        val vm = vm(b)
        advanceUntilIdle()
        vm.openVoice()
        advanceUntilIdle()
        b.speech.emit(SpeechEvent.Final("tell me a story"))
        advanceUntilIdle()
        reply(b, 1, "Once. Upon. A time.")
        assertEquals(VoicePhase.Speaking, vm.state.value.voice?.phase)

        vm.sendScreenPart(ScreenPicture(Png()), interruptRunning = false)
        advanceUntilIdle()

        val circled = b.transport.submits().last()
        assertEquals("Look at this part of my screen.", circled["text"]!!.jsonPrimitive.content)
        assertEquals("the circled part cut the spoken reply off", "true", circled.interrupted())

        reply(b, 3, "A chart.")
        b.speaker.finishSpeaking()
        advanceUntilIdle()
        assertEquals(VoicePhase.Listening, vm.state.value.voice?.phase)
        b.speech.emit(SpeechEvent.Final("thanks"))
        advanceUntilIdle()

        val next = b.transport.submits().last()
        assertEquals("thanks", next["text"]!!.jsonPrimitive.content)
        assertNull("the barge-in went with the circled part", next.interrupted())
        assertNull(b.transport.submits().first().interrupted())
    }
}
