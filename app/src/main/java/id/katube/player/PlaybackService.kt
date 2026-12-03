package id.katube.player

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.graphics.drawable.IconCompat
import com.google.common.collect.ImmutableList
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import okhttp3.OkHttpClient
import javax.inject.Named
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.dash.manifest.DashManifestParser
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.source.SingleSampleMediaSource
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import id.katube.R
import javax.inject.Inject
import dagger.hilt.android.AndroidEntryPoint
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaStyleNotificationHelper
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.FutureCallback
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Layanan pemutar latar belakang AndroidX Media3 (MediaSessionService).
 * Memutar video & audio di latar belakang, menangani notifikasi sistem secara persisten,
 * dan menggabungkan stream terpisah (MergingMediaSource) secara otomatis.
 */
@UnstableApi
@AndroidEntryPoint
class PlaybackService : MediaSessionService() {

    companion object {
        const val PLAYBACK_NOTIFICATION_ID = 1001
        const val PLAYBACK_CHANNEL_ID = "katube_playback_channel_v2"
        private const val ACTION_KATUBE_MEDIA_COMMAND = "id.katube.action.MEDIA_COMMAND"
        private const val EXTRA_MEDIA_COMMAND = "extra_media_command"

        @Volatile
        var isForegroundRunning: Boolean = false
            private set
    }

    @Inject
    lateinit var playerController: PlayerController

    @Inject
    @Named("streamingClient")
    lateinit var streamingClient: OkHttpClient

    private var mediaSession: MediaSession? = null
    private var notificationProvider: MediaNotification.Provider? = null
    private var notificationActionFactory: MediaNotification.ActionFactory? = null
    private val useAndroid8CustomNotification: Boolean by lazy {
        PlaybackNotificationHelper.shouldUseAndroid8NotificationLayout()
    }
    private var currentArtworkDownloadJob: Job? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var notificationSequence = 0
    private var emptyStartGuardJob: Job? = null

    @Volatile
    private var currentArtworkVideoId: String? = null
    @Volatile
    private var currentArtworkBytes: ByteArray? = null

    private val serviceExceptionHandler = kotlinx.coroutines.CoroutineExceptionHandler { _, throwable ->
        android.util.Log.e("PlaybackService", "Caught unhandled coroutine exception", throwable)
    }
    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob() + serviceExceptionHandler)

    private var serviceWakeLock: android.os.PowerManager.WakeLock? = null
    private var serviceWifiLock: android.net.wifi.WifiManager.WifiLock? = null

    private fun acquireServiceLocks() {
        try {
            serviceWakeLock?.acquire(30 * 60 * 1000L)
            if (serviceWifiLock?.isHeld != true) {
                serviceWifiLock?.acquire()
            }
        } catch (_: Exception) {}
    }

    private fun releaseServiceLocks() {
        if (playerController.isTransitioningAutoplay || playerController.isPreparingNewVideo) return
        try {
            if (serviceWakeLock?.isHeld == true) {
                serviceWakeLock?.release()
            }
            if (serviceWifiLock?.isHeld == true) {
                serviceWifiLock?.release()
            }
        } catch (_: Exception) {}
    }

    override fun onCreate() {
        super.onCreate()

        val powerManager = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        serviceWakeLock = powerManager?.newWakeLock(
            android.os.PowerManager.PARTIAL_WAKE_LOCK,
            "katube:playback_service_wakelock"
        )?.apply { setReferenceCounted(false) }

        val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
        serviceWifiLock = @Suppress("DEPRECATION") wifiManager?.createWifiLock(
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF
            },
            "katube:playback_service_wifilock"
        )?.apply { setReferenceCounted(false) }

        val extractorsFactory = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)

        val youtubeDataSourceFactory = YoutubeChunkedDataSource.Factory(this, streamingClient)
        val dataSourceFactory = DefaultDataSource.Factory(this, youtubeDataSourceFactory)

        // Kebijakan retry VOD progresif: cepat memulihkan glitch jaringan sesaat (300ms-1500ms) hingga 5x,
        // namun langsung meneruskan HTTP 403/404/410 agar PlayerController segera me-refresh URL baru
        val robustLoadErrorHandlingPolicy = object : androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy(5) {
            override fun getRetryDelayMsFor(loadErrorInfo: androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo): Long {
                val exc = loadErrorInfo.exception
                if (exc is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException &&
                    (exc.responseCode == 403 || exc.responseCode == 404 || exc.responseCode == 410)
                ) {
                    return C.TIME_UNSET
                }
                if (loadErrorInfo.errorCount >= 5) return C.TIME_UNSET
                return minOf(300L * loadErrorInfo.errorCount, 1500L)
            }
        }

        // Kebijakan retry khusus Live Stream HLS: toleran terhadap segmen 404 sesaat saat window live bergeser
        val hlsLoadErrorHandlingPolicy = object : androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy(8) {
            override fun getRetryDelayMsFor(loadErrorInfo: androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo): Long {
                val exc = loadErrorInfo.exception
                if (exc is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException &&
                    (exc.responseCode == 403 || exc.responseCode == 410)
                ) {
                    return C.TIME_UNSET
                }
                if (loadErrorInfo.errorCount >= 8) return C.TIME_UNSET
                return minOf(400L * loadErrorInfo.errorCount, 2500L)
            }
        }

        val progressiveFactory = ProgressiveMediaSource.Factory(dataSourceFactory, extractorsFactory as ExtractorsFactory)
            .setLoadErrorHandlingPolicy(robustLoadErrorHandlingPolicy)
        val dashFactory = DashMediaSource.Factory(dataSourceFactory)
            .setLoadErrorHandlingPolicy(robustLoadErrorHandlingPolicy)
        val hlsFactory = HlsMediaSource.Factory(dataSourceFactory)
            .setLoadErrorHandlingPolicy(hlsLoadErrorHandlingPolicy)
            .setAllowChunklessPreparation(true)

        val defaultMediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory, extractorsFactory as ExtractorsFactory)
            .setLoadErrorHandlingPolicy(robustLoadErrorHandlingPolicy)

        // Custom MediaSource.Factory yang mendukung MergingMediaSource & HLS serta mempertahankan metadata (Title, Artist, Artwork) dan Teks Subtitle
        val customMediaSourceFactory = object : MediaSource.Factory {
            override fun setDrmSessionManagerProvider(drmSessionManagerProvider: androidx.media3.exoplayer.drm.DrmSessionManagerProvider) = this
            override fun setLoadErrorHandlingPolicy(loadErrorHandlingPolicy: androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy) = this
            override fun getSupportedTypes(): IntArray = intArrayOf(C.CONTENT_TYPE_OTHER, C.CONTENT_TYPE_HLS)

            override fun createMediaSource(mediaItem: MediaItem): MediaSource {
                val extras: Bundle? = mediaItem.mediaMetadata.extras
                val isLive = extras?.getBoolean("is_live", false) == true
                val hlsUrl = extras?.getString("hls_url")
                val dashMpdXml = extras?.getString("dash_mpd_xml")
                val videoUrl = extras?.getString("video_url")
                val audioUrl = extras?.getString("audio_url")

                val subUrls = extras?.getStringArrayList("sub_urls").orEmpty()
                val subLangs = extras?.getStringArrayList("sub_langs").orEmpty()
                val subLabels = extras?.getStringArrayList("sub_labels").orEmpty()
                val subFormats = extras?.getStringArrayList("sub_formats").orEmpty()

                val subtitleConfigs = mutableListOf<MediaItem.SubtitleConfiguration>()
                for (i in subUrls.indices) {
                    val url = subUrls[i]
                    if (url.isBlank()) continue
                    val lang = subLangs.getOrNull(i).orEmpty()
                    val label = subLabels.getOrNull(i).orEmpty()
                    val format = subFormats.getOrNull(i).orEmpty()
                    val mimeType = if (format.contains("vtt", ignoreCase = true) && !format.contains("ttml", ignoreCase = true)) {
                        androidx.media3.common.MimeTypes.TEXT_VTT
                    } else {
                        androidx.media3.common.MimeTypes.APPLICATION_TTML
                    }
                    subtitleConfigs.add(
                        MediaItem.SubtitleConfiguration.Builder(android.net.Uri.parse(url))
                            .setId("sub_${i}_$lang")
                            .setMimeType(mimeType)
                            .setLanguage(lang)
                            .setLabel(label)
                            .setRoleFlags(C.ROLE_FLAG_SUBTITLE)
                            .build()
                    )
                }
                if (subtitleConfigs.isEmpty()) {
                    mediaItem.localConfiguration?.subtitleConfigurations?.let {
                        subtitleConfigs.addAll(it)
                    }
                }

                // 1. Live Stream
                if (isLive && !hlsUrl.isNullOrEmpty()) {
                    // Pasang LiveConfiguration dengan jarak aman ~10 detik dari live edge agar stabil
                    // terhadap segmen HLS 2-5 detik dan jitter jaringan seluler / Android 8.
                    val liveConfig = androidx.media3.common.MediaItem.LiveConfiguration.Builder()
                        .setTargetOffsetMs(10_000L)
                        .setMinOffsetMs(3_000L)
                        .setMaxOffsetMs(60_000L)
                        .setMinPlaybackSpeed(0.96f)
                        .setMaxPlaybackSpeed(1.04f)
                        .build()
                    val liveMediaItem = mediaItem.buildUpon()
                        .setUri(hlsUrl)
                        .setLiveConfiguration(liveConfig)
                        .setSubtitleConfigurations(subtitleConfigs)
                        .build()
                    return attachSubtitles(
                        primarySource = hlsFactory.createMediaSource(liveMediaItem),
                        subtitleConfigs = subtitleConfigs,
                        subDataSourceFactory = dataSourceFactory,
                    )
                }

                // 2. Mode Audio-Only eksplisit pengguna: putar stream audio murni
                if (playerController.isAudioOnly.value && !audioUrl.isNullOrEmpty()) {
                    val audioMediaItem = mediaItem.buildUpon()
                        .setUri(audioUrl)
                        .setSubtitleConfigurations(subtitleConfigs)
                        .build()
                    return attachSubtitles(
                        primarySource = progressiveFactory.createMediaSource(audioMediaItem),
                        subtitleConfigs = subtitleConfigs,
                        subDataSourceFactory = dataSourceFactory,
                    )
                }

                // 2.5 Adaptive MPEG-DASH (multi-kualitas + Auto adaptif real-time + pindah kualitas mulus tanpa cut audio)
                if (!dashMpdXml.isNullOrBlank()) {
                    try {
                        val manifestUri = android.net.Uri.parse(
                            "https://www.youtube.com/watch?v=${mediaItem.mediaId}"
                        )
                        val manifest = DashManifestParser().parse(
                            manifestUri,
                            java.io.ByteArrayInputStream(dashMpdXml.toByteArray(Charsets.UTF_8))
                        )
                        val dashMediaItem = mediaItem.buildUpon()
                            .setUri(manifestUri)
                            .setSubtitleConfigurations(subtitleConfigs)
                            .build()
                        return attachSubtitles(
                            primarySource = dashFactory.createMediaSource(manifest, dashMediaItem),
                            subtitleConfigs = subtitleConfigs,
                            subDataSourceFactory = dataSourceFactory,
                        )
                    } catch (e: Exception) {
                        android.util.Log.w("PlaybackService", "DASH MPD parse fallback to MergingMediaSource", e)
                    }
                }

                // 3. Gabungkan stream video-only + audio-only jika keduanya tersedia
                // Saat di latar belakang / layar mati, track video otomatis dinonaktifkan oleh player.trackSelectionParameters
                // sehingga hanya stream audio yang didownload (hemat 95% data & CPU) dan saat kembali ke aplikasi, video langsung tayang seketika!
                if (!videoUrl.isNullOrEmpty() && !audioUrl.isNullOrEmpty()) {
                    val videoMediaItem = mediaItem.buildUpon()
                        .setUri(videoUrl)
                        .setSubtitleConfigurations(subtitleConfigs)
                        .build()
                    val audioMediaItem = MediaItem.fromUri(audioUrl)
                    val videoSource = progressiveFactory.createMediaSource(videoMediaItem)
                    val audioSource = progressiveFactory.createMediaSource(audioMediaItem)
                    val avMerged = MergingMediaSource(
                        /* adjustPeriodTimeOffsets = */ true,
                        /* clipDurations = */ true,
                        *arrayOf<MediaSource>(videoSource, audioSource)
                    )
                    return attachSubtitles(
                        primarySource = avMerged,
                        subtitleConfigs = subtitleConfigs,
                        subDataSourceFactory = dataSourceFactory,
                    )
                }

                // 5. Jika salah satu tersedia (audio saja atau video saja):
                val fallbackUri = if (!audioUrl.isNullOrEmpty()) audioUrl else videoUrl
                if (!fallbackUri.isNullOrEmpty()) {
                    val singleMediaItem = mediaItem.buildUpon()
                        .setUri(fallbackUri)
                        .setSubtitleConfigurations(subtitleConfigs)
                        .build()
                    return attachSubtitles(
                        primarySource = progressiveFactory.createMediaSource(singleMediaItem),
                        subtitleConfigs = subtitleConfigs,
                        subDataSourceFactory = dataSourceFactory,
                    )
                }

                return attachSubtitles(
                    primarySource = defaultMediaSourceFactory.createMediaSource(mediaItem),
                    subtitleConfigs = subtitleConfigs,
                    subDataSourceFactory = dataSourceFactory,
                )
            }

            private fun attachSubtitles(
                primarySource: MediaSource,
                subtitleConfigs: List<MediaItem.SubtitleConfiguration>,
                subDataSourceFactory: DataSource.Factory,
            ): MediaSource {
                if (subtitleConfigs.isEmpty()) return primarySource
                val subFactory = SingleSampleMediaSource.Factory(subDataSourceFactory)
                    .setTreatLoadErrorsAsEndOfStream(true)
                val subSources = subtitleConfigs.map { config ->
                    subFactory.createMediaSource(config, C.TIME_UNSET)
                }
                return MergingMediaSource(primarySource, *subSources.toTypedArray())
            }
        }

        // LoadControl responsif, stabil & merata di semua resolusi (berbasis waktu agar 144p-2160p sama stabil):
        // - bufferForPlaybackMs = 1.200ms: Mulai putar cepat di awal
        // - bufferForPlaybackAfterRebufferMs = 4.000ms: Cadangan buffer cukup tebal agar tidak macet berulang
        val isLegacy = android.os.Build.VERSION.SDK_INT <= android.os.Build.VERSION_CODES.P
        val minBufferMs = if (isLegacy) 15_000 else 25_000
        val maxBufferMs = if (isLegacy) 35_000 else 55_000
        val bufferForPlaybackMs = 1_200
        val bufferForPlaybackAfterRebufferMs = 4_000
        val backBufferDurationMs = if (isLegacy) 5_000 else 10_000

        val loadControl = DefaultLoadControl.Builder()
            .setAllocator(androidx.media3.exoplayer.upstream.DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE))
            .setBufferDurationsMs(
                /* minBufferMs = */ minBufferMs,
                /* maxBufferMs = */ maxBufferMs,
                /* bufferForPlaybackMs = */ bufferForPlaybackMs,
                /* bufferForPlaybackAfterRebufferMs = */ bufferForPlaybackAfterRebufferMs
            )
            .setBackBuffer(
                /* backBufferDurationMs = */ backBufferDurationMs,
                /* retainBackBufferFromKeyframe = */ false
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        val renderersFactory = DefaultRenderersFactory(this)
            .setEnableDecoderFallback(true)
            .setAllowedVideoJoiningTimeMs(5000L)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)

        val trackedBps = id.katube.core.util.AdaptiveBandwidthTracker
            .getEstimatedBitrateBps()
            .takeIf { it > 0L }
            ?.coerceIn(180_000L, 16_000_000L)

        val bandwidthMeterBuilder = androidx.media3.exoplayer.upstream.DefaultBandwidthMeter.Builder(this)
            .setSlidingWindowMaxWeight(800)
            .setResetOnNetworkTypeChange(true)
        if (trackedBps != null) {
            bandwidthMeterBuilder.setInitialBitrateEstimate(trackedBps)
        }
        val bandwidthMeter = bandwidthMeterBuilder.build()

        val adaptiveTrackSelectionFactory = androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection.Factory(
            /* minDurationForQualityIncreaseMs = */ 5_000,
            /* maxDurationForQualityDecreaseMs = */ 15_000,
            /* minDurationToRetainAfterDiscardMs = */ 12_000,
            /* bandwidthFraction = */ 0.70f,
        )

        val trackSelector = androidx.media3.exoplayer.trackselection.DefaultTrackSelector(
            this,
            adaptiveTrackSelectionFactory,
        ).apply {
            setParameters(
                buildUponParameters()
                    .setAllowVideoMixedMimeTypeAdaptiveness(true)
                    .setAllowVideoMixedDecoderSupportAdaptiveness(true)
                    .setAllowAudioMixedMimeTypeAdaptiveness(true)
            )
        }

        val player = ExoPlayer.Builder(this)
            .setRenderersFactory(renderersFactory)
            .setTrackSelector(trackSelector)
            .setBandwidthMeter(bandwidthMeter)
            .setMediaSourceFactory(customMediaSourceFactory)
            .setLoadControl(loadControl)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                /* handleAudioFocus = */ true
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()

        // Pertahankan buffer video tetap utuh di RAM saat keluar-masuk aplikasi (tanpa reset buffer dari 0 atau menjeda video).
        // Hanya nonaktifkan track video jika pengguna secara eksplisit mengaktifkan mode 'Audio Only'.
        serviceScope.launch {
            playerController.isAudioOnly.collect { audioOnly ->
                val currentParams = player.trackSelectionParameters
                if (audioOnly && !currentParams.disabledTrackTypes.contains(C.TRACK_TYPE_VIDEO)) {
                    player.trackSelectionParameters = currentParams
                        .buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
                        .build()
                } else if (!audioOnly && currentParams.disabledTrackTypes.contains(C.TRACK_TYPE_VIDEO)) {
                    player.trackSelectionParameters = currentParams
                        .buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, false)
                        .build()
                }
            }
        }

        // Helper untuk memperbarui metadata pemutar & menyinkronkan notifikasi foreground secara paten
        fun updatePlayerMetadata(
            videoId: String,
            title: CharSequence?,
            artist: CharSequence?,
            thumbUri: android.net.Uri?,
            artworkBytes: ByteArray?
        ) {
            if (artworkBytes != null && videoId.isNotBlank()) {
                currentArtworkVideoId = videoId
                currentArtworkBytes = artworkBytes
            } else if (videoId.isNotBlank() && currentArtworkVideoId != videoId) {
                currentArtworkVideoId = videoId
                currentArtworkBytes = null
            }

            if (title.isNullOrBlank()) return
            val metaBuilder = MediaMetadata.Builder()
                .setTitle(title)
                .setArtist(artist)
                .setDisplayTitle(title)
                .setSubtitle(artist)
                .setArtworkUri(thumbUri)

            val effectiveBytes = artworkBytes ?: if (currentArtworkVideoId == videoId) currentArtworkBytes else null
            if (effectiveBytes != null) {
                metaBuilder.setArtworkData(effectiveBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            }
            val meta = metaBuilder.build()
            player.setPlaylistMetadata(meta)
            syncPlaybackNotification()
        }

        // Pantau langsung pergantian video di PlayerController (Single Source of Truth)
        // agar bilah status & lock screen SELALU 100% SINKRON seketika saat lanjut lagu berikutnya!
        if (useAndroid8CustomNotification) {
            serviceScope.launch {
                playerController.repeatMode.drop(1).collect {
                    if (playerController.hasActivePlaybackSession()) {
                        syncPlaybackNotification()
                    }
                }
            }
        }
        serviceScope.launch {
            playerController.currentStreamBundle.collect { activeBundle ->
                if (activeBundle != null && activeBundle.videoId.isNotEmpty()) {
                    val activeTitle = activeBundle.title
                    val activeArtist = activeBundle.uploaderName
                    val activeThumb = activeBundle.thumbnailUrl
                    val thumbUri = activeThumb?.let { android.net.Uri.parse(it) }

                    // 1. Langsung update metadata sistem & notifikasi seketika (0 ms)
                    updatePlayerMetadata(
                        videoId = activeBundle.videoId,
                        title = activeTitle,
                        artist = activeArtist,
                        thumbUri = thumbUri,
                        artworkBytes = if (currentArtworkVideoId == activeBundle.videoId) currentArtworkBytes else null
                    )

                    // 2. Perbarui target pending intent notifikasi
                    val updateIntent = Intent(this@PlaybackService, id.katube.MainActivity::class.java).apply {
                        action = Intent.ACTION_VIEW
                        data = android.net.Uri.parse("katube://watch/${activeBundle.videoId}")
                        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                        putExtra("open_watch_screen", true)
                        putExtra("open_video_id", activeBundle.videoId)
                    }
                    val updatePendingIntent = PendingIntent.getActivity(
                        this@PlaybackService,
                        PLAYBACK_NOTIFICATION_ID,
                        updateIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    mediaSession?.setSessionActivity(updatePendingIntent)

                    // 3. Batalkan job unduh thumbnail sebelumnya agar tidak berebut bandwidth di detik awal video!
                    currentArtworkDownloadJob?.cancel()
                    if (!activeThumb.isNullOrEmpty()) {
                        val rawCachedBmp = (coil.Coil.imageLoader(this@PlaybackService).memoryCache?.get(coil.memory.MemoryCache.Key(activeThumb)))?.bitmap
                        val cachedBmp = if (rawCachedBmp != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && rawCachedBmp.config == android.graphics.Bitmap.Config.HARDWARE) {
                            try {
                                rawCachedBmp.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                            } catch (_: Exception) {
                                null
                            }
                        } else {
                            rawCachedBmp
                        }
                        if (cachedBmp != null) {
                            currentArtworkDownloadJob = launch(Dispatchers.IO) {
                                try {
                                    val stream = java.io.ByteArrayOutputStream()
                                    cachedBmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, stream)
                                    val byteArray = stream.toByteArray()
                                    withContext(Dispatchers.Main) {
                                        if (playerController.currentStreamBundle.value?.videoId == activeBundle.videoId) {
                                            updatePlayerMetadata(
                                                videoId = activeBundle.videoId,
                                                title = activeTitle,
                                                artist = activeArtist,
                                                thumbUri = thumbUri,
                                                artworkBytes = byteArray
                                            )
                                        }
                                    }
                                } catch (_: Exception) {}
                            }
                        } else {
                            // Tunda download artwork notifikasi hingga video benar-benar sudah jalan lancar (> 1.5 detik)
                            currentArtworkDownloadJob = launch(Dispatchers.IO) {
                                try {
                                    var waited = 0L
                                    while (waited < 6000L) {
                                        val isPlayingNow = withContext(Dispatchers.Main) {
                                            player.isPlaying && player.playbackState == Player.STATE_READY && player.currentPosition >= 1500L
                                        }
                                        if (isPlayingNow) break
                                        delay(400)
                                        waited += 400
                                    }
                                    val req = coil.request.ImageRequest.Builder(this@PlaybackService)
                                        .data(activeThumb)
                                        .size(320, 320)
                                        .allowHardware(false)
                                        .build()
                                    val res = (coil.Coil.imageLoader(this@PlaybackService).execute(req) as? coil.request.SuccessResult)?.drawable
                                    val bmp = (res as? android.graphics.drawable.BitmapDrawable)?.bitmap
                                    if (bmp != null) {
                                        val stream = java.io.ByteArrayOutputStream()
                                        bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, stream)
                                        val byteArray = stream.toByteArray()
                                        withContext(Dispatchers.Main) {
                                            if (playerController.currentStreamBundle.value?.videoId == activeBundle.videoId) {
                                                updatePlayerMetadata(
                                                    videoId = activeBundle.videoId,
                                                    title = activeTitle,
                                                    artist = activeArtist,
                                                    thumbUri = thumbUri,
                                                    artworkBytes = byteArray
                                                )
                                            }
                                        }
                                    }
                                } catch (_: Exception) {}
                            }
                        }
                    }
                } else if (!playerController.hasActivePlaybackSession()) {
                    clearForegroundNotification()
                }
            }
        }

        // Pantau penutupan MiniPlayer (tombol X): segera bersihkan notifikasi saat pengguna menutup pemutar
        serviceScope.launch {
            playerController.isMiniPlayerVisible.collect { visible ->
                if (!visible && !playerController.hasActivePlaybackSession()) {
                    clearForegroundNotification()
                } else if (visible) {
                    syncPlaybackNotification()
                }
            }
        }

        // Pasang Metadata & Tangani State Layanan saat item berganti
        player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (mediaItem == null) return
                val metadata = mediaItem.mediaMetadata
                val activeVideoId = mediaItem.mediaId
                val currentTitle = metadata.title ?: playerController.currentStreamBundle.value?.title
                val currentArtist = metadata.artist ?: playerController.currentStreamBundle.value?.uploaderName
                val thumbUri = metadata.artworkUri ?: playerController.currentStreamBundle.value?.thumbnailUrl?.let { android.net.Uri.parse(it) }

                if (activeVideoId.isNotBlank()) {
                    val updateIntent = Intent(this@PlaybackService, id.katube.MainActivity::class.java).apply {
                        action = Intent.ACTION_VIEW
                        data = android.net.Uri.parse("katube://watch/$activeVideoId")
                        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                        putExtra("open_watch_screen", true)
                        putExtra("open_video_id", activeVideoId)
                    }
                    val updatePendingIntent = PendingIntent.getActivity(
                        this@PlaybackService,
                        PLAYBACK_NOTIFICATION_ID,
                        updateIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    mediaSession?.setSessionActivity(updatePendingIntent)
                }

                updatePlayerMetadata(
                    videoId = activeVideoId,
                    title = currentTitle,
                    artist = currentArtist,
                    thumbUri = thumbUri,
                    artworkBytes = metadata.artworkData
                )
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                if ((reason == Player.DISCONTINUITY_REASON_SEEK ||
                        reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT) &&
                    playerController.hasActivePlaybackSession()
                ) {
                    syncPlaybackNotification()
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (playerController.hasActivePlaybackSession()) {
                    syncPlaybackNotification()
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                val isTransitioning = playerController.isTransitioningAutoplay || playerController.isPreparingNewVideo
                if (isPlaying || player.playWhenReady || isTransitioning) {
                    acquireServiceLocks()
                } else if (player.playbackState != Player.STATE_BUFFERING && !isTransitioning) {
                    releaseServiceLocks()
                }
                if (playerController.hasActivePlaybackSession()) {
                    syncPlaybackNotification()
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                val isTransitioning = playerController.isTransitioningAutoplay || playerController.isPreparingNewVideo
                if (playbackState == Player.STATE_BUFFERING || player.playWhenReady || isTransitioning) {
                    acquireServiceLocks()
                } else if (playbackState == Player.STATE_IDLE) {
                    if (!player.playWhenReady && !isTransitioning) {
                        releaseServiceLocks()
                    }
                } else if (playbackState == Player.STATE_ENDED) {
                    val hasNext = (playerController.queue.value.isNotEmpty() && playerController.currentIndex.value + 1 in playerController.queue.value.indices)
                            || playerController.isAutoplayEnabled.value
                            || playerController.repeatMode.value != id.katube.player.RepeatMode.OFF
                    if (hasNext || player.playWhenReady || isTransitioning) {
                        acquireServiceLocks()
                    } else {
                        releaseServiceLocks()
                    }
                }
                if (playerController.hasActivePlaybackSession()) {
                    syncPlaybackNotification()
                }
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                error.printStackTrace()
                // Pemulihan error HLS/live & VOD ditangani secara sentral oleh PlayerController.kt
                // agar tidak terjadi balapan coroutine prepare/seek ganda.
                if (playerController.hasActivePlaybackSession()) {
                    syncPlaybackNotification()
                }
            }
        })

        // Laporkan perubahan kualitas video aktual (ABR Auto & streaming adaptif) ke PlayerController secara real-time
        player.addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
            override fun onDownstreamFormatChanged(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData,
            ) {
                if (mediaLoadData.trackType == C.TRACK_TYPE_VIDEO) {
                    val fmt = mediaLoadData.trackFormat ?: return
                    playerController.reportActiveVideoFormat(
                        videoId = player.currentMediaItem?.mediaId,
                        format = fmt,
                        isFromDecoder = false,
                    )
                }
            }

            override fun onVideoInputFormatChanged(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                format: androidx.media3.common.Format,
                decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?,
            ) {
                playerController.reportActiveVideoFormat(
                    videoId = player.currentMediaItem?.mediaId,
                    format = format,
                    isFromDecoder = true,
                )
            }
        })

        // ForwardingPlayer: Memastikan tombol Next (>>|), Previous (|<<), Play/Pause & Metadata selalu aktif
        // serta mencegah STATE_IDLE menghapus kontrol sistem saat sesi pemutaran aktif
        val forwardingPlayer = object : ForwardingPlayer(player) {
            override fun getPlaybackState(): Int {
                val realState = super.getPlaybackState()
                if (realState == Player.STATE_IDLE && playerController.hasActivePlaybackSession()) {
                    return if (playerController.isPreparingNewVideo || playerController.isTransitioningAutoplay || playWhenReady) {
                        Player.STATE_BUFFERING
                    } else {
                        Player.STATE_READY
                    }
                }
                return realState
            }

            override fun getMediaMetadata(): MediaMetadata {
                val bundle = playerController.currentStreamBundle.value
                if (bundle != null && bundle.title.isNotBlank()) {
                    val builder = MediaMetadata.Builder()
                        .setTitle(bundle.title)
                        .setArtist(bundle.uploaderName)
                        .setDisplayTitle(bundle.title)
                        .setSubtitle(bundle.uploaderName)
                        .setArtworkUri(bundle.thumbnailUrl?.let { android.net.Uri.parse(it) })
                    val cachedBytes = if (currentArtworkVideoId == bundle.videoId) currentArtworkBytes else null
                    if (cachedBytes != null) {
                        builder.setArtworkData(cachedBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                    }
                    return builder.build()
                }
                return super.getMediaMetadata()
            }

            override fun getPlaylistMetadata(): MediaMetadata = getMediaMetadata()

            override fun getAvailableCommands(): Player.Commands {
                return super.getAvailableCommands().buildUpon()
                    .add(Player.COMMAND_PLAY_PAUSE)
                    .add(Player.COMMAND_GET_CURRENT_MEDIA_ITEM)
                    .add(Player.COMMAND_GET_METADATA)
                    .add(Player.COMMAND_GET_TEXT)
                    .add(Player.COMMAND_GET_TRACKS)
                    .add(Player.COMMAND_SET_TRACK_SELECTION_PARAMETERS)
                    .add(Player.COMMAND_SEEK_TO_NEXT)
                    .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                    .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                    .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                    .build()
            }

            override fun isCommandAvailable(command: Int): Boolean {
                return command == Player.COMMAND_PLAY_PAUSE ||
                       command == Player.COMMAND_GET_CURRENT_MEDIA_ITEM ||
                       command == Player.COMMAND_GET_METADATA ||
                       command == Player.COMMAND_GET_TEXT ||
                       command == Player.COMMAND_GET_TRACKS ||
                       command == Player.COMMAND_SET_TRACK_SELECTION_PARAMETERS ||
                       command == Player.COMMAND_SEEK_TO_NEXT ||
                       command == Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM ||
                       command == Player.COMMAND_SEEK_TO_PREVIOUS ||
                       command == Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM ||
                       super.isCommandAvailable(command)
            }

            override fun hasNextMediaItem(): Boolean = true

            override fun hasPreviousMediaItem(): Boolean = true

            override fun seekToNext() {
                playerController.playNextInQueue()
            }

            override fun seekToNextMediaItem() {
                playerController.playNextInQueue()
            }

            override fun seekToPrevious() {
                playerController.playPreviousInQueue()
            }

            override fun seekToPreviousMediaItem() {
                playerController.playPreviousInQueue()
            }
        }

        val sessionActivityPendingIntent = PendingIntent.getActivity(
            this,
            PLAYBACK_NOTIFICATION_ID,
            Intent(this, id.katube.MainActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                data = android.net.Uri.parse("katube://watch/current")
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("open_watch_screen", true)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val session = MediaSession.Builder(this, forwardingPlayer)
            .setSessionActivity(sessionActivityPendingIntent)
            .setCallback(object : MediaSession.Callback {
                override fun onConnect(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo
                ): MediaSession.ConnectionResult {
                    val sessionCommandsBuilder = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                    if (useAndroid8CustomNotification) {
                        sessionCommandsBuilder
                            .add(SessionCommand(PlaybackNotificationHelper.CUSTOM_ACTION_REPEAT, Bundle.EMPTY))
                            .add(SessionCommand(PlaybackNotificationHelper.CUSTOM_ACTION_CLOSE, Bundle.EMPTY))
                    }
                    val sessionCommands = sessionCommandsBuilder.build()
                    val playerCommands = MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon()
                        .add(Player.COMMAND_PLAY_PAUSE)
                        .add(Player.COMMAND_GET_TEXT)
                        .add(Player.COMMAND_GET_TRACKS)
                        .add(Player.COMMAND_SET_TRACK_SELECTION_PARAMETERS)
                        .add(Player.COMMAND_SEEK_TO_NEXT)
                        .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                        .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                        .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                        .build()
                    return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                        .setAvailableSessionCommands(sessionCommands)
                        .setAvailablePlayerCommands(playerCommands)
                        .build()
                }

                override fun onCustomCommand(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    customCommand: SessionCommand,
                    args: Bundle
                ): ListenableFuture<SessionResult> {
                    return when (customCommand.customAction) {
                        PlaybackNotificationHelper.CUSTOM_ACTION_REPEAT -> {
                            playerController.toggleRepeatMode()
                            syncPlaybackNotification()
                            Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                        }
                        PlaybackNotificationHelper.CUSTOM_ACTION_CLOSE -> {
                            closePlaybackFromNotification()
                            Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                        }
                        else -> super.onCustomCommand(session, controller, customCommand, args)
                    }
                }

                @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
                override fun onPlayerCommandRequest(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    playerCommand: Int
                ): Int {
                    when (playerCommand) {
                        Player.COMMAND_SEEK_TO_NEXT,
                        Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> {
                            playerController.playNextInQueue()
                            return SessionResult.RESULT_SUCCESS
                        }
                        Player.COMMAND_SEEK_TO_PREVIOUS,
                        Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> {
                            playerController.playPreviousInQueue()
                            return SessionResult.RESULT_SUCCESS
                        }
                    }
                    return super.onPlayerCommandRequest(session, controller, playerCommand)
                }
            })
            .build()
        mediaSession = session
        if (useAndroid8CustomNotification) {
            session.setCustomLayout(buildCustomNotificationButtons())
        }
        addSession(session)

        ensurePlaybackNotificationChannel()

        notificationActionFactory = object : MediaNotification.ActionFactory {
            override fun createMediaAction(
                mediaSession: MediaSession,
                icon: IconCompat,
                title: CharSequence,
                command: Int
            ): NotificationCompat.Action {
                return NotificationCompat.Action(
                    icon,
                    title,
                    createMediaActionPendingIntent(mediaSession, command.toLong())
                )
            }

            override fun createCustomAction(
                mediaSession: MediaSession,
                icon: IconCompat,
                title: CharSequence,
                customAction: String,
                extras: Bundle
            ): NotificationCompat.Action {
                val intent = Intent(ACTION_KATUBE_MEDIA_COMMAND).apply {
                    component = ComponentName(this@PlaybackService, PlaybackService::class.java)
                    putExtra(PlaybackNotificationHelper.EXTRA_CUSTOM_ACTION, customAction)
                }
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                val requestCode = PlaybackNotificationHelper.requestCodeForCustomAction(customAction)
                val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    PendingIntent.getForegroundService(this@PlaybackService, requestCode, intent, flags)
                } else {
                    PendingIntent.getService(this@PlaybackService, requestCode, intent, flags)
                }
                return NotificationCompat.Action(icon, title, pi)
            }

            override fun createCustomActionFromCustomCommandButton(
                mediaSession: MediaSession,
                customCommandButton: CommandButton
            ): NotificationCompat.Action {
                val icon = IconCompat.createWithResource(this@PlaybackService, customCommandButton.iconResId)
                return createCustomAction(
                    mediaSession,
                    icon,
                    customCommandButton.displayName,
                    customCommandButton.sessionCommand?.customAction.orEmpty(),
                    customCommandButton.sessionCommand?.customExtras ?: Bundle.EMPTY
                )
            }

            override fun createMediaActionPendingIntent(
                mediaSession: MediaSession,
                command: Long
            ): PendingIntent {
                val cmdInt = command.toInt()
                val intent = Intent(ACTION_KATUBE_MEDIA_COMMAND).apply {
                    component = ComponentName(this@PlaybackService, PlaybackService::class.java)
                    putExtra(EXTRA_MEDIA_COMMAND, cmdInt)
                }
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                val requestCode = 2000 + cmdInt
                return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    PendingIntent.getForegroundService(this@PlaybackService, requestCode, intent, flags)
                } else {
                    PendingIntent.getService(this@PlaybackService, requestCode, intent, flags)
                }
            }
        }

        val activeProvider: MediaNotification.Provider = if (useAndroid8CustomNotification) {
            KATubeMediaNotificationProvider()
        } else {
            createDefaultLegacyNotificationProvider()
        }
        notificationProvider = activeProvider
        setMediaNotificationProvider(activeProvider)
    }

    private fun createDefaultLegacyNotificationProvider(): DefaultMediaNotificationProvider {
        return object : DefaultMediaNotificationProvider(
            this,
            { PLAYBACK_NOTIFICATION_ID },
            PLAYBACK_CHANNEL_ID,
            R.string.notification_channel_playback
        ) {
            override fun getNotificationContentTitle(mediaMetadata: MediaMetadata): CharSequence {
                return PlaybackNotificationHelper.resolveNotificationTitle(
                    bundleTitle = playerController.currentStreamBundle.value?.title,
                    itemTitle = mediaSession?.player?.currentMediaItem?.mediaMetadata?.title,
                    metadataTitle = mediaMetadata.title,
                    displayTitle = mediaMetadata.displayTitle,
                    fallbackAppName = getString(R.string.app_name),
                )
            }

            override fun getNotificationContentText(mediaMetadata: MediaMetadata): CharSequence? {
                return PlaybackNotificationHelper.resolveNotificationSubtitle(
                    bundleArtist = playerController.currentStreamBundle.value?.uploaderName,
                    itemArtist = mediaSession?.player?.currentMediaItem?.mediaMetadata?.artist,
                    metadataArtist = mediaMetadata.artist,
                    subtitle = mediaMetadata.subtitle,
                )
            }
        }.apply {
            setSmallIcon(R.drawable.ic_notification_katube)
        }
    }

    private fun buildRepeatCommandButton(
        mode: RepeatMode = playerController.repeatMode.value,
    ): CommandButton {
        val spec = PlaybackNotificationHelper.resolveRepeatSpec(mode)
        return CommandButton.Builder()
            .setSessionCommand(SessionCommand(PlaybackNotificationHelper.CUSTOM_ACTION_REPEAT, Bundle.EMPTY))
            .setIconResId(spec.iconRes)
            .setDisplayName(spec.label)
            .setEnabled(true)
            .build()
    }

    private fun buildCloseCommandButton(): CommandButton {
        return CommandButton.Builder()
            .setSessionCommand(SessionCommand(PlaybackNotificationHelper.CUSTOM_ACTION_CLOSE, Bundle.EMPTY))
            .setIconResId(R.drawable.ic_notif_close)
            .setDisplayName("Tutup pemutar")
            .setEnabled(true)
            .build()
    }

    private fun buildCustomNotificationButtons(): ImmutableList<CommandButton> =
        ImmutableList.of(buildRepeatCommandButton(), buildCloseCommandButton())

    private fun closePlaybackFromNotification() {
        emptyStartGuardJob?.cancel()
        currentArtworkDownloadJob?.cancel()
        mediaSession?.player?.let { activePlayer ->
            try {
                activePlayer.playWhenReady = false
                activePlayer.pause()
                activePlayer.stop()
                activePlayer.clearMediaItems()
            } catch (_: Exception) {}
        }
        playerController.dismissMiniPlayer()
        clearForegroundNotification()
        releaseServiceLocks()
        stopSelf()
    }

    /**
     * Provider notifikasi KATube bergaya Go VideoTube:
     * - 5 tombol penuh (Previous, Play/Pause, Next, Repeat, Close X)
     * - Header bersih tanpa timer kronometer (`• 00.56`)
     * - Warna aksen emas KATube yang konsisten dan kontras di Android 8+ maupun Android modern.
     */
    private inner class KATubeMediaNotificationProvider : MediaNotification.Provider {
        private var pendingBitmapCallback: BitmapLoadCallback? = null

        override fun createNotification(
            session: MediaSession,
            customLayout: ImmutableList<CommandButton>,
            actionFactory: MediaNotification.ActionFactory,
            onNotificationChangedCallback: MediaNotification.Provider.Callback
        ): MediaNotification {
            ensurePlaybackNotificationChannel()
            val player = session.player
            val showPause = player.playbackState != Player.STATE_ENDED &&
                player.playbackState != Player.STATE_IDLE &&
                player.playWhenReady

            val metadata = player.mediaMetadata
            val bundle = playerController.currentStreamBundle.value
            val title = PlaybackNotificationHelper.resolveNotificationTitle(
                bundleTitle = bundle?.title,
                itemTitle = player.currentMediaItem?.mediaMetadata?.title,
                metadataTitle = metadata.title,
                displayTitle = metadata.displayTitle,
                fallbackAppName = getString(R.string.app_name),
            )
            val subtitle = PlaybackNotificationHelper.resolveNotificationSubtitle(
                bundleArtist = bundle?.uploaderName,
                itemArtist = player.currentMediaItem?.mediaMetadata?.artist,
                metadataArtist = metadata.artist,
                subtitle = metadata.subtitle,
            )

            val prevAction = actionFactory.createMediaAction(
                session,
                IconCompat.createWithResource(
                    this@PlaybackService,
                    androidx.media3.session.R.drawable.media3_notification_seek_to_previous
                ),
                "Sebelumnya",
                Player.COMMAND_SEEK_TO_PREVIOUS,
            )
            val playPauseAction = actionFactory.createMediaAction(
                session,
                IconCompat.createWithResource(
                    this@PlaybackService,
                    if (showPause) {
                        androidx.media3.session.R.drawable.media3_notification_pause
                    } else {
                        androidx.media3.session.R.drawable.media3_notification_play
                    }
                ),
                if (showPause) "Jeda" else "Putar",
                Player.COMMAND_PLAY_PAUSE,
            )
            val nextAction = actionFactory.createMediaAction(
                session,
                IconCompat.createWithResource(
                    this@PlaybackService,
                    androidx.media3.session.R.drawable.media3_notification_seek_to_next
                ),
                "Berikutnya",
                Player.COMMAND_SEEK_TO_NEXT,
            )
            val repeatAction = actionFactory.createCustomActionFromCustomCommandButton(
                session,
                buildRepeatCommandButton(),
            )
            val closeAction = actionFactory.createCustomActionFromCustomCommandButton(
                session,
                buildCloseCommandButton(),
            )

            val mediaStyle = MediaStyleNotificationHelper.MediaStyle(session)
                .setShowActionsInCompactView(0, 1, 2)
            closeAction.actionIntent?.let { cancelIntent ->
                mediaStyle.setCancelButtonIntent(cancelIntent)
            }

            val chronometerStartMs = PlaybackNotificationHelper.computePlaybackChronometerStartMs(
                isPlaying = player.isPlaying,
                isPlayingAd = player.isPlayingAd,
                isLiveOrDynamic = player.isCurrentMediaItemDynamic,
                playbackSpeed = player.playbackParameters.speed,
                currentPositionMs = player.currentPosition,
            )

            val builder = NotificationCompat.Builder(this@PlaybackService, PLAYBACK_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification_katube)
                .setColor(PlaybackNotificationHelper.KATUBE_NOTIFICATION_COLOR)
                .setContentTitle(title)
                .setContentText(subtitle)
                .setContentIntent(session.sessionActivity)
                .setDeleteIntent(closeAction.actionIntent)
                .setWhen(chronometerStartMs ?: 0L)
                .setShowWhen(chronometerStartMs != null)
                .setUsesChronometer(chronometerStartMs != null)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setOngoing(true)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
                .setGroup("media3_group_key")
                .setStyle(mediaStyle)
                .addAction(prevAction)
                .addAction(playPauseAction)
                .addAction(nextAction)
                .addAction(repeatAction)
                .addAction(closeAction)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                builder.setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            }

            pendingBitmapCallback?.discard()
            pendingBitmapCallback = null
            val bitmapFuture = session.bitmapLoader.loadBitmapFromMetadata(metadata)
            if (bitmapFuture != null) {
                if (bitmapFuture.isDone) {
                    try {
                        val bmp = Futures.getDone(bitmapFuture)
                        if (bmp != null) {
                            builder.setLargeIcon(bmp)
                        }
                    } catch (_: Exception) {}
                } else {
                    val seqAtRequest = notificationSequence
                    val cb = BitmapLoadCallback(session, seqAtRequest, builder, onNotificationChangedCallback)
                    pendingBitmapCallback = cb
                    Futures.addCallback(bitmapFuture, cb, { runnable -> mainHandler.post(runnable) })
                }
            }

            return MediaNotification(PLAYBACK_NOTIFICATION_ID, builder.build())
        }

        override fun handleCustomCommand(
            session: MediaSession,
            action: String,
            extras: Bundle
        ): Boolean {
            return when (action) {
                PlaybackNotificationHelper.CUSTOM_ACTION_REPEAT -> {
                    playerController.toggleRepeatMode()
                    syncPlaybackNotification()
                    true
                }
                PlaybackNotificationHelper.CUSTOM_ACTION_CLOSE -> {
                    closePlaybackFromNotification()
                    true
                }
                else -> false
            }
        }
    }

    private inner class BitmapLoadCallback(
        private val session: MediaSession,
        private val seqAtRequest: Int,
        private val builder: NotificationCompat.Builder,
        private val callback: MediaNotification.Provider.Callback
    ) : FutureCallback<android.graphics.Bitmap> {
        private var discarded = false

        fun discard() {
            discarded = true
        }

        override fun onSuccess(result: android.graphics.Bitmap?) {
            if (discarded || seqAtRequest != notificationSequence || !playerController.hasActivePlaybackSession()) {
                return
            }
            if (result != null) {
                builder.setLargeIcon(result)
                val updated = preparePersistentNotification(session, builder.build())
                callback.onNotificationChanged(MediaNotification(PLAYBACK_NOTIFICATION_ID, updated))
            }
        }

        override fun onFailure(t: Throwable) {
            // Abaikan error load bitmap agar kontrol pemutar tetap tampil normal
        }
    }

    private fun ensurePlaybackNotificationChannel() {
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                notificationManager.deleteNotificationChannel("default_channel_id")
                notificationManager.deleteNotificationChannel("katube_playback_channel")
            } catch (_: Exception) {}

            val channel = android.app.NotificationChannel(
                PLAYBACK_CHANNEL_ID,
                getString(R.string.notification_channel_playback),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = getString(R.string.notification_channel_playback_desc)
                setSound(null, null)
                enableVibration(false)
                setShowBadge(true)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun preparePersistentNotification(session: MediaSession, rawNotification: Notification): Notification {
        rawNotification.contentIntent = session.sessionActivity
        rawNotification.deleteIntent = null
        rawNotification.flags = (rawNotification.flags or
            Notification.FLAG_ONGOING_EVENT or
            Notification.FLAG_NO_CLEAR) and Notification.FLAG_AUTO_CANCEL.inv()
        return rawNotification
    }

    private fun postForegroundNotification(notification: Notification) {
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        } else {
            0
        }
        try {
            ServiceCompat.startForeground(this, PLAYBACK_NOTIFICATION_ID, notification, fgsType)
            isForegroundRunning = true
        } catch (e: Exception) {
            android.util.Log.w("PlaybackService", "startForeground fallback to notify: ${e.message}")
            try {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(PLAYBACK_NOTIFICATION_ID, notification)
            } catch (_: Exception) {}
        }
    }

    private fun buildPlaceholderNotification(session: MediaSession?): Notification {
        ensurePlaybackNotificationChannel()
        val bundle = playerController.currentStreamBundle.value
        val title = bundle?.title?.takeIf { it.isNotBlank() } ?: getString(R.string.app_name)
        val text = bundle?.uploaderName?.takeIf { it.isNotBlank() } ?: "Memuat pemutar..."
        val builder = NotificationCompat.Builder(this, PLAYBACK_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_katube)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        if (useAndroid8CustomNotification) {
            builder.setColor(PlaybackNotificationHelper.KATUBE_NOTIFICATION_COLOR)
                .setShowWhen(false)
                .setUsesChronometer(false)
                .setWhen(0L)
        }
        session?.let {
            builder.setContentIntent(it.sessionActivity)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        }
        val notif = builder.build()
        notif.flags = notif.flags or Notification.FLAG_ONGOING_EVENT or Notification.FLAG_NO_CLEAR
        return notif
    }

    private fun syncPlaybackNotification() {
        mainHandler.post {
            val session = mediaSession ?: return@post
            if (!playerController.hasActivePlaybackSession()) {
                clearForegroundNotification()
                return@post
            }
            emptyStartGuardJob?.cancel()
            val provider = notificationProvider
            val factory = notificationActionFactory
            if (provider == null || factory == null) {
                postForegroundNotification(buildPlaceholderNotification(session))
                return@post
            }

            val customButtons = if (useAndroid8CustomNotification) {
                buildCustomNotificationButtons().also { session.setCustomLayout(it) }
            } else {
                ImmutableList.of()
            }
            val seq = ++notificationSequence
            try {
                val created = provider.createNotification(
                    session,
                    customButtons,
                    factory
                ) { updatedMediaNotif ->
                    mainHandler.post {
                        if (seq == notificationSequence && playerController.hasActivePlaybackSession()) {
                            val persistent = preparePersistentNotification(session, updatedMediaNotif.notification)
                            postForegroundNotification(persistent)
                        }
                    }
                }
                val persistent = preparePersistentNotification(session, created.notification)
                postForegroundNotification(persistent)
            } catch (e: Exception) {
                android.util.Log.w("PlaybackService", "createNotification failed, using placeholder: ${e.message}")
                postForegroundNotification(buildPlaceholderNotification(session))
            }
        }
    }

    private fun clearForegroundNotification() {
        notificationSequence++
        isForegroundRunning = false
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {}
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(PLAYBACK_NOTIFICATION_ID)
        } catch (_: Exception) {}
    }

    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        // Jangan panggil super.onUpdateNotification karena MediaNotificationManager akan memanggil
        // stopForeground(DETACH) saat video jeda atau membatalkan notifikasi saat transisi STATE_IDLE.
        syncPlaybackNotification()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? =
        mediaSession

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_KATUBE_MEDIA_COMMAND) {
            val customAction = intent.getStringExtra(PlaybackNotificationHelper.EXTRA_CUSTOM_ACTION)
            if (!customAction.isNullOrEmpty()) {
                when (customAction) {
                    PlaybackNotificationHelper.CUSTOM_ACTION_REPEAT -> {
                        playerController.toggleRepeatMode()
                        if (playerController.hasActivePlaybackSession()) {
                            syncPlaybackNotification()
                        }
                        return START_STICKY
                    }
                    PlaybackNotificationHelper.CUSTOM_ACTION_CLOSE -> {
                        closePlaybackFromNotification()
                        return START_NOT_STICKY
                    }
                }
            }
            val cmd = intent.getIntExtra(EXTRA_MEDIA_COMMAND, Player.COMMAND_PLAY_PAUSE)
            val player = mediaSession?.player
            when (cmd) {
                Player.COMMAND_PLAY_PAUSE -> {
                    if (player != null && (player.isPlaying || player.playWhenReady)) {
                        playerController.pause()
                    } else {
                        playerController.play()
                    }
                }
                Player.COMMAND_SEEK_TO_NEXT,
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> playerController.playNextInQueue()
                Player.COMMAND_SEEK_TO_PREVIOUS,
                Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> playerController.playPreviousInQueue()
                Player.COMMAND_SEEK_FORWARD -> playerController.seekForward10()
                Player.COMMAND_SEEK_BACK -> playerController.seekBackward10()
                Player.COMMAND_STOP -> {
                    closePlaybackFromNotification()
                    return START_NOT_STICKY
                }
            }
        } else {
            super.onStartCommand(intent, flags, startId)
        }

        // Patuhi kontrak startForegroundService secara instan dalam < 10 ms agar OS Android 8+ tidak membunuh service
        if (playerController.hasActivePlaybackSession()) {
            syncPlaybackNotification()
        } else if (intent != null && !isForegroundRunning) {
            postForegroundNotification(buildPlaceholderNotification(mediaSession))
            emptyStartGuardJob?.cancel()
            emptyStartGuardJob = serviceScope.launch {
                delay(2500)
                if (!playerController.hasActivePlaybackSession()) {
                    clearForegroundNotification()
                    stopSelf()
                }
            }
        } else if (intent == null && !isForegroundRunning) {
            stopSelf()
        }

        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player
        val isPlayingOrBuffering = player?.playWhenReady == true &&
            (player.playbackState == Player.STATE_READY || player.playbackState == Player.STATE_BUFFERING)
        val isTransitioning = playerController.isTransitioningAutoplay ||
            playerController.isPreparingNewVideo ||
            (player?.playWhenReady == true && player.playbackState == Player.STATE_ENDED)

        // Jika sedang memutar lagu, buffering, atau dalam transisi antrean di latar belakang, JANGAN PERNAH hentikan layanan!
        if (isPlayingOrBuffering || isTransitioning) {
            return
        }
        // Jika video sedang dijeda lalu user membuang app dari Recent Apps, hentikan sesi & hapus notifikasi bersih
        playerController.dismissMiniPlayer()
        clearForegroundNotification()
        stopSelf()
    }

    override fun onDestroy() {
        isForegroundRunning = false
        emptyStartGuardJob?.cancel()
        releaseServiceLocks()
        serviceScope.cancel()
        mediaSession?.run {
            try {
                removeSession(this)
            } catch (_: Exception) {}
            player.release()
            release()
        }
        mediaSession = null
        super.onDestroy()
    }
}
