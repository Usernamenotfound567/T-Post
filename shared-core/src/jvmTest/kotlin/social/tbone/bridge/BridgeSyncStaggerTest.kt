package social.tbone.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeSyncStaggerTest {

    @Test
    fun `marks are distinct and evenly spaced for the whole window`() {
        for (count in 1..8) {
            val offsets = (0 until count).map { BridgeSyncStagger.slotOffsetMs(it, count, 60) }
            assertEquals(count, offsets.distinct().size)
            // Distinct marks, all inside the hour.
            offsets.forEach { assertTrue(it in 0L..59L * 60_000L) }
            // Ordered, strictly increasing, and all inside the window.
            offsets.forEachIndexed { i, o ->
                assertTrue("offset $o for index $i of $count", o in 0L..(59L * 60_000L))
                if (i > 0) assertTrue(offsets[i] > offsets[i - 1])
            }
        }
    }

    @Test
    fun `a single bridge takes minute zero`() {
        assertEquals(0L, BridgeSyncStagger.slotOffsetMs(0, 1, 60))
    }

    @Test
    fun `short intervals keep the spread inside the interval`() {
        val offsets = (0 until 4).map { BridgeSyncStagger.slotOffsetMs(it, 4, 30) }
        offsets.forEach { assertTrue(it < 30L * 60_000L) }
        assertEquals(4, offsets.distinct().size)
    }

    @Test
    fun `interval smaller than window uses interval as the window`() {
        assertEquals(15, BridgeSyncStagger.windowMinutes(15))
        assertEquals(60, BridgeSyncStagger.windowMinutes(60))
        assertEquals(60, BridgeSyncStagger.windowMinutes(1440))
    }

    @Test
    fun `more bridges than minute slots still produce distinct minutes`() {
        // 20 bridges on a 15-minute interval: window 15, so all distinct minutes 0..14.
        val offsets = (0 until 20).map { BridgeSyncStagger.slotOffsetMs(it, 20, 15) }
        assertEquals(15, offsets.distinct().size)  // minutes 0..14, twice
        offsets.forEach { assertTrue(it < 15L * 60_000L) }
    }

    @Test
    fun `periodic wakeups land on the bridge's own grid and keep their phase`() {
        val interval = 60 * 60_000L
        val now = 1_795_000_000_000L
        for (offset in listOf(0L, 10L * 60_000L, 40L * 60_000L)) {
            val next = BridgeSyncStagger.nextGridTimeMs(now, 60, offset)
            assertTrue(next > now)
            assertTrue(next - now <= interval)
            assertEquals(offset, next % interval)
            assertEquals(next + interval, BridgeSyncStagger.nextGridTimeMs(next + 2_000L, 60, offset))
        }
    }

    @Test
    fun `catch-up runs shortly after start and spreads overdue bridges`() {
        val delays = (0 until 6).map { BridgeSyncStagger.catchUpDelayMs(it, 6, 60) }
        delays.forEach { assertTrue(it >= BridgeSyncStagger.CATCH_UP_BASE_MS) }
        assertEquals(6, delays.distinct().size)
        delays.forEachIndexed { i, d ->
            assertEquals(i * BridgeSyncStagger.CATCH_UP_STEP_MS, d - BridgeSyncStagger.CATCH_UP_BASE_MS)
        }
    }

    @Test
    fun `rephase keeps the wakeup in the same cycle but not in the past`() {
        val interval = 60L * 60_000L
        val now = 1_795_000_000_000L
        // A future wakeup 40 minutes out with a slot offset.
        val next = now + 40L * 60_000L
        val rephased = BridgeSyncStagger.rephaseTriggerAt(next, 60, 20L * 60_000L, now)
        assertTrue(rephased > now + 5_000L)
        assertTrue(rephased <= next + interval)
    }
}
