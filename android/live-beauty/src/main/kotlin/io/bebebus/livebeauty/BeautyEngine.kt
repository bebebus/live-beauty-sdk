package io.bebebus.livebeauty

import android.content.Context

/**
 * 外部/自研美颜引擎统一接缝（仅 Android）：VideoEffectsFilter 的 engineFactory 返回非 null 且引擎健康时，drawFilter 跳过回退管线的
 * 跟踪、画面延后、美妆与 LUT，把相机纹理交给 [process] 或 [processToFbo]；引擎内部与宿主负载档位统一仲裁平滑降级。
 *
 * 去重：VideoEffectsFilter.draw 的 FrameReuseGate 保证每个相机帧至多调用一次 [process]（预览与编码共用一次结果），
 * 保活重绘同样被复用。生命周期跟随 GL 上下文：每个新上下文 [onGlCreated] 一次，拆除时 [onGlReleased]。
 *
 * 第三方或自研引擎统一实现约定：
 * 1. 输入纹理固定为竖屏正立 GL_TEXTURE_2D（RGBA），无需额外旋转；
 * 2. 所有 GL 操作在渲染线程完成，仅允许变更 FBO 绑定与 viewport；
 * 3. 若引擎内部存在多帧缓冲延迟，通过 [latencyFrames] 声明以便音画时间戳对齐。
 */
/** 推流期间跨 GL 上下文重建保留的外部引擎帧延后锁定快照。 */
data class BeautyEnginePacingState(
    val delay: Int,
    val locked: Boolean,
    val deferredReadback: Boolean,
)

interface BeautyEngine {
    /** GL 线程、新上下文。抛异常表示不可用，回退自研管线。 */
    fun onGlCreated(context: Context)

    /**
     * GL 线程、参数快照变化时在 [process] 之前调用，不得阻塞。宿主按快照引用对账（[EngineConfigSync]）：主线程只写
     * VideoEffectsConfig，新上下文（[onGlCreated] 之后）的第一帧必定调用一次，所以不会停在建引擎之前的旧参数。
     */
    fun configure(config: VideoEffectsConfig)

    /**
     * GL 线程。[inputTexture] 为 GL_TEXTURE_2D、RGBA、竖屏正立（与 MediaPipe 采样的是同一张纹理），尺寸等于编码尺寸，
     * [timestampNs] 为 SurfaceTexture 时间戳。返回同尺寸的 2D 纹理；直通时返回 [inputTexture]。
     * 只可改变 FBO 绑定与 viewport（调用方随后恢复），其余 GL 状态须还原；p95 预算 ≤ 15ms。
     */
    fun process(inputTexture: Int, width: Int, height: Int, timestampNs: Long): Int

    /**
     * 引擎自身的输出延迟（帧，0..[EngineStamps.MAX_LATENCY_FRAMES]，超出按上限计）：[process] 返回的是 n 帧之前那一帧的结果时填 n。
     * 宿主据此把发布给 FramePacing 的内容时间取成那一帧的相机时间戳（[EngineStamps]），编码 PTS 与声音延后随之对齐；
     * 没有内部缓冲、同步返回本帧结果的引擎填 0。
     */
    val latencyFrames: Int

    /**
     * GL 线程。直接渲染到宿主的 [dstFbo]（跳过宿主全屏拷贝 pass），返回 true 表示已写入 [dstFbo]。
     * 不支持直写 FBO 的实现返回 false，宿主回落到 [process] + 全屏拷贝。
     */
    fun processToFbo(inputTexture: Int, width: Int, height: Int, timestampNs: Long, dstFbo: Int): Boolean = false

    /**
     * GL 线程。对比原画期间保持内部 FrameDelay 环形缓冲持续推进并返回对齐后的原画纹理，避免松手恢复时闪回旧帧。
     */
    fun passthrough(inputTexture: Int, width: Int, height: Int, timestampNs: Long): Int = inputTexture

    /**
     * GL 线程。美颜关闭/旁路时每帧通知引擎，以便清空过期的 FrameDelay 缓冲并按宽限回收空闲重型 worker。
     */
    fun onBypass(nowMs: Long) {}

    /**
     * GL 线程。美颜关闭/旁路时按帧驱动引擎：推流中保持已锁定的 FrameDelay 环形缓冲持续推进并返回对齐后的原画纹理，
     * 避免中途关闭美颜触发画面前跳或音画同步错位；非推流时退化为 [onBypass] 并直通 [inputTexture]。
     */
    fun onBypassFrame(inputTexture: Int, width: Int, height: Int, timestampNs: Long, nowMs: Long): Int {
        onBypass(nowMs)
        return inputTexture
    }

    /** 推流中 GL 上下文重建前导出帧延后锁定状态；无活跃锁定时返回 null。 */
    fun snapshotPacingState(): BeautyEnginePacingState? = null

    /** 推流中 GL 上下文重建后将上一引擎实例的帧延后锁定状态恢复到新引擎实例。 */
    fun restorePacingState(state: BeautyEnginePacingState) {}

    /** GL 线程。同步宿主观测到的帧率/耗时负载档位（0..3），与引擎内部 GPU 负载统一仲裁，不再整条硬切旁路。 */
    fun setHostLoadLevel(level: Int) {}

    /** GL 线程。返回引擎当前仲裁后的实际负载档位（0..3），供宿主上报统一的 onLoadReduced。 */
    fun currentLoadLevel(): Int = 0

    /** GL 线程。未开播空闲帧执行一步着色器预热，返回 true 表示还有剩余预热步骤。 */
    fun prewarmStep(): Boolean = false

    /**
     * 任何线程可调（切镜头、开预览）：重置引擎内部的人脸/美体/分割跟踪状态，避免旧镜头关键点串入新镜头。
     * 实现应保证主线程调用安全（例如置位标记，由 GL 线程在下一帧 [process] 开头同步执行底层重置）。
     */
    fun resetTracking() {}

    /**
     * [contextAlive] 为 true：GL 线程、创建对象的上下文仍是当前上下文，释放 GL 对象；
     * false：上下文已销毁（OpenGlView.stop 在别的线程拆除），只丢引用。
     */
    fun onGlReleased(contextAlive: Boolean)

    /**
     * 非 GL 线程（如 `OpenGlView.stop()` 拆掉 EGL 之后）卸载宿主时调用：
     * 不碰任何 GL 对象，仅安全关闭后台推理器并释放热监控等进程资源，杜绝线程与系统服务监听器泄漏。
     */
    fun onHostDetached() {}
}

/**
 * 外部引擎的参数对账（纯逻辑，只在 GL 线程使用）：每帧 [process] 之前按 VideoEffectsConfig 快照的引用比较，变化了才
 * configure。configure 因此只在 GL 线程调用，不会与主线程写参数交错（以前主线程 setter 直接 configure，与建引擎并发时
 * 新引擎可能停在旧参数上）；换引擎、重建上下文后 [reset]，由下一帧补配。
 */
internal class EngineConfigSync {
    private var applied: VideoEffectsConfig? = null

    fun reset() { applied = null }

    /** @return 本帧是否调用了 configure；configure 抛出的异常原样抛给调用方（按引擎故障处理），之后不再重试同一快照。 */
    fun sync(engine: BeautyEngine, config: VideoEffectsConfig): Boolean {
        if (config === applied) return false
        applied = config
        engine.configure(config)
        return true
    }
}

/**
 * 外部引擎输出延迟的补偿（纯逻辑，只在 GL 线程使用）：保留最近 [CAPACITY] 个相机帧时间戳。引擎声明 latencyFrames = n 时
 * 本帧输出的是 n 帧之前的画面，[content] 取那一帧的时间戳作为发布给 FramePacing 的内容时间；历史不足时取最早的一帧。
 */
internal class EngineStamps {
    private val stamps = LongArray(CAPACITY)
    private var head = -1
    private var count = 0

    fun reset() { head = -1; count = 0 }

    /** 每个新相机帧调用一次（同一帧的第二次绘制不调用）。 */
    fun push(stamp: Long) {
        head = (head + 1) % CAPACITY
        stamps[head] = stamp
        if (count < CAPACITY) count++
    }

    /** [frames] 帧之前那一帧的时间戳（按 0..[MAX_LATENCY_FRAMES] 截断）；还没有任何帧时为 0（未知）。 */
    fun content(frames: Int): Long {
        if (count == 0) return 0L
        val n = frames.coerceIn(0, MAX_LATENCY_FRAMES).coerceAtMost(count - 1)
        return stamps[(head - n + CAPACITY) % CAPACITY]
    }

    companion object {
        const val CAPACITY = 7
        const val MAX_LATENCY_FRAMES = CAPACITY - 1
    }
}
