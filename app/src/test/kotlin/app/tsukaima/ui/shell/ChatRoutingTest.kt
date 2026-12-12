package app.tsukaima.ui.shell

import app.tsukaima.ui.navigation.Route
import app.tsukaima.ui.navigation.startVoiceNow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which conversation the shell takes the current screen to show, and so whether a notification tap, the widget's
 * top row or a drawer tap may replace it. A chat opened as new has no session in its route for its whole life; the
 * session it bound since lives on its back-stack entry.
 */
class ChatRoutingTest {
    private val chat = Route.Chat.path

    @Test
    fun aNewChatThatHasBoundASessionCountsAsThatSessionAlreadyOpen() {
        // The live-voice notification and the widget's top row ask for the last session, which is this new chat's.
        assertTrue(alreadyOpen(session = "s1", route = chat, routeSession = null, bound = "s1"))
        assertEquals("s1", chatShowing(chat, routeSession = null, bound = "s1"))
    }

    @Test
    fun aNewChatThatHasNotBoundYetIsNoConversationInParticular() {
        assertFalse(alreadyOpen(session = "s1", route = chat, routeSession = null, bound = null))
        assertNull(chatShowing(chat, routeSession = null, bound = null))
    }

    @Test
    fun aChatOpenedByItsSessionIsThatSession() {
        assertTrue(alreadyOpen(session = "s1", route = chat, routeSession = "s1", bound = null))
        assertFalse("another conversation is not open", alreadyOpen(session = "s2", route = chat, routeSession = "s1", bound = null))
    }

    @Test
    fun theSessionTheChatBoundWinsOverItsRoute() {
        assertTrue(alreadyOpen(session = "s2", route = chat, routeSession = "s1", bound = "s2"))
        assertFalse(alreadyOpen(session = "s1", route = chat, routeSession = "s1", bound = "s2"))
    }

    @Test
    fun noSessionIsNeverAlreadyOpen() {
        assertFalse(alreadyOpen(session = null, route = chat, routeSession = null, bound = null))
    }

    @Test
    fun otherScreensShowNoChat() {
        assertNull(chatShowing(Route.Status.path, routeSession = "s1", bound = "s1"))
        assertFalse(alreadyOpen(session = "s1", route = Route.Settings.path, routeSession = "s1", bound = "s1"))
        assertFalse(alreadyOpen(session = "s1", route = null, routeSession = null, bound = null))
    }

    @Test
    fun voiceAskedForByTheWidgetWaitsWhileTheAppLockCoversTheApp() {
        assertFalse(startVoiceNow(requested = true, lockOn = true, locked = true))
        assertTrue("starts once unlocked", startVoiceNow(requested = true, lockOn = true, locked = false))
        assertTrue("the lock's state is ignored while the setting is off", startVoiceNow(requested = true, lockOn = false, locked = true))
        assertFalse("never asked for", startVoiceNow(requested = false, lockOn = false, locked = false))
    }
}
