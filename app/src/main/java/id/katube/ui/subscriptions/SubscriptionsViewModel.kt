package id.katube.ui.subscriptions

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import id.katube.data.auth.AuthRepository
import id.katube.data.model.ChannelItem
import id.katube.data.model.VideoItem
import id.katube.data.sync.YouTubeSyncRepository
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class SubscriptionsViewModel @Inject constructor(
    private val syncRepository: YouTubeSyncRepository,
    private val authRepository: AuthRepository,
) : ViewModel() {

    val isLoggedIn: StateFlow<Boolean> = authRepository.isLoggedIn
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val subscribedChannels: StateFlow<List<ChannelItem>> = syncRepository.subscribedChannels
    private val _hiddenVideoIds = kotlinx.coroutines.flow.MutableStateFlow<Set<String>>(emptySet())
    val subscriptionFeed: StateFlow<List<VideoItem>> = kotlinx.coroutines.flow.combine(syncRepository.subscriptionFeed, _hiddenVideoIds) { feed, hidden ->
        feed.filter { it.id !in hidden }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val isSyncing: StateFlow<Boolean> = syncRepository.isSyncing

    private var lastSyncTime = 0L

    fun removeVideo(videoId: String) {
        _hiddenVideoIds.value = _hiddenVideoIds.value + videoId
    }

    fun sync(force: Boolean = false) {
        val now = System.currentTimeMillis()
        // Jangan sync ulang jika data saluran sudah ada dan sinkronisasi terakhir kurang dari 10 menit
        if (!force && now - lastSyncTime < 10 * 60 * 1000L && subscribedChannels.value.isNotEmpty()) {
            return
        }
        lastSyncTime = now
        viewModelScope.launch {
            syncRepository.syncAll()
        }
    }

    suspend fun refreshSuspend() {
        val account = authRepository.account.first()
        if (account.isLoggedIn) {
            sync(force = true)
        }
    }
}
