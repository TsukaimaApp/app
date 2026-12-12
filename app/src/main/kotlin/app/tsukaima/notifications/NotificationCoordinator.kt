package app.tsukaima.notifications

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import app.tsukaima.data.RecentIds
import app.tsukaima.data.api.CronJobDto
import app.tsukaima.data.gateway.Frame
import app.tsukaima.data.prefs.NotificationPrefs
import app.tsukaima.domain.chat.AgentStatus
import app.tsukaima.domain.chat.ConnectionAnswers
import app.tsukaima.ui.chat.components.CommandText

/** What to do with the notification shade. */
sealed interface NotificationCommand {
    data class Post(val spec: NotificationSpec) : NotificationCommand
    data class Cancel(val id: Int) : NotificationCommand
}

/**
 * The decisions behind every notification, free of Android and coroutines. Inputs are fed by
 * [NotificationHub]; each method returns what to post or cancel. All methods are synchronized.
 *
 * - Approvals, questions (`clarify`) and masked prompts (`sudo`, `secret`, `vault.unlock_prompt`; the last two
 *   kinds have no inline answers): notified at most once per id ([RecentIds] of 64), never when already in [answered] or [closed],
 *   and in the foreground only when the chat on screen is not the session that asked (that chat shows it).
 *   `request.cancel` / `approval.cancelled` cancel the notification. The notification carries the stored
 *   session id ([storedFor], else learned from `session.title`) so a tap opens the chat that asked.
 * - Connection operations (`connection.request`): "Hermes needs your attention", once per op id, on the same terms
 *   as approvals; cancelled by the `connection.update` that settles it.
 * - Task done: `message.complete` in the background, titled by the last title for that session (`session.title`;
 *   on Hermes 1.0 `session.info` / `session.updated`).
 * - Turn failed: a `message.complete` with `status: "error"`, or the gateway's `error` / older `turn.error` event for a
 *   session, in the background: "Hermes couldn't finish" and the reason ([failedTurn]), titled and switched (Replies)
 *   like task done, under the same per-session id, so the session's next notification replaces it.
 * - Gateway: posted on the transition to Stopped/Offline only (and only in the background), cancelled when
 *   the gateway is back. The transition is tracked in the foreground too, so returning to a known-down
 *   gateway does not alert.
 * - Cron: a job whose `last_status` turns into a failure since the previous poll. The first poll after
 *   [resetCron] only seeds.
 * - Pairing: each pending request notified once in the background; cancelled when it leaves the list.
 *
 * [prefs] (Settings → Notifications) is read per decision: a kind switched off is never posted, but its
 * bookkeeping (transitions, snapshots, cancellations) carries on, so switching it back on does not replay old news.
 *
 * State machine: NotificationCoordinator (docs/state-machines.md#notificationcoordinator)
 *
 * A decision table with per-kind bookkeeping, not one machine: the list above stands for the other kinds. Only the
 * gateway-down tracking ([onGatewayStatus], state `gatewayDown`: Up, or Down(Stopped | Offline)) is tabulated.
 * The event is the polled status; "posts" means in the background with Alerts on, otherwise nothing is posted:
 *
 *     Up --Stopped | Offline--> Down(that) [Post gateway alert]
 *     Down(a) --the other of Stopped | Offline--> Down(that) [Post gateway alert]
 *     Down(a) --a again--> Down(a)
 *     Down(a) --anything else (null, Idle, a turn)--> Up [Cancel GATEWAY_ID]
 *     Up --anything else--> Up
 *     Refused: none; every poll is recorded, in the foreground too, so returning to a known-down gateway is quiet.
 *     Threading: [onGatewayStatus] is @Synchronized on the coordinator, like the rest of its bookkeeping.
 */
class NotificationCoordinator(
    private val answered: Set<String>,
    capacity: Int = 64,
    private val storedFor: (String) -> String? = { null },
    /**
     * Requests the server withdrew (`request.cancel` / `approval.cancelled`), recorded in the foreground too:
     * the server-request replay still holds them, and they must never be notified later. Shared with chat.
     */
    private val closedIds: RecentIds = RecentIds(capacity),
    private val prefs: () -> NotificationPrefs = { NotificationPrefs() },
) {
    private val notified = RecentIds(capacity)

    /** Stored session id by live id, from `session.title` events (their payload names the stored id). */
    private val storedByLive = bounded<String>(capacity)

    /** Server-request id by the approval's `request_id`, for `approval.cancelled` (which names the latter). */
    private val srqByRequestId = bounded<String>(capacity)
    private val titles = bounded<String>(capacity)

    /** Approval notifications currently posted, by srq id: for re-posting and for clearing dead buttons. */
    private val postedApprovals = bounded<NotificationSpec>(capacity)

    private var gatewayDown: AgentStatus? = null
    private var cronSnapshot: Map<String, CronJobDto>? = null
    private val postedPairing = mutableSetOf<String>()

    /**
     * [visibleSession] is the live id of the chat on screen, if any: in the foreground only its own approvals
     * are left to it, so one for another session (or with no chat open) is still notified.
     */
    @Synchronized
    fun onServerRequest(req: Frame.ServerRequest, foreground: Boolean, visibleSession: String? = null): NotificationSpec? {
        val clarify = ApprovalNotifier.isClarify(req)
        val secret = ApprovalNotifier.isSecret(req)
        if (!clarify && !secret && !ApprovalNotifier.isApproval(req)) return null
        // Recorded even when suppressed, so a foreground `approval.cancelled` can close it.
        req.params.str("request_id")?.let { srqByRequestId[it] = req.id }
        val live = req.params.str("session_id")
        val shownInChat = foreground && visibleSession != null && live == visibleSession
        if (shownInChat || req.id in answered || closedIds.contains(req.id) || !prefs().approvals) return null
        if (!notified.add(req.id)) return null
        val stored = live?.let { storedFor(it) ?: storedByLive[it] }
        if (clarify) return ApprovalNotifier.forClarify(req, stored)
        if (secret) return ApprovalNotifier.forSecret(req, stored)
        return ApprovalNotifier.forApproval(req, stored).also { postedApprovals[req.id] = it }
    }

    /**
     * The app just went to the background with the connection kept: run the server-request replay through
     * [onServerRequest], so approvals that arrived (and were suppressed) in the foreground are notified now.
     * Answered and already-notified ids are filtered there.
     */
    fun onBackground(replay: List<Frame.ServerRequest>): List<NotificationSpec> =
        replay.mapNotNull { onServerRequest(it, foreground = false) }

    /** The background work Hermes last reported finished, by live session id, until that session's next reply. */
    private val backgroundDone = bounded<String>(32)

    /** The posted approval for [srqId], to re-post when an answer from its button was not sent. */
    @Synchronized
    fun approvalSpec(srqId: String): NotificationSpec? = postedApprovals[srqId]

    /**
     * The background connection ended: approval buttons can no longer work, so cancel them. They are
     * forgotten too, so the next hand-off can notify the still-open ones again.
     */
    @Synchronized
    fun onConnectionEnded(): List<NotificationCommand.Cancel> {
        val ids = postedApprovals.keys.toList()
        postedApprovals.clear()
        ids.forEach(notified::remove)
        return ids.map { NotificationCommand.Cancel(ApprovalNotifier.approvalId(it)) }
    }

    /** An approval was answered somewhere (chat or a notification): its notification goes. */
    fun onAnswered(srqId: String): NotificationCommand.Cancel =
        NotificationCommand.Cancel(ApprovalNotifier.approvalId(srqId))

    /** [visibleSession] as for [onServerRequest]: the chat on screen shows its own connection card. */
    @Synchronized
    fun onEvent(ev: Frame.Event, foreground: Boolean, visibleSession: String? = null): List<NotificationCommand> = when (ev.type) {
        "session.title" -> {
            ev.payload.str("title")?.let { titles[ev.sessionId] = it }
            ev.payload.str("session_id")?.takeIf { ev.sessionId.isNotEmpty() }?.let { storedByLive[ev.sessionId] = it }
            emptyList()
        }
        // Hermes 1.0 sends no `session.title`: the auto-title rides `session.info`, a rename `session.updated`. A
        // receipt naming another session (its `session_id`) is not this one's title. A blank or null title is skipped.
        "session.info", "session.updated" -> {
            val named = ev.payload.str("session_id")
            if (named == null || named == ev.sessionId) ev.payload.str("title")?.let { titles[ev.sessionId] = it }
            emptyList()
        }
        // "Background Process Finished: npm run build", "Subagent Task Completed: …": Hermes then starts a turn by
        // itself, and that turn's notification says what finished instead of the plain "finished the task".
        "status.update" -> {
            val text = ev.payload.str("text")
            if (ev.payload.str("kind") == "process" && text != null && !text.startsWith(RESUMING)) backgroundDone[ev.sessionId] = text
            emptyList()
        }
        "message.complete" -> {
            val done = backgroundDone.remove(ev.sessionId)
            when {
                foreground || !prefs().replies -> emptyList()
                ev.payload.str("status") == "error" -> listOf(NotificationCommand.Post(failedTurn(ev)))
                else -> listOf(NotificationCommand.Post(ApprovalNotifier.forTaskDone(titles[ev.sessionId], ev.sessionId, done)))
            }
        }
        // A turn that ended in an exception (or was refused) before its `message.complete` could be sent. One with no
        // session is not a turn of any chat.
        "error", "turn.error" ->
            if (foreground || ev.sessionId.isEmpty() || !prefs().replies) emptyList() else listOf(NotificationCommand.Post(failedTurn(ev)))
        "connection.request" -> listOfNotNull(onConnectionRequest(ev, foreground, visibleSession))
        "connection.update" -> if ((ev.payload["settled"] as? JsonPrimitive)?.booleanOrNull == true) {
            listOfNotNull(ev.payload.str("op_id")?.let { NotificationCommand.Cancel(ApprovalNotifier.connectionId(it)) })
        } else {
            emptyList()
        }
        "request.cancel" -> listOfNotNull(ev.payload.str("id")?.let(::close))
        "approval.cancelled" -> (ev.payload["request_ids"] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            .mapNotNull { srqByRequestId.remove(it) }
            .map(::close)
        else -> emptyList()
    }

    /**
     * "Hermes couldn't finish" for a failed turn of [ev]'s session, on the task-done channel and id, titled like task
     * done. The reason is the first line of the payload's `error` (or `message`), else Hermes 1.0's `failure_reason` or
     * `error_surface.code` with spaces (as the chat shows it); never the reply text, which may be half a reply.
     */
    private fun failedTurn(ev: Frame.Event): NotificationSpec {
        val p = ev.payload
        val code = (p.str("failure_reason") ?: (p["error_surface"] as? JsonObject)?.str("code"))?.replace('_', ' ')
        val reason = (p.str("error") ?: p.str("message") ?: code)
            ?.let { CommandText.reveal(it).text.lineSequence().firstOrNull(String::isNotBlank)?.trim() }
            ?.let { if (it.length <= REASON_MAX) it else it.take(REASON_MAX - 1).dropLastWhile(Char::isHighSurrogate) + "…" }
        return NotificationSpec(
            Channels.AGENT,
            ApprovalNotifier.taskId(ev.sessionId),
            titles[ev.sessionId] ?: COULDNT_FINISH,
            reason?.let { "$COULDNT_FINISH: $it" } ?: COULDNT_FINISH,
        )
    }

    /** A connection operation waits for the user: notified once per op id, like an approval (same switch). */
    private fun onConnectionRequest(ev: Frame.Event, foreground: Boolean, visibleSession: String?): NotificationCommand? {
        val opId = ev.payload.str("op_id") ?: return null
        val shownInChat = foreground && visibleSession != null && ev.sessionId == visibleSession
        if (shownInChat || !prefs().approvals || !notified.add("conn:$opId")) return null
        val labels = ConnectionAnswers.targets(ev.payload["targets"] as? JsonArray).map { it.label }
        val stored = ev.sessionId.takeIf { it.isNotEmpty() }?.let { storedFor(it) ?: storedByLive[it] }
        return NotificationCommand.Post(ApprovalNotifier.forConnection(opId, labels, stored))
    }

    /** The server withdrew [srqId]: never notify it again, and cancel it if it is showing. */
    private fun close(srqId: String): NotificationCommand.Cancel {
        closedIds.add(srqId)
        postedApprovals.remove(srqId)
        return onAnswered(srqId)
    }

    /** [status] is [app.tsukaima.data.gatewayStatus] of the latest poll. */
    @Synchronized
    fun onGatewayStatus(status: AgentStatus?, foreground: Boolean): NotificationCommand? {
        val down = status.takeIf { it == AgentStatus.Stopped || it == AgentStatus.Offline }
        val prev = gatewayDown
        gatewayDown = down
        return when {
            down != null && down != prev ->
                if (foreground || !prefs().alerts) null else ApprovalNotifier.forGateway(down)?.let { NotificationCommand.Post(it) }
            down == null && prev != null -> NotificationCommand.Cancel(ApprovalNotifier.GATEWAY_ID)
            else -> null
        }
    }

    /** Forgets the cron snapshot, so the next [onCronJobs] only seeds. */
    @Synchronized
    fun resetCron() {
        cronSnapshot = null
    }

    /** Sign-out: nothing of the old sign-in may be notified, or bind the next one's live ids. */
    @Synchronized
    fun reset() {
        cronSnapshot = null
        notified.clear()
        closedIds.clear()
        storedByLive.clear()
    }

    @Synchronized
    fun onCronJobs(jobs: List<CronJobDto>): List<NotificationSpec> {
        val prev = cronSnapshot
        cronSnapshot = jobs.associateBy { it.id }
        if (prev == null || !prefs().alerts) return emptyList()
        return jobs.filter { job ->
            if (!isFailure(job.lastStatus)) return@filter false
            val before = prev[job.id] ?: return@filter true // new since the last poll, already failed
            !isFailure(before.lastStatus) || before.lastRunAt != job.lastRunAt
        }.map { ApprovalNotifier.forCronFailed(it.name?.takeIf(String::isNotBlank) ?: it.id, it.id) }
    }

    @Synchronized
    fun onPairing(pending: List<JsonObject>, foreground: Boolean): List<NotificationCommand> {
        val specs = pending.mapNotNull { ApprovalNotifier.forPairing(it) }
        val current = specs.map { it.id.toString() }.toSet()
        val gone = postedPairing.filter { it !in current }
        postedPairing.removeAll(gone.toSet())
        val out = gone.map { NotificationCommand.Cancel(it.toInt()) }.toMutableList<NotificationCommand>()
        if (foreground || !prefs().pairing) return out
        for (spec in specs) {
            if (spec.actions.isEmpty()) continue // no request id: nothing actionable to offer
            if (notified.add("pairing:${spec.id}")) {
                postedPairing += spec.id.toString()
                out += NotificationCommand.Post(spec)
            }
        }
        return out
    }

    private fun isFailure(status: String?) = status?.lowercase() in FAILURE

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private companion object {
        /** The one `process` status line that reports no finished work (`session_auto_continue.py`). */
        const val RESUMING = "Resuming"

        const val COULDNT_FINISH = "Hermes couldn't finish"

        /** A failure reason is cut to this many characters (with the "…") in a notification. */
        const val REASON_MAX = 120

        /** `last_status` values of a failed run (Hermes `cron/jobs.py` `_record_run_outcome`; `ok` is success). */
        val FAILURE = setOf("error", "failed", "failure", "delivery_failed", "blocked_config", "timeout")

        fun <V> bounded(capacity: Int): MutableMap<String, V> = object : LinkedHashMap<String, V>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, V>?) = size > capacity
        }
    }
}
