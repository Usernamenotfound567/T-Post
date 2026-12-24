package social.tbone.meme

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import social.tbone.R
import timber.log.Timber
import javax.inject.Inject

/**
 * Short-lived foreground service (`dataSync`) that wakes the device via the
 * Meme Machine alarm, runs the due-slot check, then stops itself cleanly.
 */
@AndroidEntryPoint
class MemeMachinePublishService : Service() {

    @Inject lateinit var manager: MemeMachineManager

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureNotificationChannel()
        val mode = intent?.getStringExtra(EXTRA_MODE) ?: MODE_PUBLISH
        val notif = buildNotification(if (mode == MODE_RESCHEDULE) "Checking Meme Machine…" else "Posting meme…")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        serviceScope.launch {
            try {
                if (mode == MODE_PUBLISH) {
                    manager.runDueSlots()
                } else {
                    manager.getConfig() // touch state, then re-arm
                    manager.saveConfig(manager.getConfig())
                }
            } catch (t: Throwable) {
                Timber.e(t, "meme-service: error handling mode=%s", mode)
            } finally {
                stopSelf(startId)
            }
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Meme Machine",
                NotificationManager.IMPORTANCE_MIN,
            ).apply {
                description = "Meme Machine background publishing"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("T-Post")
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()

    companion object {
        private const val CHANNEL_ID = "tpost_meme_machine_service"
        private const val NOTIF_ID = 42_100
        private const val EXTRA_MODE = "meme_mode"
        private const val MODE_PUBLISH = "publish"
        private const val MODE_RESCHEDULE = "reschedule"

        fun startPublish(context: Context) {
            val intent = Intent(context, MemeMachinePublishService::class.java).apply {
                putExtra(EXTRA_MODE, MODE_PUBLISH)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun startReschedule(context: Context) {
            val intent = Intent(context, MemeMachinePublishService::class.java).apply {
                putExtra(EXTRA_MODE, MODE_RESCHEDULE)
            }
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
