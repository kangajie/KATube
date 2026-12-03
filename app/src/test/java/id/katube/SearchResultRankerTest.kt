package id.katube

import id.katube.data.model.ChannelItem
import id.katube.data.model.VideoItem
import id.katube.ui.search.SearchResultRanker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchResultRankerTest {

    private fun video(
        id: String,
        title: String,
        uploadDateText: String? = null,
        uploaderName: String = "Channel A",
        uploaderAvatarUrl: String? = null,
        isLive: Boolean = false,
        isMix: Boolean = false,
    ) = VideoItem(
        id = id,
        url = "https://www.youtube.com/watch?v=$id",
        title = title,
        uploaderName = uploaderName,
        uploaderAvatarUrl = uploaderAvatarUrl,
        uploadDateText = uploadDateText,
        isLive = isLive,
        isMix = isMix,
    )

    @Test
    fun newestMatchingTitleVideosComeBeforeOlderMatchingVideos() {
        val oldPopular = video("old1", "DJ Religi Full Bass Enak", "4 tahun yang lalu")
        val weekOld = video("wk1", "DJ Religi Sholawat Merdu", "2 minggu yang lalu")
        val freshHour = video("hr1", "DJ Religi Terbaru 2026 Full Bass", "3 jam yang lalu")
        val freshDay = video("dy1", "DJ Sholawat Religi Penyejuk Hati", "1 hari yang lalu")

        val ranked = SearchResultRanker.mergeAndRankNewest(
            newestVideos = listOf(freshHour, freshDay),
            relevantVideos = listOf(oldPopular, weekOld, freshDay),
            query = "dj religi",
        )

        assertEquals(listOf("hr1", "dy1", "wk1", "old1"), ranked.map { it.id })
    }

    @Test
    fun unrelatedRecentSpamDoesNotBeatRelatedNewVideos() {
        val spamMin = video("spam1", "Vlog Masak Nasi Goreng Spesial", "1 menit yang lalu")
        val relatedHour = video("rel1", "DJ Religi Full Bass Remix", "2 jam yang lalu")
        val partialMin = video("part1", "Lagu Religi Akustik Tenang", "5 menit yang lalu")

        val ranked = SearchResultRanker.mergeAndRankNewest(
            newestVideos = listOf(spamMin, partialMin, relatedHour),
            relevantVideos = emptyList(),
            query = "dj religi",
        )

        assertEquals(listOf("rel1", "part1", "spam1"), ranked.map { it.id })
    }

    @Test
    fun temporalHintInQueryDoesNotPenalizeNewestVideoWithoutWordTerbaru() {
        val newestNoTerbaru = video("new1", "DJ Religi Sholawat Full Bass 2026", "45 menit yang lalu")
        val oldLiteralTerbaru = video("old2", "DJ Religi Terbaru 2022", "4 tahun yang lalu")

        val ranked = SearchResultRanker.mergeAndRankNewest(
            newestVideos = listOf(newestNoTerbaru),
            relevantVideos = listOf(oldLiteralTerbaru),
            query = "dj religi terbaru",
        )

        assertEquals(listOf("new1", "old2"), ranked.map { it.id })
    }

    @Test
    fun mergesMetadataAcrossFeedsAndPushesMixToBottom() {
        val fromNewest = video("v1", "Kajian Malam Jumat", uploadDateText = "1 jam yang lalu", uploaderAvatarUrl = null)
        val fromRelevant = video("v1", "Kajian Malam Jumat", uploadDateText = null, uploaderAvatarUrl = "https://img/avatar.jpg")
        val mixItem = video("RDv1", "Mix - Kajian Malam Jumat", uploadDateText = "Mix", isMix = true)
        val olderVideo = video("v2", "Kajian Malam Jumat Lengkap", uploadDateText = "2 hari yang lalu")

        val ranked = SearchResultRanker.mergeAndRankNewest(
            newestVideos = listOf(fromNewest),
            relevantVideos = listOf(mixItem, fromRelevant, olderVideo),
            query = "kajian malam jumat",
        )

        assertEquals(listOf("v1", "v2", "RDv1"), ranked.map { it.id })
        assertEquals("https://img/avatar.jpg", ranked.first().uploaderAvatarUrl)
        assertEquals("1 jam yang lalu", ranked.first().uploadDateText)
    }

    @Test
    fun liveStreamMatchingTitleRanksAtTopAndAgeParsesEnglishAndIndo() {
        assertEquals(0L, SearchResultRanker.estimateUploadAgeSeconds(null, isLive = true))
        assertTrue(
            SearchResultRanker.estimateUploadAgeSeconds("5 menit yang lalu") <
                SearchResultRanker.estimateUploadAgeSeconds("3 jam yang lalu")
        )
        assertTrue(
            SearchResultRanker.estimateUploadAgeSeconds("3 jam yang lalu") <
                SearchResultRanker.estimateUploadAgeSeconds("1 hari yang lalu")
        )
        assertTrue(
            SearchResultRanker.estimateUploadAgeSeconds("1 hari yang lalu") <
                SearchResultRanker.estimateUploadAgeSeconds("2 minggu yang lalu")
        )
        assertTrue(
            SearchResultRanker.estimateUploadAgeSeconds("2 minggu yang lalu") <
                SearchResultRanker.estimateUploadAgeSeconds("1 bulan yang lalu")
        )
        assertTrue(
            SearchResultRanker.estimateUploadAgeSeconds("1 bulan yang lalu") <
                SearchResultRanker.estimateUploadAgeSeconds("1 tahun yang lalu")
        )
        assertTrue(
            SearchResultRanker.estimateUploadAgeSeconds("15 minutes ago") <
                SearchResultRanker.estimateUploadAgeSeconds("2 jam yang lalu")
        )
        assertTrue(
            SearchResultRanker.estimateUploadAgeSeconds("3 hari yang lalu") <
                SearchResultRanker.estimateUploadAgeSeconds("2023-05-01")
        )
    }

    @Test
    fun newestUploaderCombinedMatchAndLiveStreamsRankAtTopOverOlderTitleMatches() {
        val liveNow = video(
            id = "live1",
            title = "LIVE TIMNAS INDONESIA VS JEPANG",
            uploadDateText = "Sedang Live",
            uploaderName = "RCTI Sports",
            isLive = true,
        )
        val newChannelCombined = video(
            id = "new1",
            title = "Highlights Timnas Indonesia vs Jepang",
            uploadDateText = "2 jam yang lalu",
            uploaderName = "KompasTV",
        )
        val oldTitleMatch = video(
            id = "old1",
            title = "KompasTV Timnas Indonesia vs Jepang 2020",
            uploadDateText = "4 tahun yang lalu",
            uploaderName = "Arsip Bola",
        )

        val ranked = SearchResultRanker.mergeAndRankNewest(
            newestVideos = listOf(newChannelCombined),
            relevantVideos = listOf(oldTitleMatch),
            query = "kompastv timnas indonesia",
            liveVideos = listOf(liveNow),
        )

        // live1 (sedang live + 2/3 token cocok) & new1 (2 jam, cocok uploader+judul) mengalahkan old1 (4 tahun)
        assertEquals(listOf("live1", "new1", "old1"), ranked.map { it.id })

        val matchingLive = SearchResultRanker.mergeAndRankNewest(
            newestVideos = listOf(newChannelCombined),
            relevantVideos = listOf(oldTitleMatch),
            query = "timnas indonesia",
            liveVideos = listOf(liveNow),
        )
        assertEquals("live1", matchingLive.first().id)
    }

    @Test
    fun channelRankingAndHeaderFilteringAvoidIrrelevantChannelClutter() {
        val exactChannel = ChannelItem(
            id = "UC001",
            url = "https://www.youtube.com/@GadgetIn",
            name = "Gadget Tips Pro",
            subscriberCount = 1_200_000L,
        )
        val partialChannel = ChannelItem(
            id = "UC002",
            url = "https://www.youtube.com/@TipsHarian",
            name = "Tips Harian",
            subscriberCount = 500_000L,
        )
        val unrelatedChannel = ChannelItem(
            id = "UC003",
            url = "https://www.youtube.com/@GamingDaily",
            name = "Gaming Daily",
            subscriberCount = 9_000_000L,
        )

        val rankedForChannelSearch = SearchResultRanker.rankChannels(
            listOf(unrelatedChannel, partialChannel, exactChannel),
            "gadget tips",
        )
        assertEquals(listOf("UC001", "UC002", "UC003"), rankedForChannelSearch.map { it.id })

        val headerChannelsForChannelSearch = SearchResultRanker.filterExactMatchedHeaderChannels(
            rankedForChannelSearch,
            "gadget tips",
        )
        assertEquals(listOf("UC001"), headerChannelsForChannelSearch.map { it.id })

        // Searching a pure video topic should not push unrelated channels above videos in Semua tab
        val headerChannelsForTopicSearch = SearchResultRanker.filterExactMatchedHeaderChannels(
            rankedForChannelSearch,
            "cara servis amplifier mati total",
        )
        assertTrue(headerChannelsForTopicSearch.isEmpty())
    }

    @Test
    fun sortVideosNewestFirstPlacesLiveAndNewestUploadsFirst() {
        val older = video("old", "Video Lama", "2 bulan yang lalu")
        val recentA = video("recA", "Video Baru A", "3 jam yang lalu")
        val recentB = video("recB", "Video Baru B", "3 jam yang lalu")
        val live = video("lv", "Live Sekarang", null, isLive = true)

        val sorted = SearchResultRanker.sortVideosNewestFirst(listOf(older, recentA, recentB, live))
        assertEquals(listOf("lv", "recA", "recB", "old"), sorted.map { it.id })
    }
}
