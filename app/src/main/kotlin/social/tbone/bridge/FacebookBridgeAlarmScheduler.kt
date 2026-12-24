package social.tbone.bridge

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import dagger.hilt.android.qualifiers.ApplicationContext
import social.tbone.bridge.BridgeSyncStagger
import social.tbone.db.FacebookBridgeEntity
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Schedules and cancels per-bridge [AlarmManager] RTC_WAKEUP alarms.
 *
 * Uses [AlarmManager.setExactAndAllowWhileIdle] when exact alarms are permitted
 * (always on API 26–30; when user-granted on API 31+), and falls back cleanly
 * to [AlarmManager.setAndAllowWhileIdle] so background wakeup sync works out of
 * the box without crashing or requiring manual Settings grants.
 *
 * Every enabled bridge owns a distinct wall-clock minute mark inside its sync
 * interval: the whole enabled set is re-balanced whenever the set changes (a
 * bridge is added, removed, enabled/disabled or its interval changes) and each
 * bridge's wakeup is placed on the grid `k * interval + offset`. Bridges never
 * pile up in the same few seconds — not when several are created together, not
 * after a reboot with everything overdue, and not when a new bridge is added
 * to an already-running set (every existing bridge shifts to a new mark).
 */
@Singleton
class FacebookBridgeAlarmScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    private val alarmManager: AlarmManager
        get() = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    /** True when the OS permits exact Doze-wakeup alarms. */
    fun canScheduleExactAlarms(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { alarmManager.canScheduleExactAlarms() }.getOrDefault(false)
        } else {
            true
        }

    /**
     * Schedules the next wakeup for [bridge] and returns the scheduled trigger
     * timestamp in epoch milliseconds.
     *
     * @param enabledBridges the full set of enabled bridges (including [bridge])
     *   that this bridge's mark is derived from. When empty, the bridge is
     *   treated as the only enabled bridge (mark 0).
     * @param explicitTriggerAtMillis optional override (used when preserving a
     *   future schedule across reboot).
     */
    fun schedule(
        bridge: FacebookBridgeEntity,
        enabledBridges: List<FacebookBridgeEntity> = emptyList(),
        explicitTriggerAtMillis: Long? = null,
    ): Long {
        val intervalMinutes = bridge.syncIntervalMinutes.coerceAtLeast(MIN_INTERVAL_MINUTES)
        val offsetMs = slotOffsetMs(bridge, enabledBridges, intervalMinutes)
        val now = System.currentTimeMillis()
        val triggerAt = explicitTriggerAtMillis?.coerceAtLeast(now + 5_000L)
            ?: BridgeSyncStagger.nextGridTimeMs(now, intervalMinutes, offsetMs)

        val pi = pendingIntentFor(bridge.id)
        scheduleWakeup(triggerAt, pi)
        Timber.i(
            "fb-bridge: scheduled alarm for bridge=%d (%s) in %d min (offset %d s, exact=%b)",
            bridge.id,
            bridge.fbName,
            ((triggerAt - now) / 60_000L).coerceAtLeast(0L),
            offsetMs / 1_000L,
            canScheduleExactAlarms(),
        )
        return triggerAt
    }

    /** Cancels any pending alarm for [bridgeId]. */
    fun cancel(bridgeId: Long) {
        runCatching {
            alarmManager.cancel(pendingIntentFor(bridgeId))
        }.onFailure { Timber.w(it, "fb-bridge: failed cancelling alarm for bridge=%d", bridgeId) }
    }

    /** Cancels alarms for all supplied [bridges] (used on duress wipe). */
    fun cancelAll(bridges: List<FacebookBridgeEntity>) {
        bridges.forEach { cancel(it.id) }
    }

    /**
     * Re-schedules alarms for every bridge after reboot, app update, time change,
     * or cold start.
     *
     * Bridges that are overdue — the device was off, or the app was just updated —
     * each run shortly after start, but at their own staggered moment instead of
     * all fifteen seconds in. A still-valid future wakeup is kept in the same
     * cycle but moved onto the bridge's phase-correct grid position, so bridges
     * that used to fire together are spread out from the first cycle.
     *
     * Returns a map of `bridgeId -> scheduledTriggerAtMillis`.
     */
    fun rescheduleAll(bridges: List<FacebookBridgeEntity>): Map<Long, Long> {
        val now = System.currentTimeMillis()
        val enabled = enabledSorted(bridges)
        val scheduled = LinkedHashMap<Long, Long>()
        for (bridge in bridges) {
            if (!bridge.enabled) {
                cancel(bridge.id)
                continue
            }
            val index = enabled.indexOfFirst { it.id == bridge.id }.coerceAtLeast(0)
            val intervalMinutes = bridge.syncIntervalMinutes.coerceAtLeast(MIN_INTERVAL_MINUTES)
            val offsetMs = slotOffsetMs(bridge, enabled, intervalMinutes)
            val next = bridge.nextSyncAt
            val triggerAt = when {
                // Overdue while device was off — run shortly after boot/start,
                // one bridge after another.
                next != null && next <= now ->
                    now + BridgeSyncStagger.catchUpDelayMs(index, enabled.size, intervalMinutes)
                // Valid future alarm within 2x interval — keep the cycle, fix the phase.
                next != null && next <= now + intervalMinutes * 120_000L ->
                    BridgeSyncStagger.rephaseTriggerAt(next, intervalMinutes, offsetMs, now)
                else -> null
            }
            scheduled[bridge.id] = schedule(bridge, enabled, explicitTriggerAtMillis = triggerAt)
        }
        return scheduled
    }

    /**
     * This bridge's distinct minute-mark offset inside its interval, derived
     * from its position in the enabled set. Two bridges in the set never share
     * a wall-clock minute mark.
     */
    private fun slotOffsetMs(
        bridge: FacebookBridgeEntity,
        enabledBridges: List<FacebookBridgeEntity>,
        intervalMinutes: Int,
    ): Long {
        val enabled = enabledBridges.filter { it.enabled }.sortedBy { it.id }
        if (enabled.isEmpty()) return 0L
        val index = enabled.indexOfFirst { it.id == bridge.id }
        if (index < 0) return 0L
        return BridgeSyncStagger.slotOffsetMs(index, enabled.size, intervalMinutes)
    }

    private fun enabledSorted(bridges: List<FacebookBridgeEntity>): List<FacebookBridgeEntity> =
        bridges.filter { it.enabled }.sortedBy { it.id }

    private fun scheduleWakeup(triggerAtMillis: Long, pendingIntent: PendingIntent) {
        val am = alarmManager
        if (canScheduleExactAlarms()) {
            try {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pendingIntent)
                return
            } catch (se: SecurityException) {
                Timber.w(se, "fb-bridge: exact alarm denied, falling back to inexact wakeup")
            }
        }
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pendingIntent)
    }

    private fun pendingIntentFor(bridgeId: Long): PendingIntent {
        val intent = Intent(context, FacebookBridgeAlarmReceiver::class.java).apply {
            action = ACTION_SYNC_ALARM
            putExtra(EXTRA_BRIDGE_ID, bridgeId)
        }
        val requestCode = REQUEST_CODE_BASE + (bridgeId % 100_000L).toInt()
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    companion object {
        /** Unique to T-Post so it never collides with side-by-side T-Bone installs. */
        const val ACTION_SYNC_ALARM = "social.tpost.FB_BRIDGE_ALARM"
        const val EXTRA_BRIDGE_ID = "bridge_id"
        const val MIN_INTERVAL_MINUTES = 15
        private const val REQUEST_CODE_BASE = 740_000
    }
}
