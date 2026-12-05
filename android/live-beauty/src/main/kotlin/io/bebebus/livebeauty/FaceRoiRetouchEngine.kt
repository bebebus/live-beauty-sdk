package io.bebebus.livebeauty

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 人脸 ROI 高频保真残差精修引擎（纯 JVM 可测，对接 C++ `kAiResidual` 通道）。
 *
 * 设计目标：
 * - 在人脸 ROI 上构建 64×64 RGBA8 残差图（RGB 以 `128 = 0` 编码、A 为皮肤置信度掩码），
 *   与 C++ `kAiResidualBlendFrag` 协议 `(res.rgb - 0.5) * 0.50` 精确对齐；
 * - 精准抑制室内/暗光摄像头常见的色度彩噪（Cr/Cb 斑点）、局部红斑与局部过曝油光点，
 *   同时对亮度中高频毛孔细节做严格限幅，避免塑料磨皮感；
 * - 输出数据结构与未来热插拔 ONNX 神经皮肤精修模型保持完全一致。
 */
internal class FaceRoiRetouchEngine(
    private val roiSize: Int = DEFAULT_ROI_SIZE,
) {
    class ResidualMap(
        val width: Int,
        val height: Int,
        val roiLeft: Float,
        val roiTop: Float,
        val roiWidth: Float,
        val roiHeight: Float,
        val rgba: ByteArray,
    )

    private val patchR = FloatArray(roiSize * roiSize)
    private val patchG = FloatArray(roiSize * roiSize)
    private val patchB = FloatArray(roiSize * roiSize)
    private val outRgba = ByteArray(roiSize * roiSize * 4)

    /**
     * 基于 top-down RGBA 帧和人脸归一化 ROI 框计算残差精修图。
     * @param retouchStrength 0..1，由磨皮/祛瑕/控油综合驱动。
     */
    fun compute(
        rgba: ByteBuffer,
        srcWidth: Int,
        srcHeight: Int,
        face: FaceOcclusionDetector.FaceBounds?,
        retouchStrength: Float,
    ): ResidualMap? {
        if (face == null || !face.isValid || retouchStrength <= 0.01f) return null
        if (srcWidth <= 0 || srcHeight <= 0 || rgba.remaining() < srcWidth * srcHeight * 4) return null

        val roiL = face.left.coerceIn(0f, 1f)
        val roiT = face.top.coerceIn(0f, 1f)
        val roiW = (face.right.coerceIn(roiL, 1f) - roiL).coerceAtLeast(0.04f)
        val roiH = (face.bottom.coerceIn(roiT, 1f) - roiT).coerceAtLeast(0.04f)
        val base = rgba.position()

        // 1. 双线性采样人脸 ROI 到 64×64 线性浮点缓冲 [0, 1]
        for (y in 0 until roiSize) {
            val v = (roiT + ((y + 0.5f) / roiSize) * roiH).coerceIn(0f, 1f)
            val syF = v * (srcHeight - 1)
            val sy0 = syF.toInt().coerceIn(0, srcHeight - 1)
            val sy1 = min(sy0 + 1, srcHeight - 1)
            val wy = syF - sy0
            val rowOff = y * roiSize
            for (x in 0 until roiSize) {
                val u = (roiL + ((x + 0.5f) / roiSize) * roiW).coerceIn(0f, 1f)
                val sxF = u * (srcWidth - 1)
                val sx0 = sxF.toInt().coerceIn(0, srcWidth - 1)
                val sx1 = min(sx0 + 1, srcWidth - 1)
                val wx = sxF - sx0

                val o00 = base + (sy0 * srcWidth + sx0) * 4
                val o10 = base + (sy0 * srcWidth + sx1) * 4
                val o01 = base + (sy1 * srcWidth + sx0) * 4
                val o11 = base + (sy1 * srcWidth + sx1) * 4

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

                val idx = rowOff + x
                patchR[idx] = r * INV_255
                patchG[idx] = g * INV_255
                patchB[idx] = b * INV_255
            }
        }

        // 2. 保边双边皮肤参考 + 色度噪点/红斑/局部凹暗残差提取
        val str = retouchStrength.coerceIn(0f, 1f)
        val inv2Sigma2 = 0.5f / (0.095f * 0.095f)
        for (y in 0 until roiSize) {
            val relY = (y + 0.5f) / roiSize
            val rowOff = y * roiSize
            for (x in 0 until roiSize) {
                val relX = (x + 0.5f) / roiSize
                val idx = rowOff + x
                val cR = patchR[idx]
                val cG = patchG[idx]
                val cB = patchB[idx]
                val cY = 0.299f * cR + 0.587f * cG + 0.114f * cB

                // 眼眉/嘴唇核心区权重置 0，确保五官边缘绝对锐利
                val ex = (relX - 0.5f) / 0.46f
                val ey = (relY - 0.5f) / 0.46f
                val ovalDist = ex * ex + ey * ey
                val inEyes = relY in 0.27f..0.44f && relX in 0.18f..0.82f
                val inMouth = relY in 0.67f..0.82f && relX in 0.30f..0.70f

                val outOff = idx * 4
                if (ovalDist >= 1.0f || inEyes || inMouth || cY < 0.12f) {
                    outRgba[outOff] = ZERO_BYTE
                    outRgba[outOff + 1] = ZERO_BYTE
                    outRgba[outOff + 2] = ZERO_BYTE
                    outRgba[outOff + 3] = 0
                    continue
                }

                // 8 邻域（步长 2）保边加权均值，既跳过 1px 毛孔又平滑 2–4px 痘印/彩噪斑点
                var wSum = 1.0f
                var avgR = cR
                var avgG = cG
                var avgB = cB
                for (k in RING_OFFSETS.indices step 2) {
                    val nx = (x + RING_OFFSETS[k]).coerceIn(0, roiSize - 1)
                    val ny = (y + RING_OFFSETS[k + 1]).coerceIn(0, roiSize - 1)
                    val nIdx = ny * roiSize + nx
                    val nR = patchR[nIdx]
                    val nG = patchG[nIdx]
                    val nB = patchB[nIdx]
                    val dR = nR - cR
                    val dG = nG - cG
                    val dB = nB - cB
                    val dist2 = dR * dR + dG * dG + dB * dB
                    val w = exp((-dist2 * inv2Sigma2).toDouble()).toFloat()
                    wSum += w
                    avgR += nR * w
                    avgG += nG * w
                    avgB += nB * w
                }
                avgR /= wSum
                avgG /= wSum
                avgB /= wSum
                val avgY = 0.299f * avgR + 0.587f * avgG + 0.114f * avgB

                // 色度去噪与红斑平衡（较强），亮度仅补暗沉凹陷（法令纹/痘印暗点）并严格限幅以保留毛孔立体感
                val dY = (avgY - cY).coerceIn(-0.035f, 0.065f) * (0.48f * str)
                val dCrR = ((avgR - avgY) - (cR - cY)).coerceIn(-0.07f, 0.07f) * (0.72f * str)
                val dCrG = ((avgG - avgY) - (cG - cY)).coerceIn(-0.06f, 0.06f) * (0.65f * str)
                val dCrB = ((avgB - avgY) - (cB - cY)).coerceIn(-0.07f, 0.07f) * (0.72f * str)

                val outDr = (dY + dCrR).coerceIn(-0.22f, 0.22f)
                val outDg = (dY + dCrG).coerceIn(-0.22f, 0.22f)
                val outDb = (dY + dCrB).coerceIn(-0.22f, 0.22f)

                // 仅在肤色合理区生效并平滑羽化至椭圆外缘
                val skinLike = ((cR - cB) - 0.02f).coerceIn(0f, 0.14f) / 0.14f
                val ovalFade = ((1.0f - ovalDist) / 0.28f).coerceIn(0f, 1f)
                val conf = (skinLike * ovalFade * 255f).roundToInt().coerceIn(0, 255)

                // 编码匹配 kAiResidualBlendFrag: delta = (res.rgb - 0.5) * 0.50 -> res = 0.5 + delta * 2.0
                outRgba[outOff] = ((0.5f + outDr * 2.0f) * 255f).roundToInt().coerceIn(0, 255).toByte()
                outRgba[outOff + 1] = ((0.5f + outDg * 2.0f) * 255f).roundToInt().coerceIn(0, 255).toByte()
                outRgba[outOff + 2] = ((0.5f + outDb * 2.0f) * 255f).roundToInt().coerceIn(0, 255).toByte()
                outRgba[outOff + 3] = conf.toByte()
            }
        }

        return ResidualMap(
            width = roiSize,
            height = roiSize,
            roiLeft = roiL,
            roiTop = roiT,
            roiWidth = roiW,
            roiHeight = roiH,
            rgba = outRgba.copyOf(),
        )
    }

    companion object {
        const val DEFAULT_ROI_SIZE = 64
        private const val INV_255 = 1f / 255f
        private const val ZERO_BYTE = 128.toByte()

        private val RING_OFFSETS = intArrayOf(
            -2, 0,
            2, 0,
            0, -2,
            0, 2,
            -2, -2,
            2, -2,
            -2, 2,
            2, 2,
        )
    }
}
