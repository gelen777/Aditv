package kg.pult.phone

import android.app.Activity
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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
    val photos = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) scope.tv { Actions.showPhotos(ctx, it, uris) }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Экран телефона на ТВ", fontSize = 20.sp, fontWeight = FontWeight.Bold)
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
                    } else {
                        val mpm = ctx.getSystemService(MediaProjectionManager::class.java)
                        capture.launch(mpm.createScreenCaptureIntent())
                    }
                },
                modifier = Modifier.fillMaxWidth().height(56.dp)
            ) { Text("📱 Показать экран телефона на ТВ", fontSize = 17.sp) }
        }
        Text(
            "Всё, что на экране телефона, появится на ТВ: игры, приложения, сайты. " +
                "Поверните телефон — картинка на ТВ повернётся. Звук пока остаётся на телефоне. " +
                "Для фильмов лучше вкладка «Кино» — там качество выше и звук на ТВ.",
            fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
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
