package kg.pult.tv

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File

/** Files received from the phone live in the app's own folder on the TV. */
object Storage {
    enum class Kind { MEDIA, APK, OTHER }

    fun dir(c: Context): File {
        val d = c.getExternalFilesDir("received") ?: File(c.filesDir, "received")
        d.mkdirs()
        return d
    }

    fun safeName(raw: String): String {
        val n = raw.replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1f]"), "_").trim().take(150)
        return if (n.isBlank() || n == "." || n == "..") "file" else n
    }

    fun uniqueFile(c: Context, raw: String): File {
        val name = safeName(raw)
        val d = dir(c)
        var f = File(d, name)
        if (!f.exists()) return f
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
        var i = 1
        while (f.exists()) {
            f = File(d, "$base ($i)$ext")
            i++
        }
        return f
    }

    fun list(c: Context): List<File> =
        dir(c).listFiles()
            ?.filter { it.isFile && !it.name.endsWith(".part") }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()

    fun find(c: Context, name: String): File? {
        val f = File(dir(c), safeName(name))
        return if (f.isFile) f else null
    }

    fun mime(f: File): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase())
            ?: "application/octet-stream"

    fun kind(f: File): Kind {
        val m = mime(f)
        return when {
            f.extension.equals("apk", true) -> Kind.APK
            m.startsWith("video/") || m.startsWith("audio/") ||
                f.extension.lowercase() in setOf("mkv", "ts", "m3u8", "webm", "avi", "flv") -> Kind.MEDIA
            else -> Kind.OTHER
        }
    }

    fun openWithOtherApp(c: Context, f: File) {
        val uri = FileProvider.getUriForFile(c, c.packageName + ".files", f)
        val i = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mime(f))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            c.startActivity(i)
        } catch (e: ActivityNotFoundException) {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                Toast.makeText(c, "Нет приложения, чтобы открыть ${f.name}", Toast.LENGTH_LONG).show()
            }
        }
    }
}
