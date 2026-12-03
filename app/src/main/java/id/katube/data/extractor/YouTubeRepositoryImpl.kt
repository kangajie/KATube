package id.katube.data.extractor

import id.katube.core.util.KATubeException
import id.katube.data.model.ChannelItem
import id.katube.data.model.PlaylistItem
import id.katube.data.model.SearchResultsBundle
import id.katube.data.model.StreamBundle
import id.katube.data.model.VideoItem
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.channel.ChannelInfo
import org.schabi.newpipe.extractor.channel.ChannelInfoItem
import org.schabi.newpipe.extractor.channel.tabs.ChannelTabInfo
import org.schabi.newpipe.extractor.channel.tabs.ChannelTabs
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import org.schabi.newpipe.extractor.exceptions.ExtractionException
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.playlist.PlaylistInfo
import org.schabi.newpipe.extractor.stream.StreamInfo
import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import id.katube.core.util.CommentUtils
import id.katube.core.util.TimeAgoUtils
import org.json.JSONObject
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.stream.StreamType
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class YouTubeRepositoryImpl @Inject constructor(
    @ApplicationContext private val context: Context?,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : YouTubeRepository {

    private val youTubeService = ServiceList.YouTube

    companion object {
        private data class CachedChannel(val channel: ChannelItem, val timestamp: Long)
        private data class CachedFeed(val items: List<VideoItem>, val timestamp: Long)
        private data class CachedUnifiedSearch(val bundle: SearchResultsBundle, val timestamp: Long)
        private val channelMemoryCache = java.util.concurrent.ConcurrentHashMap<String, CachedChannel>()
        private val trendingCache = java.util.concurrent.ConcurrentHashMap<String, CachedFeed>()
        private val searchCache = java.util.concurrent.ConcurrentHashMap<String, CachedFeed>()
        private val unifiedSearchCache = java.util.concurrent.ConcurrentHashMap<String, CachedUnifiedSearch>()
        private const val CHANNEL_CACHE_TTL_MS = 10 * 60 * 1000L // 10 menit
        private const val FEED_CACHE_TTL_MS = 8 * 60 * 1000L // 8 menit

        private data class ChannelPaginationState(
            val videoTab: org.schabi.newpipe.extractor.linkhandler.ListLinkHandler,
            var nextPage: org.schabi.newpipe.extractor.Page?,
            var hasNext: Boolean,
        )
        private val channelPaginationMap = java.util.concurrent.ConcurrentHashMap<String, ChannelPaginationState>()
    }

    override suspend fun getTrending(forceRefresh: Boolean): Result<List<VideoItem>> = withContext(ioDispatcher) {
        val cached = if (!forceRefresh) trendingCache["default"] else null
        if (cached != null && (System.currentTimeMillis() - cached.timestamp < FEED_CACHE_TTL_MS)) {
            return@withContext Result.success(cached.items)
        }
        val result = safeExtract {
            val kioskList = youTubeService.kioskList
            val kioskExtractor = kioskList.defaultKioskExtractor
            kioskExtractor.fetchPage()

            kioskExtractor.initialPage.items
                .filterIsInstance<StreamInfoItem>()
                .map { it.toVideoItem() }
        }
        result.onSuccess { items ->
            if (items.isNotEmpty()) {
                trendingCache["default"] = CachedFeed(items, System.currentTimeMillis())
            }
        }
        result
    }

    override suspend fun searchUnified(query: String, forceRefresh: Boolean): Result<SearchResultsBundle> = withContext(ioDispatcher) {
        val cleanQuery = query.trim().lowercase()
        val cached = if (!forceRefresh) unifiedSearchCache[cleanQuery] else null
        if (cached != null && (System.currentTimeMillis() - cached.timestamp < FEED_CACHE_TTL_MS)) {
            return@withContext Result.success(cached.bundle)
        }
        val result = safeExtract {
            coroutineScope {
                val allDeferred = async {
                    val searchExtractor = youTubeService.getSearchExtractor(query)
                    searchExtractor.fetchPage()
                    searchExtractor.initialPage.items.orEmpty()
                }
                val channelsDeferred = async {
                    try {
                        val channelExtractor = youTubeService.getSearchExtractor(query, listOf("channels"), "")
                        channelExtractor.fetchPage()
                        channelExtractor.initialPage.items.orEmpty()
                    } catch (_: Exception) {
                        emptyList()
                    }
                }

                val allItems = allDeferred.await()
                val dedicatedChannelItems = channelsDeferred.await()

                val mixedChannels = allItems
                    .filterIsInstance<ChannelInfoItem>()
                    .map { it.toChannelItem() }
                val extraChannels = dedicatedChannelItems
                    .filterIsInstance<ChannelInfoItem>()
                    .map { it.toChannelItem() }

                val mergedChannels = (mixedChannels + extraChannels)
                    .filter { it.name.isNotBlank() && (it.url.isNotBlank() || it.id.isNotBlank()) }
                    .distinctBy { channel ->
                        channel.id.lowercase().ifBlank { channel.url.lowercase() }
                    }
                    .take(15)

                val videos = allItems
                    .filterIsInstance<StreamInfoItem>()
                    .map { it.toVideoItem() }
                    .filter { it.id.isNotBlank() }

                SearchResultsBundle(
                    channels = mergedChannels,
                    videos = videos,
                )
            }
        }
        result.onSuccess { bundle ->
            if (bundle.channels.isNotEmpty() || bundle.videos.isNotEmpty()) {
                val now = System.currentTimeMillis()
                unifiedSearchCache[cleanQuery] = CachedUnifiedSearch(bundle, now)
                if (bundle.videos.isNotEmpty()) {
                    searchCache[cleanQuery] = CachedFeed(bundle.videos, now)
                }
            }
        }
        result
    }

    override suspend fun search(query: String, forceRefresh: Boolean): Result<List<VideoItem>> = withContext(ioDispatcher) {
        val cleanQuery = query.trim().lowercase()
        val cached = if (!forceRefresh) searchCache[cleanQuery] else null
        if (cached != null && (System.currentTimeMillis() - cached.timestamp < FEED_CACHE_TTL_MS)) {
            return@withContext Result.success(cached.items)
        }
        val result = safeExtract {
            val searchExtractor = youTubeService.getSearchExtractor(query)
            searchExtractor.fetchPage()

            searchExtractor.initialPage.items
                .filterIsInstance<StreamInfoItem>()
                .map { it.toVideoItem() }
        }
        result.onSuccess { items ->
            if (items.isNotEmpty()) {
                searchCache[cleanQuery] = CachedFeed(items, System.currentTimeMillis())
            }
        }
        result
    }

    override suspend fun getSearchSuggestions(query: String): Result<List<String>> = withContext(ioDispatcher) {
        safeExtract {
            val suggestionExtractor = youTubeService.suggestionExtractor
            suggestionExtractor?.suggestionList(query).orEmpty()
        }
    }

    override suspend fun getStreamInfo(videoIdOrUrl: String, maxHeight: Int): Result<StreamBundle> = withContext(ioDispatcher) {
        safeExtract {
            var targetId = videoIdOrUrl.trim()
            if (targetId.startsWith("http://") || targetId.startsWith("https://")) {
                val uri = android.net.Uri.parse(targetId)
                val v = uri.getQueryParameter("v")
                if (!v.isNullOrBlank()) {
                    targetId = v
                }
            }
            if (targetId.contains("v=")) {
                val qv = targetId.substringAfter("v=").substringBefore("&").substringBefore("?")
                if (qv.length == 11) {
                    targetId = qv
                }
            }
            if (targetId.contains("&")) {
                targetId = targetId.substringBefore("&")
            }
            if (targetId.contains("?")) {
                targetId = targetId.substringBefore("?")
            }

            // Jika targetId adalah ID playlist atau Mix (dimulai dengan RD, PL, VL, dsb. dan bukan video ID 11 karakter),
            // cari video pertama dari playlist tersebut agar pemutaran tidak pernah gagal
            if (targetId.length != 11 && (targetId.startsWith("RD") || targetId.startsWith("PL") || targetId.startsWith("VL") || targetId.startsWith("OLAK5uy_"))) {
                try {
                    val plUrl = if (targetId.startsWith("http")) targetId else "https://www.youtube.com/playlist?list=$targetId"
                    val plInfo = PlaylistInfo.getInfo(youTubeService, plUrl)
                    val firstStream = plInfo.relatedItems?.filterIsInstance<StreamInfoItem>()?.firstOrNull()
                    if (firstStream != null) {
                        val realId = if (firstStream.url.contains("v=")) {
                            firstStream.url.substringAfter("v=").substringBefore("&")
                        } else {
                            firstStream.url.substringAfterLast("/")
                        }
                        if (realId.isNotBlank()) {
                            targetId = realId
                        }
                    }
                } catch (_: Exception) {
                    // Abaikan dan coba dengan targetId apa adanya
                }
            }

            val fullUrl = if (targetId.startsWith("http://") || targetId.startsWith("https://")) {
                targetId
            } else {
                "https://www.youtube.com/watch?v=$targetId"
            }

            val cleanVideoId = if (targetId.length == 11) targetId else ""
            coroutineScope {
                val vrSubtitlesDeferred = if (cleanVideoId.isNotEmpty()) {
                    async { fetchAndroidVrSubtitles(cleanVideoId) }
                } else {
                    null
                }
                val info = StreamInfo.getInfo(youTubeService, fullUrl)
                val initialBundle = StreamSelector.select(info, maxHeight, context)
                val needsCleanSubtitles = initialBundle.availableSubtitles.isEmpty() ||
                    initialBundle.availableSubtitles.any {
                        it.url.contains("exp=xpe", ignoreCase = true) ||
                            (it.url.contains("api/timedtext", ignoreCase = true) &&
                                !it.url.contains("pot=", ignoreCase = true) &&
                                !it.url.contains("c=ANDROID", ignoreCase = true))
                    }
                if (needsCleanSubtitles && vrSubtitlesDeferred != null) {
                    val vrSubtitles = try {
                        kotlinx.coroutines.withTimeoutOrNull(1200L) { vrSubtitlesDeferred.await() }.orEmpty()
                    } catch (_: Exception) {
                        emptyList()
                    }
                    if (vrSubtitles.isNotEmpty()) {
                        initialBundle.copy(availableSubtitles = vrSubtitles)
                    } else {
                        initialBundle
                    }
                } else {
                    vrSubtitlesDeferred?.cancel()
                    initialBundle
                }
            }
        }
    }

    private fun fetchAndroidVrSubtitles(videoId: String): List<id.katube.data.model.SubtitleItem> {
        return try {
            val downloader = NewPipe.getDownloader() ?: return emptyList()
            val payload = JSONObject().apply {
                put(
                    "context",
                    JSONObject().put(
                        "client",
                        JSONObject().apply {
                            put("clientName", "ANDROID_VR")
                            put("clientVersion", "1.56.21")
                            put("hl", "id")
                            put("gl", "ID")
                        }
                    )
                )
                put("videoId", videoId)
            }
            val headers = mapOf(
                "User-Agent" to listOf("com.google.android.apps.youtube.vr.oculus/1.56.21 (Linux; U; Android 12; en_US; Quest 3; Build/SQ3A.220605.009.A1) gzip")
            )
            val response = downloader.postWithContentTypeJson(
                "https://www.youtube.com/youtubei/v1/player?key=${id.katube.data.sync.YouTubeSyncRepository.INNERTUBE_KEY}&prettyPrint=false",
                headers,
                payload.toString().toByteArray(Charsets.UTF_8)
            )
            if (response.responseCode() !in 200..299) return emptyList()
            val root = JSONObject(response.responseBody().orEmpty().ifEmpty { "{}" })
            val tracks = root.optJSONObject("captions")
                ?.optJSONObject("playerCaptionsTracklistRenderer")
                ?.optJSONArray("captionTracks") ?: return emptyList()

            val list = mutableListOf<id.katube.data.model.SubtitleItem>()
            for (i in 0 until tracks.length()) {
                val track = tracks.optJSONObject(i) ?: continue
                val rawUrl = track.optString("baseUrl")
                if (rawUrl.isBlank()) continue
                val langCode = StreamSelector.normalizeSubtitleLangCode(track.optString("languageCode"))
                if (langCode.isBlank()) continue
                val kind = track.optString("kind")
                val isAuto = kind.equals("asr", ignoreCase = true)
                val nameObj = track.optJSONObject("name")
                val rawName = nameObj?.optString("simpleText").orEmpty().ifBlank {
                    val runs = nameObj?.optJSONArray("runs")
                    (0 until (runs?.length() ?: 0)).joinToString("") { idx ->
                        runs?.optJSONObject(idx)?.optString("text").orEmpty()
                    }
                }
                val cleanName = StreamSelector.cleanSubtitleLanguageName(langCode, rawName)
                list.add(
                    id.katube.data.model.SubtitleItem(
                        url = StreamSelector.formatCleanTtmlUrl(rawUrl),
                        languageCode = langCode,
                        languageName = cleanName,
                        isAutoGenerated = isAuto,
                        format = "ttml",
                    )
                )
            }
            StreamSelector.appendTranslatedSubtitlesIfNeeded(
                list.distinctBy { "${it.languageCode}_${it.isAutoGenerated}" }
            )
        } catch (_: Exception) {
            emptyList()
        }
    }

    override suspend fun getChannel(channelIdOrUrl: String): Result<ChannelItem> = withContext(ioDispatcher) {
        val cacheKey = channelIdOrUrl.trim()
        val cached = channelMemoryCache[cacheKey]
        if (cached != null && (System.currentTimeMillis() - cached.timestamp < CHANNEL_CACHE_TTL_MS)) {
            return@withContext Result.success(cached.channel)
        }

        safeExtract {
            val decoded = try {
                java.net.URLDecoder.decode(channelIdOrUrl.trim(), "UTF-8")
            } catch (_: Exception) {
                channelIdOrUrl.trim()
            }
            val clean = decoded.trim().trimEnd('/')

            // Cek juga cache dengan format clean
            val cachedClean = channelMemoryCache[clean]
            if (cachedClean != null && (System.currentTimeMillis() - cachedClean.timestamp < CHANNEL_CACHE_TTL_MS)) {
                return@safeExtract cachedClean.channel
            }

            val fullUrl = when {
                clean.startsWith("http://") || clean.startsWith("https://") -> clean
                clean.startsWith("@") -> "https://www.youtube.com/$clean"
                clean.startsWith("UC") -> "https://www.youtube.com/channel/$clean"
                clean.contains("youtube.com/channel/") -> "https://www.youtube.com/channel/${clean.substringAfter("youtube.com/channel/")}"
                clean.contains("youtube.com/@") -> "https://www.youtube.com/@${clean.substringAfter("youtube.com/@")}"
                clean.contains("/channel/") -> "https://www.youtube.com/channel/${clean.substringAfter("/channel/")}"
                clean.contains("/@") -> "https://www.youtube.com/@${clean.substringAfter("/@")}"
                clean.startsWith("/") -> "https://www.youtube.com$clean"
                else -> "https://www.youtube.com/channel/$clean"
            }

            val info = try {
                ChannelInfo.getInfo(youTubeService, fullUrl)
            } catch (e: Exception) {
                if (!clean.startsWith("http") && !clean.startsWith("UC") && !clean.startsWith("@")) {
                    // Coba fallback dengan handle @
                    val handleUrl = "https://www.youtube.com/@" + clean.replace(" ", "")
                    ChannelInfo.getInfo(youTubeService, handleUrl)
                } else {
                    throw e
                }
            }
            val channelId = info.url?.substringAfterLast("/")?.substringBefore("?")?.ifEmpty { fullUrl.substringAfterLast("/").substringBefore("?") } ?: fullUrl.substringAfterLast("/").substringBefore("?")

            val rawAvatar = info.avatars.lastOrNull()?.url
                ?: info.avatars.firstOrNull()?.url
                ?: info.parentChannelAvatars.lastOrNull()?.url
                ?: info.parentChannelAvatars.firstOrNull()?.url
            val cleanAvatar = CommentUtils.sanitizeImageUrl(rawAvatar)
            val rawBanner = info.banners.lastOrNull()?.url ?: info.banners.firstOrNull()?.url
            val cleanBanner = rawBanner?.let {
                val trimmed = it.trim()
                when {
                    trimmed.startsWith("//") -> "https:$trimmed"
                    trimmed.startsWith("http://") -> "https://" + trimmed.substringAfter("http://")
                    else -> trimmed
                }
            }

            val (videos, liveVideos, playlists) = coroutineScope {
                val videosDeferred = async {
                    val videoTab = info.tabs.firstOrNull { tab ->
                        tab.contentFilters.contains(ChannelTabs.VIDEOS) == true || tab.url.contains("/videos")
                    } ?: info.tabs.firstOrNull()

                    if (videoTab != null) {
                        try {
                            val allVideos = mutableListOf<VideoItem>()
                            val tabInfo = ChannelTabInfo.getInfo(youTubeService, videoTab)
                            val initialVideos = tabInfo.relatedItems
                                ?.filterIsInstance<StreamInfoItem>()
                                ?.map { it.toVideoItem() }
                                .orEmpty()
                            allVideos.addAll(initialVideos)

                            // Muat maksimal 1 batch tambahan (~60 video) agar pemuatan channel responsif dan kilat (<1.5 detik)
                            var hasNext = tabInfo.hasNextPage()
                            var nextPage = if (hasNext) tabInfo.nextPage else null
                            var pageCount = 0
                            while (hasNext && pageCount < 1) {
                                val currentNext = nextPage ?: break
                                try {
                                    val more = ChannelTabInfo.getMoreItems(youTubeService, videoTab, currentNext)
                                    val moreVideos = more.items
                                        ?.filterIsInstance<StreamInfoItem>()
                                        ?.map { it.toVideoItem() }
                                        .orEmpty()
                                    if (moreVideos.isEmpty()) break
                                    allVideos.addAll(moreVideos)
                                    hasNext = more.hasNextPage()
                                    nextPage = if (hasNext) more.nextPage else null
                                    pageCount++
                                } catch (_: Exception) {
                                    break
                                }
                            }

                            val pState = ChannelPaginationState(videoTab, nextPage, hasNext)
                            channelPaginationMap[cacheKey] = pState
                            channelPaginationMap[clean] = pState
                            channelPaginationMap[channelId] = pState

                            allVideos
                        } catch (_: Exception) {
                            emptyList()
                        }
                    } else {
                        emptyList()
                    }
                }

                val liveStreamsDeferred = async {
                    val liveTab = info.tabs.firstOrNull { tab ->
                        tab.contentFilters.contains(ChannelTabs.LIVESTREAMS) == true || tab.url.contains("/streams")
                    }
                    if (liveTab != null) {
                        try {
                            val tabInfo = ChannelTabInfo.getInfo(youTubeService, liveTab)
                            tabInfo.relatedItems
                                ?.filterIsInstance<StreamInfoItem>()
                                ?.map { it.toVideoItem() }
                                ?.filter { it.isLive }
                                .orEmpty()
                        } catch (_: Exception) {
                            emptyList()
                        }
                    } else {
                        emptyList()
                    }
                }

                val playlistsDeferred = async {
                    val playlistTab = info.tabs.firstOrNull { tab ->
                        tab.contentFilters.contains(ChannelTabs.PLAYLISTS) == true || tab.url.contains("/playlists")
                    }

                    if (playlistTab != null) {
                        try {
                            fun extractPlaylists(items: List<Any>?): List<PlaylistItem> {
                                return items?.filterIsInstance<org.schabi.newpipe.extractor.playlist.PlaylistInfoItem>()?.map { pItem ->
                                    val pUrl = pItem.url.orEmpty()
                                    val pId = if (pUrl.contains("list=")) {
                                        pUrl.substringAfter("list=").substringBefore("&")
                                    } else {
                                        pUrl.substringAfterLast("/")
                                    }
                                    val pThumb = pItem.thumbnails?.lastOrNull()?.url ?: pItem.thumbnails?.firstOrNull()?.url
                                    PlaylistItem(
                                        id = pId,
                                        url = pUrl,
                                        name = pItem.name.orEmpty(),
                                        uploaderName = pItem.uploaderName ?: info.name,
                                        thumbnailUrl = pThumb,
                                        streamCount = pItem.streamCount,
                                        videos = emptyList(),
                                    )
                                }.orEmpty()
                            }

                            // Cukup ambil daftar playlist batch awal untuk menjaga kecepatan instan
                            val tabInfo = ChannelTabInfo.getInfo(youTubeService, playlistTab)
                            extractPlaylists(tabInfo.relatedItems)
                        } catch (_: Exception) {
                            emptyList()
                        }
                    } else {
                        emptyList()
                    }
                }

                Triple(videosDeferred.await(), liveStreamsDeferred.await(), playlistsDeferred.await())
            }

            // Pastikan setiap video menyertakan avatar channel & urutkan Live + Video Terbaru
            val finalVideos = id.katube.ui.search.SearchResultRanker.sortVideosNewestFirst(
                (liveVideos + videos)
                    .distinctBy { it.id }
                    .map { vid ->
                        val finalAvatar = vid.uploaderAvatarUrl?.takeIf { it.isNotBlank() } ?: cleanAvatar
                        vid.copy(
                            uploaderAvatarUrl = finalAvatar,
                            uploaderName = vid.uploaderName.ifEmpty { info.name.orEmpty() }
                        )
                    }
            )

            val channelResult = ChannelItem(
                id = channelId,
                url = info.url.orEmpty(),
                name = info.name.orEmpty(),
                avatarUrl = cleanAvatar,
                bannerUrl = cleanBanner,
                subscriberCount = info.subscriberCount,
                description = info.description,
                videos = finalVideos,
                playlists = playlists,
            )

            // Simpan ke in-memory cache
            val now = System.currentTimeMillis()
            channelMemoryCache[cacheKey] = CachedChannel(channelResult, now)
            channelMemoryCache[clean] = CachedChannel(channelResult, now)
            channelMemoryCache[channelId] = CachedChannel(channelResult, now)

            channelResult
        }
    }

    override suspend fun getMoreChannelVideos(channelIdOrUrl: String): Result<List<VideoItem>> = withContext(ioDispatcher) {
        safeExtract {
            val cacheKey = channelIdOrUrl.trim()
            val decoded = try {
                java.net.URLDecoder.decode(channelIdOrUrl.trim(), "UTF-8")
            } catch (_: Exception) {
                channelIdOrUrl.trim()
            }
            val clean = decoded.trim().trimEnd('/')

            var state = channelPaginationMap[clean]
                ?: channelPaginationMap[cacheKey]
                ?: channelPaginationMap.entries.firstOrNull { it.key.contains(clean) || clean.contains(it.key) }?.value

            if (state == null) {
                val fullUrl = when {
                    clean.startsWith("http://") || clean.startsWith("https://") -> clean
                    clean.startsWith("@") -> "https://www.youtube.com/$clean"
                    clean.startsWith("UC") -> "https://www.youtube.com/channel/$clean"
                    clean.contains("youtube.com/channel/") -> "https://www.youtube.com/channel/${clean.substringAfter("youtube.com/channel/")}"
                    clean.contains("youtube.com/@") -> "https://www.youtube.com/@${clean.substringAfter("youtube.com/@")}"
                    clean.contains("/channel/") -> "https://www.youtube.com/channel/${clean.substringAfter("/channel/")}"
                    clean.contains("/@") -> "https://www.youtube.com/@${clean.substringAfter("/@")}"
                    clean.startsWith("/") -> "https://www.youtube.com$clean"
                    else -> "https://www.youtube.com/channel/$clean"
                }
                val info = ChannelInfo.getInfo(youTubeService, fullUrl)
                val videoTab = info.tabs.firstOrNull { tab ->
                    tab.contentFilters.contains(ChannelTabs.VIDEOS) == true || tab.url.contains("/videos")
                } ?: info.tabs.firstOrNull() ?: return@safeExtract emptyList<VideoItem>()

                val tabInfo = ChannelTabInfo.getInfo(youTubeService, videoTab)
                state = ChannelPaginationState(videoTab, if (tabInfo.hasNextPage()) tabInfo.nextPage else null, tabInfo.hasNextPage())
                channelPaginationMap[clean] = state
                channelPaginationMap[cacheKey] = state
            }

            if (!state.hasNext || state.nextPage == null) {
                return@safeExtract emptyList<VideoItem>()
            }

            val currentNext = state.nextPage ?: return@safeExtract emptyList<VideoItem>()
            val more = ChannelTabInfo.getMoreItems(youTubeService, state.videoTab, currentNext)
            val moreVideos = more.items
                ?.filterIsInstance<StreamInfoItem>()
                ?.map { it.toVideoItem() }
                .orEmpty()

            state.hasNext = more.hasNextPage()
            state.nextPage = if (more.hasNextPage()) more.nextPage else null

            // Perbarui cache jika ada
            val cached = channelMemoryCache[clean] ?: channelMemoryCache[cacheKey]
            if (cached != null && moreVideos.isNotEmpty()) {
                val existingIds = cached.channel.videos.map { it.id }.toSet()
                val distinctNew = moreVideos.filterNot { existingIds.contains(it.id) }
                if (distinctNew.isNotEmpty()) {
                    val updatedChannel = cached.channel.copy(videos = cached.channel.videos + distinctNew)
                    val now = System.currentTimeMillis()
                    channelMemoryCache[clean] = CachedChannel(updatedChannel, now)
                    channelMemoryCache[cacheKey] = CachedChannel(updatedChannel, now)
                }
            }

            moreVideos
        }
    }

    override suspend fun getComments(videoIdOrUrl: String): Result<List<id.katube.data.model.CommentItem>> = withContext(ioDispatcher) {
        safeExtract {
            val fullUrl = if (videoIdOrUrl.startsWith("http")) {
                videoIdOrUrl
            } else {
                "https://www.youtube.com/watch?v=$videoIdOrUrl"
            }
            val info = org.schabi.newpipe.extractor.comments.CommentsInfo.getInfo(youTubeService, fullUrl)
            info.relatedItems.orEmpty().map { item ->
                val rawAvatar = item.uploaderAvatars.lastOrNull()?.url
                    ?: item.uploaderAvatars.firstOrNull()?.url
                    ?: item.thumbnails.lastOrNull()?.url
                    ?: item.thumbnails.firstOrNull()?.url
                val cleanAvatar = CommentUtils.sanitizeImageUrl(rawAvatar)
                id.katube.data.model.CommentItem(
                    id = item.commentId.orEmpty(),
                    authorName = CommentUtils.formatAuthorHandle(item.uploaderName),
                    authorAvatarUrl = cleanAvatar,
                    text = CommentUtils.cleanCommentText(item.commentText.content),
                    uploadDateText = TimeAgoUtils.format(item.uploadDate, item.textualUploadDate),
                    likeCount = if (item.likeCount > 0) item.likeCount else 0,
                )
            }
        }
    }

    override suspend fun getPlaylist(playlistIdOrUrl: String): Result<PlaylistItem> = withContext(ioDispatcher) {
        safeExtract {
            val cleanId = playlistIdOrUrl
                .substringAfter("list=")
                .substringBefore("&")
                .removePrefix("VL")
                .trim()
            val fullUrl = "https://www.youtube.com/playlist?list=$cleanId"

            val info = PlaylistInfo.getInfo(youTubeService, fullUrl)
            val playlistId = cleanId
            val videos = info.relatedItems
                ?.filterIsInstance<StreamInfoItem>()
                ?.map { it.toVideoItem() }
                .orEmpty()

            PlaylistItem(
                id = playlistId,
                url = info.url.orEmpty(),
                name = info.name.orEmpty(),
                uploaderName = info.uploaderName,
                thumbnailUrl = info.thumbnails.firstOrNull()?.url,
                streamCount = info.streamCount,
                videos = videos,
            )
        }
    }

    /**
     * Pembungkus aman untuk menangani exception extractor dan memetakannya ke KATubeException.
     */
    private inline fun <T> safeExtract(block: () -> T): Result<T> {
        return try {
            Result.success(block())
        } catch (e: ReCaptchaException) {
            Result.failure(KATubeException.RateLimit(cause = e))
        } catch (e: ContentNotAvailableException) {
            Result.failure(KATubeException.ContentUnavailable(cause = e))
        } catch (e: IOException) {
            Result.failure(KATubeException.NetworkError(cause = e))
        } catch (e: ExtractionException) {
            Result.failure(KATubeException.ParsingError(cause = e))
        } catch (e: Exception) {
            Result.failure(KATubeException.Unknown(message = e.message ?: "Terjadi kesalahan", cause = e))
        }
    }

    private fun StreamInfoItem.toVideoItem(): VideoItem {
        val safeUrl = url.orEmpty()
        val videoId = if (safeUrl.contains("v=")) {
            safeUrl.substringAfter("v=").substringBefore("&")
        } else {
            safeUrl.substringAfterLast("/")
        }
        val isLiveStream = streamType == StreamType.LIVE_STREAM || streamType == StreamType.AUDIO_LIVE_STREAM
        val isShortItem = try {
            isShortFormContent || safeUrl.contains("/shorts/", ignoreCase = true)
        } catch (_: Exception) {
            safeUrl.contains("/shorts/", ignoreCase = true)
        }
        return VideoItem(
            id = videoId,
            url = safeUrl,
            title = name.orEmpty(),
            uploaderName = uploaderName.orEmpty(),
            uploaderAvatarUrl = uploaderAvatars?.lastOrNull()?.url ?: uploaderAvatars?.firstOrNull()?.url,
            uploaderUrl = uploaderUrl,
            durationSeconds = if (isLiveStream) 0L else duration,
            isLive = isLiveStream,
            rawDurationText = if (isLiveStream) "LIVE" else if (isShortItem && duration <= 0L) "Short" else null,
            isShort = isShortItem,
            viewCount = viewCount,
            uploadDateText = TimeAgoUtils.format(uploadDate, textualUploadDate),
            thumbnailUrl = thumbnails?.lastOrNull()?.url
                ?: thumbnails?.firstOrNull()?.url
                ?: if (videoId.isNotEmpty()) "https://i.ytimg.com/vi/$videoId/hqdefault.jpg" else null,
        )
    }

    private fun ChannelInfoItem.toChannelItem(): ChannelItem {
        val rawUrl = url.orEmpty().trim()
        val channelId = when {
            rawUrl.contains("/channel/") -> rawUrl.substringAfter("/channel/").substringBefore("?").substringBefore("/")
            rawUrl.contains("/@") -> "@" + rawUrl.substringAfter("/@").substringBefore("?").substringBefore("/")
            else -> rawUrl.substringAfterLast("/").substringBefore("?")
        }.ifEmpty { name.orEmpty() }
        val rawAvatar = thumbnails?.lastOrNull()?.url ?: thumbnails?.firstOrNull()?.url
        val cleanAvatar = CommentUtils.sanitizeImageUrl(rawAvatar)
        return ChannelItem(
            id = channelId,
            url = rawUrl.ifEmpty { "https://www.youtube.com/channel/$channelId" },
            name = name.orEmpty(),
            avatarUrl = cleanAvatar,
            subscriberCount = subscriberCount,
            description = description?.takeIf { it.isNotBlank() },
            isVerified = isVerified,
            streamCount = streamCount,
        )
    }
}
