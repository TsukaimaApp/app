package app.tsukaima

import android.app.Application
import android.app.UiModeManager
import android.os.Build
import android.util.Log
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import app.tsukaima.data.prefs.ThemeCache
import app.tsukaima.data.prefs.ThemeMode
import app.tsukaima.device.PrefsAlarmBook
import app.tsukaima.di.AppContainer
import app.tsukaima.diagnostics.Diagnostics
import app.tsukaima.notifications.Channels
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch

class TsukaimaApp : Application() {
    lateinit var container: AppContainer
        private set

    /** The Theme setting as last saved, readable before the settings load (see [ThemeCache]). */
    lateinit var themeCache: ThemeCache
        private set

    override fun onCreate() {
        super.onCreate()
        Diagnostics.install(this) // first: a crash anywhere below is recorded for the next launch
        app.tsukaima.diagnostics.BackgroundLog.note(this, "process started")
        // Before any activity: the first frame (and on Android 12+ the starting window) uses the app's theme.
        themeCache = ThemeCache(this)
        applyNightMode(themeCache.read())
        Shortcuts.publish(this)
        container = AppContainer(this)
        // Keep the cache in step with the setting. A changed theme is applied at once; on Android 12+ that recreates
        // the open activities once, as a night-mode change does.
        container.appScope.launch {
            container.settings.mapNotNull { it?.theme }.distinctUntilChanged().collect { mode ->
                if (themeCache.write(mode)) applyNightMode(mode)
            }
        }
        Channels.register(this)
        container.notifications.start()
        // Shared copies a chat never took (the app was killed, or the share was never opened) go after 24 h.
        container.appScope.launch(Dispatchers.IO) {
            try {
                container.sharedFiles.prune()
            } catch (e: Exception) {
                Log.w("Tsukaima", "pruning shared files failed", e)
            }
        }
        // Alarms Hermes set are re-armed at every start, not only after a reboot: before Android 15 a force-stop
        // drops them from AlarmManager and nothing else tells the app (see PrefsAlarmBook.rescheduleAll).
        container.appScope.launch(Dispatchers.IO) {
            try {
                PrefsAlarmBook(this@TsukaimaApp).rescheduleAll(afterBoot = false)
            } catch (e: Exception) {
                Log.w("Tsukaima", "re-arming phone alarms failed", e)
            }
        }
        // Poll and hold the gateway while some activity is started: the process lifecycle's ON_STOP is
        // debounced across configuration changes, so a rotation does not drop the connection. On ON_STOP the
        // connection is handed to GatewayService (same socket, slower poll) when BackgroundPolicy allows,
        // else stopped; see BackgroundController.
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) = container.background.onForeground()
                override fun onStop(owner: LifecycleOwner) {
                    container.background.onBackground()
                }
            },
        )
    }

    /**
     * Hands [mode] to the system as this app's night mode (Android 12+; the system keeps it across restarts). Older
     * versions have no per-app night mode: there MainActivity's first frame still draws with the cached theme.
     */
    private fun applyNightMode(mode: ThemeMode) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        try {
            getSystemService(UiModeManager::class.java)?.setApplicationNightMode(ThemeCache.nightMode(mode))
        } catch (e: RuntimeException) {
            Log.w("Tsukaima", "setting the app's night mode failed", e)
        }
    }
}
