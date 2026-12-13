package kg.pult.tv

import android.content.Context
import android.os.SystemClock
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Updates: every GitHub build publishes version.json and the APKs.
 * The APKs are also available through fast CDN mirrors (jsDelivr, raw.githubusercontent);
 * the download tries them in order and switches mirrors automatically if the speed is low.
 */
object Updater {
    data class Remote(val code: Int, val name: String, val mirrors: List<String>)

    @Volatile
    private var last: Remote? = null

    private class TooSlow : IOException("too slow")

    fun check(): Remote {
        val c = open(BuildConfig.UPDATE_BASE + "version.json")
        val text = try { c.inputStream.bufferedReader().use { it.readText() } } finally { c.disconnect() }
        val j = JSONObject(text)
        val arr = j.optJSONArray("mirrors")
        val mirrors = ArrayList<String>()
        if (arr != null) for (i in 0 until arr.length()) mirrors.add(arr.getString(i))
        if (mirrors.none { it == BuildConfig.UPDATE_BASE }) mirrors.add(BuildConfig.UPDATE_BASE)
        return Remote(j.getInt("versionCode"), j.optString("versionName"), mirrors).also { last = it }
    }

    fun isNewer(r: Remote) = r.code > BuildConfig.VERSION_CODE

    fun download(c: Context, fileName: String, progress: (Long, Long) -> Unit = { _, _ -> }): File {
        val remote = last ?: check()
        // Folder the Android installer can read.
        val dir = c.getExternalFilesDir("update") ?: File(c.cacheDir, "update")
        dir.deleteRecursively()
        dir.mkdirs()
        val f = File(dir, fileName)
        var error: Exception? = null
        remote.mirrors.forEachIndexed { i, base ->
            val hasNext = i < remote.mirrors.size - 1
            try {
                downloadFrom(base + fileName, f, hasNext, progress)
                return f
            } catch (e: Exception) {
                error = e
                f.delete()
            }
        }
        throw error ?: IOException("Не удалось скачать обновление")
    }

    /** Downloads any file (e.g. Just Player) into the installer folder. */
    fun downloadUrl(c: Context, url: String, fileName: String, progress: (Long, Long) -> Unit = { _, _ -> }): File {
        val dir = c.getExternalFilesDir("update") ?: File(c.cacheDir, "update")
        dir.mkdirs()
        val f = File(dir, fileName)
        f.delete()
        downloadFrom(url, f, false, progress)
        return f
    }

    /** Reads a small text/JSON page. */
    fun text(url: String): String {
        val c = open(url)
        return try { c.inputStream.bufferedReader().use { it.readText() } } finally { c.disconnect() }
    }

    /** Downloads one URL; gives up early (to try the next mirror) if it is slower than ~100 KB/s. */
    private fun downloadFrom(url: String, f: File, canGiveUp: Boolean, progress: (Long, Long) -> Unit) {
        val conn = open(url)
        try {
            val total = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
            val start = SystemClock.elapsedRealtime()
            conn.inputStream.use { input ->
                f.outputStream().use { out ->
                    val buf = ByteArray(128 * 1024)
                    var done = 0L
                    var reported = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (done - reported > 256 * 1024) { progress(done, total); reported = done }
                        val ms = SystemClock.elapsedRealtime() - start
                        if (canGiveUp && ms > 5000 && done * 1000 / ms < 100_000 && (total <= 0 || done < total / 2)) {
                            throw TooSlow()
                        }
                    }
                    progress(done, total)
                    if (total > 0 && done != total) throw IOException("Файл скачался не полностью")
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun open(url: String): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.instanceFollowRedirects = true
        c.connectTimeout = 8_000
        c.readTimeout = 20_000
        c.setRequestProperty("User-Agent", "PultTV")
        val code = c.responseCode
        if (code == 404) {
            c.disconnect()
            throw FileNotFoundException("Обновлений пока нет на сервере")
        }
        if (code !in 200..299) {
            c.disconnect()
            throw IOException("Сервер обновлений ответил: $code")
        }
        return c
    }
}
