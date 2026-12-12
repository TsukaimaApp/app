package app.tsukaima.assist

import app.tsukaima.data.prefs.Settings
import app.tsukaima.domain.chat.AgentStatus
import app.tsukaima.domain.chat.ChatItem
import app.tsukaima.domain.chat.ChatState
import app.tsukaima.domain.voice.LiveInfo
import app.tsukaima.domain.voice.VoicePhase
import app.tsukaima.domain.voice.VoiceState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistSessionPolicyTest {
    @Test
    fun reusesWithinThirtyMinutes() = assertEquals(
        "s1",
        AssistSessionPolicy.sessionToResume(Settings(assistSessionId = "s1", assistSessionAt = 1_000_000L), now = 1_000_000L + 29 * 60_000L),
    )

    @Test
    fun startsFreshAfterThirtyMinutes() = assertNull(
        AssistSessionPolicy.sessionToResume(Settings(assistSessionId = "s1", assistSessionAt = 1_000_000L), now = 1_000_000L + 31 * 60_000L),
    )

    @Test
    fun noSessionWithoutATimestamp() = assertNull(AssistSessionPolicy.sessionToResume(Settings(assistSessionId = "s1"), now = 5L))

    @Test
    fun aChatThatFailedToResumeIsForgottenSoTheNextLaunchStartsANewOne() {
        val remembered = Settings(assistSessionId = "s1", assistSessionAt = 1_000_000L)
        val forgotten = AssistSessionPolicy.forget(remembered, failed = "s1")
        assertNull(forgotten.assistSessionId)
        assertNull(forgotten.assistSessionAt)
        assertNull(AssistSessionPolicy.sessionToResume(forgotten, now = 1_000_000L + 60_000L))
        // A chat remembered since the failed one is kept.
        assertEquals(remembered, AssistSessionPolicy.forget(remembered, failed = "s0"))
    }

    private val earlier = listOf(ChatItem.UserMessage("u0", "research it and summarise"))
    private fun thinking(startIndex: Int = earlier.size, live: LiveInfo? = null) =
        VoiceState(phase = VoicePhase.Thinking, startIndex = startIndex, live = live)

    @Test
    fun aTapStopsATurnTheResumedChatWasStillRunning() {
        val busy = ChatState(items = earlier, status = AgentStatus.Thinking("flair"))
        assertTrue(AssistSessionPolicy.tapStopsTurn(thinking(), busy))
    }

    @Test
    fun aTapDoesNotStopTheTurnAskedInTheSheetOrOnTheLiveVoiceOrWhileIdle() {
        val asked = ChatState(items = earlier + ChatItem.UserMessage("u1", "and the weather"), status = AgentStatus.Thinking("flair"))
        assertFalse(AssistSessionPolicy.tapStopsTurn(thinking(), asked))
        val busy = ChatState(items = earlier, status = AgentStatus.Thinking("flair"))
        assertFalse(AssistSessionPolicy.tapStopsTurn(thinking(live = LiveInfo("live", 0)), busy))
        assertFalse(AssistSessionPolicy.tapStopsTurn(thinking().copy(phase = VoicePhase.Speaking), busy))
        assertFalse(AssistSessionPolicy.tapStopsTurn(thinking(), busy.copy(status = AgentStatus.Idle)))
    }
}
