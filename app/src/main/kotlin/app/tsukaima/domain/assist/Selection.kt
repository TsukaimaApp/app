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

    /** [frame] with one corner dragged to ([x], [y]): on the screen, and never closer than [min] to its opposite. */
    fun moveCorner(frame: Frame, corner: Int, x: Float, y: Float, width: Float, height: Float, min: Float): Frame {
        val leftSide = corner == TOP_LEFT || corner == BOTTOM_LEFT
        val topSide = corner == TOP_LEFT || corner == TOP_RIGHT
        return frame.copy(
            left = if (leftSide) x.coerceIn(0f, frame.right - min) else frame.left,
            right = if (leftSide) frame.right else x.coerceIn(frame.left + min, width),
            top = if (topSide) y.coerceIn(0f, frame.bottom - min) else frame.top,
            bottom = if (topSide) frame.bottom else y.coerceIn(frame.top + min, height),
        )
    }
}
