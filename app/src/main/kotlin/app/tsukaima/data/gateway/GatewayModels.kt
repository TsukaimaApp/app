package app.tsukaima.data.gateway

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** One row of a session transcript (`session.create`/`resume`/`history`). */
@Serializable
data class TranscriptMessage(
    val role: String,
    val text: String = "",
    val reasoning: String? = null,
    val name: String? = null,
    val context: String? = null,
    val args: JsonObject? = null,
    @SerialName("tool_call_id") val toolCallId: String? = null,
    val timestamp: Double? = null,
    @SerialName("row_id") val rowId: Long? = null,
    /** A tool row's result, forwarded only for `write_file` / `patch` / `skill_manage` (where an orphan notice shows). */
    val content: JsonElement? = null,
    /**
     * An assistant row's reasoning under the provider's other key. Hermes forwards whichever of `reasoning` and
     * `reasoning_content` the row has; some rows have only this one. Read through [thought].
     */
    @SerialName("reasoning_content") val reasoningContent: JsonElement? = null,
    /** `steer` marks a user row that was sent into a running turn (`session.steer`). */
    @SerialName("display_kind") val displayKind: String? = null,
    /** Hermes 1.0's row metadata; a user row's names the `submission_id` it was admitted under ([submissionId]). */
    @SerialName("display_metadata") val displayMetadata: JsonObject? = null,
) {
    /** The `submission_id` a Hermes 1.0 user row was sent with; null on the old wire and for other rows. */
    val submissionId: String?
        get() = (displayMetadata?.get("submission_id") as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content


    /** The row's reasoning text: [reasoning], else a text [reasoningContent]; null when neither has any. */
    val thought: String?
        get() = reasoning?.takeIf { it.isNotBlank() }
            ?: (reasoningContent as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
}

/**
 * One row of `process.list`: a command the agent started in the background (`terminal` with `background: true`).
 * [id] is the process id `process.kill` takes (`proc_…`; the wire calls it `session_id`). [status] is `running` or
 * `exited`; an exited process stays listed for a while with its [exitCode]. [outputTail] is the end of its output.
 * How old it is comes as [uptimeSeconds] on the legacy gateway and as [startedEpoch] (epoch seconds) on Hermes 1.0,
 * whose rows carry no `uptime_seconds`.
 */
@Serializable
data class ProcessEntry(
    @SerialName("session_id") val id: String,
    val command: String = "",
    val status: String = "running",
    @SerialName("uptime_seconds") val uptimeSeconds: Long? = null,
    @SerialName("started_epoch") val startedEpoch: Double? = null,
    @SerialName("output_tail") val outputTail: String? = null,
    @SerialName("exit_code") val exitCode: Int? = null,
    @SerialName("completion_reason") val completionReason: String? = null,
)

@Serializable
data class ProcessList(val processes: List<ProcessEntry> = emptyList())

/** `subagent.tail`: the end of a child's live transcript; [truncated] when older lines were cut off. */
@Serializable
data class SubagentTail(
    val available: Boolean = false,
    val text: String = "",
    val truncated: Boolean = false,
)

@Serializable
data class SessionCreated(
    @SerialName("session_id") val sessionId: String,
    @SerialName("stored_session_id") val storedSessionId: String? = null,
    val info: JsonObject = JsonObject(emptyMap()),
    val messages: List<TranscriptMessage> = emptyList(),
)

/** `session.branch`: the child session, live ([sessionId]) and stored, with the rows it copied ([messages]). */
@Serializable
data class SessionBranched(
    @SerialName("session_id") val sessionId: String,
    @SerialName("stored_session_id") val storedSessionId: String,
    val title: String? = null,
    @SerialName("message_count") val messageCount: Int = 0,
    val messages: List<TranscriptMessage> = emptyList(),
)

@Serializable
data class SessionResumed(
    @SerialName("session_id") val sessionId: String,
    @SerialName("stored_session_id") val storedSessionId: String? = null,
    val messages: List<TranscriptMessage>,
    val running: Boolean = false,
    @SerialName("pending_approval") val pendingApproval: JsonObject? = null,
    @SerialName("open_requests") val openRequests: List<JsonObject> = emptyList(),
    /** The open connection operation (`connection.request` payload), so a client that missed the event restores its card. */
    @SerialName("pending_connection") val pendingConnection: JsonObject? = null,
    /** The session's todo list snapshot `{todos, revision}` (absent when it never had one); restores the checklist card. */
    @SerialName("todo_state") val todoState: JsonObject? = null,
    /** The running turn's state (`InflightTurn`): `assistant` is the reply text streamed so far. */
    val inflight: JsonObject? = null,
    /** The `session.info` snapshot (model, reasoning effort, token `usage`, …). */
    val info: JsonObject = JsonObject(emptyMap()),
    /**
     * Hermes 1.0 only (null on the old wire): the event seq this snapshot covers. The gateway joins the socket to the
     * session's fanout at this watermark, so every frame with a higher seq reaches the socket live, and none at or
     * below it is needed on top of the snapshot. The chat's replay watermark starts here.
     */
    @SerialName("last_sequence") val lastSequence: Long? = null,
)

/**
 * `prompt.submit` result. [status] is `streaming` for a turn that started (else `queued`, `steered`, …, or null on a
 * typed stop phrase); [userRowId] is the persisted row of the accepted input, absent when not proven yet.
 * [survivorUserRowIds] (after a truncation) are the kept user turns' row ids in order; a null entry means that
 * turn's cached id is stale.
 */
@Serializable
data class SubmitResult(
    val status: String? = null,
    @SerialName("user_row_id") val userRowId: Long? = null,
    @SerialName("survivor_user_row_ids") val survivorUserRowIds: List<Long?>? = null,
)

/** `file.attach` result (gateway-contract `FileAttachResult`). */
@Serializable
data class FileAttached(
    val attached: Boolean = false,
    val name: String = "",
    val path: String = "",
    @SerialName("ref_text") val refText: String = "",
)

/** `image.attach_bytes` result (`AttachedImageResult`); [path] is what `image.detach` takes. */
@Serializable
data class ImageAttached(
    val attached: Boolean = false,
    val path: String = "",
    val message: String? = null,
)

/** One rendered page of a `pdf.attach` result; [path] is what `image.detach` takes. */
@Serializable
data class PdfPage(val path: String = "", val page: Int = 0, val width: Int = 0, val height: Int = 0)

/**
 * `pdf.attach` result: the PDF's pages are rendered to PNGs and queued as images for the next turn. [count] is
 * the session's whole image queue; [text] is the server's line about the attach (normally
 * `[User attached PDF: name (N page(s))]`).
 */
@Serializable
data class PdfAttached(
    val attached: Boolean = false,
    val filename: String = "",
    @SerialName("pages_attached") val pagesAttached: Int = 0,
    val pages: List<PdfPage> = emptyList(),
    val count: Int = 0,
    val text: String? = null,
) {
    /** The queued page images, in page order. */
    val pagePaths: List<String> get() = pages.map(PdfPage::path).filter(String::isNotBlank)
}

/**
 * `config.set key=model` result. [warning] is advice to show (e.g. the context-compression preflight);
 * [confirmRequired] means nothing switched yet and [confirmMessage] says why; [deferred] means a turn is running
 * and the switch applies when the next one starts.
 */
@Serializable
data class ModelSwitched(
    val value: String = "",
    val warning: String = "",
    @SerialName("confirm_required") val confirmRequired: Boolean = false,
    @SerialName("confirm_message") val confirmMessage: String = "",
    val deferred: Boolean = false,
    val scope: String? = null,
)

/** Answer to an `approval` server request; [wire] is the exact string the server expects. */
@Suppress("EnumEntryName")
enum class ApprovalChoice(val wire: String) {
    once("once"), session("session"), always("always"), deny("deny")
}

@Serializable
internal data class HistoryResult(val messages: List<TranscriptMessage>)
