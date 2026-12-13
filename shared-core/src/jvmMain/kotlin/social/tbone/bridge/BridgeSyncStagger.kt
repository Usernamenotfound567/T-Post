package social.tbone.bridge

/**
 * Spreads bridge syncs out in time.
 *
 * A device can run a dozen social bridges. Before this existed they all fired
 * together: bridges created in one sitting shared an interval, and after a
 * reboot every overdue bridge was re-armed for "now + 15 s". The result was a
 * burst — every bridged account published within the same few seconds, the
 * device downloaded, transcoded and uploaded for all of them at once, and
 * anyone following those accounts saw one solid block of mirrored posts.
 *
 * Each bridge now gets a stable phase of its own:
 *
 *  - [offsetFor] derives a delay from the bridge's Nostr pubkey (stable across
 *    restarts, re-installs and backup restores) inside a window tied to the
 *    sync interval, so the sync interval stays roughly what the user chose.
 *  - [nextGridTimeMs] places the wakeup on a wall-clock grid of one interval
 *    per bridge, shifted by that offset. The phase never drifts, because each
 *    wakeup is computed from the grid rather than from "whenever the last sync
 *    finished".
 *  - [catchUpDelayMs] is the same idea for bridges that are overdue after the
 *    device was off: they run shortly after start, but one after another.
 *
 * Pure Kotlin so the bounds are unit-tested.
 */
object BridgeSyncStagger {

    /** Longest a periodic wakeup is shifted to keep bridges apart. */
    const val MAX_STAGGER_MS = 10L * 60_000L

    /** Shortest shift, so even two bridges never share a wakeup instant. */
    const val MIN_STAGGER_MS = 20_000L

    /** Base delay before the first overdue bridge runs after boot / app start. */
    const val CATCH_UP_BASE_MS = 15_000L

    /**
     * Stable per-bridge shift, in milliseconds, inside
     * `[MIN_STAGGER_MS, min(interval / 2, MAX_STAGGER_MS))`.
     *
     * Never more than half the sync interval, so a bridge still checks its
     * source about as often as the user asked. A window narrower than
     * [MIN_STAGGER_MS] (sub-minute intervals) simply splits the window.
     */
    fun offsetFor(stableKey: String, intervalMinutes: Int): Long {
        val intervalMs = intervalMinutes.coerceAtLeast(1) * 60_000L
        val window = minOf(intervalMs / 2, MAX_STAGGER_MS)
        if (window <= MIN_STAGGER_MS) return window / 2
        return MIN_STAGGER_MS + (stableHash(stableKey) % (window - MIN_STAGGER_MS))
    }

    /**
     * The next wakeup for a bridge on its own interval grid: the earliest
     * `k * interval + offset` strictly after [nowMs]. With `offset` from
     * [offsetFor] the result is between `now + interval - window` and
     * `now + interval`, so the wait is always a sensible fraction of the
     * interval and the bridge keeps its phase forever.
     */
    fun nextGridTimeMs(nowMs: Long, intervalMinutes: Int, offsetMs: Long): Long {
        val intervalMs = intervalMinutes.coerceAtLeast(1) * 60_000L
        val offset = offsetMs.coerceIn(0L, intervalMs - 1)
        val phaseNow = nowMs - offset
        // Floor division for negative values too (epoch-relative, but be safe).
        val elapsedIntervals = floorDiv(phaseNow, intervalMs)
        return (elapsedIntervals + 1) * intervalMs + offset
    }

    /** When an overdue bridge should run after the device wakes up or the app starts. */
    fun catchUpDelayMs(stableKey: String, intervalMinutes: Int): Long =
        CATCH_UP_BASE_MS + offsetFor(stableKey, intervalMinutes)

    /** FNV-1a, folded to a non-negative Long. Deterministic across JVM versions. */
    private fun stableHash(key: String): Long {
        var hash = 0x811c9dc5L
        for (byte in key.toByteArray(Charsets.UTF_8)) {
            hash = hash xor (byte.toLong() and 0xffL)
            hash = (hash * 0x01000193L) and 0xffffffffL
        }
        return hash
    }

    private fun floorDiv(x: Long, y: Long): Long {
        val q = x / y
        return if (x % y != 0L && (x < 0L) != (y < 0L)) q - 1 else q
    }
}
