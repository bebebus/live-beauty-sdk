package io.bebebus.livebeauty

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 轻量实时人脸前景遮挡检测器（纯 JVM 可测，0 额外模型依赖，<1.5ms/帧）。
 *
 * 输出与 C++ `kHairAlphaFrag` 一致的 top-down 单通道遮罩（`255` = 人脸可见，`0` = 被麦克风/水杯/手机/深色手背遮挡）：
 * - 在人脸 ROI 的面颊/额头区自适应建立当前帧肤色 YCbCr 基线（兼容各种色温与肤色）；
 * - 显式豁免眼睛、眉毛、唇部内区，避免五官自身深色或红色被误判为遮挡；
 * - 经过 3×3 形态学开运算剔除孤立噪点/痣斑，再做 3×3 羽化与跨帧 EMA 时域平滑，消除闪烁。
 */
internal class FaceOcclusionDetector(
    private val maskWidth: Int = DEFAULT_MASK_WIDTH,
    private val maskHeight: Int = DEFAULT_MASK_HEIGHT,
) {
    data class FaceBounds(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
    ) {
        val width: Float get() = (right - left).coerceAtLeast(0f)
        val height: Float get() = (bottom - top).coerceAtLeast(0f)
        val isValid: Boolean get() = width >= 0.04f && height >= 0.04f
    }

    private val rawOcc = ByteArray(maskWidth * maskHeight)
    private val openedOcc = ByteArray(maskWidth * maskHeight)
    private val blurredOcc = ByteArray(maskWidth * maskHeight)
    private val emaMask = FloatArray(maskWidth * maskHeight) { 255f }
    private var hasHistory = false

    fun reset() {
        hasHistory = false
        emaMask.fill(255f)
    }

    /**
     * 基于 top-down RGBA 小图与人脸归一化框 `[0, 1]` 计算前景遮挡遮罩。
     * 返回 `PersonMask`（`255` = 未遮挡，`0` = 被异物遮挡）。
     */
    fun detect(
        rgba: ByteBuffer,
        srcWidth: Int,
        srcHeight: Int,
        face: FaceBounds?,
    ): PersonMask {
        val total = maskWidth * maskHeight
        if (face == null || !face.isValid || srcWidth <= 0 || srcHeight <= 0 || rgba.remaining() < srcWidth * srcHeight * 4) {
            return neutralMask()
        }

        val base = rgba.position()
        val fL = face.left.coerceIn(0f, 1f)
        val fT = face.top.coerceIn(0f, 1f)
        val fR = face.right.coerceIn(fL, 1f)
        val fB = face.bottom.coerceIn(fT, 1f)
        val fW = fR - fL
        val fH = fB - fT
        if (fW < 0.04f || fH < 0.04f) return neutralMask()

        // 1. 从额头中央与双颊采样自适应肤色基线（剔除极端暗/亮离群点）
        var sumY = 0f
        var sumCb = 0f
        var sumCr = 0f
        var skinSamples = 0
        for (idx in SKIN_PROBE_UVS.indices step 2) {
            val u = (fL + fW * SKIN_PROBE_UVS[idx]).coerceIn(0f, 0.999f)
            val v = (fT + fH * SKIN_PROBE_UVS[idx + 1]).coerceIn(0f, 0.999f)
            val sx = (u * srcWidth).toInt().coerceIn(0, srcWidth - 1)
            val sy = (v * srcHeight).toInt().coerceIn(0, srcHeight - 1)
            val off = base + (sy * srcWidth + sx) * 4
            val r = rgba.get(off).toInt() and 0xFF
            val g = rgba.get(off + 1).toInt() and 0xFF
            val b = rgba.get(off + 2).toInt() and 0xFF
            val y = 0.299f * r + 0.587f * g + 0.114f * b
            val cb = 128f - 0.168736f * r - 0.331264f * g + 0.5f * b
            val cr = 128f + 0.5f * r - 0.418688f * g - 0.081312f * b
            // 常规人类肤色粗范围（宽容涵盖冷暖灯光）
            if (y in 38f..242f && cb in 72f..132f && cr in 130f..182f) {
                sumY += y
                sumCb += cb
                sumCr += cr
                skinSamples++
            }
        }
        if (skinSamples < 3) {
            // 大面积遮挡或极端暗光下使用保守通用肤色中心
            sumY = 135f * 3f
            sumCb = 108f * 3f
            sumCr = 150f * 3f
            skinSamples = 3
        }
        val refY = sumY / skinSamples
        val refCb = sumCb / skinSamples
        val refCr = sumCr / skinSamples

        // 2. 逐格评估人脸框内的非肤色前景异物概率（rawOcc: 0=可见, 255=遮挡）
        rawOcc.fill(0)
        val x0 = (fL * maskWidth).toInt().coerceIn(0, maskWidth - 1)
        val x1 = (fR * maskWidth).toInt().coerceIn(x0, maskWidth - 1)
        val y0 = (fT * maskHeight).toInt().coerceIn(0, maskHeight - 1)
        val y1 = (fB * maskHeight).toInt().coerceIn(y0, maskHeight - 1)

        for (my in y0..y1) {
            val v = (my + 0.5f) / maskHeight
            val relY = (v - fT) / fH
            val sy = (v * srcHeight).toInt().coerceIn(0, srcHeight - 1)
            val rowOff = my * maskWidth
            for (mx in x0..x1) {
                val u = (mx + 0.5f) / maskWidth
                val relX = (u - fL) / fW
                // 仅在面部椭圆内部做遮挡检测，避免背景边缘误触发
                val ex = (relX - 0.5f) / 0.48f
                val ey = (relY - 0.50f) / 0.48f
                if (ex * ex + ey * ey > 1.0f) continue

                // 豁免眼眉与嘴部核心区域，防止黑眼珠/眉毛/红唇被误判为前景异物
                val inEyesBrow = relY in 0.24f..0.46f && relX in 0.16f..0.84f
                val inMouth = relY in 0.66f..0.84f && relX in 0.30f..0.70f

                val sx = (u * srcWidth).toInt().coerceIn(0, srcWidth - 1)
                val off = base + (sy * srcWidth + sx) * 4
                val r = rgba.get(off).toInt() and 0xFF
                val g = rgba.get(off + 1).toInt() and 0xFF
                val b = rgba.get(off + 2).toInt() and 0xFF
                val y = 0.299f * r + 0.587f * g + 0.114f * b
                val cb = 128f - 0.168736f * r - 0.331264f * g + 0.5f * b
                val cr = 128f + 0.5f * r - 0.418688f * g - 0.081312f * b

                val chromaDist = abs(cb - refCb) + abs(cr - refCr)
                val lumaDrop = refY - y
                // 明显偏离肤色色度（如绿/蓝/灰/金属杯子、手机）或大面积极暗物体（麦克风海绵/深色手背）；
                // 眼眉区（黑瞳孔/深色睫毛）与口内区（张嘴暗腔）禁用纯暗度判定，仅靠高色度偏离防彩色物体遮挡
                val chromaThreshold = if (inEyesBrow || inMouth) 42f else 24f
                val nonSkinChroma = (cb > 134f || cr < 126f) && chromaDist > chromaThreshold
                val darkObject = !inEyesBrow && !inMouth && y < 44f && lumaDrop > 68f && (cr < 142f || cb > 116f)
                val foreignScore = when {
                    nonSkinChroma -> ((chromaDist - chromaThreshold) / 20f).coerceIn(0f, 1f)
                    darkObject -> ((lumaDrop - 68f) / 30f).coerceIn(0f, 1f)
                    else -> 0f
                }
                if (foreignScore > 0.25f) {
                    rawOcc[rowOff + mx] = (foreignScore * 255f).roundToInt().coerceIn(0, 255).toByte()
                }
            }
        }

        // 3. 3×3 形态学腐蚀（开运算第一步）剔除 1px 孤立噪点/痣斑，仅保留真实实体遮挡块
        openedOcc.fill(0)
        for (my in max(1, y0) until min(maskHeight - 1, y1 + 1)) {
            val rowOff = my * maskWidth
            for (mx in max(1, x0) until min(maskWidth - 1, x1 + 1)) {
                val c = rawOcc[rowOff + mx].toInt() and 0xFF
                if (c == 0) continue
                var neighbors = 0
                for (dy in -1..1) {
                    val nRow = (my + dy) * maskWidth
                    for (dx in -1..1) {
                        if ((rawOcc[nRow + mx + dx].toInt() and 0xFF) >= 96) neighbors++
                    }
                }
                if (neighbors >= 5) {
                    openedOcc[rowOff + mx] = c.toByte()
                }
            }
        }

        // 4. 3×3 羽化 + 转换为可见度（255=可见, 0=遮挡）并做跨帧 EMA 平滑
        val out = ByteArray(total)
        val alpha = if (hasHistory) TEMPORAL_ALPHA else 1.0f
        for (my in 0 until maskHeight) {
            val rowOff = my * maskWidth
            for (mx in 0 until maskWidth) {
                var sum = 0
                var cnt = 0
                for (dy in -1..1) {
                    val ny = my + dy
                    if (ny < 0 || ny >= maskHeight) continue
                    val nRow = ny * maskWidth
                    for (dx in -1..1) {
                        val nx = mx + dx
                        if (nx < 0 || nx >= maskWidth) continue
                        sum += openedOcc[nRow + nx].toInt() and 0xFF
                        cnt++
                    }
                }
                val occ = sum.toFloat() / cnt
                val vis = (255f - occ).coerceIn(0f, 255f)
                val idx = rowOff + mx
                val smoothed = emaMask[idx] * (1f - alpha) + vis * alpha
                emaMask[idx] = smoothed
                blurredOcc[idx] = smoothed.roundToInt().coerceIn(0, 255).toByte()
                out[idx] = blurredOcc[idx]
            }
        }
        hasHistory = true
        return PersonMask(out, maskWidth, maskHeight)
    }

    private fun neutralMask(): PersonMask {
        val out = ByteArray(maskWidth * maskHeight)
        val alpha = if (hasHistory) TEMPORAL_ALPHA else 1.0f
        for (i in out.indices) {
            val v = emaMask[i] * (1f - alpha) + 255f * alpha
            emaMask[i] = v
            out[i] = v.roundToInt().coerceIn(0, 255).toByte()
        }
        hasHistory = true
        return PersonMask(out, maskWidth, maskHeight)
    }

    companion object {
        const val DEFAULT_MASK_WIDTH = 64
        const val DEFAULT_MASK_HEIGHT = 64
        private const val TEMPORAL_ALPHA = 0.45f

        /** 额头与双颊安全肤色探测点（相对人脸框 [0, 1]）。 */
        private val SKIN_PROBE_UVS = floatArrayOf(
            0.50f, 0.16f,
            0.38f, 0.18f,
            0.62f, 0.18f,
            0.26f, 0.54f,
            0.34f, 0.58f,
            0.74f, 0.54f,
            0.66f, 0.58f,
            0.50f, 0.88f,
        )

        /** 从 MediaPipe 468/478 点归一化扁平数组提取首张人脸边界框。 */
        fun boundsFromLandmarks(mpXy: FloatArray?, pointsPerFace: Int): FaceBounds? {
            if (mpXy == null || pointsPerFace < 468 || mpXy.size < pointsPerFace * 2) return null
            var minX = 1f
            var minY = 1f
            var maxX = 0f
            var maxY = 0f
            for (i in 0 until 468) {
                val x = mpXy[i * 2]
                val y = mpXy[i * 2 + 1]
                if (!x.isFinite() || !y.isFinite()) continue
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
            if (maxX <= minX || maxY <= minY) return null
            // 略向外扩 6% 覆盖下颌线与发际线交界
            val padX = (maxX - minX) * 0.06f
            val padY = (maxY - minY) * 0.06f
            return FaceBounds(
                left = (minX - padX).coerceIn(0f, 1f),
                top = (minY - padY).coerceIn(0f, 1f),
                right = (maxX + padX).coerceIn(0f, 1f),
                bottom = (maxY + padY).coerceIn(0f, 1f),
            )
        }
    }
}
