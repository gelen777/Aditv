package kg.pult.phone

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.widget.Toast
import java.io.File

/**
 * Installs one APK or a set of split APKs (base + config parts) using PackageInstaller.
 * Android always asks the user to confirm on the TV; the phone remote can press "Install".
 */
object Installer {
    @Volatile
    var lastMessage: String = ""

    fun canInstall(c: Context): Boolean =
        Build.VERSION.SDK_INT < 26 || c.packageManager.canRequestPackageInstalls()

    fun install(c: Context, apks: List<File>, deleteAfter: Boolean) {
        lastMessage = "Готовлю установку…"
        val pi = c.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        val id = pi.createSession(params)
        try {
            pi.openSession(id).use { session ->
                apks.forEachIndexed { i, f ->
                    f.inputStream().use { input ->
                        session.openWrite("part$i.apk", 0, f.length()).use { out ->
                            input.copyTo(out, 256 * 1024)
                            session.fsync(out)
                        }
                    }
                }
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                val pending = PendingIntent.getBroadcast(
                    c, id, Intent(c, InstallReceiver::class.java).setPackage(c.packageName), flags
                )
                session.commit(pending.intentSender)
            }
            lastMessage = "Подтвердите установку на экране ТВ"
        } catch (e: Exception) {
            try { pi.abandonSession(id) } catch (_: Exception) {}
            lastMessage = "Ошибка: ${e.message}"
            throw e
        } finally {
            if (deleteAfter) apks.firstOrNull()?.parentFile?.deleteRecursively()
        }
    }
}

class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -999)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    try {
                        c.startActivity(confirm)
                        Installer.lastMessage = "Подтвердите установку на экране ТВ"
                    } catch (e: Exception) {
                        Installer.lastMessage = "Откройте PultTV на ТВ и повторите установку"
                    }
                }
            }

            PackageInstaller.STATUS_SUCCESS -> {
                Installer.lastMessage = "Приложение установлено"
                Toast.makeText(c, "Приложение установлено", Toast.LENGTH_LONG).show()
            }

            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "неизвестная ошибка"
                Installer.lastMessage = "Ошибка установки: $msg"
                Toast.makeText(c, "Ошибка установки: $msg", Toast.LENGTH_LONG).show()
            }
        }
    }
}
