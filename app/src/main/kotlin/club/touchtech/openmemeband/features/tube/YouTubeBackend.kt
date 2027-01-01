package club.touchtech.openmemeband.features.tube

import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.comments.CommentsInfo
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

data class FeedItem(
    val id: String,
    val title: String,
    val channel: String,
    val duration: String
)

data class ResolvedVideo(
    val id: String,
    val title: String,
    val channel: String,
    val durationSec: Long,
    val views: String,
    val likes: String,
    val description: String,
    val videoUrl: String,
    val audioUrl: String?,
    val related: List<FeedItem>
)

object YouTubeBackend {
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:128.0) Gecko/20100101 Firefox/128.0"

    @Volatile
    private var initialized = false

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val idPattern = Pattern.compile("(?:[?&]v=|/shorts/|youtu\\.be/)([A-Za-z0-9_-]{11})")

    @Synchronized
    fun ensureInit() {
        if (initialized) return
        NewPipe.init(object : Downloader() {
            override fun execute(request: Request): Response {
                val httpMethod = request.httpMethod()
                val url = request.url()
                val headers = request.headers()
                val dataToSend = request.dataToSend()

                val body = if (dataToSend != null) {
                    dataToSend.toRequestBody(null)
                } else if (httpMethod == "POST" || httpMethod == "PUT") {
                    ByteArray(0).toRequestBody("application/json".toMediaTypeOrNull())
                } else {
                    null
                }

                val builder = okhttp3.Request.Builder()
                    .method(httpMethod, body)
                    .url(url)
                    .header("User-Agent", USER_AGENT)

                for ((key, values) in headers) {
                    builder.removeHeader(key)
                    for (v in values) {
                        builder.addHeader(key, v)
                    }
                }

                client.newCall(builder.build()).execute().use { resp ->
                    if (resp.code == 429) {
                        throw ReCaptchaException("reCaptcha Challenge requested", url)
                    }
                    val respBody = resp.body?.string() ?: ""
                    val latestUrl = resp.request.url.toString()
                    return Response(
                        resp.code,
                        resp.message,
                        resp.headers.toMultimap(),
                        respBody,
                        latestUrl
                    )
                }
            }
        })
        initialized = true
    }

    fun fetchHomeFeed(limit: Int = 8): List<FeedItem> {
        ensureInit()
        val fromKiosk = runCatching {
            val kiosk = ServiceList.YouTube.kioskList.defaultKioskExtractor
            kiosk.fetchPage()
            extractFeedItems(kiosk.initialPage.items, limit)
        }.getOrDefault(emptyList())
        if (fromKiosk.isNotEmpty()) return fromKiosk
        return searchVideos("trending music gaming tech", limit)
    }

    fun searchVideos(query: String, limit: Int = 8): List<FeedItem> {
        ensureInit()
        val q = query.trim().ifEmpty { "trending" }
        return runCatching {
            val extractor = ServiceList.YouTube.getSearchExtractor(q)
            extractor.fetchPage()
            extractFeedItems(extractor.initialPage.items, limit)
        }.getOrDefault(emptyList())
    }

    fun fetchShortsFeed(limit: Int = 12): List<FeedItem> {
        ensureInit()
        val queries = listOf("#shorts trending", "youtube shorts viral")
        for (q in queries) {
            val items = runCatching {
                val extractor = ServiceList.YouTube.getSearchExtractor(q)
                extractor.fetchPage()
                val raw = extractor.initialPage.items.filterIsInstance<StreamInfoItem>()
                val shortOnly = raw.filter { it.duration in 1..65 || it.url.contains("/shorts/") }
                val picked = if (shortOnly.isNotEmpty()) shortOnly else raw
                extractFeedItems(picked, limit)
            }.getOrDefault(emptyList())
            if (items.isNotEmpty()) return items
        }
        return emptyList()
    }

    fun resolveVideo(videoId: String): ResolvedVideo {
        ensureInit()
        val url = "https://www.youtube.com/watch?v=$videoId"
        val info = StreamInfo.getInfo(ServiceList.YouTube, url)

        val muxed = info.videoStreams
            .filter { it.isUrl && !it.content.isNullOrBlank() }
            .sortedWith(
                compareBy<org.schabi.newpipe.extractor.stream.VideoStream>(
                    { if (it.format?.mimeType?.contains("mp4", true) == true) 0 else 1 },
                    { if (it.height in 144..360) 0 else 1 },
                    { it.height }
                )
            )
            .firstOrNull()

        var chosenVideoUrl = muxed?.content
        var chosenAudioUrl: String? = null

        if (chosenVideoUrl.isNullOrBlank()) {
            val vOnly = info.videoOnlyStreams
                .filter { it.isUrl && !it.content.isNullOrBlank() }
                .sortedWith(
                    compareBy<org.schabi.newpipe.extractor.stream.VideoStream>(
                        { if (it.format?.mimeType?.contains("mp4", true) == true) 0 else 1 },
                        { if (it.height in 144..360) 0 else 1 },
                        { it.height }
                    )
                )
                .firstOrNull()
            val aOnly = info.audioStreams
                .filter { it.isUrl && !it.content.isNullOrBlank() }
                .sortedBy { it.averageBitrate }
                .firstOrNull()
            chosenVideoUrl = vOnly?.content
            chosenAudioUrl = aOnly?.content
        }

        if (chosenVideoUrl.isNullOrBlank()) {
            chosenVideoUrl = info.hlsUrl
        }
        require(!chosenVideoUrl.isNullOrBlank()) { "No playable stream URL for $videoId" }

        val related = extractFeedItems(info.relatedItems, 6)
        val desc = (info.description?.content ?: "")
            .replace(Regex("<[^>]+>"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(260)

        return ResolvedVideo(
            id = videoId,
            title = (info.name ?: "YouTube Video").take(52),
            channel = (info.uploaderName ?: "YouTube").take(28),
            durationSec = info.duration.coerceAtLeast(0L),
            views = formatCount(info.viewCount, "views"),
            likes = formatCount(info.likeCount, ""),
            description = desc,
            videoUrl = chosenVideoUrl,
            audioUrl = chosenAudioUrl,
            related = related
        )
    }

    fun fetchComments(videoId: String, limit: Int = 4): List<String> {
        ensureInit()
        return runCatching {
            val url = "https://www.youtube.com/watch?v=$videoId"
            val info = CommentsInfo.getInfo(ServiceList.YouTube, url)
            info.relatedItems.take(limit).mapNotNull { item ->
                val text = (item.commentText?.content ?: "")
                    .replace(Regex("<[^>]+>"), " ")
                    .replace(Regex("\\s+"), " ")
                    .trim()
                if (text.length > 2) {
                    val who = (item.uploaderName ?: "").take(16)
                    val line = if (who.isNotEmpty()) "$who: $text" else text
                    line.take(90)
                } else {
                    null
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun extractFeedItems(items: List<*>, limit: Int): List<FeedItem> {
        val seen = HashSet<String>()
        val out = ArrayList<FeedItem>(limit)
        for (raw in items) {
            if (out.size >= limit) break
            val item = raw as? StreamInfoItem ?: continue
            val vid = extractVideoId(item.url ?: "") ?: continue
            if (!seen.add(vid)) continue
            out.add(
                FeedItem(
                    id = vid,
                    title = (item.name ?: "YouTube Video").replace(Regex("\\s+"), " ").trim().take(48),
                    channel = (item.uploaderName ?: "YouTube").trim().take(24),
                    duration = formatDuration(item.duration)
                )
            )
        }
        return out
    }

    private fun extractVideoId(url: String): String? {
        val m = idPattern.matcher(url)
        return if (m.find()) m.group(1) else null
    }

    private fun formatDuration(sec: Long): String {
        if (sec <= 0L) return ""
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%d:%02d", m, s)
    }

    private fun formatCount(n: Long, suffix: String): String {
        if (n <= 0L) return if (suffix.isEmpty()) "Like" else ""
        val base = when {
            n >= 1_000_000_000L -> String.format("%.1fB", n / 1_000_000_000.0)
            n >= 1_000_000L -> String.format("%.1fM", n / 1_000_000.0)
            n >= 1_000L -> String.format("%.1fK", n / 1_000.0)
            else -> n.toString()
        }
        return if (suffix.isEmpty()) base else "$base $suffix"
    }
}
