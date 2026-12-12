package app.tsukaima.ui.chat.components

import app.tsukaima.domain.chat.TranscriptRow
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [stepsText] is a folded turn's line and its TalkBack description: the step count, the tool count only when some but
 * not all steps were tools, and the failures only when there were any, joined by " · ".
 */
class StepsTextTest {
    private fun text(count: Int, tools: Int, failed: Int) =
        stepsText(TranscriptRow.Steps("k", count, tools, failed, open = false))

    @Test
    fun `one step that is a tool is just 1 step`() {
        assertEquals("1 step", text(1, 1, 0))
    }

    @Test
    fun `steps without tools are only counted`() {
        assertEquals("2 steps", text(2, 0, 0))
    }

    @Test
    fun `when every step is a tool the tool count is left out`() {
        assertEquals("3 steps", text(3, 3, 0))
    }

    @Test
    fun `some tools among the steps are counted`() {
        assertEquals("4 steps · 2 tools", text(4, 2, 0))
    }

    @Test
    fun `a single tool and a failure are both shown, in that order`() {
        assertEquals("3 steps · 1 tool · 1 failed", text(3, 1, 1))
    }

    @Test
    fun `failures show even when every step is a tool`() {
        assertEquals("5 steps · 2 failed", text(5, 5, 2))
    }
}
