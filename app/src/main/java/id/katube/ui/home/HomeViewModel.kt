package id.katube.ui.home

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import id.katube.data.auth.AuthRepository
import id.katube.data.cache.FeedCacheManager
import id.katube.data.extractor.YouTubeRepository
import id.katube.data.local.history.WatchHistoryDao
import id.katube.data.model.VideoItem
import id.katube.data.sync.YouTubeSyncRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import javax.inject.Inject

sealed interface HomeUiState {
    object Loading : HomeUiState
    data class Success(val videos: List<VideoItem>) : HomeUiState
    data class Error(val message: String) : HomeUiState
}

@HiltViewModel
class HomeViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repository: YouTubeRepository,
    private val authRepository: AuthRepository,
    private val syncRepository: YouTubeSyncRepository,
    private val watchHistoryDao: WatchHistoryDao,
) : ViewModel() {

    val categories = listOf(
        "Semua",
        "Live/Siaran Langsung",
        "Musik",
        "Gaming",
        "Berita",
        "Podcasts",
        "Edukasi",
        "Teknologi",
        "Hiburan",
    )

    private val _selectedCategory = MutableStateFlow("Semua")
    val selectedCategory: StateFlow<String> = _selectedCategory.asStateFlow()

    private val _uiState = MutableStateFlow<HomeUiState>(HomeUiState.Loading)
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    private val _isLoadingMore = MutableStateFlow(false)
    val isLoadingMore: StateFlow<Boolean> = _isLoadingMore.asStateFlow()

    companion object {
        private const val HOME_MAX_AGE_DAYS = 14

        private val FRESH_DISCOVERY_TOPICS = listOf(
            "video terbaru hari ini indonesia",
            "lagu single pop indonesia terbaru official",
            "berita terkini hari ini indonesia",
            "review gadget teknologi AI terbaru",
            "podcast obrolan indonesia terbaru hari ini",
            "gaming mobile legends roblox indonesia terbaru",
            "musik koplo dangdut single rilis terbaru",
            "tutorial oprek android elektronik terbaru",
            "vlog kuliner travel indonesia terbaru",
            "highlight sepak bola timnas terbaru hari ini",
            "film dokumenter edukasi sains terbaru",
            "komedi hiburan viral terbaru indonesia",
            "otomotif review motor mobil terbaru indonesia",
            "lagu akustik indie indonesia single baru",
        )
    }

    private val allVideos = mutableListOf<VideoItem>()
    private val categoryCache = mutableMapOf<String, List<VideoItem>>()
    private var currentPageIndex = 0
    private var isCurrentlyLoadingMore = false
    private var homeContinuationToken: String? = null
    private var refreshRotationIndex = ((System.currentTimeMillis() / 1000L) % 97L).toInt()

    private val homeLoadMutex = Mutex()
    private var lastAccountSignature: String? = null
    private val sessionLoadedCategories = mutableSetOf<String>()

    init {
        // Pulihkan feed beranda tersimpan 0 ms sambil langsung menyingkirkan video lama & channel subscribe
        val cached = FeedCacheManager.loadHomeFeed(context, "Semua")
        if (!cached.isNullOrEmpty()) {
            val excludedKeys = loadExcludedChannelKeys()
            val sanitized = HomeRecommendationEngine.sanitizeHomeVideos(
                videos = cached,
                category = "Semua",
                maxMixCards = 1,
                maxLiveCards = 2,
                excludedChannelKeys = excludedKeys,
                maxAgeDays = HOME_MAX_AGE_DAYS,
            )
            if (sanitized.isNotEmpty()) {
                allVideos.clear()
                allVideos.addAll(sanitized)
                categoryCache["Semua"] = sanitized
                _uiState.value = HomeUiState.Success(sanitized)
            }
        }

        viewModelScope.launch {
            authRepository.account.collect { account ->
                val signature = "${account.isLoggedIn}:${account.email}:${account.cookies.isNotBlank()}"
                val accountChanged = lastAccountSignature != null && lastAccountSignature != signature
                lastAccountSignature = signature
                loadCategoryInternal(
                    category = _selectedCategory.value,
                    isRefresh = accountChanged,
                    silent = accountChanged && allVideos.isNotEmpty(),
                )
            }
        }

        // Jika daftar langganan baru selesai disinkronkan di latar belakang, segera saring ulang video beranda yang terlanjur tampil
        viewModelScope.launch {
            syncRepository.subscribedChannels.collect { subs ->
                if (subs.isNotEmpty() && allVideos.isNotEmpty()) {
                    val excludedKeys = loadExcludedChannelKeys()
                    val filtered = HomeRecommendationEngine.sanitizeHomeVideos(
                        videos = allVideos.toList(),
                        category = _selectedCategory.value,
                        maxMixCards = if (_selectedCategory.value == "Semua") 1 else 0,
                        maxLiveCards = if (_selectedCategory.value == "Semua") 2 else 0,
                        excludedChannelKeys = excludedKeys,
                        maxAgeDays = HOME_MAX_AGE_DAYS,
                    )
                    if (filtered.size != allVideos.size) {
                        allVideos.clear()
                        allVideos.addAll(filtered)
                        categoryCache[_selectedCategory.value] = filtered
                        _uiState.value = HomeUiState.Success(filtered)
                    }
                }
            }
        }

        // Jika sinkronisasi feed akun selesai di latar belakang dan Beranda masih kosong, bangun dari kandidat tersaring
        viewModelScope.launch {
            syncRepository.homeFeed.collect { feed ->
                val account = authRepository.account.first()
                if (account.isLoggedIn && _selectedCategory.value == "Semua" && feed.isNotEmpty() && allVideos.isEmpty()) {
                    val profile = loadUserActivityProfile()
                    val excludedKeys = loadExcludedChannelKeys()
                    val seenIds = FeedCacheManager.loadShownHomeIds(context)
                    val tagged = feed.filter { !it.isShortVideo() }.map { TaggedHomeCandidate(it, HomeCandidateSource.HOME_PERSONAL) }
                    val processed = HomeRecommendationEngine.assemblePersonalizedFeed(
                        candidates = tagged,
                        profile = profile,
                        category = "Semua",
                        maxMixCards = 1,
                        maxLiveCards = 2,
                        excludedChannelKeys = excludedKeys,
                        maxAgeDays = HOME_MAX_AGE_DAYS,
                        previouslyShownIds = seenIds,
                    )
                    if (processed.isNotEmpty()) {
                        allVideos.clear()
                        allVideos.addAll(processed)
                        categoryCache["Semua"] = processed
                        _uiState.value = HomeUiState.Success(processed)
                    }
                }
            }
        }

    }

    private fun loadExcludedChannelKeys(): Set<String> {
        return HomeRecommendationEngine.buildExcludedChannelKeys(
            subscribedChannels = syncRepository.subscribedChannels.value,
            subscriptionFeed = syncRepository.subscriptionFeed.value,
        )
    }

    private suspend fun loadUserActivityProfile(): UserInterestProfile {
        val localHistory = withContext(Dispatchers.IO) {
            try {
                watchHistoryDao.getRecent(40).map { it.toVideoItem() }
            } catch (_: Exception) {
                emptyList()
            }
        }
        val mergedHistory = (syncRepository.watchHistory.value + localHistory).distinctBy { it.id }
        // Jangan masukkan daftar subscribe & nama channel ke profil Beranda agar Beranda fokus video baru non-langganan
        return HomeRecommendationEngine.buildInterestProfile(
            watchHistory = mergedHistory,
            subscribedChannels = emptyList(),
            includeUploaderQueries = false,
        )
    }

    fun removeVideo(videoId: String) {
        val current = _uiState.value
        if (current is HomeUiState.Success) {
            val updated = current.videos.filter { it.id != videoId }
            allVideos.clear()
            allVideos.addAll(updated)
            categoryCache[_selectedCategory.value] = updated
            _uiState.value = HomeUiState.Success(updated)
        }
    }

    fun onSelectCategory(category: String) {
        if (_selectedCategory.value != category) {
            _selectedCategory.value = category
            viewModelScope.launch {
                loadCategoryInternal(category)
            }
        }
    }

    fun refresh() {
        viewModelScope.launch {
            refreshSuspend()
        }
    }

    suspend fun refreshSuspend() {
        _isRefreshing.value = true
        try {
            loadCategoryInternal(_selectedCategory.value, isRefresh = true, silent = false)
        } finally {
            _isRefreshing.value = false
        }
    }

    private suspend fun loadCategoryInternal(
        category: String,
        isRefresh: Boolean = false,
        silent: Boolean = false,
    ) {
        if (silent && homeLoadMutex.isLocked) return

        homeLoadMutex.lock()
        try {
            val excludedKeys = loadExcludedChannelKeys()
            val seenHomeIds = FeedCacheManager.loadShownHomeIds(context)
            val cachedRaw = categoryCache[category] ?: FeedCacheManager.loadHomeFeed(context, category)
            val cachedSanitized = cachedRaw?.let {
                HomeRecommendationEngine.sanitizeHomeVideos(
                    videos = it,
                    category = category,
                    maxMixCards = if (category == "Semua") 1 else 0,
                    maxLiveCards = if (category == "Semua") 2 else 0,
                    excludedChannelKeys = excludedKeys,
                    maxAgeDays = HOME_MAX_AGE_DAYS,
                )
            }

            val wasLoadedInSession = category in sessionLoadedCategories
            sessionLoadedCategories.add(category)

            if (!isRefresh && !cachedSanitized.isNullOrEmpty()) {
                val keepCurrentInMemory = _selectedCategory.value == category && allVideos.isNotEmpty()
                if (!keepCurrentInMemory) {
                    allVideos.clear()
                    allVideos.addAll(cachedSanitized)
                }
                val displayed = allVideos.toList()
                categoryCache[category] = displayed
                _uiState.value = HomeUiState.Success(displayed)

                // Beranda tidak boleh auto-refresh sendiri setelah tampil; refresh hanya atas aksi user/ganti akun
                val cacheAgeMs = FeedCacheManager.getHomeFeedAgeMs(category)
                if (!HomeRefreshPolicy.shouldAutoRefreshOnLoad(
                        isExplicitRefresh = false,
                        wasLoadedInSession = wasLoadedInSession,
                        hasCachedContent = true,
                        cacheAgeMs = cacheAgeMs,
                    )
                ) {
                    return
                }
            } else if (!isRefresh && !silent) {
                // Bersihkan daftar kategori lama saat berpindah ke tab yang belum punya cache
                allVideos.clear()
            }

            val showLoading = !isRefresh && !silent && allVideos.isEmpty()
            if (showLoading) {
                _uiState.value = HomeUiState.Loading
            }
            if (!silent) {
                currentPageIndex = 0
            }

            val account = authRepository.account.first()
            val isUserLoggedIn = account.isLoggedIn && account.cookies.isNotBlank()

            if (category == "Semua") {
                val previousIds = (allVideos.map { it.id } + seenHomeIds).toSet()
                val profile = loadUserActivityProfile()
                refreshRotationIndex++
                val forceFreshSearch = isRefresh && !silent

                val collectedCandidates = coroutineScope {
                    val out = mutableListOf<TaggedHomeCandidate>()

                    // 1. Penemuan video terbaru berdasarkan waktu upload nyata (Upload Date `CAISAhAB`) di berbagai topik segar & minat
                    val baseFreshTopics = buildRotatingDiscoveryQueries(profile, refreshRotationIndex)
                    val newestSearchDeferreds = baseFreshTopics.take(2).map { query ->
                        async(Dispatchers.IO) {
                            syncRepository.fetchNewestSearchVideos(query).getOrNull()
                                ?.videos
                                .orEmpty()
                                .filter { !it.isMix && !it.isShortVideo() && it.durationSeconds >= 65L }
                                .map { TaggedHomeCandidate(it, HomeCandidateSource.GENRE_FRESH_SEARCH) }
                        }
                    }

                    // 2. Pencarian topik berotasi lain (relevan terbaru minggu ini) untuk variasi agar tidak itu-itu saja
                    val variedSearchDeferreds = baseFreshTopics.drop(2).take(2).map { query ->
                        async(Dispatchers.IO) {
                            repository.search(query, forceRefresh = forceFreshSearch).getOrNull()
                                .orEmpty()
                                .filter { !it.isMix && !it.isShortVideo() }
                                .map { TaggedHomeCandidate(it, HomeCandidateSource.GENRE_FRESH_SEARCH) }
                        }
                    }

                    // 3. Trending terbaru (hanya yg benar-benar baru & bukan channel subscribe)
                    val trendingDeferred = async(Dispatchers.IO) {
                        repository.getTrending(forceRefresh = forceFreshSearch).getOrNull()
                            .orEmpty()
                            .filter { !it.isMix && !it.isShortVideo() }
                            .map { TaggedHomeCandidate(it, HomeCandidateSource.GENRE_FRESH_SEARCH) }
                    }

                    // 4. Feed personal YouTube (disaring ketat agar hanya menyumbang video non-subscribe yang masih baru)
                    val homeDeferred = async(Dispatchers.IO) {
                        if (!isUserLoggedIn) return@async emptyList<TaggedHomeCandidate>()
                        val tokenToUse = if (isRefresh && homeContinuationToken != null) homeContinuationToken else null
                        var syncRes = syncRepository.fetchHomeFeed(account.cookies, continuationToken = tokenToUse)
                        var pair = syncRes.getOrNull()
                        var items = pair?.first.orEmpty().filter { it.id.isNotEmpty() && !it.isShortVideo() }
                        if (items.isEmpty() && tokenToUse != null) {
                            syncRes = syncRepository.fetchHomeFeed(account.cookies, continuationToken = null)
                            pair = syncRes.getOrNull()
                            items = pair?.first.orEmpty().filter { it.id.isNotEmpty() && !it.isShortVideo() }
                        }
                        if (pair?.second != null) {
                            homeContinuationToken = pair.second
                        }
                        items.map { TaggedHomeCandidate(it, HomeCandidateSource.HOME_PERSONAL) }
                    }

                    // 5. Maksimal 1 seed watch-next berotasi untuk variasi topik terkait terbaru
                    val relatedDeferred = async(Dispatchers.IO) {
                        val seedId = if (profile.recentSeedIds.isNotEmpty()) {
                            profile.recentSeedIds[refreshRotationIndex % profile.recentSeedIds.size]
                        } else null
                        if (seedId.isNullOrBlank()) return@async emptyList<TaggedHomeCandidate>()
                        syncRepository.fetchWatchNextRelated(seedId).getOrNull()
                            ?.relatedVideos
                            .orEmpty()
                            .filter { !it.isShortVideo() }
                            .map { TaggedHomeCandidate(it, HomeCandidateSource.WATCH_NEXT_RELATED) }
                    }

                    // 6. Siaran langsung (Live Streaming) aktif sesuai minat & populer Indonesia
                    val liveQueries = getLiveSearchQueries(page = refreshRotationIndex, profile = profile).take(2)
                    val liveDeferred = async(Dispatchers.IO) {
                        syncRepository.fetchLiveStreams(liveQueries, account.cookies).getOrNull()
                            .orEmpty()
                            .filter { !it.isShortVideo() }
                            .map { TaggedHomeCandidate(it, HomeCandidateSource.GENRE_FRESH_SEARCH) }
                    }

                    newestSearchDeferreds.awaitAll().forEach { out.addAll(it) }
                    variedSearchDeferreds.awaitAll().forEach { out.addAll(it) }
                    out.addAll(trendingDeferred.await())
                    out.addAll(homeDeferred.await())
                    out.addAll(relatedDeferred.await())
                    out.addAll(liveDeferred.await())

                    if (out.isEmpty()) {
                        val fallbackCached = syncRepository.homeFeed.value.filter { !it.isShortVideo() }
                        out.addAll(fallbackCached.map { TaggedHomeCandidate(it, HomeCandidateSource.HOME_PERSONAL) })
                    }

                    out
                }

                if (collectedCandidates.isNotEmpty()) {
                    var assembled = HomeRecommendationEngine.assemblePersonalizedFeed(
                        candidates = collectedCandidates,
                        profile = profile,
                        category = "Semua",
                        maxMixCards = 1,
                        maxLiveCards = 2,
                        excludedChannelKeys = excludedKeys,
                        maxAgeDays = HOME_MAX_AGE_DAYS,
                        previouslyShownIds = previousIds,
                    )

                    if (isRefresh && !silent && previousIds.isNotEmpty() && assembled.isNotEmpty()) {
                        val unseenSingles = assembled.filter { !it.isMix && !it.isLive && it.id !in previousIds }
                        if (unseenSingles.isNotEmpty()) {
                            val unseenIdsSet = unseenSingles.map { u -> u.id }.toSet()
                            val remainder = assembled.filter { it.isMix || it.isLive || it.id !in unseenIdsSet }
                            assembled = HomeRecommendationEngine.sanitizeHomeVideos(
                                videos = unseenSingles + remainder,
                                category = "Semua",
                                maxMixCards = 1,
                                maxLiveCards = 2,
                                excludedChannelKeys = excludedKeys,
                                maxAgeDays = HOME_MAX_AGE_DAYS,
                            )
                        }
                    }

                    if (assembled.isNotEmpty()) {
                        val shownBatch = assembled.filter { !it.isMix }.take(18).map { it.id }
                        FeedCacheManager.recordShownHomeIds(context, shownBatch)

                        allVideos.clear()
                        allVideos.addAll(assembled)
                        categoryCache["Semua"] = allVideos.toList()
                        FeedCacheManager.saveHomeFeed(context, "Semua", allVideos.toList())
                        _uiState.value = HomeUiState.Success(allVideos.toList())
                        return
                    }
                }

                if (allVideos.isEmpty() && !silent) {
                    _uiState.value = HomeUiState.Error("Gagal memuat video rekomendasi dari YouTube")
                }
                return
            }

            if (category == "Live/Siaran Langsung") {
                val profile = loadUserActivityProfile()
                val page = ++refreshRotationIndex
                val liveQueries = getLiveSearchQueries(page = page, profile = profile)
                val liveResult = withContext(Dispatchers.IO) {
                    syncRepository.fetchLiveStreams(liveQueries, account.cookies)
                }
                liveResult.fold(
                    onSuccess = { liveStreams ->
                        val fallbackLive = if (liveStreams.isNotEmpty()) {
                            liveStreams
                        } else {
                            withContext(Dispatchers.IO) {
                                repository.search("live streaming indonesia").getOrNull()
                                    .orEmpty()
                                    .filter { it.isLive && !it.isMix }
                            }
                        }
                        val assembledLive = HomeRecommendationEngine.assembleLiveStreamsFeed(
                            candidates = fallbackLive,
                            profile = profile,
                            excludedChannelKeys = excludedKeys,
                            previouslyShownIds = seenHomeIds,
                        )
                        if (assembledLive.isNotEmpty()) {
                            allVideos.clear()
                            allVideos.addAll(assembledLive)
                            categoryCache[category] = allVideos.toList()
                            FeedCacheManager.saveHomeFeed(context, category, allVideos.toList())
                            _uiState.value = HomeUiState.Success(allVideos.toList())
                        } else if (allVideos.isEmpty() && !silent) {
                            _uiState.value = HomeUiState.Success(emptyList())
                        }
                    },
                    onFailure = { error ->
                        if (!isRefresh && allVideos.isEmpty()) {
                            _uiState.value = HomeUiState.Error(error.message ?: "Gagal memuat siaran langsung dari YouTube")
                        }
                    }
                )
                return
            }

            // Kategori spesifik selain "Semua": selalu rotasi topik + prioritaskan video terbaru non-subscribe & belum tampil
            refreshRotationIndex++
            val primaryTopic = getNextFeedTopic(category, refreshRotationIndex)
            val secondaryTopic = getNextFeedTopic(category, refreshRotationIndex + 1)

            val combinedVideos = withContext(Dispatchers.IO) {
                coroutineScope {
                    val newestRes = async {
                        syncRepository.fetchNewestSearchVideos(primaryTopic).getOrNull()?.videos.orEmpty()
                            .filter { it.durationSeconds >= 65L || it.isLive }
                    }
                    val topicalRes = async {
                        repository.search(secondaryTopic, forceRefresh = isRefresh).getOrNull().orEmpty()
                    }
                    (newestRes.await() + topicalRes.await()).distinctBy { it.id }
                }
            }

            if (combinedVideos.isNotEmpty()) {
                val processed = HomeRecommendationEngine.sanitizeHomeVideos(
                    videos = combinedVideos,
                    category = category,
                    maxMixCards = 0,
                    excludedChannelKeys = excludedKeys,
                    maxAgeDays = HOME_MAX_AGE_DAYS,
                    previouslyShownIds = seenHomeIds,
                ).sortedWith(
                    compareBy<VideoItem> { if (it.id in seenHomeIds) 1 else 0 }
                        .thenBy { id.katube.ui.search.SearchResultRanker.estimateUploadAgeSeconds(it.uploadDateText, it.isLive) }
                        .thenByDescending { it.viewCount }
                )
                if (processed.isNotEmpty()) {
                    FeedCacheManager.recordShownHomeIds(context, processed.take(15).map { it.id })
                    allVideos.clear()
                    allVideos.addAll(processed)
                    categoryCache[category] = allVideos.toList()
                    FeedCacheManager.saveHomeFeed(context, category, allVideos.toList())
                    _uiState.value = HomeUiState.Success(allVideos.toList())
                    return
                }
            }

            if (!isRefresh && allVideos.isEmpty()) {
                _uiState.value = HomeUiState.Error("Gagal memuat video terbaru kategori $category")
            }
        } finally {
            homeLoadMutex.unlock()
        }
    }

    /**
     * Memuat video lanjutan secara kontinu (Infinite Scroll) sesuai profil aktivitas & genre pengguna,
     * bebas full album dan bebas Mix tambahan.
     */
    fun loadMore() {
        if (isCurrentlyLoadingMore || _uiState.value !is HomeUiState.Success) return

        isCurrentlyLoadingMore = true
        _isLoadingMore.value = true

        viewModelScope.launch {
            try {
                val account = authRepository.account.first()
                val excludedKeys = loadExcludedChannelKeys()
                val seenHomeIds = FeedCacheManager.loadShownHomeIds(context)
                val existingIds = allVideos.map { it.id }.toHashSet()
                if (_selectedCategory.value == "Live/Siaran Langsung") {
                    currentPageIndex++
                    val liveQueries = getLiveSearchQueries(page = currentPageIndex, profile = null)
                    val moreLive = withContext(Dispatchers.IO) {
                        syncRepository.fetchLiveStreams(liveQueries, account.cookies).getOrNull().orEmpty()
                    }.filter { it.isLive && !it.isMix && !it.isShortVideo() && it.id !in existingIds }
                    val assembled = HomeRecommendationEngine.assembleLiveStreamsFeed(
                        candidates = moreLive,
                        profile = null,
                        excludedChannelKeys = excludedKeys,
                        previouslyShownIds = seenHomeIds,
                    )
                    if (assembled.isNotEmpty()) {
                        allVideos.addAll(assembled)
                        val updated = allVideos.toList()
                        categoryCache["Live/Siaran Langsung"] = updated
                        _uiState.value = HomeUiState.Success(updated)
                    }
                    return@launch
                }

                val profile = if (_selectedCategory.value == "Semua") loadUserActivityProfile() else null
                val candidates = mutableListOf<TaggedHomeCandidate>()

                if (account.isLoggedIn && account.cookies.isNotBlank() && _selectedCategory.value == "Semua" && homeContinuationToken != null) {
                    val continuationResult = withContext(Dispatchers.IO) {
                        syncRepository.fetchHomeFeed(account.cookies, homeContinuationToken)
                    }
                    continuationResult.onSuccess { pair ->
                        homeContinuationToken = pair.second
                        candidates.addAll(
                            pair.first
                                .filter { it.id.isNotBlank() && !it.isShortVideo() && it.id !in existingIds }
                                .map { TaggedHomeCandidate(it, HomeCandidateSource.HOME_PERSONAL) }
                        )
                    }
                    continuationResult.onFailure {
                        homeContinuationToken = null
                    }
                }

                // Perluas halaman scroll Beranda dengan topik berotasi + sort Upload Date (`CAISAhAB`) agar selalu baru & bervariasi
                currentPageIndex++
                refreshRotationIndex++
                val extra = withContext(Dispatchers.IO) {
                    val out = mutableListOf<TaggedHomeCandidate>()
                    if (_selectedCategory.value == "Semua") {
                        val effectiveProf = profile ?: UserInterestProfile(
                            watchedIds = emptySet(),
                            veryRecentWatchedIds = emptySet(),
                            recentSeedIds = emptyList(),
                            channelWeights = emptyMap(),
                            genreScores = emptyMap(),
                            topKeywords = emptyList(),
                            freshSearchQueries = emptyList(),
                        )
                        val rotatedQueries = buildRotatingDiscoveryQueries(effectiveProf, refreshRotationIndex + currentPageIndex)
                        rotatedQueries.take(2).forEach { q ->
                            syncRepository.fetchNewestSearchVideos(q).getOrNull()?.videos.orEmpty()
                                .filter { !it.isMix && !it.isShortVideo() && it.durationSeconds >= 65L && it.id !in existingIds }
                                .forEach { out.add(TaggedHomeCandidate(it, HomeCandidateSource.GENRE_FRESH_SEARCH)) }
                        }
                        rotatedQueries.drop(2).take(1).forEach { q ->
                            repository.search(q).getOrNull().orEmpty()
                                .filter { !it.isMix && !it.isShortVideo() && it.id !in existingIds }
                                .forEach { out.add(TaggedHomeCandidate(it, HomeCandidateSource.GENRE_FRESH_SEARCH)) }
                        }
                        val liveMoreQuery = getLiveSearchQueries(currentPageIndex, profile).take(1)
                        syncRepository.fetchLiveStreams(liveMoreQuery, account.cookies).getOrNull()
                            .orEmpty()
                            .filter { !it.isShortVideo() && it.id !in existingIds }
                            .forEach { out.add(TaggedHomeCandidate(it, HomeCandidateSource.GENRE_FRESH_SEARCH)) }
                    } else {
                        val topic = getNextFeedTopic(_selectedCategory.value, refreshRotationIndex + currentPageIndex)
                        syncRepository.fetchNewestSearchVideos(topic).getOrNull()?.videos.orEmpty()
                            .filter { !it.isMix && !it.isShortVideo() && it.durationSeconds >= 65L && it.id !in existingIds }
                            .forEach { out.add(TaggedHomeCandidate(it, HomeCandidateSource.GENRE_FRESH_SEARCH)) }
                        repository.search(topic).getOrNull()
                            .orEmpty()
                            .filter { !it.isMix && !it.isShortVideo() && it.id !in existingIds }
                            .forEach { out.add(TaggedHomeCandidate(it, HomeCandidateSource.GENRE_FRESH_SEARCH)) }
                    }
                    out
                }
                candidates.addAll(extra)

                if (candidates.isNotEmpty()) {
                    val effectiveProfile = profile ?: UserInterestProfile(
                        watchedIds = emptySet(),
                        veryRecentWatchedIds = emptySet(),
                        recentSeedIds = emptyList(),
                        channelWeights = emptyMap(),
                        genreScores = emptyMap(),
                        topKeywords = emptyList(),
                        freshSearchQueries = emptyList(),
                    )
                    val isHomeAll = _selectedCategory.value == "Semua"
                    val appended = HomeRecommendationEngine.assemblePersonalizedFeed(
                        candidates = candidates.filter { it.video.id !in existingIds },
                        profile = effectiveProfile,
                        category = _selectedCategory.value,
                        maxMixCards = if (isHomeAll) 1 else 0,
                        maxLiveCards = if (isHomeAll) 1 else 0,
                        excludedChannelKeys = excludedKeys,
                        maxAgeDays = HOME_MAX_AGE_DAYS,
                        previouslyShownIds = seenHomeIds + existingIds,
                    )
                    if (appended.isNotEmpty()) {
                        FeedCacheManager.recordShownHomeIds(context, appended.filter { !it.isMix }.take(15).map { it.id })
                        allVideos.addAll(appended)
                        val updated = allVideos.toList()
                        categoryCache[_selectedCategory.value] = updated
                        _uiState.value = HomeUiState.Success(updated)
                    }
                }
            } finally {
                _isLoadingMore.value = false
                isCurrentlyLoadingMore = false
            }
        }
    }

    private fun buildRotatingDiscoveryQueries(profile: UserInterestProfile, rotation: Int): List<String> {
        val mergedPool = (profile.freshSearchQueries + FRESH_DISCOVERY_TOPICS).distinct()
        val size = mergedPool.size.coerceAtLeast(1)
        val picked = mutableListOf<String>()
        // Pilih 4 query berbeda-beda jarak langkah agar tiap refresh tidak mengulang topik yang sama
        val offsets = listOf(0, 3, 7, 11)
        for (offset in offsets) {
            val idx = Math.floorMod(rotation + offset, size)
            val candidate = mergedPool[idx]
            if (candidate !in picked) {
                picked.add(candidate)
            }
        }
        return picked
    }

    private fun getLiveSearchQueries(page: Int, profile: UserInterestProfile?): List<String> {
        val pools = listOf(
            listOf("live indonesia", "berita live streaming indonesia", "live musik gaming indonesia"),
            listOf("live musik radio 24 jam", "live streaming berita terkini", "live mobile legends indonesia"),
            listOf("live gaming indonesia", "live kajian ceramah terbaru", "lofi live radio 24 jam"),
            listOf("live olahraga sepak bola", "live podcast obrolan indonesia", "live alam santai 24 jam"),
        )
        val base = pools[page.coerceAtLeast(0) % pools.size].toMutableList()
        if (profile != null && profile.hasActivity && page == 0) {
            val topGenreId = profile.genreScores.maxByOrNull { it.value }?.key
            val interestLiveQuery = when (topGenreId) {
                "GAMING" -> "live gaming indonesia"
                "BERITA_OLAHRAGA" -> "berita live streaming indonesia"
                "DANGDUT_KOPLO" -> "live dangdut koplo musik indonesia"
                "REMIX_DJ" -> "live dj remix musik radio"
                "MUSIK_POP_INDO", "MUSIK_JAWA" -> "live musik pop indonesia"
                else -> profile.topKeywords.firstOrNull()?.let { "live $it" }
            }
            if (!interestLiveQuery.isNullOrBlank() && interestLiveQuery !in base) {
                base.add(0, interestLiveQuery)
            }
        }
        return base.distinct().take(3)
    }

    private fun getNextFeedTopic(category: String, page: Int): String {
        val topics = when (category) {
            "Semua" -> listOf(
                "Musik Single Pop Terbaru Indonesia",
                "Video Populer Hari Ini Indonesia",
                "Podcasts Terpopuler Terbaru",
                "Gaming Indonesia Terbaru",
                "Berita Hangat Terkini",
                "Hiburan & Komedi Indonesia Terbaru",
                "Teknologi Indonesia Terkini",
                "Vlog Wisata & Kuliner Indonesia Terbaru",
            )
            "Musik" -> listOf(
                "lagu single pop indonesia terbaru official",
                "musik akustik single terbaru indonesia",
                "single dangdut koplo terbaru official",
                "lagu barat single baru rilis official video",
                "lagu remix single terbaru",
            )
            "Gaming" -> listOf(
                "Gaming Indonesia Terbaru",
                "Mobile Legends Indonesia Terbaru",
                "Minecraft Indonesia Terbaru",
                "Free Fire Indonesia Terbaru",
                "Roblox Indonesia Terbaru",
            )
            "Berita" -> listOf(
                "Berita Hari Ini Indonesia",
                "Breaking News Indonesia Terkini",
                "Kabar Olahraga Timnas Terbaru",
                "Berita Teknologi & Ekonomi Terkini",
            )
            "Podcasts" -> listOf(
                "Podcast Indonesia Terbaru",
                "Podcast Obrolan Santai Terbaru",
                "Podcast Horor Indonesia Terbaru",
                "Podcast Edukasi Bisnis Terbaru",
            )
            "Edukasi" -> listOf(
                "Edukasi Sains Indonesia Terbaru",
                "Tutorial Komputer & Coding Terbaru",
                "Fakta Unik Sejarah Terbaru",
                "Dokumenter Pengetahuan Terbaru",
            )
            "Teknologi" -> listOf(
                "Review Gadget Indonesia Terbaru",
                "Smartphone Terbaru Indonesia",
                "Teknologi AI Terbaru",
                "Tutorial Oprek Android & Elektronik",
            )
            else -> listOf(
                "$category Terbaru Indonesia",
                "$category Populer Hari Ini",
                "$category Viral Terbaru",
            )
        }
        return topics[Math.floorMod(page, topics.size)]
    }
}

internal object HomeRefreshPolicy {
    const val COLD_START_CACHE_TTL_MS = 4 * 60 * 60 * 1000L

    /**
     * Kebijakan auto-refresh Beranda:
     * Setelah kategori tampil pada sesi aktif dan sudah punya konten cache, Beranda tidak boleh
     * refresh sendiri sebelum pengguna menarik/memicu refresh secara eksplisit (kecuali ganti akun).
     */
    fun shouldAutoRefreshOnLoad(
        isExplicitRefresh: Boolean,
        wasLoadedInSession: Boolean,
        hasCachedContent: Boolean,
        cacheAgeMs: Long,
    ): Boolean {
        if (isExplicitRefresh) return true
        if (!hasCachedContent) return true
        if (wasLoadedInSession) return false
        return cacheAgeMs > COLD_START_CACHE_TTL_MS
    }
}
