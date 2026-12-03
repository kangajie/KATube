package id.katube.data.cache

import android.content.Context
import id.katube.data.model.ChannelItem
import id.katube.data.model.PlaylistItem
import id.katube.data.model.VideoItem
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Pengelola Cache Feed Persisten & In-Memory untuk KaVideoTube.
 * Menjamin semua menu yang telah ter-load (Beranda, Langganan, Anda/Playlists, Shorts):
 * 1. Tersimpan di memori (in-memory) & penyimpanan lokal perangkat (disk JSON).
 * 2. Saat berpindah menu/tab (Home <-> Subscriptions <-> You <-> Shorts) tampil INSTAN (0 ms) tanpa reload.
 * 3. Saat keluar-masuk aplikasi (cold start & resume) TIDAK PERNAH memuat ulang dari nol atau menampilkan skeleton/spinner.
 * 4. Pembaruan data terjadi di latar belakang secara hening (Stale-While-Revalidate) atau saat pengguna menarik layar (Pull-To-Refresh).
 */
object FeedCacheManager {

    private val ioExceptionHandler = CoroutineExceptionHandler { _, _ -> }
    private val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob() + ioExceptionHandler)

    // Cache in-memory untuk rendering seketika (0 ms) saat berpindah tab
    private val inMemoryHomeFeed = ConcurrentHashMap<String, List<VideoItem>>()
    private val inMemoryHomeFeedUpdatedAt = ConcurrentHashMap<String, Long>()
    private val inMemorySubscribedChannels = CopyOnWriteArrayList<ChannelItem>()
    private val inMemorySubscriptionFeed = CopyOnWriteArrayList<VideoItem>()
    private val inMemoryUserPlaylists = CopyOnWriteArrayList<PlaylistItem>()
    private val inMemoryShorts = CopyOnWriteArrayList<VideoItem>()

    private const val HOME_CACHE_PREFIX = "katube_cache_home_"
    private const val SEEN_HOME_IDS_FILE = "katube_seen_home_ids.json"
    private const val SEEN_SHORTS_IDS_FILE = "katube_seen_short_ids.json"
    private const val MAX_SEEN_HOME_IDS = 180
    private const val MAX_SEEN_SHORTS_IDS = 250
    private val inMemorySeenHomeIds = LinkedHashSet<String>()
    private val inMemorySeenShortIds = LinkedHashSet<String>()
    private val seenHomeLock = Any()
    private val seenShortLock = Any()
    private const val SUBS_CACHE_FILE = "katube_cache_subscriptions.json"
    private const val PLAYLISTS_CACHE_FILE = "katube_cache_playlists.json"
    private const val SHORTS_CACHE_FILE = "katube_cache_shorts.json"

    // ==========================================
    // 1. HOME FEED CACHE & SEEN ROTATION
    // ==========================================

    private fun loadSeenIdsInternal(
        context: Context,
        target: LinkedHashSet<String>,
        lock: Any,
        fileName: String,
    ): Set<String> {
        synchronized(lock) {
            if (target.isEmpty()) {
                try {
                    val file = File(context.applicationContext.filesDir, fileName)
                    if (file.exists()) {
                        val arr = JSONArray(file.readText())
                        for (i in 0 until arr.length()) {
                            val id = arr.optString(i)
                            if (id.isNotBlank()) {
                                target.add(id)
                            }
                        }
                    }
                } catch (_: Exception) {}
            }
            return target.toSet()
        }
    }

    private fun recordSeenIdsInternal(
        context: Context,
        target: LinkedHashSet<String>,
        lock: Any,
        fileName: String,
        maxSize: Int,
        videoIds: Collection<String>,
    ) {
        val cleanIds = videoIds.filter { it.isNotBlank() }.take(60)
        if (cleanIds.isEmpty()) return
        val snapshot: List<String>
        synchronized(lock) {
            if (target.isEmpty()) {
                loadSeenIdsInternal(context, target, lock, fileName)
            }
            for (id in cleanIds) {
                target.remove(id)
                target.add(id)
            }
            while (target.size > maxSize) {
                val it = target.iterator()
                if (it.hasNext()) {
                    it.next()
                    it.remove()
                } else break
            }
            snapshot = target.toList()
        }

        ioScope.launch {
            try {
                val file = File(context.applicationContext.filesDir, fileName)
                val arr = JSONArray()
                for (id in snapshot) {
                    arr.put(id)
                }
                file.writeText(arr.toString())
            } catch (_: Exception) {}
        }
    }

    fun loadShownHomeIds(context: Context): Set<String> =
        loadSeenIdsInternal(context, inMemorySeenHomeIds, seenHomeLock, SEEN_HOME_IDS_FILE)

    fun recordShownHomeIds(context: Context, videoIds: Collection<String>) =
        recordSeenIdsInternal(context, inMemorySeenHomeIds, seenHomeLock, SEEN_HOME_IDS_FILE, MAX_SEEN_HOME_IDS, videoIds)

    fun loadShownShortIds(context: Context): Set<String> =
        loadSeenIdsInternal(context, inMemorySeenShortIds, seenShortLock, SEEN_SHORTS_IDS_FILE)

    fun recordShownShortIds(context: Context, videoIds: Collection<String>) =
        recordSeenIdsInternal(context, inMemorySeenShortIds, seenShortLock, SEEN_SHORTS_IDS_FILE, MAX_SEEN_SHORTS_IDS, videoIds)

    fun saveHomeFeed(context: Context, category: String, videos: List<VideoItem>) {
        val safeVideos = videos.filter { !it.isShortVideo() }.take(80)
        if (safeVideos.isEmpty()) return
        val now = System.currentTimeMillis()
        inMemoryHomeFeed[category] = safeVideos
        inMemoryHomeFeedUpdatedAt[category] = now

        ioScope.launch {
            try {
                val cleanKey = category.replace(Regex("[^a-zA-Z0-9_-]"), "_")
                val file = File(context.applicationContext.filesDir, "$HOME_CACHE_PREFIX$cleanKey.json")
                val root = JSONObject()
                root.put("category", category)
                root.put("updatedAt", now)
                val arr = JSONArray()
                for (v in safeVideos) {
                    arr.put(videoToJson(v))
                }
                root.put("videos", arr)
                file.writeText(root.toString())
            } catch (_: Exception) {}
        }
    }

    fun getHomeFeedAgeMs(category: String): Long {
        val updatedAt = inMemoryHomeFeedUpdatedAt[category] ?: return Long.MAX_VALUE
        return (System.currentTimeMillis() - updatedAt).coerceAtLeast(0L)
    }

    fun loadHomeFeed(context: Context, category: String): List<VideoItem>? {
        val memory = inMemoryHomeFeed[category]?.filter { !it.isShortVideo() }
        if (!memory.isNullOrEmpty()) return memory

        return try {
            val cleanKey = category.replace(Regex("[^a-zA-Z0-9_-]"), "_")
            val file = File(context.applicationContext.filesDir, "$HOME_CACHE_PREFIX$cleanKey.json")
            if (!file.exists()) return null
            val root = JSONObject(file.readText())
            val arr = root.optJSONArray("videos") ?: return null
            val list = mutableListOf<VideoItem>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                jsonToVideo(obj)?.takeIf { !it.isShortVideo() }?.let { list.add(it) }
            }
            if (list.isNotEmpty()) {
                inMemoryHomeFeed[category] = list
                inMemoryHomeFeedUpdatedAt[category] = root.optLong("updatedAt", file.lastModified())
                list
            } else null
        } catch (_: Exception) {
            null
        }
    }

    // ==========================================
    // 2. SUBSCRIPTIONS CACHE
    // ==========================================

    fun saveSubscriptions(context: Context, channels: List<ChannelItem>, feed: List<VideoItem>) {
        if (channels.isNotEmpty()) {
            inMemorySubscribedChannels.clear()
            inMemorySubscribedChannels.addAll(channels)
        }
        if (feed.isNotEmpty()) {
            inMemorySubscriptionFeed.clear()
            inMemorySubscriptionFeed.addAll(feed.take(100))
        }

        ioScope.launch {
            try {
                val file = File(context.applicationContext.filesDir, SUBS_CACHE_FILE)
                val root = JSONObject()
                root.put("updatedAt", System.currentTimeMillis())

                val chArr = JSONArray()
                for (ch in inMemorySubscribedChannels) {
                    chArr.put(channelToJson(ch))
                }
                root.put("channels", chArr)

                val feedArr = JSONArray()
                for (v in inMemorySubscriptionFeed) {
                    feedArr.put(videoToJson(v))
                }
                root.put("feed", feedArr)

                file.writeText(root.toString())
            } catch (_: Exception) {}
        }
    }

    fun loadSubscribedChannels(context: Context): List<ChannelItem>? {
        if (inMemorySubscribedChannels.isNotEmpty()) {
            return inMemorySubscribedChannels.toList()
        }
        loadSubscriptionsFromDisk(context)
        return inMemorySubscribedChannels.toList().ifEmpty { null }
    }

    fun loadSubscriptionFeed(context: Context): List<VideoItem>? {
        if (inMemorySubscriptionFeed.isNotEmpty()) {
            return inMemorySubscriptionFeed.toList()
        }
        loadSubscriptionsFromDisk(context)
        return inMemorySubscriptionFeed.toList().ifEmpty { null }
    }

    private fun loadSubscriptionsFromDisk(context: Context) {
        try {
            val file = File(context.applicationContext.filesDir, SUBS_CACHE_FILE)
            if (!file.exists()) return
            val root = JSONObject(file.readText())

            val chArr = root.optJSONArray("channels")
            if (chArr != null && inMemorySubscribedChannels.isEmpty()) {
                for (i in 0 until chArr.length()) {
                    val obj = chArr.optJSONObject(i) ?: continue
                    jsonToChannel(obj)?.let { inMemorySubscribedChannels.add(it) }
                }
            }

            val feedArr = root.optJSONArray("feed")
            if (feedArr != null && inMemorySubscriptionFeed.isEmpty()) {
                for (i in 0 until feedArr.length()) {
                    val obj = feedArr.optJSONObject(i) ?: continue
                    jsonToVideo(obj)?.let { inMemorySubscriptionFeed.add(it) }
                }
            }
        } catch (_: Exception) {}
    }

    // ==========================================
    // 3. USER PLAYLISTS CACHE
    // ==========================================

    fun saveUserPlaylists(context: Context, playlists: List<PlaylistItem>) {
        if (playlists.isEmpty()) return
        inMemoryUserPlaylists.clear()
        inMemoryUserPlaylists.addAll(playlists)

        ioScope.launch {
            try {
                val file = File(context.applicationContext.filesDir, PLAYLISTS_CACHE_FILE)
                val root = JSONObject()
                root.put("updatedAt", System.currentTimeMillis())
                val arr = JSONArray()
                for (pl in playlists) {
                    val obj = JSONObject().apply {
                        put("id", pl.id)
                        put("url", pl.url)
                        put("name", pl.name)
                        put("uploaderName", pl.uploaderName ?: "")
                        put("thumbnailUrl", pl.thumbnailUrl ?: "")
                        put("streamCount", pl.streamCount)
                    }
                    arr.put(obj)
                }
                root.put("playlists", arr)
                file.writeText(root.toString())
            } catch (_: Exception) {}
        }
    }

    fun loadUserPlaylists(context: Context): List<PlaylistItem>? {
        if (inMemoryUserPlaylists.isNotEmpty()) {
            return inMemoryUserPlaylists.toList()
        }
        return try {
            val file = File(context.applicationContext.filesDir, PLAYLISTS_CACHE_FILE)
            if (!file.exists()) return null
            val root = JSONObject(file.readText())
            val arr = root.optJSONArray("playlists") ?: return null
            val list = mutableListOf<PlaylistItem>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id")
                if (id.isBlank()) continue
                list.add(
                    PlaylistItem(
                        id = id,
                        url = obj.optString("url").ifBlank { "https://www.youtube.com/playlist?list=$id" },
                        name = obj.optString("name"),
                        uploaderName = obj.optString("uploaderName").ifBlank { null },
                        thumbnailUrl = obj.optString("thumbnailUrl").ifBlank { null },
                        streamCount = obj.optLong("streamCount", 0L),
                    )
                )
            }
            if (list.isNotEmpty()) {
                inMemoryUserPlaylists.clear()
                inMemoryUserPlaylists.addAll(list)
                list
            } else null
        } catch (_: Exception) {
            null
        }
    }

    // ==========================================
    // 4. SHORTS CACHE
    // ==========================================

    fun saveShorts(context: Context, shorts: List<VideoItem>) {
        if (shorts.isEmpty()) return
        val safeShorts = shorts.take(50)
        inMemoryShorts.clear()
        inMemoryShorts.addAll(safeShorts)

        ioScope.launch {
            try {
                val file = File(context.applicationContext.filesDir, SHORTS_CACHE_FILE)
                val root = JSONObject()
                root.put("updatedAt", System.currentTimeMillis())
                val arr = JSONArray()
                for (v in safeShorts) {
                    arr.put(videoToJson(v))
                }
                root.put("shorts", arr)
                file.writeText(root.toString())
            } catch (_: Exception) {}
        }
    }

    fun loadShorts(context: Context): List<VideoItem>? {
        if (inMemoryShorts.isNotEmpty()) {
            return inMemoryShorts.toList()
        }
        return try {
            val file = File(context.applicationContext.filesDir, SHORTS_CACHE_FILE)
            if (!file.exists()) return null
            val root = JSONObject(file.readText())
            val arr = root.optJSONArray("shorts") ?: return null
            val list = mutableListOf<VideoItem>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                jsonToVideo(obj)?.let { list.add(it) }
            }
            if (list.isNotEmpty()) {
                inMemoryShorts.clear()
                inMemoryShorts.addAll(list)
                list
            } else null
        } catch (_: Exception) {
            null
        }
    }

    // ==========================================
    // SERIALIZATION HELPERS
    // ==========================================

    private fun videoToJson(v: VideoItem): JSONObject = JSONObject().apply {
        put("id", v.id)
        put("url", v.url)
        put("title", v.title)
        put("uploaderName", v.uploaderName)
        put("uploaderAvatarUrl", v.uploaderAvatarUrl ?: "")
        put("uploaderUrl", v.uploaderUrl ?: "")
        put("durationSeconds", v.durationSeconds)
        put("viewCount", v.viewCount)
        put("uploadDateText", v.uploadDateText ?: "")
        put("thumbnailUrl", v.thumbnailUrl ?: "")
        put("isMix", v.isMix)
        put("playlistId", v.playlistId ?: "")
        put("isLive", v.isLive)
        put("rawDurationText", v.rawDurationText ?: "")
        put("isShort", v.isShort)
    }

    private fun jsonToVideo(obj: JSONObject): VideoItem? {
        val id = obj.optString("id")
        if (id.isBlank()) return null
        return VideoItem(
            id = id,
            url = obj.optString("url").ifBlank { "https://www.youtube.com/watch?v=$id" },
            title = obj.optString("title"),
            uploaderName = obj.optString("uploaderName"),
            uploaderAvatarUrl = obj.optString("uploaderAvatarUrl").ifBlank { null },
            uploaderUrl = obj.optString("uploaderUrl").ifBlank { null },
            durationSeconds = obj.optLong("durationSeconds", 0L),
            viewCount = obj.optLong("viewCount", 0L),
            uploadDateText = obj.optString("uploadDateText").ifBlank { null },
            thumbnailUrl = obj.optString("thumbnailUrl").ifBlank { null },
            isMix = obj.optBoolean("isMix", false),
            playlistId = obj.optString("playlistId").ifBlank { null },
            isLive = obj.optBoolean("isLive", false),
            rawDurationText = obj.optString("rawDurationText").ifBlank { null },
            isShort = obj.optBoolean("isShort", false),
        )
    }

    private fun channelToJson(ch: ChannelItem): JSONObject = JSONObject().apply {
        put("id", ch.id)
        put("url", ch.url)
        put("name", ch.name)
        put("avatarUrl", ch.avatarUrl ?: "")
        put("bannerUrl", ch.bannerUrl ?: "")
        put("subscriberCount", ch.subscriberCount)
        put("description", ch.description ?: "")
    }

    private fun jsonToChannel(obj: JSONObject): ChannelItem? {
        val id = obj.optString("id")
        if (id.isBlank()) return null
        return ChannelItem(
            id = id,
            url = obj.optString("url").ifBlank { "https://www.youtube.com/channel/$id" },
            name = obj.optString("name"),
            avatarUrl = obj.optString("avatarUrl").ifBlank { null },
            bannerUrl = obj.optString("bannerUrl").ifBlank { null },
            subscriberCount = obj.optLong("subscriberCount", 0L),
            description = obj.optString("description").ifBlank { null },
        )
    }
}
