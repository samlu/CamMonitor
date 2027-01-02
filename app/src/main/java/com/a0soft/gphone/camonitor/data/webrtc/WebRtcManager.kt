package com.a0soft.gphone.camonitor.data.webrtc

import android.content.Context
import com.a0soft.gphone.camonitor.config.AppConfig
import com.a0soft.gphone.camonitor.data.model.ControlCommand
import com.a0soft.gphone.camonitor.data.security.ProtocolV2
import com.a0soft.gphone.camonitor.log.AppLogger
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import org.webrtc.*
import java.nio.ByteBuffer

data class PeerConnectionStateEvent(
    val peerId: String?,
    val generation: Long,
    val state: PeerConnection.PeerConnectionState
)

internal data class VideoOutputFormat(
    val width: Int,
    val height: Int,
    val fps: Int
)

/**
 * Thread-safe holder for active WebRTC video output dimensions and optional FPS cap.
 * Prevents CameraX rebinds (e.g., Day <-> Night transitions firing onFpsDetermined)
 * from reverting dynamically adjusted output dimensions or FPS caps back to initial
 * startCameraCapture() parameters.
 */
internal class VideoOutputTarget(
    private val defaultWidth: Int = AppConfig.VIDEO_WIDTH,
    private val defaultHeight: Int = AppConfig.VIDEO_HEIGHT,
    private val defaultFps: Int = AppConfig.VIDEO_TARGET_FPS
) {
    private data class State(
        val width: Int,
        val height: Int,
        val hardwareFps: Int,
        val maxFps: Int?
    ) {
        fun toFormat(): VideoOutputFormat {
            val effectiveFps = maxFps?.let { minOf(hardwareFps, it) } ?: hardwareFps
            return VideoOutputFormat(width = width, height = height, fps = effectiveFps)
        }
    }

    @Volatile
    private var state = State(defaultWidth, defaultHeight, defaultFps, maxFps = null)

    fun currentFormat(): VideoOutputFormat = state.toFormat()

    @Synchronized
    fun configureInitial(width: Int, height: Int, fps: Int): VideoOutputFormat {
        val nextWidth = if (width > 0) width else defaultWidth
        val nextHeight = if (height > 0) height else defaultHeight
        val nextFps = if (fps > 0) fps else defaultFps
        state = State(nextWidth, nextHeight, nextFps, maxFps = null)
        return state.toFormat()
    }

    @Synchronized
    fun updateResolution(width: Int, height: Int): VideoOutputFormat {
        val nextWidth = if (width > 0) width else state.width
        val nextHeight = if (height > 0) height else state.height
        state = state.copy(width = nextWidth, height = nextHeight)
        return state.toFormat()
    }

    @Synchronized
    fun updateOutput(width: Int, height: Int, maxFps: Int?): VideoOutputFormat {
        val nextWidth = if (width > 0) width else state.width
        val nextHeight = if (height > 0) height else state.height
        val nextMaxFps = maxFps?.takeIf { it > 0 }
        state = state.copy(width = nextWidth, height = nextHeight, maxFps = nextMaxFps)
        return state.toFormat()
    }

    @Synchronized
    fun onHardwareFpsDetermined(hardwareFps: Int): VideoOutputFormat {
        val nextHardwareFps = if (hardwareFps > 0) hardwareFps else state.hardwareFps
        state = state.copy(hardwareFps = nextHardwareFps)
        return state.toFormat()
    }

    @Synchronized
    fun reset(): VideoOutputFormat {
        state = State(defaultWidth, defaultHeight, defaultFps, maxFps = null)
        return state.toFormat()
    }
}

class WebRtcManager(private val context: Context) {
    private val tag = "WebRtcManager"

    val eglBase: EglBase = EglBase.create()
    var peerConnectionFactory: PeerConnectionFactory? = null
        private set

    // Sender state (PA)
    private var videoSource: VideoSource? = null
    private var localVideoTrack: VideoTrack? = null
    val activeLocalVideoTrack: VideoTrack? get() = localVideoTrack
    private var audioSource: AudioSource? = null
    private var localAudioTrack: AudioTrack? = null
    private var videoCapturer: VideoCapturer? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var localRenderer: SurfaceViewRenderer? = null

    // Active PeerConnections mapped by peerId (max 2 for PA)
    private val peerConnections = java.util.concurrent.ConcurrentHashMap<String, PeerConnection>()
    private val peerConnectionStates = java.util.concurrent.ConcurrentHashMap<String, PeerConnection.PeerConnectionState>()
    private val peerConnectionGenerations = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val dataChannels = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CopyOnWriteArrayList<DataChannel>>()

    // Flows
    private val _incomingIceCandidates = MutableSharedFlow<Pair<String, IceCandidate>>(extraBufferCapacity = 32)
    @Suppress("unused")
    val incomingIceCandidates: SharedFlow<Pair<String, IceCandidate>> = _incomingIceCandidates.asSharedFlow()

    private val _dataChannelCommands = MutableSharedFlow<Pair<String, ControlCommand>>(extraBufferCapacity = 32)
    val dataChannelCommands: SharedFlow<Pair<String, ControlCommand>> = _dataChannelCommands.asSharedFlow()

    private val _connectionState = MutableStateFlow(PeerConnection.PeerConnectionState.NEW)
    val connectionState: StateFlow<PeerConnection.PeerConnectionState> = _connectionState.asStateFlow()

    private val _peerConnectionState = MutableStateFlow(
        PeerConnectionStateEvent(null, 0L, PeerConnection.PeerConnectionState.NEW)
    )
    val peerConnectionState: StateFlow<PeerConnectionStateEvent> = _peerConnectionState.asStateFlow()

    private val _activeViewersCount = MutableStateFlow(0)
    val activeViewersCount: StateFlow<Int> = _activeViewersCount.asStateFlow()

    private val _streamFps = MutableStateFlow(AppConfig.VIDEO_TARGET_FPS)
    val streamFps: StateFlow<Int> = _streamFps.asStateFlow()

    private val videoOutputTarget = VideoOutputTarget()

    internal fun setTargetVideoFormat(width: Int, height: Int, maxFps: Int? = null) {
        val target = videoOutputTarget.updateOutput(width, height, maxFps)
        _streamFps.value = target.fps
        videoSource?.adaptOutputFormat(target.width, target.height, target.fps)
        peerConnections.values.forEach { pc ->
            configureVideoSenders(pc)
        }
    }

    private val _remoteStreamFps = MutableStateFlow(AppConfig.VIDEO_TARGET_FPS)
    val remoteStreamFps: StateFlow<Int> = _remoteStreamFps.asStateFlow()

    fun setRemoteFps(fps: Int) {
        _remoteStreamFps.value = fps
    }

    // Receiver state (PB & PA)
    private var remoteVideoTrack: VideoTrack? = null
    @Volatile
    private var remoteVideoPeerId: String? = null
    private var remoteAudioTrack: AudioTrack? = null
    private val remoteAudioTracks = java.util.concurrent.ConcurrentHashMap<String, AudioTrack>()
    private val activePttPeers = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val _isPttReceiving = MutableStateFlow(false)
    val isPttReceiving: StateFlow<Boolean> = _isPttReceiving.asStateFlow()
    private var isRemoteAudioEnabled = false
    private var remoteRenderer: SurfaceViewRenderer? = null
    @Volatile
    private var remoteVideoRotationDegrees: Int = 0
    @Volatile
    var remoteFrameSampler: ((VideoFrame, Int) -> Unit)? = null

    private val remoteVideoSink = VideoSink { frame ->
        val renderer = remoteRenderer ?: return@VideoSink
        val userRot = remoteVideoRotationDegrees
        val effectiveRotation = ((frame.rotation + userRot) % 360 + 360) % 360
        if (userRot == 0) {
            renderer.onFrame(frame)
        } else {
            val rotatedFrame = VideoFrame(frame.buffer, effectiveRotation, frame.timestampNs)
            renderer.onFrame(rotatedFrame)
        }
        remoteFrameSampler?.invoke(frame, effectiveRotation)
    }

    // Viewer PTT audio capture state (PB)
    private var viewerAudioSource: AudioSource? = null
    private var viewerAudioTrack: AudioTrack? = null
    private var isPttActive = false

    private val iceServers = AppConfig.ICE_SERVERS.map { cfg ->
        PeerConnection.IceServer.builder(cfg.urls).apply {
            cfg.username?.let { setUsername(it) }
            cfg.credential?.let { setPassword(it) }
        }.createIceServer()
    }

    init {
        initPeerConnectionFactory()
    }

    private fun initPeerConnectionFactory() {
        val options = PeerConnectionFactory.InitializationOptions.builder(context)
            .setEnableInternalTracer(false)
            .createInitializationOptions()
        PeerConnectionFactory.initialize(options)

        val encoderFactory = DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true)
        val decoderFactory = DefaultVideoDecoderFactory(eglBase.eglBaseContext)

        peerConnectionFactory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(encoderFactory)
            .setVideoDecoderFactory(decoderFactory)
            .setOptions(PeerConnectionFactory.Options())
            .createPeerConnectionFactory()

        AppLogger.i(tag, "WebRTC PeerConnectionFactory initialized")
    }

    // ----------------------------------------------------
    // SENDER (PA) SETUP
    // ----------------------------------------------------

    @Volatile
    private var isCameraCapturing = false
    val isCameraCaptureActive: Boolean get() = isCameraCapturing
    var onCameraUnexpectedClosed: (() -> Unit)? = null
    var onPeerClosed: ((String) -> Unit)? = null
    private var cameraXCapturer: com.a0soft.gphone.camonitor.data.camera.CameraXVideoCapturer? = null

    private val _isNightModeActive = MutableStateFlow(false)
    val isNightModeActive: StateFlow<Boolean> = _isNightModeActive.asStateFlow()

    private val _nightModeSetting = MutableStateFlow(
        try {
            com.a0soft.gphone.camonitor.CamMonitorApp.instance.securityRepository.getNightModeSetting()
        } catch (_: Exception) {
            com.a0soft.gphone.camonitor.data.model.NightModeSetting.AUTO
        }
    )
    val nightModeSetting: StateFlow<com.a0soft.gphone.camonitor.data.model.NightModeSetting> = _nightModeSetting.asStateFlow()

    @Suppress("unused")
    val isNightExtensionSupported: Boolean
        get() = cameraXCapturer?.isNightExtensionSupported ?: false

    fun setNightModeSetting(setting: com.a0soft.gphone.camonitor.data.model.NightModeSetting) {
        _nightModeSetting.value = setting
        cameraXCapturer?.setNightModeSetting(setting)
        try {
            com.a0soft.gphone.camonitor.CamMonitorApp.instance.securityRepository.setNightModeSetting(setting)
        } catch (e: Exception) {
            AppLogger.w(tag, "Failed to persist night mode setting: ${e.message}")
        }
    }

    private fun releaseCameraHardwareOnly() {
        try {
            isCameraCapturing = false
            _isNightModeActive.value = false
            cameraXCapturer = null
            videoCapturer?.stopCapture()
            videoCapturer?.dispose()
            videoCapturer = null

            surfaceTextureHelper?.dispose()
            surfaceTextureHelper = null

            localRenderer?.let { localVideoTrack?.removeSink(it) }
            localVideoTrack?.dispose()
            localVideoTrack = null
            videoSource?.dispose()
            videoSource = null
        } catch (e: Exception) {
            AppLogger.e(tag, "Error releasing camera hardware only", e)
        }
    }

    fun startCameraCapture(
        width: Int = AppConfig.VIDEO_WIDTH,
        height: Int = AppConfig.VIDEO_HEIGHT,
        fps: Int = AppConfig.VIDEO_TARGET_FPS
    ) {
        val factory = peerConnectionFactory ?: return

        if (localVideoTrack != null && isCameraCapturing) return // Already running healthy

        if (localVideoTrack != null && !isCameraCapturing) {
            AppLogger.w(tag, "localVideoTrack existed but capturer was not active. Releasing and restarting camera hardware.")
            releaseCameraHardwareOnly()
        }

        val initialFormat = videoOutputTarget.configureInitial(width, height, fps)

        val capturer = com.a0soft.gphone.camonitor.data.camera.CameraXVideoCapturer(context, preferNightMode = true).apply {
            onCameraError = { errorDescription ->
                AppLogger.e(tag, "Camera error: $errorDescription")
                val wasCapturing = isCameraCapturing
                isCameraCapturing = false
                if (wasCapturing) {
                    onCameraUnexpectedClosed?.invoke()
                }
            }
            onNightModeChanged = { active ->
                _isNightModeActive.value = active
                broadcastDataChannelCommand(
                    ControlCommand.NightModeReport(
                        mode = _nightModeSetting.value.name,
                        isNightActive = active
                    )
                )
            }
            onFpsDetermined = { determinedFps ->
                val target = videoOutputTarget.onHardwareFpsDetermined(determinedFps)
                _streamFps.value = target.fps
                videoSource?.adaptOutputFormat(target.width, target.height, target.fps)
                peerConnections.values.forEach { pc ->
                    configureVideoSenders(pc)
                }
                broadcastDataChannelCommand(ControlCommand.FpsReport(target.fps))
            }
        }
        capturer.setNightModeSetting(_nightModeSetting.value)
        try {
            capturer.setTorch(com.a0soft.gphone.camonitor.CamMonitorApp.instance.torchManager.isTorchOn.value)
        } catch (_: Exception) {}
        cameraXCapturer = capturer
        _isNightModeActive.value = capturer.isNightModeActive
        videoCapturer = capturer

        val helper = SurfaceTextureHelper.create("CaptureThread", eglBase.eglBaseContext)
        surfaceTextureHelper = helper
        val vSource = factory.createVideoSource(capturer.isScreencast)
        videoSource = vSource
        val initialTarget = videoOutputTarget.onHardwareFpsDetermined(capturer.finalFps)
        vSource.adaptOutputFormat(initialTarget.width, initialTarget.height, initialTarget.fps)

        capturer.initialize(helper, context, vSource.capturerObserver)
        capturer.startCapture(initialFormat.width, initialFormat.height, initialFormat.fps)
        isCameraCapturing = true
        _streamFps.value = initialTarget.fps

        val track = factory.createVideoTrack("CAM_VIDEO_TRACK", vSource).apply {
            setEnabled(true)
        }
        localVideoTrack = track
        localRenderer?.let { track.addSink(it) }

        // Setup audio
        if (localAudioTrack == null) {
            val audioConstraints = MediaConstraints().apply {
                mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
                mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
                mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
            }
            val aSource = factory.createAudioSource(audioConstraints)
            audioSource = aSource
            localAudioTrack = factory.createAudioTrack("CAM_AUDIO_TRACK", aSource).apply {
                setEnabled(true)
            }
        }

        // Re-attach to any active PeerConnections if they exist
        peerConnections.values.forEach { pc ->
            localVideoTrack?.let { vTrack ->
                try {
                    val videoSender = pc.senders?.firstOrNull {
                        try {
                            it.track()?.kind() == "video"
                        } catch (_: Throwable) {
                            false
                        }
                    }
                    if (videoSender != null) {
                        videoSender.setTrack(vTrack, false)
                        configureVideoSender(videoSender)
                    } else {
                        val sender = pc.addTrack(vTrack, listOf("CAM_STREAM"))
                        configureVideoSender(sender)
                    }
                } catch (_: Throwable) {
                    AppLogger.w(tag, "Failed to re-attach video track to peer connection")
                }
            }
        }

        AppLogger.i(tag, "Camera capture started: ${initialFormat.width}x${initialFormat.height}@${initialFormat.fps}fps (back camera)")
    }

    fun configureVideoSender(sender: RtpSender?) {
        sender ?: return
        try {
            val parameters = sender.parameters ?: return
            parameters.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
            if (parameters.encodings != null) {
                parameters.encodings.forEach { encoding ->
                    encoding.scaleResolutionDownBy = 1.0
                    encoding.maxFramerate = _streamFps.value
                    encoding.minBitrateBps = AppConfig.VIDEO_MIN_BITRATE_BPS
                    encoding.maxBitrateBps = AppConfig.VIDEO_MAX_BITRATE_BPS
                }
            }
            val result = sender.setParameters(parameters)
            AppLogger.i(tag, "Configured video sender parameters: degradationPreference=MAINTAIN_RESOLUTION, maxFramerate=${_streamFps.value}, result=$result")
        } catch (e: Throwable) {
            AppLogger.w(tag, "Failed to configure video sender parameters: ${e.message}")
        }
    }

    fun configureVideoSenders(pc: PeerConnection?) {
        pc ?: return
        try {
            pc.senders?.forEach { sender ->
                try {
                    if (sender.track()?.kind() == "video") {
                        configureVideoSender(sender)
                    }
                } catch (e: Throwable) {
                    AppLogger.w(tag, "Failed checking sender track: ${e.message}")
                }
            }
        } catch (e: Throwable) {
            AppLogger.w(tag, "Failed to configure video senders: ${e.message}")
        }
    }

    fun stopCameraCapture() {
        try {
            isCameraCapturing = false
            activePttPeers.clear()
            _isPttReceiving.value = false
            try {
                com.a0soft.gphone.camonitor.CamMonitorApp.instance.torchManager.resetState()
            } catch (_: Exception) {}
            peerConnections.keys.forEach { peerConnectionGenerations.merge(it, 1L, Long::plus) }
            peerConnections.values.forEach { it.dispose() }
            peerConnections.clear()
            peerConnectionStates.clear()
            dataChannels.values.forEach { list ->
                list.forEach { dc ->
                    runCatching {
                        dc.unregisterObserver()
                        dc.dispose()
                    }
                }
            }
            dataChannels.clear()
            remoteDescriptionSetPeers.clear()
            _activeViewersCount.value = 0

            releaseCameraHardwareOnly()
            videoOutputTarget.reset()
            _streamFps.value = AppConfig.VIDEO_TARGET_FPS

            localAudioTrack?.dispose()
            localAudioTrack = null
            audioSource?.dispose()
            audioSource = null

            AppLogger.i(tag, "Camera capture stopped and hardware released")
        } catch (e: Exception) {
            AppLogger.e(tag, "Error stopping camera capture", e)
        }
    }

    fun setTorch(enabled: Boolean): Boolean {
        return cameraXCapturer?.setTorch(enabled) ?: false
    }

    // ----------------------------------------------------
    // PEER CONNECTION MANAGEMENT
    // ----------------------------------------------------

    fun createPeerConnection(peerId: String, onIceCandidateGenerated: (IceCandidate) -> Unit): PeerConnection? {
        val factory = peerConnectionFactory ?: run {
            AppLogger.e(tag, "Cannot create PeerConnection: PeerConnectionFactory is null")
            return null
        }
        closePeer(peerId, keepPendingCandidates = true)
        val pcGen = peerConnectionGenerations.merge(peerId, 1L, Long::plus) ?: 1L
        AppLogger.i(tag, "Creating new PeerConnection for $peerId (gen=$pcGen) with ${iceServers.size} ICE servers")

        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }

        val pc = factory.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate) {
                if (peerConnectionGenerations[peerId] != pcGen) return
                val typeMatch = Regex("typ\\s+(\\w+)").find(candidate.sdp)?.groupValues?.getOrNull(1) ?: "unknown"
                AppLogger.i(tag, "Local ICE Candidate generated for $peerId: type=$typeMatch, mid=${candidate.sdpMid}, index=${candidate.sdpMLineIndex}")
                onIceCandidateGenerated(candidate)
            }

            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {
                if (peerConnectionGenerations[peerId] != pcGen) return
                AppLogger.i(tag, "IceCandidates removed for $peerId: count=${candidates?.size ?: 0}")
            }

            override fun onSignalingChange(state: PeerConnection.SignalingState?) {
                if (peerConnectionGenerations[peerId] != pcGen) return
                AppLogger.i(tag, "SignalingState for $peerId: $state")
            }

            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                if (peerConnectionGenerations[peerId] != pcGen) return
                AppLogger.i(tag, "IceConnectionState for $peerId: $state")
            }

            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
                if (peerConnectionGenerations[peerId] != pcGen) {
                    AppLogger.d(tag, "Ignoring stale ConnectionChange($newState) for replaced PeerConnection $peerId (gen=$pcGen)")
                    return
                }
                AppLogger.i(tag, "ConnectionChange for $peerId: $newState")
                peerConnectionStates[peerId] = newState
                _connectionState.value = newState
                _peerConnectionState.value = PeerConnectionStateEvent(peerId, pcGen, newState)
                if (newState == PeerConnection.PeerConnectionState.DISCONNECTED ||
                    newState == PeerConnection.PeerConnectionState.FAILED ||
                    newState == PeerConnection.PeerConnectionState.CLOSED
                ) {
                    if (activePttPeers.remove(peerId)) {
                        _isPttReceiving.value = activePttPeers.isNotEmpty()
                        try {
                            remoteAudioTracks[peerId]?.setEnabled(false)
                        } catch (_: Throwable) {}
                    }
                }
                updateActiveViewersCount()
            }

            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                if (peerConnectionGenerations[peerId] != pcGen) return
                AppLogger.i(tag, "IceGatheringState for $peerId: $state")
            }

            override fun onAddStream(stream: MediaStream?) {}

            override fun onTrack(transceiver: RtpTransceiver?) {
                if (peerConnectionGenerations[peerId] != pcGen) return
                val track = transceiver?.receiver?.track()
                if (track is VideoTrack) {
                    AppLogger.i(tag, "Remote VideoTrack received: id=${track.id()}, state=${track.state()}, enabled=${track.enabled()}")
                    track.setEnabled(true)
                    remoteVideoTrack?.removeSink(remoteVideoSink)
                    remoteVideoTrack = track
                    remoteVideoPeerId = peerId
                    track.removeSink(remoteVideoSink)
                    track.addSink(remoteVideoSink)
                    AppLogger.i(tag, "Attached remote VideoTrack to remoteVideoSink (renderer attached=${remoteRenderer != null})")
                } else if (track is AudioTrack) {
                    AppLogger.i(tag, "Remote AudioTrack received from $peerId: id=${track.id()}, state=${track.state()}")
                    remoteAudioTracks[peerId] = track
                    remoteAudioTrack = track
                    val isCamera = localVideoTrack != null
                    if (isCamera) {
                        val isPeerPttActive = activePttPeers.contains(peerId)
                        track.setEnabled(isPeerPttActive)
                        if (isPeerPttActive) {
                            com.a0soft.gphone.camonitor.ui.common.AudioRoutingManager.routeToSpeaker(context)
                        }
                        AppLogger.i(tag, "Camera (PA) received remote AudioTrack from viewer $peerId (initially enabled=$isPeerPttActive)")
                    } else {
                        track.setEnabled(isRemoteAudioEnabled)
                        AppLogger.i(tag, "Viewer (PB) remote AudioTrack enabled: $isRemoteAudioEnabled")
                    }
                }
            }

            override fun onRemoveStream(stream: MediaStream?) {}

            override fun onDataChannel(dataChannel: DataChannel) {
                if (peerConnectionGenerations[peerId] != pcGen) return
                AppLogger.i(tag, "DataChannel received from $peerId: label=${dataChannel.label()}, id=${dataChannel.id()}")
                setupDataChannel(peerId, dataChannel)
            }

            override fun onRenegotiationNeeded() {
                AppLogger.d(tag, "Renegotiation needed for $peerId")
            }

            override fun onIceConnectionReceivingChange(receiving: Boolean) {
                AppLogger.i(tag, "IceConnection receiving for $peerId: receiving=$receiving")
            }
        })

        if (pc != null) {
            // Attach local tracks if streaming as sender (PA)
            localVideoTrack?.let { vTrack ->
                val sender = pc.addTrack(vTrack, listOf("CAM_STREAM"))
                configureVideoSender(sender)
            }
            localAudioTrack?.let { pc.addTrack(it, listOf("CAM_STREAM")) }

            peerConnections[peerId] = pc
            peerConnectionStates[peerId] = PeerConnection.PeerConnectionState.NEW
            _connectionState.value = PeerConnection.PeerConnectionState.NEW
            _peerConnectionState.value = PeerConnectionStateEvent(peerId, pcGen, PeerConnection.PeerConnectionState.NEW)
            updateActiveViewersCount()
        }

        return pc
    }

    private fun setupDataChannel(peerId: String, dc: DataChannel) {
        val list = dataChannels.getOrPut(peerId) { java.util.concurrent.CopyOnWriteArrayList() }
        if (list.none { it === dc }) {
            list.add(dc)
        }
        fun sendInitialStatusIfOpen() {
            if (dc.state() == DataChannel.State.OPEN) {
                val isCamera = localVideoTrack != null
                if (isCamera) {
                    try {
                        val currentName = com.a0soft.gphone.camonitor.CamMonitorApp.instance.securityRepository.getDeviceName()
                        val renameCmd = ControlCommand.Rename(currentName)
                        val renameBytes = renameCmd.toJson().toByteArray(Charsets.UTF_8)
                        dc.send(DataChannel.Buffer(ByteBuffer.wrap(renameBytes), false))
                        AppLogger.i(tag, "Sent initial Rename command on DataChannel open to $peerId: $currentName")
                    } catch (e: Exception) {
                        AppLogger.e(tag, "Failed to send initial Rename command", e)
                    }

                    try {
                        val bInfo = com.a0soft.gphone.camonitor.ui.common.BatteryHelper.getBatteryInfo(context)
                        if (bInfo.percentage >= 0) {
                            val cmd = ControlCommand.Battery(bInfo.percentage, bInfo.isCharging)
                            val bytes = cmd.toJson().toByteArray(Charsets.UTF_8)
                            dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
                        }
                    } catch (e: Exception) {
                        AppLogger.e(tag, "Failed to send initial Battery command", e)
                    }

                    try {
                        val fps = _streamFps.value
                        val cmd = ControlCommand.FpsReport(fps)
                        val bytes = cmd.toJson().toByteArray(Charsets.UTF_8)
                        dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
                        AppLogger.i(tag, "Sent initial FpsReport on DataChannel open to $peerId: $fps fps")
                    } catch (e: Exception) {
                        AppLogger.e(tag, "Failed to send initial FpsReport command", e)
                    }

                    try {
                        val modeCmd = ControlCommand.NightModeReport(
                            mode = _nightModeSetting.value.name,
                            isNightActive = _isNightModeActive.value
                        )
                        val bytes = modeCmd.toJson().toByteArray(Charsets.UTF_8)
                        dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
                        AppLogger.i(tag, "Sent initial NightModeReport on DataChannel open to $peerId: mode=${modeCmd.mode}, active=${modeCmd.isNightActive}")
                    } catch (e: Exception) {
                        AppLogger.e(tag, "Failed to send initial NightModeReport command", e)
                    }

                    try {
                        val torchEnabled = com.a0soft.gphone.camonitor.CamMonitorApp.instance.torchManager.isTorchOn.value
                        val torchCmd = ControlCommand.TorchReport(torchEnabled)
                        val bytes = torchCmd.toJson().toByteArray(Charsets.UTF_8)
                        dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
                        AppLogger.i(tag, "Sent initial TorchReport on DataChannel open to $peerId: enabled=$torchEnabled")
                    } catch (e: Exception) {
                        AppLogger.e(tag, "Failed to send initial TorchReport command", e)
                    }

                    try {
                        val gimbalStatus = com.a0soft.gphone.camonitor.CamMonitorApp.instance.gimbalManager.statusForPeer(peerId)
                        if (gimbalStatus.available) {
                            val bytes = gimbalStatus.toJson().toByteArray(Charsets.UTF_8)
                            dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
                            AppLogger.d(tag, "Sent initial GimbalStatus on DataChannel open to $peerId: state=${gimbalStatus.state}")
                        }
                    } catch (e: Exception) {
                        AppLogger.w(tag, "Failed to send initial GimbalStatus command: ${e.message}")
                    }
                }
            }
        }

        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}

            override fun onStateChange() {
                val state = dc.state()
                AppLogger.i(tag, "DataChannel state for $peerId: $state")
                if (state == DataChannel.State.CLOSED) {
                    val remaining = dataChannels[peerId]
                    remaining?.removeAll { it === dc }
                    if (remaining == null || remaining.none { it.state() == DataChannel.State.OPEN }) {
                        onPeerClosed?.invoke(peerId)
                    }
                } else {
                    sendInitialStatusIfOpen()
                }
            }

            override fun onMessage(buffer: DataChannel.Buffer) {
                val remaining = buffer.data.remaining()
                if (remaining > ProtocolV2.MAX_DATACHANNEL_BYTES) {
                    AppLogger.w(tag, "Dropped oversized DataChannel message from $peerId ($remaining bytes)")
                    return
                }
                val data = ByteArray(remaining)
                buffer.data.get(data)
                val jsonStr = String(data, Charsets.UTF_8)
                val cmd = ControlCommand.fromJson(jsonStr)
                if (cmd != null) {
                    if (cmd is ControlCommand.GimbalMove) {
                        AppLogger.d(tag, "Received GimbalMove from $peerId: yaw=${cmd.yaw}, pitch=${cmd.pitch}, speed=${cmd.speed}")
                    } else {
                        AppLogger.i(tag, "Received DataChannel command from $peerId: ${jsonStr.take(200)}")
                    }
                    if (cmd is ControlCommand.FpsReport) {
                        _remoteStreamFps.value = cmd.fps
                    }
                    _dataChannelCommands.tryEmit(Pair(peerId, cmd))
                }
            }
        })
        sendInitialStatusIfOpen()
    }

    fun createDataChannelForSender(peerId: String): DataChannel? {
        val pc = peerConnections[peerId] ?: return null
        val init = DataChannel.Init().apply {
            ordered = true
        }
        val dc = pc.createDataChannel("control", init)
        if (dc != null) {
            setupDataChannel(peerId, dc)
        }
        return dc
    }

    fun sendDataChannelCommand(peerId: String, cmd: ControlCommand): Boolean {
        val list = dataChannels[peerId] ?: return false
        val dc = list.lastOrNull { it.state() == DataChannel.State.OPEN } ?: return false
        val bytes = cmd.toJson().toByteArray(Charsets.UTF_8)
        val buffer = DataChannel.Buffer(ByteBuffer.wrap(bytes), false)
        return dc.send(buffer)
    }

    fun broadcastDataChannelCommand(cmd: ControlCommand) {
        dataChannels.keys.forEach { peerId ->
            sendDataChannelCommand(peerId, cmd)
        }
    }

    fun getOpenDataChannelPeerIds(): List<String> =
        dataChannels.entries.filter { (_, list) ->
            list.any { it.state() == DataChannel.State.OPEN }
        }.map { it.key }

    fun attachLocalRenderer(renderer: SurfaceViewRenderer) {
        localRenderer = renderer
        localVideoTrack?.let { track ->
            track.removeSink(renderer)
            track.addSink(renderer)
        }
    }

    fun detachLocalRenderer(renderer: SurfaceViewRenderer) {
        if (localRenderer == renderer) {
            localRenderer = null
        }
        localVideoTrack?.removeSink(renderer)
    }

    fun setRemoteVideoRotation(degrees: Int) {
        val normalized = ((degrees % 360) + 360) % 360
        remoteVideoRotationDegrees = normalized
        AppLogger.i(tag, "setRemoteVideoRotation: degrees=$degrees, normalized=$normalized")
    }

    fun attachRemoteRenderer(renderer: SurfaceViewRenderer) {
        remoteRenderer = renderer
        remoteVideoTrack?.let { track ->
            track.removeSink(remoteVideoSink)
            track.addSink(remoteVideoSink)
            AppLogger.i(tag, "attachRemoteRenderer: Connected remoteVideoTrack to remoteVideoSink")
        }
    }

    fun detachRemoteRenderer(renderer: SurfaceViewRenderer) {
        if (remoteRenderer == renderer) {
            remoteRenderer = null
        }
        remoteVideoTrack?.removeSink(remoteVideoSink)
    }

    fun setRemoteAudioEnabled(enabled: Boolean) {
        isRemoteAudioEnabled = enabled
        remoteAudioTrack?.setEnabled(enabled)
        AppLogger.i(tag, "Remote audio track enabled: $enabled")
    }

    val isViewerAudioTrackActive: Boolean get() = viewerAudioTrack != null

    fun startViewerAudioCapture(): AudioTrack? {
        if (androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            AppLogger.w(tag, "Cannot start viewer audio capture: RECORD_AUDIO permission not granted")
            return null
        }
        val factory = peerConnectionFactory ?: run {
            AppLogger.e(tag, "Cannot start viewer audio capture: PeerConnectionFactory is null")
            return null
        }
        if (viewerAudioTrack != null) return viewerAudioTrack

        val audioConstraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
        }
        val aSource = factory.createAudioSource(audioConstraints)
        viewerAudioSource = aSource
        val track = factory.createAudioTrack("VIEWER_PTT_AUDIO_TRACK", aSource).apply {
            setEnabled(false) // Initially muted until PTT is pressed
        }
        viewerAudioTrack = track
        AppLogger.i(tag, "Viewer PTT audio capture started (initially muted)")
        return track
    }

    fun stopViewerAudioCapture() {
        try {
            viewerAudioTrack?.setEnabled(false)
            viewerAudioTrack?.dispose()
            viewerAudioTrack = null
            viewerAudioSource?.dispose()
            viewerAudioSource = null
            isPttActive = false
            AppLogger.i(tag, "Viewer PTT audio capture stopped")
        } catch (e: Exception) {
            AppLogger.e(tag, "Error stopping viewer audio capture", e)
        }
    }

    fun setPttActive(active: Boolean) {
        isPttActive = active
        viewerAudioTrack?.setEnabled(active)
        AppLogger.i(tag, "Viewer PTT active set to: $active (track enabled=${viewerAudioTrack?.enabled()})")
    }

    fun onPttCommand(peerId: String, isStart: Boolean) {
        if (isStart) {
            activePttPeers.add(peerId)
        } else {
            activePttPeers.remove(peerId)
        }
        _isPttReceiving.value = activePttPeers.isNotEmpty()
        val track = remoteAudioTracks[peerId]
        try {
            track?.setEnabled(isStart)
        } catch (e: Throwable) {
            AppLogger.w(tag, "Failed setting enabled=$isStart on remoteAudioTrack for $peerId: ${e.message}")
        }
        if (isStart) {
            com.a0soft.gphone.camonitor.ui.common.AudioRoutingManager.routeToSpeaker(context)
        }
        AppLogger.i(tag, "onPttCommand: peerId=$peerId, isStart=$isStart, activePttCount=${activePttPeers.size}, trackId=${track?.id()}")
    }

    private val remoteDescriptionSetPeers = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val pendingRemoteIceCandidates = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CopyOnWriteArrayList<IceCandidate>>()
    private val addedRemoteIceCandidates = java.util.concurrent.ConcurrentHashMap<String, MutableSet<String>>()

    @Suppress("unused")
    internal fun getAddedRemoteIceCandidates(peerId: String): Set<String>? = addedRemoteIceCandidates[peerId]?.toSet()
    @Suppress("unused")
    internal fun getPendingRemoteIceCandidates(peerId: String): List<IceCandidate>? = pendingRemoteIceCandidates[peerId]?.toList()

    fun addRemoteIceCandidate(peerId: String, candidate: IceCandidate) {
        if (ProtocolV2.isDisallowedLoopbackIceCandidate(candidate.sdp)) {
            AppLogger.d(tag, "Filtered disallowed remote loopback ICE candidate from $peerId")
            return
        }
        val seen = addedRemoteIceCandidates.getOrPut(peerId) { java.util.concurrent.ConcurrentHashMap.newKeySet() }
        if (seen.size >= ProtocolV2.MAX_ICE_CANDIDATES_PER_PEER) {
            return
        }
        val candidateKey = "${candidate.sdpMid}:${candidate.sdpMLineIndex}:${candidate.sdp}"
        if (!seen.add(candidateKey)) {
            // Duplicate candidate ignored
            return
        }

        val pc = peerConnections[peerId]
        val typeMatch = Regex("typ\\s+(\\w+)").find(candidate.sdp)?.groupValues?.getOrNull(1) ?: "unknown"
        val isRemoteDescSet = remoteDescriptionSetPeers.contains(peerId)

        if (pc != null && isRemoteDescSet) {
            try {
                val added = pc.addIceCandidate(candidate)
                AppLogger.i(tag, "Added remote ICE candidate directly for $peerId: type=$typeMatch, mid=${candidate.sdpMid}, added=$added")
            } catch (e: Throwable) {
                AppLogger.w(tag, "Failed adding candidate directly to pc for $peerId: ${e.message}")
            }
        } else {
            val list = pendingRemoteIceCandidates.getOrPut(peerId) { java.util.concurrent.CopyOnWriteArrayList() }
            if (list.size >= ProtocolV2.MAX_ICE_CANDIDATES_PER_PEER) {
                return
            }
            list.add(candidate)
            AppLogger.i(tag, "Buffered remote ICE candidate for $peerId: type=$typeMatch, mid=${candidate.sdpMid} (pending count=${list.size}, pc=${if (pc != null) "exists(waiting remoteDesc)" else "null"})")
            if (remoteDescriptionSetPeers.contains(peerId)) {
                drainRemoteIceCandidates(peerId)
            }
        }
    }

    fun drainRemoteIceCandidates(peerId: String, expectedGeneration: Long? = null) {
        if (expectedGeneration != null && peerConnectionGenerations[peerId] != expectedGeneration) {
            AppLogger.d(
                tag,
                "Ignoring stale drainRemoteIceCandidates for $peerId (expectedGen=$expectedGeneration, current=${peerConnectionGenerations[peerId]})"
            )
            return
        }
        remoteDescriptionSetPeers.add(peerId)
        val pc = peerConnections[peerId] ?: run {
            AppLogger.w(tag, "Cannot drain ICE candidates: PeerConnection not found for $peerId")
            return
        }
        val pending = pendingRemoteIceCandidates.remove(peerId)
        if (pending.isNullOrEmpty()) {
            AppLogger.i(tag, "No buffered ICE candidates to drain for $peerId")
            return
        }
        AppLogger.i(tag, "Draining ${pending.size} buffered ICE candidates for $peerId into PeerConnection")
        pending.forEach { cand ->
            try {
                val added = pc.addIceCandidate(cand)
                AppLogger.d(tag, "Drained candidate mid=${cand.sdpMid} (added=$added)")
            } catch (e: Throwable) {
                AppLogger.w(tag, "Failed adding drained candidate for $peerId: ${e.message}")
            }
        }
    }

    private fun updateActiveViewersCount() {
        val count = peerConnectionStates.values.count {
            it == PeerConnection.PeerConnectionState.CONNECTED
        }
        _activeViewersCount.value = count
    }

    fun hasPeer(peerId: String): Boolean = peerConnections.containsKey(peerId)

    fun getPeerConnectionState(peerId: String): PeerConnection.PeerConnectionState? = peerConnectionStates[peerId]

    fun getPeerConnectionGeneration(peerId: String): Long = peerConnectionGenerations[peerId] ?: 0L

    fun closePeer(peerId: String, keepPendingCandidates: Boolean = false) {
        peerConnectionGenerations.merge(peerId, 1L, Long::plus)
        peerConnectionStates.remove(peerId)
        remoteDescriptionSetPeers.remove(peerId)
        if (!keepPendingCandidates) {
            pendingRemoteIceCandidates.remove(peerId)
            addedRemoteIceCandidates.remove(peerId)
        } else {
            val pending = pendingRemoteIceCandidates[peerId]
            if (pending.isNullOrEmpty()) {
                addedRemoteIceCandidates.remove(peerId)
            } else {
                val freshSet = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
                freshSet.addAll(pending.map { "${it.sdpMid}:${it.sdpMLineIndex}:${it.sdp}" })
                addedRemoteIceCandidates[peerId] = freshSet
            }
        }
        if (activePttPeers.remove(peerId)) {
            _isPttReceiving.value = activePttPeers.isNotEmpty()
        }
        dataChannels.remove(peerId)?.forEach { dc ->
            runCatching {
                dc.unregisterObserver()
                dc.dispose()
            }
        }
        peerConnections.remove(peerId)?.dispose()
        if (localVideoTrack == null || peerConnections.isEmpty() || remoteVideoPeerId == peerId) {
            remoteVideoTrack?.removeSink(remoteVideoSink)
            remoteVideoTrack = null
            remoteVideoPeerId = null
            remoteFrameSampler = null
            _remoteStreamFps.value = AppConfig.VIDEO_TARGET_FPS
        }
        remoteAudioTracks.remove(peerId)
        remoteAudioTrack = remoteAudioTracks.values.firstOrNull()
        if (_peerConnectionState.value.peerId == peerId || peerConnections.isEmpty()) {
            _connectionState.value = PeerConnection.PeerConnectionState.NEW
            _peerConnectionState.value = PeerConnectionStateEvent(null, 0L, PeerConnection.PeerConnectionState.NEW)
        }
        updateActiveViewersCount()
        onPeerClosed?.invoke(peerId)
        AppLogger.i(tag, "Closed WebRTC connection with $peerId")
    }

    fun closeAll() {
        val closedPeerIds = (peerConnections.keys + dataChannels.keys).toSet()
        peerConnections.keys.forEach { peerConnectionGenerations.merge(it, 1L, Long::plus) }
        peerConnectionStates.clear()
        _connectionState.value = PeerConnection.PeerConnectionState.NEW
        _peerConnectionState.value = PeerConnectionStateEvent(null, 0L, PeerConnection.PeerConnectionState.NEW)
        _remoteStreamFps.value = AppConfig.VIDEO_TARGET_FPS
        remoteDescriptionSetPeers.clear()
        activePttPeers.clear()
        _isPttReceiving.value = false
        stopCameraCapture()
        stopViewerAudioCapture()
        pendingRemoteIceCandidates.clear()
        addedRemoteIceCandidates.clear()
        dataChannels.values.forEach { list ->
            list.forEach { dc ->
                runCatching {
                    dc.unregisterObserver()
                    dc.dispose()
                }
            }
        }
        dataChannels.clear()
        peerConnections.values.forEach { it.dispose() }
        peerConnections.clear()
        _activeViewersCount.value = 0
        localRenderer?.let { r -> localVideoTrack?.removeSink(r) }
        remoteVideoTrack?.removeSink(remoteVideoSink)
        remoteVideoTrack = null
        remoteVideoPeerId = null
        remoteFrameSampler = null
        remoteRenderer = null
        remoteVideoRotationDegrees = 0
        remoteAudioTrack = null
        remoteAudioTracks.clear()
        isRemoteAudioEnabled = false
        closedPeerIds.forEach { onPeerClosed?.invoke(it) }
        AppLogger.i(tag, "All WebRTC connections closed")
    }
}
