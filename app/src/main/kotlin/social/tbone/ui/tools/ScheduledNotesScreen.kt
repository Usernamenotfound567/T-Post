package social.tbone.ui.tools

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import social.tbone.db.ScheduledNoteEntity
import social.tbone.schedule.ScheduledNoteEventBuilder
import social.tbone.ui.theme.BonyColors
import social.tbone.ui.theme.BonyType
import social.tbone.ui.theme.appBorder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun ScheduledNotesScreen(
    onBack: () -> Unit,
    onComposeNew: () -> Unit,
    onEditNote: (Long) -> Unit,
    viewModel: ScheduledNoteViewModel = hiltViewModel(),
) {
    val notes by viewModel.scheduledNotes.collectAsStateWithLifecycle()
    val work by viewModel.work.collectAsStateWithLifecycle()
    var deleteConfirmId by remember { mutableStateOf<Long?>(null) }

    var nowMillis by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(30_000L)
            nowMillis = System.currentTimeMillis()
        }
    }

    val dateTimeFmt = remember { SimpleDateFormat("EEE, MMM d · h:mm a", Locale.getDefault()) }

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
                text = "scheduled notes",
                style = BonyType.body.copy(color = BonyColors.Text),
                modifier = Modifier.weight(1f),
            )
            Row(
                modifier = Modifier
                    .appBorder(1.dp, BonyColors.Accent)
                    .background(BonyColors.SurfaceAlt)
                    .clickable(onClick = onComposeNew)
                    .padding(horizontal = 9.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Outlined.Add, contentDescription = null, tint = BonyColors.Accent, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("new", style = BonyType.caption.copy(color = BonyColors.Accent))
            }
        }
        Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(BonyColors.Rule))

        work.error?.let { err ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(BonyColors.Surface)
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(err, style = BonyType.meta.copy(color = BonyColors.Danger), modifier = Modifier.weight(1f))
                Text("×", style = BonyType.body.copy(color = BonyColors.TextMute), modifier = Modifier.clickable { viewModel.clearBanner() })
            }
            Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(BonyColors.Rule))
        }
        work.message?.let { msg ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(BonyColors.Surface)
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(msg, style = BonyType.meta.copy(color = BonyColors.Accent), modifier = Modifier.weight(1f))
                Text("×", style = BonyType.body.copy(color = BonyColors.TextMute), modifier = Modifier.clickable { viewModel.clearBanner() })
            }
            Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(BonyColors.Rule))
        }

        if (notes.isEmpty()) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(
                    imageVector = Icons.Outlined.Schedule,
                    contentDescription = null,
                    tint = BonyColors.Accent,
                    modifier = Modifier.size(36.dp),
                )
                Spacer(Modifier.height(12.dp))
                Text("no scheduled notes yet", style = BonyType.body.copy(color = BonyColors.Text))
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "Write notes with photos, video, audio, files, or polls using the T-Bone composer. Notes stay stored locally on your device until the exact date & time arrives, then publish automatically to the relays configured in Settings → relays.",
                    style = BonyType.meta.copy(color = BonyColors.TextMute),
                )
                Spacer(Modifier.height(18.dp))
                Text(
                    text = "+ schedule your first note",
                    style = BonyType.caption.copy(color = BonyColors.Bg),
                    modifier = Modifier
                        .background(BonyColors.Accent)
                        .clickable(onClick = onComposeNew)
                        .padding(horizontal = 14.dp, vertical = 9.dp),
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(notes, key = { it.id }) { note ->
                    val isPublishing = note.id in work.publishingIds
                    ScheduledNoteCard(
                        note = note,
                        scheduleLabel = dateTimeFmt.format(Date(note.scheduledAtMillis)),
                        countdownLabel = if (note.status == ScheduledNoteEntity.STATUS_PENDING) {
                            ScheduledNoteEventBuilder.formatCountdown(note.scheduledAtMillis - nowMillis)
                        } else null,
                        isPublishing = isPublishing,
                        onEdit = { onEditNote(note.id) },
                        onPublishNow = { viewModel.publishNow(note.id) },
                        onDelete = { deleteConfirmId = note.id },
                    )
                }
            }
        }
    }

    deleteConfirmId?.let { id ->
        AlertDialog(
            onDismissRequest = { deleteConfirmId = null },
            title = { Text("delete scheduled note?", style = BonyType.body.copy(color = BonyColors.Text)) },
            text = { Text("This cancels its alarm and removes the local draft.", style = BonyType.meta.copy(color = BonyColors.TextDim)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.deleteNote(id)
                        deleteConfirmId = null
                    },
                ) {
                    Text("delete", color = BonyColors.Danger)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteConfirmId = null }) {
                    Text("cancel", color = BonyColors.TextMute)
                }
            },
        )
    }
}

@Composable
internal fun ScheduledNoteCard(
    note: ScheduledNoteEntity,
    scheduleLabel: String,
    countdownLabel: String?,
    isPublishing: Boolean,
    onEdit: () -> Unit,
    onPublishNow: () -> Unit,
    onDelete: () -> Unit,
) {
    val statusColor = when (note.status) {
        ScheduledNoteEntity.STATUS_PUBLISHED -> BonyColors.Accent
        ScheduledNoteEntity.STATUS_FAILED -> BonyColors.Danger
        else -> BonyColors.TextDim
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .appBorder(1.dp, BonyColors.Rule)
            .background(BonyColors.Surface)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = note.status.lowercase(),
                style = BonyType.caption.copy(color = statusColor),
                modifier = Modifier
                    .appBorder(1.dp, statusColor)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = scheduleLabel,
                style = BonyType.caption.copy(color = BonyColors.TextDim),
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (countdownLabel != null) {
                Text(
                    text = "in $countdownLabel",
                    style = BonyType.caption.copy(color = BonyColors.Accent),
                )
            }
        }

        Text(
            text = note.content,
            style = BonyType.body.copy(color = BonyColors.Text),
            maxLines = 4,
            overflow = TextOverflow.Ellipsis,
        )

        note.lastError?.takeIf { it.isNotBlank() }?.let { err ->
            Text(
                text = "error: $err",
                style = BonyType.caption.copy(color = BonyColors.Danger),
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (note.status != ScheduledNoteEntity.STATUS_PUBLISHED) {
                Text(
                    text = "edit",
                    style = BonyType.caption.copy(color = BonyColors.TextDim),
                    modifier = Modifier
                        .appBorder(1.dp, BonyColors.Rule)
                        .clickable(enabled = !isPublishing, onClick = onEdit)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                )
                Row(
                    modifier = Modifier
                        .appBorder(1.dp, BonyColors.AccentDim)
                        .clickable(enabled = !isPublishing, onClick = onPublishNow)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (isPublishing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(12.dp),
                            color = BonyColors.Accent,
                            strokeWidth = 1.5.dp,
                        )
                        Spacer(Modifier.width(4.dp))
                    }
                    Text(
                        text = if (note.status == ScheduledNoteEntity.STATUS_FAILED) "retry now" else "publish now",
                        style = BonyType.caption.copy(color = BonyColors.Accent),
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            Text(
                text = "delete",
                style = BonyType.caption.copy(color = BonyColors.Danger),
                modifier = Modifier
                    .clickable(enabled = !isPublishing, onClick = onDelete)
                    .padding(horizontal = 4.dp, vertical = 4.dp),
            )
        }
    }
}
