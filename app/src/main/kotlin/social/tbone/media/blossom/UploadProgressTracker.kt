package social.tbone.media.blossom

/**
 * What the upload pill shows while a file is on its way to Blossom.
 *
 * The engine reports progress per upload attempt: when the first server fails
 * and the upload moves on, the byte count starts again from zero. The tracker
 * keeps what the user sees moving in one direction:
 *
 *  - [percent] never decreases. It holds at its highest value while a new
 *    attempt catches up, instead of dropping back.
 *  - [bytesSent] is everything actually sent so far across attempts, which is
 *    what the transfer speed is calculated from.
 */
class UploadProgressTracker {
    private var carriedBytes = 0L
    private var lastAttemptBytes = 0L

    var percent: Int = 0
        private set

    var bytesSent: Long = 0L
        private set

    /** Feeds one `(bytesSent, totalBytes)` report from the current attempt. */
    fun update(sent: Long, total: Long) {
        if (sent < lastAttemptBytes) {
            // A smaller count than before means a new attempt has begun.
            carriedBytes += lastAttemptBytes
            lastAttemptBytes = 0L
        }
        if (sent > lastAttemptBytes) lastAttemptBytes = sent
        bytesSent = carriedBytes + lastAttemptBytes
        val attemptPercent = if (total > 0L) (lastAttemptBytes * 100 / total).toInt() else 0
        if (attemptPercent > percent) percent = attemptPercent.coerceAtMost(100)
    }
}

/** Human-readable transfer rate, e.g. `812 KB/s` or `3.4 MB/s`. */
fun formatSpeed(bytesPerSecond: Double): String {
    val units = listOf("B/s", "KB/s", "MB/s", "GB/s", "TB/s")
    var value = bytesPerSecond
    var unit = 0
    while (value >= 1024.0 && unit < units.lastIndex) {
        value /= 1024.0
        unit++
    }
    return if (unit == 0) "%d %s".format(value.toLong(), units[unit])
    else "%.1f %s".format(value, units[unit])
}
