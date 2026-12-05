package io.bebebus.livebeauty

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HandGestureClassifierTest {

    /** 构造标准 21 点右手掌骨架，默认握拳，可按需伸展指定手指。 */
    private fun makeHand(
        cx: Float = 0.50f,
        cy: Float = 0.60f,
        thumbUp: Boolean = false,
        thumbPinchIndex: Boolean = false,
        indexExt: Boolean = false,
        middleExt: Boolean = false,
        ringExt: Boolean = false,
        pinkyExt: Boolean = false,
        thumbSpread: Boolean = false,
    ): FloatArray {
        val pts = FloatArray(42)
        fun set(i: Int, x: Float, y: Float) {
            pts[i * 2] = x
            pts[i * 2 + 1] = y
        }
        // Wrist (0) & MCP row (5, 9, 13, 17)
        set(0, cx, cy + 0.12f)
        set(1, cx - 0.05f, cy + 0.08f)
        set(2, cx - 0.08f, cy + 0.03f)
        set(5, cx - 0.06f, cy)
        set(9, cx - 0.02f, cy - 0.01f)
        set(13, cx + 0.02f, cy)
        set(17, cx + 0.06f, cy + 0.02f)

        // Thumb (3, 4)
        if (thumbPinchIndex) {
            set(3, cx - 0.07f, cy - 0.05f)
            set(4, cx - 0.05f, cy - 0.10f)
        } else if (thumbUp) {
            set(3, cx - 0.08f, cy - 0.05f)
            set(4, cx - 0.08f, cy - 0.14f)
        } else if (thumbSpread) {
            set(3, cx - 0.13f, cy - 0.02f)
            set(4, cx - 0.18f, cy - 0.06f)
        } else {
            set(3, cx - 0.05f, cy + 0.02f)
            set(4, cx - 0.03f, cy + 0.03f)
        }

        // Index (6, 7, 8)
        if (thumbPinchIndex) {
            set(6, cx - 0.06f, cy - 0.06f)
            set(7, cx - 0.055f, cy - 0.09f)
            set(8, cx - 0.045f, cy - 0.105f)
        } else if (indexExt) {
            set(6, cx - 0.08f, cy - 0.07f)
            set(7, cx - 0.09f, cy - 0.12f)
            set(8, cx - 0.10f, cy - 0.18f)
        } else {
            set(6, cx - 0.06f, cy - 0.03f)
            set(7, cx - 0.05f, cy + 0.01f)
            set(8, cx - 0.05f, cy + 0.03f)
        }

        // Middle (10, 11, 12)
        if (middleExt) {
            set(10, cx - 0.01f, cy - 0.08f)
            set(11, cx, cy - 0.14f)
            set(12, cx + 0.01f, cy - 0.20f)
        } else {
            set(10, cx - 0.02f, cy - 0.04f)
            set(11, cx - 0.02f, cy + 0.01f)
            set(12, cx - 0.02f, cy + 0.04f)
        }

        // Ring (14, 15, 16)
        if (ringExt) {
            set(14, cx + 0.03f, cy - 0.07f)
            set(15, cx + 0.04f, cy - 0.13f)
            set(16, cx + 0.05f, cy - 0.18f)
        } else {
            set(14, cx + 0.02f, cy - 0.03f)
            set(15, cx + 0.02f, cy + 0.02f)
            set(16, cx + 0.02f, cy + 0.05f)
        }

        // Pinky (18, 19, 20)
        if (pinkyExt) {
            set(18, cx + 0.07f, cy - 0.05f)
            set(19, cx + 0.09f, cy - 0.10f)
            set(20, cx + 0.11f, cy - 0.15f)
        } else {
            set(18, cx + 0.06f, cy - 0.01f)
            set(19, cx + 0.06f, cy + 0.03f)
            set(20, cx + 0.05f, cy + 0.05f)
        }
        return pts
    }

    @Test
    fun recognizesHeartThumbsUpVictoryOpenPalmWithDebounceAndCooldown() {
        val clf = HandGestureClassifier(confirmFrames = 2, cooldownMs = 1200L)

        // 1. 单手韩式比心：第 1 帧防抖不发，第 2 帧触发 HEART，冷却期内第 3 帧不重复触发
        val fingerHeart = makeHand(thumbPinchIndex = true)
        assertEquals(LiveBeautyGesture.NONE, clf.update(listOf(fingerHeart), 1000L).triggeredGesture)
        val d2 = clf.update(listOf(fingerHeart), 1066L)
        assertEquals(LiveBeautyGesture.HEART, d2.triggeredGesture)
        assertTrue(d2.hand0X in 0.35f..0.65f && d2.hand0Y in 0.45f..0.75f)
        assertEquals(LiveBeautyGesture.NONE, clf.update(listOf(fingerHeart), 1300L).triggeredGesture)

        // 2. 点赞 Thumbs-Up（不同手势满半冷却窗口即可切换触发）
        val thumbs = makeHand(thumbUp = true)
        assertEquals(LiveBeautyGesture.NONE, clf.update(listOf(thumbs), 1800L).triggeredGesture)
        assertEquals(LiveBeautyGesture.THUMBS_UP, clf.update(listOf(thumbs), 1866L).triggeredGesture)

        // 3. 剪刀手 Victory
        val victory = makeHand(indexExt = true, middleExt = true)
        assertEquals(LiveBeautyGesture.NONE, clf.update(listOf(victory), 2600L).triggeredGesture)
        assertEquals(LiveBeautyGesture.VICTORY, clf.update(listOf(victory), 2666L).triggeredGesture)

        // 4. 五指张开 Open Palm
        val openPalm = makeHand(
            thumbSpread = true,
            indexExt = true,
            middleExt = true,
            ringExt = true,
            pinkyExt = true,
        )
        assertEquals(LiveBeautyGesture.NONE, clf.update(listOf(openPalm), 3400L).triggeredGesture)
        assertEquals(LiveBeautyGesture.OPEN_PALM, clf.update(listOf(openPalm), 3466L).triggeredGesture)

        // 5. 双手比心：双食指在上靠拢、双拇指在下靠拢，同时输出双掌护腰坐标
        val leftHeart = makeHand(cx = 0.40f, cy = 0.55f).apply {
            this[8 * 2] = 0.48f; this[8 * 2 + 1] = 0.40f
            this[4 * 2] = 0.48f; this[4 * 2 + 1] = 0.54f
        }
        val rightHeart = makeHand(cx = 0.60f, cy = 0.55f).apply {
            this[8 * 2] = 0.52f; this[8 * 2 + 1] = 0.40f
            this[4 * 2] = 0.52f; this[4 * 2 + 1] = 0.54f
        }
        assertEquals(LiveBeautyGesture.NONE, clf.update(listOf(leftHeart, rightHeart), 4800L).triggeredGesture)
        val dualRes = clf.update(listOf(leftHeart, rightHeart), 4866L)
        assertEquals(LiveBeautyGesture.HEART, dualRes.triggeredGesture)
        assertTrue(dualRes.hand0X > 0f && dualRes.hand1X > 0f)
    }

    @Test
    fun parsesV36VideoEffectsConfigAndClampsVideoDimensions() {
        val (cw, ch) = VideoBackgroundPlayer.clampDimensions(2160, 3840)
        assertEquals(608, cw)
        assertEquals(1080, ch)

        val parsed = VideoEffectsConfig.parse(
            mapOf(
                "enabled" to true,
                "smoothing" to 0.5,
                "brightness" to 0.0,
                "filter" to "none",
                "virtualBgPreset" to "custom_video",
                "virtualBgVideoPath" to "/data/user/0/app/cache/bg.mp4",
                "chromaKeyEnabled" to true,
                "chromaKeyColor" to "green",
                "chromaKeySimilarity" to 0.40,
                "chromaKeySmoothness" to 0.14,
                "chromaKeyDespill" to 0.80,
                "gestureEffects" to true,
            ),
        )
        assertEquals("custom_video", parsed.virtualBgPreset)
        assertEquals("/data/user/0/app/cache/bg.mp4", parsed.virtualBgVideoPath)
        assertTrue(parsed.chromaKeyEnabled)
        assertTrue(parsed.gestureEffects)
    }

    @Test
    fun portrait9x16AspectCorrectionPreservesIsotropicGestureMetrics() {
        // v3.9.10 (#37): 9:16 竖屏中归一化 X 仅占 Y 像素跨度的 9/16；将方形手掌按 X/aspect 拉伸回竖屏归一化坐标后，
        // 传入 aspect = 9/16 应还原各向同性距离，准确识别单手比心、剪刀手与五指张开。
        val aspect = 9f / 16f
        fun toPortrait(squarePts: FloatArray, cx: Float = 0.50f): FloatArray {
            val out = squarePts.copyOf()
            for (i in 0 until 21) {
                out[i * 2] = cx + (squarePts[i * 2] - cx) / aspect
            }
            return out
        }

        val heart = toPortrait(makeHand(thumbPinchIndex = true))
        val victory = toPortrait(makeHand(indexExt = true, middleExt = true))
        val openPalm = toPortrait(makeHand(thumbSpread = true, indexExt = true, middleExt = true, ringExt = true, pinkyExt = true))

        assertEquals(LiveBeautyGesture.HEART, HandGestureClassifier.classifySingleHand(heart, aspect))
        assertEquals(LiveBeautyGesture.VICTORY, HandGestureClassifier.classifySingleHand(victory, aspect))
        assertEquals(LiveBeautyGesture.OPEN_PALM, HandGestureClassifier.classifySingleHand(openPalm, aspect))

        // 无宽高比修正（aspect=1）时，9:16 竖屏横向拉宽 1.78x 的手掌中，拇指食指横向轻分可能误超出捏合阈值，
        // 而传真实 aspect=9/16 时仍准确判定为比心。
        val subtlePinch = toPortrait(makeHand(thumbPinchIndex = true)).apply {
            // 在物理像素距离 = 0.032（远小于 palmSize * 0.42）但归一化 dx = 0.032 / (9/16) = 0.057
            this[4 * 2] = 0.42f
            this[8 * 2] = 0.476f
            this[4 * 2 + 1] = 0.50f
            this[8 * 2 + 1] = 0.50f
        }
        assertEquals(LiveBeautyGesture.HEART, HandGestureClassifier.classifySingleHand(subtlePinch, aspect))
    }
}
