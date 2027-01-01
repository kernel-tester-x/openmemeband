package club.touchtech.openmemeband.features.remote

import java.util.Locale

object BandRemoteProtocol {
    const val MAGIC = "BR1"
    const val SEP = "|"
    const val EOL = "\n"
    const val NORMALIZED_PREFIX = "n:"
    const val BAND_DESIGN_WIDTH = 192f
    const val MAX_DELTA_STEP = 400f

    data class Frame(val magic: String, val cmd: String, val seq: Int, val arg: String) {
        val text: String get() = RemoteCmdText.of(cmd)
    }

    data class PointArg(val x: Float, val y: Float, val normalized: Boolean)
    data class DragArg(val x1: Float, val y1: Float, val x2: Float, val y2: Float)
    data class DeltaArg(val dx: Float, val dy: Float)

    fun encode(cmd: String, seq: Int, arg: String? = null): String =
        MAGIC + SEP + cmd + SEP + seq + SEP + (arg ?: "") + EOL

    fun decode(line: String): Frame? {
        val s = line.trim()
        if (s.isEmpty()) return null
        val parts = s.split(SEP)
        if (parts.size < 3 || parts[0] != MAGIC) return null
        val seq = parts[2].toIntOrNull() ?: 0
        val arg = if (parts.size > 3) parts.subList(3, parts.size).joinToString(SEP) else ""
        return Frame(parts[0], parts[1], seq, arg)
    }

    fun decodeBatch(raw: String): List<Frame> =
        raw.split('\n', '\r')
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapNotNull { decode(it) }
            .toList()

    fun decodePointArg(arg: String?): PointArg? {
        val raw = arg?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val normalized = raw.startsWith(NORMALIZED_PREFIX, ignoreCase = true)
        val body = if (normalized) raw.substring(NORMALIZED_PREFIX.length) else raw
        val parts = body.split(",")
        if (parts.size < 2) return null
        val x = parts[0].trim().toFloatOrNull() ?: return null
        val y = parts[1].trim().toFloatOrNull() ?: return null
        if (x.isNaN() || y.isNaN()) return null
        if (normalized) {
            if (x < 0f || x > 1f || y < 0f || y > 1f) return null
        } else if (x < 0f || y < 0f) {
            return null
        }
        return PointArg(x, y, normalized)
    }

    fun decodeDragArg(arg: String?): DragArg? {
        val raw = arg?.trim().orEmpty()
        if (!raw.startsWith(NORMALIZED_PREFIX, ignoreCase = true)) return null
        val parts = raw.substring(NORMALIZED_PREFIX.length).split(",")
        if (parts.size < 4) return null
        val v = FloatArray(4)
        for (i in 0 until 4) {
            val n = parts[i].trim().toFloatOrNull() ?: return null
            if (n.isNaN() || n.isInfinite() || n < 0f || n > 1f) return null
            v[i] = n
        }
        return DragArg(v[0], v[1], v[2], v[3])
    }

    fun decodeDeltaArg(arg: String?): DeltaArg? {
        val raw = arg?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val parts = raw.split(",")
        if (parts.size < 2) return null
        val dx = parts[0].trim().toFloatOrNull() ?: return null
        val dy = parts[1].trim().toFloatOrNull() ?: return null
        if (dx.isNaN() || dy.isNaN() || dx.isInfinite() || dy.isInfinite()) return null
        if (kotlin.math.abs(dx) > MAX_DELTA_STEP || kotlin.math.abs(dy) > MAX_DELTA_STEP) return null
        if (dx == 0f && dy == 0f) return null
        return DeltaArg(dx, dy)
    }
}

object RemoteCmd {
    const val SWIPE_UP = "SWIPE_UP"
    const val SWIPE_DOWN = "SWIPE_DOWN"
    const val SWIPE_LEFT = "SWIPE_LEFT"
    const val SWIPE_RIGHT = "SWIPE_RIGHT"
    const val BACK = "BACK"
    const val HOME = "HOME"
    const val RECENTS = "RECENTS"
    const val LOCK = "LOCK"
    const val VOLUME_UP = "VOLUME_UP"
    const val VOLUME_DOWN = "VOLUME_DOWN"
    const val VOLUME_MUTE = "VOLUME_MUTE"
    const val CURSOR_ON = "CURSOR_ON"
    const val CURSOR_OFF = "CURSOR_OFF"
    const val CURSOR_MOVE = "CURSOR_MOVE"
    const val CLICK = "CLICK"
    const val DOUBLE_TAP = "DOUBLE_TAP"
    const val DRAG = "DRAG"
    const val APP_LAUNCH = "APP_LAUNCH"
    const val NOTIFY_DISMISS = "NOTIFY_DISMISS"
    const val QUICK_SETTINGS = "QUICK_SETTINGS"
    const val TEXT = "TEXT"
    const val KEY_ENTER = "KEY_ENTER"
    const val KEY_BACKSPACE = "KEY_BACKSPACE"
    const val BATTERY_REQ = "BATTERY_REQ"
    const val BATTERY = "BATTERY"
    const val PING = "PING"
    const val PONG = "PONG"
    const val ACK = "ACK"
}

object RemoteCmdText {
    private val MAP = mapOf(
        RemoteCmd.SWIPE_UP to "Swipe Up",
        RemoteCmd.SWIPE_DOWN to "Swipe Down",
        RemoteCmd.SWIPE_LEFT to "Swipe Left",
        RemoteCmd.SWIPE_RIGHT to "Swipe Right",
        RemoteCmd.BACK to "Back",
        RemoteCmd.HOME to "Home",
        RemoteCmd.RECENTS to "Recents",
        RemoteCmd.LOCK to "Lock Screen",
        RemoteCmd.VOLUME_UP to "Volume +",
        RemoteCmd.VOLUME_DOWN to "Volume -",
        RemoteCmd.VOLUME_MUTE to "Mute",
        RemoteCmd.CURSOR_ON to "Cursor On",
        RemoteCmd.CURSOR_OFF to "Cursor Off",
        RemoteCmd.CURSOR_MOVE to "Cursor Move",
        RemoteCmd.CLICK to "Tap",
        RemoteCmd.DOUBLE_TAP to "Double Tap",
        RemoteCmd.DRAG to "Drag",
        RemoteCmd.APP_LAUNCH to "Launch App",
        RemoteCmd.NOTIFY_DISMISS to "Notifications",
        RemoteCmd.QUICK_SETTINGS to "Quick Settings",
        RemoteCmd.TEXT to "Type Text",
        RemoteCmd.KEY_ENTER to "Enter",
        RemoteCmd.KEY_BACKSPACE to "Backspace",
        RemoteCmd.BATTERY_REQ to "Phone Battery",
        RemoteCmd.BATTERY to "Battery",
        RemoteCmd.PING to "Ping",
        RemoteCmd.PONG to "Pong",
        RemoteCmd.ACK to "Ack",
    )

    fun of(cmd: String): String = MAP[cmd] ?: cmd
}
