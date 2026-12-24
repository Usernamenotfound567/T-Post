package social.tbone.meme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class MemeMachineTest {

    private val zone = ZoneId.of("America/Chicago")

    private fun config(
        enabled: Boolean = true,
        daysMask: Int = 0x7F,
        windowStartMinute: Int = 7 * 60,
        windowEndMinute: Int = 19 * 60,
        countPerDay: Int = 4,
        caption: String = "",
        hashtags: List<String> = emptyList(),
        queue: List<String> = listOf("img1", "img2", "img3", "img4"),
        postedCount: Int = 0,
        lastPostedSlotKey: String? = null,
        exhaustedNotifiedFor: Int? = null,
    ) = MemeMachineConfig(
        enabled = enabled,
        daysMask = daysMask,
        windowStartMinute = windowStartMinute,
        windowEndMinute = windowEndMinute,
        countPerDay = countPerDay,
        caption = caption,
        hashtags = hashtags,
        queue = queue,
        postedCount = postedCount,
        lastPostedSlotKey = lastPostedSlotKey,
        exhaustedNotifiedFor = exhaustedNotifiedFor,
    )

    @Test
    fun fourSlotsSpreadEvenlyInsideTwelveHourWindow() {
        val cfg = config()
        val date = java.time.LocalDate.of(2026, 12, 24) // Thursday
        val slots = MemeMachine.slotsForDay(cfg, date, zone)
        assertEquals(4, slots.size)
        // Window: 7:00 -> 19:00 (720 minutes), 4 slots of 180 minutes.
        // Centers: 8:30, 11:30, 14:30, 17:30
        val fireTimes = slots.map { ZonedDateTime.ofInstant(java.time.Instant.ofEpochSecond(it.fireAtSec), zone).toLocalTime() }
        assertEquals("08:30", fireTimes[0].format(java.time.format.DateTimeFormatter.ofPattern("HH:mm")))
        assertEquals("11:30", fireTimes[1].format(java.time.format.DateTimeFormatter.ofPattern("HH:mm")))
        assertEquals("14:30", fireTimes[2].format(java.time.format.DateTimeFormatter.ofPattern("HH:mm")))
        assertEquals("17:30", fireTimes[3].format(java.time.format.DateTimeFormatter.ofPattern("HH:mm")))
        // Spacing is even
        val gaps = fireTimes.zipWithNext { a, b -> java.time.Duration.between(a, b).toMinutes() }
        assertTrue(gaps.all { it == 180L })
    }

    @Test
    fun slotsAreEmptyOnDeselectedDays() {
        // Friday = bit 5
        val cfg = config(daysMask = 1 shl 5)
        val saturday = java.time.LocalDate.of(2026, 12, 26)
        val friday = java.time.LocalDate.of(2026, 12, 25)
        assertEquals(0, MemeMachine.slotsForDay(cfg, saturday, zone).size)
        assertEquals(4, MemeMachine.slotsForDay(cfg, friday, zone).size)
    }

    @Test
    fun nextDueSlotRespectsPendingKeyAndTime() {
        val cfg = config()
        val friday = java.time.LocalDate.of(2026, 12, 25)
        val morning = ZonedDateTime.of(friday, java.time.LocalTime.of(8, 29), zone).toInstant().toEpochMilli()
        assertNull("8:29 is before the first slot (8:30)", MemeMachine.nextDueSlot(cfg, morning, zone))
        val afterFirst = ZonedDateTime.of(friday, java.time.LocalTime.of(8, 31), zone).toInstant().toEpochMilli()
        val due = MemeMachine.nextDueSlot(cfg, afterFirst, zone)
        assertEquals("2026-12-25#0", due?.key)
        // Once the first slot is posted it must not appear again
        val posted = cfg.copy(lastPostedSlotKey = "2026-12-25#0", postedCount = 1)
        val dueLater = MemeMachine.nextDueSlot(posted, ZonedDateTime.of(friday, java.time.LocalTime.of(8, 31), zone).toInstant().toEpochMilli(), zone)
        assertNull("8:31 is before the second slot (11:30), nothing due", dueLater)
    }

    @Test
    fun lastPostedSlotKeyIsOrderedAcrossDays() {
        val cfg = config(lastPostedSlotKey = "2026-12-25#3")
        val friday = java.time.LocalDate.of(2026, 12, 26)
        val allSlots = MemeMachine.slotsForDay(cfg, friday, zone)
        // All of the next day's slots are newer than the last posted key
        assertEquals(4, MemeMachine.pendingSlots(cfg, ZonedDateTime.of(friday, java.time.LocalTime.of(7, 30), zone).toInstant().toEpochMilli(), zone).size)
        assertTrue(allSlots.all { it.key > "2026-12-25#3" })
    }

    @Test
    fun exhaustionNotificationOnlyWhenQueueIsEmptyAndNotYetNotified() {
        val full = config(queue = listOf("img1"))
        assertNull(MemeMachine.exhaustionNotificationKey(full))
        val empty = config(queue = emptyList(), postedCount = 3, exhaustedNotifiedFor = null)
        assertEquals(3, MemeMachine.exhaustionNotificationKey(empty))
        // Already notified at this posted count -> no repeat
        val notified = config(queue = emptyList(), postedCount = 3, exhaustedNotifiedFor = 3)
        assertNull(MemeMachine.exhaustionNotificationKey(notified))
    }

    @Test
    fun formatContentCombinesCaptionImageAndTags() {
        val cfg = config(caption = "funny moment", hashtags = listOf("Meme", "Meme", "walls"))
        val content = MemeMachine.formatContent(cfg, "https://blossom.example.net/img.jpg")
        assertTrue(content.contains("funny moment"))
        assertTrue(content.contains("https://blossom.example.net/img.jpg"))
        assertTrue(content.contains("#meme"))
        assertTrue(content.contains("#walls"))
        assertEquals(1, content.split("#meme").size - 1)
    }

    @Test
    fun windowValidationRejectsInvertedWindows() {
        assertFalse(config(windowStartMinute = 18 * 60, windowEndMinute = 7 * 60).windowIsValid())
        assertTrue(config(windowStartMinute = 7 * 60, windowEndMinute = 19 * 60).windowIsValid())
        assertFalse(config(windowStartMinute = 7 * 60, windowEndMinute = 7 * 60).windowIsValid())
    }
}
