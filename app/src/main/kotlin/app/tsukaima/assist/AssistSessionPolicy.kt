package app.tsukaima.assist

import app.tsukaima.data.prefs.Settings
import app.tsukaima.domain.chat.ChatItem
import app.tsukaima.domain.chat.ChatState
import app.tsukaima.domain.chat.running
import app.tsukaima.domain.voice.VoicePhase
import app.tsukaima.domain.voice.VoiceState

/**
 * Which chat the device-assistant sheet opens on: the one it used last if that was within [REUSE_WINDOW_MS]
 * (a follow-up question keeps its context), otherwise a new chat.
 */
object AssistSessionPolicy {
    const val REUSE_WINDOW_MS = 30 * 60_000L

    /** The stored session id to resume at [now] (epoch millis), or null for a new chat. */
    fun sessionToResume(settings: Settings, now: Long): String? {
        val at = settings.assistSessionAt ?: return null
        return settings.assistSessionId.takeIf { now - at < REUSE_WINDOW_MS }
    }

    /**
     * [settings] once resuming [failed] failed other than for want of a connection (the chat was deleted, or Hermes
     * changed): it is forgotten, so the next launch starts a new chat instead of failing the same way for the rest of
     * [REUSE_WINDOW_MS]. A chat remembered since is kept.
     */
    fun forget(settings: Settings, failed: String): Settings =
        if (settings.assistSessionId == failed) settings.copy(assistSessionId = null, assistSessionAt = null) else settings

    /**
     * Whether a tap on the sheet's indicator stops the running turn rather than doing nothing: on the phone voice in
     * Thinking, when that turn was running before the sheet said anything (no user message since voice started). A
     * resumed chat still busy with an earlier question would otherwise keep the mic closed until that turn ends, then
     * read its rest aloud as this question's answer.
     */
    fun tapStopsTurn(voice: VoiceState, chat: ChatState): Boolean =
        voice.live == null && voice.phase == VoicePhase.Thinking && chat.status.running &&
            chat.items.drop(voice.startIndex).none { it is ChatItem.UserMessage }
}
