package kg.pult.tv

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
 *
 * Android does not let a background app open windows, so the confirmation window is opened
 * through the accessibility service (allowed) and is also kept as a button on PultTV's home screen.
 */
object Installer {
    enum class State { IDLE, WORKING, CONFIRM, DONE, ERROR }

    @Volatile var state: State = State.IDLE
    @Volatile var lastMessage: String = ""
    /** Increases with every install, so the phone can tell old results from new ones. */
    @Volatile var seq: Int = 0
    /** System confirmation window waiting to be shown (if it could not be opened automatically). */
    @Volatile var pendingConfirm: Intent? = null

    fun canInstall(c: Context): Boolean =
        Build.VERSION.SDK_INT < 26 || c.packageManager.canRequestPackageInstalls()

    fun set(s: State, msg: String) {
        state = s
        lastMessage = msg
    }

    fun install(c: Context, apks: List<File>, deleteAfter: Boolean) {
        seq++
        pendingConfirm = null
        set(State.WORKING, "Готовлю установку…")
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
            set(State.WORKING, "Проверяю приложение…")
        } catch (e: Exception) {
            try { pi.abandonSession(id) } catch (_: Exception) {}
            set(State.ERROR, "Ошибка: ${e.message}")
            throw e
        } finally {
            if (deleteAfter) apks.firstOrNull()?.parentFile?.deleteRecursively()
        }
    }

    /** Opens the system "Install?" window. Returns false if Android may have blocked it. */
    fun showConfirm(c: Context): Boolean {
        val i = pendingConfirm ?: return false
        val acc = RemoteAccessibilityService.instance
        return try {
            // Starting from the accessibility service is allowed even when PultTV is in the background.
            (acc ?: c).startActivity(Intent(i).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            acc != null || PlayerControl.isForeground || MainActivityState.visible
        } catch (e: Exception) {
            false
        }
    }
}

/** Whether PultTV's home screen is on the TV right now (then opening windows is allowed). */
object MainActivityState {
    @Volatile var visible = false
}

class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -999)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                Installer.pendingConfirm = confirm
                val shown = confirm != null && Installer.showConfirm(c)
                val hint = if (!Installer.canInstall(c))
                    " В окне откройте «Настройки» и разрешите установку для PultTV, затем нажмите «Назад»."
                else ""
                Installer.set(
                    Installer.State.CONFIRM,
                    if (shown) "На ТВ открыто окно установки — нажмите «Установить» (стрелки и OK).$hint"
                    else "Android не дал открыть окно установки. Откройте PultTV на ТВ и нажмите «Подтвердить установку».$hint"
                )
            }

            PackageInstaller.STATUS_SUCCESS -> {
                Installer.pendingConfirm = null
                Installer.set(Installer.State.DONE, "Приложение установлено ✓")
                Toast.makeText(c, "Приложение установлено", Toast.LENGTH_LONG).show()
            }

            else -> {
                Installer.pendingConfirm = null
                val raw = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
                val why = when (status) {
                    PackageInstaller.STATUS_FAILURE_ABORTED -> "установка отменена"
                    PackageInstaller.STATUS_FAILURE_BLOCKED -> "установка заблокирована системой ТВ"
                    PackageInstaller.STATUS_FAILURE_CONFLICT -> "на ТВ уже есть это приложение с другой подписью — удалите старое и повторите"
                    PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "приложение не подходит для этого ТВ (другой процессор или слишком старая версия Android)"
                    PackageInstaller.STATUS_FAILURE_INVALID -> "файл повреждён или это не APK"
                    PackageInstaller.STATUS_FAILURE_STORAGE -> "не хватает места на ТВ"
                    else -> "ошибка"
                }
                val msg = "Не установлено: $why" + if (raw.isNotBlank()) " ($raw)" else ""
                Installer.set(Installer.State.ERROR, msg)
                Toast.makeText(c, msg, Toast.LENGTH_LONG).show()
            }
        }
    }
}
