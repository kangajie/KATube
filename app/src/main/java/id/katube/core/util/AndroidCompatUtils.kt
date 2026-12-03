package id.katube.core.util

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.view.LayoutInflater
import android.widget.Toast
import androidx.media3.ui.PlayerView
import id.katube.R
import kotlin.math.roundToInt

/**
 * Menelusuri [ContextWrapper] untuk menemukan [Activity] asal jika tersedia.
 * Penting pada Compose 1.7+ / Material3 1.3+ di mana Dialog dan ModalBottomSheet
 * membungkus [Context] dengan `ContextThemeWrapper` sehingga cast langsung `(context as Activity)`
 * berisiko crash.
 */
tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/**
 * Menjalankan [startActivity] secara aman dari berbagai konteks Compose (termasuk Dialog/BottomSheet
 * atau launcher non-Activity pada Android 8+), otomatis menambahkan [Intent.FLAG_ACTIVITY_NEW_TASK]
 * saat konteks bukan [Activity], serta menangkap error bila tidak ada aplikasi penangan.
 */
fun Context.safeStartActivity(
    intent: Intent,
    fallbackToast: String? = null,
): Boolean {
    val hostActivity = findActivity()
    val launchIntent = if (hostActivity != null) {
        intent
    } else {
        Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    return try {
        (hostActivity ?: this).startActivity(launchIntent)
        true
    } catch (_: ActivityNotFoundException) {
        if (!fallbackToast.isNullOrBlank()) {
            Toast.makeText(this, fallbackToast, Toast.LENGTH_SHORT).show()
        }
        false
    } catch (_: SecurityException) {
        if (!fallbackToast.isNullOrBlank()) {
            Toast.makeText(this, fallbackToast, Toast.LENGTH_SHORT).show()
        }
        false
    } catch (_: RuntimeException) {
        if (!fallbackToast.isNullOrBlank()) {
            Toast.makeText(this, fallbackToast, Toast.LENGTH_SHORT).show()
        }
        false
    }
}

/**
 * Menentukan apakah [PlayerView] perlu memakai `TextureView` alih-alih `SurfaceView`:
 * - Selalu `true` untuk MiniPlayer (butuh kliping sudut membulat & animasi drag di atas feed).
 * - `true` pada Android 8.0 / 8.1 (API 26–27) agar overlay menu/bottom sheet/dialog dan
 *   perubahan alpha/offset pada pemutar utama bebas masalah komposisi SurfaceView.
 */
fun shouldUseTextureViewPlayer(
    sdkInt: Int = Build.VERSION.SDK_INT,
    isMiniPlayer: Boolean = false,
): Boolean = isMiniPlayer || sdkInt <= Build.VERSION_CODES.O_MR1

/**
 * Membuat instance [PlayerView] yang aman untuk versi Android saat ini.
 */
fun createCompatPlayerView(
    context: Context,
    isMiniPlayer: Boolean = false,
): PlayerView {
    return if (shouldUseTextureViewPlayer(isMiniPlayer = isMiniPlayer)) {
        (LayoutInflater.from(context).inflate(R.layout.view_compat_texture_player, null) as PlayerView)
    } else {
        PlayerView(context)
    }
}

/**
 * Memastikan perangkat mendukung Picture-in-Picture (API 26+ dan memiliki fitur sistem PiP).
 * Beberapa perangkat Android 8 Go / OEM tidak menyertakan [PackageManager.FEATURE_PICTURE_IN_PICTURE]
 * sehingga memanggil `enterPictureInPictureMode` langsung akan menyebabkan `IllegalStateException`.
 */
fun canEnterPictureInPictureCompat(
    sdkInt: Int = Build.VERSION.SDK_INT,
    hasPipFeature: Boolean,
): Boolean = sdkInt >= Build.VERSION_CODES.O && hasPipFeature

fun Context.supportsPictureInPicture(): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
    val hasFeature = try {
        packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
    } catch (_: Exception) {
        false
    }
    return canEnterPictureInPictureCompat(Build.VERSION.SDK_INT, hasFeature)
}

/**
 * Membatasi rasio aspek PiP ke rentang aman Android (`[0.42f, 2.38f]`) agar tidak memicu
 * `IllegalArgumentException` pada API 26+. Default ke `16:9` jika dimensi tidak valid.
 */
fun clampPipAspectRatio(width: Int, height: Int): Pair<Int, Int> {
    if (width <= 0 || height <= 0) return 16 to 9
    val rawRatio = width.toFloat() / height.toFloat()
    val clamped = rawRatio.coerceIn(0.42f, 2.38f)
    return if (clamped == rawRatio) {
        width to height
    } else {
        (clamped * 1000f).roundToInt().coerceAtLeast(420) to 1000
    }
}
