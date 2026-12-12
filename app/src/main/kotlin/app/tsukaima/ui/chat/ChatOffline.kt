package app.tsukaima.ui.chat

import app.tsukaima.data.ChatStore
import app.tsukaima.domain.chat.ChatItem
import app.tsukaima.domain.chat.OutboxMessage
import app.tsukaima.domain.chat.SavedChat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The chat without Hermes: the transcript saved on the phone, the composer's draft, and the messages written offline
 * (the outbox). [key] names the chat in the store: its stored session id, or [app.tsukaima.data.ChatStore.NEW_CHAT]
 * until a new chat first binds one ([rekey]).
 *
 * An offline message waits [app.tsukaima.data.prefs.Settings.offlineSendMinutes] for the connection. Back in time,
 * it is sent like a typed one ([deliver]); too late, it returns to the composer as a draft, because a message that
 * starts an agent turn long after it was written may no longer be meant. The wait counts from when it was written
 * and survives the app being closed; only an open chat sends, so a message whose chat stays closed becomes a draft.
 */
internal class ChatOffline(
    private val backend: ChatBackend,
    private val scope: CoroutineScope,
    private val state: MutableStateFlow<ChatUiState>,
    private var key: String,
    private val deliver: (String) -> Boolean,
    private val nextId: () -> String,
) {
    private val store get() = backend.store
    private val timers = mutableMapOf<String, Job>()
    private val minutes get() = state.value.offlineSendMinutes

    /** The last outbox write: each waits for it, so the snapshots land in the order taken ([persist]). */
    private var outboxWrite: Job? = null

    /** [start]'s load: [rekey] waits for it, so what the phone kept under the old key is read before it is forgotten. */
    private var loading: Job? = null

    /**
     * Loads what the phone kept for this chat: the draft (unless the composer already has text), the waiting
     * messages (those past their wait go to the composer), and with [transcript] the saved copy, shown until
     * Hermes' history replaces it. Nothing is shown over a transcript that is already there.
     */
    fun start(transcript: Boolean) {
        loading = scope.launch {
            val at = key // read once: a [rekey] meanwhile must not split the draft and the outbox between two keys
            store.draft(at)?.takeIf { it.isNotBlank() }?.let { draft ->
                state.update { if (it.input.isEmpty()) it.copy(input = draft) else it }
            }
            val kept = store.outbox(at)
            if (kept.isNotEmpty()) {
                state.update { it.copy(outbox = kept) }
                // One whose wait ran out while the app was closed is a draft again, without a word; the rest wait on.
                val now = WallClock.now()
                kept.forEach { m -> if (minutes <= 0 || now >= SavedChat.expiresAt(m, minutes)) toComposer(m.id) else arm(m) }
            }
            if (!transcript) return@launch
            val saved = store.transcript(at) ?: return@launch
            state.update {
                if (it.chat.items.isNotEmpty() || it.chat.liveSessionId != null) it
                else it.copy(chat = it.chat.copy(items = SavedChat.items(saved)), savedAt = saved.at)
            }
        }
    }

    /** Send while offline: [text] leaves the composer and waits under the transcript. */
    fun enqueue(text: String) {
        val message = OutboxMessage(nextId(), text, WallClock.now())
        state.update { it.copy(input = "", outbox = it.outbox + message) }
        persist()
        arm(message)
    }

    /** Cancel on a waiting message: it goes back to the composer. */
    fun cancel(id: String) = toComposer(id)

    /**
     * Hermes is reachable and the chat has its session: the waiting messages go out in the order written. One whose
     * wait ran out meanwhile, or that cannot be sent now (the chat is archived, the context is compacting), returns
     * to the composer.
     */
    fun flush() {
        val now = WallClock.now()
        for (message in state.value.outbox) {
            if (minutes <= 0 || now >= SavedChat.expiresAt(message, minutes)) {
                toComposer(message.id)
                continue
            }
            take(message.id) ?: continue
            if (!deliver(message.text)) restore(message.text)
        }
    }

    /**
     * Typed messages a dropped connection failed, by bubble id (h:data-loss-7). Their text lives only on the Not sent
     * bubble, which goes with the chat screen (another chat opened from the drawer, the process killed in the
     * background), so the stored draft keeps them above the composer's text ([draft]): the chat opened again finds
     * them in its composer. Nothing here sends them: whether Hermes took one before the drop is not known, so the
     * bubble's Retry (or the user, from the composer) decides.
     */
    val unsent = MutableStateFlow<Map<String, String>>(emptyMap())

    /** Message [id] ([text]) failed on a dropped connection: kept in the draft until [forgetUnsent]. */
    fun keepUnsent(id: String, text: String) = unsent.update { it + (id to text) }

    /** Message [id] went out, was refused, or was dismissed: the draft no longer keeps it. */
    fun forgetUnsent(id: String) {
        if (id in unsent.value) unsent.update { it - id }
    }

    /** The draft stored for composer text [input]: the [unsent] messages first, a blank line between each. */
    fun draft(input: String): String = (unsent.value.values + input).filter(String::isNotBlank).joinToString("\n\n")

    /** The composer's text changed: [text] ([draft]) is this chat's draft from now on (blank forgets it). */
    fun saveDraft(text: String) {
        scope.launch { store.saveDraft(key, text) }
    }

    /** The chat is idle with Hermes' transcript on screen: that is the copy to open without Hermes next time. */
    fun saveTranscript(storedId: String, items: List<ChatItem>) {
        scope.launch { store.saveTranscript(storedId, SavedChat.save(items, WallClock.now())) }
    }

    /**
     * A new chat got its stored id [storedId]: its draft and waiting messages move there from
     * [app.tsukaima.data.ChatStore.NEW_CHAT], which is forgotten, so the next new chat starts clean. Once only:
     * a chat already keyed by a stored id keeps it.
     */
    fun rekey(storedId: String) {
        if (key != ChatStore.NEW_CHAT) return
        val old = key
        key = storedId
        val load = loading
        val previous = outboxWrite
        // After the load and any outbox write still going to the old key, so none lands there once it is forgotten.
        outboxWrite = scope.launch {
            load?.join()
            previous?.join()
            store.saveDraft(storedId, draft(state.value.input))
            store.saveOutbox(storedId, state.value.outbox)
            store.forget(old)
        }
    }

    /** The session was deleted: nothing of it stays on the phone. */
    fun forget(storedId: String) {
        timers.values.forEach(Job::cancel)
        timers.clear()
        scope.launch {
            store.forget(storedId)
            store.forget(key)
        }
    }

    private fun arm(message: OutboxMessage) {
        timers.remove(message.id)?.cancel()
        timers[message.id] = scope.launch {
            val wait = if (minutes <= 0) 0 else SavedChat.expiresAt(message, minutes) - WallClock.now()
            if (wait > 0) delay(wait)
            if (state.value.outbox.any { it.id == message.id }) {
                toComposer(message.id)
                backend.toast("Still offline: your message is back in the composer")
            }
        }
    }

    /** Takes message [id] out of the outbox; null when it is no longer there. */
    private fun take(id: String): OutboxMessage? {
        val message = state.value.outbox.firstOrNull { it.id == id } ?: return null
        timers.remove(id)?.cancel()
        state.update { it.copy(outbox = it.outbox.filterNot { m -> m.id == id }) }
        persist()
        return message
    }

    private fun toComposer(id: String) {
        take(id)?.let { restore(it.text) }
    }

    /** [text] back into the composer, under what is typed there already. */
    private fun restore(text: String) {
        state.update { it.copy(input = if (it.input.isBlank()) text else it.input.trimEnd() + "\n\n" + text) }
    }

    /**
     * Writes the outbox as it is now. The writes are chained: each replaces the whole outbox, and the store runs them
     * on IO threads that may take them out of order, so an older snapshot landing last would bring back messages
     * already sent.
     */
    private fun persist() {
        val messages = state.value.outbox
        val at = key
        val previous = outboxWrite
        outboxWrite = scope.launch {
            previous?.join()
            store.saveOutbox(at, messages)
        }
    }
}
