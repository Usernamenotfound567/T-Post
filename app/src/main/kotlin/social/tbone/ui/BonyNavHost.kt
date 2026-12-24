package social.tbone.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import social.tbone.account.AccountRepository
import social.tbone.security.AppLockManager
import social.tbone.ui.components.BonyBottomBar
import social.tbone.ui.components.BottomTab
import social.tbone.ui.components.LocalUiDeclutter
import social.tbone.ui.media.gallery.MediaGalleryScreen
import social.tbone.ui.lock.PinLockScreen
import social.tbone.ui.lock.PinSetupScreen
import social.tbone.ui.media.LocalAnimatedAvatars
import social.tbone.ui.media.LocalAvatarMode
import social.tbone.ui.media.LocalImageLoadMode
import social.tbone.ui.media.LocalVideoPlaybackMode
import social.tbone.ui.media.LocalVideoQuality
import social.tbone.ui.media.LocalVideoThumbnails
import social.tbone.ui.media.MediaSettingsViewModel
import social.tbone.ui.onboarding.OnboardingScreen
import social.tbone.ui.profile.ProfileEditScreen
import social.tbone.ui.settings.AccountManagementScreen
import social.tbone.ui.settings.BlossomSettingsScreen
import social.tbone.ui.settings.ContentFiltersScreen
import social.tbone.ui.settings.RelayManagementScreen
import social.tbone.ui.settings.ScreenTimeSettingsScreen
import social.tbone.ui.settings.SettingsScreen
import social.tbone.ui.theme.BonyColors
import social.tbone.ui.theme.ThemeViewModel
import social.tbone.db.ScheduledNoteEntity
import social.tbone.ui.tools.DeadManSwitchScreen
import social.tbone.ui.tools.FacebookBridgeScreen
import social.tbone.ui.tools.ScheduledNoteComposerScreen
import social.tbone.meme.MemeMachineScreen
import social.tbone.ui.tools.OutboxComposerScreen
import social.tbone.ui.tools.OutboxScreen
import social.tbone.ui.tools.ScheduledNotesScreen
import social.tbone.ui.tools.ToolsScreen
import javax.inject.Inject

private const val ROUTE_ONBOARDING        = "onboarding"
private const val ROUTE_MEDIA             = "media"
private const val ROUTE_TOOLS             = "tools"
private const val ROUTE_FACEBOOK_BRIDGE   = "facebook_bridge"
private const val ROUTE_SCHEDULED_NOTES   = "scheduled_notes"
private const val ROUTE_DEAD_MAN_SWITCH   = "dead_man_switch"
private const val ROUTE_MEME_MACHINE     = "meme_machine"
private const val ROUTE_SCHEDULE_COMPOSER = "schedule_composer?mode={mode}&editId={editId}"
private const val ROUTE_SETTINGS          = "settings"
private const val ROUTE_CONTENT_FILTERS   = "content_filters"
private const val ROUTE_SCREEN_TIME       = "screen_time_settings"
private const val ROUTE_BLOSSOM           = "blossom_settings"
private const val ROUTE_RELAYS            = "relay_settings"
private const val ROUTE_PROFILE_EDIT      = "profile_edit"
private const val ROUTE_ADD_ACCOUNT       = "add_account"
private const val ROUTE_ACCOUNT_MANAGEMENT = "account_management"
private const val ROUTE_PIN_SETUP         = "pin_setup?duress={duress}&dmsStealth={dmsStealth}"

// ── Decoy Notepad routes (stealth front) ─────────────────────────────────────
private const val ROUTE_DECOY_NOTES            = "decoy_notes"
private const val ROUTE_DECOY_NOTE_EDITOR      = "decoy_note_editor?id={id}&folder={folder}"
private const val ROUTE_DECOY_CHECKLIST_EDITOR = "decoy_checklist_editor?id={id}&folder={folder}"
private const val ROUTE_DECOY_FOLDER           = "decoy_folder/{id}?name={name}"
private const val ROUTE_DECOY_NOTES_INFO       = "decoy_notes_info"

@Composable
fun BonyNavHost() {
    val context = LocalContext.current
    val viewModel: StartupViewModel = hiltViewModel()
    val lockViewModel: LockViewModel = hiltViewModel()
    val mediaSettings: MediaSettingsViewModel = hiltViewModel()
    val chromeSettings: ThemeViewModel = hiltViewModel()
    val stealthGate: StealthGateViewModel = hiltViewModel()
    val sharedLinkViewModel: SharedLinkViewModel = hiltViewModel()
    val pendingSharedUrl by sharedLinkViewModel.pendingUrl.collectAsStateWithLifecycle()
    val notepadFrontEnabled by stealthGate.notepadFrontEnabled.collectAsStateWithLifecycle()
    val decoyUnlocked by stealthGate.decoyUnlocked.collectAsStateWithLifecycle()
    val isStealthLocked = notepadFrontEnabled && !decoyUnlocked

    // Stealth: only the decoy Notepad is composed — no writer, no settings.
    if (isStealthLocked) {
        DecoyNavHost(onUnlock = { stealthGate.unlock() })
        return
    }

    val uiDeclutter by chromeSettings.uiDeclutterEnabled.collectAsStateWithLifecycle()
    val startupState by viewModel.startupState.collectAsStateWithLifecycle()
    val isLocked by lockViewModel.isLocked.collectAsStateWithLifecycle()
    val pendingOpenDms by lockViewModel.pendingOpenDms.collectAsStateWithLifecycle()
    val imageLoadMode by mediaSettings.imageLoadMode.collectAsStateWithLifecycle()
    val videoQuality by mediaSettings.videoQuality.collectAsStateWithLifecycle()
    val videoPlaybackMode by mediaSettings.videoPlaybackMode.collectAsStateWithLifecycle()
    val videoThumbnails by mediaSettings.videoThumbnails.collectAsStateWithLifecycle()
    val avatarMode by mediaSettings.avatarMode.collectAsStateWithLifecycle()
    val avatarAnimated by mediaSettings.avatarAnimated.collectAsStateWithLifecycle()
    val navController = rememberNavController()

    LaunchedEffect(startupState) {
        if (startupState is StartupState.Ready && !(startupState as StartupState.Ready).hasAccount) {
            navController.navigate(ROUTE_ONBOARDING) { popUpTo(0) { inclusive = true } }
        }
    }

    // Locked: draw ONLY the lock screen — the writer is never composed, so a
    // returning user can never see a flash of the previous screen.
    if (isLocked) {
        PinLockScreen(onUnlocked = { /* unlock handled in PinLockViewModel */ })
        return
    }

    when (startupState) {
        StartupState.Loading -> {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = BonyColors.Accent, strokeWidth = 1.dp)
            }
        }
        is StartupState.Ready -> {
            val ready = startupState as StartupState.Ready
            val start = if (ready.hasAccount) ROUTE_MEDIA else ROUTE_ONBOARDING

            CompositionLocalProvider(
                LocalUiDeclutter provides uiDeclutter,
                LocalImageLoadMode provides imageLoadMode,
                LocalVideoQuality provides videoQuality,
                LocalVideoPlaybackMode provides videoPlaybackMode,
                LocalVideoThumbnails provides videoThumbnails,
                LocalAvatarMode provides avatarMode,
                LocalAnimatedAvatars provides avatarAnimated,
            ) {
                NavHost(navController = navController, startDestination = start) {
                    composable(ROUTE_ONBOARDING) {
                        OnboardingScreen(
                            onAccountAdded = {
                                navController.navigate(ROUTE_MEDIA) {
                                    popUpTo(ROUTE_ONBOARDING) { inclusive = true }
                                }
                            }
                        )
                    }
                    composable(ROUTE_MEDIA) {
                        // The gallery is the app's main function: it owns the
                        // MEDIA tab with the shared bottom bar below it.
                        WithBottomBar(current = BottomTab.MEDIA, navController = navController) {
                            MediaGalleryScreen(
                                onOpenBlossomSettings = { navController.navigate(ROUTE_BLOSSOM) },
                            )
                        }
                    }
                    composable(ROUTE_TOOLS) {
                        WithBottomBar(current = BottomTab.TOOLS, navController = navController) {
                            ToolsScreen(
                                onOpenFacebookBridge = { navController.navigate(ROUTE_FACEBOOK_BRIDGE) },
                                onOpenScheduledNotes = { navController.navigate(ROUTE_SCHEDULED_NOTES) },
                                onOpenOutbox = { navController.navigate("outbox") },
                                onOpenDeadManSwitch = { navController.navigate(ROUTE_DEAD_MAN_SWITCH) },
                                onOpenMemeMachine = { navController.navigate(ROUTE_MEME_MACHINE) },
                            )
                        }
                    }
                    composable(ROUTE_FACEBOOK_BRIDGE) {
                        FacebookBridgeScreen(
                            onBack = { navController.popBackStack() },
                        )
                    }
                    composable(ROUTE_SCHEDULED_NOTES) {
                        ScheduledNotesScreen(
                            onBack = { navController.popBackStack() },
                            onComposeNew = {
                                navController.navigate("schedule_composer?mode=${ScheduledNoteEntity.MODE_SCHEDULED}&editId=-1")
                            },
                            onEditNote = { id ->
                                navController.navigate("schedule_composer?mode=${ScheduledNoteEntity.MODE_SCHEDULED}&editId=$id")
                            },
                        )
                    }
                    composable("outbox") {
                        OutboxScreen(
                            onBack = { navController.popBackStack() },
                            onCompose = { navController.navigate("outbox_composer") },
                        )
                    }
                    composable("outbox_composer") {
                        OutboxComposerScreen(
                            onBack = { navController.popBackStack() },
                        )
                    }
                    composable(ROUTE_MEME_MACHINE) {
                        MemeMachineScreen(
                            onBack = { navController.popBackStack() },
                        )
                    }
                    composable(ROUTE_DEAD_MAN_SWITCH) {
                        DeadManSwitchScreen(
                            onBack = { navController.popBackStack() },
                            onSetupAppPin = { navController.navigate("pin_setup?duress=false&dmsStealth=false") },
                            onSetupStealthPin = { navController.navigate("pin_setup?duress=false&dmsStealth=true") },
                            onComposeNewNote = {
                                navController.navigate("schedule_composer?mode=${ScheduledNoteEntity.MODE_DEAD_MAN_SWITCH}&editId=-1")
                            },
                            onEditNote = { id ->
                                navController.navigate("schedule_composer?mode=${ScheduledNoteEntity.MODE_DEAD_MAN_SWITCH}&editId=$id")
                            },
                        )
                    }
                    composable(
                        ROUTE_SCHEDULE_COMPOSER,
                        arguments = listOf(
                            navArgument("mode") {
                                type = NavType.StringType
                                defaultValue = ScheduledNoteEntity.MODE_SCHEDULED
                            },
                            navArgument("editId") {
                                type = NavType.LongType
                                defaultValue = -1L
                            },
                        ),
                    ) { entry ->
                        val mode = entry.arguments?.getString("mode") ?: ScheduledNoteEntity.MODE_SCHEDULED
                        val editId = entry.arguments?.getLong("editId")?.takeIf { it > 0L }
                        ScheduledNoteComposerScreen(
                            mode = mode,
                            editNoteId = editId,
                            onBack = { navController.popBackStack() },
                        )
                    }
                    composable(ROUTE_SETTINGS) {
                        WithBottomBar(current = BottomTab.SETTINGS, navController = navController) {
                            SettingsScreen(
                                onBack = { /* root tab — nothing to pop */ },
                                onAddAccount = { navController.navigate(ROUTE_ADD_ACCOUNT) },
                                onAccountManagement = { navController.navigate(ROUTE_ACCOUNT_MANAGEMENT) },
                                onContentFilters = { navController.navigate(ROUTE_CONTENT_FILTERS) },
                                onBlossom = { navController.navigate(ROUTE_BLOSSOM) },
                                onRelays = { navController.navigate(ROUTE_RELAYS) },
                                onProfileEdit = { navController.navigate(ROUTE_PROFILE_EDIT) },
                                onPinSetup = { navController.navigate("pin_setup?duress=false&dmsStealth=false") },
                                onDuressPinSetup = { navController.navigate("pin_setup?duress=true&dmsStealth=false") },
                            )
                        }
                    }
                    composable(
                        ROUTE_PIN_SETUP,
                        arguments = listOf(
                            navArgument("duress") { type = NavType.BoolType; defaultValue = false },
                            navArgument("dmsStealth") { type = NavType.BoolType; defaultValue = false },
                        ),
                    ) { entry ->
                        val duress = entry.arguments?.getBoolean("duress") ?: false
                        val dmsStealth = entry.arguments?.getBoolean("dmsStealth") ?: false
                        // Full screen: a PIN is entered without the bottom bar.
                        PinSetupScreen(
                            onDone = { navController.popBackStack() },
                            onBack = { navController.popBackStack() },
                            isDuress = duress,
                            isDmsStealth = dmsStealth,
                        )
                    }
                    composable(ROUTE_CONTENT_FILTERS) {
                        ContentFiltersScreen(
                            onBack = { navController.popBackStack() },
                            onScreenTime = { navController.navigate(ROUTE_SCREEN_TIME) },
                        )
                    }
                    composable(ROUTE_SCREEN_TIME) {
                        ScreenTimeSettingsScreen(onBack = { navController.popBackStack() })
                    }
                    composable(ROUTE_BLOSSOM) {
                        BlossomSettingsScreen(onBack = { navController.popBackStack() })
                    }
                    composable(ROUTE_RELAYS) {
                        RelayManagementScreen(onBack = { navController.popBackStack() })
                    }
                    composable(ROUTE_PROFILE_EDIT) {
                        ProfileEditScreen(onBack = { navController.popBackStack() })
                    }
                    composable(ROUTE_ACCOUNT_MANAGEMENT) {
                        AccountManagementScreen(
                            onBack = { navController.popBackStack() },
                            onAddAccount = { navController.navigate(ROUTE_ADD_ACCOUNT) },
                        )
                    }
                    composable(ROUTE_ADD_ACCOUNT) {
                        OnboardingScreen(
                            onAccountAdded = {
                                navController.navigate(ROUTE_MEDIA) {
                                    popUpTo(navController.graph.findStartDestination().id) { inclusive = false }
                                }
                            }
                        )
                    }
                }

                // Stealth PIN route: runs after NavHost has attached its graph.
                LaunchedEffect(pendingOpenDms, ready.hasAccount) {
                    if (pendingOpenDms && ready.hasAccount) {
                        lockViewModel.consumePendingOpenDms()
                        navController.navigate(ROUTE_DEAD_MAN_SWITCH) {
                            launchSingleTop = true
                        }
                    }
                }

                // Shared media URL: automatically open the MEDIA tab so the
                // "Download Linked Media" sheet appears immediately.
                LaunchedEffect(pendingSharedUrl, ready.hasAccount) {
                    if (pendingSharedUrl != null && ready.hasAccount) {
                        navController.switchToTab(BottomTab.MEDIA)
                    }
                }
            }
        }
    }
}

// ── Stealth: the decoy Notepad front ─────────────────────────────────────────

@Composable
private fun DecoyNavHost(onUnlock: () -> Unit) {
    val navController = rememberNavController()
    val context = LocalContext.current
    NavHost(navController = navController, startDestination = ROUTE_DECOY_NOTES) {
        composable(ROUTE_DECOY_NOTES) {
            // Decoy notes — no bottom bar, no way back to T-Post except the
            // secret tap sequence on the decoy vault info screen.
            social.tbone.ui.decoy.DecoyNotesScreen(
                onBack = { /* in decoy, back does nothing — it's the root */ },
                onNewNote = { navController.navigate("decoy_note_editor?id=") },
                onOpenNote = { id -> navController.navigate("decoy_note_editor?id=" + Uri.encode(id)) },
                onNewChecklist = { navController.navigate("decoy_checklist_editor?id=&folder=") },
                onOpenChecklist = { id -> navController.navigate("decoy_checklist_editor?id=" + Uri.encode(id) + "&folder=") },
                onOpenFolder = { folderId, name ->
                    navController.navigate("decoy_folder/" + Uri.encode(folderId) + "?name=" + Uri.encode(name))
                },
                onInfo = { navController.navigate(ROUTE_DECOY_NOTES_INFO) },
                onShare = { text ->
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, text)
                    }
                    context.startActivity(Intent.createChooser(intent, "Share note"))
                },
                onPublish = { _ -> },
            )
        }
        composable(
            ROUTE_DECOY_NOTE_EDITOR,
            arguments = listOf(
                navArgument("id") { type = NavType.StringType; defaultValue = "" },
                navArgument("folder") { type = NavType.StringType; defaultValue = "" },
            ),
        ) { entry ->
            val id = entry.arguments?.getString("id") ?: ""
            val folder = entry.arguments?.getString("folder")?.takeIf { it.isNotBlank() }
            social.tbone.ui.decoy.DecoyNoteEditorScreen(
                id = id,
                folderId = folder,
                onBack = { navController.popBackStack() },
                onShare = { text ->
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, text)
                    }
                    context.startActivity(Intent.createChooser(intent, "Share note"))
                },
                onPublish = { _ -> },
            )
        }
        composable(
            ROUTE_DECOY_CHECKLIST_EDITOR,
            arguments = listOf(
                navArgument("id") { type = NavType.StringType; defaultValue = "" },
                navArgument("folder") { type = NavType.StringType; defaultValue = "" },
            ),
        ) { entry ->
            val id = entry.arguments?.getString("id") ?: ""
            val folder = entry.arguments?.getString("folder")?.takeIf { it.isNotBlank() }
            social.tbone.ui.decoy.DecoyChecklistEditorScreen(
                id = id,
                folderId = folder,
                onBack = { navController.popBackStack() },
                onShare = { text ->
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, text)
                    }
                    context.startActivity(Intent.createChooser(intent, "Share checklist"))
                },
            )
        }
        composable(
            ROUTE_DECOY_FOLDER,
            arguments = listOf(
                navArgument("id") { type = NavType.StringType },
                navArgument("name") { type = NavType.StringType; defaultValue = "folder" },
            ),
        ) { entry ->
            val folderId = entry.arguments?.getString("id") ?: ""
            val folderName = entry.arguments?.getString("name") ?: "folder"
            social.tbone.ui.decoy.DecoyFolderContentsScreen(
                folderId = folderId,
                folderName = folderName,
                onBack = { navController.popBackStack() },
                onNewNote = { navController.navigate("decoy_note_editor?id=&folder=" + Uri.encode(folderId)) },
                onOpenNote = { id -> navController.navigate("decoy_note_editor?id=" + Uri.encode(id) + "&folder=" + Uri.encode(folderId)) },
                onNewChecklist = { navController.navigate("decoy_checklist_editor?id=&folder=" + Uri.encode(folderId)) },
                onOpenChecklist = { id -> navController.navigate("decoy_checklist_editor?id=" + Uri.encode(id) + "&folder=" + Uri.encode(folderId)) },
                onShare = { text ->
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, text)
                    }
                    context.startActivity(Intent.createChooser(intent, "Share"))
                },
            )
        }
        composable(ROUTE_DECOY_NOTES_INFO) {
            social.tbone.ui.decoy.DecoyNotesInfoScreen(
                onBack = { navController.popBackStack() },
                onUnlock = onUnlock,
            )
        }
    }
}

@HiltViewModel
class StealthGateViewModel @Inject constructor(
    private val appSettings: social.tbone.settings.AppSettings,
    private val lockManager: AppLockManager,
) : ViewModel() {
    val notepadFrontEnabled: StateFlow<Boolean> = appSettings.notepadFrontEnabled
    val decoyUnlocked: StateFlow<Boolean> = appSettings.decoyUnlocked
    fun unlock() {
        viewModelScope.launch {
            lockManager.lockForStealthExit()
            appSettings.setDecoyUnlocked(true)
        }
    }
}

// ── Bottom-bar tab navigation ────────────────────────────────────────────────

/** Route for each bottom-bar tab. */
private fun routeFor(tab: BottomTab): String = when (tab) {
    BottomTab.MEDIA -> ROUTE_MEDIA
    BottomTab.TOOLS -> ROUTE_TOOLS
    BottomTab.SETTINGS -> ROUTE_SETTINGS
}

/**
 * Switches tabs the way a bottom bar should: one entry per tab (no stacking),
 * with each tab's own scroll position preserved.
 */
private fun NavHostController.switchToTab(tab: BottomTab) {
    navigate(routeFor(tab)) {
        popUpTo(graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}

/**
 * Wraps a top-level screen in the shared bottom bar so both tabs keep it.
 */
@Composable
private fun WithBottomBar(
    current: BottomTab,
    navController: NavHostController,
    content: @Composable () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(BonyColors.Bg),
    ) {
        Box(modifier = Modifier.weight(1f)) { content() }
        BonyBottomBar(
            selected = current,
            onSelect = { tab -> navController.switchToTab(tab) },
        )
    }
}

// ── Startup + lock ViewModels ────────────────────────────────────────────────

sealed interface StartupState {
    data object Loading : StartupState
    data class Ready(val hasAccount: Boolean) : StartupState
}

@HiltViewModel
class StartupViewModel @Inject constructor(
    accountRepository: AccountRepository,
) : ViewModel() {
    val startupState: StateFlow<StartupState> = accountRepository.activeAccount
        .map { account -> StartupState.Ready(hasAccount = account != null) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), StartupState.Loading)
}

/**
 * Whether the app-lock PIN gate is showing. The lock itself lives in
 * [AppLockManager] (which honours the auto-lock timeout and the duress PIN);
 * this only exposes it to the composition.
 */
@HiltViewModel
class LockViewModel @Inject constructor(
    private val lockManager: AppLockManager,
) : ViewModel() {
    val isLocked: StateFlow<Boolean> = lockManager.isLocked
    val pendingOpenDms: StateFlow<Boolean> = lockManager.pendingOpenDms
    fun unlock() = lockManager.unlock()
    fun consumePendingOpenDms() = lockManager.consumePendingOpenDms()
}

@HiltViewModel
class SharedLinkViewModel @Inject constructor(
    sharedLinkBus: social.tbone.media.SharedLinkBus,
) : ViewModel() {
    val pendingUrl: StateFlow<String?> = sharedLinkBus.pendingUrl
}
