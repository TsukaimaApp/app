package app.tsukaima.data.prefs

import android.app.UiModeManager
import android.content.Context
import android.content.SharedPreferences
import app.tsukaima.domain.assist.AssistModel
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

enum class ThemeMode { Warm, Dark, System }

/**
 * The Theme setting, mirrored into a plain [SharedPreferences] file so the app can read it synchronously at process
 * start. [SettingsStore] is a DataStore that loads asynchronously, so the first frame of a cold start used to follow
 * the phone's night mode and then flip to the chosen theme. [app.tsukaima.TsukaimaApp] reads this cache before any
 * activity starts and hands it to the system as the app's night mode ([nightMode], Android 12+, which also themes the
 * starting window), and MainActivity draws with it until the settings load. The DataStore stays the source of truth:
 * the app writes this cache each time the loaded theme differs from it. A missing or unknown value is [ThemeMode.System].
 */
class ThemeCache(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun read(): ThemeMode = parse(prefs.getString(KEY, null))

    /** Saves [mode]; true when it differed from the cached theme (the caller then applies the new night mode). */
    fun write(mode: ThemeMode): Boolean {
        if (read() == mode) return false
        prefs.edit().putString(KEY, mode.name).apply()
        return true
    }

    companion object {
        private const val FILE = "theme_cache"
        private const val KEY = "theme"

        fun parse(name: String?): ThemeMode = ThemeMode.entries.firstOrNull { it.name == name } ?: ThemeMode.System

        /**
         * The [UiModeManager.setApplicationNightMode] value for [mode]. System maps to `MODE_NIGHT_AUTO`, which clears
         * the app's override, so the app keeps following the phone (and `isSystemInDarkTheme` reports the phone's mode).
         */
        fun nightMode(mode: ThemeMode): Int = when (mode) {
            ThemeMode.Warm -> UiModeManager.MODE_NIGHT_NO
            ThemeMode.Dark -> UiModeManager.MODE_NIGHT_YES
            ThemeMode.System -> UiModeManager.MODE_NIGHT_AUTO
        }
    }
}

/**
 * Where voice mode runs, both ways: [Phone] = the platform recogniser (live partials) and text-to-speech engine
 * (voice language setting); [Server] = each utterance uploaded to Hermes' `/api/audio/transcribe` relay and each reply
 * sentence synthesised by its `/api/audio/speak` (its configured STT and TTS and their language settings), played here.
 */
enum class VoiceProcessing { Phone, Server }

/**
 * Which kinds of notification the app posts (Settings → Notifications); all on by default. Android's own channel
 * switches still apply on top. [alerts] covers the gateway going down and a cron job failing.
 */
data class NotificationPrefs(
    /** Approvals, questions (`clarify`) and password/secret prompts. */
    val approvals: Boolean = true,
    val pairing: Boolean = true,
    /** "Hermes finished the task" when a reply completes while the app is in the background. */
    val replies: Boolean = true,
    val alerts: Boolean = true,
) {
    /** False when every kind is off: nothing would be posted, so the app does not stay connected in the background. */
    val anyOn: Boolean get() = approvals || pairing || replies || alerts
}

data class Settings(
    val serverUrl: String = "",
    val username: String = "",
    val profile: String = "default",
    val model: String? = null,
    /** Provider slug of [model] (`model.options`); sent with it so the server routes the model correctly. */
    val modelProvider: String? = null,
    val workspace: String? = null,
    val theme: ThemeMode = ThemeMode.System,
    val materialYou: Boolean = false,
    val lastSessionId: String? = null,
    val onboarded: Boolean = false,
    /** Whether the app has already asked for `POST_NOTIFICATIONS` (asked once, after onboarding). */
    val askedNotifications: Boolean = false,
    val notifications: NotificationPrefs = NotificationPrefs(),
    /** Stored id of the chat the device-assistant sheet last used; resumed for a while ([assistSessionAt]). */
    val assistSessionId: String? = null,
    /** When [assistSessionId] was last used, epoch millis. */
    val assistSessionAt: Long? = null,
    /**
     * BCP-47 tag (`pl-PL`, `en-US`) for both speech recognition and text-to-speech in voice mode; null follows the
     * system default.
     */
    val voiceLanguage: String? = null,
    /** Where voice mode recognises speech and speaks replies; read when a voice session opens. */
    val voiceProcessing: VoiceProcessing = VoiceProcessing.Phone,
    /** Use the server's GPT-Live voice engine when it reports one; off keeps the phone/server chained loop. */
    val liveVoice: Boolean = true,
    /**
     * Stored id of the chat that last bound a stored session (cleared when that session is deleted from it): where
     * "Continue last chat" on the share card goes; null skips the card.
     */
    val lastChatId: String? = null,
    /**
     * How long a message written offline waits to be sent by itself, in minutes; after that it goes back to the
     * composer as a draft. 0 = offline messages are never sent by themselves.
     */
    val offlineSendMinutes: Int = DEFAULT_OFFLINE_SEND_MINUTES,
    /** The app opens only after the phone's fingerprint, face or screen lock ([app.tsukaima.security.AppLock]). */
    val appLock: Boolean = false,
    /** How long the app may be off the screen before it locks again, in seconds; 0 = at once. */
    val appLockAfterSeconds: Int = DEFAULT_APP_LOCK_AFTER_SECONDS,
    /** The assistant sheet's own model; null = the model new chats use. Never applied outside the sheet. */
    val assistModel: AssistModel? = null,
    /** On the assistant gesture, hold a picture of the screen for the user to circle or ask about. Off by default. */
    val readScreen: Boolean = false,
) {
    companion object {
        const val DEFAULT_OFFLINE_SEND_MINUTES = 10
        const val DEFAULT_APP_LOCK_AFTER_SECONDS = 60
    }
}

class SettingsStore(private val dataStore: DataStore<Preferences>) {
    val settings: Flow<Settings> = dataStore.data.map { it.toSettings() }

    suspend fun update(block: (Settings) -> Settings) {
        dataStore.edit { prefs ->
            val next = block(prefs.toSettings())
            prefs[SERVER_URL] = next.serverUrl
            prefs[USERNAME] = next.username
            prefs[PROFILE] = next.profile
            prefs.putOrRemove(MODEL, next.model)
            prefs.putOrRemove(MODEL_PROVIDER, next.modelProvider)
            prefs.putOrRemove(WORKSPACE, next.workspace)
            prefs[THEME] = next.theme.name
            prefs[MATERIAL_YOU] = next.materialYou
            prefs.putOrRemove(LAST_SESSION_ID, next.lastSessionId)
            prefs[ONBOARDED] = next.onboarded
            prefs[ASKED_NOTIFICATIONS] = next.askedNotifications
            prefs[NOTIFY_APPROVALS] = next.notifications.approvals
            prefs[NOTIFY_PAIRING] = next.notifications.pairing
            prefs[NOTIFY_REPLIES] = next.notifications.replies
            prefs[NOTIFY_ALERTS] = next.notifications.alerts
            prefs.putOrRemove(ASSIST_SESSION_ID, next.assistSessionId)
            if (next.assistSessionAt == null) prefs.remove(ASSIST_SESSION_AT) else prefs[ASSIST_SESSION_AT] = next.assistSessionAt
            prefs.putOrRemove(VOICE_LANGUAGE, next.voiceLanguage)
            prefs[VOICE_PROCESSING] = next.voiceProcessing.name
            prefs[LIVE_VOICE] = next.liveVoice
            prefs.putOrRemove(LAST_CHAT_ID, next.lastChatId)
            prefs[OFFLINE_SEND_MINUTES] = next.offlineSendMinutes
            prefs[APP_LOCK] = next.appLock
            prefs[APP_LOCK_AFTER] = next.appLockAfterSeconds
            prefs.putOrRemove(ASSIST_MODEL, next.assistModel?.model)
            prefs.putOrRemove(ASSIST_MODEL_PROVIDER, next.assistModel?.provider)
            prefs[READ_SCREEN] = next.readScreen
            prefs.remove(LEGACY_VOICE_OUTPUT) // never shipped; its choice is not carried over
        }
    }

    private fun androidx.datastore.preferences.core.MutablePreferences.putOrRemove(
        key: Preferences.Key<String>,
        value: String?,
    ) {
        if (value == null) remove(key) else this[key] = value
    }

    private fun Preferences.toSettings(): Settings {
        val defaults = Settings()
        return Settings(
            serverUrl = this[SERVER_URL] ?: defaults.serverUrl,
            username = this[USERNAME] ?: defaults.username,
            profile = this[PROFILE] ?: defaults.profile,
            model = this[MODEL],
            modelProvider = this[MODEL_PROVIDER],
            workspace = this[WORKSPACE],
            theme = this[THEME]?.let { name -> ThemeMode.entries.firstOrNull { it.name == name } }
                ?: defaults.theme,
            materialYou = this[MATERIAL_YOU] ?: defaults.materialYou,
            lastSessionId = this[LAST_SESSION_ID],
            onboarded = this[ONBOARDED] ?: defaults.onboarded,
            askedNotifications = this[ASKED_NOTIFICATIONS] ?: defaults.askedNotifications,
            notifications = NotificationPrefs(
                approvals = this[NOTIFY_APPROVALS] ?: defaults.notifications.approvals,
                pairing = this[NOTIFY_PAIRING] ?: defaults.notifications.pairing,
                replies = this[NOTIFY_REPLIES] ?: defaults.notifications.replies,
                alerts = this[NOTIFY_ALERTS] ?: defaults.notifications.alerts,
            ),
            assistSessionId = this[ASSIST_SESSION_ID],
            assistSessionAt = this[ASSIST_SESSION_AT],
            voiceLanguage = this[VOICE_LANGUAGE],
            // 0.7.x stored only the recognition choice; it decides until the new key is written.
            voiceProcessing = (this[VOICE_PROCESSING] ?: this[LEGACY_VOICE_RECOGNITION])
                ?.let { name -> VoiceProcessing.entries.firstOrNull { it.name == name } }
                ?: defaults.voiceProcessing,
            liveVoice = this[LIVE_VOICE] ?: defaults.liveVoice,
            lastChatId = this[LAST_CHAT_ID],
            offlineSendMinutes = this[OFFLINE_SEND_MINUTES] ?: defaults.offlineSendMinutes,
            appLock = this[APP_LOCK] ?: defaults.appLock,
            appLockAfterSeconds = this[APP_LOCK_AFTER] ?: defaults.appLockAfterSeconds,
            assistModel = this[ASSIST_MODEL]?.let { AssistModel(it, this[ASSIST_MODEL_PROVIDER]) },
            readScreen = this[READ_SCREEN] ?: defaults.readScreen,
        )
    }

    private companion object {
        val SERVER_URL = stringPreferencesKey("server_url")
        val USERNAME = stringPreferencesKey("username")
        val PROFILE = stringPreferencesKey("profile")
        val MODEL = stringPreferencesKey("model")
        val MODEL_PROVIDER = stringPreferencesKey("model_provider")
        val WORKSPACE = stringPreferencesKey("workspace")
        val THEME = stringPreferencesKey("theme")
        val MATERIAL_YOU = booleanPreferencesKey("material_you")
        val LAST_SESSION_ID = stringPreferencesKey("last_session_id")
        val ONBOARDED = booleanPreferencesKey("onboarded")
        val ASKED_NOTIFICATIONS = booleanPreferencesKey("asked_notifications")
        val NOTIFY_APPROVALS = booleanPreferencesKey("notify_approvals")
        val NOTIFY_PAIRING = booleanPreferencesKey("notify_pairing")
        val NOTIFY_REPLIES = booleanPreferencesKey("notify_replies")
        val NOTIFY_ALERTS = booleanPreferencesKey("notify_alerts")
        val ASSIST_SESSION_ID = stringPreferencesKey("assist_session_id")
        val ASSIST_SESSION_AT = longPreferencesKey("assist_session_at")
        val VOICE_LANGUAGE = stringPreferencesKey("voice_language")
        val VOICE_PROCESSING = stringPreferencesKey("voice_processing")
        val LIVE_VOICE = booleanPreferencesKey("live_voice")
        val LAST_CHAT_ID = stringPreferencesKey("last_chat_id")
        val OFFLINE_SEND_MINUTES = intPreferencesKey("offline_send_minutes")
        val APP_LOCK = booleanPreferencesKey("app_lock")
        val APP_LOCK_AFTER = intPreferencesKey("app_lock_after_seconds")
        val ASSIST_MODEL = stringPreferencesKey("assist_model")
        val ASSIST_MODEL_PROVIDER = stringPreferencesKey("assist_model_provider")
        val READ_SCREEN = booleanPreferencesKey("read_screen")

        /** 0.7.x's "Speech recognition" setting (`Phone`/`Server`): read only while [VOICE_PROCESSING] is unset. */
        val LEGACY_VOICE_RECOGNITION = stringPreferencesKey("voice_recognition")

        /** The unreleased separate speech output setting: removed on the next write. */
        val LEGACY_VOICE_OUTPUT = stringPreferencesKey("voice_output")
    }
}
