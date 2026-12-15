package kg.pult.phone

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.BitmapFactory
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.composed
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// ---------------------------------------------------------------- «Продолжить просмотр»

private fun ago(t: Long): String {
    val m = (System.currentTimeMillis() - t) / 60_000
    return when {
        m < 1 -> "только что"
        m < 60 -> "$m мин назад"
        m < 24 * 60 -> "${m / 60} ч назад"
        m < 48 * 60 -> "вчера"
        else -> "${m / (24 * 60)} дн назад"
    }
}

@Composable
fun HistoryRow() {
    val list = History.entries
    if (list.isEmpty()) return
    var menuFor by remember { mutableStateOf<Watched?>(null) }
    var askClear by remember { mutableStateOf(false) }
    Column {
        SectionTitle("Продолжить просмотр") {
            TextButton(onClick = { askClear = true }) { Text("Очистить", color = Pal.muted, fontSize = 13.sp) }
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 6.dp)) {
            items(list, key = { it.id }) { e -> HistoryCard(e, onMenu = { menuFor = e }) }
        }
    }
    menuFor?.let { e -> HistoryMenu(e) { menuFor = null } }
    if (askClear) AlertDialog(
        onDismissRequest = { askClear = false },
        containerColor = Pal.card,
        title = { Text("Очистить историю?") },
        text = { Text("Список «Продолжить просмотр» и картинки удалятся с телефона. Фильмы и торренты не затрагиваются.") },
        confirmButton = { TextButton(onClick = { History.clear(); askClear = false }) { Text("Очистить", color = Pal.red) } },
        dismissButton = { TextButton(onClick = { askClear = false }) { Text("Отмена") } },
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HistoryCard(e: Watched, onMenu: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val picture by produceState<ImageBitmap?>(null, e.img) {
        value = withContext(Dispatchers.IO) {
            History.imageFile(e)?.let { f -> runCatching { BitmapFactory.decodeFile(f.path)?.asImageBitmap() }.getOrNull() }
        }
    }
    val appIcon by produceState<ImageBitmap?>(null, e.pkg) {
        value = if (e.pkg.isBlank()) null else withContext(Dispatchers.IO) {
            runCatching { ctx.packageManager.getApplicationIcon(e.pkg).toBitmap(72, 72).asImageBitmap() }.getOrNull()
        }
    }
    Column(
        Modifier.width(168.dp).clip(RoundedCornerShape(14.dp)).background(Pal.card)
            .combinedClickable(
                onClick = { scope.tv { History.resume(ctx, it, e) } },
                onLongClick = onMenu,
            )
    ) {
        Box(Modifier.fillMaxWidth().height(95.dp).background(Pal.key), contentAlignment = Alignment.Center) {
            val pic = picture
            val icon = appIcon
            when {
                pic != null -> Image(pic, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                icon != null -> Image(icon, null, Modifier.size(44.dp))
                else -> Icon(Icons.Rounded.Movie, null, Modifier.size(36.dp), tint = Pal.muted)
            }
            // App badge in the corner when there is a picture.
            if (pic != null && icon != null) {
                Image(
                    icon, null,
                    Modifier.align(Alignment.TopStart).padding(6.dp).size(22.dp).clip(RoundedCornerShape(6.dp))
                )
            }
            Box(
                Modifier.align(Alignment.Center).size(36.dp).clip(RoundedCornerShape(18.dp)).background(Pal.bg.copy(alpha = 0.55f)),
                contentAlignment = Alignment.Center
            ) { Icon(Icons.Rounded.PlayArrow, "Продолжить", tint = Pal.text) }
        }
        if (e.dur > 0) LinearProgressIndicator(
            progress = { (e.pos.toFloat() / e.dur).coerceIn(0f, 1f) },
            color = Pal.amber, trackColor = Pal.key, modifier = Modifier.fillMaxWidth().height(3.dp)
        )
        Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            Text(e.name, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 16.sp)
            val ep = if (e.episodes > 1) "Серия ${e.idx + 1}/${e.episodes}" else if (e.dur > 0) "${humanTime(e.pos)} из ${humanTime(e.dur)}" else null
            if (ep != null) Text(ep, fontSize = 12.sp, color = Pal.amber, maxLines = 1)
            Text("${e.source} · ${ago(e.time)}", fontSize = 11.sp, color = Pal.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun HistoryMenu(e: Watched, close: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = close,
        containerColor = Pal.card,
        title = { Text(e.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Hint("Откуда: ${e.source}")
                if (e.episodes > 1) Hint("Серия ${e.idx + 1} из ${e.episodes}: ${e.title}")
                if (e.dur > 0) Hint("Остановились на ${humanTime(e.pos)} из ${humanTime(e.dur)}")
                Hint("Смотрели ${ago(e.time)}")
                if (e.page.isNotBlank()) Hint(e.page, Modifier.padding(top = 4.dp))
                VSpace(8.dp)
                ListRow(Icons.Rounded.PlayArrow, "Продолжить", null, onClick = { close(); scope.tv { History.resume(ctx, it, e) } })
                ListRow(Icons.Rounded.Replay, "С начала", null, onClick = { close(); scope.tv { History.resume(ctx, it, e, fromStart = true) } })
                if (e.page.isNotBlank()) ListRow(Icons.Rounded.OpenInNew, "Открыть страницу", "если ссылка на видео устарела", onClick = {
                    close(); BrowserActivity.open(ctx, e.page, auto = true)
                })
                if (e.pkg.isNotBlank()) ListRow(Icons.Rounded.OpenInNew, "Открыть «${e.source}»", "если ссылка на видео устарела", onClick = {
                    close()
                    ctx.packageManager.getLaunchIntentForPackage(e.pkg)?.let { ctx.startActivity(it) }
                        ?: run { AppState.message = "Приложение «${e.source}» не найдено" }
                })
                ListRow(Icons.Rounded.DeleteOutline, "Убрать из истории", null, onClick = { History.remove(e.id); close() })
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("Закрыть") } },
    )
}

// ---------------------------------------------------------------- episodes without leaving the video

@Composable
fun EpisodesDialog(close: () -> Unit) {
    val scope = rememberCoroutineScope()
    val eps = Series.episodes
    val state = rememberLazyListState()
    LaunchedEffect(Unit) { runCatching { state.scrollToItem((Series.current - 2).coerceAtLeast(0)) } }
    AlertDialog(
        onDismissRequest = close,
        containerColor = Pal.card,
        title = { Text("Серии · ${eps.size}") },
        text = {
            LazyColumn(state = state, modifier = Modifier.height(380.dp)) {
                itemsIndexed(eps) { n, ep ->
                    val now = n == Series.current
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                            .background(if (now) Pal.amberDeep else Pal.card)
                            .combinedClickableCompat { close(); scope.tv { Actions.playEpisode(it, n) } }
                            .padding(horizontal = 12.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("${n + 1}", color = if (now) Pal.amber else Pal.muted, fontWeight = FontWeight.Bold, modifier = Modifier.width(34.dp))
                        Text(ep.title, color = if (now) Pal.amber else Pal.text, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        if (now) Icon(Icons.Rounded.PlayArrow, null, tint = Pal.amber)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("Закрыть") } },
    )
}

@OptIn(ExperimentalFoundationApi::class)
private fun Modifier.combinedClickableCompat(onClick: () -> Unit): Modifier = this.combinedClickable(onClick = onClick)

// ---------------------------------------------------------------- journal

@Composable
fun JournalDialog(close: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var side by remember { mutableStateOf("phone") }
    var onlyErrors by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    var askClear by remember { mutableStateOf(false) }
    val text by produceState("…", side, reload) {
        value = withContext(Dispatchers.IO) { if (side == "phone") PultLog.phoneText() else PultLog.tvText() }
    }
    val lines = remember(text, onlyErrors) {
        text.lines().filter { it.isNotBlank() && (!onlyErrors || PultLog.isProblem(it)) }.reversed()
    }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(Pal.bg).padding(top = 8.dp)) {
            Row(Modifier.padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Журнал", fontSize = 20.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                IconButton(onClick = { reload++ }) { Icon(Icons.Rounded.Refresh, "Обновить", tint = Pal.muted) }
                IconButton(onClick = { scope.launch(Dispatchers.IO) { PultLog.copyAll(ctx.applicationContext) } }) {
                    Icon(Icons.Rounded.ContentCopy, "Скопировать всё", tint = Pal.muted)
                }
                IconButton(onClick = { askClear = true }) { Icon(Icons.Rounded.DeleteOutline, "Очистить", tint = Pal.muted) }
                IconButton(onClick = close) { Icon(Icons.Rounded.Close, "Закрыть") }
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
                    .clip(RoundedCornerShape(14.dp)).background(Pal.amber)
                    .combinedClickableCompat {
                        AppState.message = "Собираю журнал…"
                        scope.launch(Dispatchers.IO) { PultLog.saveFile(ctx.applicationContext) }
                    }
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Rounded.Download, null, tint = Pal.onAmber)
                Column(Modifier.padding(start = 12.dp)) {
                    Text("Скачать журнал одним файлом", color = Pal.onAmber, fontWeight = FontWeight.Bold)
                    Text("телефон + ТВ, ошибки сверху · в «Загрузки» и «Отправить»", color = Pal.onAmber.copy(alpha = 0.75f), fontSize = 12.sp)
                }
            }
            Segmented(
                listOf("phone" to "Телефон", "tv" to "Телевизор"), side,
                Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
            ) { side = it }
            Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                FilterChip(
                    selected = onlyErrors, onClick = { onlyErrors = !onlyErrors },
                    label = { Text("Только ошибки") },
                    colors = FilterChipDefaults.filterChipColors(selectedContainerColor = Pal.redDeep, selectedLabelColor = Pal.red)
                )
                Hint("  новые сверху · хранится в памяти телефона", Modifier.weight(1f))
            }
            if (lines.isEmpty()) {
                Hint(if (onlyErrors) "Ошибок нет 👍" else "Пусто", Modifier.padding(16.dp))
            }
            LazyColumn(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 12.dp, vertical = 6.dp)) {
                items(lines) { line ->
                    val bad = PultLog.isProblem(line)
                    val time = line.substringBefore("  ")
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 2.dp).clip(RoundedCornerShape(8.dp))
                            .background(if (bad) Pal.redDeep else Pal.surface)
                            .combinedClickableCompat {
                                ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("PultTV", line))
                                AppState.message = "Строка скопирована"
                            }
                            .padding(horizontal = 10.dp, vertical = 7.dp)
                    ) {
                        Column {
                            Text(time, fontSize = 10.sp, color = if (bad) Pal.red else Pal.muted, fontFamily = FontFamily.Monospace)
                            Text(
                                line.substringAfter("  ", line), fontSize = 12.sp, lineHeight = 16.sp,
                                color = if (bad) Pal.text else Pal.text.copy(alpha = 0.85f), fontFamily = FontFamily.Monospace
                            )
                        }
                    }
                }
            }
        }
    }
    if (askClear) AlertDialog(
        onDismissRequest = { askClear = false },
        containerColor = Pal.card,
        title = { Text(if (side == "phone") "Очистить журнал телефона?" else "Очистить журнал телевизора?") },
        confirmButton = {
            TextButton(onClick = {
                askClear = false
                scope.launch(Dispatchers.IO) {
                    if (side == "phone") PultLog.clear() else PultLog.tvText(clear = true)
                    reload++
                }
            }) { Text("Очистить", color = Pal.red) }
        },
        dismissButton = { TextButton(onClick = { askClear = false }) { Text("Отмена") } },
    )
}

// ---------------------------------------------------------------- keep the video's app running

/**
 * The video depends on another app (HD AlfaBox, TorrServe, LAMPA) that Android may stop in the
 * background: explain how to let it run, with a button to its settings.
 */
@Composable
fun KeepAliveDialog() {
    val ctx = LocalContext.current
    val pkgs = AppState.keepAlive
    if (pkgs.isEmpty()) return
    val names = pkgs.map { History.appName(ctx, it) }
    fun close() { AppState.keepAlive = emptyList() }
    AlertDialog(
        onDismissRequest = { close() },
        containerColor = Pal.card,
        title = { Text("Чтобы видео не останавливалось") },
        text = {
            Column(Modifier.verticalScrollCompat(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Видео идёт через «${names.joinToString("», «")}». Android выключает его в фоне, " +
                        "и фильм на ТВ встаёт. Разрешите ему работать в фоне:",
                    fontSize = 14.sp
                )
                Hint("1. Нажмите кнопку ниже → «Батарея» → «Без ограничений».")
                Hint("2. Samsung: Настройки → Батарея → Ограничения в фоновом режиме → «Приложения, которые никогда не переходят в спящий режим» → добавьте его.")
                Hint("3. Не смахивайте его из недавних — сворачивайте кнопкой «Домой».")
                pkgs.forEachIndexed { n, p ->
                    ListRow(Icons.Rounded.OpenInNew, "Настройки «${names[n]}»", "Батарея → Без ограничений", onClick = {
                        try {
                            ctx.startActivity(
                                android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:$p"))
                                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        } catch (_: Exception) {
                        }
                    })
                }
                ListRow(Icons.Rounded.OpenInNew, "Спящие приложения (Samsung)", "Батарея → Ограничения в фоне", onClick = {
                    try {
                        ctx.startActivity(
                            android.content.Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    } catch (_: Exception) {
                    }
                })
            }
        },
        confirmButton = { TextButton(onClick = { close() }) { Text("Готово") } },
    )
}

private fun Modifier.verticalScrollCompat(): Modifier = composed { this.verticalScroll(rememberScrollState()) }
