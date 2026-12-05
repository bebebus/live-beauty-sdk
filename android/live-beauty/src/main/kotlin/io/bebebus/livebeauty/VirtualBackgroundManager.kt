package io.bebebus.livebeauty

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.media.ExifInterface
import android.opengl.GLES20.GL_CLAMP_TO_EDGE
import android.opengl.GLES20.GL_LINEAR
import android.opengl.GLES20.GL_TEXTURE0
import android.opengl.GLES20.GL_TEXTURE_2D
import android.opengl.GLES20.GL_TEXTURE_MAG_FILTER
import android.opengl.GLES20.GL_TEXTURE_MIN_FILTER
import android.opengl.GLES20.GL_TEXTURE_WRAP_S
import android.opengl.GLES20.GL_TEXTURE_WRAP_T
import android.opengl.GLES20.glActiveTexture
import android.opengl.GLES20.glBindTexture
import android.opengl.GLES20.glDeleteTextures
import android.opengl.GLES20.glGenTextures
import android.opengl.GLES20.glTexParameteri
import android.opengl.GLUtils
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * Android 直播虚拟背景纹理管理器（内置 4 套静态影棚背景 + 1 套动态极光流光预设 + 相册自定义图片 + 本地静音循环 MP4 视频）：
 * - 后台单线程解码/绘制，GL 线程非阻塞消费上传与释放；
 * - 动态视频预设（`custom_video`）通过 [VideoBackgroundPlayer] 硬解到 OES 并翻转为标准顶向下 2D 纹理；
 * - 配合 `live-beauty-sdk v3.6.0` 的 MODNet 软 Alpha、YCbCr 绿幕抠像与 Light Wrap 边缘光融合着色器实现影棚级背景替换。
 */
internal class VirtualBackgroundManager {

    data class Spec(
        val preset: String,
        val customPath: String,
    ) {
        val isActive: Boolean
            get() = preset != PRESET_NONE &&
                (preset != PRESET_CUSTOM && preset != PRESET_CUSTOM_VIDEO || customPath.isNotBlank())
    }

    private class ReadyBitmap(
        val generation: Int,
        val spec: Spec,
        val bitmap: Bitmap?,
        val subImageUpdate: Boolean = false,
    )

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "livebeauty-vbg").apply { isDaemon = true }
    }
    private val videoPlayer = VideoBackgroundPlayer()
    private val generation = AtomicInteger(0)
    private val publishLock = Any()
    private val ready = AtomicReference<ReadyBitmap?>(null)
    private val animInFlight = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    private var requestedSpec = Spec(PRESET_NONE, "")
    private var loadedSpec = Spec(PRESET_NONE, "")
    private var ownedTexW: Int = 0
    private var ownedTexH: Int = 0
    private var lastAuroraScheduleMs: Long = Long.MIN_VALUE
    var glTextureId: Int = 0
        private set
    var textureAspect: Float = 9f / 16f
        private set

    val hasActiveResources: Boolean
        get() = glTextureId != 0 || requestedSpec.isActive || ready.get() != null || videoPlayer.hasActiveResources

    private fun publishReady(item: ReadyBitmap) = synchronized(publishLock) {
        if (closed.get() || generation.get() != item.generation) {
            item.bitmap?.recycle()
        } else {
            ready.getAndSet(item)?.bitmap?.recycle()
        }
    }

    private fun invalidatePending(): Int = synchronized(publishLock) {
        val next = generation.incrementAndGet()
        ready.getAndSet(null)?.bitmap?.recycle()
        next
    }

    /**
     * GL 线程调用：若配置变化则异步加载新背景，并在就绪时切换或刷新 GL 纹理。
     * 返回 `true` 表示纹理或激活状态发生变化，调用方需刷新 `setVirtualBackgroundTexture`。
     */
    fun sync(
        preset: String,
        customPath: String,
        customVideoPath: String = "",
        nowMs: Long = 0L,
    ): Boolean {
        val normPreset = if (preset in VALID_PRESETS) preset else PRESET_NONE
        val normPath = when (normPreset) {
            PRESET_CUSTOM -> customPath.trim()
            PRESET_CUSTOM_VIDEO -> customVideoPath.trim()
            else -> ""
        }
        val target = Spec(normPreset, normPath)

        if (!target.isActive) {
            val had = glTextureId != 0 || requestedSpec.isActive
            requestedSpec = target
            loadedSpec = target
            lastAuroraScheduleMs = Long.MIN_VALUE
            invalidatePending()
            videoPlayer.release(contextAlive = true)
            deleteTexture()
            return had
        }

        if (normPreset == PRESET_CUSTOM_VIDEO) {
            if (requestedSpec.preset != PRESET_CUSTOM_VIDEO) {
                invalidatePending()
                deleteTexture()
            }
            requestedSpec = target
            loadedSpec = target
            val updated = videoPlayer.syncAndUpdateOnGlThread(normPath)
            val prevTex = glTextureId
            glTextureId = videoPlayer.glTextureId
            textureAspect = videoPlayer.textureAspect
            return updated || glTextureId != prevTex
        } else if (requestedSpec.preset == PRESET_CUSTOM_VIDEO) {
            videoPlayer.release(contextAlive = true)
            glTextureId = 0
        }

        if (target != requestedSpec) {
            requestedSpec = target
            lastAuroraScheduleMs = nowMs
            val gen = invalidatePending()
            if (!closed.get()) {
                try {
                    worker.execute {
                        val bmp = try {
                            buildBitmap(target, phaseRad = (nowMs * 0.0018f))
                        } catch (_: Throwable) {
                            null
                        }
                        publishReady(ReadyBitmap(gen, target, bmp, subImageUpdate = false))
                    }
                } catch (_: RejectedExecutionException) {
                }
            }
        } else if (normPreset == PRESET_AURORA_MOTION && loadedSpec == target && glTextureId != 0) {
            if (!closed.get() && nowMs > 0L && (lastAuroraScheduleMs == Long.MIN_VALUE || nowMs - lastAuroraScheduleMs >= 60L) &&
                animInFlight.compareAndSet(false, true)
            ) {
                lastAuroraScheduleMs = nowMs
                val gen = generation.get()
                val phase = (nowMs % 62_832L).toFloat() * 0.0016f
                try {
                    worker.execute {
                        try {
                            val bmp = renderProceduralPreset(PRESET_AURORA_MOTION, PRESET_WIDTH, PRESET_HEIGHT, phase)
                            publishReady(ReadyBitmap(gen, target, bmp, subImageUpdate = true))
                        } catch (_: Throwable) {
                        } finally {
                            animInFlight.set(false)
                        }
                    }
                } catch (_: RejectedExecutionException) {
                    animInFlight.set(false)
                }
            }
        }

        val item = ready.getAndSet(null) ?: return false
        if (item.generation != generation.get()) {
            item.bitmap?.recycle()
            return false
        }
        val bmp = item.bitmap ?: return false
        return try {
            if (item.subImageUpdate && glTextureId != 0 && bmp.width == ownedTexW && bmp.height == ownedTexH) {
                glActiveTexture(GL_TEXTURE0)
                glBindTexture(GL_TEXTURE_2D, glTextureId)
                GLUtils.texSubImage2D(GL_TEXTURE_2D, 0, 0, 0, bmp)
                glBindTexture(GL_TEXTURE_2D, 0)
                // 返回 true 通知宿主刷新 C++ virtualBgGeneration，确保动态极光帧在 VIRTUAL_BLUR 模式下重算虚化缓存。
                shouldNotifyTextureChanged(subImageUpdated = true)
            } else {
                deleteTexture()
                glTextureId = uploadBitmap(bmp)
                ownedTexW = bmp.width
                ownedTexH = bmp.height
                textureAspect = bmp.width.toFloat() / max(1, bmp.height).toFloat()
                loadedSpec = item.spec
                true
            }
        } finally {
            bmp.recycle()
        }
    }

    fun release(contextAlive: Boolean) {
        invalidatePending()
        requestedSpec = Spec(PRESET_NONE, "")
        loadedSpec = Spec(PRESET_NONE, "")
        lastAuroraScheduleMs = Long.MIN_VALUE
        videoPlayer.release(contextAlive)
        if (contextAlive) {
            deleteTexture()
        } else {
            glTextureId = 0
            ownedTexW = 0
            ownedTexH = 0
        }
    }

    internal val isClosed: Boolean get() = closed.get()

    /** v3.10.3 (#20): 非阻塞向后台视频解码线程发送中断停止信号，不阻塞主线程。 */
    fun requestStop() {
        videoPlayer.requestStop()
    }

    fun close(contextAlive: Boolean) {
        synchronized(publishLock) {
            closed.set(true)
            generation.incrementAndGet()
            ready.getAndSet(null)?.bitmap?.recycle()
        }
        release(contextAlive)
        worker.shutdown()
    }

    private fun deleteTexture() {
        if (glTextureId != 0 && ownedTexW > 0) {
            glDeleteTextures(1, intArrayOf(glTextureId), 0)
        }
        glTextureId = 0
        ownedTexW = 0
        ownedTexH = 0
    }

    private fun uploadBitmap(bitmap: Bitmap): Int {
        val ids = IntArray(1)
        glGenTextures(1, ids, 0)
        val tex = ids[0]
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GL_TEXTURE_2D, tex)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GL_TEXTURE_2D, 0, bitmap, 0)
        glBindTexture(GL_TEXTURE_2D, 0)
        return tex
    }

    private fun buildBitmap(spec: Spec, phaseRad: Float = 0f): Bitmap? {
        if (spec.preset == PRESET_CUSTOM) {
            return decodeSafeFile(spec.customPath)
        }
        return renderProceduralPreset(spec.preset, PRESET_WIDTH, PRESET_HEIGHT, phaseRad)
    }

    companion object {
        const val PRESET_NONE = "none"
        const val PRESET_STUDIO_WARM = "studio_warm"
        const val PRESET_CYBER_NEON = "cyber_neon"
        const val PRESET_CREAM_ROOM = "cream_room"
        const val PRESET_MINIMAL_SLATE = "minimal_slate"
        const val PRESET_AURORA_MOTION = "aurora_motion"
        const val PRESET_CUSTOM = "custom"
        const val PRESET_CUSTOM_VIDEO = "custom_video"

        val VALID_PRESETS = setOf(
            PRESET_NONE,
            PRESET_STUDIO_WARM,
            PRESET_CYBER_NEON,
            PRESET_CREAM_ROOM,
            PRESET_MINIMAL_SLATE,
            PRESET_AURORA_MOTION,
            PRESET_CUSTOM,
            PRESET_CUSTOM_VIDEO,
        )

        private const val PRESET_WIDTH = 540
        private const val PRESET_HEIGHT = 960
        private const val MAX_CUSTOM_SIDE = 1080

        internal fun computeInSampleSize(srcW: Int, srcH: Int, maxSide: Int = MAX_CUSTOM_SIDE): Int {
            var sample = 1
            var longEdge = max(srcW, srcH)
            while (longEdge / 2 >= maxSide) {
                sample *= 2
                longEdge /= 2
            }
            return sample.coerceAtLeast(1)
        }

        internal fun shouldNotifyTextureChanged(subImageUpdated: Boolean): Boolean = subImageUpdated

        /**
         * 将 JPEG EXIF 方向标签映射为 `(postRotateDegrees, postScaleX, postScaleY)`。
         * 变换顺序：先旋转 `postRotateDegrees`，再缩放 `(postScaleX, postScaleY)`。
         */
        internal fun exifRotationAndFlip(orientation: Int): Triple<Float, Float, Float> = when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> Triple(0f, -1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> Triple(180f, 1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> Triple(180f, -1f, 1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> Triple(90f, -1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_90 -> Triple(90f, 1f, 1f)
            ExifInterface.ORIENTATION_TRANSVERSE -> Triple(270f, -1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_270 -> Triple(270f, 1f, 1f)
            else -> Triple(0f, 1f, 1f)
        }

        private fun decodeSafeFile(path: String): Bitmap? {
            val file = File(path)
            if (!file.isFile || !file.canRead()) return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val opts = BitmapFactory.Options().apply {
                inSampleSize = computeInSampleSize(bounds.outWidth, bounds.outHeight)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = BitmapFactory.decodeFile(path, opts) ?: return null
            val orientation = try {
                ExifInterface(path).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            } catch (_: Throwable) {
                ExifInterface.ORIENTATION_NORMAL
            }
            val (deg, sx, sy) = exifRotationAndFlip(orientation)
            if (deg == 0f && sx == 1f && sy == 1f) return decoded
            return try {
                val matrix = Matrix().apply {
                    if (deg != 0f) postRotate(deg)
                    if (sx != 1f || sy != 1f) postScale(sx, sy)
                }
                val oriented = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
                if (oriented !== decoded) decoded.recycle()
                oriented
            } catch (_: Throwable) {
                decoded
            }
        }

        internal fun renderProceduralPreset(preset: String, w: Int, h: Int, phaseRad: Float = 0f): Bitmap {
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            val wf = w.toFloat()
            val hf = h.toFloat()

            when (preset) {
                PRESET_AURORA_MOTION -> {
                    paint.shader = LinearGradient(
                        0f, 0f, wf * 0.6f, hf,
                        intArrayOf(Color.rgb(10, 18, 38), Color.rgb(18, 36, 58), Color.rgb(14, 14, 30)),
                        floatArrayOf(0f, 0.52f, 1f),
                        Shader.TileMode.CLAMP,
                    )
                    canvas.drawRect(0f, 0f, wf, hf, paint)
                    val ox0 = wf * (0.28f + 0.16f * sin(phaseRad))
                    val oy0 = hf * (0.26f + 0.08f * cos(phaseRad * 0.8f))
                    val ox1 = wf * (0.74f + 0.14f * cos(phaseRad * 1.1f))
                    val oy1 = hf * (0.48f + 0.10f * sin(phaseRad * 0.9f))
                    val ox2 = wf * (0.46f + 0.18f * sin(phaseRad * 0.7f + 1.4f))
                    val oy2 = hf * (0.76f + 0.07f * cos(phaseRad * 1.2f))
                    drawSoftOrb(canvas, ox0, oy0, wf * 0.68f, Color.argb(150, 56, 232, 196))
                    drawSoftOrb(canvas, ox1, oy1, wf * 0.62f, Color.argb(145, 138, 92, 255))
                    drawSoftOrb(canvas, ox2, oy2, wf * 0.52f, Color.argb(120, 255, 112, 184))
                }
                PRESET_STUDIO_WARM -> {
                    paint.shader = LinearGradient(
                        0f, 0f, wf, hf,
                        intArrayOf(Color.rgb(42, 30, 28), Color.rgb(86, 56, 44), Color.rgb(28, 20, 22)),
                        floatArrayOf(0f, 0.55f, 1f),
                        Shader.TileMode.CLAMP,
                    )
                    canvas.drawRect(0f, 0f, wf, hf, paint)
                    drawSoftOrb(canvas, wf * 0.25f, hf * 0.26f, wf * 0.65f, Color.argb(145, 255, 198, 138))
                    drawSoftOrb(canvas, wf * 0.82f, hf * 0.62f, wf * 0.55f, Color.argb(110, 255, 146, 108))
                    drawSoftOrb(canvas, wf * 0.50f, hf * 0.88f, wf * 0.42f, Color.argb(75, 255, 226, 186))
                }
                PRESET_CYBER_NEON -> {
                    paint.shader = LinearGradient(
                        0f, 0f, wf, hf,
                        intArrayOf(Color.rgb(12, 16, 42), Color.rgb(34, 16, 62), Color.rgb(10, 26, 46)),
                        floatArrayOf(0f, 0.52f, 1f),
                        Shader.TileMode.CLAMP,
                    )
                    canvas.drawRect(0f, 0f, wf, hf, paint)
                    drawSoftOrb(canvas, wf * 0.18f, hf * 0.30f, wf * 0.62f, Color.argb(155, 255, 58, 168))
                    drawSoftOrb(canvas, wf * 0.85f, hf * 0.42f, wf * 0.58f, Color.argb(155, 42, 228, 255))
                    drawSoftOrb(canvas, wf * 0.48f, hf * 0.78f, wf * 0.46f, Color.argb(95, 132, 92, 255))
                }
                PRESET_CREAM_ROOM -> {
                    paint.shader = LinearGradient(
                        0f, 0f, 0f, hf,
                        intArrayOf(Color.rgb(245, 236, 226), Color.rgb(228, 214, 198), Color.rgb(198, 180, 164)),
                        floatArrayOf(0f, 0.62f, 1f),
                        Shader.TileMode.CLAMP,
                    )
                    canvas.drawRect(0f, 0f, wf, hf, paint)
                    drawSoftOrb(canvas, wf * 0.78f, hf * 0.22f, wf * 0.68f, Color.argb(135, 255, 248, 234))
                    drawSoftOrb(canvas, wf * 0.20f, hf * 0.68f, wf * 0.52f, Color.argb(95, 246, 214, 186))
                }
                else -> { // PRESET_MINIMAL_SLATE
                    paint.shader = LinearGradient(
                        0f, 0f, wf * 0.4f, hf,
                        intArrayOf(Color.rgb(30, 36, 48), Color.rgb(52, 62, 78), Color.rgb(24, 28, 38)),
                        floatArrayOf(0f, 0.50f, 1f),
                        Shader.TileMode.CLAMP,
                    )
                    canvas.drawRect(0f, 0f, wf, hf, paint)
                    drawSoftOrb(canvas, wf * 0.50f, hf * 0.34f, wf * 0.72f, Color.argb(90, 150, 184, 230))
                    drawSoftOrb(canvas, wf * 0.80f, hf * 0.80f, wf * 0.45f, Color.argb(65, 118, 146, 188))
                }
            }
            return bmp
        }

        private fun drawSoftOrb(canvas: Canvas, cx: Float, cy: Float, radius: Float, centerColor: Int) {
            val p = Paint(Paint.ANTI_ALIAS_FLAG)
            p.shader = RadialGradient(
                cx, cy, radius,
                intArrayOf(centerColor, Color.argb(0, Color.red(centerColor), Color.green(centerColor), Color.blue(centerColor))),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP,
            )
            canvas.drawCircle(cx, cy, radius, p)
        }
    }
}
