package app.tsukaima.domain.chat

import kotlinx.serialization.json.jsonObject
import app.tsukaima.data.api.HermesJson
import app.tsukaima.data.gateway.Frame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

/**
 * Where a turn starts when a failed ("Not sent") echo sits below it (sm-b52): [startsTurn] is the one test, read by
 * the reducer's turn end and by [TranscriptRows.build]. The status after a failed resume with open request cards
 * (sm-b51) is not fixed here: it needs an entry of its own called from `ChatReconnector`.
 */
class ChatReducerRestoreAndTurnStartTest {
    private val sid = "d4fb0dea"
    private val flair: () -> String = { "flair" }
    private val zone = ZoneId.of("Europe/Warsaw")

    private fun obj(s: String) = HermesJson.parseToJsonElement(s).jsonObject

    private fun ev(type: String, payload: String = "{}", seq: Long? = null) = Frame.Event(type, sid, seq, obj(payload))

    private fun ChatState.feed(vararg frames: Frame): ChatState =
        frames.fold(this) { s, f -> ChatReducer.reduce(s, f, flair) }

    private val live = ChatState(liveSessionId = sid)

    private fun user(id: String, failed: Boolean = false) = ChatItem.UserMessage(id, "q", failed = failed)
    private fun thought(id: String) = ChatItem.AssistantMessage(id, "", streaming = false, reasoning = "thinking")
    private fun reply(id: String) = ChatItem.AssistantMessage(id, "answer", streaming = false, reasoning = null)
    private fun tool(id: String) = ChatItem.ToolCall(id, "terminal", "ls", null, ToolStatus.Done, null, null, null)

    private fun keys(items: List<ChatItem>) = TranscriptRows.build(items, emptySet(), zone).map { it.key }

    @Test
    fun startsTurnHoldsOnlyForASentUserMessage() {
        assertTrue(user("u").startsTurn())
        assertEquals(false, user("f", failed = true).startsTurn())
        assertEquals(false, ChatItem.UserMessage("q", "q", queued = true).startsTurn())
        assertEquals(false, ChatItem.UserMessage("s", "q", steer = true).startsTurn())
        assertEquals(false, reply("a").startsTurn())
    }

    @Test
    fun anInterruptedEndMarksTheLiveTurnsRunningToolInterruptedWhenAFailedEchoSitsBelowIt() {
        val running = ChatReducer.onSubmitted(live, "start the backup", "u-1", flair).feed(
            ev("message.start", seq = 1),
            ev("tool.start", """{"tool_id":"call_1","name":"terminal"}""", 2),
        )
        // A send made while the turn ran did not reach the server: its "Not sent" bubble is below the running tool.
        val withFailed = running.copy(items = running.items + ChatItem.UserMessage("u-2", "and the logs", failed = true))

        val s = withFailed.feed(ev("message.complete", """{"text":"","status":"interrupted"}""", 3))

        assertEquals(ToolStatus.Interrupted, (s.items.single { it.id == "call_1" } as ChatItem.ToolCall).status)
        val echo = s.items.single { it.id == "u-2" } as ChatItem.UserMessage
        assertTrue("the failed echo stays failed", echo.failed)
        assertEquals(AgentStatus.Idle, s.status)
    }

    @Test
    fun theLiveTurnsStepsAreNotFoldedWhenAFailedEchoSitsBelowThem() {
        val items = listOf(user("u1"), thought("r1"), tool("t1"), tool("t2"), user("f1", failed = true))

        assertEquals(listOf("u1", "r1", "t1", "t2", "f1"), keys(items))
    }

    @Test
    fun whenTheLastBubbleIsAFailedEchoTheTurnAboveItStaysUnfoldedAndOlderTurnsFold() {
        val items = listOf(
            user("u0"), tool("t0"), tool("t00"), tool("t000"), reply("a0"),
            user("u1"), tool("t1"), tool("t2"), tool("t3"), reply("a1"),
            user("f1", failed = true),
        )

        assertEquals(listOf("u0", "steps-t0", "a0", "u1", "t1", "t2", "t3", "a1", "f1"), keys(items))
    }
}
