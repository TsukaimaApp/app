package app.tsukaima.domain.livevoice

import app.tsukaima.domain.Step
import kotlin.math.roundToInt

/** Where one live voice session stands, from the controller's construction to its end. */
sealed interface LiveStage {
    /** Constructed, `start()` not called yet; [note] is a standing note to send once the session is up. */
    data class Idle(val note: String? = null) : LiveStage

    /** `transport.start` runs or `session.started` is awaited; [note] waits for the session to come up. */
    data class Starting(val note: String? = null) : LiveStage

    /** `session.started` was seen at [startedAt] (the controller's clock); the meter counts from there. */
    data class Up(val startedAt: Long) : LiveStage

    /** `session.close` was sent for [reason]; `session.closed` is awaited. [wasUp]: the session had come up. */
    data class Closing(val reason: String, val wasUp: Boolean) : LiveStage

    /** The session is over with [reason] after [seconds]; nothing moves it any more. */
    data class Ended(val reason: String, val seconds: Int) : LiveStage
}

/**
 * The session had come up and has not ended: [LiveStage.Up], or [LiveStage.Closing] after it. The voice phase shows
 * anything but Idle only then, and the meter keeps counting through such a Closing.
 */
val LiveStage.isUp: Boolean get() = this is LiveStage.Up || (this is LiveStage.Closing && wasUp)

/** What happened to the live session. */
sealed interface LiveInput {
    /** `start()` was called with [history]. */
    data class Launched(val history: List<LiveHistoryMessage>) : LiveInput

    /** `note()` was called: standing instructions for the voice. */
    data class Noted(val text: String) : LiveInput

    /** `session.started` arrived; [muted] is whether the user had muted the mic by then. */
    data class Started(val muted: Boolean) : LiveInput

    /** `transport.start` threw. */
    data object StartFailed : LiveInput

    /** `transport.start` returned but no `session.started` came within `START_TIMEOUT_MS`. */
    data object StartTimedOut : LiveInput

    /** `stop()` was called for [reason]. */
    data class Stop(val reason: String) : LiveInput

    /** The channel refused `session.close`. */
    data object CloseUnsent : LiveInput

    /** No `session.closed` within `CLOSE_TIMEOUT_MS` of `session.close`. */
    data object CloseTimedOut : LiveInput

    /** `session.closed` arrived with the server's [reason] and `usage.seconds` ([usage], when sent). */
    data class ServerClosed(val reason: String, val usage: Double?) : LiveInput

    /** The transport itself lost the session ([LiveEvent.Lost]): `connection_lost` or `audio_focus_lost`. */
    data class TransportLost(val reason: String) : LiveInput

    /** The transport's event stream completed without either close. */
    data object StreamEnded : LiveInput
}

/** What [LiveVoiceController] must do for the session, in order. */
sealed interface LiveEffect {
    /** Show Connecting, subscribe to the transport and the chat, run `transport.start` and then the start timeout. */
    data class Connect(val history: List<LiveHistoryMessage>) : LiveEffect

    /** Send [text] as `session.instructions.append`. */
    data class SendNote(val text: String) : LiveEffect

    /** Mute the mic track again and send `session.input_audio.mute`: a mute tapped before the session was up. */
    data object ReapplyMute : LiveEffect

    /** Clear the Connecting caption and count whole seconds from [LiveStage.Up.startedAt]. */
    data object StartMeter : LiveEffect

    /**
     * Mute the mic track locally (no server event): the session is ending, so nothing said now may reach the voice,
     * and the screen shows "Ending…" with the mic off until it has closed (D14).
     */
    data object MuteMic : LiveEffect

    /** Cancel the start job, the active and the deferred delegation, and the stop-phrase judgement. */
    data object CancelWork : LiveEffect

    /** Send `session.close`; a refusal is reported back as [LiveInput.CloseUnsent]. */
    data object SendClose : LiveEffect

    /** Report [LiveInput.CloseTimedOut] after `CLOSE_TIMEOUT_MS`. */
    data object ArmCloseTimer : LiveEffect

    /** Cancel every job, close the transport, show the end and fire `onEnded(reason, seconds)` (exactly once). */
    data class Teardown(val reason: String, val seconds: Int) : LiveEffect
}

/**
 * A live session starts once, comes up on `session.started`, closes on a stop by sending `session.close` and waiting
 * for `session.closed`, and ends exactly once. A start that fails, times out or loses its transport before
 * `session.started` ends `start_failed` with 0 seconds, except a transport that lost the audio focus: that ends
 * `audio_focus_lost` (another app has the audio, so falling back to phone voice would not help either, D13).
 * Closing mutes the mic track at once, before `session.close` goes out (D14). Once up, the server's `session.closed`
 * ends it with the server's reason, and a lost transport or a stream that just stops ends it as lost. While closing,
 * only the server's `session.closed` brings its own reason and usage; a refused close, the close timeout, a lost
 * transport or a stream end all end it with the stop's reason (sm-b23). A mute tapped before `session.started` is
 * applied again once the session is up, since neither the mic track nor the channel existed when it was tapped
 * (sm-b22).
 *
 * Seconds: [next] takes `meter`, the seconds the controller's meter shows now, and is otherwise pure. An end after
 * the session came up reports the meter; one that never came up reports 0. The server's `usage.seconds` wins when it
 * is a finite number (rounded, at least 0); otherwise the meter (0 when never up).
 *
 * State machine: LiveSession (docs/state-machines.md#livesession)
 *
 *     Idle(note) --Launched(history)--> Starting(note) [Connect(history)]
 *     Idle --Noted(text)--> Idle(text)
 *     Idle --Stop(reason)--> Ended(reason, 0) [Teardown(reason, 0)]
 *     Starting --Noted(text)--> Starting(text)
 *     Starting(note) --Started(muted)--> Up(now) [SendNote(note) if note, ReapplyMute if muted, StartMeter]
 *     Starting --StartFailed, StartTimedOut, ServerClosed, TransportLost(not audio_focus_lost) or StreamEnded-->
 *       Ended(start_failed, 0) [Teardown(start_failed, 0)]
 *     Starting --TransportLost(audio_focus_lost)--> Ended(audio_focus_lost, 0) [Teardown(audio_focus_lost, 0)]
 *     Starting --Stop(reason)--> Closing(reason, not up) [MuteMic, CancelWork, SendClose, ArmCloseTimer]
 *     Up --Noted(text)--> Up [SendNote(text)]
 *     Up --StartFailed--> Ended(start_failed, 0) [Teardown(start_failed, 0)]
 *     Up --Stop(reason)--> Closing(reason, up) [MuteMic, CancelWork, SendClose, ArmCloseTimer]
 *     Up --ServerClosed(reason, usage)--> Ended(reason, usage or meter) [Teardown]
 *     Up --TransportLost(reason)--> Ended(reason, meter) [Teardown]
 *     Up --StreamEnded--> Ended(`connection_lost`, meter) [Teardown]
 *     Closing(reason) --CloseUnsent, CloseTimedOut, TransportLost or StreamEnded--> Ended(reason, meter or 0)
 *       [Teardown]
 *     Closing --ServerClosed(server reason, usage)--> Ended(server reason, usage or meter or 0) [Teardown]
 *     Refused: Launched outside Idle; Noted in Closing and Ended; Started outside Starting (a second one keeps the
 *       meter); StartFailed in Idle, Closing and Ended; StartTimedOut outside Starting; Stop in Closing (idempotent)
 *       and Ended; CloseUnsent and CloseTimedOut outside Closing; ServerClosed, TransportLost and StreamEnded in Idle
 *       and Ended; everything in Ended.
 *     Threading: the holder, [LiveVoiceController], runs in its scope, single-threaded; fields unguarded.
 *
 * The holder runs the effects in order and stops as soon as one of them moved the stage on (a refused
 * `session.close` ends the session inside [LiveEffect.SendClose], so no close timer is armed after it).
 */
object LiveSession {
    fun next(state: LiveStage, input: LiveInput, now: Long, meter: Int): Step<LiveStage, LiveEffect> = when (state) {
        is LiveStage.Idle -> when (input) {
            is LiveInput.Launched -> Step(LiveStage.Starting(state.note), listOf(LiveEffect.Connect(input.history)))
            is LiveInput.Noted -> Step(LiveStage.Idle(input.text))
            is LiveInput.Stop -> end(input.reason, 0)
            else -> Step(state)
        }
        is LiveStage.Starting -> when (input) {
            is LiveInput.Noted -> Step(LiveStage.Starting(input.text))
            is LiveInput.Started -> Step(
                LiveStage.Up(now),
                listOfNotNull(
                    state.note?.let { LiveEffect.SendNote(it) },
                    LiveEffect.ReapplyMute.takeIf { input.muted },
                    LiveEffect.StartMeter,
                ),
            )
            is LiveInput.TransportLost ->
                end(if (input.reason == AUDIO_FOCUS_LOST) AUDIO_FOCUS_LOST else START_FAILED, 0)
            LiveInput.StartFailed, LiveInput.StartTimedOut, is LiveInput.ServerClosed, LiveInput.StreamEnded ->
                end(START_FAILED, 0)
            is LiveInput.Stop -> close(input.reason, wasUp = false)
            else -> Step(state)
        }
        is LiveStage.Up -> when (input) {
            is LiveInput.Noted -> Step(state, listOf(LiveEffect.SendNote(input.text)))
            LiveInput.StartFailed -> end(START_FAILED, 0)
            is LiveInput.Stop -> close(input.reason, wasUp = true)
            is LiveInput.ServerClosed -> end(input.reason, usage(input.usage) ?: meter)
            is LiveInput.TransportLost -> end(input.reason, meter)
            LiveInput.StreamEnded -> end(CONNECTION_LOST, meter)
            else -> Step(state)
        }
        is LiveStage.Closing -> {
            val seconds = if (state.wasUp) meter else 0
            when (input) {
                LiveInput.CloseUnsent, LiveInput.CloseTimedOut, is LiveInput.TransportLost, LiveInput.StreamEnded ->
                    end(state.reason, seconds)
                is LiveInput.ServerClosed -> end(input.reason, usage(input.usage) ?: seconds)
                else -> Step(state)
            }
        }
        is LiveStage.Ended -> Step(state)
    }

    private fun end(reason: String, seconds: Int): Step<LiveStage, LiveEffect> =
        Step(LiveStage.Ended(reason, seconds), listOf(LiveEffect.Teardown(reason, seconds)))

    private fun close(reason: String, wasUp: Boolean): Step<LiveStage, LiveEffect> = Step(
        LiveStage.Closing(reason, wasUp),
        listOf(LiveEffect.MuteMic, LiveEffect.CancelWork, LiveEffect.SendClose, LiveEffect.ArmCloseTimer),
    )

    /** The server's `usage.seconds`: rounded and at least 0 when finite, else null (the meter counts instead). */
    private fun usage(seconds: Double?): Int? = seconds?.takeIf { it.isFinite() }?.roundToInt()?.coerceAtLeast(0)

    const val START_FAILED = "start_failed"
    const val CONNECTION_LOST = "connection_lost"

    /** [LiveEvent.Lost]'s reason when another app or a call took the audio focus. */
    const val AUDIO_FOCUS_LOST = "audio_focus_lost"
}
