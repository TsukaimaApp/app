package app.tsukaima.ui.chat

import app.tsukaima.data.api.HermesJson
import app.tsukaima.data.gateway.Frame
import app.tsukaima.data.gateway.GatewaySession
import app.tsukaima.data.gateway.ProcessList
import app.tsukaima.data.gateway.RpcException
import app.tsukaima.data.gateway.RpcTransport
import app.tsukaima.domain.chat.AgentStatus
import app.tsukaima.domain.chat.ChatState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * [ChatProcesses] itself, past the pure [ChatProcesses.rows] that [RecordedProcessesTest] covers: Stop on one
 * process and its toasts, the live output events, the refreshes events cause, and the sheet's polling. Every
 * instance runs on runTest's backgroundScope, so the endless poll and the state collector do not hold the test open;
 * runCurrent, not advanceUntilIdle, runs that scope's work (advanceUntilIdle waits only for foreground work).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatProcessesTest {
    private val live = "live"

    private class Transport : RpcTransport {
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val results = mutableMapOf<String, JsonObject>()
        val errors = mutableMapOf<String, RpcException>()

        fun last(method: String) = calls.last { it.first == method }.second
        fun count(method: String) = calls.count { it.first == method }

        override suspend fun request(method: String, params: JsonObject): JsonObject {
            calls += method to params
            errors[method]?.let { throw it }
            return results[method] ?: JsonObject(emptyMap())
        }

        override fun respond(id: String, result: JsonObject) = true
        override fun respondError(id: String, code: Int, message: String) = true
    }

    private class Harness(scope: CoroutineScope, live: String) {
        val transport = Transport()
        val toasts = mutableListOf<String>()
        val state = MutableStateFlow(ChatUiState(chat = ChatState(liveSessionId = live)))
        private val backend = Proxy.newProxyInstance(ChatBackend::class.java.classLoader, arrayOf(ChatBackend::class.java)) { _, m, args ->
            if (m.name == "toast") toasts += args[0] as String else error("unexpected ChatBackend.${m.name}")
        } as ChatBackend
        val processes = ChatProcesses(GatewaySession(transport), backend, scope, state)
        val rows get() = state.value.processes
        fun row(id: String) = rows.single { it.id == id }
    }

    private fun obj(s: String): JsonObject = HermesJson.parseToJsonElement(s).jsonObject

    private val oneRunning = obj("""{"processes":[{"session_id":"p1","command":"sleep 300","status":"running","output_tail":"a"}]}""")

    private fun event(type: String, payload: String, sessionId: String = live) = Frame.Event(type, sessionId, 1, obj(payload))

    /** A harness on [TestScope.backgroundScope] whose sheet already shows p1 (tail "a"), read once. */
    private fun TestScope.shown(): Harness {
        val h = Harness(backgroundScope, live)
        h.transport.results["process.list"] = oneRunning
        h.processes.onEvent(event("terminal.close", "{}"))
        runCurrent()
        assertEquals(1, h.transport.count("process.list"))
        assertEquals("a", h.row("p1").tail)
        return h
    }

    @Test
    fun stopWhileOfflineOnlySaysSo() = runTest {
        val h = shown()
        h.state.update { it.copy(gatewayStatus = AgentStatus.Offline) }

        h.processes.stop("p1")
        runCurrent()

        assertEquals(listOf("Not connected to Hermes"), h.toasts)
        assertEquals(0, h.transport.count("process.kill"))
        assertFalse(h.row("p1").stopping)
    }

    @Test
    fun stopMarksTheRowKillsItAndClearsTheMarkWhenAnswered() = runTest {
        val h = shown()
        h.transport.results["process.kill"] = obj("""{"status":"killed"}""")

        h.processes.stop("p1")
        assertTrue("marked before the call is sent", h.row("p1").stopping)
        assertEquals(0, h.transport.count("process.kill"))

        runCurrent()
        val params = h.transport.last("process.kill")
        assertEquals(setOf("session_id", "process_id"), params.keys)
        assertEquals(live, params["session_id"]!!.jsonPrimitive.content)
        assertEquals("p1", params["process_id"]!!.jsonPrimitive.content)
        assertEquals(listOf("Stopped"), h.toasts)
        assertFalse(h.row("p1").stopping)
        assertEquals("the list is read again after the answer", 2, h.transport.count("process.list"))
    }

    private fun TestScope.stopToasts(configure: (Transport) -> Unit): Harness {
        val h = shown()
        configure(h.transport)
        h.processes.stop("p1")
        runCurrent()
        assertFalse(h.row("p1").stopping)
        return h
    }

    @Test
    fun alreadyExitedSaysItHadFinished() = runTest {
        val h = stopToasts { it.results["process.kill"] = obj("""{"status":"already_exited"}""") }
        assertEquals(listOf("It had already finished"), h.toasts)
    }

    @Test
    fun notFoundOrNoStatusSaysItCouldNotStop() = runTest {
        assertEquals(listOf("Couldn’t stop it"), stopToasts { it.results["process.kill"] = obj("""{"status":"not_found"}""") }.toasts)
        assertEquals(listOf("Couldn’t stop it"), stopToasts { it.results["process.kill"] = obj("{}") }.toasts)
    }

    @Test
    fun aGatewayErrorIsToastedWithItsMessageAndTheListIsStillReadAgain() = runTest {
        val h = stopToasts { it.errors["process.kill"] = RpcException(5000, "boom") }
        assertEquals(listOf("Couldn’t stop it: boom"), h.toasts)
        assertEquals(2, h.transport.count("process.list"))
    }

    @Test
    fun outputIsAppendedToItsRowAndCappedAtMaxTail() = runTest {
        val h = shown()

        h.processes.onEvent(event("agent.terminal.output", """{"process_id":"p1","chunk":"b"}"""))
        assertEquals("ab", h.row("p1").tail)

        h.processes.onEvent(event("agent.terminal.output", """{"process_id":"p1","chunk":"${"x".repeat(9_000)}"}"""))
        assertEquals(ChatProcesses.MAX_TAIL, h.row("p1").tail.length)
        assertEquals("x".repeat(ChatProcesses.MAX_TAIL), h.row("p1").tail)

        runCurrent()
        assertEquals("output of a shown process reads nothing", 1, h.transport.count("process.list"))
    }

    @Test
    fun outputOfAnUnknownProcessReadsTheList() = runTest {
        val h = shown()
        h.processes.onEvent(event("agent.terminal.output", """{"process_id":"p9","chunk":"hi"}"""))
        runCurrent()
        assertEquals(2, h.transport.count("process.list"))
    }

    @Test
    fun eventsOfAnotherSessionOrWithoutAProcessIdAreIgnored() = runTest {
        val h = shown()
        h.processes.onEvent(event("agent.terminal.output", """{"process_id":"p9","chunk":"hi"}""", sessionId = "other"))
        h.processes.onEvent(event("agent.terminal.output", """{"process_id":"p1","chunk":"b"}""", sessionId = "other"))
        h.processes.onEvent(event("terminal.close", "{}", sessionId = "other"))
        h.processes.onEvent(event("agent.terminal.output", """{"chunk":"b"}"""))
        runCurrent()
        assertEquals(1, h.transport.count("process.list"))
        assertEquals("a", h.row("p1").tail)
    }

    @Test
    fun aProcessStatusUpdateOrTerminalCloseReadsTheList() = runTest {
        val h = shown()

        h.processes.onEvent(event("status.update", """{"kind":"process","text":"Background Process Finished"}"""))
        runCurrent()
        assertEquals(2, h.transport.count("process.list"))

        h.processes.onEvent(event("status.update", """{"kind":"lifecycle","text":"thinking"}"""))
        runCurrent()
        assertEquals(2, h.transport.count("process.list"))

        h.processes.onEvent(event("terminal.close", "{}"))
        runCurrent()
        assertEquals(3, h.transport.count("process.list"))
    }

    @Test
    fun aReadInFlightServesTheNextRefresh() = runTest {
        val h = shown()
        h.processes.onEvent(event("terminal.close", "{}"))
        h.processes.onEvent(event("terminal.close", "{}"))
        h.processes.onEvent(event("status.update", """{"kind":"process"}"""))
        runCurrent()
        assertEquals(2, h.transport.count("process.list"))
    }

    @Test
    fun theSheetPollsWhileOpenAndStopsWhenClosed() = runTest {
        val h = Harness(backgroundScope, live)
        h.transport.results["process.list"] = oneRunning
        h.state.update { it.copy(menu = ChatMenu.Overflow) }

        h.processes.openSheet()
        assertTrue(h.state.value.processSheet)
        assertNull(h.state.value.menu)

        advanceTimeBy(ChatProcesses.POLL_MS * 2 + 1)
        assertEquals("at 0, POLL_MS and 2 × POLL_MS", 3, h.transport.count("process.list"))
        assertEquals(listOf("p1"), h.rows.map { it.id })

        h.processes.closeSheet()
        assertFalse(h.state.value.processSheet)
        advanceTimeBy(ChatProcesses.POLL_MS * 3)
        assertEquals(3, h.transport.count("process.list"))
    }

    @Test
    fun startReadsTheListForTheSessionAndClearsItWhenOffline() = runTest {
        val h = Harness(backgroundScope, live)
        h.transport.results["process.list"] = oneRunning

        h.processes.start()
        runCurrent()
        assertEquals(1, h.transport.count("process.list"))
        assertEquals(live, h.transport.last("process.list")["session_id"]!!.jsonPrimitive.content)
        assertEquals(listOf("p1"), h.rows.map { it.id })

        h.state.update { it.copy(gatewayStatus = AgentStatus.Offline) }
        runCurrent()
        assertTrue(h.rows.isEmpty())
        assertEquals(1, h.transport.count("process.list"))
    }

    @Test
    fun aHermes10RowWithOnlyStartedEpochGetsItsStartAndAgeOrder() {
        // Hermes 1.0's process.list rows carry started_epoch (epoch seconds) and no uptime_seconds.
        val list = HermesJson.decodeFromJsonElement(
            ProcessList.serializer(),
            obj(
                """{"processes":[
                {"session_id":"young","command":"sleep 9","status":"running","started_epoch":1799999990.5,"exited_at":null},
                {"session_id":"old","command":"sleep 300","status":"running","started_epoch":1799999900.0}]}""",
            ),
        )
        val rows = ChatProcesses.rows(list.processes, now = 1_800_000_000_000L)
        assertEquals(listOf("old", "young"), rows.map { it.id })
        assertEquals(1_799_999_900_000L, rows[0].since)
        assertEquals(1_799_999_990_500L, rows[1].since)
    }
}
