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
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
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
            MaterialTheme(colorScheme = darkColorScheme()) {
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

        Column(
            Modifier
                .fillMaxSize()
                .background(Color(0xFF0F172A))
                .padding(horizontal = 48.dp, vertical = 32.dp)
        ) {
            Text("PultTV", color = Color.White, fontSize = 34.sp, fontWeight = FontWeight.Bold)
            Text(
                "Имя ТВ: ${TvServer.deviceName(this@MainActivity)}    Адрес: ${ip ?: "нет сети"}:${Proto.PORT}",
                color = Color(0xFFCBD5E1), fontSize = 18.sp
            )
            Text(
                "Телефон и ТВ должны быть в одной Wi-Fi сети.",
                color = Color(0xFF94A3B8), fontSize = 16.sp
            )
            Spacer(Modifier.padding(8.dp))

            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                TvButton(
                    if (accOn) "✓ Управление с телефона включено" else "① Включить управление с телефона",
                    Modifier.focusRequester(firstFocus),
                    highlight = !accOn
                ) { openSettings(Settings.ACTION_ACCESSIBILITY_SETTINGS) }

                TvButton("⟳ Обновить (версия ${BuildConfig.VERSION_NAME})") {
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

                TvButton(
                    if (canInstall) "✓ Установка приложений разрешена" else "② Разрешить установку приложений",
                    highlight = !canInstall
                ) {
                    if (Build.VERSION.SDK_INT >= 26) {
                        openSettings(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, withPackage = true)
                    } else {
                        // Old Android: one switch "Unknown sources" in Security settings.
                        openSettings(Settings.ACTION_SECURITY_SETTINGS)
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.padding(top = 8.dp)) {
                TvButton("Плеер для видео: ${PlayerPref.label(playerMode)}") {
                    playerMode = PlayerPref.cycle(this@MainActivity)
                }
                if (!ExternalPlayer.isInstalled(this@MainActivity, ExternalPlayer.JUST_PLAYER)) {
                    TvButton("⬇ Установить Just Player") {
                        JustPlayerInstaller.installInBackground(this@MainActivity)
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.padding(top = 8.dp)) {
                TvButton(
                    if (adbReady) "✓ Полный пульт включён" else "③ Включить полный пульт (ADB)",
                    highlight = !adbReady
                ) { Adb.connectInBackground(this@MainActivity) }
                if (!adbReady) {
                    TvButton("Настройки разработчика") {
                        openSettings(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                    }
                }
            }
            if (!adbReady) {
                Text(
                    "Полный пульт: кнопки с телефона работают во всех приложениях, как родной пульт, а приложения ставятся без окон. " +
                        "Включите: Настройки → Об устройстве → 7 раз нажмите «Номер сборки» → Для разработчиков → «Отладка по USB» " +
                        "и «Отладка по сети/ADB» (если есть). Затем нажмите ③ и в окне выберите «Всегда разрешать» → OK.  Статус: $adbStatus",
                    color = Color(0xFF94A3B8), fontSize = 14.sp
                )
            }
            if (pending) {
                TvButton("⚠ Подтвердить установку приложения", Modifier.padding(top = 8.dp), highlight = true) {
                    Installer.showConfirm(this@MainActivity)
                }
            }
            if (updateMsg.isNotBlank()) {
                Text(updateMsg, color = Color(0xFF93C5FD), fontSize = 15.sp, modifier = Modifier.padding(top = 8.dp))
            }
            if (!accOn) {
                Text(
                    "Настройки → Спец. возможности → PultTV → Включить. Без этого стрелки, OK, Назад и Домой с телефона работать не будут.",
                    color = Color(0xFFFBBF24), fontSize = 15.sp, modifier = Modifier.padding(top = 8.dp)
                )
            }

            Spacer(Modifier.padding(10.dp))
            Text("Полученные файлы (${files.size})", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
            if (files.isEmpty()) {
                Text("Пока пусто. Отправьте файлы с телефона.", color = Color(0xFF94A3B8), fontSize = 16.sp)
            }
            LazyColumn(Modifier.fillMaxWidth()) {
                items(files, key = { it.name }) { f ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val label = when (Storage.kind(f)) {
                            Storage.Kind.MEDIA -> "▶ Смотреть"
                            Storage.Kind.APK -> "⬇ Установить"
                            Storage.Kind.OTHER -> "Открыть"
                        }
                        TvButton(label) { open(f) }
                        Spacer(Modifier.width(12.dp))
                        TvButton("Удалить") {
                            f.delete()
                            files = Storage.list(this@MainActivity)
                        }
                        Spacer(Modifier.width(16.dp))
                        Text(
                            "${f.name}  ·  ${humanSize(f.length())}",
                            color = Color.White, fontSize = 17.sp, maxLines = 1
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun TvButton(
        text: String,
        modifier: Modifier = Modifier,
        highlight: Boolean = false,
        onClick: () -> Unit
    ) {
        var focused by remember { mutableStateOf(false) }
        Button(
            onClick = onClick,
            modifier = modifier
                .onFocusChanged { focused = it.isFocused }
                .border(
                    width = if (focused) 3.dp else 0.dp,
                    color = if (focused) Color.White else Color.Transparent,
                    shape = RoundedCornerShape(24.dp)
                ),
            colors = ButtonDefaults.buttonColors(
                containerColor = when {
                    focused -> Color(0xFF2563EB)
                    highlight -> Color(0xFFB45309)
                    else -> Color(0xFF334155)
                },
                contentColor = Color.White
            )
        ) { Text(text, fontSize = 16.sp) }
    }
}

fun humanSize(b: Long): String = when {
    b >= 1L shl 30 -> String.format("%.1f ГБ", b / (1L shl 30).toDouble())
    b >= 1L shl 20 -> String.format("%.1f МБ", b / (1L shl 20).toDouble())
    b >= 1L shl 10 -> String.format("%.0f КБ", b / (1L shl 10).toDouble())
    else -> "$b Б"
}
