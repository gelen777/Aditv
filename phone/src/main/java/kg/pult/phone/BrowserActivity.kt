package kg.pult.phone

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Toast
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * Browser that finds videos on any site (Kodik and other online players, anime sites…).
 * When a page starts a video, its stream link (m3u8 / mp4 / mpd) is caught,
 * and the "▶ На ТВ" button sends it to the TV together with the headers the site needs.
 */
class BrowserActivity : Activity() {

    companion object {
        fun open(c: Context, url: String?) {
            val i = Intent(c, BrowserActivity::class.java)
            if (!url.isNullOrBlank()) i.putExtra("url", url)
            c.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }

        private val MEDIA = Regex(
            "(\\.m3u8|\\.mp4|\\.mkv|\\.webm|\\.mpd|\\.m4v|\\.mov|\\.ts\\?|/manifest|/master\\.json|/playlist\\.m3u|videoplayback\\?)",
            RegexOption.IGNORE_CASE
        )
        private val SKIP = Regex("(\\.ts$|\\.ts\\?|/seg-|/segment|\\.m4s|\\.aac|\\.vtt|\\.jpg|\\.png|\\.gif|doubleclick|googlesyndication|/ads?/)", RegexOption.IGNORE_CASE)
    }

    /** A video the page tried to play. */
    private data class Found(val url: String, val referer: String?, val origin: String?)

    private lateinit var web: WebView
    private lateinit var address: EditText
    private lateinit var progress: ProgressBar
    private lateinit var castButton: Button
    private val found = CopyOnWriteArrayList<Found>()

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (AppState.tv == null) AppState.tv = AppState.load(this)
        val dp = resources.displayMetrics.density
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.BLACK) }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding((8 * dp).toInt(), (6 * dp).toInt(), (8 * dp).toInt(), (6 * dp).toInt())
            gravity = Gravity.CENTER_VERTICAL
        }
        address = EditText(this).apply {
            hint = "Адрес сайта или поиск"
            setSingleLine()
            imeOptions = EditorInfo.IME_ACTION_GO
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            setOnEditorActionListener { _, id, ev ->
                if (id == EditorInfo.IME_ACTION_GO || ev?.keyCode == KeyEvent.KEYCODE_ENTER) { go(text.toString()); true } else false
            }
        }
        bar.addView(address, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(Button(this).apply { text = "→"; setOnClickListener { go(address.text.toString()) } })
        bar.addView(Button(this).apply {
            text = "★"
            setOnClickListener {
                val u = web.url ?: return@setOnClickListener
                val name = web.title?.takeIf { it.isNotBlank() } ?: (Uri.parse(u).host ?: u)
                Actions.addSite(this@BrowserActivity, name, u)
                Toast.makeText(this@BrowserActivity, "Добавлено в быстрые сайты (вкладка «Кино»)", Toast.LENGTH_SHORT).show()
            }
        })
        root.addView(bar)

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        root.addView(progress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (3 * dp).toInt()))

        val frame = FrameLayout(this)
        web = WebView(this)
        frame.addView(web, FrameLayout.LayoutParams(-1, -1))
        castButton = Button(this).apply {
            text = "▶ На ТВ"
            textSize = 18f
            visibility = View.GONE
            setBackgroundColor(Color.parseColor("#7C3AED"))
            setTextColor(Color.WHITE)
            setOnClickListener { chooseAndCast() }
        }
        frame.addView(
            castButton,
            FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
                setMargins(0, 0, (16 * dp).toInt(), (24 * dp).toInt())
            }
        )
        root.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            loadWithOverviewMode = true
            useWideViewPort = true
            setSupportMultipleWindows(false) // blocks pop-up ads
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)

        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val s = request.url.scheme
                return s != "http" && s != "https" // block app/intent links from ads
            }

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                address.setText(url)
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val u = request.url.toString()
                if (MEDIA.containsMatchIn(u) && !SKIP.containsMatchIn(u) && found.none { it.url == u }) {
                    val h = request.requestHeaders
                    val ref = h["Referer"] ?: h["referer"]
                    val origin = h["Origin"] ?: h["origin"]
                    found.add(Found(u, ref, origin))
                    runOnUiThread { showCast() }
                }
                return null
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, p: Int) {
                progress.progress = p
                progress.visibility = if (p >= 100) View.INVISIBLE else View.VISIBLE
            }
        }

        val start = intent.getStringExtra("url")
        if (start.isNullOrBlank()) {
            val last = getSharedPreferences("pult", MODE_PRIVATE).getString("browserLast", null)
            if (last != null) go(last) else address.requestFocus()
        } else {
            go(start)
        }
    }

    private fun go(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        val url = when {
            t.startsWith("http://") || t.startsWith("https://") -> t
            t.contains('.') && !t.contains(' ') -> "https://$t"
            else -> "https://www.google.com/search?q=" + Uri.encode(t)
        }
        found.clear()
        castButton.visibility = View.GONE
        getSharedPreferences("pult", MODE_PRIVATE).edit().putString("browserLast", url).apply()
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(address.windowToken, 0)
        web.loadUrl(url)
    }

    private fun showCast() {
        castButton.visibility = View.VISIBLE
        castButton.text = if (found.size > 1) "▶ На ТВ (${found.size})" else "▶ На ТВ"
    }

    private fun chooseAndCast() {
        val list = found.toList()
        if (list.isEmpty()) return
        // Prefer the main playlist (master m3u8 / mp4) — usually the first one the player asks for.
        if (list.size == 1) { cast(list[0]); return }
        val names = list.map { f ->
            val q = Regex("(\\d{3,4})p").find(f.url)?.value ?: ""
            val kind = when {
                f.url.contains(".m3u8", true) -> "HLS"
                f.url.contains(".mpd", true) -> "DASH"
                else -> "Видео"
            }
            "$kind $q · " + (Uri.parse(f.url).host ?: "") + "\n" + f.url.takeLast(60)
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Какое видео показать на ТВ?")
            .setItems(names) { _, i -> cast(list[i]) }
            .show()
    }

    private fun cast(f: Found) {
        val c = AppState.client
        if (c == null) {
            Toast.makeText(this, "Сначала подключите телевизор в PultTV", Toast.LENGTH_LONG).show()
            return
        }
        val headers = LinkedHashMap<String, String>()
        headers["User-Agent"] = web.settings.userAgentString
        val ref = f.referer ?: web.url
        if (!ref.isNullOrBlank()) headers["Referer"] = ref
        val origin = f.origin ?: ref?.let { Uri.parse(it) }?.let { "${it.scheme}://${it.host}" }
        if (!origin.isNullOrBlank()) headers["Origin"] = origin
        CookieManager.getInstance().getCookie(f.url)?.let { if (it.isNotBlank()) headers["Cookie"] = it }
        val title = web.title?.takeIf { it.isNotBlank() } ?: "Видео"
        val mime = when {
            f.url.contains(".m3u8", true) -> "application/x-mpegURL"
            f.url.contains(".mpd", true) -> "application/dash+xml"
            else -> null
        }
        // Pause the video on the phone so it does not play twice.
        web.evaluateJavascript("document.querySelectorAll('video').forEach(v=>v.pause())", null)
        thread {
            try {
                Actions.castExternal(this, c, Uri.parse(f.url), mime, title, headers)
                runOnUiThread { Toast.makeText(this, "▶ На ТВ: $title", Toast.LENGTH_SHORT).show() }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, AppState.friendly(e), Toast.LENGTH_LONG).show() }
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        web.destroy()
        super.onDestroy()
    }
}
