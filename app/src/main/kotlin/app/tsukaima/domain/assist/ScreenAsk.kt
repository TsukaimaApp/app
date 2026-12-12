package app.tsukaima.domain.assist

import app.tsukaima.domain.Step

/** What the assistant sheet is doing with the picture of the screen. */
sealed interface ScreenAskState {
    /** No picture: reading the screen is off, none arrived, or the sheet closed. */
    data object None : ScreenAskState

    /** The picture is held on the phone; nothing has been sent. */
    data object Held : ScreenAskState

    /**
     * Handed to the chat to go to Hermes, the circled [frame] ([part]) or the whole screen; Hermes has not accepted it
     * yet. [attempt] is the holder's number for this try, which its outcome must carry.
     */
    data class Sending(val part: Boolean, val frame: Frame?, val attempt: Int) : ScreenAskState

    /** Hermes accepted it (the upload went through): the circled [frame] ([part]) or the whole screen. */
    data class Sent(val part: Boolean, val frame: Frame?) : ScreenAskState

    /** Its upload failed; the picture is still held, and a circle or a spoken turn sends it again. */
    data class Failed(val part: Boolean, val frame: Frame?) : ScreenAskState

    /** The picture shows nothing (the app under the sheet does not allow screenshots); it is never sent. */
    data object Unreadable : ScreenAskState

    /**
     * The screen turned or changed its shape while a picture was there (D9): the picture no longer matches what is
     * under the sheet, so it was dropped. Nothing is circled or sent until the next long press brings a new picture.
     */
    data object Changed : ScreenAskState
}

/** The frame of the circled part while it is being sent, once it was, or after it failed; null otherwise. */
val ScreenAskState.circledFrame: Frame?
    get() = when (this) {
        is ScreenAskState.Sending -> frame.takeIf { part }
        is ScreenAskState.Sent -> frame.takeIf { part }
        is ScreenAskState.Failed -> frame.takeIf { part }
        ScreenAskState.None, ScreenAskState.Held, ScreenAskState.Unreadable, ScreenAskState.Changed -> null
    }

/** What happened to the picture. [attempt] numbers each try; the holder issues them and never reuses one. */
sealed interface ScreenAskEvent {
    /** The user finished a circle, or moved a corner of the frame. */
    data class Circled(val frame: Frame, val attempt: Int) : ScreenAskEvent

    /** A spoken turn is being sent (a final utterance, or the live voice's request to Hermes). */
    data class Spoke(val attempt: Int) : ScreenAskEvent

    /** Hermes accepted the picture of try [attempt] (`image.attach_bytes` attached it). */
    data class Delivered(val attempt: Int) : ScreenAskEvent

    /** The picture of try [attempt] did not reach Hermes (the upload failed, or the chat never got a live session). */
    data class DeliveryFailed(val attempt: Int) : ScreenAskEvent

    /** The sheet closed: the picture is gone. */
    data object Closed : ScreenAskEvent

    /** The window turned or changed its shape so that the picture no longer fits it ([AssistSheetPolicy.screenChanged]). */
    data object ScreenChanged : ScreenAskEvent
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
 * and only a corrected frame sends again. It counts as sent only once Hermes accepted the upload; a failed upload
 * leaves the picture held, so the same frame, another one or a spoken turn sends it again. A blank picture and a
 * closed sheet send nothing. A screen that turned (or changed its shape) under a picture drops it (D9): Changed sends
 * nothing, not even with a spoken turn, until the next long press starts over with a new picture.
 *
 * State machine: ScreenAsk (docs/state-machines.md#screenask)
 *
 * Rows (`f`, `g` are frames; `n`, `m` attempts, `m != n`; Failed(·) is Failed(part, f) or Failed(whole)):
 *
 *     (start) --captured = false--> None
 *     (start) --captured, blank--> Unreadable
 *     (start) --captured, not blank--> Held
 *     Held --Circled(f, n)--> Sending(part, f, n) [SendPart(f, interruptRunning = false)]
 *     Held --Spoke(n)--> Sending(whole, n) [AttachWhole]
 *     Sending(part, f, n) --Circled(g, m), g != f--> Sending(part, g, m) [SendPart(g, interruptRunning = true)]
 *     Sending(part, f, n) --Delivered(n)--> Sent(part, f)
 *     Sending(part, f, n) --DeliveryFailed(n)--> Failed(part, f)
 *     Sending(whole, n) --Delivered(n)--> Sent(whole)
 *     Sending(whole, n) --DeliveryFailed(n)--> Failed(whole)
 *     Sent(part, f) --Circled(g, m), g != f--> Sending(part, g, m) [SendPart(g, interruptRunning = true)]
 *     Failed(·) --Circled(g, m), any g--> Sending(part, g, m) [SendPart(g, interruptRunning = true)]
 *     Failed(·) --Spoke(m)--> Sending(whole, m) [AttachWhole]
 *     Held, Sending(·), Sent(·), Failed(·) --ScreenChanged--> Changed (the holder drops the picture)
 *     any --Closed--> None
 *     Refused: Circled(f) in Sending(part, f) and Sent(part, f); Circled and Spoke in Sending(whole) and Sent(whole);
 *       Spoke in Sending(part) and Sent(part); Circled and Spoke in None, Unreadable and Changed; Delivered and
 *       DeliveryFailed with another attempt than Sending's (a stale try), and in every other state (Changed
 *       included: the try it ended is stale); ScreenChanged in None, Unreadable and Changed (no picture to drop).
 *     Changed is left by the start entry: the holder's next hold() with the next long press's picture.
 *     Threading: pure; its holder (AssistScreen in assist/AssistActivity.kt) dispatches on the main thread.
 *
 * Circled from Failed interrupts too: the failed try's turn was still submitted, without its picture, and may be
 * running; the flag does nothing when no turn is live. Pinned by ScreenAskTableTest.
 */
object ScreenAsk {
    /** The state for a new gesture's picture: [captured] (one arrived), and whether it is [blank]. */
    fun start(captured: Boolean, blank: Boolean): ScreenAskState = when {
        !captured -> ScreenAskState.None
        blank -> ScreenAskState.Unreadable
        else -> ScreenAskState.Held
    }

    fun next(state: ScreenAskState, event: ScreenAskEvent): Step<ScreenAskState, ScreenAskEffect> = when (event) {
        is ScreenAskEvent.Circled -> when {
            state == ScreenAskState.Held -> sendPart(event, interruptRunning = false)
            state is ScreenAskState.Failed -> sendPart(event, interruptRunning = true)
            state is ScreenAskState.Sending && state.part && state.frame != event.frame -> sendPart(event, interruptRunning = true)
            state is ScreenAskState.Sent && state.part && state.frame != event.frame -> sendPart(event, interruptRunning = true)
            else -> Step(state)
        }
        is ScreenAskEvent.Spoke ->
            if (state == ScreenAskState.Held || state is ScreenAskState.Failed) {
                Step(ScreenAskState.Sending(part = false, frame = null, attempt = event.attempt), listOf(ScreenAskEffect.AttachWhole))
            } else {
                Step(state)
            }
        is ScreenAskEvent.Delivered ->
            if (state is ScreenAskState.Sending && state.attempt == event.attempt) Step(ScreenAskState.Sent(state.part, state.frame)) else Step(state)
        is ScreenAskEvent.DeliveryFailed ->
            if (state is ScreenAskState.Sending && state.attempt == event.attempt) Step(ScreenAskState.Failed(state.part, state.frame)) else Step(state)
        ScreenAskEvent.Closed -> Step(ScreenAskState.None)
        ScreenAskEvent.ScreenChanged -> when (state) {
            ScreenAskState.None, ScreenAskState.Unreadable, ScreenAskState.Changed -> Step(state)
            ScreenAskState.Held, is ScreenAskState.Sending, is ScreenAskState.Sent, is ScreenAskState.Failed -> Step(ScreenAskState.Changed)
        }
    }

    private fun sendPart(event: ScreenAskEvent.Circled, interruptRunning: Boolean): Step<ScreenAskState, ScreenAskEffect> =
        Step(
            ScreenAskState.Sending(part = true, frame = event.frame, attempt = event.attempt),
            listOf(ScreenAskEffect.SendPart(event.frame, interruptRunning)),
        )
}
