package kg.pult.tv

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

/**
 * A series on the TV: list of episodes (chosen with the TV remote or from the phone).
 * Every episode opens in the SAME player; when an episode ends, the next one starts by itself.
 * Just Player reports the end of a video back to us (MX Player "return_result" API).
 */
class SeriesActivity : ComponentActivity() {

    companion object {
        private const val REQ = 41
        @Volatile var index = 0
        @Volatile var count = 0
        @Volatile var isOpen = false

        fun start(c: Context, list: String, start: Int, player: String, headers: String?, mime: String?, pos: Long = 0) {
            val i = Intent(c, SeriesActivity::class.java)
                .putExtra("pos", pos)
                .putExtra("list", list)
                .putExtra("start", start)
                .putExtra("player", player)
                .putExtra("headers", headers ?: "")
                .putExtra("mime", mime ?: "")
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            Ui.start(c, i)
        }
    }

    private var items by mutableStateOf<List<Pair<String, String>>>(emptyList())
    private var current by mutableIntStateOf(0)
    private var focusTick by mutableIntStateOf(0)
    private var player = "pultv"
    private var headers = ""
    private var mime = ""
    private var listJson = "[]"
    /** Position to continue from, only for the first episode played after a request. */
    private var startPos = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isOpen = true
        take(intent)
        setContent { TvTheme { Screen() } }
        if (savedInstanceState == null) play(current)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        take(intent)
        play(current)
    }

    override fun onResume() {
        super.onResume()
        // Back from the built-in player: it may have moved on to later episodes by itself.
        if (player == "pultv") current = index.coerceIn(0, (items.size - 1).coerceAtLeast(0))
        focusTick++
    }

    override fun onDestroy() {
        isOpen = false
        count = 0
        super.onDestroy()
    }

    private fun take(i: Intent) {
        listJson = i.getStringExtra("list").orEmpty().ifBlank { "[]" }
        items = try {
            val a = JSONArray(listJson)
            (0 until a.length()).map { a.getJSONObject(it) }.map { it.getString("u") to it.optString("t") }
        } catch (e: Exception) { emptyList() }
        player = i.getStringExtra("player").orEmpty().ifBlank { "pultv" }
        headers = i.getStringExtra("headers").orEmpty()
        mime = i.getStringExtra("mime").orEmpty()
        current = i.getIntExtra("start", 0).coerceIn(0, (items.size - 1).coerceAtLeast(0))
        startPos = i.getLongExtra("pos", 0L)
        count = items.size
        index = current
    }

    private fun play(n: Int) {
        val (u, t) = items.getOrNull(n) ?: return
        val pos = startPos
        startPos = 0L
        current = n
        index = n
        TvLog.add("серия ${n + 1}/${items.size} в плеере $player: $t")
        if (player == "pultv") {
            PlayerActivity.start(this, u, t, headers, mime, listJson, n, pos)
            return
        }
        val justOk = player == "just" && ExternalPlayer.isInstalled(this, ExternalPlayer.JUST_PLAYER)
        // The type Just Player really accepts (Android 7 compares types case-sensitively).
        val i = (if (justOk) ExternalPlayer.resolvable(this, ExternalPlayer.JUST_PLAYER, u, mime) else null)
            ?: Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(u), "video/*")
        if (pos > 0) i.putExtra("position", pos.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        i.putExtra("title", t)
            .putExtra(Intent.EXTRA_TITLE, t)
            .putExtra("return_result", true)
        try {
            val j = JSONObject(headers.ifBlank { "{}" })
            if (j.length() > 0) {
                val arr = ArrayList<String>()
                j.keys().forEach { k -> arr.add(k); arr.add(j.optString(k)) }
                i.putExtra("headers", arr.toTypedArray())
            }
        } catch (_: Exception) {
        }
        if (player == "just" && i.`package` != ExternalPlayer.JUST_PLAYER) {
            // Just Player missing or does not take this link: PultTV's own player.
            TvLog.add("Just Player не открывает эту серию — открываю во встроенном")
            PlayerActivity.start(this, u, t, headers, mime, listJson, n, pos)
            return
        }
        val launch = if (player == "just") {
            i
        } else {
            ExternalPlayer.chooserIntent(this, Intent(i).setPackage(null), u, mime, t, headers, pos)
                ?: Intent.createChooser(i, "Чем открыть видео")
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(launch, REQ)
        } catch (e: Exception) {
            TvLog.add("плеер $player не открылся: ${e.message} — открываю во встроенном")
            player = "pultv"
            PlayerActivity.start(this, u, t, headers, mime, listJson, n, pos)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ) return
        val endBy = data?.getStringExtra("end_by")
        TvLog.add("плеер закрыт: end_by=$endBy")
        if (endBy == "playback_completion" && current + 1 < items.size) {
            Toast.makeText(this, "Следующая серия: ${items[current + 1].second}", Toast.LENGTH_LONG).show()
            play(current + 1)
        } else {
            focusTick++ // stay on the list so the user can pick an episode
        }
    }

    @Composable
    private fun Screen() {
        val state = rememberLazyListState()
        val focus = remember { FocusRequester() }
        LaunchedEffect(focusTick, current) {
            try { state.scrollToItem(current) } catch (_: Exception) {}
            delay(150)
            try { focus.requestFocus() } catch (_: Exception) {}
        }
        Column(
            Modifier.fillMaxSize().background(Pal.bg).padding(horizontal = 48.dp, vertical = 28.dp)
        ) {
            TvLabel("Сериал")
            Text(
                "Серии · ${items.size}", color = Pal.text, fontSize = 30.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(top = 2.dp)
            )
            Text(
                "Выберите серию и нажмите OK. Следующая включится сама.",
                color = Pal.muted, fontSize = 15.sp, modifier = Modifier.padding(top = 2.dp, bottom = 16.dp)
            )
            LazyColumn(state = state, modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                itemsIndexed(items) { n, item ->
                    var focused by remember { mutableStateOf(false) }
                    val cur = n == current
                    Button(
                        onClick = { play(n) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(if (cur) Modifier.focusRequester(focus) else Modifier)
                            .onFocusChanged { focused = it.isFocused }
                            .border(
                                width = 2.dp,
                                color = if (focused) Color.White.copy(alpha = 0.9f) else Color.Transparent,
                                shape = RoundedCornerShape(16.dp)
                            ),
                        shape = RoundedCornerShape(16.dp),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = when {
                                focused -> Pal.amber
                                cur -> Pal.amberDeep
                                else -> Pal.panel
                            },
                            contentColor = if (focused) Pal.onAmber else Pal.text
                        )
                    ) {
                        Text(
                            if (cur) "▶" else "${n + 1}", fontSize = 17.sp, fontWeight = FontWeight.Bold,
                            color = when {
                                focused -> Pal.onAmber
                                cur -> Pal.amber
                                else -> Pal.muted
                            },
                            modifier = Modifier.width(44.dp)
                        )
                        Text(item.second, fontSize = 18.sp, maxLines = 2, modifier = Modifier.weight(1f))
                        if (cur) Text(
                            "сейчас", fontSize = 13.sp,
                            color = if (focused) Pal.onAmber else Pal.amber
                        )
                    }
                }
            }
        }
    }
}
