package social.tbone.schedule

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import social.tbone.Tunables
import social.tbone.account.AccountRepository
import social.tbone.account.signer.NostrSignerFactory
import social.tbone.bridge.BridgeRelayPublisher
import social.tbone.db.BlossomBlobDao
import social.tbone.db.BlossomBlobEntity
import social.tbone.db.ScheduledNoteDao
import social.tbone.db.ScheduledNoteEntity
import social.tbone.media.FileKinds
import social.tbone.media.HeicMetadataStripper
import social.tbone.media.MediaProcessor
import social.tbone.media.PreparedMedia
import social.tbone.media.VideoUploadQuality
import social.tbone.media.blossom.BlossomClient
import social.tbone.media.blossom.BlossomServerUrl
import social.tbone.media.blossom.BlossomUploader
import social.tbone.security.AppLockManager
import social.tbone.settings.AppSettings
import timber.log.Timber
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Shared coordinator for both **Scheduled Notes** and **Dead Man's Switch**.
 *
 * Both tools write into the same `scheduled_notes` Room table, upload media via
 * Blossom with the exact same options as upstream T-Bone's Write tab, and
 * publish in the background using `AlarmManager` + `BridgeRelayPublisher`
 * (Tor/Orbot-aware) + local-key Nostr signing.
 */
@Singleton
class ScheduledNoteManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dao: ScheduledNoteDao,
    private val blossomBlobDao: BlossomBlobDao,
    private val accountRepository: AccountRepository,
    private val signerFactory: NostrSignerFactory,
    private val blossomUploader: BlossomUploader,
    private val relayPublisher: BridgeRelayPublisher,
    private val alarmScheduler: ScheduledNoteAlarmScheduler,
    private val appSettings: AppSettings,
    private val appLockManager: AppLockManager,
    private val scope: CoroutineScope,
) {

    private val publishMutex = Mutex()

    init {
        // Every time the user unlocks the app (normal PIN or stealth DMS PIN),
        // automatically reset the Dead Man's Switch countdown timer.
        appLockManager.registerUnlockListener {
            scope.launch(Dispatchers.IO) {
                runCatching { recordDeadManCheckInIfArmed() }
                    .onFailure { Timber.w(it, "schedule: failed to reset DMS timer on unlock") }
            }
        }
    }

    // ── Observation ──────────────────────────────────────────────────────────

    fun observeScheduledNotes(): Flow<List<ScheduledNoteEntity>> =
        dao.observeByMode(ScheduledNoteEntity.MODE_SCHEDULED)

    fun observeDeadManSwitchNotes(): Flow<List<ScheduledNoteEntity>> =
        dao.observeByMode(ScheduledNoteEntity.MODE_DEAD_MAN_SWITCH)

    suspend fun getNoteById(id: Long): ScheduledNoteEntity? = withContext(Dispatchers.IO) {
        dao.getById(id)
    }

    // ── CRUD ─────────────────────────────────────────────────────────────────

    suspend fun saveNote(
        existingId: Long? = null,
        mode: String,
        accountPubkey: String,
        content: String,
        extraHashtags: List<String> = emptyList(),
        contentWarning: String = "",
        pollEnabled: Boolean = false,
        pollOptions: List<String> = emptyList(),
        pollMultiple: Boolean = false,
        blossomServer: String? = null,
        scheduledAtMillis: Long = 0L,
    ): ScheduledNoteEntity = withContext(Dispatchers.IO) {
        val trimmed = content.trim()
        require(trimmed.isNotEmpty()) { "Note cannot be empty" }
        if (mode == ScheduledNoteEntity.MODE_SCHEDULED) {
            require(scheduledAtMillis > System.currentTimeMillis() - 60_000L) {
                "Pick a future date and time"
            }
        }

        val bundle = ScheduledNoteEventBuilder.buildDraftTags(
            content = trimmed,
            extraHashtags = extraHashtags,
            contentWarning = contentWarning,
            pollEnabled = pollEnabled,
            pollOptions = pollOptions,
            pollMultiple = pollMultiple,
        )
        val now = System.currentTimeMillis()
        val existing = existingId?.let { dao.getById(it) }
        val entity = ScheduledNoteEntity(
            id = existing?.id ?: 0L,
            mode = mode,
            accountPubkey = accountPubkey,
            content = trimmed,
            tagsJson = bundle.tagsJson,
            eventKind = bundle.eventKind,
            blossomServer = blossomServer,
            scheduledAtMillis = if (mode == ScheduledNoteEntity.MODE_SCHEDULED) scheduledAtMillis else 0L,
            status = ScheduledNoteEntity.STATUS_PENDING,
            publishedEventId = null,
            publishedAtMillis = null,
            lastError = null,
            createdAtMillis = existing?.createdAtMillis ?: now,
            updatedAtMillis = now,
        )
        val savedId = if (existing != null) {
            dao.update(entity)
            existing.id
        } else {
            dao.insert(entity)
        }
        val saved = entity.copy(id = savedId)

        if (mode == ScheduledNoteEntity.MODE_SCHEDULED) {
            alarmScheduler.scheduleNote(saved.id, saved.scheduledAtMillis)
        }
        saved
    }

    suspend fun deleteNote(noteId: Long) = withContext(Dispatchers.IO) {
        alarmScheduler.cancelNote(noteId)
        dao.deleteById(noteId)
    }

    // ── Dead Man's Switch Controls ───────────────────────────────────────────

    suspend fun armDeadManSwitch(intervalHours: Int) = withContext(Dispatchers.IO) {
        require(appSettings.getPinEnabled()) {
            "Enable App Lock PIN before arming Dead Man's Switch"
        }
        val hours = intervalHours.coerceIn(1, 24 * 365)
        val now = System.currentTimeMillis()
        val deadline = now + hours * 3_600_000L
        appSettings.setDmsIntervalHours(hours)
        appSettings.setDmsEnabled(true)
        appSettings.setDmsCheckIn(now, deadline)
        alarmScheduler.scheduleDeadManDeadline(deadline)
        Timber.i("dms: armed (%dh, deadline=%d)", hours, deadline)
    }

    suspend fun disarmDeadManSwitch() = withContext(Dispatchers.IO) {
        appSettings.setDmsEnabled(false)
        appSettings.setDmsCheckIn(0L, 0L)
        alarmScheduler.cancelDeadManDeadline()
        Timber.i("dms: disarmed")
    }

    suspend fun updateDeadManInterval(intervalHours: Int) = withContext(Dispatchers.IO) {
        val hours = intervalHours.coerceIn(1, 24 * 365)
        appSettings.setDmsIntervalHours(hours)
        if (appSettings.getDmsEnabled()) {
            val now = System.currentTimeMillis()
            val deadline = now + hours * 3_600_000L
            appSettings.setDmsCheckIn(now, deadline)
            alarmScheduler.scheduleDeadManDeadline(deadline)
            Timber.i("dms: updated interval to %dh, new deadline=%d", hours, deadline)
        }
    }

    /** Resets the inactivity timer (called on every App Lock unlock or manual Check In). */
    suspend fun recordDeadManCheckInIfArmed(): Long? = withContext(Dispatchers.IO) {
        if (!appSettings.getDmsEnabled() || !appSettings.getPinEnabled()) return@withContext null
        val hours = appSettings.getDmsIntervalHours()
        val now = System.currentTimeMillis()
        val deadline = now + hours * 3_600_000L
        appSettings.setDmsCheckIn(now, deadline)
        alarmScheduler.scheduleDeadManDeadline(deadline)
        Timber.i("dms: check-in recorded, next deadline=%d (%dh)", deadline, hours)
        deadline
    }

    suspend fun setDeadManHidden(hidden: Boolean) = withContext(Dispatchers.IO) {
        if (hidden) {
            require(appSettings.getPinEnabled()) { "Enable App Lock PIN first" }
            require(appSettings.getDmsPinEnabled()) { "Set a secondary stealth PIN before hiding Dead Man's Switch" }
        }
        appSettings.setDmsHidden(hidden)
    }

    suspend fun removeStealthPin() = withContext(Dispatchers.IO) {
        appLockManager.disableDmsPin()
    }

    // ── Publishing (Foreground & Background Alarm) ───────────────────────────

    /** Publishes one note immediately (manual "Publish Now", retry, or exact alarm). */
    suspend fun publishNote(noteId: Long): Result<String> = withContext(Dispatchers.IO) {
        publishMutex.withLock {
            val note = dao.getById(noteId) ?: return@withLock Result.failure(IllegalStateException("Note not found"))
            if (note.status == ScheduledNoteEntity.STATUS_PUBLISHED) {
                return@withLock Result.success(note.publishedEventId.orEmpty())
            }
            publishEntityLocked(note)
        }
    }

    /** Publishes all due `SCHEDULED` notes (e.g., on alarm wakeup or after reboot). */
    suspend fun publishDueScheduledNotes(): Int = withContext(Dispatchers.IO) {
        publishMutex.withLock {
            val now = System.currentTimeMillis()
            val due = dao.getDueScheduled(now + 15_000L)
            var published = 0
            for (note in due) {
                if (publishEntityLocked(note).isSuccess) published++
            }
            published
        }
    }

    /**
     * Checks if the Dead Man's Switch is armed and past its deadline; if so,
     * publishes all pending `DEAD_MAN_SWITCH` notes and disarms the switch.
     */
    suspend fun fireDeadManSwitchIfExpired(): Int = withContext(Dispatchers.IO) {
        publishMutex.withLock {
            if (!appSettings.getDmsEnabled()) return@withLock 0
            val deadline = appSettings.getDmsDeadlineMillis()
            val now = System.currentTimeMillis()
            if (deadline <= 0L || now < deadline - 15_000L) {
                // Alarm woke early or deadline was pushed forward by an unlock.
                if (deadline > now) alarmScheduler.scheduleDeadManDeadline(deadline)
                return@withLock 0
            }

            val pending = dao.getPendingByMode(ScheduledNoteEntity.MODE_DEAD_MAN_SWITCH)
            Timber.w("dms: deadline expired — publishing %d armed note(s)", pending.size)
            var published = 0
            var anyFailed = false
            for (note in pending) {
                if (publishEntityLocked(note).isSuccess) {
                    published++
                } else {
                    anyFailed = true
                }
            }
            if (!anyFailed) {
                // All armed notes went out cleanly — disarm the switch.
                appSettings.setDmsEnabled(false)
                appSettings.setDmsCheckIn(0L, 0L)
                alarmScheduler.cancelDeadManDeadline()
            } else {
                // Retry in 15 minutes if network/relays were temporarily unreachable.
                val retryAt = System.currentTimeMillis() + 15 * 60_000L
                alarmScheduler.scheduleDeadManDeadline(retryAt)
            }
            published
        }
    }

    /** Restores all pending alarms after device reboot / package update / time change. */
    suspend fun rescheduleAllPending() = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val pendingScheduled = dao.getPendingByMode(ScheduledNoteEntity.MODE_SCHEDULED)
        var hasOverdue = false
        for (note in pendingScheduled) {
            if (note.scheduledAtMillis <= now + 5_000L) {
                hasOverdue = true
            } else {
                alarmScheduler.scheduleNote(note.id, note.scheduledAtMillis)
            }
        }
        if (hasOverdue) {
            publishDueScheduledNotes()
        }

        if (appSettings.getDmsEnabled()) {
            val deadline = appSettings.getDmsDeadlineMillis()
            if (deadline in 1L..(now + 5_000L)) {
                fireDeadManSwitchIfExpired()
            } else if (deadline > now) {
                alarmScheduler.scheduleDeadManDeadline(deadline)
            }
        }
    }

    // ── Media Upload (Borrowed Upstream T-Bone Write Options) ────────────────

    /**
     * Prepares and uploads a media attachment to Blossom (Image / Video / Audio
     * with optional [preserveOriginalAudio] / Arbitrary File), and records it in
     * the MEDIA gallery (`blossom_blobs`) as well.
     */
    suspend fun uploadAttachment(
        uri: Uri,
        kind: String,
        accountPubkey: String,
        preferredServer: String?,
        preserveOriginalAudio: Boolean = false,
        videoQuality: VideoUploadQuality? = null,
    ): String = withContext(Dispatchers.IO) {
        val signer = signerFactory.forPubkey(accountPubkey)
            ?: signerFactory.forActiveAccount()
            ?: error("No signing key available for this account")

        val displayName = displayNameOf(uri)
        var staged: File? = null
        try {
            val prepared: PreparedMedia = when (kind) {
                "image" -> MediaProcessor.prepareImageMedia(
                    context,
                    uri,
                    compress = appSettings.blossomCompress.value,
                )
                "video" -> MediaProcessor.prepareVideoMedia(
                    context,
                    uri,
                    compress = appSettings.blossomCompress.value,
                    quality = videoQuality,
                )
                "audio" -> if (preserveOriginalAudio) {
                    stageArbitraryFile(uri, displayName, fallbackMime = "audio/mpeg")
                } else {
                    MediaProcessor.prepareAudioMedia(
                        context,
                        uri,
                        compress = appSettings.blossomAudioCompress.value,
                    )
                }
                else -> stageArbitraryFile(uri, displayName, fallbackMime = "application/octet-stream")
            } ?: error("Could not read selected file")

            staged = prepared.file
            val baseMime = FileKinds.mimeFor(prepared.mime, displayName)
            val ext = prepared.extension.ifBlank { FileKinds.extensionOf(displayName) }
            // HEIC keeps its HEIC identity: force the Content-Type and rewrite
            // the server-chosen URL extension (BlossomServerUrl.withExtension).
            val heicUpload = ext.lowercase() in setOf("heic", "heif")
            val mime = if (heicUpload) "image/$ext" else baseMime

            val uploadedUrl = blossomUploader.upload(
                file = prepared.file,
                mime = mime,
                preferredServer = preferredServer,
                signer = signer,
                alt = "Scheduled note attachment",
                extension = ext,
            )
            val url = if (heicUpload) BlossomServerUrl.withExtension(uploadedUrl, ext) else uploadedUrl

            // Also track in the user's MEDIA gallery so nothing gets lost.
            runCatching {
                val sha = sha256FromUrl(url) ?: BlossomClient.sha256Hex(prepared.file)
                val server = serverOf(url)
                if (blossomBlobDao.findByUrl(signer.pubkey, url) == null) {
                    blossomBlobDao.insert(
                        BlossomBlobEntity(
                            accountPubkey = signer.pubkey,
                            url = url,
                            server = server,
                            sha256 = sha,
                            name = displayName.ifBlank { "$kind-${System.currentTimeMillis()}.${ext.ifBlank { "bin" }}" },
                            mime = mime,
                            size = prepared.file.length(),
                            extension = ext,
                            createdAt = System.currentTimeMillis(),
                        ),
                    )
                }
            }

            url
        } finally {
            runCatching { staged?.delete() }
        }
    }

    // ── Internals ────────────────────────────────────────────────────────────

    private suspend fun publishEntityLocked(note: ScheduledNoteEntity): Result<String> {
        dao.update(note.copy(status = ScheduledNoteEntity.STATUS_PUBLISHING, lastError = null))
        return runCatching {
            val signer = signerFactory.forPubkey(note.accountPubkey)
                ?: error("Signing key unavailable for this account (local key required for background publishing)")
            val account = accountRepository.getAccount(note.accountPubkey)
            val relays = account?.effectiveRelays()?.ifEmpty { Tunables.NEW_INSTALL_RELAYS }
                ?: Tunables.NEW_INSTALL_RELAYS

            val nowSec = System.currentTimeMillis() / 1000L
            val unsigned = ScheduledNoteEventBuilder.buildUnsignedEvent(
                entity = note,
                nowSec = nowSec,
                includeClientTag = appSettings.clientTagEnabled.value,
            )
            val signed = signer.signEvent(unsigned).getOrThrow()
            val report = relayPublisher.publish(signed, relays)
            if (!report.succeeded) {
                error("No relays accepted the event (check internet / Tor connection)")
            }

            val publishedAt = System.currentTimeMillis()
            dao.update(
                note.copy(
                    status = ScheduledNoteEntity.STATUS_PUBLISHED,
                    publishedEventId = signed.id,
                    publishedAtMillis = publishedAt,
                    lastError = null,
                    updatedAtMillis = publishedAt,
                ),
            )
            alarmScheduler.cancelNote(note.id)
            Timber.i("schedule: published note#%d (%s) -> %s (%d relays)", note.id, note.mode, signed.id.take(12), report.acceptedRelays.size)
            signed.id
        }.onFailure { err ->
            Timber.e(err, "schedule: failed to publish note#%d", note.id)
            dao.update(
                note.copy(
                    status = ScheduledNoteEntity.STATUS_FAILED,
                    lastError = err.message ?: "Publish failed",
                    updatedAtMillis = System.currentTimeMillis(),
                ),
            )
        }
    }

    private fun stageArbitraryFile(uri: Uri, displayName: String, fallbackMime: String): PreparedMedia? {
        val safeName = displayName.substringAfterLast('/').ifBlank { "attachment-${System.currentTimeMillis()}" }
        val dir = File(context.cacheDir, "schedule-staging").apply { mkdirs() }
        val target = File(dir, safeName)
        val copied = runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { out -> input.copyTo(out) }
            } ?: return@runCatching false
            true
        }.getOrDefault(false)
        if (!copied) return null
        var mime = context.contentResolver.getType(uri) ?: FileKinds.mimeFor(fallbackMime, safeName)
        // HEIC stays HEIC and must lose ALL metadata; a failed strip blocks
        // the upload instead of sending the original bytes.
        if (HeicMetadataStripper.isHeic(mime, safeName)) {
            // Extension-derived mime: never send octet-stream (servers sniff → mp4).
            mime = FileKinds.mimeFor(null, safeName)
            val stripped = HeicMetadataStripper.stripMetadata(target.readBytes())
                ?: throw IllegalArgumentException(
                    "Could not clear metadata from HEIC file \"$safeName\" — upload blocked for privacy",
                )
            target.writeBytes(stripped)
        }
        return PreparedMedia(file = target, mime = mime, extension = FileKinds.extensionOf(safeName))
    }

    private fun displayNameOf(uri: Uri): String = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull().orEmpty()

    private fun sha256FromUrl(url: String): String? {
        val seg = url.substringAfterLast('/').substringBefore('?').substringBefore('.')
        return seg.takeIf { it.length == 64 && it.all { c -> c in "0123456789abcdef" } }
    }

    private fun serverOf(url: String): String {
        val idx = url.indexOf("://")
        if (idx <= 0) return ""
        val auth = url.substring(idx + 3).substringBefore('/')
        return BlossomServerUrl.normalize(auth) ?: "https://$auth"
    }
}
