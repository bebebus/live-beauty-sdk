package io.bebebus.livebeauty

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * MODNet (MobileNetV2, Apache-2.0) 实时人像软 Alpha 抠图引擎（仅单 worker 线程调用）。
 *
 * 特点：
 * - 商业友好 Apache-2.0 协议，INT8 量化权重仅 ~6.3 MB；
 * - 自动将输入小图按双线性重采样对齐到 32 的倍数（满足 MobileNetV2 5 级下采样约束）并归一化到 [-1, 1]；
 * - 输出发丝级软 Alpha [PersonMask]（0–255），配合 C++ 核心 `kMatteRefine` RGB 引导与运动自适应时域滤波实现零闪烁抠像；
 * - 复用 NCHW 输入缓冲并每帧释放临时 OnnxTensor / Result，零原生内存泄漏。
 */
internal class ModNetMattingEngine(
    modelBytes: ByteArray,
    intraOpThreads: Int = DEFAULT_INTRA_OP_THREADS,
    preferNnapi: Boolean = false,
) : AutoCloseable {

    enum class QualityTier(val maxLongEdge: Int) {
        HIGH(352),
        BALANCED(288),
        ECO(224),
    }

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private val inputName: String
    private val outputName: String
    val usingNnapi: Boolean

    private var srcBuffer = FloatArray(0)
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
                ?: throw IllegalStateException("MODNet model has no inputs")
            outputName = session.outputNames.firstOrNull()
                ?: throw IllegalStateException("MODNet model has no outputs")
        } catch (t: Throwable) {
            try { session.close() } catch (_: Throwable) {}
            throw t
        }
    }

    /**
     * 对一帧 RGBA（行 0 在顶部，与 [FaceTextureSampler.Sample] 一致）执行 MODNet MobileNetV2 推理，
     * 输出与画面纵横比对齐（32 的倍数）的软 Alpha [PersonMask]（0–255）。
     */
    fun segmentRgba(
        rgba: ByteBuffer,
        width: Int,
        height: Int,
        qualityTier: QualityTier = QualityTier.BALANCED,
    ): PersonMask {
        check(!closed) { "ModNetMattingEngine is closed" }
        require(width > 0 && height > 0) { "invalid size: ${width}x${height}" }
        val srcPixels = width * height
        require(rgba.remaining() >= srcPixels * 4) {
            "RGBA buffer too small: remaining=${rgba.remaining()}, need=${srcPixels * 4}"
        }

        val (dstW, dstH) = targetDimensions(width, height, qualityTier.maxLongEdge)
        val planeSize = dstW * dstH
        val needed = planeSize * 3
        if (srcBuffer.size != needed) {
            srcBuffer = FloatArray(needed)
        }

        fillNormalizedNchw(rgba, width, height, dstW, dstH, srcBuffer)

        val inputTensor = OnnxTensor.createTensor(
            env,
            FloatBuffer.wrap(srcBuffer),
            longArrayOf(1L, 3L, dstH.toLong(), dstW.toLong()),
        )
        try {
            val inputs = mapOf(inputName to inputTensor)
            session.run(inputs).use { result ->
                val outTensor = result.get(outputName).orElseThrow {
                    IllegalStateException("MODNet output missing '$outputName'")
                } as OnnxTensor
                val fb = outTensor.floatBuffer
                return PersonMask.fromConfidence(fb, dstW, dstH)
            }
        } finally {
            inputTensor.close()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        session.close()
    }

    companion object {
        const val MODEL = "modnet_mobilenetv2_int8.onnx"
        private const val DEFAULT_INTRA_OP_THREADS = 2
        private const val MAX_LONG_EDGE = 288
        private const val MIN_EDGE = 128

        /**
         * 计算 MODNet 目标输入尺寸（宽高均为 32 的倍数）：
         * 长边控制在 288 以内，在手机 CPU 上兼顾实时帧率（~25–45ms）与发丝软 Alpha 精细度；
         * 对默认 216×384 竖屏小图映射为 160×288（精确保持 9:16 比例，像素数缩至 46K）。
         */
        internal fun targetDimensions(
            width: Int,
            height: Int,
            maxLongEdge: Int = MAX_LONG_EDGE,
        ): Pair<Int, Int> {
            val cappedMax = maxLongEdge.coerceIn(MIN_EDGE, MAX_TIER_LONG_EDGE)
            val longEdge = max(width, height).toFloat()
            val scale = if (longEdge > cappedMax) cappedMax / longEdge else 1f
            val rw = align32((width * scale).roundToInt(), cappedMax)
            val rh = align32((height * scale).roundToInt(), cappedMax)
            return rw to rh
        }

        private fun align32(v: Int, maxEdge: Int): Int =
            (((v + 16) / 32) * 32).coerceIn(MIN_EDGE, maxEdge)

        private const val MAX_TIER_LONG_EDGE = 352

        /**
         * 从 RGBA ByteBuffer（行 0 在顶部）双线性采样到 dstW×dstH，并按 MODNet 规范
         * `(rgb / 255.0 - 0.5) / 0.5 = rgb * (2/255) - 1` 写入 NCHW FloatArray。
         */
        private fun fillNormalizedNchw(
            rgba: ByteBuffer,
            srcW: Int,
            srcH: Int,
            dstW: Int,
            dstH: Int,
            out: FloatArray,
        ) {
            val basePos = rgba.position()
            val planeSize = dstW * dstH
            val scaleNorm = 2f / 255f
            if (srcW == dstW && srcH == dstH) {
                for (i in 0 until planeSize) {
                    val off = basePos + i * 4
                    out[i] = (rgba.get(off).toInt() and 0xFF) * scaleNorm - 1f
                    out[planeSize + i] = (rgba.get(off + 1).toInt() and 0xFF) * scaleNorm - 1f
                    out[planeSize * 2 + i] = (rgba.get(off + 2).toInt() and 0xFF) * scaleNorm - 1f
                }
                return
            }
            val scaleX = srcW.toFloat() / dstW.toFloat()
            val scaleY = srcH.toFloat() / dstH.toFloat()
            val maxX = srcW - 1
            val maxY = srcH - 1
            var dstIdx = 0
            for (dy in 0 until dstH) {
                val fy = ((dy + 0.5f) * scaleY - 0.5f).coerceIn(0f, maxY.toFloat())
                val y0 = fy.toInt()
                val y1 = if (y0 < maxY) y0 + 1 else maxY
                val wy = fy - y0
                val row0 = basePos + y0 * srcW * 4
                val row1 = basePos + y1 * srcW * 4
                for (dx in 0 until dstW) {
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

                    out[dstIdx] = r * scaleNorm - 1f
                    out[planeSize + dstIdx] = g * scaleNorm - 1f
                    out[planeSize * 2 + dstIdx] = b * scaleNorm - 1f
                    dstIdx++
                }
            }
        }
    }
}
