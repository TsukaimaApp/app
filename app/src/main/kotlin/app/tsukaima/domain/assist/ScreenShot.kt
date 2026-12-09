package app.tsukaima.domain.assist

/** Whether a screenshot shows anything. An app that marks its window secure comes back as one flat colour. */
object ScreenShot {
    private const val GRID = 32

    /** Where to read the picture: a 32 × 32 grid of points inside its edges, dense enough that a sparse dark screen is not taken for a blank one. */
    fun samplePoints(width: Int, height: Int): List<Pair<Int, Int>> =
        (0 until GRID).flatMap { row ->
            (0 until GRID).map { col -> (width * (2 * col + 1) / (2 * GRID)) to (height * (2 * row + 1) / (2 * GRID)) }
        }

    /** True when every sampled pixel is the same colour (or there are none): nothing to send. */
    fun isBlank(sample: IntArray): Boolean = sample.all { it == sample[0] }
}
