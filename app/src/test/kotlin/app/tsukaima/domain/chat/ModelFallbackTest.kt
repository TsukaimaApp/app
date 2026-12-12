package app.tsukaima.domain.chat

import kotlinx.serialization.json.jsonObject
import app.tsukaima.data.api.HermesJson
import app.tsukaima.data.gateway.Frame
import app.tsukaima.domain.Row
import app.tsukaima.domain.assertCovers
import app.tsukaima.domain.assertTable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the transition table in [ModelFallback]'s KDoc, and the reducer's use of it (sm-b50). */
class ModelFallbackTest {
    private val own = "no-such-model-tsukaima-probe"
    private val other = "deepseek-v4.1-flash-1017"

    private val primary = ModelFallbackState.Primary
    private val serving = ModelFallbackState.FallbackServing

    private val fellBack = ModelFallbackEvent.FellBack
    private val restored = ModelFallbackEvent.PrimaryRestored
    private val chosen = ModelFallbackEvent.ModelChosen
    private val rebound = ModelFallbackEvent.Rebound
    private val byOwn = ModelFallbackEvent.TurnServed(own, own)
    private val byOther = ModelFallbackEvent.TurnServed(other, own)
    private val ownUnknown = ModelFallbackEvent.TurnServed(own, null)
    private val blank = ModelFallbackEvent.TurnServed(" ", own)
    private val unnamed = ModelFallbackEvent.TurnServed(null, own)

    /** Exhaustive, so a new state does not compile until it has rows. */
    private fun kind(s: ModelFallbackState): String = when (s) {
        ModelFallbackState.Primary -> "Primary"
        ModelFallbackState.FallbackServing -> "FallbackServing"
    }

    private fun eventKind(e: ModelFallbackEvent): String = when (e) {
        ModelFallbackEvent.FellBack -> "FellBack"
        ModelFallbackEvent.PrimaryRestored -> "PrimaryRestored"
        ModelFallbackEvent.ModelChosen -> "ModelChosen"
        ModelFallbackEvent.Rebound -> "Rebound"
        is ModelFallbackEvent.TurnServed -> "TurnServed"
    }

    private val rows: List<Row<ModelFallbackState, ModelFallbackEvent, Nothing>> = listOf(
        Row(primary, fellBack, serving),
        Row(serving, restored, primary),
        Row(serving, chosen, primary),
        Row(serving, rebound, primary),
        Row(serving, byOwn, primary),
        // Refused (already there).
        Row(serving, fellBack, serving),
        Row(primary, restored, primary),
        Row(primary, chosen, primary),
        Row(primary, rebound, primary),
        // Refused: a turn never sets the mark, and clears it only when both names are known and equal.
        Row(primary, byOwn, primary),
        Row(primary, byOther, primary),
        Row(serving, byOther, serving),
        Row(serving, ownUnknown, serving),
        Row(serving, blank, serving),
        Row(serving, unnamed, serving),
    )

    @Test
    fun theTransitionTableHolds() {
        assertTable(ModelFallback::next, rows)
    }

    @Test
    fun everyStateAndEventPairHasARow() {
        assertCovers(
            states = listOf(primary, serving),
            events = listOf(fellBack, restored, chosen, rebound, byOwn),
            rows = rows,
            stateKind = ::kind,
            eventKind = ::eventKind,
        )
    }

    // ---- through the reducer -------------------------------------------------------------------

    private val sid = "d4fb0dea"
    private val flair: () -> String = { "flair" }

    private fun ev(type: String, payload: String, seq: Long) =
        Frame.Event(type, sid, seq, HermesJson.parseToJsonElement(payload).jsonObject)

    private fun ChatState.feed(vararg frames: Frame): ChatState =
        frames.fold(this) { s, f -> ChatReducer.reduce(s, f, flair) }

    private val fallbackLine =
        "⚠️ Model fallback: $own via custom unavailable (model not found); using $other via custom."

    private fun fellBack(model: String?): ChatState =
        ChatState(liveSessionId = sid, model = model)
            .feed(ev("status.update", """{"kind":"lifecycle","text":"$fallbackLine"}""", 1))

    private fun complete(servedBy: String, seq: Long) =
        ev("message.complete", """{"text":"pong","status":"complete","usage":{"model":"$servedBy"}}""", seq)

    private fun info(model: String, seq: Long) = ev("session.info", """{"model":"$model"}""", seq)

    @Test
    fun aTurnServedByTheOwnModelEndsTheFallbackAndTheNextSessionInfoModelIsAdopted() {
        val s = fellBack(own).feed(complete(own, 2))

        assertFalse(s.fallback)
        assertEquals(own, s.model)
        assertEquals("gpt-5.6-luna", s.feed(info("gpt-5.6-luna", 3)).model)
    }

    @Test
    fun aTurnServedByTheFallbackModelKeepsTheMarkAndTheOwnModel() {
        val s = fellBack(own).feed(complete(other, 2), info(other, 3))

        assertTrue(s.fallback)
        assertEquals(own, s.model)
        assertEquals(other, (s.items.last { it is ChatItem.AssistantMessage } as ChatItem.AssistantMessage).model)
    }

    @Test
    fun aTurnEndWithTheOwnModelUnknownKeepsTheMark() {
        val s = fellBack(null).feed(complete(own, 2))

        assertTrue(s.fallback)
    }

    @Test
    fun aReplayedTurnEndAtOrBelowTheWatermarkDoesNotEndTheFallback() {
        val s = fellBack(own).copy(lastSeq = 5).feed(complete(own, 5))

        assertTrue(s.fallback)
    }

    @Test
    fun aQueuedAdmissionsSettlementDoesNotEndTheFallback() {
        val s = fellBack(own).feed(
            ev("message.complete", """{"text":"","admission_id":"adm-2","outcome":"cancelled","usage":{"model":"$own"}}""", 2),
        )

        assertTrue(s.fallback)
    }
}
