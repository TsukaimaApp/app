package app.tsukaima.ui.chat

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import app.tsukaima.data.RecentIds
import app.tsukaima.data.gateway.ConnectionState
import app.tsukaima.data.gateway.Frame
import app.tsukaima.data.gateway.GatewaySession
import app.tsukaima.data.gateway.RpcException
import app.tsukaima.data.gateway.RpcTransport
import app.tsukaima.domain.chat.AgentStatus
import app.tsukaima.domain.chat.ChatItem
import app.tsukaima.domain.chat.ChatState
import app.tsukaima.domain.chat.SideKind
import app.tsukaima.domain.chat.SubagentStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * [ChatReconnector] on its own: a resume refused while the socket stays up is tried again (bounded) with the chat
 * kept offline, and a reclaim held during a run still starts the next one once that run is over. A turn live at a
 * loss that the resume finds over is passed on once ([ChatBackend.turnEndedWhileAway]), unless its end came live.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatReconnectorTest {
    /** Answers per method in order, the last one repeating; an exception answer is thrown. Unknown methods get `{}`. */
    private class Transport : RpcTransport {
        val calls = mutableListOf<String>()
        val answers = mutableMapOf<String, ArrayDeque<Any>>()

        /** One-shot: the next call to the method waits for the gate, then answers. */
        val gates = mutableMapOf<String, CompletableDeferred<Unit>>()

        override suspend fun request(method: String, params: JsonObject): JsonObject {
            calls += method
            gates.remove(method)?.await()
            val queue = answers[method] ?: return JsonObject(emptyMap())
            val answer = if (queue.size > 1) queue.removeFirst() else queue.first()
            if (answer is Exception) throw answer
            return answer as JsonObject
        }

        override fun respond(id: String, result: JsonObject) = true
        override fun respondError(id: String, code: Int, message: String) = true
    }

    /** Everything but the connection, toasts, turn ends passed on and the request-id sets is unexpected. */
    private class Backend(override val transport: RpcTransport) : ChatBackend by unexpected() {
        override val connection = MutableStateFlow(ConnectionState.Connected)
        override val answeredRequestIds = mutableSetOf<String>()
        override val closedRequestIds = RecentIds()
        val toasts = mutableListOf<String>()
        val turnEnds = mutableListOf<Frame.Event>()
        override fun toast(text: String) {
            toasts += text
        }
        override fun turnEndedWhileAway(end: Frame.Event) {
            turnEnds += end
        }
    }

    private class Harness(scope: TestScope, initial: ChatState = ChatState(liveSessionId = LIVE, storedSessionId = STORED)) {
        val transport = Transport()
        val backend = Backend(transport)
        val state = MutableStateFlow(ChatUiState(chat = initial))
        val sync = ChatReconnector(GatewaySession(transport), backend, scope.backgroundScope, STORED, { "flair" }, state)
        val chat get() = state.value.chat

        fun resumes() = transport.calls.count { it == "session.resume" }

        fun resumeAnswers(vararg answers: Any) {
            transport.answers["session.resume"] = ArrayDeque(answers.toList())
        }

        fun replayAnswers(vararg answers: Any) {
            transport.answers["session.events.since"] = ArrayDeque(answers.toList())
        }
    }

    /** A turn streaming its reply when the socket dropped. */
    private fun streaming() = ChatState(
        liveSessionId = LIVE,
        storedSessionId = STORED,
        lastSeq = 5,
        status = AgentStatus.Replying,
        items = listOf(ChatItem.UserMessage("u-1", "say hello"), ChatItem.AssistantMessage("a-5", "Hel", streaming = true, reasoning = null)),
    )

    @Test
    fun aResumeRefusedWhileConnectedKeepsTheChatOfflineAndIsTriedAgain() = runTest {
        val h = Harness(this)
        h.resumeAnswers(RpcException(5001, "storage_unavailable"), resumed(LIVE2))
        h.sync.onLost()
        h.sync.reconnect()
        runCurrent()
        assertEquals(1, h.resumes())
        assertEquals("not shown usable while unsubscribed", AgentStatus.Offline, h.chat.status)
        assertTrue(h.backend.toasts.isEmpty())

        advanceTimeBy(1_001)
        assertEquals(2, h.resumes())
        assertEquals(LIVE2, h.chat.liveSessionId)
        assertEquals(AgentStatus.Idle, h.chat.status)
        assertTrue(h.backend.toasts.isEmpty())
    }

    @Test
    fun aLossCancelsTheResumeWaitingToBeTriedAgain() = runTest {
        val h = Harness(this)
        h.resumeAnswers(RpcException(5001, "storage_unavailable"))
        h.sync.onLost()
        h.sync.reconnect()
        runCurrent()
        h.sync.onLost()
        settle()
        assertEquals(1, h.resumes())
        assertEquals(AgentStatus.Offline, h.chat.status)
        assertTrue(h.backend.toasts.isEmpty())
    }

    @Test
    fun aNewReconnectReplacesTheResumeWaitingToBeTriedAgain() = runTest {
        val h = Harness(this)
        h.resumeAnswers(RpcException(5001, "storage_unavailable"), resumed(LIVE))
        h.sync.onLost()
        h.sync.reconnect()
        runCurrent()
        h.sync.reconnect()
        settle()
        assertEquals("the first run's pause never fires", 2, h.resumes())
        assertEquals(AgentStatus.Idle, h.chat.status)
        assertTrue(h.backend.toasts.isEmpty())
    }

    @Test
    fun aResumeThatKeepsFailingGivesUpAfterBoundedRetriesWithOneToast() = runTest {
        val h = Harness(this)
        h.resumeAnswers(RpcException(5001, "storage_unavailable"))
        h.sync.onLost()
        h.sync.reconnect()
        settle()
        assertEquals("the first try and five more", 6, h.resumes())
        assertEquals(AgentStatus.Idle, h.chat.status)
        assertEquals(listOf("Couldn’t resume the chat: storage_unavailable"), h.backend.toasts)
    }

    @Test
    fun aReclaimHeldDuringARunResumesAgainOnceTheRunIsOver() = runTest {
        val h = Harness(this)
        h.resumeAnswers(resumed(LIVE))
        val gate = CompletableDeferred<Unit>()
        h.transport.gates["session.resume"] = gate
        h.sync.onLost()
        h.sync.reconnect()
        runCurrent()
        // The server reaped the orphaned live session while this run resumed it: the event waits in the run's buffer.
        h.sync.onEvent(Frame.Event("session.reclaimed", "", null, obj("""{"session_id":"$LIVE","stored_session_id":"$STORED","reason":"ws_orphan_reap"}""")))
        gate.complete(Unit)
        settle()
        assertEquals(2, h.resumes())
        assertEquals(AgentStatus.Idle, h.chat.status)
    }

    @Test
    fun aTurnEndReplayedAfterALossIsPassedOnOnceWithItsPayload() = runTest {
        val h = Harness(this, streaming())
        h.resumeAnswers(resumed(LIVE, running = true))
        h.replayAnswers(
            obj("""{"events":[{"type":"message.complete","session_id":"$LIVE","seq":6,"payload":{"text":"Hello"}}],"latest_seq":6}"""),
        )
        h.sync.onLost()
        h.sync.reconnect()
        settle()
        assertEquals(AgentStatus.Idle, h.chat.status)
        val end = h.backend.turnEnds.single()
        assertEquals("message.complete", end.type)
        assertEquals(LIVE, end.sessionId)
        assertEquals(obj("""{"text":"Hello"}"""), end.payload)

        // A later loss and resume of the idle chat passes nothing on again.
        h.sync.onLost()
        h.sync.reconnect()
        settle()
        assertEquals(1, h.backend.turnEnds.size)
        assertTrue(h.backend.toasts.isEmpty())
    }

    @Test
    fun aResumeThatOnlySaysTheTurnIsOverPassesOnAnEmptyMessageCompleteForTheLiveIdOfTheLoss() = runTest {
        val h = Harness(this, streaming())
        h.resumeAnswers(resumed(LIVE2, running = false))
        h.sync.onLost()
        h.sync.onLost() // a second loss before any run keeps what the first one saw
        h.sync.reconnect()
        settle()
        assertEquals(LIVE2, h.chat.liveSessionId)
        val end = h.backend.turnEnds.single()
        assertEquals("message.complete", end.type)
        assertEquals(LIVE, end.sessionId)
        assertTrue(end.payload.isEmpty())
    }

    @Test
    fun aTurnStillRunningAfterTheResumeIsNotPassedOnItsEndComesLive() = runTest {
        val h = Harness(this, streaming())
        h.resumeAnswers(resumed(LIVE, running = true))
        h.sync.onLost()
        h.sync.reconnect()
        settle()
        h.sync.onEvent(Frame.Event("message.complete", LIVE, 6, obj("""{"text":"Hello"}""")))
        h.sync.onLost()
        h.resumeAnswers(resumed(LIVE, running = false))
        h.sync.reconnect()
        settle()
        assertEquals(AgentStatus.Idle, h.chat.status)
        assertTrue(h.backend.turnEnds.isEmpty())
    }

    @Test
    fun aLiveTurnEndHeldDuringTheResumeIsNotPassedOn() = runTest {
        val h = Harness(this, streaming())
        h.resumeAnswers(resumed(LIVE, running = false))
        val gate = CompletableDeferred<Unit>()
        h.transport.gates["session.resume"] = gate
        h.sync.onLost()
        h.sync.reconnect()
        runCurrent()
        h.sync.onEvent(Frame.Event("message.complete", LIVE, 6, obj("""{"text":"Hello"}""")))
        gate.complete(Unit)
        settle()
        assertEquals(AgentStatus.Idle, h.chat.status)
        assertTrue(h.backend.turnEnds.isEmpty())
    }

    @Test
    fun aLossWhileIdlePassesNothingOn() = runTest {
        val h = Harness(this)
        h.resumeAnswers(resumed(LIVE))
        h.sync.onLost()
        h.sync.reconnect()
        settle()
        assertEquals(AgentStatus.Idle, h.chat.status)
        assertTrue(h.backend.turnEnds.isEmpty())
    }

    @Test
    fun aTruncatedReplayRebuildKeepsFinishedSideRowsAndForgetsTheRunningTurnsAdmission() = runTest {
        val answer = ChatItem.SideNote("side-t-1", SideKind.Question, "what time is it?", "Noon.", pending = false)
        val child = ChatItem.Subagent("sub-1", "read the logs", SubagentStatus.Done, summary = "nothing odd")
        val h = Harness(this, streaming().let { it.copy(items = it.items + answer + child, turnAdmission = "a-own") })
        h.resumeAnswers(resumed(LIVE, running = true))
        // Hermes 1.0 answers every events.since with a truncation: the transcript is rebuilt from the snapshot.
        h.replayAnswers(obj("""{"events":[],"latest_seq":9,"truncated":true}"""))
        h.sync.onLost()
        h.sync.reconnect()
        settle()
        assertTrue(answer in h.chat.items)
        assertTrue(child in h.chat.items)
        assertNull("the turn may have changed among the lost events", h.chat.turnAdmission)
    }

    /** Runs every pending step, pauses included: [advanceUntilIdle] ignores the reconnector's background-scope work. */
    private fun TestScope.settle() {
        advanceTimeBy(60_000)
        runCurrent()
    }

    private companion object {
        const val STORED = "s-1"
        const val LIVE = "live-1"
        const val LIVE2 = "live-2"

        fun obj(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject

        fun resumed(live: String, running: Boolean = false) =
            obj("""{"session_id":"$live","stored_session_id":"$STORED","running":$running,"messages":[]}""")

        fun unexpected(): ChatBackend =
            Proxy.newProxyInstance(ChatBackend::class.java.classLoader, arrayOf(ChatBackend::class.java)) { _, m, _ ->
                error("unexpected ChatBackend.${m.name}")
            } as ChatBackend
    }
}
