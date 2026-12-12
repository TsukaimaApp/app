package app.tsukaima.ui.chat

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
import app.tsukaima.data.gateway.RpcTransport
import app.tsukaima.domain.chat.AgentStatus
import app.tsukaima.domain.chat.ChatItem
import app.tsukaima.domain.chat.ChatState
import app.tsukaima.domain.chat.SubagentStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.lang.reflect.Proxy

/**
 * Baseline for [ChatSubagents], the subagent watch page, pinned before the subagent work of this round (sw:2 rows on
 * reopen, sm-b39 a finished child opened offline) touches it:
 *
 * - open reads `subagent.tail` at once for the row's child, again every [ChatSubagents.POLL_MS] while it runs, and
 *   once more (the last read) when it is done; close ends the reads;
 * - a read the server answers `available: false` keeps the text read last; a first read that fails shows "" (nothing);
 * - Stop calls `subagent.interrupt` and a message calls `subagent.steer`, both for the open child of the live session;
 * - a missing row (never there, or gone since the page opened) returns without any call; offline asks nothing either.
 *
 * Not pinned here: a finished child opened offline (sm-b39). Today its page stays on Loading; that test lands with
 * the fix.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatSubagentsBaselineTest {
    /** Answers per method (the last one set); a method in [failing] throws. Unknown methods get `{}`. */
    private class Transport : RpcTransport {
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val answers = mutableMapOf<String, JsonObject>()
        val failing = mutableSetOf<String>()

        override suspend fun request(method: String, params: JsonObject): JsonObject {
            calls += method to params
            if (method in failing) throw IOException("$method went away")
            return answers[method] ?: JsonObject(emptyMap())
        }

        override fun respond(id: String, result: JsonObject) = true
        override fun respondError(id: String, code: Int, message: String) = true

        fun count(method: String) = calls.count { it.first == method }
        fun last(method: String, key: String) =
            (calls.last { it.first == method }.second[key] as? JsonPrimitive)?.contentOrNull
    }

    /** Only toasts are expected. */
    private class Backend(override val transport: RpcTransport) : ChatBackend by unexpected() {
        val toasts = mutableListOf<String>()
        override fun toast(text: String) {
            toasts += text
        }
    }

    private class Harness(scope: TestScope, rows: List<ChatItem>) {
        val transport = Transport()
        val backend = Backend(transport)
        val state = MutableStateFlow(
            ChatUiState(chat = ChatState(liveSessionId = LIVE, storedSessionId = STORED, lastSeq = 3, status = AgentStatus.Replying, items = rows)),
        )
        val subagents = ChatSubagents(GatewaySession(transport), backend, scope.backgroundScope, state)
        val watch get() = state.value.subagent

        fun answer(method: String, json: String) {
            transport.answers[method] = obj(json)
        }

        fun setRow(status: SubagentStatus) = state.update { s ->
            s.copy(chat = s.chat.copy(items = s.chat.items.map { if (it.id == ROW) (it as ChatItem.Subagent).copy(status = status) else it }))
        }

        fun dropRows() = state.update { s -> s.copy(chat = s.chat.copy(items = s.chat.items.filterNot { it is ChatItem.Subagent })) }

        fun offline(on: Boolean) = state.update { it.copy(gatewayStatus = if (on) AgentStatus.Offline else null) }
    }

    private fun child(status: SubagentStatus = SubagentStatus.Running, subagentId: String? = CHILD) =
        ChatItem.Subagent(ROW, "count files", status, detail = "terminal", subagentId = subagentId)

    @Test
    fun openReadsTheTailOfTheRowsChildForTheLiveSessionAtOnce() = runTest {
        val h = Harness(this, listOf(child()))
        h.answer("subagent.tail", """{"available":true,"text":"step 1"}""")
        h.subagents.open(ROW)
        assertEquals("the page shows Loading until the first read", SubagentWatch(ROW), h.watch)
        runCurrent()

        assertEquals(1, h.transport.count("subagent.tail"))
        assertEquals(LIVE, h.transport.last("subagent.tail", "session_id"))
        assertEquals(CHILD, h.transport.last("subagent.tail", "subagent_id"))
        assertEquals(SubagentWatch(ROW, tail = "step 1", available = true), h.watch)
    }

    @Test
    fun theTranscriptFileHeaderIsLeftOut() = runTest {
        val h = Harness(this, listOf(child()))
        val text = "=== Hermes subagent live transcript ===\\ndelegation: d-1\\ngoal: count files\\n================\\n14:10:09 tool | -> terminal(ls)\\n"
        h.answer("subagent.tail", """{"available":true,"text":"$text"}""")
        h.subagents.open(ROW)
        runCurrent()

        assertEquals("14:10:09 tool | -> terminal(ls)", h.watch?.tail)
    }

    @Test
    fun aRunningChildIsReadAgainEveryPollUntilItEndsThenOnceMore() = runTest {
        val h = Harness(this, listOf(child()))
        h.answer("subagent.tail", """{"available":true,"text":"step 1"}""")
        h.subagents.open(ROW)
        runCurrent()
        advanceTimeBy(ChatSubagents.POLL_MS)
        runCurrent()
        assertEquals("read again while the child runs", 2, h.transport.count("subagent.tail"))

        h.setRow(SubagentStatus.Done)
        h.answer("subagent.tail", """{"available":true,"text":"step 1\nstep 2"}""")
        advanceTimeBy(ChatSubagents.POLL_MS)
        runCurrent()
        assertEquals("one read after the end", 3, h.transport.count("subagent.tail"))
        assertEquals("step 1\nstep 2", h.watch?.tail)

        advanceTimeBy(ChatSubagents.POLL_MS * 5)
        runCurrent()
        assertEquals("then the reads stop", 3, h.transport.count("subagent.tail"))
    }

    @Test
    fun aChildThatIsAlreadyDoneIsReadOnceOnly() = runTest {
        val h = Harness(this, listOf(child(SubagentStatus.Done)))
        h.answer("subagent.tail", """{"available":true,"text":"all done"}""")
        h.subagents.open(ROW)
        runCurrent()
        advanceTimeBy(ChatSubagents.POLL_MS * 5)
        runCurrent()

        assertEquals(1, h.transport.count("subagent.tail"))
        assertEquals("all done", h.watch?.tail)
    }

    @Test
    fun aDroppedTranscriptKeepsTheTextReadLast() = runTest {
        val h = Harness(this, listOf(child()))
        h.answer("subagent.tail", """{"available":true,"text":"step 1"}""")
        h.subagents.open(ROW)
        runCurrent()

        h.setRow(SubagentStatus.Done)
        h.answer("subagent.tail", """{"available":false,"text":""}""")
        advanceTimeBy(ChatSubagents.POLL_MS)
        runCurrent()

        assertEquals(2, h.transport.count("subagent.tail"))
        assertEquals(SubagentWatch(ROW, tail = "step 1", available = true), h.watch)
    }

    @Test
    fun aFirstReadOfAChildThatWroteNothingYetShowsNothing() = runTest {
        val h = Harness(this, listOf(child()))
        h.answer("subagent.tail", """{"available":false,"text":""}""")
        h.subagents.open(ROW)
        runCurrent()

        assertEquals(SubagentWatch(ROW, tail = "", available = false), h.watch)
    }

    @Test
    fun aFirstReadThatFailsShowsNothingInsteadOfLoading() = runTest {
        val h = Harness(this, listOf(child()))
        h.transport.failing += "subagent.tail"
        h.subagents.open(ROW)
        runCurrent()

        assertEquals("", h.watch?.tail)
        assertTrue("a failed read is quiet", h.backend.toasts.isEmpty())
    }

    @Test
    fun aLaterReadThatFailsKeepsTheTextReadLast() = runTest {
        val h = Harness(this, listOf(child()))
        h.answer("subagent.tail", """{"available":true,"text":"step 1"}""")
        h.subagents.open(ROW)
        runCurrent()
        h.transport.failing += "subagent.tail"
        advanceTimeBy(ChatSubagents.POLL_MS)
        runCurrent()

        assertEquals(2, h.transport.count("subagent.tail"))
        assertEquals("step 1", h.watch?.tail)
    }

    @Test
    fun closeEndsTheReadsAndThePage() = runTest {
        val h = Harness(this, listOf(child()))
        h.answer("subagent.tail", """{"available":true,"text":"step 1"}""")
        h.subagents.open(ROW)
        runCurrent()
        h.subagents.close()
        advanceTimeBy(ChatSubagents.POLL_MS * 5)
        runCurrent()

        assertNull(h.watch)
        assertEquals(1, h.transport.count("subagent.tail"))
    }

    @Test
    fun aRowThatIsNotThereOpensNothingAndCallsNothing() = runTest {
        val h = Harness(this, listOf(child()))
        h.subagents.open("sub-nope")
        runCurrent()

        assertNull(h.watch)
        assertTrue(h.transport.calls.isEmpty())
    }

    @Test
    fun aRowWithoutAChildIdOpensThePageButReadsNothing() = runTest {
        val h = Harness(this, listOf(child(subagentId = null)))
        h.subagents.open(ROW)
        advanceTimeBy(ChatSubagents.POLL_MS * 3)
        runCurrent()

        assertEquals(SubagentWatch(ROW), h.watch)
        assertTrue(h.transport.calls.isEmpty())
    }

    @Test
    fun aRunningChildOpenedOfflineIsReadOnceTheConnectionIsBack() = runTest {
        val h = Harness(this, listOf(child()))
        h.answer("subagent.tail", """{"available":true,"text":"step 1"}""")
        h.offline(true)
        h.subagents.open(ROW)
        runCurrent()
        advanceTimeBy(ChatSubagents.POLL_MS * 2)
        runCurrent()
        assertTrue("nothing is asked offline", h.transport.calls.isEmpty())

        h.offline(false)
        advanceTimeBy(ChatSubagents.POLL_MS)
        runCurrent()
        assertEquals("step 1", h.watch?.tail)
    }

    @Test
    fun stopInterruptsTheOpenChildOfTheLiveSession() = runTest {
        val h = Harness(this, listOf(child()))
        h.answer("subagent.interrupt", """{"found":true}""")
        h.subagents.open(ROW)
        h.subagents.stop()
        runCurrent()

        assertEquals(1, h.transport.count("subagent.interrupt"))
        assertEquals(LIVE, h.transport.last("subagent.interrupt", "session_id"))
        assertEquals(CHILD, h.transport.last("subagent.interrupt", "subagent_id"))
        assertEquals(0, h.transport.count("session.interrupt"))
        assertEquals(listOf("Stopping the subagent"), h.backend.toasts)
    }

    @Test
    fun stopOnAChildThatEndedMeanwhileSaysSo() = runTest {
        val h = Harness(this, listOf(child()))
        h.answer("subagent.interrupt", """{"found":false}""")
        h.subagents.open(ROW)
        h.subagents.stop()
        runCurrent()

        assertEquals(listOf("The subagent is no longer running"), h.backend.toasts)
    }

    @Test
    fun steerSendsTheTrimmedTextToTheOpenChildAndReportsItTaken() = runTest {
        val h = Harness(this, listOf(child()))
        h.answer("subagent.steer", """{"status":"queued"}""")
        h.subagents.open(ROW)
        var taken: Boolean? = null
        h.subagents.steer("  also count folders ") { taken = it }
        runCurrent()

        assertEquals(true, taken)
        assertEquals(1, h.transport.count("subagent.steer"))
        assertEquals(LIVE, h.transport.last("subagent.steer", "session_id"))
        assertEquals(CHILD, h.transport.last("subagent.steer", "subagent_id"))
        assertEquals("also count folders", h.transport.last("subagent.steer", "text"))
        assertEquals(0, h.transport.count("session.steer"))
        assertEquals(listOf("Sent to the subagent"), h.backend.toasts)
    }

    @Test
    fun steerRejectedByAChildThatEndedIsNotTaken() = runTest {
        val h = Harness(this, listOf(child()))
        h.answer("subagent.steer", """{"status":"rejected"}""")
        h.subagents.open(ROW)
        var taken: Boolean? = null
        h.subagents.steer("more") { taken = it }
        runCurrent()

        assertEquals(false, taken)
        assertEquals(listOf("The subagent is no longer running"), h.backend.toasts)
    }

    @Test
    fun steerThatFailsIsNotTakenAndSaysWhy() = runTest {
        val h = Harness(this, listOf(child()))
        h.transport.failing += "subagent.steer"
        h.subagents.open(ROW)
        var taken: Boolean? = null
        h.subagents.steer("more") { taken = it }
        runCurrent()

        assertEquals(false, taken)
        assertEquals(listOf("Couldn’t reach the subagent: subagent.steer went away"), h.backend.toasts)
    }

    @Test
    fun aBlankSteerIsNotTakenAndCallsNothing() = runTest {
        val h = Harness(this, listOf(child()))
        h.subagents.open(ROW)
        var taken: Boolean? = null
        h.subagents.steer("   ") { taken = it }
        runCurrent()

        assertEquals(false, taken)
        assertEquals(0, h.transport.count("subagent.steer"))
    }

    @Test
    fun stopAndSteerWithNoPageOpenCallNothing() = runTest {
        val h = Harness(this, listOf(child()))
        h.subagents.stop()
        var taken: Boolean? = null
        h.subagents.steer("more") { taken = it }
        runCurrent()

        assertEquals(false, taken)
        assertTrue(h.transport.calls.isEmpty())
    }

    /** sw:2: the row of the open page is gone (a rebuild dropped it): neither action reaches the server. */
    @Test
    fun stopAndSteerOnARowThatIsGoneSinceThePageOpenedCallNothing() = runTest {
        val h = Harness(this, listOf(child()))
        h.answer("subagent.tail", """{"available":true,"text":"step 1"}""")
        h.subagents.open(ROW)
        runCurrent()
        h.dropRows()
        val reads = h.transport.count("subagent.tail")

        h.subagents.stop()
        var taken: Boolean? = null
        h.subagents.steer("more") { taken = it }
        runCurrent()

        assertEquals(false, taken)
        assertEquals(0, h.transport.count("subagent.interrupt"))
        assertEquals(0, h.transport.count("subagent.steer"))
        assertEquals(reads, h.transport.calls.size)
    }

    @Test
    fun stopAndSteerOfflineCallNothingAndSayWhy() = runTest {
        val h = Harness(this, listOf(child()))
        h.offline(true)
        h.subagents.open(ROW)
        h.subagents.stop()
        var taken: Boolean? = null
        h.subagents.steer("more") { taken = it }
        runCurrent()

        assertFalse(taken!!)
        assertTrue(h.transport.calls.isEmpty())
        assertEquals(listOf("Not connected to Hermes", "Not connected to Hermes"), h.backend.toasts)
    }

    private companion object {
        const val STORED = "s-1"
        const val LIVE = "live-1"
        const val ROW = "sub-sa-1"
        const val CHILD = "sa-1"

        fun obj(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject

        fun unexpected(): ChatBackend =
            Proxy.newProxyInstance(ChatBackend::class.java.classLoader, arrayOf(ChatBackend::class.java)) { _, m, _ ->
                error("unexpected ChatBackend.${m.name}")
            } as ChatBackend
    }
}
