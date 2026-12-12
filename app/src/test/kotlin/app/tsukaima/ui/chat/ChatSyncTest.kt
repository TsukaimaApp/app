package app.tsukaima.ui.chat

import app.tsukaima.data.api.WorkspacesDto
import app.tsukaima.data.gateway.Frame
import app.tsukaima.data.gateway.SessionResumed
import app.tsukaima.data.gateway.TranscriptMessage
import app.tsukaima.domain.chat.ChatItem
import app.tsukaima.domain.chat.ChatReducer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The pure [ChatSync] decoders, called directly rather than through the view model's fakes. */
class ChatSyncTest {
    private fun obj(s: String): JsonObject = Json.parseToJsonElement(s).jsonObject

    @Test
    fun `workspace paths list the default, then projects and their folders, then repos, without blanks or repeats`() {
        val dto = WorkspacesDto(
            projects = listOf(obj("""{"primary_path":"/home/u/p","folders":[{"path":"/home/u/p/sub"},{"path":""}]}""")),
            repos = listOf(obj("""{"root":"/home/u/r"}"""), obj("""{"path":"/home/u/p"}""")),
            defaultCwd = "/home/u",
        )
        assertEquals(listOf("/home/u", "/home/u/p", "/home/u/p/sub", "/home/u/r"), ChatSync.workspacePaths(dto))
    }

    @Test
    fun `a path is shortened with a tilde only under the home directory itself`() {
        assertEquals("~", ChatSync.displayPath("/home/u", "/home/u"))
        assertEquals("~/p", ChatSync.displayPath("/home/u/p", "/home/u"))
        assertEquals("/home/user2", ChatSync.displayPath("/home/user2", "/home/u"))
    }

    @Test
    fun `without a known home a path is shown as it is`() {
        assertEquals("/x", ChatSync.displayPath("/x", null))
        assertEquals("/x", ChatSync.displayPath("/x", ""))
    }

    @Test
    fun `a toast shows the first non-blank line, trimmed`() {
        assertEquals("first", ChatSync.toastLine("\n  first  \nsecond"))
        assertEquals("", ChatSync.toastLine(" "))
    }

    @Test
    fun `a long toast line is cut to 160 characters ending in an ellipsis`() {
        val line = ChatSync.toastLine("x".repeat(200))
        assertEquals(160, line.length)
        assertTrue(line.endsWith("…"))
    }

    @Test
    fun `an open request without an id or a method is dropped`() {
        assertNull(ChatSync.openRequest(obj("""{"method":"approval"}"""), "L"))
        assertNull(ChatSync.openRequest(obj("""{"id":"srq"}"""), "L"))
    }

    @Test
    fun `an open request is bound to the live session and keeps its other params`() {
        val request = ChatSync.openRequest(
            obj("""{"id":"srq","method":"approval","params":{"session_id":"old","command":"ls"}}"""),
            "L",
        )!!
        assertEquals("srq", request.id)
        assertEquals("approval", request.method)
        assertEquals(JsonPrimitive("L"), request.params["session_id"])
        assertEquals(JsonPrimitive("ls"), request.params["command"])
    }

    @Test
    fun `a pending approval gets a synthetic id from its request id`() {
        val request = ChatSync.pendingApproval(obj("""{"request_id":"r1"}"""), "L")
        assertEquals("pending-r1", request.id)
        assertEquals("approval", request.method)
        assertEquals(JsonPrimitive("L"), request.params["session_id"])
    }

    @Test
    fun `a pending approval without a request id cannot be answered`() {
        assertEquals("pending-", ChatSync.pendingApproval(obj("{}"), "L").id)
        val card = ChatItem.Approval(id = "pending-", requestId = "", command = "", toolName = "", answered = false)
        assertFalse(ChatSync.answerable(card))
    }

    @Test
    fun `a running resume adds the reply streamed so far after the history`() {
        val messages = listOf(TranscriptMessage("user", "hi", rowId = 1))
        val items = ChatSync.transcript(
            SessionResumed("L", messages = messages, running = true, inflight = obj("""{"assistant":"Hel"}""")),
        )
        assertEquals(ChatReducer.fromHistory(messages), items.dropLast(1))
        assertEquals(ChatItem.AssistantMessage("a-inflight", "Hel", streaming = true, reasoning = null), items.last())
    }

    @Test
    fun `a resume that is not running, or has no streamed text, is only its history`() {
        val messages = listOf(TranscriptMessage("user", "hi", rowId = 1))
        val history = ChatReducer.fromHistory(messages)
        assertEquals(
            history,
            ChatSync.transcript(SessionResumed("L", messages = messages, running = false, inflight = obj("""{"assistant":"Hel"}"""))),
        )
        assertEquals(
            history,
            ChatSync.transcript(SessionResumed("L", messages = messages, running = true, inflight = obj("""{"assistant":""}"""))),
        )
    }

    @Test
    fun `a replay skips non-object events and reads its cursor and truncation`() {
        val replay = ChatSync.replay(
            obj("""{"events":[1,{"type":"x","session_id":"L","seq":3}],"latest_seq":7,"truncated":true}"""),
        )
        assertEquals(listOf(Frame.Event("x", "L", 3, JsonObject(emptyMap()))), replay.events)
        assertEquals(7L, replay.latestSeq)
        assertTrue(replay.truncated)
    }

    @Test
    fun `an empty replay has no cursor, is not truncated and has no open requests`() {
        val replay = ChatSync.replay(obj("{}"))
        assertTrue(replay.events.isEmpty())
        assertNull(replay.latestSeq)
        assertFalse(replay.truncated)
        assertTrue(replay.openRequests.isEmpty())
    }
}
