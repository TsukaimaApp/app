package app.tsukaima.domain.chat

import app.tsukaima.data.api.HermesJson
import app.tsukaima.data.gateway.Frame
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Baseline rules of [ChatReducer]'s request cards and small session events that a fix for the low reducer findings
 * (LER-7 the 1.0 title in `session.info`, LER-8 the blank `thinking.delta`, pr:F5 answered cards kept on a
 * `request.cancel {reason: resolved}`, pr:F6 the approval `description`) must keep:
 *
 * - `request.cancel` removes an unanswered approval, clarify or masked-prompt card by its server-request id, and the
 *   status falls back to Thinking, or to the next card still waiting;
 * - `approval.cancelled` drops approval cards by their `request_id` (not the server-request id);
 * - an approval card is built from `command`, `tool_name` and the offered `choices`;
 * - `session.title` sets the title (and the stored session id it names);
 * - a non-blank `thinking.delta` from Idle goes to Thinking.
 *
 * Deliberately not pinned: what `request.cancel` does to an already-answered card, what a blank `thinking.delta`
 * does, and whether `session.info` carries a title. Those are what the fixes change.
 */
class ChatReducerRequestCardsBaselineTest {
    private val sid = "d4fb0dea"
    private val flair: () -> String = { "flair" }

    private fun obj(s: String) = HermesJson.parseToJsonElement(s).jsonObject

    private fun ev(type: String, payload: String = "{}", session: String = sid) =
        Frame.Event(type, session, null, obj(payload))

    private fun srq(id: String, method: String, params: String) = Frame.ServerRequest(id, method, obj(params))

    private fun approval(id: String, requestId: String, command: String = "rm -rf /tmp/x", extra: String = "") =
        srq(id, "approval", """{"session_id":"$sid","request_id":"$requestId","command":"$command","tool_name":"terminal"$extra}""")

    private fun clarify(id: String) = srq(
        id, "clarify",
        """{"session_id":"$sid","questions":[{"qid":"q1","question":"Which disk?","choices":["sda","sdb"]}]}""",
    )

    private fun sudo(id: String) = srq(id, "sudo", """{"session_id":"$sid","command":"apt update","prompt":"[sudo] password:"}""")

    private fun ChatState.feed(vararg frames: Frame): ChatState =
        frames.fold(this) { s, f -> ChatReducer.reduce(s, f, flair) }

    private val live = ChatState(liveSessionId = sid)

    // ---- request.cancel ------------------------------------------------------------------------

    @Test
    fun `request cancel removes an unanswered approval card and the status goes back to thinking`() {
        val waiting = live.feed(approval("srq-1", "req-1"))
        assertEquals(AgentStatus.Approval, waiting.status)

        val after = waiting.feed(ev("request.cancel", """{"id":"srq-1","method":"approval","reason":"cancelled"}"""))

        assertTrue("the approval card is gone: ${after.items}", after.items.none { it.id == "srq-1" })
        assertEquals(AgentStatus.Thinking("flair"), after.status)
    }

    @Test
    fun `request cancel removes an unanswered clarify card`() {
        val waiting = live.feed(clarify("srq-2"))
        assertEquals(AgentStatus.Question, waiting.status)

        val after = waiting.feed(ev("request.cancel", """{"id":"srq-2","method":"clarify"}"""))

        assertTrue(after.items.none { it is ChatItem.Clarify })
        assertEquals(AgentStatus.Thinking("flair"), after.status)
    }

    @Test
    fun `request cancel removes an unanswered masked prompt card`() {
        val waiting = live.feed(sudo("srq-3"))
        assertEquals(AgentStatus.Secret(SecretKind.Sudo), waiting.status)

        val after = waiting.feed(ev("request.cancel", """{"id":"srq-3","method":"sudo"}"""))

        assertTrue(after.items.none { it is ChatItem.SecretPrompt })
        assertEquals(AgentStatus.Thinking("flair"), after.status)
    }

    @Test
    fun `request cancel of one card keeps the others and the status follows the card still waiting`() {
        val waiting = live.feed(approval("srq-1", "req-1"), clarify("srq-2"))
        assertEquals(AgentStatus.Approval, waiting.status)

        val after = waiting.feed(ev("request.cancel", """{"id":"srq-1"}"""))

        assertEquals(listOf("srq-2"), after.items.map { it.id })
        assertEquals(AgentStatus.Question, after.status)
    }

    @Test
    fun `request cancel for an unknown id or without an id changes nothing`() {
        val waiting = live.feed(approval("srq-1", "req-1"))

        assertSame(waiting, waiting.feed(ev("request.cancel", """{"id":"srq-404"}""")))
        assertSame(waiting, waiting.feed(ev("request.cancel", """{}""")))
    }

    // ---- approval.cancelled --------------------------------------------------------------------

    @Test
    fun `approval cancelled drops the approval cards whose request id it lists and keeps the rest`() {
        val waiting = live.feed(approval("srq-1", "req-1"), approval("srq-2", "req-2", command = "reboot"))

        val after = waiting.feed(ev("approval.cancelled", """{"request_ids":["req-1"]}"""))

        assertEquals(listOf("srq-2"), after.items.map { it.id })
        assertEquals("another approval still waits", AgentStatus.Approval, after.status)

        val cleared = after.feed(ev("approval.cancelled", """{"request_ids":["req-2"]}"""))
        assertTrue(cleared.items.isEmpty())
        assertEquals(AgentStatus.Thinking("flair"), cleared.status)
    }

    @Test
    fun `approval cancelled matches the request id, not the server request id`() {
        val waiting = live.feed(approval("srq-1", "req-1"))

        assertSame(waiting, waiting.feed(ev("approval.cancelled", """{"request_ids":["srq-1"]}""")))
        assertSame(waiting, waiting.feed(ev("approval.cancelled", """{}""")))
    }

    // ---- the approval card ---------------------------------------------------------------------

    @Test
    fun `an approval card is built from command, tool name and the offered choices`() {
        val s = live.feed(
            approval("srq-7", "req-7", command = "git push --force", extra = ""","choices":["once","session","deny"]"""),
        )

        assertEquals(
            listOf(
                ChatItem.Approval(
                    id = "srq-7",
                    requestId = "req-7",
                    command = "git push --force",
                    toolName = "terminal",
                    answered = false,
                    allowSession = true,
                    allowAlways = false,
                ),
            ),
            s.items,
        )
        assertEquals(AgentStatus.Approval, s.status)
    }

    @Test
    fun `an approval card with only once and deny offers neither session nor always`() {
        val card = live.feed(approval("srq-8", "req-8", extra = ""","choices":["once","deny"]""")).items.single() as ChatItem.Approval

        assertFalse(card.allowSession)
        assertFalse(card.allowAlways)
    }

    @Test
    fun `an approval card without choices offers session and always as the server derives them`() {
        val card = live.feed(approval("srq-9", "req-9")).items.single() as ChatItem.Approval

        assertTrue(card.allowSession)
        assertTrue(card.allowAlways)
    }

    @Test
    fun `an approval card without command or tool name has empty strings for them`() {
        val card = live.feed(srq("srq-10", "approval", """{"session_id":"$sid","request_id":"req-10"}"""))
            .items.single() as ChatItem.Approval

        assertEquals("", card.command)
        assertEquals("", card.toolName)
        assertEquals("req-10", card.requestId)
    }

    // ---- session.title -------------------------------------------------------------------------

    @Test
    fun `session title sets the title and the stored session id it names`() {
        val s = live.feed(ev("session.title", """{"title":"Kernel check","session_id":"20261212_080000_abc"}"""))

        assertEquals("Kernel check", s.title)
        assertEquals("20261212_080000_abc", s.storedSessionId)
    }

    @Test
    fun `session title without a title or session id keeps what is known`() {
        val known = live.copy(title = "Old title", storedSessionId = "stored-1")

        val s = known.feed(ev("session.title", """{"session_id":""}"""))

        assertEquals("Old title", s.title)
        assertEquals("stored-1", s.storedSessionId)
    }

    @Test
    fun `a later session title replaces the earlier one`() {
        val s = live.feed(
            ev("session.title", """{"title":"First"}"""),
            ev("session.title", """{"title":"Renamed"}"""),
        )

        assertEquals("Renamed", s.title)
    }

    // ---- thinking.delta ------------------------------------------------------------------------

    @Test
    fun `a non blank thinking delta from idle goes to thinking`() {
        assertEquals(AgentStatus.Idle, live.status)

        val s = live.feed(ev("thinking.delta", """{"text":"pondering"}"""))

        assertEquals(AgentStatus.Thinking("flair"), s.status)
        assertEquals("a thinking delta adds no row", live.items, s.items)
    }
}
