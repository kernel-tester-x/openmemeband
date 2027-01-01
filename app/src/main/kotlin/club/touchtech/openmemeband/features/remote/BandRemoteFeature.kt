package club.touchtech.openmemeband.features.remote

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import club.touchtech.openmemeband.diagnostics.LogBook
import club.touchtech.openmemeband.features.BandAppLink
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject

data class BandRemoteStatus(
    val bandConnected: Boolean = false,
    val lastCommand: String = "—",
    val lastOk: Boolean = true,
    val commandCount: Int = 0,
    val mouseMode: Boolean = false,
    val trueDrag: Boolean = false,
)

/**
 * Built-in Band Remote handler for `com.marvis.bandremote` over OpenMemeBand's direct
 * [BandAppLink] Bluetooth channel — no separate companion app needed.
 */
class BandRemoteFeature(
    private val context: Context,
    private val bandApps: BandAppLink,
) : BandAppLink.Handler {

    companion object {
        const val PACKAGE = "com.marvis.bandremote"
        private const val ACK_TIMEOUT_MS = 2000L
        private const val CURSOR_ARG_PREVIEW = "preview"

        private val GESTURE_CMDS = setOf(
            RemoteCmd.SWIPE_UP, RemoteCmd.SWIPE_DOWN, RemoteCmd.SWIPE_LEFT, RemoteCmd.SWIPE_RIGHT,
            RemoteCmd.CLICK, RemoteCmd.DOUBLE_TAP, RemoteCmd.DRAG,
        )
        private val SYNC_CMDS = setOf(
            RemoteCmd.BACK, RemoteCmd.HOME, RemoteCmd.RECENTS, RemoteCmd.LOCK,
            RemoteCmd.VOLUME_UP, RemoteCmd.VOLUME_DOWN, RemoteCmd.VOLUME_MUTE,
            RemoteCmd.CURSOR_ON, RemoteCmd.CURSOR_OFF, RemoteCmd.APP_LAUNCH,
            RemoteCmd.NOTIFY_DISMISS, RemoteCmd.QUICK_SETTINGS,
            RemoteCmd.TEXT, RemoteCmd.KEY_ENTER, RemoteCmd.KEY_BACKSPACE,
        )
    }

    private class PendingAck(val seq: Int, val text: String) {
        var settled = false
        var timeout: Runnable? = null
    }

    private val prefs = BandRemotePrefs(context)
    private val main = Handler(Looper.getMainLooper())
    private val pendingAcks = ConcurrentHashMap<Int, PendingAck>()
    private val totalCommands = AtomicInteger(0)

    private var previewCursor = false
    private var previewKeepVisibleOnOff = false

    private val _status = MutableStateFlow(
        BandRemoteStatus(
            mouseMode = prefs.mouseMode,
            trueDrag = prefs.dragMode == BandRemotePrefs.DRAG_MODE_TRUE_DRAG,
        ),
    )
    val status: StateFlow<BandRemoteStatus> = _status.asStateFlow()

    init {
        bandApps.register(PACKAGE, this)
    }

    fun openOnBand(): Boolean = bandApps.open(PACKAGE)

    fun setMouseMode(on: Boolean): Boolean {
        prefs.mouseMode = on
        val ok = RemoteAccessibilityService.instance?.setMouseMode(on) ?: !on
        _status.update { it.copy(mouseMode = on && ok) }
        return ok
    }

    fun setTrueDrag(on: Boolean) {
        prefs.dragMode = if (on) BandRemotePrefs.DRAG_MODE_TRUE_DRAG else BandRemotePrefs.DRAG_MODE_LEGACY
        _status.update { it.copy(trueDrag = on) }
    }

    override fun onConnected() {
        LogBook.i("Band Remote connected on band")
        _status.update { it.copy(bandConnected = true) }
        sendPhoneBattery(0)
    }

    override fun onDisconnected() {
        main.post {
            pendingAcks.values.forEach { p -> p.timeout?.let { main.removeCallbacks(it) } }
            pendingAcks.clear()
            if (previewCursor) {
                previewCursor = false
                if (!previewKeepVisibleOnOff) {
                    RemoteAccessibilityService.instance?.setMouseMode(false)
                }
                previewKeepVisibleOnOff = false
            }
        }
        _status.update { it.copy(bandConnected = false) }
    }

    override fun onMessage(payload: ByteArray) {
        _status.update { if (it.bandConnected) it else it.copy(bandConnected = true) }
        val raw = payload.decodeToString()
        val unwrapped = unwrapPayload(raw)
        val frames = BandRemoteProtocol.decodeBatch(unwrapped)
        if (frames.isEmpty()) {
            LogBook.w("Band Remote ignored unparsed payload (${payload.size}B): ${raw.take(80)}")
            return
        }
        for (frame in frames) {
            handleFrame(frame)
        }
    }

    /**
     * Vela's `band-remote` quickapp wraps frames in `{"frame":"BR1|CMD|SEQ|ARG\n"}` when calling
     * `conn.send({ data: { frame } })`. Support both wrapped JSON and raw `BR1|...` lines.
     */
    private fun unwrapPayload(raw: String): String {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("{")) return raw
        val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: return raw
        for (key in arrayOf("frame", "data", "message", "msg", "payload")) {
            val v = obj.optString(key, "")
            if (v.isNotEmpty()) return v
        }
        return raw
    }

    private fun handleFrame(frame: BandRemoteProtocol.Frame) {
        when (frame.cmd) {
            RemoteCmd.ACK, RemoteCmd.PONG -> Unit
            RemoteCmd.PING -> {
                bandApps.send(PACKAGE, BandRemoteProtocol.encode(RemoteCmd.PONG, frame.seq, ""))
            }
            RemoteCmd.BATTERY_REQ -> {
                sendPhoneBattery(frame.seq)
            }
            else -> execute(frame)
        }
    }

    private fun execute(frame: BandRemoteProtocol.Frame) {
        val text = frame.text
        val svc = RemoteAccessibilityService.instance
        if (svc == null) {
            sendAck(frame.seq, "ERR:NO_A11Y")
            recordCommand(text, false)
            return
        }

        if (frame.cmd == RemoteCmd.CURSOR_MOVE) {
            main.post {
                val ok = handleCursorMove(svc, frame.arg)
                if (!ok) sendAck(frame.seq, "ERR:EXEC")
            }
            return
        }

        if (frame.cmd !in GESTURE_CMDS && frame.cmd !in SYNC_CMDS) {
            sendAck(frame.seq, "ERR:UNKNOWN")
            recordCommand(text, false)
            return
        }

        if (frame.cmd in GESTURE_CMDS) {
            submitGesture(frame, svc)
        } else {
            main.post {
                val ok = runSyncAction(frame, svc)
                sendAck(frame.seq, if (ok) "OK" else "ERR:EXEC")
                recordCommand(text, ok)
            }
        }
    }

    private fun submitGesture(frame: BandRemoteProtocol.Frame, svc: RemoteAccessibilityService) {
        val seq = frame.seq
        val pending = PendingAck(seq, frame.text)
        pendingAcks[seq] = pending

        val listener = GestureResultListener { result ->
            main.post { settle(seq, if (result.ok) "OK" else "ERR:EXEC", result.ok) }
        }

        main.post {
            val timeout = Runnable { settle(seq, "ERR:EXEC", false) }
            pending.timeout = timeout
            main.postDelayed(timeout, ACK_TIMEOUT_MS)

            when (frame.cmd) {
                RemoteCmd.CLICK -> handleClick(svc, frame.arg, listener)
                RemoteCmd.DOUBLE_TAP -> svc.performDoubleTap(listener)
                RemoteCmd.DRAG -> handleDrag(svc, frame.arg, listener)
                else -> {
                    val dir = when (frame.cmd) {
                        RemoteCmd.SWIPE_UP -> RemoteAccessibilityService.SwipeDirection.UP
                        RemoteCmd.SWIPE_DOWN -> RemoteAccessibilityService.SwipeDirection.DOWN
                        RemoteCmd.SWIPE_LEFT -> RemoteAccessibilityService.SwipeDirection.LEFT
                        else -> RemoteAccessibilityService.SwipeDirection.RIGHT
                    }
                    svc.performSwipe(dir, 240L, listener)
                }
            }
        }
    }

    private fun settle(seq: Int, result: String, ok: Boolean) {
        val p = pendingAcks.remove(seq) ?: return
        if (p.settled) return
        p.settled = true
        p.timeout?.let { main.removeCallbacks(it) }
        sendAck(seq, result)
        recordCommand(p.text, ok)
    }

    private fun runSyncAction(frame: BandRemoteProtocol.Frame, svc: RemoteAccessibilityService): Boolean =
        when (frame.cmd) {
            RemoteCmd.BACK -> svc.performBack()
            RemoteCmd.HOME -> svc.performHome()
            RemoteCmd.RECENTS -> svc.performRecents()
            RemoteCmd.LOCK -> svc.lockScreen()
            RemoteCmd.VOLUME_UP -> adjustVolume(AudioManager.ADJUST_RAISE)
            RemoteCmd.VOLUME_DOWN -> adjustVolume(AudioManager.ADJUST_LOWER)
            RemoteCmd.VOLUME_MUTE -> toggleMute()
            RemoteCmd.CURSOR_ON -> handleCursorOn(svc, frame.arg)
            RemoteCmd.CURSOR_OFF -> handleCursorOff(svc)
            RemoteCmd.APP_LAUNCH -> launchApp(frame.arg)
            RemoteCmd.NOTIFY_DISMISS -> svc.performNotifications()
            RemoteCmd.QUICK_SETTINGS -> svc.performQuickSettings()
            RemoteCmd.TEXT -> svc.inputText(frame.arg)
            RemoteCmd.KEY_ENTER -> svc.performEnter()
            RemoteCmd.KEY_BACKSPACE -> svc.performBackspace()
            else -> false
        }

    private fun handleCursorOn(svc: RemoteAccessibilityService, arg: String?): Boolean {
        val preview = arg?.trim().equals(CURSOR_ARG_PREVIEW, ignoreCase = true)
        if (preview) {
            if (!CursorPointer.canDraw(svc)) return false
            previewCursor = true
            previewKeepVisibleOnOff = prefs.mouseMode && svc.isMouseModeActive()
            return true
        }
        previewCursor = false
        previewKeepVisibleOnOff = false
        prefs.mouseMode = true
        val ok = svc.setMouseMode(true)
        _status.update { it.copy(mouseMode = ok) }
        return ok
    }

    private fun handleCursorOff(svc: RemoteAccessibilityService): Boolean {
        if (previewCursor) {
            val keep = previewKeepVisibleOnOff
            previewCursor = false
            previewKeepVisibleOnOff = false
            return if (keep) true else svc.setMouseMode(false)
        }
        prefs.mouseMode = false
        _status.update { it.copy(mouseMode = false) }
        return svc.setMouseMode(false)
    }

    private fun handleCursorMove(svc: RemoteAccessibilityService, arg: String): Boolean {
        val raw = arg.trim()
        if (raw.startsWith(BandRemoteProtocol.NORMALIZED_PREFIX, ignoreCase = true)) {
            val pt = BandRemoteProtocol.decodePointArg(raw) ?: return false
            if (!pt.normalized) return false
            return svc.warpCursorNormalized(pt.x, pt.y)
        }
        val delta = BandRemoteProtocol.decodeDeltaArg(arg) ?: return false
        return svc.moveCursor(delta.dx, delta.dy)
    }

    private fun handleClick(svc: RemoteAccessibilityService, arg: String, cb: GestureResultListener) {
        if (arg.isBlank()) {
            svc.clickAtCursor(cb)
            return
        }
        val point = BandRemoteProtocol.decodePointArg(arg)
        if (point == null) {
            cb.onGestureResult(GestureResult(false, GesturePath.CLICK, "ARG_INVALID"))
            return
        }
        if (point.normalized) {
            svc.performClickNormalized(point.x, point.y, cb)
        } else {
            svc.syncCursorTo(point.x, point.y)
            svc.performClick(point.x, point.y, cb)
        }
    }

    private fun handleDrag(svc: RemoteAccessibilityService, arg: String, cb: GestureResultListener) {
        val d = BandRemoteProtocol.decodeDragArg(arg)
        if (d == null) {
            cb.onGestureResult(GestureResult(false, GesturePath.SWIPE, "ARG_INVALID"))
            return
        }
        svc.performDragNormalized(d.x1, d.y1, d.x2, d.y2, cb)
    }

    private fun launchApp(pkg: String): Boolean {
        if (pkg.isBlank()) return false
        return runCatching {
            val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: return false
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    private fun adjustVolume(direction: Int): Boolean {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return runCatching {
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
            true
        }.getOrDefault(false)
    }

    @Suppress("DEPRECATION")
    private fun toggleMute(): Boolean {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return runCatching {
            val dir = if (am.isStreamMute(AudioManager.STREAM_MUSIC)) AudioManager.ADJUST_UNMUTE else AudioManager.ADJUST_MUTE
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI)
            true
        }.getOrDefault(false)
    }

    private fun sendPhoneBattery(seq: Int) {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager ?: return
        val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        if (pct in 0..100) {
            bandApps.send(PACKAGE, BandRemoteProtocol.encode(RemoteCmd.BATTERY, seq, "$pct%"))
        }
    }

    private fun sendAck(seq: Int, result: String) {
        bandApps.send(PACKAGE, BandRemoteProtocol.encode(RemoteCmd.ACK, seq, result))
    }

    private fun recordCommand(text: String, ok: Boolean) {
        val count = totalCommands.incrementAndGet()
        _status.update { it.copy(lastCommand = text, lastOk = ok, commandCount = count) }
    }

    fun report(): List<String> = listOf(
        "Band Remote: connected=${_status.value.bandConnected}, a11y=${RemoteAccessibilityService.isRunning()}, commands=${totalCommands.get()}",
    )
}
