package social.tbone.ui.media.gallery

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import social.tbone.db.BlossomBlobEntity
import social.tbone.db.MediaFolderEntity
import social.tbone.media.BlossomLibrary
import social.tbone.media.LinkedAudioFormat
import social.tbone.media.LinkedAudioQuality
import social.tbone.media.LinkedMediaCommandBuilder
import social.tbone.media.LinkedMediaDownloadRequest
import social.tbone.media.LinkedMediaDownloadStage
import social.tbone.media.LinkedMediaDownloader
import social.tbone.media.LinkedMediaInfo
import social.tbone.media.LinkedMediaType
import social.tbone.media.LinkedVideoFormat
import social.tbone.media.LinkedVideoQuality
import social.tbone.media.MediaLayout
import social.tbone.media.MediaSort
import social.tbone.media.MediaSorter
import social.tbone.media.MediaThumbnailRepository
import social.tbone.media.SharedLinkBus
import social.tbone.media.UploadKind
import social.tbone.media.VideoUploadQuality
import social.tbone.media.blossom.BlossomServerUrl
import social.tbone.media.blossom.BlossomUploader
import social.tbone.media.blossom.UploadProgressTracker
import social.tbone.media.blossom.formatSpeed
import social.tbone.settings.AppSettings
import java.io.File
import javax.inject.Inject

/** UI state for the "Download Linked Media → Blossom" sheet inside the MEDIA tab. */
data class LinkedMediaUiState(
    val url: String = "",
    val info: LinkedMediaInfo? = null,
    val probing: Boolean = false,
    val mediaType: LinkedMediaType = LinkedMediaType.VIDEO,
    val videoFormat: LinkedVideoFormat = LinkedVideoFormat.MP4,
    val audioFormat: LinkedAudioFormat = LinkedAudioFormat.MP3,
    val videoQuality: LinkedVideoQuality = LinkedVideoQuality.MID,
    val audioQuality: LinkedAudioQuality = LinkedAudioQuality.MID,
    val selectedFormatId: String? = null,
    val stage: LinkedMediaDownloadStage = LinkedMediaDownloadStage.Idle,
    val updatingEngine: Boolean = false,
    val engineMessage: String? = null,
) {
    val isBusy: Boolean get() = stage.isBusy || probing
}

/** What the MEDIA tab renders. */
data class MediaUiState(
    val files: List<BlossomBlobEntity> = emptyList(),
    val sort: MediaSort = MediaSort.DATE,
    val descending: Boolean = true,
    val layout: MediaLayout = MediaLayout.GRID,
    /** The active account's media folders (local organising layer). */
    val folders: List<MediaFolderEntity> = emptyList(),
    /** Folder currently open; null = main media root. */
    val currentFolderId: Long? = null,
    /** Enabled Blossom servers (the upload target list). */
    val servers: List<String> = emptyList(),
    /** Server chosen for the next upload; null = default, then random failover. */
    val selectedServer: String? = null,
    /** True while Beaver Mode is on: auto uploads follow the published Blossom list. */
    val beaverMode: Boolean = false,
    /** How an upload without an explicit pick chooses its server ("beaver", "default" or "random"). */
    val autoServerLabel: String = "random",
    /** Non-null while an upload batch is running — the kind being uploaded. */
    val uploadingKind: UploadKind? = null,
    /** Files finished in the current batch, for "3 / 7" progress. */
    val uploadedInBatch: Int = 0,
    val batchSize: Int = 0,
    /** Percent progress of the file currently uploading (0–100); never drops across a server failover. */
    val uploadPercent: Int = 0,
    /** Transfer speed of the current upload, e.g. "3.4 MB/s"; empty until the first report. */
    val uploadSpeed: String = "",
    /** Row currently being deleted on its server. */
    val deletingId: Long? = null,
    /** True while probing & adding an external Blossom URL. */
    val addingLink: Boolean = false,
    /** Transient banner text (copy confirmations, upload results, errors). */
    val message: String? = null,
    val messageIsError: Boolean = false,
) {
    /**
     * Files shown in the current directory: at root (`currentFolderId == null`),
     * unfiled files appear beneath the folder list; inside a folder, only files
     * belonging to that folder appear.
     */
    val visibleFiles: List<BlossomBlobEntity>
        get() = if (currentFolderId == null) {
            files.filter { it.folderId == null }
        } else {
            files.filter { it.folderId == currentFolderId }
        }

    val currentFolder: MediaFolderEntity?
        get() = folders.firstOrNull { it.id == currentFolderId }

    val totalBytes: Long get() = visibleFiles.sumOf { it.size }
    val serverCount: Int get() = visibleFiles.map { it.server }.distinct().size
    val isEmpty: Boolean
        get() = visibleFiles.isEmpty() && (currentFolderId != null || folders.isEmpty())
    /** True when a folder is open but holds no files. */
    val isCurrentFolderEmpty: Boolean get() = visibleFiles.isEmpty() && currentFolderId != null
}

/**
 * Owns the MEDIA tab: the gallery, its sort/layout state, uploads and
 * server-side deletes.
 *
 * Uploads are the only way content enters the app — there is no composer and no
 * note publishing anywhere in T-Post — so a finished upload copies the Blossom
 * link straight to the clipboard, which is the whole "share to any Nostr
 * client" workflow.
 */
@HiltViewModel
class MediaGalleryViewModel @Inject constructor(
    private val library: BlossomLibrary,
    private val linkedDownloader: LinkedMediaDownloader,
    private val sharedLinkBus: SharedLinkBus,
    private val appSettings: AppSettings,
    private val thumbnailRepository: MediaThumbnailRepository,
    private val blossomUploader: BlossomUploader,
    @ApplicationContext private val context: Context,
) : ViewModel() {

    private val _uiState = MutableStateFlow(MediaUiState())
    val uiState: StateFlow<MediaUiState> = _uiState.asStateFlow()

    private val _downloadState = MutableStateFlow(LinkedMediaUiState())
    val downloadState: StateFlow<LinkedMediaUiState> = _downloadState.asStateFlow()

    /** Generated gallery thumbnails, keyed by blob row id. */
    private val _thumbnails = MutableStateFlow<Map<Long, File>>(emptyMap())
    val thumbnails: StateFlow<Map<Long, File>> = _thumbnails.asStateFlow()

    /** Blob rows whose thumbnail generation failed — UI falls back per category. */
    private val _thumbnailFailed = MutableStateFlow<Set<Long>>(emptySet())
    val thumbnailFailed: StateFlow<Set<Long>> = _thumbnailFailed.asStateFlow()

    private val thumbJobs = HashMap<Long, Job>()

    /** When a thumbnail last failed, so an offline failure is retried later instead of never. */
    private val thumbFailedAt = HashMap<Long, Long>()

    val pendingSharedUrl: StateFlow<String?> = sharedLinkBus.pendingUrl

    private var activeDownloadJob: Job? = null
    private var activeProbeJob: Job? = null

    init {
        viewModelScope.launch {
            combine(
                library.uploads,
                appSettings.mediaSort,
                appSettings.mediaSortDescending,
                appSettings.mediaLayout,
                library.folders,
            ) { files, sortId, descending, layoutId, folders ->
                val sort = MediaSort.fromId(sortId)
                GalleryView(
                    files = MediaSorter.apply(files, sort, descending),
                    sort = sort,
                    descending = descending,
                    layout = MediaLayout.fromId(layoutId),
                    folders = folders,
                )
            }.collect { view ->
                _uiState.update { state ->
                    // If the open folder vanished (deleted elsewhere), fall back to "all files".
                    val folderStillThere =
                        state.currentFolderId == null ||
                        view.folders.any { it.id == state.currentFolderId }
                    // Drop thumbnail entries for rows that no longer exist.
                    val liveIds = view.files.mapTo(HashSet()) { it.id }
                    _thumbnails.update { thumbs ->
                        if (thumbs.keys.all { it in liveIds }) thumbs else thumbs.filterKeys { it in liveIds }
                    }
                    _thumbnailFailed.update { failed ->
                        if (failed.all { it in liveIds }) failed else failed.filterTo(HashSet()) { it in liveIds }
                    }
                    thumbFailedAt.keys.removeAll { it !in liveIds }
                    state.copy(
                        files = view.files,
                        sort = view.sort,
                        descending = view.descending,
                        layout = view.layout,
                        folders = view.folders,
                        currentFolderId = state.currentFolderId?.takeIf { folderStillThere },
                    )
                }
            }
        }
        // The server picker follows upstream's Write tab: the local pool plus,
        // while Beaver Mode is on, the account's published servers — so any
        // single one can be picked to override the Settings rules for an upload.
        viewModelScope.launch {
            blossomUploader.serverChoices.collect { choices ->
                _uiState.update { state ->
                    // Never silently drop an explicit selection while the lists update.
                    val selected = state.selectedServer
                    val offered = if (selected != null && selected !in choices.servers) {
                        (choices.servers + selected).sorted()
                    } else {
                        choices.servers
                    }
                    state.copy(
                        servers = offered,
                        selectedServer = selected,
                        beaverMode = choices.beaverMode,
                        autoServerLabel = choices.autoLabel,
                    )
                }
            }
        }
    }

    // ── View state ───────────────────────────────────────────────────────────

    /** Picking the key that is already active flips the direction. */
    fun setSort(sort: MediaSort) {
        val state = _uiState.value
        val descending = if (state.sort == sort) !state.descending else sort.defaultDescending
        persistSort(sort, descending)
    }

    fun toggleDirection() {
        val state = _uiState.value
        persistSort(state.sort, !state.descending)
    }

    fun setLayout(layout: MediaLayout) {
        _uiState.update { it.copy(layout = layout) }
        viewModelScope.launch { appSettings.setMediaLayout(layout.id) }
    }

    fun setLayoutFromToggle() {
        setLayout(if (_uiState.value.layout == MediaLayout.GRID) MediaLayout.LIST else MediaLayout.GRID)
    }

    fun selectServer(server: String?) {
        _uiState.update { it.copy(message = null, selectedServer = server) }
    }

    fun clearMessage() {
        _uiState.update { it.copy(message = null, messageIsError = false) }
    }

    // ── Uploads ──────────────────────────────────────────────────────────────

    /**
     * Uploads [uris] one at a time. Failures do not abort the batch: each file is
     * independent, and the summary says exactly how many made it where.
     */
    fun upload(uris: List<Uri>, kind: UploadKind, videoQuality: VideoUploadQuality? = null) {
        if (uris.isEmpty()) return
        if (_uiState.value.uploadingKind != null) {
            _uiState.update { it.copy(message = "an upload is already running", messageIsError = true) }
            return
        }
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    uploadingKind = kind,
                    uploadedInBatch = 0,
                    batchSize = uris.size,
                    uploadPercent = 0,
                    uploadSpeed = "",
                    message = null,
                    messageIsError = false,
                )
            }
            val server = _uiState.value.selectedServer
            var done = 0
            val failures = mutableListOf<String>()
            var lastUrl: String? = null
            for (uri in uris) {
                // One tracker per file: the uploader may fail over to another
                // server mid-upload, and the percent must never move backwards.
                val tracker = UploadProgressTracker()
                val startedAtNanos = System.nanoTime()
                // Clear the previous file's percent/speed so the pill doesn't
                // show its leftover 100% while the next file's first report
                // is still on its way.
                _uiState.update { it.copy(uploadPercent = 0, uploadSpeed = "") }
                try {
                    val blob = library.upload(
                        uri = uri,
                        kind = kind,
                        server = server,
                        folderId = _uiState.value.currentFolderId,
                        videoQuality = if (kind == UploadKind.VIDEO) videoQuality else null,
                        onProgress = { sent, total ->
                            tracker.update(sent, total)
                            val elapsedSeconds = (System.nanoTime() - startedAtNanos) / 1_000_000_000.0
                            val speed = if (elapsedSeconds > 0.0) tracker.bytesSent / elapsedSeconds else 0.0
                            _uiState.update {
                                it.copy(
                                    uploadPercent = tracker.percent,
                                    uploadSpeed = formatSpeed(speed),
                                )
                            }
                        },
                    )
                    lastUrl = blob.url
                    done += 1
                    _uiState.update { it.copy(uploadedInBatch = done) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    val name = uri.lastPathSegment?.substringAfterLast('/') ?: "file"
                    failures += "$name: ${error.message ?: "upload failed"}"
                }
            }

            // The point of uploading is the link: hand it over immediately.
            if (lastUrl != null) copyToClipboard(lastUrl)

            val message = buildString {
                if (done > 0) {
                    append(
                        if (done == 1) "uploaded · link copied"
                        else "$done files uploaded · last link copied",
                    )
                }
                if (failures.isNotEmpty()) {
                    if (done > 0) append(" · ")
                    append(failures.joinToString(" | "))
                }
            }
            _uiState.update {
                it.copy(
                    uploadingKind = null,
                    uploadedInBatch = 0,
                    batchSize = 0,
                    uploadPercent = 0,
                    uploadSpeed = "",
                    message = message.ifBlank { null },
                    messageIsError = failures.isNotEmpty(),
                )
            }
        }
    }

    /** Adds an existing Blossom URL directly to the user's MEDIA gallery. */
    fun addBlossomLink(rawUrl: String, customName: String?, onAdded: () -> Unit) {
        if (_uiState.value.addingLink) return
        viewModelScope.launch {
            _uiState.update { it.copy(addingLink = true, message = null, messageIsError = false) }
            runCatching {
                library.addExternalLink(rawUrl, customName, folderId = _uiState.value.currentFolderId)
            }.onSuccess { blob ->
                _uiState.update {
                    it.copy(
                        addingLink = false,
                        message = "added ${blob.name} · ${hostOf(blob)}",
                        messageIsError = false,
                    )
                }
                onAdded()
            }.onFailure { error ->
                _uiState.update {
                    it.copy(
                        addingLink = false,
                        message = error.message ?: "could not add Blossom link",
                        messageIsError = true,
                    )
                }
            }
        }
    }

    // ── Files ────────────────────────────────────────────────────────────────

    fun copyLink(blob: BlossomBlobEntity) {
        copyToClipboard(blob.url)
        _uiState.update { it.copy(message = "link copied · ${hostOf(blob)}", messageIsError = false) }
    }

    fun copyHash(blob: BlossomBlobEntity) {
        copyToClipboard(blob.sha256)
        _uiState.update { it.copy(message = "sha256 copied", messageIsError = false) }
    }

    /**
     * Asks the server to delete the blob (BUD-02). The row only disappears when
     * the server confirms, so the gallery never lies about what is still there.
     */
    fun requestDelete(blob: BlossomBlobEntity) {
        if (_uiState.value.deletingId != null) return
        viewModelScope.launch {
            _uiState.update { it.copy(deletingId = blob.id, message = null, messageIsError = false) }
            var message = ""
            var isError = false
            try {
                library.requestDelete(blob)
                message = "deleted from ${hostOf(blob)}"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                message = error.message ?: "delete failed"
                isError = true
            }
            _uiState.update {
                it.copy(deletingId = null, message = message, messageIsError = isError)
            }
        }
    }

    /** Drops the row without touching the server — for blobs that are gone. */
    fun forget(blob: BlossomBlobEntity) {
        viewModelScope.launch {
            library.forget(blob)
            _uiState.update {
                it.copy(message = "removed from this list", messageIsError = false)
            }
        }
    }

    // ── Download Linked Media → Blossom ──────────────────────────────────────

    fun consumePendingSharedUrl(): String? = sharedLinkBus.consume()

    fun setDownloadUrl(raw: String) {
        _downloadState.update { state ->
            val changed = state.url != raw
            state.copy(
                url = raw,
                info = if (changed) null else state.info,
                selectedFormatId = if (changed) null else state.selectedFormatId,
                stage = if (state.stage is LinkedMediaDownloadStage.Error || state.stage is LinkedMediaDownloadStage.Done) {
                    LinkedMediaDownloadStage.Idle
                } else state.stage,
            )
        }
    }

    fun setDownloadMediaType(type: LinkedMediaType) {
        _downloadState.update { it.copy(mediaType = type, selectedFormatId = null) }
    }

    fun setDownloadVideoFormat(format: LinkedVideoFormat) {
        _downloadState.update { it.copy(videoFormat = format) }
    }

    fun setDownloadAudioFormat(format: LinkedAudioFormat) {
        _downloadState.update { it.copy(audioFormat = format) }
    }

    fun setDownloadVideoQuality(quality: LinkedVideoQuality) {
        _downloadState.update { it.copy(videoQuality = quality, selectedFormatId = null) }
    }

    fun setDownloadAudioQuality(quality: LinkedAudioQuality) {
        _downloadState.update { it.copy(audioQuality = quality, selectedFormatId = null) }
    }

    fun selectSpecificFormat(formatId: String?) {
        _downloadState.update { it.copy(selectedFormatId = formatId) }
    }

    fun resetDownloadSheet() {
        if (_downloadState.value.stage.isBusy) return
        activeProbeJob?.cancel()
        _downloadState.value = LinkedMediaUiState()
    }

    fun probeLinkedMedia(urlOverride: String? = null) {
        val raw = (urlOverride ?: _downloadState.value.url).trim()
        val extracted = LinkedMediaCommandBuilder.extractFirstUrl(raw)
        if (extracted == null) {
            _downloadState.update {
                it.copy(
                    probing = false,
                    stage = LinkedMediaDownloadStage.Error("Paste a valid http(s) media link"),
                )
            }
            return
        }
        activeProbeJob?.cancel()
        activeProbeJob = viewModelScope.launch {
            _downloadState.update {
                it.copy(
                    url = extracted,
                    probing = true,
                    info = null,
                    selectedFormatId = null,
                    stage = LinkedMediaDownloadStage.Probing("Fetching title & formats…"),
                )
            }
            runCatching {
                linkedDownloader.probe(extracted)
            }.onSuccess { info ->
                _downloadState.update {
                    it.copy(
                        probing = false,
                        info = info,
                        stage = LinkedMediaDownloadStage.Idle,
                    )
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                _downloadState.update {
                    it.copy(
                        probing = false,
                        stage = LinkedMediaDownloadStage.Error(
                            err.message?.take(220) ?: "Could not fetch media metadata",
                        ),
                    )
                }
            }
        }
    }

    /**
     * Downloads video or audio using yt-dlp + FFmpeg, then IMMEDIATELY uploads
     * the finished media file to Blossom, copies the Blossom URL to clipboard,
     * and cleans up temporary cache files.
     */
    fun startDownloadAndUpload(onCompleted: () -> Unit) {
        val dl = _downloadState.value
        if (dl.stage.isBusy) return
        val extracted = LinkedMediaCommandBuilder.extractFirstUrl(dl.url)
        if (extracted == null) {
            _downloadState.update {
                it.copy(stage = LinkedMediaDownloadStage.Error("Paste a valid http(s) media link"))
            }
            return
        }
        val preferredServer = _uiState.value.selectedServer
        val request = LinkedMediaDownloadRequest(
            url = extracted,
            mediaType = dl.mediaType,
            videoFormat = dl.videoFormat,
            audioFormat = dl.audioFormat,
            videoQuality = dl.videoQuality,
            audioQuality = dl.audioQuality,
            explicitFormatId = dl.selectedFormatId,
            explicitFormatHeight = dl.selectedFormatId?.let { id ->
                dl.info?.formats?.firstOrNull { it.formatId == id }?.height
            },
            targetBlossomServer = preferredServer,
        )

        activeProbeJob?.cancel()
        activeDownloadJob?.cancel()
        activeDownloadJob = viewModelScope.launch {
            _downloadState.update {
                it.copy(
                    url = extracted,
                    probing = false,
                    stage = LinkedMediaDownloadStage.Initializing("Preparing yt-dlp & FFmpeg…"),
                )
            }
            var downloadedWorkDir: java.io.File? = null
            try {
                val downloaded = linkedDownloader.download(
                    request = request,
                    knownTitle = _downloadState.value.info?.title,
                ) { progress, eta, detail ->
                    _downloadState.update {
                        it.copy(
                            stage = LinkedMediaDownloadStage.Downloading(
                                progressPercent = progress,
                                etaSeconds = eta,
                                detail = detail,
                            ),
                        )
                    }
                }
                downloadedWorkDir = downloaded.workDir

                _downloadState.update {
                    it.copy(
                        stage = LinkedMediaDownloadStage.UploadingToBlossom(
                            filename = downloaded.displayName,
                            server = preferredServer,
                        ),
                    )
                }
                val blob = library.uploadLocalFile(
                    file = downloaded.file,
                    displayName = downloaded.displayName,
                    mime = downloaded.mime,
                    extension = downloaded.extension,
                    preferredServer = preferredServer,
                    folderId = _uiState.value.currentFolderId,
                )
                copyToClipboard(blob.url)

                _downloadState.update {
                    it.copy(
                        stage = LinkedMediaDownloadStage.Done(
                            blossomUrl = blob.url,
                            filename = blob.name,
                            server = blob.server,
                        ),
                    )
                }
                _uiState.update {
                    it.copy(
                        message = "downloaded & uploaded ${blob.name} · link copied",
                        messageIsError = false,
                    )
                }
                onCompleted()
            } catch (cancelled: CancellationException) {
                _downloadState.update { it.copy(stage = LinkedMediaDownloadStage.Idle) }
                throw cancelled
            } catch (err: Exception) {
                _downloadState.update {
                    it.copy(
                        stage = LinkedMediaDownloadStage.Error(
                            err.message?.take(240) ?: "Download or Blossom upload failed",
                        ),
                    )
                }
            } finally {
                runCatching { downloadedWorkDir?.deleteRecursively() }
            }
        }
    }

    fun cancelLinkedDownload() {
        linkedDownloader.cancelActiveDownload()
        activeDownloadJob?.cancel()
        activeProbeJob?.cancel()
        _downloadState.update {
            it.copy(
                probing = false,
                stage = LinkedMediaDownloadStage.Idle,
            )
        }
    }

    fun updateYtDlpEngine() {
        if (_downloadState.value.updatingEngine || _downloadState.value.stage.isBusy) return
        viewModelScope.launch {
            _downloadState.update { it.copy(updatingEngine = true, engineMessage = "Updating yt-dlp…") }
            runCatching { linkedDownloader.updateEngine() }
                .onSuccess { msg ->
                    _downloadState.update { it.copy(updatingEngine = false, engineMessage = msg) }
                }
                .onFailure { err ->
                    _downloadState.update {
                        it.copy(
                            updatingEngine = false,
                            engineMessage = "Update failed: ${err.message?.take(120) ?: "unknown error"}",
                        )
                    }
                }
        }
    }

    // ── Folders ──────────────────────────────────────────────────────────────

    /** Opens a folder, or null for the main media root. */
    fun selectFolder(folderId: Long?) {
        if (_uiState.value.currentFolderId == folderId) return
        _uiState.update { it.copy(currentFolderId = folderId, message = null) }
    }

    /** Creates a folder; stays in the current view unless [openAfterCreate] is true. */
    fun createFolder(
        rawName: String,
        openAfterCreate: Boolean = false,
        onCreated: (Long) -> Unit = {},
    ) {
        viewModelScope.launch {
            runCatching { library.createFolder(rawName) }
                .onSuccess { id ->
                    _uiState.update {
                        it.copy(
                            currentFolderId = if (openAfterCreate) id else it.currentFolderId,
                            message = "folder \"${rawName.trim().take(64)}\" created",
                            messageIsError = false,
                        )
                    }
                    onCreated(id)
                }
                .onFailure { error ->
                    _uiState.update {
                        it.copy(
                            message = error.message ?: "could not create folder",
                            messageIsError = true,
                        )
                    }
                }
        }
    }

    /** Renames a folder; collisions surface as a message. */
    fun renameFolder(folderId: Long, rawName: String) {
        viewModelScope.launch {
            runCatching { library.renameFolder(folderId, rawName) }
                .onFailure { error ->
                    _uiState.update {
                        it.copy(message = error.message ?: "could not rename folder", messageIsError = true)
                    }
                }
        }
    }

    /** Deletes a folder; its files return to root. Nothing is removed from servers. */
    fun deleteFolder(folderId: Long) {
        viewModelScope.launch {
            val name = _uiState.value.folders.firstOrNull { it.id == folderId }?.name
            runCatching { library.deleteFolder(folderId) }
                .onSuccess {
                    _uiState.update {
                        it.copy(
                            currentFolderId = if (it.currentFolderId == folderId) null else it.currentFolderId,
                            message = "folder \"${name ?: ""}\" deleted · its files are back in media root",
                            messageIsError = false,
                        )
                    }
                }
                .onFailure { error ->
                    _uiState.update {
                        it.copy(message = error.message ?: "could not delete folder", messageIsError = true)
                    }
                }
        }
    }

    /** Moves a file into [folderId] (null = main media root, unfiled). */
    fun moveBlobToFolder(blob: BlossomBlobEntity, folderId: Long?) {
        if (blob.folderId == folderId) {
            _uiState.update { it.copy(message = "already there", messageIsError = false) }
            return
        }
        viewModelScope.launch {
            runCatching { library.moveBlobs(listOf(blob.id), folderId) }
                .onSuccess {
                    _uiState.update {
                        it.copy(message = "moved ${blob.name} → ${folderLabel(folderId)}", messageIsError = false)
                    }
                }
                .onFailure { error ->
                    _uiState.update {
                        it.copy(message = error.message ?: "could not move file", messageIsError = true)
                    }
                }
        }
    }

    /** Copies a file into [folderId] — a second index row; the server copy is untouched. */
    fun copyBlobToFolder(blob: BlossomBlobEntity, folderId: Long?) {
        if (blob.folderId == folderId) {
            _uiState.update { it.copy(message = "already in ${folderLabel(folderId)}", messageIsError = false) }
            return
        }
        viewModelScope.launch {
            runCatching { library.copyBlobsToFolder(listOf(blob.id), folderId) }
                .onSuccess { created ->
                    _uiState.update {
                        it.copy(
                            message = if (created > 0) {
                                "copied ${blob.name} → ${folderLabel(folderId)}"
                            } else {
                                "already in ${folderLabel(folderId)}"
                            },
                            messageIsError = false,
                        )
                    }
                }
                .onFailure { error ->
                    _uiState.update {
                        it.copy(message = error.message ?: "could not copy file", messageIsError = true)
                    }
                }
        }
    }

    private fun folderLabel(folderId: Long?): String {
        if (folderId == null) return "media (root)"
        return _uiState.value.folders.firstOrNull { it.id == folderId }?.name ?: "folder"
    }

    // ── Thumbnails ───────────────────────────────────────────────────────────

    /**
     * Asks for the gallery thumbnail of [blob] (tiny compressed image preview,
     * first video frame). No-op when already cached, in flight, or failed
     * recently; the result lands in [thumbnails] or the row in
     * [thumbnailFailed].
     *
     * Safe to call on every recomposition of a tile: a failed thumbnail is
     * retried once [THUMBNAIL_RETRY_MS] has passed, so a tile that failed while
     * offline recovers the next time it scrolls into view.
     */
    fun requestThumbnail(blob: BlossomBlobEntity) {
        if (!thumbnailRepository.isThumbSource(blob.mime, blob.name)) return
        if (_thumbnails.value.containsKey(blob.id)) return
        thumbFailedAt[blob.id]?.let { failedAt ->
            if (System.currentTimeMillis() - failedAt < THUMBNAIL_RETRY_MS) return
        }
        if (thumbJobs.containsKey(blob.id)) return
        thumbnailRepository.cachedThumbnail(blob)?.let { cached ->
            _thumbnails.update { it + (blob.id to cached) }
            return
        }
        // Registered before it runs: a job that finishes without suspending
        // must not leave a completed entry behind that blocks every later ask.
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                val file = thumbnailRepository.getOrGenerate(blob)
                if (file != null) {
                    _thumbnails.update { it + (blob.id to file) }
                    _thumbnailFailed.update { it - blob.id }
                    thumbFailedAt.remove(blob.id)
                } else {
                    thumbFailedAt[blob.id] = System.currentTimeMillis()
                    _thumbnailFailed.update { it + blob.id }
                }
            } finally {
                thumbJobs.remove(blob.id)
            }
        }
        thumbJobs[blob.id] = job
        job.start()
    }

    // ── internals ────────────────────────────────────────────────────────────

    private fun persistSort(sort: MediaSort, descending: Boolean) {
        _uiState.update { it.copy(sort = sort, descending = descending) }
        viewModelScope.launch { appSettings.setMediaSort(sort.id, descending) }
    }

    private fun hostOf(blob: BlossomBlobEntity): String =
        BlossomServerUrl.domain(blob.server).ifEmpty { blob.server }

    private fun copyToClipboard(text: String) {
        runCatching {
            val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
            clipboard.setPrimaryClip(ClipData.newPlainText("Blossom link", text))
        }
    }
}

/** How long a failed thumbnail waits before its tile may ask again. */
private const val THUMBNAIL_RETRY_MS = 60_000L

/** One emission of the gallery's (files + view state) combination. */
private data class GalleryView(
    val files: List<BlossomBlobEntity>,
    val sort: MediaSort,
    val descending: Boolean,
    val layout: MediaLayout,
    val folders: List<MediaFolderEntity>,
)
