package social.tbone.ui.settings

import social.tbone.ui.theme.appBorder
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import social.tbone.settings.AppSettings
import social.tbone.ui.theme.BonyColors
import social.tbone.ui.theme.BonyType

/**
 * Blossom media upload settings:
 *  - **Beaver Mode** — auto uploads follow the account's published Blossom
 *    server list (kind 10063) instead of the local pool,
 *  - remove any server, including the built-in defaults, and add them back
 *    with "restore defaults",
 *  - add your own Blossom server,
 *  - set any one server as the DEFAULT (tried first when none is chosen),
 *  - toggle compression of image/video/audio uploads.
 *
 * When no server is picked at upload time and no default is set, a random
 * server from the pool is used. With an empty pool the upload fails with a
 * clear message rather than falling back to a server the user removed.
 */
@Composable
fun BlossomSettingsScreen(
    onBack: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val servers by viewModel.blossomServers.collectAsStateWithLifecycle()
    val defaultServer by viewModel.blossomDefaultServer.collectAsStateWithLifecycle()
    val beaverMode by viewModel.blossomBeaverMode.collectAsStateWithLifecycle()
    val compress by viewModel.blossomCompress.collectAsStateWithLifecycle()
    val audioCompress by viewModel.blossomAudioCompress.collectAsStateWithLifecycle()
    val syncState by viewModel.blossomSyncState.collectAsStateWithLifecycle()
    var customInput by remember { mutableStateOf("") }
    val sortedServers = servers.sorted()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(BonyColors.Bg)
            .statusBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "←",
                style = BonyType.body.copy(color = BonyColors.TextMute),
                modifier = Modifier.clickable { onBack() },
            )
            Spacer(Modifier.width(8.dp))
            Text("blossom uploads", style = BonyType.body.copy(color = BonyColors.Text))
        }
        Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(BonyColors.Rule))

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Text(
                text = "media (images, video, audio & files) is uploaded to these Blossom servers. " +
                    "Pick one when uploading, or leave it to AUTO.",
                style = BonyType.metaDim.copy(color = BonyColors.TextMute),
            )
            Spacer(Modifier.height(12.dp))

            // ── Beaver Mode ───────────────────────────────────────────────────
            ToggleRow(
                title = "beaver mode",
                // Upstream T-Bone's wording, with "list below" for this layout.
                description = "ignores the server list below and re-reads your published Blossom " +
                    "list every time you upload a file. Servers stay in sync with whatever your " +
                    "account publishes — including changes made in another client — at the cost " +
                    "of one extra relay lookup per upload. If the published list can't be read, " +
                    "the list below is used.",
                checked = beaverMode,
                onCheckedChange = { viewModel.setBlossomBeaverMode(it) },
            )
            Text(
                text = if (beaverMode) {
                    "on — a server picked while uploading still overrides this and is the only one tried."
                } else {
                    "off — the servers below are used. The published list is only merged in " +
                        "when you sync it."
                },
                style = BonyType.caption.copy(color = BonyColors.TextMute),
                modifier = Modifier.padding(top = 4.dp, bottom = 10.dp),
            )

            // ── Published-list sync ───────────────────────────────────────────
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .appBorder(1.dp, if (syncState.syncing) BonyColors.Rule else BonyColors.AccentDim)
                    .clickable(enabled = !syncState.syncing) { viewModel.syncBlossomServers() }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                Text(
                    text = if (syncState.syncing) "SYNCING PUBLISHED LIST…" else "SYNC FROM PUBLISHED LIST",
                    style = BonyType.tag.copy(color = if (syncState.syncing) BonyColors.TextMute else BonyColors.Accent),
                )
            }
            syncState.message?.let { message ->
                Text(
                    text = message,
                    style = BonyType.meta.copy(
                        color = if (syncState.isError) BonyColors.Danger else BonyColors.TextMute,
                    ),
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
            Spacer(Modifier.height(12.dp))

            // ── Server pool ───────────────────────────────────────────────────
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "servers (${sortedServers.size})",
                    style = BonyType.caption.copy(color = BonyColors.TextMute),
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "RESTORE DEFAULTS",
                    style = BonyType.tag.copy(color = BonyColors.Text),
                    modifier = Modifier
                        .appBorder(1.dp, BonyColors.Rule)
                        .clickable { viewModel.restoreDefaultBlossomServers() }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                )
            }
            Spacer(Modifier.height(8.dp))

            if (sortedServers.isEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .appBorder(1.dp, BonyColors.Danger)
                        .background(BonyColors.Surface)
                        .padding(10.dp),
                ) {
                    Text(
                        text = "no Blossom servers",
                        style = BonyType.meta.copy(color = BonyColors.Text),
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "Uploads will fail until you add a server back or turn on beaver mode " +
                            "with a published list. 'Restore defaults' re-adds the built-in servers.",
                        style = BonyType.caption.copy(color = BonyColors.TextMute),
                    )
                }
                Spacer(Modifier.height(8.dp))
            }

            sortedServers.forEach { server ->
                val isDefault = server == defaultServer
                val isBuiltIn = server in AppSettings.BLOSSOM_DEFAULTS
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .appBorder(1.dp, BonyColors.Rule)
                        .background(BonyColors.Surface)
                        .padding(10.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = server,
                            style = BonyType.meta.copy(color = BonyColors.Text),
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = if (isDefault) "★ default" else "set default",
                            style = BonyType.tag.copy(
                                color = if (isDefault) BonyColors.Accent else BonyColors.TextMute,
                            ),
                            modifier = Modifier
                                .appBorder(1.dp, if (isDefault) BonyColors.AccentDim else BonyColors.Rule)
                                .clickable { viewModel.setBlossomDefaultServer(if (isDefault) null else server) }
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = if (isBuiltIn) "default server" else "custom server",
                            style = BonyType.caption.copy(color = BonyColors.TextMute),
                            modifier = Modifier.weight(1f),
                        )
                        // Every server is removable, built-in or not.
                        Text(
                            text = "remove",
                            style = BonyType.tag.copy(color = BonyColors.Danger),
                            modifier = Modifier
                                .appBorder(1.dp, BonyColors.Danger)
                                .clickable { viewModel.removeBlossomServer(server) }
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
            }

            Spacer(Modifier.height(4.dp))

            // ── Add custom server ─────────────────────────────────────────────
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = customInput,
                    onValueChange = { customInput = it },
                    placeholder = { Text("https://your-blossom.server", style = BonyType.meta.copy(color = BonyColors.TextMute)) },
                    singleLine = true,
                    textStyle = BonyType.body.copy(color = BonyColors.Text),
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "ADD",
                    style = BonyType.tag.copy(
                        color = if (customInput.isNotBlank()) BonyColors.Accent else BonyColors.TextMute,
                    ),
                    modifier = Modifier
                        .appBorder(1.dp, if (customInput.isNotBlank()) BonyColors.AccentDim else BonyColors.Rule)
                        .clickable(enabled = customInput.isNotBlank()) {
                            viewModel.addBlossomServer(customInput)
                            customInput = ""
                        }
                        .padding(horizontal = 12.dp, vertical = 12.dp),
                )
            }

            Spacer(Modifier.height(16.dp))

            // ── Compression toggles ───────────────────────────────────────────
            ToggleRow(
                title = "compress uploads",
                description = "images are re-encoded (EXIF/metadata removed) and videos are transcoded smaller",
                checked = compress,
                onCheckedChange = { viewModel.setBlossomCompress(it) },
            )
            Spacer(Modifier.height(12.dp))

            // Audio compression is deliberately separate and opt-in. With it
            // off, the source file is uploaded unchanged (including MP3 files).
            ToggleRow(
                title = "compress audio uploads",
                description = "re-encodes audio to compact AAC/M4A · off keeps the original MP3 or other format",
                checked = audioCompress,
                onCheckedChange = { viewModel.setBlossomAudioCompress(it) },
            )

            Spacer(Modifier.height(16.dp))

            Text(
                text = when {
                    beaverMode -> "beaver mode: an upload without a picked server goes to your " +
                        "published Blossom list, read from your relays each time; if that list " +
                        "can't be read, the servers above are used."
                    sortedServers.isEmpty() -> "no servers are configured — uploads fail until one is added."
                    else -> "when no server is chosen while uploading and no default is set, a random " +
                        "enabled server is picked for each upload."
                },
                style = BonyType.caption.copy(color = BonyColors.TextMute),
            )
        }
    }
}

/** Title, description and the small on/off pill used across the Blossom screen. */
@Composable
private fun ToggleRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .appBorder(1.dp, if (checked) BonyColors.AccentDim else BonyColors.Rule)
            .background(BonyColors.Surface)
            .clickable { onCheckedChange(!checked) }
            .padding(horizontal = 10.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = BonyType.meta.copy(color = BonyColors.Text))
            Spacer(Modifier.height(2.dp))
            Text(
                text = description,
                style = BonyType.metaDim.copy(color = BonyColors.TextMute),
            )
        }
        Spacer(Modifier.width(10.dp))
        Box(
            modifier = Modifier
                .size(36.dp, 22.dp)
                .background(if (checked) BonyColors.AccentBg else BonyColors.Bg)
                .appBorder(1.dp, if (checked) BonyColors.Accent else BonyColors.RuleStrong)
                .clickable { onCheckedChange(!checked) }
                .padding(2.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(16.dp)
                    .align(if (checked) Alignment.CenterEnd else Alignment.CenterStart)
                    .background(if (checked) BonyColors.Accent else BonyColors.TextMute),
            )
        }
    }
}
