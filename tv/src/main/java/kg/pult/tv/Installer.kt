package kg.pult.tv

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.widget.Toast
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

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
        if (Build.VERSION.SDK_INT >= 26) c.packageManager.canRequestPackageInstalls()
        else try {
            @Suppress("DEPRECATION")
            android.provider.Settings.Secure.getInt(c.contentResolver, android.provider.Settings.Secure.INSTALL_NON_MARKET_APPS, 0) == 1
        } catch (e: Exception) { true }

    /** Folder for APKs waiting to be installed (readable by the Android installer). */
    fun apkDir(c: Context): File {
        val d = c.getExternalFilesDir("apk") ?: File(c.cacheDir, "apk")
        d.mkdirs()
        return d
    }

    @Volatile private var expectedPkg: String? = null
    private var listening = false

    /** Knows when Android has finished installing (new app appears in the system). */
    @Synchronized
    fun listenForInstalls(c: Context) {
        if (listening) return
        listening = true
        val f = android.content.IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        val r = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, i: Intent) {
                val pkg = i.data?.schemeSpecificPart ?: return
                if (i.action == Intent.ACTION_PACKAGE_ADDED && i.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return
                val exp = expectedPkg
                if (state == State.CONFIRM && (exp == null || exp == pkg)) {
                    expectedPkg = null
                    pendingConfirm = null
                    set(State.DONE, "Приложение установлено ✓")
                }
            }
        }
        androidx.core.content.ContextCompat.registerReceiver(
            c.applicationContext, r, f, androidx.core.content.ContextCompat.RECEIVER_EXPORTED
        )
    }

    /**
     * Installs one APK with the standard Android install window — the same way a file manager does.
     * This is the most compatible way on TV boxes (old Android versions included).
     */
    fun installFile(c: Context, apk: File) {
        if (Adb.ready && installViaAdb(listOf(apk))) return
        listenForInstalls(c)
        seq++
        expectedPkg = try {
            c.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)?.packageName
        } catch (e: Exception) { null }
        if (expectedPkg == null) {
            set(State.ERROR, "Файл повреждён или это не APK")
            return
        }
        val uri = if (Build.VERSION.SDK_INT >= 24) {
            androidx.core.content.FileProvider.getUriForFile(c, c.packageName + ".files", apk)
        } else {
            android.net.Uri.fromFile(apk)
        }
        @Suppress("DEPRECATION")
        val i = Intent(Intent.ACTION_INSTALL_PACKAGE)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
        pendingConfirm = Intent(i).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val shown = showConfirm(c)
        val hint = if (!canInstall(c))
            " Если Android скажет, что установка запрещена — откройте «Настройки» в окне и разрешите PultTV (или «Неизвестные источники»)."
        else ""
        set(
            State.CONFIRM,
            if (shown) "На ТВ открыто окно установки — выберите «Установить» стрелками и нажмите OK.$hint"
            else "Откройте PultTV на ТВ и нажмите «Подтвердить установку».$hint"
        )
    }

    /** Install sessions being filled directly from the network: group -> session id. */
    private val groups = ConcurrentHashMap<String, Int>()
    @Volatile private var commitAt = 0L

    fun hasGroup(group: String) = groups.containsKey(group)

    /** Writes one APK part from the network straight into the install session. */
    fun writePart(c: Context, group: String, name: String, len: Long, input: InputStream) {
        val pi = c.packageManager.packageInstaller
        val id = groups.getOrPut(group) {
            seq++
            pendingConfirm = null
            set(State.WORKING, "Получаю приложение…")
            pi.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL))
        }
        try {
            pi.openSession(id).use { session ->
                session.openWrite(name, 0, len).use { out ->
                    val buf = ByteArray(256 * 1024)
                    var left = len
                    while (left > 0) {
                        val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                        if (n < 0) throw EOFException("Передача прервалась")
                        out.write(buf, 0, n)
                        left -= n
                    }
                    session.fsync(out)
                }
            }
        } catch (e: Exception) {
            groups.remove(group)
            try { pi.abandonSession(id) } catch (_: Exception) {}
            set(State.ERROR, "Ошибка приёма: ${e.message}")
            throw e
        }
    }

    fun commitGroup(c: Context, group: String) {
        val id = groups.remove(group) ?: throw IllegalStateException("APK не получен")
        val pi = c.packageManager.packageInstaller
        try {
            pi.openSession(id).use { commit(c, it, id) }
            set(State.WORKING, "Android проверяет приложение…")
        } catch (e: Exception) {
            try { pi.abandonSession(id) } catch (_: Exception) {}
            set(State.ERROR, "Ошибка: ${e.message}")
            throw e
        }
    }

    private fun commit(c: Context, session: PackageInstaller.Session, id: Int) {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
        val pending = PendingIntent.getBroadcast(
            c, id, Intent(c, InstallReceiver::class.java).setPackage(c.packageName), flags
        )
        commitAt = System.currentTimeMillis()
        session.commit(pending.intentSender)
    }

    /** Seconds since the install was handed to Android. */
    fun secondsSinceCommit(): Long = if (commitAt == 0L) 0 else (System.currentTimeMillis() - commitAt) / 1000

    fun set(s: State, msg: String) {
        state = s
        lastMessage = msg
    }

    /** Silent install through the full remote (ADB): no confirmation window needed. */
    private fun installViaAdb(apks: List<File>): Boolean {
        seq++
        pendingConfirm = null
        set(State.WORKING, "Устанавливаю…")
        return try {
            val started = System.currentTimeMillis()
            val out = Adb.install(apks.map { it.absolutePath }).trim()
            val sec = (System.currentTimeMillis() - started) / 1000
            if (out.contains("Success")) {
                set(State.DONE, "Приложение установлено ✓ ($sec с)")
            } else {
                val reason = when {
                    out.contains("INCOMPATIBLE") || out.contains("NO_MATCHING_ABIS") -> "не подходит для этого ТВ (другой процессор)"
                    out.contains("UPDATE_INCOMPATIBLE") || out.contains("SIGNATURE") -> "уже есть версия с другой подписью — удалите старую"
                    out.contains("INSUFFICIENT_STORAGE") -> "не хватает места"
                    out.contains("OLDER_SDK") -> "нужна более новая версия Android"
                    else -> out.take(150)
                }
                set(State.ERROR, "Не установлено: $reason")
            }
            true
        } catch (e: Exception) {
            false // fall back to the normal install window
        }
    }

    fun install(c: Context, apks: List<File>, deleteAfter: Boolean) {
        if (Adb.ready && installViaAdb(apks)) {
            if (deleteAfter) apks.firstOrNull()?.parentFile?.deleteRecursively()
            return
        }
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
                commit(c, session, id)
            }
            set(State.WORKING, "Android проверяет приложение…")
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
                val sec = Installer.secondsSinceCommit()
                Installer.set(Installer.State.DONE, "Приложение установлено ✓" + if (sec > 0) " (Android устанавливал $sec с)" else "")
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
