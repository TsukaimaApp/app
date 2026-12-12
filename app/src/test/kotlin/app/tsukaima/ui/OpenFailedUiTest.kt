package app.tsukaima.ui

import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import app.tsukaima.domain.chat.ChatState
import app.tsukaima.domain.chat.OutboxMessage
import app.tsukaima.ui.chat.ChatActions
import app.tsukaima.ui.chat.ChatContent
import app.tsukaima.ui.chat.ChatUiState
import org.junit.Assert.assertEquals
import org.junit.Test

/** A new chat whose open failed (D18): the error and Retry, and what is waiting to be sent under them. */
class OpenFailedUiTest : ComposeUiTest() {

    private val error = "Couldn’t open this chat: Hermes timed out"

    private fun render(outbox: List<OutboxMessage>, actions: ChatActions) = setThemed {
        ChatContent(
            state = ChatUiState(chat = ChatState(), isNew = true, openError = error, outbox = outbox),
            showMenu = false, onDrawer = {}, onStatus = {}, actions = actions,
        )
    }

    @Test
    fun `an open that failed lists the queued messages under the error and Retry, each with its Cancel`() {
        val cancelled = mutableListOf<String>()
        var retries = 0
        render(
            listOf(OutboxMessage("o1", "Book the dentist", at = 1L), OutboxMessage("o2", "And remind me Friday", at = 2L)),
            ChatActions(onCancelOffline = { cancelled += it }, onRetryOpen = { retries++ }),
        )

        compose.onNodeWithText(error).assertExists()
        compose.onNodeWithText("Retry").performClick()
        assertEquals(1, retries)
        compose.onNodeWithText("Book the dentist").assertExists()
        compose.onNodeWithText("And remind me Friday").assertExists()
        compose.onAllNodesWithText("Cancel").assertCountEquals(2)
        compose.onAllNodesWithText("Cancel")[1].performScrollTo().performClick()
        assertEquals(listOf("o2"), cancelled)
    }

    @Test
    fun `an open that failed with nothing queued shows only the error and Retry`() {
        render(emptyList(), ChatActions())

        compose.onNodeWithText(error).assertExists()
        compose.onNodeWithText("Retry").assertExists()
        compose.onNodeWithText("Cancel").assertDoesNotExist()
    }
}
