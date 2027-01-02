package com.a0soft.gphone.camonitor.data.tracking

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.core.graphics.createBitmap
import com.a0soft.gphone.camonitor.data.model.ControlCommand
import com.a0soft.gphone.camonitor.data.model.LogLevel
import com.a0soft.gphone.camonitor.log.AppLogger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.webrtc.VideoFrame
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android lifecycle and threading controller for Viewer-side ActiveTrack.
 * Owns lazy detector initialization, drop-oldest WebRTC frame sampling (~8 Hz),
 * periodic lost-target/auto-return ticking, and command dispatch.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ActiveTrackController(
    context: Context?,
    private val onSendCommand: (ControlCommand) -> Unit,
    private val detectorFactory: (Context?) -> ObjectDetectorBackend = { ctx ->
        MediaPipeObjectDetector(requireNotNull(ctx) { "Context required for default MediaPipeObjectDetector" })
    },
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val minSampleIntervalMs: Long = DEFAULT_MIN_SAMPLE_INTERVAL_MS,
    private val workerDispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1)
) {
    private val appContext = context?.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + workerDispatcher)
    private val stateLock = Any()
    private val stateMachine = ActiveTrackStateMachine()

    private val _uiState = MutableStateFlow(ActiveTrackUiState())
    val uiState: StateFlow<ActiveTrackUiState> = _uiState.asStateFlow()

    @Volatile
    private var isSamplingActive = false
    private val isProcessing = AtomicBoolean(false)
    @Volatile
    private var lastSampleMs = 0L
    @Volatile
    var currentUserRotationDeg: Int = 0
    @Volatile
    private var isDisposed = false
    @Volatile
    private var sessionEpoch = 0L

    private var detector: ObjectDetectorBackend? = null
    private var argbBuffer: IntArray? = null
    private var reusableBitmap: Bitmap? = null
    private var initJob: Job? = null
    private var tickJob: Job? = null

    fun turnOn(gimbalStatus: ControlCommand.GimbalStatus) {
        val epoch: Long
        val commands: List<ActiveTrackCommand>
        val shouldStart: Boolean
        synchronized(stateLock) {
            if (isDisposed || stateMachine.uiState.phase != ActiveTrackPhase.OFF) return
            sessionEpoch++
            epoch = sessionEpoch
            commands = stateMachine.startInitializing(gimbalStatus, clockMs())
            publishStateLocked()
            shouldStart = stateMachine.uiState.phase == ActiveTrackPhase.INITIALIZING
            if (shouldStart) {
                startTickLoopLocked(epoch)
                initJob?.cancel()
                initJob = scope.launch {
                    val loaded = try {
                        detector ?: detectorFactory(appContext).also { detector = it }
                    } catch (t: Throwable) {
                        AppLogger.e(TAG, "Failed to initialize MediaPipe ObjectDetector", t)
                        null
                    }

                    if (isDisposed) {
                        if (loaded != null) {
                            closeDetectorAndBuffers()
                        }
                        return@launch
                    }

                    var becameReady = false
                    val postInitCommands = synchronized(stateLock) {
                        if (isDisposed || epoch != sessionEpoch || stateMachine.uiState.phase != ActiveTrackPhase.INITIALIZING) {
                            emptyList()
                        } else if (loaded != null) {
                            isSamplingActive = true
                            becameReady = true
                            stateMachine.onDetectorReady(clockMs())
                        } else {
                            isSamplingActive = false
                            stopTickLoopLocked()
                            stateMachine.onDetectorFailed(clockMs())
                        }.also {
                            publishStateLocked()
                        }
                    }
                    if (becameReady) {
                        AppLogger.i(TAG, "ActiveTrack ready (SELECTING)")
                    }
                    dispatchCommands(postInitCommands)
                }
            }
        }
        dispatchCommands(commands)
        if (shouldStart) {
            AppLogger.i(TAG, "ActiveTrack starting (epoch=$epoch)")
        }
    }

    fun turnOff(sendStop: Boolean = true) {
        val commands: List<ActiveTrackCommand>
        val wasActive: Boolean
        synchronized(stateLock) {
            wasActive = stateMachine.uiState.phase != ActiveTrackPhase.OFF
            sessionEpoch++
            isSamplingActive = false
            initJob?.cancel()
            initJob = null
            stopTickLoopLocked()
            commands = stateMachine.turnOff(sendStop = sendStop)
            publishStateLocked()
        }
        dispatchCommands(commands)
        if (wasActive) {
            AppLogger.i(TAG, "ActiveTrack turned OFF (sendStop=$sendStop)")
        }
    }

    fun onGimbalStatus(status: ControlCommand.GimbalStatus) {
        val commands = synchronized(stateLock) {
            if (isDisposed) return
            val wasActive = stateMachine.uiState.phase != ActiveTrackPhase.OFF
            val cmds = stateMachine.onGimbalStatus(status, clockMs())
            if (wasActive && stateMachine.uiState.phase == ActiveTrackPhase.OFF) {
                isSamplingActive = false
                sessionEpoch++
                initJob?.cancel()
                initJob = null
                stopTickLoopLocked()
            }
            publishStateLocked()
            cmds
        }
        dispatchCommands(commands)
    }

    fun setClassFilter(filter: ActiveTrackClassFilter) {
        synchronized(stateLock) {
            if (isDisposed) return
            stateMachine.setClassFilter(filter)
            publishStateLocked()
        }
    }

    fun onOverlayTap(nx: Float, ny: Float, slopX: Float, slopY: Float): Boolean {
        val (consumed, commands) = synchronized(stateLock) {
            if (isDisposed) return false
            val result = stateMachine.onOverlayTap(nx, ny, slopX, slopY, clockMs())
            publishStateLocked()
            result
        }
        dispatchCommands(commands)
        return consumed
    }

    fun untrackManual() {
        val commands = synchronized(stateLock) {
            if (isDisposed) return
            val cmds = stateMachine.untrackManual()
            publishStateLocked()
            cmds
        }
        dispatchCommands(commands)
    }

    /**
     * Drop-oldest frame hook invoked on WebRTC's render/EGL thread.
     * Converts `TextureBuffer` to `I420` synchronously on the EGL thread so we never stall
     * the decoder's texture pool, then runs YUV->ARGB + MediaPipe inference on the worker.
     */
    fun onVideoFrame(frame: VideoFrame, effectiveRotationDeg: Int) {
        if (!isSamplingActive || isDisposed || !scope.isActive) return
        val nowMs = clockMs()
        if (nowMs - lastSampleMs < minSampleIntervalMs) return
        if (!isProcessing.compareAndSet(false, true)) return

        val i420 = try {
            frame.buffer.toI420()
        } catch (_: Throwable) {
            null
        }
        if (i420 == null) {
            isProcessing.set(false)
            return
        }

        val released = AtomicBoolean(false)
        fun releaseOnce() {
            if (released.compareAndSet(false, true)) {
                try {
                    i420.release()
                } catch (_: Throwable) {
                }
                isProcessing.set(false)
            }
        }

        lastSampleMs = nowMs
        val epoch = sessionEpoch
        val rot = effectiveRotationDeg

        val job = scope.launch {
            try {
                if (isDisposed || !isSamplingActive || epoch != sessionEpoch) {
                    return@launch
                }
                val (dstW, dstH) = ActiveTrackYuvConverter.computeScaledDimensions(
                    srcW = i420.width,
                    srcH = i420.height,
                    rotationDeg = rot,
                    maxDim = ActiveTrackYuvConverter.DEFAULT_MAX_DIMENSION
                )
                val needed = dstW * dstH
                var argb = argbBuffer
                if (argb == null || argb.size < needed) {
                    argb = IntArray(needed)
                    argbBuffer = argb
                }
                var bitmap = reusableBitmap
                if (bitmap == null || bitmap.isRecycled || bitmap.width != dstW || bitmap.height != dstH) {
                    bitmap?.recycle()
                    bitmap = createBitmap(dstW, dstH)
                    reusableBitmap = bitmap
                }

                ActiveTrackYuvConverter.convertI420ToArgb(
                    yPlane = i420.dataY,
                    strideY = i420.strideY,
                    uPlane = i420.dataU,
                    strideU = i420.strideU,
                    vPlane = i420.dataV,
                    strideV = i420.strideV,
                    srcW = i420.width,
                    srcH = i420.height,
                    rotationDeg = rot,
                    dstW = dstW,
                    dstH = dstH,
                    outArgb = argb
                )
                bitmap.setPixels(argb, 0, dstW, 0, 0, dstW, dstH)

                val detBackend = detector ?: return@launch
                val detections = detBackend.detect(bitmap)

                if (isDisposed || !isSamplingActive || epoch != sessionEpoch) {
                    return@launch
                }
                val commands = synchronized(stateLock) {
                    if (epoch != sessionEpoch || !isSamplingActive) {
                        emptyList()
                    } else {
                        stateMachine.onDetections(detections, currentUserRotationDeg, clockMs()).also {
                            publishStateLocked()
                        }
                    }
                }
                dispatchCommands(commands)
            } catch (t: Throwable) {
                AppLogger.w(TAG, "ActiveTrack frame processing error: ${t.message}")
            } finally {
                releaseOnce()
            }
        }
        job.invokeOnCompletion { releaseOnce() }
    }

    fun dispose() {
        synchronized(stateLock) {
            if (isDisposed) return
            isDisposed = true
        }
        turnOff(sendStop = true)
        scope.launch {
            closeDetectorAndBuffers()
            scope.cancel()
        }
    }

    private fun startTickLoopLocked(epoch: Long) {
        tickJob?.cancel()
        tickJob = scope.launch {
            while (isActive && !isDisposed && epoch == sessionEpoch) {
                delay(TICK_INTERVAL_MS)
                val commands = synchronized(stateLock) {
                    if (epoch != sessionEpoch) emptyList()
                    else stateMachine.onTick(clockMs()).also { publishStateLocked() }
                }
                dispatchCommands(commands)
            }
        }
    }

    private fun stopTickLoopLocked() {
        tickJob?.cancel()
        tickJob = null
    }

    internal fun isTickLoopActiveForTest(): Boolean = synchronized(stateLock) {
        tickJob?.isActive == true
    }

    private fun closeDetectorAndBuffers() {
        try {
            detector?.close()
        } catch (_: Throwable) {
        }
        detector = null
        reusableBitmap?.let { if (!it.isRecycled) it.recycle() }
        reusableBitmap = null
        argbBuffer = null
    }

    private fun publishStateLocked() {
        val prev = _uiState.value
        val next = stateMachine.uiState
        if (prev != next) {
            if (prev.phase != next.phase ||
                prev.activeTrackId != next.activeTrackId ||
                prev.notice != next.notice ||
                prev.pauseReason != next.pauseReason
            ) {
                AppLogger.i(
                    TAG,
                    "State: ${prev.phase} -> ${next.phase} (track=${next.activeTrackId}:${next.activeLabel ?: "-"}, pause=${next.pauseReason}, notice=${next.notice})"
                )
            }
            _uiState.value = next
        }
    }

    private fun dispatchCommands(commands: List<ActiveTrackCommand>) {
        if (commands.isEmpty()) return
        for (cmd in commands) {
            when (cmd) {
                is ActiveTrackCommand.Move -> {
                    if (AppLogger.minLevel == LogLevel.DEBUG) {
                        AppLogger.d(
                            TAG,
                            "Servo MOVE yaw=${"%.3f".format(cmd.yaw)} pitch=${"%.3f".format(cmd.pitch)} speed=${cmd.speed}"
                        )
                    }
                    onSendCommand(ControlCommand.GimbalMove(cmd.yaw, cmd.pitch, cmd.speed.name))
                }
                ActiveTrackCommand.Stop -> {
                    if (AppLogger.minLevel == LogLevel.DEBUG) {
                        AppLogger.d(TAG, "Servo STOP")
                    }
                    onSendCommand(ControlCommand.GimbalStop)
                }
                ActiveTrackCommand.GoHome -> {
                    AppLogger.i(TAG, "Lost-target 15s auto-return: GIMBAL_GO_HOME")
                    onSendCommand(ControlCommand.GimbalGoHome)
                }
                ActiveTrackCommand.Recenter -> {
                    AppLogger.i(TAG, "Lost-target 15s auto-return: GIMBAL_RECENTER")
                    onSendCommand(ControlCommand.GimbalRecenter)
                }
            }
        }
    }

    companion object {
        private const val TAG = "ActiveTrack"
        const val DEFAULT_MIN_SAMPLE_INTERVAL_MS = 125L
        private const val TICK_INTERVAL_MS = 250L
    }
}
