package social.tbone.bridge

/**
 * Spreads bridge syncs out in time.
 *
 * A device can run a dozen social bridges. They used to fire near one another —
 * each wakeup sat in a window of at most 10 minutes — so a page full of bridged
 * accounts published in the same few seconds.
 *
 * Now every enabled bridge is assigned a **distinct minute mark inside the
 * hour** (or inside the bridge's own interval when that is shorter), computed
 * once for the whole set and re-assigned whenever the set changes (a bridge is
 * added, removed, enabled/disabled or its interval changes). With [count]
 * bridges the marks are evenly spaced: index 0 lands at minute 0,
 * index 1 at minute `window / count`, … So 3 bridges fire at minutes 0, 20
 * and 40 of the hour; 6 bridges at 0, 10, 20, 30, 40, 50. Adding a bridge
 * re-balances everyone — that is the requested behaviour.
 *
 * The wakeup itself is still placed on the bridge's own interval grid:
 * [nextGridTimeMs] picks the next `k * interval + offset` strictly after now,
 * so the phase never drifts.
 */
object BridgeSyncStagger {

    /** Base delay before the first overdue bridge runs after boot / app start. */
    const val CATCH_UP_BASE_MS = 15_000L

    /** Gap between overdue bridges catching up — one bridge after another. */
    const val CATCH_UP_STEP_MS = 30_000L

    /**
     * The window the marks spread across, in minutes: the bridge's own sync
     * interval, never more than one hour.
     */
    fun windowMinutes(intervalMinutes: Int): Int =
        minOf(intervalMinutes.coerceAtLeast(1), 60)

    /**
     * The distinct minute-mark offset for the [index]-th bridge among [count],
     * in milliseconds. `index` is the bridge's position in the sorted enabled
     * set. Distinct marks per the set — two bridges never share the same wall
     * clock minute.
     */
    fun slotOffsetMs(index: Int, count: Int, intervalMinutes: Int): Long {
        val window = windowMinutes(intervalMinutes)
        if (count <= 1) return 0L
        val safeIndex = index.coerceIn(0, count - 1)
        val rawStep = window.toDouble() / count
        if (rawStep < 1.0) {
            // More bridges than minute slots — fall back to one minute apart, wrapping.
            return (safeIndex % window) * 60_000L
        }
        // Integer-minute steps keep every mark distinct and land on :00 of the minute.
        val step = rawStep.toInt().coerceAtLeast(1)
        return safeIndex * step * 60_000L
    }

    /**
     * The next wakeup for a bridge on its own interval grid: the earliest
     * `k * interval + offset` strictly after [nowMs]. With the offset from
     * [slotOffsetMs] the result lands on that bridge's wall-clock minute and
     * the bridge keeps its phase forever.
     */
    fun nextGridTimeMs(nowMs: Long, intervalMinutes: Int, offsetMs: Long): Long {
        val intervalMs = intervalMinutes.coerceAtLeast(1) * 60_000L
        val offset = offsetMs.coerceIn(0L, intervalMs - 1)
        val phaseNow = nowMs - offset
        // Floor division for negative values too (epoch-relative, but be safe).
        val elapsedIntervals = floorDiv(phaseNow, intervalMs)
        return (elapsedIntervals + 1) * intervalMs + offset
    }

    /**
     * When an overdue bridge should run after the device wakes up or the app
     * starts — the first bridge shortly after start, the rest one after
     * another, so a boot burst does not stampede.
     */
    fun catchUpDelayMs(index: Int, count: Int, intervalMinutes: Int): Long =
        CATCH_UP_BASE_MS + (index.coerceIn(0, (count - 1).coerceAtLeast(0))) * CATCH_UP_STEP_MS

    /**
     * Moves a still-valid future wakeup [nextSyncAt] onto this bridge's own grid
     * without postponing it: the result falls within the same cycle (no later
     * than roughly one interval) and no earlier than a few seconds from [nowMs].
     */
    fun rephaseTriggerAt(nextSyncAt: Long, intervalMinutes: Int, offsetMs: Long, nowMs: Long): Long {
        val intervalMs = intervalMinutes.coerceAtLeast(1) * 60_000L
        val candidate = nextGridTimeMs(nextSyncAt - intervalMs, intervalMinutes, offsetMs)
        return if (candidate > nowMs + 5_000L) candidate else candidate + intervalMs
    }

    private fun floorDiv(x: Long, y: Long): Long {
        val q = x / y
        return if (x % y != 0L && (x < 0L) != (y < 0L)) q - 1 else q
    }
}
