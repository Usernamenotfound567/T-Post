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
 * Every bridge gets its own slot in time ([BridgeSyncStagger]): its wakeup
 * sits on a wall-clock grid of one sync interval, shifted by a stable per-bridge
 * offset derived from its Nostr pubkey. Bridges therefore never line up — not
 * when several are created together, and not when the device wakes up with all
 * of them overdue.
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
     * Without [explicitTriggerAtMillis] the wakeup is the next point on the
     * bridge's own interval grid after now, so it lands between
     * `interval - stagger window` and `interval` from now and keeps the same
     * phase on every following cycle.
     *
     * @param explicitTriggerAtMillis optional override (used when preserving a
     *   future schedule across reboot).
     */
    fun schedule(
        bridge: FacebookBridgeEntity,
        explicitTriggerAtMillis: Long? = null,
    ): Long {
        val intervalMinutes = bridge.syncIntervalMinutes.coerceAtLeast(MIN_INTERVAL_MINUTES)
        val offsetMs = staggerOffset(bridge, intervalMinutes)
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
     * Re-schedules alarms for every enabled bridge after reboot, app update,
     * time change, or cold start.
     *
     * Bridges that are overdue — the device was off, or the app was just
     * updated — each run shortly after start, but at their own staggered
     * moment instead of all fifteen seconds in. A still-valid future wakeup is
     * kept in the same cycle but moved onto the bridge's staggered grid, so
     * bridges that used to fire together are spread out from the first cycle.
     *
     * Returns a map of `bridgeId -> scheduledTriggerAtMillis`.
     */
    fun rescheduleAll(bridges: List<FacebookBridgeEntity>): Map<Long, Long> {
        val now = System.currentTimeMillis()
        val scheduled = LinkedHashMap<Long, Long>()
        for (bridge in bridges) {
            if (!bridge.enabled) {
                cancel(bridge.id)
                continue
            }
            val intervalMinutes = bridge.syncIntervalMinutes.coerceAtLeast(MIN_INTERVAL_MINUTES)
            val next = bridge.nextSyncAt
            val triggerAt = when {
                // Overdue while device was off — run shortly after boot/start,
                // one bridge after another.
                next != null && next <= now ->
                    now + BridgeSyncStagger.catchUpDelayMs(bridge.nostrPubkey, intervalMinutes)
                // Valid future alarm within 2x interval — keep the cycle, fix the phase.
                next != null && next <= now + intervalMinutes * 120_000L ->
                    rephase(next, intervalMinutes, staggerOffset(bridge, intervalMinutes), now)
                else -> null
            }
            scheduled[bridge.id] = schedule(bridge, explicitTriggerAtMillis = triggerAt)
        }
        return scheduled
    }

    /** This bridge's stable shift inside its interval, derived from its Nostr pubkey. */
    private fun staggerOffset(bridge: FacebookBridgeEntity, intervalMinutes: Int): Long =
        BridgeSyncStagger.offsetFor(bridge.nostrPubkey.ifBlank { bridge.id.toString() }, intervalMinutes)

    /**
     * Moves a still-valid future wakeup [nextSyncAt] onto the bridge's own grid
     * without postponing it: the result falls in the same cycle (no later than
     * the original time) and never earlier than a few seconds from [now].
     */
    private fun rephase(nextSyncAt: Long, intervalMinutes: Int, offsetMs: Long, now: Long): Long {
        val intervalMs = intervalMinutes * 60_000L
        val candidate = BridgeSyncStagger.nextGridTimeMs(nextSyncAt - intervalMs, intervalMinutes, offsetMs)
        return if (candidate > now + 5_000L) candidate else candidate + intervalMs
    }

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
