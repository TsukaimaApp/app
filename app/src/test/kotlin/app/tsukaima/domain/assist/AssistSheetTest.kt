package app.tsukaima.domain.assist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * Pins [AssistSheet.phase] against the precedence table in its KDoc over all 256 combinations of its inputs, and
 * [AssistSheet.firstStart] over every phase and both values of `started`.
 */
class AssistSheetTest {
    private data class Inputs(
        val loaded: Boolean,
        val appLocked: Boolean,
        val onboarded: Boolean,
        val trusted: Boolean,
        val tapped: Boolean,
        val voiceOpen: Boolean,
        val wasOpen: Boolean,
        val micGranted: Boolean,
    ) {
        fun phase() = AssistSheet.phase(loaded, appLocked, onboarded, trusted, tapped, voiceOpen, wasOpen, micGranted)
    }

    private val all: List<Inputs> = (0 until 256).map { n ->
        fun bit(i: Int) = n shr i and 1 == 1
        Inputs(bit(7), bit(6), bit(5), bit(4), bit(3), bit(2), bit(1), bit(0))
    }

    /** The KDoc table, row by row in order: the first row that holds names the phase. */
    private val table: List<Pair<(Inputs) -> Boolean, SheetPhase>> = listOf(
        { i: Inputs -> !i.loaded } to SheetPhase.Loading,
        { i: Inputs -> i.appLocked } to SheetPhase.Redirect(SheetRedirect.Lock),
        { i: Inputs -> !i.onboarded } to SheetPhase.Redirect(SheetRedirect.Onboarding),
        { i: Inputs -> !i.trusted && !i.tapped } to SheetPhase.AtRest,
        { i: Inputs -> i.voiceOpen } to SheetPhase.Open,
        { i: Inputs -> i.wasOpen } to SheetPhase.Ended,
        { i: Inputs -> i.micGranted } to SheetPhase.Starting,
        { _: Inputs -> true } to SheetPhase.AskingMic,
    )

    /** A sheet past every gate: loaded, unlocked, onboarded, trusted. */
    private val chat = Inputs(
        loaded = true, appLocked = false, onboarded = true, trusted = true, tapped = false,
        voiceOpen = false, wasOpen = false, micGranted = false,
    )

    @Test
    fun everyCombinationOfInputsGetsThePhaseOfTheFirstRowThatHolds() {
        for (inputs in all) {
            val expected = table.first { (holds, _) -> holds(inputs) }.second
            assertEquals("$inputs", expected, inputs.phase())
        }
    }

    @Test
    fun everyPhaseIsReachedAsOftenAsTheTableAllows() {
        val counts = all.groupingBy { it.phase() }.eachCount()
        assertEquals(
            mapOf(
                SheetPhase.Loading to 128,
                SheetPhase.Redirect(SheetRedirect.Lock) to 64,
                SheetPhase.Redirect(SheetRedirect.Onboarding) to 32,
                SheetPhase.AtRest to 8,
                SheetPhase.Open to 12,
                SheetPhase.Ended to 6,
                SheetPhase.Starting to 3,
                SheetPhase.AskingMic to 3,
            ),
            counts,
        )
    }

    @Test
    fun voiceThatWasOpenAndWentIsEndedAfterARotationNeverStartingOrAskingForTheMic() {
        // sm-b05: the saved `voiceShown` flag survives the rotation; the new composition sees no voice.
        for (granted in listOf(true, false)) {
            val phase = chat.copy(wasOpen = true, micGranted = granted).phase()
            assertEquals(SheetPhase.Ended, phase)
            assertEquals(null, AssistSheet.firstStart(phase, started = true))
        }
    }

    @Test
    fun theAppLockWinsOverNotOnboardedAndOverATrustedLaunch() {
        val lock = SheetPhase.Redirect(SheetRedirect.Lock)
        assertEquals(lock, chat.copy(appLocked = true, onboarded = false).phase())
        assertEquals(lock, chat.copy(appLocked = true, trusted = true, voiceOpen = true).phase())
        assertEquals(lock, chat.copy(appLocked = true, trusted = false, tapped = true).phase())
    }

    @Test
    fun aSheetNotOnboardedOpensOnboardingWhateverItsLaunch() {
        val onboarding = SheetPhase.Redirect(SheetRedirect.Onboarding)
        assertEquals(onboarding, chat.copy(onboarded = false).phase())
        assertEquals(onboarding, chat.copy(onboarded = false, trusted = false).phase())
    }

    @Test
    fun anUntrustedLaunchStaysAtRestUntilTapped() {
        val untrusted = chat.copy(trusted = false)
        assertEquals(SheetPhase.AtRest, untrusted.phase())
        assertEquals(SheetPhase.AtRest, untrusted.copy(micGranted = true).phase())
        assertEquals(SheetPhase.AskingMic, untrusted.copy(tapped = true).phase())
        assertEquals(SheetPhase.Starting, untrusted.copy(tapped = true, micGranted = true).phase())
    }

    @Test
    fun loadingWinsOverEverything() {
        for (inputs in all.filter { !it.loaded }) assertEquals("$inputs", SheetPhase.Loading, inputs.phase())
    }

    @Test
    fun openVoiceOutranksTheEndedLatchAndThePermission() {
        // The latch is set while voice is open: open voice is Open, whatever else holds.
        assertEquals(SheetPhase.Open, chat.copy(voiceOpen = true, wasOpen = true, micGranted = false).phase())
    }

    @Test
    fun theFirstStartFollowsThePhaseAndWhetherAnEarlierInstanceStarted() {
        val phases = listOf(
            SheetPhase.Loading,
            SheetPhase.Redirect(SheetRedirect.Lock),
            SheetPhase.Redirect(SheetRedirect.Onboarding),
            SheetPhase.AtRest,
            SheetPhase.AskingMic,
            SheetPhase.Starting,
            SheetPhase.Open,
            SheetPhase.Ended,
        )
        val expected: Map<Pair<SheetPhase, Boolean>, SheetStart?> = phases.flatMap { p ->
            listOf(true, false).map { started -> (p to started) to null }
        }.toMap() + mapOf(
            (SheetPhase.Starting to false) to SheetStart.Voice,
            (SheetPhase.Starting to true) to SheetStart.Voice, // restored after process death: no voice yet
            (SheetPhase.AskingMic to false) to SheetStart.AskMic,
            (SheetPhase.AskingMic to true) to null, // a pending request answers through the launcher
        )
        for ((key, start) in expected) {
            val (phase, started) = key
            assertEquals("$phase started=$started", start, AssistSheet.firstStart(phase, started))
        }
    }

    @Test
    fun aRestoredSheetWhoseVoiceEndedIsNotStartedAgain() {
        // sm-b05 through the one-shot decision: started, no voice, the latch set, the microphone granted.
        val start = AssistSheet.firstStart(chat.copy(wasOpen = true, micGranted = true).phase(), started = true)
        assertNotEquals(SheetStart.Voice, start)
        assertEquals(null, start)
    }
}
