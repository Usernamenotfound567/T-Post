package social.tbone.platform.desktop

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import social.tbone.Tunables
import social.tbone.bridge.BridgePlatform
import social.tbone.bridge.BridgeSyncStagger
import social.tbone.bridge.BridgeTimestampMode
import social.tbone.bridge.ExportedBridgeAccount
import social.tbone.bridge.ExportedBridgeConfig
import social.tbone.bridge.ExportedBridgedPost
import social.tbone.bridge.FacebookBridgeBackupCrypto
import social.tbone.bridge.FacebookBridgeBackupPayload
import social.tbone.bridge.FacebookBridgeNoteBuilder
import social.tbone.bridge.FacebookHtmlParser
import social.tbone.bridge.FacebookPinnedCommentData
import social.tbone.bridge.FacebookPostData
import social.tbone.bridge.FacebookProfileData
import social.tbone.bridge.FacebookProfileFetcher
import social.tbone.bridge.SocialBridgeFetcher
import social.tbone.bridge.SocialBridgeUrlNormalizer
import social.tbone.bridge.BridgeMediaKind
import social.tbone.bridge.BridgeVideoAttachment
import social.tbone.bridge.UploadedBridgeMedia
import social.tbone.media.BlossomLinkParser
import social.tbone.media.FileKinds
import social.tbone.media.HeicMetadataStripper
import social.tbone.media.LinkedMediaDownloadRequest
import social.tbone.media.LinkedMediaDownloadStage
import social.tbone.media.LinkedMediaInfo
import social.tbone.media.LinkedMediaType
import social.tbone.media.LinkedVideoQuality
import social.tbone.media.blossom.BlossomAuth
import social.tbone.media.blossom.BlossomClient
import social.tbone.media.blossom.BlossomServerPool
import social.tbone.media.blossom.BlossomServerUrl
import social.tbone.nostr.Crypto
import social.tbone.nostr.Event
import social.tbone.nostr.EventKind
import social.tbone.nostr.Nip19
import social.tbone.nostr.Nip88
import social.tbone.nostr.UnsignedEvent
import social.tbone.meme.MemeMachine
import social.tbone.meme.MemeMachineConfig
import social.tbone.nostr.hexToBytes
import social.tbone.logging.TLog
import social.tbone.nostr.relay.RelayPool
import social.tbone.platform.TorProxyEndpoint
import social.tbone.security.PinHasher
import java.io.File
import java.util.UUID

/** Extensions treated as videos for the local pick-file → transcode → upload flow. */
private val LocalVideoExts = setOf(
    "mp4", "mkv", "webm", "mov", "m4v", "avi", "ts", "m2ts", "mts", "flv", "wmv", "mpg", "mpeg", "3gp",
)

data class BridgeSyncSummary(
    val bridgeId: String,
    val platform: BridgePlatform,
    val fetchedPosts: Int,
    val publishedPosts: Int,
    val skippedAlreadySynced: Int,
    val error: String? = null,
    val pinnedCommentsPublished: Int = 0,
    val commentsFailedMedia: Int = 0,
)

data class DueWorkSummary(
    val publishedScheduledNotes: Int,
    val failedScheduledNotes: Int,
    val triggeredDms: Boolean,
    val publishedDmsNotes: Int,
    val syncedBridges: Int,
    val sentOutboxPosts: Int = 0,
)

class DesktopTPostEngine(
    val storagePaths: DesktopStoragePaths = DesktopStoragePaths(),
    val torProvider: DesktopTorProxyProvider = DesktopTorProxyProvider(),
    val scheduler: DesktopBackgroundScheduler = DesktopBackgroundScheduler(),
    val relayPublisher: DesktopRelayPublisher = DesktopRelayPublisher(torProvider),
    val bridgeFetcher: SocialBridgeFetcher = SocialBridgeFetcher(FacebookProfileFetcher()),
    /**
     * Vault passphrase. Defaults to `TPOST_VAULT_PASSPHRASE` when set, otherwise a
     * per-install random key in `<dataDir>/vault.key` (0600).
     *
     * 0.8.1 and earlier defaulted to the literal `"tpost-desktop-local"`, which is
     * published in this repository — every vault written by those versions is
     * readable by anyone holding the file. [DesktopVaultPassphrase] adds the
     * machine key and `init` re-encrypts a legacy vault once, on first launch.
     */
    passphraseProvider: () -> CharArray = { DesktopVaultPassphrase.resolve(File(storagePaths.dataDir)).toCharArray() },
    private val publishOverride: (suspend (Event, List<String>) -> DesktopPublishReport)? = null,
    private val fetchBridgeOverride: (suspend (BridgePlatform, String) -> FacebookProfileData)? = null,
) : AutoCloseable {

    /** Non-null when the vault was migrated, or could not be opened, at startup. */
    var lastVaultMigration: String? = null
        private set

    val vault: DesktopKeyVault
    val store: DesktopStateStore
    val mediaDownloader: DesktopMediaDownloader

    /** Run-2 two-pass transcoder applied to downloaded videos before upload. */
    private val videoTranscoder = DesktopMediaTranscoder()

    init {
        storagePaths.ensureDirectories()
        vault = DesktopKeyVault(
            vaultFile = File(storagePaths.dataDir, "vault.enc"),
            passphraseProvider = passphraseProvider,
            // Opens (once) a vault written by <= 0.8.1 so it can be re-encrypted
            // with real key material instead of the public literal.
            legacyPassphraseProvider = { DesktopVaultPassphrase.LEGACY_COMPROMISED_PASSPHRASE.toCharArray() },
        )
        runCatching { vault.migrateIfNeeded() }
            .onSuccess { migrated ->
                if (migrated) {
                    lastVaultMigration = "vault.enc re-encrypted: it was written with the public 0.8.1 default passphrase"
                }
            }
            .onFailure { error ->
                lastVaultMigration = error.message
                // Fail closed: never run alongside a vault we cannot read, or a
                // later write would replace the user's keys with an empty vault.
                throw error
            }
        store = DesktopStateStore(File(storagePaths.dataDir, "state.json"))
        mediaDownloader = DesktopMediaDownloader(File(storagePaths.cacheDir))
        val sec = store.read().security
        relayPublisher.buildClient(sec.torRequired, sec.customTorHost, sec.customTorPort)
    }

    fun snapshot(): DesktopAppStateData = store.read()

    fun generateAccount(label: String = ""): DesktopAccountRecord {
        val (privBytes, pubHex) = Crypto.generateKeyPair()
        val privHex = privBytes.joinToString("") { "%02x".format(it) }
        try {
            vault.putPrivateKey(pubHex, privHex)
        } finally {
            privBytes.fill(0)
        }
        val npub = Nip19.hexToNpub(pubHex)
        val record = DesktopAccountRecord(pubHex, npub, label.trim().ifEmpty { "Account ${npub.take(12)}" })
        store.update { s ->
            s.copy(accounts = s.accounts.filterNot { it.pubkeyHex == pubHex } + record, activePubkeyHex = pubHex)
        }
        return record
    }

    fun importPrivateKey(nsecOrHex: String, label: String = ""): DesktopAccountRecord {
        val raw = nsecOrHex.trim()
        val privHex = when {
            raw.startsWith("nsec1", ignoreCase = true) || raw.startsWith("nostr:nsec1", ignoreCase = true) ->
                Nip19.nsecToHex(raw) ?: throw IllegalArgumentException("Invalid nsec1 private key.")
            raw.length == 64 && raw.all { it.lowercaseChar() in "0123456789abcdef" } -> raw.lowercase()
            else -> throw IllegalArgumentException("Enter a valid nsec1… or 64-character hex private key.")
        }
        val privBytes = privHex.hexToBytes()
        val pubHex = try {
            Crypto.derivePublicKey(privBytes)
        } finally {
            privBytes.fill(0)
        }
        vault.putPrivateKey(pubHex, privHex)
        val npub = Nip19.hexToNpub(pubHex)
        val record = DesktopAccountRecord(pubHex, npub, label.trim().ifEmpty { "Imported ${npub.take(12)}" })
        store.update { s ->
            s.copy(accounts = s.accounts.filterNot { it.pubkeyHex == pubHex } + record, activePubkeyHex = pubHex)
        }
        return record
    }

    fun exportNsec(pubkeyHex: String): String {
        val privHex = vault.getPrivateKey(pubkeyHex)
            ?: throw IllegalStateException("No private key found in vault for $pubkeyHex")
        return Nip19.hexToNsec(privHex)
    }

    fun setActiveAccount(pubkeyHex: String): DesktopAppStateData = store.update { s ->
        require(s.accounts.any { it.pubkeyHex == pubkeyHex }) { "Unknown account $pubkeyHex" }
        s.copy(activePubkeyHex = pubkeyHex)
    }

    fun removeAccount(pubkeyHex: String): DesktopAppStateData {
        vault.removePrivateKey(pubkeyHex)
        return store.update { s ->
            val remaining = s.accounts.filterNot { it.pubkeyHex == pubkeyHex }
            val nextActive = if (s.activePubkeyHex == pubkeyHex) remaining.firstOrNull()?.pubkeyHex else s.activePubkeyHex
            s.copy(accounts = remaining, activePubkeyHex = nextActive)
        }
    }

    fun activePubkeyOrNull(): String? {
        val s = store.read()
        return s.activePubkeyHex?.takeIf { vault.getPrivateKey(it) != null }
            ?: s.accounts.firstOrNull { vault.getPrivateKey(it.pubkeyHex) != null }?.pubkeyHex
    }

    fun ensureActiveSigner(): DesktopLocalKeySigner {
        val pub = activePubkeyOrNull() ?: generateAccount("Default").pubkeyHex
        return DesktopLocalKeySigner(pub, vault)
    }

    suspend fun runSchnorrSelfCheck(pubkeyHex: String = ensureActiveSigner().pubkey): Result<String> {
        val signer = DesktopLocalKeySigner(pubkeyHex, vault)
        val unsigned = UnsignedEvent(
            pubkey = pubkeyHex,
            createdAt = System.currentTimeMillis() / 1000L,
            kind = EventKind.TEXT_NOTE,
            tags = emptyList(),
            content = "T-Post Desktop/Alpine Schnorr self-check",
        )
        return signer.signEvent(unsigned).map { ev ->
            check(ev.verify()) { "Signed event failed BIP-340 verification" }
            ev.id
        }
    }

    // ── Media Folders & Blobs ────────────────────────────────────────────────

    fun createMediaFolder(name: String): DesktopMediaFolder {
        val cleaned = name.trim()
        require(cleaned.isNotEmpty()) { "Folder name cannot be blank." }
        var created: DesktopMediaFolder? = null
        store.update { s ->
            val existing = s.mediaFolders.firstOrNull { it.name.equals(cleaned, ignoreCase = true) }
            if (existing != null) {
                throw IllegalArgumentException("A folder named \"$cleaned\" already exists.")
            }
            val folder = DesktopMediaFolder(
                id = UUID.randomUUID().toString().take(12),
                name = cleaned,
            )
            created = folder
            s.copy(mediaFolders = (s.mediaFolders + folder).sortedBy { it.name.lowercase() })
        }
        return created!!
    }

    fun renameMediaFolder(folderId: String, newName: String): DesktopMediaFolder {
        val cleaned = newName.trim()
        require(cleaned.isNotEmpty()) { "Folder name cannot be blank." }
        var updated: DesktopMediaFolder? = null
        store.update { s ->
            val target = s.mediaFolders.firstOrNull { it.id == folderId }
                ?: throw IllegalArgumentException("Folder not found.")
            if (s.mediaFolders.any { it.id != folderId && it.name.equals(cleaned, ignoreCase = true) }) {
                throw IllegalArgumentException("A folder named \"$cleaned\" already exists.")
            }
            val next = target.copy(name = cleaned)
            updated = next
            s.copy(
                mediaFolders = s.mediaFolders.map { if (it.id == folderId) next else it }
                    .sortedBy { it.name.lowercase() },
            )
        }
        return updated!!
    }

    /** Deletes a folder and unassigns its files back to root (never deletes Blossom bytes). */
    fun deleteMediaFolder(folderId: String): DesktopAppStateData = store.update { s ->
        val rootUrls = s.mediaBlobs.filter { it.folderId == null }.map { it.url }.toMutableSet()
        val updatedBlobs = s.mediaBlobs.mapNotNull { blob ->
            if (blob.folderId != folderId) {
                blob
            } else if (blob.url in rootUrls) {
                // Root already has a copy of this URL; drop the duplicate folder link cleanly.
                null
            } else {
                rootUrls += blob.url
                blob.copy(folderId = null)
            }
        }
        s.copy(
            mediaFolders = s.mediaFolders.filterNot { it.id == folderId },
            mediaBlobs = updatedBlobs,
        )
    }

    fun moveBlobToFolder(
        sha256: String,
        fromFolderId: String? = null,
        targetFolderId: String?,
    ): DesktopAppStateData = store.update { s ->
        if (targetFolderId != null) {
            require(s.mediaFolders.any { it.id == targetFolderId }) { "Target folder not found." }
        }
        val source = s.mediaBlobs.firstOrNull {
            it.sha256.equals(sha256, ignoreCase = true) && it.folderId == fromFolderId
        } ?: s.mediaBlobs.firstOrNull { it.sha256.equals(sha256, ignoreCase = true) }
            ?: return@update s
        if (source.folderId == targetFolderId) return@update s

        val alreadyAtTarget = s.mediaBlobs.any {
            it !== source && it.url == source.url && it.folderId == targetFolderId
        }
        val next = s.mediaBlobs.mapNotNull { blob ->
            if (blob === source) {
                if (alreadyAtTarget) null else blob.copy(folderId = targetFolderId)
            } else {
                blob
            }
        }
        s.copy(mediaBlobs = next)
    }

    fun copyBlobToFolder(
        sha256: String,
        targetFolderId: String?,
        sourceFolderId: String? = null,
    ): Boolean {
        var added = false
        store.update { s ->
            if (targetFolderId != null) {
                require(s.mediaFolders.any { it.id == targetFolderId }) { "Target folder not found." }
            }
            val source = (sourceFolderId?.let { fid ->
                s.mediaBlobs.firstOrNull { it.sha256.equals(sha256, ignoreCase = true) && it.folderId == fid }
            } ?: s.mediaBlobs.firstOrNull { it.sha256.equals(sha256, ignoreCase = true) })
                ?: return@update s
            val duplicate = s.mediaBlobs.any {
                it.url == source.url && it.folderId == targetFolderId
            }
            if (duplicate) return@update s
            added = true
            val copy = source.copy(
                folderId = targetFolderId,
                addedAtSec = System.currentTimeMillis() / 1000L,
            )
            s.copy(mediaBlobs = listOf(copy) + s.mediaBlobs)
        }
        return added
    }

    fun addBlossomLink(
        rawUrl: String,
        customName: String? = null,
        folderId: String? = null,
    ): DesktopBlossomBlob? {
        val parsed = BlossomLinkParser.parse(rawUrl, customName) ?: return null
        val resolvedFolder = folderId?.takeIf { fid -> store.read().mediaFolders.any { it.id == fid } }
        val blob = DesktopBlossomBlob(
            sha256 = parsed.sha256,
            url = parsed.url,
            server = parsed.server,
            filename = parsed.suggestedName,
            mime = parsed.guessedMime,
            source = "LINKED",
            folderId = resolvedFolder,
        )
        store.update { s ->
            val dedup = s.mediaBlobs.filterNot {
                it.sha256 == blob.sha256 && it.url == blob.url && it.folderId == blob.folderId
            }
            s.copy(mediaBlobs = listOf(blob) + dedup)
        }
        return blob
    }

    suspend fun uploadFileToBlossom(
        file: File,
        preferredServer: String? = null,
        folderId: String? = null,
        onProgress: ((bytesSent: Long, totalBytes: Long) -> Unit)? = null,
    ): DesktopBlossomBlob = withContext(Dispatchers.IO) {
        require(file.exists() && file.isFile) { "File not found: ${file.path}" }
        val state = store.read()
        val resolvedFolder = folderId?.takeIf { fid -> state.mediaFolders.any { it.id == fid } }
        val signer = ensureActiveSigner()
        // HEIC uploads must keep the HEIC format while stripping ALL metadata (EXIF/XMP, sefd, ...)
        // before upload. If stripping fails, block the upload — never send the original bytes.
        val heicTemp: File? = if (HeicMetadataStripper.isHeic(null, file.name)) {
            val stripped = HeicMetadataStripper.stripMetadata(file.readBytes())
                ?: throw IllegalArgumentException(
                    "Could not clear metadata from HEIC file \"${file.name}\" — upload blocked for privacy",
                )
            File.createTempFile("tbone-heic-", ".heic").apply { writeBytes(stripped) }
        } else {
            null
        }
        try {
            val uploadFile = heicTemp ?: file
            val hash = BlossomClient.sha256Hex(uploadFile)
            val mime = FileKinds.mimeFor(null, file.name)
            val ext = file.extension.lowercase()
            val candidates = BlossomServerPool.orderedCandidates(
                pool = state.blossomServers,
                preferred = preferredServer?.let { BlossomServerUrl.normalize(it) },
                default = BlossomServerUrl.normalize(state.defaultBlossomServer),
            )
            require(candidates.isNotEmpty()) { "Configure at least one Blossom server in Settings." }

            val authHeader = BlossomAuth.header(
                signer = signer,
                type = BlossomAuth.TYPE_UPLOAD,
                alt = "Upload ${file.name}",
                hash = hash,
                size = uploadFile.length(),
                servers = candidates,
            )
            val http = relayPublisher.buildClient(
                state.security.torRequired,
                state.security.customTorHost,
                state.security.customTorPort,
            )
            val client = BlossomClient(http)
            val failures = mutableListOf<String>()

            for (server in candidates) {
                try {
                    val res = client.upload(
                        file = uploadFile,
                        mime = mime,
                        serverBaseUrl = server,
                        authHeader = authHeader,
                        hash = hash,
                        extension = ext,
                        onProgress = onProgress,
                    )
                    // HEIC uploads keep their HEIC identity: a server that
                    // sniffs the ISO-BMFF ftyp may answer video/mp4 + a .mp4
                    // URL, so for HEIC we ignore the descriptor's type and
                    // rewrite the URL extension to the real one (BUD-01 accepts
                    // both suffixed and extension-less blob URLs).
                    val heicUpload = heicTemp != null
                    val serverUrl = res.url ?: BlossomServerUrl.blob(server, hash, ext)
                    val blob = DesktopBlossomBlob(
                        sha256 = (res.sha256 ?: hash).lowercase(),
                        url = if (heicUpload) BlossomServerUrl.withExtension(serverUrl, ext) else serverUrl,
                        server = server,
                        filename = file.name,
                        mime = if (heicUpload) mime else (res.type?.takeIf { it.isNotBlank() } ?: mime),
                        sizeBytes = res.size?.takeIf { it > 0L } ?: uploadFile.length(),
                        source = "UPLOADED",
                        folderId = resolvedFolder,
                    )
                    store.update { s ->
                        val dedup = s.mediaBlobs.filterNot {
                            it.sha256 == blob.sha256 && it.folderId == blob.folderId
                        }
                        s.copy(mediaBlobs = listOf(blob) + dedup)
                    }
                    return@withContext blob
                } catch (e: Exception) {
                    failures += "${BlossomServerUrl.domain(server)}: ${e.message ?: e.javaClass.simpleName}"
                }
            }
            throw IllegalStateException("Upload failed on all Blossom servers: ${failures.joinToString("; ")}")
        } finally {
            heicTemp?.delete()
        }
    }

    fun detectDownloaderTools(): DesktopDownloaderAvailability = mediaDownloader.detectTools()

    private fun activeProxyUrlForDownloader(state: DesktopAppStateData): String? {
        val tor = detectTor()
        if (state.security.torRequired && tor == null) {
            throw IllegalStateException("Tor kill-switch is active but no Tor proxy is reachable")
        }
        return tor?.let {
            val scheme = if (it.protocol.name.equals("HTTP", ignoreCase = true)) "http" else "socks5h"
            "$scheme://${it.host}:${it.port}"
        }
    }

    suspend fun probeLinkedMedia(rawUrl: String): LinkedMediaInfo {
        val state = store.read()
        val proxyUrl = activeProxyUrlForDownloader(state)
        return mediaDownloader.probe(rawUrl, proxyUrl)
    }

    /**
     * Downloads video or audio from any yt-dlp-supported URL (1,750+ sites) or
     * direct media URL, then immediately uploads the resulting file to Blossom
     * and records it in the MEDIA library.
     */
    suspend fun downloadLinkedMediaAndUpload(
        request: LinkedMediaDownloadRequest,
        folderId: String? = null,
        onStage: (LinkedMediaDownloadStage) -> Unit = {},
    ): DesktopBlossomBlob = withContext(Dispatchers.IO) {
        TLog.i(
            "engine: downloadLinkedMediaAndUpload start url=%s mediaType=%s videoQuality=%s audioQuality=%s server=%s folderId=%s",
            request.url, request.mediaType, request.videoQuality.label, request.audioQuality.label,
            request.targetBlossomServer, folderId ?: "-",
        )
        val state = store.read()
        val proxyUrl = activeProxyUrlForDownloader(state)
        val http = relayPublisher.buildClient(
            state.security.torRequired,
            state.security.customTorHost,
            state.security.customTorPort,
        )
        val downloaded = mediaDownloader.download(
            request = request,
            httpClient = http,
            proxyUrl = proxyUrl,
            onStage = onStage,
        )
        TLog.i(
            "engine: download done file=%s (%d bytes, ext=%s, mime=%s, display=%s) workDir=%s",
            downloaded.file.path, downloaded.file.length(), downloaded.extension, downloaded.mime,
            downloaded.displayName, downloaded.workDir.path,
        )
        try {
            // Run-2 two-pass transcode (720p, tier bitrates, metadata stripped)
            // for videos; any failure falls back to the original download.
            val uploadFile = transcodeDownloadedVideo(request, downloaded, onStage)
            TLog.i("engine: uploading %s (%d bytes) to %s", uploadFile.path, uploadFile.length(), request.targetBlossomServer)
            onStage(
                LinkedMediaDownloadStage.UploadingToBlossom(
                    filename = downloaded.displayName,
                    server = request.targetBlossomServer,
                ),
            )
            val blob = uploadFileToBlossom(uploadFile, request.targetBlossomServer, folderId = folderId)
            TLog.i("engine: upload done blob=%s filename=%s server=%s", blob.url, blob.filename, blob.server)
            onStage(
                LinkedMediaDownloadStage.Done(
                    blossomUrl = blob.url,
                    filename = blob.filename,
                    server = blob.server,
                ),
            )
            blob
        } catch (t: Throwable) {
            TLog.e(t, "engine: downloadLinkedMediaAndUpload failed")
            throw t
        } finally {
            val cleaned = runCatching { downloaded.workDir.deleteRecursively() }
            if (cleaned.isFailure) {
                TLog.w("engine: workDir cleanup failed for %s: %s", downloaded.workDir.path, cleaned.exceptionOrNull()?.message)
            }
        }
    }

    /**
     * Two-pass run-2 transcode of a downloaded video into the chosen tier
     * (720p max, no upscaling, tier video/audio bitrates, metadata + chapters
     * stripped, faststart). The result replaces the downloaded file in the
     * work dir under the same name when possible, so the display name and
     * Blossom filename stay stable. Any failure (no ffmpeg, encoder errors,
     * timeout) returns the original download unchanged.
     */
    private fun transcodeDownloadedVideo(
        request: LinkedMediaDownloadRequest,
        downloaded: DesktopDownloadedFile,
        onStage: (LinkedMediaDownloadStage) -> Unit = {},
    ): File {
        TLog.i(
            "engine: transcode check mediaType=%s file=%s (%d bytes) quality=%s",
            request.mediaType, downloaded.file.path, downloaded.file.length(), request.videoQuality.label,
        )
        if (request.mediaType != LinkedMediaType.VIDEO) {
            TLog.i("engine: mediaType=%s — not VIDEO, uploading original download %s unchanged", request.mediaType, downloaded.file.name)
            return downloaded.file
        }
        if (!videoTranscoder.isFfmpegAvailable()) {
            TLog.w("linked-video: no ffmpeg with libx264 found; uploading original download %s", downloaded.file.name)
            onStage(LinkedMediaDownloadStage.Downloading(100f, -1L, "Transcode skipped: no ffmpeg with libx264 — uploading original"))
            return downloaded.file
        }
        // Distinct temp name: a ".mp4" twin of the input would collide with the
        // source file when yt-dlp already delivered an MP4 (ffmpeg refuses
        // input == output), which silently disabled the transcode.
        onStage(LinkedMediaDownloadStage.Downloading(100f, -1L, "Transcoding video (${request.videoQuality.label}) — two-pass 720p…"))
        val target = File(downloaded.workDir, "${downloaded.file.nameWithoutExtension}.run2.mp4")
        val ok = try {
            videoTranscoder.transcodeTwoPass(downloaded.file, target, request.videoQuality, downloaded.workDir)
        } catch (t: Throwable) {
            TLog.e(t, "engine: transcode threw for %s", downloaded.file.path)
            false
        }
        if (!ok || !target.exists() || target.length() == 0L) {
            target.delete()
            TLog.w("linked-video: two-pass transcode failed for %s; uploading original", downloaded.file.name)
            onStage(LinkedMediaDownloadStage.Downloading(100f, -1L, "Transcode failed — uploading original download"))
            return downloaded.file
        }
        // Keep the original name only when the extension still matches the
        // MP4 payload; otherwise upload the transcoded file under its own name
        // so Blossom content-type validation sees matching bytes/extension.
        TLog.i("engine: transcode ok: %s (%d bytes)", target.path, target.length())
        if (downloaded.file.extension.equals("mp4", ignoreCase = true) &&
            downloaded.file.delete() &&
            target.renameTo(downloaded.file)
        ) {
            TLog.i("engine: renamed transcoded file onto original name %s", downloaded.file.path)
            return downloaded.file
        }
        TLog.i("engine: uploading transcoded file under its own name %s", target.path)
        return target
    }

    /**
     * Local-file flow: the user picks a local file, videos are run-2 two-pass
     * transcoded (720p max, tier bitrates, metadata stripped) and the
     * TRANSCODED file is uploaded to Blossom. Any transcode failure falls back
     * to the original file; non-video files upload as-is. The picked file is
     * never modified in place — transcoding happens in a temp work dir.
     */
    suspend fun transcodeAndUploadFile(
        file: File,
        quality: LinkedVideoQuality,
        preferredServer: String? = null,
        folderId: String? = null,
        onProgress: ((bytesSent: Long, totalBytes: Long) -> Unit)? = null,
        onStage: (String) -> Unit = {},
    ): DesktopBlossomBlob = withContext(Dispatchers.IO) {
        TLog.i(
            "engine: transcodeAndUploadFile start file=%s (%d bytes) quality=%s preset=%s videoKbps=%d server=%s folderId=%s",
            file.path, file.length(), quality.label, quality.preset, quality.videoKbps,
            preferredServer ?: "-", folderId ?: "-",
        )
        require(file.exists() && file.isFile) { "File not found: ${file.path}" }
        val ext = file.extension.lowercase()
        val workDir = File(System.getProperty("java.io.tmpdir"), "tpost-transcode-${UUID.randomUUID()}")
        var uploadFile = file
        try {
            if (ext in LocalVideoExts) {
                onStage("Transcoding video (${quality.label}) — two-pass 720p…")
                if (!videoTranscoder.isFfmpegAvailable()) {
                    TLog.w("engine: no ffmpeg with libx264 found; uploading original %s", file.name)
                    onStage("Transcode skipped: no ffmpeg with libx264 — uploading original")
                } else {
                    workDir.mkdirs()
                    val target = File(workDir, "${file.nameWithoutExtension}.run2.mp4")
                    val ok = try {
                        videoTranscoder.transcodeTwoPass(file, target, quality, workDir)
                    } catch (t: Throwable) {
                        TLog.e(t, "engine: transcode threw for %s", file.path)
                        false
                    }
                    if (ok && target.exists() && target.length() > 0L) {
                        TLog.i("engine: transcode ok: %s (%d bytes)", target.path, target.length())
                        // Upload under the original name when it already ends in .mp4,
                        // otherwise under "<name>.mp4" so the extension matches the payload.
                        val renamed = if (ext == "mp4") File(workDir, file.name) else File(workDir, "${file.nameWithoutExtension}.mp4")
                        uploadFile = if (target.renameTo(renamed)) renamed else target
                        TLog.i("engine: uploading transcoded file %s", uploadFile.path)
                    } else {
                        target.delete()
                        TLog.w("engine: two-pass transcode failed for %s; uploading original", file.name)
                        onStage("Transcode failed — uploading original")
                    }
                }
            } else {
                TLog.i("engine: ext=%s — not a video, uploading original %s unchanged", ext, file.name)
            }
            TLog.i("engine: uploading %s (%d bytes) to %s", uploadFile.path, uploadFile.length(), preferredServer ?: "pool-default")
            val blob = uploadFileToBlossom(uploadFile, preferredServer, folderId = folderId, onProgress = onProgress)
            TLog.i("engine: upload done blob=%s filename=%s server=%s", blob.url, blob.filename, blob.server)
            blob
        } catch (t: Throwable) {
            TLog.e(t, "engine: transcodeAndUploadFile failed")
            throw t
        } finally {
            val cleaned = runCatching { workDir.deleteRecursively() }
            if (cleaned.isFailure) {
                TLog.w("engine: workDir cleanup failed for %s: %s", workDir.path, cleaned.exceptionOrNull()?.message)
            }
        }
    }

    suspend fun mirrorBlob(sha256: String, targetServerRaw: String): DesktopBlossomBlob {
        val state = store.read()
        val blob = state.mediaBlobs.firstOrNull { it.sha256.equals(sha256, ignoreCase = true) }
            ?: throw IllegalArgumentException("Blob $sha256 not found in library.")
        val target = BlossomServerUrl.normalize(targetServerRaw)
            ?: throw IllegalArgumentException("Invalid Blossom server URL: $targetServerRaw")
        val signer = ensureActiveSigner()
        val authHeader = BlossomAuth.header(
            signer = signer,
            type = BlossomAuth.TYPE_UPLOAD,
            alt = "Mirror ${blob.filename}",
            hash = blob.sha256,
            size = blob.sizeBytes.takeIf { it > 0L },
            servers = listOf(target),
        )
        val http = relayPublisher.buildClient(
            state.security.torRequired,
            state.security.customTorHost,
            state.security.customTorPort,
        )
        val res = relayPublisher.mirrorBlossomBlob(blob.url, target, authHeader, http)
        val mirrorUrl = res.url ?: BlossomServerUrl.blob(target, blob.sha256)
        val updated = blob.copy(mirrors = (blob.mirrors + mirrorUrl).distinct())
        store.update { s ->
            s.copy(mediaBlobs = s.mediaBlobs.map { if (it.sha256 == blob.sha256) it.copy(mirrors = updated.mirrors) else it })
        }
        return updated
    }

    suspend fun deleteBlob(
        sha256: String,
        removeFromServer: Boolean = false,
        folderId: String? = null,
    ): Boolean {
        val state = store.read()
        val blob = state.mediaBlobs.firstOrNull {
            it.sha256.equals(sha256, ignoreCase = true) && (removeFromServer || folderId == null || it.folderId == folderId)
        } ?: return false
        var remoteDeleted = false
        if (removeFromServer) {
            val signer = ensureActiveSigner()
            val authHeader = BlossomAuth.header(
                signer = signer,
                type = BlossomAuth.TYPE_DELETE,
                alt = "Delete ${blob.filename}",
                hash = blob.sha256,
                servers = listOf(blob.server),
            )
            val http = relayPublisher.buildClient(
                state.security.torRequired,
                state.security.customTorHost,
                state.security.customTorPort,
            )
            val ext = blob.filename.substringAfterLast('.', "").takeIf { it != blob.filename }.orEmpty()
            remoteDeleted = runCatching {
                BlossomClient(http).delete(blob.sha256, blob.server, authHeader, ext)
            }.getOrDefault(false)
        }
        store.update { s ->
            s.copy(
                mediaBlobs = s.mediaBlobs.filterNot {
                    it.sha256.equals(sha256, ignoreCase = true) && (removeFromServer || it.folderId == folderId)
                },
            )
        }
        return !removeFromServer || remoteDeleted
    }

    suspend fun syncBlossomList(serverUrlRaw: String? = null, folderId: String? = null): Int {
        val state = store.read()
        val resolvedFolder = folderId?.takeIf { fid -> state.mediaFolders.any { it.id == fid } }
        val signer = ensureActiveSigner()
        val server = BlossomServerUrl.normalize(serverUrlRaw ?: state.defaultBlossomServer)
            ?: throw IllegalArgumentException("Invalid Blossom server URL")
        val authHeader = BlossomAuth.header(
            signer = signer,
            type = BlossomAuth.TYPE_LIST,
            alt = "List blobs",
            servers = listOf(server),
        )
        val http = relayPublisher.buildClient(
            state.security.torRequired,
            state.security.customTorHost,
            state.security.customTorPort,
        )
        val remote = relayPublisher.listBlossomBlobs(server, signer.pubkey, authHeader, http)
        var added = 0
        store.update { s ->
            val knownShas = s.mediaBlobs.map { it.sha256.lowercase() }.toMutableSet()
            val extra = mutableListOf<DesktopBlossomBlob>()
            for (r in remote) {
                val sha = r.sha256?.lowercase()?.takeIf { it.isNotBlank() } ?: continue
                val url = r.url?.takeIf { it.isNotBlank() } ?: BlossomServerUrl.blob(server, sha)
                if (sha !in knownShas) {
                    knownShas += sha
                    val parsed = BlossomLinkParser.parse(url)
                    extra += DesktopBlossomBlob(
                        sha256 = sha,
                        url = url,
                        server = server,
                        filename = parsed?.suggestedName ?: "blossom-${sha.take(12)}",
                        mime = r.type?.takeIf { it.isNotBlank() } ?: parsed?.guessedMime ?: "application/octet-stream",
                        sizeBytes = r.size ?: 0L,
                        source = "SYNCED",
                        folderId = resolvedFolder,
                    )
                    added++
                }
            }
            s.copy(mediaBlobs = (extra + s.mediaBlobs).sortedByDescending { it.addedAtSec })
        }
        return added
    }

    // ── Social Bridges ───────────────────────────────────────────────────────

    fun addBridge(
        rawUrl: String,
        platformOverride: BridgePlatform? = null,
        includeSourceLink: Boolean = false,
        pollIntervalMinutes: Int = 60,
        timestampMode: BridgeTimestampMode = BridgeTimestampMode.BRIDGED_TIME,
        skipVideos: Boolean = false,
        bridgePinnedComments: Boolean = true,
    ): DesktopBridgeRecord {
        val platform = platformOverride ?: SocialBridgeUrlNormalizer.detectPlatform(rawUrl)
            ?: throw IllegalArgumentException(
                "Unsupported bridge URL. Supported: Facebook, Bluesky, Substack, MySpace, Telegram, Harbor (server|64-hex).",
            )
        val canonical = SocialBridgeUrlNormalizer.normalize(platform, rawUrl)
            ?: throw IllegalArgumentException("Could not normalize ${platform.displayName} URL: $rawUrl")
        val handle = SocialBridgeUrlNormalizer.displayHandle(platform, canonical)

        val (privBytes, bridgePubHex) = Crypto.generateKeyPair()
        val privHex = privBytes.joinToString("") { "%02x".format(it) }
        try {
            vault.putPrivateKey(bridgePubHex, privHex)
        } finally {
            privBytes.fill(0)
        }

        val record = DesktopBridgeRecord(
            id = UUID.randomUUID().toString().take(12),
            platformId = platform.id,
            canonicalUrl = canonical,
            handle = handle,
            displayName = handle,
            nostrPubkeyHex = bridgePubHex,
            enabled = true,
            includeSourceLink = includeSourceLink,
            pollIntervalMinutes = pollIntervalMinutes.coerceIn(5, 1440),
            timestampMode = timestampMode.id,
            skipVideos = skipVideos,
            bridgePinnedComments = bridgePinnedComments,
        )
        store.update { s ->
            s.copy(bridges = listOf(record) + s.bridges.filterNot { it.canonicalUrl == canonical })
        }
        rebalanceBridgesNow()
        return record
    }

    /**
     * Assigns every enabled bridge a distinct minute-mark of its hour (the same
     * rule as the Android alarm scheduler) and persists the resulting next-sync
     * timestamp. Called whenever the set changes — a bridge is added, removed,
     * re-enabled or paused — so bridges never pile up in the same few minutes.
     */
    fun rebalanceBridgesNow(nowSec: Long = System.currentTimeMillis() / 1000L): DesktopAppStateData = store.update { s ->
        val enabled = s.bridges.filter { it.enabled }.sortedBy { it.id }
        val next = s.bridges.map { b ->
            if (!b.enabled) return@map b.copy(nextSyncSec = null)
            val index = enabled.indexOfFirst { it.id == b.id }.coerceAtLeast(0)
            val interval = b.pollIntervalMinutes.coerceAtLeast(5)
            val offsetMs = BridgeSyncStagger.slotOffsetMs(index, enabled.size, interval)
            val triggerMs = BridgeSyncStagger.nextGridTimeMs(nowSec * 1000L, interval, offsetMs)
            b.copy(nextSyncSec = triggerMs / 1000L)
        }
        s.copy(bridges = next)
    }

    /**
     * Minute-mark offset for [bridge] among the enabled [set], in milliseconds.
     * Falls back to 0 when the bridge is not present in the set.
     */
    private fun slotOffsetMsFor(bridge: DesktopBridgeRecord, set: List<DesktopBridgeRecord>): Long {
        val enabled = set.filter { it.enabled }.sortedBy { it.id }
        if (enabled.isEmpty()) return 0L
        val index = enabled.indexOfFirst { it.id == bridge.id }
        if (index < 0) return 0L
        return BridgeSyncStagger.slotOffsetMs(index, enabled.size, bridge.pollIntervalMinutes.coerceAtLeast(5))
    }

    fun toggleBridge(bridgeId: String, enabled: Boolean): DesktopAppStateData {
        store.update { s ->
            s.copy(bridges = s.bridges.map { if (it.id == bridgeId) it.copy(enabled = enabled) else it })
        }
        return rebalanceBridgesNow()
    }

    /** Toggles whether this bridge skips video downloads/uploads. */
    fun setBridgeSkipVideos(bridgeId: String, skip: Boolean): DesktopAppStateData = store.update { s ->
        s.copy(bridges = s.bridges.map { if (it.id == bridgeId) it.copy(skipVideos = skip) else it })
    }

    /** Toggles whether this bridge bridges the author's pinned comment per post. */
    fun setBridgePinnedComments(bridgeId: String, bridgePinnedComments: Boolean): DesktopAppStateData = store.update { s ->
        s.copy(bridges = s.bridges.map { if (it.id == bridgeId) it.copy(bridgePinnedComments = bridgePinnedComments) else it })
    }

    fun setBridgeTimestampMode(bridgeId: String, mode: BridgeTimestampMode): DesktopAppStateData = store.update { s ->
        s.copy(bridges = s.bridges.map { if (it.id == bridgeId) it.copy(timestampMode = mode.id) else it })
    }

    fun removeBridge(bridgeId: String): DesktopAppStateData {
        val target = store.read().bridges.firstOrNull { it.id == bridgeId }
        if (target != null) vault.removePrivateKey(target.nostrPubkeyHex)
        store.update { s -> s.copy(bridges = s.bridges.filterNot { it.id == bridgeId }) }
        return rebalanceBridgesNow()
    }

    suspend fun syncBridgeNow(bridgeId: String): BridgeSyncSummary {
        val state = store.read()
        val bridge = state.bridges.firstOrNull { it.id == bridgeId }
            ?: throw IllegalArgumentException("Bridge not found: $bridgeId")
        val nowSec = System.currentTimeMillis() / 1000L

        // A bridge restored from an older vault can name a platform this build no
        // longer supports (Mastodon). Report it rather than fetching with the
        // Facebook fallback that `fromId` would hand back.
        if (BridgePlatform.isRetired(bridge.platformId)) {
            val message =
                "${BridgePlatform.displayNameForId(bridge.platformId)} support was removed. " +
                    "Delete this bridge and add a supported platform."
            store.update { s ->
                s.copy(
                    bridges = s.bridges.map {
                        if (it.id == bridgeId) it.copy(lastSyncSec = nowSec, lastStatus = "Error: $message") else it
                    },
                )
            }
            return BridgeSyncSummary(bridgeId, bridge.platform, 0, 0, 0, error = message)
        }

        relayPublisher.buildClient(
            state.security.torRequired,
            state.security.customTorHost,
            state.security.customTorPort,
        )

        val profileData = try {
            fetchBridgeOverride?.invoke(bridge.platform, bridge.canonicalUrl)
                ?: bridgeFetcher.fetch(
                    bridge.platform,
                    bridge.canonicalUrl,
                    enrichProfile = bridge.lastSyncSec == null,
                    includeDesktopForComments = bridge.bridgePinnedComments,
                )
        } catch (e: Exception) {
            val err = e.message ?: e.javaClass.simpleName
            store.update { s ->
                s.copy(
                    bridges = s.bridges.map {
                        if (it.id == bridgeId) it.copy(lastSyncSec = nowSec, lastStatus = "Error: $err") else it
                    },
                )
            }
            return BridgeSyncSummary(bridgeId, bridge.platform, 0, 0, 0, error = err)
        }

        val knownFingerprints = bridge.bridgedPosts.map { it.fingerprint }.toMutableSet()
        val newRecords = mutableListOf<DesktopBridgedPostRecord>()
        var skipped = 0
        var published = 0
        var pinnedCommentsPublished = 0
        var mediaUploaded = 0
        var permalinkFetchesRemaining = MAX_PERMALINK_FETCHES_PER_SYNC
        val signer = DesktopLocalKeySigner(bridge.nostrPubkeyHex, vault)
        val tsMode = bridge.timestampModeEnum

        for (post in profileData.posts.sortedBy { it.createdAtSec }) {
            if (post.fingerprint in knownFingerprints) {
                skipped++
                continue
            }
            if (bridge.skipVideos && post.videos.isNotEmpty()) {
                // Posts carrying a video are skipped entirely — they are neither
                // published nor recorded, so flipping the flag re-surfaces them.
                skipped++
                continue
            }

            val uploadedMedia = mutableListOf<UploadedBridgeMedia>()
            if (fetchBridgeOverride == null && state.blossomServers.isNotEmpty()) {
                val stagingDir = File(storagePaths.cacheDir, "bridge-staging").apply { mkdirs() }
                if (post.imageUrls.isNotEmpty()) {
                    for (imgUrl in post.imageUrls.take(4)) {
                        runCatching {
                            val tmpFile = bridgeFetcher.downloadImageToFile(imgUrl, stagingDir)
                            try {
                                val blob = uploadFileToBlossom(tmpFile)
                                uploadedMedia += UploadedBridgeMedia(blob.url, blob.sha256, blob.mime, blob.sizeBytes)
                            } finally {
                                tmpFile.delete()
                            }
                        }
                    }
                }
                if (post.videos.isNotEmpty() && !bridge.skipVideos) {
                    for (video in post.videos) {
                        runCatching {
                            uploadBridgeVideoToBlossom(video, stagingDir, relayPublisher.buildClient(state.security.torRequired, state.security.customTorHost, state.security.customTorPort), runCatching { activeProxyUrlForDownloader(state) }.getOrNull())
                        }.onSuccess { media -> uploadedMedia += media }
                            .onFailure { TLog.w(it, "bridge: video upload failed for post %s", post.fingerprint) }
                    }
                }
            }

            // Substack essays go out as NIP-23 articles, everything else as kind-1
            // notes — the same routing the Android bridge manager uses.
            val unsigned = if (post.isLongForm || bridge.platform.isLongForm) {
                FacebookBridgeNoteBuilder.buildLongFormNote(
                    pubkey = bridge.nostrPubkeyHex,
                    post = post,
                    uploadedMedia = uploadedMedia,
                    includeSourceLink = bridge.includeSourceLink,
                    timestampMode = tsMode,
                    nowSec = nowSec,
                )
            } else {
                FacebookBridgeNoteBuilder.buildNote(
                    pubkey = bridge.nostrPubkeyHex,
                    post = post,
                    uploadedMedia = uploadedMedia,
                    includeSourceLink = bridge.includeSourceLink,
                    timestampMode = tsMode,
                    nowSec = nowSec,
                )
            }
            if (unsigned.content.isBlank()) continue

            val signed = signer.signEvent(unsigned).getOrThrow()
            val report = publishEvent(signed, state)
            if (report.succeeded) {
                published++
                knownFingerprints += post.fingerprint

                // Bridge the author's pinned comment (if any) as a reply under
                // this post — exactly the same resolution path the Android
                // bridge uses.
                var pinnedFp: String? = null
                var pinnedEventId: String? = null
                if (bridge.bridgePinnedComments) {
                    val pinned = resolvePinnedComment(
                        bridge = bridge,
                        post = post,
                        permalinkBudget = permalinkFetchesRemaining,
                        onPermalinkFetched = { permalinkFetchesRemaining-- },
                    )
                    if (pinned != null) {
                        runCatching {
                            publishPinnedCommentReply(
                                bridge = bridge,
                                parentEventId = signed.id,
                                parentCreatedAtSec = signed.createdAt,
                                parentPermalinkUrl = post.permalinkUrl,
                                comment = pinned,
                                signer = signer,
                                state = state,
                                stagingDir = if (fetchBridgeOverride == null && state.blossomServers.isNotEmpty()) {
                                    File(storagePaths.cacheDir, "bridge-staging").apply { mkdirs() }
                                } else null,
                            )
                        }.onSuccess { reply ->
                            pinnedFp = pinned.fingerprint
                            pinnedEventId = reply.first
                            pinnedCommentsPublished++
                            mediaUploaded += reply.second
                        }.onFailure { TLog.w(it, "bridge: pinned comment publish failed for %s", post.fingerprint) }
                    }
                }

                newRecords += DesktopBridgedPostRecord(
                    fingerprint = post.fingerprint,
                    nostrEventId = signed.id,
                    sourceCreatedAtSec = post.createdAtSec,
                    syncedAtSec = nowSec,
                    textPreview = post.text.take(120),
                    mediaCount = uploadedMedia.size,
                    permalinkUrl = post.permalinkUrl,
                    pinnedCommentFingerprint = pinnedFp,
                    pinnedCommentEventId = pinnedEventId,
                )
            }
        }

        // Follow-up check: recent bridged posts that still lack a pinned comment
        // get one resolved and published now (e.g. the author pinned a comment
        // after the post was first synced).
        val followUpPinned = mutableMapOf<String, Pair<String, String>>() // permalink fingerprint -> (comment fp, reply event id)
        if (bridge.bridgePinnedComments && permalinkFetchesRemaining > 0) {
            val recentNeedingCheck = bridge.bridgedPosts
                .filter { it.pinnedCommentEventId == null }
                .sortedByDescending { it.syncedAtSec }
                .take(5)
            val fetchedByFingerprint = profileData.posts.associateBy { it.fingerprint }
            for (row in recentNeedingCheck) {
                if (permalinkFetchesRemaining <= 0) break
                val freshPost = fetchedByFingerprint[row.fingerprint]
                val permalink = freshPost?.permalinkUrl
                    ?.takeIf { FacebookHtmlParser.isPostPermalink(it, bridge.canonicalUrl) }
                    ?: row.permalinkUrl?.takeIf { FacebookHtmlParser.isPostPermalink(it, bridge.canonicalUrl) }
                val pinned = freshPost?.pinnedComment?.takeIf { it.hasPublishableContent }
                    ?: if (permalink != null) {
                        permalinkFetchesRemaining--
                        runCatching {
                            bridgeFetcher.fetchPinnedCommentForPost(
                                platform = bridge.platform,
                                permalinkUrl = permalink,
                                pageId = null,
                                pageName = profileData.name.ifBlank { bridge.displayName },
                                canonicalUrl = bridge.canonicalUrl,
                            )
                        }.onFailure { ce ->
                            TLog.w(ce, "bridge: follow-up permalink comment fetch failed for %s", permalink)
                        }.getOrNull()
                    } else null
                if (pinned != null && pinned.fingerprint != row.pinnedCommentFingerprint) {
                    runCatching {
                        publishPinnedCommentReply(
                            bridge = bridge,
                            parentEventId = row.nostrEventId,
                            parentCreatedAtSec = row.sourceCreatedAtSec,
                            parentPermalinkUrl = permalink,
                            comment = pinned,
                            signer = signer,
                            state = state,
                            stagingDir = if (fetchBridgeOverride == null && state.blossomServers.isNotEmpty()) {
                                File(storagePaths.cacheDir, "bridge-staging").apply { mkdirs() }
                            } else null,
                        )
                    }.onSuccess { reply ->
                        followUpPinned[row.fingerprint] = pinned.fingerprint to reply.first
                        pinnedCommentsPublished++
                        mediaUploaded += reply.second
                    }.onFailure { ce ->
                        TLog.w(ce, "bridge: follow-up pinned comment publish failed for fingerprint %s", row.fingerprint)
                    }
                }
            }
        }

        val statusText = buildString {
            append("Synced ${profileData.posts.size} fetched · $published published")
            if (pinnedCommentsPublished > 0) append(" + $pinnedCommentsPublished pinned comment${if (pinnedCommentsPublished == 1) "" else "s"}")
            if (skipped > 0) append(" · $skipped skipped")
        }
        store.update { s ->
            s.copy(
                bridges = s.bridges.map {
                    if (it.id == bridgeId) {
                        val newRecordsApplied = it.bridgedPosts.map { row ->
                            val follow = followUpPinned[row.fingerprint]
                            if (follow == null) row else row.copy(pinnedCommentFingerprint = follow.first, pinnedCommentEventId = follow.second)
                        }
                        it.copy(
                            displayName = profileData.name.ifBlank { it.displayName },
                            bio = profileData.bio.ifBlank { it.bio },
                            lastSyncSec = nowSec,
                            lastStatus = statusText,
                            bridgedPosts = (newRecordsApplied + newRecords).takeLast(500),
                        )
                    } else it
                },
            )
        }
        return BridgeSyncSummary(bridgeId, bridge.platform, profileData.posts.size, published, skipped, pinnedCommentsPublished = pinnedCommentsPublished)
    }

    /**
     * Downloads a bridged video via yt-dlp (360p MP4, merged), re-hosts it on
     * Blossom as a real `video/mp4`, then — best effort — re-hosts the poster
     * frame for the `imeta` tag. Returns the media record with `kind = VIDEO`.
     * Throws when the source exposes no playable URL (e.g. unusable attachment).
     */
    private suspend fun uploadBridgeVideoToBlossom(
        video: BridgeVideoAttachment,
        stagingDir: File,
        httpClient: OkHttpClient,
        proxyUrl: String?,
    ): UploadedBridgeMedia = withContext(Dispatchers.IO) {
        val url = video.downloadUrl
            ?: throw IllegalArgumentException("bridge video has no playable URL")
        val request = LinkedMediaDownloadRequest.forBridge(url)
        val downloaded = mediaDownloader.download(request, httpClient, proxyUrl)
        try {
            val blob = uploadFileToBlossom(downloaded.file)
            val posterUrl = video.thumbnailUrl
                ?.takeIf { it.startsWith("http") }
                ?.let { poster ->
                    runCatching {
                        val tmpFile = bridgeFetcher.downloadImageToFile(poster, stagingDir)
                        try {
                            uploadFileToBlossom(tmpFile).url
                        } finally {
                            tmpFile.delete()
                        }
                    }.onFailure { TLog.w(it, "bridge: video poster upload failed for %s", video) }
                        .getOrNull()
                }
            UploadedBridgeMedia(
                url = blob.url,
                mime = blob.mime.ifBlank { "video/mp4" },
                sha256 = blob.sha256,
                sizeBytes = blob.sizeBytes,
                kind = BridgeMediaKind.VIDEO,
                durationSeconds = video.durationSeconds?.toDouble(),
                thumbnailUrl = posterUrl,
            )
        } finally {
            runCatching { downloaded.file.delete() }
            runCatching { downloaded.workDir.deleteRecursively() }
        }
    }

    fun exportBridgeBackup(bridgeId: String, passphrase: String): ByteArray {
        val state = store.read()
        val bridge = state.bridges.firstOrNull { it.id == bridgeId }
            ?: throw IllegalArgumentException("Bridge not found: $bridgeId")
        val privHex = vault.getPrivateKey(bridge.nostrPubkeyHex)
            ?: throw IllegalStateException("Bridge private key missing from vault.")
        val payload = FacebookBridgeBackupPayload(
            exportedAt = System.currentTimeMillis() / 1000L,
            account = ExportedBridgeAccount(bridge.nostrPubkeyHex, privHex, bridge.displayName, relays = state.relays),
            bridge = ExportedBridgeConfig(
                platform = bridge.platform.id,
                fbUrl = bridge.canonicalUrl,
                fbName = bridge.displayName,
                fbBio = bridge.bio,
                nostrPubkey = bridge.nostrPubkeyHex,
                syncIntervalMinutes = bridge.pollIntervalMinutes,
                enabled = bridge.enabled,
                includeSourceLink = bridge.includeSourceLink,
                skipVideos = bridge.skipVideos,
            bridgePinnedComments = bridge.bridgePinnedComments,
                timestampMode = bridge.timestampModeEnum.id,
                createdAt = bridge.createdAtSec,
                lastSyncAt = bridge.lastSyncSec,
                lastStatus = bridge.lastStatus,
                syncedPostCount = bridge.syncedPostCount,
            ),
            bridgedPosts = bridge.bridgedPosts.map { p ->
                ExportedBridgedPost(p.fingerprint, p.sourceCreatedAtSec, p.nostrEventId, p.textPreview, p.mediaCount, p.syncedAtSec, p.permalinkUrl, p.pinnedCommentFingerprint, p.pinnedCommentEventId)
            },
        )
        return FacebookBridgeBackupCrypto.encrypt(payload, passphrase)
    }

    fun importBridgeBackup(encryptedBytes: ByteArray, passphrase: String): DesktopBridgeRecord {
        val payload = FacebookBridgeBackupCrypto.decrypt(encryptedBytes, passphrase)
        vault.putPrivateKey(payload.account.pubkey, payload.account.privkeyHex)
        val platform = BridgePlatform.fromId(payload.bridge.platform)
        val record = DesktopBridgeRecord(
            id = UUID.randomUUID().toString().take(12),
            platformId = platform.id,
            canonicalUrl = payload.bridge.fbUrl,
            handle = SocialBridgeUrlNormalizer.displayHandle(platform, payload.bridge.fbUrl),
            displayName = payload.bridge.fbName,
            bio = payload.bridge.fbBio,
            nostrPubkeyHex = payload.account.pubkey,
            enabled = payload.bridge.enabled,
            includeSourceLink = payload.bridge.includeSourceLink,
            skipVideos = payload.bridge.skipVideos,
            bridgePinnedComments = payload.bridge.bridgePinnedComments,
            pollIntervalMinutes = payload.bridge.syncIntervalMinutes,
            timestampMode = BridgeTimestampMode.fromId(payload.bridge.timestampMode).id,
            createdAtSec = payload.bridge.createdAt,
            lastSyncSec = payload.bridge.lastSyncAt,
            lastStatus = "Restored from encrypted backup (${payload.bridgedPosts.size} posts preserved)",
            bridgedPosts = payload.bridgedPosts.map { p ->
                DesktopBridgedPostRecord(p.postFingerprint, p.nostrEventId, p.fbCreatedAt, p.syncedAt, p.textPreview, p.mediaCount, p.permalinkUrl, p.pinnedCommentFingerprint, p.pinnedCommentEventId)
            },
        )
        store.update { s ->
            s.copy(bridges = listOf(record) + s.bridges.filterNot { it.canonicalUrl == record.canonicalUrl })
        }
        return record
    }

    // ── Meme Machine (scheduled image posts) ──────────────────────────────────

    fun getMemeMachineConfig(): MemeMachineConfig? = store.read().memeMachine

    fun saveMemeMachineConfig(config: MemeMachineConfig): DesktopAppStateData = store.update { s ->
        s.copy(memeMachine = config)
    }

    fun addMemeImages(paths: List<String>): MemeMachineConfig {
        val state = store.read()
        val current = state.memeMachine ?: MemeMachineConfig()
        val cleaned = paths.map { it.trim() }.filter { it.isNotEmpty() }
        val next = current.copy(
            queue = current.queue + cleaned,
            // New images in the queue re-arm the machine when it was exhausted
            exhaustedNotifiedFor = null,
        )
        store.update { s -> s.copy(memeMachine = next) }
        return next
    }

    fun removeMemeImageAt(index: Int): MemeMachineConfig {
        val state = store.read()
        val current = state.memeMachine ?: return MemeMachineConfig()
        val next = current.copy(queue = current.queue.filterIndexed { i, _ -> i != index })
        store.update { s -> s.copy(memeMachine = next) }
        return next
    }

    fun clearMemeQueue(): MemeMachineConfig {
        val state = store.read()
        val current = state.memeMachine ?: return MemeMachineConfig()
        val next = current.copy(queue = emptyList(), exhaustedNotifiedFor = null)
        store.update { s -> s.copy(memeMachine = next) }
        return next
    }

    fun clearMemeNotification(): DesktopAppStateData = store.update { s ->
        s.copy(memeNotification = null, memeNotificationAtSec = null)
    }

    /**
     * Posts the next due meme slot (if any) — one image per check. The machine
     * never crashes or silently loops: a full queue produces a notification and
     * a permanent stop until the user adds images again.
     */
    suspend fun runMemeMachineDue(nowSec: Long = System.currentTimeMillis() / 1000L): MemeMachineConfig {
        val state = store.read()
        val config = state.memeMachine ?: return MemeMachineConfig()
        if (!config.enabled) return config
        val zone = java.time.ZoneId.systemDefault()

        val exhaustionKey = MemeMachine.exhaustionNotificationKey(config)
        if (exhaustionKey != null) {
            store.update { s ->
                s.copy(
                    memeMachine = config.copy(exhaustedNotifiedFor = exhaustionKey),
                    memeNotification = "Meme Machine queue is empty — stopped after ${config.postedCount} post${if (config.postedCount == 1) "" else "s"}. Add images to resume.",
                    memeNotificationAtSec = nowSec,
                )
            }
            return store.read().memeMachine ?: config
        }

        val dueSlot = MemeMachine.nextDueSlot(config, nowSec * 1000L, zone) ?: return config
        val imageRef = MemeMachine.nextImage(config) ?: return config
        val signer = ensureActiveSigner()
        val now = System.currentTimeMillis()

        try {
            val imageUrl = uploadMemeImage(imageRef, signer)
            val content = MemeMachine.formatContent(config, imageUrl)
            val hashtagTags = config.hashtags
                .map { it.trim().removePrefix("#").lowercase() }
                .filter { it.isNotEmpty() }
                .distinct()
            val bodyParts = mutableListOf<String>()
            if (config.caption.isNotBlank()) bodyParts += config.caption.trim()
            if (imageUrl.isNotBlank()) bodyParts += imageUrl
            val fullContent = bodyParts.joinToString("\n\n").ifBlank { content }
            val tags = mutableListOf<JsonArray>()
            tags += JsonArray(
                listOf(
                    JsonPrimitive("imeta"),
                    JsonPrimitive("url $imageUrl"),
                    JsonPrimitive("m ${FileKinds.mimeFor(null, imageRef)}"),
                ),
            )
            hashtagTags.forEach { tag ->
                tags += JsonArray(listOf(JsonPrimitive("t"), JsonPrimitive(tag)))
            }
            val unsigned = UnsignedEvent(
                pubkey = signer.pubkey,
                createdAt = nowSec,
                kind = EventKind.TEXT_NOTE,
                tags = tags,
                content = fullContent,
            )
            val signed = signer.signEvent(unsigned).getOrThrow()
            val report = publishEvent(signed, store.read())
            if (report.succeeded) {
                val nextQueue = config.queue.drop(1)
                val next = config.copy(
                    queue = nextQueue,
                    postedCount = config.postedCount + 1,
                    lastPostedSlotKey = dueSlot.key,
                    exhaustedNotifiedFor = if (nextQueue.isEmpty()) config.postedCount + 1 else config.exhaustedNotifiedFor,
                )
                store.update { s ->
                    s.copy(
                        memeMachine = next,
                        memeNotification = if (nextQueue.isEmpty()) {
                            "Meme Machine queue is empty — stopped after ${next.postedCount} post${if (next.postedCount == 1) "" else "s"}. Add images to resume."
                        } else {
                            s.memeNotification
                        },
                        memeNotificationAtSec = if (nextQueue.isEmpty()) nowSec else s.memeNotificationAtSec,
                    )
                }
            }
        } catch (e: Exception) {
            TLog.w(e, "meme-machine: failed to post slot %s", dueSlot.key)
        }
        return store.read().memeMachine ?: config
    }

    /** Uploads a local image file to Blossom and returns the public URL, best effort. */
    private suspend fun uploadMemeImage(imageRef: String, signer: DesktopLocalKeySigner): String {
        if (imageRef.startsWith("http")) return imageRef
        val file = File(imageRef)
        if (!file.exists() || !file.isFile) throw IllegalArgumentException("Image not found: $imageRef")
        val blob = uploadFileToBlossom(file)
        return blob.url
    }

    // ── Outbox (queue & auto-send) ───────────────────────────────────────────

    fun queueOutboxPost(
        content: String,
        contentWarning: String = "",
        attachmentPaths: List<String> = emptyList(),
    ): DesktopOutboxPost {
        val cleaned = content.trim()
        val files = attachmentPaths.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        require(cleaned.isNotEmpty() || files.isNotEmpty()) {
            "Outbox post needs text or at least one media file."
        }
        val authorPub = ensureActiveSigner().pubkey
        val post = DesktopOutboxPost(
            id = UUID.randomUUID().toString().take(12),
            authorPubkeyHex = authorPub,
            content = cleaned,
            contentWarning = contentWarning.trim(),
            attachmentPaths = files,
            status = DesktopOutboxPost.STATUS_WAITING_NETWORK,
        )
        store.update { s -> s.copy(outboxPosts = listOf(post) + s.outboxPosts) }
        return post
    }

    suspend fun sendOutboxPostNow(
        postId: String,
        nowSec: Long = System.currentTimeMillis() / 1000L,
        retryOnFailure: Boolean = false,
    ): DesktopOutboxPost {
        val state = store.read()
        val post = state.outboxPosts.firstOrNull { it.id == postId }
            ?: throw IllegalArgumentException("Outbox post not found: $postId")
        if (post.status == DesktopOutboxPost.STATUS_SENT) return post

        val uploaded = mutableListOf<DesktopBlossomBlob>()
        if (post.attachmentPaths.isNotEmpty()) {
            store.update { s ->
                s.copy(
                    outboxPosts = s.outboxPosts.map {
                        if (it.id == postId) it.copy(status = DesktopOutboxPost.STATUS_UPLOADING, lastError = null) else it
                    },
                )
            }
            for (path in post.attachmentPaths) {
                val file = File(path)
                try {
                    uploaded += uploadFileToBlossom(file)
                } catch (e: Exception) {
                    val err = e.message ?: "Media upload failed"
                    val nextStatus = if (retryOnFailure) {
                        DesktopOutboxPost.STATUS_WAITING_NETWORK
                    } else {
                        DesktopOutboxPost.STATUS_FAILED
                    }
                    return updateOutboxStatus(postId, nextStatus, lastError = err)
                }
            }
        }

        store.update { s ->
            s.copy(
                outboxPosts = s.outboxPosts.map {
                    if (it.id == postId) it.copy(status = DesktopOutboxPost.STATUS_PUBLISHING, lastError = null) else it
                },
            )
        }

        val current = store.read()
        val signer = if (vault.getPrivateKey(post.authorPubkeyHex) != null) {
            DesktopLocalKeySigner(post.authorPubkeyHex, vault)
        } else {
            ensureActiveSigner()
        }
        val bodyParts = mutableListOf<String>()
        if (post.content.isNotBlank()) bodyParts += post.content.trim()
        if (uploaded.isNotEmpty()) bodyParts += uploaded.joinToString("\n") { it.url }
        val fullContent = bodyParts.joinToString("\n\n").trim()

        val tags = mutableListOf<JsonArray>()
        if (post.contentWarning.isNotBlank()) {
            tags += JsonArray(listOf(JsonPrimitive("content-warning"), JsonPrimitive(post.contentWarning)))
        }
        for (blob in uploaded) {
            val fields = mutableListOf("imeta", "url ${blob.url}", "m ${blob.mime}", "x ${blob.sha256}")
            if (blob.sizeBytes > 0L) fields += "size ${blob.sizeBytes}"
            tags += JsonArray(fields.map { JsonPrimitive(it) })
        }
        val seenTags = LinkedHashSet<String>()
        HASHTAG_REGEX.findAll(fullContent).forEach { seenTags += it.groupValues[1].lowercase() }
        seenTags.forEach { t -> tags += JsonArray(listOf(JsonPrimitive("t"), JsonPrimitive(t))) }

        val unsigned = UnsignedEvent(
            pubkey = signer.pubkey,
            createdAt = nowSec,
            kind = EventKind.TEXT_NOTE,
            tags = tags,
            content = fullContent,
        )
        val signed = signer.signEvent(unsigned).getOrThrow()
        val report = runCatching { publishEvent(signed, current) }.getOrNull()
        return if (report?.succeeded == true) {
            updateOutboxStatus(postId, DesktopOutboxPost.STATUS_SENT, publishedEventId = signed.id, lastError = null)
        } else {
            val msg = report?.let {
                "No relay accepted (${it.rejectedRelays.size} rejected, ${it.failedRelays.size} failed)"
            } ?: "Relay publish failed"
            val nextStatus = if (retryOnFailure) {
                DesktopOutboxPost.STATUS_WAITING_NETWORK
            } else {
                DesktopOutboxPost.STATUS_FAILED
            }
            updateOutboxStatus(postId, nextStatus, lastError = msg)
        }
    }

    private fun updateOutboxStatus(
        postId: String,
        status: String,
        publishedEventId: String? = null,
        lastError: String? = null,
    ): DesktopOutboxPost {
        var result: DesktopOutboxPost? = null
        store.update { s ->
            s.copy(
                outboxPosts = s.outboxPosts.map {
                    if (it.id == postId) {
                        val updated = it.copy(
                            status = status,
                            publishedEventId = publishedEventId ?: it.publishedEventId,
                            lastError = lastError,
                        )
                        result = updated
                        updated
                    } else {
                        it
                    }
                },
            )
        }
        return result ?: throw IllegalArgumentException("Outbox post not found: $postId")
    }

    fun deleteOutboxPost(postId: String): DesktopAppStateData = store.update { s ->
        s.copy(outboxPosts = s.outboxPosts.filterNot { it.id == postId })
    }

    // ── Scheduled Notes & DMS ────────────────────────────────────────────────

    fun composeScheduledNote(
        content: String,
        mediaUrls: List<String> = emptyList(),
        contentWarning: String = "",
        extraHashtags: List<String> = emptyList(),
        pollEnabled: Boolean = false,
        pollOptions: List<String> = emptyList(),
        pollMultiple: Boolean = false,
        scheduledForSec: Long = (System.currentTimeMillis() / 1000L) + 3600L,
        isDms: Boolean = false,
    ): DesktopScheduledNoteRecord {
        val cleanedContent = content.trim()
        val cleanedMedia = mediaUrls.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        require(cleanedContent.isNotEmpty() || cleanedMedia.isNotEmpty()) { "Note needs text or at least one media link." }
        val authorPub = ensureActiveSigner().pubkey
        val record = DesktopScheduledNoteRecord(
            id = UUID.randomUUID().toString().take(12),
            authorPubkeyHex = authorPub,
            content = cleanedContent,
            mediaUrls = cleanedMedia,
            contentWarning = contentWarning.trim(),
            extraHashtags = extraHashtags.map { it.trim().trimStart('#').lowercase() }.filter { it.isNotEmpty() }.distinct(),
            pollEnabled = pollEnabled,
            pollOptions = pollOptions.map { it.trim() }.filter { it.isNotEmpty() },
            pollMultiple = pollMultiple,
            scheduledForSec = if (isDms) 0L else scheduledForSec,
            isDms = isDms,
            status = DesktopScheduledNoteRecord.STATUS_PENDING,
        )
        store.update { s -> s.copy(scheduledNotes = listOf(record) + s.scheduledNotes) }
        return record
    }

    fun cancelScheduledNote(noteId: String): DesktopAppStateData = store.update { s ->
        s.copy(
            scheduledNotes = s.scheduledNotes.map {
                if (it.id == noteId && it.status == DesktopScheduledNoteRecord.STATUS_PENDING) it.copy(status = DesktopScheduledNoteRecord.STATUS_CANCELLED)
                else it
            },
        )
    }

    fun deleteScheduledNote(noteId: String): DesktopAppStateData = store.update { s ->
        s.copy(scheduledNotes = s.scheduledNotes.filterNot { it.id == noteId })
    }

    fun armDeadManSwitch(
        enabled: Boolean,
        intervalHours: Int = store.read().deadManSwitch.intervalHours,
        hidden: Boolean = store.read().deadManSwitch.hidden,
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): DesktopDeadManSwitchConfig = store.update { s ->
        s.copy(
            deadManSwitch = s.deadManSwitch.copy(
                enabled = enabled,
                intervalHours = intervalHours.coerceIn(1, 24 * 365),
                hidden = hidden,
                lastCheckInSec = nowSec,
            ),
        )
    }.deadManSwitch

    fun checkInDeadManSwitch(nowSec: Long = System.currentTimeMillis() / 1000L): DesktopDeadManSwitchConfig =
        store.update { s -> s.copy(deadManSwitch = s.deadManSwitch.copy(lastCheckInSec = nowSec)) }.deadManSwitch

    fun buildUnsignedEventForNote(
        note: DesktopScheduledNoteRecord,
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): UnsignedEvent {
        val bodyParts = mutableListOf<String>()
        if (note.content.isNotBlank()) bodyParts += note.content.trim()
        val extraMedia = note.mediaUrls.filterNot { url -> note.content.contains(url) }
        if (extraMedia.isNotEmpty()) bodyParts += extraMedia.joinToString("\n")
        val fullContent = bodyParts.joinToString("\n\n").trim()

        val tags = mutableListOf<JsonArray>()
        val isPoll = note.pollEnabled && note.pollOptions.size >= 2
        if (isPoll) {
            note.pollOptions.forEachIndexed { idx, opt ->
                tags += JsonArray(listOf(JsonPrimitive("option"), JsonPrimitive("opt_${idx + 1}"), JsonPrimitive(opt)))
            }
            val pollType = if (note.pollMultiple) Nip88.PollType.MULTIPLECHOICE else Nip88.PollType.SINGLECHOICE
            tags += JsonArray(listOf(JsonPrimitive("polltype"), JsonPrimitive(pollType.name.lowercase())))
        }
        if (note.contentWarning.isNotBlank()) {
            tags += JsonArray(listOf(JsonPrimitive("content-warning"), JsonPrimitive(note.contentWarning)))
        }
        val stateBlobs = store.read().mediaBlobs.associateBy { it.url }
        for (url in note.mediaUrls) {
            val blob = stateBlobs[url]
            val parsed = BlossomLinkParser.parse(url)
            val fields = mutableListOf("imeta", "url $url")
            val mime = blob?.mime ?: parsed?.guessedMime
            if (!mime.isNullOrBlank()) fields += "m $mime"
            val sha = blob?.sha256 ?: parsed?.sha256
            if (!sha.isNullOrBlank()) fields += "x $sha"
            if (blob != null && blob.sizeBytes > 0L) fields += "size ${blob.sizeBytes}"
            tags += JsonArray(fields.map { JsonPrimitive(it) })
        }
        val seenTags = LinkedHashSet<String>()
        HASHTAG_REGEX.findAll(fullContent).forEach { seenTags += it.groupValues[1].lowercase() }
        note.extraHashtags.forEach { t -> if (t.isNotBlank()) seenTags += t.lowercase() }
        seenTags.forEach { t -> tags += JsonArray(listOf(JsonPrimitive("t"), JsonPrimitive(t))) }

        return UnsignedEvent(
            pubkey = note.authorPubkeyHex,
            createdAt = nowSec,
            kind = if (isPoll) EventKind.POLL else EventKind.TEXT_NOTE,
            tags = tags,
            content = fullContent,
        )
    }

    suspend fun publishScheduledNoteNow(
        noteId: String,
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): DesktopPublishReport {
        val state = store.read()
        val note = state.scheduledNotes.firstOrNull { it.id == noteId }
            ?: throw IllegalArgumentException("Scheduled note not found: $noteId")
        val signer = if (vault.getPrivateKey(note.authorPubkeyHex) != null) {
            DesktopLocalKeySigner(note.authorPubkeyHex, vault)
        } else {
            ensureActiveSigner()
        }
        val unsigned = buildUnsignedEventForNote(note.copy(authorPubkeyHex = signer.pubkey), nowSec)
        val signed = signer.signEvent(unsigned).getOrThrow()
        val report = publishEvent(signed, state)
        store.update { s ->
            s.copy(
                scheduledNotes = s.scheduledNotes.map {
                    if (it.id == noteId) {
                        if (report.succeeded) it.copy(status = DesktopScheduledNoteRecord.STATUS_PUBLISHED, publishedEventId = signed.id, lastError = null)
                        else it.copy(status = DesktopScheduledNoteRecord.STATUS_FAILED, lastError = "No relay accepted (${report.rejectedRelays.size} rejected, ${report.failedRelays.size} failed)")
                    } else it
                },
            )
        }
        return report
    }

    suspend fun processDueWork(
        nowSec: Long = System.currentTimeMillis() / 1000L,
        syncDueBridges: Boolean = true,
    ): DueWorkSummary {
        val state = store.read()
        var pubScheduled = 0
        var failScheduled = 0

        val dueRegular = state.scheduledNotes.filter {
            !it.isDms && it.status == DesktopScheduledNoteRecord.STATUS_PENDING && it.scheduledForSec in 1L..nowSec
        }
        for (note in dueRegular) {
            val rep = runCatching { publishScheduledNoteNow(note.id, nowSec) }.getOrNull()
            if (rep?.succeeded == true) pubScheduled++ else failScheduled++
        }

        var triggeredDms = false
        var pubDms = 0
        if (state.deadManSwitch.isExpired(nowSec)) {
            triggeredDms = true
            val dmsNotes = state.scheduledNotes.filter { it.isDms && it.status == DesktopScheduledNoteRecord.STATUS_PENDING }
            for (note in dmsNotes) {
                val rep = runCatching { publishScheduledNoteNow(note.id, nowSec) }.getOrNull()
                if (rep?.succeeded == true) pubDms++
            }
            store.update { s -> s.copy(deadManSwitch = s.deadManSwitch.copy(enabled = false, lastTriggeredSec = nowSec)) }
        }

        var sentOutbox = 0
        val waitingOutbox = store.read().outboxPosts.filter {
            it.status == DesktopOutboxPost.STATUS_WAITING_NETWORK
        }
        for (post in waitingOutbox) {
            val updated = runCatching {
                sendOutboxPostNow(post.id, nowSec = nowSec, retryOnFailure = true)
            }.getOrNull()
            if (updated?.status == DesktopOutboxPost.STATUS_SENT) sentOutbox++
        }

        runCatching { runMemeMachineDue(nowSec) }

        var syncedBridges = 0
        if (syncDueBridges) {
            val currentBridges = store.read().bridges.filter { b ->
                b.enabled && b.nextSyncSec != null && nowSec >= b.nextSyncSec!!
            }
            for (b in currentBridges) {
                val res = runCatching { syncBridgeNow(b.id) }.getOrNull()
                if (res != null && res.error == null) syncedBridges++
                // After every due pass, place the bridge on its next grid slot.
                store.update { s ->
                    s.copy(
                        bridges = s.bridges.map {
                            if (it.id == b.id) {
                                val interval = it.pollIntervalMinutes.coerceAtLeast(5)
                                val offsetMs = slotOffsetMsFor(it, s.bridges)
                                val triggerMs = BridgeSyncStagger.nextGridTimeMs(System.currentTimeMillis(), interval, offsetMs)
                                it.copy(nextSyncSec = triggerMs / 1000L)
                            } else it
                        },
                    )
                }
            }
        }
        return DueWorkSummary(pubScheduled, failScheduled, triggeredDms, pubDms, syncedBridges, sentOutbox)
    }

    fun startBackgroundLoops(intervalMs: Long = 30_000L) {
        runCatching { rebalanceBridgesNow() }
        scheduler.schedulePeriodic(
            jobId = "tpost-due-work-loop",
            initialDelayMs = 5_000L,
            intervalMs = intervalMs.coerceAtLeast(5_000L),
        ) { runCatching { processDueWork() } }
    }

    fun addRelay(rawUrl: String): DesktopAppStateData {
        val normalized = RelayPool.normalize(rawUrl)
        require(RelayPool.isValidRelayUrl(normalized)) { "Invalid relay URL: $rawUrl" }
        return store.update { s -> s.copy(relays = (s.relays + normalized).distinct()) }
    }

    fun removeRelay(url: String): DesktopAppStateData = store.update { s -> s.copy(relays = s.relays.filterNot { it == url }) }

    fun resetRelays(): DesktopAppStateData = store.update { s -> s.copy(relays = Tunables.NEW_INSTALL_RELAYS) }

    fun addBlossomServer(rawUrl: String): DesktopAppStateData {
        val normalized = BlossomServerUrl.normalize(rawUrl) ?: throw IllegalArgumentException("Invalid Blossom server URL: $rawUrl")
        return store.update { s ->
            val next = (s.blossomServers + normalized).distinct()
            s.copy(blossomServers = next, defaultBlossomServer = s.defaultBlossomServer.ifBlank { normalized })
        }
    }

    fun removeBlossomServer(url: String): DesktopAppStateData = store.update { s ->
        val next = s.blossomServers.filterNot { it == url }
        val nextDefault = if (s.defaultBlossomServer == url) next.firstOrNull().orEmpty() else s.defaultBlossomServer
        s.copy(blossomServers = next, defaultBlossomServer = nextDefault)
    }

    fun setDefaultBlossomServer(url: String): DesktopAppStateData {
        val normalized = BlossomServerUrl.normalize(url) ?: throw IllegalArgumentException("Invalid Blossom server URL: $url")
        return store.update { s ->
            s.copy(blossomServers = (listOf(normalized) + s.blossomServers).distinct(), defaultBlossomServer = normalized)
        }
    }

    suspend fun publishBlossomServerList(): DesktopPublishReport {
        val state = store.read()
        val signer = ensureActiveSigner()
        val tags = state.blossomServers.map { s -> JsonArray(listOf(JsonPrimitive("server"), JsonPrimitive(s))) }
        val unsigned = UnsignedEvent(signer.pubkey, System.currentTimeMillis() / 1000L, KIND_BLOSSOM_SERVERS, tags, "")
        val signed = signer.signEvent(unsigned).getOrThrow()
        return publishEvent(signed, state)
    }

    fun setTorConfig(torRequired: Boolean, customHost: String = "127.0.0.1", customPort: Int = 9050): DesktopSecurityConfig {
        val updated = store.update { s ->
            s.copy(
                security = s.security.copy(
                    torRequired = torRequired,
                    customTorHost = customHost.trim().ifEmpty { "127.0.0.1" },
                    customTorPort = customPort.takeIf { it in 1..65535 } ?: 9050,
                ),
            )
        }.security
        relayPublisher.buildClient(updated.torRequired, updated.customTorHost, updated.customTorPort)
        return updated
    }

    fun detectTor(): TorProxyEndpoint? = torProvider.detectLocalTor(timeoutMs = 250)

    fun setPin(pin: String): DesktopSecurityConfig {
        val clean = pin.trim()
        require(clean.length >= 4) { "PIN must be at least 4 characters." }
        return store.update { s -> s.copy(security = s.security.copy(pinHash = PinHasher.hash(clean))) }.security
    }

    fun verifyPin(pin: String): Boolean {
        val stored = store.read().security.pinHash ?: return true
        return PinHasher.verify(pin.trim(), stored)
    }

    fun clearPin(): DesktopSecurityConfig =
        store.update { s -> s.copy(security = s.security.copy(pinHash = null)) }.security

    fun upsertDecoyNote(id: String? = null, title: String, body: String): DesktopDecoyNote {
        val note = DesktopDecoyNote(
            id = id?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString().take(10),
            title = title.trim().ifEmpty { "Untitled note" },
            body = body,
            updatedAtSec = System.currentTimeMillis() / 1000L,
        )
        store.update { s ->
            val rest = s.security.decoyNotes.filterNot { it.id == note.id }
            s.copy(security = s.security.copy(decoyNotes = listOf(note) + rest))
        }
        return note
    }

    fun deleteDecoyNote(id: String): DesktopAppStateData = store.update { s ->
        s.copy(security = s.security.copy(decoyNotes = s.security.decoyNotes.filterNot { it.id == id }))
    }

    fun duressWipeAll() {
        scheduler.activeJobIds().forEach { scheduler.cancel(it) }
        vault.wipeAll()
        store.wipeAll()
    }

    /**
     * Resolves the pinned comment for a bridged post: the author's pinned comment
     * as collected from the timeline payload first, then (when the payload lacks
     * one) by fetching the post permalink. Mirrors the Android bridge manager's
     * resolution logic.
     */
    private suspend fun resolvePinnedComment(
        bridge: DesktopBridgeRecord,
        post: FacebookPostData,
        permalinkBudget: Int,
        onPermalinkFetched: () -> Unit,
    ): FacebookPinnedCommentData? {
        post.pinnedComment?.takeIf { it.hasPublishableContent }?.let { return it }
        if (permalinkBudget <= 0) return null
        val permalink = post.permalinkUrl
            ?.takeIf { FacebookHtmlParser.isPostPermalink(it, bridge.canonicalUrl) }
            ?: return null
        onPermalinkFetched()
        return runCatching {
            bridgeFetcher.fetchPinnedCommentForPost(
                platform = bridge.platform,
                permalinkUrl = permalink,
                pageId = null,
                pageName = bridge.displayName,
                canonicalUrl = bridge.canonicalUrl,
            )
        }.onFailure {
            TLog.w(it, "bridge: permalink comment fetch failed for %s", permalink)
        }.getOrNull()
    }

    /**
     * Uploads the comment's images/videos to Blossom and publishes the reply
     * under [parentEventId]. Returns the reply event id and the media count.
     */
    private suspend fun publishPinnedCommentReply(
        bridge: DesktopBridgeRecord,
        parentEventId: String,
        parentCreatedAtSec: Long,
        parentPermalinkUrl: String?,
        comment: FacebookPinnedCommentData,
        signer: DesktopLocalKeySigner,
        state: DesktopAppStateData,
        stagingDir: File?,
    ): Pair<String, Int> {
        val uploadedMedia = mutableListOf<UploadedBridgeMedia>()
        if (stagingDir != null) {
            for (imgUrl in comment.imageUrls.take(4)) {
                runCatching {
                    val tmpFile = bridgeFetcher.downloadImageToFile(imgUrl, stagingDir)
                    try {
                        val blob = uploadFileToBlossom(tmpFile)
                        uploadedMedia += UploadedBridgeMedia(blob.url, blob.sha256, blob.mime, blob.sizeBytes)
                    } finally {
                        tmpFile.delete()
                    }
                }.onFailure { TLog.w(it, "bridge: comment image upload failed") }
            }
            for (video in comment.videos) {
                runCatching {
                    uploadBridgeVideoToBlossom(
                        video = video,
                        stagingDir = stagingDir,
                        httpClient = relayPublisher.buildClient(state.security.torRequired, state.security.customTorHost, state.security.customTorPort),
                        proxyUrl = runCatching { activeProxyUrlForDownloader(state) }.getOrNull(),
                    )
                }.onSuccess { media -> uploadedMedia += media }
                    .onFailure { TLog.w(it, "bridge: comment video upload failed") }
            }
        }

        val unsigned = FacebookBridgeNoteBuilder.buildPinnedCommentReply(
            pubkey = bridge.nostrPubkeyHex,
            parentEventId = parentEventId,
            parentCreatedAtSec = parentCreatedAtSec,
            comment = comment,
            uploadedMedia = uploadedMedia,
            timestampMode = bridge.timestampModeEnum,
            nowSec = System.currentTimeMillis() / 1000L,
            platformId = bridge.platformId,
            parentPermalinkUrl = parentPermalinkUrl,
        )
        if (unsigned.content.isBlank()) {
            error("Pinned comment had no publishable content")
        }
        val signed = signer.signEvent(unsigned).getOrThrow()
        val report = publishEvent(signed, state)
        if (!report.succeeded) {
            error("No Nostr relay accepted the pinned comment reply")
        }
        return signed.id to uploadedMedia.size
    }

    private suspend fun publishEvent(event: Event, state: DesktopAppStateData): DesktopPublishReport {
        publishOverride?.let { return it(event, state.relays) }
        return relayPublisher.publish(
            event = event,
            relayUrls = state.relays,
            torRequired = state.security.torRequired,
            customTorHost = state.security.customTorHost,
            customTorPort = state.security.customTorPort,
        )
    }

    override fun close() {
        scheduler.shutdown()
    }

    companion object {
        const val KIND_BLOSSOM_SERVERS = 10063
        /** Cap on per-sync permalink fetches for pinned comments (each is an HTTP request). */
        const val MAX_PERMALINK_FETCHES_PER_SYNC = 6
        private val HASHTAG_REGEX = Regex("""(?<![A-Za-z0-9_])#([A-Za-z0-9_]{1,64})""")
    }
}
