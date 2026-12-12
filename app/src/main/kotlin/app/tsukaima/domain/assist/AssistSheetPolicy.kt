package app.tsukaima.domain.assist

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Small rules of the assistant sheet's picture: how big it is sent, which pixels a frame means, what the chip says. */
object AssistSheetPolicy {
    const val HINT = "Circle something, or just ask"
    const val UNREADABLE = "This screen can’t be read"
    const val LIVE_NOTE = "Live voice · billed by the minute"

    /** The long side of the picture sent to Hermes, in pixels: enough to read text, small enough to upload fast. */
    const val MAX_SIDE = 1600

    /** [w] × [h] scaled down so its long side is at most [cap]; never enlarged, no side under 1. */
    fun scale(w: Int, h: Int, cap: Int = MAX_SIDE): Pair<Int, Int> {
        val long = max(w, h)
        if (long <= cap) return w to h
        val factor = cap.toFloat() / long
        return max(1, (w * factor).roundToInt()) to max(1, (h * factor).roundToInt())
    }

    /** A rectangle of the picture, in its own pixels. */
    data class Crop(val x: Int, val y: Int, val width: Int, val height: Int)

    /** [frame], drawn on a layer of [layerW] × [layerH], as pixels of a [bitmapW] × [bitmapH] picture. */
    fun crop(frame: Frame, layerW: Float, layerH: Float, bitmapW: Int, bitmapH: Int): Crop {
        val sx = bitmapW / layerW
        val sy = bitmapH / layerH
        val x = (frame.left * sx).roundToInt().coerceIn(0, bitmapW - 1)
        val y = (frame.top * sy).roundToInt().coerceIn(0, bitmapH - 1)
        val right = min(bitmapW, (frame.right * sx).roundToInt())
        val bottom = min(bitmapH, (frame.bottom * sy).roundToInt())
        return Crop(x, y, max(1, right - x), max(1, bottom - y))
    }

    /**
     * The chip under the sheet's handle once Hermes accepted the picture; null before that, while it uploads, and
     * after its upload failed (the sheet's note says so then).
     */
    fun sentLabel(state: ScreenAskState): String? = when {
        state is ScreenAskState.Sent && state.part -> "Sent to Hermes: the part you circled"
        state is ScreenAskState.Sent -> "Sent to Hermes: the whole screen"
        else -> null
    }
}
