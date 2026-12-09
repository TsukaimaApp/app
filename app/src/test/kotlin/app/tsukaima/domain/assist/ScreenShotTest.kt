package app.tsukaima.domain.assist

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenShotTest {
    @Test
    fun aPictureOfOneColourIsBlank() {
        assertTrue(ScreenShot.isBlank(IntArray(64) { 0xFF000000.toInt() }))
    }

    @Test
    fun onePixelThatDiffersMakesItReadable() {
        val sample = IntArray(64) { 0xFF000000.toInt() }.also { it[40] = 0xFF101010.toInt() }
        assertFalse(ScreenShot.isBlank(sample))
    }

    @Test
    fun noPixelsAtAllIsBlank() {
        assertTrue(ScreenShot.isBlank(IntArray(0)))
    }

    @Test
    fun theSampleGridCoversThePictureInsideItsEdges() {
        val points = ScreenShot.samplePoints(1080, 2400)
        assertTrue(points.size == 32 * 32)
        assertTrue(points.all { (x, y) -> x in 0 until 1080 && y in 0 until 2400 })
        assertTrue(points.map { it.first }.distinct().size == 32 && points.map { it.second }.distinct().size == 32)
    }
}
