package kg.pult.tv

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.View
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
        // We never need events: switch them off entirely so Android sends us nothing.
        try {
            serviceInfo = serviceInfo?.apply { eventTypes = 0 }
        } catch (_: Exception) {
        }
        TvServer.ensureStarted(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    fun key(k: String): Boolean = when (k) {
        "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
        "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
        "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
        "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
        "settings" -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
        "up" -> move(View.FOCUS_UP)
        "down" -> move(View.FOCUS_DOWN)
        "left" -> move(View.FOCUS_LEFT)
        "right" -> move(View.FOCUS_RIGHT)
        "ok" -> click()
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
        return n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun bounds(n: AccessibilityNodeInfo): Rect = Rect().also { n.getBoundsInScreen(it) }

    private fun collect(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 30 || out.size > 300) return
            if (n.isFocusable && n.isVisibleToUser && n.isEnabled && !bounds(n).isEmpty) out.add(n)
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
