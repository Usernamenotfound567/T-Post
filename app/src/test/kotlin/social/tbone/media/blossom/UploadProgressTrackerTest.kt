package social.tbone.media.blossom

import org.junit.Assert.assertEquals
import org.junit.Test

class UploadProgressTrackerTest {

    @Test
    fun `percent and bytes follow the reports of a single attempt`() {
        val tracker = UploadProgressTracker()

        tracker.update(0, 200)
        assertEquals(0, tracker.percent)
        assertEquals(0L, tracker.bytesSent)

        tracker.update(50, 200)
        assertEquals(25, tracker.percent)
        assertEquals(50L, tracker.bytesSent)

        tracker.update(200, 200)
        assertEquals(100, tracker.percent)
        assertEquals(200L, tracker.bytesSent)
    }

    @Test
    fun `moving to the next server never sends the percentage backwards`() {
        val tracker = UploadProgressTracker()

        // First server takes 80 % of the file and then fails.
        tracker.update(80, 100)
        assertEquals(80, tracker.percent)

        // The next attempt starts from zero bytes; the pill holds at 80 %.
        tracker.update(5, 100)
        assertEquals(80, tracker.percent)

        // It only moves on once the new attempt has passed the old mark.
        tracker.update(85, 100)
        assertEquals(85, tracker.percent)
    }

    @Test
    fun `bytes sent keeps counting across attempts for the transfer speed`() {
        val tracker = UploadProgressTracker()

        tracker.update(80, 100)
        tracker.update(5, 100)
        assertEquals(85L, tracker.bytesSent)

        tracker.update(90, 100)
        assertEquals(170L, tracker.bytesSent)

        // A third attempt adds its own bytes on top.
        tracker.update(10, 100)
        assertEquals(180L, tracker.bytesSent)
    }

    @Test
    fun `repeated or out of order reports do not inflate the byte count`() {
        val tracker = UploadProgressTracker()

        tracker.update(60, 100)
        tracker.update(60, 100)
        assertEquals(60L, tracker.bytesSent)

        tracker.update(40, 100)
        assertEquals(100L, tracker.bytesSent)
    }

    @Test
    fun `an unknown total reports zero percent but still counts bytes`() {
        val tracker = UploadProgressTracker()

        tracker.update(512, 0)
        assertEquals(0, tracker.percent)
        assertEquals(512L, tracker.bytesSent)
    }

    @Test
    fun `speed is formatted in the largest unit below 1024`() {
        assertEquals("512 B/s", formatSpeed(512.0))
        assertEquals("1023 B/s", formatSpeed(1023.9))
        assertEquals("2.0 KB/s", formatSpeed(2048.0))
        assertEquals("3.5 MB/s", formatSpeed(3.5 * 1024 * 1024))
        assertEquals("1.0 GB/s", formatSpeed(1024.0 * 1024 * 1024))
    }
}
