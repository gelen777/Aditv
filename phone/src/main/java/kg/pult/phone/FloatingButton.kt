package kg.pult.phone

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs

/**
 * Floating "📺" button over all apps. In any app (Etnomedia, Sakura, AnimeOn…) start a film
 * and tap it: the phone screen with sound goes to the TV. Tap again (⏹) to stop. Drag to move.
 */
class FloatingButtonService : Service() {

    companion object {
        @Volatile var running = false

        fun canShow(c: Context) = Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(c)

        fun start(c: Context) {
            val i = Intent(c, FloatingButtonService::class.java)
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i) else c.startService(i)
        }

        fun stop(c: Context) {
            c.stopService(Intent(c, FloatingButtonService::class.java))
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var view: TextView? = null
    private var lp: WindowManager.LayoutParams? = null

    private val refresh = object : Runnable {
        override fun run() {
            updateLook()
            main.postDelayed(this, 1000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startAsForeground()
        if (intent?.action == "hide") {
            stopSelf()
            return START_NOT_STICKY
        }
        if (view == null) addButton()
        running = true
        return START_STICKY
    }

    private fun startAsForeground() {
        val channel = "bubble"
        val b = if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(channel, "Кнопка «На ТВ»", NotificationManager.IMPORTANCE_MIN)
            )
            Notification.Builder(this, channel)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val stop = PendingIntent.getService(
            this, 5, Intent(this, FloatingButtonService::class.java).setAction("hide"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = b.setContentTitle("Кнопка 📺 «На ТВ» включена")
            .setContentText("Нажмите, чтобы убрать кнопку")
            .setSmallIcon(R.drawable.ic_stat)
            .setContentIntent(stop)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(4, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(4, n)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun addButton() {
        if (!canShow(this)) { stopSelf(); return }
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val dp = resources.displayMetrics.density
        val size = (58 * dp).toInt()
        val v = TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 24f
            elevation = 8 * dp
        }
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else legacyType()
        val params = WindowManager.LayoutParams(
            size, size, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = resources.displayMetrics.widthPixels - size - (8 * dp).toInt()
            y = resources.displayMetrics.heightPixels / 3
        }
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        v.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = params.x; startY = params.y; moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (abs(dx) > 12 || abs(dy) > 12) moved = true
                    if (moved) {
                        params.x = startX + dx.toInt()
                        params.y = startY + dy.toInt()
                        try { wm.updateViewLayout(v, params) } catch (_: Exception) {}
                    }
                }
                MotionEvent.ACTION_UP -> if (!moved) onTap()
            }
            true
        }
        wm.addView(v, params)
        view = v
        lp = params
        updateLook()
        main.post(refresh)
    }

    @Suppress("DEPRECATION")
    private fun legacyType() = WindowManager.LayoutParams.TYPE_PHONE

    private fun updateLook() {
        val v = view ?: return
        val on = MirrorService.running
        v.text = if (on) "⏹" else "📺"
        v.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (on) Color.parseColor("#DC2626") else Color.parseColor("#7C3AED"))
            setStroke((2 * resources.displayMetrics.density).toInt(), Color.WHITE)
        }
    }

    private fun onTap() {
        if (MirrorService.running) {
            MirrorService.stop(this)
            Toast.makeText(this, "Показ на ТВ остановлен", Toast.LENGTH_SHORT).show()
            return
        }
        if (AppState.tv == null) AppState.tv = AppState.load(this)
        if (AppState.tv == null) {
            Toast.makeText(this, "Сначала подключите ТВ в PultTV", Toast.LENGTH_LONG).show()
            return
        }
        // Android asks permission for every screen capture — a small transparent window does it.
        startActivity(Intent(this, MirrorStartActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    override fun onDestroy() {
        running = false
        main.removeCallbacks(refresh)
        view?.let { try { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(it) } catch (_: Exception) {} }
        view = null
        super.onDestroy()
    }
}

/** Invisible screen: asks Android for screen capture (and sound) and starts showing on the TV. */
class MirrorStartActivity : Activity() {

    companion object {
        /** Show [pkg] on the TV: start screen sharing, then open that app. */
        fun watchApp(c: Context, pkg: String?) {
            val i = Intent(c, MirrorStartActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (pkg != null) i.putExtra("launch", pkg)
            c.startActivity(i)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 29 &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
        } else {
            askCapture()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        @Suppress("DEPRECATION")
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        askCapture()
    }

    private fun askCapture() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), 2)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        val tv = AppState.tv ?: AppState.load(this)
        if (resultCode == RESULT_OK && data != null && tv != null) {
            try {
                MirrorService.start(this, resultCode, data, tv)
                Toast.makeText(this, "📺 Показываю на ТВ", Toast.LENGTH_SHORT).show()
                // Opened from "watch an app on the TV": start that app now and keep the ⏹ button handy.
                intent.getStringExtra("launch")?.let { pkg ->
                    if (FloatingButtonService.canShow(this) && !FloatingButtonService.running) FloatingButtonService.start(this)
                    packageManager.getLaunchIntentForPackage(pkg)?.let {
                        startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                }
            } catch (e: Exception) {
                Toast.makeText(this, "Не удалось начать: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
        finish()
    }
}
