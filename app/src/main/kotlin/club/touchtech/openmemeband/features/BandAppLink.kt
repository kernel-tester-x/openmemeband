package club.touchtech.openmemeband.features

import club.touchtech.openmemeband.data.BandConnection
import club.touchtech.openmemeband.diagnostics.LogBook
import club.touchtech.openmemeband.protocol.features.BandApp
import club.touchtech.openmemeband.protocol.features.Incoming
import club.touchtech.openmemeband.protocol.features.QuickApps
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Talks to our built-in apps on the band (Navigate, QR codes, Band Remote, BandTube) and, via
 * [externalBridge], bridges any third-party companion apps to their band quickapps.
 * Each time an app starts, the band asks whether its phone side is there (20/6); we say yes
 * (20/7 status 1), which connects the app's `system.interconnect`. Then 20/8 carries our
 * messages and 20/9 theirs.
 */
class BandAppLink(
    private val connection: BandConnection,
    private val scope: CoroutineScope,
    private val apps: StateFlow<List<BandApp>?>,
) {
    interface Handler {
        /** The app started and was told we're here: it can take messages now. */
        fun onConnected()

        /** The app sent us something. Don't log its contents unless the app only sends diagnostics. */
        fun onMessage(payload: ByteArray)

        /** Band Bluetooth link dropped. */
        fun onDisconnected() {}
    }

    interface ExternalBridge {
        /** Whether OpenMemeBand should answer 20/6 STATUS_CONNECTED for this external band package. */
        fun shouldAnswer(packageName: String): Boolean

        /** Band app started (20/6) and we answered STATUS_CONNECTED. */
        fun onConnected(packageName: String)

        /** Band app sent a message (20/9). */
        fun onMessage(packageName: String, payload: ByteArray)

        /** Band Bluetooth link dropped. */
        fun onDisconnected()
    }

    private val handlers = ConcurrentHashMap<String, Handler>()

    /** The fingerprint the band last sent with each app's 20/6, which may be fresher than the list's. */
    private val fingerprints = ConcurrentHashMap<String, ByteArray>()

    @Volatile var externalBridge: ExternalBridge? = null

    private var sent = 0
    private var received = 0
    private var opens = 0
    private var asks = 0
    private var hellos = 0

    @Volatile private var announced = false

    fun register(packageName: String, handler: Handler) {
        handlers[packageName] = handler
    }

    fun installed(packageName: String): BandApp? = apps.value?.firstOrNull { it.packageName == packageName }

    fun isConnected(): Boolean = connection.isReady

    private fun isFirstParty(pkg: String): Boolean = pkg.startsWith(OUR_PREFIX) || handlers.containsKey(pkg)

    /** 20/4: open the app on the band. It then asks for us (20/6), and the handler hears onConnected. */
    fun open(packageName: String): Boolean {
        val app = installed(packageName) ?: return false
        opens++
        return connection.send(QuickApps.launch(withFingerprint(app)), "open band app")
    }

    /** 20/7: announce to the band that the phone side for [packageName] is connected now. */
    fun announcePackage(packageName: String): Boolean {
        val app = installed(packageName) ?: return false
        return connection.send(
            QuickApps.phoneAppStatus(app.packageName, fingerprintOf(app), QuickApps.STATUS_CONNECTED),
            "band app phone status",
        )
    }

    /** 20/8 to [packageName] as UTF-8 text. False if the app isn't on the band or we're not connected. */
    fun send(packageName: String, text: String): Boolean = sendBytes(packageName, text.encodeToByteArray())

    /** 20/8 to [packageName] as raw bytes. False if the app isn't on the band or we're not connected. */
    fun sendBytes(packageName: String, payload: ByteArray): Boolean {
        val app = installed(packageName) ?: return false
        sent++
        return connection.send(QuickApps.message(withFingerprint(app), payload), "band app message", quiet = true)
    }

    fun onDisconnected() {
        announced = false
        handlers.values.forEach { h ->
            scope.launch { runCatching { h.onDisconnected() }.onFailure { LogBook.w("Band app handler disconnect failed", it) } }
        }
        externalBridge?.let { b -> scope.launch { runCatching { b.onDisconnected() }.onFailure { LogBook.w("External bridge disconnect failed", it) } } }
    }

    fun onBand(event: Incoming) {
        when (event) {
            is Incoming.AppStatusRequest -> onStatusRequest(event)
            is Incoming.AppList -> announce(event.apps)
            is Incoming.AppMessage -> onMessage(event)
            else -> Unit
        }
    }

    /** First real app list after login: say we're here for our built-in and bridged apps. */
    private fun announce(list: List<BandApp>) {
        if (announced) return
        announced = true
        val bridge = externalBridge
        list.filter { isFirstParty(it.packageName) || bridge?.shouldAnswer(it.packageName) == true }.forEach {
            connection.send(QuickApps.phoneAppStatus(it.packageName, fingerprintOf(it), QuickApps.STATUS_CONNECTED), "band app phone status")
        }
    }

    /**
     * 20/6: a band app started and asks if its phone side is there. Built-in apps always are;
     * external apps are answered when [externalBridge] claims them.
     */
    private fun onStatusRequest(event: Incoming.AppStatusRequest) {
        asks++
        val ours = isFirstParty(event.packageName)
        val bridged = !ours && externalBridge?.shouldAnswer(event.packageName) == true
        LogBook.i("Band app asks for its phone side: ${label(event.packageName, bridged)}")
        if (!ours && !bridged) return
        event.fingerprint?.let { fingerprints[event.packageName] = it }
        connection.send(QuickApps.phoneAppStatus(event.packageName, event.fingerprint, QuickApps.STATUS_CONNECTED), "band app phone status")
        if (ours) {
            handlers[event.packageName]?.let { h -> scope.launch { runCatching { h.onConnected() }.onFailure { LogBook.w("Band app handler failed", it) } } }
        } else {
            externalBridge?.let { b -> scope.launch { runCatching { b.onConnected(event.packageName) }.onFailure { LogBook.w("External bridge connect failed", it) } } }
        }
    }

    private fun onMessage(event: Incoming.AppMessage) {
        received++
        if (event.packageName.startsWith(OUR_PREFIX) && kindOf(event.payload) == "hello") {
            hellos++
            send(event.packageName, WELCOME)
        }
        handlers[event.packageName]?.let { h ->
            scope.launch { runCatching { h.onMessage(event.payload) }.onFailure { LogBook.w("Band app handler failed", it) } }
            return
        }
        if (!event.packageName.startsWith(OUR_PREFIX)) {
            externalBridge?.let { b ->
                scope.launch { runCatching { b.onMessage(event.packageName, event.payload) }.onFailure { LogBook.w("External bridge message failed", it) } }
                return
            }
        }
        LogBook.i("Message from another band app, ${event.payload.size} bytes")
    }

    /** The `t` of a message, without keeping or logging anything else from it. */
    private fun kindOf(payload: ByteArray): String? =
        runCatching { JSONObject(payload.decodeToString()).optString("t") }.getOrNull()

    private fun fingerprintOf(app: BandApp): ByteArray? = fingerprints[app.packageName] ?: app.fingerprint

    private fun withFingerprint(app: BandApp): BandApp =
        fingerprints[app.packageName]?.let { BandApp(app.packageName, app.name, app.versionCode, app.canRemove, it) } ?: app

    private fun label(pkg: String, bridged: Boolean = false): String = when {
        pkg.startsWith(OUR_PREFIX) -> pkg.removePrefix("$OUR_PREFIX.")
        handlers.containsKey(pkg) -> "$pkg (built-in)"
        bridged -> "$pkg (bridged)"
        else -> "other app, not answered"
    }

    fun report(): List<String> = listOf(
        "Band apps: $asks status asks, $opens opens, $sent sent, $received received, $hellos hellos welcomed",
    )

    companion object {
        const val OUR_PREFIX = "club.touchtech.openmemeband"
        private val WELCOME = JSONObject().put("t", "welcome").toString()
    }
}
