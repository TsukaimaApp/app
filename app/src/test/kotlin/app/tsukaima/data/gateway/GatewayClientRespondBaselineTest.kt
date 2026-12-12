package app.tsukaima.data.gateway

import app.tsukaima.data.api.HermesJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * What [GatewayClient.respond] does today, which a fix that awaits the gateway's reply to `approval.respond` /
 * `clarify.respond` (pr:F3) must keep:
 *
 * - No live socket (never connected, or connected but `gateway.ready` not seen yet): false, nothing sent.
 * - Hermes 1.0, a prompt this socket does not hold ([CanonicalWire.UNKNOWN_PROMPT]): false, nothing sent.
 * - Hermes 1.0, a prompt whose `*.settled` already arrived: true, and no frame goes out.
 * - An id that is not one of the gateway's prompts (a `srq-…` server request on either wire, or any id on the old
 *   wire): a plain JSON-RPC result frame echoing the id.
 * - Hermes 1.0, an open prompt: an `approval.respond` / `clarify.respond` call naming the prompt's session, its own
 *   `execution_generation`, the `prompt_id` and the routing `profile` the session was opened under.
 *
 * Deliberately not pinned: the request id the answer call carries, and whether the client waits for its reply.
 */
class GatewayClientRespondBaselineTest {
    private lateinit var server: MockWebServer
    private lateinit var scope: CoroutineScope
    private val okHttp = OkHttpClient()
    private val gateways = mutableListOf<GatewayClient>()

    /**
     * Server side of one upgraded socket. Answers `client.capabilities` with [ready] (when [autoReady]) and every
     * request whose method is in [replies] with that result; every other frame but heartbeats is recorded, in order.
     */
    private class FakeServer(
        private val ready: String,
        private val replies: Map<String, String> = emptyMap(),
        private val autoReady: Boolean = true,
    ) : WebSocketListener() {
        private val recorded = LinkedBlockingQueue<String>()
        private val sockets = LinkedBlockingQueue<WebSocket>()

        override fun onOpen(webSocket: WebSocket, response: Response) {
            sockets.add(webSocket)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val frame = HermesJson.parseToJsonElement(text).jsonObject
            val method = frame["method"]?.jsonPrimitive?.content
            val reply = method?.let { replies[it] }
            when {
                method == "client.capabilities" -> if (autoReady) webSocket.send(ready)
                method == "gateway.ping" -> Unit
                reply != null -> webSocket.send("""{"jsonrpc":"2.0","id":"${frame["id"]!!.jsonPrimitive.content}","result":$reply}""")
                else -> recorded.add(text)
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }

        fun socket(): WebSocket = sockets.poll(TIMEOUT_S, TimeUnit.SECONDS) ?: error("no server socket")

        /** The next frame the client sent that this server did not answer itself. */
        fun nextRaw(): String = recorded.poll(TIMEOUT_S, TimeUnit.SECONDS) ?: throw AssertionError("no frame")

        fun next(): JsonObject = HermesJson.parseToJsonElement(nextRaw()).jsonObject
    }

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @After
    fun tearDown() {
        gateways.forEach { it.disconnect() }
        scope.cancel()
        server.close()
    }

    private fun upgrade(listener: WebSocketListener) =
        server.enqueue(MockResponse.Builder().webSocketUpgrade(listener).build())

    private fun gateway() = GatewayClient(
        client = okHttp,
        baseUrl = { server.url("/").toString().trimEnd('/') },
        ticket = { "tk" },
        scope = scope,
        backoffMs = listOf(20L),
        cleartextAllowed = { true },
    ).also { gateways += it }

    private suspend fun GatewayClient.awaitState(s: ConnectionState) =
        withTimeout(TIMEOUT_S * 1000) { state.first { it == s } }

    /** A connected client whose socket said [ready]; the server answers the methods in [replies]. */
    private suspend fun connected(ready: String, replies: Map<String, String> = emptyMap()): Pair<GatewayClient, FakeServer> {
        val fake = FakeServer(ready, replies)
        upgrade(fake)
        val gw = gateway()
        gw.connect()
        gw.awaitState(ConnectionState.Connected)
        return gw to fake
    }

    /** Sends one gateway event and returns the server request the client made of it. */
    private suspend fun GatewayClient.offer(socket: WebSocket, type: String, sid: String, payload: String): Frame.ServerRequest {
        socket.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"$type","session_id":"$sid","payload":$payload}}""")
        return withTimeout(TIMEOUT_S * 1000) { serverRequests.first() }
    }

    private fun answer(choice: String) = buildJsonObject { put("choice", choice) }

    private fun JsonObject.params(): JsonObject = this["params"]!!.jsonObject
    private fun JsonObject.str(key: String): String = this[key]!!.jsonPrimitive.content

    // ---- no live socket ----

    @Test
    fun aClientThatNeverConnectedReportsEveryAnswerAsNotSent() {
        val gw = gateway()
        assertFalse(gw.respond("srq-1", answer("once")))
        assertFalse(gw.respond("prompt-p1", answer("once")))
    }

    @Test
    fun anAnswerBeforeTheGatewaySaidReadyIsNotSent() = runBlocking {
        val fake = FakeServer(LEGACY_READY, autoReady = false)
        upgrade(fake)
        val gw = gateway()
        gw.connect()
        val socket = fake.socket()
        assertEquals(ConnectionState.Connecting, gw.state.value)
        assertFalse("the socket is open but not live until gateway.ready", gw.respond("srq-1", answer("once")))

        socket.send(LEGACY_READY)
        gw.awaitState(ConnectionState.Connected)
        assertTrue(gw.respond("srq-2", answer("deny")))
        // The refused answer never went out: the first frame after the handshake is the second one.
        assertEquals("srq-2", fake.next().str("id"))
    }

    // ---- Hermes 1.0: prompts the socket does not hold, and settled prompts ----

    @Test
    fun anAnswerToAPromptThisSocketNeverOfferedIsNotSentAndReportedAsNotSent() = runBlocking {
        val (gw, fake) = connected(CANONICAL_READY)
        val socket = fake.socket()
        assertFalse(gw.respond("prompt-p0", answer("once")))

        val srq = gw.offer(socket, "approval.request", "s1", """{"prompt_id":"p1","execution_generation":2,"choices":["once","deny"]}""")
        assertEquals("prompt-p1", srq.id)
        assertTrue(gw.respond("prompt-p1", answer("once")))
        val frame = fake.next()
        assertEquals("approval.respond", frame.str("method"))
        assertEquals("p1", frame.params().str("prompt_id"))
    }

    @Test
    fun anAnswerToAPromptAlreadySettledIsReportedSentWithoutAnyFrame() = runBlocking {
        val (gw, fake) = connected(CANONICAL_READY)
        val socket = fake.socket()
        gw.offer(socket, "approval.request", "s1", """{"prompt_id":"p1","execution_generation":2,"choices":["once","deny"]}""")

        val withdrawn = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            withTimeout(TIMEOUT_S * 1000) { gw.events.first { it.type == "request.cancel" } }
        }
        socket.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"approval.settled","session_id":"s1","payload":{"prompt_id":"p1"}}}""")
        assertEquals("prompt-p1", withdrawn.await().payload.str("id"))

        assertTrue("settled: nothing left to do, and the caller must not offer it again", gw.respond("prompt-p1", answer("once")))

        gw.offer(socket, "approval.request", "s1", """{"prompt_id":"p2","execution_generation":2,"choices":["once","deny"]}""")
        assertTrue(gw.respond("prompt-p2", answer("deny")))
        // The first frame the client sent after the handshake answers p2: the settled p1 sent nothing.
        val frame = fake.next()
        assertEquals("approval.respond", frame.str("method"))
        assertEquals("p2", frame.params().str("prompt_id"))
    }

    // ---- ids that are not the gateway's prompts ----

    @Test
    fun aServerRequestIdOnHermesOneZeroIsAnsweredWithAPlainResultFrame() = runBlocking {
        val (gw, fake) = connected(CANONICAL_READY)
        assertTrue(gw.respond("srq-7", buildJsonObject { put("value", "hunter2") }))
        assertEquals("""{"jsonrpc":"2.0","id":"srq-7","result":{"value":"hunter2"}}""", fake.nextRaw())
    }

    @Test
    fun onTheOldWireEvenAPromptPrefixedIdIsAnsweredWithAPlainResultFrame() = runBlocking {
        val (gw, fake) = connected(LEGACY_READY)
        assertTrue(gw.respond("prompt-p1", answer("once")))
        assertEquals("""{"jsonrpc":"2.0","id":"prompt-p1","result":{"choice":"once"}}""", fake.nextRaw())
    }

    // ---- Hermes 1.0: the answer call's params ----

    @Test
    fun anApprovalIsAnsweredWithItsSessionGenerationPromptIdAndProfile() = runBlocking {
        val (gw, fake) = connected(CANONICAL_READY, RESUME_REPLIES)
        val socket = fake.socket()
        GatewaySession(gw) { "work" }.resume("s1")

        val srq = gw.offer(socket, "approval.request", "s1", """{"prompt_id":"p1","execution_generation":4,"command":"rm -rf /tmp/x","choices":["once","session","deny"]}""")
        assertEquals("approval", srq.method)
        assertTrue(GatewaySession(gw) { "work" }.respondApproval(srq.id, ApprovalChoice.session))

        val frame = fake.next()
        assertEquals("approval.respond", frame.str("method"))
        val params = frame.params()
        assertEquals("s1", params.str("session_id"))
        assertEquals("the prompt's own generation, not the session's", 4L, params["execution_generation"]!!.jsonPrimitive.long)
        assertEquals("p1", params.str("prompt_id"))
        assertEquals("work", params.str("profile"))
        assertEquals("session", params.str("choice"))
    }

    @Test
    fun aClarifyIsAnsweredWithItsSessionGenerationPromptIdAndProfile() = runBlocking {
        val (gw, fake) = connected(CANONICAL_READY, RESUME_REPLIES)
        val socket = fake.socket()
        GatewaySession(gw) { "work" }.resume("s1")

        val srq = gw.offer(socket, "clarify.request", "s1", """{"prompt_id":"q1","execution_generation":3,"question":"Tea or coffee?","choices":["tea","coffee"]}""")
        assertEquals("clarify", srq.method)
        assertEquals("q1", srq.params["questions"]!!.jsonArray.single().jsonObject.str("qid"))
        assertTrue(GatewaySession(gw) { "work" }.respondClarify(srq.id, mapOf("q1" to "tea")))

        val frame = fake.next()
        assertEquals("clarify.respond", frame.str("method"))
        val params = frame.params()
        assertEquals("s1", params.str("session_id"))
        assertEquals(3L, params["execution_generation"]!!.jsonPrimitive.long)
        assertEquals("q1", params.str("prompt_id"))
        assertEquals("work", params.str("profile"))
        assertEquals("tea", params.str("answer"))
    }

    private companion object {
        const val TIMEOUT_S = 5L
        const val CANONICAL_READY =
            """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","session_id":"","payload":{"session_authority":{}}}}"""
        const val LEGACY_READY =
            """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","session_id":"","payload":{"replay_epoch":1}}}"""

        /** Enough of Hermes 1.0 to open chat `s1`: an empty `runtime.describe` and a snapshot at generation 3. */
        val RESUME_REPLIES = mapOf(
            "runtime.describe" to "{}",
            "session.resume" to """{"session_id":"s1","revision":1,"execution_generation":3,"messages":[]}""",
        )
    }
}
