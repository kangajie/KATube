package id.katube.ui.watch

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.util.UnstableApi
import dagger.hilt.android.lifecycle.HiltViewModel
import id.katube.core.util.NetworkUtils
import id.katube.data.extractor.YouTubeRepository
import id.katube.data.model.CommentItem
import id.katube.data.model.CommentSortMode
import id.katube.data.model.PlaylistItem
import id.katube.data.model.StreamBundle
import id.katube.data.model.VideoItem
import id.katube.data.model.VideoQuality
import id.katube.data.preferences.UserPreferencesRepository
import id.katube.player.PlayerController
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject

sealed interface WatchUiState {
    data class Loading(val previewVideo: VideoItem? = null) : WatchUiState
    data class Success(val bundle: StreamBundle) : WatchUiState
    data class Error(val message: String) : WatchUiState
}

@UnstableApi
@HiltViewModel
class WatchViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val repository: YouTubeRepository,
    val playerController: PlayerController,
    private val preferencesRepository: UserPreferencesRepository,
    private val syncRepository: id.katube.data.sync.YouTubeSyncRepository,
    private val authRepository: id.katube.data.auth.AuthRepository,
) : ViewModel() {

    private var currentVideoId: String = savedStateHandle.get<String>("videoId").orEmpty().ifEmpty {
        playerController.currentStreamBundle.value?.videoId.orEmpty()
    }
    fun getCurrentVideoId(): String = currentVideoId

    private val _uiState = MutableStateFlow<WatchUiState>(
        playerController.currentStreamBundle.value?.takeIf { it.videoId == currentVideoId }?.let {
            WatchUiState.Success(it)
        } ?: WatchUiState.Loading()
    )
    val uiState: StateFlow<WatchUiState> = _uiState.asStateFlow()

    private val _comments = MutableStateFlow<List<CommentItem>>(emptyList())
    val comments: StateFlow<List<CommentItem>> = _comments.asStateFlow()

    private val _isLoadingComments = MutableStateFlow(false)
    val isLoadingComments: StateFlow<Boolean> = _isLoadingComments.asStateFlow()

    private val _isLoadingMoreComments = MutableStateFlow(false)
    val isLoadingMoreComments: StateFlow<Boolean> = _isLoadingMoreComments.asStateFlow()

    private val _hasMoreComments = MutableStateFlow(false)
    val hasMoreComments: StateFlow<Boolean> = _hasMoreComments.asStateFlow()

    private val _commentSortMode = MutableStateFlow(CommentSortMode.TOP)
    val commentSortMode: StateFlow<CommentSortMode> = _commentSortMode.asStateFlow()

    private var commentsMoreJob: Job? = null

    private val _isLiked = MutableStateFlow(false)
    val isLiked: StateFlow<Boolean> = _isLiked.asStateFlow()

    private val _isDisliked = MutableStateFlow(false)
    val isDisliked: StateFlow<Boolean> = _isDisliked.asStateFlow()

    private val _isSubscribed = MutableStateFlow(false)
    val isSubscribed: StateFlow<Boolean> = _isSubscribed.asStateFlow()

    private val _uploaderSubscriberText = MutableStateFlow<String?>(null)
    val uploaderSubscriberText: StateFlow<String?> = _uploaderSubscriberText.asStateFlow()

    private val _channelAvatarUrl = MutableStateFlow<String?>(null)
    val channelAvatarUrl: StateFlow<String?> = _channelAvatarUrl.asStateFlow()

    private val _commentTeaser = MutableStateFlow<Pair<String, String?>?>(null)
    val commentTeaser: StateFlow<Pair<String, String?>?> = _commentTeaser.asStateFlow()

    private val _commentCountText = MutableStateFlow<String?>(null)
    val commentCountText: StateFlow<String?> = _commentCountText.asStateFlow()

    private val _videoViewsText = MutableStateFlow<String?>(null)
    val videoViewsText: StateFlow<String?> = _videoViewsText.asStateFlow()

    private val _videoUploadDateText = MutableStateFlow<String?>(null)
    val videoUploadDateText: StateFlow<String?> = _videoUploadDateText.asStateFlow()

    private val _relatedVideos = MutableStateFlow<List<VideoItem>>(emptyList())
    val relatedVideos: StateFlow<List<VideoItem>> = _relatedVideos.asStateFlow()

    private val _isLoadingMoreRelated = MutableStateFlow(false)
    val isLoadingMoreRelated: StateFlow<Boolean> = _isLoadingMoreRelated.asStateFlow()

    val userPlaylists: StateFlow<List<PlaylistItem>> = syncRepository.userPlaylists

    val account: StateFlow<id.katube.data.model.GoogleAccount> = authRepository.account
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), id.katube.data.model.GoogleAccount())

    val subtitleTextSize: StateFlow<String> = preferencesRepository.subtitleTextSize
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "Normal")

    val subtitleStyleMode: StateFlow<String> = preferencesRepository.subtitleStyleMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "Gelap")

    private var nextRelatedContinuation: String? = null
    private fun checkSubscribedLocally(uploaderUrl: String?, uploaderName: String?): Boolean {
        val url = uploaderUrl.orEmpty()
        val name = uploaderName.orEmpty()
        val channelId = if (url.isNotBlank()) url.substringAfterLast("/") else ""
        return (channelId.isNotEmpty() && syncRepository.isSubscribedLocally(channelId)) ||
               (name.isNotEmpty() && syncRepository.isSubscribedLocally(name)) ||
               (url.isNotEmpty() && syncRepository.isSubscribedLocally(url))
    }
    private var currentChannelId: String = ""
    private var currentUploaderUrl: String = ""
    private var currentUploaderName: String = ""
    private var watchNextJob: Job? = null
    private var activeArtistKeyword: String? = null
    private var autoDiscoveryJob: Job? = null
    private val sessionPlayedVideoIds = mutableSetOf<String>()
    private var currentCommentsToken: String? = null

    private fun applyWatchNextData(data: id.katube.data.sync.YouTubeSyncRepository.WatchNextData, activeBundle: StreamBundle? = null) {
        if (!data.viewCountText.isNullOrBlank()) {
            _videoViewsText.value = data.viewCountText
        }
        if (!data.uploadDateText.isNullOrBlank()) {
            _videoUploadDateText.value = data.uploadDateText
        }
        if (!data.commentCountText.isNullOrBlank()) {
            _commentCountText.value = data.commentCountText
        }
        if (!data.commentTeaserText.isNullOrBlank()) {
            _commentTeaser.value = data.commentTeaserText to data.commentTeaserAvatar
        }
        if (!data.subscriberText.isNullOrBlank()) {
            _uploaderSubscriberText.value = data.subscriberText
        }
        if (!data.channelAvatarUrl.isNullOrBlank()) {
            _channelAvatarUrl.value = data.channelAvatarUrl
        }
        currentCommentsToken = data.commentsContinuationToken
        if (!data.channelId.isNullOrEmpty()) {
            currentChannelId = data.channelId
        }
        val localSub = checkSubscribedLocally(activeBundle?.uploaderUrl ?: currentUploaderUrl, activeBundle?.uploaderName ?: currentUploaderName) ||
            (!data.channelId.isNullOrEmpty() && syncRepository.isSubscribedLocally(data.channelId))
        _isSubscribed.value = (data.isSubscribed == true) || localSub

        val isLocalLiked = syncRepository.isLikedLocally(currentVideoId)
        val isLocalDisliked = syncRepository.isDislikedLocally(currentVideoId)
        if (isLocalLiked || data.likeStatus == "LIKE") {
            _isLiked.value = true
            _isDisliked.value = false
        } else if (isLocalDisliked || data.likeStatus == "DISLIKE") {
            _isLiked.value = false
            _isDisliked.value = true
        }
        val pureRelated = data.relatedVideos.filter { it.isPureSingleVideo() }
        if (pureRelated.isNotEmpty()) {
            _relatedVideos.value = ((activeBundle?.relatedVideos.orEmpty().filter { it.isPureSingleVideo() }) + pureRelated).distinctBy { it.id }
            playerController.updateRelatedVideos(pureRelated)
        }
        nextRelatedContinuation = data.nextContinuation
    }

    val seekDuration: StateFlow<Int> = preferencesRepository.seekDuration
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 10)

    val volumeGesture: StateFlow<Boolean> = preferencesRepository.volumeGesture
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)

    val brightnessGesture: StateFlow<Boolean> = preferencesRepository.brightnessGesture
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)

    val currentPlaylist = playerController.currentPlaylist
    val queue = playerController.queue
    val currentIndex = playerController.currentIndex
    val isShuffleEnabled = playerController.isShuffleEnabled
    val repeatMode = playerController.repeatMode

    fun playQueueIndex(index: Int) {
        val q = playerController.queue.value
        if (index in q.indices) {
            val target = q[index]
            playerController.setCurrentIndex(index)
            loadVideo(target.id, addToHistory = true, previewItem = target)
        }
    }

    fun toggleShuffle() {
        playerController.toggleShuffle()
    }

    fun toggleRepeatMode() {
        playerController.toggleRepeatMode()
    }

    fun setSeekDuration(seconds: Int) {
        viewModelScope.launch {
            preferencesRepository.setSeekDuration(seconds)
        }
    }

    // Cache prefetch video berikutnya agar saat autoplay atau klik Next langsung instan tanpa buffering
    private var prefetchedNextBundle: StreamBundle? = null
    private var prefetchedVideoId: String? = null
    private var loadVideoJob: Job? = null
    private var prefetchJob: Job? = null
    private var deferredSecondaryTasksJob: Job? = null
    private var commentsJob: Job? = null

    private fun StreamBundle.hasPlayableMedia(): Boolean =
        !selectedVideoUrl.isNullOrEmpty() || selectedAudioUrl.isNotEmpty() || !hlsUrl.isNullOrEmpty()

    /**
     * Menunggu hingga ExoPlayer benar-benar siap (STATE_READY), sedang memutar, dan telah melewati 1.5 detik pertama
     * agar 100% bandwidth & CPU awal diprioritaskan penuh ke pemutaran video sebelum memuat komentar/rekomendasi bawah.
     */
    private suspend fun awaitVideoPlayingSmoothly(targetVideoId: String) {
        var waitedMs = 0L
        while (kotlinx.coroutines.currentCoroutineContext()[Job]?.isActive == true && waitedMs < 12_000L) {
            val isRunningSmoothly =
                playerController.currentStreamBundle.value?.videoId == targetVideoId &&
                playerController.playbackState.value == androidx.media3.common.Player.STATE_READY &&
                playerController.isPlaying.value &&
                playerController.currentPositionMs.value >= 1_500L
            if (isRunningSmoothly) break
            delay(250)
            waitedMs += 250
        }
        delay(400)
    }

    fun syncWithActiveVideo(bundle: StreamBundle) {
        if (bundle.videoId.isEmpty() || !bundle.hasPlayableMedia()) return
        val isSameVideo = currentVideoId == bundle.videoId && _uiState.value is WatchUiState.Success
        currentVideoId = bundle.videoId
        // Selalu pasang WatchUiState.Success seketika agar UI (judul, channel, related) bertransisi mulus
        // tanpa merobohkan composable tree ke skeleton lalu merakitnya kembali (mencegah glitch/tersendat visual)
        _uiState.value = WatchUiState.Success(bundle)
        if (!isSameVideo || _relatedVideos.value.isEmpty()) {
            _relatedVideos.value = bundle.relatedVideos
        }
        if (!bundle.uploaderSubscriberText.isNullOrBlank()) {
            _uploaderSubscriberText.value = bundle.uploaderSubscriberText
        }
        if (!bundle.uploaderAvatarUrl.isNullOrBlank()) {
            _channelAvatarUrl.value = bundle.uploaderAvatarUrl
        }
        if (_videoViewsText.value.isNullOrBlank() && bundle.viewCount > 0) {
            _videoViewsText.value = "${bundle.formattedViews} ditonton"
        }
        if (_videoUploadDateText.value.isNullOrBlank() && !bundle.uploadDateText.isNullOrBlank()) {
            _videoUploadDateText.value = bundle.uploadDateText
        }
        currentUploaderUrl = bundle.uploaderUrl.orEmpty()
        currentUploaderName = bundle.uploaderName
        sessionPlayedVideoIds.add(bundle.videoId)

        // Jika video yang sama sudah dimuat lengkap, JANGAN reload komentar atau data sekunder lagi saat perpindahan MiniPlayer <-> WatchScreen!
        if (isSameVideo && _comments.value.isNotEmpty()) {
            return
        }

        _isLiked.value = syncRepository.isLikedLocally(bundle.videoId)
        _isDisliked.value = syncRepository.isDislikedLocally(bundle.videoId)
        _isSubscribed.value = checkSubscribedLocally(bundle.uploaderUrl, bundle.uploaderName)

        val cachedWn = syncRepository.getCachedWatchNext(bundle.videoId)
        val cachedCm = syncRepository.getCachedComments(bundle.videoId)
        if (cachedWn != null) {
            applyWatchNextData(cachedWn, bundle)
        }
        if (!cachedCm.isNullOrEmpty() && _comments.value.isEmpty()) {
            _comments.value = cachedCm
            _isLoadingComments.value = false
        }

        // PRIORITAS MUTLAK PEMUTARAN VIDEO:
        // Tunda muat WatchNext & Komentar sampai video benar-benar sudah berputar mulus > 1.5 detik!
        watchNextJob?.cancel()
        commentsJob?.cancel()
        watchNextJob = viewModelScope.launch {
            awaitVideoPlayingSmoothly(bundle.videoId)
            if (currentVideoId != bundle.videoId) return@launch

            if (cachedWn == null) {
                syncRepository.fetchWatchNextRelated(bundle.videoId).onSuccess { data ->
                    applyWatchNextData(data, bundle)
                }
            }
            if (!cachedCm.isNullOrEmpty()) {
                _comments.value = cachedCm
                _isLoadingComments.value = false
            } else if (_comments.value.isEmpty()) {
                delay(300)
                loadComments()
            }
        }
    }

    init {
        // Segera pulihkan metadata & komentar instan dari cache singleton jika tersedia (0 ms render)
        val initialCachedWatchNext = syncRepository.getCachedWatchNext(currentVideoId)
        val initialCachedComments = syncRepository.getCachedComments(currentVideoId)
        val activeBundle = playerController.currentStreamBundle.value

        if (initialCachedWatchNext != null) {
            applyWatchNextData(initialCachedWatchNext, activeBundle)
        }
        if (!initialCachedComments.isNullOrEmpty()) {
            _comments.value = initialCachedComments
            _isLoadingComments.value = false
        }

        viewModelScope.launch {
            val autoplay = preferencesRepository.autoplayNext.first()
            playerController.isAutoplayEnabled.value = autoplay
        }

        // Amati error muat video dari koordinator tunggal PlayerController
        viewModelScope.launch {
            playerController.playbackLoadError.collect { err ->
                if (err != null && err.first == currentVideoId) {
                    _uiState.value = WatchUiState.Error(err.second)
                }
            }
        }

        // Amati perubahan lagu yang diputar oleh PlayerController (termasuk dari autoplay background/lock screen)
        viewModelScope.launch {
            playerController.currentStreamBundle.collect { bundle ->
                if (bundle != null && bundle.videoId.isNotEmpty()) {
                    if (bundle.hasPlayableMedia()) {
                        if (bundle.videoId != currentVideoId || _uiState.value !is WatchUiState.Success) {
                            syncWithActiveVideo(bundle)
                        } else {
                            val currentSuccess = _uiState.value as? WatchUiState.Success
                            if (currentSuccess == null || currentSuccess.bundle.selectedHeight != bundle.selectedHeight) {
                                _uiState.value = WatchUiState.Success(bundle)
                            }
                        }
                    } else if (bundle.videoId == currentVideoId) {
                        val preview = playerController.pendingPreviewItem?.takeIf { it.id == bundle.videoId }
                        if (_uiState.value !is WatchUiState.Loading) {
                            _uiState.value = WatchUiState.Loading(preview)
                        }
                    }
                }
            }
        }

        if (activeBundle != null && activeBundle.videoId == currentVideoId && activeBundle.hasPlayableMedia()) {
            // Video ini sedang aktif diputar! Tampilkan UI langsung dan pulihkan status Like, Dislike, Subscribe & Avatar
            syncWithActiveVideo(activeBundle)
        } else if (currentVideoId.isNotBlank()) {
            loadVideo(currentVideoId, addToHistory = true, previewItem = playerController.pendingPreviewItem?.takeIf { it.id == currentVideoId })
        }
    }

    private suspend fun getEffectiveMaxHeight(): Int {
        val defaultMaxHeight = preferencesRepository.defaultQuality.first()
        val cellularMaxHeight = preferencesRepository.cellularMaxQuality.first()
        val isCellular = NetworkUtils.isCellular(playerController.context)
        return if (isCellular && cellularMaxHeight > 0) {
            if (defaultMaxHeight <= 0 || defaultMaxHeight > cellularMaxHeight) cellularMaxHeight else defaultMaxHeight
        } else {
            defaultMaxHeight
        }
    }

    fun loadVideo(id: String = currentVideoId, addToHistory: Boolean = true, previewItem: VideoItem? = null) {
        if (id.isBlank()) return
        val activeBundle = playerController.currentStreamBundle.value
        if (activeBundle != null && activeBundle.videoId == id && activeBundle.hasPlayableMedia()) {
            syncWithActiveVideo(activeBundle)
            if (playerController.isPlaying.value != true &&
                playerController.playbackState.value != androidx.media3.common.Player.STATE_BUFFERING
            ) {
                playerController.play()
            }
            return
        }

        // Batalkan semua pekerjaan data sekunder video sebelumnya agar bandwidth & CPU 100% difokuskan ke pemutaran baru
        loadVideoJob?.cancel()
        deferredSecondaryTasksJob?.cancel()
        watchNextJob?.cancel()
        commentsJob?.cancel()
        autoDiscoveryJob?.cancel()
        prefetchJob?.cancel()

        if (addToHistory && currentVideoId.isNotEmpty() && currentVideoId != id) {
            playerController.recordHistory(currentVideoId)
        }
        currentVideoId = id

        val qIdx = playerController.queue.value.indexOfFirst { it.id == id }
        if (qIdx >= 0) {
            playerController.setCurrentIndex(qIdx)
        }

        val effectivePreview = previewItem ?: playerController.pendingPreviewItem?.takeIf { it.id == id }
        commentsJob?.cancel()
        commentsMoreJob?.cancel()
        _isLoadingComments.value = false
        _isLoadingMoreComments.value = false
        _hasMoreComments.value = false
        _commentSortMode.value = CommentSortMode.TOP
        _comments.value = emptyList()
        _isLiked.value = syncRepository.isLikedLocally(id)
        _isDisliked.value = syncRepository.isDislikedLocally(id)
        val candidateSub = effectivePreview?.uploaderUrl ?: effectivePreview?.uploaderName
        _isSubscribed.value = if (!candidateSub.isNullOrBlank()) syncRepository.isSubscribedLocally(candidateSub) else false
        _uploaderSubscriberText.value = null
        _channelAvatarUrl.value = null
        _commentTeaser.value = null
        _commentCountText.value = null
        _videoViewsText.value = effectivePreview?.formattedViews?.takeIf { it.isNotEmpty() }?.let { "$it ditonton" }
        _videoUploadDateText.value = effectivePreview?.uploadDateText
        _relatedVideos.value = emptyList()
        nextRelatedContinuation = null
        currentChannelId = ""

        // Tampilkan state Loading ringan sebelum video berjalan (tidak ada WatchContent / gambar lain yang dimuat dulu)
        _uiState.value = WatchUiState.Loading(effectivePreview)
        playerController.clearPlaybackLoadError()

        // Delegasikan 100% ke koordinator tunggal PlayerController (mencegah double extraction & double playVideo!)
        playerController.prepareForNewVideo(id, previewItem = effectivePreview, addToHistory = addToHistory)
    }

    fun playNextVideo() {
        if (playerController.repeatMode.value == id.katube.player.RepeatMode.ONE) {
            playerController.seekTo(0L)
            playerController.play()
            return
        }

        // 1. Cek antrean playlist aktif terlebih dahulu
        val q = playerController.queue.value
        val nextIndex = playerController.currentIndex.value + 1
        if (q.isNotEmpty() && nextIndex in q.indices) {
            playerController.setCurrentIndex(nextIndex)
            loadVideo(q[nextIndex].id, addToHistory = true, previewItem = q[nextIndex])
            return
        }

        // 2. Jika ada bundle yang sudah diprefetch, putar seketika (0 ms)
        val prefetched = prefetchedNextBundle
        if (prefetched != null) {
            loadVideo(prefetched.videoId, addToHistory = true)
            return
        }

        // 3. Pilih kandidat terbaik untuk putar otomatis
        val nextCandidate = pickBestNextAutoplayCandidate()
        if (nextCandidate != null && isValidVideoId(nextCandidate.id)) {
            loadVideo(nextCandidate.id, addToHistory = true, previewItem = nextCandidate)
            return
        }

        playerController.playNextInQueue()
    }

    /**
     * Memilih kandidat video berikutnya untuk putar otomatis yang paling relevan:
     * 1. Mengutamakan lagu dari artis yang sama (misal Dini Kurnia)
     * 2. Mengutamakan rilis/unggah terbaru
     * 3. Mencegah pemutaran ulang lagu yang sudah diputar di sesi ini
     */
    private fun pickBestNextAutoplayCandidate(): VideoItem? {
        val currentSuccess = _uiState.value as? WatchUiState.Success
        val allCandidates = (_relatedVideos.value + (currentSuccess?.bundle?.relatedVideos.orEmpty()) + (playerController.currentStreamBundle.value?.relatedVideos.orEmpty()))
            .filter { it.isPureSingleVideo() && it.id != currentVideoId }
            .distinctBy { it.id }

        if (allCandidates.isEmpty()) return null

        val playedHistory = playerController.playbackHistory.toSet() + sessionPlayedVideoIds
        // Mengikuti rekomendasi murni nomor 1 dari YouTube InnerTube yang belum diputar di sesi ini
        return allCandidates.firstOrNull { !playedHistory.contains(it.id) }
            ?: allCandidates.firstOrNull()
    }

    private fun calculateFreshnessScore(uploadDateText: String?): Int {
        if (uploadDateText.isNullOrBlank()) return 50
        val text = uploadDateText.lowercase()
        return when {
            text.contains("detik") || text.contains("second") ||
            text.contains("menit") || text.contains("minute") ||
            text.contains("jam") || text.contains("hour") -> 1000
            text.contains("hari") || text.contains("day") -> {
                val num = text.filter { it.isDigit() }.toIntOrNull() ?: 1
                (900 - (num * 10)).coerceAtLeast(600)
            }
            text.contains("minggu") || text.contains("week") -> {
                val num = text.filter { it.isDigit() }.toIntOrNull() ?: 1
                (550 - (num * 20)).coerceAtLeast(400)
            }
            text.contains("bulan") || text.contains("month") -> {
                val num = text.filter { it.isDigit() }.toIntOrNull() ?: 1
                (350 - (num * 15)).coerceAtLeast(100)
            }
            text.contains("tahun") || text.contains("year") -> {
                val num = text.filter { it.isDigit() }.toIntOrNull() ?: 1
                (80 - (num * 10)).coerceAtLeast(0)
            }
            else -> 50
        }
    }

    /**
     * Mengekstrak nama artis/penyanyi dari judul lagu atau nama uploader.
     */
    private fun extractArtistKeyword(title: String, uploader: String): String? {
        val cleanTitle = title
            .replace(Regex("""(?i)\[.*?\]|\(.*?\)|【.*?】"""), "")
            .replace(Regex("""(?i)\b(official|music|video|lirik|lyric|audio|clip|klip|mv|live|karaoke|full album|hq|hd|4k)\b"""), "")
            .trim()

        val parts = cleanTitle.split(Regex("""\s*[-–|:]\s*""")).map { it.trim() }.filter { it.isNotEmpty() }
        var artist: String? = null

        val labelKeywords = listOf(
            "aneka safari", "perdana record", "fortuna", "mega record", "khatulistiwa",
            "pelita utama", "sumber kencana", "global musik", "chgb record", "aglis",
            "teta record", "samudra record", "bw record", "dasa studio", "sakura", "music", "records"
        )

        if (parts.size >= 2) {
            val p0 = parts[0]
            val isP0Label = labelKeywords.any { p0.contains(it, ignoreCase = true) }
            artist = if (isP0Label && parts.size >= 3) {
                parts[1]
            } else if (isP0Label) {
                parts[1]
            } else {
                p0
            }
        } else if (uploader.isNotBlank()) {
            val cleanUploader = uploader
                .replace(Regex("""(?i)\b(official|music|channel|records?|record|entertainment|studio|media|production|tv|topic)\b"""), "")
                .trim()
            if (cleanUploader.length >= 3) {
                artist = cleanUploader
            }
        }

        if (artist != null) {
            artist = artist.split(Regex("""(?i)\s+(?:ft\.?|feat\.?|x|with)\s+"""))[0].trim()
            if (artist.length >= 3 && !artist.equals("lagu", ignoreCase = true)) {
                return artist
            }
        }
        return null
    }

    private fun isValidVideoId(id: String?): Boolean {
        if (id.isNullOrBlank()) return false
        return id.length == 11 && !id.startsWith("RD") && !id.startsWith("PL") && !id.startsWith("VL") && !id.startsWith("UC")
    }

    fun playRelatedVideo(nextId: String) {
        val preview = _relatedVideos.value.find { it.id == nextId }
        val qIdx = playerController.queue.value.indexOfFirst { it.id == nextId }
        if (qIdx >= 0) {
            playerController.setCurrentIndex(qIdx)
        }
        loadVideo(nextId, addToHistory = true, previewItem = preview)
    }

    fun playInBackground(videoId: String) {
        playerController.playInBackground(videoId)
    }

    fun removeVideoFromPlaylist(video: VideoItem, onComplete: ((Boolean) -> Unit)? = null) {
        val playlist = currentPlaylist.value ?: return
        val wasCurrentPlaying = playerController.queue.value.getOrNull(playerController.currentIndex.value)?.id == video.id

        // 1. Hapus dari queue pemutar seketika
        playerController.removeVideoFromQueue(video.id)

        // 2. Jika video yang dihapus adalah video yang sedang diputar, putar video berikutnya di indeks saat ini
        if (wasCurrentPlaying) {
            val q = playerController.queue.value
            val curIdx = playerController.currentIndex.value
            if (q.isNotEmpty() && curIdx in q.indices) {
                loadVideo(q[curIdx].id, addToHistory = true, previewItem = q[curIdx])
            }
        }

        // 3. Kirim penghapusan ke server YouTube via Innertube
        viewModelScope.launch {
            val res = syncRepository.removeVideoFromPlaylist(playlist.id, video.id)
            onComplete?.invoke(res.isSuccess)
        }
    }

    fun playPreviousVideo() {
        if (playerController.repeatMode.value == id.katube.player.RepeatMode.ONE) {
            playerController.seekTo(0L)
            playerController.play()
            return
        }

        // Standar YouTube: jika video sudah berjalan lebih dari 3 detik, putar ulang dari awal (0 ms latency)
        val currentPos = playerController.currentPositionMs.value
        if (currentPos > 3000L) {
            playerController.seekTo(0L)
            playerController.play()
            return
        }

        // Jika di awal (< 3 detik), putar video sebelumnya dari riwayat
        val prevId = playerController.popPreviousVideoId()
        if (prevId != null) {
            val preview = _relatedVideos.value.find { it.id == prevId }
            loadVideo(prevId, addToHistory = false, previewItem = preview)
            return
        }

        // Jika ada antrean playlist aktif, mundur ke video sebelumnya di playlist
        val q = playerController.queue.value
        val prevIndex = playerController.currentIndex.value - 1
        if (q.isNotEmpty() && prevIndex in q.indices) {
            playerController.setCurrentIndex(prevIndex)
            loadVideo(q[prevIndex].id, addToHistory = false, previewItem = q[prevIndex])
            return
        }

        // Fallback: putar ulang dari detik ke-0
        playerController.seekTo(0L)
        playerController.play()
    }

    fun setCommentSortMode(mode: CommentSortMode) {
        if (_commentSortMode.value == mode && _comments.value.isNotEmpty()) return
        commentsMoreJob?.cancel()
        _isLoadingMoreComments.value = false
        _commentSortMode.value = mode
        loadComments(sortMode = mode)
    }

    fun autoRefreshComments() {
        val videoId = currentVideoId
        val sortMode = _commentSortMode.value
        if (videoId.isEmpty() || _isLoadingComments.value || _isLoadingMoreComments.value) return
        if (!syncRepository.shouldAutoRefreshComments(videoId, sortMode)) return
        loadComments(forceRefresh = true, sortMode = sortMode, silentRefresh = true)
    }

    fun loadMoreComments() {
        val videoId = currentVideoId
        val sortMode = _commentSortMode.value
        if (
            videoId.isEmpty() ||
            _isLoadingComments.value ||
            _isLoadingMoreComments.value ||
            !syncRepository.hasMoreComments(videoId, sortMode)
        ) return

        commentsMoreJob?.cancel()
        commentsMoreJob = viewModelScope.launch {
            _isLoadingMoreComments.value = true
            try {
                syncRepository.fetchMoreComments(videoId, sortMode).onSuccess { newItems ->
                    if (currentVideoId == videoId && _commentSortMode.value == sortMode) {
                        if (newItems.isNotEmpty()) {
                            val combined = (_comments.value + newItems).distinctBy { it.id }
                            _comments.value = syncRepository.mergeUserAndRemoteComments(videoId, combined)
                        }
                        _hasMoreComments.value = syncRepository.hasMoreComments(videoId, sortMode)
                    }
                }
            } finally {
                _isLoadingMoreComments.value = false
            }
        }
    }

    fun loadComments(
        forcedToken: String? = null,
        forceRefresh: Boolean = false,
        sortMode: CommentSortMode = _commentSortMode.value,
        silentRefresh: Boolean = false,
        onResult: ((Boolean, String) -> Unit)? = null,
    ) {
        if (currentVideoId.isEmpty()) return
        val videoId = currentVideoId
        val tokenToUse = forcedToken ?: currentCommentsToken
        val localUserComments = syncRepository.getUserCommentsLocally(videoId)
        val cached = if (!forceRefresh) syncRepository.getCachedComments(videoId, sortMode) else null
        if (cached != null && forcedToken == null && !forceRefresh) {
            _comments.value = syncRepository.mergeUserAndRemoteComments(videoId, cached)
            _hasMoreComments.value = syncRepository.hasMoreComments(videoId, sortMode)
            _isLoadingComments.value = false
            // Auto-refresh otomatis di latar belakang bila komentar sudah pernah dimuat
            if (syncRepository.shouldAutoRefreshComments(videoId, sortMode)) {
                loadComments(forceRefresh = true, sortMode = sortMode, silentRefresh = true)
            }
            return
        } else if (localUserComments.isNotEmpty() && _comments.value.isEmpty()) {
            _comments.value = localUserComments
        }
        commentsJob?.cancel()
        commentsJob = viewModelScope.launch {
            _isLoadingComments.value = true
            // 1. Coba ambil dari syncRepository.fetchComments (InnerTube resmi sesuai mode sortir Teratas/Terbaru)
            val syncResult = syncRepository.fetchComments(
                videoId = videoId,
                continuationToken = tokenToUse,
                forceRefresh = forceRefresh,
                sortMode = sortMode,
            )
            val fetchedList = syncResult.getOrNull().orEmpty()
            if (syncResult.isSuccess && (fetchedList.isNotEmpty() || sortMode == CommentSortMode.NEWEST)) {
                val previous = _comments.value
                val baseList = if (silentRefresh && previous.size > fetchedList.size) {
                    (fetchedList + previous).distinctBy { it.id }
                } else {
                    fetchedList
                }
                val merged = syncRepository.mergeUserAndRemoteComments(videoId, baseList)
                if (currentVideoId == videoId && _commentSortMode.value == sortMode) {
                    _comments.value = merged
                    _hasMoreComments.value = syncRepository.hasMoreComments(videoId, sortMode)
                }
                syncRepository.cacheComments(videoId, merged, sortMode)
                _isLoadingComments.value = false
                onResult?.invoke(true, "Komentar diperbarui")
            } else {
                // 2. Fallback ke repository.getComments (NewPipe)
                repository.getComments(videoId).fold(
                    onSuccess = { list ->
                        val previous = _comments.value
                        val baseList = if (silentRefresh && previous.size > list.size) {
                            (list + previous).distinctBy { it.id }
                        } else {
                            list
                        }
                        val merged = syncRepository.mergeUserAndRemoteComments(videoId, baseList)
                        if (currentVideoId == videoId && _commentSortMode.value == sortMode) {
                            _comments.value = merged
                            _hasMoreComments.value = false
                        }
                        syncRepository.cacheComments(videoId, merged, sortMode)
                        _isLoadingComments.value = false
                        onResult?.invoke(true, "Komentar diperbarui")
                    },
                    onFailure = { err ->
                        _isLoadingComments.value = false
                        onResult?.invoke(false, err.message ?: "Gagal memperbarui komentar")
                    }
                )
            }
        }
    }

    fun addComment(text: String, onResult: ((Boolean, String) -> Unit)? = null) {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || currentVideoId.isEmpty()) return
        val videoId = currentVideoId
        viewModelScope.launch {
            syncRepository.postComment(videoId, trimmed).fold(
                onSuccess = { posted ->
                    if (currentVideoId == videoId) {
                        val updated = listOf(posted) + _comments.value.filter { it.id != posted.id }
                        _comments.value = updated
                        _commentTeaser.value = posted.text to posted.authorAvatarUrl
                        syncRepository.cacheComments(videoId, updated, _commentSortMode.value)
                    } else {
                        val mode = _commentSortMode.value
                        val cached = syncRepository.getCachedComments(videoId, mode).orEmpty()
                        syncRepository.cacheComments(videoId, listOf(posted) + cached.filter { it.id != posted.id }, mode)
                    }
                    onResult?.invoke(true, "Komentar berhasil dikirim")
                },
                onFailure = { err ->
                    onResult?.invoke(false, err.message ?: "Gagal mengirim komentar ke YouTube")
                }
            )
        }
    }

    fun editComment(commentId: String, newText: String, onResult: ((Boolean, String) -> Unit)? = null) {
        val trimmed = newText.trim()
        if (commentId.isEmpty() || trimmed.isEmpty() || currentVideoId.isEmpty()) return
        val videoId = currentVideoId
        viewModelScope.launch {
            syncRepository.editComment(videoId, commentId, trimmed).fold(
                onSuccess = { updatedComment ->
                    if (currentVideoId == videoId) {
                        val nextList = _comments.value.map {
                            if (it.id == commentId || it.id == updatedComment.id) updatedComment else it
                        }
                        _comments.value = nextList
                        if (nextList.firstOrNull()?.id == updatedComment.id) {
                            _commentTeaser.value = updatedComment.text to updatedComment.authorAvatarUrl
                        }
                        syncRepository.cacheComments(videoId, nextList, _commentSortMode.value)
                    }
                    onResult?.invoke(true, "Komentar berhasil diperbarui")
                },
                onFailure = { err ->
                    onResult?.invoke(false, err.message ?: "Gagal mengedit komentar")
                }
            )
        }
    }

    fun deleteComment(commentId: String, onResult: ((Boolean, String) -> Unit)? = null) {
        if (commentId.isEmpty() || currentVideoId.isEmpty()) return
        val videoId = currentVideoId
        viewModelScope.launch {
            syncRepository.deleteComment(videoId, commentId).fold(
                onSuccess = {
                    if (currentVideoId == videoId) {
                        val remaining = _comments.value.filter { it.id != commentId }
                        _comments.value = remaining
                        _commentTeaser.value = remaining.firstOrNull()?.let { it.text to it.authorAvatarUrl }
                        syncRepository.cacheComments(videoId, remaining, _commentSortMode.value)
                    }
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

    fun toggleAutoplay() {
        val next = !playerController.isAutoplayEnabled.value
        playerController.isAutoplayEnabled.value = next
        viewModelScope.launch {
            preferencesRepository.setAutoplayNext(next)
        }
    }

    fun selectQuality(quality: VideoQuality) {
        playerController.selectQuality(quality)
        val current = (_uiState.value as? WatchUiState.Success)?.bundle ?: return
        val updated = playerController.currentStreamBundle.value ?: current
        _uiState.value = WatchUiState.Success(updated)
    }

    fun toggleAudioOnly() {
        val current = playerController.isAudioOnly.value
        playerController.setAudioOnly(!current)
    }

    fun loadMoreRelatedVideos() {
        val token = nextRelatedContinuation ?: return
        if (_isLoadingMoreRelated.value) return
        _isLoadingMoreRelated.value = true
        viewModelScope.launch {
            val result = syncRepository.fetchWatchNextRelated(currentVideoId, token)
            result.onSuccess { data ->
                nextRelatedContinuation = data.nextContinuation
                if (data.relatedVideos.isNotEmpty()) {
                    _relatedVideos.value = (_relatedVideos.value + data.relatedVideos).distinctBy { it.id }
                    playerController.updateRelatedVideos(data.relatedVideos)
                }
            }
            _isLoadingMoreRelated.value = false
        }
    }

    fun toggleLike(onResult: ((Boolean, String) -> Unit)? = null) {
        val videoId = currentVideoId
        if (videoId.isEmpty()) return
        val current = _isLiked.value
        val target = !current
        _isLiked.value = target
        if (target) _isDisliked.value = false
        syncRepository.updateCachedLikeStatus(videoId, if (target) "LIKE" else "INDIFFERENT")

        viewModelScope.launch {
            val res = if (target) {
                syncRepository.likeVideo(videoId)
            } else {
                syncRepository.removeLikeOrDislike(videoId)
            }
            res.fold(
                onSuccess = {
                    onResult?.invoke(true, if (target) "Ditambahkan ke Video yang disukai" else "Dihapus dari Video yang disukai")
                },
                onFailure = { err ->
                    _isLiked.value = current
                    syncRepository.updateCachedLikeStatus(videoId, if (current) "LIKE" else "INDIFFERENT")
                    onResult?.invoke(false, err.message ?: "Gagal memperbarui status suka")
                }
            )
        }
    }

    fun toggleDislike(onResult: ((Boolean, String) -> Unit)? = null) {
        val videoId = currentVideoId
        if (videoId.isEmpty()) return
        val current = _isDisliked.value
        val target = !current
        _isDisliked.value = target
        if (target) _isLiked.value = false
        syncRepository.updateCachedLikeStatus(videoId, if (target) "DISLIKE" else "INDIFFERENT")

        viewModelScope.launch {
            val res = if (target) {
                syncRepository.dislikeVideo(videoId)
            } else {
                syncRepository.removeLikeOrDislike(videoId)
            }
            res.fold(
                onSuccess = {
                    onResult?.invoke(true, if (target) "Video tidak disukai" else "Batal tidak suka")
                },
                onFailure = { err ->
                    _isDisliked.value = current
                    syncRepository.updateCachedLikeStatus(videoId, if (current) "DISLIKE" else "INDIFFERENT")
                    onResult?.invoke(false, err.message ?: "Gagal memperbarui status tidak suka")
                }
            )
        }
    }

    fun toggleSubscribe(onResult: ((Boolean, String) -> Unit)? = null) {
        val targetChannel = currentChannelId.ifEmpty { currentUploaderUrl.ifEmpty { currentUploaderName } }
        if (targetChannel.isEmpty()) return
        val current = _isSubscribed.value
        val target = !current
        _isSubscribed.value = target
        syncRepository.updateCachedSubscribeStatus(currentVideoId, target)

        viewModelScope.launch {
            val res = if (target) {
                syncRepository.subscribeChannel(
                    channelIdOrUrl = targetChannel,
                    channelName = currentUploaderName,
                    channelAvatar = _channelAvatarUrl.value
                )
            } else {
                syncRepository.unsubscribeChannel(targetChannel)
            }
            res.fold(
                onSuccess = {
                    val name = currentUploaderName.ifEmpty { "channel" }
                    val msg = if (target) "Berlangganan $name" else "Batal berlangganan $name"
                    onResult?.invoke(true, msg)
                },
                onFailure = { err ->
                    _isSubscribed.value = current
                    syncRepository.updateCachedSubscribeStatus(currentVideoId, current)
                    onResult?.invoke(false, err.message ?: "Gagal mengubah status langganan")
                }
            )
        }
    }

    fun addVideoToPlaylist(playlistId: String, playlistName: String, targetVideoId: String? = null, onResult: ((Boolean, String) -> Unit)? = null) {
        val videoId = targetVideoId ?: currentVideoId
        if (videoId.isEmpty()) return
        viewModelScope.launch {
            val res = syncRepository.addVideoToPlaylist(playlistId, videoId)
            res.fold(
                onSuccess = {
                    onResult?.invoke(true, "Ditambahkan ke $playlistName")
                },
                onFailure = { err ->
                    onResult?.invoke(false, err.message ?: "Gagal menambahkan ke playlist")
                }
            )
        }
    }

    fun removeRelatedVideo(videoId: String) {
        _relatedVideos.value = _relatedVideos.value.filter { it.id != videoId }
    }

    fun setPlaybackSpeed(speed: Float) {
        playerController.setPlaybackSpeed(speed)
    }

    fun setSubtitleTextSize(size: String) {
        viewModelScope.launch {
            preferencesRepository.setSubtitleTextSize(size)
        }
    }

    fun setSubtitleStyleMode(style: String) {
        viewModelScope.launch {
            preferencesRepository.setSubtitleStyleMode(style)
        }
    }

    override fun onCleared() {
        super.onCleared()
        autoDiscoveryJob?.cancel()
        prefetchJob?.cancel()
        watchNextJob?.cancel()
        val pos = playerController.currentPositionMs.value
        val dur = playerController.durationMs.value
        if (currentVideoId.isNotEmpty() && pos > 1000L) {
            syncRepository.reportPlaybackProgress(currentVideoId, pos, dur, isPausedOrEnded = true)
        }
    }
}
