package app.tsukaima.ui.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import app.tsukaima.data.ServerRequestRouter
import app.tsukaima.data.gateway.ConnectionState
import app.tsukaima.data.gateway.Frame
import app.tsukaima.data.gateway.GatewaySession
import app.tsukaima.data.gateway.SessionResumed
import app.tsukaima.data.gateway.TranscriptMessage
import app.tsukaima.domain.chat.AgentStatus
import app.tsukaima.domain.chat.ChatItem
import app.tsukaima.domain.chat.ChatReducer
import app.tsukaima.domain.chat.ChatState
import app.tsukaima.domain.chat.turnLive

/**
 * Keeps a [ChatViewModel]'s transcript in sync with its live Hermes session: routes live events and server
 * requests to the reducer (only for the bound live id), binds resume results, and recovers after a socket loss.
 *
 * Must be driven from one thread ([scope] is the VM's single-threaded scope), so its fields need no lock.
 *
 * Reconnect: at most one run at a time. A loss cancels the run in flight, and a new run cancels any previous
 * one. Each run owns the buffer that holds live events while it resumes and replays; only the run whose buffer
 * is still current flushes it, so a stale run can neither steal nor drop a newer run's events.
 *
 * A resume that fails while the socket stays up is tried again within the same run ([RETRY_PAUSES_MS]): no
 * Connected will come to retry it, and on Hermes 1.0 a refusal before the server subscribed this socket
 * (`storage_unavailable` while a busy turn overtakes the attach, `runtime_draining`) would leave a chat that looks
 * usable but gets no events and has every send refused. The chat stays offline meanwhile.
 *
 * A turn that ends while the socket is down ends here only: its `message.complete` comes back through the resume
 * (replayed, or only as `running: false`), never through the gateway's live events that the notifications and the
 * widget hear. So a run that finds such a turn over passes its end on once ([ChatBackend.turnEndedWhileAway]).
 */
internal class ChatReconnector(
    private val session: GatewaySession,
    private val backend: ChatBackend,
    private val scope: CoroutineScope,
    private val routeStoredId: String?,
    private val flair: () -> String,
    private val state: MutableStateFlow<ChatUiState>,
    /**
     * Runs after the transcript was replaced by stored history (local-only items such as failed sends are gone),
     * with the items it replaced, whether the live session id changed, and the history rows it was rebuilt from.
     */
    private val onRebuilt: (before: List<ChatItem>, liveChanged: Boolean, rows: List<TranscriptMessage>) -> Unit = { _, _, _ -> },
    /** Runs just before the transcript is replaced by stored history ([onRebuilt] follows). */
    private val onRebuilding: () -> Unit = {},
) {
    private var job: Job? = null
    private var held: MutableList<Frame.Event>? = null
    private val recentRequests = ArrayDeque<Frame.ServerRequest>()

    /** Ids the latest resume snapshot listed as open (`open_requests` + `pending_approval`); null before one. */
    private var snapshotOpenIds: Set<String>? = null

    /** The latest bound resume snapshot's [SessionResumed.lastSequence] (Hermes 1.0); null on the old wire. */
    private var snapshotSeq: Long? = null

    /**
     * The live id whose turn was live ([turnLive]) when the socket dropped, until a run settles it or its end
     * arrives live; null otherwise. A later loss before then keeps it (the chat is Offline by then).
     */
    private var liveAtLoss: String? = null

    private val chat get() = state.value.chat
    private fun setChat(block: (ChatState) -> ChatState) = state.update { it.copy(chat = block(it.chat)) }

    fun onEvent(ev: Frame.Event) {
        // The live end reached every listener of the gateway's events: nothing to pass on for it.
        val lost = liveAtLoss
        if (lost != null && ev.type in TURN_ENDS && (ev.sessionId == lost || ev.sessionId == chat.liveSessionId)) liveAtLoss = null
        held?.add(ev) ?: applyEvent(ev)
    }

    fun onRequest(req: Frame.ServerRequest) {
        recentRequests.addLast(req)
        if (recentRequests.size > 32) recentRequests.removeFirst()
        adopt(req)
    }

    /**
     * After the first bind: requests that arrived (or were replayed) before the live id was known. The replay
     * may hold requests withdrawn since, so ids the container saw closed are skipped, and once a resume
     * snapshot exists so is every id it did not list as open.
     */
    fun adoptRecent() {
        val open = snapshotOpenIds
        recentRequests.toList()
            .filter { open == null || it.id in open }
            .forEach { adopt(it) }
    }

    fun onLost() {
        job?.cancel()
        job = null
        held = null
        if (chat.status != AgentStatus.Offline) liveAtLoss = chat.liveSessionId?.takeIf { chat.status.turnLive }
        setChat(ChatReducer::onConnectionLost)
    }

    /** A [reconnect] run is in flight: a new one would cancel it and drop the live events it holds. */
    val reconnecting: Boolean get() = job?.isActive == true

    fun reconnect() {
        job?.cancel()
        val buffer = mutableListOf<Frame.Event>()
        held = buffer
        job = scope.launch { run(buffer) }
    }

    private suspend fun run(buffer: MutableList<Frame.Event>, attempt: Int = 0) {
        try {
            val stored = chat.storedSessionId ?: return setChat(ChatReducer::onConnectionRestored)
            val previousLive = chat.liveSessionId
            val r = session.resume(stored)
            val sameLive = r.sessionId == previousLive
            val beforeBind = chat.items
            if (!sameLive) onRebuilding()
            bindResumed(r, rebuild = !sameLive)
            if (!sameLive) onRebuilt(beforeBind, true, r.messages)
            // A chat that saw no seq yet sends 0, not the NO_SEQ sentinel: the server reads a negative
            // `last_seen` as "evicted" and would report truncation, replacing an optimistic bubble with history.
            val replay = ChatSync.replay(session.eventsSince(r.sessionId, if (sameLive) maxOf(chat.lastSeq, 0) else 0))
            if (replay.truncated) {
                // The ring lost events we never saw: trust the stored history instead of a replay with holes. A
                // pending Stop stays only while the session still runs: a lost turn end will never clear it. The
                // watermark is the snapshot's own (Hermes 1.0), not the later stream head the replay reports: the
                // live events held meanwhile past the snapshot must still apply. The running turn's admission is
                // forgotten: the turn may have ended and another started among the lost events.
                val beforeTruncated = chat.items
                onRebuilding()
                setChat {
                    it.copy(
                        items = ChatReducer.rebuild(ChatSync.transcript(r), it.items),
                        lastSeq = r.lastSequence ?: replay.latestSeq ?: it.lastSeq,
                        stopRequested = it.stopRequested && r.running,
                        turnAdmission = null,
                    )
                }
                onRebuilt(beforeTruncated, !sameLive, r.messages)
            } else {
                replay.events.forEach(::applyEvent)
            }
            adoptOpen(r.openRequests + replay.openRequests, r.pendingApproval)
            adoptConnection(r.pendingConnection)
            reportTurnEnd(if (replay.truncated) emptyList() else replay.events)
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            // Dropped again: stay offline, the next Connected retries.
            if (backend.connection.value != ConnectionState.Connected) return
            // Still connected: resume again after a pause, still holding live events (a loss or a newer run cancels
            // the pause). The inner run flushes the buffer. Out of retries, show the chat as usable and say why.
            val pause = RETRY_PAUSES_MS.getOrNull(attempt)
            if (pause != null) {
                delay(pause)
                return run(buffer, attempt + 1)
            }
            setChat(ChatReducer::onConnectionRestored)
            backend.toast("Couldn’t resume the chat: ${e.message ?: "gateway error"}")
        } finally {
            if (held === buffer) {
                // This run is over: clear it first, so a reclaim or replay gap among the held events starts the next
                // one ([applyEvent] skips them while a run is active). After such a start the rest wait in its buffer.
                job = null
                held = null
                buffer.forEach(::onEvent)
            }
        }
    }

    /**
     * At the end of a run that bound its resume: a turn live at the loss whose end did not arrive live is over once
     * the chat no longer shows it live (a replayed end applied, or the snapshot said `running: false`). Its end goes
     * to [ChatBackend.turnEndedWhileAway]: the last replayed `message.complete` or `error` ([replayed], with its text
     * and status), else a `message.complete` without a payload for the live id of the loss. Once per loss: a turn
     * still running goes on to end live.
     */
    private fun reportTurnEnd(replayed: List<Frame.Event>) {
        val live = liveAtLoss ?: return
        liveAtLoss = null
        if (chat.status.turnLive) return
        val end = replayed.lastOrNull { it.type in TURN_ENDS } ?: Frame.Event(MESSAGE_COMPLETE, live, null, JsonObject(emptyMap()))
        try {
            backend.turnEndedWhileAway(end)
        } catch (_: RuntimeException) {
            // Best effort, like a toast: a backend without the app-wide listeners must not fail the resume, which
            // would then run again.
        }
    }

    /**
     * Binds a resume result; [rebuild] replaces the transcript with its history plus, while a turn runs, the reply
     * it has streamed so far ([ChatSync.transcript]); rows keep their ids and the rows history never holds (side
     * notes, subagent rows, notices, the todo checklist) their places ([ChatReducer.rebuild]); live deltas then append to that
     * bubble. The result's `todo_state` then seeds (or replaces) the checklist.
     *
     * Hermes 1.0 names the seq its snapshot covers ([SessionResumed.lastSequence]). A rebuilt transcript is that
     * snapshot, so the watermark becomes exactly that seq. A kept transcript keeps its watermark (the replay that
     * follows continues from it) unless the snapshot is behind it: the session's stream restarted, and a stale
     * higher watermark would drop every new event.
     */
    fun bindResumed(r: SessionResumed, rebuild: Boolean) {
        snapshotSeq = r.lastSequence
        setChat { c ->
            val bound = ChatReducer.onSessionBound(c, r.sessionId, r.storedSessionId ?: routeStoredId)
            val rebuilt = if (rebuild) bound.copy(items = ChatReducer.rebuild(ChatSync.transcript(r), c.items)) else bound
            val fence = r.lastSequence
            val items = when {
                fence == null -> rebuilt
                rebuild -> rebuilt.copy(lastSeq = fence)
                else -> rebuilt.copy(lastSeq = minOf(rebuilt.lastSeq, fence))
            }
            val withTodos = ChatReducer.onTodoState(items, r.todoState)
            val withInfo = ChatReducer.onSessionInfo(withTodos, r.info).copy(resumeProgress = null)
            if (r.running) withInfo.copy(status = AgentStatus.Thinking(flair())) else ChatReducer.onConnectionRestored(withInfo)
        }
    }

    /**
     * The server may re-attach a live session that already streamed events (another client, or this chat
     * reopened within the server's grace window). Its history covers them, so start the watermark at the
     * ring's latest seq: a later reconnect to the same live id then replays only what this screen missed.
     *
     * Not on Hermes 1.0: [bindResumed] already set the watermark to the snapshot's own seq, and the ring's head is
     * later than that, so raising it would drop the live events published after the snapshot (a turn's end among them).
     */
    suspend fun syncWatermark(live: String) {
        if (snapshotSeq != null) return
        try {
            val latest = ChatSync.replay(session.eventsSince(live, Long.MAX_VALUE)).latestSeq ?: return
            setChat { if (it.liveSessionId == live && latest > it.lastSeq) it.copy(lastSeq = latest) else it }
        } catch (c: CancellationException) {
            throw c
        } catch (_: Exception) {
            // Best effort: without it a same-live reconnect may replay already-shown turns.
        }
    }

    /**
     * Adopts a server snapshot of still-open requests. The snapshot is authoritative: an answer this screen
     * sent may have been lost with the socket, so a listed request is shown (and answerable) again.
     */
    fun adoptOpen(entries: List<JsonObject>, pending: JsonObject?) {
        val live = chat.liveSessionId ?: return
        val open = entries.mapNotNull { ChatSync.openRequest(it, live) }
        val pendingReq = pending?.let { ChatSync.pendingApproval(it, live) }
        snapshotOpenIds = (open + listOfNotNull(pendingReq)).map { it.id }.toSet()
        open.forEach(::reopen)
        if (pending != null && pendingReq != null) {
            val rid = (pending["request_id"] as? JsonPrimitive)?.contentOrNull
            val shown = chat.items.any { it is ChatItem.Approval && !it.answered && rid != null && it.requestId == rid }
            if (!shown) reopen(pendingReq)
        }
    }

    /**
     * Restores the card of the resume snapshot's open connection operation (`pending_connection`): a rebuilt
     * transcript never holds it, and the replay may not reach back to its `connection.request`.
     */
    fun adoptConnection(pending: JsonObject?) {
        if (pending == null || chat.liveSessionId == null) return
        setChat { ChatReducer.onConnectionRequest(it, pending) }
    }

    private fun reopen(req: Frame.ServerRequest) {
        if (req.method !in ADOPTED) return
        backend.answeredRequestIds.remove(req.id)
        state.update { s ->
            s.copy(chat = s.chat.copy(items = s.chat.items.filterNot { it.id == req.id }), decisions = s.decisions - req.id)
        }
        adopt(req, snapshot = true)
    }

    private fun applyEvent(ev: Frame.Event) {
        val live = chat.liveSessionId
        if (live == null) {
            // A deferred resume reports its history load before the resume binds the live id.
            if (ev.type == RESUME_PROGRESS && state.value.loading) setChat { ChatReducer.reduce(it, ev, WallClock.now(), flair) }
            return
        }
        if (ev.type == RECLAIMED) {
            // The server dropped this live session (idle timeout, eviction): resume now, into a new one, instead of
            // letting the next send fail on a session that is gone.
            val gone = (ev.payload["session_id"] as? JsonPrimitive)?.contentOrNull
            if (gone == live && job?.isActive != true && chat.status != AgentStatus.Offline) reconnect()
            return
        }
        if (ev.type == REPLAY_GAP) {
            // The gateway ended this socket's subscription (it fell too far behind) while the socket stays up: no
            // reconnect would come, so resume now, which subscribes again and rebuilds from the snapshot.
            if (ev.sessionId == live && job?.isActive != true && chat.status != AgentStatus.Offline) reconnect()
            return
        }
        if (ev.sessionId.isNotEmpty() && ev.sessionId != live) return
        // While a fallback serves the session the snapshot names the fallback model, not the session's.
        if (ev.type == "session.info" && !chat.fallback) {
            val model = (ev.payload["model"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
            val provider = (ev.payload["provider"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
            state.update { it.copy(model = model ?: it.model, provider = provider ?: it.provider) }
        }
        val before = chat
        setChat { ChatReducer.reduce(it, ev, WallClock.now(), flair) }
        // A notice is shown once: a replayed one (at or below the watermark) left the state untouched.
        val fresh = ev.seq == null || chat.lastSeq != before.lastSeq
        if (ev.type == NOTIFICATION && fresh) {
            (ev.payload["text"] as? JsonPrimitive)?.contentOrNull?.let(ChatSync::toastLine)?.takeIf { it.isNotEmpty() }?.let(backend::toast)
        }
        if (ev.type == SESSION_UPDATED && fresh) onDeferredModel(ev.payload)
    }

    /**
     * Hermes 1.0 settles a model pick deferred mid-turn (shown as "Model switches when this turn ends", and already
     * saved as the default for new chats) at the next turn boundary, with a `session.updated {operation: model}`:
     *
     * - `refused` (`reason`, `target_model`, the committed `model` and `provider`): the pick never applied. The
     *   committed model is painted back and the reason toasted;
     * - `confirmation_required` (`confirm_message`, the pick as `payload`, `committed_model` and `committed_provider`):
     *   a selection guard (cost, data policy, large context) flagged the target and nothing was written. The committed
     *   model is painted back the same way and the pick opens [ChatDialog.ModelConfirm]: confirming resends it with
     *   `confirm_expensive_model` (the wire adds the token this exchange minted), which saves it again; dismissing
     *   leaves the committed model shown.
     *
     * Either way the saved default goes back to the committed model, but only while it still names the pick that did
     * not apply: a model saved since stays. A committed model the server does not name leaves the screen's alone.
     */
    private fun onDeferredModel(p: JsonObject) {
        fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
        if (p.str("operation") != "model") return
        val status = p.str("status")
        val (committed, committedProvider) = when (status) {
            "refused" -> p.str("model") to p.str("provider")
            "confirmation_required" -> p.str("committed_model") to p.str("committed_provider")
            else -> return
        }
        val pick = p["payload"] as? JsonObject
        // The pick as sent (what was saved), before the resolved name the server may report as the target.
        val target = pick?.str("model") ?: p.str("target_model")
        val targetProvider = pick?.str("provider") ?: p.str("target_provider")
        val ask = if (status == "confirmation_required" && target != null && targetProvider != null) {
            PendingModel(targetProvider, target, p.str("confirm_message")?.trim()?.ifEmpty { null } ?: "Switch to $target?")
        } else {
            null
        }
        state.update {
            val painted = if (committed == null) it else it.copy(model = committed, provider = committedProvider ?: it.provider, chat = it.chat.copy(model = committed))
            if (ask == null) painted else painted.copy(dialog = ChatDialog.ModelConfirm, pendingModel = ask, menu = null)
        }
        if (target != null) {
            scope.launch {
                backend.updateSettings { s ->
                    if (s.model != target) s else s.copy(model = committed, modelProvider = committed?.let { committedProvider })
                }
            }
        }
        when {
            status == "refused" -> backend.toast("Couldn’t switch to ${target ?: "the model"}: ${p.str("reason")?.replace('_', ' ') ?: "refused"}")
            ask == null -> backend.toast(p.str("confirm_message") ?: "Switching to ${target ?: "the model"} needs a confirmation")
        }
    }

    /**
     * Approvals, questions and masked prompts for this live session that nobody has answered yet; replays of answered ones are skipped, and
     * so are withdrawn ones unless a resume [snapshot] (authoritative) lists them as open again.
     */
    private fun adopt(req: Frame.ServerRequest, snapshot: Boolean = false) {
        if (req.method !in ADOPTED || req.id in backend.answeredRequestIds) return
        if (!snapshot && backend.closedRequestIds.contains(req.id)) return
        val live = chat.liveSessionId ?: return
        if ((req.params["session_id"] as? JsonPrimitive)?.contentOrNull != live) return
        setChat { ChatReducer.reduce(it, req, WallClock.now(), flair) }
    }

    internal companion object {
        /**
         * Pauses before each further resume while the socket stays up; then the run gives up (about 30 s in all). A
         * stored chat's first open that keeps a saved transcript on screen retries the same way (ChatViewModel.open).
         */
        val RETRY_PAUSES_MS = longArrayOf(1_000, 2_000, 4_000, 8_000, 16_000)

        const val RESUME_PROGRESS = "session.resume_progress"

        /** `session.reclaimed {session_id, stored_session_id, reason}`: a broadcast; `session_id` is the live id that is gone. */
        const val RECLAIMED = "session.reclaimed"

        /** Hermes 1.0 `session.replay_gap {replay_epoch, latest_seq}` for one session: its subscription on this socket is over. */
        const val REPLAY_GAP = "session.replay_gap"

        /** `notification.show {text, level, kind, key}`: an out-of-band notice (model switch dropped, slow start). */
        const val NOTIFICATION = "notification.show"

        /** `session.updated {operation, status, …}`: a mutation of the session; a deferred model pick's outcome among them. */
        const val SESSION_UPDATED = "session.updated"

        const val MESSAGE_COMPLETE = "message.complete"

        /** Events that end a turn, for the notifications and the widget alike. */
        val TURN_ENDS = setOf(MESSAGE_COMPLETE, "error")

        /** Server requests a chat shows and answers. */
        val ADOPTED = setOf("approval", "clarify") + ServerRequestRouter.SECRET_METHODS
    }
}
