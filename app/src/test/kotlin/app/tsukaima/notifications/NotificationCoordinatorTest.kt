package app.tsukaima.notifications

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import app.tsukaima.data.RecentIds
import app.tsukaima.data.api.CronJobDto
import app.tsukaima.data.gateway.Frame
import app.tsukaima.data.prefs.NotificationPrefs
import app.tsukaima.domain.chat.AgentStatus
import app.tsukaima.notifications.NotificationCommand.Cancel
import app.tsukaima.notifications.NotificationCommand.Post
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

class NotificationCoordinatorTest {
    private val answered: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val c = NotificationCoordinator(answered)

    private fun approval(id: String, requestId: String = "r-$id") = Frame.ServerRequest(
        id, "approval",
        buildJsonObject {
            put("session_id", "live-1")
            put("request_id", requestId)
            put("command", "ls")
        },
    )

    private fun event(type: String, session: String = "live-1", payload: JsonObject = JsonObject(emptyMap())) =
        Frame.Event(type, session, null, payload)

    @Test
    fun resetForgetsTheOldSignIn() {
        assertNotNull(c.onServerRequest(approval("srq-2"), foreground = false))
        assertNull(c.onServerRequest(approval("srq-2"), foreground = false))
        c.reset()
        // The replay of the next sign-in may legitimately carry the same id again.
        assertNotNull(c.onServerRequest(approval("srq-2"), foreground = false))
    }

    @Test
    fun alreadyAnsweredRequestNotNotified() {
        answered += "srq-1"
        assertNull(c.onServerRequest(approval("srq-1"), foreground = false))
        // A fresh one is notified once; the replay of the same id is not.
        assertNotNull(c.onServerRequest(approval("srq-2"), foreground = false))
        assertNull(c.onServerRequest(approval("srq-2"), foreground = false))
        // Other server requests are never notified.
        assertNull(c.onServerRequest(Frame.ServerRequest("srq-3", "preview.read", JsonObject(emptyMap())), foreground = false))
        // Vault code / save-login prompts are notified like the other masked prompts.
        assertNotNull(c.onServerRequest(Frame.ServerRequest("srq-4", "vault.code", JsonObject(emptyMap())), foreground = false))
    }

    @Test
    fun foregroundSuppressesApprovalNotifications() {
        assertNull(c.onServerRequest(approval("srq-1"), foreground = true, visibleSession = "live-1"))
        val pairing = listOf(
            buildJsonObject {
                put("platform", "telegram")
                put("request_id", "p-1")
                put("user_name", "alice")
            },
        )
        assertTrue(c.onPairing(pairing, foreground = true).isEmpty())
        // Task-done only for turns that finish while backgrounded.
        assertTrue(c.onEvent(event("message.complete"), foreground = true).isEmpty())
        // Gateway alerts track the transition but stay quiet in the foreground.
        assertNull(c.onGatewayStatus(AgentStatus.Stopped, foreground = true))

        assertNotNull(c.onServerRequest(approval("srq-4"), foreground = false))
        assertEquals(1, c.onPairing(pairing, foreground = false).filterIsInstance<Post>().size)
    }

    @Test
    fun notifiedIdsAreBoundedLru() {
        val ids = RecentIds(capacity = 3)
        assertTrue(ids.add("a"))
        assertFalse(ids.add("a"))
        assertTrue(ids.add("b"))
        assertTrue(ids.add("c"))
        assertTrue(ids.add("d")) // evicts "a"
        assertTrue(ids.add("a"))
        assertFalse(ids.add("d"))
        assertEquals(3, ids.size)
        assertEquals(64, RecentIds().capacity)
    }

    @Test
    fun gatewayNotificationOnlyOnTransition() {
        assertNull(c.onGatewayStatus(null, foreground = false))
        val first = c.onGatewayStatus(AgentStatus.Offline, foreground = false)
        assertTrue(first is Post)
        assertEquals("Can’t reach Hermes", (first as Post).spec.title)
        assertNull(c.onGatewayStatus(AgentStatus.Offline, foreground = false)) // never repeatedly
        assertNull(c.onGatewayStatus(AgentStatus.Offline, foreground = false))
        assertTrue(c.onGatewayStatus(AgentStatus.Stopped, foreground = false) is Post)
        assertEquals(Cancel(ApprovalNotifier.GATEWAY_ID), c.onGatewayStatus(null, foreground = false))
        assertNull(c.onGatewayStatus(null, foreground = false))
        assertTrue(c.onGatewayStatus(AgentStatus.Stopped, foreground = false) is Post)
    }

    @Test
    fun cronFailureDetectedOnStatusChange() {
        fun job(id: String, status: String?, run: String? = "t1") =
            CronJobDto(id = id, name = "job $id", lastStatus = status, lastRunAt = run)

        // First poll seeds: existing failures are old news.
        assertTrue(c.onCronJobs(listOf(job("a", "ok"), job("b", "error"))).isEmpty())
        assertTrue(c.onCronJobs(listOf(job("a", "ok"), job("b", "error"))).isEmpty())
        val failed = c.onCronJobs(listOf(job("a", "FAILED", "t2"), job("b", "error")))
        assertEquals(listOf(ApprovalNotifier.cronId("a")), failed.map { it.id })
        assertTrue(failed.single().text.contains("job a"))
        // Unchanged failure: no repeat. Recovery then failure again: notified.
        assertTrue(c.onCronJobs(listOf(job("a", "FAILED", "t2"), job("b", "error"))).isEmpty())
        assertTrue(c.onCronJobs(listOf(job("a", "ok", "t3"), job("b", "error"))).isEmpty())
        assertEquals(1, c.onCronJobs(listOf(job("a", "Failure", "t4"), job("b", "error"))).size)
        // Reset (next background session) re-seeds.
        c.resetCron()
        assertTrue(c.onCronJobs(listOf(job("c", "error"))).isEmpty())
    }

    @Test
    fun cancelsWhenRequestCancelledOrApprovalWithdrawn() {
        c.onServerRequest(approval("srq-1", requestId = "r-a"), foreground = false)
        c.onServerRequest(approval("srq-2", requestId = "r-b"), foreground = false)
        assertEquals(
            listOf(Cancel("srq-1".hashCode())),
            c.onEvent(event("request.cancel", payload = buildJsonObject { put("id", "srq-1") }), foreground = false),
        )
        val withdrawn = event(
            "approval.cancelled",
            payload = JsonObject(mapOf("request_ids" to JsonArray(listOf(JsonPrimitive("r-b"))))),
        )
        assertEquals(listOf(Cancel("srq-2".hashCode())), c.onEvent(withdrawn, foreground = false))
        assertEquals(Cancel("srq-9".hashCode()), c.onAnswered("srq-9"))
    }

    @Test
    fun taskDoneUsesTitleFromSessionTitleEvent() {
        c.onEvent(event("session.title", payload = buildJsonObject {
            put("session_id", "stored-1")
            put("title", "Deploy blog")
        }), foreground = true)
        val out = c.onEvent(event("message.complete"), foreground = false)
        assertEquals("Deploy blog", (out.single() as Post).spec.title)
    }

    @Test
    fun taskDoneUsesTitleFromSessionInfoAndSessionUpdatedOnHermes10() {
        // Hermes 1.0 sends no session.title: the auto-title rides session.info.
        c.onEvent(event("session.info", payload = buildJsonObject {
            put("title", "Deploy blog")
            put("revision", 3)
        }), foreground = true)
        assertEquals("Deploy blog", (c.onEvent(event("message.complete"), foreground = false).single() as Post).spec.title)
        // A blank title and a receipt naming another session keep the known one.
        c.onEvent(event("session.info", payload = buildJsonObject { put("title", "") }), foreground = true)
        c.onEvent(event("session.updated", payload = buildJsonObject {
            put("session_id", "live-9")
            put("title", "Other chat")
        }), foreground = true)
        assertEquals("Deploy blog", (c.onEvent(event("message.complete"), foreground = false).single() as Post).spec.title)
        // A rename arrives as session.updated.
        c.onEvent(event("session.updated", payload = buildJsonObject {
            put("session_id", "live-1")
            put("title", "Ship blog")
        }), foreground = true)
        assertEquals("Ship blog", (c.onEvent(event("message.complete"), foreground = false).single() as Post).spec.title)
    }

    @Test
    fun errorCompletionNotifiesCouldNotFinishWithTheReason() {
        c.onEvent(event("session.title", payload = buildJsonObject {
            put("session_id", "stored-1")
            put("title", "Deploy blog")
        }), foreground = true)
        val failed = buildJsonObject {
            put("text", "Half a reply")
            put("status", "error")
            put("error", "Provider returned 500\nDetails: upstream")
        }
        val spec = (c.onEvent(event("message.complete", payload = failed), foreground = false).single() as Post).spec
        assertEquals("Deploy blog", spec.title)
        assertEquals("Hermes couldn't finish: Provider returned 500", spec.text)
        // The done notification's channel and id: the session's next one replaces it.
        assertEquals(Channels.AGENT, spec.channel)
        assertEquals(ApprovalNotifier.taskId("live-1"), spec.id)
        assertEquals("Hermes finished the task", (c.onEvent(event("message.complete"), foreground = false).single() as Post).spec.text)
    }

    @Test
    fun failedTurnReasonFallsBackToTheHermes10CodeAndIsOptional() {
        val coded = buildJsonObject {
            put("status", "error")
            put("error_surface", buildJsonObject { put("code", "context_overflow") })
        }
        val spec = (c.onEvent(event("message.complete", payload = coded), foreground = false).single() as Post).spec
        assertEquals("Hermes couldn't finish", spec.title)
        assertEquals("Hermes couldn't finish: context overflow", spec.text)
        val bare = buildJsonObject { put("status", "error") }
        assertEquals("Hermes couldn't finish", (c.onEvent(event("message.complete", payload = bare), foreground = false).single() as Post).spec.text)
        // A long reason is cut.
        val long = buildJsonObject {
            put("status", "error")
            put("error", "x".repeat(500))
        }
        val text = (c.onEvent(event("message.complete", payload = long), foreground = false).single() as Post).spec.text
        assertTrue(text, text.length < 160 && text.endsWith("…"))
    }

    @Test
    fun errorEventOfASessionNotifiesCouldNotFinishInTheBackgroundOnly() {
        val boom = buildJsonObject { put("message", "boom") }
        listOf("error", "turn.error").forEach { type ->
            assertTrue(c.onEvent(event(type, payload = boom), foreground = true).isEmpty())
            val spec = (c.onEvent(event(type, payload = boom), foreground = false).single() as Post).spec
            assertEquals("Hermes couldn't finish: boom", spec.text)
            assertEquals(ApprovalNotifier.taskId("live-1"), spec.id)
            // A gateway-wide error belongs to no chat.
            assertTrue(c.onEvent(event(type, session = "", payload = boom), foreground = false).isEmpty())
        }
        val failed = buildJsonObject {
            put("status", "error")
            put("error", "boom")
        }
        assertTrue(c.onEvent(event("message.complete", payload = failed), foreground = true).isEmpty())
    }

    @Test
    fun approvalNotificationOpensTheSessionThatAsked() {
        val bound = NotificationCoordinator(answered, storedFor = { if (it == "live-1") "stored-1" else null })
        assertEquals("stored-1", bound.onServerRequest(approval("srq-1"), foreground = false)!!.sessionId)
        // Unknown to the chat binding: learned from the session's own title event (payload names the stored id).
        val learned = NotificationCoordinator(answered)
        learned.onEvent(event("session.title", payload = buildJsonObject {
            put("session_id", "stored-9")
            put("title", "t")
        }), foreground = true)
        assertEquals("stored-9", learned.onServerRequest(approval("srq-2"), foreground = false)!!.sessionId)
        assertNull(NotificationCoordinator(answered).onServerRequest(approval("srq-3"), foreground = false)!!.sessionId)
    }

    @Test
    fun foregroundApprovalForOtherSessionIsNotified() {
        // In the foreground, only the approval for the chat on screen is left to that chat.
        assertNull(c.onServerRequest(approval("srq-1"), foreground = true, visibleSession = "live-1"))
        assertNotNull(c.onServerRequest(approval("srq-2"), foreground = true, visibleSession = "live-other"))
        assertNotNull(c.onServerRequest(approval("srq-3"), foreground = true, visibleSession = null))
    }

    @Test
    fun pairingNotifiedOnceAndCancelledWhenGone() {
        val p1 = buildJsonObject {
            put("platform", "telegram")
            put("request_id", "p-1")
            put("user_name", "alice")
        }
        assertEquals(1, c.onPairing(listOf(p1), foreground = false).size)
        assertTrue(c.onPairing(listOf(p1), foreground = false).isEmpty())
        assertEquals(
            listOf(Cancel(ApprovalNotifier.pairingId("telegram", "p-1"))),
            c.onPairing(emptyList(), foreground = false),
        )
    }

    @Test
    fun connectionEndedCancelsPostedApprovalsAndAllowsRenotify() {
        assertNotNull(c.onServerRequest(approval("srq-1"), foreground = false))
        assertEquals(listOf(Cancel("srq-1".hashCode())), c.onConnectionEnded())
        assertTrue(c.onConnectionEnded().isEmpty())
        assertEquals(listOf("srq-1".hashCode()), c.onBackground(listOf(approval("srq-1"))).map { it.id })
        assertNotNull(c.approvalSpec("srq-1"))
    }

    @Test
    fun requestCancelledInForegroundNotReplayedOnBackground() {
        val req = approval("srq-1")
        assertNull(c.onServerRequest(req, foreground = true, visibleSession = "live-1"))
        c.onEvent(event("request.cancel", payload = buildJsonObject { put("id", "srq-1") }), foreground = true)
        assertTrue(c.onBackground(listOf(req)).isEmpty())
        assertNull(c.onServerRequest(req, foreground = false))
    }

    @Test
    fun approvalCancelledInForegroundNotReplayedOnBackground() {
        val req = approval("srq-2", requestId = "r-x")
        val other = approval("srq-3", requestId = "r-y")
        assertNull(c.onServerRequest(req, foreground = true, visibleSession = "live-1"))
        assertNull(c.onServerRequest(other, foreground = true, visibleSession = "live-1"))
        val withdrawn = event(
            "approval.cancelled",
            payload = JsonObject(mapOf("request_ids" to JsonArray(listOf(JsonPrimitive("r-x"))))),
        )
        c.onEvent(withdrawn, foreground = true)
        // Only the withdrawn one stays quiet; the still-open one is notified on the hand-off.
        assertEquals(listOf("srq-3".hashCode()), c.onBackground(listOf(req, other)).map { it.id })
    }
    private fun clarify(id: String) = Frame.ServerRequest(
        id, "clarify",
        buildJsonObject {
            put("session_id", "live-1")
            put("questions", JsonArray(listOf(buildJsonObject { put("qid", "q1"); put("question", "Colour?") })))
        },
    )

    @Test
    fun clarifyNotifiedLikeApprovals() {
        // The chat showing that session handles it in the foreground.
        assertNull(c.onServerRequest(clarify("srq-q"), foreground = true, visibleSession = "live-1"))
        val spec = c.onServerRequest(clarify("srq-q"), foreground = false)
        assertEquals("Hermes has a question", spec?.title)
        assertNull("once per id", c.onServerRequest(clarify("srq-q"), foreground = false))
        // Withdrawn → cancelled and never notified again.
        val cancel = c.onEvent(event("request.cancel", payload = buildJsonObject { put("id", "srq-r") }), foreground = false)
        assertEquals(listOf(Cancel("srq-r".hashCode())), cancel)
        assertNull(c.onServerRequest(clarify("srq-r"), foreground = false))
        // Answered from chat → its notification goes.
        assertEquals(Cancel("srq-q".hashCode()), c.onAnswered("srq-q"))
    }

    @Test
    fun maskedPromptsNotifiedOnceAndClosedByRequestCancel() {
        val sudo = Frame.ServerRequest("srq-u", "sudo", buildJsonObject { put("session_id", "live-1"); put("command", "sudo -v") })
        assertNull("the chat on screen shows it", c.onServerRequest(sudo, foreground = true, visibleSession = "live-1"))
        val spec = c.onServerRequest(sudo, foreground = false)
        assertEquals("Hermes needs a password", spec!!.title)
        assertNull("once per id", c.onServerRequest(sudo, foreground = false))
        val cancel = c.onEvent(event("request.cancel", payload = buildJsonObject { put("id", "srq-s") }), foreground = false)
        assertEquals(listOf(Cancel("srq-s".hashCode())), cancel)
        val secret = Frame.ServerRequest("srq-s", "secret", buildJsonObject { put("session_id", "live-1"); put("env_var", "K") })
        assertNull("withdrawn before it was seen: never notified", c.onServerRequest(secret, foreground = false))
    }

    // ---- v0.5.0: Settings → Notifications ----------------------------------------------------------------

    private var prefs = NotificationPrefs()
    private val gated = NotificationCoordinator(answered, prefs = { prefs })

    private fun pairing(id: String) = buildJsonObject {
        put("platform", "telegram")
        put("request_id", id)
        put("user_name", "alice")
    }

    @Test
    fun approvalsOffSuppressesRequestsButNotTheirCancellation() {
        prefs = prefs.copy(approvals = false)
        assertNull(gated.onServerRequest(approval("srq-1"), foreground = false))
        assertNull(gated.onServerRequest(clarify("srq-2"), foreground = false))
        assertEquals(listOf(Cancel(ApprovalNotifier.approvalId("srq-1"))), gated.onEvent(event("request.cancel", payload = buildJsonObject { put("id", "srq-1") }), foreground = false))
        // Switched back on: a new request is notified; the withdrawn one never is.
        prefs = prefs.copy(approvals = true)
        assertNull(gated.onServerRequest(approval("srq-1"), foreground = false))
        assertNotNull(gated.onServerRequest(approval("srq-3"), foreground = false))
    }

    @Test
    fun repliesOffSuppressesTaskDone() {
        prefs = prefs.copy(replies = false)
        assertTrue(gated.onEvent(event("message.complete"), foreground = false).isEmpty())
        // A failed turn is under the same switch.
        val failed = buildJsonObject { put("status", "error") }
        assertTrue(gated.onEvent(event("message.complete", payload = failed), foreground = false).isEmpty())
        assertTrue(gated.onEvent(event("error", payload = buildJsonObject { put("message", "boom") }), foreground = false).isEmpty())
        prefs = prefs.copy(replies = true)
        assertEquals(1, gated.onEvent(event("message.complete"), foreground = false).size)
    }

    @Test
    fun alertsOffStillTracksTheGatewayTransition() {
        prefs = prefs.copy(alerts = false)
        assertNull(gated.onGatewayStatus(AgentStatus.Stopped, foreground = false))
        // Coming back still clears (whatever might be showing), and going down again while on alerts posts.
        assertEquals(Cancel(ApprovalNotifier.GATEWAY_ID), gated.onGatewayStatus(null, foreground = false))
        prefs = prefs.copy(alerts = true)
        assertNull("still down is no transition", gated.onGatewayStatus(null, foreground = false))
        assertTrue(gated.onGatewayStatus(AgentStatus.Stopped, foreground = false) is Post)
        assertNull("deduped while it stays down", gated.onGatewayStatus(AgentStatus.Stopped, foreground = false))
    }

    @Test
    fun gatewayDownPostsOnlyFromRunningToStoppedInTheBackground() {
        assertNull(gated.onGatewayStatus(null, foreground = false)) // running
        assertNull("foreground: the status line says it", gated.onGatewayStatus(AgentStatus.Stopped, foreground = true))
        assertEquals(Cancel(ApprovalNotifier.GATEWAY_ID), gated.onGatewayStatus(null, foreground = false))
        val down = gated.onGatewayStatus(AgentStatus.Stopped, foreground = false) as Post
        assertEquals(Channels.GATEWAY, down.spec.channel)
        assertEquals("Gateway stopped", down.spec.title)
    }

    @Test
    fun alertsOffSuppressesCronFailuresButKeepsTheSnapshot() {
        fun job(status: String?, run: String) = CronJobDto(id = "a", name = "backup", lastStatus = status, lastRunAt = run)
        assertTrue(gated.onCronJobs(listOf(job("ok", "t1"))).isEmpty()) // seed
        prefs = prefs.copy(alerts = false)
        assertTrue(gated.onCronJobs(listOf(job("error", "t2"))).isEmpty())
        prefs = prefs.copy(alerts = true)
        assertTrue("the failure seen while off is not replayed", gated.onCronJobs(listOf(job("error", "t2"))).isEmpty())
        assertEquals(1, gated.onCronJobs(listOf(job("delivery_failed", "t3"))).size)
    }

    @Test
    fun cronFailureStatusesFromHermes() {
        fun job(status: String?, run: String) = CronJobDto(id = "a", name = "backup", lastStatus = status, lastRunAt = run)
        assertTrue(c.onCronJobs(listOf(job("ok", "t1"))).isEmpty())
        listOf("error", "delivery_failed", "blocked_config", "timeout").forEachIndexed { i, status ->
            assertEquals(status, 1, c.onCronJobs(listOf(job(status, "t${i + 2}"))).size)
            assertTrue(c.onCronJobs(listOf(job("ok", "u${i + 2}"))).isEmpty())
        }
    }

    @Test
    fun pairingOffStillCancelsGoneRequests() {
        assertEquals(1, gated.onPairing(listOf(pairing("p-1")), foreground = false).size)
        prefs = prefs.copy(pairing = false)
        assertTrue(gated.onPairing(listOf(pairing("p-1"), pairing("p-2")), foreground = false).isEmpty())
        assertEquals(
            listOf(Cancel(ApprovalNotifier.pairingId("telegram", "p-1"))),
            gated.onPairing(listOf(pairing("p-2")), foreground = false),
        )
    }

    private fun connection(type: String, settled: Boolean = false) = event(
        type,
        payload = app.tsukaima.data.api.HermesJson.parseToJsonElement(
            """{"op_id":"op-1","seq":1,"deadline_at":1,"settled":$settled,
                "targets":[{"name":"linear","kind":"connector","action":"connect","state":"pending","display":"Linear"}]}""",
        ) as JsonObject,
    )

    @Test
    fun connectionRequestNeedsAttentionUntilSettled() {
        // The chat on screen shows the card itself.
        assertTrue(c.onEvent(connection("connection.request"), foreground = true, visibleSession = "live-1").isEmpty())

        val posted = c.onEvent(connection("connection.request"), foreground = true, visibleSession = "other").single() as Post
        assertEquals(ApprovalNotifier.PUBLIC_TITLE, posted.spec.title)
        assertEquals("Hermes wants to connect Linear", posted.spec.text)
        assertEquals(Channels.APPROVALS, posted.spec.channel)
        assertEquals(ApprovalNotifier.SCREEN_CHAT, posted.spec.openScreen)
        // Once per operation.
        assertTrue(c.onEvent(connection("connection.request"), foreground = false).isEmpty())
        // A progress frame leaves it; the settlement cancels it.
        assertTrue(c.onEvent(connection("connection.update"), foreground = false).isEmpty())
        assertEquals(listOf(Cancel(posted.spec.id)), c.onEvent(connection("connection.update", settled = true), foreground = false))
    }
}
