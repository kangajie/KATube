package id.katube

import android.app.Application
import okhttp3.OkHttpClient
import dagger.hilt.android.HiltAndroidApp
import id.katube.core.network.OkHttpDownloader
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Application class — titik masuk utama.
 * Inisialisasi NewPipeExtractor di sini agar siap sebelum Activity manapun dibuat.
 */
@HiltAndroidApp
class KATubeApp : Application() {

    // OkHttpClient disuntik Hilt setelah @HiltAndroidApp aktif
    @Inject
    lateinit var okHttpClient: OkHttpClient

    @Inject
    lateinit var recommendationNotificationManager: id.katube.data.notification.RecommendationNotificationManager

    @Inject
    lateinit var preferencesRepository: id.katube.data.preferences.UserPreferencesRepository

    override fun onCreate() {
        super.onCreate()
        setupGlobalCrashHandler()
        initNewPipe()
        initCoilCache()
        initRecommendationNotifications()
        applyStoredLocalization()
    }

    private fun setupGlobalCrashHandler() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            android.util.Log.e("KATubeApp", "Uncaught exception on thread: ${thread.name}", throwable)
            try {
                val logFile = java.io.File(filesDir, "katube_crash.log")
                val timestamp = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())
                logFile.appendText("[$timestamp] [${thread.name}] ${throwable.stackTraceToString()}\n\n")
            } catch (_: Exception) {}

            // Prevent app termination from ForegroundServiceStartNotAllowedException on Android 12+
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                if (throwable is android.app.ForegroundServiceStartNotAllowedException) {
                    android.util.Log.w("KATubeApp", "Swallowed ForegroundServiceStartNotAllowedException to prevent app crash")
                    return@setDefaultUncaughtExceptionHandler
                }
            }

            // Prevent crash from Compose duplicate key IllegalArgumentException
            if (throwable is IllegalArgumentException && throwable.message?.contains("key", ignoreCase = true) == true) {
                android.util.Log.w("KATubeApp", "Swallowed Compose key exception to prevent app crash", throwable)
                return@setDefaultUncaughtExceptionHandler
            }

            // Prevent crash from network socket resets, pipe breaks, or cancellation in background
            if (throwable is java.io.IOException || throwable is java.util.concurrent.CancellationException) {
                android.util.Log.w("KATubeApp", "Swallowed network/cancellation exception to prevent app crash", throwable)
                return@setDefaultUncaughtExceptionHandler
            }

            // Prevent crash from OEM ConnectivityThread / ConnectivityManager SecurityException on network switches
            val isConnectivityThread = thread.name.contains("ConnectivityThread", ignoreCase = true)
            val isConnectivityStack = throwable.stackTraceToString().contains("ConnectivityManager", ignoreCase = true)
            if (isConnectivityThread || (throwable is SecurityException && isConnectivityStack)) {
                android.util.Log.w("KATubeApp", "Swallowed ConnectivityManager thread exception on network transition", throwable)
                return@setDefaultUncaughtExceptionHandler
            }

            // Prevent crash from transient MediaCodec error
            if (throwable is android.media.MediaCodec.CodecException || throwable.cause is android.media.MediaCodec.CodecException) {
                android.util.Log.w("KATubeApp", "Swallowed MediaCodec exception to prevent app crash", throwable)
                return@setDefaultUncaughtExceptionHandler
            }

            defaultHandler?.uncaughtException(thread, throwable)
        }
    }

    private fun applyStoredLocalization() {
        val handler = CoroutineExceptionHandler { _, throwable ->
            android.util.Log.w("KATubeApp", "Localization init error ignored", throwable)
        }
        CoroutineScope(Dispatchers.IO + SupervisorJob() + handler).launch {
            try {
                if (::preferencesRepository.isInitialized) {
                    val country = preferencesRepository.contentCountry.first()
                    val lang = preferencesRepository.appLanguage.first()
                    val langCode = if (lang.contains("English", ignoreCase = true)) "en" else "id"
                    NewPipe.init(
                        NewPipe.getDownloader(),
                        Localization(langCode, country),
                        ContentCountry(country)
                    )
                }
            } catch (_: Exception) {}
        }
    }

    private fun initNewPipe() {
        val client = if (::okHttpClient.isInitialized) {
            okHttpClient
        } else {
            val dispatcher = okhttp3.Dispatcher().apply {
                maxRequests = 64
                maxRequestsPerHost = 20
            }
            OkHttpClient.Builder()
                .dispatcher(dispatcher)
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .build()
        }

        NewPipe.init(
            OkHttpDownloader(client),
            Localization("id", "ID"),
            ContentCountry("ID")
        )
    }

    private fun initCoilCache() {
        val client = if (::okHttpClient.isInitialized) okHttpClient else OkHttpClient()
        val imageLoader = coil.ImageLoader.Builder(this)
            .okHttpClient(client)
            .memoryCache {
                coil.memory.MemoryCache.Builder(this)
                    .maxSizePercent(0.18) // Alokasikan 18% heap memory (ringan & cukup untuk ratusan item thumbnail)
                    .build()
            }
            .diskCache {
                coil.disk.DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache"))
                    .maxSizeBytes(100L * 1024 * 1024) // 100 MB Cache Disk Thumbnail agar browsing sat-set & hemat kuota
                    .build()
            }
            .crossfade(150) // Transisi gambar halus tanpa kedip
            .allowRgb565(true) // Hemat 50% memori bitmap RAM untuk thumbnail video
            .networkObserverEnabled(false) // Hindari callback ConnectivityManager ekstra saat transisi jaringan
            .respectCacheHeaders(false)
            .build()

        coil.Coil.setImageLoader(imageLoader)
    }

    private fun initRecommendationNotifications() {
        if (::recommendationNotificationManager.isInitialized) {
            try {
                recommendationNotificationManager.setupNotificationChannel()
                recommendationNotificationManager.scheduleDailyRecommendations()
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }
}
