package id.katube.data.extractor

import android.content.Context
import id.katube.core.util.CommentUtils
import id.katube.core.util.NetworkUtils
import id.katube.core.util.TimeAgoUtils
import id.katube.data.model.StreamBundle
import id.katube.data.model.VideoItem
import id.katube.data.model.VideoQuality
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamType

object StreamSelector {

    val STANDARD_VOD_FALLBACK_QUALITIES: List<VideoQuality> = listOf(
        VideoQuality(height = 0, label = "Otomatis", url = "", isMuxed = false),
        VideoQuality(height = 4320, label = "4320p (8K)", url = "", isMuxed = false),
        VideoQuality(height = 2160, label = "2160p (4K)", url = "", isMuxed = false),
        VideoQuality(height = 1440, label = "1440p (2K)", url = "", isMuxed = false),
        VideoQuality(height = 1080, label = "1080p", url = "", isMuxed = false),
        VideoQuality(height = 720, label = "720p", url = "", isMuxed = false),
        VideoQuality(height = 480, label = "480p", url = "", isMuxed = false),
        VideoQuality(height = 360, label = "360p", url = "", isMuxed = false),
        VideoQuality(height = 240, label = "240p", url = "", isMuxed = false),
        VideoQuality(height = 144, label = "144p", url = "", isMuxed = false),
    )

    /**
     * Memilih kombinasi stream video dan audio terbaik untuk pemutaran.
     * YouTube memisahkan video dan audio kualitas tinggi (DASH/progressive).
     * @param maxHeight Resolusi yang diinginkan. Jika 0, berlaku mode Otomatis (Auto) sesuai kondisi jaringan.
     */
    fun select(info: StreamInfo, maxHeight: Int = 0, context: Context? = null): StreamBundle {
        val rawUrl = info.url.orEmpty()
        val videoId = when {
            rawUrl.contains("v=") -> rawUrl.substringAfter("v=").substringBefore("&")
            rawUrl.contains("youtu.be/") -> rawUrl.substringAfter("youtu.be/").substringBefore("?").substringBefore("&")
            rawUrl.isNotBlank() -> rawUrl.substringAfterLast("/").substringBefore("?")
            else -> info.id.orEmpty()
        }.ifEmpty { info.id.orEmpty() }

        // Petakan video terkait (rekomendasi)
        val relatedVideos = info.relatedStreams.orEmpty()
            .filterIsInstance<StreamInfoItem>()
            .map { item ->
                val safeUrl = item.url.orEmpty()
                val relId = when {
                    safeUrl.contains("v=") -> safeUrl.substringAfter("v=").substringBefore("&")
                    safeUrl.contains("youtu.be/") -> safeUrl.substringAfter("youtu.be/").substringBefore("?").substringBefore("&")
                    safeUrl.isNotBlank() -> safeUrl.substringAfterLast("/").substringBefore("?")
                    else -> ""
                }
                val isShortItem = try {
                    item.isShortFormContent || safeUrl.contains("/shorts/", ignoreCase = true)
                } catch (_: Exception) {
                    safeUrl.contains("/shorts/", ignoreCase = true)
                }
                VideoItem(
                    id = relId,
                    url = safeUrl,
                    title = item.name.orEmpty(),
                    uploaderName = item.uploaderName.orEmpty(),
                    uploaderAvatarUrl = item.uploaderAvatars?.firstOrNull()?.url,
                    uploaderUrl = item.uploaderUrl,
                    durationSeconds = item.duration,
                    viewCount = item.viewCount,
                    uploadDateText = TimeAgoUtils.format(info.uploadDate, item.textualUploadDate),
                    thumbnailUrl = item.thumbnails?.lastOrNull()?.url
                        ?: item.thumbnails?.firstOrNull()?.url
                        ?: if (relId.isNotEmpty()) "https://i.ytimg.com/vi/$relId/hqdefault.jpg" else null,
                    isShort = isShortItem,
                    rawDurationText = if (isShortItem && item.duration <= 0L) "Short" else null,
                )
            }
            .filter { it.isPureSingleVideo() }

        // Petakan subtitle / teks bahasa yang tersedia (termasuk opsi terjemahan pengguna)
        val availableSubtitles = try {
            val baseTracks = info.subtitles.orEmpty().mapNotNull { sub ->
                val rawSubUrl = sub.content ?: sub.url
                if (!rawSubUrl.isNullOrBlank()) {
                    val langTag = normalizeSubtitleLangCode(sub.languageTag.orEmpty().ifEmpty { sub.locale?.language.orEmpty() })
                    val rawName = sub.displayLanguageName.orEmpty().ifEmpty { sub.locale?.displayName.orEmpty() }.ifEmpty { langTag }
                    val cleanName = cleanSubtitleLanguageName(langTag, rawName)
                    val format = sub.extension.orEmpty().ifEmpty { "ttml" }
                    val normalizedUrl = if (format.contains("ttml", ignoreCase = true) || rawSubUrl.contains("api/timedtext", ignoreCase = true)) {
                        formatCleanTtmlUrl(rawSubUrl)
                    } else {
                        rawSubUrl
                    }
                    id.katube.data.model.SubtitleItem(
                        url = normalizedUrl,
                        languageCode = langTag,
                        languageName = cleanName,
                        isAutoGenerated = sub.isAutoGenerated,
                        format = if (rawSubUrl.contains("api/timedtext", ignoreCase = true)) "ttml" else format,
                    )
                } else null
            }.distinctBy { "${it.languageCode}_${it.isAutoGenerated}" }
            appendTranslatedSubtitlesIfNeeded(baseTracks)
        } catch (_: Exception) {
            emptyList()
        }

        val hasAnyProgressiveStreams = !info.videoStreams.isNullOrEmpty() ||
            !info.videoOnlyStreams.isNullOrEmpty() ||
            !info.audioStreams.isNullOrEmpty()
        val isLiveStream = info.streamType == StreamType.LIVE_STREAM ||
            info.streamType == StreamType.AUDIO_LIVE_STREAM ||
            (!info.hlsUrl.isNullOrEmpty() && !hasAnyProgressiveStreams)

        val rawLiveAvatar = info.uploaderAvatars?.lastOrNull()?.url
            ?: info.uploaderAvatars?.firstOrNull()?.url
            ?: info.subChannelAvatars?.lastOrNull()?.url
            ?: info.subChannelAvatars?.firstOrNull()?.url
        val cleanLiveAvatar = rawLiveAvatar?.let {
            val trimmed = it.trim()
            when {
                trimmed.startsWith("//") -> "https:$trimmed"
                trimmed.startsWith("http://") -> "https://" + trimmed.substringAfter("http://")
                else -> trimmed
            }
        }

        // 1. Penanganan Khusus Live Stream YouTube:
        // Live stream memuat video dan audio di playlist HLS m3u8 tanpa stream audio progresif terpisah.
        if (isLiveStream && !info.hlsUrl.isNullOrEmpty()) {
            val liveUploadDate = TimeAgoUtils.format(info.uploadDate, info.textualUploadDate).ifEmpty { "Sedang Live" }
            val liveQualities = listOf(1080, 720, 480, 360, 240, 144).map { h ->
                VideoQuality(
                    height = h,
                    label = "${h}p",
                    url = info.hlsUrl.orEmpty(),
                    isMuxed = true,
                )
            }
            return StreamBundle(
                videoId = videoId,
                title = info.name.orEmpty(),
                uploaderName = info.uploaderName.orEmpty(),
                uploaderAvatarUrl = cleanLiveAvatar,
                uploaderUrl = info.uploaderUrl,
                thumbnailUrl = info.thumbnails?.lastOrNull()?.url
                    ?: info.thumbnails?.firstOrNull()?.url
                    ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg",
                description = CommentUtils.cleanCommentText(info.description?.content),
                durationSeconds = 0L,
                likeCount = info.likeCount,
                viewCount = info.viewCount,
                uploadDateText = liveUploadDate,
                selectedVideoUrl = null,
                selectedAudioUrl = "",
                selectedHeight = if (maxHeight > 0) maxHeight else 0,
                isLive = true,
                hlsUrl = info.hlsUrl,
                availableQualities = liveQualities,
                relatedVideos = relatedVideos,
                fallbackAudioUrl = "",
                uploaderSubscriberCount = info.uploaderSubscriberCount,
                availableSubtitles = availableSubtitles,
            )
        }

        // Tentukan batas resolusi efektif (jika 0 / Auto, sesuaikan otomatis dengan kondisi koneksi)
        val targetHeight = if (maxHeight <= 0) {
            context?.let { NetworkUtils.getOptimalAutoResolution(it) } ?: 480
        } else {
            maxHeight
        }

        // 2. Pilah stream Muxed (Video + Audio tergabung dalam 1 file MP4) dan Video-Only (DASH)
        // Standar resolusi YouTube dimulai dari 144p (144p, 240p, 360p, dst), baik video lanskap (16:9) maupun vertikal Shorts (9:16).
        // Pada video vertikal Shorts (misal 1080x1920 atau 144x256), stream.height adalah sisi vertikal (1920/256),
        // sehingga kita menormalkan ke tinggi kualitas standar (144, 240, 360, 480, 720, 1080, 1440, 2160, dst).
        val rawMuxed = info.videoStreams.orEmpty().filter {
            (it.height > 0 || it.width > 0 || !it.resolution.isNullOrBlank()) && !it.content.isNullOrEmpty()
        }
        val rawVideoOnly = info.videoOnlyStreams.orEmpty().filter {
            (it.height > 0 || it.width > 0 || !it.resolution.isNullOrBlank()) && !it.content.isNullOrEmpty()
        }
        val muxedStreams = rawMuxed.filter { resolveNominalHeight(it) >= 144 }.ifEmpty { rawMuxed }
        val videoOnlyStreams = rawVideoOnly.filter { resolveNominalHeight(it) >= 144 }.ifEmpty { rawVideoOnly }

        // Fungsi pembobotan codec akselerasi hardware:
        // Prioritaskan H.264/AVC (MPEG_4 / avc1) karena didukung hardware decoder chip di 100% perangkat Android.
        // Hindari AV1 (av01) dan VP9 pada Android 8/9 (Oreo/Pie) karena ponsel tanpa decoder hardware VP9/AV1
        // akan jatuh ke software decoding CPU (libvpx) yang menyebabkan lag parah, frame drop, dan baterai panas!
        val isLegacyAndroid = android.os.Build.VERSION.SDK_INT <= android.os.Build.VERSION_CODES.P

        fun getCodecHardwareScore(stream: org.schabi.newpipe.extractor.stream.VideoStream): Int {
            val codec = stream.codec.orEmpty().lowercase()
            val format = stream.format
            val isAvc = format == org.schabi.newpipe.extractor.MediaFormat.MPEG_4 || codec.startsWith("avc") || codec.startsWith("mp4v")
            val isVp9 = codec.startsWith("vp9") || codec.startsWith("vp09")
            val isAv1 = codec.startsWith("av01") || codec.startsWith("av1")

            return if (isLegacyAndroid) {
                // Di Android 8 & 9, berikan prioritas mutlak ke H.264 (AVC)
                when {
                    isAvc -> 500
                    isVp9 -> 50
                    isAv1 -> 10
                    else -> 100
                }
            } else {
                when {
                    isAvc -> 300
                    isVp9 -> 250
                    isAv1 -> 50
                    else -> 100
                }
            }
        }

        // 3. Pilih stream audio (digunakan untuk video bertipe Video-Only DASH seperti 1080p, atau fallback audio)
        val progressiveAudio = info.audioStreams.orEmpty().filter { it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP }.ifEmpty { info.audioStreams.orEmpty() }
        val aacAudioStreams = progressiveAudio.filter {
            it.format == org.schabi.newpipe.extractor.MediaFormat.M4A ||
            it.codec?.contains("mp4a", ignoreCase = true) == true
        }
        val candidateAudioStreams = aacAudioStreams.ifEmpty { progressiveAudio }
        val highestBitrateAudio = candidateAudioStreams.maxByOrNull { it.averageBitrate }
            ?: progressiveAudio.maxByOrNull { it.averageBitrate }
            ?: candidateAudioStreams.firstOrNull()
            ?: progressiveAudio.firstOrNull()

        val audio = if (candidateAudioStreams.isNotEmpty()) {
            if (targetHeight <= 240) {
                candidateAudioStreams.minByOrNull { it.averageBitrate } ?: candidateAudioStreams.firstOrNull()
            } else if (targetHeight <= 360) {
                candidateAudioStreams.sortedBy { it.averageBitrate }.getOrNull(candidateAudioStreams.size / 2) ?: candidateAudioStreams.firstOrNull()
            } else {
                highestBitrateAudio
            } ?: progressiveAudio.firstOrNull()
        } else {
            null
        }

        // 4. Daftar kualitas video yang tersedia untuk menu pilihan pengguna (urutkan codec terbaik lebih dulu sebelum distinct)
        // Standar minimal YouTube strictly 144p hingga resolusi tertinggi video tersebut (720p/1080p/1440p/2160p+)
        val allVideoStreams = (muxedStreams + videoOnlyStreams).filter { resolveNominalHeight(it) >= 144 }
        val normalQualities = allVideoStreams
            .sortedWith(
                compareByDescending<org.schabi.newpipe.extractor.stream.VideoStream> { resolveNominalHeight(it) }
                    .thenByDescending { getCodecHardwareScore(it) }
                    .thenBy { it.fps }
            )
            .distinctBy { resolveNominalHeight(it) }
            .map { stream ->
                val nominalHeight = resolveNominalHeight(stream)
                VideoQuality(
                    height = nominalHeight,
                    label = "${nominalHeight}p" + if (stream.fps > 30) " ${stream.fps}fps" else "",
                    url = stream.content.orEmpty(),
                    isMuxed = muxedStreams.contains(stream)
                )
            }

        // Sisipkan opsi Otomatis di posisi teratas seperti YouTube
        val availableQualities = listOf(
            VideoQuality(
                height = 0,
                label = "Otomatis",
                url = "",
                isMuxed = false
            )
        ) + normalQualities

        // 5. Pilih stream video optimal sesuai targetHeight yang diminta user:
        // Jika user secara spesifik memilih kualitas tertentu (maxHeight > 0), prioritaskan resolusi persis yang dipilih!
        val exactMuxed = if (maxHeight > 0) muxedStreams.firstOrNull { resolveNominalHeight(it) == targetHeight } else null
        val exactVideoOnly = if (maxHeight > 0) {
            videoOnlyStreams
                .filter { resolveNominalHeight(it) == targetHeight }
                .sortedWith(
                    compareByDescending<org.schabi.newpipe.extractor.stream.VideoStream> { getCodecHardwareScore(it) }
                        .thenBy { it.fps }
                ).firstOrNull()
        } else null

        val candidateMuxed = muxedStreams
            .filter { resolveNominalHeight(it) <= targetHeight }
            .maxByOrNull { resolveNominalHeight(it) }

        val candidateVideoOnly = videoOnlyStreams
            .filter { resolveNominalHeight(it) <= targetHeight }
            .sortedWith(
                compareByDescending<org.schabi.newpipe.extractor.stream.VideoStream> { resolveNominalHeight(it) }
                    .thenByDescending { getCodecHardwareScore(it) }
                    .thenBy { it.fps }
            )
            .firstOrNull()

        val selectedVideo = if (exactMuxed != null) {
            exactMuxed
        } else if (exactVideoOnly != null) {
            exactVideoOnly
        } else if (candidateMuxed != null && resolveNominalHeight(candidateMuxed) >= targetHeight) {
            candidateMuxed
        } else if (isLegacyAndroid && candidateMuxed != null && resolveNominalHeight(candidateMuxed) >= 360 && targetHeight <= 480) {
            // Pada Android 8/9 dalam mode Auto (<= 480p), prioritaskan Muxed MP4 (360p / 720p)
            // karena 1 stream tunggal mengeliminasi overhead koneksi ganda & 100% hardware decoding
            candidateMuxed
        } else if (candidateVideoOnly != null) {
            if (candidateMuxed != null && resolveNominalHeight(candidateMuxed) >= resolveNominalHeight(candidateVideoOnly)) {
                candidateMuxed
            } else {
                candidateVideoOnly
            }
        } else if (candidateMuxed != null) {
            candidateMuxed
        } else {
            videoOnlyStreams.sortedWith(
                compareBy<org.schabi.newpipe.extractor.stream.VideoStream> { resolveNominalHeight(it) }
                    .thenByDescending { getCodecHardwareScore(it) }
            ).firstOrNull() ?: muxedStreams.minByOrNull { resolveNominalHeight(it) }
        }

        val actualIsUsingMuxed = (selectedVideo != null && muxedStreams.contains(selectedVideo))
        val audioUrl = if (actualIsUsingMuxed) "" else (audio?.content.orEmpty().ifEmpty { candidateMuxed?.content.orEmpty() })
        val selectedNominalHeight = selectedVideo?.let { resolveNominalHeight(it) } ?: 0

        val dashManifestXml = try {
            DashManifestBuilder.buildFromNewPipeStreams(
                videoOnlyStreams = videoOnlyStreams,
                audioStreams = progressiveAudio,
                durationSeconds = info.duration,
                isLegacyAndroid = isLegacyAndroid,
                nominalHeightResolver = ::resolveNominalHeight,
                codecScoreProvider = ::getCodecHardwareScore,
            )
        } catch (_: Exception) {
            null
        }

        val rawAvatar = info.uploaderAvatars?.lastOrNull()?.url
            ?: info.uploaderAvatars?.firstOrNull()?.url
            ?: info.subChannelAvatars?.lastOrNull()?.url
            ?: info.subChannelAvatars?.firstOrNull()?.url
        val cleanAvatar = rawAvatar?.let {
            val trimmed = it.trim()
            when {
                trimmed.startsWith("//") -> "https:$trimmed"
                trimmed.startsWith("http://") -> "https://" + trimmed.substringAfter("http://")
                else -> trimmed
            }
        }

        return StreamBundle(
            videoId = videoId,
            title = info.name.orEmpty(),
            uploaderName = info.uploaderName.orEmpty(),
            uploaderAvatarUrl = cleanAvatar,
            uploaderUrl = info.uploaderUrl,
            thumbnailUrl = info.thumbnails?.lastOrNull()?.url
                ?: info.thumbnails?.firstOrNull()?.url
                ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg",
            description = CommentUtils.cleanCommentText(info.description?.content),
            durationSeconds = info.duration,
            likeCount = info.likeCount,
            viewCount = info.viewCount,
            uploadDateText = TimeAgoUtils.format(info.uploadDate, info.textualUploadDate).ifEmpty { "Baru saja" },
            selectedVideoUrl = selectedVideo?.content,
            selectedAudioUrl = audioUrl,
            selectedHeight = selectedNominalHeight,
            isLive = false,
            hlsUrl = info.hlsUrl,
            availableQualities = availableQualities,
            relatedVideos = relatedVideos,
            fallbackAudioUrl = highestBitrateAudio?.content.orEmpty().ifEmpty { audioUrl },
            uploaderSubscriberCount = info.uploaderSubscriberCount,
            availableSubtitles = availableSubtitles,
            dashManifestXml = dashManifestXml,
        )
    }

    internal fun resolveNominalHeight(stream: org.schabi.newpipe.extractor.stream.VideoStream): Int {
        return resolveNominalHeight(
            resolution = stream.resolution,
            width = stream.width,
            height = stream.height,
        )
    }

    internal fun resolveNominalHeight(resolution: String?, width: Int, height: Int): Int {
        val parsedRes = Regex("""(\d{3,4})p""", RegexOption.IGNORE_CASE)
            .find(resolution.orEmpty().trim())
            ?.groupValues
            ?.getOrNull(1)
            ?.toIntOrNull()
        if (parsedRes != null && parsedRes > 0) {
            // Jika metadata resolution menyebut sisi panjang portrait (mis. 1920p saat width=1080 height=1920),
            // gunakan dimensi pendek (width=1080) agar sesuai standar tingkat kualitas YouTube.
            if (width in 144 until height && parsedRes == height) {
                return width
            }
            return parsedRes
        }
        if (width > 0 && height > 0) {
            return minOf(width, height)
        }
        return height.coerceAtLeast(0)
    }

    private val STANDARD_RESOLUTION_TIERS = listOf(144, 240, 360, 480, 720, 1080, 1440, 2160)
    private val DASH_TRACK_ID_REGEX = Regex("""^v_\d+_(\d+)$""")

    /**
     * Memetakan track DASH (berdasarkan ID `v_idx_height`) atau ukuran frame render aktual (width/height)
     * ke tingkat resolusi standar YouTube (144..2160), mendukung video 16:9, Shorts 9:16, 4:3, maupun 21:9.
     */
    fun resolveDashTrackNominalHeight(
        trackId: String?,
        width: Int,
        height: Int,
        availableHeights: Collection<Int> = emptyList(),
    ): Int {
        if (!trackId.isNullOrBlank()) {
            val idHeight = DASH_TRACK_ID_REGEX.matchEntire(trackId.trim())
                ?.groupValues
                ?.getOrNull(1)
                ?.toIntOrNull()
            if (idHeight != null && idHeight >= 144) {
                return idHeight
            }
        }
        return snapToStandardYouTubeHeight(width, height, availableHeights)
    }

    fun snapToStandardYouTubeHeight(
        width: Int,
        height: Int,
        availableHeights: Collection<Int> = emptyList(),
    ): Int {
        val cleanW = width.coerceAtLeast(0)
        val cleanH = height.coerceAtLeast(0)
        if (cleanW <= 0 && cleanH <= 0) return 0
        val shortSide = if (cleanW > 0 && cleanH > 0) minOf(cleanW, cleanH) else maxOf(cleanW, cleanH)
        val longSide = maxOf(cleanW, cleanH)

        // 1. Cek jika dimensi sisi pendek langsung/mendekati tier standar (mencakup 16:9, 9:16 Shorts, dan 4:3)
        val directTier = STANDARD_RESOLUTION_TIERS.firstOrNull { kotlin.math.abs(it - shortSide) <= 4 }
        if (directTier != null) return directTier

        // 2. Untuk video sinematik lebar (mis. 21:9 1920x804 / 1280x534), cocokkan sisi panjang ke lebar 16:9 standar
        val matchedWideTier = when {
            longSide in 3800..3880 -> 2160
            longSide in 2520..2600 -> 1440
            longSide in 1900..1940 -> 1080
            longSide in 1260..1300 -> 720
            longSide in 840..870 -> 480
            longSide in 628..652 -> 360
            longSide in 416..440 -> 240
            longSide in 248..264 -> 144
            else -> null
        }
        if (matchedWideTier != null) return matchedWideTier

        val pool = availableHeights.filter { it >= 144 }.ifEmpty { STANDARD_RESOLUTION_TIERS }
        val nearest = pool.minByOrNull { kotlin.math.abs(it - shortSide) }
        if (nearest != null && kotlin.math.abs(nearest - shortSide) <= (nearest * 0.12f)) {
            return nearest
        }
        return shortSide
    }

    /**
     * Mengembalikan indeks tunggal jika dan hanya jika tepat 1 trek dipilih (kualitas terkunci manual).
     * Mengembalikan null jika >1 trek dipilih (AdaptiveTrackSelection / mode Auto) agar UI tidak
     * keliru membaca indeks 0 (144p) sebagai resolusi yang sedang diputar.
     */
    fun detectSingleSelectedTrackIndex(selectedFlags: List<Boolean>): Int? {
        var matchedIndex: Int? = null
        var count = 0
        selectedFlags.forEachIndexed { idx, selected ->
            if (selected) {
                matchedIndex = idx
                count++
                if (count > 1) return null
            }
        }
        return if (count == 1) matchedIndex else null
    }

    /**
     * Memilih VideoQuality yang tersedia dari StreamBundle berdasarkan resolusi pilihan user
     * atau mode Otomatis (0), dengan batas seluler opsional.
     */
    fun resolveStreamForQuality(
        bundle: StreamBundle,
        requestedHeight: Int,
        context: Context? = null,
        cellularMaxQuality: Int = 0,
    ): VideoQuality? {
        val candidates = bundle.availableQualities.filter { it.height >= 144 && it.url.isNotEmpty() }
        if (candidates.isEmpty()) return null

        if (requestedHeight > 0) {
            candidates.firstOrNull { it.height == requestedHeight }?.let { return it }
            return candidates.filter { it.height in 144..requestedHeight }.maxByOrNull { it.height }
                ?: candidates.minByOrNull { it.height }
        }

        val autoTarget = context?.let { NetworkUtils.getOptimalAutoResolution(it) } ?: 480
        val effectiveCap = if (
            context != null &&
            cellularMaxQuality > 0 &&
            NetworkUtils.isCellular(context) &&
            cellularMaxQuality < autoTarget
        ) {
            cellularMaxQuality
        } else {
            autoTarget
        }

        return candidates.filter { it.height in 144..effectiveCap }.maxByOrNull { it.height }
            ?: candidates.minByOrNull { it.height }
    }

    internal fun normalizeSubtitleLangCode(raw: String): String {
        val clean = raw.trim()
        return when {
            clean.equals("in", ignoreCase = true) -> "id"
            clean.startsWith("in-", ignoreCase = true) -> "id-" + clean.substring(3)
            else -> clean
        }
    }

    internal fun cleanSubtitleLanguageName(langTag: String, rawName: String): String {
        return when {
            langTag.equals("id", ignoreCase = true) || langTag.equals("in", ignoreCase = true) -> "Bahasa Indonesia"
            langTag.equals("en", ignoreCase = true) -> "English"
            langTag.equals("ms", ignoreCase = true) -> "Bahasa Melayu"
            langTag.equals("ja", ignoreCase = true) -> "Japanese"
            langTag.equals("ko", ignoreCase = true) -> "Korean"
            langTag.equals("ar", ignoreCase = true) -> "Arabic"
            langTag.equals("es", ignoreCase = true) -> "Spanish"
            langTag.equals("zh", ignoreCase = true) -> "Chinese"
            else -> rawName.ifBlank { langTag }
        }
    }

    internal fun formatCleanTtmlUrl(rawUrl: String): String {
        val stripped = rawUrl
            .replace(Regex("[?&]fmt=[^&]*"), "")
            .trimEnd('&', '?')
        val sep = if (stripped.contains('?')) '&' else '?'
        return "${stripped}${sep}fmt=ttml"
    }

    /**
     * Melengkapi daftar subtitle video dengan opsi terjemahan (`&tlang=...`) agar pengguna
     * dapat memilih bahasa yang diinginkan dan tidak hanya terpaku pada satu trek otomatis.
     */
    internal fun appendTranslatedSubtitlesIfNeeded(
        baseTracks: List<id.katube.data.model.SubtitleItem>,
    ): List<id.katube.data.model.SubtitleItem> {
        if (baseTracks.isEmpty()) return baseTracks

        val translatableBase = baseTracks
            .filter {
                it.url.contains("api/timedtext", ignoreCase = true) &&
                    !it.url.contains("tlang=", ignoreCase = true)
            }
            .minByOrNull { if (it.isAutoGenerated) 1 else 0 }
            ?: return baseTracks

        val existingBaseLangs = baseTracks
            .mapTo(hashSetOf()) { normalizeSubtitleLangCode(it.languageCode).substringBefore("-").lowercase() }

        val targetTranslations = listOf(
            "id" to "Bahasa Indonesia",
            "en" to "English",
            "ms" to "Bahasa Melayu",
            "ar" to "Arabic",
            "ja" to "Japanese",
            "ko" to "Korean",
        )

        val translatedExtras = targetTranslations.mapNotNull { (code, label) ->
            if (existingBaseLangs.contains(code)) return@mapNotNull null
            val cleanBase = translatableBase.url
                .replace(Regex("[?&]tlang=[^&]*"), "")
                .trimEnd('&', '?')
            val sep = if (cleanBase.contains('?')) '&' else '?'
            val translatedUrl = formatCleanTtmlUrl("${cleanBase}${sep}tlang=$code")
            id.katube.data.model.SubtitleItem(
                url = translatedUrl,
                languageCode = code,
                languageName = "$label (terjemahan)",
                isAutoGenerated = false,
                format = "ttml",
            )
        }

        return baseTracks + translatedExtras
    }
}
