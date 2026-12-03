package id.katube.data.model

import androidx.compose.runtime.Immutable

/**
 * Model domain untuk video YouTube.
 * UI HANYA boleh berinteraksi dengan kelas ini, BUKAN kelas NewPipeExtractor langsung.
 */
@Immutable
data class VideoItem(
    val id: String,
    val url: String,
    val title: String,
    val uploaderName: String,
    val uploaderAvatarUrl: String? = null,
    val uploaderUrl: String? = null,
    val durationSeconds: Long = 0,
    val viewCount: Long = 0,
    val uploadDateText: String? = null,
    val thumbnailUrl: String? = null,
    val isMix: Boolean = false,
    val playlistId: String? = null,
    val playbackPositionMs: Long = 0L,
    val playbackPercent: Float = 0f,
    val isLive: Boolean = false,
    val rawDurationText: String? = null,
    val isShort: Boolean = false,
) {
    /**
     * Persentase durasi tontonan (0.0f sampai 1.0f) untuk tanda pemutaran di thumbnail.
     */
    val watchProgress: Float
        get() {
            if (playbackPercent > 0f) return playbackPercent.coerceIn(0f, 1f)
            if (durationSeconds > 0 && playbackPositionMs > 0) {
                return (playbackPositionMs / (durationSeconds * 1000f)).coerceIn(0f, 1f)
            }
            return 0f
        }

    /**
     * URL thumbnail beresolusi tinggi (HQ/MaxRes) untuk tampilan jernih tanpa buram.
     */
    val highResThumbnailUrl: String?
        get() {
            val raw = thumbnailUrl ?: return if (id.isNotEmpty()) "https://i.ytimg.com/vi/$id/hqdefault.jpg" else null
            return if (raw.contains("/default.jpg")) {
                raw.replace("/default.jpg", "/hqdefault.jpg")
            } else if (raw.contains("/default.webp")) {
                raw.replace("/default.webp", "/hqdefault.webp")
            } else {
                raw
            }
        }

    /**
     * Format durasi detik menjadi string MM:SS atau HH:MM:SS, atau badge LIVE untuk siaran langsung.
     */
    val formattedDuration: String
        get() {
            if (isLive) return "LIVE"
            if (durationSeconds > 0) {
                val hours = durationSeconds / 3600
                val minutes = (durationSeconds % 3600) / 60
                val seconds = durationSeconds % 60
                return if (hours > 0) {
                    String.format("%d:%02d:%02d", hours, minutes, seconds)
                } else {
                    String.format("%d:%02d", minutes, seconds)
                }
            }
            if (!rawDurationText.isNullOrBlank()) {
                val clean = rawDurationText.trim().replace('.', ':')
                if (clean.equals("live", ignoreCase = true) || clean.equals("langsung", ignoreCase = true)) {
                    return "LIVE"
                }
                return clean
            }
            return ""
        }

    /**
     * Format jumlah views menjadi teks ringkas berbahasa Indonesia (contoh: 1,2 jt x).
     */
    val formattedViews: String
        get() {
            if (viewCount <= 0) return ""
            return when {
                viewCount >= 1_000_000_000 -> String.format("%.1f M x", viewCount / 1_000_000_000.0)
                viewCount >= 1_000_000 -> String.format("%.1f jt x", viewCount / 1_000_000.0)
                viewCount >= 1_000 -> String.format("%.1f rb x", viewCount / 1_000.0)
                else -> "$viewCount x"
            }
        }

    /**
     * Mengembalikan true hanya jika item ini adalah satu video/lagu tunggal murni,
     * bukan kartu Mix (RD...) atau Playlist bersarang.
     */
    fun isPureSingleVideo(allowPlaylistId: String? = null): Boolean {
        if (id.length != 11) return false
        if (id.startsWith("RD") || id.startsWith("PL") || id.startsWith("VL") || id.startsWith("UC") || id.startsWith("OLAK")) {
            return false
        }
        if (isMix) return false

        val plId = playlistId?.trim().orEmpty()
        if (plId.isNotEmpty()) {
            val matchesAllowedStandardPlaylist = allowPlaylistId != null &&
                !allowPlaylistId.startsWith("RD", ignoreCase = true) &&
                plId.equals(allowPlaylistId, ignoreCase = true)
            if (!matchesAllowedStandardPlaylist) return false
        }

        val lowerUrl = url.lowercase()
        val allowedLower = allowPlaylistId?.takeIf { !it.startsWith("RD", ignoreCase = true) }?.lowercase()
        if (lowerUrl.contains("/playlist?") ||
            lowerUrl.contains("list=rd") ||
            lowerUrl.contains("list=olak") ||
            (lowerUrl.contains("list=pl") && (allowedLower == null || !lowerUrl.contains("list=$allowedLower")))
        ) {
            return false
        }

        val trimmedTitle = title.trim()
        if (trimmedTitle.equals("Mix", ignoreCase = true) ||
            trimmedTitle.equals("My Mix", ignoreCase = true) ||
            trimmedTitle.equals("Mix Saya", ignoreCase = true) ||
            trimmedTitle.startsWith("Mix -", ignoreCase = true) ||
            trimmedTitle.startsWith("Mix –", ignoreCase = true) ||
            trimmedTitle.startsWith("Mix —", ignoreCase = true) ||
            trimmedTitle.startsWith("Mix:", ignoreCase = true)
        ) {
            return false
        }

        val trimmedUploader = uploaderName.trim()
        if (trimmedUploader.equals("YouTube Mix", ignoreCase = true) ||
            trimmedUploader.endsWith(", dan lainnya", ignoreCase = true) ||
            trimmedUploader.endsWith(" dan lainnya", ignoreCase = true) ||
            trimmedUploader.endsWith(" & others", ignoreCase = true) ||
            trimmedUploader.endsWith(", and more", ignoreCase = true)
        ) {
            return false
        }

        if (uploadDateText?.trim()?.equals("Mix", ignoreCase = true) == true) {
            return false
        }

        return true
    }

    /**
     * Mengembalikan true jika item ini merupakan video YouTube Shorts.
     * Digunakan untuk mencegah Shorts muncul di Beranda agar tetap berada di tab Shorts saja.
     */
    fun isShortVideo(): Boolean {
        if (isShort) return true
        val lowerUrl = url.lowercase()
        if (lowerUrl.contains("/shorts/")) return true
        if (isMix) return false

        val cleanDur = rawDurationText?.trim().orEmpty()
        if (cleanDur.equals("Short", ignoreCase = true) || cleanDur.equals("Shorts", ignoreCase = true)) {
            return true
        }

        if (uploaderName.trim().equals("YouTube Short", ignoreCase = true)) {
            return true
        }

        if (!isLive && durationSeconds in 0L..180L && SHORT_TITLE_TAG_REGEX.containsMatchIn(title)) {
            return true
        }

        return false
    }

    companion object {
        private val SHORT_TITLE_TAG_REGEX = Regex(
            """(?:^|\s)#shorts?\b|[\(\[]\s*shorts?\s*[\)\]]""",
            RegexOption.IGNORE_CASE,
        )
    }
}

/**
 * Model domain untuk Channel.
 */
@Immutable
data class ChannelItem(
    val id: String,
    val url: String,
    val name: String,
    val avatarUrl: String? = null,
    val bannerUrl: String? = null,
    val subscriberCount: Long = 0,
    val description: String? = null,
    val videos: List<VideoItem> = emptyList(),
    val playlists: List<PlaylistItem> = emptyList(),
    val isVerified: Boolean = false,
    val streamCount: Long = 0,
) {
    val formattedSubscribers: String
        get() {
            if (subscriberCount <= 0) return ""
            return when {
                subscriberCount >= 1_000_000_000 -> String.format("%.1f M pelanggan", subscriberCount / 1_000_000_000.0)
                subscriberCount >= 1_000_000 -> String.format("%.1f jt pelanggan", subscriberCount / 1_000_000.0)
                subscriberCount >= 1_000 -> String.format("%.1f rb pelanggan", subscriberCount / 1_000.0)
                else -> "$subscriberCount pelanggan"
            }
        }
}

/**
 * Gabungan hasil pencarian YouTube (channel relevan + daftar video).
 */
@Immutable
data class SearchResultsBundle(
    val channels: List<ChannelItem> = emptyList(),
    val videos: List<VideoItem> = emptyList(),
)

/**
 * Halaman hasil pencarian video InnerTube beserta token continuation berikutnya.
 */
@Immutable
data class SearchVideoPage(
    val videos: List<VideoItem> = emptyList(),
    val nextContinuationToken: String? = null,
)

/**
 * Mode pengurutan hasil pencarian video.
 */
enum class SearchSortMode(val label: String) {
    NEWEST("Terbaru"),
    RELEVANT("Relevan"),
}

/**
 * Mode pengurutan komentar YouTube resmi (Teratas vs Terbaru).
 */
enum class CommentSortMode {
    TOP,
    NEWEST,
}

/**
 * Model domain untuk Playlist.
 */
@Immutable
data class PlaylistItem(
    val id: String,
    val url: String,
    val name: String,
    val uploaderName: String? = null,
    val thumbnailUrl: String? = null,
    val streamCount: Long = 0,
    val videos: List<VideoItem> = emptyList(),
)

/**
 * Opsi kualitas video yang tersedia untuk dipilih pengguna.
 */
@Immutable
data class VideoQuality(
    val height: Int,
    val label: String,
    val url: String,
    val isMuxed: Boolean = false,
)

/**
 * Item teks / subtitle yang tersedia untuk video.
 */
@Immutable
data class SubtitleItem(
    val url: String,
    val languageCode: String,
    val languageName: String,
    val isAutoGenerated: Boolean = false,
    val format: String = "vtt"
) {
    val displayLabel: String
        get() = if (isAutoGenerated) "$languageName (otomatis)" else languageName
}

/**
 * Paket stream yang siap diputar oleh ExoPlayer / Media3.
 * Menggabungkan stream video-only dan audio-only secara terpisah untuk kualitas maksimal.
 */
@Immutable
data class StreamBundle(
    val videoId: String,
    val title: String,
    val uploaderName: String,
    val uploaderAvatarUrl: String? = null,
    val uploaderUrl: String? = null,
    val thumbnailUrl: String? = null,
    val description: String? = null,
    val durationSeconds: Long = 0,
    val likeCount: Long = 0,
    val viewCount: Long = 0,
    val uploadDateText: String? = null,
    val selectedVideoUrl: String?,
    val selectedAudioUrl: String = "",
    val selectedHeight: Int = 0,
    val isLive: Boolean = false,
    val hlsUrl: String? = null,
    val availableQualities: List<VideoQuality> = emptyList(),
    val relatedVideos: List<VideoItem> = emptyList(),
    val fallbackAudioUrl: String? = null,
    val uploaderSubscriberCount: Long = 0,
    val uploaderSubscriberText: String? = null,
    val availableSubtitles: List<SubtitleItem> = emptyList(),
    val dashManifestXml: String? = null,
) {
    val formattedSubscribers: String
        get() {
            if (!uploaderSubscriberText.isNullOrBlank()) return uploaderSubscriberText
            if (uploaderSubscriberCount <= 0) return "Channel YouTube"
            return when {
                uploaderSubscriberCount >= 1_000_000_000 -> String.format("%.1f M subscriber", uploaderSubscriberCount / 1_000_000_000.0)
                uploaderSubscriberCount >= 1_000_000 -> String.format("%.1f jt subscriber", uploaderSubscriberCount / 1_000_000.0)
                uploaderSubscriberCount >= 1_000 -> String.format("%.1f rb subscriber", uploaderSubscriberCount / 1_000.0)
                else -> "$uploaderSubscriberCount subscriber"
            }
        }

    val formattedLikes: String
        get() {
            if (likeCount <= 0) return "Suka"
            return when {
                likeCount >= 1_000_000 -> String.format("%.1f jt", likeCount / 1_000_000.0)
                likeCount >= 1_000 -> String.format("%.1f rb", likeCount / 1_000.0)
                else -> "$likeCount"
            }
        }

    val formattedViews: String
        get() {
            if (viewCount <= 0) return ""
            return when {
                viewCount >= 1_000_000_000 -> String.format("%.1f M", viewCount / 1_000_000_000.0)
                viewCount >= 1_000_000 -> String.format("%.1f jt", viewCount / 1_000_000.0)
                viewCount >= 1_000 -> String.format("%.1f rb", viewCount / 1_000.0)
                else -> "$viewCount"
            }
        }
}

/**
 * Model domain untuk Komentar Video YouTube (Sesuai Referensi PDF Halaman 4).
 */
@Immutable
data class CommentItem(
    val id: String,
    val authorName: String,
    val authorAvatarUrl: String? = null,
    val text: String,
    val uploadDateText: String? = null,
    val likeCount: Int = 0,
    val isUserComment: Boolean = false,
    val isEdited: Boolean = false,
    val editParams: String? = null,
    val deleteParams: String? = null,
) {
    val formattedLikes: String
        get() = if (likeCount > 0) "$likeCount" else ""

    val displayAuthorName: String
        get() {
            val clean = authorName.replace("@", "").trim()
            return if (clean.isNotEmpty()) clean else "Pengguna"
        }
}

/**
 * Model domain untuk Notifikasi Akun YouTube.
 */
@Immutable
data class KATubeNotification(
    val id: String,
    val title: String,
    val timeText: String,
    val avatarUrl: String? = null,
    val thumbnailUrl: String? = null,
    val videoId: String? = null,
    val isRead: Boolean = false,
)
