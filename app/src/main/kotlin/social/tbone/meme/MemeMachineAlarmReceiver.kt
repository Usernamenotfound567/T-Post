package social.tbone.meme

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import timber.log.Timber

/**
 * Receives the single Meme Machine wakeup and boot/time-change broadcasts so
 * the next pending slot is always armed after the device restarts.
 */
class MemeMachineAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        Timber.i("meme-receiver: action=%s", action)

        when (action) {
            MemeMachineAlarmScheduler.ACTION_MEME_MACHINE_ALARM -> {
                MemeMachinePublishService.startPublish(context)
            }
            android.intent.action.BOOT_COMPLETED,
            android.intent.action.MY_PACKAGE_REPLACED,
            android.intent.action.TIME_SET,
            android.intent.action.TIMEZONE_CHANGED,
            android.intent.action.DATE_CHANGED,
            android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED,
            -> {
                MemeMachinePublishService.startReschedule(context)
            }
        }
    }
}
