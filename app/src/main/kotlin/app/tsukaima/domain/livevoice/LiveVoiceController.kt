package app.tsukaima.domain.livevoice

import app.tsukaima.domain.chat.AgentStatus
import app.tsukaima.domain.chat.ChatItem
import app.tsukaima.domain.chat.ChatState
import app.tsukaima.domain.chat.awaitsUser
import app.tsukaima.domain.chat.turnLive
import app.tsukaima.domain.voice.LiveInfo
import app.tsukaima.domain.voice.SentenceChunker
import app.tsukaima.domain.voice.SpeechText
import app.tsukaima.domain.voice.VoicePhase
import app.tsukaima.domain.voice.VoiceState
import app.tsukaima.domain.voice.WAITING_SAY
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The GPT-Live engine: the voice model owns speech (it talks and listens over [transport]); whenever it delegates
 * (`session.delegation.created`) this controller submits a Hermes turn through [send] (`ChatViewModel.sendLive`:
 * the user's last words plus the recent spoken exchange as `voice_context`) and feeds the turn back as it runs, tool
 * starts as quiet `session.thinking.append`, the reply sentence by sentence as `session.commentary.append`. Port of
 * the desktop's `use-voice-live-conversation.ts`.
 *
 * One delegation is active at a time; a newer one supersedes it at once (its tail is never spoken). When the chat's
 * turn is live it [interrupt]s it first and submits only once that turn ended (at most [INTERRUPT_SETTLE_MS]); a
 * newer delegation meanwhile replaces the waiting one. A turn waiting on a request card is not interrupted (D12):
 * the delegation is submitted at once, queued behind it ([send]'s `queued`), and the voice reminds the user to answer
 * the card on screen. The waiting turn's end is ignored for settling ([awaitingOldEnd]), and the reply is read below
 * the delegation's own bubble wherever the waiting turn's rows push it. Known edge, left as is: a second delegation
 * while the card still waits is queued too, and only the newest is followed (the earlier queued turn runs unspoken);
 * a further card the waiting turn raises lands above the queued bubble and is not announced.
 * Submitted at the cap with the old turn still live, the delegation ignores the next turn end (the old turn's) and
 * settles only on one after it, or after [SUBMIT_SETTLE_GRACE_MS] from that ignored end. The reply is every
 * [ChatItem.AssistantMessage] after the submit's user bubble, in order (a tool-using turn shows several bubbles,
 * often empty ones before its tools), each spoken as it streams.
 * A spoken stop phrase (judged on the whole user utterance after [UTTERANCE_SETTLE_MS] of quiet, or as a delegation's
 * prompt) ends the session instead.
 *
 * Everything runs in [scope], whose dispatcher must be single-threaded (the chat's Main-immediate in the app): the
 * fields below are unguarded. [onEnded] fires exactly once per controller, with the end reason (`start_failed`,
 * `stop_phrase`, the server's `session.closed` reason, `connection_lost`, or what [stop] was given) and the session's
 * seconds (the server's `usage.seconds` when it sent them). [now] is the clock (milliseconds, monotonic).
 *
 * The session's lifecycle is the [LiveSession] machine: one [stage], changed only by [dispatch], which publishes the
 * new stage and runs the step's effects in order. The start job, the close timer and the meter are started by the
 * stage's effects; a late result from one of them is refused by the machine outside the stage that started it.
 */
class LiveVoiceController(
    private val transport: LiveTransport,
    private val scope: CoroutineScope,
    private val chat: StateFlow<ChatState>,
    private val voiceName: String,
    private val send: (prompt: String, context: String, queued: Boolean) -> Boolean,
    private val interrupt: () -> Unit,
    private val onEnded: (reason: String, seconds: Int) -> Unit,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val _state = MutableStateFlow(VoiceState(phase = VoicePhase.Idle))

    /** The voice screen's state; after the end it keeps [VoiceState.live] (with `ended`) for the reason line. */
    val state: StateFlow<VoiceState> = _state.asStateFlow()

    /** The session's lifecycle ([LiveSession]); written only by [dispatch]. */
    private var stage: LiveStage = LiveStage.Idle()
    private val startedSignal = CompletableDeferred<Unit>()

    private var startJob: Job? = null
    private var eventsJob: Job? = null
    private var speakingJob: Job? = null
    private var chatJob: Job? = null
    private var meterJob: Job? = null
    private var tickJob: Job? = null
    private var utteranceJob: Job? = null
    private var closeJob: Job? = null

    private var eventCounter = 0
    private val transcript = LiveTranscript()
    private val utterance = StringBuilder() // user words since the last settle: the stop-phrase judgement
    private var heard = "" // user words since the last delegation or voice reply: VoiceState.heard
    private var voiceLine = "" // voice words since the last user fragment: VoiceState.caption
    private var lastSpeaker: LiveSpeaker? = null

    private var delegationId: String? = null
    private var itemsAtSubmit = 0

    /**
     * The active delegation's user bubble when it was submitted queued (D12): Hermes rows of the waiting turn are
     * pinned above queued bubbles, so the bubble moves down and [itemsAtSubmit] follows it. Null otherwise.
     */
    private var queuedBubble: String? = null
    private var submittedAt = 0L
    private var turnObserved = false

    /**
     * Submitted at the [INTERRUPT_SETTLE_MS] cap while the interrupted turn was still live: the next turn end seen
     * is that old turn's, not this delegation's, so it is ignored for settling.
     */
    private var awaitingOldEnd = false

    /**
     * Once the old turn's end was ignored: the first item index whose [ChatItem.AssistantMessage] proves this
     * delegation's own turn ran (the old turn's leftovers after the new bubble do not). 0 when not restricted.
     */
    private var ownFrom = 0
    private var lastToolLabel: String? = null
    private var spokeAny = false // a reply sentence of the active delegation reached the voice
    private val cursors = ArrayList<ReplyCursor>() // by ordinal: the k-th assistant message since the submit
    private val handledRequests = HashSet<String>() // request card ids already announced
    private var deferredId: String? = null // a delegation waiting for the interrupted turn to end
    private var deferredJob: Job? = null
    private var rebuilding = false // between beginRebuild and rebased: the chat's items are not the ones fed so far
    private var offlineSince: Long? = null // the chat went Offline during the active delegation (now() then)
    private var resumedAt: Long? = null // the chat came back from Offline during the active delegation

    /**
     * How far one assistant message of the active delegation was spoken. Keyed by ordinal, not id, so a history
     * rebuild (new ids, same messages) does not speak it again.
     */
    private class ReplyCursor {
        val chunker = SentenceChunker()
        var flushed = false

        /** Raw chars of the message already spoken (through the last sentence, or all of it once flushed). */
        var consumed = 0

        /**
         * A socket drop finalized the message mid-reply (`ChatReducer.onConnectionLost`): a same-session resume
         * replays the rest into the next bubble, so its unspoken tail is spoken with that bubble, not on its own.
         */
        var cut = false

        /** The unspoken tail of a [cut] message before this one: spoken as the start of this message's text. */
        var prefix = ""
    }

    private val seconds get() = _state.value.live?.seconds ?: 0

    /**
     * Opens the session seeded with [history] (`LiveText.liveHistory`): `transport.start`, then `session.started`
     * within [START_TIMEOUT_MS], else it ends with `start_failed`. Earlier chat items stay out of the voice transcript.
     * Once per controller.
     */
    fun start(history: List<LiveHistoryMessage>) = dispatch(LiveInput.Launched(history))

    /** [LiveEffect.Connect]: shows Connecting and starts the transport, then waits for `session.started`. */
    private fun connect(history: List<LiveHistoryMessage>) {
        _state.value = VoiceState(
            phase = VoicePhase.Idle,
            startIndex = chat.value.items.size,
            caption = CONNECTING,
            live = LiveInfo(voiceName, 0),
        )
        // Subscribed before the transport starts: a session.started arriving during start() must not be missed.
        eventsJob = scope.launch {
            transport.events.collect(::onEvent)
            // The transport went away without session.closed or Lost: a failed start, a lost session or a stop's end.
            dispatch(LiveInput.StreamEnded)
        }
        speakingJob = scope.launch { transport.speaking.collect { refresh() } }
        chatJob = scope.launch { chat.collect(::onChat) }
        // Never cancelled when the session comes up: session.started may arrive while transport.start still runs.
        startJob = scope.launch {
            val failed = try {
                transport.start(history)
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LiveInput.StartFailed
            }
            if (failed != null) return@launch dispatch(failed)
            if (withTimeoutOrNull(START_TIMEOUT_MS) { startedSignal.await() } == null) dispatch(LiveInput.StartTimedOut)
        }
    }

    /**
     * Ends the session: sends `session.close` and waits up to [CLOSE_TIMEOUT_MS] for `session.closed` (whose reason
     * and usage then win), else ends with [reason] at once. Idempotent. A stop during the start window ends with
     * [reason], not `start_failed`; one before [start] ends at once without `session.close`.
     */
    fun stop(reason: String = CLOSE_REQUESTED) = dispatch(LiveInput.Stop(reason))

    /**
     * Mutes or unmutes the mic (track and server event); phase Muted while nothing else shows. Ignored once the
     * session is closing: [LiveEffect.MuteMic] turned the mic off for good (D14).
     */
    fun setMuted(muted: Boolean) {
        if (stage is LiveStage.Ended || stage is LiveStage.Closing) return
        transport.setMicMuted(muted)
        sendMute(muted)
        _state.update { it.copy(muted = muted) }
        refresh()
    }

    private fun sendMute(muted: Boolean) {
        val kind = if (muted) "mute" else "unmute"
        transport.send(
            buildJsonObject {
                put("type", "session.input_audio.$kind")
                put("event_id", nextEventId(kind))
            },
        )
    }

    /** Full duplex has no turn boundary: nudges the voice to answer what was said now. */
    fun tapIndicator() {
        if (stage !is LiveStage.Up) return
        val event = buildJsonObject {
            put("type", "session.instructions.append")
            put("event_id", nextEventId("instr"))
            put("delegation_id", JsonNull)
            put("content", NUDGE)
        }
        transport.send(event)
    }

    /**
     * The chat's transcript is about to be replaced (call it before the rebuild): the reply is not fed from the
     * rebuilt items until [rebased] has moved the cursors onto them, so a collector that sees the new items first
     * (on an immediate dispatcher, inside the update) cannot speak an old reply or this one again.
     */
    fun beginRebuild() {
        rebuilding = true
    }

    /**
     * The chat's transcript was replaced (a reconnect rebuilt it from stored history, so every item has a new id);
     * [itemsBeforeRebuild] is the transcript just before. Call it right after the rebuild (same thread). The voice
     * transcript keeps as many trailing items as it showed before, the active delegation's submit point moves the
     * same way. During a delegation the turn restarts after the rebuilt transcript's last user bubble, and the reply
     * text already spoken is laid over the rebuilt replies in order: a resume mid-turn merges the turn's bubbles into
     * one in-flight bubble (the concatenation of its deltas), and every finished bubble was flushed at its end, so
     * the spoken prefix ends on a boundary there and nothing is spoken twice or skipped.
     */
    fun rebased(itemsBeforeRebuild: List<ChatItem>) {
        rebuilding = false
        if (stage is LiveStage.Idle || stage is LiveStage.Ended) return
        val items = chat.value.items
        fun moved(index: Int) =
            (items.size - (itemsBeforeRebuild.size - index).coerceAtLeast(0)).coerceIn(0, items.size)
        val startIndex = moved(_state.value.startIndex)
        if (delegationId != null) {
            val lastUser = items.indexOfLast { it is ChatItem.UserMessage }
            itemsAtSubmit = if (lastUser >= 0) lastUser + 1 else moved(itemsAtSubmit)
            // The own turn's start moves with the submit point (the rebuilt turn restarts after the last user bubble).
            if (ownFrom > 0) ownFrom = if (lastUser >= 0) itemsAtSubmit else moved(ownFrom)
            var remaining = cursors.sumOf { it.consumed }
            cursors.clear()
            for (i in itemsAtSubmit until items.size) {
                val m = items[i] as? ChatItem.AssistantMessage ?: continue
                val cursor = ReplyCursor()
                val position = minOf(remaining, m.text.length)
                cursor.chunker.seek(position)
                cursor.consumed = position
                cursor.flushed = position == m.text.length && !m.streaming
                remaining -= position
                cursors.add(cursor)
            }
        }
        _state.update { it.copy(startIndex = startIndex) }
        onChat(chat.value)
    }

    // ---- server events ----------------------------------------------------------------------------

    private fun onEvent(e: LiveEvent) {
        if (stage is LiveStage.Ended) return
        when (e) {
            is LiveEvent.Started -> {
                startedSignal.complete(Unit)
                dispatch(LiveInput.Started(muted = _state.value.muted))
            }
            is LiveEvent.Transcript -> onTranscript(e.fragment)
            is LiveEvent.Delegation -> onDelegation(e.id)
            is LiveEvent.Error -> if (e.code != IGNORED_ERROR) {
                _state.update { it.copy(error = "Live voice: ${e.message.take(MAX_ERROR_CHARS)}") }
            }
            is LiveEvent.Closed -> dispatch(LiveInput.ServerClosed(e.reason, e.usageSeconds))
            is LiveEvent.Lost -> dispatch(LiveInput.TransportLost(e.reason))
            is LiveEvent.Unknown -> Unit
        }
    }

    /** [LiveEffect.StartMeter]: the caption leaves Connecting and the meter counts whole seconds from [startedAt]. */
    private fun startMeter(startedAt: Long) {
        _state.update { it.copy(caption = "") }
        meterJob = scope.launch {
            while (true) {
                delay(1_000)
                val elapsed = ((now() - startedAt) / 1_000).toInt().coerceAtLeast(0)
                _state.update { s -> s.copy(live = s.live?.copy(seconds = elapsed)) }
            }
        }
    }

    private fun onTranscript(f: LiveFragment) {
        transcript.append(f)
        when (f.speaker) {
            LiveSpeaker.User -> {
                if (_state.value.error != null) _state.update { it.copy(error = null) } // a vendor error is stale now
                utterance.append(f.text)
                heard = (heard + f.text).takeLast(MAX_HEARD_CHARS)
                voiceLine = ""
                utteranceJob?.cancel()
                utteranceJob = scope.launch {
                    delay(UTTERANCE_SETTLE_MS)
                    val said = utterance.toString()
                    utterance.clear()
                    if (StopPhrases.isStopCommand(said)) stop(STOP_PHRASE)
                }
            }
            LiveSpeaker.Assistant -> {
                if (lastSpeaker == LiveSpeaker.User) heard = ""
                voiceLine = (voiceLine + f.text).takeLast(CAPTION_CHARS)
            }
        }
        lastSpeaker = f.speaker
        _state.update { it.copy(heard = heard.trim(), caption = voiceLine.trim()) }
    }

    private fun onDelegation(id: String) {
        if (stage !is LiveStage.Up) return
        val (prompt, context) = LiveText.delegationPrompt(transcript.contextWindow())
        if (prompt.isNotEmpty() && StopPhrases.isStopCommand(prompt)) return stop(STOP_PHRASE)
        if (prompt.isBlank()) return speak(id, EMPTY_PROMPT) // nothing heard to delegate: the running turn goes on
        begin(id, prompt, context)
    }

    /**
     * A question the app itself puts to Hermes (the user circled part of their screen): a Hermes turn run and spoken
     * exactly as a delegation, without one on the wire (`delegation_id` null). [note] tells the voice what is going
     * on, so it neither answers for itself nor talks over the answer. False before the session is up.
     */
    fun ask(prompt: String, note: String): Boolean {
        if (stage !is LiveStage.Up) return false
        think(OWN, note)
        begin(OWN, prompt, "")
        return true
    }

    /**
     * Has the voice say [WAITING_SAY] now, outside any delegation (a phone access card waits on screen, D10). False
     * unless the session is up: the caller tries again once it is.
     */
    fun remindToAnswer(): Boolean {
        if (stage !is LiveStage.Up) return false
        speak(null, WAITING_SAY)
        return true
    }

    /** Standing instructions for the voice, sent now or as soon as the session is up. */
    fun note(text: String) = dispatch(LiveInput.Noted(text))

    private fun begin(id: String, prompt: String, context: String) {
        deferredJob?.cancel() // a delegation still waiting for the interrupted turn is replaced, never submitted
        deferredJob = null
        deferredId = null
        if (chat.value.status.awaitsUser) {
            // D12: the running turn waits on a request card; interrupting it would throw the user's pending answer
            // away. The delegation goes behind it (queued), and the voice says the card needs an answer: the card is
            // older than the submit, so feed() would not.
            submit(id, prompt, context, queued = true)
            if (delegationId == id) speak(id, WAITING_SAY)
            return
        }
        if (!chat.value.status.turnLive) return submit(id, prompt, context)
        // The answer spoken must be for what the user asked last: stop the running turn, and submit only once it
        // ended (its final text could land after the new bubble). Submitted at the cap with it still live, its end
        // is ignored for settling ([awaitingOldEnd]).
        clearDelegation()
        interrupt()
        deferredId = id
        heard = ""
        _state.update { it.copy(heard = "") }
        deferredJob = scope.launch {
            withTimeoutOrNull(INTERRUPT_SETTLE_MS) { chat.first { !it.status.turnLive } }
            deferredJob = null
            deferredId = null
            submit(id, prompt, context)
        }
        refresh()
    }

    private fun submit(id: String, prompt: String, context: String, queued: Boolean = false) {
        if (stage !is LiveStage.Up) return
        delegationId = id
        queuedBubble = null
        itemsAtSubmit = Int.MAX_VALUE // nothing is this turn's until send appended its user bubble
        submittedAt = now()
        turnObserved = false
        // Live on the cap's path (the wait ends on a turn end) and for a queued submit behind a waiting card.
        awaitingOldEnd = chat.value.status.turnLive
        ownFrom = 0
        lastToolLabel = null
        spokeAny = false
        offlineSince = null
        resumedAt = null
        cursors.clear()
        heard = ""
        _state.update { it.copy(heard = "") }
        if (!send(prompt, context, queued)) {
            speak(id, NOT_SENT)
            clearDelegation()
            refresh()
            return
        }
        if (delegationId != id) return // superseded or stopped from inside send
        itemsAtSubmit = chat.value.items.size // send appends the user bubble synchronously: what follows is the turn
        if (queued) queuedBubble = (chat.value.items.lastOrNull() as? ChatItem.UserMessage)?.id
        tickJob?.cancel()
        tickJob = scope.launch {
            while (true) {
                delay(TICK_MS)
                feed()
                refresh()
            }
        }
        feed()
        refresh()
    }

    // ---- feeding the reply ------------------------------------------------------------------------

    private fun onChat(c: ChatState) {
        // Live mode shows replies in full: the voice paraphrases them, so there is no reveal cursor to follow.
        val s = _state.value
        var revealed: MutableMap<String, Int>? = null
        for (i in s.startIndex until c.items.size) {
            val m = c.items[i] as? ChatItem.AssistantMessage ?: continue
            if (s.revealed[m.id] != m.text.length) {
                (revealed ?: s.revealed.toMutableMap().also { revealed = it })[m.id] = m.text.length
            }
        }
        revealed?.let { r -> _state.update { it.copy(revealed = r) } }
        feed()
        refresh()
    }

    /** One step of the delegation loop; idempotent (called on every chat change and every [TICK_MS]). */
    private fun feed() {
        val id = delegationId ?: return
        if (stage is LiveStage.Ended || rebuilding) return
        val c = chat.value
        queuedBubble?.let { bubble ->
            // A queued bubble sits below the waiting turn's rows, which push it down: its turn is what follows it.
            val at = c.items.indexOfFirst { it.id == bubble }
            if (at >= 0) itemsAtSubmit = at + 1
        }
        val status = c.status
        if (status == AgentStatus.Offline) return waitOffline(id, c)
        offlineSince?.let { since ->
            offlineSince = null
            submittedAt += now() - since // the time away does not count toward the submit grace
            resumedAt = now()
        }
        // Just back: a resume's replay may still bring the rest of a cut reply.
        val resuming = resumedAt?.let { now() - it < RESUME_SETTLE_MS } == true
        // turnLive, not running: a turn paused on a request card is not finished.
        val live = status.turnLive
        if (live) turnObserved = true
        if (status is AgentStatus.Tool && status.name != lastToolLabel) {
            lastToolLabel = status.name
            think(id, "Hermes is working: ${status.name}. Not done yet.")
        }
        var ordinal = 0
        var streaming = false
        var held = false
        for (i in itemsAtSubmit.coerceAtMost(c.items.size) until c.items.size) {
            val item = c.items[i]
            if (item is ChatItem.AssistantMessage) {
                if (i >= ownFrom) turnObserved = true
                streaming = streaming || item.streaming
                val cursor = cursorAt(ordinal++)
                if (cursor.cut && !cursor.flushed) {
                    if ((i + 1 until c.items.size).any { c.items[it] is ChatItem.AssistantMessage }) {
                        // The replayed rest arrived in a new bubble: the tail is spoken with it, as one text.
                        val tail = (cursor.prefix + item.text).substring(cursor.prefix.length + cursor.consumed)
                        cursorAt(ordinal).apply { prefix = tail; consumed = -tail.length }
                        cursor.consumed = item.text.length
                        cursor.flushed = true
                        continue
                    }
                    if (live || resuming) { held = true; continue }
                }
                feedReply(id, cursor, item)
            } else if (item.pendingRequest && handledRequests.add(item.id)) {
                speak(id, WAITING_SAY)
                think(id, WAITING_THINK)
            }
        }
        if ((c.items.getOrNull(itemsAtSubmit - 1) as? ChatItem.UserMessage)?.failed == true) {
            speak(id, SUBMIT_FAILED) // the submit RPC failed after the bubble went in: no turn will come
            clearDelegation()
            return
        }
        if (awaitingOldEnd && !live) {
            // The interrupted turn's end, seen after a capped submit: not this delegation's. Its own turn (live
            // status, or a reply after what is here now) settles it, else the grace counted from here does.
            awaitingOldEnd = false
            turnObserved = false
            submittedAt = now()
            ownFrom = c.items.size
            return
        }
        if (!live && !streaming && !held && (turnObserved || now() - submittedAt > SUBMIT_SETTLE_GRACE_MS)) {
            // Settled; nothing spoken means a tool-only, failed or interrupted turn.
            if (!spokeAny) think(id, NO_RESULT)
            clearDelegation()
        }
    }

    /**
     * The gateway socket dropped ([AgentStatus.Offline]; the reconnect is under way): Hermes runs the turn on and the
     * resume replays or rebuilds it, so the delegation waits with its cursors as they are, neither flushing the reply
     * the drop finalized mid-sentence nor settling. Those cut replies are marked so a same-session replay's
     * continuation bubble carries their tail; a rebuild re-seeds the cursors anyway ([rebased]). Offline for
     * [OFFLINE_SETTLE_MS], the delegation ends with an apology.
     */
    private fun waitOffline(id: String, c: ChatState) {
        val since = offlineSince ?: now().also { t ->
            offlineSince = t
            var ordinal = 0
            for (i in itemsAtSubmit.coerceAtMost(c.items.size) until c.items.size) {
                val m = c.items[i] as? ChatItem.AssistantMessage ?: continue
                val cursor = cursorAt(ordinal++)
                if (!cursor.flushed && !m.streaming) cursor.cut = true // every reply that ended earlier was flushed
            }
        }
        if (now() - since < OFFLINE_SETTLE_MS) return
        speak(id, CONNECTION_DROPPED)
        clearDelegation()
    }

    private fun cursorAt(ordinal: Int): ReplyCursor {
        while (cursors.size <= ordinal) cursors.add(ReplyCursor())
        return cursors[ordinal]
    }

    /**
     * Speaks [m]'s new complete sentences (raw text chunked, then made plain), and its tail once it stopped. A cut
     * message's tail ([ReplyCursor.prefix]) leads the text: [ReplyCursor.consumed] is negative until it is spoken.
     */
    private fun feedReply(id: String, cursor: ReplyCursor, m: ChatItem.AssistantMessage) {
        if (cursor.flushed) return
        for (chunk in cursor.chunker.feedPositions(cursor.prefix + m.text)) {
            speakReply(id, chunk.text)
            cursor.consumed = chunk.end - cursor.prefix.length
        }
        if (!m.streaming) {
            cursor.chunker.flush()?.let { speakReply(id, it) }
            cursor.consumed = m.text.length
            cursor.flushed = true
        }
    }

    private fun speakReply(id: String, raw: String) {
        val text = stripStrayEmphasis(SpeechText.plain(raw).trim())
        if (text.isEmpty()) return
        spokeAny = true
        speak(id, text)
    }

    /**
     * A sentence boundary inside a bold span leaves its markers unpaired in each chunk, which `plain()` keeps: an odd
     * count of a marker loses the one at the chunk's start or end (`2**10` and `__init__` stay).
     */
    private fun stripStrayEmphasis(chunk: String): String {
        var t = chunk
        for (marker in EMPHASIS_MARKERS) {
            if ((t.split(marker).size - 1) % 2 == 0) continue
            t = when {
                t.startsWith(marker) -> t.removePrefix(marker).trim()
                t.endsWith(marker) -> t.removeSuffix(marker).trim()
                else -> t
            }
        }
        return t
    }

    /** A request card still waiting for the user (approval, clarify, masked prompt, connection). */
    private val ChatItem.pendingRequest: Boolean
        get() = when (this) {
            is ChatItem.Approval -> !answered
            is ChatItem.Clarify -> !answered
            is ChatItem.SecretPrompt -> !answered
            is ChatItem.ConnectionRequest -> !settled
            else -> false
        }

    private fun clearDelegation() {
        delegationId = null
        queuedBubble = null
        awaitingOldEnd = false
        offlineSince = null
        resumedAt = null
        tickJob?.cancel()
        tickJob = null
    }

    private fun clearDeferred() {
        deferredJob?.cancel()
        deferredJob = null
        deferredId = null
    }

    // ---- outgoing ---------------------------------------------------------------------------------

    private fun nextEventId(prefix: String) = "${prefix}_${++eventCounter}"

    /** Said aloud (paraphrased) by the voice, in chunks it can take. */
    private fun speak(delegation: String?, content: String) {
        for (chunk in LiveText.chunkForCommentary(content)) {
            transport.send(
                buildJsonObject {
                    put("type", "session.commentary.append")
                    put("event_id", nextEventId("say"))
                    put("delegation_id", delegation.takeUnless { it == OWN })
                    put("content", chunk)
                },
            )
        }
    }

    /**
     * Tells the voice model something it should act on now (the user circled part of their screen): appended to its
     * instructions, as the reference client's `session.instructions.append`. Nothing before the session is up.
     */
    fun nudge(text: String) {
        if (stage !is LiveStage.Up) return
        transport.send(
            buildJsonObject {
                put("type", "session.instructions.append")
                put("event_id", nextEventId("instr"))
                put("delegation_id", null as String?)
                put("content", text)
            },
        )
    }

    /** Quiet progress for the voice model, one short clause. */
    private fun think(delegation: String?, content: String) {
        val text = content.replace(WHITESPACE, " ").trim().take(APPEND_CHAR_LIMIT)
        if (text.isEmpty()) return
        transport.send(
            buildJsonObject {
                put("type", "session.thinking.append")
                put("event_id", nextEventId("think"))
                put("delegation_id", delegation.takeUnless { it == OWN })
                put("content", text)
            },
        )
    }

    // ---- lifecycle --------------------------------------------------------------------------------

    /**
     * Moves the [LiveSession] machine on [input]: publishes the new [stage], runs the step's effects in order, then
     * refreshes the phase. An effect that moves the stage on itself (a refused `session.close` ends the session)
     * stops the rest of the list: nothing runs for a stage that was already left.
     */
    private fun dispatch(input: LiveInput) {
        val step = LiveSession.next(stage, input, now(), seconds)
        if (step.state === stage && step.effects.isEmpty()) return // refused
        stage = step.state
        for (effect in step.effects) {
            if (stage !== step.state) break
            runEffect(effect)
        }
        refresh()
    }

    private fun runEffect(effect: LiveEffect) {
        when (effect) {
            is LiveEffect.Connect -> connect(effect.history)
            is LiveEffect.SendNote -> nudge(effect.text)
            LiveEffect.ReapplyMute -> {
                transport.setMicMuted(true)
                sendMute(true)
            }
            LiveEffect.StartMeter -> (stage as? LiveStage.Up)?.let { startMeter(it.startedAt) }
            LiveEffect.MuteMic -> transport.setMicMuted(true)
            LiveEffect.CancelWork -> {
                startJob?.cancel()
                clearDelegation()
                clearDeferred()
                utteranceJob?.cancel()
            }
            LiveEffect.SendClose ->
                if (!transport.send(buildJsonObject { put("type", "session.close") })) dispatch(LiveInput.CloseUnsent)
            LiveEffect.ArmCloseTimer -> closeJob = scope.launch {
                delay(CLOSE_TIMEOUT_MS)
                dispatch(LiveInput.CloseTimedOut)
            }
            is LiveEffect.Teardown -> teardown(effect.reason, effect.seconds)
        }
    }

    /** [LiveEffect.Teardown]: [stage] is already Ended, so a stop or start from [onEnded] is refused. */
    private fun teardown(reason: String, seconds: Int) {
        delegationId = null
        queuedBubble = null
        deferredId = null
        listOf(startJob, eventsJob, speakingJob, chatJob, meterJob, tickJob, utteranceJob, closeJob, deferredJob)
            .forEach { it?.cancel() }
        transport.close()
        _state.update {
            it.copy(phase = VoicePhase.Idle, heard = "", caption = "", live = LiveInfo(voiceName, seconds, reason))
        }
        onEnded(reason, seconds)
    }

    /**
     * Publishes the phase for the [stage] and the chat. A session closing after it came up (a stop phrase; a close by
     * the user hides the screen anyway) rests in Idle with [LiveInfo.ending]: the line says "Ending…" and nothing
     * shows it listening or speaking while `session.closed` is awaited (D14).
     */
    private fun refresh() {
        val ending = (stage as? LiveStage.Closing)?.wasUp == true
        if (_state.value.live?.let { it.ending != ending } == true) {
            _state.update { it.copy(live = it.live?.copy(ending = ending)) }
        }
        val s = _state.value
        val phase = when {
            !stage.isUp || ending -> VoicePhase.Idle
            chat.value.status.awaitsUser -> VoicePhase.Approval
            transport.speaking.value -> VoicePhase.Speaking
            delegationId != null || deferredId != null -> VoicePhase.Thinking
            s.muted -> VoicePhase.Muted
            else -> VoicePhase.Listening
        }
        if (phase != s.phase) _state.update { it.copy(phase = phase) }
    }

    /** Timeouts and pacing of the loop (milliseconds). */
    companion object {
        /** `transport.start` returned but no `session.started` this long after: the start failed. */
        const val START_TIMEOUT_MS = 20_000L

        /** After `session.close`, the longest wait for `session.closed`. */
        const val CLOSE_TIMEOUT_MS = 15_000L

        /** Quiet after the last user fragment before the utterance is judged as a stop phrase. */
        const val UTTERANCE_SETTLE_MS = 1_500L

        /** How long an accepted delegation may sit before an idle chat without a reply counts as settled. */
        const val SUBMIT_SETTLE_GRACE_MS = 15_000L

        /** The longest wait for an interrupted turn to end before a delegation is submitted anyway. */
        const val INTERRUPT_SETTLE_MS = 5_000L

        /** The delegation loop's tick while a delegation is active. */
        const val TICK_MS = 200L

        /** How long a delegation waits out an Offline chat before giving up (`ChatViewModel.LIVE_OFFLINE_GRACE_MS`). */
        const val OFFLINE_SETTLE_MS = 30_000L

        /** After the chat is back from Offline, how long a cut reply waits for the resume's replay to continue it. */
        const val RESUME_SETTLE_MS = 3_000L

        private const val CONNECTING = "Connecting…"
        private const val CLOSE_REQUESTED = "close_requested"
        private const val STOP_PHRASE = "stop_phrase"
        private const val IGNORED_ERROR = "context_injection_incomplete"
        private const val NOT_SENT = "Sorry, I could not reach Hermes for that request."
        private const val SUBMIT_FAILED = "Sorry, that request did not reach Hermes."
        private const val CONNECTION_DROPPED = "Sorry, I lost the connection to Hermes before the answer was done."
        private const val EMPTY_PROMPT = "Sorry, I did not catch that."
        private const val WAITING_THINK = "Hermes is waiting for the user to answer a request in the app."
        private const val NO_RESULT = "Hermes finished that request without a spoken result."
        /** The local id of a question the app started ([ask]); never on the wire. */
        private const val OWN = "app"
        private const val NUDGE = "The user has finished speaking. Respond now to what they said."
        private const val MAX_ERROR_CHARS = 200
        private const val CAPTION_CHARS = 240
        private const val MAX_HEARD_CHARS = 2_000
        private const val APPEND_CHAR_LIMIT = 1_400
        private val WHITESPACE = Regex("\\s+")
        private val EMPHASIS_MARKERS = listOf("**", "__", "~~")
    }
}
