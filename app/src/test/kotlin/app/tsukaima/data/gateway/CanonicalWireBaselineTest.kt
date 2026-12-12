package app.tsukaima.data.gateway

import app.tsukaima.data.api.HermesJson
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/**
 * The parts of [CanonicalWire] that a fix to its prompt and image bookkeeping must leave as they are:
 *
 * - On the old wire (no `session_authority` in `gateway.ready`) answers and submits go out exactly as the chat built
 *   them: no server request is turned into a gateway call, no image is listed, no truncation key is dropped.
 * - A prompt this client answered is answered once: once it is settled, a second answer sends nothing.
 * - A prompt settled by someone else is withdrawn, and an answer to it afterwards sends nothing.
 * - Images uploaded with `image.attach_bytes` are listed on the next `prompt.submit` of their session, and dropped
 *   from the list only once that submit went through.
 *
 * Deliberately not pinned here, because they are known defects a fix is expected to change: what `onReady` does with
 * staged images, what an answer to a prompt this socket never saw returns, whether answers carry the session's
 * `profile`, and which page of `session.transcript` a branch reads.
 */
class CanonicalWireBaselineTest {

    /** Records every call but `runtime.describe`; uploads get `/img/<n>.png`; submits can fail or run a hook first. */
    private class Gateway {
        val sent = mutableListOf<Pair<String, JsonObject>>()
        var describes = 0
        private var uploads = 0

        /** How many of the next `prompt.submit` calls fail as a dropped socket would. */
        var failingSubmits = 0

        /** Runs once, inside the next `prompt.submit` call, before it answers. */
        var duringSubmit: (suspend () -> Unit)? = null

        val send: RawSend = { method, params, _ ->
            if (method == "runtime.describe") {
                describes++
                EMPTY
            } else {
                sent += method to params
                when (method) {
                    "image.attach_bytes" -> obj("""{"attached":true,"path":"/img/${++uploads}.png","mime":"image/png","count":1}""")
                    "prompt.submit" -> {
                        duringSubmit?.also { duringSubmit = null }?.invoke()
                        if (failingSubmits > 0) {
                            failingSubmits--
                            throw IOException("socket closed")
                        }
                        obj("""{"status":"queued"}""")
                    }
                    else -> EMPTY
                }
            }
        }

        fun last(method: String): JsonObject = sent.last { it.first == method }.second
        fun count(method: String) = sent.count { it.first == method }
    }

    private fun newWire(ready: String?) = CanonicalWire("0.16.0") { "id" }.also { w -> ready?.let { w.onReady(obj(it)) } }

    private fun legacy() = newWire("""{"replay_epoch":"e","skin":{}}""")
    private fun gateway() = newWire("""{"session_authority":true}""")

    private fun upload(sid: String) = obj("""{"session_id":"$sid","content_base64":"aGk=","filename":"a.png"}""")
    private fun submit(sid: String, text: String) = obj("""{"session_id":"$sid","text":"$text"}""")
    private fun attachments(vararg paths: String) =
        HermesJson.parseToJsonElement(paths.joinToString(",", "[", "]") { """{"path":"$it","mime":"image/png"}""" })

    private fun event(type: String, payload: String, generation: Long? = null, sid: String = SID) =
        Frame.Event(type, sid, 1, obj(payload), generation)

    private fun JsonObject.str(key: String) = this[key]?.jsonPrimitive?.content

    // ---- the old wire ---------------------------------------------------------------------------------------------

    @Test
    fun onTheOldWireASubmitAndItsUploadsGoOutExactlyAsTheChatBuiltThem() = runBlocking {
        val w = legacy()
        val g = Gateway()
        w.request("image.attach_bytes", upload(SID), 1000, g.send)
        val edit = obj("""{"session_id":"$SID","text":"again","truncate_before_row_id":412,"confirm_truncate":true}""")
        val receipt = w.request("prompt.submit", edit, 1000, g.send)
        assertFalse(w.active)
        // No image listed, no submission id added, no truncation key moved into a rewind, no runtime.describe asked.
        assertEquals(listOf("image.attach_bytes" to upload(SID), "prompt.submit" to edit), g.sent)
        assertEquals(0, g.describes)
        assertEquals(obj("""{"status":"queued"}"""), receipt)
        // The next message lists nothing either: the old server keeps its own queue of uploads.
        w.request("prompt.submit", submit(SID, "next"), 1000, g.send)
        assertEquals(submit(SID, "next"), g.last("prompt.submit"))
    }

    @Test
    fun onTheOldWireAPromptEventStaysAnEventAndItsAnswerIsThePlainResponseFrame() {
        val w = legacy()
        val request = event("approval.request", """{"prompt_id":"a1","command":"rm x"}""", generation = 4)
        val settled = event("approval.settled", """{"prompt_id":"a1"}""", generation = 4)
        assertEquals(listOf<Frame>(request), w.inbound(request))
        assertEquals(listOf<Frame>(settled), w.inbound(settled))
        // Null: the caller answers with a JSON-RPC result frame, as it always did.
        assertNull(w.answer("prompt-a1", obj("""{"choice":"once"}""")))
        assertNull(w.answer("srq-1", obj("""{"choice":"once"}""")))
        assertFalse(w.owns("prompt-a1"))
    }

    @Test
    fun aWireThatHasNotSeenGatewayReadyYetIsTheOldWire() = runBlocking {
        val w = newWire(null)
        val g = Gateway()
        assertFalse(w.active)
        assertNull(w.answer("prompt-a1", obj("""{"choice":"once"}""")))
        w.request("prompt.submit", submit(SID, "hi"), 1000, g.send)
        assertEquals(listOf("prompt.submit" to submit(SID, "hi")), g.sent)
    }

    // ---- prompts on the gateway wire ------------------------------------------------------------------------------

    @Test
    fun anApprovalThisClientAnsweredIsAnsweredOnceAndAnAnswerAfterItSettledSendsNothing() {
        val w = gateway()
        val shown = w.inbound(event("approval.request", """{"prompt_id":"a1","command":"rm x","choices":["once","deny"]}""", generation = 4))
            .single() as Frame.ServerRequest
        val (method, params) = w.answer(shown.id, obj("""{"choice":"once"}"""))!!
        assertEquals("approval.respond", method)
        assertEquals(SID, params.str("session_id"))
        assertEquals("a1", params.str("prompt_id"))
        assertEquals("once", params.str("choice"))
        assertEquals(4L, params["execution_generation"]!!.jsonPrimitive.long)
        // Its settlement is this client's own answer coming back: no withdrawal is shown.
        assertEquals(emptyList<Frame>(), w.inbound(event("approval.settled", """{"prompt_id":"a1"}""", generation = 4)))
        // A second tap (the notification's button after the card's) sends nothing.
        assertEquals(NOTHING, w.answer(shown.id, obj("""{"choice":"deny"}""")))
    }

    @Test
    fun aClarifyThisClientAnsweredIsAnsweredOnceAndAnAnswerAfterItSettledSendsNothing() {
        val w = gateway()
        val shown = w.inbound(event("clarify.request", """{"prompt_id":"q1","question":"Tea or coffee?","choices":["tea","coffee"]}""", generation = 2))
            .single() as Frame.ServerRequest
        val (method, params) = w.answer(shown.id, obj("""{"answers":{"q1":"tea"}}"""))!!
        assertEquals("clarify.respond", method)
        assertEquals("q1", params.str("prompt_id"))
        assertEquals("tea", params.str("answer"))
        assertEquals(2L, params["execution_generation"]!!.jsonPrimitive.long)
        assertEquals(emptyList<Frame>(), w.inbound(event("clarify.settled", """{"prompt_id":"q1"}""", generation = 2)))
        assertEquals(NOTHING, w.answer(shown.id, obj("""{"answers":{"q1":"coffee"}}""")))
    }

    @Test
    fun aPromptSettledBySomeoneElseIsWithdrawnAndAnAnswerToItAfterwardsSendsNothing() {
        val w = gateway()
        w.inbound(event("approval.request", """{"prompt_id":"a2","command":"ls"}""", generation = 3))
        w.inbound(event("clarify.request", """{"prompt_id":"q2","question":"Which?"}""", generation = 3))

        val approvalGone = w.inbound(event("approval.settled", """{"prompt_id":"a2"}""", generation = 3)).single() as Frame.Event
        assertEquals("request.cancel", approvalGone.type)
        assertEquals("prompt-a2", approvalGone.payload.str("id"))
        assertEquals("approval", approvalGone.payload.str("method"))
        val clarifyGone = w.inbound(event("clarify.settled", """{"prompt_id":"q2"}""", generation = 3)).single() as Frame.Event
        assertEquals("prompt-q2", clarifyGone.payload.str("id"))
        assertEquals("clarify", clarifyGone.payload.str("method"))

        // The card was tapped just as it went away: the no-op, never a call the gateway would refuse.
        assertEquals(NOTHING, w.answer("prompt-a2", obj("""{"choice":"once"}""")))
        assertEquals(NOTHING, w.answer("prompt-q2", obj("""{"answers":{"q2":"x"}}""")))
    }

    @Test
    fun onTheGatewayWireAServerRequestThatIsNotAPromptIsStillThePlainResponseFrame() {
        val w = gateway()
        assertNull(w.answer("srq-1", obj("""{"choice":"once"}""")))
        assertFalse(w.owns("srq-1"))
    }

    // ---- staged images on the gateway wire ------------------------------------------------------------------------

    @Test
    fun uploadedImagesAreListedOnTheNextSubmitAndClearedOnceItWentThrough() = runBlocking {
        val w = gateway()
        val g = Gateway()
        w.request("image.attach_bytes", upload(SID), 1000, g.send)
        w.request("image.attach_bytes", upload(SID), 1000, g.send)
        w.request("prompt.submit", submit(SID, "look"), 1000, g.send)
        assertEquals(attachments("/img/1.png", "/img/2.png"), g.last("prompt.submit")["attachments"])
        assertEquals("look", g.last("prompt.submit").str("text"))
        w.request("prompt.submit", submit(SID, "and now?"), 1000, g.send)
        assertNull(g.last("prompt.submit")["attachments"])
    }

    @Test
    fun aSubmitThatFailedKeepsItsImagesForTheRetry() = runBlocking {
        val w = gateway()
        val g = Gateway().apply { failingSubmits = 1 }
        w.request("image.attach_bytes", upload(SID), 1000, g.send)
        try {
            w.request("prompt.submit", submit(SID, "look"), 1000, g.send)
            fail("expected the submit to fail")
        } catch (e: IOException) {
            assertEquals("socket closed", e.message)
        }
        assertEquals(attachments("/img/1.png"), g.last("prompt.submit")["attachments"])
        // Retry on the same socket: the image goes with it, and only then is it cleared.
        w.request("prompt.submit", submit(SID, "look"), 1000, g.send)
        assertEquals(attachments("/img/1.png"), g.last("prompt.submit")["attachments"])
        w.request("prompt.submit", submit(SID, "next"), 1000, g.send)
        assertNull(g.last("prompt.submit")["attachments"])
        assertEquals(3, g.count("prompt.submit"))
    }

    @Test
    fun anImageUploadedWhileASubmitRanWaitsForTheNextMessage() = runBlocking {
        val w = gateway()
        val g = Gateway()
        g.duringSubmit = { w.request("image.attach_bytes", upload(SID), 1000, g.send) }
        w.request("image.attach_bytes", upload(SID), 1000, g.send)
        w.request("prompt.submit", submit(SID, "first"), 1000, g.send)
        assertEquals(attachments("/img/1.png"), g.last("prompt.submit")["attachments"])
        w.request("prompt.submit", submit(SID, "second"), 1000, g.send)
        assertEquals(attachments("/img/2.png"), g.last("prompt.submit")["attachments"])
    }

    @Test
    fun anImageIsListedOnlyOnASubmitOfTheSessionItWasUploadedTo() = runBlocking {
        val w = gateway()
        val g = Gateway()
        w.request("image.attach_bytes", upload(SID), 1000, g.send)
        w.request("prompt.submit", submit("other", "elsewhere"), 1000, g.send)
        assertNull(g.last("prompt.submit")["attachments"])
        w.request("prompt.submit", submit(SID, "here"), 1000, g.send)
        assertEquals(attachments("/img/1.png"), g.last("prompt.submit")["attachments"])
    }

    @Test
    fun attachmentsTheCallerListedItselfAreSentAsGiven() = runBlocking {
        val w = gateway()
        val g = Gateway()
        w.request("image.attach_bytes", upload(SID), 1000, g.send)
        val own = attachments("/img/mine.png")
        w.request("prompt.submit", JsonObject(submit(SID, "look") + ("attachments" to own)), 1000, g.send)
        assertEquals(own, g.last("prompt.submit")["attachments"])
    }

    private companion object {
        const val SID = "local-0a1b2c"
        val EMPTY = JsonObject(emptyMap())

        /** What [CanonicalWire.answer] returns for a prompt that is gone: an empty method, nothing to send. */
        val NOTHING = "" to EMPTY

        fun obj(s: String) = HermesJson.parseToJsonElement(s).jsonObject
    }
}
