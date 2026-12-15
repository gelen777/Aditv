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

    /** Normal answers that only contain the word "error" / «ошибка» with an empty value. */
    private val notProblem = Regex("\"externalError\":\"\"|ошибка=null|ошибка=$|\"error\":\"\"")

    fun isProblem(line: String) = problem.containsMatchIn(line.replace(notProblem, ""))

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
    /** Phone + TV journal in one text, problems first. Run off the main thread. */
    private fun allText(): String {
        val phone = phoneText()
        val tv = tvText()
        val sb = StringBuilder()
        sb.append("PultTV телефон ${BuildConfig.VERSION_NAME}, Android ${Build.VERSION.SDK_INT}, ${Build.MODEL}\n")
        sb.append("ТВ: версия ${AppState.tvVersion}, Android ${AppState.tvSdk}, плеер на ТВ: ${AppState.tvPlayer}\n")
        sb.append("Сохранено: ${SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.US).format(Date())}\n\n")
        val errors = phone.lines().filter { isProblem(it) }.map { "телефон  $it" } +
            tv.lines().filter { isProblem(it) }.map { "ТВ       $it" }
        sb.append("=== ОШИБКИ (${errors.size}) ===\n")
        sb.append(if (errors.isEmpty()) "нет" else errors.joinToString("\n"))
        sb.append("\n\n=== ТЕЛЕФОН ===\n").append(phone)
        sb.append("\n\n=== ТВ ===\n").append(tv).append("\n")
        return sb.toString()
    }

    fun copyAll(c: Context) {
        val text = allText()
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            val cm = c.getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(ClipData.newPlainText("PultTV журнал", text))
            AppState.message = "Журнал скопирован — вставьте его в чат"
        }
    }

    /**
     * Saves the whole journal (phone + TV) as one .txt file: into «Загрузки» (Android 10+)
     * and opens «Отправить», so the file can go straight to a chat. Run off the main thread.
     */
    fun saveFile(c: Context) {
        val text = allText()
        val name = "PultTV-журнал-" + SimpleDateFormat("yyyy-MM-dd_HH-mm", Locale.US).format(Date()) + ".txt"
        val bytes = text.toByteArray(Charsets.UTF_8)
        var where = ""
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                val v = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS + "/PultTV")
                }
                val uri = c.contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, v)
                if (uri != null) {
                    c.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                    where = "Загрузки/PultTV/$name"
                }
            } catch (e: Exception) {
                add("журнал не сохранился в «Загрузки»: ${e.message}")
            }
        }
        val dir = File(c.cacheDir, "journal").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
        val f = File(dir, name)
        f.writeBytes(bytes)
        val shareUri = androidx.core.content.FileProvider.getUriForFile(c, c.packageName + ".files", f)
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            AppState.message = if (where.isNotEmpty()) "Журнал сохранён: $where" else "Журнал готов — выберите, куда отправить"
            val send = android.content.Intent(android.content.Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(android.content.Intent.EXTRA_STREAM, shareUri)
                .putExtra(android.content.Intent.EXTRA_SUBJECT, name)
                .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            send.clipData = ClipData.newRawUri(name, shareUri)
            try {
                c.startActivity(
                    android.content.Intent.createChooser(send, "Отправить журнал").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: Exception) {
            }
        }
    }
}
