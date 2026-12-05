package io.bebebus.livebeauty

import android.opengl.GLES20.*
import android.opengl.GLES30
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 画面延后（仅 Android）：每个相机帧复制进环形 RGBA8 纹理，美颜画的是「人脸结果已经出来」的那一帧，
 * 美颜几何与五官逐帧对齐（见 FaceTimeline）。延后多少帧由 [PacingLock] 每场锁定（见 [DelaySchedule]）：
 * 编码 PTS 按被显示帧的相机时间戳（FramePacing），加一帧在 PTS 层对观众不可见（只让播放端多缓冲一帧），
 * 缩一帧会跳过一帧内容，所以直播中只增不减、缩帧只在预览发生；丢脸、代际变化、对比原画、负载降级都不清空缓冲。
 * 环形缓冲同时记相机时间戳（[stampNs]），供 FramePacing 发布「实际显示的相机帧」。
 * 只在 GL 线程使用。返回后：GL_TEXTURE0 激活、unit 0 未绑定、属性数组已关闭；FBO 与 viewport 由调用方恢复。
 * 任何 GL 故障都抛异常，由调用方停用画面对齐（回到不延后）。
 */
internal class FrameDelay(private val gl: Ops = GlesOps) {
    /**
     * v3.9.7 (gpuperf-k2): 最小 GL 抽象接缝，允许 JVM 单测直接覆盖 [FrameDelay.push]/[store]/[resetRing] 生产路径。
     */
    internal interface Ops {
        fun createProgram(): Int
        fun getAttribLocation(program: Int, name: String): Int
        fun getUniformLocation(program: Int, name: String): Int
        fun isEs3Context(): Boolean
        fun allocateSlot(width: Int, height: Int): Pair<Int, Int>
        fun deleteSlots(count: Int, textures: IntArray, frames: IntArray)
        fun deleteProgram(program: Int)
        fun blit(
            fbo: Int,
            invalidate: Boolean,
            width: Int,
            height: Int,
            program: Int,
            position: Int,
            coordinate: Int,
            sampler: Int,
            source: Int,
            vertices: java.nio.FloatBuffer,
        )
        fun checkNoError(): Boolean
    }

    private object GlesOps : Ops {
        private val invalidateAttachments = intArrayOf(GLES30.GL_COLOR_ATTACHMENT0)

        override fun createProgram(): Int =
            GlUtil.createProgram(VideoEffectsShaders.VERTEX, VideoEffectsShaders.ORIGINAL).also { check(it > 0) }

        override fun getAttribLocation(program: Int, name: String): Int = glGetAttribLocation(program, name)

        override fun getUniformLocation(program: Int, name: String): Int = glGetUniformLocation(program, name)

        override fun isEs3Context(): Boolean =
            try { PboSupport.isEs3Version(glGetString(GL_VERSION)) } catch (_: Throwable) { false }

        override fun allocateSlot(width: Int, height: Int): Pair<Int, Int> {
            val newTex = IntArray(1)
            val newFbo = IntArray(1)
            glGenTextures(1, newTex, 0)
            glGenFramebuffers(1, newFbo, 0)
            glActiveTexture(GL_TEXTURE0)
            glBindTexture(GL_TEXTURE_2D, newTex[0])
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, width, height, 0, GL_RGBA, GL_UNSIGNED_BYTE, null)
            glBindFramebuffer(GL_FRAMEBUFFER, newFbo[0])
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, newTex[0], 0)
            check(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE)
            glBindTexture(GL_TEXTURE_2D, 0)
            return newTex[0] to newFbo[0]
        }

        override fun deleteSlots(count: Int, textures: IntArray, frames: IntArray) {
            glDeleteTextures(count, textures, 0)
            glDeleteFramebuffers(count, frames, 0)
        }

        override fun deleteProgram(program: Int) {
            glDeleteProgram(program)
        }

        override fun blit(
            fbo: Int,
            invalidate: Boolean,
            width: Int,
            height: Int,
            program: Int,
            position: Int,
            coordinate: Int,
            sampler: Int,
            source: Int,
            vertices: java.nio.FloatBuffer,
        ) {
            glBindFramebuffer(GL_FRAMEBUFFER, fbo)
            if (invalidate) {
                try { GLES30.glInvalidateFramebuffer(GLES30.GL_FRAMEBUFFER, 1, invalidateAttachments, 0) } catch (_: Throwable) {}
            }
            glViewport(0, 0, width, height)
            glUseProgram(program)
            withUnboundVaoAndVbo(invalidate) {
                vertices.position(0)
                glVertexAttribPointer(position, 2, GL_FLOAT, false, 16, vertices)
                glEnableVertexAttribArray(position)
                vertices.position(2)
                glVertexAttribPointer(coordinate, 2, GL_FLOAT, false, 16, vertices)
                glEnableVertexAttribArray(coordinate)
                glActiveTexture(GL_TEXTURE0); glBindTexture(GL_TEXTURE_2D, source)
                glUniform1i(sampler, 0)
                glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
                glDisableVertexAttribArray(position); glDisableVertexAttribArray(coordinate)
                glBindTexture(GL_TEXTURE_2D, 0)
            }
        }

        override fun checkNoError(): Boolean = glGetError() == GL_NO_ERROR
    }

    private var program = 0
    private var position = -1
    private var coordinate = -1
    private var sampler = -1
    private val textures = IntArray(SLOTS)
    private val frames = IntArray(SLOTS)
    internal var allocatedSlots = 0
        private set
    private var w = 0
    private var h = 0
    private var es3Checked = false
    private var es3Context = false
    val schedule = DelaySchedule()
    private val vertices = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(-1f,-1f,0f,0f, 1f,-1f,1f,0f, -1f,1f,0f,1f, 1f,1f,1f,1f)); position(0)
    }

    /**
     * 新相机帧：复制 [source] 进环形缓冲（采样时间 [time]、相机时间戳 [stampNs]），再按最近完成的采样时间 [completed]
     * 与是否在推流 [streaming] 选出要画的帧。
     * @return 要画的帧的纹理；其采样时间与相机时间戳见 [DelaySchedule.time]、[stampNs]。
     */
    fun push(source: Int, width: Int, height: Int, time: Long, stampNs: Long, completed: Long, streaming: Boolean): Int {
        store(source, width, height, time, stampNs)
        schedule.select(completed, streaming, time)
        // v3.9.8 (gpuperf-n7): Reclaim excess ring slots once preview re-locks to a lower delay.
        if (!streaming && schedule.lock.locked && (schedule.lock.delay + 1).coerceIn(2, SLOTS) < allocatedSlots) {
            shrinkToCurrentDelay()
        }
        return textures[schedule.selectedSlot]
    }

    /**
     * v3.9.8 (gpuperf-n7): 在预览重锁至更小延后时无损收缩环形缓冲槽位，立即释放多余 RGBA8 纹理与 FBO。
     */
    internal fun shrinkToCurrentDelay(): Boolean {
        val desiredSlots = (schedule.lock.delay + 1).coerceIn(2, SLOTS)
        if (w == 0 || h == 0 || allocatedSlots <= desiredSlots || schedule.capacity != allocatedSlots) {
            return false
        }
        val oldAllocated = allocatedSlots
        val order = schedule.linearizeForShrink(desiredSlots)
        if (order.isEmpty()) return false
        val keptTex = IntArray(desiredSlots)
        val keptFbo = IntArray(desiredSlots)
        for (k in 0 until desiredSlots) {
            keptTex[k] = textures[order[k]]
            keptFbo[k] = frames[order[k]]
        }
        val delCount = oldAllocated - desiredSlots
        val delTex = IntArray(delCount)
        val delFbo = IntArray(delCount)
        for (k in 0 until delCount) {
            delTex[k] = textures[order[desiredSlots + k]]
            delFbo[k] = frames[order[desiredSlots + k]]
        }
        gl.deleteSlots(delCount, delTex, delFbo)
        for (k in 0 until desiredSlots) {
            textures[k] = keptTex[k]
            frames[k] = keptFbo[k]
        }
        for (k in desiredSlots until oldAllocated) {
            textures[k] = 0
            frames[k] = 0
        }
        allocatedSlots = desiredSlots
        check(gl.checkNoError())
        return true
    }

    private fun store(source: Int, width: Int, height: Int, time: Long, stampNs: Long) {
        check(width > 0 && height > 0)
        var fresh = ensureProgram()
        val desiredSlots = (schedule.lock.delay + 1).coerceIn(2, SLOTS)
        if (w != width || h != height || schedule.capacity != allocatedSlots) {
            deleteBuffers()
            allocateSlotRange(0, desiredSlots, width, height)
            allocatedSlots = desiredSlots
            w = width; h = height
            // 尺寸变化（切镜头换分辨率）或容量脱节恢复：旧画面不再要，缓冲从头攒；锁定的延后保留。
            schedule.resetBuffer(desiredSlots)
            fresh = true
        } else if (desiredSlots > allocatedSlots) {
            // v3.9.5 (tracking-11/gpuperf-n7): 按需线性扩容槽位（零 GPU 拷贝、不丢帧），GPU 路径默认仅占 3-4 槽（省 ~11-15MB 显存）。
            val order = schedule.linearizeForGrowth(desiredSlots)
            if (order.isNotEmpty()) {
                val tmpTex = IntArray(order.size)
                val tmpFbo = IntArray(order.size)
                for (k in order.indices) {
                    tmpTex[k] = textures[order[k]]
                    tmpFbo[k] = frames[order[k]]
                }
                for (k in order.indices) {
                    textures[k] = tmpTex[k]
                    frames[k] = tmpFbo[k]
                }
            }
            allocateSlotRange(allocatedSlots, desiredSlots, width, height)
            allocatedSlots = desiredSlots
            fresh = true
        }
        val slot = schedule.next()
        // v3.9.6 (gpuperf-m1/tracking-m1 P0): 严禁绑定未分配的 FBO 0 或写出空纹理槽位。
        check(slot in 0 until allocatedSlots && frames[slot] != 0 && textures[slot] != 0) {
            "FrameDelay invalid slot=$slot allocated=$allocatedSlots capacity=${schedule.capacity}"
        }
        if (!es3Checked) {
            es3Checked = true
            es3Context = gl.isEs3Context()
        }
        gl.blit(frames[slot], es3Context, width, height, program, position, coordinate, sampler, source, vertices)
        // 发布版 AAR 的 checkGlError 是空操作；只在（重新）分配那一帧查一次。
        if (fresh) check(gl.checkNoError())
        schedule.stored(slot, time, stampNs)
    }

    /** @return 是否刚建了程序。 */
    private fun ensureProgram(): Boolean {
        if (program != 0) return false
        program = gl.createProgram().also { check(it > 0) }
        position = gl.getAttribLocation(program, "aPosition")
        coordinate = gl.getAttribLocation(program, "aTextureCoord")
        sampler = gl.getUniformLocation(program, "uSampler")
        return true
    }

    /** 预热（GL 线程、未开播时由调用方调度）：只建程序、取 location，不分配缓冲。 */
    fun prepare() {
        if (ensureProgram()) check(gl.checkNoError())
    }

    /** 当前选中的帧（同一相机帧的重复绘制沿用）；没有时为 0。 */
    val selected: Int get() = if (schedule.count == 0) 0 else textures[schedule.selectedSlot]

    /** 选中帧的相机时间戳（SurfaceTexture，纳秒）；没有时为 0。 */
    val stampNs: Long get() = if (schedule.count == 0) 0L else schedule.stampNs

    /** 开始画面对齐（会话内首次需要跟踪）：先用先验延后 [prior]，测量后锁定。 */
    fun engage(prior: Int) = schedule.lock.engage(prior)

    /** 是否还占着环形缓冲的显存。 */
    val allocated: Boolean get() = w != 0

    /**
     * 清空环形缓冲帧计数，同时严格保留当前已分配的 GL 槽位容量（[allocatedSlots]）与锁定的延后，
     * 避免暂停/切后台恢复时把容量重置回 [SLOTS] 导致写入未分配 FBO 0 或返回空纹理 0（v3.9.6 P0）。
     */
    fun resetRing() {
        schedule.resetBuffer(if (allocatedSlots > 0) allocatedSlots else SLOTS)
    }

    /** 会话结束（长时间不需要对齐）：删除环形缓冲并解除锁定，程序保留。GL 线程、本上下文。 */
    fun free() {
        deleteBuffers()
        schedule.lock.disengage()
    }

    private fun allocateSlotRange(start: Int, end: Int, width: Int, height: Int) {
        for (i in start until end) {
            val (tex, fbo) = gl.allocateSlot(width, height)
            textures[i] = tex
            frames[i] = fbo
        }
    }

    private fun deleteBuffers() {
        if (allocatedSlots > 0) {
            gl.deleteSlots(allocatedSlots, textures, frames)
        }
        textures.fill(0); frames.fill(0); allocatedSlots = 0; w = 0; h = 0; schedule.resetBuffer(SLOTS)
    }

    /**
     * 上下文已销毁（GL 线程在新上下文里调用）：只忘记 id，GL 对象随旧上下文销毁。
     * [keepLock] 为 true（推流中重建上下文）时保留锁定的延后，避免直播中重新测量缩帧。
     */
    fun release(keepLock: Boolean = false) {
        textures.fill(0); frames.fill(0); allocatedSlots = 0; w = 0; h = 0; program = 0; es3Checked = false; es3Context = false; schedule.resetBuffer(SLOTS)
        if (!keepLock) schedule.lock.disengage()
    }

    /** GL 线程、创建这些对象的上下文仍是当前上下文：删除后忘记。 */
    fun delete() {
        deleteBuffers(); if (program != 0) gl.deleteProgram(program)
        release()
    }

    companion object {
        const val SLOTS = DelaySchedule.SLOTS
    }
}

/**
 * [FrameDelay] 的选帧逻辑，纯逻辑、可单测。环形缓冲最多 [SLOTS] 帧，按存入顺序记采样时间与相机时间戳。
 * [want]：最少要往回退几帧，才能退到采样结果已出来（采样时间 ≤ completed）的帧；实际延后由 [lock] 每场锁定，
 * 缓冲未攒满时取能取到的最老一帧。
 */
internal class DelaySchedule {
    private val times = LongArray(SLOTS)
    private val stamps = LongArray(SLOTS)
    // v3.9.7 (tracking-k2): Always maintain full SLOTS(7) timestamp history regardless of lazy GL capacity,
    // so want(completed) computes exact frame offset with zero ceil(+1) bias while keeping lazy 3-4 GL slots.
    private val historyTimes = LongArray(SLOTS)
    private var historyHead = 0
    private var historyCount = 0
    var capacity = SLOTS
        private set
    private var head = 0 // 下一个写入位置
    var count = 0
        private set
    /** 本帧实际延后帧数。 */
    var delay = 0
        private set
    var selectedSlot = 0
        private set
    val lock = PacingLock()

    /** 清空缓冲（尺寸变化、暂停恢复、上下文重建）；默认保持当前容量 [capacity]，锁定的延后保留。 */
    fun resetBuffer(newCapacity: Int = capacity) {
        capacity = newCapacity.coerceIn(1, SLOTS)
        head = 0; count = 0; delay = 0; selectedSlot = 0
        historyHead = 0; historyCount = 0
    }

    /**
     * 按需扩容环形缓冲容量至 [newCapacity]：将现存 [count] 帧按时间从旧到新线性整理到 `0 until count`，
     * 返回旧下标映射数组供 [FrameDelay] 同步重排 GL 纹理/FBO 句柄（零 GPU 拷贝、不丢帧）。
     */
    fun linearizeForGrowth(newCapacity: Int): IntArray {
        val target = newCapacity.coerceIn(capacity, SLOTS)
        if (target <= capacity) return IntArray(0)
        val n = count
        if (n == 0) {
            capacity = target
            head = 0; selectedSlot = 0
            return IntArray(0)
        }
        val oldCap = capacity
        val oldest = (head - n + 2 * oldCap) % oldCap
        val order = IntArray(oldCap)
        val newTimes = LongArray(n)
        val newStamps = LongArray(n)
        var newSelected = 0
        for (k in 0 until n) {
            val oldIdx = (oldest + k) % oldCap
            order[k] = oldIdx
            newTimes[k] = times[oldIdx]
            newStamps[k] = stamps[oldIdx]
            if (oldIdx == selectedSlot) newSelected = k
        }
        // Keep any unused slots [n until oldCap) at the end of oldCap so their GL handles stay tracked.
        for (k in n until oldCap) {
            order[k] = (oldest + k) % oldCap
        }
        for (k in 0 until n) {
            times[k] = newTimes[k]
            stamps[k] = newStamps[k]
        }
        capacity = target
        head = n % target
        selectedSlot = newSelected
        return order
    }

    /**
     * v3.9.8 (gpuperf-n7): 按需收缩环形缓冲容量至 [newCapacity]：保留最新 [minOf(count, target)] 帧
     * 按时间从旧到新排入 `0 until keep`，返回长度 `oldCap` 的旧槽位排列（前 `target` 保留、后 `oldCap - target` 释放）。
     */
    fun linearizeForShrink(newCapacity: Int): IntArray {
        val target = newCapacity.coerceIn(2, capacity)
        if (target >= capacity) return IntArray(0)
        val oldCap = capacity
        val keep = minOf(count, target)
        val order = IntArray(oldCap)
        val used = BooleanArray(oldCap)
        val newTimes = LongArray(keep)
        val newStamps = LongArray(keep)
        var newSelected = 0
        val oldestKept = if (keep > 0) (head - keep + 2 * oldCap) % oldCap else 0
        for (k in 0 until keep) {
            val oldIdx = (oldestKept + k) % oldCap
            order[k] = oldIdx
            used[oldIdx] = true
            newTimes[k] = times[oldIdx]
            newStamps[k] = stamps[oldIdx]
            if (oldIdx == selectedSlot) newSelected = k
        }
        var writePos = keep
        for (oldIdx in 0 until oldCap) {
            if (!used[oldIdx]) {
                order[writePos++] = oldIdx
            }
        }
        for (k in 0 until keep) {
            times[k] = newTimes[k]
            stamps[k] = newStamps[k]
        }
        capacity = target
        count = keep
        head = keep % target
        selectedSlot = newSelected
        delay = delay.coerceAtMost((keep - 1).coerceAtLeast(0))
        return order
    }

    /** 下一帧写入的槽位。 */
    fun next(): Int = head

    fun stored(slot: Int, time: Long, stampNs: Long) {
        times[slot] = time
        stamps[slot] = stampNs
        head = (slot + 1) % capacity; count = minOf(count + 1, capacity)
        historyTimes[historyHead] = time
        historyHead = (historyHead + 1) % SLOTS
        historyCount = minOf(historyCount + 1, SLOTS)
    }

    /**
     * 本帧想要的延后：[completed] 为最近完成的采样时间。直接查询完整 [SLOTS] 帧历史时间戳，
     * 即使按需 GL 槽位 `capacity < SLOTS` 也能零偏差求得精确帧数（v3.9.7 tracking-k2）；
     * 还没有任何结果或历史未攒满且退不到时返回 −1，攒满 [SLOTS] 帧仍退不到返回 [SLOTS]。
     */
    fun want(completed: Long): Int {
        if (completed == Long.MIN_VALUE) return -1
        for (d in 0 until historyCount) {
            val idx = (historyHead - 1 - d + 2 * SLOTS) % SLOTS
            if (historyTimes[idx] <= completed) return d
        }
        return if (historyCount < SLOTS) -1 else SLOTS
    }

    /** 选帧；返回槽位。[nowMs] 为本帧采样时间（与 [completed] 同一时基）。 */
    fun select(completed: Long, streaming: Boolean, nowMs: Long): Int {
        lock.update(want(completed), streaming, nowMs)
        delay = minOf(lock.delay, count - 1).coerceAtLeast(0)
        selectedSlot = slot(delay)
        return selectedSlot
    }

    /** 选中帧的采样时间。 */
    val time: Long get() = times[selectedSlot]

    /** 选中帧的相机时间戳。 */
    val stampNs: Long get() = stamps[selectedSlot]

    private fun slot(back: Int) = (head - 1 - back + 2 * capacity) % capacity

    companion object {
        /** 最多延后 6 帧（30 fps 约 200 ms，覆盖中端机 CPU 推理延迟）；再慢的推理靠 FaceTimeline 外推兜底。 */
        const val MAX_DELAY = 6
        const val SLOTS = MAX_DELAY + 1
    }
}

/**
 * 画面延后的每场锁定（纯逻辑）。会话开始（首次需要跟踪）时 [engage] 先验值：GPU 推理 [PRIOR_GPU] 帧、CPU [PRIOR_CPU] 帧；
 * 跳过 [WARMUP] 个有效样本后测 [MEASURE] 个 want，取 p90 钳到 [1, MAX_DELAY] 锁定：
 * - 未推流（预览）时直接改到测得值，只影响预览一次；推流中只取 max(先验, 测得)。
 * - 锁定时回读阻塞 p90 超过 [STALL_DEFERRED_NS]：改为延迟一帧回读（[deferredReadback]，会话内不再切回），延后同时 +1。
 * - 锁定后只在推流中、近 [GROW_WINDOW] 个 want 的 p90 ≥ 延后 + [GROW_MARGIN]、且距上次加帧 ≥ [GROW_COOLDOWN_MS] 时加 1 帧；
 *   永不缩小。停播回到预览时重新测量（可以缩）。
 * want 为 −1（还没有结果、缓冲未攒满）的帧不计入测量，也不改延后，所以丢脸不会让画面跳帧。
 */
internal class PacingLock {
    var delay = 0
        private set
    var engaged = false
        private set
    var locked = false
        private set
    var deferredReadback = false
        private set
    private var samples = 0
    private val wants = IntArray(GROW_WINDOW)
    private var wantCount = 0
    private val histogram = IntArray(DelaySchedule.SLOTS + 1)
    private val stalls = LongArray(STALL_SAMPLES)
    private val stallSortScratch = LongArray(STALL_SAMPLES)
    private var stallCount = 0
    private var lastStallCheckCount = 0
    private var lastGrowAt = Long.MIN_VALUE
    private var wasStreaming = false

    fun engage(prior: Int) {
        delay = prior.coerceIn(1, DelaySchedule.MAX_DELAY)
        engaged = true; locked = false; deferredReadback = false
        samples = 0; wantCount = 0; stallCount = 0; lastStallCheckCount = 0; lastGrowAt = Long.MIN_VALUE; wasStreaming = false
    }

    fun disengage() {
        delay = 0; engaged = false; locked = false; deferredReadback = false
        samples = 0; wantCount = 0; stallCount = 0; lastStallCheckCount = 0; lastGrowAt = Long.MIN_VALUE; wasStreaming = false
    }

    /** 推流期间 GL 上下文重建前导出锁定状态，供新引擎实例无损恢复、保持直播中延后只增不减。 */
    fun snapshot(): BeautyEnginePacingState? =
        if (engaged) BeautyEnginePacingState(delay = delay, locked = locked, deferredReadback = deferredReadback) else null

    /** 从上一引擎实例的推流快照恢复延后锁定与异步回读模式。 */
    fun restore(state: BeautyEnginePacingState) {
        delay = state.delay.coerceIn(1, DelaySchedule.MAX_DELAY)
        engaged = true
        locked = state.locked
        deferredReadback = state.deferredReadback
        samples = 0
        wantCount = 0
        stallCount = 0
        lastStallCheckCount = 0
        lastGrowAt = Long.MIN_VALUE
        wasStreaming = true
    }

    /**
     * v3.9.5/v3.9.8 (tracking-2): GPU 推理异常回退至 CPU 时立即将延后下限提升到 [newPrior]，
     * 并清空旧 GPU 样本进入单向快速重锁（WARMUP+MEASURE ≈ 2s），避免慢 CPU（5-6 帧）受 30s 冷却阻塞；
     * 推流期间 update() 仍强制 `maxOf(delay, target)`，严守只增不减契约。
     */
    fun onDelegateFallback(newPrior: Int = PRIOR_CPU) {
        if (!engaged) return
        val target = newPrior.coerceIn(1, DelaySchedule.MAX_DELAY)
        if (delay < target) {
            delay = target
        }
        locked = false
        samples = 0
        wantCount = 0
        lastGrowAt = Long.MIN_VALUE
    }

    /** 一次同步回读的阻塞时长；负数（本帧没有回读）忽略。 */
    fun onStall(ns: Long) {
        if (!engaged || ns < 0L) return
        stalls[stallCount % stalls.size] = ns; stallCount++
    }

    fun update(want: Int, streaming: Boolean, nowMs: Long) {
        if (!engaged) return
        if (wasStreaming && !streaming) { locked = false; samples = 0; wantCount = 0 } // 停播回到预览：重新测量
        val enteringStreaming = !wasStreaming && streaming
        wasStreaming = streaming
        if (want >= 0) {
            wants[wantCount % wants.size] = want; wantCount++; samples++
        }
        // v3.9.7 (segmentation-e1): Run readback-stall evaluation BEFORE the `!locked` early return so
        // sessions engaged under L2 (where `want == -1` freezes pacing measurement) still switch to
        // deferredReadback within STALL_SAMPLES(64) frames and sync delay + 1 once.
        if (!deferredReadback && stallCount >= STALL_SAMPLES && stallCount - lastStallCheckCount >= STALL_SAMPLES) {
            lastStallCheckCount = stallCount
            if (stallPercentile() > STALL_DEFERRED_NS) {
                deferredReadback = true
                if (delay < DelaySchedule.MAX_DELAY) {
                    delay++
                    lastGrowAt = nowMs
                }
            }
        }
        if (!locked) {
            if (samples < WARMUP + MEASURE) return
            var target = recentWantPercentile(MEASURE).coerceIn(1, DelaySchedule.MAX_DELAY)
            if (!deferredReadback && stallPercentile() > STALL_DEFERRED_NS) {
                deferredReadback = true
                target = minOf(target + 1, DelaySchedule.MAX_DELAY)
            }
            if (streaming && target > delay) lastGrowAt = nowMs
            delay = if (streaming) maxOf(delay, target) else target
            locked = true
            return
        }
        // v3.9.4 (B2): 预览切入推流瞬间，若近期测量 p90 已高于当前延后，立即一次性补齐，避免开播初期大面积外推。
        if (enteringStreaming && wantCount >= PREVIEW_GROW_WINDOW && delay < DelaySchedule.MAX_DELAY) {
            val recent = recentWantPercentile(MEASURE).coerceIn(1, DelaySchedule.MAX_DELAY)
            if (recent > delay) {
                delay = recent
                lastGrowAt = nowMs
            }
        }
        if (want >= 0 && delay < DelaySchedule.MAX_DELAY) {
            if (streaming) {
                if (wantCount >= GROW_WINDOW &&
                    (lastGrowAt == Long.MIN_VALUE || nowMs - lastGrowAt >= GROW_COOLDOWN_MS) &&
                    recentWantPercentile(GROW_WINDOW) >= delay + GROW_MARGIN
                ) {
                    delay++
                    lastGrowAt = nowMs
                }
            } else if (wantCount >= PREVIEW_GROW_WINDOW &&
                (lastGrowAt == Long.MIN_VALUE || nowMs - lastGrowAt >= PREVIEW_GROW_COOLDOWN_MS) &&
                recentWantPercentile(PREVIEW_GROW_WINDOW) >= delay + 1
            ) {
                // 预览态允许在推理变慢（CPU 回退、热降频、剧烈晃动）时向上补齐延后，避免画面永久落后于关键点。
                delay++
                lastGrowAt = nowMs
            }
        }
    }

    /** 最近 [n] 个 want 的 p90（want ∈ 0..SLOTS，按计数求，不分配）。 */
    private fun recentWantPercentile(n: Int): Int {
        val available = minOf(n, wantCount, wants.size)
        if (available == 0) return 0
        histogram.fill(0)
        for (k in 1..available) histogram[wants[(wantCount - k) % wants.size].coerceIn(0, DelaySchedule.SLOTS)]++
        val rank = kotlin.math.ceil(available * LOCK_PERCENTILE).toInt()
        var seen = 0
        for (value in histogram.indices) {
            seen += histogram[value]
            if (seen >= rank) return value
        }
        return DelaySchedule.SLOTS
    }

    private fun stallPercentile(): Long {
        val n = minOf(stallCount, stalls.size)
        if (n == 0) return 0L
        System.arraycopy(stalls, 0, stallSortScratch, 0, n)
        java.util.Arrays.sort(stallSortScratch, 0, n)
        return stallSortScratch[(kotlin.math.ceil(n * LOCK_PERCENTILE).toInt() - 1).coerceIn(0, n - 1)]
    }

    companion object {
        const val PRIOR_GPU = 2
        const val PRIOR_CPU = 3
        const val WARMUP = 15
        const val MEASURE = 45
        const val LOCK_PERCENTILE = 0.9
        const val STALL_DEFERRED_NS = 3_000_000L
        const val GROW_WINDOW = 90
        const val GROW_MARGIN = 1
        const val GROW_COOLDOWN_MS = 30_000L
        const val PREVIEW_GROW_WINDOW = 30
        const val PREVIEW_GROW_COOLDOWN_MS = 3_000L
        private const val STALL_SAMPLES = 64
    }
}
