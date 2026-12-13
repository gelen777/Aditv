package kg.pult.tv

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Updates: GitHub publishes version.json and both APKs in the public Aditv-releases repo.
 * The app compares version numbers, downloads the new APK and starts installation.
 */
object Updater {
    data class Remote(val code: Int, val name: String)

    fun check(): Remote {
        val text = open(BuildConfig.UPDATE_BASE + "version.json").let { c ->
            try { c.inputStream.bufferedReader().use { it.readText() } } finally { c.disconnect() }
        }
        val j = JSONObject(text)
        return Remote(j.getInt("versionCode"), j.optString("versionName"))
    }

    fun isNewer(r: Remote) = r.code > BuildConfig.VERSION_CODE

    fun download(c: Context, fileName: String, progress: (Long, Long) -> Unit = { _, _ -> }): File {
        // Folder the Android installer can read.
        val dir = c.getExternalFilesDir("update") ?: File(c.cacheDir, "update")
        dir.deleteRecursively()
        dir.mkdirs()
        val f = File(dir, fileName)
        val conn = open(BuildConfig.UPDATE_BASE + fileName)
        try {
            val total = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
            conn.inputStream.use { input ->
                f.outputStream().use { out ->
                    val buf = ByteArray(128 * 1024)
                    var done = 0L
                    var last = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (done - last > 256 * 1024) { progress(done, total); last = done }
                    }
                    progress(done, total)
                }
            }
        } finally {
            conn.disconnect()
        }
        return f
    }

    private fun open(url: String): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.instanceFollowRedirects = true
        c.connectTimeout = 10_000
        c.readTimeout = 30_000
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
