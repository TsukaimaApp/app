package app.tsukaima.ui.chat.components

import org.junit.Assert.assertEquals
import org.junit.Test

class ComposerActionTest {
    @Test fun emptyFieldOffersVoice() = assertEquals(ComposerAction.Voice, composerAction("", false, true, false, true))
    @Test fun textSwapsToSend() = assertEquals(ComposerAction.Send, composerAction("hi", false, true, false, true))
    @Test fun attachmentsSwapToSend() = assertEquals(ComposerAction.Send, composerAction("", true, true, false, true))
    @Test fun runningIsStop() = assertEquals(ComposerAction.Stop, composerAction("", false, true, true, true))
    @Test fun runningWithTextAlsoSendsWhenDone() =
        assertEquals(ComposerAction.StopAndMore, composerAction("hi", false, true, true, true))
    @Test fun aWaitingTurnWithTextSendsWhenDone() =
        assertEquals(ComposerAction.More, composerAction("hi", false, true, false, true, turnLive = true))
    @Test fun aWaitingTurnWithNothingToSendOffersVoice() =
        assertEquals(ComposerAction.Voice, composerAction("", false, true, false, true, turnLive = true))
    @Test fun runningWithAttachmentsAlsoSendsWhenDone() =
        assertEquals(ComposerAction.StopAndMore, composerAction(" ", true, true, true, false))
    @Test fun noVoiceHandlerIsSend() = assertEquals(ComposerAction.Send, composerAction("", false, true, false, false))
    @Test fun editingNeverSendsWhenDone() {
        assertEquals(ComposerAction.Stop, composerAction("fixed", false, true, true, true, editing = true))
        assertEquals(ComposerAction.Send, composerAction("fixed", false, true, false, true, turnLive = true, editing = true))
    }
    @Test fun disabledIsSend() = assertEquals(ComposerAction.Send, composerAction("", false, false, false, true))
    @Test fun aChipThatCannotBeSentYetOffersNoMoreDuringATurn() {
        // Only an uploading (or failed) chip, no text: the ways to send are empty, so More would open nothing.
        assertEquals(ComposerAction.Stop, composerAction("", true, true, true, true, hasSendItems = false))
        assertEquals(ComposerAction.Send, composerAction("", true, true, false, true, turnLive = true, hasSendItems = false))
    }
    @Test fun moreFollowsTheWaysToSend() {
        assertEquals(ComposerAction.StopAndMore, composerAction("", true, true, true, true, hasSendItems = true))
        assertEquals(ComposerAction.More, composerAction("", true, true, false, true, turnLive = true, hasSendItems = true))
        assertEquals(ComposerAction.Stop, composerAction("hi", false, true, true, true, hasSendItems = false))
    }
}
