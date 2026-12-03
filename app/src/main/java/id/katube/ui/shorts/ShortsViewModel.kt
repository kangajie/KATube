package id.katube.ui.shorts

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import id.katube.data.cache.FeedCacheManager
import id.katube.data.extractor.YouTubeRepository
import id.katube.data.model.StreamBundle
import id.katube.data.model.VideoItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Named

sealed interface ShortsUiState {
    object Loading : ShortsUiState
    data class Success(val shorts: List<VideoItem>) : ShortsUiState
    data class Error(val message: String) : ShortsUiState
}

@HiltViewModel
class ShortsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repository: YouTubeRepository,
    private val syncRepository: id.katube.data.sync.YouTubeSyncRepository,
    private val authRepository: id.katube.data.auth.AuthRepository,
    private val preferencesRepository: id.katube.data.preferences.UserPreferencesRepository,
    @Named("streamingClient") val streamingClient: OkHttpClient,
) : ViewModel() {

    private val _uiState = MutableStateFlow<ShortsUiState>(ShortsUiState.Loading)
    val uiState: StateFlow<ShortsUiState> = _uiState.asStateFlow()

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    private val _isLoadingMore = MutableStateFlow(false)
    val isLoadingMore: StateFlow<Boolean> = _isLoadingMore.asStateFlow()

    private val _preferredQuality = MutableStateFlow(0) // 0 = Otomatis (Auto)
    val preferredQuality: StateFlow<Int> = _preferredQuality.asStateFlow()

    val cellularMaxQuality: StateFlow<Int> = preferencesRepository.cellularMaxQuality
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val account: StateFlow<id.katube.data.model.GoogleAccount> = authRepository.account
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), id.katube.data.model.GoogleAccount())

    init {
        viewModelScope.launch {
            preferencesRepository.defaultQuality.collect { q ->
                _preferredQuality.value = q
            }
        }
    }

    fun setPreferredQuality(height: Int) {
        _preferredQuality.value = height
        viewModelScope.launch {
            try {
                preferencesRepository.setDefaultQuality(height)
            } catch (_: Exception) {}
        }
    }

    private val _likedShorts = MutableStateFlow<Set<String>>(emptySet())
    val likedShorts: StateFlow<Set<String>> = _likedShorts.asStateFlow()

    private val _unlikedShorts = MutableStateFlow<Set<String>>(emptySet())
    val unlikedShorts: StateFlow<Set<String>> = _unlikedShorts.asStateFlow()

    private val _dislikedShorts = MutableStateFlow<Set<String>>(emptySet())
    val dislikedShorts: StateFlow<Set<String>> = _dislikedShorts.asStateFlow()

    private val _unDislikedShorts = MutableStateFlow<Set<String>>(emptySet())
    val unDislikedShorts: StateFlow<Set<String>> = _unDislikedShorts.asStateFlow()

    private val _subscribedSet = MutableStateFlow<Set<String>>(emptySet())
    val subscribedSet: StateFlow<Set<String>> = _subscribedSet.asStateFlow()

    private val _unsubscribedSet = MutableStateFlow<Set<String>>(emptySet())
    val unsubscribedSet: StateFlow<Set<String>> = _unsubscribedSet.asStateFlow()

    fun isLiked(videoId: String): Boolean {
        if (_unlikedShorts.value.contains(videoId)) return false
        return _likedShorts.value.contains(videoId) || syncRepository.isLikedLocally(videoId)
    }

    fun isDisliked(videoId: String): Boolean {
        if (_unDislikedShorts.value.contains(videoId)) return false
        return _dislikedShorts.value.contains(videoId) || syncRepository.isDislikedLocally(videoId)
    }

    fun isSubscribed(channelIdOrName: String): Boolean {
        if (_unsubscribedSet.value.contains(channelIdOrName)) return false
        return _subscribedSet.value.contains(channelIdOrName) || syncRepository.isSubscribedLocally(channelIdOrName)
    }

    fun toggleLike(videoId: String, onResult: ((Boolean, String) -> Unit)? = null) {
        val current = isLiked(videoId)
        val target = !current
        if (target) {
            _likedShorts.value = _likedShorts.value + videoId
            _unlikedShorts.value = _unlikedShorts.value - videoId
            _dislikedShorts.value = _dislikedShorts.value - videoId
            _unDislikedShorts.value = _unDislikedShorts.value + videoId
        } else {
            _likedShorts.value = _likedShorts.value - videoId
            _unlikedShorts.value = _unlikedShorts.value + videoId
        }
        viewModelScope.launch {
            if (target) {
                syncRepository.likeVideo(videoId)
                onResult?.invoke(true, "Ditambahkan ke Video yang disukai")
            } else {
                syncRepository.removeLikeOrDislike(videoId)
                onResult?.invoke(true, "Dihapus dari Video yang disukai")
            }
        }
    }

    fun toggleDislike(videoId: String, onResult: ((Boolean, String) -> Unit)? = null) {
        val current = isDisliked(videoId)
        val target = !current
        if (target) {
            _dislikedShorts.value = _dislikedShorts.value + videoId
            _unDislikedShorts.value = _unDislikedShorts.value - videoId
            _likedShorts.value = _likedShorts.value - videoId
            _unlikedShorts.value = _unlikedShorts.value + videoId
        } else {
            _dislikedShorts.value = _dislikedShorts.value - videoId
            _unDislikedShorts.value = _unDislikedShorts.value + videoId
        }
        viewModelScope.launch {
            if (target) {
                syncRepository.dislikeVideo(videoId)
                onResult?.invoke(true, "Shorts tidak disukai")
            } else {
                syncRepository.removeLikeOrDislike(videoId)
                onResult?.invoke(true, "Batal tidak suka")
            }
        }
    }

    fun toggleSubscribe(channelIdOrUrl: String, channelName: String, onResult: ((Boolean, String) -> Unit)? = null) {
        val current = isSubscribed(channelIdOrUrl)
        val target = !current
        if (target) {
            _subscribedSet.value = _subscribedSet.value + channelIdOrUrl + channelName
            _unsubscribedSet.value = _unsubscribedSet.value - channelIdOrUrl - channelName
        } else {
            _subscribedSet.value = _subscribedSet.value - channelIdOrUrl - channelName
            _unsubscribedSet.value = _unsubscribedSet.value + channelIdOrUrl + channelName
        }
        viewModelScope.launch {
            if (target) {
                syncRepository.subscribeChannel(channelIdOrUrl, channelName = channelName)
                onResult?.invoke(true, "Berlangganan $channelName")
            } else {
                syncRepository.unsubscribeChannel(channelIdOrUrl)
                onResult?.invoke(true, "Batal berlangganan $channelName")
            }
        }
    }

    private val _shortsComments = MutableStateFlow<Map<String, List<id.katube.data.model.CommentItem>>>(emptyMap())
    val shortsComments: StateFlow<Map<String, List<id.katube.data.model.CommentItem>>> = _shortsComments.asStateFlow()

    private val _shortsCommentSortModes = MutableStateFlow<Map<String, id.katube.data.model.CommentSortMode>>(emptyMap())
    val shortsCommentSortModes: StateFlow<Map<String, id.katube.data.model.CommentSortMode>> = _shortsCommentSortModes.asStateFlow()

    private val _isLoadingComments = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val isLoadingComments: StateFlow<Map<String, Boolean>> = _isLoadingComments.asStateFlow()

    private val _isLoadingMoreComments = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val isLoadingMoreComments: StateFlow<Map<String, Boolean>> = _isLoadingMoreComments.asStateFlow()

    private val _hasMoreComments = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val hasMoreComments: StateFlow<Map<String, Boolean>> = _hasMoreComments.asStateFlow()

    fun setCommentSortMode(videoId: String, mode: id.katube.data.model.CommentSortMode) {
        val currentMode = _shortsCommentSortModes.value[videoId] ?: id.katube.data.model.CommentSortMode.TOP
        val hasCachedForMode = syncRepository.getCachedComments(videoId, mode) != null
        if (currentMode == mode && (hasCachedForMode || _shortsComments.value.containsKey(videoId))) return
        _shortsCommentSortModes.value = _shortsCommentSortModes.value + (videoId to mode)
        _isLoadingMoreComments.value = _isLoadingMoreComments.value + (videoId to false)
        loadComments(videoId, forceRefresh = false, sortMode = mode)
    }

    fun autoRefreshComments(videoId: String) {
        val mode = _shortsCommentSortModes.value[videoId] ?: id.katube.data.model.CommentSortMode.TOP
        if (_isLoadingComments.value[videoId] == true || _isLoadingMoreComments.value[videoId] == true) return
        if (!syncRepository.shouldAutoRefreshComments(videoId, mode)) return
        loadComments(videoId, forceRefresh = true, sortMode = mode, silentRefresh = true)
    }

    fun loadMoreComments(videoId: String) {
        val mode = _shortsCommentSortModes.value[videoId] ?: id.katube.data.model.CommentSortMode.TOP
        if (
            _isLoadingComments.value[videoId] == true ||
            _isLoadingMoreComments.value[videoId] == true ||
            !syncRepository.hasMoreComments(videoId, mode)
        ) return

        _isLoadingMoreComments.value = _isLoadingMoreComments.value + (videoId to true)
        viewModelScope.launch {
            try {
                syncRepository.fetchMoreComments(videoId, mode).onSuccess { newItems ->
                    if (newItems.isNotEmpty()) {
                        val currentList = _shortsComments.value[videoId].orEmpty()
                        val combined = (currentList + newItems).distinctBy { it.id }
                        _shortsComments.value = _shortsComments.value + (videoId to syncRepository.mergeUserAndRemoteComments(videoId, combined))
                    }
                    _hasMoreComments.value = _hasMoreComments.value + (videoId to syncRepository.hasMoreComments(videoId, mode))
                }
            } finally {
                _isLoadingMoreComments.value = _isLoadingMoreComments.value + (videoId to false)
            }
        }
    }

    fun loadComments(
        videoId: String,
        forceRefresh: Boolean = false,
        sortMode: id.katube.data.model.CommentSortMode = _shortsCommentSortModes.value[videoId] ?: id.katube.data.model.CommentSortMode.TOP,
        silentRefresh: Boolean = false,
        onResult: ((Boolean, String) -> Unit)? = null,
    ) {
        val cached = if (!forceRefresh) syncRepository.getCachedComments(videoId, sortMode) else null
        if (cached != null && !forceRefresh) {
            _shortsComments.value = _shortsComments.value + (videoId to syncRepository.mergeUserAndRemoteComments(videoId, cached))
            _hasMoreComments.value = _hasMoreComments.value + (videoId to syncRepository.hasMoreComments(videoId, sortMode))
            _isLoadingComments.value = _isLoadingComments.value + (videoId to false)
            onResult?.invoke(true, "Komentar dimuat")
            if (syncRepository.shouldAutoRefreshComments(videoId, sortMode)) {
                loadComments(videoId, forceRefresh = true, sortMode = sortMode, silentRefresh = true)
            }
            return
        }

        _isLoadingComments.value = _isLoadingComments.value + (videoId to true)
        viewModelScope.launch {
            val localUserComments = syncRepository.getUserCommentsLocally(videoId)
            val syncResult = syncRepository.fetchComments(videoId, forceRefresh = forceRefresh, sortMode = sortMode)
            val syncList = syncResult.getOrNull().orEmpty()
            if (syncResult.isSuccess && (syncList.isNotEmpty() || sortMode == id.katube.data.model.CommentSortMode.NEWEST)) {
                val previous = _shortsComments.value[videoId].orEmpty()
                val baseList = if (silentRefresh && previous.size > syncList.size) {
                    (syncList + previous).distinctBy { it.id }
                } else {
                    syncList
                }
                val merged = syncRepository.mergeUserAndRemoteComments(videoId, baseList)
                _shortsComments.value = _shortsComments.value + (videoId to merged)
                _hasMoreComments.value = _hasMoreComments.value + (videoId to syncRepository.hasMoreComments(videoId, sortMode))
                syncRepository.cacheComments(videoId, merged, sortMode)
                _isLoadingComments.value = _isLoadingComments.value + (videoId to false)
                onResult?.invoke(true, "Komentar diperbarui")
                return@launch
            }

            repository.getComments(videoId).fold(
                onSuccess = { list ->
                    val previous = _shortsComments.value[videoId].orEmpty()
                    val baseList = if (silentRefresh && previous.size > list.size) {
                        (list + previous).distinctBy { it.id }
                    } else {
                        list
                    }
                    val merged = syncRepository.mergeUserAndRemoteComments(videoId, baseList)
                    _shortsComments.value = _shortsComments.value + (videoId to merged)
                    _hasMoreComments.value = _hasMoreComments.value + (videoId to false)
                    syncRepository.cacheComments(videoId, merged, sortMode)
                    _isLoadingComments.value = _isLoadingComments.value + (videoId to false)
                    onResult?.invoke(true, "Komentar diperbarui")
                },
                onFailure = { err ->
                    if (localUserComments.isNotEmpty() && _shortsComments.value[videoId].isNullOrEmpty()) {
                        _shortsComments.value = _shortsComments.value + (videoId to localUserComments)
                    }
                    _isLoadingComments.value = _isLoadingComments.value + (videoId to false)
                    onResult?.invoke(false, err.message ?: "Gagal memperbarui komentar")
                }
            )
        }
    }

    fun addComment(videoId: String, text: String, onResult: ((Boolean, String) -> Unit)? = null) {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || videoId.isEmpty()) return
        viewModelScope.launch {
            syncRepository.postComment(videoId, trimmed).fold(
                onSuccess = { posted ->
                    val mode = _shortsCommentSortModes.value[videoId] ?: id.katube.data.model.CommentSortMode.TOP
                    val currentList = _shortsComments.value[videoId].orEmpty()
                    val updated = listOf(posted) + currentList.filter { it.id != posted.id }
                    _shortsComments.value = _shortsComments.value + (videoId to updated)
                    syncRepository.cacheComments(videoId, updated, mode)
                    onResult?.invoke(true, "Komentar berhasil dikirim")
                },
                onFailure = { err ->
                    onResult?.invoke(false, err.message ?: "Gagal mengirim komentar ke YouTube")
                }
            )
        }
    }

    fun editComment(videoId: String, commentId: String, newText: String, onResult: ((Boolean, String) -> Unit)? = null) {
        val trimmed = newText.trim()
        if (commentId.isEmpty() || trimmed.isEmpty() || videoId.isEmpty()) return
        viewModelScope.launch {
            syncRepository.editComment(videoId, commentId, trimmed).fold(
                onSuccess = { updatedComment ->
                    val mode = _shortsCommentSortModes.value[videoId] ?: id.katube.data.model.CommentSortMode.TOP
                    val currentList = _shortsComments.value[videoId].orEmpty()
                    val nextList = currentList.map {
                        if (it.id == commentId || it.id == updatedComment.id) updatedComment else it
                    }
                    _shortsComments.value = _shortsComments.value + (videoId to nextList)
                    syncRepository.cacheComments(videoId, nextList, mode)
                    onResult?.invoke(true, "Komentar berhasil diperbarui")
                },
                onFailure = { err ->
                    onResult?.invoke(false, err.message ?: "Gagal mengedit komentar")
                }
            )
        }
    }

    fun deleteComment(videoId: String, commentId: String, onResult: ((Boolean, String) -> Unit)? = null) {
        if (commentId.isEmpty() || videoId.isEmpty()) return
        viewModelScope.launch {
            syncRepository.deleteComment(videoId, commentId).fold(
                onSuccess = {
                    val mode = _shortsCommentSortModes.value[videoId] ?: id.katube.data.model.CommentSortMode.TOP
                    val currentList = _shortsComments.value[videoId].orEmpty()
                    val remaining = currentList.filter { it.id != commentId }
                    _shortsComments.value = _shortsComments.value + (videoId to remaining)
                    syncRepository.cacheComments(videoId, remaining, mode)
                    onResult?.invoke(true, "Komentar dihapus")
                },
                onFailure = { err ->
                    onResult?.invoke(false, err.message ?: "Gagal menghapus komentar")
                }
            )
        }
    }

    val likedCommentIds: StateFlow<Set<String>> = syncRepository.likedCommentIds
    val dislikedCommentIds: StateFlow<Set<String>> = syncRepository.dislikedCommentIds

    fun toggleCommentLike(commentId: String) {
        viewModelScope.launch {
            syncRepository.toggleCommentLike(commentId)
        }
    }

    fun toggleCommentDislike(commentId: String) {
        viewModelScope.launch {
            syncRepository.toggleCommentDislike(commentId)
        }
    }

    private data class CachedShortBundle(
        val bundle: StreamBundle,
        val fetchedAtMs: Long,
    )

    private val allShorts = mutableListOf<VideoItem>()
    private var currentTopicIndex = ((System.currentTimeMillis() / 1000L) % 36L).toInt()
    private var isCurrentlyLoadingMore = false
    private val shortBundleCache = ConcurrentHashMap<String, CachedShortBundle>()
    private var prefetchJob: Job? = null
    private var currentViewingShortId: String? = null

    private val shortsTopics = listOf(
        "#shorts viral hari ini indonesia",
        "Shorts trending indonesia terbaru",
        "Shorts lucu ngakak bikin ketawa",
        "Shorts fakta unik dunia sains",
        "Shorts musik cover lagu terbaru",
        "Shorts gaming mobile legends roblox",
        "Shorts teknologi gadget oprek terbaru",
        "Shorts kuliner jajanan street food",
        "Shorts otomotif motor mobil modifikasi",
        "Shorts hewan lucu kucing menggemaskan",
        "Shorts edukasi pengetahuan cepat",
        "Shorts life hacks trik kreatif",
        "Shorts sepak bola skill gol terbaik",
        "Shorts komedi standup potongan lucu",
        "Shorts eksperimen sains keren",
        "Shorts misteri sejarah singkat",
        "Shorts travel pemandangan alam indah",
        "Shorts tutorial masak praktis cepat",
        "Shorts podcast obrolan menarik",
        "Shorts animasi 3d kreatif",
        "Shorts sulap ilusi menakjubkan",
        "Shorts film review adegan seru",
        "Shorts lagu pop akustik indonesia",
        "Shorts minecraft free fire seru",
        "Shorts kerajinan diy handmade unik",
        "Shorts olahraga aksi ekstrim keren",
        "Shorts berita unik kejadian hari ini",
        "Shorts desain arsitektur unik",
        "Shorts astronomi luar angkasa fakta",
        "Shorts bakat menyanyi suara emas",
        "#shorts comedy entertainment",
        "#shorts amazing nature earth",
        "#shorts tech tips tricks",
        "#shorts food cooking shorts",
        "#shorts guitar piano music cover",
        "#shorts cute animals funny",
    )

    init {
        // Pulihkan HANYA Shorts yang belum ditonton agar tab Shorts tidak mengulang video lama yang sama setiap dibuka
        val seenIds = FeedCacheManager.loadShownShortIds(context)
        val cachedUnseen = FeedCacheManager.loadShorts(context)
            .orEmpty()
            .filter { ShortsFeedCurator.isGenuineShortCandidate(it) && it.id !in seenIds }
            .take(16)
        val hasWarmCache = cachedUnseen.isNotEmpty()
        if (hasWarmCache) {
            allShorts.clear()
            allShorts.addAll(cachedUnseen)
            _uiState.value = ShortsUiState.Success(cachedUnseen)
        }

        viewModelScope.launch {
            if (hasWarmCache) {
                delay(1800)
            }
            loadInitialShortsInternal(isRefresh = false)
        }
    }

    fun markShortViewed(videoId: String) {
        if (videoId.isBlank()) return
        currentViewingShortId = videoId
        FeedCacheManager.recordShownShortIds(context, listOf(videoId))
    }

    fun refresh() {
        viewModelScope.launch {
            refreshSuspend()
        }
    }

    suspend fun refreshSuspend() {
        _isRefreshing.value = true
        try {
            loadInitialShortsInternal(isRefresh = true)
        } finally {
            _isRefreshing.value = false
        }
    }

    private suspend fun fetchDiverseShortBatches(forceRefresh: Boolean): List<List<VideoItem>> = coroutineScope {
        val size = shortsTopics.size
        val stepA = (currentTopicIndex + (1..size - 1).random()) % size
        var stepB = (stepA + 5 + (0 until 7).random()) % size
        if (stepB == stepA) stepB = (stepA + 1) % size
        currentTopicIndex = stepB

        val topicNewest = shortsTopics[stepA]
        val topicVaried = shortsTopics[stepB]

        val newestDeferred = async(Dispatchers.IO) {
            syncRepository.fetchNewestSearchVideos(topicNewest).getOrNull()
                ?.videos
                .orEmpty()
                .filter { ShortsFeedCurator.isGenuineShortCandidate(it) }
        }
        val variedDeferred = async(Dispatchers.IO) {
            repository.search(topicVaried, forceRefresh = forceRefresh).getOrNull()
                .orEmpty()
                .filter { ShortsFeedCurator.isGenuineShortCandidate(it) }
        }
        val extraSeedId = allShorts.lastOrNull()?.id?.takeIf { it.length == 11 }
        val relatedDeferred = async(Dispatchers.IO) {
            if (extraSeedId.isNullOrBlank()) return@async emptyList<VideoItem>()
            syncRepository.fetchWatchNextRelated(extraSeedId).getOrNull()
                ?.relatedVideos
                .orEmpty()
                .filter { ShortsFeedCurator.isGenuineShortCandidate(it) && it.isShortVideo() }
        }

        awaitAll(newestDeferred, variedDeferred, relatedDeferred)
    }

    private fun persistUnseenShortsCache() {
        val seenIds = FeedCacheManager.loadShownShortIds(context)
        val freshToCache = allShorts.filter { it.id !in seenIds }.ifEmpty { allShorts }
        if (freshToCache.isNotEmpty()) {
            FeedCacheManager.saveShorts(context, freshToCache.takeLast(45))
        }
    }

    private suspend fun loadInitialShortsInternal(isRefresh: Boolean = false) {
        if (!isRefresh && allShorts.isEmpty()) {
            _uiState.value = ShortsUiState.Loading
        }
        if (isRefresh && allShorts.isNotEmpty()) {
            FeedCacheManager.recordShownShortIds(context, allShorts.take(15).map { it.id })
        }

        val seenIds = FeedCacheManager.loadShownShortIds(context)
        val batches = fetchDiverseShortBatches(forceRefresh = isRefresh)
        val existingIds = if (isRefresh) emptySet() else allShorts.map { it.id }.toHashSet()
        var curated = ShortsFeedCurator.curateShortsBatch(
            batches = batches,
            existingIds = existingIds,
            seenShortIds = seenIds,
        )

        if (curated.isEmpty()) {
            // Coba 1 ronde topik lagi bila semua kebetulan pernah ditonton
            val secondBatches = fetchDiverseShortBatches(forceRefresh = true)
            curated = ShortsFeedCurator.curateShortsBatch(
                batches = secondBatches,
                existingIds = existingIds,
                seenShortIds = seenIds,
            )
        }

        if (curated.isNotEmpty()) {
            if (isRefresh || allShorts.isEmpty()) {
                allShorts.clear()
                allShorts.addAll(curated)
            } else {
                allShorts.addAll(curated)
            }
            persistUnseenShortsCache()
            _uiState.value = ShortsUiState.Success(allShorts.toList())

            if (allShorts.size < 16) {
                viewModelScope.launch {
                    loadMoreBatch()
                }
            }
        } else if (!isRefresh && allShorts.isEmpty()) {
            _uiState.value = ShortsUiState.Error("Tidak ada video Shorts baru ditemukan")
        }
    }

    /**
     * Memuat video Shorts selanjutnya secara kontinu tanpa batas (Infinite Scroll) saat pengguna menggulir ke bawah.
     */
    fun loadMore() {
        if (isCurrentlyLoadingMore || _uiState.value !is ShortsUiState.Success) return
        viewModelScope.launch {
            loadMoreBatch()
        }
    }

    private suspend fun loadMoreBatch() {
        if (isCurrentlyLoadingMore) return
        isCurrentlyLoadingMore = true
        _isLoadingMore.value = true

        try {
            val seenIds = FeedCacheManager.loadShownShortIds(context)
            val newlyAdded = mutableListOf<VideoItem>()
            var attempts = 0
            val maxAttempts = 3

            while (newlyAdded.size < 14 && attempts < maxAttempts) {
                attempts++
                val existingNow = (allShorts.map { it.id } + newlyAdded.map { it.id }).toHashSet()
                val batches = fetchDiverseShortBatches(forceRefresh = true)
                val curated = ShortsFeedCurator.curateShortsBatch(
                    batches = batches,
                    existingIds = existingNow,
                    seenShortIds = seenIds,
                )
                newlyAdded.addAll(curated)
            }

            if (newlyAdded.isNotEmpty()) {
                allShorts.addAll(newlyAdded)
                persistUnseenShortsCache()
                _uiState.value = ShortsUiState.Success(allShorts.toList())
            }
        } catch (_: Exception) {
            // Abaikan kesalahan jaringan sementara agar pengguna tetap bisa melihat shorts yang ada
        } finally {
            _isLoadingMore.value = false
            isCurrentlyLoadingMore = false
        }
    }

    suspend fun getShortStreamInfo(videoId: String): Result<StreamBundle> {
        val now = System.currentTimeMillis()
        val cachedEntry = shortBundleCache[videoId]
        val isFreshCache = cachedEntry != null && (now - cachedEntry.fetchedAtMs) < 35 * 60 * 1000L
        if (isFreshCache && (!cachedEntry!!.bundle.selectedVideoUrl.isNullOrEmpty() || !cachedEntry.bundle.hlsUrl.isNullOrEmpty())) {
            return Result.success(cachedEntry.bundle)
        } else if (cachedEntry != null) {
            shortBundleCache.remove(videoId)
        }
        val rawPreferred = if (_preferredQuality.value > 0) {
            _preferredQuality.value
        } else {
            try {
                preferencesRepository.defaultQuality.first()
            } catch (_: Exception) {
                0
            }
        }
        val cellularCap = cellularMaxQuality.value
        val targetQuality = if (
            cellularCap > 0 &&
            id.katube.core.util.NetworkUtils.isCellular(context) &&
            (rawPreferred <= 0 || rawPreferred > cellularCap)
        ) {
            cellularCap
        } else {
            rawPreferred
        }
        val res = withContext(Dispatchers.IO) {
            repository.getStreamInfo(videoId, maxHeight = targetQuality)
        }
        res.onSuccess { bundle ->
            if (shortBundleCache.size > 24) {
                val oldestKey = shortBundleCache.entries
                    .filter { it.key != videoId && it.key != currentViewingShortId }
                    .minByOrNull { it.value.fetchedAtMs }
                    ?.key
                if (oldestKey != null) {
                    shortBundleCache.remove(oldestKey)
                }
            }
            shortBundleCache[videoId] = CachedShortBundle(bundle, System.currentTimeMillis())
        }
        return res
    }

    fun invalidateCachedBundle(videoId: String) {
        shortBundleCache.remove(videoId)
    }

    fun invalidateAllStreamCaches() {
        shortBundleCache.clear()
    }

    fun prefetchUpcomingShorts(videoIds: List<String>) {
        val now = System.currentTimeMillis()
        val pending = videoIds
            .map { it.trim() }
            .filter { id ->
                if (id.isEmpty()) return@filter false
                val entry = shortBundleCache[id]
                entry == null || (now - entry.fetchedAtMs) >= 35 * 60 * 1000L
            }
            .distinct()
            .take(2)
        if (pending.isEmpty()) return

        prefetchJob?.cancel()
        prefetchJob = viewModelScope.launch(Dispatchers.IO) {
            for (vid in pending) {
                val entry = shortBundleCache[vid]
                if (entry == null || (System.currentTimeMillis() - entry.fetchedAtMs) >= 35 * 60 * 1000L) {
                    try {
                        getShortStreamInfo(vid)
                    } catch (_: Exception) {}
                }
            }
        }
    }
}

object ShortsFeedCurator {

    fun isGenuineShortCandidate(video: VideoItem): Boolean {
        if (video.id.isBlank() || video.isLive || video.isMix) return false
        if (video.durationSeconds > 95L) return false
        return video.isShortVideo() || video.durationSeconds in 5L..95L
    }

    /**
     * Mengacak silang (interleave) hasil dari berbagai topik secara merata agar feed Shorts bervariasi
     * dan tidak memunculkan klip yang itu-itu saja secara berurutan.
     */
    fun interleaveTopicBatches(batches: List<List<VideoItem>>): List<VideoItem> {
        if (batches.isEmpty()) return emptyList()
        val out = mutableListOf<VideoItem>()
        val seen = HashSet<String>()
        val maxLen = batches.maxOfOrNull { it.size } ?: 0
        for (i in 0 until maxLen) {
            for (batch in batches) {
                val item = batch.getOrNull(i) ?: continue
                if (item.id.isNotBlank() && seen.add(item.id)) {
                    out.add(item)
                }
            }
        }
        return out
    }

    fun curateShortsBatch(
        batches: List<List<VideoItem>>,
        existingIds: Set<String>,
        seenShortIds: Set<String>,
    ): List<VideoItem> {
        val validBatches = batches.map { batch ->
            batch.filter { isGenuineShortCandidate(it) && it.id !in existingIds }
        }
        val unseenBatches = validBatches.map { batch ->
            batch.filter { it.id !in seenShortIds }
        }
        val unseenInterleaved = interleaveTopicBatches(unseenBatches)
        if (unseenInterleaved.isNotEmpty()) {
            return unseenInterleaved
        }
        return interleaveTopicBatches(validBatches)
    }
}
