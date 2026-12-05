package io.bebebus.livebeauty

import org.junit.Assert.*
import org.junit.Test

class FrameDelayTest {
    /**
     * 每 33 ms 一帧（第 k 帧采样时间 k*33），每 [every] 帧采一次，采样 j 在 j*33 + [latency] 完成。
     * [lost] 为 true 的帧传 MIN_VALUE（还没有任何结果）。
     */
    private class Feed(val schedule: DelaySchedule = DelaySchedule()) {
        var k = 0
        val lock get() = schedule.lock

        fun stamp(frame: Int) = 1_000_000_000L + frame * 33_333_333L

        fun frames(n: Int, latency: Long, streaming: Boolean, every: Int = 1, lost: Boolean = false, stall: Long = -1L) {
            repeat(n) {
                val now = k * 33L
                var completed = Long.MIN_VALUE
                if (!lost) {
                    var j = k
                    while (j >= 0) { if (j % every == 0 && j * 33L + latency <= now) { completed = j * 33L; break }; j-- }
                }
                if (stall >= 0L) lock.onStall(stall)
                schedule.stored(schedule.next(), now, stamp(k))
                schedule.select(completed, streaming, now)
                k++
            }
        }
    }

    /** 预览中按推理延迟测量并锁定的延后。 */
    private fun lockedInPreview(latency: Long, every: Int = 1): Int {
        val feed = Feed()
        feed.lock.engage(PacingLock.PRIOR_GPU)
        feed.frames(120, latency, streaming = false, every = every)
        assertTrue(feed.lock.locked)
        return feed.schedule.delay
    }

    @Test fun delayMatchesInferenceLatency() {
        assertEquals(1, lockedInPreview(latency = 15)) // GPU：结果下一帧就到
        assertEquals(2, lockedInPreview(latency = 50))
        assertEquals(3, lockedInPreview(latency = 50, every = 2)) // CPU 隔帧采样
        assertEquals(DelaySchedule.MAX_DELAY, lockedInPreview(latency = 400)) // 太慢：封顶，靠外推
    }

    @Test fun priorDelayIsUsedBeforeMeasurementAndStampFollowsSelectedFrame() {
        val feed = Feed()
        feed.lock.engage(2)
        // 还没有任何结果：不计入测量，按先验延后；缓冲攒满前取能取到的最老一帧。
        for (n in 0 until 10) {
            feed.frames(1, latency = 0, streaming = false, lost = true)
            assertEquals(minOf(2, n), feed.schedule.delay)
            assertEquals(feed.stamp(feed.k - 1 - feed.schedule.delay), feed.schedule.stampNs)
            assertEquals((feed.k - 1 - feed.schedule.delay) * 33L, feed.schedule.time)
        }
        assertFalse(feed.lock.locked)
    }

    @Test fun previewMeasurementLocksOnceAfterWarmup() {
        val feed = Feed()
        feed.lock.engage(PacingLock.PRIOR_GPU)
        var changes = 0
        var last = feed.lock.delay
        for (n in 0 until 300) {
            feed.frames(1, latency = 15, streaming = false)
            if (feed.lock.delay != last) { changes++; last = feed.lock.delay }
            // 预热 15 + 测量 45 个有效样本之前不锁定（第 0 帧还没有结果）。
            if (n < PacingLock.WARMUP + PacingLock.MEASURE) assertFalse("n=$n", feed.lock.locked)
        }
        assertTrue(feed.lock.locked)
        assertEquals(1, feed.lock.delay)
        assertEquals(1, changes)
    }

    @Test fun streamingLockNeverShrinksBelowPrior() {
        val fast = Feed()
        fast.lock.engage(2)
        fast.frames(120, latency = 15, streaming = true) // 测得 1
        assertEquals(2, fast.lock.delay)
        val slow = Feed()
        slow.lock.engage(2)
        slow.frames(120, latency = 80, streaming = true) // 测得 3
        assertEquals(3, slow.lock.delay)
    }

    @Test fun lostFaceDoesNotChangeTheLockedDelay() {
        val feed = Feed()
        feed.lock.engage(2)
        feed.frames(120, latency = 15, streaming = false)
        assertEquals(1, feed.lock.delay)
        // 开播后 60 s 都没有结果（遮挡、代际变化后还没出结果）：延后不变，不重复也不跳帧。
        feed.frames(1800, latency = 15, streaming = true, lost = true)
        assertEquals(1, feed.lock.delay)
        assertEquals(1, feed.schedule.delay)
    }

    @Test fun singleSlowInferenceDoesNotRepeatAFrame() {
        val feed = Feed()
        feed.lock.engage(2)
        feed.frames(120, latency = 15, streaming = false)
        val schedule = feed.schedule
        // 开播；结果通常下一帧就到，偶尔一次慢了两帧。
        for (n in 0 until 600) {
            val now = feed.k * 33L
            val completed = if (n % 100 == 50) (feed.k - 3) * 33L else (feed.k - 1) * 33L
            schedule.stored(schedule.next(), now, feed.stamp(feed.k)); schedule.select(completed, true, now)
            feed.k++
            assertEquals("n=$n", 1, schedule.delay)
        }
    }

    @Test fun streamingGrowsOneFrameAtATimeWithCooldownAndNeverShrinks() {
        val feed = Feed()
        feed.lock.engage(2)
        feed.frames(120, latency = 15, streaming = true)
        assertEquals(2, feed.lock.delay)
        // 推理突然慢到整个缓冲都等不到（want = SLOTS）：p90 ≥ 延后 + 1 每次只加 1 帧，直到 MAX_DELAY=6。
        var grows = 0
        var last = feed.lock.delay
        var firstGrowAt = -1
        var secondGrowAt = -1
        for (n in 0 until 4500) {
            feed.frames(1, latency = 400, streaming = true)
            if (feed.lock.delay != last) {
                assertEquals(last + 1, feed.lock.delay)
                grows++; last = feed.lock.delay
                if (firstGrowAt < 0) firstGrowAt = n else if (secondGrowAt < 0) secondGrowAt = n
            }
        }
        assertEquals(DelaySchedule.MAX_DELAY - 2, grows)
        assertEquals(DelaySchedule.MAX_DELAY, feed.lock.delay)
        // 两次加帧至少间隔 30 s（每帧 33 ms）。
        assertTrue((secondGrowAt - firstGrowAt) * 33L >= PacingLock.GROW_COOLDOWN_MS)
        // 推理恢复：直播中不缩。
        feed.frames(3000, latency = 15, streaming = true)
        assertEquals(DelaySchedule.MAX_DELAY, feed.lock.delay)
        // 停播回到预览：重新测量，可以缩。
        feed.frames(120, latency = 15, streaming = false)
        assertEquals(1, feed.lock.delay)
    }

    @Test fun readbackStallSwitchesToDeferredAndAddsOneFrame() {
        val stalled = Feed()
        stalled.lock.engage(2)
        stalled.frames(120, latency = 15, streaming = false, stall = 4_000_000L)
        assertTrue(stalled.lock.deferredReadback)
        assertEquals(2, stalled.lock.delay)
        // 阻塞不超过 3 ms：保持当帧回读。
        val quick = Feed()
        quick.lock.engage(2)
        quick.frames(120, latency = 15, streaming = false, stall = 2_000_000L)
        assertFalse(quick.lock.deferredReadback)
        assertEquals(1, quick.lock.delay)
        // 会话内不再切回：停播后重新测量仍是延迟回读，且不再额外 +1（测得的 want 已含那一帧）。
        stalled.frames(60, latency = 15, streaming = true, stall = 0L)
        stalled.frames(120, latency = 48, streaming = false, stall = 0L)
        assertTrue(stalled.lock.deferredReadback)
        assertEquals(2, stalled.lock.delay)
    }

    @Test fun wantIgnoresPartialBufferAndReportsBeyondBuffer() {
        val schedule = DelaySchedule()
        assertEquals(-1, schedule.want(Long.MIN_VALUE))
        for (k in 0 until 3) schedule.stored(schedule.next(), 100L + k * 33L, 0L)
        assertEquals(-1, schedule.want(50L)) // 缓冲未满且退不到：不计入测量
        assertEquals(1, schedule.want(133L))
        for (k in 3 until DelaySchedule.SLOTS) schedule.stored(schedule.next(), 100L + k * 33L, 0L)
        assertEquals(DelaySchedule.SLOTS, schedule.want(50L)) // 缓冲已满仍退不到
        assertEquals(0, schedule.want(Long.MAX_VALUE))
    }

    @Test fun neverSelectsMoreFramesThanStoredAndReportsTheSelectedTime() {
        val schedule = DelaySchedule()
        schedule.lock.engage(DelaySchedule.MAX_DELAY)
        for (k in 0 until 8) {
            schedule.stored(schedule.next(), k * 33L, k.toLong()); schedule.select(-1, false, k * 33L) // 结果远远落后
            assertTrue(schedule.delay <= schedule.count - 1)
            assertEquals((k - schedule.delay) * 33L, schedule.time)
            assertEquals((k - schedule.delay).toLong(), schedule.stampNs)
        }
        assertEquals(DelaySchedule.MAX_DELAY, schedule.delay)
    }

    @Test fun bufferResetKeepsTheLockAndThereIsNoClearEntry() {
        val feed = Feed()
        feed.lock.engage(2)
        feed.frames(120, latency = 50, streaming = true)
        assertTrue(feed.lock.locked)
        val locked = feed.lock.delay
        // 尺寸变化、上下文重建：缓冲从头攒，锁定的延后保留。
        feed.schedule.resetBuffer()
        assertEquals(0, feed.schedule.count)
        assertTrue(feed.lock.locked)
        assertEquals(locked, feed.lock.delay)
        // 代际变化、对比原画、负载降级都不再有清空入口。
        assertTrue(DelaySchedule::class.java.declaredMethods.none { it.name == "clear" })
        assertTrue(PacingLock::class.java.declaredMethods.none { it.name == "clear" })
        // 会话结束才解除。
        feed.lock.disengage()
        assertFalse(feed.lock.engaged)
        assertEquals(0, feed.lock.delay)
    }

    @Test fun disengagedScheduleDoesNotDelay() {
        val schedule = DelaySchedule()
        for (k in 0 until 10) { schedule.stored(schedule.next(), k * 33L, 0L); schedule.select(0L, true, k * 33L) }
        assertEquals(0, schedule.delay)
        assertFalse(schedule.lock.locked)
    }

    @Test fun previewAdaptsUpwardWhenInferenceSlowsDownAfterLock() {
        val feed = Feed()
        feed.lock.engage(PacingLock.PRIOR_GPU)
        // 初始静止预览快速推理锁定 delay=1。
        feed.frames(120, latency = 15, streaming = false)
        assertTrue(feed.lock.locked)
        assertEquals(1, feed.lock.delay)
        // 晃动 / CPU 回退导致推理持续升至 55 ms（want=2）：预览态在 ~30 帧内自动上调到 2 保持零滞后对齐。
        feed.frames(45, latency = 55, streaming = false)
        assertEquals(2, feed.lock.delay)
    }

    @Test fun v394StreamingGrowMargin1AndPostLockDeferredReadback() {
        val feed = Feed()
        feed.lock.engage(PacingLock.PRIOR_GPU)
        // 预览以 15ms 锁定 delay=1 且初始无同步回读阻塞
        feed.frames(120, latency = 15, streaming = false, stall = 1_000_000L)
        assertEquals(1, feed.lock.delay)
        assertFalse(feed.lock.deferredReadback)

        // 开播后推理稳定慢 1 帧（50ms -> want=2）：GROW_MARGIN=1 允许加到 2，不再永久外推
        feed.frames(120, latency = 50, streaming = true, stall = 1_000_000L)
        assertEquals(2, feed.lock.delay)

        // 锁定后出现持续同步回读阻塞（5ms > 3ms 阈值）：单向切入延迟回读并立即豁免冷却同步 +1
        feed.frames(80, latency = 50, streaming = true, stall = 5_000_000L)
        assertTrue(feed.lock.deferredReadback)
        assertEquals(3, feed.lock.delay)
    }

    @Test fun v395LazyCapacityGrowthAndDelegateFallback() {
        // 1. tracking-11 / gpuperf-n7: 按需扩容环形缓冲线性整理，不丢帧且保持精确时间顺序
        val schedule = DelaySchedule()
        schedule.resetBuffer(3)
        schedule.lock.engage(PacingLock.PRIOR_GPU)
        // 写入 4 帧（回绕 1 次）：槽 0=t3, 槽 1=t1, 槽 2=t2
        for (k in 0 until 4) {
            val s = schedule.next()
            schedule.stored(s, 100L + k * 33L, 1000L + k)
            schedule.select(100L + maxOf(0, k - 2) * 33L, false, 100L + k * 33L)
        }
        assertEquals(3, schedule.capacity)
        val order = schedule.linearizeForGrowth(5)
        assertEquals(3, order.size)
        assertEquals(5, schedule.capacity)
        assertEquals(3, schedule.count)
        // 写入第 5 帧并验证延后 2 帧读回的仍是精确 t2 (166ms)
        val nextSlot = schedule.next()
        assertEquals(3, nextSlot)
        schedule.stored(nextSlot, 232L, 1004L)
        schedule.select(166L, false, 232L)
        assertEquals(166L, schedule.time)
        assertEquals(1002L, schedule.stampNs)

        // 2. tracking-2: GPU -> CPU 回退立即拉高延后至 PRIOR_CPU 并清空冷却
        val lock = PacingLock()
        lock.engage(PacingLock.PRIOR_GPU)
        assertEquals(PacingLock.PRIOR_GPU, lock.delay)
        lock.onDelegateFallback(PacingLock.PRIOR_CPU)
        assertEquals(PacingLock.PRIOR_CPU, lock.delay)
    }

    @Test fun v396P0ResetBufferPreservesAllocatedCapacityAndNeverSelectsUnallocatedSlot() {
        // gpuperf-m1 / tracking-m1 (P0): 按需只分配 3 个槽位，调用无参 resetBuffer()（模拟 onBypass / gap 重置）
        // 绝不能把 capacity 恢复成 SLOTS(7)，后续每帧写入/读取槽位必须严格 < 3 且时间戳单调递增。
        val schedule = DelaySchedule()
        val allocated = 3
        schedule.lock.engage(PacingLock.PRIOR_GPU)
        schedule.resetBuffer(allocated)
        for (k in 0 until 10) {
            val w = schedule.next()
            assertTrue("pre-reset write slot=$w >= $allocated", w in 0 until allocated)
            schedule.stored(w, k * 33L, 1_000L + k)
            val r = schedule.select(maxOf(0, k - 1) * 33L, true, k * 33L)
            assertTrue("pre-reset read slot=$r >= $allocated", r in 0 until allocated)
        }
        // 模拟关美颜/停顿 >250ms 后的默认重置
        schedule.resetBuffer()
        assertEquals(allocated, schedule.capacity)
        assertEquals(0, schedule.count)
        var lastTime = -1L
        for (k in 10 until 55) {
            val now = k * 33L
            val w = schedule.next()
            assertTrue("post-reset write slot=$w >= $allocated", w in 0 until allocated)
            schedule.stored(w, now, 1_000L + k)
            val r = schedule.select((k - 1) * 33L, true, now)
            assertTrue("post-reset read slot=$r >= $allocated", r in 0 until allocated)
            assertTrue("timestamp regressed: ${schedule.time} < $lastTime", schedule.time >= lastTime)
            lastTime = schedule.time
        }
    }

    @Test fun v396LazyBufferSaturatedWantConvergesInFirstLockWithout30sCooldown() {
        // tracking-m2 / gpuperf-m4: 初始仅分配 3 槽，但实际推理耗时 150ms（5 帧）时，
        // 饱和估算 want 应在首轮预览测量（~2s）内直接锁到 >=5 帧，无需两次 30s 冷却。
        val schedule = DelaySchedule()
        schedule.lock.engage(PacingLock.PRIOR_GPU)
        schedule.resetBuffer(3)
        for (k in 0 until 75) {
            val now = k * 33L
            val desiredSlots = (schedule.lock.delay + 1).coerceIn(2, DelaySchedule.SLOTS)
            if (desiredSlots > schedule.capacity) {
                schedule.linearizeForGrowth(desiredSlots)
            }
            val completed = if (now >= 150L) now - 150L else Long.MIN_VALUE
            schedule.stored(schedule.next(), now, 1_000L + k)
            schedule.select(completed, streaming = false, nowMs = now)
        }
        assertTrue(schedule.lock.locked)
        assertTrue("expected delay >= 5, actual=${schedule.lock.delay}", schedule.lock.delay >= 5)
    }

    @Test fun v396L2WithBackgroundBlurFreezesPacingLockInsteadOfInflatingDelay() {
        // tracking-m4 / cpuperf-m1 / segmentation-m2: 开背景虚化进入 L2（120 秒）时，
        // resolveAlignedTrackCompletedMs 传 MIN_VALUE 冻结测量，推流延后保持原锁定的 2 帧不膨胀。
        val feed = Feed()
        feed.lock.engage(PacingLock.PRIOR_GPU)
        feed.frames(120, latency = 45, streaming = true)
        assertTrue(feed.lock.locked)
        assertEquals(2, feed.lock.delay)
        for (n in 0 until 3600) {
            val now = feed.k * 33L
            val segCompleted = ((feed.k / 3) * 3 - 3).coerceAtLeast(0) * 33L
            val trackCompleted = LiveBeautyCppEngine.resolveAlignedTrackCompletedMs(
                faceTracking = true,
                segTracking = true,
                faceCompletedMs = (feed.k - 2) * 33L,
                segCompletedMs = segCompleted,
                loadLevel = 2,
            )
            assertEquals(Long.MIN_VALUE, trackCompleted)
            feed.schedule.stored(feed.schedule.next(), now, feed.stamp(feed.k))
            feed.schedule.select(trackCompleted, streaming = true, nowMs = now)
            feed.k++
        }
        assertEquals(2, feed.lock.delay)
    }

    @Test fun v397ExactWantWithRounded30fpsTimestampsAndL2StallDeferredReadback() {
        // 1. tracking-k2: Real rounded 30fps timestamps (0, 33, 67, 100, 133, 167...) with lazy capacity=3
        //    must NEVER overshoot +1 via ceil rounding! Exact latency=100ms -> locked==3, latency=134ms -> locked==4, latency=150ms -> locked==5.
        fun lockWithLazyCapacity(latencyMs: Long): Int {
            val schedule = DelaySchedule()
            schedule.lock.engage(PacingLock.PRIOR_GPU)
            schedule.resetBuffer(3)
            for (k in 0 until 90) {
                val now = Math.round(k * 1000.0 / 30.0)
                val desiredSlots = (schedule.lock.delay + 1).coerceIn(2, DelaySchedule.SLOTS)
                if (desiredSlots > schedule.capacity) {
                    schedule.linearizeForGrowth(desiredSlots)
                }
                var completed = Long.MIN_VALUE
                var j = k
                while (j >= 0) {
                    val tj = Math.round(j * 1000.0 / 30.0)
                    if (tj + latencyMs <= now) {
                        completed = tj
                        break
                    }
                    j--
                }
                schedule.stored(schedule.next(), now, 1_000_000_000L + k * 33_333_333L)
                schedule.select(completed, streaming = false, nowMs = now)
            }
            assertTrue(schedule.lock.locked)
            return schedule.lock.delay
        }
        assertEquals(3, lockWithLazyCapacity(100L))  // Exact 3.0 frames at 30fps (v3.9.6 overshot to 4 via ceil(100/33.0)!)
        assertEquals(4, lockWithLazyCapacity(133L))  // Exact 3.99 frames at 30fps (v3.9.6 overshot to 5 via ceil(133/33.0)!)
        assertEquals(5, lockWithLazyCapacity(150L))  // 4.5 frames at 30fps -> 5 frames

        // 2. segmentation-e1: Engage during L2 (trackCompleted = MIN_VALUE -> want = -1) with 5ms readback stall
        //    must still trigger deferredReadback within 64 stall samples and bump delay by +1!
        val l2Schedule = DelaySchedule()
        l2Schedule.lock.engage(PacingLock.PRIOR_GPU)
        for (k in 0 until 70) {
            val now = Math.round(k * 1000.0 / 30.0)
            l2Schedule.lock.onStall(5_000_000L)
            l2Schedule.stored(l2Schedule.next(), now, 1_000_000_000L + k * 33_333_333L)
            l2Schedule.select(Long.MIN_VALUE, streaming = true, nowMs = now)
        }
        assertTrue("deferredReadback should trigger under L2 stall", l2Schedule.lock.deferredReadback)
        assertEquals(PacingLock.PRIOR_GPU + 1, l2Schedule.lock.delay)
    }

    @Test fun v397ProductionFrameDelayResetRingNeverBindsFbo0OrReturnsZeroTexture() {
        // gpuperf-k2: Test the EXACT production FrameDelay.push() / store() / resetRing() path via injectable Ops!
        // If resetRing() ever regresses to resetBuffer(SLOTS), slot >= allocatedSlots will bind FBO 0 or throw!
        val boundFbos = mutableListOf<Int>()
        var nextId = 100
        val fakeOps = object : FrameDelay.Ops {
            override fun createProgram(): Int = 1
            override fun getAttribLocation(program: Int, name: String): Int = 0
            override fun getUniformLocation(program: Int, name: String): Int = 0
            override fun isEs3Context(): Boolean = true
            override fun allocateSlot(width: Int, height: Int): Pair<Int, Int> {
                val id = nextId++
                return id to (id + 1000)
            }
            override fun deleteSlots(count: Int, textures: IntArray, frames: IntArray) {}
            override fun deleteProgram(program: Int) {}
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
                assertTrue("Must NEVER bind default framebuffer 0!", fbo != 0)
                boundFbos.add(fbo)
            }
            override fun checkNoError(): Boolean = true
        }
        val fd = FrameDelay(fakeOps)
        fd.engage(PacingLock.PRIOR_GPU)  // delay=2 -> lazy allocates 3 slots (NOT 7!)
        for (k in 0 until 10) {
            val now = Math.round(k * 1000.0 / 30.0)
            val tex = fd.push(999, 720, 1280, now, 1_000_000_000L + k * 33_333_333L, maxOf(0L, now - 33L), true)
            assertTrue("pre-reset selected texture must be non-zero", tex != 0)
        }
        assertEquals(3, fd.allocatedSlots)
        assertEquals(3, fd.schedule.capacity)

        // Production pause/gap resetRing() MUST keep allocatedSlots == 3 and capacity == 3!
        fd.resetRing()
        assertEquals(3, fd.allocatedSlots)
        assertEquals(3, fd.schedule.capacity)
        assertEquals(0, fd.schedule.count)

        var lastTime = -1L
        for (k in 10 until 55) {
            val now = Math.round(k * 1000.0 / 30.0)
            val tex = fd.push(999, 720, 1280, now, 1_000_000_000L + k * 33_333_333L, now - 33L, true)
            assertTrue("post-reset selected texture must be non-zero", tex != 0)
            assertTrue("timestamp must be monotonic", fd.schedule.time >= lastTime)
            lastTime = fd.schedule.time
        }
        assertTrue(boundFbos.isNotEmpty() && boundFbos.all { it != 0 })
    }

    @Test fun v398DelegateFallbackRapidRelockAndPreviewRingShrink() {
        // 1. tracking-2: Streaming at GPU delay=2 falls back to slow CPU (160ms -> want=5).
        //    Must rapidly re-lock to >= 5 within ~2.5s (75 frames) without hitting 30s GROW_COOLDOWN_MS,
        //    while never shrinking below PRIOR_CPU if CPU turns out fast during streaming.
        val feed = Feed()
        feed.lock.engage(PacingLock.PRIOR_GPU)
        feed.frames(90, latency = 45, streaming = true)
        assertTrue(feed.lock.locked)
        assertEquals(2, feed.lock.delay)

        feed.lock.onDelegateFallback(PacingLock.PRIOR_CPU)
        assertEquals(PacingLock.PRIOR_CPU, feed.lock.delay)
        feed.frames(75, latency = 160, streaming = true)
        assertTrue("fallback must re-lock within 75 frames", feed.lock.locked)
        assertTrue("fallback must converge to delay >= 5 without 30s cooldown, got=${feed.lock.delay}", feed.lock.delay >= 5)

        // Monotonic streaming guard: fast CPU (30ms -> want=1) during streaming must never shrink delay
        val fastFeed = Feed()
        fastFeed.lock.engage(PacingLock.PRIOR_GPU)
        fastFeed.frames(90, latency = 45, streaming = true)
        fastFeed.lock.onDelegateFallback(PacingLock.PRIOR_CPU)
        fastFeed.frames(75, latency = 30, streaming = true)
        assertEquals(PacingLock.PRIOR_CPU, fastFeed.lock.delay)

        // 2. gpuperf-n7: FrameDelay shrinks excess GL ring slots when returning from high-delay streaming
        //    to low-delay preview, reclaiming VRAM with zero dropped frames and monotonic timestamps.
        val liveFbos = mutableSetOf<Int>()
        var deletedCount = 0
        var nextId = 200
        val fakeOps = object : FrameDelay.Ops {
            override fun createProgram(): Int = 1
            override fun getAttribLocation(program: Int, name: String): Int = 0
            override fun getUniformLocation(program: Int, name: String): Int = 0
            override fun isEs3Context(): Boolean = true
            override fun allocateSlot(width: Int, height: Int): Pair<Int, Int> {
                val tex = nextId++
                val fbo = tex + 1000
                liveFbos.add(fbo)
                return tex to fbo
            }
            override fun deleteSlots(count: Int, textures: IntArray, frames: IntArray) {
                deletedCount += count
                for (i in 0 until count) {
                    assertTrue("deleting live FBO ${frames[i]}", liveFbos.remove(frames[i]))
                }
            }
            override fun deleteProgram(program: Int) {}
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
                assertTrue("blitting into live FBO $fbo", liveFbos.contains(fbo))
            }
            override fun checkNoError(): Boolean = true
        }
        val fd = FrameDelay(fakeOps)
        fd.engage(PacingLock.PRIOR_GPU)
        var frameIdx = 0
        // Grow during streaming to delay=5 (6 slots)
        fd.schedule.lock.onDelegateFallback(PacingLock.PRIOR_CPU)
        repeat(90) {
            val now = Math.round(frameIdx * 1000.0 / 30.0)
            val completed = if (now >= 160L) now - 160L else Long.MIN_VALUE
            val tex = fd.push(999, 720, 1280, now, 1_000_000_000L + frameIdx * 33_333_333L, completed, streaming = true)
            assertTrue(tex != 0)
            frameIdx++
        }
        assertTrue("expected grown allocatedSlots >= 6, got=${fd.allocatedSlots}", fd.allocatedSlots >= 6)
        val peakSlots = fd.allocatedSlots

        // Return to preview with fast 45ms latency (want=2 -> desiredSlots=3): must shrink back to 3 slots!
        var lastTime = -1L
        repeat(90) {
            val now = Math.round(frameIdx * 1000.0 / 30.0)
            val completed = now - 45L
            val tex = fd.push(999, 720, 1280, now, 1_000_000_000L + frameIdx * 33_333_333L, completed, streaming = false)
            assertTrue(tex != 0)
            assertTrue("preview time must remain monotonic: ${fd.schedule.time} < $lastTime", fd.schedule.time >= lastTime)
            lastTime = fd.schedule.time
            frameIdx++
        }
        assertEquals("preview re-lock should shrink allocatedSlots to 3", 3, fd.allocatedSlots)
        assertEquals(3, fd.schedule.capacity)
        assertEquals(peakSlots - 3, deletedCount)
        assertEquals(3, liveFbos.size)
    }

    @Test fun v399LinearizeForShrinkPreservesOldestKeptSlotWhenSelectedWasEvicted() {
        // Minor #7: When selectedSlot is evicted during shrink, newSelected must default to 0
        // (matching clamped delay = keep - 1 -> oldest kept frame at index 0), never jump forward to newest frame!
        val schedule = DelaySchedule()
        schedule.lock.engage(4)
        schedule.resetBuffer(5)
        for (i in 0 until 5) {
            schedule.stored(schedule.next(), 100L + i * 33L, 1000L + i * 33_000_000L)
        }
        // Select the oldest frame (slot 0, time=100, delay=4)
        schedule.select(100L, streaming = false, nowMs = 232L)
        assertEquals(100L, schedule.time)
        // Shrink 5 -> 3: keeps the 3 newest frames (times 166, 199, 232); old slot 0 was evicted!
        val order = schedule.linearizeForShrink(3)
        assertEquals(5, order.size)
        assertEquals(3, schedule.capacity)
        assertEquals(2, schedule.delay)
        // Must select oldest kept slot (index 0 -> time 166), NOT newest frame (index 2 -> time 232)!
        assertEquals(166L, schedule.time)
    }
}
