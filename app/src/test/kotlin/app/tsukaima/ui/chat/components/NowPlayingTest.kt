package app.tsukaima.ui.chat.components

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** The one-thing-plays-at-a-time owner shared by audio and video (sm-b19). */
class NowPlayingTest {
    private val a = Any()
    private val b = Any()
    private val c = Any()
    private val yielded = mutableListOf<String>()

    @After
    fun forgetOwners() {
        listOf(a, b, c).forEach(NowPlaying::release)
    }

    @Test
    fun aClaimByAnotherOwnerMakesThePreviousOneYield() {
        NowPlaying.claim(a) { yielded += "a" }
        NowPlaying.claim(b) { yielded += "b" }
        assertEquals(listOf("a"), yielded)
    }

    @Test
    fun aClaimByTheSameOwnerDoesNotYield() {
        NowPlaying.claim(a) { yielded += "a" }
        NowPlaying.claim(a) { yielded += "a again" }
        assertEquals(emptyList<String>(), yielded)
        NowPlaying.claim(b) { yielded += "b" }
        assertEquals(listOf("a again"), yielded)
    }

    @Test
    fun aReleaseBySomeoneElseChangesNothing() {
        NowPlaying.claim(a) { yielded += "a" }
        NowPlaying.release(c)
        NowPlaying.claim(b) { yielded += "b" }
        assertEquals(listOf("a"), yielded)
    }

    @Test
    fun aReleasedOwnerIsNotAskedToYield() {
        NowPlaying.claim(a) { yielded += "a" }
        NowPlaying.release(a)
        NowPlaying.claim(b) { yielded += "b" }
        assertEquals(emptyList<String>(), yielded)
    }

    @Test
    fun aYieldThatClaimsAgainMakesTheNewOwnerYieldOnce() {
        NowPlaying.claim(a) { yielded += "a"; NowPlaying.claim(c) { yielded += "c" } }
        NowPlaying.claim(b) { yielded += "b" }
        assertEquals(listOf("a", "b"), yielded)
    }
}
