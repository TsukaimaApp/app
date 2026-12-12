package app.tsukaima.domain.voice

import app.tsukaima.domain.chat.AgentStatus
import app.tsukaima.domain.chat.SecretKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * [voicePhase] shows every request card that waits for the user ([app.tsukaima.domain.chat.awaitsUser]) as
 * [VoicePhase.Approval], whatever the mode, mute, listening and speaking flags say: a waiting request wins over speech.
 * Before sm-b13 the phone voice used its own copy of the set without a connection card, so a pending
 * `connection.request` showed Idle with "Tap to speak" instead of "Waiting for a connection".
 */
class VoicePhaseAwaitsUserTest {
    private val flags = listOf(true, false)

    private fun forEveryCombination(check: (VoiceMode, Boolean, Boolean, Boolean) -> Unit) {
        for (mode in VoiceMode.entries) for (muted in flags) for (listening in flags) for (speaking in flags) {
            check(mode, muted, listening, speaking)
        }
    }

    @Test
    fun `a pending connection request shows the approval phase in both modes, muted, listening or speaking`() {
        forEveryCombination { mode, muted, listening, speaking ->
            assertEquals(
                "$mode muted=$muted listening=$listening speaking=$speaking",
                VoicePhase.Approval,
                voicePhase(mode, muted, listening, speaking, AgentStatus.Connection),
            )
        }
    }

    @Test
    fun `an approval, a question and every masked prompt still show the approval phase`() {
        val waiting = listOf(AgentStatus.Approval, AgentStatus.Question) + SecretKind.entries.map { AgentStatus.Secret(it) }
        for (status in waiting) forEveryCombination { mode, muted, listening, speaking ->
            assertEquals(
                "$status $mode muted=$muted listening=$listening speaking=$speaking",
                VoicePhase.Approval,
                voicePhase(mode, muted, listening, speaking, status),
            )
        }
    }

    @Test
    fun `idle, offline and compacting never show the approval phase`() {
        for (status in listOf(AgentStatus.Idle, AgentStatus.Offline, AgentStatus.Compacting)) {
            forEveryCombination { mode, muted, listening, speaking ->
                assertNotEquals(
                    "$status $mode muted=$muted listening=$listening speaking=$speaking",
                    VoicePhase.Approval,
                    voicePhase(mode, muted, listening, speaking, status),
                )
            }
        }
    }
}
