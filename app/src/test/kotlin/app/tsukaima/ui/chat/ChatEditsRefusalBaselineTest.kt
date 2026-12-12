package app.tsukaima.ui.chat

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import app.tsukaima.data.gateway.GatewayClosedException
import app.tsukaima.data.gateway.GatewaySession
import app.tsukaima.data.gateway.RewoundThenFailed
import app.tsukaima.data.gateway.RpcException
import app.tsukaima.data.gateway.RpcTransport
import app.tsukaima.domain.chat.AgentStatus
import app.tsukaima.domain.chat.ChatItem
import app.tsukaima.domain.chat.ChatState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.lang.reflect.Proxy

/**
 * Baseline for how [ChatEdits] answers a refused Edit or Regenerate today, before the Hermes 1.0 refusal reasons are
 * mapped (TC-6): the Hermes 0.23 codes 4009 (a turn still running: the wait toast, the edit stays armed), 4018 (the
 * target row is gone: edit mode ends, the text stays as a new message) and 5070–5072 (storage failed after the cut:
 * the history is reloaded), and the 1.0 [RewoundThenFailed] path (the cut stood, the send did not). A mapping of the
 * 1.0 reasons must keep every one of these as it is.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatEditsRefusalBaselineTest {
    private val live = "d4fb0dea"
    private val draft = "half a message about the logs"
    private val edited = "and the init system?"
    private val wait = "Wait for the reply to finish"

    private class Transport : RpcTransport {
        val calls = mutableListOf<Pair<String, JsonObject>>()
        var submitError: IOException? = null

        override suspend fun request(method: String, params: JsonObject): JsonObject {
            calls += method to params
            if (method == "prompt.submit") submitError?.let { throw it }
            return JsonObject(emptyMap())
        }

        override fun respond(id: String, result: JsonObject) = true
        override fun respondError(id: String, code: Int, message: String) = true

        fun submits() = calls.count { it.first == "prompt.submit" }
    }

    private inner class Harness(scope: TestScope) {
        val transport = Transport()
        val toasts = mutableListOf<String>()
        val reloads = mutableListOf<String>()
        val state = MutableStateFlow(
            ChatUiState(
                chat = ChatState(
                    items = listOf(
                        ChatItem.UserMessage("u1", "what kernel?", rowId = 1),
                        ChatItem.AssistantMessage("a2", "6.17.2", streaming = false, reasoning = null, rowId = 2),
                        ChatItem.UserMessage("u3", "and the distro?", rowId = 3),
                        ChatItem.AssistantMessage("a4", "Debian", streaming = false, reasoning = null, rowId = 4),
                    ),
                    liveSessionId = live,
                ),
                input = draft,
            ),
        )
        private val backend = Proxy.newProxyInstance(ChatBackend::class.java.classLoader, arrayOf(ChatBackend::class.java)) { _, m, args ->
            if (m.name == "toast") toasts += args[0] as String else error("unexpected ChatBackend.${m.name}")
        } as ChatBackend
        private val session = GatewaySession(transport)
        private val attachments = ChatAttachments(session, backend, scope, StandardTestDispatcher(scope.testScheduler), state) { live }
        private var minted = 0
        val edits = ChatEdits(
            session, backend, scope, state, attachments, flair = { "flair" }, forgetFailed = {}, reload = { reloads += it },
            nextLocalId = { "u-l${++minted}" },
        )
        val s get() = state.value
        val ids: List<String> get() = s.chat.items.map { it.id }
        val all = listOf("u1", "a2", "u3", "a4")

        /** Edit on u3, then send [edited] in its place. */
        fun editAndSend() {
            edits.edit("u3")
            edits.send(live, edited, 3)
        }
    }

    // ---- 4009: a turn is still running ---------------------------------------------------------------------

    @Test
    fun anEditRefusedAsBusyShowsTheWaitToastAndStaysArmedOnItsRow() = runTest {
        val h = Harness(this)
        h.transport.submitError = RpcException(4009, "session busy")

        h.editAndSend()
        advanceUntilIdle()

        assertEquals(listOf(wait), h.toasts)
        assertEquals("the transcript snapshot comes back, without the unsent bubble", h.all, h.ids)
        assertEquals(AgentStatus.Idle, h.s.chat.status)
        assertEquals(edited, h.s.input)
        assertEquals(3L, h.s.pendingEdit)
        assertEquals(draft, h.s.draftBeforeEdit)
        assertTrue("nothing was archived on the server", h.reloads.isEmpty())
    }

    @Test
    fun aRegenerateRefusedAsBusyShowsTheWaitToastAndLeavesTheComposerAlone() = runTest {
        val h = Harness(this)
        h.transport.submitError = RpcException(4009, "session busy")

        h.edits.regenerate("a4")
        advanceUntilIdle()

        assertEquals(listOf(wait), h.toasts)
        assertEquals(h.all, h.ids)
        assertEquals(AgentStatus.Idle, h.s.chat.status)
        assertEquals(draft, h.s.input)
        assertNull(h.s.pendingEdit)
        assertTrue(h.reloads.isEmpty())
    }

    @Test
    fun anEditSentWhileATurnRunsGetsTheWaitToastWithoutAnyRequest() = runTest {
        val h = Harness(this)
        h.edits.edit("u3")
        h.state.value = h.s.copy(chat = h.s.chat.copy(status = AgentStatus.Thinking("flair")))

        h.edits.send(live, edited, 3)
        advanceUntilIdle()

        assertEquals(listOf(wait), h.toasts)
        assertEquals(0, h.transport.submits())
        assertEquals(h.all, h.ids)
        assertEquals("the edit stays in the composer, armed", 3L, h.s.pendingEdit)
    }

    @Test
    fun aRefusalWhileTheChatWentOfflineKeepsItOffline() = runTest {
        val h = Harness(this)
        h.transport.submitError = RpcException(4009, "session busy")

        h.editAndSend()
        h.state.value = h.s.copy(chat = h.s.chat.copy(status = AgentStatus.Offline)) // the socket dropped meanwhile
        advanceUntilIdle()

        assertEquals(AgentStatus.Offline, h.s.chat.status)
        assertEquals(h.all, h.ids)
    }

    // ---- 4018: the target row is gone ----------------------------------------------------------------------

    @Test
    fun anEditWhoseTargetIsGoneLeavesEditModeAndKeepsTheTextUnderTheDraft() = runTest {
        val h = Harness(this)
        h.transport.submitError = RpcException(4018, "target user message is no longer in session history")

        h.editAndSend()
        advanceUntilIdle()

        assertEquals(listOf("That message is gone — send it as a new message or cancel"), h.toasts)
        assertNull("a dead row is not edited again", h.s.pendingEdit)
        assertNull(h.s.draftBeforeEdit)
        assertFalse(h.s.editDropsAttachments)
        assertEquals("$draft\n\n$edited", h.s.input)
        assertEquals(h.all, h.ids)
        assertEquals(AgentStatus.Idle, h.s.chat.status)
        assertTrue(h.reloads.isEmpty())
    }

    @Test
    fun aRegenerateWhoseTargetIsGoneToastsTheServerReason() = runTest {
        val h = Harness(this)
        h.transport.submitError = RpcException(4018, "target user message is no longer in session history")

        h.edits.regenerate("a4")
        advanceUntilIdle()

        assertEquals(listOf("Couldn’t regenerate the reply: target user message is no longer in session history"), h.toasts)
        assertEquals(h.all, h.ids)
        assertEquals(draft, h.s.input)
        assertNull(h.s.pendingEdit)
    }

    // ---- 5070–5072: storage failed after the cut -----------------------------------------------------------

    @Test
    fun anEditRefusedByAStorageFailureReloadsTheHistoryAndKeepsTheText() = runTest {
        val h = Harness(this)
        val why = "Session storage could not be written, so this message was not saved: the disk is full."
        h.transport.submitError = RpcException(5070, why)

        h.editAndSend()
        advanceUntilIdle()

        assertEquals(listOf(live), h.reloads)
        assertEquals("the server message is shown as it is", listOf(why), h.toasts)
        assertFalse("the cut is not undone: the server archived those rows", "u3" in h.ids)
        assertNull(h.s.pendingEdit)
        assertNull(h.s.draftBeforeEdit)
        assertEquals("$draft\n\n$edited", h.s.input)
        assertEquals(AgentStatus.Idle, h.s.chat.status)
    }

    @Test
    fun aRegenerateRefusedByAStorageFailureReloadsTheHistory() = runTest {
        val h = Harness(this)
        h.transport.submitError = RpcException(5070, "storage unavailable")

        h.edits.regenerate("a4")
        advanceUntilIdle()

        assertEquals(listOf(live), h.reloads)
        assertEquals(listOf("storage unavailable"), h.toasts)
        assertFalse("u3" in h.ids)
        assertEquals(draft, h.s.input)
    }

    @Test
    fun everyCodeFrom5070To5072ReloadsTheHistory() = runTest {
        for (code in 5070..5072) {
            val h = Harness(this)
            h.transport.submitError = RpcException(code, "storage error $code")

            h.editAndSend()
            advanceUntilIdle()

            assertEquals("code $code", listOf(live), h.reloads)
            assertEquals("code $code", listOf("storage error $code"), h.toasts)
            assertNull("code $code", h.s.pendingEdit)
        }
    }

    // ---- Hermes 1.0: the cut stood, the send failed ([RewoundThenFailed]) ----------------------------------

    @Test
    fun anEditWhoseCutStoodToastsThatTheLaterTurnsAreGone() = runTest {
        val h = Harness(this)
        h.transport.submitError = RewoundThenFailed(GatewayClosedException())

        h.editAndSend()
        advanceUntilIdle()

        assertEquals(
            listOf("Couldn’t send the edited message: gateway closed. The later turns are gone; the text is in the composer"),
            h.toasts,
        )
        assertEquals(listOf("u1", "a2"), h.ids)
        assertEquals(listOf(live), h.reloads)
        assertEquals("$draft\n\n$edited", h.s.input)
        assertNull(h.s.pendingEdit)
        assertNull(h.s.draftBeforeEdit)
        assertFalse(h.s.editDropsAttachments)
        assertEquals(AgentStatus.Idle, h.s.chat.status)
    }

    @Test
    fun aRegenerateWhoseCutStoodToastsThatTheLaterTurnsAreGone() = runTest {
        val h = Harness(this)
        h.transport.submitError = RewoundThenFailed(GatewayClosedException())

        h.edits.regenerate("a4")
        advanceUntilIdle()

        assertEquals(
            listOf("Couldn’t regenerate the reply: gateway closed. The later turns are gone; the text is in the composer"),
            h.toasts,
        )
        assertEquals(listOf("u1", "a2"), h.ids)
        assertEquals(listOf(live), h.reloads)
        assertEquals("$draft\n\nand the distro?", h.s.input)
        assertNull(h.s.pendingEdit)
    }

    @Test
    fun aRefusalAfterTheCutStoodIsStillACutNotAWait() = runTest {
        val h = Harness(this)
        // The 1.0 rewind committed, then the submit was refused with what reads like 0.23's busy code.
        h.transport.submitError = RewoundThenFailed(RpcException(4009, "session busy"))

        h.editAndSend()
        advanceUntilIdle()

        assertEquals(
            listOf("Couldn’t send the edited message: session busy. The later turns are gone; the text is in the composer"),
            h.toasts,
        )
        assertEquals(listOf("u1", "a2"), h.ids)
        assertEquals(listOf(live), h.reloads)
        assertNull("there is no row left to edit", h.s.pendingEdit)
    }

    @Test
    fun aCutThatStoodWhileTheChatWentOfflineKeepsItOffline() = runTest {
        val h = Harness(this)
        h.transport.submitError = RewoundThenFailed(GatewayClosedException())

        h.editAndSend()
        h.state.value = h.s.copy(chat = h.s.chat.copy(status = AgentStatus.Offline))
        advanceUntilIdle()

        assertEquals(AgentStatus.Offline, h.s.chat.status)
        assertEquals(listOf("u1", "a2"), h.ids)
    }
}
