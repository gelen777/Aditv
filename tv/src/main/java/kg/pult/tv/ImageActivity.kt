package kg.pult.tv

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.media.ExifInterface
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL

/** Shows photos from the phone on the TV. Left / right switch photos. */
class ImageActivity : Activity() {

    companion object {
        @Volatile
        var active: ImageActivity? = null

        fun start(c: Context, urls: List<String>) {
            Ui.start(
                c, Intent(c, ImageActivity::class.java)
                    .putStringArrayListExtra("urls", ArrayList(urls))
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
        }
    }

    private lateinit var image: ImageView
    private lateinit var label: TextView
    private var urls: List<String> = emptyList()
    private var index = 0
    @Volatile private var loadId = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val frame = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        image = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        frame.addView(image, FrameLayout.LayoutParams(-1, -1))
        label = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 18f
            setShadowLayer(4f, 0f, 0f, Color.BLACK)
            setPadding(24, 16, 24, 16)
        }
        frame.addView(label, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END))
        setContentView(frame)
        take(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        take(intent)
    }

    override fun onResume() {
        super.onResume()
        active = this
    }

    override fun onPause() {
        if (active === this) active = null
        super.onPause()
    }

    private fun take(i: Intent?) {
        urls = i?.getStringArrayListExtra("urls") ?: emptyList()
        index = 0
        show()
    }

    fun next() = runOnUiThread { if (urls.isNotEmpty()) { index = (index + 1) % urls.size; show() } }
    fun prev() = runOnUiThread { if (urls.isNotEmpty()) { index = (index - 1 + urls.size) % urls.size; show() } }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_NEXT -> { next(); true }
        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { prev(); true }
        else -> super.onKeyDown(keyCode, event)
    }

    private fun show() {
        val url = urls.getOrNull(index) ?: return
        val id = ++loadId
        label.text = if (urls.size > 1) "${index + 1} / ${urls.size}   ◀ ▶" else "Загружаю…"
        val maxW = resources.displayMetrics.widthPixels
        val maxH = resources.displayMetrics.heightPixels
        Thread {
            val bmp = try { load(url, maxW, maxH) } catch (e: Exception) { null }
            runOnUiThread {
                if (id != loadId || isDestroyed) return@runOnUiThread
                if (bmp != null) {
                    image.setImageBitmap(bmp)
                    label.text = if (urls.size > 1) "${index + 1} / ${urls.size}   ◀ ▶" else ""
                } else {
                    label.text = "Не удалось открыть фото"
                }
            }
        }.start()
    }

    /** Downloads the photo, scales it down to the TV size and turns it upright (camera rotation). */
    private fun load(url: String, maxW: Int, maxH: Int): Bitmap? {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 5000
        c.readTimeout = 30_000
        val bytes = try { c.inputStream.use { it.readBytes() } } finally { c.disconnect() }

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxW || bounds.outHeight / (sample * 2) >= maxH) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null

        val degrees = if (Build.VERSION.SDK_INT >= 24) {
            try {
                when (ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            } catch (e: Exception) { 0f }
        } else 0f
        if (degrees == 0f) return bmp
        val m = Matrix().apply { postRotate(degrees) }
        val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        if (rotated !== bmp) bmp.recycle()
        return rotated
    }
}
