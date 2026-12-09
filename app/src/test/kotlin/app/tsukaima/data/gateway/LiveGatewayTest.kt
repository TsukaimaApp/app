package app.tsukaima.data.gateway

import app.tsukaima.data.api.HermesJson
import app.tsukaima.domain.chat.AgentStatus
import app.tsukaima.domain.chat.ChatItem
import app.tsukaima.domain.chat.ChatReducer
import app.tsukaima.domain.chat.ChatState
import app.tsukaima.domain.chat.turnLive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * The app's own socket client and session calls against a running TEST Hermes, with whichever chat wire it speaks
 * (0.23's, or 1.0's gateway wire through [CanonicalWire]). Skipped unless `HERMES_TEST_URL`, `HERMES_TEST_USER` and
 * `HERMES_TEST_PASSWORD` are set (`.local/hermes-test-creds.env`); `scripts/e2e-live.sh` runs it. Never point it at
 * a Hermes someone uses: it creates chats, runs a `sleep` in the terminal tool and deletes the chats again.
 */
class LiveGatewayTest {
    private val url = System.getenv("HERMES_TEST_URL")?.trimEnd('/')
    private val http = OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).build()
    private val json = "application/json".toMediaType()

    private fun post(path: String, body: String, auth: Pair<String, String>? = null): Pair<JsonObject, List<String>> {
        val request = Request.Builder().url("$url$path").post(body.toRequestBody(json))
            .apply { auth?.let { header(it.first, it.second) } }.build()
        http.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "$path: HTTP ${response.code}" }
            return HermesJson.parseToJsonElement(response.body.string()).jsonObject to response.headers("Set-Cookie")
        }
    }

    /** The header that carries the sign-in: a bearer, or the cookies themselves at a gateway's Webapp address. */
    private fun login(): Pair<String, String> {
        val body = """{"provider":"basic","username":"${System.getenv("HERMES_TEST_USER")}","password":"${System.getenv("HERMES_TEST_PASSWORD")}"}"""
        val cookies = post("/auth/password-login", body).second.map { it.substringBefore(';') }
        cookies.firstOrNull { it.startsWith("hermes_session_at=") }?.let { return "Authorization" to "Bearer " + it.substringAfter('=') }
        return "Cookie" to cookies.filter { it.startsWith("hermes_") }.joinToString("; ")
    }

    @Test
    fun theAppsChatCallsWorkOnTheRunningHermes() = runBlocking {
        assumeTrue("HERMES_TEST_URL is not set", url != null)
        val host = Request.Builder().url(url!!).build().url.host
        check(host != "hermes") { "refusing to run against the real instance" }
        val token = login()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val wire = CanonicalWire("0.0.0-test")
        val client = GatewayClient(
            client = http, baseUrl = { url }, scope = scope, cleartextAllowed = { true },
            ticket = { post("/api/auth/ws-ticket", "{}", token).first["ticket"]!!.jsonPrimitive.content },
            wire = wire,
        )
        val session = GatewaySession(client)
        val frames = CopyOnWriteArrayList<Frame>()
        var chat = ChatState()
        val lock = Any()
        fun apply(frame: Frame) = synchronized(lock) {
            frames += frame
            if ((frame as? Frame.Event)?.sessionId.orEmpty().let { it.isEmpty() || it == chat.liveSessionId } || frame is Frame.ServerRequest) {
                chat = ChatReducer.reduce(chat, frame) { "…" }
            }
        }
        scope.launch { client.events.collect(::apply) }
        scope.launch { client.serverRequests.collect(::apply) }
        suspend fun until(what: String, seconds: Long = 120, test: () -> Boolean) =
            try {
                withTimeout(seconds * 1000) { while (!synchronized(lock) { test() }) delay(100) }
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                throw AssertionError("timed out waiting for: $what; status=${chat.status}; rows=${chat.items.map { (it as? ChatItem.AssistantMessage)?.text ?: (it as? ChatItem.UserMessage)?.let { u -> "U:" + u.text.take(20) + (if (u.queued) "(queued)" else "") } ?: it::class.simpleName }}; last=${frames.takeLast(14).map { (it as? Frame.Event)?.let { e -> e.type + ":" + e.payload.toString().take(90) } ?: it }}")
            }
        fun send(text: String, id: String) = synchronized(lock) { chat = ChatReducer.onSubmitted(chat, text, id, flair = { "…" }) }
        fun replies() = chat.items.filterIsInstance<ChatItem.AssistantMessage>().map { it.text.trim() }
        val created = mutableListOf<String>()
        try {
            client.connect()
            withTimeout(30_000) { client.state.first { it == ConnectionState.Connected } }

            // A new chat, one plain turn.
            val made = session.create(null, null)
            created += made.storedSessionId ?: made.sessionId
            val live = made.sessionId
            synchronized(lock) { chat = chat.copy(liveSessionId = live) }
            send("Reply with exactly: one", "l1")
            session.submit(live, "Reply with exactly: one")
            until("the first reply") { "one" in replies() && chat.status == AgentStatus.Idle }

            // Session edits.
            session.setTitle(live, "tsukaima live test ${System.currentTimeMillis()}")
            val options = session.modelOptions(live)
            val switched = session.switchModel(live, options.model!!, options.provider!!)
            assertEquals(options.model, switched.value)
            // The assistant model as a typed name: no provider goes with it.
            val typed = session.switchModel(live, options.model!!, null)
            assertEquals(options.model, typed.value)
            session.setReasoning(live, "low")
            session.setCwd(live, "/tmp")

            // Edit and resend the last message: everything from that row on goes.
            send("draft", "l1b")
            session.submit(live, "Reply with exactly: draft")
            until("the reply to be edited away") { "draft" in replies() && !chat.status.turnLive }
            val lastUser = session.history(live).last { it.role == "user" && it.rowId != null }
            send("three", "l4")
            session.submit(live, "Reply with exactly: three", truncateBeforeRowId = lastUser.rowId)
            until("the reply to the edited message") { "three" in replies() && !chat.status.turnLive }
            assertTrue(session.history(live).none { it.text == "Reply with exactly: draft" })

            // A clarify prompt, answered from the card the chat shows.
            send("ask", "l2")
            session.submit(live, "Use the clarify tool to ask me one question: 'Tea or coffee?' with the choices tea and coffee. Then reply with exactly the word I chose.")
            until("the clarify card") { chat.items.any { it is ChatItem.Clarify } }
            val card = frames.filterIsInstance<Frame.ServerRequest>().last { it.method == "clarify" }
            val qid = (card.params["questions"] as kotlinx.serialization.json.JsonArray).first().jsonObject["qid"]!!.jsonPrimitive.content
            assertTrue(session.respondClarify(card.id, mapOf(qid to "tea")))
            until("the reply after the answer") { chat.status == AgentStatus.Idle && replies().lastOrNull()?.contains("tea", ignoreCase = true) == true }

            // A running turn: steer it, queue a message behind it, stop it.
            send("sleep", "l3")
            session.submit(live, "Use the terminal tool to run: sleep 25 . Then reply: slept")
            until("the tool call") { chat.items.any { it is ChatItem.ToolCall && it.name == "terminal" && it.args.toString().contains("sleep") } }
            assertEquals("queued", session.steer(live, "also say: steered"))
            assertEquals("queued", session.submit(live, "Reply with exactly: two", queued = true).status)
            assertEquals("interrupted", session.interrupt(live))
            if (session.stopKeepsQueue) {
                // Hermes 1.0's gateway: Stop ends the turn, and the queued message runs next.
                until("the queued turn's reply") { replies().any { "two" in it } && !chat.status.turnLive }
            } else {
                // 0.23: Stop also drops what was queued behind the turn.
                until("the stopped turn's end") { !chat.status.turnLive }
                delay(6_000)
                assertTrue("the queued message ran after Stop: ${replies()}", replies().none { "two" in it })
            }

            // Open the chat again, as after a reconnect: stored rows, in display form.
            val resumed = session.resume(made.storedSessionId ?: live)
            assertEquals(live, resumed.sessionId)
            assertTrue(resumed.messages.any { it.role == "user" && it.text == "Reply with exactly: one" && it.rowId != null })
            assertTrue(resumed.messages.any { it.role == "tool" && it.name == "terminal" })
            val history = session.history(live)
            val firstReply = history.first { it.role == "assistant" && it.text.trim() == "one" }

            // Branch after the first reply.
            val child = session.branch(live, 2, firstReply.rowId)
            created += child.storedSessionId
            assertEquals("one", child.messages.last().text.trim())
            session.close(child.sessionId)

            // An image rides with the next message and reaches the stored turn.
            val png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="
            val removed = session.attachImage(live, png, "removed.png")
            session.detachImage(live, removed.path)
            val image = session.attachImage(live, png, "kept.png")
            assertTrue(image.attached)
            send("image", "l5")
            session.submit(live, "Reply with exactly: four")
            until("the reply to the message with an image") { "four" in replies() && !chat.status.turnLive }
            val stored = http.newCall(Request.Builder().url("$url/api/sessions/${made.storedSessionId ?: live}/messages?limit=100").header(token.first, token.second).build())
                .execute().use { it.body.string() }
            val name = image.path.substringAfterLast('/')
            assertTrue("the sent image is in the stored turn", name in stored)
            assertTrue("the removed image is not", removed.path.substringAfterLast('/') !in stored)

            // Compact, then leave.
            val compacted = session.compress(live)
            assertTrue("compress result: $compacted", compacted["summary"] != null || compacted["status"] != null || compacted["compressed"] != null)
            session.processList(live)
            session.commandsCatalog(live)
            session.close(live)
            println("LIVE gateway wire=${if (wire.active) "hermes-gateway-v1" else "0.23"} session=$live")
            println("LIVE rows: " + chat.items.joinToString(" | ") { item ->
                when (item) {
                    is ChatItem.UserMessage -> "user:${item.text.take(24)}"
                    is ChatItem.AssistantMessage -> "reply:${item.text.trim().take(24)}"
                    is ChatItem.ToolCall -> "tool:${item.name}/${item.status}"
                    else -> item::class.simpleName.orEmpty()
                }
            })
            println("LIVE events: " + frames.filterIsInstance<Frame.Event>().groupingBy { it.type }.eachCount())
        } finally {
            // The old wire deletes a stored session only once no live one holds it.
            chat.liveSessionId?.let { runCatching { session.interrupt(it) }; runCatching { session.close(it) } }
            for (id in created) runCatching { session.delete(id) }.onFailure { runCatching { session.resume(id); session.delete(id) } }
            client.disconnect()
            scope.cancel()
        }
    }
}
