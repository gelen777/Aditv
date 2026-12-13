package kg.pult.tv

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.media.AudioManager
import android.net.Uri
import android.os.SystemClock
import android.view.KeyEvent
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/**
 * Opens windows on the TV. Android blocks background apps from opening windows,
 * so we start them from the accessibility service when it is on (that is allowed).
 */
object Ui {
    fun start(c: Context, intent: Intent) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val acc = RemoteAccessibilityService.instance
        (acc ?: c).startActivity(intent)
    }
}

/** Apps installed on the TV: list, icons, launch, uninstall. */
object TvApps {

    fun list(c: Context): JSONArray {
        val pm = c.packageManager
        val seen = LinkedHashMap<String, ApplicationInfo>()
        for (cat in listOf(Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER)) {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(cat), 0).forEach {
                val ai = it.activityInfo.applicationInfo
                if (ai.packageName != c.packageName && !seen.containsKey(ai.packageName)) seen[ai.packageName] = ai
            }
        }
        val arr = JSONArray()
        seen.values
            .map { it to it.loadLabel(pm).toString() }
            .sortedBy { it.second.lowercase() }
            .forEach { (ai, label) ->
                val system = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                    (ai.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
                arr.put(JSONObject().put("pkg", ai.packageName).put("label", label).put("system", system))
            }
        return arr
    }

    fun iconPng(c: Context, pkg: String): ByteArray {
        val d = c.packageManager.getApplicationIcon(pkg)
        val size = 128
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        d.setBounds(0, 0, size, size)
        d.draw(canvas)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        bmp.recycle()
        return out.toByteArray()
    }

    fun launch(c: Context, pkg: String) {
        val pm = c.packageManager
        val i = pm.getLeanbackLaunchIntentForPackage(pkg) ?: pm.getLaunchIntentForPackage(pkg)
            ?: throw IllegalStateException("Это приложение нельзя запустить")
        Ui.start(c, i)
    }

    fun uninstall(c: Context, pkg: String) {
        Ui.start(c, Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg")))
    }

    /** Opens a web link on the TV: YouTube links go to the YouTube app, others to a browser. */
    fun openLink(c: Context, url: String) {
        try {
            Ui.start(c, Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: ActivityNotFoundException) {
            throw IllegalStateException("На ТВ нет приложения, которое умеет открыть эту ссылку")
        }
    }

    /** Media buttons (play/pause, next…) for any app playing on the TV: YouTube, Netflix, etc. */
    fun mediaKey(c: Context, code: Int) {
        val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val t = SystemClock.uptimeMillis()
        am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0))
        am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0))
    }
}
