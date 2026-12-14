package kg.pult.phone

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Journal of what the phone did and what the TV answered. Kept in a file, so it survives restarts
 * and crashes; it can be viewed in the app (⋮ → Журнал) and copied for the developer.
 */
object PultLog {
    private val lines = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("dd.MM HH:mm:ss", Locale.US)
    private val writer = Executors.newSingleThreadExecutor()
    @Volatile private var file: File? = null
    private const val MAX = 600

    /** Words that mark a problem: such lines are shown in red and kept by the «Только ошибки» filter. */
    private val problem = Regex(
        "ошибк|не отвеча|не удал|не принял|не открыл|не получ|не загруз|не прочит|прервал|оборвал|сбой|упал|исключени|" +
            "error|exception|failed|refused|timeout|timed out|No Activity|\\b40[0-9]\\b|\\b50[0-9]\\b",
        RegexOption.IGNORE_CASE
    )

    fun isProblem(line: String) = problem.containsMatchIn(line)

    /** Loads the saved journal; called once when the app starts. */
    @Synchronized
    fun init(c: Context) {
        if (file != null) return
        val f = File(c.applicationContext.filesDir, "journal.txt")
        file = f
        val saved = try { if (f.exists()) f.readLines(Charsets.UTF_8).takeLast(MAX) else emptyList() } catch (e: Exception) { emptyList() }
        val now = lines.toList()
        lines.clear()
        lines.addAll(saved)
        lines.addAll(now)
        while (lines.size > MAX) lines.removeFirst()
    }

    @Synchronized
    fun add(text: String) {
        val line = fmt.format(Date()) + "  " + text.take(600).replace('\n', ' ')
        lines.addLast(line)
        while (lines.size > MAX) lines.removeFirst()
        val f = file ?: return
        writer.execute {
            try {
                f.appendText(line + "\n", Charsets.UTF_8)
                if (f.length() > 600_000) f.writeText(f.readLines(Charsets.UTF_8).takeLast(MAX).joinToString("\n", postfix = "\n"), Charsets.UTF_8)
            } catch (_: Exception) {
            }
        }
    }

    @Synchronized
    fun clear() {
        lines.clear()
        val f = file ?: return
        writer.execute { try { f.delete() } catch (_: Exception) {} }
    }

    /** TV journal (run off the main thread). */
    fun tvText(clear: Boolean = false): String {
        val client = AppState.client ?: return "ТВ не подключён"
        return try {
            client.get("/log", if (clear) mapOf("clear" to "1") else emptyMap()).optString("log").ifBlank { "(пусто)" }
        } catch (e: Exception) { "ТВ не ответил: ${e.message}" }
    }

    @Synchronized
    fun phoneText(): String = lines.joinToString("\n")

    /** Phone journal + TV journal, copied to the clipboard. Run off the main thread. */
    fun copyAll(c: Context) {
        val sb = StringBuilder()
        sb.append("PultTV телефон ${BuildConfig.VERSION_NAME}, Android ${Build.VERSION.SDK_INT}, ${Build.MODEL}\n")
        sb.append("ТВ: версия ${AppState.tvVersion}, Android ${AppState.tvSdk}, плеер на ТВ: ${AppState.tvPlayer}\n\n")
        sb.append("=== ТЕЛЕФОН ===\n").append(phoneText()).append("\n\n=== ТВ ===\n")
        sb.append(tvText())
        val text = sb.toString()
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            val cm = c.getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(ClipData.newPlainText("PultTV журнал", text))
            AppState.message = "Журнал скопирован — вставьте его в чат"
        }
    }
}
