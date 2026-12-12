package app.tsukaima.domain.chat

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import app.tsukaima.data.api.HermesJson
import app.tsukaima.data.gateway.Frame
import app.tsukaima.data.gateway.HistoryResult
import app.tsukaima.data.gateway.JsonRpc
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatReducerTest {
    private val sid = "d4fb0dea"
    private var flairCalls = 0
    private val flair: () -> String = { "flair-${++flairCalls}" }

    private fun obj(s: String) = HermesJson.parseToJsonElement(s).jsonObject

    private fun ev(type: String, payload: String = "{}", seq: Long? = null, session: String = sid) =
        Frame.Event(type, session, seq, obj(payload))

    private fun ChatState.feed(vararg frames: Frame): ChatState =
        frames.fold(this) { s, f -> ChatReducer.reduce(s, f, flair) }

    private val live = ChatState(liveSessionId = sid)

    private val approvalRequest = Frame.ServerRequest(
        id = "srq-1",
        method = "approval",
        params = obj(
            """{"session_id":"$sid","request_id":"req-9","command":"rm -rf /tmp/x",
               "tool_name":"terminal","choices":["once","session","always","deny"]}""",
        ),
    )

    // README §2 history fixture: user, reasoning-only assistant, tool row (no output), final assistant.
    private val historyJson = """
        {"count":4,"messages":[
          {"role":"user","text":"what kernel is this box running?","timestamp":1760955300.5,"row_id":1},
          {"role":"assistant","text":"","reasoning":"I should run uname -a","timestamp":1760955301.0,"row_id":2},
          {"role":"tool","text":"","name":"terminal","context":"uname -a","args":{"command":"uname -a"},
           "tool_call_id":"terminal:0","row_id":3},
          {"role":"assistant","text":"The kernel version is **6.17.2-1-pve** (Proxmox).","row_id":4}
        ]}
    """.trimIndent()

    @Test
    fun historyMapsRoles() {
        val messages = HermesJson.decodeFromString(HistoryResult.serializer(), historyJson).messages
        val items = ChatReducer.fromHistory(messages)

        assertEquals(4, items.size)
        val user = items[0] as ChatItem.UserMessage
        assertEquals("what kernel is this box running?", user.text)
        assertEquals("h-1", user.id)

        // The reasoning that led to the tool call keeps its place above the tool row.
        val thought = items[1] as ChatItem.AssistantMessage
        assertEquals("", thought.text)
        assertEquals("I should run uname -a", thought.reasoning)
        assertFalse(thought.streaming)
        assertEquals("h-2", thought.id)
        assertEquals(2L, thought.rowId)

        val tool = items[2] as ChatItem.ToolCall
        assertEquals("terminal", tool.name)
        assertEquals("uname -a", tool.context)
        assertEquals(ToolStatus.Done, tool.status)
        assertNull(tool.output)
        assertEquals("the tool-call id, as the live row has it", "terminal:0", tool.id)

        val reply = items[3] as ChatItem.AssistantMessage
        assertTrue(reply.text.startsWith("The kernel"))
        assertFalse(reply.streaming)
        assertEquals("h-4", reply.id)
    }

    @Test
    fun deltaStreamAccumulates() {
        val s = live.feed(
            ev("message.start", seq = 1),
            ev("message.delta", """{"text":"The kernel "}""", 2),
            ev("message.delta", """{"text":"version is "}""", 3),
            ev("message.delta", """{"text":"6.17"}""", 4),
        )
        val assistants = s.items.filterIsInstance<ChatItem.AssistantMessage>()
        assertEquals(1, assistants.size)
        assertEquals("The kernel version is 6.17", assistants[0].text)
        assertTrue(assistants[0].streaming)
        assertEquals("a-1", assistants[0].id)
        assertEquals(AgentStatus.Replying, s.status)
    }

    @Test
    fun completeFinalizesText() {
        val s = live.feed(
            ev("message.start", seq = 1),
            ev("reasoning.delta", """{"text":"Let me check "}""", 2),
            ev("reasoning.delta", """{"text":"uname."}""", 3),
            ev("message.delta", """{"text":"The kernel"}""", 4),
            ev("message.complete", """{"text":"The kernel version is **6.17.2-1-pve**.","usage":{}}""", 5),
        )
        val a = s.items.single() as ChatItem.AssistantMessage
        assertEquals("The kernel version is **6.17.2-1-pve**.", a.text)
        assertFalse(a.streaming)
        assertEquals("Let me check uname.", a.reasoning)
        assertEquals(AgentStatus.Idle, s.status)

        // Empty payload text keeps the streamed text.
        val kept = live.feed(
            ev("message.start", seq = 1),
            ev("message.delta", """{"text":"streamed"}""", 2),
            ev("message.complete", """{"text":""}""", 3),
        )
        assertEquals("streamed", (kept.items.single() as ChatItem.AssistantMessage).text)
    }

    @Test
    fun toolStartCompleteFlipsStatus() {
        val generating = live.feed(
            ev("message.start", seq = 1),
            ev("tool.generating", """{"name":"terminal"}""", 2),
        )
        assertEquals(AgentStatus.Tool("shell command"), generating.status)
        assertEquals("Running shell command", generating.status.label)

        val started = generating.feed(
            ev(
                "tool.start",
                """{"tool_id":"terminal:0","name":"terminal","context":"uname -a","args":{"command":"uname -a"}}""",
                3,
            ),
        )
        assertEquals(AgentStatus.Tool("shell command"), started.status)
        val running = started.items.filterIsInstance<ChatItem.ToolCall>().single()
        assertEquals("terminal:0", running.id)
        assertEquals(ToolStatus.Running, running.status)
        assertEquals("uname -a", running.context)

        val done = started.feed(
            ev(
                "tool.complete",
                """{"tool_id":"terminal:0","name":"terminal","args":{"command":"uname -a"},"duration_s":0.186,
                   "result":{"output":"Linux claude 6.17.2-1-pve","exit_code":0,"error":null}}""",
                4,
            ),
        )
        val tool = done.items.filterIsInstance<ChatItem.ToolCall>().single()
        assertEquals(ToolStatus.Done, tool.status)
        assertEquals(0, tool.exitCode)
        assertEquals("Linux claude 6.17.2-1-pve", tool.output)
        assertEquals(0.186, tool.durationS!!, 1e-9)
    }

    @Test
    fun visionAnalyzeCarriesItsImageUrl() {
        val started = live.feed(
            ev(
                "tool.start",
                """{"tool_id":"v1","name":"vision_analyze","context":"what is on screen",
                   "args":{"image_url":"~/.hermes/screenshots/s1.png","question":"what is on screen"}}""",
                1,
            ),
        )
        assertEquals("~/.hermes/screenshots/s1.png", (started.items.single() as ChatItem.ToolCall).imageUrl)

        // Completion keeps it (its own args may be absent).
        val done = started.feed(ev("tool.complete", """{"tool_id":"v1","name":"vision_analyze","result":{"output":"a cat"}}""", 2))
        val tool = done.items.single() as ChatItem.ToolCall
        assertEquals("~/.hermes/screenshots/s1.png", tool.imageUrl)
        assertEquals(ToolStatus.Done, tool.status)
        assertEquals("a cat", tool.output)

        // A completion with no start fills it from its own args; the raw string is kept as sent.
        val late = live.feed(
            ev(
                "tool.complete",
                """{"tool_id":"v2","name":"vision_analyze","args":{"image_url":"file:///root/.hermes/images/a.png"},"result":{"output":"x"}}""",
                3,
            ),
        )
        assertEquals("file:///root/.hermes/images/a.png", (late.items.single() as ChatItem.ToolCall).imageUrl)

        // Only vision_analyze: another tool's image_url arg, or a missing or non-string one, carries nothing.
        val other = live.feed(
            ev("tool.start", """{"tool_id":"b1","name":"browser_vision","args":{"image_url":"/tmp/x.png"}}""", 4),
            ev("tool.start", """{"tool_id":"v3","name":"vision_analyze","args":{"question":"?"}}""", 5),
            ev("tool.start", """{"tool_id":"v4","name":"vision_analyze","args":{"image_url":42}}""", 6),
        )
        assertEquals(listOf<String?>(null, null, null), other.items.filterIsInstance<ChatItem.ToolCall>().map { it.imageUrl })
    }

    @Test
    fun toolFailureMarksFailed() {
        val s = live.feed(
            ev("message.start", seq = 1),
            ev("tool.start", """{"tool_id":"terminal:0","name":"terminal","context":"false"}""", 2),
            ev(
                "tool.complete",
                """{"tool_id":"terminal:0","name":"terminal","duration_s":0.01,
                   "result":{"output":"","exit_code":1,"error":null}}""",
                3,
            ),
        )
        val tool = s.items.filterIsInstance<ChatItem.ToolCall>().single()
        assertEquals(ToolStatus.Failed, tool.status)
        assertEquals(1, tool.exitCode)
    }

    @Test
    fun approvalAppendsCardAndStatus() {
        val s = live.feed(ev("message.start", seq = 1), approvalRequest)
        val card = s.items.filterIsInstance<ChatItem.Approval>().single()
        assertEquals("srq-1", card.id)
        assertEquals("req-9", card.requestId)
        assertEquals("rm -rf /tmp/x", card.command)
        assertEquals("terminal", card.toolName)
        assertFalse(card.answered)
        assertEquals(AgentStatus.Approval, s.status)
    }

    @Test
    fun approvalAnsweredOnce() {
        val pending = live.feed(ev("message.start", seq = 1), approvalRequest)
        val once = ChatReducer.onApprovalAnswered(pending, "srq-1", flair)
        val twice = ChatReducer.onApprovalAnswered(once, "srq-1", flair)

        val cards = twice.items.filterIsInstance<ChatItem.Approval>()
        assertEquals(1, cards.size)
        assertTrue(cards[0].answered)
        assertTrue(twice.status is AgentStatus.Thinking)
        assertEquals(once, twice)
    }

    private fun clarifyRequest(id: String = "srq-q", session: String = sid) = Frame.ServerRequest(
        id = id,
        method = "clarify",
        params = obj(
            """{"session_id":"$session","questions":[
                 {"qid":"q1","question":"Which colour?","choices":["red","green","blue"],"multi_select":false},
                 {"qid":"q2","question":"Toppings?","choices":["a","b"],"multi_select":true},
                 {"qid":"q3","question":"Anything else?","choices":null}
               ]}""",
        ),
    )

    @Test
    fun clarifyAppendsCardAndStatus() {
        val s = live.feed(ev("message.start", seq = 1), clarifyRequest())
        val card = s.items.filterIsInstance<ChatItem.Clarify>().single()
        assertEquals("srq-q", card.id)
        assertFalse(card.answered)
        assertEquals(
            listOf(
                ClarifyQuestion("q1", "Which colour?", listOf("red", "green", "blue"), multiSelect = false),
                ClarifyQuestion("q2", "Toppings?", listOf("a", "b"), multiSelect = true),
                ClarifyQuestion("q3", "Anything else?", null, multiSelect = false),
            ),
            card.questions,
        )
        assertEquals(AgentStatus.Question, s.status)
        assertEquals("Waiting for your answer", AgentStatus.Question.label)
        assertEquals(StatusTone.Amber, AgentStatus.Question.tone)
        assertFalse(AgentStatus.Question.pulsing)
        // Another live session's question, and a replay of the same id, are ignored.
        assertEquals(s, s.feed(clarifyRequest("srq-other", session = "ffffffff"), clarifyRequest()))
    }

    @Test
    fun clarifyCancelRemovesCard() {
        val pending = live.feed(ev("message.start", seq = 1), clarifyRequest())
        val s = pending.feed(ev("request.cancel", """{"id":"srq-q","method":"clarify","reason":"timeout"}""", 2))
        assertTrue(s.items.none { it is ChatItem.Clarify })
        assertTrue(s.status is AgentStatus.Thinking)
    }

    @Test
    fun clarifyAnsweredOnce() {
        val pending = live.feed(ev("message.start", seq = 1), clarifyRequest())
        val answers = mapOf("q1" to "red", "q2" to null, "q3" to null)
        val once = ChatReducer.onClarifyAnswered(pending, "srq-q", answers, flair)
        val twice = ChatReducer.onClarifyAnswered(once, "srq-q", mapOf("q1" to "blue"), flair)

        val card = twice.items.filterIsInstance<ChatItem.Clarify>().single()
        assertTrue(card.answered)
        assertEquals(answers, card.answers)
        assertTrue(twice.status is AgentStatus.Thinking)
        assertEquals(once, twice)
    }

    @Test
    fun turnErrorDropsUnansweredClarify() {
        val s = live.feed(ev("message.start", seq = 1), clarifyRequest(), ev("error", """{"message":"boom"}""", 2))
        assertTrue(s.items.none { it is ChatItem.Clarify })
        assertEquals(AgentStatus.Idle, s.status)
    }

    @Test
    fun requestCancelRemovesApproval() {
        val pending = live.feed(ev("message.start", seq = 1), approvalRequest)
        val s = pending.feed(
            ev("request.cancel", """{"id":"srq-1","method":"approval","reason":"timeout"}""", 2),
        )
        assertTrue(s.items.none { it is ChatItem.Approval })
        assertTrue(s.status !is AgentStatus.Approval)
    }

    @Test
    fun closeDuringStreamKeepsPartialText() {
        val streaming = live.feed(
            ev("message.start", seq = 1),
            ev("message.delta", """{"text":"The kernel ver"}""", 2),
        )
        val lost = ChatReducer.onConnectionLost(streaming)
        val a = lost.items.single() as ChatItem.AssistantMessage
        assertEquals("The kernel ver", a.text)
        assertFalse(a.streaming)
        assertEquals(AgentStatus.Offline, lost.status)

        val restored = ChatReducer.onConnectionRestored(lost)
        assertEquals(AgentStatus.Idle, restored.status)
        assertEquals(lost.items, restored.items)
    }

    @Test
    fun aSameLiveReconnectWhileTheTurnRunsContinuesTheCutReplyInOneBubble() {
        val cut = ChatReducer.onConnectionLost(
            ChatReducer.onSubmitted(live, "explain", "u-1", flair).feed(
                ev("message.start", seq = 1),
                ev("message.delta", """{"text":"Here is the first ha"}""", 2),
            ),
        )
        // The server re-attached the same live session with the turn still running (ChatReconnector.bindResumed).
        val resumed = ChatReducer.onSessionBound(cut, sid, null).copy(status = AgentStatus.Thinking("x"))
        val s = resumed.feed(
            ev("message.delta", """{"text":"lf of the answer."}""", 3),
            ev("message.complete", """{"text":"Here is the first half of the answer."}""", 4),
        )

        val replies = s.items.filterIsInstance<ChatItem.AssistantMessage>()
        assertEquals(listOf("Here is the first half of the answer."), replies.map { it.text })
        assertFalse(replies.single().streaming)

        // The turn ended while the socket was down: the resume finds it over and the cut reply stays closed.
        val over = ChatReducer.onConnectionRestored(ChatReducer.onSessionBound(cut, sid, null))
        assertEquals(cut.items, over.items)
        assertEquals(AgentStatus.Idle, over.status)
    }

    @Test
    fun turnErrorAppendsMessage() {
        val s = live.feed(
            ev("message.start", seq = 1),
            ev("turn.error", """{"message":"provider timed out"}""", 2),
        )
        assertEquals(AgentStatus.Idle, s.status)
        val last = s.items.last() as ChatItem.AssistantMessage
        assertEquals("Something went wrong: provider timed out", last.text)
        assertFalse(last.streaming)
        assertTrue(s.items.filterIsInstance<ChatItem.AssistantMessage>().none { it.streaming })
    }

    @Test
    fun errorEventAbortsTurn() {
        val s = live.feed(
            ev("message.start", seq = 1),
            ev("tool.start", """{"tool_id":"t1","name":"terminal"}""", 2),
            ev("error", """{"message":"model provider rejected the request"}""", 3),
        )
        assertEquals(AgentStatus.Idle, s.status)
        assertEquals(ToolStatus.Failed, s.items.filterIsInstance<ChatItem.ToolCall>().single().status)
        val last = s.items.last() as ChatItem.AssistantMessage
        assertEquals("Something went wrong: model provider rejected the request", last.text)
        assertTrue(s.items.filterIsInstance<ChatItem.AssistantMessage>().none { it.streaming })
    }

    @Test
    fun errorCompletionEndsTurnAsError() {
        val withError = live.feed(
            ev("message.start", seq = 1),
            ev("message.complete", """{"text":"","status":"error","error":"context window exceeded"}""", 2),
        )
        assertEquals(AgentStatus.Idle, withError.status)
        assertEquals(
            "Something went wrong: context window exceeded",
            (withError.items.last() as ChatItem.AssistantMessage).text,
        )
        val bare = live.feed(ev("message.complete", """{"text":"","status":"error"}""", 1))
        assertEquals("Something went wrong", (bare.items.last() as ChatItem.AssistantMessage).text)
        // An error completion that carries text keeps it (the server already rendered the failure).
        val texted = live.feed(ev("message.complete", """{"text":"Error: boom","status":"error","error":"boom"}""", 1))
        assertEquals("Error: boom", (texted.items.last() as ChatItem.AssistantMessage).text)
        assertEquals(AgentStatus.Idle, texted.status)
    }

    @Test
    fun aFailedTurnWithNoTextNamesTheFailureReasonOrErrorSurfaceHermesOneSendsInsteadOfAnError() {
        val reason = live.feed(
            ev("message.complete", """{"text":"","status":"error","failure_reason":"context_overflow","error_surface":{"layer":"provider","code":"unknown","retryable":false}}""", 1),
        )
        assertEquals("Something went wrong: context overflow", (reason.items.last() as ChatItem.AssistantMessage).text)
        val surface = live.feed(
            ev("message.complete", """{"text":"","status":"error","error_surface":{"layer":"billing","code":"usage_window","retryable":true}}""", 1),
        )
        assertEquals("Something went wrong: usage window", (surface.items.last() as ChatItem.AssistantMessage).text)
    }

    @Test
    fun aFailedTurnWithTextFailsTheToolThatWasStillRunning() {
        val s = live.feed(
            ev("message.start", seq = 1),
            ev("tool.start", """{"tool_id":"t1","name":"terminal","context":"sleep 60"}""", 2),
            ev("message.complete", """{"text":"Error: provider went away","status":"error"}""", 3),
        )
        assertEquals(ToolStatus.Failed, (s.items.single { it.id == "t1" } as ChatItem.ToolCall).status)
        assertEquals("Error: provider went away", (s.items.last() as ChatItem.AssistantMessage).text)
    }

    @Test
    fun aTurnEndWarningShowsAsAWarningNoticeBelowTheReply() {
        val restart = "Gateway restarting: this turn was interrupted and will not be run again. " +
            "Send your message again once Hermes reconnects."
        val s = ChatReducer.onSubmitted(live, "deploy it", "u-1", flair).feed(
            ev("message.start", seq = 1),
            ev("message.delta", """{"text":"Starting the deploy"}""", 2),
            ev("message.complete", """{"text":"Starting the deploy","status":"interrupted","warning":"$restart"}""", 3),
        )
        assertEquals("Starting the deploy", (s.items[1] as ChatItem.AssistantMessage).text)
        assertEquals(ChatItem.Notice("n-3", restart, warning = true), s.items.last())
        assertEquals(AgentStatus.Idle, s.status)

        // A blank warning adds nothing.
        val quiet = live.feed(ev("message.complete", """{"text":"ok","status":"complete","warning":" "}""", 1))
        assertTrue(quiet.items.none { it is ChatItem.Notice })
    }

    @Test
    fun seqOnlyAdvances() {
        val s1 = live.feed(ev("session.info", seq = 5))
        assertEquals(5L, s1.lastSeq)
        val s2 = s1.feed(ev("session.info", seq = 3))
        assertEquals(5L, s2.lastSeq)
        val s3 = s2.feed(ev("session.info", seq = null))
        assertEquals(5L, s3.lastSeq)
        val s4 = s3.feed(ev("session.info", seq = 9))
        assertEquals(9L, s4.lastSeq)
        // Global events and other sessions never touch lastSeq.
        assertEquals(9L, s4.feed(ev("sessions.changed", seq = 50, session = "")).lastSeq)
        assertEquals(9L, s4.feed(ev("session.info", seq = 60, session = "other")).lastSeq)
        // Without a live session, nothing advances the watermark (session.title still applies).
        val unbound = ChatState().feed(ev("session.title", """{"title":"T"}""", 4))
        assertEquals(NO_SEQ, unbound.lastSeq)
        assertEquals("T", unbound.title)
    }

    @Test
    fun fullTurnSequenceKeepsReasoningAboveItsTool() {
        val final = "The kernel version is **6.17.2-1-pve** on this Proxmox box."
        val s = ChatReducer.onSubmitted(live, "what kernel?", "local-1", flair).feed(
            ev("session.info", """{"model":"m","running":true}""", 1),
            ev("message.start", seq = 2),
            ev("session.title", """{"session_id":"20261020_101500_ab12cd","title":"Kernel"}""", 3),
            ev("thinking.delta", """{"text":""}""", 4),
            ev("reasoning.delta", """{"text":"I should run uname."}""", 5),
            ev("tool.generating", """{"name":"terminal"}""", 6),
            ev("tool.start", """{"tool_id":"terminal:0","name":"terminal","context":"uname -a","args":{"command":"uname -a"}}""", 7),
            ev(
                "tool.complete",
                """{"tool_id":"terminal:0","name":"terminal","args":{"command":"uname -a"},"duration_s":0.186,
                   "result":{"output":"Linux claude 6.17.2-1-pve","exit_code":0,"error":null}}""",
                8,
            ),
            ev("session.usage", """{"usage":{}}""", 9),
            ev("message.delta", """{"text":"The kernel version "}""", 10),
            ev("message.delta", """{"text":"is **6.17.2-1-pve**"}""", 11),
            ev("reasoning.available", """{"text":"I should run uname."}""", 12),
            ev("message.complete", """{"text":"$final","usage":{}}""", 13),
            ev("session.info", """{"running":false}""", 14),
            ev("sessions.changed", session = ""),
        )
        // Arrival order, as the history rows: user, the reasoning that led to the tool, the tool, the reply.
        assertEquals(4, s.items.size)
        assertTrue(s.items[0] is ChatItem.UserMessage)
        val thought = s.items[1] as ChatItem.AssistantMessage
        assertEquals("", thought.text)
        assertEquals("I should run uname.", thought.reasoning)
        assertFalse(thought.streaming)
        assertEquals(ToolStatus.Done, (s.items[2] as ChatItem.ToolCall).status)
        val a = s.items[3] as ChatItem.AssistantMessage
        assertFalse(a.streaming)
        assertEquals(final, a.text)
        assertNull("the reply carries no reasoning of its own", a.reasoning)
        assertEquals(AgentStatus.Idle, s.status)
    }

    @Test
    fun messageStartFinalizesOrphanStream() {
        val s = live.feed(
            ev("message.start", seq = 1),
            ev("message.delta", """{"text":"partial"}""", 2),
            ev("message.start", seq = 3),
        )
        val assistants = s.items.filterIsInstance<ChatItem.AssistantMessage>()
        assertEquals(2, assistants.size)
        assertEquals("partial", assistants[0].text)
        assertFalse(assistants[0].streaming)
        assertTrue(assistants[1].streaming)
    }

    @Test
    fun approvalCancelledRemovesCardsAndRestoresStatus() {
        val pending = live.feed(ev("message.start", seq = 1), approvalRequest)
        assertEquals(AgentStatus.Approval, pending.status)
        val s = pending.feed(
            ev(
                "approval.cancelled",
                """{"session_id":"$sid","reason":"interrupt","cancelled_count":1,"request_ids":["req-9"]}""",
                2,
            ),
        )
        assertTrue(s.items.none { it is ChatItem.Approval })
        assertTrue(s.status is AgentStatus.Thinking)
    }

    @Test
    fun turnErrorFailsRunningToolsAndClearsApprovals() {
        val s = live.feed(
            ev("message.start", seq = 1),
            ev("tool.start", """{"tool_id":"terminal:0","name":"terminal","context":"sleep 99"}""", 2),
            approvalRequest,
            ev("turn.error", """{"message":"interrupted"}""", 3),
        )
        assertEquals(ToolStatus.Failed, s.items.filterIsInstance<ChatItem.ToolCall>().single().status)
        assertTrue(s.items.none { it is ChatItem.Approval })
        assertEquals(AgentStatus.Idle, s.status)
        assertEquals("Something went wrong: interrupted", (s.items.last() as ChatItem.AssistantMessage).text)
    }

    @Test
    fun replayedEventsAreIgnored() {
        val s = live.feed(
            ev("message.start", seq = 2),
            ev("message.delta", """{"text":"a"}""", 3),
            ev("message.start", seq = 2),
            ev("message.delta", """{"text":"a"}""", 3),
            ev("message.delta", """{"text":"b"}""", 4),
        )
        val assistants = s.items.filterIsInstance<ChatItem.AssistantMessage>()
        assertEquals(1, assistants.size)
        assertEquals("ab", assistants[0].text)
        assertEquals(4L, s.lastSeq)
    }

    // --- extra coverage for the delegated decisions ---

    @Test
    fun submittedAppendsUserAndThinks() {
        val s = ChatReducer.onSubmitted(live, "what kernel?", "local-1", flair)
        assertEquals(ChatItem.UserMessage("local-1", "what kernel?"), s.items.single())
        assertEquals(AgentStatus.Thinking("flair-1"), s.status)
    }

    @Test
    fun otherSessionEventsIgnored() {
        val s = live.feed(
            ev("message.start", seq = 7, session = "someone-else"),
            ev("message.delta", """{"text":"x"}""", 8, session = "someone-else"),
        )
        assertEquals(live, s)
        // Global events (empty session id) pass through but never move the watermark.
        val g = live.feed(ev("sessions.changed", seq = 2, session = ""))
        assertEquals(NO_SEQ, g.lastSeq)
    }

    @Test
    fun thinkingRotatesFlairAndSessionTitleSets() {
        val s = live.feed(
            ev("message.start", seq = 1),
            ev("session.title", """{"session_id":"20261020_101500_ab12cd","title":"Kernel check"}""", 2),
            ev("thinking.delta", """{"text":""}""", 3),
        )
        val afterStart = live.feed(ev("message.start", seq = 1)).status as AgentStatus.Thinking
        val afterThinking = s.status as AgentStatus.Thinking
        assertTrue(afterStart.flair != afterThinking.flair)
        assertEquals("Kernel check", s.title)
    }

    @Test
    fun humanNames() {
        assertEquals("shell command", ChatReducer.humanName("terminal"))
        assertEquals("code", ChatReducer.humanName("execute_code"))
        assertEquals("web search", ChatReducer.humanName("web_search"))
        assertEquals("web page", ChatReducer.humanName("web_extract"))
        assertEquals("subagent", ChatReducer.humanName("delegate_task"))
        assertEquals("read file", ChatReducer.humanName("read_file"))
    }

    @Test
    fun sessionBoundResetsSeqButKeepsTheLocalCounter() {
        val before = ChatState(liveSessionId = "old1", storedSessionId = "20261020_010916_48c967", lastSeq = 42, localCounter = 7)
        val bound = ChatReducer.onSessionBound(before, liveId = "d4fb0dea", storedId = "20261020_010916_48c967")
        assertEquals("d4fb0dea", bound.liveSessionId)
        assertEquals("20261020_010916_48c967", bound.storedSessionId)
        assertEquals(NO_SEQ, bound.lastSeq)
        // The transcript outlives the bind, and with it the local ids it holds.
        assertEquals(7L, bound.localCounter)
        // The new live session's seq restarts at 1, and must not be swallowed by the old watermark.
        val next = bound.feed(ev("message.start", seq = 1, session = "d4fb0dea"))
        assertEquals(1L, next.lastSeq)
        assertEquals("a-1", next.items.single().id)
    }

    @Test
    fun sessionBoundKeepsStoredIdWhenNull() {
        val bound = ChatReducer.onSessionBound(ChatState(storedSessionId = "20261020_010916_48c967"), "d4fb0dea", null)
        assertEquals("20261020_010916_48c967", bound.storedSessionId)
    }

    @Test
    fun sessionBoundToSameLiveIdKeepsWatermark() {
        // The server re-attached the same live session (reconnect within its grace window): its seq did not
        // restart, so the watermark and counter stay and a replay is a true delta.
        val before = ChatState(liveSessionId = sid, lastSeq = 6, localCounter = 2)
        val bound = ChatReducer.onSessionBound(before, sid, "20261020_010916_48c967")
        assertEquals(6L, bound.lastSeq)
        assertEquals(2L, bound.localCounter)
        assertEquals("20261020_010916_48c967", bound.storedSessionId)
    }

    // --- v0.4.0 ---

    @Test
    fun seqZeroOnAFreshSessionIsApplied() {
        // The watermark starts at NO_SEQ, not 0: an event numbered 0 is new, not a replay.
        val s = live.feed(ev("message.start", seq = 0), ev("message.delta", """{"text":"hi"}""", 1))
        assertEquals(1L, s.lastSeq)
        assertEquals("hi", (s.items.single() as ChatItem.AssistantMessage).text)
        assertEquals("a-0", s.items.single().id)
        // ...and its replay is then dropped.
        assertEquals(s, s.feed(ev("message.delta", """{"text":"hi"}""", 0)))
    }

    @Test
    fun interimNotStreamedBecomesItsOwnReplyBeforeTheNextTool() {
        val s = live.feed(
            ev("message.start", seq = 1),
            ev("message.interim", """{"text":"Let me check the disk first.","already_streamed":false}""", 2),
            ev("tool.start", """{"tool_id":"t1","name":"terminal","context":"df -h"}""", 3),
            ev("message.delta", """{"text":"Plenty of space."}""", 4),
            ev("message.complete", """{"text":"Plenty of space."}""", 5),
        )
        val kinds = s.items.map { it::class.simpleName }
        assertEquals(listOf("AssistantMessage", "ToolCall", "AssistantMessage"), kinds)
        val interim = s.items[0] as ChatItem.AssistantMessage
        assertEquals("Let me check the disk first.", interim.text)
        assertFalse(interim.streaming)
        assertEquals("Plenty of space.", (s.items[2] as ChatItem.AssistantMessage).text)
    }

    @Test
    fun interimAfterStreamedTextIsAppendedClosedAndAlreadyStreamedSealsTheBubble() {
        val streamed = live.feed(ev("message.start", seq = 1), ev("message.delta", """{"text":"Checking."}""", 2))
        // already_streamed: the text is in the bubble already; the interim only closes it.
        val sealed = streamed.feed(ev("message.interim", """{"text":"Checking.","already_streamed":true}""", 3))
        assertEquals(
            streamed.copy(lastSeq = 3, items = streamed.items.map { (it as ChatItem.AssistantMessage).copy(streaming = false) }),
            sealed,
        )
        val s = streamed.feed(ev("message.interim", """{"text":"Now the logs.","already_streamed":false}""", 3))
        assertEquals(listOf("Checking.", "Now the logs."), s.items.map { (it as ChatItem.AssistantMessage).text })
        assertTrue(s.items.none { (it as ChatItem.AssistantMessage).streaming })
        assertEquals("i-3", s.items.last().id)
        // A blank interim changes nothing but the watermark.
        assertEquals(streamed.copy(lastSeq = 3), streamed.feed(ev("message.interim", """{"text":" ","already_streamed":false}""", 3)))
    }

    @Test
    fun reasoningIsFoldedUntilTheUserOpensItAndThenStaysOpen() {
        val s = live.feed(ev("message.start", seq = 1), ev("reasoning.delta", """{"text":"think"}""", 2))
        val a = s.items.single() as ChatItem.AssistantMessage
        assertTrue(a.reasoningLive)
        // Folded, the block still shows its newest lines (0.13): open means all of it.
        assertFalse("live reasoning starts folded", ChatReducer.reasoningOpen(s, a))

        val opened = ChatReducer.toggleReasoning(s, a.id)
        assertTrue(ChatReducer.reasoningOpen(opened, a))
        // Streaming on, text arriving and the turn ending never change the user's choice.
        val done = opened.feed(ev("message.delta", """{"text":"Hi"}""", 3), ev("message.complete", """{"text":"Hi","usage":{}}""", 4))
        val final = done.items.single() as ChatItem.AssistantMessage
        assertTrue(ChatReducer.reasoningOpen(done, final))
        assertFalse(ChatReducer.reasoningOpen(ChatReducer.toggleReasoning(done, final.id), final))

        // History loads folded; a tap opens it.
        val fromHistory = ChatItem.AssistantMessage("h-1", "Hi", streaming = false, reasoning = "think")
        assertFalse(ChatReducer.reasoningOpen(ChatState(items = listOf(fromHistory)), fromHistory))
    }

    @Test
    fun reasoningStaysAboveTheRequestThatFollowedIt() {
        // Reasoning-only bubble, user opens it, then a request blocks it so the next delta opens a new bubble below.
        val s = live.feed(ev("message.start", seq = 1), ev("reasoning.delta", """{"text":"think"}""", 2))
        val first = s.items.single() as ChatItem.AssistantMessage
        val opened = ChatReducer.toggleReasoning(s, first.id)
        val moved = opened.feed(prompt("srq-1", "clarify", """"questions":[{"qid":"q","question":"Which?"}]"""), ev("reasoning.delta", """{"text":" more"}""", 3))
        assertEquals(3, moved.items.size)
        val kept = moved.items[0] as ChatItem.AssistantMessage
        assertEquals(first.id, kept.id)
        assertEquals("think", kept.reasoning)
        assertFalse("closed where it was", kept.streaming)
        assertTrue(moved.items[1] is ChatItem.Clarify)
        val next = moved.items[2] as ChatItem.AssistantMessage
        assertEquals(" more", next.reasoning)
        assertTrue(next.streaming)
        assertTrue(next.reasoningLive)
        assertTrue("the user's choice stays with the bubble they opened", ChatReducer.reasoningOpen(moved, kept))
        assertFalse("a new segment starts folded", ChatReducer.reasoningOpen(moved, next))
    }

    @Test
    fun interimFillsAReasoningOnlyBubble() {
        val s = live.feed(
            ev("message.start", seq = 1),
            ev("reasoning.delta", """{"text":"think"}""", 2),
            ev("message.interim", """{"text":"First, the config.","already_streamed":false}""", 3),
        )
        val only = s.items.single() as ChatItem.AssistantMessage
        assertEquals("First, the config.", only.text)
        assertEquals("think", only.reasoning)
        assertFalse(only.streaming)
    }

    @Test
    fun aSealedInterimKeepsTheAnswerAndTheNudgedContinuationGetsABubbleOfItsOwn() {
        val s = ChatReducer.onSubmitted(live, "why is it slow?", "u-1", flair).feed(
            ev("message.start", seq = 1),
            ev("message.delta", """{"text":"I'll now check the service logs."}""", 2),
            // Hermes' stall guard seals the streamed answer and nudges the model on.
            ev("message.interim", """{"text":"I'll now check the service logs.","already_streamed":true}""", 3),
            ev("reasoning.delta", """{"text":"The user wants the logs."}""", 4),
            ev("message.delta", """{"text":"Checking now."}""", 5),
            ev("message.complete", """{"text":"Checking now.","status":"complete"}""", 6),
        )
        val replies = s.items.filterIsInstance<ChatItem.AssistantMessage>()
        assertEquals(listOf("I'll now check the service logs.", "Checking now."), replies.map { it.text })
        assertEquals(listOf(null, "The user wants the logs."), replies.map { it.reasoning })
        assertTrue(replies.none { it.streaming })
    }

    @Test
    fun aFinalThatRepeatsTheSealedInterimSettlesInItsBubble() {
        val s = ChatReducer.onSubmitted(live, "status?", "u-1", flair).feed(
            ev("message.start", seq = 1),
            ev("message.delta", """{"text":"All green."}""", 2),
            ev("message.interim", """{"text":"All green.","already_streamed":true}""", 3),
            ev("message.complete", """{"text":"All green.","status":"complete","persisted_turn":{"user_row_id":1,"final_assistant_row_id":2}}""", 4),
        )
        val reply = s.items.filterIsInstance<ChatItem.AssistantMessage>().single()
        assertEquals("All green.", reply.text)
        assertEquals(2L, reply.rowId)
        assertEquals(AgentStatus.Idle, s.status)
    }

    @Test
    fun aReplyHermesReusesAsTheFinalBesideAMemoryCallIsShownOnce() {
        val said = "Got it, I'll remember that."
        val reused = """{"text":"$said","status":"complete","response_previewed":true,"response_reused":true,
            "persisted_turn":{"user_row_id":1,"final_assistant_row_id":3}}"""
        val untilTool = ChatReducer.onSubmitted(live, "remember that I prefer tea", "u-1", flair).feed(
            ev("message.start", seq = 1),
            ev("message.delta", """{"text":"$said"}""", 2),
            ev("message.interim", """{"text":"$said","already_streamed":true}""", 3),
            ev("tool.start", """{"tool_id":"m1","name":"memory","context":"prefers tea"}""", 4),
            ev("tool.complete", """{"tool_id":"m1","name":"memory","result":{"success":true}}""", 5),
        )

        val s = untilTool.feed(ev("message.complete", reused, 6))
        assertEquals(listOf("u-1", "a-1", "m1"), s.items.map { it.id })
        assertEquals(3L, (s.items[1] as ChatItem.AssistantMessage).rowId)
        assertEquals(AgentStatus.Idle, s.status)

        // The follow-up call streamed only reasoning: that bubble keeps it and stays without text.
        val thought = untilTool.feed(ev("reasoning.delta", """{"text":"Saved."}""", 6), ev("message.complete", reused, 7))
        assertEquals(listOf(said), thought.items.filterIsInstance<ChatItem.AssistantMessage>().map { it.text }.filter { it.isNotEmpty() })
        assertTrue(thought.items.filterIsInstance<ChatItem.AssistantMessage>().none { it.streaming })
    }

    private fun prompt(id: String, method: String, params: String) =
        Frame.ServerRequest(id, method, obj("""{"session_id":"$sid",$params}"""))

    @Test
    fun maskedPromptsAddCardsWithWaitingStatus() {
        val sudo = live.feed(prompt("srq-u", "sudo", """"command":"sudo apt update""""))
        val card = sudo.items.single() as ChatItem.SecretPrompt
        assertEquals(SecretKind.Sudo, card.kind)
        assertEquals("sudo apt update", card.subject)
        assertEquals(AgentStatus.Secret(SecretKind.Sudo), sudo.status)
        assertEquals("Waiting for a password", sudo.status.label)
        assertEquals(StatusTone.Amber, sudo.status.tone)

        val secret = live.feed(prompt("srq-s", "secret", """"env_var":"API_KEY","prompt":"Weather API key""""))
        val s = secret.items.single() as ChatItem.SecretPrompt
        assertEquals(SecretKind.Secret, s.kind)
        assertEquals("API_KEY", s.subject)
        assertEquals("Weather API key", s.prompt)
        assertEquals("Waiting for a secret", secret.status.label)

        val vault = live.feed(prompt("srq-v", "vault.unlock_prompt", """"backend":"bw","display_name":"Bitwarden""""))
        assertEquals("Bitwarden", (vault.items.single() as ChatItem.SecretPrompt).subject)
        assertEquals(AgentStatus.Secret(SecretKind.VaultUnlock), vault.status)
        assertEquals("Waiting for a password", vault.status.label)
        // Other sessions' prompts and duplicates are ignored.
        assertEquals(live, live.feed(Frame.ServerRequest("srq-x", "sudo", obj("""{"session_id":"other"}"""))))
        assertEquals(sudo, sudo.feed(prompt("srq-u", "sudo", """"command":"sudo apt update"""")))
    }

    @Test
    fun vaultCodeAndSaveLoginBecomeCards() {
        val code = live.feed(prompt("srq-c", "vault.code", """"site":"github.com","hint":"6-digit code from your authenticator""""))
        val c = code.items.single() as ChatItem.SecretPrompt
        assertEquals(SecretKind.VaultCode, c.kind)
        assertEquals("github.com", c.subject)
        assertEquals("6-digit code from your authenticator", c.prompt)
        assertEquals(AgentStatus.Secret(SecretKind.VaultCode), code.status)
        assertEquals("Waiting for a code", code.status.label)
        assertEquals(StatusTone.Amber, code.status.tone)
        // Both params are optional for a code.
        val bare = live.feed(prompt("srq-c2", "vault.code", """"site":null"""))
        assertEquals("", (bare.items.single() as ChatItem.SecretPrompt).subject)
        assertEquals(null, (bare.items.single() as ChatItem.SecretPrompt).prompt)

        val login = live.feed(prompt("srq-l", "vault.save_login", """"origin":"https://github.com","site":"github.com""""))
        val l = login.items.single() as ChatItem.SecretPrompt
        assertEquals(SecretKind.VaultSaveLogin, l.kind)
        assertEquals("github.com", l.subject)
        assertEquals("https://github.com", l.origin) // both kept: the card shows the scheme
        assertEquals(null, l.prompt)
        // Kinds without an origin leave it null.
        assertEquals(null, c.origin)
        assertEquals(null, (live.feed(prompt("srq-u", "sudo", """"command":"sudo -v","origin":"https://x"""")).items.single() as ChatItem.SecretPrompt).origin)
        assertEquals("Waiting for a login", login.status.label)
        // No site: the origin names it.
        val originOnly = live.feed(prompt("srq-l2", "vault.save_login", """"origin":"https://x.test","site":"""""))
        assertEquals("https://x.test", (originOnly.items.single() as ChatItem.SecretPrompt).subject)
    }

    @Test
    fun vaultPromptsAnsweredResumeThinking() {
        val waiting = live.copy(status = AgentStatus.Thinking("x"))
            .feed(prompt("srq-c", "vault.code", """"site":"x""""), prompt("srq-l", "vault.save_login", """"origin":"https://x","site":"x""""))
        // The latest open masked prompt names the status.
        assertEquals(AgentStatus.Secret(SecretKind.VaultSaveLogin), waiting.status)
        val loginSaved = ChatReducer.onSecretAnswered(waiting, "srq-l", declined = false, flair)
        assertEquals(AgentStatus.Secret(SecretKind.VaultCode), loginSaved.status)
        val codeDeclined = ChatReducer.onSecretAnswered(loginSaved, "srq-c", declined = true, flair)
        assertTrue(codeDeclined.status is AgentStatus.Thinking)
        val cards = codeDeclined.items.filterIsInstance<ChatItem.SecretPrompt>()
        assertTrue(cards.all { it.answered })
        assertEquals(listOf(true, false), cards.map { it.declined }) // code declined, login saved
    }

    @Test
    fun maskedPromptAnsweredRecordsOnlyDeclinedAndResumesThinking() {
        val waiting = live.copy(status = AgentStatus.Thinking("x")).feed(prompt("srq-u", "sudo", """"command":"sudo -v""""))
        val sent = ChatReducer.onSecretAnswered(waiting, "srq-u", declined = false, flair)
        val card = sent.items.single() as ChatItem.SecretPrompt
        assertTrue(card.answered)
        assertFalse(card.declined)
        assertTrue(sent.status is AgentStatus.Thinking)
        assertEquals(sent, ChatReducer.onSecretAnswered(sent, "srq-u", declined = true, flair)) // idempotent
        val declined = ChatReducer.onSecretAnswered(waiting, "srq-u", declined = true, flair)
        assertTrue((declined.items.single() as ChatItem.SecretPrompt).declined)
    }

    @Test
    fun requestCancelRemovesMaskedPromptAndTurnErrorDropsIt() {
        val waiting = live.feed(prompt("srq-s", "secret", """"env_var":"K","prompt":"p""""))
        val cancelled = waiting.feed(ev("request.cancel", """{"id":"srq-s","method":"secret","reason":"timeout"}""", 4))
        assertTrue(cancelled.items.isEmpty())
        assertTrue(cancelled.status is AgentStatus.Thinking)
        val failed = waiting.feed(ev("error", """{"message":"boom"}""", 4))
        assertTrue(failed.items.none { it is ChatItem.SecretPrompt })
    }

    @Test
    fun approvalWaitsBeforeAMaskedPrompt() {
        val both = live.feed(approvalRequest, prompt("srq-u", "sudo", """"command":"sudo -v""""))
        assertEquals(AgentStatus.Approval, both.status)
        val afterApproval = ChatReducer.onApprovalAnswered(both, "srq-1", flair)
        assertEquals(AgentStatus.Secret(SecretKind.Sudo), afterApproval.status)
    }

    @Test
    fun approvalScopesFromChoicesOrFlags() {
        val full = live.feed(approvalRequest).items.single() as ChatItem.Approval
        assertTrue(full.allowSession)
        assertTrue(full.allowAlways)
        val onceOnly = live.feed(
            Frame.ServerRequest("srq-2", "approval", obj("""{"session_id":"$sid","request_id":"r","choices":["once","deny"]}""")),
        ).items.single() as ChatItem.Approval
        assertFalse(onceOnly.allowSession)
        assertFalse(onceOnly.allowAlways)
        // No `choices`: derived like the server (allow_permanent=false hides always; smart_denied hides both).
        val noPermanent = live.feed(
            Frame.ServerRequest("srq-3", "approval", obj("""{"session_id":"$sid","request_id":"r","allow_permanent":false}""")),
        ).items.single() as ChatItem.Approval
        assertTrue(noPermanent.allowSession)
        assertFalse(noPermanent.allowAlways)
        val smart = live.feed(
            Frame.ServerRequest("srq-4", "approval", obj("""{"session_id":"$sid","request_id":"r","smart_denied":true}""")),
        ).items.single() as ChatItem.Approval
        assertFalse(smart.allowSession)
        assertFalse(smart.allowAlways)
    }

    // ---- v0.5.0: usage, reasoning effort, output risk, subagents, resume progress ----------------------------

    /** Live-probed `usage` object (`message.complete` / `session.usage` / `session.info`), trimmed. */
    private val usageJson =
        """{"model":"m","input":15882,"output":4,"total":31502,"calls":2,"context_used":15754,"context_max":1000000,"context_percent":2}"""

    @Test
    fun sessionUsageEventSetsTheCounters() {
        val s = live.feed(ev("session.usage", """{"usage":$usageJson}""", seq = 3))
        assertEquals(SessionUsage(contextPercent = 2, contextUsed = 15754, contextMax = 1000000, totalTokens = 31502), s.usage)
        assertEquals("15.8k / 1M ctx · 2%", s.usage?.meter)
    }

    @Test
    fun messageCompleteCarriesTheFinalUsage() {
        val s = live.feed(
            ev("message.start", seq = 1),
            ev("message.delta", """{"text":"two"}""", seq = 2),
            ev("message.complete", """{"text":"two","usage":$usageJson}""", seq = 3),
        )
        assertEquals("two", (s.items.single() as ChatItem.AssistantMessage).text)
        assertEquals(31502L, s.usage?.totalTokens)
        assertEquals(AgentStatus.Idle, s.status)
    }

    @Test
    fun emptyUsageKeepsWhatIsKnown() {
        val known = live.feed(ev("session.usage", """{"usage":$usageJson}""", seq = 1))
        val after = known.feed(ev("session.usage", """{"usage":{}}""", seq = 2), ev("message.complete", """{"text":""}""", seq = 3))
        assertEquals(known.usage, after.usage)
    }

    @Test
    fun sessionInfoSetsReasoningEffortAndUsage() {
        val s = live.feed(ev("session.info", """{"model":"m","reasoning_effort":"low","usage":$usageJson}""", seq = 1))
        assertEquals("low", s.reasoningEffort)
        assertEquals(2, s.usage?.contextPercent)
        // A lazy session's info names neither: what is known stays.
        val lazy = s.feed(ev("session.info", """{"model":"m","lazy":true}""", seq = 2))
        assertEquals("low", lazy.reasoningEffort)
        assertEquals(s.usage, lazy.usage)
        // "" is the provider default, kept as such (not "unknown").
        assertEquals("", lazy.feed(ev("session.info", """{"reasoning_effort":""}""", seq = 3)).reasoningEffort)
    }

    @Test
    fun meterFormatsEitherHalf() {
        assertEquals("42% ctx", SessionUsage(contextPercent = 42).meter)
        assertEquals("950 ctx", SessionUsage(contextUsed = 950).meter)
        assertNull("the billing total alone is not a meter", SessionUsage(totalTokens = 1_234_567).meter)
        assertNull(SessionUsage().meter)
    }

    @Test
    fun outputRiskFlagsTheToolRow() {
        val s = live.feed(
            ev("tool.start", """{"tool_id":"t1","name":"web_extract","context":"example.com"}""", seq = 1),
            ev("tool.complete", """{"tool_id":"t1","name":"web_extract","result":{"output":"…"}}""", seq = 2),
            ev("tool.output_risk", """{"tool_id":"t1","name":"web_extract","risk":"high","findings":["prompt_injection"],"redacted":true}""", seq = 3),
        )
        val tool = s.items.single() as ChatItem.ToolCall
        assertEquals(ToolRisk("high", listOf("prompt_injection"), redacted = true), tool.risk)
        assertEquals(ToolStatus.Done, tool.status)
        // An unknown tool id changes nothing.
        assertEquals(s.items, s.feed(ev("tool.output_risk", """{"tool_id":"nope","risk":"low","findings":[]}""", seq = 4)).items)
    }

    /** Live-probed `subagent.*` payloads (trimmed): spawn, thinking, complete for one background child. */
    private fun sub(type: String, extra: String = "", seq: Long) = ev(
        type,
        """{"goal":"Reply with pong","task_count":1,"task_index":0,"subagent_id":"sa-0-8cb3ad99","delegation_id":"deleg_1"$extra}""",
        seq = seq,
    )

    @Test
    fun subagentEventsKeepOneRowWithItsStatus() {
        val started = live.feed(sub("subagent.start", seq = 1), sub("subagent.thinking", ""","text":"deliberating…"""", seq = 2))
        val row = started.items.single() as ChatItem.Subagent
        assertEquals("sub-sa-0-8cb3ad99", row.id)
        assertEquals("Reply with pong", row.goal)
        assertEquals(SubagentStatus.Running, row.status)
        assertEquals("deliberating…", row.detail)
        assertNull(row.position)
        assertEquals("a subagent does not change the agent's status", AgentStatus.Idle, started.status)

        val done = started.feed(sub("subagent.complete", ""","status":"completed","summary":"pong"""", seq = 3))
        val finished = done.items.single() as ChatItem.Subagent
        assertEquals(SubagentStatus.Done, finished.status)
        assertEquals("pong", finished.summary)
        assertEquals("deliberating…", finished.detail)

        val failed = started.feed(sub("subagent.complete", ""","status":"timeout"""", seq = 3))
        assertEquals(SubagentStatus.Failed, (failed.items.single() as ChatItem.Subagent).status)
    }

    @Test
    fun subagentsOfOneDelegationAreSeparateRows() {
        val s = live.feed(
            ev("subagent.start", """{"goal":"a","task_count":2,"task_index":0,"delegation_id":"d"}""", seq = 1),
            ev("subagent.start", """{"goal":"b","task_count":2,"task_index":1,"delegation_id":"d"}""", seq = 2),
            ev("subagent.text", """{"goal":"b","task_count":2,"task_index":1,"delegation_id":"d","text":"x"}""", seq = 3),
        )
        val rows = s.items.map { it as ChatItem.Subagent }
        assertEquals(listOf("sub-d-0", "sub-d-1"), rows.map { it.id })
        assertEquals(listOf("1/2", "2/2"), rows.map { it.position })
        assertNull("subagent.text is only for a watch window", rows[1].detail)
    }

    @Test
    fun resumeProgressBecomesSkeletonText() {
        val unbound = ChatState()
        assertEquals("Loading history…", unbound.feed(ev("session.resume_progress", """{"phase":"history","status":"loading"}""")).resumeProgress)
        assertEquals(
            "Loaded 42 messages",
            unbound.feed(ev("session.resume_progress", """{"phase":"history","status":"complete","message_count":42}""")).resumeProgress,
        )
        assertEquals(
            "disk full",
            unbound.feed(ev("session.resume_progress", """{"phase":"history","status":"failed","message":"disk full"}""")).resumeProgress,
        )
    }

    // ---- edit and regenerate ----------------------------------------------------------------------

    @Test
    fun historyKeepsRowIdsOnMessages() {
        val messages = HermesJson.decodeFromString(HistoryResult.serializer(), historyJson).messages
        val items = ChatReducer.fromHistory(messages)
        assertEquals(1L, (items[0] as ChatItem.UserMessage).rowId)
        assertEquals(4L, (items[3] as ChatItem.AssistantMessage).rowId)
    }

    @Test
    fun submitAcceptedStoresTheRowOnTheEcho() {
        val s = ChatReducer.onSubmitted(live, "hi", "u-l1", flair)
        val accepted = ChatReducer.onSubmitAccepted(s, "u-l1", 42L)
        assertEquals(42L, (accepted.items.single() as ChatItem.UserMessage).rowId)
        assertEquals(accepted, ChatReducer.onSubmitAccepted(accepted, "missing", 7L))
        assertEquals(accepted, ChatReducer.onSubmitAccepted(accepted, "u-l1", null))
    }

    @Test
    fun queuedEchoFlipsOnNextTurn() {
        // A turn is streaming; the user sends mid-turn and the server queues it.
        val running = ChatReducer.onSubmitAccepted(ChatReducer.onSubmitted(live, "first", "u-l1", flair), "u-l1", 1L)
            .feed(ev("message.start", seq = 1), ev("message.delta", """{"text":"Once"}""", seq = 2))
        val queued = ChatReducer.onSubmitAccepted(
            ChatReducer.onSubmitted(running, "then this", "u-l2", flair, queued = true), "u-l2", null, status = "queued",
        )
        fun echo(s: ChatState) = s.items.first { it.id == "u-l2" } as ChatItem.UserMessage
        assertTrue(echo(queued).queued)
        assertEquals("a queued send leaves the live status alone", running.status, queued.status)

        // The live turn goes on: its tool row lands above the queued echo, which stays at the bottom.
        val tool = queued.feed(ev("tool.start", """{"tool_id":"t1","name":"terminal"}""", seq = 3))
        assertEquals("u-l2", tool.items.last().id)
        assertTrue(echo(tool).queued)

        // The live turn ends: its row goes to its own message, not to the queued echo.
        val ended = tool.feed(ev("message.complete", """{"text":"done","persisted_turn":{"user_row_id":1}}""", seq = 4))
        assertTrue(echo(ended).queued)
        assertNull(echo(ended).rowId)

        // The queued turn starts: the echo is sent; its reply lands below it and binds its row.
        val started = ended.feed(ev("message.start", seq = 5))
        assertFalse(echo(started).queued)
        assertEquals("u-l2", started.items[started.items.size - 2].id)
        val done = started.feed(
            ev("message.complete", """{"text":"ok","persisted_turn":{"user_row_id":7,"final_assistant_row_id":8}}""", seq = 6),
        )
        assertEquals(7L, echo(done).rowId)
        assertEquals(1L, (done.items.first { it.id == "u-l1" } as ChatItem.UserMessage).rowId)
    }

    @Test
    fun queuedEchoesFlipOneTurnAtATime() {
        val running = live.feed(ev("message.start", seq = 1))
        val two = listOf("u-l1", "u-l2").fold(running) { s, id ->
            ChatReducer.onSubmitAccepted(ChatReducer.onSubmitted(s, id, id, flair, queued = true), id, null, status = "queued")
        }
        val next = two.feed(ev("message.complete", """{"text":"a"}""", seq = 2), ev("message.delta", """{"text":"b"}""", seq = 3))
        val queued = next.items.filterIsInstance<ChatItem.UserMessage>().associate { it.id to it.queued }
        assertEquals(mapOf("u-l1" to false, "u-l2" to true), queued)
        assertEquals("the waiting echo stays below the reply that streams", "u-l2", next.items.last().id)
        val third = next.feed(ev("message.complete", """{"text":"b"}""", seq = 4), ev("message.start", seq = 5))
        assertTrue(third.items.filterIsInstance<ChatItem.UserMessage>().none { it.queued })
    }

    @Test
    fun aQueuedSendThatStartedAtOnceIsNotQueued() {
        val s = ChatReducer.onSubmitted(live.feed(ev("message.start", seq = 1)), "hi", "u-l1", flair, queued = true)
        val accepted = ChatReducer.onSubmitAccepted(s, "u-l1", 3L, status = "streaming")
        assertFalse((accepted.items.first { it.id == "u-l1" } as ChatItem.UserMessage).queued)
    }

    @Test
    fun anAppStopDropsTheQueueOnWhateverTurnEndFollows() {
        // The app's Stop (`session.interrupt`) purges the server's queue: the message stays in the transcript but
        // never runs. The turn then ends interrupted, or — still waiting for the agent build — with a bare `error`.
        val running = live.feed(ev("message.start", seq = 1))
        val queued = ChatReducer.onStopRequested(
            ChatReducer.onSubmitAccepted(ChatReducer.onSubmitted(running, "later", "u-l1", flair, queued = true), "u-l1", null, status = "queued"),
            true,
        )
        assertTrue(queued.stopRequested)
        for (end in listOf(
            ev("message.complete", """{"text":"","status":"interrupted"}""", seq = 2),
            ev("error", """{"message":"Turn cancelled before the agent was ready"}""", seq = 2),
        )) {
            val stopped = queued.feed(end)
            val echo = stopped.items.first { it.id == "u-l1" } as ChatItem.UserMessage
            assertFalse(end.type, echo.queued)
            assertTrue("it never ran: Not sent (${end.type})", echo.failed)
            assertFalse(stopped.queuedTurnNext)
            assertFalse("cleared by the turn end", stopped.stopRequested)
        }
    }

    @Test
    fun stopKeepsTheQueueOnAServerThatRunsItNext() {
        // Hermes 1.0's gateway: a Stop ends the turn only; the queued message is the next turn.
        val queued = ChatReducer.onSubmitAccepted(
            ChatReducer.onSubmitted(live.feed(ev("message.start", seq = 1)), "later", "u-l1", flair, queued = true),
            "u-l1", null, status = "queued",
        )
        val stopped = ChatReducer.onStopRequested(queued, true, keepsQueue = true)
            .feed(ev("message.complete", """{"text":"","status":"interrupted"}""", seq = 2))
        val echo = stopped.items.first { it.id == "u-l1" } as ChatItem.UserMessage
        assertTrue("still waiting to run", echo.queued)
        assertFalse(echo.failed)
        assertTrue(stopped.queuedTurnNext)
        assertFalse(stopped.stopRequested || stopped.stopKeepsQueue)
        val running = stopped.feed(ev("message.start", seq = 3))
        assertFalse("its turn started", (running.items.first { it.id == "u-l1" } as ChatItem.UserMessage).queued)
    }

    @Test
    fun stopFlagClearsOnLiveSessionChange() {
        val stopping = ChatReducer.onStopRequested(live.feed(ev("message.start", seq = 1)), true)
        // A re-attach of the same live session keeps it: the turn end may still be replayed.
        assertTrue(ChatReducer.onSessionBound(stopping, sid, null).stopRequested)
        // A new live session will never send the stopped turn's end: the flag must not leak into a later turn.
        val rebound = ChatReducer.onSessionBound(stopping, "beef0001", null)
        assertFalse(rebound.stopRequested)
        val queued = ChatReducer.onSubmitAccepted(
            ChatReducer.onSubmitted(rebound.feed(ev("message.start", seq = 1, session = "beef0001")), "later", "u-l1", flair, queued = true),
            "u-l1", null, status = "queued",
        )
        val ended = queued.feed(ev("message.complete", """{"text":"ok"}""", seq = 2, session = "beef0001"))
        val echo = ended.items.first { it.id == "u-l1" } as ChatItem.UserMessage
        assertFalse("not purged by a stale Stop", echo.failed)
        assertTrue(echo.queued)
    }

    @Test
    fun previousReplyKeepsItsRowIdWhenTheNextSendRanAtOnce() {
        // "first" streams; "second" is sent queued, but the server had just finished the turn: it ran at once and
        // its echo bound row 9 before the first turn's message.complete was applied.
        val running = ChatReducer.onSubmitAccepted(ChatReducer.onSubmitted(live, "first", "u-l1", flair), "u-l1", 7L)
            .feed(ev("message.start", seq = 1), ev("message.delta", """{"text":"one"}""", seq = 2))
        val ranAtOnce = ChatReducer.onSubmitAccepted(
            ChatReducer.onSubmitted(running, "second", "u-l2", flair, queued = true), "u-l2", 9L, status = "streaming",
        )
        val ended = ranAtOnce.feed(
            ev("message.complete", """{"text":"one","persisted_turn":{"user_row_id":7,"final_assistant_row_id":8}}""", seq = 3),
        )
        val reply = ended.items.single { it is ChatItem.AssistantMessage } as ChatItem.AssistantMessage
        assertEquals("one", reply.text)
        assertEquals("the reply of its own turn binds its row", 8L, reply.rowId)
        assertEquals(7L, (ended.items.first { it.id == "u-l1" } as ChatItem.UserMessage).rowId)
        assertEquals(9L, (ended.items.first { it.id == "u-l2" } as ChatItem.UserMessage).rowId)

        // The second turn then streams below its echo and binds its own reply, not the first one.
        val second = ended.feed(
            ev("message.start", seq = 4),
            ev("message.complete", """{"text":"two","persisted_turn":{"user_row_id":9,"final_assistant_row_id":10}}""", seq = 5),
        )
        val rows = second.items.filterIsInstance<ChatItem.AssistantMessage>().associate { it.text to it.rowId }
        assertEquals(mapOf("one" to 8L, "two" to 10L), rows)
    }

    @Test
    fun purgedEchoMatchesItsAcceptRowOnASameLiveReload() {
        // Before: the stopped turn ("first", row 3) streamed output; "later" was queued and purged by Stop.
        val purged = ChatItem.UserMessage("u-l3", "later", listOf("notes.txt"), promptText = "@file:notes.txt\n\nlater", failed = true)
        val before = listOf(
            ChatItem.UserMessage("h-1", "later", rowId = 1),
            ChatItem.AssistantMessage("h-2", "ok", streaming = false, reasoning = null, rowId = 2),
            ChatItem.UserMessage("u-l2", "first", rowId = 3),
            ChatItem.AssistantMessage("a-5", "partial", streaming = false, reasoning = null),
            purged,
        )
        // Hermes wrote the queued row at accept time, before the stopped turn's assistant rows.
        val history = listOf(
            ChatItem.UserMessage("h-1", "later", rowId = 1), // the same text, before the anchor: not the twin
            ChatItem.AssistantMessage("h-2", "ok", streaming = false, reasoning = null, rowId = 2),
            ChatItem.UserMessage("h-3", "first", rowId = 3),
            ChatItem.UserMessage("h-4", "@file:notes.txt\n\nlater", rowId = 4),
            ChatItem.AssistantMessage("h-5", "partial", streaming = false, reasoning = null, rowId = 5),
        )
        val (items, ids) = ChatReducer.withPurged(history, before, setOf("u-l3"), rowsKept = true)
        assertEquals(listOf("h-1", "h-2", "h-3", "h-4", "h-5"), items.map { it.id })
        val twin = items[3] as ChatItem.UserMessage
        assertTrue("Not sent, on its own history row", twin.failed)
        assertEquals("later", twin.text)
        assertEquals(listOf("notes.txt"), twin.attachments)
        assertFalse((items[0] as ChatItem.UserMessage).failed)
        assertEquals(mapOf("u-l3" to "h-4"), ids)

        // No twin after the anchor, or no anchor row in the history: the echo is carried over at the end.
        val noTwin = history.filterNot { it.id == "h-4" }
        assertEquals(purged, ChatReducer.withPurged(noTwin, before, setOf("u-l3"), rowsKept = true).first.last())
        val noAnchor = history.filterNot { it.id == "h-3" }
        val (carried, none) = ChatReducer.withPurged(noAnchor, before, setOf("u-l3"), rowsKept = true)
        assertEquals(purged, carried.last())
        assertEquals(emptyMap<String, String>(), none)
    }

    @Test
    fun purgedEchoNeverMatchesAfterAResume() {
        // A resume retired the never-drained row: a same-text row is another, real message ("continue" sent again).
        val purged = ChatItem.UserMessage("u-l2", "continue", failed = true)
        val before = listOf(ChatItem.UserMessage("u-l1", "continue", rowId = 1), purged)
        val history = listOf(ChatItem.UserMessage("h-1", "continue", rowId = 1), ChatItem.UserMessage("h-2", "continue", rowId = 2))
        val (items, ids) = ChatReducer.withPurged(history, before, setOf("u-l2"), rowsKept = false)
        assertEquals(listOf("h-1", "h-2", "u-l2"), items.map { it.id })
        assertTrue(items.take(2).none { (it as ChatItem.UserMessage).failed })
        assertEquals(emptyMap<String, String>(), ids)
    }

    @Test
    fun stopAckKeepsTheFlagOnlyWhileATurnEndIsToCome() {
        val stopping = live.copy(stopRequested = true)
        fun ack(s: ChatState, stopped: Boolean = true, id: String = sid) = ChatReducer.onStopAck(s, stopped, id).stopRequested
        assertTrue("a turn is live", ack(stopping.copy(status = AgentStatus.Replying)))
        assertTrue("offline: a same-live reconnect replays the end", ack(stopping.copy(status = AgentStatus.Offline)))
        assertTrue("a queued turn is next", ack(stopping.copy(queuedTurnNext = true)))
        assertTrue("a queued echo waits", ack(stopping.copy(items = listOf(ChatItem.UserMessage("u-l1", "x", queued = true)))))
        assertFalse("the turn already ended", ack(stopping))
        assertFalse("the call failed", ack(stopping.copy(status = AgentStatus.Replying), stopped = false))
        assertTrue("an answer for another live session is ignored", ack(stopping, id = "beef0001"))
        assertFalse(ChatReducer.onStopAck(live, true, sid).stopRequested)
    }

    @Test
    fun aTurnEndWithNoMatchingUserRowBindsNothing() {
        val s = live.copy(
            items = listOf(
                ChatItem.UserMessage("u-l1", "first", rowId = 3),
                ChatItem.AssistantMessage("a-1", "one", streaming = false, reasoning = null),
            ),
        ).feed(ev("message.complete", """{"text":"","persisted_turn":{"user_row_id":9,"final_assistant_row_id":10}}""", seq = 1))
        assertEquals(3L, (s.items[0] as ChatItem.UserMessage).rowId)
        assertNull((s.items[1] as ChatItem.AssistantMessage).rowId)
    }

    @Test
    fun anInterruptedTurnEndWithoutStopKeepsTheQueue() {
        // The server's own interrupt (a voice barge-in that could not redirect) keeps its queue, which runs next.
        val queued = ChatReducer.onSubmitAccepted(
            ChatReducer.onSubmitted(live.feed(ev("message.start", seq = 1)), "later", "u-l1", flair, queued = true),
            "u-l1", null, status = "queued",
        )
        fun echo(s: ChatState) = s.items.first { it.id == "u-l1" } as ChatItem.UserMessage
        val ended = queued.feed(ev("message.complete", """{"text":"","status":"interrupted"}""", seq = 2))
        assertTrue(echo(ended).queued)
        assertFalse(echo(ended).failed)
        assertTrue(ended.queuedTurnNext)
        val started = ended.feed(ev("message.start", seq = 3))
        assertFalse(echo(started).queued)
        assertFalse(echo(started).failed)
    }

    @Test
    fun anErrorKeepsTheQueue() {
        // A bare `error` (model switch, compression, agent build, …) leaves the server's queue alone: it drains next.
        val queued = ChatReducer.onSubmitAccepted(
            ChatReducer.onSubmitted(live.feed(ev("message.start", seq = 1)), "later", "u-l1", flair, queued = true),
            "u-l1", null, status = "queued",
        )
        fun echo(s: ChatState) = s.items.first { it.id == "u-l1" } as ChatItem.UserMessage
        val failed = queued.feed(ev("error", """{"message":"boom"}""", seq = 2))
        assertTrue(echo(failed).queued)
        assertFalse(echo(failed).failed)
        assertTrue(failed.queuedTurnNext)
        // The drained turn starts: the echo is sent.
        val started = failed.feed(ev("message.start", seq = 3))
        assertFalse(echo(started).queued)
        assertFalse(echo(started).failed)
        // A failed turn (`message.complete` status `error`) keeps the queue too.
        val errored = queued.feed(ev("message.complete", """{"text":"","status":"error","error":"boom"}""", seq = 2))
        assertTrue(echo(errored).queued)
        assertTrue(errored.queuedTurnNext)
    }

    @Test
    fun anUnknownSubmitStatusKeepsTheEchoQueued() {
        val s = ChatReducer.onSubmitted(live.feed(ev("message.start", seq = 1)), "hi", "u-l1", flair, queued = true)
        assertTrue((ChatReducer.onSubmitAccepted(s, "u-l1", null, status = null).items.first { it.id == "u-l1" } as ChatItem.UserMessage).queued)
    }

    @Test
    fun aTurnStartWithNoQueuedEchoClearsTheFlag() {
        val s = live.copy(queuedTurnNext = true).feed(ev("message.start", seq = 1))
        assertFalse(s.queuedTurnNext)
        // A later send's echo is not taken for that stale turn.
        val later = ChatReducer.onSubmitted(s, "hi", "u-l1", flair, queued = true).feed(ev("message.delta", """{"text":"x"}""", seq = 2))
        assertTrue((later.items.first { it.id == "u-l1" } as ChatItem.UserMessage).queued)
    }

    @Test
    fun truncationDropsTheEditedRowAndEverythingAfterIt() {
        val items = listOf(
            ChatItem.UserMessage("h-1", "first", rowId = 1),
            ChatItem.AssistantMessage("h-2", "one", streaming = false, reasoning = null, rowId = 2),
            ChatItem.UserMessage("h-3", "second", rowId = 3),
            ChatItem.ToolCall("t-1", "terminal", null, null, ToolStatus.Done, null, null, null),
            ChatItem.AssistantMessage("h-5", "two", streaming = false, reasoning = null, rowId = 5),
            ChatItem.UserMessage("u-l1", "local echo, not yet persisted"),
            ChatItem.AssistantMessage("a-9", "live reply", streaming = false, reasoning = null),
        )
        val cut = ChatReducer.onTruncated(live.copy(items = items), 3L)
        assertEquals(listOf("h-1", "h-2"), cut.items.map { it.id })
    }

    @Test
    fun truncationCutsAtTheFirstRowAtOrAfterTheTarget() {
        // Row 3 is gone from the client (e.g. a blank reply) — the cut lands on the next known row.
        val items = listOf(
            ChatItem.UserMessage("h-1", "first", rowId = 1),
            ChatItem.UserMessage("h-4", "later", rowId = 4),
            ChatItem.UserMessage("u-l2", "echo"),
        )
        assertEquals(listOf("h-1"), ChatReducer.onTruncated(live.copy(items = items), 3L).items.map { it.id })
        // No row at or after the target: nothing to drop.
        val none = live.copy(items = items.take(1))
        assertEquals(none, ChatReducer.onTruncated(none, 9L))
    }

    @Test
    fun survivorRowIdsRebindTheKeptUserMessages() {
        val items = listOf(
            ChatItem.UserMessage("h-1", "first", rowId = 1),
            ChatItem.AssistantMessage("h-2", "one", streaming = false, reasoning = null, rowId = 2),
            ChatItem.UserMessage("h-3", "second", rowId = 3),
            ChatItem.UserMessage("u-l1", "new"),
        )
        val s = ChatReducer.onSubmitAccepted(live.copy(items = items), "u-l1", 11L, survivorUserRowIds = listOf(1L, null))
        assertEquals(listOf(1L, 2L, null, 11L), s.items.map {
            when (it) {
                is ChatItem.UserMessage -> it.rowId
                is ChatItem.AssistantMessage -> it.rowId
                else -> -1L
            }
        })
    }

    @Test
    fun completedTurnTakesItsPersistedRowIds() {
        val s = ChatReducer.onSubmitted(live, "hi", "u-l1", flair).feed(
            ev("message.start", seq = 1),
            ev("message.delta", """{"text":"Hello"}""", seq = 2),
            ev("message.complete", """{"text":"Hello","persisted_turn":{"row_ids":[7,8],"complete":true,"user_row_id":7,"final_assistant_row_id":8}}""", seq = 3),
        )
        assertEquals(7L, (s.items[0] as ChatItem.UserMessage).rowId)
        assertEquals(8L, (s.items[1] as ChatItem.AssistantMessage).rowId)
    }

    @Test
    fun aTurnWithoutFinalTextNeverStampsAnOlderReply() {
        val history = live.copy(
            items = listOf(
                ChatItem.UserMessage("h-1", "first", rowId = 1),
                ChatItem.AssistantMessage("h-2", "one", streaming = false, reasoning = null, rowId = 2),
            ),
        )
        val s = ChatReducer.onSubmitted(history, "again", "u-l1", flair).feed(
            ev("message.complete", """{"text":"","persisted_turn":{"row_ids":[7,8],"complete":false,"user_row_id":7,"final_assistant_row_id":8}}""", seq = 1),
        )
        assertEquals(2L, (s.items[1] as ChatItem.AssistantMessage).rowId)
        assertEquals(7L, (s.items[2] as ChatItem.UserMessage).rowId)
        // A user message that already has its row keeps it.
        val again = s.feed(ev("message.complete", """{"text":"","persisted_turn":{"row_ids":[9],"complete":false,"user_row_id":9}}""", seq = 2))
        assertEquals(7L, (again.items[2] as ChatItem.UserMessage).rowId)
    }

    @Test
    fun theEchoKeepsWhatWasSubmittedWhenItDiffers() {
        val plain = ChatReducer.onSubmitted(live, "hi", "u-l1", flair, promptText = "hi")
        assertNull((plain.items.single() as ChatItem.UserMessage).promptText)
        val withRef = ChatReducer.onSubmitted(live, "hi", "u-l1", flair, listOf("notes.txt"), promptText = "@file:notes.txt\n\nhi")
        assertEquals("@file:notes.txt\n\nhi", (withRef.items.single() as ChatItem.UserMessage).promptText)
    }

    // ---- interrupted tools, the failure predicate and orphan notices ----------------------------

    private fun completed(result: String, name: String = "terminal"): ChatItem.ToolCall =
        live.feed(
            ev("tool.start", """{"tool_id":"t1","name":"$name"}""", 1),
            ev("tool.complete", """{"tool_id":"t1","name":"$name","result":$result}""", 2),
        ).items.single() as ChatItem.ToolCall

    @Test
    fun interruptedTerminalToolIsInterruptedNotFailed() {
        val tool = completed("""{"output":"partial line 1\npartial line 2\n[Command interrupted]","exit_code":130,"error":null}""")
        assertEquals(ToolStatus.Interrupted, tool.status)
        // The marker line is replaced by the row's label: only the partial output is kept.
        assertEquals("partial line 1\npartial line 2", tool.output)
        assertEquals(130, tool.exitCode)
        // Trailing whitespace after the marker is allowed.
        assertEquals(ToolStatus.Interrupted, completed("""{"output":"x\n[Command interrupted]  \n","exit_code":130,"error":null}""").status)
        // Exit 130 without the marker is an ordinary failure; the marker with another exit code too.
        assertEquals(ToolStatus.Failed, completed("""{"output":"killed","exit_code":130,"error":null}""").status)
        assertEquals(ToolStatus.Failed, completed("""{"output":"x\n[Command interrupted]","exit_code":1,"error":null}""").status)
    }

    @Test
    fun truthyErrorBeatsTheInterruptMarker() {
        val tool = completed("""{"output":"x\n[Command interrupted]","exit_code":130,"error":"sandbox died"}""")
        assertEquals(ToolStatus.Failed, tool.status)
        assertEquals("the output is kept whole, with the error under it", "x\n[Command interrupted]\nsandbox died", tool.output)
        // A falsy error still lets the marker win.
        assertEquals(ToolStatus.Interrupted, completed("""{"output":"x\n[Command interrupted]","exit_code":130,"error":""}""").status)
    }

    @Test
    fun successFalseIsAFailure() {
        val tool = completed("""{"error": "Text is required", "success": false}""", name = "text_to_speech")
        assertEquals(ToolStatus.Failed, tool.status)
        // success == false alone (no error, no exit code) is still a failure.
        assertEquals(ToolStatus.Failed, completed("""{"success": false}""", name = "text_to_speech").status)
    }

    @Test
    fun exitCodeOnlyIsAFailure() {
        val tool = completed("""{"output": "ls: cannot access 'nope': No such file or directory", "exit_code": 2, "error": null}""")
        assertEquals(ToolStatus.Failed, tool.status)
        assertEquals(2, tool.exitCode)
    }

    @Test
    fun errorStringIsAFailureAndFalsyErrorsAreNot() {
        val notFound = completed(
            """{"content": "", "total_lines": 0, "error": "File not found: /tmp/nope.txt", "not_found": true}""",
            name = "read_file",
        )
        assertEquals(ToolStatus.Failed, notFound.status)
        // Python truthiness: an empty string or false error is no error.
        assertEquals(ToolStatus.Done, completed("""{"output":"ok","exit_code":0,"error":""}""").status)
        assertEquals(ToolStatus.Done, completed("""{"output":"ok","error":false}""").status)
    }

    @Test
    fun emptyFileReadIsASuccess() {
        val tool = completed("""{"content": "", "total_lines": 0, "file_size": 0, "not_found": false}""", name = "read_file")
        assertEquals(ToolStatus.Done, tool.status)
    }

    private fun history(vararg rows: String): List<ChatItem> = ChatReducer.fromHistory(
        HermesJson.decodeFromString(HistoryResult.serializer(), """{"messages":[${rows.joinToString(",")}]}""").messages,
    )

    @Test
    fun orphanNoticeAttachesToTheTool() {
        // replay_cleanup rewrites an interrupted side-effecting result as the notice; the history projection forwards
        // the result `content` of write_file / patch / skill_manage rows.
        val unknown = history(
            """{"role":"user","text":"write it","row_id":1}""",
            """{"role":"tool","name":"write_file","context":"notes.md","tool_call_id":"c1","row_id":2,
               "content":"[Orphan recovery: interrupted side-effecting tool may have executed; its effect is UNKNOWN. Inspect state before retrying.]"}""",
        )
        assertEquals(2, unknown.size)
        val written = unknown[1] as ChatItem.ToolCall
        assertEquals(ToolStatus.Interrupted, written.status)
        assertEquals("May have partially run — check before retrying", written.orphanNote)

        // The dangling-tail UNKNOWN wording maps the same way.
        val dangling = history(
            """{"role":"tool","name":"patch","tool_call_id":"c2",
               "content":"[Orphan recovery: this tool may have executed before Hermes stopped; its effect is UNKNOWN. Inspect current state before retrying.]"}""",
        ).single() as ChatItem.ToolCall
        assertEquals("May have partially run — check before retrying", dangling.orphanNote)

        // The read-only wording (a read-only call in an interrupted side-effecting block).
        val readOnly = history(
            """{"role":"tool","name":"patch","tool_call_id":"c3","content":"[Orphan recovery: interrupted read-only tool did not complete.]"}""",
        ).single() as ChatItem.ToolCall
        assertEquals(ToolStatus.Interrupted, readOnly.status)
        assertEquals("Did not complete", readOnly.orphanNote)
        val dryWording = history(
            """{"role":"tool","name":"skill_manage","tool_call_id":"c4","content":"[Orphan recovery: this read-only tool did not complete and had no effect.]"}""",
        ).single() as ChatItem.ToolCall
        assertEquals("Did not complete", dryWording.orphanNote)

        // Only the result content carries a notice, not the row's text.
        val viaText = history(
            """{"role":"tool","name":"terminal","tool_call_id":"c6","text":"[Orphan recovery: interrupted read-only tool did not complete.]"}""",
        ).single() as ChatItem.ToolCall
        assertEquals(ToolStatus.Done, viaText.status)
        assertNull(viaText.orphanNote)

        // Ordinary tool rows are unchanged.
        val plain = history("""{"role":"tool","name":"write_file","tool_call_id":"c5","content":"Wrote 12 bytes"}""").single() as ChatItem.ToolCall
        assertEquals(ToolStatus.Done, plain.status)
        assertNull(plain.orphanNote)
    }

    @Test
    fun orphanNoticeTextInAMessageIsNotANotice() {
        // Anyone can type the prefix: a user or assistant message starting with it stays a bubble and changes no tool.
        val notice = "[Orphan recovery: interrupted side-effecting tool may have executed; its effect is UNKNOWN. Inspect state before retrying.]"
        val items = history(
            """{"role":"user","text":"run it","row_id":1}""",
            """{"role":"tool","name":"terminal","tool_call_id":"c1","row_id":2}""",
            """{"role":"assistant","text":"$notice","row_id":3}""",
            """{"role":"user","text":"$notice","row_id":4}""",
        )
        assertEquals(listOf("h-1", "c1", "h-3", "h-4"), items.map { it.id })
        val tool = items[1] as ChatItem.ToolCall
        assertEquals(ToolStatus.Done, tool.status)
        assertNull(tool.orphanNote)
        assertEquals(notice, (items[2] as ChatItem.AssistantMessage).text)
        assertEquals(notice, (items[3] as ChatItem.UserMessage).text)
    }

    @Test
    fun stopMarksRunningToolsInterruptedAtTurnEnd() {
        val running = live.feed(
            ev("message.start", seq = 1),
            ev("tool.start", """{"tool_id":"t1","name":"terminal","context":"sleep 60"}""", 2),
            ev("tool.start", """{"tool_id":"t2","name":"read_file"}""", 3),
            ev("tool.complete", """{"tool_id":"t2","name":"read_file","result":{"content":"x"}}""", 4),
        )
        val stopped = running.feed(ev("message.complete", """{"text":"","status":"interrupted"}""", 5))
        val tools = stopped.items.filterIsInstance<ChatItem.ToolCall>()
        assertEquals(listOf(ToolStatus.Interrupted, ToolStatus.Done), tools.map { it.status })
        assertNull(tools[0].output)

        // A normal completion leaves a (stray) running tool alone; an error turn end still fails it.
        val normal = running.feed(ev("message.complete", """{"text":"done","status":"complete"}""", 5))
        assertEquals(ToolStatus.Running, normal.items.filterIsInstance<ChatItem.ToolCall>()[0].status)
        val failed = running.feed(ev("error", """{"message":"boom"}""", 5))
        assertEquals(ToolStatus.Failed, failed.items.filterIsInstance<ChatItem.ToolCall>()[0].status)

        // Only this turn's tools: a stray running row from an earlier turn (above the last user message) is left alone,
        // and a queued echo below the live turn does not hide the turn's own tools.
        val earlier = live.feed(ev("tool.start", """{"tool_id":"old","name":"terminal"}""", 1))
        val turn = ChatReducer.onSubmitted(earlier, "go", "u-l1", flair).feed(
            ev("message.start", seq = 2),
            ev("tool.start", """{"tool_id":"t1","name":"terminal"}""", 3),
        )
        val withQueued = ChatReducer.onSubmitted(turn, "later", "u-l2", flair, queued = true)
        val ended = withQueued.feed(ev("message.complete", """{"text":"","status":"interrupted"}""", 4))
        assertEquals(
            mapOf("old" to ToolStatus.Running, "t1" to ToolStatus.Interrupted),
            ended.items.filterIsInstance<ChatItem.ToolCall>().associate { it.id to it.status },
        )
    }

    @Test
    fun onlyTheFinalInterruptMarkerIsStripped() {
        // The marker quoted earlier in the output is data and stays; only the executor's final line goes.
        val tool = completed("""{"output":"grep hit: [Command interrupted]\n[Command interrupted]\nmore\n[Command interrupted]","exit_code":130,"error":null}""")
        assertEquals(ToolStatus.Interrupted, tool.status)
        assertEquals("grep hit: [Command interrupted]\n[Command interrupted]\nmore", tool.output)
        // A marker that is not the last line is not the interrupt shape.
        assertEquals(ToolStatus.Failed, completed("""{"output":"[Command interrupted]\nafter","exit_code":130,"error":null}""").status)
    }

    // ---- side questions and background tasks ----------------------------------------------------

    @Test
    fun sideQuestionStartsPendingAndCompletesByTaskId() {
        val started = ChatReducer.onSideStarted(live, "t-1", SideKind.Question, "what time is it?")
        val pending = started.items.single() as ChatItem.SideNote
        assertEquals(ChatItem.SideNote("side-t-1", SideKind.Question, "what time is it?", "", pending = true), pending)
        assertEquals(AgentStatus.Idle, started.status)

        val done = started.feed(ev("btw.complete", """{"task_id":"t-1","text":"Noon.","question":"what time is it?"}""", seq = 4))
        assertEquals(ChatItem.SideNote("side-t-1", SideKind.Question, "what time is it?", "Noon.", pending = false), done.items.single())
        assertEquals(AgentStatus.Idle, done.status)

        val bg = ChatReducer.onSideStarted(live, "t-2", SideKind.Background, "index the repo")
            .feed(ev("background.complete", """{"task_id":"t-2","text":"Indexed 42 files."}"""))
        val note = bg.items.single() as ChatItem.SideNote
        assertEquals(SideKind.Background, note.kind)
        assertEquals("index the repo", note.question) // kept: background.complete carries no question
        assertEquals("Indexed 42 files.", note.text)
        assertFalse(note.pending)
    }

    @Test
    fun sideNoteFromAnotherClient() {
        // A completion for a task this app never started (another client, or the RPC result lost): appended anyway.
        val s = live.feed(
            ev("btw.complete", """{"task_id":"t-9","text":"Yes."}"""),
            ev("background.complete", """{"task_id":"t-8","text":"Done.","question":null}"""),
        )
        assertEquals(
            listOf(
                ChatItem.SideNote("side-t-9", SideKind.Question, null, "Yes.", pending = false),
                ChatItem.SideNote("side-t-8", SideKind.Background, null, "Done.", pending = false),
            ),
            s.items,
        )
        // A completion that beat the RPC result is not followed by a second, pending note.
        assertEquals(s.items, ChatReducer.onSideStarted(s, "t-9", SideKind.Question, "really?").items)
        // No task id: nothing to show.
        assertEquals(live, live.feed(ev("btw.complete", """{"text":"orphan"}""")))
    }

    @Test
    fun sideCompletionWithEmptyTextFallsBackToNoAnswer() {
        val started = ChatReducer.onSideStarted(live, "t-1", SideKind.Question, "anything?")
        val empty = started.feed(ev("btw.complete", """{"task_id":"t-1","text":""}"""))
        assertEquals(ChatItem.SideNote("side-t-1", SideKind.Question, "anything?", "No answer", pending = false), empty.items.single())
        val missing = live.feed(ev("background.complete", """{"task_id":"t-2"}"""))
        assertEquals("No answer", (missing.items.single() as ChatItem.SideNote).text)
    }

    @Test
    fun sideNoteAfterAStreamingReplyDoesNotCloseIt() {
        val streaming = live.feed(ev("message.start", seq = 1), ev("message.delta", """{"text":"Hel"}""", seq = 2))
        val withNote = ChatReducer.onSideStarted(streaming, "t-1", SideKind.Question, "side?")
        assertEquals(streaming.status, withNote.status)
        val s = withNote.feed(
            ev("message.delta", """{"text":"lo"}""", seq = 3),
            ev("btw.complete", """{"task_id":"t-1","text":"Side answer."}""", seq = 4),
            ev("message.delta", """{"text":"!"}""", seq = 5),
            ev("message.complete", """{"text":"Hello!"}""", seq = 6),
        )
        assertEquals(2, s.items.size)
        val reply = s.items[0] as ChatItem.AssistantMessage
        assertEquals("Hello!", reply.text)
        assertFalse(reply.streaming)
        assertEquals("Side answer.", (s.items[1] as ChatItem.SideNote).text)
        assertEquals(AgentStatus.Idle, s.status)
    }

    // ---- v0.9.0: connection requests ---------------------------------------------------------------------------

    private val connectionRequestJson = """
        {"op_id":"a442c3e92e99","seq":1,"deadline_at":1761010838.5,"timeout_seconds":300,"tool_call_id":"call_1",
         "targets":[{"name":"linear","kind":"connector","action":"connect","state":"pending","resolved":false},
                    {"name":"github","kind":"connector","action":"connect","state":"pending","resolved":false}]}
    """.trimIndent()

    private fun connectionUpdate(seq: Int, settled: Boolean, linear: String, github: String, settledBy: String? = null) = """
        {"op_id":"a442c3e92e99","seq":$seq,"deadline_at":1761010838.5,"settled":$settled,
         ${settledBy?.let { "\"settled_by\":\"$it\"," }.orEmpty()}
         "owner":{"type":"session","session_id":"$sid"},
         "targets":[{"name":"linear","kind":"connector","action":"connect","state":"$linear"},
                    {"name":"github","kind":"connector","action":"connect","state":"$github"}]}
    """.trimIndent()

    @Test
    fun connectionRequestBecomesACard() {
        val s = live.feed(
            ev("tool.start", """{"tool_id":"call_1","name":"manage_connections"}""", seq = 1),
            ev("connection.request", connectionRequestJson, seq = 2),
        )

        val card = s.items.last() as ChatItem.ConnectionRequest
        assertEquals("conn-a442c3e92e99", card.id)
        assertEquals("a442c3e92e99", card.opId)
        assertNull(card.owner)
        assertEquals(1761010838.5, card.deadlineAt, 0.0)
        assertEquals(listOf("linear", "github"), card.targets.map { it.name })
        assertEquals(listOf("pending", "pending"), card.targets.map { it.state })
        assertFalse(card.settled)
        assertNull(card.settledBy)
        assertEquals(AgentStatus.Connection, s.status)
        assertEquals("Waiting for a connection", s.status.label)
        assertEquals(StatusTone.Amber, s.status.tone)
        // The same request again (a replay) keeps one card.
        assertEquals(1, s.feed(ev("connection.request", connectionRequestJson, session = "")).items.count { it is ChatItem.ConnectionRequest })
        // A request without an op id is no card.
        assertEquals(live, live.feed(ev("connection.request", """{"seq":1,"deadline_at":1,"targets":[]}""")))
    }

    @Test
    fun connectionUpdateReplacesTargetsAndSettles() {
        val opened = live.feed(ev("connection.request", connectionRequestJson, seq = 1))

        val moved = opened.feed(ev("connection.update", connectionUpdate(2, settled = false, linear = "initiated", github = "pending"), seq = 2))
        val card = moved.items.single() as ChatItem.ConnectionRequest
        assertEquals(listOf("initiated", "pending"), card.targets.map { it.state })
        assertEquals("""{"type":"session","session_id":"$sid"}""", card.owner.toString())
        assertFalse(card.settled)
        assertEquals(AgentStatus.Connection, moved.status)

        // An older frame of the operation (by its own seq) moves nothing.
        val stale = moved.feed(ev("connection.update", connectionUpdate(1, settled = false, linear = "pending", github = "pending"), seq = 3))
        assertEquals(card, stale.items.single())

        // An update for an operation with no card (another session's broadcast) is ignored.
        val other = moved.feed(ev("connection.update", connectionUpdate(5, true, "skipped", "skipped").replace("a442c3e92e99", "ffff"), session = ""))
        assertEquals(moved.items, other.items)

        val settled = moved.feed(
            ev("connection.update", connectionUpdate(4, settled = true, linear = "connected", github = "skipped", settledBy = "all_resolved"), seq = 4),
        )
        val done = settled.items.single() as ChatItem.ConnectionRequest
        assertTrue(done.settled)
        assertEquals("all_resolved", done.settledBy)
        assertEquals(listOf("connected", "skipped"), done.targets.map { it.state })
        assertEquals(AgentStatus.Thinking("flair-1"), settled.status)
    }

    @Test
    fun connectionRequestSurvivesResume() {
        val opened = live.feed(ev("connection.request", connectionRequestJson, seq = 7))
        // A resume rebuilds the transcript from the stored history, which never holds the card ...
        val rebuilt = ChatReducer.onSessionBound(opened, "beef0001", null).copy(items = emptyList(), status = AgentStatus.Thinking("x"))
        // ... and its `pending_connection` snapshot brings it back, answerable, with the server's deadline.
        val restored = ChatReducer.onConnectionRequest(rebuilt, obj(connectionRequestJson))
        val card = restored.items.single() as ChatItem.ConnectionRequest
        assertEquals("a442c3e92e99", card.opId)
        assertFalse(card.settled)
        assertEquals(AgentStatus.Connection, restored.status)
        // The replayed event of the new live session finds the card already there.
        val replayed = restored.copy(liveSessionId = "beef0001").feed(ev("connection.request", connectionRequestJson, seq = 3, session = "beef0001"))
        assertEquals(1, replayed.items.size)
        // A snapshot of a card already shown (same live session) keeps it as it is.
        assertEquals(opened, ChatReducer.onConnectionRequest(opened, obj(connectionRequestJson)))
    }

    @Test
    fun displayOperationKeepsItsSuggestions() {
        val display = """{"op_id":"d1","seq":1,"deadline_at":1761010838.5,"targets":[],"display":{"suggested":["linear","github"]}}"""
        val card = live.feed(ev("connection.request", display, seq = 1)).items.single() as ChatItem.ConnectionRequest
        assertEquals(listOf("linear", "github"), card.suggested)
        assertTrue(card.targets.isEmpty())
        // A request without a display block (or a malformed one) suggests nothing.
        val plain = live.feed(ev("connection.request", connectionRequestJson, seq = 1)).items.single() as ChatItem.ConnectionRequest
        assertEquals(emptyList<String>(), plain.suggested)
        val odd = """{"op_id":"d2","seq":1,"deadline_at":1,"targets":[],"display":{"suggested":"linear"}}"""
        assertEquals(emptyList<String>(), (live.feed(ev("connection.request", odd, seq = 1)).items.single() as ChatItem.ConnectionRequest).suggested)
    }

    @Test
    fun envSentTargetContinuesInBrowserOnlyAfterTheNextUpdate() {
        fun update(seq: Int, state: String, url: Boolean) = """
            {"op_id":"m1","seq":$seq,"deadline_at":1761010838.5,"settled":false,
             "targets":[{"name":"notion","kind":"mcp","action":"install","state":"$state"
                         ${if (url) ",\"connect_url\":\"https://auth.example.test/notion\"" else ""},
                         "required_env":[{"name":"NOTION_KEY","required":true,"secret":true}]}]}
        """.trimIndent()
        val opened = live.feed(ev("connection.request", update(1, "pending", url = true), seq = 1))
        fun card(s: ChatState) = s.items.single() as ChatItem.ConnectionRequest
        assertFalse(card(opened).continuesInBrowser(card(opened).targets.single()))

        val sent = ChatReducer.onConnectionEnvSent(opened, "m1", "notion")
        assertEquals(mapOf("notion" to 1L), card(sent).envSentAt)
        // Sent, but no newer frame yet: no browser leg.
        assertFalse(card(sent).continuesInBrowser(card(sent).targets.single()))

        // The next frame still has the link and the row is open: the browser leg is offered.
        val next = sent.feed(ev("connection.update", update(2, "initiated", url = true), seq = 2))
        assertTrue(card(next).continuesInBrowser(card(next).targets.single()))
        // Without a link, or once resolved, it is not.
        val noLink = sent.feed(ev("connection.update", update(2, "pending", url = false), seq = 2))
        assertFalse(card(noLink).continuesInBrowser(card(noLink).targets.single()))
        val done = sent.feed(ev("connection.update", update(2, "connected", url = true), seq = 2))
        assertFalse(card(done).continuesInBrowser(card(done).targets.single()))

        // A send that failed takes the mark back.
        assertEquals(emptyMap<String, Long>(), card(ChatReducer.onConnectionEnvFailed(sent, "m1", "notion")).envSentAt)
        // No card for the op: unchanged.
        assertEquals(opened, ChatReducer.onConnectionEnvSent(opened, "nope", "notion"))
    }

    @Test
    fun turnErrorSettlesAnOpenConnectionCard() {
        val s = live.feed(
            ev("connection.request", connectionRequestJson, seq = 1),
            ev("error", """{"message":"boom"}""", seq = 2),
        )
        assertTrue((s.items.first() as ChatItem.ConnectionRequest).settled)
        assertEquals(AgentStatus.Idle, s.status)
    }

    @Test
    fun anyTurnEndSettlesAnOpenConnectionCard() {
        // A lost settling update must not leave live buttons (or the status pinned at "Waiting for a connection").
        val opened = live.feed(ev("message.start", seq = 1), ev("connection.request", connectionRequestJson, seq = 2))
        val completed = opened.feed(ev("message.complete", """{"text":"done"}""", seq = 3))
        assertTrue((completed.items.first { it is ChatItem.ConnectionRequest } as ChatItem.ConnectionRequest).settled)
        assertEquals(AgentStatus.Idle, completed.status)
        val stopped = opened.feed(ev("message.complete", """{"text":"","status":"interrupted"}""", seq = 3))
        assertTrue((stopped.items.first { it is ChatItem.ConnectionRequest } as ChatItem.ConnectionRequest).settled)
    }

    // ---- v0.9.0: todo checklists --------------------------------------------------------------------------------

    private fun todosJson(revision: Int, vararg entries: String) =
        """{"todos":[${entries.joinToString(",")}],"revision":$revision}"""

    private fun todo(id: String, status: String, parent: String? = null, content: String = "Task $id") =
        """{"id":"$id","content":"$content","status":"$status"${parent?.let { ",\"parent\":\"$it\"" } ?: ""}}"""

    @Test
    fun todoUpdatedRendersAChecklist() {
        val s = live.feed(
            ev("message.start", seq = 1),
            ev("tool.start", """{"tool_id":"call_t","name":"todo_list"}""", seq = 2),
            ev(
                "todo.updated",
                todosJson(1, todo("1", "completed"), todo("2", "in_progress"), todo("2a", "pending", parent = "2"), todo("3", "weird")),
                seq = 3,
            ),
        )

        val card = s.items.last() as ChatItem.Todos
        assertEquals(TODOS_ID, card.id)
        assertEquals(1, card.revision)
        assertEquals(
            listOf(
                TodoEntry("1", "Task 1", TodoStatus.Completed),
                TodoEntry("2", "Task 2", TodoStatus.InProgress),
                TodoEntry("2a", "Task 2a", TodoStatus.Pending, parent = "2"),
                TodoEntry("3", "Task 3", TodoStatus.Pending), // an unknown status reads as pending
            ),
            card.todos,
        )
        // A newer snapshot replaces the card in place: it keeps its position below later rows.
        val later = s.feed(
            ev("tool.complete", """{"tool_id":"call_t","name":"todo_list","result":{}}""", seq = 4),
            ev("message.start", seq = 5),
            ev("todo.updated", todosJson(2, todo("1", "completed"), todo("2", "cancelled")), seq = 6),
        )
        assertEquals(listOf("call_t", TODOS_ID, "a-5"), later.items.map { it.id }) // the empty a-1 bubble was dropped
        val replaced = later.items[1] as ChatItem.Todos
        assertEquals(2, replaced.revision)
        assertEquals(listOf(TodoStatus.Completed, TodoStatus.Cancelled), replaced.todos.map { it.status })
        // Malformed snapshots never throw: no list is no change; an entry without an id is skipped.
        assertEquals(later, later.feed(ev("todo.updated", """{"revision":9}""")))
        assertEquals(later, later.feed(ev("todo.updated", """{"todos":"nope","revision":9}""")))
        val sparse = later.feed(ev("todo.updated", """{"todos":[{"content":"x"},7,${todo("4", "pending")}],"revision":"x3"}"""))
        assertEquals(later.items, sparse.items) // an unreadable revision is a malformed snapshot: ignored
        val skipped = later.feed(ev("todo.updated", """{"todos":[{"content":"x"},7,${todo("4", "pending")}],"revision":3}"""))
        assertEquals(listOf("4"), (skipped.items[1] as ChatItem.Todos).todos.map { it.id })
    }

    @Test
    fun noStaleTodoAfterAClear() {
        val cleared = live.feed(ev("todo.updated", todosJson(5, todo("1", "pending")), seq = 1))
            .feed(ev("todo.updated", todosJson(6), seq = 2))
        assertEquals(emptyList<ChatItem>(), cleared.items.filterIsInstance<ChatItem.Todos>())
        assertEquals(6, cleared.todoRevision)
        // A replay of an older snapshot, live or as a resume's seed, does not bring the card back.
        val replay = cleared.feed(ev("todo.updated", todosJson(5, todo("1", "pending")), seq = 3))
        assertEquals(cleared.items, replay.items)
        val seed = ChatReducer.onTodoState(cleared, obj(todosJson(4, todo("1", "pending"))))
        assertEquals(cleared.items, seed.items)
        // The next real revision does.
        assertEquals(1, cleared.feed(ev("todo.updated", todosJson(7, todo("2", "pending")), seq = 4)).items.count { it is ChatItem.Todos })
    }

    @Test
    fun staleSeedAfterANewerLiveEventIsIgnored() {
        val s = live.feed(ev("todo.updated", todosJson(4, todo("1", "completed")), seq = 1))
        val older = ChatReducer.onTodoState(s, obj(todosJson(3, todo("1", "pending"))))
        assertEquals(TodoStatus.Completed, (older.items.single() as ChatItem.Todos).todos.single().status)
        val equal = ChatReducer.onTodoState(s, obj(todosJson(4, todo("1", "pending"), todo("2", "pending"))))
        assertEquals(2, (equal.items.single() as ChatItem.Todos).todos.size)
        // A new live session has its own counter.
        val fresh = ChatReducer.onSessionBound(s, "other-live", null)
        assertEquals(-1, fresh.todoRevision)
        val seeded = ChatReducer.onTodoState(fresh, obj(todosJson(1, todo("1", "pending"))))
        assertEquals(1, (seeded.items.single() as ChatItem.Todos).revision)
    }

    @Test
    fun staleTodoRevisionIsIgnored() {
        val s = live.feed(ev("todo.updated", todosJson(3, todo("1", "in_progress")), seq = 1))
        val stale = s.feed(ev("todo.updated", todosJson(2, todo("1", "pending"), todo("2", "pending")), seq = 2))
        assertEquals(s.items, stale.items)
        // An equal revision replaces (the same snapshot, from the event and the tool row).
        val same = s.feed(ev("todo.updated", todosJson(3, todo("1", "completed")), seq = 3))
        assertEquals(TodoStatus.Completed, (same.items.single() as ChatItem.Todos).todos.single().status)
    }

    @Test
    fun toolCompleteMirrorsTodos() {
        val s = live.feed(
            ev("tool.start", """{"tool_id":"call_t","name":"todo_list"}""", seq = 1),
            ev(
                "tool.complete",
                """{"tool_id":"call_t","name":"todo_list","result":{"todos":[],"revision":1,"summary":{"total":2}},
                    "todos":[${todo("1", "pending")},${todo("1a", "completed", parent = "1")}],"revision":1}""",
                seq = 2,
            ),
        )
        assertEquals(listOf("call_t", TODOS_ID), s.items.map { it.id })
        assertEquals(ToolStatus.Done, (s.items.first() as ChatItem.ToolCall).status)
        val card = s.items.last() as ChatItem.Todos
        assertEquals(listOf("1", "1a"), card.todos.map { it.id })
        assertEquals("1", card.todos[1].parent)
        // The `todo.updated` that follows at the same revision keeps one card.
        val event = s.feed(ev("todo.updated", todosJson(1, todo("1", "pending"), todo("1a", "completed", parent = "1")), seq = 3))
        assertEquals(s.items, event.items)
        // A tool.complete without todos (any other tool) leaves the card alone.
        val other = event.feed(ev("tool.complete", """{"tool_id":"call_x","name":"terminal","result":{"exit_code":0}}""", seq = 4))
        assertEquals(card, other.items.single { it is ChatItem.Todos })
    }

    @Test
    fun emptyTodosAtRevisionOneClearsTheList() {
        val s = live.feed(
            ev("todo.updated", todosJson(1, todo("1", "pending")), seq = 1),
            ev("message.start", seq = 2),
        )
        val cleared = s.feed(ev("todo.updated", todosJson(2), seq = 3))
        assertTrue(cleared.items.none { it is ChatItem.Todos })
        // The first snapshot can be the clear itself: nothing to show.
        assertEquals(live.items, live.feed(ev("todo.updated", todosJson(1), seq = 1)).items)
    }

    @Test
    fun resumeTodoStateSeedsTheCard() {
        val history = ChatReducer.fromHistory(HermesJson.decodeFromString(HistoryResult.serializer(), historyJson).messages)
        val resumed = live.copy(items = history)
        val seeded = ChatReducer.onTodoState(resumed, obj(todosJson(4, todo("1", "in_progress"))))
        assertEquals(history.map { it.id } + TODOS_ID, seeded.items.map { it.id })
        assertEquals(4, (seeded.items.last() as ChatItem.Todos).revision)
        // The snapshot is authoritative: it replaces a carried card even at a lower revision.
        val carried = live.copy(items = history + ChatItem.Todos(revision = 6, todos = listOf(TodoEntry("9", "old", TodoStatus.Pending))))
        val replaced = ChatReducer.onTodoState(carried, obj(todosJson(4, todo("1", "in_progress"))))
        assertEquals(listOf("1"), (replaced.items.last() as ChatItem.Todos).todos.map { it.id })
        // No snapshot keeps the carried card; a snapshot that cleared the list removes it.
        assertEquals(carried, ChatReducer.onTodoState(carried, null))
        assertTrue(ChatReducer.onTodoState(carried, obj(todosJson(7))).items.none { it is ChatItem.Todos })
    }
    // ---- status.update notices (Hermes handoff 2026-11-09) ----------------------------------------

    private val fallback = "\u26a0\ufe0f Model fallback: claude-opus-5-5 via anthropic unavailable (rate limit); using hf:moonshotai/Kimi-K3.1-Pro via synthetic. Primary retry eligible in ~60 s; recovery is not guaranteed."

    @Test
    fun lifecycleWarningBecomesANoticeLine() {
        val s = live.feed(ev("status.update", """{"kind":"lifecycle","text":"$fallback"}""", seq = 7))
        val notice = s.items.single() as ChatItem.Notice
        assertEquals("n-7", notice.id)
        assertTrue(notice.warning)
        assertTrue(notice.text.startsWith("Model fallback: claude-opus-5-5"))
        assertFalse(notice.text.contains("\u26a0"))
        assertEquals(AgentStatus.Idle, s.status)
    }

    @Test
    fun warnKindIsANoticeEvenWithoutTheMarker() {
        val s = live.feed(ev("status.update", """{"kind":"warn","text":"Honcho unreachable, memory is read-only"}"""))
        val notice = s.items.single() as ChatItem.Notice
        assertTrue(notice.warning)
        assertEquals("Honcho unreachable, memory is read-only", notice.text)
    }

    @Test
    fun plainLifecycleProcessAndEmptyStatusesAreIgnored() {
        val s = live.feed(
            ev("status.update", """{"kind":"lifecycle","text":"Session ready"}"""),
            ev("status.update", """{"kind":"process","text":"Subagent Task Completed: x"}"""),
            ev("status.update", """{"kind":"heartbeat","text":"tick"}"""),
            ev("status.update", """{"kind":"warn","text":"   "}"""),
            ev("status.update", """{"kind":"status"}"""),
        )
        assertEquals(live, s)
    }

    @Test
    fun noticeLandsMidTurnWithoutClosingTheReply() {
        val s = live.feed(
            ev("message.start", seq = 1),
            ev("message.delta", """{"text":"Hel"}""", seq = 2),
            ev("status.update", """{"kind":"lifecycle","text":"$fallback"}""", seq = 3),
            ev("message.delta", """{"text":"lo"}""", seq = 4),
        )
        assertEquals(listOf("a-1", "n-3"), s.items.map { it.id })
        val reply = s.items[0] as ChatItem.AssistantMessage
        assertEquals("Hello", reply.text)
        assertTrue(reply.streaming)
        assertEquals(AgentStatus.Replying, s.status)
    }

    /** The shapes Hermes really sends are pinned by [RecordedStatusTest]; this covers the ends no recording has. */
    @Test
    fun aTurnEndOrALostConnectionEndsTheCompactingState() {
        val going = live.feed(ev("status.update", """{"kind":"compacting","text":"🗜️ Compacting context — summarizing earlier conversation so I can continue..."}""", seq = 1))
        assertTrue(going.compacting)
        assertTrue(going.items.isEmpty())
        assertFalse(going.feed(ev("message.complete", """{"text":"ok"}""", seq = 5)).compacting)
        assertFalse(ChatReducer.onConnectionLost(going).compacting)
    }

    @Test
    fun terminalFailureLinesAreErrorNotices() {
        val s = live.feed(ev("status.update", """{"kind":"lifecycle","text":"❌ API failed after 3 retries — connection reset"}""", seq = 4))
        val notice = s.items.single() as ChatItem.Notice
        assertTrue(notice.error)
        assertFalse(notice.warning)
        assertEquals("API failed after 3 retries — connection reset", notice.text)
    }

    @Test
    fun noticesSurviveANewSessionBinding() {
        val s = live.feed(ev("status.update", """{"kind":"warn","text":"x"}""", seq = 1))
        val rebound = ChatReducer.onSessionBound(s, "other", null)
        assertEquals(1, rebound.items.size)
        assertFalse(rebound.compacting)
    }

    // ---- stray provider control tokens ----------------------------------------------------------

    @Test
    fun leakedControlTokenTailIsStrippedFromTheStartOfAReply() {
        val streamed = live.feed(
            ev("message.start", seq = 1),
            ev("message.delta", """{"text":"ep|> I'm Kimi"}""", seq = 2),
            ev("message.delta", """{"text":", running on Synthetic."}""", seq = 3),
        )
        assertEquals("I'm Kimi, running on Synthetic.", (streamed.items.single() as ChatItem.AssistantMessage).text)

        val completed = live.feed(ev("message.complete", """{"text":"<|im_end|>\nHello"}""", seq = 1))
        assertEquals("Hello", (completed.items.single() as ChatItem.AssistantMessage).text)

        // Only the very start of a message; a pipe later in the text is content.
        val inner = live.feed(ev("message.complete", """{"text":"a | b |> c"}""", seq = 1))
        assertEquals("a | b |> c", (inner.items.single() as ChatItem.AssistantMessage).text)
        val mid = live.feed(
            ev("message.start", seq = 1),
            ev("message.delta", """{"text":"Use "}""", seq = 2),
            ev("message.delta", """{"text":"ep|> as a flag"}""", seq = 3),
        )
        assertEquals("Use ep|> as a flag", (mid.items.single() as ChatItem.AssistantMessage).text)
    }

    @Test
    fun historyRepliesAreStrippedToo() {
        val json = """{"count":1,"messages":[{"role":"assistant","text":"ep|> Done.","row_id":4}]}"""
        val items = ChatReducer.fromHistory(HermesJson.decodeFromString(HistoryResult.serializer(), json).messages)
        assertEquals("Done.", (items.single() as ChatItem.AssistantMessage).text)
    }

    // ---- row ids across binds to new live sessions -----------------------------------------------

    @Test
    fun repeatedBindsToNewLiveSessionsNeverMintTheSameIdTwice() {
        // Legacy wire: each resume after the orphan grace binds a new live id whose seq restarts, so its first reply
        // lands on the same seq as the last one, while the rebuilt transcript keeps the earlier ids.
        val s = listOf("live-a", "live-b", "live-c", "live-d").fold(ChatState()) { state, liveId ->
            ChatReducer.onSubmitted(ChatReducer.onSessionBound(state, liveId, "stored-1"), "again", "u-$liveId", flair).feed(
                ev("message.start", seq = 2, session = liveId),
                ev("message.complete", """{"text":"reply","status":"complete"}""", 3, session = liveId),
                ev("status.update", """{"kind":"warn","text":"careful"}""", 4, session = liveId),
            )
        }
        val ids = s.items.map { it.id }
        assertEquals(12, ids.size)
        assertEquals("every row id is unique: $ids", ids.size, ids.toSet().size)
    }

    @Test
    fun aLocalIdARowAlreadyHasIsSkipped() {
        val carried = ChatState(liveSessionId = sid, items = listOf(ChatItem.Notice("n-l1", "carried", warning = true)))
        val s = carried.feed(ev("status.update", """{"kind":"warn","text":"new"}"""))
        assertEquals(listOf("n-l1", "n-l2"), s.items.map { it.id })
    }

    // ---- Hermes 1.0 tool.complete: `result` as JSON text, `is_error` -----------------------------

    private fun gatewayCompleted(result: String, isError: Boolean): ChatItem.ToolCall =
        live.feed(
            ev("tool.start", """{"tool_id":"t1","name":"terminal"}""", 1),
            ev("tool.complete", """{"tool_id":"t1","name":"terminal","is_error":$isError,"result":${JsonPrimitive(result)}}""", 2),
        ).items.single() as ChatItem.ToolCall

    @Test
    fun aHermes10StringResultIsReadAsTheObjectItHolds() {
        // The recorded 1.0 shape (recorded-gateway-v1-turn.jsonl).
        val ok = gatewayCompleted("""{"output": "tsukaima-probe", "exit_code": 0, "error": null}""", isError = false)
        assertEquals(ToolStatus.Done, ok.status)
        assertEquals(0, ok.exitCode)
        assertEquals("tsukaima-probe", ok.output)

        val failed = gatewayCompleted("""{"output": "nope", "exit_code": 1, "error": null}""", isError = true)
        assertEquals(ToolStatus.Failed, failed.status)
        assertEquals(1, failed.exitCode)

        val stopped = gatewayCompleted("""{"output": "line 1\n[Command interrupted]", "exit_code": 130, "error": null}""", isError = true)
        assertEquals(ToolStatus.Interrupted, stopped.status)
        assertEquals("line 1", stopped.output)
    }

    @Test
    fun isErrorAloneIsAFailure() {
        assertEquals(ToolStatus.Failed, gatewayCompleted("Error: the browser crashed", isError = true).status)
        assertEquals(ToolStatus.Failed, gatewayCompleted("""{"output": "looks fine"}""", isError = true).status)
        assertEquals(ToolStatus.Done, gatewayCompleted("plain text", isError = false).status)
    }

    // ---- Hermes 1.0: a queued admission settled without running ---------------------------------

    private fun settled(outcome: String) = ev("message.complete", """{"text":"","content":"","admission_id":"q-1","outcome":"$outcome"}""", 3)

    @Test
    fun aCancelledOrSteeredQueuedAdmissionDoesNotEndTheRunningTurn() {
        val running = ChatReducer.onSubmitted(live, "first", "u-1", flair).feed(
            ev("message.start", seq = 1),
            ev("message.delta", """{"text":"working"}""", 2),
        )
        val queued = ChatReducer.onSubmitted(running, "second", "u-2", flair, queued = true)
        for (outcome in listOf("cancelled", "steered")) {
            val s = queued.feed(settled(outcome))
            assertEquals(outcome, AgentStatus.Replying, s.status)
            assertTrue(outcome, (s.items.single { it.id == "a-1" } as ChatItem.AssistantMessage).streaming)
            assertTrue(outcome, (s.items.single { it.id == "u-2" } as ChatItem.UserMessage).queued)
            assertEquals("the watermark still moves", 3L, s.lastSeq)
        }
    }

    @Test
    fun aSettledQueuedAdmissionBetweenTurnsDoesNotStartTheWaitingEcho() {
        val running = ChatReducer.onSubmitted(live, "first", "u-1", flair).feed(ev("message.start", seq = 1))
        val ended = ChatReducer.onSubmitted(running, "second", "u-2", flair, queued = true)
            .feed(ev("message.complete", """{"text":"done","status":"complete"}""", 2))
        assertTrue(ended.queuedTurnNext)

        val s = ended.feed(settled("steered"))
        assertTrue((s.items.single { it.id == "u-2" } as ChatItem.UserMessage).queued)
        assertTrue(s.queuedTurnNext)
    }

    @Test
    fun theRunningTurnsOwnInterruptedEndStillEndsItThoughItsOutcomeReadsCancelled() {
        val s = ChatReducer.onSubmitted(live, "sleep 60", "u-1", flair).feed(
            ev("message.start", seq = 1),
            ev("message.complete", """{"text":"","admission_id":"a-own","outcome":"cancelled","status":"interrupted"}""", 2),
        )
        assertEquals(AgentStatus.Idle, s.status)
    }

    /** An event whose Hermes 1.0 envelope names its admission. */
    private fun admitted(type: String, payload: String, seq: Long, admission: String) =
        Frame.Event(type, sid, seq, obj(payload), admissionId = admission)

    @Test
    fun theEnvelopeAdmissionOfADecodedMessageStartIsTheRunningTurnsUntilItEnds() {
        val start = JsonRpc.decodeFrames(
            """{"jsonrpc":"2.0","method":"event","params":{"authority_epoch":3,"execution_generation":1,"admission_id":"a-own","type":"message.start","session_id":"$sid","payload":{"turn_id":"t-1"},"seq":1}}""",
        ).single()
        val running = ChatReducer.onSubmitted(live, "first", "u-1", flair).feed(start)
        assertEquals("a-own", running.turnAdmission)

        val ended = running.feed(ev("message.complete", """{"text":"done","admission_id":"a-own","outcome":"completed","status":"complete"}""", 2))
        assertNull(ended.turnAdmission)
        assertEquals(AgentStatus.Idle, ended.status)
    }

    @Test
    fun aCancelledOrSteeredEndWithAStatusForAnotherAdmissionDoesNotEndTheRunningTurn() {
        val running = ChatReducer.onSubmitted(live, "first", "u-1", flair).feed(
            admitted("message.start", """{"turn_id":"t-1"}""", 1, "a-own"),
            ev("message.delta", """{"text":"working"}""", 2),
        )
        val queued = ChatReducer.onSubmitted(running, "second", "u-2", flair, queued = true)
        val foreign = listOf(
            // The queued row's admission in the payload, or only in the envelope.
            ev("message.complete", """{"text":"","admission_id":"q-1","outcome":"cancelled","status":"interrupted"}""", 3),
            admitted("message.complete", """{"text":"","outcome":"steered","status":"complete"}""", 3, "q-1"),
        )
        for (end in foreign) {
            val s = queued.feed(end)
            assertEquals(end.toString(), AgentStatus.Replying, s.status)
            assertTrue((s.items.single { it.id == "a-1" } as ChatItem.AssistantMessage).streaming)
            assertTrue((s.items.single { it.id == "u-2" } as ChatItem.UserMessage).queued)
            assertEquals("a-own", s.turnAdmission)
            assertEquals("the watermark still moves", 3L, s.lastSeq)
        }

        val own = queued.feed(admitted("message.complete", """{"text":"","outcome":"cancelled","status":"interrupted"}""", 3, "a-own"))
        assertEquals(AgentStatus.Idle, own.status)
    }

    @Test
    fun withTheRunningTurnsAdmissionUnknownACancelledEndWithAStatusEndsTheTurn() {
        val s = ChatReducer.onSubmitted(live, "sleep 60", "u-1", flair).feed(
            ev("message.start", seq = 1),
            ev("message.complete", """{"text":"","admission_id":"q-1","outcome":"cancelled","status":"interrupted"}""", 2),
        )
        assertEquals(AgentStatus.Idle, s.status)
    }

    @Test
    fun aNewLiveIdForgetsTheRunningTurnsAdmissionAndTheSameOneKeepsIt() {
        val running = live.feed(admitted("message.start", "{}", 1, "a-own"))
        assertEquals("a-own", ChatReducer.onSessionBound(running, sid, null).turnAdmission)
        assertNull(ChatReducer.onSessionBound(running, "other", null).turnAdmission)
    }

    // ---- a rebuild keeps rows the history never holds -----------------------------------------------

    @Test
    fun aRebuildKeepsFinishedSideAnswersAndEndedSubagentRowsWhereTheySat() {
        val history = listOf(
            ChatItem.UserMessage("h-1", "first", rowId = 1),
            ChatItem.AssistantMessage("h-2", "reply", streaming = false, reasoning = null, rowId = 2),
        )
        val before = listOf(
            ChatItem.UserMessage("u-1", "first", rowId = 1),
            ChatItem.SideNote("side-t-1", SideKind.Question, "what time is it?", "Noon.", pending = false),
            ChatItem.Subagent("sub-1", "read the logs", SubagentStatus.Done, summary = "nothing odd"),
            ChatItem.Subagent("sub-2", "fetch the page", SubagentStatus.Failed),
            ChatItem.AssistantMessage("a-3", "reply", streaming = false, reasoning = null, rowId = 2),
            ChatItem.SideNote("side-t-2", SideKind.Background, null, "Backup done.", pending = false),
        )

        val rebuilt = ChatReducer.rebuild(history, before)

        assertEquals(listOf("u-1", "side-t-1", "sub-1", "sub-2", "a-3", "side-t-2"), rebuilt.map { it.id })
        assertEquals(before.subList(1, 4), rebuilt.subList(1, 4))
        assertEquals(before[5], rebuilt[5])
        assertEquals(listOf("u-1", "a-3"), ChatReducer.rebuild(history, before, carry = false).map { it.id })
    }

    // ---- a rebuild keeps user echoes the history does not hold yet ------------------------------

    @Test
    fun aRebuildKeepsQueuedEchoesAnUnreadSteerAndAJustSentMessageLast() {
        val history = listOf(
            ChatItem.UserMessage("h-1", "first", rowId = 1),
            ChatItem.AssistantMessage("h-2", "reply", streaming = false, reasoning = null, rowId = 2),
        )
        val before = listOf(
            ChatItem.UserMessage("u-1", "first", rowId = 1),
            ChatItem.AssistantMessage("a-3", "reply", streaming = false, reasoning = null, rowId = 2),
            ChatItem.UserMessage("u-2", "just sent"),
            ChatItem.UserMessage("u-3", "read this too", steer = true, steerWaiting = true),
            ChatItem.UserMessage("u-4", "later", queued = true),
            ChatItem.UserMessage("u-5", "not sent", failed = true),
        )

        val rebuilt = ChatReducer.rebuild(history, before)

        assertEquals("a failed echo is the caller's to put back", listOf("u-1", "a-3", "u-2", "u-3", "u-4"), rebuilt.map { it.id })
        assertEquals(before.subList(2, 5), rebuilt.subList(2, 5))
        assertEquals(listOf("u-1", "a-3"), ChatReducer.rebuild(history, before, carry = false).map { it.id })
    }

    @Test
    fun aRebuildDoesNotDoubleAnEchoTheHistoryAlreadyHoldsOrCarryAnOlderOne() {
        val history = listOf(
            ChatItem.UserMessage("h-1", "old question", rowId = 1),
            ChatItem.AssistantMessage("h-2", "old reply", streaming = false, reasoning = null, rowId = 2),
            ChatItem.UserMessage("h-3", "new question", rowId = 3),
        )
        val before = listOf(
            // Above a row that survived: an earlier turn the history holds under a row the echo never learned.
            ChatItem.UserMessage("u-1", "old question"),
            ChatItem.AssistantMessage("a-2", "old reply", streaming = false, reasoning = null, rowId = 2),
            // The turn started on the server, which stored its row: the history row is this echo.
            ChatItem.UserMessage("u-3", "new question"),
        )

        assertEquals(listOf("h-1", "a-2", "h-3"), ChatReducer.rebuild(history, before).map { it.id })
    }

    // ---- Hermes 1.0: the title in session.info and session.updated (LER-7) ----------------------

    @Test
    fun aHermes10TitleComesFromSessionInfoAndARenameFromSessionUpdated() {
        // The recorded 1.0 shapes (recorded-gateway-v1-turn.jsonl): the auto-title in session.info, a rename after.
        val titled = live.feed(ev("session.info", """{"model":"m","title":"Use the terminal tool to run: echo…"}""", 1))
        assertEquals("Use the terminal tool to run: echo…", titled.title)
        assertEquals("a snapshot without a title keeps it", titled.title, titled.feed(ev("session.info", """{"running":false,"title":""}""", 2)).title)

        val renamed = titled.feed(
            ev("session.updated", """{"session_id":"$sid","revision":2,"operation":"rename","title":"probe renamed"}""", 3),
        )
        assertEquals("probe renamed", renamed.title)
        val archived = renamed.feed(ev("session.updated", """{"session_id":"$sid","revision":3,"operation":"archive","archived":true}""", 4))
        assertEquals("another operation changes no title", "probe renamed", archived.title)
        val other = renamed.feed(ev("session.updated", """{"session_id":"other","operation":"rename","title":"Not ours"}""", 5))
        assertEquals("a rename of another session changes no title", "probe renamed", other.title)

        // The info of session.create / resume goes through the same path.
        assertEquals("Kernel", ChatReducer.onSessionInfo(live, obj("""{"title":"Kernel"}""")).title)
    }

    // ---- a blank thinking.delta is the server clearing its spinner (LER-8) ----------------------

    @Test
    fun aBlankThinkingDeltaKeepsRunningAndReplying() {
        val running = live.feed(ev("message.start", seq = 1), ev("tool.generating", """{"name":"terminal"}""", 2))
        assertEquals(AgentStatus.Tool("shell command"), running.status)
        assertEquals(AgentStatus.Tool("shell command"), running.feed(ev("thinking.delta", """{"text":""}""", 3)).status)

        val replying = live.feed(ev("message.start", seq = 1), ev("message.delta", """{"text":"Hi"}""", 2))
        assertEquals(AgentStatus.Replying, replying.feed(ev("thinking.delta", """{"text":""}""", 3)).status)
        assertEquals(AgentStatus.Replying, replying.feed(ev("thinking.delta", seq = 3)).status)

        assertEquals("a blank delta starts nothing", AgentStatus.Idle, live.feed(ev("thinking.delta", """{"text":" "}""")).status)
        assertTrue(
            "real thinking text still shows",
            replying.feed(ev("thinking.delta", """{"text":"pondering"}""", 3)).status is AgentStatus.Thinking,
        )
    }

    // ---- request.cancel {reason: resolved} keeps the card the user answered (pr:F5) --------------

    @Test
    fun aResolvedRequestCancelKeepsAnAnsweredCardAndAnyOtherCancelStillRemovesIt() {
        val waiting = live.feed(
            approvalRequest,
            prompt("srq-u", "sudo", """"command":"sudo apt update""""),
            clarifyRequest("srq-q"),
        )
        val answered = ChatReducer.onClarifyAnswered(
            ChatReducer.onSecretAnswered(ChatReducer.onApprovalAnswered(waiting, "srq-1", flair), "srq-u", declined = false, flair),
            "srq-q", mapOf("q1" to "a"), flair,
        )
        for (id in listOf("srq-1", "srq-u", "srq-q")) {
            val resolved = answered.feed(ev("request.cancel", """{"id":"$id","method":"x","reason":"resolved"}"""))
            assertEquals(id, answered, resolved)
            val refused = answered.feed(ev("request.cancel", """{"id":"$id","reason":"refused"}"""))
            assertTrue(id, refused.items.none { it.id == id })
        }

        // Resolved by another client before this one answered: the card still goes.
        val elsewhere = waiting.feed(ev("request.cancel", """{"id":"srq-u","reason":"resolved"}"""))
        assertTrue(elsewhere.items.none { it.id == "srq-u" })
    }

    // ---- the approval description (pr:F6) -------------------------------------------------------

    @Test
    fun anApprovalCardKeepsTheDescriptionHermesGives() {
        val withReason = live.feed(
            Frame.ServerRequest(
                "srq-d", "approval",
                obj("""{"session_id":"$sid","request_id":"r","command":"rm -rf /","description":"recursive delete"}"""),
            ),
        ).items.single() as ChatItem.Approval
        assertEquals("recursive delete", withReason.description)

        val blank = live.feed(
            Frame.ServerRequest("srq-e", "approval", obj("""{"session_id":"$sid","request_id":"r","description":"  "}""")),
        ).items.single() as ChatItem.Approval
        assertNull(blank.description)
    }
}
