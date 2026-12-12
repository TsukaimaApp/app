package app.tsukaima.data.gateway

import app.tsukaima.data.api.HermesJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/**
 * The fixes to [CanonicalWire]'s turn control and session edits on Hermes 1.0's gateway wire:
 *
 * - Stop right after a send (TC-8): a submit receipt that names its turn's generation is taken; a Stop refused for
 *   a turn claimed since the last event (`stale_generation`) is read again and sent once more; a Stop that finds
 *   nothing running withdraws the message just sent (`prompt.cancel {admission_id}`).
 * - Steer at a turn's edge (TC-7): a refusal for a turn that ended is `rejected, delivered: false` (the chat sends
 *   the text as a message); a `rejected` that may have reached the agent fails instead of being sent twice.
 * - Compress (mc:compress-retry-not-idempotent): a fence refusal is not sent again under a new request id, and a
 *   compress that got no answer is sent again exactly on the next Compact.
 * - Attach after a reconnect (am:attach-before-resume-after-reconnect): an upload refused `permission_denied` is
 *   sent again once after a resume.
 * - A deferred model pick held for confirmation (mc:deferred-pick-outcome-ignored): the owner token its
 *   `session.updated` names is sent with the confirmed resend.
 */
class CanonicalWireTurnControlTest {

    /** Answers each call from [script] (null: `{}`); keeps what was sent, `runtime.describe` aside. */
    private class Gateway(private val script: (String, JsonObject) -> JsonObject? = { _, _ -> null }) {
        val sent = mutableListOf<Pair<String, JsonObject>>()
        val send: RawSend = { method, params, _ ->
            if (method == "runtime.describe") EMPTY
            else {
                sent += method to params
                script(method, params) ?: EMPTY
            }
        }

        fun params(method: String) = sent.last { it.first == method }.second
        fun all(method: String) = sent.filter { it.first == method }.map { it.second }
        fun methods() = sent.map { it.first }
    }

    private var ids = 0

    private fun gateway() = CanonicalWire("0.16.0") { "id-${++ids}" }.also { it.onReady(obj("""{"session_authority":true}""")) }

    private fun event(type: String, payload: String, generation: Long? = null, sid: String = SID) =
        Frame.Event(type, sid, 1, obj(payload), generation)

    private fun viewed(w: CanonicalWire, revision: Long, generation: Long) {
        w.inbound(event("session.info", """{"revision":$revision,"execution_generation":$generation}"""))
    }

    private fun receipt(status: String, generation: Long? = null, admission: String = "adm-1", sid: String = SID) =
        obj("""{"admission_id":"$admission","ref":{"profile_id":"/p","session_id":"$sid"},"sequence":8,"status":"$status","outcome":null,"authority_epoch":3,"execution_generation":${generation ?: "null"}}""")

    private fun handle(state: String, generation: Long) =
        obj("""{"ref":{"profile_id":"/p","session_id":"$SID"},"instance_id":"i","authority_epoch":3,"revision":5,"execution_generation":$generation,"execution_state":"$state"}""")

    private fun JsonObject.str(key: String) = this[key]?.jsonPrimitive?.content
    private fun JsonObject.num(key: String) = this[key]!!.jsonPrimitive.long

    // ---- stop right after a send (TC-8) ---------------------------------------------------------------------------

    @Test
    fun aSubmitReceiptThatNamesItsClaimedTurnIsTheGenerationTheNextStopNames() = runBlocking {
        val w = gateway()
        viewed(w, revision = 4, generation = 6)
        val g = Gateway { method, _ ->
            when (method) {
                "prompt.submit" -> receipt("started", generation = 7)
                "session.interrupt" -> handle("running", 7)
                else -> null
            }
        }
        w.request("prompt.submit", obj("""{"session_id":"$SID","text":"go","submission_id":"s1"}"""), 1000, g.send)
        val stopped = w.request("session.interrupt", obj("""{"session_id":"$SID"}"""), 1000, g.send)
        assertEquals(listOf("prompt.submit", "session.interrupt"), g.methods())
        assertEquals(7L, g.params("session.interrupt").num("execution_generation"))
        assertEquals("interrupted", stopped.str("status"))
    }

    @Test
    fun aSubmitReceiptOfAnotherSessionMovesNoGenerationOfThisOne() = runBlocking {
        val w = gateway()
        viewed(w, revision = 4, generation = 6)
        val g = Gateway { method, _ ->
            when (method) {
                "prompt.submit" -> receipt("started", generation = 9, sid = OTHER)
                "session.interrupt" -> handle("running", 6)
                else -> null
            }
        }
        w.request("prompt.submit", obj("""{"session_id":"$SID","text":"go"}"""), 1000, g.send)
        w.request("session.interrupt", obj("""{"session_id":"$SID"}"""), 1000, g.send)
        assertEquals(6L, g.params("session.interrupt").num("execution_generation"))
        assertEquals(listOf("prompt.submit", "session.interrupt"), g.methods())
    }

    @Test
    fun aStopThatFindsNothingRunningWithdrawsTheMessageJustSentOnce() = runBlocking {
        val w = gateway()
        viewed(w, revision = 4, generation = 6)
        val g = Gateway { method, _ ->
            when (method) {
                "prompt.submit" -> receipt("queued", admission = "adm-1")
                "session.interrupt" -> handle("idle", 6)
                "prompt.cancel" -> receipt("terminal", admission = "adm-1")
                else -> null
            }
        }
        w.request("prompt.submit", obj("""{"session_id":"$SID","text":"oops","profile":"work"}"""), 1000, g.send)
        val stopped = w.request("session.interrupt", obj("""{"session_id":"$SID","profile":"work"}"""), 1000, g.send)
        assertEquals(listOf("prompt.submit", "session.interrupt", "prompt.cancel"), g.methods())
        assertEquals(6L, g.params("session.interrupt").num("execution_generation"))
        assertEquals(obj("""{"session_id":"$SID","admission_id":"adm-1","profile":"work"}"""), g.params("prompt.cancel"))
        assertEquals("interrupted", stopped.str("status"))
        // Withdrawn: a second Stop has nothing more to withdraw.
        w.request("session.interrupt", obj("""{"session_id":"$SID","profile":"work"}"""), 1000, g.send)
        assertEquals(1, g.all("prompt.cancel").size)
    }

    @Test
    fun aStopWithdrawsTheOldestUnstartedMessageAndNotOneWhoseTurnAlreadyStarted() = runBlocking {
        val w = gateway()
        viewed(w, revision = 4, generation = 6)
        var sends = 0
        val g = Gateway { method, _ ->
            when (method) {
                "prompt.submit" -> receipt("queued", admission = "adm-${++sends}")
                "session.interrupt" -> handle("idle", 7)
                else -> null
            }
        }
        w.request("prompt.submit", obj("""{"session_id":"$SID","text":"first"}"""), 1000, g.send)
        w.request("prompt.submit", obj("""{"session_id":"$SID","text":"second"}"""), 1000, g.send)
        w.request("session.interrupt", obj("""{"session_id":"$SID"}"""), 1000, g.send)
        assertEquals("adm-1", g.params("prompt.cancel").str("admission_id"))

        // A send whose turn this client saw start is the running turn's business, not a withdrawal's.
        w.request("prompt.submit", obj("""{"session_id":"$SID","text":"third"}"""), 1000, g.send)
        w.inbound(event("message.start", "{}", generation = 7))
        w.request("session.interrupt", obj("""{"session_id":"$SID"}"""), 1000, g.send)
        assertEquals(1, g.all("prompt.cancel").size)
    }

    @Test
    fun aStopWhileATurnRunsStopsThatTurnAndWithdrawsNothing() = runBlocking {
        val w = gateway()
        w.inbound(event("message.start", "{}", generation = 6))
        val g = Gateway { method, _ ->
            when (method) {
                "prompt.submit" -> receipt("queued")
                "session.interrupt" -> handle("running", 6)
                else -> null
            }
        }
        w.request("prompt.submit", obj("""{"session_id":"$SID","text":"next","queued":true}"""), 1000, g.send)
        w.request("session.interrupt", obj("""{"session_id":"$SID"}"""), 1000, g.send)
        assertEquals(listOf("prompt.submit", "session.interrupt"), g.methods())
    }

    @Test
    fun aStopRefusedForAStaleGenerationIsReadAgainAndSentOnceMore() = runBlocking {
        val w = gateway()
        viewed(w, revision = 4, generation = 6)
        var stops = 0
        val g = Gateway { method, _ ->
            when (method) {
                "session.interrupt" -> if (stops++ == 0) throw RpcException(4001, "stale_generation") else handle("running", 7)
                "session.resume" -> obj("""{"session_id":"$SID","revision":5,"execution_generation":7,"subscription_id":"sub"}""")
                else -> null
            }
        }
        val stopped = w.request("session.interrupt", obj("""{"session_id":"$SID","profile":"work"}"""), 1000, g.send)
        assertEquals(listOf("session.interrupt", "session.resume", "session.interrupt"), g.methods())
        assertEquals(obj("""{"session_id":"$SID","omit_messages":true,"profile":"work"}"""), g.params("session.resume"))
        assertEquals(listOf(6L, 7L), g.all("session.interrupt").map { it.num("execution_generation") })
        assertEquals("interrupted", stopped.str("status"))
    }

    @Test
    fun aStopRefusedTwiceOrForAnotherReasonIsTheCallersToShow() = runBlocking {
        val w = gateway()
        viewed(w, revision = 4, generation = 6)
        for (reason in listOf("stale_generation", "permission_denied")) {
            val g = Gateway { method, _ ->
                when (method) {
                    "session.interrupt" -> throw RpcException(4001, reason)
                    "session.resume" -> obj("""{"session_id":"$SID","revision":5,"execution_generation":7}""")
                    else -> null
                }
            }
            try {
                w.request("session.interrupt", obj("""{"session_id":"$SID"}"""), 1000, g.send)
                fail("expected the refusal")
            } catch (e: RpcException) {
                assertEquals(reason, e.message)
            }
            val expected = if (reason == "stale_generation") listOf("session.interrupt", "session.resume", "session.interrupt") else listOf("session.interrupt")
            assertEquals(expected, g.methods())
        }
    }

    // ---- steer at a turn's edge (TC-7) ----------------------------------------------------------------------------

    @Test
    fun aSteerRefusedBecauseTheTurnEndedIsRejectedAndUndeliveredSoTheChatSendsItAsAMessage() = runBlocking {
        val w = gateway()
        w.inbound(event("message.start", "{}", generation = 4))
        val g = Gateway { method, _ -> if (method == "session.steer") throw RpcException(4001, "stale_generation") else null }
        val answer = w.request("session.steer", obj("""{"session_id":"$SID","text":"also"}"""), 1000, g.send)
        assertEquals(obj("""{"status":"rejected","delivered":false}"""), answer)
        assertEquals(listOf("session.steer"), g.methods())
    }

    @Test
    fun aRejectedSteerThatSaysItWasNotDeliveredIsHandedBackUnchanged() = runBlocking {
        val w = gateway()
        w.inbound(event("message.start", "{}", generation = 4))
        val rejected = obj("""{"status":"rejected","text":"also","execution_generation":4,"authority_epoch":3,"delivered":false}""")
        val g = Gateway { method, _ -> if (method == "session.steer") rejected else null }
        assertEquals(rejected, w.request("session.steer", obj("""{"session_id":"$SID","text":"also"}"""), 1000, g.send))
    }

    @Test
    fun aRejectedSteerThatMayHaveReachedTheAgentFailsInsteadOfBeingSentAgain() = runBlocking {
        val w = gateway()
        w.inbound(event("message.start", "{}", generation = 4))
        val g = Gateway { method, _ ->
            if (method == "session.steer") obj("""{"status":"rejected","text":"also","execution_generation":4,"authority_epoch":3}""") else null
        }
        try {
            w.request("session.steer", obj("""{"session_id":"$SID","text":"also"}"""), 1000, g.send)
            fail("expected a failure")
        } catch (e: IOException) {
            assertTrue(e !is RpcException)
        }
        assertEquals(listOf("session.steer"), g.methods())
    }

    @Test
    fun aSteerRefusedForAnotherReasonIsTheCallersToShow() = runBlocking {
        val w = gateway()
        w.inbound(event("message.start", "{}", generation = 4))
        val g = Gateway { method, _ -> if (method == "session.steer") throw RpcException(4001, "unsupported_control") else null }
        try {
            w.request("session.steer", obj("""{"session_id":"$SID","text":"also"}"""), 1000, g.send)
            fail("expected the refusal")
        } catch (e: RpcException) {
            assertEquals("unsupported_control", e.message)
        }
    }

    // ---- compress (mc:compress-retry-not-idempotent) --------------------------------------------------------------

    @Test
    fun aCompressRefusedForItsFenceIsNotSentAgain() = runBlocking {
        val w = gateway()
        viewed(w, revision = 2, generation = 2)
        var mutations = 0
        val g = Gateway { method, _ ->
            when (method) {
                "session.mutate" -> if (mutations++ == 0) throw RpcException(4001, "revision_conflict") else null
                "session.resume" -> obj("""{"session_id":"$SID","revision":5,"execution_generation":3}""")
                else -> null
            }
        }
        try {
            w.request("session.compress", obj("""{"session_id":"$SID"}"""), 1000, g.send)
            fail("expected the refusal")
        } catch (e: RpcException) {
            assertEquals("revision_conflict", e.message)
        }
        assertEquals(listOf("session.mutate"), g.methods())
        // Refused: nothing is kept, so the next Compact is a new request.
        w.request("session.compress", obj("""{"session_id":"$SID"}"""), 1000, g.send)
        val (first, second) = g.all("session.mutate")
        assertNotEquals(first.str("request_id"), second.str("request_id"))
    }

    @Test
    fun aCompressThatGotNoAnswerIsSentAgainExactlyOnTheNextCompact() = runBlocking {
        val w = gateway()
        viewed(w, revision = 2, generation = 2)
        var mutations = 0
        val g = Gateway { method, _ ->
            when (method) {
                "session.mutate" -> when (mutations++) {
                    0 -> throw GatewayClosedException()
                    1 -> throw CancellationException("timed out")
                    else -> obj("""{"session_id":"$SID","operation":"compress","revision":3,"execution_generation":3,"summary":{"headline":"done"}}""")
                }
                else -> null
            }
        }
        val compact = obj("""{"session_id":"$SID","profile":"work"}""")
        try {
            w.request("session.compress", compact, 1000, g.send)
            fail("expected the drop")
        } catch (_: GatewayClosedException) {
        }
        // The fences moved meanwhile (the compress committed); the resend is the first request as it was.
        viewed(w, revision = 9, generation = 9)
        try {
            w.request("session.compress", compact, 1000, g.send)
            fail("expected the timeout")
        } catch (_: CancellationException) {
        }
        w.request("session.compress", compact, 1000, g.send)
        val sent = g.all("session.mutate")
        assertEquals(3, sent.size)
        assertEquals(sent[0], sent[1])
        assertEquals(sent[0], sent[2])
        assertEquals(2L, sent[2].num("expected_revision"))
        assertEquals("work", sent[2].str("profile"))
        // Answered: the next Compact is a new request under the current fences.
        w.request("session.compress", compact, 1000, g.send)
        val next = g.params("session.mutate")
        assertNotEquals(sent[0].str("request_id"), next.str("request_id"))
        assertEquals(9L, next.num("expected_revision"))
    }

    @Test
    fun anUnansweredCompressIsNotReusedForAnotherFocusOrOnceItsOutcomeWasSeen() = runBlocking {
        val w = gateway()
        viewed(w, revision = 2, generation = 2)
        var mutations = 0
        val g = Gateway { method, _ -> if (method == "session.mutate" && mutations++ < 2) throw GatewayClosedException() else null }
        for (command in listOf("/compress", "/compress the plan")) {
            try {
                w.request("slash.exec", obj("""{"session_id":"$SID","command":"$command"}"""), 1000, g.send)
                fail("expected the drop")
            } catch (_: GatewayClosedException) {
            }
        }
        val (plain, focused) = g.all("session.mutate")
        assertNotEquals(plain.str("request_id"), focused.str("request_id"))
        assertEquals(obj("""{"focus":"the plan"}"""), focused["payload"])
        // Its outcome reached the chat: the next Compact of that focus is a new one.
        w.inbound(event("session.updated", """{"session_id":"$SID","operation":"compress","revision":3}"""))
        w.request("slash.exec", obj("""{"session_id":"$SID","command":"/compress the plan"}"""), 1000, g.send)
        assertNotEquals(focused.str("request_id"), g.params("session.mutate").str("request_id"))
    }

    @Test
    fun aRenameRefusedForItsFenceIsStillSentOnceMore() = runBlocking {
        val w = gateway()
        viewed(w, revision = 2, generation = 2)
        var mutations = 0
        val g = Gateway { method, _ ->
            when (method) {
                "session.mutate" -> if (mutations++ == 0) throw RpcException(4001, "revision_conflict") else null
                "session.resume" -> obj("""{"session_id":"$SID","revision":5,"execution_generation":3}""")
                else -> null
            }
        }
        w.request("session.title", obj("""{"session_id":"$SID","title":"plan"}"""), 1000, g.send)
        assertEquals(listOf("session.mutate", "session.resume", "session.mutate"), g.methods())
    }

    // ---- attach after a reconnect (am:attach-before-resume-after-reconnect) ---------------------------------------

    @Test
    fun anUploadRefusedForAMissingSubscriptionIsSentAgainOnceAfterAResume() = runBlocking {
        val w = gateway()
        var uploads = 0
        val g = Gateway { method, _ ->
            when (method) {
                "image.attach_bytes" -> if (uploads++ == 0) throw RpcException(4003, "permission_denied")
                else obj("""{"attached":true,"path":"/img/1.png","mime":"image/png"}""")
                "session.resume" -> obj("""{"session_id":"$SID","revision":2,"execution_generation":2,"subscription_id":"sub"}""")
                "prompt.submit" -> obj("""{"status":"queued"}""")
                else -> null
            }
        }
        val upload = obj("""{"session_id":"$SID","content_base64":"aGk=","filename":"a.png","profile":"work"}""")
        val answer = w.request("image.attach_bytes", upload, 1000, g.send)
        assertEquals(listOf("image.attach_bytes", "session.resume", "image.attach_bytes"), g.methods())
        assertEquals(obj("""{"session_id":"$SID","omit_messages":true,"profile":"work"}"""), g.params("session.resume"))
        assertEquals(listOf(upload, upload), g.all("image.attach_bytes"))
        assertEquals("/img/1.png", answer.str("path"))
        w.request("prompt.submit", obj("""{"session_id":"$SID","text":"look"}"""), 1000, g.send)
        assertEquals(HermesJson.parseToJsonElement("""[{"path":"/img/1.png","mime":"image/png"}]"""), g.params("prompt.submit")["attachments"])
    }

    @Test
    fun aFileRefusedForAMissingSubscriptionIsSentAgainOnceAndASecondRefusalIsTheCallersToShow() = runBlocking {
        val w = gateway()
        val g = Gateway { method, _ ->
            when (method) {
                "file.attach" -> throw RpcException(4003, "permission_denied")
                "session.resume" -> obj("""{"session_id":"$SID","revision":2,"execution_generation":2}""")
                else -> null
            }
        }
        val file = obj("""{"session_id":"$SID","data_url":"data:text/plain;base64,aGk=","name":"a.txt"}""")
        try {
            w.request("file.attach", file, 1000, g.send)
            fail("expected the refusal")
        } catch (e: RpcException) {
            assertEquals("permission_denied", e.message)
        }
        assertEquals(listOf("file.attach", "session.resume", "file.attach"), g.methods())
        assertEquals(listOf(file, file), g.all("file.attach"))
    }

    // ---- a deferred model pick held for confirmation (mc:deferred-pick-outcome-ignored) ---------------------------

    @Test
    fun theTokenOfADeferredPickHeldForConfirmationIsSentWithItsConfirmedResend() = runBlocking {
        val w = gateway()
        viewed(w, revision = 1, generation = 1)
        val held = event(
            "session.updated",
            """{"session_id":"$SID","operation":"model","status":"confirmation_required","confirm":"tok-9","confirm_message":"Expensive.","payload":{"model":"big","provider":"p"},"committed_model":"small"}""",
        )
        // The chat still gets the update as it came.
        assertEquals(listOf<Frame>(held), w.inbound(held))
        val g = Gateway { method, _ ->
            if (method == "session.mutate") obj("""{"session_id":"$SID","operation":"model","revision":2,"model":"big","provider":"p"}""") else null
        }
        w.request("config.set", obj("""{"session_id":"$SID","key":"model","value":"big --provider p --session","confirm_expensive_model":true}"""), 1000, g.send)
        assertEquals(obj("""{"model":"big","provider":"p","confirm":"tok-9"}"""), g.params("session.mutate")["payload"])
    }

    @Test
    fun aRefusedDeferredPickOrAnotherPickGetsNoTokenFromAnUpdate() = runBlocking {
        val w = gateway()
        viewed(w, revision = 1, generation = 1)
        w.inbound(event("session.updated", """{"session_id":"$SID","operation":"model","status":"refused","reason":"no credentials","target_model":"big","model":"small","confirm":"tok-x","payload":{"model":"big","provider":"p"}}"""))
        w.inbound(event("session.updated", """{"session_id":"$SID","operation":"model","status":"confirmation_required","confirm":"tok-9","payload":{"model":"huge","provider":"p"}}"""))
        val g = Gateway()
        w.request("config.set", obj("""{"session_id":"$SID","key":"model","value":"big --provider p --session","confirm_expensive_model":true}"""), 1000, g.send)
        assertNull(g.params("session.mutate")["payload"]!!.jsonObject["confirm"])
    }

    private companion object {
        const val SID = "local-0a1b2c"
        const val OTHER = "local-9f8e7d"
        val EMPTY = JsonObject(emptyMap())

        fun obj(s: String) = HermesJson.parseToJsonElement(s).jsonObject
    }
}
