package io.bebebus.livebeauty

import kotlin.math.max

/**
 * 基于 MediaPipe 52 维 Face Blendshapes 的表情驱动状态机（纯 JVM 可测）：
 * - 提取微笑、张嘴、挑眉、眨眼 4 类高频直播互动表情系数；
 * - 经平滑阻尼输出 3D AR 挂件的弹性缩放脉冲（`scaleBoost`）与垂直浮跃偏移（`bounceY`），
 *   让墨镜、兔耳、皇冠、光环对主播微笑/挑眉/张嘴产生生动反馈。
 */
internal class FaceExpressionTrigger {

    data class BlendshapeSample(
        val smile: Float = 0f,
        val jawOpen: Float = 0f,
        val browUp: Float = 0f,
        val blink: Float = 0f,
        val cheekPuff: Float = 0f,
        val tongueOut: Float = 0f,
    )

    data class Reaction(
        val scaleMultiplier: Float = 1f,
        val offsetYBoost: Float = 0f,
        val opacityBoost: Float = 1f,
        val activeTrigger: String = "none",
    )

    private var smSmile = 0f
    private var smJaw = 0f
    private var smBrow = 0f
    private var smBlink = 0f
    private var smPuff = 0f
    private var smTongue = 0f

    fun reset() {
        smSmile = 0f
        smJaw = 0f
        smBrow = 0f
        smBlink = 0f
        smPuff = 0f
        smTongue = 0f
    }

    fun update(sample: BlendshapeSample?): Reaction {
        val target = sample ?: BlendshapeSample()
        smSmile += (target.smile.coerceIn(0f, 1f) - smSmile) * SMOOTH_ALPHA
        smJaw += (target.jawOpen.coerceIn(0f, 1f) - smJaw) * SMOOTH_ALPHA
        smBrow += (target.browUp.coerceIn(0f, 1f) - smBrow) * SMOOTH_ALPHA
        smBlink += (target.blink.coerceIn(0f, 1f) - smBlink) * SMOOTH_ALPHA
        smPuff += (target.cheekPuff.coerceIn(0f, 1f) - smPuff) * SMOOTH_ALPHA
        smTongue += (target.tongueOut.coerceIn(0f, 1f) - smTongue) * SMOOTH_ALPHA

        val smileAct = ((smSmile - 0.35f) / 0.45f).coerceIn(0f, 1f)
        val jawAct = ((smJaw - 0.30f) / 0.45f).coerceIn(0f, 1f)
        val browAct = ((smBrow - 0.30f) / 0.45f).coerceIn(0f, 1f)
        val puffAct = ((smPuff - 0.30f) / 0.45f).coerceIn(0f, 1f)
        val tongueAct = ((smTongue - 0.30f) / 0.45f).coerceIn(0f, 1f)

        val energy = maxOf(smileAct, jawAct * 0.85f, browAct * 0.90f, puffAct * 0.80f, tongueAct * 0.85f)
        val trigger = when {
            jawAct >= 0.45f -> "mouth_open"
            tongueAct >= 0.40f -> "tongue_out"
            browAct >= 0.45f -> "brow_raise"
            puffAct >= 0.40f -> "cheek_puff"
            smileAct >= 0.40f -> "smile"
            smBlink >= 0.65f -> "blink"
            else -> "none"
        }

        return Reaction(
            scaleMultiplier = 1f + energy * 0.14f,
            offsetYBoost = -browAct * 0.035f - smileAct * 0.020f,
            opacityBoost = 1f,
            activeTrigger = trigger,
        )
    }

    companion object {
        private const val SMOOTH_ALPHA = 0.35f

        /** 从 MediaPipe Blendshape 名称-分数映射提取 4 类核心表情系数。 */
        fun fromScoreMap(scores: Map<String, Float>): BlendshapeSample {
            val smileL = scores["mouthSmileLeft"] ?: 0f
            val smileR = scores["mouthSmileRight"] ?: 0f
            val jaw = scores["jawOpen"] ?: 0f
            val browIn = scores["browInnerUp"] ?: 0f
            val browL = scores["browOuterUpLeft"] ?: 0f
            val browR = scores["browOuterUpRight"] ?: 0f
            val blinkL = scores["eyeBlinkLeft"] ?: 0f
            val blinkR = scores["eyeBlinkRight"] ?: 0f
            val puff = scores["cheekPuff"] ?: 0f
            val tongue = scores["tongueOut"] ?: 0f
            return BlendshapeSample(
                smile = 0.5f * (smileL + smileR),
                jawOpen = jaw,
                browUp = max(browIn, 0.5f * (browL + browR)),
                blink = 0.5f * (blinkL + blinkR),
                cheekPuff = puff,
                tongueOut = tongue,
            )
        }
    }
}
