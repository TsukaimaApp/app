package app.tsukaima.assist

import android.Manifest
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.graphics.get
import androidx.core.graphics.scale
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filter
import android.graphics.Bitmap
import androidx.activity.viewModels
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import app.tsukaima.domain.assist.AssistSheet
import app.tsukaima.domain.assist.AssistSheetPolicy
import app.tsukaima.domain.assist.Frame
import app.tsukaima.domain.assist.ScreenAsk
import app.tsukaima.domain.assist.ScreenAskEffect
import app.tsukaima.domain.assist.ScreenAskEvent
import app.tsukaima.domain.assist.ScreenAskState
import app.tsukaima.domain.assist.ScreenShot
import app.tsukaima.domain.assist.SheetPhase
import app.tsukaima.domain.assist.SheetRedirect
import app.tsukaima.domain.assist.SheetStart
import app.tsukaima.domain.chat.awaitsUser
import app.tsukaima.ui.chat.FileInfo
import app.tsukaima.ui.chat.PickedFile
import app.tsukaima.ui.chat.ScreenPicture
import app.tsukaima.MainActivity
import app.tsukaima.TsukaimaApp
import app.tsukaima.data.prefs.Settings
import app.tsukaima.di.AppContainer
import app.tsukaima.domain.voice.VoiceMode
import app.tsukaima.domain.voice.VoicePhase
import app.tsukaima.domain.voice.VoiceState
import app.tsukaima.notifications.ApprovalNotifier
import app.tsukaima.notifications.DeepLink
import app.tsukaima.ui.chat.ChatUiState
import app.tsukaima.ui.chat.ChatViewModel
import app.tsukaima.ui.chat.ContainerChatBackend
import app.tsukaima.ui.theme.TsukaimaTheme
import app.tsukaima.ui.theme.isDarkTheme
import app.tsukaima.ui.voice.AssistOverlay

/**
 * The device-assistant sheet ([AssistOverlay]) in a translucent window over the current app, started by
 * [TsukaimaVoiceSession]. `ACTION_ASSIST` is only an entry point (any app can send it), never a source of trust. A
 * trusted launch ([AssistLaunch]: it carries the session's nonce) opens voice mode in [VoiceMode.Assist], listening, on
 * the chat the sheet used within the last half hour ([AssistSessionPolicy]), else a new one. Any other launch shows the
 * sheet at rest and creates no chat until the indicator is tapped, then a new one that listens. The microphone is
 * asked before voice starts. A second assistant gesture while the sheet is open ([onNewIntent]) listens again; its
 * screenshot is kept only after a turned screen dropped the first picture (D9), and shows the sheet itself. Back, a
 * tap on the scrim, a swipe down and leaving it (`noHistory`) close it; "Continue in Tsukaima", the Open and Keyboard
 * icons and any approval the turn needs open the app on the chat; a phone access request is the one request answered
 * in the sheet itself, on its compact card (D10), and only once the sheet is open on a chat. Never shown over the lock
 * screen: a launch while the keyguard is locked (first launch or [onNewIntent]) finishes at once, no keyguard
 * dismissal is asked for, and the sheet finishes whenever it stops (a screen lock included), except across a
 * configuration change.
 */
class AssistActivity : ComponentActivity() {
    private lateinit var container: AppContainer

    /** Decided per launch (kept across recreation), see [AssistLaunch]; a later trusted gesture ([onNewIntent]) sets it. */
    private var trusted by mutableStateOf(false)

    /** The chat's stored id once it has one, for [openApp]. */
    private var storedSessionId: String? = null

    /** The sheet's chat once created, for [onNewIntent]. */
    private var chat: ChatViewModel? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (keyguardLocked()) {
            AssistCapture.clear()
            finish() // nothing on the lock screen
            return
        }
        container = (application as TsukaimaApp).container
        val nonce = intent?.getStringExtra(AssistNonce.EXTRA)
        trusted = savedInstanceState?.getBoolean(STATE_TRUSTED)
            ?: (AssistLaunch.trust(AssistNonce.consume(nonce)) == AssistLaunch.Trusted)
        // The screenshot the session left for this launch (Read the screen): only a trusted launch has one. Across a
        // rotation the picture already lives in [AssistScreen], which drops it if it no longer fits the window (D9).
        if (savedInstanceState == null) {
            screen.hold(if (trusted) AssistCapture.take(nonce) else null.also { AssistCapture.clear() })
        } else {
            val (w, h) = windowSize()
            screen.resized(w, h)
        }
        setContent {
            val settings by container.settings.collectAsStateWithLifecycle()
            val dark = isDarkTheme(settings?.theme)
            // The navigation bar follows the app's Theme setting, not the system's night mode: the sheet runs
            // under it. The status bar keeps the default, since it sits over the other app under the scrim.
            LaunchedEffect(dark) {
                val style = if (dark) SystemBarStyle.dark(Color.TRANSPARENT) else SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                enableEdgeToEdge(navigationBarStyle = style)
            }
            TsukaimaTheme(darkTheme = dark, dynamicColor = settings?.materialYou == true) {
                AssistContent(settings)
            }
        }
    }

    /** The assistant gesture again while the sheet is open (`singleTask`): a trusted one listens again. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (keyguardLocked()) {
            finish() // nothing on the lock screen, whatever the launch carries
            return
        }
        val nonce = intent.getStringExtra(AssistNonce.EXTRA)
        if (!AssistNonce.consume(nonce)) return
        trusted = true // a sheet still at rest creates its chat now, trusted
        // This gesture's screenshot shows the sheet itself (the scrim and the sheet are in it): the first picture
        // stays. Only once a turned screen dropped that picture (Changed, D9) is the new one taken, so circling is on
        // again, as the sheet's line promised.
        if (screen.state.value == ScreenAskState.Changed) screen.hold(AssistCapture.take(nonce)) else AssistCapture.clear()
        val vm = chat ?: return
        if (vm.state.value.voice?.phase == VoicePhase.Idle) vm.tapVoiceIndicator()
    }

    /** The sheet never outlives leaving it, a screen lock included (`noHistory` does too; this makes it explicit). */
    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) finish()
    }

    /**
     * Every way out (back, the scrim, End, opening the app, leaving): a live conversation never outlives the sheet,
     * and a picture not yet sent never leaves the phone. Done here, not in [onStop], which Android may run seconds
     * later while the session is still billed and the microphone open.
     */
    override fun finish() {
        if (this::container.isInitialized) {
            chat?.closeVoice()
            screen.close()
        }
        super.finish()
    }

    /** The picture of the screen and what became of it; outlives a rotation, not the sheet. */
    private val screen: AssistScreen by viewModels()

    private fun keyguardLocked() = getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true

    /** This window's size in pixels (before Android 11, the display's size as the app sees it). */
    private fun windowSize(): Pair<Int, Int> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            windowManager.currentWindowMetrics.bounds.let { it.width() to it.height() }
        } else {
            resources.displayMetrics.let { it.widthPixels to it.heightPixels }
        }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_TRUSTED, trusted)
    }

    /** The sheet's outer level ([AssistSheet.phase]): no chat yet, so the chat's own facts are read inside [AssistChat]. */
    @Composable
    private fun AssistContent(settings: Settings?) {
        // Nothing until settings load (a few ms): the session to resume depends on them.
        // The app lock covers this sheet too: while the app is locked it shows no chat. The gesture opens
        // the app instead, where the lock screen asks for the unlock.
        // Judged now, not from the last time the app was opened: it may have been away past its wait since.
        val locked = settings != null && remember(settings.appLock, settings.appLockAfterSeconds) {
            settings.appLock && container.appLock.lockedNow(settings.appLockAfterSeconds)
        }
        // An untrusted launch creates no Hermes session until the user taps the indicator.
        var tapped by rememberSaveable { mutableStateOf(false) }
        val phase = AssistSheet.phase(
            loaded = settings != null, appLocked = locked, onboarded = settings?.onboarded == true, trusted = trusted,
            tapped = tapped, voiceOpen = false, wasOpen = false, micGranted = false,
        )
        if (phase != SheetPhase.Loading && phase !is SheetPhase.Redirect) BackHandler { finish() }
        when (phase) {
            SheetPhase.Loading -> Unit
            is SheetPhase.Redirect -> LaunchedEffect(phase.target) {
                when (phase.target) {
                    SheetRedirect.Lock -> {
                        startActivity(Intent(this@AssistActivity, app.tsukaima.MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        finish()
                    }
                    SheetRedirect.Onboarding -> openApp() // not signed in yet: onboarding is in the app
                }
            }
            SheetPhase.AtRest -> AssistOverlay(
                state = ChatUiState(),
                voice = VoiceState(phase = VoicePhase.Idle),
                onKeyboard = ::openApp,
                onOpenApp = ::openApp,
                onTap = { tapped = true },
                onDismiss = ::finish,
                canOpenApp = false,
            )
            // One call site for every phase with a chat: its view model, saved flags and effects outlive their changes.
            SheetPhase.AskingMic, SheetPhase.Starting, SheetPhase.Open, SheetPhase.Ended ->
                AssistChat(settings ?: return, listen = trusted || tapped)
        }
    }

    @Composable
    private fun AssistChat(settings: Settings, listen: Boolean) {
        val backend = remember { ContainerChatBackend(container) }
        // One chat per activity; the resumed id is read once, with the view model (kept to forget it if that chat no
        // longer opens). An untrusted launch never resumes the assist chat.
        val resume = rememberSaveable {
            mutableStateOf(if (trusted) AssistSessionPolicy.sessionToResume(settings, System.currentTimeMillis()) else null)
        }.value
        val vm: ChatViewModel = viewModel(
            key = "assist-chat",
            factory = viewModelFactory {
                initializer {
                    ChatViewModel(backend, resume, sharing = false) // never the last chat, never takes shares
                }
            },
        )
        SideEffect { chat = vm }
        // The voice controller outlives a configuration change, so it reaches this activity only through a flag.
        val bridge: AssistBridge = viewModel { AssistBridge() }
        val state by vm.state.collectAsStateWithLifecycle()

        val stored = state.chat.storedSessionId
        var persisted by rememberSaveable { mutableStateOf<String?>(null) }
        LaunchedEffect(stored, trusted) {
            storedSessionId = stored
            // Once per chat id and activity (not again on rotation); an untrusted launch's chat is not remembered.
            if (trusted && stored != null && stored != persisted) {
                persisted = stored
                val now = System.currentTimeMillis()
                backend.updateSettings { it.copy(assistSessionId = stored, assistSessionAt = now) }
            }
        }
        // The remembered chat does not open with Hermes connected (deleted, another server): the next gesture starts a
        // new chat instead of this failed one for the rest of the half hour.
        val openError = state.openError
        LaunchedEffect(openError, resume) {
            if (openError != null && resume != null) backend.updateSettings { AssistSessionPolicy.forget(it, resume) }
        }
        LaunchedEffect(bridge) { bridge.openApp.filter { it }.collect { openApp() } }

        // The view model waits for a resumed chat's history before voice starts.
        val startVoice = {
            vm.openVoice(VoiceMode.Assist, onApprovalNeeded = { bridge.openApp.value = true }, listen = listen, allowLive = trusted)
        }
        var started by rememberSaveable { mutableStateOf(false) }
        // Voice was open, then went (live voice ended from its notification, or Hermes unreachable): the sheet closes
        // instead of staying an invisible window that takes every touch. Saved, so a rotation in between does not
        // start voice again. Read again when the effect runs: a live start failure clears voice only until the phone
        // voice takes over.
        var voiceShown by rememberSaveable { mutableStateOf(false) }
        val voiceOpen = state.voice != null
        LaunchedEffect(voiceOpen) {
            if (voiceOpen) {
                voiceShown = true
            } else if (voiceShown && vm.state.value.voice == null && !isFinishing) {
                // The app's own toast host is not in this window.
                Toast.makeText(this@AssistActivity, "Voice ended", Toast.LENGTH_SHORT).show()
                finish()
            }
        }
        val mic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startVoice()
            } else {
                // The app's own toast host is not in this window and would vanish with it.
                Toast.makeText(this@AssistActivity, "Microphone access is needed for voice mode", Toast.LENGTH_SHORT).show()
                finish()
            }
        }
        // This chat's phase ([AssistSheet.phase]): it exists only past AtRest, so the sheet is loaded, unlocked and
        // onboarded here, and `listen` is `trusted || tapped`.
        fun phase(voiceOpen: Boolean, micGranted: Boolean) = AssistSheet.phase(
            loaded = true, appLocked = false, onboarded = true, trusted = trusted, tapped = listen,
            voiceOpen = voiceOpen, wasOpen = voiceShown, micGranted = micGranted,
        )
        LaunchedEffect(Unit) {
            val granted = ContextCompat.checkSelfPermission(this@AssistActivity, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            // Restored after process death: the new view model has no voice yet. (A pending permission request
            // answers through `mic`; voice that was open and went closes the sheet above.)
            val start = AssistSheet.firstStart(phase(vm.state.value.voice != null, granted), started)
            started = true
            when (start) {
                SheetStart.Voice -> startVoice()
                SheetStart.AskMic -> mic.launch(Manifest.permission.RECORD_AUDIO)
                null -> Unit
            }
        }

        // The sheet's own model, once its chat has a live session.
        val live = state.chat.liveSessionId
        LaunchedEffect(live, settings.assistModel) {
            val model = settings.assistModel
            if (live != null && model != null) vm.applyAssistModel(model)
        }
        // A request card in live voice: the phone voice hands off through its controller, the live voice only says so.
        LaunchedEffect(state.status.awaitsUser, state.voice?.live != null) {
            if (state.status.awaitsUser && state.voice?.live != null) openApp()
        }

        // Only Open draws the sheet: Starting and AskingMic wait for voice, Ended is closed by the effect above. The
        // permission never outranks open voice, so it is not read here.
        val voice = state.voice
        if (phase(voiceOpen = voice != null, micGranted = false) != SheetPhase.Open || voice == null) return
        // Phone access: its open request is answered on the sheet's compact card (never at rest, never while locked).
        val phonePrompt = container.devices.state.collectAsStateWithLifecycle().value.prompt
        val shot by screen.shot.collectAsStateWithLifecycle()
        val thumbnail by screen.thumbnail.collectAsStateWithLifecycle()
        val asking by screen.state.collectAsStateWithLifecycle()
        // Speaking without a circle sends the whole screen with what is said: taken when that turn is sent. After a
        // failed upload too, so the next spoken turn tries again.
        val held = asking == ScreenAskState.Held || asking is ScreenAskState.Failed
        LaunchedEffect(held) { vm.offerScreen(if (held) screen::whole else null) }
        // Keep the screen on while the sheet listens, thinks or speaks; a resting sheet lets it sleep.
        val awake = voice.phase != VoicePhase.Idle
        DisposableEffect(awake) {
            if (awake) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            onDispose { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        }
        AssistOverlay(
            state = state,
            voice = voice,
            onKeyboard = ::openApp,
            onOpenApp = ::openApp,
            // A resumed chat still running an earlier turn: a tap stops it, and the sheet then listens.
            onTap = { if (AssistSessionPolicy.tapStopsTurn(voice, state.chat)) vm.interrupt() else vm.tapVoiceIndicator() },
            onDismiss = ::finish,
            // Without a stored id the app would open some other chat.
            canOpenApp = stored != null,
            shot = shot,
            screen = asking,
            thumbnail = thumbnail,
            onFrame = { frame, w, h -> screen.circled(frame, w, h)?.let { (image, interrupt) -> vm.sendScreenPart(image, interrupt) } },
            onEnd = ::finish,
            phonePrompt = phonePrompt,
            onPhoneChoice = container.devices::answer,
        )
    }

    /** Opens Tsukaima on this chat (the app's composer takes over) and closes the sheet. */
    private fun openApp() {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(ApprovalNotifier.EXTRA_OPEN_SCREEN, ApprovalNotifier.SCREEN_CHAT)
        storedSessionId?.let { intent.putExtra(DeepLink.EXTRA_SESSION_ID, it) }
        startActivity(intent)
        finish()
    }

    private companion object {
        const val STATE_TRUSTED = "assist_trusted"
    }
}

/**
 * The picture of the screen for one sheet: held in memory as a software copy, cropped and encoded only when the
 * user circles a part or speaks ([ScreenAsk] decides), and recycled when the sheet closes. The holder of [ScreenAsk]:
 * one [state] and one [dispatch]; every picture handed to the chat reports its upload back as [ScreenAskEvent.Delivered]
 * or [ScreenAskEvent.DeliveryFailed] under its own attempt number. Main thread only; fields unguarded.
 */
class AssistScreen : ViewModel() {
    private var bitmap: Bitmap? = null
    private val _state = MutableStateFlow<ScreenAskState>(ScreenAskState.None)
    val state: StateFlow<ScreenAskState> = _state.asStateFlow()

    /** The last attempt number issued; never reset, so an outcome from before a [hold] or [close] stays stale. */
    private var attempts = 0
    private val _shot = MutableStateFlow<ImageBitmap?>(null)
    val shot: StateFlow<ImageBitmap?> = _shot.asStateFlow()
    private val _thumbnail = MutableStateFlow<ImageBitmap?>(null)
    val thumbnail: StateFlow<ImageBitmap?> = _thumbnail.asStateFlow()

    /** The held picture's size in pixels, for [resized]; 0 × 0 without one. */
    private var pictureW = 0
    private var pictureH = 0

    /**
     * A new gesture's picture (null: none arrived, or reading the screen is off). Replaces the one before; the start
     * entry of [ScreenAsk], so it is also the way out of [ScreenAskState.Changed].
     */
    fun hold(picture: Bitmap?) {
        release()
        // Android hands over a hardware bitmap, which can be neither read nor cropped.
        val copy = picture?.let {
            try {
                it.copy(Bitmap.Config.ARGB_8888, false)
            } catch (e: RuntimeException) {
                null
            } finally {
                it.recycle()
            }
        }
        bitmap = copy
        pictureW = copy?.width ?: 0
        pictureH = copy?.height ?: 0
        val blank = copy != null &&
            ScreenShot.isBlank(ScreenShot.samplePoints(copy.width, copy.height).map { (x, y) -> copy[x, y] }.toIntArray())
        _shot.value = copy?.takeUnless { blank }?.asImageBitmap()
        _thumbnail.value = null
        _state.value = ScreenAsk.start(captured = copy != null, blank = blank)
    }

    /** A finished circle or a corrected frame, measured on a layer of [layerW] × [layerH]: the part to send, if any. */
    fun circled(frame: Frame, layerW: Float, layerH: Float): Pair<ScreenPicture, Boolean>? {
        val source = bitmap ?: return null
        val attempt = ++attempts
        for (effect in dispatch(ScreenAskEvent.Circled(frame, attempt))) when (effect) {
            is ScreenAskEffect.SendPart -> {
                val crop = AssistSheetPolicy.crop(effect.frame, layerW, layerH, source.width, source.height)
                val part = Bitmap.createBitmap(source, crop.x, crop.y, crop.width, crop.height)
                _thumbnail.value = part.asImageBitmap()
                return ScreenPicture(jpeg(part), outcome(attempt)) to effect.interruptRunning
            }
            ScreenAskEffect.AttachWhole -> Unit // a circle never asks for it
        }
        return null
    }

    /** A spoken turn is being sent: the whole screen to go with it, unless a part already went. */
    fun whole(): ScreenPicture? {
        val source = bitmap ?: return null
        val attempt = ++attempts
        for (effect in dispatch(ScreenAskEvent.Spoke(attempt))) when (effect) {
            ScreenAskEffect.AttachWhole -> {
                _thumbnail.value = source.asImageBitmap()
                return ScreenPicture(jpeg(source), outcome(attempt))
            }
            is ScreenAskEffect.SendPart -> Unit // a spoken turn never asks for it
        }
        return null
    }

    /**
     * After a configuration change, the window is [windowW] × [windowH]: if it no longer fits the picture
     * ([AssistSheetPolicy.screenChanged]: it turned, or changed its shape), the picture and its selection are dropped
     * and the sheet says so ([ScreenAskState.Changed], D9). A recreation that keeps the size keeps the picture.
     */
    fun resized(windowW: Int, windowH: Int) {
        if (!AssistSheetPolicy.screenChanged(pictureW, pictureH, windowW, windowH)) return
        dispatch(ScreenAskEvent.ScreenChanged)
        if (_state.value == ScreenAskState.Changed) release()
    }

    /** The sheet is closing: nothing more is sent and the picture is freed. */
    fun close() {
        dispatch(ScreenAskEvent.Closed)
        release()
    }

    /** Where the chat reports the upload of try [attempt]; a stale one changes nothing ([ScreenAsk.next]). */
    private fun outcome(attempt: Int): (Boolean) -> Unit = { delivered ->
        dispatch(if (delivered) ScreenAskEvent.Delivered(attempt) else ScreenAskEvent.DeliveryFailed(attempt))
    }

    /** Computes [event]'s step, publishes its state, and returns its effects for the caller to run in order. */
    private fun dispatch(event: ScreenAskEvent): List<ScreenAskEffect> {
        var effects = emptyList<ScreenAskEffect>()
        _state.update { now -> ScreenAsk.next(now, event).also { effects = it.effects }.state }
        return effects
    }

    override fun onCleared() = release()

    private fun release() {
        pictureW = 0
        pictureH = 0
        _shot.value = null
        _thumbnail.value = null
        bitmap = null // not recycled: a frame still drawing it would crash; the collector frees it
    }

    private fun jpeg(source: Bitmap): PickedFile {
        // Scaled and compressed when it is read, which the sender does off the main thread.
        val bytes by lazy {
            val (w, h) = AssistSheetPolicy.scale(source.width, source.height)
            val scaled = if (w == source.width && h == source.height) source else source.scale(w, h)
            ByteArrayOutputStream().also { scaled.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
        }
        return object : PickedFile {
            override fun describe() = FileInfo("screen.jpg", "image/jpeg", bytes.size.toLong())
            override fun open() = bytes.inputStream()
        }
    }
}

/** Survives configuration changes with the chat: the voice controller's "open the app" request, for the live activity. */
private class AssistBridge : ViewModel() {
    val openApp = MutableStateFlow(false)
}
