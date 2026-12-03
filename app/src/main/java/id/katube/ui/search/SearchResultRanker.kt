package id.katube.ui.search

import id.katube.core.util.TimeAgoUtils
import id.katube.data.model.ChannelItem
import id.katube.data.model.VideoItem
import java.time.Year

/**
 * Penggabung & pengurut hasil pencarian video agar posisi teratas menampilkan
 * video terbaru yang benar-benar terkait dengan judul/kata kunci yang dicari user.
 */
object SearchResultRanker {

    private val TEMPORAL_HINTS = setOf(
        "terbaru", "terkini", "latest", "newest", "new", "baru",
        "update", "hari", "ini", "sekarang", "today",
    )

    private val RELATIVE_TIME_REGEX = Regex(
        """(\d+)\s+(detik|seconds?|sec|menit|minutes?|mins?|jam|hours?|hrs?|hari|days?|minggu|weeks?|bulan|months?|tahun|years?)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val YEAR_ONLY_REGEX = Regex("""\b(20[0-3]\d)\b""")

    private val NON_ALNUM_REGEX = Regex("""[^a-z0-9]+""")

    private data class ScoredVideo(
        val video: VideoItem,
        val tier: Int,
        val estimatedAgeSeconds: Long,
        val exactPhraseInTitle: Boolean,
        val rawMatchedCount: Int,
        val newestOrderIndex: Int,
        val relevantOrderIndex: Int,
    )

    /**
     * Menggabungkan kandidat dari hasil `Terbaru` (YouTube Upload Date) dan hasil `Relevan`,
     * melakukan deduplikasi sambil mempertahankan metadata terlengkap, lalu mengurutkan
     * berdasarkan tingkat kecocokan judul + kebaruan waktu upload.
     */
    fun mergeAndRankNewest(
        newestVideos: List<VideoItem>,
        relevantVideos: List<VideoItem>,
        query: String,
        liveVideos: List<VideoItem> = emptyList(),
    ): List<VideoItem> {
        if (newestVideos.isEmpty() && relevantVideos.isEmpty() && liveVideos.isEmpty()) return emptyList()

        val mergedMap = linkedMapOf<String, Triple<VideoItem, Int, Int>>()

        // Prioritaskan metadata live stream aktif bersama video terbaru
        (liveVideos + newestVideos).forEachIndexed { index, item ->
            val key = item.id.ifBlank { item.url }
            if (key.isBlank()) return@forEachIndexed
            val existing = mergedMap[key]
            if (existing == null) {
                mergedMap[key] = Triple(item, index, Int.MAX_VALUE)
            } else {
                mergedMap[key] = Triple(
                    mergeVideoMetadata(existing.first, item),
                    minOf(existing.second, index),
                    existing.third,
                )
            }
        }

        relevantVideos.forEachIndexed { index, item ->
            val key = item.id.ifBlank { item.url }
            if (key.isBlank()) return@forEachIndexed
            val existing = mergedMap[key]
            if (existing == null) {
                mergedMap[key] = Triple(item, Int.MAX_VALUE, index)
            } else {
                mergedMap[key] = Triple(
                    mergeVideoMetadata(existing.first, item),
                    existing.second,
                    minOf(existing.third, index),
                )
            }
        }

        val rawTokens = normalizeWords(query)
        val coreTokens = rawTokens.filterNot { it in TEMPORAL_HINTS }.ifEmpty { rawTokens }
        val corePhrase = coreTokens.joinToString(" ")

        return mergedMap.values
            .map { (video, newestIdx, relevantIdx) ->
                scoreVideo(
                    video = video,
                    rawTokens = rawTokens,
                    coreTokens = coreTokens,
                    corePhrase = corePhrase,
                    newestOrderIndex = newestIdx,
                    relevantOrderIndex = relevantIdx,
                )
            }
            .sortedWith(
                compareByDescending<ScoredVideo> { it.tier }
                    .thenBy { it.estimatedAgeSeconds }
                    .thenByDescending { it.video.isLive }
                    .thenByDescending { it.exactPhraseInTitle }
                    .thenByDescending { it.rawMatchedCount }
                    .thenBy { it.newestOrderIndex }
                    .thenBy { it.relevantOrderIndex }
            )
            .map { it.video }
    }

    private fun scoreVideo(
        video: VideoItem,
        rawTokens: List<String>,
        coreTokens: List<String>,
        corePhrase: String,
        newestOrderIndex: Int,
        relevantOrderIndex: Int,
    ): ScoredVideo {
        val isMixEntry = video.isMix || (video.playlistId != null && !video.isPureSingleVideo())
        val ageSeconds = estimateUploadAgeSeconds(video.uploadDateText, video.isLive)

        if (isMixEntry) {
            return ScoredVideo(
                video = video,
                tier = -1,
                estimatedAgeSeconds = ageSeconds,
                exactPhraseInTitle = false,
                rawMatchedCount = 0,
                newestOrderIndex = newestOrderIndex,
                relevantOrderIndex = relevantOrderIndex,
            )
        }

        val titleWordList = normalizeWords(video.title)
        val titleWords = titleWordList.toSet()
        val uploaderWords = normalizeWords(video.uploaderName).toSet()
        val combinedWords = titleWords + uploaderWords
        val titleNorm = titleWordList.joinToString(" ")

        if (coreTokens.isEmpty()) {
            return ScoredVideo(
                video = video,
                tier = 3,
                estimatedAgeSeconds = ageSeconds,
                exactPhraseInTitle = false,
                rawMatchedCount = 0,
                newestOrderIndex = newestOrderIndex,
                relevantOrderIndex = relevantOrderIndex,
            )
        }

        val matchedInTitle = coreTokens.count { token ->
            titleWords.any { word -> tokenMatchesWord(token, word) }
        }
        val matchedInCombined = coreTokens.count { token ->
            combinedWords.any { word -> tokenMatchesWord(token, word) }
        }
        val rawMatchedCount = rawTokens.count { token ->
            titleWords.any { word -> tokenMatchesWord(token, word) }
        }
        val exactPhraseInTitle = corePhrase.isNotEmpty() && titleNorm.contains(corePhrase)

        val tier = when {
            matchedInCombined == coreTokens.size -> 2
            coreTokens.size >= 3 && matchedInTitle * 3 >= coreTokens.size * 2 -> 2
            matchedInCombined > 0 -> 1
            else -> 0
        }

        return ScoredVideo(
            video = video,
            tier = tier,
            estimatedAgeSeconds = ageSeconds,
            exactPhraseInTitle = exactPhraseInTitle,
            rawMatchedCount = rawMatchedCount,
            newestOrderIndex = newestOrderIndex,
            relevantOrderIndex = relevantOrderIndex,
        )
    }

    /**
     * Mengurutkan daftar channel agar kecocokan nama/@handle paling akurat berada di atas,
     * diikuti jumlah subscriber tertinggi.
     */
    fun rankChannels(channels: List<ChannelItem>, query: String): List<ChannelItem> {
        if (channels.isEmpty()) return emptyList()
        val rawTokens = normalizeWords(query)
        val coreTokens = rawTokens.filterNot { it in TEMPORAL_HINTS }.ifEmpty { rawTokens }
        val cleanQuery = coreTokens.joinToString(" ")

        return channels
            .filter { it.name.isNotBlank() && (it.id.isNotBlank() || it.url.isNotBlank()) }
            .distinctBy { it.id.lowercase().ifBlank { it.url.lowercase() } }
            .sortedWith(
                compareByDescending<ChannelItem> { ch ->
                    channelMatchTier(ch, coreTokens, cleanQuery)
                }.thenByDescending { it.subscriberCount }
                    .thenByDescending { it.streamCount }
            )
    }

    /**
     * Menyaring channel untuk ditampilkan di bagian atas tab "Semua" HANYA jika nama/handle
     * benar-benar cocok dengan kata kunci pencarian (agar pencarian topik video tidak rancu).
     */
    fun filterExactMatchedHeaderChannels(channels: List<ChannelItem>, query: String): List<ChannelItem> {
        val rawTokens = normalizeWords(query)
        val coreTokens = rawTokens.filterNot { it in TEMPORAL_HINTS }.ifEmpty { rawTokens }
        if (coreTokens.isEmpty()) return emptyList()
        val cleanQuery = coreTokens.joinToString(" ")
        return rankChannels(channels, query)
            .filter { channelMatchTier(it, coreTokens, cleanQuery) >= 2 }
            .take(2)
    }

    private fun channelMatchTier(channel: ChannelItem, coreTokens: List<String>, cleanQuery: String): Int {
        if (coreTokens.isEmpty()) return 0
        val nameWords = normalizeWords(channel.name)
        val urlWords = normalizeWords(channel.url)
        val nameNorm = nameWords.joinToString(" ")
        val combinedWords = (nameWords + urlWords).toSet()

        if (cleanQuery.isNotEmpty() && (nameNorm == cleanQuery || nameNorm.contains(cleanQuery))) {
            return 3
        }
        val matchedAll = coreTokens.all { token -> combinedWords.any { w -> tokenMatchesWord(token, w) } }
        if (matchedAll) return 2
        val matchedAny = coreTokens.any { token -> combinedWords.any { w -> tokenMatchesWord(token, w) } }
        return if (matchedAny) 1 else 0
    }

    /**
     * Mengurutkan daftar video dari terbaru (Live di atas, lalu waktu upload paling baru)
     * sembari mempertahankan urutan asli saat selisih waktu setara.
     */
    fun sortVideosNewestFirst(videos: List<VideoItem>): List<VideoItem> {
        if (videos.size <= 1) return videos
        return videos.withIndex()
            .sortedWith(
                compareBy<IndexedValue<VideoItem>> { estimateUploadAgeSeconds(it.value.uploadDateText, it.value.isLive) }
                    .thenByDescending { it.value.isLive }
                    .thenBy { it.index }
            )
            .map { it.value }
    }

    /**
     * Mengestimasi umur video dalam detik dari teks tanggal upload (semakin kecil = semakin baru).
     * Mengembalikan [Long.MAX_VALUE] jika tidak ada informasi waktu upload.
     */
    fun estimateUploadAgeSeconds(uploadDateText: String?, isLive: Boolean = false): Long {
        if (isLive) return 0L
        val raw = uploadDateText?.trim().orEmpty()
        if (raw.isEmpty() || raw.equals("mix", ignoreCase = true)) return Long.MAX_VALUE

        val lower = raw.lowercase()
        if (lower.contains("sedang live") || lower.contains("sedang berlangsung") || lower == "live") {
            return 0L
        }
        if (lower.contains("dijadwalkan") || lower.contains("akan tayang") || lower.contains("upcoming")) {
            return Long.MAX_VALUE
        }
        if (lower == "baru saja" || lower == "just now") {
            return 15L
        }
        if (lower == "hari ini" || lower == "today") {
            return 12L * 3600L
        }
        if (lower == "kemarin" || lower == "yesterday") {
            return 86_400L
        }

        parseRelativeTimeToSeconds(raw)?.let { return it }

        // Coba konversi tanggal standar (misal "2026-11-28" atau "Nov 28, 2026") lewat TimeAgoUtils
        val normalized = TimeAgoUtils.formatFromRawText(raw)
        if (normalized.isNotBlank() && !normalized.equals(raw, ignoreCase = true)) {
            if (normalized.equals("Baru saja", ignoreCase = true)) return 15L
            parseRelativeTimeToSeconds(normalized)?.let { return it }
        }

        val yearMatch = YEAR_ONLY_REGEX.find(raw)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (yearMatch != null) {
            val currentYear = Year.now().value
            val yearDiff = (currentYear - yearMatch).coerceAtLeast(1)
            return yearDiff * 365L * 86_400L
        }

        return Long.MAX_VALUE
    }

    private fun parseRelativeTimeToSeconds(text: String): Long? {
        val match = RELATIVE_TIME_REGEX.find(text) ?: return null
        val count = match.groupValues.getOrNull(1)?.toLongOrNull()?.coerceAtLeast(0L) ?: return null
        val unit = match.groupValues.getOrNull(2)?.lowercase().orEmpty()
        return when {
            unit == "detik" || unit == "sec" || unit.startsWith("second") -> count
            unit == "menit" || unit == "min" || unit == "mins" || unit.startsWith("minute") -> count * 60L
            unit == "jam" || unit == "hr" || unit == "hrs" || unit.startsWith("hour") -> count * 3_600L
            unit == "hari" || unit.startsWith("day") -> count * 86_400L
            unit == "minggu" || unit.startsWith("week") -> count * 7L * 86_400L
            unit == "bulan" || unit.startsWith("month") -> count * 30L * 86_400L
            unit == "tahun" || unit.startsWith("year") -> count * 365L * 86_400L
            else -> null
        }
    }

    private fun normalizeWords(text: String): List<String> {
        return NON_ALNUM_REGEX.replace(text.lowercase(), " ")
            .trim()
            .split(' ')
            .filter { it.isNotBlank() }
    }

    private fun tokenMatchesWord(token: String, word: String): Boolean {
        if (word == token) return true
        return when {
            token.length >= 3 -> word.contains(token)
            token.length == 2 -> word.startsWith(token)
            else -> false
        }
    }

    private fun mergeVideoMetadata(primary: VideoItem, secondary: VideoItem): VideoItem {
        val bestDate = primary.uploadDateText?.takeIf { it.isNotBlank() }
            ?: secondary.uploadDateText?.takeIf { it.isNotBlank() }
        val bestAvatar = primary.uploaderAvatarUrl?.takeIf { it.isNotBlank() }
            ?: secondary.uploaderAvatarUrl?.takeIf { it.isNotBlank() }
        val bestUploaderUrl = primary.uploaderUrl?.takeIf { it.isNotBlank() }
            ?: secondary.uploaderUrl?.takeIf { it.isNotBlank() }
        val bestThumb = primary.thumbnailUrl?.takeIf { it.isNotBlank() }
            ?: secondary.thumbnailUrl?.takeIf { it.isNotBlank() }
        val bestUploader = if (primary.uploaderName.isNotBlank() && primary.uploaderName != "YouTube") {
            primary.uploaderName
        } else {
            secondary.uploaderName.ifBlank { primary.uploaderName }
        }
        return primary.copy(
            uploaderName = bestUploader,
            uploaderAvatarUrl = bestAvatar,
            uploaderUrl = bestUploaderUrl,
            thumbnailUrl = bestThumb,
            durationSeconds = if (primary.durationSeconds > 0L) primary.durationSeconds else secondary.durationSeconds,
            viewCount = if (primary.viewCount > 0L) primary.viewCount else secondary.viewCount,
            uploadDateText = bestDate,
            isLive = primary.isLive || secondary.isLive,
            rawDurationText = primary.rawDurationText ?: secondary.rawDurationText,
            isShort = primary.isShort || secondary.isShort,
        )
    }
}
