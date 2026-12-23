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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import social.tbone.db.OutboxPostEntity
import social.tbone.db.OutboxStatus
import social.tbone.ui.theme.BonyColors
import social.tbone.ui.theme.BonyType
import social.tbone.ui.theme.appBorder

@Composable
fun OutboxScreen(
    onBack: () -> Unit,
    onCompose: () -> Unit,
    viewModel: OutboxViewModel = hiltViewModel(),
) {
    val posts by viewModel.posts.collectAsStateWithLifecycle()

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(BonyColors.Bg)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // ── Top bar ──────────────────────────────────────────────────────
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
                    text = "outbox",
                    style = BonyType.body.copy(color = BonyColors.Text),
                    modifier = Modifier.weight(1f),
                )
                Row(
                    modifier = Modifier
                        .appBorder(1.dp, BonyColors.Accent)
                        .background(BonyColors.SurfaceAlt)
                        .clickable(onClick = onCompose)
                        .padding(horizontal = 9.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Add,
                        contentDescription = null,
                        tint = BonyColors.Accent,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text("new", style = BonyType.caption.copy(color = BonyColors.Accent))
                }
            }
            Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(BonyColors.Rule))

            if (posts.isEmpty()) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(24.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.Send,
                        contentDescription = null,
                        tint = BonyColors.Accent,
                        modifier = Modifier.size(36.dp),
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = "no queued posts",
                        style = BonyType.body.copy(color = BonyColors.Text),
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "Queue a post here when you have poor or no internet. T-Post will upload media to Blossom and publish automatically once your connection is ready. Posts go to the relays configured in Settings → relays.",
                        style = BonyType.meta.copy(color = BonyColors.TextMute),
                    )
                    Spacer(Modifier.height(18.dp))
                    Text(
                        text = "+ queue a post",
                        style = BonyType.caption.copy(color = BonyColors.Bg),
                        modifier = Modifier
                            .background(BonyColors.Accent)
                            .clickable(onClick = onCompose)
                            .padding(horizontal = 14.dp, vertical = 9.dp),
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 14.dp, bottom = 92.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(posts, key = { it.id }) { post ->
                        OutboxPostCard(
                            post = post,
                            onSendNow = { viewModel.sendNow(post) },
                            onDelete = { viewModel.deletePost(post.id) },
                        )
                    }
                }
            }
        }

        // Bony-themed floating action button (matches MediaGalleryScreen's UploadFab).
        Box(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 18.dp, bottom = 18.dp)
                .size(54.dp)
                .background(BonyColors.Bg.copy(alpha = 0.6f), CircleShape)
                .padding(3.dp)
                .clip(CircleShape)
                .background(BonyColors.Accent, CircleShape)
                .clickable(onClick = onCompose),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Outlined.Add,
                contentDescription = "Queue post",
                tint = BonyColors.Bg,
                modifier = Modifier.size(26.dp),
            )
        }
    }
}

@Composable
private fun OutboxPostCard(
    post: OutboxPostEntity,
    onSendNow: () -> Unit,
    onDelete: () -> Unit,
) {
    val statusLabel = when (post.status) {
        OutboxStatus.WAITING_NETWORK -> if (post.requireUnmetered) "waiting for wi-fi" else "waiting for network"
        OutboxStatus.UPLOADING -> "uploading media…"
        OutboxStatus.PUBLISHING -> "publishing…"
        OutboxStatus.WAITING_UNLOCK -> "waiting for unlock"
        OutboxStatus.FAILED -> "failed"
        OutboxStatus.SENT -> "sent"
        else -> post.status.lowercase()
    }
    val statusColor = when (post.status) {
        OutboxStatus.SENT, OutboxStatus.UPLOADING, OutboxStatus.PUBLISHING -> BonyColors.Accent
        OutboxStatus.FAILED -> BonyColors.Danger
        OutboxStatus.WAITING_UNLOCK -> BonyColors.Warn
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
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = statusLabel,
                style = BonyType.caption.copy(color = statusColor),
                modifier = Modifier
                    .appBorder(1.dp, statusColor)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
            Spacer(Modifier.weight(1f))
            if (post.requireUnmetered) {
                Text(
                    text = "wi-fi only",
                    style = BonyType.caption.copy(color = BonyColors.TextMute),
                )
            }
        }

        Text(
            text = post.content.ifBlank { "(media only)" },
            style = BonyType.body.copy(color = BonyColors.Text),
            maxLines = 4,
            overflow = TextOverflow.Ellipsis,
        )

        post.sentAtEpochMs?.let { sentAt ->
            Text(
                text = "sent " + java.text.SimpleDateFormat("dd.MM. HH:mm", java.util.Locale.getDefault())
                    .format(java.util.Date(sentAt)),
                style = BonyType.meta.copy(color = BonyColors.TextMute),
            )
        }

        post.lastError?.takeIf { it.isNotBlank() }?.let { err ->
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
            if (post.status != OutboxStatus.SENT) {
                Row(
                    modifier = Modifier
                        .appBorder(1.dp, BonyColors.AccentDim)
                        .clickable(onClick = onSendNow)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.Send,
                        contentDescription = null,
                        tint = BonyColors.Accent,
                        modifier = Modifier.size(12.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = if (post.status == OutboxStatus.FAILED) "retry now" else "send now",
                        style = BonyType.caption.copy(color = BonyColors.Accent),
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            Text(
                text = "delete",
                style = BonyType.caption.copy(color = BonyColors.Danger),
                modifier = Modifier
                    .clickable(onClick = onDelete)
                    .padding(horizontal = 4.dp, vertical = 4.dp),
            )
        }
    }
}
