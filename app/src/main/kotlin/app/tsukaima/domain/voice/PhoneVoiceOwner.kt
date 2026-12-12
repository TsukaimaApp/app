package app.tsukaima.domain.voice

/**
 * Who runs the phone voice engine ([VoiceController]) in this process: at most one owner at a time. The in-app voice
 * screen and the assistant sheet are separate chats, each with its own controller and recogniser, but every
 * controller speaks through the one shared speech output; two at once would talk over each other and each stop the
 * other's speech. So the newest open wins: [claim] hands the engine to its owner and the previous holder's
 * `onTakenOver` closes that older voice session, the same way leaving its screen does.
 *
 * A holder, not a step machine: one nullable owner, swapped under a lock. [Process] is the app's instance; tests build
 * their own.
 *
 * Threading: thread-safe. The takeover callback runs on the claimer's thread, after the swap and outside the lock,
 * so the old owner's close may call [release] from inside it (a no-op then: it no longer holds the claim). In the
 * app that thread is Main for every owner (both chats run on Main-immediate).
 *
 * Known edge, left as is: an in-app open that is still waiting for the live probe, or that falls back to the phone
 * engine after a failed live start, claims when it gets there. If the assistant sheet opened phone voice in between,
 * the older gesture wins and the sheet closes with its usual "Voice ended". Still only one phone voice runs.
 */
class PhoneVoiceOwner {
    private val lock = Any()
    private var holder: Any? = null
    private var holderTakenOver: (() -> Unit)? = null

    /**
     * Makes [owner] the holder. If another owner held the claim, its `onTakenOver` runs once, before this returns,
     * so its controller has stopped (and let go of the speech output) before [owner] starts one. A re-claim by the
     * holder only replaces its callback.
     */
    fun claim(owner: Any, onTakenOver: () -> Unit) {
        val previous = synchronized(lock) {
            val old = holderTakenOver.takeIf { holder != null && holder !== owner }
            holder = owner
            holderTakenOver = onTakenOver
            old
        }
        previous?.invoke()
    }

    /** [owner] let go of the phone engine. Ignored unless it still holds the claim, so a stale release frees nothing. */
    fun release(owner: Any) {
        synchronized(lock) {
            if (holder !== owner) return
            holder = null
            holderTakenOver = null
        }
    }

    companion object {
        /** The process-wide owner every chat's phone voice claims. */
        val Process = PhoneVoiceOwner()

        /**
         * The process-wide owner every chat's live voice (GPT-Live) claims, apart from [Process]: the same newest-wins
         * rule for the other engine (D11). Two live sessions at once would each hold the mic and bill their own
         * minutes, so the assistant sheet's live open ends the in-app one (and the other way round), through the
         * older chat's usual close: `session.close`, then its service is released once the session has closed.
         * Known edge, left as is, as for [Process]: an in-app open still waiting for the live probe claims when the
         * probe answers, so a sheet that opened live voice in between is the one closed.
         */
        val Live = PhoneVoiceOwner()
    }
}
