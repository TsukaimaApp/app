package app.tsukaima.notifications

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import app.tsukaima.data.gateway.Frame
import app.tsukaima.notifications.NotificationCommand.Post
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Baseline for the task-done notification ([NotificationCoordinator.onEvent] on `message.complete`), pinned before
 * the turn-end and title work (h:silent-failure-turn-end-lost-across-reconnect, bn:3) touches it:
 *
 * - in the background a live `message.complete` posts one task-done notification on the agent channel, one id per
 *   session, titled by that session's latest non-blank `session.title` (else "Hermes finished the task");
 * - nothing is posted in the foreground; a failed turn (`status: "error"`) posts "Hermes couldn't finish" instead (D17);
 * - a finished background process (`status.update` kind `process`) names the next turn end's text, once.
 */
class NotificationCoordinatorTaskDoneBaselineTest {
    private val c = NotificationCoordinator(answered = emptySet())

    private fun event(type: String, session: String = LIVE, payload: JsonObject = JsonObject(emptyMap())) =
        Frame.Event(type, session, null, payload)

    private fun title(text: String, session: String = LIVE, stored: String = "stored-1") =
        event("session.title", session, buildJsonObject {
            put("session_id", stored)
            put("title", text)
        })

    private fun complete(session: String = LIVE, status: String? = null) =
        event("message.complete", session, buildJsonObject {
            put("text", "Done.")
            status?.let { put("status", it) }
        })

    private fun posted(out: List<NotificationCommand>): NotificationSpec = (out.single() as Post).spec

    @Test
    fun aBackgroundTurnEndPostsTaskDoneTitledBySessionTitle() {
        c.onEvent(title("Deploy blog"), foreground = true)
        val spec = posted(c.onEvent(complete(), foreground = false))
        assertEquals("Deploy blog", spec.title)
        assertEquals(TASK_DONE, spec.text)
        assertEquals(Channels.AGENT, spec.channel)
        assertEquals(ApprovalNotifier.taskId(LIVE), spec.id)
    }

    @Test
    fun aTitleLearnedInTheBackgroundAlsoNamesTheTaskDone() {
        c.onEvent(title("Fix the build"), foreground = false)
        assertEquals("Fix the build", posted(c.onEvent(complete(), foreground = false)).title)
    }

    @Test
    fun withoutASessionTitleTheTaskDoneHasTheGenericTitle() {
        val spec = posted(c.onEvent(complete(), foreground = false))
        assertEquals(TASK_DONE, spec.title)
        assertEquals(TASK_DONE, spec.text)
    }

    @Test
    fun theLatestSessionTitleWinsAndABlankOneIsIgnored() {
        c.onEvent(title("First name"), foreground = true)
        c.onEvent(title("Renamed"), foreground = true)
        c.onEvent(title("   "), foreground = true)
        assertEquals("Renamed", posted(c.onEvent(complete(), foreground = false)).title)
    }

    @Test
    fun aTitleOfAnotherSessionDoesNotNameThisOne() {
        c.onEvent(title("Other chat", session = LIVE2, stored = "stored-2"), foreground = true)
        assertEquals(TASK_DONE, posted(c.onEvent(complete(), foreground = false)).title)
        val other = posted(c.onEvent(complete(session = LIVE2), foreground = false))
        assertEquals("Other chat", other.title)
        assertEquals(ApprovalNotifier.taskId(LIVE2), other.id)
    }

    @Test
    fun eachTurnEndOfASessionPostsUnderTheSameIdSoTheLatestReplacesTheLast() {
        c.onEvent(title("Deploy blog"), foreground = true)
        val first = posted(c.onEvent(complete(), foreground = false))
        val second = posted(c.onEvent(complete(), foreground = false))
        assertEquals(first.id, second.id)
        assertEquals("Deploy blog", second.title)
    }

    @Test
    fun nothingIsPostedForATurnEndInTheForeground() {
        c.onEvent(title("Deploy blog"), foreground = true)
        assertTrue(c.onEvent(complete(), foreground = true).isEmpty())
        // The title stays known for a later background turn end.
        assertEquals("Deploy blog", posted(c.onEvent(complete(), foreground = false)).title)
    }

    @Test
    fun aFailedTurnEndInTheBackgroundPostsCouldNotFinishNotTaskDone() {
        c.onEvent(title("Deploy blog"), foreground = true)
        assertTrue(posted(c.onEvent(complete(status = "error"), foreground = false)).text.startsWith("Hermes couldn't finish"))
        assertEquals("Hermes couldn't finish: boom", posted(c.onEvent(event("error", payload = buildJsonObject { put("message", "boom") }), foreground = false)).text)
    }

    @Test
    fun aSessionTitleEventPostsNothingByItself() {
        assertTrue(c.onEvent(title("Deploy blog"), foreground = false).isEmpty())
    }

    @Test
    fun aFinishedBackgroundProcessNamesTheNextTurnEndOnce() {
        c.onEvent(title("Deploy blog"), foreground = true)
        c.onEvent(
            event("status.update", payload = buildJsonObject {
                put("kind", "process")
                put("text", "Background Process Finished: npm run build")
            }),
            foreground = false,
        )
        val spec = posted(c.onEvent(complete(), foreground = false))
        assertEquals("Deploy blog", spec.title)
        assertEquals("Background Process Finished: npm run build", spec.text)
        assertEquals(TASK_DONE, posted(c.onEvent(complete(), foreground = false)).text)
    }

    private companion object {
        const val LIVE = "live-1"
        const val LIVE2 = "live-2"
        const val TASK_DONE = "Hermes finished the task"
    }
}
