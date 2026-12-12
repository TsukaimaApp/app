package app.tsukaima.ui.chat.components

import app.tsukaima.domain.Step

/** Where one video card stands, from its poster to playing and back. */
internal sealed interface VideoPhase {
    /** The dark frame with a play button: nothing fetched yet. */
    data object Poster : VideoPhase

    /** The file is being fetched after the first tap; the button shows a spinner and does not take taps. */
    data object Fetching : VideoPhase

    /** The fetch or the player failed: the poster again, with "Couldn’t play this video"; a tap retries. */
    data object Failed : VideoPhase

    /**
     * The file is here and the player is preparing it. [autoplay] is true after a tap and turns false when the app
     * leaves the screen first, so a prepare that finishes on return does not start the video by itself.
     */
    data class Preparing(val autoplay: Boolean) : VideoPhase

    /** The video is playing. */
    data object Playing : VideoPhase

    /** The video is paused at [atMs]; a new prepare (the surface came back) seeks there and stays paused. */
    data class Paused(val atMs: Long) : VideoPhase

    /** The video played to its end; a tap plays it again from the start. */
    data object Ended : VideoPhase
}

/** Has a fetched file, so the card shows the player (and its line and clock once the duration is known). */
internal val VideoPhase.hasPlayer: Boolean
    get() = this is VideoPhase.Preparing || this is VideoPhase.Playing || this is VideoPhase.Paused ||
        this is VideoPhase.Ended

/** What happened to a video card. */
internal sealed interface VideoEvent {
    /** The card was tapped; [atMs] is where the player stood (0 when there is none). */
    data class Tap(val atMs: Long) : VideoEvent

    /** The file arrived. */
    data object Fetched : VideoEvent

    /** The player finished preparing: the first time, or again after its surface came back. */
    data object Prepared : VideoEvent

    /** The video played to its end. */
    data object Completed : VideoEvent

    /** The fetch found no file, or the player reported an error. */
    data object Error : VideoEvent

    /**
     * The video must stop sounding: the app left the screen (`ON_STOP`), or another video or an audio file started.
     * [atMs] is the player's position, or the last polled one when the player is already gone.
     */
    data class Stopped(val atMs: Long) : VideoEvent
}

/** What the card's holder in [VideoFrame] must do. */
internal sealed interface VideoEffect {
    /** Silence the audio file and fetch the video's file; reports [VideoEvent.Fetched] or [VideoEvent.Error]. */
    data object Fetch : VideoEffect

    /** Become the one thing playing ([NowPlaying]), so any other video or audio file pauses. */
    data object ReleaseOthers : VideoEffect

    data object Start : VideoEffect

    data object Pause : VideoEffect

    data class SeekTo(val ms: Long) : VideoEffect
}

/**
 * A video starts only after a tap, and only one thing plays at a time. A prepare the player runs again by itself
 * (the surface was destroyed while the app was away, and `VideoView` re-opens the file when it comes back) never
 * starts the video: only [VideoPhase.Preparing] with `autoplay` does. Before this machine the prepared callback
 * always started playback, so a video paused or playing when the app left restarted from 0:00 on return (sm-b18).
 *
 * State machine: VideoPhase (docs/state-machines.md#videophase)
 *
 *     Poster --Tap--> Fetching [Fetch]
 *     Failed --Tap--> Fetching [Fetch]
 *     Fetching --Fetched--> Preparing(autoplay)
 *     Fetching --Error--> Failed
 *     Preparing(autoplay) --Prepared--> Playing [ReleaseOthers, Start]
 *     Preparing(autoplay) --Stopped--> Preparing(no autoplay)
 *     Preparing(no autoplay) --Prepared--> Paused(0)
 *     Preparing --Error--> Failed
 *     Playing --Tap(atMs)--> Paused(atMs) [Pause]
 *     Playing --Stopped(atMs)--> Paused(atMs) [Pause]
 *     Playing --Completed--> Ended
 *     Playing --Prepared--> Paused(0) [SeekTo(0)]
 *     Playing --Error--> Failed
 *     Paused(atMs) --Tap--> Playing [ReleaseOthers, Start]
 *     Paused(atMs) --Prepared--> Paused(atMs) [SeekTo(atMs)]
 *     Paused --Error--> Failed
 *     Ended --Tap--> Playing [ReleaseOthers, Start]
 *     Ended --Error--> Failed
 *     Refused: Tap in Fetching and Preparing; Stopped in Poster, Fetching (a fetch that lands in the background
 *       still autoplays, as before), Failed, Preparing(no autoplay), Paused (it keeps the position of its own tap)
 *       and Ended; Prepared in Poster, Fetching, Failed and Ended; Fetched outside Fetching; Completed outside
 *       Playing; Error in Poster and Failed.
 *     Threading: the holder in [VideoFrame] dispatches on the main thread only (composition, click and `VideoView`
 *       callbacks, [NowPlaying] yields); state unguarded.
 *
 * `Playing --Prepared` happens only when the surface came back without the app leaving the screen; the player was
 * rebuilt from the start, so the card stays paused there.
 */
internal object VideoPhases {
    fun next(state: VideoPhase, event: VideoEvent): Step<VideoPhase, VideoEffect> = when (state) {
        VideoPhase.Poster, VideoPhase.Failed -> when (event) {
            is VideoEvent.Tap -> Step(VideoPhase.Fetching, listOf(VideoEffect.Fetch))
            else -> Step(state)
        }
        VideoPhase.Fetching -> when (event) {
            VideoEvent.Fetched -> Step(VideoPhase.Preparing(autoplay = true))
            VideoEvent.Error -> Step(VideoPhase.Failed)
            else -> Step(state)
        }
        is VideoPhase.Preparing -> when {
            event == VideoEvent.Prepared && state.autoplay ->
                Step(VideoPhase.Playing, listOf(VideoEffect.ReleaseOthers, VideoEffect.Start))
            event == VideoEvent.Prepared -> Step(VideoPhase.Paused(0))
            event is VideoEvent.Stopped && state.autoplay -> Step(VideoPhase.Preparing(autoplay = false))
            event == VideoEvent.Error -> Step(VideoPhase.Failed)
            else -> Step(state)
        }
        VideoPhase.Playing -> when (event) {
            is VideoEvent.Tap -> Step(VideoPhase.Paused(event.atMs), listOf(VideoEffect.Pause))
            is VideoEvent.Stopped -> Step(VideoPhase.Paused(event.atMs), listOf(VideoEffect.Pause))
            VideoEvent.Completed -> Step(VideoPhase.Ended)
            VideoEvent.Prepared -> Step(VideoPhase.Paused(0), listOf(VideoEffect.SeekTo(0)))
            VideoEvent.Error -> Step(VideoPhase.Failed)
            VideoEvent.Fetched -> Step(state)
        }
        is VideoPhase.Paused -> when (event) {
            is VideoEvent.Tap -> Step(VideoPhase.Playing, listOf(VideoEffect.ReleaseOthers, VideoEffect.Start))
            VideoEvent.Prepared -> Step(state, listOf(VideoEffect.SeekTo(state.atMs)))
            VideoEvent.Error -> Step(VideoPhase.Failed)
            else -> Step(state)
        }
        VideoPhase.Ended -> when (event) {
            is VideoEvent.Tap -> Step(VideoPhase.Playing, listOf(VideoEffect.ReleaseOthers, VideoEffect.Start))
            VideoEvent.Error -> Step(VideoPhase.Failed)
            else -> Step(state)
        }
    }
}
