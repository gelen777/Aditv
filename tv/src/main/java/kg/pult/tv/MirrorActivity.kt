package kg.pult.tv

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Shows the phone screen on the TV.
 * The phone sends an H.264 video stream over TCP (port 8767); the TV decodes it in hardware.
 * Packet: [type:1][length:4][pts:8][data]. type 0 = video, 1 = codec config, 2 = size (w,h).
 */
class MirrorActivity : Activity(), SurfaceHolder.Callback {

    companion object {
        const val PORT = 8767
        private const val TAG = "PultTV-Mirror"

        @Volatile
        var active: MirrorActivity? = null

        /** Part of the phone picture to show (left, top, right, bottom as 0…1), or null = whole picture. */
        fun crop(c: Context): FloatArray? {
            val raw = c.getSharedPreferences("pult", Context.MODE_PRIVATE).getString("mirrorCrop", null) ?: return null
            val v = raw.split(',').mapNotNull { it.toFloatOrNull() }
            if (v.size != 4 || v[2] <= v[0] || v[3] <= v[1]) return null
            return v.toFloatArray()
        }

        fun mode(c: Context): String =
            c.getSharedPreferences("pult", Context.MODE_PRIVATE).getString("mirrorMode", "fit") ?: "fit"

        fun start(c: Context) {
            if (active != null) return
            Ui.start(c, Intent(c, MirrorActivity::class.java))
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var frame: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var status: TextView

    @Volatile private var surface: Surface? = null
    private val surfaceReady = CountDownLatch(1)
    @Volatile private var server: ServerSocket? = null
    @Volatile private var socket: Socket? = null
    @Volatile private var closing = false
    private val sound = Sound()

    /**
     * Plays the phone's sound. Chunks go through a small queue to a separate thread,
     * so audio never slows the picture; if the queue overflows, the oldest sound is dropped (keeps lip-sync).
     */
    private class Sound {
        private val queue = java.util.concurrent.ArrayBlockingQueue<ByteArray>(25)
        @Volatile private var track: android.media.AudioTrack? = null
        @Volatile private var running = false

        fun start(rate: Int, channels: Int) {
            stop()
            val ch = if (channels == 1) android.media.AudioFormat.CHANNEL_OUT_MONO else android.media.AudioFormat.CHANNEL_OUT_STEREO
            val min = android.media.AudioTrack.getMinBufferSize(rate, ch, android.media.AudioFormat.ENCODING_PCM_16BIT)
            @Suppress("DEPRECATION")
            val t = android.media.AudioTrack(
                android.media.AudioManager.STREAM_MUSIC, rate, ch,
                android.media.AudioFormat.ENCODING_PCM_16BIT, maxOf(min * 2, 16_384),
                android.media.AudioTrack.MODE_STREAM
            )
            if (t.state != android.media.AudioTrack.STATE_INITIALIZED) { t.release(); return }
            t.play()
            track = t
            running = true
            queue.clear()
            Thread({
                while (running) {
                    val chunk = try { queue.poll(200, TimeUnit.MILLISECONDS) } catch (e: InterruptedException) { null } ?: continue
                    try { t.write(chunk, 0, chunk.size) } catch (_: Exception) { break }
                }
            }, "mirror-sound").start()
        }

        fun push(data: ByteArray, len: Int) {
            if (!running) return
            val copy = data.copyOf(len)
            while (!queue.offer(copy)) queue.poll()
        }

        fun stop() {
            running = false
            queue.clear()
            track?.let { try { it.stop() } catch (_: Exception) {}; it.release() }
            track = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        active = this
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        frame = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        surfaceView = SurfaceView(this)
        frame.addView(
            surfaceView,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER)
        )
        status = TextView(this).apply {
            text = "Жду изображение с телефона…"
            setTextColor(Color.WHITE)
            textSize = 24f
        }
        frame.addView(
            status,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        )
        setContentView(frame)
        @Suppress("DEPRECATION")
        frame.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        surfaceView.holder.addCallback(this)
        Thread({ receive() }, "mirror").start()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surface = holder.surface
        surfaceReady.countDown()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surface = null
        close()
    }

    private fun receive() {
        try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(PORT))
            ss.soTimeout = 60_000
            server = ss
            val s = try { ss.accept() } finally { try { ss.close() } catch (_: Exception) {} }
            socket = s
            s.tcpNoDelay = true
            s.soTimeout = 15_000
            main.post { status.visibility = View.GONE }
            surfaceReady.await(5, TimeUnit.SECONDS)

            val input = DataInputStream(BufferedInputStream(s.getInputStream(), 1 shl 16))
            val info = MediaCodec.BufferInfo()
            var buf = ByteArray(1 shl 20)
            var codec: MediaCodec? = null
            try {
                while (!closing) {
                    val type = input.readByte().toInt()
                    val len = input.readInt()
                    val pts = input.readLong()
                    if (len < 0 || len > 32_000_000) throw IOException("bad packet")
                    if (buf.size < len) buf = ByteArray(len)
                    input.readFully(buf, 0, len)
                    when (type) {
                        2 -> {
                            val bb = ByteBuffer.wrap(buf, 0, 8)
                            val w = bb.int
                            val h = bb.int
                            codec?.let { try { it.stop() } catch (_: Exception) {}; it.release() }
                            codec = createDecoder(w, h)
                            main.post { fit(w, h) }
                        }
                        4 -> {
                            val bb = ByteBuffer.wrap(buf, 0, 8)
                            sound.start(bb.int, bb.int)
                        }
                        3 -> sound.push(buf, len)
                        0, 1 -> {
                            val c = codec ?: continue
                            queue(c, buf, len, pts, if (type == 1) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0, info)
                            drain(c, info)
                        }
                    }
                }
            } finally {
                codec?.let { try { it.stop() } catch (_: Exception) {}; it.release() }
                sound.stop()
            }
        } catch (e: Exception) {
            if (!closing) Log.w(TAG, "mirror ended", e)
        } finally {
            close()
            main.post { if (!isFinishing) finish() }
        }
    }

    private fun createDecoder(w: Int, h: Int): MediaCodec {
        val out = surface ?: throw IOException("no surface")
        val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h)
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, w * h)
        if (Build.VERSION.SDK_INT >= 30) f.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        c.configure(f, out, null, 0)
        c.start()
        return c
    }

    private fun queue(c: MediaCodec, data: ByteArray, len: Int, pts: Long, flags: Int, info: MediaCodec.BufferInfo) {
        var tries = 0
        while (!closing && tries < 50) {
            val idx = c.dequeueInputBuffer(10_000)
            if (idx >= 0) {
                val ib = c.getInputBuffer(idx) ?: return
                ib.clear()
                if (ib.capacity() < len) {
                    // Frame bigger than the decoder buffer: skip it (next key frame fixes the picture).
                    c.queueInputBuffer(idx, 0, 0, pts, 0)
                    return
                }
                ib.put(data, 0, len)
                c.queueInputBuffer(idx, 0, len, pts, flags)
                return
            }
            drain(c, info)
            tries++
        }
    }

    private fun drain(c: MediaCodec, info: MediaCodec.BufferInfo) {
        while (true) {
            val o = c.dequeueOutputBuffer(info, 0)
            when {
                o >= 0 -> c.releaseOutputBuffer(o, true)
                o == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                else -> {} // format / buffers changed: keep draining
            }
        }
    }

    private var videoW = 0
    private var videoH = 0

    /**
     * Picture size on the TV:
     *  fit     — whole picture, black bars where proportions differ;
     *  fill    — whole TV screen, edges of the picture are cut off;
     *  stretch — whole TV screen, picture is stretched.
     */
    private fun fit(w: Int, h: Int) {
        videoW = w; videoH = h
        val fw = if (frame.width > 0) frame.width else resources.displayMetrics.widthPixels
        val fh = if (frame.height > 0) frame.height else resources.displayMetrics.heightPixels
        val lp = surfaceView.layoutParams as FrameLayout.LayoutParams
        // "Only video": show just a part of the phone picture (the video area), only while the phone is upright.
        val crop = crop(this)
        val useCrop = crop != null && h > w
        val l = if (useCrop) crop!![0] else 0f
        val t = if (useCrop) crop!![1] else 0f
        val r = if (useCrop) crop!![2] else 1f
        val b = if (useCrop) crop!![3] else 1f
        val partW = w * (r - l)
        val partH = h * (b - t)
        val mode = mode(this)
        val sx: Float
        val sy: Float
        when (mode) {
            "stretch" -> { sx = fw / partW; sy = fh / partH }
            "fill" -> { val k = maxOf(fw / partW, fh / partH); sx = k; sy = k }
            else -> { val k = minOf(fw / partW, fh / partH); sx = k; sy = k }
        }
        lp.width = (w * sx).toInt()
        lp.height = (h * sy).toInt()
        lp.gravity = Gravity.TOP or Gravity.START
        // Put the chosen part in the middle of the TV screen; the rest falls outside and is not visible.
        lp.leftMargin = (fw / 2f - (l + r) / 2f * w * sx).toInt()
        lp.topMargin = (fh / 2f - (t + b) / 2f * h * sy).toInt()
        surfaceView.layoutParams = lp
    }

    fun setCrop(c: FloatArray?) {
        val p = getSharedPreferences("pult", MODE_PRIVATE).edit()
        if (c == null) p.remove("mirrorCrop") else p.putString("mirrorCrop", c.joinToString(","))
        p.apply()
        main.post { if (videoW > 0) fit(videoW, videoH) }
    }

    fun setMode(m: String) {
        getSharedPreferences("pult", MODE_PRIVATE).edit().putString("mirrorMode", m).apply()
        main.post { if (videoW > 0) fit(videoW, videoH) }
    }

    private fun close() {
        closing = true
        try { server?.close() } catch (_: Exception) {}
        try { socket?.close() } catch (_: Exception) {}
    }

    override fun onStop() {
        super.onStop()
        close()
        if (!isFinishing) finish()
    }

    override fun onDestroy() {
        close()
        if (active === this) active = null
        super.onDestroy()
    }
}
