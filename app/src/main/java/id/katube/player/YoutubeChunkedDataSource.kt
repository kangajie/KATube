package id.katube.player

import android.net.Uri
import android.os.Build
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import id.katube.core.network.OkHttpDownloader
import id.katube.core.util.AdaptiveBandwidthTracker
import id.katube.core.util.NetworkUtils
import okhttp3.OkHttpClient
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper
import java.io.IOException
import java.io.InterruptedIOException

/**
 * Custom DataSource wrapper untuk streaming GoogleVideo (YouTube CDN).
 *
 * Dua fungsi vital:
 * 1. Menyelaraskan Header User-Agent & Origin/Referer sesuai parameter klien di URL (`c=ANDROID`, `c=IOS`, `c=VISIONOS`, `c=WEB`)
 *    agar tidak terkena throttling atau penalti signature oleh CDN GoogleVideo.
 * 2. Memecah permintaan progressive stream GoogleVideo tanpa batas (`length == C.LENGTH_UNSET`) menjadi potongan chunk
 *    terbatas (768 KB - 1 MB). Tanpa chunking, YouTube CDN hanya mengirim burst awal 2-3 detik lalu memelankan/menidurkan
 *    koneksi TCP secara agresif (penyebab video macet di detik 0:02 - 0:03).
 */
@UnstableApi
class YoutubeChunkedDataSource(
    private val upstream: HttpDataSource,
    private val chunkSizeBytes: Long,
) : DataSource {

    private var dataSpec: DataSpec? = null
    private var currentUri: Uri? = null
    private var upstreamOpened = false
    private var isChunkingActive = false
    private var currentPosition = 0L
    private var requestedRemainingBytes = C.LENGTH_UNSET.toLong()
    private var totalResourceLength = C.LENGTH_UNSET.toLong()
    private var chunkBytesRemaining = 0L
    private var transferStartMs = 0L
    private var transferredInSession = 0L

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        closeUpstreamQuietly()
        this.dataSpec = dataSpec
        this.currentUri = dataSpec.uri
        this.currentPosition = dataSpec.position
        this.requestedRemainingBytes = dataSpec.length
        this.totalResourceLength = C.LENGTH_UNSET.toLong()
        this.chunkBytesRemaining = 0L
        this.transferStartMs = System.currentTimeMillis()
        this.transferredInSession = 0L

        val uri = dataSpec.uri
        val host = uri.host.orEmpty().lowercase()
        val path = uri.path.orEmpty().lowercase()
        val uriStr = uri.toString()

        val hasRangeParam = try {
            uri.getQueryParameter("range") != null
        } catch (_: Exception) {
            uriStr.contains("range=")
        } || path.contains("/range/")

        val isHlsOrManifest = uriStr.contains(".m3u8", ignoreCase = true) ||
            path.contains("/playlist/") ||
            path.contains("/manifest/") ||
            path.contains("/hls_") ||
            path.contains("/sq/")

        val isGoogleVideoProgressive =
            host.contains("googlevideo.com") &&
            path.contains("videoplayback") &&
            !isHlsOrManifest &&
            !hasRangeParam

        val shouldChunk = isGoogleVideoProgressive &&
            (dataSpec.length == C.LENGTH_UNSET.toLong() || dataSpec.length > chunkSizeBytes)

        isChunkingActive = shouldChunk
        val dynamicHeaders = resolveHeadersForUri(uri, dataSpec.httpRequestHeaders)

        if (!shouldChunk) {
            val directSpec = dataSpec.buildUpon()
                .setHttpRequestHeaders(dynamicHeaders)
                .build()
            val len = upstream.open(directSpec)
            upstreamOpened = true
            return len
        }

        val firstChunkLen = if (requestedRemainingBytes == C.LENGTH_UNSET.toLong()) {
            chunkSizeBytes
        } else {
            minOf(chunkSizeBytes, requestedRemainingBytes)
        }

        val firstSpec = dataSpec.buildUpon()
            .setPosition(currentPosition)
            .setLength(firstChunkLen)
            .setHttpRequestHeaders(dynamicHeaders)
            .build()

        val openedChunkLen = upstream.open(firstSpec)
        upstreamOpened = true

        val parsedTotal = parseContentRangeTotal(upstream.responseHeaders)
        if (parsedTotal > 0L) {
            totalResourceLength = parsedTotal
            chunkBytesRemaining = if (openedChunkLen != C.LENGTH_UNSET.toLong()) {
                openedChunkLen
            } else {
                minOf(firstChunkLen, (totalResourceLength - currentPosition).coerceAtLeast(0L))
            }
            val availableFromStart = (totalResourceLength - dataSpec.position).coerceAtLeast(0L)
            return if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
                minOf(dataSpec.length, availableFromStart)
            } else {
                availableFromStart
            }
        }

        val hasContentRangeHeader = findHeaderIgnoreCase(upstream.responseHeaders, "Content-Range") != null
        if (!hasContentRangeHeader) {
            // CDN mengembalikan full response (200 OK tanpa Content-Range): baca normal tanpa chunking
            isChunkingActive = false
            return openedChunkLen
        }

        chunkBytesRemaining = openedChunkLen
        return dataSpec.length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (!isChunkingActive) {
            val n = upstream.read(buffer, offset, length)
            if (n > 0) {
                transferredInSession += n
            }
            return n
        }

        if (requestedRemainingBytes == 0L) {
            return C.RESULT_END_OF_INPUT
        }
        if (totalResourceLength != C.LENGTH_UNSET.toLong() && currentPosition >= totalResourceLength) {
            return C.RESULT_END_OF_INPUT
        }

        if (chunkBytesRemaining == 0L) {
            if (!openNextChunk()) {
                return C.RESULT_END_OF_INPUT
            }
        }

        val maxToRead = if (chunkBytesRemaining > 0L) {
            minOf(length.toLong(), chunkBytesRemaining).toInt()
        } else {
            length
        }

        var bytesRead: Int
        try {
            bytesRead = upstream.read(buffer, offset, maxToRead)
        } catch (e: IOException) {
            if (Thread.currentThread().isInterrupted) throw e
            if (e is InterruptedIOException && e !is java.net.SocketTimeoutException) throw e
            if (e is HttpDataSource.InvalidResponseCodeException) throw e

            // Pemulihan otomatis 1x pada byte yang persis sama jika socket tidur / reset di tengah chunk
            closeUpstreamQuietly()
            chunkBytesRemaining = 0L
            if (!openNextChunk()) throw e
            val retryMax = if (chunkBytesRemaining > 0L) {
                minOf(length.toLong(), chunkBytesRemaining).toInt()
            } else {
                length
            }
            bytesRead = upstream.read(buffer, offset, retryMax)
        }

        if (bytesRead == C.RESULT_END_OF_INPUT) {
            if (totalResourceLength != C.LENGTH_UNSET.toLong() && currentPosition >= totalResourceLength) {
                return C.RESULT_END_OF_INPUT
            }
            if (requestedRemainingBytes == 0L) {
                return C.RESULT_END_OF_INPUT
            }
            if (chunkBytesRemaining > 0L && totalResourceLength == C.LENGTH_UNSET.toLong()) {
                return C.RESULT_END_OF_INPUT
            }
            closeUpstreamQuietly()
            chunkBytesRemaining = 0L
            if (!openNextChunk()) {
                return C.RESULT_END_OF_INPUT
            }
            val nextMax = if (chunkBytesRemaining > 0L) {
                minOf(length.toLong(), chunkBytesRemaining).toInt()
            } else {
                length
            }
            bytesRead = upstream.read(buffer, offset, nextMax)
            if (bytesRead == C.RESULT_END_OF_INPUT) {
                return C.RESULT_END_OF_INPUT
            }
        }

        if (bytesRead > 0) {
            currentPosition += bytesRead
            transferredInSession += bytesRead
            if (chunkBytesRemaining > 0L) {
                chunkBytesRemaining = (chunkBytesRemaining - bytesRead).coerceAtLeast(0L)
            }
            if (requestedRemainingBytes != C.LENGTH_UNSET.toLong()) {
                requestedRemainingBytes = (requestedRemainingBytes - bytesRead).coerceAtLeast(0L)
            }
        }
        return bytesRead
    }

    private fun openNextChunk(): Boolean {
        val spec = dataSpec ?: return false
        if (requestedRemainingBytes == 0L) return false
        if (totalResourceLength != C.LENGTH_UNSET.toLong() && currentPosition >= totalResourceLength) {
            return false
        }

        closeUpstreamQuietly()

        var nextLen = chunkSizeBytes
        if (requestedRemainingBytes != C.LENGTH_UNSET.toLong()) {
            nextLen = minOf(nextLen, requestedRemainingBytes)
        }
        if (totalResourceLength != C.LENGTH_UNSET.toLong()) {
            val leftInFile = (totalResourceLength - currentPosition).coerceAtLeast(0L)
            if (leftInFile == 0L) return false
            nextLen = minOf(nextLen, leftInFile)
        }

        val dynamicHeaders = resolveHeadersForUri(spec.uri, spec.httpRequestHeaders)
        val nextSpec = spec.buildUpon()
            .setPosition(currentPosition)
            .setLength(nextLen)
            .setHttpRequestHeaders(dynamicHeaders)
            .build()

        val openedLen = try {
            upstream.open(nextSpec)
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            if (e.responseCode == 416) {
                return false
            }
            throw e
        }
        upstreamOpened = true
        chunkBytesRemaining = if (openedLen != C.LENGTH_UNSET.toLong()) openedLen else nextLen
        return chunkBytesRemaining != 0L
    }

    override fun getUri(): Uri? = upstream.uri ?: currentUri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        dataSpec = null
        currentUri = null
        isChunkingActive = false
        chunkBytesRemaining = 0L
        closeUpstreamQuietly()
    }

    private fun closeUpstreamQuietly() {
        if (transferredInSession > 0L && transferStartMs > 0L) {
            val elapsed = System.currentTimeMillis() - transferStartMs
            AdaptiveBandwidthTracker.recordTransfer(transferredInSession, elapsed)
        }
        transferredInSession = 0L
        transferStartMs = 0L
        if (upstreamOpened) {
            upstreamOpened = false
            try {
                upstream.close()
            } catch (_: Exception) {}
        }
    }

    private fun resolveHeadersForUri(uri: Uri, existingHeaders: Map<String, String>): Map<String, String> {
        val headers = HashMap<String, String>(existingHeaders)
        headers["Accept-Encoding"] = "identity"

        val clientParam = try {
            uri.getQueryParameter("c")?.uppercase()
                ?: Regex("""/c/([A-Za-z0-9_]+)/""").find(uri.path.orEmpty())?.groupValues?.getOrNull(1)?.uppercase()
                ?: ""
        } catch (_: Exception) {
            ""
        }

        when {
            clientParam.startsWith("ANDROID") -> {
                headers["User-Agent"] = androidUa
                headers.remove("Origin")
                headers.remove("Referer")
            }
            clientParam == "IOS" -> {
                headers["User-Agent"] = iosUa
                headers.remove("Origin")
                headers.remove("Referer")
            }
            clientParam == "VISIONOS" -> {
                headers["User-Agent"] = visionOsUa
                headers.remove("Origin")
                headers.remove("Referer")
            }
            else -> {
                headers["User-Agent"] = OkHttpDownloader.USER_AGENT
                headers["Origin"] = "https://www.youtube.com"
                headers["Referer"] = "https://www.youtube.com/"
            }
        }
        return headers
    }

    private fun findHeaderIgnoreCase(headers: Map<String, List<String>>, name: String): List<String>? {
        headers[name]?.let { return it }
        return headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
    }

    private fun parseContentRangeTotal(headers: Map<String, List<String>>): Long {
        val values = findHeaderIgnoreCase(headers, "Content-Range") ?: return C.LENGTH_UNSET.toLong()
        val raw = values.firstOrNull() ?: return C.LENGTH_UNSET.toLong()
        val totalPart = raw.substringAfter("/", "").trim()
        if (totalPart.isEmpty() || totalPart == "*") return C.LENGTH_UNSET.toLong()
        return totalPart.toLongOrNull() ?: C.LENGTH_UNSET.toLong()
    }

    class Factory(
        private val context: android.content.Context,
        streamingClient: OkHttpClient,
    ) : DataSource.Factory {
        private val okHttpFactory = OkHttpDataSource.Factory(streamingClient)
            .setDefaultRequestProperties(mapOf("Accept-Encoding" to "identity"))

        override fun createDataSource(): DataSource {
            val isLegacyOrCellular = Build.VERSION.SDK_INT <= Build.VERSION_CODES.P ||
                NetworkUtils.isCellular(context)
            // Chunk cukup besar (1.5 MB seluler / 3 MB Wi-Fi) agar segmen DASH & stream HD
            // mengalir mulus tanpa sering tutup-buka koneksi HTTP, namun tetap bebas throttling CDN.
            val chunkSize = if (isLegacyOrCellular) {
                1536L * 1024L
            } else {
                3L * 1024L * 1024L
            }
            return YoutubeChunkedDataSource(
                upstream = okHttpFactory.createDataSource(),
                chunkSizeBytes = chunkSize,
            )
        }
    }

    companion object {
        private val androidUa: String by lazy {
            try {
                YoutubeParsingHelper.getAndroidUserAgent(null)
            } catch (_: Exception) {
                "com.google.android.youtube/19.28.35 (Linux; U; Android 14) gzip"
            }
        }

        private val iosUa: String by lazy {
            try {
                YoutubeParsingHelper.getIosUserAgent(null)
            } catch (_: Exception) {
                "com.google.ios.youtube/19.28.1 (iPhone16,2; U; CPU iOS 17_5_1 like Mac OS X;)"
            }
        }

        private val visionOsUa: String by lazy {
            try {
                YoutubeParsingHelper.getVisionOsUserAgent(null)
            } catch (_: Exception) {
                "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko)"
            }
        }
    }
}
