package id.katube

import id.katube.core.util.JdkBackportCompat
import id.katube.core.util.canEnterPictureInPictureCompat
import id.katube.core.util.clampPipAspectRatio
import id.katube.core.util.shouldUseTextureViewPlayer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.nio.charset.StandardCharsets

class AndroidCompatUtilsTest {

    @Test
    fun `texture view is forced for android 8 and miniplayer`() {
        assertTrue(shouldUseTextureViewPlayer(sdkInt = 26, isMiniPlayer = false))
        assertTrue(shouldUseTextureViewPlayer(sdkInt = 27, isMiniPlayer = false))
        assertFalse(shouldUseTextureViewPlayer(sdkInt = 28, isMiniPlayer = false))
        assertFalse(shouldUseTextureViewPlayer(sdkInt = 34, isMiniPlayer = false))

        assertTrue(shouldUseTextureViewPlayer(sdkInt = 28, isMiniPlayer = true))
        assertTrue(shouldUseTextureViewPlayer(sdkInt = 34, isMiniPlayer = true))
    }

    @Test
    fun `pip compatibility requires api 26+ and system feature`() {
        assertFalse(canEnterPictureInPictureCompat(sdkInt = 25, hasPipFeature = true))
        assertFalse(canEnterPictureInPictureCompat(sdkInt = 26, hasPipFeature = false))
        assertFalse(canEnterPictureInPictureCompat(sdkInt = 27, hasPipFeature = false))
        assertTrue(canEnterPictureInPictureCompat(sdkInt = 26, hasPipFeature = true))
        assertTrue(canEnterPictureInPictureCompat(sdkInt = 27, hasPipFeature = true))
        assertTrue(canEnterPictureInPictureCompat(sdkInt = 34, hasPipFeature = true))
    }

    @Test
    fun `pip aspect ratio is sanitized to safe android range`() {
        assertEquals(16 to 9, clampPipAspectRatio(0, 0))
        assertEquals(16 to 9, clampPipAspectRatio(-10, 9))
        assertEquals(1920 to 1080, clampPipAspectRatio(1920, 1080))
        assertEquals(1080 to 1920, clampPipAspectRatio(1080, 1920))

        val (wideW, wideH) = clampPipAspectRatio(500, 100)
        assertTrue(wideW.toFloat() / wideH.toFloat() <= 2.39f)

        val (tallW, tallH) = clampPipAspectRatio(100, 500)
        assertTrue(tallW.toFloat() / tallH.toFloat() >= 0.4184f)
    }

    @Test
    fun `jdk backport compat matches charset url encoding and exact int conversions`() {
        val raw = "video musik terbaru & populer!"
        val encoded = JdkBackportCompat.urlEncode(raw, StandardCharsets.UTF_8)
        assertEquals(raw, JdkBackportCompat.urlDecode(encoded, StandardCharsets.UTF_8))

        assertEquals(Int.MAX_VALUE, JdkBackportCompat.bigIntegerIntValueExact(BigInteger.valueOf(Int.MAX_VALUE.toLong())))
        assertEquals(Int.MIN_VALUE, JdkBackportCompat.bigIntegerIntValueExact(BigInteger.valueOf(Int.MIN_VALUE.toLong())))
        assertThrows(ArithmeticException::class.java) {
            JdkBackportCompat.bigIntegerIntValueExact(BigInteger.valueOf(Int.MAX_VALUE.toLong() + 1L))
        }
        assertThrows(ArithmeticException::class.java) {
            JdkBackportCompat.bigIntegerIntValueExact(BigInteger.valueOf(Int.MIN_VALUE.toLong() - 1L))
        }
    }
}
