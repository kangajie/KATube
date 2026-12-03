package id.katube

import id.katube.core.util.AdaptiveBandwidthTracker
import id.katube.data.extractor.DashManifestBuilder
import id.katube.data.extractor.DashRepresentationSpec
import id.katube.data.extractor.StreamSelector
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DashAndBandwidthTest {

    @Before
    fun setUp() {
        AdaptiveBandwidthTracker.reset()
    }

    @After
    fun tearDown() {
        AdaptiveBandwidthTracker.reset()
    }

    private fun sampleVideo(
        id: String,
        nominalHeight: Int,
        width: Int,
        height: Int,
        bandwidth: Int,
        url: String = "https://example.com/videoplayback?itag=$id&mime=video%2Fmp4&expire=123",
        initStart: Int = 0,
        initEnd: Int = 699,
        indexStart: Int = 700,
        indexEnd: Int = 1299,
    ) = DashRepresentationSpec(
        id = id,
        url = url,
        mimeType = "video/mp4",
        codecs = "avc1.4d401f",
        bandwidth = bandwidth,
        width = width,
        height = height,
        fps = 30,
        nominalHeight = nominalHeight,
        initStart = initStart,
        initEnd = initEnd,
        indexStart = indexStart,
        indexEnd = indexEnd,
    )

    private fun sampleAudio(
        url: String = "https://example.com/videoplayback?itag=140&mime=audio%2Fmp4&clen=456",
        initStart: Int = 0,
        initEnd: Int = 631,
        indexStart: Int = 632,
        indexEnd: Int = 1099,
    ) = DashRepresentationSpec(
        id = "a_0",
        url = url,
        mimeType = "audio/mp4",
        codecs = "mp4a.40.2",
        bandwidth = 128_000,
        initStart = initStart,
        initEnd = initEnd,
        indexStart = indexStart,
        indexEnd = indexEnd,
    )

    @Test
    fun `buildFromSpecs generates valid MPD XML, escapes ampersands, and sorts resolutions ascending`() {
        val mpd = DashManifestBuilder.buildFromSpecs(
            videoTracks = listOf(
                sampleVideo(id = "v_720", nominalHeight = 720, width = 1280, height = 720, bandwidth = 2_200_000),
                sampleVideo(id = "v_144", nominalHeight = 144, width = 256, height = 144, bandwidth = 160_000),
                sampleVideo(id = "v_360", nominalHeight = 360, width = 640, height = 360, bandwidth = 650_000),
                // Duplicate height should be deduplicated cleanly
                sampleVideo(id = "v_360_dup", nominalHeight = 360, width = 640, height = 360, bandwidth = 700_000),
            ),
            audioTracks = listOf(sampleAudio()),
            durationMs = 125_500L,
        )

        assertNotNull(mpd)
        val xml = mpd!!
        assertTrue(xml.contains("mediaPresentationDuration=\"PT125.500S\""))
        assertTrue(xml.contains("<AdaptationSet id=\"0\" contentType=\"video\""))
        assertTrue(xml.contains("<AdaptationSet id=\"1\" contentType=\"audio\""))
        assertTrue(xml.contains("&amp;mime=video%2Fmp4&amp;expire=123"))
        assertTrue(xml.contains("<Initialization range=\"0-699\"/>"))
        assertTrue(xml.contains("<SegmentBase indexRange=\"700-1299\">"))

        val idx144 = xml.indexOf("id=\"v_144\"")
        val idx360 = xml.indexOf("id=\"v_360\"")
        val idx720 = xml.indexOf("id=\"v_720\"")
        assertTrue(idx144 in 0 until idx360)
        assertTrue(idx360 in 0 until idx720)
        assertEquals(-1, xml.indexOf("id=\"v_360_dup\""))
    }

    @Test
    fun `buildFromSpecs rejects zero duration, single video track, missing audio, and invalid byte ranges`() {
        val v144 = sampleVideo(id = "v_144", nominalHeight = 144, width = 256, height = 144, bandwidth = 160_000)
        val v360 = sampleVideo(id = "v_360", nominalHeight = 360, width = 640, height = 360, bandwidth = 650_000)
        val audio = sampleAudio()

        assertNull(DashManifestBuilder.buildFromSpecs(listOf(v144, v360), listOf(audio), durationMs = 0L))
        assertNull(DashManifestBuilder.buildFromSpecs(listOf(v144), listOf(audio), durationMs = 60_000L))
        assertNull(DashManifestBuilder.buildFromSpecs(listOf(v144, v360), emptyList(), durationMs = 60_000L))

        val badInitRange = sampleVideo(
            id = "v_bad_init",
            nominalHeight = 480,
            width = 854,
            height = 480,
            bandwidth = 1_100_000,
            initStart = 500,
            initEnd = 500, // invalid: initEnd <= initStart
        )
        val badIndexOrder = sampleVideo(
            id = "v_bad_idx",
            nominalHeight = 720,
            width = 1280,
            height = 720,
            bandwidth = 2_200_000,
            initStart = 0,
            initEnd = 700,
            indexStart = 700, // invalid: indexStart <= initEnd
            indexEnd = 1200,
        )
        // With both v480 and v720 rejected, only 1 valid video track (v144) remains -> returns null
        assertNull(
            DashManifestBuilder.buildFromSpecs(
                listOf(v144, badInitRange, badIndexOrder),
                listOf(audio),
                durationMs = 60_000L,
            )
        )
    }

    @Test
    fun `AdaptiveBandwidthTracker ignores tiny samples, smooths EWMA throughput, and resets cleanly`() {
        assertEquals(0L, AdaptiveBandwidthTracker.getEstimatedBitrateBps())

        // Below minimum bytes (24 KiB) or minimum elapsed ms (20 ms) should be ignored
        AdaptiveBandwidthTracker.recordTransfer(bytes = 8 * 1024L, elapsedMs = 100L)
        AdaptiveBandwidthTracker.recordTransfer(bytes = 256 * 1024L, elapsedMs = 10L)
        assertEquals(0L, AdaptiveBandwidthTracker.getEstimatedBitrateBps())

        // First valid sample: 1,000,000 bytes in 1000ms = 8,000,000 bps
        AdaptiveBandwidthTracker.recordTransfer(bytes = 1_000_000L, elapsedMs = 1_000L)
        assertEquals(8_000_000L, AdaptiveBandwidthTracker.getEstimatedBitrateBps())

        // Second valid sample: 250,000 bytes in 1000ms = 2,000,000 bps
        // EWMA: (8,000,000 * 65 + 2,000,000 * 35) / 100 = 5,900,000 bps
        AdaptiveBandwidthTracker.recordTransfer(bytes = 250_000L, elapsedMs = 1_000L)
        assertEquals(5_900_000L, AdaptiveBandwidthTracker.getEstimatedBitrateBps())

        AdaptiveBandwidthTracker.reset()
        assertEquals(0L, AdaptiveBandwidthTracker.getEstimatedBitrateBps())
    }

    @Test
    fun `AdaptiveBandwidthTracker recommendHeightForBitrateBps maps throughput with safety margin and cellular cap`() {
        assertEquals(480, AdaptiveBandwidthTracker.recommendHeightForBitrateBps(0L, isCellular = false))
        assertEquals(360, AdaptiveBandwidthTracker.recommendHeightForBitrateBps(0L, isCellular = true))

        assertEquals(144, AdaptiveBandwidthTracker.recommendHeightForBitrateBps(400_000L, isCellular = false))
        assertEquals(240, AdaptiveBandwidthTracker.recommendHeightForBitrateBps(600_000L, isCellular = false))
        assertEquals(360, AdaptiveBandwidthTracker.recommendHeightForBitrateBps(1_200_000L, isCellular = false))
        assertEquals(480, AdaptiveBandwidthTracker.recommendHeightForBitrateBps(2_200_000L, isCellular = false))
        assertEquals(720, AdaptiveBandwidthTracker.recommendHeightForBitrateBps(4_500_000L, isCellular = false))
        assertEquals(1080, AdaptiveBandwidthTracker.recommendHeightForBitrateBps(9_000_000L, isCellular = false))
        assertEquals(720, AdaptiveBandwidthTracker.recommendHeightForBitrateBps(9_000_000L, isCellular = true))
    }

    @Test
    fun `detectSingleSelectedTrackIndex returns index only for single manual lock and null for multi-track Auto ABR`() {
        assertNull(StreamSelector.detectSingleSelectedTrackIndex(listOf(true, true, true, true, true)))
        assertNull(StreamSelector.detectSingleSelectedTrackIndex(listOf(false, false, false)))
        assertEquals(0, StreamSelector.detectSingleSelectedTrackIndex(listOf(true, false, false)))
        assertEquals(3, StreamSelector.detectSingleSelectedTrackIndex(listOf(false, false, false, true, false)))
    }

    @Test
    fun `resolveDashTrackNominalHeight maps DASH IDs and rendered dimensions across aspect ratios accurately`() {
        assertEquals(720, StreamSelector.resolveDashTrackNominalHeight("v_4_720", 1280, 720))
        assertEquals(1080, StreamSelector.resolveDashTrackNominalHeight("v_5_1080", 1920, 804))
        assertEquals(144, StreamSelector.resolveDashTrackNominalHeight("v_0_144", 256, 144))

        // Rendered VideoSize fallback without DASH track ID
        assertEquals(720, StreamSelector.resolveDashTrackNominalHeight(null, 1280, 720))
        assertEquals(1080, StreamSelector.resolveDashTrackNominalHeight(null, 1080, 1920))
        assertEquals(1080, StreamSelector.resolveDashTrackNominalHeight(null, 1920, 804))
        assertEquals(480, StreamSelector.resolveDashTrackNominalHeight(null, 640, 480))
        assertEquals(144, StreamSelector.resolveDashTrackNominalHeight(null, 256, 144))
    }
}
