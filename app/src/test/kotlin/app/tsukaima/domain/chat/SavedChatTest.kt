package app.tsukaima.domain.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The save/restore edges of [SavedChat] the recorded round trip in RecordedProcessesTest does not reach. */
class SavedChatTest {
    @Test
    fun aLongChatKeepsOnlyItsNewestRowsInTheSavedCopy() {
        val chat = List(450) { ChatItem.UserMessage("u-$it", "message $it") }
        val saved = SavedChat.save(chat, now = 1L)
        assertEquals(SavedChat.MAX_ITEMS, saved.items.size)
        assertEquals("u-50", saved.items.first().id)
        assertEquals("u-449", saved.items.last().id)
    }

    @Test
    fun queuedAndWaitingSteerMessagesAreLeftOutAndASentSteerComesBackAsASteer() {
        val chat = listOf(
            ChatItem.UserMessage("queued", "later", queued = true),
            ChatItem.UserMessage("waiting", "turn left", steer = true, steerWaiting = true),
            ChatItem.UserMessage("sent", "turn right", steer = true),
        )
        val back = SavedChat.items(SavedChat.save(chat, now = 1L))
        assertEquals(listOf("sent"), back.map { it.id })
        assertTrue((back.single() as ChatItem.UserMessage).steer)
    }

    @Test
    fun aToolWithAnUnknownStatusAndNoOutputComesBackDoneAndAsksForItsOutput() {
        val back = SavedChat.items(SavedTranscript(0, listOf(SavedItem("tool", "t", status = "Bogus"))))
        val tool = back.single() as ChatItem.ToolCall
        assertEquals(ToolStatus.Done, tool.status)
        assertTrue(tool.outputPending)
    }

    @Test
    fun aRowOfAnUnknownKindIsDropped() {
        val saved = SavedTranscript(0, listOf(SavedItem("weird", "x"), SavedItem("user", "u", "hi")))
        assertEquals(listOf("u"), SavedChat.items(saved).map { it.id })
    }
}
