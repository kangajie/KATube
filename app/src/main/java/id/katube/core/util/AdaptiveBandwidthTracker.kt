package id.katube.core.util

/**
 * Pelacak bandwidth unduhan nyata (EWMA) untuk membantu mode Auto menentukan
 * kualitas video awal yang sesuai kondisi internet riil (bukan sekadar link speed Wi-Fi).
 */
object AdaptiveBandwidthTracker {

    private const val MIN_SAMPLE_BYTES = 24L * 1024L
    private const val MIN_SAMPLE_ELAPSED_MS = 20L
    private const val MAX_SAMPLE_AGE_MS = 3 * 60 * 1000L

    @Volatile
    private var estimatedBps: Long = 0L

    @Volatile
    private var lastSampleTimeMs: Long = 0L

    fun recordTransfer(bytes: Long, elapsedMs: Long) {
        if (bytes < MIN_SAMPLE_BYTES || elapsedMs < MIN_SAMPLE_ELAPSED_MS) return
        val instantBps = ((bytes * 8L * 1000L) / elapsedMs).coerceIn(100_000L, 120_000_000L)
        val prev = estimatedBps
        val updated = if (prev <= 0L || isStale()) {
            instantBps
        } else {
            ((prev * 65L) + (instantBps * 35L)) / 100L
        }
        estimatedBps = updated
        lastSampleTimeMs = System.currentTimeMillis()
    }

    fun getEstimatedBitrateBps(): Long {
        if (estimatedBps <= 0L || isStale()) return 0L
        return estimatedBps
    }

    fun getEstimatedKbps(): Int {
        val bps = getEstimatedBitrateBps()
        return if (bps > 0L) (bps / 1000L).toInt() else 0
    }

    fun reset() {
        estimatedBps = 0L
        lastSampleTimeMs = 0L
    }

    private fun isStale(): Boolean {
        val last = lastSampleTimeMs
        return last <= 0L || (System.currentTimeMillis() - last) > MAX_SAMPLE_AGE_MS
    }

    /**
     * Memetakan kecepatan unduhan nyata (bps) dengan faktor aman 75% ke resolusi YouTube ideal.
     */
    fun recommendHeightForBitrateBps(bps: Long, isCellular: Boolean = false): Int {
        if (bps <= 0L) return if (isCellular) 360 else 480
        val usableKbps = (bps * 75L) / 100_000L
        return when {
            usableKbps >= 6000L -> if (isCellular) 720 else 1080
            usableKbps >= 3000L -> 720
            usableKbps >= 1400L -> 480
            usableKbps >= 750L -> 360
            usableKbps >= 380L -> 240
            else -> 144
        }
    }
}
