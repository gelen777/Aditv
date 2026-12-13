package kg.pult.tv

import android.content.Context
import android.media.AudioManager
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.provider.Settings
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface

object Proto {
    const val PORT = 8765
    const val SERVICE_TYPE = "_pulttv._tcp."
}

/**
 * HTTP server on the TV. The phone app sends every command here.
 */
class TvServer private constructor(private val ctx: Context) : NanoHTTPD(Proto.PORT) {

    companion object {
        private const val TAG = "PultTV"

        @Volatile
        private var instance: TvServer? = null
        private var nsdListener: NsdManager.RegistrationListener? = null

        @Synchronized
        fun ensureStarted(c: Context) {
            if (instance?.isAlive == true) return
            val app = c.applicationContext
            val s = TvServer(app)
            try {
                s.start(60_000, false)
                instance = s
                registerNsd(app)
            } catch (e: IOException) {
                Log.e(TAG, "Server start failed", e)
            }
        }

        fun deviceName(c: Context): String =
            Settings.Global.getString(c.contentResolver, "device_name")
                ?.takeIf { it.isNotBlank() } ?: Build.MODEL ?: "Android TV"

        private fun registerNsd(c: Context) {
            if (nsdListener != null) return
            val nsd = c.getSystemService(Context.NSD_SERVICE) as NsdManager
            val info = NsdServiceInfo().apply {
                serviceName = deviceName(c)
                serviceType = Proto.SERVICE_TYPE
                port = Proto.PORT
            }
            val l = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(si: NsdServiceInfo) {
                    Log.i(TAG, "NSD registered as ${si.serviceName}")
                }

                override fun onRegistrationFailed(si: NsdServiceInfo, code: Int) {
                    Log.w(TAG, "NSD registration failed $code")
                    nsdListener = null
                }

                override fun onServiceUnregistered(si: NsdServiceInfo) {}
                override fun onUnregistrationFailed(si: NsdServiceInfo, code: Int) {}
            }
            nsdListener = l
            try {
                nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
            } catch (e: Exception) {
                Log.w(TAG, "NSD error", e)
                nsdListener = null
            }
        }

        /** IPv4 address of the TV in the local network, for display. */
        fun localIp(): String? = try {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { it.isSiteLocalAddress }?.hostAddress
        } catch (e: Exception) {
            null
        }
    }

    override fun serve(session: IHTTPSession): Response = try {
        route(session)
    } catch (e: Exception) {
        Log.e(TAG, "Request failed: ${session.uri}", e)
        error(Response.Status.INTERNAL_ERROR, e.message ?: e.toString())
    }

    private fun route(s: IHTTPSession): Response {
        val p: Map<String, String> = s.parameters.mapValues { it.value.firstOrNull() ?: "" }
        return when (s.uri) {
            "/info" -> ok(
                JSONObject()
                    .put("app", "PultTV")
                    .put("version", 1)
                    .put("versionCode", BuildConfig.VERSION_CODE)
                    .put("versionName", BuildConfig.VERSION_NAME)
                    .put("name", deviceName(ctx))
                    .put("accessibility", RemoteAccessibilityService.instance != null)
            )

            "/play" -> {
                val url = p["url"].orEmpty()
                if (url.isBlank()) return error(Response.Status.BAD_REQUEST, "Нет ссылки на видео")
                PlayerActivity.start(ctx, url, p["title"])
                ok()
            }

            "/cmd" -> {
                PlayerControl.command(p["c"].orEmpty(), p["ms"]?.toLongOrNull())
                ok()
            }

            "/status" -> ok(PlayerControl.status())

            "/key" -> key(p["k"].orEmpty())

            "/text" -> {
                val svc = RemoteAccessibilityService.instance ?: return needAccessibility()
                if (svc.setText(p["t"].orEmpty())) ok()
                else error(Response.Status.CONFLICT, "На ТВ не выбрано поле для ввода текста")
            }

            "/upload" -> {
                val target = Storage.uniqueFile(ctx, p["name"].orEmpty())
                receiveBody(s, target)
                ok(JSONObject().put("name", target.name))
            }

            "/files" -> {
                val arr = JSONArray()
                Storage.list(ctx).forEach {
                    arr.put(JSONObject().put("name", it.name).put("size", it.length()).put("time", it.lastModified()))
                }
                ok(JSONObject().put("files", arr))
            }

            "/delete" -> {
                val f = Storage.find(ctx, p["name"].orEmpty())
                    ?: return error(Response.Status.NOT_FOUND, "Файл не найден")
                f.delete()
                ok()
            }

            "/openfile" -> {
                val f = Storage.find(ctx, p["name"].orEmpty())
                    ?: return error(Response.Status.NOT_FOUND, "Файл не найден")
                when (Storage.kind(f)) {
                    Storage.Kind.MEDIA -> PlayerActivity.start(ctx, Uri.fromFile(f).toString(), f.name)
                    Storage.Kind.APK -> {
                        Installer.install(ctx, listOf(f), deleteAfter = false)
                        return ok(JSONObject().put("seq", Installer.seq).put("install", true))
                    }
                    Storage.Kind.OTHER -> Storage.openWithOtherApp(ctx, f)
                }
                ok()
            }

            "/apk" -> {
                // The APK goes straight from Wi-Fi into the Android installer: no temporary copy on disk.
                val group = safeGroup(p["group"].orEmpty())
                val name = Storage.safeName(p["name"].orEmpty().ifBlank { "part.apk" })
                val len = s.headers["content-length"]?.toLongOrNull()
                    ?: return error(Response.Status.BAD_REQUEST, "Content-Length required")
                Installer.writePart(ctx, group, name, len, s.inputStream)
                ok()
            }

            "/apk/install" -> {
                val group = safeGroup(p["group"].orEmpty())
                if (!Installer.hasGroup(group)) return error(Response.Status.NOT_FOUND, "APK не получен")
                Installer.commitGroup(ctx, group)
                ok(JSONObject().put("canInstall", Installer.canInstall(ctx)).put("seq", Installer.seq))
            }

            "/update" -> {
                // Phone asked the TV to update itself from the internet.
                Thread {
                    try {
                        val r = Updater.check()
                        if (Updater.isNewer(r)) {
                            Installer.lastMessage = "Скачиваю обновление ${r.name}…"
                            val f = Updater.download(ctx, "PultTV-tv.apk")
                            Installer.install(ctx, listOf(f), deleteAfter = true)
                        } else {
                            Installer.lastMessage = "На ТВ уже последняя версия"
                        }
                    } catch (e: Exception) {
                        Installer.lastMessage = "Ошибка обновления: ${e.message}"
                    }
                }.start()
                ok()
            }

            "/installstatus" -> ok(
                JSONObject()
                    .put("seq", Installer.seq)
                    .put("state", Installer.state.name)
                    .put("message", Installer.lastMessage)
                    .put("pending", Installer.pendingConfirm != null)
            )

            "/confirm" -> {
                // Phone asks to show the pending "Install?" window again.
                if (Installer.pendingConfirm == null) return error(Response.Status.NOT_FOUND, "Нет установки, ожидающей подтверждения")
                if (Installer.showConfirm(ctx)) ok()
                else error(Response.Status.CONFLICT, "Откройте PultTV на ТВ и нажмите «Подтвердить установку»")
            }

            else -> error(Response.Status.NOT_FOUND, "Неизвестная команда")
        }
    }

    private fun key(k: String): Response {
        // Volume works without any special permission.
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        when (k) {
            "volup" -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI); return ok()
            }
            "voldown" -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI); return ok()
            }
            "mute" -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, AudioManager.FLAG_SHOW_UI); return ok()
            }
        }
        // When our player is on screen, OK / left / right control playback.
        if (PlayerControl.isForeground) {
            when (k) {
                "ok", "playpause" -> { PlayerControl.command("playpause", null); return ok() }
                "left" -> { PlayerControl.command("rew", null); return ok() }
                "right" -> { PlayerControl.command("fwd", null); return ok() }
                "up", "down" -> { PlayerControl.command("controls", null); return ok() }
            }
        }
        if (k == "playpause" && PlayerControl.isActive) {
            PlayerControl.command("playpause", null); return ok()
        }
        val svc = RemoteAccessibilityService.instance ?: return needAccessibility()
        return if (svc.key(k)) ok() else ok(JSONObject().put("ok", false))
    }

    private fun needAccessibility() = error(
        Response.Status.CONFLICT,
        "На ТВ включите службу: Настройки → Спец. возможности → PultTV"
    )

    private fun safeGroup(g: String): String =
        g.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(64).ifBlank { "default" }

    /** Reads the raw request body (PUT) straight to a file, without loading it into memory. */
    private fun receiveBody(s: IHTTPSession, target: File) {
        val len = s.headers["content-length"]?.toLongOrNull()
            ?: throw IOException("Content-Length required")
        val dir = target.parentFile ?: throw IOException("bad path")
        dir.mkdirs()
        val tmp = File(dir, target.name + ".part")
        val input = s.inputStream
        try {
            FileOutputStream(tmp).use { out ->
                val buf = ByteArray(256 * 1024)
                var left = len
                while (left > 0) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) throw EOFException("Передача прервалась")
                    out.write(buf, 0, n)
                    left -= n
                }
            }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) throw IOException("Не удалось сохранить файл")
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    private fun ok(o: JSONObject = JSONObject()): Response {
        if (!o.has("ok")) o.put("ok", true)
        return newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", o.toString())
    }

    private fun error(st: Response.Status, msg: String): Response =
        newFixedLengthResponse(
            st, "application/json; charset=utf-8",
            JSONObject().put("ok", false).put("error", msg).toString()
        )
}
