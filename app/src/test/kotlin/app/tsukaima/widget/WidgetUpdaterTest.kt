package app.tsukaima.widget

import android.app.Application
import android.appwidget.AppWidgetManager
import android.os.Bundle
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import app.tsukaima.R
import app.tsukaima.data.api.HermesJson
import app.tsukaima.data.gateway.ConnectionState
import app.tsukaima.data.gateway.Frame
import app.tsukaima.data.prefs.Settings
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [WidgetUpdater] keeps the widget's state from the gateway's events and requests, and [StatusWidget.views] draws it.
 * BeyondChatTest covers the pure [WidgetState] reducers; this covers what sits around them: an approval request id is
 * shown once until it is closed, `request.cancel`, `approval.cancelled` and an answer close only the approval they
 * name, only `approval` requests count, a reconnect does not keep a stale Working, at most 32 chat titles are kept,
 * with the app lock on the widget hides the chat, and a widget too short for all its rows drops them from the bottom.
 *
 * The flows are buffered and every emit is followed by `runCurrent()`, so the collectors have subscribed before
 * anything is sent and each frame is handled before the next one. The redraw collector also runs, but it is debounced
 * on virtual time and [StatusWidget.render] finds no placed widgets under Robolectric, so it draws nothing.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WidgetUpdaterTest {
    private val ctx: Application = RuntimeEnvironment.getApplication()

    private fun obj(json: String) = HermesJson.parseToJsonElement(json).jsonObject

    /** A started [WidgetUpdater] on a connected gateway, with helpers that send one frame and let it be handled. */
    private inner class Rig(private val test: TestScope) {
        private val events = MutableSharedFlow<Frame.Event>(extraBufferCapacity = 8)
        private val requests = MutableSharedFlow<Frame.ServerRequest>(extraBufferCapacity = 8)
        val connection = MutableStateFlow(ConnectionState.Connected)
        val updater = WidgetUpdater(
            ctx, test.backgroundScope, events, requests, connection, MutableStateFlow<Settings?>(Settings()),
        ).also { it.start() }

        init {
            test.runCurrent()
        }

        val state: WidgetState get() = updater.state.value

        fun event(type: String, session: String = "s1", payload: String = "{}") {
            assertTrue(events.tryEmit(Frame.Event(type, session, 1, obj(payload))))
            test.runCurrent()
        }

        fun request(id: String, method: String, params: String) {
            assertTrue(requests.tryEmit(Frame.ServerRequest(id, method, obj(params))))
            test.runCurrent()
        }

        fun approval(id: String, session: String = "s1", command: String = "ls", requestId: String = "r-$id") =
            request(id, "approval", """{"session_id":"$session","command":"$command","request_id":"$requestId"}""")

        fun connection(state: ConnectionState) {
            connection.value = state
            test.runCurrent()
        }
    }

    @Test
    fun `an approval shows the chat's title and command, and the same request id is shown only once`() = runTest {
        val rig = Rig(this)
        rig.event("session.title", payload = """{"title":"T"}""")
        rig.approval("srq-1")
        assertEquals(WidgetState(WidgetStatus.Approval, "T", "ls", connected = true), rig.state)

        rig.event("message.complete", payload = """{"text":"done"}""")
        assertEquals(WidgetState(WidgetStatus.Idle, "T", "done", connected = true), rig.state)

        rig.approval("srq-1")
        assertEquals(WidgetState(WidgetStatus.Idle, "T", "done", connected = true), rig.state)

        rig.approval("srq-2", command = "rm -rf build")
        assertEquals(WidgetState(WidgetStatus.Approval, "T", "rm -rf build", connected = true), rig.state)
    }

    @Test
    fun `approval cancelled returns the widget to working and lets the same request id show again`() = runTest {
        val rig = Rig(this)
        rig.event("session.title", payload = """{"title":"T"}""")
        rig.approval("srq-2")
        assertEquals(WidgetStatus.Approval, rig.state.status)

        rig.event("approval.cancelled", payload = """{"request_ids":["r-srq-2"]}""")
        assertEquals(WidgetState(WidgetStatus.Working, "T", null, connected = true), rig.state)

        rig.approval("srq-2")
        assertEquals(WidgetState(WidgetStatus.Approval, "T", "ls", connected = true), rig.state)
    }

    @Test
    fun `request cancel also closes the approvals`() = runTest {
        val rig = Rig(this)
        rig.approval("srq-1")
        assertEquals(WidgetStatus.Approval, rig.state.status)

        rig.event("request.cancel", payload = """{"id":"srq-1"}""")
        assertEquals(WidgetState(WidgetStatus.Working, null, null, connected = true), rig.state)

        rig.approval("srq-1")
        assertEquals(WidgetStatus.Approval, rig.state.status)
    }

    @Test
    fun `closing the approvals from the app returns the widget to working`() = runTest {
        val rig = Rig(this)
        rig.approval("srq-1")
        rig.updater.closeApproval("srq-1")
        assertEquals(WidgetState(WidgetStatus.Working, null, null, connected = true), rig.state)

        rig.approval("srq-1")
        assertEquals(WidgetStatus.Approval, rig.state.status)
    }

    @Test
    fun `closing one approval leaves the others waiting and another request's cancel closes none`() = runTest {
        val rig = Rig(this)
        rig.approval("srq-1", command = "ls")
        rig.approval("srq-2", command = "rm -rf build")

        // A cancelled clarify (or any other request) is not one of the widget's approvals.
        rig.event("request.cancel", payload = """{"id":"p-other"}""")
        rig.event("approval.cancelled", payload = """{"request_ids":["r-unknown"]}""")
        assertEquals(WidgetState(WidgetStatus.Approval, null, "rm -rf build", connected = true), rig.state)

        // Answering the shown one brings back the one still waiting; withdrawing that one too lets the turn go on.
        rig.updater.closeApproval("srq-2")
        assertEquals(WidgetState(WidgetStatus.Approval, null, "ls", connected = true), rig.state)
        rig.event("approval.cancelled", payload = """{"request_ids":["r-srq-1"]}""")
        assertEquals(WidgetState(WidgetStatus.Working, null, null, connected = true), rig.state)

        // srq-2 was closed, so a re-sent copy shows again; srq-3, still open, is not re-shown.
        rig.approval("srq-3", command = "make")
        rig.approval("srq-3", command = "make")
        rig.approval("srq-2", command = "rm -rf build")
        assertEquals(WidgetState(WidgetStatus.Approval, null, "rm -rf build", connected = true), rig.state)
    }

    @Test
    fun `a reconnect drops a working status the lost socket never ended, but not a waiting approval`() = runTest {
        val rig = Rig(this)
        rig.event("session.title", payload = """{"title":"T"}""")
        rig.event("tool.start", payload = """{"name":"terminal"}""")
        assertEquals(WidgetStatus.Working, rig.state.status)

        rig.connection(ConnectionState.Connecting)
        assertEquals("Not connected", rig.state.line)
        rig.connection(ConnectionState.Connected)
        assertEquals(WidgetState(WidgetStatus.Idle, "T", null, connected = true), rig.state)

        rig.approval("srq-1")
        rig.connection(ConnectionState.Connecting)
        rig.connection(ConnectionState.Connected)
        assertEquals(WidgetState(WidgetStatus.Approval, "T", "ls", connected = true), rig.state)

        // Its turn ended: the approval is settled, so the next reconnect does not keep it.
        rig.event("message.complete", payload = """{"text":"done"}""")
        rig.event("message.start")
        rig.connection(ConnectionState.Connecting)
        rig.connection(ConnectionState.Connected)
        assertEquals(WidgetState(WidgetStatus.Idle, "T", null, connected = true), rig.state)
    }

    @Test
    fun `a request that is not an approval leaves the widget as it is and does not use up its id`() = runTest {
        val rig = Rig(this)
        rig.event("session.title", payload = """{"title":"T"}""")
        rig.event("message.complete", payload = """{"text":"done"}""")
        val before = rig.state

        rig.request("srq-9", "clarify", """{"session_id":"s1","question":"Which folder?"}""")
        assertEquals(before, rig.state)

        rig.approval("srq-9")
        assertEquals(WidgetState(WidgetStatus.Approval, "T", "ls", connected = true), rig.state)
    }

    @Test
    fun `without session title events the title is learned from session info and a rename from session updated`() = runTest {
        val rig = Rig(this)
        rig.event("session.info", payload = """{"title":"Auto title","revision":3}""")
        rig.approval("srq-1")
        assertEquals(WidgetState(WidgetStatus.Approval, "Auto title", "ls", connected = true), rig.state)

        // A null title and a receipt naming another session leave the known title as it is.
        rig.event("session.info", payload = """{"title":null}""")
        rig.event("session.updated", payload = """{"session_id":"s9","title":"Other chat"}""")
        rig.approval("srq-2")
        assertEquals(WidgetState(WidgetStatus.Approval, "Auto title", "ls", connected = true), rig.state)

        rig.event("session.updated", payload = """{"session_id":"s1","title":"Renamed"}""")
        rig.approval("srq-3")
        assertEquals(WidgetState(WidgetStatus.Approval, "Renamed", "ls", connected = true), rig.state)
    }

    @Test
    fun `only the 32 latest chat titles are kept`() = runTest {
        val rig = Rig(this)
        for (i in 0..32) rig.event("session.title", session = "s$i", payload = """{"title":"Chat $i"}""")

        rig.approval("srq-a", session = "s0", command = "a")
        assertEquals(WidgetState(WidgetStatus.Approval, null, "a", connected = true), rig.state)

        rig.approval("srq-b", session = "s1", command = "b")
        assertEquals(WidgetState(WidgetStatus.Approval, "Chat 1", "b", connected = true), rig.state)

        rig.approval("srq-c", session = "s32", command = "c")
        assertEquals(WidgetState(WidgetStatus.Approval, "Chat 32", "c", connected = true), rig.state)
    }

    private val backup = WidgetState(WidgetStatus.Idle, "Backup cron", "Moving the backup", connected = true)

    private fun drawn(state: WidgetState, locked: Boolean, rows: Int = 3): View =
        StatusWidget.layout(ctx, state, locked, rows).apply(ctx, FrameLayout(ctx))

    private fun View.shown(id: Int): Boolean = findViewById<View>(id).visibility == View.VISIBLE

    @Test
    fun `with the app lock on the widget hides the chat's title and detail`() {
        val root = drawn(backup, locked = true)
        val title = root.findViewById<TextView>(R.id.widget_title)
        val detail = root.findViewById<TextView>(R.id.widget_detail)
        assertEquals(View.GONE, title.visibility)
        assertEquals("", title.text.toString())
        assertEquals(View.VISIBLE, detail.visibility)
        assertEquals("Open Tsukaima to see your chats", detail.text.toString())
        assertEquals("Hermes awaits", root.findViewById<TextView>(R.id.widget_line).text.toString())
    }

    @Test
    fun `with the app lock off the widget shows the chat's title and detail`() {
        val root = drawn(backup, locked = false)
        val title = root.findViewById<TextView>(R.id.widget_title)
        val detail = root.findViewById<TextView>(R.id.widget_detail)
        assertEquals(View.VISIBLE, title.visibility)
        assertEquals("Backup cron", title.text.toString())
        assertEquals(View.VISIBLE, detail.visibility)
        assertEquals("Moving the backup", detail.text.toString())
    }

    @Test
    fun `rows drop from the bottom as the widget gets shorter, and sooner with larger text`() {
        assertEquals(1, StatusWidget.rowsFor(110f, 1f))
        assertEquals(2, StatusWidget.rowsFor(StatusWidget.heightFor(2, 1f), 1f))
        assertEquals(2, StatusWidget.rowsFor(StatusWidget.heightFor(3, 1f) - 1f, 1f))
        assertEquals(3, StatusWidget.rowsFor(StatusWidget.heightFor(3, 1f), 1f))
        assertEquals(3, StatusWidget.rowsFor(400f, 1f))
        assertEquals(1, StatusWidget.rowsFor(StatusWidget.heightFor(2, 1f), 1.3f))
        assertEquals(2, StatusWidget.rowsFor(StatusWidget.heightFor(3, 1f), 1.3f))
        assertEquals("an unknown height is the full widget", 3, StatusWidget.rowsFor(0f, 1f))
        assertTrue("every row fits above the bar at the smallest size", StatusWidget.heightFor(1, 1.3f) <= 110f)
    }

    @Test
    fun `with two rows the title stays and the detail goes, or the detail moves up when there is no title`() {
        val two = drawn(backup, locked = false, rows = 2)
        assertTrue(two.shown(R.id.widget_line))
        assertTrue(two.shown(R.id.widget_title))
        assertEquals(View.GONE, two.findViewById<View>(R.id.widget_detail).visibility)
        val locked = drawn(backup, locked = true, rows = 2)
        assertEquals(View.GONE, locked.findViewById<View>(R.id.widget_title).visibility)
        assertTrue(locked.shown(R.id.widget_detail))
        val untitled = drawn(backup.copy(title = null), locked = false, rows = 2)
        assertTrue(untitled.shown(R.id.widget_detail))
        assertEquals("Moving the backup", untitled.findViewById<TextView>(R.id.widget_detail).text.toString())
    }

    @Test
    fun `at its smallest size the widget shows only the status line`() {
        // From Android 12 the views are one layout per row count; with no size given the smallest is applied.
        val root = StatusWidget.views(ctx, backup, private = false, options = null).apply(ctx, FrameLayout(ctx))
        assertTrue(root.shown(R.id.widget_line))
        assertEquals("Hermes awaits", root.findViewById<TextView>(R.id.widget_line).text.toString())
        assertEquals(View.GONE, root.findViewById<View>(R.id.widget_title).visibility)
        assertEquals(View.GONE, root.findViewById<View>(R.id.widget_detail).visibility)
    }

    @Test
    @Config(sdk = [29])
    fun `before Android 12 the rows follow the height the launcher reports`() {
        fun drawnAt(height: Int?): View {
            val options = height?.let { Bundle().apply { putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, it) } }
            return StatusWidget.views(ctx, backup, private = false, options = options).apply(ctx, FrameLayout(ctx))
        }
        val small = drawnAt(110)
        assertTrue(small.shown(R.id.widget_line))
        assertEquals(View.GONE, small.findViewById<View>(R.id.widget_title).visibility)
        assertEquals(View.GONE, small.findViewById<View>(R.id.widget_detail).visibility)
        listOf(200, null).forEach { height ->
            val full = drawnAt(height)
            assertTrue("$height", full.shown(R.id.widget_title))
            assertTrue("$height", full.shown(R.id.widget_detail))
        }
    }
}
