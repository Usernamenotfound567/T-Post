package social.tbone.ui.tools

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.HourglassBottom
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import social.tbone.ui.theme.BonyColors
import social.tbone.ui.theme.BonyType
import social.tbone.ui.theme.appBorder

/**
 * The TOOLS tab — modeled directly on upstream T-Bone's Toolbox tab so
 * additional standalone utilities can slot in cleanly alongside the first tool.
 */
@Composable
fun ToolsScreen(
    onOpenFacebookBridge: () -> Unit,
    onOpenScheduledNotes: () -> Unit,
    onOpenOutbox: () -> Unit = {},
    onOpenDeadManSwitch: () -> Unit,
    onOpenMemeMachine: () -> Unit = {},
    viewModel: ToolsViewModel = hiltViewModel(),
) {
    val summary by viewModel.summary.collectAsStateWithLifecycle()

    val bridgeSubtitle = when {
        summary.totalBridges == 0 -> "Facebook · Bluesky · Substack · MySpace · Telegram → Nostr"
        summary.activeBridges > 0 -> {
            val activeLabel = "${summary.activeBridges} active"
            val postsLabel = "${summary.totalSyncedPosts} post${if (summary.totalSyncedPosts == 1) "" else "s"} synced"
            "$activeLabel · $postsLabel"
        }
        else -> "${summary.totalBridges} paused · tap to manage"
    }

    val scheduledSubtitle = when {
        summary.pendingScheduledNotes == 0 -> "write notes with media & publish at a set date and time"
        summary.pendingScheduledNotes == 1 -> "1 note queued · alarm armed"
        else -> "${summary.pendingScheduledNotes} notes queued · alarms armed"
    }

    val memeSubtitle = when {
        !summary.memeMachineEnabled -> "schedule image posts on a daily window"
        summary.memeMachineQueueSize > 0 -> "${summary.memeMachineQueueSize} queued · ${summary.memeMachinePostedCount} posted"
        else -> "queue empty · ${summary.memeMachinePostedCount} posted so far"
    }

    val dmsSubtitle = when {
        summary.dmsEnabled -> "armed · ${summary.dmsPendingNotes} note${if (summary.dmsPendingNotes == 1) "" else "s"} queued"
        summary.dmsPendingNotes > 0 -> "${summary.dmsPendingNotes} queued · disarmed"
        else -> "auto-publish notes if you don't unlock T-Post in time"
    }

    // Never leak Dead Man's Switch active count when stealth-hidden.
    val visibleActiveCount = summary.activeBridges +
        (if (summary.pendingScheduledNotes > 0) 1 else 0) +
        (if (summary.memeMachineEnabled && summary.memeMachineQueueSize > 0) 1 else 0) +
        (if (!summary.dmsHidden && summary.dmsEnabled) 1 else 0)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(BonyColors.Bg)
            .statusBarsPadding()
            .verticalScroll(rememberScrollState()),
    ) {
        // Top bar matching upstream T-Bone's Toolbox header.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "tools",
                style = BonyType.body.copy(color = BonyColors.Text),
                modifier = Modifier.weight(1f),
            )
            if (visibleActiveCount > 0) {
                Text(
                    text = "$visibleActiveCount running",
                    style = BonyType.caption.copy(color = BonyColors.Accent),
                )
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(BonyColors.Rule),
        )

        Spacer(Modifier.height(4.dp))

        ToolRow(
            icon = Icons.Outlined.Sync,
            title = "social bridges",
            subtitle = bridgeSubtitle,
            hasBadge = summary.activeBridges > 0,
            onClick = onOpenFacebookBridge,
        )

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp)
                .height(1.dp)
                .background(BonyColors.Rule),
        )

        ToolRow(
            icon = Icons.Outlined.Schedule,
            title = "scheduled notes",
            subtitle = scheduledSubtitle,
            hasBadge = summary.pendingScheduledNotes > 0,
            onClick = onOpenScheduledNotes,
        )

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp)
                .height(1.dp)
                .background(BonyColors.Rule),
        )

        ToolRow(
            icon = Icons.Outlined.Image,
            title = "meme machine",
            subtitle = memeSubtitle,
            hasBadge = summary.memeMachineEnabled && summary.memeMachineQueueSize > 0,
            onClick = onOpenMemeMachine,
        )

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp)
                .height(1.dp)
                .background(BonyColors.Rule),
        )

        ToolRow(
            icon = Icons.Outlined.Sync,
            title = "outbox",
            subtitle = "queue posts & media to send automatically when internet is ready",
            hasBadge = false,
            onClick = onOpenOutbox,
        )

        // Stealth: when hidden via secondary PIN, Dead Man's Switch is
        // completely absent from the Tools list.
        if (!summary.dmsHidden) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp)
                    .height(1.dp)
                    .background(BonyColors.Rule),
            )

            ToolRow(
                icon = Icons.Outlined.HourglassBottom,
                title = "dead man's switch",
                subtitle = dmsSubtitle,
                hasBadge = summary.dmsEnabled,
                onClick = onOpenDeadManSwitch,
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp)
                .height(1.dp)
                .background(BonyColors.Rule),
        )

        Spacer(Modifier.height(16.dp))
        Text(
            text = "more tools coming soon",
            style = BonyType.caption.copy(color = BonyColors.TextMute),
            modifier = Modifier.padding(horizontal = 14.dp),
        )
    }
}

@Composable
private fun ToolRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    hasBadge: Boolean = false,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .appBorder(1.dp, BonyColors.Rule)
                .background(BonyColors.SurfaceAlt),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = BonyColors.Accent,
                modifier = Modifier.size(22.dp),
            )
            if (hasBadge) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(3.dp)
                        .size(7.dp)
                        .background(BonyColors.Accent, CircleShape),
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = BonyType.body.copy(color = BonyColors.Text),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = subtitle,
                style = BonyType.meta.copy(color = BonyColors.TextMute),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = "›",
            style = BonyType.body.copy(color = BonyColors.TextMute),
        )
    }
}
