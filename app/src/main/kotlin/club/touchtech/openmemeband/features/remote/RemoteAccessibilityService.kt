package club.touchtech.openmemeband.features.remote

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.PointF
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

enum class GesturePath {
    TRUE_DRAG,
    LEGACY_SWITCH_OFF,
    LEGACY_SDK_LOW,
    LEGACY_EXCEPTION,
    LEGACY_AFTER_CANCEL,
    CLICK, SWIPE
}

data class GestureResult(val ok: Boolean, val path: GesturePath, val traceTag: String) {
    val degraded: Boolean get() = path.name.startsWith("LEGACY_")
}

fun interface GestureResultListener { fun onGestureResult(result: GestureResult) }

private data class DisplaySnapshot(val w: Int, val h: Int, val rotation: Int)

class RemoteAccessibilityService : AccessibilityService() {

    enum class SwipeDirection { UP, DOWN, LEFT, RIGHT }

    companion object {
        private const val TAG = "RemoteA11yService"
        private const val DRAG_DURATION_MS = 600L
        private const val HOLD_MS = 600L
        private const val DRAG_MS = 400L

        @Volatile
        var instance: RemoteAccessibilityService? = null
            private set

        fun isRunning(): Boolean = instance != null
    }

    private val main = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        try {
            if (BandRemotePrefs(applicationContext).mouseMode) {
                CursorPointer.show(this)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to restore cursor", e)
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        CursorPointer.hide()
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        CursorPointer.hide()
        instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    /**
     * Captures visible text from the active phone window in reading order (used by Band AI's
     * "Read Screen" preset). Depth- and node-bounded so it stays fast and safe.
     */
    fun captureScreenText(maxChars: Int = 1600): String? = runCatching {
        val root = rootInActiveWindow ?: return null
        val out = StringBuilder()
        val seen = LinkedHashSet<String>()
        var visited = 0

        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 24 || visited >= 240 || out.length >= maxChars) return
            visited++
            val label = node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                ?: node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            if (label != null && seen.add(label)) {
                if (out.isNotEmpty()) out.append('\n')
                out.append(label)
            }
            val count = node.childCount
            for (i in 0 until count) {
                if (visited >= 240 || out.length >= maxChars) break
                walk(node.getChild(i), depth + 1)
            }
        }

        walk(root, 0)
        out.toString().take(maxChars).ifBlank { null }
    }.getOrNull()

    private fun dispatchOnMain(
        gesture: GestureDescription,
        gcb: AccessibilityService.GestureResultCallback
    ) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            dispatchGesture(gesture, gcb, null)
        } else {
            main.post { dispatchGesture(gesture, gcb, null) }
        }
    }

    fun performSwipe(direction: SwipeDirection, durationMs: Long = 240L, cb: GestureResultListener) {
        val dm = resources.displayMetrics
        val w = dm.widthPixels.toFloat()
        val h = dm.heightPixels.toFloat()
        val mx = w * 0.15f
        val my = h * 0.15f

        val p: FloatArray = when (direction) {
            SwipeDirection.UP -> floatArrayOf(w * 0.5f, h - my, w * 0.5f, my)
            SwipeDirection.DOWN -> floatArrayOf(w * 0.5f, my, w * 0.5f, h - my)
            SwipeDirection.LEFT -> floatArrayOf(w - mx, h * 0.5f, mx, h * 0.5f)
            SwipeDirection.RIGHT -> floatArrayOf(mx, h * 0.5f, w - mx, h * 0.5f)
        }
        dispatchSwipe(p[0], p[1], p[2], p[3], durationMs, cb)
    }

    fun dispatchSwipe(
        startX: Float, startY: Float, endX: Float, endY: Float,
        durationMs: Long = 240L, cb: GestureResultListener
    ) {
        val path = Path().apply { moveTo(startX, startY); lineTo(endX, endY) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val gcb = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) {
                cb.onGestureResult(GestureResult(true, GesturePath.SWIPE, "swipe completed ${durationMs}ms"))
            }
            override fun onCancelled(g: GestureDescription?) {
                cb.onGestureResult(GestureResult(false, GesturePath.SWIPE, "gesture CANCELLED ${durationMs}ms"))
            }
        }
        try {
            dispatchOnMain(gesture, gcb)
        } catch (e: Throwable) {
            cb.onGestureResult(GestureResult(false, GesturePath.SWIPE, "gesture EXCEPTION ${e.message}"))
        }
    }

    fun performClick(x: Float, y: Float, cb: GestureResultListener) {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val gcb = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) {
                cb.onGestureResult(GestureResult(true, GesturePath.CLICK, "click completed"))
            }
            override fun onCancelled(g: GestureDescription?) {
                cb.onGestureResult(GestureResult(false, GesturePath.CLICK, "gesture CANCELLED click"))
            }
        }
        try {
            dispatchOnMain(gesture, gcb)
        } catch (e: Throwable) {
            cb.onGestureResult(GestureResult(false, GesturePath.CLICK, "click EXCEPTION ${e.message}"))
        }
    }

    private fun currentDisplaySize(): Pair<Int, Int> {
        val dm = DisplayMetrics()
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        val display: Display? = wm?.defaultDisplay
        if (display != null) {
            @Suppress("DEPRECATION")
            display.getRealMetrics(dm)
        } else {
            dm.setTo(resources.displayMetrics)
        }
        return dm.widthPixels to dm.heightPixels
    }

    private fun displaySnapshot(): DisplaySnapshot {
        val dm = DisplayMetrics()
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        val d = wm?.defaultDisplay
        if (d != null) {
            @Suppress("DEPRECATION")
            d.getRealMetrics(dm)
        } else {
            dm.setTo(resources.displayMetrics)
        }
        @Suppress("DEPRECATION")
        val rot = d?.rotation ?: Surface.ROTATION_0
        return DisplaySnapshot(dm.widthPixels, dm.heightPixels, rot)
    }

    private fun mapToPixel(nx: Float, ny: Float, w: Int, h: Int, rotation: Int): PointF {
        val cx = nx.coerceIn(0f, 1f)
        val cy = ny.coerceIn(0f, 1f)
        val wf = w.toFloat()
        val hf = h.toFloat()
        val p = when (rotation) {
            Surface.ROTATION_90 -> PointF((1f - cy) * wf, cx * hf)
            Surface.ROTATION_180 -> PointF((1f - cx) * wf, (1f - cy) * hf)
            Surface.ROTATION_270 -> PointF(cy * wf, (1f - cx) * hf)
            else -> PointF(cx * wf, cy * hf)
        }
        p.x = p.x.coerceIn(0f, wf - 1f)
        p.y = p.y.coerceIn(0f, hf - 1f)
        return p
    }

    fun performClickNormalized(nx: Float, ny: Float, cb: GestureResultListener) {
        val s = displaySnapshot()
        val p = mapToPixel(nx, ny, s.w, s.h, s.rotation)
        syncCursorTo(p.x, p.y)
        performClick(p.x, p.y, cb)
    }

    fun performDragNormalized(x1: Float, y1: Float, x2: Float, y2: Float, cb: GestureResultListener) {
        val s = displaySnapshot()
        val a = mapToPixel(x1, y1, s.w, s.h, s.rotation)
        val b = mapToPixel(x2, y2, s.w, s.h, s.rotation)
        syncCursorTo(b.x, b.y)
        val mode = BandRemotePrefs(applicationContext).dragMode
        if (mode == BandRemotePrefs.DRAG_MODE_TRUE_DRAG && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            dispatchDragTwoStage(a.x, a.y, b.x, b.y, s.w, HOLD_MS, DRAG_MS, cb)
        } else {
            val p = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) GesturePath.LEGACY_SDK_LOW else GesturePath.LEGACY_SWITCH_OFF
            legacy(a.x, a.y, b.x, b.y, p, cb)
        }
    }

    @SuppressLint("NewApi")
    private fun dispatchDragTwoStage(
        sx: Float, sy: Float, ex: Float, ey: Float, screenW: Int,
        holdMs: Long = HOLD_MS, dragMs: Long = DRAG_MS, cb: GestureResultListener
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            legacy(sx, sy, ex, ey, GesturePath.LEGACY_SDK_LOW, cb)
            return
        }
        try {
            val holdEndX = if (sx + 1f < screenW) sx + 1f else (sx - 1f).coerceAtLeast(0f)
            val hold = Path().apply { moveTo(sx, sy); lineTo(holdEndX, sy) }
            val drag = Path().apply { moveTo(holdEndX, sy); lineTo(ex, ey) }
            val s1 = GestureDescription.StrokeDescription(hold, 0L, holdMs, true)
            val s2 = s1.continueStroke(drag, 0L, dragMs, false)
            val g1 = GestureDescription.Builder().addStroke(s1).build()
            val g2 = GestureDescription.Builder().addStroke(s2).build()
            val gcb2 = object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) {
                    cb.onGestureResult(GestureResult(true, GesturePath.TRUE_DRAG, "trueDrag completed"))
                }
                override fun onCancelled(g: GestureDescription?) {
                    legacy(sx, sy, ex, ey, GesturePath.LEGACY_AFTER_CANCEL, cb)
                }
            }
            val gcb1 = object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) {
                    try {
                        dispatchOnMain(g2, gcb2)
                    } catch (_: Throwable) {
                        legacy(sx, sy, ex, ey, GesturePath.LEGACY_EXCEPTION, cb)
                    }
                }
                override fun onCancelled(g: GestureDescription?) {
                    legacy(sx, sy, ex, ey, GesturePath.LEGACY_AFTER_CANCEL, cb)
                }
            }
            dispatchOnMain(g1, gcb1)
        } catch (_: Throwable) {
            legacy(sx, sy, ex, ey, GesturePath.LEGACY_EXCEPTION, cb)
        }
    }

    private fun legacy(sx: Float, sy: Float, ex: Float, ey: Float, path: GesturePath, cb: GestureResultListener) {
        dispatchSwipe(sx, sy, ex, ey, DRAG_DURATION_MS, GestureResultListener { r ->
            cb.onGestureResult(r.copy(path = path))
        })
    }

    fun setMouseMode(on: Boolean): Boolean = if (on) CursorPointer.show(this) else { CursorPointer.hide(); true }

    fun isMouseModeActive(): Boolean = CursorPointer.isShowing()

    fun moveCursor(bandDx: Float, bandDy: Float): Boolean {
        if (!CursorPointer.isShowing() && !CursorPointer.show(this)) return false
        val gain = cursorGain()
        return CursorPointer.moveBy(bandDx * gain, bandDy * gain) != null
    }

    fun warpCursorNormalized(nx: Float, ny: Float): Boolean {
        val s = displaySnapshot()
        val p = mapToPixel(nx, ny, s.w, s.h, s.rotation)
        if (!CursorPointer.isShowing()) return CursorPointer.showAt(this, p.x, p.y)
        CursorPointer.warpTo(p.x, p.y)
        return true
    }

    fun clickAtCursor(cb: GestureResultListener) {
        val p = CursorPointer.position()
        if (p == null) {
            cb.onGestureResult(GestureResult(false, GesturePath.CLICK, "pointer=null"))
            return
        }
        performClick(p.x, p.y, cb)
    }

    fun syncCursorTo(x: Float, y: Float) {
        main.post { if (CursorPointer.isShowing()) CursorPointer.warpTo(x, y) }
    }

    private fun cursorGain(): Float {
        val (w, _) = currentDisplaySize()
        return (w.toFloat() / BandRemoteProtocol.BAND_DESIGN_WIDTH).coerceIn(0.5f, 20f)
    }

    fun performBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)
    fun performHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)
    fun performRecents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)
    fun performNotifications(): Boolean = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
    fun performQuickSettings(): Boolean = performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)

    fun lockScreen(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN) else false

    fun performDoubleTap(cb: GestureResultListener) {
        val pos = CursorPointer.position()
        val (w, h) = currentDisplaySize()
        val x = pos?.x ?: (w * 0.5f)
        val y = pos?.y ?: (h * 0.5f)
        val p1 = Path().apply { moveTo(x, y) }
        val p2 = Path().apply { moveTo(x, y) }
        val s1 = GestureDescription.StrokeDescription(p1, 0L, 45L)
        val s2 = GestureDescription.StrokeDescription(p2, 110L, 45L)
        val gesture = GestureDescription.Builder().addStroke(s1).addStroke(s2).build()
        val gcb = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) {
                cb.onGestureResult(GestureResult(true, GesturePath.CLICK, "doubleTap completed"))
            }
            override fun onCancelled(g: GestureDescription?) {
                cb.onGestureResult(GestureResult(false, GesturePath.CLICK, "doubleTap CANCELLED"))
            }
        }
        try {
            dispatchOnMain(gesture, gcb)
        } catch (e: Throwable) {
            cb.onGestureResult(GestureResult(false, GesturePath.CLICK, "doubleTap EXCEPTION ${e.message}"))
        }
    }

    private fun findEditableFocus(): AccessibilityNodeInfo? {
        val focused = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable) return focused
        val root = rootInActiveWindow ?: return focused
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 160) {
            val node = queue.removeFirst()
            visited++
            if (node.isEditable && (node.isFocused || node.isFocusable)) return node
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return focused
    }

    fun inputText(text: String): Boolean {
        if (text.isEmpty()) return false
        val node = findEditableFocus() ?: return false
        val current = node.text?.toString().orEmpty()
        val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) node.hintText?.toString().orEmpty() else ""
        val base = if (current == hint && hint.isNotEmpty()) "" else current
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, base + text)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun performBackspace(): Boolean {
        val node = findEditableFocus() ?: return false
        val current = node.text?.toString().orEmpty()
        if (current.isEmpty()) return true
        val delLen = if (current.length >= 2 &&
            Character.isLowSurrogate(current[current.length - 1]) &&
            Character.isHighSurrogate(current[current.length - 2])
        ) 2 else 1
        val next = current.substring(0, current.length - delLen)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, next)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun performEnter(): Boolean {
        val node = findEditableFocus() ?: return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) {
                return true
            }
        }
        return inputText("\n")
    }
}
