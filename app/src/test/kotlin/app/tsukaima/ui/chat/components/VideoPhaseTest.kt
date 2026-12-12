package app.tsukaima.ui.chat.components

import app.tsukaima.domain.Row
import app.tsukaima.domain.Step
import app.tsukaima.domain.assertCovers
import app.tsukaima.domain.assertTable
import app.tsukaima.ui.chat.components.VideoEffect.Fetch
import app.tsukaima.ui.chat.components.VideoEffect.Pause
import app.tsukaima.ui.chat.components.VideoEffect.ReleaseOthers
import app.tsukaima.ui.chat.components.VideoEffect.SeekTo
import app.tsukaima.ui.chat.components.VideoEffect.Start
import app.tsukaima.ui.chat.components.VideoEvent.Completed
import app.tsukaima.ui.chat.components.VideoEvent.Error
import app.tsukaima.ui.chat.components.VideoEvent.Fetched
import app.tsukaima.ui.chat.components.VideoEvent.Prepared
import app.tsukaima.ui.chat.components.VideoEvent.Stopped
import app.tsukaima.ui.chat.components.VideoEvent.Tap
import app.tsukaima.ui.chat.components.VideoPhase.Ended
import app.tsukaima.ui.chat.components.VideoPhase.Failed
import app.tsukaima.ui.chat.components.VideoPhase.Fetching
import app.tsukaima.ui.chat.components.VideoPhase.Paused
import app.tsukaima.ui.chat.components.VideoPhase.Playing
import app.tsukaima.ui.chat.components.VideoPhase.Poster
import app.tsukaima.ui.chat.components.VideoPhase.Preparing
import org.junit.Assert.assertEquals
import org.junit.Test

/** Pins the transition table in [VideoPhases]' KDoc, row for row, and the sm-b18 regressions. */
class VideoPhaseTest {
    private val autoplay = Preparing(autoplay = true)
    private val quiet = Preparing(autoplay = false)
    private val paused = Paused(12_000)
    private val tap = Tap(4_000)
    private val stopped = Stopped(7_000)

    private val rows: List<Row<VideoPhase, VideoEvent, VideoEffect>> = listOf(
        // Transitions, in KDoc order.
        Row(Poster, tap, Fetching, listOf(Fetch)),
        Row(Failed, tap, Fetching, listOf(Fetch)),
        Row(Fetching, Fetched, autoplay),
        Row(Fetching, Error, Failed),
        Row(autoplay, Prepared, Playing, listOf(ReleaseOthers, Start)),
        Row(autoplay, stopped, quiet),
        Row(quiet, Prepared, Paused(0)),
        Row(autoplay, Error, Failed),
        Row(quiet, Error, Failed),
        Row(Playing, tap, Paused(4_000), listOf(Pause)),
        Row(Playing, stopped, Paused(7_000), listOf(Pause)),
        Row(Playing, Completed, Ended),
        Row(Playing, Prepared, Paused(0), listOf(SeekTo(0))),
        Row(Playing, Error, Failed),
        Row(paused, tap, Playing, listOf(ReleaseOthers, Start)),
        Row(paused, Prepared, paused, listOf(SeekTo(12_000))),
        Row(paused, Error, Failed),
        Row(Ended, tap, Playing, listOf(ReleaseOthers, Start)),
        Row(Ended, Error, Failed),
        // Refused: Tap in Fetching and Preparing.
        Row(Fetching, tap, Fetching),
        Row(autoplay, tap, autoplay),
        Row(quiet, tap, quiet),
        // Refused: Stopped in Poster, Fetching, Failed, Preparing(no autoplay), Paused and Ended.
        Row(Poster, stopped, Poster),
        Row(Fetching, stopped, Fetching),
        Row(Failed, stopped, Failed),
        Row(quiet, stopped, quiet),
        Row(paused, stopped, paused),
        Row(Ended, stopped, Ended),
        // Refused: Prepared in Poster, Fetching, Failed and Ended.
        Row(Poster, Prepared, Poster),
        Row(Fetching, Prepared, Fetching),
        Row(Failed, Prepared, Failed),
        Row(Ended, Prepared, Ended),
        // Refused: Fetched outside Fetching.
        Row(Poster, Fetched, Poster),
        Row(Failed, Fetched, Failed),
        Row(autoplay, Fetched, autoplay),
        Row(quiet, Fetched, quiet),
        Row(Playing, Fetched, Playing),
        Row(paused, Fetched, paused),
        Row(Ended, Fetched, Ended),
        // Refused: Completed outside Playing.
        Row(Poster, Completed, Poster),
        Row(Fetching, Completed, Fetching),
        Row(Failed, Completed, Failed),
        Row(autoplay, Completed, autoplay),
        Row(quiet, Completed, quiet),
        Row(paused, Completed, paused),
        Row(Ended, Completed, Ended),
        // Refused: Error in Poster and Failed.
        Row(Poster, Error, Poster),
        Row(Failed, Error, Failed),
    )

    /** Exhaustive, so a new state does not compile until it has rows; the two kinds of Preparing differ. */
    private fun kind(s: VideoPhase): String = when (s) {
        Poster -> "Poster"
        Fetching -> "Fetching"
        Failed -> "Failed"
        is Preparing -> if (s.autoplay) "Preparing(autoplay)" else "Preparing(no autoplay)"
        Playing -> "Playing"
        is Paused -> "Paused"
        Ended -> "Ended"
    }

    @Test
    fun everyTransitionAndRefusalInTheKDocTableHolds() {
        assertTable(VideoPhases::next, rows)
    }

    @Test
    fun theTableListsEveryStateAndEventPair() {
        assertCovers(
            states = listOf(Poster, Fetching, Failed, autoplay, quiet, Playing, paused, Ended),
            events = listOf(tap, Fetched, Prepared, Completed, Error, stopped),
            rows = rows,
            stateKind = ::kind,
            eventKind = { it::class },
        )
    }

    private fun play(from: VideoPhase, vararg events: VideoEvent): Pair<VideoPhase, List<VideoEffect>> {
        var state = from
        val effects = mutableListOf<VideoEffect>()
        for (e in events) {
            val step: Step<VideoPhase, VideoEffect> = VideoPhases.next(state, e)
            state = step.state
            effects += step.effects
        }
        return state to effects
    }

    @Test
    fun theFirstTapFetchesPreparesAndPlaysWithNoSecondTap() {
        val (state, effects) = play(Poster, Tap(0), Fetched, Prepared)
        assertEquals(Playing, state)
        assertEquals(listOf(Fetch, ReleaseOthers, Start), effects)
    }

    @Test
    fun aVideoPausedBeforeTheAppLeftStaysPausedAtItsPositionWhenItIsPreparedAgain() {
        // sm-b18: tap pause at 0:31, the app leaves, the surface goes and comes back, VideoView prepares again.
        val (state, effects) = play(Playing, Tap(31_000), Stopped(0), Prepared)
        assertEquals(Paused(31_000), state)
        assertEquals(listOf(Pause, SeekTo(31_000)), effects)
    }

    @Test
    fun aVideoPlayingWhenTheAppLeftIsPausedAtItsPositionWhenItIsPreparedAgain() {
        val (state, effects) = play(Playing, Stopped(9_500), Prepared)
        assertEquals(Paused(9_500), state)
        assertEquals(listOf(Pause, SeekTo(9_500)), effects)
    }

    @Test
    fun aVideoStillPreparingWhenTheAppLeavesDoesNotStartByItself() {
        val (state, effects) = play(Poster, Tap(0), Fetched, Stopped(0), Prepared)
        assertEquals(Paused(0), state)
        assertEquals(listOf(Fetch), effects)
    }

    @Test
    fun aVideoThatYieldsToAnotherPlayerPausesWhereItStood() {
        // The NowPlaying yield is a Stopped event through the machine, never a pause behind it.
        val (state, effects) = play(Playing, Stopped(2_000), Tap(2_000))
        assertEquals(Playing, state)
        assertEquals(listOf(Pause, ReleaseOthers, Start), effects)
    }
}
