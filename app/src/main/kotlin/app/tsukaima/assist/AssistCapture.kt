package app.tsukaima.assist

import android.graphics.Bitmap
import app.tsukaima.domain.assist.CaptureSlot

/**
 * The screenshot Android gave the assistant session, waiting for the sheet that session starts ([AssistActivity]):
 * in memory only, for the one launch that carries the session's nonce, and recycled when nobody takes it.
 */
object AssistCapture {
    private val slot = CaptureSlot<Bitmap> { it.recycle() }

    fun offer(nonce: String, picture: Bitmap) = slot.offer(nonce, picture)

    fun take(nonce: String?): Bitmap? = slot.take(nonce)

    fun clear() = slot.clear()
}
