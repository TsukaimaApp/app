package app.tsukaima.data.gateway

import app.tsukaima.data.api.HermesJson
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What [GatewaySession.create] and [GatewaySession.slash] send today, which a fix that keeps a create's
 * `request_id` across a retry (sor:F6) or gives typed `/compress` the compress deadline (mc:typed-compress-timeout)
 * must keep:
 *
 * - `session.create` carries `source` and, only when given, `cwd`, `model` and `provider` (plus `profile` off the
 *   default profile).
 * - On Hermes 1.0's gateway wire the create reaching the socket carries the policy label `gui` as `source` and a
 *   `request_id`, and keeps the caller's `cwd`, `model`, `provider` and `profile`.
 * - A slash command that is not `/compress` runs under [GatewaySession.SLASH_TIMEOUT_MS], on either wire, and so does
 *   its `command.dispatch` fallback.
 *
 * Deliberately not pinned: the value of the create's `request_id` and whether the old wire gets an idempotency key.
 */
class GatewaySessionCreateBaselineTest {

    /** One request as the transport (or the socket, for [WireTransport]) got it: [timeoutMs] null = the default deadline. */
    private data class Call(val method: String, val params: JsonObject, val timeoutMs: Long?)

    /** The old wire: records each call; [answer] gives the result (or throws) per method. */
    private class FakeTransport(private val answer: (String) -> JsonObject = { EMPTY }) : RpcTransport {
        val calls = mutableListOf<Call>()

        override suspend fun request(method: String, params: JsonObject): JsonObject {
            calls += Call(method, params, null)
            return answer(method)
        }

        override suspend fun requestSlow(method: String, params: JsonObject, timeoutMs: Long): JsonObject {
            calls += Call(method, params, timeoutMs)
            return answer(method)
        }

        override fun respond(id: String, result: JsonObject): Boolean = true
        override fun respondError(id: String, code: Int, message: String): Boolean = true
    }

    /**
     * Hermes 1.0's gateway wire as [GatewayClient] drives it: every call goes through [CanonicalWire.request] with the
     * client's deadline, and [sent] records what reached the socket (`runtime.describe` included).
     */
    private class WireTransport(private val answer: (String) -> JsonObject) : RpcTransport {
        val wire = CanonicalWire("0.18.0").also { it.onReady(obj("""{"session_authority":{}}""")) }
        val sent = mutableListOf<Call>()
        private val send: RawSend = { method, params, timeoutMs ->
            sent += Call(method, params, timeoutMs)
            answer(method)
        }

        override suspend fun request(method: String, params: JsonObject): JsonObject = wire.request(method, params, DEFAULT_MS, send)

        override suspend fun requestSlow(method: String, params: JsonObject, timeoutMs: Long): JsonObject =
            wire.request(method, params, timeoutMs, send)

        override fun respond(id: String, result: JsonObject): Boolean = true
        override fun respondError(id: String, code: Int, message: String): Boolean = true
        override val stopKeepsQueue: Boolean get() = wire.active

        fun single(method: String): Call = sent.single { it.method == method }
    }

    private fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.content

    // ---- session.create on the old wire ----

    @Test
    fun createSendsTheSourceCwdModelAndProviderItWasGiven() = runBlocking {
        val t = FakeTransport { CREATED }
        val created = GatewaySession(t).create(cwd = "/home/x", model = "deepseek-v4", provider = "melious")
        val call = t.calls.single()
        assertEquals("session.create", call.method)
        assertEquals("tsukaima", call.params.str("source"))
        assertEquals("/home/x", call.params.str("cwd"))
        assertEquals("deepseek-v4", call.params.str("model"))
        assertEquals("melious", call.params.str("provider"))
        assertFalse(call.params.containsKey("profile"))
        assertEquals("s1", created.sessionId)
        assertEquals("st1", created.storedSessionId)
    }

    @Test
    fun createLeavesOutWhatItWasNotGivenAndNamesANonDefaultProfile() = runBlocking {
        val t = FakeTransport { CREATED }
        GatewaySession(t) { "research" }.create(cwd = null, model = null, source = "voice")
        val params = t.calls.single().params
        assertEquals("voice", params.str("source"))
        assertEquals("research", params.str("profile"))
        assertFalse(params.containsKey("cwd"))
        assertFalse(params.containsKey("model"))
        assertFalse(params.containsKey("provider"))
    }

    // ---- session.create on Hermes 1.0's gateway wire ----

    @Test
    fun onHermesOneZeroTheCreateCarriesTheGuiLabelARequestIdAndTheCallersParams() = runBlocking {
        val t = WireTransport { method -> if (method == "session.create") CREATED else EMPTY }
        val created = GatewaySession(t) { "work" }.create(cwd = "/w", model = "m", provider = "p")
        val params = t.single("session.create").params
        assertEquals(CanonicalWire.SURFACE, params.str("source"))
        assertEquals("gui", params.str("source"))
        assertTrue("a request_id the gateway can recognise a retry by", !params.str("request_id").isNullOrBlank())
        assertEquals("/w", params.str("cwd"))
        assertEquals("m", params.str("model"))
        assertEquals("p", params.str("provider"))
        assertEquals("work", params.str("profile"))
        assertEquals("s1", created.sessionId)
    }

    @Test
    fun onHermesOneZeroAnyCallerSourceBecomesTheGuiLabel() = runBlocking {
        val t = WireTransport { method -> if (method == "session.create") CREATED else EMPTY }
        GatewaySession(t).create(cwd = null, model = null, source = "voice")
        val params = t.single("session.create").params
        assertEquals("gui", params.str("source"))
        assertFalse(params.containsKey("cwd"))
        assertFalse(params.containsKey("model"))
        assertFalse(params.containsKey("provider"))
        assertFalse(params.containsKey("profile"))
    }

    // ---- slash commands other than /compress keep the slash deadline ----

    @Test
    fun aSlashCommandRunsUnderTheSlashDeadline() = runBlocking {
        val t = FakeTransport { obj("""{"output":"goal: none"}""") }
        GatewaySession(t).slash("s1", "/goal status", "/goal", "status")
        val call = t.calls.single()
        assertEquals("slash.exec", call.method)
        assertEquals("/goal status", call.params.str("command"))
        assertEquals(GatewaySession.SLASH_TIMEOUT_MS, call.timeoutMs)
    }

    @Test
    fun theCommandDispatchFallbackAlsoRunsUnderTheSlashDeadline() = runBlocking {
        val t = FakeTransport { method -> if (method == "slash.exec") throw RpcException(4018, "use command.dispatch") else EMPTY }
        GatewaySession(t).slash("s1", "/review now", "/review", "now")
        assertEquals(listOf("slash.exec", "command.dispatch"), t.calls.map { it.method })
        val dispatch = t.calls[1]
        assertEquals("review", dispatch.params.str("name"))
        assertEquals("now", dispatch.params.str("arg"))
        assertEquals(GatewaySession.SLASH_TIMEOUT_MS, dispatch.timeoutMs)
    }

    @Test
    fun onHermesOneZeroASlashCommandTheGatewayRunsReachesTheSocketUnderTheSlashDeadline() = runBlocking {
        val t = WireTransport { method -> if (method == "slash.exec") obj("""{"output":"goal: none"}""") else EMPTY }
        val result = GatewaySession(t).slash("s1", "/goal status", "/goal", "status")
        val call = t.single("slash.exec")
        assertEquals("/goal status", call.params.str("command"))
        assertEquals(GatewaySession.SLASH_TIMEOUT_MS, call.timeoutMs)
        assertEquals("goal: none", result.str("output"))
        assertTrue(t.sent.none { it.method == "session.mutate" })
    }

    private companion object {
        const val DEFAULT_MS = 60_000L
        val EMPTY = JsonObject(emptyMap())
        val CREATED = obj("""{"session_id":"s1","stored_session_id":"st1","info":{},"messages":[]}""")

        fun obj(s: String): JsonObject = HermesJson.parseToJsonElement(s).jsonObject
    }
}
