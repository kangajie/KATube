package id.katube.player

import android.content.Context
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

/**
 * Penyimpanan persisten antrean pemutar (Queue Persistence).
 * Menjamin daftar antrean (queue) dan playlist aktif tidak hilang
 * saat pengguna keluar-masuk aplikasi atau proses sistem terhenti.
 */
object QueuePersistence {

    private const val FILE_NAME = "katube_active_queue.json"
    private val ioExceptionHandler = CoroutineExceptionHandler { _, _ -> }
    private val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob() + ioExceptionHandler)

    fun saveQueue(
        context: Context,
        queue: List<VideoItem>,
        playlist: PlaylistItem?,
        currentIndex: Int
    ) {
        val snapshotQueue = queue.toList()
        ioScope.launch {
            try {
                val file = File(context.applicationContext.filesDir, FILE_NAME)
                if (snapshotQueue.isEmpty() && playlist == null) {
                    if (file.exists()) file.delete()
                    return@launch
                }
                val root = JSONObject()
                root.put("currentIndex", currentIndex)
                if (playlist != null) {
                    val plObj = JSONObject().apply {
                        put("id", playlist.id)
                        put("name", playlist.name)
                        put("uploaderName", playlist.uploaderName ?: "")
                        put("thumbnailUrl", playlist.thumbnailUrl ?: "")
                        put("streamCount", playlist.streamCount)
                    }
                    root.put("playlist", plObj)
                }
                val arr = JSONArray()
                for (v in snapshotQueue) {
                    val obj = JSONObject().apply {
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
                    }
                    arr.put(obj)
                }
                root.put("videos", arr)
                file.writeText(root.toString())
            } catch (_: Exception) {}
        }
    }

    fun loadQueue(context: Context): Triple<List<VideoItem>, PlaylistItem?, Int>? {
        try {
            val file = File(context.applicationContext.filesDir, FILE_NAME)
            if (!file.exists()) return null
            val root = JSONObject(file.readText())
            val currentIndex = root.optInt("currentIndex", 0)
            val arr = root.optJSONArray("videos") ?: return null
            val list = mutableListOf<VideoItem>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id")
                if (id.isBlank()) continue
                list.add(
                    VideoItem(
                        id = id,
                        url = obj.optString("url").ifBlank { "https://www.youtube.com/watch?v=$id" },
                        title = obj.optString("title"),
                        uploaderName = obj.optString("uploaderName"),
                        uploaderAvatarUrl = obj.optString("uploaderAvatarUrl").ifBlank { null },
                        uploaderUrl = obj.optString("uploaderUrl").ifBlank { null },
                        durationSeconds = obj.optLong("durationSeconds"),
                        viewCount = obj.optLong("viewCount"),
                        uploadDateText = obj.optString("uploadDateText").ifBlank { null },
                        thumbnailUrl = obj.optString("thumbnailUrl").ifBlank { null },
                        isMix = obj.optBoolean("isMix"),
                        playlistId = obj.optString("playlistId").ifBlank { null },
                        isLive = obj.optBoolean("isLive"),
                        rawDurationText = obj.optString("rawDurationText").ifBlank { null },
                    )
                )
            }
            if (list.isEmpty()) return null
            var playlist: PlaylistItem? = null
            val plObj = root.optJSONObject("playlist")
            if (plObj != null) {
                playlist = PlaylistItem(
                    id = plObj.optString("id", "KATUBE_QUEUE"),
                    url = "https://www.youtube.com/playlist?list=${plObj.optString("id", "KATUBE_QUEUE")}",
                    name = plObj.optString("name", "Daftar Antrean"),
                    uploaderName = plObj.optString("uploaderName", "${list.size} video"),
                    thumbnailUrl = plObj.optString("thumbnailUrl").ifBlank { null },
                    streamCount = plObj.optLong("streamCount", list.size.toLong()),
                    videos = list
                )
            }
            return Triple(list, playlist, currentIndex)
        } catch (_: Exception) {
            return null
        }
    }

    fun clearQueue(context: Context) {
        ioScope.launch {
            try {
                val file = File(context.applicationContext.filesDir, FILE_NAME)
                if (file.exists()) file.delete()
            } catch (_: Exception) {}
        }
    }
}
