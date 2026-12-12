package app.tsukaima.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import androidx.core.net.toUri
import app.tsukaima.R
import app.tsukaima.Shortcuts
import app.tsukaima.TsukaimaApp
import app.tsukaima.notifications.ApprovalNotifier

/**
 * The home-screen widget: what Hermes is doing in the last chat, and a bar to ask it something (a new chat) or to
 * talk to it (voice). The system asks for a redraw now and then ([onUpdate]); the app redraws it whenever its state
 * changes ([render]). With the app lock on, the chat's title and detail are left out: the home screen is not locked.
 *
 * Every size the widget can be resized to is kept, down to the 110dp `minResizeHeight`; a height too short for all
 * three rows above the bar drops them from the bottom up (the detail, then the title), so the status line is the last
 * one left and no row is cut in half ([rowsFor]). From Android 12 the launcher picks among one layout per row count
 * itself, on every resize and rotation ([views]); before it, the height the launcher last reported is used.
 */
class StatusWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = redraw(context, manager, ids)

    /** Resized: before Android 12 the rows that fit are picked here, from the new height. */
    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) =
        redraw(context, manager, intArrayOf(id))

    private fun redraw(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val container = (context.applicationContext as? TsukaimaApp)?.container
        val state = container?.widget?.state?.value ?: WidgetState()
        val private = container?.settings?.value?.appLock == true
        ids.forEach { manager.updateAppWidget(it, views(context, state, private, manager.getAppWidgetOptions(it))) }
    }

    companion object {
        /** Redraws every placed widget with [state]; [private] hides the chat's title and detail. */
        fun render(context: Context, state: WidgetState, private: Boolean) {
            try {
                val manager = AppWidgetManager.getInstance(context) ?: return
                val ids = manager.getAppWidgetIds(ComponentName(context, StatusWidget::class.java))
                ids.forEach { manager.updateAppWidget(it, views(context, state, private, manager.getAppWidgetOptions(it))) }
            } catch (e: RuntimeException) { // a launcher without widgets, or the binder transaction failed
                Log.w("Tsukaima", "widget not updated", e)
            }
        }

        /** The smallest height the widget can be resized to, `minResizeHeight` in `xml/status_widget.xml`. */
        private const val MIN_HEIGHT_DP = 110f

        /** The width that goes with each height in the size map: `minResizeWidth`, so that every real width fits. */
        private const val MIN_WIDTH_DP = 200f

        /** The 12dp padding above and below, the 8dp gap and the 48dp bar in `layout/widget_status.xml`. */
        private const val CHROME_DP = 80f

        /**
         * The height each row above the bar takes at font scale 1, margin included and rounded up: the status line
         * (14sp serif), the title (15sp, 2dp above) and the detail (13sp, 2dp above). Text grows with the font scale.
         */
        private val ROW_SP = floatArrayOf(21f, 23f, 20f)

        /** The least height, in dp, that fits the first [rows] rows above the bar at [fontScale]. */
        internal fun heightFor(rows: Int, fontScale: Float): Float = CHROME_DP + ROW_SP.take(rows).sum() * fontScale

        /**
         * How many rows above the bar fit in [heightDp] at [fontScale]: 1 (only the status line) to 3; never below 1,
         * as the status line is all the smallest size shows. An unknown height (0) is the full widget.
         */
        internal fun rowsFor(heightDp: Float, fontScale: Float): Int =
            if (heightDp <= 0f) 3 else (3 downTo 2).firstOrNull { heightDp >= heightFor(it, fontScale) } ?: 1

        /**
         * The widget's views. From Android 12: one layout per row count, keyed by the least size it fits in (the
         * smallest at [MIN_HEIGHT_DP]), and the launcher shows the largest that fits the widget as placed. Before
         * it: the layout for the height in [options], the smaller of the portrait and landscape heights, so that
         * the rows fit both ways (a launcher then does not redraw the widget on rotation).
         */
        internal fun views(context: Context, state: WidgetState, private: Boolean, options: Bundle?): RemoteViews {
            val fontScale = context.resources.configuration.fontScale
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                RemoteViews(
                    (1..3).associate { rows ->
                        val height = if (rows == 1) MIN_HEIGHT_DP else heightFor(rows, fontScale)
                        SizeF(MIN_WIDTH_DP, height) to layout(context, state, private, rows)
                    },
                )
            } else {
                val height = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0) ?: 0
                layout(context, state, private, rowsFor(height.toFloat(), fontScale))
            }
        }

        /**
         * One layout with at most [rows] rows above the bar: the status line always, then the title and the detail
         * while they fit. A row with nothing to show is left out and the next one moves up into its place.
         */
        internal fun layout(context: Context, state: WidgetState, private: Boolean, rows: Int): RemoteViews =
            RemoteViews(context.packageName, R.layout.widget_status).apply {
                setTextViewText(R.id.widget_line, state.line)
                setTextColor(R.id.widget_line, context.getColor(if (state.connected && state.status == WidgetStatus.Approval) R.color.widget_warn else R.color.widget_ink2))
                val title = state.title?.takeIf { !private && rows >= 2 && it.isNotBlank() }
                val detail = (if (private) "Open Tsukaima to see your chats" else state.detail)
                    ?.takeIf { rows >= (if (title == null) 2 else 3) && it.isNotBlank() }
                setTextViewText(R.id.widget_title, title.orEmpty())
                setViewVisibility(R.id.widget_title, if (title == null) View.GONE else View.VISIBLE)
                setTextViewText(R.id.widget_detail, detail.orEmpty())
                setViewVisibility(R.id.widget_detail, if (detail == null) View.GONE else View.VISIBLE)
                setOnClickPendingIntent(R.id.widget_top, open(context, ApprovalNotifier.SCREEN_CHAT, 1))
                setOnClickPendingIntent(R.id.widget_ask, open(context, ApprovalNotifier.SCREEN_NEW_CHAT, 2))
                setOnClickPendingIntent(R.id.widget_mic, open(context, ApprovalNotifier.SCREEN_VOICE, 3))
            }

        private fun open(context: Context, screen: String, code: Int): PendingIntent =
            PendingIntent.getActivity(
                context, code, Shortcuts.intent(context, screen).setData("tsukaima://widget/$screen".toUri()),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
    }
}
