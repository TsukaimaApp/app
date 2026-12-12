package app.tsukaima.domain.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [running] is what Stop applies to; [turnLive] decides whether a send is queued behind the turn
 * (`prompt.submit {queued: true}`) or interrupts it. A status dropped from [turnLive] would make a message sent while
 * a sudo, vault or connection card waits interrupt the turn.
 */
class AgentStatusTest {
    private val working = listOf(AgentStatus.Thinking("x"), AgentStatus.Tool("t"), AgentStatus.Replying)
    private val waiting = listOf(AgentStatus.Approval, AgentStatus.Question, AgentStatus.Connection) +
        SecretKind.entries.map { AgentStatus.Secret(it) }
    private val quiet = listOf(AgentStatus.Idle, AgentStatus.Compacting, AgentStatus.Stopped, AgentStatus.Offline)

    @Test
    fun `only thinking, a tool and a reply are running`() {
        working.forEach { assertTrue("$it should be running", it.running) }
        (waiting + quiet).forEach { assertFalse("$it should not be running", it.running) }
    }

    @Test
    fun `a turn is live while it runs and while it waits on the user`() {
        (working + waiting).forEach { assertTrue("$it should keep the turn live", it.turnLive) }
    }

    @Test
    fun `idle, compacting, stopped and offline have no live turn`() {
        quiet.forEach { assertFalse("$it should not keep a turn live", it.turnLive) }
    }

    @Test
    fun `a tool status names the tool`() {
        assertEquals("Running terminal", AgentStatus.Tool("terminal").label)
    }
}
