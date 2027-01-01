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
import org.schabi.newpipe.extractor.stream.VideoStream
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

data class FeedItem(
    val id: String,
    val title: String,
    val channel: String,
    val duration: String
)

data class StreamCandidate(
    val videoUrl: String,
    val audioUrl: String?,
    val label: String,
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
    val candidates: List<StreamCandidate>,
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
    private val numericEntityPattern = Regex("&#(x?[0-9A-Fa-f]+);")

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

    fun fetchShortsFeed(limit: Int = 16): List<FeedItem> {
        ensureInit()
        val queries = listOf("#shorts", "youtube shorts", "viral shorts")
        val seen = HashSet<String>()
        val shorts = ArrayList<FeedItem>(limit)
        val fallback = ArrayList<FeedItem>(limit)
        for (q in queries) {
            if (shorts.size >= limit) break
            runCatching {
                val extractor = ServiceList.YouTube.getSearchExtractor(q)
                extractor.fetchPage()
                val raw = extractor.initialPage.items.filterIsInstance<StreamInfoItem>()
                for (item in raw) {
                    val vid = extractVideoId(item.url ?: "") ?: continue
                    val isShort = item.duration in 1..90 || (item.url ?: "").contains("/shorts/")
                    val feedItem = FeedItem(
                        id = vid,
                        title = cleanForBand(item.name ?: "YouTube Short").ifEmpty { "YouTube Short" }.take(48),
                        channel = cleanForBand(item.uploaderName ?: "YouTube").ifEmpty { "YouTube" }.take(24),
                        duration = formatDuration(item.duration)
                    )
                    if (isShort) {
                        if (seen.add(vid) && shorts.size < limit) shorts.add(feedItem)
                    } else if (fallback.size < limit && fallback.none { it.id == vid }) {
                        fallback.add(feedItem)
                    }
                }
            }
        }
        return if (shorts.size >= 4) shorts else (shorts + fallback.filter { f -> shorts.none { it.id == f.id } }).take(limit)
    }

    private fun shortEdge(s: VideoStream): Int {
        val w = s.width
        val h = s.height
        return when {
            w > 0 && h > 0 -> minOf(w, h)
            h > 0 -> h
            w > 0 -> w
            else -> 360
        }
    }

    private fun codecRank(s: VideoStream): Int {
        val codec = s.codec ?: ""
        val mime = s.format?.mimeType ?: ""
        return when {
            codec.startsWith("avc", ignoreCase = true) -> 0
            mime.contains("mp4", ignoreCase = true) && !codec.startsWith("av01", ignoreCase = true) -> 1
            codec.startsWith("vp9", ignoreCase = true) || mime.contains("webm", ignoreCase = true) -> 2
            codec.startsWith("av01", ignoreCase = true) -> 3
            else -> 4
        }
    }

    private fun rankStreams(streams: List<VideoStream>): List<VideoStream> =
        streams
            .filter { it.isUrl && !it.content.isNullOrBlank() }
            .sortedWith(
                compareBy<VideoStream>(
                    { codecRank(it) },
                    { if (shortEdge(it) in 144..480) 0 else 1 },
                    { shortEdge(it) }
                )
            )

    fun resolveVideo(videoId: String): ResolvedVideo {
        ensureInit()
        val watchUrl = "https://www.youtube.com/watch?v=$videoId"
        val info = runCatching { StreamInfo.getInfo(ServiceList.YouTube, watchUrl) }
            .getOrElse { StreamInfo.getInfo(ServiceList.YouTube, "https://www.youtube.com/shorts/$videoId") }

        val candidates = ArrayList<StreamCandidate>(6)
        val seenKeys = HashSet<String>()
        fun addCandidate(vUrl: String?, aUrl: String?, label: String) {
            if (vUrl.isNullOrBlank()) return
            val key = "$vUrl|${aUrl.orEmpty()}"
            if (seenKeys.add(key) && candidates.size < 6) {
                candidates.add(StreamCandidate(vUrl, aUrl, label))
            }
        }

        val hls = info.hlsUrl
        val isLive = info.duration <= 0L
        if (isLive && !hls.isNullOrBlank()) {
            addCandidate(hls, null, "hls-live")
        }

        val rankedMuxed = rankStreams(info.videoStreams)
        rankedMuxed.take(2).forEachIndexed { idx, s ->
            addCandidate(s.content, null, "muxed#${idx + 1} ${shortEdge(s)}p")
        }

        val rankedVideoOnly = rankStreams(info.videoOnlyStreams)
        val bestAudio = info.audioStreams
            .filter { it.isUrl && !it.content.isNullOrBlank() }
            .sortedWith(
                compareBy(
                    { if (it.format?.mimeType?.contains("mp4", true) == true || it.format?.mimeType?.contains("m4a", true) == true) 0 else 1 },
                    { it.averageBitrate }
                )
            )
            .firstOrNull()

        val firstVOnly = rankedVideoOnly.firstOrNull()
        if (firstVOnly != null) {
            if (bestAudio != null) {
                addCandidate(firstVOnly.content, bestAudio.content, "av ${shortEdge(firstVOnly)}p")
            }
            addCandidate(firstVOnly.content, null, "video-only ${shortEdge(firstVOnly)}p")
        }
        val altVOnly = rankedVideoOnly.firstOrNull { it.content != firstVOnly?.content }
        if (altVOnly != null) {
            addCandidate(altVOnly.content, null, "alt-video ${shortEdge(altVOnly)}p")
        }

        if (!isLive && !hls.isNullOrBlank()) {
            addCandidate(hls, null, "hls")
        }

        require(candidates.isNotEmpty()) { "No playable stream URL for $videoId" }
        val primary = candidates.first()

        val related = extractFeedItems(info.relatedItems, 6)
        val desc = cleanForBand(info.description?.content ?: "").take(260)

        return ResolvedVideo(
            id = videoId,
            title = cleanForBand(info.name ?: "YouTube Video").ifEmpty { "YouTube Video" }.take(52),
            channel = cleanForBand(info.uploaderName ?: "YouTube").ifEmpty { "YouTube" }.take(28),
            durationSec = info.duration.coerceAtLeast(0L),
            views = formatCount(info.viewCount, "views"),
            likes = formatCount(info.likeCount, ""),
            description = desc,
            videoUrl = primary.videoUrl,
            audioUrl = primary.audioUrl,
            candidates = candidates,
            related = related
        )
    }

    fun fetchComments(videoId: String, limit: Int = 20): List<String> {
        ensureInit()
        return runCatching {
            val url = "https://www.youtube.com/watch?v=$videoId"
            val info = CommentsInfo.getInfo(ServiceList.YouTube, url)
            info.relatedItems.take(limit).mapNotNull { item ->
                val text = cleanForBand(item.commentText?.content ?: "")
                if (text.length > 1) {
                    val who = cleanForBand(item.uploaderName ?: "").take(18)
                    val line = if (who.isNotEmpty()) "$who: $text" else text
                    line.take(130)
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
                    title = cleanForBand(item.name ?: "YouTube Video").ifEmpty { "YouTube Video" }.take(48),
                    channel = cleanForBand(item.uploaderName ?: "YouTube").ifEmpty { "YouTube" }.take(24),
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
        val h = sec / 3600L
        val m = (sec % 3600L) / 60L
        val s = sec % 60L
        return if (h > 0L) String.format("%d:%02d:%02d", h, m, s)
        else String.format("%d:%02d", m, s)
    }

    private fun formatCount(n: Long, suffix: String): String {
        if (n < 0L) return if (suffix.isEmpty()) "Like" else ""
        val core = when {
            n >= 1_000_000_000L -> String.format("%.1fB", n / 1_000_000_000.0)
            n >= 1_000_000L -> String.format("%.1fM", n / 1_000_000.0)
            n >= 1_000L -> String.format("%.1fK", n / 1_000.0)
            else -> n.toString()
        }
        return if (suffix.isEmpty()) core else "$core $suffix"
    }

    private fun cleanForBand(raw: String): String {
        if (raw.isEmpty()) return ""
        val noTags = raw.replace(Regex("<[^>]*>"), " ")
        var s = noTags
            .replace("&amp;", "&")
            .replace("&apos;", "'")
            .replace("&#39;", "'")
            .replace("&quot;", "\"")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&nbsp;", " ")
        s = numericEntityPattern.replace(s) { m ->
            val token = m.groupValues[1]
            val code = if (token.startsWith("x", true)) token.drop(1).toIntOrNull(16) else token.toIntOrNull(10)
            if (code != null && code in 32..0xFFFF) code.toChar().toString() else ""
        }
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            val charCount = Character.charCount(cp)
            val skip = cp > 0xFFFF ||
                cp == 0xFE0E || cp == 0xFE0F || cp == 0x200D ||
                cp in 0x2600..0x27BF
            if (!skip) sb.appendCodePoint(cp)
            i += charCount
        }
        return sb.toString().replace(Regex("\\s+"), " ").trim()
    }
}
