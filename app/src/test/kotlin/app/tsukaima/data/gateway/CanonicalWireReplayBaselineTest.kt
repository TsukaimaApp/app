package app.tsukaima.data.gateway

import app.tsukaima.data.api.HermesJson
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/**
 * The reconnect replay (`session.events.since`) and the edit's post-rewind submit on Hermes 1.0's gateway wire, as
 * [CanonicalWire] handles them today, which the fixes for replayed prompt frames (T10) and for a timeout during the
 * post-rewind submit (T5) must leave as they are:
 *
 * - A replay names the stream epoch of the seqs the chat holds (taken from the last create or resume of that session,
 *   once), is sent with the caller's deadline, and its result comes back to the chat as the gateway sent it: the
 *   deltas, tool frames and turn end it replays, `latest_seq`, `truncated`, `snapshot_required`.
 * - A replay of a session this wire never opened, or one the caller already named an epoch for, goes out as given.
 * - A live non-prompt event passes [CanonicalWire.inbound] as the very same frame; a prompt event becomes the same
 *   server request (`prompt-<id>`) each time it is seen; a settlement of a prompt this socket never held becomes a
 *   withdrawal of that id, and that prompt can no longer be answered.
 * - An edit whose rewind committed and whose submit then failed in any way the send reports (a dropped socket, a
 *   timed-out call, a refusal) is a [RewoundThenFailed] carrying that failure; a rewind that failed sends no submit and
 *   its failure is passed on unchanged; images staged before the failed edit ride on the next plain send.
 *
 * Deliberately not pinned, because they are what T10 and T5 change: what a replay result does with the
 * `approval.request` / `*.settled` frames inside it (T10), and what an edit gets when [GatewayClient.request]'s own
 * outer deadline, rather than the send, ends the post-rewind submit (T5: today a plain timeout [IOException]).
 */
class CanonicalWireReplayBaselineTest {

    /** Answers each call from [script] (null: `{}`); keeps what was sent with its deadline, `runtime.describe` aside. */
    private class Gateway(private val script: (String, JsonObject) -> JsonObject? = { _, _ -> null }) {
        val sent = mutableListOf<Triple<String, JsonObject, Long>>()
        val send: RawSend = { method, params, timeoutMs ->
            if (method == "runtime.describe") EMPTY
            else {
                sent += Triple(method, params, timeoutMs)
                script(method, params) ?: EMPTY
            }
        }

        fun params(method: String) = sent.last { it.first == method }.second
        fun methods() = sent.map { it.first }
    }

    private var ids = 0

    private fun gateway() = CanonicalWire("0.16.0") { "id-${++ids}" }.also { it.onReady(obj("""{"session_authority":true}""")) }

    private fun event(type: String, payload: String, seq: Long = 1, generation: Long? = null, sid: String = SID) =
        Frame.Event(type, sid, seq, obj(payload), generation)

    private fun snapshot(epoch: String, sid: String = SID) =
        obj("""{"session_id":"$sid","replay_epoch":"$epoch","last_sequence":12,"revision":3,"execution_generation":2,"messages":[]}""")

    private suspend fun resume(w: CanonicalWire, epoch: String, sid: String = SID) {
        w.request("session.resume", obj("""{"session_id":"$sid"}"""), 1000, Gateway { _, _ -> snapshot(epoch, sid) }.send)
    }

    private fun JsonObject.str(key: String) = this[key]?.jsonPrimitive?.content

    // ---- the replay -----------------------------------------------------------------------------------------------

    @Test
    fun aReplayResultComesBackToTheChatExactlyAsTheGatewaySentIt() = runBlocking {
        val w = gateway()
        resume(w, "e1")
        val replay = obj(
            """{"events":[
                {"type":"message.delta","session_id":"$SID","seq":13,"payload":{"text":"lo"}},
                {"type":"tool.complete","session_id":"$SID","seq":14,"payload":{"tool_id":"t1"}},
                {"type":"message.complete","session_id":"$SID","seq":15,"payload":{"text":"hello"}}
            ],"latest_seq":15,"last_sequence":15,"replay_epoch":"e1","truncated":false,"snapshot_required":false,"count":3}""",
        )
        val g = Gateway { method, _ -> if (method == "session.events.since") replay else null }
        val result = w.request("session.events.since", obj("""{"session_id":"$SID","last_seen":12}"""), 7_000, g.send)
        assertEquals(replay, result)
        assertEquals(listOf("session.events.since"), g.methods())
        assertEquals("sent with the caller's deadline", 7_000L, g.sent.single().third)
        assertEquals(obj("""{"session_id":"$SID","last_seen":12,"replay_epoch":"e1"}"""), g.params("session.events.since"))
    }

    @Test
    fun aSnapshotRequiredReplayIsHandedBackForTheChatToRebuildFrom() = runBlocking {
        // As recorded on Hermes 1.0.0: a watermark the ring no longer holds.
        val w = gateway()
        resume(w, "e1")
        val truncated = obj(
            """{"events":[],"latest_seq":12,"last_sequence":12,"epoch":"e1","replay_epoch":"e1","truncated":true,"snapshot_required":true,"count":0,"open_requests":[]}""",
        )
        val result = w.request("session.events.since", obj("""{"session_id":"$SID","last_seen":10}"""), 1000, Gateway { _, _ -> truncated }.send)
        assertEquals(truncated, result)
    }

    @Test
    fun theReplayTakesTheEpochSoASecondReplayWithoutAResumeNamesNone() = runBlocking {
        val w = gateway()
        resume(w, "e1")
        val g = Gateway()
        val since = obj("""{"session_id":"$SID","last_seen":12}""")
        w.request("session.events.since", since, 1000, g.send)
        assertEquals("e1", g.params("session.events.since").str("replay_epoch"))
        w.request("session.events.since", since, 1000, g.send)
        assertEquals(since, g.params("session.events.since"))
        // The next resume gives the next replay its epoch again.
        resume(w, "e1")
        w.request("session.events.since", since, 1000, g.send)
        assertEquals("e1", g.params("session.events.since").str("replay_epoch"))
    }

    @Test
    fun eachSessionsReplayNamesItsOwnEpoch() = runBlocking {
        val w = gateway()
        resume(w, "ea", sid = "s-a")
        resume(w, "eb", sid = "s-b")
        val g = Gateway()
        w.request("session.events.since", obj("""{"session_id":"s-b","last_seen":4}"""), 1000, g.send)
        assertEquals("eb", g.params("session.events.since").str("replay_epoch"))
        w.request("session.events.since", obj("""{"session_id":"s-a","last_seen":9}"""), 1000, g.send)
        assertEquals("ea", g.params("session.events.since").str("replay_epoch"))
    }

    @Test
    fun aReplayOfASessionThisWireNeverOpenedOrOneNamingItsOwnEpochGoesOutAsGiven() = runBlocking {
        val w = gateway()
        val g = Gateway()
        val unknown = obj("""{"session_id":"never-opened","last_seen":3}""")
        w.request("session.events.since", unknown, 1000, g.send)
        assertEquals(unknown, g.params("session.events.since"))
        resume(w, "e1")
        val own = obj("""{"session_id":"$SID","last_seen":12,"replay_epoch":"mine"}""")
        w.request("session.events.since", own, 1000, g.send)
        assertEquals(own, g.params("session.events.since"))
    }

    // ---- frames that a replay may carry, as inbound handles them live ---------------------------------------------

    @Test
    fun aNonPromptEventPassesInboundAsTheVerySameFrame() {
        val w = gateway()
        for (e in listOf(
            event("message.delta", """{"text":"lo"}""", seq = 13, generation = 2),
            event("tool.complete", """{"tool_id":"t1"}""", seq = 14, generation = 2),
            event("message.complete", """{"text":"hello"}""", seq = 15, generation = 2),
        )) {
            val out = w.inbound(e)
            assertEquals(1, out.size)
            assertSame(e, out.single())
        }
    }

    @Test
    fun aPromptEventSeenTwiceBecomesTheSameServerRequestBothTimes() {
        val w = gateway()
        val request = event(
            "approval.request",
            """{"prompt_id":"a1","command":"rm x","description":"delete","choices":["once","deny"]}""",
            seq = 20, generation = 4,
        )
        val first = w.inbound(request).single() as Frame.ServerRequest
        val again = w.inbound(request).single() as Frame.ServerRequest
        assertEquals(first, again)
        assertEquals("prompt-a1", first.id)
        assertEquals("approval", first.method)
        assertEquals(SID, first.params.str("session_id"))
        assertEquals("a1", first.params.str("request_id"))
        assertEquals("rm x", first.params.str("command"))
        assertEquals(2, first.params["choices"]!!.jsonArray.size)
        // Answered once, under the generation the event named.
        val (method, params) = w.answer("prompt-a1", obj("""{"choice":"once"}"""))!!
        assertEquals("approval.respond", method)
        assertEquals(obj("""{"session_id":"$SID","execution_generation":4,"prompt_id":"a1","choice":"once"}"""), params)
    }

    @Test
    fun aSettlementOfAPromptThisSocketNeverHeldWithdrawsItsIdAndItCanNoLongerBeAnswered() {
        val w = gateway()
        val out = w.inbound(event("approval.settled", """{"prompt_id":"gone"}""", seq = 21)).single() as Frame.Event
        assertEquals("request.cancel", out.type)
        assertEquals(SID, out.sessionId)
        assertEquals(21L, out.seq)
        assertEquals(obj("""{"id":"prompt-gone","method":"approval","reason":"resolved"}"""), out.payload)
        assertEquals("", w.answer("prompt-gone", obj("""{"choice":"once"}"""))!!.first)
        // A clarify one names its own kind.
        val clarify = w.inbound(event("clarify.settled", """{"prompt_id":"q1"}""", seq = 22)).single() as Frame.Event
        assertEquals("clarify", clarify.payload.str("method"))
    }

    // ---- the edit's submit after its rewind -----------------------------------------------------------------------

    /** An edit of row 412 on a session whose fences an event named; [submit] answers or fails the `prompt.submit`. */
    private suspend fun edit(w: CanonicalWire, submit: () -> JsonObject): Gateway {
        val g = Gateway { method, _ ->
            when (method) {
                "session.mutate" -> obj("""{"session_id":"$SID","revision":9}""")
                "prompt.submit" -> submit()
                else -> null
            }
        }
        w.request("prompt.submit", obj("""{"session_id":"$SID","text":"again","truncate_before_row_id":412,"confirm_truncate":true}"""), 1000, g.send)
        return g
    }

    private fun viewed(w: CanonicalWire) {
        w.inbound(event("session.info", """{"revision":8,"execution_generation":6}"""))
    }

    @Test
    fun aSubmitThatTimedOutOrWasRefusedAfterTheRewindCommittedIsRewoundThenFailedCarryingThatFailure() = runBlocking {
        for (failure in listOf(
            IOException("gateway request 'prompt.submit' timed out after 1000ms"),
            RpcException(4009, "queue_full"),
            GatewayClosedException(),
        )) {
            val w = gateway()
            viewed(w)
            try {
                edit(w) { throw failure }
                fail("expected RewoundThenFailed for ${failure.message}")
            } catch (e: RewoundThenFailed) {
                assertSame(failure, e.cause)
                assertEquals(failure.message, e.message)
            }
        }
    }

    @Test
    fun aRewindThatTimedOutSendsNoSubmitAndItsFailureIsPassedOnUnchanged() = runBlocking {
        val w = gateway()
        viewed(w)
        val timedOut = IOException("gateway request 'session.mutate' timed out after 1000ms")
        val g = Gateway { method, _ -> if (method == "session.mutate") throw timedOut else null }
        try {
            w.request("prompt.submit", obj("""{"session_id":"$SID","text":"again","truncate_before_row_id":412}"""), 1000, g.send)
            fail("expected the timeout")
        } catch (e: IOException) {
            assertSame(timedOut, e)
            assertFalse(e is RewoundThenFailed)
        }
        assertEquals(listOf("session.mutate"), g.methods())
    }

    @Test
    fun imagesStagedBeforeAFailedEditRideOnTheNextPlainSend() = runBlocking {
        val w = gateway()
        viewed(w)
        w.request(
            "image.attach_bytes", obj("""{"session_id":"$SID","content_base64":"AAAA","filename":"a.png"}"""), 1000,
            Gateway { _, _ -> obj("""{"path":"/tmp/a.png","mime":"image/png"}""") }.send,
        )
        try {
            edit(w) { throw GatewayClosedException() }
            fail("expected RewoundThenFailed")
        } catch (e: RewoundThenFailed) {
            // expected
        }
        val g = Gateway()
        w.request("prompt.submit", obj("""{"session_id":"$SID","text":"again"}"""), 1000, g.send)
        val sent = g.params("prompt.submit")
        assertEquals(listOf("prompt.submit"), g.methods())
        assertEquals(HermesJson.parseToJsonElement("""[{"path":"/tmp/a.png","mime":"image/png"}]"""), sent["attachments"])
        assertNull(sent["truncate_before_row_id"])
    }

    private companion object {
        const val SID = "local-s1"
        val EMPTY = JsonObject(emptyMap())
        fun obj(s: String) = HermesJson.parseToJsonElement(s).jsonObject
    }
}
