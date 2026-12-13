package kg.pult.phone

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/** Short in-memory journal of what the phone did and what the TV answered, to copy for the developer. */
object PultLog {
    private val lines = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Synchronized
    fun add(text: String) {
        lines.addLast(fmt.format(Date()) + "  " + text.take(600))
        while (lines.size > 250) lines.removeFirst()
    }

    @Synchronized
    fun phoneText(): String = lines.joinToString("\n")

    /** Phone journal + TV journal, copied to the clipboard. Run off the main thread. */
    fun copyAll(c: Context) {
        val sb = StringBuilder()
        sb.append("PultTV телефон ${BuildConfig.VERSION_NAME}, Android ${Build.VERSION.SDK_INT}, ${Build.MODEL}\n")
        sb.append("ТВ: версия ${AppState.tvVersion}, Android ${AppState.tvSdk}, плеер на ТВ: ${AppState.tvPlayer}\n\n")
        sb.append("=== ТЕЛЕФОН ===\n").append(phoneText()).append("\n\n=== ТВ ===\n")
        val client = AppState.client
        sb.append(
            if (client == null) "ТВ не подключён"
            else try { client.get("/log").optString("log").ifBlank { "(пусто)" } } catch (e: Exception) { "ТВ не ответил: ${e.message}" }
        )
        val text = sb.toString()
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            val cm = c.getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(ClipData.newPlainText("PultTV журнал", text))
            AppState.message = "Журнал скопирован — вставьте его в чат"
        }
    }
}
