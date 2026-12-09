package app.tsukaima.device

import app.tsukaima.domain.device.DeviceChoice
import app.tsukaima.domain.device.DeviceGrants
import app.tsukaima.domain.device.DevicePrompt
import app.tsukaima.domain.device.DevicePrompts
import app.tsukaima.domain.device.DeviceRefusal
import app.tsukaima.domain.device.DeviceRequest
import app.tsukaima.domain.device.HealthAnswers
import app.tsukaima.domain.device.HealthMetric
import app.tsukaima.domain.device.HealthQuery
import app.tsukaima.domain.device.HealthSource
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
    val healthEnabled: Boolean = false,
    val always: Set<String> = emptySet(),
)

interface DeviceStore {
    fun load(): DeviceState
    fun save(state: DeviceState)
}

/** Health Connect as the controller sees it. */
interface HealthAccess {
    /** The categories Health Connect lets this app read and write right now (the user can change them there). */
    suspend fun granted(): Pair<Set<HealthMetric>, Set<HealthMetric>>
    val source: HealthSource
}

/** What the screens show of phone access. */
data class DeviceUiState(
    val healthEnabled: Boolean = false,
    /** Categories shared for reading and for logging, as last registered with Hermes. */
    val read: Set<HealthMetric> = emptySet(),
    val write: Set<HealthMetric> = emptySet(),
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
 * A claim's lease lasts 35 s, the request itself five minutes. An answer that comes later than the lease is posted
 * under a fresh one: the request is claimed again once the old lease lapsed.
 */
class DeviceController(
    private val api: DeviceApi,
    private val store: DeviceStore,
    private val health: HealthAccess,
    private val scope: CoroutineScope,
    private val deviceName: () -> String,
    private val active: () -> Boolean,
    private val toast: (String) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val idlePollMs: Long = 20_000,
    private val quickPollMs: Long = 2_000,
) {
    private var saved = store.load()
    private var grants = DeviceGrants(always = saved.always)
    private val _state = MutableStateFlow(DeviceUiState(healthEnabled = saved.healthEnabled, always = saved.always))
    val state: StateFlow<DeviceUiState> = _state.asStateFlow()

    private val lock = Mutex()
    private val waiting = ArrayDeque<DeviceRequest>()
    private var claimedAt = 0L
    private var quickUntil = 0L
    private var loop: Job? = null

    /** Starts claiming requests (idempotent); call once the app is signed in. */
    fun start() {
        if (loop != null) return
        loop = scope.launch {
            if (saved.healthEnabled) runCatching { register() }
            while (true) {
                if (saved.healthEnabled && active() && _state.value.prompt == null) runCatching { claim() }
                delay(if (clock() < quickUntil) quickPollMs else idlePollMs)
            }
        }
    }

    /** The agent started a `mobile_*` tool: look for its request now, and often for the next minute. */
    fun poke() {
        if (!saved.healthEnabled) return
        quickUntil = clock() + QUICK_WINDOW_MS
        scope.launch { if (active() && _state.value.prompt == null) runCatching { claim() } }
    }

    /**
     * The Health switch. Turning it on registers what Health Connect grants right now with Hermes; with nothing
     * granted it stays off. Returns whether it is on afterwards.
     */
    suspend fun setHealthEnabled(on: Boolean): Boolean {
        if (!on) {
            persist(saved.copy(healthEnabled = false))
            _state.update { it.copy(healthEnabled = false, prompt = null) }
            waiting.clear()
            // Tell Hermes the phone shares nothing any more; a failure leaves the plugin asking a phone that says no.
            runCatching { api.register(saved.deviceId, registration(emptySet(), emptySet())) }
            return false
        }
        val (read, write) = health.granted()
        if (read.isEmpty() && write.isEmpty()) {
            toast("Health Connect shares nothing with Tsukaima yet")
            return false
        }
        try {
            api.register(saved.deviceId, registration(read, write))
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            toast(if (e.message.orEmpty().contains("404")) "This Hermes has no Hermes Mobile plugin" else "Couldn’t turn on phone access: ${e.message ?: "server error"}")
            return false
        }
        persist(saved.copy(healthEnabled = true))
        _state.update { it.copy(healthEnabled = true, read = read, write = write) }
        return true
    }

    /** Registers again with what Health Connect grants now (the user may have changed it there). */
    suspend fun register() {
        val (read, write) = health.granted()
        api.register(saved.deviceId, registration(read, write))
        _state.update { it.copy(read = read, write = write) }
    }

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
                    finish(prompt.request, failed("The user declined this request on the phone."))
                } else {
                    grants = grants.with(choice, prompt.keys)
                    if (choice == DeviceChoice.Always) {
                        persist(saved.copy(always = grants.always))
                        _state.update { it.copy(always = grants.always) }
                    }
                    finish(prompt.request, run(prompt.request))
                }
                next()
            }
        }
    }

    private suspend fun claim() = lock.withLock {
        if (_state.value.prompt != null) return@withLock
        val claimed = api.claim(saved.deviceId, saved.token).mapNotNull(DeviceRequest::parse)
        if (claimed.isEmpty()) return@withLock
        claimedAt = clock()
        quickUntil = clock() + QUICK_WINDOW_MS
        waiting.addAll(claimed.filter { new -> waiting.none { it.id == new.id } })
        next()
    }

    /** Works through the claimed requests until one needs the user. Called with [lock] held. */
    private suspend fun next() {
        while (true) {
            val request = waiting.removeFirstOrNull() ?: return
            val (read, write) = runCatching { health.granted() }.getOrDefault(emptySet<HealthMetric>() to emptySet())
            val prompt = try {
                DevicePrompts.of(request, read, write, zone(), Instant.ofEpochMilli(clock()).atZone(zone()))
            } catch (e: DeviceRefusal) {
                finish(request, failed(e.message ?: "refused"))
                continue
            }
            if (grants.cover(prompt.keys)) {
                finish(request, run(request))
                continue
            }
            _state.update { it.copy(prompt = prompt, read = read, write = write) }
            return
        }
    }

    /** Runs [request] against Health Connect and returns the result to post. Never throws. */
    private suspend fun run(request: DeviceRequest): JsonObject =
        try {
            val (read, write) = health.granted()
            val now = Instant.ofEpochMilli(clock()).atZone(zone())
            val data = when (request.operation) {
                DevicePrompts.HEALTH_SUMMARY -> HealthAnswers.summary(HealthQuery.parse(request.arguments, read, zone()), health.source)
                DevicePrompts.HEALTH_LOG -> HealthAnswers.log(request.arguments, write, health.source, now)
                else -> throw DeviceRefusal("this phone app does not offer ${request.operation}")
            }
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
            failed("Health Connect could not answer: ${e::class.java.simpleName}")
        }

    private fun failed(reason: String): JsonObject = buildJsonObject {
        put("status", "failed")
        put("error", reason)
        put("observed_at", Instant.ofEpochMilli(clock()).toString())
    }

    /**
     * Posts [result] for [request]. Past the lease (the user took their time) the request is claimed again first:
     * the plugin hands it out anew once the old lease lapsed, until the request expires.
     */
    private suspend fun finish(request: DeviceRequest, result: JsonObject) {
        try {
            var lease = request.lease
            if (clock() - claimedAt > LEASE_SAFE_MS) {
                lease = reclaim(request) ?: return toast("Hermes stopped waiting for the phone")
            }
            api.complete(saved.deviceId, saved.token, request.id, lease, result)
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            toast("Couldn’t send the phone’s answer to Hermes")
        }
    }

    private suspend fun reclaim(request: DeviceRequest): String? {
        while (clock() / 1000.0 < request.expiresAt + LEASE_MS / 1000.0) {
            val again = api.claim(saved.deviceId, saved.token).mapNotNull(DeviceRequest::parse)
            claimedAt = clock()
            again.filter { it.id != request.id && waiting.none { w -> w.id == it.id } }.forEach(waiting::add)
            again.firstOrNull { it.id == request.id }?.let { return it.lease }
            delay(quickPollMs)
        }
        return null
    }

    private fun registration(read: Set<HealthMetric>, write: Set<HealthMetric>): JsonObject = buildJsonObject {
        put("name", deviceName().take(128).ifBlank { "Android phone" })
        put("grants", JsonArray(listOfNotNull("health.read".takeIf { read.isNotEmpty() }, "health.write".takeIf { write.isNotEmpty() }).map(::JsonPrimitive)))
        put("token", saved.token)
        put("scope", buildJsonObject {
            put("calendar_ids", JsonArray(emptyList()))
            put("calendars", JsonArray(emptyList()))
            put("health_metrics", JsonArray(read.sortedBy { it.ordinal }.map { JsonPrimitive(it.wire) }))
            put("health_write_metrics", JsonArray(write.sortedBy { it.ordinal }.map { JsonPrimitive(it.wire) }))
            put("contact_fields", JsonArray(emptyList()))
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
    }
}
