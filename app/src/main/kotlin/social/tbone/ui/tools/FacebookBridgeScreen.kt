package social.tbone.ui.tools

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.FileUpload
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.PersonOutline
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import kotlinx.coroutines.delay
import social.tbone.bridge.BridgeInitialBackfill
import social.tbone.bridge.BridgePlatform
import social.tbone.bridge.BridgeTimestampMode
import social.tbone.bridge.FacebookBridgeAlarmScheduler
import social.tbone.bridge.FacebookBridgeBackupCrypto
import social.tbone.bridge.SocialBridgeUrlNormalizer
import social.tbone.db.FacebookBridgeEntity
import social.tbone.nostr.Nip19
import social.tbone.ui.theme.BonyColors
import social.tbone.ui.theme.BonyType
import social.tbone.ui.theme.appBorder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val INTERVAL_PRESETS = listOf(
    15 to "15m",
    30 to "30m",
    60 to "1 hr",
    180 to "3 hrs",
    360 to "6 hrs",
    720 to "12 hrs",
    1440 to "24 hrs",
)

/**
 * Facebook-to-Nostr bridge manager screen.
 *
 * Lets the user add any public Facebook profile or page, automatically creates
 * a mirrored local Nostr account (name, bio, profile picture, banner via
 * Blossom), and schedules AlarmManager wakeups to check for new posts and
 * publish them to Nostr with pictures re-hosted on Blossom.
 */
@Composable
fun FacebookBridgeScreen(
    onBack: () -> Unit,
    viewModel: FacebookBridgeViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var showAddDialog by remember { mutableStateOf(false) }
    var selectedPlatformFilter by remember { mutableStateOf<BridgePlatform?>(null) }
    var editingIntervalBridge by remember { mutableStateOf<FacebookBridgeEntity?>(null) }
    var exportingBridge by remember { mutableStateOf<FacebookBridgeEntity?>(null) }
    var deletingBridge by remember { mutableStateOf<FacebookBridgeEntity?>(null) }
    var expandedHistoryBridgeId by remember { mutableStateOf<Long?>(null) }

    val saveBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri ->
        viewModel.writePendingExportToUri(uri)
    }

    val openBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            viewModel.loadBackupFileForImport(uri)
        }
    }

    // Re-check exact-alarm permission when returning from Android Settings.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshExactAlarmState()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(state.message) {
        if (state.message != null) {
            delay(4_500)
            viewModel.clearBanner()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(BonyColors.Bg)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        // ── Top bar ──────────────────────────────────────────────────────────
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "←",
                style = BonyType.body.copy(color = BonyColors.TextMute),
                modifier = Modifier
                    .clickable(onClick = onBack)
                    .padding(end = 10.dp, top = 2.dp, bottom = 2.dp),
            )
            Text(
                text = "social bridges",
                style = BonyType.body.copy(color = BonyColors.Text),
                modifier = Modifier.weight(1f),
            )
            Row(
                modifier = Modifier
                    .appBorder(1.dp, BonyColors.Rule)
                    .clickable { openBackupLauncher.launch(arrayOf("*/*")) }
                    .padding(horizontal = 9.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Outlined.FileDownload,
                    contentDescription = "Import encrypted bridge backup",
                    tint = BonyColors.TextMute,
                    modifier = Modifier.size(15.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = "IMPORT",
                    style = BonyType.tag.copy(color = BonyColors.TextMute),
                )
            }
            Spacer(Modifier.width(6.dp))
            Row(
                modifier = Modifier
                    .appBorder(1.dp, BonyColors.Accent)
                    .clickable { showAddDialog = true }
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Outlined.Add,
                    contentDescription = "Add bridge",
                    tint = BonyColors.Accent,
                    modifier = Modifier.size(15.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = "ADD",
                    style = BonyType.tag.copy(color = BonyColors.Accent),
                )
            }
        }
        Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(BonyColors.Rule))

        // ── Status / Error banner ────────────────────────────────────────────
        state.message?.let { msg ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(BonyColors.SurfaceAlt)
                    .clickable { viewModel.clearBanner() }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = msg,
                    style = BonyType.meta.copy(color = BonyColors.Accent),
                    modifier = Modifier.weight(1f),
                )
                Text("×", style = BonyType.meta.copy(color = BonyColors.TextMute))
            }
            Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(BonyColors.Rule))
        }

        state.error?.let { err ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(BonyColors.SurfaceAlt)
                    .clickable { viewModel.clearBanner() }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = err,
                    style = BonyType.meta.copy(color = BonyColors.Danger),
                    modifier = Modifier.weight(1f),
                )
                Text("×", style = BonyType.meta.copy(color = BonyColors.TextMute))
            }
            Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(BonyColors.Rule))
        }

        // ── Optional exact-alarm helper on Android 12+ ───────────────────────
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            !state.canScheduleExactAlarms &&
            state.bridges.any { it.enabled }
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(BonyColors.Surface)
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "wakeup alarms run inexact in Doze",
                        style = BonyType.meta.copy(color = BonyColors.Text),
                    )
                    Text(
                        text = "Allow exact alarms for on-the-dot sync intervals.",
                        style = BonyType.caption.copy(color = BonyColors.TextMute),
                    )
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "ALLOW",
                    style = BonyType.tag.copy(color = BonyColors.Accent),
                    modifier = Modifier
                        .appBorder(1.dp, BonyColors.Accent)
                        .clickable {
                            runCatching {
                                val intent = Intent(
                                    Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                                    Uri.parse("package:${context.packageName}"),
                                )
                                context.startActivity(intent)
                            }
                        }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
            Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(BonyColors.Rule))
        }

        // ── Platform filter bar (shown when bridges span multiple platforms) ─
        // Retired platforms (Mastodon) are shown as their own bucket so an old bridge
        // is never counted as, or filtered into, Facebook.
        val activePlatforms = remember(state.bridges) {
            state.bridges.mapNotNull { BridgePlatform.fromIdOrNull(it.platform) }.distinct()
        }
        if (activePlatforms.size > 1) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ChoiceChip(
                    label = "all (${state.bridges.size})",
                    selected = selectedPlatformFilter == null,
                    onClick = { selectedPlatformFilter = null },
                )
                activePlatforms.forEach { p ->
                    val count = state.bridges.count { BridgePlatform.fromIdOrNull(it.platform) == p }
                    ChoiceChip(
                        label = "${p.shortTag} ($count)",
                        selected = selectedPlatformFilter == p,
                        onClick = { selectedPlatformFilter = if (selectedPlatformFilter == p) null else p },
                    )
                }
            }
            Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(BonyColors.Rule))
        }

        // ── Main content ─────────────────────────────────────────────────────
        val visibleBridges = remember(state.bridges, selectedPlatformFilter) {
            val filter = selectedPlatformFilter
            if (filter == null) state.bridges
            else state.bridges.filter { BridgePlatform.fromIdOrNull(it.platform) == filter }
        }
        if (state.bridges.isEmpty()) {
            EmptyBridgesState(
                onAddClick = { showAddDialog = true },
                onImportClick = { openBackupLauncher.launch(arrayOf("*/*")) },
                modifier = Modifier.weight(1f),
            )
        } else {
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(14.dp),
            ) {
                items(visibleBridges, key = { it.id }) { bridge ->
                    val isSyncing = bridge.id in state.syncingBridgeIds
                    val isRefreshing = bridge.id in state.refreshingBridgeIds
                    val showHistory = expandedHistoryBridgeId == bridge.id
                    BridgeCard(
                        bridge = bridge,
                        isSyncing = isSyncing,
                        isRefreshing = isRefreshing,
                        showHistory = showHistory,
                        viewModel = viewModel,
                        onToggleEnabled = { viewModel.setEnabled(bridge.id, it) },
                        onSyncNow = { viewModel.syncNow(bridge.id) },
                        onRefreshProfile = { viewModel.refreshProfile(bridge.id) },
                        onCopyNpub = { viewModel.copyNpub(bridge.nostrPubkey) },
                        onEditInterval = { editingIntervalBridge = bridge },
                        onToggleHistory = {
                            expandedHistoryBridgeId = if (showHistory) null else bridge.id
                        },
                        onTogglePinnedComments = { viewModel.setBridgePinnedComments(bridge.id, it) },
                        onToggleSourceLink = { viewModel.setIncludeSourceLink(bridge.id, it) },
                        onToggleSkipVideos = { viewModel.setBridgeSkipVideos(bridge.id, it) },
                        onToggleTimestampMode = { mode -> viewModel.setTimestampMode(bridge.id, mode) },
                        onExport = {
                            viewModel.clearBackupDialogError()
                            exportingBridge = bridge
                        },
                        onDelete = { deletingBridge = bridge },
                    )
                }
            }
        }
    }

    // ── Add Bridge Dialog ────────────────────────────────────────────────────
    if (showAddDialog) {
        AddBridgeDialog(
            creating = state.creating,
            creationStepLabel = state.creationStep?.label,
            error = state.error,
            onDismiss = { if (!state.creating) showAddDialog = false },
            onCreate = { platform, input, intervalMinutes, backfill, includeLink, bridgePinned, stampMode, skipVideos ->
                viewModel.createBridge(
                    platform = platform,
                    rawProfileInput = input,
                    syncIntervalMinutes = intervalMinutes,
                    initialBackfill = backfill,
                    includeSourceLink = includeLink,
                    bridgePinnedComments = bridgePinned,
                    timestampMode = stampMode,
                    skipVideos = skipVideos,
                    onCreated = { showAddDialog = false },
                )
            },
        )
    }

    // ── Export Encrypted Bridge Dialog ───────────────────────────────────────
    exportingBridge?.let { target ->
        ExportBridgeDialog(
            bridge = target,
            exporting = state.exporting,
            error = state.backupDialogError,
            onDismiss = {
                if (!state.exporting) {
                    viewModel.clearBackupDialogError()
                    exportingBridge = null
                }
            },
            onExport = { passphrase ->
                viewModel.prepareExport(
                    bridgeId = target.id,
                    bridgeName = target.fbName,
                    passphrase = passphrase,
                    onReadyToSave = { suggestedName ->
                        exportingBridge = null
                        saveBackupLauncher.launch(suggestedName)
                    },
                )
            },
        )
    }

    // ── Import Encrypted Bridge Dialog ───────────────────────────────────────
    state.pendingImportFileName?.let { fileName ->
        ImportBridgeDialog(
            fileName = fileName,
            importing = state.importing,
            error = state.backupDialogError,
            onDismiss = {
                if (!state.importing) {
                    viewModel.clearPendingImport()
                }
            },
            onImport = { passphrase ->
                viewModel.importPendingBackup(passphrase)
            },
        )
    }

    // ── Edit Interval Dialog ─────────────────────────────────────────────────
    editingIntervalBridge?.let { target ->
        EditIntervalDialog(
            bridge = target,
            onDismiss = { editingIntervalBridge = null },
            onSave = { newInterval ->
                viewModel.updateInterval(target.id, newInterval)
                editingIntervalBridge = null
            },
        )
    }

    // ── Delete Bridge Dialog ─────────────────────────────────────────────────
    deletingBridge?.let { target ->
        DeleteBridgeDialog(
            bridge = target,
            onDismiss = { deletingBridge = null },
            onConfirm = { deleteAccount ->
                viewModel.deleteBridge(target.id, deleteNostrAccount = deleteAccount)
                deletingBridge = null
            },
        )
    }
}

@Composable
private fun EmptyBridgesState(
    onAddClick: () -> Unit,
    onImportClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            modifier = Modifier
                .size(56.dp)
                .appBorder(1.dp, BonyColors.Rule)
                .background(BonyColors.SurfaceAlt),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Outlined.Sync,
                contentDescription = null,
                tint = BonyColors.Accent,
                modifier = Modifier.size(28.dp),
            )
        }
        Spacer(Modifier.height(14.dp))
        Text(
            text = "no social bridges yet",
            style = BonyType.body.copy(color = BonyColors.Text),
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = "Mirror public accounts from Facebook, Bluesky, Substack, MySpace, or Telegram channels onto Nostr. T-Post will:\n" +
                "• create a dedicated Nostr account matching name, bio & photo, labelled \"Bridged from <platform> by T-Post\"\n" +
                "• wake up on your schedule via Android alarm, each bridge at its own time so they never all post at once\n" +
                "• re-host photos to Blossom & bridge pinned author comments / self-replies\n" +
                "• publish Substack essays as Nostr long-form articles (kind 30023), everything else as notes\n" +
                "• export/import encrypted backups to move bridges between phones",
            style = BonyType.meta.copy(color = BonyColors.TextMute),
        )
        Spacer(Modifier.height(18.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(
                modifier = Modifier
                    .appBorder(1.dp, BonyColors.Accent)
                    .background(BonyColors.SurfaceAlt)
                    .clickable(onClick = onAddClick)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Text(
                    text = "+ ADD BRIDGE",
                    style = BonyType.tag.copy(color = BonyColors.Accent),
                )
            }
            Box(
                modifier = Modifier
                    .appBorder(1.dp, BonyColors.Rule)
                    .background(BonyColors.Surface)
                    .clickable(onClick = onImportClick)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Text(
                    text = "IMPORT BACKUP",
                    style = BonyType.tag.copy(color = BonyColors.Text),
                )
            }
        }
    }
}

@Composable
private fun BridgeCard(
    bridge: FacebookBridgeEntity,
    isSyncing: Boolean,
    isRefreshing: Boolean,
    showHistory: Boolean,
    viewModel: FacebookBridgeViewModel,
    onToggleEnabled: (Boolean) -> Unit,
    onSyncNow: () -> Unit,
    onRefreshProfile: () -> Unit,
    onCopyNpub: () -> Unit,
    onEditInterval: () -> Unit,
    onToggleHistory: () -> Unit,
    onTogglePinnedComments: (Boolean) -> Unit,
    onToggleSourceLink: (Boolean) -> Unit,
    onToggleSkipVideos: (Boolean) -> Unit,
    onToggleTimestampMode: (BridgeTimestampMode) -> Unit,
    onExport: () -> Unit,
    onDelete: () -> Unit,
) {
    val npub = remember(bridge.nostrPubkey) {
        runCatching { Nip19.hexToNpub(bridge.nostrPubkey) }.getOrDefault(bridge.nostrPubkey)
    }
    val shortNpub = remember(npub) {
        if (npub.length > 20) "${npub.take(12)}…${npub.takeLast(6)}" else npub
    }
    // `fromId` would fall back to Facebook for a retired platform; keep the real
    // name so an old Mastodon bridge is never presented as something it is not.
    val platform = remember(bridge.platform) { BridgePlatform.fromIdOrNull(bridge.platform) }
    val platformLabel = remember(bridge.platform) { BridgePlatform.displayNameForId(bridge.platform) }
    val isRetiredPlatform = remember(bridge.platform) { BridgePlatform.isRetired(bridge.platform) }
    val handle = remember(platform, bridge.fbUrl) {
        platform?.let { SocialBridgeUrlNormalizer.displayHandle(it, bridge.fbUrl) } ?: bridge.fbUrl
    }
    val shortTag = remember(platform, bridge.platform) {
        platform?.shortTag ?: "RETIRED"
    }
    val handleLine = remember(platform, handle) {
        platform?.let { "${it.handlePrefix}$handle" } ?: handle
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .appBorder(1.dp, if (bridge.enabled) BonyColors.Rule else BonyColors.Rule)
            .background(BonyColors.Surface)
            .padding(12.dp),
    ) {
        // ── Header: Avatar + Name + Handle + Auto-sync toggle ────────────────
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val avatarModel = bridge.nostrAvatarUrl ?: bridge.fbAvatarUrl
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(BonyColors.SurfaceAlt)
                    .appBorder(1.dp, BonyColors.Rule),
                contentAlignment = Alignment.Center,
            ) {
                if (!avatarModel.isNullOrBlank()) {
                    AsyncImage(
                        model = avatarModel,
                        contentDescription = bridge.fbName,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize().clip(CircleShape),
                    )
                } else {
                    Icon(
                        imageVector = Icons.Outlined.PersonOutline,
                        contentDescription = null,
                        tint = BonyColors.TextMute,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = shortTag,
                        style = BonyType.caption.copy(color = BonyColors.Accent),
                        modifier = Modifier
                            .appBorder(1.dp, BonyColors.Accent)
                            .background(BonyColors.SurfaceAlt)
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = bridge.fbName,
                        style = BonyType.body.copy(color = BonyColors.Text),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = handleLine,
                    style = BonyType.caption.copy(color = BonyColors.TextMute),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                // The mirrored Nostr account's bio starts with this line; show it
                // here too so it is obvious at a glance what the bridge publishes.
                Text(
                    text = social.tbone.bridge.BridgeAttribution.line(bridge.platform),
                    style = BonyType.caption.copy(color = BonyColors.Accent),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (isRetiredPlatform) {
                    // The platform this bridge was created for no longer exists in this
                    // build, so syncing can only fail — say so instead of leaving a
                    // switch that silently does nothing.
                    Text(
                        text = "$platformLabel support was removed — delete this bridge and " +
                            "create a new one for a supported platform",
                        style = BonyType.caption.copy(color = BonyColors.Warn),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Switch(
                checked = bridge.enabled,
                onCheckedChange = onToggleEnabled,
            )
        }

        if (bridge.fbBio.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = bridge.fbBio,
                style = BonyType.meta.copy(color = BonyColors.TextMute),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Spacer(Modifier.height(8.dp))

        // ── Mirrored Nostr account npub & schedule chips ─────────────────────
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .appBorder(1.dp, BonyColors.Rule)
                    .background(BonyColors.SurfaceAlt)
                    .clickable(onClick = onCopyNpub)
                    .padding(horizontal = 8.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Outlined.ContentCopy,
                    contentDescription = "Copy npub",
                    tint = BonyColors.Accent,
                    modifier = Modifier.size(13.dp),
                )
                Spacer(Modifier.width(5.dp))
                Text(
                    text = shortNpub,
                    style = BonyType.caption.copy(color = BonyColors.Text),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Row(
                modifier = Modifier
                    .appBorder(1.dp, BonyColors.Rule)
                    .background(BonyColors.SurfaceAlt)
                    .clickable(onClick = onEditInterval)
                    .padding(horizontal = 8.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Outlined.Schedule,
                    contentDescription = "Edit sync interval",
                    tint = BonyColors.Accent,
                    modifier = Modifier.size(13.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = "every ${FacebookBridgeViewModel.formatInterval(bridge.syncIntervalMinutes)}",
                    style = BonyType.caption.copy(color = BonyColors.Text),
                )
            }
        }

        Spacer(Modifier.height(8.dp))

        // ── Status metadata ──────────────────────────────────────────────────
        val syncedSummary = buildString {
            append("${bridge.syncedPostCount} post${if (bridge.syncedPostCount == 1) "" else "s"} bridged")
            bridge.lastSyncAt?.let { append(" · last ${formatShortTime(it)}") }
            if (bridge.enabled) {
                bridge.nextSyncAt?.let { append(" · next ${formatShortTime(it)}") }
            } else {
                append(" · paused")
            }
        }
        Text(
            text = syncedSummary,
            style = BonyType.caption.copy(color = BonyColors.TextMute),
        )

        bridge.lastStatus?.takeIf { it.isNotBlank() }?.let { status ->
            Spacer(Modifier.height(2.dp))
            Text(
                text = status,
                style = BonyType.caption.copy(
                    color = if (bridge.lastError != null) BonyColors.Danger else BonyColors.Accent,
                ),
            )
        }
        bridge.lastError?.takeIf { it.isNotBlank() }?.let { err ->
            Text(
                text = err,
                style = BonyType.caption.copy(color = BonyColors.Danger),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Spacer(Modifier.height(10.dp))
        Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(BonyColors.Rule))
        Spacer(Modifier.height(8.dp))

        // ── Action bar ───────────────────────────────────────────────────────
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ActionPill(
                label = if (isSyncing) "SYNCING…" else "SYNC NOW",
                accent = true,
                busy = isSyncing,
                icon = Icons.Outlined.Sync,
                onClick = { if (!isSyncing) onSyncNow() },
            )
            ActionPill(
                label = if (isRefreshing) "UPDATING…" else "PROFILE",
                busy = isRefreshing,
                icon = Icons.Outlined.Refresh,
                onClick = { if (!isRefreshing) onRefreshProfile() },
            )
            ActionPill(
                label = if (showHistory) "HIDE LOG" else "HISTORY",
                icon = Icons.Outlined.History,
                onClick = onToggleHistory,
            )
            ActionPill(
                label = "EXPORT",
                icon = Icons.Outlined.FileUpload,
                onClick = onExport,
            )
            ActionPill(
                label = if (bridge.bridgePinnedComments) "PINNED: ON" else "PINNED: OFF",
                onClick = { onTogglePinnedComments(!bridge.bridgePinnedComments) },
            )
            ActionPill(
                label = if (bridge.includeSourceLink) "LINK: ON" else "LINK: OFF",
                onClick = { onToggleSourceLink(!bridge.includeSourceLink) },
            )
            ActionPill(
                label = if (bridge.skipVideos) "SKIP VIDEOS: ON" else "SKIP VIDEOS: OFF",
                onClick = { onToggleSkipVideos(!bridge.skipVideos) },
            )
            // Timestamp mode: "TIME: BRIDGED" stamps notes with the bridge time
            // (default); tapping flips to "TIME: MATCHED", which stamps the
            // original post time reported by the source platform.
            val stampMode = BridgeTimestampMode.fromId(bridge.timestampMode)
            ActionPill(
                label = "TIME: ${stampMode.shortLabel}",
                onClick = {
                    onToggleTimestampMode(
                        if (stampMode == BridgeTimestampMode.BRIDGED_TIME) {
                            BridgeTimestampMode.MATCHED_TIME
                        } else {
                            BridgeTimestampMode.BRIDGED_TIME
                        },
                    )
                },
            )
            ActionPill(
                label = "DELETE",
                danger = true,
                icon = Icons.Outlined.DeleteOutline,
                onClick = onDelete,
            )
        }

        // ── Expandable synced posts history ──────────────────────────────────
        if (showHistory) {
            val history by remember(bridge.id) { viewModel.observeHistory(bridge.id) }
                .collectAsStateWithLifecycle(initialValue = emptyList())
            Spacer(Modifier.height(10.dp))
            Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(BonyColors.Rule))
            Spacer(Modifier.height(8.dp))
            if (history.isEmpty()) {
                Text(
                    text = "No posts published yet. Tap SYNC NOW or wait for the next alarm wakeup.",
                    style = BonyType.caption.copy(color = BonyColors.TextMute),
                )
            } else {
                Text(
                    text = "recent bridged posts",
                    style = BonyType.caption.copy(color = BonyColors.TextMute),
                )
                Spacer(Modifier.height(4.dp))
                history.forEach { item ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 3.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Text(
                            text = formatShortTime(item.syncedAt),
                            style = BonyType.caption.copy(color = BonyColors.TextMute),
                            modifier = Modifier.width(64.dp),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = item.textPreview,
                                style = BonyType.caption.copy(color = BonyColors.Text),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val badges = buildList {
                                if (item.mediaCount > 0) {
                                    add("${item.mediaCount} Blossom photo${if (item.mediaCount == 1) "" else "s"}")
                                }
                                if (!item.pinnedCommentEventId.isNullOrBlank()) {
                                    add("pinned comment bridged")
                                }
                            }
                            if (badges.isNotEmpty()) {
                                Text(
                                    text = badges.joinToString(" · "),
                                    style = BonyType.caption.copy(color = BonyColors.Accent),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ActionPill(
    label: String,
    accent: Boolean = false,
    danger: Boolean = false,
    busy: Boolean = false,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    onClick: () -> Unit,
) {
    val color = when {
        danger -> BonyColors.Danger
        accent -> BonyColors.Accent
        else -> BonyColors.TextMute
    }
    val border = when {
        danger -> BonyColors.Danger
        accent -> BonyColors.Accent
        else -> BonyColors.Rule
    }
    Row(
        modifier = Modifier
            .appBorder(1.dp, border)
            .clickable(enabled = !busy, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (busy) {
            CircularProgressIndicator(
                modifier = Modifier.size(12.dp),
                strokeWidth = 1.5.dp,
                color = color,
            )
            Spacer(Modifier.width(5.dp))
        } else if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = color,
                modifier = Modifier.size(13.dp),
            )
            Spacer(Modifier.width(4.dp))
        }
        Text(text = label, style = BonyType.caption.copy(color = color))
    }
}

@Composable
private fun AddBridgeDialog(
    creating: Boolean,
    creationStepLabel: String?,
    error: String?,
    onDismiss: () -> Unit,
    onCreate: (BridgePlatform, String, Int, BridgeInitialBackfill, Boolean, Boolean, BridgeTimestampMode, Boolean) -> Unit,
) {
    var selectedPlatform by remember { mutableStateOf(BridgePlatform.FACEBOOK) }
    var profileInput by remember { mutableStateOf("") }
    var harborIdentity by remember { mutableStateOf("") }
    var timestampMode by remember { mutableStateOf(BridgeTimestampMode.BRIDGED_TIME) }
    var selectedInterval by remember { mutableIntStateOf(60) }
    var useCustomInterval by remember { mutableStateOf(false) }
    var customMinutesText by remember { mutableStateOf("45") }
    var backfill by remember { mutableStateOf(BridgeInitialBackfill.FUTURE_ONLY) }
    var includeSourceLink by remember { mutableStateOf(false) }
    var bridgePinnedComments by remember { mutableStateOf(true) }
    var skipVideos by remember { mutableStateOf(false) }

    val resolvedInterval = if (useCustomInterval) {
        customMinutesText.toIntOrNull()?.coerceAtLeast(FacebookBridgeAlarmScheduler.MIN_INTERVAL_MINUTES)
            ?: 60
    } else {
        selectedInterval
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "add social bridge",
                style = BonyType.body.copy(color = BonyColors.Text),
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "source platform",
                    style = BonyType.caption.copy(color = BonyColors.TextMute),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    BridgePlatform.entries.forEach { p ->
                        ChoiceChip(
                            label = p.displayName,
                            selected = selectedPlatform == p,
                            enabled = !creating,
                            onClick = { selectedPlatform = p },
                        )
                    }
                }

                OutlinedTextField(
                    value = profileInput,
                    onValueChange = { next ->
                        profileInput = next
                        SocialBridgeUrlNormalizer.detectPlatform(next)?.let { detected ->
                            selectedPlatform = detected
                        }
                    },
                    enabled = !creating,
                    singleLine = true,
                    label = { Text(selectedPlatform.inputLabel) },
                    placeholder = { Text(selectedPlatform.inputPlaceholder) },
                    modifier = Modifier.fillMaxWidth(),
                )

                // Harbor identities are 64-hex keys that live on a server the
                // user picks, so the dialog asks for both halves explicitly.
                if (selectedPlatform == BridgePlatform.HARBOR) {
                    OutlinedTextField(
                        value = harborIdentity,
                        onValueChange = { next ->
                            harborIdentity = next.trim().filter { it.isLetterOrDigit() }.take(64)
                        },
                        enabled = !creating,
                        singleLine = true,
                        label = { Text("Harbor identity key (64-hex)") },
                        placeholder = { Text("from your Harbor app → settings → identity") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        text = "Bridged posts come from this server + identity pair over the " +
                            "Polycentric Protocol (gRPC). Nothing else about the account is read.",
                        style = BonyType.caption.copy(color = BonyColors.TextMute),
                    )
                }

                Text(
                    text = "alarm wakeup interval",
                    style = BonyType.caption.copy(color = BonyColors.TextMute),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    INTERVAL_PRESETS.forEach { (mins, label) ->
                        val active = !useCustomInterval && selectedInterval == mins
                        ChoiceChip(
                            label = label,
                            selected = active,
                            enabled = !creating,
                            onClick = {
                                useCustomInterval = false
                                selectedInterval = mins
                            },
                        )
                    }
                    ChoiceChip(
                        label = "custom",
                        selected = useCustomInterval,
                        enabled = !creating,
                        onClick = { useCustomInterval = true },
                    )
                }

                if (useCustomInterval) {
                    OutlinedTextField(
                        value = customMinutesText,
                        onValueChange = { customMinutesText = it.filter(Char::isDigit).take(5) },
                        enabled = !creating,
                        singleLine = true,
                        label = { Text("Custom interval (minutes, min 15)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                Text(
                    text = "existing posts on setup",
                    style = BonyType.caption.copy(color = BonyColors.TextMute),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    BridgeInitialBackfill.entries.forEach { mode ->
                        ChoiceChip(
                            label = mode.label,
                            selected = backfill == mode,
                            enabled = !creating,
                            onClick = { backfill = mode },
                        )
                    }
                }

                Text(
                    text = "timestamp for bridged notes",
                    style = BonyType.caption.copy(color = BonyColors.TextMute),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    BridgeTimestampMode.entries.forEach { mode ->
                        ChoiceChip(
                            label = if (mode == BridgeTimestampMode.BRIDGED_TIME) {
                                "time bridged (default)"
                            } else {
                                "matched original time"
                            },
                            selected = timestampMode == mode,
                            enabled = !creating,
                            onClick = { timestampMode = mode },
                        )
                    }
                }
                Text(
                    text = if (timestampMode == BridgeTimestampMode.BRIDGED_TIME) {
                        "Notes are stamped with the time T-Post bridges them — always relay-safe."
                    } else {
                        "Notes keep the post's original publication time from the source platform; " +
                            "posts with a missing or impossible timestamp fall back to bridge time."
                    },
                    style = BonyType.caption.copy(color = BonyColors.TextMute),
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = !creating) { bridgePinnedComments = !bridgePinnedComments },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = bridgePinnedComments,
                        enabled = !creating,
                        onCheckedChange = { bridgePinnedComments = it },
                    )
                    Text(
                        text = selectedPlatform.pinnedCommentLabel,
                        style = BonyType.meta.copy(color = BonyColors.Text),
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = !creating) { includeSourceLink = !includeSourceLink },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = includeSourceLink,
                        enabled = !creating,
                        onCheckedChange = { includeSourceLink = it },
                    )
                    Text(
                        text = selectedPlatform.sourceLinkLabel,
                        style = BonyType.meta.copy(color = BonyColors.Text),
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = !creating) { skipVideos = !skipVideos },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = skipVideos,
                        enabled = !creating,
                        onCheckedChange = { skipVideos = it },
                    )
                    Text(
                        text = "Skip posts with videos",
                        style = BonyType.meta.copy(color = BonyColors.Text),
                    )
                }

                if (creating) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(BonyColors.SurfaceAlt)
                            .appBorder(1.dp, BonyColors.Rule)
                            .padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = BonyColors.Accent,
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = creationStepLabel ?: "Setting up bridge…",
                            style = BonyType.meta.copy(color = BonyColors.Text),
                        )
                    }
                }

                if (!creating && !error.isNullOrBlank()) {
                    Text(
                        text = error,
                        style = BonyType.caption.copy(color = BonyColors.Danger),
                    )
                }
            }
        },
        confirmButton = {
            val harborSelected = selectedPlatform == BridgePlatform.HARBOR
            val submittedInput = if (harborSelected) {
                "$profileInput|$harborIdentity"
            } else {
                profileInput
            }
            TextButton(
                enabled = !creating && profileInput.isNotBlank() &&
                    (!harborSelected || harborIdentity.length == 64),
                onClick = {
                    onCreate(
                        selectedPlatform, submittedInput, resolvedInterval, backfill,
                        includeSourceLink, bridgePinnedComments, timestampMode, skipVideos,
                    )
                },
            ) {
                Text(
                    text = if (creating) "CREATING…" else "CREATE BRIDGE",
                    style = BonyType.tag.copy(
                        color = if (!creating && profileInput.isNotBlank() &&
                            (selectedPlatform != BridgePlatform.HARBOR || harborIdentity.length == 64)
                        ) {
                            BonyColors.Accent
                        } else {
                            BonyColors.TextMute
                        },
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(enabled = !creating, onClick = onDismiss) {
                Text("CANCEL", style = BonyType.tag.copy(color = BonyColors.TextMute))
            }
        },
    )
}

@Composable
private fun EditIntervalDialog(
    bridge: FacebookBridgeEntity,
    onDismiss: () -> Unit,
    onSave: (Int) -> Unit,
) {
    val isPreset = INTERVAL_PRESETS.any { it.first == bridge.syncIntervalMinutes }
    var selectedInterval by remember { mutableIntStateOf(bridge.syncIntervalMinutes) }
    var useCustom by remember { mutableStateOf(!isPreset) }
    var customText by remember { mutableStateOf(bridge.syncIntervalMinutes.toString()) }

    val resolved = if (useCustom) {
        customText.toIntOrNull()?.coerceAtLeast(FacebookBridgeAlarmScheduler.MIN_INTERVAL_MINUTES)
            ?: bridge.syncIntervalMinutes
    } else {
        selectedInterval
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("sync interval", style = BonyType.body.copy(color = BonyColors.Text)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Alarm wakeup interval for ${bridge.fbName}",
                    style = BonyType.meta.copy(color = BonyColors.TextMute),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    INTERVAL_PRESETS.forEach { (mins, label) ->
                        ChoiceChip(
                            label = label,
                            selected = !useCustom && selectedInterval == mins,
                            onClick = {
                                useCustom = false
                                selectedInterval = mins
                            },
                        )
                    }
                    ChoiceChip(
                        label = "custom",
                        selected = useCustom,
                        onClick = { useCustom = true },
                    )
                }
                if (useCustom) {
                    OutlinedTextField(
                        value = customText,
                        onValueChange = { customText = it.filter(Char::isDigit).take(5) },
                        singleLine = true,
                        label = { Text("Minutes (min 15)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(resolved) }) {
                Text("SAVE", style = BonyType.tag.copy(color = BonyColors.Accent))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("CANCEL", style = BonyType.tag.copy(color = BonyColors.TextMute))
            }
        },
    )
}

@Composable
private fun DeleteBridgeDialog(
    bridge: FacebookBridgeEntity,
    onDismiss: () -> Unit,
    onConfirm: (Boolean) -> Unit,
) {
    var alsoDeleteAccount by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("delete bridge?", style = BonyType.body.copy(color = BonyColors.Text)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "This stops alarm wakeups and removes the bridge for ${bridge.fbName}.",
                    style = BonyType.meta.copy(color = BonyColors.TextMute),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { alsoDeleteAccount = !alsoDeleteAccount },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = alsoDeleteAccount,
                        onCheckedChange = { alsoDeleteAccount = it },
                    )
                    Text(
                        text = "Also delete the mirrored Nostr account from this device",
                        style = BonyType.meta.copy(color = BonyColors.Text),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(alsoDeleteAccount) }) {
                Text("DELETE", style = BonyType.tag.copy(color = BonyColors.Danger))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("CANCEL", style = BonyType.tag.copy(color = BonyColors.TextMute))
            }
        },
    )
}

@Composable
private fun ExportBridgeDialog(
    bridge: FacebookBridgeEntity,
    exporting: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onExport: (passphrase: String) -> Unit,
) {
    var passphrase by remember { mutableStateOf("") }
    var confirmPassphrase by remember { mutableStateOf("") }
    var showPassphrase by remember { mutableStateOf(false) }

    val minLen = FacebookBridgeBackupCrypto.MIN_PASSPHRASE_LENGTH
    val validationError = when {
        passphrase.isNotEmpty() && passphrase.length < minLen ->
            "Passphrase must be at least $minLen characters."
        confirmPassphrase.isNotEmpty() && passphrase != confirmPassphrase ->
            "Passphrases do not match."
        else -> null
    }
    val canSubmit = !exporting && passphrase.length >= minLen && passphrase == confirmPassphrase

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "export encrypted bridge",
                style = BonyType.body.copy(color = BonyColors.Text),
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "Creates an AES-256-GCM encrypted .tpost-bridge file for ${bridge.fbName} containing its Nostr private key, settings, and bridged-post history so you can move it to another phone.",
                    style = BonyType.meta.copy(color = BonyColors.TextMute),
                )
                OutlinedTextField(
                    value = passphrase,
                    onValueChange = { passphrase = it },
                    enabled = !exporting,
                    singleLine = true,
                    label = { Text("Encryption passphrase (min $minLen chars)") },
                    visualTransformation = if (showPassphrase) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = confirmPassphrase,
                    onValueChange = { confirmPassphrase = it },
                    enabled = !exporting,
                    singleLine = true,
                    label = { Text("Confirm passphrase") },
                    visualTransformation = if (showPassphrase) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = !exporting) { showPassphrase = !showPassphrase },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = showPassphrase,
                        enabled = !exporting,
                        onCheckedChange = { showPassphrase = it },
                    )
                    Text(
                        text = "Show passphrase",
                        style = BonyType.meta.copy(color = BonyColors.Text),
                    )
                }
                val displayError = validationError ?: error
                if (!displayError.isNullOrBlank()) {
                    Text(
                        text = displayError,
                        style = BonyType.caption.copy(color = BonyColors.Danger),
                    )
                }
                if (exporting) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = BonyColors.Accent,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "Encrypting bridge backup…",
                            style = BonyType.meta.copy(color = BonyColors.Text),
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = canSubmit,
                onClick = { onExport(passphrase) },
            ) {
                Text(
                    text = if (exporting) "ENCRYPTING…" else "SAVE FILE",
                    style = BonyType.tag.copy(
                        color = if (canSubmit) BonyColors.Accent else BonyColors.TextMute,
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(enabled = !exporting, onClick = onDismiss) {
                Text("CANCEL", style = BonyType.tag.copy(color = BonyColors.TextMute))
            }
        },
    )
}

@Composable
private fun ImportBridgeDialog(
    fileName: String,
    importing: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onImport: (passphrase: String) -> Unit,
) {
    var passphrase by remember { mutableStateOf("") }
    var showPassphrase by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "import encrypted bridge",
                style = BonyType.body.copy(color = BonyColors.Text),
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "File: $fileName",
                    style = BonyType.caption.copy(color = BonyColors.Accent),
                )
                Text(
                    text = "Enter the passphrase used when exporting this bridge. Its Nostr account key, sync settings, and bridged-post log will be restored onto this phone.",
                    style = BonyType.meta.copy(color = BonyColors.TextMute),
                )
                OutlinedTextField(
                    value = passphrase,
                    onValueChange = { passphrase = it },
                    enabled = !importing,
                    singleLine = true,
                    label = { Text("Backup passphrase") },
                    visualTransformation = if (showPassphrase) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = !importing) { showPassphrase = !showPassphrase },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = showPassphrase,
                        enabled = !importing,
                        onCheckedChange = { showPassphrase = it },
                    )
                    Text(
                        text = "Show passphrase",
                        style = BonyType.meta.copy(color = BonyColors.Text),
                    )
                }
                if (!error.isNullOrBlank()) {
                    Text(
                        text = error,
                        style = BonyType.caption.copy(color = BonyColors.Danger),
                    )
                }
                if (importing) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = BonyColors.Accent,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "Decrypting & restoring bridge…",
                            style = BonyType.meta.copy(color = BonyColors.Text),
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !importing && passphrase.isNotEmpty(),
                onClick = { onImport(passphrase) },
            ) {
                Text(
                    text = if (importing) "IMPORTING…" else "IMPORT",
                    style = BonyType.tag.copy(
                        color = if (!importing && passphrase.isNotEmpty()) BonyColors.Accent else BonyColors.TextMute,
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(enabled = !importing, onClick = onDismiss) {
                Text("CANCEL", style = BonyType.tag.copy(color = BonyColors.TextMute))
            }
        },
    )
}

@Composable
private fun ChoiceChip(
    label: String,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .appBorder(1.dp, if (selected) BonyColors.Accent else BonyColors.Rule)
            .background(if (selected) BonyColors.SurfaceAlt else BonyColors.Bg)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        Text(
            text = label,
            style = BonyType.caption.copy(
                color = if (selected) BonyColors.Accent else BonyColors.TextMute,
            ),
        )
    }
}

private fun formatShortTime(epochMillis: Long): String {
    val diff = epochMillis - System.currentTimeMillis()
    val absDiff = kotlin.math.abs(diff)
    return when {
        absDiff < 60_000L -> if (diff >= 0) "soon" else "just now"
        absDiff < 3_600_000L -> {
            val m = absDiff / 60_000L
            if (diff >= 0) "in ${m}m" else "${m}m ago"
        }
        absDiff < 24 * 3_600_000L -> SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(epochMillis))
        else -> SimpleDateFormat("MMM d, h:mm a", Locale.getDefault()).format(Date(epochMillis))
    }
}
