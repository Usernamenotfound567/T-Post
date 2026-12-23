package social.tbone.ui.tools

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import social.tbone.account.Account
import social.tbone.account.AccountRepository
import social.tbone.db.BlossomBlobEntity
import social.tbone.db.ScheduledNoteEntity
import social.tbone.media.BlossomLibrary
import social.tbone.media.VideoUploadQuality
import social.tbone.media.blossom.BlossomUploader
import social.tbone.schedule.ScheduledNoteAlarmScheduler
import social.tbone.schedule.ScheduledNoteManager
import social.tbone.security.AppLockManager
import social.tbone.settings.AppSettings
import javax.inject.Inject

data class DeadManUiState(
    val pinEnabled: Boolean = false,
    val dmsEnabled: Boolean = false,
    val intervalHours: Int = 72,
    val lastCheckInMillis: Long = 0L,
    val deadlineMillis: Long = 0L,
    val stealthPinEnabled: Boolean = false,
    val hiddenFromTools: Boolean = false,
    val notes: List<ScheduledNoteEntity> = emptyList(),
)

data class ComposerWorkState(
    val uploadingKind: String? = null,
    val saving: Boolean = false,
    val publishingIds: Set<Long> = emptySet(),
    val message: String? = null,
    val error: String? = null,
)

@HiltViewModel
class ScheduledNoteViewModel @Inject constructor(
    private val manager: ScheduledNoteManager,
    private val alarmScheduler: ScheduledNoteAlarmScheduler,
    private val accountRepository: AccountRepository,
    private val blossomLibrary: BlossomLibrary,
    private val appSettings: AppSettings,
    private val appLockManager: AppLockManager,
    blossomUploader: BlossomUploader,
) : ViewModel() {

    val scheduledNotes: StateFlow<List<ScheduledNoteEntity>> = manager.observeScheduledNotes()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val accounts: StateFlow<List<Account>> = accountRepository.accounts
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val activeAccount: StateFlow<Account?> = accountRepository.activeAccount
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /**
     * Servers offered for an explicit pick: the local pool plus, while Beaver
     * Mode is on, the account's published Blossom servers.
     */
    val blossomServers: StateFlow<List<String>> = blossomUploader.serverChoices
        .map { it.servers }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** True while auto uploads follow the published Blossom list. */
    val blossomBeaverMode: StateFlow<Boolean> = appSettings.blossomBeaverMode

    val mediaBlobs: StateFlow<List<BlossomBlobEntity>> = blossomLibrary.uploads
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val dmsCore = combine(
        appLockManager.isPinEnabled,
        appSettings.dmsEnabled,
        appSettings.dmsIntervalHours,
        appSettings.dmsLastCheckInMillis,
        appSettings.dmsDeadlineMillis,
    ) { pin, enabled, hours, lastCheckIn, deadline ->
        DeadManUiState(
            pinEnabled = pin,
            dmsEnabled = enabled,
            intervalHours = hours,
            lastCheckInMillis = lastCheckIn,
            deadlineMillis = deadline,
        )
    }

    val dmsState: StateFlow<DeadManUiState> = combine(
        dmsCore,
        appLockManager.isDmsPinEnabled,
        appLockManager.isDmsHidden,
        manager.observeDeadManSwitchNotes(),
    ) { core, stealthPin, hidden, notes ->
        core.copy(
            stealthPinEnabled = stealthPin,
            hiddenFromTools = hidden,
            notes = notes,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DeadManUiState())

    private val _work = MutableStateFlow(ComposerWorkState())
    val work: StateFlow<ComposerWorkState> = _work.asStateFlow()

    fun canScheduleExactAlarms(): Boolean = alarmScheduler.canScheduleExactAlarms()

    fun clearBanner() {
        _work.update { it.copy(message = null, error = null) }
    }

    suspend fun loadNote(id: Long): ScheduledNoteEntity? = manager.getNoteById(id)

    fun uploadAttachment(
        uri: Uri,
        kind: String,
        accountPubkey: String,
        preferredServer: String?,
        preserveOriginalAudio: Boolean,
        videoQuality: VideoUploadQuality? = null,
        onUploaded: (String) -> Unit,
    ) {
        if (_work.value.uploadingKind != null) return
        _work.update { it.copy(uploadingKind = kind, error = null, message = null) }
        viewModelScope.launch {
            runCatching {
                manager.uploadAttachment(
                    uri = uri,
                    kind = kind,
                    accountPubkey = accountPubkey,
                    preferredServer = preferredServer,
                    preserveOriginalAudio = preserveOriginalAudio,
                    videoQuality = videoQuality,
                )
            }.onSuccess { url ->
                _work.update { it.copy(uploadingKind = null, message = "Uploaded $kind to Blossom") }
                onUploaded(url)
            }.onFailure { err ->
                _work.update {
                    it.copy(
                        uploadingKind = null,
                        error = err.message ?: "Could not upload $kind",
                    )
                }
            }
        }
    }

    fun saveNote(
        existingId: Long?,
        mode: String,
        accountPubkey: String,
        content: String,
        extraHashtags: List<String>,
        contentWarning: String,
        pollEnabled: Boolean,
        pollOptions: List<String>,
        pollMultiple: Boolean,
        blossomServer: String?,
        scheduledAtMillis: Long,
        onSaved: () -> Unit,
    ) {
        if (_work.value.saving) return
        _work.update { it.copy(saving = true, error = null, message = null) }
        viewModelScope.launch {
            runCatching {
                manager.saveNote(
                    existingId = existingId,
                    mode = mode,
                    accountPubkey = accountPubkey,
                    content = content,
                    extraHashtags = extraHashtags,
                    contentWarning = contentWarning,
                    pollEnabled = pollEnabled,
                    pollOptions = pollOptions,
                    pollMultiple = pollMultiple,
                    blossomServer = blossomServer,
                    scheduledAtMillis = scheduledAtMillis,
                )
            }.onSuccess {
                _work.update {
                    it.copy(
                        saving = false,
                        message = if (mode == ScheduledNoteEntity.MODE_DEAD_MAN_SWITCH) {
                            "Saved to Dead Man's Switch queue"
                        } else {
                            "Note scheduled"
                        },
                    )
                }
                onSaved()
            }.onFailure { err ->
                _work.update { it.copy(saving = false, error = err.message ?: "Could not save note") }
            }
        }
    }

    fun deleteNote(noteId: Long) {
        viewModelScope.launch {
            runCatching { manager.deleteNote(noteId) }
                .onSuccess { _work.update { it.copy(message = "Deleted note") } }
                .onFailure { err -> _work.update { it.copy(error = err.message ?: "Could not delete note") } }
        }
    }

    fun publishNow(noteId: Long) {
        if (noteId in _work.value.publishingIds) return
        _work.update { it.copy(publishingIds = it.publishingIds + noteId, error = null, message = null) }
        viewModelScope.launch {
            val result = manager.publishNote(noteId)
            _work.update { state ->
                state.copy(
                    publishingIds = state.publishingIds - noteId,
                    message = if (result.isSuccess) "Published to Nostr relays" else null,
                    error = result.exceptionOrNull()?.message,
                )
            }
        }
    }

    // ── Dead Man's Switch Controls ───────────────────────────────────────────

    fun setDeadManArmed(armed: Boolean, intervalHours: Int) {
        viewModelScope.launch {
            runCatching {
                if (armed) manager.armDeadManSwitch(intervalHours)
                else manager.disarmDeadManSwitch()
            }.onSuccess {
                _work.update {
                    it.copy(
                        message = if (armed) "Dead Man's Switch armed" else "Dead Man's Switch disarmed",
                        error = null,
                    )
                }
            }.onFailure { err ->
                _work.update { it.copy(error = err.message ?: "Could not update switch") }
            }
        }
    }

    fun setDeadManInterval(hours: Int) {
        viewModelScope.launch {
            runCatching { manager.updateDeadManInterval(hours) }
                .onSuccess {
                    _work.update { it.copy(message = "Inactivity timer updated", error = null) }
                }
                .onFailure { err ->
                    _work.update { it.copy(error = err.message ?: "Could not update timer") }
                }
        }
    }

    fun checkInNow() {
        viewModelScope.launch {
            runCatching { manager.recordDeadManCheckInIfArmed() }
                .onSuccess {
                    _work.update { it.copy(message = "Check-in recorded — countdown reset", error = null) }
                }
                .onFailure { err ->
                    _work.update { it.copy(error = err.message ?: "Check-in failed") }
                }
        }
    }

    fun setHiddenFromTools(hidden: Boolean) {
        viewModelScope.launch {
            runCatching { manager.setDeadManHidden(hidden) }
                .onSuccess {
                    _work.update {
                        it.copy(
                            message = if (hidden) {
                                "Hidden from Tools — unlock with your stealth PIN to open"
                            } else {
                                "Dead Man's Switch visible in Tools again"
                            },
                            error = null,
                        )
                    }
                }
                .onFailure { err ->
                    _work.update { it.copy(error = err.message ?: "Could not change visibility") }
                }
        }
    }

    fun removeStealthPin() {
        viewModelScope.launch {
            runCatching { manager.removeStealthPin() }
                .onSuccess {
                    _work.update { it.copy(message = "Stealth PIN removed & tool made visible", error = null) }
                }
                .onFailure { err ->
                    _work.update { it.copy(error = err.message ?: "Could not remove stealth PIN") }
                }
        }
    }
}
