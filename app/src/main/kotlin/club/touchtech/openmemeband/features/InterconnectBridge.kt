package club.touchtech.openmemeband.features

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import club.touchtech.openmemeband.diagnostics.LogBook
import club.touchtech.openmemeband.interconnectBridge
import java.util.concurrent.ConcurrentHashMap

/**
 * Local IPC bridge letting third-party Android companion apps (e.g. BandTube, Band Remote,
 * Band Browser) talk to their matching Mi Band 10 quickapps over OpenMemeBand's Bluetooth link.
 */
class InterconnectBridge(
    private val context: Context,
    private val bandApps: BandAppLink,
) : BandAppLink.ExternalBridge {
    private val clients = ConcurrentHashMap<String, Messenger>()
    private var bridgedSent = 0
    private var bridgedReceived = 0
    private var wakes = 0

    init {
        bandApps.externalBridge = this
    }

    fun registerClient(packageName: String, replyTo: Messenger): Boolean {
        if (packageName.isBlank() || packageName.startsWith(BandAppLink.OUR_PREFIX)) return false
        clients[packageName] = replyTo
        LogBook.i("Interconnect bridge client registered: $packageName")
        val installed = bandApps.installed(packageName) != null
        val connected = bandApps.isConnected() && installed
        if (connected) {
            bandApps.announcePackage(packageName)
        }
        sendState(packageName, replyTo, connected, installed)
        return true
    }

    fun unregisterClient(packageName: String) {
        if (clients.remove(packageName) != null) {
            LogBook.i("Interconnect bridge client unregistered: $packageName")
        }
    }

    fun sendToBand(packageName: String, payload: ByteArray): Boolean {
        if (packageName.isBlank() || packageName.startsWith(BandAppLink.OUR_PREFIX)) return false
        val ok = bandApps.sendBytes(packageName, payload)
        if (ok) bridgedSent++
        return ok
    }

    fun openOnBand(packageName: String): Boolean {
        if (packageName.isBlank() || packageName.startsWith(BandAppLink.OUR_PREFIX)) return false
        return bandApps.open(packageName)
    }

    override fun shouldAnswer(packageName: String): Boolean {
        if (packageName.startsWith(BandAppLink.OUR_PREFIX)) return false
        if (clients.containsKey(packageName)) return true
        return canWakePackage(packageName)
    }

    override fun onConnected(packageName: String) {
        val client = clients[packageName]
        if (client != null) {
            sendState(packageName, client, connected = true, installed = true)
        } else {
            sendWakeBroadcast(packageName)
        }
    }

    override fun onMessage(packageName: String, payload: ByteArray) {
        bridgedReceived++
        val client = clients[packageName]
        if (client == null) {
            sendWakeBroadcast(packageName)
            return
        }
        val msg = Message.obtain(null, InterconnectBridgeService.MSG_MESSAGE).apply {
            data = Bundle().apply {
                putString(InterconnectBridgeService.EXTRA_PKG, packageName)
                putByteArray(InterconnectBridgeService.EXTRA_PAYLOAD, payload)
            }
        }
        try {
            client.send(msg)
        } catch (_: RemoteException) {
            clients.remove(packageName, client)
            sendWakeBroadcast(packageName)
        }
    }

    override fun onDisconnected() {
        clients.entries.toList().forEach { (pkg, client) ->
            sendState(pkg, client, connected = false, installed = bandApps.installed(pkg) != null)
        }
    }

    private fun sendState(packageName: String, client: Messenger, connected: Boolean, installed: Boolean) {
        val msg = Message.obtain(null, InterconnectBridgeService.MSG_STATE).apply {
            data = Bundle().apply {
                putString(InterconnectBridgeService.EXTRA_PKG, packageName)
                putBoolean(InterconnectBridgeService.EXTRA_CONNECTED, connected)
                putBoolean(InterconnectBridgeService.EXTRA_INSTALLED, installed)
            }
        }
        try {
            client.send(msg)
        } catch (_: RemoteException) {
            clients.remove(packageName, client)
        }
    }

    private fun canWakePackage(packageName: String): Boolean {
        val intent = Intent(InterconnectBridgeService.ACTION_WAKE).setPackage(packageName)
        return runCatching { context.packageManager.queryBroadcastReceivers(intent, 0).isNotEmpty() }.getOrDefault(false)
    }

    private fun sendWakeBroadcast(packageName: String) {
        if (!canWakePackage(packageName)) return
        wakes++
        val intent = Intent(InterconnectBridgeService.ACTION_WAKE).apply {
            setPackage(packageName)
            putExtra(InterconnectBridgeService.EXTRA_PKG, packageName)
        }
        runCatching { context.sendBroadcast(intent) }.onFailure { LogBook.w("Bridge wake failed for $packageName", it) }
    }

    fun report(): List<String> = listOf(
        "Interconnect bridge: ${clients.size} active clients, $bridgedSent sent, $bridgedReceived received, $wakes wakes",
    )
}

/**
 * Exported bound [Service] exposing [InterconnectBridge] over Android [Messenger] IPC.
 */
class InterconnectBridgeService : Service() {
    private lateinit var messenger: Messenger

    private val handler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            val bridge = applicationContext.interconnectBridge
            val data = msg.data
            val pkg = data.getString(EXTRA_PKG).orEmpty()
            if (pkg.isBlank() || pkg.startsWith(BandAppLink.OUR_PREFIX)) return
            if (!isCallerAllowed(pkg)) {
                LogBook.w("Interconnect bridge rejected caller UID ${Binder.getCallingUid()} for $pkg")
                return
            }
            when (msg.what) {
                MSG_REGISTER -> msg.replyTo?.let { bridge.registerClient(pkg, it) }
                MSG_UNREGISTER -> bridge.unregisterClient(pkg)
                MSG_SEND -> {
                    val bytes = data.getByteArray(EXTRA_PAYLOAD) ?: data.getString(EXTRA_TEXT)?.encodeToByteArray() ?: return
                    val seq = data.getInt(EXTRA_SEQ, 0)
                    val ok = bridge.sendToBand(pkg, bytes)
                    msg.replyTo?.let { reply ->
                        val res = Message.obtain(null, MSG_SEND_RESULT).apply {
                            this.data = Bundle().apply {
                                putString(EXTRA_PKG, pkg)
                                putBoolean(EXTRA_OK, ok)
                                putInt(EXTRA_SEQ, seq)
                            }
                        }
                        runCatching { reply.send(res) }
                    }
                }
                MSG_OPEN_APP -> bridge.openOnBand(pkg)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        messenger = Messenger(handler)
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    private fun isCallerAllowed(targetPkg: String): Boolean {
        val uid = Binder.getCallingUid()
        if (uid == android.os.Process.myUid()) return true
        val callerPkgs = packageManager.getPackagesForUid(uid).orEmpty()
        return callerPkgs.contains(targetPkg) || targetPkg.startsWith("com.marvis.")
    }

    companion object {
        const val ACTION_BRIDGE = "club.touchtech.openmemeband.INTERCONNECT_BRIDGE"
        const val ACTION_WAKE = "club.touchtech.openmemeband.INTERCONNECT_WAKE"

        const val MSG_REGISTER = 1
        const val MSG_UNREGISTER = 2
        const val MSG_SEND = 3
        const val MSG_OPEN_APP = 4

        const val MSG_STATE = 10
        const val MSG_MESSAGE = 11
        const val MSG_SEND_RESULT = 12

        const val EXTRA_PKG = "pkg"
        const val EXTRA_PAYLOAD = "payload"
        const val EXTRA_TEXT = "text"
        const val EXTRA_SEQ = "seq"
        const val EXTRA_CONNECTED = "connected"
        const val EXTRA_INSTALLED = "installed"
        const val EXTRA_OK = "ok"
    }
}
