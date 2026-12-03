package id.katube.core.di

import android.content.Context
import okhttp3.Cache
import okhttp3.OkHttpClient
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import id.katube.core.network.OkHttpDownloader
import java.io.File
import java.util.concurrent.TimeUnit
import javax.inject.Singleton

/**
 * Modul Hilt untuk dependensi level jaringan.
 * OkHttpClient dibuat satu instance (Singleton) dan dibagikan ke seluruh app.
 */
@Module
@InstallIn(SingletonComponent::class)
object NetworkModule {

    @Provides
    @Singleton
    fun provideOkHttpClient(@ApplicationContext context: Context): OkHttpClient {
        val connectionPool = okhttp3.ConnectionPool(32, 5, TimeUnit.MINUTES)
        val dispatcher = okhttp3.Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 20
        }
        val cacheDir = File(context.cacheDir, "http_cache")
        val cache = Cache(cacheDir, 50L * 1024 * 1024) // 50 MB HTTP Cache

        return OkHttpClient.Builder()
            .connectionPool(connectionPool)
            .protocols(listOf(okhttp3.Protocol.HTTP_2, okhttp3.Protocol.HTTP_1_1))
            .pingInterval(15, TimeUnit.SECONDS)
            .dispatcher(dispatcher)
            .cache(cache)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    @Provides
    @Singleton
    fun provideOkHttpDownloader(client: OkHttpClient): OkHttpDownloader =
        OkHttpDownloader(client)

    @Provides
    @Singleton
    @javax.inject.Named("streamingClient")
    fun provideStreamingOkHttpClient(): OkHttpClient {
        // Pool koneksi ringkas (45 detik keep-alive) agar tetap responsif & stabil di burst HD/4K
        val connectionPool = okhttp3.ConnectionPool(10, 45, TimeUnit.SECONDS)
        val dispatcher = okhttp3.Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 20
        }
        return OkHttpClient.Builder()
            .connectionPool(connectionPool)
            .dispatcher(dispatcher)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            // Gunakan HTTP/1.1 khusus streaming GoogleVideo (sama seperti Android HttpURLConnection / DefaultHttpDataSource):
            // - Memisahkan soket TCP antara Audio & Video (bebas HTTP/2 Head-of-Line blocking)
            // - Jauh lebih stabil di Android 8 Conscrypt saat perpindahan video berikutnya
            .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
            .build()
    }
}
