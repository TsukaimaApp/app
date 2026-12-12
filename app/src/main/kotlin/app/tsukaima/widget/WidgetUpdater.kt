package app.tsukaima.widget

import android.content.Context
import app.tsukaima.data.gateway.ConnectionState
import app.tsukaima.data.gateway.Frame
import app.tsukaima.data.prefs.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Keeps the widget's [state] from what the app already hears from Hermes (the gateway's events and requests of the
 * chats it has open, and the connection's state) and redraws the widget when it changes. It asks Hermes nothing.
 * The widget is only as fresh as the app's connection: once Android stops the app it shows what was last known.
 */
class WidgetUpdater(
    private val context: Context,
    private val scope: CoroutineScope,
    private val events: Flow<Frame.Event>,
    private val requests: Flow<Frame.ServerRequest>,
    private val connection: StateFlow<ConnectionState>,
    private val settings: StateFlow<Settings?>,
) {
    private val _state = MutableStateFlow(WidgetState())
    val state: StateFlow<WidgetState> = _state.asStateFlow()
    private val titles = LinkedHashMap<String, String>()

    /** Approval ids already shown (the latest [SEEN]), so a re-sent one is not shown again until it is closed. */
    private val approvals = LinkedHashSet<String>()

    /** Approvals still waiting for an answer, by server-request id, oldest first: closed one by one. */
    private val pending = LinkedHashMap<String, Pending>()

    /** One waiting approval: its chat, its `request_id` (what `approval.cancelled` names) and what the widget shows. */
    private class Pending(val session: String?, val requestId: String?, val title: String?, val command: String?)

    /**
     * Guards [titles], [approvals] and [pending]: the collectors run on different [scope] workers, and [closeApproval]
     * runs on whichever thread answered. Held only around the collections, never across `_state.update` or a render.
     */
    private val lock = Any()

    @OptIn(FlowPreview::class)
    fun start() {
        // A reconnect: a turn that ended while the socket was down sent no end, so Working is not trusted past it.
        scope.launch {
            var was: ConnectionState? = null
            connection.collect { c ->
                val reconnected = c == ConnectionState.Connected && was != ConnectionState.Connected
                was = c
                val waiting = reconnected && synchronized(lock) { pending.isNotEmpty() }
                _state.update { s ->
                    s.copy(connected = c == ConnectionState.Connected).let { if (reconnected) WidgetState.onReconnected(it, waiting) else it }
                }
            }
        }
        scope.launch {
            events.collect { ev ->
                when (ev.type) {
                    // Hermes 1.0 sends no `session.title`: the auto-title rides `session.info`, a rename
                    // `session.updated`, unless that receipt names another session.
                    "session.title", "session.info", "session.updated" -> (ev.payload["title"] as? JsonPrimitive)?.contentOrNull
                        ?.takeIf { it.isNotBlank() && ownTitle(ev) }?.let { title ->
                        synchronized(lock) {
                            // A repeat (session.info comes often) replaces its own entry and evicts nothing.
                            if (ev.sessionId !in titles && titles.size >= KEPT) titles.remove(titles.keys.first())
                            titles[ev.sessionId] = title
                        }
                    }
                    "request.cancel" -> (ev.payload["id"] as? JsonPrimitive)?.contentOrNull?.let { close(listOf(it)) }
                    "approval.cancelled" -> {
                        val named = (ev.payload["request_ids"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                        close(synchronized(lock) { pending.filterValues { it.requestId != null && it.requestId in named }.keys.toList() })
                    }
                    // The turn ended: its approvals were settled one way or another. Their ids stay seen.
                    "message.complete", "error" -> synchronized(lock) { pending.values.removeAll { it.session == ev.sessionId } }
                }
                _state.update { WidgetState.onEvent(it, ev, titles) }
            }
        }
        scope.launch {
            requests.collect { req ->
                if (req.method != "approval") return@collect
                val session = (req.params["session_id"] as? JsonPrimitive)?.contentOrNull
                val command = (req.params["command"] as? JsonPrimitive)?.contentOrNull
                val requestId = (req.params["request_id"] as? JsonPrimitive)?.contentOrNull
                val title = synchronized(lock) {
                    if (!approvals.add(req.id)) return@collect
                    if (approvals.size > SEEN) approvals.remove(approvals.first())
                    titles[session].also { pending[req.id] = Pending(session, requestId, it, command) }
                }
                _state.update { WidgetState.onApproval(it, title, command) }
            }
        }
        // Redrawn at most a few times a second: a streaming turn changes nothing the widget shows.
        scope.launch {
            combine(_state, settings.map { it?.appLock == true }.distinctUntilChanged()) { s, private -> s to private }
                .distinctUntilChanged()
                .debounce(REDRAW_MS)
                .collect { (s, private) -> StatusWidget.render(context, s, private) }
        }
    }

    /** Approval [srqId] was answered here (from any surface). */
    fun closeApproval(srqId: String) = close(listOf(srqId))

    /**
     * Approvals [ids] were answered or withdrawn: only they close, and each may be shown again if re-sent. One still
     * waiting takes the widget back; with none left it goes on to Working. Ids of no waiting approval change nothing.
     */
    private fun close(ids: List<String>) {
        val left = synchronized(lock) {
            ids.forEach { approvals.remove(it) }
            if (ids.count { pending.remove(it) != null } == 0) return
            pending.values.lastOrNull()
        }
        _state.update {
            if (left != null && it.status == WidgetStatus.Approval) WidgetState.onApproval(it, left.title, left.command)
            else WidgetState.onApprovalClosed(it)
        }
    }

    /** False for a 1.0 receipt whose `session_id` names another session than [Frame.Event.sessionId]. */
    private fun ownTitle(ev: Frame.Event): Boolean {
        if (ev.type == "session.title") return true
        val named = (ev.payload["session_id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        return named == null || named == ev.sessionId
    }

    private companion object {
        const val KEPT = 32
        const val SEEN = 64
        const val REDRAW_MS = 300L
    }
}
