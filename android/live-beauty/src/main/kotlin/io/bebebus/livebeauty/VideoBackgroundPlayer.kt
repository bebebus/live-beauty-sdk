package io.bebebus.livebeauty

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.opengl.GLES11Ext
import android.opengl.GLES20.*
import android.opengl.GLES30
import android.os.SystemClock
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 直播动态视频虚拟背景硬解循环播放器（`MediaExtractor` + `MediaCodec` -> `SurfaceTexture(OES)` -> 顶向下 `GL_TEXTURE_2D`）：
 * - 仅提取并解码视频轨，天然静音，绝不抢占直播麦克风或混音焦点；
 * - 自动按 `<= 1080p` 上限建立 2D FBO，并在渲染到 `glTextureId` 时将 OES 纵坐标翻转为标准顶向下 UV（与静态虚拟背景 `Bitmap` 一致）；
 * - 解码运行在独立守护线程，GL 线程每帧仅在 `frameAvailable` 置位时零拷贝 `updateTexImage()` + 单次全屏 OES 转绘。
 */
internal class VideoBackgroundPlayer {

    var glTextureId: Int = 0
        private set
    var textureAspect: Float = 9f / 16f
        private set

    val hasActiveResources: Boolean
        get() = glTextureId != 0 || oesTexId != 0 || fboId != 0 || activeSession != null ||
            activePath.isNotEmpty() || deferredOesDeletes.isNotEmpty()

    private var activePath: String = ""
    private var oesTexId: Int = 0
    private var fboId: Int = 0
    private var fboW: Int = 0
    private var fboH: Int = 0
    private var oesProgram: Int = 0
    private var attrPos: Int = -1
    private var attrUv: Int = -1
    private var uniTex: Int = -1
    private var uniMat: Int = -1

    // v3.9.11 (#9) + v3.9.13 (#26): Separate atomic surface release CLAIM (`surfaceClaimed`) from
    // COMPLETION (`surfaceReleasedDone`) so GL thread never deletes GL_TEXTURE_EXTERNAL_OES while the
    // decode thread is still inside Surface.release()/SurfaceTexture.release(). Any OES texture whose
    // decoder hung past the 250ms join window is queued in `deferredOesDeletes` and reclaimed once done.
    private class DecodeSession(
        val st: SurfaceTexture,
        val surface: Surface,
    ) {
        val stLock = Any()
        @Volatile var stReleased: Boolean = false
        val frameAvailable = AtomicBoolean(false)
        val stopFlag = AtomicBoolean(false)
        val surfaceClaimed = AtomicBoolean(false)
        val surfaceReleasedDone = AtomicBoolean(false)
        @Volatile var decodedW: Int = 540
        @Volatile var decodedH: Int = 960

        fun releaseSurfaceOnce() {
            if (!surfaceClaimed.compareAndSet(false, true)) return
            try {
                synchronized(stLock) {
                    stReleased = true
                    try { st.setOnFrameAvailableListener(null) } catch (_: Throwable) {}
                    try { surface.release() } catch (_: Throwable) {}
                    try { st.release() } catch (_: Throwable) {}
                }
            } finally {
                surfaceReleasedDone.set(true)
            }
        }
    }

    @Volatile private var activeSession: DecodeSession? = null
    @Volatile private var decodeThread: Thread? = null
    private val deferredOesDeletes = mutableListOf<Pair<DecodeSession, Int>>()
    private val stMatrix = FloatArray(16)

    private fun drainDeferredOesDeletes() {
        if (deferredOesDeletes.isEmpty()) return
        val iter = deferredOesDeletes.iterator()
        while (iter.hasNext()) {
            val (sess, texId) = iter.next()
            if (sess.surfaceReleasedDone.get()) {
                if (texId != 0) glDeleteTextures(1, intArrayOf(texId), 0)
                iter.remove()
            }
        }
    }

    // 顶向下 FBO 写入：y=-1（FBO 第 0 行，对应 vbgUv.y=0 顶部）采样 SurfaceTexture 的顶部 (v=1)。
    private val quadBuf: FloatBuffer = ByteBuffer.allocateDirect(16 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(
                floatArrayOf(
                    -1f, -1f, 0f, 1f,
                     1f, -1f, 1f, 1f,
                    -1f,  1f, 0f, 0f,
                     1f,  1f, 1f, 0f,
                ),
            )
            position(0)
        }

    /**
     * GL 线程每帧调用：同步目标视频路径，若解码器产出了新帧则更新 [glTextureId]。
     * @return 本帧纹理 ID 或内容是否发生更新。
     */
    fun syncAndUpdateOnGlThread(videoPath: String): Boolean {
        drainDeferredOesDeletes()
        val norm = videoPath.trim()
        if (norm.isEmpty()) {
            val had = glTextureId != 0 || activePath.isNotEmpty()
            release(contextAlive = true)
            return had
        }
        if (norm != activePath) {
            release(contextAlive = true)
            val file = File(norm)
            if (!file.isFile || !file.canRead()) {
                activePath = norm
                return false
            }
            activePath = norm
            if (!initGlSurfaceAndStartDecoder(norm)) {
                release(contextAlive = true)
                activePath = norm
                return false
            }
        }
        val session = activeSession ?: return false
        if (session.surfaceReleasedDone.get()) {
            // v3.9.13 (#26): Broken or audio-only file exited decode loop early; reclaim OES texture promptly.
            activeSession = null
            decodeThread = null
            if (oesTexId != 0) {
                glDeleteTextures(1, intArrayOf(oesTexId), 0)
                oesTexId = 0
            }
            return false
        }
        if (!session.frameAvailable.compareAndSet(true, false)) return false

        val prevFbo = IntArray(1)
        val prevVp = IntArray(4)
        val prevProgram = IntArray(1)
        val prevArrayBuf = IntArray(1)
        val prevActiveTex = IntArray(1)
        val prevTex2d = IntArray(1)
        val prevTexOes = IntArray(1)
        val prevVao = IntArray(1)
        val isEs3 = probeEs3Context()
        glGetIntegerv(GL_FRAMEBUFFER_BINDING, prevFbo, 0)
        glGetIntegerv(GL_VIEWPORT, prevVp, 0)
        glGetIntegerv(GL_CURRENT_PROGRAM, prevProgram, 0)
        glGetIntegerv(GL_ARRAY_BUFFER_BINDING, prevArrayBuf, 0)
        glGetIntegerv(GL_ACTIVE_TEXTURE, prevActiveTex, 0)
        glActiveTexture(GL_TEXTURE0)
        glGetIntegerv(GL_TEXTURE_BINDING_2D, prevTex2d, 0)
        glGetIntegerv(GLES11Ext.GL_TEXTURE_BINDING_EXTERNAL_OES, prevTexOes, 0)
        if (isEs3) {
            try { GLES30.glGetIntegerv(GLES30.GL_VERTEX_ARRAY_BINDING, prevVao, 0) } catch (_: Throwable) { prevVao[0] = 0 }
        }
        val prevBlend = glIsEnabled(GL_BLEND)
        val prevCull = glIsEnabled(GL_CULL_FACE)
        val prevScissor = glIsEnabled(GL_SCISSOR_TEST)
        val prevDepth = glIsEnabled(GL_DEPTH_TEST)

        return try {
            // v3.9.15 (#6): Serialize updateTexImage()/getTransformMatrix() with SurfaceTexture.release()
            // under session.stLock so background decoder teardown can never race GL texture consumption.
            synchronized(session.stLock) {
                if (session.stReleased || session.stopFlag.get()) return false
                session.st.updateTexImage()
                session.st.getTransformMatrix(stMatrix)
            }
            val (tw, th) = clampDimensions(session.decodedW, session.decodedH)
            ensureTargetFbo(tw, th)
            if (glTextureId == 0 || fboId == 0 || !ensureOesProgram()) return false

            glBindFramebuffer(GL_FRAMEBUFFER, fboId)
            glViewport(0, 0, fboW, fboH)
            glDisable(GL_BLEND)
            glDisable(GL_CULL_FACE)
            glDisable(GL_SCISSOR_TEST)
            glDisable(GL_DEPTH_TEST)
            // v3.10.2 (#15) + v3.10.3 (#11): Unbind host VAO & VBO before passing client-side FloatBuffer to glVertexAttribPointer.
            if (isEs3 && prevVao[0] != 0) {
                try { GLES30.glBindVertexArray(0) } catch (_: Throwable) {}
            }
            glBindBuffer(GL_ARRAY_BUFFER, 0)
            glUseProgram(oesProgram)

            quadBuf.position(0)
            glVertexAttribPointer(attrPos, 2, GL_FLOAT, false, 16, quadBuf)
            glEnableVertexAttribArray(attrPos)
            quadBuf.position(2)
            glVertexAttribPointer(attrUv, 2, GL_FLOAT, false, 16, quadBuf)
            glEnableVertexAttribArray(attrUv)

            glActiveTexture(GL_TEXTURE0)
            glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
            glUniform1i(uniTex, 0)
            glUniformMatrix4fv(uniMat, 1, false, stMatrix, 0)
            glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)

            glDisableVertexAttribArray(attrPos)
            glDisableVertexAttribArray(attrUv)

            textureAspect = fboW.toFloat() / max(1, fboH).toFloat()
            true
        } catch (_: Throwable) {
            false
        } finally {
            glBindBuffer(GL_ARRAY_BUFFER, prevArrayBuf[0])
            if (isEs3 && prevVao[0] != 0) {
                try { GLES30.glBindVertexArray(prevVao[0]) } catch (_: Throwable) {}
            }
            glUseProgram(prevProgram[0])
            glActiveTexture(GL_TEXTURE0)
            glBindTexture(GL_TEXTURE_2D, prevTex2d[0])
            glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, prevTexOes[0])
            glActiveTexture(if (prevActiveTex[0] >= GL_TEXTURE0) prevActiveTex[0] else GL_TEXTURE0)
            if (prevBlend) glEnable(GL_BLEND) else glDisable(GL_BLEND)
            if (prevCull) glEnable(GL_CULL_FACE) else glDisable(GL_CULL_FACE)
            if (prevScissor) glEnable(GL_SCISSOR_TEST) else glDisable(GL_SCISSOR_TEST)
            if (prevDepth) glEnable(GL_DEPTH_TEST) else glDisable(GL_DEPTH_TEST)
            glBindFramebuffer(GL_FRAMEBUFFER, prevFbo[0])
            glViewport(prevVp[0], prevVp[1], prevVp[2], prevVp[3])
        }
    }

    private fun initGlSurfaceAndStartDecoder(path: String): Boolean {
        val ids = IntArray(1)
        glGenTextures(1, ids, 0)
        oesTexId = ids[0]
        if (oesTexId == 0) return false
        val prevActiveTex = IntArray(1)
        val prevTexOes = IntArray(1)
        glGetIntegerv(GL_ACTIVE_TEXTURE, prevActiveTex, 0)
        glActiveTexture(GL_TEXTURE0)
        glGetIntegerv(GLES11Ext.GL_TEXTURE_BINDING_EXTERNAL_OES, prevTexOes, 0)
        glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
        glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, prevTexOes[0])
        glActiveTexture(if (prevActiveTex[0] >= GL_TEXTURE0) prevActiveTex[0] else GL_TEXTURE0)

        val st = SurfaceTexture(oesTexId)
        val sf = Surface(st)
        val session = DecodeSession(st, sf)
        st.setOnFrameAvailableListener { session.frameAvailable.set(true) }
        activeSession = session

        val thread = Thread({ runDecodeLoop(path, session) }, "livebeauty-vbg-video").apply {
            isDaemon = true
        }
        decodeThread = thread
        thread.start()
        return true
    }

    private fun runDecodeLoop(
        path: String,
        session: DecodeSession,
    ) {
        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        try {
            extractor = MediaExtractor()
            extractor.setDataSource(path)
            var videoTrack = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    videoTrack = i
                    format = fmt
                    break
                }
            }
            if (videoTrack < 0 || format == null) return
            extractor.selectTrack(videoTrack)

            val rawW = if (format.containsKey(MediaFormat.KEY_WIDTH)) format.getInteger(MediaFormat.KEY_WIDTH) else 540
            val rawH = if (format.containsKey(MediaFormat.KEY_HEIGHT)) format.getInteger(MediaFormat.KEY_HEIGHT) else 960
            val rot = if (format.containsKey(MediaFormat.KEY_ROTATION)) format.getInteger(MediaFormat.KEY_ROTATION) else 0
            if (rot == 90 || rot == 270) {
                session.decodedW = rawH.coerceAtLeast(16)
                session.decodedH = rawW.coerceAtLeast(16)
            } else {
                session.decodedW = rawW.coerceAtLeast(16)
                session.decodedH = rawH.coerceAtLeast(16)
            }

            val mime = format.getString(MediaFormat.KEY_MIME) ?: return
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, session.surface, null, 0)
            codec.start()

            val info = MediaCodec.BufferInfo()
            var inputEos = false
            var renderedFramesInPass = 0
            var anchorWallMs = SystemClock.uptimeMillis()
            var anchorPtsUs = -1L

            while (!session.stopFlag.get()) {
                if (!inputEos) {
                    val inIdx = codec.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        val sampleSize = if (inBuf != null) extractor.readSampleData(inBuf, 0) else -1
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEos = true
                        } else {
                            val ptsUs = extractor.sampleTime.coerceAtLeast(0L)
                            codec.queueInputBuffer(inIdx, 0, sampleSize, ptsUs, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, 10_000L)
                if (outIdx >= 0) {
                    val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    val render = info.size > 0
                    if (render) {
                        renderedFramesInPass++
                        if (anchorPtsUs < 0L || info.presentationTimeUs < anchorPtsUs) {
                            anchorPtsUs = info.presentationTimeUs
                            anchorWallMs = SystemClock.uptimeMillis()
                        } else {
                            val targetWallMs = anchorWallMs + (info.presentationTimeUs - anchorPtsUs) / 1000L
                            val sleepMs = (targetWallMs - SystemClock.uptimeMillis()).coerceIn(0L, 60L)
                            if (sleepMs > 2L && !session.stopFlag.get()) {
                                Thread.sleep(sleepMs)
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, render)
                    if (isEos) {
                        if (!shouldLoopOnEos(renderedFramesInPass, session.stopFlag.get())) break
                        extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                        codec.flush()
                        inputEos = false
                        renderedFramesInPass = 0
                        anchorPtsUs = -1L
                    }
                }
            }
        } catch (_: Throwable) {
        } finally {
            try { codec?.stop() } catch (_: Throwable) {}
            try { codec?.release() } catch (_: Throwable) {}
            try { extractor?.release() } catch (_: Throwable) {}
            // v3.9.12 (#23) + v3.9.13 (#26) + v3.9.15 (#6): Claim atomic surface release under stLock,
            // release Surface & SurfaceTexture, and mark surfaceReleasedDone=true AFTER both releases finish.
            session.releaseSurfaceOnce()
        }
    }

    private fun ensureTargetFbo(w: Int, h: Int) {
        if (glTextureId != 0 && fboId != 0 && fboW == w && fboH == h) return
        deleteTargetFbo()
        val texIds = IntArray(1)
        val fboIds = IntArray(1)
        glGenTextures(1, texIds, 0)
        glGenFramebuffers(1, fboIds, 0)
        glTextureId = texIds[0]
        fboId = fboIds[0]
        if (glTextureId == 0 || fboId == 0) {
            deleteTargetFbo()
            return
        }
        fboW = w
        fboH = h

        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GL_TEXTURE_2D, glTextureId)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, null)
        glBindFramebuffer(GL_FRAMEBUFFER, fboId)
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, glTextureId, 0)
        val status = glCheckFramebufferStatus(GL_FRAMEBUFFER)
        glBindTexture(GL_TEXTURE_2D, 0)
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        if (status != GL_FRAMEBUFFER_COMPLETE) {
            deleteTargetFbo()
        }
    }

    private fun ensureOesProgram(): Boolean {
        if (oesProgram != 0) return true
        val vs = compileShader(GL_VERTEX_SHADER, OES_VERT)
        if (vs == 0) return false
        val fs = compileShader(GL_FRAGMENT_SHADER, OES_FRAG)
        if (fs == 0) {
            glDeleteShader(vs)
            return false
        }
        val prog = glCreateProgram()
        glAttachShader(prog, vs)
        glAttachShader(prog, fs)
        glLinkProgram(prog)
        glDeleteShader(vs)
        glDeleteShader(fs)
        val status = IntArray(1)
        glGetProgramiv(prog, GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            glDeleteProgram(prog)
            return false
        }
        oesProgram = prog
        attrPos = glGetAttribLocation(prog, "aPosition")
        attrUv = glGetAttribLocation(prog, "aTextureCoord")
        uniTex = glGetUniformLocation(prog, "uTex")
        uniMat = glGetUniformLocation(prog, "uTexMatrix")
        return true
    }

    private fun compileShader(type: Int, src: String): Int {
        val s = glCreateShader(type)
        if (s == 0) return 0
        glShaderSource(s, src)
        glCompileShader(s)
        val ok = IntArray(1)
        glGetShaderiv(s, GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            glDeleteShader(s)
            return 0
        }
        return s
    }

    private fun deleteTargetFbo() {
        if (fboId != 0) glDeleteFramebuffers(1, intArrayOf(fboId), 0)
        if (glTextureId != 0) glDeleteTextures(1, intArrayOf(glTextureId), 0)
        fboId = 0
        glTextureId = 0
        fboW = 0
        fboH = 0
    }

    /** v3.10.3 (#20): 非阻塞发出停播信号（不 join），供主线程 onHostDetached 立即唤醒解码线程退出。 */
    fun requestStop() {
        activeSession?.stopFlag?.set(true)
        decodeThread?.interrupt()
    }

    fun release(contextAlive: Boolean) {
        val session = activeSession
        activeSession = null
        session?.stopFlag?.set(true)
        val thread = decodeThread
        decodeThread = null
        thread?.interrupt()
        if (thread != null) {
            val deadline = SystemClock.elapsedRealtime() + 250L
            var interrupted = false
            while (thread.isAlive) {
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0L) break
                try {
                    thread.join(remaining)
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            if (interrupted) Thread.currentThread().interrupt()
        }
        session?.frameAvailable?.set(false)
        activePath = ""

        if (session != null) {
            // v3.10.1 (#54): Guard against concurrent SurfaceTexture.release() on the decoder thread.
            synchronized(session.stLock) {
                if (!session.stReleased) {
                    try { session.st.setOnFrameAvailableListener(null) } catch (_: Throwable) {}
                }
            }
            // 仅在解码线程已彻底退出（MediaCodec 已 release）时由 GL 线程立即释放 Surface；
            // 若硬件解码线程仍在退出中，释放权留给 runDecodeLoop 的 finally。
            if (thread == null || !thread.isAlive) {
                session.releaseSurfaceOnce()
            }
        }

        if (contextAlive) {
            deleteTargetFbo()
            drainDeferredOesDeletes()
            if (oesTexId != 0) {
                if (session == null || session.surfaceReleasedDone.get()) {
                    glDeleteTextures(1, intArrayOf(oesTexId), 0)
                } else {
                    // v3.9.13 (#26): Decoder thread still winding down; defer OES delete until surfaceReleasedDone=true
                    // so we neither crash active SurfaceTexture nor leak the GL texture handle forever.
                    deferredOesDeletes.add(session to oesTexId)
                }
            }
            if (oesProgram != 0) glDeleteProgram(oesProgram)
        } else {
            deferredOesDeletes.clear()
        }
        oesTexId = 0
        oesProgram = 0
        fboId = 0
        glTextureId = 0
        fboW = 0
        fboH = 0
    }

    companion object {
        private const val MAX_VIDEO_LONG_EDGE = 1080

        /** 遇到 EOS 时仅在未停止且本轮至少解码渲染了 1 帧时允许循环，避免损坏/空视频死循环空转。 */
        internal fun shouldLoopOnEos(renderedFramesInPass: Int, stopRequested: Boolean): Boolean =
            !stopRequested && renderedFramesInPass > 0

        internal fun clampDimensions(srcW: Int, srcH: Int, maxEdge: Int = MAX_VIDEO_LONG_EDGE): Pair<Int, Int> {
            val w = srcW.coerceAtLeast(16)
            val h = srcH.coerceAtLeast(16)
            val longEdge = max(w, h)
            if (longEdge <= maxEdge) return (w and -2) to (h and -2)
            val scale = maxEdge.toFloat() / longEdge.toFloat()
            val cw = ((w * scale).roundToInt().coerceAtLeast(16)) and -2
            val ch = ((h * scale).roundToInt().coerceAtLeast(16)) and -2
            return cw to ch
        }

        private const val OES_VERT = """
            attribute vec2 aPosition;
            attribute vec2 aTextureCoord;
            uniform mat4 uTexMatrix;
            varying vec2 vUv;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
                vUv = (uTexMatrix * vec4(aTextureCoord, 0.0, 1.0)).xy;
            }
        """

        private const val OES_FRAG = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vUv;
            uniform samplerExternalOES uTex;
            void main() {
                gl_FragColor = texture2D(uTex, clamp(vUv, 0.0, 1.0));
            }
        """
    }
}
