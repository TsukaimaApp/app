package app.tsukaima.domain.assist

import kotlin.math.max
import kotlin.math.min

/** A selected part of the screen, in the picture's pixels. */
data class Frame(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
}

/** Turns a loop drawn with a finger into a tidy frame, and moves that frame's corners. */
object Selection {
    const val TOP_LEFT = 0
    const val TOP_RIGHT = 1
    const val BOTTOM_LEFT = 2
    const val BOTTOM_RIGHT = 3

    /**
     * The box around [points], grown by [pad] and kept on a [width] × [height] screen. Null when the loop is under
     * [min] on either side: a tap or a stray stroke selects nothing.
     */
    fun frame(points: List<Pair<Float, Float>>, width: Float, height: Float, pad: Float, min: Float): Frame? {
        if (points.isEmpty()) return null
        val left = points.minOf { it.first }
        val right = points.maxOf { it.first }
        val top = points.minOf { it.second }
        val bottom = points.maxOf { it.second }
        if (right - left < min || bottom - top < min) return null
        return Frame(max(0f, left - pad), max(0f, top - pad), min(width, right + pad), min(height, bottom + pad))
    }

    /**
     * [frame] with one corner dragged to ([x], [y]): on the screen, and never closer than [min] to its opposite.
     *
     * The frame may have been drawn on a screen of another shape (a rotation keeps the frame but swaps [width] and
     * [height]), so it can lie partly or wholly off this one. It is first pulled onto the screen, keeping at least
     * [min] on each side, and only then is the corner moved; otherwise the allowed range for the corner could be
     * empty and `coerceIn` would throw. On a screen narrower or shorter than [min], that side's minimum is the
     * screen itself.
     */
    fun moveCorner(frame: Frame, corner: Int, x: Float, y: Float, width: Float, height: Float, min: Float): Frame {
        val leftSide = corner == TOP_LEFT || corner == BOTTOM_LEFT
        val topSide = corner == TOP_LEFT || corner == TOP_RIGHT
        val minWidth = min(min, width)
        val minHeight = min(min, height)
        val left = frame.left.coerceIn(0f, width - minWidth)
        val right = frame.right.coerceIn(left + minWidth, width)
        val top = frame.top.coerceIn(0f, height - minHeight)
        val bottom = frame.bottom.coerceIn(top + minHeight, height)
        return Frame(
            left = if (leftSide) x.coerceIn(0f, right - minWidth) else left,
            right = if (leftSide) right else x.coerceIn(left + minWidth, width),
            top = if (topSide) y.coerceIn(0f, bottom - minHeight) else top,
            bottom = if (topSide) bottom else y.coerceIn(top + minHeight, height),
        )
    }
}
