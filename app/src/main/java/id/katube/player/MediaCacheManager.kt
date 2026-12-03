package id.katube.player

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import id.katube.core.network.OkHttpDownloader
import okhttp3.OkHttpClient
import java.io.File

/**
 * Singleton MediaCacheManager untuk Media3 ExoPlayer.
 * Menyediakan disk cache (LRU 300MB) agar data video & audio yang telah di-download/buffer
 * tersimpan persisten di penyimpanan lokal perangkat.
 *
 * Efek:
 * 1. Saat keluar masuk aplikasi, data buffer video tidak kembali dari 0 melainkan tetap tersimpan.
 * 2. Seek mundur instan 0 ms tanpa membebani kuota jaringan ulang.
 * 3. Pemutaran streaming stabil dan tidak terputus saat beralih foreground/background.
 */
@OptIn(UnstableApi::class)
object MediaCacheManager {

    @Volatile
    private var simpleCache: SimpleCache? = null

    @Volatile
    private var databaseProvider: StandaloneDatabaseProvider? = null

    @Synchronized
    fun getCache(context: Context): SimpleCache? {
        if (simpleCache != null) return simpleCache
        return try {
            val cacheDir = File(context.applicationContext.cacheDir, "exoplayer_media_cache")
            if (!cacheDir.exists()) {
                cacheDir.mkdirs()
            }
            val db = StandaloneDatabaseProvider(context.applicationContext)
            databaseProvider = db
            // 300 MB LRU disk cache untuk chunk video dan audio
            val evictor = LeastRecentlyUsedCacheEvictor(300L * 1024 * 1024)
            val cache = SimpleCache(cacheDir, evictor, db)
            simpleCache = cache
            cache
        } catch (e: Throwable) {
            android.util.Log.e("MediaCacheManager", "Failed to initialize SimpleCache, using direct streaming", e)
            null
        }
    }

    fun createCacheDataSourceFactory(
        context: Context,
        streamingClient: OkHttpClient
    ): DataSource.Factory {
        val okHttpFactory = OkHttpDataSource.Factory(streamingClient)
            .setUserAgent(OkHttpDownloader.USER_AGENT)
        val upstreamFactory = DefaultDataSource.Factory(context.applicationContext, okHttpFactory)

        val cache = getCache(context) ?: return upstreamFactory

        return try {
            CacheDataSource.Factory()
                .setCache(cache)
                .setUpstreamDataSourceFactory(upstreamFactory)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        } catch (e: Throwable) {
            android.util.Log.e("MediaCacheManager", "Failed to create CacheDataSource.Factory, fallback upstream", e)
            upstreamFactory
        }
    }
}
