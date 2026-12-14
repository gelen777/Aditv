package kg.pult.tv

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : ComponentActivity() {

    /** True only while the screen is visible: background refresh stops when the user leaves the app. */
    private val visible = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ServerService.start(this)
        setContent {
            TvTheme {
                Home(visible.value)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        visible.value = true
        MainActivityState.visible = true
        // If an install is waiting for confirmation, show it now (allowed: we are on screen).
        if (Installer.pendingConfirm != null) Installer.showConfirm(this)
    }

    override fun onPause() {
        visible.value = false
        MainActivityState.visible = false
        super.onPause()
    }

    private fun openSettings(action: String, withPackage: Boolean = false) {
        val i = Intent(action)
        if (withPackage) i.data = Uri.parse("package:$packageName")
        try {
            startActivity(i)
        } catch (e: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            } catch (_: Exception) {
                Toast.makeText(this, "Откройте настройки ТВ вручную", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun open(f: File) {
        when (Storage.kind(f)) {
            Storage.Kind.MEDIA -> PlayerPref.playFile(this, f)
            Storage.Kind.APK -> Thread {
                try {
                    Installer.installFile(this, f)
                } catch (e: Exception) {
                    runOnUiThread { Toast.makeText(this, "Ошибка: ${e.message}", Toast.LENGTH_LONG).show() }
                }
            }.start()
            Storage.Kind.OTHER -> Storage.openWithOtherApp(this, f)
        }
    }

    @Composable
    private fun Home(visible: Boolean) {
        var files by remember { mutableStateOf(emptyList<File>()) }
        var accOn by remember { mutableStateOf(false) }
        var canInstall by remember { mutableStateOf(true) }
        var ip by remember { mutableStateOf<String?>(null) }
        var updateMsg by remember { mutableStateOf("") }
        var pending by remember { mutableStateOf(false) }
        var adbStatus by remember { mutableStateOf(Adb.status) }
        var adbReady by remember { mutableStateOf(Adb.ready) }
        var playerMode by remember { mutableStateOf(PlayerPref.get(this@MainActivity)) }
        val firstFocus = remember { FocusRequester() }

        LaunchedEffect(visible) {
            if (!visible) return@LaunchedEffect
            var n = 0
            while (true) {
                // Disk and network checks run off the UI thread; slow ones only every few seconds.
                val newFiles = withContext(Dispatchers.IO) { Storage.list(this@MainActivity) }
                if (newFiles.map { it.name to it.length() } != files.map { it.name to it.length() }) files = newFiles
                accOn = RemoteAccessibilityService.instance != null
                if (n % 5 == 0) {
                    canInstall = Installer.canInstall(this@MainActivity)
                    ip = withContext(Dispatchers.IO) { TvServer.localIp() }
                }
                if (Installer.lastMessage.isNotBlank()) updateMsg = Installer.lastMessage
                pending = Installer.pendingConfirm != null
                adbStatus = Adb.status
                adbReady = Adb.ready
                n++
                delay(2000)
            }
        }
        LaunchedEffect(Unit) {
            delay(300)
            try { firstFocus.requestFocus() } catch (_: Exception) {}
        }

        Row(
            Modifier
                .fillMaxSize()
                .background(Pal.bg)
                .padding(horizontal = 40.dp, vertical = 28.dp),
            horizontalArrangement = Arrangement.spacedBy(28.dp)
        ) {
            // ---------------- Left: who am I and setup
            Column(Modifier.weight(0.44f).fillMaxHeight().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.size(44.dp).clip(RoundedCornerShape(14.dp)).background(Pal.amber),
                        contentAlignment = Alignment.Center
                    ) { Icon(Icons.Rounded.SettingsRemote, null, Modifier.size(26.dp), tint = Pal.onAmber) }
                    Column(Modifier.padding(start = 14.dp)) {
                        Text("PultTV", color = Pal.text, fontSize = 28.sp, fontWeight = FontWeight.Bold)
                        Text("версия ${BuildConfig.VERSION_NAME}", color = Pal.muted, fontSize = 13.sp)
                    }
                }

                TvPanel {
                    Column(Modifier.padding(18.dp)) {
                        TvLabel("Адрес для телефона")
                        Text(
                            if (ip != null) "$ip" else "нет сети",
                            color = if (ip != null) Pal.amber else Pal.red,
                            fontSize = 30.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 2.dp)
                        )
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 6.dp)) {
                            StatusDot(ip != null)
                            Text(
                                "  ${TvServer.deviceName(this@MainActivity)} · порт ${Proto.PORT}",
                                color = Pal.muted, fontSize = 14.sp, maxLines = 1
                            )
                        }
                        Text(
                            "Телефон и ТВ должны быть в одной Wi-Fi сети.",
                            color = Pal.muted, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                }

                TvLabel("Настройка", Modifier.padding(top = 4.dp))
                TvStep(
                    1, "Управление с телефона",
                    if (accOn) "Включено" else "Спец. возможности → PultTV → Включить",
                    done = accOn, modifier = Modifier.focusRequester(firstFocus)
                ) { openSettings(Settings.ACTION_ACCESSIBILITY_SETTINGS) }
                TvStep(
                    2, "Установка приложений",
                    if (canInstall) "Разрешена" else "Разрешите установку для PultTV",
                    done = canInstall
                ) {
                    if (Build.VERSION.SDK_INT >= 26) {
                        openSettings(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, withPackage = true)
                    } else {
                        // Old Android: one switch "Unknown sources" in Security settings.
                        openSettings(Settings.ACTION_SECURITY_SETTINGS)
                    }
                }
                TvStep(
                    3, "Полный пульт (ADB)",
                    if (adbReady) "Кнопки работают во всех приложениях"
                    else "Включите «Отладка по USB», нажмите здесь и выберите «Всегда разрешать». $adbStatus",
                    done = adbReady
                ) { Adb.connectInBackground(this@MainActivity) }
                if (!adbReady) {
                    TvButton("Настройки разработчика", icon = Icons.Rounded.DeveloperMode) {
                        openSettings(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                    }
                    Text(
                        "Нет такого пункта? Настройки → Об устройстве → 7 раз нажмите «Номер сборки».",
                        color = Pal.muted, fontSize = 12.sp
                    )
                }
            }

            // ---------------- Right: actions and received files
            Column(Modifier.weight(0.56f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TvButton("Обновить", icon = Icons.Rounded.SystemUpdate) {
                        updateMsg = "Проверяю обновления…"
                        Thread {
                            val m = try {
                                val r = Updater.check()
                                if (Updater.isNewer(r)) {
                                    Installer.lastMessage = "Скачиваю версию ${r.name}…"
                                    val f = Updater.download(this@MainActivity, "PultTV-tv.apk") { d, t ->
                                        Installer.lastMessage = if (t > 0) "Скачиваю ${r.name}: ${d * 100 / t}%" else "Скачиваю ${r.name}…"
                                    }
                                    Installer.installFile(this@MainActivity, f)
                                    Installer.lastMessage
                                } else {
                                    "У вас последняя версия"
                                }
                            } catch (e: Exception) {
                                "Ошибка обновления: ${e.message}"
                            }
                            Installer.lastMessage = m
                        }.start()
                    }
                    TvButton("Плеер: ${PlayerPref.label(playerMode)}", icon = Icons.Rounded.PlayCircleOutline) {
                        playerMode = PlayerPref.cycle(this@MainActivity)
                    }
                    if (!ExternalPlayer.isInstalled(this@MainActivity, ExternalPlayer.JUST_PLAYER)) {
                        TvButton("Just Player", icon = Icons.Rounded.Download) {
                            JustPlayerInstaller.installInBackground(this@MainActivity)
                        }
                    }
                }
                if (pending) {
                    TvButton("Подтвердить установку приложения", icon = Icons.Rounded.Warning, highlight = true) {
                        Installer.showConfirm(this@MainActivity)
                    }
                }
                if (updateMsg.isNotBlank()) {
                    Text(updateMsg, color = Pal.amber, fontSize = 15.sp)
                }

                TvLabel("Полученные файлы · ${files.size}", Modifier.padding(top = 8.dp))
                if (files.isEmpty()) {
                    TvPanel {
                        Column(
                            Modifier.fillMaxWidth().padding(vertical = 36.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Icon(Icons.Rounded.FolderOpen, null, Modifier.size(44.dp), tint = Pal.line)
                            Text(
                                "Пока пусто. Отправьте файлы с телефона: вкладка «Файлы».",
                                color = Pal.muted, fontSize = 15.sp, modifier = Modifier.padding(top = 10.dp)
                            )
                        }
                    }
                }
                LazyColumn(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(files, key = { it.name }) { f ->
                        val kind = Storage.kind(f)
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(Pal.panel)
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                when (kind) {
                                    Storage.Kind.MEDIA -> Icons.Rounded.Movie
                                    Storage.Kind.APK -> Icons.Rounded.Android
                                    Storage.Kind.OTHER -> Icons.Rounded.Description
                                },
                                null, Modifier.size(26.dp), tint = Pal.amber
                            )
                            Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                                Text(f.name, color = Pal.text, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(humanSize(f.length()), color = Pal.muted, fontSize = 13.sp)
                            }
                            TvButton(
                                when (kind) {
                                    Storage.Kind.MEDIA -> "Смотреть"
                                    Storage.Kind.APK -> "Установить"
                                    Storage.Kind.OTHER -> "Открыть"
                                }
                            ) { open(f) }
                            TvRowSpacer()
                            TvButton("Удалить", icon = Icons.Rounded.DeleteOutline) {
                                f.delete()
                                files = Storage.list(this@MainActivity)
                            }
                        }
                    }
                }
            }
        }
    }
}

fun humanSize(b: Long): String = when {
    b >= 1L shl 30 -> String.format("%.1f ГБ", b / (1L shl 30).toDouble())
    b >= 1L shl 20 -> String.format("%.1f МБ", b / (1L shl 20).toDouble())
    b >= 1L shl 10 -> String.format("%.0f КБ", b / (1L shl 10).toDouble())
    else -> "$b Б"
}
