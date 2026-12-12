package app.tsukaima.data.gateway

import app.tsukaima.data.api.HermesJson
import app.tsukaima.domain.chat.ChatItem
import app.tsukaima.domain.chat.ChatReducer
import app.tsukaima.domain.chat.ChatState
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/**
 * [CanonicalWire] against frames and call results recorded on Hermes 1.0.0 (the dashboard relaying its chats to the
 * gateway, `dashboard.sessions: gateway`) on 2026-12-09. Fixtures: `src/test/resources/chat/recorded-gateway-v1-*`.
 */
class CanonicalWireTest {
    private fun resource(name: String) = checkNotNull(javaClass.getResource("/chat/$name")) { name }.readText()
    private fun obj(s: String) = HermesJson.parseToJsonElement(s).jsonObject

    private val recorded = obj(resource("recorded-gateway-v1-calls.json"))
    private val calls = recorded["calls"]!!.jsonArray.map { it.jsonObject }
    private val turn: List<Frame.Event> = JsonRpc.decodeFrames(resource("recorded-gateway-v1-turn.jsonl")).map { it as Frame.Event }
    private val sid = calls.first()["result"]!!.jsonObject["session_id"]!!.jsonPrimitive.content

    /** The recorded result of the first [method] call (with mutation [operation]). */
    private fun result(method: String, operation: String? = null): JsonObject =
        calls.first { it.str("method") == method && (operation == null || it["params"]!!.jsonObject.str("operation") == operation) }["result"]!!.jsonObject

    private fun JsonObject.str(key: String) = this[key]?.jsonPrimitive?.content

    /** Answers each call from [script] (by method, or method:operation), else `{}`; keeps what was sent. */
    private class Gateway(private val script: (String, JsonObject) -> JsonObject?) {
        val sent = mutableListOf<Pair<String, JsonObject>>()

        /** `runtime.describe` calls: asked before the first call of a connection, kept out of [sent]. */
        var describes = 0
        val send: RawSend = { method, params, _ ->
            if (method == "runtime.describe") describes++ else sent += method to params
            script(method, params) ?: JsonObject(emptyMap())
        }
        fun params(method: String) = sent.last { it.first == method }.second
        fun count(method: String) = sent.count { it.first == method }
    }

    private var ids = 0
    private fun wire(ready: String = """{"session_authority":true}""") =
        CanonicalWire("0.16.0") { "id-${++ids}" }.also { it.onReady(obj(ready)) }

    private fun event(type: String, payload: String, generation: Long? = null, session: String = sid) =
        Frame.Event(type, session, 1, obj(payload), generation)

    @Test
    fun anOlderHermesGetsEveryCallUnchanged() = runBlocking {
        val w = wire("""{"replay_epoch":"e","skin":{}}""")
        val g = Gateway { _, _ -> null }
        val create = obj("""{"source":"tsukaima","cwd":"/w"}""")
        w.request("session.create", create, 1000, g.send)
        w.request("session.branch", obj("""{"session_id":"s","count":2,"through_row_id":7}"""), 1000, g.send)
        assertFalse(w.active)
        assertEquals("session.create" to create, g.sent[0])
        assertEquals(obj("""{"session_id":"s","count":2}"""), g.sent[1].second) // the old wire refuses unknown keys
        val e = event("clarify.request", """{"prompt_id":"p"}""")
        assertEquals(listOf<Frame>(e), w.inbound(e))
        assertNull(w.answer("srq-1", obj("""{"choice":"once"}""")))
    }

    @Test
    fun createNamesTheGatewaysOwnSurfaceAndTheApp() = runBlocking {
        val w = wire()
        val g = Gateway { method, _ ->
            when (method) {
                "runtime.describe" -> obj("""{"capabilities":["session-client-v1","client-identity-v1"],"session_create":{"sources":["gui"],"parameters":["client","cwd","source","request_id"]}}""")
                "session.create" -> result("session.create")
                else -> null
            }
        }
        val created = w.request("session.create", obj("""{"source":"tsukaima","cwd":"/w"}"""), 1000, g.send)
        val sentCreate = g.params("session.create")
        assertEquals("gui", sentCreate.str("source"))
        assertEquals("/w", sentCreate.str("cwd"))
        assertEquals("id-1", sentCreate.str("request_id"))
        assertEquals(obj("""{"name":"tsukaima","version":"0.16.0","kind":"mobile"}"""), sentCreate["client"])
        assertEquals(sid, created.str("session_id"))
        // `runtime.describe` is asked once per connection.
        w.request("session.create", obj("""{"source":"tsukaima"}"""), 1000, g.send)
        assertEquals(1, g.describes)
    }

    @Test
    fun createSendsNoClientNameToAGatewayThatDoesNotListIt() = runBlocking {
        val w = wire()
        val g = Gateway { method, _ -> if (method == "runtime.describe") throw RpcException(-32601, "unknown method") else result("session.create") }
        w.request("session.create", obj("""{"source":"tsukaima"}"""), 1000, g.send)
        assertNull(g.params("session.create")["client"])
        assertEquals("gui", g.params("session.create").str("source"))
    }

    @Test
    fun aCreatesIdempotencyKeyIsItsRequestIdSoARetryNamesTheSameCreate() = runBlocking {
        val w = wire()
        val g = Gateway { method, _ -> if (method == "session.create") result("session.create") else null }
        repeat(2) { w.request("session.create", obj("""{"source":"tsukaima","idempotency_key":"k1"}"""), 1000, g.send) }
        val creates = g.sent.filter { it.first == "session.create" }.map { it.second }
        assertEquals(listOf("k1", "k1"), creates.map { it.str("request_id") })
        assertTrue("the old wire's key is not one of the gateway's", creates.none { it.containsKey("idempotency_key") })
        // Without one, each create is its own.
        w.request("session.create", obj("""{"source":"tsukaima"}"""), 1000, g.send)
        assertEquals("id-1", g.params("session.create").str("request_id"))
    }

    @Test
    fun resumeAsksForDisplayRowsAndReturnsThemAsMessages() = runBlocking {
        val w = wire()
        val g = Gateway { _, _ -> result("session.resume") }
        val resumed = w.request("session.resume", obj("""{"session_id":"$sid","source":"tsukaima","lazy":false,"defer_history":false,"profile":"work"}"""), 1000, g.send)
        assertEquals(obj("""{"session_id":"$sid","profile":"work","display_projection":true}"""), g.params("session.resume"))
        val decoded = HermesJson.decodeFromJsonElement(SessionResumed.serializer(), resumed)
        assertEquals(listOf("user" to "Reply with exactly: one", "assistant" to "one"), decoded.messages.map { it.role to it.text })
        assertEquals(405L, decoded.messages.first().rowId)
        assertNull(resumed["display_messages"])
    }

    @Test
    fun aQuietResumeOmitsTheMessagesAndTheChatsOwnResumeStaysAsItWas() = runBlocking {
        val w = wire()
        val g = Gateway { _, _ -> result("session.resume") }
        w.request("session.resume", obj("""{"session_id":"$sid","omit_messages":true,"profile":"work"}"""), 1000, g.send)
        assertEquals(obj("""{"session_id":"$sid","omit_messages":true,"profile":"work","display_projection":true}"""), g.params("session.resume"))
        w.request("session.resume", obj("""{"session_id":"$sid","source":"tsukaima","lazy":false,"defer_history":false,"profile":"work"}"""), 1000, g.send)
        // Byte for byte what the chat sent before the quiet resume existed: no `omit_messages`.
        assertEquals("""{"session_id":"$sid","profile":"work","display_projection":true}""", g.params("session.resume").toString())
    }

    @Test
    fun aPromptOpenAtResumeIsOfferedAgainAndAnsweredWithTheGatewaysCall() = runBlocking {
        val w = wire()
        val snapshot = recorded["snapshot_with_prompt"]!!.jsonObject
        val live = snapshot.str("session_id")!!
        val resumed = w.request("session.resume", obj("""{"session_id":"$live"}"""), 1000, Gateway { _, _ -> snapshot }.send)
        val open = resumed["open_requests"]!!.jsonArray.single().jsonObject
        assertEquals("prompt-d71bc25b7b", open.str("id"))
        assertEquals("clarify", open.str("method"))
        val question = open["params"]!!.jsonObject["questions"]!!.jsonArray.single().jsonObject
        assertEquals("d71bc25b7b", question.str("qid"))
        assertEquals("Tea or coffee?", question.str("question"))
        assertEquals(2, question["choices"]!!.jsonArray.size)

        val (method, params) = w.answer("prompt-d71bc25b7b", obj("""{"answers":{"d71bc25b7b":"tea"}}"""))!!
        assertEquals("clarify.respond", method)
        assertEquals(obj("""{"session_id":"$live","execution_generation":1,"prompt_id":"d71bc25b7b","answer":"tea"}"""), params)
    }

    @Test
    fun aPromptEventBecomesAServerRequestAndItsSettlementAWithdrawal() {
        val w = wire()
        val (request, settled) = recorded["prompt_events"]!!.jsonArray.map { JsonRpc.decodeFrames(it.toString()).single() as Frame.Event }
        val shown = w.inbound(request).single() as Frame.ServerRequest
        assertEquals("prompt-d71bc25b7b", shown.id)
        assertEquals("clarify", shown.method)
        assertEquals(request.sessionId, shown.params.str("session_id"))
        // Settled by someone else (another client, a timeout): the card is withdrawn.
        val cancel = w.inbound(settled).single() as Frame.Event
        assertEquals("request.cancel", cancel.type)
        assertEquals("prompt-d71bc25b7b", cancel.payload.str("id"))
        assertEquals("clarify", cancel.payload.str("method"))
    }

    @Test
    fun aPromptThisClientAnsweredIsNotWithdrawn() {
        val w = wire()
        val (request, settled) = recorded["prompt_events"]!!.jsonArray.map { JsonRpc.decodeFrames(it.toString()).single() as Frame.Event }
        w.inbound(request)
        // A skipped question is the empty answer.
        assertEquals("", w.answer("prompt-d71bc25b7b", JsonObject(emptyMap()))!!.second.str("answer"))
        assertEquals(emptyList<Frame>(), w.inbound(settled))
        // Answered and settled: a second answer sends nothing.
        assertEquals("", w.answer("prompt-d71bc25b7b", JsonObject(emptyMap()))!!.first)
        assertTrue(w.owns("prompt-x"))
        assertFalse(w.owns("srq-1"))
    }

    @Test
    fun aPromptOfAChatOnAnotherProfileIsAnsweredUnderThatProfile() = runBlocking {
        val w = wire()
        val snapshot = recorded["snapshot_with_prompt"]!!.jsonObject
        val live = snapshot.str("session_id")!!
        w.request("session.resume", obj("""{"session_id":"$live","profile":"work"}"""), 1000, Gateway { _, _ -> snapshot }.send)
        assertEquals("work", w.answer("prompt-d71bc25b7b", obj("""{"answers":{"d71bc25b7b":"tea"}}"""))!!.second.str("profile"))
        // A prompt raised later in that chat too.
        w.inbound(event("approval.request", """{"prompt_id":"a2","choices":["once","deny"]}""", generation = 2, session = live))
        assertEquals("work", w.answer("prompt-a2", obj("""{"choice":"once"}"""))!!.second.str("profile"))
        // A chat opened on the default profile names none.
        w.request("session.resume", obj("""{"session_id":"$live"}"""), 1000, Gateway { _, _ -> snapshot }.send)
        assertNull(w.answer("prompt-d71bc25b7b", JsonObject(emptyMap()))!!.second["profile"])
    }

    @Test
    fun aPromptFromBeforeAReconnectIsNotAnsweredAsIfSent() {
        val w = wire()
        w.inbound(event("approval.request", """{"prompt_id":"a1","choices":["once","deny"]}""", generation = 4))
        w.onReady(obj("""{"session_authority":true}"""))
        // This socket does not hold it: no call can answer it, and the caller is told so.
        assertEquals(CanonicalWire.UNKNOWN_PROMPT, w.answer("prompt-a1", obj("""{"choice":"once"}"""))!!.first)
        // Offered again on this socket, it is answered; settled, there is nothing left to send, after a reconnect too.
        w.inbound(event("approval.request", """{"prompt_id":"a1","choices":["once","deny"]}""", generation = 4))
        assertEquals("approval.respond", w.answer("prompt-a1", obj("""{"choice":"once"}"""))!!.first)
        w.inbound(event("approval.settled", """{"prompt_id":"a1"}"""))
        w.onReady(obj("""{"session_authority":true}"""))
        assertEquals("", w.answer("prompt-a1", obj("""{"choice":"once"}"""))!!.first)
    }

    @Test
    fun anApprovalIsAnsweredWithItsChoiceAndGeneration() {
        val w = wire()
        val shown = w.inbound(event("approval.request", """{"kind":"approval","prompt_id":"a1","command":"rm x","description":"delete","choices":["once","session","always","deny"]}""", generation = 4))
            .single() as Frame.ServerRequest
        assertEquals("approval", shown.method)
        assertEquals("a1", shown.params.str("request_id"))
        assertEquals("rm x", shown.params.str("command"))
        assertEquals(4, shown.params["choices"]!!.jsonArray.size)
        val (method, params) = w.answer(shown.id, obj("""{"choice":"session"}"""))!!
        assertEquals("approval.respond", method)
        assertEquals(obj("""{"session_id":"$sid","execution_generation":4,"prompt_id":"a1","choice":"session"}"""), params)
    }

    @Test
    fun aSubmitGetsAnIdAndAnEditRewindsFirst() = runBlocking {
        val w = wire()
        w.inbound(event("session.info", """{"revision":8,"execution_generation":6}"""))
        val g = Gateway { method, params ->
            if (method == "session.mutate") result("session.mutate", params.str("operation")) else result("prompt.submit")
        }
        val receipt = w.request(
            "prompt.submit",
            obj("""{"session_id":"$sid","text":"again","truncate_before_row_id":412,"confirm_truncate":true,"confirm_deep_truncate":true,"confirm_empty_truncate":true}"""),
            1000, g.send,
        )
        assertEquals(listOf("session.mutate", "prompt.submit"), g.sent.map { it.first })
        val rewind = g.sent[0].second
        assertEquals("rewind", rewind.str("operation"))
        assertEquals(obj("""{"target_message_id":412}"""), rewind["payload"])
        assertEquals(8L, rewind["expected_revision"]!!.jsonPrimitive.long)
        assertEquals(6L, rewind["expected_generation"]!!.jsonPrimitive.long)
        assertEquals(obj("""{"session_id":"$sid","text":"again","submission_id":"id-2"}"""), g.sent[1].second)
        assertEquals("queued", HermesJson.decodeFromJsonElement(SubmitResult.serializer(), receipt).status)
    }

    @Test
    fun aSubmitThatFailsAfterTheRewindCommittedSaysTheCutStands() = runBlocking {
        val w = wire()
        w.inbound(event("session.info", """{"revision":8,"execution_generation":6}"""))
        val dropped = GatewayClosedException()
        val g = Gateway { method, params ->
            when (method) {
                "session.mutate" -> result("session.mutate", params.str("operation"))
                "prompt.submit" -> throw dropped
                else -> null
            }
        }
        try {
            w.request("prompt.submit", obj("""{"session_id":"$sid","text":"again","truncate_before_row_id":412}"""), 1000, g.send)
            fail("expected RewoundThenFailed")
        } catch (e: RewoundThenFailed) {
            assertTrue(e.cause === dropped)
        }
        // A plain submit, or an edit whose rewind was refused, changed nothing: its failure is passed on as it is.
        try {
            w.request("prompt.submit", obj("""{"session_id":"$sid","text":"plain"}"""), 1000, g.send)
            fail("expected the failure")
        } catch (e: IOException) {
            assertTrue(e === dropped)
        }
        val refused = RpcException(4001, "invalid_params")
        try {
            w.request("prompt.submit", obj("""{"session_id":"$sid","text":"again","truncate_before_row_id":412}"""), 1000, Gateway { _, _ -> throw refused }.send)
            fail("expected the refusal")
        } catch (e: IOException) {
            assertTrue(e === refused)
        }
    }

    @Test
    fun aReplayNamesTheEpochOfTheSeqsTheChatHolds() = runBlocking {
        val w = wire()
        val snapshot = result("session.resume")
        val epoch = snapshot.str("replay_epoch")!!
        var current = snapshot
        val g = Gateway { method, _ -> if (method == "session.resume") current else if (method == "session.events.since") result(method) else null }
        val since = obj("""{"session_id":"$sid","last_seen":10}""")
        w.request("session.resume", obj("""{"session_id":"$sid"}"""), 1000, g.send)
        w.request("session.events.since", since, 1000, g.send)
        assertEquals(epoch, g.params("session.events.since").str("replay_epoch"))
        // A socket drop keeps the stream: the reconnect's resume names the same epoch, and the replay names it too.
        w.onReady(obj("""{"session_authority":true}"""))
        w.request("session.resume", obj("""{"session_id":"$sid"}"""), 1000, g.send)
        w.request("session.events.since", since, 1000, g.send)
        assertEquals(epoch, g.params("session.events.since").str("replay_epoch"))
        // The gateway restarted meanwhile: the chat's seqs are the old stream's, so the replay names the old epoch
        // (the gateway answers snapshot_required), never the new one; the replay after that names the new one.
        current = JsonObject(snapshot + ("replay_epoch" to JsonPrimitive("restarted")))
        w.request("session.resume", obj("""{"session_id":"$sid"}"""), 1000, g.send)
        w.request("session.events.since", since, 1000, g.send)
        assertEquals(epoch, g.params("session.events.since").str("replay_epoch"))
        w.request("session.resume", obj("""{"session_id":"$sid"}"""), 1000, g.send)
        w.request("session.events.since", since, 1000, g.send)
        assertEquals("restarted", g.params("session.events.since").str("replay_epoch"))
        // An epoch the caller names is kept.
        w.request("session.events.since", obj("""{"session_id":"$sid","last_seen":10,"replay_epoch":"own"}"""), 1000, g.send)
        assertEquals("own", g.params("session.events.since").str("replay_epoch"))
    }

    @Test
    fun aNewChatsReplayNamesTheEpochItWasCreatedIn() = runBlocking {
        val w = wire()
        val g = Gateway { method, _ -> if (method == "session.create" || method == "session.events.since") result(method) else null }
        w.request("session.create", obj("""{"source":"tsukaima"}"""), 1000, g.send)
        w.request("session.events.since", obj("""{"session_id":"$sid","last_seen":0}"""), 1000, g.send)
        assertEquals(result("session.create").str("replay_epoch"), g.params("session.events.since").str("replay_epoch"))
    }

    @Test
    fun theOldWiresReplayIsSentUnchanged() = runBlocking {
        val w = wire("""{"skin":{}}""")
        val g = Gateway { method, _ -> if (method == "session.resume") obj("""{"session_id":"$sid","replay_epoch":"e"}""") else null }
        w.request("session.resume", obj("""{"session_id":"$sid"}"""), 1000, g.send)
        val since = obj("""{"session_id":"$sid","last_seen":10}""")
        w.request("session.events.since", since, 1000, g.send)
        assertEquals(since, g.params("session.events.since")) // the old wire refuses unknown keys
    }

    @Test
    fun stopAndSteerNameTheRunningTurn() = runBlocking {
        val w = wire()
        w.inbound(event("message.start", """{"turn_id":"t"}""", generation = 5))
        w.inbound(event("tool.start", "{}", generation = 3)) // a late frame of an older turn never lowers it
        val g = Gateway { method, _ -> if (method == "runtime.describe") null else result(method) }
        val steered = w.request("session.steer", obj("""{"session_id":"$sid","text":"also"}"""), 1000, g.send)
        val stopped = w.request("session.interrupt", obj("""{"session_id":"$sid"}"""), 1000, g.send)
        assertEquals(obj("""{"session_id":"$sid","text":"also","execution_generation":5}"""), g.params("session.steer"))
        assertEquals(obj("""{"session_id":"$sid","execution_generation":5}"""), g.params("session.interrupt"))
        assertEquals("queued", steered.str("status"))
        assertEquals("interrupted", stopped.str("status"))
    }

    @Test
    fun aModelPickIsAMutationAndReadsLikeTheOldAnswer() = runBlocking {
        val w = wire()
        w.inbound(event("session.info", """{"revision":1,"execution_generation":1}"""))
        val g = Gateway { _, _ -> result("session.mutate", "model") }
        val answer = w.request("config.set", obj("""{"session_id":"$sid","key":"model","value":"deepseek-v4.1-flash-1017 --provider custom --session"}"""), 1000, g.send)
        val mutation = g.params("session.mutate")
        assertEquals("model", mutation.str("operation"))
        assertEquals(obj("""{"model":"deepseek-v4.1-flash-1017","provider":"custom"}"""), mutation["payload"])
        val switched = HermesJson.decodeFromJsonElement(ModelSwitched.serializer(), answer)
        assertEquals("deepseek-v4.1-flash-1017", switched.value)
        assertEquals("session", switched.scope)
        assertFalse(switched.deferred || switched.confirmRequired)
        // The receipt's fences are the next edit's.
        val next = Gateway { _, _ -> result("session.mutate", "rename") }
        w.request("session.title", obj("""{"session_id":"$sid","title":"t"}"""), 1000, next.send)
        assertEquals(2L, next.params("session.mutate")["expected_revision"]!!.jsonPrimitive.long)
    }

    @Test
    fun aTypedModelNameIsAMutationWithoutAProvider() = runBlocking {
        val w = wire()
        w.inbound(event("session.info", """{"revision":1,"execution_generation":1}"""))
        val g = Gateway { _, _ -> result("session.mutate", "model") }
        w.request("config.set", obj("""{"session_id":"$sid","key":"model","value":"fast:syn:small:vision --session"}"""), 1000, g.send)
        val mutation = g.params("session.mutate")
        assertEquals("model", mutation.str("operation"))
        assertEquals(obj("""{"model":"fast:syn:small:vision"}"""), mutation["payload"])
    }

    @Test
    fun aGuardedModelIsConfirmedWithTheGatewaysToken() = runBlocking {
        val w = wire()
        w.inbound(event("session.info", """{"revision":1,"execution_generation":1}"""))
        var asked = 0
        val g = Gateway { method, _ ->
            if (method != "session.mutate") null
            else if (asked++ == 0) obj("""{"session_id":"$sid","operation":"model","status":"confirmation_required","confirm":"tok-1","confirm_message":"This model is expensive."}""")
            else obj("""{"session_id":"$sid","operation":"model","revision":2,"execution_generation":2,"model":"big","provider":"p"}""")
        }
        val pick = """{"session_id":"$sid","key":"model","value":"big --provider p --session"}"""
        val first = HermesJson.decodeFromJsonElement(ModelSwitched.serializer(), w.request("config.set", obj(pick), 1000, g.send))
        assertTrue(first.confirmRequired)
        assertEquals("This model is expensive.", first.confirmMessage)
        assertNull(g.params("session.mutate")["payload"]!!.jsonObject["confirm"])
        val second = w.request("config.set", JsonObject(obj(pick) + ("confirm_expensive_model" to JsonPrimitive(true))), 1000, g.send)
        assertEquals("tok-1", g.params("session.mutate")["payload"]!!.jsonObject.str("confirm"))
        assertFalse(second["confirm_required"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun otherConfigKeysAndUnknownMethodsPassThrough() = runBlocking {
        val w = wire()
        val g = Gateway { _, _ -> null }
        val reasoning = obj("""{"session_id":"$sid","key":"reasoning","value":"low"}""")
        w.request("config.set", reasoning, 1000, g.send)
        w.request("process.list", obj("""{"session_id":"$sid"}"""), 1000, g.send)
        w.request("slash.exec", obj("""{"session_id":"$sid","command":"/usage"}"""), 1000, g.send)
        assertEquals(listOf("config.set", "process.list", "slash.exec"), g.sent.map { it.first })
        assertEquals(reasoning, g.sent[0].second)
    }

    @Test
    fun aRefusedFenceIsReadAgainAndTheEditSentOnceMore() = runBlocking {
        val w = wire()
        w.inbound(event("session.info", """{"revision":2,"execution_generation":2}"""))
        var mutations = 0
        val g = Gateway { method, _ ->
            when (method) {
                "session.mutate" -> if (mutations++ == 0) throw RpcException(4001, "revision_conflict") else result("session.mutate", "rename")
                "session.resume" -> obj("""{"session_id":"$sid","revision":4,"execution_generation":4,"subscription_id":"sub"}""")
                else -> null
            }
        }
        w.request("session.title", obj("""{"session_id":"$sid","title":"probe four"}"""), 1000, g.send)
        assertEquals(listOf("session.mutate", "session.resume", "session.mutate"), g.sent.map { it.first })
        assertEquals(2L, g.sent[0].second["expected_revision"]!!.jsonPrimitive.long)
        assertEquals(4L, g.sent[2].second["expected_revision"]!!.jsonPrimitive.long)
        assertNull(g.sent[2].second["expected_generation"]) // a rename is fenced by the revision alone
        assertTrue(g.sent[0].second.str("request_id") != g.sent[2].second.str("request_id"))
        // Any other refusal is the caller's to show.
        try {
            w.request("session.title", obj("""{"session_id":"$sid","title":"x"}"""), 1000, Gateway { _, _ -> throw RpcException(4001, "permission_denied") }.send)
            fail("expected the refusal")
        } catch (e: RpcException) {
            assertEquals("permission_denied", e.message)
        }
    }

    @Test
    fun anEditOnASessionWithoutFencesReadsThemFirst() = runBlocking {
        val w = wire()
        val g = Gateway { method, _ ->
            if (method == "session.resume") obj("""{"session_id":"s9","revision":7,"execution_generation":3}""") else obj("""{"session_id":"s9","revision":8,"operation":"workspace"}""")
        }
        w.request("session.cwd.set", obj("""{"session_id":"s9","cwd":"/tmp","profile":"work"}"""), 1000, g.send)
        assertEquals(obj("""{"session_id":"s9","omit_messages":true,"profile":"work"}"""), g.sent[0].second)
        val mutation = g.sent[1].second
        assertEquals("workspace", mutation.str("operation"))
        assertEquals(obj("""{"cwd":"/tmp"}"""), mutation["payload"])
        assertEquals(7L, mutation["expected_revision"]!!.jsonPrimitive.long)
        assertEquals(3L, mutation["expected_generation"]!!.jsonPrimitive.long)
        assertEquals("work", mutation.str("profile"))
    }

    @Test
    fun aBranchCutsAtAStoredRowAndReadsTheChildsRows() = runBlocking {
        val w = wire()
        w.inbound(event("session.info", """{"revision":5,"execution_generation":5}"""))
        val g = Gateway { method, _ -> if (method == "session.mutate") result("session.mutate", "branch") else result("session.transcript") }
        val answer = w.request("session.branch", obj("""{"session_id":"$sid","count":2,"through_row_id":406}"""), 1000, g.send)
        assertEquals(obj("""{"through_message_id":406}"""), g.params("session.mutate")["payload"])
        val branched = HermesJson.decodeFromJsonElement(SessionBranched.serializer(), answer)
        assertEquals(g.params("session.transcript").str("session_id"), branched.sessionId)
        // The newest page: the default (oldest) page of a long chat ends far before the cut the caller checks.
        assertEquals("latest", g.params("session.transcript").str("order"))
        assertEquals("20", g.params("session.transcript").str("limit"))
        assertEquals(branched.sessionId, branched.storedSessionId)
        assertEquals(2, branched.messageCount)
        assertEquals(listOf("Reply with exactly: one", "one"), branched.messages.map { it.text })
        // Without the row the gateway would copy the whole chat: refused here.
        try {
            w.request("session.branch", obj("""{"session_id":"$sid","count":2}"""), 1000, g.send)
            fail("expected a refusal")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("not saved yet"))
        }
    }

    @Test
    fun compressIsAMutationWithTheSummaryTheChatReads() = runBlocking {
        val w = wire()
        w.inbound(event("session.info", """{"revision":9,"execution_generation":7}"""))
        val g = Gateway { _, _ -> result("session.mutate", "compress") }
        val done = w.request("session.compress", obj("""{"session_id":"$sid"}"""), 1000, g.send)
        assertEquals("compress", g.params("session.mutate").str("operation"))
        assertTrue(done["summary"]!!.jsonObject.str("headline")!!.isNotBlank())
        val typed = w.request("slash.exec", obj("""{"session_id":"$sid","command":"/compress the plan"}"""), 1000, g.send)
        assertEquals(obj("""{"focus":"the plan"}"""), g.params("session.mutate")["payload"])
        assertEquals("exec", typed.str("type"))
        assertEquals(done["summary"]!!.jsonObject.str("headline"), typed.str("output"))
    }

    @Test
    fun closingAChatDropsThisSocketsSubscriptionOnly() = runBlocking {
        val w = wire()
        val g = Gateway { method, _ -> if (method == "session.resume") result("session.resume") else null }
        w.request("session.close", obj("""{"session_id":"never-opened"}"""), 1000, g.send)
        assertEquals(0, g.sent.size)
        w.request("session.resume", obj("""{"session_id":"$sid"}"""), 1000, g.send)
        w.request("session.close", obj("""{"session_id":"$sid"}"""), 1000, g.send)
        val detach = g.params("session.detach")
        assertEquals(result("session.resume").str("subscription_id"), detach.str("subscription_id"))
        // A new socket has new subscriptions.
        w.onReady(obj("""{"session_authority":true}"""))
        w.request("session.close", obj("""{"session_id":"$sid"}"""), 1000, g.send)
        assertEquals(1, g.count("session.detach"))
    }

    @Test
    fun theRecordedTurnReadsAsAToolCallAndAReply() {
        val w = wire("{}")
        val frames = turn.flatMap { if (it.type == "gateway.ready") { w.onReady(it.payload) }; w.inbound(it) }
        assertTrue(w.active)
        assertTrue(frames.all { it is Frame.Event })
        assertTrue(frames.map { (it as Frame.Event).type }.all(KnownEvents::isKnown))
        val live = turn.first { it.sessionId.isNotEmpty() }.sessionId
        val sent = ChatReducer.onSubmitted(ChatState(liveSessionId = live), "run it", "local-1", flair = { "…" })
        val end = frames.fold(sent) { s, f -> ChatReducer.reduce(s, f) { "…" } }
        val tool = end.items.filterIsInstance<ChatItem.ToolCall>().single()
        assertEquals("terminal", tool.name)
        assertEquals("done", end.items.filterIsInstance<ChatItem.AssistantMessage>().last().text.trim())
        assertEquals(app.tsukaima.domain.chat.AgentStatus.Idle, end.status)
        // The turn's generation is what a Stop would have named.
        val g = Gateway { _, _ -> null }
        runBlocking { w.request("session.interrupt", obj("""{"session_id":"$live"}"""), 1000, g.send) }
        assertEquals(1L, g.params("session.interrupt")["execution_generation"]!!.jsonPrimitive.long)
    }

    @Test
    fun imagesAreListedOnTheNextSubmitAndARemovedOneIsNot() = runBlocking {
        val w = wire()
        var n = 0
        val g = Gateway { method, _ ->
            if (method == "image.attach_bytes") obj("""{"attached":true,"path":"/img/${++n}.png","mime":"image/png","count":1}""") else result("prompt.submit")
        }
        val upload = obj("""{"session_id":"$sid","content_base64":"aGk=","filename":"a.png"}""")
        val first = HermesJson.decodeFromJsonElement(ImageAttached.serializer(), w.request("image.attach_bytes", upload, 1000, g.send))
        w.request("image.attach_bytes", upload, 1000, g.send)
        // Removing one sends nothing: the gateway keeps no queue for this client.
        w.request("image.detach", obj("""{"session_id":"$sid","path":"${first.path}"}"""), 1000, g.send)
        assertEquals(0, g.count("image.detach"))
        w.request("prompt.submit", obj("""{"session_id":"$sid","text":"look"}"""), 1000, g.send)
        assertEquals(HermesJson.parseToJsonElement("""[{"path":"/img/2.png","mime":"image/png"}]"""), g.params("prompt.submit")["attachments"])
        // Sent once.
        w.request("prompt.submit", obj("""{"session_id":"$sid","text":"again"}"""), 1000, g.send)
        assertNull(g.params("prompt.submit")["attachments"])
    }

    @Test
    fun imagesAttachedBeforeAReconnectAreListedOnTheNextSubmit() = runBlocking {
        val w = wire()
        var n = 0
        val g = Gateway { method, _ ->
            if (method == "image.attach_bytes") obj("""{"attached":true,"path":"/img/${++n}.png","mime":"image/png","count":1}""") else result("prompt.submit")
        }
        val upload = obj("""{"session_id":"$sid","content_base64":"aGk=","filename":"a.png"}""")
        w.request("image.attach_bytes", upload, 1000, g.send)
        w.request("image.attach_bytes", upload, 1000, g.send)
        // The files stay on the server; the gateway takes them on a submit from any connection.
        w.onReady(obj("""{"session_authority":true}"""))
        // Removed while the socket was down: taken off without a call.
        w.request("image.detach", obj("""{"session_id":"$sid","path":"/img/1.png"}"""), 1000, g.send)
        w.request("prompt.submit", obj("""{"session_id":"$sid","text":"look"}"""), 1000, g.send)
        assertEquals(HermesJson.parseToJsonElement("""[{"path":"/img/2.png","mime":"image/png"}]"""), g.params("prompt.submit")["attachments"])
    }

    @Test
    fun aPdfCannotBeRenderedIntoPagesThere() = runBlocking {
        val w = wire()
        val g = Gateway { _, _ -> null }
        try {
            w.request("pdf.attach", obj("""{"session_id":"$sid","content_base64":"JVBERi0=","filename":"a.pdf"}"""), 1000, g.send)
            fail("expected PdfPagesUnavailable")
        } catch (e: PdfPagesUnavailable) {
            assertEquals(0, g.sent.size)
        }
    }

    @Test
    fun aReplaysPromptEventsReadLikeLiveOnesSettledOnesWithdrawnInPlaceAndOpenOnesListedForTheChat() = runBlocking {
        val w = wire()
        val replay = obj(
            """{"events":[
                {"type":"approval.request","session_id":"$sid","seq":13,"payload":{"prompt_id":"a1","execution_generation":4,"command":"rm x","choices":["once","deny"]}},
                {"type":"clarify.request","session_id":"$sid","seq":14,"payload":{"prompt_id":"q1","question":"which?"}},
                {"type":"clarify.settled","session_id":"$sid","seq":15,"payload":{"prompt_id":"q1"}},
                {"type":"approval.settled","session_id":"$sid","seq":16,"payload":{"prompt_id":"gone"}},
                {"type":"message.delta","session_id":"$sid","seq":17,"payload":{"text":"hi"}}
            ],"latest_seq":17,"truncated":false,"open_requests":[]}""",
        )
        val g = Gateway { method, _ -> if (method == "session.events.since") replay else null }
        val result = w.request("session.events.since", obj("""{"session_id":"$sid","last_seen":12}"""), 1000, g.send)
        val events = result["events"]!!.jsonArray.map { it.jsonObject }
        assertEquals(
            listOf("approval.request", "clarify.request", "request.cancel", "request.cancel", "message.delta"),
            events.map { it.str("type") },
        )
        assertEquals((13L..17L).toList(), events.map { it["seq"]!!.jsonPrimitive.long })
        assertEquals(obj("""{"id":"prompt-q1","method":"clarify","reason":"resolved"}"""), events[2]["payload"])
        assertEquals(obj("""{"id":"prompt-gone","method":"approval","reason":"resolved"}"""), events[3]["payload"])
        // Only the prompt still open after the replay is listed; the one opened and settled inside it is not.
        val open = result["open_requests"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("prompt-a1"), open.map { it.str("id") })
        assertEquals("approval", open.single().str("method"))
        assertEquals("rm x", open.single()["params"]!!.jsonObject.str("command"))
        // Answered under the generation the replayed request named; a settled one has nothing left to send.
        val (method, params) = w.answer("prompt-a1", obj("""{"choice":"once"}"""))!!
        assertEquals("approval.respond", method)
        assertEquals(4L, params["execution_generation"]!!.jsonPrimitive.long)
        assertEquals("", w.answer("prompt-q1", obj("{}"))!!.first)
    }

    @Test
    fun aReplayedSettlementOfAPromptThisClientAnsweredStaysAsSent() = runBlocking {
        val w = wire()
        w.inbound(event("approval.request", """{"prompt_id":"a1","execution_generation":2}"""))
        w.answer("prompt-a1", obj("""{"choice":"once"}"""))
        val settled = obj("""{"type":"approval.settled","session_id":"$sid","seq":20,"payload":{"prompt_id":"a1"}}""")
        val g = Gateway { _, _ -> obj("""{"events":[$settled],"latest_seq":20,"truncated":false}""") }
        val result = w.request("session.events.since", obj("""{"session_id":"$sid","last_seen":19}"""), 1000, g.send)
        assertEquals(listOf(settled), result["events"]!!.jsonArray.toList())
        assertEquals(0, result["open_requests"]!!.jsonArray.size)
    }

    @Test
    fun modelPickReadsThePickersValueOnly() {
        assertEquals("m" to "p", CanonicalWire.modelPick("m --provider p --session"))
        assertEquals("m" to "p", CanonicalWire.modelPick("m --provider p"))
        assertNull(CanonicalWire.modelPick("m --global"))
        assertNull(CanonicalWire.modelPick("--provider p"))
        assertNull(CanonicalWire.modelPick(""))
        assertEquals("fast:syn:small:vision" to null, CanonicalWire.modelPick("fast:syn:small:vision --session"))
        assertNull(CanonicalWire.modelPick("two words --session"))
    }
}
