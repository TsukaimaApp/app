package app.tsukaima.domain.assist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CaptureSlotTest {
    @Test
    fun theLaunchThatWasGivenThePictureTakesItOnce() {
        val slot = CaptureSlot<String>()
        slot.offer("n1", "picture")
        assertEquals("picture", slot.take("n1"))
        assertNull(slot.take("n1"))
    }

    @Test
    fun anotherLaunchGetsNothingAndThePictureIsDropped() {
        val slot = CaptureSlot<String>()
        slot.offer("n1", "picture")
        assertNull(slot.take("other"))
        assertNull(slot.take("n1"))
    }

    @Test
    fun aLaunchWithoutANonceGetsNothing() {
        val slot = CaptureSlot<String>()
        slot.offer("n1", "picture")
        assertNull(slot.take(null))
        assertNull(slot.take("n1"))
    }

    @Test
    fun aNewerPictureReplacesTheOldOneAndReleasesIt() {
        val released = ArrayList<String>()
        val slot = CaptureSlot<String> { released += it }
        slot.offer("n1", "old")
        slot.offer("n2", "new")
        assertEquals(listOf("old"), released)
        assertEquals("new", slot.take("n2"))
        slot.offer("n3", "last")
        slot.clear()
        assertEquals(listOf("old", "last"), released)
    }
}
