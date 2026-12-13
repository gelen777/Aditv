package kg.pult.phone

import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

data class Episode(val title: String, val url: String, val index: Int)

/**
 * A series opened from a torrent app (TorrServe / Lampa): all episodes of the torrent,
 * so the next one can be started from the phone without going back to the torrent app.
 */
object Series {
    var episodes by mutableStateOf<List<Episode>>(emptyList())
    var current by mutableStateOf(-1)

    private val mediaExt = Regex("\\.(mp4|m4v|mkv|webm|mov|avi|ts|mpg|mpeg|wmv|flv)(\\?|$)", RegexOption.IGNORE_CASE)

    private fun param(url: String, name: String) = try { Uri.parse(url).getQueryParameter(name) } catch (e: Exception) { null }

    /** Torrent stream address looks like http://host:8090/stream/<name>?link=<hash>&index=<n>&play */
    fun isTorrentStream(url: String): Boolean =
        Uri.parse(url).path.orEmpty().startsWith("/stream") && !param(url, "link").isNullOrBlank() && param(url, "index") != null

    /** Remembers the torrent's episode list (call off the main thread: it asks the torrent server). */
    fun remember(url: String) {
        if (!isTorrentStream(url)) return
        val idx = param(url, "index")?.toIntOrNull() ?: return
        val hash = param(url, "link") ?: return
        val base = Uri.parse(url)
        PultLog.add("серия из торрента: index=$idx, hash=$hash")
        val list = try { fetchPlaylist(base, hash) } catch (e: Exception) {
            PultLog.add("список серий не получен: ${e.message}")
            emptyList()
        }
        val eps = if (list.isNotEmpty()) list else listOf(Episode("Серия ${idx + 1}", url, idx))
        episodes = eps
        current = eps.indexOfFirst { it.index == idx }.takeIf { it >= 0 } ?: 0
    }

    /** "Play all" in Lampa / TorrServe hands over a playlist (.m3u) instead of one video. */
    fun isPlaylist(url: String): Boolean {
        val path = Uri.parse(url).path.orEmpty().lowercase()
        return path.startsWith("/playlist") || path.endsWith(".m3u")
    }

    /** Loads the episodes of a playlist link; returns false if it holds no videos. */
    fun loadPlaylist(url: String): Boolean {
        val eps = try { parse(download(url)) } catch (e: Exception) {
            PultLog.add("плейлист не загрузился: ${e.message}")
            emptyList()
        }
        PultLog.add("плейлист: серий ${eps.size}")
        if (eps.isEmpty()) return false
        episodes = eps
        current = 0
        return true
    }

    private fun fetchPlaylist(base: Uri, hash: String): List<Episode> {
        val pl = base.buildUpon().path("/playlist").clearQuery().appendQueryParameter("hash", hash).build().toString()
        return parse(download(pl))
    }

    private fun download(pl: String): String {
        val c = java.net.URL(pl).openConnection() as java.net.HttpURLConnection
        c.connectTimeout = 5000
        c.readTimeout = 15000
        return try { c.inputStream.bufferedReader().use { it.readText() } } finally { c.disconnect() }
    }

    private fun parse(text: String): List<Episode> {
        val out = ArrayList<Episode>()
        var title: String? = null
        for (raw in text.lines()) {
            val line = raw.trim()
            if (line.startsWith("#EXTINF")) title = line.substringAfter(',', "").trim()
            else if (line.startsWith("http")) {
                val i = param(line, "index")?.toIntOrNull() ?: out.size
                out.add(Episode(title?.takeIf { it.isNotBlank() } ?: "Серия ${i + 1}", line, i))
                title = null
            }
        }
        // Only video files (a torrent can also hold subtitles, covers…).
        val video = out.filter { mediaExt.containsMatchIn(it.title) || mediaExt.containsMatchIn(it.url) }
        return (if (video.isNotEmpty()) video else out).sortedBy { it.index }.distinctBy { it.url }
    }

    fun hasNext() = current in 0 until episodes.size - 1
    fun hasPrev() = current > 0
}
