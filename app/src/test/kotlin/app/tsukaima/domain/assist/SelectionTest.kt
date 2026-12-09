package app.tsukaima.domain.assist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SelectionTest {
    private val loop = listOf(100f to 300f, 260f to 310f, 250f to 480f, 90f to 470f)

    @Test
    fun aLoopBecomesItsPaddedBox() {
        assertEquals(Frame(78f, 288f, 272f, 492f), Selection.frame(loop, 400f, 800f, pad = 12f, min = 48f))
    }

    @Test
    fun theBoxStaysOnTheScreen() {
        val edge = listOf(2f to 3f, 398f to 5f, 395f to 797f, 4f to 790f)
        assertEquals(Frame(0f, 0f, 400f, 800f), Selection.frame(edge, 400f, 800f, pad = 12f, min = 48f))
    }

    @Test
    fun aTapIsNotASelection() {
        assertNull(Selection.frame(listOf(100f to 100f), 400f, 800f, pad = 12f, min = 48f))
        assertNull(Selection.frame(emptyList(), 400f, 800f, pad = 12f, min = 48f))
    }

    @Test
    fun aLoopTooSmallOnOneSideIsNotASelection() {
        val sliver = listOf(100f to 100f, 300f to 100f, 300f to 130f, 100f to 130f)
        assertNull(Selection.frame(sliver, 400f, 800f, pad = 12f, min = 48f))
    }

    @Test
    fun draggingACornerMovesItsTwoSides() {
        val f = Frame(100f, 100f, 300f, 300f)
        assertEquals(Frame(80f, 90f, 300f, 300f), Selection.moveCorner(f, Selection.TOP_LEFT, 80f, 90f, 400f, 800f, 48f))
        assertEquals(Frame(100f, 100f, 350f, 420f), Selection.moveCorner(f, Selection.BOTTOM_RIGHT, 350f, 420f, 400f, 800f, 48f))
        assertEquals(Frame(100f, 60f, 320f, 300f), Selection.moveCorner(f, Selection.TOP_RIGHT, 320f, 60f, 400f, 800f, 48f))
        assertEquals(Frame(50f, 100f, 300f, 340f), Selection.moveCorner(f, Selection.BOTTOM_LEFT, 50f, 340f, 400f, 800f, 48f))
    }

    @Test
    fun aCornerNeverLeavesTheScreenNorCrossesItsOpposite() {
        val f = Frame(100f, 100f, 300f, 300f)
        assertEquals(Frame(0f, 0f, 300f, 300f), Selection.moveCorner(f, Selection.TOP_LEFT, -40f, -5f, 400f, 800f, 48f))
        assertEquals(Frame(252f, 252f, 300f, 300f), Selection.moveCorner(f, Selection.TOP_LEFT, 390f, 700f, 400f, 800f, 48f))
        assertEquals(Frame(100f, 100f, 400f, 800f), Selection.moveCorner(f, Selection.BOTTOM_RIGHT, 999f, 999f, 400f, 800f, 48f))
    }
}
