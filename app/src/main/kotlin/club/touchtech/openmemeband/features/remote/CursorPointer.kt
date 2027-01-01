package club.touchtech.openmemeband.features.remote

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PointF
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager

object CursorPointer {

    private const val TAG = "CursorPointer"
    private const val DIAMETER_DP = 26
    private const val COALESCE_MS = 16L

    private val main = Handler(Looper.getMainLooper())

    private var view: View? = null
    private var wm: WindowManager? = null
    private var lp: WindowManager.LayoutParams? = null

    @Volatile
    private var sizePx = 0

    private var centerX = -1f
    private var centerY = -1f
    private var flushScheduled = false
    private val flushRunnable = Runnable { flush() }

    fun isShowing(): Boolean = view != null

    fun canDraw(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        return try {
            Settings.canDrawOverlays(context)
        } catch (e: Exception) {
            Log.w(TAG, "canDrawOverlays failed", e)
            false
        }
    }

    @Synchronized
    fun position(): PointF? = if (view != null && centerX >= 0f) PointF(centerX, centerY) else null

    @Synchronized
    fun show(context: Context): Boolean = showInternal(context, null, null)

    @Synchronized
    fun showAt(context: Context, x: Float, y: Float): Boolean = showInternal(context, x, y)

    private fun showInternal(context: Context, initX: Float?, initY: Float?): Boolean {
        if (view != null) {
            if (initX != null && initY != null) {
                warpTo(initX, initY)
                main.removeCallbacks(flushRunnable)
                if (Looper.myLooper() == Looper.getMainLooper()) flush() else main.post(flushRunnable)
            }
            return true
        }
        val app = context.applicationContext
        if (!canDraw(app)) return false
        val windowManager = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return false

        val size = dpToPx(app, DIAMETER_DP)
        val (screenW, screenH) = screenSize(windowManager)
        if (initX != null && initY != null) {
            centerX = initX
            centerY = initY
        } else if (centerX < 0f || centerY < 0f) {
            centerX = screenW / 2f
            centerY = screenH / 2f
        }
        clampCenter(screenW, screenH)

        val params = buildLayoutParams(size)
        params.x = (centerX - size / 2f).toInt()
        params.y = (centerY - size / 2f).toInt()

        val v = PointerView(app, size)
        return try {
            windowManager.addView(v, params)
            view = v
            wm = windowManager
            lp = params
            sizePx = size
            true
        } catch (e: Exception) {
            Log.e(TAG, "addView failed", e)
            false
        }
    }

    @Synchronized
    fun hide() {
        main.removeCallbacks(flushRunnable)
        flushScheduled = false
        val v = view ?: return
        val windowManager = wm
        view = null
        wm = null
        lp = null
        try {
            windowManager?.removeView(v)
        } catch (e: Exception) {
            Log.w(TAG, "removeView failed", e)
        }
    }

    @Synchronized
    fun moveBy(dx: Float, dy: Float): PointF? {
        if (view == null) return null
        val windowManager = wm
        if (windowManager != null) {
            val (screenW, screenH) = screenSize(windowManager)
            centerX += dx
            centerY += dy
            clampCenter(screenW, screenH)
        }
        scheduleFlush()
        return PointF(centerX, centerY)
    }

    @Synchronized
    fun warpTo(x: Float, y: Float): PointF? {
        if (view == null) return null
        val windowManager = wm ?: return null
        val (screenW, screenH) = screenSize(windowManager)
        centerX = x
        centerY = y
        clampCenter(screenW, screenH)
        scheduleFlush()
        return PointF(centerX, centerY)
    }

    @SuppressLint("RtlHardcoded")
    private fun buildLayoutParams(size: Int): WindowManager.LayoutParams {
        @Suppress("DEPRECATION")
        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_PHONE
        }
        return WindowManager.LayoutParams(
            size,
            size,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }
    }

    @Suppress("DEPRECATION")
    private fun screenSize(windowManager: WindowManager): Pair<Float, Float> {
        return try {
            val dm = DisplayMetrics()
            val display = windowManager.defaultDisplay
            if (display != null) {
                display.getRealMetrics(dm)
                dm.widthPixels.toFloat() to dm.heightPixels.toFloat()
            } else {
                1080f to 1920f
            }
        } catch (e: Exception) {
            1080f to 1920f
        }
    }

    private fun clampCenter(screenW: Float, screenH: Float) {
        centerX = centerX.coerceIn(0f, screenW)
        centerY = centerY.coerceIn(0f, screenH)
    }

    private fun scheduleFlush() {
        if (flushScheduled) return
        flushScheduled = true
        main.postDelayed(flushRunnable, COALESCE_MS)
    }

    @Synchronized
    private fun flush() {
        flushScheduled = false
        val v = view ?: return
        val params = lp ?: return
        val windowManager = wm ?: return
        val half = sizePx / 2f
        params.x = (centerX - half).toInt()
        params.y = (centerY - half).toInt()
        try {
            windowManager.updateViewLayout(v, params)
        } catch (e: Exception) {
            Log.w(TAG, "updateViewLayout failed", e)
        }
    }

    private fun dpToPx(context: Context, dp: Int): Int =
        (dp * context.resources.displayMetrics.density).toInt().coerceAtLeast(8)

    private class PointerView(context: Context, private val diameter: Int) : View(context) {
        private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#66000000")
            style = Paint.Style.STROKE
            strokeWidth = diameter * 0.18f
        }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = diameter * 0.10f
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#4F8EF7")
            style = Paint.Style.FILL
        }
        override fun onDraw(canvas: Canvas) {
            val c = diameter / 2f
            val outer = c - shadowPaint.strokeWidth / 2f
            canvas.drawCircle(c, c, outer, shadowPaint)
            canvas.drawCircle(c, c, outer * 0.82f, ringPaint)
            canvas.drawCircle(c, c, outer * 0.40f, dotPaint)
        }
    }
}
