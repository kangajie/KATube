@file:kotlin.OptIn(
    androidx.compose.foundation.ExperimentalFoundationApi::class,
    androidx.compose.material3.ExperimentalMaterial3Api::class
)
package id.katube.ui.shorts

import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Comment
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.draw.scale
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.HighQuality
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.ThumbDown
import androidx.compose.material.icons.filled.ThumbUp
import androidx.compose.material.icons.outlined.ThumbDown
import androidx.compose.material.icons.outlined.ThumbUp
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import id.katube.core.util.safeStartActivity
import id.katube.ui.components.KATubePullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.dash.manifest.DashManifestParser
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import id.katube.MainViewModel
import id.katube.R
import id.katube.core.util.CommentUtils
import id.katube.core.util.TimeAgoUtils
import id.katube.data.model.CommentItem
import id.katube.data.model.StreamBundle
import id.katube.data.model.VideoItem
import id.katube.data.model.VideoQuality
import id.katube.player.YoutubeChunkedDataSource
import id.katube.ui.components.ErrorView
import id.katube.ui.navigation.Screen
import id.katube.ui.theme.Gold

@UnstableApi
@Composable
fun ShortsScreen(
    onVideoClick: (String) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: ShortsViewModel = hiltViewModel(),
    mainViewModel: MainViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val uiState by viewModel.uiState.collectAsState()
    val isLoadingMore by viewModel.isLoadingMore.collectAsState()

    val likedShorts by viewModel.likedShorts.collectAsState()
    val unlikedShorts by viewModel.unlikedShorts.collectAsState()
    val dislikedShorts by viewModel.dislikedShorts.collectAsState()
    val unDislikedShorts by viewModel.unDislikedShorts.collectAsState()
    val subscribedSet by viewModel.subscribedSet.collectAsState()
    val unsubscribedSet by viewModel.unsubscribedSet.collectAsState()
    val shortsComments by viewModel.shortsComments.collectAsState()
    val shortsCommentSortModes by viewModel.shortsCommentSortModes.collectAsState()
    val isLoadingComments by viewModel.isLoadingComments.collectAsState()
    val isLoadingMoreComments by viewModel.isLoadingMoreComments.collectAsState()
    val hasMoreComments by viewModel.hasMoreComments.collectAsState()
    val likedCommentIds by viewModel.likedCommentIds.collectAsState()
    val dislikedCommentIds by viewModel.dislikedCommentIds.collectAsState()
    val userAccount by viewModel.account.collectAsState()
    var activeCommentsVideoId by remember { mutableStateOf<String?>(null) }

    // Setup ExoPlayer khusus Shorts: DASH ABR adaptif, bandwidth meter responsif, buffer stabil & hardware decoder fallback
    val exoPlayer = remember(context) {
        val isLegacy = android.os.Build.VERSION.SDK_INT <= android.os.Build.VERSION_CODES.P
        val loadControl = DefaultLoadControl.Builder()
            .setAllocator(DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE))
            .setBufferDurationsMs(
                /* minBufferMs = */ if (isLegacy) 12_000 else 18_000,
                /* maxBufferMs = */ if (isLegacy) 25_000 else 36_000,
                /* bufferForPlaybackMs = */ 750,
                /* bufferForPlaybackAfterRebufferMs = */ 2_500
            )
            .setBackBuffer(2_000, false)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        val trackedBps = id.katube.core.util.AdaptiveBandwidthTracker
            .getEstimatedBitrateBps()
            .takeIf { it > 0L }
            ?.coerceIn(180_000L, 16_000_000L)
        val bwBuilder = DefaultBandwidthMeter.Builder(context)
            .setSlidingWindowMaxWeight(800)
            .setResetOnNetworkTypeChange(true)
        if (trackedBps != null) {
            bwBuilder.setInitialBitrateEstimate(trackedBps)
        }
        val bandwidthMeter = bwBuilder.build()

        val adaptiveTrackFactory = AdaptiveTrackSelection.Factory(
            /* minDurationForQualityIncreaseMs = */ 4_000,
            /* maxDurationForQualityDecreaseMs = */ 12_000,
            /* minDurationToRetainAfterDiscardMs = */ 10_000,
            /* bandwidthFraction = */ 0.70f,
        )
        val trackSelector = DefaultTrackSelector(context, adaptiveTrackFactory).apply {
            setParameters(
                buildUponParameters()
                    .setAllowVideoMixedMimeTypeAdaptiveness(true)
                    .setAllowVideoMixedDecoderSupportAdaptiveness(true)
                    .setAllowAudioMixedMimeTypeAdaptiveness(true)
            )
        }

        val renderersFactory = DefaultRenderersFactory(context)
            .setEnableDecoderFallback(true)
            .setAllowedVideoJoiningTimeMs(5_000L)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)

        ExoPlayer.Builder(context)
            .setRenderersFactory(renderersFactory)
            .setTrackSelector(trackSelector)
            .setBandwidthMeter(bandwidthMeter)
            .setLoadControl(loadControl)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                /* handleAudioFocus = */ true
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build().apply {
                repeatMode = Player.REPEAT_MODE_ONE
                playWhenReady = true
            }
    }

    val chunkedFactory = remember(context, viewModel.streamingClient) {
        YoutubeChunkedDataSource.Factory(context, viewModel.streamingClient)
    }
    val dataSourceFactory = remember(context, chunkedFactory) {
        DefaultDataSource.Factory(context, chunkedFactory)
    }
    val extractorsFactory = remember {
        DefaultExtractorsFactory()
            .setMp4ExtractorFlags(Mp4Extractor.FLAG_WORKAROUND_IGNORE_EDIT_LISTS)
            .setConstantBitrateSeekingEnabled(true)
    }
    val loadErrorPolicy = remember {
        object : DefaultLoadErrorHandlingPolicy(5) {
            override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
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
    }
    val progressiveFactory = remember(dataSourceFactory, extractorsFactory, loadErrorPolicy) {
        ProgressiveMediaSource.Factory(dataSourceFactory, extractorsFactory as ExtractorsFactory)
            .setLoadErrorHandlingPolicy(loadErrorPolicy)
    }
    val dashFactory = remember(dataSourceFactory, loadErrorPolicy) {
        DashMediaSource.Factory(dataSourceFactory)
            .setLoadErrorHandlingPolicy(loadErrorPolicy)
    }
    val hlsFactory = remember(dataSourceFactory) {
        HlsMediaSource.Factory(dataSourceFactory)
            .setAllowChunklessPreparation(true)
    }

    var isCurrentShortPlaying by remember { mutableStateOf(false) }
    var isCurrentShortBuffering by remember { mutableStateOf(true) }
    var hasRenderedFirstFrame by remember { mutableStateOf(false) }
    var retryShortTrigger by remember { mutableIntStateOf(0) }
    var scrollResetTrigger by remember { mutableIntStateOf(0) }

    val preferredQualitySetting by viewModel.preferredQuality.collectAsState()
    val cellularMaxQuality by viewModel.cellularMaxQuality.collectAsState()
    var currentStreamBundle by remember { mutableStateOf<StreamBundle?>(null) }
    var isAutoQuality by remember(preferredQualitySetting) { mutableStateOf(preferredQualitySetting <= 0) }
    var selectedQualityHeight by remember(preferredQualitySetting) { mutableIntStateOf(preferredQualitySetting) }
    var activeQualityHeight by remember { mutableIntStateOf(0) }
    var hasDecoderFormatForShortId by remember { mutableStateOf<String?>(null) }
    var showQualityMenu by remember { mutableStateOf(false) }

    val resolveShortTrackHeight: (androidx.media3.common.Format, StreamBundle?) -> Int = { format, bundle ->
        val avail = bundle?.availableQualities?.mapNotNull { it.height.takeIf { h -> h >= 144 } }.orEmpty()
        id.katube.data.extractor.StreamSelector.resolveDashTrackNominalHeight(
            trackId = format.id,
            width = format.width,
            height = format.height,
            availableHeights = avail,
        )
    }

    val applyShortDashSelection: (Tracks, Boolean, Int, StreamBundle?) -> Int? = { tracks, isAuto, targetHeight, bundle ->
        val videoGroup = tracks.groups.firstOrNull { it.type == C.TRACK_TYPE_VIDEO && it.length > 0 }
        if (videoGroup == null) {
            null
        } else {
            val builder = exoPlayer.trackSelectionParameters
                .buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                .clearVideoSizeConstraints()

            if (isAuto) {
                if (targetHeight > 0) {
                    val allowed = (0 until videoGroup.length).filter { idx ->
                        resolveShortTrackHeight(videoGroup.getTrackFormat(idx), bundle) in 144..targetHeight
                    }
                    if (allowed.isNotEmpty()) {
                        builder.addOverride(TrackSelectionOverride(videoGroup.mediaTrackGroup, allowed))
                    }
                }
                exoPlayer.trackSelectionParameters = builder.build()
                val flags = (0 until videoGroup.length).map { videoGroup.isTrackSelected(it) }
                val singleIdx = id.katube.data.extractor.StreamSelector.detectSingleSelectedTrackIndex(flags)
                singleIdx?.let { resolveShortTrackHeight(videoGroup.getTrackFormat(it), bundle) }
            } else {
                val candidates = (0 until videoGroup.length).map { idx ->
                    idx to resolveShortTrackHeight(videoGroup.getTrackFormat(idx), bundle)
                }.filter { it.second >= 144 }
                val bestMatch = candidates.firstOrNull { it.second == targetHeight }
                    ?: candidates.filter { it.second <= targetHeight }.maxByOrNull { it.second }
                    ?: candidates.minByOrNull { it.second }
                if (bestMatch != null) {
                    val fmt = videoGroup.getTrackFormat(bestMatch.first)
                    if (fmt.width > 0 && fmt.height > 0) {
                        builder.setMaxVideoSize(fmt.width, fmt.height)
                    }
                    builder.addOverride(TrackSelectionOverride(videoGroup.mediaTrackGroup, bestMatch.first))
                    exoPlayer.trackSelectionParameters = builder.build()
                    bestMatch.second
                } else {
                    null
                }
            }
        }
    }

    val buildShortMediaSource: (StreamBundle, String?, String?) -> MediaSource = { bundle, videoUrl, audioUrl ->
        if (bundle.isLive && !bundle.hlsUrl.isNullOrEmpty()) {
            val liveConfig = MediaItem.LiveConfiguration.Builder()
                .setTargetOffsetMs(10_000L)
                .setMinOffsetMs(3_000L)
                .setMaxOffsetMs(60_000L)
                .setMinPlaybackSpeed(0.96f)
                .setMaxPlaybackSpeed(1.04f)
                .build()
            hlsFactory.createMediaSource(
                MediaItem.Builder()
                    .setUri(bundle.hlsUrl)
                    .setLiveConfiguration(liveConfig)
                    .build()
            )
        } else if (!bundle.dashManifestXml.isNullOrBlank()) {
            val dashSource = try {
                val manifestUri = android.net.Uri.parse("https://www.youtube.com/shorts/${bundle.videoId}")
                val manifest = DashManifestParser().parse(
                    manifestUri,
                    java.io.ByteArrayInputStream(bundle.dashManifestXml.toByteArray(Charsets.UTF_8))
                )
                dashFactory.createMediaSource(
                    manifest,
                    MediaItem.Builder()
                        .setMediaId(bundle.videoId)
                        .setUri(manifestUri)
                        .build()
                )
            } catch (_: Exception) {
                null
            }
            dashSource ?: if (!videoUrl.isNullOrEmpty() && !audioUrl.isNullOrEmpty()) {
                val videoSource = progressiveFactory.createMediaSource(MediaItem.fromUri(videoUrl))
                val audioSource = progressiveFactory.createMediaSource(MediaItem.fromUri(audioUrl))
                MergingMediaSource(true, true, videoSource, audioSource)
            } else {
                progressiveFactory.createMediaSource(MediaItem.fromUri(videoUrl?.ifEmpty { null } ?: audioUrl.orEmpty()))
            }
        } else if (!videoUrl.isNullOrEmpty() && !audioUrl.isNullOrEmpty()) {
            val videoSource = progressiveFactory.createMediaSource(MediaItem.fromUri(videoUrl))
            val audioSource = progressiveFactory.createMediaSource(MediaItem.fromUri(audioUrl))
            MergingMediaSource(/* adjustPeriodTimeOffsets = */ true, /* clipDurations = */ true, videoSource, audioSource)
        } else {
            val targetUri = videoUrl?.ifEmpty { null } ?: audioUrl.orEmpty()
            progressiveFactory.createMediaSource(MediaItem.fromUri(targetUri))
        }
    }

    val playBundleAtQuality: (StreamBundle, Int, Long) -> Unit = { bundle, requestedHeight, startPosMs ->
        hasDecoderFormatForShortId = null
        if (bundle.isLive && !bundle.hlsUrl.isNullOrEmpty()) {
            val trackBuilder = exoPlayer.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_VIDEO)
            if (requestedHeight > 0) {
                trackBuilder.setMaxVideoSize(Int.MAX_VALUE, requestedHeight)
            } else {
                trackBuilder.clearVideoSizeConstraints()
            }
            exoPlayer.trackSelectionParameters = trackBuilder.build()
            activeQualityHeight = requestedHeight.coerceAtLeast(0)
            val liveSource = buildShortMediaSource(bundle, null, "")
            exoPlayer.playWhenReady = true
            exoPlayer.setMediaSource(liveSource)
            exoPlayer.prepare()
            exoPlayer.play()
        } else if (!bundle.dashManifestXml.isNullOrBlank()) {
            val effectiveCap = if (requestedHeight > 0) {
                requestedHeight
            } else if (cellularMaxQuality > 0 && id.katube.core.util.NetworkUtils.isCellular(context)) {
                cellularMaxQuality
            } else {
                0
            }
            val trackBuilder = exoPlayer.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_VIDEO)
            if (effectiveCap > 0) {
                trackBuilder.setMaxVideoSize(effectiveCap * 2, effectiveCap * 2)
            } else {
                trackBuilder.clearVideoSizeConstraints()
            }
            exoPlayer.trackSelectionParameters = trackBuilder.build()
            if (requestedHeight > 0) {
                activeQualityHeight = requestedHeight
            } else {
                activeQualityHeight = bundle.selectedHeight.coerceAtLeast(0)
            }
            val chosen = id.katube.data.extractor.StreamSelector.resolveStreamForQuality(
                bundle = bundle,
                requestedHeight = requestedHeight,
                context = context,
                cellularMaxQuality = cellularMaxQuality,
            )
            val fallbackVideoUrl = chosen?.url?.ifEmpty { null } ?: bundle.selectedVideoUrl
            val fallbackAudioUrl = if (chosen != null) {
                if (chosen.isMuxed) "" else bundle.selectedAudioUrl.ifEmpty { bundle.fallbackAudioUrl.orEmpty() }
            } else {
                bundle.selectedAudioUrl
            }
            val dashSource = buildShortMediaSource(bundle, fallbackVideoUrl, fallbackAudioUrl)
            exoPlayer.playWhenReady = true
            exoPlayer.setMediaSource(dashSource)
            if (startPosMs > 0L) exoPlayer.seekTo(startPosMs)
            exoPlayer.prepare()
            exoPlayer.play()
        } else {
            exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                .buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                .clearVideoSizeConstraints()
                .build()
            val chosen = id.katube.data.extractor.StreamSelector.resolveStreamForQuality(
                bundle = bundle,
                requestedHeight = requestedHeight,
                context = context,
                cellularMaxQuality = cellularMaxQuality,
            )
            val newVideoUrl = chosen?.url?.ifEmpty { null } ?: bundle.selectedVideoUrl
            activeQualityHeight = chosen?.height ?: bundle.selectedHeight
            val audioUrl = if (chosen != null) {
                if (chosen.isMuxed) "" else bundle.selectedAudioUrl.ifEmpty { bundle.fallbackAudioUrl.orEmpty() }
            } else {
                bundle.selectedAudioUrl
            }
            val newMediaSource = buildShortMediaSource(bundle, newVideoUrl, audioUrl)
            exoPlayer.playWhenReady = true
            exoPlayer.setMediaSource(newMediaSource)
            if (startPosMs > 0L) exoPlayer.seekTo(startPosMs)
            exoPlayer.prepare()
            exoPlayer.play()
        }
    }

    val changeShortQuality: (VideoQuality) -> Unit = { quality ->
        val bundle = currentStreamBundle
        if (bundle != null) {
            val savedPos = exoPlayer.currentPosition.coerceAtLeast(0L)
            val isAutoSelection = quality.height <= 0
            val targetHeight = if (isAutoSelection) 0 else quality.height
            isAutoQuality = isAutoSelection
            selectedQualityHeight = targetHeight
            if (isAutoSelection) {
                hasDecoderFormatForShortId = null
            }
            viewModel.setPreferredQuality(targetHeight)

            val tracks = exoPlayer.currentTracks
            val totalDashTracks = if (!bundle.isLive && !bundle.dashManifestXml.isNullOrBlank()) {
                tracks.groups.sumOf { if (it.type == C.TRACK_TYPE_VIDEO) it.length else 0 }
            } else 0

            val heightsInDash = if (totalDashTracks > 1) {
                tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
                    .flatMap { g -> (0 until g.length).map { resolveShortTrackHeight(g.getTrackFormat(it), bundle) } }
                    .filter { it >= 144 }.toSet()
            } else emptySet()

            if (totalDashTracks > 1 && (isAutoSelection || heightsInDash.contains(targetHeight) ||
                    bundle.availableQualities.none { it.height == targetHeight && it.url.isNotEmpty() })
            ) {
                val effectiveCap = if (isAutoSelection) {
                    if (cellularMaxQuality > 0 && id.katube.core.util.NetworkUtils.isCellular(context)) cellularMaxQuality else 0
                } else {
                    targetHeight
                }
                val resolved = applyShortDashSelection(tracks, isAutoSelection, effectiveCap, bundle)
                if (resolved != null && resolved >= 144) {
                    activeQualityHeight = resolved
                }
                val msg = if (isAutoSelection) {
                    if (activeQualityHeight > 0) "Kualitas disetel ke Otomatis (${activeQualityHeight}p)" else "Kualitas disetel ke Otomatis"
                } else {
                    "Kualitas disetel ke ${activeQualityHeight.takeIf { it > 0 } ?: targetHeight}p"
                }
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            } else if (!isAutoSelection && !bundle.isLive && quality.url.isEmpty() &&
                bundle.availableQualities.none { it.height == quality.height && it.url.isNotEmpty() }
            ) {
                viewModel.invalidateCachedBundle(bundle.videoId)
                retryShortTrigger++
                Toast.makeText(context, "Memuat ulang kualitas ${quality.height}p...", Toast.LENGTH_SHORT).show()
            } else {
                playBundleAtQuality(bundle, targetHeight, savedPos)
                val msg = if (isAutoSelection) {
                    if (activeQualityHeight > 0) "Kualitas disetel ke Otomatis (${activeQualityHeight}p)" else "Kualitas disetel ke Otomatis"
                } else {
                    "Kualitas disetel ke ${activeQualityHeight.takeIf { it > 0 } ?: targetHeight}p"
                }
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    // Pantau status pemutar Shorts, ABR format perubahan kualitas nyata, transisi jaringan & recovery otomatis
    DisposableEffect(exoPlayer) {
        if (mainViewModel.playerController.isPlaying.value ||
            mainViewModel.playerController.playbackState.value == Player.STATE_BUFFERING
        ) {
            mainViewModel.playerController.pause()
        }

        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                isCurrentShortPlaying = isPlaying
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                isCurrentShortBuffering = (playbackState == Player.STATE_BUFFERING)
            }
            override fun onRenderedFirstFrame() {
                hasRenderedFirstFrame = true
                isCurrentShortBuffering = false
            }
            override fun onTracksChanged(tracks: Tracks) {
                val bundle = currentStreamBundle ?: return
                if (bundle.isLive || bundle.dashManifestXml.isNullOrBlank()) return
                val videoGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO && it.length > 0 }
                val totalTracks = videoGroups.sumOf { it.length }
                if (totalTracks <= 1) return
                val primaryGroup = videoGroups.first()
                val selectedIndices = (0 until primaryGroup.length).filter { primaryGroup.isTrackSelected(it) }
                val singleIdx = id.katube.data.extractor.StreamSelector.detectSingleSelectedTrackIndex(
                    (0 until primaryGroup.length).map { primaryGroup.isTrackSelected(it) }
                )

                val effectiveCap = if (isAutoQuality) {
                    if (cellularMaxQuality > 0 && id.katube.core.util.NetworkUtils.isCellular(context)) cellularMaxQuality else 0
                } else {
                    selectedQualityHeight
                }

                if (!isAutoQuality && effectiveCap > 0) {
                    val heights = (0 until primaryGroup.length).map { resolveShortTrackHeight(primaryGroup.getTrackFormat(it), bundle) }
                    val expected = heights.firstOrNull { it == effectiveCap }
                        ?: heights.filter { it in 144..effectiveCap }.maxOrNull()
                        ?: heights.minOrNull()
                    val singleH = singleIdx?.let { resolveShortTrackHeight(primaryGroup.getTrackFormat(it), bundle) }
                    val hasOverride = exoPlayer.trackSelectionParameters.overrides.containsKey(primaryGroup.mediaTrackGroup)
                    if (!hasOverride || expected == null || singleH != expected) {
                        val applied = applyShortDashSelection(tracks, false, effectiveCap, bundle)
                        if (applied != null && applied >= 144) activeQualityHeight = applied
                        return
                    }
                } else if (isAutoQuality && effectiveCap > 0) {
                    val exceeds = selectedIndices.any { idx ->
                        resolveShortTrackHeight(primaryGroup.getTrackFormat(idx), bundle) > effectiveCap
                    }
                    if (exceeds) {
                        applyShortDashSelection(tracks, true, effectiveCap, bundle)
                        return
                    }
                }

                if (singleIdx != null) {
                    val h = resolveShortTrackHeight(primaryGroup.getTrackFormat(singleIdx), bundle)
                    if (h >= 144) activeQualityHeight = h
                }
            }
            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                if (videoSize.width <= 0 || videoSize.height <= 0) return
                val bundle = currentStreamBundle ?: return
                if (isAutoQuality || bundle.isLive || activeQualityHeight <= 0) {
                    val avail = bundle.availableQualities.mapNotNull { it.height.takeIf { h -> h >= 144 } }
                    val realHeight = id.katube.data.extractor.StreamSelector.snapToStandardYouTubeHeight(
                        width = videoSize.width,
                        height = videoSize.height,
                        availableHeights = avail,
                    )
                    if (realHeight >= 144) {
                        activeQualityHeight = realHeight
                    }
                }
            }
            override fun onPlayerError(error: PlaybackException) {
                val bundle = currentStreamBundle
                val isContainerErr = error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ||
                    error.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED ||
                    error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED
                if (bundle != null && !bundle.dashManifestXml.isNullOrBlank() && isContainerErr) {
                    val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
                    val fallbackBundle = bundle.copy(dashManifestXml = null)
                    currentStreamBundle = fallbackBundle
                    playBundleAtQuality(fallbackBundle, if (isAutoQuality) 0 else selectedQualityHeight, pos)
                    return
                }
                bundle?.videoId?.let { vid ->
                    viewModel.invalidateCachedBundle(vid)
                }
                isCurrentShortBuffering = true
                retryShortTrigger++
            }
        }

        val analyticsListener = object : AnalyticsListener {
            override fun onDownstreamFormatChanged(
                eventTime: AnalyticsListener.EventTime,
                mediaLoadData: MediaLoadData,
            ) {
                if (mediaLoadData.trackType == C.TRACK_TYPE_VIDEO) {
                    val fmt = mediaLoadData.trackFormat ?: return
                    val bundle = currentStreamBundle ?: return
                    if (hasDecoderFormatForShortId == bundle.videoId) return
                    val h = resolveShortTrackHeight(fmt, bundle)
                    if (h >= 144 && (isAutoQuality || activeQualityHeight <= 0)) {
                        activeQualityHeight = h
                    }
                }
            }

            override fun onVideoInputFormatChanged(
                eventTime: AnalyticsListener.EventTime,
                format: androidx.media3.common.Format,
                decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?,
            ) {
                val bundle = currentStreamBundle ?: return
                hasDecoderFormatForShortId = bundle.videoId
                val h = resolveShortTrackHeight(format, bundle)
                if (h >= 144 && (isAutoQuality || activeQualityHeight <= 0)) {
                    activeQualityHeight = h
                }
            }
        }

        val cm = context.applicationContext.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
        var lastNetRecoveryMs = 0L
        val netCallback = object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) {
                val now = System.currentTimeMillis()
                if (now - lastNetRecoveryMs < 500L) return
                lastNetRecoveryMs = now
                id.katube.core.util.AdaptiveBandwidthTracker.reset()
                mainHandler.post {
                    try {
                        viewModel.invalidateAllStreamCaches()
                        if ((exoPlayer.playbackState == Player.STATE_IDLE || exoPlayer.playerError != null) && exoPlayer.playWhenReady) {
                            exoPlayer.prepare()
                            exoPlayer.play()
                        }
                    } catch (_: Throwable) {}
                }
            }
        }
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
                cm?.registerDefaultNetworkCallback(netCallback)
            }
        } catch (_: Throwable) {}

        exoPlayer.addListener(listener)
        exoPlayer.addAnalyticsListener(analyticsListener)
        onDispose {
            try { cm?.unregisterNetworkCallback(netCallback) } catch (_: Throwable) {}
            exoPlayer.removeAnalyticsListener(analyticsListener)
            exoPlayer.removeListener(listener)
            exoPlayer.stop()
            exoPlayer.release()
        }
    }

    // Pull-to-refresh setup (Material3 1.3 PullToRefreshBox)
    var isRefreshing by remember { mutableStateOf(false) }
    LaunchedEffect(isRefreshing) {
        if (isRefreshing) {
            try {
                viewModel.refreshSuspend()
                scrollResetTrigger++
            } finally {
                isRefreshing = false
            }
        }
    }

    KATubePullToRefreshBox(
        isRefreshing = isRefreshing,
        onRefresh = { isRefreshing = true },
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        when (val state = uiState) {
            is ShortsUiState.Loading -> {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(color = Gold)
                }
            }

            is ShortsUiState.Error -> {
                ErrorView(
                    message = state.message,
                    onRetry = { viewModel.refresh() }
                )
            }

            is ShortsUiState.Success -> {
                val pagerState = rememberPagerState(pageCount = { state.shorts.size })

                LaunchedEffect(scrollResetTrigger) {
                    if (scrollResetTrigger > 0 && state.shorts.isNotEmpty()) {
                        pagerState.scrollToPage(0)
                    }
                }

                // Tangani re-tap tab Shorts di Bottom Navigation:
                // Jika sedang tidak di short pertama, gulir ke awal; jika sudah di awal, refresh!
                LaunchedEffect(Unit) {
                    mainViewModel.bottomBarReselectEvent.collect { route ->
                        if (route == Screen.Shorts.route) {
                            if (pagerState.currentPage > 0) {
                                pagerState.animateScrollToPage(0)
                            } else {
                                isRefreshing = true
                            }
                        }
                    }
                }

                val currentShortId = state.shorts.getOrNull(pagerState.currentPage)?.id
                var retryCountForCurrentShort by remember { mutableIntStateOf(0) }
                var lastLaunchedShortId by remember { mutableStateOf<String?>(null) }

                // Putar video Shorts saat ini secara otomatis — HANYA terpicu saat ID video aktif berubah (bukan saat loadMore menambah list!)
                LaunchedEffect(currentShortId, retryShortTrigger) {
                    val activeShortId = currentShortId ?: return@LaunchedEffect
                    viewModel.markShortViewed(activeShortId)
                    val isRetrySameShort = (lastLaunchedShortId == activeShortId)
                    if (isRetrySameShort) {
                        if (retryCountForCurrentShort >= 2) {
                            isCurrentShortBuffering = false
                            return@LaunchedEffect
                        }
                        retryCountForCurrentShort++
                    } else {
                        lastLaunchedShortId = activeShortId
                        retryCountForCurrentShort = 0
                    }

                    hasRenderedFirstFrame = false
                    isCurrentShortBuffering = true
                    exoPlayer.stop()
                    exoPlayer.clearMediaItems()

                    // Jeda pemutar reguler jika sedang berputar/buffering agar tidak bentrok audio
                    if (mainViewModel.playerController.isPlaying.value ||
                        mainViewModel.playerController.playbackState.value == Player.STATE_BUFFERING
                    ) {
                        mainViewModel.playerController.pause()
                    }

                    val result = viewModel.getShortStreamInfo(activeShortId)
                    if (currentShortId != activeShortId) return@LaunchedEffect
                    result.onSuccess { bundle ->
                        currentStreamBundle = bundle
                        val requestedHeight = if (isAutoQuality) 0 else selectedQualityHeight
                        playBundleAtQuality(bundle, requestedHeight, 0L)
                    }.onFailure {
                        isCurrentShortBuffering = false
                    }
                }

                // Watchdog berbasis progres buffer: biarkan jalan jika data sedang masuk, hanya recovery jika buffer membeku > 7.5 detik
                LaunchedEffect(currentShortId, isCurrentShortBuffering) {
                    val watchedId = currentShortId
                    if (watchedId != null && isCurrentShortBuffering) {
                        var lastBuf = exoPlayer.bufferedPosition.coerceAtLeast(0L)
                        var stalledTicks = 0
                        while (true) {
                            kotlinx.coroutines.delay(2500)
                            if (!isCurrentShortBuffering || !exoPlayer.playWhenReady || currentShortId != watchedId) {
                                break
                            }
                            val curBuf = exoPlayer.bufferedPosition.coerceAtLeast(0L)
                            if (curBuf > lastBuf + 256L) {
                                lastBuf = curBuf
                                stalledTicks = 0
                            } else {
                                stalledTicks++
                                if (stalledTicks >= 3 && retryCountForCurrentShort < 2) {
                                    viewModel.invalidateCachedBundle(watchedId)
                                    retryShortTrigger++
                                    break
                                } else if (stalledTicks >= 4) {
                                    break
                                }
                            }
                        }
                    }
                }

                // Pre-extract 2 video Shorts berikutnya HANYA setelah Short aktif mulai berputar lancar
                LaunchedEffect(currentShortId, isCurrentShortPlaying) {
                    if (currentShortId != null && isCurrentShortPlaying) {
                        val nextIds = listOfNotNull(
                            state.shorts.getOrNull(pagerState.currentPage + 1)?.id,
                            state.shorts.getOrNull(pagerState.currentPage + 2)?.id,
                        )
                        if (nextIds.isNotEmpty()) {
                            viewModel.prefetchUpcomingShorts(nextIds)
                        }
                    }
                }

                // Infinite scroll tanpa batas: saat mendekati 5 video terakhir, otomatis muat batch Shorts berikutnya
                LaunchedEffect(pagerState.currentPage, state.shorts.size) {
                    val totalPages = state.shorts.size
                    val currentPage = pagerState.currentPage
                    if (totalPages > 0 && currentPage >= totalPages - 5) {
                        viewModel.loadMore()
                    }
                }

                VerticalPager(
                    state = pagerState,
                    beyondViewportPageCount = 1,
                    modifier = Modifier.fillMaxSize(),
                    key = { page ->
                        val item = state.shorts.getOrNull(page)
                        if (item != null) "${item.id}_$page" else page
                    }
                ) { page ->
                    val shortItem = state.shorts[page]
                    val isCurrentPage = page == pagerState.currentPage

                    val isLiked = !unlikedShorts.contains(shortItem.id) && (likedShorts.contains(shortItem.id) || viewModel.isLiked(shortItem.id))
                    val isDisliked = !unDislikedShorts.contains(shortItem.id) && (dislikedShorts.contains(shortItem.id) || viewModel.isDisliked(shortItem.id))
                    val channelKey = shortItem.uploaderUrl ?: shortItem.uploaderName
                    val isSubscribed = !unsubscribedSet.contains(channelKey) && !unsubscribedSet.contains(shortItem.uploaderName) && (subscribedSet.contains(channelKey) || subscribedSet.contains(shortItem.uploaderName) || viewModel.isSubscribed(channelKey))

                    FullShortsPage(
                        item = shortItem,
                        isCurrentPage = isCurrentPage,
                        player = if (isCurrentPage) exoPlayer else null,
                        isPlaying = isCurrentShortPlaying,
                        isBuffering = isCurrentShortBuffering,
                        isLiked = isLiked,
                        isDisliked = isDisliked,
                        isSubscribed = isSubscribed,
                        onTogglePlayPause = {
                            if (exoPlayer.isPlaying) {
                                exoPlayer.pause()
                            } else {
                                exoPlayer.play()
                            }
                        },
                        onLikeClick = {
                            viewModel.toggleLike(shortItem.id) { _, msg ->
                                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                            }
                        },
                        onDislikeClick = {
                            viewModel.toggleDislike(shortItem.id) { _, msg ->
                                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                            }
                        },
                        onSubscribeClick = {
                            viewModel.toggleSubscribe(channelKey, shortItem.uploaderName) { _, msg ->
                                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                            }
                        },
                        onCommentClick = {
                            activeCommentsVideoId = shortItem.id
                            viewModel.loadComments(shortItem.id)
                        },
                        onVideoClick = onVideoClick,
                    )
                }

                // Overlay Bilah Atas Shorts (Judul di Kiri & Pilihan Kualitas Video di Kanan)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp)
                        .align(Alignment.TopStart),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Shorts",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                    )

                    // Tombol Kualitas Video Shorts (Badge + Dropdown Menu di Pojok Kanan Atas)
                    val activeHeight = activeQualityHeight
                    val badgeLabel = if (isAutoQuality) {
                        if (activeHeight > 0) "Auto (${activeHeight}p)" else "Auto"
                    } else {
                        if (activeHeight > 0) "${activeHeight}p" else "Auto"
                    }

                    Box {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = Color(0x77000000),
                            border = BorderStroke(1.dp, Gold.copy(alpha = 0.5f)),
                            modifier = Modifier
                                .clip(RoundedCornerShape(14.dp))
                                .clickable { showQualityMenu = true },
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Default.HighQuality,
                                    contentDescription = "Pilih Kualitas Video",
                                    tint = Gold,
                                    modifier = Modifier.size(16.dp),
                                )
                                Text(
                                    text = badgeLabel,
                                    color = Color.White,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }

                        DropdownMenu(
                            expanded = showQualityMenu,
                            onDismissRequest = { showQualityMenu = false },
                            modifier = Modifier.background(MaterialTheme.colorScheme.surfaceVariant),
                        ) {
                            val rawQualities = currentStreamBundle?.availableQualities.orEmpty()
                            val nonAutoQualities = rawQualities
                                .filter { it.height >= 144 }
                                .distinctBy { it.height }
                                .sortedByDescending { it.height }
                            val availableQualities = if (nonAutoQualities.isNotEmpty()) {
                                listOf(VideoQuality(height = 0, label = "Otomatis", url = "", isMuxed = false)) + nonAutoQualities
                            } else if (currentStreamBundle != null) {
                                id.katube.data.extractor.StreamSelector.STANDARD_VOD_FALLBACK_QUALITIES
                            } else {
                                emptyList()
                            }
                            if (availableQualities.isNotEmpty()) {
                                availableQualities.forEach { q ->
                                    val isSelected = if (q.height <= 0) {
                                        isAutoQuality
                                    } else {
                                        !isAutoQuality && q.height == activeHeight
                                    }
                                    val itemLabel = if (q.height <= 0) {
                                        if (isSelected && activeHeight > 0) {
                                            "Otomatis (${activeHeight}p)"
                                        } else {
                                            "Otomatis (Rekomendasi)"
                                        }
                                    } else {
                                        q.label.ifBlank { "${q.height}p" }
                                    }

                                    DropdownMenuItem(
                                        text = {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                modifier = Modifier.fillMaxWidth(),
                                            ) {
                                                Text(
                                                    text = itemLabel,
                                                    color = if (isSelected) Gold else MaterialTheme.colorScheme.onSurface,
                                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                                    fontSize = 14.sp,
                                                )
                                                if (isSelected) {
                                                    Spacer(modifier = Modifier.width(16.dp))
                                                    Icon(
                                                        imageVector = Icons.Default.Check,
                                                        contentDescription = null,
                                                        tint = Gold,
                                                        modifier = Modifier.size(18.dp),
                                                    )
                                                }
                                            }
                                        },
                                        onClick = {
                                            showQualityMenu = false
                                            changeShortQuality(q)
                                        }
                                    )
                                }
                            } else {
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = "Memuat kualitas...",
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            fontSize = 14.sp,
                                        )
                                    },
                                    onClick = { showQualityMenu = false }
                                )
                            }
                        }
                    }
                }

                // Indikator memuat batch baru di ujung bawah pager
                if (isLoadingMore) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 16.dp),
                    ) {
                        CircularProgressIndicator(
                            color = Gold,
                            modifier = Modifier.size(24.dp),
                            strokeWidth = 2.dp,
                        )
                    }
                }
            }
        }

        // Modal Bottom Sheet Komentar Shorts ala YouTube
        val commentVideoId = activeCommentsVideoId
        if (commentVideoId != null) {
            val comments = shortsComments[commentVideoId].orEmpty()
            val isCommentsLoading = isLoadingComments[commentVideoId] == true
            val isCommentsLoadingMore = isLoadingMoreComments[commentVideoId] == true
            val hasMoreForVideo = hasMoreComments[commentVideoId] == true
            val activeSortMode = shortsCommentSortModes[commentVideoId] ?: id.katube.data.model.CommentSortMode.TOP

            id.katube.ui.components.KATubeModalBottomSheet(
                onDismissRequest = { activeCommentsVideoId = null },
                containerColor = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
            ) {
                id.katube.ui.components.CommentsSheetContent(
                    headerTitle = "Komentar ${if (comments.isNotEmpty()) "(${comments.size})" else ""}",
                    emptyText = "Belum ada komentar untuk Shorts ini",
                    comments = comments,
                    isLoading = isCommentsLoading,
                    sortMode = activeSortMode,
                    userAccount = userAccount,
                    likedCommentIds = likedCommentIds,
                    dislikedCommentIds = dislikedCommentIds,
                    onClose = { activeCommentsVideoId = null },
                    onSortModeChange = { mode -> viewModel.setCommentSortMode(commentVideoId, mode) },
                    onToggleLikeComment = { viewModel.toggleCommentLike(it) },
                    onToggleDislikeComment = { viewModel.toggleCommentDislike(it) },
                    onAddComment = { text, onDone ->
                        viewModel.addComment(commentVideoId, text, onDone)
                    },
                    onEditComment = { commentId, newText, onDone ->
                        viewModel.editComment(commentVideoId, commentId, newText, onDone)
                    },
                    onDeleteComment = { commentId, onDone ->
                        viewModel.deleteComment(commentVideoId, commentId, onDone)
                    },
                    isLoadingMore = isCommentsLoadingMore,
                    hasMoreComments = hasMoreForVideo,
                    onLoadMoreComments = { viewModel.loadMoreComments(commentVideoId) },
                    onAutoRefreshComments = { viewModel.autoRefreshComments(commentVideoId) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .fillMaxHeight(0.75f),
                )
            }
        }
    }
}

@Composable
private fun FullShortsPage(
    item: VideoItem,
    isCurrentPage: Boolean,
    player: Player?,
    isPlaying: Boolean,
    isBuffering: Boolean,
    isLiked: Boolean,
    isDisliked: Boolean,
    isSubscribed: Boolean,
    onTogglePlayPause: () -> Unit,
    onLikeClick: () -> Unit,
    onDislikeClick: () -> Unit,
    onSubscribeClick: () -> Unit,
    onCommentClick: () -> Unit,
    onVideoClick: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val configuration = androidx.compose.ui.platform.LocalConfiguration.current
    val isWideScreen = configuration.screenWidthDp >= 600

    val heartScale = remember { Animatable(0f) }
    val heartAlpha = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .then(
                    if (isWideScreen) {
                        Modifier
                            .fillMaxHeight()
                            .widthIn(max = 500.dp)
                            .clip(RoundedCornerShape(16.dp))
                    } else {
                        Modifier.fillMaxSize()
                    }
                )
                .background(Color.Black)
                .pointerInput(isLiked) {
                    detectTapGestures(
                        onTap = { onTogglePlayPause() },
                        onDoubleTap = {
                            if (!isLiked) {
                                onLikeClick()
                            }
                            scope.launch {
                                heartScale.snapTo(0.3f)
                                heartAlpha.snapTo(1f)
                                launch {
                                    heartScale.animateTo(
                                        targetValue = 1.35f,
                                        animationSpec = spring(
                                            dampingRatio = Spring.DampingRatioMediumBouncy,
                                            stiffness = Spring.StiffnessMedium
                                        )
                                    )
                                }
                                launch {
                                    heartAlpha.animateTo(
                                        targetValue = 0f,
                                        animationSpec = tween(durationMillis = 650)
                                    )
                                }
                            }
                        }
                    )
                },
        ) {
        // 1. Thumbnail Dasar (Ditampilkan saat buffering atau saat bukan halaman aktif)
        AsyncImage(
            model = item.thumbnailUrl,
            contentDescription = item.title,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )

        // 2. Video Player Aktif dengan TextureView (bebas kedip SurfaceView & reset mulus saat swipe vertikal)
        if (isCurrentPage && player != null) {
            AndroidView(
                factory = { ctx ->
                    val pv = (android.view.LayoutInflater.from(ctx).inflate(R.layout.view_shorts_player, null) as PlayerView)
                    pv.apply {
                        useController = false
                        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                        keepScreenOn = true
                        setKeepContentOnPlayerReset(false)
                        setShutterBackgroundColor(android.graphics.Color.TRANSPARENT)
                        this.player = player
                    }
                },
                update = { view ->
                    if (view.player !== player) {
                        view.player = player
                    }
                    view.keepScreenOn = isPlaying || isBuffering
                },
                onRelease = { view ->
                    if (view.player === player) {
                        view.player = null
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
        }

        // Animasi Pop-up Hati saat Double Tap (Ala YouTube Shorts Asli)
        if (heartAlpha.value > 0.01f) {
            Icon(
                imageVector = Icons.Filled.Favorite,
                contentDescription = null,
                tint = Color.Red.copy(alpha = heartAlpha.value),
                modifier = Modifier
                    .size(96.dp)
                    .scale(heartScale.value)
                    .align(Alignment.Center)
            )
        }

        // 3. Gradient Bayangan Atas dan Bawah untuk Kontras Teks
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            Color(0x99000000),
                            Color.Transparent,
                            Color.Transparent,
                            Color(0xDD000000)
                        )
                    )
                )
        )

        // 4. Indikator Tengah: Buffering Spinner atau Ikon Jeda saat Dijeda Pengguna
        if (isCurrentPage && isBuffering) {
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(54.dp)
                    .background(Color(0x66000000), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(
                    color = Gold,
                    modifier = Modifier.size(32.dp),
                    strokeWidth = 3.dp,
                )
            }
        } else if (isCurrentPage && !isPlaying) {
            // Tampilkan ikon play HANYA ketika video sedang dijeda oleh ketukan pengguna
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(54.dp)
                    .background(Color(0x66000000), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Default.PlayArrow,
                    contentDescription = "Putar",
                    tint = Color.White,
                    modifier = Modifier.size(34.dp),
                )
            }
        }

        // 5. Kontrol Aksi Vertikal Kanan ala Shorts YouTube
        Column(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 12.dp, bottom = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Tombol Like
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                IconButton(
                    onClick = onLikeClick,
                    modifier = Modifier
                        .size(46.dp)
                        .background(Color(0x55000000), CircleShape)
                ) {
                    Icon(
                        imageVector = if (isLiked) Icons.Default.ThumbUp else Icons.Outlined.ThumbUp,
                        contentDescription = "Suka",
                        tint = if (isLiked) Gold else Color.White,
                        modifier = Modifier.size(22.dp)
                    )
                }
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = if (isLiked) "Disukai" else item.formattedViews.ifEmpty { "Suka" },
                    color = if (isLiked) Gold else Color.White,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                )
            }

            // Tombol Dislike
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                IconButton(
                    onClick = onDislikeClick,
                    modifier = Modifier
                        .size(46.dp)
                        .background(Color(0x55000000), CircleShape)
                ) {
                    Icon(
                        imageVector = if (isDisliked) Icons.Default.ThumbDown else Icons.Outlined.ThumbDown,
                        contentDescription = "Tidak Suka",
                        tint = if (isDisliked) Gold else Color.White,
                        modifier = Modifier.size(22.dp)
                    )
                }
                Spacer(modifier = Modifier.height(2.dp))
                Text(text = "Dislike", color = if (isDisliked) Gold else Color.White, fontSize = 11.sp)
            }

            // Tombol Komentar
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                IconButton(
                    onClick = onCommentClick,
                    modifier = Modifier
                        .size(46.dp)
                        .background(Color(0x55000000), CircleShape)
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.Comment,
                        contentDescription = "Komentar",
                        tint = Color.White,
                        modifier = Modifier.size(22.dp)
                    )
                }
                Spacer(modifier = Modifier.height(2.dp))
                Text(text = "Komentar", color = Color.White, fontSize = 11.sp)
            }

            // Tombol Bagikan
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                IconButton(
                    onClick = {
                        val sendIntent = Intent().apply {
                            action = Intent.ACTION_SEND
                            putExtra(Intent.EXTRA_TEXT, "https://www.youtube.com/shorts/${item.id}")
                            type = "text/plain"
                        }
                        context.safeStartActivity(
                            Intent.createChooser(sendIntent, "Bagikan Shorts"),
                            fallbackToast = "Tidak ada aplikasi untuk membagikan video",
                        )
                    },
                    modifier = Modifier
                        .size(46.dp)
                        .background(Color(0x55000000), CircleShape)
                ) {
                    Icon(
                        imageVector = Icons.Default.Share,
                        contentDescription = "Bagikan",
                        tint = Color.White,
                        modifier = Modifier.size(22.dp)
                    )
                }
                Spacer(modifier = Modifier.height(2.dp))
                Text(text = "Bagikan", color = Color.White, fontSize = 11.sp)
            }
        }

        // 6. Info Saluran & Judul di Kiri Bawah
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .padding(start = 16.dp, end = 76.dp, bottom = 24.dp),
        ) {
            // Avatar & Nama Saluran + Tombol Langganan
            Row(
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!item.uploaderAvatarUrl.isNullOrEmpty()) {
                    AsyncImage(
                        model = item.uploaderAvatarUrl,
                        contentDescription = item.uploaderName,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .background(Gold, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = item.uploaderName.firstOrNull()?.uppercase() ?: "K",
                            color = Color.Black,
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp
                        )
                    }
                }
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "@${item.uploaderName}",
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )

                Spacer(modifier = Modifier.width(8.dp))

                Surface(
                    onClick = onSubscribeClick,
                    shape = RoundedCornerShape(16.dp),
                    color = if (isSubscribed) Color(0x44FFFFFF) else Gold,
                    contentColor = if (isSubscribed) Color.White else Color.Black,
                    modifier = Modifier.height(30.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 0.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        if (isSubscribed) {
                            Icon(
                                imageVector = Icons.Default.Check,
                                contentDescription = null,
                                modifier = Modifier.size(13.dp),
                                tint = Color.White
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = "Disubscribe",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                            )
                        } else {
                            Text(
                                text = "Langganan",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Judul Shorts (dapat diklik untuk membuka player reguler)
            Text(
                text = item.title,
                color = Color.White,
                fontSize = 14.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                lineHeight = 18.sp,
                modifier = Modifier.clickable { onVideoClick(item.id) },
            )
        }
    }
    }
}
