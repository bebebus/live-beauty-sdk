package io.bebebus.livebeauty

import android.content.Context
import com.google.mediapipe.framework.image.ByteBufferImageBuilder
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 后台单线程 MediaPipe `HandLandmarker`（`hand_landmarker.task`, Apache-2.0, `numHands = 2`）推理器：
 * - 异步接收 `FaceTextureSampler.HAND` 384 小图并输出最多 2 只手的 21 点顶向下归一化坐标；
 * - 故障安全降级，永不阻塞 GL 渲染线程或中断直播推流。
 */
internal class HandGestureTracker(
    context: Context,
    private val onFailure: () -> Unit,
) {
    class Result(
        val epoch: Long,
        val sampleTsMs: Long,
        val handsXy: List<FloatArray>,
    )

    private val appContext = context.applicationContext
    private val closed = AtomicBoolean(false)
    private val inFlight = AtomicBoolean(false)
    private val epoch = AtomicLong(0L)
    private val latest = AtomicReference<Result?>(null)
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "livebeauty-cpp-hand").apply { isDaemon = true }
    }
    private var detector: HandLandmarker? = null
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

    fun submit(sample: FaceTextureSampler.Sample, sampleTsMs: Long) {
        if (closed.get() || !inFlight.compareAndSet(false, true)) return
        val ticketEpoch = epoch.get()
        try {
            worker.execute { run(sample, ticketEpoch, sampleTsMs) }
        } catch (_: RejectedExecutionException) {
            inFlight.set(false)
        }
    }

    private fun run(sample: FaceTextureSampler.Sample, ticketEpoch: Long, sampleTsMs: Long) {
        try {
            if (closed.get()) return
            val task = detector ?: HandLandmarker.createFromOptions(
                appContext,
                HandLandmarker.HandLandmarkerOptions.builder()
                    .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL).build())
                    .setRunningMode(RunningMode.VIDEO)
                    .setNumHands(2)
                    .setMinHandDetectionConfidence(0.5f)
                    .setMinHandPresenceConfidence(0.5f)
                    .setMinTrackingConfidence(0.5f)
                    .build(),
            ).also { detector = it }

            sample.pixels.position(0)
            val image = ByteBufferImageBuilder(
                sample.pixels, sample.width, sample.height, MPImage.IMAGE_FORMAT_RGBA,
            ).build()
            // v3.10.4 (#8): Strictly monotonic timestamps for MediaPipe RunningMode.VIDEO.
            val videoTsMs = if (lastVideoTimestampMs == Long.MIN_VALUE || sampleTsMs > lastVideoTimestampMs) {
                sampleTsMs
            } else {
                lastVideoTimestampMs + 1L
            }
            lastVideoTimestampMs = videoTsMs
            val parsedHands = try {
                val res = task.detectForVideo(image, videoTsMs)
                val landmarksList = res.landmarks()
                if (landmarksList.isEmpty()) {
                    emptyList()
                } else {
                    landmarksList.take(2).mapNotNull { lmList ->
                        if (lmList.size < 21) null
                        else {
                            val xy = FloatArray(42)
                            for (i in 0 until 21) {
                                val lm = lmList[i]
                                xy[i * 2] = lm.x()
                                xy[i * 2 + 1] = lm.y()
                            }
                            xy
                        }
                    }
                }
            } finally {
                image.close()
            }
            if (!closed.get() && ticketEpoch == epoch.get()) {
                latest.set(Result(ticketEpoch, sampleTsMs, parsedHands))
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
        try {
            worker.execute {
                try { detector?.close() } catch (_: Throwable) {}
                detector = null
                lastVideoTimestampMs = Long.MIN_VALUE
            }
        } catch (_: Exception) {}
        worker.shutdown()
    }

    companion object {
        const val MODEL = "hand_landmarker.task"
    }
}
