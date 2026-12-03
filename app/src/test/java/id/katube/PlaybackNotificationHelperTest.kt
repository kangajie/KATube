package id.katube

import id.katube.player.PlaybackNotificationHelper
import id.katube.player.RepeatMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackNotificationHelperTest {

    @Test
    fun `repeat spec maps all modes cleanly with distinct icons and labels`() {
        val off = PlaybackNotificationHelper.resolveRepeatSpec(RepeatMode.OFF)
        val all = PlaybackNotificationHelper.resolveRepeatSpec(RepeatMode.ALL)
        val one = PlaybackNotificationHelper.resolveRepeatSpec(RepeatMode.ONE)

        assertFalse(off.isActive)
        assertTrue(all.isActive)
        assertTrue(one.isActive)
        assertEquals(R.drawable.ic_notif_repeat_off, off.iconRes)
        assertEquals(R.drawable.ic_notif_repeat_all, all.iconRes)
        assertEquals(R.drawable.ic_notif_repeat_one, one.iconRes)
    }

    @Test
    fun `custom action request codes do not collide`() {
        val repeatCode = PlaybackNotificationHelper.requestCodeForCustomAction(
            PlaybackNotificationHelper.CUSTOM_ACTION_REPEAT,
        )
        val closeCode = PlaybackNotificationHelper.requestCodeForCustomAction(
            PlaybackNotificationHelper.CUSTOM_ACTION_CLOSE,
        )
        assertNotEquals(repeatCode, closeCode)
    }

    @Test
    fun `title and subtitle fallback chain ignores blank values`() {
        val title = PlaybackNotificationHelper.resolveNotificationTitle(
            bundleTitle = "   ",
            itemTitle = null,
            metadataTitle = "Judul Video",
            displayTitle = "Display",
            fallbackAppName = "KATube",
        )
        assertEquals("Judul Video", title)

        val fallback = PlaybackNotificationHelper.resolveNotificationTitle(
            bundleTitle = null,
            itemTitle = "",
            metadataTitle = " ",
            displayTitle = null,
            fallbackAppName = "KATube",
        )
        assertEquals("KATube", fallback)

        val subtitle = PlaybackNotificationHelper.resolveNotificationSubtitle(
            bundleArtist = null,
            itemArtist = "",
            metadataArtist = null,
            subtitle = "  ",
        )
        assertNull(subtitle)
    }

    @Test
    fun `playback chronometer start time matches current position when playing normally`() {
        val now = 1_700_000_000_000L
        assertEquals(
            now - 56_000L,
            PlaybackNotificationHelper.computePlaybackChronometerStartMs(
                isPlaying = true,
                isPlayingAd = false,
                isLiveOrDynamic = false,
                playbackSpeed = 1f,
                currentPositionMs = 56_000L,
                nowEpochMs = now,
            ),
        )
        assertNull(
            PlaybackNotificationHelper.computePlaybackChronometerStartMs(
                isPlaying = false,
                isPlayingAd = false,
                isLiveOrDynamic = false,
                playbackSpeed = 1f,
                currentPositionMs = 56_000L,
                nowEpochMs = now,
            ),
        )
        assertNull(
            PlaybackNotificationHelper.computePlaybackChronometerStartMs(
                isPlaying = true,
                isPlayingAd = false,
                isLiveOrDynamic = true,
                playbackSpeed = 1f,
                currentPositionMs = 56_000L,
                nowEpochMs = now,
            ),
        )
    }

    @Test
    fun `custom 5-button notification layout is enabled only on android 8`() {
        assertTrue(PlaybackNotificationHelper.shouldUseAndroid8NotificationLayout(sdkInt = 26))
        assertTrue(PlaybackNotificationHelper.shouldUseAndroid8NotificationLayout(sdkInt = 27))
        assertFalse(PlaybackNotificationHelper.shouldUseAndroid8NotificationLayout(sdkInt = 28))
        assertFalse(PlaybackNotificationHelper.shouldUseAndroid8NotificationLayout(sdkInt = 31))
        assertFalse(PlaybackNotificationHelper.shouldUseAndroid8NotificationLayout(sdkInt = 33))
        assertFalse(PlaybackNotificationHelper.shouldUseAndroid8NotificationLayout(sdkInt = 34))
    }
}
