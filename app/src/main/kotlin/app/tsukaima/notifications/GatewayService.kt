package app.tsukaima.notifications

import app.tsukaima.diagnostics.BackgroundLog
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import app.tsukaima.TsukaimaApp

/**
 * Foreground service (type `specialUse` from Android 14, `dataSync` before) that keeps the app process, and with it the connection handed over
 * by [BackgroundController], alive while the app is in the background. Thin: it shows the ongoing
 * "Listening for Hermes" notification, runs [NotificationHub]'s background poll, and stops itself as soon as
 * the app is in the foreground again (ON_START never calls stopService, so startForeground always runs). A [stop]
 * (sign-out, or [BackgroundController.reevaluate] when the policy no longer allows the hand-off) that arrives before a
 * requested start has gone foreground is deferred by [StartGuard]: stopping it then would crash the app.
 */
class GatewayService : Service() {

    private val container get() = (application as TsukaimaApp).container
    private var scope: CoroutineScope? = null

    /** Latest start of this instance: a stale stop request cannot end a newer start. */
    private var lastStartId = 0

    /** The hand-off generation this instance was last started for ([BackgroundController.generation]). */
    private var generation = 0L

    /** Stops the service once the app is in the foreground; replaced on every start, so each start has one. */
    private var watcher: Job? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val notification = AndroidNotificationPoster(this).build(ApprovalNotifier.forService())
        try {
            ServiceCompat.startForeground(this, ApprovalNotifier.SERVICE_ID, notification, foregroundType(Build.VERSION.SDK_INT))
        } catch (e: RuntimeException) { // ForegroundServiceStartNotAllowedException and friends
            generation = container.background.generation
            Log.w(TAG, "gateway service: cannot go foreground", e)
            BackgroundLog.note(this, "service could not go foreground: ${e::class.java.simpleName}")
            guard.answered() // stopping anyway: a deferred stop has nothing left to do
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // Stopped before it could go foreground: answered by going foreground, now end. The generation stays the one
        // this instance last served, so its onDestroy counts the same as after a stop that came in time.
        if (guard.answered()) {
            BackgroundLog.note(this, "service stopped before it went foreground (start $startId)")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        generation = container.background.generation
        val s = scope ?: MainScope().also { scope = it }
        // A watcher that already fired stopped with an older start id, which a newer start outlives: relaunch.
        watcher?.cancel()
        watcher = s.launch {
            container.background.inForeground.first { it }
            stopSelf(lastStartId) // back in the foreground: the connection already polls normally
        }
        BackgroundLog.note(this, "service started (start $startId)")
        container.notifications.startBackground()
        return START_NOT_STICKY
    }

    /**
     * The system's time limit for the service's type ran out. Android 15 gives `dataSync` six hours a day, which
     * ended this service nightly ([foregroundType] now avoids that type there); any limit that still applies ends
     * this instance, and the app goes quiet until it is opened.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        BackgroundLog.note(this, "service time limit reached (type $fgsType)")
        stopSelf() // the system's limit: end this instance whatever its starts
    }

    override fun onDestroy() {
        BackgroundLog.note(this, if (container.background.inForeground.value) "service stopped: app in foreground" else "service destroyed in the background")
        scope?.cancel()
        scope = null
        watcher = null
        container.notifications.stopBackground()
        // Only while backgrounded: disconnect and clear approval buttons that can no longer work.
        container.background.onServiceEnded(generation)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        /**
         * The foreground service type for a phone on API level [sdk]. `dataSync` is for a transfer that ends; from
         * Android 15 the system stops it after six hours in a day, and the connection to Hermes has no end. From
         * Android 14, where the type exists, the service runs as `specialUse` (no time limit; the manifest names
         * the use). Below that types carry no limit and `dataSync` stays. InlinedApi is suppressed because lint cannot
         * follow the guard through [sdk]; the constant is an inlined int, chosen only from UPSIDE_DOWN_CAKE.
         */
        @android.annotation.SuppressLint("InlinedApi")
        internal fun foregroundType(sdk: Int): Int =
            if (sdk >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC

        private const val TAG = "Tsukaima"

        private val guard = StartGuard()

        /**
         * Stops the service if it runs (sign-out, a policy that no longer allows the hand-off); it also stops itself
         * once the app is in the foreground. Deferred while a [start] has not gone foreground yet (see [StartGuard]).
         */
        fun stop(context: Context) {
            guard.stop { context.stopService(Intent(context, GatewayService::class.java)) }
        }

        /** Returns false when the system refused the start (background-start restrictions). */
        fun start(context: Context): Boolean = guard.start {
            try {
                ContextCompat.startForegroundService(context, Intent(context, GatewayService::class.java))
                true
            } catch (e: RuntimeException) {
                Log.w(TAG, "gateway service: start refused", e)
                BackgroundLog.note(context, "service start refused: ${e::class.java.simpleName}")
                false
            }
        }
    }
}

/**
 * Keeps a stop from reaching the service between `startForegroundService` and the `startForeground` its start
 * command answers it with: the system crashes the app for a service stopped in that window (the same rule
 * [LiveVoiceService.stop] guards). Counts accepted starts whose start command has not run; a stop arriving while one
 * is outstanding is deferred, and the start command that answers the last of them ends the service right after going
 * foreground. A newer start cancels a deferred stop, since that start wants the service running. [start] and [stop]
 * run the system call under the guard's lock, so a stop can never slip in between a start's call and its count.
 * Process-wide, like the service; a new process starts with nothing outstanding.
 */
internal class StartGuard {
    private var unanswered = 0
    private var stopDeferred = false

    /** Runs [start] (true when the system accepted the start) and counts an accepted one as unanswered. */
    @Synchronized
    fun start(start: () -> Boolean): Boolean = start().also { accepted ->
        if (accepted) {
            unanswered++
            stopDeferred = false
        }
    }

    /** Runs [stop] now when every start has been answered, otherwise defers it to the last answer. */
    @Synchronized
    fun stop(stop: () -> Unit) {
        if (unanswered > 0) stopDeferred = true else stop()
    }

    /** A start command ran (gone foreground or failed). True when a deferred stop is now due: the service ends itself. */
    @Synchronized
    fun answered(): Boolean {
        if (unanswered > 0) unanswered--
        if (unanswered > 0 || !stopDeferred) return false
        stopDeferred = false
        return true
    }
}
