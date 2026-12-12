package app.tsukaima.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import app.tsukaima.ui.chat.components.Composer
import app.tsukaima.ui.components.ButtonSize
import app.tsukaima.ui.components.Chip
import app.tsukaima.ui.components.IconButton44
import app.tsukaima.ui.components.IconName
import app.tsukaima.ui.components.SecondaryButton
import app.tsukaima.ui.components.TsukaimaSwitch
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D4: every tappable control keeps its 44dp look but takes 48dp of room (Android's touch minimum), so a touch
 * lands on the control it is drawn over and not on its neighbour. Compose already widens a small clickable's
 * touch bounds to 48dp, but without the reserved room two adjacent 44dp controls share the overlap; these tests
 * check the room itself and that the drawn control did not grow.
 */
class TouchTargetUiTest : ComposeUiTest() {

    private fun assertTakesRoom(content: @Composable () -> Unit) {
        setThemed { Box(Modifier.testTag("room")) { content() } }
        compose.onNodeWithTag("room").assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun `an icon button takes 48dp of room`() = assertTakesRoom { IconButton44(IconName.MoreVert, "More", {}) }

    @Test
    fun `a clickable chip takes 48dp of room`() = assertTakesRoom { Chip("Default", onClick = {}) }

    @Test
    fun `a switch takes 48dp of room`() = assertTakesRoom { TsukaimaSwitch(checked = true, onCheckedChange = {}) }

    @Test
    fun `a small button takes 48dp of room`() = assertTakesRoom { SecondaryButton("Stop", {}, size = ButtonSize.Sm) }

    @Test
    fun `the composer's send button takes 48dp of room around its 44dp circle`() {
        setThemed { Composer("Restart the agent", {}, {}, {}, enabled = true) }

        // The clickable node is the 44dp circle's wrapper; its layout node is the room it takes in the row.
        val send = compose.onNodeWithContentDescription("Send")
        send.assertWidthIsEqualTo(44.dp).assertHeightIsEqualTo(44.dp)
        val room = send.fetchSemanticsNode().layoutInfo
        val minPx = with(compose.density) { 48.dp.roundToPx() }
        assertTrue("send takes ${room.width}x${room.height}px of room, want >= $minPx", room.width >= minPx && room.height >= minPx)
    }

    @Test
    fun `two icon buttons side by side have touch areas that do not overlap`() {
        setThemed {
            Row {
                IconButton44(IconName.ArrowDownward, "Next match", {})
                IconButton44(IconName.ArrowUpward, "Previous match", {})
            }
        }

        val next = compose.onNodeWithContentDescription("Next match").fetchSemanticsNode().touchBoundsInRoot
        val previous = compose.onNodeWithContentDescription("Previous match").fetchSemanticsNode().touchBoundsInRoot
        val minPx = with(compose.density) { 48.dp.toPx() } - 0.5f
        assertTrue("next is ${next.width}x${next.height}px", next.width >= minPx && next.height >= minPx)
        assertTrue("previous is ${previous.width}x${previous.height}px", previous.width >= minPx && previous.height >= minPx)
        assertTrue("next ends at ${next.right}, previous starts at ${previous.left}", next.right <= previous.left + 0.5f)
    }

    @Test
    fun `the icon button and switch still draw at 44dp and a passive chip keeps its height`() {
        setThemed {
            Row {
                IconButton44(IconName.MoreVert, "More", {})
                // No tag on the switch: a caller's modifier sits outside the room and would report 48dp.
                TsukaimaSwitch(checked = false, onCheckedChange = {})
                Box(Modifier.testTag("passive")) { Chip("Read only", onClick = null) }
            }
        }

        compose.onNodeWithContentDescription("More").assertWidthIsEqualTo(44.dp).assertHeightIsEqualTo(44.dp)
        compose.onNode(isToggleable()).assertWidthIsEqualTo(44.dp).assertHeightIsEqualTo(44.dp)
        compose.onNodeWithTag("passive").assertHeightIsEqualTo(44.dp)
    }
}
