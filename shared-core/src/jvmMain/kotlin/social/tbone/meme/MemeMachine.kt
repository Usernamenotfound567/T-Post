package social.tbone.meme

import kotlinx.serialization.Serializable
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * The Meme Machine — a tool that posts pictures (with an optional caption and
 * hashtags) on a schedule.
 *
 * **Timing.** Within a selected day, the machine spreads exactly [MemeMachineConfig.countPerDay]
 * posts evenly across the configured window — e.g. a 12-hour window with 4
 * posts posts at the centre of each 3-hour segment (8:30, 11:30, 14:30, 17:30
 * for a 7:00–19:00 window). Off-window days post nothing.
 *
 * **Queue.** Images come from a user-managed queue, oldest first. When the
 * queue empties, the machine stops posting and notifies the user (once per
 * exhaustion) — it never crashes or silently loops forever.
 *
 * **Idempotency.** Each slot has a stable key (`YYYY-MM-DD#i`). Slots already
 * posted (key <= [MemeMachineConfig.lastPostedSlotKey], lexicographic on
 * `YYYY-MM-DD#\d+`) are never re-posted. Slots remain pending while the machine
 * is off or the app was killed; they fire on the first check after they pass.
 */
@Serializable
data class MemeMachineConfig(
    val enabled: Boolean = true,
    /** Bit 0 = Sunday … bit 6 = Saturday. 0x7F = every day. */
    val daysMask: Int = 0x7F,
    /** Window start, minutes from midnight (0..1439). */
    val windowStartMinute: Int = 7 * 60,
    /** Window end, minutes from midnight (0..1439). */
    val windowEndMinute: Int = 19 * 60,
    /** Exact number of posts per selected day. */
    val countPerDay: Int = 4,
    /** Optional caption placed above the image/hashtag line. */
    val caption: String = "",
    /** Hashtags (without leading '#'). */
    val hashtags: List<String> = emptyList(),
    /** Remaining images in posting order (paths / content URIs). */
    val queue: List<String> = emptyList(),
    /** Total posts the machine has made, ever. */
    val postedCount: Int = 0,
    /** Key of the most recently posted slot (`YYYY-MM-DD#i`), or null. */
    val lastPostedSlotKey: String? = null,
    /** Posted count at which the user was last notified about a depleted queue. */
    val exhaustedNotifiedFor: Int? = null,
    val createdAtSec: Long = System.currentTimeMillis() / 1000L,
) {
    /** The day of the week in `daysMask` (Sunday = 0 … Saturday = 6). */
    fun isSelectedDay(date: LocalDate): Boolean {
        val day = date.dayOfWeek.value % 7 // ISO weekdays: Monday=1 … Sunday=7; % 7 => Sunday=0
        return (daysMask shr day) and 1 == 1
    }

    /** True when the window is valid (start < end, both in range). */
    fun windowIsValid(): Boolean =
        windowStartMinute in 0..1439 && windowEndMinute in 0..1439 && windowStartMinute < windowEndMinute

    /** True when the machine may post anything at all right now. */
    fun isOperational(): Boolean =
        enabled && windowIsValid() && countPerDay > 0 && queue.isNotEmpty()
}

/** A single scheduled post slot of the machine. */
data class MemeMachineSlot(
    val key: String,
    val slotIndex: Int,
    val fireAtSec: Long,
)

object MemeMachine {

    private const val KEY_DATE_FORMAT = "yyyy-MM-dd"

    /** All slots for [date], in order, or an empty list when the day is deselected. */
    fun slotsForDay(config: MemeMachineConfig, date: LocalDate, zone: ZoneId): List<MemeMachineSlot> {
        if (!config.isSelectedDay(date)) return emptyList()
        if (config.countPerDay <= 0 || !config.windowIsValid()) return emptyList()
        val start = date.atTime(windowStartOf(config)).atZone(zone)
        val end = date.atTime(windowEndOf(config)).atZone(zone)
        val spanMs = end.toInstant().toEpochMilli() - start.toInstant().toEpochMilli()
        if (spanMs <= 0L) return emptyList()
        val stepMs = spanMs / config.countPerDay
        return (0 until config.countPerDay).map { i ->
            // Centres of equal segments: the window is split into N equal parts and
            // one post lands in the middle of each.
            val fireAtMs = start.toInstant().toEpochMilli() + stepMs * i + stepMs / 2
            MemeMachineSlot(
                key = "${date.format(DateTimeFormatter.ofPattern(KEY_DATE_FORMAT))}#$i",
                slotIndex = i,
                fireAtSec = fireAtMs / 1000L,
            )
        }
    }

    /** Today's pending slots in order (the ones that have not been posted yet). */
    fun pendingSlots(config: MemeMachineConfig, nowMs: Long, zone: ZoneId): List<MemeMachineSlot> {
        val now = ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(nowMs), zone)
        val today = now.toLocalDate()
        return slotsForDay(config, today, zone)
            .filter { slot -> slot.key > (config.lastPostedSlotKey ?: "") }
            .sortedBy { it.fireAtSec }
    }

    /**
     * The first slot whose time has passed and that has not been posted yet —
     * the one the machine should publish right now. Returns null when nothing
     * is due.
     */
    fun nextDueSlot(config: MemeMachineConfig, nowMs: Long, zone: ZoneId): MemeMachineSlot? {
        val nowSec = nowMs / 1000L
        return pendingSlots(config, nowMs, zone).firstOrNull { it.fireAtSec <= nowSec }
    }

    /** True when the queue is empty — the machine must stop posting and notify the user. */
    fun isExhausted(config: MemeMachineConfig): Boolean = config.enabled && config.queue.isEmpty()

    /**
     * Key of the exhaustion notification to send: equals [postedCount] when the
     * queue is empty and the user has not been notified at this count yet.
     */
    fun exhaustionNotificationKey(config: MemeMachineConfig): Int? =
        if (config.enabled && config.queue.isEmpty() && config.exhaustedNotifiedFor != config.postedCount) {
            config.postedCount
        } else null

    /** The image to post (first in queue). */
    fun nextImage(config: MemeMachineConfig): String? = config.queue.firstOrNull()

    /** What the full content of a meme post looks like (caption + image URL + hashtags). */
    fun formatContent(config: MemeMachineConfig, mediaUrl: String? = null): String {
        val parts = mutableListOf<String>()
        config.caption.trim().takeIf { it.isNotEmpty() }?.let { parts += it }
        mediaUrl?.takeIf { it.isNotBlank() }?.let { parts += it }
        val tags = config.hashtags.map { it.trim().removePrefix("#").lowercase() }.filter { it.isNotEmpty() }.distinct()
        tags.forEach { parts += "#$it" }
        return parts.joinToString("\n\n")
    }

    private fun windowStartOf(config: MemeMachineConfig): LocalTime {
        val h = config.windowStartMinute / 60
        val m = config.windowStartMinute % 60
        return LocalTime.of(h, m)
    }

    private fun windowEndOf(config: MemeMachineConfig): LocalTime {
        val h = config.windowEndMinute / 60
        val m = config.windowEndMinute % 60
        return LocalTime.of(h, m)
    }
}
