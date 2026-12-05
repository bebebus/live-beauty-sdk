package io.bebebus.livebeauty

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

/**
 * 验证 [LiveBeautyCppEngine] 与开源 `live-beauty-sdk v2.0.0` AAR（`io.bebebus.livebeauty.NativeBeautyBridge`）的
 * 标量打包契约、ROI 矩形校验、按需跟踪谓词以及无 `.so`（JVM/x86_64 模拟器）安全回退语义。
 */
class LiveBeautyCppEngineTest {

    @Test
    fun packConfigScalarsMatchesSdkBridgeExactlyAcrossAll51Fields() {
        // 为全部 51 个标量赋予互不相同的数值，确保任何一个下标错位都会立刻暴露。
        val appCfg = VideoEffectsConfig(
            enabled = true,
            smoothing = 0.01f,
            brightness = 0.02f,
            filter = "warm",
            skinOnly = true,
            sharpness = 0.03f,
            saturation = 1.04f,
            filterIntensity = 0.05f,
            compareOriginal = false,
            faceSlim = 0.06f,
            eyeEnlarge = 0.07f,
            whiten = 0.08f,
            rosy = 0.09f,
            waistSlim = 0.10f,
            bustEnhance = 0.11f,
            legLengthen = 0.12f,
            shoulderSlim = 0.13f,
            neckLengthen = 0.14f,
            chinShape = -0.15f,
            foreheadShape = 0.16f,
            noseSlim = 0.17f,
            vFace = 0.18f,
            faceNarrow = 0.19f,
            faceSmall = 0.20f,
            cheekboneSlim = 0.21f,
            eyeDistance = -0.22f,
            eyeCorner = 0.23f,
            noseLength = -0.24f,
            mouthSize = 0.25f,
            mouthSmile = 0.26f,
            cranialTop = 0.27f,
            darkCircles = 0.28f,
            brightEyes = 0.29f,
            teethWhiten = 0.30f,
            nasolabial = 0.31f,
            backgroundBlur = 0.32f,
            lutUrl = "asset://luts/natural_studio.png",
            lutIntensity = 0.33f,
            skinTexture = 0.34f,
            radiance = 0.35f,
            lipstick = 0.36f,
            blush = 0.37f,
            eyebrow = 0.38f,
            eyeshadow = 0.39f,
            eyeliner = 0.40f,
            aegyoSal = 0.41f,
            contour = 0.42f,
            highlight = 0.43f,
            contactLens = 0.44f,
            catchlight = 0.45f,
            relight = 0.46f,
            relightStyle = "studio_softbox",
            oilControl = 0.47f,
            neckTone = 0.48f,
            ambientMakeupBlend = 0.49f,
            matteTemporal = 0.50f,
            blemishRemove = 0.51f,
            performanceTier = "ultra",
            hairDye = 0.52f,
            hairShine = 0.53f,
            bloom = 0.34f,
            filmGrain = 0.12f,
            colorTemp = -0.25f,
            colorTint = 0.18f,
            autoWhiteBalance = 0.72f,
        )
        val sdkCfg = VideoEffectsConfig(
            enabled = appCfg.enabled,
            smoothing = appCfg.smoothing,
            brightness = appCfg.brightness,
            filter = appCfg.filter,
            skinOnly = appCfg.skinOnly,
            sharpness = appCfg.sharpness,
            saturation = appCfg.saturation,
            filterIntensity = appCfg.filterIntensity,
            compareOriginal = appCfg.compareOriginal,
            faceSlim = appCfg.faceSlim,
            eyeEnlarge = appCfg.eyeEnlarge,
            whiten = appCfg.whiten,
            rosy = appCfg.rosy,
            waistSlim = appCfg.waistSlim,
            bustEnhance = appCfg.bustEnhance,
            legLengthen = appCfg.legLengthen,
            shoulderSlim = appCfg.shoulderSlim,
            neckLengthen = appCfg.neckLengthen,
            chinShape = appCfg.chinShape,
            foreheadShape = appCfg.foreheadShape,
            noseSlim = appCfg.noseSlim,
            vFace = appCfg.vFace,
            faceNarrow = appCfg.faceNarrow,
            faceSmall = appCfg.faceSmall,
            cheekboneSlim = appCfg.cheekboneSlim,
            eyeDistance = appCfg.eyeDistance,
            eyeCorner = appCfg.eyeCorner,
            noseLength = appCfg.noseLength,
            mouthSize = appCfg.mouthSize,
            mouthSmile = appCfg.mouthSmile,
            cranialTop = appCfg.cranialTop,
            darkCircles = appCfg.darkCircles,
            brightEyes = appCfg.brightEyes,
            teethWhiten = appCfg.teethWhiten,
            nasolabial = appCfg.nasolabial,
            backgroundBlur = appCfg.backgroundBlur,
            lutUrl = appCfg.lutUrl,
            lutIntensity = appCfg.lutIntensity,
            skinTexture = appCfg.skinTexture,
            radiance = appCfg.radiance,
            lipstick = appCfg.lipstick,
            blush = appCfg.blush,
            eyebrow = appCfg.eyebrow,
            eyeshadow = appCfg.eyeshadow,
            eyeliner = appCfg.eyeliner,
            aegyoSal = appCfg.aegyoSal,
            contour = appCfg.contour,
            highlight = appCfg.highlight,
            contactLens = appCfg.contactLens,
            catchlight = appCfg.catchlight,
            relight = appCfg.relight,
            relightStyle = appCfg.relightStyle,
            oilControl = appCfg.oilControl,
            neckTone = appCfg.neckTone,
            ambientMakeupBlend = appCfg.ambientMakeupBlend,
            matteTemporal = appCfg.matteTemporal,
            blemishRemove = appCfg.blemishRemove,
            performanceTier = appCfg.performanceTier,
            hairDye = appCfg.hairDye,
            hairShine = appCfg.hairShine,
            bloom = appCfg.bloom,
            filmGrain = appCfg.filmGrain,
            colorTemp = appCfg.colorTemp,
            colorTint = appCfg.colorTint,
            autoWhiteBalance = appCfg.autoWhiteBalance,
        )

        val actual = LiveBeautyCppEngine.packConfigScalars(appCfg)
        val expected = NativeBeautyBridge.packConfigScalars(sdkCfg)
        assertEquals(58, actual.size)
        assertEquals(LiveBeautyCppEngine.SCALAR_COUNT, actual.size)
        assertEquals(expected.size, actual.size)
        assertArrayEquals(expected, actual, 0f)
    }

    @Test
    fun idleHeavyWorkersReleaseAfterGraceWindow() {
        assertFalse(LiveBeautyCppEngine.shouldReleaseIdleWorker(wanted = true, idleSinceMs = 1000L, nowMs = 99999L))
        assertFalse(LiveBeautyCppEngine.shouldReleaseIdleWorker(wanted = false, idleSinceMs = Long.MIN_VALUE, nowMs = 10000L))
        assertFalse(LiveBeautyCppEngine.shouldReleaseIdleWorker(wanted = false, idleSinceMs = 1000L, nowMs = 5999L))
        assertTrue(LiveBeautyCppEngine.shouldReleaseIdleWorker(wanted = false, idleSinceMs = 1000L, nowMs = 6000L))
    }

    @Test
    fun multiclassParserRunsForMakeupOcclusionAsWellAsHairStyling() {
        assertFalse(LiveBeautyCppEngine.shouldRunMulticlassParser(VideoEffectsConfig(enabled = true, smoothing = 0.6f), true, 0))
        assertTrue(LiveBeautyCppEngine.shouldRunMulticlassParser(VideoEffectsConfig(enabled = true, lipstick = 0.4f), true, 0))
        assertTrue(LiveBeautyCppEngine.shouldRunMulticlassParser(VideoEffectsConfig(enabled = true, hairDye = 0.5f), true, 1))
        assertFalse(LiveBeautyCppEngine.shouldRunMulticlassParser(VideoEffectsConfig(enabled = true, lipstick = 0.4f), true, 2))
        assertFalse(LiveBeautyCppEngine.shouldRunMulticlassParser(VideoEffectsConfig(enabled = true, lipstick = 0.4f, compareOriginal = true), true, 0))
    }

    @Test
    fun roiToCropRectSanitizesInvalidAndFullFrameBounds() {
        assertEquals(FaceRoiSelector.CropRect.FULL, LiveBeautyCppEngine.roiToCropRect(floatArrayOf(0f, 0f, 1f, 1f)))
        assertEquals(FaceRoiSelector.CropRect.FULL, LiveBeautyCppEngine.roiToCropRect(floatArrayOf(Float.NaN, 0f, 0.5f, 0.5f)))
        assertEquals(FaceRoiSelector.CropRect.FULL, LiveBeautyCppEngine.roiToCropRect(floatArrayOf(-0.1f, 0.1f, 0.5f, 0.5f)))
        assertEquals(FaceRoiSelector.CropRect.FULL, LiveBeautyCppEngine.roiToCropRect(floatArrayOf(0.8f, 0.1f, 0.5f, 0.5f)))
        assertEquals(FaceRoiSelector.CropRect.FULL, LiveBeautyCppEngine.roiToCropRect(floatArrayOf(0.2f, 0.2f, 0.005f, 0.5f)))
        assertEquals(FaceRoiSelector.CropRect.FULL, LiveBeautyCppEngine.roiToCropRect(floatArrayOf(0.2f, 0.2f)))

        val sub = LiveBeautyCppEngine.roiToCropRect(floatArrayOf(0.25f, 0.15f, 0.5f, 0.4f))
        assertFalse(sub.isFullFrame)
        assertEquals(0.25f, sub.left, 1e-6f)
        assertEquals(0.15f, sub.top, 1e-6f)
        assertEquals(0.5f, sub.width, 1e-6f)
        assertEquals(0.4f, sub.height, 1e-6f)
    }

    @Test
    fun trackerDemandPredicatesCoverAllFeatureGroups() {
        val off = VideoEffectsConfig.original
        assertFalse(LiveBeautyCppEngine.needsFace(off))
        assertFalse(LiveBeautyCppEngine.needsBody(off))
        assertFalse(LiveBeautyCppEngine.needsSegmentation(off))
        assertFalse(LiveBeautyCppEngine.needsMakeupAtlases(off))

        val smoothOnly = VideoEffectsConfig(enabled = true, smoothing = 0.5f)
        assertFalse(LiveBeautyCppEngine.needsFace(smoothOnly))
        assertTrue(LiveBeautyCppEngine.needsFace(smoothOnly.copy(skinOnly = true)))
        assertTrue(LiveBeautyCppEngine.needsFace(VideoEffectsConfig(enabled = true, cranialTop = 0.4f)))
        assertTrue(LiveBeautyCppEngine.needsFace(VideoEffectsConfig(enabled = true, lipstick = 0.3f)))
        assertTrue(LiveBeautyCppEngine.needsFace(VideoEffectsConfig(enabled = true, relight = 0.5f)))
        assertTrue(LiveBeautyCppEngine.needsFace(VideoEffectsConfig(enabled = true, oilControl = 0.4f)))
        assertTrue(LiveBeautyCppEngine.needsFace(VideoEffectsConfig(enabled = true, neckTone = 0.5f)))
        assertTrue(LiveBeautyCppEngine.needsFace(VideoEffectsConfig(enabled = true, blemishRemove = 0.5f)))
        assertTrue(LiveBeautyCppEngine.needsFace(VideoEffectsConfig(enabled = true, hairDye = 0.6f)))
        assertTrue(LiveBeautyCppEngine.needsFace(VideoEffectsConfig(enabled = true, hairShine = 0.4f)))
        assertTrue(LiveBeautyCppEngine.needsFace(VideoEffectsConfig(enabled = true, backgroundBlur = 0.5f)))
        assertTrue(LiveBeautyCppEngine.needsFace(VideoEffectsConfig(enabled = true, virtualBgPreset = "studio_warm")))
        assertTrue(LiveBeautyCppEngine.needsMakeupAtlases(VideoEffectsConfig(enabled = true, catchlight = 0.5f)))
        assertTrue(LiveBeautyCppEngine.needsBody(VideoEffectsConfig(enabled = true, neckLengthen = 0.3f)))
        assertTrue(LiveBeautyCppEngine.needsSegmentation(VideoEffectsConfig(enabled = true, backgroundBlur = 0.6f)))
        assertEquals(66L, LiveBeautyCppEngine.resolveSegIntervalMs(BeautyPerfStats(loadLevel = 1)))
        assertEquals(100L, LiveBeautyCppEngine.resolveSegIntervalMs(BeautyPerfStats(loadLevel = 2)))

        // Warm tungsten scene ambient RGB estimation (sat=0.312 < 0.35) returns R > B cleanly bounded within [0.75, 1.25]
        val warmBuf = ByteBuffer.allocate(16 * 16 * 4)
        repeat(16 * 16) {
            warmBuf.put(215.toByte()).put(185.toByte()).put(148.toByte()).put(255.toByte())
        }
        val amb = LiveBeautyCppEngine.estimateAmbientRgb(warmBuf, 16, 16)
        assertTrue(amb[0] > amb[2] + 0.15f)
        assertTrue(amb[0] in 0.75f..1.25f && amb[1] in 0.75f..1.25f && amb[2] in 0.75f..1.25f)

        // Plain whitening / smoothing / makeup must NOT run 5Hz CPU HairSegmenter (prevents beard/eyebrow dark cutouts)
        val plainWhiten = VideoEffectsConfig(enabled = true, skinOnly = true, smoothing = 0.7f, whiten = 0.75f, contour = 0.3f)
        assertFalse(
            LiveBeautyCppEngine.shouldRunLegacyHairSegmenter(
                cfg = plainWhiten,
                vbgActive = false,
                multiclassProvidingHair = false,
                mattingActive = false,
                hairHealthy = true,
            ),
        )
        // Hair dye / shine fallback & non-MODNet background blur still activate HairSegmenter when multiclass is absent
        assertTrue(
            LiveBeautyCppEngine.shouldRunLegacyHairSegmenter(
                cfg = plainWhiten.copy(hairShine = 0.5f),
                vbgActive = false,
                multiclassProvidingHair = false,
                mattingActive = false,
                hairHealthy = true,
            ),
        )
        assertFalse(
            LiveBeautyCppEngine.shouldRunLegacyHairSegmenter(
                cfg = plainWhiten.copy(hairShine = 0.5f),
                vbgActive = false,
                multiclassProvidingHair = true,
                mattingActive = false,
                hairHealthy = true,
            ),
        )
        assertTrue(
            LiveBeautyCppEngine.shouldRunLegacyHairSegmenter(
                cfg = plainWhiten.copy(backgroundBlur = 0.6f),
                vbgActive = false,
                multiclassProvidingHair = false,
                mattingActive = false,
                hairHealthy = true,
            ),
        )
        assertFalse(
            LiveBeautyCppEngine.shouldRunLegacyHairSegmenter(
                cfg = plainWhiten.copy(backgroundBlur = 0.6f),
                vbgActive = false,
                multiclassProvidingHair = false,
                mattingActive = true,
                hairHealthy = true,
            ),
        )
    }

    @Test
    fun jvmEnvironmentReportsJniUnavailableAndDegradesSafely() {
        // 纯 JVM 单测进程没有加载 Android arm64/armeabi-v7a .so，isAvailable 应为 false，
        // 引擎在无 handle 状态下执行 resetTracking / onGlReleased / process 不应崩溃。
        assertFalse(NativeBeautyBridge.isAvailable)
        assertEquals(FaceTrackingState.FRAME_INTERVAL_MS, LiveBeautyCppEngine.FACE_GPU_INTERVAL_MS)
        assertEquals(FaceTrackingState.CPU_INTERVAL_MS, LiveBeautyCppEngine.FACE_CPU_INTERVAL_MS)
        val engine = LiveBeautyCppEngine(clockMs = { 1000L })
        assertEquals(0, engine.latencyFrames)
        engine.setPipelineOptions(maxFaces = 2, frameDelayFrames = 4)
        assertEquals(4, engine.latencyFrames)
        engine.setPipelineOptions(maxFaces = 2, frameDelayFrames = 9)
        assertEquals(4, engine.latencyFrames)
        engine.setVirtualBackgroundTexture(glTextureId = 7, aspect = 9f / 16f, mode = VirtualBackgroundMode.VIRTUAL_IMAGE)
        engine.setSticker(0, LiveBeautySticker(anchor = StickerAnchor.FOREHEAD_CROWN, glTextureId = 9))
        engine.setAr3dAccessory(0, LiveBeautyAr3dAccessory(anchor = Ar3dAnchor.LEFT_EAR, glTextureId = 11, springStiffness = 20f))
        engine.setOcclusionMaskTexture(12)
        engine.setAiResidualTexture(13, 0.2f, 0.2f, 0.6f, 0.6f, 0.5f)
        assertEquals(BeautyPerfStats(), engine.perfStats())
        engine.resetTracking()
        assertEquals(42, engine.process(inputTexture = 42, width = 720, height = 1280, timestampNs = 1_000_000_000L))
        engine.clearStickers()
        engine.clearAr3dAccessories()
        engine.onGlReleased(contextAlive = false)
    }

    @Test
    fun v3612FaceTrackingEliminatesMediaPipeDoubleSmoothingAndBeatStall() {
        // 1. 单脸与双脸均向 MediaPipe 传入 numFaces >= 2，彻底禁用其内置 OneEuro(0.05/80/1.0) 双重滤波滞后。
        assertEquals(2, LiveBeautyCppEngine.resolveFaceDetectorNumFaces(1))
        assertEquals(2, LiveBeautyCppEngine.resolveFaceDetectorNumFaces(2))

        // 2. GPU 委托在常规负载下由单在途 canAccept() 保持 30Hz；v3.9.8 (cpuperf-11) CPU 回退统一按 FACE_CPU_INTERVAL_MS 限频防抢大核。
        assertEquals(LiveBeautyCppEngine.FACE_GPU_INTERVAL_MS, LiveBeautyCppEngine.resolveFaceSampleIntervalMs(gpu = true, deferred = false, loadLevel = 0))
        assertEquals(LiveBeautyCppEngine.FACE_CPU_INTERVAL_MS, LiveBeautyCppEngine.resolveFaceSampleIntervalMs(gpu = false, deferred = true, loadLevel = 1))
        assertEquals(LiveBeautyCppEngine.FACE_CPU_INTERVAL_MS, LiveBeautyCppEngine.resolveFaceSampleIntervalMs(gpu = false, deferred = false, loadLevel = 0))
        assertEquals(LiveBeautyCppEngine.FACE_CPU_INTERVAL_MS, LiveBeautyCppEngine.resolveFaceSampleIntervalMs(gpu = false, deferred = false, loadLevel = 1))

        // 3. 快速晃动产生同脸双检测（旧 ROI + 新 BlazeFace 重叠）时优先取新裁框 index=1；路人入镜时稳锁主播锚点。
        assertEquals(
            1,
            LiveBeautyCppEngine.selectPrimaryFaceIndex(
                centersX = floatArrayOf(0.50f, 0.54f),
                centersY = floatArrayOf(0.46f, 0.47f),
                widths = floatArrayOf(0.36f, 0.36f),
                count = 2,
                anchorCx = 0.50f,
                anchorCy = 0.46f,
                hasAnchor = true,
            ),
        )
        assertEquals(
            1,
            LiveBeautyCppEngine.selectPrimaryFaceIndex(
                centersX = floatArrayOf(0.18f, 0.72f),
                centersY = floatArrayOf(0.45f, 0.50f),
                widths = floatArrayOf(0.28f, 0.30f),
                count = 2,
                anchorCx = 0.70f,
                anchorCy = 0.50f,
                hasAnchor = true,
            ),
        )
        assertEquals(
            0,
            LiveBeautyCppEngine.selectPrimaryFaceIndex(
                centersX = floatArrayOf(0.50f, 0.85f),
                centersY = floatArrayOf(0.48f, 0.48f),
                widths = floatArrayOf(0.38f, 0.22f),
                count = 2,
                anchorCx = 0.50f,
                anchorCy = 0.50f,
                hasAnchor = false,
            ),
        )

        // 4. v3.6.13 头发染色稳定性门禁：多分类调度间隔 <= 50ms（自限流 ~20Hz），
        //    健康时由 Multiclass 单源接管（不与 512² CPU HairSegmenter 并行争抢/来回切换）。
        assertTrue(LiveBeautyCppEngine.MULTICLASS_INTERVAL_MS <= 50L)
    }

    @Test
    fun v394AuditFixesMattingTierPoseHandShieldAnchorGraceAndAmbientFilter() {
        // 1. E1 (cpuperf-v3): DeviceTier 1=kLite -> ECO, 2=kStandard -> BALANCED, 3=kUltra -> HIGH
        assertEquals(
            ModNetMattingEngine.QualityTier.ECO,
            LiveBeautyCppEngine.resolveMattingQualityTier("auto", BeautyPerfStats(resolvedTier = 1, loadLevel = 0, emaFrameMs = 10f)),
        )
        assertEquals(
            ModNetMattingEngine.QualityTier.BALANCED,
            LiveBeautyCppEngine.resolveMattingQualityTier("auto", BeautyPerfStats(resolvedTier = 2, loadLevel = 0, emaFrameMs = 10f)),
        )
        assertEquals(
            ModNetMattingEngine.QualityTier.HIGH,
            LiveBeautyCppEngine.resolveMattingQualityTier("auto", BeautyPerfStats(resolvedTier = 3, loadLevel = 0, emaFrameMs = 10f)),
        )

        // 2. E1 (seg-v3) + v3.9.5 (cpuperf-n3): 负载 >= 1 时停用仅背景虚化用途的旧 512² CPU HairSegmenter，
        //    但染发/高光兜底场景保留可用；多分类 L2 仅保留染发/高光并暂停纯美妆遮挡。
        val blurOnlyCfg = VideoEffectsConfig(enabled = true, backgroundBlur = 0.6f)
        val dyeCfg = VideoEffectsConfig(enabled = true, hairDye = 0.5f)
        val makeupOnlyCfg = VideoEffectsConfig(enabled = true, lipstick = 0.4f)
        assertFalse(
            LiveBeautyCppEngine.shouldRunLegacyHairSegmenter(
                cfg = blurOnlyCfg,
                vbgActive = false,
                multiclassProvidingHair = false,
                mattingActive = false,
                hairHealthy = true,
                loadLevel = 1,
            ),
        )
        assertTrue(
            LiveBeautyCppEngine.shouldRunLegacyHairSegmenter(
                cfg = dyeCfg,
                vbgActive = false,
                multiclassProvidingHair = false,
                mattingActive = false,
                hairHealthy = true,
                loadLevel = 1,
            ),
        )
        assertTrue(LiveBeautyCppEngine.shouldRunMulticlassParser(dyeCfg, multiclassHealthy = true, loadLevel = 2))
        assertFalse(LiveBeautyCppEngine.shouldRunMulticlassParser(makeupOnlyCfg, multiclassHealthy = true, loadLevel = 2))

        // 3. E3 (cpuperf-9) + v3.9.5 (cpuperf-n1): 瘦腰护手从 33 点 Pose 派生双掌心保持顶向下坐标（与 HandGestureClassifier 一致），
        //    由 C++ setHandShieldCoords 统一翻转一次，避免双重翻转导致腰部护手失效。
        val pose = FloatArray(33 * 3)
        // Left wrist=15, index=19, pinky=17 around (0.30, 0.60) top-down -> remains (0.30, 0.60) top-down
        for (idx in intArrayOf(15, 19, 17)) {
            pose[idx * 3] = 0.30f; pose[idx * 3 + 1] = 0.60f; pose[idx * 3 + 2] = 0.90f
        }
        // Right hand invisible -> -10f
        val palms = LiveBeautyCppEngine.derivePoseHandShieldPalms(pose, 33)
        assertEquals(0.30f, palms[0], 1e-4f)
        assertEquals(0.60f, palms[1], 1e-4f)
        assertTrue(palms[2] < -5f && palms[3] < -5f)

        // 4. B3 (tracking-3): 600ms 锚点宽限期内，仅有远处路人时拒绝抢脸（返回 -1）
        assertEquals(
            -1,
            LiveBeautyCppEngine.selectPrimaryFaceIndex(
                centersX = floatArrayOf(0.88f),
                centersY = floatArrayOf(0.50f),
                widths = floatArrayOf(0.35f),
                count = 1,
                anchorCx = 0.30f,
                anchorCy = 0.50f,
                hasAnchor = true,
                aspectInv = 16f / 9f,
                maxAnchorDist = LiveBeautyCppEngine.ANCHOR_MAX_JUMP_DIST,
            ),
        )

        // 5. E4 (tone-3) + v3.9.5 (tone-n5): 含中性背景 + 暖肤色前景时剔除人像区肤色保持中性 (~1.0)，
        //    同时背景暖白墙不被误判为肤色，全饱和无中性像素时返回 (1,1,1)。
        val mixedBuf = ByteBuffer.allocate(16 * 16 * 4)
        for (y in 0 until 16) {
            for (x in 0 until 16) {
                if (x in 4..11 && y in 4..11) {
                    // Warm portrait skin
                    mixedBuf.put(220.toByte()).put(160.toByte()).put(120.toByte()).put(255.toByte())
                } else {
                    // Neutral daylight gray wall
                    mixedBuf.put(150.toByte()).put(150.toByte()).put(150.toByte()).put(255.toByte())
                }
            }
        }
        val amb = LiveBeautyCppEngine.estimateAmbientRgb(mixedBuf, 16, 16, 0.25f, 0.25f, 0.50f, 0.50f)
        assertEquals(1.0f, amb[0], 0.03f)
        assertEquals(1.0f, amb[1], 0.03f)
        assertEquals(1.0f, amb[2], 0.03f)

        // Warm tungsten wall outside face zone MUST be measured (not rejected as skin!)
        val warmWallBuf = ByteBuffer.allocate(16 * 16 * 4)
        for (y in 0 until 16) {
            for (x in 0 until 16) {
                warmWallBuf.put(180.toByte()).put(156.toByte()).put(132.toByte()).put(255.toByte())
            }
        }
        val ambWarm = LiveBeautyCppEngine.estimateAmbientRgb(warmWallBuf, 16, 16, 0.35f, 0.35f, 0.30f, 0.30f)
        assertTrue(ambWarm[0] > ambWarm[2] + 0.10f)

        // Saturated red frame (<12 neutral samples) returns exact neutral (1,1,1) instead of biased full-frame mean
        val redBuf = ByteBuffer.allocate(16 * 16 * 4)
        for (i in 0 until 16 * 16) {
            redBuf.put(230.toByte()).put(20.toByte()).put(20.toByte()).put(255.toByte())
        }
        val ambRed = LiveBeautyCppEngine.estimateAmbientRgb(redBuf, 16, 16)
        assertEquals(1.0f, ambRed[0], 1e-4f)
        assertEquals(1.0f, ambRed[1], 1e-4f)
        assertEquals(1.0f, ambRed[2], 1e-4f)

        // 6. v3.9.5 (cpuperf-n2/skin-c2): 热余量滞回与驻留状态机（3s 升档 / 10s 降档 / NaN 保持原档）
        val th = LiveBeautyCppEngine.Companion.ThermalHeadroomHysteresis()
        assertEquals(0, th.update(0.88f, 0L))
        assertEquals(0, th.update(0.88f, 2_000L))
        assertEquals(1, th.update(0.88f, 3_500L))
        // NaN keeps L1 (never snaps back to 0)
        assertEquals(1, th.update(Float.NaN, 5_000L))
        // Drop to 0.70 requires >=10s dwell before returning to L0
        assertEquals(1, th.update(0.70f, 6_000L))
        assertEquals(1, th.update(0.70f, 15_000L))
        assertEquals(0, th.update(0.70f, 16_500L))

        // 7. v3.9.5 (makeup-c1/makeup-n2): Kotlin 回退管线 MakeupPass 与 MAKEUP_IRIS_FRAGMENT 门限严格一致
        assertEquals(0.10f, MakeupPass.IRIS_GATE_LO, 1e-5f)
        assertEquals(0.12f, MakeupPass.IRIS_GATE_SPAN, 1e-5f)
        assertTrue(VideoEffectsShaders.MAKEUP_IRIS_FRAGMENT.contains("smoothstep(0.10, 0.22, uIrisTile.z)"))
        assertTrue(VideoEffectsShaders.MAKEUP_IRIS_FRAGMENT.contains("smoothstep(0.70, 0.90, baseY)"))
    }

    @Test
    fun v396AuditFixesL3HairCeilingThermalHysteresisAmbientSatAndIrisCalibration() {
        // 1. cpuperf-m2 / segmentation-m1: L3 强制封顶所有重型 CPU 头发分割，即使开启染发/高光也必须关闭
        val dyeCfg = VideoEffectsConfig(enabled = true, hairDye = 0.8f, hairShine = 0.5f)
        assertTrue(LiveBeautyCppEngine.shouldRunMulticlassParser(dyeCfg, multiclassHealthy = true, loadLevel = 2))
        assertFalse(LiveBeautyCppEngine.shouldRunMulticlassParser(dyeCfg, multiclassHealthy = true, loadLevel = 3))
        assertTrue(
            LiveBeautyCppEngine.shouldRunLegacyHairSegmenter(
                cfg = dyeCfg,
                vbgActive = false,
                multiclassProvidingHair = false,
                mattingActive = false,
                hairHealthy = true,
                loadLevel = 2,
            ),
        )
        assertFalse(
            LiveBeautyCppEngine.shouldRunLegacyHairSegmenter(
                cfg = dyeCfg,
                vbgActive = false,
                multiclassProvidingHair = false,
                mattingActive = false,
                hairHealthy = true,
                loadLevel = 3,
            ),
        )

        // 2. tracking-m4 / cpuperf-m1: L2 时冻结 PacingLock 测量（MIN_VALUE），L1 仍对齐人脸完成时间戳
        assertEquals(
            1000L,
            LiveBeautyCppEngine.resolveAlignedTrackCompletedMs(
                faceTracking = true,
                segTracking = true,
                faceCompletedMs = 1000L,
                segCompletedMs = 900L,
                loadLevel = 1,
            ),
        )
        assertEquals(
            Long.MIN_VALUE,
            LiveBeautyCppEngine.resolveAlignedTrackCompletedMs(
                faceTracking = true,
                segTracking = true,
                faceCompletedMs = 1000L,
                segCompletedMs = 900L,
                loadLevel = 2,
            ),
        )

        // 3. cpuperf-m3 / skin-m6: 热滞回按方向驻留（交替读数不重置、最多逐级 +/-1、0.0f 合法凉爽读数）
        val th = LiveBeautyCppEngine.Companion.ThermalHeadroomHysteresis()
        // L0 下 0.97 / 1.02 交替：不重置计时器，3s 升到 L1（不一步跳过 L1 直奔 L2）
        assertEquals(0, th.update(0.97f, 0L))
        assertEquals(0, th.update(1.02f, 1_500L))
        assertEquals(1, th.update(0.97f, 3_000L))
        // 持续 1.05f 需再驻留 >=2.8s 才逐级升到 L2
        assertEquals(1, th.update(1.05f, 4_000L))
        assertEquals(1, th.update(1.05f, 6_000L))
        assertEquals(2, th.update(1.05f, 7_000L))
        // L2 下 0.72 / 0.78 交替：保持降级方向不重置，10s 降到 L1
        assertEquals(2, th.update(0.72f, 10_000L))
        assertEquals(2, th.update(0.78f, 13_000L))
        assertEquals(2, th.update(0.72f, 16_000L))
        assertEquals(2, th.update(0.78f, 19_000L))
        assertEquals(1, th.update(0.72f, 20_000L))
        // 0.0f（正常凉爽设备读数）必须被接受并驱动 L1->L0 恢复，负数/NaN 忽略
        assertEquals(1, th.update(-0.2f, 21_000L))
        assertEquals(1, th.update(0.0f, 22_000L))
        assertEquals(0, th.update(0.0f, 32_000L))

        // 4. tone-m7 / tone-e1: 极端纯彩背景（纯红 sat=0.91）返回中性 (1,1,1)，不被当作环境光拉偏白平衡
        val satWallBuf = ByteBuffer.allocate(16 * 16 * 4)
        repeat(16 * 16) {
            satWallBuf.put(230.toByte()).put(20.toByte()).put(20.toByte()).put(255.toByte())
        }
        val ambSat = LiveBeautyCppEngine.estimateAmbientRgb(satWallBuf, 16, 16)
        assertEquals(1.0f, ambSat[0], 1e-4f)
        assertEquals(1.0f, ambSat[1], 1e-4f)
        assertEquals(1.0f, ambSat[2], 1e-4f)

        // 5. makeup-m1: Kotlin MakeupPass 分段美瞳校准与 C++ 严格对齐（预设柔化，满滑杆 1.0 达 1.0）
        assertEquals(0.2275f, MakeupPass.calibrateIrisStrength(0.35f, 0.65f), 1e-4f)
        assertEquals(0.2200f, MakeupPass.calibrateIrisStrength(0.40f, 0.55f), 1e-4f)
        assertEquals(1.0f, MakeupPass.calibrateIrisStrength(1.0f, 0.65f), 1e-4f)
        assertEquals(1.0f, MakeupPass.calibrateIrisStrength(1.0f, 0.55f), 1e-4f)

        // 6. gpuperf-m2 / cpuperf-m4: onHostDetached 可在非 GL 线程幂等安全调用，不泄漏热监控引用计数
        val engine = LiveBeautyCppEngine(clockMs = { 1000L })
        engine.onHostDetached()
        engine.onHostDetached()
        assertEquals(0, LiveBeautyCppEngine.Companion.SharedThermalMonitor.activeRefCount())
    }

    @Test
    fun v397AuditFixesThermalSpeedAndContinuousAmbientRgb() {
        // 1. cpuperf-k3: Constant headroom >= 1.0f reaches L2 in 1 dwell (~3s, ~4s wall time),
        //    whereas alternating 0.97f/1.02f still steps only to L1; downgrade remains 1 step at a time.
        val thConst = LiveBeautyCppEngine.Companion.ThermalHeadroomHysteresis()
        assertEquals(0, thConst.update(1.05f, 0L))
        assertEquals(0, thConst.update(1.05f, 1_500L))
        assertEquals(2, thConst.update(1.05f, 3_000L))  // Fails on v3.9.6 (returns 1, needs 10s!)
        // Downgrade from L2 must still step strictly 1 level at a time (L2 -> L1 after 10s, then L1 -> L0 after next 10s)
        assertEquals(2, thConst.update(0.50f, 5_000L))
        assertEquals(1, thConst.update(0.50f, 15_000L))
        assertEquals(1, thConst.update(0.50f, 20_000L))
        assertEquals(1, thConst.update(0.50f, 26_000L))
        assertEquals(0, thConst.update(0.50f, 30_000L))

        // L1 alternating 0.97/1.02 & 0.72/0.78 (skin-k2 gap)
        val thAlt = LiveBeautyCppEngine.Companion.ThermalHeadroomHysteresis()
        assertEquals(0, thAlt.update(0.90f, 0L))
        assertEquals(1, thAlt.update(0.90f, 3_000L))
        // At L1: 0.97 < 1.00 interrupts upward dwell; 0.72/0.78 stays above/below 0.75 -> stays L1
        assertEquals(1, thAlt.update(1.02f, 4_000L))
        assertEquals(1, thAlt.update(0.97f, 6_000L))
        assertEquals(1, thAlt.update(1.02f, 8_000L))
        assertEquals(1, thAlt.update(0.72f, 10_000L))
        assertEquals(1, thAlt.update(0.78f, 15_000L))
        assertEquals(1, thAlt.update(0.72f, 21_000L))

        // 2. tone-e1: Warm tungsten (220, 180, 130) (sat=0.409) MUST be corrected (amb[0] > amb[2] + 0.15f)!
        //    Mixed neutral room + warm beige side wall stays near neutral (~1.0);
        //    extreme pure red (230, 20, 20) still returns neutral (1, 1, 1).
        val tungstenBuf = ByteBuffer.allocate(16 * 16 * 4)
        repeat(16 * 16) {
            tungstenBuf.put(220.toByte()).put(180.toByte()).put(130.toByte()).put(255.toByte())
        }
        val ambTungsten = LiveBeautyCppEngine.estimateAmbientRgb(tungstenBuf, 16, 16)
        assertTrue(
            "Tungsten (220,180,130) should yield warm R>B+0.15, actual=(${ambTungsten[0]},${ambTungsten[1]},${ambTungsten[2]})",
            ambTungsten[0] > ambTungsten[2] + 0.15f,
        )

        val mixedBuf = ByteBuffer.allocate(16 * 16 * 4)
        for (y in 0 until 16) {
            for (x in 0 until 16) {
                if (x < 12) {
                    // Neutral daylight room (75% of frame)
                    mixedBuf.put(160.toByte()).put(160.toByte()).put(160.toByte()).put(255.toByte())
                } else {
                    // Warm beige wall patch on right edge (25% of frame, sat=0.409)
                    mixedBuf.put(220.toByte()).put(175.toByte()).put(130.toByte()).put(255.toByte())
                }
            }
        }
        val ambMixed = LiveBeautyCppEngine.estimateAmbientRgb(mixedBuf, 16, 16)
        assertTrue(
            "Mixed neutral room + warm side wall should stay near neutral, actual R-B=${ambMixed[0] - ambMixed[2]}",
            kotlin.math.abs(ambMixed[0] - ambMixed[2]) < 0.08f,
        )

        val pureRedBuf = ByteBuffer.allocate(16 * 16 * 4)
        repeat(16 * 16) {
            pureRedBuf.put(230.toByte()).put(20.toByte()).put(20.toByte()).put(255.toByte())
        }
        val ambRed = LiveBeautyCppEngine.estimateAmbientRgb(pureRedBuf, 16, 16)
        assertEquals(1.0f, ambRed[0], 1e-4f)
        assertEquals(1.0f, ambRed[1], 1e-4f)
        assertEquals(1.0f, ambRed[2], 1e-4f)

        // 3. tracking-k1 (P1): PrimaryFaceAnchorTracker under ROI (never saw 2 faces simultaneously!) —
        //    anchor (0.50, 0.50, fw=0.25) misses 2..15 frames -> full-frame sees ONLY distant poster (0.85, 0.20, fw=0.09):
        //    MUST reject poster (0 hijack frames!) and lock right back onto anchor when anchor returns!
        val tracker = LiveBeautyCppEngine.Companion.PrimaryFaceAnchorTracker()
        val aspectInv = 1280f / 720f
        for (f in 0 until 20) {
            val picked = tracker.select(
                floatArrayOf(0.50f), floatArrayOf(0.50f), floatArrayOf(0.25f), 1, aspectInv, 1000L + f * 33L,
            )
            assertEquals(0, picked)
        }
        // 1 empty miss frame (ROI -> full-frame fallback)
        tracker.onMiss(1660L)
        // Next 12 frames (~400ms within 600ms grace): full-frame sees ONLY distant background poster!
        var hijackCount = 0
        for (f in 0 until 12) {
            val picked = tracker.select(
                floatArrayOf(0.85f), floatArrayOf(0.20f), floatArrayOf(0.09f), 1, aspectInv, 1693L + f * 33L,
            )
            if (picked >= 0) hijackCount++
        }
        assertEquals("Background poster must NEVER hijack anchor under ROI miss", 0, hijackCount)
        // Anchor returns at (0.50, 0.50) alongside poster -> immediately locks back onto anchor (index 1)!
        val recovered = tracker.select(
            floatArrayOf(0.85f, 0.50f), floatArrayOf(0.20f, 0.50f), floatArrayOf(0.09f, 0.25f), 2, aspectInv, 2100L,
        )
        assertEquals(1, recovered)
        // Periodic full-frame ROI probe cadence (1500ms)
        assertTrue(LiveBeautyCppEngine.shouldProbeFullFrameRoi(Long.MIN_VALUE, 1000L))
        assertFalse(LiveBeautyCppEngine.shouldProbeFullFrameRoi(1000L, 2000L))
        assertTrue(LiveBeautyCppEngine.shouldProbeFullFrameRoi(1000L, 2500L))

        // 4. cpuperf-k2 / segmentation-k2: L3 legacy hair mask holds for 450ms (smooth C++ fade) then expires
        val dyeCfg = VideoEffectsConfig(hairDye = 0.5f)
        assertTrue(LiveBeautyCppEngine.shouldHoldLegacyHairMaskOnL3(dyeCfg, loadLevel = 3, lastValidAtMs = 1000L, nowMs = 1200L))
        assertTrue(LiveBeautyCppEngine.shouldHoldLegacyHairMaskOnL3(dyeCfg, loadLevel = 3, lastValidAtMs = 1000L, nowMs = 1450L))
        assertFalse(LiveBeautyCppEngine.shouldHoldLegacyHairMaskOnL3(dyeCfg, loadLevel = 3, lastValidAtMs = 1000L, nowMs = 1451L))
        assertFalse(LiveBeautyCppEngine.shouldHoldLegacyHairMaskOnL3(VideoEffectsConfig(), loadLevel = 3, lastValidAtMs = 1000L, nowMs = 1200L))

        // 5. gpuperf-k2 + cpuperf-k1 + cpuperf-d1: Real SharedThermalMonitor refCount lifecycle (0 -> 1 -> 0 -> 1),
        //    30s headroom preservation across GL rebuild, AND VideoEffectsFilter.release() non-GL branch!
        LiveBeautyCppEngine.Companion.SharedThermalMonitor.resetForTest()
        try {
            var fakeClock = 10_000L
            LiveBeautyCppEngine.Companion.SharedThermalMonitor.clockMs = { fakeClock }
            val engine = LiveBeautyCppEngine(clockMs = { fakeClock })
            engine.attachThermalForTest()
            assertEquals(1, LiveBeautyCppEngine.Companion.SharedThermalMonitor.activeRefCount())
            // Drive thermal headroom to L2
            LiveBeautyCppEngine.Companion.SharedThermalMonitor.recordHeadroomForTest(1.05f, fakeClock)
            fakeClock += 3_000L
            LiveBeautyCppEngine.Companion.SharedThermalMonitor.recordHeadroomForTest(1.05f, fakeClock)
            assertEquals(2, LiveBeautyCppEngine.Companion.SharedThermalMonitor.currentLoadLevel())

            // VideoEffectsFilter.release() on non-GL thread MUST invoke engine.onHostDetached(),
            // set detached=true (cpuperf-k1), and drop SharedThermalMonitor refCount 1 -> 0 (gpuperf-k2)!
            val filter = VideoEffectsFilter(onFailure = {}, onFaceFailure = {})
            filter.setEngineForTest(engine)
            filter.release()
            assertTrue("onHostDetached must set @Volatile detached=true", engine.detached)
            assertEquals(0, LiveBeautyCppEngine.Companion.SharedThermalMonitor.activeRefCount())

            // Re-acquire within 30s GL rebuild window preserves confirmed L2 headroom (cpuperf-d1)!
            fakeClock += 2_000L
            val engine2 = LiveBeautyCppEngine(clockMs = { fakeClock })
            engine2.attachThermalForTest()
            assertEquals(1, LiveBeautyCppEngine.Companion.SharedThermalMonitor.activeRefCount())
            assertEquals(2, LiveBeautyCppEngine.Companion.SharedThermalMonitor.currentLoadLevel())
            engine2.onHostDetached()
            assertEquals(0, LiveBeautyCppEngine.Companion.SharedThermalMonitor.activeRefCount())
        } finally {
            LiveBeautyCppEngine.Companion.SharedThermalMonitor.resetForTest()
        }
    }

    @Test
    fun v398Wave4AndroidHostFixesReleaseBannerCpuFacePacingAndNoTripleSeg() {
        // 1. cpuperf-n4: VideoEffectsFilter.release() must notify onLoadReduced(0) before clearing lastReportedEngineLoad
        val reportedLoads = mutableListOf<Int>()
        val filter = VideoEffectsFilter(
            onFailure = {},
            onFaceFailure = {},
            onLoadReduced = { reportedLoads.add(it) },
        )
        filter.setReportedEngineLoadForTest(2)
        filter.release()
        assertEquals("release() must clear stale Dart load banner via onLoadReduced(0)", listOf(0), reportedLoads)

        // 2. cpuperf-11: CPU-fallback face tracking (gpu=false) must pace at FACE_CPU_INTERVAL_MS even on L0/deferred
        //    so MediaPipe CPU threads do not spin at 1ms competing with GL/encoder on big cores.
        assertEquals(LiveBeautyCppEngine.FACE_GPU_INTERVAL_MS, LiveBeautyCppEngine.resolveFaceSampleIntervalMs(gpu = true, deferred = false, loadLevel = 0))
        assertEquals(LiveBeautyCppEngine.FACE_GPU_INTERVAL_MS, LiveBeautyCppEngine.resolveFaceSampleIntervalMs(gpu = true, deferred = true, loadLevel = 1))
        assertEquals(LiveBeautyCppEngine.FACE_CPU_INTERVAL_MS, LiveBeautyCppEngine.resolveFaceSampleIntervalMs(gpu = true, deferred = false, loadLevel = 2))
        assertEquals(LiveBeautyCppEngine.FACE_CPU_INTERVAL_MS, LiveBeautyCppEngine.resolveFaceSampleIntervalMs(gpu = false, deferred = false, loadLevel = 0))
        assertEquals(LiveBeautyCppEngine.FACE_CPU_INTERVAL_MS, LiveBeautyCppEngine.resolveFaceSampleIntervalMs(gpu = false, deferred = true, loadLevel = 0))
        assertEquals(LiveBeautyCppEngine.FACE_CPU_INTERVAL_MS, LiveBeautyCppEngine.resolveFaceSampleIntervalMs(gpu = false, deferred = true, loadLevel = 1))

        // 3. seg-10: Makeup + non-MODNet backgroundBlur with healthy 6-class multiclass must NOT also launch
        //    legacy 512² CPU HairSegmenter (prevents 3 concurrent segmentation models).
        val makeupBlurCfg = VideoEffectsConfig(enabled = true, lipstick = 0.5f, backgroundBlur = 0.6f)
        val wantMcHealthy = LiveBeautyCppEngine.shouldRunMulticlassParser(makeupBlurCfg, multiclassHealthy = true, loadLevel = 0)
        assertTrue(wantMcHealthy)
        assertFalse(
            LiveBeautyCppEngine.shouldRunLegacyHairSegmenter(
                cfg = makeupBlurCfg,
                vbgActive = false,
                multiclassProvidingHair = LiveBeautyCppEngine.resolveMulticlassProvidingHair(wantMcHealthy),
                mattingActive = false,
                hairHealthy = true,
                loadLevel = 0,
            ),
        )
        // When multiclass is unhealthy, legacy HairSegmenter still acts as fallback
        val wantMcUnhealthy = LiveBeautyCppEngine.shouldRunMulticlassParser(makeupBlurCfg, multiclassHealthy = false, loadLevel = 0)
        assertFalse(wantMcUnhealthy)
        assertTrue(
            LiveBeautyCppEngine.shouldRunLegacyHairSegmenter(
                cfg = makeupBlurCfg,
                vbgActive = false,
                multiclassProvidingHair = LiveBeautyCppEngine.resolveMulticlassProvidingHair(wantMcUnhealthy),
                mattingActive = false,
                hairHealthy = true,
                loadLevel = 0,
            ),
        )
    }

    @Test
    fun v399CodeReviewAndroidHostFixesReleaseRaceNoDuplicateAndBlurHairMulticlassPace() {
        // 1. Important #14: Repeated release() never emits duplicate onLoadReduced(0), and post-release
        //    reportLoadLevel(2) from an in-flight GL frame MUST be dropped (never re-shows stale load banner!).
        val events = mutableListOf<Int>()
        val filter = VideoEffectsFilter(
            onFailure = {},
            onFaceFailure = {},
            onLoadReduced = { events.add(it) },
        )
        filter.setReportedEngineLoadForTest(2)
        filter.release()
        filter.release()
        filter.reportLoadLevelForTest(2)
        assertEquals(
            "release() must emit onLoadReduced(0) once and block late GL reportLoadLevel(2)",
            listOf(0),
            events,
        )

        // 2. Critical #6 (Kotlin side): Makeup + backgroundBlur (no hairDye/hairShine, !mattingActive)
        //    must treat hair as active for multiclass adaptive pacing (50ms / 20Hz at L0, not 100ms / 10Hz).
        val blurNoDye = VideoEffectsConfig(enabled = true, lipstick = 0.5f, backgroundBlur = 0.65f)
        assertTrue(
            "backgroundBlur without matting must drive 20Hz multiclass hair cadence",
            LiveBeautyCppEngine.isMulticlassHairCadenceActive(blurNoDye, mattingActive = false),
        )
        assertFalse(
            "MODNet matting active + no hair styling stays at 10Hz multiclass cadence",
            LiveBeautyCppEngine.isMulticlassHairCadenceActive(blurNoDye, mattingActive = true),
        )
    }

    @Test
    fun v3910AuditFixesDetachDestroysNativeHandleOnceStreamingBypassKeepsPacingAndChromaSegGate() {
        // 1. Critical #8: onHostDetached() must destroy native handle once, close virtualBgManager & lutLoader,
        //    and subsequent onGlReleased(false) must NOT double-destroy.
        val destroyed = mutableListOf<Pair<Long, Boolean>>()
        val engine = LiveBeautyCppEngine(clockMs = { 1000L })
        engine.nativeDestroyHookForTest = { h, alive -> destroyed.add(h to alive) }
        engine.setHandleForTest(0x123456L)
        engine.onHostDetached()
        engine.onHostDetached()
        engine.onGlReleased(contextAlive = false)
        assertEquals("Native handle must be destroyed exactly once", listOf(0x123456L to false), destroyed)
        assertEquals(0L, engine.currentHandleForTest())
        assertTrue("VirtualBackgroundManager must be closed on detach", engine.isVbgClosedForTest())
        assertTrue("LutLoader must be released on detach", engine.isLutReleasedForTest())

        // 2. Important #30: Streaming onBypass() keeps PacingLock engaged, and snapshot/restore transfers
        //    delay + locked + deferredReadback across GL context rebuilds.
        val streamingEngine = LiveBeautyCppEngine(streaming = { true }, clockMs = { 5000L })
        streamingEngine.engageAlignForTest(prior = PacingLock.PRIOR_CPU)
        // Drive pacing state snapshot & restore into a new engine instance (simulating initGlFilter GL rebuild)
        val snap = streamingEngine.snapshotPacingState()
        assertNotNull("Engaged engine must export PacingState snapshot", snap)
        assertEquals(PacingLock.PRIOR_CPU, snap!!.delay)

        streamingEngine.onBypass(nowMs = 5000L)
        streamingEngine.onBypass(nowMs = 10_000L) // Exceeds ALIGN_FREE_MS (2000ms), must still stay engaged while streaming
        assertTrue("Streaming bypass must never disengage alignment", streamingEngine.isAlignEngagedForTest())

        val rebuiltEngine = LiveBeautyCppEngine(streaming = { true }, clockMs = { 11_000L })
        rebuiltEngine.restorePacingState(BeautyEnginePacingState(delay = 4, locked = true, deferredReadback = true))
        assertTrue(rebuiltEngine.isAlignEngagedForTest())
        assertEquals(4, rebuiltEngine.pacingDelayForTest())
        assertTrue(rebuiltEngine.pacingDeferredForTest())
        streamingEngine.onHostDetached()
        rebuiltEngine.onHostDetached()

        // 3. Important #32: chromaKeyEnabled=true WITHOUT active VBG must NOT suppress person segmentation
        //    for backgroundBlur; active chroma VBG preset DOES suppress MODNet segmentation.
        val chromaWithoutVbg = VideoEffectsConfig(
            enabled = true,
            backgroundBlur = 0.7f,
            chromaKeyEnabled = true,
            virtualBgPreset = VirtualBackgroundManager.PRESET_NONE,
        )
        assertFalse(LiveBeautyCppEngine.isVbgPresetRequested(chromaWithoutVbg))
        assertTrue(
            "backgroundBlur must still run segmentation when chromaKeyEnabled has no active VBG",
            LiveBeautyCppEngine.shouldRunSegmentation(
                cfg = chromaWithoutVbg,
                segHealthy = true,
                wantVirtualBg = false,
                wantChromaBg = false,
                wantVbgPreset = false,
            ),
        )
        val chromaEmptyCustom = chromaWithoutVbg.copy(
            virtualBgPreset = VirtualBackgroundManager.PRESET_CUSTOM,
            virtualBgImagePath = "",
        )
        assertFalse(LiveBeautyCppEngine.isVbgPresetRequested(chromaEmptyCustom))
        assertTrue(
            LiveBeautyCppEngine.shouldRunSegmentation(
                cfg = chromaEmptyCustom,
                segHealthy = true,
                wantVirtualBg = false,
                wantChromaBg = false,
                wantVbgPreset = false,
            ),
        )
        val chromaWithStudio = chromaWithoutVbg.copy(
            virtualBgPreset = VirtualBackgroundManager.PRESET_STUDIO_WARM,
        )
        assertTrue(LiveBeautyCppEngine.isVbgPresetRequested(chromaWithStudio))
        assertFalse(
            "Active chroma VBG preset suppresses MODNet segmentation",
            LiveBeautyCppEngine.shouldRunSegmentation(
                cfg = chromaWithStudio,
                segHealthy = true,
                wantVirtualBg = false,
                wantChromaBg = true,
                wantVbgPreset = true,
            ),
        )
    }

    @Test
    fun `v3_9_11 #25 resolveMattingQualityTier honors VideoEffectsConfig performanceTier literals`() {
        val midStats = BeautyPerfStats(
            resolvedTier = 2,
            loadLevel = 0,
            emaFrameMs = 26f,
        )
        assertEquals(
            ModNetMattingEngine.QualityTier.HIGH,
            LiveBeautyCppEngine.resolveMattingQualityTier("ultra", midStats),
        )
        assertEquals(
            ModNetMattingEngine.QualityTier.ECO,
            LiveBeautyCppEngine.resolveMattingQualityTier("lite", midStats),
        )
        assertEquals(
            ModNetMattingEngine.QualityTier.BALANCED,
            LiveBeautyCppEngine.resolveMattingQualityTier("standard", midStats),
        )
        // Load level >= 1 caps ultra down to BALANCED, and loadLevel >= 2 forces ECO
        assertEquals(
            ModNetMattingEngine.QualityTier.BALANCED,
            LiveBeautyCppEngine.resolveMattingQualityTier("ultra", midStats.copy(loadLevel = 1)),
        )
        assertEquals(
            ModNetMattingEngine.QualityTier.ECO,
            LiveBeautyCppEngine.resolveMattingQualityTier("ultra", midStats.copy(loadLevel = 2)),
        )
    }

    @Test
    fun `v3_9_12 #22 #45 #46 virtual bg active resource tracking and thermal monitor generation guard`() {
        // #22: VideoBackgroundPlayer & VirtualBackgroundManager report active resources before first GL texture upload
        val player = VideoBackgroundPlayer()
        assertFalse(player.hasActiveResources)
        // Missing/unreadable path still records activePath so releaseInactiveVirtualBg cleans up cleanly
        player.syncAndUpdateOnGlThread("/nonexistent/vbg_test_video.mp4")
        assertTrue(player.hasActiveResources)
        player.release(contextAlive = false)
        assertFalse(player.hasActiveResources)

        val vbgMgr = VirtualBackgroundManager()
        assertFalse(vbgMgr.hasActiveResources)
        vbgMgr.sync(VirtualBackgroundManager.PRESET_CUSTOM_VIDEO, "", "/nonexistent/vbg_test_video.mp4", nowMs = 100L)
        assertTrue(vbgMgr.hasActiveResources)
        vbgMgr.close(contextAlive = false)
        assertFalse(vbgMgr.hasActiveResources)
        assertTrue(vbgMgr.isClosed)

        // #45: SharedThermalMonitor reset -> acquire -> release -> acquire keeps clean refCount & synchronized hysteresis
        LiveBeautyCppEngine.Companion.SharedThermalMonitor.resetForTest()
        var now = 1_000L
        LiveBeautyCppEngine.Companion.SharedThermalMonitor.clockMs = { now }
        LiveBeautyCppEngine.Companion.SharedThermalMonitor.acquire(null)
        assertEquals(1, LiveBeautyCppEngine.Companion.SharedThermalMonitor.activeRefCount())
        LiveBeautyCppEngine.Companion.SharedThermalMonitor.recordHeadroomForTest(1.05f, now)
        now += 3_000L
        assertEquals(2, LiveBeautyCppEngine.Companion.SharedThermalMonitor.recordHeadroomForTest(1.05f, now))
        LiveBeautyCppEngine.Companion.SharedThermalMonitor.release()
        assertEquals(0, LiveBeautyCppEngine.Companion.SharedThermalMonitor.activeRefCount())
        assertEquals(0, LiveBeautyCppEngine.Companion.SharedThermalMonitor.currentLoadLevel())
        // Re-acquire within 30s retains level=2
        now += 5_000L
        LiveBeautyCppEngine.Companion.SharedThermalMonitor.acquire(null)
        assertEquals(2, LiveBeautyCppEngine.Companion.SharedThermalMonitor.currentLoadLevel())
        LiveBeautyCppEngine.Companion.SharedThermalMonitor.resetForTest()
    }

    @Test
    fun `v3_10_6 #6 onHostDetached idempotently releases thermal monitor without underflow`() {
        LiveBeautyCppEngine.Companion.SharedThermalMonitor.resetForTest()
        val engine = LiveBeautyCppEngine()
        engine.attachThermalForTest()
        assertEquals(1, LiveBeautyCppEngine.Companion.SharedThermalMonitor.activeRefCount())
        engine.onHostDetached()
        assertEquals(0, LiveBeautyCppEngine.Companion.SharedThermalMonitor.activeRefCount())
        // Repeated detach must remain at 0 (no underflow)
        engine.onHostDetached()
        assertEquals(0, LiveBeautyCppEngine.Companion.SharedThermalMonitor.activeRefCount())
        LiveBeautyCppEngine.Companion.SharedThermalMonitor.resetForTest()
    }
}
