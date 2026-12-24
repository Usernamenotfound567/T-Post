package social.tbone.ui.media.gallery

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Audiotrack
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import social.tbone.media.MediaFormat
import social.tbone.media.UploadKind
import social.tbone.media.VideoUploadQuality
import social.tbone.ui.theme.BonyColors
import social.tbone.ui.theme.BonyType
import social.tbone.ui.theme.appBorder

/**
 * The "+" flow: what to upload and where.
 *
 * Four kinds only — image, video, audio and "any file" — because the only thing
 * T-Post does with a file is put it on Blossom. The server row is the pool from
 * Settings → Blossom; AUTO means "default server, then fail over". With Beaver
 * Mode on, the account's published Blossom servers are offered as well, and
 * AUTO follows the published list. A picked server is the only one tried.
 */
@Composable
fun MediaUploadPanel(
    servers: List<String>,
    selectedServer: String?,
    uploading: Boolean,
    beaverMode: Boolean = false,
    autoServerLabel: String = "random",
    onSelectServer: (String?) -> Unit,
    onPickKind: (UploadKind) -> Unit,
    videoQuality: VideoUploadQuality = VideoUploadQuality.MID,
    onSelectVideoQuality: (VideoUploadQuality) -> Unit,
    onDownloadLinkedMedia: () -> Unit,
    onAddBlossomLink: () -> Unit,
    onCreateFolder: (() -> Unit)? = null,
    onManageServers: () -> Unit,
    onDismiss: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(BonyColors.Bg.copy(alpha = 0.92f))
            .clickable { onDismiss() },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .appBorder(1.dp, BonyColors.RuleStrong)
                .background(BonyColors.Surface)
                .clickable { /* consume: keep taps inside the panel */ }
                .padding(14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "upload to blossom",
                    style = BonyType.body.copy(color = BonyColors.Text),
                )
                Spacer(Modifier.weight(1f))
                Text(
                    text = "×",
                    style = BonyType.body.copy(color = BonyColors.TextMute),
                    modifier = Modifier.clickable { onDismiss() }.padding(horizontal = 4.dp),
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = "the file goes straight to a Blossom server — no note is published, nothing is signed to your relays.",
                style = BonyType.metaDim.copy(color = BonyColors.TextMute),
            )

            Spacer(Modifier.height(12.dp))
            Text("server", style = BonyType.caption.copy(color = BonyColors.TextMute))
            Spacer(Modifier.height(6.dp))
            ServerChips(
                servers = servers,
                // Upstream labels the auto chip with the rule it follows.
                autoLabel = if (beaverMode) "AUTO · ${autoServerLabel.uppercase()}" else "AUTO",
                selectedServer = selectedServer,
                onSelect = onSelectServer,
            )
            // Say why the list is what it is, and what to do when it is empty.
            if (beaverMode) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "beaver mode — auto uploads follow your published Blossom list (kind 10063). " +
                        "Pick a server to upload to that one only.",
                    style = BonyType.metaDim.copy(color = BonyColors.TextMute),
                )
            } else if (servers.isEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "no Blossom servers configured — add one in Settings → Blossom before uploading.",
                    style = BonyType.metaDim.copy(color = BonyColors.Danger),
                )
            }

            Spacer(Modifier.height(14.dp))
            Text("type", style = BonyType.caption.copy(color = BonyColors.TextMute))
            Spacer(Modifier.height(6.dp))
            UploadKind.entries.forEach { kind ->
                UploadKindRow(
                    kind = kind,
                    enabled = !uploading,
                    onClick = { onPickKind(kind) },
                )
                Spacer(Modifier.height(6.dp))
            }

            // Video quality pickers (apply to the next video picked):
            // 720p two-pass transcode via the bundled yt-dlp FFmpeg library,
            // same High/Mid/Low tiers as the desktop app.
            Text("video quality", style = BonyType.caption.copy(color = BonyColors.TextMute))
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                VideoUploadQuality.entries.forEach { quality ->
                    Box(
                        modifier = Modifier
                            .appBorder(
                                1.dp,
                                if (videoQuality == quality) BonyColors.Accent else BonyColors.Rule,
                            )
                            .background(
                                if (videoQuality == quality) BonyColors.AccentBg else BonyColors.SurfaceAlt,
                            )
                            .clickable(enabled = !uploading) { onSelectVideoQuality(quality) }
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Text(
                            text = quality.label,
                            style = BonyType.tag.copy(
                                color = if (videoQuality == quality) BonyColors.Accent else BonyColors.TextDim,
                            ),
                        )
                    }
                }
            }
            Spacer(Modifier.height(6.dp))

            // Download video/audio from 1,750+ sites (yt-dlp + FFmpeg) and upload straight to Blossom.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .appBorder(1.dp, BonyColors.Accent)
                    .background(BonyColors.AccentBg)
                    .clickable(enabled = !uploading) { onDownloadLinkedMedia() }
                    .padding(horizontal = 10.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Outlined.Download,
                    contentDescription = null,
                    tint = if (!uploading) BonyColors.Accent else BonyColors.TextMute,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Download linked media",
                        style = BonyType.tag.copy(
                            color = if (!uploading) BonyColors.Accent else BonyColors.TextMute,
                        ),
                    )
                    Text(
                        text = "YouTube, X, TikTok, Instagram, SoundCloud & 1,750+ sites → Blossom",
                        style = BonyType.metaDim.copy(color = BonyColors.TextDim),
                    )
                }
                Text(
                    text = "→",
                    style = BonyType.body.copy(
                        color = if (!uploading) BonyColors.Accent else BonyColors.TextMute,
                    ),
                )
            }
            Spacer(Modifier.height(6.dp))

            // Existing Blossom URL — register in gallery without re-uploading bytes.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .appBorder(1.dp, BonyColors.AccentDim)
                    .background(BonyColors.SurfaceAlt)
                    .clickable(enabled = !uploading) { onAddBlossomLink() }
                    .padding(horizontal = 10.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Outlined.Link,
                    contentDescription = null,
                    tint = if (!uploading) BonyColors.Accent else BonyColors.TextMute,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Add Blossom link",
                        style = BonyType.tag.copy(
                            color = if (!uploading) BonyColors.Text else BonyColors.TextMute,
                        ),
                    )
                    Text(
                        text = "Save an existing Blossom URL into your media gallery",
                        style = BonyType.metaDim.copy(color = BonyColors.TextMute),
                    )
                }
                Text(
                    text = "→",
                    style = BonyType.body.copy(
                        color = if (!uploading) BonyColors.Accent else BonyColors.TextMute,
                    ),
                )
            }
            if (onCreateFolder != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .appBorder(1.dp, BonyColors.Rule)
                        .background(BonyColors.SurfaceAlt)
                        .clickable(enabled = !uploading) { onCreateFolder() }
                        .padding(horizontal = 10.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.CreateNewFolder,
                        contentDescription = null,
                        tint = if (!uploading) BonyColors.Accent else BonyColors.TextMute,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "New folder",
                            style = BonyType.tag.copy(
                                color = if (!uploading) BonyColors.Text else BonyColors.TextMute,
                            ),
                        )
                        Text(
                            text = "Organize files into clickable folders",
                            style = BonyType.metaDim.copy(color = BonyColors.TextMute),
                        )
                    }
                    Text(
                        text = "+",
                        style = BonyType.body.copy(
                            color = if (!uploading) BonyColors.Accent else BonyColors.TextMute,
                        ),
                    )
                }
                Spacer(Modifier.height(6.dp))
            }

            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = if (uploading) "upload in progress…" else "manage servers →",
                    style = BonyType.tag.copy(
                        color = if (uploading) BonyColors.TextMute else BonyColors.Accent,
                    ),
                    modifier = Modifier
                        .then(
                            if (uploading) Modifier else Modifier.clickable { onManageServers() },
                        )
                        .padding(vertical = 4.dp),
                )
                Spacer(Modifier.weight(1f))
                Text(
                    text = if (servers.isEmpty()) "no servers enabled" else "${servers.size} servers",
                    style = BonyType.caption.copy(color = BonyColors.TextMute),
                )
            }
        }
    }
}

@Composable
private fun ServerChips(
    servers: List<String>,
    autoLabel: String,
    selectedServer: String?,
    onSelect: (String?) -> Unit,
) {
    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        item {
            ServerChip(
                label = autoLabel,
                selected = selectedServer == null,
                onClick = { onSelect(null) },
            )
        }
        items(servers) { server ->
            ServerChip(
                label = MediaFormat.host(server),
                selected = server == selectedServer,
                onClick = { onSelect(server) },
            )
        }
    }
}

@Composable
private fun ServerChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .appBorder(
                1.dp,
                if (selected) BonyColors.Accent else BonyColors.Rule,
            )
            .background(if (selected) BonyColors.AccentBg else BonyColors.SurfaceAlt)
            .clickable { onClick() }
            .padding(horizontal = 9.dp, vertical = 5.dp),
    ) {
        Text(
            text = label,
            style = BonyType.tag.copy(
                color = if (selected) BonyColors.Accent else BonyColors.TextDim,
            ),
        )
    }
}

@Composable
private fun UploadKindRow(
    kind: UploadKind,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .appBorder(1.dp, BonyColors.Rule)
            .background(BonyColors.SurfaceAlt)
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = kind.icon(),
            contentDescription = null,
            tint = if (enabled) BonyColors.Accent else BonyColors.TextMute,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = kind.label,
                style = BonyType.tag.copy(
                    color = if (enabled) BonyColors.Text else BonyColors.TextMute,
                ),
            )
            Text(
                text = kind.hint,
                style = BonyType.metaDim.copy(color = BonyColors.TextMute),
            )
        }
        Text(
            text = "→",
            style = BonyType.body.copy(
                color = if (enabled) BonyColors.TextDim else BonyColors.TextMute,
            ),
        )
    }
}

private fun UploadKind.icon(): ImageVector = when (this) {
    UploadKind.IMAGE -> Icons.Outlined.Image
    UploadKind.VIDEO -> Icons.Outlined.Movie
    UploadKind.AUDIO -> Icons.Outlined.Audiotrack
    UploadKind.FILE -> Icons.Outlined.InsertDriveFile
}
