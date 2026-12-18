package com.veyn99mc.geminioverlay

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast

/**
 * Chi lam mot viec: sau khi app duoc goi (armed), tim nut mic trong Gemini
 * va cham mot lan. Khong doc noi dung khac, khong nghe nen, khong chay khi
 * ngoai cua so Gemini/Google.
 */
class MicTapAccessibilityService : AccessibilityService() {
    private val handler = Handler(Looper.getMainLooper())
    private var trying = false

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString() ?: return
        if (pkg != GeminiLauncher.PKG_BARD && pkg != GeminiLauncher.PKG_GOOGLE) return
        if (!isArmed()) return
        if (!trying) {
            trying = true
            tryTap(0)
        }
    }

    private fun isArmed(): Boolean {
        val at = getSharedPreferences("overlay", MODE_PRIVATE).getLong("armed_at", 0L)
        return at > 0 && System.currentTimeMillis() - at < 15_000
    }

    private fun disarm() {
        getSharedPreferences("overlay", MODE_PRIVATE).edit().putLong("armed_at", 0L).apply()
        trying = false
    }

    private fun delayMs(): Long =
        getSharedPreferences("overlay", MODE_PRIVATE).getLong("tap_delay", 350L)

    private fun tryTap(attempt: Int) {
        if (!isArmed()) { trying = false; return }
        val root = rootInActiveWindow
        val node = root?.let { findMicNode(it) }
        if (node != null) {
            val clicked = clickNode(node)
            if (clicked) { disarm(); return }
        }
        if (attempt < 20) {
            handler.postDelayed({ tryTap(attempt + 1) }, if (attempt == 0) delayMs() else 300L)
        } else {
            // Khong tim thay nut mic: cham toa do du phong gan day man hinh (khu vuc mic Gemini)
            val dm = resources.displayMetrics
            gestureTap(dm.widthPixels * 0.5f, dm.heightPixels * 0.93f)
            Toast.makeText(this, "Khong thay nut mic, cham thu vi tri mac dinh", Toast.LENGTH_SHORT).show()
            disarm()
        }
    }

    private fun findMicNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var best: AccessibilityNodeInfo? = null
        while (queue.isNotEmpty()) {
            val n = queue.removeFirst()
            val desc = (n.contentDescription?.toString() ?: "").lowercase()
            val id = (n.viewIdResourceName ?: "").lowercase()
            val text = (n.text?.toString() ?: "").lowercase()
            val hit = desc.contains("mic") || desc.contains("microphone") ||
                desc.contains("voice") || desc.contains("speak") ||
                desc.contains("nghe") || desc.contains("noi") || desc.contains("nói") ||
                id.contains("mic") || id.contains("voice") ||
                text.contains("mic")
            if (hit && n.isVisibleToUser) {
                val r = Rect(); n.getBoundsInScreen(r)
                // Uu tien nut o nua duoi man hinh (thanh nhap lieu Gemini)
                if (r.centerY() > resources.displayMetrics.heightPixels / 2) return n
                if (best == null) best = n
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
        }
        return best
    }

    private fun clickNode(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        while (cur != null) {
            if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            cur = cur.parent
        }
        val r = Rect(); node.getBoundsInScreen(r)
        if (r.width() > 0 && r.height() > 0) {
            gestureTap(r.centerX().toFloat(), r.centerY().toFloat())
            return true
        }
        return false
    }

    private fun gestureTap(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
            .build()
        dispatchGesture(gesture, null, null)
    }

    override fun onInterrupt() {}
}
