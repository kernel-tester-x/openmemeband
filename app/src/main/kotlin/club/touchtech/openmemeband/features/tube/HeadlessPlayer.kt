package club.touchtech.openmemeband.features.tube

import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Surface
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MergingMediaSource
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Headless ExoPlayer + offscreen OpenGL ES 2.0 (EGL14 PBuffer + SurfaceTexture OES) frame grabber.
 *
 * Uses GPU hardware YUV->RGBA conversion via `samplerExternalOES` instead of `ImageReader(RGBA_8888)`,
 * avoiding Qualcomm/MediaCodec YUV-buffer segfaults and garbled frames while cropping and rotating
 * directly into Mi Band 10 RAM-safe frame sizes (`144x81` portrait, `108x192` shorts/fullscreen).
 */
class HeadlessPlayer(
    context: Context,
    private val canSendFrame: () -> Boolean,
    private val onJpegFrame: (ByteArray) -> Unit,
    private val onLog: (String) -> Unit,
    private val onAllCandidatesFailed: (() -> Unit)? = null,
) {
    enum class FrameMode { PORTRAIT, SHORTS, FULLSCREEN }

    private val appCtx = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val glThread = HandlerThread("BandTubeGL").apply { start() }
    private val glHandler = Handler(glThread.looper)

    private var player: ExoPlayer? = null

    // Multi-candidate stream fallback state (accessed on main)
    private var activeCandidates: List<StreamCandidate> = emptyList()
    private var candidateIndex: Int = 0
    private var activeLoop: Boolean = false
    private var streamGeneration: Int = 0
    private var firstFrameWatchdog: Runnable? = null
    private var activeUsesAudio: Boolean = false
    @Volatile private var reachedReady: Boolean = false
    @Volatile private var emittedFrames: Int = 0

    // GL state (accessed strictly on glThread)
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var surfaceW = 0
    private var surfaceH = 0
    private var glProgram = 0
    private var oesTexId = 0
    private var posLoc = -1
    private var texLoc = -1
    private var stMatrixLoc = -1
    private var surfaceTexture: SurfaceTexture? = null
    private var videoSurface: Surface? = null
    private var pixelBuf: ByteBuffer? = null
    private var readBitmap: Bitmap? = null
    private val stMatrix = FloatArray(16)
    @Volatile private var hasFrame = false
    @Volatile private var loggedFirstFrame = false

    private val vertexBuf: FloatBuffer = ByteBuffer.allocateDirect(8 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(floatArrayOf(
                -1f, -1f,
                1f, -1f,
                -1f, 1f,
                1f, 1f,
            ))
            position(0)
        }

    private val texCoordBuf: FloatBuffer = ByteBuffer.allocateDirect(8 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()

    @Volatile var mode: FrameMode = FrameMode.PORTRAIT
    @Volatile var fsRotate270: Boolean = false
    @Volatile var muted: Boolean = true
    @Volatile var streaming: Boolean = false
    @Volatile var minIntervalPortraitMs: Long = 135L
    @Volatile var minIntervalFullMs: Long = 175L
    @Volatile var maxJpegBytesPortrait: Int = 3000
    @Volatile var maxJpegBytesFull: Int = 3400
    @Volatile private var videoW: Int = 320
    @Volatile private var videoH: Int = 180
    @Volatile private var lastCaptureMs: Long = 0L

    private fun userAgentFor(url: String): String = when {
        url.contains("c=IOS", ignoreCase = true) ->
            "com.google.ios.youtube/19.29.1 (iPhone16,2; U; CPU iOS 17_5_1 like Mac OS X)"
        url.contains("c=ANDROID", ignoreCase = true) ->
            "com.google.android.youtube/19.29.37 (Linux; U; Android 14)"
        else ->
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:128.0) Gecko/20100101 Firefox/128.0"
    }

    private fun mediaSourceFactoryFor(url: String): DefaultMediaSourceFactory {
        val ds = DefaultHttpDataSource.Factory()
            .setUserAgent(userAgentFor(url))
            .setConnectTimeoutMs(10_000)
            .setReadTimeoutMs(12_000)
            .setAllowCrossProtocolRedirects(true)
        return DefaultMediaSourceFactory(appCtx).setDataSourceFactory(ds)
    }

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

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_READY) {
                            reachedReady = true
                        }
                        val name = when (playbackState) {
                            Player.STATE_IDLE -> "IDLE"
                            Player.STATE_BUFFERING -> "BUFFERING"
                            Player.STATE_READY -> "READY"
                            Player.STATE_ENDED -> "ENDED"
                            else -> playbackState.toString()
                        }
                        onLog("Player state: $name")
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        val cause = error.cause?.message?.take(60) ?: ""
                        onLog("ExoPlayer error: ${error.errorCodeName} $cause".trim())
                        tryNextCandidate("error ${error.errorCodeName}")
                    }
                })
            }
            player = exo
            glHandler.post { initGlAndAttach() }
        }
    }

    /** Re-renders the most recent decoded frame immediately (e.g. after toggling Fullscreen or waking). */
    fun requestImmediateFrame() {
        lastCaptureMs = 0L
        glHandler.post {
            if (!hasFrame || !streaming || !canSendFrame()) return@post
            runCatching { renderAndEmitCurrentFrame() }.onFailure { onLog("Frame render err: ${it.message}") }
        }
    }

    private fun initGlAndAttach() {
        try {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            val version = IntArray(2)
            if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
                onLog("EGL init failed")
                return
            }

            val configAttribs = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_NONE,
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            if (!EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] <= 0) {
                onLog("EGL chooseConfig failed")
                return
            }
            eglConfig = configs[0]

            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (eglContext == EGL14.EGL_NO_CONTEXT) {
                onLog("EGL createContext failed")
                return
            }

            ensurePbufferSize(144, 81)

            glProgram = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
            posLoc = GLES20.glGetAttribLocation(glProgram, "aPos")
            texLoc = GLES20.glGetAttribLocation(glProgram, "aTex")
            stMatrixLoc = GLES20.glGetUniformLocation(glProgram, "uStMatrix")

            val tex = IntArray(1)
            GLES20.glGenTextures(1, tex, 0)
            oesTexId = tex[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            val st = SurfaceTexture(oesTexId)
            st.setDefaultBufferSize(320, 180)
            st.setOnFrameAvailableListener({ texture ->
                try {
                    texture.updateTexImage()
                    texture.getTransformMatrix(stMatrix)
                    hasFrame = true
                    if (!streaming || !canSendFrame()) return@setOnFrameAvailableListener
                    val minInterval = if (mode == FrameMode.PORTRAIT) minIntervalPortraitMs else minIntervalFullMs
                    val now = System.currentTimeMillis()
                    if (now - lastCaptureMs < minInterval) return@setOnFrameAvailableListener
                    lastCaptureMs = now
                    renderAndEmitCurrentFrame()
                } catch (e: Exception) {
                    onLog("Frame grab err: ${e.message}")
                }
            }, glHandler)

            val surf = Surface(st)
            surfaceTexture = st
            videoSurface = surf
            main.post { player?.setVideoSurface(surf) }
        } catch (e: Exception) {
            onLog("GL setup err: ${e.message}")
        }
    }

    private fun ensurePbufferSize(w: Int, h: Int) {
        if (eglSurface != EGL14.EGL_NO_SURFACE && surfaceW == w && surfaceH == h) return
        if (eglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(eglDisplay, eglSurface)
        }
        val pbAttribs = intArrayOf(
            EGL14.EGL_WIDTH, w,
            EGL14.EGL_HEIGHT, h,
            EGL14.EGL_NONE,
        )
        eglSurface = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pbAttribs, 0)
        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
        surfaceW = w
        surfaceH = h
        pixelBuf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        readBitmap?.recycle()
        readBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    }

    private fun renderAndEmitCurrentFrame() {
        val curMode = mode
        val (outW, outH) = when (curMode) {
            FrameMode.PORTRAIT -> 144 to 81
            FrameMode.SHORTS -> 108 to 192
            FrameMode.FULLSCREEN -> 108 to 192
        }
        ensurePbufferSize(outW, outH)

        // Compute center-crop UV window against the video's natural aspect ratio.
        val logicalW = if (curMode == FrameMode.FULLSCREEN) outH.toFloat() else outW.toFloat()
        val logicalH = if (curMode == FrameMode.FULLSCREEN) outW.toFloat() else outH.toFloat()
        val vidAspect = videoW.coerceAtLeast(1).toFloat() / videoH.coerceAtLeast(1).toFloat()
        val tgtAspect = logicalW / logicalH

        val halfU: Float
        val halfV: Float
        if (vidAspect > tgtAspect) {
            halfU = 0.5f * (tgtAspect / vidAspect)
            halfV = 0.5f
        } else {
            halfU = 0.5f
            halfV = 0.5f * (vidAspect / tgtAspect)
        }
        val u0 = 0.5f - halfU
        val u1 = 0.5f + halfU
        val v0 = 0.5f - halfV
        val v1 = 0.5f + halfV

        // Quad vertices: BL (-1,-1), BR (1,-1), TL (-1,1), TR (1,1).
        // Because glReadPixels reads bottom-up into a top-down Bitmap, ndcY = -1 becomes Bitmap top (y=0).
        val coords = when {
            curMode != FrameMode.FULLSCREEN -> floatArrayOf(
                u0, v1,  // BL -> top-left of video
                u1, v1,  // BR -> top-right of video
                u0, v0,  // TL -> bottom-left of video
                u1, v0,  // TR -> bottom-right of video
            )
            !fsRotate270 -> floatArrayOf(
                // 90° clockwise rotation onto 108x192 portrait screen
                u0, v0,  // BL (Bitmap top-left)     <- video bottom-left
                u0, v1,  // BR (Bitmap top-right)    <- video top-left
                u1, v0,  // TL (Bitmap bottom-left)  <- video bottom-right
                u1, v1,  // TR (Bitmap bottom-right) <- video top-right
            )
            else -> floatArrayOf(
                // 270° clockwise (90° CCW) rotation
                u1, v1,  // BL (Bitmap top-left)     <- video top-right
                u1, v0,  // BR (Bitmap top-right)    <- video bottom-right
                u0, v1,  // TL (Bitmap bottom-left)  <- video top-left
                u0, v0,  // TR (Bitmap bottom-right) <- video bottom-left
            )
        }
        texCoordBuf.clear()
        texCoordBuf.put(coords)
        texCoordBuf.position(0)

        GLES20.glViewport(0, 0, outW, outH)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        GLES20.glUseProgram(glProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES20.glUniformMatrix4fv(stMatrixLoc, 1, false, stMatrix, 0)

        GLES20.glEnableVertexAttribArray(posLoc)
        GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuf)
        GLES20.glEnableVertexAttribArray(texLoc)
        GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, 0, texCoordBuf)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        val buf = pixelBuf ?: return
        val bmp = readBitmap ?: return
        buf.clear()
        GLES20.glReadPixels(0, 0, outW, outH, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
        buf.rewind()
        bmp.copyPixelsFromBuffer(buf)

        val qualities = if (curMode == FrameMode.PORTRAIT) intArrayOf(34, 26, 20, 14) else intArrayOf(28, 22, 16, 12)
        val maxBytes = if (curMode == FrameMode.PORTRAIT) maxJpegBytesPortrait else maxJpegBytesFull
        var jpeg: ByteArray? = null
        for (q in qualities) {
            val baos = ByteArrayOutputStream(3072)
            bmp.compress(Bitmap.CompressFormat.JPEG, q, baos)
            val bytes = baos.toByteArray()
            jpeg = bytes
            if (bytes.size <= maxBytes) break
        }
        if (jpeg != null) {
            emittedFrames++
            if (!loggedFirstFrame) {
                loggedFirstFrame = true
                onLog("First frame ${outW}x${outH} (${jpeg.size} B)")
            }
            onJpegFrame(jpeg)
        }
    }

    /** Stops the current video and clears any cached GPU frame so old videos never leak into new ones. */
    fun stopAndClear() {
        hasFrame = false
        loggedFirstFrame = false
        reachedReady = false
        emittedFrames = 0
        activeUsesAudio = false
        lastCaptureMs = 0L
        main.post {
            streamGeneration++
            cancelWatchdog()
            activeCandidates = emptyList()
            candidateIndex = 0
            player?.stop()
            player?.clearMediaItems()
        }
    }

    fun playCandidates(candidates: List<StreamCandidate>, loop: Boolean) {
        if (candidates.isEmpty()) return
        hasFrame = false
        loggedFirstFrame = false
        reachedReady = false
        emittedFrames = 0
        lastCaptureMs = 0L
        main.post {
            streamGeneration++
            cancelWatchdog()
            activeCandidates = candidates
            candidateIndex = 0
            activeLoop = loop
            startCandidate(0, streamGeneration)
        }
    }

    fun playStream(videoUrl: String, audioUrl: String?, loop: Boolean) {
        playCandidates(listOf(StreamCandidate(videoUrl, audioUrl, "primary")), loop)
    }

    private fun startCandidate(idx: Int, gen: Int, seekPosMs: Long = 0L) {
        val exo = player ?: return
        val cand = activeCandidates.getOrNull(idx) ?: return
        hasFrame = false
        loggedFirstFrame = false
        reachedReady = false
        emittedFrames = 0
        lastCaptureMs = 0L
        val useAudio = !muted && !cand.audioUrl.isNullOrBlank()
        activeUsesAudio = useAudio
        val modeNote = if (!useAudio && !cand.audioUrl.isNullOrBlank()) " (video-direct)" else ""
        onLog("Stream [${idx + 1}/${activeCandidates.size}]: ${cand.label}$modeNote")
        exo.repeatMode = if (activeLoop) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        val vFactory = mediaSourceFactoryFor(cand.videoUrl)
        if (!useAudio) {
            val src = vFactory.createMediaSource(MediaItem.fromUri(cand.videoUrl))
            exo.setMediaSource(src)
        } else {
            val vSrc = vFactory.createMediaSource(MediaItem.fromUri(cand.videoUrl))
            val aSrc = mediaSourceFactoryFor(cand.audioUrl!!).createMediaSource(MediaItem.fromUri(cand.audioUrl))
            exo.setMediaSource(MergingMediaSource(vSrc, aSrc))
        }
        exo.volume = if (muted) 0f else 1f
        exo.prepare()
        if (seekPosMs > 0L) {
            exo.seekTo(seekPosMs)
        }
        exo.playWhenReady = true
        exo.play()
        scheduleWatchdog(idx, gen)
    }

    private fun scheduleWatchdog(idx: Int, gen: Int) {
        cancelWatchdog()
        val r = Runnable {
            if (gen != streamGeneration || !streaming) return@Runnable
            val exo = player
            val playingIntent = exo != null && exo.playWhenReady
            val stuckBuffering = exo != null && exo.playbackState != Player.STATE_READY && emittedFrames <= 1
            val frozenAtFrame1 = playingIntent && emittedFrames <= 1
            if (!hasFrame) {
                tryNextCandidate("no frame after 6s")
            } else if (stuckBuffering) {
                tryNextCandidate("stuck buffering on frame 1")
            } else if (frozenAtFrame1) {
                tryNextCandidate("frozen at frame 1 (READY)")
            }
        }
        firstFrameWatchdog = r
        main.postDelayed(r, 6000L)
    }

    private fun cancelWatchdog() {
        firstFrameWatchdog?.let { main.removeCallbacks(it) }
        firstFrameWatchdog = null
    }

    private fun tryNextCandidate(reason: String) {
        val nextIdx = candidateIndex + 1
        if (nextIdx >= activeCandidates.size) {
            onLog("All ${activeCandidates.size} stream candidates failed ($reason)")
            onAllCandidatesFailed?.invoke()
            return
        }
        candidateIndex = nextIdx
        onLog("Fallback -> #${nextIdx + 1} ($reason)")
        startCandidate(nextIdx, streamGeneration)
    }

    fun play() {
        main.post {
            val exo = player ?: return@post
            if (exo.playbackState == Player.STATE_IDLE && exo.mediaItemCount > 0) {
                exo.prepare()
            }
            exo.playWhenReady = true
            exo.play()
        }
    }

    fun togglePlayPause(onResult: (Boolean) -> Unit = {}) {
        main.post {
            val exo = player
            if (exo == null) {
                onResult(false)
                return@post
            }
            val shouldPlay = !exo.playWhenReady && !exo.isPlaying
            if (shouldPlay) {
                if (exo.playbackState == Player.STATE_IDLE && exo.mediaItemCount > 0) {
                    exo.prepare()
                }
                exo.playWhenReady = true
                exo.play()
            } else {
                exo.playWhenReady = false
                exo.pause()
            }
            onResult(shouldPlay)
        }
    }

    fun setMutedState(isMuted: Boolean) {
        muted = isMuted
        main.post {
            val exo = player ?: return@post
            exo.volume = if (isMuted) 0f else 1f
            val cand = activeCandidates.getOrNull(candidateIndex)
            if (!isMuted && !activeUsesAudio && cand != null && !cand.audioUrl.isNullOrBlank() && streaming) {
                val pos = exo.currentPosition.coerceAtLeast(0L)
                startCandidate(candidateIndex, streamGeneration, seekPosMs = pos)
            }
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
        main.post {
            cancelWatchdog()
            player?.playWhenReady = false
            player?.pause()
        }
    }

    fun getPositionSnapshot(cb: (playing: Boolean, curSec: Long, durSec: Long) -> Unit) {
        main.post {
            val exo = player
            if (exo == null) {
                cb(false, 0L, 0L)
            } else {
                val cur = (exo.currentPosition / 1000L).coerceAtLeast(0L)
                val dur = if (exo.duration > 0L) exo.duration / 1000L else 0L
                cb(exo.isPlaying || exo.playWhenReady, cur, dur)
            }
        }
    }

    fun release() {
        streaming = false
        main.post {
            cancelWatchdog()
            player?.setVideoSurface(null)
            player?.release()
            player = null
        }
        glHandler.post {
            videoSurface?.release()
            videoSurface = null
            surfaceTexture?.release()
            surfaceTexture = null
            readBitmap?.recycle()
            readBitmap = null
            if (glProgram != 0) {
                GLES20.glDeleteProgram(glProgram)
                glProgram = 0
            }
            if (oesTexId != 0) {
                GLES20.glDeleteTextures(1, intArrayOf(oesTexId), 0)
                oesTexId = 0
            }
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglTerminate(eglDisplay)
            }
            eglSurface = EGL14.EGL_NO_SURFACE
            eglContext = EGL14.EGL_NO_CONTEXT
            eglDisplay = EGL14.EGL_NO_DISPLAY
            glThread.quitSafely()
        }
    }

    private fun buildProgram(vsSrc: String, fsSrc: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vsSrc)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fsSrc)
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        return shader
    }

    companion object {
        private const val VERTEX_SHADER = """
            attribute vec2 aPos;
            attribute vec2 aTex;
            uniform mat4 uStMatrix;
            varying vec2 vTex;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vTex = (uStMatrix * vec4(aTex, 0.0, 1.0)).xy;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTex;
            uniform samplerExternalOES uTex;
            void main() {
                gl_FragColor = texture2D(uTex, vTex);
            }
        """
    }
}
