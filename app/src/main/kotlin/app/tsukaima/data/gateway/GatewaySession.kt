package app.tsukaima.data.gateway

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import app.tsukaima.data.api.HermesJson
import app.tsukaima.data.api.ModelOptionsDto
import app.tsukaima.domain.chat.ConnectionAnswer
import java.io.IOException
import java.util.UUID

/**
 * Typed wrappers over the gateway's session JSON-RPC methods. Optional null params are omitted.
 *
 * [profile] is the active Hermes profile (read per call); unless it is "default" (or unset) every request
 * carries it as `profile`, which every contract params object accepts.
 */
class GatewaySession(private val transport: RpcTransport, private val profile: () -> String? = { null }) {

    /** See [RpcTransport.stopKeepsQueue]. */
    val stopKeepsQueue: Boolean get() = transport.stopKeepsQueue

    /**
     * The retry identity of the create in progress: minted by the first attempt, kept while attempts fail and
     * dropped once one succeeded, so the next chat gets its own. A create whose reply was lost with the socket did
     * make its session; the retry names the same key and gets that session back instead of a second empty chat.
     */
    @Volatile private var createKey: String? = null

    /**
     * Opens a new chat. Every attempt until one succeeds carries the same [createKey] as `idempotency_key` (Hermes
     * 0.23's create retry identity), which [CanonicalWire] sends as the `request_id` of Hermes 1.0's gateway.
     */
    suspend fun create(cwd: String?, model: String?, provider: String? = null, source: String = SOURCE): SessionCreated {
        val key = createKey ?: UUID.randomUUID().toString().replace("-", "").also { createKey = it }
        val params = buildJsonObject {
            put("source", source)
            cwd?.let { put("cwd", it) }
            model?.let { put("model", it) }
            provider?.let { put("provider", it) }
            put("idempotency_key", key)
        }
        return decode<SessionCreated>("session.create", rpc("session.create", params)).also { createKey = null }
    }

    suspend fun resume(storedId: String): SessionResumed {
        val params = buildJsonObject {
            put("session_id", storedId)
            put("source", SOURCE)
            put("lazy", false)
            put("defer_history", false)
        }
        return decode("session.resume", rpc("session.resume", params))
    }

    /**
     * Re-subscribes this socket to session [sessionId] without reading its transcript (`omit_messages`), for
     * [SessionWatcher] on Hermes 1.0 only: the snapshot's `running`, `pending` and `open_requests` (with its prompts,
     * which [CanonicalWire] keeps answerable) as the gateway sends them.
     */
    suspend fun resumeQuiet(sessionId: String): JsonObject =
        rpc("session.resume", buildJsonObject {
            put("session_id", sessionId)
            put("omit_messages", true)
        })

    suspend fun history(sessionId: String): List<TranscriptMessage> =
        decode<HistoryResult>("session.history", rpc("session.history", idParams(sessionId))).messages

    /** The most recent stored session id, or null when there is none or the reply's id is not a string/number. */
    suspend fun mostRecent(): String? {
        val v = rpc("session.most_recent", JsonObject(emptyMap()))["session_id"] as? JsonPrimitive
        return if (v == null || v is JsonNull) null else v.content
    }

    /**
     * Sends a user turn; its output arrives as events. [voice]: a spoken turn (the server answers with its voice
     * persona); [interrupted]: the user barged in on the previous spoken reply. [truncateBeforeRowId] rewinds first
     * (edit / regenerate): the rows from that user row on are archived before the new turn. The cut is always
     * confirmed, including one that archives several user turns (`confirm_deep_truncate`) or the whole transcript
     * (`confirm_empty_truncate`, editing the first message): the user asked for exactly that rewind. [queued]: sent
     * while a turn runs, the server holds it until that turn ends (result `status` `queued`) instead of applying its
     * `display.busy_input_mode` (by default a redirect of the live turn).
     *
     * [submissionId]: the message's own identity, the same on every Retry of it. Hermes 1.0's gateway admits a
     * submission once per id and answers a repeat with the first admission, so a send whose reply was lost in a drop
     * does not run twice when it is retried. Sent only on that wire ([stopKeepsQueue] names it): Hermes 0.23 refuses
     * a `prompt.submit` with keys it does not know. Without one [CanonicalWire] mints a fresh id per call.
     */
    suspend fun submit(
        sessionId: String,
        text: String,
        voice: Boolean = false,
        interrupted: Boolean = false,
        truncateBeforeRowId: Long? = null,
        queued: Boolean = false,
        surface: String? = null,
        voiceContext: String? = null,
        submissionId: String? = null,
    ): SubmitResult {
        val result = rpc("prompt.submit", buildJsonObject {
            put("session_id", sessionId)
            put("text", text)
            if (submissionId != null && transport.stopKeepsQueue) put("submission_id", submissionId)
            if (voice) put("voice_turn", true)
            if (interrupted) put("interrupted", true)
            if (queued) put("queued", true)
            if (surface != null) put("surface", surface)
            if (voiceContext != null) put("voice_context", voiceContext)
            if (truncateBeforeRowId != null) {
                put("truncate_before_row_id", truncateBeforeRowId)
                put("confirm_truncate", true)
                put("confirm_deep_truncate", true)
                put("confirm_empty_truncate", true)
            }
        })
        // The turn is running once the call succeeded: a result we cannot read must not turn it into a failed send.
        return runCatching { HermesJson.decodeFromJsonElement<SubmitResult>(result) }.getOrDefault(SubmitResult())
    }

    /**
     * Asks a side question (`prompt.btw`): a detached agent answers from the session's context without touching its
     * history. Returns the `task_id`; the answer arrives as a `btw.complete` event on [sessionId].
     */
    suspend fun btw(sessionId: String, text: String): String = sideTask("prompt.btw", sessionId, text)

    /**
     * Starts a background task (`prompt.background`): a detached agent works on [text] beside the session. Returns
     * the `task_id`; the result arrives as a `background.complete` event on [sessionId].
     */
    suspend fun background(sessionId: String, text: String): String = sideTask("prompt.background", sessionId, text)

    private suspend fun sideTask(method: String, sessionId: String, text: String): String {
        val result = rpc(method, buildJsonObject {
            put("session_id", sessionId)
            put("text", text)
        })
        return (result["task_id"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
            ?: throw IOException("$method: malformed result: no task_id")
    }

    /**
     * Sends [text] into the running turn (`session.steer`): the agent reads it after its current tool call, as a
     * message of the user's, without a new turn. Returns the server's `status`: `queued` = taken, `rejected` = no turn
     * is running (send it as a normal message). Error 4010 when the agent cannot be steered.
     */
    suspend fun steer(sessionId: String, text: String): String? =
        (rpc("session.steer", buildJsonObject {
            put("session_id", sessionId)
            put("text", text)
        })["status"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content

    /**
     * The last part (16 KB) of a running child's live transcript (`subagent.tail`): plain text, one line per step.
     * `available: false` (with empty text) before the child wrote any and once it ended.
     */
    suspend fun subagentTail(sessionId: String, subagentId: String): SubagentTail =
        decode("subagent.tail", rpc("subagent.tail", subagentParams(sessionId, subagentId)))

    /**
     * The delegated children Hermes still holds for live session [sessionId] (`subagent.list`, the same on Hermes 0.23
     * and 1.0's gateway), one row each as the server sends it (`subagent_id`, `goal`, `status`, `model`, `tool_count`,
     * `last_tool`, …): what a chat that missed their events shows them from. Null when the server cannot say: a
     * gateway without the method (-32601), a session it does not hold for this connection (4001), or a reply with no
     * `subagents` list.
     */
    suspend fun subagents(sessionId: String): List<JsonObject>? {
        val result = try {
            rpc("subagent.list", idParams(sessionId))
        } catch (e: RpcException) {
            if (e.code == METHOD_NOT_FOUND || e.code == SESSION_NOT_OWNED) return null
            throw e
        }
        return (result["subagents"] as? JsonArray)?.mapNotNull { it as? JsonObject }
    }

    /** Stops one child without stopping the turn (`subagent.interrupt`); false when it is no longer running. */
    suspend fun subagentInterrupt(sessionId: String, subagentId: String): Boolean =
        (rpc("subagent.interrupt", subagentParams(sessionId, subagentId))["found"] as? JsonPrimitive)?.booleanOrNull ?: false

    /**
     * Sends [text] to a running child (`subagent.steer`); it reads it after its current tool call. Returns the
     * `status`: `queued` = taken, `rejected` = the child is no longer running.
     */
    suspend fun subagentSteer(sessionId: String, subagentId: String, text: String): String? =
        (rpc("subagent.steer", JsonObject(subagentParams(sessionId, subagentId) + ("text" to JsonPrimitive(text))))["status"] as? JsonPrimitive)
            ?.takeIf { it !is JsonNull }?.content

    /** The background processes live session [sessionId] owns (`process.list`), running and recently exited. */
    suspend fun processList(sessionId: String): List<ProcessEntry> =
        decode<ProcessList>("process.list", rpc("process.list", buildJsonObject { put("session_id", sessionId) })).processes

    /**
     * Stops one background process (`process.kill`); returns its `status`: `killed`, `already_exited`, `not_found`
     * or `error`. A process the session does not own is an error 4044.
     */
    suspend fun processKill(sessionId: String, processId: String): String? =
        (rpc("process.kill", buildJsonObject { put("session_id", sessionId); put("process_id", processId) })["status"] as? JsonPrimitive)
            ?.takeIf { it !is JsonNull }?.content

    private fun subagentParams(sessionId: String, subagentId: String) = buildJsonObject {
        put("session_id", sessionId)
        put("subagent_id", subagentId)
    }

    /**
     * Copies live session [sessionId] into a new stored session linked to it (`session.branch`), keeping only the
     * first [count] of its user and assistant rows that have text. Tool rows are not copied: the child's model reads
     * what was said, not the tool results. The parent is untouched. The child also gets a live session.
     * [throughRowId] is the stored row the branch ends with, which Hermes 1.0's gateway cuts at instead (it copies
     * every row up to it and opens no live session).
     */
    suspend fun branch(sessionId: String, count: Int, throughRowId: Long? = null): SessionBranched =
        decode("session.branch", rpc("session.branch", buildJsonObject {
            put("session_id", sessionId)
            put("count", count)
            // Hermes 1.0's gateway cuts at a stored row, not at a count ([CanonicalWire] sends it; 0.23 never sees it).
            throughRowId?.let { put("through_row_id", it) }
        }))

    /** `commands.catalog`: every slash command, skill command and alias the server accepts for this session. */
    suspend fun commandsCatalog(sessionId: String): JsonObject = rpc("commands.catalog", idParams(sessionId))

    /**
     * Runs slash command [command] (`/goal status`, as typed) with `slash.exec`. The server refuses skill and
     * pending-input commands there with error 4018; those go to `command.dispatch {name, arg}` instead, as the
     * desktop client does. The result is plain `output`, or a directive with a `type` (see `SlashResult`). A 4018
     * from both calls is the command's own refusal ("no user messages to undo") and is thrown.
     *
     * Typed `/compress` (and its `/compact` alias) summarizes with a model call before it answers, as the Compact
     * action does, so it gets that action's [COMPRESS_TIMEOUT_MS]; the server finishes it even after a client gave up.
     */
    suspend fun slash(sessionId: String, command: String, name: String, arg: String): JsonObject {
        val timeoutMs = if (name.removePrefix("/") in COMPRESS_COMMANDS) COMPRESS_TIMEOUT_MS else SLASH_TIMEOUT_MS
        return try {
            rpc("slash.exec", buildJsonObject {
                put("session_id", sessionId)
                put("command", command)
            }, timeoutMs)
        } catch (e: RpcException) {
            if (e.code != USE_DISPATCH) throw e
            rpc("command.dispatch", buildJsonObject {
                put("session_id", sessionId)
                put("name", name.removePrefix("/"))
                put("arg", arg)
            }, timeoutMs)
        }
    }

    /** Stops the running turn; returns the server's `status` (`interrupted` / `not_interrupted`), null if absent. */
    suspend fun interrupt(sessionId: String): String? =
        (rpc("session.interrupt", idParams(sessionId))["status"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content

    suspend fun setCwd(sessionId: String, cwd: String) {
        rpc("session.cwd.set", buildJsonObject {
            put("session_id", sessionId)
            put("cwd", cwd)
        })
    }

    suspend fun setTitle(sessionId: String, title: String) {
        rpc("session.title", buildJsonObject {
            put("session_id", sessionId)
            put("title", title)
        })
    }

    suspend fun archive(storedId: String, archived: Boolean) {
        rpc("session.archive", buildJsonObject {
            put("session_id", storedId)
            put("archived", archived)
        })
    }

    suspend fun delete(storedId: String) {
        rpc("session.delete", idParams(storedId))
    }

    suspend fun close(sessionId: String) {
        rpc("session.close", idParams(sessionId))
    }

    suspend fun modelOptions(sessionId: String): ModelOptionsDto =
        decode("model.options", rpc("model.options", idParams(sessionId)))

    /**
     * Switches live session [sessionId] to [model] of [provider] (`config.set key=model`), for this session only:
     * the value is `"<model> --provider <slug> --session"`, as the desktop picker sends it, so the profile default
     * is never rewritten. While a turn runs the server queues the switch for the next turn (`deferred`); a model
     * its selection guards flag comes back `confirm_required` (nothing switched) until it is re-sent with
     * [confirmExpensive].
     */
    suspend fun switchModel(sessionId: String, model: String, provider: String?, confirmExpensive: Boolean = false): ModelSwitched =
        decode("config.set", rpc("config.set", buildJsonObject {
            put("session_id", sessionId)
            put("key", "model")
            // No provider: a name the user typed, which Hermes resolves itself.
            put("value", if (provider == null) "$model --session" else "$model --provider $provider --session")
            if (confirmExpensive) put("confirm_expensive_model", true)
        }))

    /**
     * Sets the session's reasoning effort (`config.set key=reasoning`, session-scoped: no `scope`, so the server
     * keeps it on the session and never writes the profile default). Returns the value the server reports.
     */
    suspend fun setReasoning(sessionId: String, level: String): String? =
        (rpc("config.set", buildJsonObject {
            put("session_id", sessionId)
            put("key", "reasoning")
            put("value", level)
        })["value"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content

    /** `session.usage`: the session's token counters and context occupancy (`context_percent`, …). */
    suspend fun usage(sessionId: String): JsonObject = rpc("session.usage", idParams(sessionId))

    /**
     * Compacts the idle session's context (`session.compress`): the result has `status` (`compressed` /
     * `aborted` / `pending`), a `summary` with a `headline`, `info` and `usage`; a lock held elsewhere answers
     * `compressed: false` with a `message`. Summarizing is a model call, so the deadline is [COMPRESS_TIMEOUT_MS].
     */
    suspend fun compress(sessionId: String): JsonObject =
        rpc("session.compress", idParams(sessionId), COMPRESS_TIMEOUT_MS)

    suspend fun eventsSince(sessionId: String, lastSeen: Long): JsonObject =
        rpc("session.events.since", buildJsonObject {
            put("session_id", sessionId)
            put("last_seen", lastSeen)
        })

    /**
     * Uploads a non-image file into the session workspace (`file.attach` with the bytes as a [dataUrl]); the
     * result's `ref_text` (`@file:…`) goes into the prompt text.
     */
    suspend fun attachFile(sessionId: String, dataUrl: String, name: String): FileAttached =
        decode("file.attach", rpc("file.attach", buildJsonObject {
            put("session_id", sessionId)
            put("data_url", dataUrl)
            put("name", name)
        }))

    /** Queues an image (raw base64, no `data:` prefix) for the session's next turn (`image.attach_bytes`). */
    suspend fun attachImage(sessionId: String, contentBase64: String, filename: String): ImageAttached =
        decode("image.attach_bytes", rpc("image.attach_bytes", buildJsonObject {
            put("session_id", sessionId)
            put("content_base64", contentBase64)
            put("filename", filename)
        }))

    /**
     * Attaches a PDF (raw base64, no `data:` prefix) by having the server render its pages to images and queue
     * them for the next turn (`pdf.attach`, at most 25 pages per call). An unreadable PDF answers an RPC error.
     * Rendering may take up to the server's 120 s `pdftoppm` limit, so the deadline is [PDF_TIMEOUT_MS].
     */
    suspend fun attachPdf(sessionId: String, contentBase64: String, filename: String): PdfAttached =
        decode("pdf.attach", rpc("pdf.attach", buildJsonObject {
            put("session_id", sessionId)
            put("content_base64", contentBase64)
            put("filename", filename)
        }, PDF_TIMEOUT_MS))

    /** Drops a queued image ([path] as `image.attach_bytes` returned it) before the next turn. */
    suspend fun detachImage(sessionId: String, path: String) {
        rpc("image.detach", buildJsonObject {
            put("session_id", sessionId)
            put("path", path)
        })
    }

    /** Returns whether the answer was enqueued on a live connection ([RpcTransport.respond]). */
    fun respondApproval(requestId: String, choice: ApprovalChoice): Boolean =
        transport.respond(requestId, buildJsonObject { put("choice", JsonPrimitive(choice.wire)) })

    /**
     * Answers a `clarify` request by its server-request id: `{"answers": {qid: answer|null}}`, or `{}` (no
     * `answers` key = cancel all, gateway-contract `ClarifyResult`) when [answers] is null. Returns whether the
     * answer was enqueued on a live connection.
     */
    fun respondClarify(srqId: String, answers: Map<String, String?>?): Boolean =
        transport.respond(
            srqId,
            if (answers == null) {
                JsonObject(emptyMap())
            } else {
                buildJsonObject { put("answers", JsonObject(answers.mapValues { (_, v) -> JsonPrimitive(v) })) }
            },
        )

    /**
     * Answers a masked one-string prompt (`sudo`, `secret`, `vault.*`) by its server-request id:
     * `{"value": value}`, where `""` means skipped / declined (gateway-contract `ValueResult`). Returns whether the
     * answer was enqueued on a live connection.
     */
    fun respondValue(srqId: String, value: String): Boolean =
        transport.respond(srqId, buildJsonObject { put("value", value) })

    /**
     * Answers an approval by its `request_id` rather than a server-request id: for the `pending_approval` a
     * resume reports, which has no `srq-…` id to [respondApproval] to.
     */
    suspend fun approvalRespond(sessionId: String, requestId: String?, choice: ApprovalChoice) {
        rpc("approval.respond", buildJsonObject {
            put("session_id", sessionId)
            put("choice", choice.wire)
            requestId?.let { put("request_id", it) }
        })
    }

    /**
     * Answers connection operation [opId] (`connection.respond {owner, op_id, result}`); [owner] is
     * `{type: "session", session_id}` of the live session the request arrived on. The success value is the server's
     * `settled`: whether this answer ended the operation. Env values in [answer] go to the socket only.
     */
    suspend fun respondConnection(opId: String, owner: JsonObject, answer: ConnectionAnswer): Result<Boolean> = rpcResult {
        val result = rpc("connection.respond", buildJsonObject {
            put("owner", owner)
            put("op_id", opId)
            put("result", answer.toJson())
        })
        (result["settled"] as? JsonPrimitive)?.booleanOrNull ?: false
    }

    /**
     * The browser leg of operation [opId] came back (`connectors.operation.wake {owner, op_id}`): the backend reads
     * the account now instead of at its next tick. Best effort; the operation may have settled meanwhile.
     */
    suspend fun wakeConnection(owner: JsonObject, opId: String): Result<Unit> = rpcResult {
        rpc("connectors.operation.wake", buildJsonObject {
            put("owner", owner)
            put("op_id", opId)
        })
        Unit
    }

    /** [block]'s value, or its failure; cancellation is never caught. */
    private inline fun <T> rpcResult(block: () -> T): Result<T> =
        try {
            Result.success(block())
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            Result.failure(e)
        }

    /** Every request goes through here: adds `profile` when one other than "default" is active. */
    private suspend fun rpc(method: String, params: JsonObject, timeoutMs: Long? = null): JsonObject {
        val active = profile()?.takeIf { it.isNotBlank() && it != DEFAULT_PROFILE }
        val withProfile = if (active == null) params else JsonObject(params + ("profile" to JsonPrimitive(active)))
        return if (timeoutMs == null) transport.request(method, withProfile) else transport.requestSlow(method, withProfile, timeoutMs)
    }

    private fun idParams(id: String) = buildJsonObject { put("session_id", id) }

    private inline fun <reified T> decode(method: String, result: JsonObject): T =
        try {
            HermesJson.decodeFromJsonElement<T>(result)
        } catch (e: SerializationException) {
            throw IOException("$method: malformed result: ${e.message}", e)
        } catch (e: IllegalArgumentException) {
            throw IOException("$method: malformed result: ${e.message}", e)
        }

    companion object {
        const val SOURCE = "tsukaima"

        /** `compression.context_total_ceiling_seconds` (600 s by default) plus a minute of slack. */
        const val COMPRESS_TIMEOUT_MS = 660_000L

        /** A slash command may start the server's command worker first (it loads the MCP servers). */
        const val SLASH_TIMEOUT_MS = 120_000L

        /** Slash commands that compress the context: they run under [COMPRESS_TIMEOUT_MS]. */
        private val COMPRESS_COMMANDS = setOf("compress", "compact")

        /** `slash.exec`: "use command.dispatch for this command". */
        private const val USE_DISPATCH = 4018

        /** JSON-RPC "method not found": a server older than the method. */
        private const val METHOD_NOT_FOUND = -32601

        /** `subagent.list`: "session not found or not owned by this transport". */
        private const val SESSION_NOT_OWNED = 4001

        /** `pdf.attach` renders pages with `pdftoppm`, which the server allows 120 s; plus upload and queueing. */
        const val PDF_TIMEOUT_MS = 180_000L
        private const val DEFAULT_PROFILE = "default"
    }
}
