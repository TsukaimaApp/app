package app.tsukaima.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** [SessionBindings] maps a live session id to the stored id a notification tap opens, bounded to the latest ones. */
class SessionBindingsTest {
    @Test
    fun `a bound live id gives its stored id and an unknown one gives null`() {
        val b = SessionBindings(capacity = 2)
        b.bind("a", "A")
        b.bind("b", "B")
        assertEquals("A", b.storedFor("a"))
        assertEquals("B", b.storedFor("b"))
        assertNull(b.storedFor("zz"))
    }

    @Test
    fun `past its capacity the oldest binding is dropped and the newer ones stay`() {
        val b = SessionBindings(capacity = 2)
        b.bind("a", "A")
        b.bind("b", "B")
        b.bind("c", "C")
        assertNull(b.storedFor("a"))
        assertEquals("B", b.storedFor("b"))
        assertEquals("C", b.storedFor("c"))
    }

    @Test
    fun `binding a live id again replaces its stored id`() {
        val b = SessionBindings(capacity = 2)
        b.bind("a", "A")
        b.bind("b", "B")
        b.bind("b", "B2")
        assertEquals("B2", b.storedFor("b"))
        assertEquals("A", b.storedFor("a"))
    }

    @Test
    fun `the default instance keeps the latest 64 bindings`() {
        val b = SessionBindings()
        for (n in 1..65) b.bind("live$n", "stored$n")
        assertNull(b.storedFor("live1"))
        assertEquals("stored2", b.storedFor("live2"))
        assertEquals("stored65", b.storedFor("live65"))
    }
}
