package app.tsukaima.domain.assist

/** Where a sheet that cannot show a chat sends the user instead. */
enum class SheetRedirect {
    /** The app lock is on and due: the app's lock screen asks for the unlock. */
    Lock,

    /** Not signed in yet: onboarding is in the app. */
    Onboarding,
}

/** What the assistant sheet is showing, as [AssistSheet.phase] reads it from facts owned elsewhere. */
sealed interface SheetPhase {
    /** Settings have not loaded yet (a few ms): nothing is drawn, since the session to resume depends on them. */
    data object Loading : SheetPhase

    /** The sheet shows no chat and opens the app at [target] instead, then closes. */
    data class Redirect(val target: SheetRedirect) : SheetPhase

    /** An untrusted launch not tapped yet: the sheet at rest, with no chat and no Hermes session. */
    data object AtRest : SheetPhase

    /** The chat exists, voice is not open and never was, and the microphone is not granted: it is asked for. */
    data object AskingMic : SheetPhase

    /** The chat exists and the microphone is granted, but voice is not open yet: it is started. */
    data object Starting : SheetPhase

    /** Voice is open: the only phase that draws the chat's sheet. */
    data object Open : SheetPhase

    /** Voice was open and went (ended from its notification, or Hermes unreachable): the sheet closes. */
    data object Ended : SheetPhase
}

/** What the sheet's chat does once, when it is first composed in an activity ([AssistSheet.firstStart]). */
enum class SheetStart {
    /** Opens voice. */
    Voice,

    /** Asks for the microphone; the answer starts voice or closes the sheet. */
    AskMic,
}

/**
 * The assistant sheet's phase is a pure reading of facts the activity already holds: whether settings loaded, the
 * app lock, onboarding, the launch's trust, the tap on a sheet at rest, the chat's voice, whether voice was ever shown
 * in this activity (kept across recreation), and the microphone permission. Nothing is stored here: each fact has one
 * owner (the settings flow, the saved launch, the chat's view model, saved flags), and the sheet reads the phase again
 * whenever one changes. The first row that holds wins.
 *
 * State machine: AssistSheet (docs/state-machines.md#assistsheet)
 *
 *     not loaded                     --> Loading
 *     appLocked                      --> Redirect(Lock)
 *     not onboarded                  --> Redirect(Onboarding)
 *     not trusted and not tapped     --> AtRest
 *     voiceOpen                      --> Open
 *     wasOpen                        --> Ended
 *     micGranted                     --> Starting
 *     otherwise                      --> AskingMic
 *     Refused: none; every combination of inputs has exactly one phase.
 *     Threading: pure; the activity reads it on the main thread.
 *
 * Ended outranks Starting: voice that was open and went is never started again, not even after a rotation or a
 * restore (sm-b05). The app lock outranks onboarding and the launch's trust, so a locked app never shows a chat.
 */
object AssistSheet {
    fun phase(
        loaded: Boolean,
        appLocked: Boolean,
        onboarded: Boolean,
        trusted: Boolean,
        tapped: Boolean,
        voiceOpen: Boolean,
        wasOpen: Boolean,
        micGranted: Boolean,
    ): SheetPhase = when {
        !loaded -> SheetPhase.Loading
        appLocked -> SheetPhase.Redirect(SheetRedirect.Lock)
        !onboarded -> SheetPhase.Redirect(SheetRedirect.Onboarding)
        !trusted && !tapped -> SheetPhase.AtRest
        voiceOpen -> SheetPhase.Open
        wasOpen -> SheetPhase.Ended
        micGranted -> SheetPhase.Starting
        else -> SheetPhase.AskingMic
    }

    /**
     * What the chat does once when it is first composed in an activity, [started] being whether an earlier instance
     * of it (before a rotation or a process death) already did. Starting starts voice: a restored chat's new view
     * model has no voice yet. AskingMic asks only the first time; a pending request answers through its launcher.
     * Open and Ended do nothing, so voice that ended is never started again (sm-b05); neither does a phase without a
     * chat.
     */
    fun firstStart(phase: SheetPhase, started: Boolean): SheetStart? = when (phase) {
        SheetPhase.Starting -> SheetStart.Voice
        SheetPhase.AskingMic -> if (started) null else SheetStart.AskMic
        else -> null
    }
}
