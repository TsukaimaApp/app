package app.tsukaima.ui.chat.components

import android.media.MediaPlayer
import android.util.Log
import android.widget.VideoView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.tsukaima.ui.components.IconName
import app.tsukaima.ui.components.TsukaimaIcon
import app.tsukaima.ui.theme.Dimens
import app.tsukaima.ui.theme.TsukaimaShapes
import app.tsukaima.ui.theme.TsukaimaType
import app.tsukaima.ui.theme.tsukaima
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

/**
 * Who is sounding now, so one thing plays at a time across audio and video: starting a video pauses the audio file,
 * starting the audio file pauses the video, and two videos pause each other (sm-b19). Each player [claim]s before it
 * starts, with what to do when it must yield; the previous owner then yields. A video yields through its own
 * [VideoPhases] machine (`Stopped`), never by a `VideoView.pause()` behind it; audio yields by [AudioPlayback.pause].
 *
 * Threading: main thread only (taps, composition and media callbacks); fields unguarded. [claim] swaps the owner
 * before it calls the old owner's yield, so a yield that claims or releases sees the new owner and cannot re-enter.
 * An owner [release]s when it goes away, so this object never keeps a disposed card's view or lambda.
 */
internal object NowPlaying {
    private var owner: Any? = null
    private var yieldOwner: (() -> Unit)? = null

    /** Makes [by] the one playing; the previous owner, when it is another one, yields. */
    fun claim(by: Any, onYield: () -> Unit) {
        val previous = owner
        val previousYield = yieldOwner
        owner = by
        yieldOwner = onYield
        if (previous != null && previous !== by) previousYield?.invoke()
    }

    /** Forgets [by] if it is the owner; a release by anyone else changes nothing. */
    fun release(by: Any) {
        if (owner !== by) return
        owner = null
        yieldOwner = null
    }
}

/**
 * The one audio file playing in the app. A second card that starts takes over; leaving the chat stops it
 * ([stop]). Compose reads [path], [playing] and [durationMs]; the position is asked for ([positionMs]). It claims
 * [NowPlaying] whenever it starts sounding, so a playing video pauses, and pauses when a video claims it.
 */
internal object AudioPlayback {
    private var player: MediaPlayer? = null
    var path by mutableStateOf<String?>(null)
        private set
    var playing by mutableStateOf(false)
        private set
    var durationMs by mutableLongStateOf(0L)
        private set

    /** Plays [file] as [forPath] from its start; false when it cannot be played (not audio the phone knows). */
    fun start(forPath: String, file: File): Boolean {
        stop()
        val p = MediaPlayer()
        return try {
            p.setDataSource(file.path)
            p.prepare()
            p.setOnCompletionListener {
                playing = false
                runCatching { it.seekTo(0) }
            }
            NowPlaying.claim(this) { pause() }
            p.start()
            player = p
            path = forPath
            durationMs = p.duration.toLong().coerceAtLeast(0)
            playing = true
            true
        } catch (e: Exception) { // IOException, IllegalStateException: an unsupported or broken file
            Log.w("Tsukaima", "audio: cannot play", e)
            NowPlaying.release(this)
            p.release()
            false
        }
    }

    fun toggle() {
        val p = player ?: return
        try {
            if (p.isPlaying) {
                p.pause()
            } else {
                NowPlaying.claim(this) { pause() }
                p.start()
            }
            playing = p.isPlaying
        } catch (e: IllegalStateException) {
            stop()
        }
    }

    /** Pauses the file if it is sounding, when a video claims [NowPlaying]; it does not claim anything itself. */
    fun pause() {
        val p = player ?: return
        try {
            if (p.isPlaying) p.pause()
            playing = p.isPlaying
        } catch (e: IllegalStateException) {
            stop()
        }
    }

    fun positionMs(): Long = try {
        player?.currentPosition?.toLong() ?: 0L
    } catch (e: IllegalStateException) {
        0L
    }

    fun stop() {
        NowPlaying.release(this)
        player?.let { p -> runCatching { p.stop() }; p.release() }
        player = null
        path = null
        playing = false
        durationMs = 0
    }
}

/** "0:44" for [ms] of audio or video. */
internal fun clock(ms: Long): String = elapsedText(ms / 1000)

@Composable
private fun PlayButton(playing: Boolean, loading: Boolean, label: String, onClick: () -> Unit) {
    val colors = MaterialTheme.tsukaima
    Box(
        Modifier
            .minimumInteractiveComponentSize()
            .size(Dimens.hit)
            .clip(CircleShape)
            .background(colors.accent)
            .clickable(enabled = !loading, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        if (loading) CircularProgressIndicator(Modifier.size(18.dp), color = colors.surfacePage, trackColor = colors.accent, strokeWidth = 2.dp)
        else TsukaimaIcon(if (playing) IconName.Pause else IconName.PlayArrow, contentDescription = null, size = 22.dp, tint = colors.surfacePage)
    }
}

@Composable
private fun ProgressLine(fraction: Float, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.tsukaima
    Box(modifier.fillMaxWidth().height(4.dp).clip(TsukaimaShapes.pill).background(colors.hairline)) {
        Box(Modifier.fillMaxWidth(fraction.coerceIn(0f, 1f)).fillMaxHeight().background(colors.accent))
    }
}

/**
 * Plays an audio file the agent delivered, in its card: the round button fetches the file on the first tap
 * ([file], null when it cannot be fetched) and then plays and pauses it; the line and "0:44 / 2:10" follow. A fetch
 * that finishes after the app left the screen does not start playing: the chat's ON_STOP stop() had nothing to stop
 * yet, and the tap scope keeps running while the activity is stopped.
 */
@Composable
fun AudioStrip(path: String, name: String, file: suspend (String) -> File?, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.tsukaima
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var loading by remember(path) { mutableStateOf(false) }
    var failed by remember(path) { mutableStateOf(false) }
    val mine = AudioPlayback.path == path
    val playing = mine && AudioPlayback.playing
    var position by remember(path) { mutableLongStateOf(0L) }
    LaunchedEffect(playing, mine) {
        if (!mine) position = 0
        while (playing) {
            position = AudioPlayback.positionMs()
            delay(250)
        }
        if (mine) position = AudioPlayback.positionMs()
    }
    Row(
        modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PlayButton(playing, loading, if (playing) "Pause $name" else "Play $name") {
            if (mine) return@PlayButton AudioPlayback.toggle()
            loading = true
            failed = false
            scope.launch {
                val fetched = file(path)
                // Skipped in the background is not a failure: the card just offers "Tap to play" again.
                failed = fetched == null ||
                    (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && !AudioPlayback.start(path, fetched))
                loading = false
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val duration = if (mine) AudioPlayback.durationMs else 0L
            ProgressLine(if (duration > 0) position.toFloat() / duration else 0f)
            Text(
                when {
                    failed -> "Couldn’t play this file"
                    loading -> "Loading…"
                    mine -> "${clock(position)} / ${clock(duration)}"
                    else -> "Tap to play"
                },
                style = TsukaimaType.caption,
                color = if (failed) colors.danger else colors.ink3,
                maxLines = 1,
            )
        }
    }
}

/**
 * Plays a video the agent delivered, in its card: a dark frame with a play button until the first tap, which
 * fetches the file ([file]); then the video at its own shape, a tap pausing and resuming it, with the same line and
 * clock as audio. It pauses when the app leaves the screen, and stays paused at its place when it comes back.
 *
 * The holder of the [VideoPhases] machine: [phase] is its one state and `dispatch` runs its effects; the tap, the
 * `VideoView` callbacks, `ON_STOP` and a [NowPlaying] yield are its events. The file, the view, the shape, the
 * duration and the polled position are plain layout and handle data beside it. Main thread only.
 */
@Composable
fun VideoFrame(path: String, name: String, file: suspend (String) -> File?, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.tsukaima
    val scope = rememberCoroutineScope()
    var phase by remember(path) { mutableStateOf<VideoPhase>(VideoPhase.Poster) }
    var local by remember(path) { mutableStateOf<File?>(null) }
    var ratio by remember(path) { mutableFloatStateOf(16f / 9f) }
    var position by remember(path) { mutableLongStateOf(0L) }
    var duration by remember(path) { mutableLongStateOf(0L) }
    var view by remember(path) { mutableStateOf<VideoView?>(null) }
    val claimant = remember(path) { Any() }

    // The live position; a VideoView whose surface is gone reports 0, so the last polled one stands in.
    fun at(): Long = runCatching { view?.currentPosition?.toLong() }.getOrNull()?.takeIf { it > 0 } ?: position

    fun dispatch(event: VideoEvent) {
        val step = VideoPhases.next(phase, event)
        phase = step.state
        if (step.state == VideoPhase.Failed) {
            view = null
            local = null
        }
        for (effect in step.effects) when (effect) {
            VideoEffect.Fetch -> {
                AudioPlayback.stop() // one thing sounds at a time, from the first tap
                scope.launch {
                    val fetched = file(path)
                    if (fetched == null) {
                        dispatch(VideoEvent.Error)
                    } else {
                        local = fetched
                        dispatch(VideoEvent.Fetched)
                    }
                }
            }
            VideoEffect.ReleaseOthers -> NowPlaying.claim(claimant) { dispatch(VideoEvent.Stopped(at())) }
            VideoEffect.Start -> runCatching { view?.start() }
            VideoEffect.Pause -> runCatching { view?.pause() }
            is VideoEffect.SeekTo -> {
                position = effect.ms
                runCatching { view?.seekTo(effect.ms.toInt()) }
            }
        }
    }

    val playing = phase == VideoPhase.Playing
    val loading = phase == VideoPhase.Fetching
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { dispatch(VideoEvent.Stopped(at())) }
    DisposableEffect(path) {
        onDispose {
            NowPlaying.release(claimant)
            runCatching { view?.stopPlayback() }
        }
    }
    LaunchedEffect(playing) {
        while (playing) {
            position = runCatching { view?.currentPosition?.toLong() }.getOrNull() ?: position
            delay(250)
        }
    }
    Column(modifier.fillMaxWidth()) {
        val shown = local?.takeIf { phase.hasPlayer }
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(ratio.coerceIn(0.5f, 2.4f))
                .background(colors.surfaceSunken)
                .clickable(
                    enabled = !loading, role = Role.Button,
                    onClickLabel = if (playing) "Pause $name" else "Play $name",
                ) { dispatch(VideoEvent.Tap(at())) }
                .semantics { contentDescription = "Video: $name" },
            contentAlignment = Alignment.Center,
        ) {
            if (shown != null) {
                AndroidView(
                    factory = { context ->
                        VideoView(context).apply {
                            setOnPreparedListener { mp ->
                                if (mp.videoWidth > 0 && mp.videoHeight > 0) ratio = mp.videoWidth.toFloat() / mp.videoHeight
                                duration = mp.duration.toLong().coerceAtLeast(0)
                                dispatch(VideoEvent.Prepared)
                            }
                            setOnCompletionListener {
                                position = duration
                                dispatch(VideoEvent.Completed)
                            }
                            setOnErrorListener { _, _, _ ->
                                dispatch(VideoEvent.Error)
                                true
                            }
                            setVideoPath(shown.path)
                            view = this
                        }
                    },
                    modifier = Modifier.fillMaxWidth().aspectRatio(ratio.coerceIn(0.5f, 2.4f)),
                )
            }
            if (!playing) {
                Box(
                    Modifier.size(56.dp).clip(CircleShape).background(colors.surfacePage.copy(alpha = 0.8f)),
                    contentAlignment = Alignment.Center,
                ) {
                    if (loading) CircularProgressIndicator(Modifier.size(22.dp), color = colors.accent, trackColor = colors.hairline, strokeWidth = 2.dp)
                    else TsukaimaIcon(IconName.PlayArrow, contentDescription = null, size = 28.dp, tint = colors.ink1)
                }
            }
        }
        if (shown != null && duration > 0) {
            Row(
                Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                ProgressLine(position.toFloat() / duration, Modifier.weight(1f))
                Text("${clock(position)} / ${clock(duration)}", style = TsukaimaType.caption, color = colors.ink3, maxLines = 1)
            }
        }
        if (phase == VideoPhase.Failed) {
            Text("Couldn’t play this video", style = TsukaimaType.caption, color = colors.danger, modifier = Modifier.padding(start = 12.dp, top = 8.dp))
        }
    }
}
