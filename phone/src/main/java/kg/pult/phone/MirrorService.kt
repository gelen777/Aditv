package kg.pult.phone

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Shows the phone screen on the TV: captures the screen (MediaProjection),
 * compresses it to H.264 in hardware and sends it to PultTV on the TV (port 8767).
 */
class MirrorService : Service() {

    companion object {
        private const val TAG = "PultTV-Mirror"
        const val MIRROR_PORT = 8767
        private const val MAX_SIDE = 1280

        var running by mutableStateOf(false)

        fun start(c: Context, code: Int, data: Intent, tv: Tv) {
            val i = Intent(c, MirrorService::class.java)
                .putExtra("code", code)
                .putExtra("data", data)
                .putExtra("host", tv.host)
                .putExtra("port", tv.port)
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i) else c.startService(i)
        }

        fun stop(c: Context) {
            c.startService(Intent(c, MirrorService::class.java).setAction("stop"))
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    @Volatile private var stopping = false
    private var finished = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") {
            finish()
            return START_NOT_STICKY
        }
        if (projection != null) return START_NOT_STICKY
        // Android requires the foreground notification BEFORE the screen capture starts.
        startAsForeground()

        val code = intent?.getIntExtra("code", 0) ?: 0
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra("data", Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra("data")
        }
        val host = intent?.getStringExtra("host")
        val port = intent?.getIntExtra("port", TV_PORT) ?: TV_PORT
        if (data == null || host == null) {
            finish()
            return START_NOT_STICKY
        }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val p = try { mpm.getMediaProjection(code, data) } catch (e: Exception) { null }
        if (p == null) {
            AppState.message = "Не удалось начать показ экрана"
            finish()
            return START_NOT_STICKY
        }
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                finish()
            }
        }, main)
        projection = p
        stopping = false
        finished = false
        running = true

        Thread({
            try {
                stream(p, Tv(host, host, port))
            } catch (e: Exception) {
                Log.w(TAG, "mirror stopped", e)
                if (!stopping) AppState.message = "Показ экрана остановлен: ${AppState.friendly(e)}"
            } finally {
                main.post { finish() }
            }
        }, "mirror").start()
        return START_NOT_STICKY
    }

    private fun startAsForeground() {
        val channel = "mirror"
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(channel, "Экран на ТВ", NotificationManager.IMPORTANCE_LOW)
            )
            Notification.Builder(this, channel)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, MirrorService::class.java).setAction("stop"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = builder
            .setContentTitle("Экран телефона на ТВ")
            .setContentText("Нажмите, чтобы остановить")
            .setSmallIcon(R.drawable.ic_stat)
            .setContentIntent(stopIntent)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(3, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(3, n)
        }
    }

    /** Screen size for the stream: real size, scaled to at most 1280 px, multiple of 16. */
    private fun targetSize(): Pair<Int, Int> {
        val d = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val p = Point()
        @Suppress("DEPRECATION")
        d.getRealSize(p)
        val scale = min(1.0, MAX_SIDE.toDouble() / max(p.x, p.y))
        fun r(v: Int) = max(16, (v * scale / 16).roundToInt() * 16)
        return r(p.x) to r(p.y)
    }

    private fun connect(tv: Tv): Socket {
        // Ask the TV to open its "phone screen" window, then connect to it.
        TvClient(tv).get("/mirror/start")
        var last: Exception? = null
        repeat(40) {
            if (stopping) throw InterruptedException()
            try {
                val s = Socket()
                s.connect(InetSocketAddress(tv.host, MIRROR_PORT), 1500)
                return s
            } catch (e: Exception) {
                last = e
                Thread.sleep(250)
            }
        }
        throw last ?: IllegalStateException("ТВ не отвечает")
    }

    private fun stream(p: MediaProjection, tv: Tv) {
        val socket = connect(tv)
        socket.tcpNoDelay = true
        val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 1 shl 16))
        val dpi = resources.displayMetrics.densityDpi
        var vd: VirtualDisplay? = null
        var chunk = ByteArray(1 shl 18)
        var size = targetSize()
        try {
            while (!stopping) {
                val (w, h) = size
                // Tell the TV the picture size (changes when the phone is rotated).
                out.writeByte(2); out.writeInt(8); out.writeLong(0); out.writeInt(w); out.writeInt(h)
                out.flush()

                val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000)
                    setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                    // Keep sending frames when the screen does not change (static picture).
                    setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000)
                }
                val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val surface = enc.createInputSurface()
                enc.start()
                val display = vd
                if (display == null) {
                    vd = p.createVirtualDisplay(
                        "PultTV", w, h, dpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null
                    )
                } else {
                    // Android 14+ allows only one virtual display per capture: reuse it.
                    display.resize(w, h, dpi)
                    display.surface = surface
                }

                val info = MediaCodec.BufferInfo()
                var lastCheck = SystemClock.elapsedRealtime()
                try {
                    while (!stopping) {
                        val idx = enc.dequeueOutputBuffer(info, 100_000)
                        if (idx >= 0) {
                            val buf = enc.getOutputBuffer(idx)
                            if (buf != null && info.size > 0) {
                                if (chunk.size < info.size) chunk = ByteArray(info.size)
                                buf.position(info.offset)
                                buf.limit(info.offset + info.size)
                                buf.get(chunk, 0, info.size)
                                val type = if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) 1 else 0
                                out.writeByte(type)
                                out.writeInt(info.size)
                                out.writeLong(info.presentationTimeUs)
                                out.write(chunk, 0, info.size)
                                out.flush()
                            }
                            enc.releaseOutputBuffer(idx, false)
                        }
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastCheck > 700) {
                            lastCheck = now
                            val ns = targetSize()
                            if (ns != size) {
                                size = ns
                                break
                            }
                        }
                    }
                } finally {
                    try { vd?.surface = null } catch (_: Exception) {}
                    try { enc.stop() } catch (_: Exception) {}
                    enc.release()
                    surface.release()
                }
            }
        } finally {
            try { vd?.release() } catch (_: Exception) {}
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun finish() {
        if (finished) return
        finished = true
        stopping = true
        running = false
        try { projection?.stop() } catch (_: Exception) {}
        projection = null
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE) else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }
}
