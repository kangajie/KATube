package id.katube.player

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import dagger.hilt.android.qualifiers.ApplicationContext
import id.katube.data.model.StreamBundle
import id.katube.data.model.VideoQuality
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton
import okhttp3.OkHttpClient

@UnstableApi
@Singleton
class PlayerController @Inject constructor(
    @ApplicationContext val context: Context,
    private val repository: id.katube.data.extractor.YouTubeRepository,
    private val preferencesRepository: id.katube.data.preferences.UserPreferencesRepository,
    private val syncRepository: id.katube.data.sync.YouTubeSyncRepository,
    @Named("streamingClient") private val streamingClient: OkHttpClient,
    private val apiHttpClient: OkHttpClient,
) {
    private val coroutineExceptionHandler = kotlinx.coroutines.CoroutineExceptionHandler { _, throwable ->
        android.util.Log.e("PlayerController", "Swallowed unhandled coroutine exception to prevent app crash", throwable)
    }
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob() + coroutineExceptionHandler)

    private var mediaController: MediaController? = null

    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    private val wakeLock = try {
        powerManager?.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "katube:player_wakelock"
        )?.apply { setReferenceCounted(false) }
    } catch (_: Exception) {
        null
    }

    private val wifiLock = try {
        @Suppress("DEPRECATION")
        wifiManager?.createWifiLock(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            },
            "katube:player_wifilock"
        )?.apply { setReferenceCounted(false) }
    } catch (_: Exception) {
        null
    }

    var pendingPreviewItem: id.katube.data.model.VideoItem? = null

    @Volatile
    var isTransitioningAutoplay: Boolean = false

    fun acquireWakeLocks(timeoutMs: Long = 0L) {
        try {
            if (timeoutMs > 0L) {
                wakeLock?.acquire(timeoutMs)
            } else if (wakeLock?.isHeld != true) {
                wakeLock?.acquire(15 * 60 * 1000L) // Batas pengaman: 15 menit agar baterai tidak terkuras jika tertinggal
            }
            if (wifiLock?.isHeld != true) {
                wifiLock?.acquire()
            }
        } catch (_: Exception) {}
    }

    fun releaseWakeLocks() {
        if (isTransitioningAutoplay) return
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock.release()
            }
            if (wifiLock?.isHeld == true) {
                wifiLock.release()
            }
        } catch (_: Exception) {}
    }

    fun hasActivePlaybackSession(): Boolean {
        return _isMiniPlayerVisible.value &&
            (_currentStreamBundle.value != null || isPreparingNewVideo || isTransitioningAutoplay)
    }

    private fun startPlaybackService() {
        // Jika service sudah berjalan dalam mode foreground dan UI ada di background, tidak perlu memanggil startForegroundService lagi
        if (!_isAppInForeground.value && PlaybackService.isForegroundRunning && mediaController != null) {
            return
        }
        try {
            val intent = Intent(context, PlaybackService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(context, intent)
            } else {
                context.startService(intent)
            }
        } catch (_: Exception) {}
    }

    private val _queue = MutableStateFlow<List<id.katube.data.model.VideoItem>>(emptyList())
    val queue: StateFlow<List<id.katube.data.model.VideoItem>> = _queue.asStateFlow()

    private val _currentIndex = MutableStateFlow(0)
    val currentIndex: StateFlow<Int> = _currentIndex.asStateFlow()

    private val _currentPlaylist = MutableStateFlow<id.katube.data.model.PlaylistItem?>(null)
    val currentPlaylist: StateFlow<id.katube.data.model.PlaylistItem?> = _currentPlaylist.asStateFlow()

    private val _isShuffleEnabled = MutableStateFlow(false)
    val isShuffleEnabled: StateFlow<Boolean> = _isShuffleEnabled.asStateFlow()

    private val _playerState = MutableStateFlow<Player?>(null)
    val playerState: StateFlow<Player?> = _playerState.asStateFlow()
    val player: Player? get() = _playerState.value

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _playbackState = MutableStateFlow(Player.STATE_IDLE)
    val playbackState: StateFlow<Int> = _playbackState.asStateFlow()

    private val _currentPositionMs = MutableStateFlow(0L)
    val currentPositionMs: StateFlow<Long> = _currentPositionMs.asStateFlow()

    private val _durationMs = MutableStateFlow(0L)
    val durationMs: StateFlow<Long> = _durationMs.asStateFlow()

    private val _bufferedPositionMs = MutableStateFlow(0L)
    val bufferedPositionMs: StateFlow<Long> = _bufferedPositionMs.asStateFlow()

    private val _playbackSpeed = MutableStateFlow(1.0f)
    val playbackSpeed: StateFlow<Float> = _playbackSpeed.asStateFlow()

    private val _isAudioOnly = MutableStateFlow(false)
    val isAudioOnly: StateFlow<Boolean> = _isAudioOnly.asStateFlow()

    private val _currentStreamBundle = MutableStateFlow<StreamBundle?>(null)
    val currentStreamBundle: StateFlow<StreamBundle?> = _currentStreamBundle.asStateFlow()

    private val _isMiniPlayerVisible = MutableStateFlow(false)
    val isMiniPlayerVisible: StateFlow<Boolean> = _isMiniPlayerVisible.asStateFlow()

    private val _isAutoQuality = MutableStateFlow(true)
    val isAutoQuality: StateFlow<Boolean> = _isAutoQuality.asStateFlow()

    private val _isAppInForeground = MutableStateFlow(true)
    val isAppInForeground: StateFlow<Boolean> = _isAppInForeground.asStateFlow()

    private val _isInPipMode = MutableStateFlow(false)
    val isInPipMode: StateFlow<Boolean> = _isInPipMode.asStateFlow()

    private val _isAtLiveEdge = MutableStateFlow(true)
    val isAtLiveEdge: StateFlow<Boolean> = _isAtLiveEdge.asStateFlow()

    fun seekToLiveEdge() {
        val controller = mediaController ?: return
        try {
            controller.seekToDefaultPosition()
            if (controller.playbackState == Player.STATE_IDLE) {
                controller.prepare()
            }
            controller.play()
            _isAtLiveEdge.value = true
        } catch (_: Exception) {}
    }

    private fun applyVideoResolutionCap(controller: Player, requestedMaxHeight: Int, isLive: Boolean, isDash: Boolean = false) {
        val builder = controller.trackSelectionParameters.buildUpon()
        if (!isLive) {
            if (!isDash || requestedMaxHeight <= 0) {
                builder.clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                builder.clearVideoSizeConstraints()
            } else {
                // Untuk video DASH sebelum track selesai disiapkan, batasi lebar/tinggi maksimal sementara agar tidak langsung unduh 4K
                builder.clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                builder.setMaxVideoSize(requestedMaxHeight * 2, requestedMaxHeight * 2)
            }
            controller.trackSelectionParameters = builder.build()
            return
        }

        val effectiveCap = if (requestedMaxHeight > 0) {
            requestedMaxHeight
        } else {
            val isLegacyOrCellular = Build.VERSION.SDK_INT <= Build.VERSION_CODES.P ||
                id.katube.core.util.NetworkUtils.isCellular(context)
            if (isLegacyOrCellular) {
                id.katube.core.util.NetworkUtils.getOptimalAutoResolution(context)
            } else {
                1080
            }
        }
        builder
            .setMaxVideoSize(Int.MAX_VALUE, effectiveCap)
            .setForceHighestSupportedBitrate(false)
        controller.trackSelectionParameters = builder.build()
    }

    @Volatile
    private var hasDecoderFormatForVideoId: String? = null

    private fun resolveTrackNominalHeight(
        format: androidx.media3.common.Format,
        availableHeights: Collection<Int> = emptyList(),
    ): Int {
        return id.katube.data.extractor.StreamSelector.resolveDashTrackNominalHeight(
            trackId = format.id,
            width = format.width,
            height = format.height,
            availableHeights = availableHeights,
        )
    }

    /**
     * Dipanggil real-time oleh ExoPlayer AnalyticsListener saat ABR DASH/HLS mengganti resolusi video.
     * Menjaga angka kualitas pada badge UI ("Auto (XXXp)") selalu jujur sesuai resolusi yang benar-benar diputar.
     */
    internal fun reportActiveVideoFormat(
        videoId: String?,
        format: androidx.media3.common.Format,
        isFromDecoder: Boolean,
    ) {
        val current = _currentStreamBundle.value ?: return
        if (!videoId.isNullOrBlank() && current.videoId != videoId) return
        if (_isAudioOnly.value) return

        val availHeights = current.availableQualities.mapNotNull { it.height.takeIf { h -> h >= 144 } }
        val resolved = resolveTrackNominalHeight(format, availHeights)
        if (resolved < 144) return

        if (isFromDecoder) {
            hasDecoderFormatForVideoId = current.videoId
        } else if (hasDecoderFormatForVideoId == current.videoId) {
            // Setelah frame decoder aktif berjalan, ikuti resolusi render aktual agar label cocok dengan video di layar
            return
        }

        if (_isAutoQuality.value || current.selectedHeight <= 0) {
            if (current.selectedHeight != resolved) {
                _currentStreamBundle.value = current.copy(selectedHeight = resolved)
            }
        }
    }

    /**
     * Memilih trek kualitas video langsung di TrackSelector yang sedang berjalan (DASH/multi-variant)
     * tanpa memutus audio atau memuat ulang MediaItem dari nol.
     */
    private fun applyDashTrackSelection(
        player: Player,
        tracks: Tracks,
        isAuto: Boolean,
        targetHeight: Int,
    ): Int? {
        val videoGroup = tracks.groups.firstOrNull { it.type == C.TRACK_TYPE_VIDEO && it.length > 0 }
            ?: return null

        val availHeights = _currentStreamBundle.value?.availableQualities
            ?.mapNotNull { it.height.takeIf { h -> h >= 144 } }
            .orEmpty()

        val builder = player.trackSelectionParameters
            .buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
            .clearVideoSizeConstraints()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, _isAudioOnly.value)

        if (isAuto) {
            if (targetHeight > 0) {
                val allowedIndices = (0 until videoGroup.length).filter { idx ->
                    val h = resolveTrackNominalHeight(videoGroup.getTrackFormat(idx), availHeights)
                    h in 144..targetHeight
                }
                if (allowedIndices.isNotEmpty()) {
                    builder.addOverride(TrackSelectionOverride(videoGroup.mediaTrackGroup, allowedIndices))
                }
            }
            player.trackSelectionParameters = builder.build()

            val selectedFlags = (0 until videoGroup.length).map { videoGroup.isTrackSelected(it) }
            val singleIdx = id.katube.data.extractor.StreamSelector.detectSingleSelectedTrackIndex(selectedFlags)
            if (singleIdx != null) {
                val singleHeight = resolveTrackNominalHeight(videoGroup.getTrackFormat(singleIdx), availHeights)
                if (targetHeight <= 0 || singleHeight <= targetHeight) {
                    return singleHeight
                }
            }

            val vs = player.videoSize
            val renderedHeight = id.katube.data.extractor.StreamSelector.snapToStandardYouTubeHeight(
                width = vs.width,
                height = vs.height,
                availableHeights = availHeights,
            )
            return renderedHeight.takeIf { it >= 144 && (targetHeight <= 0 || it <= targetHeight) }
        }

        val candidates = (0 until videoGroup.length).map { idx ->
            idx to resolveTrackNominalHeight(videoGroup.getTrackFormat(idx), availHeights)
        }.filter { it.second >= 144 }

        val bestMatch = candidates.firstOrNull { it.second == targetHeight }
            ?: candidates.filter { it.second <= targetHeight }.maxByOrNull { it.second }
            ?: candidates.minByOrNull { it.second }
            ?: return null

        val bestFmt = videoGroup.getTrackFormat(bestMatch.first)
        if (bestFmt.width > 0 && bestFmt.height > 0) {
            builder.setMaxVideoSize(bestFmt.width, bestFmt.height)
        }
        builder.addOverride(TrackSelectionOverride(videoGroup.mediaTrackGroup, bestMatch.first))
        player.trackSelectionParameters = builder.build()
        return bestMatch.second
    }

    // Mode rasio tampilan video: RESIZE_MODE_FIT (0) vs RESIZE_MODE_ZOOM (4)
    private val _videoResizeMode = MutableStateFlow(androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT)
    val videoResizeMode: StateFlow<Int> = _videoResizeMode.asStateFlow()

    fun toggleVideoResizeMode(): Int {
        val newMode = if (_videoResizeMode.value == androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT) {
            androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        } else {
            androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        _videoResizeMode.value = newMode
        return newMode
    }

    fun setVideoResizeMode(mode: Int) {
        _videoResizeMode.value = mode
    }

    fun setAppForegroundState(inForeground: Boolean, inPip: Boolean = false) {
        _isAppInForeground.value = inForeground
        _isInPipMode.value = inPip
    }

    private val _repeatMode = MutableStateFlow(RepeatMode.OFF)
    val repeatMode: StateFlow<RepeatMode> = _repeatMode.asStateFlow()

    val isAutoplayEnabled = MutableStateFlow(true)
    var onPlaybackProgress: ((videoId: String, positionMs: Long, durationMs: Long, isEnded: Boolean) -> Unit)? = null

    private var pendingPlayBundle: Triple<StreamBundle, Boolean, Long>? = null
    @Volatile
    private var pendingSeekPositionMs: Long = 0L

    private var sleepTimerJob: Job? = null
    private val _sleepTimerMinutes = MutableStateFlow<Int?>(null)
    val sleepTimerMinutes: StateFlow<Int?> = _sleepTimerMinutes.asStateFlow()

    private val _selectedSubtitleLanguage = MutableStateFlow<String?>("OFF")
    val selectedSubtitleLanguage: StateFlow<String?> = _selectedSubtitleLanguage.asStateFlow()
    private val _selectedSubtitleLabel = MutableStateFlow<String?>(null)
    val selectedSubtitleLabel: StateFlow<String?> = _selectedSubtitleLabel.asStateFlow()
    private var selectedSubtitleDisplayLabel: String? = null

    fun setSubtitleLanguage(languageCode: String?, displayLabel: String? = null) {
        _selectedSubtitleLanguage.value = languageCode
        selectedSubtitleDisplayLabel = displayLabel
        _selectedSubtitleLabel.value = if (languageCode == null || languageCode == "OFF") null else displayLabel
        val controller = mediaController ?: return
        applyTextTrackSelection(controller, languageCode, displayLabel)
    }

    private fun normalizeLangForMatch(code: String?): String {
        val clean = code?.trim()?.lowercase().orEmpty()
        return when {
            clean == "in" -> "id"
            clean.startsWith("in-") -> "id-" + clean.substring(3)
            else -> clean
        }
    }

    private fun languagesMatch(trackLang: String?, targetLang: String): Boolean {
        val a = normalizeLangForMatch(trackLang)
        val b = normalizeLangForMatch(targetLang)
        if (a.isEmpty() || b.isEmpty()) return false
        return a == b || a.substringBefore("-") == b.substringBefore("-")
    }

    private fun applyTextTrackSelection(player: Player, languageCode: String?, displayLabel: String?) {
        if (languageCode == null || languageCode == "OFF") {
            player.trackSelectionParameters = player.trackSelectionParameters
                .buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build()
            return
        }

        val targetNorm = normalizeLangForMatch(languageCode)
        val textGroups = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        var matchedGroup: Tracks.Group? = null
        var matchedTrackIndex = -1

        // 1. Prioritaskan kecocokan label persis (misal Bahasa Indonesia (otomatis) vs manual)
        if (!displayLabel.isNullOrBlank()) {
            for (group in textGroups) {
                for (i in 0 until group.length) {
                    val fmt = group.getTrackFormat(i)
                    if (fmt.label.equals(displayLabel, ignoreCase = true) && languagesMatch(fmt.language, targetNorm)) {
                        matchedGroup = group
                        matchedTrackIndex = i
                        break
                    }
                }
                if (matchedGroup != null) break
            }
        }

        // 2. Cocokkan kode bahasa (mendukung padanan ISO 'id' dan 'in')
        if (matchedGroup == null) {
            for (group in textGroups) {
                for (i in 0 until group.length) {
                    val fmt = group.getTrackFormat(i)
                    if (languagesMatch(fmt.language, targetNorm)) {
                        matchedGroup = group
                        matchedTrackIndex = i
                        break
                    }
                }
                if (matchedGroup != null) break
            }
        }

        val builder = player.trackSelectionParameters
            .buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .setPreferredTextLanguage(targetNorm)
            .setSelectUndeterminedTextLanguage(true)

        if (matchedGroup != null && matchedTrackIndex >= 0) {
            builder.addOverride(TrackSelectionOverride(matchedGroup.mediaTrackGroup, matchedTrackIndex))
        }
        player.trackSelectionParameters = builder.build()
    }

    private var progressTrackingJob: Job? = null
    private var cachedDefaultQuality: Int = 0
    private var cachedCellularMaxQuality: Int = 0

    init {
        // Pulihkan antrean persisten jika ada agar saat keluar-masuk aplikasi antrean tidak hilang
        val savedQueue = QueuePersistence.loadQueue(context)
        if (savedQueue != null && savedQueue.first.isNotEmpty()) {
            _queue.value = savedQueue.first
            _currentPlaylist.value = savedQueue.second
            _currentIndex.value = savedQueue.third.coerceIn(0, savedQueue.first.size - 1)
        }

        connectToService()
        scope.launch {
            preferencesRepository.autoplayNext.collect { enabled ->
                isAutoplayEnabled.value = enabled
            }
        }
        scope.launch {
            preferencesRepository.defaultQuality.collect { quality ->
                val prev = cachedDefaultQuality
                cachedDefaultQuality = quality
                _isAutoQuality.value = (quality <= 0)
                if (prev != quality) {
                    streamBundleCache.clear()
                    switchCurrentVideoToQuality(quality)
                }
            }
        }
        scope.launch {
            preferencesRepository.cellularMaxQuality.collect { quality ->
                cachedCellularMaxQuality = quality
                streamBundleCache.clear()
            }
        }
        scope.launch {
            preferencesRepository.defaultSpeed.collect { speed ->
                if (speed > 0f) {
                    _playbackSpeed.value = speed
                    mediaController?.setPlaybackSpeed(speed)
                }
            }
        }
        scope.launch {
            preferencesRepository.defaultAudioOnly.collect { audioOnly ->
                if (_currentStreamBundle.value == null) {
                    _isAudioOnly.value = audioOnly
                }
            }
        }
        setupNetworkConnectivityMonitor()
    }

    private var isConnectingToService = false

    private fun connectToService() {
        if (isConnectingToService) return
        isConnectingToService = true
        val sessionToken = SessionToken(
            context,
            ComponentName(context, PlaybackService::class.java)
        )
        val controllerFuture = MediaController.Builder(context, sessionToken)
            .setListener(object : MediaController.Listener {
                override fun onDisconnected(controller: MediaController) {
                    if (mediaController === controller) {
                        mediaController = null
                        _playerState.value = null
                    }
                    isConnectingToService = false
                    if (hasActivePlaybackSession()) {
                        scope.launch {
                            delay(400)
                            startPlaybackService()
                            connectToService()
                        }
                    }
                }
            })
            .buildAsync()

        controllerFuture.addListener({
            isConnectingToService = false
            try {
                val controller = controllerFuture.get()
                mediaController = controller
                _playerState.value = controller
                setupPlayerListener(controller)

                // Jika PlaybackService di latar belakang sudah memutar lagu, pulihkan state di UI seketika!
                val activeMedia = controller.currentMediaItem
                val activeId = activeMedia?.mediaId
                if (!activeId.isNullOrEmpty()) {
                    val qIdx = _queue.value.indexOfFirst { it.id == activeId }
                    if (qIdx >= 0) {
                        _currentIndex.value = qIdx
                    }
                    _isPlaying.value = controller.isPlaying
                    _playbackState.value = controller.playbackState
                    _currentPositionMs.value = controller.currentPosition.coerceAtLeast(0L)
                    _durationMs.value = controller.duration.coerceAtLeast(0L)
                    _bufferedPositionMs.value = controller.bufferedPosition.coerceAtLeast(0L)
                    _isMiniPlayerVisible.value = true

                    if (_currentStreamBundle.value == null || _currentStreamBundle.value?.videoId != activeId) {
                        scope.launch {
                            val maxHeight = getEffectiveMaxHeight()
                            repository.getStreamInfo(activeId, maxHeight = maxHeight).onSuccess { bundle ->
                                _currentStreamBundle.value = bundle
                            }
                        }
                    }

                    startProgressTracking()
                    if (controller.isPlaying) {
                        acquireWakeLocks()
                    }
                }

                pendingPlayBundle?.let { (b, audio, startPos) ->
                    pendingPlayBundle = null
                    playVideo(b, audio, startPositionMs = startPos)
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }, ContextCompat.getMainExecutor(context))
    }

    private var bufferingWatchdogJob: Job? = null

    private fun cancelBufferingWatchdog() {
        bufferingWatchdogJob?.cancel()
        bufferingWatchdogJob = null
    }

    private fun checkBufferingStall(player: Player) {
        cancelBufferingWatchdog()
        if (!player.playWhenReady) return

        val isLiveStream = player.isCurrentMediaItemLive || _currentStreamBundle.value?.isLive == true
        if (isLiveStream) {
            // Pemulihan lembut khusus Live Stream HLS: tidak pernah memotong live ke autoplay,
            // tetapi jika buffer live membeku > 10 detik, sinkronkan ke live edge atau segarkan manifest.
            acquireWakeLocks(30_000L)
            bufferingWatchdogJob = scope.launch {
                var lastBuf = player.bufferedPosition.coerceAtLeast(0L)
                var lastPos = player.currentPosition.coerceAtLeast(0L)
                var stallTicks = 0
                while (isActive) {
                    delay(2500)
                    val ctrl = mediaController ?: break
                    if (ctrl.playbackState != Player.STATE_BUFFERING || !ctrl.playWhenReady) {
                        break
                    }
                    val curBuf = ctrl.bufferedPosition.coerceAtLeast(0L)
                    val curPos = ctrl.currentPosition.coerceAtLeast(0L)
                    if (curBuf > lastBuf + 256L || curPos > lastPos + 256L) {
                        lastBuf = curBuf
                        lastPos = curPos
                        stallTicks = 0
                    } else {
                        stallTicks++
                        if (stallTicks == 4) {
                            // ~10 detik live macet: lompat ke live edge agar window HLS tidak kedaluwarsa
                            try {
                                ctrl.seekToDefaultPosition()
                                ctrl.prepare()
                                ctrl.play()
                            } catch (_: Exception) {}
                        } else if (stallTicks >= 8) {
                            // ~20 detik masih macet: segarkan URL manifest HLS baru
                            val vid = _currentStreamBundle.value?.videoId.orEmpty()
                            if (vid.isNotEmpty() && !isRecoveringFromExpiredUrl) {
                                isRecoveringFromExpiredUrl = true
                                streamBundleCache.remove(vid)
                                try {
                                    val maxHeight = getEffectiveMaxHeightSuspend()
                                    repository.getStreamInfo(vid, maxHeight = maxHeight).onSuccess { fresh ->
                                        playVideo(fresh, audioOnly = _isAudioOnly.value, addToHistory = false, startPositionMs = 0L)
                                    }
                                } catch (_: Exception) {
                                } finally {
                                    isRecoveringFromExpiredUrl = false
                                }
                            }
                            break
                        }
                    }
                }
            }
            return
        }

        val pos = player.currentPosition.coerceAtLeast(0L)
        val dur = player.duration.coerceAtLeast(0L)
        val isNearEnd = dur > 10_000L && (pos >= dur - 3_000L || (dur > 0 && pos >= (dur * 0.98f).toLong()))

        acquireWakeLocks(30_000L)

        if (player.playWhenReady && !isNearEnd) {
            bufferingWatchdogJob = scope.launch {
                var lastBuf = player.bufferedPosition.coerceAtLeast(0L)
                var stallTicks = 0
                while (isActive) {
                    delay(2200)
                    val ctrl = mediaController ?: break
                    if (ctrl.playbackState != Player.STATE_BUFFERING || !ctrl.playWhenReady) {
                        break
                    }
                    val curBuf = ctrl.bufferedPosition.coerceAtLeast(0L)
                    val curPos = ctrl.currentPosition.coerceAtLeast(0L)
                    if (curBuf > lastBuf + 256L) {
                        // Data aktif terus mengalir masuk ke buffer — biarkan berjalan normal
                        lastBuf = curBuf
                        stallTicks = 0
                    } else {
                        stallTicks++
                        if (stallTicks == 4) {
                            // ~8.8 detik buffer benar-benar diam tanpa progres:
                            // Untuk mode Auto non-DASH, turunkan kualitas bertahap; jika DASH/lainnya cukup prepare() ulang tanpa mereset posisi!
                            val currentBundle = _currentStreamBundle.value
                            val isSingleProgressive = currentBundle != null && currentBundle.dashManifestXml.isNullOrBlank()
                            if (isSingleProgressive && _isAutoQuality.value && currentBundle!!.selectedHeight > 144) {
                                val lower = currentBundle.availableQualities
                                    .filter { it.height in 144 until currentBundle.selectedHeight && it.url.isNotEmpty() }
                                    .maxByOrNull { it.height }
                                if (lower != null) {
                                    val audioToUse = if (lower.isMuxed) "" else currentBundle.selectedAudioUrl.ifEmpty { currentBundle.fallbackAudioUrl.orEmpty() }
                                    playVideo(
                                        currentBundle.copy(
                                            selectedVideoUrl = lower.url,
                                            selectedAudioUrl = audioToUse,
                                            selectedHeight = lower.height,
                                        ),
                                        audioOnly = _isAudioOnly.value,
                                        addToHistory = false,
                                        startPositionMs = curPos,
                                    )
                                    break
                                }
                            }
                            try {
                                ctrl.prepare()
                                ctrl.play()
                            } catch (_: Exception) {}
                        } else if (stallTicks >= 8) {
                            // ~17.6 detik tetap macet total: segarkan URL stream CDN baru secara otomatis di posisi terakhir
                            val vid = _currentStreamBundle.value?.videoId.orEmpty()
                            if (vid.isNotEmpty() && !isRecoveringFromExpiredUrl) {
                                isRecoveringFromExpiredUrl = true
                                streamBundleCache.remove(vid)
                                try {
                                    val maxHeight = getEffectiveMaxHeightSuspend()
                                    repository.getStreamInfo(vid, maxHeight = maxHeight).onSuccess { fresh ->
                                        playVideo(fresh, audioOnly = _isAudioOnly.value, addToHistory = false, startPositionMs = curPos)
                                    }
                                } catch (_: Exception) {
                                } finally {
                                    isRecoveringFromExpiredUrl = false
                                }
                            }
                            break
                        }
                    }
                }
            }
        } else if (isNearEnd) {
            // 2. Pantau jika video habis di detik-detik akhir
            bufferingWatchdogJob = scope.launch {
                delay(3500)
                if (mediaController?.playbackState == Player.STATE_BUFFERING && !isTransitioningAutoplay) {
                    handlePlaybackEnded()
                }
            }
        }
    }

    private fun setupPlayerListener(player: Player) {
        player.addListener(object : Player.Listener {
            override fun onTracksChanged(tracks: Tracks) {
                // 1. Sinkronkan trek subtitle aktif
                val desiredLang = _selectedSubtitleLanguage.value
                if (!desiredLang.isNullOrBlank() && !desiredLang.equals("OFF", ignoreCase = true)) {
                    val hasSelectedMatchingTextTrack = tracks.groups.any { group ->
                        group.type == C.TRACK_TYPE_TEXT && (0 until group.length).any { idx ->
                            if (!group.isTrackSelected(idx)) return@any false
                            val fmt = group.getTrackFormat(idx)
                            val labelMatch = selectedSubtitleDisplayLabel.isNullOrBlank() ||
                                fmt.label.equals(selectedSubtitleDisplayLabel, ignoreCase = true)
                            labelMatch && languagesMatch(fmt.language, desiredLang)
                        }
                    }
                    if (!hasSelectedMatchingTextTrack && tracks.groups.any { it.type == C.TRACK_TYPE_TEXT }) {
                        applyTextTrackSelection(player, desiredLang, selectedSubtitleDisplayLabel)
                    }
                }

                // 2. Terapkan & pantau resolusi video aktif secara real-time untuk DASH / mode Auto
                val current = _currentStreamBundle.value
                if (current != null && !current.isLive && !_isAudioOnly.value && !current.dashManifestXml.isNullOrBlank()) {
                    val videoGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO && it.length > 0 }
                    val totalVideoTracks = videoGroups.sumOf { it.length }
                    if (totalVideoTracks > 1) {
                        val effectiveMax = getEffectiveMaxHeight()
                        val availHeights = current.availableQualities.mapNotNull { it.height.takeIf { h -> h >= 144 } }
                        val primaryGroup = videoGroups.first()
                        val selectedIndices = (0 until primaryGroup.length).filter { primaryGroup.isTrackSelected(it) }
                        val singleSelectedHeight = if (selectedIndices.size == 1) {
                            resolveTrackNominalHeight(primaryGroup.getTrackFormat(selectedIndices.first()), availHeights)
                        } else {
                            null
                        }

                        if (!_isAutoQuality.value && effectiveMax > 0) {
                            val hasMatchingCap = videoGroups.any { g ->
                                val heights = (0 until g.length).map { resolveTrackNominalHeight(g.getTrackFormat(it), availHeights) }
                                val expected = heights.firstOrNull { it == effectiveMax }
                                    ?: heights.filter { it in 144..effectiveMax }.maxOrNull()
                                    ?: heights.minOrNull()
                                val groupFlags = (0 until g.length).map { g.isTrackSelected(it) }
                                val groupSingleIdx = id.katube.data.extractor.StreamSelector.detectSingleSelectedTrackIndex(groupFlags)
                                val groupSingleHeight = groupSingleIdx?.let {
                                    resolveTrackNominalHeight(g.getTrackFormat(it), availHeights)
                                }
                                expected != null &&
                                    groupSingleHeight == expected &&
                                    player.trackSelectionParameters.overrides.containsKey(g.mediaTrackGroup)
                            }
                            if (!hasMatchingCap) {
                                applyDashTrackSelection(player, tracks, isAuto = false, targetHeight = effectiveMax)
                                return
                            }
                        } else if (_isAutoQuality.value && effectiveMax > 0) {
                            val selectedExceedsCap = selectedIndices.any { idx ->
                                resolveTrackNominalHeight(primaryGroup.getTrackFormat(idx), availHeights) > effectiveMax
                            }
                            if (selectedExceedsCap) {
                                applyDashTrackSelection(player, tracks, isAuto = true, targetHeight = effectiveMax)
                                return
                            }
                        }

                        // Perbarui label height HANYA jika hanya 1 trek terkunci (manual),
                        // jangan ambil indeks 0 (144p) saat mode Auto (multi-trek ABR aktif).
                        if (singleSelectedHeight != null && singleSelectedHeight >= 144 && current.selectedHeight != singleSelectedHeight) {
                            _currentStreamBundle.value = current.copy(selectedHeight = singleSelectedHeight)
                        }
                    }
                }
            }

            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                if (videoSize.width <= 0 || videoSize.height <= 0) return
                val current = _currentStreamBundle.value ?: return
                val activeMediaId = player.currentMediaItem?.mediaId
                if (!activeMediaId.isNullOrBlank() && activeMediaId != current.videoId) return
                if (_isAudioOnly.value) return
                if (_isAutoQuality.value || current.selectedHeight <= 0) {
                    val availHeights = current.availableQualities.mapNotNull { it.height.takeIf { h -> h >= 144 } }
                    val resolved = id.katube.data.extractor.StreamSelector.snapToStandardYouTubeHeight(
                        width = videoSize.width,
                        height = videoSize.height,
                        availableHeights = availHeights,
                    )
                    if (resolved >= 144 && current.selectedHeight != resolved) {
                        _currentStreamBundle.value = current.copy(selectedHeight = resolved)
                    }
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                _isPlaying.value = isPlaying
                if (isPlaying || player.playWhenReady) {
                    acquireWakeLocks()
                    startProgressTracking()
                } else {
                    val state = mediaController?.playbackState ?: Player.STATE_IDLE
                    // Tetap pantau tracking saat buffering atau pause agar garis buffer putih terus diperbarui secara realtime
                    if (state == Player.STATE_IDLE || state == Player.STATE_ENDED) {
                        stopProgressTracking()
                    }
                    // Hanya lepas wake lock jika user benar-benar PAUSE (playWhenReady == false) dan tidak sedang transisi
                    if (!isTransitioningAutoplay && !player.playWhenReady) {
                        releaseWakeLocks()
                    }
                    val currentVideoId = _currentStreamBundle.value?.videoId.orEmpty()
                    val pos = _currentPositionMs.value
                    val dur = _durationMs.value
                    if (currentVideoId.isNotEmpty() && pos > 1000L) {
                        onPlaybackProgress?.invoke(currentVideoId, pos, dur, true)
                    }
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                _playbackState.value = playbackState
                _durationMs.value = player.duration.coerceAtLeast(0L)
                _bufferedPositionMs.value = player.bufferedPosition.coerceAtLeast(0L)

                if (playbackState == Player.STATE_BUFFERING || playbackState == Player.STATE_READY) {
                    startProgressTracking()
                }

                if (playbackState == Player.STATE_READY) {
                    cancelBufferingWatchdog()
                    isTransitioningAutoplay = false
                    isPreparingNewVideo = false
                    val targetSeek = pendingSeekPositionMs
                    if (targetSeek > 0L) {
                        pendingSeekPositionMs = 0L
                        if (kotlin.math.abs(player.currentPosition - targetSeek) > 2000L) {
                            player.seekTo(targetSeek)
                        }
                    }
                } else if (playbackState == Player.STATE_BUFFERING) {
                    checkBufferingStall(player)
                } else if (playbackState == Player.STATE_ENDED) {
                    cancelBufferingWatchdog()
                    stopProgressTracking()
                    handlePlaybackEnded(fromStateEnded = true)
                } else if (playbackState == Player.STATE_IDLE) {
                    cancelBufferingWatchdog()
                    stopProgressTracking()
                }
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                error.printStackTrace()
                cancelBufferingWatchdog()
                isTransitioningAutoplay = false
                isPreparingNewVideo = false

                val cause = error.cause
                val isLive = player.isCurrentMediaItemLive || _currentStreamBundle.value?.isLive == true
                val currentVideoId = _currentStreamBundle.value?.videoId.orEmpty()

                // 0. Live stream tertinggal dari window live (BehindLiveWindowException):
                // Wajib lompat kembali ke live edge dengan seekToDefaultPosition() sebelum prepare()!
                val isBehindLiveWindow = error.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW ||
                    cause?.javaClass?.simpleName == "BehindLiveWindowException"
                if (isBehindLiveWindow) {
                    try {
                        mediaController?.let { ctrl ->
                            ctrl.seekToDefaultPosition()
                            ctrl.prepare()
                            ctrl.play()
                            return
                        }
                    } catch (_: Exception) {}
                }

                // 0.5 Jika manifest/kontainer DASH mengalami anomali pada video tertentu, fallback otomatis ke progressive MergingMediaSource
                val currentActive = _currentStreamBundle.value
                val isContainerOrFormatError = error.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ||
                    error.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED ||
                    error.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED
                if (currentActive != null && !currentActive.dashManifestXml.isNullOrBlank() && isContainerOrFormatError) {
                    val resumePos = (mediaController?.currentPosition ?: _currentPositionMs.value).coerceAtLeast(0L)
                    playVideo(currentActive.copy(dashManifestXml = null), audioOnly = _isAudioOnly.value, addToHistory = false, startPositionMs = resumePos)
                    return
                }

                // Penanganan otomatis jika URL streaming CDN YouTube kedaluwarsa (HTTP 403 Forbidden / 410 Gone)
                val isHttpExpired = (cause is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException &&
                    (cause.responseCode == 403 || cause.responseCode == 410)) ||
                    error.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ||
                    error.message?.contains("403", ignoreCase = true) == true ||
                    error.message?.contains("410", ignoreCase = true) == true

                if (isHttpExpired && currentVideoId.isNotEmpty() && !isRecoveringFromExpiredUrl) {
                    isRecoveringFromExpiredUrl = true
                    val resumePos = if (isLive) 0L else (mediaController?.currentPosition ?: _currentPositionMs.value).coerceAtLeast(0L)
                    streamBundleCache.remove(currentVideoId)
                    scope.launch {
                        try {
                            val maxHeight = getEffectiveMaxHeight()
                            repository.getStreamInfo(currentVideoId, maxHeight = maxHeight).onSuccess { freshBundle ->
                                playVideo(freshBundle, audioOnly = _isAudioOnly.value, addToHistory = false, startPositionMs = resumePos)
                            }
                        } finally {
                            delay(3000)
                            isRecoveringFromExpiredUrl = false
                        }
                    }
                    return
                }

                // Penanganan otomatis error koneksi jaringan (Timeout, DNS drop, peralihan WiFi <-> Seluler):
                val isNetworkError = error.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                    error.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
                    error.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_IO_UNSPECIFIED ||
                    cause is java.io.IOException ||
                    cause is java.net.SocketTimeoutException ||
                    cause is java.net.UnknownHostException

                if (isNetworkError && currentVideoId.isNotEmpty() && !isRetryingNetwork) {
                    isRetryingNetwork = true
                    scope.launch {
                        try {
                            delay(1500)
                            val ctrl = mediaController
                            if (ctrl != null && ctrl.playbackState == Player.STATE_IDLE) {
                                if (isLive) ctrl.seekToDefaultPosition()
                                ctrl.prepare()
                                ctrl.play()
                            }
                        } catch (e: Exception) {
                            e.printStackTrace()
                        } finally {
                            delay(2500)
                            isRetryingNetwork = false
                        }
                    }
                    return
                }

                // Jika error fatal terjadi pada Live Stream: sinkronkan ulang live edge, lalu refresh manifest jika masih macet
                if (isLive && currentVideoId.isNotEmpty()) {
                    scope.launch {
                        delay(1500)
                        val ctrl = mediaController
                        if (ctrl != null && ctrl.playbackState == Player.STATE_IDLE) {
                            try {
                                ctrl.seekToDefaultPosition()
                                ctrl.prepare()
                                ctrl.play()
                            } catch (_: Exception) {}
                        }
                        delay(3000)
                        val stillIdle = mediaController?.playbackState == Player.STATE_IDLE
                        if (stillIdle && _currentStreamBundle.value?.videoId == currentVideoId && !isRecoveringFromExpiredUrl) {
                            isRecoveringFromExpiredUrl = true
                            streamBundleCache.remove(currentVideoId)
                            try {
                                val maxHeight = getEffectiveMaxHeight()
                                repository.getStreamInfo(currentVideoId, maxHeight = maxHeight).onSuccess { fresh ->
                                    playVideo(fresh, audioOnly = _isAudioOnly.value, addToHistory = false, startPositionMs = 0L)
                                }
                            } finally {
                                isRecoveringFromExpiredUrl = false
                            }
                        }
                    }
                    return
                }

                // Jika video sudah di akhir (pos >= dur - 3s) ATAU gagal start di awal (pos <= 2s):
                // Otomatis lompat ke lagu berikutnya agar pemutaran tidak macet / berhenti!
                val pos = mediaController?.currentPosition ?: _currentPositionMs.value
                val dur = mediaController?.duration ?: _durationMs.value
                val isNearEnd = dur > 10_000L && (pos >= dur - 3_000L || (dur > 0 && pos >= (dur * 0.98f).toLong()))
                val isStartFailure = pos <= 2_000L

                if (isNearEnd || isStartFailure) {
                    scope.launch {
                        delay(1200)
                        handlePlaybackEnded(fromStateEnded = true)
                    }
                }
            }
        })
    }

    @Volatile
    var isPreparingNewVideo = false

    @Volatile
    private var isRecoveringFromExpiredUrl = false

    @Volatile
    private var isRetryingNetwork = false

    @Volatile
    private var isExtendingQueue = false

    @Volatile
    private var isPrefetchingNext = false

    @Volatile
    private var lastPlaybackEndedTimestamp: Long = 0L

    @Volatile
    private var lastNetworkRecoveryTimestamp: Long = 0L

    private fun evictStaleConnections() {
        try {
            streamingClient.connectionPool.evictAll()
        } catch (_: Throwable) {}
        try {
            apiHttpClient.connectionPool.evictAll()
        } catch (_: Throwable) {}
    }

    private fun setupNetworkConnectivityMonitor() {
        try {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager ?: return
            val callback = object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) {
                    try {
                        val now = System.currentTimeMillis()
                        if (now - lastNetworkRecoveryTimestamp < 500L) return
                        lastNetworkRecoveryTimestamp = now
                        id.katube.core.util.AdaptiveBandwidthTracker.reset()

                        // WAJIB akses MediaController hanya dari Main Thread (tidak boleh dari ConnectivityThread!)
                        scope.launch(Dispatchers.Main) {
                            try {
                                withContext(Dispatchers.IO) { evictStaleConnections() }
                                delay(200)
                                val ctrl = mediaController ?: return@launch
                                val hasActiveBundle = _currentStreamBundle.value != null
                                val needsResume = ctrl.playbackState == Player.STATE_IDLE || ctrl.playerError != null
                                if (hasActiveBundle && needsResume && ctrl.playWhenReady) {
                                    if (ctrl.isCurrentMediaItemLive) {
                                        ctrl.seekToDefaultPosition()
                                    }
                                    ctrl.prepare()
                                    ctrl.play()
                                }
                                if (hasActiveBundle) {
                                    reapplyQualityConstraintsAfterNetworkChange(ctrl)
                                }
                            } catch (_: Throwable) {}
                        }
                    } catch (_: Throwable) {}
                }

                override fun onLost(network: android.net.Network) {
                    try {
                        scope.launch(Dispatchers.IO) { evictStaleConnections() }
                    } catch (_: Throwable) {}
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                try {
                    cm.registerDefaultNetworkCallback(callback)
                    return
                } catch (_: Throwable) {}
            }

            val request = android.net.NetworkRequest.Builder()
                .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(request, callback)
        } catch (_: Throwable) {}
    }

    private fun reapplyQualityConstraintsAfterNetworkChange(ctrl: Player) {
        val current = _currentStreamBundle.value ?: return
        if (_isAudioOnly.value) return
        val effectiveMax = getEffectiveMaxHeight()
        if (current.isLive) {
            applyVideoResolutionCap(ctrl, effectiveMax, isLive = true)
            return
        }
        if (!current.dashManifestXml.isNullOrBlank()) {
            val tracks = ctrl.currentTracks
            val totalDashVideoTracks = tracks.groups.sumOf { if (it.type == C.TRACK_TYPE_VIDEO) it.length else 0 }
            if (totalDashVideoTracks > 1 && _isAutoQuality.value) {
                val isCell = id.katube.core.util.NetworkUtils.isCellular(context)
                val cellCap = if (isCell && cachedCellularMaxQuality > 0) cachedCellularMaxQuality else 0
                applyDashTrackSelection(ctrl, tracks, isAuto = true, targetHeight = cellCap)
            }
        }
    }

    fun handlePlaybackEnded(fromStateEnded: Boolean = false) {
        cancelBufferingWatchdog()
        if (isPreparingNewVideo) {
            return
        }
        if (fromStateEnded) {
            isTransitioningAutoplay = false
        } else if (isTransitioningAutoplay) {
            return
        }

        val controller = mediaController
        val isLive = controller?.isCurrentMediaItemLive == true || _currentStreamBundle.value?.isLive == true
        // Live stream MUTLAK hanya boleh berakhir jika ExoPlayer mengirim sinyal STATE_ENDED langsung dari manifest
        if (isLive && !fromStateEnded) {
            return
        }

        val now = System.currentTimeMillis()
        if (now - lastPlaybackEndedTimestamp < 2000L) {
            return
        }

        // Jika bukan dari STATE_ENDED (misal dari polling watchdog), lakukan verifikasi posisi
        if (!fromStateEnded) {
            val pos = controller?.currentPosition?.coerceAtLeast(0L) ?: _currentPositionMs.value
            val dur = controller?.duration?.coerceAtLeast(0L) ?: _durationMs.value
            val isReallyEnded = dur > 5_000L && (pos >= dur - 3_500L || (dur > 0 && pos >= (dur * 0.95f).toLong()))
            if (!isReallyEnded) {
                return
            }
        }

        lastPlaybackEndedTimestamp = now
        acquireWakeLocks(3 * 60 * 1000L)
        isTransitioningAutoplay = true
        val currentVideoId = _currentStreamBundle.value?.videoId.orEmpty()
        if (currentVideoId.isNotEmpty()) {
            val durMs = _durationMs.value
            onPlaybackProgress?.invoke(currentVideoId, durMs, durMs, true)
        }
        when (_repeatMode.value) {
            RepeatMode.ONE -> {
                isTransitioningAutoplay = false
                mediaController?.seekTo(0)
                mediaController?.play()
            }
            RepeatMode.ALL -> {
                val videos = _queue.value
                if (videos.isNotEmpty()) {
                    val nextIndex = (_currentIndex.value + 1) % videos.size
                    playQueue(videos, nextIndex, audioOnly = _isAudioOnly.value)
                } else if (isAutoplayEnabled.value) {
                    playAutoplayNext()
                } else {
                    isTransitioningAutoplay = false
                    mediaController?.seekTo(0)
                    mediaController?.play()
                }
            }
            RepeatMode.OFF -> {
                val videos = _queue.value
                val activeIdx = videos.indexOfFirst { it.id == currentVideoId }
                val nextIndex = if (activeIdx >= 0) activeIdx + 1 else _currentIndex.value + 1
                if (videos.isNotEmpty() && nextIndex in videos.indices) {
                    playNextInQueue()
                } else if (isAutoplayEnabled.value) {
                    playAutoplayNext()
                } else {
                    isTransitioningAutoplay = false
                    releaseWakeLocks()
                }
            }
        }
    }

    
    fun addToQueue(video: id.katube.data.model.VideoItem) {
        insertIntoQueue(video, insertAtNext = false)
    }

    fun addToQueueNext(video: id.katube.data.model.VideoItem) {
        insertIntoQueue(video, insertAtNext = true)
    }

    private fun insertIntoQueue(video: id.katube.data.model.VideoItem, insertAtNext: Boolean) {
        if (!video.isPureSingleVideo()) return
        val cleanVideo = video.copy(isMix = false, playlistId = null)
        val currentList = _queue.value.toMutableList()
        val currentBundle = _currentStreamBundle.value

        // Jika antrean kosong namun ada video yang sedang aktif diputar, masukkan video aktif sebagai item pertama antrean
        if (currentList.isEmpty() && currentBundle != null && currentBundle.videoId.isNotBlank()) {
            val currentItem = pendingPreviewItem?.takeIf { it.id == currentBundle.videoId }
                ?: id.katube.data.model.VideoItem(
                    id = currentBundle.videoId,
                    url = "https://www.youtube.com/watch?v=${currentBundle.videoId}",
                    title = currentBundle.title,
                    uploaderName = currentBundle.uploaderName,
                    uploaderAvatarUrl = currentBundle.uploaderAvatarUrl,
                    thumbnailUrl = currentBundle.thumbnailUrl,
                    durationSeconds = currentBundle.durationSeconds,
                    viewCount = currentBundle.viewCount,
                    uploadDateText = currentBundle.uploadDateText,
                    isLive = currentBundle.isLive
                )
            currentList.add(currentItem)
            _currentIndex.value = 0
        }

        if (insertAtNext) {
            val insertIndex = (_currentIndex.value + 1).coerceAtMost(currentList.size)
            currentList.add(insertIndex, cleanVideo)
        } else {
            currentList.add(cleanVideo)
        }
        _queue.value = currentList
        prefetchNextStreamIfNeeded()

        // Selaraskan PlaylistItem virtual agar UI antrean selalu sinkron dan tidak hilang
        val existingPl = _currentPlaylist.value
        _currentPlaylist.value = if (existingPl != null && existingPl.id == "KATUBE_QUEUE") {
            existingPl.copy(
                videos = currentList,
                streamCount = currentList.size.toLong(),
                uploaderName = "${currentList.size} video"
            )
        } else if (existingPl != null) {
            val updatedUploader = if (existingPl.uploaderName?.endsWith(" video", ignoreCase = true) == true || existingPl.uploaderName.isNullOrBlank()) {
                "${currentList.size} video"
            } else {
                existingPl.uploaderName
            }
            existingPl.copy(
                videos = currentList,
                streamCount = currentList.size.toLong(),
                uploaderName = updatedUploader
            )
        } else {
            id.katube.data.model.PlaylistItem(
                id = "KATUBE_QUEUE",
                url = "https://www.youtube.com/playlist?list=KATUBE_QUEUE",
                name = "Daftar Antrean",
                uploaderName = "${currentList.size} video",
                streamCount = currentList.size.toLong(),
                videos = currentList
            )
        }

        QueuePersistence.saveQueue(context, currentList, _currentPlaylist.value, _currentIndex.value)

        // Jika player belum memutar apapun, mulai video ini seketika
        if (currentBundle == null || (currentBundle.selectedVideoUrl.isNullOrEmpty() && mediaController?.currentMediaItem == null)) {
            playInBackground(cleanVideo.id, preview = cleanVideo)
        }
    }

    fun playInBackground(videoId: String, preview: id.katube.data.model.VideoItem? = null) {
        if (preview != null) {
            pendingPreviewItem = preview
            _isMiniPlayerVisible.value = true
            isPreparingNewVideo = true
        }
        scope.launch {
            val maxHeight = getEffectiveMaxHeight()
            repository.getStreamInfo(videoId, maxHeight = maxHeight).onSuccess { bundle ->
                playVideo(bundle, audioOnly = true)
            }.onFailure {
                isPreparingNewVideo = false
            }
        }
    }

    fun setQueue(videos: List<id.katube.data.model.VideoItem>, startIndex: Int = 0) {
        val cleanVideos = videos
            .filter { it.isPureSingleVideo() }
            .map { it.copy(isMix = false, playlistId = null) }
        _queue.value = cleanVideos
        val safeStart = startIndex.coerceIn(0, (cleanVideos.size - 1).coerceAtLeast(0))
        _currentIndex.value = safeStart
        QueuePersistence.saveQueue(context, cleanVideos, _currentPlaylist.value, _currentIndex.value)
    }

    fun setPlaylistQueue(playlist: id.katube.data.model.PlaylistItem, startIndex: Int = 0) {
        val cleanVideos = playlist.videos
            .filter { it.isPureSingleVideo(allowPlaylistId = playlist.id) }
            .map { it.copy(isMix = false, playlistId = null) }
        val cleanPlaylist = playlist.copy(videos = cleanVideos)
        _currentPlaylist.value = cleanPlaylist
        _queue.value = cleanVideos

        // Pastikan startIndex disesuaikan ke indeks BARU setelah filter sanitasi
        // Contoh: playlist 45 video → setelah filter jadi 40 video, index 21 mungkin jadi 18.
        // Jika startIndex melebihi ukuran baru, paksa ke 0 agar selalu mulai dari awal.
        val effectiveStartIndex = startIndex.coerceIn(0, (cleanVideos.size - 1).coerceAtLeast(0))
        _currentIndex.value = effectiveStartIndex
        _isShuffleEnabled.value = false
        QueuePersistence.saveQueue(context, cleanVideos, cleanPlaylist, effectiveStartIndex)
    }

    fun clearPlaylistQueue() {
        _currentPlaylist.value = null
        _queue.value = emptyList()
        _currentIndex.value = 0
        _isShuffleEnabled.value = false
        QueuePersistence.clearQueue(context)
    }

    fun removeVideoFromQueue(videoId: String) {
        val currentQ = _queue.value.toMutableList()
        val removeIndex = currentQ.indexOfFirst { it.id == videoId }
        if (removeIndex >= 0) {
            currentQ.removeAt(removeIndex)
            _queue.value = currentQ

            val pl = _currentPlaylist.value
            if (pl != null) {
                val updatedVideos = pl.videos.filter { it.id != videoId }
                _currentPlaylist.value = pl.copy(
                    videos = updatedVideos,
                    streamCount = updatedVideos.size.toLong(),
                    uploaderName = if (pl.id == "KATUBE_QUEUE") "${updatedVideos.size} video" else pl.uploaderName
                )
            }

            val curIdx = _currentIndex.value
            if (removeIndex < curIdx) {
                _currentIndex.value = (curIdx - 1).coerceAtLeast(0)
            } else if (removeIndex == curIdx) {
                if (currentQ.isNotEmpty()) {
                    val nextIdx = curIdx.coerceAtMost(currentQ.size - 1)
                    _currentIndex.value = nextIdx
                } else {
                    clearPlaylistQueue()
                }
            }
            QueuePersistence.saveQueue(context, _queue.value, _currentPlaylist.value, _currentIndex.value)
        }
    }

    fun toggleShuffle() {
        val nextShuffle = !_isShuffleEnabled.value
        _isShuffleEnabled.value = nextShuffle
        val playlist = _currentPlaylist.value
        if (nextShuffle && _queue.value.size > 1) {
            val currentVideo = _queue.value.getOrNull(_currentIndex.value)
            val others = _queue.value.filterIndexed { index, _ -> index != _currentIndex.value }.shuffled()
            if (currentVideo != null) {
                _queue.value = listOf(currentVideo) + others
                _currentIndex.value = 0
            }
        } else if (!nextShuffle && playlist != null) {
            val currentVideo = _queue.value.getOrNull(_currentIndex.value)
            _queue.value = playlist.videos
            val origIndex = if (currentVideo != null) playlist.videos.indexOfFirst { it.id == currentVideo.id } else 0
            _currentIndex.value = if (origIndex >= 0) origIndex else 0
        }
    }

    fun setCurrentIndex(index: Int) {
        _currentIndex.value = index.coerceIn(0, (_queue.value.size - 1).coerceAtLeast(0))
    }

    fun getEffectiveMaxHeight(): Int {
        return try {
            val defaultMaxHeight = cachedDefaultQuality
            val cellularMaxHeight = cachedCellularMaxQuality
            val isCellular = id.katube.core.util.NetworkUtils.isCellular(context)
            if (isCellular && cellularMaxHeight > 0) {
                if (defaultMaxHeight <= 0 || defaultMaxHeight > cellularMaxHeight) cellularMaxHeight else defaultMaxHeight
            } else {
                defaultMaxHeight
            }
        } catch (_: Exception) {
            0
        }
    }

    suspend fun getEffectiveMaxHeightSuspend(): Int {
        return try {
            val defaultMaxHeight = try { preferencesRepository.defaultQuality.first() } catch (_: Exception) { cachedDefaultQuality }
            val cellularMaxHeight = try { preferencesRepository.cellularMaxQuality.first() } catch (_: Exception) { cachedCellularMaxQuality }
            cachedDefaultQuality = defaultMaxHeight
            cachedCellularMaxQuality = cellularMaxHeight
            val isCellular = id.katube.core.util.NetworkUtils.isCellular(context)
            if (isCellular && cellularMaxHeight > 0) {
                if (defaultMaxHeight <= 0 || defaultMaxHeight > cellularMaxHeight) cellularMaxHeight else defaultMaxHeight
            } else {
                defaultMaxHeight
            }
        } catch (_: Exception) {
            cachedDefaultQuality
        }
    }

    fun switchCurrentVideoToQuality(targetHeight: Int) {
        applyQualitySwitch(targetHeight = targetHeight, persistPreference = false)
    }

    private fun applyQualitySwitch(targetHeight: Int, persistPreference: Boolean) {
        val current = _currentStreamBundle.value ?: return
        val cleanTargetHeight = targetHeight.coerceAtLeast(0)
        val isAuto = cleanTargetHeight <= 0
        _isAutoQuality.value = isAuto
        if (isAuto) {
            hasDecoderFormatForVideoId = null
        }

        if (persistPreference) {
            // Update cache secara sinkron agar DataStore collector tidak memicu restart ganda
            cachedDefaultQuality = cleanTargetHeight
            scope.launch {
                try {
                    preferencesRepository.setDefaultQuality(cleanTargetHeight)
                } catch (_: Exception) {}
            }
        }

        if (current.isLive) {
            _currentStreamBundle.value = current.copy(selectedHeight = cleanTargetHeight)
            mediaController?.let { applyVideoResolutionCap(it, cleanTargetHeight, isLive = true) }
            return
        }

        val controller = mediaController
        val tracks = controller?.currentTracks
        val totalDashVideoTracks = if (!_isAudioOnly.value && !current.dashManifestXml.isNullOrBlank() && tracks != null) {
            tracks.groups.sumOf { if (it.type == C.TRACK_TYPE_VIDEO) it.length else 0 }
        } else {
            0
        }

        // Cek apakah resolusi target tersedia di trek DASH aktif: jika ya, pindah mulus IN-PLACE tanpa lag & tanpa putus audio!
        if (controller != null && tracks != null && totalDashVideoTracks > 1) {
            val videoHeightsInDash = tracks.groups
                .filter { it.type == C.TRACK_TYPE_VIDEO }
                .flatMap { g -> (0 until g.length).map { resolveTrackNominalHeight(g.getTrackFormat(it)) } }
                .filter { it >= 144 }
                .toSet()

            val effectiveCapForDash = if (isAuto) {
                val isCell = id.katube.core.util.NetworkUtils.isCellular(context)
                if (isCell && cachedCellularMaxQuality > 0) cachedCellularMaxQuality else 0
            } else {
                cleanTargetHeight
            }

            if (isAuto || videoHeightsInDash.contains(cleanTargetHeight) ||
                current.availableQualities.none { it.height == cleanTargetHeight && it.url.isNotEmpty() }
            ) {
                val resolvedHeight = applyDashTrackSelection(
                    player = controller,
                    tracks = tracks,
                    isAuto = isAuto,
                    targetHeight = effectiveCapForDash,
                )
                if (resolvedHeight != null && resolvedHeight >= 144) {
                    _currentStreamBundle.value = current.copy(selectedHeight = resolvedHeight)
                }
                return
            }
        }

        if (current.selectedVideoUrl.isNullOrEmpty() && current.selectedAudioUrl.isEmpty()) return

        if (isAuto) {
            val autoTargetHeight = getEffectiveMaxHeight().takeIf { it > 0 }
                ?: id.katube.core.util.NetworkUtils.getOptimalAutoResolution(context)
            val autoStream = current.availableQualities
                .filter { it.height in 144..autoTargetHeight && it.url.isNotEmpty() }
                .maxByOrNull { it.height }
                ?: current.availableQualities.filter { it.height >= 144 && it.url.isNotEmpty() }.minByOrNull { it.height }
            if (autoStream != null && (autoStream.height != current.selectedHeight || autoStream.url != current.selectedVideoUrl)) {
                val audioUrlToUse = if (autoStream.isMuxed) "" else current.selectedAudioUrl.ifEmpty { current.fallbackAudioUrl.orEmpty() }
                val updated = current.copy(
                    selectedVideoUrl = autoStream.url,
                    selectedAudioUrl = audioUrlToUse,
                    selectedHeight = autoStream.height,
                )
                val savedPos = mediaController?.currentPosition ?: _currentPositionMs.value
                playVideo(updated, audioOnly = _isAudioOnly.value, addToHistory = false, startPositionMs = savedPos)
            }
            return
        }

        val matchedQuality = current.availableQualities.firstOrNull { it.height == cleanTargetHeight && it.url.isNotEmpty() }
            ?: current.availableQualities.filter { it.height in 144..cleanTargetHeight && it.url.isNotEmpty() }.maxByOrNull { it.height }
        if (matchedQuality == null || matchedQuality.url.isEmpty()) {
            scope.launch {
                repository.getStreamInfo(current.videoId, maxHeight = cleanTargetHeight).onSuccess { freshBundle ->
                    val savedPos = mediaController?.currentPosition ?: _currentPositionMs.value
                    playVideo(freshBundle, audioOnly = _isAudioOnly.value, addToHistory = false, startPositionMs = savedPos)
                }
            }
            return
        }

        if (matchedQuality.height != current.selectedHeight || matchedQuality.url != current.selectedVideoUrl) {
            val audioUrlToUse = if (matchedQuality.isMuxed) "" else current.selectedAudioUrl.ifEmpty { current.fallbackAudioUrl.orEmpty() }
            val updated = current.copy(
                selectedVideoUrl = matchedQuality.url,
                selectedAudioUrl = audioUrlToUse,
                selectedHeight = matchedQuality.height,
            )
            val savedPos = mediaController?.currentPosition ?: _currentPositionMs.value
            playVideo(updated, audioOnly = _isAudioOnly.value, addToHistory = false, startPositionMs = savedPos)
        }
    }

    fun playQueue(videos: List<id.katube.data.model.VideoItem>, startIndex: Int = 0, audioOnly: Boolean = _isAudioOnly.value) {
        setQueue(videos, startIndex)
        if (videos.isNotEmpty() && startIndex in videos.indices) {
            val video = videos[startIndex]
            isTransitioningAutoplay = true
            acquireWakeLocks(3 * 60 * 1000L)
            val cached = streamBundleCache[video.id]
            if (cached != null) {
                playVideo(cached, audioOnly = audioOnly)
                return
            }
            scope.launch {
                val maxHeight = getEffectiveMaxHeight()
                setIsAutoQuality(maxHeight <= 0)
                repository.getStreamInfo(video.id, maxHeight = maxHeight).fold(
                    onSuccess = { bundle ->
                        playVideo(bundle, audioOnly = audioOnly)
                    },
                    onFailure = {
                        isTransitioningAutoplay = false
                        playNextInQueue()
                    }
                )
            }
        }
    }

    var activeArtistKeyword: String? = null

    // Cache in-memory StreamBundle terbaru agar lompat ke Sebelumnya / Berikutnya instan 0 ms
    val streamBundleCache = java.util.concurrent.ConcurrentHashMap<String, StreamBundle>()

    fun prefetchNextStreamIfNeeded() {
        // Guard ketat: JANGAN prefetch video lain jika video yang sedang aktif belum dalam kondisi READY & buffer tebal!
        val ctrl = mediaController
        if (ctrl?.currentMediaItem != null) {
            val pos = ctrl.currentPosition.coerceAtLeast(0L)
            val buf = ctrl.bufferedPosition.coerceAtLeast(0L)
            val isHealthy = ctrl.playbackState == Player.STATE_READY &&
                (buf - pos >= 10_000L || pos >= 15_000L)
            if (!isHealthy) return
        }

        val videos = _queue.value
        val currentVideoId = _currentStreamBundle.value?.videoId.orEmpty()
        val activeIdx = videos.indexOfFirst { it.id == currentVideoId }
        val effectiveIdx = if (activeIdx >= 0) activeIdx else _currentIndex.value
        val nextIdx = effectiveIdx + 1
        val nextVideo = videos.getOrNull(nextIdx) ?: pickBestNextAutoplayCandidate()
        if (nextVideo != null && isValidVideoId(nextVideo.id) && !streamBundleCache.containsKey(nextVideo.id)) {
            scope.launch(Dispatchers.IO) {
                try {
                    val maxHeight = getEffectiveMaxHeightSuspend()
                    repository.getStreamInfo(nextVideo.id, maxHeight = maxHeight).onSuccess { nextBundle ->
                        cacheStreamBundle(nextBundle)
                    }
                } catch (_: Exception) {}
            }
        }
    }

    fun cacheStreamBundle(bundle: StreamBundle) {
        if (bundle.videoId.isNotEmpty()) {
            streamBundleCache[bundle.videoId] = bundle
        }
    }

    fun extendMixQueueIfNeeded() {
        val q = _queue.value
        val curIdx = _currentIndex.value
        val pl = _currentPlaylist.value
        val isMix = pl?.id?.startsWith("RD") == true || pl?.id == "KATUBE_QUEUE"
        if (!isMix && !isAutoplayEnabled.value) return
        if (q.isEmpty() || curIdx < q.size - 3 || isExtendingQueue) return

        isExtendingQueue = true
        scope.launch(Dispatchers.IO) {
            try {
                val lastVideo = q.lastOrNull() ?: return@launch
                val seedId = lastVideo.id

                // Tentukan genre seed dari video pertama antrean agar konsisten dari awal hingga akhir
                val seedForGenre = q.firstOrNull() ?: lastVideo
                val genreKeywords = extractGenreKeywords(seedForGenre.title, seedForGenre.uploaderName)
                val isCurrentLong = (seedForGenre.durationSeconds > 1200L)
                val playedSet = _playbackHistory.toSet()

                val relatedResult = syncRepository.fetchWatchNextRelated(seedId).getOrNull()
                val rawCandidates = relatedResult?.relatedVideos.orEmpty()
                    .filter { candidate ->
                        candidate.isPureSingleVideo() &&
                        q.none { it.id == candidate.id }
                    }

                // Filter & urutkan berdasarkan kecocokan genre agar mix tetap serumpun
                val newCandidates = if (genreKeywords.isNotEmpty()) {
                    val scored = rawCandidates
                        .map { it to scoreAutoplayCandidate(it, seedForGenre.title, seedForGenre.uploaderName, genreKeywords, isCurrentLong, playedSet) }
                        .filter { it.second > 0 }
                        .sortedByDescending { it.second }
                        .map { it.first }
                    // Jika setelah filter genre hasilnya kosong, pakai yang terbaik dari raw (hindari album penuh)
                    scored.ifEmpty {
                        rawCandidates.filter { !isFullAlbumOrCompilation(it, isCurrentLong) }
                    }
                } else {
                    rawCandidates.filter { !isFullAlbumOrCompilation(it, isCurrentLong) }
                }

                if (newCandidates.isNotEmpty()) {
                    val extended = q + newCandidates.take(15)
                    _queue.value = extended
                    if (pl != null) {
                        _currentPlaylist.value = pl.copy(
                            videos = extended,
                            streamCount = extended.size.toLong(),
                            uploaderName = if (pl.id == "KATUBE_QUEUE") "${extended.size} video" else pl.uploaderName
                        )
                    }
                    QueuePersistence.saveQueue(context, extended, _currentPlaylist.value, _currentIndex.value)
                }
            } catch (_: Exception) {
            } finally {
                delay(5000)
                isExtendingQueue = false
            }
        }
    }

    fun playNextInQueue(failureHops: Int = 0) {
        prepareVideoJob?.cancel()
        val videos = _queue.value
        val currentVideoId = _currentStreamBundle.value?.videoId.orEmpty()
        val activeIdx = videos.indexOfFirst { it.id == currentVideoId }
        val nextIndex = if (activeIdx >= 0) activeIdx + 1 else _currentIndex.value + 1
        if (videos.isNotEmpty() && nextIndex in videos.indices) {
            isTransitioningAutoplay = true
            acquireWakeLocks(3 * 60 * 1000L)
            _currentIndex.value = nextIndex
            val nextVideo = videos[nextIndex]

            // Jika sudah ada di cache (dari prefetch otomatis), langsung putar instan 0 ms tanpa emit dummy bundle!
            val cached = streamBundleCache[nextVideo.id]
            if (cached != null) {
                playVideo(cached, audioOnly = _isAudioOnly.value)
                return
            }

            // Hentikan segera download/decoder video lama tanpa clearMediaItems() maupun pause() agar wake lock & notifikasi tetap aktif saat transisi
            mediaController?.let { ctrl ->
                try {
                    ctrl.stop()
                } catch (_: Exception) {}
            }
            _isPlaying.value = false
            _currentPositionMs.value = 0L
            _bufferedPositionMs.value = 0L
            _playbackState.value = Player.STATE_BUFFERING

            // Jika belum ada di cache, gunakan pendingPreviewItem tanpa meng-emit bundle kosong dengan url null
            pendingPreviewItem = nextVideo
            _isMiniPlayerVisible.value = true

            // Segera pasang judul, artis, & cover baru di lock screen & bilah status agar tidak tertinggal judul lagu lama!
            val pendingMetadata = MediaMetadata.Builder()
                .setTitle(nextVideo.title)
                .setArtist(nextVideo.uploaderName)
                .setDisplayTitle(nextVideo.title)
                .setSubtitle(nextVideo.uploaderName)
                .setArtworkUri(nextVideo.thumbnailUrl?.let { Uri.parse(it) })
                .build()
            mediaController?.setPlaylistMetadata(pendingMetadata)

            prepareVideoJob = scope.launch {
                val maxHeight = getEffectiveMaxHeightSuspend()
                setIsAutoQuality(maxHeight <= 0)
                try {
                    repository.getStreamInfo(nextVideo.id, maxHeight = maxHeight).fold(
                        onSuccess = { bundle ->
                            playVideo(bundle, audioOnly = _isAudioOnly.value)
                        },
                        onFailure = {
                            isTransitioningAutoplay = false
                            if (failureHops < 2 && nextIndex + 1 in videos.indices) {
                                playNextInQueue(failureHops + 1)
                            } else {
                                _playbackState.value = Player.STATE_IDLE
                            }
                        }
                    )
                } catch (e: Exception) {
                    e.printStackTrace()
                    isTransitioningAutoplay = false
                    if (failureHops < 2 && nextIndex + 1 in videos.indices) {
                        playNextInQueue(failureHops + 1)
                    } else {
                        _playbackState.value = Player.STATE_IDLE
                    }
                }
            }
        } else if (isAutoplayEnabled.value) {
            playAutoplayNext()
        } else {
            isTransitioningAutoplay = false
            releaseWakeLocks()
        }
    }

    fun playAutoplayNext() {
        if (!isAutoplayEnabled.value) {
            isTransitioningAutoplay = false
            releaseWakeLocks()
            return
        }
        prepareVideoJob?.cancel()
        acquireWakeLocks(3 * 60 * 1000L)
        isTransitioningAutoplay = true

        val currentBefore = _currentStreamBundle.value
        val currentVideoId = currentBefore?.videoId.orEmpty()
        // Catat video saat ini ke riwayat pemutaran agar MUTLAK tidak pernah diputar ulang oleh putar otomatis!
        if (currentVideoId.isNotEmpty()) {
            recordHistory(currentVideoId)
        }

        // Simpan daftar video terkait saat ini sebelum transisi
        val existingRelated = currentBefore?.relatedVideos.orEmpty()

        val best = pickBestNextAutoplayCandidate()
        if (best != null && best.isPureSingleVideo() && best.id != currentVideoId) {
            // Jika kandidat terbaik sudah ada di cache (dari prefetch), langsung putar instan 0 ms tanpa jeda!
            val cached = streamBundleCache[best.id]
            if (cached != null) {
                playVideo(cached, audioOnly = _isAudioOnly.value, addToHistory = true)
                return
            }

            // Hentikan segera video lama tanpa clearMediaItems() maupun pause() agar wake lock & notifikasi MediaSession tetap bertahan mulus saat transisi autoplay
            mediaController?.let { ctrl ->
                try {
                    ctrl.stop()
                } catch (_: Exception) {}
            }
            _isPlaying.value = false
            _currentPositionMs.value = 0L
            _bufferedPositionMs.value = 0L
            _playbackState.value = Player.STATE_BUFFERING

            // Jika belum ada di cache, gunakan pendingPreviewItem tanpa meng-emit bundle kosong dengan url null
            pendingPreviewItem = best
            _isMiniPlayerVisible.value = true

            // Langsung perbarui judul, artis, & cover di lock screen & status bar dengan kandidat autoplay teratas
            val pendingMetadata = MediaMetadata.Builder()
                .setTitle(best.title)
                .setArtist(best.uploaderName)
                .setDisplayTitle(best.title)
                .setSubtitle(best.uploaderName)
                .setArtworkUri(best.thumbnailUrl?.let { Uri.parse(it) })
                .build()
            mediaController?.setPlaylistMetadata(pendingMetadata)
        }

        prepareVideoJob = scope.launch {
            try {
                val maxHeight = getEffectiveMaxHeightSuspend()
                setIsAutoQuality(maxHeight <= 0)

                val genreKeywords = extractGenreKeywords(currentBefore?.title.orEmpty(), currentBefore?.uploaderName.orEmpty())
                val isCurrentLong = (currentBefore?.durationSeconds ?: 0L) > 1200L
                val playedHistory = _playbackHistory.toSet()

                val candidateList = mutableListOf<String>()
                if (best != null && best.isPureSingleVideo() && best.id != currentVideoId) {
                    candidateList.add(best.id)
                }

                // Tambahkan kandidat terurut berdasarkan skor serumpun & bukan album
                val sortedRelated = existingRelated
                    .filter { it.isPureSingleVideo() && it.id != currentVideoId }
                    .distinctBy { it.id }
                    .map { it to scoreAutoplayCandidate(it, currentBefore?.title.orEmpty(), currentBefore?.uploaderName.orEmpty(), genreKeywords, isCurrentLong, playedHistory) }
                    .filter { it.second > 0 }
                    .sortedByDescending { it.second }
                    .map { it.first }

                sortedRelated.forEach { rel ->
                    if (!candidateList.contains(rel.id)) {
                        candidateList.add(rel.id)
                    }
                }

                // Jika kandidat masih kosong, ambil langsung rekomendasi via YouTube InnerTube
                if (candidateList.isEmpty() && currentVideoId.isNotEmpty()) {
                    val nextData = syncRepository.fetchWatchNextRelated(currentVideoId).getOrNull()
                    val nextSorted = nextData?.relatedVideos.orEmpty()
                        .filter { it.isPureSingleVideo() && it.id != currentVideoId }
                        .distinctBy { it.id }
                        .map { it to scoreAutoplayCandidate(it, currentBefore?.title.orEmpty(), currentBefore?.uploaderName.orEmpty(), genreKeywords, isCurrentLong, playedHistory) }
                        .filter { it.second > 0 }
                        .sortedByDescending { it.second }
                        .map { it.first }

                    nextSorted.forEach { rel ->
                        if (!candidateList.contains(rel.id)) {
                            candidateList.add(rel.id)
                        }
                    }
                }

                // Jika masih kosong, cari lagu cadangan yang belum diputar (tetap cegah full album)
                if (candidateList.isEmpty()) {
                    existingRelated.forEach { rel ->
                        if (rel.isPureSingleVideo() && rel.id != currentVideoId && !candidateList.contains(rel.id) && !isFullAlbumOrCompilation(rel, isCurrentLong)) {
                            candidateList.add(rel.id)
                        }
                    }
                }

                var playedSuccessfully = false
                // Coba putar kandidat yang tersedia secara berurutan hingga berhasil
                for (targetId in candidateList.take(5)) {
                    val cached = streamBundleCache[targetId]
                    if (cached != null) {
                        playVideo(cached, audioOnly = _isAudioOnly.value, addToHistory = true)
                        playedSuccessfully = true
                        break
                    }

                    val result = repository.getStreamInfo(targetId, maxHeight = maxHeight)
                    if (result.isSuccess) {
                        val nextBundle = result.getOrNull()
                        if (nextBundle != null && (nextBundle.selectedVideoUrl != null || nextBundle.selectedAudioUrl.isNotEmpty())) {
                            playVideo(nextBundle, audioOnly = _isAudioOnly.value, addToHistory = true)
                            playedSuccessfully = true
                            break
                        }
                    }
                }

                // Jika semua kandidat related gagal, cari lagu lain yang SERUMPUN dengan genre (JANGAN PERNAH CARI JUDUL LAGU SAMA!)
                if (!playedSuccessfully) {
                    val query = when {
                        genreKeywords.isNotEmpty() -> genreKeywords.take(2).joinToString(" ")
                        !currentBefore?.uploaderName.isNullOrBlank() -> currentBefore?.uploaderName.orEmpty()
                        else -> currentBefore?.title.orEmpty()
                    }
                    if (query.isBlank()) {
                        isTransitioningAutoplay = false
                        if (mediaController?.isPlaying != true) releaseWakeLocks()
                        return@launch
                    }
                    val searchResult = repository.search(query)
                    if (searchResult.isSuccess) {
                        val items = searchResult.getOrNull().orEmpty()
                        val candidatesFromSearch = items
                            .filter { it.isPureSingleVideo() && it.id != currentVideoId && !isFullAlbumOrCompilation(it, isCurrentLong) && !_playbackHistory.contains(it.id) }
                            .ifEmpty { items.filter { it.isPureSingleVideo() && it.id != currentVideoId && !isFullAlbumOrCompilation(it, isCurrentLong) } }

                        for (searchCandidate in candidatesFromSearch.take(3)) {
                            val streamRes = repository.getStreamInfo(searchCandidate.id, maxHeight = maxHeight)
                            if (streamRes.isSuccess) {
                                val nextBundle = streamRes.getOrNull()
                                if (nextBundle != null && (nextBundle.selectedVideoUrl != null || nextBundle.selectedAudioUrl.isNotEmpty())) {
                                    playVideo(nextBundle, audioOnly = _isAudioOnly.value, addToHistory = true)
                                    playedSuccessfully = true
                                    break
                                }
                            }
                        }
                    }
                }

                if (!playedSuccessfully) {
                    isTransitioningAutoplay = false
                    if (mediaController?.isPlaying != true) {
                        releaseWakeLocks()
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
                isTransitioningAutoplay = false
                if (mediaController?.isPlaying != true) {
                    releaseWakeLocks()
                }
            }
        }
    }

    fun isFullAlbumOrCompilation(video: id.katube.data.model.VideoItem, isCurrentLong: Boolean): Boolean {
        val t = video.title.lowercase()
        val albumPatterns = listOf(
            "full album", "fullalbum", "kompilasi", "kumpulan lagu",
            "best of", "discography", "nonstop", "non-stop", "pilihan terbaik",
            "1 jam", "2 jam", "3 jam", "one hour", "hours"
        )
        if (albumPatterns.any { t.contains(it) }) return true
        if (!isCurrentLong && video.durationSeconds > 900L) {
            return true
        }
        return false
    }

    fun extractGenreKeywords(title: String, uploader: String): List<String> {
        val text = "$title $uploader".lowercase()
        val genreKeywords = listOf(
            // DJ / Remix / EDM
            "dj", "remix", "breakbeat", "jedag jedug", "slowed", "bass", "tiktok", "funkot", "mixtape",
            // Religi / Sholawat / Islamic
            "religi", "sholawat", "shalawat", "marhaban", "ramadhan", "islam", "nasheed", "qasidah", "gambus", "hadroh",
            // Dangdut / Koplo
            "dangdut", "koplo", "kendang", "adella", "pallapa", "campursari", "jaipong", "bajidor",
            // Pop / Akustik
            "pop", "akustik", "acoustic", "cover", "indie", "ballad", "slow rock",
            // Rock / Metal
            "rock", "metal", "hardcore", "punk",
            // Lainnya
            "kpop", "anime", "ost", "lofi", "lo-fi", "jazz", "r&b", "reggae", "ska"
        )
        return genreKeywords.filter { kw ->
            text.contains(Regex("""\b${Regex.escape(kw)}\b"""))
        }
    }

    fun scoreAutoplayCandidate(
        candidate: id.katube.data.model.VideoItem,
        currentTitle: String,
        currentUploader: String,
        genreKeywords: List<String>,
        isCurrentLong: Boolean,
        playedSet: Set<String>
    ): Int {
        if (playedSet.contains(candidate.id)) return -9999
        if (isFullAlbumOrCompilation(candidate, isCurrentLong)) return -9999

        val candTitle = candidate.title.lowercase()
        val curTitle = currentTitle.lowercase()

        // Jangan pernah putar lagu dengan judul yang sama persis (misal judul sama beda upload)
        if (candTitle == curTitle || (candTitle.length > 6 && curTitle.startsWith(candTitle.take(15)))) {
            return -5000
        }

        var score = 100

        // Kesesuaian Genre ("Serumpun")
        var matchedGenreCount = 0
        for (kw in genreKeywords) {
            if (candTitle.contains(kw) || candidate.uploaderName.contains(kw, ignoreCase = true)) {
                matchedGenreCount++
                score += 50
            }
        }
        // Jika lagu saat ini memiliki genre spesifik (misal dj religi), hukum kandidat yang tidak satu rumpun!
        if (genreKeywords.isNotEmpty() && matchedGenreCount == 0) {
            score -= 150
        }

        // Kesamaan Channel/Artis
        if (candidate.uploaderName.isNotBlank() && currentUploader.isNotBlank()) {
            if (candidate.uploaderName.equals(currentUploader, ignoreCase = true)) {
                score += 35
            }
        }

        // Durasi ideal untuk single song (2 - 8 menit: 120s - 480s)
        if (candidate.durationSeconds in 120L..480L) {
            score += 25
        } else if (candidate.durationSeconds in 60L..720L) {
            score += 10
        }

        return score
    }

    fun pickBestNextAutoplayCandidate(): id.katube.data.model.VideoItem? {
        val current = _currentStreamBundle.value ?: return null
        val currentVideoId = current.videoId
        val allCandidates = current.relatedVideos
            .filter { it.isPureSingleVideo() && it.id != currentVideoId }
            .distinctBy { it.id }

        if (allCandidates.isEmpty()) return null

        val playedHistory = _playbackHistory.toSet()
        val genreKeywords = extractGenreKeywords(current.title, current.uploaderName)
        val isCurrentLong = current.durationSeconds > 1200L

        // Urutkan kandidat berdasarkan skor "serumpun" (genre sama, bukan full album, bukan lagu sama)
        val scoredCandidates = allCandidates
            .map { it to scoreAutoplayCandidate(it, current.title, current.uploaderName, genreKeywords, isCurrentLong, playedHistory) }
            .filter { it.second > 0 }
            .sortedByDescending { it.second }

        return scoredCandidates.firstOrNull()?.first
            ?: allCandidates.firstOrNull { !playedHistory.contains(it.id) && !isFullAlbumOrCompilation(it, isCurrentLong) }
            ?: allCandidates.firstOrNull { !playedHistory.contains(it.id) }
            ?: allCandidates.firstOrNull()
    }

    private fun calculateFreshnessScore(uploadDateText: String?): Int {
        if (uploadDateText.isNullOrBlank()) return 50
        val text = uploadDateText.lowercase()
        return when {
            text.contains("detik") || text.contains("second") ||
            text.contains("menit") || text.contains("minute") ||
            text.contains("jam") || text.contains("hour") -> 1000
            text.contains("hari") || text.contains("day") -> {
                val num = text.filter { it.isDigit() }.toIntOrNull() ?: 1
                (900 - (num * 10)).coerceAtLeast(600)
            }
            text.contains("minggu") || text.contains("week") -> {
                val num = text.filter { it.isDigit() }.toIntOrNull() ?: 1
                (550 - (num * 20)).coerceAtLeast(400)
            }
            text.contains("bulan") || text.contains("month") -> {
                val num = text.filter { it.isDigit() }.toIntOrNull() ?: 1
                (350 - (num * 15)).coerceAtLeast(100)
            }
            text.contains("tahun") || text.contains("year") -> {
                val num = text.filter { it.isDigit() }.toIntOrNull() ?: 1
                (80 - (num * 10)).coerceAtLeast(0)
            }
            else -> 50
        }
    }

    fun extractArtistKeyword(title: String, uploader: String): String? {
        val cleanTitle = title
            .replace(Regex("""(?i)\[.*?\]|\(.*?\)|【.*?】"""), "")
            .replace(Regex("""(?i)\b(official|music|video|lirik|lyric|audio|clip|klip|mv|live|karaoke|full album|hq|hd|4k)\b"""), "")
            .trim()

        val parts = cleanTitle.split(Regex("""\s*[-–|:]\s*""")).map { it.trim() }.filter { it.isNotEmpty() }
        var artist: String? = null

        val labelKeywords = listOf(
            "aneka safari", "perdana record", "fortuna", "mega record", "khatulistiwa",
            "pelita utama", "sumber kencana", "global musik", "chgb record", "aglis",
            "teta record", "samudra record", "bw record", "dasa studio", "sakura", "music", "records"
        )

        if (parts.size >= 2) {
            val p0 = parts[0]
            val isP0Label = labelKeywords.any { p0.contains(it, ignoreCase = true) }
            artist = if (isP0Label && parts.size >= 3) {
                parts[1]
            } else if (isP0Label) {
                parts[1]
            } else {
                p0
            }
        } else if (uploader.isNotBlank()) {
            val cleanUploader = uploader
                .replace(Regex("""(?i)\b(official|music|channel|records?|record|entertainment|studio|media|production|tv|topic)\b"""), "")
                .trim()
            if (cleanUploader.length >= 3) {
                artist = cleanUploader
            }
        }

        if (artist != null) {
            artist = artist.split(Regex("""(?i)\s+(?:ft\.?|feat\.?|x|with)\s+"""))[0].trim()
            if (artist.length >= 3 && !artist.equals("lagu", ignoreCase = true)) {
                return artist
            }
        }
        return null
    }

    private fun isValidVideoId(id: String?): Boolean {
        if (id.isNullOrBlank()) return false
        return id.length == 11 && !id.startsWith("RD") && !id.startsWith("PL") && !id.startsWith("VL") && !id.startsWith("UC")
    }

    fun updateRelatedVideos(videos: List<id.katube.data.model.VideoItem>) {
        val current = _currentStreamBundle.value ?: return
        val merged = (current.relatedVideos + videos).distinctBy { it.id }
        _currentStreamBundle.value = current.copy(relatedVideos = merged)
    }

    // Riwayat riil video sebelumnya yang diputar pengguna (untuk tombol Sebelumnya / SkipPrevious)
    private val _playbackHistory = mutableListOf<String>()
    val playbackHistory: List<String> get() = _playbackHistory

    fun recordHistory(videoId: String) {
        if (videoId.isNotEmpty() && _playbackHistory.lastOrNull() != videoId) {
            _playbackHistory.add(videoId)
        }
    }

    fun hasPreviousVideo(): Boolean {
        return _playbackHistory.isNotEmpty() || (_queue.value.isNotEmpty() && _currentIndex.value > 0)
    }

    fun popPreviousVideoId(): String? {
        if (_playbackHistory.isNotEmpty()) {
            return _playbackHistory.removeAt(_playbackHistory.lastIndex)
        }
        return null
    }

    fun playPreviousInQueue() {
        playPreviousInternal()
    }

    fun playPreviousInternal() {
        val currentPos = mediaController?.currentPosition ?: 0L
        if (currentPos > 3000L) {
            seekTo(0L)
            mediaController?.play()
            return
        }

        val prevId = popPreviousVideoId()
        if (prevId != null) {
            val cached = streamBundleCache[prevId]
            if (cached != null) {
                playVideo(cached, audioOnly = _isAudioOnly.value, addToHistory = false)
                return
            }

            scope.launch(Dispatchers.IO) {
                val maxHeight = getEffectiveMaxHeight()
                setIsAutoQuality(maxHeight <= 0)
                repository.getStreamInfo(prevId, maxHeight = maxHeight).onSuccess { bundle ->
                    withContext(Dispatchers.Main) {
                        playVideo(bundle, audioOnly = _isAudioOnly.value, addToHistory = false)
                    }
                }
            }
            return
        }
        val videos = _queue.value
        val prevIndex = _currentIndex.value - 1
        if (prevIndex in videos.indices) {
            isTransitioningAutoplay = true
            acquireWakeLocks(3 * 60 * 1000L)
            _currentIndex.value = prevIndex
            val prevVideo = videos[prevIndex]

            val cached = streamBundleCache[prevVideo.id]
            if (cached != null) {
                playVideo(cached, audioOnly = _isAudioOnly.value, addToHistory = false)
                return
            }

            // Segera tetapkan StreamBundle preview seketika (0 ms) jika belum ada di cache
            _currentStreamBundle.value = StreamBundle(
                videoId = prevVideo.id,
                title = prevVideo.title,
                uploaderName = prevVideo.uploaderName,
                uploaderAvatarUrl = prevVideo.uploaderAvatarUrl,
                thumbnailUrl = prevVideo.thumbnailUrl,
                durationSeconds = prevVideo.durationSeconds,
                viewCount = prevVideo.viewCount,
                uploadDateText = prevVideo.uploadDateText,
                isLive = prevVideo.isLive,
                selectedVideoUrl = null,
                selectedAudioUrl = "",
                selectedHeight = 0,
                relatedVideos = emptyList()
            )
            _isMiniPlayerVisible.value = true

            // Segera pasang judul, artis, & cover di lock screen & status bar
            val pendingMetadata = MediaMetadata.Builder()
                .setTitle(prevVideo.title)
                .setArtist(prevVideo.uploaderName)
                .setDisplayTitle(prevVideo.title)
                .setSubtitle(prevVideo.uploaderName)
                .setArtworkUri(prevVideo.thumbnailUrl?.let { Uri.parse(it) })
                .build()
            mediaController?.setPlaylistMetadata(pendingMetadata)

            scope.launch(Dispatchers.IO) {
                val maxHeight = getEffectiveMaxHeight()
                setIsAutoQuality(maxHeight <= 0)
                repository.getStreamInfo(prevVideo.id, maxHeight = maxHeight).onSuccess { bundle ->
                    withContext(Dispatchers.Main) {
                        playVideo(bundle, audioOnly = _isAudioOnly.value, addToHistory = false)
                    }
                }
            }
        } else {
            seekTo(0L)
            mediaController?.play()
        }
    }

    private val inFlightExtractions = java.util.concurrent.ConcurrentHashMap<String, Deferred<Result<StreamBundle>>>()
    private var prepareVideoJob: Job? = null

    private val _playbackLoadError = MutableStateFlow<Pair<String, String>?>(null)
    val playbackLoadError: StateFlow<Pair<String, String>?> = _playbackLoadError.asStateFlow()

    fun clearPlaybackLoadError() {
        _playbackLoadError.value = null
    }

    fun StreamBundle.hasPlayableMedia(): Boolean =
        !selectedVideoUrl.isNullOrEmpty() || selectedAudioUrl.isNotEmpty() || !hlsUrl.isNullOrEmpty()

    fun preloadStream(videoId: String, preferredMaxHeight: Int? = null): Deferred<Result<StreamBundle>> {
        val targetMaxHeight = preferredMaxHeight ?: getEffectiveMaxHeight()
        val cached = streamBundleCache[videoId]
        if (cached != null) {
            if (targetMaxHeight <= 0 || cached.selectedHeight == targetMaxHeight) {
                return scope.async { Result.success(cached) }
            }
            val exactStream = cached.availableQualities.firstOrNull { it.height == targetMaxHeight && it.url.isNotEmpty() }
                ?: cached.availableQualities.filter { it.height in 144..targetMaxHeight && it.url.isNotEmpty() }.maxByOrNull { it.height }
            if (exactStream != null) {
                val audioUrlToUse = if (exactStream.isMuxed) "" else cached.selectedAudioUrl.ifEmpty { cached.fallbackAudioUrl.orEmpty() }
                val adjusted = cached.copy(
                    selectedVideoUrl = exactStream.url,
                    selectedAudioUrl = audioUrlToUse,
                    selectedHeight = exactStream.height,
                )
                streamBundleCache[videoId] = adjusted
                return scope.async { Result.success(adjusted) }
            }
        }
        return inFlightExtractions.computeIfAbsent(videoId) { id ->
            scope.async(Dispatchers.IO) {
                try {
                    val maxHeight = preferredMaxHeight ?: getEffectiveMaxHeightSuspend()
                    val resolvedId = if (id.length != 11 && (id.startsWith("RD") || id.startsWith("PL") || id.startsWith("VL"))) {
                        syncRepository.fetchPlaylistDetails(id).getOrNull()?.videos?.firstOrNull {
                            it.id.length == 11 && !it.id.startsWith("RD") && !it.title.startsWith("Mix -", ignoreCase = true) && !it.title.startsWith("Mix –", ignoreCase = true)
                        }?.id ?: id
                    } else {
                        id
                    }
                    val res = repository.getStreamInfo(resolvedId, maxHeight = maxHeight)
                    res.onSuccess { bundle ->
                        cacheStreamBundle(bundle)
                    }
                    res
                } finally {
                    inFlightExtractions.remove(id)
                }
            }
        }
    }

    fun prepareForNewVideo(
        targetVideoId: String,
        previewItem: id.katube.data.model.VideoItem? = null,
        addToHistory: Boolean = true,
    ) {
        val current = _currentStreamBundle.value
        val activePlayingId = current?.videoId ?: mediaController?.currentMediaItem?.mediaId
        val currentHasPlayableMedia = current != null && current.hasPlayableMedia()

        // Simpan previewItem ke pendingPreviewItem untuk WatchScreen & transisi instan
        val preview = previewItem ?: pendingPreviewItem?.takeIf { it.id == targetVideoId }
        if (preview != null) {
            pendingPreviewItem = preview
        }

        if (targetVideoId.isNotBlank() && targetVideoId == activePlayingId && currentHasPlayableMedia) {
            // Video yang sama BENAR-BENAR sedang aktif & siap putar -> JANGAN restart atau hapus antrean!
            _playbackLoadError.value = null
            _isMiniPlayerVisible.value = true
            if (mediaController?.isPlaying != true && mediaController?.playbackState != Player.STATE_BUFFERING) {
                mediaController?.play()
            }
            return
        }

        // Jika video target ini SUDAH sedang dalam proses persiapan/ekstraksi sekarang, jangan batalkan atau ganda-ekstrak!
        if (targetVideoId.isNotBlank() && current?.videoId == targetVideoId && prepareVideoJob?.isActive == true) {
            if (preview != null && current.title == "Memuat...") {
                _currentStreamBundle.value = current.copy(
                    title = preview.title,
                    uploaderName = preview.uploaderName,
                    uploaderAvatarUrl = preview.uploaderAvatarUrl,
                    thumbnailUrl = preview.thumbnailUrl,
                    durationSeconds = preview.durationSeconds,
                    viewCount = preview.viewCount,
                    uploadDateText = preview.uploadDateText,
                    isLive = preview.isLive,
                )
            }
            return
        }

        val qIdx = _queue.value.indexOfFirst { it.id == targetVideoId }
        val pIdx = _currentPlaylist.value?.videos?.indexOfFirst { it.id == targetVideoId } ?: -1
        if (qIdx < 0 && pIdx < 0) {
            // Video yang dipilih berada di luar antrean aktif:
            // Bersihkan antrean lama agar tidak membajak UI dan pemutaran berikutnya!
            clearPlaylistQueue()
        }

        _playbackLoadError.value = null
        prepareVideoJob?.cancel()
        cancelBufferingWatchdog()
        isPreparingNewVideo = true
        isTransitioningAutoplay = false

        // SEGERA hentikan pemutaran & download video sebelumnya pada ExoPlayer (tanpa clearMediaItems maupun pause)
        // agar bandwidth & hardware MediaCodec 100% bebas sementara notifikasi pemutaran & wake lock tetap aktif!
        mediaController?.let { ctrl ->
            try {
                ctrl.stop()
            } catch (_: Exception) {}
        }

        _isPlaying.value = false
        _currentPositionMs.value = 0L
        _bufferedPositionMs.value = 0L
        _durationMs.value = (preview?.durationSeconds ?: 0L) * 1000L
        _playbackState.value = Player.STATE_BUFFERING

        // Tetapkan preview StreamBundle sementara untuk MiniPlayer (tanpa URL stream agar dibedakan dari bundle aktif)
        _currentStreamBundle.value = StreamBundle(
            videoId = targetVideoId,
            title = preview?.title ?: "Memuat...",
            uploaderName = preview?.uploaderName ?: "",
            uploaderAvatarUrl = preview?.uploaderAvatarUrl,
            thumbnailUrl = preview?.thumbnailUrl,
            durationSeconds = preview?.durationSeconds ?: 0L,
            viewCount = preview?.viewCount ?: 0L,
            uploadDateText = preview?.uploadDateText,
            isLive = preview?.isLive ?: false,
            selectedVideoUrl = null,
            selectedAudioUrl = "",
            selectedHeight = 0,
            relatedVideos = emptyList()
        )
        _isMiniPlayerVisible.value = true
        startPlaybackService()

        // Satu koordinator tunggal (Single Source of Truth) untuk ekstraksi -> resume check -> playVideo
        if (targetVideoId.isNotBlank()) {
            prepareVideoJob = scope.launch {
                val effectiveMax = getEffectiveMaxHeightSuspend()
                setIsAutoQuality(effectiveMax <= 0)
                val res = preloadStream(targetVideoId, preferredMaxHeight = effectiveMax).await()
                if (!isActive || _currentStreamBundle.value?.videoId != targetVideoId) return@launch

                res.fold(
                    onSuccess = { bundle ->
                        if (!isActive || _currentStreamBundle.value?.videoId != targetVideoId) return@fold
                        val shouldResume = if (bundle.isLive) {
                            false
                        } else {
                            try { preferencesRepository.resumePlayback.first() } catch (_: Exception) { true }
                        }
                        val savedProgressMs = if (shouldResume) {
                            syncRepository.getSavedPlaybackPosition(bundle.videoId, bundle.durationSeconds)
                        } else 0L
                        val durSec = bundle.durationSeconds
                        val isCompleted = durSec > 10L && (
                            savedProgressMs >= (durSec - 10) * 1000L ||
                            savedProgressMs >= (durSec * 1000L * 0.90f).toLong()
                        )
                        val finalResumeMs = if (!bundle.isLive && savedProgressMs > 2500L && !isCompleted && (durSec <= 0L || savedProgressMs < (durSec - 5) * 1000L)) {
                            savedProgressMs
                        } else 0L

                        playVideo(
                            bundle = bundle,
                            audioOnly = _isAudioOnly.value,
                            addToHistory = addToHistory,
                            startPositionMs = finalResumeMs
                        )
                    },
                    onFailure = { error ->
                        isPreparingNewVideo = false
                        _playbackState.value = Player.STATE_IDLE
                        _playbackLoadError.value = targetVideoId to (error.message ?: "Gagal memuat video ini")
                    }
                )
            }
        }
    }

    fun playVideo(bundle: StreamBundle, audioOnly: Boolean = _isAudioOnly.value, addToHistory: Boolean = true, startPositionMs: Long = 0L) {
        // 1. Sesuaikan otomatis resolusi stream dengan preferensi pengguna di Pengaturan (non-blocking)
        val effectiveMaxHeight = getEffectiveMaxHeight()
        val targetBundle = if (bundle.isLive) {
            val resolvedLiveHeight = if (effectiveMaxHeight > 0) effectiveMaxHeight else 0
            if (bundle.selectedHeight != resolvedLiveHeight) {
                bundle.copy(selectedHeight = resolvedLiveHeight)
            } else {
                bundle
            }
        } else if (!bundle.dashManifestXml.isNullOrBlank()) {
            // Pada mode DASH, simpan manifest adaptif dan sinkronkan label height target awal
            if (effectiveMaxHeight > 0 && bundle.availableQualities.isNotEmpty()) {
                val exactStream = bundle.availableQualities.firstOrNull { it.height == effectiveMaxHeight && it.url.isNotEmpty() }
                    ?: bundle.availableQualities.filter { it.height in 144..effectiveMaxHeight && it.url.isNotEmpty() }.maxByOrNull { it.height }
                if (exactStream != null && exactStream.height != bundle.selectedHeight) {
                    bundle.copy(selectedHeight = exactStream.height)
                } else bundle
            } else bundle
        } else if (effectiveMaxHeight > 0 && bundle.availableQualities.isNotEmpty() && bundle.selectedHeight != effectiveMaxHeight) {
            val exactStream = bundle.availableQualities.firstOrNull { it.height == effectiveMaxHeight && it.url.isNotEmpty() }
                ?: bundle.availableQualities.filter { it.height in 144..effectiveMaxHeight && it.url.isNotEmpty() }.maxByOrNull { it.height }
            if (exactStream != null) {
                val audioUrlToUse = if (exactStream.isMuxed) "" else bundle.selectedAudioUrl.ifEmpty { bundle.fallbackAudioUrl.orEmpty() }
                bundle.copy(
                    selectedVideoUrl = exactStream.url,
                    selectedAudioUrl = audioUrlToUse,
                    selectedHeight = exactStream.height,
                )
            } else bundle
        } else bundle

        setIsAutoQuality(cachedDefaultQuality <= 0)

        // 2. Terapkan mode audioOnly sesuai argumen agar bisa beralih bolak-balik antara Audio Aktif <-> Video
        val effectiveAudioOnly = audioOnly

        cacheStreamBundle(targetBundle)
        startPlaybackService()
        acquireWakeLocks()
        val previousBundle = _currentStreamBundle.value
        if (previousBundle != null && previousBundle.videoId.isNotEmpty() && previousBundle.videoId != targetBundle.videoId) {
            // JANGAN batalkan dispatcher global saat transisi — ini membunuh OkHttp DataSource ExoPlayer aktif
            // yang menyebabkan glitch/sendat saat video berikutnya mulai diputar!
            // Batalkan hanya jika ada OkHttp request yang mengacu pada URL video LAMA (dilakukan oleh ExoPlayer secara internal)
            if (addToHistory) {
                recordHistory(previousBundle.videoId)
            }
        }

        // Catat video yang baru diputar ini ke riwayat (Room lokal & akun YouTube jika login)
        if (targetBundle.videoId.isNotEmpty()) {
            val playedVideo = id.katube.data.model.VideoItem(
                id = targetBundle.videoId,
                url = "https://www.youtube.com/watch?v=${targetBundle.videoId}",
                title = targetBundle.title,
                uploaderName = targetBundle.uploaderName,
                uploaderAvatarUrl = targetBundle.uploaderAvatarUrl,
                uploaderUrl = targetBundle.uploaderUrl,
                durationSeconds = targetBundle.durationSeconds,
                viewCount = targetBundle.viewCount,
                uploadDateText = targetBundle.uploadDateText,
                thumbnailUrl = targetBundle.thumbnailUrl,
                playbackPositionMs = startPositionMs,
                playbackPercent = if (targetBundle.durationSeconds > 0) (startPositionMs.toFloat() / (targetBundle.durationSeconds * 1000f)).coerceIn(0f, 1f) else 0f
            )
            syncRepository.recordLocalWatchHistory(playedVideo)
        }

        // Sinkronkan indeks antrean aktif jika video yang diputar ada di antrean
        val qIdx = _queue.value.indexOfFirst { it.id == targetBundle.videoId }
        if (qIdx >= 0) {
            _currentIndex.value = qIdx
        } else {
            val pIdx = _currentPlaylist.value?.videos?.indexOfFirst { it.id == targetBundle.videoId } ?: -1
            if (pIdx >= 0) {
                _currentIndex.value = pIdx
            } else if (!isTransitioningAutoplay) {
                // Pengguna secara eksplisit memutar video baru di luar antrean:
                // Bersihkan antrean lama agar tidak membajak UI dan pemutaran berikutnya!
                clearPlaylistQueue()
            }
        }

        val mergedRelated = if (targetBundle.relatedVideos.isEmpty() && previousBundle != null && previousBundle.videoId == targetBundle.videoId && previousBundle.relatedVideos.isNotEmpty()) {
            previousBundle.relatedVideos
        } else {
            targetBundle.relatedVideos
        }
        val finalBundle = if (mergedRelated.isNotEmpty() && targetBundle.relatedVideos.isEmpty()) {
            targetBundle.copy(relatedVideos = mergedRelated)
        } else {
            targetBundle
        }
        _currentStreamBundle.value = finalBundle
        _isAudioOnly.value = effectiveAudioOnly
        _isMiniPlayerVisible.value = true
        pendingSeekPositionMs = startPositionMs

        val detected = extractArtistKeyword(targetBundle.title, targetBundle.uploaderName)
        if (!detected.isNullOrBlank()) {
            activeArtistKeyword = detected
        }

        val controller = mediaController
        if (controller == null) {
            pendingPlayBundle = Triple(targetBundle, effectiveAudioOnly, startPositionMs)
            return
        }

        val subUrls = ArrayList<String>()
        val subLangs = ArrayList<String>()
        val subLabels = ArrayList<String>()
        val subFormats = ArrayList<String>()
        targetBundle.availableSubtitles.forEach { sub ->
            subUrls.add(sub.url)
            subLangs.add(sub.languageCode)
            subLabels.add(sub.displayLabel)
            subFormats.add(sub.format)
        }

        val effectiveAudioUrl = if (targetBundle.selectedAudioUrl.isNotEmpty()) targetBundle.selectedAudioUrl else targetBundle.fallbackAudioUrl
        val extras = Bundle().apply {
            putString("video_url", if (effectiveAudioOnly) null else targetBundle.selectedVideoUrl)
            putString("audio_url", effectiveAudioUrl?.ifEmpty { null })
            putBoolean("is_live", targetBundle.isLive)
            putString("hls_url", targetBundle.hlsUrl)
            putString("dash_mpd_xml", if (effectiveAudioOnly || targetBundle.isLive) null else targetBundle.dashManifestXml)
            putStringArrayList("sub_urls", subUrls)
            putStringArrayList("sub_langs", subLangs)
            putStringArrayList("sub_labels", subLabels)
            putStringArrayList("sub_formats", subFormats)
        }

        val thumbUrl = targetBundle.thumbnailUrl
        val metadata = MediaMetadata.Builder()
            .setTitle(targetBundle.title)
            .setArtist(targetBundle.uploaderName)
            .setDisplayTitle(targetBundle.title)
            .setSubtitle(targetBundle.uploaderName)
            .setArtworkUri(thumbUrl?.let { Uri.parse(it) })
            .setExtras(extras)
            .build()

        val subtitleConfigs = targetBundle.availableSubtitles.mapIndexed { idx, sub ->
            val mimeType = if (sub.format.contains("vtt", ignoreCase = true) && !sub.format.contains("ttml", ignoreCase = true)) {
                MimeTypes.TEXT_VTT
            } else {
                MimeTypes.APPLICATION_TTML
            }
            MediaItem.SubtitleConfiguration.Builder(Uri.parse(sub.url))
                .setId("sub_${idx}_${sub.languageCode}")
                .setMimeType(mimeType)
                .setLanguage(sub.languageCode)
                .setLabel(sub.displayLabel)
                .setRoleFlags(C.ROLE_FLAG_SUBTITLE)
                .build()
        }

        val mediaUri = if (targetBundle.isLive && !targetBundle.hlsUrl.isNullOrEmpty()) {
            targetBundle.hlsUrl
        } else if (effectiveAudioOnly) {
            effectiveAudioUrl
        } else {
            targetBundle.selectedVideoUrl ?: effectiveAudioUrl
        }
        val mediaItem = MediaItem.Builder()
            .setMediaId(targetBundle.videoId)
            .setUri(mediaUri)
            .setSubtitleConfigurations(subtitleConfigs)
            .setMediaMetadata(metadata)
            .build()

        // Pasang metadata & resolusi maksimal lagu/live stream ke ExoPlayer TrackSelector
        hasDecoderFormatForVideoId = null
        controller.setPlaylistMetadata(metadata)
        applyVideoResolutionCap(
            controller = controller,
            requestedMaxHeight = effectiveMaxHeight,
            isLive = targetBundle.isLive,
            isDash = !effectiveAudioOnly && !targetBundle.dashManifestXml.isNullOrBlank(),
        )
        _isAtLiveEdge.value = targetBundle.isLive
        controller.playWhenReady = true
        if (!targetBundle.isLive && startPositionMs > 0L) {
            controller.setMediaItem(mediaItem, startPositionMs)
        } else {
            controller.setMediaItem(mediaItem, /* resetPosition = */ true)
        }
        controller.prepare()
        controller.play()

        _currentPositionMs.value = if (targetBundle.isLive) 0L else startPositionMs
        _bufferedPositionMs.value = 0L
        startProgressTracking()

        // Terapkan kecepatan default dari preferensi
        scope.launch {
            try {
                val speed = preferencesRepository.defaultSpeed.first()
                if (speed > 0f) {
                    controller.setPlaybackSpeed(speed)
                    _playbackSpeed.value = speed
                }
            } catch (_: Exception) {}
        }

        // Sinkronisasi preferensi teks / subtitle pengguna
        scope.launch {
            val mode = try { preferencesRepository.subtitleMode.first() } catch (_: Exception) { "Otomatis" }
            val subs = targetBundle.availableSubtitles
            val pickForLang: (List<String>, Boolean) -> id.katube.data.model.SubtitleItem? = { prefixes, allowTranslated ->
                val matching = subs.filter { sub ->
                    val norm = normalizeLangForMatch(sub.languageCode)
                    val matchesPrefix = prefixes.any { p -> norm == p || norm.startsWith("$p-") }
                    val isTranslated = sub.languageName.contains("(terjemahan)", ignoreCase = true)
                    matchesPrefix && (allowTranslated || !isTranslated)
                }
                matching.firstOrNull { !it.isAutoGenerated && !it.languageName.contains("(terjemahan)", ignoreCase = true) }
                    ?: matching.firstOrNull { !it.languageName.contains("(terjemahan)", ignoreCase = true) }
                    ?: matching.firstOrNull()
            }

            when (mode) {
                "Nonaktif" -> {
                    setSubtitleLanguage("OFF")
                }
                "Bahasa Indonesia" -> {
                    val chosen = pickForLang(listOf("id", "in"), true)
                    if (chosen != null) {
                        setSubtitleLanguage(chosen.languageCode, chosen.displayLabel)
                    } else {
                        setSubtitleLanguage("OFF")
                    }
                }
                "English" -> {
                    val chosen = pickForLang(listOf("en"), true)
                    if (chosen != null) {
                        setSubtitleLanguage(chosen.languageCode, chosen.displayLabel)
                    } else {
                        setSubtitleLanguage("OFF")
                    }
                }
                "Bahasa Asli" -> {
                    val original = subs.firstOrNull { !it.isAutoGenerated && !it.languageName.contains("(terjemahan)", ignoreCase = true) }
                        ?: subs.firstOrNull { !it.languageName.contains("(terjemahan)", ignoreCase = true) }
                        ?: subs.firstOrNull()
                    if (original != null) {
                        setSubtitleLanguage(original.languageCode, original.displayLabel)
                    } else {
                        setSubtitleLanguage("OFF")
                    }
                }
                else -> {
                    // Otomatis / Selalu aktif: utamakan Bahasa Indonesia asli, lalu English asli, lalu terjemahan/trek pertama
                    val defaultChoice = pickForLang(listOf("id", "in"), false)
                        ?: pickForLang(listOf("en"), false)
                        ?: pickForLang(listOf("id", "in"), true)
                        ?: subs.firstOrNull()
                    if (defaultChoice != null) {
                        setSubtitleLanguage(defaultChoice.languageCode, defaultChoice.displayLabel)
                    } else {
                        setSubtitleLanguage("OFF")
                    }
                }
            }
        }
    }

    fun play() {
        startPlaybackService()
        acquireWakeLocks()
        val ctrl = mediaController
        if (ctrl != null) {
            if (ctrl.playbackState == Player.STATE_IDLE) {
                if (ctrl.currentMediaItem != null) {
                    ctrl.prepare()
                } else {
                    _currentStreamBundle.value?.takeIf { it.hasPlayableMedia() }?.let {
                        playVideo(it, audioOnly = _isAudioOnly.value, addToHistory = false, startPositionMs = _currentPositionMs.value)
                        return
                    }
                }
            }
            ctrl.play()
        } else {
            connectToService()
            _currentStreamBundle.value?.takeIf { it.hasPlayableMedia() }?.let {
                playVideo(it, audioOnly = _isAudioOnly.value, addToHistory = false, startPositionMs = _currentPositionMs.value)
            }
        }
    }

    fun pause() {
        mediaController?.pause()
    }

    fun pauseIfPlaying() {
        mediaController?.let {
            if (it.isPlaying) {
                it.pause()
            }
        }
    }

    fun togglePlayPause() {
        val controller = mediaController
        if (controller != null && controller.isPlaying) {
            controller.pause()
        } else {
            play()
        }
    }

    fun seekTo(positionMs: Long) {
        val controller = mediaController ?: return
        controller.seekTo(positionMs)
        _currentPositionMs.value = positionMs
    }

    fun seekForward(seconds: Int = 10) {
        val controller = mediaController ?: return
        val dur = controller.duration
        val target = controller.currentPosition + seconds * 1000L
        seekTo(if (dur > 0L) target.coerceAtMost(dur) else target)
    }

    fun seekBackward(seconds: Int = 10) {
        val controller = mediaController ?: return
        seekTo((controller.currentPosition - seconds * 1000L).coerceAtLeast(0))
    }

    fun seekForward10() = seekForward(10)

    fun seekBackward10() = seekBackward(10)

    fun setPlaybackSpeed(speed: Float) {
        val controller = mediaController ?: return
        controller.setPlaybackSpeed(speed)
        _playbackSpeed.value = speed
    }

    fun setAudioOnly(audioOnly: Boolean) {
        if (_isAudioOnly.value == audioOnly) return
        val current = _currentStreamBundle.value ?: run {
            _isAudioOnly.value = audioOnly
            return
        }
        _isAudioOnly.value = audioOnly
        // Untuk Live Stream HLS, nonaktifkan/aktifkan track video langsung via TrackSelectionParameters di PlaybackService
        // agar pergantian ke Audio-Only & kembali ke Video berlangsung instan 0 ms tanpa memuat ulang manifest live.
        if (current.isLive) {
            return
        }
        val savedPosition = (mediaController?.currentPosition ?: _currentPositionMs.value).coerceAtLeast(0L)
        if (!audioOnly && current.selectedVideoUrl.isNullOrEmpty() && current.videoId.isNotEmpty()) {
            scope.launch {
                val maxHeight = getEffectiveMaxHeight()
                repository.getStreamInfo(current.videoId, maxHeight = maxHeight).onSuccess { freshBundle ->
                    playVideo(freshBundle, audioOnly = false, addToHistory = false, startPositionMs = savedPosition)
                }
            }
            return
        }
        playVideo(current, audioOnly = audioOnly, addToHistory = false, startPositionMs = savedPosition)
    }

    fun setIsAutoQuality(isAuto: Boolean) {
        _isAutoQuality.value = isAuto
    }

    fun selectQuality(quality: VideoQuality) {
        applyQualitySwitch(targetHeight = quality.height.coerceAtLeast(0), persistPreference = true)
    }

    fun showMiniPlayer() {
        _isMiniPlayerVisible.value = true
    }

    fun dismissMiniPlayer() {
        prepareVideoJob?.cancel()
        isPreparingNewVideo = false
        isTransitioningAutoplay = false
        _isMiniPlayerVisible.value = false
        _currentStreamBundle.value = null
        _isAudioOnly.value = false
        scope.launch {
            try {
                if (_currentStreamBundle.value == null) {
                    _isAudioOnly.value = preferencesRepository.defaultAudioOnly.first()
                }
            } catch (_: Exception) {}
        }
        mediaController?.stop()
        mediaController?.clearMediaItems()
    }

    private fun startProgressTracking() {
        stopProgressTracking()
        progressTrackingJob = scope.launch {
            var lastReportedSec = 0L
            while (isActive) {
                mediaController?.let { player ->
                    val pos = player.currentPosition.coerceAtLeast(0L)
                    val dur = player.duration.coerceAtLeast(0L)
                    val buf = player.bufferedPosition.coerceAtLeast(0L)
                    _currentPositionMs.value = pos
                    _durationMs.value = dur
                    val effectiveBuf = if (buf > 0L) buf else _bufferedPositionMs.value.coerceAtLeast(pos)
                    _bufferedPositionMs.value = effectiveBuf
                    if (_isPlaying.value != player.isPlaying) {
                        _isPlaying.value = player.isPlaying
                    }
                    if (_playbackState.value != player.playbackState) {
                        _playbackState.value = player.playbackState
                    }

                    val isLive = player.isCurrentMediaItemLive || _currentStreamBundle.value?.isLive == true
                    val atLiveNow = if (isLive) (dur <= 0L || (dur - pos) <= 18_000L) else true
                    if (_isAtLiveEdge.value != atLiveNow) {
                        _isAtLiveEdge.value = atLiveNow
                    }

                    // Prefetch video berikutnya secara proaktif di background thread HANYA saat video saat ini mendekati akhir (35 detik terakhir)
                    // dan buffer video aktif sudah tebal (> 12 detik), MUTLAK TIDAK BOLEH di detik-detik awal video (0:00 - 0:30)
                    // agar seluruh bandwidth & CPU dialokasikan 100% untuk pemutaran video aktif tanpa tersendat di 0:02!
                    val isNearEndForPrefetch = !isLive && dur > 20_000L && (dur - pos <= 35_000L) && (effectiveBuf - pos >= 12_000L)
                    if (isNearEndForPrefetch && !isPrefetchingNext && _playbackState.value == Player.STATE_READY && _isPlaying.value) {
                        isPrefetchingNext = true
                        scope.launch(Dispatchers.IO) {
                            try {
                                val nextVidCandidate = _queue.value.getOrNull(_currentIndex.value + 1) ?: pickBestNextAutoplayCandidate()
                                if (nextVidCandidate != null && !streamBundleCache.containsKey(nextVidCandidate.id)) {
                                    prefetchNextStreamIfNeeded()
                                    extendMixQueueIfNeeded()
                                }
                            } finally {
                                delay(8000)
                                isPrefetchingNext = false
                            }
                        }
                    }

                    // Jika video sudah mencapai durasi akhir namun tidak otomatis berpindah (Hanya untuk VOD biasa, BUKAN Live Stream!)
                    if (!isLive && dur > 5_000L && pos >= dur && !isTransitioningAutoplay) {
                        handlePlaybackEnded()
                    }

                    val currentVideoId = _currentStreamBundle.value?.videoId.orEmpty()
                    if (currentVideoId.isNotEmpty()) {
                        val posSec = pos / 1000L
                        if ((posSec in 5L..7L && lastReportedSec < 5L) || (posSec > 0L && posSec - lastReportedSec >= 15L)) {
                            lastReportedSec = posSec
                            onPlaybackProgress?.invoke(currentVideoId, pos, dur, false)
                        }
                    }
                }
                val delayMs = if (_isAppInForeground.value) 500L else 1000L
                delay(delayMs)
            }
        }
    }

    fun toggleRepeatMode() {
        _repeatMode.value = when (_repeatMode.value) {
            RepeatMode.OFF -> RepeatMode.ALL
            RepeatMode.ALL -> RepeatMode.ONE
            RepeatMode.ONE -> RepeatMode.OFF
        }
    }

    fun setSleepTimer(minutes: Int) {
        sleepTimerJob?.cancel()
        if (minutes <= 0) {
            _sleepTimerMinutes.value = null
            return
        }
        _sleepTimerMinutes.value = minutes
        sleepTimerJob = scope.launch {
            var remaining = minutes
            while (remaining > 0) {
                delay(60_000)
                remaining--
                _sleepTimerMinutes.value = if (remaining > 0) remaining else null
            }
            mediaController?.pause()
            _sleepTimerMinutes.value = null
        }
    }

    fun cancelSleepTimer() {
        sleepTimerJob?.cancel()
        _sleepTimerMinutes.value = null
    }

    private fun stopProgressTracking() {
        progressTrackingJob?.cancel()
        progressTrackingJob = null
    }
}

enum class RepeatMode {
    OFF, ONE, ALL
}

