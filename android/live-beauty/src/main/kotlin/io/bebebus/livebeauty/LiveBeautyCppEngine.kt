package io.bebebus.livebeauty

import android.app.ActivityManager
import android.content.Context
import android.content.SharedPreferences
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.opengl.GLES20.*
import android.opengl.GLUtils
import android.os.Build
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import com.google.mediapipe.framework.image.ByteBufferImageBuilder
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 基于开源 `live-beauty-sdk v2.2.0` 统一 C++17 数学与 RHI(GLES) 渲染内核（`liblivebeauty_jni.so`）的 [BeautyEngine] 实现。
 *
 * 职责划分：
 * - **C++17 核心**（通过 [NativeBeautyBridge]）：单/双人同屏（`maxFaces` 1..2）478 点人脸时间线平滑与最小代价关联、
 *   15 轴 $C^\infty$ 脸型与高颅顶微整、468 点解剖子网格精修、头发语义运动补偿 + 发际线加权双频导向滤波 + 背景飞发合并、
 *   5 轴美体与天鹅颈联动、无绿幕虚拟背景替换、最多 4 层人脸锚定 2D AR 贴纸、跨后端 `FrameDelayRing` 零滞后对齐、
 *   `64³` 3D LUT、6 层物理 UV 美妆与实时性能遥测（[BeautyPerfStats]）。
 * - **Kotlin 宿主胶水（本类）**：GL 上下文与原生 handle 生命周期、复用 [FaceTextureSampler] 同步采 384 小图与自适应 256×256 ROI、
 *   后台单线程 MediaPipe 原始坐标推理（478 点人脸含 GPU 回退策略 / 33 点姿态 / 人像分割 / 头发分割）、LUT 与 5 张美妆贴图解码上传、
 *   暗光监测与码率压力桥接。
 *
 * 线程约束：
 * - 除 [resetTracking] / [setPipelineOptions] / [setVirtualBackgroundTexture] / [setSticker] / [clearStickers] / [perfStats] 外，
 *   所有 [BeautyEngine] 与 [NativeBeautyBridge] 调用均严格串行在 GL 线程执行。
 * - 若设备架构未提供 `.so`（如 x86_64 模拟器）或 GL/JNI 初始化异常，[onGlCreated] 抛出异常，[VideoEffectsFilter] 自动零感知回退内置 Kotlin 管线。
 */
internal class LiveBeautyCppEngine(
    private val bitrateRatio: () -> Float = { 1f },
    private val lutCacheDir: File? = null,
    private val lutAssets: AssetManager? = null,
    private val onFaceFailure: () -> Unit = {},
    private val onLowLight: (Boolean) -> Unit = {},
    private val streaming: () -> Boolean = { false },
    private val clockMs: () -> Long = { SystemClock.uptimeMillis() },
    private val onFaceBounds: (FaceOcclusionDetector.FaceBounds?) -> Unit = {},
    private val onFaceBoundsCleared: () -> Unit = {},
    private val isCameraShaking: () -> Boolean = { false },
) : BeautyEngine {

    // v3.10.3 (#28): 跨线程可读的单一 @Volatile 延迟快照，消除 ARM64 弱内存模型下对 GL 线程字段的数据竞争。
    @Volatile private var publishedLatencyFrames: Int = 0

    override val latencyFrames: Int
        get() = publishedLatencyFrames

    private fun refreshPublishedLatencyFrames() {
        publishedLatencyFrames = if (alignEngaged && alignHealthy && frameDelay.schedule.count > 0) {
            frameDelay.schedule.delay.coerceIn(0, DelaySchedule.MAX_DELAY)
        } else {
            frameDelayFrames.coerceIn(0, 4)
        }
    }

    private val lifecycleLock = Any()
    private val extLock = Any()
    @Volatile private var handle: Long = 0L
    @Volatile private var cameraShakingExplicit = false
    private var lastConfigMaxFaces = 1
    private var autoAr3dOwned = false
    internal var nativeDestroyHookForTest: ((Long, Boolean) -> Unit)? = null
    internal fun setHandleForTest(h: Long) { synchronized(lifecycleLock) { handle = h } }
    internal fun currentHandleForTest(): Long = synchronized(lifecycleLock) { handle }
    internal fun isVbgClosedForTest(): Boolean = virtualBgManager.isClosed
    internal fun isLutReleasedForTest(): Boolean = lutLoader.isReleased
    internal fun isAlignEngagedForTest(): Boolean = alignEngaged
    internal fun engageAlignForTest(prior: Int) {
        alignEngaged = true
        alignHealthy = true
        frameDelay.engage(prior)
        refreshPublishedLatencyFrames()
    }
    internal fun pacingDelayForTest(): Int = frameDelay.schedule.lock.delay
    internal fun pacingDeferredForTest(): Boolean = frameDelay.schedule.lock.deferredReadback

    override fun snapshotPacingState(): BeautyEnginePacingState? = synchronized(lifecycleLock) {
        if (alignEngaged && alignHealthy) frameDelay.schedule.lock.snapshot() else null
    }

    override fun restorePacingState(state: BeautyEnginePacingState) = synchronized(lifecycleLock) {
        // v3.10.5 (#11): Hold lifecycleLock across pacing state restoration.
        frameDelay.schedule.lock.restore(state)
        alignEngaged = true
        alignHealthy = true
        alignOffSince = Long.MIN_VALUE
        setDeferred(state.deferredReadback)
        refreshPublishedLatencyFrames()
    }
    private var appContext: Context? = null
    private var assets: AssetManager? = null
    private var currentConfig: VideoEffectsConfig = VideoEffectsConfig.original
    private val scalars = FloatArray(SCALAR_COUNT)
    private val roiScratch = FloatArray(4)
    private val statsScratch = FloatArray(BeautyPerfStats.RAW_SIZE)

    private val resetPending = AtomicBoolean(false)
    private val faceFailureSent = AtomicBoolean(false)
    // v3.9.7 (cpuperf-k1): Paired with onHostDetached() and driveSampling() worker creation so a concurrent
    // in-flight GL frame can never respawn background workers after OpenGlView.stop() detaches the engine.
    @Volatile internal var detached = false
        private set
    // v3.10.4 (#9): Monotonic lifecycle generation prevents a delayed async teardown from destroying a recreated handle.
    private val lifecycleGen = AtomicLong(0L)
    @Volatile private var faceHealthy = true
    @Volatile private var bodyHealthy = true
    @Volatile private var segHealthy = true
    @Volatile private var hairHealthy = true
    @Volatile private var multiclassHealthy = true
    @Volatile private var handHealthy = true

    private val faceSampler = FaceTextureSampler(maxSide = 384)
    private val frameDelay = FrameDelay()
    private var alignEngaged = false
    private var alignHealthy = true
    private var alignOffSince = Long.MIN_VALUE
    private var lastCameraStampNs = 0L
    private var lastCameraFrameMs = Long.MIN_VALUE
    private var lastProcessMs = Long.MIN_VALUE
    private var lastOutTex = 0
    private var lastOutW = 0
    private var lastOutH = 0
    private var lastDirectRendered = false
    private var emaFrameIntervalMs = 33f
    private var resumeFaceValidAfterMs = Long.MIN_VALUE
    private var prevFaceGpu = true
    private var hostLoadLevel = 0
    private val thermalAcquired = AtomicBoolean(false)
    private var lastSyncedHostLoad = -1
    private var prewarmCursor = 0

    // ES 3.0 双 PBO 异步回读暂存票据（deferred = true 时上一帧只画小图与发起 DMA，本帧开头取回并分发给 worker）。
    private var stagedAt = Long.MIN_VALUE
    private var stagedWidth = 0
    private var stagedHeight = 0
    private var stagedFace = false
    private var stagedBody = false
    private var stagedSegEpoch: Long? = null
    private var stagedSegInterval = VideoEffectsFilter.SEG_INTERVAL_MS
    private var stagedHairEpoch: Long? = null
    private var stagedHairInterval = HairMaskTuning.INTERVAL_MS
    private var stagedMulticlass = false
    private var stagedHands = false
    private var stagedLight = false

    @Volatile private var faceWorker: RawFaceWorker? = null
    @Volatile private var bodyWorker: RawBodyWorker? = null
    @Volatile private var rawAuxWorker: RawAuxWorker? = null
    @Volatile private var multiclassWorker: MulticlassParserWorker? = null
    @Volatile private var handWorker: HandGestureTracker? = null
    private val handClassifier = HandGestureClassifier()
    private var lastHandShieldActive = false
    private var lastPoseHandShieldActive = false
    private var lastMulticlassSampleMs = Long.MIN_VALUE
    private var lastHandSampleMs = Long.MIN_VALUE
    @Volatile private var personSegmenter: PersonSegmenter? = null
    @Volatile private var hairSegmenter: HairSegmenter? = null
    // v3.9: 空闲 5s 自动释放重型 ONNX/MediaPipe 后台推理器，回收 ~80-120MB 原生内存
    private var faceIdleSinceMs = Long.MIN_VALUE
    private var bodyIdleSinceMs = Long.MIN_VALUE
    private var segIdleSinceMs = Long.MIN_VALUE
    private var hairIdleSinceMs = Long.MIN_VALUE
    private var multiclassIdleSinceMs = Long.MIN_VALUE
    private var handIdleSinceMs = Long.MIN_VALUE
    private var faceCompletedMs = Long.MIN_VALUE
    private var hasFaceAnchor = false
    private var faceAnchorCx = 0.5f
    private var faceAnchorCy = 0.5f
    private var faceAnchorRx = 0.2f
    @Volatile private var latestFaceBounds: FaceOcclusionDetector.FaceBounds? = null
    private var faceBoundsActive = false
    private var lastAuxSampleMs = Long.MIN_VALUE
    private val hairAnchorScratch = FloatArray(3)

    private var maskTex = 0
    private var maskW = 0
    private var maskH = 0
    private var lastMaskStamp = Long.MIN_VALUE
    private var lastMaskValidAtMs = Long.MIN_VALUE
    private val hairTex = HairMaskTexture()
    private var lastHairStamp = Long.MIN_VALUE
    private var lastHairValidAtMs = Long.MIN_VALUE
    private var lastFullFrameProbeMs = Long.MIN_VALUE

    // v3.10.6 (#6): @Volatile ensures cross-thread safe publication when rebuilt in onGlCreated() and read in configure().
    @Volatile private var lutLoader = LutLoader(lutCacheDir, lutAssets)
    private val lutPass = LutPass()
    private var lutHealthy = true
    private var lutFailed = ""
    private var lutRetryAt = Long.MIN_VALUE

    private val atlasDecoder = AtlasDecoder()
    private var blushTex = 0
    private var eyebrowTex = 0
    private var eyeMakeupTex = 0
    private var contourTex = 0
    private var irisTex = 0
    private var lastBoundLut = -1
    private var lastBoundBlush = -1
    private var lastBoundEyebrow = -1
    private var lastBoundEye = -1
    private var lastBoundContour = -1
    private var lastBoundIris = -1

    @Volatile private var maxFaces = 1
    @Volatile private var frameDelayFrames = 0
    @Volatile private var pipelineOptionsDirty = false

    @Volatile private var virtualBgMode = VirtualBackgroundMode.NONE
    @Volatile private var virtualBgTex = 0
    @Volatile private var virtualBgAspect = 0f
    @Volatile private var virtualBgStrength = 1f
    @Volatile private var virtualBgDirty = false

    private val stickers = arrayOfNulls<LiveBeautySticker>(MAX_STICKERS)
    @Volatile private var stickersDirty = false

    private val ar3dAccessories = arrayOfNulls<LiveBeautyAr3dAccessory>(MAX_STICKERS)
    @Volatile private var ar3dDirty = false
    // v3.10.6 (#6): @Volatile ensures cross-thread safe publication for lock-free requestStop() in onHostDetached().
    @Volatile private var virtualBgManager = VirtualBackgroundManager()
    private val arAccessoryManager = ArAccessoryManager()
    private val expressionTrigger = FaceExpressionTrigger()
    @Volatile private var latestExpressionReaction = FaceExpressionTrigger.Reaction()
    private var lastAutoVbgMode = VirtualBackgroundMode.NONE
    private var lastAutoVbgStrength = 1f
    private var lastAutoVbgTex = 0
    @Volatile private var occlusionMaskTex = 0
    @Volatile private var occlusionDirty = false
    @Volatile private var aiResidualTex = 0
    @Volatile private var aiRoiLeft = 0f
    @Volatile private var aiRoiTop = 0f
    @Volatile private var aiRoiWidth = 1f
    @Volatile private var aiRoiHeight = 1f
    @Volatile private var aiResidualStrength = 0f
    @Volatile private var aiResidualDirty = false

    private val light = LowLightDetector()
    private var lastLightSampleMs = Long.MIN_VALUE
    private var lightHealthy = true
    private var lightLuma = Float.NaN

    // MediaPipe VIDEO 模式要求输入时间戳严格单调递增，且需与 C++ FaceTimeline 查询时间戳保持同一单调毫秒时钟域。
    private var lastFrameTsMs = Long.MIN_VALUE
    private var lastFaceSampleMs = Long.MIN_VALUE
    private var lastBodySampleMs = Long.MIN_VALUE

    @Volatile private var cachedStats = BeautyPerfStats()

    override fun onGlCreated(context: Context) {
        if (!NativeBeautyBridge.isAvailable) {
            throw IllegalStateException("livebeauty_jni is not available on this ABI")
        }
        val appCtx = context.applicationContext
        val renderer = try { glGetString(GL_RENDERER) ?: "" } catch (_: Exception) { "" }
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val ramMb = try {
            val am = appCtx?.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val mi = ActivityManager.MemoryInfo()
            if (am != null) { am.getMemoryInfo(mi); (mi.totalMem / (1024L * 1024L)).toInt() } else 4096
        } catch (_: Exception) { 4096 }

        val created = NativeBeautyBridge.nativeCreate()
        if (created == 0L) {
            throw IllegalStateException("NativeBeautyBridge.nativeCreate returned 0")
        }
        // v3.10.5 (#1): Atomically reclaim any prior handle/workers, publish handle, acquire thermal/LUT,
        // and invoke nativeSetHardwareProfile(created, ...) inside lifecycleLock so a concurrent onHostDetached()
        // teardown cannot free `created` mid-initialization (C++ UAF).
        synchronized(lifecycleLock) {
            val createGen = lifecycleGen.incrementAndGet()
            val vbgWasClosed = virtualBgManager.isClosed
            if (handle != 0L || virtualBgManager.isClosed || lutLoader.isReleased) {
                teardownWorkersAndHandleLocked(contextAlive = false)
            }
            if (virtualBgManager.isClosed) {
                virtualBgManager = VirtualBackgroundManager()
            }
            if (lutLoader.isReleased) {
                lutLoader = LutLoader(lutCacheDir, lutAssets)
            }
            handle = created
            detached = false
            appContext = appCtx
            assets = lutAssets ?: appContext?.assets
            resetPending.set(false)
            lastFrameTsMs = Long.MIN_VALUE
            lastFaceSampleMs = Long.MIN_VALUE
            lastBodySampleMs = Long.MIN_VALUE
            lastMaskStamp = Long.MIN_VALUE
            lastMaskValidAtMs = Long.MIN_VALUE
            lastHairStamp = Long.MIN_VALUE
            lastHairValidAtMs = Long.MIN_VALUE
            lastFullFrameProbeMs = Long.MIN_VALUE
            blushTex = 0; eyebrowTex = 0; eyeMakeupTex = 0; contourTex = 0; irisTex = 0
            maskTex = 0; maskW = 0; maskH = 0
            lastAutoVbgMode = VirtualBackgroundMode.NONE
            lastAutoVbgTex = 0
            autoAr3dOwned = false
            lastConfigMaxFaces = 1
            if (vbgWasClosed) {
                synchronized(extLock) {
                    virtualBgTex = 0
                    virtualBgMode = VirtualBackgroundMode.NONE
                }
            }
            faceCompletedMs = Long.MIN_VALUE
            hasFaceAnchor = false
            lastCameraStampNs = 0L
            lastCameraFrameMs = Long.MIN_VALUE
            lastProcessMs = Long.MIN_VALUE
            lastOutTex = 0; lastOutW = 0; lastOutH = 0; lastDirectRendered = false
            emaFrameIntervalMs = 33f
            resumeFaceValidAfterMs = Long.MIN_VALUE
            prevFaceGpu = true
            hostLoadLevel = 0
            lastSyncedHostLoad = -1
            acquireThermalMonitor(appCtx)
            try {
                prewarmCursor = 0
                faceIdleSinceMs = Long.MIN_VALUE
                lastPoseHandShieldActive = false
                clearStaged()
                faceSampler.release()
                faceSampler.deferred = false
                val onAir = try { streaming() } catch (_: Exception) { false }
                val keepLock = alignEngaged && onAir
                frameDelay.release(keepLock)
                alignEngaged = keepLock
                alignHealthy = true
                alignOffSince = Long.MIN_VALUE
                refreshPublishedLatencyFrames()
                hairTex.release()
                lutHealthy = true
                lutFailed = ""
                lutRetryAt = Long.MIN_VALUE
                lutPass.release()
                lutLoader.restart { currentConfig.let { if (it.enabled) it.lutUrl else "" } }
                light.reset()
                lastLightSampleMs = Long.MIN_VALUE
                lightHealthy = true
                lightLuma = Float.NaN
                invalidateBoundAssets()
                lastSyncedShaking = false
                pipelineOptionsDirty = (maxFaces != 1 || frameDelayFrames != 0)
                virtualBgDirty = (virtualBgMode != VirtualBackgroundMode.NONE || virtualBgTex != 0)
                stickersDirty = stickers.any { it != null }
                ar3dDirty = ar3dAccessories.any { it != null }
                occlusionDirty = (occlusionMaskTex != 0)
                aiResidualDirty = (aiResidualTex != 0 && aiResidualStrength > 0f)
                // P4: 自动上报 GPU 渲染器名 / CPU 核心数 / 总内存，供 C++17 DeviceTierPolicy 自动分级调度
                NativeBeautyBridge.nativeSetHardwareProfile(created, renderer, cores, ramMb)
                // v3.10.6 (#6): Reclaim immediately if onHostDetached() raced while onGlCreated() held lifecycleLock.
                if (lifecycleGen.get() != createGen) {
                    detached = true
                    teardownWorkersAndHandleLocked(contextAlive = true)
                }
            } catch (t: Throwable) {
                releaseThermalMonitor()
                if (lifecycleGen.get() != createGen) {
                    detached = true
                }
                if (handle == created) {
                    teardownWorkersAndHandleLocked(contextAlive = true)
                }
                throw t
            }
        }
    }

    private fun teardownWorkersAndHandleLocked(contextAlive: Boolean) {
        // v3.10.6 (#6): Idempotently release thermal monitor in case acquireThermalMonitor() raced after onHostDetached().
        releaseThermalMonitor()
        clearFaceBoundsIfActive()
        faceWorker?.close(); faceWorker = null
        bodyWorker?.close(); bodyWorker = null
        rawAuxWorker?.close(); rawAuxWorker = null
        multiclassWorker?.close(); multiclassWorker = null
        handWorker?.close(); handWorker = null
        personSegmenter?.close(); personSegmenter = null
        hairSegmenter?.close(); hairSegmenter = null
        virtualBgManager.close(contextAlive = contextAlive)
        arAccessoryManager.release(contextAlive = contextAlive)
        lutLoader.release()
        atlasDecoder.cancel()
        val h = handle
        if (h != 0L) {
            handle = 0L
            val hook = nativeDestroyHookForTest
            if (hook != null) {
                hook(h, contextAlive)
            } else {
                try { NativeBeautyBridge.nativeReleaseGpu(h, contextAlive) } catch (_: Throwable) {}
                try { NativeBeautyBridge.nativeDestroy(h, contextAlive) } catch (_: Throwable) {}
            }
        }
        publishedLatencyFrames = 0
    }

    private fun destroyNativeHandle(contextAlive: Boolean) {
        synchronized(lifecycleLock) {
            val h = handle
            if (h == 0L) return
            handle = 0L
            val hook = nativeDestroyHookForTest
            if (hook != null) {
                hook(h, contextAlive)
            } else {
                try { NativeBeautyBridge.nativeReleaseGpu(h, contextAlive) } catch (_: Throwable) {}
                try { NativeBeautyBridge.nativeDestroy(h, contextAlive) } catch (_: Throwable) {}
            }
        }
    }

    override fun configure(config: VideoEffectsConfig) {
        currentConfig = config
        // v3.9.6 (gpuperf-m5): 参数变更时失效同帧缓存，确保暂停/重绘帧立刻反映新配置。
        lastDirectRendered = false
        lastOutTex = 0
        if (config.enabled && config.lutUrl.isNotEmpty() && config.lutUrl != lutFailed) {
            lutLoader.request(config.lutUrl)
        }
        synchronized(lifecycleLock) {
            val h = handle
            if (h == 0L || detached) return
            NativeBeautyBridge.nativeSetProOptions(h, config.relightStyle, config.performanceTier)
            NativeBeautyBridge.nativeSetHairStyle(h, config.hairDye, config.hairDyeColor, config.hairShine, config.preferHalfFloat)
            NativeBeautyBridge.nativeSetExpressionReactive(h, config.arExpressionTrigger)
            NativeBeautyBridge.nativeSetChromaKey(
                h,
                config.chromaKeyColor,
                config.chromaKeySimilarity,
                config.chromaKeySmoothness,
                config.chromaKeyDespill,
            )
            packConfigScalars(config, scalars)
            NativeBeautyBridge.nativeSetConfig(
                handle = h,
                enabled = config.enabled,
                skinOnly = config.skinOnly,
                compareOriginal = config.compareOriginal,
                scalars = scalars,
                filter = config.filter,
                lutUrl = config.lutUrl,
                lipstickColor = config.lipstickColor,
                lipstickFinish = config.lipstickFinish,
                blushStyle = config.blushStyle,
                blushColor = config.blushColor,
                eyebrowStyle = config.eyebrowStyle,
                eyebrowColor = config.eyebrowColor,
                eyeshadowColor = config.eyeshadowColor,
                contactLensStyle = config.contactLensStyle,
            )
        }
    }

    /** 配置双人同屏人数上限（1..2）与 C++ 零滞后帧对齐环帧数（0..4；动态 FrameDelay 接入时默认由宿主自动对齐）。 */
    fun setPipelineOptions(maxFaces: Int = 1, frameDelayFrames: Int = 0) {
        val clampedFaces = maxFaces.coerceIn(1, 2)
        val clampedDelay = frameDelayFrames.coerceIn(0, 4)
        synchronized(extLock) {
            if (this.maxFaces != clampedFaces) {
                this.maxFaces = clampedFaces
                faceWorker?.setMaxFaces(clampedFaces)
            }
            this.frameDelayFrames = clampedDelay
            pipelineOptionsDirty = true
            if (!(alignEngaged && alignHealthy && frameDelay.schedule.count > 0)) {
                publishedLatencyFrames = clampedDelay
            }
        }
    }

    /** v3.6.2: 显式上报陀螺仪/加速度计快速晃动状态（与 [isCameraShaking] 回调取逻辑或）。 */
    fun setCameraShaking(shaking: Boolean) {
        cameraShakingExplicit = shaking
    }

    /** 配置无绿幕虚拟背景替换纹理（GL_TEXTURE_2D）。 */
    fun setVirtualBackgroundTexture(
        glTextureId: Int,
        aspect: Float = 0f,
        mode: VirtualBackgroundMode = VirtualBackgroundMode.VIRTUAL_IMAGE,
        strength: Float = 1.0f,
    ) {
        val safeAspect = if (aspect.isFinite() && aspect >= 0f) aspect else 0f
        val safeStrength = if (strength.isFinite()) strength.coerceIn(0f, 1f) else 1f
        synchronized(extLock) {
            virtualBgTex = glTextureId
            virtualBgAspect = safeAspect
            virtualBgMode = if (glTextureId == 0 &&
                (mode == VirtualBackgroundMode.VIRTUAL_IMAGE ||
                    mode == VirtualBackgroundMode.VIRTUAL_BLUR ||
                    mode == VirtualBackgroundMode.CHROMA_KEY)
            ) {
                VirtualBackgroundMode.NONE
            } else {
                mode
            }
            virtualBgStrength = safeStrength
            virtualBgDirty = true
        }
    }

    /** 配置人脸锚定 2D AR 挂件贴纸层（slot 0..3，传 null 清除）。 */
    fun setSticker(slot: Int, sticker: LiveBeautySticker?) {
        if (slot !in 0 until MAX_STICKERS) return
        synchronized(extLock) {
            stickers[slot] = sticker
            stickersDirty = true
        }
    }

    /** 清除全部 2D AR 贴纸层。 */
    fun clearStickers() {
        synchronized(extLock) {
            stickers.fill(null)
            stickersDirty = true
        }
    }

    /** P2: 绑定外部人脸解析/手部遮挡 R8 纹理（255=可见皮肤，0=遮挡区）。 */
    fun setOcclusionMaskTexture(glTextureId: Int) {
        synchronized(extLock) {
            occlusionMaskTex = glTextureId
            occlusionDirty = true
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
        val safeLeft = if (roiLeft.isFinite()) roiLeft.coerceIn(0f, 1f) else 0f
        val safeTop = if (roiTop.isFinite()) roiTop.coerceIn(0f, 1f) else 0f
        val safeW = if (roiWidth.isFinite()) roiWidth.coerceIn(0f, 1f) else 1f
        val safeH = if (roiHeight.isFinite()) roiHeight.coerceIn(0f, 1f) else 1f
        val safeStrength = if (strength.isFinite()) strength.coerceIn(0f, 1f) else 1f
        synchronized(extLock) {
            aiResidualTex = glTextureId
            aiRoiLeft = safeLeft
            aiRoiTop = safeTop
            aiRoiWidth = safeW
            aiRoiHeight = safeH
            aiResidualStrength = safeStrength
            aiResidualDirty = true
        }
    }

    /** P4: 配置 3D 头部遮挡 AR 挂件层（slot 0..3，传 null 清除）。 */
    fun setAr3dAccessory(slot: Int, accessory: LiveBeautyAr3dAccessory?) {
        if (slot !in 0 until MAX_STICKERS) return
        synchronized(extLock) {
            ar3dAccessories[slot] = accessory
            ar3dDirty = true
        }
    }

    /** P4: 清除全部 3D AR 挂件层。 */
    fun clearAr3dAccessories() {
        synchronized(extLock) {
            ar3dAccessories.fill(null)
            ar3dDirty = true
        }
    }

    /** 读取 C++17 内核实时性能遥测快照。 */
    fun perfStats(): BeautyPerfStats = cachedStats

    override fun setHostLoadLevel(level: Int) {
        hostLoadLevel = level.coerceIn(0, 3)
    }

    override fun currentLoadLevel(): Int = cachedStats.loadLevel

    override fun prewarmStep(): Boolean {
        if (prewarmCursor >= PREWARM_SHADER_LIMIT || detached) return false
        return synchronized(lifecycleLock) {
            val h = handle
            if (h == 0L || detached) return@synchronized false
            val start = prewarmCursor
            prewarmCursor += PREWARM_SHADER_BATCH
            try { NativeBeautyBridge.nativePrewarm(h, start, PREWARM_SHADER_BATCH) } catch (_: Throwable) {
                prewarmCursor = PREWARM_SHADER_LIMIT
                return@synchronized false
            }
            prewarmCursor < PREWARM_SHADER_LIMIT
        }
    }

    private fun clearFaceBoundsIfActive() {
        if (faceBoundsActive || latestFaceBounds != null) {
            faceBoundsActive = false
            hasFaceAnchor = false
            latestFaceBounds = null
            try { onFaceBoundsCleared() } catch (_: Exception) {}
        }
    }

    override fun passthrough(inputTexture: Int, width: Int, height: Int, timestampNs: Long): Int {
        if (detached || inputTexture == 0 || width <= 0 || height <= 0) return inputTexture
        return synchronized(lifecycleLock) {
            if (detached) return@synchronized inputTexture
            clearFaceBoundsIfActive()
            passthroughLocked(inputTexture, width, height, timestampNs)
        }
    }

    private fun passthroughLocked(inputTexture: Int, width: Int, height: Int, timestampNs: Long): Int {
        val nowMs = clockMs()
        val newFrame = if (timestampNs != 0L) {
            timestampNs != lastCameraStampNs
        } else {
            lastCameraFrameMs == Long.MIN_VALUE || nowMs - lastCameraFrameMs >= VideoEffectsFilter.SAME_FRAME_MS
        }
        if (newFrame) {
            lastCameraStampNs = timestampNs
            lastCameraFrameMs = nowMs
        }
        val frameTsMs = if (newFrame || lastFrameTsMs == Long.MIN_VALUE) nextMonotonicTs(nowMs) else lastFrameTsMs
        lastProcessMs = nowMs
        lastOutTex = 0
        lastDirectRendered = false
        // v3.9.5 (tracking-c1): 对比原画期间暂停了人脸采样，重置完成时间戳并推进恢复门槛，
        // 松手后拒收暂停前的旧采样票据与旧延迟结果，防止 PacingLock 误判滞后。
        faceCompletedMs = Long.MIN_VALUE
        resumeFaceValidAfterMs = frameTsMs
        clearStaged()
        faceSampler.discardPending()
        // 对比原画期间持续推进 FrameDelay 环形缓冲，松手恢复美颜时无旧帧闪回、零卡顿。
        if (alignEngaged && alignHealthy && timestampNs != 0L) {
            try {
                val onAir = try { streaming() } catch (_: Exception) { false }
                val selected = if (newFrame) {
                    frameDelay.push(inputTexture, width, height, frameTsMs, timestampNs, Long.MIN_VALUE, onAir)
                } else {
                    frameDelay.selected
                }
                if (selected != 0) return selected
            } catch (_: Exception) {
                alignHealthy = false
                setDeferred(false)
            }
        }
        return inputTexture
    }

    private fun releaseInactiveVirtualBg() {
        // v3.9.12 (#22): Check virtualBgManager.hasActiveResources so video DecodeSession / OES / pending decode
        // jobs are released even before the first frame populates glTextureId.
        if (lastAutoVbgTex != 0 || lastAutoVbgMode != VirtualBackgroundMode.NONE || virtualBgManager.hasActiveResources) {
            virtualBgManager.release(contextAlive = true)
            lastAutoVbgTex = 0
            lastAutoVbgMode = VirtualBackgroundMode.NONE
            setVirtualBackgroundTexture(0, 0f, VirtualBackgroundMode.NONE, 0f)
        }
    }

    override fun onBypassFrame(inputTexture: Int, width: Int, height: Int, timestampNs: Long, nowMs: Long): Int {
        if (detached) return inputTexture
        return synchronized(lifecycleLock) {
            if (detached) return@synchronized inputTexture
            clearFaceBoundsIfActive()
            releaseInactiveVirtualBg()
            reclaimIdleWorkers(
                nowMs = nowMs,
                keepFace = false,
                keepBody = false,
                keepSeg = false,
                keepHair = false,
                keepMulticlass = false,
                keepHands = false,
            )
            val onAir = try { streaming() } catch (_: Exception) { false }
            if (onAir && alignEngaged && alignHealthy && timestampNs != 0L && inputTexture != 0 && width > 0 && height > 0) {
                // 推流中关闭美颜：与对比原画一致持续推进 FrameDelay 环形缓冲，严守直播中延后只增不减契约。
                return@synchronized passthroughLocked(inputTexture, width, height, timestampNs)
            }
            onBypassLocked(nowMs)
            inputTexture
        }
    }

    override fun onBypass(nowMs: Long) {
        if (detached) return
        synchronized(lifecycleLock) {
            if (detached) return
            onBypassLocked(nowMs)
        }
    }

    private fun onBypassLocked(nowMs: Long) {
        clearFaceBoundsIfActive()
        lastOutTex = 0
        lastDirectRendered = false
        lastProcessMs = Long.MIN_VALUE
        releaseInactiveVirtualBg()
        if (alignEngaged) {
            val onAir = try { streaming() } catch (_: Exception) { false }
            if (!onAir) {
                // v3.9.6 (gpuperf-m1/tracking-m1 P0): 仅在非推流态清空缓冲，并保持已分配槽位容量。
                frameDelay.resetRing()
                if (alignOffSince == Long.MIN_VALUE) alignOffSince = nowMs
                else if (nowMs - alignOffSince >= VideoEffectsFilter.ALIGN_FREE_MS) {
                    try { frameDelay.free() } catch (_: Exception) {}
                    alignEngaged = false
                    setDeferred(false)
                    alignOffSince = Long.MIN_VALUE
                }
            }
            refreshPublishedLatencyFrames()
        }
        reclaimIdleWorkers(
            nowMs = nowMs,
            keepFace = false,
            keepBody = false,
            keepSeg = false,
            keepHair = false,
            keepMulticlass = false,
            keepHands = false,
        )
    }

    override fun resetTracking() {
        resetPending.set(true)
        faceWorker?.reset()
        bodyWorker?.reset()
        rawAuxWorker?.reset()
        multiclassWorker?.reset()
        handWorker?.reset()
        personSegmenter?.resetTemporal()
        personSegmenter?.state?.reset()
        hairSegmenter?.state?.reset()
        latestFaceBounds = null
    }

    override fun process(inputTexture: Int, width: Int, height: Int, timestampNs: Long): Int =
        processInternal(inputTexture, width, height, timestampNs, dstFbo = 0)

    /** CameraX / Camera2 / WebRTC `GL_TEXTURE_EXTERNAL_OES` 一步直入处理（GL 线程）。 */
    fun processOes(
        oesTexture: Int,
        stMatrix16: FloatArray?,
        width: Int,
        height: Int,
        timestampNs: Long,
    ): Int {
        if (detached) return 0
        return synchronized(lifecycleLock) {
            if (detached) return@synchronized 0
            val h = handle
            if (h == 0L || oesTexture == 0 || width <= 0 || height <= 0) return@synchronized 0
            val converted = NativeBeautyBridge.nativeConvertOesTo2D(h, oesTexture, stMatrix16, width, height)
            if (converted == 0) return@synchronized 0
            // v3.10.2 (#13): Match VideoEffectsFilter.drawEngine state machine on direct OES path
            // so disabled/compareOriginal frames properly release idle workers & skip full AI inference.
            val cfg = currentConfig
            if (!cfg.enabled) {
                return@synchronized onBypassFrame(converted, width, height, timestampNs, clockMs())
            }
            if (cfg.compareOriginal) {
                clearFaceBoundsIfActive()
                return@synchronized passthroughLocked(converted, width, height, timestampNs)
            }
            processInternalLocked(h, converted, width, height, timestampNs, dstFbo = 0)
        }
    }

    override fun processToFbo(inputTexture: Int, width: Int, height: Int, timestampNs: Long, dstFbo: Int): Boolean {
        if (dstFbo == 0) return false
        return processInternal(inputTexture, width, height, timestampNs, dstFbo = dstFbo) == DIRECT_FBO_SENTINEL
    }

    private fun processInternal(inputTexture: Int, width: Int, height: Int, timestampNs: Long, dstFbo: Int): Int {
        if (detached) return inputTexture
        return synchronized(lifecycleLock) {
            if (detached) return@synchronized inputTexture
            val h = handle
            if (h == 0L || inputTexture == 0 || width <= 0 || height <= 0) return@synchronized inputTexture
            processInternalLocked(h, inputTexture, width, height, timestampNs, dstFbo)
        }
    }

    private fun processInternalLocked(
        h: Long,
        inputTexture: Int,
        width: Int,
        height: Int,
        timestampNs: Long,
        dstFbo: Int,
    ): Int {

        val nowMs = clockMs()
        // v3.9.5 (tracking-n1): 使用相对帧间隔门槛 max(250ms, (delay+2)*emaInterval)，
        // 避免低帧率（15fps/66ms）或偶发 GC 抖动误清空缓冲，真正切后台/恢复时再清缓冲与暂存票据。
        val resetGapMs = maxOf(250L, ((frameDelay.schedule.lock.delay + 2) * emaFrameIntervalMs).toLong())
        if (lastProcessMs != Long.MIN_VALUE && nowMs - lastProcessMs > resetGapMs && alignEngaged) {
            // v3.9.6 (gpuperf-m1/tracking-m1 P0): 保持已分配槽位容量，杜绝切后台/暂停恢复后读写未分配槽位。
            frameDelay.resetRing()
            lastOutTex = 0
            lastDirectRendered = false
            faceCompletedMs = Long.MIN_VALUE
            resumeFaceValidAfterMs = nowMs
            clearStaged()
            faceSampler.discardPending()
        }
        lastProcessMs = nowMs

        val newFrame = if (timestampNs != 0L) {
            timestampNs != lastCameraStampNs
        } else {
            lastCameraFrameMs == Long.MIN_VALUE || nowMs - lastCameraFrameMs >= VideoEffectsFilter.SAME_FRAME_MS
        }
        if (newFrame) {
            if (lastCameraFrameMs != Long.MIN_VALUE) {
                val dt = nowMs - lastCameraFrameMs
                if (dt in 8L..120L) {
                    emaFrameIntervalMs += 0.15f * (dt.toFloat() - emaFrameIntervalMs)
                }
            }
            lastCameraStampNs = timestampNs
            lastCameraFrameMs = nowMs
            lastDirectRendered = false
        } else if (dstFbo != 0 && lastDirectRendered && lastOutW == width && lastOutH == height) {
            // v3.9.5 (gpuperf-n5): 同相机帧重复直写调用直接命中缓存，避免整条管线重复执行。
            return DIRECT_FBO_SENTINEL
        } else if (dstFbo == 0 && lastOutTex != 0 && lastOutW == width && lastOutH == height) {
            // v3.9.4 (D3/gpuperf-5): 同相机帧重复调用（预览+编码双渲染）直接复用已产出纹理，跳过重复全管线 GPU 渲染。
            return lastOutTex
        }
        val frameTsMs = if (newFrame || lastFrameTsMs == Long.MIN_VALUE) nextMonotonicTs(nowMs) else lastFrameTsMs

        if (resetPending.compareAndSet(true, false)) {
            NativeBeautyBridge.nativeResetTracking(h)
            lastMaskStamp = Long.MIN_VALUE
            lastMaskValidAtMs = Long.MIN_VALUE
            lastHairStamp = Long.MIN_VALUE
            lastHairValidAtMs = Long.MIN_VALUE
            lastFullFrameProbeMs = Long.MIN_VALUE
            lastFaceSampleMs = Long.MIN_VALUE
            lastBodySampleMs = Long.MIN_VALUE
            lastMulticlassSampleMs = Long.MIN_VALUE
            lastHandSampleMs = Long.MIN_VALUE
            lastHandShieldActive = false
            lastPoseHandShieldActive = false
            // v3.9.12 (#24): Reset handClassifier strictly on GL thread alongside consumeHandResult().
            handClassifier.reset()
            faceCompletedMs = Long.MIN_VALUE
            hasFaceAnchor = false
            lastSyncedShaking = false
            lastOutTex = 0
            lastDirectRendered = false
            clearStaged()
            faceSampler.discardPending()
        }

        val shakingNow = cameraShakingExplicit || try { isCameraShaking() } catch (_: Exception) { false }
        if (shakingNow != lastSyncedShaking) {
            lastSyncedShaking = shakingNow
            try { NativeBeautyBridge.nativeSetCameraShaking(h, shakingNow) } catch (_: Throwable) {}
        }

        // v3.9.6 (gpuperf-m2/cpuperf-m4/cpuperf-d1): 从进程级引用计数 SharedThermalMonitor 零阻塞读取 @Volatile 热档位，
        // 避免进出直播间线程泄漏与 GL 重建 4-7s 降级重置空窗。
        val thermalLoadLevel = SharedThermalMonitor.currentLoadLevel()
        val combinedHostLoad = maxOf(hostLoadLevel, thermalLoadLevel)
        if (combinedHostLoad != lastSyncedHostLoad) {
            lastSyncedHostLoad = combinedHostLoad
            try { NativeBeautyBridge.nativeSetHostLoadLevel(h, combinedHostLoad) } catch (_: Throwable) {}
        }

        val cfg = currentConfig
        if (cfg.maxFaces != lastConfigMaxFaces) {
            lastConfigMaxFaces = cfg.maxFaces
            if (cfg.maxFaces != maxFaces) {
                setPipelineOptions(maxFaces = cfg.maxFaces, frameDelayFrames = frameDelayFrames)
            }
        }
        syncVirtualBackgroundFromConfig(cfg, nowMs)
        syncArAccessoryFromConfig(cfg)
        val hasStickers: Boolean
        val hasAr3d: Boolean
        val wantVirtualBg: Boolean
        val wantChromaBg: Boolean
        synchronized(extLock) {
            hasStickers = stickers.any { it != null && it.enabled && it.glTextureId != 0 }
            hasAr3d = ar3dAccessories.any { it != null && it.enabled && it.glTextureId != 0 }
            wantVirtualBg = (virtualBgMode == VirtualBackgroundMode.VIRTUAL_IMAGE || virtualBgMode == VirtualBackgroundMode.VIRTUAL_BLUR) && virtualBgTex != 0
            wantChromaBg = virtualBgMode == VirtualBackgroundMode.CHROMA_KEY && virtualBgTex != 0
        }
        val wantVbgPreset = isVbgPresetRequested(cfg)
        val curLoad = cachedStats.loadLevel

        // 区分「配置需求（用于空闲回收，避免过载暂停引发加载-卸载抖动）」与「当前负载允许运行」。
        val wantFaceByConfig = faceHealthy && (
            needsFace(cfg) ||
                (cfg.enabled && !cfg.compareOriginal && (
                    wantVirtualBg || wantChromaBg || hasStickers || hasAr3d ||
                        cfg.arAccessory != ArAccessoryManager.ACCESSORY_NONE
                    ))
            )
        val wantBodyByConfig = bodyHealthy && needsBody(cfg)
        val wantSegByConfig = shouldRunSegmentation(
            cfg = cfg,
            segHealthy = segHealthy,
            wantVirtualBg = wantVirtualBg,
            wantChromaBg = wantChromaBg,
            wantVbgPreset = wantVbgPreset,
        )
        val wantMulticlassByConfig = shouldRunMulticlassParser(cfg, multiclassHealthy, loadLevel = 0)
        // v3.9.4 (E3/cpuperf-9): 瘦腰护手直接复用姿态 33 点手掌坐标，仅在开启手势特效时才拉起独立 HandGestureTracker CPU 模型。
        val wantHandsByConfig = handHealthy && cfg.enabled && !cfg.compareOriginal && cfg.gestureEffects

        val wantFace = wantFaceByConfig
        val wantBody = wantBodyByConfig && curLoad < 1
        val wantSeg = wantSegByConfig
        val wantMulticlass = shouldRunMulticlassParser(cfg, multiclassHealthy, curLoad)
        // v3.9.8 (seg-10): 只要 6 分类分割健康运行，即已将 hair 通道提交给 C++（autoParseHairTex_），
        // 禁止在「美妆 + 背景虚化」场景再拉起旧 512² CPU HairSegmenter 导致三模型并跑。
        val multiclassProvidingHairByConfig = resolveMulticlassProvidingHair(wantMulticlassByConfig)
        val multiclassProvidingHair = resolveMulticlassProvidingHair(wantMulticlass)
        val mattingActive = wantSeg && (personSegmenter?.isUsingMatting ?: true)
        val vbgActive = cfg.enabled && !cfg.compareOriginal && (wantVirtualBg || wantVbgPreset)
        val wantHairByConfig = shouldRunLegacyHairSegmenter(
            cfg = cfg,
            vbgActive = vbgActive,
            multiclassProvidingHair = multiclassProvidingHairByConfig,
            mattingActive = mattingActive,
            hairHealthy = hairHealthy,
            loadLevel = 0,
        )
        val wantHair = shouldRunLegacyHairSegmenter(
            cfg = cfg,
            vbgActive = vbgActive,
            multiclassProvidingHair = multiclassProvidingHair,
            mattingActive = mattingActive,
            hairHealthy = hairHealthy,
            loadLevel = curLoad,
        )
        val wantHands = wantHandsByConfig && curLoad < 2
        val wantMakeup = cfg.enabled && !cfg.compareOriginal && needsMakeupAtlases(cfg)
        val wantBlendshapes = cfg.enabled && !cfg.compareOriginal && cfg.arExpressionTrigger &&
            (hasAr3d || hasStickers || cfg.arAccessory != ArAccessoryManager.ACCESSORY_NONE)
        faceWorker?.setOutputBlendshapes(wantBlendshapes)

        // 0. 延迟回读（ES 3.0 双 PBO）：新相机帧开头零阻塞映射上一帧 DMA 小图并分发给 worker。
        if (newFrame && faceSampler.deferred) {
            collectDeferred(nowMs)
        }

        // 1. 消费后台 worker 产出的最新人脸 / 姿态 / 手势结果（更新 faceCompletedMs，供本帧 FrameDelay 对齐测量）。
        consumeFaceResult(h, wantFace)
        consumeBodyResult(h, cfg, wantBody, wantHands)
        consumeHandResult(h, cfg, wantHands, width, height, nowMs)
        val segCompletedMs = if (wantSeg) {
            personSegmenter?.state?.snapshot(nowMs)?.completed ?: Long.MIN_VALUE
        } else Long.MIN_VALUE

        // 2. 驱动本帧采样：每帧 30Hz GPU 采样（FACE_GPU_INTERVAL_MS = 1ms）+ 远景 256×256 ROI + 异步 PBO 回读。
        if (newFrame) {
            driveSampling(
                h, inputTexture, width, height, frameTsMs, nowMs,
                wantFace, wantBody, wantSeg, wantHair, wantMulticlass, wantHands, wantBlendshapes,
                keepFace = wantFaceByConfig,
                keepBody = wantBodyByConfig,
                keepSeg = wantSegByConfig,
                keepHair = wantHairByConfig,
                keepMulticlass = wantMulticlassByConfig,
                keepHands = wantHandsByConfig,
            )
            frameDelay.schedule.lock.onStall(faceSampler.takeStallNs())
        }

        // 3. 动态 FrameDelay 零滞后时空对齐（对齐 VideoEffectsFilter：GPU 1-2 帧 / CPU 2-6 帧动态锁定，直播中只增不减）。
        // v3.9.6 (tracking-m4/cpuperf-m1/segmentation-m2): L2 限频（45ms）期间直接冻结 PacingLock 测量（传 MIN_VALUE），
        // 绝不回退到 100ms 间隔的 segCompletedMs 导致推流延后永久拉长 2-4 帧，同时保持 tracking 对齐不断开。
        val faceTracking = wantFace && timestampNs != 0L
        val bodyTracking = wantBody && timestampNs != 0L
        val segTracking = wantSeg && timestampNs != 0L
        val tracking = faceTracking || bodyTracking || segTracking
        val curFaceGpu = faceWorker?.gpu ?: prevFaceGpu
        if (prevFaceGpu && !curFaceGpu && alignEngaged) {
            // v3.9.5 (tracking-2): GPU 推理异常回退至 CPU 时立即拉起延后先验，消除 60-90s 外推窗口。
            frameDelay.schedule.lock.onDelegateFallback(PacingLock.PRIOR_CPU)
        }
        prevFaceGpu = curFaceGpu
        val trackCompleted = resolveAlignedTrackCompletedMs(
            faceTracking = faceTracking,
            segTracking = segTracking,
            faceCompletedMs = faceCompletedMs,
            segCompletedMs = segCompletedMs,
            loadLevel = curLoad,
        )
        val onAir = try { streaming() } catch (_: Exception) { false }
        if (!alignEngaged && tracking && alignHealthy) {
            alignEngaged = true
            frameDelay.engage(if (faceWorker?.gpu == false) PacingLock.PRIOR_CPU else PacingLock.PRIOR_GPU)
        }
        if (alignEngaged) {
            if (!cfg.enabled && !onAir) {
                if (alignOffSince == Long.MIN_VALUE) alignOffSince = nowMs
                else if (nowMs - alignOffSince >= VideoEffectsFilter.ALIGN_FREE_MS) {
                    try { frameDelay.free() } catch (_: Exception) {}
                    alignEngaged = false
                    setDeferred(false)
                }
            } else {
                alignOffSince = Long.MIN_VALUE
            }
        }
        var displayTex = inputTexture
        var displayTsMs = frameTsMs
        if (alignEngaged && alignHealthy && timestampNs != 0L) {
            try {
                val selected = if (newFrame) {
                    frameDelay.push(inputTexture, width, height, frameTsMs, timestampNs, trackCompleted, onAir)
                } else {
                    frameDelay.selected
                }
                if (selected != 0) {
                    displayTex = selected
                    displayTsMs = frameDelay.schedule.time
                }
                setDeferred(frameDelay.schedule.lock.deferredReadback)
            } catch (_: Exception) {
                alignHealthy = false
                displayTex = inputTexture
                displayTsMs = frameTsMs
                setDeferred(false)
            }
        }
        refreshPublishedLatencyFrames()

        // 宿主 FrameDelay 已对齐时强制 C++ FrameDelayRing 为 0，避免双重延后。
        syncDynamicExtensions(h, hostAlignActive = alignEngaged && alignHealthy && timestampNs != 0L)

        // 4. 按最终显示帧的对齐时间 displayTsMs 提取人像与头发遮罩，并按设备/负载档位动态调节 MODNet 清晰度档。
        personSegmenter?.qualityTier = resolveMattingQualityTier(cfg.performanceTier, cachedStats)
        val activeMaskTex = consumePersonMask(wantSeg, displayTsMs, nowMs)
        val (activeHairTex, activeHairStamp) = consumeHairMask(wantHair, displayTsMs, nowMs, cfg, curLoad)

        // 5. 更新 LUT 与 5 张美妆贴图 GL 纹理（仅在任意纹理 ID 变化时发一次 nativeSetAssets）。
        val activeLutTex = updateLutTexture(cfg, nowMs)
        if (wantMakeup) {
            updateMakeupAtlases()
        }
        syncNativeAssets(h, activeLutTex)

        // 6. 调用统一 C++17 GLES RHI 管线执行本帧渲染（v3.9.4 支持直写宿主 dstFbo 省去整帧拷贝）。
        val ratio = try { bitrateRatio() } catch (_: Exception) { 1f }
        val resultCode = if (dstFbo != 0) {
            val directOk = NativeBeautyBridge.nativeProcessFrameToFbo(
                handle = h,
                inputGlTex = displayTex,
                width = width,
                height = height,
                frameTsMs = displayTsMs,
                nowMs = nowMs,
                personMaskGlTex = activeMaskTex,
                hairMaskGlTex = activeHairTex,
                hairMaskStampMs = activeHairStamp,
                lightLuma = lightLuma,
                bitrateRatio = ratio,
                dstFbo = dstFbo,
            )
            if (directOk) {
                lastDirectRendered = true
                lastOutTex = 0
                lastOutW = width
                lastOutH = height
                DIRECT_FBO_SENTINEL
            } else {
                // v3.9.5 (gpuperf-n5): 直写返回 false（如原画透传）时缓存 displayTex，紧随其后的回退 process() 直接复用，零重复渲染。
                lastDirectRendered = false
                lastOutTex = displayTex
                lastOutW = width
                lastOutH = height
                0
            }
        } else {
            val outTex = NativeBeautyBridge.nativeProcessFrameEx(
                handle = h,
                inputGlTex = displayTex,
                width = width,
                height = height,
                frameTsMs = displayTsMs,
                nowMs = nowMs,
                personMaskGlTex = activeMaskTex,
                hairMaskGlTex = activeHairTex,
                hairMaskStampMs = activeHairStamp,
                lightLuma = lightLuma,
                bitrateRatio = ratio,
            )
            val resolvedOut = if (outTex != 0) outTex else displayTex
            lastDirectRendered = false
            lastOutTex = resolvedOut
            lastOutW = width
            lastOutH = height
            resolvedOut
        }

        NativeBeautyBridge.nativeGetStats(h, statsScratch)
        cachedStats = BeautyPerfStats.fromRaw(statsScratch)

        // 严格履行 BeautyEngine.process 的 GL 状态契约（FBO/viewport 由调用方恢复）。
        glDisable(GL_CULL_FACE)
        glDisable(GL_BLEND)
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GL_TEXTURE_2D, 0)
        return resultCode
    }

    private fun acquireThermalMonitor(context: Context?) {
        if (thermalAcquired.compareAndSet(false, true)) {
            SharedThermalMonitor.acquire(context?.applicationContext)
        }
    }

    internal fun attachThermalForTest() {
        detached = false
        acquireThermalMonitor(null)
    }

    private fun releaseThermalMonitor() {
        if (thermalAcquired.compareAndSet(true, false)) {
            SharedThermalMonitor.release()
        }
    }

    override fun onHostDetached() {
        // v3.9.11 (#8) + v3.10.3 (#20) + v3.10.4 (#9): 主线程仅做非阻塞快速标记与唤醒，将争锁与视频解码线程 join(250ms) 卸载至后台守护线程；
        // 用 lifecycleGen 守卫异步 teardown，避免快速重建后被滞后任务误毁新句柄，同时删除锁外 clearFaceBoundsIfActive 数据竞态。
        val detachGen = lifecycleGen.incrementAndGet()
        detached = true
        releaseThermalMonitor()
        atlasDecoder.cancel()
        virtualBgManager.requestStop()
        val teardown = Runnable {
            synchronized(lifecycleLock) {
                if (!detached || lifecycleGen.get() != detachGen) return@synchronized
                teardownWorkersAndHandleLocked(contextAlive = false)
            }
        }
        val onMainThread = try {
            val main = Looper.getMainLooper()
            main != null && Looper.myLooper() === main
        } catch (_: Throwable) {
            false
        }
        if (onMainThread) {
            try {
                TEARDOWN_EXECUTOR.execute(teardown)
            } catch (_: RejectedExecutionException) {
                teardown.run()
            }
        } else {
            teardown.run()
        }
    }

    private fun reclaimIdleWorkers(
        nowMs: Long,
        keepFace: Boolean,
        keepBody: Boolean,
        keepSeg: Boolean,
        keepHair: Boolean,
        keepMulticlass: Boolean,
        keepHands: Boolean,
    ) {
        if (keepFace) {
            faceIdleSinceMs = Long.MIN_VALUE
        } else if (faceWorker != null) {
            if (faceIdleSinceMs == Long.MIN_VALUE) faceIdleSinceMs = nowMs
            else if (shouldReleaseIdleWorker(false, faceIdleSinceMs, nowMs)) {
                faceWorker?.close(); faceWorker = null; faceIdleSinceMs = Long.MIN_VALUE
                lastFaceSampleMs = Long.MIN_VALUE
                faceCompletedMs = Long.MIN_VALUE
                hasFaceAnchor = false
                clearFaceBoundsIfActive()
                clearStaged()
                faceSampler.discardPending()
            }
        }
        if (keepBody) {
            bodyIdleSinceMs = Long.MIN_VALUE
        } else if (bodyWorker != null) {
            if (bodyIdleSinceMs == Long.MIN_VALUE) bodyIdleSinceMs = nowMs
            else if (shouldReleaseIdleWorker(false, bodyIdleSinceMs, nowMs)) {
                bodyWorker?.close(); bodyWorker = null; bodyIdleSinceMs = Long.MIN_VALUE
                lastBodySampleMs = Long.MIN_VALUE
            }
        }
        if (keepSeg) {
            segIdleSinceMs = Long.MIN_VALUE
        } else if (personSegmenter != null) {
            if (segIdleSinceMs == Long.MIN_VALUE) segIdleSinceMs = nowMs
            else if (shouldReleaseIdleWorker(false, segIdleSinceMs, nowMs)) {
                personSegmenter?.close(); personSegmenter = null; segIdleSinceMs = Long.MIN_VALUE
                lastMaskStamp = Long.MIN_VALUE
            }
        }
        if (keepHair) {
            hairIdleSinceMs = Long.MIN_VALUE
        } else if (hairSegmenter != null) {
            if (hairIdleSinceMs == Long.MIN_VALUE) hairIdleSinceMs = nowMs
            else if (shouldReleaseIdleWorker(false, hairIdleSinceMs, nowMs)) {
                hairSegmenter?.close(); hairSegmenter = null; hairIdleSinceMs = Long.MIN_VALUE
                lastHairStamp = Long.MIN_VALUE
            }
        }
        if (keepMulticlass) {
            multiclassIdleSinceMs = Long.MIN_VALUE
        } else if (multiclassWorker != null) {
            if (multiclassIdleSinceMs == Long.MIN_VALUE) multiclassIdleSinceMs = nowMs
            else if (shouldReleaseIdleWorker(false, multiclassIdleSinceMs, nowMs)) {
                multiclassWorker?.close(); multiclassWorker = null; multiclassIdleSinceMs = Long.MIN_VALUE
                lastMulticlassSampleMs = Long.MIN_VALUE
            }
        }
        if (keepHands) {
            handIdleSinceMs = Long.MIN_VALUE
        } else if (handWorker != null) {
            if (handIdleSinceMs == Long.MIN_VALUE) handIdleSinceMs = nowMs
            else if (shouldReleaseIdleWorker(false, handIdleSinceMs, nowMs)) {
                handWorker?.close(); handWorker = null; handIdleSinceMs = Long.MIN_VALUE
                lastHandSampleMs = Long.MIN_VALUE
            }
        }
    }

    private var lastSyncedCppDelay = 0
    private var lastSyncedMaxFaces = 1
    private var lastSyncedShaking = false

    private fun syncDynamicExtensions(h: Long, hostAlignActive: Boolean) {
        val shakingNow = cameraShakingExplicit || try { isCameraShaking() } catch (_: Exception) { false }
        if (shakingNow != lastSyncedShaking) {
            lastSyncedShaking = shakingNow
            try { NativeBeautyBridge.nativeSetCameraShaking(h, shakingNow) } catch (_: Throwable) {}
        }
        var doPipe = false
        var snapMaxFaces = 1
        var snapCppDelay = 0
        var doVbg = false
        var snapVbgTex = 0
        var snapVbgAspect = 0f
        var snapVbgMode = VirtualBackgroundMode.NONE
        var snapVbgStrength = 1f
        var snapStickers: Array<LiveBeautySticker?>? = null
        var snapAr3d: Array<LiveBeautyAr3dAccessory?>? = null
        var doOcc = false
        var snapOccTex = 0
        var doAi = false
        var snapAiTex = 0
        var snapAiL = 0f
        var snapAiT = 0f
        var snapAiW = 1f
        var snapAiH = 1f
        var snapAiStr = 0f
        synchronized(extLock) {
            val targetCppDelay = if (hostAlignActive) 0 else frameDelayFrames
            if (pipelineOptionsDirty || targetCppDelay != lastSyncedCppDelay || maxFaces != lastSyncedMaxFaces) {
                pipelineOptionsDirty = false
                lastSyncedCppDelay = targetCppDelay
                lastSyncedMaxFaces = maxFaces
                doPipe = true
                snapMaxFaces = maxFaces
                snapCppDelay = targetCppDelay
            }
            if (virtualBgDirty) {
                virtualBgDirty = false
                doVbg = true
                snapVbgTex = virtualBgTex
                snapVbgAspect = virtualBgAspect
                snapVbgMode = virtualBgMode
                snapVbgStrength = virtualBgStrength
            }
            if (stickersDirty) {
                stickersDirty = false
                snapStickers = stickers.copyOf()
            }
            if (ar3dDirty) {
                ar3dDirty = false
                snapAr3d = ar3dAccessories.copyOf()
            }
            if (occlusionDirty) {
                occlusionDirty = false
                doOcc = true
                snapOccTex = occlusionMaskTex
            }
            if (aiResidualDirty) {
                aiResidualDirty = false
                doAi = true
                snapAiTex = aiResidualTex
                snapAiL = aiRoiLeft
                snapAiT = aiRoiTop
                snapAiW = aiRoiWidth
                snapAiH = aiRoiHeight
                snapAiStr = aiResidualStrength
            }
        }
        if (doPipe) {
            NativeBeautyBridge.nativeSetPipelineOptions(h, snapMaxFaces, snapCppDelay)
        }
        if (doVbg) {
            NativeBeautyBridge.nativeSetVirtualBackground(
                handle = h,
                bgGlTex = snapVbgTex,
                bgAspect = snapVbgAspect,
                mode = snapVbgMode.wireName,
                strength = snapVbgStrength,
            )
        }
        snapStickers?.let { arr ->
            NativeBeautyBridge.nativeClearStickers(h)
            for (slot in 0 until MAX_STICKERS) {
                val s = arr[slot] ?: continue
                if (s.enabled && s.glTextureId != 0) {
                    NativeBeautyBridge.nativeSetSticker(
                        handle = h,
                        slot = slot,
                        enabled = true,
                        anchor = s.anchor.id,
                        texGlId = s.glTextureId,
                        scale = s.scale,
                        offsetX = s.offsetX,
                        offsetY = s.offsetY,
                        rotationRad = s.rotationRad,
                        opacity = s.opacity,
                        textureAspect = s.textureAspect,
                    )
                }
            }
        }
        snapAr3d?.let { arr ->
            NativeBeautyBridge.nativeClearAr3dAccessories(h)
            for (slot in 0 until MAX_STICKERS) {
                val a = arr[slot] ?: continue
                if (a.enabled && a.glTextureId != 0) {
                    NativeBeautyBridge.nativeSetAr3dAccessoryEx(
                        handle = h,
                        slot = slot,
                        enabled = true,
                        anchor = a.anchor.id,
                        texGlId = a.glTextureId,
                        scale = a.scale,
                        offsetX = a.offsetX,
                        offsetY = a.offsetY,
                        offsetZ = a.offsetZ,
                        yawRad = a.yawRad,
                        pitchRad = a.pitchRad,
                        rollRad = a.rollRad,
                        opacity = a.opacity,
                        textureAspect = a.textureAspect,
                        springStiffness = a.springStiffness,
                        springDamping = a.springDamping,
                        headOcclusion = a.headOcclusion,
                        meshPreset = a.meshPreset.id,
                        triggerRule = a.triggerRule,
                    )
                }
            }
        }
        if (doOcc) {
            NativeBeautyBridge.nativeSetOcclusionMask(h, snapOccTex)
        }
        if (doAi) {
            NativeBeautyBridge.nativeSetAiResidual(
                h, snapAiTex, snapAiL, snapAiT, snapAiW, snapAiH, snapAiStr,
            )
        }
    }

    private fun syncVirtualBackgroundFromConfig(cfg: VideoEffectsConfig, nowMs: Long) {
        val active = cfg.enabled && !cfg.compareOriginal && cfg.virtualBgPreset != VirtualBackgroundManager.PRESET_NONE
        if (!active && lastAutoVbgTex == 0 && lastAutoVbgMode == VirtualBackgroundMode.NONE) {
            virtualBgManager.sync(VirtualBackgroundManager.PRESET_NONE, "", "", nowMs)
            return
        }
        val preset = if (active) cfg.virtualBgPreset else VirtualBackgroundManager.PRESET_NONE
        val changed = virtualBgManager.sync(preset, cfg.virtualBgImagePath, cfg.virtualBgVideoPath, nowMs)
        val tex = if (active) virtualBgManager.glTextureId else 0
        val mode = when {
            !active || tex == 0 -> VirtualBackgroundMode.NONE
            cfg.chromaKeyEnabled -> VirtualBackgroundMode.CHROMA_KEY
            cfg.backgroundBlur > 0.05f -> VirtualBackgroundMode.VIRTUAL_BLUR
            else -> VirtualBackgroundMode.VIRTUAL_IMAGE
        }
        val strength = cfg.virtualBgStrength.coerceIn(0f, 1f)
        if (changed || tex != lastAutoVbgTex || mode != lastAutoVbgMode || kotlin.math.abs(strength - lastAutoVbgStrength) > 0.005f) {
            lastAutoVbgTex = tex
            lastAutoVbgMode = mode
            lastAutoVbgStrength = strength
            setVirtualBackgroundTexture(tex, virtualBgManager.textureAspect, mode, strength)
        }
    }

    private fun syncArAccessoryFromConfig(cfg: VideoEffectsConfig) {
        val active = cfg.enabled && !cfg.compareOriginal && cfg.arAccessory != ArAccessoryManager.ACCESSORY_NONE
        if (!active && !autoAr3dOwned) return
        // C++ FaceExpressionBus 已通过 nativeSetExpressionReactive + nativeSubmitFaceBlendshapes 统一驱动表情缩放/弹跳，
        // Kotlin 侧只传中性 Reaction 避免平方重复放大与逐帧 JNI 重复下发。
        val resolved = arAccessoryManager.resolve(
            if (active) cfg.arAccessory else ArAccessoryManager.ACCESSORY_NONE,
            FaceExpressionTrigger.Reaction(),
        )
        autoAr3dOwned = active && resolved != null
        val curSlot0 = synchronized(extLock) { ar3dAccessories[0] }
        if (curSlot0 != resolved) {
            setAr3dAccessory(0, resolved)
        }
    }

    override fun onGlReleased(contextAlive: Boolean) {
        // v3.10.5 (#11): Bump lifecycleGen so any queued async detach teardown skips double release.
        lifecycleGen.incrementAndGet()
        detached = true
        releaseThermalMonitor()
        var wasDark = false
        synchronized(lifecycleLock) {
        clearFaceBoundsIfActive()
        wasDark = light.dark
        light.reset()
        lightLuma = Float.NaN

        faceWorker?.close(); faceWorker = null
        bodyWorker?.close(); bodyWorker = null
        rawAuxWorker?.close(); rawAuxWorker = null
        multiclassWorker?.close(); multiclassWorker = null
        handWorker?.close(); handWorker = null
        handClassifier.reset()
        lastHandShieldActive = false
        lastMulticlassSampleMs = Long.MIN_VALUE
        lastHandSampleMs = Long.MIN_VALUE
        personSegmenter?.close(); personSegmenter = null
        hairSegmenter?.close(); hairSegmenter = null
        virtualBgManager.close(contextAlive)
        arAccessoryManager.release(contextAlive)
        lutLoader.release()
        expressionTrigger.reset()
        latestExpressionReaction = FaceExpressionTrigger.Reaction()
        lastAutoVbgMode = VirtualBackgroundMode.NONE
        lastAutoVbgTex = 0
        autoAr3dOwned = false
        lastConfigMaxFaces = 1
        atlasDecoder.cancel()
        clearStaged()
        faceSampler.deferred = false
        faceCompletedMs = Long.MIN_VALUE
        hasFaceAnchor = false
        latestFaceBounds = null
        lastAuxSampleMs = Long.MIN_VALUE
        lastCameraStampNs = 0L
        lastCameraFrameMs = Long.MIN_VALUE

        if (contextAlive) {
            frameDelay.delete()
            faceSampler.delete()
            lutPass.delete()
            hairTex.delete()
            deleteMaskTexture()
            deleteMakeupAtlases()
        } else {
            frameDelay.release(keepLock = false)
            faceSampler.release()
            lutPass.release()
            hairTex.release()
            maskTex = 0; maskW = 0; maskH = 0; lastMaskStamp = Long.MIN_VALUE; lastMaskValidAtMs = Long.MIN_VALUE
            lastHairStamp = Long.MIN_VALUE
            lastHairValidAtMs = Long.MIN_VALUE
            lastFullFrameProbeMs = Long.MIN_VALUE
            blushTex = 0; eyebrowTex = 0; eyeMakeupTex = 0; contourTex = 0; irisTex = 0
        }
        alignEngaged = false
        alignHealthy = true
        alignOffSince = Long.MIN_VALUE
        refreshPublishedLatencyFrames()
        invalidateBoundAssets()

        destroyNativeHandle(contextAlive)
        }
        if (wasDark) {
            try { onLowLight(false) } catch (_: Exception) {}
        }
    }

    private fun nextMonotonicTs(nowMs: Long): Long {
        val ts = if (lastFrameTsMs == Long.MIN_VALUE || nowMs > lastFrameTsMs) nowMs else lastFrameTsMs + 1L
        lastFrameTsMs = ts
        return ts
    }

    private fun consumeFaceResult(h: Long, wantFace: Boolean) {
        // v3.9.12 (#21): Clear active face bounds immediately when face tracking is turned off,
        // even if no new worker result is pending in the slot.
        if (!wantFace) {
            faceWorker?.pollResult()
            clearFaceBoundsIfActive()
            return
        }
        val worker = faceWorker ?: return
        val res = worker.pollResult() ?: return
        // 丢脸与命中均更新完成时间戳：供 FrameDelay 动态测量推理延后；跳过暂停/恢复前的旧采样结果避免误增延后。
        if (res.sampleTsMs >= resumeFaceValidAfterMs && res.sampleTsMs > faceCompletedMs) {
            faceCompletedMs = res.sampleTsMs
        }
        val pts = res.mpXy
        if (pts != null && res.faceCount > 0 && res.pointsPerFace >= 468) {
            // 记录主脸归一化质心与半宽（顶向下 MediaPipe 坐标），供 HairSegmenter 运动门控锚定。
            val x234 = pts[234 * 2]; val y234 = pts[234 * 2 + 1]
            val x454 = pts[454 * 2]; val y454 = pts[454 * 2 + 1]
            val x10 = pts[10 * 2]; val y10 = pts[10 * 2 + 1]
            val x152 = pts[152 * 2]; val y152 = pts[152 * 2 + 1]
            val cx = 0.25f * (x234 + x454 + x10 + x152)
            val cy = 0.25f * (y234 + y454 + y10 + y152)
            val rx = 0.5f * kotlin.math.hypot(x454 - x234, y454 - y234) * 1.12f
            if (cx.isFinite() && cy.isFinite() && rx.isFinite() && rx > 0.01f) {
                faceAnchorCx = cx
                faceAnchorCy = cy
                faceAnchorRx = rx
                hasFaceAnchor = true
            }
            val bounds = FaceOcclusionDetector.boundsFromLandmarks(pts, res.pointsPerFace)
            latestFaceBounds = bounds
            faceBoundsActive = true
            val bs = res.blendshapes ?: FaceExpressionTrigger.BlendshapeSample()
            latestExpressionReaction = expressionTrigger.update(res.blendshapes)
            NativeBeautyBridge.nativeSubmitFaceBlendshapes(
                h, bs.smile, bs.jawOpen, bs.browUp, bs.blink, bs.cheekPuff, bs.tongueOut,
            )
            try { onFaceBounds(bounds) } catch (_: Exception) {}
            if (res.faceCount == 1) {
                NativeBeautyBridge.nativeSubmitFaceLandmarks(
                    handle = h,
                    sampleTsMs = res.sampleTsMs,
                    mpXy = pts,
                    pointCount = res.pointsPerFace,
                    width = res.width,
                    height = res.height,
                    receivedMs = res.receivedMs,
                )
            } else {
                NativeBeautyBridge.nativeSubmitMultiFaceLandmarks(
                    handle = h,
                    sampleTsMs = res.sampleTsMs,
                    flatMpXy = pts,
                    faceCount = res.faceCount,
                    pointsPerFace = res.pointsPerFace,
                    width = res.width,
                    height = res.height,
                    receivedMs = res.receivedMs,
                )
            }
        } else {
            hasFaceAnchor = false
            latestFaceBounds = null
            faceBoundsActive = false
            latestExpressionReaction = expressionTrigger.update(null)
            NativeBeautyBridge.nativeSubmitFaceBlendshapes(h, 0f, 0f, 0f, 0f, 0f, 0f)
            try { onFaceBounds(null) } catch (_: Exception) {}
            NativeBeautyBridge.nativeSubmitFaceMiss(h, res.sampleTsMs)
        }
    }

    private fun consumeBodyResult(h: Long, cfg: VideoEffectsConfig, wantBody: Boolean, handModelActive: Boolean) {
        // v3.9.12 (#21): Clear active pose hand shield immediately when body tracking is disabled,
        // even if bodyWorker has no new result pending (matches consumeHandResult).
        if (!wantBody) {
            bodyWorker?.pollResult()
            if (lastPoseHandShieldActive && !handModelActive) {
                lastPoseHandShieldActive = false
                NativeBeautyBridge.nativeSetHandShield(h, -10f, -10f, -10f, -10f)
            }
            return
        }
        val worker = bodyWorker ?: return
        val res = worker.pollResult() ?: return
        val pose = res.poseXyv
        if (pose != null && res.pointCount >= 33) {
            NativeBeautyBridge.nativeSubmitBodyPose(
                handle = h,
                sampleTsMs = res.sampleTsMs,
                poseXyv = pose,
                pointCount = res.pointCount,
                width = res.width,
                height = res.height,
            )
            // v3.9.4 (E3/cpuperf-9): 瘦腰护手直接从 Pose 33 点 (15,19,17)/(16,20,18) 提取双掌心，无需额外拉起 CPU 手部模型。
            if (!handModelActive && cfg.waistSlim > 0.05f) {
                val palms = derivePoseHandShieldPalms(pose, res.pointCount)
                val active = palms[0] >= 0f || palms[2] >= 0f
                if (active || lastPoseHandShieldActive) {
                    lastPoseHandShieldActive = active
                    NativeBeautyBridge.nativeSetHandShield(h, palms[0], palms[1], palms[2], palms[3])
                }
            } else if (lastPoseHandShieldActive && !handModelActive) {
                lastPoseHandShieldActive = false
                NativeBeautyBridge.nativeSetHandShield(h, -10f, -10f, -10f, -10f)
            }
        } else {
            // v3.9.4 (C3/shape-4): 人体离场时显式上报 body miss，让 C++ 平滑器及时渐出归零而非停在原位。
            NativeBeautyBridge.nativeSubmitBodyMiss(h, res.sampleTsMs)
            if (lastPoseHandShieldActive && !handModelActive) {
                lastPoseHandShieldActive = false
                NativeBeautyBridge.nativeSetHandShield(h, -10f, -10f, -10f, -10f)
            }
        }
    }

    private fun consumeHandResult(
        h: Long,
        cfg: VideoEffectsConfig,
        wantHands: Boolean,
        width: Int,
        height: Int,
        nowMs: Long,
    ) {
        if (!wantHands) {
            // v3.9.13 (#68): Always drain stale handWorker results and reset handClassifier on disable
            // so re-enabling gestureEffects within 5s cannot fire an old buffered gesture.
            handWorker?.pollResult()
            handClassifier.reset()
            if (lastHandShieldActive) {
                lastHandShieldActive = false
                NativeBeautyBridge.nativeSetHandShield(h, -10f, -10f, -10f, -10f)
            }
            return
        }
        val res = handWorker?.pollResult() ?: return
        val aspect = width.toFloat() / height.coerceAtLeast(1).toFloat()
        val dec = handClassifier.update(res.handsXy, nowMs, aspect)
        val activeNow = dec.hand0X >= 0f || dec.hand1X >= 0f
        if (activeNow || lastHandShieldActive) {
            lastHandShieldActive = activeNow
            NativeBeautyBridge.nativeSetHandShield(h, dec.hand0X, dec.hand0Y, dec.hand1X, dec.hand1Y)
        }
        if (cfg.gestureEffects && dec.triggeredGesture != LiveBeautyGesture.NONE) {
            NativeBeautyBridge.nativeTriggerGesture(
                h,
                dec.triggeredGesture.id,
                dec.anchorX,
                dec.anchorY,
                nowMs,
            )
        }
    }

    private fun consumePersonMask(wantSeg: Boolean, frameTsMs: Long, nowMs: Long): Int {
        val seg = personSegmenter
        seg?.state?.enable(wantSeg)
        if (!wantSeg || seg == null) {
            lastMaskValidAtMs = Long.MIN_VALUE
            return 0
        }
        val snap = seg.state.snapshotAt(frameTsMs, nowMs)
        val mask = snap.mask
        if (mask != null && snap.sampleTimestamp != lastMaskStamp) {
            uploadPersonMask(mask)
            lastMaskStamp = snap.sampleTimestamp
            lastMaskValidAtMs = nowMs
        } else if (mask != null) {
            lastMaskValidAtMs = nowMs
        }
        if (mask != null && maskTex != 0) return maskTex
        // 偶发单帧推理超时或后台慢帧间隙：在宽限期内继续保持已上传的 maskTex，杜绝虚拟背景闪回原画暴露真实房间。
        if (maskTex != 0 && lastMaskValidAtMs != Long.MIN_VALUE && nowMs - lastMaskValidAtMs in 0..MASK_HOLD_GRACE_MS) {
            return maskTex
        }
        return 0
    }

    private fun consumeHairMask(
        wantHair: Boolean,
        frameTsMs: Long,
        nowMs: Long,
        cfg: VideoEffectsConfig,
        loadLevel: Int,
    ): Pair<Int, Long> {
        val hair = hairSegmenter
        hair?.state?.enable(wantHair)
        if (!wantHair) {
            // v3.9.7 (cpuperf-k2/segmentation-k2): On L3 entry with active hairDye/hairShine, keep the last
            // uploaded legacy hair texture bound for up to 450ms (no inference) so C++ loadFadeSmooth fades smoothly.
            if (hairTex.texture != 0 && lastHairStamp != Long.MIN_VALUE &&
                shouldHoldLegacyHairMaskOnL3(cfg, loadLevel, lastHairValidAtMs, nowMs)
            ) {
                return hairTex.texture to lastHairStamp
            }
            lastHairValidAtMs = Long.MIN_VALUE
            return 0 to Long.MIN_VALUE
        }
        if (hair == null) {
            lastHairValidAtMs = Long.MIN_VALUE
            return 0 to Long.MIN_VALUE
        }
        if (!HairMaskTuning.healthy(hair.inferenceP50Ms())) {
            hairHealthy = false
            hair.state.enable(false)
            lastHairValidAtMs = Long.MIN_VALUE
            return 0 to Long.MIN_VALUE
        }
        val snap = hair.state.snapshotAt(frameTsMs, nowMs)
        val mask = snap.mask
        if (mask != null && snap.sampleTimestamp != lastHairStamp) {
            try {
                hairTex.upload(mask)
                lastHairStamp = snap.sampleTimestamp
                lastHairValidAtMs = nowMs
            } catch (_: Exception) {
                hairHealthy = false
                lastHairValidAtMs = Long.MIN_VALUE
                return 0 to Long.MIN_VALUE
            }
        } else if (mask != null && hairTex.texture != 0) {
            lastHairValidAtMs = nowMs
        }
        return if (mask != null && hairTex.texture != 0) (hairTex.texture to lastHairStamp) else (0 to Long.MIN_VALUE)
    }

    private fun driveSampling(
        h: Long,
        inputTexture: Int,
        width: Int,
        height: Int,
        frameTsMs: Long,
        nowMs: Long,
        wantFace: Boolean,
        wantBody: Boolean,
        wantSeg: Boolean,
        wantHair: Boolean,
        wantMulticlass: Boolean,
        wantHands: Boolean,
        wantBlendshapes: Boolean,
        keepFace: Boolean = wantFace,
        keepBody: Boolean = wantBody,
        keepSeg: Boolean = wantSeg,
        keepHair: Boolean = wantHair,
        keepMulticlass: Boolean = wantMulticlass,
        keepHands: Boolean = wantHands,
    ) {
        if (detached) return
        val ctx = appContext ?: return
        if (wantFace && faceWorker == null) {
            val createdFace = RawFaceWorker(ctx, maxFaces, wantBlendshapes) {
                faceHealthy = false
                if (faceFailureSent.compareAndSet(false, true)) onFaceFailure()
            }
            faceWorker = createdFace
            if (detached) { createdFace.close(); faceWorker = null; return }
            prevFaceGpu = createdFace.gpu
            faceCompletedMs = Long.MIN_VALUE
            hasFaceAnchor = false
            resumeFaceValidAfterMs = frameTsMs
        }
        faceWorker?.setOutputBlendshapes(wantBlendshapes)
        if (wantBody && bodyWorker == null) {
            val created = RawBodyWorker(ctx) { bodyHealthy = false }
            bodyWorker = created
            if (detached) { created.close(); bodyWorker = null; return }
        }
        if (wantSeg && personSegmenter == null) {
            val created = PersonSegmenter(ctx) { segHealthy = false }
            personSegmenter = created
            if (detached) { created.close(); personSegmenter = null; return }
            created.state.enable(true)
        }
        if (wantHair && hairSegmenter == null) {
            val created = HairSegmenter(ctx) { hairHealthy = false }
            hairSegmenter = created
            if (detached) { created.close(); hairSegmenter = null; return }
            created.state.enable(true)
        }
        if (wantMulticlass && multiclassWorker == null) {
            val created = MulticlassParserWorker(ctx) { multiclassHealthy = false }
            multiclassWorker = created
            if (detached) { created.close(); multiclassWorker = null; return }
        }
        if (wantHands && handWorker == null) {
            val created = HandGestureTracker(ctx) { handHealthy = false }
            handWorker = created
            if (detached) { created.close(); handWorker = null; return }
        }
        // v3.9.4 (E1/cpuperf-v2): 按「配置需求 keep*」而非「临时过载暂停 want*」回收重型模型，杜绝降级期间反复创建/销毁。
        reclaimIdleWorkers(nowMs, keepFace, keepBody, keepSeg, keepHair, keepMulticlass, keepHands)

        val faceInterval = resolveFaceSampleIntervalMs(
            gpu = faceWorker?.gpu == true,
            deferred = faceSampler.deferred,
            loadLevel = cachedStats.loadLevel,
        )
        val faceDue = wantFace && faceWorker != null &&
            (lastFaceSampleMs == Long.MIN_VALUE || frameTsMs - lastFaceSampleMs >= faceInterval)
        val bodyDue = wantBody && bodyWorker != null &&
            (lastBodySampleMs == Long.MIN_VALUE || frameTsMs - lastBodySampleMs >= BODY_INTERVAL_MS)
        val mattingActiveForMc = wantSeg && (personSegmenter?.isUsingMatting ?: true)
        val mcInterval = multiclassWorker?.adaptiveIntervalMs(
            hairActive = isMulticlassHairCadenceActive(currentConfig, mattingActiveForMc),
            loadLevel = cachedStats.loadLevel,
        ) ?: MULTICLASS_INTERVAL_MS
        val multiclassDue = wantMulticlass && multiclassWorker != null &&
            (lastMulticlassSampleMs == Long.MIN_VALUE || frameTsMs - lastMulticlassSampleMs >= mcInterval)
        val handDue = wantHands && handWorker != null &&
            (lastHandSampleMs == Long.MIN_VALUE || frameTsMs - lastHandSampleMs >= HAND_INTERVAL_MS)
        val hairInterval = HairMaskTuning.interval(hairSegmenter?.inferenceP50Ms() ?: Float.NaN, wantSeg)
        val doLight = lightHealthy &&
            (lastLightSampleMs == Long.MIN_VALUE || nowMs - lastLightSampleMs >= LowLightDetector.INTERVAL_MS)

        val segInterval = resolveSegIntervalMs(cachedStats)
        if (faceSampler.deferred) {
            // DEFERRED 模式（ES 3.0 双 PBO）：画小图与发起 DMA 时不检查 worker 是否在途，
            // 下一帧 collectDeferred 才检 canAccept()，使 GPU 推理与 PBO 传输完全流水并行保持满 30Hz。
            val segEpoch = if (wantSeg) personSegmenter?.state?.due(frameTsMs, width, height, segInterval) else null
            val hairEpoch = if (wantHair) hairSegmenter?.state?.due(frameTsMs, width, height, hairInterval) else null
            if (!faceDue && !bodyDue && segEpoch == null && hairEpoch == null && !multiclassDue && !handDue && !doLight) return

            val crop = selectFaceCrop(h, width, height, nowMs, faceDue)
            val captured = try {
                faceSampler.capture(
                    source = inputTexture,
                    width = width,
                    height = height,
                    restoreFbo = 0,
                    sync = false,
                    faceCrop = crop,
                )
                true
            } catch (_: Exception) {
                false
            }
            if (!captured) {
                clearStaged()
                return
            }
            stagedAt = frameTsMs
            stagedWidth = width
            stagedHeight = height
            stagedFace = faceDue
            stagedBody = bodyDue
            stagedSegEpoch = segEpoch
            stagedSegInterval = segInterval
            stagedHairEpoch = hairEpoch
            stagedHairInterval = hairInterval
            stagedMulticlass = multiclassDue
            stagedHands = handDue
            stagedLight = doLight
            return
        }

        val doFace = faceDue && faceWorker?.canAccept() == true
        val doBody = bodyDue && bodyWorker?.canAccept() == true
        val doMulticlass = multiclassDue && multiclassWorker?.canAccept() == true
        val doHands = handDue && handWorker?.canAccept() == true

        val segTicket = if (wantSeg) {
            personSegmenter?.state?.begin(frameTsMs, width, height, segInterval)
        } else null
        val hairTicket = if (wantHair) {
            hairSegmenter?.state?.begin(frameTsMs, width, height, hairInterval)
        } else null

        if (!doFace && !doBody && segTicket == null && hairTicket == null && !doMulticlass && !doHands && !doLight) return

        val crop = selectFaceCrop(h, width, height, nowMs, doFace)

        val captured = try {
            // SYNC 模式：同步读回主小图并在需要时同步裁剪 256×256 远景 ROI。
            faceSampler.capture(
                source = inputTexture,
                width = width,
                height = height,
                restoreFbo = 0,
                sync = false,
                faceCrop = crop,
            )
            true
        } catch (_: Exception) {
            false
        }

        if (!captured) {
            segTicket?.let { personSegmenter?.state?.complete(it, null, nowMs) }
            hairTicket?.let { hairSegmenter?.state?.complete(it, null, nowMs) }
            return
        }

        dispatchSampled(frameTsMs, width, height, nowMs, doFace, doBody, segTicket, hairTicket, doMulticlass, doHands, doLight)
    }

    /**
     * v3.9.7 (tracking-k1 P1): Periodic full-frame probe every [ROI_FULL_FRAME_PROBE_MS] (1500ms) while
     * ROI crop is active refreshes global scene awareness and helps recover primary anchor promptly.
     */
    private fun selectFaceCrop(
        h: Long,
        width: Int,
        height: Int,
        nowMs: Long,
        faceActive: Boolean,
    ): FaceRoiSelector.CropRect {
        if (!faceActive || maxFaces != 1 || lastSyncedShaking) return FaceRoiSelector.CropRect.FULL
        if (shouldProbeFullFrameRoi(lastFullFrameProbeMs, nowMs)) {
            lastFullFrameProbeMs = nowMs
            return FaceRoiSelector.CropRect.FULL
        }
        roiScratch[0] = 0f; roiScratch[1] = 0f; roiScratch[2] = 1f; roiScratch[3] = 1f
        NativeBeautyBridge.nativeSelectFaceRoi(h, width, height, nowMs, roiScratch)
        val rect = roiToCropRect(roiScratch)
        if (rect.isFullFrame) {
            lastFullFrameProbeMs = nowMs
        }
        return rect
    }

    private fun collectDeferred(nowMs: Long) {
        val at = stagedAt
        val w = stagedWidth
        val h = stagedHeight
        val wantFace = stagedFace
        val wantBody = stagedBody
        val segEpoch = stagedSegEpoch
        val segInterval = stagedSegInterval
        val hairEpoch = stagedHairEpoch
        val hairInterval = stagedHairInterval
        val wantMulticlass = stagedMulticlass
        val wantHands = stagedHands
        val wantLight = stagedLight
        clearStaged()
        if (at == Long.MIN_VALUE) return

        val doFace = wantFace && faceHealthy && faceWorker?.canAccept() == true
        val doBody = wantBody && bodyHealthy && bodyWorker?.canAccept() == true
        val doMulticlass = wantMulticlass && multiclassHealthy && multiclassWorker?.canAccept() == true
        val doHands = wantHands && handHealthy && handWorker?.canAccept() == true
        val segTicket = segEpoch?.let { personSegmenter?.state?.begin(at, w, h, segInterval, expectEpoch = it) }
        val hairTicket = hairEpoch?.let { hairSegmenter?.state?.begin(at, w, h, hairInterval, expectEpoch = it) }
        if (!doFace && !doBody && segTicket == null && hairTicket == null && !doMulticlass && !doHands && !wantLight) {
            faceSampler.discardPending()
            return
        }
        val ok = try { faceSampler.collect(0) } catch (_: Exception) { false }
        if (!ok) {
            segTicket?.let { personSegmenter?.state?.complete(it, null, nowMs) }
            hairTicket?.let { hairSegmenter?.state?.complete(it, null, nowMs) }
            return
        }
        dispatchSampled(at, w, h, nowMs, doFace, doBody, segTicket, hairTicket, doMulticlass, doHands, wantLight)
    }

    private fun dispatchSampled(
        sampleTsMs: Long,
        width: Int,
        height: Int,
        nowMs: Long,
        doFace: Boolean,
        doBody: Boolean,
        segTicket: MaskTrackingState.Ticket?,
        hairTicket: MaskTrackingState.Ticket?,
        doMulticlass: Boolean,
        doHands: Boolean,
        doLight: Boolean,
    ) {
        if (doLight) {
            lastLightSampleMs = nowMs
            try {
                val sample = faceSampler.staging
                if (sample != null) {
                    val measured = LowLightDetector.meanLuma(sample.pixels, sample.width, sample.height)
                    if (measured.isFinite()) {
                        lightLuma = if (lightLuma.isNaN()) measured else lightLuma + 0.35f * (measured - lightLuma)
                        light.onSample(measured)?.let { dark ->
                            try { onLowLight(dark) } catch (_: Exception) {}
                        }
                    }
                    // P1: 从采样小图估算环境光 RGB 白平衡比值（仅在人像区内剔除肤色，保留背景暖白墙）
                    val h = handle
                    if (h != 0L) {
                        val fb = latestFaceBounds
                        val rgb = if (fb != null) {
                            estimateAmbientRgb(sample.pixels, sample.width, sample.height, fb.left, fb.top, fb.width, fb.height)
                        } else {
                            estimateAmbientRgb(sample.pixels, sample.width, sample.height)
                        }
                        NativeBeautyBridge.nativeSetAmbientRgb(h, rgb[0], rgb[1], rgb[2])
                    }
                }
            } catch (_: Exception) {
                lightHealthy = false
            }
        }

        if (doFace) {
            lastFaceSampleMs = sampleTsMs
            try {
                val sample = faceSampler.lease(FaceTextureSampler.FACE)
                faceWorker?.submit(sample, sampleTsMs, width, height)
            } catch (_: Exception) {
                faceHealthy = false
                if (faceFailureSent.compareAndSet(false, true)) onFaceFailure()
            }
            // v3.5.1+: 拷贝至复用 DirectByteBuffer 后交由后台线程执行 C++17 + ARM NEON 遮挡与皮肤残差计算，避免阻塞 GL 渲染线程；
            // v3.6.2: 陀螺仪检测到镜头剧烈晃动时跳过异步残差采样，防止百毫秒前旧位置 ROI 残差造成残影。
            val bounds = latestFaceBounds
            val cfg = currentConfig
            val needAuxCpu = cfg.hasMakeup() || (
                cfg.blemishRemove > 0.05f &&
                    cfg.virtualBgPreset == VirtualBackgroundManager.PRESET_NONE &&
                    virtualBgMode == VirtualBackgroundMode.NONE
                )
            if (needAuxCpu && !lastSyncedShaking && bounds != null && cfg.enabled && !cfg.compareOriginal &&
                (lastAuxSampleMs == Long.MIN_VALUE || nowMs - lastAuxSampleMs >= AUX_INTERVAL_MS)
            ) {
                val staging = faceSampler.staging
                val h = handle
                val retouchStrength = if (cfg.blemishRemove > 0.05f) {
                    (
                        cfg.smoothing * 0.42f +
                            cfg.blemishRemove * 0.52f +
                            cfg.oilControl * 0.30f
                        ).coerceIn(0f, 0.72f)
                } else {
                    0f
                }
                if (!detached && staging != null && h != 0L) {
                    val aux = rawAuxWorker ?: RawAuxWorker().also {
                        rawAuxWorker = it
                        if (detached) { it.close(); rawAuxWorker = null; return }
                    }
                    if (aux.canAccept()) {
                        lastAuxSampleMs = nowMs
                        aux.submit(h, staging.pixels, staging.width, staging.height, retouchStrength)
                    }
                }
            }
        }

        if (doBody) {
            lastBodySampleMs = sampleTsMs
            try {
                val sample = faceSampler.lease(FaceTextureSampler.BODY)
                bodyWorker?.submit(sample, sampleTsMs, width, height)
            } catch (_: Exception) {
                bodyHealthy = false
            }
        }

        if (segTicket != null) {
            val seg = personSegmenter
            try {
                val sample = faceSampler.lease(FaceTextureSampler.SEGMENT)
                seg?.submit(sample, segTicket)
            } catch (_: Exception) {
                seg?.state?.complete(segTicket, null, nowMs)
                segHealthy = false
            }
        }

        if (hairTicket != null) {
            val hair = hairSegmenter
            try {
                val sample = faceSampler.lease(FaceTextureSampler.HAIR)
                val anchor = if (hasFaceAnchor) {
                    hairAnchorScratch[0] = faceAnchorCx * sample.width
                    hairAnchorScratch[1] = faceAnchorCy * sample.height
                    hairAnchorScratch[2] = faceAnchorRx * sample.width
                    hairAnchorScratch
                } else null
                hair?.submit(sample, hairTicket, anchor)
            } catch (_: Exception) {
                hair?.state?.complete(hairTicket, null, nowMs)
                hairHealthy = false
            }
        }

        if (doMulticlass) {
            lastMulticlassSampleMs = sampleTsMs
            try {
                val h = handle
                if (h != 0L) {
                    val sample = faceSampler.lease(FaceTextureSampler.MULTICLASS)
                    multiclassWorker?.submit(h, sample, sampleTsMs)
                }
            } catch (_: Exception) {
                multiclassHealthy = false
            }
        }

        if (doHands) {
            lastHandSampleMs = sampleTsMs
            try {
                val sample = faceSampler.lease(FaceTextureSampler.HAND)
                handWorker?.submit(sample, sampleTsMs)
            } catch (_: Exception) {
                handHealthy = false
            }
        }
    }

    private fun clearStaged() {
        stagedAt = Long.MIN_VALUE
        stagedWidth = 0
        stagedHeight = 0
        stagedFace = false
        stagedBody = false
        stagedSegEpoch = null
        stagedHairEpoch = null
        stagedMulticlass = false
        stagedHands = false
        stagedLight = false
    }

    private fun setDeferred(value: Boolean) {
        if (faceSampler.deferred == value) return
        clearStaged()
        faceSampler.deferred = value
    }

    private fun updateLutTexture(cfg: VideoEffectsConfig, nowMs: Long): Int {
        val url = if (cfg.enabled && !cfg.compareOriginal) cfg.lutUrl else ""
        if (url.isNotEmpty() && url == lutFailed && nowMs >= lutRetryAt) {
            lutFailed = ""
            lutLoader.restart { currentConfig.let { if (it.enabled) it.lutUrl else "" } }
        }
        if (lutHealthy && url.isNotEmpty() && url != lutPass.loadedUrl && url != lutFailed) {
            lutLoader.take(url)?.let { res ->
                val bmp = res.bitmap
                if (bmp == null) {
                    lutFailed = url
                    lutRetryAt = nowMs + VideoEffectsFilter.LUT_RETRY_MS
                } else {
                    try {
                        lutPass.upload(url, bmp)
                    } catch (_: Exception) {
                        lutHealthy = false
                    } finally {
                        bmp.recycle()
                    }
                }
            }
        }
        return lutPass.select(if (lutHealthy && url.isNotEmpty() && url != lutFailed) url else "")
    }

    private fun updateMakeupAtlases() {
        val mgr = assets ?: return
        atlasDecoder.request(mgr)
        while (true) {
            val decoded = atlasDecoder.poll() ?: break
            val bmp = decoded.bitmap ?: continue
            try {
                val tex = uploadRgbaBitmap(bmp)
                when (decoded.index) {
                    0 -> { if (blushTex != 0) glDeleteTextures(1, intArrayOf(blushTex), 0); blushTex = tex }
                    1 -> { if (eyebrowTex != 0) glDeleteTextures(1, intArrayOf(eyebrowTex), 0); eyebrowTex = tex }
                    2 -> { if (eyeMakeupTex != 0) glDeleteTextures(1, intArrayOf(eyeMakeupTex), 0); eyeMakeupTex = tex }
                    3 -> { if (contourTex != 0) glDeleteTextures(1, intArrayOf(contourTex), 0); contourTex = tex }
                    4 -> { if (irisTex != 0) glDeleteTextures(1, intArrayOf(irisTex), 0); irisTex = tex }
                }
            } finally {
                bmp.recycle()
            }
        }
    }

    private fun syncNativeAssets(h: Long, activeLutTex: Int) {
        if (activeLutTex == lastBoundLut &&
            blushTex == lastBoundBlush &&
            eyebrowTex == lastBoundEyebrow &&
            eyeMakeupTex == lastBoundEye &&
            contourTex == lastBoundContour &&
            irisTex == lastBoundIris
        ) return
        lastBoundLut = activeLutTex
        lastBoundBlush = blushTex
        lastBoundEyebrow = eyebrowTex
        lastBoundEye = eyeMakeupTex
        lastBoundContour = contourTex
        lastBoundIris = irisTex
        NativeBeautyBridge.nativeSetAssets(
            handle = h,
            lutGlTex = activeLutTex,
            blushGlTex = blushTex,
            eyebrowGlTex = eyebrowTex,
            eyeMakeupGlTex = eyeMakeupTex,
            contourHighlightGlTex = contourTex,
            irisGlTex = irisTex,
        )
    }

    private fun invalidateBoundAssets() {
        lastBoundLut = -1
        lastBoundBlush = -1
        lastBoundEyebrow = -1
        lastBoundEye = -1
        lastBoundContour = -1
        lastBoundIris = -1
    }

    private fun uploadPersonMask(mask: PersonMask) {
        glActiveTexture(GL_TEXTURE0)
        val fresh = maskTex == 0 || mask.width != maskW || mask.height != maskH
        if (maskTex == 0) {
            val ids = IntArray(1)
            glGenTextures(1, ids, 0)
            maskTex = ids[0]
            glBindTexture(GL_TEXTURE_2D, maskTex)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        } else {
            glBindTexture(GL_TEXTURE_2D, maskTex)
        }
        glPixelStorei(GL_UNPACK_ALIGNMENT, 1)
        val buf = ByteBuffer.wrap(mask.pixels)
        if (fresh) {
            glTexImage2D(GL_TEXTURE_2D, 0, GL_LUMINANCE, mask.width, mask.height, 0, GL_LUMINANCE, GL_UNSIGNED_BYTE, buf)
            maskW = mask.width
            maskH = mask.height
        } else {
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, mask.width, mask.height, GL_LUMINANCE, GL_UNSIGNED_BYTE, buf)
        }
        glPixelStorei(GL_UNPACK_ALIGNMENT, 4)
        glBindTexture(GL_TEXTURE_2D, 0)
    }

    private fun deleteMaskTexture() {
        if (maskTex != 0) glDeleteTextures(1, intArrayOf(maskTex), 0)
        maskTex = 0; maskW = 0; maskH = 0; lastMaskStamp = Long.MIN_VALUE; lastMaskValidAtMs = Long.MIN_VALUE
    }

    private fun deleteMakeupAtlases() {
        val ids = intArrayOf(blushTex, eyebrowTex, eyeMakeupTex, contourTex, irisTex).filter { it != 0 }.toIntArray()
        if (ids.isNotEmpty()) glDeleteTextures(ids.size, ids, 0)
        blushTex = 0; eyebrowTex = 0; eyeMakeupTex = 0; contourTex = 0; irisTex = 0
    }

    private fun uploadRgbaBitmap(bitmap: Bitmap): Int {
        val ids = IntArray(1)
        glGenTextures(1, ids, 0)
        val tex = ids[0]
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GL_TEXTURE_2D, tex)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GL_TEXTURE_2D, 0, bitmap, 0)
        // v3.9.4 (E4/makeup-5): 生成 Mipmap 消除远景/半身美妆贴图微粒闪烁与锯齿（仅对 2 的幂尺寸安全开启，兼容 ES2）。
        val isPot = (bitmap.width > 0 && (bitmap.width and (bitmap.width - 1)) == 0) &&
            (bitmap.height > 0 && (bitmap.height and (bitmap.height - 1)) == 0)
        if (isPot) {
            glGenerateMipmap(GL_TEXTURE_2D)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR_MIPMAP_LINEAR)
        } else {
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
        }
        glBindTexture(GL_TEXTURE_2D, 0)
        return tex
    }

    /** 后台单线程 MediaPipe 原始 478 点人脸推理：支持 1..2 张人脸并产出全画幅顶向下扁平 `mpXy` 交由 C++17 核心。 */
    private class RawFaceWorker(
        context: Context,
        initialMaxFaces: Int,
        initialBlendshapes: Boolean,
        private val onFailure: () -> Unit,
    ) {
        class Result(
            val epoch: Long,
            val sampleTsMs: Long,
            val receivedMs: Long,
            val width: Int,
            val height: Int,
            val mpXy: FloatArray?,
            val faceCount: Int,
            val pointsPerFace: Int,
            val blendshapes: FaceExpressionTrigger.BlendshapeSample? = null,
        )

        private val appContext = context.applicationContext
        private val closed = AtomicBoolean(false)
        private val inFlight = AtomicBoolean(false)
        private val epoch = AtomicLong(0L)
        private val latest = AtomicReference<Result?>(null)
        private val worker = Executors.newSingleThreadExecutor { r ->
            Thread({
                // v3.9.4 (E4/cpuperf-11): 不抢占 SurfaceFlinger / UI / 音频编码线程的 DISPLAY 优先级。
                try { Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT) } catch (_: Throwable) {}
                r.run()
            }, "livebeauty-cpp-face").apply { isDaemon = true }
        }
        private var detector: FaceLandmarker? = null
        private var detectorNumFaces = resolveFaceDetectorNumFaces(initialMaxFaces)
        private var detectorBlendshapes = initialBlendshapes
        @Volatile private var desiredNumFaces = initialMaxFaces.coerceIn(1, 2)
        @Volatile private var desiredBlendshapes = initialBlendshapes
        private val anchorTracker = PrimaryFaceAnchorTracker()
        private var anchorEpoch: Long = -1L
        private val policy = sharedGpuPolicy(appContext)
        @Volatile var gpu = policy.allowGpu()
            private set
        private var gpuConfirmed = false

        fun setMaxFaces(n: Int) { desiredNumFaces = n.coerceIn(1, 2) }

        fun setOutputBlendshapes(enabled: Boolean) { desiredBlendshapes = enabled }

        fun canAccept(): Boolean = !closed.get() && !inFlight.get()

        fun reset() {
            // v3.9.12 (#24): Never mutate anchorTracker unsynchronized from main/GL thread;
            // bump epoch and let worker thread reset anchorTracker upon epoch change.
            epoch.incrementAndGet()
            latest.set(null)
        }

        fun pollResult(): Result? {
            val res = latest.getAndSet(null) ?: return null
            return if (res.epoch == epoch.get()) res else null
        }

        fun submit(sample: FaceTextureSampler.Sample, sampleTsMs: Long, frameWidth: Int, frameHeight: Int) {
            if (closed.get() || !inFlight.compareAndSet(false, true)) return
            val ticketEpoch = epoch.get()
            try {
                worker.execute { run(sample, ticketEpoch, sampleTsMs, frameWidth, frameHeight) }
            } catch (_: RejectedExecutionException) {
                inFlight.set(false)
            }
        }

        private fun run(
            sample: FaceTextureSampler.Sample,
            ticketEpoch: Long,
            sampleTsMs: Long,
            frameWidth: Int,
            frameHeight: Int,
        ) {
            try {
                if (closed.get()) return
                val image = ByteBufferImageBuilder(
                    sample.pixels, sample.width, sample.height, MPImage.IMAGE_FORMAT_RGBA,
                ).build()
                var outFlat: FloatArray? = null
                var outFaces = 0
                var outPts = 0
                var outBlendshapes: FaceExpressionTrigger.BlendshapeSample? = null
                try {
                    // v3.10.4 (#8): Guarantee strictly monotonic timestamps for MediaPipe RunningMode.VIDEO across resetTracking/dual-res frames.
                    val det = task()
                    val videoTsMs = if (lastVideoTimestampMs == Long.MIN_VALUE || sampleTsMs > lastVideoTimestampMs) {
                        sampleTsMs
                    } else {
                        lastVideoTimestampMs + 1L
                    }
                    lastVideoTimestampMs = videoTsMs
                    val result = try {
                        det.detectForVideo(image, videoTsMs)
                    } catch (e: Throwable) {
                        if (!gpu) throw e
                        disableGpu()
                        try { detector?.close() } catch (_: Throwable) {}
                        detector = null
                        lastVideoTimestampMs = Long.MIN_VALUE
                        return
                    }
                    // v3.9.14 (#23): Confirm GPU delegate success immediately after detectForVideo succeeds
                    // (BEFORE epoch/closed early-exit) so an epoch bump on frame 1 never causes false GPU lockout.
                    if (gpu && !gpuConfirmed) {
                        gpuConfirmed = true
                        policy.onGpuSuccess()
                    }
                    val faces = result.faceLandmarks()
                    // v3.9.12 (#24): Discard stale pre-reset detection before touching anchorTracker,
                    // and reset anchorTracker strictly on this worker thread when epoch advances.
                    if (closed.get() || ticketEpoch != epoch.get()) return
                    if (anchorEpoch != ticketEpoch) {
                        anchorTracker.reset()
                        anchorEpoch = ticketEpoch
                    }
                    val crop = sample.crop
                    val wantedFaces = desiredNumFaces
                    var primaryIdx = 0
                    var skipPrimaryDueToAnchorGrace = false
                    if (faces.isNotEmpty() && wantedFaces == 1) {
                        val n = faces.size
                        val cxs = FloatArray(n)
                        val cys = FloatArray(n)
                        val fws = FloatArray(n)
                        val aspectInv = if (frameWidth > 0 && frameHeight > 0) frameHeight.toFloat() / frameWidth.toFloat() else 1f
                        for (fi in 0 until n) {
                            val f = faces[fi]
                            if (f.size >= 468) {
                                val x234 = if (crop.isFullFrame) f[234].x() else crop.unprojectX(f[234].x())
                                val y234 = if (crop.isFullFrame) f[234].y() else crop.unprojectY(f[234].y())
                                val x454 = if (crop.isFullFrame) f[454].x() else crop.unprojectX(f[454].x())
                                val y454 = if (crop.isFullFrame) f[454].y() else crop.unprojectY(f[454].y())
                                val x10 = if (crop.isFullFrame) f[10].x() else crop.unprojectX(f[10].x())
                                val y10 = if (crop.isFullFrame) f[10].y() else crop.unprojectY(f[10].y())
                                val x152 = if (crop.isFullFrame) f[152].x() else crop.unprojectX(f[152].x())
                                val y152 = if (crop.isFullFrame) f[152].y() else crop.unprojectY(f[152].y())
                                cxs[fi] = 0.25f * (x234 + x454 + x10 + x152)
                                cys[fi] = 0.25f * (y234 + y454 + y10 + y152)
                                fws[fi] = kotlin.math.hypot(x454 - x234, (y454 - y234) * aspectInv)
                            }
                        }
                        // v3.9.7 (tracking-k1 P1): Delegate to pure testable PrimaryFaceAnchorTracker —
                        // unconditionally enforces time-relaxed distance gate (0.60 + 3*dtMiss)*anchorFw during
                        // ANCHOR_GRACE_MS even when ROI crop hides distant background faces.
                        val picked = anchorTracker.select(
                            centersX = cxs,
                            centersY = cys,
                            widths = fws,
                            count = n,
                            aspectInv = aspectInv,
                            sampleTsMs = sampleTsMs,
                        )
                        if (picked < 0) {
                            skipPrimaryDueToAnchorGrace = true
                        } else {
                            primaryIdx = picked
                        }
                    } else if (faces.isEmpty()) {
                        anchorTracker.onMiss(sampleTsMs)
                    }
                    val bsOpt = result.faceBlendshapes()
                    if (!skipPrimaryDueToAnchorGrace && bsOpt.isPresent && bsOpt.get().isNotEmpty()) {
                        val bsIdx = primaryIdx.coerceIn(0, bsOpt.get().size - 1)
                        val cats = bsOpt.get()[bsIdx]
                        val map = HashMap<String, Float>(8)
                        for (c in cats) {
                            val name = c.categoryName()
                            if (name == "mouthSmileLeft" || name == "mouthSmileRight" ||
                                name == "jawOpen" || name == "browInnerUp" ||
                                name == "browOuterUpLeft" || name == "browOuterUpRight" ||
                                name == "eyeBlinkLeft" || name == "eyeBlinkRight" ||
                                name == "cheekPuff" || name == "tongueOut"
                            ) {
                                map[name] = c.score()
                            }
                        }
                        outBlendshapes = FaceExpressionTrigger.fromScoreMap(map)
                    }
                    val takeFaces = if (skipPrimaryDueToAnchorGrace) 0 else minOf(faces.size, wantedFaces)
                    if (takeFaces > 0) {
                        val firstFace = if (wantedFaces == 1) faces[primaryIdx] else faces[0]
                        val ptsPer = firstFace.size
                        if (ptsPer >= 468) {
                            val flat = FloatArray(takeFaces * ptsPer * 2)
                            var validFaces = 0
                            for (fi in 0 until takeFaces) {
                                val face = if (wantedFaces == 1) faces[primaryIdx] else faces[fi]
                                if (face.size < ptsPer) continue
                                val base = validFaces * ptsPer * 2
                                if (crop.isFullFrame) {
                                    for (i in 0 until ptsPer) {
                                        val lm = face[i]
                                        flat[base + i * 2] = lm.x()
                                        flat[base + i * 2 + 1] = lm.y()
                                    }
                                } else {
                                    for (i in 0 until ptsPer) {
                                        val lm = face[i]
                                        flat[base + i * 2] = crop.unprojectX(lm.x())
                                        flat[base + i * 2 + 1] = crop.unprojectY(lm.y())
                                    }
                                }
                                validFaces++
                            }
                            if (validFaces > 0) {
                                outFlat = flat
                                outFaces = validFaces
                                outPts = ptsPer
                            }
                        }
                    }
                } finally {
                    image.close()
                }
                if (!closed.get() && ticketEpoch == epoch.get()) {
                    latest.set(
                        Result(
                            epoch = ticketEpoch,
                            sampleTsMs = sampleTsMs,
                            receivedMs = SystemClock.uptimeMillis(),
                            width = frameWidth,
                            height = frameHeight,
                            mpXy = outFlat,
                            faceCount = outFaces,
                            pointsPerFace = outPts,
                            blendshapes = outBlendshapes,
                        ),
                    )
                }
            } catch (_: Throwable) {
                if (!closed.get()) onFailure()
            } finally {
                inFlight.set(false)
            }
        }

        private fun task(): FaceLandmarker {
            val wantedDetFaces = resolveFaceDetectorNumFaces(desiredNumFaces)
            val wantedBs = desiredBlendshapes
            if (detector != null && (detectorNumFaces != wantedDetFaces || detectorBlendshapes != wantedBs)) {
                try { detector?.close() } catch (_: Throwable) {}
                detector = null
                lastVideoTimestampMs = Long.MIN_VALUE
            }
            detector?.let { return it }
            detectorNumFaces = wantedDetFaces
            detectorBlendshapes = wantedBs
            if (gpu && policy.allowGpu()) {
                gpuConfirmed = false
                policy.beforeGpuAttempt()
                try { return create(Delegate.GPU, wantedDetFaces, wantedBs).also { detector = it } } catch (_: Throwable) { disableGpu() }
            }
            gpu = false
            return create(Delegate.CPU, wantedDetFaces, wantedBs).also { detector = it }
        }

        private fun disableGpu() {
            gpu = false
            policy.onGpuJavaFailure()
        }

        // MediaPipe 在 RunningMode.VIDEO + numFaces == 1 时会强制注入不可关闭的 LandmarksSmoothingCalculator
        // (OneEuro: min_cutoff=0.05Hz, beta=80, derivate_cutoff=1.0Hz)，与 C++ FaceMeshFilter 双重滤波并在晃动换向时叠加
        // 150-250ms 五官滞后；固定 numFaces >= 2 关闭该内置滤波，同时保留首脸平滑追踪 ROI 与晃动同帧 BlazeFace 重捕获。
        private fun create(delegate: Delegate, numFaces: Int, blendshapes: Boolean): FaceLandmarker = FaceLandmarker.createFromOptions(
            appContext,
            FaceLandmarker.FaceLandmarkerOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath("face_landmarker.task").setDelegate(delegate).build())
                .setRunningMode(RunningMode.VIDEO)
                .setNumFaces(numFaces)
                .setOutputFaceBlendshapes(blendshapes)
                .setMinFaceDetectionConfidence(0.5f)
                .setMinFacePresenceConfidence(0.5f)
                .setMinTrackingConfidence(0.35f)
                .build(),
        )

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            epoch.incrementAndGet()
            latest.set(null)
            try { worker.execute { detector?.close(); detector = null; lastVideoTimestampMs = Long.MIN_VALUE } } catch (_: Exception) {}
            worker.shutdown()
        }

        private var lastVideoTimestampMs = Long.MIN_VALUE
    }

    /** 后台单线程 MediaPipe 原始 33 点姿态推理：直接产出 `(x, y, visibility)` 扁平数组交由 C++17 核心。 */
    private class RawBodyWorker(context: Context, private val onFailure: () -> Unit) {
        class Result(
            val epoch: Long,
            val sampleTsMs: Long,
            val width: Int,
            val height: Int,
            val poseXyv: FloatArray?,
            val pointCount: Int,
        )

        private val appContext = context.applicationContext
        private val closed = AtomicBoolean(false)
        private val inFlight = AtomicBoolean(false)
        private val epoch = AtomicLong(0L)
        private val latest = AtomicReference<Result?>(null)
        private val worker = Executors.newSingleThreadExecutor { r ->
            Thread(r, "livebeauty-cpp-body").apply { isDaemon = true }
        }
        private var detector: PoseLandmarker? = null
        private var lastVideoTimestampMs = Long.MIN_VALUE

        fun canAccept(): Boolean = !closed.get() && !inFlight.get()

        fun reset() {
            epoch.incrementAndGet()
            latest.set(null)
        }

        fun pollResult(): Result? {
            val res = latest.getAndSet(null) ?: return null
            return if (res.epoch == epoch.get()) res else null
        }

        fun submit(sample: FaceTextureSampler.Sample, sampleTsMs: Long, frameWidth: Int, frameHeight: Int) {
            if (closed.get() || !inFlight.compareAndSet(false, true)) return
            val ticketEpoch = epoch.get()
            try {
                worker.execute { run(sample, ticketEpoch, sampleTsMs, frameWidth, frameHeight) }
            } catch (_: RejectedExecutionException) {
                inFlight.set(false)
            }
        }

        private fun run(
            sample: FaceTextureSampler.Sample,
            ticketEpoch: Long,
            sampleTsMs: Long,
            frameWidth: Int,
            frameHeight: Int,
        ) {
            try {
                if (closed.get()) return
                val task = detector ?: PoseLandmarker.createFromOptions(
                    appContext,
                    PoseLandmarker.PoseLandmarkerOptions.builder()
                        .setBaseOptions(BaseOptions.builder().setModelAssetPath(BodyPoseTracker.MODEL).build())
                        .setRunningMode(RunningMode.VIDEO)
                        .setNumPoses(1)
                        .setMinPoseDetectionConfidence(0.35f)
                        .setMinPosePresenceConfidence(0.35f)
                        .setMinTrackingConfidence(0.35f)
                        .build(),
                ).also { detector = it }
                val image = ByteBufferImageBuilder(
                    sample.pixels, sample.width, sample.height, MPImage.IMAGE_FORMAT_RGBA,
                ).build()
                val videoTsMs = if (lastVideoTimestampMs == Long.MIN_VALUE || sampleTsMs > lastVideoTimestampMs) {
                    sampleTsMs
                } else {
                    lastVideoTimestampMs + 1L
                }
                lastVideoTimestampMs = videoTsMs
                val raw = try {
                    task.detectForVideo(image, videoTsMs).landmarks().firstOrNull()?.let { pose ->
                        val n = minOf(pose.size, 33)
                        val out = FloatArray(n * 3)
                        for (i in 0 until n) {
                            val lm = pose[i]
                            out[i * 3] = lm.x()
                            out[i * 3 + 1] = lm.y()
                            out[i * 3 + 2] = lm.visibility().orElse(0f)
                        }
                        out to n
                    }
                } finally {
                    image.close()
                }
                if (!closed.get() && ticketEpoch == epoch.get()) {
                    latest.set(
                        Result(
                            epoch = ticketEpoch,
                            sampleTsMs = sampleTsMs,
                            width = frameWidth,
                            height = frameHeight,
                            poseXyv = raw?.first,
                            pointCount = raw?.second ?: 0,
                        ),
                    )
                }
            } catch (_: Throwable) {
                if (!closed.get()) onFailure()
            } finally {
                inFlight.set(false)
            }
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            epoch.incrementAndGet()
            latest.set(null)
            try { worker.execute { detector?.close(); detector = null; lastVideoTimestampMs = Long.MIN_VALUE } } catch (_: Exception) {}
            worker.shutdown()
        }
    }

    /** 5 张通道打包美妆贴图后台解码（顺序严格匹配 `nativeSetAssets` 参数：腮红、眉、眼妆、修容高光兼唇、美瞳）。 */
    private class AtlasDecoder {
        class Decoded(val index: Int, val bitmap: Bitmap?)

        private val ready = ConcurrentLinkedQueue<Pair<Int, Decoded>>()
        @Volatile private var generation = 0
        private var requested = false

        fun request(mgr: AssetManager) {
            if (requested) return
            requested = true
            val gen = generation
            DECODER.execute {
                for (index in ATLAS_PATHS.indices) {
                    if (gen != generation) return@execute
                    val bmp = try {
                        val opts = BitmapFactory.Options().apply {
                            inPremultiplied = false
                            inScaled = false
                            inPreferredConfig = Bitmap.Config.ARGB_8888
                        }
                        mgr.open(ATLAS_PATHS[index]).use { BitmapFactory.decodeStream(it, null, opts) }
                    } catch (_: Throwable) {
                        null
                    }
                    if (!publish(gen, Decoded(index, bmp))) {
                        return@execute
                    }
                }
            }
        }

        private val publishLock = Any()

        private fun publish(gen: Int, decoded: Decoded): Boolean = synchronized(publishLock) {
            if (gen != generation) {
                decoded.bitmap?.recycle()
                return false
            }
            ready.add(gen to decoded)
            true
        }

        fun poll(): Decoded? = synchronized(publishLock) {
            var result: Decoded? = null
            while (true) {
                val (gen, decoded) = ready.poll() ?: break
                if (gen == generation) {
                    result = decoded
                    break
                }
                decoded.bitmap?.recycle()
            }
            result
        }

        fun cancel() = synchronized(publishLock) {
            generation++
            requested = false
            while (true) {
                val (_, decoded) = ready.poll() ?: break
                decoded.bitmap?.recycle()
            }
        }
    }

    private class PrefsStore(private val prefs: SharedPreferences) : GpuDelegatePolicy.Store {
        override fun getString(key: String): String? =
            try { prefs.getString(key, null) } catch (_: ClassCastException) { null }
        override fun getInt(key: String, default: Int): Int =
            try { prefs.getInt(key, default) } catch (_: ClassCastException) { default }
        override fun put(changes: Map<String, Any?>, sync: Boolean) {
            val editor = prefs.edit()
            for ((key, value) in changes) when (value) {
                null -> editor.remove(key)
                is Int -> editor.putInt(key, value)
                is String -> editor.putString(key, value)
                else -> editor.putString(key, value.toString())
            }
            if (sync) editor.commit() else editor.apply()
        }
    }

    private class RawAuxWorker {
        private val runLock = Any()
        private val closed = AtomicBoolean(false)
        private val inFlight = AtomicBoolean(false)
        private val epoch = AtomicLong(1L)
        private val worker = Executors.newSingleThreadExecutor { r ->
            Thread(r, "livebeauty-cpp-aux").apply { isDaemon = true }
        }
        private var stagingCopy: ByteBuffer? = null

        fun canAccept(): Boolean = !closed.get() && !inFlight.get()

        fun reset() {
            epoch.incrementAndGet()
        }

        fun submit(handle: Long, src: ByteBuffer, width: Int, height: Int, retouchStrength: Float) {
            if (handle == 0L || width <= 0 || height <= 0) return
            val needed = width * height * 4
            if (src.capacity() < needed) return
            if (closed.get() || !inFlight.compareAndSet(false, true)) return
            val reqEpoch = epoch.get()
            val buf = stagingCopy?.takeIf { it.capacity() >= needed }
                ?: ByteBuffer.allocateDirect(needed).also { stagingCopy = it }
            val dup = src.duplicate()
            dup.position(0)
            dup.limit(needed)
            buf.clear()
            buf.put(dup)
            buf.flip()
            try {
                worker.execute {
                    try {
                        synchronized(runLock) {
                            // v3.9.13 (#31): Drop stale pre-reset aux frame after camera switch.
                            if (!closed.get() && epoch.get() == reqEpoch) {
                                NativeBeautyBridge.nativeSubmitAuxRgbaSample(
                                    handle, buf, width, height, retouchStrength,
                                )
                            }
                        }
                    } catch (_: Throwable) {
                    } finally {
                        inFlight.set(false)
                    }
                }
            } catch (_: RejectedExecutionException) {
                inFlight.set(false)
            }
        }

        fun close() {
            synchronized(runLock) {
                if (!closed.compareAndSet(false, true)) return
            }
            worker.shutdown()
        }
    }

    companion object {
        const val SCALAR_COUNT = 58
        const val WORKER_IDLE_RELEASE_MS = 5_000L

        internal fun shouldReleaseIdleWorker(
            wanted: Boolean,
            idleSinceMs: Long,
            nowMs: Long,
        ): Boolean = !wanted && idleSinceMs != Long.MIN_VALUE && (nowMs - idleSinceMs) >= WORKER_IDLE_RELEASE_MS

        internal fun shouldRunMulticlassParser(
            cfg: VideoEffectsConfig,
            multiclassHealthy: Boolean,
            loadLevel: Int,
        ): Boolean = multiclassHealthy &&
            (loadLevel < 2 || ((cfg.hairDye > 0f || cfg.hairShine > 0f) && loadLevel < 3)) &&
            cfg.enabled && !cfg.compareOriginal &&
            (cfg.hairDye > 0f || cfg.hairShine > 0f || cfg.hasMakeup())

        internal fun mapThermalStatusToLoadLevel(status: Int): Int = when (status) {
            PowerManager.THERMAL_STATUS_CRITICAL,
            PowerManager.THERMAL_STATUS_EMERGENCY,
            PowerManager.THERMAL_STATUS_SHUTDOWN,
            -> 3
            PowerManager.THERMAL_STATUS_SEVERE -> 2
            PowerManager.THERMAL_STATUS_MODERATE -> 1
            else -> 0
        }

        /**
         * v3.9.6/v3.9.7 (gpuperf-m2/cpuperf-m4/cpuperf-d1): 进程级引用计数热监控单例：
         * - 仅持有 `applicationContext`，严禁捕获引擎/View/Activity 引用；
         * - 引用计数 0->1 启动单线程采样器与系统监听，归零时立即注销并关闭线程，零泄漏；
         * - 短暂重建窗口（[HEADROOM_RETAIN_MS] = 30s）内保留已确认的热降级档位，消除 GL 上下文重建后 4-7s 重置空窗。
         */
        internal object SharedThermalMonitor {
            internal const val HEADROOM_RETAIN_MS = 30_000L
            private val lock = Any()
            private var refCount = 0
            private var generation = 0L
            private var appCtx: Context? = null
            private var statusListener: Any? = null
            private var scheduler: ScheduledExecutorService? = null
            private val hysteresis = ThermalHeadroomHysteresis()
            private var cachedHeadroomLevel = 0
            private var cachedHeadroomAtMs = Long.MIN_VALUE
            internal var clockMs: () -> Long = { SystemClock.uptimeMillis() }
            @Volatile private var statusLevel = 0
            @Volatile private var headroomLevel = 0

            fun currentLoadLevel(): Int = maxOf(statusLevel, headroomLevel)
            internal fun activeRefCount(): Int = synchronized(lock) { refCount }

            internal fun recordHeadroomForTest(headroom: Float, nowMs: Long): Int = synchronized(lock) {
                headroomLevel = hysteresis.update(headroom, nowMs)
                headroomLevel
            }

            internal fun resetForTest() {
                synchronized(lock) {
                    val listener = statusListener
                    statusListener = null
                    if (listener != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        try {
                            val pm = appCtx?.getSystemService(Context.POWER_SERVICE) as? PowerManager
                            pm?.removeThermalStatusListener(listener as PowerManager.OnThermalStatusChangedListener)
                        } catch (_: Throwable) {}
                    }
                    try { scheduler?.shutdownNow() } catch (_: Throwable) {}
                    scheduler = null
                    appCtx = null
                    refCount = 0
                    generation++
                    hysteresis.reset()
                    cachedHeadroomLevel = 0
                    cachedHeadroomAtMs = Long.MIN_VALUE
                    statusLevel = 0
                    headroomLevel = 0
                    clockMs = { SystemClock.uptimeMillis() }
                }
            }

            fun acquire(context: Context?) {
                synchronized(lock) {
                    refCount++
                    if (refCount > 1) return
                    val sessionGen = ++generation
                    val now = try { clockMs() } catch (_: Throwable) { 0L }
                    val app = context?.applicationContext
                    appCtx = app
                    hysteresis.reset()
                    statusLevel = 0
                    if (cachedHeadroomAtMs != Long.MIN_VALUE && (now - cachedHeadroomAtMs) in 0L..HEADROOM_RETAIN_MS) {
                        headroomLevel = cachedHeadroomLevel
                        hysteresis.seedLevel(cachedHeadroomLevel)
                    } else {
                        headroomLevel = 0
                    }
                    if (app == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
                    val pm = app.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
                    try {
                        statusLevel = mapThermalStatusToLoadLevel(pm.currentThermalStatus)
                        val listener = PowerManager.OnThermalStatusChangedListener { status ->
                            // v3.9.13 (#30): Guard statusLevel write with lock + active refCount/generation check.
                            synchronized(lock) {
                                if (refCount > 0 && generation == sessionGen) {
                                    statusLevel = mapThermalStatusToLoadLevel(status)
                                }
                            }
                        }
                        pm.addThermalStatusListener(listener)
                        statusListener = listener
                    } catch (_: Throwable) {}
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        try {
                            val exec = Executors.newSingleThreadScheduledExecutor { r ->
                                Thread({
                                    try { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) } catch (_: Throwable) {}
                                    r.run()
                                }, "livebeauty-thermal").apply { isDaemon = true }
                            }
                            scheduler = exec
                            exec.scheduleAtFixedRate({
                                try {
                                    val headroom = pm.getThermalHeadroom(10)
                                    synchronized(lock) {
                                        if (refCount > 0 && generation == sessionGen) {
                                            headroomLevel = hysteresis.update(headroom, clockMs())
                                        }
                                    }
                                } catch (_: Throwable) {}
                            }, 1_000L, 3_000L, TimeUnit.MILLISECONDS)
                        } catch (_: Throwable) {}
                    }
                }
            }

            fun release() {
                synchronized(lock) {
                    if (refCount <= 0) return
                    refCount--
                    if (refCount > 0) return
                    generation++
                    val now = try { clockMs() } catch (_: Throwable) { 0L }
                    cachedHeadroomLevel = headroomLevel
                    cachedHeadroomAtMs = now
                    val listener = statusListener
                    statusListener = null
                    if (listener != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        try {
                            val pm = appCtx?.getSystemService(Context.POWER_SERVICE) as? PowerManager
                            pm?.removeThermalStatusListener(listener as PowerManager.OnThermalStatusChangedListener)
                        } catch (_: Throwable) {}
                    }
                    try { scheduler?.shutdownNow() } catch (_: Throwable) {}
                    scheduler = null
                    appCtx = null
                    hysteresis.reset()
                    statusLevel = 0
                    headroomLevel = 0
                }
            }
        }

        /**
         * v3.9.6/v3.9.7 (cpuperf-m3/skin-m6/cpuperf-k3): 按方向追踪滞回与驻留状态机：
         * - 升级驻留 `>= 2.8s` 期间记录全部样本的最小目标档 [minUpgradeTarget]：样本持续 `>= 1.00` 时 1 个驻留窗口（~4s）
         *   直接进入 L2，若期间出现任意 `[0.85, 1.00)` 样本则只升到 L1；
         * - 降级严格每次降 1 档：L2->L1 `< 0.90` 持续 `>= 9.8s`，L1->L0 `< 0.75` 持续 `>= 9.8s`；
         * - 同方向波动不重置计时；`NaN` 或 `< 0` 保持原档，`0.0f` 视为正常凉爽读数。
         */
        internal class ThermalHeadroomHysteresis {
            private var currentLevel = 0
            private var pendingDir = 0
            private var pendingSinceMs = Long.MIN_VALUE
            private var minUpgradeTarget = 0

            fun reset() {
                currentLevel = 0
                pendingDir = 0
                pendingSinceMs = Long.MIN_VALUE
                minUpgradeTarget = 0
            }

            internal fun seedLevel(level: Int) {
                currentLevel = level.coerceIn(0, 2)
                pendingDir = 0
                pendingSinceMs = Long.MIN_VALUE
                minUpgradeTarget = currentLevel
            }

            fun update(headroom: Float, nowMs: Long): Int {
                if (!headroom.isFinite() || headroom < 0f) return currentLevel
                val wantUp = when (currentLevel) {
                    0 -> headroom >= 0.85f
                    1 -> headroom >= 1.00f
                    else -> false
                }
                val wantDown = when (currentLevel) {
                    2 -> headroom < 0.90f
                    1 -> headroom < 0.75f
                    else -> false
                }
                val dir = when {
                    wantUp -> 1
                    wantDown -> -1
                    else -> 0
                }
                if (dir == 0) {
                    pendingDir = 0
                    pendingSinceMs = Long.MIN_VALUE
                    minUpgradeTarget = currentLevel
                    return currentLevel
                }
                val sampleUpTarget = if (headroom >= 1.00f) 2 else 1
                if (dir != pendingDir || pendingSinceMs == Long.MIN_VALUE) {
                    pendingDir = dir
                    pendingSinceMs = nowMs
                    minUpgradeTarget = if (dir > 0) sampleUpTarget else currentLevel
                    return currentLevel
                }
                if (dir > 0) {
                    minUpgradeTarget = minOf(minUpgradeTarget, sampleUpTarget)
                }
                val dwellMs = if (dir > 0) 2_800L else 9_800L
                if (nowMs - pendingSinceMs >= dwellMs) {
                    currentLevel = if (dir > 0) {
                        maxOf(currentLevel + 1, minUpgradeTarget).coerceIn(0, 2)
                    } else {
                        (currentLevel - 1).coerceIn(0, 2)
                    }
                    pendingDir = 0
                    pendingSinceMs = Long.MIN_VALUE
                    minUpgradeTarget = currentLevel
                }
                return currentLevel
            }
        }

        /**
         * v3.9.7 (tracking-k1 P1): 纯可单测单脸主锚点状态机（由 [RawFaceWorker] 直接调用）：
         * 宽限期 [ANCHOR_GRACE_MS] (600ms) 内始终启用随丢脸时长放宽的距离门限 `(0.60 + 3*dtMiss)*anchorFw`，
         * 不再依赖「近 1s 见过竞争脸」，彻底杜绝中远景 ROI 裁框漏检 2 帧后被背景海报/路人永久劫持。
         */
        internal class PrimaryFaceAnchorTracker {
            private var hasAnchor = false
            private var anchorCx = 0.5f
            private var anchorCy = 0.5f
            private var anchorFw = 0.25f
            private var anchorLastMatchMs = Long.MIN_VALUE

            fun reset() {
                hasAnchor = false
                anchorCx = 0.5f
                anchorCy = 0.5f
                anchorFw = 0.25f
                anchorLastMatchMs = Long.MIN_VALUE
            }

            fun onMiss(sampleTsMs: Long) {
                if (hasAnchor && (anchorLastMatchMs == Long.MIN_VALUE || sampleTsMs - anchorLastMatchMs > ANCHOR_GRACE_MS)) {
                    hasAnchor = false
                    anchorLastMatchMs = Long.MIN_VALUE
                }
            }

            fun select(
                centersX: FloatArray,
                centersY: FloatArray,
                widths: FloatArray,
                count: Int,
                aspectInv: Float,
                sampleTsMs: Long,
            ): Int {
                if (count <= 0) {
                    onMiss(sampleTsMs)
                    return -1
                }
                val inAnchorGrace = hasAnchor && anchorLastMatchMs != Long.MIN_VALUE &&
                    (sampleTsMs - anchorLastMatchMs) <= ANCHOR_GRACE_MS
                val dtMissSec = if (anchorLastMatchMs != Long.MIN_VALUE && sampleTsMs > anchorLastMatchMs) {
                    ((sampleTsMs - anchorLastMatchMs).coerceAtMost(ANCHOR_GRACE_MS) * 0.001f)
                } else {
                    0f
                }
                val relMaxDist = ((0.60f + 3.0f * dtMissSec) * anchorFw.coerceAtLeast(0.08f))
                    .coerceAtMost(ANCHOR_MAX_JUMP_DIST)
                val picked = selectPrimaryFaceIndex(
                    centersX = centersX,
                    centersY = centersY,
                    widths = widths,
                    count = count,
                    anchorCx = anchorCx,
                    anchorCy = anchorCy,
                    hasAnchor = hasAnchor,
                    aspectInv = aspectInv,
                    maxAnchorDist = if (inAnchorGrace) relMaxDist else Float.POSITIVE_INFINITY,
                    anchorFw = anchorFw,
                )
                if (picked >= 0 && widths[picked] > 0.01f) {
                    anchorCx = centersX[picked]
                    anchorCy = centersY[picked]
                    anchorFw = widths[picked]
                    hasAnchor = true
                    anchorLastMatchMs = sampleTsMs
                }
                return picked
            }
        }
        const val MAX_STICKERS = 4
        private const val AUX_INTERVAL_MS = 100L
        internal const val MULTICLASS_INTERVAL_MS = 50L
        private const val HAND_INTERVAL_MS = 65L
        // 与 VideoEffectsFilter / FaceTrackingState 对齐：GPU 每帧采样（1ms），避免 33ms 阈值在 30fps 抖动下掉频到 15Hz。
        internal const val FACE_GPU_INTERVAL_MS = FaceTrackingState.FRAME_INTERVAL_MS
        internal const val FACE_CPU_INTERVAL_MS = FaceTrackingState.CPU_INTERVAL_MS
        private const val BODY_INTERVAL_MS = VideoEffectsFilter.BODY_INTERVAL_MS
        private const val SEG_INTERVAL_MS = VideoEffectsFilter.SEG_INTERVAL_MS
        private const val PREFS = "rtmp_face_tracker"

        private val ATLAS_PATHS = arrayOf(
            "makeup/blush_atlas.png",
            "makeup/eyebrow_atlas.png",
            "makeup/eye_makeup.png",
            "makeup/contour_highlight.png",
            "makeup/iris_atlas.png",
        )

        private const val DIRECT_FBO_SENTINEL = -1
        private const val PREWARM_SHADER_BATCH = 4
        private const val PREWARM_SHADER_LIMIT = 36
        internal const val ANCHOR_GRACE_MS = 600L
        internal const val ANCHOR_MAX_JUMP_DIST = 0.35f
        internal const val ROI_FULL_FRAME_PROBE_MS = 1_500L
        internal const val L3_HAIR_HOLD_GRACE_MS = 450L

        internal fun isVbgPresetRequested(cfg: VideoEffectsConfig): Boolean {
            if (!cfg.enabled || cfg.compareOriginal) return false
            val normPath = when (cfg.virtualBgPreset) {
                VirtualBackgroundManager.PRESET_CUSTOM -> cfg.virtualBgImagePath.trim()
                VirtualBackgroundManager.PRESET_CUSTOM_VIDEO -> cfg.virtualBgVideoPath.trim()
                else -> ""
            }
            return VirtualBackgroundManager.Spec(cfg.virtualBgPreset, normPath).isActive
        }

        /**
         * 仅在绿幕抠像确实有有效虚拟背景生效/加载中时关闭 MODNet 人像分割；
         * 若仅打开 chromaKeyEnabled 但未配置有效背景（preset=none 或自定义路径为空），背景虚化等仍正常运行人像分割。
         */
        internal fun shouldRunSegmentation(
            cfg: VideoEffectsConfig,
            segHealthy: Boolean,
            wantVirtualBg: Boolean,
            wantChromaBg: Boolean,
            wantVbgPreset: Boolean,
        ): Boolean {
            if (!segHealthy) return false
            val chromaKeyActive = wantChromaBg ||
                (cfg.enabled && !cfg.compareOriginal && cfg.chromaKeyEnabled && wantVbgPreset)
            if (chromaKeyActive) return false
            return needsSegmentation(cfg) || wantVbgPreset || (cfg.enabled && !cfg.compareOriginal && wantVirtualBg)
        }

        internal fun shouldProbeFullFrameRoi(lastProbeMs: Long, nowMs: Long): Boolean =
            lastProbeMs == Long.MIN_VALUE || (nowMs - lastProbeMs) >= ROI_FULL_FRAME_PROBE_MS

        internal fun shouldHoldLegacyHairMaskOnL3(
            cfg: VideoEffectsConfig,
            loadLevel: Int,
            lastValidAtMs: Long,
            nowMs: Long,
        ): Boolean = loadLevel >= 3 &&
            cfg.enabled && !cfg.compareOriginal &&
            (cfg.hairDye > 0f || cfg.hairShine > 0f) &&
            lastValidAtMs != Long.MIN_VALUE &&
            (nowMs - lastValidAtMs) in 0L..L3_HAIR_HOLD_GRACE_MS

        internal fun resolveMattingQualityTier(
            requestedTier: String,
            stats: BeautyPerfStats,
        ): ModNetMattingEngine.QualityTier {
            if (stats.loadLevel >= 2) return ModNetMattingEngine.QualityTier.ECO
            // v3.9.11 (#25): Match VideoEffectsConfig.PERFORMANCE_TIERS ("auto"/"lite"/"standard"/"ultra")
            // alongside legacy aliases ("eco"/"balanced"/"high") so manual user tier overrides actually apply!
            return when (requestedTier) {
                "ultra", "high" -> if (stats.loadLevel == 0) ModNetMattingEngine.QualityTier.HIGH else ModNetMattingEngine.QualityTier.BALANCED
                "lite", "eco" -> ModNetMattingEngine.QualityTier.ECO
                "standard", "balanced" -> ModNetMattingEngine.QualityTier.BALANCED
                else -> when {
                    // v3.9.4 (E1/cpuperf-v3): DeviceTier 枚举 1=kLite, 2=kStandard, 3=kUltra（之前 >=2 / ==0 存在 off-by-one）。
                    stats.resolvedTier >= 3 && stats.loadLevel == 0 && stats.emaFrameMs in 0.1f..22f ->
                        ModNetMattingEngine.QualityTier.HIGH
                    stats.resolvedTier <= 1 || stats.loadLevel >= 1 ->
                        ModNetMattingEngine.QualityTier.ECO
                    else -> ModNetMattingEngine.QualityTier.BALANCED
                }
            }
        }

        internal fun resolveSegIntervalMs(stats: BeautyPerfStats): Long = when {
            stats.loadLevel >= 2 -> 100L
            stats.loadLevel == 1 -> 66L
            else -> SEG_INTERVAL_MS
        }

        internal const val MASK_HOLD_GRACE_MS = 2000L

        private val DECODER = Executors.newSingleThreadExecutor { r ->
            Thread(r, "livebeauty-cpp-atlas").apply { isDaemon = true }
        }

        // v3.9.15 (#51): Share one process-wide GpuDelegatePolicy instance with FaceLandmarkTracker
        // so both trackers read/write the same synchronized in-memory counters & SharedPreferences.
        private fun sharedGpuPolicy(context: Context): GpuDelegatePolicy = FaceLandmarkTracker.policyFor(context)

        /**
         * 将 `io.bebebus.livebeauty.VideoEffectsConfig` 的 58 个标量按与 `live_beauty_jni.cpp` /
         * `io.bebebus.livebeauty.NativeBeautyBridge.packConfigScalars` 严格逐项一致的顺序打包。
         */
        fun packConfigScalars(cfg: VideoEffectsConfig, out: FloatArray = FloatArray(SCALAR_COUNT)): FloatArray {
            require(out.size >= SCALAR_COUNT) { "scalars buffer must have at least $SCALAR_COUNT elements" }
            out[0] = cfg.smoothing
            out[1] = cfg.brightness
            out[2] = cfg.sharpness
            out[3] = cfg.saturation
            out[4] = cfg.filterIntensity
            out[5] = cfg.faceSlim
            out[6] = cfg.eyeEnlarge
            out[7] = cfg.whiten
            out[8] = cfg.rosy
            out[9] = cfg.waistSlim
            out[10] = cfg.bustEnhance
            out[11] = cfg.legLengthen
            out[12] = cfg.shoulderSlim
            out[13] = cfg.neckLengthen
            out[14] = cfg.chinShape
            out[15] = cfg.foreheadShape
            out[16] = cfg.noseSlim
            out[17] = cfg.vFace
            out[18] = cfg.faceNarrow
            out[19] = cfg.faceSmall
            out[20] = cfg.cheekboneSlim
            out[21] = cfg.eyeDistance
            out[22] = cfg.eyeCorner
            out[23] = cfg.noseLength
            out[24] = cfg.mouthSize
            out[25] = cfg.mouthSmile
            out[26] = cfg.cranialTop
            out[27] = cfg.darkCircles
            out[28] = cfg.brightEyes
            out[29] = cfg.teethWhiten
            out[30] = cfg.nasolabial
            out[31] = cfg.backgroundBlur
            out[32] = cfg.lutIntensity
            out[33] = cfg.skinTexture
            out[34] = cfg.radiance
            out[35] = cfg.lipstick
            out[36] = cfg.blush
            out[37] = cfg.eyebrow
            out[38] = cfg.eyeshadow
            out[39] = cfg.eyeliner
            out[40] = cfg.aegyoSal
            out[41] = cfg.contour
            out[42] = cfg.highlight
            out[43] = cfg.contactLens
            out[44] = cfg.catchlight
            out[45] = cfg.relight
            out[46] = cfg.oilControl
            out[47] = cfg.neckTone
            out[48] = cfg.ambientMakeupBlend
            out[49] = cfg.matteTemporal
            out[50] = cfg.blemishRemove
            out[51] = cfg.hairDye
            out[52] = cfg.hairShine
            out[53] = cfg.bloom
            out[54] = cfg.filmGrain
            out[55] = cfg.colorTemp
            out[56] = cfg.colorTint
            out[57] = cfg.autoWhiteBalance
            return out
        }

        /**
         * v3.9.5/v3.9.7 (tone-n5/tone-3/tone-e1): 从 RGBA 小图网格抽样估算环境光 RGB 相对增益（均值归一化到 1.0，限幅 0.75..1.25）：
         * - 仅在人脸/人像区（传入 [faceWidth] > 0 时）应用肤色框剔除，避免误杀背景暖白墙/米色墙；
         * - 采用连续饱和度权重 `1 - smoothstep(0.25, 0.45, sat)`：混合场景由真正中性灰主导，整帧钨丝暖光
         *   (`sat ∈ [0.35, 0.45)`) 平滑保留校正，无 0.35 硬悬崖；
         * - 连续权重不足时回退到非肤色/非纯彩最亮 10% 样本（white-patch），纯红等极端纯彩背景仍返回 `(1, 1, 1)`。
         */
        fun estimateAmbientRgb(
            pixels: ByteBuffer,
            width: Int,
            height: Int,
            faceLeft: Float = 0f,
            faceTop: Float = 0f,
            faceWidth: Float = 0f,
            faceHeight: Float = 0f,
        ): FloatArray {
            if (width <= 0 || height <= 0 || pixels.capacity() < width * height * 4) {
                return floatArrayOf(1f, 1f, 1f)
            }
            val hasFaceZone = faceWidth > 0.01f && faceHeight > 0.01f
            val fCx = faceLeft + 0.5f * faceWidth
            val fCy = faceTop + 0.5f * faceHeight
            val fRx = (faceWidth * 0.85f).coerceAtLeast(0.05f)
            val fRy = (faceHeight * 0.90f).coerceAtLeast(0.05f)
            val stepX = (width / 16).coerceAtLeast(1)
            val stepY = (height / 16).coerceAtLeast(1)
            var neutralR = 0.0; var neutralG = 0.0; var neutralB = 0.0; var neutralWeight = 0.0
            // White-patch fallback candidates (luma, r, g, b) for strong warm tungsten lighting (sat 0.40..0.50).
            val wpLuma = FloatArray(300)
            val wpR = IntArray(300)
            val wpG = IntArray(300)
            val wpB = IntArray(300)
            var wpCount = 0
            var y = stepY / 2
            while (y < height) {
                val ny = y.toFloat() / height.toFloat()
                var x = stepX / 2
                while (x < width) {
                    val nx = x.toFloat() / width.toFloat()
                    val idx = (y * width + x) * 4
                    val r = pixels.get(idx).toInt() and 0xFF
                    val g = pixels.get(idx + 1).toInt() and 0xFF
                    val b = pixels.get(idx + 2).toInt() and 0xFF
                    val maxC = maxOf(r, maxOf(g, b))
                    val minC = minOf(r, minOf(g, b))
                    val luma = 0.299f * r + 0.587f * g + 0.114f * b
                    val sat = if (maxC > 0) (maxC - minC).toFloat() / maxC.toFloat() else 0f
                    val inPortraitZone = if (hasFaceZone) {
                        val dx = (nx - fCx) / fRx
                        val dy = (ny - fCy) / fRy
                        (dx * dx + dy * dy <= 1.25f) || (ny > fCy && kotlin.math.abs(nx - fCx) <= faceWidth * 0.90f)
                    } else {
                        nx in 0.24f..0.76f && ny in 0.18f..0.88f
                    }
                    val isSkin = if (inPortraitZone) {
                        val cb = 128f - 0.168736f * r - 0.331264f * g + 0.5f * b
                        val cr = 128f + 0.5f * r - 0.418688f * g - 0.081312f * b
                        cb in 77f..127f && cr in 133f..173f && r > g && r > b
                    } else {
                        false
                    }
                    if (luma in 36f..240f && !isSkin) {
                        val tSat = ((sat - 0.25f) / 0.20f).coerceIn(0f, 1f)
                        val satW = 1f - tSat * tSat * (3f - 2f * tSat)
                        if (satW > 1e-3f) {
                            neutralR += r * satW
                            neutralG += g * satW
                            neutralB += b * satW
                            neutralWeight += satW
                        }
                        if (sat < 0.50f && wpCount < wpLuma.size) {
                            wpLuma[wpCount] = luma
                            wpR[wpCount] = r
                            wpG[wpCount] = g
                            wpB[wpCount] = b
                            wpCount++
                        }
                    }
                    x += stepX
                }
                y += stepY
            }
            val r: Float
            val g: Float
            val b: Float
            if (neutralWeight >= 6.0) {
                r = (neutralR / neutralWeight).toFloat()
                g = (neutralG / neutralWeight).toFloat()
                b = (neutralB / neutralWeight).toFloat()
            } else if (wpCount >= 12) {
                // White-patch fallback: average top 10% brightest non-skin non-saturated pixels.
                val order = IntArray(wpCount) { it }
                for (i in 1 until wpCount) {
                    val key = order[i]
                    val kl = wpLuma[key]
                    var j = i - 1
                    while (j >= 0 && wpLuma[order[j]] < kl) {
                        order[j + 1] = order[j]
                        j--
                    }
                    order[j + 1] = key
                }
                val topN = (wpCount / 10).coerceAtLeast(4)
                var sr = 0.0; var sg = 0.0; var sb = 0.0
                for (k in 0 until topN) {
                    val i = order[k]
                    sr += wpR[i]; sg += wpG[i]; sb += wpB[i]
                }
                r = (sr / topN).toFloat()
                g = (sg / topN).toFloat()
                b = (sb / topN).toFloat()
            } else {
                return floatArrayOf(1f, 1f, 1f)
            }
            val avg = ((r + g + b) / 3f).coerceAtLeast(16f)
            return floatArrayOf(
                (r / avg).coerceIn(0.75f, 1.25f),
                (g / avg).coerceIn(0.75f, 1.25f),
                (b / avg).coerceIn(0.75f, 1.25f),
            )
        }

        /**
         * v3.9.5 (cpuperf-n1): 直接从 MediaPipe 33 点 Pose 姿态关键点 `(15,19,17)` / `(16,20,18)` 派生双掌心坐标，
         * 保持顶向下归一化坐标（y 向下，与 HandGestureClassifier 一致），由 C++ `setHandShieldCoords` 统一做一次 `1 - y` 翻转到 GL 坐标。
         */
        internal fun derivePoseHandShieldPalms(poseXyv: FloatArray, pointCount: Int): FloatArray {
            val out = floatArrayOf(-10f, -10f, -10f, -10f)
            if (pointCount < 21 || poseXyv.size < 21 * 3) return out
            fun palm(wrist: Int, indexFinger: Int, pinky: Int, slot: Int) {
                val vw = poseXyv[wrist * 3 + 2]
                val vi = poseXyv[indexFinger * 3 + 2]
                val vp = poseXyv[pinky * 3 + 2]
                if (vw < 0.35f && vi < 0.35f && vp < 0.35f) return
                var sx = 0f; var sy = 0f; var sw = 0f
                if (vw >= 0.35f) { sx += poseXyv[wrist * 3] * 0.4f; sy += poseXyv[wrist * 3 + 1] * 0.4f; sw += 0.4f }
                if (vi >= 0.35f) { sx += poseXyv[indexFinger * 3] * 0.3f; sy += poseXyv[indexFinger * 3 + 1] * 0.3f; sw += 0.3f }
                if (vp >= 0.35f) { sx += poseXyv[pinky * 3] * 0.3f; sy += poseXyv[pinky * 3 + 1] * 0.3f; sw += 0.3f }
                if (sw > 0f) {
                    val x = (sx / sw).coerceIn(0f, 1f)
                    val y = (sy / sw).coerceIn(0f, 1f)
                    out[slot * 2] = x
                    out[slot * 2 + 1] = y
                }
            }
            palm(15, 19, 17, 0)
            palm(16, 20, 18, 1)
            return out
        }

        /** 将 `nativeSelectFaceRoi` 写出的 `[left, top, width, height]` 转为安全裁剪框；异常或全幅时返回 [FaceRoiSelector.CropRect.FULL]。 */
        fun roiToCropRect(rect4: FloatArray): FaceRoiSelector.CropRect {
            if (rect4.size < 4) return FaceRoiSelector.CropRect.FULL
            val l = rect4[0]; val t = rect4[1]; val w = rect4[2]; val h = rect4[3]
            if (!l.isFinite() || !t.isFinite() || !w.isFinite() || !h.isFinite()) return FaceRoiSelector.CropRect.FULL
            if (w <= 0.01f || h <= 0.01f || l < 0f || t < 0f || l + w > 1.001f || t + h > 1.001f) {
                return FaceRoiSelector.CropRect.FULL
            }
            if (l <= 1e-4f && t <= 1e-4f && w >= 0.999f && h >= 0.999f) {
                return FaceRoiSelector.CropRect.FULL
            }
            return FaceRoiSelector.CropRect(l, t, w, h)
        }

        fun needsFace(cfg: VideoEffectsConfig): Boolean = cfg.enabled && (
            cfg.hasFaceReshape() || cfg.hasMakeup() || cfg.whiten > 0f ||
                cfg.darkCircles > 0f || cfg.brightEyes > 0f || cfg.teethWhiten > 0f ||
                cfg.nasolabial > 0f || cfg.rosy > 0f || cfg.radiance > 0f ||
                cfg.relight > 0f || cfg.oilControl > 0f || cfg.neckTone > 0f ||
                cfg.blemishRemove > 0f || cfg.hairDye > 0f || cfg.hairShine > 0f ||
                cfg.backgroundBlur > 0f || cfg.virtualBgPreset != VirtualBackgroundManager.PRESET_NONE ||
                (cfg.skinOnly && cfg.smoothing > 0f)
            )

        fun needsBody(cfg: VideoEffectsConfig): Boolean = cfg.enabled && (
            cfg.waistSlim > 0f || cfg.bustEnhance > 0f || cfg.legLengthen > 0f ||
                cfg.shoulderSlim > 0f || cfg.neckLengthen > 0f
            )

        fun needsSegmentation(cfg: VideoEffectsConfig): Boolean = cfg.enabled && cfg.backgroundBlur > 0f

        fun needsMakeupAtlases(cfg: VideoEffectsConfig): Boolean = cfg.hasMakeup()

        /**
         * 计算传给 `FrameDelay` 的时空对齐完成时间戳：
         * - 负载 `>= 2`（L2 限频）时返回 `MIN_VALUE` 冻结 PacingLock 测量，绝不回落 100ms 的 `segCompletedMs` 导致延后永久膨胀；
         * - 开启 30Hz 人脸美颜时优先对齐快速的 `faceCompletedMs`（1 帧延迟），不再被 11Hz 背景分割拖慢。
         */
        internal fun resolveAlignedTrackCompletedMs(
            faceTracking: Boolean,
            segTracking: Boolean,
            faceCompletedMs: Long,
            segCompletedMs: Long,
            loadLevel: Int = 0,
        ): Long = when {
            loadLevel >= 2 -> Long.MIN_VALUE
            faceTracking -> faceCompletedMs
            segTracking -> segCompletedMs
            else -> Long.MIN_VALUE
        }

        /**
         * v3.9.8 (seg-10): 健康运行中的 6 分类分割模型始终向 C++ 提供发丝通道（autoParseHairTex_），
         * 不局限于染发/高光场景，避免美妆 + 非 MODNet 背景虚化同时并发三个分割模型。
         */
        internal fun resolveMulticlassProvidingHair(wantMulticlass: Boolean): Boolean = wantMulticlass

        /**
         * 判断是否拉起旧 512² CPU `HairSegmenter`：
         * 仅在实时染发、发丝高光或未启用 MODNet 时的背景虚化场景下启用，且 L3 强制停用。
         */
        internal fun shouldRunLegacyHairSegmenter(
            cfg: VideoEffectsConfig,
            vbgActive: Boolean,
            multiclassProvidingHair: Boolean,
            mattingActive: Boolean,
            hairHealthy: Boolean,
            loadLevel: Int = 0,
        ): Boolean = !vbgActive && !multiclassProvidingHair && hairHealthy &&
            (loadLevel < 1 || ((cfg.hairDye > 0f || cfg.hairShine > 0f) && loadLevel < 3)) &&
            cfg.enabled && !cfg.compareOriginal &&
            (cfg.hairDye > 0f || cfg.hairShine > 0f || (!mattingActive && cfg.backgroundBlur > 0f))

        /**
         * MediaPipe `numFaces >= 2` 可关闭不可配置的内置 `LandmarksSmoothingCalculator (OneEuro 0.05/80/1.0)`，
         * 避免与 C++ `FaceMeshFilter` 双重滤波并在手持晃动换向时产生 150-250ms 五官滞后。
         */
        internal fun resolveFaceDetectorNumFaces(desiredMaxFaces: Int): Int = maxOf(2, desiredMaxFaces.coerceIn(1, 2))

        /**
         * 6 类分割自适应采样节奏：开启染发/光泽，或无 MODNet 精细抠图时由 6 类分割承接背景虚化发丝保护均按 20Hz（50ms）采样。
         */
        internal fun isMulticlassHairCadenceActive(cfg: VideoEffectsConfig, mattingActive: Boolean): Boolean =
            cfg.hairDye > 0f || cfg.hairShine > 0f || (!mattingActive && cfg.backgroundBlur > 0f)

        /**
         * 计算人脸采样间隔：GPU 委托在 L0/L1 由单在途 `canAccept()` 保持 30Hz；
         * v3.9.8 (cpuperf-11): 回退至 CPU 委托（`gpu == false`）时统一按 `FACE_CPU_INTERVAL_MS` 限频，
         * 避免 L0 或 ES3 deferred PBO 模式下 CPU 推理以 1ms 间隔满速空转抢占 GL/编码大核。
         * (`deferred` 保留为调用契约参数以兼容既有测试与 ES2/ES3 观测位。)
         */
        internal fun resolveFaceSampleIntervalMs(
            gpu: Boolean,
            @Suppress("UNUSED_PARAMETER") deferred: Boolean,
            loadLevel: Int = 0,
        ): Long = when {
            loadLevel >= 2 -> FACE_CPU_INTERVAL_MS
            !gpu -> FACE_CPU_INTERVAL_MS
            else -> FACE_GPU_INTERVAL_MS
        }

        /**
         * 单脸模式下从 `numFaces=2` 检测结果中稳定选主脸：
         * 快速晃动导致旧 ROI 与新 BlazeFace 命中同一张脸（中心距 < 0.45 脸宽）时优先取新裁框 `faces[1]`；
         * 多人同框时优先吸附距离上一帧锚点最近的主播脸（竖屏宽高比修正），防止路人抢脸。
         * 当 [maxAnchorDist] 有限且所有候选脸均超出该距离时返回 `-1`（宽限期内保持原锚点、拒绝跳到路人）。
         */
        internal fun selectPrimaryFaceIndex(
            centersX: FloatArray,
            centersY: FloatArray,
            widths: FloatArray,
            count: Int,
            anchorCx: Float,
            anchorCy: Float,
            hasAnchor: Boolean,
            aspectInv: Float = 1f,
            maxAnchorDist: Float = Float.POSITIVE_INFINITY,
            anchorFw: Float = 0f,
        ): Int {
            if (count <= 0) return -1
            if (count == 1) {
                if (hasAnchor && maxAnchorDist.isFinite() && widths[0] > 0.01f) {
                    val dist = kotlin.math.hypot(centersX[0] - anchorCx, (centersY[0] - anchorCy) * aspectInv)
                    if (dist > maxAnchorDist) return -1
                }
                return 0
            }
            if (widths[0] > 0.01f && widths[1] > 0.01f) {
                val overlapDist = kotlin.math.hypot(centersX[1] - centersX[0], (centersY[1] - centersY[0]) * aspectInv)
                if (overlapDist < 0.45f * minOf(widths[0], widths[1])) {
                    if (hasAnchor && maxAnchorDist.isFinite()) {
                        val dist = kotlin.math.hypot(centersX[1] - anchorCx, (centersY[1] - anchorCy) * aspectInv)
                        if (dist > maxAnchorDist) return -1
                    }
                    return 1
                }
            }
            if (hasAnchor) {
                var bestIdx = -1
                var bestScore = Float.POSITIVE_INFINITY
                var bestDist = Float.POSITIVE_INFINITY
                val refFw = anchorFw.coerceAtLeast(0.08f)
                for (i in 0 until count) {
                    if (widths[i] <= 0.01f) continue
                    val dist = kotlin.math.hypot(centersX[i] - anchorCx, (centersY[i] - anchorCy) * aspectInv)
                    if (maxAnchorDist.isFinite()) {
                        if (dist < bestDist) { bestDist = dist; bestIdx = i }
                    } else {
                        // Outside grace: balance proximity with face size so recapture prefers the primary subject.
                        val normD = dist / refFw
                        val score = normD * normD - 0.5f * kotlin.math.ln((widths[i] / refFw).coerceAtLeast(0.1f))
                        if (score < bestScore) { bestScore = score; bestDist = dist; bestIdx = i }
                    }
                }
                if (bestIdx >= 0 && bestDist <= maxAnchorDist) return bestIdx
                if (maxAnchorDist.isFinite()) return -1
                return 0
            }
            var largestIdx = 0
            for (i in 1 until count) {
                if (widths[i] > widths[largestIdx]) largestIdx = i
            }
            return largestIdx
        }

        private val TEARDOWN_EXECUTOR = Executors.newSingleThreadExecutor { r ->
            Thread(r, "livebeauty-teardown").apply { isDaemon = true }
        }
    }
}
