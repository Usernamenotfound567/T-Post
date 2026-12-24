package social.tbone.meme

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.app.NotificationCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import social.tbone.R
import social.tbone.Tunables
import social.tbone.account.AccountRepository
import social.tbone.account.signer.NostrSignerFactory
import social.tbone.bridge.BridgeRelayPublisher
import social.tbone.media.FileKinds
import social.tbone.media.MediaProcessor
import social.tbone.media.PreparedMedia
import social.tbone.media.blossom.BlossomUploader
import social.tbone.nostr.EventKind
import social.tbone.nostr.UnsignedEvent
import social.tbone.settings.AppSettings
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import timber.log.Timber
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Android coordinator for the Meme Machine.
 *
 * Timing model (shared with the desktop build):
 *  - Posts are spread evenly across a daily window (default 7:00–19:00), one
 *    post per equal segment (e.g. 4 posts over 12h → 8:30, 11:30, 14:30, 17:30).
 *  - Off-window days post nothing.
 *  - The queue is a list of local image paths (copied into
 *    `filesDir/meme-queue/`), oldest first. When it empties, the machine stops
 *    posting and the user gets a notification — it never crashes or loops.
 *
 * Scheduling: a single alarm is kept for the next pending slot; the alarm
 * service runs [runDueSlots], which posts at most ONE slot per wakeup.
 */
@Singleton
class MemeMachineManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val appSettings: AppSettings,
    private val accountRepository: AccountRepository,
    private val signerFactory: NostrSignerFactory,
    private val mediaProcessor: MediaProcessor,
    private val blossomUploader: BlossomUploader,
    private val relayPublisher: BridgeRelayPublisher,
    private val alarmScheduler: MemeMachineAlarmScheduler,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val config: StateFlow<MemeMachineConfig> = appSettings.memeMachineConfig
        .stateIn(scope, SharingStarted.Eagerly, MemeMachineConfig())

    init {
        // Cold-start: re-arm the alarm for the next pending slot.
        scope.launch {
            runCatching { alarmScheduler.rescheduleNext() }
                .onFailure { Timber.w(it, "meme-machine: boot re-arm failed") }
        }
    }

    // ── Persistence / configuration ──────────────────────────────────────────

    suspend fun getConfig(): MemeMachineConfig = appSettings.memeMachineConfig.first()

    suspend fun saveConfig(config: MemeMachineConfig): MemeMachineConfig {
        appSettings.setMemeMachineConfig(config)
        alarmScheduler.rescheduleNext()
        return config
    }

    /** Copies picked images into private storage and appends them to the queue. */
    suspend fun addImages(uris: List<Uri>): MemeMachineConfig = withContext(Dispatchers.IO) {
        val cfg = appSettings.memeMachineConfig.first()
        val queueDir = File(context.filesDir, "meme-queue").apply { mkdirs() }
        val newPaths = mutableListOf<String>()
        for (uri in uris) {
            val displayName = displayNameOf(uri).ifBlank { "image-${System.currentTimeMillis()}" }
            val dest = File(queueDir, "meme_${System.currentTimeMillis()}_${displayName.substringAfterLast('/')}")
            val copied = runCatching {
                val copiedOk = context.contentResolver.openInputStream(uri)?.use { input ->
                    dest.outputStream().use { out -> input.copyTo(out) }
                    true
                } ?: false
                copiedOk
            }.getOrDefault(false)
            if (copied && dest.exists() && dest.length() > 0) {
                newPaths += dest.absolutePath
            } else {
                runCatching { dest.delete() }
            }
        }
        val next = cfg.copy(
            queue = cfg.queue + newPaths,
            exhaustedNotifiedFor = null, // fresh images re-arm the notification
        )
        appSettings.setMemeMachineConfig(next)
        alarmScheduler.rescheduleNext()
        next
    }

    suspend fun removeImageAt(index: Int): MemeMachineConfig = withContext(Dispatchers.IO) {
        val cfg = appSettings.memeMachineConfig.first()
        if (index < 0 || index >= cfg.queue.size) return@withContext cfg
        runCatching { File(cfg.queue[index]).delete() }
        val next = cfg.copy(queue = cfg.queue.filterIndexed { i, _ -> i != index })
        appSettings.setMemeMachineConfig(next)
        alarmScheduler.rescheduleNext()
        next
    }

    suspend fun clearQueue(): MemeMachineConfig = withContext(Dispatchers.IO) {
        val cfg = appSettings.memeMachineConfig.first()
        cfg.queue.forEach { runCatching { File(it).delete() } }
        val next = cfg.copy(queue = emptyList(), exhaustedNotifiedFor = null)
        appSettings.setMemeMachineConfig(next)
        alarmScheduler.cancel()
        next
    }

    /** Drops images whose files have gone missing, keeping the queue clean. */
    suspend fun pruneMissingQueue(): MemeMachineConfig = withContext(Dispatchers.IO) {
        val cfg = appSettings.memeMachineConfig.first()
        val nextQueue = cfg.queue.filter { File(it).exists() }
        if (nextQueue.size == cfg.queue.size) return@withContext cfg
        val next = cfg.copy(queue = nextQueue)
        appSettings.setMemeMachineConfig(next)
        alarmScheduler.rescheduleNext()
        next
    }

    // ── Publishing ───────────────────────────────────────────────────────────

    /**
     * Wakes up the machine: posts at most one due slot (the earliest). Disabled
     * machines and off-window days do nothing.
     */
    suspend fun runDueSlots() {
        val cfg = appSettings.memeMachineConfig.first()
        if (!cfg.enabled) return

        val nowMs = System.currentTimeMillis()
        val zone = java.time.ZoneId.systemDefault()

        // Exhausted queue: notify once, then stop until images are added again.
        val exhaustionKey = MemeMachine.exhaustionNotificationKey(cfg)
        if (exhaustionKey != null) {
            notifyQueueEmpty(cfg.postedCount)
            val next = cfg.copy(exhaustedNotifiedFor = exhaustionKey)
            appSettings.setMemeMachineConfig(next)
            alarmScheduler.cancel()
            return
        }

        // Nothing due yet — re-arm the alarm and stop.
        val due = MemeMachine.nextDueSlot(cfg, nowMs, zone)
        if (due == null) {
            alarmScheduler.rescheduleNext()
            return
        }

        val imageRef = cfg.queue.firstOrNull() ?: return
        val imageFile = File(imageRef)
        if (!imageFile.exists()) {
            // File gone: drop the entry and re-evaluate with the remaining queue.
            val next = cfg.copy(queue = cfg.queue.drop(1))
            appSettings.setMemeMachineConfig(next)
            runDueSlots()
            return
        }

        val success = runCatching {
            publishOne(cfg, due, imageFile, nowMs)
        }.getOrNull()

        if (success == null) {
            Timber.w("meme-machine: failed to publish slot %s, retrying in 15 min", due.key)
            // Keep the image in the queue; retry later.
            alarmScheduler.schedule(System.currentTimeMillis() + 15 * 60_000L)
            return
        }

        // Post succeeded: advance the queue and re-arm.
        val nextQueue = cfg.queue.drop(1)
        val nextPostedCount = cfg.postedCount + 1
        val exhausted = nextQueue.isEmpty()
        val next = cfg.copy(
            queue = nextQueue,
            postedCount = nextPostedCount,
            lastPostedSlotKey = due.key,
            exhaustedNotifiedFor = if (exhausted) nextPostedCount else cfg.exhaustedNotifiedFor,
        )
        appSettings.setMemeMachineConfig(next)
        if (exhausted) {
            notifyQueueEmpty(nextPostedCount)
            alarmScheduler.cancel()
            return
        }
        alarmScheduler.rescheduleNext()
    }

    private suspend fun publishOne(
        cfg: MemeMachineConfig,
        due: MemeMachineSlot,
        file: File,
        nowMs: Long,
    ) {
        val account = accountRepository.activeAccount.first()
            ?: error("No active account — cannot publish meme posts")
        val signer = signerFactory.forPubkey(account.pubkey)
            ?: signerFactory.forActiveAccount()
            ?: error("No signing key available for this account")

        val displayName = file.name
        val prepared: PreparedMedia = mediaProcessor.prepareImageMedia(
            context,
            Uri.fromFile(file),
            compress = appSettings.blossomCompress.value,
        ) ?: error("Could not read image file")

        val baseMime = FileKinds.mimeFor(prepared.mime, displayName)
        val ext = prepared.extension.ifBlank { FileKinds.extensionOf(displayName) }
        val heic = ext.lowercase() in setOf("heic", "heif")
        val mime = if (heic) "image/$ext" else baseMime

        val uploadedUrl = blossomUploader.upload(
            file = prepared.file,
            mime = mime,
            preferredServer = null,
            signer = signer,
            alt = "Meme Machine post",
            extension = ext,
        )

        val caption = cfg.caption.trim()
        val tags = cfg.hashtags.map { it.trim().removePrefix("#").lowercase() }.filter { it.isNotEmpty() }.distinct()
        val contentParts = mutableListOf<String>()
        if (caption.isNotEmpty()) contentParts += caption
        contentParts += uploadedUrl
        tags.forEach { contentParts += "#$it" }
        val content = contentParts.joinToString("\n\n")

        val jsonTags = mutableListOf(
            JsonArray(
                listOf(
                    JsonPrimitive("imeta"),
                    JsonPrimitive("url $uploadedUrl"),
                    JsonPrimitive("m $mime"),
                ),
            ),
        )
        tags.forEach { tag ->
            jsonTags += JsonArray(listOf(JsonPrimitive("t"), JsonPrimitive(tag)))
        }

        val unsigned = UnsignedEvent(
            pubkey = signer.pubkey,
            createdAt = nowMs / 1000L,
            kind = EventKind.TEXT_NOTE,
            tags = jsonTags,
            content = content,
        )
        val signed = signer.signEvent(unsigned).getOrThrow()
        val accountEntity = accountRepository.getAccount(account.pubkey)
        val relays = accountEntity?.effectiveRelays()?.ifEmpty { Tunables.NEW_INSTALL_RELAYS }
            ?: Tunables.NEW_INSTALL_RELAYS
        val report = relayPublisher.publish(signed, relays)
        if (!report.succeeded) {
            error("No relays accepted the event")
        }
        Timber.i("meme-machine: published slot %s → %s (%d relays)", due.key, signed.id.take(12), report.acceptedRelays.size)
    }

    // ── Notifications ────────────────────────────────────────────────────────

    private fun notifyQueueEmpty(postedCount: Int) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureNotificationChannel(nm)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Meme Machine stopped")
            .setContentText(
                "Queue is empty — stopped after $postedCount post${if (postedCount == 1) "" else "s"}. Add images to resume.",
            )
            .setAutoCancel(true)
            .build()
        nm.notify(NOTIFICATION_ID, notification)
    }

    private fun ensureNotificationChannel(nm: NotificationManager) {
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Meme Machine",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "Queue exhaustion and posting notifications"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    // ── Internals ────────────────────────────────────────────────────────────

    private fun displayNameOf(uri: Uri): String = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull().orEmpty()

    companion object {
        private const val CHANNEL_ID = "tpost_meme_machine"
        private const val NOTIFICATION_ID = 42_777
    }
}
