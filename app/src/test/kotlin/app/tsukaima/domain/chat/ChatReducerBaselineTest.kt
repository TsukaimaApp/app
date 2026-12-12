package app.tsukaima.domain.chat

import kotlinx.serialization.json.jsonObject
import app.tsukaima.data.api.HermesJson
import app.tsukaima.data.gateway.Frame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Baseline rules of [ChatReducer] that a fix for the Hermes 1.0 reducer findings (string `tool.complete` results,
 * cancelled or steered `message.complete` frames, rows a reconnect rebuild drops, duplicate row ids) must keep:
 *
 * - a rebuild carries the rows the history never holds (side notes, pending or finished, notices, the todo card, command notes);
 * - a `tool.complete` whose `result` is a JSON object (the shape Hermes 0.23 sends) is Done, Failed or, for a
 *   terminal command stopped with exit 130 and the interrupt marker, Interrupted;
 * - a normal `message.complete` (legacy, legacy without a status, and the 1.0 shape of the running turn's own
 *   admission) ends the turn and the status goes Idle;
 * - every row id the reducer mints within one bound live session is unique.
 *
 * Deliberately not pinned: whether a new live id resets the local id counter, and whether a rebuild drops local
 * user echoes the history does not hold yet. Both are what the fixes change.
 */
class ChatReducerBaselineTest {
    private val sid = "d4fb0dea"
    private val flair: () -> String = { "flair" }

    private fun obj(s: String) = HermesJson.parseToJsonElement(s).jsonObject

    private fun ev(type: String, payload: String = "{}", seq: Long? = null, session: String = sid, generation: Long? = null) =
        Frame.Event(type, session, seq, obj(payload), generation)

    private fun ChatState.feed(vararg frames: Frame): ChatState =
        frames.fold(this) { s, f -> ChatReducer.reduce(s, f, flair) }

    private val live = ChatState(liveSessionId = sid)

    private fun assertUniqueIds(items: List<ChatItem>) {
        val ids = items.map { it.id }
        assertEquals("every row id is unique: $ids", ids.size, ids.toSet().size)
    }

    // ---- rebuild carries rows the history never holds ------------------------------------------

    @Test
    fun aRebuildCarriesPendingSideNotesNoticesTodosAndCommandNotesBelowTheRowTheySatUnder() {
        val todos = ChatItem.Todos(revision = 3, todos = listOf(TodoEntry("1", "check the kernel", TodoStatus.Pending)))
        val before = listOf(
            ChatItem.UserMessage("h-1", "what kernel is this?", rowId = 1),
            ChatItem.SideNote("side-t1", SideKind.Question, "and the uptime?", text = "", pending = true),
            ChatItem.Notice("n-5", "Model fallback: primary unavailable", warning = true),
            ChatItem.AssistantMessage("a-3", "6.17.2-1-pve", streaming = false, reasoning = null, rowId = 2),
            todos,
            ChatItem.CommandNote("cmd-1", "/usage"),
        )
        val history = listOf(
            ChatItem.UserMessage("h-1", "what kernel is this?", rowId = 1),
            ChatItem.AssistantMessage("h-2", "6.17.2-1-pve", streaming = false, reasoning = null, rowId = 2),
        )

        val rebuilt = ChatReducer.rebuild(history, before)

        assertEquals(listOf("h-1", "side-t1", "n-5", "a-3", "todos", "cmd-1"), rebuilt.map { it.id })
        assertEquals("the carried rows are the same rows", before[1], rebuilt[1])
        assertEquals(before[2], rebuilt[2])
        assertEquals(todos, rebuilt[4])
        assertEquals(before[5], rebuilt[5])
        assertUniqueIds(rebuilt)
    }

    @Test
    fun carriedRowsWithNoSurvivingRowAboveThemGoLast() {
        val notice = ChatItem.Notice("n-l1", "Context compacted", warning = false)
        val command = ChatItem.CommandNote("cmd-2", "/status", output = "ok", pending = false)
        val history = listOf(ChatItem.UserMessage("h-7", "hello", rowId = 7))

        val rebuilt = ChatReducer.rebuild(history, listOf(notice, command))

        assertEquals(listOf("h-7", "n-l1", "cmd-2"), rebuilt.map { it.id })
    }

    @Test
    fun aRebuildWithoutCarryKeepsOnlyTheHistory() {
        val before = listOf(
            ChatItem.UserMessage("h-1", "hi", rowId = 1),
            ChatItem.Notice("n-2", "careful", warning = true),
            ChatItem.SideNote("side-t1", SideKind.Background, null, text = "", pending = true),
            ChatItem.CommandNote("cmd-1", "/usage"),
        )
        val history = listOf(ChatItem.UserMessage("h-1", "hi", rowId = 1))

        assertEquals(listOf("h-1"), ChatReducer.rebuild(history, before, carry = false).map { it.id })
    }

    // ---- legacy object-result tool.complete -----------------------------------------------------

    private fun completed(result: String, name: String = "terminal"): ChatItem.ToolCall =
        live.feed(
            ev("tool.start", """{"tool_id":"call_1","name":"$name"}""", 1),
            ev("tool.complete", """{"tool_id":"call_1","name":"$name","duration_s":0.2,"result":$result}""", 2),
        ).items.single() as ChatItem.ToolCall

    @Test
    fun aLegacyObjectResultWithExitZeroIsDoneWithItsOutputAndExitCode() {
        val tool = completed("""{"output":"Linux claude 6.17.2-1-pve","exit_code":0,"error":null}""")
        assertEquals(ToolStatus.Done, tool.status)
        assertEquals("Linux claude 6.17.2-1-pve", tool.output)
        assertEquals(0, tool.exitCode)
        assertEquals(0.2, tool.durationS!!, 0.0)
        assertFalse(tool.outputPending)
    }

    @Test
    fun aLegacyObjectResultWithANonZeroExitCodeIsFailed() {
        val tool = completed("""{"output":"ls: cannot access 'nope'","exit_code":2,"error":null}""")
        assertEquals(ToolStatus.Failed, tool.status)
        assertEquals(2, tool.exitCode)
    }

    @Test
    fun aLegacyObjectResultWithATruthyErrorOrSuccessFalseIsFailed() {
        assertEquals(ToolStatus.Failed, completed("""{"content":"","error":"File not found: /tmp/x"}""", name = "read_file").status)
        assertEquals(ToolStatus.Failed, completed("""{"success":false}""", name = "text_to_speech").status)
        assertEquals("a falsy error is no error", ToolStatus.Done, completed("""{"output":"ok","exit_code":0,"error":""}""").status)
    }

    @Test
    fun aLegacyTerminalCommandStoppedWithExit130AndTheMarkerIsInterruptedWithoutTheMarkerLine() {
        val tool = completed("""{"output":"line 1\nline 2\n[Command interrupted]","exit_code":130,"error":null}""")
        assertEquals(ToolStatus.Interrupted, tool.status)
        assertEquals("line 1\nline 2", tool.output)
        assertEquals(130, tool.exitCode)
    }

    @Test
    fun aLegacyExit130WithATruthyErrorIsFailedNotInterrupted() {
        val tool = completed("""{"output":"x\n[Command interrupted]","exit_code":130,"error":"sandbox died"}""")
        assertEquals(ToolStatus.Failed, tool.status)
        assertEquals(130, tool.exitCode)
    }

    // ---- a normal message.complete ends the turn ------------------------------------------------

    @Test
    fun aLegacyMessageCompleteWithStatusCompleteEndsTheTurnAndGoesIdle() {
        val sent = ChatReducer.onSubmitted(live, "what kernel?", "u-1", flair)
        assertTrue(sent.status is AgentStatus.Thinking)

        val s = sent.feed(
            ev("message.start", seq = 1),
            ev("message.delta", """{"text":"The kernel"}""", 2),
            ev("message.complete", """{"text":"The kernel is 6.17.","status":"complete","usage":{}}""", 3),
        )

        assertEquals(AgentStatus.Idle, s.status)
        val reply = s.items.last() as ChatItem.AssistantMessage
        assertEquals("The kernel is 6.17.", reply.text)
        assertFalse(reply.streaming)
        assertFalse(s.items.any { it is ChatItem.AssistantMessage && it.streaming })
    }

    @Test
    fun aLegacyMessageCompleteWithoutAStatusStillEndsTheTurnAndGoesIdle() {
        // Hermes 0.23 sent some completions with no `status` at all (recorded-fallback-turns.jsonl: "pong").
        val s = ChatReducer.onSubmitted(live, "ping", "u-1", flair).feed(
            ev("message.start", seq = 1),
            ev("message.delta", """{"text":"po"}""", 2),
            ev("message.complete", """{"text":"pong","usage":{"model":"m"}}""", 3),
        )

        assertEquals(AgentStatus.Idle, s.status)
        val reply = s.items.last() as ChatItem.AssistantMessage
        assertEquals("pong", reply.text)
        assertFalse(reply.streaming)
    }

    @Test
    fun aMessageCompleteOfTheRunningTurnsOwnAdmissionInTheHermes10ShapeEndsTheTurnAndGoesIdle() {
        val admission = "8de0be19a6584f68ae39a1160d7f35c0"
        val s = ChatReducer.onSubmitted(live, "say done", "u-1", flair).feed(
            ev("message.start", """{"turn_id":"t-1","admission_id":"$admission"}""", 1, generation = 1),
            ev("message.delta", """{"text":"done","turn_id":"t-1","segment":0,"offset":0}""", 2, generation = 1),
            ev(
                "message.complete",
                """{"text":"done","content":"done","admission_id":"$admission","outcome":"completed","status":"complete"}""",
                3,
                generation = 1,
            ),
        )

        assertEquals(AgentStatus.Idle, s.status)
        val reply = s.items.last() as ChatItem.AssistantMessage
        assertEquals("done", reply.text)
        assertFalse(reply.streaming)
    }

    @Test
    fun aMessageCompleteBelowATerminalToolPutsTheReplyUnderTheToolAndGoesIdle() {
        val s = ChatReducer.onSubmitted(live, "uname?", "u-1", flair).feed(
            ev("message.start", seq = 1),
            ev("tool.start", """{"tool_id":"call_1","name":"terminal"}""", 2),
            ev("tool.complete", """{"tool_id":"call_1","name":"terminal","result":{"output":"Linux","exit_code":0,"error":null}}""", 3),
            ev("message.complete", """{"text":"It is Linux.","status":"complete"}""", 4),
        )

        assertEquals(AgentStatus.Idle, s.status)
        assertEquals(listOf("u-1", "call_1"), s.items.take(2).map { it.id })
        val reply = s.items.last() as ChatItem.AssistantMessage
        assertEquals("It is Linux.", reply.text)
        assertFalse(reply.streaming)
    }

    @Test
    fun aNormalMessageCompleteKeepsAWaitingQueuedEchoQueuedForTheNextTurn() {
        val running = ChatReducer.onSubmitted(live, "first", "u-1", flair).feed(ev("message.start", seq = 1))
        val queued = ChatReducer.onSubmitted(running, "second", "u-2", flair, queued = true)

        val s = queued.feed(ev("message.complete", """{"text":"done with first","status":"complete"}""", 2))

        assertEquals(AgentStatus.Idle, s.status)
        val echo = s.items.last() as ChatItem.UserMessage
        assertEquals("u-2", echo.id)
        assertTrue(echo.queued)
        assertFalse(echo.failed)
        assertTrue(s.queuedTurnNext)
    }

    @Test
    fun anInterruptedMessageCompleteEndsTheTurnAndMarksItsStillRunningToolInterrupted() {
        val s = ChatReducer.onSubmitted(live, "sleep 60", "u-1", flair).feed(
            ev("message.start", seq = 1),
            ev("tool.start", """{"tool_id":"call_1","name":"terminal"}""", 2),
            ev("message.complete", """{"text":"","status":"interrupted"}""", 3),
        )

        assertEquals(AgentStatus.Idle, s.status)
        assertEquals(ToolStatus.Interrupted, (s.items.single { it.id == "call_1" } as ChatItem.ToolCall).status)
    }

    // ---- ids are unique within one bind ---------------------------------------------------------

    @Test
    fun rowsFromEventsWithoutASeqGetDistinctIdsAcrossTurnsOfOneBind() {
        val bound = ChatReducer.onSessionBound(ChatState(), sid, "stored-1")
        val first = ChatReducer.onSubmitted(bound, "one", "u-1", flair).feed(
            ev("message.start"),
            ev("message.delta", """{"text":"hello"}"""),
            ev("message.complete", """{"text":"hello","status":"complete"}"""),
            ev("status.update", """{"kind":"warn","text":"careful"}"""),
        )
        val second = ChatReducer.onSubmitted(first, "two", "u-2", flair).feed(
            ev("message.start"),
            ev("message.interim", """{"text":"looking"}"""),
            ev("message.delta", """{"text":"x"}"""),
            ev("status.update", """{"kind":"lifecycle","text":"❌ retries exhausted"}"""),
            ev("error", """{"message":"boom"}"""),
        )

        assertTrue("the turn rows are all there", second.items.size >= 7)
        assertUniqueIds(second.items)
    }

    @Test
    fun aSeqIdAlreadyTakenFallsBackToADistinctLocalId() {
        // Not bound to a live session: no replay watermark, so a second frame with the same seq is applied.
        val s = ChatState().feed(
            ev("message.start", seq = 5),
            ev("message.complete", """{"text":"first","status":"complete"}""", 6),
            ev("message.start", seq = 5),
            ev("message.complete", """{"text":"second","status":"complete"}""", 6),
        )

        val replies = s.items.filterIsInstance<ChatItem.AssistantMessage>()
        assertEquals(listOf("first", "second"), replies.map { it.text })
        assertUniqueIds(s.items)
    }

    @Test
    fun aGlobalEventWithASeqTheLiveSessionAlreadyUsedGetsADistinctId() {
        val s = live.feed(
            ev("status.update", """{"kind":"warn","text":"live warning"}""", 4),
            ev("status.update", """{"kind":"warn","text":"global warning"}""", 4, session = ""),
        )

        assertEquals(2, s.items.filterIsInstance<ChatItem.Notice>().size)
        assertUniqueIds(s.items)
    }

    @Test
    fun aSameLiveRebindKeepsMintingIdsThatDoNotCollideWithRowsAlreadyShown() {
        val shown = ChatReducer.onSessionBound(ChatState(), sid, "stored-1").feed(
            ev("status.update", """{"kind":"warn","text":"one"}"""),
            ev("message.start"),
            ev("message.complete", """{"text":"reply","status":"complete"}"""),
        )

        // A reconnect inside the grace window re-attaches the same live session.
        val rebound = ChatReducer.onSessionBound(shown, sid, null).feed(
            ev("status.update", """{"kind":"warn","text":"two"}"""),
            ev("message.start"),
            ev("message.complete", """{"text":"another","status":"complete"}"""),
        )

        assertEquals(4, rebound.items.size)
        assertUniqueIds(rebound.items)
    }

    @Test
    fun rowsCarriedByARebuildAndRowsMintedAfterItInTheSameBindHaveDistinctIds() {
        val shown = ChatReducer.onSessionBound(ChatState(), sid, "stored-1").let {
            ChatReducer.onSubmitted(it, "hi", "u-1", flair)
        }.feed(
            ev("status.update", """{"kind":"warn","text":"before the rebuild"}"""),
            ev("message.start"),
            ev("message.complete", """{"text":"hello","status":"complete","persisted_turn":{"user_row_id":1,"final_assistant_row_id":2}}"""),
        )
        val history = listOf(
            ChatItem.UserMessage("h-1", "hi", rowId = 1),
            ChatItem.AssistantMessage("h-2", "hello", streaming = false, reasoning = null, rowId = 2),
        )
        val rebuilt = shown.copy(items = ChatReducer.rebuild(history, shown.items))
        assertTrue("the notice was carried", rebuilt.items.any { it is ChatItem.Notice })

        val after = rebuilt.feed(
            ev("status.update", """{"kind":"warn","text":"after the rebuild"}"""),
            ev("message.start"),
            ev("message.complete", """{"text":"again","status":"complete"}"""),
        )

        assertEquals(2, after.items.filterIsInstance<ChatItem.Notice>().size)
        assertUniqueIds(after.items)
    }
}
