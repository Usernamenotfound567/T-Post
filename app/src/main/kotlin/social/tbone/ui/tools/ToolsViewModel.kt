package social.tbone.ui.tools

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import social.tbone.bridge.FacebookBridgeManager
import social.tbone.db.ScheduledNoteEntity
import social.tbone.meme.MemeMachineManager
import social.tbone.schedule.ScheduledNoteManager
import social.tbone.settings.AppSettings
import javax.inject.Inject

data class ToolsSummary(
    val totalBridges: Int = 0,
    val activeBridges: Int = 0,
    val totalSyncedPosts: Int = 0,
    val pendingScheduledNotes: Int = 0,
    val dmsEnabled: Boolean = false,
    val dmsHidden: Boolean = false,
    val dmsPendingNotes: Int = 0,
    val memeMachineEnabled: Boolean = false,
    val memeMachineQueueSize: Int = 0,
    val memeMachinePostedCount: Int = 0,
)

private class MemeFlowTriple(
    val bridges: List<social.tbone.db.FacebookBridgeEntity>,
    val scheduled: List<ScheduledNoteEntity>,
    val dmsNotes: List<ScheduledNoteEntity>,
    val meme: social.tbone.meme.MemeMachineConfig,
)

@HiltViewModel
class ToolsViewModel @Inject constructor(
    bridgeManager: FacebookBridgeManager,
    scheduledNoteManager: ScheduledNoteManager,
    memeMachineManager: MemeMachineManager,
    appSettings: AppSettings,
) : ViewModel() {

    val summary: StateFlow<ToolsSummary> = combine(
        bridgeManager.observeBridges(),
        scheduledNoteManager.observeScheduledNotes(),
        scheduledNoteManager.observeDeadManSwitchNotes(),
        memeMachineManager.config,
    ) { bridges, scheduled, dmsNotes, meme ->
        MemeFlowTriple(bridges, scheduled, dmsNotes, meme)
    }.combine(
        appSettings.dmsEnabled,
        appSettings.dmsHidden,
    ) { triple, dmsEnabled, dmsHidden ->
        ToolsSummary(
            totalBridges = triple.bridges.size,
            activeBridges = triple.bridges.count { it.enabled },
            totalSyncedPosts = triple.bridges.sumOf { it.syncedPostCount },
            pendingScheduledNotes = triple.scheduled.count { it.status == ScheduledNoteEntity.STATUS_PENDING },
            dmsEnabled = dmsEnabled,
            dmsHidden = dmsHidden,
            dmsPendingNotes = triple.dmsNotes.count { it.status == ScheduledNoteEntity.STATUS_PENDING },
            memeMachineEnabled = triple.meme.enabled,
            memeMachineQueueSize = triple.meme.queue.size,
            memeMachinePostedCount = triple.meme.postedCount,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ToolsSummary())
}
