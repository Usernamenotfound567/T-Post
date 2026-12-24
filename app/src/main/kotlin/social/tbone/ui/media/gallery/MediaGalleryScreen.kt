package social.tbone.ui.media.gallery

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.DriveFileMove
import androidx.compose.material.icons.automirrored.outlined.ViewList
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.request.ImageRequest
import kotlinx.coroutines.delay
import social.tbone.db.BlossomBlobEntity
import social.tbone.db.MediaFolderEntity
import social.tbone.media.FileKinds
import social.tbone.media.MediaFormat
import social.tbone.media.MediaLayout
import social.tbone.media.MediaSort
import social.tbone.media.UploadKind
import social.tbone.media.VideoUploadQuality
import social.tbone.ui.theme.BonyColors
import social.tbone.ui.theme.BonyType
import social.tbone.media.FileCategory
import social.tbone.ui.media.LocalVideoQuality
import social.tbone.ui.media.ImageViewer
import social.tbone.ui.media.VideoViewerDialog
import social.tbone.ui.theme.appBorder
import social.tbone.ui.theme.appCornerShape
import java.io.File

/**
 * The MEDIA tab — T-Post's whole point.
 *
 * A file manager for the Blossom servers you upload to: grid or list, sorted by
 * date / name / size / type / server, with a per-file menu that copies the blob
 * link (the thing you paste into any Nostr client) or asks the server to delete
 * it. The "+" button is the old compose screen, reduced to what T-Post actually
 * does: push bytes to Blossom, no event, no note.
 */
@Composable
fun MediaGalleryScreen(
    onOpenBlossomSettings: () -> Unit,
    viewModel: MediaGalleryViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val downloadState by viewModel.downloadState.collectAsStateWithLifecycle()
    val pendingSharedUrl by viewModel.pendingSharedUrl.collectAsStateWithLifecycle()
    val thumbnails by viewModel.thumbnails.collectAsStateWithLifecycle()
    val thumbnailFailed by viewModel.thumbnailFailed.collectAsStateWithLifecycle()
    val context = LocalContext.current

    var showUploadPanel by remember { mutableStateOf(false) }
    var showAddLinkDialog by remember { mutableStateOf(false) }
    var showDownloadLinkedSheet by remember { mutableStateOf(false) }
    var pendingKind by remember { mutableStateOf<UploadKind?>(null) }
    // Video quality for the next video picked (High/Mid/Low, bundled FFmpeg
    // two-pass 720p transcode) — same tiers the desktop app offers.
    var uploadVideoQuality by rememberSaveable { mutableStateOf(VideoUploadQuality.MID) }
    var deleteTarget by remember { mutableStateOf<BlossomBlobEntity?>(null) }
    var imagePreview by remember { mutableStateOf<String?>(null) }
    var videoPreview by remember { mutableStateOf<String?>(null) }
    // Folder management: long-press actions sheet, name dialog (create/rename),
    // delete confirmation, and the per-file move/copy target picker.
    var folderActionsTarget by remember { mutableStateOf<MediaFolderEntity?>(null) }
    var folderNameDialogMode by remember { mutableStateOf<FolderNameDialogMode?>(null) }
    var folderDeleteTarget by remember { mutableStateOf<MediaFolderEntity?>(null) }
    var folderPickerTarget by remember { mutableStateOf<Pair<BlossomBlobEntity, FolderPickMode>?>(null) }
    val videoQuality = LocalVideoQuality.current

    // System back inside an open folder returns to the main media root.
    BackHandler(enabled = state.currentFolderId != null) {
        viewModel.selectFolder(null)
    }

    // Sharing a link to T-Post automatically opens this tab and launches
    // "Download linked media" with the shared URL pre-filled and probed.
    LaunchedEffect(pendingSharedUrl) {
        val url = viewModel.consumePendingSharedUrl()
        if (url != null) {
            showUploadPanel = false
            showAddLinkDialog = false
            showDownloadLinkedSheet = true
            viewModel.setDownloadUrl(url)
            viewModel.probeLinkedMedia(url)
        }
    }

    // Tapping a file previews it if it is media, and copies the link otherwise —
    // the same "open" gesture a file manager has, tuned for a link-first app.
    val onOpenBlob: (BlossomBlobEntity) -> Unit = { blob ->
        when (FileKinds.categoryOf(blob.mime, blob.name)) {
            FileCategory.IMAGE -> imagePreview = blob.url
            FileCategory.VIDEO -> videoPreview = blob.url
            else -> viewModel.copyLink(blob)
        }
    }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        val kind = pendingKind
        pendingKind = null
        showUploadPanel = false
        if (!uris.isNullOrEmpty() && kind != null) viewModel.upload(uris, kind, uploadVideoQuality)
    }

    LaunchedEffect(state.message) {
        if (state.message != null) {
            delay(4_500)
            viewModel.clearMessage()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(BonyColors.Bg),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            MediaTopBar(
                state = state,
                onBackToRoot = { viewModel.selectFolder(null) },
                onNewFolder = { folderNameDialogMode = FolderNameDialogMode.Create },
                onToggleDirection = viewModel::toggleDirection,
                onPickSort = viewModel::setSort,
                onToggleLayout = viewModel::setLayoutFromToggle,
            )
            LibrarySummary(state = state)

            val visibleFolders = if (state.currentFolderId == null) state.folders else emptyList()

            Box(modifier = Modifier.weight(1f)) {
                when {
                    state.isEmpty -> EmptyLibrary(
                        onUpload = { showUploadPanel = true },
                        onNewFolder = if (state.currentFolderId == null) {
                            { folderNameDialogMode = FolderNameDialogMode.Create }
                        } else {
                            null
                        },
                        onBackToRoot = if (state.currentFolderId != null) {
                            { viewModel.selectFolder(null) }
                        } else {
                            null
                        },
                        folderEmpty = state.isCurrentFolderEmpty,
                        folderName = state.currentFolder?.name,
                    )

                    state.layout == MediaLayout.GRID -> MediaGrid(
                        folders = visibleFolders,
                        allFiles = state.files,
                        files = state.visibleFiles,
                        thumbnails = thumbnails,
                        thumbnailFailed = thumbnailFailed,
                        onOpenFolder = { folder -> viewModel.selectFolder(folder.id) },
                        onRenameFolder = { folder ->
                            folderNameDialogMode = FolderNameDialogMode.Rename(folder.id, folder.name)
                        },
                        onDeleteFolder = { folder -> folderDeleteTarget = folder },
                        onFolderLongClick = { folder -> folderActionsTarget = folder },
                        onRequestThumbnail = viewModel::requestThumbnail,
                        onOpenBlob = onOpenBlob,
                        onCopyLink = viewModel::copyLink,
                        onCopyHash = viewModel::copyHash,
                        onOpen = { url -> openUrl(context, url) },
                        onShare = { url -> shareUrl(context, url) },
                        onMoveToFolder = { blob -> folderPickerTarget = blob to FolderPickMode.MOVE },
                        onCopyToFolder = { blob -> folderPickerTarget = blob to FolderPickMode.COPY },
                        onDelete = { blob -> deleteTarget = blob },
                        onForget = viewModel::forget,
                    )

                    else -> MediaList(
                        folders = visibleFolders,
                        allFiles = state.files,
                        files = state.visibleFiles,
                        thumbnails = thumbnails,
                        thumbnailFailed = thumbnailFailed,
                        onOpenFolder = { folder -> viewModel.selectFolder(folder.id) },
                        onRenameFolder = { folder ->
                            folderNameDialogMode = FolderNameDialogMode.Rename(folder.id, folder.name)
                        },
                        onDeleteFolder = { folder -> folderDeleteTarget = folder },
                        onFolderLongClick = { folder -> folderActionsTarget = folder },
                        onRequestThumbnail = viewModel::requestThumbnail,
                        onOpenBlob = onOpenBlob,
                        onCopyLink = viewModel::copyLink,
                        onCopyHash = viewModel::copyHash,
                        onOpen = { url -> openUrl(context, url) },
                        onShare = { url -> shareUrl(context, url) },
                        onMoveToFolder = { blob -> folderPickerTarget = blob to FolderPickMode.MOVE },
                        onCopyToFolder = { blob -> folderPickerTarget = blob to FolderPickMode.COPY },
                        onDelete = { blob -> deleteTarget = blob },
                        onForget = viewModel::forget,
                    )
                }

                state.message?.let { message ->
                    MessageBanner(
                        message = message,
                        isError = state.messageIsError,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(horizontal = 12.dp, vertical = 84.dp),
                    )
                }

                state.uploadingKind?.let { kind ->
                    UploadProgressPill(
                        kind = kind,
                        done = state.uploadedInBatch,
                        total = state.batchSize,
                        percent = state.uploadPercent,
                        speed = state.uploadSpeed,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 84.dp),
                    )
                }

                UploadFab(
                    enabled = state.uploadingKind == null,
                    onClick = { showUploadPanel = true },
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 18.dp, bottom = 18.dp),
                )
            }
        }
    }

    if (showUploadPanel) {
        MediaUploadPanel(
            servers = state.servers,
            selectedServer = state.selectedServer,
            uploading = state.uploadingKind != null || downloadState.stage.isBusy,
            beaverMode = state.beaverMode,
            autoServerLabel = state.autoServerLabel,
            onSelectServer = viewModel::selectServer,
            onPickKind = { kind ->
                pendingKind = kind
                picker.launch(kind.pickerMimes)
            },
            videoQuality = uploadVideoQuality,
            onSelectVideoQuality = { uploadVideoQuality = it },
            onDownloadLinkedMedia = {
                showUploadPanel = false
                showDownloadLinkedSheet = true
            },
            onAddBlossomLink = {
                showUploadPanel = false
                showAddLinkDialog = true
            },
            onCreateFolder = if (state.currentFolderId == null) {
                {
                    showUploadPanel = false
                    folderNameDialogMode = FolderNameDialogMode.Create
                }
            } else {
                null
            },
            onManageServers = {
                showUploadPanel = false
                onOpenBlossomSettings()
            },
            onDismiss = { showUploadPanel = false },
        )
    }

    if (showDownloadLinkedSheet) {
        LinkedMediaDownloaderSheet(
            downloadState = downloadState,
            servers = state.servers,
            selectedServer = state.selectedServer,
            onUrlChange = viewModel::setDownloadUrl,
            onProbe = viewModel::probeLinkedMedia,
            onSelectMediaType = viewModel::setDownloadMediaType,
            onSelectVideoFormat = viewModel::setDownloadVideoFormat,
            onSelectAudioFormat = viewModel::setDownloadAudioFormat,
            onSelectVideoQuality = viewModel::setDownloadVideoQuality,
            onSelectAudioQuality = viewModel::setDownloadAudioQuality,
            onSelectSpecificFormat = viewModel::selectSpecificFormat,
            onSelectServer = viewModel::selectServer,
            onStartDownload = {
                viewModel.startDownloadAndUpload {
                    showDownloadLinkedSheet = false
                    viewModel.resetDownloadSheet()
                }
            },
            onCancelDownload = viewModel::cancelLinkedDownload,
            onUpdateEngine = viewModel::updateYtDlpEngine,
            onDismiss = {
                showDownloadLinkedSheet = false
                viewModel.resetDownloadSheet()
            },
        )
    }

    if (showAddLinkDialog) {
        AddBlossomLinkDialog(
            adding = state.addingLink,
            onDismiss = { if (!state.addingLink) showAddLinkDialog = false },
            onAdd = { url, name ->
                viewModel.addBlossomLink(url, name) {
                    showAddLinkDialog = false
                }
            },
        )
    }

    folderPickerTarget?.let { (blob, mode) ->
        FolderPickerDialog(
            blob = blob,
            mode = mode,
            folders = state.folders,
            onPick = { folderId ->
                folderPickerTarget = null
                if (mode == FolderPickMode.MOVE) viewModel.moveBlobToFolder(blob, folderId)
                else viewModel.copyBlobToFolder(blob, folderId)
            },
            onCreateFolderAndPick = { name ->
                folderPickerTarget = null
                viewModel.createFolder(name) { newId ->
                    if (mode == FolderPickMode.MOVE) viewModel.moveBlobToFolder(blob, newId)
                    else viewModel.copyBlobToFolder(blob, newId)
                }
            },
            onDismiss = { folderPickerTarget = null },
        )
    }

    folderNameDialogMode?.let { mode ->
        FolderNameDialog(
            mode = mode,
            onDismiss = { folderNameDialogMode = null },
            onConfirm = { name ->
                folderNameDialogMode = null
                if (mode is FolderNameDialogMode.Rename) viewModel.renameFolder(mode.id, name)
                else viewModel.createFolder(name)
            },
        )
    }

    folderDeleteTarget?.let { folder ->
        FolderDeleteDialog(
            folder = folder,
            onConfirm = {
                viewModel.deleteFolder(folder.id)
                folderDeleteTarget = null
            },
            onDismiss = { folderDeleteTarget = null },
        )
    }

    folderActionsTarget?.let { folder ->
        FolderActionsDialog(
            folderName = folder.name,
            onRename = {
                folderActionsTarget = null
                folderNameDialogMode = FolderNameDialogMode.Rename(folder.id, folder.name)
            },
            onDelete = {
                folderActionsTarget = null
                folderDeleteTarget = folder
            },
            onDismiss = { folderActionsTarget = null },
        )
    }

    imagePreview?.let { url ->
        ImageViewer(url = url, onClose = { imagePreview = null })
    }
    videoPreview?.let { url ->
        VideoViewerDialog(
            url = url,
            quality = videoQuality,
            onClose = { videoPreview = null },
        )
    }

    deleteTarget?.let { blob ->
        DeleteRequestDialog(
            blob = blob,
            onConfirm = {
                viewModel.requestDelete(blob)
                deleteTarget = null
            },
            onDismiss = { deleteTarget = null },
        )
    }
}

// ── Top bar + summary ────────────────────────────────────────────────────────

@Composable
private fun MediaTopBar(
    state: MediaUiState,
    onBackToRoot: () -> Unit,
    onNewFolder: () -> Unit,
    onToggleDirection: () -> Unit,
    onPickSort: (MediaSort) -> Unit,
    onToggleLayout: () -> Unit,
) {
    var sortMenu by remember { mutableStateOf(false) }
    val openFolder = state.currentFolder

    Column(modifier = Modifier.statusBarsPadding()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 8.dp, top = 10.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (openFolder != null) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .clickable { onBackToRoot() }
                        .padding(end = 8.dp, top = 2.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                        contentDescription = "back to media",
                        tint = BonyColors.Text,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = openFolder.name,
                        style = BonyType.title.copy(color = BonyColors.Text),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            } else {
                Text(
                    text = "media",
                    style = BonyType.title.copy(color = BonyColors.Text),
                    modifier = Modifier.weight(1f),
                )

                Box(
                    modifier = Modifier
                        .appBorder(1.dp, BonyColors.Rule)
                        .clickable { onNewFolder() }
                        .padding(horizontal = 7.dp, vertical = 5.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.CreateNewFolder,
                        contentDescription = "new folder",
                        tint = BonyColors.Accent,
                        modifier = Modifier.size(16.dp),
                    )
                }

                Spacer(Modifier.width(6.dp))
            }

            // Sort key + direction, as one control (like a file manager column header).
            Box {
                Row(
                    modifier = Modifier
                        .appBorder(1.dp, BonyColors.Rule)
                        .clickable { sortMenu = true }
                        .padding(horizontal = 8.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "${state.sort.label} ${if (state.descending) "↓" else "↑"}",
                        style = BonyType.tag.copy(color = BonyColors.TextDim),
                    )
                    Icon(
                        imageVector = Icons.Outlined.ArrowDropDown,
                        contentDescription = "sort order",
                        tint = BonyColors.TextMute,
                        modifier = Modifier.size(16.dp),
                    )
                }
                DropdownMenu(expanded = sortMenu, onDismissRequest = { sortMenu = false }) {
                    MediaSort.entries.forEach { sort ->
                        val active = sort == state.sort
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = if (active) {
                                        "${sort.label} ${if (state.descending) "↓" else "↑"}"
                                    } else {
                                        sort.label
                                    },
                                    style = BonyType.meta.copy(
                                        color = if (active) BonyColors.Accent else BonyColors.Text,
                                    ),
                                )
                            },
                            onClick = {
                                sortMenu = false
                                if (active) onToggleDirection() else onPickSort(sort)
                            },
                        )
                    }
                }
            }

            Spacer(Modifier.width(6.dp))

            Box(
                modifier = Modifier
                    .appBorder(1.dp, BonyColors.Rule)
                    .clickable { onToggleLayout() }
                    .padding(horizontal = 7.dp, vertical = 5.dp),
            ) {
                Icon(
                    imageVector = if (state.layout == MediaLayout.GRID) {
                        Icons.Outlined.GridView
                    } else {
                        Icons.AutoMirrored.Outlined.ViewList
                    },
                    contentDescription = "switch layout",
                    tint = BonyColors.TextDim,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
    Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(BonyColors.Rule))
}

@Composable
private fun LibrarySummary(state: MediaUiState) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val files = state.visibleFiles.size
        val summary = buildString {
            if (state.currentFolder != null) {
                append("in folder · ")
            } else if (state.folders.isNotEmpty()) {
                append(if (state.folders.size == 1) "1 folder" else "${state.folders.size} folders")
                append(" · ")
            }
            if (files == 0) {
                append(
                    when {
                        state.currentFolder != null -> "empty"
                        state.folders.isNotEmpty() -> "no root files"
                        else -> "no files"
                    },
                )
            } else {
                append(if (files == 1) "1 file" else "$files files")
                append(" · ")
                append(MediaFormat.bytes(state.totalBytes))
                if (state.serverCount > 1) {
                    append(" · ")
                    append("${state.serverCount} servers")
                }
            }
        }
        Text(
            text = summary,
            style = BonyType.metaDim.copy(color = BonyColors.TextMute),
        )
        Spacer(Modifier.weight(1f))
        Text(
            text = state.servers.size.let { if (it == 1) "1 server pool" else "$it server pool" },
            style = BonyType.metaDim.copy(color = BonyColors.TextMute),
        )
    }
}

@Composable
private fun ExplorerSectionHeader(
    label: String,
    showRule: Boolean = false,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = if (showRule) 6.dp else 0.dp, bottom = 2.dp),
    ) {
        if (showRule) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(BonyColors.Rule),
            )
            Spacer(Modifier.height(6.dp))
        }
        Text(
            text = label,
            style = BonyType.caption.copy(color = BonyColors.TextMute),
        )
    }
}

// ── Content: grid ────────────────────────────────────────────────────────────

@Composable
private fun MediaGrid(
    folders: List<MediaFolderEntity>,
    allFiles: List<BlossomBlobEntity>,
    files: List<BlossomBlobEntity>,
    thumbnails: Map<Long, File>,
    thumbnailFailed: Set<Long>,
    onOpenFolder: (MediaFolderEntity) -> Unit,
    onRenameFolder: (MediaFolderEntity) -> Unit,
    onDeleteFolder: (MediaFolderEntity) -> Unit,
    onFolderLongClick: (MediaFolderEntity) -> Unit,
    onRequestThumbnail: (BlossomBlobEntity) -> Unit,
    onOpenBlob: (BlossomBlobEntity) -> Unit,
    onCopyLink: (BlossomBlobEntity) -> Unit,
    onCopyHash: (BlossomBlobEntity) -> Unit,
    onOpen: (String) -> Unit,
    onShare: (String) -> Unit,
    onMoveToFolder: (BlossomBlobEntity) -> Unit,
    onCopyToFolder: (BlossomBlobEntity) -> Unit,
    onDelete: (BlossomBlobEntity) -> Unit,
    onForget: (BlossomBlobEntity) -> Unit,
) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = 118.dp),
        contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 96.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        if (folders.isNotEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }, key = "hdr_folders") {
                ExplorerSectionHeader("folders")
            }
            items(folders, key = { "folder_${it.id}" }) { folder ->
                val folderFiles = remember(allFiles, folder.id) {
                    allFiles.filter { it.folderId == folder.id }
                }
                FolderGridTile(
                    folder = folder,
                    fileCount = folderFiles.size,
                    totalBytes = folderFiles.sumOf { it.size },
                    onOpen = { onOpenFolder(folder) },
                    onRename = { onRenameFolder(folder) },
                    onDelete = { onDeleteFolder(folder) },
                    onLongClick = { onFolderLongClick(folder) },
                )
            }
            if (files.isNotEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }, key = "hdr_files") {
                    ExplorerSectionHeader("files", showRule = true)
                }
            }
        }

        items(files, key = { "file_${it.id}" }) { blob ->
            GridTile(
                blob = blob,
                thumbnails = thumbnails,
                thumbnailFailed = thumbnailFailed,
                onRequestThumbnail = onRequestThumbnail,
                onPreview = { onOpenBlob(blob) },
                onCopyLink = { onCopyLink(blob) },
                onCopyHash = { onCopyHash(blob) },
                onOpen = { onOpen(blob.url) },
                onShare = { onShare(blob.url) },
                onMoveToFolder = { onMoveToFolder(blob) },
                onCopyToFolder = { onCopyToFolder(blob) },
                onDelete = { onDelete(blob) },
                onForget = { onForget(blob) },
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FolderGridTile(
    folder: MediaFolderEntity,
    fileCount: Int,
    totalBytes: Long,
    onOpen: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onLongClick: () -> Unit,
) {
    val shape = appCornerShape(MaterialTheme.shapes.small)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .appBorder(1.dp, BonyColors.RuleStrong)
            .background(BonyColors.Surface)
            .combinedClickable(onClick = onOpen, onLongClick = onLongClick),
    ) {
        Box(modifier = Modifier.fillMaxWidth().aspectRatio(1f)) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(BonyColors.SurfaceAlt),
                contentAlignment = Alignment.Center,
            ) {
                FolderGlyph(size = 64.dp)
            }

            Text(
                text = "FOLDER",
                style = BonyType.caption.copy(color = BonyColors.Accent),
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(6.dp)
                    .background(BonyColors.Bg.copy(alpha = 0.78f), shape)
                    .padding(horizontal = 5.dp, vertical = 1.dp),
            )

            FolderOverflowMenu(
                onOpen = onOpen,
                onRename = onRename,
                onDelete = onDelete,
                modifier = Modifier.align(Alignment.TopEnd),
                onScrim = true,
            )
        }
        Column(modifier = Modifier.padding(horizontal = 7.dp, vertical = 5.dp)) {
            Text(
                text = folder.name,
                style = BonyType.meta.copy(color = BonyColors.Text),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val meta = buildString {
                append(
                    when (fileCount) {
                        0 -> "empty"
                        1 -> "1 file"
                        else -> "$fileCount files"
                    },
                )
                if (totalBytes > 0L) {
                    append(" · ")
                    append(MediaFormat.bytes(totalBytes))
                }
            }
            Text(
                text = meta,
                style = BonyType.metaDim.copy(color = BonyColors.TextMute),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun GridTile(
    blob: BlossomBlobEntity,
    thumbnails: Map<Long, File>,
    thumbnailFailed: Set<Long>,
    onRequestThumbnail: (BlossomBlobEntity) -> Unit,
    onPreview: () -> Unit,
    onCopyLink: () -> Unit,
    onCopyHash: () -> Unit,
    onOpen: () -> Unit,
    onShare: () -> Unit,
    onMoveToFolder: () -> Unit,
    onCopyToFolder: () -> Unit,
    onDelete: () -> Unit,
    onForget: () -> Unit,
) {
    val category = FileKinds.categoryOf(blob.mime, blob.name)
    val shape = appCornerShape(MaterialTheme.shapes.small)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .appBorder(1.dp, BonyColors.Rule)
            .background(BonyColors.Surface)
            .clickable { onPreview() },
    ) {
        Box(modifier = Modifier.fillMaxWidth().aspectRatio(1f)) {
            MediaThumbnail(
                blob = blob,
                thumbnails = thumbnails,
                thumbnailFailed = thumbnailFailed,
                onRequestThumbnail = onRequestThumbnail,
                modifier = Modifier.fillMaxSize(),
                glyphSize = 56.dp,
            )

            // Type badge, like a file-manager extension column.
            Text(
                text = category.label,
                style = BonyType.caption.copy(color = BonyColors.TextDim),
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(6.dp)
                    .background(BonyColors.Bg.copy(alpha = 0.78f), shape)
                    .padding(horizontal = 5.dp, vertical = 1.dp),
            )

            MediaOverflowMenu(
                blob = blob,
                onCopyLink = onCopyLink,
                onCopyHash = onCopyHash,
                onOpen = onOpen,
                onShare = onShare,
                onMoveToFolder = onMoveToFolder,
                onCopyToFolder = onCopyToFolder,
                onDelete = onDelete,
                onForget = onForget,
                modifier = Modifier.align(Alignment.TopEnd),
                onScrim = true,
            )
        }
        Column(modifier = Modifier.padding(horizontal = 7.dp, vertical = 5.dp)) {
            Text(
                text = blob.name,
                style = BonyType.meta.copy(color = BonyColors.Text),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "${MediaFormat.bytes(blob.size)} · ${MediaFormat.age(blob.createdAt)}",
                style = BonyType.metaDim.copy(color = BonyColors.TextMute),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

// ── Content: list ────────────────────────────────────────────────────────────

@Composable
private fun MediaList(
    folders: List<MediaFolderEntity>,
    allFiles: List<BlossomBlobEntity>,
    files: List<BlossomBlobEntity>,
    thumbnails: Map<Long, File>,
    thumbnailFailed: Set<Long>,
    onOpenFolder: (MediaFolderEntity) -> Unit,
    onRenameFolder: (MediaFolderEntity) -> Unit,
    onDeleteFolder: (MediaFolderEntity) -> Unit,
    onFolderLongClick: (MediaFolderEntity) -> Unit,
    onRequestThumbnail: (BlossomBlobEntity) -> Unit,
    onOpenBlob: (BlossomBlobEntity) -> Unit,
    onCopyLink: (BlossomBlobEntity) -> Unit,
    onCopyHash: (BlossomBlobEntity) -> Unit,
    onOpen: (String) -> Unit,
    onShare: (String) -> Unit,
    onMoveToFolder: (BlossomBlobEntity) -> Unit,
    onCopyToFolder: (BlossomBlobEntity) -> Unit,
    onDelete: (BlossomBlobEntity) -> Unit,
    onForget: (BlossomBlobEntity) -> Unit,
) {
    LazyColumn(
        contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        if (folders.isNotEmpty()) {
            item(key = "hdr_folders") {
                ExplorerSectionHeader("folders")
            }
            items(folders, key = { "folder_${it.id}" }) { folder ->
                val folderFiles = remember(allFiles, folder.id) {
                    allFiles.filter { it.folderId == folder.id }
                }
                FolderListRow(
                    folder = folder,
                    fileCount = folderFiles.size,
                    totalBytes = folderFiles.sumOf { it.size },
                    onOpen = { onOpenFolder(folder) },
                    onRename = { onRenameFolder(folder) },
                    onDelete = { onDeleteFolder(folder) },
                    onLongClick = { onFolderLongClick(folder) },
                )
            }
            if (files.isNotEmpty()) {
                item(key = "hdr_files") {
                    ExplorerSectionHeader("files", showRule = true)
                }
            }
        }

        items(files, key = { "file_${it.id}" }) { blob ->
            ListRow(
                blob = blob,
                thumbnails = thumbnails,
                thumbnailFailed = thumbnailFailed,
                onRequestThumbnail = onRequestThumbnail,
                onPreview = { onOpenBlob(blob) },
                onCopyLink = { onCopyLink(blob) },
                onCopyHash = { onCopyHash(blob) },
                onOpen = { onOpen(blob.url) },
                onShare = { onShare(blob.url) },
                onMoveToFolder = { onMoveToFolder(blob) },
                onCopyToFolder = { onCopyToFolder(blob) },
                onDelete = { onDelete(blob) },
                onForget = { onForget(blob) },
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FolderListRow(
    folder: MediaFolderEntity,
    fileCount: Int,
    totalBytes: Long,
    onOpen: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onLongClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .appBorder(1.dp, BonyColors.RuleStrong)
            .background(BonyColors.Surface)
            .combinedClickable(onClick = onOpen, onLongClick = onLongClick)
            .padding(start = 8.dp, end = 2.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FolderGlyph(size = 42.dp)
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = folder.name,
                style = BonyType.meta.copy(color = BonyColors.Text),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            val subtitle = buildString {
                append("folder · ")
                append(
                    when (fileCount) {
                        0 -> "empty"
                        1 -> "1 file"
                        else -> "$fileCount files"
                    },
                )
                if (totalBytes > 0L) {
                    append(" · ")
                    append(MediaFormat.bytes(totalBytes))
                }
            }
            Text(
                text = subtitle,
                style = BonyType.metaDim.copy(color = BonyColors.TextMute),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        FolderOverflowMenu(
            onOpen = onOpen,
            onRename = onRename,
            onDelete = onDelete,
        )
    }
}

@Composable
private fun FolderOverflowMenu(
    onOpen: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
    onScrim: Boolean = false,
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier = modifier) {
        Box(
            modifier = Modifier
                .then(
                    if (onScrim) {
                        Modifier
                            .padding(6.dp)
                            .background(BonyColors.Bg.copy(alpha = 0.72f), CircleShape)
                    } else {
                        Modifier
                    },
                )
                .clickable { expanded = true }
                .padding(horizontal = 6.dp, vertical = 6.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.MoreVert,
                contentDescription = "folder actions",
                tint = BonyColors.TextDim,
                modifier = Modifier.size(16.dp),
            )
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            FileMenuItem("open folder") { expanded = false; onOpen() }
            FileMenuItem("rename folder") { expanded = false; onRename() }
            FileMenuItem("delete folder", danger = true) { expanded = false; onDelete() }
        }
    }
}

@Composable
private fun ListRow(
    blob: BlossomBlobEntity,
    thumbnails: Map<Long, File>,
    thumbnailFailed: Set<Long>,
    onRequestThumbnail: (BlossomBlobEntity) -> Unit,
    onPreview: () -> Unit,
    onCopyLink: () -> Unit,
    onCopyHash: () -> Unit,
    onOpen: () -> Unit,
    onShare: () -> Unit,
    onMoveToFolder: () -> Unit,
    onCopyToFolder: () -> Unit,
    onDelete: () -> Unit,
    onForget: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .appBorder(1.dp, BonyColors.Rule)
            .background(BonyColors.Surface)
            .clickable { onPreview() }
            .padding(start = 8.dp, end = 2.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(42.dp)
                .clip(appCornerShape(MaterialTheme.shapes.small)),
            contentAlignment = Alignment.Center,
        ) {
            MediaThumbnail(
                blob = blob,
                thumbnails = thumbnails,
                thumbnailFailed = thumbnailFailed,
                onRequestThumbnail = onRequestThumbnail,
                modifier = Modifier.fillMaxSize(),
                glyphSize = 34.dp,
            )
        }
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = blob.name,
                style = BonyType.meta.copy(color = BonyColors.Text),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = buildString {
                    append(MediaFormat.bytes(blob.size))
                    append(" · ")
                    append(FileKinds.categoryOf(blob.mime, blob.name).label.lowercase())
                    append(" · ")
                    append(MediaFormat.age(blob.createdAt))
                    append(" · ")
                    append(MediaFormat.host(blob.server))
                },
                style = BonyType.metaDim.copy(color = BonyColors.TextMute),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        MediaOverflowMenu(
            blob = blob,
            onCopyLink = onCopyLink,
            onCopyHash = onCopyHash,
            onOpen = onOpen,
            onShare = onShare,
            onMoveToFolder = onMoveToFolder,
            onCopyToFolder = onCopyToFolder,
            onDelete = onDelete,
            onForget = onForget,
        )
    }
}

// ── Per-file menu ────────────────────────────────────────────────────────────

@Composable
private fun MediaOverflowMenu(
    blob: BlossomBlobEntity,
    onCopyLink: () -> Unit,
    onCopyHash: () -> Unit,
    onOpen: () -> Unit,
    onShare: () -> Unit,
    onMoveToFolder: () -> Unit,
    onCopyToFolder: () -> Unit,
    onDelete: () -> Unit,
    onForget: () -> Unit,
    modifier: Modifier = Modifier,
    onScrim: Boolean = false,
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier = modifier) {
        Box(
            modifier = Modifier
                .then(
                    if (onScrim) {
                        Modifier
                            .padding(6.dp)
                            .background(BonyColors.Bg.copy(alpha = 0.72f), CircleShape)
                    } else {
                        Modifier
                    },
                )
                .clickable { expanded = true }
                .padding(horizontal = 6.dp, vertical = 6.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.MoreVert,
                contentDescription = "file actions",
                tint = BonyColors.TextDim,
                modifier = Modifier.size(16.dp),
            )
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            FileMenuItem("copy link") { expanded = false; onCopyLink() }
            FileMenuItem("copy sha256") { expanded = false; onCopyHash() }
            FileMenuItem("share link…") { expanded = false; onShare() }
            FileMenuItem("open in browser") { expanded = false; onOpen() }
            FileMenuItem("move to folder…", icon = Icons.AutoMirrored.Outlined.DriveFileMove) { expanded = false; onMoveToFolder() }
            FileMenuItem("copy to folder…", icon = Icons.Outlined.ContentCopy) { expanded = false; onCopyToFolder() }
            FileMenuItem("request blossom delete", danger = true) { expanded = false; onDelete() }
            FileMenuItem("remove from this list") { expanded = false; onForget() }
        }
    }
}

@Composable
private fun FileMenuItem(
    label: String,
    danger: Boolean = false,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    onClick: () -> Unit,
) {
    DropdownMenuItem(
        text = {
            Text(
                text = label,
                style = BonyType.meta.copy(
                    color = if (danger) BonyColors.Danger else BonyColors.Text,
                ),
            )
        },
        leadingIcon = if (icon != null) {
            {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = BonyColors.TextMute,
                    modifier = Modifier.size(16.dp),
                )
            }
        } else {
            null
        },
        onClick = onClick,
    )
}

// ── Empty state, FAB, banners, dialogs ───────────────────────────────────────

@Composable
private fun EmptyLibrary(
    onUpload: () -> Unit,
    onNewFolder: (() -> Unit)? = null,
    onBackToRoot: (() -> Unit)? = null,
    folderEmpty: Boolean = false,
    folderName: String? = null,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        EmptyGalleryArt()
        Spacer(Modifier.height(16.dp))
        Text(
            text = when {
                folderEmpty && folderName != null -> "\"$folderName\" is empty"
                folderEmpty -> "this folder is empty"
                else -> "nothing on your servers yet"
            },
            style = BonyType.body.copy(color = BonyColors.Text),
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = if (folderEmpty) {
                "This folder is empty. Upload a file while it is open, or use move/copy to folder… from a file's ⋮ menu."
            } else {
                "Files you upload land here with a link you can paste into any Nostr client. Nothing is published as a note."
            },
            style = BonyType.metaDim.copy(color = BonyColors.TextMute),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
        Spacer(Modifier.height(18.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = "UPLOAD A FILE",
                style = BonyType.tag.copy(color = BonyColors.Accent),
                modifier = Modifier
                    .appBorder(1.dp, BonyColors.AccentDim)
                    .clickable { onUpload() }
                    .padding(horizontal = 16.dp, vertical = 9.dp),
            )
            if (onNewFolder != null) {
                Text(
                    text = "NEW FOLDER",
                    style = BonyType.tag.copy(color = BonyColors.TextDim),
                    modifier = Modifier
                        .appBorder(1.dp, BonyColors.RuleStrong)
                        .clickable { onNewFolder() }
                        .padding(horizontal = 16.dp, vertical = 9.dp),
                )
            }
            if (onBackToRoot != null) {
                Text(
                    text = "BACK TO MEDIA",
                    style = BonyType.tag.copy(color = BonyColors.TextDim),
                    modifier = Modifier
                        .appBorder(1.dp, BonyColors.RuleStrong)
                        .clickable { onBackToRoot() }
                        .padding(horizontal = 16.dp, vertical = 9.dp),
                )
            }
        }
    }
}

@Composable
private fun UploadFab(
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tint = if (enabled) BonyColors.Accent else BonyColors.TextMute
    Box(
        modifier = modifier
            .size(54.dp)
            .background(BonyColors.Bg.copy(alpha = 0.6f), CircleShape)
            .padding(3.dp)
            .clip(CircleShape)
            .background(if (enabled) BonyColors.Accent else BonyColors.SurfaceAlt, CircleShape)
            .clickable(enabled = enabled) { onClick() },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = Icons.Outlined.Add,
            contentDescription = "upload to blossom",
            tint = if (enabled) BonyColors.Bg else tint,
            modifier = Modifier.size(26.dp),
        )
    }
}

@Composable
private fun MessageBanner(
    message: String,
    isError: Boolean,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .appBorder(
                1.dp,
                if (isError) BonyColors.Danger else BonyColors.AccentDim,
            )
            .background(BonyColors.Surface)
            .padding(horizontal = 12.dp, vertical = 9.dp),
    ) {
        Text(
            text = message,
            style = BonyType.meta.copy(
                color = if (isError) BonyColors.Danger else BonyColors.Text,
            ),
        )
    }
}

@Composable
private fun UploadProgressPill(
    kind: UploadKind,
    done: Int,
    total: Int,
    percent: Int = 0,
    speed: String = "",
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .appBorder(1.dp, BonyColors.AccentDim)
            .background(BonyColors.Surface)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .background(BonyColors.Accent, CircleShape),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = buildString {
                append("uploading ${kind.label.lowercase()}")
                if (total > 1) append(" ${done + 1}/$total")
                if (percent > 0 || speed.isNotEmpty()) {
                    append(" — $percent%")
                    if (speed.isNotEmpty()) append(" · $speed")
                } else {
                    append("…")
                }
            },
            style = BonyType.meta.copy(color = BonyColors.TextDim),
        )
    }
}

@Composable
private fun AddBlossomLinkDialog(
    adding: Boolean,
    onDismiss: () -> Unit,
    onAdd: (url: String, customName: String?) -> Unit,
) {
    val context = LocalContext.current
    var urlInput by remember { mutableStateOf("") }
    var nameInput by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "add blossom link",
                style = BonyType.body.copy(color = BonyColors.Text),
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Paste an existing Blossom URL to track it as a file in your media library.",
                    style = BonyType.meta.copy(color = BonyColors.TextMute),
                )
                OutlinedTextField(
                    value = urlInput,
                    onValueChange = { urlInput = it },
                    enabled = !adding,
                    singleLine = true,
                    label = { Text("Blossom URL") },
                    placeholder = { Text("https://blossom.primal.net/<sha256>.jpg") },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    Text(
                        text = "paste from clipboard",
                        style = BonyType.caption.copy(color = BonyColors.Accent),
                        modifier = Modifier
                            .clickable(enabled = !adding) {
                                val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                                    as? android.content.ClipboardManager
                                val clip = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()?.trim()
                                if (!clip.isNullOrBlank()) urlInput = clip
                            }
                            .padding(vertical = 2.dp),
                    )
                }
                OutlinedTextField(
                    value = nameInput,
                    onValueChange = { nameInput = it },
                    enabled = !adding,
                    singleLine = true,
                    label = { Text("File name (optional)") },
                    placeholder = { Text("Leave blank to infer from URL") },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (adding) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            color = BonyColors.Accent,
                            strokeWidth = 2.dp,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "checking link metadata…",
                            style = BonyType.caption.copy(color = BonyColors.TextMute),
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !adding && urlInput.isNotBlank(),
                onClick = { onAdd(urlInput, nameInput.trim().takeIf { it.isNotEmpty() }) },
            ) {
                Text("add", color = BonyColors.Accent)
            }
        },
        dismissButton = {
            TextButton(enabled = !adding, onClick = onDismiss) {
                Text("cancel", color = BonyColors.TextMute)
            }
        },
    )
}

@Composable
private fun DeleteRequestDialog(
    blob: BlossomBlobEntity,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(BonyColors.Bg.copy(alpha = 0.88f))
            .clickable { onDismiss() },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 28.dp)
                .appBorder(1.dp, BonyColors.RuleStrong)
                .background(BonyColors.Surface)
                .clickable { /* consume: keep taps inside the panel */ }
                .padding(16.dp),
        ) {
            Text(
                text = "request delete",
                style = BonyType.body.copy(color = BonyColors.Text),
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = "Ask ${MediaFormat.host(blob.server)} to delete “${blob.name}”? The server can refuse, and any copy someone already saved stays where it is.",
                style = BonyType.meta.copy(color = BonyColors.TextDim),
            )
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "CANCEL",
                    style = BonyType.tag.copy(color = BonyColors.TextMute),
                    modifier = Modifier
                        .appBorder(1.dp, BonyColors.Rule)
                        .clickable { onDismiss() }
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                )
                Text(
                    text = "DELETE",
                    style = BonyType.tag.copy(color = BonyColors.Danger),
                    modifier = Modifier
                        .appBorder(1.dp, BonyColors.Danger)
                        .clickable { onConfirm() }
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                )
            }
        }
    }
}

// ── Folders ──────────────────────────────────────────────────────────────────

/** Per-file folder action picked in the overflow menu. */
private enum class FolderPickMode { MOVE, COPY }

/** What the folder-name dialog is for. */
private sealed interface FolderNameDialogMode {
    data object Create : FolderNameDialogMode
    data class Rename(val id: Long, val current: String) : FolderNameDialogMode
}

/** Rename/delete sheet for a long-pressed folder tile or row. */
@Composable
private fun FolderActionsDialog(
    folderName: String,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("\"$folderName\"", style = BonyType.body.copy(color = BonyColors.Text)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "rename",
                    style = BonyType.meta.copy(color = BonyColors.Text),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(appCornerShape(MaterialTheme.shapes.small))
                        .clickable { onRename() }
                        .padding(vertical = 9.dp, horizontal = 6.dp),
                )
                Text(
                    text = "delete folder",
                    style = BonyType.meta.copy(color = BonyColors.Danger),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(appCornerShape(MaterialTheme.shapes.small))
                        .clickable { onDelete() }
                        .padding(vertical = 9.dp, horizontal = 6.dp),
                )
                Text(
                    text = "deleting a folder never deletes files — they return to media root.",
                    style = BonyType.caption.copy(color = BonyColors.TextMute),
                    modifier = Modifier.padding(start = 6.dp, top = 4.dp, end = 6.dp),
                )
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("close", style = BonyType.tag.copy(color = BonyColors.TextMute))
            }
        },
    )
}

/** Create/rename folder name prompt. */
@Composable
private fun FolderNameDialog(
    mode: FolderNameDialogMode,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var name by remember(mode) {
        mutableStateOf(if (mode is FolderNameDialogMode.Rename) mode.current else "")
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = if (mode is FolderNameDialogMode.Create) "new folder" else "rename folder",
                style = BonyType.body.copy(color = BonyColors.Text),
            )
        },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it.take(64) },
                singleLine = true,
                label = { Text("folder name") },
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(enabled = name.isNotBlank(), onClick = { onConfirm(name.trim()) }) {
                Text("save", style = BonyType.tag.copy(color = BonyColors.Accent))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("cancel", style = BonyType.tag.copy(color = BonyColors.TextMute))
            }
        },
    )
}

/** Delete-folder confirmation. */
@Composable
private fun FolderDeleteDialog(
    folder: MediaFolderEntity,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("delete folder?", style = BonyType.body.copy(color = BonyColors.Text)) },
        text = {
            Text(
                text = "\"${folder.name}\" will be removed. Files inside return to the main " +
                    "media root — nothing is deleted from your Blossom servers.",
                style = BonyType.meta.copy(color = BonyColors.TextMute),
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text("delete", style = BonyType.tag.copy(color = BonyColors.Danger))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("cancel", style = BonyType.tag.copy(color = BonyColors.TextMute))
            }
        },
    )
}

/** Move/copy target picker shown from a file's ⋮ menu. */
@Composable
private fun FolderPickerDialog(
    blob: BlossomBlobEntity,
    mode: FolderPickMode,
    folders: List<MediaFolderEntity>,
    onPick: (Long?) -> Unit,
    onCreateFolderAndPick: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var creatingNew by remember { mutableStateOf(false) }
    var newName by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = if (mode == FolderPickMode.MOVE) "move to folder…" else "copy to folder…",
                style = BonyType.body.copy(color = BonyColors.Text),
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = blob.name,
                    style = BonyType.caption.copy(color = BonyColors.TextDim),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (mode == FolderPickMode.MOVE) {
                        "Folders are local — moving never touches the file on your Blossom server."
                    } else {
                        "Copying adds this file to another folder; the server keeps one copy."
                    },
                    style = BonyType.caption.copy(color = BonyColors.TextMute),
                )
                Spacer(Modifier.height(6.dp))
                PickerRow(
                    label = "media (root / unfiled)",
                    selected = blob.folderId == null,
                    enabled = blob.folderId != null,
                    onClick = { onPick(null) },
                )
                folders.forEach { folder ->
                    PickerRow(
                        label = folder.name,
                        selected = blob.folderId == folder.id,
                        enabled = blob.folderId != folder.id,
                        onClick = { onPick(folder.id) },
                    )
                }
                Spacer(Modifier.height(4.dp))
                if (creatingNew) {
                    OutlinedTextField(
                        value = newName,
                        onValueChange = { newName = it.take(64) },
                        singleLine = true,
                        label = { Text("new folder name") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(
                            enabled = newName.isNotBlank(),
                            onClick = { onCreateFolderAndPick(newName.trim()) },
                        ) {
                            Text("create & choose", style = BonyType.tag.copy(color = BonyColors.Accent))
                        }
                        TextButton(onClick = { creatingNew = false }) {
                            Text("cancel", style = BonyType.tag.copy(color = BonyColors.TextMute))
                        }
                    }
                } else {
                    TextButton(onClick = { creatingNew = true }) {
                        Text("+ new folder…", style = BonyType.tag.copy(color = BonyColors.Accent))
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("close", style = BonyType.tag.copy(color = BonyColors.TextMute))
            }
        },
    )
}

@Composable
private fun PickerRow(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (enabled) Modifier.clickable(onClick = onClick) else Modifier)
            .clip(appCornerShape(MaterialTheme.shapes.small))
            .padding(vertical = 8.dp, horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = if (selected) "• $label" else label,
            style = BonyType.meta.copy(
                color = when {
                    selected -> BonyColors.Accent
                    enabled -> BonyColors.Text
                    else -> BonyColors.TextMute
                },
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (!enabled) {
            Text("current", style = BonyType.caption.copy(color = BonyColors.TextMute))
        }
    }
}

// ── Thumbnails ───────────────────────────────────────────────────────────────

/**
 * One gallery thumbnail cell.
 *
 * Images show a tiny locally-generated compressed preview; videos show their
 * **first frame**. While a thumbnail is being generated the tile shows a
 * spinner; if generation fails, images fall back to the legacy remote preview
 * and videos keep the file glyph. Non-media categories always show the glyph.
 *
 * The spinner is only shown while a thumbnail is genuinely in progress: a
 * failed one used to leave video tiles spinning forever, because the failed
 * state was never drawn for them.
 */
@Composable
private fun MediaThumbnail(
    blob: BlossomBlobEntity,
    thumbnails: Map<Long, File>,
    thumbnailFailed: Set<Long>,
    onRequestThumbnail: (BlossomBlobEntity) -> Unit,
    modifier: Modifier = Modifier,
    glyphSize: androidx.compose.ui.unit.Dp,
) {
    val category = FileKinds.categoryOf(blob.mime, blob.name)
    val thumbSource = (category == FileCategory.IMAGE && FileKinds.isThumbnailable(blob.mime, blob.name)) ||
        category == FileCategory.VIDEO
    val thumb = thumbnails[blob.id]
    val failed = blob.id in thumbnailFailed

    // Ask whenever a tile without a thumbnail is composed. The view model
    // ignores repeated asks for the same blob and retries a failed one only
    // after a pause, so this cannot loop.
    LaunchedEffect(blob.id, thumb) {
        if (thumbSource && thumb == null) onRequestThumbnail(blob)
    }

    when {
        thumb != null -> AsyncImage(
            model = thumb,
            contentDescription = blob.name,
            contentScale = ContentScale.Crop,
            modifier = modifier,
        )
        failed && category == FileCategory.IMAGE -> AsyncImage(
            model = ImageRequest.Builder(LocalContext.current)
                .data(blob.url)
                .crossfade(true)
                .build(),
            contentDescription = blob.name,
            contentScale = ContentScale.Crop,
            modifier = modifier,
        )
        // Still working on it: a real in-progress thumbnail, nothing else.
        thumbSource && !failed -> Box(modifier, contentAlignment = Alignment.Center) {
            CircularProgressIndicator(
                modifier = Modifier.size(16.dp),
                strokeWidth = 1.5.dp,
                color = BonyColors.TextMute,
            )
        }
        // No thumbnail available (failed, offline, or too large to fetch): the
        // file glyph, so a tile is never stuck on a spinner.
        else -> Box(modifier, contentAlignment = Alignment.Center) {
            FileGlyph(mime = blob.mime, name = blob.name, size = glyphSize)
        }
    }
}

// ── helpers ──────────────────────────────────────────────────────────────────

private fun openUrl(context: android.content.Context, url: String) {
    runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    }
}

private fun shareUrl(context: android.content.Context, url: String) {
    runCatching {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, url)
        }
        context.startActivity(Intent.createChooser(send, "share Blossom link"))
    }
}
