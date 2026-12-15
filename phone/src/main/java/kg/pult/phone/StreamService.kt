package kg.pult.phone

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import fi.iki.elonen.NanoHTTPD
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Small HTTP server on the phone. The TV player downloads the chosen video from here,
 * with seeking support (HTTP Range), so the film is never copied in full.
 */
class StreamServer(private val ctx: Context) : NanoHTTPD(STREAM_PORT) {

    /**
     * A shared video. The file stays OPEN for the whole film: even if Android takes back access
     * (e.g. PultTV closed from recent apps, or the file came from Telegram), playback continues.
     */
    private class Item(
        val uri: Uri, val mime: String, val size: Long,
        val pfd: ParcelFileDescriptor?, val channel: java.nio.channels.FileChannel?
    )

    /** Reads a part of the open file without moving a shared position (several TV requests at once are fine). */
    private class ChannelStream(
        private val ch: java.nio.channels.FileChannel, private var pos: Long, private var left: Long
    ) : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) return -1
            val n = ch.read(java.nio.ByteBuffer.wrap(b, off, minOf(len.toLong(), left).toInt()), pos)
            if (n <= 0) return -1
            pos += n
            left -= n
            return n
        }

        override fun close() {} // the file stays open for the next requests
    }

    private val items = ConcurrentHashMap<String, Item>()

    fun register(uri: Uri, mime: String, size: Long): String {
        val pfd = try { ctx.contentResolver.openFileDescriptor(uri, "r") } catch (e: Exception) { null }
        val ch = try { pfd?.let { java.io.FileInputStream(it.fileDescriptor).channel } } catch (e: Exception) { null }
        val realSize = if (size > 0) size else try { ch?.size() ?: -1L } catch (e: Exception) { -1L }
        return registerItem(Item(uri, mime, realSize, pfd, ch))
    }

    private fun registerItem(item: Item): String {
        val token = UUID.randomUUID().toString().replace("-", "")
        items[token] = item
        return token
    }

    // ------------------------------------------------------------ relay ("через телефон")

    /** Headers to use for each relayed site (Referer, Cookie, User-Agent…). */
    private val relays = ConcurrentHashMap<String, Map<String, String>>()

    /** HLS playlists made on the phone (from an app's local .m3u8 file), served at /p/<token>/index.m3u8. */
    private val playlists = ConcurrentHashMap<String, String>()

    fun registerPlaylist(text: String): String {
        val token = UUID.randomUUID().toString().replace("-", "")
        playlists[token] = text
        return token
    }

    private val started = java.util.Collections.synchronizedSet(HashSet<String>())

    /** Per video: when the TV last asked for a piece and how many it got — to see where playback stopped. */
    private class Watch(var last: Long, var pieces: Int, var startedAt: Long, var reported: Boolean)
    private val watches = java.util.concurrent.ConcurrentHashMap<String, Watch>()
    @Volatile private var watchdog: Thread? = null

    private fun noteRequest(token: String) {
        val now = System.currentTimeMillis()
        val w = watches.getOrPut(token) { Watch(now, 0, now, false) }
        if (w.reported) {
            PultLog.add("ТВ снова загружает видео (пауза ${(now - w.last) / 1000} с)")
            w.reported = false
        }
        w.last = now
        w.pieces++
        if (watchdog == null) synchronized(this) {
            if (watchdog == null) watchdog = Thread({
                while (true) {
                    try { Thread.sleep(15_000) } catch (e: InterruptedException) { break }
                    val t = System.currentTimeMillis()
                    watches.values.forEach { x ->
                        if (!x.reported && t - x.last > 60_000) {
                            x.reported = true
                            PultLog.add(
                                "ТВ перестал загружать видео: последний запрос ${(t - x.last) / 1000} с назад, " +
                                    "получено частей ${x.pieces} за ${(x.last - x.startedAt) / 60_000} мин " +
                                    "(если фильм не закончился — его остановил плеер на ТВ или ТВ потерял Wi-Fi)"
                            )
                        }
                    }
                }
            }, "relay-watch").apply { isDaemon = true; start() }
        }
    }
    @Volatile private var lastProblemLog = 0L

    /** Problems of loading through the phone go to the journal (at most one line in 5 s). */
    private fun relayProblem(what: String, target: String, attempt: Int) {
        val now = System.currentTimeMillis()
        if (now - lastProblemLog < 5000) return
        lastProblemLog = now
        val name = target.substringBefore('?').substringAfterLast('/').take(60)
        PultLog.add("видео через телефон: ошибка — $what, попытка $attempt, ${java.net.URL(target).host} …/$name")
    }

    /** Downloads a small text (a playlist) with a few attempts; null if it never worked. */
    private fun fetchText(target: String, headers: Map<String, String>): String? {
        for (attempt in 2..4) {
            try {
                val c = java.net.URL(target).openConnection() as java.net.HttpURLConnection
                c.instanceFollowRedirects = true
                c.connectTimeout = 15_000
                c.readTimeout = 30_000
                headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
                try {
                    if (c.responseCode < 400) {
                        val t = c.inputStream.bufferedReader().use { it.readText() }
                        PultLog.add("видео через телефон: список частей получен со ${attempt}-й попытки")
                        return t
                    }
                } finally { c.disconnect() }
            } catch (e: java.io.IOException) {
                relayProblem("список частей: ${e.javaClass.simpleName}", target, attempt)
            }
            try { Thread.sleep(1000L * attempt) } catch (_: InterruptedException) {}
        }
        return null
    }

    fun registerRelay(headers: Map<String, String>): String {
        val token = UUID.randomUUID().toString().replace("-", "")
        relays[token] = headers
        return token
    }

    /**
     * The phone downloads the video for the TV: old TVs cannot open many HTTPS sites,
     * and some sites only answer with the right headers. HLS playlists are rewritten so that
     * every segment also goes through the phone.
     */
    private fun relay(s: IHTTPSession): Response {
        val token = s.uri.removePrefix("/r/").substringBefore('/')
        val headers = relays[token] ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "")
        var target = s.parameters["u"]?.firstOrNull()
            ?: return newFixedLengthResponse(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, "")
        // The app's own local address of the same video (used if the site refuses the direct link).
        val original = s.parameters["o"]?.firstOrNull()
        fun isLocal() = java.net.URL(target).host.let { it == "127.0.0.1" || it == "localhost" }
        // Torrent streams can take a long time to find peers before the first byte.
        var local = isLocal()
        noteRequest(token)
        if (started.add(token)) PultLog.add("ТВ начал загружать видео через телефон: ${java.net.URL(target).host}")
        // A short network hiccup or a busy server must not stop the film: try again a few times.
        var conn: java.net.HttpURLConnection
        var code: Int
        var attempt = 0
        while (true) {
            attempt++
            conn = java.net.URL(target).openConnection() as java.net.HttpURLConnection
            conn.instanceFollowRedirects = true
            conn.connectTimeout = 15_000
            conn.readTimeout = if (local) 300_000 else 30_000
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            s.headers["range"]?.let { conn.setRequestProperty("Range", it) }
            code = try { conn.responseCode } catch (e: java.io.IOException) {
                conn.disconnect()
                relayProblem("сеть: ${e.javaClass.simpleName} ${e.message.orEmpty()}", target, attempt)
                if (original != null && target != original && attempt >= 2) {
                    PultLog.add("прямая ссылка не открылась — беру видео через приложение")
                    target = original; local = isLocal(); attempt = 0
                    continue
                }
                if (attempt >= 4) throw e
                Thread.sleep(1000L * attempt)
                continue
            }
            if ((code >= 500 || code == 429) && attempt < 4) {
                conn.disconnect()
                relayProblem("сервер ответил $code", target, attempt)
                Thread.sleep(1000L * attempt)
                continue
            }
            if (code >= 400 && original != null && target != original) {
                conn.disconnect()
                relayProblem("сайт ответил $code на прямую ссылку — беру через приложение", target, attempt)
                target = original; local = isLocal(); attempt = 0
                continue
            }
            if (code >= 400) relayProblem("сервер ответил $code (видео не отдаётся — ссылка могла устареть)", target, attempt)
            else if (attempt > 1) PultLog.add("видео через телефон: со ${attempt}-й попытки получилось")
            break
        }
        val type = conn.contentType ?: "application/octet-stream"
        val stream = if (code >= 400) conn.errorStream else conn.inputStream
        val status = Response.Status.lookup(code) ?: Response.Status.OK
        val isPlaylist = type.contains("mpegurl", true) || target.substringBefore('?').endsWith(".m3u8", true) ||
            target.substringBefore('?').endsWith(".m3u", true)
        if (isPlaylist && code < 400 && stream != null) {
            val base = conn.url.toString()
            val host = s.headers["host"] ?: "127.0.0.1:$STREAM_PORT"
            fun via(u: String): String {
                val abs = try { java.net.URL(java.net.URL(base), u).toString() } catch (e: Exception) { u }
                val direct = Actions.unwrapLocal(abs)
                return if (direct != null)
                    "http://$host/r/$token?u=" + java.net.URLEncoder.encode(direct, "UTF-8") + "&o=" + java.net.URLEncoder.encode(abs, "UTF-8")
                else "http://$host/r/$token?u=" + java.net.URLEncoder.encode(abs, "UTF-8")
            }
            // A playlist cut off by a slow site: fetch it again instead of failing the whole video.
            val text = try { stream.bufferedReader().use { it.readText() } } catch (e: java.io.IOException) {
                conn.disconnect()
                relayProblem("список частей видео не дочитан (${e.javaClass.simpleName}) — загружаю заново", target, 1)
                fetchText(target, headers) ?: throw e
            }
            conn.disconnect()
            val out = text.lines().joinToString("\n") { line ->
                val t = line.trim()
                when {
                    t.isEmpty() -> line
                    t.startsWith("#") -> Regex("URI=\"([^\"]+)\"").replace(line) { m -> "URI=\"" + via(m.groupValues[1]) + "\"" }
                    else -> via(t)
                }
            }
            return newFixedLengthResponse(Response.Status.OK, "application/vnd.apple.mpegurl", out)
        }
        val len = conn.contentLengthLong
        // Torrent servers pause while they fetch pieces and sometimes drop the connection:
        // read ahead and reconnect, so the TV player never sees a break.
        // Parts of videos from sites too: a stalled download is picked up again from the same byte.
        val steady = stream != null && code < 400 && (local || Series.isTorrentStream(target) || conn.contentLengthLong > 0)
        val body: InputStream? = if (steady) {
            val start = if (code == 206) {
                conn.getHeaderField("Content-Range")?.substringAfter("bytes ")?.substringBefore('-')?.trim()?.toLongOrNull() ?: 0L
            } else 0L
            val endExclusive = if (len >= 0) start + len else -1L
            ReadAhead(stream!!, start, endExclusive) { offset ->
                val c2 = java.net.URL(target).openConnection() as java.net.HttpURLConnection
                c2.instanceFollowRedirects = true
                c2.connectTimeout = 15_000
                c2.readTimeout = 300_000
                headers.forEach { (k, v) -> c2.setRequestProperty(k, v) }
                c2.setRequestProperty("Range", "bytes=$offset-" + if (endExclusive > 0) "${endExclusive - 1}" else "")
                val rc = c2.responseCode
                // Resume only if the server really continued from [offset].
                if (rc == 206 || (rc == 200 && offset == 0L)) c2.inputStream else { c2.disconnect(); null }
            }
        } else stream
        val r = if (body == null) newFixedLengthResponse(status, type, "")
        else if (len >= 0) newFixedLengthResponse(status, type, body, len)
        else newChunkedResponse(status, type, body)
        conn.getHeaderField("Content-Range")?.let { r.addHeader("Content-Range", it) }
        r.addHeader("Accept-Ranges", "bytes")
        return r
    }

    override fun serve(s: IHTTPSession): Response {
        if (s.uri.startsWith("/p/")) {
            val text = playlists[s.uri.removePrefix("/p/").substringBefore('/')]
                ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "")
            return newFixedLengthResponse(Response.Status.OK, "application/vnd.apple.mpegurl", text)
        }
        if (s.uri.startsWith("/r/")) {
            return try { relay(s) } catch (e: Exception) {
                PultLog.add("видео через телефон: ошибка — ${e.javaClass.simpleName} ${e.message.orEmpty()}")
                newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, e.toString())
            }
        }
        val token = s.uri.removePrefix("/v/").substringBefore('/')
        val item = items[token]
            ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "not found")
        return try {
            serveItem(item, s.headers["range"])
        } catch (e: Exception) {
            newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, e.toString())
        }
    }

    private fun serveItem(item: Item, range: String?): Response {
        val size = item.size
        if (size <= 0) {
            // Size unknown: plain stream, no seeking.
            val input = ctx.contentResolver.openInputStream(item.uri)
                ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "")
            return newChunkedResponse(Response.Status.OK, item.mime, input)
        }

        var start = 0L
        var end = size - 1
        var partial = false
        if (range != null && range.startsWith("bytes=")) {
            val spec = range.removePrefix("bytes=").substringBefore(',').trim()
            val a = spec.substringBefore('-').trim()
            val b = spec.substringAfter('-', "").trim()
            if (a.isEmpty()) {
                val suffix = b.toLongOrNull() ?: 0L
                start = (size - suffix).coerceAtLeast(0)
            } else {
                start = a.toLongOrNull() ?: 0L
                if (b.isNotEmpty()) end = (b.toLongOrNull() ?: end).coerceAtMost(size - 1)
            }
            if (start >= size || start > end) {
                val r = newFixedLengthResponse(Response.Status.RANGE_NOT_SATISFIABLE, MIME_PLAINTEXT, "")
                r.addHeader("Content-Range", "bytes */$size")
                return r
            }
            partial = true
        }
        val length = end - start + 1
        val ch = item.channel
        val input: InputStream = if (ch != null) ChannelStream(ch, start, length) else (openAt(item.uri, start)
            ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, ""))
        val r = newFixedLengthResponse(
            if (partial) Response.Status.PARTIAL_CONTENT else Response.Status.OK,
            item.mime, input, length
        )
        r.addHeader("Accept-Ranges", "bytes")
        if (partial) r.addHeader("Content-Range", "bytes $start-$end/$size")
        return r
    }

    /** Opens the file already positioned at [offset] (fast seek when the file supports it). */
    private fun openAt(uri: Uri, offset: Long): InputStream? {
        try {
            val afd = ctx.contentResolver.openAssetFileDescriptor(uri, "r")
            if (afd != null) {
                val pfd = afd.parcelFileDescriptor
                val fis = ParcelFileDescriptor.AutoCloseInputStream(pfd)
                try {
                    val base = if (afd.startOffset > 0) afd.startOffset else 0L
                    fis.channel.position(base + offset)
                    return fis
                } catch (e: Exception) {
                    fis.close()
                }
            }
        } catch (_: Exception) {
        }
        // Fallback: slow skip for providers that only give a pipe.
        val input = ctx.contentResolver.openInputStream(uri) ?: return null
        var left = offset
        while (left > 0) {
            val n = input.skip(left)
            if (n <= 0) {
                if (input.read() < 0) break
                left -= 1
            } else {
                left -= n
            }
        }
        return input
    }
}

/**
 * Reads a torrent stream ahead of the TV player (up to [LIMIT] bytes) on its own thread.
 * When the source breaks, it reconnects from the same byte with [reopen] instead of ending the film.
 */
private class ReadAhead(
    first: InputStream,
    private var pos: Long,
    private val endExclusive: Long,
    private val reopen: (Long) -> InputStream?
) : InputStream() {
    companion object {
        const val LIMIT = 24L * 1024 * 1024
        const val MAX_FAILS = 40
        private val END = ByteArray(0)
    }

    private val queue = java.util.concurrent.LinkedBlockingQueue<ByteArray>()
    private val buffered = java.util.concurrent.atomic.AtomicLong(0)
    @Volatile private var closed = false
    @Volatile private var upstream: InputStream? = null
    private var cur: ByteArray? = null
    private var curPos = 0

    private val worker = Thread({ pump(first) }, "torrent-readahead").apply { isDaemon = true; start() }

    private fun pump(first: InputStream) {
        var input: InputStream? = first
        var fails = 0
        val buf = ByteArray(128 * 1024)
        try {
            while (!closed) {
                if (endExclusive >= 0 && pos >= endExclusive) break
                val inp = input ?: try { reopen(pos) } catch (e: Exception) { null }
                if (inp == null) {
                    if (++fails > MAX_FAILS) break
                    Thread.sleep(1500)
                    continue
                }
                input = inp
                upstream = inp
                val n = try { inp.read(buf) } catch (e: Exception) { -2 }
                if (n > 0) {
                    fails = 0
                    pos += n
                    queue.offer(buf.copyOf(n))
                    // Enough read ahead: wait until the TV takes some.
                    if (buffered.addAndGet(n.toLong()) > LIMIT) {
                        while (!closed && buffered.get() > LIMIT / 2) Thread.sleep(50)
                    }
                    continue
                }
                if (n == -1 && endExclusive < 0) break // normal end, size unknown
                try { inp.close() } catch (_: Exception) {}
                input = null
                if (closed || (endExclusive >= 0 && pos >= endExclusive)) break
                if (++fails > MAX_FAILS) break
                PultLog.add("поток прервался на ${pos / (1024 * 1024)} МБ, продолжаю с того же места ($fails)")
                Thread.sleep(1000)
            }
        } catch (_: InterruptedException) {
        } finally {
            try { input?.close() } catch (_: Exception) {}
            queue.offer(END)
        }
    }

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        while (true) {
            val c = cur
            if (c === END) return -1
            if (c != null && curPos < c.size) {
                val n = minOf(len, c.size - curPos)
                System.arraycopy(c, curPos, b, off, n)
                curPos += n
                buffered.addAndGet(-n.toLong())
                return n
            }
            if (closed) return -1
            cur = queue.take()
            curPos = 0
        }
    }

    override fun available(): Int = buffered.get().coerceIn(0, Int.MAX_VALUE.toLong()).toInt()

    override fun close() {
        closed = true
        worker.interrupt()
        try { upstream?.close() } catch (_: Exception) {} // wakes a read that waits for the torrent
    }
}

/** Keeps the phone streaming while the screen is off. */
class StreamService : Service() {

    companion object {
        @Volatile
        var server: StreamServer? = null

        @Synchronized
        fun ensureServer(c: Context): StreamServer {
            val cur = server
            if (cur != null && cur.isAlive) return cur
            val s = StreamServer(c.applicationContext)
            s.start(60_000, false)
            server = s
            val i = Intent(c, StreamService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i) else c.startService(i)
            } catch (_: Exception) {
            }
            return s
        }

        /** Updates the notification (what plays now, the button back to the app of the series). */
        fun refresh(c: Context) {
            if (server?.isAlive != true) return
            try {
                val i = Intent(c, StreamService::class.java)
                if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i) else c.startService(i)
            } catch (_: Exception) {
            }
        }

        fun stop(c: Context) {
            server?.stop()
            server = null
            c.stopService(Intent(c, StreamService::class.java))
        }
    }

    private var wifiLock: WifiManager.WifiLock? = null
    private var fastWifiLock: WifiManager.WifiLock? = null
    private var cpuLock: android.os.PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val channel = "stream"
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(channel, "Трансляция на ТВ", NotificationManager.IMPORTANCE_LOW)
            )
            Notification.Builder(this, channel)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val now = History.entries.firstOrNull { it.id == History.currentId } ?: History.entries.firstOrNull()
        builder
            .setContentTitle(now?.let { "На ТВ: ${it.name}" } ?: "Трансляция на ТВ")
            .setContentText(
                if (now?.pkg?.isNotBlank() == true) "Следующую серию выберите в «${now.source}» → Открыть в PultTV"
                else "Видео передаётся с телефона на телевизор"
            )
            .setSmallIcon(R.drawable.ic_stat)
            .setContentIntent(open)
            .setOngoing(true)
        // A button to go back to the app of the series (HD AlfaBox…) for the next episode.
        now?.pkg?.takeIf { it.isNotBlank() }?.let { pkg ->
            packageManager.getLaunchIntentForPackage(pkg)?.let { launch ->
                val pi = PendingIntent.getActivity(
                    this, 1, launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                builder.addAction(
                    Notification.Action.Builder(
                        android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_stat),
                        "Следующая серия → ${now.source}", pi
                    ).build()
                )
            }
        }
        val n = builder.build()
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(2, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(2, n)
            }
        } catch (_: Exception) {
        }
        if (wifiLock == null) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "pulttv-stream").apply {
                setReferenceCounted(false)
                acquire()
            }
            // Android 10+: keeps Wi-Fi fast and awake with the screen off.
            if (Build.VERSION.SDK_INT >= 29) {
                fastWifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "pulttv-stream-fast").apply {
                    setReferenceCounted(false)
                    try { acquire() } catch (_: Exception) {}
                }
            }
        }
        // The phone must not fall asleep in the middle of a film (screen off, torrent relay).
        if (cpuLock == null) {
            cpuLock = getSystemService(android.os.PowerManager::class.java)
                .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "pulttv:stream").apply {
                    setReferenceCounted(false)
                    acquire(6 * 60 * 60 * 1000L) // released on stop; at most 6 hours
                }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        wifiLock?.let { if (it.isHeld) it.release() }
        wifiLock = null
        fastWifiLock?.let { if (it.isHeld) it.release() }
        fastWifiLock = null
        cpuLock?.let { if (it.isHeld) it.release() }
        cpuLock = null
        super.onDestroy()
    }
}
