package app.tsukaima.domain.chat

import app.tsukaima.data.api.HermesJson
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Direct reducer tests for the parts of the command-note and connection-settle reducers that the ChatViewModel tests
 * do not reach: a command note started while a queued echo waits goes above the echo ([ChatReducer.onCommandStarted]
 * pins queued echoes to the bottom), [ChatReducer.onCommandDropped] removes only the CommandNote with that id, and
 * [ChatReducer.onConnectionSettled] is idempotent and ignores an operation it has no card for.
 */
class ChatReducerCommandNotesTest {
    private val flair: () -> String = { "flair" }

    @Test
    fun aCommandStartedWhileAnEchoIsQueuedGoesAboveTheEcho() {
        val s = ChatState(
            items = listOf(
                ChatItem.UserMessage("u1", "hi"),
                ChatItem.UserMessage("q", "later", queued = true),
            ),
        )

        val next = ChatReducer.onCommandStarted(s, "c1", "/model")

        assertEquals(listOf("u1", "c1", "q"), next.items.map { it.id })
        assertEquals(ChatItem.CommandNote("c1", "/model", pending = true), next.items[1])
    }

    @Test
    fun aCommandStartedWithNothingQueuedIsAppendedAtTheBottom() {
        val s = ChatState(items = listOf(ChatItem.UserMessage("u1", "hi")))

        val next = ChatReducer.onCommandStarted(s, "c1", "/model")

        assertEquals(listOf("u1", "c1"), next.items.map { it.id })
    }

    @Test
    fun droppingACommandNoteKeepsAnotherItemWithTheSameId() {
        val s = ChatState(
            items = listOf(
                ChatItem.UserMessage("c1", "same id, not a note"),
                ChatItem.CommandNote("c1", "/skill"),
                ChatItem.CommandNote("c2", "/model"),
            ),
        )

        val next = ChatReducer.onCommandDropped(s, "c1")

        assertEquals(
            listOf(ChatItem.UserMessage("c1", "same id, not a note"), ChatItem.CommandNote("c2", "/model")),
            next.items,
        )
    }

    private fun waitingOnConnection(): ChatState {
        val payload = HermesJson.parseToJsonElement(
            """{"op_id":"op-1","seq":1,"deadline_at":1761010838.5,
               "targets":[{"name":"linear","kind":"connector","action":"connect","state":"pending","resolved":false}]}""",
        ).jsonObject
        val s = ChatReducer.onConnectionRequest(ChatState(), payload)
        assertEquals(AgentStatus.Connection, s.status)
        return s
    }

    @Test
    fun settlingAConnectionSettlesItsCardAndEndsTheWait() {
        val s = waitingOnConnection()

        val next = ChatReducer.onConnectionSettled(s, "op-1", flair)

        val card = next.items.single() as ChatItem.ConnectionRequest
        assertTrue(card.settled)
        assertNotEquals(AgentStatus.Connection, next.status)
        assertEquals(AgentStatus.Thinking("flair"), next.status)
    }

    @Test
    fun settlingAnAlreadySettledConnectionReturnsTheSameState() {
        val settled = ChatReducer.onConnectionSettled(waitingOnConnection(), "op-1", flair)

        assertSame(settled, ChatReducer.onConnectionSettled(settled, "op-1", flair))
    }

    @Test
    fun settlingAnUnknownOperationLeavesTheStateUnchanged() {
        val s = waitingOnConnection()

        assertSame(s, ChatReducer.onConnectionSettled(s, "unknown-op", flair))
    }
}
