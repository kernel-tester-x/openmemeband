package club.touchtech.openmemeband.features.tube

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Base64
import club.touchtech.openmemeband.diagnostics.LogBook
import club.touchtech.openmemeband.features.BandAppLink
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

enum class TubeQuality(val id: String, val label: String) {
    SAFE("safe", "Safe"),
    BALANCED("balanced", "Balanced"),
    TURBO("turbo", "Turbo"),
    ;

    companion object {
        fun fromId(id: String?): TubeQuality = entries.firstOrNull { it.id == id } ?: BALANCED
    }
}

data class BandTubeStatus(
    val bandConnected: Boolean = false,
    val streaming: Boolean = false,
    val muted: Boolean = true,
    val quality: TubeQuality = TubeQuality.BALANCED,
    val nowPlaying: String = "",
    val statsLine: String = "Idle",
    val logs: List<String> = emptyList(),
)

/**
 * Built-in BandTube handler for `com.marvis.bandtube` over OpenMemeBand's direct
 * [BandAppLink] Bluetooth channel — no separate companion app or background service needed.
 */
class BandTubeFeature(
    private val context: Context,
    private val bandApps: BandAppLink,
) : BandAppLink.Handler {

    companion object {
        const val PACKAGE = "com.marvis.bandtube"
        const val INTERCONNECT_CHUNK_CHARS = 380

        internal fun buildChunkedFrameMessages(
            fid: String,
            b64: String,
            chunkChars: Int = INTERCONNECT_CHUNK_CHARS,
        ): List<String> {
            val safeChunk = chunkChars.coerceAtLeast(64)
            val total = ((b64.length + safeChunk - 1) / safeChunk).coerceAtLeast(1)
            val out = ArrayList<String>(total + 2)
            out.add("FS|$fid|$total")
            var offset = 0
            var idx = 0
            while (offset < b64.length) {
                val end = (offset + safeChunk).coerceAtMost(b64.length)
                out.add("FD|$fid|$idx|${b64.substring(offset, end)}")
                offset = end
                idx++
            }
            out.add("FE|$fid")
            return out
        }

        internal fun buildChunkedThumbMessages(
            thumbIdx: Int,
            b64: String,
            chunkChars: Int = INTERCONNECT_CHUNK_CHARS,
        ): List<String> {
            val safeChunk = chunkChars.coerceAtLeast(64)
            val total = ((b64.length + safeChunk - 1) / safeChunk).coerceAtLeast(1)
            val out = ArrayList<String>(total + 2)
            out.add("TS|$thumbIdx|$total")
            var offset = 0
            var idx = 0
            while (offset < b64.length) {
                val end = (offset + safeChunk).coerceAtMost(b64.length)
                out.add("TD|$thumbIdx|$idx|${b64.substring(offset, end)}")
                offset = end
                idx++
            }
            out.add("TE|$thumbIdx")
            return out
        }
        private const val WINDOW = 1
        private const val MAX_DETAILS_BYTES = 4200
        private const val PREFS = "band_tube_prefs"
        private const val KEY_QUALITY = "quality_mode"
    }

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newFixedThreadPool(2)
    private val frameSeq = AtomicInteger(0)
    private val openSeq = AtomicInteger(0)
    private val logFmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val logBuf = ArrayDeque<String>()

    private var player: HeadlessPlayer? = null
    private var tickerRunning = false

    @Volatile private var streamActive = false
    @Volatile private var streamMode = "video"
    @Volatile private var fullscreen = false
    @Volatile private var userPaused = false
    @Volatile private var hasVideoFrameForOpen = false
    private var loggedFirstFrameSend = false
    private var loggedFirstFrameAck = false
    @Volatile private var pipeFull = false
    private val inFlight = LinkedHashMap<String, Long>()
    private var lastJpeg: ByteArray? = null
    private var probed = false
    private var probing = false
    private var faSeen = 0

    private var statAcks = 0
    private var statBytes = 0
    private var statRtt = 0L
    private var smoothedRttMs = 100.0
    private var statLost = 0
    private var statSince = System.currentTimeMillis()

    private var currentVideo: ResolvedVideo? = null
    private var homeFeed: List<FeedItem> = emptyList()
    private var shortsQueue: List<FeedItem> = emptyList()
    private var shortsIndex = 0
    private var shortsConsecutiveFails = 0
    private var lastNowJson = ""
    private var lastShortJson = ""

    private val pendingThumbs = mutableListOf<Pair<Int, String>>()
    @Volatile private var sendingThumb = false
    private var thumbStartedAt = 0L

    private val _status = MutableStateFlow(
        BandTubeStatus(quality = TubeQuality.fromId(prefs.getString(KEY_QUALITY, TubeQuality.BALANCED.id))),
    )
    val status: StateFlow<BandTubeStatus> = _status.asStateFlow()

    private val ticker = object : Runnable {
        override fun run() {
            if (!tickerRunning) return
            if (bandApps.isConnected()) {
                val now = System.currentTimeMillis()
                if (sendingThumb && now - thumbStartedAt > 3500L) {
                    sendingThumb = false
                    pumpNextThumbnail()
                }
                if (streamActive) {
                    val lostBefore = statLost
                    expireFrames()
                    // A paused video decodes no new frames, so resend the current one after a loss.
                    if (statLost > lostBefore) player?.requestImmediateFrame()
                    syncPlaybackState()
                    showStats()
                }
            }
            main.postDelayed(this, 1000L)
        }
    }

    init {
        bandApps.register(PACKAGE, this)
    }

    private fun ensurePlayer(): HeadlessPlayer {
        player?.let { return it }
        val p = HeadlessPlayer(
            context = context,
            canSendFrame = { streamActive && !pipeFull && bandApps.isConnected() },
            onJpegFrame = { jpeg ->
                hasVideoFrameForOpen = true
                shortsConsecutiveFails = 0
                main.post { if (streamActive) sendFrame(jpeg) }
            },
            onLog = { msg -> appendLog(msg) },
            onAllCandidatesFailed = {
                main.post {
                    if (streamActive && streamMode == "shorts") {
                        skipBrokenShort("stream failed")
                    }
                }
            },
        )
        p.muted = _status.value.muted
        applyAdaptivePacing(p)
        p.init()
        player = p
        if (!tickerRunning) {
            tickerRunning = true
            main.postDelayed(ticker, 1000L)
        }
        return p
    }

    fun setQuality(mode: TubeQuality) {
        prefs.edit().putString(KEY_QUALITY, mode.id).apply()
        _status.update { it.copy(quality = mode) }
        player?.let { applyAdaptivePacing(it) }
        appendLog("Quality mode -> ${mode.label}")
    }

    private fun applyAdaptivePacing(p: HeadlessPlayer) {
        val rtt = smoothedRttMs
        when (_status.value.quality) {
            TubeQuality.SAFE -> {
                p.minIntervalPortraitMs = 170L
                p.minIntervalFullMs = 220L
                p.maxJpegBytesPortrait = 2800
                p.maxJpegBytesFull = 3200
            }
            TubeQuality.BALANCED -> {
                when {
                    rtt < 95.0 -> {
                        p.minIntervalPortraitMs = 115L
                        p.minIntervalFullMs = 150L
                        p.maxJpegBytesPortrait = 3000
                        p.maxJpegBytesFull = 3400
                    }
                    rtt > 160.0 -> {
                        p.minIntervalPortraitMs = 185L
                        p.minIntervalFullMs = 230L
                        p.maxJpegBytesPortrait = 2400
                        p.maxJpegBytesFull = 2800
                    }
                    else -> {
                        p.minIntervalPortraitMs = 140L
                        p.minIntervalFullMs = 185L
                        p.maxJpegBytesPortrait = 2800
                        p.maxJpegBytesFull = 3200
                    }
                }
            }
            TubeQuality.TURBO -> {
                when {
                    rtt < 110.0 -> {
                        p.minIntervalPortraitMs = 90L
                        p.minIntervalFullMs = 125L
                        p.maxJpegBytesPortrait = 2500
                        p.maxJpegBytesFull = 3000
                    }
                    rtt > 170.0 -> {
                        p.minIntervalPortraitMs = 165L
                        p.minIntervalFullMs = 210L
                        p.maxJpegBytesPortrait = 2200
                        p.maxJpegBytesFull = 2600
                    }
                    else -> {
                        p.minIntervalPortraitMs = 115L
                        p.minIntervalFullMs = 150L
                        p.maxJpegBytesPortrait = 2400
                        p.maxJpegBytesFull = 2800
                    }
                }
            }
        }
    }

    fun openOnBand(): Boolean {
        appendLog("Opening BandTube on band")
        return bandApps.open(PACKAGE)
    }

    fun toggleMute() {
        val next = !_status.value.muted
        player?.setMutedState(next)
        _status.update { it.copy(muted = next) }
        appendLog(if (next) "Audio muted" else "Audio ON (earbuds/speaker)")
    }

    fun refreshFeed() {
        appendLog("Refreshing Home feed...")
        loadHomeFeed(force = true)
    }

    fun searchAndSend(query: String) {
        val q = query.trim()
        if (q.isEmpty()) return
        appendLog("Searching '$q'...")
        openSeq.incrementAndGet()
        streamActive = false
        player?.streaming = false
        player?.pause()
        _status.update { it.copy(streaming = false) }
        loadSearchFeed(q)
    }

    fun stopStream() {
        openSeq.incrementAndGet()
        streamActive = false
        userPaused = false
        hasVideoFrameForOpen = false
        player?.streaming = false
        player?.stopAndClear()
        inFlight.clear()
        pipeFull = false
        _status.update { it.copy(streaming = false, statsLine = "Stopped") }
        appendLog("Stream stopped")
    }

    override fun onConnected() {
        LogBook.i("BandTube connected on band")
        _status.update { it.copy(bandConnected = true, statsLine = "Connected to band") }
        appendLog("BandTube connected")
        if (homeFeed.isEmpty()) {
            loadHomeFeed(force = true)
        } else {
            main.post { sendFeedToBand(homeFeed) }
        }
    }

    override fun onDisconnected() {
        openSeq.incrementAndGet()
        streamActive = false
        userPaused = false
        hasVideoFrameForOpen = false
        player?.streaming = false
        player?.pause()
        inFlight.clear()
        pipeFull = false
        sendingThumb = false
        _status.update { it.copy(bandConnected = false, streaming = false, statsLine = "Disconnected") }
    }

    override fun onMessage(payload: ByteArray) {
        _status.update { if (it.bandConnected) it else it.copy(bandConnected = true) }
        val raw = payload.decodeToString()
        main.post { handleBandCommand(raw) }
    }

    private fun handleBandCommand(raw: String) {
        val o = if (raw.startsWith("{")) runCatching { JSONObject(raw) }.getOrNull() else null
        val cmd = o?.optString("c") ?: raw.substringBefore('|')
        val arg = o?.optString("a") ?: raw.substringAfter('|', "")

        if (cmd != "FA" && cmd != "TA") {
            appendLog("Band -> $cmd ${if (arg.isNotEmpty()) arg.take(24) else ""}".trim())
        }

        when (cmd) {
            "HELLO", "GET_FEED" -> {
                openSeq.incrementAndGet()
                streamActive = false
                player?.streaming = false
                player?.pause()
                streamMode = "video"
                _status.update { it.copy(streaming = false) }
                if (homeFeed.isNotEmpty() && cmd == "HELLO") {
                    sendFeedToBand(homeFeed)
                } else {
                    loadHomeFeed(force = true)
                }
            }
            "MORE_FEED" -> {
                openSeq.incrementAndGet()
                streamActive = false
                player?.streaming = false
                player?.pause()
                _status.update { it.copy(streaming = false) }
                loadSearchFeed("popular videos")
            }
            "FILTER" -> {
                openSeq.incrementAndGet()
                streamActive = false
                player?.streaming = false
                player?.pause()
                _status.update { it.copy(streaming = false) }
                if (arg.isEmpty() || arg == "All") loadHomeFeed(force = true) else loadSearchFeed(arg)
            }
            "OPEN" -> {
                if (arg.isNotEmpty()) openVideoById(arg, isShort = false)
            }
            "OPEN_SHORTS" -> openShortsFeed(forceRefresh = shortsQueue.size <= 1)
            "SHORTS_NEXT" -> {
                shortsConsecutiveFails = 0
                if (shortsQueue.size > 1) {
                    shortsIndex = (shortsIndex + 1) % shortsQueue.size
                    val next = shortsQueue[shortsIndex]
                    pushQuickShortHeader(next)
                    openVideoById(next.id, isShort = true)
                } else {
                    openShortsFeed(forceRefresh = true)
                }
            }
            "SHORTS_PREV" -> {
                shortsConsecutiveFails = 0
                if (shortsQueue.size > 1) {
                    shortsIndex = if (shortsIndex - 1 < 0) shortsQueue.size - 1 else shortsIndex - 1
                    val prev = shortsQueue[shortsIndex]
                    pushQuickShortHeader(prev)
                    openVideoById(prev.id, isShort = true)
                } else {
                    openShortsFeed(forceRefresh = true)
                }
            }
            "STREAM_ON" -> {
                val p = ensurePlayer()
                streamActive = true
                p.streaming = true
                resetFramePipeline()
                if (!probed) runProbe()
                if (!userPaused) {
                    p.play()
                }
                if (hasVideoFrameForOpen) {
                    p.requestImmediateFrame()
                }
                _status.update { it.copy(streaming = true) }
            }
            "STREAM_OFF", "STOP_STREAM" -> {
                streamActive = false
                player?.streaming = false
                player?.pause()
                _status.update { it.copy(streaming = false, statsLine = "Paused") }
                pumpNextThumbnail()
            }
            "FA" -> {
                // Log late and unknown ACKs too; they were silently ignored before.
                if (faSeen++ < 30) appendLog("FA #$arg known=${inFlight.containsKey(arg)}")
                inFlight[arg]?.let {
                    val sample = (System.currentTimeMillis() - it).coerceIn(10L, 2500L)
                    statRtt += sample
                    statAcks++
                    smoothedRttMs = smoothedRttMs * 0.75 + sample * 0.25
                    if (!loggedFirstFrameAck) {
                        loggedFirstFrameAck = true
                        appendLog("Band ACK #$arg (${sample} ms)")
                    }
                    player?.let { p -> applyAdaptivePacing(p) }
                }
                if (inFlight.containsKey(arg)) {
                    val it = inFlight.keys.iterator()
                    while (it.hasNext()) {
                        val k = it.next()
                        it.remove()
                        if (k == arg) break
                    }
                }
                expireFrames()
            }
            "FN" -> {
                appendLog("Band got an incomplete frame $arg")
                inFlight.remove(arg.substringBefore(':'))
                lastJpeg = null
                pipeFull = inFlight.size >= WINDOW
            }
            "TA" -> {
                sendingThumb = false
                pumpNextThumbnail()
            }
            "FS", "FULLSCREEN" -> {
                fullscreen = arg == "1"
                updatePlayerMode()
                resetFramePipeline()
                if (hasVideoFrameForOpen) {
                    player?.requestImmediateFrame()
                }
            }
            "ROTATE_FS" -> {
                val p = ensurePlayer()
                p.fsRotate270 = !p.fsRotate270
                resetFramePipeline()
                if (hasVideoFrameForOpen) {
                    p.requestImmediateFrame()
                }
                appendLog("Fullscreen rotation: ${if (p.fsRotate270) "270°" else "90°"}")
            }
            "PLAY_PAUSE" -> {
                val p = ensurePlayer()
                p.togglePlayPause { nowPlaying ->
                    userPaused = !nowPlaying
                    lastNowJson = ""
                    lastShortJson = ""
                    if (nowPlaying && streamActive) {
                        p.streaming = true
                        if (hasVideoFrameForOpen) {
                            p.requestImmediateFrame()
                        }
                    }
                    syncPlaybackState()
                }
            }
            "SEEK" -> ensurePlayer().seekBySeconds(arg.toIntOrNull() ?: 0)
            "SEEK_BACK" -> ensurePlayer().seekBySeconds(-10)
            "SEEK_FWD" -> ensurePlayer().seekBySeconds(10)
            "GET_DETAILS" -> pushCurrentDetails(openSeq.get())
            "VOL_UP" -> adjustVol(AudioManager.ADJUST_RAISE)
            "VOL_DOWN" -> adjustVol(AudioManager.ADJUST_LOWER)
        }
    }

    private fun updatePlayerMode() {
        val p = ensurePlayer()
        p.mode = when {
            streamMode == "shorts" -> HeadlessPlayer.FrameMode.SHORTS
            fullscreen -> HeadlessPlayer.FrameMode.FULLSCREEN
            else -> HeadlessPlayer.FrameMode.PORTRAIT
        }
    }

    private fun resetFramePipeline() {
        inFlight.clear()
        lastJpeg = null
        pipeFull = false
        sendingThumb = false
        loggedFirstFrameSend = false
        loggedFirstFrameAck = false
    }

    private fun loadHomeFeed(force: Boolean) {
        io.execute {
            val items = YouTubeBackend.fetchHomeFeed(8)
            if (items.isNotEmpty()) {
                homeFeed = items
                main.post { sendFeedToBand(items) }
                appendLog("Loaded ${items.size} Home videos")
            } else if (force) {
                appendLog("Home feed empty (check internet)")
            }
        }
    }

    private fun loadSearchFeed(query: String) {
        io.execute {
            val items = YouTubeBackend.searchVideos(query, 8)
            if (items.isNotEmpty()) {
                homeFeed = items
                main.post { sendFeedToBand(items) }
                appendLog("Search '$query': ${items.size} videos")
            } else {
                appendLog("No results for '$query'")
            }
        }
    }

    private fun skipBrokenShort(reason: String) {
        if (streamMode != "shorts" || shortsQueue.size <= 1 || shortsConsecutiveFails >= 3) return
        shortsConsecutiveFails++
        shortsIndex = (shortsIndex + 1) % shortsQueue.size
        val next = shortsQueue[shortsIndex]
        appendLog("Short failed ($reason) -> skipping to next ($shortsConsecutiveFails/3)")
        pushQuickShortHeader(next)
        openVideoById(next.id, isShort = true)
    }

    private fun openShortsFeed(forceRefresh: Boolean = false) {
        shortsConsecutiveFails = 0
        val p = ensurePlayer()
        p.stopAndClear()
        currentVideo = null
        hasVideoFrameForOpen = false
        streamMode = "shorts"
        updatePlayerMode()
        io.execute {
            if (forceRefresh || shortsQueue.isEmpty()) {
                val fresh = YouTubeBackend.fetchShortsFeed(16)
                if (fresh.isNotEmpty()) {
                    shortsQueue = fresh
                    shortsIndex = 0
                }
                appendLog("Loaded ${shortsQueue.size} Shorts")
            }
            val first = shortsQueue.getOrNull(shortsIndex)
            if (first != null) {
                main.post {
                    pushQuickShortHeader(first)
                    openVideoById(first.id, isShort = true)
                }
            } else {
                appendLog("Shorts feed empty")
            }
        }
    }

    private fun pushQuickShortHeader(item: FeedItem) {
        val sJson = JSONObject().apply {
            put("t", "short")
            put("title", item.title)
            put("ch", item.channel)
            put("likes", "Like")
            put("liked", false)
            put("subbed", false)
            put("play", true)
        }.toString()
        lastShortJson = sJson
        bandApps.send(PACKAGE, sJson)
    }

    private fun openVideoById(videoId: String, isShort: Boolean) {
        val seq = openSeq.incrementAndGet()
        val p = ensurePlayer()
        // Immediately stop the previous video and wipe cached state so old frames/titles/comments never bleed over.
        p.stopAndClear()
        currentVideo = null
        streamMode = if (isShort) "shorts" else "video"
        streamActive = true
        userPaused = false
        hasVideoFrameForOpen = false
        p.streaming = true
        updatePlayerMode()
        resetFramePipeline()
        lastNowJson = ""
        lastShortJson = ""
        _status.update { it.copy(streaming = true) }

        val emptyDetails = JSONObject().apply {
            put("t", "details")
            put("desc", "")
            put("views", "")
            put("likes", "Like")
            put("comments", JSONArray())
        }.toString()
        bandApps.send(PACKAGE, emptyDetails)

        pushVideoThumbAsFirstFrame(videoId, isShort, seq)
        appendLog("Resolving $videoId...")

        io.execute {
            runCatching {
                val resolved = YouTubeBackend.resolveVideo(videoId)
                main.post {
                    if (seq != openSeq.get()) return@post
                    currentVideo = resolved
                    if (isShort) {
                        val sJson = JSONObject().apply {
                            put("t", "short")
                            put("title", resolved.title)
                            put("ch", resolved.channel)
                            put("likes", resolved.likes)
                            put("liked", false)
                            put("subbed", false)
                            put("play", true)
                        }.toString()
                        lastShortJson = sJson
                        bandApps.send(PACKAGE, sJson)
                    } else {
                        val nJson = JSONObject().apply {
                            put("t", "now")
                            put("id", resolved.id)
                            put("title", resolved.title)
                            put("ch", resolved.channel)
                            put("play", true)
                            put("cur", 0)
                            put("dur", resolved.durationSec)
                        }.toString()
                        lastNowJson = nJson
                        bandApps.send(PACKAGE, nJson)
                        if (resolved.related.isNotEmpty()) {
                            sendFeedToBand(resolved.related, sendThumbs = false)
                        }
                    }
                    p.playCandidates(resolved.candidates, loop = isShort)
                    if (!streamActive || userPaused) {
                        p.pause()
                    }
                    _status.update { it.copy(nowPlaying = resolved.title) }
                    appendLog("Playing: ${resolved.title} (${resolved.candidates.size} streams)")
                    pushCurrentDetails(seq)
                }
            }.onFailure { err ->
                main.post {
                    if (seq == openSeq.get()) {
                        appendLog("Resolve failed ($videoId): ${err.message}")
                        if (isShort) skipBrokenShort("resolve failed")
                    }
                }
            }
        }
    }

    private fun pushCurrentDetails(forSeq: Int) {
        val v = currentVideo ?: return
        val vid = v.id
        io.execute {
            val comments = YouTubeBackend.fetchComments(vid, 20)
            val arr = JSONArray()
            val baseObj = JSONObject().apply {
                put("t", "details")
                put("desc", v.description)
                put("views", v.views)
                put("likes", v.likes)
                put("comments", arr)
            }
            // Fit as many comments as safely stay under Interconnect's single-message size budget.
            var approxBytes = baseObj.toString().encodeToByteArray().size
            for (c in comments) {
                val cBytes = c.encodeToByteArray().size + 6
                if (approxBytes + cBytes > MAX_DETAILS_BYTES && arr.length() >= 4) break
                arr.put(c)
                approxBytes += cBytes
            }
            val json = baseObj.toString()
            main.post {
                if (forSeq == openSeq.get() && currentVideo?.id == vid) {
                    bandApps.send(PACKAGE, json)
                }
            }
        }
    }

    private fun sendFeedToBand(items: List<FeedItem>, sendThumbs: Boolean = true) {
        val arr = JSONArray()
        for (it in items) {
            arr.put(JSONObject().apply {
                put("id", it.id)
                put("title", it.title)
                put("channel", it.channel)
                put("duration", it.duration)
                put("demo", false)
            })
        }
        val payload = JSONObject().apply {
            put("t", "feed")
            put("items", arr)
        }.toString()
        bandApps.send(PACKAGE, payload)

        if (sendThumbs) {
            pendingThumbs.clear()
            items.forEachIndexed { i, item -> pendingThumbs.add(i to item.id) }
            sendingThumb = false
            pumpNextThumbnail()
        }
    }

    private fun pumpNextThumbnail() {
        if (sendingThumb || pendingThumbs.isEmpty() || streamActive) return
        val (idx, vid) = pendingThumbs.removeAt(0)
        sendingThumb = true
        thumbStartedAt = System.currentTimeMillis()
        io.execute {
            val jpeg = downloadThumbJpeg(vid, 144, 81, 30)
            main.post {
                if (jpeg != null && bandApps.isConnected() && !streamActive) {
                    val b64 = Base64.encodeToString(stripApp(jpeg), Base64.NO_WRAP)
                    val packets = buildChunkedThumbMessages(idx, b64)
                    val ok = packets.all { bandApps.send(PACKAGE, it) }
                    if (!ok) {
                        sendingThumb = false
                        pumpNextThumbnail()
                    }
                } else {
                    sendingThumb = false
                    pumpNextThumbnail()
                }
            }
        }
    }

    private fun pushVideoThumbAsFirstFrame(vid: String, isShort: Boolean, seq: Int) {
        val w = if (isShort) 108 else 144
        val h = if (isShort) 192 else 81
        io.execute {
            val jpeg = downloadThumbJpeg(vid, w, h, 26)
            main.post {
                if (jpeg != null &&
                    seq == openSeq.get() &&
                    !hasVideoFrameForOpen &&
                    bandApps.isConnected() &&
                    streamActive
                ) {
                    sendFrame(jpeg)
                }
            }
        }
    }

    private fun downloadThumbJpeg(vid: String, w: Int, h: Int, quality: Int): ByteArray? = runCatching {
        val conn = URL("https://i.ytimg.com/vi/$vid/mqdefault.jpg").openConnection() as HttpURLConnection
        conn.connectTimeout = 4000
        conn.readTimeout = 4000
        conn.inputStream.use { inp ->
            val bmp = BitmapFactory.decodeStream(inp) ?: return null
            val scale = maxOf(w.toFloat() / bmp.width, h.toFloat() / bmp.height)
            val cw = (w / scale).toInt().coerceIn(1, bmp.width)
            val ch = (h / scale).toInt().coerceIn(1, bmp.height)
            val crop = Bitmap.createBitmap(bmp, (bmp.width - cw) / 2, (bmp.height - ch) / 2, cw, ch)
            val scaled = Bitmap.createScaledBitmap(crop, w, h, true)
            if (crop !== bmp && crop !== scaled) crop.recycle()
            bmp.recycle()
            val baos = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, quality, baos)
            scaled.recycle()
            baos.toByteArray()
        }
    }.getOrNull()

    private fun syncPlaybackState() {
        val v = currentVideo ?: return
        val p = player ?: return
        p.getPositionSnapshot { playing, curSec, durSec ->
            if (streamMode == "shorts") return@getPositionSnapshot
            if (currentVideo?.id != v.id) return@getPositionSnapshot
            val json = JSONObject().apply {
                put("t", "now")
                put("id", v.id)
                put("title", v.title)
                put("ch", v.channel)
                put("play", playing)
                put("cur", curSec)
                put("dur", if (durSec > 0) durSec else v.durationSec)
            }.toString()
            if (json != lastNowJson) {
                lastNowJson = json
                bandApps.send(PACKAGE, json)
            }
        }
    }

    private fun expireFrames() {
        val now = System.currentTimeMillis()
        val before = inFlight.size
        inFlight.values.removeAll { now - it > 2500L }
        if (inFlight.size < before) {
            statLost += before - inFlight.size
            lastJpeg = null
            // Nudge RTT estimate upward on loss so adaptive pacing backs off cleanly.
            smoothedRttMs = (smoothedRttMs + 45.0).coerceAtMost(280.0)
            player?.let { applyAdaptivePacing(it) }
        }
        pipeFull = inFlight.size >= WINDOW
    }

    /** One-off test: which sizes and formats reach the band's onmessage? Replies log as "Band -> PR tag:length". */
    private fun runProbe() {
        probed = true
        probing = true
        fun plain(tag: String, n: Int) = "PRB${tag}_".padEnd(n, 'x')
        fun json(tag: String, n: Int) = JSONObject().put("t", "probe").put("d", plain(tag, n)).toString()
        var at = 0L
        for (n in listOf(100, 400, 1000, 2700)) {
            for (msg in listOf(plain("P$n", n), json("J$n", n))) {
                main.postDelayed({ bandApps.send(PACKAGE, msg) }, at)
                at += 1500L
            }
        }
        // Back-to-back bursts of 10, first plain, then JSON.
        main.postDelayed({ repeat(10) { bandApps.send(PACKAGE, plain("B$it", 400)) } }, at)
        at += 3000L
        main.postDelayed({ repeat(10) { bandApps.send(PACKAGE, json("C$it", 400)) } }, at)
        main.postDelayed({
            probing = false
            appendLog("Probe done")
            player?.requestImmediateFrame()
        }, at + 3000L)
        appendLog("Probe started, about 20 s")
    }

    private fun sendFrame(jpeg: ByteArray) {
        expireFrames()
        if (pipeFull || probing) return
        val small = stripApp(jpeg)
        if (small.contentEquals(lastJpeg)) return
        val fid = frameSeq.incrementAndGet().toString()
        val b64 = Base64.encodeToString(small, Base64.NO_WRAP)
        val packets = buildChunkedFrameMessages(fid, b64)
        var totalChars = 0
        for (i in packets.indices) {
            val pkt = packets[i]
            if (!bandApps.send(PACKAGE, pkt)) {
                if (!loggedFirstFrameSend) {
                    loggedFirstFrameSend = true
                    appendLog("Frame #$fid send failed at pkt ${i + 1}/${packets.size}")
                }
                return
            }
            totalChars += pkt.length
        }
        inFlight[fid] = System.currentTimeMillis()
        lastJpeg = small
        statBytes += totalChars
        pipeFull = inFlight.size >= WINDOW
        if (!loggedFirstFrameSend) {
            loggedFirstFrameSend = true
            appendLog("Sent frame #$fid (${packets.size - 2} chunks, ${small.size} B)")
        }
    }

    private fun stripApp(j: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(j.size)
        out.write(j, 0, 2)
        var i = 2
        while (i + 4 <= j.size && j[i] == 0xFF.toByte()) {
            val m = j[i + 1].toInt() and 0xFF
            if (m == 0xDA) break
            val len = ((j[i + 2].toInt() and 0xFF) shl 8) or (j[i + 3].toInt() and 0xFF)
            if (i + 2 + len > j.size) break
            if (m !in 0xE1..0xEF) out.write(j, i, len + 2)
            i += len + 2
        }
        out.write(j, i, j.size - i)
        return out.toByteArray()
    }

    private fun showStats() {
        val now = System.currentTimeMillis()
        val secs = (now - statSince) / 1000.0
        if (secs < 2.0) return
        val ack = if (statAcks > 0) statRtt / statAcks else 0L
        val line = String.format(
            Locale.US,
            "%s · %.1f fps · %.1f KB/s · ack %d ms · lost %d",
            _status.value.quality.label,
            statAcks / secs,
            statBytes / 1024.0 / secs,
            ack,
            statLost,
        )
        _status.update { it.copy(statsLine = line) }
        statAcks = 0
        statBytes = 0
        statRtt = 0L
        statSince = now
    }

    private fun adjustVol(dir: Int) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI)
    }

    private fun appendLog(msg: String) {
        LogBook.i("BandTube: $msg")
        val line = "${logFmt.format(Date())} $msg"
        val snap = synchronized(logBuf) {
            logBuf.addLast(line)
            while (logBuf.size > 40) logBuf.removeFirst()
            logBuf.toList()
        }
        _status.update { it.copy(logs = snap) }
    }

    fun report(): List<String> = listOf(
        "BandTube: connected=${_status.value.bandConnected}, streaming=${_status.value.streaming}, quality=${_status.value.quality.id}, stats=${_status.value.statsLine}",
    )
}
