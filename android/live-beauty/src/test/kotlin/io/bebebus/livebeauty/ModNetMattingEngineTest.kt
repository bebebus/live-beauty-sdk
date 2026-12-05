package io.bebebus.livebeauty

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer

class ModNetMattingEngineTest {

    private fun loadModelBytes(): ByteArray {
        val candidates = listOf(
            File("src/main/assets/${ModNetMattingEngine.MODEL}"),
            File("android/live-beauty/src/main/assets/${ModNetMattingEngine.MODEL}"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("MODNet MobileNetV2 ONNX model not found in ${candidates.map { it.absolutePath }}")
        return file.readBytes()
    }

    private fun solidRgba(width: Int, height: Int, r: Int, g: Int, b: Int): ByteBuffer {
        val buf = ByteBuffer.allocate(width * height * 4)
        for (i in 0 until width * height) {
            buf.put(r.toByte())
            buf.put(g.toByte())
            buf.put(b.toByte())
            buf.put(0xFF.toByte())
        }
        buf.flip()
        return buf
    }

    @Test
    fun targetDimensionsAreMultiplesOf32AndPreserveAspect() {
        val (pw, ph) = ModNetMattingEngine.targetDimensions(216, 384)
        assertEquals(0, pw % 32)
        assertEquals(0, ph % 32)
        assertEquals(160, pw)
        assertEquals(288, ph)

        val (hw, hh) = ModNetMattingEngine.targetDimensions(216, 384, ModNetMattingEngine.QualityTier.HIGH.maxLongEdge)
        assertEquals(0, hw % 32)
        assertEquals(0, hh % 32)
        assertEquals(192, hw)
        assertEquals(352, hh)

        val (ew, eh) = ModNetMattingEngine.targetDimensions(216, 384, ModNetMattingEngine.QualityTier.ECO.maxLongEdge)
        assertEquals(0, ew % 32)
        assertEquals(0, eh % 32)
        assertEquals(128, ew)
        assertEquals(224, eh)

        val (lw, lh) = ModNetMattingEngine.targetDimensions(384, 216)
        assertEquals(288, lw)
        assertEquals(160, lh)
    }

    @Test
    fun runsMultiFrameInferenceForPortraitAndLandscape() {
        val osName = System.getProperty("os.name").orEmpty().lowercase()
        val osArch = System.getProperty("os.arch").orEmpty().lowercase()
        assumeFalse(
            "ONNX Runtime JVM artifact does not bundle osx-x64 native dylib; covered on Linux x64 CI and Apple Silicon",
            osName.contains("mac") && (osArch == "x86_64" || osArch == "amd64"),
        )
        ModNetMattingEngine(loadModelBytes(), intraOpThreads = 2).use { engine ->
            val t0 = System.nanoTime()
            val m1 = engine.segmentRgba(solidRgba(216, 384, 30, 140, 30), 216, 384)
            val firstMs = (System.nanoTime() - t0) / 1_000_000.0
            assertEquals(160, m1.width)
            assertEquals(288, m1.height)
            assertEquals(160 * 288, m1.pixels.size)

            val t1 = System.nanoTime()
            val m2 = engine.segmentRgba(solidRgba(216, 384, 32, 142, 32), 216, 384)
            val secondMs = (System.nanoTime() - t1) / 1_000_000.0
            assertEquals(160, m2.width)
            assertEquals(288, m2.height)

            val t2 = System.nanoTime()
            val m3 = engine.segmentRgba(solidRgba(384, 216, 40, 40, 40), 384, 216)
            val landMs = (System.nanoTime() - t2) / 1_000_000.0
            assertEquals(288, m3.width)
            assertEquals(160, m3.height)

            val avgAlpha = m1.pixels.sumOf { it.toInt() and 0xFF }.toDouble() / m1.pixels.size
            assertTrue("Expected low alpha on empty green frame, got $avgAlpha", avgAlpha < 64.0)
            println(
                "MODNet MobileNetV2 INT8 (216x384->160x288) benchmark: frame1=%.1fms frame2=%.1fms land=%.1fms avgAlpha=%.2f"
                    .format(firstMs, secondMs, landMs, avgAlpha),
            )
        }
    }
}
