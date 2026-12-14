package kg.pult.tv

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import android.widget.Toast
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.MimeTypes
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class PlayerActivity : Activity() {

    companion object {
        fun start(
            c: Context, url: String, title: String?, headers: String? = null, mime: String? = null,
            list: String? = null, start: Int = 0, pos: Long = 0
        ) {
            val i = Intent(c, PlayerActivity::class.java)
                .putExtra("url", url)
                .putExtra("title", title ?: "")
                .putExtra("headers", headers ?: "")
                .putExtra("mime", mime ?: "")
                .putExtra("list", list ?: "")
                .putExtra("start", start)
                .putExtra("pos", pos)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            Ui.start(c, i)
        }
    }

    private lateinit var view: PlayerView
    private var player: ExoPlayer? = null
    private var url: String? = null
    private var title: String = ""
    private var headers: Map<String, String> = emptyMap()
    private var mime: String = ""
    /** Episodes (url to title): the player goes to the next one by itself. */
    private var items: List<Pair<String, String>> = emptyList()
    private var resumeIndex = 0
    private var resumePosition = 0L
    private var resumePlaying = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        view = PlayerView(this)
        view.keepScreenOn = true
        setContentView(view)
        takeIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        takeIntent(intent)
        player?.let { load(it) }
    }

    private fun takeIntent(i: Intent?) {
        val u = i?.getStringExtra("url") ?: return
        url = u
        title = i.getStringExtra("title").orEmpty()
        mime = i.getStringExtra("mime").orEmpty()
        headers = try {
            val j = org.json.JSONObject(i.getStringExtra("headers").orEmpty().ifBlank { "{}" })
            j.keys().asSequence().associateWith { j.optString(it) }
        } catch (e: Exception) { emptyMap() }
        items = try {
            val a = org.json.JSONArray(i.getStringExtra("list").orEmpty().ifBlank { "[]" })
            (0 until a.length()).map { a.getJSONObject(it) }.map { it.getString("u") to it.optString("t") }
        } catch (e: Exception) { emptyList() }
        if (items.isEmpty()) items = listOf(u to title)
        resumeIndex = i.getIntExtra("start", 0).coerceIn(0, items.size - 1)
        resumePosition = i.getLongExtra("pos", 0L).coerceAtLeast(0L)
        resumePlaying = true
    }

    // ---- episodes without leaving the player: CH+/CH−, ⏭/⏮ on the remote, list on «Меню»

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        val p = player
        if (p != null && items.size > 1 && event.action == android.view.KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                android.view.KeyEvent.KEYCODE_MEDIA_NEXT, android.view.KeyEvent.KEYCODE_CHANNEL_UP -> {
                    if (p.hasNextMediaItem()) p.seekToNextMediaItem() else toast("Это последняя серия")
                    return true
                }
                android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS, android.view.KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                    if (p.hasPreviousMediaItem()) p.seekToPreviousMediaItem() else toast("Это первая серия")
                    return true
                }
                android.view.KeyEvent.KEYCODE_MENU, android.view.KeyEvent.KEYCODE_GUIDE, android.view.KeyEvent.KEYCODE_INFO -> {
                    showEpisodes()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()

    /** List of all episodes over the video: pick one with OK, the video does not stop meanwhile. */
    fun showEpisodes() {
        val p = player ?: return
        if (items.size < 2) return
        val names = items.mapIndexed { n, (_, t) ->
            (if (n == p.currentMediaItemIndex) "▶ " else "    ") + t.ifBlank { "Серия ${n + 1}" }
        }.toTypedArray()
        val d = android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Серии · ${items.size}")
            .setItems(names) { _, n -> player?.seekTo(n, 0) }
            .setNegativeButton("Закрыть", null)
            .create()
        d.show()
        d.listView?.setSelection(p.currentMediaItemIndex)
    }

    /** The player exists only while the screen is visible: decoder and memory are freed on leaving. */
    override fun onStart() {
        super.onStart()
        if (player == null) {
            // Moderate buffer: enough for smooth Wi-Fi playback without eating the TV's small RAM.
            val loadControl = DefaultLoadControl.Builder()
                .setBufferDurationsMs(15_000, 40_000, 1_500, 3_000)
                .build()
            val p = ExoPlayer.Builder(this)
                .setLoadControl(loadControl)
                .build()
            p.addListener(object : Player.Listener {
                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    val t = items.getOrNull(p.currentMediaItemIndex)?.second.orEmpty()
                    if (t.isNotBlank()) {
                        PlayerControl.title = t
                        title = t
                    }
                    url = items.getOrNull(p.currentMediaItemIndex)?.first ?: url
                    PlayerControl.lastError = ""
                    if (items.size > 1) SeriesActivity.index = p.currentMediaItemIndex
                    if (items.size > 1 && reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) {
                        Toast.makeText(this@PlayerActivity, "Серии: CH+/CH− или ⏭/⏮, список — кнопка «Меню»", Toast.LENGTH_LONG).show()
                    }
                    if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && t.isNotBlank()) {
                        Toast.makeText(this@PlayerActivity, "Следующая серия: $t", Toast.LENGTH_LONG).show()
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    // Find the real reason: HTTP code and server, SSL, connection…
                    var c: Throwable? = error
                    var root = ""
                    var http = 0
                    var host = ""
                    while (c != null) {
                        if (c is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) {
                            http = c.responseCode
                            host = c.dataSpec.uri.host.orEmpty()
                        } else if (c is androidx.media3.datasource.HttpDataSource.HttpDataSourceException && host.isEmpty()) {
                            host = c.dataSpec.uri.host.orEmpty()
                        }
                        root = c.javaClass.simpleName + (c.message?.let { ": " + it.take(80) } ?: "")
                        c = c.cause
                    }
                    val viaPhone = (url ?: "").contains(":8766/")
                    val where = if (viaPhone) "через телефон" else "напрямую"
                    val reason = when {
                        http > 0 -> "сервер ответил ошибкой $http" + (if (host.isNotEmpty()) " ($host)" else "")
                        root.contains("SSL", true) || root.contains("Certificate", true) -> "ТВ не доверяет сайту (сертификаты)"
                        error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
                            "нет связи с сервером" + (if (host.isNotEmpty()) " ($host)" else "")
                        error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
                            error.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED -> "это не видео (возможно, реклама)"
                        error.errorCode in 4000..4999 -> "ТВ не поддерживает формат этого видео"
                        else -> error.errorCodeName
                    }
                    PlayerControl.lastError = "Не открылось ($where): $reason"
                    PlayerControl.lastErrorViaPhone = viaPhone
                    Toast.makeText(
                        this@PlayerActivity,
                        "Не открылось ($where): $reason" + if (!viaPhone && error.errorCode < 4000) " — пробую через телефон…" else "",
                        Toast.LENGTH_LONG
                    ).show()
                }
            })
            player = p
            view.player = p
            PlayerControl.attach(p, this, view)
            load(p)
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun load(p: ExoPlayer) {
        if (url == null) return
        val start = resumeIndex.coerceIn(0, items.size - 1)
        PlayerControl.title = items[start].second.ifBlank { title }
        PlayerControl.lastError = ""
        // Some sites need the same headers the app used (User-Agent, Referer, Cookie).
        val ua = headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value
            ?: "Mozilla/5.0 (Linux; Android) PultTV"
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(ua)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            // Torrent streams can wait a long time for peers before the first bytes.
            .setReadTimeoutMs(60_000)
            .setDefaultRequestProperties(headers.filterKeys { !it.equals("User-Agent", true) })
        // A torrent may stall for a while: retry loading many times (about a minute) before giving up.
        val factory = DefaultMediaSourceFactory(DefaultDataSource.Factory(this, http))
            .setLoadErrorHandlingPolicy(androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy(15))
        val sources = items.map { (u, t) ->
            val builder = MediaItem.Builder()
                .setUri(u)
                .setMediaMetadata(MediaMetadata.Builder().setTitle(t.ifBlank { title }).build())
            // Stream type hint from the app (links to HLS/DASH often have no file extension).
            when {
                mime.contains("mpegurl", true) || u.contains(".m3u8", true) -> builder.setMimeType(MimeTypes.APPLICATION_M3U8)
                mime.contains("dash", true) || u.contains(".mpd", true) -> builder.setMimeType(MimeTypes.APPLICATION_MPD)
            }
            factory.createMediaSource(builder.build())
        }
        p.setMediaSources(sources, start, resumePosition)
        p.prepare()
        p.playWhenReady = resumePlaying
    }

    override fun onResume() {
        super.onResume()
        PlayerControl.isForeground = true
    }

    override fun onPause() {
        super.onPause()
        PlayerControl.isForeground = false
    }

    override fun onStop() {
        super.onStop()
        player?.let {
            resumeIndex = it.currentMediaItemIndex
            resumePosition = it.currentPosition
            resumePlaying = it.playWhenReady
            PlayerControl.detach(it)
            view.player = null
            it.release()
        }
        player = null
    }

}

/** Lets the HTTP server (background threads) control the player on the main thread. */
object PlayerControl {
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var player: ExoPlayer? = null
    @Volatile private var activity: Activity? = null
    @Volatile private var view: PlayerView? = null
    @Volatile var title: String = ""
    @Volatile var lastError: String = ""
    @Volatile var lastErrorViaPhone: Boolean = false
    @Volatile var isForeground: Boolean = false

    val isActive: Boolean get() = player != null

    fun attach(p: ExoPlayer, a: Activity, v: PlayerView) {
        player = p; activity = a; view = v
    }

    fun detach(p: ExoPlayer) {
        if (player === p) {
            player = null; activity = null; view = null; isForeground = false
        }
    }

    fun command(c: String, ms: Long?) {
        main.post {
            val p = player ?: return@post
            when (c) {
                "playpause" -> if (p.isPlaying) p.pause() else p.play()
                "play" -> p.play()
                "pause" -> p.pause()
                "stop" -> activity?.finish()
                "seek" -> if (ms != null) p.seekTo(ms.coerceAtLeast(0))
                "fwd" -> p.seekTo(p.currentPosition + (ms ?: 10_000))
                "rew" -> p.seekTo((p.currentPosition - (ms ?: 10_000)).coerceAtLeast(0))
                "controls" -> view?.showController()
                "next" -> if (p.hasNextMediaItem()) p.seekToNextMediaItem()
                "prev" -> if (p.hasPreviousMediaItem()) p.seekToPreviousMediaItem()
                "item" -> if (ms != null && ms in 0 until p.mediaItemCount) p.seekTo(ms.toInt(), 0)
                "episodes" -> (activity as? PlayerActivity)?.showEpisodes()
            }
        }
    }

    fun status(): JSONObject {
        var o = JSONObject().put("active", false)
        val latch = CountDownLatch(1)
        main.post {
            player?.let {
                o = JSONObject()
                    .put("active", true)
                    .put("playing", it.isPlaying)
                    .put("position", it.currentPosition)
                    .put("duration", if (it.duration == C.TIME_UNSET) 0 else it.duration)
                    .put("title", title)
                    .put("error", lastError)
                    .put("index", it.currentMediaItemIndex)
                    .put("count", it.mediaItemCount)
            }
            latch.countDown()
        }
        latch.await(1, TimeUnit.SECONDS)
        return o
    }
}
