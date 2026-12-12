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
import app.tsukaima.data.gateway.RpcTransport
import app.tsukaima.domain.chat.AgentStatus
import app.tsukaima.domain.chat.ChatItem
import app.tsukaima.domain.chat.ChatState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * Baseline for how [ChatReconnector] ends (or keeps) a turn across a socket loss, pinned before the turn-end work
 * (h:silent-failure-turn-end-lost-across-reconnect) touches the reconnect path:
 *
 * - a `message.complete` the server replays after the loss (`session.events.since`) settles the turn: the cut reply
 *   takes the rest of its text, closes, and the chat goes Idle;
 * - a live `message.complete` held while the resume runs is applied once the run is over, and settles the turn too;
 * - a resume snapshot with `running: false` brings the chat back from Offline to Idle, for the same live id, a new
 *   live id, and a truncated replay alike;
 * - a resume snapshot with `running: true` shows the turn as still running (Thinking) until its end arrives.
 *
 * Old wire throughout unless stated (no `last_sequence`): the watermark stays the chat's own.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatReconnectorTurnEndBaselineTest {
    /** Answers per method in order, the last one repeating. Unknown methods get `{}`. */
    private class Transport : RpcTransport {
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val answers = mutableMapOf<String, ArrayDeque<JsonObject>>()

        /** One-shot: the next call to the method waits for the gate, then answers. */
        val gates = mutableMapOf<String, CompletableDeferred<Unit>>()

        override suspend fun request(method: String, params: JsonObject): JsonObject {
            calls += method to params
            gates.remove(method)?.await()
            val queue = answers[method] ?: return JsonObject(emptyMap())
            return if (queue.size > 1) queue.removeFirst() else queue.first()
        }

        override fun respond(id: String, result: JsonObject) = true
        override fun respondError(id: String, code: Int, message: String) = true
    }

    /** Everything but the connection, toasts and the request-id sets is unexpected. */
    private class Backend(override val transport: RpcTransport) : ChatBackend by unexpected() {
        override val connection = MutableStateFlow(ConnectionState.Connected)
        override val answeredRequestIds = mutableSetOf<String>()
        override val closedRequestIds = RecentIds()
        val toasts = mutableListOf<String>()
        override fun toast(text: String) {
            toasts += text
        }
    }

    private class Harness(scope: TestScope, initial: ChatState) {
        val transport = Transport()
        val backend = Backend(transport)
        val state = MutableStateFlow(ChatUiState(chat = initial))
        val sync = ChatReconnector(GatewaySession(transport), backend, scope.backgroundScope, STORED, { FLAIR }, state)
        val chat get() = state.value.chat

        fun answer(method: String, vararg answers: JsonObject) {
            transport.answers[method] = ArrayDeque(answers.toList())
        }

        fun replayFrom(): Long? = transport.calls.lastOrNull { it.first == "session.events.since" }
            ?.second?.get("last_seen")?.toString()?.toLongOrNull()
    }

    /** A turn streaming its reply when the socket dropped: the user's message, then the reply cut at "Hel". */
    private fun streaming() = ChatState(
        liveSessionId = LIVE,
        storedSessionId = STORED,
        lastSeq = 5,
        status = AgentStatus.Replying,
        items = listOf(
            ChatItem.UserMessage("u-1", "say hello"),
            ChatItem.AssistantMessage("a-5", "Hel", streaming = true, reasoning = null),
        ),
    )

    @Test
    fun aLossShowsTheChatOfflineAndClosesTheStreamingReply() = runTest {
        val h = Harness(this, streaming())
        h.sync.onLost()
        assertEquals(AgentStatus.Offline, h.chat.status)
        val reply = h.chat.items.filterIsInstance<ChatItem.AssistantMessage>().single()
        assertFalse(reply.streaming)
        assertEquals("Hel", reply.text)
    }

    @Test
    fun aReplayedMessageCompleteAfterALossSettlesTheTurnInTheCutReply() = runTest {
        val h = Harness(this, streaming())
        h.answer("session.resume", resumed(LIVE, running = true))
        h.answer(
            "session.events.since",
            obj(
                """{"events":[
                    {"type":"message.delta","session_id":"$LIVE","seq":6,"payload":{"text":"lo"}},
                    {"type":"message.complete","session_id":"$LIVE","seq":7,"payload":{"text":"Hello"}}
                ],"latest_seq":7}""",
            ),
        )
        h.sync.onLost()
        h.sync.reconnect()
        settle()

        assertEquals("the replay continues from the chat's own watermark", 5L, h.replayFrom())
        assertEquals(AgentStatus.Idle, h.chat.status)
        val reply = h.chat.items.filterIsInstance<ChatItem.AssistantMessage>().single()
        assertEquals("a-5", reply.id)
        assertEquals("Hello", reply.text)
        assertFalse(reply.streaming)
        assertEquals(7L, h.chat.lastSeq)
        assertTrue(h.backend.toasts.isEmpty())
    }

    @Test
    fun aReplayedMessageCompleteSettlesTheTurnOnHermes10Too() = runTest {
        val h = Harness(this, streaming())
        // The snapshot covers what the chat saw (seq 5); the turn ended after it, at seq 6.
        h.answer("session.resume", resumed(LIVE, running = true, lastSequence = 5))
        h.answer(
            "session.events.since",
            obj("""{"events":[{"type":"message.complete","session_id":"$LIVE","seq":6,"payload":{"text":"Hello"}}],"latest_seq":6}"""),
        )
        h.sync.onLost()
        h.sync.reconnect()
        settle()

        assertEquals(5L, h.replayFrom())
        assertEquals(AgentStatus.Idle, h.chat.status)
        val reply = h.chat.items.filterIsInstance<ChatItem.AssistantMessage>().single()
        assertEquals("Hello", reply.text)
        assertFalse(reply.streaming)
        assertEquals(6L, h.chat.lastSeq)
    }

    @Test
    fun aLiveMessageCompleteHeldDuringTheResumeSettlesTheTurnOnceTheRunIsOver() = runTest {
        val h = Harness(this, streaming())
        h.answer("session.resume", resumed(LIVE, running = true))
        val gate = CompletableDeferred<Unit>()
        h.transport.gates["session.resume"] = gate
        h.sync.onLost()
        h.sync.reconnect()
        runCurrent()
        h.sync.onEvent(Frame.Event("message.complete", LIVE, 6, obj("""{"text":"Hello"}""")))
        assertEquals("held, not applied, while the run resumes", AgentStatus.Offline, h.chat.status)

        gate.complete(Unit)
        settle()

        assertEquals(AgentStatus.Idle, h.chat.status)
        val reply = h.chat.items.filterIsInstance<ChatItem.AssistantMessage>().single()
        assertEquals("Hello", reply.text)
        assertFalse(reply.streaming)
        assertEquals(6L, h.chat.lastSeq)
    }

    @Test
    fun aResumeWithTheTurnOverRestoresIdleForTheSameLiveSession() = runTest {
        val h = Harness(this, streaming())
        h.answer("session.resume", resumed(LIVE, running = false))
        h.sync.onLost()
        h.sync.reconnect()
        settle()

        assertEquals(AgentStatus.Idle, h.chat.status)
        assertEquals(LIVE, h.chat.liveSessionId)
        assertTrue("no reply left streaming", h.chat.items.none { it is ChatItem.AssistantMessage && it.streaming })
        assertTrue(h.backend.toasts.isEmpty())
    }

    @Test
    fun aResumeWithTheTurnOverRestoresIdleForANewLiveSession() = runTest {
        val h = Harness(this, streaming())
        h.answer("session.resume", resumed(LIVE2, running = false))
        h.sync.onLost()
        h.sync.reconnect()
        settle()

        assertEquals(AgentStatus.Idle, h.chat.status)
        assertEquals(LIVE2, h.chat.liveSessionId)
        assertEquals("a new live session replays from its start", 0L, h.replayFrom())
        assertTrue(h.chat.items.none { it is ChatItem.AssistantMessage && it.streaming })
    }

    @Test
    fun aResumeWithTheTurnOverRestoresIdleWhenTheReplayIsTruncated() = runTest {
        val h = Harness(this, streaming().copy(stopRequested = true))
        h.answer("session.resume", resumed(LIVE, running = false))
        h.answer("session.events.since", obj("""{"events":[],"latest_seq":40,"truncated":true}"""))
        h.sync.onLost()
        h.sync.reconnect()
        settle()

        assertEquals(AgentStatus.Idle, h.chat.status)
        assertFalse("a Stop whose turn is over is dropped", h.chat.stopRequested)
        assertEquals(40L, h.chat.lastSeq)
    }

    @Test
    fun aResumeWithTheTurnStillRunningKeepsTheChatThinking() = runTest {
        val h = Harness(this, streaming())
        h.answer("session.resume", resumed(LIVE, running = true))
        h.sync.onLost()
        h.sync.reconnect()
        settle()

        assertEquals(AgentStatus.Thinking(FLAIR), h.chat.status)
        assertEquals(LIVE, h.chat.liveSessionId)
    }

    @Test
    fun aResumeIntoANewLiveSessionWithTheTurnStillRunningKeepsTheChatThinking() = runTest {
        val h = Harness(this, streaming())
        h.answer("session.resume", resumed(LIVE2, running = true))
        h.sync.onLost()
        h.sync.reconnect()
        settle()

        assertEquals(AgentStatus.Thinking(FLAIR), h.chat.status)
        assertEquals(LIVE2, h.chat.liveSessionId)
    }

    @Test
    fun aTruncatedReplayWithTheTurnStillRunningKeepsTheChatThinkingAndThePendingStop() = runTest {
        val h = Harness(this, streaming().copy(stopRequested = true))
        h.answer("session.resume", resumed(LIVE, running = true))
        h.answer("session.events.since", obj("""{"events":[],"latest_seq":40,"truncated":true}"""))
        h.sync.onLost()
        h.sync.reconnect()
        settle()

        assertEquals(AgentStatus.Thinking(FLAIR), h.chat.status)
        assertTrue("the turn's end may still clear it", h.chat.stopRequested)
    }

    @Test
    fun aRunningResumeFollowedByALiveMessageCompleteEndsTheTurn() = runTest {
        val h = Harness(this, streaming())
        h.answer("session.resume", resumed(LIVE, running = true))
        h.sync.onLost()
        h.sync.reconnect()
        settle()
        assertEquals(AgentStatus.Thinking(FLAIR), h.chat.status)

        h.sync.onEvent(Frame.Event("message.complete", LIVE, 6, obj("""{"text":"Hello"}""")))

        assertEquals(AgentStatus.Idle, h.chat.status)
        val reply = h.chat.items.filterIsInstance<ChatItem.AssistantMessage>().single()
        assertEquals("Hello", reply.text)
        assertFalse(reply.streaming)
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
        const val FLAIR = "flair"

        fun obj(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject

        fun resumed(live: String, running: Boolean, lastSequence: Long? = null): JsonObject {
            val seq = lastSequence?.let { ""","last_sequence":$it""" }.orEmpty()
            return obj("""{"session_id":"$live","stored_session_id":"$STORED","running":$running,"messages":[]$seq}""")
        }

        fun unexpected(): ChatBackend =
            Proxy.newProxyInstance(ChatBackend::class.java.classLoader, arrayOf(ChatBackend::class.java)) { _, m, _ ->
                error("unexpected ChatBackend.${m.name}")
            } as ChatBackend
    }
}
