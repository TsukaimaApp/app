package app.tsukaima.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import app.tsukaima.data.gateway.Frame

/** Global gateway events (`session_id: ""`, empty payload) that say a server-side list changed. */
object ServerChanges {
    /** A session was created, titled, archived, deleted, or finished a turn: the drawer list is stale. */
    const val SESSIONS = "sessions.changed"

    /** A messaging platform connected or dropped: the Status rows are stale. */
    const val PLATFORMS = "platforms.changed"

    /**
     * Pairing state moved (say someone DMed the bot and got a code): the Status pairing card is stale. Its own
     * signal because a new pairing request moves nothing [PLATFORMS] watches.
     */
    const val PAIRING = "pairing.changed"

    /** The server's cron jobs moved (an edit, or a job run by the scheduler or Run now): the Cron list is stale. */
    const val CRON = "cron.changed"
}

/** One tick per event of any of [types]. */
fun Flow<Frame.Event>.ticks(vararg types: String): Flow<Unit> = filter { it.type in types }.map { }
