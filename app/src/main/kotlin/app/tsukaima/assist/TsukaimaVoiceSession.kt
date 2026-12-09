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

/**
 * An assistant invocation: has no window of its own; it starts [AssistActivity] (the voice sheet over the
 * current app) and finishes. With Settings → Voice → Read the screen on, and when Android offers a screenshot for
 * this invocation, it first waits up to [CAPTURE_WAIT_MS] for that screenshot and leaves it in [AssistCapture] for
 * the sheet; a screenshot that is late or missing starts the sheet without one. The screen's text and view
 * structure (the assist data) are neither requested nor read.
 */
class TsukaimaVoiceSession(context: Context) : VoiceInteractionSession(context) {
    private val handler = Handler(Looper.getMainLooper())
    private var nonce: String? = null
    private val start = Runnable { startSheet() }

    override fun onCreateContentView(): View? = null

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        nonce = AssistNonce.issue() // marks the launch as the system's (AssistLaunch)
        val readScreen = (context.applicationContext as? TsukaimaApp)?.container?.settings?.value?.readScreen == true
        if (waitsForScreenshot(readScreen, showFlags and SHOW_WITH_SCREENSHOT != 0)) {
            handler.postDelayed(start, CAPTURE_WAIT_MS)
        } else {
            startSheet()
        }
    }

    override fun onHandleScreenshot(screenshot: Bitmap?) {
        val launch = nonce ?: return // the sheet has started already: too late, the picture is not kept
        val readScreen = (context.applicationContext as? TsukaimaApp)?.container?.settings?.value?.readScreen == true
        if (screenshot != null && readScreen) AssistCapture.offer(launch, screenshot)
        handler.removeCallbacks(start)
        startSheet()
    }

    private fun startSheet() {
        val launch = nonce ?: return
        nonce = null
        startAssistantActivity(
            Intent(context, AssistActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(AssistNonce.EXTRA, launch),
        )
        finish()
    }

    override fun onHide() {
        handler.removeCallbacks(start)
        nonce = null // a screenshot that arrives after this must not start anything
        super.onHide()
    }

    companion object {
        /** How long the sheet waits for the screenshot before it opens without one. */
        const val CAPTURE_WAIT_MS = 700L

        /** Wait only when the user turned reading the screen on and Android will send a screenshot. */
        fun waitsForScreenshot(readScreen: Boolean, offered: Boolean): Boolean = readScreen && offered
    }
}
