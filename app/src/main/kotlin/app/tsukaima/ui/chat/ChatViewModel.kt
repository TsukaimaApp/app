package app.tsukaima.ui.chat

import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.FlowPreview
import app.tsukaima.domain.chat.turnLive
import app.tsukaima.domain.assist.AssistModel
import app.tsukaima.data.ChatStore
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import app.tsukaima.data.api.VoiceLiveStatusDto
import app.tsukaima.data.gateway.ApprovalChoice
import app.tsukaima.data.gateway.ConnectionState
import app.tsukaima.data.gateway.GatewayClosedException
import app.tsukaima.data.gateway.GatewaySession
import app.tsukaima.data.gateway.RpcException
import app.tsukaima.data.gateway.SessionResumed
import app.tsukaima.data.gateway.TranscriptMessage
import app.tsukaima.data.gatewayStatus
import app.tsukaima.domain.chat.AgentStatus
import app.tsukaima.domain.chat.ChatItem
import app.tsukaima.domain.chat.ChatReducer
import app.tsukaima.domain.chat.ChatState
import app.tsukaima.domain.chat.ConnectionAnswer
import app.tsukaima.domain.chat.ConnectionAnswers
import app.tsukaima.domain.chat.SideKind
import app.tsukaima.domain.chat.ThinkingFlair
import app.tsukaima.domain.chat.queuesSends
import app.tsukaima.domain.voice.VoiceLanguages
import app.tsukaima.domain.voice.VoiceMode
import app.tsukaima.domain.voice.VoicePhase
import app.tsukaima.domain.voice.VoiceState
import app.tsukaima.share.ShareTarget
import app.tsukaima.share.SharedContent
import app.tsukaima.share.SharedFile
import java.io.File

/**
 * One chat: a new one when [storedSessionId] is null, else the stored session to resume.
 *
 * Everything runs on [dispatcher] (single-threaded: Main in the app), so the mutable fields below need no lock.
 * Live events are applied only once a live session is bound, and only for that live id. On a reconnect the
 * session is resumed (re-binding the reducer), its missed events replayed from `session.events.since`, and
 * open requests re-adopted; live events arriving meanwhile are held and applied after the replay.
 */
class ChatViewModel(
    private val backend: ChatBackend,
    private val storedSessionId: String?,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val flair: () -> String = ThinkingFlair::next,
    /**
     * Whether this chat takes part in sharing: takes shares ([takePendingShare]) and is remembered as the last chat.
     * False for the device-assistant sheet.
     */
    private val sharing: Boolean = true,
    /** The clock (milliseconds, monotonic) of the live voice meter. */
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) : ViewModel() {
    private val session = GatewaySession(backend.transport) { backend.settings.value?.profile }
    private val _state = MutableStateFlow(ChatUiState(loading = storedSessionId != null, isNew = storedSessionId == null))
    val state: StateFlow<ChatUiState> = _state.asStateFlow()

    private val _closed = Channel<Unit>(Channel.CONFLATED)

    /** Emits once the session was archived or deleted from this screen. */
    val closed: Flow<Unit> = _closed.receiveAsFlow()

    private val _branched = Channel<String>(Channel.CONFLATED)

    /** Emits the stored id of a session this screen made and wants shown (a branch). */
    val branched: Flow<String> = _branched.receiveAsFlow()

    private var opened = false
    private var opening = false
    private var lost = false

    /** One automatic open() retry per connection-state transition; reset whenever the state changes. */
    private var openRetried = false
    private var userCounter = 0L

    /** [send] already waited once for the slash catalog: a server that cannot give one must not hold every send. */
    private var catalogAwaited = false

    /** That wait is in flight: another Send tap does nothing until it has decided. */
    private var awaitingCatalog = false

    /** What a failed send carried, by its bubble's local id, for Retry / Dismiss. */
    private data class FailedSend(
        val text: String,
        val attachments: List<PendingAttachment>,
        val voice: Boolean = false,
        val interrupted: Boolean = false,
        val surface: String? = null,
        val voiceContext: String? = null,
        /** What is submitted when it is not [text] with its attachments: a slash command's expansion (a skill, `/plan`). */
        val prompt: String? = null,
        /**
         * A spoken turn that must run on the chat's own model: Hermes runs a `voice_turn` on its voice chat model
         * (`auxiliary.voice_chat`) whatever the chat's model is, so a turn with a picture of the screen, or one in a
         * chat the assistant model was set on, is sent without the mark.
         */
        val ownModel: Boolean = false,
        /**
         * The message's identity on Hermes 1.0 ([GatewaySession.submit]): a Retry after a drop that lost the reply
         * sends the same one, so a submission the server already took is answered with it instead of running twice.
         * A send the server refused, or purged from its queue, is retried under a new one ([retrySend]). A rebuilt
         * history that holds a user row under it shows the drop did reach Hermes: the Not sent copy goes ([dropDelivered]).
         */
        val submissionId: String = newSubmissionId(),
        /**
         * The [attachments] (local ids) Hermes no longer had when it refused the send (T2): staged images its cache
         * dropped ([stagedFileGone]). The bubble says so ([captions]); Retry does not send them again, and neither Retry
         * nor Dismiss puts them back in the composer ([retrySend], [dismissFailed]).
         */
        val expired: Set<String> = emptySet(),
    ) {
        /** The failed bubble's attachment captions: an [expired] file asks to be attached again. */
        fun captions(): List<String> = attachments.map { if (it.localId in expired) "${it.name} expired. Attach it again." else it.name }
    }

    private val failedSends = mutableMapOf<String, FailedSend>()

    /**
     * What each send the server queued carried, by bubble id, while it waits: a turn end that purges the queue turns
     * its bubble failed ([ChatReducer]), and Retry / Dismiss then read it from here ([failedSend]).
     */
    private val queuedSends = mutableMapOf<String, FailedSend>()
    private val sync = ChatReconnector(
        session, backend, CoroutineScope(viewModelScope.coroutineContext + dispatcher), storedSessionId, flair, _state,
        onRebuilding = { voice.beginRebuild() },
        onRebuilt = { before, liveChanged, rows ->
            restorePurgedSends(before, rowsKept = false) // a resume retires never-drained queue rows
            dropDelivered(rows)
            restoreFailedSends()
            voice.rebased(before)
            if (liveChanged) edits.onLiveChanged()
        },
    )

    /** The share waiting when this chat was created: the only NewChat share it takes ([takePendingShare]). */
    private val shareAtStart: SharedContent? = if (sharing) backend.pendingShare.value else null

    /** Cached copies behind the composer's shared attachments ([attachShared]), deleted once each is released. */
    private val sharedSources = mutableMapOf<PickedFile, SharedFile>()

    private val attachments = ChatAttachments(
        session, backend, CoroutineScope(viewModelScope.coroutineContext + dispatcher), io, _state,
        onReleased = { picked -> sharedSources.remove(picked)?.let(backend::deleteSharedFile) },
        liveSession = ::liveSession,
    )

    private val edits = ChatEdits(
        session, backend, CoroutineScope(viewModelScope.coroutineContext + dispatcher), _state, attachments, flair,
        forgetFailed = { ids -> ids.forEach { id -> failedSends.remove(id); offline.forgetUnsent(id) } },
        reload = { reloadHistory(it) },
    ) { "u-l${++userCounter}" }

    private val sides = ChatSides(session, backend, CoroutineScope(viewModelScope.coroutineContext + dispatcher), _state)

    private val subagents = ChatSubagents(session, backend, CoroutineScope(viewModelScope.coroutineContext + dispatcher), _state)

    private val commands = ChatCommands(
        session, backend, CoroutineScope(viewModelScope.coroutineContext + dispatcher), _state,
        reload = { live -> reloadHistory(live, carry = true) },
        send = { live, shown, prompt -> startTurn(live, shown, emptyList(), fromComposer = false, prompt = prompt) },
        openModels = { showMenu(ChatMenu.Model) },
        compact = { compact() },
        fork = { fork() },
    )

    private val processes = ChatProcesses(session, backend, CoroutineScope(viewModelScope.coroutineContext + dispatcher), _state)

    private val offline = ChatOffline(
        backend, CoroutineScope(viewModelScope.coroutineContext + dispatcher), _state, storedSessionId ?: ChatStore.NEW_CHAT,
        deliver = { text -> sendText(text) },
    ) { "o-l${++userCounter}" }

    private val media = ChatMedia(backend, CoroutineScope(viewModelScope.coroutineContext + dispatcher), io, _state)

    /** The chat holds its history: a new chat at once, a stored one once `session.resume` has bound it. */
    private val history = MutableStateFlow(if (storedSessionId == null) ChatHistory.Loaded else ChatHistory.Loading)

    private val voice = ChatVoice(
        backend,
        CoroutineScope(viewModelScope.coroutineContext + dispatcher),
        _state,
        { text, interrupted -> sendText(text, voice = true, interrupted = interrupted) },
        history,
        sendLive = ::sendLive,
        interrupt = ::interrupt,
        now = now,
        onTakenOver = ::closeVoice, // another chat opened phone or live voice: close as ON_STOP does
    )

    /** The Mic tap's status call in flight ([openVoice]). */
    private var voiceStart: Job? = null

    /** The server's voice engine status (null: not GPT-Live, or the probe failed), once [liveProbed]. */
    private var liveStatus: VoiceLiveStatusDto? = null

    /** A probe has answered (positively or not); its verdict is kept for the VM's lifetime ([probeLive]). */
    private var liveProbed = false

    /** The live id last passed to [ChatBackend.bindSession]: released when the chat goes. */
    private var boundLive: String? = null
    private var liveProbe: Deferred<VoiceLiveStatusDto?>? = null

    private val chat get() = _state.value.chat
    private fun setChat(block: (ChatState) -> ChatState) = _state.update { it.copy(chat = block(it.chat)) }
    private fun launch(block: suspend () -> Unit) = viewModelScope.launch(dispatcher) { block() }

    init {
        storedSessionId?.let(backend::takeDraft)?.let { draft ->
            _state.update { it.copy(input = draft) }
            // A branch's message ([branch]): the draft saver skips the composer's first value, so it is kept here,
            // or leaving the branch before changing it would lose it.
            if (sharing) offline.saveDraft(draft)
        }
        if (sharing) {
            _state.update { it.copy(offlineSendMinutes = backend.settings.value?.offlineSendMinutes ?: it.offlineSendMinutes) }
            startOffline()
        }
        launch { backend.hermes.collect { h -> _state.update { it.copy(gatewayStatus = h.gatewayStatus()) } } }
        launch { backend.events.collect(sync::onEvent) }
        launch { backend.events.collect(processes::onEvent) }
        if (sharing) processes.start()
        launch { backend.serverRequests.collect(sync::onRequest) }
        launch { backend.connection.collect(::onConnection) }
        // A card that settled (or left the transcript) has nothing in flight any more.
        launch {
            _state.map { s -> s.answeringConnections.filterNotTo(mutableSetOf()) { op -> openConnection(s.chat.items, op) } }
                .filter { it.isNotEmpty() }
                .collect { done -> _state.update { it.copy(answeringConnections = it.answeringConnections - done) } }
        }
        // The live voice notification's End: only a chat with the live engine open answers it.
        launch { backend.liveVoiceEndRequests.collect { if (voice.liveOpen) closeVoice() } }
        // The voice engine is asked once the connection is up, again on every reconnect and when the setting flips
        // on, so a Mic tap rarely waits for it.
        launch {
            backend.connection.collect { c ->
                if (c == ConnectionState.Connected && backend.liveVoiceEnabled && sharing) probeLive()
            }
        }
        launch {
            backend.settings.map { it?.liveVoice == true }.distinctUntilChanged().drop(1).collect { on ->
                if (on && sharing && backend.connection.value == ConnectionState.Connected) probeLive()
            }
        }
        // A live session whose Hermes stays unreachable would only apologise: it ends after the grace (a reconnect
        // flap does not).
        launch {
            val liveUp = _state.map { s -> s.voice?.live?.let { it.ended == null } == true }
            val down = combine(backend.connection, liveUp) { c, up -> c != ConnectionState.Connected && up }
            down.distinctUntilChanged().collectLatest { isDown ->
                if (!isDown) return@collectLatest
                delay(LIVE_OFFLINE_GRACE_MS)
                if (voice.liveOpen) voice.close(ChatVoice.HERMES_UNREACHABLE)
            }
        }
        launch {
            backend.settings.filterNotNull().map { it.voiceLanguage }.distinctUntilChanged().collect { tag ->
                _state.update { it.copy(voiceLanguage = tag) }
            }
        }
        launch {
            // Lets notifications open the stored session that asked, knowing only its live id.
            _state.map { it.chat.liveSessionId to it.chat.storedSessionId }.distinctUntilChanged().collect { (live, stored) ->
                if (live != null) {
                    // Also when the circled part stopped waiting for the session ([sendScreenPart]) or a newer one went at once.
                    _state.update { if (it.assistNote == STILL_CONNECTING) it.copy(assistNote = null) else it }
                    backend.bindSession(live, stored)
                    boundLive = live
                    attachments.onLiveSession(live)
                }
            }
        }
        if (sharing) {
            launch {
                // "Continue last chat" on the share card: the chat that last bound a stored id (resumed, created,
                // rotated).
                _state.map { it.chat.storedSessionId }.filterNotNull().distinctUntilChanged()
                    .collect { backend.rememberLastChat(it) }
            }
        }
        open()
    }

    /**
     * The chat's life without Hermes ([ChatOffline]): what the phone kept is loaded, the composer's text is kept as
     * the draft, the idle transcript is saved as the copy to open offline, and messages written offline go out once
     * Hermes is back. Not for the device-assistant sheet, which keeps nothing.
     */
    @OptIn(FlowPreview::class)
    private fun startOffline() {
        offline.start(transcript = storedSessionId != null)
        // A new chat keeps its draft and waiting messages under "new" only until it has a stored id; then they move
        // there, so they neither leak into the next new chat nor go missing when this one is reopened. The first id
        // only: a later rotation (compaction) keeps the key, as it does for a resumed chat.
        if (storedSessionId == null) launch { _state.map { it.chat.storedSessionId }.filterNotNull().first().let(offline::rekey) }
        launch {
            backend.settings.filterNotNull().map { it.offlineSendMinutes }.distinctUntilChanged()
                .collect { minutes -> _state.update { it.copy(offlineSendMinutes = minutes) } }
        }
        // The draft also keeps the messages a dropped connection failed ([ChatOffline.unsent]).
        launch {
            combine(_state.map { it.input }.distinctUntilChanged(), offline.unsent) { input, _ -> offline.draft(input) }
                .distinctUntilChanged().drop(1).debounce(DRAFT_SAVE_MS).collect(offline::saveDraft)
        }
        launch {
            _state.filter { it.savedAt == null && !it.loading && it.chat.status == AgentStatus.Idle && it.chat.liveSessionId != null }
                .mapNotNull { s -> s.chat.storedSessionId?.let { it to s.chat.items } }
                .distinctUntilChanged()
                .debounce(TRANSCRIPT_SAVE_MS)
                .collect { (stored, items) -> offline.saveTranscript(stored, items) }
        }
        launch {
            _state.map { it.outbox.isNotEmpty() && !it.offline && !it.loading && it.chat.liveSessionId != null }
                .distinctUntilChanged()
                .collect { ready -> if (ready) offline.flush() }
        }
    }

    /** The status line's "2 running" was tapped. */
    fun openProcesses() = processes.openSheet()
    fun closeProcesses() = processes.closeSheet()

    /** Stop on one background command in the sheet. */
    fun stopProcess(id: String) = processes.stop(id)

    /** Cancel on a message that waits for the connection: it goes back to the composer. */
    fun cancelOffline(id: String) = offline.cancel(id)

    // ---- lifecycle --------------------------------------------------------------------------------

    /**
     * Creates or resumes the session (idempotent; retried on the next `Connected` if it failed).
     *
     * A stored chat that shows its saved transcript ([ChatUiState.savedAt]) keeps it while a resume Hermes failed with
     * the socket up is asked again after each of [ChatReconnector.RETRY_PAUSES_MS] ([resumeKeepingSaved], T7): no
     * error, no toast, and [opening] stays set, so Retry and a `Connected` start no second open meanwhile. Only the
     * last failure shows the error as before. A new chat, and a stored one with no saved copy, fail at once.
     */
    fun open() {
        if (opened || opening) return
        opening = true
        _state.update { it.copy(openError = null) }
        launch {
            var notConnected = false
            try {
                val settings = backend.settings.filterNotNull().first()
                _state.update { it.copy(workspace = it.workspace ?: settings.workspace) }
                if (storedSessionId == null) {
                    create(settings.model, settings.modelProvider)
                } else {
                    _state.update { it.copy(loading = true) }
                    val r = resumeKeepingSaved(storedSessionId)
                    sync.bindResumed(r, rebuild = true)
                    dropDelivered(r.messages)
                    sync.adoptOpen(r.openRequests, r.pendingApproval)
                    sync.adoptConnection(r.pendingConnection)
                    sync.syncWatermark(r.sessionId)
                }
                opened = true
                _state.update { it.copy(savedAt = null) } // Hermes' history replaced the saved copy
                history.value = ChatHistory.Loaded
                sync.adoptRecent()
                if (storedSessionId != null) checkArchived(storedSessionId)
            } catch (c: CancellationException) {
                throw c
            } catch (_: GatewayClosedException) {
                notConnected = true // not connected yet, or dropped: retried on Connected
            } catch (e: Exception) {
                if (backend.connection.value != ConnectionState.Connected) {
                    // Hermes unreachable: the request waited out its timeout rather than failing closed. The chat
                    // stays as it is offline (a stored one with no saved copy shows an empty transcript) and opens
                    // on Connected, without a technical toast.
                    notConnected = true
                } else {
                    val message = "Couldn’t open the chat: ${e.message ?: "gateway error"}"
                    backend.toast(message)
                    _state.update { it.copy(openError = message) } // nothing retries while the socket stays up: the chat offers Retry
                    // Voice stops waiting for the history and shows why (a later Connected may still retry the open).
                    if (history.value == ChatHistory.Loading) history.value = ChatHistory.Failed(message)
                }
            } finally {
                opening = false
                _state.update { it.copy(loading = false) }
            }
            // A Connected that arrived while this attempt was in flight found `opening` set and did nothing.
            if (notConnected && backend.connection.value == ConnectionState.Connected && !openRetried) {
                openRetried = true
                open()
            }
        }
        if (_state.value.models == null) {
            launch { backend.modelOptions().onSuccess { m -> _state.update { it.copy(models = m, model = it.model ?: m.model, provider = it.provider ?: m.provider) } } }
        }
        if (storedSessionId == null && _state.value.workspaces == null) {
            launch { backend.workspaces().onSuccess { w -> _state.update { it.copy(workspaces = w, workspace = it.workspace ?: w.defaultCwd) } } }
        }
    }

    /**
     * [open]'s `session.resume` of [stored]. While the saved transcript is on screen and the socket stays up, a failed
     * resume (not a closed socket) is tried again after each pause; a socket that dropped during a pause ends the
     * attempt as not connected ([GatewayClosedException]: the next `Connected` opens the chat). The last try's
     * failure is [open]'s to show.
     */
    private suspend fun resumeKeepingSaved(stored: String): SessionResumed {
        for (pause in ChatReconnector.RETRY_PAUSES_MS) {
            try {
                return session.resume(stored)
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                if (e is GatewayClosedException || _state.value.savedAt == null || backend.connection.value != ConnectionState.Connected) throw e
            }
            delay(pause)
            if (backend.connection.value != ConnectionState.Connected) throw GatewayClosedException()
        }
        return session.resume(stored)
    }

    private suspend fun create(model: String?, provider: String?) {
        val created = session.create(cwd = _state.value.workspace, model = model, provider = provider)
        val infoModel = (created.info["model"] as? JsonPrimitive)?.contentOrNull
        _state.update {
            it.copy(
                chat = ChatReducer.onSessionInfo(ChatReducer.onSessionBound(it.chat, created.sessionId, created.storedSessionId), created.info),
                model = infoModel ?: model ?: it.model,
                provider = provider ?: it.provider,
            )
        }
    }

    private fun onConnection(s: ConnectionState) {
        openRetried = false
        if (s == ConnectionState.Connected) {
            when {
                lost -> {
                    lost = false
                    sync.reconnect()
                }
                !opened -> open()
            }
        } else if (opened && !lost && s != ConnectionState.Connecting) {
            lost = true
            sync.onLost()
        }
    }

    // ---- composer ---------------------------------------------------------------------------------

    /**
     * The chat screen came to the front (ON_RESUME): takes the waiting share ([ChatBackend.pendingShare]) when it is
     * this chat's, once (compare-and-set). A chat under another screen is never resumed, so it never takes one meant
     * for the fresh chat the share opens. A LastChat share is this chat's when it names this chat's stored id; a
     * NewChat share when this is a new chat created while the share was already waiting ([shareAtStart]): a new chat
     * on screen when the user shared is resumed before the app navigates to the chat opened for the share, and would
     * otherwise take it and then be replaced.
     *
     * Without Hermes a share with files is not taken (they could not be uploaded, and the share would be gone): it
     * waits, and is taken once Hermes is back ([shareWait]).
     */
    fun takePendingShare() {
        if (!sharing) return
        val content = backend.pendingShare.value ?: return
        val mine = when (content.target) {
            ShareTarget.NewChat -> storedSessionId == null && content === shareAtStart
            ShareTarget.LastChat -> content.sessionId != null && content.sessionId == storedSessionId
        }
        if (!mine) return
        if (content.files.isNotEmpty() && _state.value.offline) {
            if (shareWait?.isActive != true) backend.toast("The shared files go in once Hermes is reachable")
            shareWait?.cancel()
            shareWait = launch {
                _state.first { !it.offline }
                takePendingShare()
            }
            return
        }
        if (backend.takeShare(content)) attachShared(content)
    }

    /** A share of this chat's waiting for Hermes ([takePendingShare]). */
    private var shareWait: Job? = null

    /**
     * A share taken off [ChatBackend.pendingShare]: its text goes into the composer (after a blank line when there
     * is a draft already) and its cached files are attached like picked ones. Nothing is sent.
     */
    internal fun attachShared(content: SharedContent) {
        if (content.text.isNotBlank()) {
            _state.update { s ->
                s.copy(input = if (s.input.isBlank()) content.text else s.input + "\n\n" + content.text)
            }
        }
        val picked = content.files.map { f -> FilePickedFile(File(f.path), f.mime).also { sharedSources[it] = f } }
        if (picked.isNotEmpty()) attach(picked)
    }

    fun setInput(text: String) {
        _state.update { it.copy(input = text) }
        if (text.startsWith("/")) commands.load()
    }

    /**
     * Sends the typed text with the ready attachments ([Attachments.promptText]); see [ChatUiState.canSend]. While
     * [ChatUiState.pendingEdit] is set the text replaces that message instead ([ChatEdits]).
     */
    fun send() {
        if (!_state.value.canSend) return
        val text = _state.value.input.trim()
        // Without Hermes the message waits on the phone ([ChatUiState.sendsOffline] let it through).
        if (_state.value.offline) return offline.enqueue(text)
        val live = chat.liveSessionId ?: return backend.toast("Still connecting to Hermes")
        _state.value.pendingEdit?.let { row -> return edits.send(live, text, row) }
        // A slash command the server knows is run, not sent to the model ([ChatCommands]); anything else is a message.
        val slash = text.startsWith("/") && _state.value.attachments.none { it.status == AttachmentStatus.Ready }
        if (awaitingCatalog) return // a second tap while the first waits below
        if (slash && _state.value.commands == null && !catalogAwaited) {
            // Sent before the catalog answered (pasted and sent at once): wait for it, once, then decide.
            catalogAwaited = true
            awaitingCatalog = true
            launch {
                try {
                    commands.load()
                    commands.awaitLoaded()
                } finally {
                    awaitingCatalog = false
                }
                if (_state.value.input.trim() == text) send()
            }
            return
        }
        if (slash && commands.run(live, text)) return
        startTurn(live, text, attachments.takeReady(), fromComposer = true)
    }

    /** Overflow "Send as side question" / "Send as background task": the composer's text, without attachments; see [ChatSides]. */
    fun sendAside(kind: SideKind) = sides.send(kind)

    /**
     * Overflow "Steer now": the composer's text goes into the running turn (`session.steer`), which reads it after
     * its current tool call; nothing is stopped and no turn is queued. Attachments are not sent with it. When no turn
     * runs any more the text is sent as a normal message: the server answers `rejected`, or refuses a turn that ended
     * before the steer reached it (Hermes 1.0 `stale_generation`), or one whose agent is still being built (Hermes
     * 0.23's 4010 while the turn is live) (TC-7). Any other failed call puts the text back.
     */
    fun steer() {
        val s = _state.value
        val text = s.input.trim()
        if (!ChatSides.steerable(s)) return
        val live = chat.liveSessionId ?: return
        if (s.attachments.any { it.status == AttachmentStatus.Ready }) backend.toast("Attachments aren’t sent with a steer")
        val localId = "u-l${++userCounter}"
        _state.update { it.copy(input = "", menu = null, chat = ChatReducer.onSteered(it.chat, text, localId)) }
        // Stop drops an unread steer: its bubble then turns Not sent, and Retry needs its text.
        queuedSends[localId] = FailedSend(text, emptyList())
        launch {
            try {
                if (session.steer(live, text) == STEER_REJECTED) {
                    queuedSends.remove(localId)
                    setChat { ChatReducer.onSteerDropped(it, localId) }
                    if (chat.liveSessionId == live) startTurn(live, text, emptyList(), fromComposer = false)
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                queuedSends.remove(localId)
                setChat { ChatReducer.onSteerDropped(it, localId) }
                if (steerMissedTurn(e) && chat.liveSessionId == live) return@launch startTurn(live, text, emptyList(), fromComposer = false)
                _state.update { it.copy(input = it.input.ifEmpty { text }) }
                backend.toast("Couldn’t steer: ${e.message ?: "gateway error"}")
            }
        }
    }

    /**
     * A `session.steer` refusal that means no turn could take it ([steer], TC-7): Hermes 1.0 names a turn that ended
     * before the steer arrived (`stale_generation`); Hermes 0.23 answers 4010 ("agent does not support steer") while
     * the turn's agent is still being built, so only while the turn is still live here.
     */
    private fun steerMissedTurn(e: Exception) =
        e is RpcException && (e.message == STALE_GENERATION || e.code == STEER_UNSUPPORTED && _state.value.status.turnLive)

    /**
     * "Branch from here" on message [id]: a new chat that holds this one up to that message, opened in its place;
     * this chat stays as it is. From a reply the branch ends with that reply. From one of the user's own messages it
     * ends before it and the message waits in the new chat's composer, to be changed and sent. Hermes counts a
     * branch in user and assistant rows that have text ([ChatBranch.count], taken from a fresh history read, not
     * from the screen) and does not copy tool rows.
     */
    fun branch(id: String) {
        _state.update { it.copy(messageMenu = null) }
        val item = chat.items.firstOrNull { it.id == id } ?: return
        val row = ChatBranch.row(item) ?: return
        if (!_state.value.writable) return backend.toast("Not connected to Hermes")
        val live = chat.liveSessionId ?: return backend.toast("Still connecting to Hermes")
        if (_state.value.branching) return
        _state.update { it.copy(branching = true) }
        launch {
            try {
                val cut = ChatBranch.count(session.history(live), row) ?: return@launch backend.toast("Couldn’t branch: that message is no longer in the chat")
                val child = session.branch(live, cut.count, cut.through)
                // The new chat's screen opens its own live session.
                runCatching { session.close(child.sessionId) }
                if (child.messages.lastOrNull()?.rowTextMatches(cut.last) == false) {
                    backend.deleteSession(child.storedSessionId)
                    return@launch backend.toast("Couldn’t branch at that message")
                }
                cut.draft?.let { backend.putDraft(child.storedSessionId, it) }
                _branched.trySend(child.storedSessionId)
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                backend.toast("Couldn’t branch: ${e.message ?: "gateway error"}")
            } finally {
                _state.update { it.copy(branching = false) }
            }
        }
    }

    /**
     * A bare `/fork` typed on Hermes 1.0 ([ChatCommands], D15): [branch] from the chat's latest message that offers
     * "Branch from here" ([ChatBranch.offered]), as if it were tapped there; a toast when no message offers one yet.
     */
    private fun fork() {
        val items = chat.items
        val last = items.lastOrNull { ChatBranch.offered(items, it) } ?: return backend.toast("Nothing to branch from yet")
        branch(last.id)
    }

    private fun app.tsukaima.data.gateway.TranscriptMessage.rowTextMatches(expected: String) = text.trim() == expected.trim()

    /** "Watch" on a subagent row: its page with the child's live transcript, Stop and a message field; see [ChatSubagents]. */
    fun openSubagent(id: String) = subagents.open(id)

    fun closeSubagent() = subagents.close()

    /** Stop on the subagent page: ends that child only. */
    fun stopSubagent() = subagents.stop()

    /** The subagent page's message: goes into that child; [done] gets whether it was taken. */
    fun steerSubagent(text: String, done: (Boolean) -> Unit) = subagents.steer(text, done)

    /** "Edit" on user message [id]: its text goes into the composer and the next [send] replaces it; see [ChatEdits]. */
    fun editMessage(id: String) = edits.edit(id)

    /** A tap on the composer's "Editing" caption: leaves edit mode and clears the text. */
    fun cancelEdit() = edits.cancel()

    /** "Regenerate" on reply [assistantId]: its user message is sent again in its place; see [ChatEdits]. */
    fun regenerate(assistantId: String) = edits.regenerate(assistantId)

    /**
     * Sends [text] (trimmed) without attachments, leaving the composer alone (voice mode). False, with a toast,
     * when Hermes is unreachable, the chat archived, the context is being compacted, or no live session is open
     * yet. The status turns Thinking before this returns. [voice] marks a spoken turn and [interrupted] a barge-in on
     * the previous spoken reply; both go to Hermes (`voice_turn`, `interrupted`).
     */
    fun sendText(text: String, voice: Boolean = false, interrupted: Boolean = false): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        if (!_state.value.writable) return false.also { backend.toast("Not connected to Hermes") }
        if (_state.value.compacting) return false.also { backend.toast("Compacting the context, try again in a moment") }
        val live = chat.liveSessionId ?: return false.also { backend.toast("Still connecting to Hermes") }
        startTurn(live, trimmed, emptyList(), fromComposer = false, voice = voice, interrupted = interrupted, screen = if (voice) takeScreen() else null)
        return true
    }

    // ---- the assistant sheet's picture of the screen ----------------------------------------------

    private var screenSource: (() -> ScreenPicture?)? = null
    private var screenPart: ScreenPicture? = null

    /** The circled part not yet sent: waiting for the turn it stopped to end, or for the chat's live session. */
    private var screenPartJob: Job? = null

    /**
     * The assistant sheet: where the whole screen comes from when the user speaks without circling. [source] is asked
     * only when a spoken turn is actually sent ([sendText] with `voice`, or a live delegation), so a word the
     * recogniser merely overheard sends nothing; it hands the picture over once. Null, or [closeVoice], forgets it.
     * The picture's upload is reported to it ([ScreenPicture.reported]).
     */
    fun offerScreen(source: (() -> ScreenPicture?)?) {
        screenSource = source
        voice.liveNote = if (source != null) SCREEN_NOTE else null
    }

    /**
     * The assistant sheet: the part of the screen the user circled, answered at once. Phone voice: its own spoken
     * turn, [SCREEN_PART_PROMPT] with the picture; the answer being spoken stops, and [interruptRunning] (a corrected
     * frame) first stops the turn still answering the earlier part. Live voice: the app puts the same
     * question to Hermes itself and the voice speaks the answer ([LiveVoiceController.ask]).
     *
     * A part circled before the chat has its live session (the sheet shows the screen at once, the session follows)
     * waits for it. One part waits at a time ([screenPartJob]): a newer frame replaces it, so a frame the user
     * corrected is never answered.
     *
     * Delivered means Hermes accepted the upload ([uploadScreen] returned its attachment); that is reported to
     * [picture], as is a part that gave up waiting for the live session. A part a newer frame replaced reports nothing.
     *
     * With the phone voice open, the part's turn is claimed for it just before it is sent ([ChatVoice.claimTurn], T3):
     * the voice waits for that turn instead of listening over it, and a reply the user cut off for it (the tap above)
     * marks this turn `interrupted`, not the next spoken one.
     */
    fun sendScreenPart(picture: ScreenPicture, interruptRunning: Boolean) {
        screenPartJob?.cancel()
        if (voice.liveOpen) {
            // The app asks Hermes itself ([sendLive] takes the picture): the voice model cannot read it and may not
            // hand over. Before the session is up the picture waits for the voice's first request instead.
            screenPart = picture
            voice.askLive(SCREEN_PART_PROMPT, SCREEN_ASK_NOTE)
            return
        }
        // An answer still being read aloud is about something else now.
        if (_state.value.voice?.phase == VoicePhase.Speaking) voice.tapIndicator()
        val live = chat.liveSessionId
        val stop = interruptRunning && _state.value.status.turnLive
        if (live != null && !stop) {
            val interrupted = voice.claimTurn()
            return startTurn(live, SCREEN_PART_PROMPT, emptyList(), fromComposer = false, voice = true, interrupted = interrupted, screen = picture)
        }
        if (live == null) _state.update { it.copy(assistNote = STILL_CONNECTING) }
        if (stop && !chat.stopRequested) interrupt() // an earlier correction may have stopped it already
        screenPartJob = launch {
            val bound = live ?: liveSession() ?: return@launch picture.reported(false)
            if (live == null) _state.update { if (it.assistNote == STILL_CONNECTING) it.copy(assistNote = null) else it }
            if (stop) withTimeoutOrNull(SCREEN_INTERRUPT_MS) { _state.first { !it.status.turnLive } }
            // Claimed only now: a part that gave up or was replaced above must not leave the voice waiting for a turn.
            val interrupted = voice.claimTurn()
            startTurn(bound, SCREEN_PART_PROMPT, emptyList(), fromComposer = false, voice = true, interrupted = interrupted, screen = picture)
        }
    }

    /** The picture for the spoken turn starting now: a circled part waiting for the live voice, else the whole screen. */
    private fun takeScreen(): ScreenPicture? = screenPart.also { screenPart = null } ?: screenSource?.invoke()

    /** Queues [image] on [live] for the turn about to be submitted; null (with a note on the sheet) when it fails. */
    private suspend fun uploadScreen(live: String, image: PickedFile): PendingAttachment? =
        try {
            val bytes = withContext(io) { image.open().use(Attachments::readCapped) } ?: throw java.io.IOException("too large")
            val base64 = withContext(io) { java.util.Base64.getEncoder().encodeToString(bytes) }
            val r = session.attachImage(live, base64, SCREEN_NAME)
            if (!r.attached) throw java.io.IOException(r.message ?: "not attached")
            _state.update { if (it.assistNote == PICTURE_FAILED) it.copy(assistNote = null) else it } // an earlier one's
            PendingAttachment(
                "screen-${++userCounter}", SCREEN_NAME, AttachmentKind.Image, bytes.size.toLong(), AttachmentStatus.Ready,
                serverPath = r.path, liveSessionId = live,
            )
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            _state.update { it.copy(assistNote = PICTURE_FAILED) }
            null
        }

    /**
     * A GPT-Live delegation: sends [prompt] (the user's last words) with [context] (the recent spoken exchange) as a
     * `voice-live` turn. Not queued unless the live engine asks for it with [queued]: it interrupts a running turn
     * first, but a turn waiting on a request card is not interrupted and the delegation goes behind it (D12). As
     * [sendText] otherwise: the user bubble is in (and, when not queued, the status Thinking) before this returns.
     */
    fun sendLive(prompt: String, context: String, queued: Boolean = false): Boolean {
        val trimmed = prompt.trim()
        if (trimmed.isEmpty()) return false
        if (!_state.value.writable) return false.also { backend.toast("Not connected to Hermes") }
        if (_state.value.compacting) {
            return false.also { backend.toast("Compacting the context, try again in a moment") }
        }
        val live = chat.liveSessionId ?: return false.also { backend.toast("Still connecting to Hermes") }
        startTurn(
            live, trimmed, emptyList(), fromComposer = false, surface = VOICE_LIVE, voiceContext = context,
            screen = takeScreen(), liveQueued = queued,
        )
        return true
    }

    /**
     * Adds the user bubble (status Thinking) and submits it; [fromComposer] also clears the typed text. While a turn
     * runs a typed send is queued behind it (never a redirect that would end it); a voice turn is not. [prompt]: what
     * is submitted when it is not [text] (a slash command's expansion; the bubble shows the command).
     */
    private fun startTurn(
        live: String, text: String, sent: List<PendingAttachment>, fromComposer: Boolean,
        voice: Boolean = false, interrupted: Boolean = false, surface: String? = null, voiceContext: String? = null,
        prompt: String? = null, screen: ScreenPicture? = null, liveQueued: Boolean = false,
    ) {
        val localId = "u-l${++userCounter}"
        pruneQueuedSends()
        val queued = mustQueue(voice, surface, liveQueued)
        _state.update {
            val chat = ChatReducer.onSubmitted(
                it.chat, text, localId, flair, sent.map(PendingAttachment::name) + listOfNotNull(screen?.let { SCREEN_NAME }),
                promptText = prompt ?: Attachments.promptText(text, sent), imagesSent = screen != null || sent.any { a -> a.queued }, queued = queued,
                now = WallClock.now(),
            )
            if (fromComposer) it.copy(input = "", chat = chat) else it.copy(chat = chat)
        }
        val request = FailedSend(text, sent, voice, interrupted, surface, voiceContext, prompt, ownModel = screen != null || assistModelFor == live)
        val modelSwitch = assistModelJob
        launch {
            modelSwitch?.join() // the assistant's first turn runs on its own model, not the one before it
            if (screen == null) return@launch submit(live, localId, text, sent, request, queued)
            // The user circled or spoke: the picture and its turn go together even if the sheet closes meanwhile.
            // A picture left queued without its turn would ride along with whatever is asked next in this chat.
            withContext(NonCancellable) {
                val upload = uploadScreen(live, screen.image)
                screen.reported(upload != null)
                val all = sent + listOfNotNull(upload)
                submit(live, localId, text, all, request.copy(attachments = all), queued)
            }
        }
    }

    /**
     * Submits user message [localId]. A failure keeps the bubble, marked failed with Retry and Dismiss; its text
     * and attachments wait in [failedSends] (not back in the composer, which would show them twice). A refusal that
     * says this socket must resume the session first ([resumeRequired], T7) also resumes it once ([ChatReconnector.reconnect]);
     * the bubble stays Not sent for the user's Retry. A refusal because a staged file expired ([stagedFileGone], T2)
     * marks those files on the failed send and its bubble's captions.
     */
    private suspend fun submit(
        live: String, localId: String, text: String, sent: List<PendingAttachment>, request: FailedSend,
        queued: Boolean = false,
    ) {
        try {
            val accepted = session.submit(
                live, request.prompt ?: Attachments.promptText(text, sent), request.voice && !request.ownModel, request.interrupted, queued = queued,
                surface = request.surface, voiceContext = request.voiceContext, submissionId = request.submissionId,
            )
            attachments.sent(sent)
            offline.forgetUnsent(localId)
            if (queued && accepted.status == QUEUED) queuedSends[localId] = request
            setChat { ChatReducer.onSubmitAccepted(it, localId, accepted.userRowId, status = accepted.status) }
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            // A refusal ran nothing; a drop or a timeout may have reached Hermes, so Retry keeps the identity.
            val expired = if (stagedFileGone(e, sent)) sent.filter { it.queued }.mapTo(HashSet()) { it.localId } else emptySet()
            val failed = if (e is RpcException) request.copy(submissionId = newSubmissionId(), expired = expired) else request
            failedSends[localId] = failed
            // Typed text a drop failed is kept in the draft too: the bubble alone dies with the screen (h:data-loss-7).
            if (e !is RpcException && !request.voice && request.surface == null && sent.isEmpty()) offline.keepUnsent(localId, text)
            else offline.forgetUnsent(localId)
            // A queued send that failed leaves the live turn running.
            val captions = failed.captions().takeIf { expired.isNotEmpty() }
            setChat { c -> c.copy(items = c.items.markFailed(localId, true, captions = captions), status = if (queued) c.status else unlessOffline(c.status, AgentStatus.Idle)) }
            backend.toast("Message not sent: ${e.message ?: "gateway error"}")
            // This socket no longer follows the session on Hermes 1.0: subscribe again, unless a resume runs already.
            if (resumeRequired(e) && !sync.reconnecting) sync.reconnect()
        }
    }

    /**
     * Hermes 1.0 refuses a `prompt.submit` whose staged image its cache no longer holds with a bare `invalid_params`
     * (gateway/session_ingress_media.py `admit_attachments`: a staging file that is gone, with no earlier admission
     * under the same id, is refused with neither field nor detail). It names no file, so every staged attachment
     * ([PendingAttachment.queued]) of [sent] counts as expired, and a send without one is an ordinary refusal.
     */
    private fun stagedFileGone(e: Exception, sent: List<PendingAttachment>) =
        e is RpcException && e.message == INVALID_PARAMS && (e.data as? JsonObject)?.get("field") == null && sent.any { it.queued }

    /**
     * Hermes 1.0 refuses a call on a session this socket is not subscribed to with `permission_denied` and
     * `{field: subscription, detail: resume required}` (gateway/session_contract.py `SUBSCRIPTION_REQUIRED`).
     */
    private fun resumeRequired(e: Exception): Boolean {
        val data = (e as? RpcException)?.data as? JsonObject ?: return false
        fun key(name: String) = (data[name] as? JsonPrimitive)?.contentOrNull
        return e.message == PERMISSION_DENIED && (key("detail") == RESUME_REQUIRED || key("field") == SUBSCRIPTION)
    }

    /**
     * Retry on a failed bubble: submits the same text and attachments again. Images queued in a live session that
     * has since been replaced are gone from the server, so such a send is put back in the composer instead (the
     * images show as failed there, ready for their own retry). A send refused because a staged file expired
     * ([FailedSend.expired], T2) is not submitted either: it goes back to the composer without the expired files.
     */
    fun retrySend(localId: String) {
        val failed = failedSend(localId) ?: return
        if (chat.items.none { it.id == localId }) {
            failedSends.remove(localId) // the transcript was rebuilt from history meanwhile
            offline.forgetUnsent(localId)
            queuedSends.remove(localId)
            return
        }
        if (!_state.value.writable) return backend.toast("Not connected to Hermes")
        val live = chat.liveSessionId ?: return backend.toast("Still connecting to Hermes")
        if (failed.expired.isNotEmpty()) {
            dismissFailed(localId)
            return backend.toast("Attach the file again, then send")
        }
        // A purged queued send's images went with it on the server: they cannot be sent again as they were.
        val imagesGone = localId in queuedSends && failed.attachments.any { it.queued }
        if (imagesGone || failed.attachments.any { it.queued && it.liveSessionId != live }) {
            dismissFailed(localId)
            return backend.toast("Attach the images again, then send")
        }
        // A queued send the turn end purged was taken and dropped: under its old identity Hermes 1.0 would not run it.
        val request = if (failedSends.remove(localId) != null) failed else failed.copy(submissionId = newSubmissionId())
        queuedSends.remove(localId)
        val queued = mustQueue(failed.voice, failed.surface)
        setChat { c ->
            val items = c.items.markFailed(localId, false, queued)
            c.copy(items = items, status = if (queued) c.status else AgentStatus.Thinking(flair()))
        }
        launch { submit(live, localId, failed.text, failed.attachments, request, queued) }
    }

    /** The reasoning header of message [id] was tapped. */
    fun toggleReasoning(id: String) = setChat { ChatReducer.toggleReasoning(it, id) }

    /** A folded step group of an earlier turn was tapped. */
    fun toggleSteps(id: String) = setChat { ChatReducer.toggleSteps(it, id) }

    /**
     * Replaces the transcript with live session [live]'s stored history (failed sends kept); a failure toasts.
     * [carry] keeps the rows the history never holds (notices, command outputs, the todo card).
     */
    private suspend fun reloadHistory(live: String, carry: Boolean = false) {
        attempt("Couldn’t reload the chat") {
            val messages = session.history(live)
            val before = chat.items
            if (chat.liveSessionId != live) return@attempt
            setChat { it.copy(items = ChatReducer.rebuild(ChatReducer.fromHistory(messages), it.items, carry = carry)) }
            restorePurgedSends(before, rowsKept = true)
            dropDelivered(messages)
            restoreFailedSends()
        }
    }

    /**
     * A rebuilt transcript keeps the sends Stop purged as Not sent ([ChatReducer.withPurged]): on their own history
     * row when the history read keeps it ([rowsKept]: a same-live reload; a resume retires it), else at the end. Retry /
     * Dismiss data follows an echo to the row's id. [before] is the transcript the rebuild replaced.
     */
    private fun restorePurgedSends(before: List<ChatItem>, rowsKept: Boolean) {
        if (before.none { it is ChatItem.UserMessage && it.failed && it.id in queuedSends }) return
        val (items, ids) = ChatReducer.withPurged(chat.items, before, queuedSends.keys, rowsKept)
        for ((old, new) in ids) queuedSends.remove(old)?.let { queuedSends[new] = it }
        setChat { it.copy(items = items) }
    }

    /**
     * A send that failed without a refusal (a drop, a timeout) may have reached Hermes after all (T8): when the
     * history [rows] a rebuild read hold a user row under its [FailedSend.submissionId] (Hermes 1.0 keeps it in the
     * row's metadata), that row is the message, so its Not sent copy goes, with its failed send and its place in the
     * draft. A refused send never matches: its identity was replaced with one never sent. Before [restoreFailedSends].
     */
    private fun dropDelivered(rows: List<TranscriptMessage>) {
        val ids = rows.mapNotNullTo(HashSet()) { it.submissionId }
        val delivered = failedSends.filterValues { it.submissionId in ids }.keys.toSet()
        if (delivered.isEmpty()) return
        delivered.forEach { id -> failedSends.remove(id); offline.forgetUnsent(id) }
        setChat { c -> c.copy(items = c.items.filterNot { it.id in delivered && it is ChatItem.UserMessage && it.failed }) }
    }

    /** A rebuilt transcript holds only what the server stored: the failed bubbles (never sent) are put back at the end. */
    private fun restoreFailedSends() {
        if (failedSends.isEmpty()) return
        setChat { c ->
            val missing = failedSends.filterKeys { id -> c.items.none { it.id == id } }
            if (missing.isEmpty()) c
            else c.copy(items = c.items + missing.map { (id, f) -> ChatItem.UserMessage(id, f.text, f.captions(), failed = true) })
        }
    }

    /**
     * Dismiss on a failed bubble: removes it; its text (if the composer is empty) and attachments go back to the
     * composer — except a purged queued send's images and PDFs, which the server consumed with it, and files that
     * expired ([FailedSend.expired]), which are also taken off the images the next turn would carry.
     */
    fun dismissFailed(localId: String) {
        val purged = localId in queuedSends
        val failed = failedSend(localId).also { failedSends.remove(localId); queuedSends.remove(localId) }
        offline.forgetUnsent(localId) // its text goes back to the composer below, which the draft keeps
        setChat { c -> c.copy(items = c.items.filterNot { it.id == localId && it is ChatItem.UserMessage && it.failed }) }
        if (failed == null) return
        _state.update { if (it.input.isEmpty()) it.copy(input = failed.text) else it }
        val restored = if (purged) failed.attachments.filterNot { it.queued } else failed.attachments
        attachments.restore(restored)
        restored.filter { it.localId in failed.expired }.forEach { attachments.remove(it.localId) }
        chat.liveSessionId?.let(attachments::onLiveSession)
    }

    /**
     * A typed send goes behind the running turn (`queued: true`), and behind earlier queued sends still waiting (the
     * server may be between turns, about to run them): [queuesSends], which the composer shows too. A voice turn never
     * queues; a GPT-Live delegation ([surface] `voice-live`) queues only when the live engine asked ([liveQueued]: a
     * request card waits, D12).
     */
    private fun mustQueue(voice: Boolean, surface: String? = null, liveQueued: Boolean = false) =
        if (surface == VOICE_LIVE) liveQueued else !voice && chat.queuesSends

    /** A failed bubble's send: one that never reached Hermes, or a queued one whose turn end purged it. */
    private fun failedSend(localId: String): FailedSend? =
        failedSends[localId] ?: queuedSends[localId]?.takeIf {
            chat.items.any { item -> item.id == localId && item is ChatItem.UserMessage && item.failed }
        }

    /** Forgets queued sends that ran (their bubble is neither waiting nor failed) or left the transcript. */
    private fun pruneQueuedSends() {
        val items = chat.items.associateBy { it.id }
        queuedSends.keys.retainAll { id -> (items[id] as? ChatItem.UserMessage)?.let { it.queued || it.failed || it.steerWaiting } == true }
    }

    /** A failed echo is never [ChatItem.UserMessage.queued]; a retry is queued again while a turn runs. */
    private fun List<ChatItem>.markFailed(localId: String, failed: Boolean, queued: Boolean = false, captions: List<String>? = null) =
        map { if (it.id == localId && it is ChatItem.UserMessage) it.copy(failed = failed, queued = queued, attachments = captions ?: it.attachments) else it }

    /** Uploads picked files at once (creating the session first if needed); see [ChatAttachments]. */
    fun attach(files: List<PickedFile>) {
        // A file is uploaded when picked: without Hermes there is nowhere to put it.
        if (_state.value.offline) return backend.toast("Attachments need a connection to Hermes")
        attachments.attach(files)
    }

    fun removeAttachment(localId: String) = attachments.remove(localId)

    fun retryAttachment(localId: String) = attachments.retry(localId)

    /** A tap on a `MEDIA:` card: download into Downloads and open it; see [ChatMedia]. */
    fun openMedia(path: String) = media.open(path)

    /** The inline preview of image [path] (cached), or null. */
    suspend fun preview(path: String): ImageBitmap? = withContext(dispatcher) { media.preview(path) }

    /** A reply's `![alt](url)` image, decoded (null when it failed; cached either way). */
    suspend fun imagePreview(url: String): ImageBitmap? = withContext(dispatcher) { media.imagePreview(url) }

    /** Whether a reply's image at [url] loads by itself (server origin, or tapped to load); see [ChatMedia.imageAllowed]. */
    fun imageAllowed(url: String): Boolean = media.imageAllowed(url)

    /** The image a `vision_analyze` row looked at, decoded, or why there is none; see [ChatMedia.toolImage]. */
    suspend fun toolImage(tool: ChatItem.ToolCall): ImageResult = withContext(dispatcher) { media.toolImage(tool) }

    /** A tap on a foreign image's "tap to load" card. */
    fun allowImage(url: String) = media.allowImage(url)

    /** The live session id; opens (creates or resumes) the session first and waits for it when there is none. */
    private suspend fun liveSession(): String? {
        chat.liveSessionId?.let { return it }
        open()
        return withTimeoutOrNull(OPEN_WAIT_MS) { _state.map { it.chat.liveSessionId }.filterNotNull().first() }
    }

    /**
     * Stop: interrupts the running turn (`session.interrupt`). The turn then ends with the server's own
     * `message.complete` / `error`, which returns the status line (and the send button) to idle. Stop also purges the
     * server's queue, so that turn end fails the queued sends ([ChatReducer.onStopRequested]). The mark is set before
     * the call (the turn end may beat its answer); the answer only ever takes it back ([ChatReducer.onStopAck]).
     */
    fun interrupt() {
        _state.update { it.copy(menu = null) }
        val live = chat.liveSessionId ?: return
        setChat { ChatReducer.onStopRequested(it, true, keepsQueue = session.stopKeepsQueue) }
        launch {
            var stopped = false
            attempt("Couldn’t stop the agent") {
                if (session.interrupt(live) == NOT_INTERRUPTED) backend.toast("Nothing to stop") else stopped = true
            }
            setChat { ChatReducer.onStopAck(it, stopped, live) }
        }
    }

    fun approve(id: String) = answerApproval(id, ApprovalChoice.once)
    fun deny(id: String) = answerApproval(id, ApprovalChoice.deny)

    /**
     * Answers approval [id] with [choice] (`once`, `session`, `always` or `deny`) through the exact server request
     * (`srq-…` id). A resume's `pending_approval` has no such id and falls back to `approval.respond`, but only with
     * its `request_id`: without one the server would resolve whatever approval is pending, so such a card is inert
     * ([ChatSync.answerable]). A scope the card does not offer is ignored.
     */
    fun answerApproval(id: String, choice: ApprovalChoice) {
        val card = chat.items.firstOrNull { it.id == id } as? ChatItem.Approval ?: return
        if (card.answered || !ChatSync.answerable(card)) return
        if (choice == ApprovalChoice.session && !card.allowSession || choice == ApprovalChoice.always && !card.allowAlways) return
        if (!backend.answeredRequestIds.add(id)) {
            return setChat { ChatReducer.onApprovalAnswered(it, id, flair) } // answered elsewhere (a notification)
        }
        _state.update {
            it.copy(chat = ChatReducer.onApprovalAnswered(it.chat, id, flair), decisions = it.decisions + (id to choice))
        }
        if (!id.startsWith(ChatSync.PENDING_PREFIX)) {
            if (!session.respondApproval(id, choice)) {
                // Not enqueued on a live socket: the server still waits, so let the user try again.
                backend.toast("Couldn’t send the answer: not connected to Hermes")
                reopenAnswer(id)
            }
            return
        }
        val live = chat.liveSessionId ?: return
        launch {
            if (!attempt("Couldn’t send the answer") { session.approvalRespond(live, card.requestId, choice) }) {
                reopenAnswer(id) // the RPC failed, so the server still waits for an answer
            }
        }
    }

    /** Sends the answers to clarify [id] (qid → answer, null = skipped); see [ChatItem.Clarify]. */
    fun answerClarify(id: String, answers: Map<String, String?>) = answerQuestion(id, answers)

    /** "Skip": cancels every question of clarify [id] (a reply without `answers`). */
    fun skipClarify(id: String) = answerQuestion(id, null)

    /** Claims [id] (shared with notifications), marks the card answered, then answers through its srq id. */
    private fun answerQuestion(id: String, answers: Map<String, String?>?) {
        val card = chat.items.firstOrNull { it.id == id } as? ChatItem.Clarify ?: return
        if (card.answered) return
        val shown = answers.orEmpty()
        if (!backend.answeredRequestIds.add(id)) {
            return setChat { ChatReducer.onClarifyAnswered(it, id, shown, flair) } // answered elsewhere
        }
        setChat { ChatReducer.onClarifyAnswered(it, id, shown, flair) }
        if (!session.respondClarify(id, answers)) {
            backend.toast("Couldn’t send the answer: not connected to Hermes")
            reopenAnswer(id)
        }
    }

    /**
     * Sends [value] for masked prompt [id] (`sudo`, `secret`, `vault.*`; a save-login's value is
     * [app.tsukaima.domain.chat.VaultAnswers.saveLogin]); `""` declines. The value
     * goes to the socket only: the card records just whether it was declined, and nothing logs or toasts it.
     */
    fun answerSecret(id: String, value: String) {
        val card = chat.items.firstOrNull { it.id == id } as? ChatItem.SecretPrompt ?: return
        if (card.answered) return
        val declined = value.isEmpty()
        if (!backend.answeredRequestIds.add(id)) {
            return setChat { ChatReducer.onSecretAnswered(it, id, declined, flair) } // answered elsewhere
        }
        setChat { ChatReducer.onSecretAnswered(it, id, declined, flair) }
        if (!session.respondValue(id, value)) {
            backend.toast("Couldn’t send the answer: not connected to Hermes")
            reopenAnswer(id)
        }
    }

    /** Cancel on a masked prompt: answers `""` (skipped / declined). */
    fun declineSecret(id: String) = answerSecret(id, "")

    // ---- connection operations --------------------------------------------------------------------

    /** Operations whose browser leg was opened from this screen: the next [onScreenResumed] wakes them. */
    private val awaitingBrowser = mutableSetOf<String>()

    /**
     * Sends [answer] for open connection operation [opId] (`connection.respond`), once: while one answer of the card
     * is in flight ([ChatUiState.answeringConnections], cleared by the reply or the card settling) any other is
     * dropped. The card moves only with the server's `connection.update` frames, except that a `settled: true` reply
     * settles it at once, and that an approval carrying env for a target with a link marks the env as sent
     * ([ChatReducer.onConnectionEnvSent]; undone if the answer is not delivered). Env values in the answer go to the
     * socket only: never into the state, a log or a toast. A settled card answers nothing.
     */
    fun answerConnection(opId: String, answer: ConnectionAnswer) {
        val card = connectionCard(opId) ?: return
        val owner = connectionOwner(card) ?: return
        if (opId in _state.value.answeringConnections) return
        _state.update { it.copy(answeringConnections = it.answeringConnections + opId) }
        val envFirst = answer.targets
            .filter { t -> t.status == ConnectionAnswers.APPROVED && t.env != null && card.targets.any { it.name == t.name && it.connectUrl != null } }
            .map { it.name }
        envFirst.forEach { name -> setChat { ChatReducer.onConnectionEnvSent(it, opId, name) } }
        launch {
            try {
                session.respondConnection(opId, owner, answer)
                    .onSuccess { settled -> if (settled) setChat { ChatReducer.onConnectionSettled(it, opId, flair) } }
                    .onFailure { e ->
                        envFirst.forEach { name -> setChat { ChatReducer.onConnectionEnvFailed(it, opId, name) } }
                        backend.toast("Couldn’t send the answer: ${e.message ?: "gateway error"}")
                    }
            } finally {
                _state.update { it.copy(answeringConnections = it.answeringConnections - opId) }
            }
        }
    }

    /** "Skip all": every target of [opId] `skipped`. */
    fun skipConnection(opId: String) {
        val card = connectionCard(opId) ?: return
        answerConnection(opId, ConnectionAnswers.skipAll(card.targets))
    }

    /** "Continue": ends operation [opId] now with whatever is unresolved. */
    fun continueConnection(opId: String) = answerConnection(opId, ConnectionAnswers.continueNow())

    /**
     * "Connect" on a row with a link: opens target [name]'s `connect_url` (http(s) only: it is agent-reachable data)
     * in the browser. The backend notices the account on its own; coming back to the chat ([onScreenResumed]) also
     * wakes it (`connectors.operation.wake`) so it reads the account at once.
     */
    fun openConnectUrl(opId: String, name: String) {
        val card = connectionCard(opId) ?: return
        val url = card.targets.firstOrNull { it.name == name }?.connectUrl ?: return
        val scheme = url.substringBefore(':', "").lowercase()
        if (scheme != "https" && scheme != "http") return backend.toast("Can’t open this link")
        if (!backend.openUrl(url)) return backend.toast("No browser to open the link")
        awaitingBrowser += opId
    }

    /** The chat screen is in front again (ON_RESUME): wakes every open operation whose browser leg was opened. */
    fun onScreenResumed() {
        if (awaitingBrowser.isEmpty()) return
        val ops = awaitingBrowser.toList()
        awaitingBrowser.clear()
        for (opId in ops) {
            val card = connectionCard(opId) ?: continue
            val owner = connectionOwner(card) ?: continue
            // Best effort: the wake only shortens the wait, and the operation may have settled meanwhile.
            launch { session.wakeConnection(owner, opId) }
        }
    }

    /** Whether [items] hold the open (unsettled) card of [opId]. */
    private fun openConnection(items: List<ChatItem>, opId: String) =
        items.any { it is ChatItem.ConnectionRequest && it.opId == opId && !it.settled }

    /** The open (unsettled) card of [opId], or null. */
    private fun connectionCard(opId: String): ChatItem.ConnectionRequest? =
        chat.items.firstOrNull { it is ChatItem.ConnectionRequest && it.opId == opId && !it.settled } as? ChatItem.ConnectionRequest

    /** The owner the server named, else this live session (the request arrived on it). */
    private fun connectionOwner(card: ChatItem.ConnectionRequest): JsonObject? =
        card.owner ?: chat.liveSessionId?.let(ConnectionAnswers::sessionOwner)

    /** Undoes an answer that was not delivered: the card is answerable again and the claim is released. */
    private fun reopenAnswer(id: String) {
        backend.answeredRequestIds.remove(id)
        _state.update { s ->
            var waiting: AgentStatus = AgentStatus.Approval
            val items = s.chat.items.map {
                when {
                    it.id != id -> it
                    it is ChatItem.Approval -> it.copy(answered = false)
                    it is ChatItem.Clarify -> it.copy(answered = false, answers = emptyMap()).also { waiting = AgentStatus.Question }
                    it is ChatItem.SecretPrompt -> it.copy(answered = false, declined = false)
                        .also { waiting = AgentStatus.Secret(it.kind) }
                    else -> it
                }
            }
            s.copy(chat = s.chat.copy(items = items, status = unlessOffline(s.chat.status, waiting)), decisions = s.decisions - id)
        }
    }

    // ---- voice ------------------------------------------------------------------------------------

    /**
     * Opens voice mode on this chat (no-op while open, or while a closed live session is still ending); see
     * [ChatVoice]. Needs `RECORD_AUDIO`, asked by the screen. In the app with the live voice setting on, the server
     * is asked first ([probeLive]; a tap waits only for a first probe still in flight) while the voice
     * screen shows Connecting…: `gpt-live` and available opens the GPT-Live engine, anything else the phone engine,
     * which a live start failure also falls back to (with a toast). A resumed chat starts voice only once its history
     * is in, so nothing said before is spoken; [listen] false waits for a tap on the indicator instead of listening
     * at once.
     */
    fun openVoice(mode: VoiceMode = VoiceMode.InApp, onApprovalNeeded: () -> Unit = {}, listen: Boolean = true, allowLive: Boolean = true) {
        if (voice.ending) return backend.toast("Ending live voice…")
        if (_state.value.offline && mode != VoiceMode.Assist) return backend.toast("Voice needs a connection to Hermes")
        if (voice.busy || voiceStart?.isActive == true) return
        // [allowLive] false: the assistant sheet opened by another app, which must never start a billed session.
        if (!allowLive || !backend.liveVoiceEnabled) return voice.open(mode, onApprovalNeeded, listen)
        if (liveProbed) return openVoiceOn(liveStatus, mode, onApprovalNeeded, listen)
        _state.update {
            it.copy(voice = VoiceState(phase = VoicePhase.Idle, caption = CONNECTING, startIndex = it.chat.items.size))
        }
        voiceStart = launch { openVoiceOn(probeLive().await(), mode, onApprovalNeeded, listen) }
    }

    private fun openVoiceOn(
        status: VoiceLiveStatusDto?, mode: VoiceMode, onApprovalNeeded: () -> Unit, listen: Boolean,
    ) {
        val engine = if (status != null && status.mode == GPT_LIVE && status.available) {
            VoiceEngine.Live(status.voice.ifBlank { "live" })
        } else {
            VoiceEngine.Chained
        }
        voice.open(mode, onApprovalNeeded, listen, engine) {
            backend.toast("Live voice couldn’t start — using phone voice")
            voice.open(mode, onApprovalNeeded, listen, VoiceEngine.Chained)
        }
    }

    /**
     * Asks the server's voice engine (at most [LIVE_STATUS_TIMEOUT_MS]; null on timeout or any failure) unless a
     * probe is in flight already; the answer becomes the verdict [openVoice] uses from then on.
     */
    private fun probeLive(): Deferred<VoiceLiveStatusDto?> = liveProbe?.takeIf { it.isActive }
        ?: viewModelScope.async(dispatcher) {
            val status = withTimeoutOrNull(LIVE_STATUS_TIMEOUT_MS) { backend.voiceLiveStatus() }?.getOrNull()
            liveStatus = status
            liveProbed = true
            status
        }.also { liveProbe = it }

    /** Leaves voice mode: listening and speech stop (a live session ends), the running turn goes on. */
    fun closeVoice() {
        if (voiceStart?.isActive == true) _state.update { it.copy(voice = null) } // the status call was in flight
        voiceStart?.cancel()
        voiceStart = null
        voice.close()
        screenSource = null
        screenPart = null
        voice.liveNote = null
    }

    fun setVoiceMuted(muted: Boolean) = voice.setMuted(muted)

    /** A tap on the voice indicator: barge-in while speaking, listen again when idle. */
    fun tapVoiceIndicator() = voice.tapIndicator()

    /**
     * Saves the voice language ([tag] null = system default) and closes its sheet. The recogniser and TTS read the
     * setting lazily, so the next run and the next sentence use it; once the saved value shows in the settings, a
     * listening run in progress starts over in it. If it does not show within [SETTINGS_SETTLE_MS] (the write
     * failed), the sheet's check goes back to the stored value and a toast says so.
     */
    fun setVoiceLanguage(tag: String?) {
        _state.update { it.copy(menu = null, voiceLanguage = tag) }
        launch {
            backend.updateSettings { it.copy(voiceLanguage = tag) }
            val saved = withTimeoutOrNull(SETTINGS_SETTLE_MS) { backend.settings.first { it?.voiceLanguage == tag } }
            if (saved == null) {
                _state.update { it.copy(voiceLanguage = backend.settings.value?.voiceLanguage) }
                backend.toast("Couldn’t save the voice language")
                return@launch
            }
            voice.restartListening()
            val options = _state.value.voiceLanguages.ifEmpty { withContext(io) { backend.voiceLanguages() } }
            backend.toast("Voice language: ${VoiceLanguages.label(tag, options)}")
        }
    }

    /** The microphone permission was refused. */
    fun voiceDenied() = backend.toast("Microphone access is needed for voice mode")

    /** A delivered audio or video file on the phone, for its card's player; null (with a toast) when it cannot be fetched. */
    suspend fun mediaFile(path: String): java.io.File? =
        backend.mediaFile(path).onFailure { backend.toast("Couldn’t load the file: ${it.message ?: "network error"}") }.getOrNull()

    /** An audio clip for the composer started recording at [since] (epoch millis), or ended (null). */
    fun setRecording(since: Long?) = _state.update { it.copy(recordingSince = since, menu = null) }

    /** "Share my location": [text] goes into the composer, under what is typed; nothing is sent. */
    fun insertText(text: String) = _state.update { it.copy(input = if (it.input.isBlank()) text else it.input.trimEnd() + "\n\n" + text) }

    /** A capture for the composer (photo, audio clip, location) did not work out; [why] says so. */
    fun captureFailed(why: String) = backend.toast(why)

    /** The share sheet for an exported chat could not open. */
    fun exportFailed() = backend.toast("Couldn’t export the chat")

    override fun onCleared() {
        boundLive?.let(backend::releaseSession) // the app watches the session again (SessionWatcher)
        voiceStart?.cancel()
        voice.dispose()
        // Shared copies still in the composer (or held for a retry) go with the chat.
        sharedSources.values.forEach(backend::deleteSharedFile)
        sharedSources.clear()
        super.onCleared()
    }

    // ---- menus and session actions ------------------------------------------------------------------

    fun showMenu(menu: ChatMenu?) {
        _state.update { it.copy(menu = menu) }
        if (menu == ChatMenu.Model && _state.value.models == null) {
            launch { backend.modelOptions().onSuccess { m -> _state.update { it.copy(models = m) } } }
        }
        if (menu == ChatMenu.VoiceLanguage) { // reloaded each time: the TTS engine's list may have come in
            launch {
                val options = withContext(io) { backend.voiceLanguages() }
                _state.update { it.copy(voiceLanguages = options) }
            }
        }
        if (menu == ChatMenu.Workspace && _state.value.workspaces == null) {
            launch { backend.workspaces().onSuccess { w -> _state.update { it.copy(workspaces = w) } } }
        }
    }

    /** Opens [dialog], or with null closes it (a dismissed model confirmation drops its pick). */
    fun showDialog(dialog: ChatDialog?) =
        _state.update { it.copy(dialog = dialog, menu = null, pendingModel = it.pendingModel.takeIf { dialog != null }) }

    /**
     * Switches the live session to [model] of [provider] (`config.set key=model`, session-scoped) and saves the pair
     * for new chats once the server took it. Without a live session the pair is only saved, for the next chat. A
     * model the server's guards flag needs a confirmation first ([ChatDialog.ModelConfirm]); a switch asked for
     * mid-turn applies when the next turn starts; any advice the server returns is toasted.
     */
    fun setModel(provider: String, model: String) {
        _state.update { it.copy(menu = null) }
        val live = chat.liveSessionId
        if (live == null) {
            launch {
                backend.updateSettings { it.copy(model = model, modelProvider = provider) }
                backend.toast("Model applies to the next chat")
            }
            return
        }
        launch { switchModel(live, provider, model, confirmed = false) }
    }

    private var assistModelFor: String? = null
    private var assistModelJob: Job? = null

    /**
     * The assistant sheet's own model ([app.tsukaima.data.prefs.Settings.assistModel]), set on this chat's live
     * session: once per session, session-scoped on the server, and never saved as the model for new chats. A model
     * the server's guards flag is confirmed at once (the user chose it in Settings). When Hermes refuses the name
     * the chat keeps its model and [ChatUiState.assistNote] says why.
     */
    fun applyAssistModel(pick: AssistModel) {
        val live = chat.liveSessionId ?: return
        if (assistModelFor == live) return
        assistModelFor = live
        if (_state.value.model == pick.model && (pick.provider == null || _state.value.provider == pick.provider)) return
        assistModelJob = launch {
            try {
                var r = session.switchModel(live, pick.model, pick.provider)
                if (r.confirmRequired) r = session.switchModel(live, pick.model, pick.provider, confirmExpensive = true)
                if (r.confirmRequired) throw IllegalStateException(r.confirmMessage.ifBlank { "it needs a confirmation" })
                _state.update {
                    val chosen = r.value.ifBlank { pick.model }
                    it.copy(model = chosen, provider = pick.provider ?: it.provider, chat = ChatReducer.onModelChosen(it.chat, chosen), assistNote = null)
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                _state.update { it.copy(assistNote = "Couldn’t use ${pick.model}: ${e.message ?: "gateway error"}") }
            }
        }
    }

    /** Confirm on [ChatDialog.ModelConfirm]: sends the pick again with `confirm_expensive_model`. */
    fun confirmModel() {
        val pick = _state.value.pendingModel
        _state.update { it.copy(dialog = null, pendingModel = null) }
        val live = chat.liveSessionId ?: return
        if (pick != null) launch { switchModel(live, pick.provider, pick.model, confirmed = true) }
    }

    private suspend fun switchModel(live: String, provider: String, model: String, confirmed: Boolean) {
        attempt("Couldn’t switch the model") {
            val r = session.switchModel(live, model, provider, confirmExpensive = confirmed)
            if (r.confirmRequired) {
                val why = r.confirmMessage.ifBlank { r.warning }.trim().ifEmpty { "Switch to $model?" }
                _state.update { it.copy(dialog = ChatDialog.ModelConfirm, pendingModel = PendingModel(provider, model, why)) }
                return@attempt
            }
            backend.updateSettings { it.copy(model = model, modelProvider = provider) }
            _state.update {
                val chosen = r.value.ifBlank { model }
                it.copy(model = chosen, provider = provider, chat = ChatReducer.onModelChosen(it.chat, chosen))
            }
            when {
                r.deferred -> backend.toast("Model switches when this turn ends")
                r.warning.isNotBlank() -> backend.toast(ChatSync.toastLine(r.warning))
            }
        }
    }

    /**
     * Sets the live session's reasoning effort ([REASONING_LEVELS]); session-scoped on the server, nothing saved
     * here. The server's `session.info` confirms it; the reported value is applied at once meanwhile.
     */
    fun setReasoning(level: String) {
        _state.update { it.copy(menu = null) }
        val live = chat.liveSessionId ?: return backend.toast("Still connecting to Hermes")
        launch {
            attempt("Couldn’t set the reasoning effort") {
                val value = session.setReasoning(live, level) ?: level
                setChat { it.copy(reasoningEffort = value) }
            }
        }
    }

    /**
     * Compact context (`session.compress`): summarizes the conversation so far to free the context window. The
     * status line says "Compacting context…" meanwhile; the outcome is toasted ([ChatSync.compacted]). Compaction
     * can rotate the session onto a new stored id, which the chat then follows.
     */
    fun compact() {
        _state.update { it.copy(menu = null) }
        val live = chat.liveSessionId ?: return
        if (_state.value.compacting) return
        _state.update { it.copy(compacting = true) }
        launch {
            try {
                attempt("Couldn’t compact the context") {
                    val result = session.compress(live)
                    val done = ChatSync.compacted(result)
                    // Hermes 1.0's receipt carries no counters, and nothing after it does until the next turn: the
                    // meter is cleared rather than left showing the context compaction just freed.
                    val stale = done.usage == null && done.info?.get("usage") == null && compressCommitted(result)
                    setChat { c ->
                        val info = done.info?.let { ChatReducer.onSessionInfo(c, it) } ?: c
                        val counted = ChatReducer.withUsage(info, done.usage) // the result's own usage is the post-compaction one
                        val fresh = if (stale) counted.copy(usage = null) else counted
                        if (done.storedId != null && c.liveSessionId == live) fresh.copy(storedSessionId = done.storedId) else fresh
                    }
                    backend.toast(done.message)
                }
            } finally {
                _state.update { it.copy(compacting = false) }
            }
        }
    }

    /**
     * A `session.compress` result that removed messages (mc:compact-usage-stale-1-0): not held elsewhere
     * (`compressed: false`), not running in the background or aborted, and not refused by the summarizer (`noop`).
     */
    private fun compressCommitted(result: JsonObject): Boolean {
        fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
        val summary = result["summary"] as? JsonObject
        return result.text("compressed") != "false" && result.text("status") !in setOf("pending", "aborted") &&
            summary?.text("noop") != "true"
    }

    fun setWorkspace(path: String) {
        _state.update { it.copy(workspace = path, menu = null) }
        launch {
            backend.updateSettings { it.copy(workspace = path) }
            chat.liveSessionId?.let { live -> attempt("Couldn’t change the working directory") { session.setCwd(live, path) } }
        }
    }

    fun rename(title: String) {
        val name = title.trim()
        _state.update { it.copy(dialog = null) }
        if (name.isEmpty()) return
        val previous = chat.title
        setChat { it.copy(title = name) }
        launch {
            val ok = attempt(null) { chat.liveSessionId?.let { session.setTitle(it, name) } }
            val stored = chat.storedSessionId
            val rest = if (stored != null) backend.renameSession(stored, name).isSuccess else ok
            // Only while the title is still this rename's (sm-b43): one set since, by a later rename, stands.
            if (!ok && !rest && chat.title == name) {
                setChat { it.copy(title = previous) }
                backend.toast("Couldn’t rename the chat")
            }
        }
    }

    fun archive() = finish("Archived", "Couldn’t archive the chat") { backend.archiveSession(it) }

    /** Reads whether the opened session is archived; an archived chat is read-only until [unarchive]. */
    private fun checkArchived(stored: String) {
        launch { backend.sessionArchived(stored).onSuccess { a -> _state.update { it.copy(archived = a) } } }
    }

    /** "Unarchive" on the archived banner (PATCH `{archived:false}`): the chat becomes writable again. */
    fun unarchive() {
        _state.update { it.copy(menu = null) }
        val stored = chat.storedSessionId ?: return
        launch {
            backend.unarchiveSession(stored)
                .onSuccess {
                    _state.update { it.copy(archived = false) }
                    backend.toast("Unarchived")
                }
                .onFailure { backend.toast("Couldn’t unarchive the chat") }
        }
    }

    /** Long-press on a message: opens (or with null closes) its copy menu. */
    fun showMessageMenu(id: String?) = _state.update { it.copy(messageMenu = id) }

    /**
     * Copies message [id]'s text, or with [reasoning] its reasoning, through [copy] (the screen's clipboard) and
     * confirms with a toast. Nothing is copied for an empty one.
     */
    fun copyMessage(id: String, reasoning: Boolean, copy: (String) -> Unit) {
        _state.update { it.copy(messageMenu = null) }
        val text = when (val item = chat.items.firstOrNull { it.id == id }) {
            is ChatItem.UserMessage -> item.text.takeIf { !reasoning }
            is ChatItem.AssistantMessage -> if (reasoning) item.reasoning else item.text
            else -> null
        }?.takeIf { it.isNotEmpty() } ?: return
        copy(text)
        backend.toast(if (reasoning) "Reasoning copied" else "Message copied")
    }

    /** "Select text" on message [id]'s menu: opens it in the selectable view; null closes the view. */
    fun selectText(id: String?) = _state.update { it.copy(messageMenu = null, selecting = id) }

    /**
     * A tool row was opened whose output the history did not carry ([ChatItem.ToolCall.outputPending]): reads the
     * chat's stored tool results once and fills every waiting row. A failure toasts and leaves the rows waiting, so
     * opening one again retries.
     */
    fun loadToolOutputs() {
        val stored = chat.storedSessionId ?: return
        if (toolOutputsJob?.isActive == true || chat.items.none { it is ChatItem.ToolCall && it.outputPending }) return
        toolOutputsJob = launch {
            backend.toolResults(stored)
                .onSuccess { results -> if (chat.storedSessionId == stored) setChat { ChatReducer.onToolOutputs(it, results, complete = true) } }
                .onFailure { backend.toast("Couldn’t load the tool output") }
        }
    }

    private var toolOutputsJob: Job? = null

    fun delete() = finish("Deleted", "Couldn’t delete the chat") { id ->
        backend.deleteSession(id).onSuccess {
            offline.forget(id)
            if (backend.settings.value?.lastChatId == id) backend.rememberLastChat(null)
        }
    }

    private fun finish(done: String, failed: String, action: suspend (String) -> Result<Unit>) {
        _state.update { it.copy(dialog = null, menu = null) }
        val stored = chat.storedSessionId ?: return
        launch {
            if (action(stored).isSuccess) {
                backend.toast(done)
                _closed.trySend(Unit)
            } else {
                backend.toast(failed)
            }
        }
    }

    /**
     * Copies the stored session id (the live id while there is no stored one yet) through [copy] (the screen's
     * clipboard) and confirms with a toast.
     */
    fun copySessionId(copy: (String) -> Unit) {
        _state.update { it.copy(menu = null) }
        val id = chat.storedSessionId ?: chat.liveSessionId ?: return
        copy(id)
        backend.toast("Session ID copied")
    }

    /** A failure is usually a dropped socket: keep Offline (set by the loss) rather than re-enable the composer. */
    private fun unlessOffline(current: AgentStatus, next: AgentStatus) =
        if (current == AgentStatus.Offline) current else next

    /** Runs [block]; on failure shows "[failure]: reason" (if given) and returns false. */
    private suspend fun attempt(failure: String?, block: suspend () -> Unit): Boolean =
        try {
            block()
            true
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            failure?.let { backend.toast("$it: ${e.message ?: "gateway error"}") }
            false
        }

    private companion object {
        /** A `submission_id` for a new message ([FailedSend.submissionId]), in the gateway's own form. */
        fun newSubmissionId(): String = java.util.UUID.randomUUID().toString().replace("-", "")

        /** What goes with a circled part of the screen. */
        const val SCREEN_PART_PROMPT = "Look at this part of my screen."

        /** What the live voice is told when the user circles part of the screen. */
        const val SCREEN_ASK_NOTE = "The user circled part of their screen. Hermes is looking at the picture now and its answer follows."
        const val SCREEN_NOTE = "A picture of the user's screen goes to Hermes with each question you hand over. You cannot see it yourself. For anything about the screen, ask Hermes."
        const val SCREEN_INTERRUPT_MS = 5_000L

        /** The picture's name in the chat. */
        const val SCREEN_NAME = "screen.jpg"

        /** The sheet's notes ([ChatUiState.assistNote]): a part circled before the session, a picture not uploaded. */
        const val STILL_CONNECTING = "Still connecting to Hermes"
        const val PICTURE_FAILED = "Couldn’t send the picture of the screen"

        /** `prompt.submit` status of a send the server holds until the live turn ends. */
        const val QUEUED = "queued"

        /** How long an attachment waits for the session to open before failing (retry is offered). */
        const val OPEN_WAIT_MS = 30_000L

        /** `session.interrupt` status when no turn was running. */
        const val NOT_INTERRUPTED = "not_interrupted"

        /** `session.steer` status when no turn is running. */
        const val STEER_REJECTED = "rejected"

        /** Hermes 1.0's refusal of a call fenced to a turn that is no longer running ([steerMissedTurn]). */
        const val STALE_GENERATION = "stale_generation"

        /** Hermes 1.0's refusal of a malformed call, also of a submit whose staged image expired ([stagedFileGone]). */
        const val INVALID_PARAMS = "invalid_params"

        /** Hermes 1.0's refusal of a session this socket must resume first, with its field and detail ([resumeRequired]). */
        const val PERMISSION_DENIED = "permission_denied"
        const val SUBSCRIPTION = "subscription"
        const val RESUME_REQUIRED = "resume required"

        /** Hermes 0.23's `session.steer` error code while the turn has no agent yet ([steerMissedTurn]). */
        const val STEER_UNSUPPORTED = 4010

        /** How long a voice language pick waits for the saved setting to show before restarting the recogniser. */
        const val SETTINGS_SETTLE_MS = 2_000L

        /** The Mic tap's budget for the voice engine status call. */
        const val LIVE_STATUS_TIMEOUT_MS = 4_000L

        /**
         * How long Hermes may stay unreachable before an open live session is ended: longer than a full reconnect
         * cycle (1/2/5/10 s backoff plus the ticket round trip), so a network handoff does not end the conversation.
         */
        const val LIVE_OFFLINE_GRACE_MS = 30_000L

        /** The composer's text is saved as the chat's draft once typing pauses this long. */
        const val DRAFT_SAVE_MS = 600L

        /** The idle transcript is saved as the offline copy once it has not changed for this long. */
        const val TRANSCRIPT_SAVE_MS = 1_500L

        /** The status `mode` of the GPT-Live engine. */
        const val GPT_LIVE = "gpt-live"

        /** `prompt.submit` surface of a GPT-Live delegation. */
        const val VOICE_LIVE = "voice-live"

        const val CONNECTING = "Connecting…"
    }
}
