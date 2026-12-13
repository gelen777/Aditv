package kg.pult.tv

import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/** Short journal of what the TV received and did; the phone can copy it for the developer. */
object TvLog {
    private val lines = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Synchronized
    fun add(text: String) {
        lines.addLast(fmt.format(Date()) + "  " + text.take(600))
        while (lines.size > 150) lines.removeFirst()
    }

    @Synchronized
    fun text(): String = lines.joinToString("\n")
}
