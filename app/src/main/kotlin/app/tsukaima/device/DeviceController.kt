package app.tsukaima.device

import app.tsukaima.domain.device.Capability
import app.tsukaima.domain.device.DeviceChoice
import app.tsukaima.domain.device.DeviceGrants
import app.tsukaima.domain.device.DevicePrompt
import app.tsukaima.domain.device.DeviceHandler
import app.tsukaima.domain.device.DeviceRefusal
import app.tsukaima.domain.device.DeviceRequest
import app.tsukaima.domain.device.Shared
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.ZoneId

/** The Hermes Mobile plugin's device routes, as the controller needs them (`HermesApi`). Every call may throw. */
interface DeviceApi {
    suspend fun register(deviceId: String, registration: JsonObject)
    suspend fun claim(deviceId: String, token: String): List<JsonObject>
    suspend fun complete(deviceId: String, token: String, requestId: String, lease: String, result: JsonObject)
}

/** What the phone keeps about phone access. [token] is this phone's pairing secret with the plugin. */
data class DeviceState(
    val deviceId: String,
    val token: String,
    /** The capabilities switched on in Settings. */
    val enabled: Set<Capability> = emptySet(),
    val always: Set<String> = emptySet(),
)

interface DeviceStore {
    fun load(): DeviceState
    fun save(state: DeviceState)
}

/** What the screens show of phone access. */
data class DeviceUiState(
    val enabled: Set<Capability> = emptySet(),
    /** What each switched-on capability shares, as last registered with Hermes: a line for Settings. */
    val shared: Map<Capability, String> = emptyMap(),
    val always: Set<String> = emptySet(),
    /** The request waiting for the user's answer, if any. */
    val prompt: DevicePrompt? = null,
)

/**
 * Phone access: lets the agent's `mobile_*` tools (the Hermes Mobile plugin) reach this phone, one confirmed request
 * at a time. The phone registers what it shares, claims the requests the plugin queued, asks the user on a card
 * unless they allowed that kind of request for the session or for good, runs it and posts the answer.
 *
 * Requests are claimed only while [active] says the app is in front and connected: a card needs someone to see it.
 * [poke] (the agent just started a `mobile_*` tool) makes the next claim immediate and the following ones quick.
 *
 * A claim's lease lasts 35 s, the request itself five minutes. Each request's lease is timed from its own claim; a
 * claim that hands out a request already waiting replaces that copy's lease. Nothing runs under a lease that may have
 * lapsed: the request is claimed again first (once the old lease lapsed, the plugin hands it out anew), and one Hermes
 * gave up on is not run at all, or the phone would write what the agent was told expired. The answer is posted under
 * a fresh lease the same way when running it took long.
 *
 * A request runs at most once. Its answer is kept until Hermes accepted it: a failed post is retried a few times
 * under the same lease, and if Hermes still has not got it, the kept answer is posted when the plugin hands the
 * request out again, instead of asking or running it a second time (a write would land twice).
 */
class DeviceController(
    private val api: DeviceApi,
    private val store: DeviceStore,
    private val handlers: List<DeviceHandler>,
    private val scope: CoroutineScope,
    private val deviceName: () -> String,
    private val active: () -> Boolean,
    private val toast: (String) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val idlePollMs: Long = 20_000,
    private val quickPollMs: Long = 2_000,
    /** Where start-up registration and claim failures go (logcat in the app), so a dead phone access shows up in a problem report. */
    private val logger: (String, Throwable?) -> Unit = { _, _ -> },
) {
    /** Written on the main thread (Settings) and on [scope]'s threads (answers), read by the claim loop. */
    @Volatile private var saved = store.load()
    private var grants = DeviceGrants(always = saved.always)
    private val _state = MutableStateFlow(DeviceUiState(enabled = saved.enabled, always = saved.always))
    val state: StateFlow<DeviceUiState> = _state.asStateFlow()

    private val lock = Mutex()
    private val waiting = ArrayDeque<DeviceRequest>()
    /** When each request's current lease was handed out, by request id (guarded by [lock]). */
    private val claimedAt = HashMap<String, Long>()
    /** Answers worked out but not yet accepted by Hermes, by request id, with the request's deadline (guarded by [lock]). */
    private val kept = HashMap<String, Pair<Double, JsonObject>>()
    private var quickUntil = 0L
    private var loop: Job? = null

    /** Starts claiming requests (idempotent); call once the app is signed in and its settings are loaded. */
    fun start() {
        if (loop != null) return
        loop = scope.launch {
            if (saved.enabled.isNotEmpty()) logging("register") { register() }
            while (true) {
                if (_state.value.prompt != null) logging("expire") { dropExpiredPrompt() }
                if (saved.enabled.isNotEmpty() && active() && _state.value.prompt == null) logging("claim") { claim() }
                delay(if (clock() < quickUntil) quickPollMs else idlePollMs)
            }
        }
    }

    /** The agent started a `mobile_*` tool: look for its request now, and often for the next minute. */
    fun poke() {
        if (saved.enabled.isEmpty()) return
        quickUntil = clock() + QUICK_WINDOW_MS
        scope.launch { if (active() && _state.value.prompt == null) logging("claim") { claim() } }
    }

    /** Runs [block], logging a failure instead of throwing it; cancellation still goes through. */
    private suspend fun logging(what: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            logger("phone access: $what failed", e)
        }
    }

    /**
     * A capability's switch. Turning it on registers what the phone shares for it right now with Hermes; when it
     * shares nothing (its Android permission is missing) it stays off. Returns whether it is on afterwards.
     *
     * Turning it off takes effect on the phone first and only then tells Hermes: the caller's scope (Settings) can be
     * cancelled while the register call is out, and off must hold even then, or the claim loop keeps answering.
     */
    suspend fun setEnabled(capability: Capability, on: Boolean): Boolean {
        val next = if (on) saved.enabled + capability else saved.enabled - capability
        if (!on) {
            persist(saved.copy(enabled = next))
            _state.update { it.copy(enabled = next, prompt = it.prompt?.takeIf { p -> p.capability in next }) }
            // Under the lock, but not waited for: a reclaim can hold it for minutes. Until then next() refuses them anyway.
            scope.launch { lock.withLock { waiting.removeAll { request -> handlers.none { it.capability in next && it.handles(request.operation) } } } }
            try {
                register(next)
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                // Off anyway: a failure only leaves the plugin asking a phone that says no.
            }
            return false
        }
        val shared = runCatching { handler(capability)?.shared() }.getOrNull()
        if (shared == null || shared.grants.isEmpty()) {
            toast("${capability.label}: this phone shares nothing with Tsukaima yet")
            return false
        }
        try {
            register(next)
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            toast(if (e.message.orEmpty().contains("404")) "This Hermes has no Hermes Mobile plugin" else "Couldn’t turn on phone access: ${e.message ?: "server error"}")
            return false
        }
        persist(saved.copy(enabled = next))
        _state.update { it.copy(enabled = next) }
        return true
    }

    /** Registers again with what the phone shares now (the user may have changed a permission). */
    suspend fun register() = register(saved.enabled)

    /**
     * The server or profile changed: every profile pairs its own devices, so the phone registers with that one too,
     * or each claim gets a 403 while Settings still shows the switches on. Nothing happens with phone access off.
     */
    fun registerAgain() {
        if (saved.enabled.isEmpty()) return
        scope.launch { logging("register") { register() } }
    }

    /**
     * About to sign out, the credentials still stored: tells this Hermes that phone access is off, with the same
     * registration the switches send when the last one goes off (nothing shared), so the server the account leaves
     * stops handing the phone's requests to an agent that will never get an answer. Nothing is sent when phone access
     * is already off. Changes nothing on the phone ([signedOut] does that) and may throw: the caller bounds it in
     * time and ignores a failure, so sign-out never waits on it for long.
     */
    suspend fun signingOut() {
        if (saved.enabled.isEmpty()) return
        register(emptySet())
    }

    /**
     * Signed out: the switches and every grant (the session's and Always) were given for the account that left, so
     * the next one is asked afresh and finds phone access off. The card, the queue and the kept answers go too. The
     * device id and token stay. The reset is applied at once and again under [lock], after an answer that was running
     * then, so that answer cannot bring a grant back.
     */
    fun signedOut() {
        reset()
        scope.launch { lock.withLock { reset(); waiting.clear(); claimedAt.clear(); kept.clear() } }
    }

    private fun reset() {
        grants = DeviceGrants()
        persist(saved.copy(enabled = emptySet(), always = emptySet()))
        _state.value = DeviceUiState()
    }

    private suspend fun register(enabled: Set<Capability>) {
        val shared = handlers.filter { it.capability in enabled }.associate { it.capability to runCatching { it.shared() }.getOrDefault(Shared()) }
        api.register(saved.deviceId, registration(shared.values))
        _state.update { it.copy(shared = shared.mapValues { (_, v) -> v.summary }) }
    }

    private fun handler(capability: Capability): DeviceHandler? = handlers.firstOrNull { it.capability == capability }

    private fun handler(request: DeviceRequest): DeviceHandler? =
        handlers.firstOrNull { it.capability in saved.enabled && it.handles(request.operation) }

    /** "Ask again" in Settings: [key] is no longer always allowed. */
    fun forget(key: String) {
        grants = grants.copy(always = grants.always - key, session = grants.session - key)
        persist(saved.copy(always = grants.always))
        _state.update { it.copy(always = grants.always) }
    }

    /** The user's answer on the open card. */
    fun answer(choice: DeviceChoice) {
        val prompt = _state.value.prompt ?: return
        _state.update { it.copy(prompt = null) }
        scope.launch {
            lock.withLock {
                if (choice == DeviceChoice.Deny) {
                    finish(prompt.request) { failed("The user declined this request on the phone.") }
                } else {
                    grants = grants.with(choice, prompt.keys)
                    if (choice == DeviceChoice.Always) {
                        persist(saved.copy(always = grants.always))
                        _state.update { it.copy(always = grants.always) }
                    }
                    finish(prompt.request) { run(prompt.request) }
                }
                next()
            }
        }
    }

    private suspend fun claim() = lock.withLock {
        if (_state.value.prompt != null) return@withLock
        // An answer whose request is past its deadline and last lease is never handed out again: nothing to post it to.
        kept.values.removeAll { (expiresAt, _) -> clock() / 1000.0 >= expiresAt + LEASE_MS / 1000.0 }
        val claimed = api.claim(saved.deviceId, saved.token).mapNotNull(DeviceRequest::parse)
        if (claimed.isEmpty()) return@withLock
        quickUntil = clock() + QUICK_WINDOW_MS
        queue(claimed)
        next()
    }

    /** Queues freshly claimed requests; one already waiting keeps its place and takes the new lease. Called with [lock] held. */
    private fun queue(claimed: List<DeviceRequest>) {
        claimed.forEach { fresh ->
            claimedAt[fresh.id] = clock()
            val at = waiting.indexOfFirst { it.id == fresh.id }
            if (at >= 0) waiting[at] = fresh else waiting.add(fresh)
        }
    }

    /**
     * The open card's request expired on Hermes (its deadline and any lease are past): the card goes, so it neither
     * runs late nor holds back every newer request.
     */
    private suspend fun dropExpiredPrompt() = lock.withLock {
        val open = _state.value.prompt ?: return@withLock
        if (clock() / 1000.0 < open.request.expiresAt + LEASE_MS / 1000.0) return@withLock
        _state.update { if (it.prompt === open) it.copy(prompt = null) else it }
        claimedAt.remove(open.request.id)
        next()
    }

    /** Works through the claimed requests until one needs the user. Called with [lock] held. */
    private suspend fun next() {
        while (true) {
            val request = waiting.removeFirstOrNull() ?: return
            if (request.id in kept) {
                // Already answered, only the post failed: send that answer under the new lease, without a card or a rerun.
                finish(request) { kept.getValue(request.id).second }
                continue
            }
            val prompt = try {
                (handler(request) ?: throw DeviceRefusal("this phone does not share what ${request.operation} needs")).prompt(request, now())
            } catch (c: CancellationException) {
                throw c
            } catch (e: DeviceRefusal) {
                finish(request) { failed(e.message ?: "refused") }
                continue
            } catch (e: Exception) {
                finish(request) { failed("the phone could not read the request: ${e::class.java.simpleName}") }
                continue
            }
            if (grants.cover(prompt.keys)) {
                finish(request) { run(request) }
                continue
            }
            _state.update { it.copy(prompt = prompt) }
            return
        }
    }

    private fun now() = Instant.ofEpochMilli(clock()).atZone(zone())

    /** Runs [request] on the phone and returns the result to post. Never throws. */
    private suspend fun run(request: DeviceRequest): JsonObject =
        try {
            val data = (handler(request) ?: throw DeviceRefusal("this phone does not share what ${request.operation} needs")).run(request, now())
            buildJsonObject {
                put("status", "succeeded")
                put("data", data)
                put("observed_at", Instant.ofEpochMilli(clock()).toString())
            }
        } catch (c: CancellationException) {
            throw c
        } catch (e: DeviceRefusal) {
            failed(e.message ?: "refused")
        } catch (e: Exception) {
            failed("the phone could not answer: ${e::class.java.simpleName}")
        }

    private fun failed(reason: String): JsonObject = buildJsonObject {
        put("status", "failed")
        put("error", reason)
        put("observed_at", Instant.ofEpochMilli(clock()).toString())
    }

    /**
     * Works out [result] for [request] and posts it, each step under a lease still trusted: past it (the user took
     * their time, or running took long) the request is claimed again first. A request Hermes gave up on is not run.
     *
     * The answer goes into [kept] as soon as it is worked out and leaves it once Hermes accepted it, so a request
     * answered before is posted with its [kept] answer and [result] is not called again. The post is tried up to
     * [POST_TRIES] times, under the same lease while it is trusted; after that the answer waits in [kept] for
     * the plugin to hand the request out again.
     */
    private suspend fun finish(request: DeviceRequest, result: suspend () -> JsonObject) {
        try {
            var current = leased(request) ?: return gaveUp(request)
            val answer = kept[request.id]?.second ?: result().also { kept[request.id] = request.expiresAt to it }
            for (attempt in 1..POST_TRIES) {
                current = leased(current) ?: return gaveUp(request)
                try {
                    api.complete(saved.deviceId, saved.token, current.id, current.lease, answer)
                    kept.remove(request.id)
                    return
                } catch (c: CancellationException) {
                    throw c
                } catch (e: Exception) {
                    if (attempt == POST_TRIES) throw e
                }
                delay(quickPollMs)
            }
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            toast("Couldn’t send the phone’s answer to Hermes")
        } finally {
            claimedAt.remove(request.id)
        }
    }

    /** Hermes expired [request]: whatever was kept for it has nowhere to go. */
    private fun gaveUp(request: DeviceRequest) {
        kept.remove(request.id)
        toast("Hermes stopped waiting for the phone")
    }

    /**
     * [request] under a lease still trusted: as it is while its own claim is recent, else claimed again. Null once its
     * deadline passed too, as Hermes then expires it rather than hand it out again.
     */
    private suspend fun leased(request: DeviceRequest): DeviceRequest? = when {
        clock() - (claimedAt[request.id] ?: 0L) <= LEASE_SAFE_MS -> request
        clock() / 1000.0 >= request.expiresAt -> null
        else -> reclaim(request)
    }

    private suspend fun reclaim(request: DeviceRequest): DeviceRequest? {
        while (clock() / 1000.0 < request.expiresAt + LEASE_MS / 1000.0) {
            val again = api.claim(saved.deviceId, saved.token).mapNotNull(DeviceRequest::parse)
            // The others the claim handed out take their new leases; the ones it did not keep theirs.
            queue(again.filter { it.id != request.id })
            again.firstOrNull { it.id == request.id }?.let { fresh -> claimedAt[fresh.id] = clock(); return fresh }
            delay(quickPollMs)
        }
        return null
    }

    private fun registration(shared: Collection<Shared>): JsonObject = buildJsonObject {
        put("name", deviceName().take(128).ifBlank { "Android phone" })
        put("grants", JsonArray(shared.flatMap { it.grants }.distinct().sorted().map(::JsonPrimitive)))
        put("token", saved.token)
        put("scope", buildJsonObject {
            // Every key is required by the plugin; a capability that is off or shares nothing leaves its lists empty.
            SCOPE_KEYS.forEach { key -> put(key, shared.firstNotNullOfOrNull { it.scope[key] } ?: JsonArray(emptyList())) }
        })
        put("features", JsonArray(emptyList()))
    }

    private fun persist(next: DeviceState) {
        saved = next
        store.save(next)
    }

    private companion object {
        /** How long after a claim its lease (35 s) is still trusted. */
        const val LEASE_SAFE_MS = 28_000L
        const val LEASE_MS = 35_000L
        const val QUICK_WINDOW_MS = 60_000L
        /** How many times one [finish] posts an answer before leaving it [kept] for the next hand-out. */
        const val POST_TRIES = 3
        val SCOPE_KEYS = listOf("calendar_ids", "calendars", "health_metrics", "health_write_metrics", "contact_fields")
    }
}
