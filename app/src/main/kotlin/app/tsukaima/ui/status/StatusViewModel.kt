package app.tsukaima.ui.status

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import app.tsukaima.data.ConnectionManager
import app.tsukaima.data.HermesRepository
import app.tsukaima.data.HermesState
import app.tsukaima.data.api.userMessage
import app.tsukaima.data.api.PairingDto
import app.tsukaima.data.api.SessionDto
import app.tsukaima.data.api.SystemStatsDto
import app.tsukaima.ui.components.IconName
import app.tsukaima.ui.settings.PairingEntry
import app.tsukaima.ui.settings.pairingEntry
import java.util.Locale

/** The slice of [HermesRepository] + [ConnectionManager] the Status screen needs; a seam for tests. Never throws. */
interface StatusSource {
    val hermes: StateFlow<HermesState>

    /** The configured server URL (for the offline caption); empty when unknown. */
    val serverUrl: String get() = ""

    /** One tick per gateway `platforms.changed`. */
    val changes: Flow<Unit> get() = emptyFlow()

    /**
     * Whether Hermes refused the stored sign-in (an `AuthException`, [ConnectionManager.authRequired]) and it has not
     * been renewed yet. While it holds, the Status section says to sign in again instead of showing old values (D8).
     */
    val signInExpired: Flow<Boolean> get() = emptyFlow()
    suspend fun refreshNow()
    suspend fun systemStats(): Result<SystemStatsDto>
    suspend fun sessions(limit: Int): Result<List<SessionDto>>

    /**
     * The chat list as last kept on the phone (the drawer's cache), newest first; empty when none was kept. The
     * offline fallback for [sessions], so the offline card can still offer a cached chat at a cold start.
     */
    suspend fun cachedSessions(): List<SessionDto> = emptyList()
    suspend fun pairing(): Result<PairingDto>
    suspend fun approvePairing(platform: String, requestId: String): Result<Unit>
    suspend fun revokePairing(platform: String, userId: String): Result<Unit>
    suspend fun gatewayStart(): Result<Unit>
    suspend fun gatewayStop(): Result<Unit>
    suspend fun gatewayRestart(): Result<Unit>
}

class HermesStatusSource(
    private val repo: HermesRepository,
    private val connection: ConnectionManager,
    override val changes: Flow<Unit> = emptyFlow(),
    private val configuredUrl: () -> String = { "" },
    private val cached: suspend () -> List<SessionDto> = { emptyList() },
) : StatusSource {
    override val hermes get() = connection.hermes
    override val serverUrl get() = configuredUrl()
    override val signInExpired get() = connection.authRequired
    override suspend fun refreshNow() = connection.refreshNow()
    override suspend fun systemStats() = repo.systemStats()
    override suspend fun sessions(limit: Int) = repo.sessions(limit)
    override suspend fun cachedSessions() = cached()
    override suspend fun pairing() = repo.pairing()
    override suspend fun approvePairing(platform: String, requestId: String) = repo.approvePairing(platform, requestId)
    override suspend fun revokePairing(platform: String, userId: String) = repo.revokePairing(platform, userId)
    override suspend fun gatewayStart() = repo.gatewayStart()
    override suspend fun gatewayStop() = repo.gatewayStop()
    override suspend fun gatewayRestart() = repo.gatewayRestart()
}

enum class Confirm { Restart, Stop }

/** One Status row. */
data class Fact(val icon: IconName, val title: String, val subtitle: String?, val danger: Boolean = false)

data class StatusUiState(
    val hermes: HermesState = HermesState(),
    val stats: SystemStatsDto? = null,
    val pairing: PairingDto? = null,
    val lastSession: SessionDto? = null,
    val busy: Boolean = false,
    val refreshing: Boolean = false,
    val confirm: Confirm? = null,
    /** The configured server URL, for the offline caption. */
    val serverUrl: String = "",
    /** Hermes refused the stored sign-in ([StatusSource.signInExpired]): "Sign in again to see status." */
    val signInExpired: Boolean = false,
) {
    val offline: Boolean get() = !hermes.reachable

    /** The offline card's caption, naming the host that did not answer (`host[:port]`, no scheme). */
    val offlineCaption: String
        get() {
            val host = serverUrl.substringAfter("://").trimEnd('/').takeIf { it.isNotBlank() }
            val who = if (host != null) "Hermes at $host" else "Hermes"
            return "$who didn’t answer. Check the tunnel or that the box is awake. Cached sessions still open read-only."
        }

    /** Who stops answering when the gateway stops: "Telegram", "Telegram and Discord", "Telegram, Discord and Slack". */
    val stoppingPlatforms: String
        get() {
            val names = hermes.status?.gatewayPlatforms?.keys.orEmpty().map { it.replaceFirstChar(Char::titlecase) }
            return if (names.isEmpty()) "Messaging platforms" else joinWithAnd(names)
        }

    val running: Boolean get() = hermes.status?.gatewayState == "running"

    /** First pending pairing request, if any (the card shows one at a time). */
    val pendingPairing: PairingEntry? get() = pairing?.pending?.firstNotNullOfOrNull(::pairingEntry)

    /**
     * The five Status rows; empty until the first poll. Offline shows the first three at full contrast under a
     * [lastKnownLabel] (D3: no dimming, the label says they are stale).
     */
    fun facts(): List<Fact> {
        val status = hermes.status ?: return emptyList()
        val platforms = status.gatewayPlatforms.keys.map { it.replaceFirstChar(Char::titlecase) }
        val joined = platforms.joinToString(" · ")
        val version = status.version ?: stats?.hermesVersion
        val sessions = status.activeSessions ?: 0
        return listOf(
            Fact(IconName.Dns, version?.let { "Hermes $it" } ?: "Hermes", stats?.hostname),
            if (running) {
                Fact(IconName.PlayCircle, "Gateway running", joined.ifEmpty { "No platforms" })
            } else {
                Fact(IconName.StopCircle, "Gateway stopped", "Start it to receive messages", danger = true)
            },
            Fact(
                IconName.Forum,
                "${platforms.size} ${if (platforms.size == 1) "platform" else "platforms"} connected",
                joined.ifEmpty { "No platforms" },
            ),
            Fact(IconName.Chat, "$sessions active ${if (sessions == 1) "session" else "sessions"}", status.activeAgents?.let { "$it running" }),
            Fact(IconName.Memory, memoryTitle(stats?.memory), status.disk?.usedPercent?.let { "Disk ${it.toInt()}% used" }),
        )
    }

    /** "Last known · 14 min ago" ([now] is wall-clock millis, like [HermesState.lastSeenAt]); "Last known" if never seen. */
    fun lastKnownLabel(now: Long): String {
        val seen = hermes.lastSeenAt ?: return "Last known"
        return "Last known · ${((now - seen) / 60_000L).coerceAtLeast(0)} min ago"
    }
}

/** "a", "a and b", "a, b and c". */
internal fun joinWithAnd(items: List<String>): String =
    if (items.size <= 1) items.joinToString() else items.dropLast(1).joinToString(", ") + " and " + items.last()

private fun memoryTitle(memory: JsonObject?): String {
    fun num(key: String) = (memory?.get(key) as? JsonPrimitive)?.doubleOrNull
    val total = num("total") ?: return "Memory"
    val used = (total - (num("available") ?: return "Memory")).coerceAtLeast(0.0)
    val gib = 1024.0 * 1024 * 1024
    return String.format(Locale.US, "Memory %.1f / %.1f GB", used / gib, total / gib)
}

/**
 * Status home. Gateway actions call the API, then poll [StatusSource.refreshNow] every [pollMs] (up to
 * [maxPolls] times, 10 s by default) until the gateway reaches the expected state ([GatewayOp]); `busy` covers the
 * whole thing. A `platforms.changed` ([StatusSource.changes]) re-runs [refresh], debounced by [changeDebounceMs],
 * while the screen is [setVisible]; one that lands while a refresh is in flight runs it once more when it ends. A
 * renewed sign-in ([StatusSource.signInExpired] back to false) reloads the same way.
 */
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
class StatusViewModel(
    private val source: StatusSource,
    private val clock: () -> Long = System::currentTimeMillis,
    private val pollMs: Long = 1_000,
    private val maxPolls: Int = 10,
    /** Shows a transient message (the app's toast). */
    private val toast: (String) -> Unit = {},
    private val changeDebounceMs: Long = 1_000,
) : ViewModel() {
    private val _state = MutableStateFlow(StatusUiState(hermes = source.hermes.value, serverUrl = source.serverUrl))
    val state: StateFlow<StatusUiState> = _state.asStateFlow()

    /**
     * The gateway action ([GatewayOp]) and the job running it. Runs in viewModelScope on Main, single-threaded;
     * fields unguarded. [actionJob] is only returned to a duplicate tap, never read as state.
     */
    private var op: GatewayOpState = GatewayOpState.Idle
    private var actionJob: Job? = null
    private var refreshJob: Job? = null

    /** A `platforms.changed` landed while [refreshJob] was in flight: it loads once more when done. Main only. */
    private var rerun = false
    private val visible = MutableStateFlow(false)

    init {
        viewModelScope.launch { source.hermes.collect { h -> _state.update { it.copy(hermes = h, serverUrl = source.serverUrl) } } }
        viewModelScope.launch {
            visible.flatMapLatest { shown -> if (shown) source.changes.debounce(changeDebounceMs) else emptyFlow() }
                .collect { platformsChanged() }
        }
        viewModelScope.launch {
            source.signInExpired.collect { expired ->
                val was = _state.value.signInExpired
                _state.update { it.copy(signInExpired = expired) }
                // Signed in again: stats, the last session and pairing were refused until now, so they load again.
                if (was && !expired) platformsChanged()
            }
        }
        refresh()
    }

    /** Whether the Status screen is resumed on screen (live refresh runs only then). */
    fun setVisible(shown: Boolean) {
        visible.value = shown
    }

    fun lastKnownLabel(): String = _state.value.lastKnownLabel(clock())

    /** Re-polls the status and reloads stats, the last session and pairing. A failed piece keeps its old value. */
    fun refresh() {
        // Ignored while one is in flight: repeated Retry taps must not stack parallel refreshes.
        if (refreshJob?.isActive == true) return
        _state.update { it.copy(refreshing = true) }
        refreshJob = viewModelScope.launch {
            try {
                // One job for every pass, so `refreshing` stays true across a rerun.
                do {
                    rerun = false
                    loadAll()
                } while (rerun)
            } finally {
                _state.update { it.copy(refreshing = false) }
            }
        }
    }

    /**
     * A gateway `platforms.changed`. During a refresh it is not dropped: the data that refresh loads may predate the
     * change, so it loads once more when done (sm-b28). Two ticks in one flight still give one more pass.
     */
    private fun platformsChanged() {
        if (refreshJob?.isActive == true) rerun = true else refresh()
    }

    private suspend fun loadAll() {
        run {
            coroutineScope {
                listOf(
                    async { source.refreshNow() },
                    async { source.systemStats().onSuccess { s -> _state.update { it.copy(stats = s) } } },
                    async {
                        val result = source.sessions(LAST_SESSION_LIMIT).onSuccess { list ->
                            _state.update { it.copy(lastSession = list.firstOrNull { s -> !s.archived }) }
                        }
                        // Offline at a cold start there is no last session yet: offer the newest cached chat instead.
                        if (result.isFailure && _state.value.lastSession == null) {
                            source.cachedSessions().firstOrNull { s -> !s.archived && !s.isCron }?.let { s ->
                                _state.update { if (it.lastSession == null) it.copy(lastSession = s) else it }
                            }
                        }
                    },
                    async { source.pairing().onSuccess { p -> _state.update { it.copy(pairing = p) } } },
                ).awaitAll()
            }
        }
    }

    fun askRestart() = _state.update { it.copy(confirm = Confirm.Restart) }
    fun askStop() = _state.update { it.copy(confirm = Confirm.Stop) }
    fun dismissConfirm() = _state.update { it.copy(confirm = null) }

    /** Runs the action the open confirm dialog asked for. */
    fun confirm() {
        val which = _state.value.confirm ?: return
        dismissConfirm()
        when (which) {
            Confirm.Restart -> restartGateway()
            Confirm.Stop -> stopGateway()
        }
    }

    fun startGateway(): Job = gatewayAction(GatewayKind.Start)
    fun restartGateway(): Job = gatewayAction(GatewayKind.Restart)
    fun stopGateway(): Job = gatewayAction(GatewayKind.Stop)

    /** The one dispatch point of [GatewayOp]: moves [op], projects it onto `busy` and hands back the effects. */
    private fun dispatch(event: GatewayOpEvent): List<GatewayOpEffect> {
        val step = GatewayOp.next(op, event, maxPolls)
        op = step.state
        _state.update { it.copy(busy = op != GatewayOpState.Idle) }
        return step.effects
    }

    /**
     * Runs [kind] through [GatewayOp]; a tap while one runs returns the running job. A refused action is reported
     * with the server's `detail` ([toast]); nothing is polled then.
     */
    private fun gatewayAction(kind: GatewayKind): Job {
        val first = dispatch(GatewayOpEvent.Tapped(kind))
        if (first.isEmpty()) return checkNotNull(actionJob) { "gateway op $op without its job" }
        val job = viewModelScope.launch {
            try {
                var effects = first
                while (effects.isNotEmpty()) effects = effects.flatMap { perform(it) }
            } finally {
                dispatch(GatewayOpEvent.Abandoned) // refused once the op settled; frees the buttons otherwise
            }
        }
        actionJob = job
        return job
    }

    private suspend fun perform(effect: GatewayOpEffect): List<GatewayOpEffect> = when (effect) {
        is GatewayOpEffect.Call -> {
            // A Restart reads "running" before and after: a fresh pid tells the new process apart. A failed read
            // leaves the cached status, so its pid is used then.
            val beforePid = if (effect.kind == GatewayKind.Restart) {
                source.refreshNow()
                source.hermes.value.status?.gatewayPid
            } else {
                null
            }
            val result = when (effect.kind) {
                GatewayKind.Start -> source.gatewayStart()
                GatewayKind.Stop -> source.gatewayStop()
                GatewayKind.Restart -> source.gatewayRestart()
            }
            result.exceptionOrNull()?.let { e ->
                toast("Couldn’t ${effect.kind.verb} the gateway" + (e.userMessage()?.let { ": $it" } ?: ""))
            }
            dispatch(GatewayOpEvent.Answered(result.isSuccess, beforePid))
        }
        GatewayOpEffect.Poll -> {
            delay(pollMs)
            source.refreshNow()
            val polled = source.hermes.value
            dispatch(GatewayOpEvent.Polled(polled.status, polled.reachable))
        }
    }

    /** Pairing approvals/revokes in flight, by entry: a second tap while one runs is ignored. Main thread only. */
    private val pairingInFlight = mutableSetOf<String>()

    /** Approves [entry] and reloads the card; the outcome is toasted, and a double tap sends one request. */
    fun approvePairing(entry: PairingEntry) = pairingAction("approve ${entry.platform} ${entry.requestId}") {
        source.approvePairing(entry.platform, entry.requestId)
            .onSuccess { toast("Approved ${entry.who}") }
            .onFailure { toast("Couldn’t approve ${entry.who}") }
    }

    fun revokePairing(entry: PairingEntry) = pairingAction("revoke ${entry.platform} ${entry.userId}") {
        source.revokePairing(entry.platform, entry.userId)
            .onSuccess { toast("Revoked ${entry.who}") }
            .onFailure { toast("Couldn’t revoke ${entry.who}") }
    }

    private fun pairingAction(key: String, action: suspend () -> Unit) {
        if (!pairingInFlight.add(key)) return
        viewModelScope.launch {
            try {
                action()
                reloadPairing()
            } finally {
                pairingInFlight.remove(key)
            }
        }
    }

    private suspend fun reloadPairing() {
        source.pairing().onSuccess { p -> _state.update { it.copy(pairing = p) } }
    }

    private companion object {
        const val LAST_SESSION_LIMIT = 10
    }
}
