package app.tsukaima.data.api

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import app.tsukaima.data.prefs.Settings
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSource
import java.io.Closeable
import java.io.IOException
import java.net.URLDecoder
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Hermes dashboard REST client. [baseUrl] has no trailing slash. [settings] supplies the active
 * profile, which is appended as `?profile=` to management endpoints when it is not "default".
 * [plainClient] (no auth interceptor) fetches images from other origins ([fetchImage]); it defaults to [client],
 * whose requests to other origins then go out tagged [NoAuth].
 */
class HermesApi(
    private val client: OkHttpClient,
    private val baseUrl: () -> String,
    private val settings: () -> Settings = { Settings() },
    private val plainClient: OkHttpClient = client,
) {
    // ---- public / auth -------------------------------------------------------------------

    suspend fun health(): HealthDto = get("api/health", HealthDto.serializer(), managed = false, auth = false)

    /**
     * `GET /api/status` for the active profile (`?profile=` when not "default": the gateway Start/Stop/Restart act
     * on that profile's gateway, so the state they wait on must be its too). A public route, but sent with the
     * stored credential: a Hermes 1.0 gateway Webapp answers an unverified caller only a signed-out subset (no
     * platforms, session counts or `gateway_updated_at`). Tagged [NoReLogin], so a 401 never starts a password
     * re-login. [health] stays unauthenticated for the sign-in form's probe.
     */
    suspend fun status(): StatusDto {
        val request = newRequest("GET", "api/status", null, true, true, emptyArray())
            .newBuilder().tag(NoReLogin::class.java, NoReLogin()).build()
        return call(request) { HermesJson.decodeFromString(StatusDto.serializer(), it) }
    }

    suspend fun systemStats(): SystemStatsDto = get("api/system/stats", SystemStatsDto.serializer(), managed = false)

    suspend fun authProviders(): List<String> =
        get("api/auth/providers", JsonObject.serializer(), managed = false, auth = false)["providers"]
            ?.jsonArray.orEmpty()
            .mapNotNull { (it as? JsonObject)?.get("name")?.jsonPrimitive?.content }

    suspend fun me(): AuthMeDto = get("api/auth/me", AuthMeDto.serializer(), managed = false)

    suspend fun wsTicket(): String =
        send("POST", "api/auth/ws-ticket", JsonObject.serializer(), managed = false).requireString("ticket", "ws-ticket")

    /** Blocking password login (used by the auth interceptor on the OkHttp thread). Returns the session token. */
    fun loginBlocking(username: String, password: String): String {
        val body = buildJsonObject {
            put("provider", "basic")
            put("username", username)
            put("password", password)
        }
        val request = Request.Builder()
            .url(url("auth/password-login", managed = false))
            .post(HermesJson.encodeToString(JsonObject.serializer(), body).toRequestBody(JSON))
            .tag(NoAuth::class.java, NoAuth())
            .build()
        client.newCall(request).execute().use { response ->
            when (response.code) {
                401 -> throw AuthException("Invalid username or password (401)")
                // Transient: not a credentials verdict, so no re-login latch and no sign-in prompt. The server's
                // `detail` ("Too many login attempts…", "Provider unreachable: …") rides along for the sign-in form.
                429 -> throw ApiException(429, "Login rate limited by server (429)", ApiException.fromResponse(429, response.body.string()).detail)
                503 -> throw ApiException(503, "Login unavailable on server (503)", ApiException.fromResponse(503, response.body.string()).detail)
            }
            if (!response.isSuccessful) throw ApiException.fromResponse(response.code, response.body.string())
            val cookies = response.headers("Set-Cookie")
            return cookies.firstNotNullOfOrNull { parseSessionCookie(it) }
                ?: gatewayCookies(cookies)
                ?: throw ApiException(response.code, "Login response carried no $SESSION_COOKIE cookie")
        }
    }

    suspend fun login(username: String, password: String): String =
        withContext(Dispatchers.IO) { loginBlocking(username, password) }

    /**
     * `POST {origin}/auth/logout` with [credential] (the stored one, bound to [origin]), so the server revokes the
     * sign-in: Hermes ends the whole login (every token of its session id), not only the copy on this phone. That
     * route is public and reads only cookies, so the credential goes as a `Cookie` header: the Webapp's cookies as
     * stored ([AuthInterceptor.COOKIE_CREDENTIAL]), or a bearer as the session cookie ([logoutCookie]). On
     * [plainClient], tagged [NoAuth] (no re-login), without following the server's 302 to its login page, and given
     * at most [LOGOUT_TIMEOUT_MS]: the caller signs out locally whatever this does. Any answer is ignored; a failure
     * throws as usual ([IOException], an origin that is no URL), a timeout returns quietly.
     */
    suspend fun logout(origin: String, credential: String) {
        val target = origin.toHttpUrl()
        val request = Request.Builder()
            .url(target.newBuilder().addPathSegments("auth/logout").build())
            .post(HermesJson.encodeToString(JsonObject.serializer(), EMPTY_BODY).toRequestBody(JSON))
            .header("Cookie", logoutCookie(target, credential))
            .tag(NoAuth::class.java, NoAuth())
            .build()
        withTimeoutOrNull(LOGOUT_TIMEOUT_MS) { logoutClient.newCall(request).await().close() }
    }

    /** [plainClient] that never follows the logout's redirect (a `GET /login` the phone has no use for). */
    private val logoutClient: OkHttpClient by lazy {
        plainClient.newBuilder().followRedirects(false).followSslRedirects(false).build()
    }

    // ---- sessions ------------------------------------------------------------------------

    /**
     * `GET /api/sessions`. [limit] is clamped to the server's `0..100` (it answers 422 outside it).
     * [archived] is `exclude` (server default) / `only` / `include`; [excludeSources] is a comma list. [offset]
     * skips rows (paging); [order] is `created` (server default) or `recent` (latest activity first).
     */
    suspend fun sessions(
        limit: Int = MAX_SESSIONS,
        archived: String? = null,
        excludeSources: String? = null,
        source: String? = null,
        offset: Int = 0,
        order: String? = null,
    ): List<SessionDto> =
        get(
            "api/sessions", "sessions", SessionDto.serializer(),
            "limit" to limit.coerceIn(0, MAX_SESSIONS).toString(),
            "archived" to archived,
            "exclude_sources" to excludeSources,
            "source" to source,
            "offset" to offset.takeIf { it > 0 }?.toString(),
            "order" to order,
        )

    /**
     * The drawer's first page: archived ones too (split client-side), and the cron-run sessions as their own list
     * (`source=cron`, as the dashboard does) so the 100-row cap applies to each, not to both together.
     */
    suspend fun drawerSessions(): List<SessionDto> = drawerPage(MAX_SESSIONS).sessions

    /**
     * The drawer's list with up to [chats] chats, most recently used first (`order=recent`, read in pages of the
     * server's 100-row cap), and the newest cron runs. [DrawerSessions.more]: the last page came back full, so the
     * server probably has older chats. Every page also carries the server's pinned back-fill (each pinned row not on
     * that page, after the ranked rows), so the offset moves by the ranked part only, at most the rows asked for:
     * counting the back-fill would skip as many older chats on each later page.
     */
    suspend fun drawerPage(chats: Int): DrawerSessions = coroutineScope {
        val cron = async { sessions(MAX_SESSIONS, archived = "include", source = "cron") }
        val list = mutableListOf<SessionDto>()
        var offset = 0
        var more = false
        while (offset < chats) {
            val want = minOf(MAX_SESSIONS, chats - offset)
            val page = sessions(want, archived = "include", excludeSources = "cron", offset = offset, order = "recent")
            list += page
            val ranked = minOf(page.size, want)
            offset += ranked
            more = ranked >= want
            if (!more) break
        }
        DrawerSessions(list.distinctBy { it.id } + cron.await(), more)
    }

    suspend fun renameSession(id: String, title: String) = editSession(id) { put("title", title) }

    /**
     * Archives or restores a session. Archiving also unpins it (`pinned: false` in the same PATCH), as the desktop
     * does: the server keeps the pin otherwise, and its lists back-fill pinned rows even when archived, so other
     * clients would go on showing the archived chat under Pinned.
     */
    suspend fun archiveSession(id: String, archived: Boolean) = editSession(id) {
        put("archived", archived)
        if (archived) put("pinned", false)
    }

    /** Pins or unpins a session (`pinned`: kept at the top of every client's list, exempt from auto-archive). */
    suspend fun pinSession(id: String, pinned: Boolean) = editSession(id) { put("pinned", pinned) }

    /** `DELETE /api/sessions/{id}`, fenced; a row the server no longer has is already deleted ([fenced] `goneIsDone`). */
    suspend fun deleteSession(id: String) = fenced(id, generation = true, goneIsDone = true) { identity ->
        call(newRequest("DELETE", "api/sessions", null, true, true, identity.map { it.first to it.second.content }.toTypedArray(), arrayOf(id))) { }
    }

    /** `PATCH /api/sessions/{id}` with [fields] (`title`, `archived`, `pinned`), fenced ([fenced]). */
    private suspend fun editSession(id: String, fields: JsonObjectBuilder.() -> Unit) = fenced(id) { identity ->
        sendUnit("PATCH", "api/sessions", id, body = withProfile {
            fields()
            identity.forEach { (key, value) -> put(key, value) }
        })
    }

    /**
     * Runs a session edit with the identity Hermes 0.23 requires on every one: a fresh `request_id` and
     * `expected_revision`, the row's `runtime_revision` as `GET /api/sessions/{id}` reports it. Without them that
     * server answers 409 `client_upgrade_required`. A `revision_conflict` (another client edited the row in between)
     * is retried once with the new revision. An older server's row has no revision; the edit is then sent bare, as
     * that server expects. [generation]: a delete must also name the row's `runtime_generation`
     * (`expected_generation`), or the server answers 400 `invalid_params`. [goneIsDone]: a 404 on the row read ends
     * the call as a success without sending (a delete of a row another client already deleted, or a retry after a
     * delete whose reply was lost); sent bare, that edit would get the 409 `client_upgrade_required` instead of the
     * server's idempotent `already_absent`.
     */
    private suspend fun fenced(
        id: String,
        generation: Boolean = false,
        goneIsDone: Boolean = false,
        send: suspend (identity: List<Pair<String, JsonPrimitive>>) -> Unit,
    ) {
        repeat(2) { attempt ->
            val row = try {
                call(newRequest("GET", "api/sessions", null, true, true, emptyArray(), arrayOf(id))) { HermesJson.parseToJsonElement(it) as? JsonObject }
            } catch (e: ApiException) {
                if (goneIsDone && e.code == 404) return
                null // the edit itself reports what is wrong (not found, forbidden)
            }
            val revision = (row?.get("runtime_revision") as? JsonPrimitive)?.intOrNull
            val identity = if (revision == null) emptyList()
            else listOfNotNull(
                "request_id" to JsonPrimitive(java.util.UUID.randomUUID().toString()),
                "expected_revision" to JsonPrimitive(revision),
                (row?.get("runtime_generation") as? JsonPrimitive)?.intOrNull?.takeIf { generation }?.let { "expected_generation" to JsonPrimitive(it) },
            )
            try {
                return send(identity)
            } catch (e: ApiException) {
                if (attempt > 0 || e.code != 409 || e.detail != REVISION_CONFLICT) throw e
            }
        }
    }

    /**
     * `GET /api/sessions/search?q=&limit=` (session ids first, then FTS over message text, then titles): the
     * `results` array, rows shaped like [SessionDto] plus a `snippet` with `>>>`/`<<<` around the match. A blank
     * [query] answers no results. [limit] is clamped to the server's `1..100`.
     */
    suspend fun searchSessions(query: String, limit: Int = SEARCH_LIMIT): List<SessionDto> =
        get(
            "api/sessions/search", "results", SessionDto.serializer(),
            "q" to query, "limit" to limit.coerceIn(1, MAX_SESSIONS).toString(),
        ).distinctBy { it.id } // FTS can return several rows of one session; the drawer keys rows by id

    /**
     * Whether stored session [id] is archived (`GET /api/sessions/{id}`). The detail row is the raw database row,
     * where `archived` is `0`/`1`, so it is read as a number or a boolean; a missing flag reads as not archived.
     */
    suspend fun sessionArchived(id: String): Boolean {
        val row = call(newRequest("GET", "api/sessions", null, true, true, emptyArray(), arrayOf(id))) {
            HermesJson.parseToJsonElement(it).jsonObject
        }
        val flag = row["archived"] as? JsonPrimitive ?: return false
        return flag.booleanOrNull ?: ((flag.intOrNull ?: 0) != 0)
    }

    /**
     * The stored results of session [id]'s tool calls, oldest first: `tool_call_id` → the tool message's `content`
     * (`GET /api/sessions/{id}/messages`, the raw stored rows; `session.history` leaves tool results out). Read in
     * pages of [MESSAGES_PAGE] (the server's cap) up to [MESSAGES_MAX_PAGES]; images are not inlined. With
     * `include_compacted=true`: a Hermes 1.0 resume shows the rows an in-place compaction archived, so their tool
     * results must be read too (older servers ignore the key).
     */
    suspend fun toolResults(id: String): List<Pair<String, JsonElement?>> {
        val results = mutableListOf<Pair<String, JsonElement?>>()
        for (page in 0 until MESSAGES_MAX_PAGES) {
            val query: Array<out Pair<String, String?>> = arrayOf(
                "limit" to MESSAGES_PAGE.toString(), "offset" to (page * MESSAGES_PAGE).toString(),
                "order" to "oldest", "inline_images" to "false", "include_compacted" to "true",
            )
            val rows = call(newRequest("GET", "api/sessions", null, true, true, query, arrayOf(id, "messages"))) {
                HermesJson.parseToJsonElement(it).jsonObject["messages"] as? JsonArray ?: JsonArray(emptyList())
            }
            for (row in rows) {
                val o = row as? JsonObject ?: continue
                if ((o["role"] as? JsonPrimitive)?.contentOrNull != "tool") continue
                val callId = (o["tool_call_id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: continue
                results += callId to o["content"]
            }
            if (rows.size < MESSAGES_PAGE) break
        }
        return results
    }

    suspend fun modelOptions(): ModelOptionsDto = get("api/model/options", ModelOptionsDto.serializer())

    suspend fun workspaces(): WorkspacesDto = get("api/chat/workspaces", WorkspacesDto.serializer())

    // ---- cron ----------------------------------------------------------------------------

    /**
     * `GET /api/cron/jobs?profile=<active>`, "default" included: without the key the server lists every profile's
     * jobs (its default is `all`), unlabelled, so the default profile would show other profiles' jobs.
     */
    suspend fun cronJobs(): List<CronJobDto> =
        get("api/cron/jobs", ListSerializer(CronJobDto.serializer()), "profile" to settings().profile, managed = false)

    suspend fun createCronJob(name: String, schedule: String, prompt: String, deliver: String): CronJobDto =
        send(
            "POST", "api/cron/jobs", CronJobDto.serializer(),
            body = buildJsonObject {
                put("name", name)
                put("schedule", schedule)
                put("prompt", prompt)
                put("deliver", deliver)
            },
        )

    suspend fun updateCronJob(id: String, updates: JsonObject) {
        sendUnit("PUT", "api/cron/jobs", id, body = buildJsonObject { put("updates", updates) })
    }

    suspend fun pauseCronJob(id: String) {
        sendUnit("POST", "api/cron/jobs", id, "pause")
    }

    suspend fun resumeCronJob(id: String) {
        sendUnit("POST", "api/cron/jobs", id, "resume")
    }

    /**
     * `POST /api/cron/jobs/{id}/trigger`. Without the session relay (a 1.0 gateway Webapp, an attach-only host) the
     * server runs the whole job before it answers, so this goes on [cronTriggerClient] (no call timeout) and is
     * cancellable: the shared 20 s call timeout would report a failure while the job runs on.
     */
    suspend fun triggerCronJob(id: String) {
        val request = newRequest("POST", "api/cron/jobs", EMPTY_BODY, true, true, emptyArray(), arrayOf(id, "trigger"))
        val response = cronTriggerClient.newCall(request).await()
        // `use` first: a cancellation at the dispatcher hop would otherwise discard the response unclosed.
        response.use { withContext(Dispatchers.IO) { decode(request, it) { } } }
    }

    /** [client] for [triggerCronJob]: no call timeout, and as long a wait between bytes as the desktop client's 24 h. */
    private val cronTriggerClient: OkHttpClient by lazy {
        client.newBuilder().callTimeout(0, TimeUnit.MILLISECONDS).readTimeout(CRON_TRIGGER_TIMEOUT_H, TimeUnit.HOURS).build()
    }

    suspend fun deleteCronJob(id: String) {
        sendUnit("DELETE", "api/cron/jobs", id)
    }

    suspend fun deliveryTargets(): List<DeliveryTargetDto> =
        get("api/cron/delivery-targets", "targets", DeliveryTargetDto.serializer())

    // ---- pairing / skills / toolsets / profiles ------------------------------------------

    suspend fun pairing(): PairingDto = get("api/pairing", PairingDto.serializer())

    suspend fun approvePairing(platform: String, requestId: String) {
        sendUnit(
            "POST", "api/pairing/approve",
            body = withProfile {
                put("platform", platform)
                put("request_id", requestId)
            },
        )
    }

    suspend fun revokePairing(platform: String, userId: String) {
        sendUnit(
            "POST", "api/pairing/revoke",
            body = withProfile {
                put("platform", platform)
                put("user_id", userId)
            },
        )
    }

    suspend fun skills(): List<SkillDto> = get("api/skills", ListSerializer(SkillDto.serializer()))

    suspend fun toggleSkill(name: String, enabled: Boolean) {
        sendUnit(
            "PUT", "api/skills/toggle",
            body = buildJsonObject {
                put("name", name)
                put("enabled", enabled)
            },
        )
    }

    suspend fun toolsets(): List<ToolsetDto> = get("api/tools/toolsets", ListSerializer(ToolsetDto.serializer()))

    /**
     * `PUT /api/tools/toolsets/{name}` `{"enabled": bool}`: the toolset's configuration platform (`cli` for most)
     * gains or loses it, for sessions started afterwards. Unknown name → 400.
     */
    suspend fun toggleToolset(name: String, enabled: Boolean) {
        sendUnit("PUT", "api/tools/toolsets", name, body = buildJsonObject { put("enabled", enabled) })
    }

    suspend fun profiles(): ProfilesDto = get("api/profiles", ProfilesDto.serializer(), managed = false)

    suspend fun activeProfile(): String =
        get("api/profiles/active", JsonObject.serializer(), managed = false).requireString("active", "profiles/active")

    // ---- logs / usage / gateway ----------------------------------------------------------

    suspend fun logs(file: String, lines: Int = 200, level: String? = null): LogsDto =
        get(
            "api/logs", LogsDto.serializer(),
            "file" to file, "lines" to lines.toString(), "level" to level,
        )

    suspend fun usage(days: Int = 30): UsageDto =
        get("api/analytics/usage", UsageDto.serializer(), "days" to days.toString())

    suspend fun gatewayStart() {
        sendUnit("POST", "api/gateway/start")
    }

    suspend fun gatewayStop() {
        sendUnit("POST", "api/gateway/stop")
    }

    suspend fun gatewayRestart() {
        sendUnit("POST", "api/gateway/restart")
    }

    // ---- files ---------------------------------------------------------------------------

    /**
     * `GET /api/files/download?path=` ([path] absolute or `~/…`), streamed: the caller reads
     * [FileDownload.body] and must close the download. The refusals the server gives (404 gone, 400 not a
     * file, 403 sensitive path, 413 over its 100 MB cap) become an [ApiException] with a user-facing message.
     */
    suspend fun download(path: String): FileDownload {
        val request = Request.Builder().url(url("api/files/download", managed = false, arrayOf("path" to path))).build()
        val response = downloadClient.newCall(request).await()
        if (!response.isSuccessful) {
            // await() resumes on the caller's thread (Main for the chat's media actions): read the error body off it.
            val text = response.use { withContext(Dispatchers.IO) { it.body.string() } }
            if (response.code == 401) throw AuthException()
            throw downloadError(response.code, text)
        }
        return FileDownload(
            name = response.header("Content-Disposition")?.let(::dispositionFilename)
                ?: path.trimEnd('/').substringAfterLast('/').ifEmpty { "download" },
            mime = response.body.contentType()?.let { "${it.type}/${it.subtype}" } ?: OCTET_STREAM,
            size = response.body.contentLength().takeIf { it >= 0 },
            body = response.body.source(),
        )
    }

    /**
     * Runs the call off the caller's thread; cancelling the coroutine cancels the call, and a response that lands
     * after cancellation is closed rather than leaked (`withContext` would discard it unclosed).
     */
    private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { cancel() }
        enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: java.io.IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    cont.resume(response) { _, _, _ -> response.close() }
                }
            },
        )
    }

    /**
     * The shared client's 20 s call timeout spans reading the body, which would cut a large file short: downloads
     * get no call timeout, only a read timeout between bytes. Same interceptors (bearer, re-login) and pool.
     */
    private val downloadClient: OkHttpClient by lazy {
        client.newBuilder().callTimeout(0, TimeUnit.MILLISECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    }

    private fun downloadError(code: Int, body: String): ApiException {
        val server = ApiException.fromResponse(code, body)
        val message = when (code) {
            404 -> "File no longer exists on the server"
            400 -> if (server.detail?.contains("not a file", ignoreCase = true) != false) "Not a file" else return server
            403 -> "Server refuses this file"
            413 -> "File too large for the server to send"
            else -> return server
        }
        return ApiException(code, message)
    }

    // ---- images in replies ---------------------------------------------------------------

    /**
     * The bytes of an `http(s)` image a reply shows (`![alt](url)`), at most [IMAGE_MAX_BYTES]. A [url] on the
     * server's own origin ([ImageOrigin.sameOrigin] with [baseUrl]) goes through the authed client, so a
     * server-hosted image gets the bearer (tagged [NoReLogin]: a 401 never triggers a password re-login); any other
     * goes through [plainClient] tagged [NoAuth], so no credential leaves for a third party. The authed fetch follows
     * no redirect ([imageClient]): a same-origin 3xx could otherwise carry the bearer to another host, so it fails
     * like any other non-2xx. Non-2xx (401 included: it is that host's verdict, not a sign-in prompt) →
     * [ApiException]; a body over the cap (by `Content-Length` or as it arrives) → [ImageTooLargeException]; not
     * http(s) → [IllegalArgumentException]; anything else is a (transient) [IOException].
     */
    suspend fun fetchImage(url: String): ByteArray {
        val target = url.toHttpUrlOrNull() ?: throw IllegalArgumentException("Not an http(s) URL")
        val sameOrigin = ImageOrigin.sameOrigin(url, baseUrl())
        val builder = Request.Builder().url(target)
        if (sameOrigin) builder.tag(NoReLogin::class.java, NoReLogin()) else builder.tag(NoAuth::class.java, NoAuth())
        val response = (if (sameOrigin) imageClient else plainClient).newCall(builder.build()).await()
        // `use` first: a cancellation at the dispatcher hop would otherwise discard the response unclosed.
        return response.use {
            withContext(Dispatchers.IO) {
                if (!it.isSuccessful) throw ApiException(it.code, "Image unavailable (${it.code})")
                val body = it.body
                val tooLarge = "Image over ${IMAGE_MAX_BYTES / 1_000_000} MB"
                if (body.contentLength() > IMAGE_MAX_BYTES) throw ImageTooLargeException(tooLarge)
                val source = body.source()
                if (source.request(IMAGE_MAX_BYTES + 1)) throw ImageTooLargeException(tooLarge)
                source.readByteArray()
            }
        }
    }

    /** [client] (bearer, pool) without redirects, for same-origin images ([fetchImage], whose requests skip re-login). */
    private val imageClient: OkHttpClient by lazy {
        client.newBuilder().followRedirects(false).followSslRedirects(false).build()
    }

    /**
     * `GET /api/media?path=` ([path] absolute or `~/…`): an image on the server's disk (what `vision_analyze`
     * looked at) as the `data_url` it answers, `data:image/<type>;base64,…`. Same origin, so the authed client
     * without redirects ([mediaClient]), tagged [NoReLogin]: a 401 is that image's verdict, never a re-login.
     * Non-2xx (403 outside the media roots, 404 gone, 413 over 25 MiB, 415 not an image, 401) → [ApiException]; a body
     * over [MEDIA_MAX_BODY_BYTES] → [ImageTooLargeException]; a 2xx without `data_url` → [ApiException]; anything else
     * is a (transient) [IOException].
     */
    suspend fun fetchMediaDataUrl(path: String): String {
        val request = Request.Builder()
            .url(url("api/media", managed = false, arrayOf("path" to path)))
            .tag(NoReLogin::class.java, NoReLogin())
            .build()
        val response = mediaClient.newCall(request).await()
        // `use` first: a cancellation at the dispatcher hop would otherwise discard the response unclosed.
        return response.use {
            withContext(Dispatchers.IO) {
                if (!it.isSuccessful) throw ApiException(it.code, "Image unavailable (${it.code})")
                val body = it.body
                val tooLarge = "Image over ${MEDIA_MAX_BODY_BYTES / 1_000_000} MB"
                if (body.contentLength() > MEDIA_MAX_BODY_BYTES) throw ImageTooLargeException(tooLarge)
                val source = body.source()
                if (source.request(MEDIA_MAX_BODY_BYTES + 1)) throw ImageTooLargeException(tooLarge)
                val text = source.readUtf8()
                val json = try {
                    HermesJson.parseToJsonElement(text) as? JsonObject
                } catch (e: SerializationException) {
                    null
                }
                json?.requireString("data_url", "Image") ?: throw ApiException(it.code, "Image: unexpected response")
            }
        }
    }

    /** [imageClient] with room for a 25 MiB image (~35 MB as base64): 60 s per call, 30 s between bytes. */
    private val mediaClient: OkHttpClient by lazy {
        imageClient.newBuilder().callTimeout(60, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    }

    // ---- audio ---------------------------------------------------------------------------

    /**
     * `POST /api/audio/transcribe`: one recorded utterance ([mime]: `audio/wav`, or `audio/ogg` for Opus), sent as a
     * base64 `data:` URL labelled with [mime]; Hermes relays it to its
     * configured STT provider (the request carries no language: the server's setting or auto-detection applies),
     * the active profile's (`?profile=`; Hermes 1.0 runs it under that profile's config and keys).
     * 400 (bad payload, provider error, STT not configured) and 413 (over 25 MB) keep the server's `detail` on the
     * [ApiException]. Uses [transcribeClient]: a long utterance on a slow uplink outlasts the shared timeouts.
     */
    suspend fun transcribe(audio: ByteArray, mime: String = "audio/wav"): TranscriptionDto {
        val body = buildJsonObject {
            put("data_url", "data:$mime;base64," + Base64.getEncoder().encodeToString(audio))
            put("mime_type", mime)
        }
        // Cancellable (await): closing the mic or leaving voice mode aborts the upload.
        return audioPost("api/audio/transcribe", body, managed = true, TranscriptionDto.serializer())
    }

    /**
     * `POST /api/audio/speak`: [text] synthesised by the server's configured TTS provider, in its voice and language
     * settings, the active profile's (`?profile=`). 400 (no provider configured, provider error) keeps the server's
     * `detail` on the [ApiException]. Cancellable, and on [transcribeClient]: a long sentence on a slow provider
     * outlasts the shared timeouts.
     */
    suspend fun speak(text: String): SpeechDto {
        val body = buildJsonObject { put("text", text) }
        return audioPost("api/audio/speak", body, managed = true, SpeechDto.serializer())
    }

    /**
     * `GET /api/audio/voice-config`, the speech-to-text and text-to-speech parts only (see [VoiceConfigDto]).
     * Profile-scoped like [transcribe] and [speak]: each profile has its own speech providers, voice and keys.
     */
    suspend fun voiceConfig(): VoiceConfigDto = get("api/audio/voice-config", VoiceConfigDto.serializer())

    /** `GET /api/audio/voice-live/status` (profile-scoped; 404 on a Hermes without the route). */
    suspend fun voiceLiveStatus(): VoiceLiveStatusDto =
        get("api/audio/voice-live/status", VoiceLiveStatusDto.serializer(), managed = true)

    /**
     * `POST /api/audio/voice-live/session`: the WebRTC offer [sdp] (sent byte-exact, trailing CRLF included) and
     * optional seed [history]; answers the vendor's SDP. 400 (blank SDP), 503 (no API key) and 502 (vendor rejected)
     * keep the server's `detail` on the [ApiException]. On [transcribeClient]: the vendor handshake takes seconds.
     */
    suspend fun voiceLiveSession(sdp: String, history: JsonArray?): VoiceLiveSessionDto {
        val body = buildJsonObject {
            put("sdp", sdp)
            if (history != null) put("history", history)
        }
        return audioPost("api/audio/voice-live/session", body, managed = true, VoiceLiveSessionDto.serializer())
    }

    /**
     * An authenticated `POST` of [body] to [path] on [transcribeClient], decoded with [serializer] on IO. Cancellable
     * while the call is in flight; a non-2xx answer is an [ApiException] carrying the server's `detail`.
     */
    private suspend fun <T> audioPost(
        path: String,
        body: JsonObject,
        managed: Boolean,
        serializer: KSerializer<T>,
    ): T {
        val request = newRequest("POST", path, body, true, managed, emptyArray())
        val response = transcribeClient.newCall(request).await()
        return withContext(Dispatchers.IO) {
            response.use { decode(request, it) { text -> HermesJson.decodeFromString(serializer, text) } }
        }
    }

    /** Audio relays ([transcribe], [speak], [voiceLiveSession]): 60 s, longer than the shared client's 20 s call timeout. */
    private val transcribeClient: OkHttpClient by lazy {
        client.newBuilder()
            .callTimeout(TRANSCRIBE_TIMEOUT_S, TimeUnit.SECONDS)
            .readTimeout(TRANSCRIBE_TIMEOUT_S, TimeUnit.SECONDS)
            .writeTimeout(TRANSCRIBE_TIMEOUT_S, TimeUnit.SECONDS)
            .build()
    }

    // ---- plumbing ------------------------------------------------------------------------

    private suspend fun <T> get(
        path: String,
        serializer: KSerializer<T>,
        vararg query: Pair<String, String?>,
        managed: Boolean = true,
        auth: Boolean = true,
    ): T = call(newRequest("GET", path, null, auth, managed, query)) { HermesJson.decodeFromString(serializer, it) }

    /** GET of a wrapper object like `{"sessions":[…]}`; returns the array under [key] decoded with [element]. */
    private suspend fun <T> get(
        path: String,
        key: String,
        element: KSerializer<T>,
        vararg query: Pair<String, String?>,
    ): List<T> = call(newRequest("GET", path, null, true, true, query)) { text ->
        val array = HermesJson.parseToJsonElement(text).jsonObject[key]?.jsonArray.orEmpty()
        array.map { HermesJson.decodeFromJsonElement(element, it) }
    }

    private suspend fun <T> send(
        method: String,
        path: String,
        serializer: KSerializer<T>,
        body: JsonObject = EMPTY_BODY,
        managed: Boolean = true,
    ): T = call(newRequest(method, path, body, true, managed, emptyArray())) { HermesJson.decodeFromString(serializer, it) }

    /** Mutation whose response body is ignored. Extra [segments] are appended (and percent-encoded) to [path]. */
    private suspend fun sendUnit(method: String, path: String, vararg segments: String, body: JsonObject? = null) {
        val effectiveBody = if (method == "DELETE") body else body ?: EMPTY_BODY
        call(newRequest(method, path, effectiveBody, true, true, emptyArray(), segments)) { }
    }

    // ---- phone access: the Hermes Mobile plugin's device routes (docs/protocol/README.md, v0.17.0) ----

    /** `GET …/setup`: the plugin's protocol and state. A Hermes without the plugin answers 404 ([ApiException]). */
    suspend fun deviceSetup(): JsonObject = call(deviceRequest("GET", null, null)) { HermesJson.parseToJsonElement(it).jsonObject }

    /** `PUT …/devices/{id}`: saves this phone's grants and scope for the profile ([registration], with its token). */
    suspend fun registerDevice(deviceId: String, registration: JsonObject) {
        call(deviceRequest("PUT", registration, null, "devices", deviceId)) { }
    }

    /** `POST …/devices/{id}/pending`: claims up to four waiting requests, each under a new 35 s lease. */
    suspend fun claimDeviceRequests(deviceId: String, token: String): List<JsonObject> =
        call(deviceRequest("POST", EMPTY_BODY, token, "devices", deviceId, "pending")) { text ->
            HermesJson.parseToJsonElement(text).jsonObject["requests"]?.jsonArray.orEmpty().mapNotNull { it as? JsonObject }
        }

    /** `POST …/devices/{id}/results/{request}`: answers a claimed request under its [lease]. A repeat is a no-op. */
    suspend fun completeDeviceRequest(deviceId: String, token: String, requestId: String, lease: String, result: JsonObject) {
        val body = buildJsonObject {
            put("lease", lease)
            put("result", result)
        }
        call(deviceRequest("POST", body, token, "devices", deviceId, "results", requestId)) { }
    }

    private fun deviceRequest(method: String, body: JsonObject?, token: String?, vararg segments: String): Request {
        val path = if (segments.isEmpty()) "$DEVICE_PLUGIN/setup" else DEVICE_PLUGIN
        val builder = Request.Builder().url(url(path, managed = true, segments = segments))
        builder.method(method, body?.let { HermesJson.encodeToString(JsonObject.serializer(), it).toRequestBody(JSON) })
        token?.let { builder.header("X-Hermes-Mobile-Device-Token", it) }
        return builder.build()
    }

    private suspend fun <T> call(request: Request, decode: (String) -> T): T =
        withContext(Dispatchers.IO) { client.newCall(request).execute().use { decode(request, it, decode) } }

    /** [response]'s body decoded with [decode]: 401 → [AuthException], other non-2xx → [ApiException]. */
    private fun <T> decode(request: Request, response: Response, decode: (String) -> T): T {
        val text = response.body.string()
        if (response.code == 401) throw AuthException()
        if (!response.isSuccessful) throw ApiException.fromResponse(response.code, text)
        return try {
            decode(text)
        } catch (e: SerializationException) {
            throw ApiException(response.code, "Unexpected response from ${request.url.encodedPath}: ${e.message}")
        }
    }

    private fun newRequest(
        method: String,
        path: String,
        body: JsonObject?,
        auth: Boolean,
        managed: Boolean,
        query: Array<out Pair<String, String?>>,
        segments: Array<out String> = emptyArray(),
    ): Request {
        val builder = Request.Builder().url(url(path, managed, query, segments))
        builder.method(method, body?.let { HermesJson.encodeToString(JsonObject.serializer(), it).toRequestBody(JSON) })
        if (!auth) builder.tag(NoAuth::class.java, NoAuth())
        return builder.build()
    }

    private fun url(
        path: String,
        managed: Boolean,
        query: Array<out Pair<String, String?>> = emptyArray(),
        segments: Array<out String> = emptyArray(),
    ): HttpUrl {
        val builder = baseUrl().toHttpUrl().newBuilder().addPathSegments(path)
        segments.forEach { builder.addPathSegment(it) }
        query.forEach { (k, v) -> if (v != null) builder.addQueryParameter(k, v) }
        val profile = settings().profile
        if (managed && profile != DEFAULT_PROFILE) builder.addQueryParameter("profile", profile)
        return builder.build()
    }

    /**
     * A JSON body plus `"profile"` when the active profile is not "default": PATCH /api/sessions/{id} and the
     * pairing mutations read the profile from the body only (the `?profile=` query is ignored there).
     */
    private fun withProfile(block: JsonObjectBuilder.() -> Unit): JsonObject =
        buildJsonObject {
            block()
            val profile = settings().profile
            if (profile != DEFAULT_PROFILE) put("profile", profile)
        }

    /**
     * The string at [key] of a 2xx reply; a missing, null or non-string value is an [ApiException] (code 200,
     * "[what]: [key] missing in response"), never an NPE.
     */
    private fun JsonObject.requireString(key: String, what: String): String =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw ApiException(200, "$what: $key missing in response")

    /**
     * Behind HTTPS the dashboard prefixes its cookies (`__Host-hermes_session_at`, see Hermes
     * `dashboard_auth/cookies.py`), so the name is matched with and without the RFC 6265bis prefixes.
     */
    private fun parseSessionCookie(header: String): String? {
        val pair = header.substringBefore(';').trim()
        val name = pair.substringBefore('=')
        if (!pair.contains('=') || COOKIE_PREFIXES.none { name == it + SESSION_COOKIE }) return null
        // RFC 6265 allows the value in double quotes (`name="v"`); the quotes are not part of it.
        val raw = pair.substringAfter('=').trim()
        val value = if (raw.length >= 2 && raw.startsWith('"') && raw.endsWith('"')) raw.substring(1, raw.length - 1) else raw
        return value.takeIf { it.isNotEmpty() }
    }

    /**
     * The sign-in of a Hermes 1.0 gateway's Webapp address (a backend moved with `hermes gateway migrate
     * --backends`). Its cookies carry the gateway's id (`hermes_session_at_<id>`, `hermes_webapp_signin_<id>`), and
     * it takes a bearer token only from its own native sign-in, never one made from a cookie: the session cookie is
     * valid there only together with the sign-in cookie. So the credential is the cookies as sent, kept as one
     * `Cookie` header value behind [AuthInterceptor.COOKIE_CREDENTIAL]. Null when no such session cookie was set.
     */
    private fun gatewayCookies(headers: List<String>): String? {
        val pairs = headers.mapNotNull { header ->
            val pair = header.substringBefore(';').trim()
            val name = COOKIE_PREFIXES.fold(pair.substringBefore('=')) { n, prefix -> if (prefix.isNotEmpty()) n.removePrefix(prefix) else n }
            pair.takeIf { '=' in it && GATEWAY_COOKIE.matches(name) && it.substringAfter('=').isNotEmpty() }
        }
        if (pairs.none { it.substringBefore('=').contains(SESSION_COOKIE + "_") }) return null
        return AuthInterceptor.COOKIE_CREDENTIAL + pairs.joinToString("; ")
    }

    companion object {
        /** A gateway-scoped sign-in cookie: `hermes_session_at_<id>`, `hermes_webapp_signin_<id>` and the like. */
        private val GATEWAY_COOKIE = Regex("hermes_[a-z_]+_[0-9a-f]{6,64}")

        /** [fetchImage] reads at most this much; a bigger image is a failure. */
        internal const val IMAGE_MAX_BYTES = 8_000_000L

        /** The server sends at most 25 MiB of image ([MEDIA_MAX_IMAGE_BYTES]); base64 in JSON is about 4/3 of that. */
        internal const val MEDIA_MAX_BODY_BYTES = 35_000_000L

        /** `/api/media`'s own cap on the file (413 above it); a decoded `data:` image over it is a failure too. */
        const val MEDIA_MAX_IMAGE_BYTES = 25L * 1024 * 1024

        private const val SESSION_COOKIE = "hermes_session_at"
        private const val DEVICE_PLUGIN = "api/plugins/hermes-mobile-app-connector"
        private val DISPOSITION_PARAM = Regex(""";\s*([^=;\s]+)\s*=\s*(\"((?:[^\"\\]|\\.)*)\"|[^;]*)""")
        private val QUOTED_PAIR = Regex("""\\(.)""")
        private val COOKIE_PREFIXES = listOf("", "__Host-", "__Secure-")
        /** `detail` of the 409 a session edit gets when its `expected_revision` is no longer the row's. */
        private const val REVISION_CONFLICT = "revision_conflict"
        private const val DEFAULT_PROFILE = "default"
        /** `le=100` on the server's `limit` query. */
        private const val MAX_SESSIONS = 100
        private const val SEARCH_LIMIT = 20

        /** `/api/sessions/{id}/messages` answers at most this many rows a page. */
        private const val MESSAGES_PAGE = 500
        private const val MESSAGES_MAX_PAGES = 10
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private val EMPTY_BODY = JsonObject(emptyMap())
        private const val OCTET_STREAM = "application/octet-stream"
        /** Upload plus server-side recognition of up to 30 s of audio. */
        private const val TRANSCRIBE_TIMEOUT_S = 60L
        /** A cron "Run now" answers when the job ends; the reference desktop client allows it a day. */
        private const val CRON_TRIGGER_TIMEOUT_H = 24L
        /** [logout] is a courtesy to the server: sign-out waits no longer than this for it, offline included. */
        internal const val LOGOUT_TIMEOUT_MS = 3_000L

        /**
         * The `Cookie` header [logout] sends for [credential]. Webapp cookies ([AuthInterceptor.COOKIE_CREDENTIAL])
         * go as stored. A bearer is the value of the session cookie it was read from at sign-in; over https the
         * server reads that cookie only under its `__Host-` name (Hermes `cookies._read_with_fallback`), over http
         * under any, so the bare name.
         */
        internal fun logoutCookie(origin: HttpUrl, credential: String): String =
            if (credential.startsWith(AuthInterceptor.COOKIE_CREDENTIAL)) credential.removePrefix(AuthInterceptor.COOKIE_CREDENTIAL)
            else (if (origin.isHttps) "__Host-" else "") + "$SESSION_COOKIE=$credential"

        /**
         * The filename of a `Content-Disposition` header: RFC 5987 `filename*=UTF-8''…` wins over `filename="…"`
         * (Starlette sends the former for non-ASCII names). Any directory part is dropped; null when absent.
         */
        private fun dispositionFilename(header: String): String? {
            // Quote-aware: a quoted value may hold `;` and `\"` (RFC 6266 quoted-string).
            val params = DISPOSITION_PARAM.findAll(header).associate { m ->
                val quoted = m.groups[3]?.value
                m.groupValues[1].lowercase() to (quoted?.replace(QUOTED_PAIR, "$1") ?: m.groupValues[2].trim())
            }
            val extended = params["filename*"]?.let { v ->
                val charset = v.substringBefore('\'', "").ifEmpty { "UTF-8" }
                runCatching { URLDecoder.decode(v.substringAfterLast('\'').replace("+", "%2B"), charset) }.getOrNull()
            }
            val plain = params["filename"]
            return (extended ?: plain)?.substringAfterLast('/')?.substringAfterLast('\\')?.takeIf { it.isNotBlank() }
        }
    }
}

/**
 * A file streaming in from `/api/files/download`: [name] from `Content-Disposition`, [mime] without parameters,
 * [size] from `Content-Length` when given. [body] is the open response body; closing the download releases the
 * connection.
 */
class FileDownload(val name: String, val mime: String, val size: Long?, val body: BufferedSource) : Closeable {
    override fun close() = body.close()
}
