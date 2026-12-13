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

    private data class Item(val uri: Uri, val mime: String, val size: Long)

    private val items = ConcurrentHashMap<String, Item>()

    fun register(uri: Uri, mime: String, size: Long): String {
        val token = UUID.randomUUID().toString().replace("-", "")
        items[token] = Item(uri, mime, size)
        return token
    }

    override fun serve(s: IHTTPSession): Response {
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
        val input = openAt(item.uri, start)
            ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "")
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
