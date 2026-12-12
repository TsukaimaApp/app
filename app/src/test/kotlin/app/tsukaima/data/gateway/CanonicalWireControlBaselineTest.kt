package app.tsukaima.data.gateway

import app.tsukaima.data.api.HermesJson
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The turn-control and session-edit parts of [CanonicalWire] on Hermes 1.0's gateway wire that a fix to its stop,
 * compress, attach and deferred-model handling must leave as they are:
 *
 * - Stop (`session.interrupt`) names the running turn's `execution_generation`, read from a fresh snapshot when no
 *   event named one yet, and answers the chat with `{status: interrupted}` whatever the gateway's receipt says.
 * - Steer names the same generation and hands the gateway's receipt back unchanged.
 * - A rename or a model pick refused for its fence (`revision_conflict`, `stale_generation`) is read again from a
 *   snapshot and sent once more under a new `request_id`; a second refusal is the caller's to show.
 * - `image.attach_bytes` goes out as the chat built it, comes back unchanged, and stages its `{path, mime}` for the
 *   next `prompt.submit` of its own session only.
 * - `session.updated` reaches the chat unchanged, whatever operation it reports, and moves the revision fence up only.
 * - The owner token of a guarded model pick (`confirmation_required`) is sent with the confirmed resend of that same
 *   pick, on every attempt of it, and with no other pick.
 *
 * Deliberately not pinned, because they are known defects a fix is expected to change: what Stop does before the
 * new turn's first event (TC-8), whether a fence-refused compress is sent again (mc:compress-retry-not-idempotent),
 * what an attach refused for a missing subscription does after a reconnect (am:attach-before-resume-after-reconnect),
 * and what a `session.updated` reporting the outcome of a deferred model pick does to the confirm tokens
 * (mc:deferred-pick-outcome-ignored).
 */
class CanonicalWireControlBaselineTest {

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

    /** Gives [w] the fences of a viewed session, as the chat's first `session.info` does. */
    private fun viewed(w: CanonicalWire, revision: Long, generation: Long, sid: String = SID) {
        w.inbound(event("session.info", """{"revision":$revision,"execution_generation":$generation}""", sid = sid))
    }

    private fun JsonObject.str(key: String) = this[key]?.jsonPrimitive?.content
    private fun JsonObject.num(key: String) = this[key]!!.jsonPrimitive.long

    // ---- stop -----------------------------------------------------------------------------------------------------

    @Test
    fun stopNamesTheRunningTurnsGenerationAndAnswersInterruptedWhateverTheReceiptSays() = runBlocking {
        val w = gateway()
        w.inbound(event("message.start", """{"turn_id":"t"}""", generation = 6))
        val g = Gateway { method, _ ->
            if (method == "session.interrupt") obj("""{"session_id":"$SID","state":"interrupting","execution_generation":6}""") else null
        }
        val stopped = w.request("session.interrupt", obj("""{"session_id":"$SID","profile":"work"}"""), 1000, g.send)
        assertEquals(listOf("session.interrupt"), g.methods())
        assertEquals(obj("""{"session_id":"$SID","profile":"work","execution_generation":6}"""), g.params("session.interrupt"))
        assertEquals(obj("""{"status":"interrupted"}"""), stopped)
    }

    @Test
    fun stopOnASessionNoEventNamedATurnOfReadsTheGenerationFromAFreshSnapshotFirst() = runBlocking {
        val w = gateway()
        val g = Gateway { method, _ ->
            if (method == "session.resume") obj("""{"session_id":"$SID","revision":3,"execution_generation":9,"subscription_id":"sub"}""") else null
        }
        val stopped = w.request("session.interrupt", obj("""{"session_id":"$SID"}"""), 1000, g.send)
        assertEquals(listOf("session.resume", "session.interrupt"), g.methods())
        assertEquals(obj("""{"session_id":"$SID","omit_messages":true}"""), g.params("session.resume"))
        assertEquals(9L, g.params("session.interrupt").num("execution_generation"))
        assertEquals("interrupted", stopped.str("status"))
    }

    @Test
    fun stopNamesTheNewestTurnEvenAfterALateFrameOfAnOlderOne() = runBlocking {
        val w = gateway()
        w.inbound(event("message.start", "{}", generation = 8))
        w.inbound(event("tool.complete", "{}", generation = 7))
        w.inbound(event("message.delta", """{"execution_generation":5}"""))
        val g = Gateway()
        w.request("session.interrupt", obj("""{"session_id":"$SID"}"""), 1000, g.send)
        assertEquals(8L, g.params("session.interrupt").num("execution_generation"))
    }

    // ---- steer ----------------------------------------------------------------------------------------------------

    @Test
    fun steerNamesTheRunningTurnAndHandsTheGatewaysReceiptBackUnchanged() = runBlocking {
        val w = gateway()
        w.inbound(event("message.start", "{}", generation = 4))
        val receipt = obj("""{"status":"queued","steer_id":"st-1","position":2,"extra":{"a":[1,2]}}""")
        val g = Gateway { method, _ -> if (method == "session.steer") receipt else null }
        val answer = w.request("session.steer", obj("""{"session_id":"$SID","text":"also this","profile":"work"}"""), 1000, g.send)
        assertEquals(receipt, answer)
        assertEquals(
            obj("""{"session_id":"$SID","text":"also this","profile":"work","execution_generation":4}"""),
            g.params("session.steer"),
        )
    }

    @Test
    fun steerOnASessionNoEventNamedATurnOfReadsTheGenerationFirst() = runBlocking {
        val w = gateway()
        val g = Gateway { method, _ ->
            when (method) {
                "session.resume" -> obj("""{"session_id":"$SID","revision":1,"execution_generation":2}""")
                "session.steer" -> obj("""{"status":"queued"}""")
                else -> null
            }
        }
        val answer = w.request("session.steer", obj("""{"session_id":"$SID","text":"x"}"""), 1000, g.send)
        assertEquals(listOf("session.resume", "session.steer"), g.methods())
        assertEquals(2L, g.params("session.steer").num("execution_generation"))
        assertEquals(obj("""{"status":"queued"}"""), answer)
    }

    // ---- fence refusals -------------------------------------------------------------------------------------------

    @Test
    fun aRenameRefusedForItsRevisionIsReadAgainAndSentOnceMoreUnderANewRequestId() = runBlocking {
        val w = gateway()
        viewed(w, revision = 2, generation = 2)
        var mutations = 0
        val committed = obj("""{"session_id":"$SID","operation":"rename","revision":6,"title":"plan"}""")
        val g = Gateway { method, _ ->
            when (method) {
                "session.mutate" -> if (mutations++ == 0) throw RpcException(4001, "revision_conflict") else committed
                "session.resume" -> obj("""{"session_id":"$SID","revision":5,"execution_generation":3,"subscription_id":"sub"}""")
                else -> null
            }
        }
        val answer = w.request("session.title", obj("""{"session_id":"$SID","title":"plan","profile":"work"}"""), 1000, g.send)
        assertEquals(listOf("session.mutate", "session.resume", "session.mutate"), g.methods())
        assertEquals(obj("""{"session_id":"$SID","omit_messages":true,"profile":"work"}"""), g.params("session.resume"))
        val (first, second) = g.all("session.mutate")
        assertNotEquals(first.str("request_id"), second.str("request_id"))
        assertEquals(2L, first.num("expected_revision"))
        assertEquals(5L, second.num("expected_revision"))
        for (m in listOf(first, second)) {
            assertEquals("rename", m.str("operation"))
            assertEquals(obj("""{"title":"plan"}"""), m["payload"])
            assertEquals("work", m.str("profile"))
            assertNull(m["expected_generation"])
        }
        // The rename's answer is the gateway's receipt as it came.
        assertEquals(committed, answer)
    }

    @Test
    fun aRenameRefusedForItsRevisionTwiceIsTheCallersToShowAfterOneRetry() = runBlocking {
        val w = gateway()
        viewed(w, revision = 2, generation = 2)
        val g = Gateway { method, _ ->
            when (method) {
                "session.mutate" -> throw RpcException(4001, "revision_conflict")
                "session.resume" -> obj("""{"session_id":"$SID","revision":5,"execution_generation":3}""")
                else -> null
            }
        }
        try {
            w.request("session.title", obj("""{"session_id":"$SID","title":"plan"}"""), 1000, g.send)
            fail("expected the refusal")
        } catch (e: RpcException) {
            assertEquals("revision_conflict", e.message)
        }
        assertEquals(listOf("session.mutate", "session.resume", "session.mutate"), g.methods())
    }

    @Test
    fun aModelPickRefusedForItsRevisionIsReadAgainAndSentOnceMoreUnderANewRequestId() = runBlocking {
        val w = gateway()
        viewed(w, revision = 1, generation = 1)
        var mutations = 0
        val g = Gateway { method, _ ->
            when (method) {
                "session.mutate" -> if (mutations++ == 0) throw RpcException(4001, "revision_conflict")
                else obj("""{"session_id":"$SID","operation":"model","revision":4,"execution_generation":4,"model":"m","provider":"p"}""")
                "session.resume" -> obj("""{"session_id":"$SID","revision":3,"execution_generation":4}""")
                else -> null
            }
        }
        val answer = w.request("config.set", obj("""{"session_id":"$SID","key":"model","value":"m --provider p --session"}"""), 1000, g.send)
        assertEquals(listOf("session.mutate", "session.resume", "session.mutate"), g.methods())
        val (first, second) = g.all("session.mutate")
        assertNotEquals(first.str("request_id"), second.str("request_id"))
        assertEquals(1L, first.num("expected_revision"))
        assertEquals(1L, first.num("expected_generation"))
        assertEquals(3L, second.num("expected_revision"))
        assertEquals(4L, second.num("expected_generation"))
        for (m in listOf(first, second)) {
            assertEquals("model", m.str("operation"))
            assertEquals(obj("""{"model":"m","provider":"p"}"""), m["payload"])
        }
        assertEquals("m", answer.str("value"))
        assertEquals("session", answer.str("scope"))
        assertFalse(answer["deferred"]!!.jsonPrimitive.boolean)
        assertFalse(answer["confirm_required"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun aModelPickRefusedForAStaleGenerationIsReadAgainAndSentOnceMore() = runBlocking {
        val w = gateway()
        viewed(w, revision = 1, generation = 1)
        var mutations = 0
        val g = Gateway { method, _ ->
            when (method) {
                "session.mutate" -> if (mutations++ == 0) throw RpcException(4001, "stale_generation")
                else obj("""{"session_id":"$SID","operation":"model","revision":2,"model":"m"}""")
                "session.resume" -> obj("""{"session_id":"$SID","revision":1,"execution_generation":5}""")
                else -> null
            }
        }
        w.request("config.set", obj("""{"session_id":"$SID","key":"model","value":"m --provider p --session"}"""), 1000, g.send)
        assertEquals(listOf("session.mutate", "session.resume", "session.mutate"), g.methods())
        val (first, second) = g.all("session.mutate")
        assertNotEquals(first.str("request_id"), second.str("request_id"))
        assertEquals(5L, second.num("expected_generation"))
    }

    @Test
    fun aDeferredModelPickAnswersDeferredAndNotConfirmRequired() = runBlocking {
        val w = gateway()
        viewed(w, revision = 1, generation = 1)
        val g = Gateway { method, _ ->
            if (method == "session.mutate") obj("""{"session_id":"$SID","operation":"model","status":"deferred","model":"m"}""") else null
        }
        val answer = w.request("config.set", obj("""{"session_id":"$SID","key":"model","value":"m --provider p --session"}"""), 1000, g.send)
        assertEquals("m", answer.str("value"))
        assertTrue(answer["deferred"]!!.jsonPrimitive.boolean)
        assertFalse(answer["confirm_required"]!!.jsonPrimitive.boolean)
    }

    // ---- guarded model picks --------------------------------------------------------------------------------------

    @Test
    fun aGuardedPicksTokenIsSentOnEveryAttemptOfItsConfirmedResendAndThenDropped() = runBlocking {
        val w = gateway()
        viewed(w, revision = 1, generation = 1)
        var mutations = 0
        val g = Gateway { method, _ ->
            when (method) {
                "session.mutate" -> when (mutations++) {
                    0 -> obj("""{"session_id":"$SID","operation":"model","status":"confirmation_required","confirm":"tok-1","confirm_message":"Expensive."}""")
                    1 -> throw RpcException(4001, "revision_conflict")
                    else -> obj("""{"session_id":"$SID","operation":"model","revision":3,"execution_generation":2,"model":"big","provider":"p"}""")
                }
                "session.resume" -> obj("""{"session_id":"$SID","revision":2,"execution_generation":2}""")
                else -> null
            }
        }
        val pick = obj("""{"session_id":"$SID","key":"model","value":"big --provider p --session"}""")
        val confirmed = JsonObject(pick + ("confirm_expensive_model" to JsonPrimitive(true)))
        val first = w.request("config.set", pick, 1000, g.send)
        assertTrue(first["confirm_required"]!!.jsonPrimitive.boolean)
        assertEquals("Expensive.", first.str("confirm_message"))
        assertNull(g.params("session.mutate")["payload"]!!.jsonObject["confirm"])

        val second = w.request("config.set", confirmed, 1000, g.send)
        val resends = g.all("session.mutate").drop(1)
        assertEquals(2, resends.size)
        assertNotEquals(resends[0].str("request_id"), resends[1].str("request_id"))
        for (m in resends) assertEquals(obj("""{"model":"big","provider":"p","confirm":"tok-1"}"""), m["payload"])
        assertFalse(second["confirm_required"]!!.jsonPrimitive.boolean)
        assertEquals("big", second.str("value"))

        // Committed: the token is spent, so a later confirmed resend of the same pick carries none.
        w.request("config.set", confirmed, 1000, g.send)
        assertNull(g.params("session.mutate")["payload"]!!.jsonObject["confirm"])
    }

    @Test
    fun aGuardedPicksTokenIsNotSentWithAnotherPickOrWithAnUnconfirmedResend() = runBlocking {
        val w = gateway()
        viewed(w, revision = 1, generation = 1)
        viewed(w, revision = 1, generation = 1, sid = OTHER)
        var mutations = 0
        val g = Gateway { method, params ->
            if (method != "session.mutate") null
            else if (mutations++ == 0) obj("""{"session_id":"$SID","operation":"model","status":"confirmation_required","confirm":"tok-1"}""")
            else obj("""{"session_id":"${params.str("session_id")}","operation":"model","status":"confirmation_required","confirm":"tok-x"}""")
        }
        w.request("config.set", obj("""{"session_id":"$SID","key":"model","value":"big --provider p --session"}"""), 1000, g.send)
        // Another model, another provider, another session: each confirmed resend names no token of its own.
        for (other in listOf(
            """{"session_id":"$SID","key":"model","value":"huge --provider p --session","confirm_expensive_model":true}""",
            """{"session_id":"$SID","key":"model","value":"big --provider q --session","confirm_expensive_model":true}""",
            """{"session_id":"$OTHER","key":"model","value":"big --provider p --session","confirm_expensive_model":true}""",
        )) {
            w.request("config.set", obj(other), 1000, g.send)
            assertNull(other, g.params("session.mutate")["payload"]!!.jsonObject["confirm"])
        }
        // The same pick sent without the confirmation names none either.
        w.request("config.set", obj("""{"session_id":"$SID","key":"model","value":"big --provider p --session"}"""), 1000, g.send)
        assertNull(g.params("session.mutate")["payload"]!!.jsonObject["confirm"])
    }

    // ---- image uploads --------------------------------------------------------------------------------------------

    @Test
    fun anUploadGoesOutAsBuiltComesBackUnchangedAndIsListedOnTheNextSubmitOfItsSessionOnly() = runBlocking {
        val w = gateway()
        var uploads = 0
        val g = Gateway { method, _ ->
            when (method) {
                "image.attach_bytes" -> obj("""{"attached":true,"path":"/img/${++uploads}.png","mime":"image/png","count":$uploads}""")
                "prompt.submit" -> obj("""{"status":"queued"}""")
                else -> null
            }
        }
        val upload = obj("""{"session_id":"$SID","content_base64":"aGk=","filename":"a.png","profile":"work"}""")
        val answer = w.request("image.attach_bytes", upload, 1000, g.send)
        assertEquals(upload, g.params("image.attach_bytes"))
        assertEquals(obj("""{"attached":true,"path":"/img/1.png","mime":"image/png","count":1}"""), answer)
        w.request("image.attach_bytes", JsonObject(upload + ("filename" to JsonPrimitive("b.png"))), 1000, g.send)
        w.request("image.attach_bytes", obj("""{"session_id":"$OTHER","content_base64":"aGk=","filename":"c.png"}"""), 1000, g.send)

        w.request("prompt.submit", obj("""{"session_id":"$SID","text":"look"}"""), 1000, g.send)
        assertEquals(
            HermesJson.parseToJsonElement("""[{"path":"/img/1.png","mime":"image/png"},{"path":"/img/2.png","mime":"image/png"}]"""),
            g.params("prompt.submit")["attachments"],
        )
        // Sent: the next message of that session lists nothing; the other session's upload still waits for its own.
        w.request("prompt.submit", obj("""{"session_id":"$SID","text":"again"}"""), 1000, g.send)
        assertNull(g.params("prompt.submit")["attachments"])
        w.request("prompt.submit", obj("""{"session_id":"$OTHER","text":"there"}"""), 1000, g.send)
        assertEquals(
            HermesJson.parseToJsonElement("""[{"path":"/img/3.png","mime":"image/png"}]"""),
            g.params("prompt.submit")["attachments"],
        )
    }

    @Test
    fun anUploadWhoseResultNamesNoPathOrNoMimeIsNotListed() = runBlocking {
        val w = gateway()
        var uploads = 0
        val g = Gateway { method, _ ->
            when (method) {
                "image.attach_bytes" -> if (uploads++ == 0) obj("""{"attached":true,"mime":"image/png"}""") else obj("""{"attached":true,"path":"/img/x.png"}""")
                else -> null
            }
        }
        val upload = obj("""{"session_id":"$SID","content_base64":"aGk=","filename":"a.png"}""")
        w.request("image.attach_bytes", upload, 1000, g.send)
        w.request("image.attach_bytes", upload, 1000, g.send)
        w.request("prompt.submit", obj("""{"session_id":"$SID","text":"look"}"""), 1000, g.send)
        assertNull(g.params("prompt.submit")["attachments"])
    }

    @Test
    fun aRefusedUploadIsTheCallersToShowAndStagesNothing() = runBlocking {
        val w = gateway()
        val g = Gateway { method, _ ->
            if (method == "image.attach_bytes") throw RpcException(4003, "image_too_large") else null
        }
        try {
            w.request("image.attach_bytes", obj("""{"session_id":"$SID","content_base64":"aGk=","filename":"a.png"}"""), 1000, g.send)
            fail("expected the refusal")
        } catch (e: RpcException) {
            assertEquals("image_too_large", e.message)
        }
        w.request("prompt.submit", obj("""{"session_id":"$SID","text":"look"}"""), 1000, g.send)
        assertNull(g.params("prompt.submit")["attachments"])
    }

    // ---- session.updated ------------------------------------------------------------------------------------------

    @Test
    fun aSessionUpdatedReachesTheChatUnchangedWhateverOperationItReports() {
        val w = gateway()
        val updates = listOf(
            event("session.updated", """{"session_id":"$SID","operation":"rename","revision":4,"title":"plan"}"""),
            event("session.updated", """{"session_id":"$SID","operation":"archive","revision":5,"archived":true}"""),
            event(
                "session.updated",
                """{"session_id":"$SID","operation":"model","status":"confirmation_required","confirm":"tok-9","confirm_message":"Expensive.","payload":{"model":"big","provider":"p"},"committed_model":"small"}""",
                generation = 3,
            ),
            event("session.updated", """{"session_id":"$SID","operation":"model","status":"refused","reason":"no credentials","target_model":"big","model":"small"}"""),
            event("session.updated", """{"session_id":"$SID","operation":"model","status":"committed","model":"big","revision":6}"""),
        )
        for (update in updates) assertEquals(listOf<Frame>(update), w.inbound(update))
    }

    @Test
    fun aSessionUpdatedMovesTheRevisionFenceUpButNeverDown() = runBlocking {
        val w = gateway()
        viewed(w, revision = 2, generation = 1)
        w.inbound(event("session.updated", """{"session_id":"$SID","operation":"rename","revision":7}"""))
        val g = Gateway()
        w.request("session.title", obj("""{"session_id":"$SID","title":"a"}"""), 1000, g.send)
        assertEquals(7L, g.params("session.mutate").num("expected_revision"))
        // A late update of an older revision does not lower it.
        w.inbound(event("session.updated", """{"session_id":"$SID","operation":"rename","revision":3}"""))
        w.request("session.title", obj("""{"session_id":"$SID","title":"b"}"""), 1000, g.send)
        assertEquals(7L, g.params("session.mutate").num("expected_revision"))
    }

    private companion object {
        const val SID = "local-0a1b2c"
        const val OTHER = "local-9f8e7d"
        val EMPTY = JsonObject(emptyMap())

        fun obj(s: String) = HermesJson.parseToJsonElement(s).jsonObject
    }
}
