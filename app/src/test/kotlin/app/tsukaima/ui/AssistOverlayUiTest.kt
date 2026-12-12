package app.tsukaima.ui

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.tsukaima.domain.assist.ScreenAskState
import app.tsukaima.domain.chat.AgentStatus
import app.tsukaima.domain.chat.ChatState
import app.tsukaima.domain.device.DeviceChoice
import app.tsukaima.domain.device.DevicePrompt
import app.tsukaima.domain.device.DeviceRequest
import app.tsukaima.domain.voice.LiveInfo
import app.tsukaima.domain.voice.VoicePhase
import app.tsukaima.domain.voice.VoiceState
import app.tsukaima.ui.chat.ChatUiState
import app.tsukaima.ui.voice.AssistOverlay
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.robolectric.annotation.Config

/** The device-assistant sheet: what TalkBack hears, and the phone-access card it may carry. */
class AssistOverlayUiTest : ComposeUiTest() {

    private val prompt = DevicePrompt(
        DeviceRequest("r1", "health.summary", JsonObject(emptyMap()), "lease", 0.0),
        title = "Hermes wants your health data",
        tool = "Health · read",
        chips = listOf("Steps", "Heart rate", "Resting heart rate", "Sleep"),
        facts = listOf("Today", "Since Monday"),
        keys = setOf("health.read:steps", "health.read:heart_rate"),
    )

    private fun render(
        voice: VoiceState,
        prompt: DevicePrompt? = null,
        choices: MutableList<DeviceChoice> = mutableListOf(),
        screen: ScreenAskState = ScreenAskState.None,
        shot: ImageBitmap? = null,
    ) = setThemed {
        AssistOverlay(
            state = ChatUiState(chat = ChatState(status = AgentStatus.Idle), isNew = false),
            voice = voice,
            onKeyboard = {},
            onOpenApp = {},
            onTap = {},
            onDismiss = {},
            shot = shot,
            screen = screen,
            phonePrompt = prompt,
            onPhoneChoice = { choices += it },
        )
    }

    @Test
    fun `a voice error is its own live-region node, outside the indicator's merged row with the live clock`() {
        val error = "Live voice stopped: another app is using audio"
        render(VoiceState(phase = VoicePhase.Listening, live = LiveInfo("marin", 84), error = error))

        // Unmerged: the error text is a node of its own, announced politely as it appears.
        val node = compose.onNodeWithText(error, useUnmergedTree = true).assertExists().fetchSemanticsNode()
        assertEquals(LiveRegionMode.Polite, node.config.getOrNull(SemanticsProperties.LiveRegion))
        // Merged: the clickable indicator row reads the clock, and no longer the error with it.
        val row = compose.onNode(hasClickAction() and hasText("Listening · 1:24", substring = true)).fetchSemanticsNode()
        val rowText = row.config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString(" ") { it.text }
        assertFalse(rowText, error in rowText)
        compose.onNode(hasText(error) and SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)).assertExists()
    }

    @Test
    fun `a phone access request shows its compact card in the sheet, and Allow answers Once`() {
        val choices = mutableListOf<DeviceChoice>()
        render(VoiceState(phase = VoicePhase.Idle), prompt, choices)

        compose.onNodeWithText("Hermes wants your health data").assertIsDisplayed()
        compose.onNodeWithText("Deny").assertIsDisplayed()
        compose.onNodeWithText("Allow").assertIsDisplayed().performClick()
        assertEquals(listOf(DeviceChoice.Once), choices)
    }

    @Test
    fun `Deny on the sheet's card answers Deny`() {
        val choices = mutableListOf<DeviceChoice>()
        render(VoiceState(phase = VoicePhase.Idle), prompt, choices)

        compose.onNodeWithText("Deny").performClick()
        assertEquals(listOf(DeviceChoice.Deny), choices)
    }

    @Test
    fun `without a phone access request the sheet shows no card`() {
        render(VoiceState(phase = VoicePhase.Idle))

        compose.onNodeWithText("Hermes wants your health data").assertDoesNotExist()
        compose.onNodeWithText("Allow").assertDoesNotExist()
        compose.onNodeWithText("Deny").assertDoesNotExist()
    }

    @Test
    fun `with a held picture, the half-height sheet keeps the card's Allow and Deny on screen`() {
        val choices = mutableListOf<DeviceChoice>()
        render(VoiceState(phase = VoicePhase.Listening), prompt, choices, ScreenAskState.Held, ImageBitmap(40, 80))

        compose.onNodeWithText("Deny").assertIsDisplayed()
        compose.onNodeWithText("Allow").assertIsDisplayed().performClick()
        assertEquals(listOf(DeviceChoice.Once), choices)
    }

    @Test
    @Config(qualifiers = "w800dp-h360dp")
    fun `in landscape with a held picture, the half-height sheet keeps the card's Allow and Deny on screen`() {
        val choices = mutableListOf<DeviceChoice>()
        render(VoiceState(phase = VoicePhase.Listening), prompt, choices, ScreenAskState.Held, ImageBitmap(80, 40))

        compose.onNodeWithText("Deny").assertIsDisplayed()
        compose.onNodeWithText("Allow").assertIsDisplayed().performClick()
        assertEquals(listOf(DeviceChoice.Once), choices)
    }

    @Test
    fun `after a turned screen dropped the picture the sheet says so in a live-region node`() {
        render(VoiceState(phase = VoicePhase.Listening), screen = ScreenAskState.Changed)

        val line = "The screen changed. Long-press again to circle."
        val node = compose.onNodeWithText(line, useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode()
        assertEquals(LiveRegionMode.Polite, node.config.getOrNull(SemanticsProperties.LiveRegion))
    }
}
