package app.tsukaima.ui.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import app.tsukaima.data.gateway.GatewaySession
import app.tsukaima.data.gateway.RewoundThenFailed
import app.tsukaima.data.gateway.RpcException
import app.tsukaima.domain.chat.AgentStatus
import app.tsukaima.domain.chat.ChatItem
import app.tsukaima.domain.chat.ChatReducer

/**
 * Edit and Regenerate for [ChatViewModel]. Both rewind the transcript to a persisted user row and send a turn in
 * its place (`prompt.submit` with `truncate_before_row_id`): the later turns are dropped and the new bubble sits
 * where the old one was. The rewind is applied at once (the turn's events may arrive before the RPC returns) and
 * undone if the server refuses it ([failed]).
 *
 * Edit restores only the message's text: attachments it was sent with are not put back in the composer (the
 * caption says so). The text typed before the Edit is kept aside ([ChatUiState.draftBeforeEdit]) and comes back
 * when the edit is cancelled or sent. Chips already in the composer stay there and go with the edit: queued images
 * sit on the server for the next turn, so they could not be held back from it anyway.
 *
 * Regenerate replays what was submitted ([ChatItem.UserMessage.promptText]), so `@file:` refs ride along; a send
 * that queued images is not offered, since the server consumed them.
 *
 * [forgetFailed] drops the Retry state of failed bubbles a successful rewind removed; [reload] replaces the
 * transcript with the stored history (after a cut the server applied but could not follow with the new turn).
 */
internal class ChatEdits(
    private val session: GatewaySession,
    private val backend: ChatBackend,
    private val scope: CoroutineScope,
    private val state: MutableStateFlow<ChatUiState>,
    private val attachments: ChatAttachments,
    private val flair: () -> String,
    private val forgetFailed: (Set<String>) -> Unit,
    private val reload: suspend (live: String) -> Unit,
    private val nextLocalId: () -> String,
) {
    /**
     * "Edit" on user message [id]: its text goes into the composer and the next send replaces it. What was typed
     * before is kept aside (a second Edit keeps the draft from before the first).
     */
    fun edit(id: String) {
        state.update { it.copy(messageMenu = null) }
        val item = state.value.chat.items.firstOrNull { it.id == id } as? ChatItem.UserMessage ?: return
        val row = item.rowId?.takeIf { !item.failed } ?: return
        state.update {
            it.copy(
                input = item.text, pendingEdit = row, editDropsAttachments = item.attachments.isNotEmpty(),
                draftBeforeEdit = if (it.pendingEdit != null) it.draftBeforeEdit else it.input,
            )
        }
    }

    /** A tap on the "Editing" caption: leaves edit mode and puts back what the composer held before the edit. */
    fun cancel() = state.update {
        if (it.pendingEdit == null) it else it.copy(input = it.draftBeforeEdit.orEmpty(), pendingEdit = null, editDropsAttachments = false, draftBeforeEdit = null)
    }

    /**
     * A new live session: an edit of the old session's row can no longer be sent, so the text stays as a draft
     * (under the one from before the edit).
     */
    fun onLiveChanged() = state.update {
        if (it.pendingEdit == null) it else it.copy(input = withDraft(it.draftBeforeEdit, it.input), pendingEdit = null, editDropsAttachments = false, draftBeforeEdit = null)
    }

    /** Send while editing row [row]: [text] and the composer's ready attachments replace that message. */
    fun send(live: String, text: String, row: Long) {
        if (!rewindable(state.value)) return backend.toast(WAIT)
        rewind(live, text, attachments.takeReady(), row, fromComposer = true)
    }

    /** "Regenerate" on reply [assistantId]: sends what its user message submitted again, in its place. */
    fun regenerate(assistantId: String) {
        state.update { it.copy(messageMenu = null) }
        val s = state.value
        val user = regenerateSource(s.chat.items, assistantId) ?: return
        if (!rewindable(s)) return
        val live = s.chat.liveSessionId ?: return backend.toast("Still connecting to Hermes")
        rewind(
            live, user.text, emptyList(), user.rowId ?: return, fromComposer = false,
            prompt = user.promptText, shownAttachments = user.attachments,
        )
    }

    private fun rewind(
        live: String, text: String, sent: List<PendingAttachment>, row: Long, fromComposer: Boolean, prompt: String? = null,
        shownAttachments: List<String> = sent.map(PendingAttachment::name),
    ) {
        val localId = nextLocalId()
        val before = state.value
        val promptText = prompt ?: Attachments.promptText(text, sent)
        state.update {
            val cut = ChatReducer.onTruncated(it.chat, row)
            val chat = ChatReducer.onSubmitted(
                cut, text, localId, flair, shownAttachments,
                promptText = promptText, imagesSent = sent.any { a -> a.queued }, now = WallClock.now(),
            )
            if (fromComposer) {
                it.copy(chat = chat, input = it.draftBeforeEdit.orEmpty(), pendingEdit = null, editDropsAttachments = false, draftBeforeEdit = null)
            } else {
                it.copy(chat = chat)
            }
        }
        val droppedFailed = before.chat.items
            .filter { it is ChatItem.UserMessage && it.failed && state.value.chat.items.none { kept -> kept.id == it.id } }
            .map { it.id }.toSet()
        scope.launch {
            try {
                val r = session.submit(live, promptText, truncateBeforeRowId = row)
                attachments.sent(sent)
                if (droppedFailed.isNotEmpty()) forgetFailed(droppedFailed)
                state.update { it.copy(chat = ChatReducer.onSubmitAccepted(it.chat, localId, r.userRowId, r.survivorUserRowIds)) }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                failed(e, live, localId, before, text, sent, row, fromComposer)
            }
        }
    }

    /**
     * A refused rewind. Storage failures (5070–5072) come after the server archived the cut rows, so the history is
     * reloaded; anything else changed nothing there, so the transcript snapshot comes back, with what arrived during
     * the request ([afterRefusal]; unless a rebuild from history replaced it meanwhile). An edit keeps its text and
     * attachments in the composer, and its row unless the row is gone (4018; on Hermes 1.0 `invalid_params` naming
     * `target_message_id`, see [REFUSED]) or the composer was changed since the rewind put the draft back. The draft
     * goes aside again, or above the text when edit mode ends (what was typed meanwhile stays in the composer then,
     * the edit's text under it).
     *
     * Hermes 1.0 cuts with its own call before the submit ([RewoundThenFailed]): the cut stands and the target row is
     * gone with it, so the cut transcript stays (without the unsent bubble), the history is reloaded, and the text
     * goes into the composer as a plain new message, a regenerated one too.
     */
    private suspend fun failed(
        e: Exception, live: String, localId: String, before: ChatUiState, text: String, sent: List<PendingAttachment>,
        row: Long, fromComposer: Boolean,
    ) {
        if (e is RewoundThenFailed) return cutThenFailed(e, live, localId, text, sent, fromComposer)
        val code = (e as? RpcException)?.code
        // Hermes 1.0's `rewind` refuses with 4001 and the reason as the message; `data` names the check and why.
        val reason = e.message.takeIf { code == REFUSED }
        val data = (e as? RpcException)?.data as? JsonObject
        val archived = code in STORAGE_FAILURES
        val busy = code == SESSION_BUSY || reason == "session_busy"
        val gone = code == TARGET_GONE || (reason == "invalid_params" && data.string("field") == "target_message_id")
        val compacted = gone && data.string("detail")?.startsWith("compacted:") == true
        state.update { s ->
            val rewound = !archived && s.chat.items.any { it.id == localId }
            val items = if (rewound) afterRefusal(before.chat.items, s.chat.items, localId) else s.chat.items
            val status = if (s.chat.status == AgentStatus.Offline) AgentStatus.Offline else AgentStatus.Idle
            val restored = s.copy(chat = s.chat.copy(items = items, status = status))
            if (!fromComposer) return@update restored
            // Typed since the rewind put the draft back: Editing is not re-armed over that text (a send would
            // replace the old message with it); the edit's text goes under it as a plain new message.
            val typed = s.input != before.draftBeforeEdit.orEmpty()
            val keepRow = !archived && !gone && !typed
            restored.copy(
                input = if (keepRow) text else withDraft(s.input, text),
                pendingEdit = row.takeIf { keepRow },
                editDropsAttachments = before.editDropsAttachments && keepRow,
                draftBeforeEdit = s.input.takeIf { keepRow },
            )
        }
        if (fromComposer) {
            attachments.restore(sent)
            attachments.onLiveSession(live)
        }
        if (archived) reload(live)
        val what = if (fromComposer) "Couldn’t edit the message" else "Couldn’t regenerate the reply"
        backend.toast(
            when {
                busy && data.string("field") == "compression" -> "Wait for the compaction to finish"
                busy -> WAIT
                compacted && fromComposer -> "That message was summarized when the chat was compacted — send it as a new message or cancel"
                compacted -> "$what: that message was summarized when the chat was compacted"
                gone && fromComposer -> "That message is gone — send it as a new message or cancel"
                archived -> e.message ?: "$what: storage error"
                else -> "$what: ${reason?.let { data.string("detail") } ?: e.message ?: "gateway error"}"
            },
        )
    }

    /** [failed] after a cut the server kept ([RewoundThenFailed]): nothing to restore, the text is not lost. */
    private suspend fun cutThenFailed(
        e: RewoundThenFailed, live: String, localId: String, text: String, sent: List<PendingAttachment>, fromComposer: Boolean,
    ) {
        state.update { s ->
            val status = if (s.chat.status == AgentStatus.Offline) AgentStatus.Offline else AgentStatus.Idle
            val cut = s.copy(chat = s.chat.copy(items = s.chat.items.filter { it.id != localId }, status = status), input = withDraft(s.input, text))
            if (fromComposer) cut.copy(pendingEdit = null, editDropsAttachments = false, draftBeforeEdit = null) else cut
        }
        if (fromComposer) {
            attachments.restore(sent)
            attachments.onLiveSession(live)
        }
        reload(live)
        val what = if (fromComposer) "Couldn’t send the edited message" else "Couldn’t regenerate the reply"
        backend.toast("$what: ${e.message ?: "gateway error"}. The later turns are gone; the text is in the composer")
    }

    companion object {
        private const val WAIT = "Wait for the reply to finish"

        /**
         * Hermes 1.0: every refusal of the state authority, with the reason as the message. The `rewind` mutation's:
         * `session_busy` (a turn is still settling; `field: compression` while a compaction holds the session) and
         * `invalid_params` with `field: target_message_id` (the row is gone; `detail` starts `compacted:` when a
         * compaction summarized it).
         */
        private const val REFUSED = 4001

        /** `prompt.submit`: a turn (or a subagent) is still running. */
        private const val SESSION_BUSY = 4009

        /** `prompt.submit`: the truncation target is no longer in the session history. */
        private const val TARGET_GONE = 4018

        /** `prompt.submit`: session storage failed after the cut was written (disk full, write error, unavailable). */
        private val STORAGE_FAILURES = 5070..5072

        /** A string member of a refusal's `error.data`, null when absent or not a string. */
        private fun JsonObject?.string(key: String): String? =
            (this?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

        /** [text] left in the composer when edit mode ends, after the [draft] from before the edit (if any). */
        fun withDraft(draft: String?, text: String): String {
            val kept = draft?.takeIf { it.isNotBlank() } ?: return text
            return if (text.isBlank()) kept else kept + "\n\n" + text
        }

        /**
         * The transcript after a refused rewind: the pre-rewind snapshot [before], each item in the version [now] holds
         * (a side note may have completed meanwhile), then the items that arrived during the request (in [now] but not
         * in [before], in their order), without the rewind's own bubble [localId].
         */
        fun afterRefusal(before: List<ChatItem>, now: List<ChatItem>, localId: String): List<ChatItem> {
            val current = now.associateBy { it.id }
            val kept = before.mapTo(HashSet()) { it.id }
            return before.map { current[it.id] ?: it } + now.filter { it.id !in kept && it.id != localId }
        }

        /**
         * The user message reply [assistantId] answers: the nearest user message above it that started a turn (a steer
         * did not), if it has a persisted row and did not queue images (else null: rewinding to an older row would
         * drop that message too).
         */
        fun regenerateSource(items: List<ChatItem>, assistantId: String): ChatItem.UserMessage? {
            val index = items.indexOfFirst { it.id == assistantId && it is ChatItem.AssistantMessage }
            if (index < 0) return null
            val user = items.subList(0, index).lastOrNull { it is ChatItem.UserMessage && !it.steer } as? ChatItem.UserMessage
            return user?.takeIf { it.rowId != null && !it.failed && !it.imagesSent }
        }

        /**
         * A rewind needs Hermes reachable, a writable chat, no turn running or waiting on the user, and no queued send
         * waiting (between turns the server is about to run it).
         */
        fun rewindable(s: ChatUiState): Boolean =
            s.writable && !s.compacting && (s.chat.status == AgentStatus.Idle || s.chat.status == AgentStatus.Stopped) &&
                s.chat.items.none { it is ChatItem.UserMessage && it.queued }
    }
}
