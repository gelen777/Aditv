package kg.pult.phone

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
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
            MaterialTheme(colorScheme = darkColorScheme()) {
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

    private fun handleShare(i: Intent?) {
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
            val link = Regex("https?://\\S+").find(text)?.value ?: return@let
            val host = Uri.parse(link).host.orEmpty()
            val c = AppState.client
            if (host.contains("youtube.com") || host.contains("youtu.be") || Actions.isMediaLink(link)) {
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
        // Android standard: Bundle of headers
        @Suppress("DEPRECATION")
        (ex?.get("android.media.intent.extra.HTTP_HEADERS") as? Bundle)?.let { b ->
            b.keySet().forEach { key -> b.getString(key)?.let { headers[key] = it } }
        }
        AppState.tab = 2
        scope.launch(Dispatchers.IO) {
            try {
                Actions.castExternal(this@MainActivity, c, uri, i.type, title, headers)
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
            val k = if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) "volup" else "voldown"
            scope.launch(Dispatchers.IO) {
                try { c.get("/key", mapOf("k" to k)) } catch (e: Exception) { AppState.message = AppState.friendly(e) }
            }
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
    Scaffold(
        snackbarHost = { SnackbarHost(snack) },
        bottomBar = {
            if (tv != null) {
                NavigationBar {
                    val tabs = listOf("🎮" to "Пульт", "📱" to "Экран", "🎬" to "Кино", "📁" to "Файлы", "📦" to "Прилож.")
                    tabs.forEachIndexed { i, (icon, label) ->
                        NavigationBarItem(
                            selected = AppState.tab == i,
                            onClick = { AppState.tab = i },
                            icon = { Text(icon, fontSize = 20.sp) },
                            label = { Text(label, fontSize = 11.sp, maxLines = 1) }
                        )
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
        title = { Text("Прошлый раз приложение закрылось с ошибкой") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Скопируйте и отправьте этот текст разработчику — по нему ошибку исправят.", fontSize = 13.sp)
                Text(t, fontSize = 11.sp, modifier = Modifier.padding(top = 8.dp))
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

@Composable
fun TvHeader(tv: Tv) {
    val ctx = LocalContext.current
    LaunchedEffect(tv, AppState.visible) {
        if (!AppState.visible) return@LaunchedEffect
        while (true) {
            val info = withContext(Dispatchers.IO) { runCatching { TvClient(tv).get("/info") }.getOrNull() }
            if (info != null) {
                AppState.accessibilityOn = info.optBoolean("accessibility", true)
                AppState.adbOn = info.optBoolean("adb", false)
                AppState.tvVersion = info.optInt("versionCode", 0)
                AppState.tvSdk = info.optInt("sdk", 0)
            }
            delay(5000)
        }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("📺 ${tv.name}", fontWeight = FontWeight.SemiBold, fontSize = 18.sp, maxLines = 1)
                Text(tv.host, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            CheckUpdatesButton()
            CopyLogButton()
            TextButton(onClick = { AppState.forget(ctx) }) { Text("Сменить") }
        }
        if (!AppState.accessibilityOn && !AppState.adbOn) {
            var help by remember { mutableStateOf(false) }
            Text(
                "⚠ ТВ сейчас не принимает кнопки пульта (стрелки, OK, Назад, Домой). Нажмите, чтобы узнать, как включить.",
                color = MaterialTheme.colorScheme.error, fontSize = 13.sp,
                modifier = Modifier.clickable { help = true }
            )
            if (help) AlertDialog(
                onDismissRequest = { help = false },
                title = { Text("Как включить кнопки пульта") },
                text = {
                    Text(
                        "Способ 1 (быстро): на ТВ откройте Настройки → Спец. возможности → PultTV → Включить. " +
                            "На некоторых приставках после обновления PultTV это нужно повторить.\n\n" +
                            "Способ 2 (навсегда, лучше): «Полный пульт». На ТВ: Настройки → Об устройстве → 7 раз нажмите «Номер сборки» → " +
                            "Для разработчиков → включите «Отладка по USB» (и «по сети», если есть). Откройте PultTV на ТВ → кнопка ③ → " +
                            "в окне отметьте «Всегда разрешать» → OK. После этого кнопки работают во всех приложениях и не выключаются после обновлений."
                    )
                },
                confirmButton = { TextButton(onClick = { help = false }) { Text("Понятно") } }
            )
        }
    }
}

@Composable
fun TransferBar(t: Transfer) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        val f = if (t.total > 0) (t.done.toFloat() / t.total).coerceIn(0f, 1f) else 0f
        Text("Передача: ${t.title} — ${(f * 100).toInt()}%  (${humanSize(t.done)} из ${humanSize(t.total)})", fontSize = 13.sp, maxLines = 2)
        LinearProgressIndicator(progress = { f }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
    }
}

// ---------------------------------------------------------------- Updates

/** Copies the phone + TV journal so the user can paste it into the chat with the developer. */
@Composable
fun CopyLogButton() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    TextButton(onClick = {
        scope.launch(Dispatchers.IO) { PultLog.copyAll(ctx.applicationContext) }
    }) { Text("📋") }
}

@Composable
fun CheckUpdatesButton() {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    TextButton(enabled = !busy, onClick = {
        busy = true
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { Updater.check() } }
            busy = false
            r.onSuccess {
                AppState.update = it
                val tvOld = AppState.tv != null && AppState.tvVersion in 1 until it.code
                if (!Updater.isNewer(it) && !tvOld) {
                    AppState.message = "У вас последняя версия (${BuildConfig.VERSION_NAME})"
                }
            }.onFailure { AppState.message = it.message ?: "Не удалось проверить обновления" }
        }
    }) { Text(if (busy) "…" else "⟳ Обновить") }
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
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Доступна новая версия ${r.name}", fontWeight = FontWeight.SemiBold)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (phoneOld) {
                    Button(enabled = !busy, onClick = {
                        scope.launch(Dispatchers.IO) {
                            try { Actions.updatePhone(ctx) } catch (e: Exception) {
                                AppState.message = "Ошибка обновления: ${e.message}"
                            }
                        }
                    }) { Text("Обновить телефон") }
                }
                if (tvOld) {
                    Button(enabled = !busy, onClick = {
                        scope.tv { Actions.updateTv(ctx, it) }
                    }) { Text("Обновить ТВ") }
                }
            }
            if (phoneOld) {
                Text("Телефон: ${BuildConfig.VERSION_NAME} → ${r.name}", fontSize = 12.sp)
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

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Подключение к ТВ", fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Text("1. Установите PultTV на телевизор и откройте его.\n2. Телефон и ТВ — в одной Wi-Fi сети.\n3. Выберите ТВ из списка.", fontSize = 14.sp)

        Text("Найденные телевизоры", fontWeight = FontWeight.SemiBold)
        if (AppState.tvs.isEmpty()) Text("Ищу… (если долго — введите адрес вручную ниже)", fontSize = 14.sp)
        AppState.tvs.forEach { t ->
            Card(Modifier.fillMaxWidth().clickable(enabled = !busy) { choose(t) }) {
                Column(Modifier.padding(16.dp)) {
                    Text("📺 ${t.name}", fontWeight = FontWeight.SemiBold)
                    Text("${t.host}:${t.port}", fontSize = 12.sp)
                }
            }
        }
        OutlinedButton(onClick = { discovery.start() }) { Text("Искать снова") }

        HorizontalDivider()
        Text("Или введите адрес с экрана PultTV на ТВ", fontWeight = FontWeight.SemiBold)
        OutlinedTextField(
            value = manual,
            onValueChange = { manual = it },
            label = { Text("Например 192.168.1.50") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            modifier = Modifier.fillMaxWidth()
        )
        Button(
            enabled = manual.isNotBlank() && !busy,
            onClick = {
                val h = manual.trim().substringBefore(':')
                val port = manual.trim().substringAfter(':', "").toIntOrNull() ?: TV_PORT
                choose(Tv(h, h, port))
            }
        ) { Text(if (busy) "Подключаюсь…" else "Подключить") }
    }
}

// ---------------------------------------------------------------- Remote

@Composable
fun RemoteScreen() {
    val scope = rememberCoroutineScope()
    val view = LocalView.current
    var text by remember { mutableStateOf("") }

    fun key(k: String) {
        view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        scope.tv { it.get("/key", mapOf("k" to k)) }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Pill("⟵ Назад") { key("back") }
            Pill("⌂ Домой") { key("home") }
            Pill("▦ Окна") { key("recents") }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (AppState.touchpad) OutlinedButton(onClick = { AppState.touchpad = false }) { Text("✚ Кнопки") }
            else Button(onClick = {}) { Text("✚ Кнопки") }
            if (AppState.touchpad) Button(onClick = {}) { Text("🖱 Тачпад") }
            else OutlinedButton(onClick = { AppState.touchpad = true }) { Text("🖱 Тачпад") }
        }

        if (AppState.touchpad) {
            Touchpad()
        } else {
            // D-pad
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                RoundKey("▲") { key("up") }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    RoundKey("◀") { key("left") }
                    RoundKey("OK", size = 96.dp, primary = true) { key("ok") }
                    RoundKey("▶") { key("right") }
                }
                RoundKey("▼") { key("down") }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Pill("🔉 −") { key("voldown") }
            Pill("🔇") { key("mute") }
            Pill("🔊 +") { key("volup") }
        }
        // Media buttons work in any app: YouTube, Netflix, players…
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SmallKey("⏮") { key("prev") }
            SmallKey("⏪") { key("rew") }
            SmallKey("⏯") { key("playpause") }
            SmallKey("⏩") { key("fwd") }
            SmallKey("⏭") { key("next") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SmallKey("⏻ Питание") { key("power") }
            SmallKey("🌙 Сон") { key("sleep") }
            SmallKey("⚙") { key("settings") }
            SmallKey("🔔") { key("notifications") }
        }

        HorizontalDivider()
        Text("Ввод текста в выбранное поле на ТВ (поиск и т. п.)", fontSize = 13.sp)
        OutlinedTextField(
            value = text, onValueChange = { text = it },
            singleLine = true, modifier = Modifier.fillMaxWidth(),
            label = { Text("Текст") }
        )
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(onClick = { val t = text; scope.tv { it.get("/text", mapOf("t" to t)) } }) { Text("Отправить на ТВ") }
            OutlinedButton(onClick = { key("enter") }) { Text("Ввод ↵") }
        }
        Text("Кнопки громкости телефона на этой вкладке меняют громкость ТВ.", fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
fun SmallKey(label: String, onClick: () -> Unit) {
    FilledTonalButton(onClick = onClick, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)) {
        Text(label, fontSize = 15.sp, maxLines = 1)
    }
}

@Composable
fun Pill(label: String, onClick: () -> Unit) {
    FilledTonalButton(onClick = onClick, contentPadding = PaddingValues(horizontal = 18.dp, vertical = 12.dp)) {
        Text(label, fontSize = 16.sp)
    }
}

@Composable
fun RoundKey(label: String, size: Dp = 76.dp, primary: Boolean = false, onClick: () -> Unit) {
    if (primary) {
        Button(onClick = onClick, shape = CircleShape, modifier = Modifier.size(size), contentPadding = PaddingValues(0.dp)) {
            Text(label, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        }
    } else {
        FilledTonalButton(onClick = onClick, shape = CircleShape, modifier = Modifier.size(size), contentPadding = PaddingValues(0.dp)) {
            Text(label, fontSize = 24.sp)
        }
    }
}

// ---------------------------------------------------------------- Cast

@Composable
fun CastScreen() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf<JSONObject?>(null) }
    var dragging by remember { mutableStateOf(false) }
    var dragValue by remember { mutableFloatStateOf(0f) }
    var link by remember { mutableStateOf("") }

    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            Actions.keepAccess(ctx, uri)
            scope.tv { Actions.cast(ctx, it, uri) }
        }
    }

    LaunchedEffect(AppState.tv, AppState.visible) {
        if (!AppState.visible) return@LaunchedEffect
        while (true) {
            val c = AppState.client
            if (c != null) status = withContext(Dispatchers.IO) { runCatching { c.get("/status") }.getOrNull() }
            status?.let { st ->
                if (st.optBoolean("active") && st.optInt("count") == Series.episodes.size && Series.episodes.size > 1) {
                    Series.current = st.optInt("index", Series.current)
                } else if (st.optInt("seriesCount") == Series.episodes.size && Series.episodes.size > 1) {
                    Series.current = st.optInt("seriesIndex", Series.current)
                }
            }
            // Poll often only while something is playing.
            delay(if (status?.optBoolean("active") == true) 1000 else 4000)
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // ---- Online cinemas → TV (choose a film like in the app, it plays on the TV)
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("📺 Онлайн-кинотеатр на ТВ", fontSize = 19.sp, fontWeight = FontWeight.Bold)
                Text(
                    "1) Нажмите сервис  2) выберите фильм или серию и нажмите ▶  3) видео само откроется на ТВ. " +
                        "ТВ только показывает видео — не тормозит, а телефоном можно пользоваться.",
                    fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                var sitesTick by remember { mutableStateOf(0) }
                val sites = remember(sitesTick, AppState.visible) { Actions.sites(ctx) }
                sites.chunked(2).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        row.forEach { site ->
                            Box(
                                Modifier
                                    .weight(1f)
                                    .height(64.dp)
                                    .background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(16.dp))
                                    .pointerInput(site.url) {
                                        detectTapGestures(
                                            onTap = { BrowserActivity.open(ctx, site.url) },
                                            onLongPress = {
                                                Actions.removeSite(ctx, site.url)
                                                sitesTick++
                                                AppState.message = "«${site.name}» убрано из списка"
                                            }
                                        )
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    "🎬 ${site.name}", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            }
                        }
                        if (row.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
                OutlinedButton(onClick = { BrowserActivity.open(ctx, null) }, modifier = Modifier.fillMaxWidth()) {
                    Text("＋ Другой сайт (кнопка ★ в браузере добавит его сюда)")
                }
                Button(onClick = { AppState.tab = 1 }, modifier = Modifier.fillMaxWidth()) {
                    Text("📱 Выбрать приложение (Etnomedia, Sakura…) → на ТВ")
                }
            }
        }

        Button(onClick = { pick.launch(arrayOf("video/*", "audio/*")) }, modifier = Modifier.fillMaxWidth().height(56.dp)) {
            Text("🎬 Выбрать фильм на телефоне", fontSize = 17.sp)
        }
        Text(
            "Скачанные фильмы и видео из Telegram: откройте видео → «Поделиться» (или «Открыть в…») → PultTV Пульт → «Смотреть на ТВ». " +
                "Фильм идёт с телефона по Wi-Fi: можно пользоваться телефоном, играть, гасить экран — показ не прервётся. Не выключайте только Wi-Fi.",
            fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        // Which player opens the video on the TV
        Text("Плеер на ТВ", fontWeight = FontWeight.SemiBold)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("just" to "Just Player", "pultv" to "PultTV", "ask" to "Выбрать на ТВ").forEach { (m, label) ->
                if (AppState.tvPlayer == m) Button(onClick = {}) { Text(label, fontSize = 13.sp, maxLines = 1) }
                else OutlinedButton(onClick = { AppState.setPlayer(ctx, m) }) { Text(label, fontSize = 13.sp, maxLines = 1) }
            }
        }
        Text(
            "Ползунок и перемотка ниже работают со встроенным плеером. В Just Player управляйте кнопками ⏯ ⏪ ⏩ на вкладке «Пульт».",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        if (Series.episodes.size > 1) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Сериал из торрента — серий: ${Series.episodes.size}", fontWeight = FontWeight.SemiBold)
                    Text(Series.episodes.getOrNull(Series.current)?.title.orEmpty(), fontSize = 13.sp, maxLines = 2)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(enabled = Series.hasPrev(), onClick = {
                            scope.tv { Actions.playEpisode(it, Series.current - 1) }
                        }) { Text("⏮ Прошлая") }
                        Button(enabled = Series.hasNext(), onClick = {
                            scope.tv { Actions.playEpisode(it, Series.current + 1) }
                        }) { Text("Следующая серия ⏭") }
                    }
                    var open by remember { mutableStateOf(false) }
                    TextButton(onClick = { open = !open }) { Text(if (open) "Скрыть список" else "Все серии") }
                    if (open) {
                        Series.episodes.forEachIndexed { n, ep ->
                            TextButton(onClick = { scope.tv { Actions.playEpisode(it, n) } }) {
                                Text((if (n == Series.current) "▶ " else "") + ep.title, fontSize = 13.sp, maxLines = 2)
                            }
                        }
                    }
                }
            }
        }

        val st = status
        if (st != null && st.optBoolean("active")) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Сейчас на ТВ: ${st.optString("title")}", fontWeight = FontWeight.SemiBold, maxLines = 2)
                    val dur = st.optLong("duration")
                    val pos = st.optLong("position")
                    if (dur > 0) {
                        val v = if (dragging) dragValue else (pos.toFloat() / dur).coerceIn(0f, 1f)
                        Slider(
                            value = v,
                            onValueChange = { dragging = true; dragValue = it },
                            onValueChangeFinished = {
                                val target = (dragValue * dur).toLong()
                                dragging = false
                                scope.tv { it.get("/cmd", mapOf("c" to "seek", "ms" to target.toString())) }
                            }
                        )
                        Text("${humanTime(if (dragging) (dragValue * dur).toLong() else pos)} / ${humanTime(dur)}", fontSize = 13.sp)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Pill("−30с") { scope.tv { it.get("/cmd", mapOf("c" to "rew", "ms" to "30000")) } }
                        Pill(if (st.optBoolean("playing")) "⏸" else "▶") { scope.tv { it.get("/cmd", mapOf("c" to "playpause")) } }
                        Pill("+30с") { scope.tv { it.get("/cmd", mapOf("c" to "fwd", "ms" to "30000")) } }
                    }
                    OutlinedButton(onClick = {
                        scope.tv { it.get("/cmd", mapOf("c" to "stop")) }
                        StreamService.stop(ctx)
                    }) { Text("⏹ Остановить") }
                }
            }
        }

        HorizontalDivider()
        Text("Ссылка (YouTube, сайт, mp4, m3u8…)", fontWeight = FontWeight.SemiBold)
        OutlinedTextField(
            value = link, onValueChange = { link = it }, singleLine = true,
            modifier = Modifier.fillMaxWidth(), label = { Text("https://…") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri)
        )
        OutlinedButton(enabled = link.startsWith("http"), onClick = {
            val l = link.trim()
            val host = Uri.parse(l).host.orEmpty()
            if (host.contains("youtube.com") || host.contains("youtu.be") || Actions.isMediaLink(l)) {
                scope.tv { Actions.openLink(it, l) }
            } else {
                // A page: find the videos on it and let me choose.
                BrowserActivity.open(ctx, l, auto = true)
            }
        }) {
            Text("Найти видео и показать на ТВ")
        }
        Text(
            "Ссылка на страницу с фильмом/серией — PultTV сам найдёт видео на ней (и в плеерах вроде Kodik) и покажет список, если их несколько. YouTube откроется в YouTube на ТВ. Из любого приложения или браузера: «Поделиться» → PultTV Пульт.",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

// ---------------------------------------------------------------- Files

@Composable
fun FilesScreen() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var tvFiles by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var reload by remember { mutableStateOf(0) }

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

    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Button(
            enabled = AppState.transfer == null,
            onClick = { pick.launch(arrayOf("*/*")) },
            modifier = Modifier.fillMaxWidth().height(56.dp)
        ) { Text("📤 Отправить файлы на ТВ", fontSize = 17.sp) }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Файлы на ТВ (${tvFiles.size})", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            TextButton(onClick = { reload++ }) { Text("Обновить") }
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(tvFiles, key = { it.optString("name") }) { f ->
                val name = f.optString("name")
                val ext = name.substringAfterLast('.', "").lowercase()
                val isApk = ext == "apk"
                val isMedia = ext in setOf("mp4", "mkv", "avi", "mov", "webm", "ts", "m4v", "3gp", "flv", "mp3", "m4a", "aac", "flac", "wav", "ogg")
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text(name, fontWeight = FontWeight.SemiBold, maxLines = 2)
                        Text(humanSize(f.optLong("size")), fontSize = 12.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = {
                                scope.tv {
                                    val r = it.get("/openfile", mapOf("name" to name), 180_000)
                                    if (r.optBoolean("install")) Actions.watchInstall(it, r.optInt("seq", -1))
                                }
                            }) {
                                Text(if (isApk) "Установить" else if (isMedia) "▶ Смотреть" else "Открыть на ТВ")
                            }
                            TextButton(onClick = {
                                scope.tv { it.get("/delete", mapOf("name" to name)); reload++ }
                            }) { Text("Удалить") }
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

    var tvMode by remember { mutableStateOf(true) }
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        AppsModeSwitch(tvMode) { tvMode = it }
        if (tvMode) {
            TvAppsSection()
        } else {
        Button(
            enabled = AppState.transfer == null,
            onClick = { pickApk.launch(arrayOf("application/vnd.android.package-archive", "application/octet-stream")) },
            modifier = Modifier.fillMaxWidth()
        ) { Text("📦 Выбрать APK-файл и установить на ТВ") }
        Text(
            "«Открыть на ТВ» — приложение запустится на телевизоре (если его там нет — PultTV перешлёт и установит). " +
                "Так можно смотреть приложения без кнопки трансляции (Etnomedia и др.). Не все телефонные приложения работают на ТВ.",
            fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        OutlinedTextField(
            value = query, onValueChange = { query = it }, singleLine = true,
            modifier = Modifier.fillMaxWidth(), label = { Text("Поиск приложения") }
        )
        val list = apps
        if (list == null) {
            Text("Загружаю список…")
        } else {
            val filtered = list.filter { query.isBlank() || it.label.contains(query, true) || it.pkg.contains(query, true) }
            LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(filtered, key = { it.pkg }) { app ->
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        AppIcon(app.pkg)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(app.label, fontWeight = FontWeight.SemiBold, maxLines = 1)
                            Text(
                                humanSize(app.size) + if (app.files.size > 1) " · ${app.files.size} части" else "",
                                fontSize = 12.sp
                            )
                        }
                        OutlinedButton(
                            enabled = AppState.transfer == null,
                            onClick = { scope.tv { Actions.openAppOnTv(it, app) } }
                        ) { Text("Открыть на ТВ") }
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
        Image(img, contentDescription = null, modifier = Modifier.size(40.dp))
    } else {
        Box(Modifier.size(40.dp))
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
        title = { Text("Отправить на ТВ") },
        text = { Text(if (tvReady) p.name else "Сначала подключитесь к телевизору, затем снова нажмите «Поделиться».") },
        confirmButton = {
            if (tvReady) {
                Column(horizontalAlignment = Alignment.End) {
                    if (isMedia) {
                        TextButton(onClick = {
                            AppState.shared = emptyList()
                            scope.tv { Actions.cast(ctx, it, p.uri) }
                        }) { Text("▶ Смотреть на ТВ") }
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
