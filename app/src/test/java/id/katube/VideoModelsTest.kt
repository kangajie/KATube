package id.katube

import id.katube.data.model.VideoItem
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoModelsTest {

    @Test
    fun `pure single video is accepted even with remix in title`() {
        val singleVideo = VideoItem(
            id = "dQw4w9WgXcQ",
            url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            title = "DJ Slow Remix Full Bass 2025",
            uploaderName = "Official Music Channel",
        )
        assertTrue(singleVideo.isPureSingleVideo())
    }

    @Test
    fun `nested mixes with valid 11-char video id are rejected`() {
        val radioMixWithVideoId = VideoItem(
            id = "abc123def45",
            url = "https://www.youtube.com/watch?v=abc123def45&list=RDabc123def45",
            title = "Mix - Dewa 19",
            uploaderName = "Dewa 19, Gigi, dan lainnya",
            isMix = true,
            playlistId = "RDabc123def45",
        )
        assertFalse(radioMixWithVideoId.isPureSingleVideo())

        val strippedFlagMix = VideoItem(
            id = "abc123def45",
            url = "https://www.youtube.com/watch?v=abc123def45",
            title = "Mix – Lagu Pop Indonesia",
            uploaderName = "YouTube",
            isMix = false,
            playlistId = null,
        )
        assertFalse(strippedFlagMix.isPureSingleVideo())

        val playlistIdOnlyMix = VideoItem(
            id = "xyz987uvw65",
            url = "https://www.youtube.com/watch?v=xyz987uvw65",
            title = "Lagu Santai",
            uploaderName = "Channel Resmi",
            isMix = false,
            playlistId = "RDCLAK5uy_test",
        )
        assertFalse(playlistIdOnlyMix.isPureSingleVideo())
    }

    @Test
    fun `standard playlist allows its own track but rejects nested mix`() {
        val ownTrack = VideoItem(
            id = "track123456",
            url = "https://www.youtube.com/watch?v=track123456&list=PLmyplaylist",
            title = "Lagu Satu",
            uploaderName = "Artis A",
            playlistId = "PLmyplaylist",
        )
        assertTrue(ownTrack.isPureSingleVideo(allowPlaylistId = "PLmyplaylist"))

        val nestedMix = VideoItem(
            id = "mixtr123456",
            url = "https://www.youtube.com/watch?v=mixtr123456&list=RDmixtr123456",
            title = "Mix - Artis A",
            uploaderName = "Artis A & others",
            isMix = true,
            playlistId = "RDmixtr123456",
        )
        assertFalse(nestedMix.isPureSingleVideo(allowPlaylistId = "PLmyplaylist"))
    }

    @Test
    fun `isShortVideo detects shorts signals while keeping regular videos`() {
        val flagShort = VideoItem(
            id = "short000001",
            url = "https://www.youtube.com/watch?v=short000001",
            title = "Highlight Gol Cepat",
            uploaderName = "Olahraga",
            durationSeconds = 35L,
            isShort = true,
        )
        val urlShort = VideoItem(
            id = "short000002",
            url = "https://www.youtube.com/shorts/short000002",
            title = "Lucu Banget",
            uploaderName = "Komedi",
            durationSeconds = 20L,
        )
        val rawTextShort = VideoItem(
            id = "short000003",
            url = "https://www.youtube.com/watch?v=short000003",
            title = "Trik HP",
            uploaderName = "YouTube Short",
            durationSeconds = 60L,
            rawDurationText = "Short",
        )
        val taggedShort = VideoItem(
            id = "short000004",
            url = "https://www.youtube.com/watch?v=short000004",
            title = "Momen Epik #shorts",
            uploaderName = "Gaming",
            durationSeconds = 45L,
        )
        val regularShortClip = VideoItem(
            id = "clip0000005",
            url = "https://www.youtube.com/watch?v=clip0000005",
            title = "Breaking News Cuplikan Kilat",
            uploaderName = "TV Nasional",
            durationSeconds = 48L,
        )
        val longVideoWithTag = VideoItem(
            id = "long0000006",
            url = "https://www.youtube.com/watch?v=long0000006",
            title = "Podcast Seru Bahas Viral #shorts",
            uploaderName = "Podcast ID",
            durationSeconds = 1800L,
        )

        assertTrue(flagShort.isShortVideo())
        assertTrue(urlShort.isShortVideo())
        assertTrue(rawTextShort.isShortVideo())
        assertTrue(taggedShort.isShortVideo())
        assertTrue(flagShort.isPureSingleVideo())
        assertFalse(regularShortClip.isShortVideo())
        assertFalse(longVideoWithTag.isShortVideo())
    }
}
