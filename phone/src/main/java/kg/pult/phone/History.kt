package kg.pult.phone

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/** One thing watched on the TV: what, from where, where it stopped. */
data class Watched(
    val id: String,
    val title: String,
    val url: String,
    val mime: String = "",
    val headers: String = "",
    /** Where it came from: app name, «Браузер · site», «Файл с телефона»… */
    val source: String = "",
    /** Package of the app it came from (its icon is shown, and it can be opened again). */
    val pkg: String = "",
    /** Web page with the player (for the picture and to open it again). */
    val page: String = "",
    /** Torrent / series name (the title is then the episode). */
    val show: String = "",
    /** Episodes: JSON array of {t, u}; empty for a single video. */
    val list: String = "",
    val idx: Int = 0,
    val pos: Long = 0,
    val dur: Long = 0,
    val time: Long = System.currentTimeMillis(),
    val img: String = "",
) {
    val episodes: Int get() = try { if (list.isBlank()) 0 else JSONArray(list).length() } catch (e: Exception) { 0 }
    val name: String get() = show.ifBlank { title }

    fun json(): JSONObject = JSONObject()
        .put("id", id).put("title", title).put("url", url).put("mime", mime).put("headers", headers)
        .put("source", source).put("pkg", pkg).put("page", page).put("show", show).put("list", list)
        .put("idx", idx).put("pos", pos).put("dur", dur).put("time", time).put("img", img)

    companion object {
        fun of(o: JSONObject) = Watched(
            o.optString("id"), o.optString("title"), o.optString("url"), o.optString("mime"), o.optString("headers"),
            o.optString("source"), o.optString("pkg"), o.optString("page"), o.optString("show"), o.optString("list"),
            o.optInt("idx"), o.optLong("pos"), o.optLong("dur"), o.optLong("time"), o.optString("img"),
        )
    }
}

/**
 * History of watching («Продолжить просмотр»): torrents, films from apps, sites and phone files,
 * with a picture, the app or site it came from and the place where it stopped.
 */
object History {
    var entries by mutableStateOf<List<Watched>>(emptyList())
        private set

    /** The entry that is playing on the TV now (its position is updated while it plays). */
    @Volatile var currentId: String? = null
        private set

    private var dir: File? = null
    private var file: File? = null
    private var lastSave = 0L
    private const val MAX = 60

    private data class Src(val label: String, val pkg: String, val page: String, val at: Long)
    @Volatile private var pending: Src? = null

    @Synchronized
    fun init(c: Context) {
        if (file != null) return
        val d = File(c.applicationContext.filesDir, "history").apply { mkdirs() }
        dir = d
        val f = File(d, "history.json")
        file = f
        entries = try {
            val a = JSONArray(f.readText(Charsets.UTF_8))
            (0 until a.length()).map { Watched.of(a.getJSONObject(it)) }
        } catch (e: Exception) { emptyList() }
    }

    /** Remembers where the next video comes from (call right before sending it). */
    fun setSource(label: String, pkg: String? = null, page: String? = null) {
        pending = Src(label, pkg.orEmpty(), page.orEmpty(), System.currentTimeMillis())
    }

    /** Package of the app the next video comes from (if it was set just now). */
    fun pendingPkg(): String? = pending?.takeIf { System.currentTimeMillis() - it.at < 60_000 }?.pkg?.takeIf { it.isNotBlank() }

    /** Name of an app by its package («Lampa», «HDVideoBox»…). */
    fun appName(c: Context, pkg: String): String = try {
        val pm = c.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    } catch (e: Exception) { pkg }

    private fun torrentHash(url: String): String? =
        if (Series.isTorrentStream(url) || Series.isPlaylist(url)) try { Uri.parse(url).getQueryParameter("link") } catch (e: Exception) { null } else null

    private fun keyOf(url: String, list: List<Pair<String, String>>): String {
        val first = list.firstOrNull()?.second ?: url
        val h = torrentHash(first) ?: torrentHash(url)
        val base = if (h != null) "torrent:$h" else if (list.size > 1) "list:$first" else url
        return Integer.toHexString(base.hashCode()) + base.length.toString(16)
    }

    /**
     * Adds (or moves to the top) what was just sent to the TV. [list] = episodes (title to url).
     * Safe to call from any thread.
     */
    fun record(
        url: String, title: String?, mime: String? = null, headers: Map<String, String> = emptyMap(),
        list: List<Pair<String, String>> = emptyList(), idx: Int = 0,
    ) {
        if (url.isBlank()) return
        val src = pending?.takeIf { System.currentTimeMillis() - it.at < 3 * 60_000 }
        pending = null
        // Apps like HD AlfaBox give a new temporary file each time: one card per title of that app.
        val appFile = url.startsWith("content:") && !title.isNullOrBlank()
        val pkgNow = src?.pkg?.takeIf { it.isNotBlank() }
        val id = if (appFile) keyOf("app:${pkgNow ?: Uri.parse(url).authority}:$title", emptyList()) else keyOf(url, list)
        val old = entries.firstOrNull { it.id == id }
        val listJson = if (list.size > 1) JSONArray().apply {
            list.forEach { (t, u) -> put(JSONObject().put("t", t).put("u", u)) }
        }.toString() else ""
        val e = Watched(
            id = id,
            title = title?.takeIf { it.isNotBlank() } ?: old?.title ?: "Видео",
            url = url,
            mime = mime.orEmpty(),
            headers = if (headers.isEmpty()) "" else JSONObject(headers as Map<*, *>).toString(),
            source = src?.label ?: old?.source ?: when {
                Series.isTorrentStream(url) -> "Торрент"
                url.startsWith("content:") || url.startsWith("file:") -> "Файл с телефона"
                else -> Uri.parse(url).host.orEmpty().removePrefix("www.")
            },
            pkg = src?.pkg?.takeIf { it.isNotBlank() } ?: old?.pkg.orEmpty(),
            page = src?.page?.takeIf { it.isNotBlank() } ?: old?.page.orEmpty(),
            show = old?.show.orEmpty(),
            list = listJson.ifBlank { old?.list.orEmpty() },
            idx = idx,
            // The same video again: keep the place (it continues from there when picked in the history).
            pos = if (old != null && old.idx == idx) old.pos else 0,
            dur = if (old != null && old.idx == idx) old.dur else 0,
            img = old?.img.orEmpty(),
        )
        synchronized(this) {
            entries = (listOf(e) + entries.filter {
                it.id != id &&
                    // a card of the same app file that got the file name instead of the title (older versions)
                    !(appFile && it.url.startsWith("content:") && it.title.endsWith(".m3u8", true)) &&
                    !(appFile && it.url.startsWith("content:") && it.title == e.title && Uri.parse(it.url).authority == Uri.parse(url).authority)
            }).take(MAX)
            currentId = id
        }
        save(force = true)
        PultLog.add("история: «${e.name}» (${e.source})")
        val c = AppState.appContext
        if (c != null && (e.img.isBlank() || !File(dir, e.img).exists() || e.show.isBlank() && torrentHash(url) != null)) {
            thread(name = "history-image") { findPicture(c, e) }
        }
    }

    /** Position on the TV (from the TV player's status). */
    fun progress(pos: Long, dur: Long, idx: Int, title: String?) {
        val id = currentId ?: return
        val old = entries.firstOrNull { it.id == id } ?: return
        if (old.pos == pos && old.idx == idx) return
        val t = if (old.episodes > 1) title?.takeIf { it.isNotBlank() } ?: old.title else old.title
        update(id) { it.copy(pos = pos, dur = dur, idx = idx, title = t, time = System.currentTimeMillis()) }
        save(force = false)
    }

    /** The TV moved to another episode (also with Just Player, where the position is unknown). */
    fun episode(idx: Int, title: String?) {
        val id = currentId ?: return
        val old = entries.firstOrNull { it.id == id } ?: return
        if (old.idx == idx || old.episodes < 2) return
        update(id) { it.copy(idx = idx, pos = 0, dur = 0, title = title?.takeIf { t -> t.isNotBlank() } ?: it.title) }
        save(force = true)
    }

    fun remove(id: String) {
        val e = entries.firstOrNull { it.id == id }
        synchronized(this) { entries = entries.filter { it.id != id } }
        if (e != null && e.img.isNotBlank()) File(dir, e.img).delete()
        if (e != null) playlistFile(e.url)?.delete()
        if (currentId == id) currentId = null
        save(force = true)
    }

    fun clear() {
        entries.forEach { if (it.img.isNotBlank()) File(dir, it.img).delete(); playlistFile(it.url)?.delete() }
        synchronized(this) { entries = emptyList() }
        currentId = null
        save(force = true)
    }

    private fun playlistFile(url: String): File? {
        val d = dir ?: return null
        return File(d, "pl_" + Integer.toHexString(url.hashCode()) + url.length.toString(16) + ".m3u8")
    }

    /** Copy of an app's HLS playlist (its file is readable only for a while) — to continue later. */
    fun savePlaylist(url: String, text: String) {
        val f = playlistFile(url) ?: return
        thread(name = "history-playlist") { try { f.writeText(text, Charsets.UTF_8) } catch (_: Exception) {} }
    }

    fun savedPlaylist(url: String): String? = try { playlistFile(url)?.takeIf { it.exists() }?.readText(Charsets.UTF_8) } catch (e: Exception) { null }

    fun imageFile(e: Watched): File? = if (e.img.isBlank()) null else File(dir, e.img).takeIf { it.exists() }

    private fun update(id: String, f: (Watched) -> Watched) {
        synchronized(this) { entries = entries.map { if (it.id == id) f(it) else it } }
    }

    private fun save(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - lastSave < 10_000) return
        lastSave = now
        val f = file ?: return
        val text = JSONArray().apply { entries.forEach { put(it.json()) } }.toString()
        thread(name = "history-save") {
            synchronized(History) {
                try {
                    val tmp = File(f.path + ".tmp")
                    tmp.writeText(text, Charsets.UTF_8)
                    tmp.renameTo(f)
                } catch (e: Exception) {
                    PultLog.add("история не сохранилась: ${e.message}")
                }
            }
        }
    }

    // ------------------------------------------------------------ pictures

    private fun findPicture(c: Context, e: Watched) {
        var bmp: Bitmap? = null
        val hash = torrentHash(e.url) ?: torrentHash(firstEpisodeUrl(e))
        if (hash != null) {
            // TorrServe knows the poster and the name of the torrent.
            torrServeInfo(e.url.takeIf { torrentHash(it) != null } ?: firstEpisodeUrl(e), hash)?.let { (poster, name) ->
                if (name.isNotBlank()) update(e.id) { it.copy(show = name) }
                if (poster.isNotBlank()) bmp = download(poster, emptyMap())
            }
        }
        if (bmp == null && e.page.isNotBlank()) {
            bmp = pageImage(e.page)?.let { download(it, mapOf("Referer" to e.page)) }
        }
        if (bmp == null) bmp = frame(c, e)
        val b = bmp ?: return
        val name = e.id + ".jpg"
        try {
            val w = 360
            val scaled = if (b.width > w) Bitmap.createScaledBitmap(b, w, (b.height * w / b.width).coerceAtLeast(1), true) else b
            File(dir, name).outputStream().use { scaled.compress(Bitmap.CompressFormat.JPEG, 82, it) }
            update(e.id) { it.copy(img = name) }
            save(force = true)
        } catch (ex: Exception) {
            PultLog.add("картинка для истории не сохранилась: ${ex.message}")
        }
    }

    private fun firstEpisodeUrl(e: Watched): String = try {
        if (e.list.isBlank()) e.url else JSONArray(e.list).getJSONObject(0).optString("u")
    } catch (ex: Exception) { e.url }

    /** Poster and name of a torrent from TorrServe (POST /torrents {"action":"get"}). */
    private fun torrServeInfo(streamUrl: String, hash: String): Pair<String, String>? = try {
        val u = Uri.parse(streamUrl)
        val c = URL("${u.scheme}://${u.authority}/torrents").openConnection() as HttpURLConnection
        c.connectTimeout = 4000
        c.readTimeout = 6000
        c.requestMethod = "POST"
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        c.outputStream.use { it.write(JSONObject().put("action", "get").put("hash", hash).toString().toByteArray()) }
        val o = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
        c.disconnect()
        o.optString("poster") to o.optString("title")
    } catch (e: Exception) {
        PultLog.add("постер торрента не получен: ${e.message}")
        null
    }

    private fun pageImage(page: String): String? = try {
        val c = URL(page).openConnection() as HttpURLConnection
        c.connectTimeout = 5000
        c.readTimeout = 6000
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/124 Mobile Safari/537.36")
        val html = try { c.inputStream.bufferedReader().use { it.readText().take(300_000) } } finally { c.disconnect() }
        val found = Regex("<meta[^>]+(?:property|name)=[\"'](?:og:image|twitter:image)[\"'][^>]+content=[\"']([^\"']+)", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1)
            ?: Regex("<meta[^>]+content=[\"']([^\"']+)[\"'][^>]+(?:property|name)=[\"']og:image", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.get(1)
        found?.let { URL(URL(page), it.replace("&amp;", "&")).toString() }
    } catch (e: Exception) { null }

    private fun download(url: String, headers: Map<String, String>): Bitmap? = try {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 5000
        c.readTimeout = 8000
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/124 Mobile Safari/537.36")
        headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
        val bytes = try { c.inputStream.use { it.readBytes() } } finally { c.disconnect() }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    } catch (e: Exception) { null }

    /** A frame from the video itself (files and direct links; not HLS). */
    private fun frame(c: Context, e: Watched): Bitmap? {
        val u = firstEpisodeUrl(e).ifBlank { e.url }
        if (u.contains(".m3u8", true) || e.mime.contains("mpegurl", true)) return null
        val r = MediaMetadataRetriever()
        return try {
            if (u.startsWith("content:") || u.startsWith("file:")) r.setDataSource(c, Uri.parse(u))
            else {
                val h = try {
                    val j = JSONObject(e.headers.ifBlank { "{}" })
                    j.keys().asSequence().associateWith { j.optString(it) }
                } catch (ex: Exception) { emptyMap() }
                r.setDataSource(u, h)
            }
            r.getFrameAtTime(90_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: r.getFrameAtTime(5_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        } catch (ex: Exception) {
            null
        } finally {
            try { r.release() } catch (_: Exception) {}
        }
    }

    // ------------------------------------------------------------ continue

    /** Sends the entry to the TV again; [fromStart] = ignore the saved place. Run off the main thread. */
    fun resume(c: Context, client: TvClient, e: Watched, fromStart: Boolean = false) {
        PultLog.add("история: продолжаю «${e.name}» с ${humanTime(if (fromStart) 0 else e.pos)}")
        currentId = e.id
        // Same card again: keep where it came from (app, its icon, the page).
        if (e.source.isNotBlank()) setSource(e.source, e.pkg.ifBlank { null }, e.page.ifBlank { null })
        val pos = if (fromStart) 0L else (e.pos - 5_000).coerceAtLeast(0)
        val headers = try {
            val j = JSONObject(e.headers.ifBlank { "{}" })
            j.keys().asSequence().associateWith { j.optString(it) }
        } catch (ex: Exception) { emptyMap() }
        Actions.resumeAt = pos
        try {
            if (e.episodes > 1) {
                val a = JSONArray(e.list)
                Series.episodes = (0 until a.length()).map { n ->
                    val o = a.getJSONObject(n)
                    Episode(o.optString("t"), o.optString("u"), n)
                }
                Series.current = e.idx.coerceIn(0, Series.episodes.size - 1)
                Actions.playSeries(client, Series.current)
            } else {
                Actions.castExternal(c, client, Uri.parse(e.url), e.mime.ifBlank { null }, e.title, headers)
            }
        } finally {
            Actions.resumeAt = 0
        }
    }
}
