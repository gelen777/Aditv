package kg.pult.tv

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Journal of what the TV received and did. Kept in a file (survives restarts of the app),
 * the phone can show and copy it.
 */
object TvLog {
    private val lines = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("dd.MM HH:mm:ss", Locale.US)
    private val writer = Executors.newSingleThreadExecutor()
    @Volatile private var file: File? = null

    /** Loads the saved journal; call once when the app starts. */
    @Synchronized
    fun init(c: Context) {
        if (file != null) return
        val f = File(c.applicationContext.filesDir, "journal.txt")
        file = f
        val saved = try { if (f.exists()) f.readLines(Charsets.UTF_8).takeLast(400) else emptyList() } catch (e: Exception) { emptyList() }
        val now = lines.toList()
        lines.clear()
        lines.addAll(saved)
        lines.addAll(now)
        while (lines.size > 400) lines.removeFirst()
    }

    @Synchronized
    fun add(text: String) {
        val line = fmt.format(Date()) + "  " + text.take(600).replace('\n', ' ')
        lines.addLast(line)
        while (lines.size > 400) lines.removeFirst()
        val f = file ?: return
        writer.execute {
            try {
                f.appendText(line + "\n", Charsets.UTF_8)
                if (f.length() > 400_000) f.writeText(f.readLines(Charsets.UTF_8).takeLast(400).joinToString("\n", postfix = "\n"), Charsets.UTF_8)
            } catch (_: Exception) {
            }
        }
    }

    @Synchronized
    fun text(): String = lines.joinToString("\n")

    @Synchronized
    fun clear() {
        lines.clear()
        val f = file ?: return
        writer.execute { try { f.delete() } catch (_: Exception) {} }
    }
}
