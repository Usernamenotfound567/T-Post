package social.tbone.platform.desktop

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import social.tbone.Tunables
import social.tbone.meme.MemeMachineConfig
import social.tbone.bridge.BridgePlatform
import social.tbone.bridge.BridgeTimestampMode
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom

@Serializable
data class DesktopAccountRecord(
    val pubkeyHex: String,
    val npub: String,
    val label: String = "",
    val createdAtSec: Long = System.currentTimeMillis() / 1000L,
)

@Serializable
data class DesktopMediaFolder(
    val id: String,
    val name: String,
    val createdAtSec: Long = System.currentTimeMillis() / 1000L,
)

@Serializable
data class DesktopBlossomBlob(
    val sha256: String,
    val url: String,
    val server: String,
    val filename: String,
    val mime: String,
    val sizeBytes: Long = 0L,
    val mirrors: List<String> = emptyList(),
    val source: String = "LINKED",
    val addedAtSec: Long = System.currentTimeMillis() / 1000L,
    val folderId: String? = null,
)

@Serializable
data class DesktopBridgedPostRecord(
    val fingerprint: String,
    val nostrEventId: String,
    val sourceCreatedAtSec: Long,
    val syncedAtSec: Long,
    val textPreview: String = "",
    val mediaCount: Int = 0,
    val permalinkUrl: String? = null,
    val pinnedCommentFingerprint: String? = null,
    val pinnedCommentEventId: String? = null,
)

@Serializable
data class DesktopBridgeRecord(
    val id: String,
    val platformId: String = BridgePlatform.FACEBOOK.id,
    val canonicalUrl: String,
    val handle: String,
    val displayName: String,
    val bio: String = "",
    val nostrPubkeyHex: String,
    val enabled: Boolean = true,
    val includeSourceLink: Boolean = false,
    val pollIntervalMinutes: Int = 60,
    val timestampMode: String = BridgeTimestampMode.BRIDGED_TIME.id,
    val createdAtSec: Long = System.currentTimeMillis() / 1000L,
    val lastSyncSec: Long? = null,
    /** Persisted next wakeup time: the bridge's distinct minute-mark in the hour. */
    val nextSyncSec: Long? = null,
    /** Skip video downloads/uploads for this bridge (posts still bridge as photo/text notes). */
    val skipVideos: Boolean = false,
    /** Bridge the author's pinned comment (if any) as a reply under each bridged post. */
    val bridgePinnedComments: Boolean = true,
    val lastStatus: String? = null,
    val bridgedPosts: List<DesktopBridgedPostRecord> = emptyList(),
) {
    val platform: BridgePlatform get() = BridgePlatform.fromId(platformId)
    val timestampModeEnum: BridgeTimestampMode get() = BridgeTimestampMode.fromId(timestampMode)
    val syncedPostCount: Int get() = bridgedPosts.size
}

@Serializable
data class DesktopScheduledNoteRecord(
    val id: String,
    val authorPubkeyHex: String,
    val content: String,
    val mediaUrls: List<String> = emptyList(),
    val contentWarning: String = "",
    val extraHashtags: List<String> = emptyList(),
    val pollEnabled: Boolean = false,
    val pollOptions: List<String> = emptyList(),
    val pollMultiple: Boolean = false,
    val scheduledForSec: Long = 0L,
    val isDms: Boolean = false,
    val status: String = STATUS_PENDING,
    val publishedEventId: String? = null,
    val lastError: String? = null,
    val createdAtSec: Long = System.currentTimeMillis() / 1000L,
) {
    companion object {
        const val STATUS_PENDING = "PENDING"
        const val STATUS_PUBLISHED = "PUBLISHED"
        const val STATUS_FAILED = "FAILED"
        const val STATUS_CANCELLED = "CANCELLED"
    }
}

@Serializable
data class DesktopOutboxPost(
    val id: String,
    val authorPubkeyHex: String,
    val content: String,
    val contentWarning: String = "",
    val attachmentPaths: List<String> = emptyList(),
    val status: String = STATUS_WAITING_NETWORK,
    val publishedEventId: String? = null,
    val lastError: String? = null,
    val createdAtSec: Long = System.currentTimeMillis() / 1000L,
) {
    companion object {
        const val STATUS_WAITING_NETWORK = "WAITING_NETWORK"
        const val STATUS_UPLOADING = "UPLOADING"
        const val STATUS_PUBLISHING = "PUBLISHING"
        const val STATUS_SENT = "SENT"
        const val STATUS_FAILED = "FAILED"
    }
}

@Serializable
data class DesktopDeadManSwitchConfig(
    val enabled: Boolean = false,
    val hidden: Boolean = false,
    val intervalHours: Int = 72,
    val lastCheckInSec: Long = System.currentTimeMillis() / 1000L,
    val lastTriggeredSec: Long? = null,
) {
    fun deadlineSec(): Long = lastCheckInSec + intervalHours.coerceAtLeast(1) * 3600L
    fun isExpired(nowSec: Long = System.currentTimeMillis() / 1000L): Boolean =
        enabled && nowSec >= deadlineSec()
}

@Serializable
data class DesktopDecoyNote(
    val id: String,
    val title: String,
    val body: String,
    val updatedAtSec: Long = System.currentTimeMillis() / 1000L,
)

@Serializable
data class DesktopSecurityConfig(
    val pinHash: String? = null,
    val torRequired: Boolean = false,
    val customTorHost: String = "127.0.0.1",
    val customTorPort: Int = 9050,
    val decoyNotes: List<DesktopDecoyNote> = listOf(
        DesktopDecoyNote(
            id = "decoy-welcome",
            title = "Shopping list",
            body = "- Coffee beans\n- Oat milk\n- Sourdough loaf",
        ),
    ),
) {
    val pinEnabled: Boolean get() = !pinHash.isNullOrBlank()
}

@Serializable
data class DesktopAppStateData(
    val schemaVersion: Int = 2,
    val activePubkeyHex: String? = null,
    val accounts: List<DesktopAccountRecord> = emptyList(),
    val relays: List<String> = Tunables.NEW_INSTALL_RELAYS,
    val blossomServers: List<String> = DEFAULT_BLOSSOM_SERVERS,
    val defaultBlossomServer: String = DEFAULT_BLOSSOM_SERVERS.first(),
    val mediaFolders: List<DesktopMediaFolder> = emptyList(),
    val mediaBlobs: List<DesktopBlossomBlob> = emptyList(),
    val bridges: List<DesktopBridgeRecord> = emptyList(),
    val memeMachine: MemeMachineConfig? = null,
    val memeNotification: String? = null,
    val memeNotificationAtSec: Long? = null,
    val scheduledNotes: List<DesktopScheduledNoteRecord> = emptyList(),
    val outboxPosts: List<DesktopOutboxPost> = emptyList(),
    val deadManSwitch: DesktopDeadManSwitchConfig = DesktopDeadManSwitchConfig(),
    val security: DesktopSecurityConfig = DesktopSecurityConfig(),
) {
    companion object {
        val DEFAULT_BLOSSOM_SERVERS = listOf(
            "https://nostr.download",
            "https://blossom.primal.net",
            "https://blossom.nostr.build",
            "https://cdn.satellite.earth",
            "https://blossom.band",
            "https://cdn.nostrcheck.me",
        )
    }
}

class DesktopStateStore(
    private val stateFile: File,
) {
    private val lock = Any()
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun read(): DesktopAppStateData = synchronized(lock) {
        if (!stateFile.exists() || stateFile.length() == 0L) return DesktopAppStateData()
        return runCatching {
            json.decodeFromString(DesktopAppStateData.serializer(), stateFile.readText(Charsets.UTF_8))
        }.getOrDefault(DesktopAppStateData())
    }

    fun update(transform: (DesktopAppStateData) -> DesktopAppStateData): DesktopAppStateData =
        synchronized(lock) {
            val next = transform(read())
            writeLocked(next)
            next
        }

    fun wipeAll() = synchronized(lock) {
        if (stateFile.exists()) {
            runCatching {
                val len = stateFile.length().coerceIn(0L, 2_097_152L).toInt()
                if (len > 0) {
                    val noise = ByteArray(len).also { SecureRandom().nextBytes(it) }
                    stateFile.writeBytes(noise)
                }
            }
            stateFile.delete()
        }
    }

    private fun writeLocked(data: DesktopAppStateData) {
        val parent = stateFile.parentFile ?: File(".")
        if (!parent.exists()) parent.mkdirs()
        val tmp = File(parent, "${stateFile.name}.tmp")
        tmp.writeText(json.encodeToString(data), Charsets.UTF_8)
        runCatching {
            Files.setPosixFilePermissions(tmp.toPath(), PosixFilePermissions.fromString("rw-------"))
        }
        Files.move(
            tmp.toPath(),
            stateFile.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE,
        )
    }
}
