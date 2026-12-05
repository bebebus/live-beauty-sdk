package io.bebebus.livebeauty

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer

class MulticlassFaceBodyParserTest {

    private fun loadModelBytes(): ByteArray {
        val candidates = listOf(
            File("src/main/assets/${MulticlassFaceBodyParser.MODEL}"),
            File("android/live-beauty/src/main/assets/${MulticlassFaceBodyParser.MODEL}"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("Multiclass ONNX model not found in ${candidates.map { it.absolutePath }}")
        return file.readBytes()
    }

    private fun syntheticPortraitRgba(width: Int, height: Int): ByteBuffer {
        val buf = ByteBuffer.allocate(width * height * 4)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val nx = (x.toFloat() / width) - 0.5f
                val ny = (y.toFloat() / height) - 0.45f
                val d2 = nx * nx * 6f + ny * ny * 4f
                if (d2 < 0.35f) {
                    // Warm portrait skin
                    buf.put(205.toByte())
                    buf.put(158.toByte())
                    buf.put(136.toByte())
                } else {
                    // Studio green/neutral background
                    buf.put(32.toByte())
                    buf.put(120.toByte())
                    buf.put(44.toByte())
                }
                buf.put(0xFF.toByte())
            }
        }
        buf.flip()
        return buf
    }

    @Test
    fun runsQuantizedInt8MulticlassInferenceOnBundledModel() {
        val osName = System.getProperty("os.name").orEmpty().lowercase()
        val osArch = System.getProperty("os.arch").orEmpty().lowercase()
        assumeFalse(
            "ONNX Runtime JVM artifact does not bundle osx-x64 native dylib; covered on Linux x64 CI and Apple Silicon",
            osName.contains("mac") && (osArch == "x86_64" || osArch == "amd64"),
        )
        MulticlassFaceBodyParser(loadModelBytes(), intraOpThreads = 2).use { parser ->
            val logits = FloatArray(MulticlassFaceBodyParser.OUT_FLOATS)
            val t0 = System.nanoTime()
            val out1 = parser.inferLogitsNhwc6(syntheticPortraitRgba(216, 384), 216, 384, logits)
            val firstMs = (System.nanoTime() - t0) / 1_000_000.0
            assertEquals(MulticlassFaceBodyParser.OUT_FLOATS, out1.size)
            assertTrue("Expected all finite logits", out1.all { it.isFinite() })

            val t1 = System.nanoTime()
            val out2 = parser.inferLogitsNhwc6(syntheticPortraitRgba(256, 256), 256, 256, logits)
            val secondMs = (System.nanoTime() - t1) / 1_000_000.0
            assertEquals(MulticlassFaceBodyParser.OUT_FLOATS, out2.size)
            assertTrue("Expected non-trivial dynamic range in logits", (out2.max() - out2.min()) > 1.0f)

            // v3.9.4 (E2/cpuperf-6): Direct ByteBuffer zero-unletterbox path
            val directBuf = ByteBuffer.allocateDirect(MulticlassFaceBodyParser.OUT_FLOATS * 4)
            val lb = parser.inferLogitsDirect(syntheticPortraitRgba(216, 384), 216, 384, directBuf)
            assertEquals(56, lb.padX)
            assertEquals(144, lb.validW)
            assertEquals(MulticlassFaceBodyParser.OUT_FLOATS * 4, directBuf.remaining())
            println("selfie_multiclass_256x256 INT8 benchmark: frame1=%.1fms frame2=%.1fms".format(firstMs, secondMs))
        }
    }

    @Test
    fun aspectPreservingLetterboxAndUnletterboxRoundTripIsExact() {
        // 9:16 portrait (216x384) -> centered 144x256 valid band inside 256x256 with padX=56, padY=0
        val rect = MulticlassFaceBodyParser.computeLetterbox(216, 384)
        assertEquals(56, rect.padX)
        assertEquals(0, rect.padY)
        assertEquals(144, rect.validW)
        assertEquals(256, rect.validH)
        assertTrue(!rect.isFullFrame)

        // Verify left/right padding strips are filled with neutral mid-gray 0.5f and valid center keeps input color
        val rgba = ByteBuffer.allocate(216 * 384 * 4)
        for (i in 0 until 216 * 384) {
            rgba.put(40.toByte()).put(120.toByte()).put(200.toByte()).put(0xFF.toByte())
        }
        rgba.flip()
        val nhwc = FloatArray(MulticlassFaceBodyParser.INPUT_SIDE * MulticlassFaceBodyParser.INPUT_SIDE * 3)
        MulticlassFaceBodyParser.fillLetterboxedNhwc01(rgba, 216, 384, rect, nhwc)
        val padOff = (128 * 256 + 10) * 3
        assertEquals(0.5f, nhwc[padOff], 1e-4f)
        val midOff = (128 * 256 + 128) * 3
        assertEquals(40f / 255f, nhwc[midOff], 1e-3f)
        assertEquals(200f / 255f, nhwc[midOff + 2], 1e-3f)

        // Verify unletterboxLogits maps a hair band placed at the left valid edge (x=padX..padX+validW/4)
        // cleanly back to full-frame x=0..64 without leaking padding logits into the frame
        val rawLogits = FloatArray(MulticlassFaceBodyParser.OUT_FLOATS) { -4f }
        for (y in 0 until 256) {
            for (x in rect.padX until rect.padX + rect.validW) {
                val base = (y * 256 + x) * MulticlassFaceBodyParser.NUM_CLASSES
                val relX = (x - rect.padX).toFloat() / rect.validW
                rawLogits[base + if (relX < 0.25f) 1 else 3] = 5f
            }
        }
        val unboxed = FloatArray(MulticlassFaceBodyParser.OUT_FLOATS)
        MulticlassFaceBodyParser.unletterboxLogits(rawLogits, rect, unboxed)
        val leftHairIdx = (128 * 256 + 20) * MulticlassFaceBodyParser.NUM_CLASSES
        val rightSkinIdx = (128 * 256 + 200) * MulticlassFaceBodyParser.NUM_CLASSES
        assertTrue("Expected left 1/4 hair class logit > 4.5, got ${unboxed[leftHairIdx + 1]}", unboxed[leftHairIdx + 1] > 4.5f)
        assertTrue("Expected right 3/4 skin class logit > 4.5, got ${unboxed[rightSkinIdx + 3]}", unboxed[rightSkinIdx + 3] > 4.5f)
    }
}
