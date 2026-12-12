package app.tsukaima.data.gateway

import app.tsukaima.data.api.HermesJson
import app.tsukaima.data.gateway.SessionWatchEffect.CancelRun
import app.tsukaima.data.gateway.SessionWatchEffect.Offer
import app.tsukaima.data.gateway.SessionWatchEffect.ReportEnd
import app.tsukaima.data.gateway.SessionWatchEffect.Resume
import app.tsukaima.data.gateway.SessionWatchEvent.Connected
import app.tsukaima.data.gateway.SessionWatchEvent.Held
import app.tsukaima.data.gateway.SessionWatchEvent.Lost
import app.tsukaima.data.gateway.SessionWatchEvent.Refused
import app.tsukaima.data.gateway.SessionWatchEvent.Released
import app.tsukaima.data.gateway.SessionWatchEvent.Resumed
import app.tsukaima.data.gateway.SessionWatchEvent.SignedOut
import app.tsukaima.data.gateway.SessionWatchEvent.TurnEnded
import app.tsukaima.data.gateway.SessionWatchEvent.TurnSeen
import app.tsukaima.data.gateway.SessionWatchState.Attached
import app.tsukaima.data.gateway.SessionWatchState.Away
import app.tsukaima.domain.Row
import app.tsukaima.domain.assertCovers
import app.tsukaima.domain.assertTable
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

/** Pins the transition table in [SessionWatch]'s KDoc, row for row, and the holder's regressions for left chats. */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionWatchTest {
    private val prompt = Frame.ServerRequest("prompt-p", "approval", JsonObject(emptyMap()))

    private val rows: List<Row<SessionWatchState, SessionWatchEvent, SessionWatchEffect>> = listOf(
        // any --TurnSeen(id)--> same, id newest, oldest dropped past CAPACITY
        Row(Away(listOf("a", "b")), TurnSeen("a"), Away(listOf("b", "a"))),
        Row(Attached(listOf("a"), emptyMap(), 1), TurnSeen("b"), Attached(listOf("a", "b"), emptyMap(), 1)),
        Row(Away((1..16).map { "s$it" }), TurnSeen("new"), Away((2..16).map { "s$it" } + "new")),
        // any --TurnEnded(id)--> same, id dropped
        Row(Away(listOf("a", "b")), TurnEnded("a"), Away(listOf("b"))),
        Row(Attached(listOf("a"), emptyMap(), 1), TurnEnded("a"), Attached(emptyList(), emptyMap(), 1)),
        // any --Held(id)--> same, held[id] + 1
        Row(Away(held = mapOf("a" to 1)), Held("a"), Away(held = mapOf("a" to 2))),
        Row(Attached(emptyList(), emptyMap(), 1), Held("a"), Attached(emptyList(), mapOf("a" to 1), 1)),
        // any --Released(id), held--> same, held[id] - 1
        Row(Away(held = mapOf("a" to 2)), Released("a"), Away(held = mapOf("a" to 1))),
        Row(Attached(emptyList(), mapOf("a" to 1), 1), Released("a"), Attached(emptyList(), emptyMap(), 1)),
        // any --Connected(gen, canonical)--> Attached(gen) [Resume(watched not held, gen)] (no Resume when none)
        Row(Away(listOf("a", "b"), mapOf("b" to 1)), Connected(2, true), Attached(listOf("a", "b"), mapOf("b" to 1), 2), listOf(Resume(listOf("a"), 2))),
        Row(Attached(listOf("a"), emptyMap(), 1), Connected(2, true), Attached(listOf("a"), emptyMap(), 2), listOf(Resume(listOf("a"), 2))),
        Row(Away(listOf("b"), mapOf("b" to 1)), Connected(2, true), Attached(listOf("b"), mapOf("b" to 1), 2)),
        // any --Connected(not canonical)--> Away
        Row(Away(listOf("a")), Connected(2, false), Away(listOf("a"))),
        Row(Attached(listOf("a"), emptyMap(), 1), Connected(2, false), Away(listOf("a"))),
        // Attached --Lost--> Away [CancelRun]
        Row(Attached(listOf("a"), mapOf("b" to 1), 1), Lost, Away(listOf("a"), mapOf("b" to 1)), listOf(CancelRun)),
        // Attached(gen) --Resumed(asked watched, gen, live)--> asked re-keyed to sessionId [Offer(each open)]
        Row(Attached(listOf("a", "b"), emptyMap(), 1), Resumed("a", 1, "a", true, listOf(prompt)), Attached(listOf("a", "b"), emptyMap(), 1), listOf(Offer(prompt))),
        Row(Attached(listOf("a", "b"), emptyMap(), 1), Resumed("a", 1, "tip", true, emptyList()), Attached(listOf("tip", "b"), emptyMap(), 1)),
        // Attached(gen) --Resumed(asked watched, gen, not live)--> asked dropped [ReportEnd(sessionId)]
        Row(Attached(listOf("a", "b"), emptyMap(), 1), Resumed("a", 1, "a", false, emptyList()), Attached(listOf("b"), emptyMap(), 1), listOf(ReportEnd("a"))),
        // Attached(gen) --Refused(asked, gen)--> asked dropped
        Row(Attached(listOf("a", "b"), emptyMap(), 1), Refused("a", 1), Attached(listOf("b"), emptyMap(), 1)),
        // any --SignedOut--> Away(nothing watched, held kept) [CancelRun]
        Row(Attached(listOf("a"), mapOf("b" to 1), 1), SignedOut, Away(held = mapOf("b" to 1)), listOf(CancelRun)),
        Row(Away(listOf("a")), SignedOut, Away(), listOf(CancelRun)),
        // Refused: TurnSeen/TurnEnded/Held/Released with a blank id; Released not held; Lost in Away; Resumed or
        // Refused in Away, of another generation, or of an id no longer watched.
        Row(Away(listOf("a")), TurnSeen(""), Away(listOf("a"))),
        Row(Away(listOf("a")), TurnEnded(""), Away(listOf("a"))),
        Row(Away(), Held(""), Away()),
        Row(Away(), Released("a"), Away()),
        Row(Attached(listOf("a"), emptyMap(), 1), Released("a"), Attached(listOf("a"), emptyMap(), 1)),
        Row(Away(listOf("a")), Lost, Away(listOf("a"))),
        Row(Away(listOf("a")), Resumed("a", 1, "a", false, emptyList()), Away(listOf("a"))),
        Row(Away(listOf("a")), Refused("a", 1), Away(listOf("a"))),
        Row(Attached(listOf("a"), emptyMap(), 2), Resumed("a", 1, "a", false, listOf(prompt)), Attached(listOf("a"), emptyMap(), 2)),
        Row(Attached(listOf("a"), emptyMap(), 2), Refused("a", 1), Attached(listOf("a"), emptyMap(), 2)),
        Row(Attached(listOf("b"), emptyMap(), 1), Resumed("a", 1, "a", false, emptyList()), Attached(listOf("b"), emptyMap(), 1)),
        Row(Attached(listOf("b"), emptyMap(), 1), Refused("a", 1), Attached(listOf("b"), emptyMap(), 1)),
    )

    @Test
    fun everyRowOfTheTableHolds() = assertTable(SessionWatch::next, rows)

    @Test
    fun everyStateAndEventHasARow() {
        val states = listOf<SessionWatchState>(Away(), Attached(emptyList(), emptyMap(), 1)).onEach {
            when (it) { is Away, is Attached -> Unit } // a new state must get rows
        }
        val events = listOf(TurnSeen("a"), TurnEnded("a"), Held("a"), Released("a"), Connected(1, true), Lost, Resumed("a", 1, "a", true, emptyList()), Refused("a", 1), SignedOut)
        assertCovers(states, events, rows, stateKind = { it::class }, eventKind = { it::class })
    }

    // ---- the holder ------------------------------------------------------------------------------------------------

    private val events = MutableSharedFlow<Frame.Event>(extraBufferCapacity = 64)
    private val requests = MutableSharedFlow<Frame.ServerRequest>(extraBufferCapacity = 64)
    private val connection = MutableStateFlow(ConnectionState.Connected)
    private var canonical = true
    private val resumed = mutableListOf<String>()
    private val offered = mutableListOf<Frame.ServerRequest>()
    private val ended = mutableListOf<Frame.Event>()

    /** What the next quiet resumes answer, by session id; a throwable is thrown. Default: still running. */
    private val answers = mutableMapOf<String, Any>()

    private fun TestScope.watcher() = SessionWatcher(
        scope = backgroundScope,
        events = events,
        serverRequests = requests,
        connection = connection,
        canonical = { canonical },
        resumeQuiet = { id ->
            resumed += id
            when (val a = answers[id]) {
                is Throwable -> throw a
                is JsonObject -> a
                else -> snapshot(id, running = true)
            }
        },
        offer = { offered += it },
        reportEnd = { ended += it },
    ).also { it.start(); runCurrent() }

    private fun snapshot(id: String, running: Boolean, pending: String = "[]", open: String = "[]") =
        HermesJson.parseToJsonElement("""{"session_id":"$id","running":$running,"pending":$pending,"open_requests":$open}""").jsonObject

    private fun event(type: String, id: String) = Frame.Event(type, id, null, JsonObject(emptyMap()))

    /** The socket drops and a new one says `gateway.ready`. */
    private fun TestScope.reconnect() {
        connection.value = ConnectionState.Reconnecting
        runCurrent()
        connection.value = ConnectionState.Connected
        events.tryEmit(event("gateway.ready", ""))
        runCurrent()
    }

    @Test
    fun aLeftChatIsResumedOncePerReconnect() = runTest {
        watcher()
        events.tryEmit(event("message.start", "s1"))
        runCurrent()
        reconnect()
        assertEquals(listOf("s1"), resumed)
        reconnect()
        assertEquals(listOf("s1", "s1"), resumed)
    }

    @Test
    fun aHeldChatIsSkipped() = runTest {
        val w = watcher()
        events.tryEmit(event("tool.start", "s1"))
        w.hold("s1")
        runCurrent()
        reconnect()
        assertEquals(emptyList<String>(), resumed)
    }

    @Test
    fun aReleasedChatIsWatchedAgain() = runTest {
        val w = watcher()
        w.hold("s1")
        events.tryEmit(event("message.start", "s1"))
        runCurrent()
        w.release("s1")
        reconnect()
        assertEquals(listOf("s1"), resumed)
    }

    @Test
    fun aTurnEndDropsTheId() = runTest {
        watcher()
        events.tryEmit(event("message.start", "s1"))
        events.tryEmit(event("message.start", "s2"))
        events.tryEmit(event("message.complete", "s1"))
        events.tryEmit(event("error", "s2"))
        runCurrent()
        reconnect()
        assertEquals(emptyList<String>(), resumed)
    }

    @Test
    fun aSessionAPromptWasSeenOnIsWatched() = runTest {
        watcher()
        requests.tryEmit(Frame.ServerRequest("prompt-p", "approval", HermesJson.parseToJsonElement("""{"session_id":"s1"}""").jsonObject))
        runCurrent()
        reconnect()
        assertEquals(listOf("s1"), resumed)
    }

    @Test
    fun anOpenPromptIsOfferedOncePerResume() = runTest {
        watcher()
        events.tryEmit(event("message.start", "s1"))
        answers["s1"] = snapshot("s1", running = true, open = """[{"id":"prompt-p","method":"approval","params":{"command":"ls"}}]""")
        runCurrent()
        reconnect()
        val expected = Frame.ServerRequest("prompt-p", "approval", HermesJson.parseToJsonElement("""{"command":"ls","session_id":"s1"}""").jsonObject)
        assertEquals(listOf(expected), offered)
    }

    @Test
    fun aTurnThatEndedWhileAwayIsReportedOnce() = runTest {
        watcher()
        events.tryEmit(event("message.start", "s1"))
        answers["s1"] = snapshot("s1", running = false)
        runCurrent()
        reconnect()
        reconnect()
        assertEquals(listOf("s1"), resumed)
        assertEquals(listOf(event("message.complete", "s1")), ended)
    }

    @Test
    fun aTurnWithQueuedInputStaysWatched() = runTest {
        watcher()
        events.tryEmit(event("message.start", "s1"))
        answers["s1"] = snapshot("s1", running = false, pending = """[{"admission_id":"a"}]""")
        runCurrent()
        reconnect()
        reconnect()
        assertEquals(listOf("s1", "s1"), resumed)
        assertEquals(emptyList<Frame.Event>(), ended)
    }

    @Test
    fun anRpcExceptionDropsTheId() = runTest {
        watcher()
        events.tryEmit(event("message.start", "s1"))
        answers["s1"] = RpcException(4001, "not_found")
        runCurrent()
        reconnect()
        reconnect()
        assertEquals(listOf("s1"), resumed)
    }

    @Test
    fun aDropOrTimeoutKeepsTheIdForTheNextConnection() = runTest {
        watcher()
        events.tryEmit(event("message.start", "s1"))
        answers["s1"] = IOException("timed out")
        runCurrent()
        reconnect()
        reconnect()
        assertEquals(listOf("s1", "s1"), resumed)
    }

    @Test
    fun aSignOutForgetsTheWatchedSessions() = runTest {
        val w = watcher()
        events.tryEmit(event("message.start", "s1"))
        runCurrent()
        w.signedOut()
        reconnect()
        assertEquals(emptyList<String>(), resumed)
    }

    @Test
    fun hermes023SendsNothing() = runTest {
        canonical = false
        watcher()
        events.tryEmit(event("message.start", "s1"))
        answers["s1"] = snapshot("s1", running = false)
        runCurrent()
        reconnect()
        assertEquals(emptyList<String>(), resumed)
        assertEquals(emptyList<Frame.ServerRequest>(), offered)
        assertEquals(emptyList<Frame.Event>(), ended)
    }
}
