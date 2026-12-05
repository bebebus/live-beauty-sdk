package io.bebebus.livebeauty

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class FaceOcclusionAndRetouchTest {

    @Test
    fun occlusionDetectorKeepsCleanSkinVisibleAndMasksForeignObject() {
        val w = 128
        val h = 128
        val buf = ByteBuffer.allocateDirect(w * h * 4)
        // 整张人脸填自然暖肤色 (215, 175, 152)
        for (y in 0 until h) {
            for (x in 0 until w) {
                // 在右颊放一块黑色麦克风/蓝绿色水杯异物块 (x in 70..92, y in 58..88)
                val isForeign = x in 70..92 && y in 58..88
                if (isForeign) {
                    buf.put(22.toByte())
                    buf.put(140.toByte())
                    buf.put(180.toByte())
                    buf.put(255.toByte())
                } else {
                    buf.put(215.toByte())
                    buf.put(175.toByte())
                    buf.put(152.toByte())
                    buf.put(255.toByte())
                }
            }
        }
        buf.rewind()

        val detector = FaceOcclusionDetector(maskWidth = 64, maskHeight = 64)
        val face = FaceOcclusionDetector.FaceBounds(0.15f, 0.15f, 0.85f, 0.85f)
        val mask = detector.detect(buf, w, h, face)

        assertEquals(64, mask.width)
        assertEquals(64, mask.height)

        // 左颊干净皮肤区应几乎完全可见 (> 240)
        val cleanVis = mask.pixels[34 * 64 + 22].toInt() and 0xFF
        // 右颊异物中心应明显判为遮挡 (< 80)
        val occludedVis = mask.pixels[36 * 64 + 40].toInt() and 0xFF
        assertTrue("Clean cheek should remain visible, got $cleanVis", cleanVis >= 240)
        assertTrue("Foreign object center should be occluded, got $occludedVis", occludedVis <= 80)
    }

    @Test
    fun occlusionDetectorExemptsEyesAndMouthFeatures() {
        val w = 128
        val h = 128
        val buf = ByteBuffer.allocateDirect(w * h * 4)
        for (y in 0 until h) {
            for (x in 0 until w) {
                // 模拟深色眼球在 relY=0.35, relX=0.32 附近
                val isEye = x in 46..52 && y in 46..50
                if (isEye) {
                    buf.put(45.toByte())
                    buf.put(40.toByte())
                    buf.put(38.toByte())
                    buf.put(255.toByte())
                } else {
                    buf.put(210.toByte())
                    buf.put(170.toByte())
                    buf.put(148.toByte())
                    buf.put(255.toByte())
                }
            }
        }
        buf.rewind()

        val detector = FaceOcclusionDetector(64, 64)
        val face = FaceOcclusionDetector.FaceBounds(0.15f, 0.15f, 0.85f, 0.85f)
        val mask = detector.detect(buf, w, h, face)
        val eyeVis = mask.pixels[24 * 64 + 24].toInt() and 0xFF
        assertTrue("Eyes must not be falsely occluded, got $eyeVis", eyeVis >= 220)
    }

    @Test
    fun faceRoiRetouchHealsRedBlemishAndProtectsEyes() {
        val w = 128
        val h = 128
        val buf = ByteBuffer.allocateDirect(w * h * 4)
        for (y in 0 until h) {
            for (x in 0 until w) {
                // 面颊处放一个明显红暗痘印 (x in 44..48, y in 66..70)
                val isBlemish = x in 44..48 && y in 66..70
                if (isBlemish) {
                    buf.put(195.toByte())
                    buf.put(125.toByte())
                    buf.put(115.toByte())
                    buf.put(255.toByte())
                } else {
                    buf.put(215.toByte())
                    buf.put(175.toByte())
                    buf.put(152.toByte())
                    buf.put(255.toByte())
                }
            }
        }
        buf.rewind()

        val engine = FaceRoiRetouchEngine(roiSize = 64)
        val face = FaceOcclusionDetector.FaceBounds(0.10f, 0.10f, 0.90f, 0.90f)
        val res = engine.compute(buf, w, h, face, retouchStrength = 0.85f)
        assertNotNull(res)
        res!!

        // 眼区像素置信度必须为 0，且残差严格归零 (128)
        val eyeIdx = (22 * 64 + 22) * 4
        assertEquals(0, res.rgba[eyeIdx + 3].toInt() and 0xFF)
        assertEquals(128, res.rgba[eyeIdx].toInt() and 0xFF)

        // 痘印中心像素置信度 > 0 且绿色/蓝色补偿正向抬升、消除多余发红
        val bx = (((46f / 128f) - face.left) / face.width * 64f).toInt().coerceIn(0, 63)
        val by = (((68f / 128f) - face.top) / face.height * 64f).toInt().coerceIn(0, 63)
        val bIdx = (by * 64 + bx) * 4
        val conf = res.rgba[bIdx + 3].toInt() and 0xFF
        val dG = (res.rgba[bIdx + 1].toInt() and 0xFF) - 128
        val dR = (res.rgba[bIdx].toInt() and 0xFF) - 128
        assertTrue("Blemish cheek confidence should be positive, got $conf", conf > 100)
        assertTrue("Red blemish should lift green relative to red (dG=$dG, dR=$dR)", dG > dR)
    }
}
