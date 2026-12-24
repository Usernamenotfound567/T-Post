package social.tbone.ui.tools

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import social.tbone.bridge.BridgeCreationStep
import social.tbone.bridge.BridgeInitialBackfill
import social.tbone.bridge.BridgeTimestampMode
import social.tbone.bridge.BridgePlatform
import social.tbone.bridge.FacebookBridgeManager
import social.tbone.db.FacebookBridgeEntity
import social.tbone.db.FacebookBridgedPostEntity
import social.tbone.nostr.Nip19
import javax.inject.Inject

data class FacebookBridgeUiState(
    val bridges: List<FacebookBridgeEntity> = emptyList(),
    val creating: Boolean = false,
    val creationStep: BridgeCreationStep? = null,
    val syncingBridgeIds: Set<Long> = emptySet(),
    val refreshingBridgeIds: Set<Long> = emptySet(),
    val exporting: Boolean = false,
    val importing: Boolean = false,
    val pendingImportFileName: String? = null,
    val backupDialogError: String? = null,
    val canScheduleExactAlarms: Boolean = true,
    val message: String? = null,
    val error: String? = null,
)

@HiltViewModel
class FacebookBridgeViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val manager: FacebookBridgeManager,
) : ViewModel() {

    private val localState = MutableStateFlow(
        FacebookBridgeUiState(canScheduleExactAlarms = manager.canScheduleExactAlarms()),
    )

    @Volatile private var pendingExportBytes: ByteArray? = null
    @Volatile private var pendingExportBridgeName: String? = null
    @Volatile private var pendingImportBytes: ByteArray? = null

    val uiState: StateFlow<FacebookBridgeUiState> = combine(
        manager.observeBridges(),
        localState,
    ) { bridges, local ->
        local.copy(bridges = bridges)
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        FacebookBridgeUiState(canScheduleExactAlarms = manager.canScheduleExactAlarms()),
    )

    fun refreshExactAlarmState() {
        localState.update { it.copy(canScheduleExactAlarms = manager.canScheduleExactAlarms()) }
    }

    fun observeHistory(bridgeId: Long): Flow<List<FacebookBridgedPostEntity>> =
        manager.observePublishedPosts(bridgeId, limit = 15)

    fun createBridge(
        platform: BridgePlatform,
        rawProfileInput: String,
        syncIntervalMinutes: Int,
        initialBackfill: BridgeInitialBackfill,
        includeSourceLink: Boolean,
        bridgePinnedComments: Boolean,
        timestampMode: BridgeTimestampMode = BridgeTimestampMode.BRIDGED_TIME,
        skipVideos: Boolean = false,
        onCreated: () -> Unit,
    ) {
        if (localState.value.creating) return
        localState.update {
            it.copy(
                creating = true,
                creationStep = BridgeCreationStep.FETCHING_PROFILE,
                error = null,
                message = null,
            )
        }
        viewModelScope.launch {
            runCatching {
                manager.createBridge(
                    platform = platform,
                    rawProfileInput = rawProfileInput,
                    syncIntervalMinutes = syncIntervalMinutes,
                    initialBackfill = initialBackfill,
                    includeSourceLink = includeSourceLink,
                    bridgePinnedComments = bridgePinnedComments,
                    timestampMode = timestampMode,
                    skipVideos = skipVideos,
                    onStep = { step ->
                        localState.update { it.copy(creationStep = step) }
                    },
                )
            }.onSuccess { bridge ->
                localState.update {
                    it.copy(
                        creating = false,
                        creationStep = null,
                        message = "Created ${platform.displayName} bridge & Nostr account for ${bridge.fbName}",
                    )
                }
                onCreated()
            }.onFailure { e ->
                localState.update {
                    it.copy(
                        creating = false,
                        creationStep = null,
                        error = e.message ?: "Could not create ${platform.displayName} bridge",
                    )
                }
            }
        }
    }

    fun syncNow(bridgeId: Long) {
        if (bridgeId in localState.value.syncingBridgeIds) return
        localState.update {
            it.copy(
                syncingBridgeIds = it.syncingBridgeIds + bridgeId,
                error = null,
            )
        }
        viewModelScope.launch {
            val result = manager.syncBridge(bridgeId, rescheduleAfter = true)
            localState.update { state ->
                state.copy(
                    syncingBridgeIds = state.syncingBridgeIds - bridgeId,
                    message = if (result.error == null) {
                        when {
                            result.postsPublished > 0 && result.pinnedCommentsPublished > 0 ->
                                "Published ${result.postsPublished} post${if (result.postsPublished == 1) "" else "s"} + ${result.pinnedCommentsPublished} pinned reply${if (result.pinnedCommentsPublished == 1) "" else "ies"}"
                            result.postsPublished > 0 ->
                                "Published ${result.postsPublished} new post${if (result.postsPublished == 1) "" else "s"} to Nostr"
                            result.pinnedCommentsPublished > 0 ->
                                "Published ${result.pinnedCommentsPublished} pinned reply${if (result.pinnedCommentsPublished == 1) "" else "ies"} to Nostr"
                            else -> "Checked source — no new posts"
                        }
                    } else null,
                    error = result.error,
                )
            }
        }
    }

    fun refreshProfile(bridgeId: Long) {
        if (bridgeId in localState.value.refreshingBridgeIds) return
        localState.update {
            it.copy(
                refreshingBridgeIds = it.refreshingBridgeIds + bridgeId,
                error = null,
            )
        }
        viewModelScope.launch {
            runCatching { manager.refreshBridgeProfile(bridgeId) }
                .onSuccess { updated ->
                    localState.update {
                        it.copy(
                            refreshingBridgeIds = it.refreshingBridgeIds - bridgeId,
                            message = "Refreshed Nostr profile for ${updated.fbName}",
                        )
                    }
                }
                .onFailure { e ->
                    localState.update {
                        it.copy(
                            refreshingBridgeIds = it.refreshingBridgeIds - bridgeId,
                            error = e.message ?: "Could not refresh profile",
                        )
                    }
                }
        }
    }

    fun setEnabled(bridgeId: Long, enabled: Boolean) {
        viewModelScope.launch {
            manager.setBridgeEnabled(bridgeId, enabled)
            localState.update {
                it.copy(message = if (enabled) "Auto-sync resumed" else "Auto-sync paused")
            }
        }
    }

    fun updateInterval(bridgeId: Long, intervalMinutes: Int) {
        viewModelScope.launch {
            manager.updateSyncInterval(bridgeId, intervalMinutes)
            localState.update {
                it.copy(message = "Sync interval updated to ${formatInterval(intervalMinutes)}")
            }
        }
    }

    fun setIncludeSourceLink(bridgeId: Long, include: Boolean) {
        viewModelScope.launch {
            manager.setIncludeSourceLink(bridgeId, include)
        }
    }

    /**
     * Switches the bridge's timestamp mode: BRIDGED_TIME stamps notes with the
     * bridge time (default), MATCHED_TIME stamps them with the original post
     * time reported by the source platform.
     */
    fun setTimestampMode(bridgeId: Long, mode: BridgeTimestampMode) {
        viewModelScope.launch {
            manager.setTimestampMode(bridgeId, mode)
            localState.update {
                it.copy(
                    message = if (mode == BridgeTimestampMode.MATCHED_TIME) {
                        "New posts will carry their original post time"
                    } else {
                        "New posts will carry the time they are bridged"
                    },
                )
            }
        }
    }

    fun setBridgePinnedComments(bridgeId: Long, enabled: Boolean) {
        viewModelScope.launch {
            manager.setBridgePinnedComments(bridgeId, enabled)
            localState.update {
                it.copy(
                    message = if (enabled) {
                        "Pinned author comments will be bridged"
                    } else {
                        "Pinned author comments paused"
                    },
                )
            }
        }
    }

    fun setBridgeSkipVideos(bridgeId: Long, skip: Boolean) {
        viewModelScope.launch {
            manager.setBridgeSkipVideos(bridgeId, skip)
            localState.update {
                it.copy(
                    message = if (skip) {
                        "Posts with videos will not be bridged"
                    } else {
                        "Video posts will be bridged"
                    },
                )
            }
        }
    }

    fun prepareExport(
        bridgeId: Long,
        bridgeName: String,
        passphrase: String,
        onReadyToSave: (suggestedFileName: String) -> Unit,
    ) {
        if (localState.value.exporting) return
        localState.update { it.copy(exporting = true, backupDialogError = null, error = null) }
        viewModelScope.launch {
            runCatching {
                manager.exportBridge(bridgeId, passphrase)
            }.onSuccess { (fileName, encryptedBytes) ->
                clearPendingExport()
                pendingExportBytes = encryptedBytes
                pendingExportBridgeName = bridgeName
                localState.update { it.copy(exporting = false, backupDialogError = null) }
                onReadyToSave(fileName)
            }.onFailure { e ->
                localState.update {
                    it.copy(
                        exporting = false,
                        backupDialogError = e.message ?: "Could not encrypt bridge backup",
                    )
                }
            }
        }
    }

    fun writePendingExportToUri(uri: Uri?) {
        val bytes = pendingExportBytes
        val name = pendingExportBridgeName
        if (uri == null || bytes == null) {
            clearPendingExport()
            return
        }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(bytes)
                        out.flush()
                    } ?: error("Could not open destination file for writing.")
                }
            }
            clearPendingExport()
            result.onSuccess {
                localState.update {
                    it.copy(
                        message = "Exported encrypted bridge backup${if (!name.isNullOrBlank()) " for $name" else ""}",
                        error = null,
                    )
                }
            }.onFailure { e ->
                localState.update {
                    it.copy(error = e.message ?: "Failed saving encrypted backup file")
                }
            }
        }
    }

    fun clearPendingExport() {
        pendingExportBytes?.fill(0)
        pendingExportBytes = null
        pendingExportBridgeName = null
    }

    fun loadBackupFileForImport(uri: Uri) {
        viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
                        val data = input.readBytes()
                        require(data.isNotEmpty()) { "Selected file is empty." }
                        require(data.size <= MAX_BACKUP_FILE_BYTES) {
                            "Selected file is too large to be a T-Post bridge backup."
                        }
                        data
                    } ?: error("Could not read selected file.")
                    val displayName = uri.lastPathSegment?.substringAfterLast('/') ?: "bridge backup"
                    displayName to bytes
                }
            }
            loaded.onSuccess { (displayName, bytes) ->
                clearPendingImport()
                pendingImportBytes = bytes
                localState.update {
                    it.copy(
                        pendingImportFileName = displayName,
                        backupDialogError = null,
                        error = null,
                    )
                }
            }.onFailure { e ->
                localState.update {
                    it.copy(error = e.message ?: "Could not open backup file")
                }
            }
        }
    }

    fun importPendingBackup(passphrase: String) {
        val bytes = pendingImportBytes ?: run {
            localState.update { it.copy(backupDialogError = "No backup file selected.") }
            return
        }
        if (localState.value.importing) return
        localState.update { it.copy(importing = true, backupDialogError = null, error = null) }
        viewModelScope.launch {
            runCatching {
                manager.importBridge(bytes, passphrase)
            }.onSuccess { imported ->
                clearPendingImport()
                localState.update {
                    it.copy(
                        importing = false,
                        pendingImportFileName = null,
                        backupDialogError = null,
                        message = "Imported bridge & Nostr account for ${imported.fbName}",
                    )
                }
            }.onFailure { e ->
                localState.update {
                    it.copy(
                        importing = false,
                        backupDialogError = e.message ?: "Could not import bridge backup",
                    )
                }
            }
        }
    }

    fun clearPendingImport() {
        pendingImportBytes?.fill(0)
        pendingImportBytes = null
        localState.update { it.copy(pendingImportFileName = null, backupDialogError = null) }
    }

    fun clearBackupDialogError() {
        localState.update { it.copy(backupDialogError = null) }
    }

    override fun onCleared() {
        clearPendingExport()
        pendingImportBytes?.fill(0)
        pendingImportBytes = null
        super.onCleared()
    }

    fun deleteBridge(bridgeId: Long, deleteNostrAccount: Boolean) {
        viewModelScope.launch {
            manager.deleteBridge(bridgeId, deleteNostrAccount)
            localState.update {
                it.copy(
                    message = if (deleteNostrAccount) {
                        "Bridge and mirrored Nostr account removed"
                    } else {
                        "Bridge removed (Nostr account kept)"
                    },
                )
            }
        }
    }

    fun copyNpub(hexPubkey: String) {
        val npub = runCatching { Nip19.hexToNpub(hexPubkey) }.getOrDefault(hexPubkey)
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("Nostr npub", npub))
        localState.update { it.copy(message = "Copied npub to clipboard") }
    }

    fun clearBanner() {
        localState.update { it.copy(message = null, error = null) }
    }

    companion object {
        private const val MAX_BACKUP_FILE_BYTES = 10 * 1024 * 1024

        fun formatInterval(minutes: Int): String = when {
            minutes < 60 -> "$minutes min"
            minutes % 1440 == 0 -> {
                val d = minutes / 1440
                if (d == 1) "24 hrs" else "$d days"
            }
            minutes % 60 == 0 -> {
                val h = minutes / 60
                if (h == 1) "1 hr" else "$h hrs"
            }
            else -> "${minutes / 60}h ${minutes % 60}m"
        }
    }
}
