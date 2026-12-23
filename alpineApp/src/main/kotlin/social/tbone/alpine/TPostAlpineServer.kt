package social.tbone.alpine

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import social.tbone.bridge.BridgePlatform
import social.tbone.bridge.BridgeTimestampMode
import social.tbone.bridge.FacebookProfileData
import social.tbone.media.LinkedAudioFormat
import social.tbone.media.LinkedAudioQuality
import social.tbone.media.LinkedMediaDownloadRequest
import social.tbone.media.LinkedMediaInfo
import social.tbone.media.LinkedMediaType
import social.tbone.media.LinkedVideoFormat
import social.tbone.media.LinkedVideoQuality
import social.tbone.nostr.Event
import social.tbone.platform.desktop.DesktopAppStateData
import social.tbone.platform.desktop.DesktopBackgroundScheduler
import social.tbone.platform.desktop.DesktopOutboxPost
import social.tbone.platform.desktop.DesktopPublishReport
import social.tbone.platform.desktop.DesktopRelayPublisher
import social.tbone.platform.desktop.DesktopStoragePaths
import social.tbone.platform.desktop.DesktopTPostEngine
import social.tbone.platform.desktop.DesktopTorProxyProvider
import social.tbone.platform.desktop.DesktopVaultPassphrase
import java.io.File
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.Executors

class TPostAlpineServer(
    private val bindHost: String = "127.0.0.1",
    private val requestedPort: Int = 8742,
    val storagePaths: DesktopStoragePaths = DesktopStoragePaths(),
    private val appVersion: String = "0.8.19",
    val authToken: String = generateToken(),
    /**
     * Vault passphrase. Was the literal `"tpost-alpine-local"` until 0.8.2, which is
     * in the public repository — see [DesktopVaultPassphrase]. Defaults to
     * `TPOST_VAULT_PASSPHRASE` or a per-install 0600 key in `<dataDir>/vault.key`.
     */
    passphraseProvider: () -> CharArray = {
        DesktopVaultPassphrase.resolve(File(storagePaths.dataDir)).toCharArray()
    },
    publishOverride: (suspend (Event, List<String>) -> DesktopPublishReport)? = null,
    fetchBridgeOverride: (suspend (BridgePlatform, String) -> FacebookProfileData)? = null,
) : AutoCloseable {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /**
     * Largest body `/api/media/upload` will accept. Blossom servers enforce their
     * own limit anyway; this exists so an unbounded stream cannot fill the volume
     * that `vault.enc` and `state.json` live on.
     */
    private val MAX_UPLOAD_BYTES: Long = 2L * 1024L * 1024L * 1024L
    val engine: DesktopTPostEngine = DesktopTPostEngine(
        storagePaths = storagePaths,
        torProvider = DesktopTorProxyProvider(),
        scheduler = DesktopBackgroundScheduler(),
        relayPublisher = DesktopRelayPublisher(),
        passphraseProvider = passphraseProvider,
        publishOverride = publishOverride,
        fetchBridgeOverride = fetchBridgeOverride,
    )

    private var server: HttpServer? = null

    val boundPort: Int get() = server?.address?.port ?: requestedPort
    /**
     * URL to open the web UI with.
     *
     * The token sits in the **fragment**, which browsers never send to the server,
     * never put in `Referer`, and never write to an access log — unlike the
     * `?token=` query string this used to be.
     */
    val accessUrl: String get() = "http://$bindHost:$boundPort/#token=$authToken"

    @Serializable data class StatusPayload(val app: String, val version: String, val runtime: String, val dataDir: String, val torDetected: Boolean, val torEndpoint: String?, val state: DesktopAppStateData)
    @Serializable data class ApiResult(val ok: Boolean, val message: String = "", val eventId: String? = null, val pubkeyHex: String? = null, val npub: String? = null, val nsec: String? = null, val id: String? = null, val count: Int? = null, val backupBase64: String? = null, val url: String? = null, val mediaInfo: LinkedMediaInfo? = null)
    @Serializable data class LinkInput(val url: String, val name: String = "", val folderId: String? = null)
    @Serializable data class FolderCreateInput(val name: String)
    @Serializable data class FolderRenameInput(val id: String, val name: String)
    @Serializable data class BlobFolderInput(val sha256: String, val fromFolderId: String? = null, val targetFolderId: String? = null)
    @Serializable data class LinkedDownloadProbeInput(val url: String)
    @Serializable data class LinkedDownloadUploadInput(val url: String, val mediaType: String = "video", val videoFormat: String = "mp4", val audioFormat: String = "mp3", val videoQuality: String = "best", val audioQuality: String = "best", val server: String = "", val folderId: String? = null)
    @Serializable data class MirrorInput(val sha256: String, val targetServer: String)
    @Serializable data class DeleteBlobInput(val sha256: String, val removeFromServer: Boolean = false, val folderId: String? = null)
    @Serializable data class ServerInput(val server: String = "", val folderId: String? = null)
    @Serializable data class RelayInput(val url: String)
    @Serializable data class BridgeAddInput(val url: String, val includeSourceLink: Boolean = false, val pollIntervalMinutes: Int = 60, val timestampMode: String = "bridged")
    @Serializable data class BridgeToggleInput(val id: String, val enabled: Boolean)
    @Serializable data class BridgeTimestampInput(val id: String, val timestampMode: String)
    @Serializable data class IdInput(val id: String)
    @Serializable data class BridgeBackupExportInput(val id: String, val passphrase: String)
    @Serializable data class BridgeBackupImportInput(val backupBase64: String, val passphrase: String)
    @Serializable data class OutboxQueueInput(val content: String, val contentWarning: String = "", val attachmentPaths: List<String> = emptyList())
    @Serializable data class NoteComposeInput(val content: String, val mediaUrls: List<String> = emptyList(), val contentWarning: String = "", val extraHashtags: List<String> = emptyList(), val pollEnabled: Boolean = false, val pollOptions: List<String> = emptyList(), val pollMultiple: Boolean = false, val delayMinutes: Long = 60, val isDms: Boolean = false)
    @Serializable data class DmsArmInput(val enabled: Boolean, val intervalHours: Int = 72, val hidden: Boolean = false)
    @Serializable data class AccountGenInput(val label: String = "")
    @Serializable data class AccountImportInput(val key: String, val label: String = "")
    @Serializable data class PubkeyInput(val pubkeyHex: String)
    @Serializable data class TorInput(val torRequired: Boolean, val customTorHost: String = "127.0.0.1", val customTorPort: Int = 9050)
    @Serializable data class PinInput(val pin: String)
    @Serializable data class DecoyInput(val id: String? = null, val title: String, val body: String)

    fun start(startBackgroundLoops: Boolean = true): Int {
        if (startBackgroundLoops) engine.startBackgroundLoops()
        val http = HttpServer.create(InetSocketAddress(bindHost, requestedPort), 0)
        http.executor = Executors.newFixedThreadPool(4) { r -> Thread(r, "tpost-alpine-http").apply { isDaemon = true } }

        http.createContext("/") { ex ->
            if (!ex.requestMethod.equals("GET", ignoreCase = true)) { sendText(ex, 405, "text/plain", "Method Not Allowed"); return@createContext }
            if (!requireAuth(ex)) return@createContext
            sendText(ex, 200, "text/html; charset=utf-8", renderIndexHtml(appVersion))
        }
        http.createContext("/api/status") { ex ->
            if (!requireAuth(ex)) return@createContext
            val tor = engine.detectTor()
            sendJson(ex, 200, json.encodeToString(StatusPayload("T-Post Alpine", appVersion, "JVM ${System.getProperty("java.version")} (${System.getProperty("os.arch")})", storagePaths.dataDir, tor != null, tor?.let { "${it.protocol.name.lowercase()}://${it.host}:${it.port}" }, engine.snapshot())))
        }
        http.createContext("/api/media/folders/create") { ex -> handlePost(ex) { b -> val i = json.decodeFromString(FolderCreateInput.serializer(), b); val f = engine.createMediaFolder(i.name); ApiResult(true, "Created folder ${f.name}", id = f.id) } }
        http.createContext("/api/media/folders/rename") { ex -> handlePost(ex) { b -> val i = json.decodeFromString(FolderRenameInput.serializer(), b); val f = engine.renameMediaFolder(i.id, i.name); ApiResult(true, "Renamed folder to ${f.name}", id = f.id) } }
        http.createContext("/api/media/folders/delete") { ex -> handlePost(ex) { b -> val i = json.decodeFromString(IdInput.serializer(), b); engine.deleteMediaFolder(i.id); ApiResult(true, "Deleted folder (files kept at root)") } }
        http.createContext("/api/media/move") { ex -> handlePost(ex) { b -> val i = json.decodeFromString(BlobFolderInput.serializer(), b); engine.moveBlobToFolder(i.sha256, i.fromFolderId, i.targetFolderId); ApiResult(true, "Moved file") } }
        http.createContext("/api/media/copy") { ex -> handlePost(ex) { b -> val i = json.decodeFromString(BlobFolderInput.serializer(), b); val ok = engine.copyBlobToFolder(i.sha256, i.targetFolderId, i.fromFolderId); ApiResult(true, if (ok) "Copied file to folder" else "Already in folder") } }
        http.createContext("/api/media/link") { ex -> handlePost(ex) { b -> val i = json.decodeFromString(LinkInput.serializer(), b); val blob = engine.addBlossomLink(i.url, i.name.ifBlank { null }, i.folderId) ?: return@handlePost ApiResult(false, "Invalid Blossom URL"); ApiResult(true, "Added ${blob.filename}", id = blob.sha256) } }
        http.createContext("/api/media/upload") { ex ->
            if (!requireAuth(ex)) return@createContext
            if (!ex.requestMethod.equals("POST", ignoreCase = true)) { sendText(ex, 405, "text/plain", "Method Not Allowed"); return@createContext }
            val filename = (queryParam(ex, "filename") ?: "upload.bin").replace(Regex("[^A-Za-z0-9._-]"), "_")
            val server = queryParam(ex, "server")?.takeIf { it.isNotBlank() }
            val folderId = queryParam(ex, "folderId")?.takeIf { it.isNotBlank() }
            val uploadDir = File(storagePaths.cacheDir, "web-uploads").apply { mkdirs() }
            val tmpFile = File(uploadDir, "${System.currentTimeMillis()}-$filename")

            // Announce-then-enforce: a body with no Content-Length is refused
            // rather than streamed to disk until it fills the volume, which is
            // what "input.copyTo(it)" did until 0.8.2.
            val declaredLength = ex.requestHeaders.getFirst("Content-Length")?.toLongOrNull()
            if (declaredLength != null && declaredLength > MAX_UPLOAD_BYTES) {
                sendJson(ex, 413, json.encodeToString(ApiResult(false, "File is larger than ${MAX_UPLOAD_BYTES / (1024 * 1024)} MB")))
                return@createContext
            }
            if (uploadDir.usableSpace < MAX_UPLOAD_BYTES.coerceAtMost(declaredLength ?: MAX_UPLOAD_BYTES)) {
                sendJson(ex, 507, json.encodeToString(ApiResult(false, "Not enough free disk space for this upload")))
                return@createContext
            }

            val result = try {
                var written = 0L
                ex.requestBody.use { input ->
                    tmpFile.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            written += read
                            if (written > MAX_UPLOAD_BYTES) {
                                throw IllegalStateException("File is larger than ${MAX_UPLOAD_BYTES / (1024 * 1024)} MB")
                            }
                            out.write(buf, 0, read)
                        }
                    }
                }
                if (written == 0L) throw IllegalStateException("Empty upload")
                val blob = runBlocking { engine.uploadFileToBlossom(tmpFile, server, folderId) }
                ApiResult(true, "Uploaded ${blob.filename} to ${blob.server}", id = blob.sha256)
            } catch (e: Exception) {
                ApiResult(false, e.message ?: "Upload failed")
            } finally {
                tmpFile.delete()
            }
            sendJson(ex, if (result.ok) 200 else 400, json.encodeToString(result))
        }
        http.createContext("/api/media/mirror") { ex -> handlePost(ex) { b -> val i = json.decodeFromString(MirrorInput.serializer(), b); val u = runBlocking { engine.mirrorBlob(i.sha256, i.targetServer) }; ApiResult(true, "Mirrored (${u.mirrors.size})", id = u.sha256) } }
        http.createContext("/api/media/delete") { ex -> handlePost(ex) { b -> val i = json.decodeFromString(DeleteBlobInput.serializer(), b); val ok = runBlocking { engine.deleteBlob(i.sha256, i.removeFromServer, i.folderId) }; ApiResult(true, if (i.removeFromServer && ok) "Deleted locally and on server" else "Removed from library") } }
        http.createContext("/api/media/sync") { ex -> handlePost(ex) { b -> val i = runCatching { json.decodeFromString(ServerInput.serializer(), b) }.getOrDefault(ServerInput()); val c = runBlocking { engine.syncBlossomList(i.server.ifBlank { null }, i.folderId) }; ApiResult(true, "Synced $c new blob(s)", count = c) } }
        http.createContext("/api/media/download/probe") { ex -> handlePost(ex) { b -> val i = json.decodeFromString(LinkedDownloadProbeInput.serializer(), b); val info = runBlocking { engine.probeLinkedMedia(i.url) }; ApiResult(true, "${info.title} (${info.providerName})", mediaInfo = info) } }
        http.createContext("/api/media/download/upload") { ex ->
            handlePost(ex) { b ->
                val i = json.decodeFromString(LinkedDownloadUploadInput.serializer(), b)
                val req = LinkedMediaDownloadRequest(
                    url = i.url,
                    mediaType = LinkedMediaType.fromId(i.mediaType),
                    videoFormat = LinkedVideoFormat.fromId(i.videoFormat),
                    audioFormat = LinkedAudioFormat.fromId(i.audioFormat),
                    videoQuality = LinkedVideoQuality.fromId(i.videoQuality),
                    audioQuality = LinkedAudioQuality.fromId(i.audioQuality),
                    targetBlossomServer = i.server.ifBlank { null },
                )
                val blob = runBlocking { engine.downloadLinkedMediaAndUpload(req, folderId = i.folderId) }
                ApiResult(true, "Downloaded & uploaded ${blob.filename} → ${blob.server}", id = blob.sha256, url = blob.url)
            }
        }

        http.createContext("/api/bridges/add") { ex -> handlePost(ex) { b -> val i = json.decodeFromString(BridgeAddInput.serializer(), b); val br = engine.addBridge(i.url, includeSourceLink = i.includeSourceLink, pollIntervalMinutes = i.pollIntervalMinutes, timestampMode = BridgeTimestampMode.fromId(i.timestampMode)); ApiResult(true, "Added ${br.platform.displayName} bridge: ${br.handle}", id = br.id, pubkeyHex = br.nostrPubkeyHex) } }
        http.createContext("/api/bridges/sync") { ex -> handlePost(ex) { b -> val i = json.decodeFromString(IdInput.serializer(), b); val r = runBlocking { engine.syncBridgeNow(i.id) }; val err = r.error; if (err != null) ApiResult(false, err) else ApiResult(true, "Published ${r.publishedPosts}, skipped ${r.skippedAlreadySynced}", count = r.publishedPosts) } }
        http.createContext("/api/bridges/toggle") { ex -> handlePost(ex) { b -> val i = json.decodeFromString(BridgeToggleInput.serializer(), b); engine.toggleBridge(i.id, i.enabled); ApiResult(true, if (i.enabled) "Bridge enabled" else "Bridge paused") } }
        http.createContext("/api/bridges/timestamp") { ex -> handlePost(ex) { b -> val i = json.decodeFromString(BridgeTimestampInput.serializer(), b); val mode = BridgeTimestampMode.fromId(i.timestampMode); engine.setBridgeTimestampMode(i.id, mode); ApiResult(true, "Timestamp mode: ${mode.shortLabel}") } }
        http.createContext("/api/bridges/remove") { ex -> handlePost(ex) { b -> val i = json.decodeFromString(IdInput.serializer(), b); engine.removeBridge(i.id); ApiResult(true, "Bridge removed") } }
        http.createContext("/api/bridges/backup/export") { ex -> handlePost(ex) { b -> val i = json.decodeFromString(BridgeBackupExportInput.serializer(), b); ApiResult(true, "Backup created", backupBase64 = Base64.getEncoder().encodeToString(engine.exportBridgeBackup(i.id, i.passphrase))) } }
        http.createContext("/api/bridges/backup/import") { ex -> handlePost(ex) { b -> val i = json.decodeFromString(BridgeBackupImportInput.serializer(), b); val br = engine.importBridgeBackup(Base64.getDecoder().decode(i.backupBase64), i.passphrase); ApiResult(true, "Restored ${br.platform.displayName} bridge (${br.syncedPostCount} posts)", id = br.id) } }

        http.createContext("/api/outbox/queue") { ex -> handlePost(ex) { b -> val i = json.decodeFromString(OutboxQueueInput.serializer(), b); val p = engine.queueOutboxPost(i.content, i.contentWarning, i.attachmentPaths); ApiResult(true, "Queued in Outbox", id = p.id) } }
        http.createContext("/api/outbox/send") { ex -> handlePost(ex) { b -> val i = json.decodeFromString(IdInput.serializer(), b); val p = runBlocking { engine.sendOutboxPostNow(i.id) }; ApiResult(p.status == DesktopOutboxPost.STATUS_SENT, if (p.status == DesktopOutboxPost.STATUS_SENT) "Sent" else (p.lastError ?: p.status), eventId = p.publishedEventId, id = p.id) } }
        http.createContext("/api/outbox/delete") { ex -> handlePost(ex) { b -> engine.deleteOutboxPost(json.decodeFromString(IdInput.serializer(), b).id); ApiResult(true, "Deleted outbox post") } }

        http.createContext("/api/notes/compose") { ex -> handlePost(ex) { b -> val i = json.decodeFromString(NoteComposeInput.serializer(), b); val rec = engine.composeScheduledNote(i.content, i.mediaUrls, i.contentWarning, i.extraHashtags, i.pollEnabled, i.pollOptions, i.pollMultiple, System.currentTimeMillis() / 1000L + i.delayMinutes.coerceAtLeast(1) * 60L, i.isDms); ApiResult(true, if (i.isDms) "Queued DMS note" else "Scheduled note queued", id = rec.id) } }
        http.createContext("/api/notes/publish") { ex -> handlePost(ex) { b -> val i = json.decodeFromString(IdInput.serializer(), b); val rep = runBlocking { engine.publishScheduledNoteNow(i.id) }; ApiResult(rep.succeeded, "Accepted by ${rep.acceptedRelays.size} relay(s)", eventId = rep.eventId) } }
        http.createContext("/api/notes/cancel") { ex -> handlePost(ex) { b -> engine.cancelScheduledNote(json.decodeFromString(IdInput.serializer(), b).id); ApiResult(true, "Cancelled note") } }
        http.createContext("/api/notes/delete") { ex -> handlePost(ex) { b -> engine.deleteScheduledNote(json.decodeFromString(IdInput.serializer(), b).id); ApiResult(true, "Deleted note") } }
        http.createContext("/api/dms/arm") { ex -> handlePost(ex) { b -> val i = json.decodeFromString(DmsArmInput.serializer(), b); val c = engine.armDeadManSwitch(i.enabled, i.intervalHours, i.hidden); ApiResult(true, if (c.enabled) "Dead Man's Switch armed (${c.intervalHours}h)" else "Disarmed") } }
        http.createContext("/api/dms/checkin") { ex -> handlePost(ex) { _ -> engine.checkInDeadManSwitch(); ApiResult(true, "Dead Man's Switch timer reset") } }

        http.createContext("/api/keys/generate") { ex -> handlePost(ex) { b -> val i = runCatching { json.decodeFromString(AccountGenInput.serializer(), b) }.getOrDefault(AccountGenInput()); val a = engine.generateAccount(i.label); ApiResult(true, "Generated ${a.label}", pubkeyHex = a.pubkeyHex, npub = a.npub) } }
        http.createContext("/api/keys/import") { ex -> handlePost(ex) { b -> val i = json.decodeFromString(AccountImportInput.serializer(), b); val a = engine.importPrivateKey(i.key, i.label); ApiResult(true, "Imported ${a.label}", pubkeyHex = a.pubkeyHex, npub = a.npub) } }
        http.createContext("/api/keys/export") { ex -> handlePost(ex) { b -> val i = json.decodeFromString(PubkeyInput.serializer(), b); ApiResult(true, "Exported nsec", pubkeyHex = i.pubkeyHex, nsec = engine.exportNsec(i.pubkeyHex)) } }
        http.createContext("/api/keys/select") { ex -> handlePost(ex) { b -> engine.setActiveAccount(json.decodeFromString(PubkeyInput.serializer(), b).pubkeyHex); ApiResult(true, "Switched active account") } }
        http.createContext("/api/keys/remove") { ex -> handlePost(ex) { b -> engine.removeAccount(json.decodeFromString(PubkeyInput.serializer(), b).pubkeyHex); ApiResult(true, "Removed account") } }
        http.createContext("/api/keys/selfcheck") { ex -> handlePost(ex) { b -> val i = runCatching { json.decodeFromString(PubkeyInput.serializer(), b) }.getOrNull(); val id = runBlocking { if (i != null && i.pubkeyHex.isNotBlank()) engine.runSchnorrSelfCheck(i.pubkeyHex) else engine.runSchnorrSelfCheck() }.getOrThrow(); ApiResult(true, "BIP-340 Schnorr self-check passed", eventId = id) } }
        http.createContext("/api/settings/relays/add") { ex -> handlePost(ex) { b -> engine.addRelay(json.decodeFromString(RelayInput.serializer(), b).url); ApiResult(true, "Added relay") } }
        http.createContext("/api/settings/relays/remove") { ex -> handlePost(ex) { b -> engine.removeRelay(json.decodeFromString(RelayInput.serializer(), b).url); ApiResult(true, "Removed relay") } }
        http.createContext("/api/settings/relays/reset") { ex -> handlePost(ex) { _ -> engine.resetRelays(); ApiResult(true, "Reset relays") } }
        http.createContext("/api/settings/blossom/add") { ex -> handlePost(ex) { b -> engine.addBlossomServer(json.decodeFromString(ServerInput.serializer(), b).server); ApiResult(true, "Added Blossom server") } }
        http.createContext("/api/settings/blossom/default") { ex -> handlePost(ex) { b -> engine.setDefaultBlossomServer(json.decodeFromString(ServerInput.serializer(), b).server); ApiResult(true, "Updated default Blossom server") } }
        http.createContext("/api/settings/blossom/remove") { ex -> handlePost(ex) { b -> engine.removeBlossomServer(json.decodeFromString(ServerInput.serializer(), b).server); ApiResult(true, "Removed Blossom server") } }
        http.createContext("/api/settings/blossom/publish-list") { ex -> handlePost(ex) { _ -> val rep = runBlocking { engine.publishBlossomServerList() }; ApiResult(rep.succeeded, "BUD-03 kind 10063 accepted by ${rep.acceptedRelays.size} relay(s)", eventId = rep.eventId) } }
        http.createContext("/api/settings/tor") { ex -> handlePost(ex) { b -> val i = json.decodeFromString(TorInput.serializer(), b); engine.setTorConfig(i.torRequired, i.customTorHost, i.customTorPort); ApiResult(true, if (i.torRequired) "Tor kill-switch enabled" else "Tor optional") } }
        http.createContext("/api/security/pin/set") { ex -> handlePost(ex) { b -> engine.setPin(json.decodeFromString(PinInput.serializer(), b).pin); ApiResult(true, "PBKDF2 PIN Lock set") } }
        http.createContext("/api/security/pin/verify") { ex -> handlePost(ex) { b -> val ok = engine.verifyPin(json.decodeFromString(PinInput.serializer(), b).pin); ApiResult(ok, if (ok) "PIN verified" else "Invalid PIN") } }
        http.createContext("/api/security/pin/clear") { ex -> handlePost(ex) { _ -> engine.clearPin(); ApiResult(true, "PIN cleared") } }
        http.createContext("/api/security/decoy/save") { ex -> handlePost(ex) { b -> val i = json.decodeFromString(DecoyInput.serializer(), b); ApiResult(true, "Saved decoy note", id = engine.upsertDecoyNote(i.id, i.title, i.body).id) } }
        http.createContext("/api/security/decoy/delete") { ex -> handlePost(ex) { b -> engine.deleteDecoyNote(json.decodeFromString(IdInput.serializer(), b).id); ApiResult(true, "Deleted decoy note") } }
        http.createContext("/api/security/duress-wipe") { ex -> handlePost(ex) { _ -> engine.duressWipeAll(); ApiResult(true, "Duress Wipe complete") } }

        http.start()
        server = http
        return http.address.port
    }

    override fun close() {
        server?.stop(0)
        server = null
        engine.close()
    }

    private fun handlePost(ex: HttpExchange, block: (String) -> ApiResult) {
        if (!requireAuth(ex)) return
        if (!ex.requestMethod.equals("POST", ignoreCase = true)) { sendText(ex, 405, "text/plain", "Method Not Allowed"); return }
        val body = ex.requestBody.bufferedReader(Charsets.UTF_8).readText()
        val result = try { block(body) } catch (e: Exception) { ApiResult(false, e.message ?: e.javaClass.simpleName) }
        sendJson(ex, if (result.ok) 200 else 400, json.encodeToString(result))
    }

    /**
     * Bearer-only, constant-time authorisation.
     *
     * The query-string path was removed in 0.8.2: a `?token=` lands in browser
     * history and `Referer` headers, and `String ==` short-circuits on the first
     * mismatching character. This is the only gate in front of the `/api/keys…` endpoints and
     * `/api/security/duress-wipe`, so it is worth doing properly.
     */
    private fun requireAuth(ex: HttpExchange): Boolean {
        val header = ex.requestHeaders.getFirst("Authorization").orEmpty()
        val bearer = if (header.startsWith("Bearer ", ignoreCase = true)) header.substring(7).trim() else ""
        if (bearer.isNotEmpty() && tokensMatch(bearer, authToken)) return true
        sendText(ex, 401, "text/plain; charset=utf-8", "Unauthorized")
        return false
    }

    /** Constant-time token comparison. */
    private fun tokensMatch(candidate: String, expected: String): Boolean =
        java.security.MessageDigest.isEqual(
            candidate.toByteArray(Charsets.UTF_8),
            expected.toByteArray(Charsets.UTF_8),
        )

    private fun queryParam(ex: HttpExchange, key: String): String? =
        ex.requestURI.rawQuery.orEmpty().split("&").mapNotNull { kv ->
            val idx = kv.indexOf('=')
            if (idx <= 0) null else kv.substring(0, idx) to java.net.URLDecoder.decode(kv.substring(idx + 1), "UTF-8")
        }.firstOrNull { it.first == key }?.second

    private fun sendJson(ex: HttpExchange, status: Int, payload: String) = sendText(ex, status, "application/json; charset=utf-8", payload)

    private fun sendText(ex: HttpExchange, status: Int, contentType: String, payload: String) {
        val bytes = payload.toByteArray(Charsets.UTF_8)
        ex.responseHeaders.set("Content-Type", contentType)
        ex.responseHeaders.set("Cache-Control", "no-store")
        ex.responseHeaders.set("X-Content-Type-Options", "nosniff")
        ex.sendResponseHeaders(status, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun renderIndexHtml(version: String): String = """
        <!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
        <title>T-Post Alpine v$version</title>
        <style>:root{--bg:#0a0a0a;--card:#0f0f0e;--border:#2a2826;--fg:#e8e6df;--mute:#9a968d;--accent:#7fde6b;--danger:#d96a5a}*{box-sizing:border-box}body{margin:0;font-family:ui-monospace,SFMono-Regular,Menlo,monospace;background:var(--bg);color:var(--fg)}header{background:var(--card);border-bottom:1px solid var(--border);padding:14px 20px;display:flex;justify-content:space-between;align-items:center}nav{display:flex;background:var(--card);border-bottom:1px solid var(--border);padding:0 16px;gap:8px}nav button{background:none;border:none;border-bottom:2px solid transparent;color:var(--mute);padding:12px 16px;cursor:pointer;font:inherit;font-weight:700}nav button.active{color:var(--accent);border-bottom-color:var(--accent)}main{max-width:980px;margin:0 auto;padding:20px 20px 64px}.card{background:var(--card);border:1px solid var(--border);border-radius:6px;padding:14px;margin-bottom:14px}h2{font-size:13px;color:var(--accent);margin:0 0 10px}.row{display:flex;gap:8px;flex-wrap:wrap;align-items:center;margin-bottom:8px}input,textarea{background:#0b0c0f;color:var(--fg);border:1px solid var(--border);border-radius:4px;padding:8px;font:inherit;font-size:12px}.grow{flex:1;min-width:220px;width:100%}button.btn{background:var(--accent);color:#0a0a0a;border:none;border-radius:4px;padding:8px 12px;cursor:pointer;font:inherit;font-size:12px;font-weight:700}button.ghost{background:none;color:var(--fg);border:1px solid var(--border);border-radius:4px;padding:6px 10px;cursor:pointer;font:inherit;font-size:11px}.mute{color:var(--mute);font-size:11px}.item{border:1px solid var(--border);border-radius:4px;padding:10px;margin-top:8px;background:#101210}.folder{border:1px solid #3a3733;border-radius:4px;padding:10px;margin-top:8px;background:#141412;display:flex;justify-content:space-between;align-items:center;cursor:pointer}.hidden{display:none}#banner{position:fixed;bottom:0;left:0;right:0;background:var(--card);border-top:1px solid var(--border);padding:8px 20px;font-size:12px;color:var(--mute)}</style>
        </head><body>
        <header><div><strong>T-POST ALPINE</strong> <span class="mute">v$version · pure-musl JVM</span></div><div id="torBadge" class="mute">probing…</div></header>
        <nav><button id="tab-media" class="active" onclick="showTab('media')">MEDIA</button><button id="tab-tools" onclick="showTab('tools')">TOOLS</button><button id="tab-settings" onclick="showTab('settings')">SETTINGS</button></nav>
        <main>
        <section id="sec-media"><div class="card"><h2>UPLOAD FILE TO BLOSSOM &amp; SYNC /LIST</h2><div class="row"><input id="filePick" type="file"><button class="btn" onclick="uploadPicked()">Upload File</button><button class="ghost" onclick="post('/api/media/sync',{folderId:curFolder})">Sync /list</button></div><div class="row"><input id="blossomUrl" class="grow" placeholder="https://blossom.primal.net/<64-hex>.jpg"><input id="blossomName" placeholder="Optional filename"><button class="btn" onclick="post('/api/media/link',{url:v('blossomUrl'),name:v('blossomName'),folderId:curFolder})">Add Link</button></div></div><div class="card"><h2>DOWNLOAD LINKED MEDIA → BLOSSOM (1,750+ SITES)</h2><div class="row"><input id="dlUrl" class="grow" placeholder="YouTube, X, TikTok, Instagram, Reddit, SoundCloud, Vimeo…"><button class="ghost" onclick="probeDl()">Fetch Info</button></div><div id="dlPreview" class="mute" style="margin-bottom:8px"></div><div class="row"><select id="dlType" onchange="syncDlOpts()" style="background:#0b0c0f;color:var(--fg);border:1px solid var(--border);padding:7px;font:inherit"><option value="video">Video</option><option value="audio">Audio</option></select><select id="dlFmt" style="background:#0b0c0f;color:var(--fg);border:1px solid var(--border);padding:7px;font:inherit"><option value="mp4">MP4</option><option value="webm">WebM</option><option value="original">Original</option></select><select id="dlQual" style="background:#0b0c0f;color:var(--fg);border:1px solid var(--border);padding:7px;font:inherit"><option value="best">Best (720p max)</option><option value="720p">720p</option><option value="480p">480p</option><option value="360p">360p</option></select><button class="btn" onclick="downloadAndUpload()">Download &amp; Upload to Blossom</button></div></div><div class="card"><div class="row" style="justify-content:space-between"><h2 id="mediaHeading" style="margin:0">MEDIA EXPLORER</h2><div id="folderCreateRow" class="row" style="margin:0"><input id="folderName" placeholder="New folder name"><button class="btn" onclick="post('/api/media/folders/create',{name:v('folderName')})">Create Folder</button></div></div><div id="folderBar" class="row"></div><div id="folderList"></div><div id="mediaList"></div></div></section>
        <section id="sec-tools" class="hidden"><div class="card"><h2>OUTBOX (QUEUE &amp; AUTO-SEND)</h2><textarea id="outboxText" class="grow" rows="2" placeholder="Queue post for when connected…"></textarea><div class="row" style="margin-top:8px"><input id="outboxCw" class="grow" placeholder="Content warning (optional)"><button class="btn" onclick="post('/api/outbox/queue',{content:v('outboxText'),contentWarning:v('outboxCw')})">Queue Post</button></div><div id="outboxList"></div></div><div class="card"><h2>SOCIAL BRIDGES</h2><div class="row"><input id="bridgeUrl" class="grow" placeholder="Facebook / Bluesky / Substack / MySpace / Telegram / Harbor (server|64-hex)"><input id="bridgeMin" value="60" style="width:76px"><button class="btn" onclick="post('/api/bridges/add',{url:v('bridgeUrl'),pollIntervalMinutes:Number(v('bridgeMin')||60)})">Add Bridge</button></div><div id="bridgeList"></div></div><div class="card"><h2>SCHEDULED NOTES &amp; DMS</h2><textarea id="noteText" class="grow" rows="3" placeholder="Note text…"></textarea><div class="row" style="margin-top:8px"><input id="noteMedia" class="grow" placeholder="Blossom media URL"><input id="noteCw" placeholder="Content warning"><input id="noteDelay" value="60" style="width:90px"><label class="mute"><input id="noteIsDms" type="checkbox"> DMS</label><button class="btn" onclick="composeNote()">Queue</button></div><div id="noteList"></div></div><div class="card"><h2>DEAD MAN'S SWITCH</h2><div id="dmsInfo" class="mute"></div><div class="row" style="margin-top:8px"><input id="dmsHours" value="72" style="width:84px"><button class="btn" onclick="post('/api/dms/arm',{enabled:true,intervalHours:Number(v('dmsHours')||72),hidden:false})">Arm</button><button class="ghost" onclick="post('/api/dms/arm',{enabled:false,intervalHours:Number(v('dmsHours')||72),hidden:false})">Disarm</button><button class="ghost" onclick="post('/api/dms/checkin',{})">Check In</button></div></div></section>
        <section id="sec-settings" class="hidden"><div class="card"><h2>ACCOUNTS &amp; KEY VAULT</h2><div class="row"><input id="acctLabel" placeholder="Label"><button class="btn" onclick="post('/api/keys/generate',{label:v('acctLabel')})">Generate</button><button class="ghost" onclick="post('/api/keys/selfcheck',{})">Schnorr Check</button></div><div class="row"><input id="importKey" class="grow" placeholder="Import nsec1… or 64-hex"><button class="ghost" onclick="post('/api/keys/import',{key:v('importKey'),label:v('acctLabel')})">Import</button></div><div id="acctList"></div></div><div class="card"><h2>RELAYS &amp; BLOSSOM</h2><div class="row"><input id="relayUrl" class="grow" placeholder="wss://relay.damus.io"><button class="btn" onclick="post('/api/settings/relays/add',{url:v('relayUrl')})">Add Relay</button><button class="ghost" onclick="post('/api/settings/relays/reset',{})">Reset</button></div><div id="relayList"></div><div class="row" style="margin-top:10px"><input id="blossomSrv" class="grow" placeholder="https://blossom.primal.net"><button class="btn" onclick="post('/api/settings/blossom/add',{server:v('blossomSrv')})">Add Server</button><button class="ghost" onclick="post('/api/settings/blossom/publish-list',{})">Publish BUD-03</button></div><div id="blossomSrvList"></div></div><div class="card"><h2>TOR, PIN &amp; DURESS</h2><div class="row"><label><input id="torReq" type="checkbox"> Require Tor</label><input id="torPort" value="9050" style="width:84px"><button class="btn" onclick="post('/api/settings/tor',{torRequired:document.getElementById('torReq').checked,customTorHost:'127.0.0.1',customTorPort:Number(v('torPort')||9050)})">Save Tor</button></div><div class="row"><input id="pinVal" placeholder="PIN (4+ chars)"><button class="ghost" onclick="post('/api/security/pin/set',{pin:v('pinVal')})">Set PIN</button><button class="ghost" onclick="post('/api/security/pin/clear',{})">Clear PIN</button><button class="ghost" style="color:var(--danger)" onclick="if(confirm('Wipe all?')) post('/api/security/duress-wipe',{})">DURESS WIPE</button></div></div></section>
        </main><div id="banner">Ready</div>
        <script>const TOKEN=decodeURIComponent((location.hash.split('token=')[1]||'')),H={"Authorization":"Bearer "+TOKEN,"Content-Type":"application/json"},v=id=>document.getElementById(id).value;let curFolder=null;function openFolder(id){curFolder=id;refresh()}function showTab(n){['media','tools','settings'].forEach(t=>{document.getElementById('sec-'+t).classList.toggle('hidden',t!==n);document.getElementById('tab-'+t).classList.toggle('active',t===n)})}async function post(u,b){const r=await fetch(u,{method:'POST',headers:H,body:JSON.stringify(b)});const j=await r.json();document.getElementById('banner').textContent=(j.ok?'OK: ':'ERR: ')+j.message;await refresh()}async function uploadPicked(){const f=document.getElementById('filePick').files[0];if(!f)return;const q='filename='+encodeURIComponent(f.name)+(curFolder?'&folderId='+encodeURIComponent(curFolder):'');const r=await fetch('/api/media/upload?'+q,{method:'POST',headers:{'Authorization':'Bearer '+TOKEN},body:await f.arrayBuffer()});const j=await r.json();document.getElementById('banner').textContent=(j.ok?'OK: ':'ERR: ')+j.message;await refresh()}async function composeNote(){const m=v('noteMedia').trim();await post('/api/notes/compose',{content:v('noteText'),mediaUrls:m?[m]:[],contentWarning:v('noteCw'),delayMinutes:Number(v('noteDelay')||60),isDms:document.getElementById('noteIsDms').checked})}function syncDlOpts(){const isA=v('dlType')==='audio';document.getElementById('dlFmt').innerHTML=isA?'<option value="mp3">MP3</option><option value="m4a">M4A</option><option value="opus">Opus</option><option value="original">Original</option>':'<option value="mp4">MP4</option><option value="webm">WebM</option><option value="original">Original</option>';document.getElementById('dlQual').innerHTML=isA?'<option value="best">Best</option><option value="320k">320 kbps</option><option value="192k">192 kbps</option><option value="128k">128 kbps</option><option value="96k">96 kbps</option>':'<option value="best">Best (720p max)</option><option value="720p">720p</option><option value="480p">480p</option><option value="360p">360p</option>'}async function probeDl(){document.getElementById('dlPreview').textContent='Fetching info…';const r=await fetch('/api/media/download/probe',{method:'POST',headers:H,body:JSON.stringify({url:v('dlUrl')})});const j=await r.json();document.getElementById('dlPreview').textContent=j.ok&&j.mediaInfo?(j.mediaInfo.title+' ['+j.mediaInfo.providerName+']'):('ERR: '+j.message)}async function downloadAndUpload(){document.getElementById('banner').textContent='Downloading & uploading to Blossom…';const isA=v('dlType')==='audio';await post('/api/media/download/upload',{url:v('dlUrl'),mediaType:v('dlType'),videoFormat:isA?'mp4':v('dlFmt'),audioFormat:isA?v('dlFmt'):'mp3',videoQuality:isA?'best':v('dlQual'),audioQuality:isA?v('dlQual'):'best',folderId:curFolder})}async function refresh(){const d=await(await fetch('/api/status',{headers:H})).json(),s=d.state;document.getElementById('torBadge').textContent=d.torDetected?('TOR OK: '+d.torEndpoint):(s.security.torRequired?'TOR KILL-SWITCH':'TOR: off');document.getElementById('torReq').checked=!!s.security.torRequired;const folders=s.mediaFolders||[];const openF=folders.find(f=>f.id===curFolder)||null;if(curFolder&&!openF)curFolder=null;document.getElementById('mediaHeading').textContent=openF?('FOLDER: '+openF.name):'MEDIA EXPLORER';document.getElementById('folderBar').innerHTML=openF?'<button class="ghost" onclick="openFolder(null)">← Back to Media</button>':'';document.getElementById('folderList').innerHTML=openF?'':folders.map(f=>'<div class="folder" onclick="openFolder(\''+f.id+'\')"><div><strong>📁 '+f.name+'</strong> <span class="mute">('+(s.mediaBlobs.filter(b=>b.folderId===f.id).length)+' files)</span></div><button class="ghost" onclick="event.stopPropagation();post(\'/api/media/folders/delete\',{id:\''+f.id+'\'})">Delete</button></div>').join('');const visBlobs=s.mediaBlobs.filter(b=>(b.folderId||null)===curFolder);document.getElementById('mediaList').innerHTML=visBlobs.map(b=>'<div class="item"><strong>'+b.filename+'</strong> ['+b.source+']<div class="mute">'+b.url+'</div></div>').join('')||'<div class="mute">Empty</div>';document.getElementById('outboxList').innerHTML=(s.outboxPosts||[]).map(p=>'<div class="item"><strong>['+p.status+']</strong> '+p.content+' <button class="ghost" onclick="post(\'/api/outbox/send\',{id:\''+p.id+'\'})">Send</button></div>').join('')||'<div class="mute">Empty</div>';document.getElementById('bridgeList').innerHTML=s.bridges.map(b=>'<div class="item"><strong>'+b.platformId.toUpperCase()+' · '+b.displayName+'</strong> ['+(b.timestampMode||'bridged').toUpperCase()+']<div class="mute">'+(b.lastStatus||'idle')+'</div><button class="btn" onclick="post(\'/api/bridges/sync\',{id:\''+b.id+'\'})">Sync</button></div>').join('')||'<div class="mute">None</div>';document.getElementById('noteList').innerHTML=s.scheduledNotes.map(n=>'<div class="item"><strong>['+n.status+']</strong> '+n.content+'</div>').join('')||'<div class="mute">None</div>';document.getElementById('dmsInfo').textContent=s.deadManSwitch.enabled?('ARMED '+s.deadManSwitch.intervalHours+'h'):'DISARMED';document.getElementById('acctList').innerHTML=s.accounts.map(a=>'<div class="item">'+a.label+' · '+a.npub+'</div>').join('')||'<div class="mute">None</div>';document.getElementById('relayList').innerHTML='<div class="mute">'+s.relays.join(' · ')+'</div>';document.getElementById('blossomSrvList').innerHTML='<div class="mute">'+s.blossomServers.join(' · ')+'</div>'}if(!TOKEN){document.getElementById('banner').textContent='Open the URL printed by the server (it carries the access token after #).'}else{refresh()}</script>
        </body></html>
    """.trimIndent()

    companion object {
        private fun generateToken(): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(24).also { SecureRandom().nextBytes(it) })
    }
}
