package social.tbone.ui.tools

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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.outlined.Audiotrack
import androidx.compose.material.icons.outlined.CalendarToday
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import social.tbone.account.SignerType
import social.tbone.db.BlossomBlobEntity
import social.tbone.db.ScheduledNoteEntity
import social.tbone.media.MediaFormat
import social.tbone.media.VideoUploadQuality
import social.tbone.nostr.Nip19
import social.tbone.schedule.ScheduledNoteEventBuilder
import social.tbone.ui.theme.BonyColors
import social.tbone.ui.theme.BonyType
import social.tbone.ui.theme.appBorder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Shared note writer borrowed from upstream T-Bone's Write tab (`ComposeScreen`)
 * with all Blossom upload options (image, video, audio + original audio toggle,
 * arbitrary file, Blossom server selector chips, media gallery picker,
 * hashtags, NIP-36 content warning, NIP-88 poll builder, preview) PLUS a date &
 * time scheduler for [ScheduledNoteEntity.MODE_SCHEDULED] or armed-queue saving
 * for [ScheduledNoteEntity.MODE_DEAD_MAN_SWITCH].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScheduledNoteComposerScreen(
    mode: String,
    editNoteId: Long? = null,
    onBack: () -> Unit,
    viewModel: ScheduledNoteViewModel = hiltViewModel(),
) {
    val isDeadMan = mode == ScheduledNoteEntity.MODE_DEAD_MAN_SWITCH
    val accounts by viewModel.accounts.collectAsStateWithLifecycle()
    val activeAccount by viewModel.activeAccount.collectAsStateWithLifecycle()
    val blossomServers by viewModel.blossomServers.collectAsStateWithLifecycle()
    val blossomBeaverMode by viewModel.blossomBeaverMode.collectAsStateWithLifecycle()
    val mediaBlobs by viewModel.mediaBlobs.collectAsStateWithLifecycle()
    val dmsState by viewModel.dmsState.collectAsStateWithLifecycle()
    val work by viewModel.work.collectAsStateWithLifecycle()

    var selectedAccountPubkey by rememberSaveable { mutableStateOf("") }
    var selectedBlossomServer by rememberSaveable { mutableStateOf<String?>(null) }
    var preserveOriginalAudio by rememberSaveable { mutableStateOf(false) }
    var videoQuality by rememberSaveable { mutableStateOf(VideoUploadQuality.MID) }

    var fieldValue by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(""))
    }
    var contentWarning by rememberSaveable { mutableStateOf("") }
    var showCwField by rememberSaveable { mutableStateOf(false) }
    var tagInput by rememberSaveable { mutableStateOf("") }
    var tagList by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }

    // NIP-88 poll state (borrowed from upstream T-Bone Write tab)
    var pollEnabled by rememberSaveable { mutableStateOf(false) }
    var pollOptions by rememberSaveable { mutableStateOf(listOf("", "")) }
    var pollMultiple by rememberSaveable { mutableStateOf(false) }

    // Schedule timestamp (default: 1 hour from now, rounded to next 5 minutes)
    var scheduledAtMillis by rememberSaveable {
        mutableLongStateOf(((System.currentTimeMillis() + 3_600_000L) / 300_000L + 1L) * 300_000L)
    }

    var showDatePicker by remember { mutableStateOf(false) }
    var showTimePicker by remember { mutableStateOf(false) }
    var showMediaLibraryPicker by remember { mutableStateOf(false) }
    var showPreview by remember { mutableStateOf(false) }
    var loadedEdit by remember(editNoteId) { mutableStateOf(false) }

    // Default selected account to activeAccount (preferring a LOCAL_KEY account if available)
    LaunchedEffect(activeAccount, accounts, loadedEdit) {
        if (selectedAccountPubkey.isBlank()) {
            selectedAccountPubkey = activeAccount?.pubkey
                ?: accounts.firstOrNull { it.signerType == SignerType.LOCAL_KEY }?.pubkey
                ?: accounts.firstOrNull()?.pubkey
                ?: ""
        }
    }

    // Load existing note when editing
    LaunchedEffect(editNoteId) {
        if (editNoteId != null && editNoteId > 0L && !loadedEdit) {
            val existing = viewModel.loadNote(editNoteId)
            if (existing != null) {
                selectedAccountPubkey = existing.accountPubkey
                selectedBlossomServer = existing.blossomServer
                fieldValue = TextFieldValue(existing.content, TextRange(existing.content.length))
                if (existing.scheduledAtMillis > 0L) {
                    scheduledAtMillis = existing.scheduledAtMillis
                }
                val extras = ScheduledNoteEventBuilder.parseDraftExtras(existing)
                contentWarning = extras.contentWarning
                showCwField = extras.contentWarning.isNotBlank()
                tagList = extras.extraHashtags
                pollEnabled = extras.pollEnabled
                pollOptions = extras.pollOptions
                pollMultiple = extras.pollMultiple
            }
            loadedEdit = true
        }
    }

    fun appendLine(textToInsert: String) {
        val current = fieldValue.text
        val next = if (current.isBlank()) textToInsert else "${current.trimEnd()}\n\n$textToInsert"
        fieldValue = TextFieldValue(next, TextRange(next.length))
    }

    fun insertAtCaret(token: String) {
        val t = fieldValue.text
        val start = fieldValue.selection.start.coerceIn(0, t.length)
        val end = fieldValue.selection.end.coerceIn(0, t.length)
        val next = t.substring(0, start) + token + t.substring(end)
        val newPos = start + token.length
        fieldValue = TextFieldValue(next, TextRange(newPos))
    }

    // Upstream T-Bone Write tab media pickers (Blossom uploads)
    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        uris.forEach { uri ->
            viewModel.uploadAttachment(uri, "image", selectedAccountPubkey, selectedBlossomServer, false) { url ->
                appendLine(url)
            }
        }
    }
    val videoPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        uris.forEach { uri ->
            viewModel.uploadAttachment(uri, "video", selectedAccountPubkey, selectedBlossomServer, false, videoQuality) { url ->
                appendLine(url)
            }
        }
    }
    val audioPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        uris.forEach { uri ->
            viewModel.uploadAttachment(uri, "audio", selectedAccountPubkey, selectedBlossomServer, preserveOriginalAudio) { url ->
                appendLine(url)
            }
        }
    }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        uris.forEach { uri ->
            viewModel.uploadAttachment(uri, "file", selectedAccountPubkey, selectedBlossomServer, false) { url ->
                appendLine(url)
            }
        }
    }

    val selectedAccount = accounts.firstOrNull { it.pubkey == selectedAccountPubkey }
    val nonLocalKeyWarning = selectedAccount != null && selectedAccount.signerType != SignerType.LOCAL_KEY

    val dateFormatter = remember { SimpleDateFormat("EEE, MMM d, yyyy", Locale.getDefault()) }
    val timeFormatter = remember { SimpleDateFormat("h:mm a", Locale.getDefault()) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(BonyColors.Bg)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding(),
    ) {
        // ── Top bar ──────────────────────────────────────────────────────────
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                contentDescription = "Back",
                tint = BonyColors.Text,
                modifier = Modifier
                    .size(24.dp)
                    .clickable(onClick = onBack),
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text = when {
                    isDeadMan && editNoteId != null -> "edit dead man's note"
                    isDeadMan -> "dead man's note"
                    editNoteId != null -> "edit scheduled note"
                    else -> "schedule note"
                },
                style = BonyType.body.copy(color = BonyColors.Text),
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "preview",
                style = BonyType.caption.copy(color = BonyColors.TextDim),
                modifier = Modifier
                    .appBorder(1.dp, BonyColors.Rule)
                    .clickable { showPreview = true }
                    .padding(horizontal = 8.dp, vertical = 5.dp),
            )
            Spacer(Modifier.width(8.dp))
            val canSave = fieldValue.text.isNotBlank() && selectedAccountPubkey.isNotBlank() &&
                !work.saving && work.uploadingKind == null
            Text(
                text = if (work.saving) "saving…" else if (isDeadMan) "arm note" else "schedule",
                style = BonyType.caption.copy(
                    color = if (canSave) BonyColors.Bg else BonyColors.TextMute,
                ),
                modifier = Modifier
                    .background(if (canSave) BonyColors.Accent else BonyColors.SurfaceAlt)
                    .appBorder(1.dp, if (canSave) BonyColors.Accent else BonyColors.Rule)
                    .clickable(enabled = canSave) {
                        viewModel.saveNote(
                            existingId = editNoteId,
                            mode = mode,
                            accountPubkey = selectedAccountPubkey,
                            content = fieldValue.text,
                            extraHashtags = tagList,
                            contentWarning = contentWarning,
                            pollEnabled = pollEnabled,
                            pollOptions = pollOptions,
                            pollMultiple = pollMultiple,
                            blossomServer = selectedBlossomServer,
                            scheduledAtMillis = scheduledAtMillis,
                            onSaved = onBack,
                        )
                    }
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            )
        }
        Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(BonyColors.Rule))

        // ── Scrollable body ──────────────────────────────────────────────────
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Banners
            work.error?.let { err ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .appBorder(1.dp, BonyColors.Danger)
                        .background(BonyColors.Surface)
                        .padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(err, style = BonyType.meta.copy(color = BonyColors.Danger), modifier = Modifier.weight(1f))
                    Text("×", style = BonyType.body.copy(color = BonyColors.TextMute), modifier = Modifier.clickable { viewModel.clearBanner() })
                }
            }
            work.message?.let { msg ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .appBorder(1.dp, BonyColors.Accent)
                        .background(BonyColors.Surface)
                        .padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(msg, style = BonyType.meta.copy(color = BonyColors.Accent), modifier = Modifier.weight(1f))
                    Text("×", style = BonyType.body.copy(color = BonyColors.TextMute), modifier = Modifier.clickable { viewModel.clearBanner() })
                }
            }

            // ── Account picker ───────────────────────────────────────────────
            if (accounts.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("publish as", style = BonyType.caption.copy(color = BonyColors.TextMute))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        accounts.forEach { acc ->
                            val label = acc.displayName?.takeIf { it.isNotBlank() }
                                ?: runCatching { Nip19.hexToNpub(acc.pubkey).take(12) + "…" }.getOrDefault(acc.pubkey.take(10))
                            val selected = acc.pubkey == selectedAccountPubkey
                            Text(
                                text = label,
                                style = BonyType.caption.copy(
                                    color = if (selected) BonyColors.Bg else BonyColors.TextDim,
                                ),
                                modifier = Modifier
                                    .background(if (selected) BonyColors.Accent else BonyColors.SurfaceAlt)
                                    .appBorder(1.dp, if (selected) BonyColors.Accent else BonyColors.Rule)
                                    .clickable { selectedAccountPubkey = acc.pubkey }
                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                            )
                        }
                    }
                    if (nonLocalKeyWarning) {
                        Text(
                            text = "Note: ${selectedAccount?.signerType?.name?.lowercase()} accounts cannot sign automatically while the phone is locked. Use a local-key account for unattended background publishing.",
                            style = BonyType.caption.copy(color = BonyColors.Danger),
                        )
                    }
                }
            }

            // ── Date & Time Selector (Scheduled) OR Armed Info (Dead Man's) ──
            if (isDeadMan) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .appBorder(1.dp, BonyColors.AccentDim)
                        .background(BonyColors.Surface)
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "dead man's switch trigger",
                        style = BonyType.caption.copy(color = BonyColors.Accent),
                    )
                    Text(
                        text = "Stored locally. Automatically published if you do not unlock T-Post within ${ScheduledNoteEventBuilder.formatIntervalHours(dmsState.intervalHours)}.",
                        style = BonyType.meta.copy(color = BonyColors.TextDim),
                    )
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .appBorder(1.dp, BonyColors.RuleStrong)
                        .background(BonyColors.Surface)
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("publish date & time", style = BonyType.caption.copy(color = BonyColors.TextMute))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .appBorder(1.dp, BonyColors.AccentDim)
                                .background(BonyColors.SurfaceAlt)
                                .clickable { showDatePicker = true }
                                .padding(horizontal = 10.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.CalendarToday,
                                contentDescription = "Pick date",
                                tint = BonyColors.Accent,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = dateFormatter.format(Date(scheduledAtMillis)),
                                style = BonyType.meta.copy(color = BonyColors.Text),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Row(
                            modifier = Modifier
                                .appBorder(1.dp, BonyColors.AccentDim)
                                .background(BonyColors.SurfaceAlt)
                                .clickable { showTimePicker = true }
                                .padding(horizontal = 10.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Schedule,
                                contentDescription = "Pick time",
                                tint = BonyColors.Accent,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = timeFormatter.format(Date(scheduledAtMillis)),
                                style = BonyType.meta.copy(color = BonyColors.Text),
                            )
                        }
                    }

                    // Quick schedule presets
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        SchedulePresetChip("+15m") { scheduledAtMillis = System.currentTimeMillis() + 15 * 60_000L }
                        SchedulePresetChip("+1h") { scheduledAtMillis = System.currentTimeMillis() + 60 * 60_000L }
                        SchedulePresetChip("+6h") { scheduledAtMillis = System.currentTimeMillis() + 6 * 3_600_000L }
                        SchedulePresetChip("tomorrow 9am") {
                            val cal = Calendar.getInstance().apply {
                                add(Calendar.DAY_OF_YEAR, 1)
                                set(Calendar.HOUR_OF_DAY, 9)
                                set(Calendar.MINUTE, 0)
                                set(Calendar.SECOND, 0)
                                set(Calendar.MILLISECOND, 0)
                            }
                            scheduledAtMillis = cal.timeInMillis
                        }
                        SchedulePresetChip("+7 days") { scheduledAtMillis = System.currentTimeMillis() + 7L * 24 * 3_600_000L }
                    }
                }
            }

            // ── Note editor (borrowed upstream T-Bone Write style) ───────────
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 160.dp)
                    .appBorder(1.dp, BonyColors.Rule)
                    .background(BonyColors.Surface)
                    .padding(12.dp),
            ) {
                if (fieldValue.text.isEmpty()) {
                    Text(
                        text = if (isDeadMan) {
                            "write your dead man's switch note… attach media or paste links below"
                        } else {
                            "write your note… it will be stored locally and published automatically at the set time"
                        },
                        style = BonyType.body.copy(color = BonyColors.TextMute),
                    )
                }
                BasicTextField(
                    value = fieldValue,
                    onValueChange = { fieldValue = it },
                    textStyle = BonyType.body.copy(color = BonyColors.Text),
                    cursorBrush = SolidColor(BonyColors.Accent),
                    keyboardOptions = KeyboardCapitalization.Sentences.let {
                        KeyboardOptions(capitalization = it)
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 140.dp),
                )
            }

            // ── Optional NIP-36 Content Warning ──────────────────────────────
            if (showCwField) {
                OutlinedTextField(
                    value = contentWarning,
                    onValueChange = { contentWarning = it },
                    singleLine = true,
                    label = { Text("Content warning (NIP-36, optional)") },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            // ── Extra Hashtags ───────────────────────────────────────────────
            if (tagList.isNotEmpty() || tagInput.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    tagList.forEach { t ->
                        Row(
                            modifier = Modifier
                                .appBorder(1.dp, BonyColors.AccentDim)
                                .background(BonyColors.SurfaceAlt)
                                .clickable { tagList = tagList - t }
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("#$t", style = BonyType.caption.copy(color = BonyColors.Accent))
                            Spacer(Modifier.width(4.dp))
                            Icon(Icons.Outlined.Close, contentDescription = "Remove", tint = BonyColors.TextMute, modifier = Modifier.size(12.dp))
                        }
                    }
                }
            }

            // ── NIP-88 Poll Builder (borrowed from upstream T-Bone Write) ────
            if (pollEnabled) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .appBorder(1.dp, BonyColors.AccentDim)
                        .background(BonyColors.Surface)
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("NIP-88 poll options", style = BonyType.caption.copy(color = BonyColors.Accent), modifier = Modifier.weight(1f))
                        Text(
                            text = if (pollMultiple) "multi-choice ✓" else "single choice",
                            style = BonyType.caption.copy(color = if (pollMultiple) BonyColors.Accent else BonyColors.TextMute),
                            modifier = Modifier
                                .appBorder(1.dp, BonyColors.Rule)
                                .clickable { pollMultiple = !pollMultiple }
                                .padding(horizontal = 7.dp, vertical = 3.dp),
                        )
                    }
                    pollOptions.forEachIndexed { idx, value ->
                        OutlinedTextField(
                            value = value,
                            onValueChange = { next ->
                                pollOptions = pollOptions.toMutableList().also { it[idx] = next }
                            },
                            singleLine = true,
                            label = { Text("Option ${idx + 1}") },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (pollOptions.size < 6) {
                            Text(
                                text = "+ add option",
                                style = BonyType.caption.copy(color = BonyColors.Accent),
                                modifier = Modifier.clickable { pollOptions = pollOptions + "" },
                            )
                        }
                        if (pollOptions.size > 2) {
                            Text(
                                text = "remove last",
                                style = BonyType.caption.copy(color = BonyColors.TextMute),
                                modifier = Modifier.clickable { pollOptions = pollOptions.dropLast(1) },
                            )
                        }
                    }
                }
            }

            // ── Blossom Server Selector (borrowed from upstream T-Bone Write) ─
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("blossom upload server", style = BonyType.caption.copy(color = BonyColors.TextMute))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    item {
                        BlossomServerChip(
                            label = "AUTO",
                            selected = selectedBlossomServer == null,
                            onClick = { selectedBlossomServer = null },
                        )
                    }
                    items(blossomServers) { server ->
                        BlossomServerChip(
                            label = MediaFormat.host(server),
                            selected = selectedBlossomServer == server,
                            onClick = { selectedBlossomServer = server },
                        )
                    }
                }
                if (blossomBeaverMode) {
                    Text(
                        text = "beaver mode — auto uploads follow your published Blossom list " +
                            "(kind 10063); pick a server to use only that one",
                        style = BonyType.metaDim.copy(color = BonyColors.TextMute),
                    )
                }
            }

            // ── Upstream T-Bone Write Media & Tools Bar ──────────────────────
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .appBorder(1.dp, BonyColors.Rule)
                    .background(BonyColors.Surface)
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    WriterMediaButton(
                        icon = Icons.Filled.Image,
                        label = "image",
                        uploading = work.uploadingKind == "image",
                        enabled = work.uploadingKind == null,
                        onClick = { imagePicker.launch("image/*") },
                    )
                    WriterMediaButton(
                        icon = Icons.Filled.Videocam,
                        label = "video",
                        uploading = work.uploadingKind == "video",
                        enabled = work.uploadingKind == null,
                        onClick = { videoPicker.launch("video/*") },
                    )
                    WriterMediaButton(
                        icon = Icons.Outlined.Audiotrack,
                        label = "audio",
                        uploading = work.uploadingKind == "audio",
                        enabled = work.uploadingKind == null,
                        onClick = { audioPicker.launch("audio/*") },
                    )
                    WriterMediaButton(
                        icon = Icons.Filled.AttachFile,
                        label = "file",
                        uploading = work.uploadingKind == "file",
                        enabled = work.uploadingKind == null,
                        onClick = { filePicker.launch("*/*") },
                    )
                    WriterMediaButton(
                        icon = Icons.Outlined.PhotoLibrary,
                        label = "media",
                        uploading = false,
                        enabled = work.uploadingKind == null,
                        onClick = { showMediaLibraryPicker = true },
                    )
                }

                // Secondary row: original audio, #, CW, poll, char count
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (preserveOriginalAudio) "original audio · keep tags ✓" else "original audio",
                        style = BonyType.caption.copy(
                            color = if (preserveOriginalAudio) BonyColors.Accent else BonyColors.TextMute,
                        ),
                        modifier = Modifier
                            .appBorder(1.dp, if (preserveOriginalAudio) BonyColors.AccentDim else BonyColors.Rule)
                            .clickable(enabled = work.uploadingKind == null) {
                                preserveOriginalAudio = !preserveOriginalAudio
                            }
                            .padding(horizontal = 7.dp, vertical = 4.dp),
                    )
                    // Video quality pickers (apply to the next video picked):
                    // 720p two-pass transcode via the bundled FFmpeg library.
                    Text(
                        text = "video quality",
                        style = BonyType.caption.copy(color = BonyColors.TextMute),
                        modifier = Modifier.padding(horizontal = 2.dp),
                    )
                    VideoUploadQuality.entries.forEach { quality ->
                        Text(
                            text = quality.label,
                            style = BonyType.caption.copy(
                                color = if (videoQuality == quality) BonyColors.Accent else BonyColors.TextMute,
                            ),
                            modifier = Modifier
                                .appBorder(1.dp, if (videoQuality == quality) BonyColors.AccentDim else BonyColors.Rule)
                                .clickable(enabled = work.uploadingKind == null) {
                                    videoQuality = quality
                                }
                                .padding(horizontal = 7.dp, vertical = 4.dp),
                        )
                    }
                    Text(
                        text = "#",
                        style = BonyType.meta.copy(color = BonyColors.TextDim),
                        modifier = Modifier
                            .appBorder(1.dp, BonyColors.Rule)
                            .clickable { insertAtCaret("#") }
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                    Text(
                        text = if (showCwField) "CW ✓" else "CW",
                        style = BonyType.caption.copy(
                            color = if (showCwField) BonyColors.Accent else BonyColors.TextMute,
                        ),
                        modifier = Modifier
                            .appBorder(1.dp, if (showCwField) BonyColors.AccentDim else BonyColors.Rule)
                            .clickable { showCwField = !showCwField }
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                    Text(
                        text = if (pollEnabled) "poll ✓" else "poll",
                        style = BonyType.caption.copy(
                            color = if (pollEnabled) BonyColors.Accent else BonyColors.TextMute,
                        ),
                        modifier = Modifier
                            .appBorder(1.dp, if (pollEnabled) BonyColors.AccentDim else BonyColors.Rule)
                            .clickable { pollEnabled = !pollEnabled }
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = "${fieldValue.text.length} / ∞",
                        style = BonyType.caption.copy(color = BonyColors.TextMute),
                    )
                }

                if (preserveOriginalAudio) {
                    Text(
                        text = "Uploads audio unchanged, including embedded tags and artwork. Review it first; private metadata may be retained.",
                        style = BonyType.caption.copy(color = BonyColors.TextMute),
                    )
                }
            }
        }
    }

    // ── Material3 DatePickerDialog ───────────────────────────────────────────
    if (showDatePicker) {
        val localCal = remember(scheduledAtMillis) {
            Calendar.getInstance().apply { timeInMillis = scheduledAtMillis }
        }
        val initialUtcMillis = remember(scheduledAtMillis) {
            Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
                clear()
                set(localCal.get(Calendar.YEAR), localCal.get(Calendar.MONTH), localCal.get(Calendar.DAY_OF_MONTH))
            }.timeInMillis
        }
        val datePickerState = rememberDatePickerState(initialSelectedDateMillis = initialUtcMillis)
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(
                    onClick = {
                        datePickerState.selectedDateMillis?.let { pickedUtc ->
                            val utcCal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
                                timeInMillis = pickedUtc
                            }
                            val updated = Calendar.getInstance().apply {
                                timeInMillis = scheduledAtMillis
                                set(Calendar.YEAR, utcCal.get(Calendar.YEAR))
                                set(Calendar.MONTH, utcCal.get(Calendar.MONTH))
                                set(Calendar.DAY_OF_MONTH, utcCal.get(Calendar.DAY_OF_MONTH))
                            }
                            scheduledAtMillis = updated.timeInMillis
                        }
                        showDatePicker = false
                    },
                ) {
                    Text("ok", color = BonyColors.Accent)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDatePicker = false }) {
                    Text("cancel", color = BonyColors.TextMute)
                }
            },
        ) {
            DatePicker(state = datePickerState)
        }
    }

    // ── Material3 TimePicker Dialog ──────────────────────────────────────────
    if (showTimePicker) {
        val cal = remember(scheduledAtMillis) {
            Calendar.getInstance().apply { timeInMillis = scheduledAtMillis }
        }
        val timePickerState = rememberTimePickerState(
            initialHour = cal.get(Calendar.HOUR_OF_DAY),
            initialMinute = cal.get(Calendar.MINUTE),
        )
        AlertDialog(
            onDismissRequest = { showTimePicker = false },
            title = { Text("select time", style = BonyType.body.copy(color = BonyColors.Text)) },
            text = { TimePicker(state = timePickerState) },
            confirmButton = {
                TextButton(
                    onClick = {
                        val updated = Calendar.getInstance().apply {
                            timeInMillis = scheduledAtMillis
                            set(Calendar.HOUR_OF_DAY, timePickerState.hour)
                            set(Calendar.MINUTE, timePickerState.minute)
                            set(Calendar.SECOND, 0)
                            set(Calendar.MILLISECOND, 0)
                        }
                        scheduledAtMillis = updated.timeInMillis
                        showTimePicker = false
                    },
                ) {
                    Text("ok", color = BonyColors.Accent)
                }
            },
            dismissButton = {
                TextButton(onClick = { showTimePicker = false }) {
                    Text("cancel", color = BonyColors.TextMute)
                }
            },
        )
    }

    // ── Pick from T-Post MEDIA Library Dialog ────────────────────────────────
    if (showMediaLibraryPicker) {
        MediaLibraryInsertDialog(
            blobs = mediaBlobs,
            onSelect = { blob ->
                appendLine(blob.url)
                showMediaLibraryPicker = false
            },
            onDismiss = { showMediaLibraryPicker = false },
        )
    }

    // ── Note Preview Dialog ──────────────────────────────────────────────────
    if (showPreview) {
        AlertDialog(
            onDismissRequest = { showPreview = false },
            title = { Text("note preview", style = BonyType.body.copy(color = BonyColors.Text)) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (contentWarning.isNotBlank()) {
                        Text("CW: $contentWarning", style = BonyType.caption.copy(color = BonyColors.Danger))
                    }
                    Text(
                        text = fieldValue.text.ifBlank { "(empty note)" },
                        style = BonyType.body.copy(color = BonyColors.Text),
                    )
                    if (pollEnabled) {
                        val validOpts = pollOptions.map { it.trim() }.filter { it.isNotEmpty() }
                        if (validOpts.size >= 2) {
                            Text("Poll (${if (pollMultiple) "multiple" else "single"}):", style = BonyType.caption.copy(color = BonyColors.Accent))
                            validOpts.forEachIndexed { i, opt ->
                                Text("  ${i + 1}. $opt", style = BonyType.meta.copy(color = BonyColors.TextDim))
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showPreview = false }) {
                    Text("close", color = BonyColors.Accent)
                }
            },
        )
    }
}

@Composable
private fun SchedulePresetChip(label: String, onClick: () -> Unit) {
    Text(
        text = label,
        style = BonyType.caption.copy(color = BonyColors.TextDim),
        modifier = Modifier
            .appBorder(1.dp, BonyColors.Rule)
            .background(BonyColors.SurfaceAlt)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp),
    )
}

@Composable
private fun BlossomServerChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Text(
        text = label,
        style = BonyType.caption.copy(color = if (selected) BonyColors.Bg else BonyColors.TextMute),
        modifier = Modifier
            .background(if (selected) BonyColors.Accent else BonyColors.Bg)
            .appBorder(1.dp, if (selected) BonyColors.Accent else BonyColors.Rule)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
    )
}

@Composable
private fun WriterMediaButton(
    icon: ImageVector,
    label: String,
    uploading: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 4.dp),
    ) {
        if (uploading) {
            CircularProgressIndicator(
                modifier = Modifier.size(14.dp),
                color = BonyColors.Accent,
                strokeWidth = 1.5.dp,
            )
        } else {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = BonyColors.Accent,
                modifier = Modifier.size(16.dp),
            )
        }
        Spacer(Modifier.width(4.dp))
        Text(
            text = if (uploading) "uploading…" else label,
            style = BonyType.meta.copy(color = if (uploading) BonyColors.Accent else BonyColors.TextDim),
        )
    }
}

@Composable
private fun MediaLibraryInsertDialog(
    blobs: List<BlossomBlobEntity>,
    onSelect: (BlossomBlobEntity) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("insert from media", style = BonyType.body.copy(color = BonyColors.Text)) },
        text = {
            if (blobs.isEmpty()) {
                Text(
                    text = "No files in your Media gallery yet. Upload a file or add a Blossom link on the MEDIA tab.",
                    style = BonyType.meta.copy(color = BonyColors.TextMute),
                )
            } else {
                LazyColumn(
                    modifier = Modifier.heightIn(max = 320.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(blobs, key = { it.id }) { blob ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .appBorder(1.dp, BonyColors.Rule)
                                .background(BonyColors.SurfaceAlt)
                                .clickable { onSelect(blob) }
                                .padding(8.dp),
                        ) {
                            Text(
                                text = blob.name,
                                style = BonyType.meta.copy(color = BonyColors.Text),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "${MediaFormat.host(blob.server)} · ${blob.mime}",
                                style = BonyType.caption.copy(color = BonyColors.TextMute),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("close", color = BonyColors.TextMute)
            }
        },
    )
}
