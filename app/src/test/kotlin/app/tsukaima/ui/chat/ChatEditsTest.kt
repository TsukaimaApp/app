package app.tsukaima.ui.chat

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import app.tsukaima.data.gateway.GatewayClosedException
import app.tsukaima.data.gateway.GatewaySession
import app.tsukaima.data.gateway.RewoundThenFailed
import app.tsukaima.data.gateway.RpcException
import app.tsukaima.data.gateway.RpcTransport
import app.tsukaima.domain.chat.ChatItem
import app.tsukaima.domain.chat.ChatState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.lang.reflect.Proxy

/** Edit never costs the user the draft typed before it: it is kept aside and comes back on cancel and after the send. */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatEditsTest {
    private val live = "d4fb0dea"
    private val draft = "half a message about the logs"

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
                        ChatItem.UserMessage("u3", "and the distro?", rowId = 3),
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
        private var ids = 0
        val edits = ChatEdits(
            session, backend, scope, state, attachments, flair = { "flair" }, forgetFailed = {}, reload = { reloads += it },
            nextLocalId = { "u-l${++ids}" },
        )
        val s get() = state.value
    }

    @Test
    fun anEditKeepsTheTypedDraftAsideAndCancelPutsItBack() = runTest {
        val h = Harness(this)

        h.edits.edit("u3")
        assertEquals("and the distro?", h.s.input)
        assertEquals(3L, h.s.pendingEdit)
        assertEquals(draft, h.s.draftBeforeEdit)

        // A second Edit while editing keeps the draft from before the first.
        h.edits.edit("u1")
        assertEquals("what kernel?", h.s.input)
        assertEquals(draft, h.s.draftBeforeEdit)

        h.edits.cancel()
        assertEquals(draft, h.s.input)
        assertNull(h.s.pendingEdit)
        assertNull(h.s.draftBeforeEdit)
    }

    @Test
    fun sendingAnEditPutsTheDraftBack() = runTest {
        val h = Harness(this)
        h.edits.edit("u3")

        h.edits.send(live, "and the init system?", 3)
        assertEquals(draft, h.s.input)
        advanceUntilIdle()

        val params = h.transport.calls.last { it.first == "prompt.submit" }.second
        assertEquals("and the init system?", params["text"]!!.jsonPrimitive.content)
        assertEquals(3L, params["truncate_before_row_id"]!!.jsonPrimitive.long)
        assertEquals(draft, h.s.input)
        assertNull(h.s.pendingEdit)
        assertNull(h.s.draftBeforeEdit)
    }

    @Test
    fun aRefusedEditTakesItsTextBackAndKeepsTheDraftAside() = runTest {
        val h = Harness(this)
        h.transport.submitError = RpcException(4029, "truncation parameters require confirm_truncate=true")
        h.edits.edit("u3")

        h.edits.send(live, "and the init system?", 3)
        advanceUntilIdle()

        assertEquals("and the init system?", h.s.input)
        assertEquals(3L, h.s.pendingEdit)
        assertEquals(draft, h.s.draftBeforeEdit)
        h.edits.cancel()
        assertEquals(draft, h.s.input)
    }

    @Test
    fun aRefusedEditKeepsWhatWasTypedDuringTheRequestAndDoesNotReArmEditingOverIt() = runTest {
        val h = Harness(this)
        h.transport.submitError = RpcException(4029, "truncation parameters require confirm_truncate=true")
        h.edits.edit("u3")

        h.edits.send(live, "and the init system?", 3)
        h.state.value = h.s.copy(input = "$draft, and the uptime") // typed while the rewind is in flight
        advanceUntilIdle()

        assertEquals("$draft, and the uptime\n\nand the init system?", h.s.input)
        assertNull(h.s.pendingEdit)
        assertNull(h.s.draftBeforeEdit)
    }

    @Test
    fun anEditWhoseRowIsGoneStaysUnderTheDraft() = runTest {
        val h = Harness(this)
        h.transport.submitError = RpcException(4018, "target user message is no longer in session history")
        h.edits.edit("u3")

        h.edits.send(live, "and the init system?", 3)
        advanceUntilIdle()

        assertEquals("$draft\n\nand the init system?", h.s.input)
        assertNull(h.s.pendingEdit)
        assertNull(h.s.draftBeforeEdit)
    }

    /** Hermes 1.0's refusal of the `rewind` mutation: code 4001, the reason as the message, the check in `data`. */
    private fun refusal(reason: String, field: String? = null, detail: String? = null) = RpcException(
        4001, reason,
        buildJsonObject {
            put("reason", reason)
            field?.let { put("field", it) }
            detail?.let { put("detail", it) }
        },
    )

    @Test
    fun anEditRefusedAsSessionBusyOnHermes10ShowsTheWaitToastAndStaysArmed() = runTest {
        val h = Harness(this)
        h.transport.submitError = refusal("session_busy")
        h.edits.edit("u3")

        h.edits.send(live, "and the init system?", 3)
        advanceUntilIdle()

        assertEquals(listOf("Wait for the reply to finish"), h.toasts)
        assertEquals("and the init system?", h.s.input)
        assertEquals(3L, h.s.pendingEdit)
        assertEquals(draft, h.s.draftBeforeEdit)
    }

    @Test
    fun anEditRefusedWhileACompactionHoldsTheSessionSaysToWaitForTheCompaction() = runTest {
        val h = Harness(this)
        h.transport.submitError = refusal("session_busy", field = "compression")
        h.edits.edit("u3")

        h.edits.send(live, "and the init system?", 3)
        advanceUntilIdle()

        assertEquals(listOf("Wait for the compaction to finish"), h.toasts)
        assertEquals(3L, h.s.pendingEdit)
    }

    @Test
    fun anEditWhoseRowIsGoneOnHermes10LeavesEditModeAndStaysUnderTheDraft() = runTest {
        val h = Harness(this)
        h.transport.submitError = refusal("invalid_params", "target_message_id", "target user message is no longer in session history")
        h.edits.edit("u3")

        h.edits.send(live, "and the init system?", 3)
        advanceUntilIdle()

        assertEquals("$draft\n\nand the init system?", h.s.input)
        assertNull(h.s.pendingEdit)
        assertNull(h.s.draftBeforeEdit)
        assertEquals(listOf("That message is gone — send it as a new message or cancel"), h.toasts)
    }

    @Test
    fun anEditOfAMessageACompactionSummarizedSaysSo() = runTest {
        val h = Harness(this)
        h.transport.submitError = refusal(
            "invalid_params", "target_message_id", "compacted: target user message was summarized when the session was compressed",
        )
        h.edits.edit("u3")

        h.edits.send(live, "and the init system?", 3)
        advanceUntilIdle()

        assertNull(h.s.pendingEdit)
        assertEquals("$draft\n\nand the init system?", h.s.input)
        assertEquals(listOf("That message was summarized when the chat was compacted — send it as a new message or cancel"), h.toasts)
    }

    @Test
    fun aRegenerateRefusedOnHermes10ToastsTheRefusalDetailNotTheBareReason() = runTest {
        val h = Harness(this)
        h.state.value = h.s.copy(chat = h.s.chat.copy(items = h.s.chat.items + ChatItem.AssistantMessage("a4", "Debian", streaming = false, reasoning = null, rowId = 4)))
        h.transport.submitError = refusal("invalid_params", "target_message_id", "target user message is no longer in session history")

        h.edits.regenerate("a4")
        advanceUntilIdle()

        assertEquals(listOf("Couldn’t regenerate the reply: target user message is no longer in session history"), h.toasts)
        assertEquals(draft, h.s.input)
        assertEquals(listOf("u1", "u3", "a4"), h.s.chat.items.map { it.id })
    }

    @Test
    fun anInvalidParamsRefusalOfAnotherFieldKeepsTheEditArmed() = runTest {
        val h = Harness(this)
        h.transport.submitError = refusal("invalid_params", field = "payload")
        h.edits.edit("u3")

        h.edits.send(live, "and the init system?", 3)
        advanceUntilIdle()

        assertEquals(3L, h.s.pendingEdit)
        assertEquals(listOf("Couldn’t edit the message: invalid_params"), h.toasts)
    }

    @Test
    fun anEditWhoseCutStoodButWhoseSendFailedKeepsTheCutAndTheText() = runTest {
        val h = Harness(this)
        // Hermes 1.0: the rewind committed, then the socket dropped before the submit was answered.
        h.transport.submitError = RewoundThenFailed(GatewayClosedException())
        h.edits.edit("u3")

        h.edits.send(live, "and the init system?", 3)
        advanceUntilIdle()

        // The server dropped row 3 and everything after it: it does not come back, and no unsent bubble stays.
        assertEquals(listOf("u1"), h.s.chat.items.map { it.id })
        assertEquals(listOf(live), h.reloads)
        // The text is a plain new message now: there is no row left to edit.
        assertEquals("$draft\n\nand the init system?", h.s.input)
        assertNull(h.s.pendingEdit)
        assertNull(h.s.draftBeforeEdit)
        assertTrue(h.toasts.single().contains("gone"))
    }

    @Test
    fun aRegenerateWhoseCutStoodButWhoseSendFailedPutsTheMessageInTheComposer() = runTest {
        val h = Harness(this)
        h.state.value = h.s.copy(chat = h.s.chat.copy(items = h.s.chat.items + ChatItem.AssistantMessage("a4", "Debian", streaming = false, reasoning = null, rowId = 4)))
        h.transport.submitError = RewoundThenFailed(GatewayClosedException())

        h.edits.regenerate("a4")
        advanceUntilIdle()

        assertEquals(listOf("u1"), h.s.chat.items.map { it.id })
        assertEquals(listOf(live), h.reloads)
        assertEquals("$draft\n\nand the distro?", h.s.input)
    }

    @Test
    fun aNewLiveSessionKeepsBothTheDraftAndTheEditText() = runTest {
        val h = Harness(this)
        h.edits.edit("u3")

        h.edits.onLiveChanged()
        assertEquals("$draft\n\nand the distro?", h.s.input)
        assertNull(h.s.pendingEdit)
        assertNull(h.s.draftBeforeEdit)
    }

    @Test
    fun withDraftJoinsOnlyWhatIsThere() {
        assertEquals("edit", ChatEdits.withDraft(null, "edit"))
        assertEquals("edit", ChatEdits.withDraft(" ", "edit"))
        assertEquals("draft", ChatEdits.withDraft("draft", ""))
        assertEquals("draft\n\nedit", ChatEdits.withDraft("draft", "edit"))
    }
}
