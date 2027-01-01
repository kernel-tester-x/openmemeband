package club.touchtech.openmemeband.ui.band

import android.app.Application
import androidx.lifecycle.viewModelScope
import club.touchtech.openmemeband.R
import club.touchtech.openmemeband.communityStore
import club.touchtech.openmemeband.data.LinkState
import club.touchtech.openmemeband.diagnostics.LogBook
import club.touchtech.openmemeband.features.CommunityStore
import club.touchtech.openmemeband.features.FileJob
import club.touchtech.openmemeband.protocol.features.FaceStore
import club.touchtech.openmemeband.protocol.features.StoreInstall
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.json.JSONObject

data class StoreInstallEvent(val versionId: String, val state: String, val progress: Float? = null, val error: String? = null) {
    fun json(): String = JSONObject().put("versionId", versionId).put("state", state).apply {
        progress?.let { put("progress", it.toDouble()) }
        error?.let { put("error", it) }
    }.toString()
}

class StoreViewModel(application: Application) : BandScreenViewModel(application) {
    private val store = application.communityStore

    val enabled: StateFlow<Boolean> = store.enabled
    val deviceId: String get() = store.deviceId
    val connected: Boolean get() = link.value is LinkState.Connected
    val bandIds: List<String> get() = hub.files.faces.value?.map { it.id }.orEmpty()

    private val linked = link.map { it is LinkState.Connected }.distinctUntilChanged()

    fun faceTarget(): Pair<String?, String?> = FaceStore.DEFAULT_TARGET to "Xiaomi Smart Band 10"

    val bandChanges: Flow<Unit> = combine(linked, hub.files.faces) { _, _ -> }.drop(1)

    private val _installs = MutableSharedFlow<StoreInstallEvent>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val installs: SharedFlow<StoreInstallEvent> = _installs

    private val claimed = AtomicReference<String?>(null)
    private var installing: StoreInstall? = null

    init {
        viewModelScope.launch {
            linked.collect { if (it && hub.files.faces.value == null) hub.files.refresh() }
        }
        viewModelScope.launch { hub.files.job.collect(::track) }
    }

    fun setEnabled(on: Boolean) = store.setEnabled(on)

    fun install(json: String): String {
        val app = getApplication<Application>()
        val request = FaceStore.parseInstall(json, CommunityStore.HOST)
        if (request == null) {
            LogBook.w("Store: ignored an install request that didn't check out")
            return answer(app.getString(R.string.store_install_invalid))
        }
        if (!connected) return answer(app.getString(R.string.store_not_connected))
        val (target, device) = faceTarget()
        if (target == null) return answer(app.getString(R.string.store_no_build))
        if (request.build != target) return answer(app.getString(R.string.store_wrong_build, device.orEmpty()))
        if (hub.files.busy || !claimed.compareAndSet(null, request.versionId)) return answer(app.getString(R.string.store_busy))
        viewModelScope.launch {
            val address = manager.settings.settings.first().band?.address
            if (hub.files.busy) {
                claimed.set(null)
                _installs.tryEmit(StoreInstallEvent(request.versionId, FAILED, error = app.getString(R.string.store_busy)))
                return@launch
            }
            hub.files.clearResult()
            installing = request
            val replaces = if (address == null) emptyList() else request.previousBandIds.filter { store.installedSlug(address, it) == request.slug }
            hub.files.installStoreFace(
                bandId = request.bandId,
                replaces = replaces,
                onInstalled = { id -> address?.let { store.noteInstalled(it, id, request.slug) } },
            ) { progress -> store.download(request, progress) }
        }
        return answer(null)
    }

    private fun track(job: FileJob) {
        val request = installing ?: return
        val versionId = request.versionId
        val event = when (job) {
            FileJob.Idle -> return
            is FileJob.Working -> StoreInstallEvent(versionId, if (job.step.startsWith("Downloading")) "downloading" else "sending", job.progress)
            is FileJob.Done -> StoreInstallEvent(versionId, "done")
            is FileJob.Failed -> StoreInstallEvent(versionId, FAILED, error = job.message)
        }
        _installs.tryEmit(event)
        if (job is FileJob.Done) noteOlderVersions(request)
        if (job is FileJob.Done || job is FileJob.Failed) {
            installing = null
            claimed.set(null)
            hub.files.clearResult()
        }
    }

    private fun noteOlderVersions(request: StoreInstall) {
        val onBand = hub.files.faces.value?.map { it.id }?.toSet() ?: return
        val left = request.previousBandIds.count { it != request.bandId && it in onBand }
        if (left == 0) return
        say(BandMessage(R.string.store_old_version_kept, long = true))
    }

    private companion object {
        const val FAILED = "failed"

        fun answer(error: String?): String = JSONObject().put("ok", error == null).apply { error?.let { put("error", it) } }.toString()
    }
}
