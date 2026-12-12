package app.tsukaima.ui.chat

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import app.tsukaima.data.RecentIds
import app.tsukaima.data.gateway.ConnectionState
import app.tsukaima.data.gateway.Frame
import app.tsukaima.data.gateway.GatewaySession
import app.tsukaima.data.gateway.RpcTransport
import app.tsukaima.data.prefs.Settings
import app.tsukaima.domain.chat.AgentStatus
import app.tsukaima.domain.chat.ChatState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * How [ChatReconnector] settles a model pick Hermes 1.0 deferred mid-turn (mc:deferred-pick-outcome-ignored). The
 * pick was shown and saved as the default for new chats when it was deferred; at the next turn boundary the server
 * answers with a `session.updated {operation: model}` for the live session:
 *
 * - `refused`: the committed model and provider are painted back, the reason is toasted, and the saved default goes
 *   back to the committed model while it still names the refused pick (a model saved since stays);
 * - `confirmation_required`: the committed model is painted back the same way and [ChatDialog.ModelConfirm] opens on
 *   the pick as sent (model, provider) with the server's message; without a provider to resend it with, the message
 *   is toasted instead;
 * - a replayed one (at or below the watermark), another operation or another status changes nothing.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatReconnectorModelPickTest {
    /** Every call answers `{}`: nothing here should call the server. */
    private class Transport : RpcTransport {
        val calls = mutableListOf<String>()

        override suspend fun request(method: String, params: JsonObject): JsonObject {
            calls += method
            return JsonObject(emptyMap())
        }

        override fun respond(id: String, result: JsonObject) = true
        override fun respondError(id: String, code: Int, message: String) = true
    }

    /** Everything but the connection, toasts, settings and the request-id sets is unexpected. */
    private class Backend(override val transport: RpcTransport, saved: Settings) : ChatBackend by unexpected() {
        override val connection = MutableStateFlow(ConnectionState.Connected)
        override val answeredRequestIds = mutableSetOf<String>()
        override val closedRequestIds = RecentIds()
        override val settings = MutableStateFlow<Settings?>(saved)
        val toasts = mutableListOf<String>()
        override fun toast(text: String) {
            toasts += text
        }

        override suspend fun updateSettings(block: (Settings) -> Settings) {
            settings.update { it?.let(block) }
        }
    }

    private class Harness(val scope: TestScope, saved: Settings = Settings(model = NEW_MODEL, modelProvider = NEW_PROVIDER)) {
        val transport = Transport()
        val backend = Backend(transport, saved)
        val state = MutableStateFlow(picked())
        val sync = ChatReconnector(GatewaySession(transport), backend, scope.backgroundScope, STORED, { FLAIR }, state)
        val ui get() = state.value
        val saved get() = backend.settings.value

        fun send(seq: Long?, json: String) {
            sync.onEvent(Frame.Event("session.updated", LIVE, seq, obj(json)))
            scope.runCurrent()
        }
    }

    @Test
    fun aRefusedPickPaintsTheCommittedModelBackToastsWhyAndRevertsTheSavedDefault() = runTest {
        val h = Harness(this)
        h.send(6, REFUSED)

        assertEquals(OLD_MODEL, h.ui.model)
        assertEquals(OLD_PROVIDER, h.ui.provider)
        assertEquals(OLD_MODEL, h.ui.chat.model)
        assertEquals(listOf("Couldn’t switch to $NEW_MODEL: model resolution failed"), h.backend.toasts)
        assertEquals(OLD_MODEL, h.saved?.model)
        assertEquals(OLD_PROVIDER, h.saved?.modelProvider)
        assertNull("no dialog for a refusal", h.ui.dialog)
        assertEquals(6L, h.ui.chat.lastSeq)
        assertTrue(h.transport.calls.isEmpty())
    }

    @Test
    fun aRefusedPickKeepsADefaultSavedSince() = runTest {
        val h = Harness(this, Settings(model = "later-model", modelProvider = "later-provider"))
        h.send(6, REFUSED)

        assertEquals("later-model", h.saved?.model)
        assertEquals("later-provider", h.saved?.modelProvider)
        assertEquals(OLD_MODEL, h.ui.model)
    }

    @Test
    fun aRefusalWithoutACommittedModelKeepsTheScreensModelAndClearsTheSavedPick() = runTest {
        val h = Harness(this)
        h.send(6, """{"operation":"model","status":"refused","reason":"model_resolution_failed","target_model":"$NEW_MODEL","model":null}""")

        assertEquals(NEW_MODEL, h.ui.model)
        assertNull("new chats fall back to the server's default", h.saved?.model)
        assertNull(h.saved?.modelProvider)
        assertEquals(1, h.backend.toasts.size)
    }

    @Test
    fun aPickHeldForConfirmationOpensTheConfirmDialogAndPaintsTheCommittedModelBack() = runTest {
        val h = Harness(this)
        h.send(6, CONFIRM)

        assertEquals(ChatDialog.ModelConfirm, h.ui.dialog)
        assertEquals(PendingModel(NEW_PROVIDER, NEW_MODEL, "This model costs more"), h.ui.pendingModel)
        assertEquals("until confirmed the session stays on its model", OLD_MODEL, h.ui.model)
        assertEquals(OLD_PROVIDER, h.ui.provider)
        assertEquals(OLD_MODEL, h.ui.chat.model)
        assertEquals(OLD_MODEL, h.saved?.model)
        assertEquals(OLD_PROVIDER, h.saved?.modelProvider)
        assertTrue("the dialog says it", h.backend.toasts.isEmpty())
        assertTrue(h.transport.calls.isEmpty())
    }

    @Test
    fun aPickHeldForConfirmationWithoutAProviderToastsTheMessageInstead() = runTest {
        val h = Harness(this)
        h.send(6, """{"operation":"model","status":"confirmation_required","confirm":"tok","confirm_message":"This model costs more","committed_model":"$OLD_MODEL","payload":{"model":"$NEW_MODEL"}}""")

        assertNull(h.ui.dialog)
        assertNull(h.ui.pendingModel)
        assertEquals(listOf("This model costs more"), h.backend.toasts)
        assertEquals(OLD_MODEL, h.ui.model)
    }

    @Test
    fun aReplayedOutcomeAtOrBelowTheWatermarkChangesNothing() = runTest {
        val h = Harness(this)
        val before = h.ui
        h.send(5, REFUSED)
        h.send(4, CONFIRM)

        assertEquals(before, h.ui)
        assertEquals(NEW_MODEL, h.saved?.model)
        assertTrue(h.backend.toasts.isEmpty())
    }

    @Test
    fun otherOperationsAndStatusesLeaveTheModelAlone() = runTest {
        val h = Harness(this)
        h.send(6, """{"operation":"model","status":"applied","model":"$NEW_MODEL"}""")
        h.send(7, """{"operation":"reasoning","status":"refused","reason":"bad_level"}""")

        assertEquals(NEW_MODEL, h.ui.model)
        assertEquals(NEW_PROVIDER, h.ui.provider)
        assertNull(h.ui.dialog)
        assertEquals(NEW_MODEL, h.saved?.model)
        assertTrue(h.backend.toasts.isEmpty())
    }

    private companion object {
        const val STORED = "s-1"
        const val LIVE = "live-1"
        const val FLAIR = "flair"
        const val OLD_MODEL = "old-model"
        const val OLD_PROVIDER = "old-provider"
        const val NEW_MODEL = "new-model"
        const val NEW_PROVIDER = "new-provider"

        const val REFUSED =
            """{"operation":"model","status":"refused","reason":"model_resolution_failed","target_model":"$NEW_MODEL","model":"$OLD_MODEL","provider":"$OLD_PROVIDER"}"""
        const val CONFIRM =
            """{"operation":"model","status":"confirmation_required","confirm_required":true,"confirm":"tok","confirm_message":"This model costs more","target_model":"$NEW_MODEL-resolved","target_provider":"$NEW_PROVIDER","committed_model":"$OLD_MODEL","committed_provider":"$OLD_PROVIDER","payload":{"model":"$NEW_MODEL","provider":"$NEW_PROVIDER"}}"""

        /** An idle chat bound to [LIVE] whose model pick [NEW_MODEL] was deferred mid-turn: shown, not yet applied. */
        fun picked() = ChatUiState(
            chat = ChatState(liveSessionId = LIVE, storedSessionId = STORED, lastSeq = 5, status = AgentStatus.Idle, model = NEW_MODEL),
            model = NEW_MODEL,
            provider = NEW_PROVIDER,
        )

        fun obj(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject

        fun unexpected(): ChatBackend =
            Proxy.newProxyInstance(ChatBackend::class.java.classLoader, arrayOf(ChatBackend::class.java)) { _, m, _ ->
                error("unexpected ChatBackend.${m.name}")
            } as ChatBackend
    }
}
