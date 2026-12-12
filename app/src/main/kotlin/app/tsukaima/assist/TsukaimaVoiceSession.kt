package app.tsukaima.assist

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.voice.VoiceInteractionSession
import android.view.View
import app.tsukaima.TsukaimaApp
import app.tsukaima.data.prefs.Settings
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * An assistant invocation: has no window of its own; it starts [AssistActivity] (the voice sheet over the
 * current app) and finishes. With Settings → Voice → Read the screen on, and when Android offers a screenshot for
 * this invocation, it first waits up to [CAPTURE_WAIT_MS] for that screenshot and leaves it in [AssistCapture] for
 * the sheet; a screenshot that is late or missing starts the sheet without one. The screen's text and view
 * structure (the assist data) are neither requested nor read.
 *
 * On a cold process the settings have not been read from disk yet when [onShow] runs ([readScreen] is null).
 * That is not taken as "off": the session waits for an offered screenshot as if reading were on, and decides when
 * the screenshot arrives. If the settings are still loading then, it waits for them, inside the same
 * [CAPTURE_WAIT_MS] budget; the picture is kept only when they say Read the screen is on (sm-b12).
 */
class TsukaimaVoiceSession(context: Context) : VoiceInteractionSession(context) {
    private val handler = Handler(Looper.getMainLooper())
    private val scope = MainScope()
    private var nonce: String? = null
    private val start = Runnable { startSheet() }

    /** Waits for the first loaded settings before a screenshot that arrived during a cold start is kept or dropped. */
    private var settingsWait: Job? = null

    private val settings: StateFlow<Settings?>?
        get() = (context.applicationContext as? TsukaimaApp)?.container?.settings

    /** Read the screen as stored, or null while the settings are still loading. */
    private fun readScreen(): Boolean? = settings?.value?.readScreen

    override fun onCreateContentView(): View? = null

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        nonce = AssistNonce.issue() // marks the launch as the system's (AssistLaunch)
        if (waitsForScreenshot(readScreen(), showFlags and SHOW_WITH_SCREENSHOT != 0)) {
            handler.postDelayed(start, CAPTURE_WAIT_MS)
        } else {
            startSheet()
        }
    }

    override fun onHandleScreenshot(screenshot: Bitmap?) {
        val launch = nonce ?: return // the sheet has started already: too late, the picture is not kept
        val flow = settings
        if (screenshot != null && readScreen() == null && flow != null) {
            // Cold start: the deadline in [start] stays posted, so a slow settings read still opens the sheet.
            settingsWait?.cancel()
            settingsWait = scope.launch {
                val on = awaitReadScreen(flow)
                if (nonce != launch) return@launch // the deadline or onHide won
                if (on) AssistCapture.offer(launch, screenshot)
                handler.removeCallbacks(start)
                startSheet()
            }
            return
        }
        if (screenshot != null && readScreen() == true) AssistCapture.offer(launch, screenshot)
        handler.removeCallbacks(start)
        startSheet()
    }

    private fun startSheet() {
        val launch = nonce ?: return
        nonce = null
        settingsWait?.cancel()
        settingsWait = null
        startAssistantActivity(
            Intent(context, AssistActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(AssistNonce.EXTRA, launch),
        )
        finish()
    }

    override fun onHide() {
        handler.removeCallbacks(start)
        settingsWait?.cancel()
        settingsWait = null
        nonce = null // a screenshot that arrives after this must not start anything
        super.onHide()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        /** How long the sheet waits for the screenshot before it opens without one. */
        const val CAPTURE_WAIT_MS = 700L

        /**
         * Wait only when Android will send a screenshot and the user turned reading the screen on, or the settings
         * are not loaded yet ([readScreen] null, a cold process): then the choice is made when the screenshot comes.
         */
        fun waitsForScreenshot(readScreen: Boolean?, offered: Boolean): Boolean = readScreen != false && offered

        /** Read the screen from the first loaded settings, suspending while [settings] is still null. */
        suspend fun awaitReadScreen(settings: StateFlow<Settings?>): Boolean = settings.filterNotNull().first().readScreen
    }
}
