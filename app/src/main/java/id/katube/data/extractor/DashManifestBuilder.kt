package id.katube.data.extractor

import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.VideoStream
import java.util.Locale

data class DashRepresentationSpec(
    val id: String,
    val url: String,
    val mimeType: String,
    val codecs: String? = null,
    val bandwidth: Int,
    val width: Int = 0,
    val height: Int = 0,
    val fps: Int = 0,
    val nominalHeight: Int = 0,
    val initStart: Int,
    val initEnd: Int,
    val indexStart: Int,
    val indexEnd: Int,
) {
    fun hasValidRanges(): Boolean =
        url.isNotBlank() &&
            bandwidth > 0 &&
            initStart >= 0 &&
            initEnd > initStart &&
            indexStart > initEnd &&
            indexEnd >= indexStart
}

/**
 * Pembangun MPD XML MPEG-DASH in-memory yang ringan dari daftar stream NewPipeExtractor
 * agar ExoPlayer dapat melakukan adaptive bitrate (Auto) & pindah kualitas secara mulus
 * tanpa memutus audio atau mengulang video dari awal.
 */
object DashManifestBuilder {

    fun buildFromNewPipeStreams(
        videoOnlyStreams: List<VideoStream>,
        audioStreams: List<AudioStream>,
        durationSeconds: Long,
        isLegacyAndroid: Boolean,
        nominalHeightResolver: (VideoStream) -> Int,
        codecScoreProvider: (VideoStream) -> Int,
    ): String? {
        val validVideosRaw = videoOnlyStreams.filter { stream ->
            val url = stream.content.orEmpty()
            val nominal = nominalHeightResolver(stream)
            url.isNotBlank() &&
                stream.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP &&
                stream.width > 0 &&
                stream.height > 0 &&
                nominal >= 144 &&
                stream.bitrate > 0 &&
                stream.initStart >= 0 &&
                stream.initEnd > stream.initStart &&
                stream.indexStart > stream.initEnd &&
                stream.indexEnd >= stream.indexStart
        }
        if (validVideosRaw.isEmpty()) return null

        val hasH264 = validVideosRaw.any { isH264Stream(it) }
        val filteredVideos = validVideosRaw.filter { stream ->
            val codec = stream.codec.orEmpty().lowercase()
            val isAv1 = codec.startsWith("av01") || codec.startsWith("av1")
            val isVp9 = codec.startsWith("vp9") || codec.startsWith("vp09")
            when {
                isLegacyAndroid && hasH264 && !isH264Stream(stream) -> false
                isAv1 && validVideosRaw.any { nominalHeightResolver(it) == nominalHeightResolver(stream) && !it.codec.orEmpty().lowercase().startsWith("av0") } -> false
                else -> !isVp9 || !isLegacyAndroid || !hasH264
            }
        }.ifEmpty { validVideosRaw }

        val bestPerHeightVideos = filteredVideos
            .sortedWith(
                compareBy<VideoStream> { nominalHeightResolver(it) }
                    .thenByDescending { codecScoreProvider(it) }
                    .thenBy { it.fps }
            )
            .distinctBy { nominalHeightResolver(it) }

        val videoSpecs = bestPerHeightVideos.mapIndexedNotNull { idx, s ->
            val mime = when (s.format) {
                MediaFormat.WEBM -> "video/webm"
                MediaFormat.MPEG_4 -> "video/mp4"
                else -> if (s.codec.orEmpty().contains("vp", ignoreCase = true)) "video/webm" else "video/mp4"
            }
            DashRepresentationSpec(
                id = "v_${idx}_${nominalHeightResolver(s)}",
                url = s.content.orEmpty(),
                mimeType = mime,
                codecs = sanitizeCodec(s.codec),
                bandwidth = s.bitrate.coerceAtLeast(100_000),
                width = s.width,
                height = s.height,
                fps = s.fps.coerceAtLeast(24),
                nominalHeight = nominalHeightResolver(s),
                initStart = s.initStart,
                initEnd = s.initEnd,
                indexStart = s.indexStart,
                indexEnd = s.indexEnd,
            )
        }

        val validAudiosRaw = audioStreams.filter { stream ->
            val url = stream.content.orEmpty()
            val bw = if (stream.bitrate > 0) stream.bitrate else stream.averageBitrate
            url.isNotBlank() &&
                stream.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP &&
                bw > 0 &&
                stream.initStart >= 0 &&
                stream.initEnd > stream.initStart &&
                stream.indexStart > stream.initEnd &&
                stream.indexEnd >= stream.indexStart
        }
        if (validAudiosRaw.isEmpty()) return null

        val preferredAudio = validAudiosRaw
            .filter {
                it.format == MediaFormat.M4A ||
                    it.codec.orEmpty().contains("mp4a", ignoreCase = true)
            }
            .maxByOrNull { if (it.averageBitrate > 0) it.averageBitrate else it.bitrate }
            ?: validAudiosRaw.maxByOrNull { if (it.averageBitrate > 0) it.averageBitrate else it.bitrate }
            ?: return null

        val audioMime = if (preferredAudio.format == MediaFormat.WEBMA || preferredAudio.codec.orEmpty().contains("opus", ignoreCase = true)) {
            "audio/webm"
        } else {
            "audio/mp4"
        }
        val audioBw = (if (preferredAudio.bitrate > 0) preferredAudio.bitrate else preferredAudio.averageBitrate)
            .coerceAtLeast(48_000)

        val audioSpec = DashRepresentationSpec(
            id = "a_0",
            url = preferredAudio.content.orEmpty(),
            mimeType = audioMime,
            codecs = sanitizeCodec(preferredAudio.codec),
            bandwidth = audioBw,
            initStart = preferredAudio.initStart,
            initEnd = preferredAudio.initEnd,
            indexStart = preferredAudio.indexStart,
            indexEnd = preferredAudio.indexEnd,
        )

        val approxMsFromTags = (bestPerHeightVideos.mapNotNull { it.itagItem?.approxDurationMs?.takeIf { d -> d > 0L } } +
            listOfNotNull(preferredAudio.itagItem?.approxDurationMs?.takeIf { it > 0L }))
            .maxOrNull()
        val effectiveDurationMs = approxMsFromTags ?: (durationSeconds * 1000L)

        return buildFromSpecs(
            videoTracks = videoSpecs,
            audioTracks = listOf(audioSpec),
            durationMs = effectiveDurationMs,
        )
    }

    fun buildFromSpecs(
        videoTracks: List<DashRepresentationSpec>,
        audioTracks: List<DashRepresentationSpec>,
        durationMs: Long,
    ): String? {
        if (durationMs <= 0L) return null
        val validVideos = videoTracks
            .filter { it.hasValidRanges() && it.width > 0 && it.height > 0 && it.nominalHeight >= 144 }
            .distinctBy { it.nominalHeight }
            .sortedBy { it.nominalHeight }
        val validAudios = audioTracks.filter { it.hasValidRanges() }
        if (validVideos.size < 2 || validAudios.isEmpty()) return null

        val durSeconds = String.format(Locale.US, "%.3f", durationMs / 1000.0)
        val sb = StringBuilder(4096)
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        sb.append("<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" type=\"static\" mediaPresentationDuration=\"PT")
            .append(durSeconds)
            .append("S\" minBufferTime=\"PT1.5S\" profiles=\"urn:mpeg:dash:profile:isoff-on-demand:2011\">\n")
        sb.append("  <Period duration=\"PT").append(durSeconds).append("S\">\n")

        sb.append("    <AdaptationSet id=\"0\" contentType=\"video\" subsegmentAlignment=\"true\">\n")
        validVideos.forEach { v ->
            sb.append("      <Representation id=\"").append(escapeXml(v.id))
                .append("\" mimeType=\"").append(escapeXml(v.mimeType)).append("\"")
            if (!v.codecs.isNullOrBlank()) {
                sb.append(" codecs=\"").append(escapeXml(v.codecs)).append("\"")
            }
            sb.append(" width=\"").append(v.width)
                .append("\" height=\"").append(v.height).append("\"")
            if (v.fps > 0) {
                sb.append(" frameRate=\"").append(v.fps).append("\"")
            }
            sb.append(" bandwidth=\"").append(v.bandwidth).append("\">\n")
            sb.append("        <BaseURL>").append(escapeXml(v.url)).append("</BaseURL>\n")
            sb.append("        <SegmentBase indexRange=\"").append(v.indexStart).append("-").append(v.indexEnd).append("\">\n")
            sb.append("          <Initialization range=\"").append(v.initStart).append("-").append(v.initEnd).append("\"/>\n")
            sb.append("        </SegmentBase>\n")
            sb.append("      </Representation>\n")
        }
        sb.append("    </AdaptationSet>\n")

        sb.append("    <AdaptationSet id=\"1\" contentType=\"audio\" subsegmentAlignment=\"true\">\n")
        validAudios.forEach { a ->
            sb.append("      <Representation id=\"").append(escapeXml(a.id))
                .append("\" mimeType=\"").append(escapeXml(a.mimeType)).append("\"")
            if (!a.codecs.isNullOrBlank()) {
                sb.append(" codecs=\"").append(escapeXml(a.codecs)).append("\"")
            }
            sb.append(" bandwidth=\"").append(a.bandwidth).append("\">\n")
            sb.append("        <AudioChannelConfiguration schemeIdUri=\"urn:mpeg:dash:23003:3:audio_channel_configuration:2011\" value=\"2\"/>\n")
            sb.append("        <BaseURL>").append(escapeXml(a.url)).append("</BaseURL>\n")
            sb.append("        <SegmentBase indexRange=\"").append(a.indexStart).append("-").append(a.indexEnd).append("\">\n")
            sb.append("          <Initialization range=\"").append(a.initStart).append("-").append(a.initEnd).append("\"/>\n")
            sb.append("        </SegmentBase>\n")
            sb.append("      </Representation>\n")
        }
        sb.append("    </AdaptationSet>\n")

        sb.append("  </Period>\n")
        sb.append("</MPD>")
        return sb.toString()
    }

    private fun isH264Stream(stream: VideoStream): Boolean {
        val codec = stream.codec.orEmpty().lowercase()
        return stream.format == MediaFormat.MPEG_4 || codec.startsWith("avc") || codec.startsWith("mp4v")
    }

    private fun sanitizeCodec(rawCodec: String?): String? {
        val trimmed = rawCodec?.trim().orEmpty()
        if (trimmed.isBlank()) return null
        return trimmed.replace("\"", "").takeIf { it.isNotBlank() }
    }

    private fun escapeXml(input: String): String {
        val sb = StringBuilder(input.length + 16)
        for (ch in input) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&apos;")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }
}
