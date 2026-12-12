package app.tsukaima.domain.assist

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What the assistant sheet is doing with the picture of the screen. */
sealed interface ScreenAskState {
    /** No picture: reading the screen is off, none arrived, or the sheet closed. */
    data object None : ScreenAskState

    /** The picture is held on the phone; nothing has been sent. */
    data object Held : ScreenAskState

    /** It went to Hermes: the circled [frame] ([part]) or the whole screen. */
    data class Sent(val part: Boolean, val frame: Frame?) : ScreenAskState

    /** The picture shows nothing (the app under the sheet does not allow screenshots); it is never sent. */
    data object Unreadable : ScreenAskState
}

/** What the sheet must do next with the picture. */
sealed interface ScreenAskEffect {
    /** Send this part now, as its own turn; [interruptRunning] when it corrects a part already sent. */
    data class SendPart(val frame: Frame, val interruptRunning: Boolean) : ScreenAskEffect

    /** Attach the whole screen to what the user is saying. */
    data object AttachWhole : ScreenAskEffect
}

/**
 * The rule for when the picture of the screen leaves the phone: never on the gesture alone. A finished circle sends
 * that part; a spoken turn sent without a circle takes the whole screen with it; after that the picture has gone
 * and only a corrected frame sends again. A blank picture and a closed sheet send nothing.
 *
 * State machine: ScreenAsk (docs/state-machines.md#screenask)
 *
 * Decider form: past-tense methods return the [ScreenAskEffect] to run, null when the event is refused. Conversion to
 * a pure `next(state, event)` is pending (sm-w06). Rows (start rows come from the constructor; `f`, `g` are frames):
 *
 *     (start) --captured = false--> None
 *     (start) --captured, blank--> Unreadable
 *     (start) --captured, not blank--> Held
 *     Held --circled(f)--> Sent(part, f) [SendPart(f, interruptRunning = false)]
 *     Sent(part, f) --circled(g), g != f--> Sent(part, g) [SendPart(g, interruptRunning = true)]
 *     Held --spoke--> Sent(whole) [AttachWhole]
 *     any --closed--> None
 *     Refused: circled(f) in Sent(part, f); circled in Sent(whole); spoke in Sent;
 *       circled and spoke in None and Unreadable.
 *     Threading: unguarded; its holder (AssistScreen in assist/AssistActivity.kt) calls it on the main thread.
 *
 * Pinned by ScreenAskTableTest.
 */
class ScreenAsk(captured: Boolean, blank: Boolean) {
    private val _state = MutableStateFlow<ScreenAskState>(
        when {
            !captured -> ScreenAskState.None
            blank -> ScreenAskState.Unreadable
            else -> ScreenAskState.Held
        },
    )
    val state: StateFlow<ScreenAskState> = _state.asStateFlow()

    /** The user finished a circle, or moved a corner of the frame. */
    fun circled(frame: Frame): ScreenAskEffect? {
        val now = _state.value
        val corrects = now is ScreenAskState.Sent && now.part
        if (now != ScreenAskState.Held && !corrects) return null
        if (now is ScreenAskState.Sent && now.frame == frame) return null
        _state.value = ScreenAskState.Sent(part = true, frame = frame)
        return ScreenAskEffect.SendPart(frame, interruptRunning = corrects)
    }

    /** A spoken turn is being sent (a final utterance, or the live voice's request to Hermes). */
    fun spoke(): ScreenAskEffect? {
        if (_state.value != ScreenAskState.Held) return null
        _state.value = ScreenAskState.Sent(part = false, frame = null)
        return ScreenAskEffect.AttachWhole
    }

    /** The sheet closed: the picture is gone. */
    fun closed() {
        _state.value = ScreenAskState.None
    }
}
