package kg.pult.phone

import android.app.Application
import android.content.Context

/** Saves the reason of a crash so the app can show it next time (to send it to the developer). */
class PultApp : Application() {
    override fun onCreate() {
        super.onCreate()
        PultLog.init(this)
        History.init(this)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                val trace = android.util.Log.getStackTraceString(e).lines().take(25).joinToString("\n")
                getSharedPreferences("crash", Context.MODE_PRIVATE).edit()
                    .putString("text", "PultTV ${BuildConfig.VERSION_NAME}, поток ${t.name}\n$trace")
                    .commit()
                PultLog.add("СБОЙ приложения: ${trace.lines().take(4).joinToString(" | ")}")
            } catch (_: Exception) {
            }
            previous?.uncaughtException(t, e)
        }
    }
}
