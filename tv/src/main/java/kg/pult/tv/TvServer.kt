package kg.pult.tv

import android.content.Context
import android.media.AudioManager
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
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
            TvLog.init(app)
            val s = TvServer(app)
            try {
                s.start(60_000, false)
                instance = s
                Installer.listenForInstalls(app)
                Adb.ensure(app)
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
        TvLog.add("ОШИБКА ${session.uri}: ${e.message ?: e}")
        error(Response.Status.INTERNAL_ERROR, e.message ?: e.toString())
    }

    private fun route(s: IHTTPSession): Response {
        val p: Map<String, String> = s.parameters.mapValues { it.value.firstOrNull() ?: "" }
        return when (s.uri) {
            "/info" -> ok(
                JSONObject()
                    .put("justPlayer", ExternalPlayer.isInstalled(ctx, ExternalPlayer.JUST_PLAYER))
                    .put("sdk", Build.VERSION.SDK_INT)
                    .put("app", "PultTV")
                    .put("version", 1)
                    .put("versionCode", BuildConfig.VERSION_CODE)
                    .put("versionName", BuildConfig.VERSION_NAME)
                    .put("name", deviceName(ctx))
                    .put("accessibility", RemoteAccessibilityService.instance != null)
                    .put("adb", Adb.ready)
            )

            "/installjust" -> {
                if (ExternalPlayer.isInstalled(ctx, ExternalPlayer.JUST_PLAYER)) return ok(JSONObject().put("installed", true))
                JustPlayerInstaller.installInBackground(ctx)
                ok(JSONObject().put("seq", Installer.seq))
            }

            "/log" -> {
                if (p["clear"] == "1") TvLog.clear()
                ok(JSONObject().put("log", TvLog.text()))
            }

            "/play" -> {
                val url = p["url"].orEmpty()
                TvLog.add("/play плеер=${p["player"]} тип=${p["mime"]} адрес=$url")
                if (url.isBlank()) return error(Response.Status.BAD_REQUEST, "Нет ссылки на видео")
                val player = PlayerPref.effective(ctx, p["player"].orEmpty())
                // Continue from the place where the user stopped (history on the phone).
                val pos = p["pos"]?.toLongOrNull()?.coerceAtLeast(0) ?: 0L
                val justInstalled = ExternalPlayer.isInstalled(ctx, ExternalPlayer.JUST_PLAYER)
                val count = try { org.json.JSONArray(p["list"].orEmpty().ifBlank { "[]" }).length() } catch (e: Exception) { 0 }
                if (count > 1) {
                    // A series: one screen on the TV with all episodes, the same player for each one.
                    val sp = when {
                        player == "just" && justInstalled -> "just"
                        player == "ask" -> "ask"
                        else -> "pultv"
                    }
                    SeriesActivity.start(ctx, p["list"].orEmpty(), p["start"]?.toIntOrNull() ?: 0, sp, p["headers"], p["mime"], pos)
                    TvLog.add("сериал: серий $count, плеер $sp")
                    return ok(
                        JSONObject().put("player", sp).put("series", true)
                            .put("justMissing", player == "just" && !justInstalled)
                    )
                }
                val external = player != "" && player != "pultv" &&
                    ExternalPlayer.open(ctx, player, url, p["title"], p["headers"], p["mime"], pos)
                TvLog.add("внешний плеер открыт=$external, Just Player установлен=$justInstalled" + (ExternalPlayer.lastError?.let { ", ошибка: $it" } ?: ""))
                if (!external) PlayerActivity.start(ctx, url, p["title"], p["headers"], p["mime"], p["list"], p["start"]?.toIntOrNull() ?: 0, pos)
                ok(
                    JSONObject().put("player", if (external) player else "pultv")
                        .put("justMissing", player == "just" && !justInstalled)
                        .put("externalError", ExternalPlayer.lastError.orEmpty())
                )
            }

            "/mirror/start" -> {
                MirrorActivity.start(ctx)
                ok()
            }

            "/adb/connect" -> {
                Adb.connectInBackground(ctx)
                ok(JSONObject().put("status", Adb.status))
            }

            "/mirror/crop" -> {
                val v = listOf("l", "t", "r", "b").map { p[it]?.toFloatOrNull() }
                val c = if (v.any { it == null }) null else v.map { it!!.coerceIn(0f, 1f) }.toFloatArray()
                val a = MirrorActivity.active
                if (a != null) a.setCrop(c)
                else ctx.getSharedPreferences("pult", Context.MODE_PRIVATE).edit().apply {
                    if (c == null) remove("mirrorCrop") else putString("mirrorCrop", c.joinToString(","))
                }.apply()
                ok()
            }

            "/mirror/mode" -> {
                val m = p["m"].orEmpty().takeIf { it in setOf("fit", "fill", "stretch") }
                    ?: return error(Response.Status.BAD_REQUEST, "fit | fill | stretch")
                val a = MirrorActivity.active
                if (a != null) a.setMode(m)
                else ctx.getSharedPreferences("pult", Context.MODE_PRIVATE).edit().putString("mirrorMode", m).apply()
                ok()
            }

            "/mouse" -> {
                val svc = RemoteAccessibilityService.instance ?: return needAccessibility()
                svc.mouseMove(p["dx"]?.toFloatOrNull() ?: 0f, p["dy"]?.toFloatOrNull() ?: 0f)
                ok()
            }

            "/mouse/click" -> {
                val svc = RemoteAccessibilityService.instance ?: return needAccessibility()
                val pos = svc.cursorPos()
                val long = p["long"] == "1"
                // ADB tap is the most reliable click; gesture is the fallback.
                if (pos != null && (if (long) Adb.longTap(pos.first, pos.second) else Adb.tap(pos.first, pos.second))) ok()
                else if (svc.mouseClick(long)) ok()
                else error(Response.Status.CONFLICT, "Сначала проведите пальцем по тачпаду, чтобы появился курсор")
            }

            "/mouse/scroll" -> {
                val svc = RemoteAccessibilityService.instance ?: return needAccessibility()
                svc.mouseScroll(p["dy"]?.toFloatOrNull() ?: 0f)
                ok()
            }

            "/apps" -> ok(JSONObject().put("apps", TvApps.list(ctx)))

            "/appicon" -> {
                val png = TvApps.iconPng(ctx, p["pkg"].orEmpty())
                val r = newFixedLengthResponse(Response.Status.OK, "image/png", java.io.ByteArrayInputStream(png), png.size.toLong())
                r.addHeader("Cache-Control", "max-age=86400")
                r
            }

            "/launch" -> {
                TvApps.launch(ctx, p["pkg"].orEmpty())
                ok()
            }

            "/uninstall" -> {
                TvApps.uninstall(ctx, p["pkg"].orEmpty())
                ok()
            }

            "/open" -> {
                val url = p["url"].orEmpty()
                if (!url.startsWith("http")) return error(Response.Status.BAD_REQUEST, "Нужна ссылка http(s)://")
                TvApps.openLink(ctx, url)
                ok()
            }

            "/image" -> {
                val urls = p["urls"].orEmpty().split('\n').map { it.trim() }.filter { it.startsWith("http") }
                if (urls.isEmpty()) return error(Response.Status.BAD_REQUEST, "Нет фото")
                ImageActivity.start(ctx, urls)
                ok()
            }

            "/cmd" -> {
                PlayerControl.command(p["c"].orEmpty(), p["ms"]?.toLongOrNull())
                ok()
            }

            "/status" -> ok(
                PlayerControl.status()
                    .put("seriesIndex", SeriesActivity.index)
                    .put("seriesCount", if (SeriesActivity.isOpen) SeriesActivity.count else 0)
            )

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
                    Storage.Kind.MEDIA -> PlayerPref.playFile(ctx, f)
                    Storage.Kind.APK -> {
                        Installer.installFile(ctx, f)
                        return ok(JSONObject().put("seq", Installer.seq).put("install", true))
                    }
                    Storage.Kind.OTHER -> Storage.openWithOtherApp(ctx, f)
                }
                ok()
            }

            "/apk" -> {
                val group = safeGroup(p["group"].orEmpty())
                val name = Storage.safeName(p["name"].orEmpty().ifBlank { "part.apk" })
                if (name == "part0.apk") {
                    // New install: clear old leftovers.
                    Installer.apkDir(ctx).listFiles()?.forEach { if (it.name != group) it.deleteRecursively() }
                }
                receiveBody(s, File(File(Installer.apkDir(ctx), group), name))
                ok()
            }

            "/apk/install" -> {
                val group = safeGroup(p["group"].orEmpty())
                val dir = File(Installer.apkDir(ctx), group)
                val files = dir.listFiles()?.filter { it.isFile && !it.name.endsWith(".part") }?.sortedBy { it.name }
                if (files.isNullOrEmpty()) return error(Response.Status.NOT_FOUND, "APK не получен")
                if (files.size == 1) Installer.installFile(ctx, files[0])
                else Installer.install(ctx, files, deleteAfter = true)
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
                            Installer.installFile(ctx, f)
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
        // Photos on screen: left / right switch photos.
        ImageActivity.active?.let { img ->
            when (k) {
                "left", "prev", "rew" -> { img.prev(); return ok() }
                "right", "next", "fwd" -> { img.next(); return ok() }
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
        // Media buttons: our player if it is open, otherwise any app playing (YouTube, Netflix…).
        val media = mapOf(
            "playpause" to KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            "next" to KeyEvent.KEYCODE_MEDIA_NEXT,
            "prev" to KeyEvent.KEYCODE_MEDIA_PREVIOUS,
            "fwd" to KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
            "rew" to KeyEvent.KEYCODE_MEDIA_REWIND,
            "stop" to KeyEvent.KEYCODE_MEDIA_STOP
        )
        media[k]?.let { code ->
            if (PlayerControl.isActive) {
                PlayerControl.command(k, null)
            } else {
                TvApps.mediaKey(ctx, code)
            }
            return ok()
        }
        // Full remote (ADB): real key presses — work in every app.
        val code = when (k) {
            "up" -> 19; "down" -> 20; "left" -> 21; "right" -> 22; "ok" -> 23
            "back" -> 4; "home" -> 3; "recents" -> 187; "enter" -> 66; "menu" -> 82
            "settings" -> 176; "notifications" -> 83; "power" -> 26; "sleep" -> 223
            else -> -1
        }
        if (code > 0 && Adb.key(code)) return ok()
        Adb.ensure(ctx)
        Adb.fixAccessibility(ctx)
        val svc = RemoteAccessibilityService.instance ?: return needAccessibility()
        return if (svc.key(k)) ok()
        else error(
            Response.Status.CONFLICT,
            "Кнопка не сработала: на экране ТВ нечего выбрать. Включите «Полный пульт (ADB)» — он нажимает настоящие кнопки во всех приложениях"
        )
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
