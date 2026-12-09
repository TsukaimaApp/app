package app.tsukaima.domain.assist

/**
 * Where the assistant session leaves the screenshot for the sheet it starts: one picture, handed only to the launch
 * that carries the same nonce, and only once. Anything else that asks gets nothing and the picture is dropped, so
 * a launch by another app can never read it. [release] frees a picture nobody took.
 */
class CaptureSlot<T : Any>(private val release: (T) -> Unit = {}) {
    private var held: Pair<String, T>? = null

    @Synchronized
    fun offer(nonce: String, picture: T) {
        held?.let { release(it.second) }
        held = nonce to picture
    }

    /** The picture offered for [nonce], which is then the caller's; null (and the slot emptied) for any other. */
    @Synchronized
    fun take(nonce: String?): T? {
        val (owner, picture) = held ?: return null
        held = null
        if (nonce != null && owner == nonce) return picture
        release(picture)
        return null
    }

    @Synchronized
    fun clear() {
        held?.let { release(it.second) }
        held = null
    }
}
