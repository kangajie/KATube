package id.katube.player

import android.os.Build
import androidx.annotation.DrawableRes
import id.katube.R

/**
 * Spesifikasi visual & aksi untuk tombol pengulangan (Repeat) pada notifikasi media.
 */
data class NotificationRepeatSpec(
    @DrawableRes val iconRes: Int,
    val label: String,
    val isActive: Boolean,
)

/**
 * Pembantu murni untuk konfigurasi notifikasi pemutar KATube:
 * tombol aksi 5-slot (Previous, Play/Pause, Next, Repeat, Close), judul/subjudul,
 * serta warna aksen emas KATube agar tetap kontras di Android 8+ maupun Android modern.
 */
object PlaybackNotificationHelper {
    const val CUSTOM_ACTION_REPEAT = "id.katube.action.REPEAT"
    const val CUSTOM_ACTION_CLOSE = "id.katube.action.CLOSE"
    const val EXTRA_CUSTOM_ACTION = "extra_custom_action"

    const val REQUEST_CODE_REPEAT = 3001
    const val REQUEST_CODE_CLOSE = 3002

    // GoldDark (#B88700) — mempertahankan citra emas KATube dengan kontras tajam di panel notifikasi
    const val KATUBE_NOTIFICATION_COLOR: Int = 0xFFB88700.toInt()

    /**
     * Tampilan notifikasi 5-tombol khusus (Previous, Play/Pause, Next, Repeat, Close X)
     * diterapkan khusus untuk Android 8.0 / 8.1 (API 26–27). Android 9+ tetap memakai tampilan asal.
     */
    fun shouldUseAndroid8NotificationLayout(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt <= Build.VERSION_CODES.O_MR1

    fun resolveRepeatSpec(mode: RepeatMode): NotificationRepeatSpec = when (mode) {
        RepeatMode.OFF -> NotificationRepeatSpec(
            iconRes = R.drawable.ic_notif_repeat_off,
            label = "Ulangi: Mati",
            isActive = false,
        )
        RepeatMode.ALL -> NotificationRepeatSpec(
            iconRes = R.drawable.ic_notif_repeat_all,
            label = "Ulangi: Semua",
            isActive = true,
        )
        RepeatMode.ONE -> NotificationRepeatSpec(
            iconRes = R.drawable.ic_notif_repeat_one,
            label = "Ulangi: Satu video",
            isActive = true,
        )
    }

    fun requestCodeForCustomAction(customAction: String): Int = when (customAction) {
        CUSTOM_ACTION_REPEAT -> REQUEST_CODE_REPEAT
        CUSTOM_ACTION_CLOSE -> REQUEST_CODE_CLOSE
        else -> 3100 + (customAction.hashCode() and 0x0FFF)
    }

    fun resolveNotificationTitle(
        bundleTitle: String?,
        itemTitle: CharSequence?,
        metadataTitle: CharSequence?,
        displayTitle: CharSequence?,
        fallbackAppName: CharSequence,
    ): CharSequence {
        return bundleTitle?.takeIf { it.isNotBlank() }
            ?: itemTitle?.takeIf { it.isNotBlank() }
            ?: metadataTitle?.takeIf { it.isNotBlank() }
            ?: displayTitle?.takeIf { it.isNotBlank() }
            ?: fallbackAppName
    }

    fun resolveNotificationSubtitle(
        bundleArtist: String?,
        itemArtist: CharSequence?,
        metadataArtist: CharSequence?,
        subtitle: CharSequence?,
    ): CharSequence? {
        return bundleArtist?.takeIf { it.isNotBlank() }
            ?: itemArtist?.takeIf { it.isNotBlank() }
            ?: metadataArtist?.takeIf { it.isNotBlank() }
            ?: subtitle?.takeIf { it.isNotBlank() }
    }

    /**
     * Menghitung timestamp mulai (`when`) untuk timer kronometer notifikasi agar sinkron
     * dengan posisi pemutaran saat ini, atau `null` jika video sedang dijeda/live/kecepatan non-1x.
     */
    fun computePlaybackChronometerStartMs(
        isPlaying: Boolean,
        isPlayingAd: Boolean,
        isLiveOrDynamic: Boolean,
        playbackSpeed: Float,
        currentPositionMs: Long,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): Long? {
        if (!isPlaying || isPlayingAd || isLiveOrDynamic || playbackSpeed != 1f) {
            return null
        }
        return nowEpochMs - currentPositionMs.coerceAtLeast(0L)
    }
}
