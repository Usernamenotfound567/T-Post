package social.tbone.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeSyncStaggerTest {

    private val pubkeys = (1..12).map { "%064x".format(it * 7919L) }

    @Test
    fun `offset is stable for the same bridge`() {
        val key = pubkeys.first()

        assertEquals(
            BridgeSyncStagger.offsetFor(key, 60),
            BridgeSyncStagger.offsetFor(key, 60),
        )
    }

    @Test
    fun `offset stays inside a window tied to the interval`() {
        for (interval in listOf(15, 30, 60, 360, 1440)) {
            val window = minOf(interval * 60_000L / 2, BridgeSyncStagger.MAX_STAGGER_MS)
            for (key in pubkeys) {
                val offset = BridgeSyncStagger.offsetFor(key, interval)
                assertTrue("offset $offset below floor for $interval", offset >= BridgeSyncStagger.MIN_STAGGER_MS)
                assertTrue("offset $offset over window for $interval", offset < window)
            }
        }
    }

    @Test
    fun `offset never exceeds half the sync interval`() {
        // A 15-minute bridge is never pushed more than 7.5 minutes out.
        pubkeys.forEach { key ->
            assertTrue(BridgeSyncStagger.offsetFor(key, 15) < 7.5 * 60_000L)
        }
    }

    @Test
    fun `a dozen bridges do not share a wakeup instant`() {
        val offsets = pubkeys.map { BridgeSyncStagger.offsetFor(it, 60) }.sorted()

        // Hashing cannot promise uniqueness, but distinct bridges must spread
        // over most of the window instead of piling on one value.
        assertTrue(offsets.distinct().size >= 10)
        assertTrue(offsets.last() - offsets.first() > 5 * 60_000L)
    }

    @Test
    fun `periodic wakeups land on the bridge's own grid and keep their phase`() {
        val offset = BridgeSyncStagger.offsetFor(pubkeys[0], 60)
        val interval = 60 * 60_000L
        val now = 1_795_000_000_000L

        val next = BridgeSyncStagger.nextGridTimeMs(now, 60, offset)

        assertTrue(next > now)
        // Wait is between (interval - window) and the full interval.
        assertTrue(next - now <= interval)
        assertTrue(next - now >= interval - BridgeSyncStagger.MAX_STAGGER_MS)
        // Phase is preserved: every wakeup sits offset ms past an interval edge.
        assertEquals(offset, next % interval)
        // Syncing a little late (the sync itself takes time) does not move the
        // next wakeup — the grid, not the finish time, decides.
        assertEquals(next + interval, BridgeSyncStagger.nextGridTimeMs(next + 2_000L, 60, offset))
    }

    @Test
    fun `catch-up runs shortly after start and spreads overdue bridges`() {
        val delays = pubkeys.map { BridgeSyncStagger.catchUpDelayMs(it, 60) }

        delays.forEach { assertTrue(it >= BridgeSyncStagger.CATCH_UP_BASE_MS) }
        delays.forEach { assertTrue(it < BridgeSyncStagger.CATCH_UP_BASE_MS + BridgeSyncStagger.MAX_STAGGER_MS) }
        assertTrue(delays.distinct().size >= 10)
    }
}
