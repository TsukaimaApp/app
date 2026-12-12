package app.tsukaima.security

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The app lock's away period around the user's proof. */
class AppLockTest {
    @Test
    fun aProofThatArrivesBeforeTheScreenComesBackKeepsTheAppOpen() {
        // Android 10, wait "Immediately", unlocking with the PIN: its screen is an activity of its own, so the app
        // is stopped while the user types, and the success callback comes before the main screen's onStart.
        var now = 1_000_000L
        val lock = AppLock { now }
        lock.onStop()
        now += 5_000
        lock.unlocked()
        lock.onStart(afterSeconds = 0)
        assertFalse(lock.locked.value)
    }

    @Test
    fun theNextTimeAwayAfterAProofIsJudgedAgain() {
        var now = 1_000_000L
        val lock = AppLock { now }
        lock.onStop()
        lock.unlocked()
        lock.onStart(afterSeconds = 0)
        lock.onStop()
        now += 1_000
        lock.onStart(afterSeconds = 0)
        assertTrue(lock.locked.value)
    }

    @Test
    fun theAssistantSheetStillLocksAfterTheWaitOnceTheAppIsAwayAgain() {
        var now = 1_000_000L
        val lock = AppLock { now }
        lock.unlocked()
        lock.onStop()
        now += 61_000
        assertTrue(lock.lockedNow(afterSeconds = 60))
    }
}
