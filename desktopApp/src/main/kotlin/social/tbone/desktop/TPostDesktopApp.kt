package social.tbone.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import social.tbone.bridge.BridgeTimestampMode
import social.tbone.bridge.FacebookBridgeBackupCrypto
import social.tbone.logging.TLog
import social.tbone.media.LinkedAudioFormat
import social.tbone.media.LinkedAudioQuality
import social.tbone.media.LinkedMediaDownloadRequest
import social.tbone.media.LinkedMediaDownloadStage
import social.tbone.media.LinkedMediaInfo
import social.tbone.media.LinkedMediaType
import social.tbone.media.LinkedVideoFormat
import social.tbone.media.LinkedVideoQuality
import social.tbone.nostr.Nip19
import social.tbone.platform.desktop.DesktopAppStateData
import social.tbone.platform.desktop.DesktopBlossomBlob
import social.tbone.platform.desktop.DesktopDownloaderAvailability
import social.tbone.platform.desktop.DesktopMediaFolder
import social.tbone.platform.desktop.DesktopOutboxPost
import social.tbone.platform.desktop.DesktopScheduledNoteRecord
import java.awt.FileDialog
import java.awt.Frame
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

// Bony palette aligned with Android T-Post (Theme.kt).
private val BgDark = Color(0xFF0A0A0A)
private val CardDark = Color(0xFF0F0F0E)
private val SurfaceAlt = Color(0xFF141412)
private val BorderDark = Color(0xFF2A2826)
private val BorderStrong = Color(0xFF3A3733)
private val AccentBony = Color(0xFF7FDE6B)
private val DangerCoral = Color(0xFFD96A5A)
private val WarnAmber = Color(0xFFE89A4A)
private val TextPrimary = Color(0xFFE8E6DF)
private val TextDim = Color(0xFF9A968D)
private val TextMute = Color(0xFF6B6862)

private val TPostDarkScheme = darkColorScheme(
    primary = AccentBony,
    background = BgDark,
    surface = CardDark,
    surfaceVariant = SurfaceAlt,
    outline = BorderDark,
    onPrimary = BgDark,
    onBackground = TextPrimary,
    onSurface = TextPrimary,
    onSurfaceVariant = TextDim,
    error = DangerCoral,
    onError = BgDark,
)

private val TimeFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
    .withZone(ZoneId.systemDefault())

private fun copyToClipboard(text: String) {
    runCatching {
        Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
    }
}

private fun pickLocalFile(title: String, saveMode: Boolean = false, defaultName: String? = null): File? {
    val dialog = FileDialog(null as Frame?, title, if (saveMode) FileDialog.SAVE else FileDialog.LOAD)
    if (defaultName != null) dialog.file = defaultName
    dialog.isVisible = true
    val dir = dialog.directory ?: return null
    val name = dialog.file ?: return null
    return File(dir, name)
}

/**
 * What the upload banner shows while a file is on its way to Blossom.
 *
 * The engine reports progress per upload attempt: when the first server fails
 * and the upload moves on, the byte count starts again from zero. The tracker
 * keeps what the user sees moving in one direction:
 *
 *  - [percent] never decreases. It holds at its highest value while a new
 *    attempt catches up, instead of dropping back.
 *  - [bytesSent] is everything actually sent so far across attempts, which is
 *    what the transfer speed is calculated from.
 */
internal class UploadProgressTracker {
    private var carriedBytes = 0L
    private var lastAttemptBytes = 0L

    var percent: Int = 0
        private set

    var bytesSent: Long = 0L
        private set

    /** Feeds one `(bytesSent, totalBytes)` report from the current attempt. */
    fun update(sent: Long, total: Long) {
        if (sent < lastAttemptBytes) {
            // A smaller count than before means a new attempt has begun.
            carriedBytes += lastAttemptBytes
            lastAttemptBytes = 0L
        }
        if (sent > lastAttemptBytes) lastAttemptBytes = sent
        bytesSent = carriedBytes + lastAttemptBytes
        val attemptPercent = if (total > 0L) (lastAttemptBytes * 100 / total).toInt() else 0
        if (attemptPercent > percent) percent = attemptPercent.coerceAtMost(100)
    }
}

/** Human-readable transfer rate, e.g. `812 KB/s` or `3.4 MB/s`. */
internal fun formatSpeed(bytesPerSecond: Double): String {
    val units = listOf("B/s", "KB/s", "MB/s", "GB/s", "TB/s")
    var value = bytesPerSecond
    var unit = 0
    while (value >= 1024.0 && unit < units.lastIndex) {
        value /= 1024.0
        unit++
    }
    return if (unit == 0) "%d %s".format(value.toLong(), units[unit])
    else "%.1f %s".format(value, units[unit])
}

@Composable
private fun DesktopFolderIcon(
    size: Dp = 28.dp,
    tint: Color = AccentBony,
) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val tabPath = Path().apply {
            moveTo(w * 0.10f, h * 0.24f)
            lineTo(w * 0.40f, h * 0.24f)
            lineTo(w * 0.49f, h * 0.34f)
            lineTo(w * 0.90f, h * 0.34f)
            lineTo(w * 0.90f, h * 0.80f)
            lineTo(w * 0.10f, h * 0.80f)
            close()
        }
        drawPath(tabPath, color = tint.copy(alpha = 0.18f))
        drawPath(tabPath, color = tint, style = Stroke(width = w * 0.065f))
        drawRoundRect(
            color = tint,
            topLeft = Offset(w * 0.10f, h * 0.34f),
            size = Size(w * 0.80f, h * 0.46f),
            cornerRadius = CornerRadius(w * 0.06f, w * 0.06f),
            style = Stroke(width = w * 0.065f),
        )
    }
}

@Composable
fun TPostDesktopApp(
    controller: DesktopAppController,
    appVersion: String,
) {
    val engine = controller.engine
    val scope = rememberCoroutineScope()

    var state by remember { mutableStateOf(controller.snapshot()) }
    var unlocked by remember { mutableStateOf(!state.security.pinEnabled) }
    var decoyMode by remember { mutableStateOf(false) }

    var selectedTab by remember { mutableIntStateOf(0) }
    var toolsSubTab by remember { mutableIntStateOf(0) }
    var currentFolderId by remember { mutableStateOf<String?>(null) }
    var torStatus by remember { mutableStateOf(engine.detectTor()) }
    var statusBanner by remember { mutableStateOf("Ready · persisted at ${controller.storagePaths.dataDir}") }

    fun refresh(msg: String? = null) {
        val snap = controller.snapshot()
        if (currentFolderId != null && snap.mediaFolders.none { it.id == currentFolderId }) {
            currentFolderId = null
        }
        state = snap
        if (msg != null) statusBanner = msg
    }

    MaterialTheme(colorScheme = TPostDarkScheme) {
        Surface(modifier = Modifier.fillMaxSize(), color = BgDark) {
            if (!unlocked && state.security.pinEnabled) {
                if (decoyMode) {
                    DecoyNotesView(
                        state = state,
                        onSave = { title, body -> engine.upsertDecoyNote(title = title, body = body); refresh() },
                        onDelete = { id -> engine.deleteDecoyNote(id); refresh() },
                        onBackToPin = { decoyMode = false },
                    )
                } else {
                    PinLockGate(
                        onVerify = { pin ->
                            if (engine.verifyPin(pin)) {
                                unlocked = true
                                engine.checkInDeadManSwitch()
                                refresh("Unlocked · Dead Man's Switch checked in")
                                true
                            } else false
                        },
                        onOpenDecoy = { decoyMode = true },
                    )
                }
                return@Surface
            }

            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier.fillMaxWidth().background(CardDark).padding(horizontal = 20.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column {
                        Text("T-POST DESKTOP", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 18.sp, color = TextPrimary)
                        val activeAcct = state.accounts.firstOrNull { it.pubkeyHex == state.activePubkeyHex }
                        Text("v$appVersion · ${activeAcct?.npub?.take(20)?.plus("…") ?: "no account"} · ${state.relays.size} relays", fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = TextMute)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        val torLabel = when {
                            torStatus != null -> "TOR: ${torStatus!!.host}:${torStatus!!.port}" + if (state.security.torRequired) " (LOCKED)" else ""
                            state.security.torRequired -> "TOR KILL-SWITCH ACTIVE (NO PROXY)"
                            else -> "TOR: off"
                        }
                        Text(torLabel, fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = when { torStatus != null -> AccentBony; state.security.torRequired -> DangerCoral; else -> TextMute })
                        if (state.security.pinEnabled) {
                            OutlinedButton(onClick = { unlocked = false }) { Text("Lock", fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
                        }
                    }
                }

                TabRow(selectedTabIndex = selectedTab, containerColor = CardDark, contentColor = AccentBony) {
                    listOf("MEDIA", "TOOLS", "SETTINGS").forEachIndexed { idx, title ->
                        Tab(selected = selectedTab == idx, onClick = { selectedTab = idx }, text = { Text(title, fontFamily = FontFamily.Monospace, fontSize = 13.sp) })
                    }
                }

                Column(modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp)) {
                    when (selectedTab) {
                        0 -> MediaTab(
                            state = state,
                            currentFolderId = currentFolderId,
                            downloaderTools = remember { engine.detectDownloaderTools() },
                            onSelectFolder = { fid -> currentFolderId = fid },
                            onCreateFolder = { name ->
                                runCatching { engine.createMediaFolder(name) }
                                    .onSuccess { f -> refresh("Created folder \"${f.name}\"") }
                                    .onFailure { err -> refresh(err.message ?: "Folder error") }
                            },
                            onRenameFolder = { fid, name ->
                                runCatching { engine.renameMediaFolder(fid, name) }
                                    .onSuccess { f -> refresh("Renamed folder to \"${f.name}\"") }
                                    .onFailure { err -> refresh(err.message ?: "Rename failed") }
                            },
                            onDeleteFolder = { fid ->
                                if (currentFolderId == fid) currentFolderId = null
                                engine.deleteMediaFolder(fid)
                                refresh("Deleted folder (files kept at root)")
                            },
                            onMoveBlobToFolder = { sha, fromFolder, targetFolder ->
                                runCatching { engine.moveBlobToFolder(sha, fromFolder, targetFolder) }
                                    .onSuccess { refresh("Moved file") }
                                    .onFailure { err -> refresh(err.message ?: "Move failed") }
                            },
                            onCopyBlobToFolder = { sha, fromFolder, targetFolder ->
                                runCatching { engine.copyBlobToFolder(sha, targetFolder, fromFolder) }
                                    .onSuccess { added -> refresh(if (added) "Copied file to folder" else "Already in that folder") }
                                    .onFailure { err -> refresh(err.message ?: "Copy failed") }
                            },
                            onProbeLinkedMedia = { url -> engine.probeLinkedMedia(url) },
                            onDownloadLinkedMedia = { req, onStage ->
                                statusBanner = "Downloading linked media…"
                                scope.launch {
                                    runCatching {
                                        engine.downloadLinkedMediaAndUpload(req, folderId = currentFolderId) { stage ->
                                            onStage(stage)
                                            when (stage) {
                                                is LinkedMediaDownloadStage.Downloading -> statusBanner = stage.detail
                                                is LinkedMediaDownloadStage.UploadingToBlossom -> statusBanner = "Uploading ${stage.filename} to Blossom…"
                                                else -> Unit
                                            }
                                        }
                                    }.onSuccess { blob ->
                                        copyToClipboard(blob.url)
                                        onStage(LinkedMediaDownloadStage.Done(blob.url, blob.filename, blob.server))
                                        refresh("Downloaded & uploaded ${blob.filename} → ${blob.server} (link copied)")
                                    }.onFailure { err ->
                                        onStage(LinkedMediaDownloadStage.Error(err.message ?: "Download failed"))
                                        refresh("Download error: ${err.message}")
                                    }
                                }
                            },
                            onUploadFile = { file, preferred, quality ->
                                TLog.i("ui: onUploadFile start file=%s (%d bytes) quality=%s", file.path, file.length(), quality.label)
                                statusBanner = "Preparing ${file.name}…"
                                scope.launch {
                                    val startedAtNanos = System.nanoTime()
                                    val progress = UploadProgressTracker()
                                    runCatching {
                                        engine.transcodeAndUploadFile(
                                            file = file,
                                            quality = quality,
                                            preferredServer = preferred,
                                            folderId = currentFolderId,
                                            onStage = { statusBanner = it },
                                            onProgress = { sent, total ->
                                                progress.update(sent, total)
                                                val elapsedSeconds = (System.nanoTime() - startedAtNanos) / 1_000_000_000.0
                                                val speed = if (elapsedSeconds > 0.0) progress.bytesSent / elapsedSeconds else 0.0
                                                statusBanner = "Uploading ${file.name} — ${progress.percent}% · ${formatSpeed(speed)}"
                                            },
                                        )
                                    }.onSuccess { blob ->
                                        TLog.i("ui: upload success %s", blob.url)
                                        refresh("Uploaded ${blob.filename} → ${blob.server}")
                                    }.onFailure { err ->
                                        TLog.w("ui: upload failed: %s", err.message)
                                        refresh("Upload failed: ${err.message}")
                                    }
                                }
                            },
                            onAddLink = { url, name ->
                                val added = engine.addBlossomLink(url, name.ifBlank { null }, folderId = currentFolderId)
                                if (added != null) refresh("Added Blossom link: ${added.filename}") else refresh("Invalid Blossom or media URL")
                            },
                            onSyncList = { server ->
                                statusBanner = "Syncing Blossom /list from $server…"
                                scope.launch {
                                    runCatching { engine.syncBlossomList(server, folderId = currentFolderId) }
                                        .onSuccess { n -> refresh("Synced $n new blob(s) from $server") }
                                        .onFailure { err -> refresh("Sync failed: ${err.message}") }
                                }
                            },
                            onMirror = { sha, target ->
                                statusBanner = "Mirroring ${sha.take(12)}… to $target…"
                                scope.launch {
                                    runCatching { engine.mirrorBlob(sha, target) }
                                        .onSuccess { refresh("Mirrored ${sha.take(12)}… to $target") }
                                        .onFailure { err -> refresh("Mirror failed: ${err.message}") }
                                }
                            },
                            onDelete = { sha, remote ->
                                scope.launch {
                                    runCatching { engine.deleteBlob(sha, removeFromServer = remote, folderId = currentFolderId) }
                                        .onSuccess { ok -> refresh(if (remote && ok) "Deleted locally and from server" else "Removed from library") }
                                        .onFailure { err -> refresh("Delete failed: ${err.message}") }
                                }
                            },
                            onCopyUrl = { url -> copyToClipboard(url); statusBanner = "Copied URL to clipboard" },
                        )

                        1 -> ToolsTab(
                            state = state,
                            subTab = toolsSubTab,
                            onSelectSubTab = { toolsSubTab = it },
                            onQueueOutbox = { content, cw, files ->
                                runCatching { engine.queueOutboxPost(content, cw, files) }
                                    .onSuccess { refresh("Queued post in Outbox") }
                                    .onFailure { err -> refresh("Outbox error: ${err.message}") }
                            },
                            onSendOutboxNow = { postId ->
                                statusBanner = "Sending outbox post $postId…"
                                scope.launch {
                                    runCatching { engine.sendOutboxPostNow(postId) }
                                        .onSuccess { post ->
                                            refresh(
                                                if (post.status == DesktopOutboxPost.STATUS_SENT) "Outbox post sent"
                                                else "Outbox error: ${post.lastError ?: post.status}",
                                            )
                                        }
                                        .onFailure { err -> refresh("Outbox error: ${err.message}") }
                                }
                            },
                            onDeleteOutbox = { postId -> engine.deleteOutboxPost(postId); refresh("Deleted outbox post") },
                            onAddBridge = { url, includeSource, intervalMin, tsMode, skipVideos, bridgePinnedComments ->
                                runCatching {
                                    engine.addBridge(
                                        rawUrl = url,
                                        includeSourceLink = includeSource,
                                        pollIntervalMinutes = intervalMin,
                                        timestampMode = tsMode,
                                        skipVideos = skipVideos,
                                        bridgePinnedComments = bridgePinnedComments,
                                    )
                                }.onSuccess { b -> refresh("Added ${b.platform.displayName} bridge: ${b.handle}") }
                                    .onFailure { err -> refresh("Bridge error: ${err.message}") }
                            },
                            onSyncBridge = { id ->
                                statusBanner = "Syncing bridge $id…"
                                scope.launch {
                                    val res = engine.syncBridgeNow(id)
                                    val err = res.error
                                    if (err != null) refresh("Sync error: $err")
                                    else refresh("Synced ${res.platform.displayName}: ${res.publishedPosts} published, ${res.skippedAlreadySynced} skipped")
                                }
                            },
                            onToggleBridge = { id, enabled -> engine.toggleBridge(id, enabled); refresh(if (enabled) "Bridge enabled" else "Bridge paused") },
                            onToggleBridgeSkipVideos = { id, skip -> engine.setBridgeSkipVideos(id, skip); refresh(if (skip) "Video posts will be skipped" else "Video posts will be bridged") },
                            onToggleBridgePinnedComments = { id, enabled -> engine.setBridgePinnedComments(id, enabled); refresh(if (enabled) "Pinned comments will be bridged" else "Pinned comments will not be bridged") },
                            onToggleBridgeTimestampMode = { id, mode ->
                                engine.setBridgeTimestampMode(id, mode)
                                refresh("Bridge timestamp mode: ${mode.shortLabel}")
                            },
                            onRemoveBridge = { id -> engine.removeBridge(id); refresh("Bridge removed") },
                            onExportBridge = { id, passphrase, destFile ->
                                runCatching { destFile.writeBytes(engine.exportBridgeBackup(id, passphrase)) }
                                    .onSuccess { refresh("Exported encrypted backup to ${destFile.name}") }
                                    .onFailure { err -> refresh("Export failed: ${err.message}") }
                            },
                            onImportBridge = { file, passphrase ->
                                runCatching { engine.importBridgeBackup(file.readBytes(), passphrase) }
                                    .onSuccess { b -> refresh("Restored ${b.platform.displayName} bridge (${b.syncedPostCount} posts)") }
                                    .onFailure { err -> refresh("Import failed: ${err.message}") }
                            },
                            onComposeNote = { text, mediaUrl, cw, tags, pollOn, pollOpts, pollMulti, delayMin, isDms ->
                                runCatching {
                                    val nowSec = System.currentTimeMillis() / 1000L
                                    engine.composeScheduledNote(
                                        content = text,
                                        mediaUrls = mediaUrl.lines().map { it.trim() }.filter { it.isNotEmpty() },
                                        contentWarning = cw,
                                        extraHashtags = tags.split(",", " ").map { it.trim() }.filter { it.isNotEmpty() },
                                        pollEnabled = pollOn,
                                        pollOptions = pollOpts,
                                        pollMultiple = pollMulti,
                                        scheduledForSec = nowSec + delayMin.coerceAtLeast(1) * 60L,
                                        isDms = isDms,
                                    )
                                }.onSuccess { refresh(if (isDms) "Queued Dead Man's Switch note" else "Scheduled note queued") }
                                    .onFailure { err -> refresh("Compose error: ${err.message}") }
                            },
                            onPublishNoteNow = { id ->
                                statusBanner = "Publishing note $id to relays…"
                                scope.launch {
                                    runCatching { engine.publishScheduledNoteNow(id) }
                                        .onSuccess { rep -> refresh(if (rep.succeeded) "Published (${rep.acceptedRelays.size} relays accepted)" else "Publish failed") }
                                        .onFailure { err -> refresh("Publish error: ${err.message}") }
                                }
                            },
                            onCancelNote = { id -> engine.cancelScheduledNote(id); refresh("Cancelled note") },
                            onDeleteNote = { id -> engine.deleteScheduledNote(id); refresh("Deleted note") },
                            onArmDms = { enabled, hours, hidden -> engine.armDeadManSwitch(enabled, hours, hidden); refresh(if (enabled) "Dead Man's Switch armed (${hours}h)" else "Dead Man's Switch disarmed") },
                            onCheckInDms = { engine.checkInDeadManSwitch(); refresh("Dead Man's Switch timer reset") },
                            onMemeMachineSave = { config -> engine.saveMemeMachineConfig(config); refresh("Meme Machine saved") },
                            onMemeMachineAddImages = { files ->
                                engine.addMemeImages(files.map { it.absolutePath })
                                refresh("Meme Machine: ${files.size} image(s) added")
                            },
                            onMemeMachineRemoveImage = { idx -> engine.removeMemeImageAt(idx); refresh("Meme Machine: image removed") },
                            onMemeMachineClearQueue = { engine.clearMemeQueue(); refresh("Meme Machine: queue cleared") },
                            onMemeMachineClearNotification = { engine.clearMemeNotification(); refresh() },
                        )

                        2 -> SettingsTab(
                            state = state,
                            onGenerateAccount = { label -> val a = engine.generateAccount(label); refresh("Generated ${a.npub.take(20)}…") },
                            onImportNsec = { key, label -> runCatching { engine.importPrivateKey(key, label) }.onSuccess { a -> refresh("Imported ${a.npub.take(20)}…") }.onFailure { err -> refresh("Import error: ${err.message}") } },
                            onSelectAccount = { pub -> engine.setActiveAccount(pub); refresh("Switched active account") },
                            onCopyNpub = { npub -> copyToClipboard(npub); statusBanner = "Copied npub to clipboard" },
                            onCopyNsec = { pub -> runCatching { engine.exportNsec(pub) }.onSuccess { nsec -> copyToClipboard(nsec); statusBanner = "Copied nsec to clipboard" }.onFailure { err -> refresh("Export error: ${err.message}") } },
                            onSelfSign = { pub -> scope.launch { engine.runSchnorrSelfCheck(pub).onSuccess { id -> refresh("BIP-340 Schnorr self-sign OK (${id.take(12)}…)") }.onFailure { err -> refresh("Self-sign failed: ${err.message}") } } },
                            onRemoveAccount = { pub -> engine.removeAccount(pub); refresh("Removed account") },
                            onAddRelay = { url -> runCatching { engine.addRelay(url) }.onSuccess { refresh("Added relay $url") }.onFailure { err -> refresh("Relay error: ${err.message}") } },
                            onRemoveRelay = { url -> engine.removeRelay(url); refresh("Removed relay $url") },
                            onResetRelays = { engine.resetRelays(); refresh("Reset relays to defaults") },
                            onAddBlossom = { url -> runCatching { engine.addBlossomServer(url) }.onSuccess { refresh("Added Blossom server $url") }.onFailure { err -> refresh("Server error: ${err.message}") } },
                            onSetDefaultBlossom = { url -> engine.setDefaultBlossomServer(url); refresh("Default Blossom server: $url") },
                            onRemoveBlossom = { url -> engine.removeBlossomServer(url); refresh("Removed Blossom server") },
                            onPublishBlossomList = {
                                statusBanner = "Publishing BUD-03 kind 10063 Blossom server list…"
                                scope.launch {
                                    runCatching { engine.publishBlossomServerList() }
                                        .onSuccess { rep -> refresh(if (rep.succeeded) "Published kind 10063 to ${rep.acceptedRelays.size} relays" else "Failed to publish kind 10063") }
                                        .onFailure { err -> refresh("Publish error: ${err.message}") }
                                }
                            },
                            onSaveTor = { req, host, port -> engine.setTorConfig(req, host, port); torStatus = engine.detectTor(); refresh(if (req) "Tor kill-switch enabled ($host:$port)" else "Tor optional") },
                            onProbeTor = { torStatus = engine.detectTor(); refresh(torStatus?.let { "Tor detected at ${it.host}:${it.port}" } ?: "No local Tor proxy on 9050/9150/8118") },
                            onSetPin = { pin -> runCatching { engine.setPin(pin) }.onSuccess { refresh("PBKDF2 PIN Lock enabled") }.onFailure { err -> refresh("PIN error: ${err.message}") } },
                            onClearPin = { engine.clearPin(); refresh("PIN Lock disabled") },
                            onSaveDecoy = { title, body -> engine.upsertDecoyNote(title = title, body = body); refresh("Saved decoy note") },
                            onDeleteDecoy = { id -> engine.deleteDecoyNote(id); refresh("Deleted decoy note") },
                            onDuressWipe = { engine.duressWipeAll(); unlocked = true; refresh("Duress Wipe complete") },
                        )
                    }
                }

                Row(modifier = Modifier.fillMaxWidth().background(CardDark).padding(horizontal = 20.dp, vertical = 8.dp)) {
                    Text(statusBanner, fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = TextDim)
                }
            }
        }
    }
}

@Composable
private fun PinLockGate(onVerify: (String) -> Boolean, onOpenDecoy: () -> Unit) {
    var pin by remember { mutableStateOf("") }
    var err by remember { mutableStateOf("") }
    Column(modifier = Modifier.fillMaxSize().padding(32.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text("T-POST LOCKED", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 20.sp, color = AccentBony)
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(value = pin, onValueChange = { pin = it; err = "" }, singleLine = true, label = { Text("Enter PIN") })
        if (err.isNotEmpty()) { Spacer(Modifier.height(6.dp)); Text(err, color = DangerCoral, fontFamily = FontFamily.Monospace, fontSize = 12.sp) }
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = { if (!onVerify(pin)) err = "Incorrect PIN" }, colors = ButtonDefaults.buttonColors(containerColor = AccentBony, contentColor = BgDark)) { Text("Unlock", fontFamily = FontFamily.Monospace) }
            OutlinedButton(onClick = onOpenDecoy) { Text("Notes", fontFamily = FontFamily.Monospace) }
        }
    }
}

@Composable
private fun DecoyNotesView(state: DesktopAppStateData, onSave: (String, String) -> Unit, onDelete: (String) -> Unit, onBackToPin: () -> Unit) {
    var title by remember { mutableStateOf("") }
    var body by remember { mutableStateOf("") }
    Column(modifier = Modifier.fillMaxSize().padding(24.dp).verticalScroll(rememberScrollState())) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("NOTES", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 18.sp, color = TextPrimary)
            OutlinedButton(onClick = onBackToPin) { Text("Lock", fontFamily = FontFamily.Monospace) }
        }
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(value = title, onValueChange = { title = it }, modifier = Modifier.fillMaxWidth(), singleLine = true, label = { Text("Title") })
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(value = body, onValueChange = { body = it }, modifier = Modifier.fillMaxWidth(), minLines = 3, label = { Text("Note") })
        Spacer(Modifier.height(8.dp))
        Button(onClick = { onSave(title, body); title = ""; body = "" }, colors = ButtonDefaults.buttonColors(containerColor = AccentBony, contentColor = BgDark)) { Text("Save Note") }
        Spacer(Modifier.height(16.dp))
        state.security.decoyNotes.forEach { n ->
            SectionCard {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(n.title, fontWeight = FontWeight.Bold, color = TextPrimary)
                    OutlinedButton(onClick = { onDelete(n.id) }) { Text("Delete", fontSize = 11.sp) }
                }
                Text(n.body, color = TextDim, fontSize = 13.sp)
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun MediaTab(
    state: DesktopAppStateData,
    currentFolderId: String?,
    downloaderTools: DesktopDownloaderAvailability,
    onSelectFolder: (String?) -> Unit,
    onCreateFolder: (String) -> Unit,
    onRenameFolder: (String, String) -> Unit,
    onDeleteFolder: (String) -> Unit,
    onMoveBlobToFolder: (String, String?, String?) -> Unit,
    onCopyBlobToFolder: (String, String?, String?) -> Unit,
    onProbeLinkedMedia: suspend (String) -> LinkedMediaInfo,
    onDownloadLinkedMedia: (LinkedMediaDownloadRequest, (LinkedMediaDownloadStage) -> Unit) -> Unit,
    onUploadFile: (File, String?, LinkedVideoQuality) -> Unit,
    onAddLink: (String, String) -> Unit,
    onSyncList: (String) -> Unit,
    onMirror: (String, String) -> Unit,
    onDelete: (String, Boolean) -> Unit,
    onCopyUrl: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var linkUrl by remember { mutableStateOf("") }
    var linkName by remember { mutableStateOf("") }
    var newFolderName by remember { mutableStateOf("") }
    var renamingFolder by remember { mutableStateOf<DesktopMediaFolder?>(null) }
    var renameText by remember { mutableStateOf("") }
    var folderActionBlob by remember { mutableStateOf<Pair<DesktopBlossomBlob, Boolean>?>(null) }
    var mirrorServer by remember { mutableStateOf(state.blossomServers.firstOrNull { it != state.defaultBlossomServer } ?: state.defaultBlossomServer) }

    // Linked Media Downloader state (yt-dlp + FFmpeg → immediate Blossom upload)
    var dlUrl by remember { mutableStateOf("") }
    var dlMediaType by remember { mutableStateOf(LinkedMediaType.VIDEO) }
    var dlVideoFormat by remember { mutableStateOf(LinkedVideoFormat.MP4) }
    var dlAudioFormat by remember { mutableStateOf(LinkedAudioFormat.MP3) }
    var dlVideoQuality by remember { mutableStateOf(LinkedVideoQuality.MID) }
    var dlAudioQuality by remember { mutableStateOf(LinkedAudioQuality.MID) }
    var dlInfo by remember { mutableStateOf<LinkedMediaInfo?>(null) }
    var dlStage by remember { mutableStateOf<LinkedMediaDownloadStage>(LinkedMediaDownloadStage.Idle) }
    var dlProbing by remember { mutableStateOf(false) }
    var uploadQuality by remember { mutableStateOf(LinkedVideoQuality.MID) }

    val openFolder = state.mediaFolders.firstOrNull { it.id == currentFolderId }
    val visibleBlobs = state.mediaBlobs.filter { it.folderId == currentFolderId }

    if (openFolder != null) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(CardDark, RoundedCornerShape(6.dp))
                .border(1.dp, AccentBony.copy(alpha = 0.55f), RoundedCornerShape(6.dp))
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                modifier = Modifier.clickable { onSelectFolder(null) },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("← ", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, color = AccentBony, fontSize = 15.sp)
                DesktopFolderIcon(size = 20.dp)
                Spacer(Modifier.width(8.dp))
                Text(openFolder.name, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, color = TextPrimary, fontSize = 14.sp)
                Spacer(Modifier.width(10.dp))
                Text("(${visibleBlobs.size} file(s))", fontFamily = FontFamily.Monospace, color = TextDim, fontSize = 11.sp)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { onSelectFolder(null) }) { Text("Back to Root", fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
            }
        }
        Spacer(Modifier.height(14.dp))
    }

    SectionTitle("BLOSSOM MEDIA UPLOAD & SYNC" + (openFolder?.let { " → FOLDER: ${it.name}" } ?: ""))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Video quality:", fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = TextDim)
        LinkedVideoQuality.entries.forEach { q ->
            if (uploadQuality == q) Button(onClick = { uploadQuality = q }, colors = ButtonDefaults.buttonColors(containerColor = AccentBony, contentColor = BgDark)) { Text(q.label, fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
            else OutlinedButton(onClick = { uploadQuality = q }) { Text(q.label, fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
        }
        Button(onClick = {
            scope.launch {
                val chosen = withContext(Dispatchers.IO) { pickLocalFile("Upload File to Blossom") }
                if (chosen != null) {
                    TLog.i("ui: upload-file chosen %s (%d bytes) quality=%s", chosen.path, chosen.length(), uploadQuality.label)
                    onUploadFile(chosen, state.defaultBlossomServer, uploadQuality)
                } else {
                    TLog.i("ui: upload-file dialog cancelled")
                }
            }
        }, colors = ButtonDefaults.buttonColors(containerColor = AccentBony, contentColor = BgDark)) {
            Text("Upload File…", fontFamily = FontFamily.Monospace)
        }
        OutlinedButton(onClick = { onSyncList(state.defaultBlossomServer) }) {
            Text("Sync /list (${state.defaultBlossomServer.removePrefix("https://")})", fontFamily = FontFamily.Monospace, fontSize = 12.sp)
        }
    }

    Spacer(Modifier.height(16.dp))
    SectionTitle("DOWNLOAD LINKED MEDIA → BLOSSOM (YOUTUBE, X, TIKTOK, INSTAGRAM, SOUNDCLOUD & 1,750+ SITES)")
    SectionCard {
        val toolLabel = if (downloaderTools.hasYtDlp) {
            "Engine: yt-dlp ${downloaderTools.ytDlpVersion ?: "OK"}" +
                if (downloaderTools.hasFfmpeg) " + FFmpeg OK" else " (install ffmpeg for MP3/MP4 merging)"
        } else {
            downloaderTools.installHint
        }
        Text(toolLabel, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = if (downloaderTools.hasYtDlp) AccentBony else TextDim)
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = dlUrl,
                onValueChange = { dlUrl = it; dlInfo = null },
                modifier = Modifier.weight(1f),
                singleLine = true,
                placeholder = { Text("Paste any YouTube, X, TikTok, Instagram, Reddit, SoundCloud, Vimeo, or direct media URL", fontSize = 12.sp) },
            )
            OutlinedButton(
                enabled = !dlProbing && !dlStage.isBusy && dlUrl.isNotBlank(),
                onClick = {
                    TLog.i("ui: probe clicked url=%s", dlUrl.trim())
                    dlProbing = true
                    dlStage = LinkedMediaDownloadStage.Probing()
                    scope.launch {
                        runCatching { onProbeLinkedMedia(dlUrl) }
                            .onSuccess { info -> TLog.i("ui: probe ok title=%s provider=%s", info.title, info.providerName); dlInfo = info; dlStage = LinkedMediaDownloadStage.Idle }
                            .onFailure { err -> TLog.w("ui: probe failed: %s", err.message); dlStage = LinkedMediaDownloadStage.Error(err.message ?: "Probe failed") }
                        dlProbing = false
                    }
                },
            ) {
                Text(if (dlProbing) "Fetching…" else "Fetch Info", fontFamily = FontFamily.Monospace, fontSize = 12.sp)
            }
        }
        dlInfo?.let { info ->
            Spacer(Modifier.height(8.dp))
            Text("${info.title} [${info.providerName}]", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 12.sp, color = TextPrimary)
            val meta = listOfNotNull(
                info.uploader.takeIf { it.isNotBlank() },
                info.formattedDuration,
                info.availableHeights.takeIf { it.isNotEmpty() }?.let { "heights: ${it.take(5).joinToString("p, ")}p" },
            ).joinToString(" · ")
            if (meta.isNotBlank()) Text(meta, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = TextDim)
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Mode:", fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = TextDim)
            LinkedMediaType.entries.forEach { t ->
                if (dlMediaType == t) Button(onClick = { dlMediaType = t }, colors = ButtonDefaults.buttonColors(containerColor = AccentBony, contentColor = BgDark)) { Text(t.label, fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
                else OutlinedButton(onClick = { dlMediaType = t }) { Text(t.label, fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
            }
            Spacer(Modifier.width(8.dp))
            Text("Format:", fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = TextDim)
            if (dlMediaType == LinkedMediaType.VIDEO) {
                LinkedVideoFormat.entries.forEach { f ->
                    if (dlVideoFormat == f) Button(onClick = { dlVideoFormat = f }, colors = ButtonDefaults.buttonColors(containerColor = AccentBony, contentColor = BgDark)) { Text(f.label, fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
                    else OutlinedButton(onClick = { dlVideoFormat = f }) { Text(f.label, fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
                }
            } else {
                LinkedAudioFormat.entries.forEach { f ->
                    if (dlAudioFormat == f) Button(onClick = { dlAudioFormat = f }, colors = ButtonDefaults.buttonColors(containerColor = AccentBony, contentColor = BgDark)) { Text(f.label, fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
                    else OutlinedButton(onClick = { dlAudioFormat = f }) { Text(f.label, fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Quality:", fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = TextDim)
            if (dlMediaType == LinkedMediaType.VIDEO) {
                LinkedVideoQuality.entries.forEach { q ->
                    if (dlVideoQuality == q) Button(onClick = { dlVideoQuality = q }, colors = ButtonDefaults.buttonColors(containerColor = AccentBony, contentColor = BgDark)) { Text(q.label, fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
                    else OutlinedButton(onClick = { dlVideoQuality = q }) { Text(q.label, fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
                }
            } else {
                LinkedAudioQuality.entries.forEach { q ->
                    if (dlAudioQuality == q) Button(onClick = { dlAudioQuality = q }, colors = ButtonDefaults.buttonColors(containerColor = AccentBony, contentColor = BgDark)) { Text(q.label, fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
                    else OutlinedButton(onClick = { dlAudioQuality = q }) { Text(q.label, fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(
                enabled = !dlStage.isBusy && dlUrl.isNotBlank(),
                colors = ButtonDefaults.buttonColors(containerColor = AccentBony, contentColor = BgDark),
                onClick = {
                    TLog.i("ui: download clicked url=%s mediaType=%s videoQuality=%s audioQuality=%s", dlUrl.trim(), dlMediaType, dlVideoQuality.label, dlAudioQuality.label)
                    val req = LinkedMediaDownloadRequest(
                        url = dlUrl.trim(),
                        mediaType = dlMediaType,
                        videoFormat = dlVideoFormat,
                        audioFormat = dlAudioFormat,
                        videoQuality = dlVideoQuality,
                        audioQuality = dlAudioQuality,
                        targetBlossomServer = state.defaultBlossomServer,
                    )
                    onDownloadLinkedMedia(req) { s -> dlStage = s }
                },
            ) {
                Text(if (dlStage.isBusy) "Working…" else "Download & Upload to Blossom", fontFamily = FontFamily.Monospace)
            }
            val stageMsg = when (val s = dlStage) {
                is LinkedMediaDownloadStage.Downloading -> s.detail
                is LinkedMediaDownloadStage.UploadingToBlossom -> "Uploading ${s.filename} to Blossom…"
                is LinkedMediaDownloadStage.Done -> "Uploaded ${s.filename} (link copied)"
                is LinkedMediaDownloadStage.Error -> "Error: ${s.message}"
                is LinkedMediaDownloadStage.Probing -> s.detail
                is LinkedMediaDownloadStage.Initializing -> s.detail
                LinkedMediaDownloadStage.Idle -> ""
            }
            if (stageMsg.isNotBlank()) {
                Text(stageMsg, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = if (dlStage is LinkedMediaDownloadStage.Error) DangerCoral else AccentBony)
            }
        }
    }

    Spacer(Modifier.height(16.dp))
    SectionTitle("ADD EXTERNAL BLOSSOM LINK")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(value = linkUrl, onValueChange = { linkUrl = it }, modifier = Modifier.weight(2f), singleLine = true, placeholder = { Text("https://blossom.primal.net/<64-hex-sha256>.jpg", fontSize = 12.sp) })
        OutlinedTextField(value = linkName, onValueChange = { linkName = it }, modifier = Modifier.weight(1f), singleLine = true, placeholder = { Text("Optional filename", fontSize = 12.sp) })
        Button(onClick = { onAddLink(linkUrl, linkName); linkUrl = ""; linkName = "" }, colors = ButtonDefaults.buttonColors(containerColor = AccentBony, contentColor = BgDark)) { Text("Add Link", fontFamily = FontFamily.Monospace) }
    }

    // ── File-Explorer Style Media Folders (always above files at root) ────────
    if (openFolder == null) {
        Spacer(Modifier.height(16.dp))
        SectionTitle("FOLDERS (${state.mediaFolders.size})")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = newFolderName,
                onValueChange = { newFolderName = it },
                modifier = Modifier.weight(1f),
                singleLine = true,
                placeholder = { Text("New folder name…", fontSize = 12.sp) },
            )
            Button(
                enabled = newFolderName.isNotBlank(),
                onClick = { onCreateFolder(newFolderName); newFolderName = "" },
                colors = ButtonDefaults.buttonColors(containerColor = AccentBony, contentColor = BgDark),
            ) { Text("Create Folder", fontFamily = FontFamily.Monospace) }
        }
        Spacer(Modifier.height(10.dp))
        if (state.mediaFolders.isNotEmpty()) {
            state.mediaFolders.forEach { folder ->
                val count = state.mediaBlobs.count { it.folderId == folder.id }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(CardDark, RoundedCornerShape(6.dp))
                        .border(1.dp, BorderStrong, RoundedCornerShape(6.dp))
                        .clickable { onSelectFolder(folder.id) }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        DesktopFolderIcon(size = 26.dp)
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Text(folder.name, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, color = TextPrimary, fontSize = 13.sp)
                            Text(if (count == 1) "folder · 1 file" else "folder · $count files", fontFamily = FontFamily.Monospace, color = TextDim, fontSize = 11.sp)
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(onClick = { onSelectFolder(folder.id) }) { Text("Open", fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
                        OutlinedButton(onClick = { renamingFolder = folder; renameText = folder.name }) { Text("Rename", fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
                        OutlinedButton(onClick = { onDeleteFolder(folder.id) }) { Text("Delete", fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = DangerCoral) }
                    }
                }
                Spacer(Modifier.height(6.dp))
            }
        }
        renamingFolder?.let { folder ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(value = renameText, onValueChange = { renameText = it }, modifier = Modifier.weight(1f), singleLine = true, label = { Text("Rename \"${folder.name}\"") })
                Button(onClick = { onRenameFolder(folder.id, renameText); renamingFolder = null }, colors = ButtonDefaults.buttonColors(containerColor = AccentBony, contentColor = BgDark)) { Text("Save", fontFamily = FontFamily.Monospace) }
                OutlinedButton(onClick = { renamingFolder = null }) { Text("Cancel", fontFamily = FontFamily.Monospace) }
            }
            Spacer(Modifier.height(8.dp))
        }
    }

    Spacer(Modifier.height(16.dp))
    SectionTitle(if (openFolder != null) "FILES IN \"${openFolder.name}\" (${visibleBlobs.size})" else "FILES (${visibleBlobs.size})")
    if (visibleBlobs.isEmpty()) {
        Text(
            if (openFolder != null) "This folder is empty." else "No root Blossom media yet.",
            color = TextDim,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
        )
    } else {
        OutlinedTextField(value = mirrorServer, onValueChange = { mirrorServer = it }, modifier = Modifier.fillMaxWidth(), singleLine = true, label = { Text("Target server for Mirror (BUD-04)") })
        Spacer(Modifier.height(10.dp))
        visibleBlobs.forEach { blob ->
            SectionCard {
                Text("${blob.filename} [${blob.source}]", fontFamily = FontFamily.Monospace, color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                Text("${blob.mime} · ${blob.sizeBytes} bytes · ${blob.server}", fontFamily = FontFamily.Monospace, color = TextDim, fontSize = 11.sp)
                Text(blob.url, fontFamily = FontFamily.Monospace, color = TextMute, fontSize = 11.sp)
                if (blob.mirrors.isNotEmpty()) Text("Mirrors (${blob.mirrors.size}): ${blob.mirrors.joinToString(", ")}", fontFamily = FontFamily.Monospace, color = AccentBony, fontSize = 11.sp)
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { onCopyUrl(blob.url) }) { Text("Copy URL", fontSize = 11.sp) }
                    OutlinedButton(onClick = { onMirror(blob.sha256, mirrorServer) }) { Text("Mirror", fontSize = 11.sp) }
                    OutlinedButton(onClick = { folderActionBlob = blob to true }) { Text("Move to…", fontSize = 11.sp) }
                    OutlinedButton(onClick = { folderActionBlob = blob to false }) { Text("Copy to…", fontSize = 11.sp) }
                    OutlinedButton(onClick = { onDelete(blob.sha256, false) }) { Text("Remove Local", fontSize = 11.sp) }
                    OutlinedButton(onClick = { onDelete(blob.sha256, true) }) { Text("Delete Remote", fontSize = 11.sp, color = DangerCoral) }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }

    folderActionBlob?.let { (blob, isMove) ->
        Spacer(Modifier.height(8.dp))
        SectionCard {
            Text(
                if (isMove) "MOVE \"${blob.filename}\" TO:" else "COPY \"${blob.filename}\" TO:",
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                color = AccentBony,
                fontSize = 12.sp,
            )
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (blob.folderId != null) {
                    OutlinedButton(onClick = {
                        if (isMove) onMoveBlobToFolder(blob.sha256, blob.folderId, null)
                        else onCopyBlobToFolder(blob.sha256, blob.folderId, null)
                        folderActionBlob = null
                    }) { Text("Root (unfiled)", fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
                }
                state.mediaFolders.filter { it.id != blob.folderId }.forEach { folder ->
                    OutlinedButton(onClick = {
                        if (isMove) onMoveBlobToFolder(blob.sha256, blob.folderId, folder.id)
                        else onCopyBlobToFolder(blob.sha256, blob.folderId, folder.id)
                        folderActionBlob = null
                    }) { Text(folder.name, fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
                }
                OutlinedButton(onClick = { folderActionBlob = null }) { Text("Cancel", fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
            }
        }
    }
}

@Composable
private fun ToolsTab(
    state: DesktopAppStateData,
    subTab: Int,
    onSelectSubTab: (Int) -> Unit,
    onQueueOutbox: (String, String, List<String>) -> Unit,
    onSendOutboxNow: (String) -> Unit,
    onDeleteOutbox: (String) -> Unit,
    onAddBridge: (String, Boolean, Int, BridgeTimestampMode, Boolean, Boolean) -> Unit,
    onSyncBridge: (String) -> Unit,
    onToggleBridge: (String, Boolean) -> Unit,
    onToggleBridgeTimestampMode: (String, BridgeTimestampMode) -> Unit,
    onToggleBridgeSkipVideos: (String, Boolean) -> Unit,
    onToggleBridgePinnedComments: (String, Boolean) -> Unit,
    onRemoveBridge: (String) -> Unit,
    onExportBridge: (String, String, File) -> Unit,
    onImportBridge: (File, String) -> Unit,
    onComposeNote: (String, String, String, String, Boolean, List<String>, Boolean, Long, Boolean) -> Unit,
    onPublishNoteNow: (String) -> Unit,
    onCancelNote: (String) -> Unit,
    onDeleteNote: (String) -> Unit,
    onArmDms: (Boolean, Int, Boolean) -> Unit,
    onCheckInDms: () -> Unit,
    onMemeMachineSave: (social.tbone.meme.MemeMachineConfig) -> Unit,
    onMemeMachineAddImages: (List<java.io.File>) -> Unit,
    onMemeMachineRemoveImage: (Int) -> Unit,
    onMemeMachineClearQueue: () -> Unit,
    onMemeMachineClearNotification: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val pendingOutbox = state.outboxPosts.count { it.status != DesktopOutboxPost.STATUS_SENT }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(
            "SOCIAL BRIDGES (${state.bridges.size})",
            "OUTBOX ($pendingOutbox)",
            "SCHEDULED NOTES (${state.scheduledNotes.count { !it.isDms && it.status == DesktopScheduledNoteRecord.STATUS_PENDING }})",
            if (state.deadManSwitch.hidden) "DEAD MAN'S SWITCH" else "DEAD MAN'S SWITCH (${if (state.deadManSwitch.enabled) "ARMED" else "OFF"})",
            "MEME MACHINE",
        ).forEachIndexed { idx, label ->
            if (subTab == idx) Button(onClick = { onSelectSubTab(idx) }, colors = ButtonDefaults.buttonColors(containerColor = AccentBony, contentColor = BgDark)) { Text(label, fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
            else OutlinedButton(onClick = { onSelectSubTab(idx) }) { Text(label, fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
        }
    }
    Spacer(Modifier.height(16.dp))

    when (subTab) {
        0 -> {
            var bridgeUrl by remember { mutableStateOf("") }
            var includeSource by remember { mutableStateOf(false) }
            var pollMin by remember { mutableStateOf("60") }
            var tsMode by remember { mutableStateOf(BridgeTimestampMode.BRIDGED_TIME) }
            var skipVideos by remember { mutableStateOf(false) }
            var bridgePinnedComments by remember { mutableStateOf(true) }
            var backupPass by remember { mutableStateOf("") }

            SectionTitle("ADD SOCIAL BRIDGE (FACEBOOK · BLUESKY · SUBSTACK · MYSPACE · TELEGRAM · HARBOR)")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(value = bridgeUrl, onValueChange = { bridgeUrl = it }, modifier = Modifier.weight(2f), singleLine = true, placeholder = { Text("https://bsky.app/profile/handle · https://t.me/channel · newsletter.substack.com · harbor.host|<64-hex>", fontSize = 12.sp) })
                OutlinedTextField(value = pollMin, onValueChange = { pollMin = it }, modifier = Modifier.width(96.dp), singleLine = true, label = { Text("Min") })
                Button(onClick = { onAddBridge(bridgeUrl, includeSource, pollMin.toIntOrNull() ?: 60, tsMode, skipVideos, bridgePinnedComments); bridgeUrl = "" }, colors = ButtonDefaults.buttonColors(containerColor = AccentBony, contentColor = BgDark)) { Text("Add", fontFamily = FontFamily.Monospace) }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = includeSource, onCheckedChange = { includeSource = it })
                    Text("Append source link", color = TextDim, fontSize = 12.sp)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = skipVideos, onCheckedChange = { skipVideos = it })
                    Text("Skip posts with videos", color = TextDim, fontSize = 12.sp)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = bridgePinnedComments, onCheckedChange = { bridgePinnedComments = it })
                    Text("Bridge pinned comments", color = TextDim, fontSize = 12.sp)
                }
                OutlinedButton(
                    onClick = {
                        tsMode = if (tsMode == BridgeTimestampMode.BRIDGED_TIME) {
                            BridgeTimestampMode.MATCHED_TIME
                        } else {
                            BridgeTimestampMode.BRIDGED_TIME
                        }
                    },
                ) {
                    Text("Time: ${tsMode.shortLabel}", fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                }
                OutlinedTextField(value = backupPass, onValueChange = { backupPass = it }, modifier = Modifier.width(220.dp), singleLine = true, placeholder = { Text("Backup passphrase (8+ chars)", fontSize = 11.sp) })
                OutlinedButton(onClick = { scope.launch { val file = withContext(Dispatchers.IO) { pickLocalFile("Import .tpost-bridge Backup") }; if (file != null) onImportBridge(file, backupPass) } }) { Text("Import .tpost-bridge", fontSize = 11.sp) }
            }
            Spacer(Modifier.height(14.dp))
            state.bridges.forEach { b ->
                val nextMode = if (b.timestampModeEnum == BridgeTimestampMode.BRIDGED_TIME) {
                    BridgeTimestampMode.MATCHED_TIME
                } else {
                    BridgeTimestampMode.BRIDGED_TIME
                }
                SectionCard {
                    val npub = runCatching { Nip19.hexToNpub(b.nostrPubkeyHex) }.getOrDefault(b.nostrPubkeyHex)
                    Text("${b.platform.displayName.uppercase()} · ${b.displayName} (${if (b.enabled) "ACTIVE" else "PAUSED"})", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, color = TextPrimary, fontSize = 13.sp)
                    Text("Source: ${b.canonicalUrl} · every ${b.pollIntervalMinutes}m · ${b.syncedPostCount} synced · Time: ${b.timestampModeEnum.shortLabel}", fontFamily = FontFamily.Monospace, color = TextDim, fontSize = 11.sp)
                    Text("Bridge npub: ${npub.take(28)}…", fontFamily = FontFamily.Monospace, color = TextMute, fontSize = 11.sp)
                    b.lastStatus?.let { Text("Last sync: $it", fontFamily = FontFamily.Monospace, color = AccentBony, fontSize = 11.sp) }
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { onSyncBridge(b.id) }, colors = ButtonDefaults.buttonColors(containerColor = AccentBony, contentColor = BgDark)) { Text("Sync Now", fontSize = 11.sp) }
                        OutlinedButton(onClick = { onToggleBridge(b.id, !b.enabled) }) { Text(if (b.enabled) "Pause" else "Resume", fontSize = 11.sp) }
                        OutlinedButton(onClick = { onToggleBridgeTimestampMode(b.id, nextMode) }) { Text("Time: ${b.timestampModeEnum.shortLabel}", fontSize = 11.sp) }
                        OutlinedButton(onClick = { onToggleBridgeSkipVideos(b.id, !b.skipVideos) }) { Text(if (b.skipVideos) "Skip videos: ON" else "Skip videos: OFF", fontSize = 11.sp) }
                        OutlinedButton(onClick = { onToggleBridgePinnedComments(b.id, !b.bridgePinnedComments) }) { Text(if (b.bridgePinnedComments) "Pinned comments: ON" else "Pinned comments: OFF", fontSize = 11.sp) }
                        OutlinedButton(onClick = { scope.launch { val s = FacebookBridgeBackupCrypto.suggestedFileName(b.displayName, b.platform); val f = withContext(Dispatchers.IO) { pickLocalFile("Export .tpost-bridge Backup", saveMode = true, defaultName = s) }; if (f != null) onExportBridge(b.id, backupPass, f) } }) { Text("Export Backup", fontSize = 11.sp) }
                        OutlinedButton(onClick = { onRemoveBridge(b.id) }) { Text("Delete", fontSize = 11.sp, color = DangerCoral) }
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
        }
        1 -> {
            var content by remember { mutableStateOf("") }
            var cw by remember { mutableStateOf("") }
            val files = remember { mutableStateListOf<String>() }

            SectionTitle("OUTBOX (QUEUE & AUTO-SEND WHEN CONNECTED)")
            OutlinedTextField(value = content, onValueChange = { content = it }, modifier = Modifier.fillMaxWidth(), minLines = 3, label = { Text("Note content") })
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(value = cw, onValueChange = { cw = it }, modifier = Modifier.weight(1f), singleLine = true, label = { Text("Content Warning (optional)") })
                OutlinedButton(onClick = {
                    scope.launch {
                        val chosen = withContext(Dispatchers.IO) { pickLocalFile("Attach Media for Outbox") }
                        if (chosen != null) files += chosen.absolutePath
                    }
                }) { Text(if (files.isEmpty()) "Attach Media…" else "${files.size} file(s) attached", fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
                if (files.isNotEmpty()) {
                    OutlinedButton(onClick = { files.clear() }) { Text("Clear", fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = DangerCoral) }
                }
                Button(
                    enabled = content.isNotBlank() || files.isNotEmpty(),
                    onClick = {
                        onQueueOutbox(content, cw, files.toList())
                        content = ""
                        cw = ""
                        files.clear()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = AccentBony, contentColor = BgDark),
                ) { Text("Queue Post", fontFamily = FontFamily.Monospace) }
            }
            Spacer(Modifier.height(14.dp))
            if (state.outboxPosts.isEmpty()) {
                Text("No queued Outbox posts.", color = TextDim, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
            } else {
                state.outboxPosts.forEach { p ->
                    SectionCard {
                        val statusColor = when (p.status) {
                            DesktopOutboxPost.STATUS_SENT -> AccentBony
                            DesktopOutboxPost.STATUS_FAILED -> DangerCoral
                            else -> WarnAmber
                        }
                        Text("[${p.status}]" + if (p.attachmentPaths.isNotEmpty()) " · ${p.attachmentPaths.size} attachment(s)" else "", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, color = statusColor, fontSize = 12.sp)
                        Text(p.content.ifBlank { "(media only)" }, color = TextPrimary, fontSize = 13.sp)
                        p.lastError?.let { Text("Error: $it", fontFamily = FontFamily.Monospace, color = DangerCoral, fontSize = 11.sp) }
                        p.publishedEventId?.let { Text("Event ID: $it", fontFamily = FontFamily.Monospace, color = AccentBony, fontSize = 11.sp) }
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (p.status != DesktopOutboxPost.STATUS_SENT) {
                                Button(onClick = { onSendOutboxNow(p.id) }, colors = ButtonDefaults.buttonColors(containerColor = AccentBony, contentColor = BgDark)) {
                                    Text(if (p.status == DesktopOutboxPost.STATUS_FAILED) "Retry Now" else "Send Now", fontSize = 11.sp)
                                }
                            }
                            OutlinedButton(onClick = { onDeleteOutbox(p.id) }) { Text("Delete", fontSize = 11.sp, color = DangerCoral) }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }
            }
        }
        2 -> NoteComposerSection(false, state.scheduledNotes.filter { !it.isDms }, onComposeNote, onPublishNoteNow, onCancelNote, onDeleteNote)
        3 -> {
            val dms = state.deadManSwitch
            var hoursText by remember(dms.intervalHours) { mutableStateOf(dms.intervalHours.toString()) }
            var hidden by remember(dms.hidden) { mutableStateOf(dms.hidden) }
            SectionTitle("DEAD MAN'S SWITCH")
            SectionCard {
                Text(if (dms.enabled) "ARMED — deadline: ${TimeFmt.format(Instant.ofEpochSecond(dms.deadlineSec()))}" else "DISARMED", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, color = if (dms.enabled) DangerCoral else TextDim)
                Text("Last check-in: ${TimeFmt.format(Instant.ofEpochSecond(dms.lastCheckInSec))}", fontFamily = FontFamily.Monospace, color = TextDim, fontSize = 11.sp)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(value = hoursText, onValueChange = { hoursText = it }, modifier = Modifier.width(120.dp), singleLine = true, label = { Text("Hours") })
                    Checkbox(checked = hidden, onCheckedChange = { hidden = it })
                    Text("Stealth-hide count", color = TextDim, fontSize = 12.sp)
                    Button(onClick = { onArmDms(!dms.enabled, hoursText.toIntOrNull() ?: 72, hidden) }, colors = ButtonDefaults.buttonColors(containerColor = AccentBony, contentColor = BgDark)) { Text(if (dms.enabled) "Disarm" else "Arm Switch", fontFamily = FontFamily.Monospace) }
                    OutlinedButton(onClick = onCheckInDms) { Text("Check In Now", fontFamily = FontFamily.Monospace) }
                }
            }
            Spacer(Modifier.height(14.dp))
            NoteComposerSection(true, state.scheduledNotes.filter { it.isDms }, onComposeNote, onPublishNoteNow, onCancelNote, onDeleteNote)
        }
        4 -> {
            MemeMachineSection(
                state = state,
                onSave = onMemeMachineSave,
                onAddImages = onMemeMachineAddImages,
                onRemoveImage = onMemeMachineRemoveImage,
                onClearQueue = onMemeMachineClearQueue,
                onClearNotification = onMemeMachineClearNotification,
            )
        }
    }
}

@Composable
private fun MemeMachineSection(
    state: DesktopAppStateData,
    onSave: (social.tbone.meme.MemeMachineConfig) -> Unit,
    onAddImages: (List<java.io.File>) -> Unit,
    onRemoveImage: (Int) -> Unit,
    onClearQueue: () -> Unit,
    onClearNotification: () -> Unit,
) {
    val cfg = state.memeMachine ?: social.tbone.meme.MemeMachineConfig()
    var enabled by remember(cfg.enabled) { mutableStateOf(cfg.enabled) }
    var caption by remember(cfg.caption) { mutableStateOf(cfg.caption) }
    var hashtagsText by remember(cfg.hashtags) { mutableStateOf(cfg.hashtags.joinToString(", ")) }
    var countText by remember(cfg.countPerDay) { mutableStateOf(cfg.countPerDay.toString()) }
    var startText by remember(cfg.windowStartMinute) { mutableStateOf(formatHM(cfg.windowStartMinute)) }
    var endText by remember(cfg.windowEndMinute) { mutableStateOf(formatHM(cfg.windowEndMinute)) }
    var daysMask by remember(cfg.daysMask) { mutableStateOf(cfg.daysMask) }

    SectionTitle("MEME MACHINE — POST PICTURES ON A SCHEDULE")

    if (state.memeNotification != null) {
        SectionCard {
            Text("⚠ ${state.memeNotification}", fontFamily = FontFamily.Monospace, color = WarnAmber, fontSize = 12.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onClearNotification) { Text("Dismiss", fontSize = 11.sp) }
            }
        }
        Spacer(Modifier.height(8.dp))
    }

    SectionCard {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = enabled, onCheckedChange = { enabled = it })
            Text("Enabled", color = TextPrimary, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
            Text("·", color = TextMute, fontSize = 12.sp)
            Text("Posted: ${cfg.postedCount}", color = TextDim, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
            Text("·", color = TextMute, fontSize = 12.sp)
            Text("Queue: ${cfg.queue.size}", color = TextDim, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
        }
        Spacer(Modifier.height(10.dp))
        Text("Posting days", color = TextDim, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
        Spacer(Modifier.height(4.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat").forEachIndexed { dayIdx, label ->
                val selected = (daysMask shr dayIdx) and 1 == 1
                OutlinedButton(onClick = {
                    daysMask = if (selected) daysMask and (1 shl dayIdx).inv() else daysMask or (1 shl dayIdx)
                }) {
                    Text(label, fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = if (selected) AccentBony else TextDim)
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = startText,
                onValueChange = { startText = it },
                modifier = Modifier.width(110.dp),
                singleLine = true,
                label = { Text("Window start") },
            )
            OutlinedTextField(
                value = endText,
                onValueChange = { endText = it },
                modifier = Modifier.width(110.dp),
                singleLine = true,
                label = { Text("Window end") },
            )
            OutlinedTextField(
                value = countText,
                onValueChange = { countText = it.filter(Char::isDigit).take(3) },
                modifier = Modifier.width(90.dp),
                singleLine = true,
                label = { Text("Posts / day") },
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = {
                val picked = pickLocalFiles("Add Images to Meme Machine Queue")
                if (picked.isNotEmpty()) onAddImages(picked)
            }) { Text("Add images…", fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
            OutlinedButton(onClick = onClearQueue, enabled = cfg.queue.isNotEmpty()) { Text("Clear queue", fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = DangerCoral) }
            Button(onClick = {
                val start = parseHM(startText) ?: 420
                val end = parseHM(endText) ?: 1140
                val count = countText.toIntOrNull()?.coerceIn(1, 20) ?: 4
                onSave(
                    cfg.copy(
                        enabled = enabled,
                        caption = caption.trim(),
                        hashtags = hashtagsText.split(",", " ").map { it.trim().removePrefix("#") }.filter { it.isNotEmpty() }.distinct(),
                        daysMask = daysMask,
                        windowStartMinute = start,
                        windowEndMinute = end,
                        countPerDay = count,
                    )
                )
            }, colors = ButtonDefaults.buttonColors(containerColor = AccentBony, contentColor = BgDark)) { Text("Save", fontFamily = FontFamily.Monospace) }
        }
        Spacer(Modifier.height(10.dp))
        OutlinedTextField(value = caption, onValueChange = { caption = it }, modifier = Modifier.fillMaxWidth(), singleLine = true, label = { Text("Caption (optional)") })
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(value = hashtagsText, onValueChange = { hashtagsText = it }, modifier = Modifier.fillMaxWidth(), singleLine = true, label = { Text("Hashtags (comma separated)") })
        Spacer(Modifier.height(8.dp))
        Text("Download queue (${cfg.queue.size})", color = TextDim, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
        cfg.queue.forEachIndexed { idx, ref ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("${idx + 1}. $ref", color = TextPrimary, fontFamily = FontFamily.Monospace, fontSize = 11.sp, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                OutlinedButton(onClick = { onRemoveImage(idx) }) { Text("Remove", fontSize = 10.sp, color = DangerCoral) }
            }
            Spacer(Modifier.height(4.dp))
        }
        if (cfg.queue.isEmpty()) {
            Text("Queue is empty — the machine will stop posting and notify you.", color = TextMute, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
        }
    }
}

private fun formatHM(minutes: Int): String = "%02d:%02d".format(minutes / 60, minutes % 60)

private fun parseHM(text: String): Int? {
    val parts = text.split(":")
    if (parts.size != 2) return null
    val h = parts[0].toIntOrNull() ?: return null
    val m = parts[1].toIntOrNull() ?: return null
    if (h !in 0..23 || m !in 0..59) return null
    return h * 60 + m
}

private fun pickLocalFiles(title: String): List<java.io.File> {
    val chooser = javax.swing.JFileChooser().apply {
        this.dialogTitle = title
        isMultiSelectionEnabled = true
    }
    return if (chooser.showOpenDialog(null) == javax.swing.JFileChooser.APPROVE_OPTION && chooser.selectedFiles != null) {
        chooser.selectedFiles.toList()
    } else {
        emptyList()
    }
}

@Composable
private fun NoteComposerSection(
    isDms: Boolean,
    notes: List<DesktopScheduledNoteRecord>,
    onCompose: (String, String, String, String, Boolean, List<String>, Boolean, Long, Boolean) -> Unit,
    onPublishNow: (String) -> Unit,
    onCancel: (String) -> Unit,
    onDelete: (String) -> Unit,
) {
    var content by remember { mutableStateOf("") }
    var mediaUrls by remember { mutableStateOf("") }
    var cw by remember { mutableStateOf("") }
    var hashtags by remember { mutableStateOf("") }
    var delayMin by remember { mutableStateOf("60") }
    var pollOn by remember { mutableStateOf(false) }
    var pollOpt1 by remember { mutableStateOf("") }
    var pollOpt2 by remember { mutableStateOf("") }
    var pollOpt3 by remember { mutableStateOf("") }
    var pollMulti by remember { mutableStateOf(false) }

    SectionTitle(if (isDms) "COMPOSE DEAD MAN'S SWITCH NOTE" else "COMPOSE SCHEDULED NOTE")
    OutlinedTextField(value = content, onValueChange = { content = it }, modifier = Modifier.fillMaxWidth(), minLines = 3, label = { Text("Note content") })
    Spacer(Modifier.height(6.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(value = mediaUrls, onValueChange = { mediaUrls = it }, modifier = Modifier.weight(2f), singleLine = true, label = { Text("Blossom media URL(s)") })
        OutlinedTextField(value = cw, onValueChange = { cw = it }, modifier = Modifier.weight(1f), singleLine = true, label = { Text("Content Warning") })
        OutlinedTextField(value = hashtags, onValueChange = { hashtags = it }, modifier = Modifier.weight(1f), singleLine = true, label = { Text("Hashtags") })
        if (!isDms) OutlinedTextField(value = delayMin, onValueChange = { delayMin = it }, modifier = Modifier.width(110.dp), singleLine = true, label = { Text("Delay (m)") })
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Checkbox(checked = pollOn, onCheckedChange = { pollOn = it })
        Text("NIP-88 Poll", color = TextDim, fontSize = 12.sp)
        if (pollOn) { Checkbox(checked = pollMulti, onCheckedChange = { pollMulti = it }); Text("Multiple choice", color = TextDim, fontSize = 12.sp) }
    }
    if (pollOn) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(value = pollOpt1, onValueChange = { pollOpt1 = it }, modifier = Modifier.weight(1f), singleLine = true, label = { Text("Option 1") })
            OutlinedTextField(value = pollOpt2, onValueChange = { pollOpt2 = it }, modifier = Modifier.weight(1f), singleLine = true, label = { Text("Option 2") })
            OutlinedTextField(value = pollOpt3, onValueChange = { pollOpt3 = it }, modifier = Modifier.weight(1f), singleLine = true, label = { Text("Option 3 (opt)") })
        }
        Spacer(Modifier.height(6.dp))
    }
    Button(onClick = { onCompose(content, mediaUrls, cw, hashtags, pollOn, listOf(pollOpt1, pollOpt2, pollOpt3).filter { it.isNotBlank() }, pollMulti, delayMin.toLongOrNull() ?: 60L, isDms); content = ""; mediaUrls = ""; cw = ""; hashtags = ""; pollOpt1 = ""; pollOpt2 = ""; pollOpt3 = "" }, colors = ButtonDefaults.buttonColors(containerColor = AccentBony, contentColor = BgDark)) {
        Text(if (isDms) "Queue DMS Note" else "Schedule Note", fontFamily = FontFamily.Monospace)
    }

    Spacer(Modifier.height(14.dp))
    notes.forEach { n ->
        SectionCard {
            val whenStr = if (n.isDms) "Fires on DMS expiry" else "Scheduled: ${TimeFmt.format(Instant.ofEpochSecond(n.scheduledForSec))}"
            Text("[${n.status}] $whenStr" + if (n.pollEnabled) " · POLL" else "", fontFamily = FontFamily.Monospace, color = if (n.status == DesktopScheduledNoteRecord.STATUS_PUBLISHED) AccentBony else TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            Text(n.content.take(240), color = TextPrimary, fontSize = 13.sp)
            n.publishedEventId?.let { Text("Event ID: $it", fontFamily = FontFamily.Monospace, color = AccentBony, fontSize = 11.sp) }
            n.lastError?.let { Text("Error: $it", fontFamily = FontFamily.Monospace, color = DangerCoral, fontSize = 11.sp) }
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (n.status != DesktopScheduledNoteRecord.STATUS_PUBLISHED) Button(onClick = { onPublishNow(n.id) }, colors = ButtonDefaults.buttonColors(containerColor = AccentBony, contentColor = BgDark)) { Text("Publish Now", fontSize = 11.sp) }
                if (n.status == DesktopScheduledNoteRecord.STATUS_PENDING) OutlinedButton(onClick = { onCancel(n.id) }) { Text("Cancel", fontSize = 11.sp) }
                OutlinedButton(onClick = { onDelete(n.id) }) { Text("Delete", fontSize = 11.sp) }
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun SettingsTab(
    state: DesktopAppStateData,
    onGenerateAccount: (String) -> Unit,
    onImportNsec: (String, String) -> Unit,
    onSelectAccount: (String) -> Unit,
    onCopyNpub: (String) -> Unit,
    onCopyNsec: (String) -> Unit,
    onSelfSign: (String) -> Unit,
    onRemoveAccount: (String) -> Unit,
    onAddRelay: (String) -> Unit,
    onRemoveRelay: (String) -> Unit,
    onResetRelays: () -> Unit,
    onAddBlossom: (String) -> Unit,
    onSetDefaultBlossom: (String) -> Unit,
    onRemoveBlossom: (String) -> Unit,
    onPublishBlossomList: () -> Unit,
    onSaveTor: (Boolean, String, Int) -> Unit,
    onProbeTor: () -> Unit,
    onSetPin: (String) -> Unit,
    onClearPin: () -> Unit,
    onSaveDecoy: (String, String) -> Unit,
    onDeleteDecoy: (String) -> Unit,
    onDuressWipe: () -> Unit,
) {
    var acctLabel by remember { mutableStateOf("") }
    var importKey by remember { mutableStateOf("") }
    var relayInput by remember { mutableStateOf("") }
    var blossomInput by remember { mutableStateOf("") }
    var torReq by remember(state.security.torRequired) { mutableStateOf(state.security.torRequired) }
    var torHost by remember(state.security.customTorHost) { mutableStateOf(state.security.customTorHost) }
    var torPort by remember(state.security.customTorPort) { mutableStateOf(state.security.customTorPort.toString()) }
    var pinInput by remember { mutableStateOf("") }
    var decoyTitle by remember { mutableStateOf("") }
    var decoyBody by remember { mutableStateOf("") }

    SettingsSection(
        title = "ACCOUNTS & ENCRYPTED KEY VAULT",
        summary = "${state.accounts.size} account(s)" + (if (state.accounts.isNotEmpty()) " · active: ${state.accounts.firstOrNull { it.pubkeyHex == state.activePubkeyHex }?.label?.ifBlank { "unnamed" } ?: "unnamed"}" else ""),
    ) {
        if (state.accounts.isNotEmpty()) {
            val activeIndex = state.accounts.indexOfFirst { it.pubkeyHex == state.activePubkeyHex }
            SettingsDropdown(
                label = "Active account",
                options = state.accounts.map { a -> a.label.ifBlank { a.npub.take(20) + "…" } },
                selected = if (activeIndex >= 0) state.accounts[activeIndex].label.ifBlank { state.accounts[activeIndex].npub.take(20) + "…" } else "",
                onSelect = { onSelectAccount(state.accounts[it].pubkeyHex) },
                modifier = Modifier.width(320.dp),
            )
            Spacer(Modifier.height(8.dp))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(value = acctLabel, onValueChange = { acctLabel = it }, modifier = Modifier.weight(1f), singleLine = true, placeholder = { Text("Account label (optional)") })
            Button(onClick = { onGenerateAccount(acctLabel); acctLabel = "" }, colors = ButtonDefaults.buttonColors(containerColor = AccentBony, contentColor = BgDark)) { Text("Generate Keypair", fontFamily = FontFamily.Monospace) }
        }
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(value = importKey, onValueChange = { importKey = it }, modifier = Modifier.weight(1f), singleLine = true, placeholder = { Text("Import nsec1… or 64-hex private key") })
            OutlinedButton(onClick = { onImportNsec(importKey, acctLabel); importKey = ""; acctLabel = "" }) { Text("Import Key", fontFamily = FontFamily.Monospace) }
        }
        Spacer(Modifier.height(8.dp))
        state.accounts.forEach { a ->
            val active = a.pubkeyHex == state.activePubkeyHex
            SectionCard {
                Text("${a.label} ${if (active) "[ACTIVE]" else ""}", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, color = if (active) AccentBony else TextPrimary)
                Text(a.npub, fontFamily = FontFamily.Monospace, color = TextDim, fontSize = 11.sp)
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!active) OutlinedButton(onClick = { onSelectAccount(a.pubkeyHex) }) { Text("Use", fontSize = 11.sp) }
                    OutlinedButton(onClick = { onCopyNpub(a.npub) }) { Text("Copy npub", fontSize = 11.sp) }
                    OutlinedButton(onClick = { onCopyNsec(a.pubkeyHex) }) { Text("Copy nsec", fontSize = 11.sp) }
                    OutlinedButton(onClick = { onSelfSign(a.pubkeyHex) }) { Text("Schnorr Check", fontSize = 11.sp) }
                    OutlinedButton(onClick = { onRemoveAccount(a.pubkeyHex) }) { Text("Remove", fontSize = 11.sp, color = DangerCoral) }
                }
            }
            Spacer(Modifier.height(6.dp))
        }
    }

    SettingsSection(
        title = "NOSTR RELAYS",
        summary = "${state.relays.size} relay(s)",
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(value = relayInput, onValueChange = { relayInput = it }, modifier = Modifier.weight(1f), singleLine = true, placeholder = { Text("wss://relay.damus.io") })
            Button(onClick = { onAddRelay(relayInput); relayInput = "" }, colors = ButtonDefaults.buttonColors(containerColor = AccentBony, contentColor = BgDark)) { Text("Add") }
            OutlinedButton(onClick = onResetRelays) { Text("Reset Defaults") }
        }
        Spacer(Modifier.height(6.dp))
        state.relays.forEach { r ->
            Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(r, fontFamily = FontFamily.Monospace, color = TextPrimary, fontSize = 12.sp)
                OutlinedButton(onClick = { onRemoveRelay(r) }) { Text("Remove", fontSize = 11.sp) }
            }
        }
    }

    SettingsSection(
        title = "BLOSSOM SERVERS",
        summary = "${state.blossomServers.size} server(s)" + (if (state.defaultBlossomServer.isNotBlank()) " · default: ${state.defaultBlossomServer}" else ""),
    ) {
        if (state.blossomServers.isNotEmpty()) {
            SettingsDropdown(
                label = "Default upload server",
                options = state.blossomServers,
                selected = state.defaultBlossomServer,
                onSelect = { onSetDefaultBlossom(state.blossomServers[it]) },
                modifier = Modifier.width(320.dp),
            )
            Spacer(Modifier.height(8.dp))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(value = blossomInput, onValueChange = { blossomInput = it }, modifier = Modifier.weight(1f), singleLine = true, placeholder = { Text("https://blossom.primal.net") })
            Button(onClick = { onAddBlossom(blossomInput); blossomInput = "" }, colors = ButtonDefaults.buttonColors(containerColor = AccentBony, contentColor = BgDark)) { Text("Add") }
            OutlinedButton(onClick = onPublishBlossomList) { Text("Publish BUD-03 (10063)", fontSize = 11.sp) }
        }
        Spacer(Modifier.height(6.dp))
        state.blossomServers.forEach { srv ->
            val isDef = srv == state.defaultBlossomServer
            Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(srv + if (isDef) " [DEFAULT]" else "", fontFamily = FontFamily.Monospace, color = if (isDef) AccentBony else TextPrimary, fontSize = 12.sp)
                OutlinedButton(onClick = { onRemoveBlossom(srv) }) { Text("Remove", fontSize = 11.sp) }
            }
        }
    }

    SettingsSection(
        title = "TOR PROXY & KILL-SWITCH",
        summary = if (state.security.torRequired) "Required · ${state.security.customTorHost}:${state.security.customTorPort}" else "Optional · ${state.security.customTorHost}:${state.security.customTorPort}",
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            SettingsDropdown(
                label = "Require Tor (fail-closed kill-switch)",
                options = listOf("Optional", "Required"),
                selected = if (torReq) "Required" else "Optional",
                onSelect = { torReq = it == 1 },
                modifier = Modifier.width(180.dp),
            )
            OutlinedTextField(value = torHost, onValueChange = { torHost = it }, modifier = Modifier.width(130.dp), singleLine = true, label = { Text("Host") })
            OutlinedTextField(value = torPort, onValueChange = { torPort = it }, modifier = Modifier.width(90.dp), singleLine = true, label = { Text("Port") })
            Button(onClick = { onSaveTor(torReq, torHost, torPort.toIntOrNull() ?: 9050) }, colors = ButtonDefaults.buttonColors(containerColor = AccentBony, contentColor = BgDark)) { Text("Save Tor") }
            OutlinedButton(onClick = onProbeTor) { Text("Probe Local Tor") }
        }
    }

    SettingsSection(
        title = "SECURITY: PIN LOCK, DECOY NOTES & DURESS WIPE",
        summary = if (state.security.pinEnabled) "PIN set · ${state.security.decoyNotes.size} decoy note(s)" else "No PIN · ${state.security.decoyNotes.size} decoy note(s)",
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(value = pinInput, onValueChange = { pinInput = it }, modifier = Modifier.width(180.dp), singleLine = true, placeholder = { Text("New PIN (4+ chars)") })
            Button(onClick = { onSetPin(pinInput); pinInput = "" }, colors = ButtonDefaults.buttonColors(containerColor = AccentBony, contentColor = BgDark)) { Text("Set PIN") }
            if (state.security.pinEnabled) OutlinedButton(onClick = onClearPin) { Text("Clear PIN") }
            Spacer(Modifier.width(16.dp))
            OutlinedButton(onClick = onDuressWipe) { Text("DURESS WIPE ALL", color = DangerCoral, fontFamily = FontFamily.Monospace) }
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(value = decoyTitle, onValueChange = { decoyTitle = it }, modifier = Modifier.weight(1f), singleLine = true, placeholder = { Text("Decoy note title") })
            OutlinedTextField(value = decoyBody, onValueChange = { decoyBody = it }, modifier = Modifier.weight(2f), singleLine = true, placeholder = { Text("Decoy note body") })
            OutlinedButton(onClick = { onSaveDecoy(decoyTitle, decoyBody); decoyTitle = ""; decoyBody = "" }) { Text("Add Decoy") }
        }
        state.security.decoyNotes.forEach { d ->
            Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("${d.title}: ${d.body.take(80)}", color = TextDim, fontSize = 12.sp)
                OutlinedButton(onClick = { onDeleteDecoy(d.id) }) { Text("Delete", fontSize = 11.sp) }
            }
        }
    }
}

@Composable
private fun SettingsSection(
    title: String,
    summary: String,
    content: @Composable () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Surface(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        color = CardDark,
        shape = RoundedCornerShape(10.dp),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(title, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, color = AccentBony, fontSize = 13.sp)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(summary, color = TextDim, fontSize = 11.sp)
                    Spacer(Modifier.width(8.dp))
                    Text(if (expanded) "▼" else "▶", color = AccentBony, fontSize = 12.sp)
                }
            }
            if (expanded) {
                Spacer(Modifier.height(10.dp))
                content()
            }
        }
    }
}

@Composable
private fun SettingsDropdown(
    label: String,
    options: List<String>,
    selected: String,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    Column(modifier = modifier) {
        Text(label, fontFamily = FontFamily.Monospace, color = TextDim, fontSize = 11.sp)
        Spacer(Modifier.height(2.dp))
        Box {
            OutlinedTextField(
                value = selected,
                onValueChange = {},
                readOnly = true,
                singleLine = true,
                trailingIcon = { Text(if (expanded) "▴" else "▾", fontFamily = FontFamily.Monospace, color = TextDim, fontSize = 12.sp) },
                modifier = Modifier.fillMaxWidth(),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = BorderDark,
                    unfocusedBorderColor = BorderDark,
                ),
            )
            // A read-only text field handles pointer input itself, so a click
            // handler on the field never runs on the desktop UI and the menu
            // could not be opened. An invisible layer above the field owns
            // the click instead.
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .clickable { expanded = true },
            )
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                options.forEachIndexed { index, option ->
                    DropdownMenuItem(
                        text = { Text(option, fontFamily = FontFamily.Monospace, fontSize = 12.sp) },
                        onClick = { onSelect(index); expanded = false },
                    )
                }
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, fontFamily = FontFamily.Monospace, color = AccentBony, fontSize = 13.sp, fontWeight = FontWeight.Bold)
    Spacer(Modifier.height(8.dp))
}

@Composable
private fun SectionCard(content: @Composable () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth().background(CardDark, RoundedCornerShape(6.dp)).border(1.dp, BorderDark, RoundedCornerShape(6.dp)).padding(12.dp)) {
        content()
    }
}
