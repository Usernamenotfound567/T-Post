package social.tbone.meme

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import social.tbone.ui.theme.BonyColors
import social.tbone.ui.theme.BonyType
import social.tbone.ui.theme.appBorder

/**
 * The Meme Machine — post picture posts on a per-day schedule.
 *
 * The user picks the window (e.g. 7:00–19:00) and the exact number of posts
 * per day (e.g. 4), and queues images. Posts land inside the window, evenly
 * spaced; off-window days post nothing; when the queue empties the machine
 * stops and notifies the user.
 */
@Composable
fun MemeMachineScreen(
    onBack: () -> Unit,
    viewModel: MemeMachineViewModel = hiltViewModel(),
) {
    val config by viewModel.config.collectAsStateWithLifecycle()

    var caption by remember(config.caption) { mutableStateOf(config.caption) }
    var hashtags by remember(config.hashtags) { mutableStateOf(config.hashtags.joinToString(", ")) }
    var startMinute by remember(config.windowStartMinute) { mutableStateOf(config.windowStartMinute) }
    var endMinute by remember(config.windowEndMinute) { mutableStateOf(config.windowEndMinute) }
    var countText by remember(config.countPerDay) { mutableStateOf(config.countPerDay.toString()) }
    var daysMask by remember(config.daysMask) { mutableStateOf(config.daysMask) }
    var enabled by remember(config.enabled) { mutableStateOf(config.enabled) }

    var showStartPicker by remember { mutableStateOf(false) }
    var showEndPicker by remember { mutableStateOf(false) }

    val picker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        viewModel.addImages(uris)
    }

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = BonyColors.Accent,
        unfocusedBorderColor = BonyColors.RuleStrong,
        focusedTextColor = BonyColors.Text,
        unfocusedTextColor = BonyColors.Text,
        cursorColor = BonyColors.Accent,
        focusedLabelColor = BonyColors.Accent,
        unfocusedLabelColor = BonyColors.TextMute,
        focusedContainerColor = BonyColors.Surface,
        unfocusedContainerColor = BonyColors.Surface,
    )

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
            androidx.compose.material3.IconButton(onClick = onBack) {
                Icon(
                    imageVector = Icons.Outlined.ArrowBack,
                    contentDescription = "Back",
                    tint = BonyColors.Text,
                )
            }
            Spacer(Modifier.width(10.dp))
            Text("meme machine", style = BonyType.body.copy(color = BonyColors.Text), modifier = Modifier.weight(1f))
            Text(
                text = if (config.enabled) "ON" else "OFF",
                style = BonyType.caption.copy(color = if (config.enabled) BonyColors.Accent else BonyColors.TextMute),
                modifier = Modifier
                    .background(if (config.enabled) BonyColors.Accent else BonyColors.SurfaceAlt)
                    .appBorder(1.dp, if (config.enabled) BonyColors.Accent else BonyColors.Rule)
                    .clickable { enabled = !enabled }
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            )
        }
        Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(BonyColors.Rule))

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // ── Status ─────────────────────────────────────────────────────────
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("posts: ${config.postedCount}", style = BonyType.meta.copy(color = BonyColors.TextDim))
                Text("·", style = BonyType.meta.copy(color = BonyColors.TextMute))
                Text("queue: ${config.queue.size}", style = BonyType.meta.copy(color = BonyColors.TextDim))
            }

            if (config.queue.isEmpty()) {
                Text(
                    text = "Queue is empty — the machine will stop posting and notify you when images are added again.",
                    style = BonyType.caption.copy(color = BonyColors.Warn),
                )
            }

            // ── Day selection ─────────────────────────────────────────────────
            Text("posting days", style = BonyType.caption.copy(color = BonyColors.TextMute))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                val labels = listOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat")
                labels.forEachIndexed { idx, label ->
                    val selected = (daysMask shr idx) and 1 == 1
                    Text(
                        text = label,
                        style = BonyType.caption.copy(
                            color = if (selected) BonyColors.Bg else BonyColors.TextDim,
                        ),
                        modifier = Modifier
                            .background(if (selected) BonyColors.Accent else BonyColors.SurfaceAlt)
                            .appBorder(1.dp, if (selected) BonyColors.Accent else BonyColors.Rule)
                            .clickable {
                                daysMask = if (selected) daysMask and (1 shl idx).inv() else daysMask or (1 shl idx)
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            }

            // ── Window / count ─────────────────────────────────────────────────
            Text("window & density", style = BonyType.caption.copy(color = BonyColors.TextMute))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = formatMinute(startMinute),
                    onValueChange = {},
                    modifier = Modifier.width(110.dp),
                    singleLine = true,
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(4.dp),
                    label = { Text("start", color = BonyColors.TextMute) },
                    readOnly = true,
                    colors = fieldColors,
                )
                Text("→", color = BonyColors.TextMute, style = BonyType.meta)
                OutlinedTextField(
                    value = formatMinute(endMinute),
                    onValueChange = {},
                    modifier = Modifier.width(110.dp),
                    singleLine = true,
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(4.dp),
                    label = { Text("end", color = BonyColors.TextMute) },
                    readOnly = true,
                    colors = fieldColors,
                )
                OutlinedTextField(
                    value = countText,
                    onValueChange = { countText = it.filter(Char::isDigit).take(3) },
                    modifier = Modifier.width(90.dp),
                    singleLine = true,
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(4.dp),
                    label = { Text("posts/day", color = BonyColors.TextMute) },
                    colors = fieldColors,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(
                    modifier = Modifier
                        .appBorder(1.dp, BonyColors.Rule)
                        .background(BonyColors.Surface)
                        .clickable { showStartPicker = true }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                ) { Text("pick start", style = BonyType.meta.copy(color = BonyColors.Accent)) }
                Box(
                    modifier = Modifier
                        .appBorder(1.dp, BonyColors.Rule)
                        .background(BonyColors.Surface)
                        .clickable { showEndPicker = true }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                ) { Text("pick end", style = BonyType.meta.copy(color = BonyColors.Accent)) }
            }

            // ── Image queue ─────────────────────────────────────────────────────
            Text("queue (${config.queue.size})", style = BonyType.caption.copy(color = BonyColors.TextMute))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .appBorder(1.dp, BonyColors.AccentDim)
                    .background(BonyColors.SurfaceAlt)
                    .clickable { picker.launch(arrayOf("image/*")) }
                    .padding(horizontal = 12.dp, vertical = 11.dp),
            ) {
                Text(
                    text = "add images…",
                    style = BonyType.meta.copy(color = BonyColors.Accent),
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            config.queue.forEachIndexed { idx, ref ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .appBorder(1.dp, BonyColors.Rule)
                        .background(BonyColors.Surface)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "${idx + 1}. ${ref.substringAfterLast('/')}",
                        style = BonyType.meta.copy(color = BonyColors.Text),
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "remove",
                        style = BonyType.caption.copy(color = BonyColors.Danger),
                        modifier = Modifier.clickable { viewModel.removeImageAt(idx) },
                    )
                }
            }

            // ── Caption / hashtags ─────────────────────────────────────────────
            OutlinedTextField(
                value = caption,
                onValueChange = { caption = it },
                label = { Text("caption (optional)", color = BonyColors.TextMute) },
                textStyle = BonyType.body.copy(color = BonyColors.Text),
                colors = fieldColors,
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = hashtags,
                onValueChange = { hashtags = it },
                label = { Text("hashtags (comma separated)", color = BonyColors.TextMute) },
                textStyle = BonyType.body.copy(color = BonyColors.Text),
                colors = fieldColors,
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            Spacer(Modifier.height(6.dp))

            // ── Save / clear ───────────────────────────────────────────────────
            Button(
                onClick = {
                    viewModel.saveConfig(
                        config.copy(
                            enabled = enabled,
                            caption = caption.trim(),
                            hashtags = hashtags.split(",", " ").map { it.trim().removePrefix("#") }.filter { it.isNotEmpty() }.distinct(),
                            daysMask = daysMask,
                            windowStartMinute = startMinute,
                            windowEndMinute = endMinute,
                            countPerDay = countText.toIntOrNull()?.coerceIn(1, 20) ?: 4,
                        )
                    )
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = BonyColors.Accent,
                    contentColor = BonyColors.Bg,
                ),
                modifier = Modifier.fillMaxWidth().height(48.dp),
                shape = androidx.compose.foundation.shape.RoundedCornerShape(6.dp),
            ) {
                Text("SAVE", style = BonyType.button.copy(color = BonyColors.Bg))
            }
            if (config.queue.isNotEmpty()) {
                TextButton(
                    onClick = { viewModel.clearQueue() },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("clear queue", style = BonyType.caption.copy(color = BonyColors.Danger))
                }
            }
        }
    }

    // ── Time pickers ─────────────────────────────────────────────────────────
    if (showStartPicker) {
        MemeTimePickerDialog(
            title = "window start",
            initialMinute = startMinute,
            onPick = { startMinute = it; showStartPicker = false },
            onDismiss = { showStartPicker = false },
        )
    }
    if (showEndPicker) {
        MemeTimePickerDialog(
            title = "window end",
            initialMinute = endMinute,
            onPick = { endMinute = it; showEndPicker = false },
            onDismiss = { showEndPicker = false },
        )
    }
}

@Composable
private fun MemeTimePickerDialog(
    title: String,
    initialMinute: Int,
    onPick: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val timePickerState = rememberTimePickerState(
        initialHour = initialMinute / 60,
        initialMinute = initialMinute % 60,
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, style = BonyType.body.copy(color = BonyColors.Text)) },
        text = { TimePicker(state = timePickerState) },
        confirmButton = {
            TextButton(
                onClick = {
                    onPick(timePickerState.hour * 60 + timePickerState.minute)
                    onDismiss()
                },
            ) { Text("ok", color = BonyColors.Accent) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("cancel", color = BonyColors.TextMute) }
        },
    )
}

private fun formatMinute(minutes: Int): String = "%02d:%02d".format(minutes / 60, minutes % 60)
