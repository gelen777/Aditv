package kg.pult.phone

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.core.content.FileProvider
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.util.UUID

data class Transfer(val title: String, val done: Long, val total: Long)

data class Picked(val uri: Uri, val name: String, val size: Long, val mime: String)

data class AppItem(val label: String, val pkg: String, val files: List<String>, val size: Long, val video: Boolean = false)

/** Global UI state (survives screen rotation). */
object AppState {
    var tvs by mutableStateOf(listOf<Tv>())
    var tv by mutableStateOf<Tv?>(null)
    var accessibilityOn by mutableStateOf(true)
    var adbOn by mutableStateOf(false)
    private var messageState by mutableStateOf<String?>(null)
    var message: String?
        get() = messageState
        set(v) {
            messageState = v
            if (v != null) PultLog.add("сообщение: $v")
        }
    var transfer by mutableStateOf<Transfer?>(null)
    var shared by mutableStateOf<List<Uri>>(emptyList())
    var tab by mutableIntStateOf(0)
    var journalOpen by mutableStateOf(false)
    /** Apps the video depends on that Android may stop in the background (shown as a dialog). */
    var keepAlive by mutableStateOf<List<String>>(emptyList())
    var update by mutableStateOf<Updater.Remote?>(null)
    var tvVersion by mutableIntStateOf(0)
    /** True only while the app is on screen: no polling of the TV in the background. */
    var visible by mutableStateOf(false)
    var touchpad by mutableStateOf(false)
    /** Player on the TV: "just" (Just Player), "pultv" (built-in), "ask" (choose on the TV). */
    var tvPlayer by mutableStateOf("just")
    /** What the TV's built-in player is doing (/status), polled while the app is on screen. */
    var nowPlaying by mutableStateOf<org.json.JSONObject?>(null)
    /** Last /info reached the TV. */
    var online by mutableStateOf(true)
    /** Android version of the TV (from /info): old ones need the phone relay for HTTPS. */
    @Volatile var tvSdk = 0
    @Volatile var appContext: Context? = null
    val tvIcons = HashMap<String, androidx.compose.ui.graphics.ImageBitmap>()

    val client: TvClient? get() = tv?.let { TvClient(it) }

    fun friendly(e: Throwable): String = when (e) {
        is ConnectException, is SocketTimeoutException, is NoRouteToHostException ->
            "ТВ не отвечает. Откройте PultTV на телевизоре и проверьте, что оба устройства в одной Wi-Fi сети."
        else -> e.message ?: "Ошибка связи с ТВ"
    }

    fun save(c: Context, tv: Tv) {
        c.getSharedPreferences("pult", Context.MODE_PRIVATE).edit()
            .putString("name", tv.name).putString("host", tv.host).putInt("port", tv.port).apply()
    }

    fun setPlayer(c: Context, v: String) {
        tvPlayer = v
        c.getSharedPreferences("pult", Context.MODE_PRIVATE).edit().putString("tvPlayer", v).apply()
    }

    fun load(c: Context): Tv? {
        val p = c.getSharedPreferences("pult", Context.MODE_PRIVATE)
        tvPlayer = p.getString("tvPlayer", "just") ?: "just"
        val host = p.getString("host", null) ?: return null
        return Tv(p.getString("name", host) ?: host, host, p.getInt("port", TV_PORT))
    }

    fun forget(c: Context) {
        c.getSharedPreferences("pult", Context.MODE_PRIVATE).edit().clear().apply()
        tv = null
    }
}

object Actions {
    private val main = Handler(Looper.getMainLooper())

    /** Place to start from (ms) for the next video sent — set while continuing from the history. */
    @Volatile var resumeAt: Long = 0

    /** Sends a video to the TV with the chosen player and reports what happened. */
    private fun play(client: TvClient, params0: Map<String, String>) {
        val params = if (resumeAt > 0) params0 + ("pos" to resumeAt.toString()) else params0
        val url = params["url"].orEmpty()
        val phoneUrl = url.contains(":$STREAM_PORT/")
        if (AppState.tvSdk == 0) AppState.tvSdk = try { client.get("/info").optInt("sdk", 0) } catch (e: Exception) { 0 }
        // Old TVs (Android 7 and older) cannot open many HTTPS sites — go through the phone right away.
        // Through the phone when: old TV (HTTPS problems), or Just Player must get a site that needs
        // special headers (Just Player cannot send Referer/Cookie itself — the phone does it).
        val needRelay = !phoneUrl && url.startsWith("http") && (
            isPhoneLocal(url) ||
            // Torrent server on this phone, given by its Wi-Fi address (Lampa does so): go through the
            // phone too — it reads ahead and reconnects, so pauses of the torrent do not stop the film.
            (Series.isTorrentStream(url) && isThisPhone(client, url)) ||
            (url.startsWith("https") && AppState.tvSdk in 1..25) ||
                (AppState.tvPlayer == "just" && !params["headers"].isNullOrBlank())
            )
        val p = if (needRelay) relayParams(client, params) else params
        PultLog.add("отправляю на ТВ: плеер=${AppState.tvPlayer}, через телефон=${p !== params}, адрес=${p["url"]}, тип=${p["mime"]}")
        val r = try {
            client.get("/play", p + ("player" to AppState.tvPlayer))
        } catch (e: Exception) {
            PultLog.add("ТВ вернул ошибку на /play: ${e.message}")
            throw e
        }
        PultLog.add("ТВ ответил: $r")
        if (r.optBoolean("justMissing")) offerJustPlayer(client)
        if (!r.optBoolean("justMissing") && r.optString("externalError").isNotBlank() && AppState.tvPlayer != "pultv") {
            AppState.message = "Just Player не принял видео: ${r.optString("externalError")}. " +
                (if (r.optString("player") == "pultv") "Открыл во встроенном плеере." else "ТВ предложил выбрать плеер.")
        }
        // Watch the TV player: if it cannot open the video — retry through the phone, then explain.
        if (!phoneUrl && url.startsWith("http") && r.optString("player") == "pultv") {
            Thread({ retryViaPhoneIfFails(client, params, alreadyRelayed = p !== params) }, "play-watch").start()
        }
    }

    /** TV has no Just Player: install it from the phone (if the phone has it), otherwise explain. */
    private fun offerJustPlayer(client: TvClient) {
        val c = AppState.appContext
        val ai = try {
            @Suppress("DEPRECATION")
            c?.packageManager?.getApplicationInfo("com.brouken.player", 0)
        } catch (e: Exception) { null }
        if (c == null || ai == null) {
            // The phone has no Just Player either: the TV downloads it itself from the official site.
            try { client.get("/installjust") } catch (_: Exception) {}
            AppState.message = "На ТВ нет Just Player — сейчас ТВ сам скачивает и ставит его. Пока видео открыто в другом плеере."
            return
        }
        AppState.message = "На ТВ нет Just Player — сейчас открыл во встроенном плеере и устанавливаю Just Player на ТВ с телефона…"
        Thread({
            try {
                val files = listOf(ai.sourceDir) + (ai.splitSourceDirs?.toList() ?: emptyList())
                if (sendApkFiles(client, "Just Player", files.map { File(it) })) {
                    AppState.message = "Just Player установлен на ТВ ✓ Следующие видео откроются в нём."
                }
            } catch (e: Exception) {
                AppState.message = "Не удалось установить Just Player на ТВ: ${AppState.friendly(e)}"
            }
        }, "install-just").start()
    }

    /** Address that only the phone itself can reach (torrent servers like TorrServe listen on 127.0.0.1). */
    private fun isPhoneLocal(url: String): Boolean {
        val h = Uri.parse(url).host?.lowercase() ?: return false
        return h == "127.0.0.1" || h == "localhost" || h == "0.0.0.0" || h == "::1" || h == "[::1]"
    }

    /**
     * Apps like HD AlfaBox serve the video from their own small server on the phone (127.0.0.1):
     * it stops when Android closes the app. Such local links often carry the real address of the
     * video inside (a parameter or base64) — that one works without the app.
     */
    fun unwrapLocal(url: String): String? {
        if (!isPhoneLocal(url)) return null
        val u = Uri.parse(url)
        fun ok(v: String?): String? = v?.trim()?.takeIf { (it.startsWith("http://") || it.startsWith("https://")) && !isPhoneLocal(it) }
        try {
            for (name in u.queryParameterNames) {
                val v = u.getQueryParameter(name) ?: continue
                ok(v)?.let { return it }
                ok(Uri.decode(v))?.let { return it }
                ok(b64(v))?.let { return it }
            }
            for (seg in u.pathSegments) {
                ok(Uri.decode(seg))?.let { return it }
                ok(b64(seg.substringBeforeLast('.')))?.let { return it }
            }
        } catch (_: Exception) {
        }
        return null
    }

    private fun b64(s: String): String? = try {
        if (s.length < 12) null
        else String(android.util.Base64.decode(s, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING), Charsets.UTF_8)
            .takeIf { it.startsWith("http") }
    } catch (e: Exception) {
        try {
            String(android.util.Base64.decode(s, android.util.Base64.DEFAULT), Charsets.UTF_8).takeIf { it.startsWith("http") }
        } catch (e2: Exception) { null }
    }

    /** The link points to this phone's own Wi-Fi address. */
    private fun isThisPhone(client: TvClient, url: String): Boolean {
        val h = Uri.parse(url).host?.trim('[', ']')?.lowercase() ?: return false
        val me = try { client.phoneIp().trim('[', ']').lowercase() } catch (e: Exception) { return false }
        return h == me
    }

    private fun relayParams(client: TvClient, params: Map<String, String>): Map<String, String> {
        val c = AppState.appContext ?: return params
        val headers = LinkedHashMap<String, String>()
        params["headers"]?.let { h ->
            try {
                val j = org.json.JSONObject(h)
                j.keys().forEach { k -> headers[k] = j.optString(k) }
            } catch (_: Exception) {
            }
        }
        if (headers.keys.none { it.equals("User-Agent", true) }) {
            headers["User-Agent"] = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124 Mobile Safari/537.36"
        }
        val server = StreamService.ensureServer(c)
        val token = server.registerRelay(headers)
        val ip = client.phoneIp()
        val relayed = "http://$ip:$STREAM_PORT/r/$token?u=" + java.net.URLEncoder.encode(params["url"].orEmpty(), "UTF-8")
        return params - "headers" + ("url" to relayed)
    }

    private fun retryViaPhoneIfFails(client: TvClient, params: Map<String, String>, alreadyRelayed: Boolean) {
        var relayed = alreadyRelayed
        var waited = 0
        while (waited < 20) {
            Thread.sleep(1000)
            waited++
            val st = try { client.get("/status") } catch (e: Exception) { return }
            if (st.optBoolean("playing")) return
            val err = st.optString("error")
            if (err.isBlank()) continue
            if (!relayed) {
                relayed = true
                waited = 0
                AppState.message = "$err. Передаю видео через телефон (не выключайте Wi-Fi на телефоне)…"
                client.get("/play", relayParams(client, params) + ("player" to "pultv"))
                Thread.sleep(1500)
                continue
            }
            AppState.message = "$err. Сайт не отдаёт это видео на ТВ. Попробуйте другое качество или озвучку в списке, " +
                "либо вкладку «Экран» (кнопка 📺)."
            return
        }
    }

    fun describe(c: Context, uri: Uri): Picked {
        var name: String? = null
        var size = -1L
        try {
            c.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                ?.use { cur ->
                    if (cur.moveToFirst()) {
                        val ni = cur.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val si = cur.getColumnIndex(OpenableColumns.SIZE)
                        if (ni >= 0) name = cur.getString(ni)
                        if (si >= 0 && !cur.isNull(si)) size = cur.getLong(si)
                    }
                }
        } catch (_: Exception) {
        }
        if (size <= 0) {
            try {
                c.contentResolver.openAssetFileDescriptor(uri, "r")?.use { size = it.length }
            } catch (_: Exception) {
            }
        }
        val n = name ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file"
        val mime = c.contentResolver.getType(uri)
            ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(n.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"
        return Picked(uri, n, size, mime)
    }

    fun keepAccess(c: Context, uri: Uri) {
        try {
            c.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) {
        }
    }

    /** Streams a video from the phone: the TV plays it directly from the phone. */
    /** Samsung and others may put apps to sleep; ask once to let PultTV keep streaming. */
    /** Torrent servers that must keep running while a torrent plays on the TV. */
    private val torrentApps = listOf(
        "ru.yourok.torrserve", "ru.yourok.torrserve.server", "ru.yourok.torrserver", "com.matrix.torrserve",
        "top.rootu.lampa", "com.lampa.torrserve"
    )

    private fun installed(c: Context, pkg: String) = try { c.packageManager.getApplicationInfo(pkg, 0); true } catch (e: Exception) { false }

    /**
     * The video comes from another app (HD AlfaBox serves it itself; TorrServe / LAMPA download the
     * torrent). Android stops such apps in the background after a while — and the film stops.
     * If that app is limited by battery saving, ask once to let it work in the background.
     */
    fun checkSourceApps(c: Context, url: String, viaApp: Boolean) {
        val pm = c.getSystemService(android.os.PowerManager::class.java) ?: return
        val src = History.entries.firstOrNull()?.pkg.orEmpty()
        val pkgs = LinkedHashSet<String>()
        if (src.isNotBlank() && (viaApp || Series.isTorrentStream(url))) pkgs.add(src)
        if (Series.isTorrentStream(url) && (isPhoneLocal(url) || AppState.client?.let { isThisPhone(it, url) } == true)) {
            torrentApps.filter { installed(c, it) }.forEach { pkgs.add(it) }
        }
        val limited = pkgs.filter { it != c.packageName && !pm.isIgnoringBatteryOptimizations(it) }
        if (limited.isNotEmpty()) {
            PultLog.add("в фоне ограничены экономией батареи: ${limited.joinToString { History.appName(c, it) }}")
            // Remind at most once a day per app.
            val prefs = c.getSharedPreferences("pult", Context.MODE_PRIVATE)
            val now = System.currentTimeMillis()
            val ask = limited.filter { now - prefs.getLong("keepAlive_$it", 0) > 24 * 3600_000L }
            if (ask.isNotEmpty()) {
                prefs.edit().apply { ask.forEach { putLong("keepAlive_$it", now) } }.apply()
                AppState.keepAlive = ask
            }
        }
    }

    fun askNoBatterySaving(c: Context) {
        val prefs = c.getSharedPreferences("pult", Context.MODE_PRIVATE)
        if (prefs.getBoolean("askedBattery", false)) return
        val pm = c.getSystemService(android.os.PowerManager::class.java)
        if (pm.isIgnoringBatteryOptimizations(c.packageName)) return
        prefs.edit().putBoolean("askedBattery", true).apply()
        main.post {
            try {
                @android.annotation.SuppressLint("BatteryLife")
                val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + c.packageName))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                c.startActivity(i)
            } catch (_: Exception) {
            }
        }
        AppState.message = "Разрешите PultTV работать без ограничений батареи — тогда фильм не остановится, пока вы пользуетесь телефоном"
    }

    fun cast(c: Context, client: TvClient, uri: Uri) {
        askNoBatterySaving(c)
        val p = describe(c, uri)
        val server = StreamService.ensureServer(c)
        val token = server.register(uri, p.mime, p.size)
        val ip = client.phoneIp()
        val url = "http://$ip:$STREAM_PORT/v/$token/${Uri.encode(p.name)}"
        History.record(uri.toString(), p.name, p.mime)
        play(client, mapOf("url" to url, "title" to p.name))
        AppState.tab = 2
    }

    // ------------------------------------------------------------ anime apps without a video link (Anixart…)

    /** Links from apps that only describe a title (no player on the page): Anixart, Shikimori. */
    fun isTitleOnlyLink(link: String): Boolean =
        Regex("anixart|shikimori|shiki\\.one", RegexOption.IGNORE_CASE).containsMatchIn(Uri.parse(link).host.orEmpty())

    /**
     * Title of the anime from a shared text like «Смотри «Магическая битва» в Anixart! https://…».
     * If the text has no title, the page itself is asked for it (og:title). Run off the main thread.
     */
    fun titleFromShare(text: String, link: String): String? {
        Regex("«([^»]{2,120})»").find(text)?.let { return it.groupValues[1].trim() }
        Regex("\"([^\"]{2,120})\"").find(text)?.let { return it.groupValues[1].trim() }
        val rest = text.replace(link, " ")
            .replace(Regex("(?i)(смотри(те)?|смотреть|в\\s+anixart|anixart|shikimori|онлайн|бесплатно)"), " ")
            .replace(Regex("[!|—:•\\s]+"), " ").trim()
        if (rest.length >= 2) return rest
        return try {
            val c = java.net.URL(link).openConnection() as java.net.HttpURLConnection
            c.connectTimeout = 5000
            c.readTimeout = 5000
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/124 Mobile Safari/537.36")
            val html = try { c.inputStream.bufferedReader().use { it.readText().take(200_000) } } finally { c.disconnect() }
            val raw = Regex("<meta[^>]+property=[\"']og:title[\"'][^>]+content=[\"']([^\"']+)", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)
                ?: Regex("<title>([^<]+)</title>", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)
            raw?.let { android.text.Html.fromHtml(it, 0).toString() }
                ?.replace(Regex("(?i)\\s*[|—-]\\s*(anixart|shikimori).*$"), "")?.trim()?.takeIf { it.length >= 2 }
        } catch (e: Exception) {
            PultLog.add("название со страницы не получено: ${e.message}")
            null
        }
    }

    /** Opens the PultTV browser with a search for this anime / film: pick a site with a player, press ▶. */
    fun searchToWatch(c: Context, title: String) {
        PultLog.add("ищу, где смотреть: $title")
        BrowserActivity.open(c, "$title смотреть онлайн")
        AppState.message = "Выберите сайт с плеером и включите серию — видео само пойдёт на ТВ"
    }

    private val mediaExt = Regex("\\.(mp4|m4v|mkv|webm|mov|avi|ts|m3u8|mpd|mp3|m4a|aac|flac|ogg|wav)(\\?|$)", RegexOption.IGNORE_CASE)

    fun isMediaLink(link: String) = mediaExt.containsMatchIn(link)

    /** A link: direct video/music files play in PultTV's player, everything else (YouTube, sites) opens in TV apps. */
    fun openLink(client: TvClient, link: String) {
        val l = link.trim()
        if (mediaExt.containsMatchIn(l)) castLink(client, l)
        else client.get("/open", mapOf("url" to l))
    }

    /** Shows phone photos on the TV (the TV loads them from the phone). */
    fun showPhotos(c: Context, client: TvClient, uris: List<Uri>) {
        val server = StreamService.ensureServer(c)
        val ip = client.phoneIp()
        val urls = uris.take(40).map { uri ->
            keepAccess(c, uri)
            val p = describe(c, uri)
            val token = server.register(uri, p.mime, p.size)
            "http://$ip:$STREAM_PORT/v/$token/${Uri.encode(p.name)}"
        }
        client.get("/image", mapOf("urls" to urls.joinToString("\n")))
        if (urls.size > 1) AppState.message = "Листайте фото стрелками ◀ ▶ на пульте"
    }

    /**
     * A video handed over by another app ("Open in / external player").
     * Local addresses (127.0.0.1 — e.g. TorrServe used by Lampa) are replaced with the phone's
     * Wi-Fi address so the TV can reach them.
     */
    fun castExternal(c: Context, client: TvClient, uri: Uri, mime: String?, title: String?, headers: Map<String, String>) {
        val scheme = uri.scheme?.lowercase()
        if (scheme == "content" || scheme == "file") {
            // An app's own HLS playlist file (HDVideoBox and others): its video parts live on a site
            // that wants the app's headers — the phone fetches them for the TV.
            when (castHlsFile(c, client, uri, title, headers)) {
                HLS_DONE -> return
                HLS_UNREADABLE -> {
                    // The app gave access to its file only for a while (e.g. HD AlfaBox): it is closed now.
                    val src = History.entries.firstOrNull { it.url == uri.toString() }?.source?.takeIf { it.isNotBlank() } ?: "приложении"
                    AppState.message = "Ссылка на это видео устарела — откройте серию заново в «$src» и выберите PultTV"
                    return
                }
            }
            try {
                c.contentResolver.openInputStream(uri)?.close()
            } catch (e: Exception) {
                PultLog.add("файл из приложения недоступен: ${e.message}")
                AppState.message = "Файл больше недоступен — откройте видео заново в приложении"
                return
            }
            cast(c, client, uri)
            return
        }
        // Torrent servers (TorrServe, Lampa…) listen on 127.0.0.1 only: the TV cannot reach them,
        // so play() sends such links through the phone (relay) with the original address.
        val url = uri.toString()
        val name = title?.takeIf { it.isNotBlank() }
            ?: Uri.decode(uri.lastPathSegment ?: "").ifBlank { "Видео" }
        // "Play all": a playlist of episodes → all of them go to the TV, the next one starts by itself.
        if (Series.isPlaylist(url) && !url.contains(".m3u8", true)) {
            if (!Series.loadPlaylist(url)) {
                AppState.message = "В плейлисте нет видео"
                return
            }
            playSeries(client, 0)
            AppState.tab = 2
            return
        }
        // One episode of a torrent: load the whole season so the next episode follows automatically.
        if (Series.isTorrentStream(url)) {
            Series.remember(url)
            if (Series.episodes.size > 1) {
                playSeries(client, Series.current)
                checkSourceApps(c, url, viaApp = false)
                AppState.tab = 2
                return
            }
        }
        History.record(url, name, mime, headers)
        if (isPhoneLocal(url) || Series.isTorrentStream(url)) checkSourceApps(c, url, viaApp = isPhoneLocal(url))
        val params = mutableMapOf("url" to url, "title" to name)
        if (!mime.isNullOrBlank()) params["mime"] = mime
        if (headers.isNotEmpty()) params["headers"] = org.json.JSONObject(headers as Map<*, *>).toString()
        play(client, params)
        AppState.tab = 2
        AppState.message = "▶ «$name» — на ТВ"
    }

    /**
     * Plays a local .m3u8 file from another app: every link inside goes through the phone with the
     * app's headers (User-Agent, Referer…), which also helps old TVs with HTTPS. False if it is not HLS.
     */
    private const val HLS_NOT = 0
    private const val HLS_DONE = 1
    private const val HLS_UNREADABLE = 2

    private fun castHlsFile(c: Context, client: TvClient, uri: Uri, title: String?, headers: Map<String, String>): Int {
        val fresh = try {
            c.contentResolver.openInputStream(uri)?.use { inp ->
                val head = ByteArray(7)
                val n = inp.read(head)
                if (n < 7 || String(head, Charsets.UTF_8) != "#EXTM3U") return HLS_NOT
                "#EXTM3U" + inp.bufferedReader().readText()
            }
        } catch (e: Exception) {
            PultLog.add("плейлист из приложения не прочитан: ${e.message}")
            null
        }
        // Access to the app's file has ended: use the copy saved in the history (if the site still gives the video).
        val text = fresh ?: History.savedPlaylist(uri.toString())?.also {
            PultLog.add("плейлист взят из сохранённой копии в истории")
        } ?: return if (History.entries.any { it.url == uri.toString() }) HLS_UNREADABLE else HLS_NOT
        val h = LinkedHashMap(headers)
        if (h.keys.none { it.equals("User-Agent", true) }) {
            h["User-Agent"] = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124 Mobile Safari/537.36"
        }
        val server = StreamService.ensureServer(c)
        val token = server.registerRelay(h)
        val ip = client.phoneIp()
        var direct = 0
        var appServed = 0
        fun via(u: String): String {
            if (!(u.startsWith("http://") || u.startsWith("https://"))) return u
            val real = unwrapLocal(u)
            if (real != null) direct++ else if (isPhoneLocal(u)) appServed++
            return if (real != null)
                "http://$ip:$STREAM_PORT/r/$token?u=" + java.net.URLEncoder.encode(real, "UTF-8") + "&o=" + java.net.URLEncoder.encode(u, "UTF-8")
            else "http://$ip:$STREAM_PORT/r/$token?u=" + java.net.URLEncoder.encode(u, "UTF-8")
        }
        var links = 0
        val out = text.lines().joinToString("\n") { line ->
            val t = line.trim()
            when {
                t.isEmpty() -> line
                t.startsWith("#") -> Regex("URI=\"([^\"]+)\"").replace(line) { m -> "URI=\"" + via(m.groupValues[1]) + "\"" }
                else -> { links++; via(t) }
            }
        }
        val pl = server.registerPlaylist(out)
        val name = title?.takeIf { it.isNotBlank() } ?: "Видео"
        History.record(uri.toString(), name, "application/vnd.apple.mpegurl", headers)
        if (fresh != null) History.savePlaylist(uri.toString(), fresh)
        val sample = text.lines().map { it.trim() }.firstOrNull { it.startsWith("http") }.orEmpty()
        PultLog.add(
            "плейлист из приложения: ссылок $links, заголовки ${h.keys.joinToString()}, через телефон; " +
                "напрямую с сайта: $direct, через само приложение: $appServed; пример: ${sample.take(160)}"
        )
        play(client, mapOf("url" to "http://$ip:$STREAM_PORT/p/$pl/index.m3u8", "title" to name, "mime" to "application/vnd.apple.mpegurl"))
        AppState.tab = 2
        if (appServed > 0) checkSourceApps(c, uri.toString(), viaApp = true)
        val src = History.entries.firstOrNull()?.source?.takeIf { it.isNotBlank() } ?: "приложение"
        AppState.message = if (appServed > 0 && direct == 0)
            "▶ «$name» — на ТВ. Видео раздаёт «$src» — не смахивайте его из недавних, а сворачивайте кнопкой «Домой»"
        else "▶ «$name» — на ТВ"
        return HLS_DONE
    }

    /** Address the TV can open: torrent servers on the phone (127.0.0.1) go through the phone. */
    private fun forTv(client: TvClient, url: String): String =
        if (isPhoneLocal(url) || (Series.isTorrentStream(url) && isThisPhone(client, url)))
            relayParams(client, mapOf("url" to url))["url"] ?: url
        else url

    /**
     * Sends the whole series to the TV starting at [pos]. PultTV's player then moves to the next
     * episode by itself; Just Player gets only the chosen episode (it cannot take a list).
     */
    fun playSeries(client: TvClient, pos: Int) {
        val eps = Series.episodes
        val ep = eps.getOrNull(pos) ?: return
        Series.current = pos
        val list = org.json.JSONArray()
        val urls = eps.map { forTv(client, it.url) }
        eps.forEachIndexed { n, e -> list.put(org.json.JSONObject().put("u", urls[n]).put("t", e.title)) }
        PultLog.add("сериал на ТВ: серий ${eps.size}, начинаю с ${pos + 1} «${ep.title}»")
        History.record(ep.url, ep.title, list = eps.map { it.title to it.url }, idx = pos)
        play(client, mapOf("url" to urls[pos], "title" to ep.title, "list" to list.toString(), "start" to pos.toString()))
        AppState.message = "▶ ${ep.title}"
    }

    /** Another episode: if PultTV's player already has the series, just jump inside it. */
    fun playEpisode(client: TvClient, pos: Int) {
        val st = try { client.get("/status") } catch (e: Exception) { null }
        if (st != null && st.optBoolean("active") && st.optInt("count") == Series.episodes.size && Series.episodes.size > 1) {
            Series.current = pos
            client.get("/cmd", mapOf("c" to "item", "ms" to pos.toString()))
            AppState.message = "▶ ${Series.episodes[pos].title}"
            return
        }
        playSeries(client, pos)
    }

    fun castLink(client: TvClient, link: String) {
        History.record(link.trim(), link.trim().substringAfterLast('/').substringBefore('?'))
        play(client, mapOf("url" to link.trim(), "title" to link.trim().substringAfterLast('/')))
    }

    /** Copies files to the TV. */
    fun sendFiles(c: Context, client: TvClient, uris: List<Uri>) {
        try {
            uris.forEachIndexed { idx, uri ->
                val p = describe(c, uri)
                if (p.size <= 0) throw IllegalStateException("Не удалось узнать размер файла ${p.name}")
                val title = if (uris.size > 1) "${p.name} (${idx + 1} из ${uris.size})" else p.name
                AppState.transfer = Transfer(title, 0, p.size)
                val input = c.contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("Не удалось открыть ${p.name}")
                input.use {
                    client.upload("/upload", mapOf("name" to p.name), p.size, it) { done ->
                        AppState.transfer = Transfer(title, done, p.size)
                    }
                }
            }
            AppState.message = if (uris.size == 1) "Файл отправлен на ТВ" else "Отправлено файлов: ${uris.size}"
        } finally {
            AppState.transfer = null
        }
    }

    /** Sends an installed app (all of its APK parts) and starts installation on the TV. */
    /**
     * "Open on TV": if the TV already has this app — start it; otherwise send it from the phone,
     * install and start. Then control it with the remote / touchpad.
     */
    fun openAppOnTv(client: TvClient, app: AppItem) {
        val arr = client.get("/apps").optJSONArray("apps")
        val onTv = arr != null && (0 until arr.length()).any { arr.getJSONObject(it).optString("pkg") == app.pkg }
        if (!onTv) {
            AppState.message = "На ТВ нет «${app.label}» — отправляю и устанавливаю…"
            if (!sendApkFiles(client, app.label, app.files.map { File(it) })) return
            Thread.sleep(1500)
        }
        client.get("/launch", mapOf("pkg" to app.pkg))
        AppState.message = "«${app.label}» открыто на ТВ. Управляйте с вкладки «Пульт» (кнопки или 🖱 тачпад)."
        AppState.tab = 0
    }

    fun sendApp(client: TvClient, app: AppItem) {
        sendApkFiles(client, app.label, app.files.map { File(it) })
    }

    // ------------------------------------------------------------ bookmarks for the PultTV browser

    data class Site(val name: String, val url: String)

    private val builtInSites = listOf(Site("Etnomedia", "https://etnomedia.kg"))

    fun sites(c: Context): List<Site> {
        val raw = c.getSharedPreferences("pult", Context.MODE_PRIVATE).getString("sites", "") ?: ""
        val saved = raw.lines().mapNotNull { l ->
            val i = l.indexOf('\t')
            if (i <= 0) null else Site(l.substring(0, i), l.substring(i + 1))
        }
        return builtInSites + saved.filter { s -> builtInSites.none { it.url == s.url } }
    }

    fun addSite(c: Context, name: String, url: String) {
        val list = sites(c).filter { s -> builtInSites.none { it.url == s.url } && s.url != url } + Site(name.take(30), url)
        c.getSharedPreferences("pult", Context.MODE_PRIVATE).edit()
            .putString("sites", list.takeLast(20).joinToString("\n") { it.name.replace('\t', ' ').replace('\n', ' ') + "\t" + it.url })
            .apply()
    }

    fun removeSite(c: Context, url: String) {
        val list = sites(c).filter { s -> builtInSites.none { it.url == s.url } && s.url != url }
        c.getSharedPreferences("pult", Context.MODE_PRIVATE).edit()
            .putString("sites", list.joinToString("\n") { it.name + "\t" + it.url })
            .apply()
    }

    fun sendApkFile(c: Context, client: TvClient, uri: Uri) {
        val p = describe(c, uri)
        val group = UUID.randomUUID().toString()
        val started = System.currentTimeMillis()
        try {
            AppState.transfer = Transfer(p.name, 0, p.size)
            val input = c.contentResolver.openInputStream(uri) ?: throw IllegalStateException("Не удалось открыть файл")
            input.use {
                client.upload("/apk", mapOf("group" to group, "name" to "part0.apk"), p.size, it) { done ->
                    AppState.transfer = Transfer(p.name, done, p.size)
                }
            }
            reportSpeed(p.size, started)
            finishInstall(client, group)
        } finally {
            AppState.transfer = null
        }
    }

    fun sendApkFiles(client: TvClient, title: String, files: List<File>): Boolean {
        val group = UUID.randomUUID().toString()
        val total = files.sumOf { it.length() }
        var before = 0L
        val started = System.currentTimeMillis()
        try {
            files.forEachIndexed { i, f ->
                AppState.transfer = Transfer(title, before, total)
                f.inputStream().use { input ->
                    client.upload("/apk", mapOf("group" to group, "name" to "part$i.apk"), f.length(), input) { done ->
                        AppState.transfer = Transfer(title, before + done, total)
                    }
                }
                before += f.length()
            }
            reportSpeed(total, started)
            return finishInstall(client, group)
        } finally {
            AppState.transfer = null
        }
    }

    private fun reportSpeed(bytes: Long, started: Long) {
        val sec = (System.currentTimeMillis() - started) / 1000.0
        if (sec > 0.5) {
            val mbps = bytes / 1048576.0 / sec
            Log.i("PultTV", "Передано ${humanSize(bytes)} за ${"%.1f".format(sec)} с")
            if (mbps < 1.0) {
                AppState.message = "Wi-Fi медленный: ${"%.1f".format(mbps)} МБ/с. Поставьте роутер ближе к ТВ или используйте 5 ГГц."
            }
        }
    }

    private fun finishInstall(client: TvClient, group: String): Boolean {
        val r = client.get("/apk/install", mapOf("group" to group), timeoutMs = 180_000)
        AppState.tab = 0
        return watchInstall(client, r.optInt("seq", -1))
    }

    /**
     * Follows the installation on the TV and shows each step on the phone
     * (opened window, installed, or the real reason of an error).
     */
    fun watchInstall(client: TvClient, seq: Int): Boolean {
        var lastMsg = ""
        val until = System.currentTimeMillis() + 5 * 60_000
        while (System.currentTimeMillis() < until) {
            Thread.sleep(700)
            val st = try { client.get("/installstatus") } catch (e: Exception) {
                // The TV app itself may restart while it is being updated.
                continue
            }
            if (seq > 0 && st.optInt("seq") == 0 && st.optString("state") == "IDLE") {
                // PultTV on the TV restarted: it has just updated itself.
                AppState.message = "PultTV на ТВ обновлён ✓"
                return true
            }
            if (seq >= 0 && st.optInt("seq") != seq) continue
            val msg = st.optString("message")
            if (msg.isNotBlank() && msg != lastMsg) {
                AppState.message = msg
                lastMsg = msg
            }
            when (st.optString("state")) {
                "DONE" -> return true
                "ERROR" -> return false
            }
        }
        return false
    }

    /**
     * Downloads the new phone app and opens the standard Android install window
     * (the same one as when you tap an APK file — works on Samsung and others).
     */
    fun updatePhone(c: Context) {
        if (Build.VERSION.SDK_INT >= 26 && !c.packageManager.canRequestPackageInstalls()) {
            main.post {
                try {
                    c.startActivity(
                        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${c.packageName}"))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                } catch (_: Exception) {
                }
            }
            AppState.message = "Разрешите установку для PultTV Пульт, вернитесь и нажмите «Обновить телефон» ещё раз"
            return
        }
        val f = try {
            Updater.download(c, "PultTV-phone.apk") { d, t ->
                AppState.transfer = Transfer("Обновление пульта", d, t)
            }
        } finally {
            AppState.transfer = null
        }
        val uri = FileProvider.getUriForFile(c, c.packageName + ".files", f)
        val i = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        main.post { c.startActivity(i) }
        AppState.message = "Нажмите «Обновить» в окне Android"
    }

    /** Downloads the new TV app on the phone and sends it to the TV for installation. */
    fun updateTv(c: Context, client: TvClient) {
        val f = try {
            Updater.download(c, "PultTV-tv.apk") { d, t ->
                AppState.transfer = Transfer("Скачиваю обновление для ТВ", d, t)
            }
        } finally {
            AppState.transfer = null
        }
        sendApkFiles(client, "Обновление PultTV на ТВ", listOf(f))
        f.delete()
    }

    private val videoWords = Regex(
        "(video|player|tv|kino|movie|film|cinema|anime|anim|dorama|drama|serial|series|youtube|newpipe|lampa|rezka|" +
            "kinopub|filmix|etnomedia|media|stream|netflix|ivi|okko|kion|premier|wink|twitch|rutube|vkvideo|sakura|anix|" +
            "aninet|anilib|shikimori|crunchyroll|megogo|hdbox|alfabox|kodik|torrserve|кино|фильм|сериал|аниме|дорам|видео|тв|медиа)",
        RegexOption.IGNORE_CASE
    )

    /** Film / series / anime / video apps go to the top of the list. */
    private fun isVideoApp(ai: ApplicationInfo, label: String): Boolean {
        if (Build.VERSION.SDK_INT >= 26 && ai.category == ApplicationInfo.CATEGORY_VIDEO) return true
        val skip = Regex("(wear|galaxy|samsung|bixby|authenticator|binance|wallet|bank|pay|crypto|chatbot|copilot|claude|chat|maps|2gis|store)", RegexOption.IGNORE_CASE)
        if (skip.containsMatchIn(ai.packageName) || skip.containsMatchIn(label)) return false
        return videoWords.containsMatchIn(ai.packageName) || videoWords.containsMatchIn(label)
    }

    fun loadApps(c: Context): List<AppItem> {
        val pm = c.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        return pm.queryIntentActivities(intent, 0)
            .map { it.activityInfo.applicationInfo }
            .distinctBy { it.packageName }
            .filter { it.packageName != c.packageName }
            .filter { (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 || (it.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0 }
            .mapNotNull { ai ->
                val src = ai.sourceDir ?: return@mapNotNull null
                val files = listOf(src) + (ai.splitSourceDirs?.toList() ?: emptyList())
                val label = ai.loadLabel(pm).toString()
                AppItem(label, ai.packageName, files, files.sumOf { File(it).length() }, isVideoApp(ai, label))
            }
            .sortedBy { it.label.lowercase() }
    }
}

fun humanSize(b: Long): String = when {
    b >= 1L shl 30 -> String.format("%.1f ГБ", b / (1L shl 30).toDouble())
    b >= 1L shl 20 -> String.format("%.1f МБ", b / (1L shl 20).toDouble())
    b >= 1L shl 10 -> String.format("%.0f КБ", b / (1L shl 10).toDouble())
    b < 0 -> "?"
    else -> "$b Б"
}

fun humanTime(ms: Long): String {
    val s = ms / 1000
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return if (h > 0) String.format("%d:%02d:%02d", h, m, sec) else String.format("%d:%02d", m, sec)
}
