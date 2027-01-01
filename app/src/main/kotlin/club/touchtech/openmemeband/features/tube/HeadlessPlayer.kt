package club.touchtech.openmemeband.features.tube

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import java.io.ByteArrayOutputStream

class HeadlessPlayer(
    context: Context,
    private val canSendFrame: () -> Boolean,
    private val onJpegFrame: (ByteArray) -> Unit,
    private val onLog: (String) -> Unit
) {
    enum class FrameMode { PORTRAIT, SHORTS, FULLSCREEN }

    private val appCtx = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val readerThread = HandlerThread("BandTubeFrames").apply { start() }
    private val readerHandler = Handler(readerThread.looper)

    private var player: ExoPlayer? = null
    private var imageReader: ImageReader? = null

    @Volatile var mode: FrameMode = FrameMode.PORTRAIT
    @Volatile var fsRotate270: Boolean = false
    @Volatile var muted: Boolean = true
    @Volatile var streaming: Boolean = false
    @Volatile private var videoW: Int = 320
    @Volatile private var videoH: Int = 180
    @Volatile private var lastCaptureMs: Long = 0L

    private val dataSourceFactory = DefaultHttpDataSource.Factory()
        .setUserAgent("Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:128.0) Gecko/20100101 Firefox/128.0")
        .setAllowCrossProtocolRedirects(true)

    fun init() {
        main.post {
            if (player != null) return@post
            val attrs = AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.CONTENT_TYPE_MOVIE)
                .build()

            val exo = ExoPlayer.Builder(appCtx).build().apply {
                setAudioAttributes(attrs, false)
                setHandleAudioBecomingNoisy(false)
                volume = if (muted) 0f else 1f
                repeatMode = Player.REPEAT_MODE_ONE
                addListener(object : Player.Listener {
                    override fun onVideoSizeChanged(size: VideoSize) {
                        if (size.width > 0 && size.height > 0) {
                            videoW = size.width
                            videoH = size.height
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        onLog("ExoPlayer error: ${error.errorCodeName}")
                    }
                })
            }
            player = exo
            recreateReader(384, 384)
        }
    }

    private fun recreateReader(w: Int, h: Int) {
        imageReader?.close()
        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        reader.setOnImageAvailableListener({ r ->
            val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
            try {
                if (!streaming || !canSendFrame()) return@setOnImageAvailableListener
                val now = System.currentTimeMillis()
                if (now - lastCaptureMs < 110L) return@setOnImageAvailableListener
                lastCaptureMs = now

                val plane = img.planes[0]
                val buf = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * img.width
                val fullW = img.width + rowPadding / pixelStride
                val raw = Bitmap.createBitmap(fullW, img.height, Bitmap.Config.ARGB_8888)
                raw.copyPixelsFromBuffer(buf)
                val src = if (fullW != img.width) {
                    Bitmap.createBitmap(raw, 0, 0, img.width, img.height).also { raw.recycle() }
                } else {
                    raw
                }

                val jpeg = encodeForBand(src)
                src.recycle()
                if (jpeg != null) {
                    onJpegFrame(jpeg)
                }
            } catch (e: Exception) {
                onLog("Frame encode err: ${e.message}")
            } finally {
                img.close()
            }
        }, readerHandler)
        imageReader = reader
        player?.setVideoSurface(reader.surface)
    }

    private fun encodeForBand(src: Bitmap): ByteArray? {
        val (targetW, targetH, rotate) = when (mode) {
            FrameMode.PORTRAIT -> Triple(212, 120, false)
            FrameMode.SHORTS -> Triple(212, 376, false)
            FrameMode.FULLSCREEN -> Triple(376, 212, true)
        }

        val scale = maxOf(targetW.toFloat() / src.width, targetH.toFloat() / src.height)
        val cropW = (targetW / scale).toInt().coerceIn(1, src.width)
        val cropH = (targetH / scale).toInt().coerceIn(1, src.height)
        val cropX = ((src.width - cropW) / 2).coerceAtLeast(0)
        val cropY = ((src.height - cropH) / 2).coerceAtLeast(0)

        val cropped = Bitmap.createBitmap(src, cropX, cropY, cropW, cropH)
        var outBmp = Bitmap.createScaledBitmap(cropped, targetW, targetH, true)
        if (cropped !== src && cropped !== outBmp) cropped.recycle()

        if (rotate) {
            val deg = if (fsRotate270) 270f else 90f
            val m = Matrix().apply { postRotate(deg) }
            val rotated = Bitmap.createBitmap(outBmp, 0, 0, outBmp.width, outBmp.height, m, true)
            outBmp.recycle()
            outBmp = rotated
        }

        val qualities = if (mode == FrameMode.PORTRAIT) intArrayOf(34, 28, 22, 16) else intArrayOf(26, 20, 15, 11)
        var result: ByteArray? = null
        for (q in qualities) {
            val baos = ByteArrayOutputStream(6144)
            outBmp.compress(Bitmap.CompressFormat.JPEG, q, baos)
            val bytes = baos.toByteArray()
            result = bytes
            if (bytes.size <= 8200) break
        }
        outBmp.recycle()
        return result
    }

    fun playStream(videoUrl: String, audioUrl: String?, loop: Boolean) {
        main.post {
            val exo = player ?: return@post
            exo.repeatMode = if (loop) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
            if (audioUrl.isNullOrBlank()) {
                val src = ProgressiveMediaSource.Factory(dataSourceFactory)
                    .createMediaSource(MediaItem.fromUri(videoUrl))
                exo.setMediaSource(src)
            } else {
                val vSrc = ProgressiveMediaSource.Factory(dataSourceFactory)
                    .createMediaSource(MediaItem.fromUri(videoUrl))
                val aSrc = ProgressiveMediaSource.Factory(dataSourceFactory)
                    .createMediaSource(MediaItem.fromUri(audioUrl))
                exo.setMediaSource(MergingMediaSource(vSrc, aSrc))
            }
            exo.volume = if (muted) 0f else 1f
            exo.prepare()
            exo.playWhenReady = true
        }
    }

    fun togglePlayPause(): Boolean {
        var nowPlaying = false
        main.post {
            val exo = player ?: return@post
            if (exo.isPlaying) {
                exo.pause()
                nowPlaying = false
            } else {
                exo.play()
                nowPlaying = true
            }
        }
        return nowPlaying
    }

    fun setMutedState(isMuted: Boolean) {
        muted = isMuted
        main.post {
            player?.volume = if (isMuted) 0f else 1f
        }
    }

    fun seekBySeconds(deltaSec: Int) {
        main.post {
            val exo = player ?: return@post
            val dur = exo.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
            val target = (exo.currentPosition + deltaSec * 1000L).coerceIn(0L, dur)
            exo.seekTo(target)
        }
    }

    fun pause() {
        main.post { player?.pause() }
    }

    fun getPositionSnapshot(cb: (playing: Boolean, curSec: Long, durSec: Long) -> Unit) {
        main.post {
            val exo = player
            if (exo == null) {
                cb(false, 0L, 0L)
            } else {
                val cur = (exo.currentPosition / 1000L).coerceAtLeast(0L)
                val dur = if (exo.duration > 0L) exo.duration / 1000L else 0L
                cb(exo.isPlaying, cur, dur)
            }
        }
    }

    fun release() {
        streaming = false
        main.post {
            player?.release()
            player = null
            imageReader?.close()
            imageReader = null
        }
        readerThread.quitSafely()
    }
}
