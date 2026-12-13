package kg.pult.tv

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * "Hands" of the remote: Android does not let normal apps press remote buttons,
 * but an accessibility service can go Back/Home, move focus and click.
 * The user turns it on once in Settings → Accessibility → PultTV.
 */
class RemoteAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: RemoteAccessibilityService? = null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        TvServer.ensureStarted(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        removeCursor()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        removeCursor()
        super.onDestroy()
    }

    // ------------------------------------------------------------ mouse (touchpad on the phone)

    private val main = Handler(Looper.getMainLooper())
    private var cursor: View? = null
    private var cursorLp: WindowManager.LayoutParams? = null
    private var cx = -1f
    private var cy = -1f
    private val hideCursor = Runnable { cursor?.visibility = View.GONE }

    private fun screen(): Point {
        val p = Point()
        @Suppress("DEPRECATION")
        (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealSize(p)
        return p
    }

    private fun ensureCursor() {
        if (cursor != null) return
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val size = (36 * resources.displayMetrics.density).toInt()
        val lp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }
        val s = screen()
        if (cx < 0) { cx = s.x / 2f; cy = s.y / 2f }
        lp.x = cx.toInt(); lp.y = cy.toInt()
        val v = CursorView(this)
        wm.addView(v, lp)
        cursor = v
        cursorLp = lp
    }

    private fun removeCursor() {
        val v = cursor ?: return
        try { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(v) } catch (_: Exception) {}
        cursor = null
    }

    fun mouseMove(dx: Float, dy: Float) {
        main.post {
            try {
                ensureCursor()
                val s = screen()
                cx = (cx + dx).coerceIn(0f, s.x - 1f)
                cy = (cy + dy).coerceIn(0f, s.y - 1f)
                val v = cursor ?: return@post
                val lp = cursorLp ?: return@post
                v.visibility = View.VISIBLE
                lp.x = cx.toInt(); lp.y = cy.toInt()
                (getSystemService(WINDOW_SERVICE) as WindowManager).updateViewLayout(v, lp)
                main.removeCallbacks(hideCursor)
                main.postDelayed(hideCursor, 10_000)
            } catch (_: Exception) {
            }
        }
    }

    fun cursorPos(): Pair<Int, Int>? = if (cx < 0) null else cx.toInt() to cy.toInt()

    /** Tap (or long press) at the cursor. */
    fun mouseClick(long: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < 24 || cx < 0) return false
        val path = Path().apply { moveTo(cx, cy) }
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, if (long) 800 else 60))
            .build()
        main.removeCallbacks(hideCursor)
        main.postDelayed(hideCursor, 10_000)
        return dispatchGesture(g, null, null)
    }

    /** Scroll the page under the cursor (positive = down). */
    fun mouseScroll(dy: Float): Boolean {
        val s = screen()
        if (Adb.ready) {
            val x = (if (cx < 0) s.x / 2f else cx).toInt()
            val y0 = (if (cy < 0) s.y / 2f else cy).toInt()
            val y1 = (y0 - dy).toInt().coerceIn(1, s.y - 2)
            return Adb.swipe(x, y0, x, y1)
        }
        if (Build.VERSION.SDK_INT < 24) return false
        val x = if (cx < 0) s.x / 2f else cx
        val y0 = if (cy < 0) s.y / 2f else cy
        val y1 = (y0 - dy).coerceIn(1f, s.y - 2f)
        val path = Path().apply { moveTo(x, y0); lineTo(x, y1) }
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 250))
            .build()
        return dispatchGesture(g, null, null)
    }

    private class CursorView(c: android.content.Context) : View(c) {
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.FILL }
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 3f
        }
        private val arrow = Path()

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            arrow.reset()
            arrow.moveTo(2f, 2f)
            arrow.lineTo(2f, h * 0.85f)
            arrow.lineTo(w * 0.3f, h * 0.62f)
            arrow.lineTo(w * 0.52f, h * 0.98f)
            arrow.lineTo(w * 0.66f, h * 0.9f)
            arrow.lineTo(w * 0.45f, h * 0.55f)
            arrow.lineTo(w * 0.8f, h * 0.55f)
            arrow.close()
            canvas.drawPath(arrow, fill)
            canvas.drawPath(arrow, stroke)
        }
    }

    fun key(k: String): Boolean = when (k) {
        "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
        "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
        "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
        "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
        "settings" -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
        "power" -> performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)
        "sleep" -> if (Build.VERSION.SDK_INT >= 28) performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
            else performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)
        "up" -> move(View.FOCUS_UP)
        "down" -> move(View.FOCUS_DOWN)
        "left" -> move(View.FOCUS_LEFT)
        "right" -> move(View.FOCUS_RIGHT)
        "ok" -> click() || (cx >= 0 && mouseClick(false))
        "enter" -> imeEnter()
        else -> false
    }

    fun setText(t: String): Boolean {
        val n = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        if (!n.isEditable) return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, t)
        }
        return n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun imeEnter(): Boolean {
        val n = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        return if (Build.VERSION.SDK_INT >= 30) {
            n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        } else {
            click()
        }
    }

    private fun root(): AccessibilityNodeInfo? = rootInActiveWindow

    private fun focused(): AccessibilityNodeInfo? =
        findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
            ?: scanFocused()

    /** Last resort: walk the screen tree and look for the item that has focus. */
    private fun scanFocused(): AccessibilityNodeInfo? {
        val r = root() ?: return null
        var found: AccessibilityNodeInfo? = null
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || found != null || depth > 30) return
            if ((n.isFocused || n.isAccessibilityFocused) && n.isVisibleToUser) { found = n; return }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(r, 0)
        return found
    }

    private fun move(dir: Int): Boolean {
        val cur = focused()
        if (cur == null) {
            val first = root()?.let { r ->
                collect(r).minWithOrNull(
                    compareBy<AccessibilityNodeInfo>({ bounds(it).top }, { bounds(it).left })
                )
            } ?: return false
            return first.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        }
        // 1) Ask Android for the next view in that direction.
        val next = try { cur.focusSearch(dir) } catch (e: Exception) { null }
        if (next != null && next != cur && next.performAction(AccessibilityNodeInfo.ACTION_FOCUS)) return true
        // 2) Pick the nearest focusable item on screen in that direction.
        val geo = nearest(cur, dir)
        if (geo != null && geo.performAction(AccessibilityNodeInfo.ACTION_FOCUS)) return true
        // 3) Scroll a list if we are at its edge.
        var p: AccessibilityNodeInfo? = cur
        var depth = 0
        while (p != null && depth < 30) {
            if (p.isScrollable) {
                val action = if (dir == View.FOCUS_DOWN || dir == View.FOCUS_RIGHT)
                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                if (p.performAction(action)) return true
            }
            p = p.parent
            depth++
        }
        return false
    }

    private fun click(): Boolean {
        val n = focused() ?: return false
        var p: AccessibilityNodeInfo? = n
        var depth = 0
        while (p != null && depth < 10) {
            if (p.isClickable && p.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            p = p.parent
            depth++
        }
        if (n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        // The item does not accept a click: tap the middle of it.
        if (Build.VERSION.SDK_INT >= 24) {
            val b = bounds(n)
            if (!b.isEmpty) {
                val path = Path().apply { moveTo(b.centerX().toFloat(), b.centerY().toFloat()) }
                val g = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0, 60)).build()
                return dispatchGesture(g, null, null)
            }
        }
        return false
    }

    private fun bounds(n: AccessibilityNodeInfo): Rect = Rect().also { n.getBoundsInScreen(it) }

    private fun collect(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 30 || out.size > 300) return
            if ((n.isFocusable || n.isClickable) && n.isVisibleToUser && n.isEnabled && !bounds(n).isEmpty) out.add(n)
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)
        return out
    }

    private fun nearest(cur: AccessibilityNodeInfo, dir: Int): AccessibilityNodeInfo? {
        val r = root() ?: return null
        val from = bounds(cur)
        var best: AccessibilityNodeInfo? = null
        var bestScore = Long.MAX_VALUE
        for (n in collect(r)) {
            if (n == cur) continue
            val b = bounds(n)
            val dx = (b.centerX() - from.centerX()).toLong()
            val dy = (b.centerY() - from.centerY()).toLong()
            val (primary, perp) = when (dir) {
                View.FOCUS_UP -> -dy to dx
                View.FOCUS_DOWN -> dy to dx
                View.FOCUS_LEFT -> -dx to dy
                else -> dx to dy
            }
            if (primary <= 4) continue
            val score = primary * primary + 9 * perp * perp
            if (score < bestScore) {
                bestScore = score
                best = n
            }
        }
        return best
    }
}
