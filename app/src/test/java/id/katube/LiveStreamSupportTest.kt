package id.katube

import id.katube.data.extractor.StreamSelector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamType

class LiveStreamSupportTest {

    private fun createBaseStreamInfo(
        streamType: StreamType,
        durationSeconds: Long = 0L,
        hlsUrl: String = "https://manifest.googlevideo.com/api/manifest/hls_variant/expire/999/c/IOS/file/index.m3u8",
    ): StreamInfo {
        return StreamInfo(
            0,
            "https://www.youtube.com/watch?v=live1234567",
            "https://www.youtube.com/watch?v=live1234567",
            streamType,
            "live1234567",
            "Siaran Langsung Berita 24 Jam",
            0,
        ).apply {
            this.duration = durationSeconds
            this.hlsUrl = hlsUrl
            this.uploaderName = "Channel Berita Live"
            this.videoStreams = emptyList()
            this.videoOnlyStreams = emptyList()
            this.audioStreams = emptyList()
        }
    }

    @Test
    fun `live stream with zero duration is detected and populates live qualities`() {
        val info = createBaseStreamInfo(streamType = StreamType.LIVE_STREAM, durationSeconds = 0L)
        val bundle = StreamSelector.select(info = info, maxHeight = 0, context = null)

        assertTrue("Stream live standar harus terdeteksi isLive = true", bundle.isLive)
        assertEquals(info.hlsUrl, bundle.hlsUrl)
        assertEquals(0, bundle.selectedHeight)
        assertEquals(listOf(1080, 720, 480, 360, 240, 144), bundle.availableQualities.map { it.height })
        assertTrue(bundle.availableQualities.all { it.url == info.hlsUrl && it.isMuxed })
    }

    @Test
    fun `dvr live stream with positive duration is still treated as live`() {
        val info = createBaseStreamInfo(streamType = StreamType.LIVE_STREAM, durationSeconds = 7200L)
        val bundle = StreamSelector.select(info = info, maxHeight = 720, context = null)

        assertTrue("Live stream DVR dengan duration > 0 tidak boleh jatuh ke jalur VOD", bundle.isLive)
        assertEquals(info.hlsUrl, bundle.hlsUrl)
        assertEquals(720, bundle.selectedHeight)
        assertFalse(bundle.availableQualities.isEmpty())
    }

    @Test
    fun `audio live stream and hls-only fallback are treated as live`() {
        val audioLive = createBaseStreamInfo(streamType = StreamType.AUDIO_LIVE_STREAM, durationSeconds = 0L)
        val audioBundle = StreamSelector.select(info = audioLive, maxHeight = 0, context = null)
        assertTrue(audioBundle.isLive)
        assertEquals(audioLive.hlsUrl, audioBundle.hlsUrl)

        val hlsOnlyFallback = createBaseStreamInfo(streamType = StreamType.POST_LIVE_STREAM, durationSeconds = 3600L)
        val fallbackBundle = StreamSelector.select(info = hlsOnlyFallback, maxHeight = 480, context = null)
        assertTrue(fallbackBundle.isLive)
        assertEquals(480, fallbackBundle.selectedHeight)
    }

    @Test
    fun `stream without hls or progressive streams is not flagged as live`() {
        val info = createBaseStreamInfo(streamType = StreamType.VIDEO_STREAM, durationSeconds = 300L, hlsUrl = "")
        val bundle = StreamSelector.select(info = info, maxHeight = 720, context = null)

        assertFalse(bundle.isLive)
        assertTrue(bundle.hlsUrl.isNullOrEmpty())
    }

    @Test
    fun `subtitle helper normalizes indonesian language code and strips srv3 to ttml`() {
        assertEquals("id", StreamSelector.normalizeSubtitleLangCode("in"))
        assertEquals("id-ID", StreamSelector.normalizeSubtitleLangCode("in-ID"))
        assertEquals("Bahasa Indonesia", StreamSelector.cleanSubtitleLanguageName("id", "Indonesian"))

        val rawUrl = "https://www.youtube.com/api/timedtext?v=abc123&fmt=srv3&lang=id"
        val ttmlUrl = StreamSelector.formatCleanTtmlUrl(rawUrl)
        assertFalse(ttmlUrl.contains("fmt=srv3"))
        assertTrue(ttmlUrl.endsWith("&fmt=ttml"))
    }

    @Test
    fun `portrait shorts resolutions normalize from 144p to highest and ignore pixel height inflation`() {
        assertEquals(144, StreamSelector.resolveNominalHeight("144p", width = 144, height = 256))
        assertEquals(240, StreamSelector.resolveNominalHeight("240p", width = 240, height = 426))
        assertEquals(360, StreamSelector.resolveNominalHeight("360p", width = 360, height = 640))
        assertEquals(480, StreamSelector.resolveNominalHeight("480p", width = 480, height = 854))
        assertEquals(720, StreamSelector.resolveNominalHeight("720p60", width = 720, height = 1280))
        assertEquals(1080, StreamSelector.resolveNominalHeight("1080p", width = 1080, height = 1920))
        assertEquals(1080, StreamSelector.resolveNominalHeight("1920p", width = 1080, height = 1920))
        assertEquals(2160, StreamSelector.resolveNominalHeight("", width = 2160, height = 3840))
        assertEquals(1080, StreamSelector.resolveNominalHeight("1080p", width = 1920, height = 800))

        val portraitSpecs = listOf(
            Triple(144, 256, "144p"),
            Triple(240, 426, "240p"),
            Triple(360, 640, "360p"),
            Triple(480, 854, "480p"),
            Triple(720, 1280, "720p"),
            Triple(1080, 1920, "1080p"),
            Triple(1440, 2560, "1440p"),
            Triple(2160, 3840, "2160p"),
        )
        val portraitStreams = portraitSpecs.mapIndexed { idx, (w, h, resLabel) ->
            val itag = org.schabi.newpipe.extractor.services.youtube.ItagItem(
                400 + idx,
                org.schabi.newpipe.extractor.services.youtube.ItagItem.ItagType.VIDEO_ONLY,
                org.schabi.newpipe.extractor.MediaFormat.MPEG_4,
                resLabel,
            ).apply {
                width = w
                height = h
                codec = "avc1.640028"
            }
            org.schabi.newpipe.extractor.stream.VideoStream.Builder()
                .setId("v_$w")
                .setContent("https://example.com/v_$w.mp4", true)
                .setMediaFormat(org.schabi.newpipe.extractor.MediaFormat.MPEG_4)
                .setDeliveryMethod(org.schabi.newpipe.extractor.stream.DeliveryMethod.PROGRESSIVE_HTTP)
                .setIsVideoOnly(true)
                .setResolution(resLabel)
                .setItagItem(itag)
                .build()
        }
        val audioStream = org.schabi.newpipe.extractor.stream.AudioStream.Builder()
            .setId("a_140")
            .setContent("https://example.com/a.m4a", true)
            .setMediaFormat(org.schabi.newpipe.extractor.MediaFormat.M4A)
            .setDeliveryMethod(org.schabi.newpipe.extractor.stream.DeliveryMethod.PROGRESSIVE_HTTP)
            .setAverageBitrate(128000)
            .build()

        val info = createBaseStreamInfo(
            streamType = StreamType.VIDEO_STREAM,
            durationSeconds = 30L,
            hlsUrl = "",
        ).apply {
            this.videoOnlyStreams = portraitStreams
            this.audioStreams = listOf(audioStream)
        }

        val bundle144 = StreamSelector.select(info = info, maxHeight = 144, context = null)
        assertEquals(listOf(0, 2160, 1440, 1080, 720, 480, 360, 240, 144), bundle144.availableQualities.map { it.height })
        assertEquals(144, bundle144.selectedHeight)
        assertEquals("https://example.com/v_144.mp4", bundle144.selectedVideoUrl)

        val picked1080 = StreamSelector.resolveStreamForQuality(bundle144, requestedHeight = 1080, context = null)
        assertEquals(1080, picked1080?.height)
        assertEquals("https://example.com/v_1080.mp4", picked1080?.url)

        val pickedHighest = StreamSelector.resolveStreamForQuality(bundle144, requestedHeight = 2160, context = null)
        assertEquals(2160, pickedHighest?.height)
        assertEquals("https://example.com/v_2160.mp4", pickedHighest?.url)
    }
}
