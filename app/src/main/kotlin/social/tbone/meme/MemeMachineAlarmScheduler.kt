package social.tbone.meme

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import social.tbone.settings.AppSettings
import social.tbone.meme.MemeMachine
import social.tbone.meme.MemeMachineConfig
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Schedules (and cancels) the single wakeup the Meme Machine uses for its next
 * pending slot. The MachineManager re-arms the alarm whenever the configuration
 * or queue changes, and on boot / time change via [MemeMachineAlarmReceiver].
 */
@Singleton
class MemeMachineAlarmScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val appSettings: AppSettings,
) {
    private val alarmManager: AlarmManager
        get() = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    /**
     * Computes the next pending slot time (tomorrow's first slot if today has
     * none left) and arms the alarm. If the machine is disabled or the queue is
     * empty, the alarm is cancelled instead.
     */
    suspend fun rescheduleNext() {
        val cfg = appSettings.memeMachineConfig.first()
        cancel()
        if (!cfg.enabled || cfg.queue.isEmpty()) return
        if (!cfg.windowIsValid()) return

        val zone = java.time.ZoneId.systemDefault()
        val nowMs = System.currentTimeMillis()

        var nextTime: Long? = null
        val today = java.time.LocalDate.now(zone)
        val todaySlots = MemeMachine.slotsForDay(cfg, today, zone)
        nextTime = todaySlots.firstOrNull { it.fireAtSec * 1000L > nowMs && it.key > (cfg.lastPostedSlotKey ?: "") }?.fireAtSec?.let { it * 1000L }
        if (nextTime == null) {
            // Try the next 2 days for the first slot that hasn't passed.
            for (offset in 1..2) {
                val day = today.plusDays(offset.toLong())
                val slot = MemeMachine.slotsForDay(cfg, day, zone).firstOrNull()
                if (slot != null) {
                    nextTime = slot.fireAtSec * 1000L
                    break
                }
            }
        }
        if (nextTime == null) return
        schedule(nextTime!!)
    }

    fun schedule(fireAtMillis: Long) {
        if (fireAtMillis <= System.currentTimeMillis()) return
        val pi = pendingIntent(PendingIntent.FLAG_UPDATE_CURRENT) ?: return
        val target = fireAtMillis.coerceAtLeast(System.currentTimeMillis() + 5_000L)
        try {
            if (canScheduleExact()) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, target, pi)
            } else {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, target, pi)
            }
            Timber.i("meme-alarm: armed for %d", target)
        } catch (se: SecurityException) {
            Timber.w(se, "meme-alarm: exact alarm denied, falling back")
            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, target, pi)
        }
    }

    fun cancel() {
        val pi = pendingIntent(PendingIntent.FLAG_NO_CREATE) ?: return
        alarmManager.cancel(pi)
        pi.cancel()
        Timber.i("meme-alarm: cancelled")
    }

    private fun canScheduleExact(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()

    private fun pendingIntent(flags: Int): PendingIntent? {
        val intent = Intent(context, MemeMachineAlarmReceiver::class.java).apply {
            action = ACTION_MEME_MACHINE_ALARM
        }
        return PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            flags or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    companion object {
        const val ACTION_MEME_MACHINE_ALARM = "social.tpost.MEME_MACHINE_ALARM"
        private const val REQUEST_CODE = 555_000
    }
}
