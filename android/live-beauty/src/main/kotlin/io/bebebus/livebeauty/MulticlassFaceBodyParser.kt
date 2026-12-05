package io.bebebus.livebeauty

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Google MediaPipe `selfie_multiclass_256x256` (Apache-2.0, INT8 量化 4.68 MiB) 实时 6 分类语义分割引擎：
 * - 输入：`float32 [1, 256, 256, 3]` NHWC RGB `[0.0, 1.0]`；
 * - 输出：`float32 [1, 256, 256, 6]` NHWC logits（`0:bg, 1:hair, 2:body_skin, 3:face_skin, 4:clothes, 5:accessories`）；
 * - 一次推理同时产出 `128x128` 抗锯齿眼镜/麦克风/手掌遮挡掩码、发丝掩码与兜底人像掩码。
 */
internal class MulticlassFaceBodyParser(
    modelBytes: ByteArray,
    intraOpThreads: Int = DEFAULT_INTRA_OP_THREADS,
    preferNnapi: Boolean = false,
) : AutoCloseable {

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private val inputName: String
    private val outputName: String
    val usingNnapi: Boolean

    private val inputNhwc = FloatArray(INPUT_SIDE * INPUT_SIDE * 3)
    private val inputDirectBuf: ByteBuffer = ByteBuffer.allocateDirect(INPUT_SIDE * INPUT_SIDE * 3 * 4)
        .order(ByteOrder.nativeOrder())
    private val inputDirectFloatBuf: FloatBuffer = inputDirectBuf.asFloatBuffer()
    private val rawLogitsScratch = FloatArray(OUT_FLOATS)
    private var pinnedOutBuf: ByteBuffer? = null
    private var pinnedOutTensor: OnnxTensor? = null
    private var closed = false

    init {
        val threads = intraOpThreads.coerceIn(1, 4)
        var createdSession: OrtSession? = null
        var nnapiActive = false
        if (preferNnapi) {
            val nnapiOpts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(threads)
                setInterOpNumThreads(1)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            try {
                nnapiOpts.addNnapi()
                createdSession = env.createSession(modelBytes, nnapiOpts)
                nnapiActive = true
            } catch (_: Throwable) {
                createdSession = null
                nnapiActive = false
            } finally {
                nnapiOpts.close()
            }
        }
        if (createdSession == null) {
            val cpuOpts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(threads)
                setInterOpNumThreads(1)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            try {
                createdSession = env.createSession(modelBytes, cpuOpts)
            } finally {
                cpuOpts.close()
            }
        }
        session = createdSession
        usingNnapi = nnapiActive
        try {
            inputName = session.inputNames.firstOrNull()
                ?: throw IllegalStateException("Multiclass parser model has no inputs")
            outputName = session.outputNames.firstOrNull()
                ?: throw IllegalStateException("Multiclass parser model has no outputs")
        } catch (t: Throwable) {
            try { session.close() } catch (_: Throwable) {}
            throw t
        }
    }

    /**
     * 对顶向下 RGBA 采样缓冲做双线性重采样至 `256x256` NHWC 并执行推理，将 `256*256*6` logits 写入 [outLogits]。
     */
    fun inferLogitsNhwc6(
        rgba: ByteBuffer,
        width: Int,
        height: Int,
        outLogits: FloatArray = FloatArray(OUT_FLOATS),
    ): FloatArray {
        check(!closed) { "MulticlassFaceBodyParser is closed" }
        require(width > 0 && height > 0) { "invalid size: ${width}x${height}" }
        require(rgba.remaining() >= width * height * 4) {
            "RGBA buffer too small: remaining=${rgba.remaining()}, need=${width * height * 4}"
        }
        require(outLogits.size >= OUT_FLOATS) {
            "outLogits too small: ${outLogits.size} < $OUT_FLOATS"
        }

        val letterbox = computeLetterbox(width, height)
        fillLetterboxedNhwc01(rgba, width, height, letterbox, inputNhwc)
        inputDirectFloatBuf.clear()
        inputDirectFloatBuf.put(inputNhwc)
        inputDirectFloatBuf.rewind()
        val inputTensor = OnnxTensor.createTensor(
            env,
            inputDirectFloatBuf,
            longArrayOf(1L, INPUT_SIDE.toLong(), INPUT_SIDE.toLong(), 3L),
        )
        try {
            session.run(mapOf(inputName to inputTensor)).use { result ->
                val outTensor = result.get(outputName).orElseThrow {
                    IllegalStateException("Multiclass output missing '$outputName'")
                } as OnnxTensor
                val fb = outTensor.floatBuffer
                require(fb.remaining() >= OUT_FLOATS) {
                    "Unexpected multiclass output size: ${fb.remaining()}"
                }
                if (letterbox.isFullFrame) {
                    fb.get(outLogits, 0, OUT_FLOATS)
                } else {
                    fb.get(rawLogitsScratch, 0, OUT_FLOATS)
                    unletterboxLogits(rawLogitsScratch, letterbox, outLogits)
                }
                return outLogits
            }
        } finally {
            inputTensor.close()
        }
    }

    /**
     * v3.9.5 (cpuperf-6): 真正零分配直出路径（Pinned Output Tensor + 直接写入 Direct FloatBuffer）。
     * 通过 ORT `session.run(inputs, pinnedOutputs)` 让推理结果直接写入复用 direct [outDirectBuf]，
     * 消除每次 1.57MB ORT 输出分配与 786KB 中间数组拷贝，再交由 C++17 `nativeSubmitMulticlassLogitsDirect` 完成单次 2×2 降采样反信箱。
     */
    fun inferLogitsDirect(
        rgba: ByteBuffer,
        width: Int,
        height: Int,
        outDirectBuf: ByteBuffer,
    ): LetterboxRect {
        check(!closed) { "MulticlassFaceBodyParser is closed" }
        require(width > 0 && height > 0) { "invalid size: ${width}x${height}" }
        require(rgba.remaining() >= width * height * 4) {
            "RGBA buffer too small: remaining=${rgba.remaining()}, need=${width * height * 4}"
        }
        require(outDirectBuf.isDirect && outDirectBuf.capacity() >= OUT_FLOATS * 4) {
            "outDirectBuf must be direct and >= ${OUT_FLOATS * 4} bytes"
        }

        val letterbox = computeLetterbox(width, height)
        inputDirectFloatBuf.clear()
        fillLetterboxedNhwc01Direct(rgba, width, height, letterbox, inputDirectFloatBuf)
        inputDirectFloatBuf.rewind()
        val inputTensor = OnnxTensor.createTensor(
            env,
            inputDirectFloatBuf,
            longArrayOf(1L, INPUT_SIDE.toLong(), INPUT_SIDE.toLong(), 3L),
        )
        if (pinnedOutBuf !== outDirectBuf || pinnedOutTensor == null) {
            try { pinnedOutTensor?.close() } catch (_: Throwable) {}
            outDirectBuf.clear()
            outDirectBuf.order(ByteOrder.nativeOrder())
            val dstFb = outDirectBuf.asFloatBuffer()
            dstFb.limit(OUT_FLOATS)
            pinnedOutTensor = OnnxTensor.createTensor(
                env,
                dstFb,
                longArrayOf(1L, INPUT_SIDE.toLong(), INPUT_SIDE.toLong(), NUM_CLASSES.toLong()),
            )
            pinnedOutBuf = outDirectBuf
        }
        val pinnedOut = checkNotNull(pinnedOutTensor)
        try {
            session.run(mapOf(inputName to inputTensor), mapOf(outputName to pinnedOut)).use {
                outDirectBuf.position(0)
                outDirectBuf.limit(OUT_FLOATS * 4)
                return letterbox
            }
        } finally {
            inputTensor.close()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        try { pinnedOutTensor?.close() } catch (_: Throwable) {}
        pinnedOutTensor = null
        pinnedOutBuf = null
        session.close()
    }

    companion object {
        const val MODEL = "selfie_multiclass_256x256_int8.onnx"
        const val INPUT_SIDE = 256
        const val NUM_CLASSES = 6
        const val OUT_FLOATS = INPUT_SIDE * INPUT_SIDE * NUM_CLASSES
        private const val DEFAULT_INTRA_OP_THREADS = 2
        private const val LETTERBOX_PAD_GRAY = 0.5f

        internal data class LetterboxRect(
            val padX: Int,
            val padY: Int,
            val validW: Int,
            val validH: Int,
        ) {
            val isFullFrame: Boolean
                get() = padX == 0 && padY == 0 && validW == INPUT_SIDE && validH == INPUT_SIDE
        }

        internal fun computeLetterbox(srcW: Int, srcH: Int): LetterboxRect {
            if (srcW <= 0 || srcH <= 0 || srcW == srcH) {
                return LetterboxRect(0, 0, INPUT_SIDE, INPUT_SIDE)
            }
            val scale = INPUT_SIDE.toFloat() / maxOf(srcW, srcH).toFloat()
            val validW = (srcW * scale).roundToInt().coerceIn(1, INPUT_SIDE)
            val validH = (srcH * scale).roundToInt().coerceIn(1, INPUT_SIDE)
            val padX = (INPUT_SIDE - validW) / 2
            val padY = (INPUT_SIDE - validH) / 2
            return LetterboxRect(padX, padY, validW, validH)
        }

        /**
         * 保持原始宽高比做中性灰信箱缩放至 `256x256` NHWC，避免 9:16 竖屏人头被横向压缩 1.78× 导致头发概率大面积塌陷。
         */
        internal fun fillLetterboxedNhwc01(
            rgba: ByteBuffer,
            srcW: Int,
            srcH: Int,
            rect: LetterboxRect,
            outNhwc: FloatArray,
        ) {
            if (rect.isFullFrame) {
                fillNormalizedNhwc01(rgba, srcW, srcH, outNhwc)
                return
            }
            val basePos = rgba.position()
            val inv255 = 1f / 255f
            val scaleX = srcW.toFloat() / rect.validW.toFloat()
            val scaleY = srcH.toFloat() / rect.validH.toFloat()
            val maxX = srcW - 1
            val maxY = srcH - 1
            val endX = rect.padX + rect.validW
            val endY = rect.padY + rect.validH
            var dst = 0
            for (dy in 0 until INPUT_SIDE) {
                if (dy < rect.padY || dy >= endY) {
                    for (dx in 0 until INPUT_SIDE) {
                        outNhwc[dst++] = LETTERBOX_PAD_GRAY
                        outNhwc[dst++] = LETTERBOX_PAD_GRAY
                        outNhwc[dst++] = LETTERBOX_PAD_GRAY
                    }
                    continue
                }
                val fy = (((dy - rect.padY) + 0.5f) * scaleY - 0.5f).coerceIn(0f, maxY.toFloat())
                val y0 = fy.toInt()
                val y1 = if (y0 < maxY) y0 + 1 else maxY
                val wy = fy - y0
                val row0 = basePos + y0 * srcW * 4
                val row1 = basePos + y1 * srcW * 4
                for (dx in 0 until INPUT_SIDE) {
                    if (dx < rect.padX || dx >= endX) {
                        outNhwc[dst++] = LETTERBOX_PAD_GRAY
                        outNhwc[dst++] = LETTERBOX_PAD_GRAY
                        outNhwc[dst++] = LETTERBOX_PAD_GRAY
                        continue
                    }
                    val fx = (((dx - rect.padX) + 0.5f) * scaleX - 0.5f).coerceIn(0f, maxX.toFloat())
                    val x0 = fx.toInt()
                    val x1 = if (x0 < maxX) x0 + 1 else maxX
                    val wx = fx - x0

                    val o00 = row0 + x0 * 4
                    val o10 = row0 + x1 * 4
                    val o01 = row1 + x0 * 4
                    val o11 = row1 + x1 * 4

                    val w00 = (1f - wx) * (1f - wy)
                    val w10 = wx * (1f - wy)
                    val w01 = (1f - wx) * wy
                    val w11 = wx * wy

                    val r = (rgba.get(o00).toInt() and 0xFF) * w00 +
                        (rgba.get(o10).toInt() and 0xFF) * w10 +
                        (rgba.get(o01).toInt() and 0xFF) * w01 +
                        (rgba.get(o11).toInt() and 0xFF) * w11
                    val g = (rgba.get(o00 + 1).toInt() and 0xFF) * w00 +
                        (rgba.get(o10 + 1).toInt() and 0xFF) * w10 +
                        (rgba.get(o01 + 1).toInt() and 0xFF) * w01 +
                        (rgba.get(o11 + 1).toInt() and 0xFF) * w11
                    val b = (rgba.get(o00 + 2).toInt() and 0xFF) * w00 +
                        (rgba.get(o10 + 2).toInt() and 0xFF) * w10 +
                        (rgba.get(o01 + 2).toInt() and 0xFF) * w01 +
                        (rgba.get(o11 + 2).toInt() and 0xFF) * w11

                    outNhwc[dst++] = r * inv255
                    outNhwc[dst++] = g * inv255
                    outNhwc[dst++] = b * inv255
                }
            }
        }

        /**
         * 将信箱有效区 `[padX..padX+validW, padY..padY+validH)` 的 6 通道 logits 双线性还原回全画幅 `256x256x6`。
         */
        internal fun unletterboxLogits(
            srcLogits: FloatArray,
            rect: LetterboxRect,
            outLogits: FloatArray,
        ) {
            if (rect.isFullFrame) {
                System.arraycopy(srcLogits, 0, outLogits, 0, OUT_FLOATS)
                return
            }
            val scaleX = rect.validW.toFloat() / INPUT_SIDE.toFloat()
            val scaleY = rect.validH.toFloat() / INPUT_SIDE.toFloat()
            val maxRelX = (rect.validW - 1).coerceAtLeast(0).toFloat()
            val maxRelY = (rect.validH - 1).coerceAtLeast(0).toFloat()
            val maxX = rect.padX + rect.validW - 1
            val maxY = rect.padY + rect.validH - 1
            var dst = 0
            for (dy in 0 until INPUT_SIDE) {
                val fy = rect.padY + ((dy + 0.5f) * scaleY - 0.5f).coerceIn(0f, maxRelY)
                val y0 = fy.toInt().coerceIn(rect.padY, maxY)
                val y1 = if (y0 < maxY) y0 + 1 else maxY
                val wy = fy - y0
                val row0 = y0 * INPUT_SIDE * NUM_CLASSES
                val row1 = y1 * INPUT_SIDE * NUM_CLASSES
                for (dx in 0 until INPUT_SIDE) {
                    val fx = rect.padX + ((dx + 0.5f) * scaleX - 0.5f).coerceIn(0f, maxRelX)
                    val x0 = fx.toInt().coerceIn(rect.padX, maxX)
                    val x1 = if (x0 < maxX) x0 + 1 else maxX
                    val wx = fx - x0

                    val o00 = row0 + x0 * NUM_CLASSES
                    val o10 = row0 + x1 * NUM_CLASSES
                    val o01 = row1 + x0 * NUM_CLASSES
                    val o11 = row1 + x1 * NUM_CLASSES

                    val w00 = (1f - wx) * (1f - wy)
                    val w10 = wx * (1f - wy)
                    val w01 = (1f - wx) * wy
                    val w11 = wx * wy

                    for (c in 0 until NUM_CLASSES) {
                        outLogits[dst++] =
                            srcLogits[o00 + c] * w00 +
                            srcLogits[o10 + c] * w10 +
                            srcLogits[o01 + c] * w01 +
                            srcLogits[o11 + c] * w11
                    }
                }
            }
        }

        internal fun fillNormalizedNhwc01(
            rgba: ByteBuffer,
            srcW: Int,
            srcH: Int,
            outNhwc: FloatArray,
        ) {
            val basePos = rgba.position()
            val inv255 = 1f / 255f
            if (srcW == INPUT_SIDE && srcH == INPUT_SIDE) {
                var dst = 0
                for (i in 0 until INPUT_SIDE * INPUT_SIDE) {
                    val off = basePos + i * 4
                    outNhwc[dst++] = (rgba.get(off).toInt() and 0xFF) * inv255
                    outNhwc[dst++] = (rgba.get(off + 1).toInt() and 0xFF) * inv255
                    outNhwc[dst++] = (rgba.get(off + 2).toInt() and 0xFF) * inv255
                }
                return
            }
            val scaleX = srcW.toFloat() / INPUT_SIDE.toFloat()
            val scaleY = srcH.toFloat() / INPUT_SIDE.toFloat()
            val maxX = srcW - 1
            val maxY = srcH - 1
            var dst = 0
            for (dy in 0 until INPUT_SIDE) {
                val fy = ((dy + 0.5f) * scaleY - 0.5f).coerceIn(0f, maxY.toFloat())
                val y0 = fy.toInt()
                val y1 = if (y0 < maxY) y0 + 1 else maxY
                val wy = fy - y0
                val row0 = basePos + y0 * srcW * 4
                val row1 = basePos + y1 * srcW * 4
                for (dx in 0 until INPUT_SIDE) {
                    val fx = ((dx + 0.5f) * scaleX - 0.5f).coerceIn(0f, maxX.toFloat())
                    val x0 = fx.toInt()
                    val x1 = if (x0 < maxX) x0 + 1 else maxX
                    val wx = fx - x0

                    val o00 = row0 + x0 * 4
                    val o10 = row0 + x1 * 4
                    val o01 = row1 + x0 * 4
                    val o11 = row1 + x1 * 4

                    val w00 = (1f - wx) * (1f - wy)
                    val w10 = wx * (1f - wy)
                    val w01 = (1f - wx) * wy
                    val w11 = wx * wy

                    val r = (rgba.get(o00).toInt() and 0xFF) * w00 +
                        (rgba.get(o10).toInt() and 0xFF) * w10 +
                        (rgba.get(o01).toInt() and 0xFF) * w01 +
                        (rgba.get(o11).toInt() and 0xFF) * w11
                    val g = (rgba.get(o00 + 1).toInt() and 0xFF) * w00 +
                        (rgba.get(o10 + 1).toInt() and 0xFF) * w10 +
                        (rgba.get(o01 + 1).toInt() and 0xFF) * w01 +
                        (rgba.get(o11 + 1).toInt() and 0xFF) * w11
                    val b = (rgba.get(o00 + 2).toInt() and 0xFF) * w00 +
                        (rgba.get(o10 + 2).toInt() and 0xFF) * w10 +
                        (rgba.get(o01 + 2).toInt() and 0xFF) * w01 +
                        (rgba.get(o11 + 2).toInt() and 0xFF) * w11

                    outNhwc[dst++] = r * inv255
                    outNhwc[dst++] = g * inv255
                    outNhwc[dst++] = b * inv255
                }
            }
        }

        /** 直接向复用的 direct FloatBuffer 写入信箱缩放后的 NHWC [0..1] RGB，消除 786KB 中间数组拷贝。 */
        internal fun fillLetterboxedNhwc01Direct(
            rgba: ByteBuffer,
            srcW: Int,
            srcH: Int,
            rect: LetterboxRect,
            outBuf: FloatBuffer,
        ) {
            val basePos = rgba.position()
            val inv255 = 1f / 255f
            if (rect.isFullFrame && srcW == INPUT_SIDE && srcH == INPUT_SIDE) {
                for (i in 0 until INPUT_SIDE * INPUT_SIDE) {
                    val off = basePos + i * 4
                    outBuf.put((rgba.get(off).toInt() and 0xFF) * inv255)
                    outBuf.put((rgba.get(off + 1).toInt() and 0xFF) * inv255)
                    outBuf.put((rgba.get(off + 2).toInt() and 0xFF) * inv255)
                }
                return
            }
            val scaleX = srcW.toFloat() / rect.validW.toFloat()
            val scaleY = srcH.toFloat() / rect.validH.toFloat()
            val maxX = srcW - 1
            val maxY = srcH - 1
            val endX = rect.padX + rect.validW
            val endY = rect.padY + rect.validH
            for (dy in 0 until INPUT_SIDE) {
                if (dy < rect.padY || dy >= endY) {
                    for (dx in 0 until INPUT_SIDE) {
                        outBuf.put(LETTERBOX_PAD_GRAY)
                        outBuf.put(LETTERBOX_PAD_GRAY)
                        outBuf.put(LETTERBOX_PAD_GRAY)
                    }
                    continue
                }
                val fy = ((dy - rect.padY + 0.5f) * scaleY - 0.5f).coerceIn(0f, maxY.toFloat())
                val y0 = fy.toInt()
                val y1 = if (y0 < maxY) y0 + 1 else maxY
                val wy = fy - y0
                val row0 = basePos + y0 * srcW * 4
                val row1 = basePos + y1 * srcW * 4
                for (dx in 0 until INPUT_SIDE) {
                    if (dx < rect.padX || dx >= endX) {
                        outBuf.put(LETTERBOX_PAD_GRAY)
                        outBuf.put(LETTERBOX_PAD_GRAY)
                        outBuf.put(LETTERBOX_PAD_GRAY)
                        continue
                    }
                    val fx = ((dx - rect.padX + 0.5f) * scaleX - 0.5f).coerceIn(0f, maxX.toFloat())
                    val x0 = fx.toInt()
                    val x1 = if (x0 < maxX) x0 + 1 else maxX
                    val wx = fx - x0
                    val o00 = row0 + x0 * 4
                    val o10 = row0 + x1 * 4
                    val o01 = row1 + x0 * 4
                    val o11 = row1 + x1 * 4
                    val w00 = (1f - wx) * (1f - wy)
                    val w10 = wx * (1f - wy)
                    val w01 = (1f - wx) * wy
                    val w11 = wx * wy
                    val r = (rgba.get(o00).toInt() and 0xFF) * w00 +
                        (rgba.get(o10).toInt() and 0xFF) * w10 +
                        (rgba.get(o01).toInt() and 0xFF) * w01 +
                        (rgba.get(o11).toInt() and 0xFF) * w11
                    val g = (rgba.get(o00 + 1).toInt() and 0xFF) * w00 +
                        (rgba.get(o10 + 1).toInt() and 0xFF) * w10 +
                        (rgba.get(o01 + 1).toInt() and 0xFF) * w01 +
                        (rgba.get(o11 + 1).toInt() and 0xFF) * w11
                    val b = (rgba.get(o00 + 2).toInt() and 0xFF) * w00 +
                        (rgba.get(o10 + 2).toInt() and 0xFF) * w10 +
                        (rgba.get(o01 + 2).toInt() and 0xFF) * w01 +
                        (rgba.get(o11 + 2).toInt() and 0xFF) * w11
                    outBuf.put(r * inv255)
                    outBuf.put(g * inv255)
                    outBuf.put(b * inv255)
                }
            }
        }
    }
}

/**
 * 后台单线程多分类分割调度器：零拷贝复用 logits 数组并直接注入 C++17 `nativeSubmitMulticlassLogits`。
 */
internal class MulticlassParserWorker(
    context: Context,
    private val onFailure: () -> Unit,
) {
    private val appContext = context.applicationContext
    private val runLock = Any()
    private val closed = AtomicBoolean(false)
    private val inFlight = AtomicBoolean(false)
    @Volatile var hasProducedMask: Boolean = false
        private set

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "livebeauty-cpp-multiclass").apply { isDaemon = true }
    }
    private var parser: MulticlassFaceBodyParser? = null
    private val logitsDirectBuf: ByteBuffer = ByteBuffer.allocateDirect(MulticlassFaceBodyParser.OUT_FLOATS * 4)
        .order(ByteOrder.nativeOrder())
    @Volatile private var emaInferMs = 0f

    fun canAccept(): Boolean = !closed.get() && !inFlight.get()

    /**
     * v3.9.5 (makeup-v2/cpuperf-7/cpuperf-n3): 根据实际推理耗时与负载档位自适应限流：
     * - L2 热/性能过载下仅保留染发/高光并以 150ms 降频维持；
     * - 仅美妆遮挡基准 100ms（10Hz）；开染发/高光基准 50ms（20Hz）；
     * - 按 `ceil(2.5 * emaInferMs)` 自适应拉伸（上限 250ms），避免低端机单核占空比超 40%。
     */
    fun adaptiveIntervalMs(hairActive: Boolean, loadLevel: Int = 0): Long {
        val base = when {
            loadLevel >= 2 -> 150L
            hairActive -> LiveBeautyCppEngine.MULTICLASS_INTERVAL_MS
            else -> 100L
        }
        val ema = emaInferMs
        if (ema <= 1f) return base
        return maxOf(base, kotlin.math.ceil(ema * 2.5f).toLong()).coerceAtMost(250L)
    }

    private val epoch = java.util.concurrent.atomic.AtomicLong(1L)

    fun reset() {
        epoch.incrementAndGet()
        hasProducedMask = false
    }

    fun submit(handle: Long, sample: FaceTextureSampler.Sample, sampleTsMs: Long) {
        if (handle == 0L || closed.get() || !inFlight.compareAndSet(false, true)) return
        val reqEpoch = epoch.get()
        try {
            worker.execute {
                try {
                    if (closed.get() || epoch.get() != reqEpoch) return@execute
                    val engine = parser ?: run {
                        val bytes = appContext.assets.open(MulticlassFaceBodyParser.MODEL).use { it.readBytes() }
                        // 动态 INT8 模型 (DynamicQuantizeLinear/ConvInteger) 在 NNAPI 上易拆分区回退甚至静默异常，
                        // 固定使用 ARM64 NEON CPU 2 线程以保证 20-30ms 确定性低抖动输出。
                        MulticlassFaceBodyParser(bytes, intraOpThreads = 2, preferNnapi = false).also { parser = it }
                    }
                    sample.pixels.position(0)
                    val t0 = SystemClock.uptimeMillis()
                    val lb = engine.inferLogitsDirect(sample.pixels, sample.width, sample.height, logitsDirectBuf)
                    val dtMs = (SystemClock.uptimeMillis() - t0).coerceAtLeast(1L).toFloat()
                    val prevEma = emaInferMs
                    emaInferMs = if (prevEma <= 0f) dtMs else prevEma + 0.25f * (dtMs - prevEma)
                    synchronized(runLock) {
                        // v3.9.13 (#31): Discard in-flight pre-reset logits after camera switch.
                        if (!closed.get() && epoch.get() == reqEpoch) {
                            val ok = NativeBeautyBridge.nativeSubmitMulticlassLogitsDirect(
                                handle,
                                logitsDirectBuf,
                                MulticlassFaceBodyParser.INPUT_SIDE,
                                MulticlassFaceBodyParser.INPUT_SIDE,
                                lb.padX,
                                lb.padY,
                                lb.validW,
                                lb.validH,
                                sampleTsMs,
                            )
                            if (ok) hasProducedMask = true
                        }
                    }
                } catch (_: Throwable) {
                    if (!closed.get()) onFailure()
                } finally {
                    inFlight.set(false)
                }
            }
        } catch (_: RejectedExecutionException) {
            inFlight.set(false)
        }
    }

    fun close() {
        synchronized(runLock) {
            if (!closed.compareAndSet(false, true)) return
        }
        hasProducedMask = false
        try {
            worker.execute {
                try { parser?.close() } catch (_: Throwable) {}
                parser = null
            }
        } catch (_: Exception) {}
        worker.shutdown()
    }
}
