package app.tsukaima.domain.chat

import kotlinx.serialization.json.jsonObject
import app.tsukaima.data.api.HermesJson
import app.tsukaima.data.gateway.Frame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Baseline rules of [ChatReducer]'s turn status that the explicit turn-status work and the voice turn claim must keep
 * as they are today:
 *
 * - [ChatReducer.onConnectionRestored] with no request card open goes from Offline to Idle and leaves the items as
 *   they were;
 * - the "Model fallback" warning line sets [ChatState.fallback]; the "Primary model restored" line,
 *   [ChatReducer.onModelChosen] and a bind to a new live session id clear it;
 * - an interrupted `message.complete` marks the still-running tools of the turn Interrupted, when every user message
 *   above is a sent one (an older turn's tool row is left alone);
 * - a queued echo stays below the rows the live turn adds.
 *
 * Deliberately not pinned: where a turn starts when a failed ("Not sent") echo sits above it, and how
 * [TranscriptRows] folds the rows. Both may change.
 */
class ChatReducerTurnStatusBaselineTest {
    private val sid = "d4fb0dea"
    private val flair: () -> String = { "flair" }

    private fun obj(s: String) = HermesJson.parseToJsonElement(s).jsonObject

    private fun ev(type: String, payload: String = "{}", seq: Long? = null, session: String = sid) =
        Frame.Event(type, session, seq, obj(payload))

    private fun ChatState.feed(vararg frames: Frame): ChatState =
        frames.fold(this) { s, f -> ChatReducer.reduce(s, f, flair) }

    private val live = ChatState(liveSessionId = sid)

    // ---- connection restored -------------------------------------------------------------------

    @Test
    fun aConnectionRestoredWithNoOpenCardGoesFromOfflineToIdleWithTheItemsUnchanged() {
        val items = listOf(
            ChatItem.UserMessage("u-1", "uptime?", rowId = 1),
            ChatItem.ToolCall("call_1", "terminal", null, null, ToolStatus.Done, "up 3 days", 0, 0.1),
            ChatItem.AssistantMessage("a-4", "Up for 3 days.", streaming = false, reasoning = null, rowId = 2),
            ChatItem.Notice("n-5", "careful", warning = true),
        )
        val offline = live.copy(items = items, status = AgentStatus.Offline)

        val restored = ChatReducer.onConnectionRestored(offline)

        assertEquals(AgentStatus.Idle, restored.status)
        assertEquals(items, restored.items)
    }

    @Test
    fun aFinishedTurnThatWentOfflineAndCameBackIsIdleWithTheSameItems() {
        val ended = ChatReducer.onSubmitted(live, "uptime?", "u-1", flair).feed(
            ev("message.start", seq = 1),
            ev("tool.start", """{"tool_id":"call_1","name":"terminal"}""", 2),
            ev("tool.complete", """{"tool_id":"call_1","name":"terminal","result":{"output":"up 3 days","exit_code":0,"error":null}}""", 3),
            ev("message.delta", """{"text":"Up for 3 days."}""", 4),
            ev("message.complete", """{"text":"Up for 3 days.","status":"complete"}""", 5),
        )
        assertEquals(AgentStatus.Idle, ended.status)

        val offline = ChatReducer.onConnectionLost(ended)
        assertEquals(AgentStatus.Offline, offline.status)
        val restored = ChatReducer.onConnectionRestored(offline)

        assertEquals(AgentStatus.Idle, restored.status)
        assertEquals(ended.items, restored.items)
    }

    // ---- model fallback mark -------------------------------------------------------------------

    private val fallbackLine =
        "⚠️ Model fallback: no-such-model-tsukaima-probe via custom unavailable (model not found); using deepseek-v4.1-flash-1017 via custom."
    private val restoredLine =
        "✅ Primary model restored: no-such-model-tsukaima-probe via custom; fallback deepseek-v4.1-flash-1017 via custom is no longer active."

    private fun fellBack(): ChatState =
        live.copy(model = "no-such-model-tsukaima-probe").feed(ev("status.update", """{"kind":"lifecycle","text":"$fallbackLine"}""", 12))

    @Test
    fun theModelFallbackLineSetsFallbackAndShowsAWarningNotice() {
        assertFalse(live.fallback)

        val s = fellBack()

        assertTrue(s.fallback)
        val notice = s.items.last() as ChatItem.Notice
        assertTrue(notice.warning)
        assertFalse(notice.error)
        assertTrue(notice.text, notice.text.startsWith("Model fallback: no-such-model-tsukaima-probe"))
    }

    @Test
    fun thePrimaryModelRestoredLineClearsFallbackWithAQuietNotice() {
        val s = fellBack().feed(ev("status.update", """{"kind":"lifecycle","text":"$restoredLine"}""", 16))

        assertFalse(s.fallback)
        val notice = s.items.last() as ChatItem.Notice
        assertFalse(notice.warning)
        assertFalse(notice.error)
        assertTrue(notice.text, notice.text.startsWith("Primary model restored:"))
    }

    @Test
    fun choosingAModelClearsFallbackAndSetsTheModel() {
        val s = ChatReducer.onModelChosen(fellBack(), "deepseek-v4.1-flash-1017")

        assertFalse(s.fallback)
        assertEquals("deepseek-v4.1-flash-1017", s.model)
    }

    @Test
    fun bindingToANewLiveSessionIdClearsFallback() {
        val s = ChatReducer.onSessionBound(fellBack(), "77aa01c2", null)

        assertEquals("77aa01c2", s.liveSessionId)
        assertFalse(s.fallback)
    }

    // ---- interrupted turn end ------------------------------------------------------------------

    @Test
    fun anInterruptedMessageCompleteWithOnlySentEchoesMarksThisTurnsRunningToolsInterruptedAndNoOlderOnes() {
        // Turn 1 ends normally while its tool row never got a tool.complete: it stays Running.
        val first = ChatReducer.onSubmitted(live, "start the backup", "u-1", flair).feed(
            ev("message.start", seq = 1),
            ev("tool.start", """{"tool_id":"call_1","name":"terminal"}""", 2),
            ev("message.complete", """{"text":"Started it.","status":"complete"}""", 3),
        )
        assertEquals(ToolStatus.Running, (first.items.single { it.id == "call_1" } as ChatItem.ToolCall).status)

        val s = ChatReducer.onSubmitted(first, "now sleep", "u-2", flair).feed(
            ev("message.start", seq = 4),
            ev("tool.start", """{"tool_id":"call_2","name":"terminal"}""", 5),
            ev("tool.start", """{"tool_id":"call_3","name":"read_file"}""", 6),
            ev("tool.complete", """{"tool_id":"call_3","name":"read_file","result":{"output":"ok","exit_code":0,"error":null}}""", 7),
            ev("message.complete", """{"text":"","status":"interrupted"}""", 8),
        )

        assertTrue("only sent echoes", s.items.filterIsInstance<ChatItem.UserMessage>().none { it.queued || it.failed || it.steer })
        assertEquals(AgentStatus.Idle, s.status)
        fun tool(id: String) = (s.items.single { it.id == id } as ChatItem.ToolCall).status
        assertEquals(ToolStatus.Interrupted, tool("call_2"))
        assertEquals("a finished tool of the turn keeps its status", ToolStatus.Done, tool("call_3"))
        assertEquals("an older turn's tool row is not this turn's", ToolStatus.Running, tool("call_1"))
    }

    // ---- queued echo placement -----------------------------------------------------------------

    @Test
    fun aQueuedEchoStaysBelowTheRowsTheLiveTurnAdds() {
        val running = ChatReducer.onSubmitted(live, "first", "u-1", flair).feed(ev("message.start", seq = 1))
        val queued = ChatReducer.onSubmitted(running, "second", "u-2", flair, queued = true)
        assertEquals("u-2", queued.items.last().id)

        val s = queued.feed(
            ev("tool.start", """{"tool_id":"call_1","name":"terminal"}""", 2),
            ev("tool.complete", """{"tool_id":"call_1","name":"terminal","result":{"output":"ok","exit_code":0,"error":null}}""", 3),
            ev("message.delta", """{"text":"Done with the first."}""", 4),
            ev("status.update", """{"kind":"warn","text":"careful"}""", 5),
        )

        val echo = s.items.last() as ChatItem.UserMessage
        assertEquals("u-2", echo.id)
        assertTrue(echo.queued)
        assertEquals(listOf("u-1", "call_1"), s.items.take(2).map { it.id })
        val reply = s.items.indexOfFirst { it is ChatItem.AssistantMessage && it.text == "Done with the first." }
        val notice = s.items.indexOfFirst { it is ChatItem.Notice }
        assertTrue("the reply is above the queued echo", reply in 0 until s.items.lastIndex)
        assertTrue("the notice is above the queued echo", notice in 0 until s.items.lastIndex)
        assertEquals("u-2 appears once", 1, s.items.count { it.id == "u-2" })
    }
}
