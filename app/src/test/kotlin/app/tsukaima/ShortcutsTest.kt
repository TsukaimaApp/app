package app.tsukaima

import android.app.Application
import android.content.Context
import android.content.Intent
import app.tsukaima.notifications.ApprovalNotifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [Shortcuts.token] and [Shortcuts.trusted] are the gate that lets only the app's own shortcuts and widget start the
 * microphone through the exported [MainActivity]. The plain [Application] stands in for `TsukaimaApp`, so the test
 * does not build the whole container.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ShortcutsTest {
    private val ctx: Application = RuntimeEnvironment.getApplication()

    @Test
    fun `the launch token is made once and then read back unchanged`() {
        val first = Shortcuts.token(ctx)
        assertTrue(first.isNotBlank())
        assertEquals(first, Shortcuts.token(ctx))
    }

    @Test
    fun `the app's own voice intent opens MainActivity with the screen, the flags and a trusted token`() {
        val i = Shortcuts.intent(ctx, ApprovalNotifier.SCREEN_VOICE)
        assertTrue(Shortcuts.trusted(ctx, i))
        assertEquals(Intent.ACTION_VIEW, i.action)
        assertEquals(MainActivity::class.java.name, i.component?.className)
        assertEquals(ApprovalNotifier.SCREEN_VOICE, i.getStringExtra(ApprovalNotifier.EXTRA_OPEN_SCREEN))
        val wanted = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        assertEquals(wanted, i.flags and wanted)
    }

    @Test
    fun `no intent is not trusted`() {
        assertFalse(Shortcuts.trusted(ctx, null))
    }

    @Test
    fun `an intent without the token is not trusted`() {
        assertFalse(Shortcuts.trusted(ctx, Intent()))
    }

    @Test
    fun `a forged token is not trusted`() {
        assertFalse(Shortcuts.trusted(ctx, Intent().putExtra(Shortcuts.EXTRA_TOKEN, "forged")))
    }

    @Test
    fun `an empty token is not trusted`() {
        assertFalse(Shortcuts.trusted(ctx, Intent().putExtra(Shortcuts.EXTRA_TOKEN, "")))
    }

    @Test
    fun `a token from an earlier install is not trusted once a new one is made`() {
        val old = Shortcuts.intent(ctx, ApprovalNotifier.SCREEN_VOICE)
        ctx.getSharedPreferences("launch", Context.MODE_PRIVATE).edit().clear().commit()
        assertFalse(Shortcuts.trusted(ctx, old))
        assertTrue(Shortcuts.trusted(ctx, Shortcuts.intent(ctx, ApprovalNotifier.SCREEN_VOICE)))
    }
}
