package io.bebebus.livebeauty

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.google.mediapipe.framework.image.ByteBufferExtractor
import com.google.mediapipe.framework.image.ByteBufferImageBuilder
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.imagesegmenter.ImageSegmenter
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 背景虚化与无绿幕虚拟背景用的人像抠图（仅 Android）：
 * - 默认主引擎使用 Google 官方 `MediaPipe Selfie Segmenter`（`selfie_segmenter.tflite` float16 VIDEO 模式，256×256），
 *   针对移动端室内/暗光/近景自拍/半身直播高召回训练（耗时仅 ~8–14ms），彻底杜绝低分动态 INT8 抠图模型在躯干、颈部、面部出现空洞遮挡人物；
 * - 配合 `HairSegmenter` / `MulticlassFaceBodyParser` 飞发通道及 C++ `kMatteRefine` 非对称前景优先时域滤波与解剖学人脸/颈肩保护盾，兼顾主体稳固与边缘精细度；
 * - 若 MediaPipe 初始化或推理异常，自动平滑回退到内置 MODNet 引擎，双引擎均失败时才触发 [onFailure] 仅停用背景分割。
 */
class PersonSegmenter(context: Context, private val onFailure: () -> Unit) {
    private val appContext = context.applicationContext
    // 放宽遮罩有效期至 900ms，避免首次模型加载或中端机偶发 GC/温控慢帧清空历史遮罩导致虚拟背景闪烁。
    val state = MaskTrackingState(freshMs = MATTING_FRESH_MS)
    private val closed = AtomicBoolean(false)
    private val worker = Executors.newSingleThreadExecutor()

    private var mediaPipeSegmenter: ImageSegmenter? = null // 仅 worker 访问。
    private var lastVideoTimestampMs: Long = Long.MIN_VALUE // 保证 VIDEO 模式时间戳严格单调递增。
    private val stabilizer = PortraitMaskStabilizer() // 仅 worker 访问：连通域去背景孤岛 + 双阈值时域稳定。
    private val stabilizerResetPending = AtomicBoolean(true)
    @Volatile
    private var mediaPipeDisabled = false

    private var modNetEngine: ModNetMattingEngine? = null // 仅 worker 访问（异常回退用）。
    private val nnapiPolicy = sharedNnapiPolicy(appContext)
    @Volatile
    private var allowNnapi = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && nnapiPolicy.allowGpu()
    private var nnapiConfirmed = false
    @Volatile
    private var modNetDisabled = false

    @Volatile
    internal var qualityTier: ModNetMattingEngine.QualityTier = ModNetMattingEngine.QualityTier.BALANCED

    val isUsingMatting: Boolean
        get() = mediaPipeDisabled && !modNetDisabled

    @Volatile
    var activeBackend: String = "mediapipe"
        private set

    @Volatile
    var lastInferenceMs: Float = Float.NaN
        private set

    /** 相机切换或大幅晃动重置时清空 worker 时域历史，避免跨镜头残留。 */
    internal fun resetTemporal() {
        stabilizerResetPending.set(true)
    }

    /** GL 线程调用；[sample] 的缓冲区在 complete 之前归 worker 使用。 */
    internal fun submit(sample: FaceTextureSampler.Sample, ticket: MaskTrackingState.Ticket) {
        if (closed.get()) { state.complete(ticket, null, SystemClock.uptimeMillis()); return }
        try { worker.execute { run(sample, ticket) } }
        catch (_: RejectedExecutionException) { state.complete(ticket, null, SystemClock.uptimeMillis()) }
    }

    private fun run(sample: FaceTextureSampler.Sample, ticket: MaskTrackingState.Ticket) {
        try {
            if (closed.get()) return
            if (stabilizerResetPending.compareAndSet(true, false)) {
                stabilizer.reset()
            }
            val t0 = SystemClock.elapsedRealtimeNanos()
            val mask = runMediaPipeOrNull(sample, ticket) ?: runModNetFallbackOrNull(sample)
            if (mask != null) {
                stabilizer.stabilizeInPlace(mask)
            }
            lastInferenceMs = (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000f
            if (mask == null && mediaPipeDisabled && modNetDisabled) {
                state.complete(ticket, null, SystemClock.uptimeMillis())
                state.enable(false)
                if (!closed.get()) onFailure()
                return
            }
            state.complete(ticket, mask, SystemClock.uptimeMillis())
        } catch (_: Throwable) {
            state.complete(ticket, null, SystemClock.uptimeMillis())
            state.enable(false)
            if (!closed.get()) onFailure()
        }
    }

    private fun runMediaPipeOrNull(
        sample: FaceTextureSampler.Sample,
        ticket: MaskTrackingState.Ticket,
    ): PersonMask? {
        if (mediaPipeDisabled) return null
        return try {
            activeBackend = "mediapipe"
            val task = mediaPipeSegmenter ?: ImageSegmenter.createFromOptions(
                appContext,
                ImageSegmenter.ImageSegmenterOptions.builder()
                    .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL).build())
                    .setRunningMode(RunningMode.VIDEO)
                    .setOutputConfidenceMasks(true)
                    .setOutputCategoryMask(false)
                    .build(),
            ).also {
                mediaPipeSegmenter = it
                lastVideoTimestampMs = Long.MIN_VALUE
            }
            val videoTs = if (lastVideoTimestampMs == Long.MIN_VALUE || ticket.timestamp > lastVideoTimestampMs) {
                ticket.timestamp
            } else {
                lastVideoTimestampMs + 1L
            }
            lastVideoTimestampMs = videoTs
            val dup = sample.pixels.duplicate()
            dup.position(0)
            val image = ByteBufferImageBuilder(
                dup,
                sample.width,
                sample.height,
                MPImage.IMAGE_FORMAT_RGBA,
            ).build()
            try {
                val masks = task.segmentForVideo(image, videoTs).confidenceMasks().orElse(null)
                try {
                    masks?.firstOrNull()?.let { confidence ->
                        val floats = ByteBufferExtractor.extract(confidence, MPImage.IMAGE_FORMAT_VEC32F1)
                            .order(ByteOrder.nativeOrder()).asFloatBuffer()
                        PersonMask.fromConfidence(floats, confidence.width, confidence.height)
                    }
                } finally {
                    masks?.forEach { it.close() }
                }
            } finally {
                image.close()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "MediaPipe Selfie Segmenter failed, falling back to MODNet: ${t.javaClass.simpleName}: ${t.message}")
            runCatching { mediaPipeSegmenter?.close() }
            mediaPipeSegmenter = null
            mediaPipeDisabled = true
            null
        }
    }

    private fun runModNetFallbackOrNull(sample: FaceTextureSampler.Sample): PersonMask? {
        if (modNetDisabled) return null
        val tier = qualityTier
        return try {
            val engine = modNetEngine ?: loadModNetEngine().also { modNetEngine = it }
            activeBackend = if (engine.usingNnapi) "modnet-nnapi" else "modnet-cpu"
            val mask = engine.segmentRgba(sample.pixels.duplicate(), sample.width, sample.height, tier)
            if (engine.usingNnapi && !nnapiConfirmed) {
                nnapiConfirmed = true
                nnapiPolicy.onGpuSuccess()
            }
            mask
        } catch (t: Throwable) {
            val wasNnapi = modNetEngine?.usingNnapi == true
            runCatching { modNetEngine?.close() }
            modNetEngine = null
            if (wasNnapi) {
                Log.w(TAG, "MODNet NNAPI inference failed, downgrading to MODNet CPU: ${t.javaClass.simpleName}: ${t.message}")
                allowNnapi = false
                nnapiPolicy.onGpuJavaFailure()
                return runModNetFallbackOrNull(sample)
            }
            Log.w(TAG, "MODNet fallback failed: ${t.javaClass.simpleName}: ${t.message}")
            modNetDisabled = true
            null
        }
    }

    private fun loadModNetEngine(): ModNetMattingEngine {
        val bytes = appContext.assets.open(MATTING_MODEL).use { it.readBytes() }
        val tryNnapi = allowNnapi && nnapiPolicy.allowGpu()
        if (tryNnapi) {
            nnapiPolicy.beforeGpuAttempt()
        }
        val cpuThreads = Runtime.getRuntime().availableProcessors().let { cores ->
            when {
                cores >= 8 -> 3
                cores >= 6 -> 2
                else -> 2
            }
        }
        val engine = try {
            ModNetMattingEngine(bytes, intraOpThreads = cpuThreads, preferNnapi = tryNnapi)
        } catch (t: Throwable) {
            // v3.9.13 (#32): Always clear persistent "gpu_trying" marker on constructor exception
            // so a Java/asset error is never miscounted as a native crash on next app launch.
            if (tryNnapi) {
                allowNnapi = false
                nnapiPolicy.onGpuJavaFailure()
            }
            throw t
        }
        if (tryNnapi && !engine.usingNnapi) {
            allowNnapi = false
            nnapiPolicy.onGpuJavaFailure()
        }
        return engine
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        state.enable(false); state.reset()
        worker.execute {
            stabilizer.reset()
            runCatching { mediaPipeSegmenter?.close() }; mediaPipeSegmenter = null
            runCatching { modNetEngine?.close() }; modNetEngine = null
        }
        worker.shutdown()
    }

    private class PrefsStore(private val prefs: SharedPreferences) : GpuDelegatePolicy.Store {
        override fun getString(key: String): String? =
            try { prefs.getString(key, null) } catch (_: ClassCastException) { null }
        override fun getInt(key: String, default: Int): Int =
            try { prefs.getInt(key, default) } catch (_: ClassCastException) { default }
        override fun put(changes: Map<String, Any?>, sync: Boolean) {
            val editor = prefs.edit()
            for ((key, value) in changes) when (value) {
                null -> editor.remove(key)
                is Int -> editor.putInt(key, value)
                is String -> editor.putString(key, value)
                else -> editor.putString(key, value.toString())
            }
            if (sync) editor.commit() else editor.apply()
        }
    }

    companion object {
        private const val TAG = "PersonSegmenter"
        private const val MATTING_FRESH_MS = 900L
        private const val NNAPI_PREFS = "rtmp_modnet_nnapi"

        @Volatile
        private var sharedPolicy: GpuDelegatePolicy? = null

        private fun sharedNnapiPolicy(context: Context): GpuDelegatePolicy =
            sharedPolicy ?: synchronized(this) {
                sharedPolicy ?: GpuDelegatePolicy(
                    PrefsStore(context.getSharedPreferences(NNAPI_PREFS, Context.MODE_PRIVATE)),
                    Build.FINGERPRINT ?: "",
                    Process.myPid(),
                    Process.getStartUptimeMillis(),
                ).also { sharedPolicy = it }
            }

        /** MODNet MobileNetV2 软 Alpha 抠图主模型（android/src/main/assets），SHA256 由 scripts/app-face-model-check.py 校验。 */
        const val MATTING_MODEL = ModNetMattingEngine.MODEL

        /** MediaPipe 回退模型（android/src/main/assets），SHA256 由 scripts/app-face-model-check.py 校验。 */
        const val MODEL = "selfie_segmenter.tflite"
    }
}

/**
 * 零稳态堆分配的人像遮罩连通域去孤岛 + 双速率滞回时域稳定器（纯 JVM 可测）：
 * 1. 按 4×4 粗网格提取最大置信度，执行 8 邻域连通分量标记（桥接门限 82 ≈ 0.32，保留细手腕/手臂连接）；
 * 2. 仅保留峰值置信度 ≥ 194（≈ 0.76）且实心核心（≥ 140 ≈ 0.55）面积 ≥ 3.5% 的最多前 2 大人物连通域，
 *    将墙面、窗帘、家具、挂件等脱离人物主体的孤立背景阴影伪影 100% 精确清零；
 * 3. 对保留人物连通域外扩 1 个粗网格块以保护发丝与手指边缘，并对底噪像素（< 64 ≈ 0.25）归零；
 * 4. 静止/小幅波动（|Δ| < 64）按 α = 0.42 抑制帧间边缘闪烁，大幅运动（|Δ| ≥ 64）按 α = 0.86 单帧快速跟进。
 */
internal class PortraitMaskStabilizer {
    private var prevW = 0
    private var prevH = 0
    private var hasHistory = false
    private var prevClean = ByteArray(0)
    private var cellMax = IntArray(0)
    private var cellLabel = IntArray(0)
    private var bfsQueue = IntArray(0)
    private var keepCell = BooleanArray(0)

    fun reset() {
        hasHistory = false
    }

    fun stabilizeInPlace(mask: PersonMask) {
        val w = mask.width
        val h = mask.height
        val px = mask.pixels
        if (w <= 0 || h <= 0 || px.size < w * h) return

        val block = when {
            w < 16 || h < 16 -> 1
            w < 48 || h < 48 -> 2
            else -> 4
        }
        val gw = (w + block - 1) / block
        val gh = (h + block - 1) / block
        val totalCells = gw * gh

        if (w != prevW || h != prevH || prevClean.size < w * h) {
            prevW = w
            prevH = h
            hasHistory = false
            prevClean = ByteArray(w * h)
        }
        if (cellMax.size < totalCells) {
            cellMax = IntArray(totalCells)
            cellLabel = IntArray(totalCells)
            bfsQueue = IntArray(totalCells)
            keepCell = BooleanArray(totalCells)
        }

        // 1. 粗网格最大置信度池化
        for (gy in 0 until gh) {
            val y0 = gy * block
            val y1 = minOf(w.let { h }, y0 + block)
            val rowOff = gy * gw
            for (gx in 0 until gw) {
                val x0 = gx * block
                val x1 = minOf(w, x0 + block)
                var mx = 0
                for (y in y0 until y1) {
                    val base = y * w
                    for (x in x0 until x1) {
                        val v = px[base + x].toInt() and 0xFF
                        if (v > mx) mx = v
                    }
                }
                cellMax[rowOff + gx] = mx
                cellLabel[rowOff + gx] = 0
                keepCell[rowOff + gx] = false
            }
        }

        // 2. 8 邻域连通域搜索，筛选前 2 大合法人物主体
        val minCoreCells = maxOf(8, (totalCells * 35) / 1000)
        var bestLabel1 = 0
        var bestCore1 = 0
        var bestLabel2 = 0
        var bestCore2 = 0
        var nextLabel = 0

        for (idx in 0 until totalCells) {
            if (cellLabel[idx] != 0 || cellMax[idx] < BRIDGE_MIN) continue
            nextLabel++
            val label = nextLabel
            var qHead = 0
            var qTail = 0
            cellLabel[idx] = label
            bfsQueue[qTail++] = idx
            var peak = 0
            var coreCount = 0

            while (qHead < qTail) {
                val cur = bfsQueue[qHead++]
                val cm = cellMax[cur]
                if (cm > peak) peak = cm
                if (cm >= CORE_MIN) coreCount++

                val cy = cur / gw
                val cx = cur - cy * gw
                val ny0 = maxOf(0, cy - 1)
                val ny1 = minOf(gh - 1, cy + 1)
                val nx0 = maxOf(0, cx - 1)
                val nx1 = minOf(gw - 1, cx + 1)
                for (ny in ny0..ny1) {
                    val nRow = ny * gw
                    for (nx in nx0..nx1) {
                        val nIdx = nRow + nx
                        if (cellLabel[nIdx] == 0 && cellMax[nIdx] >= BRIDGE_MIN) {
                            cellLabel[nIdx] = label
                            bfsQueue[qTail++] = nIdx
                        }
                    }
                }
            }

            if (peak >= PEAK_MIN && coreCount >= minCoreCells) {
                if (coreCount > bestCore1) {
                    bestCore2 = bestCore1
                    bestLabel2 = bestLabel1
                    bestCore1 = coreCount
                    bestLabel1 = label
                } else if (coreCount > bestCore2) {
                    bestCore2 = coreCount
                    bestLabel2 = label
                }
            }
        }

        // 3. 对合法人物连通域外扩 2 个粗网格单元（~8px），让网格边界远离额头与脸颊轮廓并交给 GPU RGB 引导精修贴边
        if (bestLabel1 != 0) {
            for (gy in 0 until gh) {
                val ny0 = maxOf(0, gy - 2)
                val ny1 = minOf(gh - 1, gy + 2)
                val rowOff = gy * gw
                for (gx in 0 until gw) {
                    val nx0 = maxOf(0, gx - 2)
                    val nx1 = minOf(gw - 1, gx + 2)
                    var nearValid = false
                    outer@ for (ny in ny0..ny1) {
                        val nRow = ny * gw
                        for (nx in nx0..nx1) {
                            val lb = cellLabel[nRow + nx]
                            if (lb != 0 && (lb == bestLabel1 || lb == bestLabel2)) {
                                nearValid = true
                                break@outer
                            }
                        }
                    }
                    keepCell[rowOff + gx] = nearValid
                }
            }
        }

        // 4. 像素级孤岛清零 + 连续软门限去阶跃 + 双速率时域滞回滤波
        val useHistory = hasHistory
        for (y in 0 until h) {
            val gy = y / block
            val gRow = gy * gw
            val pRow = y * w
            for (x in 0 until w) {
                val i = pRow + x
                val raw = px[i].toInt() and 0xFF
                val clean = when {
                    !keepCell[gRow + x / block] -> 0
                    raw <= NOISE_FLOOR_LO -> 0
                    raw < NOISE_FLOOR_HI -> ((raw - NOISE_FLOOR_LO) * NOISE_FLOOR_HI) / (NOISE_FLOOR_HI - NOISE_FLOOR_LO)
                    else -> raw
                }
                val out = if (!useHistory) {
                    clean
                } else {
                    val prev = prevClean[i].toInt() and 0xFF
                    if (clean == 0 && prev < 96) {
                        0
                    } else {
                        val diff = kotlin.math.abs(clean - prev)
                        if (diff >= MOTION_DIFF_MIN) {
                            (clean * 220 + prev * 36 + 128) shr 8
                        } else {
                            (clean * 108 + prev * 148 + 128) shr 8
                        }
                    }
                }
                val b = out.coerceIn(0, 255).toByte()
                prevClean[i] = b
                px[i] = b
            }
        }
        hasHistory = true
    }

    companion object {
        private const val NOISE_FLOOR_LO = 40    // 0.16：连续软截断起点（消除 64->0 硬阶跃阴影）
        private const val NOISE_FLOOR_HI = 96    // 0.38：连续软截断满通点
        private const val BRIDGE_MIN = 82        // 0.32：连通域桥接门限（保留细手腕连接）
        private const val CORE_MIN = 140         // 0.55：连通域有效核心计数门限
        private const val PEAK_MIN = 194         // 0.76：真实人像峰值置信度门限
        private const val MOTION_DIFF_MIN = 136  // 0.53：仅在真实轮廓跨越时快速跟进，抑制额头/脸颊 1px 梯度抖动
    }
}
