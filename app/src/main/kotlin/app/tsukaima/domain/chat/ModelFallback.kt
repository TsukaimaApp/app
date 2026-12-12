package app.tsukaima.domain.chat

import app.tsukaima.domain.Step

/** Which model serves the session's turns, as far as the phone can tell ([ChatState.fallback] stores it). */
sealed interface ModelFallbackState {
    /** The session's own model ([ChatState.model]) serves it; `session.info` names that model. */
    data object Primary : ModelFallbackState

    /** A fallback model serves it: `session.info` names the fallback, so the session's own model is kept as it was. */
    data object FallbackServing : ModelFallbackState
}

/** What told the phone which model serves the session. */
sealed interface ModelFallbackEvent {
    /** A "Model fallback: …" warning line arrived (`status.update`). */
    data object FellBack : ModelFallbackEvent

    /** A "Primary model restored: …" line arrived (`status.update` kind `lifecycle`). */
    data object PrimaryRestored : ModelFallbackEvent

    /** The user picked a model for the session ([ChatReducer.onModelChosen]). */
    data object ModelChosen : ModelFallbackEvent

    /** The chat was bound to a new live session id ([ChatReducer.onSessionBound]): a new agent with no fallback. */
    data object Rebound : ModelFallbackEvent

    /**
     * A turn ended (`message.complete`) served by [servedBy] (its `usage.model`; null or blank: not named) while the
     * session's own model is [own] (null: not known yet).
     */
    data class TurnServed(val servedBy: String?, val own: String?) : ModelFallbackEvent
}

/**
 * The fallback mark is set by Hermes' "Model fallback" line and cleared by its "Primary model restored" line, by the
 * user's model choice, by a new live session id, and by a turn the session's own model served. Hermes may restore the
 * primary model without the restored line (or the phone may miss it while away); before the last exit the mark then
 * stuck, and every later `session.info` model was ignored (sm-b50). The turn's model counts only when both names are
 * known and equal.
 *
 * State machine: ModelFallback (docs/state-machines.md#modelfallback)
 *
 *     Primary --FellBack--> FallbackServing
 *     FallbackServing --PrimaryRestored--> Primary
 *     FallbackServing --ModelChosen--> Primary
 *     FallbackServing --Rebound--> Primary
 *     FallbackServing --TurnServed(by == own, both named)--> Primary
 *     Refused (already there): FellBack in FallbackServing; PrimaryRestored, ModelChosen and Rebound in Primary.
 *     Refused: TurnServed in Primary (a turn never sets the mark); TurnServed in FallbackServing with the own model
 *       unknown, the serving model blank or not named, or another model than the own one.
 *     Threading: pure, no effects; [ChatReducer] maps [ChatState.fallback] to a state and back in one place.
 */
object ModelFallback {
    fun next(state: ModelFallbackState, event: ModelFallbackEvent): Step<ModelFallbackState, Nothing> = when (event) {
        ModelFallbackEvent.FellBack -> Step(ModelFallbackState.FallbackServing)
        ModelFallbackEvent.PrimaryRestored, ModelFallbackEvent.ModelChosen, ModelFallbackEvent.Rebound ->
            Step(ModelFallbackState.Primary)
        is ModelFallbackEvent.TurnServed ->
            if (state == ModelFallbackState.FallbackServing && event.own != null && !event.servedBy.isNullOrBlank() &&
                event.servedBy == event.own
            ) {
                Step(ModelFallbackState.Primary)
            } else {
                Step(state)
            }
    }
}
