package app.tsukaima.ui.chat

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import app.tsukaima.data.gateway.GatewaySession
import app.tsukaima.data.gateway.RpcException
import app.tsukaima.data.gateway.RpcTransport
import app.tsukaima.domain.chat.AgentStatus
import app.tsukaima.domain.chat.ChatItem
import app.tsukaima.domain.chat.ChatReducer
import app.tsukaima.domain.chat.ChatState
import app.tsukaima.domain.chat.SubagentStatus
import app.tsukaima.ui.chat.components.subagentBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * The subagent rows of a chat that missed their events (sw:2), and the watch page's leftovers (sm-b39):
 *
 * - a bind to another live session reads its roster (`subagent.list`) once and merges it: a child with no row gets
 *   one, a known row keeps what its events told and takes the roster's counts; the live id the chat was built with is
 *   not a bind; a server without the method, a reply with no roster, or a roster of a session the chat left meanwhile
 *   change nothing, quietly;
 * - a rebuild from the stored history keeps a running child's row (the history never holds it) and drops ended ones;
 * - Stop or a message on a page whose row is gone says the child is no longer running;
 * - a finished child opened offline shows its row's own lines, not "Loading…", and is read once when Hermes is back.
 *
 * sm-b40 (the page's half-typed message outliving a connection blip) is Compose state in SubagentView, with no
 * unit-test harness here.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatSubagentsRosterTest {
    /** Answers per method; a method in [errors] fails with that server error; a session in [gates] waits for its gate. */
    private class Transport : RpcTransport {
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val answers = mutableMapOf<String, JsonObject>()
        val errors = mutableMapOf<String, RpcException>()
        val gates = mutableMapOf<String, CompletableDeferred<Unit>>()

        override suspend fun request(method: String, params: JsonObject): JsonObject {
            calls += method to params
            (params["session_id"] as? JsonPrimitive)?.contentOrNull?.let { gates[it] }?.await()
            errors[method]?.let { throw it }
            return answers[method] ?: JsonObject(emptyMap())
        }

        override fun respond(id: String, result: JsonObject) = true
        override fun respondError(id: String, code: Int, message: String) = true

        fun sessionsAsked(method: String) = calls.filter { it.first == method }.map { (it.second["session_id"] as JsonPrimitive).content }
    }

    /** Only toasts are expected. */
    private class Backend(override val transport: RpcTransport) : ChatBackend by unexpected() {
        val toasts = mutableListOf<String>()
        override fun toast(text: String) {
            toasts += text
        }
    }

    private class Harness(scope: TestScope, rows: List<ChatItem>, live: String? = LIVE) {
        val transport = Transport()
        val backend = Backend(transport)
        val state = MutableStateFlow(
            ChatUiState(chat = ChatState(liveSessionId = live, storedSessionId = STORED, status = AgentStatus.Idle, items = rows)),
        )
        val subagents = ChatSubagents(GatewaySession(transport), backend, scope.backgroundScope, state)
        val rows get() = state.value.chat.items.filterIsInstance<ChatItem.Subagent>()

        fun answer(method: String, json: String) {
            transport.answers[method] = obj(json)
        }

        fun bind(live: String?) = state.update { it.copy(chat = it.chat.copy(liveSessionId = live)) }

        fun offline(on: Boolean) = state.update { it.copy(gatewayStatus = if (on) AgentStatus.Offline else null) }

        fun dropRows() = state.update { s -> s.copy(chat = s.chat.copy(items = s.chat.items.filterNot { it is ChatItem.Subagent })) }
    }

    private fun child(status: SubagentStatus = SubagentStatus.Running) =
        ChatItem.Subagent(ROW, "count files", status, detail = "terminal: ls -la", position = "1/2", subagentId = CHILD, model = "m-1", toolCount = 1)

    @Test
    fun aBindToAnotherLiveSessionAddsTheChildrenItsRosterLists() = runTest {
        val h = Harness(this, emptyList(), live = null)
        h.answer(
            "subagent.list",
            """{"subagents":[{"subagent_id":"sa-9","goal":"fetch the notes","status":"running","model":"m-2","tool_count":3,"last_tool":"web_search"},
               {"subagent_id":"sa-10","goal":"wait","status":"queued"}],"delegations":[]}""",
        )
        h.bind(LIVE)
        runCurrent()

        assertEquals(listOf(LIVE), h.transport.sessionsAsked("subagent.list"))
        assertEquals(
            listOf(
                ChatItem.Subagent("sub-sa-9", "fetch the notes", SubagentStatus.Running, detail = "web_search", subagentId = "sa-9", model = "m-2", toolCount = 3),
                ChatItem.Subagent("sub-sa-10", "wait", SubagentStatus.Running, subagentId = "sa-10"),
            ),
            h.rows,
        )
        assertTrue("quiet", h.backend.toasts.isEmpty())
    }

    @Test
    fun theLiveSessionTheChatWasBuiltWithIsNotABind() = runTest {
        val h = Harness(this, listOf(child()))
        runCurrent()
        h.offline(true)
        h.offline(false)
        runCurrent()

        assertTrue(h.transport.calls.isEmpty())
    }

    @Test
    fun aKnownRowKeepsWhatItsEventsToldAndTakesTheRostersCounts() = runTest {
        val h = Harness(this, listOf(child()))
        h.answer("subagent.list", """{"subagents":[{"subagent_id":"$CHILD","goal":"other","status":"running","model":"m-3","tool_count":4,"last_tool":"read_file"}]}""")
        h.bind(LIVE_2)
        runCurrent()

        assertEquals(listOf(child().copy(model = "m-3", toolCount = 4)), h.rows)
    }

    @Test
    fun aKnownRunningRowEndsWhenTheRosterSaysItEnded() = runTest {
        val h = Harness(this, listOf(child()))
        h.answer("subagent.list", """{"subagents":[{"subagent_id":"$CHILD","status":"timeout"}]}""")
        h.bind(LIVE_2)
        runCurrent()

        assertEquals(SubagentStatus.Failed, h.rows.single().status)
    }

    @Test
    fun aRowThatAlreadyEndedStaysEnded() {
        val done = ChatState(items = listOf(child(SubagentStatus.Done)))
        val rows = listOf(obj("""{"subagent_id":"$CHILD","status":"running"}"""))

        assertEquals(SubagentStatus.Done, (ChatReducer.onSubagentRoster(done, rows).items.single() as ChatItem.Subagent).status)
    }

    @Test
    fun rowsTheRosterDoesNotListAreLeftAlone() = runTest {
        val h = Harness(this, listOf(child()))
        h.answer("subagent.list", """{"subagents":[]}""")
        h.bind(LIVE_2)
        runCurrent()

        assertEquals(listOf(child()), h.rows)
    }

    @Test
    fun aServerWithoutTheMethodChangesNothingQuietly() = runTest {
        val h = Harness(this, listOf(child()))
        h.transport.errors["subagent.list"] = RpcException(-32601, "method not found")
        h.bind(LIVE_2)
        runCurrent()

        assertEquals(listOf(child()), h.rows)
        assertTrue(h.backend.toasts.isEmpty())
    }

    @Test
    fun aReplyWithNoRosterChangesNothing() = runTest {
        val h = Harness(this, listOf(child()))
        h.bind(LIVE_2)
        runCurrent()

        assertEquals(listOf(LIVE_2), h.transport.sessionsAsked("subagent.list"))
        assertEquals(listOf(child()), h.rows)
    }

    @Test
    fun theRosterOfASessionTheChatLeftMeanwhileIsDropped() = runTest {
        val h = Harness(this, emptyList(), live = null)
        h.answer("subagent.list", """{"subagents":[{"subagent_id":"sa-9","status":"running"}]}""")
        val gate = CompletableDeferred<Unit>().also { h.transport.gates[LIVE] = it }
        h.bind(LIVE)
        runCurrent()
        h.bind(null)
        runCurrent()
        gate.complete(Unit)
        runCurrent()

        assertTrue(h.rows.isEmpty())
    }

    @Test
    fun aRebuildKeepsARunningChildsRowAndDropsAnEndedOne() {
        val running = child()
        val ended = ChatItem.Subagent("sub-sa-2", "done already", SubagentStatus.Done, summary = "ok", subagentId = "sa-2")

        assertEquals(listOf(running), ChatReducer.rebuild(emptyList(), listOf(ended, running)))
    }

    @Test
    fun stopAndSteerOnAPageWhoseRowIsGoneSayTheChildIsNoLongerRunning() = runTest {
        val h = Harness(this, listOf(child()))
        h.answer("subagent.tail", """{"available":true,"text":"step 1"}""")
        h.subagents.open(ROW)
        runCurrent()
        h.dropRows()

        h.subagents.stop()
        var taken: Boolean? = null
        h.subagents.steer("more") { taken = it }
        runCurrent()

        assertEquals(false, taken)
        assertEquals(listOf("The subagent is no longer running", "The subagent is no longer running"), h.backend.toasts)
    }

    @Test
    fun aFinishedChildOpenedOfflineShowsItsOwnLinesThenIsReadOnceWhenHermesIsBack() = runTest {
        val h = Harness(this, listOf(child(SubagentStatus.Done)))
        h.answer("subagent.tail", """{"available":true,"text":"all done"}""")
        h.offline(true)
        h.subagents.open(ROW)
        runCurrent()

        val watch = h.state.value.subagent!!
        assertEquals("", watch.tail)
        assertNotEquals("not an endless Loading…", "Loading…", subagentBody(child(SubagentStatus.Done), watch))
        assertTrue("nothing is asked offline", h.transport.calls.isEmpty())

        h.offline(false)
        runCurrent()
        advanceTimeBy(ChatSubagents.POLL_MS * 5)
        runCurrent()
        assertEquals(1, h.transport.calls.count { it.first == "subagent.tail" })
        assertEquals("all done", h.state.value.subagent?.tail)
    }

    private companion object {
        const val STORED = "s-1"
        const val LIVE = "live-1"
        const val LIVE_2 = "live-2"
        const val ROW = "sub-sa-1"
        const val CHILD = "sa-1"

        fun obj(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject

        fun unexpected(): ChatBackend =
            Proxy.newProxyInstance(ChatBackend::class.java.classLoader, arrayOf(ChatBackend::class.java)) { _, m, _ ->
                error("unexpected ChatBackend.${m.name}")
            } as ChatBackend
    }
}
