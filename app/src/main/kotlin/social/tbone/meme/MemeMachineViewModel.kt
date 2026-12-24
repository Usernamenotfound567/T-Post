package social.tbone.meme

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import social.tbone.meme.MemeMachineConfig
import javax.inject.Inject

@HiltViewModel
class MemeMachineViewModel @Inject constructor(
    private val manager: MemeMachineManager,
) : ViewModel() {

    val config = manager.config

    fun saveConfig(config: MemeMachineConfig) {
        viewModelScope.launch(Dispatchers.IO) { manager.saveConfig(config) }
    }

    fun addImages(uris: List<Uri>) {
        viewModelScope.launch(Dispatchers.IO) {
            manager.addImages(uris.filter { it != null })
        }
    }

    fun removeImageAt(index: Int) {
        viewModelScope.launch(Dispatchers.IO) { manager.removeImageAt(index) }
    }

    fun clearQueue() {
        viewModelScope.launch(Dispatchers.IO) { manager.clearQueue() }
    }
}
