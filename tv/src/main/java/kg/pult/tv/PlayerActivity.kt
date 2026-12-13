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
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class PlayerActivity : Activity() {

    companion object {
        fun start(c: Context, url: String, title: String?) {
            val i = Intent(c, PlayerActivity::class.java)
                .putExtra("url", url)
                .putExtra("title", title ?: "")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            c.startActivity(i)
        }
    }

    private lateinit var view: PlayerView
    private var player: ExoPlayer? = null
    private var url: String? = null
    private var title: String = ""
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
        resumePosition = 0L
        resumePlaying = true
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
                override fun onPlayerError(error: PlaybackException) {
                    Toast.makeText(this@PlayerActivity, "Ошибка видео: ${error.errorCodeName}", Toast.LENGTH_LONG).show()
                }
            })
            player = p
            view.player = p
            PlayerControl.attach(p, this, view)
            load(p)
        }
    }

    private fun load(p: ExoPlayer) {
        val u = url ?: return
        PlayerControl.title = title
        val item = MediaItem.Builder()
            .setUri(u)
            .setMediaMetadata(MediaMetadata.Builder().setTitle(title).build())
            .build()
        p.setMediaItem(item, resumePosition)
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
            }
            latch.countDown()
        }
        latch.await(1, TimeUnit.SECONDS)
        return o
    }
}
