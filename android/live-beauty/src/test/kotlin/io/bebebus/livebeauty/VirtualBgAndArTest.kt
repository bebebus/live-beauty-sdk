package io.bebebus.livebeauty

import android.media.ExifInterface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class VirtualBgAndArTest {

    @Test
    fun virtualBgSampleSizeCapsCustomImagesSafely() {
        assertEquals(1, VirtualBackgroundManager.computeInSampleSize(720, 1280, maxSide = 1080))
        assertEquals(2, VirtualBackgroundManager.computeInSampleSize(2400, 3200, maxSide = 1080))
        assertEquals(4, VirtualBackgroundManager.computeInSampleSize(4000, 6000, maxSide = 1080))
    }

    @Test
    fun expressionTriggerReactsSmoothlyToSmileBrowAndJaw() {
        val trigger = FaceExpressionTrigger()
        val neutral = trigger.update(FaceExpressionTrigger.BlendshapeSample())
        assertEquals("none", neutral.activeTrigger)
        assertEquals(1f, neutral.scaleMultiplier, 1e-4f)

        // 连续几帧微笑后应激活 smile 触发并带来弹性放大
        var res = neutral
        val smileSample = FaceExpressionTrigger.fromScoreMap(
            mapOf("mouthSmileLeft" to 0.85f, "mouthSmileRight" to 0.88f),
        )
        repeat(6) { res = trigger.update(smileSample) }
        assertEquals("smile", res.activeTrigger)
        assertTrue("Expected smile scale boost > 1.05, got ${res.scaleMultiplier}", res.scaleMultiplier > 1.05f)
        assertTrue("Expected slight upward bounce, got ${res.offsetYBoost}", res.offsetYBoost < -0.005f)

        // 张嘴覆盖优先级高于微笑
        val jawSample = FaceExpressionTrigger.fromScoreMap(mapOf("jawOpen" to 0.90f))
        repeat(6) { res = trigger.update(jawSample) }
        assertEquals("mouth_open", res.activeTrigger)
        assertEquals(1f, res.opacityBoost, 1e-4f)

        // 鼓腮与吐舌也能激活对应触发且常驻不透明度恒为 1.0
        trigger.reset()
        val puffSample = FaceExpressionTrigger.fromScoreMap(mapOf("cheekPuff" to 0.90f))
        repeat(6) { res = trigger.update(puffSample) }
        assertEquals("cheek_puff", res.activeTrigger)
        assertTrue(res.scaleMultiplier > 1.05f)

        trigger.reset()
        val tongueSample = FaceExpressionTrigger.fromScoreMap(mapOf("tongueOut" to 0.92f))
        repeat(6) { res = trigger.update(tongueSample) }
        assertEquals("tongue_out", res.activeTrigger)
        assertEquals(1f, res.opacityBoost, 1e-4f)
    }

    @Test
    fun arAccessorySpecsExistForAllBuiltInAccessories() {
        assertNull(ArAccessoryManager.specFor(ArAccessoryManager.ACCESSORY_NONE))
        for (id in listOf(
            ArAccessoryManager.ACCESSORY_SUNGLASSES,
            ArAccessoryManager.ACCESSORY_BUNNY_EARS,
            ArAccessoryManager.ACCESSORY_STAR_CROWN,
            ArAccessoryManager.ACCESSORY_ANGEL_HALO,
        )) {
            val spec = ArAccessoryManager.specFor(id)
            assertNotNull("Missing spec for $id", spec)
            assertTrue("Expected headOcclusion enabled for $id", spec!!.headOcclusion)
        }
        assertEquals(
            Ar3dMeshPreset.CURVED_GLASSES,
            ArAccessoryManager.specFor(ArAccessoryManager.ACCESSORY_SUNGLASSES)?.meshPreset,
        )
        assertEquals(
            Ar3dMeshPreset.CURVED_TIARA,
            ArAccessoryManager.specFor(ArAccessoryManager.ACCESSORY_STAR_CROWN)?.meshPreset,
        )
    }

    @Test
    fun v3910AuditFixesVbgSubImageNotifyExifMappingLutTempFilesAndVideoEosLoopGuard() {
        // #31: texSubImage2D 刷新动态极光帧后必须返回 true 通知 C++ 刷新 virtualBgGeneration
        assertTrue(VirtualBackgroundManager.shouldNotifyTextureChanged(subImageUpdated = true))
        assertFalse(VirtualBackgroundManager.shouldNotifyTextureChanged(subImageUpdated = false))

        // #8/#31: VirtualBackgroundManager.close 后继续调用 sync 不得抛 RejectedExecutionException
        val mgr = VirtualBackgroundManager()
        mgr.close(contextAlive = false)
        assertTrue(mgr.isClosed)
        assertFalse(mgr.sync(VirtualBackgroundManager.PRESET_STUDIO_WARM, "", "", 1000L))

        // #35: 所有 8 种 JPEG EXIF 方向映射到正确的 (postRotateDegrees, postScaleX, postScaleY)
        assertEquals(Triple(0f, 1f, 1f), VirtualBackgroundManager.exifRotationAndFlip(ExifInterface.ORIENTATION_NORMAL))
        assertEquals(Triple(0f, -1f, 1f), VirtualBackgroundManager.exifRotationAndFlip(ExifInterface.ORIENTATION_FLIP_HORIZONTAL))
        assertEquals(Triple(180f, 1f, 1f), VirtualBackgroundManager.exifRotationAndFlip(ExifInterface.ORIENTATION_ROTATE_180))
        assertEquals(Triple(180f, -1f, 1f), VirtualBackgroundManager.exifRotationAndFlip(ExifInterface.ORIENTATION_FLIP_VERTICAL))
        assertEquals(Triple(90f, -1f, 1f), VirtualBackgroundManager.exifRotationAndFlip(ExifInterface.ORIENTATION_TRANSPOSE))
        assertEquals(Triple(90f, 1f, 1f), VirtualBackgroundManager.exifRotationAndFlip(ExifInterface.ORIENTATION_ROTATE_90))
        assertEquals(Triple(270f, -1f, 1f), VirtualBackgroundManager.exifRotationAndFlip(ExifInterface.ORIENTATION_TRANSVERSE))
        assertEquals(Triple(270f, 1f, 1f), VirtualBackgroundManager.exifRotationAndFlip(ExifInterface.ORIENTATION_ROTATE_270))

        // #36: 空/损坏视频（0 渲染帧即 EOS）不得死循环重播；正常视频（>0 帧）循环，收到停止标志停止
        assertFalse(VideoBackgroundPlayer.shouldLoopOnEos(renderedFramesInPass = 0, stopRequested = false))
        assertTrue(VideoBackgroundPlayer.shouldLoopOnEos(renderedFramesInPass = 30, stopRequested = false))
        assertFalse(VideoBackgroundPlayer.shouldLoopOnEos(renderedFramesInPass = 30, stopRequested = true))

        // #33: LutLoader 并发临时文件互不冲突且 release() 关闭后安全丢弃后续请求
        val tmpDir = Files.createTempDirectory("lutloader-test").toFile()
        try {
            val f1 = LutLoader.createTempDownloadFile(tmpDir, "abcdef")
            val f2 = LutLoader.createTempDownloadFile(tmpDir, "abcdef")
            assertNotEquals("Concurrent temp download files must be unique", f1.name, f2.name)
            assertTrue(f1.name.startsWith("abcdef.") && f1.name.endsWith(".part"))
            f1.delete(); f2.delete()

            val loader = LutLoader(tmpDir, null)
            assertFalse(loader.isReleased)
            loader.release()
            assertTrue(loader.isReleased)
            loader.request("https://example.com/lut.png")
            loader.restart { "https://example.com/lut.png" }
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
