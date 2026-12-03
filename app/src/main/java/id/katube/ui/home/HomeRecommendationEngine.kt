package id.katube.ui.home

import id.katube.data.model.ChannelItem
import id.katube.data.model.VideoItem
import id.katube.ui.search.SearchResultRanker

enum class HomeCandidateSource(val priorityScore: Int) {
    GENRE_FRESH_SEARCH(350),
    WATCH_NEXT_RELATED(300),
    HOME_PERSONAL(240),
    SUBSCRIPTION_FEED(180),
    GENERIC(120),
}

data class TaggedHomeCandidate(
    val video: VideoItem,
    val source: HomeCandidateSource,
)

data class GenreProfile(
    val id: String,
    val keywords: List<String>,
    val freshQueries: List<String>,
)

data class UserInterestProfile(
    val watchedIds: Set<String>,
    val veryRecentWatchedIds: Set<String>,
    val recentSeedIds: List<String>,
    val channelWeights: Map<String, Int>,
    val genreScores: Map<String, Int>,
    val topKeywords: List<String>,
    val freshSearchQueries: List<String>,
) {
    val hasActivity: Boolean
        get() = watchedIds.isNotEmpty() || channelWeights.isNotEmpty() || genreScores.isNotEmpty()
}

/**
 * Mesin rekomendasi Beranda berbasis aktivitas akun YouTube pengguna:
 * - Mendeteksi genre, artis/channel, dan topik dominan dari riwayat tontonan & langganan
 * - Memprioritaskan video terkait yang masih baru/terbaru
 * - Meminimalkan kartu Mix di Beranda agar didominasi video single
 * - Menyingkirkan video full album / kompilasi berdurasi panjang
 */
object HomeRecommendationEngine {

    private val GENRES = listOf(
        GenreProfile(
            id = "POP_ID",
            keywords = listOf(
                "pop", "galau", "akustik", "acoustic", "indie", "lirik", "official music video",
                "music video", "lagu indonesia", "noah", "tulus", "mahalini", "tiara", "lyodra",
                "dewa 19", "sheila on 7", "juicy luicy", "bernadya", "hindia", "feast", "nadin",
                "raisa", "afgan", "rossa", "judika", "rizky febian", "yura yunita", "fiersa"
            ),
            freshQueries = listOf(
                "lagu pop indonesia terbaru 2026 official",
                "musik indonesia rilis terbaru official video"
            )
        ),
        GenreProfile(
            id = "DANGDUT_KOPLO",
            keywords = listOf(
                "dangdut", "koplo", "campursari", "jawa", "ambyar", "adella", "pallapa",
                "denny caknan", "happy asmara", "guyon waton", "ndarboy", "niken",
                "difarina", "silvy", "aftershine", "masdddho", "gilga", "om adella"
            ),
            freshQueries = listOf(
                "lagu dangdut koplo terbaru official",
                "musik jawa pop koplo terbaru rilis"
            )
        ),
        GenreProfile(
            id = "DJ_REMIX",
            keywords = listOf(
                "dj", "remix", "jedag", "slow bass", "breakbeat", "funkot", "full bass",
                "clubbing", "tiktok viral", "slowed", "mashup"
            ),
            freshQueries = listOf(
                "lagu dj remix viral terbaru single",
                "musik remix terbaru 2026"
            )
        ),
        GenreProfile(
            id = "RELIGI",
            keywords = listOf(
                "sholawat", "qosidah", "hadroh", "azzahir", "habib syech", "ai khodijah",
                "kajian", "ceramah", "ustadz", "ngaji", "murottal", "islami", "nasyid"
            ),
            freshQueries = listOf(
                "sholawat religi islami terbaru",
                "kajian islami singkat terbaru"
            )
        ),
        GenreProfile(
            id = "BARAT_KPOP",
            keywords = listOf(
                "vevo", "billboard", "kpop", "k-pop", "bts", "blackpink", "aespa",
                "newjeans", "ive", "jpop", "j-pop", "anime", "ost", "english song"
            ),
            freshQueries = listOf(
                "new music video official release 2026",
                "lagu barat hits terbaru official video"
            )
        ),
        GenreProfile(
            id = "GAMING",
            keywords = listOf(
                "gaming", "gameplay", "mobile legends", "mlbb", "free fire", "pubg",
                "roblox", "minecraft", "valorant", "genshin", "mabar", "esports", "windah"
            ),
            freshQueries = listOf(
                "gaming indonesia terbaru hari ini",
                "gameplay seru indonesia terbaru"
            )
        ),
        GenreProfile(
            id = "TEKNOLOGI_OPREK",
            keywords = listOf(
                "tutorial", "oprek", "android", "coding", "review", "gadget", "smartphone",
                "laptop", "rakit", "elektronik", "servo", "arduino", "esp32", "servis",
                "modifikasi", "motor", "mobil", "otomotif", "diy", "amplifier", "speaker"
            ),
            freshQueries = listOf(
                "review gadget teknologi tutorial terbaru indonesia",
                "tutorial oprek elektronik servis terbaru"
            )
        ),
        GenreProfile(
            id = "BERITA_OLAHRAGA",
            keywords = listOf(
                "berita", "news", "breaking", "timnas", "sepak bola", "liga", "highlight",
                "motogp", "kompas", "cnn", "metro", "tribun", "olahraga"
            ),
            freshQueries = listOf(
                "berita terkini hari ini indonesia",
                "highlight olahraga timnas terbaru"
            )
        ),
        GenreProfile(
            id = "PODCAST_HIBURAN",
            keywords = listOf(
                "podcast", "close the door", "deddy", "horor", "misteri", "kisah nyata",
                "komedi", "stand up", "vlog", "kuliner", "travel", "mukbang"
            ),
            freshQueries = listOf(
                "podcast hiburan vlog terbaru indonesia",
                "komedi horor terbaru indonesia"
            )
        ),
    )

    private val STOPWORDS = setOf(
        "official", "video", "music", "audio", "lyric", "lyrics", "lirik", "lagu",
        "terbaru", "2024", "2025", "2026", "hd", "4k", "full", "cover", "live",
        "ft", "feat", "with", "the", "and", "for", "you", "yang", "dan", "ini",
        "itu", "dari", "untuk", "pada", "dengan", "di", "ke", "oleh", "youtube",
        "channel", "episode", "part", "eps", "shorts", "short", "mix", "remix",
        "viral", "hits", "best", "top", "new", "single", "version", "mv", "visualizer"
    )

    private val EXPLICIT_ALBUM_PATTERNS = listOf(
        "full album", "fullalbum", "album penuh", "album lengkap", "complete album",
        "entire album", "kompilasi", "compilation", "kumpulan lagu", "kumpulan musik",
        "kumpulan hits", "koleksi lagu", "daftar lagu", "tracklist", "best of",
        "discography", "diskografi", "nonstop", "non-stop", "jam nonstop",
        "pilihan terbaik", "lagu pilihan", "deretan lagu", "megamix", "mixtape",
        "full concert", "konser penuh", "full live", "medley", "lagu nostalgia full",
        "playlist lagu", "music playlist", "playlist santai", "sleep music",
        "relaxing music", "study music", "musik pengantar tidur", "all songs"
    )

    private val MUSIC_CONTEXT_WORDS = listOf(
        "lagu", "song", "musik", "music", "album", "hits", "cover", "dj", "remix",
        "koplo", "dangdut", "akustik", "acoustic", "lofi", "lo-fi", "karaoke",
        "instrumental", "terbaik", "terpopuler", "enak", "santai", "galau",
        "slow rock", "live session", "medley", "mashup", "chord", "lirik", "pop", "jazz"
    )

    private val LONG_NON_ALBUM_EXCEPTIONS = listOf(
        "podcast", "interview", "wawancara", "talkshow", "berita", "news",
        "gameplay", "gaming", "mabar", "tutorial", "review", "unboxing",
        "vlog", "film", "movie", "kajian", "ceramah", "sejarah", "dokumenter"
    )

    private val HOUR_PATTERN = Regex("""\b(\d+)\s*(jam|hours?|hrs?)\b""")
    private val SONG_COUNT_PATTERN = Regex("""\b([3-9]|[1-9]\d+)\s*(lagu|songs?|tracks?|hits)\b""")

    /**
     * Mengembalikan true jika video adalah full album, kompilasi, atau marathon lagu panjang
     * sehingga harus disingkirkan dari Beranda single video.
     */
    fun isFullAlbumOrCompilation(video: VideoItem): Boolean {
        val titleLower = video.title.lowercase()
        val uploaderLower = video.uploaderName.lowercase()
        val combined = "$titleLower $uploaderLower"

        if (EXPLICIT_ALBUM_PATTERNS.any { titleLower.contains(it) }) {
            return true
        }
        if (SONG_COUNT_PATTERN.containsMatchIn(titleLower)) {
            return true
        }

        val effectiveDuration = if (video.durationSeconds > 0L) {
            video.durationSeconds
        } else {
            parseRawDurationSeconds(video.rawDurationText)
        }

        if (HOUR_PATTERN.containsMatchIn(titleLower)) {
            val looksMusic = MUSIC_CONTEXT_WORDS.any { combined.contains(it) } ||
                titleLower.contains("santai") || titleLower.contains("tidur") ||
                titleLower.contains("kerja") || titleLower.contains("relax")
            if (looksMusic || effectiveDuration >= 1200L) {
                return true
            }
        }

        if (!video.isLive && !video.isMix && effectiveDuration >= 900L) {
            val isMusicOrCompilation = MUSIC_CONTEXT_WORDS.any { combined.contains(it) }
            if (isMusicOrCompilation) return true

            val isKnownLongNonAlbum = LONG_NON_ALBUM_EXCEPTIONS.any { combined.contains(it) }
            if (!isKnownLongNonAlbum && effectiveDuration >= 1800L &&
                (titleLower.contains("|") || titleLower.contains("full"))
            ) {
                return true
            }
        }

        return false
    }

    fun parseRawDurationSeconds(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        val clean = raw.trim()
        if (clean.equals("LIVE", ignoreCase = true) || clean.equals("Short", ignoreCase = true)) {
            return 0L
        }
        val parts = clean.split(":").mapNotNull { it.trim().toLongOrNull() }
        return when (parts.size) {
            3 -> parts[0] * 3600L + parts[1] * 60L + parts[2]
            2 -> parts[0] * 60L + parts[1]
            1 -> parts[0]
            else -> 0L
        }
    }

    fun calculateFreshnessScore(
        uploadDateText: String?,
        title: String = "",
        isLive: Boolean = false,
    ): Int {
        if (isLive) return 1050

        val text = uploadDateText?.lowercase().orEmpty()
        val firstNum = Regex("""(\d+)""").find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val ageScore = when {
            text.contains("live") || text.contains("sedang berlangsung") -> 1050
            text.contains("baru saja") || text.contains("just now") ||
                text.contains("detik") || text.contains("second") ||
                text.contains("menit") || text.contains("minute") -> 1000
            text.contains("jam") || text.contains("hour") -> {
                val num = firstNum ?: 1
                (985 - (num * 2)).coerceAtLeast(935)
            }
            text.contains("hari") || text.contains("day") -> {
                val num = firstNum ?: 1
                (920 - (num * 25)).coerceAtLeast(680)
            }
            text.contains("minggu") || text.contains("week") -> {
                val num = firstNum ?: 1
                (600 - (num * 45)).coerceAtLeast(380)
            }
            text.contains("bulan") || text.contains("month") -> {
                val num = firstNum ?: 1
                (220 - (num * 40)).coerceAtLeast(-220)
            }
            text.contains("tahun") || text.contains("year") -> {
                val num = firstNum ?: 1
                (-400 - (num * 120)).coerceAtLeast(-1200)
            }
            Regex("""\b20(1\d|2[0-5])\b""").containsMatchIn(text) -> -420
            else -> -80
        }

        val lowerTitle = title.lowercase()
        val releaseAdjustment = when {
            lowerTitle.contains("2026") ||
                lowerTitle.contains("terbaru") ||
                lowerTitle.contains("hari ini") ||
                lowerTitle.contains("new release") -> 80
            Regex("""\b20(1\d|2[0-3])\b""").containsMatchIn(lowerTitle) -> -180
            else -> 0
        }
        return ageScore + releaseAdjustment
    }

    /**
     * Membangun kumpulan identitas channel yang di-subscribe (ID, slug URL, dan nama channel)
     * agar seluruh video hasil langganan tidak ditampilkan di Beranda.
     */
    fun buildExcludedChannelKeys(
        subscribedChannels: List<ChannelItem>,
        subscriptionFeed: List<VideoItem> = emptyList(),
    ): Set<String> {
        val keys = HashSet<String>()
        for (ch in subscribedChannels) {
            extractChannelKeyVariants(id = ch.id, url = ch.url, name = ch.name).forEach { keys.add(it) }
        }
        for (vid in subscriptionFeed) {
            extractChannelKeyVariants(id = null, url = vid.uploaderUrl, name = vid.uploaderName).forEach { keys.add(it) }
        }
        return keys
    }

    fun isFromExcludedChannel(video: VideoItem, excludedChannelKeys: Set<String>): Boolean {
        if (excludedChannelKeys.isEmpty()) return false
        val variants = extractChannelKeyVariants(id = null, url = video.uploaderUrl, name = video.uploaderName)
        return variants.any { it in excludedChannelKeys }
    }

    private fun extractChannelKeyVariants(id: String?, url: String?, name: String?): List<String> {
        val out = mutableListOf<String>()
        val cleanId = id?.trim()?.lowercase().orEmpty()
        if (cleanId.isNotBlank() && cleanId.startsWith("uc")) {
            out.add("id:$cleanId")
        }
        val cleanUrl = url?.trim()?.substringBefore("?")?.substringBefore("#")?.trimEnd('/')?.lowercase().orEmpty()
        if (cleanUrl.isNotBlank()) {
            val ucMatch = Regex("""/channel/(uc[a-z0-9_-]+)""").find(cleanUrl)?.groupValues?.getOrNull(1)
            if (!ucMatch.isNullOrBlank()) {
                out.add("id:$ucMatch")
            }
            val handleMatch = Regex("""youtube\.com/(@[^/]+|c/[^/]+|user/[^/]+)""").find(cleanUrl)?.groupValues?.getOrNull(1)
            if (!handleMatch.isNullOrBlank()) {
                out.add("slug:$handleMatch")
            }
        }
        val cleanName = name?.trim()?.lowercase().orEmpty()
        if (cleanName.isNotBlank() &&
            cleanName != "youtube" &&
            cleanName != "youtube mix" &&
            cleanName != "mix"
        ) {
            out.add("name:$cleanName")
        }
        return out
    }

    /**
     * Memastikan video termasuk unggahan baru (dalam batas hari tertentu), bukan video arsip lama.
     */
    fun isFreshForHomeFeed(video: VideoItem, maxAgeDays: Int = 14): Boolean {
        if (video.isLive) return true
        val ageSec = SearchResultRanker.estimateUploadAgeSeconds(video.uploadDateText, isLive = false)
        if (ageSec == Long.MAX_VALUE) return false
        return ageSec <= maxAgeDays.toLong() * 86_400L
    }

    /**
     * Membangun profil minat pengguna dari riwayat tontonan (lokal & akun YouTube)
     * serta daftar channel yang di-subscribe (opsional).
     */
    fun buildInterestProfile(
        watchHistory: List<VideoItem>,
        subscribedChannels: List<ChannelItem>,
        includeUploaderQueries: Boolean = true,
    ): UserInterestProfile {
        val validHistory = watchHistory
            .filter { it.id.isNotBlank() && !it.isMix }
            .distinctBy { it.id }
            .take(40)

        val watchedIds = validHistory.map { it.id }.toSet()
        val veryRecentWatchedIds = validHistory.take(15).map { it.id }.toSet()
        val recentSeedIds = validHistory
            .map { it.id }
            .filter { it.length == 11 && !it.startsWith("RD") && !it.startsWith("PL") }
            .take(5)

        val channelWeights = mutableMapOf<String, Int>()
        val genreScores = mutableMapOf<String, Int>()
        val keywordScores = mutableMapOf<String, Int>()
        val displayUploaders = mutableListOf<String>()

        validHistory.forEachIndexed { index, item ->
            val recencyWeight = ((validHistory.size - index).coerceAtLeast(1) / 3) + 2
            val cleanUploader = item.uploaderName.trim()
            if (cleanUploader.isNotBlank() &&
                !cleanUploader.equals("YouTube", ignoreCase = true) &&
                !cleanUploader.equals("YouTube Mix", ignoreCase = true)
            ) {
                val key = cleanUploader.lowercase()
                channelWeights[key] = (channelWeights[key] ?: 0) + recencyWeight
                if (index < 12 && displayUploaders.none { it.equals(cleanUploader, ignoreCase = true) }) {
                    displayUploaders.add(cleanUploader)
                }
            }

            val combinedText = "${item.title} $cleanUploader".lowercase()
            for (genre in GENRES) {
                val hits = genre.keywords.count { combinedText.contains(it) }
                if (hits > 0) {
                    genreScores[genre.id] = (genreScores[genre.id] ?: 0) + (hits * recencyWeight)
                }
            }

            if (index < 18) {
                extractTokens("${item.title} $cleanUploader").forEach { token ->
                    keywordScores[token] = (keywordScores[token] ?: 0) + recencyWeight
                }
            }
        }

        for (ch in subscribedChannels) {
            val cleanName = ch.name.trim()
            if (cleanName.isNotBlank()) {
                val key = cleanName.lowercase()
                channelWeights[key] = (channelWeights[key] ?: 0) + 10
                val lower = cleanName.lowercase()
                for (genre in GENRES) {
                    val hits = genre.keywords.count { lower.contains(it) }
                    if (hits > 0) {
                        genreScores[genre.id] = (genreScores[genre.id] ?: 0) + (hits * 4)
                    }
                }
            }
        }

        val topKeywords = keywordScores.entries
            .sortedByDescending { it.value }
            .map { it.key }
            .take(8)

        val topGenreProfiles = genreScores.entries
            .sortedByDescending { it.value }
            .mapNotNull { entry -> GENRES.find { it.id == entry.key } }

        val freshQueries = mutableListOf<String>()
        if (includeUploaderQueries) {
            displayUploaders.take(3).forEach { uploader ->
                freshQueries.add("$uploader terbaru official")
            }
        }
        topGenreProfiles.take(3).forEach { genre ->
            freshQueries.addAll(genre.freshQueries)
        }
        if (topKeywords.isNotEmpty()) {
            freshQueries.add("${topKeywords.take(2).joinToString(" ")} terbaru")
        }
        if (freshQueries.isEmpty()) {
            freshQueries.addAll(
                listOf(
                    "video musik single indonesia terbaru official",
                    "video populer terbaru indonesia hari ini"
                )
            )
        }

        return UserInterestProfile(
            watchedIds = watchedIds,
            veryRecentWatchedIds = veryRecentWatchedIds,
            recentSeedIds = recentSeedIds,
            channelWeights = channelWeights,
            genreScores = genreScores,
            topKeywords = topKeywords,
            freshSearchQueries = freshQueries.distinct().take(8),
        )
    }

    /**
     * Membersihkan daftar video cache agar tetap bebas full album serta menjaga komposisi
     * single video terbaru, siaran live streaming, dan kartu Mix di Beranda.
     */
    fun sanitizeHomeVideos(
        videos: List<VideoItem>,
        category: String,
        maxMixCards: Int = 3,
        maxLiveCards: Int = 3,
        excludedChannelKeys: Set<String> = emptySet(),
        maxAgeDays: Int? = null,
        previouslyShownIds: Set<String> = emptySet(),
    ): List<VideoItem> {
        val baseFiltered = videos.distinctBy { it.id }.filter {
            it.id.isNotBlank() &&
                !it.isShortVideo() &&
                !isFromExcludedChannel(it, excludedChannelKeys)
        }
        if (category == "Live/Siaran Langsung") {
            return baseFiltered.filter { it.isLive && !it.isMix }
        }
        val lives = if (category == "Semua" && maxLiveCards > 0) {
            baseFiltered.filter { it.isLive && !it.isMix }.take(maxLiveCards)
        } else {
            emptyList()
        }
        val mixes = if (category == "Semua" && maxMixCards > 0) {
            baseFiltered.filter { it.isMix && !it.playlistId.orEmpty().startsWith("PL", ignoreCase = true) }
                .take(maxMixCards)
        } else {
            emptyList()
        }
        val rawSingles = baseFiltered.filter {
            !it.isLive &&
                !it.isMix &&
                !it.id.startsWith("RD") &&
                it.playlistId == null &&
                !isFullAlbumOrCompilation(it)
        }
        val freshSingles = if (maxAgeDays != null) {
            filterByMaxAgeWithGracefulFallback(rawSingles, maxAgeDays)
        } else {
            rawSingles
        }
        val orderedSingles = if (previouslyShownIds.isNotEmpty()) {
            val unseen = freshSingles.filter { it.id !in previouslyShownIds }
            val seen = freshSingles.filter { it.id in previouslyShownIds }
            unseen + seen
        } else {
            freshSingles
        }
        if (category != "Semua") {
            return orderedSingles.ifEmpty {
                baseFiltered.filter { !it.isLive && !it.isMix && !isFullAlbumOrCompilation(it) && (maxAgeDays == null || isFreshForHomeFeed(it, maxAgeDays)) }
            }
        }
        return weaveHomeContent(orderedSingles, lives, mixes)
    }

    private fun filterByMaxAgeWithGracefulFallback(singles: List<VideoItem>, maxAgeDays: Int): List<VideoItem> {
        if (singles.isEmpty()) return emptyList()
        val maxSec = maxAgeDays.toLong() * 86_400L
        val maxGraceSec = maxOf(30L, maxAgeDays.toLong()) * 86_400L

        val strictFresh = singles.filter { v ->
            val age = SearchResultRanker.estimateUploadAgeSeconds(v.uploadDateText, isLive = false)
            age != Long.MAX_VALUE && age <= maxSec
        }
        if (strictFresh.size >= 4) return strictFresh

        val graceFresh = singles.filter { v ->
            val age = SearchResultRanker.estimateUploadAgeSeconds(v.uploadDateText, isLive = false)
            age != Long.MAX_VALUE && age <= maxGraceSec
        }
        if (graceFresh.size >= 4) return graceFresh

        // Jika stok ber-tanggal tipis, boleh sertakan yg belum ada teks tanggal daripada video berbulan/bertahun lalu
        val undated = singles.filter { v ->
            SearchResultRanker.estimateUploadAgeSeconds(v.uploadDateText, isLive = false) == Long.MAX_VALUE
        }
        return (graceFresh + undated).distinctBy { it.id }
    }

    /**
     * Menyaring, menilai relevansi aktivitas, dan mendiversifikasi daftar siaran langsung aktif
     * agar tab Live/Siaran Langsung hanya menampilkan streaming yang benar-benar sedang live.
     */
    fun assembleLiveStreamsFeed(
        candidates: List<VideoItem>,
        profile: UserInterestProfile? = null,
        excludedChannelKeys: Set<String> = emptySet(),
        previouslyShownIds: Set<String> = emptySet(),
    ): List<VideoItem> {
        val activeLive = candidates
            .filter {
                it.id.isNotBlank() &&
                    it.isLive &&
                    !it.isMix &&
                    !it.isShortVideo() &&
                    !isFromExcludedChannel(it, excludedChannelKeys)
            }
            .distinctBy { it.id }

        if (activeLive.isEmpty()) return emptyList()

        val sorted = activeLive.sortedWith(
            compareByDescending<VideoItem> { video ->
                var affinity = if (video.id in previouslyShownIds) -300 else 0
                if (profile != null && profile.hasActivity) {
                    val uploaderLower = video.uploaderName.trim().lowercase()
                    if (profile.channelWeights.containsKey(uploaderLower)) {
                        affinity += 500
                    }
                    val combined = "${video.title.lowercase()} $uploaderLower"
                    if (profile.topKeywords.any { combined.contains(it) }) {
                        affinity += 250
                    }
                }
                affinity
            }.thenByDescending { it.viewCount }
        )

        return diversifyTopUploaders(sorted)
    }

    /**
     * Memfilter, menilai relevansi aktivitas + kebaruan tinggi, menyingkirkan full album,
     * serta menggabungkan video single terbaru dengan siaran live streaming dan Mix di Beranda.
     */
    fun assemblePersonalizedFeed(
        candidates: List<TaggedHomeCandidate>,
        profile: UserInterestProfile,
        category: String,
        maxMixCards: Int = 3,
        maxLiveCards: Int = 3,
        excludedChannelKeys: Set<String> = emptySet(),
        maxAgeDays: Int? = null,
        previouslyShownIds: Set<String> = emptySet(),
    ): List<VideoItem> {
        // Deduplikasi dengan mempertahankan skor sumber tertinggi
        val bestById = linkedMapOf<String, TaggedHomeCandidate>()
        for (candidate in candidates) {
            val vid = candidate.video
            if (vid.id.isBlank() || vid.isShortVideo()) continue
            if (isFromExcludedChannel(vid, excludedChannelKeys)) continue
            val existing = bestById[vid.id]
            if (existing == null || candidate.source.priorityScore > existing.source.priorityScore) {
                bestById[vid.id] = candidate
            }
        }

        val allUnique = bestById.values.toList()

        val chosenLives = if (category == "Semua" && maxLiveCards > 0) {
            assembleLiveStreamsFeed(
                candidates = allUnique.map { it.video }.filter { it.isLive && !it.isMix },
                profile = profile,
                excludedChannelKeys = excludedChannelKeys,
                previouslyShownIds = previouslyShownIds,
            ).take(maxLiveCards)
        } else {
            emptyList()
        }

        val chosenMixes = if (category == "Semua" && maxMixCards > 0) {
            allUnique
                .filter { it.video.isMix && !it.video.playlistId.orEmpty().startsWith("PL", ignoreCase = true) }
                .distinctBy { it.video.id }
                .sortedByDescending { tagged ->
                    scoreCandidateForProfile(tagged.video, tagged.source, profile, previouslyShownIds)
                }
                .map { it.video }
                .take(maxMixCards)
        } else {
            emptyList()
        }

        val rawSingles = allUnique.filter {
            !it.video.isLive &&
                !it.video.isMix &&
                !it.video.id.startsWith("RD") &&
                it.video.playlistId == null &&
                !it.video.title.startsWith("Mix -", ignoreCase = true) &&
                !it.video.title.startsWith("Mix –", ignoreCase = true) &&
                !isFullAlbumOrCompilation(it.video)
        }

        val freshCandidates = if (maxAgeDays != null) {
            val allowedIds = filterByMaxAgeWithGracefulFallback(rawSingles.map { it.video }, maxAgeDays)
                .map { it.id }
                .toHashSet()
            rawSingles.filter { it.video.id in allowedIds }
        } else {
            rawSingles
        }

        // Hindari mengulang video yang baru saja ditonton atau sudah tampil di Beranda sebelumnya
        val freshPool = freshCandidates.filter { it.video.id !in profile.veryRecentWatchedIds }
        val baseSingles = if (freshPool.size >= 8) freshPool else freshCandidates

        val unseenPool = if (previouslyShownIds.isNotEmpty()) {
            baseSingles.filter { it.video.id !in previouslyShownIds }
        } else {
            baseSingles
        }
        val workingSingles = if (unseenPool.size >= 8) unseenPool else baseSingles

        val scoredSingles = workingSingles.map { tagged ->
            val video = tagged.video
            val score = scoreCandidateForProfile(video, tagged.source, profile, previouslyShownIds)
            val freshness = calculateFreshnessScore(video.uploadDateText, video.title, video.isLive)
            Triple(video, score, freshness)
        }.sortedWith(
            compareByDescending<Triple<VideoItem, Int, Int>> { it.second }
                .thenByDescending { it.third }
                .thenByDescending { it.first.viewCount }
        ).map { it.first }

        val diversifiedSingles = diversifyTopUploaders(scoredSingles)

        return if (category == "Semua") {
            weaveHomeContent(diversifiedSingles, chosenLives, chosenMixes)
        } else {
            diversifiedSingles
        }
    }

    private fun scoreCandidateForProfile(
        video: VideoItem,
        source: HomeCandidateSource,
        profile: UserInterestProfile,
        previouslyShownIds: Set<String> = emptySet(),
    ): Int {
        val freshness = calculateFreshnessScore(video.uploadDateText, video.title, video.isLive)
        var score = source.priorityScore + ((freshness * 1.25).toInt())

        if (video.id in profile.watchedIds) {
            score -= 350
        }
        if (video.id in previouslyShownIds) {
            score -= 900
        }

        val uploaderLower = video.uploaderName.trim().lowercase()
        val titleLower = video.title.lowercase()
        val combined = "$titleLower $uploaderLower"

        var activityMatches = 0

        val channelWeight = profile.channelWeights[uploaderLower]
        if (channelWeight != null) {
            score += (channelWeight * 30).coerceIn(140, 420)
            activityMatches++
        }

        if (profile.genreScores.isNotEmpty()) {
            var genreBonus = 0
            for (genre in GENRES) {
                val userGenreScore = profile.genreScores[genre.id] ?: continue
                if (genre.keywords.any { combined.contains(it) }) {
                    genreBonus += (userGenreScore * 12).coerceIn(140, 340)
                    activityMatches++
                }
            }
            score += genreBonus.coerceAtMost(480)
        }

        if (profile.topKeywords.isNotEmpty()) {
            val kwHits = profile.topKeywords.count { combined.contains(it) }
            if (kwHits > 0) {
                score += (kwHits * 120).coerceAtMost(360)
                activityMatches++
            }
        }

        if (profile.hasActivity && activityMatches == 0 && source == HomeCandidateSource.GENERIC) {
            score -= 180
        }

        return score
    }

    private fun diversifyTopUploaders(videos: List<VideoItem>): List<VideoItem> {
        if (videos.size <= 6) return videos
        val remaining = videos.toMutableList()
        val result = mutableListOf<VideoItem>()
        val recentUploaders = ArrayDeque<String>()

        while (remaining.isNotEmpty()) {
            val pickIndex = if (result.size < 24) {
                val preferred = remaining.indexOfFirst { v ->
                    val up = v.uploaderName.trim().lowercase()
                    up.isBlank() || recentUploaders.count { it == up } == 0
                }
                if (preferred >= 0) preferred else 0
            } else {
                0
            }
            val chosen = remaining.removeAt(pickIndex)
            result.add(chosen)
            val up = chosen.uploaderName.trim().lowercase()
            if (up.isNotBlank()) {
                recentUploaders.addLast(up)
                if (recentUploaders.size > 3) recentUploaders.removeFirst()
            }
        }
        return result
    }

    private fun weaveHomeContent(
        singles: List<VideoItem>,
        lives: List<VideoItem>,
        mixes: List<VideoItem>,
    ): List<VideoItem> {
        if (singles.isEmpty()) {
            return (lives + mixes).distinctBy { it.id }
        }
        val result = singles.toMutableList()

        // Sisipkan siaran live streaming aktif setelah 2 video single teratas
        if (lives.isNotEmpty() && result.size >= 2) {
            var liveInsertAt = 2.coerceAtMost(result.size)
            for (live in lives) {
                if (result.none { it.id == live.id }) {
                    result.add(liveInsertAt, live)
                    liveInsertAt = (liveInsertAt + 9).coerceAtMost(result.size)
                }
            }
        }

        // Sisipkan kartu Mix di sela-sela feed agar Beranda kaya variasi tanpa menggeser video utama teratas
        if (mixes.isNotEmpty() && result.size >= 5) {
            var mixInsertAt = 5.coerceAtMost(result.size)
            for (mix in mixes) {
                if (result.none { it.id == mix.id }) {
                    result.add(mixInsertAt, mix)
                    mixInsertAt = (mixInsertAt + 10).coerceAtMost(result.size)
                }
            }
        }

        return result
    }

    private fun extractTokens(text: String): List<String> {
        return text.lowercase()
            .split(Regex("[^a-z0-9]+"))
            .filter { token ->
                token.length >= 4 && token !in STOPWORDS && token.toIntOrNull() == null
            }
    }
}
