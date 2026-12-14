package kg.pult.phone

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.graphics.BitmapFactory
import android.media.projection.MediaProjectionManager
import android.view.HapticFeedbackConstants
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONObject

// ---------------------------------------------------------------- Touchpad (mouse on the TV)

/** Accumulated finger movement, sent to the TV ~30 times per second. */
private class MouseAcc {
    var dx = 0f
    var dy = 0f
    var scroll = 0f
}

@Composable
fun Touchpad(modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    val view = LocalView.current
    val acc = remember { MouseAcc() }

    LaunchedEffect(AppState.tv) {
        withContext(Dispatchers.IO) {
            while (isActive) {
                val c = AppState.client
                var dx = 0f
                var dy = 0f
                var sc = 0f
                synchronized(acc) {
                    dx = acc.dx; dy = acc.dy; sc = acc.scroll
                    acc.dx = 0f; acc.dy = 0f; acc.scroll = 0f
                }
                if (c != null) {
                    try {
                        if (dx != 0f || dy != 0f) {
                            c.get("/mouse", mapOf("dx" to (dx * 1.6f).toString(), "dy" to (dy * 1.6f).toString()))
                        }
                        if (sc != 0f) c.get("/mouse/scroll", mapOf("dy" to (sc * 3f).toString()))
                    } catch (e: Exception) {
                        AppState.message = AppState.friendly(e)
                        delay(1500)
                    }
                }
                delay(30)
            }
        }
    }

    Row(modifier) {
        Box(
            Modifier
                .weight(1f)
                .fillMaxHeight()
                .background(Pal.card, RoundedCornerShape(24.dp))
                .border(1.dp, Pal.line, RoundedCornerShape(24.dp))
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = {
                            view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                            scope.tv { it.get("/mouse/click") }
                        },
                        onLongPress = {
                            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                            scope.tv { it.get("/mouse/click", mapOf("long" to "1")) }
                        }
                    )
                }
                .pointerInput(Unit) {
                    detectDragGestures { change, drag ->
                        change.consume()
                        synchronized(acc) { acc.dx += drag.x; acc.dy += drag.y }
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(Icons.Rounded.TouchApp, null, Modifier.size(34.dp), tint = Pal.line)
                Text(
                    "Водите пальцем — двигается курсор\nНажатие — клик", textAlign = TextAlign.Center,
                    fontSize = 12.sp, color = Pal.muted, modifier = Modifier.padding(top = 8.dp)
                )
            }
        }
        Box(
            Modifier
                .padding(start = 10.dp)
                .width(54.dp)
                .fillMaxHeight()
                .background(Pal.key, RoundedCornerShape(24.dp))
                .pointerInput(Unit) {
                    detectVerticalDragGestures { change, d ->
                        change.consume()
                        synchronized(acc) { acc.scroll -= d }
                    }
                },
            contentAlignment = Alignment.Center
        ) { Icon(Icons.Rounded.UnfoldMore, "Прокрутка", tint = Pal.muted) }
    }
}

// ---------------------------------------------------------------- "Экран" tab: phone screen + photos

@Composable
fun ScreenTab() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    val capture = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val data = res.data
        val tv = AppState.tv
        if (res.resultCode == Activity.RESULT_OK && data != null && tv != null) {
            try {
                MirrorService.start(ctx, res.resultCode, data, tv)
            } catch (e: Exception) {
                AppState.message = "Не удалось начать показ: ${e.message}"
            }
        } else {
            AppState.message = "Показ отменён"
        }
    }
    fun launchCapture() {
        val mpm = ctx.getSystemService(MediaProjectionManager::class.java)
        capture.launch(mpm.createScreenCaptureIntent())
    }
    val audioPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) AppState.message = "Без разрешения звук останется на телефоне"
        launchCapture()
    }
    fun startWholeScreen() {
        if (AppState.tv == null) {
            AppState.message = "Сначала выберите телевизор"
        } else if (Build.VERSION.SDK_INT >= 29 &&
            ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            audioPerm.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            launchCapture()
        }
    }
    val photos = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) scope.tv { Actions.showPhotos(ctx, it, uris) }
    }

    val phoneApps by produceState<List<AppItem>?>(null) {
        value = withContext(Dispatchers.IO) { runCatching { Actions.loadApps(ctx) }.getOrDefault(emptyList()) }
    }
    var showAll by remember { mutableStateOf(false) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // ---- Now showing
        if (MirrorService.running) {
            Panel(Modifier.fillMaxWidth(), color = Pal.redDeep) {
                Row(Modifier.padding(start = 16.dp, end = 10.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Dot(Pal.red, 10.dp)
                    Text(
                        "Идёт показ на ТВ", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f).padding(start = 10.dp)
                    )
                    Button(
                        onClick = { MirrorService.stop(ctx) },
                        colors = ButtonDefaults.buttonColors(containerColor = Pal.red, contentColor = Color.Black)
                    ) { Icon(Icons.Rounded.Stop, null, Modifier.size(18.dp)); Text(" Стоп") }
                }
            }
        }

        // ---- Quick actions
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Tile(Icons.Rounded.ScreenShare, "Весь экран", "телефона на ТВ", Modifier.weight(1f), accent = true) { startWholeScreen() }
            Tile(Icons.Rounded.Photo, "Фото", "показать на ТВ", Modifier.weight(1f)) { photos.launch(arrayOf("image/*")) }
        }

        // ---- Video apps
        SectionTitle("Приложение на ТВ")
        Hint("Нажмите — приложение откроется, а его видео со звуком пойдёт на ТВ.")
        val list = phoneApps
        if (list == null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(18.dp), color = Pal.amber, strokeWidth = 2.dp)
                Hint("  Загружаю приложения…")
            }
        } else {
            val video = list.filter { it.video }
            val others = list.filter { !it.video }
            Panel(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(8.dp)) {
                    if (video.isEmpty()) Hint("Видео-приложения не найдены — откройте все приложения.", Modifier.padding(8.dp))
                    AppGrid(video) { MirrorStartActivity.watchApp(ctx, it.pkg) }
                    TextButton(onClick = { showAll = !showAll }, modifier = Modifier.fillMaxWidth()) {
                        Text(if (showAll) "Скрыть остальные" else "Все приложения · ${others.size}")
                        Icon(if (showAll) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
                    }
                    if (showAll) AppGrid(others) { MirrorStartActivity.watchApp(ctx, it.pkg) }
                }
            }
        }

        // ---- Floating button
        var bubble by remember { mutableStateOf(FloatingButtonService.running) }
        LaunchedEffect(AppState.visible) {
            bubble = FloatingButtonService.running
            if (ctx.getSharedPreferences("pult", 0).getBoolean("bubbleWanted", false) &&
                FloatingButtonService.canShow(ctx) && !FloatingButtonService.running
            ) {
                FloatingButtonService.start(ctx); bubble = true
            }
        }
        Panel(Modifier.fillMaxWidth()) {
            Box(Modifier.padding(horizontal = 10.dp, vertical = 4.dp)) {
                ListRow(Icons.Rounded.CastConnected, "Кнопка «На ТВ» поверх приложений", "Включили фильм где угодно — нажали кнопку") {
                    Switch(
                        checked = bubble,
                        colors = SwitchDefaults.colors(checkedTrackColor = Pal.amber, checkedThumbColor = Pal.onAmber),
                        onCheckedChange = { on ->
                            ctx.getSharedPreferences("pult", 0).edit().putBoolean("bubbleWanted", on).apply()
                            if (!on) {
                                FloatingButtonService.stop(ctx); bubble = false
                            } else if (!FloatingButtonService.canShow(ctx)) {
                                AppState.message = "Разрешите «Поверх других приложений» для PultTV Пульт и вернитесь"
                                try {
                                    ctx.startActivity(
                                        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:" + ctx.packageName))
                                    )
                                } catch (_: Exception) {
                                }
                            } else {
                                FloatingButtonService.start(ctx); bubble = true
                            }
                        }
                    )
                }
            }
        }

        // ---- Settings (collapsed)
        Expandable("Настройки показа", Icons.Rounded.Tune) { ScreenSettings(scope) }
        Hint("Показ идёт, пока приложение открыто на телефоне. Чтобы пользоваться телефоном во время фильма, используйте вкладку «Кино».")
        VSpace(8.dp)
    }
}

/** Grid of app icons, 4 per row. */
@Composable
fun AppGrid(apps: List<AppItem>, onTap: (AppItem) -> Unit) {
    apps.chunked(4).forEach { row ->
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            row.forEach { app ->
                Column(
                    Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(14.dp))
                        .pointerInput(app.pkg) {
                            detectTapGestures(onTap = {
                                if (AppState.tv == null) AppState.message = "Сначала выберите телевизор" else onTap(app)
                            })
                        }
                        .padding(vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    AppIcon(app.pkg)
                    Text(
                        app.label, fontSize = 12.sp, maxLines = 1, textAlign = TextAlign.Center,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 6.dp, start = 2.dp, end = 2.dp)
                    )
                }
            }
            repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }
}

@Composable
fun ScreenSettings(scope: kotlinx.coroutines.CoroutineScope) {
    val ctx = LocalContext.current
    val prefs = ctx.getSharedPreferences("pult", 0)

    Text("Качество", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    var quality by remember { mutableStateOf(prefs.getString("mirrorQuality", "max") ?: "max") }
    Segmented(listOf("normal" to "Обычное", "high" to "Высокое", "max" to "Максимум"), quality, Modifier.fillMaxWidth()) { m ->
        quality = m
        prefs.edit().putString("mirrorQuality", m).apply()
        if (MirrorService.running) AppState.message = "Новое качество — при следующем запуске показа"
    }
    Hint(
        when (quality) {
            "normal" -> "720p · 30 кадров/с — для слабого Wi-Fi"
            "high" -> "1080p · 60 кадров/с"
            else -> "Как на экране телефона · 60 кадров/с · нужен хороший Wi-Fi"
        }
    )

    Text("Размер на ТВ", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    var mode by remember { mutableStateOf(prefs.getString("mirrorMode", "fit") ?: "fit") }
    Segmented(listOf("fit" to "Вписать", "fill" to "Весь экран", "stretch" to "Растянуть"), mode, Modifier.fillMaxWidth()) { m ->
        mode = m
        prefs.edit().putString("mirrorMode", m).apply()
        scope.tv { it.get("/mirror/mode", mapOf("m" to m)) }
    }

    OnlyVideoControls()

    var quiet by remember { mutableStateOf(Quiet.enabled(ctx)) }
    var quietAccess by remember { mutableStateOf(Quiet.hasAccess(ctx)) }
    LaunchedEffect(AppState.visible) { quietAccess = Quiet.hasAccess(ctx) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Скрывать уведомления", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Hint("«Не беспокоить» на время показа")
        }
        Switch(
            checked = quiet,
            colors = SwitchDefaults.colors(checkedTrackColor = Pal.amber, checkedThumbColor = Pal.onAmber),
            onCheckedChange = { quiet = it; Quiet.setEnabled(ctx, it) }
        )
    }
    if (quiet && !quietAccess) {
        OutlinedButton(onClick = {
            try { ctx.startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)) } catch (_: Exception) {}
        }) { Text("Разрешить «Не беспокоить»") }
    }
}

// ---------------------------------------------------------------- Apps on the TV

@Composable
fun TvAppsSection() {
    val scope = rememberCoroutineScope()
    var reload by remember { mutableIntStateOf(0) }
    var askUninstall by remember { mutableStateOf<JSONObject?>(null) }
    val apps by produceState<List<JSONObject>?>(null, AppState.tv, reload) {
        val c = AppState.client
        value = if (c == null) emptyList() else withContext(Dispatchers.IO) {
            runCatching {
                val arr = c.get("/apps").optJSONArray("apps")
                if (arr == null) emptyList() else List(arr.length()) { arr.getJSONObject(it) }
            }.getOrElse {
                AppState.message = AppState.friendly(it)
                emptyList()
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Hint("Нажмите — запустить на ТВ. Удержание — удалить.", Modifier.weight(1f))
            IconButton(onClick = { reload++ }) { Icon(Icons.Rounded.Refresh, "Обновить", tint = Pal.muted) }
        }
        val list = apps
        if (list == null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(18.dp), color = Pal.amber, strokeWidth = 2.dp)
                Hint("  Загружаю приложения ТВ…")
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(84.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(list, key = { it.optString("pkg") }) { app ->
                    val pkg = app.optString("pkg")
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(Pal.card)
                            .pointerInput(pkg) {
                                detectTapGestures(
                                    onTap = {
                                        scope.tv { c ->
                                            c.get("/launch", mapOf("pkg" to pkg))
                                            AppState.message = "Запускаю «${app.optString("label")}» на ТВ"
                                        }
                                    },
                                    onLongPress = { askUninstall = app }
                                )
                            }
                            .padding(horizontal = 4.dp, vertical = 12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        TvAppIcon(pkg)
                        Text(
                            app.optString("label"), fontSize = 12.sp, maxLines = 2, textAlign = TextAlign.Center,
                            lineHeight = 14.sp, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp)
                        )
                    }
                }
            }
        }
    }

    askUninstall?.let { app ->
        AlertDialog(
            onDismissRequest = { askUninstall = null },
            containerColor = Pal.card,
            icon = { Icon(Icons.Rounded.DeleteOutline, null, tint = Pal.red) },
            title = { Text("Удалить с ТВ?") },
            text = {
                Text(
                    "«${app.optString("label")}» будет удалено с телевизора. На ТВ появится окно — подтвердите кнопкой OK." +
                        if (app.optBoolean("system")) "\n\nЭто системное приложение: его, скорее всего, удалить нельзя." else ""
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val pkg = app.optString("pkg")
                    askUninstall = null
                    scope.tv { it.get("/uninstall", mapOf("pkg" to pkg)) }
                }) { Text("Удалить", color = Pal.red) }
            },
            dismissButton = { TextButton(onClick = { askUninstall = null }) { Text("Отмена") } }
        )
    }
}

@Composable
fun TvAppIcon(pkg: String) {
    val icon by produceState<ImageBitmap?>(AppState.tvIcons[pkg], pkg) {
        if (value == null) {
            val c = AppState.client ?: return@produceState
            value = withContext(Dispatchers.IO) {
                runCatching {
                    val b = c.bytes("/appicon", mapOf("pkg" to pkg))
                    BitmapFactory.decodeByteArray(b, 0, b.size)?.asImageBitmap()
                }.getOrNull()
            }
            value?.let { AppState.tvIcons[pkg] = it }
        }
    }
    val img = icon
    if (img != null) Image(img, contentDescription = null, modifier = Modifier.size(48.dp))
    else Box(Modifier.size(48.dp).background(Pal.cardHigh, RoundedCornerShape(12.dp)))
}

/** Crop of the phone picture on the TV (normalized 0…1). Saved on the phone and sent to the TV. */
private object Crop {
    var top = 0f
    var height = 0f // 0 = whole screen
    fun load(c: android.content.Context) {
        val p = c.getSharedPreferences("pult", 0)
        top = p.getFloat("cropTop", 0f); height = p.getFloat("cropH", 0f)
    }
    fun save(c: android.content.Context) {
        c.getSharedPreferences("pult", 0).edit().putFloat("cropTop", top).putFloat("cropH", height).apply()
    }
}

@Composable
fun OnlyVideoControls() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var tick by remember { mutableIntStateOf(0) }
    remember { Crop.load(ctx); 0 }
    val dm = ctx.resources.displayMetrics
    val portraitW = minOf(dm.widthPixels, dm.heightPixels).toFloat()
    val portraitH = maxOf(dm.widthPixels, dm.heightPixels).toFloat()
    // Height of a 16:9 video across the full phone width, as a part of the screen height.
    val video169 = portraitW * 9f / 16f / portraitH

    fun send() {
        Crop.save(ctx)
        tick++
        val params = if (Crop.height <= 0f) mapOf("off" to "1") else mapOf(
            "l" to "0", "t" to Crop.top.toString(), "r" to "1", "b" to (Crop.top + Crop.height).coerceAtMost(1f).toString()
        )
        scope.tv { it.get("/mirror/crop", params) }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Только видео", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        Hint("ТВ показывает только окно с видео, без кнопок приложения.")
        val presets = listOf(
            "full" to (0f to 0f),
            "top" to (0.035f to video169),
            "center" to ((1f - video169) / 2f to video169)
        )
        val selected = tick.let {
            presets.firstOrNull { (_, v) ->
                (v.second == 0f && Crop.height <= 0f) ||
                    (v.second > 0f && kotlin.math.abs(Crop.top - v.first) < 0.002f && kotlin.math.abs(Crop.height - v.second) < 0.002f)
            }?.first ?: "custom"
        }
        Segmented(
            listOf("full" to "Весь экран", "top" to "Видео сверху", "center" to "По центру"), selected, Modifier.fillMaxWidth()
        ) { k ->
            val v = presets.first { it.first == k }.second
            Crop.top = v.first; Crop.height = v.second; send()
        }
        if (Crop.height > 0f) {
            Hint("Подстройка рамки")
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                val m = Modifier.weight(1f)
                FilledTonalIconButton(onClick = { Crop.top = (Crop.top - 0.01f).coerceAtLeast(0f); send() }, modifier = m) {
                    Icon(Icons.Rounded.KeyboardArrowUp, "Выше")
                }
                FilledTonalIconButton(onClick = { Crop.top = (Crop.top + 0.01f).coerceAtMost(1f - Crop.height); send() }, modifier = m) {
                    Icon(Icons.Rounded.KeyboardArrowDown, "Ниже")
                }
                FilledTonalIconButton(onClick = { Crop.height = (Crop.height + 0.01f).coerceAtMost(1f - Crop.top); send() }, modifier = m) {
                    Icon(Icons.Rounded.Add, "Больше")
                }
                FilledTonalIconButton(onClick = { Crop.height = (Crop.height - 0.01f).coerceAtLeast(0.05f); send() }, modifier = m) {
                    Icon(Icons.Rounded.Remove, "Меньше")
                }
            }
        }
    }
}
