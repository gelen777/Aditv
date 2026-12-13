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
        val target = s.parameters["u"]?.firstOrNull()
            ?: return newFixedLengthResponse(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, "")
        val conn = java.net.URL(target).openConnection() as java.net.HttpURLConnection
        conn.instanceFollowRedirects = true
        conn.connectTimeout = 15_000
        // Torrent streams can take a long time to find peers before the first byte.
        val local = java.net.URL(target).host.let { it == "127.0.0.1" || it == "localhost" }
        conn.readTimeout = if (local) 300_000 else 30_000
        headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
        s.headers["range"]?.let { conn.setRequestProperty("Range", it) }
        val code = conn.responseCode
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
                return "http://$host/r/$token?u=" + java.net.URLEncoder.encode(abs, "UTF-8")
            }
            val text = stream.bufferedReader().use { it.readText() }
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
        val r = if (stream == null) newFixedLengthResponse(status, type, "")
        else if (len >= 0) newFixedLengthResponse(status, type, stream, len)
        else newChunkedResponse(status, type, stream)
        conn.getHeaderField("Content-Range")?.let { r.addHeader("Content-Range", it) }
        r.addHeader("Accept-Ranges", "bytes")
        return r
    }

    override fun serve(s: IHTTPSession): Response {
        if (s.uri.startsWith("/r/")) {
            return try { relay(s) } catch (e: Exception) {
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

        fun stop(c: Context) {
            server?.stop()
            server = null
            c.stopService(Intent(c, StreamService::class.java))
        }
    }

    private var wifiLock: WifiManager.WifiLock? = null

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
        val n = builder
            .setContentTitle("Трансляция на ТВ")
            .setContentText("Видео передаётся с телефона на телевизор")
            .setSmallIcon(R.drawable.ic_stat)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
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
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        wifiLock?.let { if (it.isHeld) it.release() }
        wifiLock = null
        super.onDestroy()
    }
}
