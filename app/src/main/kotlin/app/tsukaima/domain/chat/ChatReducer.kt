package app.tsukaima.domain.chat

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import app.tsukaima.data.gateway.Frame
import app.tsukaima.data.gateway.TranscriptMessage

/**
 * A user message that started a turn on the server: neither waiting in the queue ([ChatItem.UserMessage.queued]) nor
 * failed ("Not sent"), and not a steer. The one test of where a turn starts: the reducer's turn end, serving-model
 * label and history matching, and [TranscriptRows.build]'s current turn all read it, so a failed echo below a turn
 * never starts one (sm-b52). Declared here because [ChatItem] lives in ChatState.kt.
 */
fun ChatItem.startsTurn(): Boolean = this is ChatItem.UserMessage && !queued && !failed && !steer

/**
 * Pure fold of gateway frames and local UI actions into [ChatState].
 *
 * The only impurity is the thinking flair, injected as `flair` so tests are deterministic.
 *
 * State machine: ChatReducer (docs/state-machines.md#chatreducer)
 *
 *     Form: reducer, `(ChatState, input) -> ChatState`; effects are left to the caller, and it is not migrated to
 *       `Step`. It has no transition table of its own: the parts that are machines are tabulated where they live.
 *     Status: [AgentStatus], with `running`, `awaitsUser` and `turnLive` declared once in AgentStatus.kt.
 *     Fallback mark: [ModelFallback]; [ChatState.fallback] is written only through [withFallback].
 *     Turn start: [startsTurn].
 *     Threading: pure; the holder (`ChatViewModel` and its helpers) applies it inside one `MutableStateFlow.update`
 *       on the main thread.
 */
object ChatReducer {
    private const val APPROVAL = "approval"
    private const val CLARIFY = "clarify"
    private const val SUBAGENT_PREFIX = "subagent."
    /** The tool whose `args.image_url` the tool row shows ([ChatItem.ToolCall.imageUrl]). */
    private const val VISION_TOOL = "vision_analyze"

    /** Terminal `subagent.complete` statuses that mean the child did not finish its goal. */
    private val SUBAGENT_FAILED = setOf("failed", "error", "timeout", "interrupted")

    /** History `display_kind` of a user row sent into a running turn. */
    private const val STEER_KIND = "steer"

    /** `prompt.submit` status of a send held until the live turn ends. */
    private const val QUEUED = "queued"

    /** Hermes cuts a `reasoning.available` text to this many characters. */
    private const val REASONING_PREVIEW = 500
    private const val ELLIPSIS = "…"

    /** Events that end a turn ([afterTurnEnd]). */
    private val TURN_ENDS = setOf("message.complete", "error", "turn.error")

    /** `message.complete.outcome` of a queued admission settled without running ([settlesQueuedAdmission]). */
    private val QUEUED_SETTLEMENTS = setOf("cancelled", "steered")

    /** Hermes' orphan-recovery notices start with this (`agent/replay_cleanup.py`). */
    private const val ORPHAN_PREFIX = "[Orphan recovery:"
    private const val ORPHAN_PARTIAL = "May have partially run — check before retrying"
    private const val ORPHAN_INCOMPLETE = "Did not complete"

    /** The line every terminal executor appends to a command it killed (exit [INTERRUPTED_EXIT]). */
    private const val INTERRUPT_MARKER = "[Command interrupted]"
    private const val INTERRUPTED_EXIT = 130

    /** `status.update` kinds that mean a server-side context compression is running. */
    private val COMPACTING_KINDS = setOf("compacting", "compressing")
    /** `status.update` kind of a finished compaction ("✓ Context compaction complete — continuing turn..."). */
    private const val COMPACTED_KIND = "compacted"
    /** The bare status word that ends a manual `session.compress`: sent as `{kind: "status", text: "ready"}`. */
    private const val READY = "ready"
    private const val WARNING_MARK = "\u26a0" // ⚠, usually followed by U+FE0F
    private const val ERROR_MARK = "\u274c" // ❌
    private val DONE_MARKS = listOf("\u2705", "\u2713") // ✅ ✓
    private const val FALLBACK_STARTED = "Model fallback"
    private const val FALLBACK_ENDED = "Primary model restored"

    /** Events that show the turn is producing output again: a compaction (which runs before a model call) is over. */
    private val TURN_OUTPUT = setOf("message.delta", "reasoning.delta", "message.interim", "tool.generating", "tool.start")

    /**
     * A provider control token (or its tail) leaked at the very start of a reply: `<|im_end|>`, `<|eot|>`, or a
     * fragment such as `ep|>` (Synthetic / Kimi stream artefact, seen 2026-11-09). Only matched at offset 0.
     */
    private val LEADING_CONTROL_TOKEN = Regex("""^\s*(?:<\|[^|<>\s]{0,24}\|>|[A-Za-z_]{0,12}\|>)\s*""")

    /** The first event of a turn (observed: `message.start` right after the previous `message.complete`). */
    private val QUEUED_TURN_STARTS = setOf("message.start", "message.delta", "reasoning.delta", "tool.start", "message.complete")

    fun reduce(state: ChatState, frame: Frame, flair: () -> String = ThinkingFlair::next): ChatState = reduce(state, frame, 0L, flair)

    /**
     * [reduce] with the phone's clock: [now] (epoch millis) is when [frame] arrived, which times what Hermes sends
     * no time for (how long reasoning streamed). 0 = no clock, nothing is timed.
     */
    fun reduce(state: ChatState, frame: Frame, now: Long, flair: () -> String = ThinkingFlair::next): ChatState =
        when (frame) {
            is Frame.Event -> pinQueued(reduceEvent(state, frame, flair, now))
            is Frame.ServerRequest -> pinQueued(reduceServerRequest(state, frame))
            is Frame.Response, is Frame.Unknown -> state
        }

    /**
     * History rows to items. A tool row whose result `content` is a Hermes orphan-recovery notice ([orphanNote]) is
     * [ToolStatus.Interrupted] with that note. Only a tool result can carry a notice (Hermes writes them nowhere
     * else): a user or assistant message starting with the same text is an ordinary bubble.
     */
    fun fromHistory(messages: List<TranscriptMessage>): List<ChatItem> {
        val toolIds = mutableMapOf<String, Int>()
        return messages.mapIndexedNotNull { index, m ->
            // A row id is the row's identity; a row without one (tool rows have none) falls back to its position,
            // marked so it can never equal a row id.
            val id = "h-${m.rowId ?: "i$index"}"
            when (m.role) {
                "user" -> ChatItem.UserMessage(
                    id, m.text, rowId = m.rowId, steer = m.displayKind == STEER_KIND,
                    at = m.timestamp?.takeIf { it > 0 }?.let { (it * 1000).toLong() },
                )
                // A row with reasoning but no text is the thinking before a tool call: kept, in its place above the tool.
                "assistant" ->
                    if (m.text.isBlank() && m.thought == null) null
                    else ChatItem.AssistantMessage(id, stripControlToken(m.text), streaming = false, reasoning = m.thought, rowId = m.rowId)
                "tool" -> {
                    val note = (m.content as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(::orphanNote)
                    // The live row of the same call is keyed by its `tool_id`, which is this `tool_call_id`: the same
                    // key on both paths keeps the row (and its open state) across a rebuild. Hermes forwards a tool
                    // row's `content` for three tools only; without it the output is not known yet.
                    val callId = m.toolCallId?.takeIf { it.isNotBlank() }
                    val nth = callId?.let { toolIds.merge(it, 1, Int::plus) } ?: 1
                    ChatItem.ToolCall(
                        id = if (callId == null) id else occurrenceId(callId, nth),
                        name = m.name ?: "tool",
                        context = m.context,
                        args = m.args,
                        status = if (note != null) ToolStatus.Interrupted else ToolStatus.Done,
                        output = if (note != null) null else ToolOutput.text(m.content),
                        exitCode = null,
                        durationS = null,
                        imageUrl = visionImageUrl(m.name.orEmpty(), m.args),
                        orphanNote = note,
                        outputPending = m.content == null || m.content is JsonNull,
                    )
                }
                else -> null
            }
        }
    }

    /** The id of the [nth] row (from 1) of tool call [callId]: the id itself, then `id#2`, `id#3`, … (a provider may reuse ids). */
    private fun occurrenceId(callId: String, nth: Int): String = if (nth <= 1) callId else "$callId#$nth"

    /** The tool-call id a row id came from ([occurrenceId] undone). */
    private fun callIdOf(rowId: String): String = rowId.substringBeforeLast('#', rowId).takeIf { rowId.substringAfterLast('#', "").toIntOrNull() != null } ?: rowId

    /**
     * A transcript rebuilt from the stored history ([history], with what the caller added to it) in place of [before]:
     * every row that was on screen keeps its id, so the list keeps its scroll anchor and each row its open state.
     * Tool rows already share their key ([fromHistory]); a user or assistant message takes the id its row had in
     * [before] (matched by the persisted row id, or, for the message directly above a tool row, by that tool row). With [carry], rows the history never holds — side notes, server notices,
     * command outputs, the todo checklist and subagents — are kept where they were: after the nearest row above them that survived, else last.
     * A finished side answer or subagent row is kept too: no history read or later event brings it back (Hermes writes
     * `/btw` answers to no history, and a child's events are not replayed).
     * User echoes the history does not hold yet (queued, an unread steer, a send with no row) are kept too, last.
     */
    fun rebuild(history: List<ChatItem>, before: List<ChatItem>, carry: Boolean = true): List<ChatItem> {
        val idByRow = before.mapNotNull { item -> item.persistedRow?.let { it to item.id } }.toMap()
        val taken = mutableSetOf<String>()
        // History carries no model: a reply keeps the label it got live.
        val models = before.mapNotNull { (it as? ChatItem.AssistantMessage)?.let { m -> m.rowId?.let { row -> m.model?.let { row to it } } } }.toMap()
        val items = history.map { if (it is ChatItem.AssistantMessage && it.rowId in models) it.copy(model = models[it.rowId]) else it }.map { item ->
            val old = item.persistedRow?.let(idByRow::get)?.takeIf { it != item.id && taken.add(it) && history.none { h -> h.id == it } }
            when {
                old == null -> item
                item is ChatItem.UserMessage -> item.copy(id = old)
                item is ChatItem.AssistantMessage -> item.copy(id = old)
                else -> item
            }
        }.toMutableList()
        // The thinking (or commentary) streamed before a tool call has no row id on the live path: it is the message
        // directly above the same tool row in both transcripts.
        for (i in 0 until items.size - 1) {
            val message = items[i] as? ChatItem.AssistantMessage ?: continue
            val tool = items[i + 1] as? ChatItem.ToolCall ?: continue
            if (before.any { it.id == message.id }) continue
            val at = before.indexOfFirst { it.id == tool.id }
            val old = before.getOrNull(at - 1) as? ChatItem.AssistantMessage ?: continue
            if (old.rowId == null && items.none { it.id == old.id } && taken.add(old.id)) items[i] = message.copy(id = old.id)
        }
        // History has no reasoning time: a message keeps the one measured while it streamed.
        val timed = before.mapNotNull { (it as? ChatItem.AssistantMessage)?.takeIf { m -> m.thoughtMs != null }?.let { m -> m.id to m.thoughtMs } }.toMap()
        if (timed.isNotEmpty()) for (i in items.indices) {
            val m = items[i] as? ChatItem.AssistantMessage ?: continue
            if (m.thoughtMs == null && m.reasoning != null) timed[m.id]?.let { items[i] = m.copy(thoughtMs = it) }
        }
        if (!carry) return items
        val kept = items.mapTo(HashSet()) { it.id }
        val lastKept = before.indexOfLast { it.id in kept }
        var anchor: String? = null
        for (item in before) {
            // A child's row, running or ended: the history never holds it and its events may not come again (sw:2).
            val carried = item is ChatItem.SideNote || item is ChatItem.Notice || item is ChatItem.Todos ||
                item is ChatItem.CommandNote || item is ChatItem.Subagent
            when {
                items.any { it.id == item.id } -> anchor = item.id
                carried -> {
                    // No surviving row above it (nothing of the old transcript is in the history): it goes last.
                    items.add(anchor?.let { a -> items.indexOfFirst { it.id == a } + 1 } ?: items.size, item)
                    anchor = item.id
                }
            }
        }
        // User echoes with no row yet that the history may not hold: Hermes 1.0 lists queued input only in the
        // resume's `pending`, an unread steer has no row, and a send flushed during the reconnect is newer than the
        // snapshot. A queued echo, an unread steer, or a send below every surviving row (not failed: the caller puts
        // those back) goes last, in order, unless a history user row nobody on screen had takes its text.
        val unclaimed = items.filter { it is ChatItem.UserMessage && it.rowId !in idByRow.keys }.toMutableList()
        before.forEachIndexed { at, item ->
            val echo = item as? ChatItem.UserMessage ?: return@forEachIndexed
            if (echo.rowId != null || echo.failed || echo.id in kept) return@forEachIndexed
            if (!echo.queued && !echo.steerWaiting && at < lastKept) return@forEachIndexed
            val twin = unclaimed.firstOrNull { (it as ChatItem.UserMessage).text.let { t -> t == echo.text || t == echo.promptText } }
            if (twin != null) unclaimed.remove(twin) else items.add(echo)
        }
        return items
    }

    /**
     * The stored results of a chat's tool calls ([stored]: `tool_call_id` → the stored message `content`, oldest first)
     * for the history rows still waiting for theirs ([ChatItem.ToolCall.outputPending]). The n-th result of an id goes
     * to the n-th row of that id. [complete]: the store has no older page, so a row with no result has none.
     */
    fun onToolOutputs(state: ChatState, stored: List<Pair<String, JsonElement?>>, complete: Boolean): ChatState {
        val byId = stored.groupBy({ it.first }, { it.second })
        val items = state.items.map { item ->
            if (item !is ChatItem.ToolCall || !item.outputPending) return@map item
            val callId = callIdOf(item.id)
            val nth = if (callId == item.id) 1 else item.id.substringAfterLast('#').toInt()
            val results = byId[callId]
            when {
                results != null && nth <= results.size -> item.copy(output = ToolOutput.text(results[nth - 1]), outputPending = false)
                complete -> item.copy(outputPending = false)
                else -> item
            }
        }
        return state.copy(items = items)
    }

    /**
     * The app's wording of a Hermes orphan-recovery notice (`agent/replay_cleanup.py`): an effect it calls UNKNOWN
     * (a side-effecting tool) → [ORPHAN_PARTIAL], a read-only tool's → [ORPHAN_INCOMPLETE]; null for any other text.
     */
    private fun orphanNote(text: String): String? {
        val notice = text.trimStart()
        if (!notice.startsWith(ORPHAN_PREFIX)) return null
        return if ("UNKNOWN" in notice) ORPHAN_PARTIAL else ORPHAN_INCOMPLETE
    }

    fun onSubmitted(
        state: ChatState,
        text: String,
        localId: String,
        flair: () -> String = ThinkingFlair::next,
        attachments: List<String> = emptyList(),
        promptText: String? = null,
        imagesSent: Boolean = false,
        queued: Boolean = false,
        now: Long = 0L,
    ): ChatState = state.copy(
        items = state.items + ChatItem.UserMessage(
            localId, text, attachments, promptText = promptText?.takeIf { it != text }, imagesSent = imagesSent,
            queued = queued, at = now.takeIf { it > 0 },
        ),
        // A queued send waits behind the live turn: its status stays that turn's.
        status = if (queued) state.status else AgentStatus.Thinking(flair()),
    )

    /**
     * A correction sent into the running turn (`session.steer`): its bubble goes where the turn is now, above the
     * queued echoes, and waits for the agent to read it ([ChatItem.UserMessage.steerWaiting]). The status is the
     * turn's own.
     */
    fun onSteered(state: ChatState, text: String, localId: String): ChatState =
        pinQueued(state.copy(items = state.items + ChatItem.UserMessage(localId, text, steer = true, steerWaiting = true)))

    /**
     * The steer of bubble [localId] did not reach the turn (refused, or the call failed): the bubble goes. The turn
     * may have ended first, which turned the unread steer into a queued echo ([afterTurnEnd]); the server holds no
     * such message, so that echo goes too, and with it the wait for its turn.
     */
    fun onSteerDropped(state: ChatState, localId: String): ChatState {
        val items = state.items.filterNot { it.id == localId && it is ChatItem.UserMessage && (it.steer || it.queued && it.rowId == null) }
        return state.copy(items = items, queuedTurnNext = state.queuedTurnNext && items.any { it is ChatItem.UserMessage && it.queued })
    }

    /**
     * `prompt.submit` accepted user message [localId]: stores its persisted [userRowId] (null = not proven yet, kept
     * unknown). After a truncation, [survivorUserRowIds] are the kept user turns' ids in order (the server may mint
     * new rows on a rewrite): they rebind the user messages above [localId] when the counts match, a null entry
     * dropping a stale id. A queued echo stops being queued when the server answers another [status] (a send that
     * found the session idle ran at once); an unknown (null) status leaves it as it is, and an echo that is no longer
     * queued never turns queued again.
     */
    fun onSubmitAccepted(
        state: ChatState,
        localId: String,
        userRowId: Long?,
        survivorUserRowIds: List<Long?>? = null,
        status: String? = null,
    ): ChatState {
        val index = state.items.indexOfFirst { it.id == localId && it is ChatItem.UserMessage }
        if (index < 0) return state
        var items = state.items
        val echo = items[index] as ChatItem.UserMessage
        val ranAtOnce = echo.queued && status != null && status != QUEUED
        if (userRowId != null || ranAtOnce) {
            val queued = echo.queued && !ranAtOnce
            items = items.mapIndexed { i, item -> if (i == index) echo.copy(rowId = userRowId ?: echo.rowId, queued = queued) else item }
        }
        if (survivorUserRowIds != null) {
            val kept = items.subList(0, index).withIndex().filter { it.value is ChatItem.UserMessage && !(it.value as ChatItem.UserMessage).failed }
            if (kept.size == survivorUserRowIds.size) {
                val rebound = kept.map { it.index }.zip(survivorUserRowIds).toMap()
                items = items.mapIndexed { i, item ->
                    if (i in rebound) (item as ChatItem.UserMessage).copy(rowId = rebound[i]) else item
                }
            }
        }
        return if (items === state.items) state else state.copy(items = items)
    }

    /**
     * An edit or regenerate rewound the transcript to user row [beforeRowId]: drops the first item whose row id is
     * at or after it and everything below (later turns, their tools, and local echoes not persisted yet). Unchanged
     * when no item carries such a row.
     */
    fun onTruncated(state: ChatState, beforeRowId: Long): ChatState {
        val cut = state.items.indexOfFirst { (it.persistedRow ?: return@indexOfFirst false) >= beforeRowId }
        return if (cut < 0) state else state.copy(items = state.items.subList(0, cut).toList())
    }

    /** The persisted row of a user or assistant message; null for other rows or when unknown. */
    private val ChatItem.persistedRow: Long?
        get() = when (this) {
            is ChatItem.UserMessage -> rowId
            is ChatItem.AssistantMessage -> rowId
            else -> null
        }

    /**
     * A side question or background task the server accepted as [taskId]: appends its pending note. Unchanged when
     * the completion already arrived (it can beat the RPC result); the status is left alone (side agents are detached).
     */
    fun onSideStarted(state: ChatState, taskId: String, kind: SideKind, question: String?): ChatState {
        val id = sideId(taskId)
        if (state.items.any { it.id == id }) return state
        return state.copy(items = state.items + ChatItem.SideNote(id, kind, question, text = "", pending = true))
    }

    /** A slash command was sent ([id] its note): the note waits for the server's answer, above the queued echoes. */
    fun onCommandStarted(state: ChatState, id: String, command: String): ChatState =
        pinQueued(state.copy(items = state.items + ChatItem.CommandNote(id, command)))

    /** The answer to command note [id]: its [output] (or, [failed], the error). */
    fun onCommandFinished(state: ChatState, id: String, output: String, failed: Boolean = false): ChatState =
        state.copy(items = state.items.map { if (it is ChatItem.CommandNote && it.id == id) it.copy(output = output, pending = false, failed = failed) else it })

    /** Command note [id] has nothing to show (the command became a message, or text for the composer): it goes. */
    fun onCommandDropped(state: ChatState, id: String): ChatState =
        state.copy(items = state.items.filterNot { it is ChatItem.CommandNote && it.id == id })

    /** Marks approval [id] answered; idempotent so a double tap sends one answer. */
    fun onApprovalAnswered(state: ChatState, id: String, flair: () -> String = ThinkingFlair::next): ChatState {
        val card = state.items.firstOrNull { it.id == id } as? ChatItem.Approval
        if (card == null || card.answered) return state
        val items = state.items.map { if (it === card) card.copy(answered = true) else it }
        return state.copy(items = items, status = statusAfterApproval(state.status, items, flair))
    }

    /**
     * Marks masked-value request [id] answered; [declined] when an empty value (skip) was sent. Only that flag is
     * recorded: the value never enters the state. Idempotent.
     */
    fun onSecretAnswered(state: ChatState, id: String, declined: Boolean, flair: () -> String = ThinkingFlair::next): ChatState {
        val card = state.items.firstOrNull { it.id == id } as? ChatItem.SecretPrompt
        if (card == null || card.answered) return state
        val items = state.items.map { if (it === card) card.copy(answered = true, declined = declined) else it }
        return state.copy(items = items, status = statusAfterApproval(state.status, items, flair))
    }

    /** Marks clarify [id] answered with what was sent ([answers]; empty = cancel all); idempotent. */
    fun onClarifyAnswered(
        state: ChatState,
        id: String,
        answers: Map<String, String?>,
        flair: () -> String = ThinkingFlair::next,
    ): ChatState {
        val card = state.items.firstOrNull { it.id == id } as? ChatItem.Clarify
        if (card == null || card.answered) return state
        val items = state.items.map { if (it === card) card.copy(answered = true, answers = answers) else it }
        return state.copy(items = items, status = statusAfterApproval(state.status, items, flair))
    }

    /**
     * Binds the chat to a live session ([liveId]) and its stored id; called after every `session.create` and
     * `session.resume`, including the resume after a reconnect. A new live id has its own seq numbering, so the
     * replay watermark resets (to [NO_SEQ]: nothing seen, so even a seq of 0 applies). When the server re-attached the
     * same live session (a reconnect inside its grace window) the seq continues, so it is kept and a
     * `session.events.since(lastSeq)` replay stays a true delta. The local id counter is never reset: the transcript
     * (and the ids its rows had) outlives the bind, so a counter from 0 would mint `a-l1` again beside the kept one,
     * a duplicate list key. A null [storedId] keeps the known one. A new live id
     * also drops a pending Stop ([ChatState.stopRequested]): the stopped turn's end will never come from it; and the
     * running turn's admission ([ChatState.turnAdmission]). The same
     * live id after a drop reopens the reply the drop cut ([reopenCutReply]).
     */
    fun onSessionBound(state: ChatState, liveId: String, storedId: String?): ChatState {
        val ids = state.copy(liveSessionId = liveId, storedSessionId = storedId ?: state.storedSessionId)
        return if (state.liveSessionId == liveId) reopenCutReply(ids)
        else ids.copy(lastSeq = NO_SEQ, stopRequested = false, todoRevision = -1, compacting = false, turnAdmission = null)
            .withFallback(ModelFallbackEvent.Rebound)
    }

    /**
     * A same-live re-attach while [AgentStatus.Offline]: [onConnectionLost] closed the reply that was streaming, and
     * the server's replay brings the rest of it as `message.delta`s with no new `message.start`. Opened again, the cut
     * bubble takes them; closed, they started a second bubble below a truncated copy (Hermes 0.23 and legacy RPC
     * sessions). Only the turn's last bubble opened by the stream (`a-`), with no stored row and no tool row or request
     * card below it. A resume that finds the turn over closes it again ([onConnectionRestored]).
     */
    private fun reopenCutReply(s: ChatState): ChatState {
        if (s.status != AgentStatus.Offline) return s
        val index = s.items.indexOfLast { it is ChatItem.AssistantMessage }
        if (index <= s.items.indexOfLast { it.startsTurn() }) return s
        val cut = s.items[index] as ChatItem.AssistantMessage
        if (cut.streaming || cut.rowId != null || !cut.id.startsWith("a-")) return s
        if (s.items.subList(index + 1, s.items.size).any { it is ChatItem.ToolCall || it.isRequest() }) return s
        return s.copy(items = s.items.replace(cut) { cut.copy(streaming = true) })
    }

    fun onConnectionLost(state: ChatState): ChatState =
        // What the server compresses meanwhile is not known: the state returns with its next status line.
        state.copy(items = finalizeStreaming(state.items), status = AgentStatus.Offline, compacting = false)

    /** Back from [AgentStatus.Offline] with no turn running: a reply [reopenCutReply] opened again is closed. */
    fun onConnectionRestored(state: ChatState): ChatState =
        if (state.status == AgentStatus.Offline) state.copy(items = finalizeStreaming(state.items), status = AgentStatus.Idle) else state

    fun humanName(tool: String): String = when (tool) {
        "terminal" -> "shell command"
        "execute_code" -> "code"
        "web_search" -> "web search"
        "web_extract" -> "web page"
        "delegate_task" -> "subagent"
        else -> tool.replace('_', ' ')
    }

    // ---- events -------------------------------------------------------------------------------

    private fun reduceEvent(state: ChatState, ev: Frame.Event, flair: () -> String, now: Long = 0L): ChatState {
        if (!isForUs(state, ev.sessionId)) return state
        // Only events bound to the live session carry a comparable seq; replays at or below the
        // watermark are dropped. Global (empty-id) events and unbound states never touch lastSeq.
        val bound = state.liveSessionId != null && ev.sessionId == state.liveSessionId
        if (bound && ev.seq != null && ev.seq <= state.lastSeq) return state
        val seen = if (bound && ev.seq != null) state.copy(lastSeq = ev.seq) else state
        if (ev.type == "message.complete" && settlesQueuedAdmission(seen, ev)) return seen
        val started = if (seen.queuedTurnNext && ev.type in QUEUED_TURN_STARTS) startQueuedTurn(seen) else seen
        // A compaction the server refused or gave up sends no done line; the turn's next output is its end.
        val s = if (started.compacting && ev.type in TURN_OUTPUT) started.copy(compacting = false) else started
        val p = ev.payload
        return afterTurnEnd(ev.type, p, when (ev.type) {
            "message.start" -> onMessageStart(s, ev.seq, flair).copy(turnAdmission = ev.admissionId ?: p.string("admission_id"))
            // A blank delta is the server clearing its spinner (after tool.generating, after the first reply
            // chunk): it never replaces Running or Replying, only re-flairs a Thinking status.
            "thinking.delta" ->
                if (p.string("text").isNullOrBlank() && s.status !is AgentStatus.Thinking) s
                else s.copy(status = AgentStatus.Thinking(flair()))
            "reasoning.delta" -> {
                val text = p.string("text").orEmpty()
                val (withItem, current) = ensureStreamingAssistant(s, ev.seq)
                withItem.copy(
                    items = withItem.items.replace(current) {
                        // Timed on the phone ([now]; 0 = no clock): first reasoning to the latest.
                        val from = current.thoughtFrom ?: now.takeIf { it > 0 }
                        current.copy(
                            reasoning = (current.reasoning ?: "") + text, reasoningLive = true,
                            thoughtFrom = from, thoughtMs = from?.let { (now - it).coerceAtLeast(0) },
                        )
                    },
                    status = AgentStatus.Thinking(flair()),
                )
            }
            "reasoning.available" -> onReasoningAvailable(s, p, ev.seq)
            "message.interim" -> onInterim(s, p, ev.seq)
            "tool.generating" -> s.copy(status = AgentStatus.Tool(humanName(p.string("name") ?: "tool")))
            "tool.start" -> onToolStart(s, p)
            "tool.complete" -> onToolComplete(s, p, flair)
            "tool.progress" -> onToolProgress(s, p)
            "message.delta" -> {
                val (withItem, current) = ensureStreamingAssistant(s, ev.seq)
                val raw = p.string("text").orEmpty()
                val text = if (current.text.isEmpty()) stripControlToken(raw) else raw
                withItem.copy(
                    items = withItem.items.replace(current) { current.copy(text = current.text + text) },
                    status = AgentStatus.Replying,
                )
            }
            "message.complete" -> withTurnWarning(
                withUsage(
                    if (p.string("status") == "error" && p.string("text").isNullOrEmpty()) {
                        // A failed turn with nothing to show: end it as an error, not as a silent empty reply.
                        turnFailed(s, ev.seq, failureReason(p))
                    } else {
                        val labelled = withServingModel(withPersistedTurn(onMessageComplete(s, p, ev.seq), p["persisted_turn"] as? JsonObject), p["usage"])
                        // A turn the session's own model served ends a fallback whose restored line never came (sm-b50).
                        val served = (p["usage"] as? JsonObject)?.string("model")
                        val ended = labelled.withFallback(ModelFallbackEvent.TurnServed(served, labelled.model))
                        // A failed turn that still had text: its tools that never finished failed with it.
                        if (p.string("status") == "error") ended.copy(items = abortTurn(ended.items)) else ended
                    },
                    p["usage"],
                ),
                p, ev.seq,
            )
            "session.usage" -> withUsage(s, p["usage"])
            "status.update" -> onStatusUpdate(s, p, ev.seq)
            "session.info" -> onSessionInfo(s, p)
            "tool.output_risk" -> onOutputRisk(s, p)
            "session.resume_progress" -> s.copy(resumeProgress = resumeProgressText(p) ?: s.resumeProgress)
            // `error` is what the gateway emits (server.py, methods_prompt.py); `turn.error` is kept for older ones.
            "turn.error", "error" -> turnFailed(s, ev.seq, p.string("message") ?: "unknown error")
            "session.title" -> s.copy(
                title = p.string("title") ?: s.title,
                storedSessionId = p.string("session_id")?.takeIf { it.isNotBlank() } ?: s.storedSessionId,
            )
            // Hermes 1.0 sends no `session.title`: a rename of this session (here or by another client) comes as this.
            "session.updated" ->
                if (p.string("operation") == "rename" && (p.string("session_id") ?: ev.sessionId) == ev.sessionId) {
                    s.copy(title = p.string("title")?.takeIf { it.isNotBlank() } ?: s.title)
                } else {
                    s
                }
            "request.cancel" -> {
                val id = p.string("id") ?: return s
                val card = s.items.firstOrNull { it.id == id && it.isRequest() } ?: return s
                // Hermes 1.0 settles every answered request with `reason: resolved`, to the viewer that answered it
                // too: the card the user answered here stays as the record (Sent, Declined, Approved).
                if (p.string("reason") == "resolved" && card.isAnswered()) return s
                val items = s.items - card
                s.copy(items = items, status = statusAfterApproval(s.status, items, flair))
            }
            "approval.cancelled" -> {
                val ids = (p["request_ids"] as? JsonArray).orEmpty()
                    .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toSet()
                val items = s.items.filterNot { it is ChatItem.Approval && it.requestId in ids }
                if (items.size == s.items.size) s
                else s.copy(items = items, status = statusAfterApproval(s.status, items, flair))
            }
            "todo.updated" -> applyTodos(s, p)
            "connection.request" -> onConnectionRequest(s, p)
            "connection.update" -> onConnectionUpdate(s, p, flair)
            "btw.complete" -> onSideComplete(s, SideKind.Question, p)
            "background.complete" -> onSideComplete(s, SideKind.Background, p)
            else -> if (ev.type.startsWith(SUBAGENT_PREFIX)) onSubagent(s, ev.type, p) else s
        })
    }

    /**
     * A Hermes 1.0 `message.complete` that settles a queued admission, not the running turn: another client cancelled
     * or edited a queued message, or it was steered into a turn (`_settle_cancelled`: `{text: "", admission_id,
     * outcome: cancelled | steered}`, never a `status`). The running turn's own end always has a `status` (an
     * interrupted one reads `outcome: cancelled, status: interrupted`), and Hermes 0.23 sends no `outcome`. A cancelled
     * or steered end with a `status` is still a queued row's when its `admission_id` (the payload's, else the
     * envelope's) is not the running turn's ([ChatState.turnAdmission]); with either unknown, the `status` decides. It
     * ends nothing here and starts no queued turn.
     */
    private fun settlesQueuedAdmission(s: ChatState, ev: Frame.Event): Boolean {
        val p = ev.payload
        if (p.string("outcome") !in QUEUED_SETTLEMENTS) return false
        if ("status" !in p) return true
        val admission = p.string("admission_id") ?: ev.admissionId
        return admission != null && s.turnAdmission != null && admission != s.turnAdmission
    }

    /**
     * Queued sends (`prompt.submit {queued: true}`) run one per turn after the live one: when a turn ends with echoes
     * waiting, the next turn's first event ([QUEUED_TURN_STARTS]) is the oldest echo's ([startQueuedTurn]). Only the
     * app's Stop ([stopRequested][ChatState.stopRequested], [onStopRequested]) purges the server's queue, so the
     * waiting messages never run: the first turn end after it, of any kind (`message.complete` status `interrupted`,
     * or a bare `error` when the turn was still waiting for its agent), turns their echoes failed ("Not sent", Retry).
     * Any other end keeps them queued — a failed turn (`message.complete` status `error`), a bare `error` (model
     * switch, compression, …) and the server's own interrupt (a voice barge-in it could not redirect) are followed by
     * the queue's drain. A tool of this turn still running when it is interrupted (its `tool.complete` never came) is
     * [ToolStatus.Interrupted]; an error turn end has already failed it ([abortTurn]). Every turn end settles open
     * connection cards: the operation ended with the turn, and its settling update may have been lost.
     */
    private fun afterTurnEnd(type: String, p: JsonObject, s: ChatState): ChatState {
        if (type !in TURN_ENDS) return s
        val stopped = s.stopRequested
        val interrupted = type == "message.complete" && p.string("status") == "interrupted"
        // The live turn starts after the last user message that started one: not a queued echo (those wait at the
        // bottom) and not a failed one, which may sit below the turn's running tools.
        val turnStart = s.items.indexOfLast { it.startsTurn() } + 1
        val settled = s.items.mapIndexed { i, it ->
            when {
                it is ChatItem.ConnectionRequest && !it.settled -> it.copy(settled = true)
                // Hermes 1.0's gateway keeps the queue through a Stop: the echoes stay queued and run next.
                stopped && !s.stopKeepsQueue && it is ChatItem.UserMessage && it.queued -> it.copy(queued = false, failed = true)
                // Stop drops a steer the agent has not read (Hermes `clear_interrupt`, hard cancel).
                stopped && it is ChatItem.UserMessage && it.steerWaiting -> it.copy(steer = false, steerWaiting = false, failed = true)
                interrupted && it is ChatItem.ToolCall && it.status == ToolStatus.Running && i >= turnStart -> it.copy(status = ToolStatus.Interrupted)
                else -> it
            }
        }
        // A steer the turn ended without reading: the server puts it at the end of its queue and runs it as a turn
        // of its own (`result.pending_steer`), so its bubble becomes a queued message, after the ones already waiting.
        val unread = settled.filter { it is ChatItem.UserMessage && it.steerWaiting }
        val items = if (unread.isEmpty()) settled
        else settled - unread.toSet() + unread.map { (it as ChatItem.UserMessage).copy(steer = false, steerWaiting = false, queued = true) }
        return s.copy(
            items = items, stopRequested = false, stopKeepsQueue = false, compacting = false, turnAdmission = null,
            queuedTurnNext = items.any { it is ChatItem.UserMessage && it.queued },
        )
    }

    /**
     * `status.update {kind, text}` — Hermes' transient status line. The TUI prints every kind; the phone keeps what
     * changes the user's reading of the chat (shapes recorded from Hermes v0.23.1, `recorded-compaction*.jsonl`):
     * - a text starting with ⚠️, of any kind, or kind `warn`: a warning [ChatItem.Notice]. The gateway re-tags a
     *   warning that mentions compression as `compacting` ("⚠️ Session compressed 2 times — …"); it is a warning all
     *   the same and never starts the compacting state. "Model fallback: …" also sets [ChatState.fallback].
     * - `compacting` / `compressing`: a compression runs ([ChatState.compacting]).
     * - `compacted`: it finished; a quiet "Context compacted" notice.
     * - `{kind: "status", text: "ready"}`: the end of a manual `session.compress` (a bare status word travels as kind
     *   `status` with the word as its text).
     * - a `lifecycle` line starting with ❌ (retries exhausted, credits gone): an error notice; one starting with ✅
     *   or ✓ ("Primary model restored: …", which also clears [ChatState.fallback]): a quiet notice.
     * Goal, loop, heartbeat, process and plain lifecycle lines are dropped.
     */
    private fun onStatusUpdate(s: ChatState, p: JsonObject, seq: Long?): ChatState {
        val kind = p.string("kind").orEmpty()
        val text = p.string("text").orEmpty().trim()
        fun body(mark: String) = text.removePrefix(mark).removePrefix("\uFE0F").trim()
        val done = DONE_MARKS.firstOrNull(text::startsWith)
        return when {
            text.startsWith(WARNING_MARK) || kind == "warn" && text.isNotEmpty() ->
                notice(if (FALLBACK_STARTED in text) s.withFallback(ModelFallbackEvent.FellBack) else s, seq, body(WARNING_MARK), warning = true)
            kind == COMPACTED_KIND -> notice(s.copy(compacting = false), seq, "Context compacted", warning = false)
            kind in COMPACTING_KINDS -> s.copy(compacting = true)
            kind == READY || kind == "status" && text == READY -> if (s.compacting) s.copy(compacting = false) else s
            kind != "lifecycle" -> s
            text.startsWith(ERROR_MARK) -> notice(s, seq, body(ERROR_MARK), warning = false, error = true)
            done != null ->
                notice(if (FALLBACK_ENDED in text) s.withFallback(ModelFallbackEvent.PrimaryRestored) else s, seq, body(done), warning = false)
            else -> s
        }
    }

    /**
     * [ChatState.fallback] after [event]: the one place the stored flag is mapped to a [ModelFallbackState], moved by
     * [ModelFallback.next] and mapped back. Every write of the flag goes through here.
     */
    private fun ChatState.withFallback(event: ModelFallbackEvent): ChatState {
        val from = if (fallback) ModelFallbackState.FallbackServing else ModelFallbackState.Primary
        val to = ModelFallback.next(from, event).state
        return if (to == from) this else copy(fallback = to == ModelFallbackState.FallbackServing)
    }

    private fun notice(s: ChatState, seq: Long?, text: String, warning: Boolean, error: Boolean = false): ChatState {
        val (counted, id) = nextId(s, seq, "n")
        return counted.copy(items = counted.items + ChatItem.Notice(id, text, warning, error))
    }

    /**
     * `message.complete.usage.model` names the model the agent was on when the turn ended. When that is not the
     * session's own ([ChatState.model]: a fallback served the turn), the turn's reply is labelled with it.
     */
    private fun withServingModel(s: ChatState, usage: JsonElement?): ChatState {
        val served = (usage as? JsonObject)?.string("model")?.takeIf { it.isNotBlank() } ?: return s
        if (s.model == null || served == s.model) return s
        val turnStart = s.items.indexOfLast { it.startsTurn() } + 1
        val index = (turnStart until s.items.size).lastOrNull { s.items[it] is ChatItem.AssistantMessage } ?: return s
        val reply = s.items[index] as ChatItem.AssistantMessage
        return s.copy(items = s.items.replace(reply) { reply.copy(model = served) })
    }

    /** [LEADING_CONTROL_TOKEN] removed from the start of a reply's text. */
    private fun stripControlToken(text: String): String = LEADING_CONTROL_TOKEN.replaceFirst(text, "")

    /**
     * A transcript rebuilt from history ([rebuilt]) keeps the "Not sent" mark of the queued sends Stop purged: the
     * failed echoes of [before] (the transcript it replaced) whose ids are in [purgedIds], in transcript order.
     *
     * Only a history read that keeps the purged row ([rowsKept]: a same-live `session.history`) may match one. A resume
     * retires never-drained queue rows (Hermes `retire_undrained_queue_rows`), so after it a same-text row is another,
     * real message: every echo is appended at the end as it was. Matching rule when rows are kept: Hermes writes a
     * queued message's row at accept time, before the stopped turn's assistant rows, so the anchor is the stopped
     * turn's user row — the last sent user message above the echo in [before] that has a row id. The echo takes the
     * first user row after that anchor (not yet taken) whose text is the echo's shown or submitted text; that row
     * becomes the failed bubble, keeping its id, with the echo's attachments. No anchor or no such row: appended.
     * Returns the items and, for each echo that took a history row, its old id → the row's id.
     */
    fun withPurged(
        rebuilt: List<ChatItem>,
        before: List<ChatItem>,
        purgedIds: Set<String>,
        rowsKept: Boolean,
    ): Pair<List<ChatItem>, Map<String, String>> {
        val items = rebuilt.toMutableList()
        val ids = mutableMapOf<String, String>()
        val appended = mutableListOf<ChatItem>()
        before.forEachIndexed { at, item ->
            val echo = item as? ChatItem.UserMessage ?: return@forEachIndexed
            if (!echo.failed || echo.id !in purgedIds) return@forEachIndexed
            val index = if (rowsKept) purgedTwin(items, echo, stoppedTurnRow(before, at), ids.values) else null
            if (index == null) {
                if (items.none { it.id == echo.id }) appended += echo
                return@forEachIndexed
            }
            val row = items[index] as ChatItem.UserMessage
            items[index] = row.copy(
                text = echo.text, attachments = echo.attachments, promptText = echo.promptText, rowId = null,
                failed = true, queued = false, imagesSent = echo.imagesSent,
            )
            ids[echo.id] = row.id
        }
        return (items + appended) to ids
    }

    /** The row id of the last sent user message above [before]`[at]`: the turn Stop ended. */
    private fun stoppedTurnRow(before: List<ChatItem>, at: Int): Long? =
        before.subList(0, at).lastOrNull { it.startsTurn() && (it as ChatItem.UserMessage).rowId != null }
            ?.let { (it as ChatItem.UserMessage).rowId }

    /** Index in [items] of the first untaken user row after the [anchor] row with [echo]'s text; see [withPurged]. */
    private fun purgedTwin(items: List<ChatItem>, echo: ChatItem.UserMessage, anchor: Long?, taken: Collection<String>): Int? {
        if (anchor == null) return null
        val from = items.indexOfFirst { it is ChatItem.UserMessage && it.rowId == anchor }
        if (from < 0) return null
        return (from + 1 until items.size).firstOrNull { i ->
            val row = items[i]
            row.startsTurn() && row.id !in taken && (row as ChatItem.UserMessage).let { it.text == echo.text || it.text == echo.promptText }
        }
    }

    /**
     * The answer to the app's Stop ([stopped]: the server took it) for live session [liveId]. The mark stays only while
     * a turn end is still to come: a turn is live, a queued message waits to run (its turn's end consumes it), or the
     * chat is offline (a same-live reconnect replays the end; a new live id clears it in [onSessionBound]). Otherwise
     * (nothing to stop, the call failed, or the turn already ended) it is cleared: no later turn's end may purge. An
     * answer for another live session than the bound one changes nothing.
     */
    fun onStopAck(state: ChatState, stopped: Boolean, liveId: String): ChatState {
        if (state.liveSessionId != liveId) return state
        val endToCome = state.status.turnLive || state.status == AgentStatus.Offline || state.queuedTurnNext ||
            state.items.any { it is ChatItem.UserMessage && it.queued }
        return if (stopped && endToCome) state else onStopRequested(state, false)
    }

    /** The app sent Stop ([requested]), or it turned out there was nothing to stop: see [afterTurnEnd]. */
    fun onStopRequested(state: ChatState, requested: Boolean, keepsQueue: Boolean = false): ChatState =
        state.copy(stopRequested = requested, stopKeepsQueue = requested && keepsQueue)

    /** The turn that just started is the oldest queued echo's: it is sent now and its reply lands below it. */
    private fun startQueuedTurn(s: ChatState): ChatState {
        val echo = s.items.firstOrNull { it is ChatItem.UserMessage && it.queued } as ChatItem.UserMessage?
        val items = if (echo == null) s.items else s.items.replace(echo) { echo.copy(queued = false) }
        return s.copy(items = items, queuedTurnNext = false)
    }

    /** Queued echoes wait at the bottom: rows the live turn adds go above them, in order. */
    private fun pinQueued(s: ChatState): ChatState {
        fun ChatItem.isQueued() = this is ChatItem.UserMessage && queued
        val first = s.items.indexOfFirst { it.isQueued() }
        if (first < 0 || (first until s.items.size).all { s.items[it].isQueued() }) return s
        val (queued, rest) = s.items.partition { it.isQueued() }
        return s.copy(items = rest + queued)
    }

    /**
     * The `session.info` snapshot (event, or the `info` of `session.create` / `resume`): its token counters,
     * reasoning effort, model and title (Hermes 1.0 names the auto-title here, not in `session.title`). A lazy
     * session's info has none of them yet, which keeps what is known.
     */
    fun onSessionInfo(state: ChatState, info: JsonObject): ChatState {
        val effort = if ("reasoning_effort" in info) info.string("reasoning_effort").orEmpty() else state.reasoningEffort
        // After a fallback turn the snapshot names the fallback model; the session's own is restored at the next turn.
        val model = info.string("model")?.takeIf { it.isNotBlank() && !state.fallback } ?: state.model
        val title = info.string("title")?.takeIf { it.isNotBlank() } ?: state.title
        return withUsage(state.copy(reasoningEffort = effort, model = model, title = title), info["usage"])
    }

    /**
     * The user picked [model] for the session: it is the session's own model from now on, and a fallback mark from
     * the model before it no longer applies.
     */
    fun onModelChosen(state: ChatState, model: String): ChatState =
        state.copy(model = model).withFallback(ModelFallbackEvent.ModelChosen)

    /** [state] with the counters of a `usage` object; an empty or absent one changes nothing. */
    fun withUsage(state: ChatState, usage: JsonElement?): ChatState {
        val u = usage as? JsonObject ?: return state
        fun long(key: String) = (u[key] as? JsonPrimitive)?.longOrNull
        val parsed = SessionUsage(
            contextPercent = (u["context_percent"] as? JsonPrimitive)?.intOrNull,
            contextUsed = long("context_used"),
            contextMax = long("context_max"),
            totalTokens = long("total"),
        )
        return if (parsed == SessionUsage()) state else state.copy(usage = parsed)
    }

    /**
     * `tool.progress {tool_id, name, progress, total?, percent?, message?}` (Hermes 0.23: an MCP server's progress
     * notification, at most one per 500 ms per call): the running row of that call shows it. A row that is not
     * running (a late frame) is left alone.
     */
    private fun onToolProgress(s: ChatState, p: JsonObject): ChatState {
        val toolId = p.string("tool_id") ?: return s
        val row = s.items.lastOrNull { it is ChatItem.ToolCall && callIdOf(it.id) == toolId } as? ChatItem.ToolCall ?: return s
        if (row.status != ToolStatus.Running) return s
        val done = p["progress"]?.primitive()?.doubleOrNull
        val total = p["total"]?.primitive()?.doubleOrNull
        val percent = p["percent"]?.primitive()?.intOrNull
            ?: if (done != null && total != null && total > 0) (done * 100 / total).toInt() else null
        val progress = ToolProgress(percent?.coerceIn(0, 100), p.string("message")?.trim()?.takeIf { it.isNotEmpty() })
        return s.copy(items = s.items.replace(row) { row.copy(progress = progress) })
    }

    /** `tool.output_risk {tool_id, risk, findings, redacted}`: flags the tool row it names. */
    private fun onOutputRisk(s: ChatState, p: JsonObject): ChatState {
        val toolId = p.string("tool_id") ?: return s
        val row = s.items.lastOrNull { it is ChatItem.ToolCall && callIdOf(it.id) == toolId } as? ChatItem.ToolCall ?: return s
        val findings = (p["findings"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        val risk = ToolRisk(p.string("risk") ?: "low", findings, p.bool("redacted") == true)
        return s.copy(items = s.items.replace(row) { row.copy(risk = risk) })
    }

    /**
     * `subagent.*`: one row per delegated child, keyed by `subagent_id` (else delegation id + task index), updated
     * in place. Children may run in the background after the turn ended, so the agent's status is left alone.
     */
    private fun onSubagent(s: ChatState, type: String, p: JsonObject): ChatState {
        val event = type.removePrefix(SUBAGENT_PREFIX)
        if (event == "text") return s // the child's per-token reply: only for a watch window
        val index = (p["task_index"] as? JsonPrimitive)?.intOrNull ?: 0
        val count = (p["task_count"] as? JsonPrimitive)?.intOrNull ?: 1
        val key = p.string("subagent_id") ?: p.string("delegation_id")?.let { "$it-$index" } ?: return s
        val id = "sub-$key"
        val existing = s.items.firstOrNull { it.id == id } as? ChatItem.Subagent
        val status = when {
            event != "complete" -> existing?.status?.takeIf { it != SubagentStatus.Running } ?: SubagentStatus.Running
            p.string("status")?.lowercase() in SUBAGENT_FAILED -> SubagentStatus.Failed
            else -> SubagentStatus.Done
        }
        val text = (p.string("tool_preview") ?: p.string("text"))?.takeIf { it.isNotBlank() && event != "complete" }
        val row = ChatItem.Subagent(
            id = id,
            goal = p.string("goal") ?: existing?.goal.orEmpty(),
            status = status,
            detail = text ?: existing?.detail,
            summary = p.string("summary") ?: existing?.summary,
            position = if (count > 1) "${index + 1}/$count" else null,
            subagentId = p.string("subagent_id") ?: existing?.subagentId,
            model = p.string("model")?.takeIf { it.isNotBlank() } ?: existing?.model,
            toolCount = (p["tool_count"] as? JsonPrimitive)?.intOrNull ?: existing?.toolCount,
        )
        val items = if (existing != null) s.items.replace(existing) { row } else s.items + row
        return s.copy(items = items)
    }

    /**
     * `subagent.list` rows ([rows]: `subagent_id`, `goal`, `status`, `model`, `tool_count`, `last_tool`): the children
     * Hermes still holds for the live session, read after a bind, because the events a closed or rebound chat missed
     * never come again (sw:2). A child that has a row keeps its goal, progress line, summary and position, takes the
     * roster's model and tool count, and ends when the roster says it ended (a row that already ended stays ended, as in
     * [onSubagent]). A child without a row gets one, last; its progress line is its last tool until its events bring
     * more. Rows the roster does not list are left alone: it may leave out children the events show.
     */
    fun onSubagentRoster(s: ChatState, rows: List<JsonObject>): ChatState {
        var items = s.items
        for (p in rows) {
            val subagentId = p.string("subagent_id")?.takeIf { it.isNotBlank() } ?: continue
            val existing = items.firstOrNull { it is ChatItem.Subagent && (it.id == "sub-$subagentId" || it.subagentId == subagentId) } as? ChatItem.Subagent
            val wire = p.string("status")?.lowercase()
            val status = when {
                existing != null && existing.status != SubagentStatus.Running -> existing.status
                wire == "completed" -> SubagentStatus.Done
                wire in SUBAGENT_FAILED -> SubagentStatus.Failed
                else -> SubagentStatus.Running // running or queued: listed only while Hermes holds it
            }
            val row = ChatItem.Subagent(
                id = existing?.id ?: "sub-$subagentId",
                goal = existing?.goal?.takeIf { it.isNotBlank() } ?: p.string("goal").orEmpty(),
                status = status,
                detail = existing?.detail ?: p.string("last_tool")?.takeIf { it.isNotBlank() },
                summary = existing?.summary,
                position = existing?.position,
                subagentId = subagentId,
                model = p.string("model")?.takeIf { it.isNotBlank() } ?: existing?.model,
                toolCount = (p["tool_count"] as? JsonPrimitive)?.intOrNull ?: existing?.toolCount,
            )
            items = if (existing != null) items.replace(existing) { row } else items + row
        }
        return if (items == s.items) s else s.copy(items = items)
    }

    /**
     * `btw.complete` / `background.complete {task_id, text, question?}`: completes the note of `task_id`, or appends a
     * completed one for a task this app did not start (another client). An empty answer reads "No answer". The status
     * is unchanged.
     */
    private fun onSideComplete(s: ChatState, kind: SideKind, p: JsonObject): ChatState {
        val id = sideId(p.string("task_id")?.takeIf { it.isNotBlank() } ?: return s)
        val existing = s.items.firstOrNull { it.id == id } as? ChatItem.SideNote
        val question = p.string("question")?.takeIf { it.isNotBlank() } ?: existing?.question
        val text = p.string("text")?.takeIf { it.isNotBlank() } ?: "No answer"
        val done = ChatItem.SideNote(id, existing?.kind ?: kind, question, text, pending = false)
        return s.copy(items = if (existing != null) s.items.replace(existing) { done } else s.items + done)
    }

    private fun sideId(taskId: String) = "side-$taskId"

    /**
     * `connection.request {op_id, seq, deadline_at, targets[]}` (or a resume's `pending_connection`, the same
     * payload): appends the operation's card and waits for the user. Unchanged when the payload has no op id or the
     * card is already shown (a replay, or the snapshot of a card the transcript kept).
     */
    fun onConnectionRequest(state: ChatState, payload: JsonObject): ChatState {
        val opId = payload.string("op_id")?.takeIf { it.isNotBlank() } ?: return state
        val id = "conn-$opId"
        if (state.items.any { it.id == id }) return state
        val card = ChatItem.ConnectionRequest(
            id = id,
            opId = opId,
            owner = payload["owner"] as? JsonObject,
            deadlineAt = payload["deadline_at"]?.primitive()?.doubleOrNull ?: 0.0,
            targets = ConnectionAnswers.targets(payload["targets"] as? JsonArray),
            settled = false,
            settledBy = null,
            seq = payload["seq"]?.primitive()?.longOrNull ?: -1,
            suggested = ConnectionAnswers.suggested(payload["display"] as? JsonObject),
        )
        val items = withoutEmptyBubble(state.items) + card
        return state.copy(items = items, status = statusFor(items) ?: AgentStatus.Connection)
    }

    /**
     * `connection.update {op_id, seq, settled, settled_by?, owner, targets[]}`: overlays the full snapshot on the card
     * of `op_id`. A frame for an operation with no card (another session's broadcast) or older than the card's
     * (`seq`) changes nothing. Settlement is final, and it ends the wait.
     */
    private fun onConnectionUpdate(s: ChatState, p: JsonObject, flair: () -> String): ChatState {
        val opId = p.string("op_id") ?: return s
        val card = s.items.firstOrNull { it is ChatItem.ConnectionRequest && it.opId == opId } as? ChatItem.ConnectionRequest
            ?: return s
        val seq = p["seq"]?.primitive()?.longOrNull
        if (seq != null && seq <= card.seq) return s
        val next = card.copy(
            owner = p["owner"] as? JsonObject ?: card.owner,
            deadlineAt = p["deadline_at"]?.primitive()?.doubleOrNull ?: card.deadlineAt,
            targets = (p["targets"] as? JsonArray)?.let(ConnectionAnswers::targets) ?: card.targets,
            settled = card.settled || p.bool("settled") == true,
            settledBy = p.string("settled_by") ?: card.settledBy,
            seq = seq ?: card.seq,
        )
        val items = s.items.replace(card) { next }
        val status = if (next.settled && !card.settled) statusAfterApproval(s.status, items, flair) else s.status
        return s.copy(items = items, status = status)
    }

    /** `connection.respond` answered `settled: true` for [opId]: the card settles (idempotent; the update may beat it). */
    fun onConnectionSettled(state: ChatState, opId: String, flair: () -> String = ThinkingFlair::next): ChatState {
        val card = state.items.firstOrNull { it is ChatItem.ConnectionRequest && it.opId == opId } as? ChatItem.ConnectionRequest
        if (card == null || card.settled) return state
        val items = state.items.replace(card) { card.copy(settled = true) }
        return state.copy(items = items, status = statusAfterApproval(state.status, items, flair))
    }

    /**
     * Connect sent target [name]'s env on operation [opId] ahead of its link: marks it with the card's current seq, so
     * only a newer frame offers the browser leg ([ChatItem.ConnectionRequest.continuesInBrowser]). No card: unchanged.
     */
    fun onConnectionEnvSent(state: ChatState, opId: String, name: String): ChatState =
        updateConnection(state, opId) { it.copy(envSentAt = it.envSentAt + (name to it.seq)) }

    /** The env answer of [onConnectionEnvSent] was not delivered: the mark goes, Connect is the action again. */
    fun onConnectionEnvFailed(state: ChatState, opId: String, name: String): ChatState =
        updateConnection(state, opId) { it.copy(envSentAt = it.envSentAt - name) }

    private fun updateConnection(
        state: ChatState,
        opId: String,
        block: (ChatItem.ConnectionRequest) -> ChatItem.ConnectionRequest,
    ): ChatState {
        val card = state.items.firstOrNull { it is ChatItem.ConnectionRequest && it.opId == opId } as? ChatItem.ConnectionRequest
            ?: return state
        return state.copy(items = state.items.replace(card) { block(card) })
    }

    /**
     * A resume's `todo_state {todos, revision}`: the server's current list, applied like a live snapshot. It replaces
     * the card a rebuild carried over but obeys the revision floor ([ChatState.todoRevision]). Null (no list on the
     * server, or an older Hermes) keeps the card.
     */
    fun onTodoState(state: ChatState, todoState: JsonObject?): ChatState =
        if (todoState == null) state else applyTodos(state, todoState)

    /**
     * A full todo snapshot `{todos[{id, content, status, parent?}], revision}`: replaces the chat's one
     * [ChatItem.Todos] in place when its revision is at least [ChatState.todoRevision] (the highest applied, kept past
     * a clear; both live events and a resume's seed obey it), else appends the card at the end; an empty list removes
     * it. A malformed snapshot (no list, a revision that is not a number)
     * changes nothing; entries without an id are skipped.
     */
    private fun applyTodos(s: ChatState, p: JsonObject): ChatState {
        val list = p["todos"] as? JsonArray ?: return s
        val revisionElement = p["revision"]
        val revision = when {
            revisionElement == null || revisionElement is JsonNull -> 0
            else -> (revisionElement as? JsonPrimitive)?.intOrNull ?: return s
        }
        val existing = s.items.firstOrNull { it is ChatItem.Todos } as? ChatItem.Todos
        // The floor outlives the card: a clear keeps it, so a lower-revision replay (live or a resume's seed) cannot
        // bring a stale list back. Equal revisions apply.
        if (revision < s.todoRevision) return s
        val todos = list.mapNotNull { entry ->
            val o = entry as? JsonObject ?: return@mapNotNull null
            val id = o.string("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            TodoEntry(id, o.string("content").orEmpty(), TodoStatus.of(o.string("status")), o.string("parent")?.takeIf { it.isNotBlank() })
        }
        if (todos.isEmpty()) return s.copy(items = if (existing == null) s.items else s.items - existing, todoRevision = revision)
        val card = ChatItem.Todos(revision = revision, todos = todos)
        return s.copy(items = if (existing != null) s.items.replace(existing) { card } else s.items + card, todoRevision = revision)
    }

    /** "Loading history…", "Loaded 42 messages", or the failure, from `session.resume_progress`. */
    private fun resumeProgressText(p: JsonObject): String? = when (p.string("status")) {
        "loading" -> "Loading history…"
        "complete" -> (p["message_count"] as? JsonPrimitive)?.intOrNull?.let { "Loaded $it ${if (it == 1) "message" else "messages"}" }
        "failed" -> p.string("message") ?: "Couldn’t load the history"
        else -> null
    }

    /**
     * Why a `message.complete {status: "error"}` failed: its `error` (or `message`), else Hermes 1.0's
     * `failure_reason` or `error_surface.code` (`context_overflow`, `disk_full`, …; the gateway's settlement sends no
     * `error`), shown with spaces. Null when it names none.
     */
    private fun failureReason(p: JsonObject): String? =
        p.string("error")?.takeIf { it.isNotBlank() } ?: p.string("message")?.takeIf { it.isNotBlank() }
            ?: (p.string("failure_reason") ?: (p["error_surface"] as? JsonObject)?.string("code"))
                ?.takeIf { it.isNotBlank() }?.replace('_', ' ')

    /**
     * `message.complete.warning`: why the turn ended as it did, as a warning [ChatItem.Notice] below its reply. Hermes
     * sends it for a turn a gateway restart or shutdown cut (it will not run again: send it again), a reply the full
     * disk would not let it save, and a history write that failed.
     */
    private fun withTurnWarning(s: ChatState, p: JsonObject, seq: Long?): ChatState {
        val warning = p.string("warning")?.trim()?.takeIf { it.isNotEmpty() } ?: return s
        return notice(s, seq, warning.removePrefix(WARNING_MARK).removePrefix("\uFE0F").trim(), warning = true)
    }

    /** Abnormal turn end: [abortTurn], then "Something went wrong[: reason]" as the reply. */
    private fun turnFailed(s: ChatState, seq: Long?, reason: String?): ChatState {
        val (counted, id) = nextId(s, seq, "e")
        val text = if (reason.isNullOrBlank()) "Something went wrong" else "Something went wrong: $reason"
        return counted.copy(
            items = abortTurn(counted.items) + ChatItem.AssistantMessage(id, text, streaming = false, reasoning = null),
            status = AgentStatus.Idle,
        )
    }

    /**
     * `reasoning.available {text}`: the reasoning of a model response whose provider did not stream it (Hermes sends
     * it once per response, cut to [REASONING_PREVIEW] characters, and not at all when `reasoning.delta` carried it).
     * It becomes the reasoning of the reply it belongs to, folded like a loaded one, so it is there without a reload;
     * the full text comes with the history. Ignored when the reply already has reasoning, when the turn already
     * shows that reasoning, and when the text is the reply itself (Hermes before 0.23 repeated streamed reasoning
     * and forwarded the answer here; the latter is in `recorded-tool-turn.jsonl`).
     */
    private fun onReasoningAvailable(s: ChatState, p: JsonObject, seq: Long?): ChatState {
        val text = p.string("text")?.trim()?.takeIf { it.isNotEmpty() } ?: return s
        val live = liveAssistant(s.items)
        if (live != null && (!live.reasoning.isNullOrBlank() || live.text.trim().startsWith(text))) return s
        // An older Hermes repeats reasoning it already streamed earlier in the turn.
        val turn = s.items.subList(s.items.indexOfLast { it.startsTurn() } + 1, s.items.size)
        if (turn.any { it is ChatItem.AssistantMessage && it.reasoning?.trim()?.startsWith(text) == true }) return s
        val (opened, bubble) = ensureStreamingAssistant(s, seq)
        val shown = if (text.length >= REASONING_PREVIEW) text + ELLIPSIS else text
        return opened.copy(items = opened.items.replace(bubble) { bubble.copy(reasoning = shown) })
    }

    /**
     * `message.interim {text, already_streamed}`: commentary the agent wrote beside its tool calls. When it was
     * not streamed as `message.delta`s it becomes a completed reply of its own, closing the streaming bubble, so
     * the next tool or reply lands below it. Already-streamed text is in the bubble already, but the interim seals it:
     * Hermes goes on with another model call (a stall nudge, a verify or LSP stop gate) and its reasoning and text
     * are a new segment. The bubble is closed, so they open one of their own instead of running on into it, and
     * `message.complete` (the last call's text) fills that one, not the sealed answer.
     */
    private fun onInterim(s: ChatState, p: JsonObject, seq: Long?): ChatState {
        if ((p["already_streamed"] as? JsonPrimitive)?.booleanOrNull == true) {
            val sealed = liveAssistant(s.items)?.takeIf { it.text.isNotEmpty() } ?: return s
            return s.copy(items = s.items.replace(sealed) { sealed.copy(streaming = false) })
        }
        val text = p.string("text")?.takeIf { it.isNotBlank() } ?: return s
        val live = liveAssistant(s.items)
        if (live != null && live.text.isEmpty()) {
            // A reasoning-only bubble: the interim text is what that reasoning led to.
            return s.copy(items = s.items.replace(live) { live.copy(text = text, streaming = false) })
        }
        val (counted, id) = nextId(s, seq, "i")
        return counted.copy(items = finalizeStreaming(counted.items) + ChatItem.AssistantMessage(id, text, streaming = false, reasoning = null))
    }

    private fun onMessageStart(s: ChatState, seq: Long?, flair: () -> String): ChatState {
        val (counted, id) = nextId(s, seq, "a")
        val status = s.status as? AgentStatus.Thinking ?: AgentStatus.Thinking(flair())
        return counted.copy(
            items = finalizeStreaming(counted.items).filterNot { it is ChatItem.Thinking } +
                ChatItem.AssistantMessage(id, text = "", streaming = true, reasoning = null),
            status = status,
        )
    }

    private fun onMessageComplete(s: ChatState, p: JsonObject, seq: Long?): ChatState {
        val final = stripControlToken(p.string("text").orEmpty())
        val current = liveAssistant(s.items)
        // The final repeats a reply this turn already shows: it settles where it is, never painted a second time.
        if (final.isNotEmpty() && current?.text.isNullOrEmpty() && alreadyShown(s.items, final, p, bubbleOpen = current != null)) {
            return s.copy(items = finalizeStreaming(s.items), status = AgentStatus.Idle)
        }
        if (current != null) {
            val items = s.items.replace(current) { current.copy(text = final.ifEmpty { current.text }, streaming = false) }
            return s.copy(items = items, status = AgentStatus.Idle)
        }
        // The streaming bubble (if any) sits above a tool/approval: close it and put the reply below.
        if (final.isEmpty()) return s.copy(items = finalizeStreaming(s.items), status = AgentStatus.Idle)
        val (opened, fresh) = ensureStreamingAssistant(s, seq)
        return opened.copy(
            items = opened.items.replace(fresh) { fresh.copy(text = final, streaming = false) },
            status = AgentStatus.Idle,
        )
    }

    /**
     * Whether a turn end's [final] text is a reply of this turn already on screen. Hermes says so with
     * `response_reused` (the line the model wrote beside a housekeeping call such as `memory` or `todo`, kept as the
     * final when the follow-up call returned nothing) or `response_previewed` (a sealed interim); the bubble may sit
     * above that tool row. Without a flag only the turn's last text bubble counts, with no bubble open ([bubbleOpen]:
     * a `message.start` since, maybe another turn's) and nothing after it but side rows (an interim sealed it): equal
     * text across a tool row may be the model saying it twice.
     */
    private fun alreadyShown(items: List<ChatItem>, final: String, p: JsonObject, bubbleOpen: Boolean): Boolean {
        val text = final.trim()
        val turnStart = items.indexOfLast { it.startsTurn() } + 1
        val shown = (turnStart until items.size).lastOrNull { (items[it] as? ChatItem.AssistantMessage)?.text?.trim() == text }
            ?: return false
        if (p.bool("response_reused") == true || p.bool("response_previewed") == true) return true
        if (bubbleOpen) return false
        return items.subList(shown + 1, items.size).none {
            it is ChatItem.ToolCall || it.isRequest() || (it as? ChatItem.AssistantMessage)?.text?.isNotEmpty() == true
        }
    }

    /**
     * `message.complete.persisted_turn`: the turn's committed rows. The turn's user message is the sent one (neither
     * queued nor failed) that already has `user_row_id`, else the last sent one with no row yet; with neither nothing
     * is bound (a later send that ran at once and bound its own row before this end arrived is never taken for it).
     * `user_row_id` goes to that message when it has none yet; `final_assistant_row_id` to the last assistant message
     * between it and the next sent user message (the reply of this turn by its own position, never an older one when
     * the turn ended without text). They let a live turn be edited or regenerated without reloading the history.
     * `user_row_ids` (the turn's row, then one per steer it read) gives the steer bubbles of the turn their rows, so a
     * rebuild from history keeps them.
     */
    private fun withPersistedTurn(s: ChatState, turn: JsonObject?): ChatState {
        if (turn == null) return s
        fun long(key: String) = (turn[key] as? JsonPrimitive)?.longOrNull
        val items = s.items.toMutableList()
        val userRow = long("user_row_id")
        val userIndex = turnUserIndex(items, userRow) ?: return s
        val user = items[userIndex] as ChatItem.UserMessage
        if (userRow != null && user.rowId == null) items[userIndex] = user.copy(rowId = userRow)
        val nextUser = (userIndex + 1 until items.size).firstOrNull { items[it].startsTurn() } ?: items.size
        val replyIndex = (userIndex + 1 until nextUser).lastOrNull { items[it] is ChatItem.AssistantMessage }
        val reply = replyIndex?.let { items[it] as ChatItem.AssistantMessage }
        val replyRow = long("final_assistant_row_id")
        if (reply != null && replyRow != null && !reply.streaming) items[replyIndex] = reply.copy(rowId = replyRow)
        // `user_row_ids`: the turn's user rows in order, its own first and then each steer it read.
        val steerRows = (turn["user_row_ids"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.longOrNull }.drop(1)
        // Only a steer the agent read has a row; one still waiting was not delivered in this turn.
        val steers = (userIndex + 1 until nextUser).filter { (items[it] as? ChatItem.UserMessage)?.let { m -> m.steer && !m.steerWaiting } == true }
        if (steers.size == steerRows.size) {
            steers.zip(steerRows).forEach { (i, row) -> items[i] = (items[i] as ChatItem.UserMessage).let { it.copy(rowId = it.rowId ?: row) } }
        }
        return if (items == s.items) s else s.copy(items = items)
    }

    /** The index of the turn's user message for [withPersistedTurn]: the sent one with [userRow], else the last unbound one. */
    private fun turnUserIndex(items: List<ChatItem>, userRow: Long?): Int? {
        fun rowOf(i: Int) = (items[i] as ChatItem.UserMessage).rowId
        val sent = items.indices.filter { items[it].startsTurn() }
        return (if (userRow != null) sent.lastOrNull { rowOf(it) == userRow } else null) ?: sent.lastOrNull { rowOf(it) == null }
    }

    /** `args.image_url` of a `vision_analyze` call (the image it looked at), kept as sent; null for any other tool. */
    private fun visionImageUrl(name: String, args: JsonObject?): String? =
        if (name != VISION_TOOL) null else (args?.get("image_url") as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun onToolStart(s: ChatState, p: JsonObject): ChatState {
        val name = p.string("name") ?: "tool"
        val toolId = p.string("tool_id") ?: return s.copy(status = AgentStatus.Tool(humanName(name)))
        val (existing, id) = toolRow(s.items, toolId)
        val running = ChatItem.ToolCall(
            id = id,
            name = name,
            context = p.string("context"),
            args = p["args"] as? JsonObject,
            status = ToolStatus.Running,
            output = null,
            exitCode = null,
            durationS = null,
            imageUrl = visionImageUrl(name, p["args"] as? JsonObject),
        )
        val items = if (existing != null) s.items.replace(existing) { running } else withoutEmptyBubble(s.items) + running
        return s.copy(items = items, status = AgentStatus.Tool(humanName(name)))
    }

    /**
     * The row a `tool_id` event is about, and the id its row has (or gets). It is the last row of that call id, unless
     * that row belongs to an earlier turn and is finished: a provider that numbers its calls per reply (`terminal:0`)
     * reuses ids, and the new call must not overwrite the old turn's row far above. It then gets a row of its own
     * ([occurrenceId], the same numbering [fromHistory] gives the stored rows).
     */
    private fun toolRow(items: List<ChatItem>, toolId: String): Pair<ChatItem.ToolCall?, String> {
        val rows = items.withIndex().filter { (_, it) -> it is ChatItem.ToolCall && callIdOf(it.id) == toolId }
        val last = rows.lastOrNull() ?: return null to toolId
        val row = last.value as ChatItem.ToolCall
        val turnStart = items.indexOfLast { it.startsTurn() } + 1
        return if (row.status != ToolStatus.Running && last.index < turnStart) null to occurrenceId(toolId, rows.size + 1) else row to row.id
    }

    /**
     * [items] without the empty bubble `message.start` opened, when it is still the one new text would flow into. A
     * tool row or a request card about to be appended would block it, and it shows a caret line: left in place it sat
     * above the tool rows for the whole tool phase and was dropped when the reply began, which moved every tool row
     * up by a line (each turn, on a model that streams no reasoning). Dropped here instead, the new row takes its
     * place at the end and nothing above moves.
     */
    private fun withoutEmptyBubble(items: List<ChatItem>): List<ChatItem> {
        val live = liveAssistant(items)?.takeIf { it.text.isEmpty() && it.reasoning.isNullOrEmpty() } ?: return items
        return items.filterNot { it === live }
    }

    /**
     * `tool.complete`. Failed ⇔ `result.error` truthy, `result.success == false`, a non-zero `result.exit_code`, or
     * `is_error: true` (any one: tools report failure differently). A terminal command the user stopped (exit 130
     * whose last line is [INTERRUPT_MARKER], with no truthy `result.error`) is [ToolStatus.Interrupted] instead, its
     * partial output kept without that final line; a truthy error wins over the marker (Failed, output kept whole).
     * Hermes 0.23 sends `result` as an object; Hermes 1.0's gateway sends it as that object's JSON text (and
     * `is_error` beside it), which is read the same way.
     */
    private fun onToolComplete(s: ChatState, p: JsonObject, flair: () -> String): ChatState {
        val toolId = p.string("tool_id") ?: return s
        val result = p["result"] as? JsonObject ?: (p["result"] as? JsonPrimitive)?.takeIf { it.isString }?.let {
            runCatching { Json.parseToJsonElement(it.content) as? JsonObject }.getOrNull()
        }
        val exitCode = result?.get("exit_code")?.primitive()?.intOrNull
        val rawOutput = result?.get("output")?.asText()
        val lines = rawOutput?.trimEnd()?.lines()
        val error = result?.get("error").truthy()
        val interrupted = exitCode == INTERRUPTED_EXIT && lines?.last() == INTERRUPT_MARKER && !error
        val failed = error || p.bool("is_error") == true ||
            (result?.get("success") as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull == false ||
            (exitCode != null && exitCode != 0)
        val output = if (interrupted) {
            lines!!.dropLast(1).joinToString("\n").trimEnd()
        } else {
            // Not only `result.output` (the terminal's shape): every tool's own text field, or the result itself.
            ToolOutput.text(p["result"])
        }
        val (existing, id) = toolRow(s.items, toolId)
        val base = existing ?: ChatItem.ToolCall(
            id = id,
            name = p.string("name") ?: "tool",
            context = p.string("context"),
            args = p["args"] as? JsonObject,
            status = ToolStatus.Running,
            output = null,
            exitCode = null,
            durationS = null,
        )
        val done = base.copy(
            imageUrl = base.imageUrl ?: visionImageUrl(base.name, p["args"] as? JsonObject),
            status = when {
                interrupted -> ToolStatus.Interrupted
                failed -> ToolStatus.Failed
                else -> ToolStatus.Done
            },
            output = output,
            exitCode = exitCode,
            durationS = p["duration_s"]?.primitive()?.doubleOrNull,
            outputPending = false,
            progress = null,
        )
        val items = if (existing != null) s.items.replace(existing) { done } else withoutEmptyBubble(s.items) + done
        // The agent reads a waiting steer after its tool calls, before it asks the model again.
        val read = items.map { if (it is ChatItem.UserMessage && it.steerWaiting) it.copy(steerWaiting = false) else it }
        val completed = s.copy(items = read, status = AgentStatus.Thinking(flair()))
        // The todo tool's completion mirrors the list's snapshot at the payload's top level (as `todo.updated` does).
        return if (p["todos"] is JsonArray) applyTodos(completed, p) else completed
    }

    // ---- server requests ----------------------------------------------------------------------

    private fun reduceServerRequest(state: ChatState, req: Frame.ServerRequest): ChatState {
        val secret = SecretKind.of(req.method)
        if (req.method != APPROVAL && req.method != CLARIFY && secret == null) return state
        if (!isForUs(state, req.params.string("session_id").orEmpty())) return state
        if (state.items.any { it.id == req.id }) return state
        if (secret != null) {
            val subject = when (secret) {
                SecretKind.Sudo -> req.params.string("command")
                SecretKind.Secret -> req.params.string("env_var")
                SecretKind.VaultUnlock -> req.params.string("display_name") ?: req.params.string("backend")
                SecretKind.VaultCode -> req.params.string("site")
                SecretKind.VaultSaveLogin -> req.params.string("site")?.takeIf { it.isNotBlank() } ?: req.params.string("origin")
            }
            val prompt = when (secret) {
                SecretKind.VaultCode -> req.params.string("hint")
                SecretKind.VaultSaveLogin -> null
                else -> req.params.string("prompt")
            }
            val card = ChatItem.SecretPrompt(
                id = req.id,
                kind = secret,
                subject = subject.orEmpty(),
                prompt = prompt?.takeIf { it.isNotBlank() },
                answered = false,
                origin = if (secret == SecretKind.VaultSaveLogin) req.params.string("origin")?.takeIf { it.isNotBlank() } else null,
            )
            val items = withoutEmptyBubble(state.items) + card
            return state.copy(items = items, status = statusFor(items) ?: AgentStatus.Secret(secret))
        }
        if (req.method == CLARIFY) {
            val questions = ClarifyAnswers.questions(req.params).takeIf { it.isNotEmpty() } ?: return state
            val card = ChatItem.Clarify(id = req.id, questions = questions, answered = false)
            val items = withoutEmptyBubble(state.items) + card
            return state.copy(items = items, status = statusFor(items) ?: AgentStatus.Question)
        }
        // The server lists the offered scopes in `choices`; without it, derive them as it does
        // (tui_gateway/server.py `_approval_request_payload`).
        val choices = (req.params["choices"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        val smartDenied = req.params.bool("smart_denied") == true
        val allowSession = choices?.contains("session") ?: (!smartDenied && req.params.bool("allow_session") != false)
        val allowAlways = choices?.contains("always") ?: (allowSession && req.params.bool("allow_permanent") != false)
        val card = ChatItem.Approval(
            id = req.id,
            requestId = req.params.string("request_id").orEmpty(),
            command = req.params.string("command").orEmpty(),
            toolName = req.params.string("tool_name").orEmpty(),
            answered = false,
            allowSession = allowSession,
            allowAlways = allowAlways,
            description = req.params.string("description")?.takeIf { it.isNotBlank() },
        )
        val items = withoutEmptyBubble(state.items) + card
        return state.copy(items = items, status = statusFor(items) ?: AgentStatus.Approval)
    }

    // ---- helpers ------------------------------------------------------------------------------

    private fun isForUs(state: ChatState, sessionId: String): Boolean =
        state.liveSessionId == null || sessionId.isEmpty() || sessionId == state.liveSessionId

    /**
     * Approval while an approval waits, else Secret while a masked prompt waits, else Question for a clarify, else
     * Connection for an open connection operation, else null.
     */
    private fun statusFor(items: List<ChatItem>): AgentStatus? {
        if (items.any { it is ChatItem.Approval && !it.answered }) return AgentStatus.Approval
        items.lastOrNull { it is ChatItem.SecretPrompt && !it.answered }?.let {
            return AgentStatus.Secret((it as ChatItem.SecretPrompt).kind)
        }
        if (items.any { it is ChatItem.Clarify && !it.answered }) return AgentStatus.Question
        if (items.any { it is ChatItem.ConnectionRequest && !it.settled }) return AgentStatus.Connection
        return null
    }

    /** After an approval, clarify or masked prompt is answered or withdrawn: keep waiting while others are pending. */
    private fun statusAfterApproval(current: AgentStatus, items: List<ChatItem>, flair: () -> String): AgentStatus =
        statusFor(items) ?: if (current.awaitsUser) AgentStatus.Thinking(flair()) else current

    /** A card the user answers: approval, clarify, masked prompt or connection operation. */
    private fun ChatItem.isRequest(): Boolean =
        this is ChatItem.Approval || this is ChatItem.Clarify || this is ChatItem.SecretPrompt || this is ChatItem.ConnectionRequest

    /** A request card ([isRequest]) that is already answered, or settled for a connection operation. */
    private fun ChatItem.isAnswered(): Boolean = when (this) {
        is ChatItem.Approval -> answered
        is ChatItem.Clarify -> answered
        is ChatItem.SecretPrompt -> answered
        is ChatItem.ConnectionRequest -> settled
        else -> false
    }

    /**
     * The streaming assistant item that new text may still flow into: the last streaming one,
     * provided no tool call or request card (approval, clarify, masked prompt) was appended after it (that would reorder the turn).
     * Side notes and subagent rows run detached from the turn and never block it.
     */
    private fun liveAssistant(items: List<ChatItem>): ChatItem.AssistantMessage? {
        val index = items.indexOfLast { it is ChatItem.AssistantMessage && it.streaming }
        if (index < 0) return null
        val blocked = items.subList(index + 1, items.size).any { it is ChatItem.ToolCall || it.isRequest() }
        return if (blocked) null else items[index] as ChatItem.AssistantMessage
    }

    /**
     * The item new assistant output goes into. When the streaming bubble is blocked by a later tool
     * or approval, it is closed where it is and a fresh one is appended below. A blocked bubble with
     * no text (reasoning only) stays put as the reasoning that led to that tool: the transcript keeps
     * arrival order (reasoning, tool, reasoning, tool, reply), as the history rows and the TUI's
     * segments do. Moving it below the tool made every tool row appear to hop above the reasoning.
     */
    private fun ensureStreamingAssistant(s: ChatState, seq: Long?): Pair<ChatState, ChatItem.AssistantMessage> {
        liveAssistant(s.items)?.let { return s to it }
        val (counted, id) = nextId(s.copy(items = finalizeStreaming(s.items)), seq, "a")
        val item = ChatItem.AssistantMessage(id, text = "", streaming = true, reasoning = null)
        return counted.copy(items = counted.items + item) to item
    }

    /**
     * Whether [item]'s reasoning shows in full: only when the user opened it. Folded, it still shows a few lines
     * (the newest while it streams, the first once done), so it neither hides nor pushes the reply down the page.
     */
    fun reasoningOpen(state: ChatState, item: ChatItem.AssistantMessage): Boolean =
        state.reasoningOpen[item.id] ?: false

    /** The user tapped a folded step group ([TranscriptRows]): opens it, or folds it again. */
    fun toggleSteps(state: ChatState, id: String): ChatState =
        state.copy(openSteps = if (id in state.openSteps) state.openSteps - id else state.openSteps + id)

    /** The user tapped the reasoning header of [id]: flips it from whatever it currently shows. Never auto-closes. */
    fun toggleReasoning(state: ChatState, id: String): ChatState {
        val item = state.items.firstOrNull { it.id == id } as? ChatItem.AssistantMessage ?: return state
        return state.copy(reasoningOpen = state.reasoningOpen + (id to !reasoningOpen(state, item)))
    }

    /**
     * Abnormal turn end: close streams, fail running tools, drop approvals, questions and prompts nobody answered, and
     * settle open connection cards (the operation ended with the turn; the server's own frame may never come).
     */
    private fun abortTurn(items: List<ChatItem>): List<ChatItem> =
        finalizeStreaming(items).mapNotNull { item ->
            when {
                item is ChatItem.ToolCall && item.status == ToolStatus.Running -> item.copy(status = ToolStatus.Failed)
                item is ChatItem.Approval && !item.answered -> null
                item is ChatItem.Clarify && !item.answered -> null
                item is ChatItem.SecretPrompt && !item.answered -> null
                item is ChatItem.ConnectionRequest && !item.settled -> item.copy(settled = true)
                else -> item
            }
        }

    /** Ends every in-flight assistant item, dropping ones that never received any content. */
    private fun finalizeStreaming(items: List<ChatItem>): List<ChatItem> =
        items.mapNotNull { item ->
            when {
                item !is ChatItem.AssistantMessage || !item.streaming -> item
                item.text.isEmpty() && item.reasoning.isNullOrEmpty() -> null
                else -> item.copy(streaming = false)
            }
        }

    /**
     * `"<prefix>-<seq>"` when the event has a seq not taken yet, else `"<prefix>-l<n>"` from the local counter,
     * skipping any `n` a row already has (rows a rebuild carried, or a counter restored with an older state): the id
     * is the transcript list's key, and a duplicate crashes it.
     */
    private fun nextId(s: ChatState, seq: Long?, prefix: String): Pair<ChatState, String> {
        if (seq != null && s.items.none { it.id == "$prefix-$seq" }) return s to "$prefix-$seq"
        var n = s.localCounter
        do { n++ } while (s.items.any { it.id == "$prefix-l$n" })
        return s.copy(localCounter = n) to "$prefix-l$n"
    }

    private inline fun <T : ChatItem> List<ChatItem>.replace(target: T, transform: () -> ChatItem): List<ChatItem> =
        map { if (it === target) transform() else it }

    private fun JsonElement.primitive(): JsonPrimitive? = this as? JsonPrimitive

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull

    private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull

    /** Python truthiness of a result field: null, false, 0, "" and empty containers are false. */
    private fun JsonElement?.truthy(): Boolean = when (this) {
        null, is JsonNull -> false
        is JsonObject -> isNotEmpty()
        is JsonArray -> isNotEmpty()
        is JsonPrimitive -> when {
            isString -> content.isNotEmpty()
            booleanOrNull != null -> booleanOrNull!!
            else -> doubleOrNull?.let { it != 0.0 } ?: true
        }
    }

    private fun JsonElement.asText(): String? = when (this) {
        is JsonNull -> null
        is JsonPrimitive -> contentOrNull
        else -> toString()
    }
}
