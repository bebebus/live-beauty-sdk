package io.bebebus.livebeauty

import android.content.Context

/**
 * Bebebus Live Beauty SDK 面向原生 Android 音视频管线（WebRTC、Agora、Zego、TRTC、CameraX、MediaCodec 等）的高层统一入口。
 *
 * 线程约定：
 * - [updateConfig] / [resetTracking] 可在任意线程调用（内部无锁原子快照切换）；
 * - [onGlCreated] / [configure] / [process] / [onGlReleased] 在宿主 OpenGL ES 渲染线程调用。
 */
class LiveBeautyProcessor(
    private val appContext: Context? = null,
    onFailure: () -> Unit = {},
    onFaceFailure: () -> Unit = {},
    onLoadReduced: (Int) -> Unit = {},
    onLegsHidden: (Boolean) -> Unit = {},
    onLowLight: (Boolean) -> Unit = {},
    streaming: () -> Boolean = { false },
    bitrateRatio: () -> Float = { 1f },
    useNativeCppCore: Boolean = true,
) : BeautyEngine {

    private val extLock = Any()
    private val onLoadReducedCallback: (Int) -> Unit = onLoadReduced
    @Volatile private var activeCppEngine: LiveBeautyCppEngine? = null
    @Volatile private var lastOesSyncedConfig: VideoEffectsConfig? = null
    @Volatile private var lastOesReportedLoad: Int = 0

    private var cachedVbgSet = false
    private var cachedVbgTex = 0
    private var cachedVbgAspect = 0f
    private var cachedVbgMode = VirtualBackgroundMode.NONE
    private var cachedVbgStrength = 1f
    private val cachedStickers = arrayOfNulls<LiveBeautySticker>(4)
    private val cachedAr3d = arrayOfNulls<LiveBeautyAr3dAccessory>(4)
    private var cachedOcclusionTex = 0
    private var cachedAiResSet = false
    private var cachedAiResTex = 0
    private var cachedAiRoiLeft = 0f
    private var cachedAiRoiTop = 0f
    private var cachedAiRoiWidth = 1f
    private var cachedAiRoiHeight = 1f
    private var cachedAiResStrength = 0f
    private var cachedMaxFaces = 1
    private var cachedFrameDelayFrames = 0
    private var cachedCameraShaking = false

    val filter = VideoEffectsFilter(
        onFailure = onFailure,
        onFaceFailure = onFaceFailure,
        onLoadReduced = onLoadReduced,
        onLegsHidden = onLegsHidden,
        lutCacheDir = appContext?.cacheDir,
        lutAssets = appContext?.assets,
        onLowLight = onLowLight,
        bitrateRatio = bitrateRatio,
        streaming = streaming,
        engineFactory = if (useNativeCppCore && NativeBeautyBridge.isAvailable) {
            {
                LiveBeautyCppEngine(
                    bitrateRatio = bitrateRatio,
                    lutCacheDir = appContext?.cacheDir,
                    lutAssets = appContext?.assets,
                    onFaceFailure = onFaceFailure,
                    onLowLight = onLowLight,
                    streaming = streaming,
                ).also { engine ->
                    synchronized(extLock) {
                        if (cachedVbgSet) {
                            engine.setVirtualBackgroundTexture(
                                cachedVbgTex, cachedVbgAspect, cachedVbgMode, cachedVbgStrength,
                            )
                        }
                        for (i in cachedStickers.indices) {
                            cachedStickers[i]?.let { engine.setSticker(i, it) }
                        }
                        for (i in cachedAr3d.indices) {
                            cachedAr3d[i]?.let { engine.setAr3dAccessory(i, it) }
                        }
                        if (cachedOcclusionTex != 0) {
                            engine.setOcclusionMaskTexture(cachedOcclusionTex)
                        }
                        if (cachedAiResSet) {
                            engine.setAiResidualTexture(
                                cachedAiResTex, cachedAiRoiLeft, cachedAiRoiTop,
                                cachedAiRoiWidth, cachedAiRoiHeight, cachedAiResStrength,
                            )
                        }
                        if (cachedMaxFaces != 1 || cachedFrameDelayFrames != 0) {
                            engine.setPipelineOptions(cachedMaxFaces, cachedFrameDelayFrames)
                        }
                        if (cachedCameraShaking) {
                            engine.setCameraShaking(true)
                        }
                    }
                }
            }
        } else null,
        // v3.10.3 (#8): 仅在 onGlCreated 成功后发布 activeCppEngine，初始化失败/运行期回退/释放时同步清空，避免延迟失配与调用死引擎。
        onExternalEngineAttached = { attached ->
            if (attached is LiveBeautyCppEngine) {
                synchronized(extLock) {
                    activeCppEngine = attached
                }
            }
        },
        onExternalEngineDetached = { detached ->
            synchronized(extLock) {
                if (activeCppEngine === detached) {
                    activeCppEngine = null
                    lastOesSyncedConfig = null
                    if (lastOesReportedLoad != 0) {
                        lastOesReportedLoad = 0
                        onLoadReducedCallback(0)
                    }
                }
            }
        },
    )

    override val latencyFrames: Int
        get() = activeCppEngine?.latencyFrames?.coerceIn(0, EngineStamps.MAX_LATENCY_FRAMES)
            ?: ((filter.videoDelayMs + 16L) / 33L).toInt().coerceIn(0, EngineStamps.MAX_LATENCY_FRAMES)

    /** 任意线程安全更新美颜参数快照。 */
    fun updateConfig(config: VideoEffectsConfig) {
        filter.config = config
    }

    /** 配置无绿幕虚拟背景替换纹理（GL_TEXTURE_2D，需启用 C++17 原生内核）。 */
    fun setVirtualBackgroundTexture(
        glTextureId: Int,
        aspect: Float = 0f,
        mode: VirtualBackgroundMode = VirtualBackgroundMode.VIRTUAL_IMAGE,
        strength: Float = 1.0f,
    ) {
        synchronized(extLock) {
            cachedVbgSet = true
            cachedVbgTex = glTextureId
            cachedVbgAspect = aspect
            cachedVbgMode = mode
            cachedVbgStrength = strength
            activeCppEngine?.setVirtualBackgroundTexture(glTextureId, aspect, mode, strength)
        }
    }

    /** 配置人脸锚定 2D AR 挂件贴纸层（slot 0..3，传 null 清除该层）。 */
    fun setSticker(slot: Int, sticker: LiveBeautySticker?) {
        if (slot !in cachedStickers.indices) return
        synchronized(extLock) {
            cachedStickers[slot] = sticker
            activeCppEngine?.setSticker(slot, sticker)
        }
    }

    /** 清除全部 2D AR 贴纸层。 */
    fun clearStickers() {
        synchronized(extLock) {
            cachedStickers.fill(null)
            activeCppEngine?.clearStickers()
        }
    }

    /** P2: 绑定外部人脸解析/手部遮挡 R8 纹理（255=可见皮肤，0=遮挡区）。 */
    fun setOcclusionMaskTexture(glTextureId: Int) {
        synchronized(extLock) {
            cachedOcclusionTex = glTextureId
            activeCppEngine?.setOcclusionMaskTexture(glTextureId)
        }
    }

    /** P3: 绑定可选人脸 ROI 神经网络残差纹理（RGBA8，0.5=零残差，A=置信度）。 */
    fun setAiResidualTexture(
        glTextureId: Int,
        roiLeft: Float = 0f,
        roiTop: Float = 0f,
        roiWidth: Float = 1f,
        roiHeight: Float = 1f,
        strength: Float = 1f,
    ) {
        synchronized(extLock) {
            cachedAiResSet = true
            cachedAiResTex = glTextureId
            cachedAiRoiLeft = roiLeft
            cachedAiRoiTop = roiTop
            cachedAiRoiWidth = roiWidth
            cachedAiRoiHeight = roiHeight
            cachedAiResStrength = strength
            activeCppEngine?.setAiResidualTexture(glTextureId, roiLeft, roiTop, roiWidth, roiHeight, strength)
        }
    }

    /** P4: 配置 3D 头部遮挡 AR 挂件（slot 0..3，传 null 清除该层）。 */
    fun setAr3dAccessory(slot: Int, accessory: LiveBeautyAr3dAccessory?) {
        if (slot !in cachedAr3d.indices) return
        synchronized(extLock) {
            cachedAr3d[slot] = accessory
            activeCppEngine?.setAr3dAccessory(slot, accessory)
        }
    }

    /** P4: 清除全部 3D AR 挂件层。 */
    fun clearAr3dAccessories() {
        synchronized(extLock) {
            cachedAr3d.fill(null)
            activeCppEngine?.clearAr3dAccessories()
        }
    }

    /** 配置双人同屏人数上限（1..2）与 C++ 零滞后帧对齐环帧数（0..4）。 */
    fun setPipelineOptions(maxFaces: Int = 1, frameDelayFrames: Int = 0) {
        synchronized(extLock) {
            cachedMaxFaces = maxFaces.coerceIn(1, 2)
            cachedFrameDelayFrames = frameDelayFrames.coerceIn(0, 4)
            activeCppEngine?.setPipelineOptions(cachedMaxFaces, cachedFrameDelayFrames)
        }
    }

    /** v3.6.2: 上报陀螺仪/加速度计快速晃动状态，消除镜头摇晃残影。 */
    fun setCameraShaking(shaking: Boolean) {
        synchronized(extLock) {
            cachedCameraShaking = shaking
            activeCppEngine?.setCameraShaking(shaking)
        }
    }

    /** 读取 C++17 内核实时性能遥测快照。 */
    fun perfStats(): BeautyPerfStats = activeCppEngine?.perfStats() ?: BeautyPerfStats()

    /**
     * CameraX / Camera2 / WebRTC `GL_TEXTURE_EXTERNAL_OES` 一步直入处理（GL 线程）。
     * 若当前处于纯 Kotlin 回退模式则返回 0，请使用 `process(glTexture2D, ...)`。
     */
    fun processOes(
        oesTexture: Int,
        stMatrix16: FloatArray?,
        width: Int,
        height: Int,
        timestampNs: Long,
    ): Int {
        val engine = activeCppEngine ?: return 0
        // v3.9.13 (#1): Sync filter.config into C++ engine on the direct OES path (processOes skips
        // VideoEffectsFilter.drawEngine where engineSync.sync normally runs).
        val desired = filter.config
        if (desired != lastOesSyncedConfig) {
            engine.configure(desired)
            lastOesSyncedConfig = desired
        }
        val out = engine.processOes(oesTexture, stMatrix16, width, height, timestampNs)
        val curLoad = engine.currentLoadLevel()
        if (curLoad != lastOesReportedLoad) {
            lastOesReportedLoad = curLoad
            onLoadReducedCallback(curLoad)
        }
        return out
    }

    /** 切换前后置摄像头或重开预览时重置人脸/人像/美发跟踪代际。 */
    override fun resetTracking() {
        filter.resetFaceTracking()
    }

    override fun onGlCreated(context: Context) {
        lastOesSyncedConfig = null
        filter.initGlFilter(context.applicationContext ?: context)
        activeCppEngine?.let { engine ->
            val desired = filter.config
            engine.configure(desired)
            lastOesSyncedConfig = desired
        }
    }

    override fun configure(config: VideoEffectsConfig) {
        filter.config = config
    }

    override fun process(inputTexture: Int, width: Int, height: Int, timestampNs: Long): Int {
        return filter.processTexture(inputTexture, width, height, timestampNs)
    }

    override fun onGlReleased(contextAlive: Boolean) {
        val prevEngine = synchronized(extLock) {
            // v3.10.3 (#8): 清除已随旧 EGLContext 失效的原始 GL 纹理 ID 缓存，仅保留逻辑选项（maxFaces/frameDelay/cameraShaking）。
            cachedVbgSet = false
            cachedVbgTex = 0
            cachedVbgAspect = 0f
            cachedVbgMode = VirtualBackgroundMode.NONE
            cachedVbgStrength = 1f
            cachedStickers.fill(null)
            cachedAr3d.fill(null)
            cachedOcclusionTex = 0
            cachedAiResSet = false
            cachedAiResTex = 0
            cachedAiResStrength = 0f
            activeCppEngine.also { activeCppEngine = null }
        }
        lastOesSyncedConfig = null
        if (lastOesReportedLoad != 0) {
            lastOesReportedLoad = 0
            onLoadReducedCallback(0)
        }
        // v3.10.5 (#29): Let filter.releaseReturningHandledEngine() handle its mounted engine once,
        // only falling back to prevEngine if filter had not mounted or already detached it.
        val handledByFilter = filter.releaseReturningHandledEngine()
        if (contextAlive) {
            filter.releaseRenderTarget()
        }
        // v3.9.13 (#2) + v3.10.4 (#9): When contextAlive=false (e.g. main-thread dispose), use non-blocking onHostDetached()
        // so we never block the UI thread on lifecycleLock / video decode thread join(250ms).
        if (prevEngine != null && prevEngine !== handledByFilter) {
            try {
                if (contextAlive) prevEngine.onGlReleased(true) else prevEngine.onHostDetached()
            } catch (_: Exception) {}
        }
    }

    /** v3.10.2 (#12) + v3.10.5 (#29): Terminal teardown releasing GL resources and shutting down LutLoader executor once. */
    fun destroy(contextAlive: Boolean = false) {
        onGlReleased(contextAlive)
        filter.releaseLutLoader()
    }
}

/** 开箱即用的秀场级预设参数模板。 */
object LiveBeautyPresets {
    /** 官方在线体验与实机测试站点地址。 */
    const val DEMO_SITE_URL: String = "https://dh.video"

    /** 原画直通（零效果）。 */
    val original: VideoEffectsConfig = VideoEffectsConfig.original

    /** 自然原生清透档（日常连麦/才艺开播推荐默认）。 */
    val naturalStudio: VideoEffectsConfig = VideoEffectsConfig(
        enabled = true,
        smoothing = 0.52f,
        brightness = 0.10f,
        filter = "none",
        skinOnly = true,
        skinTexture = 0.45f,
        whiten = 0.32f,
        rosy = 0.16f,
        radiance = 0.25f,
        sharpness = 0.20f,
        faceSlim = 0.35f,
        vFace = 0.25f,
        eyeEnlarge = 0.28f,
        noseSlim = 0.20f,
        darkCircles = 0.35f,
        brightEyes = 0.30f,
        teethWhiten = 0.25f,
        lutUrl = "asset://luts/natural_studio.png",
        lutIntensity = 0.45f,
    )

    /** 冷白奶油瓷肌档（女团/带货高显白）。 */
    val clearColdWhite: VideoEffectsConfig = naturalStudio.copy(
        smoothing = 0.68f,
        skinTexture = 0.38f,
        whiten = 0.58f,
        rosy = 0.22f,
        radiance = 0.38f,
        faceSlim = 0.52f,
        vFace = 0.42f,
        faceSmall = 0.20f,
        eyeEnlarge = 0.42f,
        lipstick = 0.45f,
        lipstickColor = "rose_bean",
        lipstickFinish = "glossy",
        blush = 0.30f,
        blushStyle = "apple",
        blushColor = "peach",
        catchlight = 0.35f,
        lutUrl = "asset://luts/clear_white.png",
        lutIntensity = 0.55f,
    )

    /** 韩系水光蜜桃妆（全套微整 + 水光唇釉 + 卧蚕眼神光）。 */
    val koreanWaterGlow: VideoEffectsConfig = clearColdWhite.copy(
        rosy = 0.30f,
        radiance = 0.52f,
        aegyoSal = 0.40f,
        eyeshadow = 0.32f,
        eyeshadowColor = "peach_pink",
        eyeliner = 0.28f,
        contactLens = 0.38f,
        contactLensStyle = "hazel",
        catchlight = 0.48f,
        lutUrl = "asset://luts/korean_glow.png",
        lutIntensity = 0.50f,
    )

    /** 男士清爽质感档（保留胡须毛流与面部骨相，仅做干净匀肤与消暗沉）。 */
    val mensClean: VideoEffectsConfig = VideoEffectsConfig(
        enabled = true,
        smoothing = 0.38f,
        brightness = 0.08f,
        filter = "none",
        skinOnly = true,
        skinTexture = 0.65f,
        whiten = 0.18f,
        sharpness = 0.25f,
        faceSlim = 0.20f,
        cheekboneSlim = 0.15f,
        noseSlim = 0.15f,
        darkCircles = 0.42f,
        brightEyes = 0.25f,
        lutUrl = "asset://luts/natural_studio.png",
        lutIntensity = 0.35f,
    )
}
