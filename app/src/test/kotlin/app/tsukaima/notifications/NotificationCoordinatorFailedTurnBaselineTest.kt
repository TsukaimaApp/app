package app.tsukaima.notifications

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import app.tsukaima.data.gateway.Frame
import app.tsukaima.data.prefs.NotificationPrefs
import app.tsukaima.notifications.NotificationCommand.Post
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A turn that FAILED while the app is in the background: the 'Hermes couldn't finish' notification (D17, from
 * h:silent-failure-failed-turn-no-background-notice).
 *
 * [NotificationCoordinator.onEvent] posts "Hermes couldn't finish" for each of the ways a turn fails ([app.tsukaima.domain.chat.ChatReducer]
 * ends a turn as failed on each of them): `message.complete` with `status: "error"` (with or without reply text or a
 * reason), the gateway's `error` event, and the older `turn.error`. In detail:
 *
 * - each posts one "Hermes couldn't finish" notification in the background with Replies on, nothing in the foreground;
 * - a failed `message.complete` still uses up a finished background process's text, so the next good turn end has
 *   the plain "Hermes finished the task" text; an `error` event does not use it up;
 * - the session title stays known, and the next good turn end in the background posts the usual task-done
 *   notification on the agent channel under the session's task id (the channel D17 reuses);
 * - an interrupted turn (`status: "interrupted"`) is not a failure today: it posts the task-done notification.
 */
class NotificationCoordinatorFailedTurnBaselineTest {
    private var prefs = NotificationPrefs()
    private val c = NotificationCoordinator(answered = emptySet(), prefs = { prefs })

    private fun event(type: String, session: String = LIVE, payload: JsonObject = JsonObject(emptyMap())) =
        Frame.Event(type, session, null, payload)

    private fun title(text: String) = event("session.title", payload = buildJsonObject {
        put("session_id", "stored-1")
        put("title", text)
    })

    private fun complete(status: String? = null, text: String? = "Done.", reason: Pair<String, String>? = null) =
        event("message.complete", payload = buildJsonObject {
            text?.let { put("text", it) }
            status?.let { put("status", it) }
            reason?.let { (k, v) -> put(k, v) }
        })

    private fun processFinished() = event("status.update", payload = buildJsonObject {
        put("kind", "process")
        put("text", "Background Process Finished: npm run build")
    })

    /** Every shape of a failed turn end the chat reducer recognises. */
    private val failures = listOf(
        complete(status = "error", text = null),
        complete(status = "error", text = ""),
        complete(status = "error", text = null, reason = "error" to "Provider returned 500"),
        complete(status = "error", text = null, reason = "message" to "Context window exceeded"),
        complete(status = "error", text = null, reason = "failure_reason" to "rate_limited"),
        complete(status = "error", text = "Half a reply"),
        event("error", payload = buildJsonObject { put("message", "boom") }),
        event("turn.error", payload = buildJsonObject { put("message", "boom") }),
    )

    @Test
    fun `every shape of a failed turn posts could not finish in the background`() {
        c.onEvent(title("Deploy blog"), foreground = true)
        failures.forEach { ev ->
            val spec = (c.onEvent(ev, foreground = false).single() as Post).spec
            assertEquals("${ev.type} ${ev.payload}", "Deploy blog", spec.title)
            assertTrue("${ev.type} ${ev.payload}", spec.text.startsWith(COULDNT_FINISH))
            assertEquals(ApprovalNotifier.taskId(LIVE), spec.id)
        }
    }

    @Test
    fun `no shape of a failed turn posts anything in the foreground either`() {
        failures.forEach { ev -> assertTrue(c.onEvent(ev, foreground = true).isEmpty()) }
    }

    @Test
    fun `a failed turn in the background posts nothing with Replies off`() {
        prefs = NotificationPrefs(replies = false, alerts = true, approvals = true, pairing = true)
        failures.forEach { ev -> assertTrue(c.onEvent(ev, foreground = false).isEmpty()) }
    }

    @Test
    fun `after a failed turn the next good turn end posts the usual task done on the agent channel`() {
        c.onEvent(title("Deploy blog"), foreground = true)
        c.onEvent(complete(status = "error", text = null), foreground = false)
        val spec = (c.onEvent(complete(), foreground = false).single() as Post).spec
        assertEquals("Deploy blog", spec.title)
        assertEquals(TASK_DONE, spec.text)
        assertEquals(Channels.AGENT, spec.channel)
        assertEquals(ApprovalNotifier.taskId(LIVE), spec.id)
    }

    @Test
    fun `a failed turn end uses up the finished background process text`() {
        c.onEvent(processFinished(), foreground = false)
        c.onEvent(complete(status = "error", text = null), foreground = false)
        assertEquals(TASK_DONE, (c.onEvent(complete(), foreground = false).single() as Post).spec.text)
    }

    @Test
    fun `an error event does not use up the finished background process text`() {
        c.onEvent(processFinished(), foreground = false)
        c.onEvent(event("error", payload = buildJsonObject { put("message", "boom") }), foreground = false)
        assertEquals(
            "Background Process Finished: npm run build",
            (c.onEvent(complete(), foreground = false).single() as Post).spec.text,
        )
    }

    @Test
    fun `an interrupted turn end is not treated as a failure and posts task done`() {
        c.onEvent(title("Deploy blog"), foreground = true)
        val spec = (c.onEvent(complete(status = "interrupted", text = null), foreground = false).single() as Post).spec
        assertEquals("Deploy blog", spec.title)
        assertEquals(TASK_DONE, spec.text)
    }

    private companion object {
        const val LIVE = "live-1"
        const val TASK_DONE = "Hermes finished the task"
        const val COULDNT_FINISH = "Hermes couldn't finish"
    }
}
