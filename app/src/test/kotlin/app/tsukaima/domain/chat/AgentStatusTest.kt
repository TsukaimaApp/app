package app.tsukaima.domain.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [running] is what Stop applies to; [turnLive] decides whether a send is queued behind the turn
 * (`prompt.submit {queued: true}`) or interrupts it. A status dropped from [turnLive] would make a message sent while
 * a sudo, vault or connection card waits interrupt the turn. [awaitsUser] is the request-card half of [turnLive]: the
 * phone voice phase and live voice show it as waiting, and a connection card counts (sm-b13).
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

    /** One row per status: whether it is [running], whether it [awaitsUser], and whether its turn is [turnLive]. */
    private data class Row(val status: AgentStatus, val running: Boolean, val awaitsUser: Boolean, val turnLive: Boolean)

    /**
     * The expected row for [status]. Exhaustive with no `else`, so a new status does not compile until it has a row
     * here and a sample in [every].
     */
    private fun expected(status: AgentStatus): Row = when (status) {
        AgentStatus.Idle -> Row(status, running = false, awaitsUser = false, turnLive = false)
        is AgentStatus.Thinking -> Row(status, running = true, awaitsUser = false, turnLive = true)
        is AgentStatus.Tool -> Row(status, running = true, awaitsUser = false, turnLive = true)
        AgentStatus.Replying -> Row(status, running = true, awaitsUser = false, turnLive = true)
        AgentStatus.Approval -> Row(status, running = false, awaitsUser = true, turnLive = true)
        AgentStatus.Question -> Row(status, running = false, awaitsUser = true, turnLive = true)
        is AgentStatus.Secret -> Row(status, running = false, awaitsUser = true, turnLive = true)
        AgentStatus.Connection -> Row(status, running = false, awaitsUser = true, turnLive = true)
        AgentStatus.Compacting -> Row(status, running = false, awaitsUser = false, turnLive = false)
        AgentStatus.Stopped -> Row(status, running = false, awaitsUser = false, turnLive = false)
        AgentStatus.Offline -> Row(status, running = false, awaitsUser = false, turnLive = false)
    }

    /** Every status, with every [SecretKind]. */
    private val every = working + waiting + quiet

    @Test
    fun `every status projects running, awaitsUser and turnLive as the table says`() {
        assertEquals("one sample of each of the 11 statuses", 11, every.map { it::class }.toSet().size)
        assertEquals("every secret kind", SecretKind.entries.toSet(), every.filterIsInstance<AgentStatus.Secret>().map { it.kind }.toSet())
        for (status in every) {
            val row = expected(status)
            assertEquals("$status running", row.running, status.running)
            assertEquals("$status awaitsUser", row.awaitsUser, status.awaitsUser)
            assertEquals("$status turnLive", row.turnLive, status.turnLive)
            assertEquals("$status turnLive is running or awaitsUser", status.running || status.awaitsUser, status.turnLive)
        }
    }

    @Test
    fun `a request card of any kind, a connection included, waits for the user`() {
        waiting.forEach { assertTrue("$it should wait for the user", it.awaitsUser) }
        (working + quiet).forEach { assertFalse("$it should not wait for the user", it.awaitsUser) }
    }

    @Test
    fun `a tool status names the tool`() {
        assertEquals("Running terminal", AgentStatus.Tool("terminal").label)
    }
}
