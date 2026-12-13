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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        view = PlayerView(this)
        setContentView(view)
        val p = ExoPlayer.Builder(this).build()
        p.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                Toast.makeText(this@PlayerActivity, "Ошибка видео: ${error.errorCodeName}", Toast.LENGTH_LONG).show()
            }
        })
        player = p
        view.player = p
        PlayerControl.attach(p, this, view)
        load(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        load(intent)
    }

    private fun load(i: Intent?) {
        val url = i?.getStringExtra("url") ?: return
        val title = i.getStringExtra("title").orEmpty()
        PlayerControl.title = title
        val item = MediaItem.Builder()
            .setUri(url)
            .setMediaMetadata(MediaMetadata.Builder().setTitle(title).build())
            .build()
        player?.apply {
            setMediaItem(item)
            prepare()
            playWhenReady = true
        }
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
        player?.pause()
    }

    override fun onDestroy() {
        player?.let {
            PlayerControl.detach(it)
            it.release()
        }
        player = null
        super.onDestroy()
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
