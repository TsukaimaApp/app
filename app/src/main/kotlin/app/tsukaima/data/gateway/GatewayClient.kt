package app.tsukaima.data.gateway

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import app.tsukaima.data.api.AuthException
import app.tsukaima.data.api.CleartextGuard
import app.tsukaima.data.api.TrustedHost
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * The long-lived Hermes chat WebSocket (`/api/ws`): JSON-RPC requests, typed events, server requests,
 * an app-level heartbeat and reconnect with backoff. See docs/protocol/README.md §2.
 *
 * Concurrency model: all mutable connection state (socket, epoch, timers, retry count) is confined to one
 * actor coroutine launched in [scope]. Public calls, OkHttp listener callbacks and timers never touch that
 * state; they post an [Input] to [inbox], and the actor handles inputs one at a time, in arrival order.
 * Timers are jobs in [scope] that only post inputs, so they run on the scope's dispatcher (and on virtual
 * time under `runTest`). Every socket and timer input carries the [epoch] it was created in, and every
 * lifecycle transition bumps the epoch, so late callbacks from a dead socket or a superseded timer are dropped.
 * Shared outside the actor, all thread-safe: [pending], the [wanted] flag, and the public flows.
 *
 * A request timeout throws a plain [IOException] (not [GatewayClosedException]): the socket may be healthy.
 *
 * A plain-http [baseUrl] that [cleartextAllowed] refuses ([CleartextGuard]) is never connected to: the attempt
 * stops before the ticket is fetched, as after an auth failure, until the next [connect].
 *
 * Hermes refusing the socket (HTTP 403 on the upgrade, or close 4513) sets [refused] and waits [refusedBackoffMs]
 * before the next attempt instead of the usual [backoffMs] (D21), a longer wait for each refusal in a row: the same
 * answer is likely coming back until the URL or the credentials change ([disconnect], which clears the flag) or the
 * user returns to the app ([retryNow]). The steps start at 30 s rather than at the longest wait because 4513 is also
 * what a gateway that is restarting answers (`gateway_absent`).
 */
class GatewayClient(
    private val client: OkHttpClient,
    private val baseUrl: () -> String,
    private val ticket: suspend () -> String,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    private val heartbeatMs: Long = 15_000,
    private val deadlineMs: Long = 45_000,
    private val backoffMs: List<Long> = listOf(1_000L, 2_000L, 5_000L, 10_000L),
    /** The waits after Hermes refused the socket ([refused]), one per refusal in a row, instead of [backoffMs]. */
    private val refusedBackoffMs: List<Long> = listOf(30_000L, 60_000L, 120_000L, 300_000L),
    private val ticketTimeoutMs: Long = 15_000,
    private val logger: (String, Throwable?) -> Unit = { _, _ -> },
    private val cleartextAllowed: (HttpUrl) -> Boolean = TrustedHost::allowsCleartext,
    /** Speaks Hermes 1.0's gateway wire when `gateway.ready` announces it; see [CanonicalWire]. */
    private val wire: CanonicalWire = CanonicalWire(),
) : RpcTransport {
    init {
        require(heartbeatMs > 0 && deadlineMs > 0 && ticketTimeoutMs > 0) { "intervals must be positive" }
        require(backoffMs.isNotEmpty()) { "backoffMs must not be empty" }
        require(refusedBackoffMs.isNotEmpty() && refusedBackoffMs.all { it > 0 }) { "refusedBackoffMs must be positive" }
    }

    private val _state = MutableStateFlow(ConnectionState.Disconnected)
    val state: StateFlow<ConnectionState> = _state.asStateFlow()

    private val _refused = MutableStateFlow(false)

    /**
     * True while the last attempt ended in Hermes refusing the socket (HTTP 403 on the upgrade, or close 4513): the
     * offline bar says so, and the next attempt waits [refusedBackoffMs]. Cleared when a socket opens, when an attempt
     * fails any other way, and by [disconnect]; [connect] leaves it (the poll loop calls it on every round).
     */
    val refused: StateFlow<Boolean> = _refused.asStateFlow()

    private val _events = MutableSharedFlow<Frame.Event>(
        replay = 0, extraBufferCapacity = 1024, onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val events: SharedFlow<Frame.Event> = _events.asSharedFlow()

    private val serverRequestChannel = Channel<Frame.ServerRequest>(Channel.UNLIMITED)

    /**
     * Server→client requests (approval, clarify), buffered until collected so none is lost while no screen
     * is listening. Single-consumer: there must be exactly one collector (each request goes to one of them).
     */
    val serverRequests: Flow<Frame.ServerRequest> = serverRequestChannel.receiveAsFlow()

    /** Caller request ids, `t<n>`. */
    private val requestIds = AtomicLong()

    /** Gateway-owned frames (capabilities, pings), `g<n>`: never awaited, so their responses are ignored. */
    private val internalIds = AtomicLong()

    /** Requests sent on the current socket, awaiting their response. */
    private val pending = ConcurrentHashMap<String, CompletableDeferred<JsonObject>>()

    /** Set by connect()/disconnect() (and cleared on auth failure); reconnects only happen while true. */
    private val wanted = MutableStateFlow(false)

    private val inbox = Channel<Input>(Channel.UNLIMITED)

    // ---- Actor-confined state: only read or written inside handle(). ----
    private var epoch = 0L
    private var socket: WebSocket? = null

    /**
     * The current socket once `gateway.ready` arrived, else null. Written only by the actor (and its
     * completion handler); read by [respond] from any thread.
     */
    @Volatile private var liveSocket: WebSocket? = null
    private var lastInboundAt = 0L
    private var retries = 0

    /** Refusals in a row ([refused]); picks the step of [refusedBackoffMs]. Reset once a session is ready. */
    private var refusals = 0

    /** [Input.Dropped.reason] of the last drop, so an outage logs each distinct close code or HTTP status once. */
    private var lastDropReason: String? = null
    private var ticketJob: Job? = null
    private var retryJob: Job? = null
    private var heartbeatJob: Job? = null

    private sealed interface Input {
        data object Connect : Input
        data object Disconnect : Input
        class Send(val text: String, val id: String, val reply: CompletableDeferred<JsonObject>) : Input
        class TicketReady(val epoch: Long, val ticket: String) : Input
        class TicketFailed(val epoch: Long, val error: Throwable) : Input
        class Opened(val epoch: Long) : Input
        class Message(val epoch: Long, val text: String) : Input
        /** The socket went away; [reason] and [error] only feed the log line (never the ws URL, which holds the ticket). */
        class Dropped(val epoch: Long, val reason: String, val error: Throwable? = null, val refused: Boolean = false) : Input
        class Tick(val epoch: Long) : Input
        class Retry(val epoch: Long) : Input
        data object RetryNow : Input
    }

    init {
        val actor = scope.launch {
            for (input in inbox) {
                try {
                    handle(input)
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    // Never let one bad input kill the actor: abandon the current socket and let reconnect take over.
                    logger("gateway: ${input::class.simpleName} handler failed; dropping connection", t)
                    socket?.cancel()
                    drop()
                }
            }
        }
        // Runs after the actor has finished (or never started), so the confined state is safe to touch here.
        actor.invokeOnCompletion {
            inbox.close()
            serverRequestChannel.close()
            while (true) {
                val leftover = inbox.tryReceive().getOrNull() ?: break
                (leftover as? Input.Send)?.reply?.completeExceptionally(GatewayClosedException())
            }
            wanted.value = false
            _refused.value = false
            socket?.cancel()
            socket = null
            liveSocket = null
            failPending()
            _state.value = ConnectionState.Disconnected
        }
    }

    /** Starts connecting (idempotent). Keeps reconnecting until [disconnect] or an auth failure. */
    fun connect() {
        wanted.value = true
        post(Input.Connect)
    }

    /**
     * Cuts a [refused] client's long wait short: the next attempt starts now (the app came to the foreground, or the
     * user signed in again). A no-op unless the client is waiting out a refusal; an ordinary backoff is left alone.
     */
    fun retryNow() = post(Input.RetryNow)

    /** Closes with 1000, fails pending requests with [GatewayClosedException], stops reconnecting (idempotent). */
    fun disconnect() {
        wanted.value = false
        post(Input.Disconnect)
    }

    override val stopKeepsQueue: Boolean get() = wire.active

    override suspend fun request(method: String, params: JsonObject): JsonObject =
        request(method, params, DEFAULT_TIMEOUT_MS)

    override suspend fun requestSlow(method: String, params: JsonObject, timeoutMs: Long): JsonObject =
        request(method, params, timeoutMs)

    /**
     * Sends [method] once the gateway is [ConnectionState.Connected] (waiting through a reconnect if needed)
     * and suspends for the response; [timeoutMs] covers both the wait and the round trip.
     * @throws RpcException on an error frame.
     * @throws GatewayClosedException if the socket closes while pending, or the client is not wanted.
     * @throws IOException (plain) on timeout; a [RewoundThenFailed] wrapping it when the timeout ended the submit of
     *   an edit whose rewind had committed (this deadline started first, so it fires before the submit's own).
     */
    suspend fun request(
        method: String,
        params: JsonObject = JsonObject(emptyMap()),
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): JsonObject {
        var rewound = false
        return withTimeoutOrNull(timeoutMs) {
            // Which wire the server speaks is known once it said `gateway.ready`. A call the wire answers itself
            // (a removed image) does not wait for a reconnect.
            if (!wire.local(method)) awaitConnected()
            wire.request(method, params, timeoutMs, ::send) { rewound = true }
        } ?: IOException("gateway request '$method' timed out after ${timeoutMs}ms").let { throw if (rewound) RewoundThenFailed(it) else it }
    }

    /** One request frame on the socket, as given. */
    private suspend fun send(method: String, params: JsonObject, timeoutMs: Long): JsonObject {
        val id = "t${requestIds.incrementAndGet()}"
        val reply = CompletableDeferred<JsonObject>()
        try {
            return withTimeoutOrNull(timeoutMs) {
                awaitConnected()
                post(Input.Send(JsonRpc.encodeRequest(id, method, params), id, reply))
                reply.await()
            } ?: throw IOException("gateway request '$method' timed out after ${timeoutMs}ms")
        } finally {
            reply.cancel()
            pending.remove(id)
        }
    }

    /**
     * Enqueues the answer directly on the live (ready) socket; OkHttp's [WebSocket.send] is thread-safe.
     * Returns false when there is no live socket, it refused the frame (closing, queue full), or the gateway
     * prompt [id] names is not one this socket holds ([CanonicalWire.UNKNOWN_PROMPT]): the answer
     * was not sent and the caller may let the user try again. The server re-offers open requests on resume.
     *
     * On Hermes 1.0 the answer is a call (`approval.respond` / `clarify.respond`) sent under a [pending] id, so
     * its reply is read on [scope] (pr:F3): an error reply (permission_denied, stale_generation, invalid_params)
     * or `status: already_resolved` (the prompt timed out on the server) means the answer did not count, and a
     * `request.cancel {id, method, reason: "refused"}` goes out on [events] so the card and notification do not
     * keep claiming it was answered. A closed socket or no reply in time is not a refusal: nothing is emitted.
     */
    override fun respond(id: String, result: JsonObject): Boolean {
        val socket = liveSocket ?: return false
        val (method, params) = wire.answer(id, result) ?: return socket.send(JsonRpc.encodeResult(id, result))
        // A prompt this socket does not hold (opened before a reconnect, not resumed since) cannot be answered:
        // not sent, so the card or notification stays answerable.
        if (method == CanonicalWire.UNKNOWN_PROMPT) return false
        // A prompt of the gateway's wire is answered with a call. An empty method: the prompt is gone already.
        if (method.isEmpty()) return true
        val callId = "t${requestIds.incrementAndGet()}"
        val reply = CompletableDeferred<JsonObject>()
        pending[callId] = reply // before the send, so a fast reply finds it
        if (!socket.send(JsonRpc.encodeRequest(callId, method, params))) {
            pending.remove(callId)
            return false
        }
        scope.launch {
            val refused = try {
                withTimeoutOrNull(DEFAULT_TIMEOUT_MS) { reply.await() }?.get("status")
                    .let { (it as? JsonPrimitive)?.contentOrNull == ALREADY_RESOLVED }
            } catch (_: RpcException) {
                true
            } catch (_: GatewayClosedException) {
                false
            } finally {
                pending.remove(callId)
            }
            if (refused) {
                val cancel = buildJsonObject {
                    put("id", id)
                    put("method", method.substringBefore('.'))
                    put("reason", REFUSED_REASON)
                }
                val sid = (params["session_id"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                _events.tryEmit(Frame.Event("request.cancel", sid, null, cancel))
            }
        }
        return true
    }

    /** Like [respond], with a JSON-RPC error frame. */
    override fun respondError(id: String, code: Int, message: String): Boolean {
        val socket = liveSocket ?: return false
        // The gateway's prompts have no decline frame: an unanswered one stays open for other viewers.
        return wire.owns(id) || socket.send(JsonRpc.encodeError(id, code, message))
    }

    private suspend fun awaitConnected() {
        val s = combine(state, wanted) { s, w -> if (s == ConnectionState.Disconnected && !w) null else s }
            .first { it == null || it == ConnectionState.Connected }
        if (s == null) throw GatewayClosedException()
    }

    private fun post(input: Input) {
        if (inbox.trySend(input).isFailure) {
            (input as? Input.Send)?.reply?.completeExceptionally(GatewayClosedException())
        }
    }

    // ---- Actor ----

    private fun handle(input: Input) {
        when (input) {
            Input.Connect -> if (wanted.value && _state.value == ConnectionState.Disconnected) {
                retries = 0
                startAttempt(ConnectionState.Connecting)
            }
            Input.Disconnect -> teardown()
            is Input.Send -> send(input)
            is Input.TicketReady -> if (current(input.epoch) && wanted.value) openSocket(input.ticket)
            is Input.TicketFailed -> if (current(input.epoch)) {
                if (input.error is AuthException) {
                    wanted.value = false
                    teardown()
                } else {
                    // Only the first failure after a success logs, so a long outage does not flood logcat.
                    if (retries == 0) logger("gateway: ticket fetch failed", input.error)
                    drop()
                }
            }
            is Input.Opened -> if (current(input.epoch)) onOpened()
            is Input.Message -> if (current(input.epoch)) onMessage(input.text)
            is Input.Dropped -> if (current(input.epoch)) {
                // The first drop after a success logs, and so does each new cause during an outage (a 4513 relay
                // close after a 403 upgrade refusal, say); the same cause repeating every backoff step does not.
                if (retries == 0 || input.reason != lastDropReason) {
                    logger("gateway: connection lost (${input.reason})", input.error)
                }
                lastDropReason = input.reason
                drop(refused = input.refused)
            }
            is Input.Tick -> if (current(input.epoch)) onTick()
            is Input.Retry -> if (current(input.epoch) && wanted.value) startAttempt(ConnectionState.Reconnecting)
            Input.RetryNow -> if (wanted.value && _refused.value && retryJob?.isActive == true) {
                cancelJobs()
                retries = 0
                startAttempt(ConnectionState.Reconnecting)
            }
        }
    }

    private fun current(e: Long) = e == epoch

    private fun startAttempt(s: ConnectionState) {
        val base = baseUrl().toHttpUrlOrNull()
        if (base != null && CleartextGuard.refuses(base, cleartextAllowed)) {
            logger("gateway: ${CleartextGuard.MESSAGE}", null)
            wanted.value = false
            teardown()
            return
        }
        val e = ++epoch
        _state.value = s
        ticketJob = scope.launch {
            val result = try {
                Input.TicketReady(e, withTimeout(ticketTimeoutMs) { ticket() })
            } catch (t: Throwable) {
                // Our own cancellation (teardown/scope) propagates; anything else, including the ticket
                // timeout or a CancellationException leaked by the supplier, is a failed attempt.
                if (!isActive) throw t
                Input.TicketFailed(e, t)
            }
            post(result)
        }
    }

    private fun openSocket(t: String) {
        ticketJob = null
        val url = baseUrl().trimEnd('/').replaceFirst("http", "ws") +
            "/api/ws?ticket=" + URLEncoder.encode(t, "UTF-8")
        val request = try {
            Request.Builder().url(url).build()
        } catch (_: IllegalArgumentException) {
            drop() // malformed server URL: same as a failed connect, back off and retry
            return
        }
        socket = client.newWebSocket(request, Listener(epoch))
    }

    private fun onOpened() {
        _refused.value = false // the upgrade went through; a 4513 close that follows sets it again
        lastInboundAt = clock()
        sendInternal("client.capabilities", buildJsonObject { put("server_requests", true) })
        val e = epoch
        heartbeatJob = scope.launch {
            while (true) {
                delay(heartbeatMs)
                post(Input.Tick(e))
            }
        }
    }

    private fun onMessage(text: String) {
        lastInboundAt = clock()
        for (frame in JsonRpc.decodeFrames(text)) {
            when (frame) {
                is Frame.Response -> pending.remove(frame.id)?.let { reply ->
                    val error = frame.error
                    if (error != null) {
                        reply.completeExceptionally(RpcException(error.code, error.message, error.data))
                    } else {
                        reply.complete(frame.result ?: JsonObject(emptyMap()))
                    }
                }
                is Frame.Event -> {
                    if (frame.type == READY_EVENT) wire.onReady(frame.payload)
                    if (frame.type == READY_EVENT && _state.value != ConnectionState.Connected) {
                        retries = 0
                        refusals = 0
                        liveSocket = socket
                        _state.value = ConnectionState.Connected
                    }
                    for (out in wire.inbound(frame)) {
                        when (out) {
                            is Frame.Event -> _events.tryEmit(out)
                            is Frame.ServerRequest -> serverRequestChannel.trySend(out)
                            else -> Unit
                        }
                    }
                }
                is Frame.ServerRequest -> serverRequestChannel.trySend(frame)
                is Frame.Unknown -> Unit
            }
        }
    }

    private fun onTick() {
        val s = socket ?: return
        if (clock() - lastInboundAt >= deadlineMs) {
            s.close(HEARTBEAT_CLOSE_CODE, "heartbeat timeout")
            drop()
        } else {
            sendInternal("gateway.ping", JsonObject(emptyMap()))
        }
    }

    private fun send(input: Input.Send) {
        val reply = input.reply
        val id = input.id
        if (reply.isCompleted) return // timed out or cancelled before reaching the actor
        val s = socket
        if (s == null || _state.value != ConnectionState.Connected) {
            reply.completeExceptionally(GatewayClosedException())
            return
        }
        pending[id] = reply
        // The caller may have timed out between the check above and the put; don't leak its entry.
        if (reply.isCompleted) pending.remove(id, reply)
        if (!s.send(input.text)) pending.remove(id)?.completeExceptionally(GatewayClosedException())
    }

    private fun sendInternal(method: String, params: JsonObject) {
        socket?.send(JsonRpc.encodeRequest("g${internalIds.incrementAndGet()}", method, params))
    }

    /**
     * The current socket (or attempt) is gone: fail in-flight requests, then back off or stop. [refused]: Hermes
     * refused it, so the wait is [refusedBackoffMs]; any other end clears [GatewayClient.refused].
     */
    private fun drop(refused: Boolean = false) {
        val e = ++epoch
        cancelJobs()
        socket = null
        liveSocket = null
        failPending()
        _refused.value = refused && wanted.value
        if (!wanted.value) {
            _state.value = ConnectionState.Disconnected
            return
        }
        _state.value = ConnectionState.Reconnecting
        val wait = if (refused) {
            refusedBackoffMs[refusals++.coerceAtMost(refusedBackoffMs.lastIndex)]
        } else {
            refusals = 0
            backoffMs[retries.coerceAtMost(backoffMs.lastIndex)]
        }
        retries++
        retryJob = scope.launch {
            delay(wait)
            post(Input.Retry(e))
        }
    }

    private fun teardown() {
        epoch++
        cancelJobs()
        socket?.close(NORMAL_CLOSE_CODE, null)
        socket = null
        liveSocket = null
        failPending()
        retries = 0
        refusals = 0
        _refused.value = false
        _state.value = ConnectionState.Disconnected
    }

    private fun cancelJobs() {
        ticketJob?.cancel()
        retryJob?.cancel()
        heartbeatJob?.cancel()
        ticketJob = null
        retryJob = null
        heartbeatJob = null
    }

    private fun failPending() {
        for (id in pending.keys) pending.remove(id)?.completeExceptionally(GatewayClosedException())
    }

    /** Hops every OkHttp callback onto the actor, tagged with the epoch the socket was opened in. */
    private inner class Listener(private val epoch: Long) : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) = post(Input.Opened(epoch))

        override fun onMessage(webSocket: WebSocket, text: String) = post(Input.Message(epoch, text))

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(NORMAL_CLOSE_CODE, null)
            post(Input.Dropped(epoch, "closed $code $reason", refused = code == REFUSED_CLOSE_CODE))
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) =
            post(Input.Dropped(epoch, "closed $code $reason", refused = code == REFUSED_CLOSE_CODE))

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = post(
            Input.Dropped(epoch, "failure" + (response?.code?.let { " HTTP $it" } ?: ""), t, refused = response?.code == REFUSED_HTTP_CODE),
        )
    }

    private companion object {
        const val DEFAULT_TIMEOUT_MS = 60_000L
        const val READY_EVENT = "gateway.ready"
        const val NORMAL_CLOSE_CODE = 1000
        const val HEARTBEAT_CLOSE_CODE = 4000

        /** Hermes refusing the socket (D21): its close code, and the upgrade's HTTP status. */
        const val REFUSED_CLOSE_CODE = 4513
        const val REFUSED_HTTP_CODE = 403

        /** The gateway's reply to an answer for a prompt that is gone (it timed out, or another client answered). */
        const val ALREADY_RESOLVED = "already_resolved"

        /** `request.cancel` reason for an answer the gateway did not take (not `resolved`, which marks an answered card). */
        const val REFUSED_REASON = "refused"
    }
}
