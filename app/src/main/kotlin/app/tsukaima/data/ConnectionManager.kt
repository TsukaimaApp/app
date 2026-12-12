package app.tsukaima.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import app.tsukaima.data.api.AuthException
import app.tsukaima.data.api.HermesApi
import app.tsukaima.data.api.StatusDto
import app.tsukaima.data.gateway.ConnectionState
import app.tsukaima.data.gateway.Frame
import app.tsukaima.data.gateway.GatewayClient
import app.tsukaima.data.gateway.KnownEvents
import app.tsukaima.data.prefs.CredentialStore
import app.tsukaima.data.prefs.Settings
import app.tsukaima.domain.chat.AgentStatus
import app.tsukaima.domain.chat.ClarifyAnswers
import java.util.concurrent.atomic.AtomicBoolean

/**
 * What the app knows about the Hermes server.
 *
 * [reachable] starts true with [status] null ("not polled yet"), so the UI does not flash "offline" at launch.
 * It is also true while the chat socket is [ConnectionState.Connected], whatever the last `/api/status` poll said:
 * a socket that just reconnected, or keeps streaming through one timed-out poll, proves the server is there.
 * [status] and [lastSeenAt] keep the last successful poll when the server becomes unreachable.
 */
data class HermesState(
    val reachable: Boolean = true,
    val status: StatusDto? = null,
    val lastSeenAt: Long? = null,
    val connection: ConnectionState = ConnectionState.Disconnected,
)

/**
 * Server-level status for the chat status line: Offline when unreachable, Stopped when the polled gateway
 * is down, else null so the chat's own status (idle, thinking, ...) wins. Null before the first poll.
 *
 * Down means `gateway_running == false` or a `gateway_state` of [STOPPED_GATEWAY_STATES]. Every other state is up:
 * Hermes keeps serving chats while `degraded` (a messaging platform is parked or retrying), `starting` and
 * `draining` (a restart finishing running turns), and reports a null state with `gateway_running` true when it
 * has no runtime record. Showing "Gateway stopped" for those would hide the chat's approval or reply status.
 */
fun HermesState.gatewayStatus(): AgentStatus? = when {
    !reachable -> AgentStatus.Offline
    status == null -> null
    status.gatewayRunning == false || status.gatewayState in STOPPED_GATEWAY_STATES -> AgentStatus.Stopped
    else -> null
}

/** `gateway_state` values that mean the gateway is not serving (see [gatewayStatus]). */
private val STOPPED_GATEWAY_STATES = setOf("stopped", "startup_failed")

/** The lifecycle half of [ConnectionManager], a seam for the background hand-off. */
interface ConnectionControl {
    /** Foreground polling; keeps (never rebuilds) a connected gateway. */
    fun start()

    /** Background polling on the same connection; never disconnects. */
    fun startBackground()

    /** Stops polling and disconnects the gateway. */
    fun stop()
}

/**
 * Owns the app's connection to Hermes: polls `/api/status`, keeps the chat [GatewayClient] connected while
 * credentials are configured, fans out server→client requests, and tracks whether the user must sign in again.
 *
 * The gateway is connected only when configured: [settings] has a server URL and [creds] holds a password,
 * and no auth failure is pending. A server URL change reconnects the gateway to the new server.
 *
 * [settings] is the same synchronous snapshot the REST stack reads, so when it emits a new URL the API
 * already targets that URL. It is null until DataStore has loaded; polling waits for it, so a cold start
 * never polls (or reports offline) against default settings.
 */
class ConnectionManager(
    private val api: HermesApi,
    private val gateway: GatewayClient,
    private val settings: StateFlow<Settings?>,
    private val creds: CredentialStore,
    private val scope: CoroutineScope,
    private val pollMs: Long = 20_000,
    private val backgroundPollMs: Long = 60_000,
    private val now: () -> Long = System::currentTimeMillis,
    private val logger: (String, Throwable?) -> Unit = { _, _ -> },
) : ConnectionControl {
    /** The last poll's outcome; [url] is the server it was about, so a server change never inherits it. */
    private data class Poll(
        val reachable: Boolean = true,
        val status: StatusDto? = null,
        val lastSeenAt: Long? = null,
        val url: String? = null,
    )

    /** Guards [poll], [pollJob], [generation] and the derive-and-set in [publish]. */
    private val lock = Any()
    private var poll = Poll()
    private var pollJob: Job? = null

    /** Wait between polls: [pollMs] after [start], [backgroundPollMs] after [startBackground]. */
    @Volatile private var intervalMs = pollMs

    /**
     * Bumped by every [start] that launches a loop and by every [stop]. A loop iteration only touches the
     * gateway while its own generation is current, so an iteration in flight when [stop] runs cannot
     * reconnect afterwards.
     */
    private var generation = 0L

    /** Server URL the poll loop last worked against; a different URL in [settings] wakes the loop. */
    @Volatile private var lastUsedUrl: String? = null

    private val _hermes = MutableStateFlow(HermesState(connection = gateway.state.value))
    val hermes: StateFlow<HermesState> = _hermes.asStateFlow()

    /** Debug/demo switch (Task 14): while true, [hermes] reports `reachable = false` whatever polling says. */
    val simulateOffline = MutableStateFlow(false)

    private val _authRequired = MutableStateFlow(false)

    /** True after an auth failure (re-login failed, or no stored credentials); the UI routes to Settings. */
    val authRequired: StateFlow<Boolean> = _authRequired.asStateFlow()

    /**
     * Which sign-in auth failures are about: bumped by [clearAuthRequired] (a sign-in) and [signOut], under [lock]. A
     * call reads it when it starts and passes it to [reportAuthFailure], so a call made with credentials that have
     * since been replaced (it was in flight across the sign-in, or its re-login saw the credentials change) cannot
     * flip [authRequired] back on for the new ones.
     */
    @Volatile var authEpoch = 0L
        private set

    private val _serverRequests = MutableSharedFlow<Frame.ServerRequest>(replay = 16, extraBufferCapacity = 64)

    /**
     * Server→client approval, clarify and masked-prompt (sudo, secret, vault unlock, code and save-login) requests
     * (the rest are answered by [router]), hot and multicast. The last 16 are replayed so a screen or notification that
     * subscribes late still sees them; subscribers must ignore
     * requests already answered ([app.tsukaima.di.AppContainer.answeredRequestIds]) or withdrawn
     * ([closedRequestIds]).
     */
    val serverRequests: SharedFlow<Frame.ServerRequest> = _serverRequests.asSharedFlow()

    /** Answers every server request except approvals, questions and masked prompts, and tracks withdrawn ones; see [ServerRequestRouter]. */
    private val router = ServerRequestRouter(gateway, logger = logger)

    /**
     * Server requests the server withdrew (`request.cancel` / `approval.cancelled`), bounded to the latest 64.
     * Shared by chat and notifications: [serverRequests] replays recent requests, and these must not come back.
     */
    val closedRequestIds: RecentIds get() = router.closed

    /**
     * Hands an open prompt that a quiet resume listed ([app.tsukaima.data.gateway.SessionWatcher]) to [serverRequests]
     * again; true when emitted. Only what [router] would forward (an approval, a clarify with an askable question, a
     * masked prompt), and never one in [answered] or [closedRequestIds]. Never routed: [router] would answer the rest.
     */
    fun reoffer(req: Frame.ServerRequest, answered: Set<String>): Boolean {
        val askable = req.method == "approval" || req.method in ServerRequestRouter.SECRET_METHODS ||
            (req.method == "clarify" && ClarifyAnswers.questions(req.params).isNotEmpty())
        if (!askable || req.id in answered || closedRequestIds.contains(req.id)) return false
        return _serverRequests.tryEmit(req)
    }

    private val forwarding = AtomicBoolean(false)
    private val refreshMutex = Mutex()

    /** Wakes the poll loop early (URL change, auth cleared, socket back after a failed poll). */
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /** URL the gateway was last asked to connect to; null when we last asked it to disconnect. Guarded by [lock]. */
    private var connectedUrl: String? = null

    init {
        scope.launch {
            gateway.state.collect { state ->
                publish()
                // The socket is back after a failed poll: poll now so status and lastSeenAt catch up at once,
                // not after up to a full interval. A healthy poll needs no extra round trip.
                if (state == ConnectionState.Connected) synchronized(lock) {
                    if (!poll.reachable && pollJob?.isActive == true) wake.trySend(Unit)
                }
            }
        }
        scope.launch { simulateOffline.collect { publish() } }
    }

    /**
     * Starts polling and gateway management (idempotent). The first call also starts the one long-lived
     * collector of [GatewayClient.serverRequests], which [stop] does not cancel. If a background loop is
     * running it is kept and switched to the foreground interval, polling at once. Back in the foreground, a gateway
     * waiting out Hermes's refusal tries again now ([GatewayClient.retryNow], D21).
     */
    override fun start() {
        run(pollMs)
        gateway.retryNow()
    }

    /**
     * Like [start], for the foreground service while the app is in the background: keeps the gateway
     * connected but polls status every [backgroundPollMs] instead of [pollMs].
     */
    override fun startBackground() = run(backgroundPollMs)

    private fun run(interval: Long) {
        if (forwarding.compareAndSet(false, true)) {
            // The single collector of the gateway's requests: only approvals, questions and masked prompts reach subscribers.
            scope.launch { gateway.serverRequests.collect { if (router.route(it)) _serverRequests.emit(it) } }
            scope.launch {
                gateway.events.collect {
                    // Once per type and process: the next gap between Hermes and the app shows in a problem report.
                    if (KnownEvents.isNew(it.type)) logger("gateway: event type '${it.type}' is not known to this app version", null)
                    router.onEvent(it)
                }
            }
        }
        synchronized(lock) {
            val faster = interval < intervalMs
            intervalMs = interval
            if (pollJob?.isActive == true) {
                if (faster) wake.trySend(Unit) // back in the foreground: refresh now, not in up to a minute
                return
            }
            val gen = ++generation
            // A wake sent while no loop ran (a sign-in clearing auth) is not news to a loop whose first poll is now.
            wake.tryReceive()
            pollJob = scope.launch {
                // Cold start: wait for DataStore, never poll with defaults. The URL is recorded before the
                // watcher below starts, or its first emission could race the first iteration and wake it twice.
                lastUsedUrl = settings.filterNotNull().first().serverUrl
                launch {
                    settings.filterNotNull().map { it.serverUrl }.distinctUntilChanged().collect { url ->
                        if (url != lastUsedUrl) wake.trySend(Unit)
                    }
                }
                while (true) {
                    try {
                        lastUsedUrl = settings.value?.serverUrl
                        refreshNow()
                        syncGateway(gen)
                    } catch (c: CancellationException) {
                        throw c
                    } catch (e: Exception) {
                        logger("connection: poll iteration failed", e)
                    }
                    withTimeoutOrNull(intervalMs) { wake.receive() }
                }
            }
        }
    }

    /** Stops polling and disconnects the gateway. [serverRequests] stays wired for the next [start]. */
    override fun stop() {
        synchronized(lock) {
            generation++
            pollJob?.cancel()
            pollJob = null
            connectedUrl = null
            gateway.disconnect() // after cancelling, under the lock syncGateway checks: nothing can follow it
        }
    }

    /** Polls `/api/status` now and publishes the result before returning. Never throws (except cancellation). */
    suspend fun refreshNow() {
        refreshMutex.withLock {
            val url = settings.value?.serverUrl
            val epoch = authEpoch
            val outcome: Result<StatusDto>? = if (url.isNullOrEmpty()) {
                null
            } else {
                try {
                    Result.success(api.status())
                } catch (c: CancellationException) {
                    throw c
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            synchronized(lock) {
                // What another server said is not this one's last known status: a new URL starts from nothing.
                val prev = poll.takeIf { it.url == url } ?: Poll(url = url)
                poll = when {
                    outcome == null -> Poll() // no server configured: nothing to be offline from
                    outcome.isSuccess -> Poll(true, outcome.getOrThrow(), now(), url)
                    // The server answered; the credentials are the problem.
                    outcome.exceptionOrNull() is AuthException -> prev.copy(reachable = true, lastSeenAt = now())
                    else -> prev.copy(reachable = false)
                }
            }
            outcome?.exceptionOrNull()?.let { e ->
                if (e is AuthException) reportAuthFailure(epoch) else logger("connection: status poll failed", e)
            }
            publish()
        }
    }

    /**
     * The credentials were just cleared (sign-out): drops the socket at once and clears a pending auth failure. A
     * running poll loop is replaced by a fresh one at the same interval (an iteration in flight can no longer
     * reconnect: [stop] bumped the generation); it keeps polling the public `/api/status`, but with no stored
     * password the gateway stays down until the next sign-in, which then connects without an app restart.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun signOut() {
        synchronized(lock) {
            val running = pollJob?.isActive == true
            stop()
            // Requests of the old sign-in must not resurface as notifications after the next sign-in.
            _serverRequests.resetReplayCache()
            authEpoch++
            _authRequired.value = false
            if (running) run(intervalMs)
        }
    }

    /**
     * Marks that the stored credentials no longer work. The gateway is not reconnected until cleared. [epoch] is the
     * [authEpoch] read when the failed call started; a failure from before the latest sign-in or sign-out is ignored.
     */
    fun reportAuthFailure(epoch: Long = authEpoch) {
        synchronized(lock) {
            if (epoch == authEpoch) _authRequired.value = true
        }
    }

    /**
     * Called after a successful sign-in (or sign-out): clears [authRequired] and re-syncs the gateway now. New
     * credentials may be what Hermes refused, so a gateway waiting out a refusal tries again now ([GatewayClient.retryNow]).
     */
    fun clearAuthRequired() {
        synchronized(lock) {
            authEpoch++
            _authRequired.value = false
        }
        wake.trySend(Unit)
        gateway.retryNow()
    }

    /**
     * Connects or disconnects the gateway for the current settings, if [gen] is still the live loop.
     * Credentials are read outside [lock] (the store can be slow); the decision and the gateway call happen
     * under it, so they are atomic with respect to [stop].
     */
    private fun syncGateway(gen: Long) {
        val url = settings.value?.serverUrl.orEmpty()
        val configured = url.isNotEmpty() && creds.password() != null
        synchronized(lock) {
            if (gen != generation) return
            applyGateway(url, configured)
        }
    }

    private fun applyGateway(url: String, configured: Boolean) {
        when {
            !configured -> if (connectedUrl != null) {
                connectedUrl = null
                gateway.disconnect()
            }
            _authRequired.value -> Unit // leave it; the user must sign in again first
            connectedUrl != null && connectedUrl != url -> {
                gateway.disconnect() // server changed: drop the old socket, then connect to the new one
                connectedUrl = url
                gateway.connect()
            }
            else -> {
                connectedUrl = url
                gateway.connect() // idempotent; revives a client that gave up after an auth failure
            }
        }
    }

    private fun publish() {
        synchronized(lock) {
            val connection = gateway.state.value
            _hermes.value = HermesState(
                // A connected socket counts as reachable even if the last poll failed (see HermesState).
                reachable = (poll.reachable || connection == ConnectionState.Connected) && !simulateOffline.value,
                status = poll.status,
                lastSeenAt = poll.lastSeenAt,
                connection = connection,
            )
        }
    }
}
