package social.tbone.outbox

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import social.tbone.R
import social.tbone.Tunables
import social.tbone.account.AccountRepository
import social.tbone.account.signer.NostrSignerFactory
import social.tbone.bridge.BridgeRelayPublisher
import social.tbone.db.OutboxDao
import social.tbone.db.OutboxPostEntity
import social.tbone.db.OutboxStatus
import social.tbone.media.blossom.BlossomClient
import social.tbone.media.blossom.BlossomUploader
import social.tbone.nostr.UnsignedEvent
import social.tbone.security.AppLockManager
import social.tbone.settings.AppSettings
import timber.log.Timber
import java.io.File

class OutboxWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface OutboxEntryPoint {
        fun outboxDao(): OutboxDao
        fun accountRepository(): AccountRepository
        fun signerFactory(): NostrSignerFactory
        fun blossomUploader(): BlossomUploader
        fun relayPublisher(): BridgeRelayPublisher
        fun appSettings(): AppSettings
        fun appLockManager(): AppLockManager
    }

    override suspend fun doWork(): Result = workMutex.withLock {
        ensureNotificationChannel()
        setForeground(createForegroundInfo("Checking outbox…"))

        val entryPoint = EntryPointAccessors.fromApplication(
            applicationContext,
            OutboxEntryPoint::class.java,
        )
        val dao = entryPoint.outboxDao()
        val appLockManager = entryPoint.appLockManager()
        val accountRepo = entryPoint.accountRepository()
        val signerFactory = entryPoint.signerFactory()
        val blossomUploader = entryPoint.blossomUploader()
        val relayPublisher = entryPoint.relayPublisher()

        // Scope this run to what its constraint and input allow: the CONNECTED
        // work must never touch "Wi-Fi only" posts, and "Send Now" targets one
        // post. Empty after filtering → exit before flashing the foreground
        // notification for a no-op run.
        val allowUnmetered = inputData.getBoolean(KEY_ALLOW_UNMETERED, false)
        val onlyPostId = inputData.getLong(KEY_ONLY_POST_ID, NO_POST_FILTER)
        val pending = selectPending(dao.getPendingPosts(), allowUnmetered, onlyPostId)
        if (pending.isEmpty()) return@withLock Result.success()

        var needsRetry = false
        val now = System.currentTimeMillis()

        for (post in pending) {
            if (post.expiresAtEpochMs != null && now > post.expiresAtEpochMs) {
                dao.updatePost(
                    post.copy(
                        status = OutboxStatus.FAILED,
                        lastError = "Expired before network became available",
                    ),
                )
                postStatusNotification(
                    post.id.toInt(),
                    "Queued post expired",
                    "Could not send before expiration.",
                )
                continue
            }

            if (appLockManager.isLocked.value) {
                dao.updatePost(post.copy(status = OutboxStatus.WAITING_UNLOCK))
                postStatusNotification(
                    post.id.toInt(),
                    "Queued post ready to send",
                    "Tap to unlock T-Post and publish.",
                )
                needsRetry = true
                continue
            }

            val signer = signerFactory.forPubkey(post.accountNpub)
            if (signer == null) {
                dao.updatePost(
                    post.copy(
                        status = OutboxStatus.WAITING_UNLOCK,
                        lastError = "Signer unavailable while locked",
                    ),
                )
                postStatusNotification(
                    post.id.toInt(),
                    "Queued post ready to send",
                    "Tap to unlock T-Post and publish.",
                )
                needsRetry = true
                continue
            }

            // Phase 1: Blossom upload for any attachments not yet uploaded
            val attachments = dao.getAttachmentsForPost(post.id)
            var uploadFailed = false
            if (attachments.isNotEmpty()) {
                dao.updatePost(post.copy(status = OutboxStatus.UPLOADING))
                setForeground(createForegroundInfo("Uploading media for queued post…"))
                for (att in attachments) {
                    if (att.uploadedUrl != null) continue
                    val file = File(att.localFilePath)
                    if (!file.exists()) {
                        dao.updatePost(
                            post.copy(
                                status = OutboxStatus.FAILED,
                                lastError = "Attachment file missing",
                            ),
                        )
                        uploadFailed = true
                        break
                    }
                    try {
                        val url = blossomUploader.upload(
                            file = file,
                            mime = att.mimeType,
                            preferredServer = null,
                            signer = signer,
                            alt = "Outbox attachment",
                            extension = file.extension.ifBlank { "bin" },
                        )
                        val sha256 = runCatching { BlossomClient.sha256Hex(file) }.getOrNull()
                        dao.updateAttachment(
                            att.copy(
                                uploadedUrl = url,
                                uploadedSha256 = sha256,
                            ),
                        )
                    } catch (e: Exception) {
                        Timber.w(e, "Outbox Blossom upload failed for post %d", post.id)
                        dao.updatePost(
                            post.copy(
                                status = OutboxStatus.WAITING_NETWORK,
                                lastError = e.message ?: "Blossom upload failed",
                                retryCount = post.retryCount + 1,
                            ),
                        )
                        uploadFailed = true
                        needsRetry = true
                        break
                    }
                }
            }
            if (uploadFailed) continue

            // Phase 2: Publish Nostr event
            dao.updatePost(post.copy(status = OutboxStatus.PUBLISHING))
            runCatching { setForeground(createForegroundInfo("Publishing queued post…")) }
            try {
                val updatedAttachments = dao.getAttachmentsForPost(post.id)
                val urls = updatedAttachments.mapNotNull { it.uploadedUrl }
                val finalContent = if (urls.isEmpty()) {
                    post.content
                } else {
                    (listOf(post.content.trim()).filter { it.isNotEmpty() } + urls).joinToString("\n\n")
                }

                val tags = mutableListOf<JsonArray>()
                post.contentWarning?.takeIf { it.isNotBlank() }?.let { cw ->
                    tags.add(JsonArray(listOf(JsonPrimitive("content-warning"), JsonPrimitive(cw))))
                }
                for (att in updatedAttachments) {
                    val url = att.uploadedUrl ?: continue
                    val imeta = mutableListOf(
                        JsonPrimitive("imeta"),
                        JsonPrimitive("url $url"),
                        JsonPrimitive("m ${att.mimeType}"),
                    )
                    att.uploadedSha256?.let { imeta.add(JsonPrimitive("x $it")) }
                    tags.add(JsonArray(imeta))
                }

                val unsigned = UnsignedEvent(
                    kind = 1,
                    content = finalContent,
                    tags = tags,
                    createdAt = System.currentTimeMillis() / 1000L,
                    pubkey = signer.pubkey,
                )
                val signed = signer.signEvent(unsigned).getOrThrow()
                val account = accountRepo.getAccount(post.accountNpub)
                val relays = account?.effectiveRelays()?.ifEmpty { Tunables.NEW_INSTALL_RELAYS }
                    ?: Tunables.NEW_INSTALL_RELAYS
                val report = relayPublisher.publish(signed, relays)
                if (!report.succeeded) {
                    error("No relays accepted the event")
                }

                dao.updatePost(
                    post.copy(
                        status = OutboxStatus.SENT,
                        lastError = null,
                        sentAtEpochMs = System.currentTimeMillis(),
                    ),
                )
                // Sent posts stay in the Outbox for offline reading: keep the
                // row AND the local media copies. Cleanup happens only when the
                // user manually deletes the post (OutboxViewModel.deletePost).
                if (post.notifyOnSent) {
                    postStatusNotification(
                        post.id.toInt(),
                        "Queued post sent",
                        finalContent.take(80),
                    )
                }
            } catch (e: Exception) {
                Timber.w(e, "Outbox Nostr publish failed for post %d", post.id)
                dao.updatePost(
                    post.copy(
                        status = OutboxStatus.WAITING_NETWORK,
                        lastError = e.message ?: "Relay publish failed",
                        retryCount = post.retryCount + 1,
                    ),
                )
                needsRetry = true
            }
        }

        return@withLock if (needsRetry) Result.retry() else Result.success()
    }

    private fun createForegroundInfo(text: String): ForegroundInfo {
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("T-Post Outbox")
            .setContentText(text)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                FOREGROUND_NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            ForegroundInfo(FOREGROUND_NOTIF_ID, notification)
        }
    }

    private fun postStatusNotification(id: Int, title: String, text: String) {
        val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .build()
        nm.notify(10_000 + id, notification)
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Outbox Sync",
                NotificationManager.IMPORTANCE_LOW,
            )
            nm.createNotificationChannel(channel)
        }
    }

    companion object {
        private const val CHANNEL_ID = "tpost_outbox"
        private const val FOREGROUND_NOTIF_ID = 4201

        /** Input: this run may drain posts flagged `requireUnmetered`. */
        internal const val KEY_ALLOW_UNMETERED = "allow_unmetered"

        /** Input: when != [NO_POST_FILTER], drain only that post id (Send Now). */
        internal const val KEY_ONLY_POST_ID = "only_post_id"

        internal const val NO_POST_FILTER = -1L

        /**
         * Serialises runs across the three unique works: two can be eligible
         * at the same instant (e.g. Wi-Fi just connected), and without this
         * they could upload/publish the same post twice.
         */
        private val workMutex = Mutex()

        /**
         * Pure selection rule (unit-tested): which pending posts this run may
         * process, given its input flags.
         */
        internal fun selectPending(
            pending: List<OutboxPostEntity>,
            allowUnmetered: Boolean,
            onlyPostId: Long,
        ): List<OutboxPostEntity> = when {
            onlyPostId != NO_POST_FILTER -> pending.filter { it.id == onlyPostId }
            allowUnmetered -> pending
            else -> pending.filter { !it.requireUnmetered }
        }
    }
}
