package kg.pult.tv

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.media.AudioManager
import android.net.Uri
import android.os.SystemClock
import android.view.KeyEvent
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/**
 * Opens windows on the TV. Android blocks background apps from opening windows,
 * so we start them from the accessibility service when it is on (that is allowed).
 */
object Ui {
    fun start(c: Context, intent: Intent) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val acc = RemoteAccessibilityService.instance
        (acc ?: c).startActivity(intent)
    }
}

/** Apps installed on the TV: list, icons, launch, uninstall. */
object TvApps {

    fun list(c: Context): JSONArray {
        val pm = c.packageManager
        val seen = LinkedHashMap<String, ApplicationInfo>()
        for (cat in listOf(Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER)) {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(cat), 0).forEach {
                val ai = it.activityInfo.applicationInfo
                if (ai.packageName != c.packageName && !seen.containsKey(ai.packageName)) seen[ai.packageName] = ai
            }
        }
        val arr = JSONArray()
        seen.values
            .map { it to it.loadLabel(pm).toString() }
            .sortedBy { it.second.lowercase() }
            .forEach { (ai, label) ->
                val system = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                    (ai.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
                arr.put(JSONObject().put("pkg", ai.packageName).put("label", label).put("system", system))
            }
        return arr
    }

    fun iconPng(c: Context, pkg: String): ByteArray {
        val d = c.packageManager.getApplicationIcon(pkg)
        val size = 128
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        d.setBounds(0, 0, size, size)
        d.draw(canvas)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        bmp.recycle()
        return out.toByteArray()
    }

    fun launch(c: Context, pkg: String) {
        val pm = c.packageManager
        val i = pm.getLeanbackLaunchIntentForPackage(pkg) ?: pm.getLaunchIntentForPackage(pkg)
            ?: throw IllegalStateException("Это приложение нельзя запустить")
        Ui.start(c, i)
    }

    fun uninstall(c: Context, pkg: String) {
        Ui.start(c, Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg")))
    }

    /** Opens a web link on the TV: YouTube links go to the YouTube app, others to a browser. */
    fun openLink(c: Context, url: String) {
        try {
            Ui.start(c, Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: ActivityNotFoundException) {
            throw IllegalStateException("На ТВ нет приложения, которое умеет открыть эту ссылку")
        }
    }

    /** Media buttons (play/pause, next…) for any app playing on the TV: YouTube, Netflix, etc. */
    fun mediaKey(c: Context, code: Int) {
        val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val t = SystemClock.uptimeMillis()
        am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0))
        am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0))
    }
}

/** Opens a video in another player app on the TV (Just Player by default). */
/** Which player the TV uses for video, chosen on the TV itself: "auto" = as the phone asks. */
object PlayerPref {
    val modes = listOf("auto", "just", "ask", "pultv")

    fun get(c: Context): String =
        c.getSharedPreferences("pult", Context.MODE_PRIVATE).getString("player", "auto").orEmpty().takeIf { it in modes } ?: "auto"

    fun cycle(c: Context): String {
        val next = modes[(modes.indexOf(get(c)) + 1) % modes.size]
        c.getSharedPreferences("pult", Context.MODE_PRIVATE).edit().putString("player", next).apply()
        return next
    }

    fun label(m: String) = when (m) {
        "just" -> "всегда Just Player"
        "ask" -> "всегда спрашивать"
        "pultv" -> "встроенный PultTV"
        else -> "как просит телефон"
    }

    /** The player to use: the TV's own choice wins, otherwise what the phone asked for. */
    fun effective(c: Context, fromPhone: String): String = get(c).let { if (it == "auto") fromPhone else it }

    /** A video file stored on the TV. */
    fun playFile(c: Context, f: java.io.File) {
        val mode = get(c)
        if (mode == "just" || mode == "ask") {
            val uri = androidx.core.content.FileProvider.getUriForFile(c, c.packageName + ".files", f)
            if (ExternalPlayer.open(c, mode, uri.toString(), f.name, null, Storage.mime(f))) return
        }
        PlayerActivity.start(c, Uri.fromFile(f).toString(), f.name)
    }
}

/** Puts Just Player on the TV straight from its official GitHub releases (no Google Play needed). */
object JustPlayerInstaller {
    @Volatile var busy = false

    fun installInBackground(c: Context) {
        if (busy) return
        busy = true
        Thread({
            try {
                Installer.lastMessage = "Ищу Just Player…"
                val j = JSONObject(Updater.text("https://api.github.com/repos/moneytoo/Player/releases/latest"))
                val assets = j.getJSONArray("assets")
                val apks = (0 until assets.length()).map { assets.getJSONObject(it) }
                    .filter { it.optString("name").endsWith(".apk", true) }
                if (apks.isEmpty()) throw java.io.IOException("в релизе нет APK")
                val abis = android.os.Build.SUPPORTED_ABIS.toList()
                val pick = abis.firstNotNullOfOrNull { abi -> apks.firstOrNull { it.optString("name").contains(abi, true) } }
                    ?: apks.firstOrNull { it.optString("name").contains("universal", true) }
                    ?: apks.first()
                val name = pick.optString("name")
                val f = Updater.downloadUrl(c, pick.getString("browser_download_url"), "JustPlayer.apk") { d, t ->
                    Installer.lastMessage = if (t > 0) "Скачиваю Just Player: ${d * 100 / t}%" else "Скачиваю Just Player…"
                }
                TvLog.add("Just Player скачан: $name")
                Installer.lastMessage = "Устанавливаю Just Player…"
                Installer.installFile(c, f)
            } catch (e: Exception) {
                Installer.lastMessage = "Не удалось установить Just Player: ${e.message}"
                TvLog.add(Installer.lastMessage)
            } finally {
                busy = false
            }
        }, "just-install").start()
    }
}

object ExternalPlayer {
    const val JUST_PLAYER = "com.brouken.player"

    /** Why the last attempt to open an external player failed (shown on the phone). */
    @Volatile var lastError: String? = null

    fun isInstalled(c: Context, pkg: String): Boolean = try {
        @Suppress("DEPRECATION")
        c.packageManager.getApplicationInfo(pkg, 0).enabled
    } catch (e: Exception) {
        false
    }

    /**
     * MIME types to try for a video. Android 7 compares them case-sensitively, and players declare
     * HLS in lower case, so "application/x-mpegURL" alone can find no player at all.
     */
    fun typesFor(url: String, mime: String?): List<String?> {
        val m = mime?.trim()?.lowercase().orEmpty()
        val hls = m.contains("mpegurl") || url.substringBefore('?').endsWith(".m3u8", true) || url.contains(".m3u8", true)
        val dash = m.contains("dash") || url.substringBefore('?').endsWith(".mpd", true)
        return when {
            hls -> listOf("application/x-mpegurl", "application/vnd.apple.mpegurl", "application/x-mpegURL", "video/*", null)
            dash -> listOf("application/dash+xml", "video/*", null)
            m.startsWith("video/") || m.startsWith("audio/") -> listOf(m, "video/*", null)
            else -> listOf("video/*", null)
        }.distinct()
    }

    /** A VIEW intent for [pkg] with the first type it really accepts, or null if it accepts none. */
    fun resolvable(c: Context, pkg: String, url: String, mime: String?): Intent? {
        val uri = Uri.parse(url)
        for (t in typesFor(url, mime)) {
            val i = Intent(Intent.ACTION_VIEW)
            if (t != null) i.setDataAndType(uri, t) else i.data = uri
            i.setPackage(pkg)
            @Suppress("DEPRECATION")
            if (c.packageManager.queryIntentActivities(i, 0).isNotEmpty()) return i
        }
        return null
    }

    /** Returns false if the chosen player is not installed (caller falls back to PultTV's player). */
    fun open(c: Context, player: String, url: String, title: String?, headersJson: String?, mime: String?, pos: Long = 0): Boolean {
        // Just Player: the type it accepts; other players: the most common type.
        val i = (if (player == "just" && isInstalled(c, JUST_PLAYER)) resolvable(c, JUST_PLAYER, url, mime) else null)
            ?: Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(url), typesFor(url, mime).first() ?: "video/*")
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        // Where to start (Just Player / MX Player understand "position" in milliseconds).
        if (pos > 0) i.putExtra("position", pos.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        if (!title.isNullOrBlank()) {
            i.putExtra("title", title)
            i.putExtra(Intent.EXTRA_TITLE, title)
        }
        // Headers in both common formats (MX Player style array and Android Bundle).
        try {
            val j = JSONObject(headersJson.orEmpty().ifBlank { "{}" })
            if (j.length() > 0) {
                val arr = ArrayList<String>()
                val b = android.os.Bundle()
                j.keys().forEach { k -> arr.add(k); arr.add(j.optString(k)); b.putString(k, j.optString(k)) }
                i.putExtra("headers", arr.toTypedArray())
                i.putExtra("android.media.intent.extra.HTTP_HEADERS", b)
            }
        } catch (_: Exception) {
        }
        fun chooser(): Boolean = try {
            val plain = Intent(i).setPackage(null)
            @Suppress("DEPRECATION")
            val any = c.packageManager.queryIntentActivities(plain, 0).any { it.activityInfo.packageName != c.packageName }
            if (!any) {
                lastError = "на ТВ нет приложений, умеющих проигрывать видео"
                false
            } else {
                Ui.start(c, Intent.createChooser(plain, "Чем открыть видео"))
                true
            }
        } catch (e: Exception) {
            lastError = e.message ?: e.toString()
            false
        }
        lastError = null
        return when (player) {
            "just" -> {
                if (!isInstalled(c, JUST_PLAYER)) {
                    // No Just Player on the TV: play in PultTV's own player right away (the phone installs Just Player).
                    lastError = "Just Player не установлен на ТВ"
                    return false
                }
                if (i.`package` != JUST_PLAYER) {
                    // Just Player is there but takes no such link: PultTV's own player plays it instead.
                    lastError = "Just Player не открывает такие видео"
                    return false
                }
                try {
                    Ui.start(c, i)
                    true
                } catch (e: Exception) {
                    lastError = e.message ?: e.toString()
                    false
                }
            }
            "ask" -> chooser()
            else -> false
        }
    }
}
