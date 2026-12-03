package id.katube

import id.katube.data.model.ChannelItem
import id.katube.data.model.VideoItem
import id.katube.ui.home.HomeCandidateSource
import id.katube.ui.home.HomeRecommendationEngine
import id.katube.ui.home.HomeRefreshPolicy
import id.katube.ui.home.TaggedHomeCandidate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeRecommendationEngineTest {

    @Test
    fun `full albums and compilations are filtered while single songs remain`() {
        val fullAlbum = VideoItem(
            id = "album000001",
            url = "https://www.youtube.com/watch?v=album000001",
            title = "Full Album Dewa 19 Lagu Terbaik Sepanjang Masa",
            uploaderName = "Musik Kenangan",
            durationSeconds = 3600L,
        )
        val multiSongCompilation = VideoItem(
            id = "comp0000002",
            url = "https://www.youtube.com/watch?v=comp0000002",
            title = "20 Lagu Pop Indonesia Santai Menemani Kerja",
            uploaderName = "Musik Santai",
            durationSeconds = 2900L,
        )
        val longMusicVideo = VideoItem(
            id = "long0000003",
            url = "https://www.youtube.com/watch?v=long0000003",
            title = "Musik Lofi Santai 1 Jam Pengantar Tidur",
            uploaderName = "Lofi ID",
            durationSeconds = 3605L,
        )
        val singleSong = VideoItem(
            id = "single00004",
            url = "https://www.youtube.com/watch?v=single00004",
            title = "Bernadya - Untungnya, Hidup Harus Tetap Berjalan (Official Music Video)",
            uploaderName = "Bernadya",
            durationSeconds = 245L,
        )
        val singleRemix = VideoItem(
            id = "remix000005",
            url = "https://www.youtube.com/watch?v=remix000005",
            title = "DJ Slow Remix Viral Terbaru 2026",
            uploaderName = "DJ Studio",
            durationSeconds = 230L,
        )

        assertTrue(HomeRecommendationEngine.isFullAlbumOrCompilation(fullAlbum))
        assertTrue(HomeRecommendationEngine.isFullAlbumOrCompilation(multiSongCompilation))
        assertTrue(HomeRecommendationEngine.isFullAlbumOrCompilation(longMusicVideo))
        assertFalse(HomeRecommendationEngine.isFullAlbumOrCompilation(singleSong))
        assertFalse(HomeRecommendationEngine.isFullAlbumOrCompilation(singleRemix))
    }

    @Test
    fun `home prioritizes fresh activity-matched genre videos and minimizes mixes`() {
        val history = listOf(
            VideoItem(
                id = "hist0000001",
                url = "https://www.youtube.com/watch?v=hist0000001",
                title = "Denny Caknan - Sigar (Official Live)",
                uploaderName = "Denny Caknan",
                durationSeconds = 310L,
            ),
            VideoItem(
                id = "hist0000002",
                url = "https://www.youtube.com/watch?v=hist0000002",
                title = "Lagu Dangdut Koplo Adella Terbaru",
                uploaderName = "OM Adella",
                durationSeconds = 340L,
            ),
        )
        val profile = HomeRecommendationEngine.buildInterestProfile(
            watchHistory = history,
            subscribedChannels = listOf(
                ChannelItem(id = "UC123", url = "https://youtube.com/c/dc", name = "Denny Caknan")
            ),
        )

        assertTrue(profile.genreScores.containsKey("DANGDUT_KOPLO"))
        assertTrue(profile.recentSeedIds.contains("hist0000001"))

        val singles = (1..15).map { idx ->
            val vidId = String.format("vid%08d", idx)
            val isOnGenreFresh = idx == 15
            val isStaleOffTopic = idx == 1
            TaggedHomeCandidate(
                video = VideoItem(
                    id = vidId,
                    url = "https://www.youtube.com/watch?v=$vidId",
                    title = if (isOnGenreFresh) "Denny Caknan - Rilis Terbaru Koplo 2026"
                    else if (isStaleOffTopic) "Berita Ekonomi Lama 2020"
                    else "Video Dangdut Koplo $idx",
                    uploaderName = if (isOnGenreFresh) "Denny Caknan" else if (isStaleOffTopic) "Berita Channel" else "OM Adella $idx",
                    durationSeconds = 260L,
                    uploadDateText = if (isOnGenreFresh) "2 jam yang lalu" else if (isStaleOffTopic) "4 tahun yang lalu" else "2 hari yang lalu",
                ),
                source = if (isStaleOffTopic) HomeCandidateSource.GENERIC else HomeCandidateSource.WATCH_NEXT_RELATED,
            )
        }
        val mixes = (1..4).map { idx ->
            val mixId = String.format("mixvid000%02d", idx)
            TaggedHomeCandidate(
                video = VideoItem(
                    id = mixId,
                    url = "https://www.youtube.com/watch?v=$mixId&list=RD$mixId",
                    title = "Mix - Musik Koplo $idx",
                    uploaderName = "YouTube Mix",
                    isMix = true,
                    playlistId = "RD$mixId",
                ),
                source = HomeCandidateSource.HOME_PERSONAL,
            )
        }
        val albumCandidate = TaggedHomeCandidate(
            video = VideoItem(
                id = "album999999",
                url = "https://www.youtube.com/watch?v=album999999",
                title = "Full Album Dangdut Koplo 1 Jam Nonstop",
                uploaderName = "Album Official",
                durationSeconds = 3700L,
            ),
            source = HomeCandidateSource.HOME_PERSONAL,
        )

        val result = HomeRecommendationEngine.assemblePersonalizedFeed(
            candidates = singles + mixes + albumCandidate,
            profile = profile,
            category = "Semua",
            maxMixCards = 1,
        )

        // Tidak boleh ada full album di hasil akhir
        assertTrue(result.none { it.id == "album999999" })
        // Kartu Mix diminimalkan maksimal 1 dan tidak di posisi paling atas
        assertEquals(1, result.count { it.isMix })
        assertFalse(result.first().isMix)
        // Video paling relevan & terbaru berada di posisi paling atas
        assertEquals("vid00000015", result.first().id)
        // Video lama & tidak sesuai minat di posisi paling bawah di antara singles
        val staleIdx = result.indexOfFirst { it.id == "vid00000001" }
        val freshIdx = result.indexOfFirst { it.id == "vid00000015" }
        assertTrue(freshIdx < staleIdx)
    }

    @Test
    fun `live category keeps only active live streams and prioritizes affinity plus viewers`() {
        val staleVod = VideoItem(
            id = "vod00000001",
            url = "https://www.youtube.com/watch?v=vod00000001",
            title = "Highlight Berita Kemarin",
            uploaderName = "TV Berita",
            durationSeconds = 620L,
            isLive = false,
            viewCount = 900_000L,
        )
        val radioLiveNonstop = VideoItem(
            id = "live0000002",
            url = "https://www.youtube.com/watch?v=live0000002",
            title = "LIVE 24 JAM NONSTOP - Lagu Pop Santai",
            uploaderName = "Radio Musik Indo",
            durationSeconds = 0L,
            isLive = true,
            rawDurationText = "LIVE",
            viewCount = 450L,
        )
        val popularNewsLive = VideoItem(
            id = "live0000003",
            url = "https://www.youtube.com/watch?v=live0000003",
            title = "LIVE STREAMING KOMPASTV 24 JAM",
            uploaderName = "KompasTV",
            durationSeconds = 0L,
            isLive = true,
            rawDurationText = "LIVE",
            viewCount = 3_200L,
        )
        val mixItem = VideoItem(
            id = "RDmixlive01",
            url = "https://www.youtube.com/watch?v=live0000002&list=RDmixlive01",
            title = "Mix - Radio Musik Indo",
            uploaderName = "YouTube Mix",
            isMix = true,
            isLive = true,
            playlistId = "RDmixlive01",
        )

        val sanitized = HomeRecommendationEngine.sanitizeHomeVideos(
            videos = listOf(staleVod, radioLiveNonstop, popularNewsLive, mixItem),
            category = "Live/Siaran Langsung",
            maxMixCards = 0,
        )
        assertEquals(listOf("live0000002", "live0000003"), sanitized.map { it.id })

        val assembledDefault = HomeRecommendationEngine.assembleLiveStreamsFeed(
            candidates = listOf(staleVod, radioLiveNonstop, popularNewsLive, mixItem),
            profile = null,
        )
        assertEquals(listOf("live0000003", "live0000002"), assembledDefault.map { it.id })
    }

    @Test
    fun `home semua blends newest single videos live streams and mixes while keeping newest first`() {
        val history = listOf(
            VideoItem(
                id = "seed0000001",
                url = "https://www.youtube.com/watch?v=seed0000001",
                title = "Tutorial Android Terbaru",
                uploaderName = "Tech ID",
                durationSeconds = 420L,
            )
        )
        val profile = HomeRecommendationEngine.buildInterestProfile(history, emptyList())

        val newestSingle = TaggedHomeCandidate(
            video = VideoItem(
                id = "fresh000001",
                url = "https://www.youtube.com/watch?v=fresh000001",
                title = "Update Review Android Terbaru 2026",
                uploaderName = "Tech ID",
                durationSeconds = 360L,
                uploadDateText = "1 jam yang lalu",
            ),
            source = HomeCandidateSource.GENRE_FRESH_SEARCH,
        )
        val oldHomePersonal = TaggedHomeCandidate(
            video = VideoItem(
                id = "stale000002",
                url = "https://www.youtube.com/watch?v=stale000002",
                title = "Tutorial Android Lama 2022",
                uploaderName = "Tech ID",
                durationSeconds = 360L,
                uploadDateText = "3 tahun yang lalu",
            ),
            source = HomeCandidateSource.HOME_PERSONAL,
        )
        val fillerSingles = (3..12).map { idx ->
            TaggedHomeCandidate(
                video = VideoItem(
                    id = String.format("fill%07d", idx),
                    url = "https://www.youtube.com/watch?v=fill000000$idx",
                    title = "Video Terbaru Hari Ini $idx",
                    uploaderName = "Creator $idx",
                    durationSeconds = 280L,
                    uploadDateText = "5 jam yang lalu",
                ),
                source = HomeCandidateSource.HOME_PERSONAL,
            )
        }
        val liveStreams = (1..2).map { idx ->
            TaggedHomeCandidate(
                video = VideoItem(
                    id = String.format("liveh%06d", idx),
                    url = "https://www.youtube.com/watch?v=liveh00000$idx",
                    title = "LIVE STREAMING NONSTOP $idx",
                    uploaderName = "Live Channel $idx",
                    isLive = true,
                    rawDurationText = "LIVE",
                    viewCount = (1000L * idx),
                ),
                source = HomeCandidateSource.GENRE_FRESH_SEARCH,
            )
        }
        val mixes = (1..2).map { idx ->
            TaggedHomeCandidate(
                video = VideoItem(
                    id = String.format("mixh%07d", idx),
                    url = "https://www.youtube.com/watch?v=mixh000000$idx&list=RDmixh000000$idx",
                    title = "Mix - Tech & Music $idx",
                    uploaderName = "YouTube Mix",
                    isMix = true,
                    playlistId = "RDmixh000000$idx",
                ),
                source = HomeCandidateSource.WATCH_NEXT_RELATED,
            )
        }

        val feed = HomeRecommendationEngine.assemblePersonalizedFeed(
            candidates = listOf(oldHomePersonal, newestSingle) + fillerSingles + liveStreams + mixes,
            profile = profile,
            category = "Semua",
            maxMixCards = 3,
            maxLiveCards = 3,
        )

        assertTrue("Beranda harus berisi single video terbaru", feed.any { !it.isLive && !it.isMix })
        assertTrue("Beranda harus menyertakan video live streaming", feed.any { it.isLive })
        assertTrue("Beranda harus menyertakan kartu Mix", feed.any { it.isMix })
        assertEquals("Video paling baru harus mengalahkan video lama di posisi atas", "fresh000001", feed.first().id)
        val freshPos = feed.indexOfFirst { it.id == "fresh000001" }
        val stalePos = feed.indexOfFirst { it.id == "stale000002" }
        assertTrue(freshPos < stalePos)
    }

    @Test
    fun `home excludes all YouTube Shorts across sanitizeHomeVideos and assemblePersonalizedFeed`() {
        val regularVideo = VideoItem(
            id = "regvideo001",
            url = "https://www.youtube.com/watch?v=regvideo001",
            title = "Review Gadget Terbaru 2026",
            uploaderName = "Gadget ID",
            durationSeconds = 620L,
            uploadDateText = "2 jam yang lalu",
        )
        val shortByFlag = VideoItem(
            id = "shflag00001",
            url = "https://www.youtube.com/watch?v=shflag00001",
            title = "Unboxing Kilat",
            uploaderName = "Tech Short",
            durationSeconds = 30L,
            isShort = true,
        )
        val shortByUrl = VideoItem(
            id = "shurl000002",
            url = "https://www.youtube.com/shorts/shurl000002",
            title = "Tips Koding Cepat",
            uploaderName = "Dev ID",
            durationSeconds = 55L,
        )
        val shortByReel = VideoItem(
            id = "shreel00003",
            url = "https://www.youtube.com/watch?v=shreel00003",
            title = "Potongan Lucu",
            uploaderName = "YouTube Short",
            durationSeconds = 60L,
            rawDurationText = "Short",
        )
        val shortByHashtag = VideoItem(
            id = "shtag000004",
            url = "https://www.youtube.com/watch?v=shtag000004",
            title = "Daily Vlog #Shorts",
            uploaderName = "Vlog Channel",
            durationSeconds = 40L,
        )

        val sanitizedAll = HomeRecommendationEngine.sanitizeHomeVideos(
            videos = listOf(shortByFlag, regularVideo, shortByUrl, shortByReel, shortByHashtag),
            category = "Semua",
        )
        assertEquals(listOf("regvideo001"), sanitizedAll.map { it.id })

        val sanitizedCategory = HomeRecommendationEngine.sanitizeHomeVideos(
            videos = listOf(shortByFlag, shortByUrl, shortByHashtag, regularVideo),
            category = "Teknologi",
        )
        assertEquals(listOf("regvideo001"), sanitizedCategory.map { it.id })

        val profile = HomeRecommendationEngine.buildInterestProfile(emptyList(), emptyList())
        val personalized = HomeRecommendationEngine.assemblePersonalizedFeed(
            candidates = listOf(
                TaggedHomeCandidate(shortByFlag, HomeCandidateSource.HOME_PERSONAL),
                TaggedHomeCandidate(shortByUrl, HomeCandidateSource.SUBSCRIPTION_FEED),
                TaggedHomeCandidate(shortByReel, HomeCandidateSource.HOME_PERSONAL),
                TaggedHomeCandidate(shortByHashtag, HomeCandidateSource.GENRE_FRESH_SEARCH),
                TaggedHomeCandidate(regularVideo, HomeCandidateSource.GENERIC),
            ),
            profile = profile,
            category = "Semua",
        )
        assertEquals(listOf("regvideo001"), personalized.map { it.id })
    }

    @Test
    fun `home excludes subscribed channels old videos and previously shown videos`() {
        val subs = listOf(
            ChannelItem(
                id = "UCsubChannel01",
                url = "https://www.youtube.com/channel/UCsubChannel01",
                name = "Channel Langgananku",
            )
        )
        val excludedKeys = HomeRecommendationEngine.buildExcludedChannelKeys(subs)
        val profile = HomeRecommendationEngine.buildInterestProfile(
            watchHistory = emptyList(),
            subscribedChannels = emptyList(),
            includeUploaderQueries = false,
        )

        val subscribedVideo = TaggedHomeCandidate(
            video = VideoItem(
                id = "subvid00001",
                url = "https://www.youtube.com/watch?v=subvid00001",
                title = "Upload Terbaru Langganan",
                uploaderName = "Channel Langgananku",
                uploaderUrl = "https://www.youtube.com/channel/UCsubChannel01",
                durationSeconds = 300L,
                uploadDateText = "30 menit yang lalu",
            ),
            source = HomeCandidateSource.HOME_PERSONAL,
        )
        val oldVideo = TaggedHomeCandidate(
            video = VideoItem(
                id = "oldvid00002",
                url = "https://www.youtube.com/watch?v=oldvid00002",
                title = "Video Lama Banget",
                uploaderName = "Creator Lain",
                durationSeconds = 400L,
                uploadDateText = "2 tahun yang lalu",
            ),
            source = HomeCandidateSource.HOME_PERSONAL,
        )
        val seenFreshVideo = TaggedHomeCandidate(
            video = VideoItem(
                id = "seenvid0003",
                url = "https://www.youtube.com/watch?v=seenvid0003",
                title = "Video Yang Sudah Pernah Tampil",
                uploaderName = "Creator A",
                durationSeconds = 320L,
                uploadDateText = "1 jam yang lalu",
            ),
            source = HomeCandidateSource.GENRE_FRESH_SEARCH,
        )
        val unseenFreshVideos = (1..8).map { idx ->
            TaggedHomeCandidate(
                video = VideoItem(
                    id = String.format("freshnew%03d", idx),
                    url = "https://www.youtube.com/watch?v=freshnew00$idx",
                    title = "Video Baru Non Subscribe $idx",
                    uploaderName = "Creator Baru $idx",
                    durationSeconds = 260L,
                    uploadDateText = "${idx + 1} jam yang lalu",
                ),
                source = HomeCandidateSource.GENRE_FRESH_SEARCH,
            )
        }

        val feed = HomeRecommendationEngine.assemblePersonalizedFeed(
            candidates = listOf(subscribedVideo, oldVideo, seenFreshVideo) + unseenFreshVideos,
            profile = profile,
            category = "Semua",
            maxMixCards = 0,
            maxLiveCards = 0,
            excludedChannelKeys = excludedKeys,
            maxAgeDays = 14,
            previouslyShownIds = setOf("seenvid0003"),
        )

        assertTrue("Channel subscribe tidak boleh masuk Beranda", feed.none { it.id == "subvid00001" })
        assertTrue("Video lama tidak boleh masuk Beranda saat stok baru cukup", feed.none { it.id == "oldvid00002" })
        assertTrue("Video yang sudah tampil tidak boleh mendominasi ulang", feed.none { it.id == "seenvid0003" })
        assertEquals(8, feed.size)
        assertEquals("freshnew001", feed.first().id)

        val sanitized = HomeRecommendationEngine.sanitizeHomeVideos(
            videos = listOf(subscribedVideo.video, oldVideo.video, unseenFreshVideos.first().video),
            category = "Semua",
            maxMixCards = 0,
            maxLiveCards = 0,
            excludedChannelKeys = excludedKeys,
            maxAgeDays = 14,
        )
        assertEquals(listOf("freshnew001"), sanitized.map { it.id })
    }

    @Test
    fun `home feed does not auto refresh once loaded unless user explicitly refreshes`() {
        val freshAgeMs = 10 * 60 * 1000L
        val oldCacheAgeMs = HomeRefreshPolicy.COLD_START_CACHE_TTL_MS + 60_000L

        assertFalse(
            "Kategori yang sudah tampil di sesi ini tidak boleh auto-refresh sendiri",
            HomeRefreshPolicy.shouldAutoRefreshOnLoad(
                isExplicitRefresh = false,
                wasLoadedInSession = true,
                hasCachedContent = true,
                cacheAgeMs = oldCacheAgeMs,
            ),
        )
        assertFalse(
            "Cache segar saat cold start tidak perlu auto-refresh diam-diam",
            HomeRefreshPolicy.shouldAutoRefreshOnLoad(
                isExplicitRefresh = false,
                wasLoadedInSession = false,
                hasCachedContent = true,
                cacheAgeMs = freshAgeMs,
            ),
        )
        assertTrue(
            "Cache lama (>4 jam) saat pertama buka aplikasi boleh disegarkan",
            HomeRefreshPolicy.shouldAutoRefreshOnLoad(
                isExplicitRefresh = false,
                wasLoadedInSession = false,
                hasCachedContent = true,
                cacheAgeMs = oldCacheAgeMs,
            ),
        )
        assertTrue(
            "Cache kosong tetap harus memuat feed",
            HomeRefreshPolicy.shouldAutoRefreshOnLoad(
                isExplicitRefresh = false,
                wasLoadedInSession = true,
                hasCachedContent = false,
                cacheAgeMs = 0L,
            ),
        )
        assertTrue(
            "Aksi refresh manual pengguna harus selalu memuat ulang Beranda",
            HomeRefreshPolicy.shouldAutoRefreshOnLoad(
                isExplicitRefresh = true,
                wasLoadedInSession = true,
                hasCachedContent = true,
                cacheAgeMs = 1_000L,
            ),
        )
    }
}
