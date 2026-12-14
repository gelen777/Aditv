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
        /** [auto] = find videos on the page by itself and offer them (instead of just showing the site). */
        fun open(c: Context, url: String?, auto: Boolean = false) {
            val i = Intent(c, BrowserActivity::class.java)
            if (!url.isNullOrBlank()) i.putExtra("url", url)
            i.putExtra("auto", auto)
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

    // ---- automatic search ("give me the videos from this link")
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    @Volatile private var autoMode = false
    private var pageUrl: String? = null
    private var presentScheduled = false
    /** Send to the TV as soon as a video starts on the site (no button needed). */
    @Volatile private var autoSend = true
    /** Ad blocker on/off (on by default). */
    @Volatile private var adBlock = true
    private var autoSendScheduled = false
    private var lastAutoSend = 0L
    private var searchStarted = 0L
    private lateinit var status: android.widget.TextView
    /** Links already checked (ads / broken ones are not checked twice) and good videos found so far. */
    private val checked = HashSet<String>()
    private val good = ArrayList<VideoProbe.Option>()
    private var probing = false

    /** Bridge for the page script (it also runs inside embedded players such as Kodik). */
    inner class PageBridge {
        @android.webkit.JavascriptInterface
        fun isAuto(): Boolean = autoMode

        @android.webkit.JavascriptInterface
        fun report(json: String) {
            try {
                val o = org.json.JSONObject(json)
                val media = o.optJSONArray("media")
                val frames = o.optJSONArray("frames")
                val page = o.optString("page").takeIf { it.startsWith("http") }
                runOnUiThread {
                    val ref = page ?: web.url
                    if (media != null) for (k in 0 until media.length()) addCandidate(media.getString(k), ref)
                    if (frames != null) for (k in 0 until frames.length()) {
                        youtubeWatch(frames.getString(k))?.let { addCandidate(it, ref) }
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun youtubeWatch(u: String): String? {
        val m = Regex("youtube(?:-nocookie)?\\.com/embed/([\\w-]{6,})").find(u) ?: return null
        return "https://www.youtube.com/watch?v=" + m.groupValues[1]
    }

    private fun addCandidate(u: String, referer: String?) {
        if (!u.startsWith("http") || found.any { it.url == u } || u in checked) return
        val isYt = u.contains("youtube.com/watch")
        if (!isYt && !VideoProbe.looksLikeVideo(u)) return
        found.add(Found(u, referer, null))
        showCast()
        if (autoMode) schedulePresent() else maybeAutoSend()
    }

    /**
     * Page script: collects video links and (in automatic mode) starts the player — muted, only if
     * nothing is playing yet, at most a few times. Runs in the page AND inside player iframes.
     */
    private val scanBody = """
        if(!window.PultJs) return;
        var auto=false; try{auto=PultJs.isAuto();}catch(e){}
        var out=[], fr=[], playing=false;
        try{
          document.querySelectorAll('video,audio,source').forEach(function(v){
            var s=v.currentSrc||v.src; if(s&&s.indexOf('blob:')!==0) out.push(s);
            if(v.tagName==='VIDEO'&&!v.paused) playing=true;
          });
          document.querySelectorAll('meta[property^="og:video"]').forEach(function(m){ if(m.content) out.push(m.content); });
          var html=document.documentElement.innerHTML.replace(/\\\//g,'/');
          var re=/https?:\/\/[^"'\s<>]+?\.(m3u8|mp4|mpd)[^"'\s<>]*/gi, r;
          while((r=re.exec(html))&&out.length<60) out.push(r[0].replace(/&amp;/g,'&'));
          document.querySelectorAll('iframe').forEach(function(f){ var s=f.src||f.getAttribute('data-src'); if(s&&s.indexOf('http')===0) fr.push(s); });
          window.__pultClicks=window.__pultClicks||0;
          if(auto&&!playing&&window.__pultClicks<5){
            window.__pultClicks++;
            document.querySelectorAll('video').forEach(function(v){ try{v.muted=true; var p=v.play(); if(p&&p.catch)p.catch(function(){});}catch(e){} });
            ['.vjs-big-play-button','.plyr__control--overlaid','.jw-icon-display','.fp-play','.play_button','.play-button','button[aria-label*="lay"]','button[class*="play"]','div[class*="play_button"]','div[class*="play-button"]'].forEach(function(sel){
              var b=document.querySelector(sel); if(b&&b.tagName!=='A') try{b.click();}catch(e){}
            });
          }
        }catch(e){}
        if(out.length||fr.length) PultJs.report(JSON.stringify({media:out,frames:fr,page:location.href}));
    """.trimIndent()

    private val scanJs get() = "(function(){$scanBody})();"

    /** Injected at the start of every page and every iframe: repeats the scan for ~1 minute. */
    private val loopJs get() =
        "(function(){if(window.__pult)return;window.__pult=1;var n=0;var f=function(){$scanBody};" +
            "var iv=setInterval(function(){try{f();}catch(e){} if(++n>40)clearInterval(iv);},1500);})();"

    private fun scan() {
        web.evaluateJavascript(scanJs, null)
    }

    /** User pressed play on the site: collect the variants for a moment, then send to the TV. */
    private fun maybeAutoSend() {
        if (!autoSend || autoSendScheduled || probing) return
        if (System.currentTimeMillis() - lastAutoSend < 8000) return // same video, already sent
        autoSendScheduled = true
        status.visibility = View.VISIBLE
        status.text = "📺 Видео найдено — проверяю…"
        handler.postDelayed({
            autoSendScheduled = false
            runProbe(MODE_AUTOSEND)
        }, 2500)
    }

    private fun schedulePresent() {
        if (presentScheduled) return
        presentScheduled = true
        status.text = "Нашёл видео, проверяю…"
        handler.postDelayed({ runProbe(MODE_AUTO) }, 3000)
    }

    /** Search timeline: keep scanning (the player may show ads first), give up after 45 s. */
    private val tick = object : Runnable {
        override fun run() {
            if (!autoMode) return
            val sec = (System.currentTimeMillis() - searchStarted) / 1000
            if (!presentScheduled && !probing) scan()
            if (sec >= 45 && !probing) {
                endAuto()
                if (good.isEmpty()) Toast.makeText(
                    this@BrowserActivity,
                    "Видео не запустилось само. Нажмите ▶ в плеере на странице — PultTV сразу отправит его на ТВ",
                    Toast.LENGTH_LONG
                ).show()
                return
            }
            handler.postDelayed(this, 1000)
        }
    }

    private fun startAutoSearch() {
        autoMode = true
        presentScheduled = false
        searchStarted = System.currentTimeMillis()
        status.visibility = View.VISIBLE
        status.text = "Ищу видео на странице…"
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, 2000)
    }

    private val messages = object : Runnable {
        override fun run() {
            AppState.message?.let {
                AppState.message = null
                Toast.makeText(this@BrowserActivity, it, Toast.LENGTH_LONG).show()
            }
            handler.postDelayed(this, 1000)
        }
    }

    override fun onResume() {
        super.onResume()
        handler.post(messages)
    }

    override fun onPause() {
        handler.removeCallbacks(messages)
        super.onPause()
    }

    private fun endAuto() {
        autoMode = false
        presentScheduled = false
        handler.removeCallbacks(tick)
        status.visibility = View.GONE
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppState.appContext = applicationContext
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
        autoSend = getSharedPreferences("pult", MODE_PRIVATE).getBoolean("autoSend", true)
        bar.addView(Button(this).apply {
            fun label() { text = if (autoSend) "📺 Авто" else "📺 Выкл" }
            label()
            setOnClickListener {
                autoSend = !autoSend
                getSharedPreferences("pult", MODE_PRIVATE).edit().putBoolean("autoSend", autoSend).apply()
                label()
                Toast.makeText(
                    this@BrowserActivity,
                    if (autoSend) "Включили видео на сайте — оно само пойдёт на ТВ" else "Отправка на ТВ — кнопкой «▶ На ТВ»",
                    Toast.LENGTH_SHORT
                ).show()
            }
        })
        adBlock = getSharedPreferences("pult", MODE_PRIVATE).getBoolean("adBlock", true)
        bar.addView(Button(this).apply {
            fun label() { text = if (adBlock) "🛡" else "🛡✕" }
            label()
            setOnClickListener {
                adBlock = !adBlock
                getSharedPreferences("pult", MODE_PRIVATE).edit().putBoolean("adBlock", adBlock).apply()
                label()
                Toast.makeText(
                    this@BrowserActivity,
                    if (adBlock) "Реклама вырезается (заблокировано: ${AdBlock.blocked})" else "Блокировка рекламы выключена",
                    Toast.LENGTH_SHORT
                ).show()
                web.reload()
            }
        })
        bar.addView(Button(this).apply {
            text = "★"
            setOnClickListener {
                val u = web.url ?: return@setOnClickListener
                val name = web.title?.takeIf { it.isNotBlank() } ?: (Uri.parse(u).host ?: u)
                Actions.addSite(this@BrowserActivity, name, u)
                Toast.makeText(this@BrowserActivity, "Добавлено в быстрые сайты (вкладка «Кино»)", Toast.LENGTH_SHORT).show()
            }
        })
        // Compact buttons so the address field stays wide.
        for (i in 0 until bar.childCount) (bar.getChildAt(i) as? Button)?.apply {
            minWidth = 0; minimumWidth = 0
            setPadding((10 * dp).toInt(), 0, (10 * dp).toInt(), 0)
        }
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
            setOnClickListener { runProbe(MODE_BUTTON) }
        }
        frame.addView(
            castButton,
            FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
                setMargins(0, 0, (16 * dp).toInt(), (24 * dp).toInt())
            }
        )
        status = android.widget.TextView(this).apply {
            setBackgroundColor(Color.parseColor("#CC000000"))
            setTextColor(Color.WHITE)
            textSize = 16f
            setPadding((16 * dp).toInt(), (12 * dp).toInt(), (16 * dp).toInt(), (12 * dp).toInt())
            visibility = View.GONE
        }
        frame.addView(status, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        root.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            loadWithOverviewMode = true
            useWideViewPort = true
            setSupportMultipleWindows(true) // pop-up windows are refused in onCreateWindow
            javaScriptCanOpenWindowsAutomatically = false
        }
        web.addJavascriptInterface(PageBridge(), "PultJs")
        // Run the video finder inside embedded players too (Kodik etc.), not only on the page itself.
        if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
            androidx.webkit.WebViewCompat.addDocumentStartJavaScript(web, loopJs, setOf("*"))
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

            override fun onPageFinished(view: WebView, url: String) {
                if (adBlock) view.evaluateJavascript(AdBlock.CSS_JS, null)
                scan()
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val u = request.url.toString()
                // Ad blocker: ads and ad videos in players are simply not loaded.
                if (adBlock && AdBlock.isAd(u)) return AdBlock.empty()
                if (VideoProbe.looksLikeVideo(u) && found.none { it.url == u } && u !in checked) {
                    val h = request.requestHeaders
                    val ref = h["Referer"] ?: h["referer"]
                    val origin = h["Origin"] ?: h["origin"]
                    found.add(Found(u, ref, origin))
                    runOnUiThread {
                        if (u in checked) return@runOnUiThread
                        showCast()
                        if (autoMode) schedulePresent() else maybeAutoSend()
                    }
                }
                return null
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            // Pop-up / pop-under ads: never open new windows.
            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message?): Boolean {
                if (adBlock) AdBlock.blocked++
                return false
            }

            override fun onProgressChanged(view: WebView, p: Int) {
                progress.progress = p
                progress.visibility = if (p >= 100) View.INVISIBLE else View.VISIBLE
            }
        }

        val start = intent.getStringExtra("url")
        autoMode = intent.getBooleanExtra("auto", false)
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
        good.clear()
        checked.clear()
        castButton.visibility = View.GONE
        pageUrl = url
        if (autoMode) startAutoSearch()
        getSharedPreferences("pult", MODE_PRIVATE).edit().putString("browserLast", url).apply()
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(address.windowToken, 0)
        web.loadUrl(url)
    }

    private fun showCast() {
        castButton.visibility = View.VISIBLE
        castButton.text = if (found.size > 1) "▶ На ТВ (${found.size})" else "▶ На ТВ"
    }

    private fun headersFor(f: Found): LinkedHashMap<String, String> {
        val headers = LinkedHashMap<String, String>()
        headers["User-Agent"] = web.settings.userAgentString
        val ref = f.referer ?: web.url
        if (!ref.isNullOrBlank()) headers["Referer"] = ref
        val origin = f.origin ?: ref?.let { Uri.parse(it) }?.let { "${it.scheme}://${it.host}" }
        if (!origin.isNullOrBlank()) headers["Origin"] = origin
        CookieManager.getInstance().getCookie(f.url)?.let { if (it.isNotBlank()) headers["Cookie"] = it }
        return headers
    }

    private val MODE_BUTTON = 0
    private val MODE_AUTO = 1
    private val MODE_AUTOSEND = 2

    /**
     * Checks the newly found links (removes ads, finds quality/duration/size).
     * While only ads were found, automatic modes keep waiting for the real episode.
     */
    private fun runProbe(mode: Int) {
        if (probing) return
        val list = found.filter { it.url !in checked }
        if (list.isEmpty() && good.isEmpty()) {
            presentScheduled = false
            if (mode == MODE_BUTTON) Toast.makeText(this, "Пока нет видео — включите серию на странице", Toast.LENGTH_SHORT).show()
            return
        }
        probing = true
        status.visibility = View.VISIBLE
        status.text = "Проверяю найденные видео…"
        castButton.isEnabled = false
        // Headers are read from the page here (WebView may only be used on the main thread).
        val headers = list.map { headersFor(it) }
        thread {
            val options = list.flatMapIndexed { i, f ->
                try { VideoProbe.probe(f.url, f.referer, f.origin, headers[i]) } catch (e: Exception) { emptyList() }
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                probing = false
                castButton.isEnabled = true
                checked.addAll(list.map { it.url })
                found.removeIf { it.url in checked }
                good.addAll(options)
                if (good.isEmpty()) {
                    presentScheduled = false
                    when (mode) {
                        MODE_AUTO -> status.text = "Идёт реклама — жду начала серии…"
                        MODE_AUTOSEND -> { status.text = "Это реклама — жду начала серии…"; lastAutoSend = 0 }
                        else -> {
                            status.visibility = View.GONE
                            Toast.makeText(this, "Это реклама — дождитесь начала серии и нажмите ещё раз", Toast.LENGTH_LONG).show()
                        }
                    }
                    if (found.isEmpty()) castButton.visibility = View.GONE
                    return@runOnUiThread
                }
                endAuto()
                val sorted = VideoProbe.sort(good)
                lastAutoSend = System.currentTimeMillis()
                if (sorted.size == 1) cast(sorted[0]) else showChoice(sorted)
            }
        }
    }

    private fun showChoice(options: List<VideoProbe.Option>) {
        val dp = resources.displayMetrics.density
        val items = options.map { o ->
            val t = android.text.SpannableStringBuilder()
            val start = t.length
            t.append(o.title())
            t.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), start, t.length, 0)
            t.setSpan(android.text.style.RelativeSizeSpan(1.1f), start, t.length, 0)
            t.append("\n")
            val s2 = t.length
            t.append(o.subtitle())
            t.setSpan(android.text.style.ForegroundColorSpan(Color.GRAY), s2, t.length, 0)
            t.setSpan(android.text.style.RelativeSizeSpan(0.85f), s2, t.length, 0)
            if (o.durationSec in 1..299) {
                t.append("  · короткое — возможно, реклама")
            }
            t
        }.toTypedArray<CharSequence>()
        AlertDialog.Builder(this)
            .setTitle("Выберите видео для ТВ")
            .setItems(items) { _, i -> cast(options[i]) }
            .setNegativeButton("Отмена", null)
            .show()
            .listView?.apply { dividerHeight = (1 * dp).toInt() }
    }

    private fun cast(o: VideoProbe.Option) {
        cast(Found(o.url, o.referer, o.origin))
    }

    private fun cast(f: Found) {
        val c = AppState.client
        if (c == null) {
            Toast.makeText(this, "Сначала подключите телевизор в PultTV", Toast.LENGTH_LONG).show()
            return
        }
        if (f.url.contains("youtube.com/watch")) {
            thread {
                try { Actions.openLink(c, f.url) } catch (e: Exception) {
                    runOnUiThread { Toast.makeText(this, AppState.friendly(e), Toast.LENGTH_LONG).show() }
                }
            }
            return
        }
        val headers = headersFor(f)
        val title = web.title?.takeIf { it.isNotBlank() } ?: "Видео"
        val mime = when {
            f.url.contains(".m3u8", true) -> "application/x-mpegURL"
            f.url.contains(".mpd", true) -> "application/dash+xml"
            else -> null
        }
        val page = web.url ?: pageUrl ?: ""
        History.setSource("Браузер · " + Uri.parse(page).host.orEmpty().removePrefix("www."), null, page)
        // Pause the video on the phone so it does not play twice.
        web.evaluateJavascript("document.querySelectorAll('video').forEach(v=>v.pause())", null)
        thread {
            try {
                Actions.castExternal(this, c, Uri.parse(f.url), mime, title, headers)
                runOnUiThread {
                    Toast.makeText(this, "▶ На ТВ: $title", Toast.LENGTH_SHORT).show()
                    lastAutoSend = System.currentTimeMillis()
                    found.clear()
                    good.clear()
                    castButton.visibility = View.GONE
                }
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
        handler.removeCallbacksAndMessages(null)
        web.destroy()
        super.onDestroy()
    }
}
