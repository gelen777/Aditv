package kg.pult.phone

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

class MainActivity : ComponentActivity() {

    private val scope = kotlinx.coroutines.MainScope()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppState.appContext = applicationContext
        if (AppState.tv == null) AppState.tv = AppState.load(this)
        handleShare(intent)
        setContent {
            PultTheme {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    App()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    override fun onResume() {
        super.onResume()
        AppState.visible = true
    }

    override fun onPause() {
        AppState.visible = false
        super.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    /** App that sent the video (for the history: its name and icon). */
    private fun noteSource(how: String) {
        val pkg = referrer?.takeIf { it.scheme == "android-app" }?.host?.takeIf { it != packageName }
        val name = if (pkg != null) History.appName(this, pkg) else how
        PultLog.add("источник: $name${if (pkg != null) " ($pkg)" else ""}")
        History.setSource(name, pkg)
    }

    private fun handleShare(i: Intent?) {
        when (i?.action) {
            Intent.ACTION_VIEW -> noteSource("Другое приложение")
            Intent.ACTION_SEND -> noteSource("«Поделиться»")
        }
        if (i?.action == Intent.ACTION_VIEW) {
            handleExternalPlayer(i)
            return
        }
        if (i?.action != Intent.ACTION_SEND) return
        val uri: Uri? = if (Build.VERSION.SDK_INT >= 33) {
            i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            i.getParcelableExtra(Intent.EXTRA_STREAM)
        }
        if (uri != null) AppState.shared = listOf(uri)
        else i.getStringExtra(Intent.EXTRA_TEXT)?.let { text ->
            // A shared link (e.g. a direct .mp4 / .m3u8 URL) is played on the TV.
            PultLog.add("«Поделиться» текстом: ${text.take(300)}")
            val link = Regex("https?://\\S+").find(text)?.value
            if (link == null) {
                // Only a title (e.g. copied from an anime app): find where to watch it.
                text.trim().takeIf { it.length >= 2 }?.let { Actions.searchToWatch(this, it.take(120)) }
                return@let
            }
            val host = Uri.parse(link).host.orEmpty()
            val c = AppState.client
            if (Actions.isTitleOnlyLink(link)) {
                // Anixart / Shikimori give a page about the anime, not a video: search a site with a player.
                scope.launch {
                    val title = withContext(Dispatchers.IO) { Actions.titleFromShare(text, link) }
                    if (title != null) Actions.searchToWatch(this@MainActivity, title)
                    else BrowserActivity.open(this@MainActivity, link, auto = true)
                }
            } else if (host.contains("youtube.com") || host.contains("youtu.be") || Actions.isMediaLink(link)) {
                // YouTube → YouTube app on the TV; direct video file → TV player.
                if (c == null) { AppState.message = "Сначала подключите телевизор"; return@let }
                scope.launch(Dispatchers.IO) {
                    try { Actions.openLink(c, link); AppState.tab = 2 } catch (e: Exception) { AppState.message = AppState.friendly(e) }
                }
            } else {
                // Any other site: open in PultTV browser, it finds the video and sends it to the TV.
                BrowserActivity.open(this, link, auto = true)
            }
        }
    }

    /** Another app chose PultTV as its video player: send the video to the TV right away. */
    private fun handleExternalPlayer(i: Intent) {
        PultLog.add("«Открыть в…»: ${i.data}, тип=${i.type}, поля=${i.extras?.keySet()?.joinToString()}")
        val uri = i.data ?: return
        intent = Intent(this, MainActivity::class.java) // do not replay on rotation
        val c = AppState.client
        if (c == null) {
            AppState.message = "Сначала подключите телевизор, затем снова выберите PultTV в приложении"
            return
        }
        val ex = i.extras
        val title = listOf("title", Intent.EXTRA_TITLE, "android.intent.extra.title", "name", "filename")
            .firstNotNullOfOrNull { k -> ex?.get(k)?.toString()?.takeIf { it.isNotBlank() } }
        val headers = LinkedHashMap<String, String>()
        // MX Player style: String[] {"Name", "value", "Name2", "value2"}
        ex?.getStringArray("headers")?.let { arr ->
            var k = 0
            while (k + 1 < arr.size) { headers[arr[k]] = arr[k + 1]; k += 2 }
        }
        // HDVideoBox and others: the User-Agent in its own field.
        listOf("http-user-agent", "User-Agent", "user-agent").firstNotNullOfOrNull { ex?.getString(it) }
            ?.takeIf { it.isNotBlank() && headers.keys.none { k -> k.equals("User-Agent", true) } }
            ?.let { headers["User-Agent"] = it }
        // Android standard: Bundle of headers
        @Suppress("DEPRECATION")
        (ex?.get("android.media.intent.extra.HTTP_HEADERS") as? Bundle)?.let { b ->
            b.keySet().forEach { key -> b.getString(key)?.let { headers[key] = it } }
        }
        AppState.tab = 2
        val fromApp = History.pendingPkg()
        scope.launch(Dispatchers.IO) {
            try {
                Actions.castExternal(this@MainActivity, c, uri, i.type, title, headers)
                StreamService.refresh(this@MainActivity)
                // Back to the app the video came from (HD AlfaBox…): the next episode is one tap away there.
                val ok = AppState.message.orEmpty().startsWith("▶")
                if (ok && fromApp != null && AppState.keepAlive.isEmpty()) {
                    withContext(Dispatchers.Main) {
                        android.widget.Toast.makeText(this@MainActivity, AppState.message, android.widget.Toast.LENGTH_SHORT).show()
                        moveTaskToBack(true)
                    }
                }
            } catch (e: Exception) {
                AppState.message = AppState.friendly(e)
            }
        }
    }

    /** Phone volume buttons control the TV volume while the remote tab is open. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val c = AppState.client
        if (c != null && AppState.tab == 0 &&
            (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)
        ) {
            Keys.send(if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) "volup" else "voldown")
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
}

/** Runs a TV call in the background and shows errors as a message. */
fun CoroutineScope.tv(block: (TvClient) -> Unit) {
    val c = AppState.client ?: run { AppState.message = "Сначала выберите телевизор"; return }
    launch(Dispatchers.IO) {
        try {
            block(c)
        } catch (e: Exception) {
            AppState.message = AppState.friendly(e)
        }
    }
}

private data class TabItem(val icon: ImageVector, val label: String)

private val tabs = listOf(
    TabItem(Icons.Rounded.SettingsRemote, "Пульт"),
    TabItem(Icons.Rounded.ScreenShare, "Экран"),
    TabItem(Icons.Rounded.Movie, "Кино"),
    TabItem(Icons.Rounded.Folder, "Файлы"),
    TabItem(Icons.Rounded.Apps, "Прилож."),
)

@Composable
fun App() {
    val snack = remember { SnackbarHostState() }
    val msg = AppState.message
    LaunchedEffect(msg) {
        if (msg != null) {
            snack.showSnackbar(msg)
            AppState.message = null
        }
    }

    // Ask once for notification permission (for the "streaming" notification).
    if (Build.VERSION.SDK_INT >= 33) {
        val perm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
        LaunchedEffect(Unit) { perm.launch(Manifest.permission.POST_NOTIFICATIONS) }
    }

    LaunchedEffect(Unit) {
        val r = withContext(Dispatchers.IO) { runCatching { Updater.check() }.getOrNull() }
        if (r != null) AppState.update = r
    }

    val tv = AppState.tv
    NowPlayingPoller(tv)

    Scaffold(
        containerColor = Pal.bg,
        snackbarHost = {
            SnackbarHost(snack) { d ->
                Snackbar(d, containerColor = Pal.cardHigh, contentColor = Pal.text, actionColor = Pal.amber)
            }
        },
        bottomBar = {
            if (tv != null) {
                Column {
                    if (AppState.tab != 2) NowPlayingBar()
                    NavigationBar(containerColor = Pal.surface, tonalElevation = 0.dp) {
                        tabs.forEachIndexed { i, t ->
                            NavigationBarItem(
                                selected = AppState.tab == i,
                                onClick = { AppState.tab = i },
                                icon = { Icon(t.icon, t.label) },
                                label = { Text(t.label, fontSize = 11.sp, maxLines = 1) },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = Pal.onAmber,
                                    indicatorColor = Pal.amber,
                                    selectedTextColor = Pal.text,
                                    unselectedIconColor = Pal.muted,
                                    unselectedTextColor = Pal.muted
                                )
                            )
                        }
                    }
                }
            }
        }
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            if (tv == null) {
                Column(Modifier.fillMaxSize()) {
                    UpdateBanner()
                    AppState.transfer?.let { TransferBar(it) }
                    Box(Modifier.weight(1f)) { ConnectScreen() }
                }
            } else {
                Column(Modifier.fillMaxSize()) {
                    TvHeader(tv)
                    UpdateBanner()
                    AppState.transfer?.let { TransferBar(it) }
                    Box(Modifier.weight(1f)) {
                        when (AppState.tab) {
                            0 -> RemoteScreen()
                            1 -> ScreenTab()
                            2 -> CastScreen()
                            3 -> FilesScreen()
                            else -> AppsScreen()
                        }
                    }
                }
            }
        }
    }
    ShareDialog()
    CrashDialog()
    if (AppState.journalOpen) JournalDialog { AppState.journalOpen = false }
    KeepAliveDialog()
}

/** Keeps [AppState.nowPlaying] fresh: often while a video plays, rarely otherwise. */
@Composable
fun NowPlayingPoller(tv: Tv?) {
    LaunchedEffect(tv, AppState.visible) {
        if (tv == null || !AppState.visible) return@LaunchedEffect
        while (true) {
            val c = AppState.client
            val st = if (c != null) withContext(Dispatchers.IO) { runCatching { c.get("/status") }.getOrNull() } else null
            AppState.nowPlaying = st
            st?.let {
                if (it.optBoolean("active")) {
                    History.progress(it.optLong("position"), it.optLong("duration"), it.optInt("index"), it.optString("title"))
                } else if (it.optInt("seriesCount") > 1) {
                    val n = it.optInt("seriesIndex")
                    History.episode(n, Series.episodes.getOrNull(n)?.title)
                }
                if (it.optBoolean("active") && it.optInt("count") == Series.episodes.size && Series.episodes.size > 1) {
                    Series.current = it.optInt("index", Series.current)
                } else if (it.optInt("seriesCount") == Series.episodes.size && Series.episodes.size > 1) {
                    Series.current = it.optInt("seriesIndex", Series.current)
                }
            }
            delay(if (st?.optBoolean("active") == true) 1000 else 4000)
        }
    }
}

/** After a crash: shows what happened, with a button to copy it for the developer. */
@Composable
fun CrashDialog() {
    val ctx = LocalContext.current
    var text by remember { mutableStateOf(ctx.getSharedPreferences("crash", 0).getString("text", null)) }
    val t = text ?: return
    fun clear() {
        ctx.getSharedPreferences("crash", 0).edit().clear().apply()
        text = null
    }
    AlertDialog(
        onDismissRequest = { clear() },
        containerColor = Pal.card,
        icon = { Icon(Icons.Rounded.BugReport, null, tint = Pal.red) },
        title = { Text("Прошлый раз приложение закрылось с ошибкой") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Скопируйте текст и отправьте разработчику.", fontSize = 13.sp)
                Text(t, fontSize = 11.sp, color = Pal.muted, modifier = Modifier.padding(top = 8.dp))
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val cm = ctx.getSystemService(android.content.ClipboardManager::class.java)
                cm.setPrimaryClip(android.content.ClipData.newPlainText("PultTV error", t))
                AppState.message = "Текст ошибки скопирован"
                clear()
            }) { Text("Скопировать") }
        },
        dismissButton = { TextButton(onClick = { clear() }) { Text("Закрыть") } }
    )
}

// ---------------------------------------------------------------- Header

@Composable
fun TvHeader(tv: Tv) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    // The router may give the TV a new address: look for the same TV by name and switch to it.
    val discovery = remember {
        Discovery(ctx) { found ->
            val cur = AppState.tv ?: return@Discovery
            val same = found.firstOrNull { it.name == cur.name && (it.host != cur.host || it.port != cur.port) }
            if (same != null && !AppState.online) {
                PultLog.add("ТВ сменил адрес: ${cur.host} → ${same.host}")
                AppState.save(ctx, same)
                AppState.tv = same
                AppState.message = "Телевизор сменил адрес — переподключился"
            }
        }
    }
    DisposableEffect(Unit) { onDispose { discovery.stop() } }
    LaunchedEffect(tv, AppState.visible) {
        if (!AppState.visible) return@LaunchedEffect
        var fails = 0
        while (true) {
            val info = withContext(Dispatchers.IO) { runCatching { TvClient(tv).get("/info") }.getOrNull() }
            AppState.online = info != null
            if (info == null) {
                fails++
                if (fails == 2) discovery.start()
            } else {
                discovery.stop() // does nothing if it is not searching
                fails = 0
            }
            if (info != null) {
                AppState.accessibilityOn = info.optBoolean("accessibility", true)
                AppState.adbOn = info.optBoolean("adb", false)
                AppState.tvVersion = info.optInt("versionCode", 0)
                AppState.tvSdk = info.optInt("sdk", 0)
            }
            delay(5000)
        }
    }
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(Pal.card),
                contentAlignment = Alignment.Center
            ) { Icon(Icons.Rounded.Tv, null, Modifier.size(22.dp), tint = Pal.amber) }
            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                Text(tv.name, fontWeight = FontWeight.SemiBold, fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Dot(if (AppState.online) Pal.green else Pal.red, 7.dp)
                    Text(
                        if (AppState.online) "  на связи · ${tv.host}" else "  нет связи · ${tv.host}",
                        fontSize = 12.sp, color = Pal.muted, maxLines = 1
                    )
                }
            }
            var menu by remember { mutableStateOf(false) }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Rounded.MoreVert, "Меню", tint = Pal.muted) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, containerColor = Pal.cardHigh) {
                    DropdownMenuItem(
                        text = { Text("Проверить обновления") },
                        leadingIcon = { Icon(Icons.Rounded.SystemUpdate, null) },
                        onClick = { menu = false; checkUpdates(scope) }
                    )
                    DropdownMenuItem(
                        text = { Text("Журнал и ошибки") },
                        leadingIcon = { Icon(Icons.Rounded.BugReport, null) },
                        onClick = { menu = false; AppState.journalOpen = true }
                    )
                    DropdownMenuItem(
                        text = { Text("Скачать журнал файлом") },
                        leadingIcon = { Icon(Icons.Rounded.Download, null) },
                        onClick = {
                            menu = false
                            AppState.message = "Собираю журнал…"
                            scope.launch(Dispatchers.IO) { PultLog.saveFile(ctx.applicationContext) }
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Сменить телевизор") },
                        leadingIcon = { Icon(Icons.Rounded.SwapHoriz, null) },
                        onClick = { menu = false; AppState.forget(ctx) }
                    )
                    HorizontalDivider(color = Pal.line)
                    DropdownMenuItem(
                        text = { Text("Версия ${BuildConfig.VERSION_NAME}", color = Pal.muted, fontSize = 13.sp) },
                        onClick = { menu = false }
                    )
                }
            }
        }
        if (!AppState.accessibilityOn && !AppState.adbOn) {
            var help by remember { mutableStateOf(false) }
            Panel(Modifier.fillMaxWidth().padding(top = 8.dp, end = 12.dp), color = Pal.redDeep, onClick = { help = true }) {
                Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.Warning, null, Modifier.size(20.dp), tint = Pal.red)
                    Text(
                        "Кнопки пульта не доходят до ТВ", fontSize = 13.sp, fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f).padding(horizontal = 10.dp)
                    )
                    Text("Как включить", fontSize = 13.sp, color = Pal.red, fontWeight = FontWeight.SemiBold)
                }
            }
            if (help) AlertDialog(
                onDismissRequest = { help = false },
                containerColor = Pal.card,
                title = { Text("Как включить кнопки пульта") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("Быстро", fontWeight = FontWeight.SemiBold, color = Pal.amber)
                        Text("На ТВ: Настройки → Спец. возможности → PultTV → Включить.", fontSize = 14.sp)
                        Text("Навсегда (лучше)", fontWeight = FontWeight.SemiBold, color = Pal.amber)
                        Text(
                            "На ТВ: Настройки → Об устройстве → 7 раз нажмите «Номер сборки». " +
                                "В «Для разработчиков» включите «Отладка по USB». " +
                                "Откройте PultTV на ТВ, нажмите «Полный пульт» и выберите «Всегда разрешать».",
                            fontSize = 14.sp
                        )
                    }
                },
                confirmButton = { TextButton(onClick = { help = false }) { Text("Понятно") } }
            )
        }
    }
}

@Composable
fun TransferBar(t: Transfer) {
    val f = if (t.total > 0) (t.done.toFloat() / t.total).coerceIn(0f, 1f) else 0f
    Panel(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Upload, null, Modifier.size(18.dp), tint = Pal.amber)
                Text(
                    t.title, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp)
                )
                Text("${(f * 100).toInt()}%", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Pal.amber)
            }
            LinearProgressIndicator(
                progress = { f }, color = Pal.amber, trackColor = Pal.key,
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp).height(6.dp).clip(CircleShape)
            )
            Hint("${humanSize(t.done)} из ${humanSize(t.total)}")
        }
    }
}

// ---------------------------------------------------------------- Updates

fun checkUpdates(scope: CoroutineScope) {
    scope.launch {
        val r = withContext(Dispatchers.IO) { runCatching { Updater.check() } }
        r.onSuccess {
            AppState.update = it
            val tvOld = AppState.tv != null && AppState.tvVersion in 1 until it.code
            if (!Updater.isNewer(it) && !tvOld) {
                AppState.message = "У вас последняя версия (${BuildConfig.VERSION_NAME})"
            }
        }.onFailure { AppState.message = it.message ?: "Не удалось проверить обновления" }
    }
}

@Composable
fun UpdateBanner() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val r = AppState.update ?: return
    val phoneOld = Updater.isNewer(r)
    val tvOld = AppState.tv != null && AppState.tvVersion in 1 until r.code
    if (!phoneOld && !tvOld) return
    val busy = AppState.transfer != null
    Panel(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), color = Pal.amberDeep) {
        Row(Modifier.padding(start = 14.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.SystemUpdate, null, Modifier.size(20.dp), tint = Pal.amber)
            Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                Text("Новая версия ${r.name}", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                Hint(if (phoneOld && tvOld) "для телефона и ТВ" else if (phoneOld) "для телефона" else "для ТВ")
            }
            if (phoneOld) {
                TextButton(enabled = !busy, onClick = {
                    scope.launch(Dispatchers.IO) {
                        try { Actions.updatePhone(ctx) } catch (e: Exception) {
                            AppState.message = "Ошибка обновления: ${e.message}"
                        }
                    }
                }) { Text("Телефон") }
            }
            if (tvOld) {
                TextButton(enabled = !busy, onClick = { scope.tv { Actions.updateTv(ctx, it) } }) { Text("ТВ") }
            }
        }
    }
}

// ---------------------------------------------------------------- Connect

@Composable
fun ConnectScreen() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var manual by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val discovery = remember { Discovery(ctx) { AppState.tvs = it } }
    DisposableEffect(Unit) {
        discovery.start()
        onDispose { discovery.stop() }
    }

    fun choose(t: Tv) {
        busy = true
        scope.launch {
            val info = withContext(Dispatchers.IO) { runCatching { TvClient(t).get("/info") } }
            busy = false
            info.onSuccess {
                val named = t.copy(name = it.optString("name").ifBlank { t.name })
                AppState.save(ctx, named)
                AppState.tab = 0
                AppState.tv = named
            }.onFailure { AppState.message = AppState.friendly(it) }
        }
    }
    fun connectManual() {
        val h = manual.trim().substringBefore(':')
        val port = manual.trim().substringAfter(':', "").toIntOrNull() ?: TV_PORT
        if (h.isNotBlank()) choose(Tv(h, h, port))
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        VSpace(24.dp)
        Box(
            Modifier.size(64.dp).clip(RoundedCornerShape(20.dp)).background(Pal.amberDeep),
            contentAlignment = Alignment.Center
        ) { Icon(Icons.Rounded.SettingsRemote, null, Modifier.size(34.dp), tint = Pal.amber) }
        Text("Подключите телевизор", fontSize = 26.sp, fontWeight = FontWeight.Bold, lineHeight = 30.sp)
        Hint("Откройте PultTV на ТВ. Телефон и ТВ должны быть в одной Wi-Fi сети.")
        VSpace(8.dp)

        SectionTitle("Найдено в сети") {
            IconButton(onClick = { discovery.start() }) { Icon(Icons.Rounded.Refresh, "Искать снова", tint = Pal.muted) }
        }
        if (AppState.tvs.isEmpty()) {
            Panel(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(20.dp), color = Pal.amber, strokeWidth = 2.dp)
                    Text("Ищу телевизоры…", fontSize = 14.sp, modifier = Modifier.padding(start = 14.dp))
                }
            }
        }
        AppState.tvs.forEach { t ->
            Panel(Modifier.fillMaxWidth(), onClick = { if (!busy) choose(t) }) {
                Box(Modifier.padding(horizontal = 10.dp, vertical = 4.dp)) {
                    ListRow(Icons.Rounded.Tv, t.name, "${t.host}:${t.port}") {
                        if (busy) CircularProgressIndicator(Modifier.size(20.dp), color = Pal.amber, strokeWidth = 2.dp)
                        else Icon(Icons.Rounded.ChevronRight, null, tint = Pal.muted)
                    }
                }
            }
        }

        VSpace(8.dp)
        SectionTitle("Или по адресу")
        OutlinedTextField(
            value = manual,
            onValueChange = { manual = it },
            placeholder = { Text("192.168.1.50") },
            leadingIcon = { Icon(Icons.Rounded.Wifi, null) },
            singleLine = true,
            shape = RoundedCornerShape(16.dp),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
            keyboardActions = KeyboardActions(onGo = { connectManual() }),
            modifier = Modifier.fillMaxWidth()
        )
        Hint("Адрес написан на экране PultTV на телевизоре.")
        Button(
            enabled = manual.isNotBlank() && !busy,
            onClick = { connectManual() },
            modifier = Modifier.fillMaxWidth().height(52.dp),
            shape = RoundedCornerShape(16.dp)
        ) { Text(if (busy) "Подключаюсь…" else "Подключить", fontSize = 16.sp, fontWeight = FontWeight.SemiBold) }
    }
}

// ---------------------------------------------------------------- Remote

@Composable
fun RemoteScreen() {
    val scope = rememberCoroutineScope()
    var keyboard by remember { mutableStateOf(false) }

    fun key(k: String) = Keys.send(k)

    Column(
        Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Power · mode · keyboard · more
        Row(verticalAlignment = Alignment.CenterVertically) {
            RemoteKey(Modifier.size(46.dp), CircleShape, color = Pal.redDeep, pressedColor = Pal.red.copy(alpha = 0.4f), onPress = { key("power") }) {
                Icon(Icons.Rounded.PowerSettingsNew, "Питание", Modifier.size(22.dp), tint = Pal.red)
            }
            Segmented(
                listOf("keys" to "Кнопки", "pad" to "Тачпад"),
                if (AppState.touchpad) "pad" else "keys",
                Modifier.weight(1f).padding(horizontal = 10.dp),
                icons = mapOf("keys" to Icons.Rounded.Gamepad, "pad" to Icons.Rounded.Mouse)
            ) { AppState.touchpad = it == "pad" }
            RemoteKey(Modifier.size(46.dp), CircleShape, onPress = { keyboard = true }) {
                Icon(Icons.Rounded.Keyboard, "Ввод текста", Modifier.size(22.dp))
            }
            var more by remember { mutableStateOf(false) }
            Box {
                IconButton(onClick = { more = true }) { Icon(Icons.Rounded.MoreVert, "Ещё", tint = Pal.muted) }
                DropdownMenu(expanded = more, onDismissRequest = { more = false }, containerColor = Pal.cardHigh) {
                    DropdownMenuItem(text = { Text("Сон") }, leadingIcon = { Icon(Icons.Rounded.Bedtime, null) },
                        onClick = { more = false; key("sleep") })
                    DropdownMenuItem(text = { Text("Настройки ТВ") }, leadingIcon = { Icon(Icons.Rounded.Settings, null) },
                        onClick = { more = false; key("settings") })
                    DropdownMenuItem(text = { Text("Уведомления ТВ") }, leadingIcon = { Icon(Icons.Rounded.Notifications, null) },
                        onClick = { more = false; key("notifications") })
                }
            }
        }

        // Back · Home · Recents
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            RemoteKey(Modifier.weight(1f).height(58.dp), onPress = { key("back") }) { KeyLabel(Icons.Rounded.ArrowBack, "Назад") }
            RemoteKey(Modifier.weight(1f).height(58.dp), onPress = { key("home") }) { KeyLabel(Icons.Rounded.Home, "Домой") }
            RemoteKey(Modifier.weight(1f).height(58.dp), onPress = { key("recents") }) { KeyLabel(Icons.Rounded.FilterNone, "Окна") }
        }

        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            if (AppState.touchpad) Touchpad(Modifier.fillMaxSize()) else DPad { key(it) }
        }

        // Volume (hold to keep changing)
        Row(
            Modifier.fillMaxWidth().height(54.dp).clip(RoundedCornerShape(18.dp)).background(Pal.key),
            verticalAlignment = Alignment.CenterVertically
        ) {
            RemoteKey(Modifier.weight(1f).fillMaxHeight(), RoundedCornerShape(0.dp), repeat = true, onPress = { key("voldown") }) {
                Icon(Icons.Rounded.VolumeDown, "Тише")
            }
            Box(Modifier.width(1.dp).height(26.dp).background(Pal.line))
            RemoteKey(Modifier.weight(1f).fillMaxHeight(), RoundedCornerShape(0.dp), onPress = { key("mute") }) {
                Icon(Icons.Rounded.VolumeOff, "Без звука", tint = Pal.muted)
            }
            Box(Modifier.width(1.dp).height(26.dp).background(Pal.line))
            RemoteKey(Modifier.weight(1f).fillMaxHeight(), RoundedCornerShape(0.dp), repeat = true, onPress = { key("volup") }) {
                Icon(Icons.Rounded.VolumeUp, "Громче")
            }
        }

        // Media keys work in any app: YouTube, Netflix, players…
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val m = Modifier.weight(1f).height(50.dp)
            RemoteKey(m, onPress = { key("prev") }) { Icon(Icons.Rounded.SkipPrevious, "Предыдущее", tint = Pal.muted) }
            RemoteKey(m, repeat = true, repeatMs = 350, onPress = { key("rew") }) { Icon(Icons.Rounded.FastRewind, "Назад") }
            RemoteKey(m, color = Pal.amberDeep, onPress = { key("playpause") }) {
                Icon(Icons.Rounded.PlayArrow, "Пауза/плей", Modifier.size(28.dp), tint = Pal.amber)
            }
            RemoteKey(m, repeat = true, repeatMs = 350, onPress = { key("fwd") }) { Icon(Icons.Rounded.FastForward, "Вперёд") }
            RemoteKey(m, onPress = { key("next") }) { Icon(Icons.Rounded.SkipNext, "Следующее", tint = Pal.muted) }
        }
    }

    if (keyboard) TextInputDialog(onDismiss = { keyboard = false }, onEnter = { key("enter") })
}

/** Round D-pad like on a real remote. Arrows repeat while held. */
@Composable
fun DPad(key: (String) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val d = minOf(maxWidth, maxHeight).coerceAtMost(310.dp)
        val arm = d * 0.30f
        val side = d * 0.44f
        Box(
            Modifier.size(d).clip(CircleShape).background(Pal.card).border(1.dp, Pal.line, CircleShape)
        ) {
            val zone = RoundedCornerShape(percent = 45)
            RemoteKey(Modifier.align(Alignment.TopCenter).size(side, arm), zone, Color.Transparent, Pal.key, repeat = true, onPress = { key("up") }) {
                Icon(Icons.Rounded.KeyboardArrowUp, "Вверх", Modifier.size(36.dp), tint = Pal.muted)
            }
            RemoteKey(Modifier.align(Alignment.BottomCenter).size(side, arm), zone, Color.Transparent, Pal.key, repeat = true, onPress = { key("down") }) {
                Icon(Icons.Rounded.KeyboardArrowDown, "Вниз", Modifier.size(36.dp), tint = Pal.muted)
            }
            RemoteKey(Modifier.align(Alignment.CenterStart).size(arm, side), zone, Color.Transparent, Pal.key, repeat = true, onPress = { key("left") }) {
                Icon(Icons.Rounded.KeyboardArrowLeft, "Влево", Modifier.size(36.dp), tint = Pal.muted)
            }
            RemoteKey(Modifier.align(Alignment.CenterEnd).size(arm, side), zone, Color.Transparent, Pal.key, repeat = true, onPress = { key("right") }) {
                Icon(Icons.Rounded.KeyboardArrowRight, "Вправо", Modifier.size(36.dp), tint = Pal.muted)
            }
            RemoteKey(
                Modifier.align(Alignment.Center).size(d * 0.36f), CircleShape,
                color = Pal.amber, pressedColor = Color(0xFFD99128), onPress = { key("ok") }
            ) { Text("OK", color = Pal.onAmber, fontSize = 20.sp, fontWeight = FontWeight.Bold) }
        }
    }
}

/** Typing into the selected field on the TV (search etc.). */
@Composable
fun TextInputDialog(onDismiss: () -> Unit, onEnter: () -> Unit) {
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf("") }
    fun send() {
        val t = text
        if (t.isNotEmpty()) scope.tv { it.get("/text", mapOf("t" to t)) }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Pal.card,
        icon = { Icon(Icons.Rounded.Keyboard, null, tint = Pal.amber) },
        title = { Text("Текст на ТВ") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = text, onValueChange = { text = it }, singleLine = true,
                    placeholder = { Text("Например, название фильма") },
                    shape = RoundedCornerShape(14.dp),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { send() }),
                    modifier = Modifier.fillMaxWidth()
                )
                Hint("Сначала выберите поле на ТВ, например поиск.")
            }
        },
        confirmButton = { Button(onClick = { send() }, enabled = text.isNotEmpty()) { Text("Отправить") } },
        dismissButton = {
            Row {
                TextButton(onClick = onEnter) { Text("Ввод ↵") }
                TextButton(onClick = onDismiss) { Text("Закрыть") }
            }
        }
    )
}

// ---------------------------------------------------------------- Now playing

/** Small bar above the tabs while a video plays on the TV: tap opens «Кино». */
@Composable
fun NowPlayingBar() {
    val scope = rememberCoroutineScope()
    val st = AppState.nowPlaying ?: return
    val series = Series.episodes.size > 1 &&
        (st.optInt("count") == Series.episodes.size || st.optInt("seriesCount") == Series.episodes.size)
    if (!st.optBoolean("active") && !series) return
    val dur = st.optLong("duration")
    val pos = st.optLong("position")
    var list by remember { mutableStateOf(false) }
    if (list) EpisodesDialog { list = false }
    Column(Modifier.fillMaxWidth().background(Pal.card).clickable { AppState.tab = 2 }) {
        if (dur > 0) LinearProgressIndicator(
            progress = { (pos.toFloat() / dur).coerceIn(0f, 1f) },
            color = Pal.amber, trackColor = Pal.key, modifier = Modifier.fillMaxWidth().height(2.dp)
        )
        Row(Modifier.padding(start = 16.dp, end = 6.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Movie, null, Modifier.size(20.dp), tint = Pal.amber)
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                val epTitle = Series.episodes.getOrNull(Series.current)?.title
                Text(
                    st.optString("title").ifBlank { epTitle ?: "Видео на ТВ" }, fontSize = 14.sp, fontWeight = FontWeight.Medium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
                val info = listOfNotNull(
                    if (series) "Серия ${Series.current + 1} из ${Series.episodes.size}" else null,
                    if (dur > 0) "${humanTime(pos)} / ${humanTime(dur)}" else null
                ).joinToString(" · ")
                if (info.isNotEmpty()) Hint(info)
            }
            if (series) {
                IconButton(enabled = Series.hasPrev(), onClick = { scope.tv { Actions.playEpisode(it, Series.current - 1) } }) {
                    Icon(Icons.Rounded.SkipPrevious, "Предыдущая серия")
                }
            }
            if (st.optBoolean("active")) {
                IconButton(onClick = { scope.tv { it.get("/cmd", mapOf("c" to "playpause")) } }) {
                    Icon(if (st.optBoolean("playing")) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, "Пауза/плей")
                }
            }
            if (series) {
                IconButton(enabled = Series.hasNext(), onClick = { scope.tv { Actions.playEpisode(it, Series.current + 1) } }) {
                    Icon(Icons.Rounded.SkipNext, "Следующая серия")
                }
                IconButton(onClick = { list = true }) { Icon(Icons.Rounded.FormatListNumbered, "Все серии") }
            }
        }
    }
}

@Composable
fun NowPlayingCard(st: JSONObject) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var dragging by remember { mutableStateOf(false) }
    var dragValue by remember { mutableFloatStateOf(0f) }
    val dur = st.optLong("duration")
    val pos = st.optLong("position")
    Panel(Modifier.fillMaxWidth(), color = Pal.cardHigh) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Dot(Pal.amber)
                Text("  СЕЙЧАС НА ТВ", fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.2.sp, color = Pal.amber)
            }
            Text(
                st.optString("title").ifBlank { "Видео" }, fontWeight = FontWeight.SemiBold, fontSize = 17.sp,
                maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp)
            )
            if (dur > 0) {
                val v = if (dragging) dragValue else (pos.toFloat() / dur).coerceIn(0f, 1f)
                Slider(
                    value = v,
                    onValueChange = { dragging = true; dragValue = it },
                    onValueChangeFinished = {
                        val target = (dragValue * dur).toLong()
                        dragging = false
                        scope.tv { it.get("/cmd", mapOf("c" to "seek", "ms" to target.toString())) }
                    },
                    colors = SliderDefaults.colors(thumbColor = Pal.amber, activeTrackColor = Pal.amber, inactiveTrackColor = Pal.key)
                )
                Row {
                    Hint(humanTime(if (dragging) (dragValue * dur).toLong() else pos), Modifier.weight(1f))
                    Hint(humanTime(dur))
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(top = 8.dp),
                horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = {
                    scope.tv { it.get("/cmd", mapOf("c" to "stop")) }
                    StreamService.stop(ctx)
                }) { Icon(Icons.Rounded.Stop, "Остановить", tint = Pal.muted) }
                IconButton(onClick = { scope.tv { it.get("/cmd", mapOf("c" to "rew", "ms" to "30000")) } }) {
                    Icon(Icons.Rounded.Replay30, "−30 с", Modifier.size(30.dp))
                }
                RemoteKey(Modifier.size(64.dp), CircleShape, color = Pal.amber, pressedColor = Color(0xFFD99128),
                    onPress = { scope.tv { it.get("/cmd", mapOf("c" to "playpause")) } }) {
                    Icon(
                        if (st.optBoolean("playing")) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, "Пауза/плей",
                        Modifier.size(34.dp), tint = Pal.onAmber
                    )
                }
                IconButton(onClick = { scope.tv { it.get("/cmd", mapOf("c" to "fwd", "ms" to "30000")) } }) {
                    Icon(Icons.Rounded.Forward30, "+30 с", Modifier.size(30.dp))
                }
                Spacer(Modifier.size(48.dp))
            }
        }
    }
}

// ---------------------------------------------------------------- Cast («Кино»)

@Composable
fun CastScreen() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var link by remember { mutableStateOf("") }

    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            Actions.keepAccess(ctx, uri)
            scope.tv { Actions.cast(ctx, it, uri) }
        }
    }
    fun openLink() {
        val l = link.trim()
        if (l.length < 2) return
        if (!l.startsWith("http")) {
            // A name, not a link: find where to watch it (sites with Kodik and other players).
            Actions.searchToWatch(ctx, l)
            return
        }
        if (Actions.isTitleOnlyLink(l)) {
            scope.launch {
                val title = withContext(Dispatchers.IO) { Actions.titleFromShare(l, l) }
                if (title != null) Actions.searchToWatch(ctx, title) else BrowserActivity.open(ctx, l, auto = true)
            }
            return
        }
        val host = Uri.parse(l).host.orEmpty()
        if (host.contains("youtube.com") || host.contains("youtu.be") || Actions.isMediaLink(l)) {
            scope.tv { Actions.openLink(it, l) }
        } else {
            // A page: find the videos on it and let me choose.
            BrowserActivity.open(ctx, l, auto = true)
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        val st = AppState.nowPlaying
        if (st != null && st.optBoolean("active")) NowPlayingCard(st)

        if (Series.episodes.size > 1) SeriesCard()

        HistoryRow()

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Tile(Icons.Rounded.VideoLibrary, "Фильм с телефона", "из галереи и загрузок", Modifier.weight(1f), accent = true) {
                pick.launch(arrayOf("video/*", "audio/*"))
            }
            Tile(Icons.Rounded.PhoneAndroid, "Из приложения", "Etnomedia, Sakura…", Modifier.weight(1f)) {
                AppState.tab = 1
            }
        }

        // ---- Online cinemas → TV
        SectionTitle("Онлайн-кинотеатры")
        var sitesTick by remember { mutableIntStateOf(0) }
        val sites = remember(sitesTick, AppState.visible) { Actions.sites(ctx) }
        (sites.map { it as Actions.Site? } + listOf(null)).chunked(2).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                row.forEach { site ->
                    val m = Modifier.weight(1f).height(58.dp)
                    if (site == null) {
                        Row(
                            m.clip(RoundedCornerShape(16.dp)).border(1.dp, Pal.line, RoundedCornerShape(16.dp))
                                .clickable { BrowserActivity.open(ctx, null) }.padding(horizontal = 14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Rounded.Add, null, Modifier.size(20.dp), tint = Pal.muted)
                            Text("Другой сайт", fontSize = 14.sp, color = Pal.muted, modifier = Modifier.padding(start = 8.dp))
                        }
                    } else {
                        Row(
                            m.clip(RoundedCornerShape(16.dp)).background(Pal.card)
                                .pointerInput(site.url) {
                                    detectTapGestures(
                                        onTap = { BrowserActivity.open(ctx, site.url) },
                                        onLongPress = {
                                            Actions.removeSite(ctx, site.url)
                                            sitesTick++
                                            AppState.message = "«${site.name}» убрано из списка"
                                        }
                                    )
                                }
                                .padding(horizontal = 14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Rounded.Language, null, Modifier.size(20.dp), tint = Pal.amber)
                            Text(
                                site.name, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                                overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 10.dp)
                            )
                        }
                    }
                }
                if (row.size == 1) Spacer(Modifier.weight(1f))
            }
        }
        Hint("Выберите фильм на сайте и нажмите ▶ — он откроется на ТВ. Удержание убирает сайт, ★ в браузере добавляет.")

        // ---- Link
        SectionTitle("Ссылка или название")
        OutlinedTextField(
            value = link, onValueChange = { link = it }, singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text("Ссылка или «Магическая битва 5 серия»") },
            leadingIcon = { Icon(Icons.Rounded.Link, null) },
            trailingIcon = {
                IconButton(enabled = link.trim().length >= 2, onClick = { openLink() }) {
                    Icon(
                        if (link.trim().startsWith("http") || link.isBlank()) Icons.Rounded.Send else Icons.Rounded.Search,
                        "Показать на ТВ", tint = if (link.trim().length >= 2) Pal.amber else Pal.muted
                    )
                }
            },
            shape = RoundedCornerShape(16.dp),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text, imeAction = ImeAction.Go),
            keyboardActions = KeyboardActions(onGo = { openLink() })
        )

        // ---- Player
        SectionTitle("Плеер на ТВ")
        Segmented(
            listOf("just" to "Just Player", "pultv" to "Встроенный", "ask" to "Спросить"),
            AppState.tvPlayer, Modifier.fillMaxWidth()
        ) { AppState.setPlayer(ctx, it) }
        if (AppState.tvPlayer == "just") Hint("В Just Player перематывайте кнопками ⏪ ⏩ на вкладке «Пульт».")

        Expandable("Как смотреть из Telegram, Anixart и загрузок", Icons.Rounded.HelpOutline) {
            Hint(
                "Откройте видео → «Поделиться» или «Открыть в…» → PultTV Пульт → «Смотреть на ТВ». " +
                    "Видео идёт с телефона по Wi-Fi: телефоном можно пользоваться и даже погасить экран. Не выключайте только Wi-Fi."
            )
            Hint(
                "Ссылку на страницу с фильмом PultTV разберёт сам: найдёт видео (и в плеерах вроде Kodik) и покажет список, если их несколько."
            )
            Hint(
                "Аниме из Anixart: в Anixart нажмите «Поделиться» → PultTV Пульт. PultTV найдёт эту серию на сайтах с Kodik — " +
                    "включите её, и видео пойдёт прямо на ТВ в полном качестве, телефон можно убрать. " +
                    "Или просто напишите название в поле выше."
            )
        }
        VSpace(8.dp)
    }
}

@Composable
fun SeriesCard() {
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    Panel(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.PlaylistPlay, null, tint = Pal.amber)
                Text(
                    "Сериал · серия ${Series.current + 1} из ${Series.episodes.size}", fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(start = 10.dp)
                )
            }
            Hint(Series.episodes.getOrNull(Series.current)?.title.orEmpty())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    enabled = Series.hasPrev(), modifier = Modifier.weight(1f),
                    onClick = { scope.tv { Actions.playEpisode(it, Series.current - 1) } }
                ) { Icon(Icons.Rounded.SkipPrevious, null); Text(" Прошлая") }
                Button(
                    enabled = Series.hasNext(), modifier = Modifier.weight(1f),
                    onClick = { scope.tv { Actions.playEpisode(it, Series.current + 1) } }
                ) { Text("Следующая ") ; Icon(Icons.Rounded.SkipNext, null) }
            }
            TextButton(onClick = { open = !open }) {
                Text(if (open) "Скрыть серии" else "Все серии")
                Icon(if (open) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
            }
            if (open) {
                Series.episodes.forEachIndexed { n, ep ->
                    val cur = n == Series.current
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                            .background(if (cur) Pal.amberDeep else Color.Transparent)
                            .clickable { scope.tv { Actions.playEpisode(it, n) } }
                            .padding(horizontal = 10.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "${n + 1}", fontSize = 13.sp, fontWeight = FontWeight.Bold,
                            color = if (cur) Pal.amber else Pal.muted, modifier = Modifier.width(30.dp)
                        )
                        Text(ep.title, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------- Files

@Composable
fun FilesScreen() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var tvFiles by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var reload by remember { mutableIntStateOf(0) }

    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) scope.tv {
            Actions.sendFiles(ctx, it, uris)
            reload++
        }
    }

    LaunchedEffect(AppState.tv, reload, AppState.transfer == null) {
        val c = AppState.client ?: return@LaunchedEffect
        val r = withContext(Dispatchers.IO) { runCatching { c.get("/files") }.getOrNull() }
        val arr = r?.optJSONArray("files")
        tvFiles = if (arr == null) emptyList() else List(arr.length()) { arr.getJSONObject(it) }
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Button(
            enabled = AppState.transfer == null,
            onClick = { pick.launch(arrayOf("*/*")) },
            modifier = Modifier.fillMaxWidth().height(56.dp),
            shape = RoundedCornerShape(18.dp)
        ) {
            Icon(Icons.Rounded.Upload, null)
            Text("  Отправить файлы на ТВ", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        }

        SectionTitle("На телевизоре · ${tvFiles.size}") {
            IconButton(onClick = { reload++ }) { Icon(Icons.Rounded.Refresh, "Обновить", tint = Pal.muted) }
        }
        if (tvFiles.isEmpty()) {
            Panel(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Rounded.FolderOpen, null, Modifier.size(40.dp), tint = Pal.line)
                    Hint("Здесь будут файлы, отправленные на ТВ", Modifier.padding(top = 8.dp))
                }
            }
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(tvFiles, key = { it.optString("name") }) { f ->
                val name = f.optString("name")
                val ext = name.substringAfterLast('.', "").lowercase()
                val isApk = ext == "apk"
                val isMedia = ext in setOf("mp4", "mkv", "avi", "mov", "webm", "ts", "m4v", "3gp", "flv", "mp3", "m4a", "aac", "flac", "wav", "ogg")
                Panel(Modifier.fillMaxWidth()) {
                    Box(Modifier.padding(horizontal = 10.dp, vertical = 2.dp)) {
                        ListRow(
                            if (isApk) Icons.Rounded.Android else if (isMedia) Icons.Rounded.Movie else Icons.Rounded.Description,
                            name, humanSize(f.optLong("size"))
                        ) {
                            IconButton(onClick = {
                                scope.tv {
                                    val r = it.get("/openfile", mapOf("name" to name), 180_000)
                                    if (r.optBoolean("install")) Actions.watchInstall(it, r.optInt("seq", -1))
                                }
                            }) {
                                Icon(
                                    if (isApk) Icons.Rounded.GetApp else if (isMedia) Icons.Rounded.PlayArrow else Icons.Rounded.OpenInNew,
                                    if (isApk) "Установить" else if (isMedia) "Смотреть" else "Открыть на ТВ",
                                    tint = Pal.amber
                                )
                            }
                            IconButton(onClick = { scope.tv { it.get("/delete", mapOf("name" to name)); reload++ } }) {
                                Icon(Icons.Rounded.DeleteOutline, "Удалить", tint = Pal.muted)
                            }
                        }
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------- Apps

@Composable
fun AppsScreen() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    val apps by produceState<List<AppItem>?>(null) {
        value = withContext(Dispatchers.IO) { Actions.loadApps(ctx) }
    }
    val pickApk = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.tv { Actions.sendApkFile(ctx, it, uri) }
    }

    var mode by remember { mutableStateOf("tv") }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Segmented(
            listOf("tv" to "На телевизоре", "phone" to "С телефона"), mode, Modifier.fillMaxWidth(),
            icons = mapOf("tv" to Icons.Rounded.Tv, "phone" to Icons.Rounded.PhoneAndroid)
        ) { mode = it }
        if (mode == "tv") {
            TvAppsSection()
        } else {
            OutlinedTextField(
                value = query, onValueChange = { query = it }, singleLine = true,
                modifier = Modifier.fillMaxWidth(), placeholder = { Text("Поиск приложения") },
                leadingIcon = { Icon(Icons.Rounded.Search, null) },
                shape = RoundedCornerShape(16.dp)
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Hint("Откроется на ТВ. Если его там нет — PultTV установит.", Modifier.weight(1f))
                TextButton(
                    enabled = AppState.transfer == null,
                    onClick = { pickApk.launch(arrayOf("application/vnd.android.package-archive", "application/octet-stream")) }
                ) { Text("APK-файл") }
            }
            val list = apps
            if (list == null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(18.dp), color = Pal.amber, strokeWidth = 2.dp)
                    Hint("  Загружаю список…")
                }
            } else {
                val filtered = list.filter { query.isBlank() || it.label.contains(query, true) || it.pkg.contains(query, true) }
                LazyColumn(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    items(filtered, key = { it.pkg }) { app ->
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            AppIcon(app.pkg)
                            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                Text(app.label, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Hint(humanSize(app.size) + if (app.files.size > 1) " · ${app.files.size} части" else "")
                            }
                            FilledTonalButton(
                                enabled = AppState.transfer == null,
                                onClick = { scope.tv { Actions.openAppOnTv(it, app) } },
                                contentPadding = PaddingValues(horizontal = 14.dp)
                            ) {
                                Icon(Icons.Rounded.Tv, null, Modifier.size(18.dp), tint = Pal.amber)
                                Text("  На ТВ")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun AppIcon(pkg: String) {
    val ctx = LocalContext.current
    val icon by produceState<ImageBitmap?>(null, pkg) {
        value = withContext(Dispatchers.IO) {
            runCatching { ctx.packageManager.getApplicationIcon(pkg).toBitmap(96, 96).asImageBitmap() }.getOrNull()
        }
    }
    val img = icon
    if (img != null) {
        Image(img, contentDescription = null, modifier = Modifier.size(44.dp))
    } else {
        Box(Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)).background(Pal.card))
    }
}

// ---------------------------------------------------------------- Share from other apps

@Composable
fun ShareDialog() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val shared = AppState.shared
    if (shared.isEmpty()) return
    val tvReady = AppState.tv != null
    val p = remember(shared) { Actions.describe(ctx, shared.first()) }
    val isMedia = p.mime.startsWith("video/") || p.mime.startsWith("audio/")
    AlertDialog(
        onDismissRequest = { AppState.shared = emptyList() },
        containerColor = Pal.card,
        icon = { Icon(Icons.Rounded.Tv, null, tint = Pal.amber) },
        title = { Text("Отправить на ТВ") },
        text = { Text(if (tvReady) p.name else "Сначала подключитесь к телевизору, затем снова нажмите «Поделиться».") },
        confirmButton = {
            if (tvReady) {
                Column(horizontalAlignment = Alignment.End) {
                    if (isMedia) {
                        Button(onClick = {
                            AppState.shared = emptyList()
                            scope.tv { Actions.cast(ctx, it, p.uri) }
                        }) { Icon(Icons.Rounded.PlayArrow, null); Text(" Смотреть на ТВ") }
                    }
                    TextButton(onClick = {
                        AppState.shared = emptyList()
                        AppState.tab = 3
                        scope.tv {
                            if (p.name.endsWith(".apk", true)) Actions.sendApkFile(ctx, it, p.uri)
                            else Actions.sendFiles(ctx, it, listOf(p.uri))
                        }
                    }) { Text(if (p.name.endsWith(".apk", true)) "Установить на ТВ" else "Скопировать на ТВ") }
                }
            }
        },
        dismissButton = { TextButton(onClick = { AppState.shared = emptyList() }) { Text("Отмена") } }
    )
}
