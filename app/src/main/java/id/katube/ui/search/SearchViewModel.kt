package id.katube.ui.search

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import id.katube.data.auth.AuthRepository
import id.katube.data.extractor.YouTubeRepository
import id.katube.data.model.ChannelItem
import id.katube.data.model.VideoItem
import id.katube.data.preferences.UserPreferencesRepository
import id.katube.data.sync.YouTubeSyncRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

enum class SearchFilterTab(val label: String) {
    ALL("Semua"),
    VIDEOS("Video"),
    LIVE("Live"),
    CHANNELS("Channel"),
}

sealed interface SearchResultState {
    object Idle : SearchResultState
    object Loading : SearchResultState
    data class Success(
        val channels: List<ChannelItem> = emptyList(),
        val videos: List<VideoItem> = emptyList(),
        val liveVideos: List<VideoItem> = emptyList(),
    ) : SearchResultState
    data class Error(val message: String) : SearchResultState
}

@HiltViewModel
class SearchViewModel @Inject constructor(
    private val repository: YouTubeRepository,
    private val preferencesRepository: UserPreferencesRepository,
    private val syncRepository: YouTubeSyncRepository,
    private val authRepository: AuthRepository,
) : ViewModel() {

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    private val _suggestions = MutableStateFlow<List<String>>(emptyList())
    val suggestions: StateFlow<List<String>> = _suggestions.asStateFlow()

    private val _resultState = MutableStateFlow<SearchResultState>(SearchResultState.Idle)
    val resultState: StateFlow<SearchResultState> = _resultState.asStateFlow()

    private val _isLoadingMore = MutableStateFlow(false)
    val isLoadingMore: StateFlow<Boolean> = _isLoadingMore.asStateFlow()

    private val _selectedTab = MutableStateFlow(SearchFilterTab.ALL)
    val selectedTab: StateFlow<SearchFilterTab> = _selectedTab.asStateFlow()

    val searchHistory: StateFlow<List<String>> = preferencesRepository.searchHistory
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList(),
        )

    val searchHistoryEnabled: StateFlow<Boolean> = preferencesRepository.searchHistoryEnabled
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = true,
        )

    private val searchChannels = mutableListOf<ChannelItem>()
    private val rawNewestVideos = mutableListOf<VideoItem>()
    private val rawRelevantVideos = mutableListOf<VideoItem>()
    private val rawLiveVideos = mutableListOf<VideoItem>()
    private var newestContinuationToken: String? = null
    private var searchPageIndex = 0
    private var isCurrentlyLoadingMore = false
    private var debounceJob: Job? = null
    private var searchJob: Job? = null
    private var loadMoreJob: Job? = null

    fun setFilterTab(tab: SearchFilterTab) {
        _selectedTab.value = tab
    }

    fun onQueryChange(newQuery: String) {
        _query.value = newQuery
        if (newQuery.isBlank()) {
            _suggestions.value = emptyList()
            _resultState.value = SearchResultState.Idle
            return
        }

        debounceJob?.cancel()
        debounceJob = viewModelScope.launch {
            delay(300) // Debounce 300ms untuk autocomplete
            val result = repository.getSearchSuggestions(newQuery)
            _suggestions.value = result.getOrDefault(emptyList())
        }
    }

    fun search(queryToSearch: String) {
        val trimmed = queryToSearch.trim()
        if (trimmed.isEmpty()) return

        _query.value = trimmed
        _suggestions.value = emptyList()

        // Catat pencarian ke riwayat lokal & sinkronkan ke server YouTube jika diaktifkan di Pengaturan
        viewModelScope.launch {
            if (preferencesRepository.searchHistoryEnabled.first()) {
                preferencesRepository.addSearchQuery(trimmed)
                syncRepository.recordSearchQuery(trimmed)
            }
        }

        searchJob?.cancel()
        loadMoreJob?.cancel()
        isCurrentlyLoadingMore = false
        _isLoadingMore.value = false

        searchJob = viewModelScope.launch {
            _selectedTab.value = SearchFilterTab.ALL
            _resultState.value = SearchResultState.Loading
            searchChannels.clear()
            rawNewestVideos.clear()
            rawRelevantVideos.clear()
            rawLiveVideos.clear()
            newestContinuationToken = null
            searchPageIndex = 0

            val cookies = try {
                val acc = authRepository.account.first()
                if (acc.isLoggedIn) acc.cookies else ""
            } catch (_: Exception) {
                ""
            }

            val (unifiedResult, newestResult, liveResult) = coroutineScope {
                val unifiedDeferred = async { repository.searchUnified(trimmed) }
                val newestDeferred = async { syncRepository.fetchNewestSearchVideos(trimmed) }
                val liveDeferred = async { syncRepository.fetchLiveStreams(listOf(trimmed), cookies) }
                Triple(unifiedDeferred.await(), newestDeferred.await(), liveDeferred.await())
            }

            if (unifiedResult.isFailure && newestResult.isFailure && liveResult.isFailure) {
                val err = unifiedResult.exceptionOrNull()
                    ?: newestResult.exceptionOrNull()
                    ?: liveResult.exceptionOrNull()
                _resultState.value = SearchResultState.Error(
                    err?.message ?: "Gagal mencari video"
                )
                return@launch
            }

            unifiedResult.getOrNull()?.let { bundle ->
                searchChannels.addAll(bundle.channels)
                rawRelevantVideos.addAll(bundle.videos.distinctBy { it.id.ifBlank { it.url } })
            }
            newestResult.getOrNull()?.let { page ->
                rawNewestVideos.addAll(page.videos.distinctBy { it.id.ifBlank { it.url } })
                newestContinuationToken = page.nextContinuationToken
            }
            liveResult.getOrNull()?.let { lives ->
                rawLiveVideos.addAll(
                    lives.filter { it.id.isNotBlank() && it.isLive && !it.isMix }
                        .distinctBy { it.id }
                )
            }

            publishSearchResults()
        }
    }

    fun deleteHistoryItem(item: String) {
        viewModelScope.launch {
            preferencesRepository.removeSearchQuery(item)
        }
    }

    fun clearAllHistory() {
        viewModelScope.launch {
            preferencesRepository.clearSearchHistory()
        }
    }

    fun loadMore() {
        val currentQ = _query.value.trim()
        if (
            currentQ.isEmpty() ||
            isCurrentlyLoadingMore ||
            _selectedTab.value == SearchFilterTab.CHANNELS ||
            _selectedTab.value == SearchFilterTab.LIVE ||
            _resultState.value !is SearchResultState.Success
        ) return

        isCurrentlyLoadingMore = true
        _isLoadingMore.value = true

        loadMoreJob = viewModelScope.launch {
            try {
                val token = newestContinuationToken
                if (!token.isNullOrBlank()) {
                    val result = syncRepository.fetchNewestSearchVideos(currentQ, continuationToken = token)
                    result.onSuccess { page ->
                        val existingIds = rawNewestVideos.mapTo(hashSetOf()) { it.id }
                        val filtered = page.videos.filter { it.id.isNotEmpty() && existingIds.add(it.id) }
                        newestContinuationToken = page.nextContinuationToken
                        if (filtered.isNotEmpty()) {
                            rawNewestVideos.addAll(filtered)
                            publishSearchResults()
                        }
                    }.onFailure {
                        newestContinuationToken = null
                    }
                } else {
                    searchPageIndex++
                    val suffix = when (searchPageIndex % 4) {
                        1 -> "terbaru"
                        2 -> "hari ini"
                        3 -> "update"
                        else -> "live"
                    }
                    val result = syncRepository.fetchNewestSearchVideos("$currentQ $suffix")
                    result.onSuccess { page ->
                        val existingIds = rawNewestVideos.mapTo(hashSetOf()) { it.id }
                        val filtered = page.videos.filter { it.id.isNotEmpty() && existingIds.add(it.id) }
                        if (filtered.isNotEmpty()) {
                            rawNewestVideos.addAll(filtered)
                            publishSearchResults()
                        }
                    }
                }
            } finally {
                _isLoadingMore.value = false
                isCurrentlyLoadingMore = false
            }
        }
    }

    fun removeVideo(videoId: String) {
        rawNewestVideos.removeAll { it.id == videoId }
        rawRelevantVideos.removeAll { it.id == videoId }
        rawLiveVideos.removeAll { it.id == videoId }
        if (_resultState.value is SearchResultState.Success) {
            publishSearchResults()
        }
    }

    private fun publishSearchResults() {
        val rankedChannels = SearchResultRanker.rankChannels(searchChannels, _query.value)
        val combinedLives = (rawLiveVideos +
            rawNewestVideos.filter { it.isLive && !it.isMix } +
            rawRelevantVideos.filter { it.isLive && !it.isMix })
            .distinctBy { it.id }
            .takeIf { it.isNotEmpty() }
            ?.let { lives ->
                SearchResultRanker.mergeAndRankNewest(
                    newestVideos = lives,
                    relevantVideos = emptyList(),
                    query = _query.value,
                    liveVideos = lives,
                ).filter { it.isLive }
            }
            .orEmpty()

        val allVideosNewest = SearchResultRanker.mergeAndRankNewest(
            newestVideos = rawNewestVideos,
            relevantVideos = rawRelevantVideos,
            query = _query.value,
            liveVideos = combinedLives,
        )

        _resultState.value = SearchResultState.Success(
            channels = rankedChannels,
            videos = allVideosNewest,
            liveVideos = combinedLives,
        )
    }

    fun clearQuery() {
        _query.value = ""
        _suggestions.value = emptyList()
        _resultState.value = SearchResultState.Idle
    }
}
