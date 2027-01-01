package club.touchtech.openmemeband.features

import android.content.Context
import club.touchtech.openmemeband.protocol.features.BandFilesFormat
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A download that can't be used; [why] is shown on the install card. */
class DownloadException(val why: String) : Exception(why)

/** Face files downloaded from the community store, cached in cacheDir/downloads. */
object Downloads {
    private const val DIR = "downloads"
    private const val PART = ".part"
    private const val KEEP = 5
    private const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
    private const val USER_AGENT = "OpenMemeBand"
    private const val STALE_PART_MS = 10L * 60 * 1000

    fun fileName(id: String, extension: String): String =
        id.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(64) + extension

    suspend fun fetch(
        context: Context,
        url: String,
        name: String,
        sha256: String?,
        followRedirects: Boolean,
        onProgress: (Float) -> Unit,
    ): ByteArray = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, DIR).apply { mkdirs() }
        val target = File(dir, name)
        val now = System.currentTimeMillis()
        dir.listFiles { f -> f.name.endsWith(PART) && now - f.lastModified() > STALE_PART_MS }?.forEach { it.delete() }
        if (sha256 != null && target.isFile && target.length() > 0 && target.inputStream().use { sha256(it, null) }.equals(sha256, ignoreCase = true)) {
            target.setLastModified(System.currentTimeMillis())
            onProgress(1f)
            return@withContext target.readBytes()
        }
        val part = File.createTempFile(name.take(48) + ".", PART, dir)
        try {
            val hash = download(url, part, followRedirects, onProgress)
            if (part.length() == 0L) throw DownloadException("The downloaded file was empty")
            if (sha256 != null && !hash.equals(sha256, ignoreCase = true)) throw DownloadException("The download didn't match its checksum")
            ensureActive()
            if (!part.renameTo(target)) throw IOException("Couldn't save the download")
        } finally {
            part.delete()
        }
        prune(dir, target)
        target.readBytes()
    }

    private suspend fun download(url: String, to: File, followRedirects: Boolean, onProgress: (Float) -> Unit): String = coroutineScope {
        val conn = URL(url).openConnection() as HttpURLConnection
        val closer = launch {
            try {
                awaitCancellation()
            } finally {
                conn.disconnect()
            }
        }
        try {
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.instanceFollowRedirects = followRedirects
            conn.setRequestProperty("User-Agent", USER_AGENT)
            if (conn.responseCode != HttpURLConnection.HTTP_OK) throw DownloadException("Download failed (HTTP ${conn.responseCode})")
            val total = conn.contentLengthLong
            if (total > BandFilesFormat.MAX_BYTES) throw DownloadException("File is too big for the band")
            var size = 0L
            conn.inputStream.use { input ->
                to.outputStream().use { out ->
                    sha256(input) { buf, n ->
                        ensureActive()
                        size += n
                        if (size > BandFilesFormat.MAX_BYTES) throw DownloadException("File is too big for the band")
                        out.write(buf, 0, n)
                        if (total > 0) onProgress(size.toFloat() / total)
                    }
                }
            }
        } finally {
            closer.cancel()
            conn.disconnect()
        }
    }

    private fun prune(dir: File, keep: File) {
        val now = System.currentTimeMillis()
        dir.listFiles()?.filter { it != keep }?.sortedByDescending { it.lastModified() }
            ?.filterNot { it.name.endsWith(PART) }
            ?.filterIndexed { i, f -> i >= KEEP - 1 || now - f.lastModified() > MAX_AGE_MS }
            ?.forEach { it.delete() }
    }

    private fun sha256(input: InputStream, onChunk: ((ByteArray, Int) -> Unit)?): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(1 shl 16)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            digest.update(buf, 0, n)
            onChunk?.invoke(buf, n)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
