package app.tsukaima.ui.settings

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.contentOrNull
import app.tsukaima.domain.assist.AssistModel
import app.tsukaima.data.ConnectionManager
import app.tsukaima.data.HermesRepository
import app.tsukaima.data.api.ApiException
import app.tsukaima.data.api.AuthException
import app.tsukaima.data.api.CleartextGuard
import app.tsukaima.data.api.ModelOptionsDto
import app.tsukaima.data.api.PairingDto
import app.tsukaima.data.api.ProfileDto
import app.tsukaima.data.api.SkillDto
import app.tsukaima.data.api.ToolsetDto
import app.tsukaima.data.api.userMessage
import app.tsukaima.data.prefs.CredentialStore
import app.tsukaima.data.prefs.NotificationPrefs
import app.tsukaima.data.prefs.ServerUrl
import app.tsukaima.data.prefs.Settings
import app.tsukaima.data.prefs.SettingsStore
import app.tsukaima.data.prefs.ThemeMode
import app.tsukaima.data.prefs.VoiceProcessing
import app.tsukaima.device.DeviceController
import app.tsukaima.device.DeviceUiState
import app.tsukaima.domain.device.Capability
import app.tsukaima.diagnostics.CrashRecord
import app.tsukaima.domain.voice.VoiceLanguage
import java.io.IOException
import java.util.Locale

/** One pending or approved pairing entry, flattened from the API's loosely typed objects. */
data class PairingEntry(
    val platform: String,
    /** Display name of the person (falls back to the user id). */
    val who: String,
    /** Pending: the request id to approve. Approved: empty. */
    val requestId: String,
    /** The platform user id: shown in a pending card's code slot, and what revoke needs. */
    val userId: String,
)

/**
 * Where a Settings section that Hermes fills (Model, Skills, Toolsets, Pairing) stands, so the page can tell three
 * cases apart that an empty list alone cannot: not loaded yet (signed out, a new profile, the first load still
 * running), the load failed ("Couldn't load." with Retry), and loaded but empty ("Nothing here yet."). A reload that
 * fails over a section that had loaded keeps [Loaded] and its rows.
 */
enum class RemoteLoad { NotLoaded, Failed, Loaded }

/** [RemoteLoad.Failed] after a failed load, unless an earlier load filled the section: its rows stay. */
private fun RemoteLoad.afterFailure() = if (this == RemoteLoad.Loaded) this else RemoteLoad.Failed

/**
 * Everything the Settings screen shows. [serverUrl], [username] and [password] are the form's current
 * input; [storedUrl] is what the app is actually signed in to. [password] is never filled from storage:
 * [passwordSaved] only says one exists.
 */
data class SettingsUiState(
    val serverUrl: String = "",
    val username: String = "",
    val password: String = "",
    val passwordSaved: Boolean = false,
    val storedUrl: String = "",
    val signingIn: Boolean = false,
    val signInError: String? = null,
    val testing: Boolean = false,
    /** The last [SettingsViewModel.testConnection]'s answer, for the URL now in the field; editing the URL drops it. */
    val testResult: String? = null,
    val profiles: List<ProfileDto> = emptyList(),
    val profile: String = "default",
    /** (provider, model) pairs of the current provider. */
    val models: List<Pair<String, String>> = emptyList(),
    val model: String? = null,
    val skills: List<SkillDto> = emptyList(),
    val toolsets: List<ToolsetDto> = emptyList(),
    val pairing: PairingDto? = null,
    val pendingPairing: List<PairingEntry> = emptyList(),
    val approvedPairing: List<PairingEntry> = emptyList(),
    val usage: String? = null,
    /** How the last load of [models], [skills], [toolsets] and the pairing lists went; see [RemoteLoad]. */
    val modelsLoad: RemoteLoad = RemoteLoad.NotLoaded,
    val skillsLoad: RemoteLoad = RemoteLoad.NotLoaded,
    val toolsetsLoad: RemoteLoad = RemoteLoad.NotLoaded,
    val pairingLoad: RemoteLoad = RemoteLoad.NotLoaded,
    val theme: ThemeMode = ThemeMode.System,
    val materialYou: Boolean = false,
    val simulateOffline: Boolean = false,
    /** The "Sign out?" confirmation is showing. */
    val confirmSignOut: Boolean = false,
    val signingOut: Boolean = false,
    val notifications: NotificationPrefs = NotificationPrefs(),
    /** The approved pairing whose "Revoke?" confirmation is showing. */
    val confirmRevoke: PairingEntry? = null,
    /** Tsukaima holds the device's assistant role (read by the screen on resume; the role needs a Context). */
    val assistantRoleHeld: Boolean = false,
    /** The voice language setting (BCP-47 tag); null = system default. */
    val voiceLanguage: String? = null,
    /**
     * The voice language picker's options, "System default" first: device locales and the fallback list at start,
     * the full list (with the TTS engine's languages) once the sheet opened.
     */
    val voiceLanguages: List<VoiceLanguage> = emptyList(),
    /** Where voice mode recognises speech and speaks replies. */
    val voiceProcessing: VoiceProcessing = VoiceProcessing.Phone,
    val appLock: Boolean = false,
    val appLockAfterSeconds: Int = app.tsukaima.data.prefs.Settings.DEFAULT_APP_LOCK_AFTER_SECONDS,
    /** [app.tsukaima.data.prefs.Settings.offlineSendMinutes]. */
    val offlineSendMinutes: Int = app.tsukaima.data.prefs.Settings.DEFAULT_OFFLINE_SEND_MINUTES,
    /** The GPT-Live voice setting ([app.tsukaima.data.prefs.Settings.liveVoice]). */
    val liveVoice: Boolean = true,
    /** The assistant sheet's own model ([app.tsukaima.data.prefs.Settings.assistModel]); null = as new chats. */
    val assistModel: AssistModel? = null,
    /** [app.tsukaima.data.prefs.Settings.readScreen]. */
    val readScreen: Boolean = false,
    /** What the server says about GPT-Live, once asked; empty until then. */
    val liveVoiceCaption: String = "",
    /** The server's speech-to-text provider (`/api/audio/voice-config`), once probed; null = unknown or none. */
    val sttProvider: String? = null,
    /** The server's text-to-speech provider (`/api/audio/voice-config`), once probed; null = unknown or not named. */
    val ttsProvider: String? = null,
    /** The crash recorded on an earlier run: Settings shows "The app crashed last time" while set. */
    val lastCrash: CrashRecord? = null,
    /** A problem report is being built (logcat runs for up to a few seconds). */
    val reporting: Boolean = false,
    /** Phone access: what the agent may ask this phone for ([DeviceController.state]). */
    val phone: DeviceUiState = DeviceUiState(),
    /** A Phone access switch is being turned on or off (Hermes is being told). */
    val phoneBusy: Boolean = false,
) {
    /** The URL field was edited to a different server than the one signed in to, and not yet signed in again. */
    val urlChangedWithoutSignIn: Boolean
        get() = storedUrl.isNotEmpty() && serverUrl.isNotBlank() &&
            (ServerUrl.normalize(serverUrl) ?: serverUrl) != storedUrl

    /**
     * An account operation (sign-in or sign-out) is running. The two are one flag in effect: each is refused while
     * either runs, since a sign-out landing under a sign-in (or the reverse) leaves the stored credentials and the
     * form disagreeing about who is signed in.
     */
    val accountBusy: Boolean
        get() = signingIn || signingOut
}

class SettingsViewModel(
    private val repo: HermesRepository,
    private val settings: SettingsStore,
    private val creds: CredentialStore,
    private val connection: ConnectionManager,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** App-wide sign-out side effects beyond the repository: notifications, the foreground service. */
    private val onSignedOut: () -> Unit = {},
    /** Shows a transient message (the app's toast). */
    private val toast: (String) -> Unit = {},
    /**
     * The voice language picker's options (`AppContainer.voiceLanguages`), read on [io]: without the TTS engine's
     * languages (`false`, cheap) at start for the row's label, with them (`true`) when the sheet opens.
     */
    private val voiceLanguages: (includeEngine: Boolean) -> List<VoiceLanguage> = { emptyList() },
    /** Builds the problem report (`Diagnostics.buildReport`); blocking, run on [io]. */
    private val buildReport: () -> String = { "" },
    /** Writes report text as file `name` into the phone's Downloads; blocking, run on [io]. Throws when it cannot. */
    private val saveReport: (name: String, text: String) -> Unit = { _, _ -> },
    private val clock: () -> Long = System::currentTimeMillis,
    /** The crash recorded on an earlier run (`Diagnostics.lastCrash`); blocking, run on [io]. */
    private val lastCrash: () -> CrashRecord? = { null },
    /** Forgets the recorded crash (`Diagnostics.clearCrash`); blocking, run on [io]. */
    private val clearCrash: () -> Unit = {},
    /** Phone access; null where there is none (tests of other pages). */
    private val devices: DeviceController? = null,
) : ViewModel() {
    private val _state = MutableStateFlow(SettingsUiState())
    val state: StateFlow<SettingsUiState> = _state.asStateFlow()

    private var seeded = false

    private val _signedIn = Channel<Unit>(Channel.CONFLATED)

    /** One event per successful [signIn]; the screen decides whether that means leaving first-run. */
    val signedIn: Flow<Unit> = _signedIn.receiveAsFlow()

    private val _signedOut = Channel<Unit>(Channel.CONFLATED)

    /** One event per [signOut]; the app routes to Onboarding. */
    val signedOut: Flow<Unit> = _signedOut.receiveAsFlow()

    private val _reports = Channel<ReportShare>(Channel.BUFFERED)

    /**
     * One finished problem report per [reportProblem], sent only while the screen that asked is resumed; the screen
     * collects it while resumed, [claimReport]s it and opens the share sheet with it.
     */
    val reports: Flow<ReportShare> = _reports.receiveAsFlow()

    /** Ids for [reportProblem] requests. */
    private var reportRequests = 0L

    /** The report request the resumed screen is waiting for; cleared when the screen pauses or leaves. */
    private var liveReport: ReportRequest? = null

    /** The settings screen is resumed ([setReportsResumed]). */
    private var reportsResumed = false

    init {
        devices?.let { d -> viewModelScope.launch { d.state.collect { phone -> _state.update { it.copy(phone = phone) } } } }
        viewModelScope.launch {
            val crash = withContext(io) { runCatching(lastCrash).getOrNull() }
            _state.update { it.copy(lastCrash = crash) }
        }
        viewModelScope.launch {
            val options = withContext(io) { voiceLanguages(false) }
            _state.update { if (it.voiceLanguages.isEmpty()) it.copy(voiceLanguages = options) else it } // the sheet's list wins
        }
        viewModelScope.launch {
            settings.settings.collect { s ->
                val firstLoad = !seeded
                seeded = true
                _state.update {
                    it.copy(
                        storedUrl = s.serverUrl,
                        profile = s.profile,
                        model = s.model ?: it.model,
                        theme = s.theme,
                        materialYou = s.materialYou,
                        notifications = s.notifications,
                        voiceLanguage = s.voiceLanguage,
                        voiceProcessing = s.voiceProcessing,
                        offlineSendMinutes = s.offlineSendMinutes,
                        appLock = s.appLock,
                        appLockAfterSeconds = s.appLockAfterSeconds,
                        liveVoice = s.liveVoice,
                        assistModel = s.assistModel,
                        readScreen = s.readScreen,
                        // Seed the form once; later emissions (our own writes) must not clobber typing.
                        serverUrl = if (firstLoad && it.serverUrl.isEmpty()) s.serverUrl else it.serverUrl,
                        username = if (firstLoad && it.username.isEmpty()) s.username else it.username,
                    )
                }
                if (firstLoad) {
                    val saved = withContext(io) { creds.password() != null }
                    _state.update { it.copy(passwordSaved = saved) }
                    if (saved && s.serverUrl.isNotEmpty()) reload()
                }
            }
        }
        viewModelScope.launch { connection.simulateOffline.collect { v -> _state.update { it.copy(simulateOffline = v) } } }
        // Hermes came back (unreachable -> reachable): the server-backed pages reload, since a load made while it was
        // unreachable kept every list empty. The load waits for a profile write in flight, as [setProfile]'s does.
        viewModelScope.launch {
            connection.hermes.map { it.reachable }.distinctUntilChanged().drop(1).filter { it }.collect { retryRemote() }
        }
    }

    // ---- form ----------------------------------------------------------------------------

    /** A different URL also drops [SettingsUiState.testResult]: it answered for the URL that was there before. */
    fun setServerUrl(v: String) = _state.update {
        it.copy(serverUrl = v, signInError = null, testResult = if (v == it.serverUrl) it.testResult else null)
    }
    fun setUsername(v: String) = _state.update { it.copy(username = v, signInError = null) }
    fun setPassword(v: String) = _state.update { it.copy(password = v, signInError = null) }

    /**
     * Health check against the form's server; the result is "Hermes <version>" or the error text. An HTTP refusal
     * (e.g. the Host guard's 400) shows the server's reason; only a failure with no reply is "Can't reach". A result
     * that lands after the URL field changed is dropped: it would be shown under a URL it never tested.
     */
    fun testConnection() {
        if (_state.value.testing) return
        _state.update { it.copy(testing = true, testResult = null) }
        viewModelScope.launch {
            val input = _state.value.serverUrl
            val target = ServerUrl.normalize(input)
            val text = if (target == null) {
                "Enter a valid server URL"
            } else if (CleartextGuard.refuses(target)) {
                CleartextGuard.MESSAGE
            } else {
                repo.health(target).fold(
                    onSuccess = { h -> if (h.version.isNullOrBlank()) "Hermes reachable" else "Hermes ${h.version}" },
                    onFailure = { e -> refusalText(e)?.let { "Hermes at $target answered: $it" } ?: "Can't reach Hermes at $target" },
                )
            }
            _state.update { it.copy(testing = false, testResult = if (it.serverUrl == input) text else null) }
        }
    }

    /** UI entry point; see [signIn]. */
    fun onSignIn() {
        viewModelScope.launch { signIn() }
    }

    /**
     * Signs in with the form's values. Nothing is saved unless the server accepts them (see
     * [HermesRepository.signIn]). Failure leaves [SettingsUiState.signInError] set and the form intact. Refused
     * while a sign-in or a sign-out runs ([SettingsUiState.accountBusy]).
     */
    suspend fun signIn(): Result<Unit> {
        val s = _state.value
        if (s.signingIn) return Result.failure(IllegalStateException("Sign-in already in progress"))
        if (s.signingOut) return Result.failure(IllegalStateException("Sign-out in progress"))
        if (s.password.isEmpty()) {
            val e = IllegalArgumentException("Enter your password")
            _state.update { it.copy(signInError = e.message) }
            return Result.failure(e)
        }
        if (ServerUrl.normalize(s.serverUrl)?.let(CleartextGuard::refuses) == true) {
            _state.update { it.copy(signInError = CleartextGuard.MESSAGE) }
            return Result.failure(CleartextGuard.refused())
        }
        _state.update { it.copy(signingIn = true, signInError = null) }
        val result = repo.signIn(s.serverUrl, s.username, s.password)
        result.onSuccess {
            // The address actually saved: a pasted dashboard page can have become its server's root (repo.signIn).
            val saved = settings.settings.first().serverUrl
            _state.update {
                it.copy(
                    signingIn = false,
                    password = "",
                    passwordSaved = true,
                    serverUrl = saved,
                    storedUrl = saved,
                )
            }
            _signedIn.trySend(Unit)
            reload()
        }.onFailure { e ->
            _state.update { it.copy(signingIn = false, signInError = signInErrorText(e, s.serverUrl)) }
        }
        return result
    }

    private fun signInErrorText(e: Throwable, url: String): String = when {
        e is AuthException -> e.message ?: "Authentication failed"
        e is IllegalArgumentException -> "Enter a valid server URL"
        e.message == CleartextGuard.MESSAGE -> CleartextGuard.MESSAGE
        else -> refusalText(e)?.let { "Sign-in refused: $it" } ?: "Can't reach Hermes at ${ServerUrl.normalize(url) ?: url}"
    }

    /**
     * The server's reason when [e] is an HTTP refusal (a 4xx/5xx [ApiException]: 429 rate limit, 404 no password
     * provider, 400 Host guard, 503), else null: the server answered, so "Can't reach" would send the user
     * checking the tunnel instead.
     */
    private fun refusalText(e: Throwable): String? = (e as? ApiException)?.takeIf { it.code in 400..599 }?.userMessage()

    fun askSignOut(show: Boolean) = _state.update { it.copy(confirmSignOut = show) }

    /**
     * Signs out ([HermesRepository.signOut]: credentials cleared, gateway disconnected, back to first run), then
     * [onSignedOut] clears notifications and stops the foreground service. The form forgets the password and every
     * server-side list; the URL and username stay for the next sign-in. Refused while a sign-in or a sign-out runs
     * ([SettingsUiState.accountBusy]); a confirmation tapped during a sign-in just closes.
     */
    fun signOut() {
        if (_state.value.accountBusy) {
            _state.update { it.copy(confirmSignOut = false) }
            return
        }
        _state.update { it.copy(confirmSignOut = false, signingOut = true) }
        loadJob?.cancel()
        viewModelScope.launch {
            repo.signOut()
            onSignedOut()
            _state.update {
                SettingsUiState(
                    serverUrl = it.serverUrl, username = it.username, storedUrl = it.storedUrl, profile = it.profile,
                    theme = it.theme, materialYou = it.materialYou, simulateOffline = it.simulateOffline,
                    notifications = it.notifications, voiceLanguage = it.voiceLanguage, voiceLanguages = it.voiceLanguages,
                    offlineSendMinutes = it.offlineSendMinutes, appLock = it.appLock, appLockAfterSeconds = it.appLockAfterSeconds,
                    lastCrash = it.lastCrash,
                )
            }
            _signedOut.trySend(Unit)
        }
    }

    // ---- remote data ---------------------------------------------------------------------

    private var loadJob: Job? = null

    /** Starts a fresh [loadRemote], cancelling any load still in flight. Never blocks the caller. */
    private fun reload() {
        loadJob?.cancel()
        loadJob = viewModelScope.launch { loadRemote() }
    }

    /**
     * A section's "Retry", and Hermes becoming reachable again: loads every server-backed section again while
     * signed in, cancelling a load in flight but waiting for a profile write in flight (as [setProfile]'s load does).
     */
    fun retryRemote() {
        val s = _state.value
        if (!s.passwordSaved || s.storedUrl.isEmpty() || s.signingOut) return
        loadJob?.cancel()
        val write = profileWrite
        loadJob = viewModelScope.launch { write?.join(); loadRemote() }
    }

    /**
     * Loads profiles, models, skills, toolsets, pairing and usage. A failed piece keeps its previous value; a section
     * that never loaded is marked [RemoteLoad.Failed].
     */
    suspend fun loadRemote() {
        coroutineScope {
            listOf(
                async { repo.profiles().onSuccess { p -> _state.update { it.copy(profiles = p.profiles) } } },
                async {
                    repo.modelOptions().onSuccess(::applyModels)
                        .onFailure { _state.update { it.copy(modelsLoad = it.modelsLoad.afterFailure()) } }
                },
                async {
                    repo.skills().onSuccess { v -> _state.update { it.copy(skills = v, skillsLoad = RemoteLoad.Loaded) } }
                        .onFailure { _state.update { it.copy(skillsLoad = it.skillsLoad.afterFailure()) } }
                },
                async {
                    repo.toolsets().onSuccess { v -> _state.update { it.copy(toolsets = v, toolsetsLoad = RemoteLoad.Loaded) } }
                        .onFailure { _state.update { it.copy(toolsetsLoad = it.toolsetsLoad.afterFailure()) } }
                },
                async {
                    repo.pairing().onSuccess(::applyPairing)
                        .onFailure { _state.update { it.copy(pairingLoad = it.pairingLoad.afterFailure()) } }
                },
                async { repo.usage(30).onSuccess { u -> _state.update { it.copy(usage = usageSummary(u.totals)) } } },
            ).awaitAll()
        }
    }

    private fun applyModels(o: ModelOptionsDto) {
        val provider = o.provider ?: o.providers.firstOrNull { it.isCurrent == true }?.slug
        val models = provider?.let { slug ->
            o.providers.firstOrNull { it.slug == slug }?.models.orEmpty().map { slug to it }
        }.orEmpty()
        _state.update { it.copy(models = models, model = it.model ?: o.model, modelsLoad = RemoteLoad.Loaded) }
    }

    private fun applyPairing(p: PairingDto) {
        _state.update {
            it.copy(
                pairing = p,
                pendingPairing = p.pending.mapNotNull(::pairingEntry),
                approvedPairing = p.approved.mapNotNull(::pairingEntry),
                pairingLoad = RemoteLoad.Loaded,
            )
        }
    }

    // ---- actions -------------------------------------------------------------------------

    fun setProfile(name: String) {
        _state.update {
            it.copy(
                profile = name,
                skills = emptyList(), toolsets = emptyList(), models = emptyList(), model = null,
                pairing = null, pendingPairing = emptyList(), approvedPairing = emptyList(), usage = null,
                modelsLoad = RemoteLoad.NotLoaded, skillsLoad = RemoteLoad.NotLoaded,
                toolsetsLoad = RemoteLoad.NotLoaded, pairingLoad = RemoteLoad.NotLoaded,
            )
        }
        // The API reads the profile from settings, so the load waits for the write; but the write is its own
        // job, chained after any earlier one, so a reload that cancels the load cannot lose it.
        val previous = profileWrite
        val write = viewModelScope.launch {
            previous?.join()
            persist { it.copy(profile = name, model = null, modelProvider = null) }
        }
        profileWrite = write
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            write.join()
            loadRemote()
        }
    }

    /** The latest profile write; never cancelled with [loadJob]. */
    private var profileWrite: Job? = null

    /** Saves a settings change in the background; see [persist]. */
    private fun save(block: (Settings) -> Settings) {
        viewModelScope.launch { persist(block) }
    }

    /**
     * Writes a settings change. A failed write (disk full, an I/O error) is logged and toasted instead of crashing
     * the app; the screen keeps showing the new value until it is reopened. Only [IOException] is caught, so
     * cancellation and programming errors still propagate.
     */
    private suspend fun persist(block: (Settings) -> Settings) {
        try {
            settings.update(block)
        } catch (e: IOException) {
            Log.w("Tsukaima", "settings: saving failed", e)
            toast("Couldn’t save the setting")
        }
    }

    /** Saves the model with its provider: a new chat sends both, so a stale provider must not ride along. */
    fun setModel(provider: String, model: String) {
        _state.update { it.copy(model = model) }
        save { it.copy(model = model, modelProvider = provider) }
    }

    /** Optimistic; reverted if the server refuses. */
    fun toggleSkill(name: String, enabled: Boolean) {
        setSkill(name, enabled)
        viewModelScope.launch {
            repo.toggleSkill(name, enabled).onFailure { setSkill(name, !enabled) }
        }
    }

    private fun setSkill(name: String, enabled: Boolean) = _state.update { st ->
        st.copy(skills = st.skills.map { if (it.name == name) it.copy(enabled = enabled) else it })
    }

    /**
     * Enables or disables a toolset for new sessions (`PUT /api/tools/toolsets/{name}`); optimistic, reverted with a
     * toast if the server refuses.
     */
    fun toggleToolset(name: String, enabled: Boolean) {
        setToolset(name, enabled)
        viewModelScope.launch {
            repo.toggleToolset(name, enabled).onFailure {
                setToolset(name, !enabled)
                toast("Couldn’t ${if (enabled) "enable" else "disable"} $name")
            }
        }
    }

    private fun setToolset(name: String, enabled: Boolean) = _state.update { st ->
        st.copy(toolsets = st.toolsets.map { if (it.name == name) it.copy(enabled = enabled) else it })
    }

    /** Turns one kind of notification on or off ([NotificationPrefs]); the coordinator reads it per decision. */
    fun setNotifications(block: (NotificationPrefs) -> NotificationPrefs) {
        _state.update { it.copy(notifications = block(it.notifications)) }
        save { it.copy(notifications = block(it.notifications)) }
    }

    /** Pairing approvals/revokes in flight, by entry: a second tap while one runs is ignored. Main thread only. */
    private val pairingInFlight = mutableSetOf<String>()

    /** Approves [entry] and reloads the list; the outcome is toasted, and a double tap sends one request. */
    fun approvePairing(entry: PairingEntry) {
        val key = "approve ${entry.platform} ${entry.requestId}"
        if (!pairingInFlight.add(key)) return
        viewModelScope.launch {
            try {
                repo.approvePairing(entry.platform, entry.requestId)
                    .onSuccess { toast("Approved ${entry.who}") }
                    .onFailure { toast("Couldn’t approve ${entry.who}") }
                reloadPairing()
            } finally {
                pairingInFlight.remove(key)
            }
        }
    }

    /** Opens (or with null closes) the "Revoke?" confirmation for an approved pairing. */
    fun askRevoke(entry: PairingEntry?) = _state.update { it.copy(confirmRevoke = entry) }

    /** Revokes [entry] (`POST /api/pairing/revoke`) and reloads the list; the outcome is toasted, once per tap burst. */
    fun revokePairing(entry: PairingEntry) {
        _state.update { it.copy(confirmRevoke = null) }
        val key = "revoke ${entry.platform} ${entry.userId}"
        if (!pairingInFlight.add(key)) return
        viewModelScope.launch {
            try {
                repo.revokePairing(entry.platform, entry.userId)
                    .onSuccess { toast("Revoked ${entry.who}") }
                    .onFailure { toast("Couldn’t revoke ${entry.who}") }
                reloadPairing()
            } finally {
                pairingInFlight.remove(key)
            }
        }
    }

    private suspend fun reloadPairing() {
        repo.pairing().onSuccess(::applyPairing)
    }

    fun setTheme(mode: ThemeMode) {
        save { it.copy(theme = mode) }
    }

    fun setMaterialYou(on: Boolean) {
        save { it.copy(materialYou = on) }
    }

    /** The Language sheet opens: (re)loads its options off the main thread (the TTS engine's list may have come in). */
    fun loadVoiceLanguages() {
        viewModelScope.launch {
            val options = withContext(io) { voiceLanguages(true) }
            _state.update { it.copy(voiceLanguages = options) }
        }
    }

    /** Saves the voice language (null = system default); the next recogniser run and utterance use it. */
    fun setVoiceLanguage(tag: String?) {
        _state.update { it.copy(voiceLanguage = tag) }
        save { it.copy(voiceLanguage = tag) }
    }

    /** Saves where voice mode recognises speech and speaks replies; the next voice session uses it. */
    /** The app lock switch; the screen has already asked the user to prove who they are before switching it on. */
    fun setAppLock(on: Boolean) {
        _state.update { it.copy(appLock = on) }
        save { it.copy(appLock = on) }
    }

    fun setAppLockAfter(seconds: Int) {
        _state.update { it.copy(appLockAfterSeconds = seconds) }
        save { it.copy(appLockAfterSeconds = seconds) }
    }

    /** The phone's prompt did not confirm the user, so the lock stays as it was. */
    fun appLockNotConfirmed() = toast("App lock not changed")

    fun setOfflineSendMinutes(minutes: Int) {
        _state.update { it.copy(offlineSendMinutes = minutes) }
        save { it.copy(offlineSendMinutes = minutes) }
    }

    fun setVoiceProcessing(mode: VoiceProcessing) {
        _state.update { it.copy(voiceProcessing = mode) }
        save { it.copy(voiceProcessing = mode) }
    }

    /** Saves whether voice mode may use the server's GPT-Live engine; the next voice session uses it. */
    /** A pick from the list, or null for "Same as new chats". */
    fun setAssistModel(pick: AssistModel?) {
        _state.update { it.copy(assistModel = pick) }
        save { it.copy(assistModel = pick) }
    }

    /** A name typed by the user: sent to Hermes as typed (trimmed); a blank one changes nothing. */
    fun setAssistModelTyped(name: String) {
        val typed = name.trim()
        // One word that is not a flag: it is passed to Hermes' model switch as typed.
        if (typed.isNotEmpty() && typed.none(Char::isWhitespace) && !typed.startsWith("-")) setAssistModel(AssistModel(typed, null))
    }

    fun setReadScreen(on: Boolean) {
        _state.update { it.copy(readScreen = on) }
        save { it.copy(readScreen = on) }
    }

    fun setLiveVoice(on: Boolean) {
        _state.update { it.copy(liveVoice = on) }
        save { it.copy(liveVoice = on) }
    }

    /**
     * The Voice section shows: asks the server whether it runs GPT-Live and sets [SettingsUiState.liveVoiceCaption].
     * The server's `reason` for "not ready" is only logged, never shown.
     */
    fun loadVoiceLiveStatus() {
        viewModelScope.launch {
            val result = repo.voiceLiveStatus()
            val status = result.getOrNull()
            val caption = when {
                status == null -> "Couldn’t ask the server"
                status.mode != "gpt-live" -> "Off on this server (chained voice)"
                status.available -> "On this server: GPT-Live, voice ${status.voice}"
                else -> {
                    Log.d("Tsukaima", "GPT-Live not ready: ${status.reason}")
                    "On the server but not ready"
                }
            }
            _state.update { it.copy(liveVoiceCaption = caption) }
        }
    }

    /**
     * The voice processing sheet opens: asks the server which STT and TTS providers it relays to, for the
     * "On Hermes" label. A failure, or a provider not named (relay mode may leave it out) or `none`, leaves it null.
     */
    fun loadVoiceProviders() {
        viewModelScope.launch {
            val config = repo.voiceConfig().getOrNull()
            fun named(provider: String?) = provider?.takeIf { it.isNotBlank() && it != "none" }
            _state.update { it.copy(sttProvider = named(config?.stt?.provider), ttsProvider = named(config?.tts?.provider)) }
        }
    }

    fun setAssistantRoleHeld(held: Boolean) = _state.update { it.copy(assistantRoleHeld = held) }

    /** No settings screen for the default assistant could be opened: say where it is. */
    fun assistantSettingsUnavailable() = toast("Open Settings → Default apps → Digital assistant app")

    // ---- support -------------------------------------------------------------------------

    /**
     * "Report a problem": builds the report off the main thread and emits it on [reports]. With [fromCrash] (the
     * crash banner's "Report") the recorded crash is forgotten once the report is shared. A tap while one is being
     * built is ignored. A report that finishes after the screen paused or left is not shared (it would open the share
     * sheet on a later visit): a toast says to ask again.
     */
    fun reportProblem(fromCrash: Boolean = false) {
        if (_state.value.reporting) return
        _state.update { it.copy(reporting = true) }
        val request = ReportRequest(++reportRequests, fromCrash)
        liveReport = request
        viewModelScope.launch {
            val text = withContext(io) { runCatching(buildReport) }
            text.onSuccess { report ->
                if (liveReport === request && reportsResumed) _reports.send(ReportShare(request.id, report)) else staleReport()
            }.onFailure { toast("Couldn’t build the report") }
            if (text.isFailure && liveReport === request) liveReport = null
            _state.update { it.copy(reporting = false) }
        }
    }

    // ---- phone access -------------------------------------------------------------------

    /**
     * A Phone access switch. On: called once Android (or Health Connect) answered the permission request; it
     * registers what the phone shares with Hermes and stays off when that is nothing. Off: Hermes is told so.
     */
    fun setPhoneAccess(capability: Capability, on: Boolean) {
        val d = devices ?: return
        if (_state.value.phoneBusy) return
        _state.update { it.copy(phoneBusy = true) }
        viewModelScope.launch {
            try {
                d.setEnabled(capability, on)
            } finally {
                _state.update { it.copy(phoneBusy = false) }
            }
        }
    }

    fun exactAlarmsNotAllowed() = toast("Allow alarms and reminders for Tsukaima in the phone’s settings, then turn this on again")

    /** "Ask again" beside an always-allowed kind of request. */
    fun forgetPhoneGrant(key: String) {
        devices?.forget(key)
    }

    fun healthConnectUnavailable() = toast("Health Connect is not available on this phone")

    /**
     * "Save report to Downloads": builds the report and writes it as `tsukaima-report-<date>-<time>.txt` into the
     * phone's Downloads, for when the share sheet cannot reach where the report should go. Unlike a share it needs no
     * screen, so it finishes after the screen was left too: the work runs [NonCancellable], so leaving Settings while
     * logcat runs still toasts the outcome (the toast is app-wide). With [fromCrash] the recorded crash is forgotten
     * once the file is written, in the same non-cancellable block (not through [dismissCrash], whose own launch would
     * never run on a cleared ViewModel). A tap while a report is being built is ignored.
     */
    fun saveReportFile(fromCrash: Boolean = false) {
        if (_state.value.reporting) return
        _state.update { it.copy(reporting = true) }
        viewModelScope.launch {
            withContext(NonCancellable) {
                val name = reportFileName(clock())
                val saved = withContext(io) {
                    runCatching { saveReport(name, buildReport()) }.onSuccess { if (fromCrash) runCatching(clearCrash) }
                }
                saved.onSuccess {
                    if (fromCrash) _state.update { it.copy(lastCrash = null) }
                    toast("Report saved to Downloads: $name")
                }.onFailure { toast("Couldn’t save the report") }
                _state.update { it.copy(reporting = false) }
            }
        }
    }

    /**
     * The screen's lifecycle: [resumed] while the settings screen is resumed. A pause (or leaving) drops the report
     * being built for it.
     */
    fun setReportsResumed(resumed: Boolean) {
        reportsResumed = resumed
        if (!resumed) liveReport = null
    }

    /**
     * The screen received report [id]: true = share it now (it is the one this visit asked for); false = a stale one
     * from an earlier visit, dropped with a toast.
     */
    fun claimReport(id: Long): Boolean {
        val request = liveReport
        if (request == null || request.id != id || !reportsResumed) {
            staleReport()
            return false
        }
        liveReport = null
        if (request.fromCrash) dismissCrash()
        return true
    }

    private fun staleReport() = toast("Report ready — tap Report a problem again")

    /** The crash banner's "Dismiss": hides it and forgets the recorded crash. */
    fun dismissCrash() {
        _state.update { it.copy(lastCrash = null) }
        viewModelScope.launch { withContext(io) { runCatching(clearCrash) } }
    }

    /** The share sheet could not be opened for a finished report. */
    fun reportShareFailed() = toast("Couldn’t open the share sheet")

    fun setSimulateOffline(on: Boolean) {
        connection.simulateOffline.value = on
    }
}

internal fun pairingEntry(o: JsonObject): PairingEntry? {
    fun str(vararg keys: String) = keys.firstNotNullOfOrNull { (o[it] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
    val platform = str("platform") ?: return null
    val userId = str("user_id", "id").orEmpty()
    return PairingEntry(
        platform = platform,
        who = str("user_name", "username", "name") ?: userId,
        requestId = str("request_id").orEmpty(),
        userId = userId,
    )
}

/** "1.2M tokens · 318 sessions · $4.50" from the usage totals; null when there is nothing to show. */
fun usageSummary(totals: JsonObject?): String? {
    if (totals == null) return null
    fun num(vararg keys: String) = keys.firstNotNullOfOrNull { (totals[it] as? JsonPrimitive)?.doubleOrNull }
    val tokens = listOfNotNull(num("total_input"), num("total_output")).takeIf { it.isNotEmpty() }?.sum()
    val sessions = num("total_sessions")
    val cost = listOf("total_actual_cost", "total_estimated_cost").firstNotNullOfOrNull { k -> num(k)?.takeIf { it > 0 } }
    val parts = listOfNotNull(
        tokens?.let { "${compact(it)} tokens" },
        sessions?.let { "${it.toLong()} sessions" },
        cost?.let { String.format(Locale.US, "$%.2f", it) },
    )
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

private fun compact(n: Double): String = when {
    n >= 1_000_000 -> String.format(Locale.US, "%.1fM", n / 1_000_000)
    n >= 1_000 -> String.format(Locale.US, "%.1fK", n / 1_000)
    else -> n.toLong().toString()
}

/**
 * The voice processing option for Hermes: "On Hermes (<stt> · <tts>)" when both server providers are known, else
 * just "On Hermes".
 */
fun serverVoiceLabel(sttProvider: String?, ttsProvider: String?): String =
    if (sttProvider == null || ttsProvider == null) "On Hermes" else "On Hermes ($sttProvider · $ttsProvider)"

/** A finished problem report for the share sheet; [id] ties it to its [SettingsViewModel.reportProblem] request. */
data class ReportShare(val id: Long, val text: String)

/** One [SettingsViewModel.reportProblem] request. */
private class ReportRequest(val id: Long, val fromCrash: Boolean)

/** `tsukaima-report-20261209-142233.txt` for a report built at [at] (ms), in the phone's time zone. */
internal fun reportFileName(at: Long, zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): String =
    "tsukaima-report-" + java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").format(java.time.Instant.ofEpochMilli(at).atZone(zone)) + ".txt"
