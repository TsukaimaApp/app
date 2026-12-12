package app.tsukaima.ui.chat

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import app.tsukaima.data.RecentIds
import app.tsukaima.data.gateway.ConnectionState
import app.tsukaima.data.gateway.Frame
import app.tsukaima.data.gateway.GatewaySession
import app.tsukaima.data.gateway.RpcTransport
import app.tsukaima.domain.chat.AgentStatus
import app.tsukaima.domain.chat.ChatItem
import app.tsukaima.domain.chat.ChatState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * Baseline for how [ChatReconnector] passes live events about the session's model and identity on, pinned before the
 * deferred model pick work (mc:deferred-pick-outcome-ignored) and the subagent roster work (sw:2) touch the live path:
 *
 * - a `session.info` for the bound live id sets the screen's model and provider (and the chat's own model), unless a
 *   fallback serves the session: then the snapshot names the fallback model, and both stay the session's own;
 * - an empty model or provider in it keeps what is known;
 * - events of another live session (a foreign `session_id`) change nothing, and nothing applies before a live id is
 *   bound;
 * - a `session.updated` for the live id reaches the reducer (a rename sets the title).
 *
 * No socket loss here: with no run in flight [ChatReconnector.onEvent] applies each event at once.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatReconnectorModelBaselineTest {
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

    /** Everything but the connection, toasts and the request-id sets is unexpected. */
    private class Backend(override val transport: RpcTransport) : ChatBackend by unexpected() {
        override val connection = MutableStateFlow(ConnectionState.Connected)
        override val answeredRequestIds = mutableSetOf<String>()
        override val closedRequestIds = RecentIds()
        val toasts = mutableListOf<String>()
        override fun toast(text: String) {
            toasts += text
        }
    }

    private class Harness(scope: TestScope, initial: ChatUiState) {
        val transport = Transport()
        val backend = Backend(transport)
        val state = MutableStateFlow(initial)
        val sync = ChatReconnector(GatewaySession(transport), backend, scope.backgroundScope, STORED, { FLAIR }, state)
        val ui get() = state.value
        val chat get() = state.value.chat
    }

    /** An idle chat bound to [LIVE], on the session's own model [OLD_MODEL] from [OLD_PROVIDER]. */
    private fun bound(fallback: Boolean = false) = ChatUiState(
        chat = ChatState(
            liveSessionId = LIVE,
            storedSessionId = STORED,
            lastSeq = 5,
            status = AgentStatus.Idle,
            model = OLD_MODEL,
            fallback = fallback,
            title = "Old title",
            items = listOf(ChatItem.UserMessage("u-1", "hi"), ChatItem.AssistantMessage("a-2", "hello", streaming = false, reasoning = null)),
        ),
        model = OLD_MODEL,
        provider = OLD_PROVIDER,
    )

    @Test
    fun aSessionInfoForTheLiveSessionSetsTheModelAndTheProvider() = runTest {
        val h = Harness(this, bound())
        h.sync.onEvent(Frame.Event("session.info", LIVE, 6, obj("""{"model":"$NEW_MODEL","provider":"$NEW_PROVIDER"}""")))

        assertEquals(NEW_MODEL, h.ui.model)
        assertEquals(NEW_PROVIDER, h.ui.provider)
        assertEquals("the chat's own model follows", NEW_MODEL, h.chat.model)
        assertEquals(6L, h.chat.lastSeq)
        assertTrue(h.transport.calls.isEmpty())
        assertTrue(h.backend.toasts.isEmpty())
    }

    @Test
    fun aSessionInfoWhileAFallbackServesTheSessionKeepsTheSessionsOwnModelAndProvider() = runTest {
        val h = Harness(this, bound(fallback = true))
        h.sync.onEvent(Frame.Event("session.info", LIVE, 6, obj("""{"model":"fallback-model","provider":"fallback-provider"}""")))

        assertEquals(OLD_MODEL, h.ui.model)
        assertEquals(OLD_PROVIDER, h.ui.provider)
        assertEquals(OLD_MODEL, h.chat.model)
        assertTrue("the fallback mark stays until the primary is restored", h.chat.fallback)
    }

    @Test
    fun aSessionInfoWithAnEmptyModelKeepsTheKnownModelAndTakesTheProvider() = runTest {
        val h = Harness(this, bound())
        h.sync.onEvent(Frame.Event("session.info", LIVE, 6, obj("""{"model":"","provider":"$NEW_PROVIDER"}""")))

        assertEquals(OLD_MODEL, h.ui.model)
        assertEquals(NEW_PROVIDER, h.ui.provider)
        assertEquals(OLD_MODEL, h.chat.model)
    }

    @Test
    fun aSessionInfoWithoutAModelOrProviderKeepsBoth() = runTest {
        val h = Harness(this, bound())
        h.sync.onEvent(Frame.Event("session.info", LIVE, 6, obj("""{"reasoning_effort":"high"}""")))

        assertEquals(OLD_MODEL, h.ui.model)
        assertEquals(OLD_PROVIDER, h.ui.provider)
        assertEquals(OLD_MODEL, h.chat.model)
        assertEquals("the rest of the snapshot still applies", "high", h.chat.reasoningEffort)
    }

    @Test
    fun aSessionInfoWithNoSessionIdAppliesToTheBoundChat() = runTest {
        val h = Harness(this, bound())
        h.sync.onEvent(Frame.Event("session.info", "", null, obj("""{"model":"$NEW_MODEL","provider":"$NEW_PROVIDER"}""")))

        assertEquals(NEW_MODEL, h.ui.model)
        assertEquals(NEW_PROVIDER, h.ui.provider)
        assertEquals("an event without a session id never moves the watermark", 5L, h.chat.lastSeq)
    }

    @Test
    fun aSessionInfoOfAnotherLiveSessionChangesNothing() = runTest {
        val before = bound()
        val h = Harness(this, before)
        h.sync.onEvent(Frame.Event("session.info", OTHER, 6, obj("""{"model":"$NEW_MODEL","provider":"$NEW_PROVIDER","title":"Theirs"}""")))

        assertEquals(before, h.ui)
    }

    @Test
    fun aReplyStreamedByAnotherLiveSessionChangesNothing() = runTest {
        val before = bound()
        val h = Harness(this, before)
        h.sync.onEvent(Frame.Event("message.start", OTHER, 6, obj("{}")))
        h.sync.onEvent(Frame.Event("message.delta", OTHER, 7, obj("""{"text":"not yours"}""")))
        h.sync.onEvent(Frame.Event("message.complete", OTHER, 8, obj("""{"text":"not yours","status":"complete"}""")))

        assertEquals(before, h.ui)
    }

    @Test
    fun aModelUpdateOfAnotherLiveSessionChangesNothing() = runTest {
        val before = bound()
        val h = Harness(this, before)
        h.sync.onEvent(
            Frame.Event(
                "session.updated", OTHER, 6,
                obj("""{"operation":"model","status":"refused","reason":"no credentials","model":"$NEW_MODEL","target_model":"$NEW_MODEL"}"""),
            ),
        )
        h.sync.onEvent(
            Frame.Event(
                "session.updated", OTHER, 7,
                obj("""{"operation":"model","status":"confirmation_required","confirm":"tok","confirm_message":"Expensive","committed_model":"$NEW_MODEL","payload":{"model":"$NEW_MODEL","provider":"$NEW_PROVIDER"}}"""),
            ),
        )

        assertEquals(before, h.ui)
        assertTrue(h.transport.calls.isEmpty())
        assertTrue(h.backend.toasts.isEmpty())
    }

    @Test
    fun nothingAppliesBeforeALiveSessionIsBound() = runTest {
        val before = bound().let { it.copy(chat = it.chat.copy(liveSessionId = null)) }
        val h = Harness(this, before)
        h.sync.onEvent(Frame.Event("session.info", LIVE, 6, obj("""{"model":"$NEW_MODEL","provider":"$NEW_PROVIDER"}""")))
        h.sync.onEvent(Frame.Event("session.updated", LIVE, 7, obj("""{"operation":"rename","title":"New title"}""")))

        assertEquals(before, h.ui)
    }

    @Test
    fun aRenameUpdateForTheLiveSessionReachesTheReducer() = runTest {
        val h = Harness(this, bound())
        h.sync.onEvent(Frame.Event("session.updated", LIVE, 6, obj("""{"operation":"rename","session_id":"$LIVE","title":"New title"}""")))

        assertEquals("New title", h.chat.title)
        assertEquals(6L, h.chat.lastSeq)
        assertEquals("a rename leaves the model alone", OLD_MODEL, h.ui.model)
    }

    @Test
    fun aRenameUpdateWithoutASessionIdInItsPayloadNamesTheEventsSession() = runTest {
        val h = Harness(this, bound())
        h.sync.onEvent(Frame.Event("session.updated", LIVE, 6, obj("""{"operation":"rename","title":"New title"}""")))

        assertEquals("New title", h.chat.title)
    }

    @Test
    fun aRenameUpdateOfAnotherLiveSessionKeepsTheTitle() = runTest {
        val h = Harness(this, bound())
        h.sync.onEvent(Frame.Event("session.updated", OTHER, 6, obj("""{"operation":"rename","session_id":"$OTHER","title":"Theirs"}""")))

        assertEquals("Old title", h.chat.title)
        assertEquals(5L, h.chat.lastSeq)
    }

    @Test
    fun aReplayedSessionUpdatedAtOrBelowTheWatermarkIsDropped() = runTest {
        val h = Harness(this, bound())
        h.sync.onEvent(Frame.Event("session.updated", LIVE, 5, obj("""{"operation":"rename","title":"Replayed"}""")))

        assertEquals("Old title", h.chat.title)
    }

    private companion object {
        const val STORED = "s-1"
        const val LIVE = "live-1"
        const val OTHER = "live-other"
        const val FLAIR = "flair"
        const val OLD_MODEL = "old-model"
        const val OLD_PROVIDER = "old-provider"
        const val NEW_MODEL = "new-model"
        const val NEW_PROVIDER = "new-provider"

        fun obj(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject

        fun unexpected(): ChatBackend =
            Proxy.newProxyInstance(ChatBackend::class.java.classLoader, arrayOf(ChatBackend::class.java)) { _, m, _ ->
                error("unexpected ChatBackend.${m.name}")
            } as ChatBackend
    }
}
