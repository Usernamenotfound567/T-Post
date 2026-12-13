package social.tbone.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import social.tbone.Tunables
import social.tbone.account.Account
import social.tbone.nostr.identity.Phrase
import social.tbone.nostr.relay.RelayPool
import social.tbone.ui.theme.BonyColors
import social.tbone.ui.theme.BonyType
import social.tbone.ui.theme.appBorder

/**
 * Relay management for the active account, ported from upstream T-Bone and
 * cut down to what T-Post uses relays for: there is no feed, so this list is
 * only the account's publish targets (scheduled notes, Dead Man's Switch,
 * outbox, social bridges) and where its own published lists are read from.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun RelayManagementScreen(
    onBack: () -> Unit,
    viewModel: RelayManagementViewModel = hiltViewModel(),
) {
    val relayStatuses by viewModel.relayStatuses.collectAsStateWithLifecycle()
    val activeAccount by viewModel.activeAccount.collectAsStateWithLifecycle()
    val syncState by viewModel.syncState.collectAsStateWithLifecycle()
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var relayInput by remember { mutableStateOf("wss://") }
    var inputError by remember { mutableStateOf<String?>(null) }

    // Document pickers for import/export.
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri -> if (uri != null) viewModel.exportTo(uri) }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> if (uri != null) viewModel.importFrom(uri) }

    val sortedRelays = relayStatuses.entries.sortedBy { it.key }
    // An account that never had a list of its own still publishes to the
    // built-in fallback relays; say so instead of presenting them as chosen.
    val usesFallbackRelays = activeAccount?.let { it.relays.isEmpty() && !it.relayListConfigured } == true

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
            Text("relays", style = BonyType.body.copy(color = BonyColors.Text))
        }
        Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(BonyColors.Rule))

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Text(
                text = "T-Post has no feed. Relays are only used to publish — scheduled notes, " +
                    "dead man's switch notes, outbox posts and social bridges — and to read your " +
                    "own published lists. With no relays of your own, publishing falls back to " +
                    "T-Post's built-in relays.",
                style = BonyType.metaDim.copy(color = BonyColors.TextMute),
            )
            activeAccount?.let { account ->
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "for: ${accountLabel(account)}",
                    style = BonyType.meta.copy(color = BonyColors.Text),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(12.dp))

            // ── Sync / import / export ──────────────────────────────────────
            ActionChip(
                label = if (syncState.syncing) "SYNCING PUBLISHED LIST…" else "SYNC FROM PUBLISHED LIST",
                accent = true,
                enabled = !syncState.syncing,
                onClick = viewModel::syncRelaysFromPublishedList,
            )
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                ActionChip(
                    label = "EXPORT TO FILE",
                    enabled = !ui.busy,
                    onClick = { exportLauncher.launch(viewModel.exportFileName()) },
                )
                Spacer(Modifier.width(8.dp))
                ActionChip(
                    label = "IMPORT FILE",
                    enabled = !ui.busy,
                    onClick = { importLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) },
                )
            }
            (ui.message ?: syncState.message)?.let { message ->
                Text(
                    text = message,
                    style = BonyType.meta.copy(
                        color = if (ui.isError || syncState.isError) BonyColors.Danger else BonyColors.TextMute,
                    ),
                    modifier = Modifier
                        .padding(top = 8.dp)
                        .clickable { viewModel.clearMessage() },
                )
            }
            if (ui.busy) {
                Text(
                    text = ui.busyLabel,
                    style = BonyType.meta.copy(color = BonyColors.Warn),
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            Spacer(Modifier.height(14.dp))

            // ── Your relays ─────────────────────────────────────────────────
            Text(
                text = "your relays (${sortedRelays.size})",
                style = BonyType.caption.copy(color = BonyColors.TextMute),
            )
            Spacer(Modifier.height(8.dp))

            if (sortedRelays.isEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .appBorder(1.dp, BonyColors.RuleStrong)
                        .background(BonyColors.Surface)
                        .padding(10.dp),
                ) {
                    Text("no relays yet", style = BonyType.meta.copy(color = BonyColors.Text))
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "Add one below or sync from your published list. Until then this " +
                            "account publishes to T-Post's built-in relays.",
                        style = BonyType.caption.copy(color = BonyColors.TextMute),
                    )
                }
            }

            sortedRelays.forEach { (url, status) ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .appBorder(1.dp, BonyColors.Rule)
                        .background(BonyColors.Surface)
                        .combinedClickable(
                            onClick = {},
                            onLongClick = {
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                clipboard.setPrimaryClip(ClipData.newPlainText("relay", url))
                                Toast.makeText(context, "copied $url", Toast.LENGTH_SHORT).show()
                            },
                        )
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RelayStatusDot(status)
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = url,
                        style = BonyType.meta.copy(color = BonyColors.Text),
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "remove",
                        style = BonyType.tag.copy(color = BonyColors.Danger),
                        modifier = Modifier
                            .appBorder(1.dp, BonyColors.Danger)
                            .clickable { viewModel.removeRelay(url) }
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                    )
                }
                Spacer(Modifier.height(8.dp))
            }

            if (usesFallbackRelays) {
                Text(
                    text = "This account has no relay list of its own yet, so it still publishes to " +
                        "the ${Tunables.DEFAULT_RELAYS.size} built-in fallback relays shown above. " +
                        "Add or remove one to make the list your own.",
                    style = BonyType.caption.copy(color = BonyColors.TextMute),
                )
                Spacer(Modifier.height(8.dp))
            }

            // ── Add relay ───────────────────────────────────────────────────
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = relayInput,
                    onValueChange = { relayInput = it; inputError = null },
                    placeholder = { Text("wss://relay.example.com", style = BonyType.meta.copy(color = BonyColors.TextMute)) },
                    singleLine = true,
                    isError = inputError != null,
                    textStyle = BonyType.body.copy(color = BonyColors.Text),
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrect = false,
                        keyboardType = KeyboardType.Uri,
                    ),
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "ADD",
                    style = BonyType.tag.copy(
                        color = if (relayInput.isNotBlank()) BonyColors.Accent else BonyColors.TextMute,
                    ),
                    modifier = Modifier
                        .appBorder(1.dp, if (relayInput.isNotBlank()) BonyColors.AccentDim else BonyColors.Rule)
                        .clickable(enabled = relayInput.isNotBlank()) {
                            val normalized = RelayPool.normalize(relayInput)
                            if (!RelayPool.isValidRelayUrl(normalized)) {
                                inputError = "Enter a ws:// or wss:// relay address."
                            } else if (viewModel.addRelay(normalized)) {
                                relayInput = "wss://"
                                inputError = null
                            } else {
                                inputError = "Couldn't add this relay address."
                            }
                        }
                        .padding(horizontal = 12.dp, vertical = 12.dp),
                )
            }
            inputError?.let { error ->
                Text(
                    text = error,
                    style = BonyType.caption.copy(color = BonyColors.Danger),
                    modifier = Modifier.padding(top = 6.dp),
                )
            }

            Spacer(Modifier.height(16.dp))
            Text(
                text = "Long-press a relay to copy its address. The status dot shows the relay's " +
                    "connection right now.",
                style = BonyType.caption.copy(color = BonyColors.TextMute),
            )
            Spacer(Modifier.height(24.dp))
        }
    }

    // Import choice: MERGE adds new relays, REPLACE swaps the whole list.
    (ui.importDialog as? RelayImportDialog.ImportChoice)?.let { dialog ->
        val count = dialog.parsed.relays.size
        AlertDialog(
            onDismissRequest = viewModel::dismissImportDialog,
            title = { Text("Import $count relay${if (count == 1) "" else "s"}?") },
            text = {
                Column {
                    Text(
                        "The file has $count relay${if (count == 1) "" else "s"}" +
                            "${if (dialog.parsed.skipped > 0) " (${dialog.parsed.skipped} skipped)" else ""}.",
                    )
                    Spacer(Modifier.height(6.dp))
                    Text("MERGE adds the file's relays to your current ${dialog.currentCount}.")
                    Text("REPLACE swaps your current list for the file — your current list is lost.")
                }
            },
            confirmButton = {
                Text(
                    text = "MERGE",
                    style = BonyType.tag.copy(color = BonyColors.Accent),
                    modifier = Modifier
                        .clickable { viewModel.applyImport(replace = false) }
                        .padding(8.dp),
                )
            },
            dismissButton = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "REPLACE",
                        style = BonyType.tag.copy(color = BonyColors.Danger),
                        modifier = Modifier
                            .clickable { viewModel.applyImport(replace = true) }
                            .padding(8.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "CANCEL",
                        style = BonyType.tag.copy(color = BonyColors.TextMute),
                        modifier = Modifier
                            .clickable { viewModel.dismissImportDialog() }
                            .padding(8.dp),
                    )
                }
            },
        )
    }
}

@Composable
private fun accountLabel(account: Account): String =
    account.displayName?.takeIf { it.isNotBlank() }
        ?: Phrase.wordsFor(account.pubkey, 3).joinToString("·")

/** A small bordered text button in the T-Post style. */
@Composable
private fun ActionChip(
    label: String,
    onClick: () -> Unit,
    accent: Boolean = false,
    enabled: Boolean = true,
) {
    Text(
        text = label,
        style = BonyType.tag.copy(
            color = when {
                !enabled -> BonyColors.TextMute
                accent -> BonyColors.Accent
                else -> BonyColors.Text
            },
        ),
        modifier = Modifier
            .appBorder(
                1.dp,
                when {
                    !enabled -> BonyColors.Rule
                    accent -> BonyColors.AccentDim
                    else -> BonyColors.Rule
                },
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 10.dp),
    )
}
