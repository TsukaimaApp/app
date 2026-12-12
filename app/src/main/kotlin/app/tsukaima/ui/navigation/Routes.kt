package app.tsukaima.ui.navigation

import android.net.Uri

/**
 * Navigation destinations. [path] is the NavHost route pattern; destinations with arguments also offer a
 * builder for the concrete route.
 */
sealed class Route(val path: String) {
    data object Onboarding : Route("onboarding")
    data object Status : Route("status")

    /** A chat. `session` is the stored Hermes session id; absent means a new chat. */
    data object Chat : Route("chat?$ARG_SESSION={$ARG_SESSION}&$ARG_VOICE={$ARG_VOICE}") {
        /** [voice]: the chat opens with voice mode starting (the Voice shortcut, the widget's mic). */
        fun create(session: String? = null, voice: Boolean = false): String = when {
            session != null -> "chat?$ARG_SESSION=${Uri.encode(session)}"
            voice -> "chat?$ARG_VOICE=true"
            else -> "chat"
        }
    }

    data object Cron : Route("cron")

    /** Cron job editor. `id` absent means a new job. */
    data object CronEdit : Route("cron/edit?$ARG_ID={$ARG_ID}") {
        fun create(id: String? = null): String = if (id == null) "cron/edit" else "cron/edit?$ARG_ID=${Uri.encode(id)}"
    }

    data object Settings : Route("settings")
    data object Logs : Route("logs")

    companion object {
        const val ARG_SESSION = "session"
        const val ARG_ID = "id"
        const val ARG_VOICE = "voice"

        /**
         * A chat entry's `savedStateHandle` key: the stored session the chat has bound since it opened. A new chat's
         * [ARG_SESSION] stays null for the entry's life, so this is what says which conversation it shows; it is
         * saved with the back stack, so after process death the entry resumes that session instead of starting another.
         */
        const val KEY_BOUND_SESSION = "boundSession"
    }
}
