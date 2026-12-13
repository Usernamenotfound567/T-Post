package social.tbone.bridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import social.tbone.MainActivity
import social.tbone.R
import timber.log.Timber
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject

/**
 * Short-lived `dataSync` foreground service started by [FacebookBridgeAlarmReceiver]
 * when an AlarmManager wakeup fires.
 *
 * Downloading post photos, uploading them to Blossom, and confirming relay `OK`
 * responses can take longer than BroadcastReceiver's ~10s ANR window. Running
 * inside a short-lived foreground service with a bounded partial WakeLock keeps
 * the sync reliable across Doze and OEM battery managers, and calls [stopSelf]
 * as soon as the sync finishes.
 */
@AndroidEntryPoint
class FacebookBridgeSyncService : Service() {

    @Inject lateinit var bridgeManager: FacebookBridgeManager

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Timber.e(throwable, "fb-bridge: uncaught error in FacebookBridgeSyncService")
    }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)
    private val activeJobs = AtomicInteger(0)
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureForeground()
        acquireWakeLock()

        val bridgeId = intent?.getLongExtra(FacebookBridgeAlarmScheduler.EXTRA_BRIDGE_ID, -1L) ?: -1L
        activeJobs.incrementAndGet()

        serviceScope.launch {
            try {
                if (bridgeId > 0L) {
                    bridgeManager.syncBridge(bridgeId, rescheduleAfter = true)
                } else {
                    bridgeManager.syncAllEnabledBridges()
                }
            } catch (e: Exception) {
                Timber.w(e, "fb-bridge: background sync job failed (bridgeId=%d)", bridgeId)
            } finally {
                if (activeJobs.decrementAndGet() <= 0) {
                    releaseWakeLock()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun ensureForeground() {
        createChannel()
        val notification = buildNotification()
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceType)
        }.onFailure {
            Timber.w(it, "fb-bridge: startForeground failed")
        }
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Social bridge sync",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Background wakeups that check bridged social accounts for new posts"
                setShowBadge(false)
            },
        )
    }

    private fun buildNotification(): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            NOTIFICATION_ID,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_calendar)
            .setContentTitle("Social bridges")
            .setContentText("Checking for new posts…")
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(contentIntent)
            .build()
    }

    /**
     * Arms a fresh wake-lock window for the sync that is starting. Each bridge
     * alarm starts the service on its own, so a bridge that is publishing a
     * batch of posts — kept apart in time on purpose — is not cut off by a
     * timeout that began with an earlier bridge's sync.
     */
    @Synchronized
    private fun acquireWakeLock() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tpost:fb_bridge_sync").apply {
            setReferenceCounted(false)
            acquire(WAKE_LOCK_TIMEOUT_MS)
        }
    }

    @Synchronized
    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
    }

    companion object {
        private const val CHANNEL_ID = "fb_bridge_sync"
        private const val NOTIFICATION_ID = 7401
        private const val WAKE_LOCK_TIMEOUT_MS = 3L * 60_000L

        fun intentForBridge(context: Context, bridgeId: Long): Intent =
            Intent(context, FacebookBridgeSyncService::class.java).apply {
                putExtra(FacebookBridgeAlarmScheduler.EXTRA_BRIDGE_ID, bridgeId)
            }
    }
}
