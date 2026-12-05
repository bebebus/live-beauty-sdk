package io.bebebus.livebeauty

import kotlin.math.hypot
import kotlin.math.max

/**
 * 纯 JVM 21 点单/双掌几何手势识别与护腰坐标提取器（零 Android 依赖，可离线单测）：
 * - 支持识别：`HEART`（双手比心 / 单手比心）、`THUMBS_UP`（点赞）、`VICTORY`（耶/剪刀手）、`OPEN_PALM`（五指张开星尘）；
 * - 内置 2 帧防抖确认与 `1200ms` 同手势冷却窗口，杜绝误触发或粒子刷屏；
 * - 实时提取最多两只手掌的顶向下归一化中心 `(hand0X, hand0Y, hand1X, hand1Y)` 供瘦腰防变形护盾使用。
 */
internal class HandGestureClassifier(
    private val confirmFrames: Int = 2,
    private val cooldownMs: Long = 1200L,
) {

    data class FrameDecision(
        /** 本帧新触发的粒子手势（未触发或在冷却期内为 [LiveBeautyGesture.NONE]）。 */
        val triggeredGesture: LiveBeautyGesture = LiveBeautyGesture.NONE,
        val anchorX: Float = 0.5f,
        val anchorY: Float = 0.5f,
        /** 顶向下归一化手掌中心（无效为 -10f）。 */
        val hand0X: Float = -10f,
        val hand0Y: Float = -10f,
        val hand1X: Float = -10f,
        val hand1Y: Float = -10f,
    )

    private var candidateGesture: LiveBeautyGesture = LiveBeautyGesture.NONE
    private var candidateStreak: Int = 0
    private var lastTriggeredGesture: LiveBeautyGesture = LiveBeautyGesture.NONE
    private var lastTriggerAtMs: Long = Long.MIN_VALUE

    fun reset() {
        candidateGesture = LiveBeautyGesture.NONE
        candidateStreak = 0
        lastTriggeredGesture = LiveBeautyGesture.NONE
        lastTriggerAtMs = Long.MIN_VALUE
    }

    /**
     * @param hands 每只手长度为 `>= 42` 的顶向下归一化坐标数组 `[x0, y0, x1, y1, ..., x20, y20]`（至多取前 2 只手）。
     * @param aspect 画面宽高比 `width / height`（默认 `1f`）；竖屏 9:16 传 `0.5625f` 以消除 X/Y 1.78× 各向异性畸变。
     */
    fun update(hands: List<FloatArray>, nowMs: Long, aspect: Float = 1f): FrameDecision {
        val safeAspect = sanitizeAspect(aspect)
        val validHands = hands.filter { it.size >= 42 }.take(2)
        if (validHands.isEmpty()) {
            candidateGesture = LiveBeautyGesture.NONE
            candidateStreak = 0
            return FrameDecision()
        }

        val c0 = palmCenter(validHands[0])
        val c1 = if (validHands.size >= 2) palmCenter(validHands[1]) else null

        var rawGesture = LiveBeautyGesture.NONE
        var gx = c0.first
        var gy = c0.second

        if (validHands.size >= 2) {
            val twoHeart = detectTwoHandHeart(validHands[0], validHands[1], safeAspect)
            if (twoHeart != null) {
                rawGesture = LiveBeautyGesture.HEART
                gx = twoHeart.first
                gy = twoHeart.second
            }
        }

        if (rawGesture == LiveBeautyGesture.NONE) {
            for (i in validHands.indices) {
                val single = classifySingleHand(validHands[i], safeAspect)
                if (single != LiveBeautyGesture.NONE) {
                    rawGesture = single
                    val tipAnchor = gestureAnchor(validHands[i], single)
                    gx = tipAnchor.first
                    gy = tipAnchor.second
                    break
                }
            }
        }

        var fired = LiveBeautyGesture.NONE
        if (rawGesture == LiveBeautyGesture.NONE) {
            candidateGesture = LiveBeautyGesture.NONE
            candidateStreak = 0
        } else {
            if (rawGesture == candidateGesture) {
                candidateStreak++
            } else {
                candidateGesture = rawGesture
                candidateStreak = 1
            }
            val cooledDown = lastTriggerAtMs == Long.MIN_VALUE ||
                nowMs - lastTriggerAtMs >= cooldownMs ||
                (rawGesture != lastTriggeredGesture && nowMs - lastTriggerAtMs >= cooldownMs / 2)
            if (candidateStreak >= confirmFrames && cooledDown) {
                fired = rawGesture
                lastTriggeredGesture = rawGesture
                lastTriggerAtMs = nowMs
            }
        }

        return FrameDecision(
            triggeredGesture = fired,
            anchorX = gx.coerceIn(0.05f, 0.95f),
            anchorY = gy.coerceIn(0.05f, 0.95f),
            hand0X = c0.first,
            hand0Y = c0.second,
            hand1X = c1?.first ?: -10f,
            hand1Y = c1?.second ?: -10f,
        )
    }

    companion object {
        private const val WRIST = 0
        private const val THUMB_MCP = 2
        private const val THUMB_IP = 3
        private const val THUMB_TIP = 4
        private const val INDEX_MCP = 5
        private const val INDEX_PIP = 6
        private const val INDEX_TIP = 8
        private const val MIDDLE_MCP = 9
        private const val MIDDLE_PIP = 10
        private const val MIDDLE_TIP = 12
        private const val RING_MCP = 13
        private const val RING_PIP = 14
        private const val RING_TIP = 16
        private const val PINKY_MCP = 17
        private const val PINKY_PIP = 18
        private const val PINKY_TIP = 20

        private fun sanitizeAspect(aspect: Float): Float =
            if (aspect.isFinite() && aspect > 0.1f && aspect < 10f) aspect else 1f

        private fun x(pts: FloatArray, i: Int): Float = pts[i * 2]
        private fun y(pts: FloatArray, i: Int): Float = pts[i * 2 + 1]

        private fun dist(pts: FloatArray, a: Int, b: Int, aspect: Float = 1f): Float =
            hypot((x(pts, a) - x(pts, b)) * aspect, y(pts, a) - y(pts, b))

        internal fun palmCenter(pts: FloatArray): Pair<Float, Float> {
            val cx = 0.25f * (x(pts, WRIST) + x(pts, INDEX_MCP) + x(pts, MIDDLE_MCP) + x(pts, PINKY_MCP))
            val cy = 0.25f * (y(pts, WRIST) + y(pts, INDEX_MCP) + y(pts, MIDDLE_MCP) + y(pts, PINKY_MCP))
            return cx.coerceIn(0f, 1f) to cy.coerceIn(0f, 1f)
        }

        private fun palmSize(pts: FloatArray, aspect: Float = 1f): Float =
            max(max(dist(pts, WRIST, MIDDLE_MCP, aspect), dist(pts, INDEX_MCP, PINKY_MCP, aspect)), 0.03f)

        private fun isExtended(pts: FloatArray, mcp: Int, pip: Int, tip: Int, aspect: Float = 1f): Boolean {
            val dTip = dist(pts, WRIST, tip, aspect)
            val dPip = dist(pts, WRIST, pip, aspect)
            val dMcp = dist(pts, WRIST, mcp, aspect)
            return dTip > dPip * 1.14f && dTip > dMcp * 1.32f
        }

        private fun isCurled(pts: FloatArray, mcp: Int, pip: Int, tip: Int, aspect: Float = 1f): Boolean {
            val dTip = dist(pts, WRIST, tip, aspect)
            val dPip = dist(pts, WRIST, pip, aspect)
            return dTip < dPip * 1.06f || dTip < dist(pts, WRIST, mcp, aspect) * 1.18f
        }

        private fun detectTwoHandHeart(h0: FloatArray, h1: FloatArray, aspect: Float = 1f): Pair<Float, Float>? {
            val safeAspect = sanitizeAspect(aspect)
            val scale = 0.5f * (palmSize(h0, safeAspect) + palmSize(h1, safeAspect))
            val indexDist = hypot((x(h0, INDEX_TIP) - x(h1, INDEX_TIP)) * safeAspect, y(h0, INDEX_TIP) - y(h1, INDEX_TIP))
            val thumbDist = hypot((x(h0, THUMB_TIP) - x(h1, THUMB_TIP)) * safeAspect, y(h0, THUMB_TIP) - y(h1, THUMB_TIP))
            val wristDist = hypot((x(h0, WRIST) - x(h1, WRIST)) * safeAspect, y(h0, WRIST) - y(h1, WRIST))
            val avgIndexY = 0.5f * (y(h0, INDEX_TIP) + y(h1, INDEX_TIP))
            val avgThumbY = 0.5f * (y(h0, THUMB_TIP) + y(h1, THUMB_TIP))
            // 双手食指尖靠拢在上、拇指尖靠拢在下，且双腕分开构成心形拱门
            if (indexDist < scale * 1.05f &&
                thumbDist < scale * 1.05f &&
                wristDist > scale * 0.75f &&
                avgIndexY < avgThumbY - scale * 0.18f
            ) {
                val cx = 0.25f * (x(h0, INDEX_TIP) + x(h1, INDEX_TIP) + x(h0, THUMB_TIP) + x(h1, THUMB_TIP))
                val cy = 0.5f * (avgIndexY + avgThumbY)
                return cx to cy
            }
            return null
        }

        internal fun classifySingleHand(pts: FloatArray, aspect: Float = 1f): LiveBeautyGesture {
            val safeAspect = sanitizeAspect(aspect)
            val pSize = palmSize(pts, safeAspect)
            val indexExt = isExtended(pts, INDEX_MCP, INDEX_PIP, INDEX_TIP, safeAspect)
            val middleExt = isExtended(pts, MIDDLE_MCP, MIDDLE_PIP, MIDDLE_TIP, safeAspect)
            val ringExt = isExtended(pts, RING_MCP, RING_PIP, RING_TIP, safeAspect)
            val pinkyExt = isExtended(pts, PINKY_MCP, PINKY_PIP, PINKY_TIP, safeAspect)

            val indexCurled = isCurled(pts, INDEX_MCP, INDEX_PIP, INDEX_TIP, safeAspect)
            val middleCurled = isCurled(pts, MIDDLE_MCP, MIDDLE_PIP, MIDDLE_TIP, safeAspect)
            val ringCurled = isCurled(pts, RING_MCP, RING_PIP, RING_TIP, safeAspect)
            val pinkyCurled = isCurled(pts, PINKY_MCP, PINKY_PIP, PINKY_TIP, safeAspect)

            // 1. 单手韩式比心（拇指尖与食指尖交叉捏合，中指/无名指/小指弯曲）
            val thumbIndexPinch = dist(pts, THUMB_TIP, INDEX_TIP, safeAspect) < pSize * 0.42f
            val pinchAbovePalm = minOf(y(pts, THUMB_TIP), y(pts, INDEX_TIP)) < y(pts, INDEX_MCP)
            if (thumbIndexPinch && pinchAbovePalm && middleCurled && ringCurled && pinkyCurled) {
                return LiveBeautyGesture.HEART
            }

            // 2. 点赞 Thumbs-Up（拇指竖直向上伸展，其余四指握拳）
            val thumbExtended = dist(pts, THUMB_MCP, THUMB_TIP, safeAspect) > pSize * 0.55f &&
                y(pts, THUMB_TIP) < y(pts, THUMB_IP) - pSize * 0.14f &&
                y(pts, THUMB_TIP) < y(pts, INDEX_MCP) - pSize * 0.10f
            if (thumbExtended && indexCurled && middleCurled && ringCurled && pinkyCurled) {
                return LiveBeautyGesture.THUMBS_UP
            }

            // 3. 剪刀手 Victory（食指与中指伸直张开成 V，无名指与小指弯曲）
            if (indexExt && middleExt && ringCurled && pinkyCurled &&
                dist(pts, INDEX_TIP, MIDDLE_TIP, safeAspect) > pSize * 0.26f
            ) {
                return LiveBeautyGesture.VICTORY
            }

            // 4. 五指张开 Open Palm（四指全伸展 + 拇指张开）
            val thumbOut = dist(pts, THUMB_TIP, INDEX_MCP, safeAspect) > pSize * 0.45f
            val spreadWide = dist(pts, INDEX_TIP, PINKY_TIP, safeAspect) > pSize * 0.55f
            if (thumbOut && indexExt && middleExt && ringExt && pinkyExt && spreadWide) {
                return LiveBeautyGesture.OPEN_PALM
            }

            return LiveBeautyGesture.NONE
        }

        private fun gestureAnchor(pts: FloatArray, g: LiveBeautyGesture): Pair<Float, Float> = when (g) {
            LiveBeautyGesture.HEART ->
                (0.5f * (x(pts, THUMB_TIP) + x(pts, INDEX_TIP))) to (0.5f * (y(pts, THUMB_TIP) + y(pts, INDEX_TIP)))
            LiveBeautyGesture.THUMBS_UP -> x(pts, THUMB_TIP) to y(pts, THUMB_TIP)
            LiveBeautyGesture.VICTORY ->
                (0.5f * (x(pts, INDEX_TIP) + x(pts, MIDDLE_TIP))) to (0.5f * (y(pts, INDEX_TIP) + y(pts, MIDDLE_TIP)))
            else -> palmCenter(pts)
        }
    }
}
