package app.tsukaima.data.gateway

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** `pdf.attach` on Hermes 1.0's gateway wire, which renders no PDF pages: attach the PDF as a file instead. */
class PdfPagesUnavailable : IOException("PDF pages are not available on this Hermes")

/**
 * An edit or regenerate on Hermes 1.0's gateway wire whose `rewind` mutation committed but whose `prompt.submit`
 * then failed ([cause]): the server already dropped the target row and every later one, and the new turn was not
 * sent. Nothing can bring the cut rows back; the caller shows the cut and keeps the text for a plain send.
 */
class RewoundThenFailed(cause: IOException) : IOException(cause.message, cause)

/** Sends one request on the socket: method, params, deadline in ms. */
typealias RawSend = suspend (method: String, params: JsonObject, timeoutMs: Long) -> JsonObject

/**
 * Translation between the chat wire the app was written against (Hermes up to 0.23: the dashboard's own
 * in-process dispatcher) and the gateway's `hermes-gateway-v1` wire, which Hermes 1.0 serves on the same
 * `/api/ws` socket: by default through the dashboard's session relay (`dashboard.sessions: gateway`), and directly
 * once the backend was moved onto the gateway. See docs/protocol/README.md, section v0.16.0, for every shape here;
 * each was recorded on Hermes 1.0.0 unless that section says it was read from the source.
 *
 * The gateway says which wire it speaks in `gateway.ready`: a payload with `session_authority` is the new one
 * ([active]). While it is not active every call passes through unchanged, so Hermes 0.23 and a 1.0 dashboard set
 * to `dashboard.sessions: legacy` behave as before.
 *
 * What changes on the new wire:
 * - `session.create` takes a policy label from a closed list (`gui` here), a `request_id`, and the app's name as
 *   `client` when the gateway lists that parameter in `runtime.describe`.
 * - Session edits are one revision-fenced call, `session.mutate {operation, payload, request_id,
 *   expected_revision[, expected_generation]}`: rename, archive, delete, model, workspace, branch, compress and
 *   rewind. The fences come from snapshots, `session.info` and `session.updated`, and are tracked here per session.
 * - An edit or regenerate is a `rewind` mutation followed by a plain `prompt.submit`; a submit that fails after the
 *   rewind committed is a [RewoundThenFailed].
 * - `session.events.since` names the stream epoch (`replay_epoch`) the watermark belongs to; without it the gateway
 *   answers every replay with `snapshot_required`.
 * - Stop and steer name the running turn's `execution_generation`.
 * - Approval and clarify prompts are `approval.request` / `clarify.request` events answered with
 *   `approval.respond` / `clarify.respond {prompt_id, execution_generation}`; they are turned into the server
 *   requests the chat already handles, and the chat's answers are turned back; those inside a replay too.
 *
 * Thread-safe: requests run on callers' coroutines, [inbound] on the client's actor.
 */
class CanonicalWire(
    private val clientVersion: String = "",
    private val newId: () -> String = { UUID.randomUUID().toString().replace("-", "") },
) {
    @Volatile
    var active: Boolean = false
        private set

    /** An open prompt; [profile] is the routing `profile` its session was opened under, which its answer names too. */
    private class Prompt(val sessionId: String, val generation: Long, val kind: String, val profile: JsonElement?)

    private val revisions = ConcurrentHashMap<String, Long>()
    private val generations = ConcurrentHashMap<String, Long>()
    private val subscriptions = ConcurrentHashMap<String, String>()
    private val prompts = ConcurrentHashMap<String, Prompt>()

    /**
     * The routing `profile` each session was last created or resumed under. The gateway hands a call that names
     * no profile to its launch profile, which does not hold a chat of another profile and refuses the answer.
     */
    private val profiles = ConcurrentHashMap<String, JsonElement>()

    /**
     * The stream epoch (`replay_epoch`) each session's latest create or resume named. Kept across sockets: a plain
     * socket drop keeps the session's event ring and its epoch; a gateway restart or an evicted ring starts a new one.
     */
    private val epochs = ConcurrentHashMap<String, String>()

    /**
     * The epoch the next `session.events.since` of each session names: the one in effect before the first resume
     * since the last replay, i.e. the epoch of the seqs the chat holds. The chat resumes first and asks for the replay
     * after, so the resume's own epoch would be the wrong one when the stream restarted in between: that one has to
     * answer `snapshot_required`, never replay a new stream from an old stream's seq. Taken by the replay.
     */
    private val replayEpochs = ConcurrentHashMap<String, String>()

    /** Prompt ids this client answered: their `*.settled` is not a withdrawal to show. */
    private val answered = ConcurrentHashMap.newKeySet<String>()

    /**
     * Prompt ids whose `*.settled` arrived: an answer to one has nothing left to do. Kept across sockets, unlike
     * [prompts]: a prompt this socket does not hold may still be open, a settled one never opens again.
     */
    private val settled = ConcurrentHashMap.newKeySet<String>()

    /**
     * Owner tokens of guarded model picks (`confirmation_required`), by "session|model|provider": from a pick's own
     * receipt, or from the `session.updated` of a pick deferred mid-turn that the gateway asked about at the turn's end.
     */
    private val modelTokens = ConcurrentHashMap<String, String>()

    /**
     * Per session, the `admission_id` of the oldest message this client sent that no `message.start` followed yet
     * (its receipt said `queued`). A Stop that finds no turn running withdraws it with `prompt.cancel`: the user
     * stopped the message just sent, before its turn was claimed or its first event arrived.
     */
    private val admissions = ConcurrentHashMap<String, String>()

    /**
     * Per session, a `compress` mutation that got no answer (the socket dropped, the call timed out): the user's next
     * Compact of the same focus sends it again exactly, same `request_id` and fences, so the gateway answers with the
     * stored receipt instead of summarizing a second time. Dropped once answered, refused, or seen in `session.updated`.
     */
    private val compressions = ConcurrentHashMap<String, JsonObject>()

    /**
     * Images uploaded with `image.attach_bytes` and not sent yet, per session, as the `{path, mime}` entries the
     * next `prompt.submit` lists. The gateway holds no queue of them for a client that asked `runtime.describe`.
     */
    private val staged = ConcurrentHashMap<String, List<JsonObject>>()

    /** `runtime.describe` of this connection: the create parameters and capabilities the gateway lists. */
    @Volatile private var contract: Contract? = null

    private class Contract(val parameters: Set<String>, val capabilities: Set<String>)

    /**
     * A new socket's `gateway.ready`: decides the wire and forgets what belonged to the old socket. [staged] is
     * not the socket's: the uploaded files stay on the server and are listed explicitly on the next submit, which
     * the gateway takes from any connection, while the composer still shows their chips as ready to send.
     */
    fun onReady(payload: JsonObject) {
        active = payload["session_authority"].let { it != null && it !is JsonNull }
        subscriptions.clear()
        prompts.clear()
        answered.clear()
        contract = null
    }

    // ---- gateway -> app ---------------------------------------------------------------------------------------

    /** The frames the app gets for one gateway event: the event itself, a server request, a withdrawal, or none. */
    fun inbound(event: Frame.Event): List<Frame> {
        if (!active) return listOf(event)
        val sid = event.sessionId
        val payload = event.payload
        if (sid.isNotEmpty()) {
            (event.generation ?: payload.long("execution_generation"))?.let { raise(generations, sid, it) }
            val revision = payload.long("revision")
            if (revision != null) {
                // A turn advances the revision without `session.updated`; `session.info` names the current one.
                if (event.type == "session.info") revisions[sid] = revision
                if (event.type == "session.updated" && (payload.string("session_id") ?: sid) == sid) raise(revisions, sid, revision)
            }
            if (event.type == "message.start") admissions.remove(sid)
            if (event.type == "session.updated") updated(sid, payload)
        }
        val kind = OPEN[event.type]
        val promptId = payload.string("prompt_id")
        if (kind != null && promptId != null) {
            val generation = payload.long("execution_generation") ?: event.generation ?: generations[sid] ?: 0L
            prompts[promptId] = Prompt(sid, generation, kind, profiles[sid])
            return listOf(Frame.ServerRequest(PROMPT_PREFIX + promptId, kind, promptParams(kind, sid, promptId, payload)))
        }
        if (event.type in SETTLED && promptId != null) {
            val prompt = prompts.remove(promptId)
            settled.add(promptId)
            if (answered.remove(promptId)) return emptyList()
            val cancel = buildJsonObject {
                put("id", PROMPT_PREFIX + promptId)
                put("method", prompt?.kind ?: event.type.substringBefore('.'))
                put("reason", "resolved")
            }
            return listOf(Frame.Event("request.cancel", sid, event.seq, cancel, event.generation))
        }
        return listOf(event)
    }

    /**
     * A `session.events.since` result whose prompt events went through [inbound] as the live socket's would have.
     * A replayed `*.settled` becomes, in its place and under its seq, the withdrawal [inbound] makes of it (none: it
     * stays as sent), so a card settled while the socket was down goes. A replayed `*.request` stays among the events
     * and is listed in `open_requests` as the server request the chat adopts after the events, unless it was settled
     * since. The chat reads the result as before; one without prompt events comes back as the gateway sent it.
     */
    private fun replayed(result: JsonObject): JsonObject {
        val events = result["events"] as? JsonArray ?: return result
        val opened = mutableListOf<Frame.ServerRequest>()
        var changed = false
        val rewritten = events.map { entry ->
            val o = entry as? JsonObject ?: return@map entry
            val type = o.string("type") ?: return@map entry
            if (type !in OPEN && type !in SETTLED) return@map entry
            changed = true
            val frame = Frame.Event(type, o.string("session_id").orEmpty(), o.long("seq"), o["payload"] as? JsonObject ?: EMPTY, o.long("execution_generation"))
            val out = inbound(frame)
            opened += out.filterIsInstance<Frame.ServerRequest>()
            val cancel = out.firstOrNull { it is Frame.Event && it.type == "request.cancel" } as Frame.Event?
            cancel?.let { JsonObject(o + ("type" to JsonPrimitive(it.type)) + ("payload" to it.payload)) } ?: entry
        }
        if (!changed) return result
        val open = buildJsonArray {
            (result["open_requests"] as? JsonArray)?.forEach { add(it) }
            opened.distinctBy { it.id }
                .filter { it.id.removePrefix(PROMPT_PREFIX).let { id -> prompts.containsKey(id) && id !in settled } }
                .forEach { add(buildJsonObject { put("id", it.id); put("method", it.method); put("params", it.params) }) }
        }
        return JsonObject(result + ("events" to JsonArray(rewritten)) + ("open_requests" to open))
    }

    /**
     * A mutation's outcome, sent to every viewer. A model pick deferred mid-turn and held at the turn's end for
     * the user's confirmation names its owner token here only: kept like a receipt's, for the confirmed resend.
     * A compress seen here is answered, so a later Compact is a new one.
     */
    private fun updated(sid: String, payload: JsonObject) {
        when (payload.string("operation")) {
            "compress" -> compressions.remove(sid)
            "model" -> {
                val pick = payload["payload"] as? JsonObject ?: return
                val confirm = payload.string("confirm")
                if (payload.string("status") == "confirmation_required" && confirm != null) {
                    modelTokens["$sid|${pick.string("model")}|${pick.string("provider")}"] = confirm
                }
            }
        }
    }

    /**
     * The call that answers server request [id] with [result] on the new wire, or null when [id] is not one of
     * this class's prompts (the caller then answers with a plain response frame). An empty method: the prompt was
     * settled already and nothing is sent. [UNKNOWN_PROMPT]: this socket does not hold the prompt (it opened on an
     * earlier socket and no resume offered it again), so no answer can be sent and the caller must not report one.
     */
    fun answer(id: String, result: JsonObject): Pair<String, JsonObject>? {
        if (!active || !id.startsWith(PROMPT_PREFIX)) return null
        val promptId = id.removePrefix(PROMPT_PREFIX)
        val prompt = prompts[promptId] ?: return if (promptId in settled) NOTHING else (UNKNOWN_PROMPT to EMPTY)
        answered.add(promptId)
        val params = buildJsonObject {
            put("session_id", prompt.sessionId)
            put("execution_generation", prompt.generation)
            put("prompt_id", promptId)
            prompt.profile?.let { put("profile", it) }
            if (prompt.kind == "approval") {
                put("choice", result.string("choice") ?: "deny")
            } else {
                // A skipped question (null) and a cancelled card (no `answers`) are the empty answer.
                put("answer", (result["answers"] as? JsonObject)?.string(promptId).orEmpty())
            }
        }
        return (if (prompt.kind == "approval") "approval.respond" else "clarify.respond") to params
    }

    /** Whether [request] answers [method] here, with no call: it then needs no connected socket. */
    fun local(method: String): Boolean = active && method == "image.detach"

    /** Whether [id] is a prompt of this class: a declined one gets no frame at all (it stays open, then times out). */
    fun owns(id: String): Boolean = active && id.startsWith(PROMPT_PREFIX)

    // ---- app -> gateway ---------------------------------------------------------------------------------------

    /**
     * Sends [method] as the gateway takes it and returns the result in the shape the app reads. [onRewound] runs once
     * an edit's `rewind` committed, before its `prompt.submit` goes out: a caller whose own deadline then ends the call
     * knows the cut is durable and reports a [RewoundThenFailed] too ([GatewayClient.request]).
     */
    suspend fun request(method: String, params: JsonObject, timeoutMs: Long, send: RawSend, onRewound: () -> Unit = {}): JsonObject {
        // `through_row_id` is this class's own key ([GatewaySession.branch]); the old wire refuses unknown keys.
        if (!active) return send(method, if (method == "session.branch") JsonObject(params - "through_row_id") else params, timeoutMs)
        val sid = params.string("session_id").orEmpty()
        // Nothing is queued on the gateway: an image that is not listed on the next submit is not sent. Taken off
        // here before any call, so a chip removed while the socket is down does not ride along after the reconnect.
        if (method == "image.detach") return EMPTY.also { staged.computeIfPresent(sid) { _, list -> list.filter { it.string("path") != params.string("path") }.ifEmpty { null } } }
        // Asked first on every connection: it also tells the gateway that this client lists its attachments itself.
        describe(send)
        return when (method) {
            "session.create" -> create(params, timeoutMs, send)
            "image.attach_bytes" -> attach(sid, method, params, timeoutMs, send).also { result ->
                val path = result.string("path")
                val mime = result.string("mime")
                if (path != null && mime != null) {
                    staged.merge(sid, listOf(obj("path" to JsonPrimitive(path), "mime" to JsonPrimitive(mime)))) { old, new -> old + new }
                }
            }
            // The gateway renders no PDF pages; the caller attaches the PDF as a file instead.
            "pdf.attach" -> throw PdfPagesUnavailable()
            "file.attach" -> attach(sid, method, params, timeoutMs, send)
            "session.resume" -> resume(params, timeoutMs, send)
            "session.events.since" -> {
                val epoch = replayEpochs.remove(sid)
                replayed(send(method, if (epoch == null || params["replay_epoch"] != null) params else JsonObject(params + ("replay_epoch" to JsonPrimitive(epoch))), timeoutMs))
            }
            "prompt.submit" -> submit(sid, params, timeoutMs, send, onRewound)
            "session.interrupt" -> interrupt(sid, params, timeoutMs, send)
            "session.steer" -> steer(sid, params, timeoutMs, send)
            "session.title" -> mutate(sid, params, "rename", obj("title" to params["title"]), false, timeoutMs, send)
            "session.archive" -> mutate(sid, params, "archive", obj("archived" to params["archived"]), false, timeoutMs, send)
            "session.delete" -> mutate(sid, params, "delete", EMPTY, true, timeoutMs, send)
            "session.cwd.set" -> mutate(sid, params, "workspace", obj("cwd" to params["cwd"]), true, timeoutMs, send)
            "session.compress" -> mutate(sid, params, "compress", EMPTY, true, timeoutMs, send)
            "session.branch" -> branch(sid, params, timeoutMs, send)
            "session.close" -> close(sid, params, timeoutMs, send)
            "config.set" -> if (params.string("key") == "model") model(sid, params, timeoutMs, send) else send(method, params, timeoutMs)
            "slash.exec" -> slash(sid, params, timeoutMs, send)
            "approval.respond" -> send(method, approvalByRequestId(params), timeoutMs)
            else -> send(method, params, timeoutMs)
        }
    }

    /**
     * The caller's `idempotency_key` (the old wire's retry identity, [GatewaySession.create]) becomes the gateway's
     * `request_id`, which is the same thing on this wire: a create retried after its reply was lost with the socket
     * gets the session the first one made instead of a second chat. The old key itself is not one of the gateway's.
     */
    private suspend fun create(params: JsonObject, timeoutMs: Long, send: RawSend): JsonObject {
        val known = describe(send)
        val request = buildJsonObject {
            params.forEach { (key, value) -> if (key != "source" && key != CREATE_KEY) put(key, value) }
            put("source", SURFACE)
            put("request_id", params.string(CREATE_KEY) ?: newId())
            if ("client" in known.parameters) {
                put("client", buildJsonObject {
                    put("name", CLIENT_NAME)
                    if (CLIENT_VERSION.matches(clientVersion)) put("version", clientVersion)
                    if ("client-identity-v1" in known.capabilities) put("kind", "mobile")
                })
            }
        }
        return send("session.create", request, timeoutMs).also { created ->
            adopt(created)
            created.string("session_id")?.let { route(it, params); epoch(it, created) }
        }
    }

    /** `runtime.describe`, once per connection; empty when the gateway does not serve it (nothing optional is sent). */
    private suspend fun describe(send: RawSend): Contract {
        contract?.let { return it }
        val described = try {
            send("runtime.describe", EMPTY, DESCRIBE_TIMEOUT_MS)
        } catch (e: RpcException) {
            // Not served: nothing optional is sent on this connection, and it is not asked again.
            return Contract(emptySet(), emptySet()).also { contract = it }
        }
        val create = described["session_create"] as? JsonObject
        return Contract(create.strings("parameters"), described.strings("capabilities")).also { contract = it }
    }

    private suspend fun resume(params: JsonObject, timeoutMs: Long, send: RawSend): JsonObject {
        val request = buildJsonObject {
            params.forEach { (key, value) -> if (key in RESUME_KEYS) put(key, value) }
            put("display_projection", true)
        }
        val snapshot = send("session.resume", request, timeoutMs)
        adopt(snapshot)
        val sid = snapshot.string("session_id") ?: params.string("session_id").orEmpty()
        route(sid, params)
        epoch(sid, snapshot)
        // The gateway's display rows (`text`, tool rows labelled, steers unwrapped) are what the old wire returned
        // as `messages`; its own `messages` are stored rows (`content`).
        val messages = snapshot["display_messages"] as? JsonArray ?: (snapshot["messages"] as? JsonArray)?.let(::storedRows)
        val open = buildJsonArray {
            (snapshot["open_requests"] as? JsonArray)?.forEach { add(it) }
            (snapshot["prompts"] as? JsonArray)?.forEach { entry ->
                val prompt = entry as? JsonObject ?: return@forEach
                val kind = prompt.string("kind")?.takeIf { it in KINDS } ?: return@forEach
                val id = prompt.string("prompt_id") ?: return@forEach
                val generation = prompt.long("execution_generation") ?: generations[sid] ?: 0L
                prompts[id] = Prompt(sid, generation, kind, params["profile"])
                answered.remove(id)
                add(buildJsonObject {
                    put("id", PROMPT_PREFIX + id)
                    put("method", kind)
                    put("params", promptParams(kind, sid, id, prompt))
                })
            }
        }
        return JsonObject(snapshot - "display_messages" + ("open_requests" to open) + ("messages" to (messages ?: JsonArray(emptyList()))))
    }

    private suspend fun submit(sid: String, params: JsonObject, timeoutMs: Long, send: RawSend, onRewound: () -> Unit): JsonObject {
        val row = params.long("truncate_before_row_id")
        if (row != null) {
            // Edit / regenerate: the gateway has no truncation keys on a submit; the cut is its own mutation.
            mutate(sid, params, "rewind", obj("target_message_id" to JsonPrimitive(row)), true, timeoutMs, send)
            onRewound()
        }
        val images = staged[sid].orEmpty()
        val request = buildJsonObject {
            params.forEach { (key, value) -> if (key !in TRUNCATE_KEYS) put(key, value) }
            if (params.string("submission_id") == null && params.string("input_id") == null) put("submission_id", newId())
            if (images.isNotEmpty() && params["attachments"] == null) put("attachments", JsonArray(images))
        }
        val receipt = try {
            send("prompt.submit", request, timeoutMs)
        } catch (e: IOException) {
            // The cut is durable already: the caller must not show the rows it dropped as still there.
            throw if (row != null) RewoundThenFailed(e) else e
        }
        return receipt.also {
            // Sent: only images uploaded while the call ran stay for the next message.
            staged.computeIfPresent(sid) { _, list -> (list - images.toSet()).ifEmpty { null } }
            // The receipt names its session in `ref`; a claimed one names its turn's generation, a queued one its admission.
            if ((it["ref"] as? JsonObject)?.string("session_id") == sid) {
                it.long("execution_generation")?.let { generation -> raise(generations, sid, generation) }
                val admission = it.string("admission_id")
                if (admission != null && it.string("status") == "queued") admissions.putIfAbsent(sid, admission)
            }
        }
    }

    /**
     * Stop names the running turn. The messages queued behind it run next, as the gateway orders them
     * ([RpcTransport.stopKeepsQueue]); the old wire dropped them. A turn claimed since the last event this client
     * saw refuses the old generation (`stale_generation`): read again and stopped once more. When nothing was
     * running, the stop is meant for the message just sent, still waiting for its turn: that one is withdrawn
     * (`prompt.cancel` also stops it if it was claimed meanwhile).
     */
    private suspend fun interrupt(sid: String, params: JsonObject, timeoutMs: Long, send: RawSend): JsonObject {
        suspend fun attempt() = send("session.interrupt", params.plus("execution_generation", generation(sid, params, send)), timeoutMs)
        val handle = try {
            attempt()
        } catch (e: RpcException) {
            if (e.message != "stale_generation") throw e
            refresh(sid, params, send)
            attempt()
        }
        if (handle.string("execution_state") == "idle") {
            admissions.remove(sid)?.let { id ->
                send("prompt.cancel", profiled(params, obj("session_id" to JsonPrimitive(sid), "admission_id" to JsonPrimitive(id))), timeoutMs)
            }
        }
        // The receipt names the turn's state, not a status; a refusal would have been an error.
        return buildJsonObject { put("status", "interrupted") }
    }

    /**
     * Steer names the running turn. A turn that ended before the steer arrived refuses it (`stale_generation`) and
     * nothing reached an agent, so it is answered `rejected` and the chat sends the text as a message. A `rejected`
     * without `delivered: false` may have reached the agent: sending it again could run it twice, so it fails.
     */
    private suspend fun steer(sid: String, params: JsonObject, timeoutMs: Long, send: RawSend): JsonObject {
        val receipt = try {
            send("session.steer", params.plus("execution_generation", generation(sid, params, send)), timeoutMs)
        } catch (e: RpcException) {
            if (e.message != "stale_generation") throw e
            return obj("status" to JsonPrimitive("rejected"), "delivered" to JsonPrimitive(false))
        }
        val undelivered = (receipt["delivered"] as? JsonPrimitive)?.booleanOrNull == false
        if (receipt.string("status") == "rejected" && !undelivered) throw IOException("the agent did not take it")
        return receipt
    }

    /**
     * An upload sent before the chat's resume after a reconnect: this socket holds no subscription to the session
     * yet, and the gateway refuses it (`permission_denied`, nothing written). Resumed here once and sent again.
     */
    private suspend fun attach(sid: String, method: String, params: JsonObject, timeoutMs: Long, send: RawSend): JsonObject =
        try {
            send(method, params, timeoutMs)
        } catch (e: RpcException) {
            if (e.message != "permission_denied") throw e
            refresh(sid, params, send)
            send(method, params, timeoutMs)
        }

    private suspend fun branch(sid: String, params: JsonObject, timeoutMs: Long, send: RawSend): JsonObject {
        // The gateway cuts a branch at a stored row, not at a count of rows; without the row it would copy the whole chat.
        val through = params.long("through_row_id") ?: throw IOException("This message is not saved yet; try again in a moment")
        val receipt = mutate(sid, params, "branch", obj("through_message_id" to JsonPrimitive(through)), true, timeoutMs, send)
        val child = receipt.string("branched_session_id") ?: throw IOException("session.branch: malformed result: no branched_session_id")
        // The receipt carries counts only. The child's rows are read without attaching to it: the newest page, whose
        // last row is the cut the caller checks (rows are oldest first in either order; the default page is the oldest).
        val read = obj("session_id" to JsonPrimitive(child), "order" to JsonPrimitive("latest"), "limit" to JsonPrimitive(BRANCH_ROWS))
        val rows = runCatching { send("session.transcript", profiled(params, read), timeoutMs) }
            .getOrNull()?.get("rows") as? JsonArray
        return buildJsonObject {
            put("session_id", child)
            put("stored_session_id", child)
            receipt["title"]?.let { put("title", it) }
            put("message_count", receipt.long("copied_messages") ?: 0L)
            put("messages", JsonArray(rows.orEmpty().filter { (it as? JsonObject)?.string("row_kind") != "compaction" }))
        }
    }

    private suspend fun close(sid: String, params: JsonObject, timeoutMs: Long, send: RawSend): JsonObject {
        // The gateway keeps a session alive without viewers; leaving it is dropping this socket's subscription.
        val subscription = subscriptions.remove(sid) ?: return EMPTY
        return send("session.detach", profiled(params, obj("session_id" to JsonPrimitive(sid), "subscription_id" to JsonPrimitive(subscription))), timeoutMs)
    }

    private suspend fun model(sid: String, params: JsonObject, timeoutMs: Long, send: RawSend): JsonObject {
        val pick = modelPick(params.string("value").orEmpty()) ?: return send("config.set", params, timeoutMs)
        val key = "$sid|${pick.first}|${pick.second}"
        val confirmed = (params["confirm_expensive_model"] as? JsonPrimitive)?.booleanOrNull == true
        val payload = buildJsonObject {
            put("model", pick.first)
            pick.second?.let { put("provider", it) }
            if (confirmed) modelTokens[key]?.let { put("confirm", it) }
        }
        val receipt = mutate(sid, params, "model", payload, true, timeoutMs, send)
        val status = receipt.string("status")
        val confirm = receipt.string("confirm")
        if (status == "confirmation_required" && confirm != null) modelTokens[key] = confirm else modelTokens.remove(key)
        return buildJsonObject {
            put("value", receipt.string("model") ?: pick.first)
            put("scope", "session")
            put("deferred", status == "deferred")
            put("confirm_required", status == "confirmation_required")
            receipt.string("confirm_message")?.let { put("confirm_message", it) }
            receipt.string("warning")?.let { put("warning", it) }
        }
    }

    /** `/model`, `/branch` and `/compress` typed as commands are mutations on the gateway, not commands it runs. */
    private suspend fun slash(sid: String, params: JsonObject, timeoutMs: Long, send: RawSend): JsonObject {
        val words = params.string("command").orEmpty().trim().trimStart('/').split(Regex("\\s+"))
        val arg = words.drop(1).joinToString(" ")
        val (operation, payload) = when (words.firstOrNull()) {
            "compress" -> "compress" to if (arg.isEmpty()) EMPTY else obj("focus" to JsonPrimitive(arg))
            "branch" -> "branch" to if (arg.isEmpty()) EMPTY else obj("title" to JsonPrimitive(arg))
            "model" -> {
                val pick = modelPick(arg)
                val bare = words.drop(1).singleOrNull()?.takeIf { !it.startsWith("-") }
                when {
                    pick != null -> "model" to obj("model" to JsonPrimitive(pick.first), "provider" to pick.second?.let(::JsonPrimitive))
                    bare != null -> "model" to obj("model" to JsonPrimitive(bare))
                    else -> return send("slash.exec", params, timeoutMs)
                }
            }
            else -> return send("slash.exec", params, timeoutMs)
        }
        val receipt = mutate(sid, params, operation, payload, true, timeoutMs, send)
        val output = when (operation) {
            "model" -> receipt.string("confirm_message") ?: receipt.string("note")
                ?: "model: ${receipt.string("model")}${receipt.string("provider")?.let { " ($it)" }.orEmpty()}"
            "branch" -> "branch: ${receipt.string("branched_session_id")}"
            else -> (receipt["summary"] as? JsonObject)?.string("headline")
                ?: (receipt["lines"] as? JsonArray)?.joinToString("\n") { (it as? JsonPrimitive)?.contentOrNull.orEmpty() }
                ?: "compress: ok"
        }
        return buildJsonObject {
            put("type", "exec")
            put("output", output)
        }
    }

    /** The old `approval.respond {request_id}` (a resumed pending approval) with the gateway's own fields. */
    private fun approvalByRequestId(params: JsonObject): JsonObject {
        if (params["prompt_id"] != null) return params
        val id = params.string("request_id") ?: return params
        val prompt = prompts[id] ?: return params
        answered.add(id)
        return profiled(params, buildJsonObject {
            put("session_id", prompt.sessionId)
            put("execution_generation", prompt.generation)
            put("prompt_id", id)
            put("choice", params.string("choice") ?: "deny")
        })
    }

    /**
     * One `session.mutate`. A fence the gateway refuses (`revision_conflict`, `stale_generation`: this client
     * missed an update) wrote nothing: the fences are read again from a fresh snapshot and the edit is sent once
     * more, under a new request id. Not a compress: each new request id summarizes the chat again, a call of
     * minutes, so its refusal is the caller's to show; and one that got no answer is sent again exactly
     * ([compressions]).
     */
    private suspend fun mutate(
        sid: String, source: JsonObject, operation: String, payload: JsonObject, fenced: Boolean, timeoutMs: Long, send: RawSend,
    ): JsonObject {
        val compress = operation == "compress"
        if (revisions[sid] == null || (fenced && generations[sid] == null)) refresh(sid, source, send)
        suspend fun attempt(): JsonObject {
            val request = compressions[sid]?.takeIf { compress && it["payload"] == payload } ?: profiled(source, buildJsonObject {
                put("session_id", sid)
                put("request_id", newId())
                put("expected_revision", revisions[sid] ?: throw IOException("Open the chat again before changing it"))
                if (fenced) put("expected_generation", generations[sid] ?: throw IOException("Open the chat again before changing it"))
                put("operation", operation)
                put("payload", payload)
            })
            // Kept until the gateway answers: a drop or a timeout (a cancellation) leaves it for the next Compact.
            if (compress) compressions[sid] = request
            val receipt = try {
                send("session.mutate", request, timeoutMs)
            } catch (e: RpcException) {
                if (compress) compressions.remove(sid, request)
                throw e
            }
            if (compress) compressions.remove(sid, request)
            return receipt.also(::adopt)
        }
        return try {
            attempt()
        } catch (e: RpcException) {
            if (e.message !in FENCE_REFUSALS || compress) throw e
            refresh(sid, source, send)
            attempt()
        }
    }

    /** The running turn's generation, read from a fresh snapshot when no event or snapshot named one yet. */
    private suspend fun generation(sid: String, source: JsonObject, send: RawSend): Long {
        if (generations[sid] == null) refresh(sid, source, send)
        return generations[sid] ?: throw IOException("Open the chat again before controlling this turn")
    }

    /** Reads the session's fences again: a resume of a session this socket already views changes nothing else. */
    private suspend fun refresh(sid: String, source: JsonObject, send: RawSend) {
        val snapshot = send("session.resume", profiled(source, obj("session_id" to JsonPrimitive(sid), "omit_messages" to JsonPrimitive(true))), REFRESH_TIMEOUT_MS)
        snapshot.long("revision")?.let { revisions[sid] = it }
        snapshot.long("execution_generation")?.let { raise(generations, sid, it) }
        snapshot.string("subscription_id")?.let { subscriptions[sid] = it }
    }

    /** Takes the fences a snapshot or a mutation receipt names; neither ever moves backwards. */
    private fun adopt(result: JsonObject) {
        val sid = result.string("session_id") ?: return
        result.long("revision")?.let { raise(revisions, sid, it) }
        result.long("execution_generation")?.let { raise(generations, sid, it) }
        result.string("subscription_id")?.let { subscriptions[sid] = it }
    }

    /**
     * Takes the stream epoch a create or resume [result] of [sid] names. The next replay names the epoch from before
     * it ([replayEpochs]): the chat's seqs are older than this snapshot. A first open has no earlier one.
     */
    private fun epoch(sid: String, result: JsonObject) {
        if (sid.isEmpty()) return
        val epoch = result.string("replay_epoch") ?: return
        replayEpochs.putIfAbsent(sid, epochs.put(sid, epoch) ?: epoch)
    }

    private fun raise(map: ConcurrentHashMap<String, Long>, key: String, value: Long) {
        map.merge(key, value) { old, new -> maxOf(old, new) }
    }

    /** Keeps the routing `profile` of [source] (none: the default) as the one [sid]'s prompts are answered under. */
    private fun route(sid: String, source: JsonObject) {
        if (sid.isEmpty()) return
        source["profile"]?.let { profiles[sid] = it } ?: profiles.remove(sid)
    }

    /** [body] with the routing `profile` of [source], which belongs to the envelope of every call. */
    private fun profiled(source: JsonObject, body: JsonObject): JsonObject =
        source["profile"]?.let { JsonObject(body + ("profile" to it)) } ?: body

    /** The params of the server request the chat shows for a prompt, as the dashboard's relay builds them. */
    private fun promptParams(kind: String, sid: String, promptId: String, prompt: JsonObject): JsonObject = buildJsonObject {
        put("session_id", sid)
        if (kind == "approval") {
            put("request_id", promptId)
            APPROVAL_FIELDS.forEach { key -> prompt[key]?.let { put(key, it) } }
        } else {
            put("questions", buildJsonArray {
                add(buildJsonObject {
                    put("qid", promptId)
                    put("question", prompt.string("question").orEmpty())
                    put("choices", (prompt["choices"] as? JsonArray)?.takeIf { it.isNotEmpty() } ?: JsonNull)
                    put("multi_select", (prompt["multi_select"] as? JsonPrimitive)?.booleanOrNull ?: false)
                })
            })
        }
    }

    /** Stored rows (`content`, `tool_name`) as display rows, for a gateway that sent no display projection. */
    private fun storedRows(rows: JsonArray): JsonArray = JsonArray(rows.map { row ->
        val o = row as? JsonObject ?: return@map row
        if (o["text"] != null) return@map o
        val text = when (val content = o["content"]) {
            is JsonPrimitive -> content.contentOrNull.orEmpty()
            is JsonArray -> content.mapNotNull { part ->
                when (part) {
                    is JsonPrimitive -> part.contentOrNull
                    is JsonObject -> part.string("text") ?: part.string("type")?.let { if ("image" in it) "[image]" else "[$it]" }
                    else -> null
                }
            }.joinToString("\n")
            else -> ""
        }
        JsonObject(o + ("text" to JsonPrimitive(text)) + (o["tool_name"]?.let { mapOf("name" to it) } ?: emptyMap()))
    })

    private fun JsonObject.plus(key: String, value: Long): JsonObject = JsonObject(this + (key to JsonPrimitive(value)))

    companion object {
        /** Ids of the server requests made here from the gateway's prompt events. */
        const val PROMPT_PREFIX = "prompt-"

        /** The policy label of the app's chats: the gateway's client-surface policy, shown in every session list. */
        const val SURFACE = "gui"
        const val CLIENT_NAME = "tsukaima"

        private val CLIENT_VERSION = Regex("[!-~]{1,64}")
        private val OPEN = mapOf("approval.request" to "approval", "clarify.request" to "clarify")
        private val KINDS = setOf("approval", "clarify")
        private val SETTLED = setOf("approval.settled", "clarify.settled")
        private val APPROVAL_FIELDS = listOf("command", "description", "choices", "timeout_s", "edit")
        /** `omit_messages` only from [GatewaySession.resumeQuiet]; the chat's own resume never names it. */
        private val RESUME_KEYS = setOf("session_id", "profile", "omit_messages")

        /** The old wire's create retry identity, sent by [GatewaySession.create]; the `request_id` here. */
        private const val CREATE_KEY = "idempotency_key"
        private val TRUNCATE_KEYS = setOf(
            "confirm_truncate", "confirm_empty_truncate", "confirm_deep_truncate", "truncate_before_row_id",
            "truncate_before_message_id", "truncate_before_user_ordinal", "rebind_survivor_row_ids",
        )
        private val FENCE_REFUSALS = setOf("revision_conflict", "stale_generation")
        private val EMPTY = JsonObject(emptyMap())

        /** An answer to a prompt that is gone: nothing is sent. */
        private val NOTHING = "" to EMPTY

        /** The method [answer] names for a prompt this socket does not hold: nothing can be sent. */
        const val UNKNOWN_PROMPT = "unknown-prompt"

        /** Rows read back from a new branch: the caller checks only the last one, so a small page will do. */
        private const val BRANCH_ROWS = 20
        private const val DESCRIBE_TIMEOUT_MS = 15_000L
        private const val REFRESH_TIMEOUT_MS = 30_000L

        /**
         * `<model> --provider <slug> [--session]`, the picker's `config.set` value, as (model, provider); or
         * `<model> --session`, a name the user typed (the assistant model), with no provider.
         */
        internal fun modelPick(value: String): Pair<String, String?>? {
            val words = value.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (words.size == 2 && words[1] == "--session" && !words[0].startsWith("-")) return words[0] to null
            val rest = if (words.lastOrNull() == "--session") words.dropLast(1) else words
            if (rest.size != 3 || rest[0].startsWith("-") || rest[1] != "--provider" || rest[2].startsWith("-")) return null
            return rest[0] to rest[2]
        }

        private fun obj(vararg entries: Pair<String, JsonElement?>): JsonObject =
            JsonObject(entries.mapNotNull { (key, value) -> value?.let { key to it } }.toMap())

        private fun JsonObject.string(key: String): String? =
            (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull

        private fun JsonObject.long(key: String): Long? =
            (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull

        private fun JsonObject?.strings(key: String): Set<String> =
            (this?.get(key) as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toSet()
    }
}
