package app.tsukaima.data.gateway

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import app.tsukaima.domain.Step

/** Which sessions the app keeps watching for notifications. [watched] is oldest first; [held] counts open chats per live id. */
sealed interface SessionWatchState {
    val watched: List<String>
    val held: Map<String, Int>

    /** No Hermes 1.0 connection (down, or Hermes 0.23): the ids wait for the next one and nothing is sent. */
    data class Away(override val watched: List<String> = emptyList(), override val held: Map<String, Int> = emptyMap()) : SessionWatchState

    /** Connected to Hermes 1.0 under [generation]; only results of that connection's run count. */
    data class Attached(override val watched: List<String>, override val held: Map<String, Int>, val generation: Long) : SessionWatchState
}

sealed interface SessionWatchEvent {
    /** A turn of [id] showed activity: `message.start`, a `tool.*` event or a server request naming it. */
    data class TurnSeen(val id: String) : SessionWatchEvent

    /** A `message.complete` or `error` of [id] arrived, live or reported after a resume. */
    data class TurnEnded(val id: String) : SessionWatchEvent

    /** An open chat bound live id [id]; its own reconnect resumes it. */
    data class Held(val id: String) : SessionWatchEvent

    /** That chat closed or moved to another live id. */
    data class Released(val id: String) : SessionWatchEvent

    /** A `gateway.ready` started connection [generation]; [canonical] when it speaks Hermes 1.0's wire. */
    data class Connected(val generation: Long, val canonical: Boolean) : SessionWatchEvent

    /** The socket is down. */
    data object Lost : SessionWatchEvent

    /** The quiet resume of [asked] on connection [generation] answered for [sessionId]; [live]: running or queued input. */
    data class Resumed(val asked: String, val generation: Long, val sessionId: String, val live: Boolean, val open: List<Frame.ServerRequest>) : SessionWatchEvent

    /** The quiet resume of [asked] on connection [generation] was refused with an RPC error. */
    data class Refused(val asked: String, val generation: Long) : SessionWatchEvent

    /** The user signed out: the account's sessions are forgotten. */
    data object SignedOut : SessionWatchEvent
}

sealed interface SessionWatchEffect {
    /** Cancel any run, then resume [ids] one after another, quietly, reporting [SessionWatchEvent.Resumed] or [SessionWatchEvent.Refused]. */
    data class Resume(val ids: List<String>, val generation: Long) : SessionWatchEffect

    /** Cancel the run in flight. */
    data object CancelRun : SessionWatchEffect

    /** Hand an open prompt to the notifications ([app.tsukaima.data.ConnectionManager.reoffer]). */
    data class Offer(val request: Frame.ServerRequest) : SessionWatchEffect

    /** Report a turn of [id] that ended while away: a `message.complete` without a payload. */
    data class ReportEnd(val id: String) : SessionWatchEffect
}

/**
 * On Hermes 1.0 a new socket holds no session subscriptions (`gateway.ready`), and only an open chat resumes its own.
 * A chat the user left while its turn ran would stay silent after a reconnect: its approvals, questions and end never
 * reach the notifications. So the sessions this socket saw a turn of are watched until the turn ends, and each new
 * 1.0 connection resumes those no open chat holds, with `omit_messages`; the snapshot's open prompts are offered to
 * the notifications again, and a turn that ended while away (`running: false`, no `pending` input) is reported once.
 *
 * State machine: SessionWatch (docs/state-machines.md#sessionwatch)
 *
 *     any --TurnSeen(id)--> same, id newest, oldest dropped past CAPACITY
 *     any --TurnEnded(id)--> same, id dropped
 *     any --Held(id)--> same, held[id] + 1
 *     any --Released(id), held--> same, held[id] - 1
 *     any --Connected(gen, canonical)--> Attached(gen) [Resume(watched not held, gen)] (no Resume when none)
 *     any --Connected(not canonical)--> Away
 *     Attached --Lost--> Away [CancelRun]
 *     Attached(gen) --Resumed(asked watched, gen, live)--> asked re-keyed to sessionId [Offer(each open)]
 *     Attached(gen) --Resumed(asked watched, gen, not live)--> asked dropped [ReportEnd(sessionId)]
 *     Attached(gen) --Refused(asked, gen)--> asked dropped
 *     any --SignedOut--> Away(nothing watched, held kept) [CancelRun]
 *     Refused: TurnSeen/TurnEnded/Held/Released with a blank id; Released not held; Lost in Away; Resumed or Refused
 *       in Away, of another generation, or of an id no longer watched.
 *     Threading: one lock in [SessionWatcher] guards the state and the run; effects are non-blocking and run under it.
 */
object SessionWatch {
    /** Sessions watched at most; the oldest goes first. */
    const val CAPACITY = 16

    fun next(state: SessionWatchState, event: SessionWatchEvent): Step<SessionWatchState, SessionWatchEffect> = when (event) {
        is SessionWatchEvent.TurnSeen -> if (event.id.isBlank()) Step(state) else Step(state.with((state.watched - event.id + event.id).takeLast(CAPACITY)))
        is SessionWatchEvent.TurnEnded -> if (event.id !in state.watched) Step(state) else Step(state.with(state.watched - event.id))
        is SessionWatchEvent.Held -> if (event.id.isBlank()) Step(state) else Step(state.with(held = state.held + (event.id to (state.held[event.id] ?: 0) + 1)))
        is SessionWatchEvent.Released -> when (val n = state.held[event.id]) {
            null -> Step(state)
            else -> Step(state.with(held = if (n > 1) state.held + (event.id to n - 1) else state.held - event.id))
        }
        is SessionWatchEvent.Connected -> if (!event.canonical) {
            Step(SessionWatchState.Away(state.watched, state.held))
        } else {
            val due = state.watched.filter { it !in state.held }
            Step(SessionWatchState.Attached(state.watched, state.held, event.generation), listOfNotNull(due.takeIf { it.isNotEmpty() }?.let { SessionWatchEffect.Resume(it, event.generation) }))
        }
        SessionWatchEvent.Lost -> if (state !is SessionWatchState.Attached) Step(state) else Step(SessionWatchState.Away(state.watched, state.held), listOf(SessionWatchEffect.CancelRun))
        is SessionWatchEvent.Resumed -> when {
            !current(state, event.generation, event.asked) -> Step(state)
            event.live -> Step(state.with(state.watched.map { if (it == event.asked) event.sessionId else it }.distinct()), event.open.map(SessionWatchEffect::Offer))
            else -> Step(state.with(state.watched - event.asked - event.sessionId), listOf(SessionWatchEffect.ReportEnd(event.sessionId)))
        }
        is SessionWatchEvent.Refused -> if (!current(state, event.generation, event.asked)) Step(state) else Step(state.with(state.watched - event.asked))
        SessionWatchEvent.SignedOut -> Step(SessionWatchState.Away(held = state.held), listOf(SessionWatchEffect.CancelRun))
    }

    /** The generation guard: a result counts only on its own connection, for an id still watched. */
    private fun current(state: SessionWatchState, generation: Long, asked: String) =
        state is SessionWatchState.Attached && state.generation == generation && asked in state.watched

    private fun SessionWatchState.with(watched: List<String> = this.watched, held: Map<String, Int> = this.held): SessionWatchState = when (this) {
        is SessionWatchState.Away -> copy(watched = watched, held = held)
        is SessionWatchState.Attached -> copy(watched = watched, held = held)
    }
}

/**
 * The app-wide holder of [SessionWatch]: hears the gateway's [events] (with the turn ends chats report) and the
 * forwarded [serverRequests], and runs one sequential quiet resume per Hermes 1.0 connection ([resumeQuiet]).
 * [offer] and [reportEnd] reach the notifications; [connected] says whether the socket is up now. Nothing is sent on
 * Hermes 0.23 ([canonical] false).
 *
 * Threading: one lock guards [state] and [run]; never taken by a callback. Effects only launch, cancel or `tryEmit`.
 */
class SessionWatcher(
    private val scope: CoroutineScope,
    private val events: Flow<Frame.Event>,
    private val serverRequests: Flow<Frame.ServerRequest>,
    private val connection: StateFlow<ConnectionState>,
    private val canonical: () -> Boolean,
    private val resumeQuiet: suspend (String) -> JsonObject,
    private val offer: (Frame.ServerRequest) -> Unit,
    private val reportEnd: (Frame.Event) -> Unit,
    private val logger: (String, Throwable?) -> Unit = { _, _ -> },
) {
    private val lock = Any()
    private var state: SessionWatchState = SessionWatchState.Away()
    private var run: Job? = null
    private var connections = 0L

    fun start() {
        scope.launch {
            events.collect { ev ->
                when {
                    ev.type == READY_EVENT -> synchronized(lock) { dispatch(SessionWatchEvent.Connected(++connections, canonical())) }
                    ev.type == "message.start" || ev.type.startsWith("tool.") -> dispatch(SessionWatchEvent.TurnSeen(ev.sessionId))
                    ev.type in TURN_ENDS -> dispatch(SessionWatchEvent.TurnEnded(ev.sessionId))
                }
            }
        }
        scope.launch { serverRequests.collect { req -> req.params.string("session_id")?.let { dispatch(SessionWatchEvent.TurnSeen(it)) } } }
        // Checked again under the lock: a socket back up by then has (or will have) its own `gateway.ready`.
        scope.launch { connection.collect { if (it != ConnectionState.Connected) synchronized(lock) { if (connection.value != ConnectionState.Connected) dispatch(SessionWatchEvent.Lost) } } }
    }

    fun hold(live: String) = dispatch(SessionWatchEvent.Held(live))

    fun release(live: String) = dispatch(SessionWatchEvent.Released(live))

    fun signedOut() = dispatch(SessionWatchEvent.SignedOut)

    private fun dispatch(event: SessionWatchEvent) = synchronized(lock) {
        val step = SessionWatch.next(state, event)
        state = step.state
        step.effects.forEach { effect ->
            when (effect) {
                is SessionWatchEffect.Resume -> {
                    run?.cancel()
                    run = scope.launch { effect.ids.forEach { resume(it, effect.generation) } }
                }
                SessionWatchEffect.CancelRun -> run?.cancel().also { run = null }
                is SessionWatchEffect.Offer -> offer(effect.request)
                is SessionWatchEffect.ReportEnd -> reportEnd(Frame.Event(MESSAGE_COMPLETE, effect.id, null, JsonObject(emptyMap())))
            }
        }
    }

    /** One quiet resume; an id a chat took meanwhile is skipped. A drop or a timeout keeps the id for the next connection. */
    private suspend fun resume(id: String, generation: Long) {
        if (synchronized(lock) { id in state.held || id !in state.watched }) return
        val event = try {
            val snapshot = resumeQuiet(id)
            val sid = snapshot.string("session_id") ?: id
            val open = (snapshot["open_requests"] as? JsonArray).orEmpty().mapNotNull { entry ->
                val o = entry as? JsonObject ?: return@mapNotNull null
                val rid = o.string("id") ?: return@mapNotNull null
                val method = o.string("method") ?: return@mapNotNull null
                Frame.ServerRequest(rid, method, JsonObject(((o["params"] as? JsonObject).orEmpty()) + ("session_id" to JsonPrimitive(sid))))
            }
            val running = (snapshot["running"] as? JsonPrimitive)?.booleanOrNull == true
            val pending = (snapshot["pending"] as? JsonArray).orEmpty().isNotEmpty()
            SessionWatchEvent.Resumed(id, generation, sid, running || pending, open)
        } catch (c: CancellationException) {
            throw c
        } catch (e: RpcException) {
            SessionWatchEvent.Refused(id, generation)
        } catch (e: Exception) {
            logger("watch: resuming $id failed", e)
            return
        }
        dispatch(event)
    }

    private companion object {
        const val READY_EVENT = "gateway.ready"
        const val MESSAGE_COMPLETE = "message.complete"
        val TURN_ENDS = setOf(MESSAGE_COMPLETE, "error")

        fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
    }
}
