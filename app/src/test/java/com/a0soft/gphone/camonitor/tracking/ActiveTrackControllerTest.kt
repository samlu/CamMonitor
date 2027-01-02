package com.a0soft.gphone.camonitor.tracking

import android.graphics.Bitmap
import com.a0soft.gphone.camonitor.data.model.ControlCommand
import com.a0soft.gphone.camonitor.data.tracking.ActiveTrackController
import com.a0soft.gphone.camonitor.data.tracking.ActiveTrackNotice
import com.a0soft.gphone.camonitor.data.tracking.ActiveTrackPhase
import com.a0soft.gphone.camonitor.data.tracking.ObjectDetectorBackend
import com.a0soft.gphone.camonitor.data.tracking.RawDetection
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.webrtc.VideoFrame
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ActiveTrackControllerTest {

    private fun connectedStatus(available: Boolean = true) = ControlCommand.GimbalStatus(
        available = available,
        state = if (available) ControlCommand.GimbalStatus.STATE_CONNECTED else ControlCommand.GimbalStatus.STATE_UNAVAILABLE
    )

    private class FakeDetector(
        private val closeCount: AtomicInteger = AtomicInteger(0)
    ) : ObjectDetectorBackend {
        override fun detect(bitmap: Bitmap): List<RawDetection> = emptyList()
        override fun close() {
            closeCount.incrementAndGet()
        }
    }

    private class FakeI420Buffer(
        private val w: Int = 4,
        private val h: Int = 4,
        val releaseCount: AtomicInteger = AtomicInteger(0)
    ) : VideoFrame.I420Buffer {
        private val y = ByteBuffer.allocate(w * h)
        private val u = ByteBuffer.allocate((w / 2) * (h / 2))
        private val v = ByteBuffer.allocate((w / 2) * (h / 2))
        override fun getWidth(): Int = w
        override fun getHeight(): Int = h
        override fun getDataY(): ByteBuffer = y
        override fun getDataU(): ByteBuffer = u
        override fun getDataV(): ByteBuffer = v
        override fun getStrideY(): Int = w
        override fun getStrideU(): Int = w / 2
        override fun getStrideV(): Int = w / 2
        override fun toI420(): VideoFrame.I420Buffer = this
        override fun retain() {}
        override fun release() {
            releaseCount.incrementAndGet()
        }
        override fun cropAndScale(
            cropX: Int,
            cropY: Int,
            cropWidth: Int,
            cropHeight: Int,
            scaleWidth: Int,
            scaleHeight: Int
        ): VideoFrame.Buffer = this
    }

    @Test
    fun `onVideoFrame releases I420Buffer even if dispose cancels scope during toI420`() {
        val scheduler = TestCoroutineScheduler()
        val dispatcher = StandardTestDispatcher(scheduler)
        var nowMs = 1_000L
        val closeCount = AtomicInteger(0)
        val sentCommands = CopyOnWriteArrayList<ControlCommand>()

        val controller = ActiveTrackController(
            context = null,
            onSendCommand = { sentCommands.add(it) },
            detectorFactory = { FakeDetector(closeCount) },
            clockMs = { nowMs },
            workerDispatcher = dispatcher
        )

        controller.turnOn(connectedStatus())
        scheduler.runCurrent()
        assertEquals(ActiveTrackPhase.SELECTING, controller.uiState.value.phase)

        val i420 = FakeI420Buffer()
        val racingBuffer = object : VideoFrame.Buffer {
            override fun getWidth(): Int = 4
            override fun getHeight(): Int = 4
            override fun toI420(): VideoFrame.I420Buffer {
                // Simulate Main thread disposing ActiveTrack and cancelling scope before scope.launch runs
                controller.dispose()
                scheduler.runCurrent()
                return i420
            }
            override fun retain() {}
            override fun release() {}
            override fun cropAndScale(
                cropX: Int,
                cropY: Int,
                cropWidth: Int,
                cropHeight: Int,
                scaleWidth: Int,
                scaleHeight: Int
            ): VideoFrame.Buffer = this
        }

        nowMs += 200L
        controller.onVideoFrame(VideoFrame(racingBuffer, 0, 0L), 0)
        scheduler.runCurrent()

        assertEquals("I420Buffer must be released exactly once even on cancelled scope", 1, i420.releaseCount.get())
        assertEquals(1, closeCount.get())
        assertTrue(sentCommands.contains(ControlCommand.GimbalStop))
    }

    @Test
    fun `superseded initJob completing late does not cancel newer epoch tick loop`() {
        val executor = Executors.newFixedThreadPool(2)
        val dispatcher = executor.asCoroutineDispatcher()
        val init1Entered = CountDownLatch(1)
        val releaseInit1 = CountDownLatch(1)
        val init2Completed = CountDownLatch(1)
        val factoryCalls = AtomicInteger(0)

        val controller = ActiveTrackController(
            context = null,
            onSendCommand = {},
            detectorFactory = {
                val callNum = factoryCalls.incrementAndGet()
                if (callNum == 1) {
                    init1Entered.countDown()
                    releaseInit1.await(5, TimeUnit.SECONDS)
                    throw RuntimeException("stale epoch 1 failed")
                } else {
                    FakeDetector().also { init2Completed.countDown() }
                }
            },
            workerDispatcher = dispatcher
        )

        try {
            // Epoch 1 starts and blocks inside detectorFactory
            controller.turnOn(connectedStatus())
            assertTrue(init1Entered.await(5, TimeUnit.SECONDS))

            // User rapidly toggles OFF (epoch 2) then ON (epoch 3)
            controller.turnOff(sendStop = false)
            controller.turnOn(connectedStatus())
            assertTrue(init2Completed.await(5, TimeUnit.SECONDS))

            // Wait briefly for epoch 3 to publish SELECTING
            val deadline = System.currentTimeMillis() + 2_000L
            while (controller.uiState.value.phase != ActiveTrackPhase.SELECTING &&
                System.currentTimeMillis() < deadline
            ) {
                Thread.sleep(10)
            }
            assertEquals(ActiveTrackPhase.SELECTING, controller.uiState.value.phase)
            assertTrue(controller.isTickLoopActiveForTest())

            // Release stale epoch 1 so its failure path runs while epoch 3 is active
            releaseInit1.countDown()
            Thread.sleep(150)

            assertEquals(ActiveTrackPhase.SELECTING, controller.uiState.value.phase)
            assertTrue("Stale initJob must not kill active epoch tickJob", controller.isTickLoopActiveForTest())
        } finally {
            controller.dispose()
            executor.shutdownNow()
        }
    }

    @Test
    fun `gimbal becoming unavailable during INITIALIZING cancels cleanly and stays OFF`() {
        val scheduler = TestCoroutineScheduler()
        val dispatcher = StandardTestDispatcher(scheduler)
        val controller = ActiveTrackController(
            context = null,
            onSendCommand = {},
            detectorFactory = { FakeDetector() },
            workerDispatcher = dispatcher
        )

        controller.turnOn(connectedStatus(available = true))
        assertEquals(ActiveTrackPhase.INITIALIZING, controller.uiState.value.phase)

        controller.onGimbalStatus(connectedStatus(available = false))
        assertEquals(ActiveTrackPhase.OFF, controller.uiState.value.phase)
        assertFalse(controller.isTickLoopActiveForTest())

        scheduler.runCurrent()
        assertEquals(ActiveTrackPhase.OFF, controller.uiState.value.phase)
        assertFalse(controller.isTickLoopActiveForTest())
        controller.dispose()
    }

    @Test
    fun `detector init failure sets INIT_FAILED notice and stops tick loop`() {
        val scheduler = TestCoroutineScheduler()
        val dispatcher = StandardTestDispatcher(scheduler)
        val controller = ActiveTrackController(
            context = null,
            onSendCommand = {},
            detectorFactory = { throw IllegalStateException("model missing") },
            workerDispatcher = dispatcher
        )

        controller.turnOn(connectedStatus())
        scheduler.runCurrent()

        assertEquals(ActiveTrackPhase.OFF, controller.uiState.value.phase)
        assertEquals(ActiveTrackNotice.INIT_FAILED, controller.uiState.value.notice)
        assertFalse(controller.isTickLoopActiveForTest())
        controller.dispose()
    }
}
