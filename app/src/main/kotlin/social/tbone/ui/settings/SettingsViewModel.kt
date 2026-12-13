package social.tbone.ui.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import social.tbone.account.Account
import social.tbone.account.AccountRepository
import social.tbone.logging.LogRepository
import social.tbone.lists.PublishedRelayLists
import social.tbone.lists.RelayListFetcher
import social.tbone.nostr.EventKind
import social.tbone.security.AppLockManager
import social.tbone.settings.AppSettings
import social.tbone.settings.AvatarMode
import social.tbone.settings.ImageLoadMode
import social.tbone.settings.OrbotHelper
import social.tbone.settings.ThemeMode
import social.tbone.settings.UiTheme
import social.tbone.settings.VideoPlaybackMode
import social.tbone.settings.VideoQuality
import social.tbone.stealth.StealthManager
import javax.inject.Inject

/**
 * Settings state for T-Post.
 *
 * Every privacy control in the app is reachable from one place: the app-lock
 * PIN, the duress PIN, the screenshot blocker, the Tor/Orbot routing switches,
 * the content filters with their parental gate and screen-time budget, the
 * Notepad stealth front and its decoy vault, plus the Blossom upload servers.
 */
@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val accountRepository: AccountRepository,
    private val relayListFetcher: RelayListFetcher,
    val logRepository: LogRepository,
    private val appSettings: AppSettings,
    private val lockManager: AppLockManager,
    private val stealthManager: StealthManager,
    @ApplicationContext context: Context,
) : ViewModel() {

    val accounts: StateFlow<List<Account>> = accountRepository.accounts
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val activeAccount: StateFlow<Account?> = accountRepository.activeAccount
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** How many relays the active account publishes to (summary on the Settings row). */
    val relayCount: StateFlow<Int> = accountRepository.activeAccount
        .map { it?.effectiveRelays()?.size ?: 0 }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    val confirmExternalLinks: StateFlow<Boolean> = appSettings.confirmExternalLinks

    // ── Tor / Orbot ──────────────────────────────────────────────────────────
    val torEnabled: StateFlow<Boolean> = appSettings.torEnabled
    val torKillSwitch: StateFlow<Boolean> = appSettings.torKillSwitch

    /** True if Orbot is installed — checked once at construction, no async probe needed. */
    val orbotInstalled: Boolean = OrbotHelper.isInstalled(context)

    fun setTorKillSwitch(enabled: Boolean) {
        viewModelScope.launch { appSettings.setTorKillSwitch(enabled) }
    }

    fun setTorEnabled(enabled: Boolean) {
        viewModelScope.launch { appSettings.setTorEnabled(enabled) }
    }

    // ── app lock ─────────────────────────────────────────────────────────────
    val pinEnabled: StateFlow<Boolean> = lockManager.isPinEnabled
    val duressPinEnabled: StateFlow<Boolean> = lockManager.isDuressPinEnabled
    val appPinKeypadScrambled: StateFlow<Boolean> = appSettings.appPinKeypadScrambled

    val pinAutoLockMinutes: StateFlow<Int> = appSettings.pinAutoLockMinutes
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 5)

    val screenshotBlockEnabled: StateFlow<Boolean> = appSettings.screenshotBlockEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    fun setScreenshotBlockEnabled(enabled: Boolean) {
        viewModelScope.launch { appSettings.setScreenshotBlockEnabled(enabled) }
    }

    fun setAppPinKeypadScrambled(enabled: Boolean) {
        viewModelScope.launch { appSettings.setAppPinKeypadScrambled(enabled) }
    }

    fun setPinAutoLockMinutes(minutes: Int) {
        viewModelScope.launch { appSettings.setPinAutoLockMinutes(minutes) }
    }

    fun disablePin() {
        viewModelScope.launch { lockManager.disablePin() }
    }

    fun disableDuressPin() {
        viewModelScope.launch { lockManager.disableDuressPin() }
    }

    fun setConfirmExternalLinks(enabled: Boolean) {
        viewModelScope.launch { appSettings.setConfirmExternalLinks(enabled) }
    }

    // ── posting / attribution ────────────────────────────────────────────────
    val clientTagEnabled: StateFlow<Boolean> = appSettings.clientTagEnabled

    fun setClientTagEnabled(enabled: Boolean) {
        viewModelScope.launch { appSettings.setClientTagEnabled(enabled) }
    }

    // ── media rendering ──────────────────────────────────────────────────────
    val imageLoadMode: StateFlow<ImageLoadMode> = appSettings.imageLoadMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ImageLoadMode.ON)

    val videoQuality: StateFlow<VideoQuality> = appSettings.videoQuality
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), VideoQuality.REGULAR)

    val videoPlaybackMode: StateFlow<VideoPlaybackMode> = appSettings.videoPlaybackMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), VideoPlaybackMode.PLAY_ON_TAP)

    val videoThumbnails: StateFlow<Boolean> = appSettings.videoThumbnails
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    val imageCacheLightweight: StateFlow<Boolean> = appSettings.imageCacheLightweight
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    fun setImageLoadMode(mode: ImageLoadMode) {
        viewModelScope.launch { appSettings.setImageLoadMode(mode) }
    }

    fun setVideoQuality(quality: VideoQuality) {
        viewModelScope.launch { appSettings.setVideoQuality(quality) }
    }

    fun setVideoPlaybackMode(mode: VideoPlaybackMode) {
        viewModelScope.launch { appSettings.setVideoPlaybackMode(mode) }
    }

    fun setVideoThumbnails(enabled: Boolean) {
        viewModelScope.launch { appSettings.setVideoThumbnails(enabled) }
    }

    fun setImageCacheLightweight(enabled: Boolean) {
        viewModelScope.launch { appSettings.setImageCacheLightweight(enabled) }
    }

    // ── avatars ──────────────────────────────────────────────────────────────
    val avatarMode: StateFlow<AvatarMode> = appSettings.avatarMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AvatarMode.REGULAR)

    val avatarAnimated: StateFlow<Boolean> = appSettings.avatarAnimated
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    fun setAvatarMode(mode: AvatarMode) {
        viewModelScope.launch { appSettings.setAvatarMode(mode) }
    }

    fun setAvatarAnimated(animated: Boolean) {
        viewModelScope.launch { appSettings.setAvatarAnimated(animated) }
    }

    // ── appearance ───────────────────────────────────────────────────────────
    val themeMode: StateFlow<ThemeMode> = appSettings.themeMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ThemeMode.DARK)

    /** Custom accent as "#RRGGBB", or null for the default green. */
    val accentColor: StateFlow<String?> = appSettings.accentColor

    val uiTheme: StateFlow<UiTheme> = appSettings.uiTheme
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), UiTheme.BONY)

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch { appSettings.setThemeMode(mode) }
    }

    fun setAccentColor(hex: String?) {
        viewModelScope.launch { appSettings.setAccentColor(hex) }
    }

    fun setUiTheme(theme: UiTheme) {
        viewModelScope.launch { appSettings.setUiTheme(theme) }
    }

    // ── content filters ──────────────────────────────────────────────────────
    val hideNsfw: StateFlow<Boolean> = appSettings.hideNsfw
    val bleepWords: StateFlow<Set<String>> = appSettings.bleepWords
    val hideWords: StateFlow<Set<String>> = appSettings.hideWords

    fun toggleHideNsfw() {
        viewModelScope.launch { appSettings.setHideNsfw(!appSettings.hideNsfw.value) }
    }

    fun addBleepWord(word: String) {
        viewModelScope.launch { appSettings.addBleepWord(word) }
    }

    fun removeBleepWord(word: String) {
        viewModelScope.launch { appSettings.removeBleepWord(word) }
    }

    fun addHideWord(word: String) {
        viewModelScope.launch { appSettings.addHideWord(word) }
    }

    fun removeHideWord(word: String) {
        viewModelScope.launch { appSettings.removeHideWord(word) }
    }

    // ── blossom media uploads ────────────────────────────────────────────────
    val blossomServers: StateFlow<Set<String>> = appSettings.blossomServers
    val blossomDefaultServer: StateFlow<String?> = appSettings.blossomDefaultServer
    val blossomCompress: StateFlow<Boolean> = appSettings.blossomCompress
    val blossomAudioCompress: StateFlow<Boolean> = appSettings.blossomAudioCompress

    /** True while auto uploads follow the account's published Blossom server list. */
    val blossomBeaverMode: StateFlow<Boolean> = appSettings.blossomBeaverMode

    fun setBlossomBeaverMode(enabled: Boolean) {
        viewModelScope.launch { appSettings.setBlossomBeaverMode(enabled) }
    }

    /** Re-adds the built-in servers without touching custom ones. */
    fun restoreDefaultBlossomServers() {
        viewModelScope.launch { appSettings.restoreDefaultBlossomServers() }
    }

    private val _blossomSyncState = MutableStateFlow(PublishedListSyncState())
    val blossomSyncState: StateFlow<PublishedListSyncState> = _blossomSyncState.asStateFlow()

    /** Fetches kind 10063 and adds valid published servers without deleting local servers. */
    fun syncBlossomServers() {
        if (_blossomSyncState.value.syncing) return
        viewModelScope.launch {
            _blossomSyncState.value = PublishedListSyncState(syncing = true, message = "syncing published list…")
            try {
                val account = accountRepository.activeAccount.first()
                    ?: error("Add an account before syncing a published Blossom list.")
                val result = relayListFetcher.fetchLatest(
                    pubkey = account.pubkey,
                    kind = EventKind.BLOSSOM_SERVER_LIST,
                    seedRelays = account.relays,
                )
                val event = result.event ?: run {
                    _blossomSyncState.value = PublishedListSyncState(
                        message = if (result.reachedRelays) "No published Blossom server list was found."
                        else "Could not reach your relays. Try again.",
                        isError = true,
                    )
                    return@launch
                }
                val imported = PublishedRelayLists.blossomServers(event)
                if (imported.isEmpty()) {
                    _blossomSyncState.value = PublishedListSyncState(
                        message = "The published list contains no valid Blossom servers.",
                        isError = true,
                    )
                    return@launch
                }
                val merged = appSettings.blossomServers.value + imported
                appSettings.setBlossomServers(merged)
                _blossomSyncState.value = PublishedListSyncState(
                    message = "Synced ${imported.size} published Blossom server${if (imported.size == 1) "" else "s"}; local servers were kept.",
                )
            } catch (error: Exception) {
                _blossomSyncState.value = PublishedListSyncState(
                    message = error.message ?: "Could not sync the published Blossom list.",
                    isError = true,
                )
            }
        }
    }

    fun addBlossomServer(url: String) {
        viewModelScope.launch { appSettings.addBlossomServer(url) }
    }

    fun removeBlossomServer(url: String) {
        viewModelScope.launch { appSettings.removeBlossomServer(url) }
    }

    fun setBlossomDefaultServer(url: String?) {
        viewModelScope.launch { appSettings.setBlossomDefaultServer(url) }
    }

    fun setBlossomCompress(enabled: Boolean) {
        viewModelScope.launch { appSettings.setBlossomCompress(enabled) }
    }

    fun setBlossomAudioCompress(enabled: Boolean) {
        viewModelScope.launch { appSettings.setBlossomAudioCompress(enabled) }
    }

    // ── screen time (parental) ───────────────────────────────────────────────
    val screenTimeEnabled: StateFlow<Boolean> = appSettings.screenTimeEnabled
    val screenTimeMinutes: StateFlow<Int> = appSettings.screenTimeMinutes

    fun setScreenTimeEnabled(enabled: Boolean) {
        viewModelScope.launch { appSettings.setScreenTimeEnabled(enabled) }
    }

    fun setScreenTimeMinutes(minutes: Int) {
        viewModelScope.launch { appSettings.setScreenTimeMinutes(minutes.coerceIn(5, 24 * 60)) }
    }

    // ── parental pin (locks the filter settings) ─────────────────────────────
    val parentalPinEnabled: StateFlow<Boolean> = appSettings.parentalPinEnabled

    /**
     * Whether the Content Filters folder (filters + screen time) is unlocked.
     * Shared across the folder's screens via [AppSettings]; session-only.
     */
    val filtersUnlocked: StateFlow<Boolean> = appSettings.parentalUnlocked

    fun unlockFilters() {
        appSettings.setParentalUnlocked(true)
    }

    fun relockFilters() {
        appSettings.setParentalUnlocked(false)
    }

    /** Set by the Content Filters folder screen: relock when it is popped. */
    private var relockOnClear = false
    fun markAsParentalGate() { relockOnClear = true }

    override fun onCleared() {
        if (relockOnClear) appSettings.setParentalUnlocked(false)
        super.onCleared()
    }

    suspend fun verifyParentalPin(input: String): Boolean {
        val stored = appSettings.getParentalPinHash() ?: return false
        val ok = social.tbone.security.PinHasher.verify(input, stored)
        if (ok && social.tbone.security.PinHasher.isLegacy(stored)) {
            appSettings.setParentalPinHash(social.tbone.security.PinHasher.hash(input))
        }
        return ok
    }

    fun setParentalPin(pin: String) {
        viewModelScope.launch {
            appSettings.setParentalPinHash(social.tbone.security.PinHasher.hash(pin))
            appSettings.setParentalPinEnabled(true)
            appSettings.setParentalUnlocked(true)
        }
    }

    fun disableParentalPin() {
        viewModelScope.launch {
            appSettings.setParentalPinEnabled(false)
            appSettings.setParentalPinHash("")
            appSettings.setParentalUnlocked(false)
        }
    }

    // ── stealth: Notepad front ───────────────────────────────────────────────
    val notepadFrontEnabled: StateFlow<Boolean> = appSettings.notepadFrontEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    fun setNotepadFrontEnabled(enabled: Boolean) {
        viewModelScope.launch {
            try {
                stealthManager.setNotepadFront(enabled)
                appSettings.setNotepadFrontEnabled(enabled)
            } catch (e: Exception) {
                timber.log.Timber.e(e, "Could not switch launcher disguise")
            }
        }
    }

    suspend fun markNotepadDisclaimerShown() {
        appSettings.setNotepadFrontDisclaimerShown(true)
    }

    // ── accounts ─────────────────────────────────────────────────────────────
    fun switchAccount(pubkey: String) {
        viewModelScope.launch { accountRepository.setActiveAccount(pubkey) }
    }

    fun removeAccount(pubkey: String) {
        viewModelScope.launch { accountRepository.removeAccount(pubkey) }
    }

    // ── stealth: hidden accounts ─────────────────────────────────────────────
    private val _hiddenUnlockMessage = MutableStateFlow<String?>(null)
    val hiddenUnlockMessage: StateFlow<String?> = _hiddenUnlockMessage.asStateFlow()

    fun hideAccount(pubkey: String, pin: String) {
        viewModelScope.launch {
            accountRepository.setHidden(pubkey, true, pin)
            _hiddenUnlockMessage.value = "Account hidden — only your PIN will bring it back"
            kotlinx.coroutines.delay(2500)
            _hiddenUnlockMessage.value = null
        }
    }

    fun unhideAccount(pubkey: String) {
        viewModelScope.launch {
            accountRepository.setHidden(pubkey, false)
        }
    }

    fun unlockHiddenAccount(pin: String) {
        viewModelScope.launch {
            val ok = accountRepository.unlockHiddenByPin(pin)
            _hiddenUnlockMessage.value = if (ok) "Hidden account unlocked" else "Wrong PIN"
            kotlinx.coroutines.delay(2000)
            _hiddenUnlockMessage.value = null
        }
    }

    fun clearHiddenMessage() { _hiddenUnlockMessage.value = null }
}
