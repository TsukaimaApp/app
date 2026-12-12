package app.tsukaima.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.performClick
import app.tsukaima.ui.components.SectionLabel
import app.tsukaima.ui.components.TsukaimaRow
import app.tsukaima.ui.components.TsukaimaSwitch
import org.junit.Assert.assertEquals
import org.junit.Test

class SwitchRowSemanticsUiTest : ComposeUiTest() {

    private val isSwitch = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)

    @Test
    fun `a switch row is one labelled Switch stop that carries the on-off state and toggles on tap`() {
        setThemed {
            var on by remember { mutableStateOf(true) }
            TsukaimaRow(
                title = "Lock Tsukaima",
                trailing = { TsukaimaSwitch(on, { on = it }) },
                onClick = { on = !on },
                checked = on,
            )
        }

        // The merged tree is what TalkBack walks; the unmerged one still lists the cleared inner switch.
        compose.onAllNodes(isSwitch).assertCountEquals(1)
        val row = compose.onNode(isSwitch and isToggleable() and hasText("Lock Tsukaima"))
        row.assertIsOn()
        row.performClick()
        row.assertIsOff()
    }

    @Test
    fun `a section label is a heading and a long-pressable row names its menu`() {
        setThemed {
            SectionLabel("Status")
            TsukaimaRow(title = "Nightly backup", onClick = {}, onLongClick = {})
        }

        compose.onNode(isHeading() and hasText("STATUS")).assertExists()
        val longClick = compose.onNode(hasText("Nightly backup")).fetchSemanticsNode().config[SemanticsActions.OnLongClick]
        assertEquals("More options", longClick.label)
    }
}
