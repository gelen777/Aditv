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
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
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
fun Touchpad() {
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

    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth().height(300.dp)) {
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(18.dp))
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
                Text(
                    "Водите пальцем — двигается курсор на ТВ.\nНажатие — клик, долгое — долгий клик.",
                    textAlign = TextAlign.Center, fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Box(
                Modifier
                    .padding(start = 8.dp)
                    .width(52.dp)
                    .fillMaxHeight()
                    .background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(18.dp))
                    .pointerInput(Unit) {
                        detectVerticalDragGestures { change, d ->
                            change.consume()
                            synchronized(acc) { acc.scroll -= d }
                        }
                    },
                contentAlignment = Alignment.Center
            ) { Text("⇕", fontSize = 22.sp) }
        }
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
                AppState.message = "Не удалось начать показ экрана: ${e.message}"
            }
        } else {
            AppState.message = "Показ экрана отменён"
        }
    }
    fun launchCapture() {
        val mpm = ctx.getSystemService(MediaProjectionManager::class.java)
        capture.launch(mpm.createScreenCaptureIntent())
    }
    // Sound permission is asked first (Android calls it "record audio" — it captures app sound only).
    val audioPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) AppState.message = "Без разрешения звук останется на телефоне"
        launchCapture()
    }
    var quiet by remember { mutableStateOf(Quiet.enabled(ctx)) }
    var quietAccess by remember { mutableStateOf(Quiet.hasAccess(ctx)) }
    LaunchedEffect(AppState.visible) { quietAccess = Quiet.hasAccess(ctx) }

    val photos = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) scope.tv { Actions.showPhotos(ctx, it, uris) }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // ---- Watch any phone app on the TV
        Text("📺 Смотреть приложение на ТВ", fontSize = 20.sp, fontWeight = FontWeight.Bold)
        Text(
            "Выберите приложение — его экран со звуком пойдёт на ТВ, и оно сразу откроется. Выберите фильм и смотрите на ТВ. " +
                "Остановить — красная кнопка ⏹ или уведомление.",
            fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (MirrorService.running) {
            Button(onClick = { MirrorService.stop(ctx) }, modifier = Modifier.fillMaxWidth()) { Text("⏹ Остановить показ на ТВ") }
        }
        val phoneApps by produceState<List<AppItem>?>(null) {
            value = withContext(Dispatchers.IO) { runCatching { Actions.loadApps(ctx) }.getOrDefault(emptyList()) }
        }
        val appsList = phoneApps
        if (appsList == null) {
            Text("Загружаю приложения…", fontSize = 13.sp)
        } else {
            appsList.chunked(4).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    row.forEach { app ->
                        Column(
                            Modifier
                                .weight(1f)
                                .pointerInput(app.pkg) {
                                    detectTapGestures(onTap = {
                                        if (AppState.tv == null) AppState.message = "Сначала выберите телевизор"
                                        else MirrorStartActivity.watchApp(ctx, app.pkg)
                                    })
                                }
                                .padding(vertical = 6.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            AppIcon(app.pkg)
                            Text(app.label, fontSize = 11.sp, maxLines = 2, textAlign = TextAlign.Center)
                        }
                    }
                    repeat(4 - row.size) { androidx.compose.foundation.layout.Spacer(Modifier.weight(1f)) }
                }
            }
        }
        HorizontalDivider()

        Text("Экран телефона на ТВ", fontSize = 20.sp, fontWeight = FontWeight.Bold)

        // Floating button over all apps
        var bubble by remember { mutableStateOf(FloatingButtonService.running) }
        LaunchedEffect(AppState.visible) {
            bubble = FloatingButtonService.running
            // Came back from the permission screen: turn the button on if allowed now.
            if (ctx.getSharedPreferences("pult", 0).getBoolean("bubbleWanted", false) &&
                FloatingButtonService.canShow(ctx) && !FloatingButtonService.running
            ) {
                FloatingButtonService.start(ctx); bubble = true
            }
        }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("🫧 Кнопка «📺 На ТВ» поверх всех приложений", fontWeight = FontWeight.SemiBold)
                        Text(
                            "Откройте любое приложение (Etnomedia, Sakura, AnimeOn…), включите фильм и нажмите 📺 — " +
                                "он пойдёт на ТВ со звуком. ⏹ — остановить. Кнопку можно перетаскивать.",
                            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = bubble, onCheckedChange = { on ->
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
                    })
                }
            }
        }
        if (MirrorService.running) {
            Text("● Идёт показ экрана", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
            Button(onClick = { MirrorService.stop(ctx) }, modifier = Modifier.fillMaxWidth().height(56.dp)) {
                Text("⏹ Остановить показ экрана", fontSize = 17.sp)
            }
        } else {
            Button(
                onClick = {
                    if (AppState.tv == null) {
                        AppState.message = "Сначала выберите телевизор"
                    } else if (Build.VERSION.SDK_INT >= 29 &&
                        ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
                    ) {
                        audioPerm.launch(Manifest.permission.RECORD_AUDIO)
                    } else {
                        launchCapture()
                    }
                },
                modifier = Modifier.fillMaxWidth().height(56.dp)
            ) { Text("📱 Показать экран телефона на ТВ", fontSize = 17.sp) }
        }
        // Quality
        Text("Качество", fontWeight = FontWeight.SemiBold)
        var quality by remember { mutableStateOf(ctx.getSharedPreferences("pult", 0).getString("mirrorQuality", "max") ?: "max") }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("normal" to "Обычное", "high" to "Высокое", "max" to "Максимум").forEach { (m, label) ->
                val pick = {
                    quality = m
                    ctx.getSharedPreferences("pult", 0).edit().putString("mirrorQuality", m).apply()
                    if (MirrorService.running) AppState.message = "Новое качество — при следующем запуске показа"
                }
                if (quality == m) Button(onClick = pick) { Text(label, fontSize = 13.sp, maxLines = 1) }
                else OutlinedButton(onClick = pick) { Text(label, fontSize = 13.sp, maxLines = 1) }
            }
        }
        Text(
            when (quality) {
                "normal" -> "720p, 30 кадров/с — для слабого Wi-Fi."
                "high" -> "1080p, 60 кадров/с."
                else -> "Родное разрешение экрана телефона, 60 кадров/с, 20 Мбит/с. Нужен хороший Wi-Fi (лучше 5 ГГц)."
            } + " Показ экрана не может быть выше разрешения экрана телефона. 4K-фильм с телефона в настоящем 4K — через вкладку «Кино»: ТВ получает исходный файл без потерь.",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        // "Only video": the TV shows just the video area of the phone picture
        OnlyVideoControls()

        // Picture size on the TV
        Text("Размер картинки на ТВ", fontWeight = FontWeight.SemiBold)
        var mode by remember { mutableStateOf(ctx.getSharedPreferences("pult", 0).getString("mirrorMode", "fit") ?: "fit") }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("fit" to "Вписать", "fill" to "На весь экран", "stretch" to "Растянуть").forEach { (m, label) ->
                val pick = {
                    mode = m
                    ctx.getSharedPreferences("pult", 0).edit().putString("mirrorMode", m).apply()
                    scope.tv { it.get("/mirror/mode", mapOf("m" to m)) }
                }
                if (mode == m) Button(onClick = pick) { Text(label, fontSize = 13.sp, maxLines = 1) }
                else OutlinedButton(onClick = pick) { Text(label, fontSize = 13.sp, maxLines = 1) }
            }
        }
        Text(
            "«На весь экран» — без чёрных полос, края картинки немного обрезаются. «Растянуть» — без обрезки, но картинка вытягивается. " +
                "Для фильма поверните телефон горизонтально.",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Text(
            "Всё, что на экране телефона, появится на ТВ вместе со звуком (Android 10+). " +
                "Поверните телефон — картинка на ТВ повернётся. " +
                "Некоторые онлайн-кинотеатры запрещают передавать свой звук и изображение — тогда на ТВ будет тишина или чёрный экран.",
            fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        // Hide notifications on the TV
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Скрывать уведомления", fontWeight = FontWeight.SemiBold)
                Text(
                    "На время показа включается «Не беспокоить» — всплывающие уведомления не попадут на ТВ. Будильники работают.",
                    fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(checked = quiet, onCheckedChange = { quiet = it; Quiet.setEnabled(ctx, it) })
        }
        if (quiet && !quietAccess) {
            OutlinedButton(onClick = {
                try {
                    ctx.startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
                } catch (_: Exception) {
                }
            }) { Text("Разрешить «Не беспокоить» для PultTV Пульт") }
        }

        Text(
            "Совет (Android 14+): в окне «Начать трансляцию» выберите «Одно приложение» и откройте фильм — " +
                "на ТВ попадёт только он, без уведомлений и других приложений.",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            "Показ экрана работает, пока приложение открыто на телефоне — так устроен Android. " +
                "Чтобы фильм шёл на ТВ, а телефоном можно было пользоваться: файл с телефона — вкладка «Кино»; " +
                "YouTube — «Поделиться» → PultTV Пульт (откроется в YouTube на ТВ).",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        HorizontalDivider()
        Text("Фото на ТВ", fontSize = 20.sp, fontWeight = FontWeight.Bold)
        OutlinedButton(onClick = { photos.launch(arrayOf("image/*")) }, modifier = Modifier.fillMaxWidth()) {
            Text("🖼 Выбрать фото и показать на ТВ")
        }
        Text(
            "Можно выбрать несколько — листайте их стрелками ◀ ▶ на пульте.",
            fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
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
            Text("Нажмите — запустить на ТВ. Долгое нажатие — удалить.", fontSize = 13.sp, modifier = Modifier.weight(1f))
            TextButton(onClick = { reload++ }) { Text("Обновить") }
        }
        val list = apps
        if (list == null) {
            Text("Загружаю приложения ТВ…")
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(86.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(list, key = { it.optString("pkg") }) { app ->
                    val pkg = app.optString("pkg")
                    Column(
                        Modifier
                            .fillMaxWidth()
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
                            .padding(4.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        TvAppIcon(pkg)
                        Text(app.optString("label"), fontSize = 12.sp, maxLines = 2, textAlign = TextAlign.Center)
                    }
                }
            }
        }
    }

    askUninstall?.let { app ->
        AlertDialog(
            onDismissRequest = { askUninstall = null },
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
                }) { Text("Удалить") }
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
    if (img != null) Image(img, contentDescription = null, modifier = Modifier.size(52.dp))
    else Box(Modifier.size(52.dp).background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(12.dp)))
}

/** Switch at the top of the "Apps" tab. */
@Composable
fun AppsModeSwitch(tvMode: Boolean, onChange: (Boolean) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (tvMode) Button(onClick = {}) { Text("📺 На ТВ") } else OutlinedButton(onClick = { onChange(true) }) { Text("📺 На ТВ") }
        if (!tvMode) Button(onClick = {}) { Text("📲 С телефона") } else OutlinedButton(onClick = { onChange(false) }) { Text("📲 С телефона") }
    }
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

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("🎬 Только видео (без интерфейса телефона)", fontWeight = FontWeight.SemiBold)
            Text(
                "ТВ вырезает окно с видео и показывает только его. Включите показ, откройте фильм и подберите рамку — меняется сразу на ТВ. " +
                    "Если повернуть телефон или открыть видео на весь экран — ТВ сам покажет всё изображение.",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            val cur = tick.let { if (Crop.height <= 0f) "full" else "custom" }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                val presets = listOf(
                    "Весь экран" to (0f to 0f),
                    "Видео сверху" to (0.035f to video169),
                    "По центру" to ((1f - video169) / 2f to video169)
                )
                presets.forEach { (label, v) ->
                    val selected = (v.second == 0f && cur == "full") ||
                        (v.second > 0f && kotlin.math.abs(Crop.top - v.first) < 0.002f && kotlin.math.abs(Crop.height - v.second) < 0.002f)
                    val click = { Crop.top = v.first; Crop.height = v.second; send() }
                    if (selected) Button(onClick = click) { Text(label, fontSize = 12.sp, maxLines = 1) }
                    else OutlinedButton(onClick = click) { Text(label, fontSize = 12.sp, maxLines = 1) }
                }
            }
            if (Crop.height > 0f) {
                Text("Подстройка рамки:", fontSize = 12.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(onClick = { Crop.top = (Crop.top - 0.01f).coerceAtLeast(0f); send() }) { Text("▲ выше") }
                    OutlinedButton(onClick = { Crop.top = (Crop.top + 0.01f).coerceAtMost(1f - Crop.height); send() }) { Text("▼ ниже") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(onClick = { Crop.height = (Crop.height + 0.01f).coerceAtMost(1f - Crop.top); send() }) { Text("＋ больше") }
                    OutlinedButton(onClick = { Crop.height = (Crop.height - 0.01f).coerceAtLeast(0.05f); send() }) { Text("－ меньше") }
                }
            }
        }
    }
}
